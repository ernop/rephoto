package local.rephoto

import android.content.Context
import android.graphics.Bitmap
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.camera.CameraPosition

sealed interface Screen {
    data object Browse : Screen
    data class Camera(val sha: String) : Screen
    data class Pair(val retakeId: String) : Screen
    /** The camera for a new spot, a photo to retake later. */
    data object NewSpot : Screen
}

enum class Overlay(val label: String) { POINTS("Points"), BLEND("Blend"), BLINK("Blink") }

/** Blink, in the camera and in the pair, shows each picture this long: ten flips a second. */
const val BLINK_MS = 100L

/** The user's zoom and lock state for one old photo in Camera, kept across Retake again and background/resume. */
data class CameraZoomChoice(val zoom: Float, val locked: Boolean)

/** Cached GeoJSON dots file and exact SHA set on disk so MapPane skips rewrites when the regular dots did not change. */
internal class MapDotsCache {
    var file: File? = null
    var shas: Set<String> = emptySet()
}

/** Cached Browse filter output so returning from Camera/Pair/NewSpot avoids an empty frame and redundant 93k scan. */
internal data class ShownCache(val key: List<Any?>, val shown: Shown)

/** One-shot request to pan the map to a photo's coordinates without changing zoom. */
class MapFocusRequest(val lat: Double, val lng: Double, val sha: String, val source: String)

/** The app's state, kept for the process's life. Main thread. */
class Model(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val store = Store(context)
    val where = Where(context) { lat, lng, accuracy -> walked(lat, lng, accuracy) }
    val downloads = Downloads(store, scope)
    private val writer = Dispatchers.IO.limitedParallelism(1)
    private var cacheSaveJob: Job? = null
    private var marksBackupJob: Job? = null
    private var maintenanceRunning = false

    init {
        downloads.ensureDownloadSpace = { ensureSpaceForDownload() }
        downloads.onCacheChanged = { onCacheChanged() }
    }

    var listing by mutableStateOf<Listing?>(null)
        private set

    /** Every photo in the list, each once, where the list has it. */
    private var listed: List<Photo> = emptyList()
    /** His new spots, oldest first: listed by the app until a list has them. */
    var bases by mutableStateOf<List<Base>>(emptyList())
        private set
    /** New spots whose notes are being written. */
    private val notingBase = HashSet<String>()
    /** Every photo in the list and every new spot, each once, where the list has it but where his Here marks put it. */
    var photos by mutableStateOf<List<Photo>>(emptyList())
        private set
    var bySha by mutableStateOf<Map<String, Photo>>(emptyMap())
        private set
    /** Favorites and skips by SHA-256 with modification timestamps. */
    var marks by mutableStateOf<Map<String, Mark>>(emptyMap())
        private set
    /** The photos he starred to retake, by SHA-256: shown whatever the filters say. */
    var favorites by mutableStateOf<Set<String>>(emptySet())
        private set
    /** His new spots by SHA-256, which stay new spots once a list has them. */
    val newSpots: Set<String> by derivedStateOf { bases.mapTo(HashSet()) { it.sha256 } }

    /** What [photo] is among the favorites, which its mark tells apart. */
    fun favoriteKind(photo: Photo): Favorite = favoriteKind(photo, newSpots)
    var retakes by mutableStateOf<List<Retake>>(emptyList())
        private set
    /** Old photo SHAs with at least one retake; unchanged when a background alignment finishes. */
    var retaken by mutableStateOf<Set<String>>(emptySet())
        private set
    /** Foreground session counter kept on the process-scoped Model so Activity recreations do not reset it. */
    var fgSeq = 0
    /** Per-photo manual zoom / lock choice in Camera. */
    val cameraZooms = HashMap<String, CameraZoomChoice>()
    internal val mapDotsCache = MapDotsCache()
    internal var shownCache: ShownCache? = null
    /** Retakes whose notes are being written. */
    private val noting = HashSet<String>()
    /** Retakes being aligned. */
    private val aligningNow = HashSet<String>()
    /** His Here marks, oldest first. */
    private var heres: List<HereMark> = emptyList()
    /** His latest Here mark of each photo, by SHA-256, a taking back included. */
    var here by mutableStateOf<Map<String, HereMark>>(emptyMap())
        private set
    /** Here marks whose notes are being written. */
    private val notingHere = HashSet<String>()
    var hasKey by mutableStateOf(false)
        private set
    var loading by mutableStateOf(true)
        private set
    var problem by mutableStateOf<String?>(null)

    private var shown by mutableStateOf<Screen>(Screen.Browse)
    private var screenSince = SystemClock.elapsedRealtime()
    private var selectedSince = 0L

    fun screenTag(s: Screen): String = when (s) {
        Screen.Browse -> "browse"
        is Screen.Camera -> "camera"
        is Screen.Pair -> "pair"
        Screen.NewSpot -> "new_spot"
    }

    var screen: Screen
        get() = shown
        set(value) {
            if (value != shown) {
                val now = SystemClock.elapsedRealtime()
                val dwell = now - screenSince
                val prev = shown
                screenSince = now
                Journal.i(
                    when (value) {
                        Screen.Browse -> "screen: Browse"
                        is Screen.Camera -> "screen: Camera, old photo ${value.sha.take(12)}"
                        is Screen.Pair -> "screen: Pair, retake ${value.retakeId}"
                        Screen.NewSpot -> "screen: New spot"
                    },
                )
                Journal.event(
                    "screen.change",
                    "from" to screenTag(prev),
                    "to" to screenTag(value),
                    "dwell_ms" to dwell,
                    "sha" to when (value) {
                        is Screen.Camera -> value.sha.take(12)
                        is Screen.Pair -> retakes.firstOrNull { it.id == value.retakeId }?.old?.take(12)
                        else -> null
                    },
                    "retake_id" to (value as? Screen.Pair)?.retakeId,
                )
            }
            shown = value
        }
    var selected by mutableStateOf<String?>(null)

    /** Picks [sha] (or closes the picked photo when null), logging dwell on the prior pick and source of the new one. */
    fun pick(sha: String?, source: String, listRank: Int? = null) {
        val now = SystemClock.elapsedRealtime()
        val prev = selected
        if (prev != null && prev != sha && selectedSince > 0L) {
            Journal.event(
                "photo.close",
                "sha" to prev.take(12),
                "dwell_ms" to (now - selectedSince),
                "reason" to if (sha == null) source else "pick_other",
            )
        }
        selected = sha
        if (sha != null && sha != prev) {
            selectedSince = now
            val photo = bySha[sha]
            val fix = where.location
            val dist = if (photo != null && fix != null) Journal.round1(Geo.meters(fix.latitude, fix.longitude, photo.lat, photo.lng)) else null
            Journal.event(
                "photo.pick",
                "sha" to sha.take(12),
                "source" to source,
                "kind" to (photo?.let { favoriteKind(it).name.lowercase() } ?: "unknown"),
                "fav" to (sha in favorites),
                "status" to photo?.let { status(it).name.lowercase() },
                "retakes" to photo?.let { retakesOf(it).size },
                "dist_m" to dist,
                "radius_m" to photo?.radius,
                "placed_by" to photo?.placedBy,
                "year" to photo?.takeIf { it.dated }?.year,
                "subject" to photo?.shows,
                "kept" to (sha in downloads.kept),
                "rank" to listRank,
            )
        } else if (sha == null) {
            selectedSince = 0L
        }
    }

    private var orderChoice by mutableStateOf(Order())
    var order: Order
        get() = orderChoice
        set(value) {
            if (value == orderChoice) return
            orderChoice = value
            Journal.event("filter.order", "first" to value.first.name.lowercase(), "then" to value.then.name.lowercase())
        }
    /** Which source/type of photo Browse shows; resets to [PhotoType.ALL] on cold start. */
    var photoType by mutableStateOf(PhotoType.ALL)
    var mapCamera: CameraPosition? = null
    /** Last settled map centre (lat, lng), driving Browse's thumbnail list order. */
    var mapCenter by mutableStateOf<kotlin.Pair<Double, Double>?>(null)
    /** Pending request to centre the map on a photo without changing zoom. */
    var mapFocus by mutableStateOf<MapFocusRequest?>(null)

    /** Centres the map on [photo] at its current zoom; when [showMap] is true, reveals the map if hidden. */
    fun centerMapOn(photo: Photo, source: String, showMap: Boolean = false) {
        if (showMap && panes == Panes.PHOTOS) panes = Panes.BOTH
        if (panes != Panes.PHOTOS) {
            mapFocus = MapFocusRequest(photo.lat, photo.lng, photo.sha256, source)
        }
    }
    /** Points first, to try it. */
    var overlay by mutableStateOf(Overlay.POINTS)
    var opacity by mutableFloatStateOf(0.5f)
    /** The camera's view over black: below 1 it dims, so the old photo over it shows more. */
    var liveOpacity by mutableFloatStateOf(1f)
    /** His points for Points by old photo's SHA-256, where he moved them. */
    var points by mutableStateOf<Map<String, List<ComparePoint>>>(emptyMap())
        private set
    /** His walk of the last hour, oldest first, which the map draws. */
    var trail by mutableStateOf<List<TrailPoint>>(emptyList())
        private set
    private var trailSaved = 0L

    private var years by mutableIntStateOf(Settings().minYears)
    private var days by mutableIntStateOf(Settings().recentDays)
    private var lightChoice by mutableStateOf(Settings().light)
    private var edgesOn by mutableStateOf(Settings().edges)
    private var greyOn by mutableStateOf(Settings().greyRest)
    private var kinds by mutableStateOf(Settings().shows.toSet())
    private var panesChoice by mutableStateOf(Settings().panes)
    private var autoShutterChoice by mutableStateOf(Settings().autoShutter)

    /** Auto-shutter threshold on the camera screen. */
    var autoShutter: AutoShutter
        get() = autoShutterChoice
        set(value) {
            if (value == autoShutterChoice) return
            autoShutterChoice = value
            Journal.i("auto shutter: ${value.label}")
            Journal.event("camera.auto_shutter", "mode" to value.name.lowercase())
            saveSettings()
        }

    /** The panes Browse gives its room to: the map and the photos, or one of them. */
    var panes: Panes
        get() = panesChoice
        set(value) {
            if (value == panesChoice) return
            Journal.i("panes: ${value.label}")
            Journal.event("browse.panes", "panes" to value.name.lowercase())
            panesChoice = value
            saveSettings()
        }

    /** The kinds of photo the list and map show, by subject; every kind while empty. */
    var shows: Set<String>
        get() = kinds
        set(value) {
            if (value == kinds) return
            kinds = value
            Journal.event("filter.shows", "shows" to value.sorted())
            saveSettings()
        }

    /** The old photo's edges, in magenta, over whichever way to compare is chosen. */
    var edges: Boolean
        get() = edgesOn
        set(value) {
            edgesOn = value
            saveSettings()
        }

    /** Points: the picture grey but for the points' squares. */
    var greyRest: Boolean
        get() = greyOn
        set(value) {
            greyOn = value
            saveSettings()
        }

    /** The age filter over the whole list and map. */
    var age: Age
        get() = Age(years, days)
        set(value) {
            val y = value.years.coerceAtLeast(0)
            val d = value.days.coerceAtLeast(0)
            if (y == years && d == days) return
            years = y
            days = d
            Journal.event("filter.age", "years" to y, "days" to d)
            saveSettings()
        }

    var light: Light
        get() = lightChoice
        set(value) {
            if (value == lightChoice) return
            lightChoice = value
            Journal.event("filter.light", "light" to value.name.lowercase())
            saveSettings()
        }

    private var watching: Job? = null
    private var loadJob: Job? = null
    private var started = false

    /** Loads the list once per process; ignores Activity recreations once already loaded. */
    fun ensureLoaded() {
        if (started || loadJob?.isActive == true) return
        loadJob = load()
    }

    /** Skipped first, so a rephoto he no longer wants leaves Browse as any skipped photo does. */
    fun status(photo: Photo): Status = when {
        marks[photo.sha256]?.skipped == true -> Status.SKIPPED
        photo.sha256 in retaken -> Status.RETAKEN
        else -> Status.TODO
    }

    fun retakesOf(photo: Photo): List<Retake> = retakes.filter { it.old == photo.sha256 }

    fun load() = scope.launch {
        loading = true
        val first = !started
        val loadStarted = SystemClock.elapsedRealtime()
        val snapMarks = marks
        val snapRetakes = retakes
        val snapHeres = heres
        val snapBases = bases
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val synced = withContext(writer) {
                    if (first) {
                        PhotoCache.sweepTempFiles(
                            dirs = listOf(store.originalsDir, store.thumbsDir, store.alignedDir, context.filesDir),
                            cacheDir = store.cacheDir,
                            cleanCameraTemps = true,
                        )
                    }
                    val saved = if (first) {
                        val marksRes = store.marksOutcome()
                        val retakesRes = store.retakesOutcome()
                        val heresRes = store.heresOutcome()
                        val basesRes = store.basesOutcome()
                        val pointsRes = store.pointsOutcome()
                        val trailRes = store.trailOutcome()
                        val settingsRes = store.settingsOutcome()
                        val cacheSnapshot = PhotoCache.reconcile(
                            store.originalsDir,
                            store.thumbsDir,
                            store.cacheIndexFile,
                            onWarn = { msg, err -> Journal.w(msg, err) },
                        )
                        Saved(
                            marks = marksRes.value,
                            needsSharedRestore = marksRes.needsSharedRestore,
                            retakes = retakesRes.value,
                            heres = heresRes.value,
                            bases = basesRes.value,
                            cacheSnapshot = cacheSnapshot,
                            settings = settingsRes.value,
                            points = pointsRes.value,
                            trail = trailRes.value,
                            notes = listOfNotNull(
                                marksRes.recoveredNote,
                                retakesRes.recoveredNote,
                                heresRes.recoveredNote,
                                basesRes.recoveredNote,
                                pointsRes.recoveredNote,
                                trailRes.recoveredNote,
                                settingsRes.recoveredNote,
                            ),
                        )
                    } else null

                    val activeMarks = saved?.marks ?: snapMarks
                    val activeRetakes = saved?.retakes ?: snapRetakes
                    val inboxResult = runCatching { store.importInbox(activeMarks, activeRetakes) }
                    val keyOutcome = store.keyOutcome()
                    Triple(saved, inboxResult, keyOutcome)
                }
                val (saved, inboxResult, keyOutcome) = synced
                val imported = inboxResult.getOrDefault(false)
                val listingOutcome = store.listingOutcome()
                val raw = listingOutcome.value
                // Deduplicate, apply Here/bases, and index by SHA-256 off the main thread so startup skips no frames.
                val deduped = raw?.photos?.let(::distinctBySha).orEmpty()
                val activeBases = saved?.bases ?: snapBases
                val activeHere = latestHere(saved?.heres ?: snapHeres)
                val combined = withBases(deduped, activeBases)
                val placedPhotos = if (activeHere.isEmpty()) combined else combined.map { placed(it, activeHere[it.sha256]) }
                val indexed = indexBySha(placedPhotos)
                val notes = buildList {
                    saved?.notes?.let(::addAll)
                    inboxResult.exceptionOrNull()?.let { add("Could not take the new list: ${it.message ?: it.javaClass.simpleName}") }
                    keyOutcome.recoveredNote?.let(::add)
                    listingOutcome.recoveredNote?.let(::add)
                }.joinToString(" ").ifEmpty { null }
                Loaded(raw?.copy(photos = emptyList()), deduped, placedPhotos, indexed, keyOutcome.value, saved, notes, imported)
            }
        }
        result.onSuccess {
            started = true
            apply(it, unchanged = it.saved != null || (heres === snapHeres && bases === snapBases))
            val elapsed = SystemClock.elapsedRealtime() - loadStarted
            Journal.i("list: ${photos.size} photos, made ${it.listing?.made}; key ${if (it.key != null) "there" else "missing"}${it.note?.let { n -> "; $n" } ?: ""}")
            Journal.event(
                "list.loaded",
                "first" to first,
                "ms" to elapsed,
                "inbox_imported" to it.imported,
                "photos" to photos.size,
                "favorites" to favorites.size,
                "retakes" to retakes.size,
                "bases" to bases.size,
                "heres" to here.size,
                "kept" to downloads.kept.size,
                "has_key" to (it.key != null),
                "made" to it.listing?.made,
                "mem_mb" to Journal.memMb(),
                "note" to it.note,
            )
            if (first) {
                val needsShrink = !downloads.shrinkDone || downloads.currentEntries().values.any { entry -> !entry.shrunk }
                if (needsShrink) shrinkKept()
            }
        }.onFailure {
            Journal.w("could not read the list", it)
            Journal.event("list.failed", "ms" to (SystemClock.elapsedRealtime() - loadStarted), "error" to (it.message ?: it.javaClass.simpleName))
            problem = "Could not read the list: ${it.message}"
        }
        loading = false
    }

    /** Shrinks previously cached full-res photos down to [Copies.LONG_SIDE] once; skips already-verified files on later starts. */
    private fun shrinkKept() = scope.launch {
        val existing = downloads.currentEntries()
        val candidates = withContext(Dispatchers.IO) {
            store.keptFiles().filter { file ->
                val sha = file.name.removeSuffix(".jpg")
                existing[sha]?.shrunk != true
            }
        }
        var shrunk = 0
        var freed = 0L
        val verified = withContext(Dispatchers.Default.limitedParallelism(1)) {
            val doneList = ArrayList<kotlin.Pair<String, Long>>(candidates.size)
            for (file in candidates) {
                val sha = file.name.removeSuffix(".jpg")
                val before = file.length()
                runCatching { Copies.shrink(file) }
                    .onFailure { Journal.w("could not shrink ${sha.take(12)}", it) }
                    .onSuccess { done ->
                        val after = file.length()
                        if (done) {
                            shrunk++
                            freed += (before - after).coerceAtLeast(0L)
                        }
                        doneList += (sha to after)
                    }
            }
            doneList
        }
        for ((sha, len) in verified) downloads.markShrunk(sha, len)
        downloads.markShrinkComplete()
        saveCacheIndex()
        if (shrunk > 0) {
            Journal.i("kept photos: $shrunk shrunk to ${Copies.LONG_SIDE} px, ${freed / 1_000_000} MB freed")
        }
    }

    private class Loaded(
        val listing: Listing?,
        val listed: List<Photo>,
        val photos: List<Photo>,
        val bySha: Map<String, Photo>,
        val key: B2Key?,
        val saved: Saved?,
        val note: String?,
        val imported: Boolean,
    )

    /** The files only the app writes, read once: read again later, they could undo a change not yet written. */
    private class Saved(
        val marks: Map<String, Mark>,
        /** True when shared `marks.json` needs writing from private mirror or pre-decision-45 migration. */
        val needsSharedRestore: Boolean,
        val retakes: List<Retake>,
        val heres: List<HereMark>,
        val bases: List<Base>,
        val cacheSnapshot: PhotoCacheSnapshot,
        val settings: Settings,
        val points: Map<String, List<ComparePoint>>,
        val trail: List<TrailPoint>,
        val notes: List<String>,
    )

    private fun apply(loaded: Loaded, unchanged: Boolean) {
        val list = loaded.listing
        listing = list
        // The photo list keys its photos by SHA-256, and two with one key crash it.
        listed = loaded.listed
        loaded.saved?.let { saved ->
            putMarks(saved.marks)
            if (saved.needsSharedRestore && (saved.marks.isNotEmpty() || store.externalRootOrNull() != null)) {
                Journal.i("marks: ${saved.marks.size} photos' marks written to shared marks.json")
                saveMarks()
            }
            putRetakes(saved.retakes)
            noteRetakes()
            heres = saved.heres
            here = latestHere(heres)
            noteHeres()
            bases = saved.bases
            noteBases()
            downloads.loaded(saved.cacheSnapshot)
            years = saved.settings.minYears
            days = saved.settings.recentDays
            lightChoice = saved.settings.light
            edgesOn = saved.settings.edges
            greyOn = saved.settings.greyRest
            kinds = saved.settings.shows.toSet()
            panesChoice = saved.settings.panes
            autoShutterChoice = saved.settings.autoShutter
            points = saved.points
            // After the steps heard while the files were read.
            trail = trail.fold(Trail.recent(saved.trail, System.currentTimeMillis())) { kept, step -> Trail.add(kept, step) }
        }
        if (unchanged) {
            photos = loaded.photos
            bySha = loaded.bySha
        } else {
            place()
        }
        val merged = mergeMarks(marks, list?.marks.orEmpty())
        if (merged != marks) {
            Journal.i("marks: ${merged.count { (sha, mark) -> marks[sha] != mark }} photos' marks taken from the list")
            putMarks(merged)
            saveMarks()
        }
        val matching = withoutNotMatches(retakes, list?.notMatches.orEmpty())
        if (matching.size < retakes.size) {
            Journal.i("forgot retakes he said are not a match: ${retakes.filter { it !in matching }.joinToString { it.id }}")
            putRetakes(matching)
            saveRetakes()
        }
        hasKey = loaded.key != null
        downloads.b2 = if (list != null && loaded.key != null) B2(loaded.key, list.b2UserAgent, store.session) else null
        problem = loaded.note
        bringBackRetakes().invokeOnCompletion { runCacheMaintenance() }
    }

    private fun persist(label: String, action: () -> Unit) {
        scope.launch(writer) {
            runCatching(action).onFailure { err ->
                Journal.w("could not save $label", err)
                Journal.event("storage.save_fail", "what" to label, "error" to (err.message ?: err.javaClass.simpleName))
                scope.launch { problem = "Could not save $label: ${err.message ?: err.javaClass.simpleName}" }
            }
        }
    }

    fun touchPhoto(sha: String) {
        if (downloads.touch(sha)) scheduleCacheSave()
    }

    fun onCorruptPhoto(photo: Photo, error: Throwable) {
        downloads.invalidate(photo.sha256, photo, error)
    }

    fun saveCacheIndex() {
        cacheSaveJob?.cancel()
        cacheSaveJob = null
        val snapshot = downloads.cacheState()
        persist("cache index") { PhotoCache.save(store.cacheIndexFile, snapshot) }
    }

    private fun scheduleCacheSave() {
        if (cacheSaveJob?.isActive == true) return
        cacheSaveJob = scope.launch {
            delay(CACHE_SAVE_MS)
            saveCacheIndex()
        }
    }

    private fun onCacheChanged() {
        scheduleCacheSave()
        if (!maintenanceRunning) {
            runCacheMaintenance(runOrphans = false)
        }
    }

    private fun pinnedShas(): Set<String> = buildSet {
        addAll(favorites)
        addAll(retaken)
        addAll(newSpots)
        selected?.let(::add)
        when (val s = screen) {
            is Screen.Camera -> add(s.sha)
            is Screen.Pair -> retakes.firstOrNull { it.id == s.retakeId }?.old?.let(::add)
            else -> Unit
        }
    }

    private suspend fun ensureSpaceForDownload(): Boolean {
        val free = withContext(Dispatchers.IO) { store.usableSpaceBytes() }
        if (free >= PhotoCache.MIN_DOWNLOAD_FREE_BYTES) return true
        evictOnce(free)
        val after = withContext(Dispatchers.IO) { store.usableSpaceBytes() }
        return after >= PhotoCache.MIN_DOWNLOAD_FREE_BYTES
    }

    private suspend fun evictOnce(freeBytes: Long) {
        if (maintenanceRunning) return
        maintenanceRunning = true
        try {
            val toEvict = PhotoCache.planEviction(downloads.currentEntries(), pinnedShas(), freeBytes)
            if (toEvict.isEmpty()) return
            val removed = withContext(NonCancellable + Dispatchers.IO) {
                toEvict.filterTo(HashSet()) { sha ->
                    synchronized(PhotoLocks.forSha(sha)) {
                        val file = store.original(sha)
                        !file.exists() || file.delete()
                    }
                }
            }
            if (removed.isNotEmpty()) {
                downloads.applyEviction(removed)
                saveCacheIndex()
                Journal.i("cache evicted ${removed.size} unpinned photos (${downloads.keptBytes / 1_000_000} MB kept, ${freeBytes / 1_000_000} MB free)")
                Journal.event(
                    "cache.evict",
                    "count" to removed.size,
                    "kept" to downloads.kept.size,
                    "kept_mb" to (downloads.keptBytes / 1_000_000L),
                    "free_mb" to (freeBytes / 1_000_000L),
                )
            }
        } finally {
            maintenanceRunning = false
        }
    }

    private fun runCacheMaintenance(runOrphans: Boolean = true) {
        scope.launch {
            if (maintenanceRunning) return@launch
            maintenanceRunning = true
            try {
                val free = withContext(Dispatchers.IO) { store.usableSpaceBytes() }
                var changed = false
                if (runOrphans && started) {
                    val alignedIds = withContext(Dispatchers.IO) { store.alignedIds() }
                    val listedShas = listed.mapTo(HashSet()) { it.sha256 }
                    val skippedShas = marks.filterValues { it.skipped }.keys
                    val activeRetakeIds = retakes.mapTo(HashSet()) { it.id }
                    val plan = PhotoCache.planOrphanCleanup(
                        originals = downloads.kept,
                        thumbs = downloads.thumbs,
                        alignedIds = alignedIds,
                        listedShas = listedShas,
                        skippedShas = skippedShas,
                        pinnedShas = pinnedShas(),
                        activeRetakeIds = activeRetakeIds,
                        aligningIds = aligningNow.toSet(),
                    )
                    if (plan.dropPhotos.isNotEmpty() || plan.dropThumbs.isNotEmpty() || plan.dropAligned.isNotEmpty()) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            for (sha in plan.dropPhotos) {
                                synchronized(PhotoLocks.forSha(sha)) { store.original(sha).delete() }
                            }
                            for (sha in plan.dropThumbs) {
                                synchronized(PhotoLocks.forSha(sha)) {
                                    Thumbs.evict(sha)
                                    store.thumb(sha).delete()
                                }
                            }
                            for (id in plan.dropAligned) {
                                store.aligned(id).delete()
                            }
                        }
                        downloads.applyDrops(plan.dropPhotos, plan.dropThumbs)
                        changed = true
                        Journal.i("cleaned orphans: ${plan.dropPhotos.size} photos, ${plan.dropThumbs.size} thumbs, ${plan.dropAligned.size} aligned")
                    }
                }
                val evicted = PhotoCache.planEviction(downloads.currentEntries(), pinnedShas(), free)
                if (evicted.isNotEmpty()) {
                    val removed = withContext(NonCancellable + Dispatchers.IO) {
                        evicted.filterTo(HashSet()) { sha ->
                            synchronized(PhotoLocks.forSha(sha)) {
                                val file = store.original(sha)
                                !file.exists() || file.delete()
                            }
                        }
                    }
                    if (removed.isNotEmpty()) {
                        downloads.applyEviction(removed)
                        changed = true
                        Journal.i("cache evicted ${removed.size} unpinned photos (${downloads.keptBytes / 1_000_000} MB kept, ${free / 1_000_000} MB free)")
                        Journal.event(
                            "cache.evict",
                            "count" to removed.size,
                            "kept" to downloads.kept.size,
                            "kept_mb" to (downloads.keptBytes / 1_000_000L),
                            "free_mb" to (free / 1_000_000L),
                        )
                    }
                }
                if (changed) saveCacheIndex()
            } finally {
                maintenanceRunning = false
            }
        }
    }

    private fun saveSettings() {
        val snapshot = Settings(
            minYears = years, light = lightChoice, recentDays = days, edges = edgesOn, greyRest = greyOn, shows = kinds.sorted(),
            panes = panesChoice, autoShutter = autoShutterChoice,
        )
        persist("settings") { store.saveSettings(snapshot) }
    }

    /** Keeps where he put [photo]'s points. */
    fun keepPoints(sha: String, chosen: List<ComparePoint>) {
        points = points + (sha to chosen)
        val snapshot = points
        persist("points") { store.savePoints(snapshot) }
    }

    /** A GPS fix heard: a step of his walk, if sure enough and not where he already was. */
    private fun walked(lat: Double, lng: Double, accuracy: Float) {
        if (accuracy > Trail.ACCURACY_M) return
        val now = System.currentTimeMillis()
        val added = Trail.add(trail, Trail.point(lat, lng, now))
        if (added === trail) return
        trail = Trail.recent(added, now)
        if (now - trailSaved >= TRAIL_SAVE_MS) saveTrail()
    }

    /** Keeps his walk for the map after a restart; not before the walk kept earlier is read, which this would undo. */
    fun saveTrail() {
        if (!started) return
        trailSaved = System.currentTimeMillis()
        val snapshot = Trail.recent(trail, trailSaved)
        persist("walk trail") { store.saveTrail(snapshot) }
    }

    /** While the app is in front, polls inbox/ every few seconds for newly pushed list or key files. */
    fun watch(on: Boolean) {
        watching?.cancel()
        watching = if (!on) null else scope.launch {
            var transferTicks = 0
            while (isActive) {
                delay(INBOX_MS)
                if (loadJob?.isActive == true) continue
                val state = withContext(Dispatchers.IO) {
                    when {
                        store.inboxTransferInProgress() && transferTicks < 5 -> 1
                        store.inboxWaiting() -> 2
                        else -> 0
                    }
                }
                when (state) {
                    1 -> transferTicks += 1
                    2 -> {
                        transferTicks = 0
                        load().join()
                    }
                    else -> transferTicks = 0
                }
            }
        }
    }

    fun toggleSkip(photo: Photo) {
        val next = !(marks[photo.sha256]?.skipped ?: false)
        answer(photo) { mark, at -> mark.copy(skipped = next, skippedAt = at) }
        Journal.event("photo.skip", "sha" to photo.sha256.take(12), "on" to next, "kind" to favoriteKind(photo).name.lowercase())
        if (next) runCacheMaintenance(runOrphans = true)
    }

    fun toggleFavorite(photo: Photo) {
        val next = !(marks[photo.sha256]?.favorite ?: false)
        answer(photo) { mark, at -> mark.copy(favorite = next, favoriteAt = at) }
        Journal.event("photo.favorite", "sha" to photo.sha256.take(12), "on" to next, "kind" to favoriteKind(photo).name.lowercase())
        if (next) centerMapOn(photo, "favorite", showMap = false)
    }

    /** Changes one answer on [photo], given now: whichever he gave last, here or on the Rephoto map, wins. */
    private fun answer(photo: Photo, change: (Mark, Long) -> Mark) {
        putMarks(marks + (photo.sha256 to change(marks[photo.sha256] ?: Mark(), System.currentTimeMillis())))
        saveMarks()
    }

    /**
     * Marks that the user stands where [photo] was taken: updates placement from live GPS fix and writes a note
     *. Refused, saying why, without a fix of the last [HERE_FRESH_MS] within [HERE_WORST_M].
     */
    fun markHere(photo: Photo): String? {
        val fix = where.location ?: run {
            Journal.event("photo.here", "sha" to photo.sha256.take(12), "action" to "refused", "reason" to "no_gps")
            return "Here needs a GPS fix, and there is none yet."
        }
        val seconds = ((SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos) / 1_000_000_000).toInt()
        if (seconds * 1_000L > HERE_FRESH_MS) {
            Journal.event("photo.here", "sha" to photo.sha256.take(12), "action" to "refused", "reason" to "stale", "age_s" to seconds)
            return "Here needs a GPS fix from the last ${HERE_FRESH_MS / 1_000}s; the last came ${Format.seconds(seconds)} ago."
        }
        if (fix.accuracy > HERE_WORST_M) {
            Journal.event("photo.here", "sha" to photo.sha256.take(12), "action" to "refused", "reason" to "inaccurate", "acc_m" to Journal.round1(fix.accuracy.toDouble()))
            return "Here needs a GPS fix within ${Format.distance(HERE_WORST_M.toDouble())}; this one is \u00B1${Format.distance(fix.accuracy.toDouble())}."
        }
        addHere(photo, fix.latitude, fix.longitude, fix.accuracy)
        return null
    }

    /** Takes back his Here mark on [photo]. */
    fun undoHere(photo: Photo) = addHere(photo, null, null, null)

    private fun addHere(photo: Photo, lat: Double?, lng: Double?, accuracy: Float?) {
        val now = ZonedDateTime.now()
        val mark = HereMark(
            id = "${photo.sha256.take(12)}_${now.format(NAME)}", old = photo.sha256,
            at = now.toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME), lat = lat, lng = lng, accuracy = accuracy,
        )
        val (gpsLat, gpsLng) = photo.gps
        val movedM = if (lat != null && lng != null) Geo.meters(lat, lng, gpsLat, gpsLng) else null
        Journal.i(
            if (lat == null || lng == null) "here: taken back on ${photo.sha256.take(12)}"
            else "here: ${photo.sha256.take(12)} at ±${"%.0f".format(accuracy)} m, ${"%.0f".format(movedM)} m from its GPS",
        )
        Journal.event(
            "photo.here",
            "sha" to photo.sha256.take(12),
            "action" to if (lat == null || lng == null) "undo" else "set",
            "acc_m" to accuracy?.let { Journal.round1(it.toDouble()) },
            "moved_m" to movedM?.let { Journal.round1(it) },
        )
        heres = heres + mark
        here = latestHere(heres)
        place()
        saveHeres()
        noteHeres()
    }

    /** The list's photos and his new spots it lacks, each where his latest Here mark puts it. */
    private fun place() {
        val combined = withBases(listed, bases)
        photos = if (here.isEmpty()) combined else combined.map { placed(it, here[it.sha256]) }
        bySha = indexBySha(photos)
    }

    private fun indexBySha(list: List<Photo>): Map<String, Photo> {
        val map = HashMap<String, Photo>(list.size * 4 / 3 + 1)
        for (photo in list) map[photo.sha256] = photo
        return map
    }

    private fun distinctBySha(raw: List<Photo>): List<Photo> {
        if (raw.size <= 1) return raw
        val seen = HashSet<String>(raw.size * 4 / 3 + 1)
        var duplicateAt = -1
        for (i in raw.indices) {
            if (!seen.add(raw[i].sha256)) {
                duplicateAt = i
                break
            }
        }
        if (duplicateAt < 0) return raw
        val out = ArrayList<Photo>(raw.size)
        for (i in 0 until duplicateAt) out += raw[i]
        for (i in duplicateAt + 1 until raw.size) {
            val photo = raw[i]
            if (seen.add(photo.sha256)) out += photo
        }
        return out
    }

    private fun saveHeres() {
        val snapshot = heres
        persist("Here marks") { store.saveHeres(snapshot) }
    }

    /** Writes the note of each Here mark that lacks one. A note that fails is tried again at the next start or press. */
    private fun noteHeres() {
        val due = heres.filter { !it.noted && it.id !in notingHere }
        if (due.isEmpty()) return
        val ids = due.mapTo(HashSet()) { it.id }
        notingHere += ids
        scope.launch {
            val noted = withContext(writer) {
                due.mapNotNullTo(HashSet()) { mark ->
                    runCatching { Capture.hereNote(context, mark) }
                        .onFailure { Journal.w("could not write the note of Here mark ${mark.id}", it) }
                        .map { mark.id }.getOrNull()
                }
            }
            notingHere -= ids
            if (noted.isEmpty()) return@launch
            heres = heres.map { if (it.id in noted) it.copy(noted = true) else it }
            saveHeres()
        }
    }

    private fun putMarks(map: Map<String, Mark>) {
        marks = map
        favorites = map.filterValues { it.favorite }.keys
    }

    private fun saveMarks() {
        val snapshot = marks
        persist("marks") { store.saveMarks(snapshot) }
        scheduleMarksBackup()
    }

    private fun scheduleMarksBackup() {
        marksBackupJob?.cancel()
        val snapshot = marks
        marksBackupJob = scope.launch(writer) {
            delay(MARKS_BACKUP_MS)
            runCatching { Capture.marksBackup(context, snapshot) }
                .onFailure { Journal.w("could not mirror marks to Documents/Rephoto", it) }
        }
    }

    /** Saves the shot to DCIM/Camera, persists retakes.json and the pairing note durably before launching alignment. */
    suspend fun keepRetake(
        photo: Photo,
        shot: File,
        fix: Location?,
        heading: Double?,
        zoom: Float,
        focal35: Int?,
        stand: StandNote?,
        captureStartMs: Long? = null,
        captureMs: Long? = null,
    ): Retake {
        val keepStart = SystemClock.elapsedRealtime()
        val now = ZonedDateTime.now()
        val id = "IMG_" + now.format(NAME)
        val seaLevel = withContext(Dispatchers.IO) { Capture.seaLevel(context, fix) }
        val (uri, sha) = withContext(Dispatchers.IO) {
            Capture.tag(shot, now, heading, focal35, seaLevel)
            Capture.publishAndHash(context, shot, "$id.jpg", now)
        }
        val initial = Retake(
            id = id, old = photo.sha256, uri = uri.toString(),
            taken = now.toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            zoom = zoom, heading = heading, lat = fix?.latitude, lng = fix?.longitude, sha256 = sha, stand = stand,
        )
        val afterAdd = retakes + initial
        putRetakes(afterAdd)
        val noted = withContext(writer) {
            store.saveRetakes(afterAdd)
            val ok = runCatching { Capture.note(context, initial) }
                .onFailure { Journal.w("could not write the note of ${initial.id}", it) }
                .isSuccess
            if (ok) {
                store.saveRetakes(afterAdd.map { if (it.id == id) it.copy(noted = true) else it })
            }
            ok
        }
        val finalRetake = if (noted) initial.copy(noted = true) else initial
        if (noted) putRetakes(retakes.map { if (it.id == id) finalRetake else it })
        noteRetakes()
        val keepMs = SystemClock.elapsedRealtime() - keepStart
        val distM = fix?.let { Geo.meters(it.latitude, it.longitude, photo.lat, photo.lng) }
        Journal.i(
            "retake saved: $id of ${photo.sha256.take(12)}, zoom $zoom, focal35 $focal35, heading ${heading?.let { "%.1f".format(it) }}, " +
                "GPS ±${fix?.accuracy?.let { "%.0f".format(it) }} m, ${distM?.let { "%.0f".format(it) }} m from the old photo's place, " +
                "altitude ${seaLevel?.let { "%.1f".format(it) }} m above sea level, ${fix?.takeIf { it.hasAltitude() }?.let { "%.1f".format(it.altitude) }} m above the ellipsoid, " +
                "stand ${stand?.let { "right %+.2f m, up %+.2f m, ahead %+.2f m, score %.3f, rival %.3f, ${if (it.sure) "sure" else "not sure"}, %d ms before".format(it.right, it.up, it.ahead, it.score, it.rival, it.age) } ?: "-"}",
        )
        Journal.event(
            "retake.saved",
            "id" to id,
            "sha" to photo.sha256.take(12),
            "zoom" to Journal.round2(zoom.toDouble()),
            "focal35" to focal35,
            "heading" to heading?.let(Journal::round1),
            "acc_m" to fix?.takeIf { it.hasAccuracy() }?.let { Journal.round1(it.accuracy.toDouble()) },
            "dist_m" to distM?.let(Journal::round1),
            "capture_start_ms" to captureStartMs,
            "capture_ms" to captureMs,
            "keep_ms" to keepMs,
            "stand_sure" to stand?.sure,
            "stand_right_cm" to stand?.let { (it.right * 100.0).toInt() },
            "stand_up_cm" to stand?.let { (it.up * 100.0).toInt() },
            "stand_ahead_cm" to stand?.let { (it.ahead * 100.0).toInt() },
        )
        align(finalRetake, photo, { focal35 }) { side -> Images.decode(shot, side) }.invokeOnCompletion { shot.delete() }
        return finalRetake
    }

    /**
     * Saves a new spot to DCIM/Camera, persists bases.json, marks.json, and its note durably before
     * storing/shrinking its cached copy in `files/photos/`.
     */
    suspend fun keepBase(
        shot: File,
        at: Location?,
        spot: Spot?,
        heading: Double?,
        pitch: Double?,
        roll: Double?,
        zoom: Float,
        focal35: Int?,
        captureStartMs: Long? = null,
        captureMs: Long? = null,
    ): Base {
        val keepStart = SystemClock.elapsedRealtime()
        val now = ZonedDateTime.now()
        val id = "IMG_" + now.format(NAME)
        val seaLevel = withContext(Dispatchers.IO) { Capture.seaLevel(context, at) }
        val accuracy = at?.takeIf { it.hasAccuracy() }?.accuracy
        val initialBase = withContext(Dispatchers.IO) {
            Capture.tag(shot, now, heading, focal35, seaLevel, accuracy)
            val (uri, sha) = Capture.publishAndHash(context, shot, "$id.jpg", now)
            val (width, height) = Images.upright(shot)
            val size = shot.length()
            Base(
                id = id, sha256 = sha, uri = uri.toString(), taken = now.toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                lat = at?.latitude, lng = at?.longitude, accuracy = accuracy,
                fixes = spot?.fixes ?: 0, steadySeconds = spot?.seconds ?: 0, altitude = seaLevel,
                heading = heading, pitch = pitch, roll = roll, zoom = zoom, focal35 = focal35,
                width = width, height = height, size = size, camera = Build.MODEL,
            )
        }
        val nextBases = bases + initialBase
        val nextMarks = marks + (initialBase.sha256 to (marks[initialBase.sha256] ?: Mark()).copy(favorite = true, favoriteAt = System.currentTimeMillis()))
        bases = nextBases
        putMarks(nextMarks)
        place()
        val noted = withContext(writer) {
            store.saveBases(nextBases)
            runCatching { store.saveMarks(nextMarks) }
                .onFailure { Journal.w("could not save new spot star to marks.json", it) }
            val ok = runCatching { Capture.baseNote(context, initialBase) }
                .onFailure { Journal.w("could not write the note of new spot ${initialBase.id}", it) }
                .isSuccess
            if (ok) {
                store.saveBases(nextBases.map { if (it.id == id) it.copy(noted = true) else it })
            }
            ok
        }
        val base = if (noted) initialBase.copy(noted = true) else initialBase
        if (noted) bases = bases.map { if (it.id == id) base else it }
        scheduleMarksBackup()
        noteBases()

        val originalFile = store.original(base.sha256)
        val storedLocally = withContext(Dispatchers.IO) {
            runCatching {
                synchronized(PhotoLocks.forSha(base.sha256)) {
                    try {
                        Files.move(
                            shot.toPath(),
                            originalFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                    } catch (_: Exception) {
                        writeAtomically(originalFile) { out -> shot.inputStream().use { it.copyTo(out) } }
                    }
                }
            }.onFailure { Journal.w("could not store cached copy of new spot $id", it) }
                .isSuccess.also { shot.delete() }
        }
        if (storedLocally) {
            downloads.recordNewSpot(base.sha256, originalFile.length(), hasThumb = false, shrunk = false)
            scope.launch(Dispatchers.IO) {
                val sha = base.sha256
                var finalBytes = originalFile.length()
                var verified = false
                synchronized(PhotoLocks.forSha(sha)) {
                    runCatching {
                        Copies.shrink(originalFile)
                        verified = true
                    }.onFailure { Journal.w("could not shrink the copy of $id", it) }
                    runCatching { Thumbs.make(originalFile, store.thumb(sha)) }
                        .onFailure { Journal.w("could not make the thumbnail of $id", it) }
                    finalBytes = originalFile.length()
                }
                withContext(Dispatchers.Main) {
                    if (store.thumb(sha).isFile) downloads.markThumbPresent(sha)
                    if (verified) downloads.markShrunk(sha, finalBytes)
                    onCacheChanged()
                }
            }
        }
        val keepMs = SystemClock.elapsedRealtime() - keepStart
        Journal.i(
            "new spot saved: $id, ${base.sha256.take(12)}, ${base.width}x${base.height}, zoom $zoom, focal35 $focal35, " +
                "heading ${heading?.let { "%.1f".format(it) }}, pitch ${pitch?.let { "%.1f".format(it) }}, roll ${roll?.let { "%.1f".format(it) }}, " +
                "place ±${base.accuracy?.let { "%.0f".format(it) }} m from ${base.fixes} fixes over ${base.steadySeconds} s",
        )
        Journal.event(
            "new_spot.saved",
            "id" to id,
            "sha" to base.sha256.take(12),
            "zoom" to Journal.round2(zoom.toDouble()),
            "focal35" to focal35,
            "acc_m" to base.accuracy?.let { Journal.round1(it.toDouble()) },
            "fixes" to base.fixes,
            "steady_s" to base.steadySeconds,
            "heading" to heading?.let(Journal::round1),
            "pitch" to pitch?.let(Journal::round1),
            "roll" to roll?.let(Journal::round1),
            "w" to base.width,
            "h" to base.height,
            "capture_start_ms" to captureStartMs,
            "capture_ms" to captureMs,
            "keep_ms" to keepMs,
        )
        return base
    }

    private fun saveBases() {
        val snapshot = bases
        persist("new spots") { store.saveBases(snapshot) }
    }

    /** Writes the note of each new spot that lacks one. A note that fails is tried again at the next start or shot. */
    private fun noteBases() {
        val due = bases.filter { !it.noted && it.id !in notingBase }
        if (due.isEmpty()) return
        val ids = due.mapTo(HashSet()) { it.id }
        notingBase += ids
        scope.launch {
            val noted = withContext(writer) {
                due.mapNotNullTo(HashSet()) { base ->
                    runCatching { Capture.baseNote(context, base) }
                        .onFailure { Journal.w("could not write the note of new spot ${base.id}", it) }
                        .map { base.id }.getOrNull()
                }
            }
            notingBase -= ids
            if (noted.isEmpty()) return@launch
            bases = bases.map { if (it.id in noted) it.copy(noted = true) else it }
            saveBases()
        }
    }

    /** Writes the note of each retake that lacks one: one just taken, or taken before the app wrote notes. A note that
     * fails is tried again at the next start or retake. */
    private fun noteRetakes() {
        val due = retakes.filter { !it.noted && it.id !in noting }
        if (due.isEmpty()) return
        val ids = due.mapTo(HashSet()) { it.id }
        noting += ids
        scope.launch {
            val noted = withContext(writer) {
                due.mapNotNullTo(HashSet()) { retake ->
                    runCatching { Capture.note(context, retake) }
                        .onFailure { Journal.w("could not write the note of ${retake.id}", it) }
                        .map { retake.id }.getOrNull()
                }
            }
            noting -= ids
            if (noted.isEmpty()) return@launch
            putRetakes(retakes.map { if (it.id in noted) it.copy(noted = true) else it })
            saveRetakes()
        }
    }

    /** Brings back, from their notes in Documents/Rephoto, the retakes the app lacks but for his not-a-matches. */
    private fun bringBackRetakes() = scope.launch {
        val have = retakes.mapTo(HashSet()) { "${it.id}.jpg" }
        val found = withContext(Dispatchers.IO) {
            runCatching {
                val notes = Capture.notes(context).filter { it.retake !in have }
                notes to Capture.photos(context, notes.map { it.retake })
            }
        }.onFailure { Journal.w("could not read the retakes' notes", it) }.getOrNull() ?: return@launch
        val lost = lostRetakes(found.first, found.second, retakes, listing?.notMatches.orEmpty())
        if (lost.isEmpty()) return@launch
        Journal.i("brought back ${lost.size} retakes from their notes: ${lost.joinToString { it.id }}")
        putRetakes(oldestFirst(retakes + lost))
        saveRetakes()
    }

    /** Whether the retake is being aligned now. */
    fun aligning(id: String) = id in aligningNow

    /** Aligns the retake again, from its copy in DCIM: after the old photo's download, or after a failure. */
    fun realign(retake: Retake, photo: Photo) {
        putRetakes(retakes.map { if (it.id == retake.id) it.copy(align = null) else it })
        val uri = Uri.parse(retake.uri)
        align(retake, photo, { Capture.focal35(context, uri) }) { side -> Images.decode(context, uri, side) }
    }

    /** [focal35] reads the retake's 35 mm equivalent focal length, on the aligning thread. */
    private fun align(retake: Retake, photo: Photo, focal35: () -> Int?, shot: (Int) -> Bitmap): Job = scope.launch {
        aligningNow += retake.id
        val started = SystemClock.elapsedRealtime()
        val result = try {
            withContext(Dispatchers.Default) {
                runCatching { Align.run(store.original(photo.sha256), photo.width to photo.height, photo.fov, focal35(), shot, store.aligned(retake.id)) }
                    .getOrElse { Alignment(0, 0, 0.0, 0.0, good = false, problem = it.message ?: it.javaClass.simpleName, version = Align.VERSION) }
            }
        } finally {
            aligningNow -= retake.id
        }
        putRetakes(retakes.map { if (it.id == retake.id) it.copy(align = result) else it })
        saveRetakes()
        val alignMs = SystemClock.elapsedRealtime() - started
        Journal.i("aligned ${retake.id} in $alignMs ms: $result")
        Journal.event(
            "retake.aligned",
            "id" to retake.id,
            "sha" to photo.sha256.take(12),
            "ms" to alignMs,
            "good" to result.good,
            "inliers" to result.inliers,
            "matches" to result.matches,
            "coverage" to Journal.round2(result.coverage),
            "method" to result.method,
            "turn" to result.turn?.let(Journal::round1),
            "tilt" to result.tilt?.let(Journal::round1),
            "roll" to result.roll?.let(Journal::round1),
            "scale" to result.scale?.let(Journal::round2),
            "problem" to result.problem,
        )
    }

    private fun putRetakes(list: List<Retake>) {
        retakes = list
        val next = list.mapTo(HashSet()) { it.old }
        if (next != retaken) retaken = next
    }

    private fun saveRetakes() {
        val snapshot = retakes
        persist("retakes") { store.saveRetakes(snapshot) }
    }

    private companion object {
        const val INBOX_MS = 3_000L
        val NAME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmssSSS")
        /** Here takes a GPS fix no older than this, so it is where he stands now. */
        const val HERE_FRESH_MS = 30_000L
        /** Nor one less sure than this, m: a fix from the phone network can be a kilometre off. */
        const val HERE_WORST_M = 50f
        /** His walk is saved at most this often while he walks, and when the app leaves the front. */
        const val TRAIL_SAVE_MS = 60_000L
        const val CACHE_SAVE_MS = 2_000L
        const val MARKS_BACKUP_MS = 2_000L
    }
}
