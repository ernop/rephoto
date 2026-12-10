package local.rephoto

import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

/** A step of his walk: where, to 11 cm, and when, ms since 1970; [gap] where no line joins it to the step before. */
@Serializable
data class TrailPoint(val lat: Double, val lng: Double, val at: Long, val gap: Boolean = false)

/**
 * His walk of the last hour, which the map draws faintly, fading as it gets older: the GPS fixes the app
 * hears every second while it is in front. While it is not, the walk has a gap: GPSLogger's track, which has those
 * times, is in GPSLogger's own folder, which no other app may read.
 */
object Trail {
    /** How long the map shows a step. */
    const val KEEP_MS = 60 * 60_000L

    /** A fix less sure than this, m, is left out, so the line does not zigzag across the street. */
    const val ACCURACY_M = 25f

    /** A fix closer than this to the last step, m, adds nothing, so standing still draws no scribble. */
    const val STEP_M = 5.0

    /** A fix more than this long after the last step and this far from it starts a new line: what lay between is not known. */
    const val GAP_MS = 30_000L
    const val GAP_M = 25.0

    /** The newest step's opacity; it fades evenly to nothing at [KEEP_MS]. */
    const val STRONGEST = 0.6

    /** The line fades in steps of this age, a stretch of it each, as the map can fade a line only stretch by stretch. */
    const val FADE_MS = 60_000L

    fun point(lat: Double, lng: Double, at: Long) = TrailPoint(sixPlaces(lat), sixPlaces(lng), at)

    /** [trail] with [point] after it, or [trail] itself when the point adds nothing. */
    fun add(trail: List<TrailPoint>, point: TrailPoint): List<TrailPoint> {
        val last = trail.lastOrNull() ?: return listOf(point)
        val meters = Geo.meters(last.lat, last.lng, point.lat, point.lng)
        if (meters < STEP_M) return trail
        return trail + point.copy(gap = point.at - last.at > GAP_MS && meters > GAP_M)
    }

    /** The steps of the last [KEEP_MS] before [now]. */
    fun recent(trail: List<TrailPoint>, now: Long): List<TrailPoint> {
        val first = trail.indexOfFirst { now - it.at <= KEEP_MS }
        return when (first) {
            -1 -> emptyList()
            0 -> trail
            else -> trail.subList(first, trail.size).toList()
        }
    }

    /** The line's opacity where he was [ageMs] ago. */
    fun strength(ageMs: Long): Double = STRONGEST * (1 - ageMs.toDouble() / KEEP_MS).coerceIn(0.0, 1.0)

    /**
     * The walk at [now] as GeoJSON lines: a stretch for each [FADE_MS] of age, its opacity "o" that of its middle, each
     * starting where the one before ends, and none across a gap.
     */
    fun geoJson(trail: List<TrailPoint>, now: Long): String = buildString {
        append("""{"type":"FeatureCollection","features":[""")
        var any = false
        var stretch = ArrayList<TrailPoint>()
        var fade = 0L
        fun close() {
            if (stretch.size < 2) return
            if (any) append(',')
            any = true
            append("""{"type":"Feature","geometry":{"type":"LineString","coordinates":[""")
            stretch.forEachIndexed { i, step ->
                if (i > 0) append(',')
                append('[').append(step.lng).append(',').append(step.lat).append(']')
            }
            val o = (strength(fade * FADE_MS + FADE_MS / 2) * 1000).roundToLong() / 1000.0
            append("""]},"properties":{"o":""").append(o).append("}}")
        }
        for (step in trail) {
            val age = now - step.at
            if (age > KEEP_MS) continue
            val its = age.coerceAtLeast(0) / FADE_MS
            if (step.gap || stretch.isEmpty()) {
                close()
                stretch = arrayListOf(step)
            } else if (its != fade) {
                val joint = stretch.last()
                close()
                stretch = arrayListOf(joint, step)
            } else {
                stretch.add(step)
            }
            fade = its
        }
        close()
        append("]}")
    }

    private fun sixPlaces(degrees: Double) = (degrees * 1e6).roundToLong() / 1e6
}
