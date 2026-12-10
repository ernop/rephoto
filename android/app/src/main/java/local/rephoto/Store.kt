package local.rephoto

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream

@Serializable
data class B2Key(
    @SerialName("key_id") val keyId: String,
    @SerialName("application_key") val applicationKey: String,
)

@Serializable
data class Retake(
    /** The retake's file name in DCIM/Camera, without ".jpg". */
    val id: String,
    /** The old photo's SHA-256. */
    val old: String,
    /** The retake in MediaStore. */
    val uri: String,
    /** Local time with its UTC offset. */
    val taken: String,
    val zoom: Float,
    val heading: Double? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    /** Null until the alignment has run. */
    val align: Alignment? = null,
    /** The retake's SHA-256 as saved; null for retakes saved before the app hashed them. */
    val sha256: String? = null,
    /** Its note is in Documents/Rephoto (Capture.note). */
    val noted: Boolean = false,
    /** What the position hint had found at the shot; null when the old photo has no distances or it had not yet. */
    val stand: StandNote? = null,
)

@Serializable
data class Alignment(
    /** Feature matches that passed the ratio test. */
    val matches: Int,
    /** The matches a homography explains: Points in common. */
    val inliers: Int,
    /** The share of the old frame the aligned retake covers, 0 to 1. */
    val coverage: Double,
    /** The radial distortion undone in the retake, relative to the old photo (0 when none is undone). */
    val k1: Double,
    val good: Boolean,
    val problem: String? = null,
    /** Align.VERSION when it was made; 0 for an unguided free homography. */
    val version: Int = 0,
    /** Alignment method name: "turn", or "plane" where the turn is bent to line up one flat surface. */
    val method: String? = null,
    /** Camera turn parameters (null for a plane): degrees the retake looked right of the old photo
     * and up, degrees its picture turns clockwise to line up, and how many times as large things look in it. */
    val turn: Double? = null,
    val tilt: Double? = null,
    val roll: Double? = null,
    val scale: Double? = null,
)

/** Auto-shutter on the camera screen: off, or shoots once Match holds steady at or above the threshold. */
@Serializable
enum class AutoShutter(val label: String, val thresholdPct: Int?) {
    OFF("Auto off", null),
    PCT_95("Auto 95%", 95),
    PCT_98("Auto 98%", 98);

    fun next(): AutoShutter = when (this) {
        OFF -> PCT_95
        PCT_95 -> PCT_98
        PCT_98 -> OFF
    }
}

/** The filters, and how Browse and the camera show things, kept across restarts. */
@Serializable
data class Settings(
    /** Photos at least this many years old; 0 for any age. */
    @SerialName("min_years") val minYears: Int = 1,
    val light: Light = Light.ANY,
    /** Photos taken within this many days, to try the app out on the day; 0 for no such limit. */
    @SerialName("recent_days") val recentDays: Int = 0,
    /** The camera draws the old photo's edges over the view. */
    val edges: Boolean = false,
    /** Points greys the picture but for the points' squares. */
    @SerialName("grey_rest") val greyRest: Boolean = false,
    /** The kinds of photo Browse shows, by subject; every kind while empty. */
    val shows: List<String> = emptyList(),
    /** The panes Browse gives its room to. */
    val panes: Panes = Panes.BOTH,
    /** Auto-shutter threshold on the camera screen. */
    @SerialName("auto_shutter") val autoShutter: AutoShutter = AutoShutter.OFF,
)

/**
 * The app's files, all private but the inbox and the marks:
 * - photos.json, key.json, depth.bin: the list, B2 credentials and per-photo distances pushed into
 *   gave, moved here from the inbox.
 * - retakes.json: the retakes, oldest first; here.json: his Here marks, oldest first; bases.json: his
 *   new spots, oldest first; settings.json: the filters; points.json: where he put Points' points, by
 *   old photo's SHA-256; trail.json: his walk of the last hour, for the map.
 * - photos/<sha256>.jpg: the downloaded originals and new spots' photos, each as its copy at most 2,400 px along its
 *   long side; thumbs/<sha256>.jpg: their thumbnails; aligned/<retake id>.jpg.
 * - marks.json beside the inbox, in the app's folder on shared storage: his favorites and skips with when he gave
 *   them, {sha256: Mark}, which external tools read over adb. Before it, the
 *   private marks.json ({sha256: "skip"}) and favorites.json ([sha256]), read once to make it and left as they were.
 * Each retake's note goes to shared storage instead, Documents/Rephoto (Capture.note), each Here mark's to
 * Documents/Rephoto/here (Capture.hereNote), and each new spot's to Documents/Rephoto/base (Capture.baseNote).
 */
class Store(private val context: Context) {
    private val root = context.filesDir
    val originalsDir = File(root, "photos").apply { mkdirs() }
    val thumbsDir = File(root, "thumbs").apply { mkdirs() }
    val alignedDir = File(root, "aligned").apply { mkdirs() }
    val cacheDir: File = context.cacheDir
    val cacheIndexFile = File(root, "photo-cache.json")
    val session = File(root, "b2-session.json")
    private val marksMirror = File(root, "marks-mirror.json")

    @Volatile
    private var cachedExternalRoot: File? = null

    fun externalRootOrNull(): File? {
        cachedExternalRoot?.let { return it }
        return context.getExternalFilesDir(null)?.also { cachedExternalRoot = it }
    }

    private fun inboxDirOrNull(): File? = externalRootOrNull()?.let { File(it, "inbox") }
    private fun sharedMarksOrNull(): File? = externalRootOrNull()?.let { File(it, "marks.json") }

    /** Creates the inbox folder so files can be pushed into it over adb. */
    fun ensureInbox(): File? {
        val dir = inboxDirOrNull() ?: return null
        if (!dir.exists()) dir.mkdirs()
        return if (dir.isDirectory) dir else null
    }

    fun original(sha: String) = File(originalsDir, "$sha.jpg")
    fun thumb(sha: String) = File(thumbsDir, "$sha.jpg")
    fun aligned(id: String) = File(alignedDir, "$id.jpg")

    fun usableSpaceBytes(): Long = root.usableSpace

    fun alignedIds(): Set<String> {
        if (!alignedDir.isDirectory) return emptySet()
        val ids = HashSet<String>()
        for (file in alignedDir.listFiles().orEmpty()) {
            if (!file.isFile || !file.name.endsWith(".jpg")) continue
            if (file.length() <= 0L) file.delete() else ids += file.name.removeSuffix(".jpg")
        }
        return ids
    }

    /** Inbox files taken or permanently rejected, by name, time and size, so they are not retried every few seconds. */
    private val stuck = HashSet<String>()

    private fun stamp(file: File) = "${file.name} ${file.lastModified()} ${file.length()}"

    fun inboxWaiting(): Boolean {
        val dir = inboxDirOrNull() ?: return false
        if (!dir.isDirectory) return false
        return INBOX.any { name -> File(dir, name).let { it.isFile && stamp(it) !in stuck } }
    }

    /** True while a writer still has a `.part` file in `inbox/`. */
    fun inboxTransferInProgress(): Boolean {
        val dir = inboxDirOrNull() ?: return false
        if (!dir.isDirectory) return false
        return INBOX.any { name -> File(dir, "$name.part").isFile }
    }

    /**
     * Moves completed files from inbox/ into private storage. Each ready file is processed independently so a
     * delete failure on one file never skips the others. A new list keeps the old one's entries for favorites and
     * retaken photos. True when something came.
     */
    fun importInbox(currentMarks: Map<String, Mark>? = null, currentRetakes: List<Retake>? = null): Boolean {
        val dir = ensureInbox() ?: return false
        var moved = false
        val deleteErrors = ArrayList<String>()
        var importError: Throwable? = null
        for (name in INBOX) {
            val pushed = File(dir, name)
            if (!pushed.isFile || stamp(pushed) in stuck) continue
            val fileStamp = stamp(pushed)
            try {
                if (name == "photos.json") {
                    importListing(pushed, currentMarks, currentRetakes)
                } else {
                    pushed.inputStream().use { input -> write(name, input) }
                }
                moved = true
                if (!pushed.delete()) {
                    stuck += fileStamp
                    deleteErrors += name
                }
            } catch (e: SerializationException) {
                stuck += fileStamp
                if (importError == null) importError = e
            } catch (e: IllegalArgumentException) {
                stuck += fileStamp
                if (importError == null) importError = e
            } catch (e: Exception) {
                if (importError == null) importError = e
            }
        }
        if (importError != null) throw importError
        if (deleteErrors.isNotEmpty()) {
            error("Took ${deleteErrors.joinToString()} but could not delete from $dir")
        }
        return moved
    }

    /**
     * Validates a pushed `photos.json` in one pass before replacing `files/photos.json`, splicing in any favorite or
     * retaken photos from the previous list that the new one dropped without loading either list into memory.
     */
    private fun importListing(pushed: File, currentMarks: Map<String, Mark>?, currentRetakes: List<Retake>?) {
        val dest = File(root, "photos.json")
        val oldReadable = openReadable(dest)
        val activeMarks = currentMarks ?: marksOutcome().value
        val activeRetakes = currentRetakes ?: readSafely<List<Retake>>("retakes.json", emptyList()).value
        val baseFavs = activeMarks.filterValues { it.favorite }.keys
        val allRetakeOlds = activeRetakes.mapTo(HashSet()) { it.old }
        val baseChosen = baseFavs + allRetakeOlds

        val scan = scanPushedListing({ pushed.inputStream() }, baseChosen)
        val mergedMarks = mergeMarks(activeMarks, scan.marks)
        val finalChosen = mergedMarks.filterValues { it.favorite }.keys +
            withoutNotMatches(activeRetakes, scan.notMatches).map { it.old }

        val missing = scan.missingChosen.intersect(finalChosen).toMutableSet()
        val addedFavorites = finalChosen - baseChosen
        if (addedFavorites.isNotEmpty() && oldReadable != null) {
            missing += scanPushedListing({ pushed.inputStream() }, addedFavorites).missingChosen
        }

        val plan = if (missing.isEmpty() || oldReadable == null) {
            null
        } else {
            runCatching {
                val kept = collectChosenFromOld({ oldReadable.inputStream() }, missing)
                if (kept.isEmpty()) null else KeepPlan(scan.insertAt, scan.hasPhotos, kept)
            }.onFailure { err ->
                Journal.w("could not read previous photos.json while keeping chosen photos", err)
            }.getOrNull()
        }
        writeAtomically(dest) { out ->
            writeKeepChosen({ pushed.inputStream() }, plan, out)
        }
    }

    data class ReadOutcome<T>(
        val value: T,
        val recoveredNote: String? = null,
        val needsSharedRestore: Boolean = false,
    )

    fun listingOutcome(): ReadOutcome<Listing?> = readSafely("photos.json", null)
    fun keyOutcome(): ReadOutcome<B2Key?> = readSafely("key.json", null)

    fun listing(): Listing? = listingOutcome().value
    fun key(): B2Key? = keyOutcome().value

    /** The old photo's distances for the position hints, if the push gave them. */
    fun depth(sha: String): Depth? {
        val readable = openReadable(File(root, "depth.bin")) ?: return null
        return readable.inputStream().use { Depth.find(it.channel, sha) }
    }

    /**
     * Reads marks from shared `marks.json`; recovers from the private mirror (`marks-mirror.json`) if shared storage
     * is missing or corrupt; falls back to pre-decision-45 legacy files only when neither modern file exists.
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun marksOutcome(): ReadOutcome<Map<String, Mark>> {
        val shared = sharedMarksOrNull()
        val sharedReadable = shared?.let(::openReadable)
        if (sharedReadable != null) {
            runCatching {
                sharedReadable.inputStream().use { json.decodeFromStream<Map<String, Mark>>(it) }
            }.onSuccess { return ReadOutcome(it) }
                .onFailure { err ->
                    Journal.w("could not read shared marks.json; recovering from mirror", err)
                    quarantineCorrupt(sharedReadable)
                }
        }
        val mirrorReadable = openReadable(marksMirror)
        if (mirrorReadable != null) {
            runCatching {
                mirrorReadable.inputStream().use { json.decodeFromStream<Map<String, Mark>>(it) }
            }.onSuccess { recovered ->
                return ReadOutcome(
                    recovered,
                    recoveredNote = if (sharedReadable != null) "Shared marks.json was corrupt and restored from mirror." else null,
                    needsSharedRestore = true,
                )
            }.onFailure { err ->
                Journal.w("could not read private marks-mirror.json; resetting marks", err)
                quarantineCorrupt(mirrorReadable)
                return ReadOutcome(emptyMap(), recoveredNote = "Marks files were corrupted and reset.", needsSharedRestore = true)
            }
        }
        val legacySkips = openReadable(File(root, "marks.json"))
        val legacyFavs = openReadable(File(root, "favorites.json"))
        if (legacySkips == null && legacyFavs == null) return ReadOutcome(emptyMap())
        val skipsMap = legacySkips?.let { file ->
            runCatching { file.inputStream().use { json.decodeFromStream<Map<String, String>>(it) } }.getOrElse { emptyMap() }
        } ?: emptyMap()
        val favSet = legacyFavs?.let { file ->
            runCatching { file.inputStream().use { json.decodeFromStream<List<String>>(it) } }.getOrElse { emptyList() }.toSet()
        } ?: emptySet()
        val migrated = marksBefore(skipsMap, legacySkips?.lastModified() ?: 0L, favSet, legacyFavs?.lastModified() ?: 0L)
        return ReadOutcome(migrated, needsSharedRestore = migrated.isNotEmpty())
    }

    fun marks(): Map<String, Mark> = marksOutcome().value

    fun marksShared(): Boolean = sharedMarksOrNull()?.let(::openReadable) != null

    /** Writes private mirror then external `marks.json` atomically with `fsync`; retires obsolete legacy files. */
    fun saveMarks(marks: Map<String, Mark>) {
        val bytes = marksJson.encodeToString<Map<String, Mark>>(marks.toSortedMap()).toByteArray(Charsets.UTF_8)
        writeAtomically(marksMirror) { it.write(bytes) }
        val shared = sharedMarksOrNull()
            ?: throw IOException("External app storage unavailable; marks saved to mirror only")
        writeAtomically(shared) { it.write(bytes) }
        File(root, "marks.json").delete()
        File(root, "marks.json.bak").delete()
        File(root, "favorites.json").delete()
        File(root, "favorites.json.bak").delete()
    }

    fun retakesOutcome(): ReadOutcome<List<Retake>> = readSafely("retakes.json", emptyList())
    fun heresOutcome(): ReadOutcome<List<HereMark>> = readSafely("here.json", emptyList())
    fun basesOutcome(): ReadOutcome<List<Base>> = readSafely("bases.json", emptyList())
    fun pointsOutcome(): ReadOutcome<Map<String, List<ComparePoint>>> = readSafely("points.json", emptyMap())
    fun trailOutcome(): ReadOutcome<List<TrailPoint>> = readSafely("trail.json", emptyList())
    fun settingsOutcome(): ReadOutcome<Settings> = readSafely("settings.json", Settings())

    fun retakes(): List<Retake> = retakesOutcome().value
    fun saveRetakes(retakes: List<Retake>) = writeText("retakes.json", json.encodeToString(retakes))

    fun heres(): List<HereMark> = heresOutcome().value
    fun saveHeres(heres: List<HereMark>) = writeText("here.json", json.encodeToString(heres))

    fun bases(): List<Base> = basesOutcome().value
    fun saveBases(bases: List<Base>) = writeText("bases.json", json.encodeToString(bases))

    fun points(): Map<String, List<ComparePoint>> = pointsOutcome().value
    fun savePoints(points: Map<String, List<ComparePoint>>) = writeText("points.json", json.encodeToString(points))

    fun trail(): List<TrailPoint> = trailOutcome().value
    fun saveTrail(trail: List<TrailPoint>) = writeText("trail.json", json.encodeToString(trail))

    fun settings(): Settings = settingsOutcome().value
    fun saveSettings(settings: Settings) = writeText("settings.json", json.encodeToString(settings))

    /** The originals kept, by SHA-256, and their bytes. */
    fun kept(): Pair<Set<String>, Long> {
        val files = keptFiles()
        return files.map { it.name.removeSuffix(".jpg") }.toSet() to files.sumOf { it.length() }
    }

    fun keptFiles(): List<File> = originalsDir.listFiles { file -> file.isFile && file.name.endsWith(".jpg") }.orEmpty().toList()

    @OptIn(ExperimentalSerializationApi::class)
    private inline fun <reified T> readSafely(name: String, default: T): ReadOutcome<T> {
        val target = File(root, name)
        val readable = openReadable(target) ?: return ReadOutcome(default)
        return try {
            ReadOutcome(readable.inputStream().use { json.decodeFromStream<T>(it) })
        } catch (e: Exception) {
            Journal.w("could not read $name; quarantining corrupt file", e)
            quarantineCorrupt(readable)
            if (readable != target && target.exists()) quarantineCorrupt(target)
            ReadOutcome(default, recoveredNote = "$name was corrupted and reset.")
        }
    }

    private fun quarantineCorrupt(file: File) {
        if (!file.exists()) return
        if (file.length() > MAX_QUARANTINE_BYTES) {
            file.delete()
            return
        }
        val dest = File(file.parentFile ?: root, "${file.name}.corrupt-${System.currentTimeMillis()}")
        if (!file.renameTo(dest)) file.delete()
    }

    private fun writeText(name: String, text: String) {
        writeAtomically(File(root, name)) { it.write(text.toByteArray(Charsets.UTF_8)) }
    }

    private fun write(name: String, input: InputStream) {
        writeAtomically(File(root, name)) { out -> input.copyTo(out) }
    }

    companion object {
        private val INBOX = listOf("photos.json", "key.json", "depth.bin")
        private const val MAX_QUARANTINE_BYTES = 1_000_000L
        val json = Json { ignoreUnknownKeys = true }
        /** Every field written, nulls too, matching the inbox marks schema. */
        val marksJson = Json { encodeDefaults = true }
    }
}
