package local.rephoto

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.location.Location
import android.location.altitude.AltitudeConverter
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

/** Records which old photo a retake retakes so external tools can pair them automatically. */
@Serializable
data class Note(
    /** The retake's file name in DCIM/Camera. */
    val retake: String,
    /** The retake's SHA-256 as saved, when the app hashed it. */
    val sha256: String? = null,
    /** The old photo's SHA-256. */
    val old: String,
    /** Local time with its UTC offset. */
    val taken: String,
    val zoom: Float,
    val heading: Double? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    /** What the position hint had found at the shot, when the old photo has distances. */
    val stand: StandNote? = null,
) {
    /** The retake this note records, its photo at [uri]; aligned again when its pair opens. */
    fun toRetake(uri: String) = Retake(
        id = retake.removeSuffix(".jpg"), old = old, uri = uri, taken = taken, zoom = zoom, heading = heading, lat = lat, lng = lng,
        sha256 = sha256, noted = true, stand = stand,
    )

    companion object {
        fun of(retake: Retake) = Note(
            retake = "${retake.id}.jpg", sha256 = retake.sha256, old = retake.old, taken = retake.taken,
            zoom = retake.zoom, heading = retake.heading, lat = retake.lat, lng = retake.lng, stand = retake.stand,
        )
    }
}

/**
 * The position hint's last fit at the shot (Stand) for comparing against offline 3D standpoint estimates
 * the retake: metres right of, above and ahead of the old camera, its score and rival, whether Move showed it, and
 * how many ms before the shot its frame was.
 */
@Serializable
data class StandNote(
    val right: Double,
    val up: Double,
    val ahead: Double,
    val score: Double,
    val rival: Double,
    val sure: Boolean,
    val age: Long,
) {
    companion object {
        fun of(s: Standing, now: Long) = StandNote(
            round(s.right, 100), round(s.up, 100), round(s.ahead, 100), round(s.score, 1000), round(s.rival, 1000), s.sure, now - s.at,
        )

        private fun round(value: Double, per: Int) = Math.round(value * per).toDouble() / per
    }
}

/** A retake is a normal photo saved under DCIM/Camera. */
object Capture {
    private val EXIF_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
    /** Saves notes under Documents/Rephoto/ for offline sync alongside DCIM. */
    private val NOTES = "${Environment.DIRECTORY_DOCUMENTS}/Rephoto"

    private val altitudes = AltitudeConverter()

    /** The fix's height above sea level, which EXIF's GPSAltitude means; null without one. Android's
     * Location.getAltitude, which CameraX writes there, is the height above the WGS84 ellipsoid, about 32 m lower
     * coastal areas. The phone's own geoid model converts it, with no network; it reads that model from
     * storage, so never on the main thread. */
    fun seaLevel(context: Context, fix: Location?): Double? {
        if (fix == null) return null
        if (fix.hasMslAltitude()) return fix.mslAltitudeMeters
        if (!fix.hasAltitude()) return null
        val copy = Location(fix)
        return try {
            altitudes.addMslAltitudeToLocation(context, copy)
            copy.mslAltitudeMeters
        } catch (e: IOException) {
            Journal.w("could not work out the height above sea level", e)
            null
        } catch (e: IllegalArgumentException) {
            Journal.w("could not work out the height above sea level", e)
            null
        }
    }

    /** Adds what the camera's EXIF lacks: the time and its UTC offset, the true heading the camera looked along, and
     * the 35 mm equivalent focal length with the zoom applied.
     * The zoom is in that focal length, so no DigitalZoomRatio may count it again. The altitude CameraX wrote, the
     * height above the ellipsoid, becomes the height above sea level, or goes when there is none. [accuracy], m, is
     * how sure the place is, where the app knows better than one fix (a new spot's). */
    fun tag(file: File, at: ZonedDateTime, heading: Double?, focal35: Int?, seaLevel: Double?, accuracy: Float? = null) {
        val exif = ExifInterface(file)
        val offset = if (at.offset.totalSeconds == 0) "+00:00" else at.offset.id
        if (exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) == null) {
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, at.format(EXIF_TIME))
        }
        for (tag in listOf(ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED)) {
            if (exif.getAttribute(tag) == null) exif.setAttribute(tag, offset)
        }
        if (heading != null) {
            exif.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF, "T")
            exif.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION, "${(heading * 100).roundToLong()}/100")
        }
        if (focal35 != null && focal35 > 0) {
            exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, focal35.toString())
            exif.setAttribute(ExifInterface.TAG_DIGITAL_ZOOM_RATIO, null)
        }
        if (seaLevel != null) {
            exif.setAltitude(seaLevel)
        } else {
            exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, null)
            exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, null)
        }
        if (accuracy != null) exif.setAttribute(ExifInterface.TAG_GPS_H_POSITIONING_ERROR, "${(accuracy * 10).roundToLong()}/10")
        exif.saveAttributes()
    }

    /** The 35 mm equivalent focal length [tag] wrote into the retake at [uri], or null: retakes before it have none. */
    fun focal35(context: Context, uri: Uri): Int? =
        context.contentResolver.openInputStream(uri)?.use { input ->
            ExifInterface(input).getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0)
        }?.takeIf { it > 0 }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun publish(context: Context, file: File, name: String, at: ZonedDateTime): Uri =
        publishAndHash(context, file, name, at).first

    /** Publishes [file] into DCIM/Camera and computes its SHA-256 in the same streaming pass. */
    fun publishAndHash(context: Context, file: File, name: String, at: ZonedDateTime): kotlin.Pair<Uri, String> {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
            put(MediaStore.Images.Media.DATE_TAKEN, at.toInstant().toEpochMilli())
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: error("The phone's photo store refused $name")
        val digest = MessageDigest.getInstance("SHA-256")
        write(context, uri, name) { out ->
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
            }
        }
        return uri to digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Writes Documents/Rephoto/<retake id>.json. An app needs no permission for its own files there. */
    fun note(context: Context, retake: Retake) = document(context, NOTES, "${retake.id}.json", Store.json.encodeToString(Note.of(retake)))

    /** The retakes' notes in Documents/Rephoto, read back; MediaStore shows an app with no media permission only the
     * files it wrote. One it cannot read is left out. Not on the main thread. */
    fun notes(context: Context): List<Note> {
        val resolver = context.contentResolver
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val notes = ArrayList<Note>()
        resolver.query(
            files, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE '%.json'", arrayOf("$NOTES/"), null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val uri = ContentUris.withAppendedId(files, cursor.getLong(0))
                runCatching { resolver.openInputStream(uri)?.use { Store.json.decodeFromString<Note>(it.readBytes().decodeToString()) } }
                    .onFailure { Journal.w("could not read the note ${cursor.getString(1)}", it) }
                    .getOrNull()?.let(notes::add)
            }
        }
        return notes
    }

    /** The photos named [names] the app saved to DCIM/Camera, their uris by file name. Not on the main thread. */
    fun photos(context: Context, names: Collection<String>): Map<String, String> {
        if (names.isEmpty()) return emptyMap()
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val found = HashMap<String, String>()
        for (chunk in names.distinct().chunked(500)) {
            context.contentResolver.query(
                images, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} IN (${chunk.joinToString { "?" }})",
                arrayOf("DCIM/Camera/") + chunk, null,
            )?.use { cursor ->
                while (cursor.moveToNext()) found[cursor.getString(1)] = ContentUris.withAppendedId(images, cursor.getLong(0)).toString()
            }
        }
        return found
    }

    /** Writes Documents/Rephoto/here/<mark id>.json in a separate subfolder from retake notes. */
    fun hereNote(context: Context, mark: HereMark) =
        document(context, "$NOTES/here", "${mark.id}.json", Store.json.encodeToString(HereNote.of(mark)))

    /** Writes Documents/Rephoto/base/<photo id>.json: a folder of its own too, as a new spot retakes nothing. */
    fun baseNote(context: Context, base: Base) =
        document(context, "$NOTES/base", "${base.id}.json", Store.json.encodeToString(BaseNote.of(base)))

    /** Mirrors marks to Documents/Rephoto/marks/marks.json away from note globs. */
    fun marksBackup(context: Context, marks: Map<String, Mark>) {
        val text = Store.marksJson.encodeToString<Map<String, Mark>>(marks.toSortedMap())
        upsertDocument(context, "$NOTES/marks", "marks.json", text)
    }

    private fun document(context: Context, folder: String, name: String, text: String) {
        val resolver = context.contentResolver
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        if (findDocument(resolver, files, folder, name) != null) return
        insertPendingDocument(resolver, files, folder, name, text)
    }

    private fun upsertDocument(context: Context, folder: String, name: String, text: String) {
        val resolver = context.contentResolver
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val existing = findDocument(resolver, files, folder, name)
        if (existing != null) {
            val wroteInPlace = runCatching {
                val out = resolver.openOutputStream(existing, "wt") ?: error("Could not open $name")
                out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            }.isSuccess
            if (wroteInPlace) return
            runCatching { resolver.delete(existing, null, null) }
        }
        insertPendingDocument(resolver, files, folder, name, text)
    }

    private fun insertPendingDocument(resolver: ContentResolver, collection: Uri, folder: String, name: String, text: String) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: error("The phone's file store refused $name")
        write(resolver, uri, name) { out -> out.write(text.toByteArray(Charsets.UTF_8)) }
    }

    private fun findDocument(resolver: ContentResolver, collection: Uri, folder: String, name: String): Uri? {
        resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.IS_PENDING),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf("$folder/", name),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                val size = cursor.getLong(1)
                val pending = cursor.getInt(2) != 0
                if (!pending && size > 0L) return uri
                runCatching { resolver.delete(uri, null, null) }
            }
        }
        return null
    }

    private fun write(context: Context, uri: Uri, name: String, fill: (java.io.OutputStream) -> Unit) =
        write(context.contentResolver, uri, name, fill)

    /** Fills a pending MediaStore entry and makes it visible, or deletes it. */
    private fun write(resolver: ContentResolver, uri: Uri, name: String, fill: (java.io.OutputStream) -> Unit) {
        try {
            val out = resolver.openOutputStream(uri) ?: error("Could not write $name")
            out.use(fill)
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }
}
