package local.rephoto

import java.time.LocalDate
import java.time.LocalTime
import java.time.Period
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

object Geo {
    private const val EARTH_M = 6_371_008.8

    fun meters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lng2 - lng1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * EARTH_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /** The compass bearing from the first place to the second, degrees from true north. */
    fun bearing(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lng2 - lng1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360) % 360
    }

    /** The turn from [from] to [to], degrees, -180 to 180: positive is clockwise, to the right. */
    fun turn(from: Double, to: Double): Double = ((to - from) % 360 + 540) % 360 - 180

    /** [corners] places [radius] m round [lat], [lng], as (lat, lng), the first again at the end: a ring for the map. */
    fun round(lat: Double, lng: Double, radius: Double, corners: Int = 64): List<Pair<Double, Double>> {
        val dLat = Math.toDegrees(radius / EARTH_M)
        val dLng = dLat / cos(Math.toRadians(lat))
        return (0..corners).map { i ->
            val angle = 2 * Math.PI * (i % corners) / corners
            lat + dLat * cos(angle) to lng + dLng * sin(angle)
        }
    }
}

object Format {
    private val POINTS = listOf("n", "ne", "e", "se", "s", "sw", "w", "nw")
    private val WEEKDAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    fun count(n: Int): String = String.format(Locale.US, "%,d", n)

    fun distance(meters: Double): String = when {
        meters < 999.5 -> "${meters.roundToInt()}m"
        meters < 9_950 -> String.format(Locale.US, "%.1fkm", meters / 1_000)
        else -> "${count((meters / 1_000).roundToInt())}km"
    }

    fun compass(degrees: Double): String = POINTS[(((degrees % 360 + 360) % 360) / 45).roundToInt() % 8]

    /** How far and which way, "320m ne"; "0m" alone, where a way means nothing. */
    fun away(meters: Double, bearing: Double): String =
        distance(meters).let { if (it == "0m") it else "$it ${compass(bearing)}" }

    /** The day of the week in three letters: Mon, Tue, Wed, Thu, Fri, Sat, Sun. */
    fun weekday(day: LocalDate): String = WEEKDAYS[day.dayOfWeek.value - 1]

    /** A date as %04d-%d-%d, the month and day without leading zeros: "2026-3-3". */
    fun date(day: LocalDate): String = String.format(Locale.US, "%04d-%d-%d", day.year, day.monthValue, day.dayOfMonth)

    /** Whole years from [from] to [to], then the days after the last anniversary. */
    fun since(from: LocalDate, to: LocalDate): Pair<Int, Int> {
        val years = Period.between(from, to).years
        return years to ChronoUnit.DAYS.between(from.plusYears(years.toLong()), to).toInt()
    }

    /** "10 years, 173 days"; "173 days" under a year. */
    fun span(from: LocalDate, to: LocalDate): String {
        val (years, days) = since(from, to)
        val dayText = if (days == 1) "1 day" else "${count(days)} days"
        return when (years) {
            0 -> dayText
            1 -> "1 year, $dayText"
            else -> "${count(years)} years, $dayText"
        }
    }

    fun years(from: LocalDate, to: LocalDate): Int = since(from, to).first

    fun megabytes(bytes: Long): String = "${count((bytes / 1_000_000.0).roundToInt())} MB"

    /** A span of seconds, in short: "40s", "4min", "2h 5min". */
    fun seconds(span: Int): String {
        if (span < 90) return "${span}s"
        val minutes = (span / 60.0).roundToInt()
        return if (minutes < 60) "${minutes}min" else "${minutes / 60}h ${minutes % 60}min"
    }

    fun zoom(ratio: Float): String = String.format(Locale.US, "%.1fx", ratio)

    fun percent(fraction: Double): String = "${(fraction * 100).roundToInt()}%"

    /** "2.3°" under ten degrees, "12°" from there. */
    fun degrees(angle: Double): String =
        if (abs(angle) < 9.95) String.format(Locale.US, "%.1f\u00B0", angle) else "${angle.roundToInt()}\u00B0"

    /** "07:05". */
    fun clock(time: LocalTime): String = String.format(Locale.US, "%02d:%02d", time.hour, time.minute)

    /**
     * [now]'s time of day against [then]'s, by the clock: "matches" within an hour, else "7 h later" or "3 h
     * earlier", rounded to the hour, the shorter way round the day.
     */
    fun timeOfDay(then: LocalTime, now: LocalTime): String {
        var minutes = now.toSecondOfDay() / 60 - then.toSecondOfDay() / 60
        if (minutes > 720) minutes -= 1440
        if (minutes < -720) minutes += 1440
        val hours = (abs(minutes) / 60.0).roundToInt()
        return when {
            abs(minutes) < 60 -> "matches"
            minutes > 0 -> "$hours h later"
            else -> "$hours h earlier"
        }
    }
}

/** The camera's angle of view: Match zoom, and the 35 mm equivalent a retake's EXIF carries. */
object Sight {
    /** A 35 mm full-frame diagonal (mm) used for field-of-view math. */
    private val FULL_FRAME_DIAGONAL_MM = hypot(36.0, 24.0)

    /** The sensor area that makes pictures, in mm, as the screen shows it, and the main lens's focal length at 1x. */
    data class Lens(val widthMm: Double, val heightMm: Double, val focalMm: Double) {
        /** The same sensor seen a quarter turn round: with the phone upright, its short side runs across the picture. */
        fun turned() = Lens(heightMm, widthMm, focalMm)
    }

    /** The width of sensor a box of [aspect] (width / height, as the screen shows it) takes at 1x, in mm. */
    private fun frameWidth(lens: Lens, aspect: Double): Double =
        if (aspect >= lens.widthMm / lens.heightMm) lens.widthMm else lens.heightMm * aspect

    /**
     * The zoom ratio at which the camera, cropped to a box of [aspect], sees across the box's width what the old
     * photo saw across its width: [fovDegrees], the horizontal angle of view.
     */
    fun matchZoom(lens: Lens, aspect: Double, fovDegrees: Double): Double =
        frameWidth(lens, aspect) / (2 * lens.focalMm) / tan(Math.toRadians(fovDegrees) / 2)

    /** The angle across the width of a box of [aspect] at [zoom], degrees: what [matchZoom] matches. */
    fun fov(lens: Lens, aspect: Double, zoom: Double): Double =
        Math.toDegrees(2 * atan(frameWidth(lens, aspect) / (2 * lens.focalMm * zoom)))

    /**
     * The 35 mm equivalent focal length of a photo cropped to [aspect] at [zoom], the zoom included: the one from
     * from which horizontal field of view is computed.
     */
    fun equivalentFocal(lens: Lens, aspect: Double, zoom: Double): Double =
        FULL_FRAME_DIAGONAL_MM * aspect / hypot(aspect, 1.0) * lens.focalMm * zoom / frameWidth(lens, aspect)

    /** Horizontal angle across a picture of [aspect] taken at 35 mm equivalent [focal35], in degrees. */
    fun angleAcross(focal35: Double, aspect: Double): Double =
        Math.toDegrees(2 * atan(FULL_FRAME_DIAGONAL_MM * aspect / hypot(aspect, 1.0) / (2 * focal35)))

    /** The zoom the camera locks at for an old photo, and the zoom at which things look as large as in it. */
    data class Lock(val zoom: Double, val same: Double)

    /** Under 1x the phone takes its ultrawide lens; a match zoom this far under 1x locks at 1x, the main lens. */
    private const val MAIN_LENS_BAND = 0.05

    /**
     * The lock for an old photo of [aspect] that saw [fovDegrees] across: at [matchZoom], but at 1x where that is
     * within the half millimetre EXIF rounds the old photo's 35 mm equivalent by, or under 1x by no more than
     * [MAIN_LENS_BAND], where the main lens's frame is that much narrower than the old photo's.
     */
    fun lock(lens: Lens, aspect: Double, fovDegrees: Double): Lock {
        val exact = matchZoom(lens, aspect, fovDegrees)
        val focal35 = FULL_FRAME_DIAGONAL_MM * aspect / hypot(aspect, 1.0) / (2 * tan(Math.toRadians(fovDegrees) / 2))
        return when {
            abs(exact - 1) <= 0.5 / focal35 -> Lock(1.0, 1.0)
            exact in 1 - MAIN_LENS_BAND..1.0 -> Lock(1.0, exact)
            else -> Lock(exact, exact)
        }
    }
}
