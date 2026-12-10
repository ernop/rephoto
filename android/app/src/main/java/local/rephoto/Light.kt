package local.rephoto

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin

/**
 * How closely an old photo's light must match the light now ("Light filter"). Times of day
 * are apparent solar times at the photo's place, so time zones and daylight saving time do not shift them. [label]
 * names it in the menu, [short] on the chip, short enough to keep the filters on one line.
 */
enum class Light(val label: String, val short: String = label) {
    ANY("Any time"),

    /** Day with day and night with night; a photo taken at dusk or dawn, or dusk or dawn now, matches either. */
    DAY_NIGHT("Day or night as now", "Day or night"),

    /** Within 4 hours of now, and on the same side of sunrise or sunset unless both are within an hour of it. */
    FOUR_HOURS("Within 4 h of now", "Within 4 h"),
    ONE_HOUR("Within 1 h of now", "Within 1 h"),

    /** Taken on today's date in an earlier year, at any time of day: for planning a visit. */
    THIS_DAY("On this date in an earlier year", "This date");

    /** Whether it compares with the time now, so the list must follow the clock. */
    val timed get() = this == DAY_NIGHT || this == FOUR_HOURS || this == ONE_HOUR
}

/** The sun from NOAA's general solar position equations (gml.noaa.gov/grad/solcalc/solareqns.PDF). */
object Sun {
    /** Sunrise and sunset: the sun's centre 0.833 degrees below the horizon, refraction and its radius included. */
    const val HORIZON = -0.833

    /** Dusk and dawn end and begin with the sun 6 degrees below the horizon, civil twilight's limit. */
    const val TWILIGHT = -6.0

    /**
     * The sun for a place and moment: the apparent solar time, minutes after solar midnight; the sun's elevation,
     * degrees; and that day's sunrise and sunset, in solar minutes, null where the sun neither rises nor sets.
     */
    data class Moment(val minutes: Double, val elevation: Double, val rise: Double?, val set: Double?) {
        val up get() = elevation > HORIZON
        val twilight get() = elevation <= HORIZON && elevation >= TWILIGHT
    }

    fun at(lat: Double, lng: Double, epochSecond: Long): Moment {
        val utc = Instant.ofEpochSecond(epochSecond).atOffset(ZoneOffset.UTC)
        val hours = utc.hour + utc.minute / 60.0 + utc.second / 3600.0
        val yearDays = if (utc.toLocalDate().isLeapYear) 366.0 else 365.0
        val g = 2 * Math.PI / yearDays * (utc.dayOfYear - 1 + (hours - 12) / 24)
        val equation = 229.18 * (0.000075 + 0.001868 * cos(g) - 0.032077 * sin(g) - 0.014615 * cos(2 * g) - 0.040849 * sin(2 * g))
        val declination = 0.006918 - 0.399912 * cos(g) + 0.070257 * sin(g) - 0.006758 * cos(2 * g) + 0.000907 * sin(2 * g) -
            0.002697 * cos(3 * g) + 0.00148 * sin(3 * g)
        val minutes = ((hours * 60 + equation + 4 * lng) % DAY_MINUTES + DAY_MINUTES) % DAY_MINUTES
        val phi = Math.toRadians(lat)
        val hourAngle = Math.toRadians(minutes / 4 - 180)
        val sinElevation = sin(phi) * sin(declination) + cos(phi) * cos(declination) * cos(hourAngle)
        val elevation = Math.toDegrees(asin(sinElevation.coerceIn(-1.0, 1.0)))
        val cosRise = (cos(Math.toRadians(90 - HORIZON)) - sin(phi) * sin(declination)) / (cos(phi) * cos(declination))
        if (cosRise !in -1.0..1.0) return Moment(minutes, elevation, null, null)
        val half = Math.toDegrees(acos(cosRise)) * 4
        return Moment(minutes, elevation, NOON - half, NOON + half)
    }

    /** The minutes between two times of day, the short way round midnight. */
    fun apart(a: Double, b: Double): Double = abs(a - b).let { minOf(it, DAY_MINUTES - it) }

    private const val DAY_MINUTES = 1440.0
    private const val NOON = 720.0
}

object Lights {
    private const val FOUR_HOURS_MIN = 240.0
    private const val ONE_HOUR_MIN = 60.0

    /** Whether [photo] passes [light] at [now], epoch seconds, on [today]. */
    fun admits(light: Light, photo: Photo, now: Long, today: LocalDate): Boolean = when {
        // A historic photo's holder gives a date at most: its light is not known, so no light leaves it out.
        photo.historic -> true
        else -> admitsOwn(light, photo, now, today)
    }

    private fun admitsOwn(light: Light, photo: Photo, now: Long, today: LocalDate): Boolean = when (light) {
        Light.ANY -> true
        Light.THIS_DAY -> photo.year < today.year && sameDate(photo.monthValue, photo.dayOfMonth, today)
        else -> match(light, photo.sun, Sun.at(photo.lat, photo.lng, now))
    }

    fun match(light: Light, then: Sun.Moment, now: Sun.Moment): Boolean = when (light) {
        Light.ANY, Light.THIS_DAY -> true
        Light.DAY_NIGHT -> then.twilight || now.twilight || then.up == now.up
        Light.FOUR_HOURS -> Sun.apart(then.minutes, now.minutes) <= FOUR_HOURS_MIN &&
            (then.up == now.up || nearBoth(then, now) { it.rise } || nearBoth(then, now) { it.set })
        Light.ONE_HOUR -> Sun.apart(then.minutes, now.minutes) <= ONE_HOUR_MIN
    }

    /** Both moments within an hour of the same event, each on its own day: across sunrise or sunset, but not far. */
    private fun nearBoth(then: Sun.Moment, now: Sun.Moment, event: (Sun.Moment) -> Double?): Boolean {
        val a = event(then) ?: return false
        val b = event(now) ?: return false
        return Sun.apart(then.minutes, a) <= ONE_HOUR_MIN && Sun.apart(now.minutes, b) <= ONE_HOUR_MIN
    }

    /** The same month and day; a photo from 29 February counts on 28 February in other years. */
    fun sameDate(day: LocalDate, today: LocalDate): Boolean = sameDate(day.monthValue, day.dayOfMonth, today)

    internal fun sameDate(month: Int, day: Int, today: LocalDate): Boolean {
        if (month == today.monthValue && day == today.dayOfMonth) return true
        return month == 2 && day == 29 && today.monthValue == 2 && today.dayOfMonth == 28 && !today.isLeapYear
    }
}
