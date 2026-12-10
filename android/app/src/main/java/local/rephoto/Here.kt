package local.rephoto

import java.time.OffsetDateTime
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

/**
 * His word that an old photo was taken where he stands, or, with no place, his taking that back. Kept in
 * the app's here.json, and each one a note in Documents/Rephoto/here/.
 */
@Serializable
data class HereMark(
    /** Its note's file name in Documents/Rephoto/here/, without ".json". */
    val id: String,
    /** The old photo's SHA-256. */
    val old: String,
    /** When he pressed it: local time with its UTC offset. */
    val at: String,
    /** Where he stood; null where he took his mark back. */
    val lat: Double?,
    val lng: Double?,
    /** His GPS fix's accuracy, m. */
    val accuracy: Float?,
    /** Its note is in Documents/Rephoto/here/ (Capture.hereNote). */
    val noted: Boolean = false,
)

/** A Here mark serialized to JSON. Every field is written, nulls too: a note without lat cannot be read. */
@Serializable
data class HereNote(val old: String, val at: String, val lat: Double?, val lng: Double?, val accuracy: Float?) {
    companion object {
        fun of(mark: HereMark) = HereNote(mark.old, mark.at, mark.lat, mark.lng, mark.accuracy)
    }
}

/** His latest Here mark of each photo, by SHA-256, a taking back included: the later by its time, else by its order. */
fun latestHere(marks: List<HereMark>): Map<String, HereMark> {
    val latest = HashMap<String, HereMark>()
    for (mark in marks) {
        val had = latest[mark.old]
        if (had == null || !OffsetDateTime.parse(mark.at).isBefore(OffsetDateTime.parse(had.at))) latest[mark.old] = mark
    }
    return latest
}

/**
 * [photo] where the latest Here mark puts it immediately, without waiting for the next inbox push:
 * his fix was. Taken back where the list had his mark, it goes to its own GPS until the next list says where; taken
 * back otherwise, it stays where the list has it.
 */
fun placed(photo: Photo, mark: HereMark?): Photo = when {
    mark == null -> photo
    mark.lat != null && mark.lng != null -> photo.copy(
        lat = mark.lat, lng = mark.lng, radius = mark.accuracy?.roundToInt(), placedBy = PlacedBy.HERE,
        recorded = photo.gps.toList(), path = null,
    )
    photo.placedBy == PlacedBy.HERE -> photo.copy(
        lat = photo.gps.first, lng = photo.gps.second, radius = null,
        placedBy = if (photo.historic) PlacedBy.PROPOSED else PlacedBy.FIX, recorded = null, path = null,
    )
    else -> photo
}

/** What put [photo] where it is, and how long before the shutter its own fix was, for its facts. */
fun placedWords(photo: Photo): String {
    val fix = photo.fixAge?.let { age -> if (age < 0) "fix ${Format.seconds(-age)} after it" else "fix ${Format.seconds(age)} old" }
    return when (photo.placedBy) {
        PlacedBy.TRACK -> "By a GPS track" + (fix?.let { "; $it" } ?: "")
        PlacedBy.BETWEEN -> "Between your fixes" + (fix?.let { "; $it" } ?: "")
        PlacedBy.RETAKE -> "Where you retook it"
        PlacedBy.HERE -> "Where you pressed Here"
        PlacedBy.PROPOSED -> "Proposed from its caption; not checked there yet"
        else -> when {
            fix != null -> "By its GPS $fix"
            photo.radius != null -> "By its GPS fix (device accuracy; time unknown)"
            else -> "Its GPS fix's time is unknown"
        }
    }
}

/** Non-GPS placement provenance for Browse's detail facts; null for a normal GPS fix. */
fun placeNote(photo: Photo): String? = when (photo.placedBy) {
    PlacedBy.TRACK -> "From GPS track"
    PlacedBy.BETWEEN -> "Between fixes"
    PlacedBy.RETAKE -> "From retake"
    PlacedBy.HERE -> "Set by Here"
    PlacedBy.PROPOSED -> "Proposed from caption"
    else -> null
}
