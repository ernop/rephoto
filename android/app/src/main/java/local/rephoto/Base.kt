package local.rephoto

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A new spot: a photo he took in the app to retake later, a favorite from the moment it is taken. A normal
 * photo in DCIM/Camera; until a new library list carries it, the
 * app lists it itself from here, with the copy it keeps, so it is on the map at once. Kept in the app's bases.json,
 * and each one a note in Documents/Rephoto/base/.
 */
@Serializable
data class Base(
    /** Its file name in DCIM/Camera, without ".jpg", and its note's. */
    val id: String,
    @SerialName("sha256") val sha256: String,
    /** The photo in MediaStore. */
    val uri: String,
    /** Local time with its UTC offset. */
    val taken: String,
    /** Where he stood: his fixes while he held still, averaged ([steady]); null without a fix. */
    val lat: Double? = null,
    val lng: Double? = null,
    /** The best of those fixes' accuracy, m: their errors move together over seconds, so the average is no surer. */
    val accuracy: Float? = null,
    /** How many fixes the place averages, and over how many seconds. */
    val fixes: Int = 0,
    @SerialName("steady_seconds") val steadySeconds: Int = 0,
    /** Height above sea level, m. */
    val altitude: Double? = null,
    /** The true compass heading the camera looked along, degrees. */
    val heading: Double? = null,
    /** Degrees the camera looked above the horizon, below it negative. */
    val pitch: Double? = null,
    /** Degrees the phone was turned clockwise from level, as he saw its screen; the horizon in the photo leans the other way. */
    val roll: Double? = null,
    val zoom: Float,
    /** The 35 mm equivalent focal length, the zoom in it, as its EXIF says. */
    val focal35: Int? = null,
    /** Upright. */
    val width: Int,
    val height: Int,
    val size: Long,
    val camera: String? = null,
    /** Its note is in Documents/Rephoto/base/ (Capture.baseNote). */
    val noted: Boolean = false,
) {
    /** As the list would have it, so Browse, the map and the camera take it like any old photo; null without a place. */
    fun asPhoto(): Photo? {
        val lat = lat ?: return null
        val lng = lng ?: return null
        val aspect = width.toDouble() / height
        return Photo(
            sha256 = sha256, fileId = "", lat = lat, lng = lng, radius = accuracy?.roundToInt(), placedBy = PlacedBy.FIX,
            fixAge = 0, taken = taken, bearing = heading, fov = focal35?.let { Sight.angleAcross(it.toDouble(), aspect) },
            width = width, height = height, camera = camera, size = size,
        )
    }
}

/** A new spot's note in Documents/Rephoto/base/. Every field is written,
 * nulls too. */
@Serializable
data class BaseNote(
    /** Its file name in DCIM/Camera. */
    val photo: String,
    val sha256: String,
    val taken: String,
    val lat: Double?,
    val lng: Double?,
    val accuracy: Float?,
    val fixes: Int,
    @SerialName("steady_seconds") val steadySeconds: Int,
    val altitude: Double?,
    val heading: Double?,
    val pitch: Double?,
    val roll: Double?,
    val zoom: Float,
    val focal35: Int?,
) {
    companion object {
        fun of(base: Base) = BaseNote(
            "${base.id}.jpg", base.sha256, base.taken, base.lat, base.lng, base.accuracy, base.fixes, base.steadySeconds,
            base.altitude, base.heading, base.pitch, base.roll, base.zoom, base.focal35,
        )
    }
}

/** [listed], then each new spot with a place that it lacks, so an older list keeps it. */
fun withBases(listed: List<Photo>, bases: List<Base>): List<Photo> {
    if (bases.isEmpty()) return listed
    val candidates = bases.mapNotNull { it.asPhoto() }
    if (candidates.isEmpty()) return listed
    val wanted = candidates.mapTo(HashSet()) { it.sha256 }
    for (photo in listed) {
        if (photo.sha256 in wanted && wanted.remove(photo.sha256) && wanted.isEmpty()) return listed
    }
    val added = ArrayList<Photo>(wanted.size)
    val seen = HashSet<String>(wanted.size)
    for (photo in candidates) {
        if (photo.sha256 in wanted && seen.add(photo.sha256)) added += photo
    }
    if (added.isEmpty()) return listed
    return ArrayList<Photo>(listed.size + added.size).apply {
        addAll(listed)
        addAll(added)
    }
}

/** One GPS fix: where, how sure, m, when, ms on the phone's clock since it started, and how fast it moved, m/s. */
data class GpsFix(val lat: Double, val lng: Double, val accuracy: Float, val atMs: Long, val speed: Float? = null)

/** Where he stood: [fixes] fixes over [seconds] averaged, as sure as the best of them, [accuracy] m. */
data class Spot(val lat: Double, val lng: Double, val accuracy: Float, val fixes: Int, val seconds: Int)

/**
 * Where he stands, from his fixes of the last [STEADY_MS], newest last: the newest and those before it that agree with
 * it within either one's accuracy, back to the first that does not or that moved faster than [STILL_MPS], where he was
 * still walking. Averaged with each fix weighted by its accuracy squared, so a poor fix counts for little. Null
 * without a fix.
 */
fun steady(fixes: List<GpsFix>): Spot? {
    val newest = fixes.lastOrNull() ?: return null
    val held = arrayListOf(newest)
    for (fix in fixes.asReversed().drop(1)) {
        if (newest.atMs - fix.atMs > STEADY_MS) break
        if ((fix.speed ?: 0f) > STILL_MPS) break
        val apart = Geo.meters(fix.lat, fix.lng, newest.lat, newest.lng)
        if (apart > maxOf(fix.accuracy, newest.accuracy)) break
        held += fix
    }
    var lat = 0.0
    var lng = 0.0
    var weights = 0.0
    for (fix in held) {
        val weight = 1.0 / (fix.accuracy.toDouble().coerceAtLeast(1.0).let { it * it })
        lat += fix.lat * weight
        lng += fix.lng * weight
        weights += weight
    }
    return Spot(
        lat / weights, lng / weights, held.minOf { it.accuracy }, held.size,
        ((newest.atMs - held.last().atMs) / 1_000).toInt(),
    )
}

/** Fixes older than this before the newest do not count: where he stood then is not where he stands. */
const val STEADY_MS = 30_000L

/** A fix faster than this, m/s, was taken walking: a slow walk is about 1. */
const val STILL_MPS = 0.5f

/**
 * Which way the back camera looks up or down, and how far the phone is turned from level, from where the world's up
 * points in the phone's own axes ([upX] across the screen, [upY] along it, [upZ] out of it): (pitch, roll), degrees.
 * Pitch is above the horizon; roll is clockwise as he sees the screen, from the nearest way of holding it, upright or
 * sideways, so -45 to 45.
 */
fun attitude(upX: Double, upY: Double, upZ: Double): kotlin.Pair<Double, Double> {
    // The camera looks along the phone's -z.
    val pitch = Math.toDegrees(asin((-upZ).coerceIn(-1.0, 1.0)))
    val turned = -Math.toDegrees(atan2(upX, upY))
    val roll = turned - 90.0 * Math.round(turned / 90.0)
    // + 0.0 turns -0.0 into 0.0 so a level phone never reads "-0°".
    return (pitch + 0.0) to (roll + 0.0)
}
