package local.rephoto

import java.time.LocalDate
import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LightTest {
    private fun epoch(iso: String) = OffsetDateTime.parse(iso).toEpochSecond()

    /** A moment by its solar time of day, "HH:MM", on a day with sunrise at 06:00 and sunset at 18:00. */
    private fun at(time: String, elevation: Double): Sun.Moment {
        val (h, m) = time.split(':').map { it.toDouble() }
        return Sun.Moment(h * 60 + m, elevation, 360.0, 1080.0)
    }

    private val day = 30.0
    private val night = -20.0
    private val dusk = -3.0

    @Test
    fun atTheEquatorOnTheEquinoxTheSunIsOverheadAtNoonAndUpForTwelveHoursAndAFew() {
        val noon = Sun.at(0.0, 0.0, epoch("2026-03-20T12:00:00Z"))
        assertTrue(noon.elevation > 85)
        assertEquals(720 - 4 * 90.833, noon.rise!!, 3.0)
        assertEquals(720 + 4 * 90.833, noon.set!!, 3.0)
    }

    @Test
    fun sanFranciscosSolsticeSunsetIsAt835pm() {
        val sunset = Sun.at(37.7749, -122.4194, epoch("2026-06-21T20:35:00-07:00"))
        assertEquals(Sun.HORIZON, sunset.elevation, 1.0)
    }

    @Test
    fun noSunriseInThePolarNight() {
        val winter = Sun.at(80.0, 0.0, epoch("2026-12-21T12:00:00Z"))
        assertNull(winter.rise)
        assertTrue(winter.elevation < 0)
    }

    @Test
    fun dayOrNightMatchesLikeWithLikeAndDuskWithEither() {
        assertTrue(Lights.match(Light.DAY_NIGHT, at("10:00", day), at("16:00", day)))
        assertTrue(Lights.match(Light.DAY_NIGHT, at("22:00", night), at("02:00", night)))
        assertFalse(Lights.match(Light.DAY_NIGHT, at("10:00", day), at("22:00", night)))
        assertTrue(Lights.match(Light.DAY_NIGHT, at("18:20", dusk), at("10:00", day)))
        assertTrue(Lights.match(Light.DAY_NIGHT, at("22:00", night), at("05:40", dusk)))
    }

    @Test
    fun withinFourHoursAndNotFarAcrossSunriseOrSunset() {
        assertTrue(Lights.match(Light.FOUR_HOURS, at("10:00", day), at("13:30", day)))
        assertFalse(Lights.match(Light.FOUR_HOURS, at("10:00", day), at("14:30", day)))
        // Half an hour before sunset and 45 minutes after it: across it, but by under an hour each side.
        assertTrue(Lights.match(Light.FOUR_HOURS, at("17:30", 4.0), at("18:45", -7.0)))
        // Two hours before sunset and half an hour after it.
        assertFalse(Lights.match(Light.FOUR_HOURS, at("16:00", 15.0), at("18:30", -5.0)))
    }

    @Test
    fun withinOneHourGoesRoundMidnight() {
        assertTrue(Lights.match(Light.ONE_HOUR, at("10:00", day), at("10:50", day)))
        assertFalse(Lights.match(Light.ONE_HOUR, at("10:00", day), at("11:10", day)))
        assertTrue(Lights.match(Light.ONE_HOUR, at("23:40", night), at("00:20", night)))
    }

    @Test
    fun thisDayIsTheSameDateInAnEarlierYear() {
        val today = LocalDate.of(2026, 10, 23)
        assertTrue(Lights.admits(Light.THIS_DAY, photo("2016-10-23T21:00:00-07:00"), 0, today))
        assertFalse(Lights.admits(Light.THIS_DAY, photo("2016-10-24T09:00:00-07:00"), 0, today))
        assertFalse(Lights.admits(Light.THIS_DAY, photo("2026-10-23T09:00:00-07:00"), 0, today))
        assertTrue(Lights.sameDate(LocalDate.of(2016, 2, 29), LocalDate.of(2027, 2, 28)))
        assertFalse(Lights.sameDate(LocalDate.of(2016, 2, 29), LocalDate.of(2028, 2, 28)))
    }

    @Test
    fun theFiltersTakeAgeAndLightTogether() {
        val today = LocalDate.of(2026, 10, 23)
        val filters = Filters(Age(years = 5), light = Light.THIS_DAY, now = 0, today = today)
        assertTrue(filters.admits(photo("2016-10-23T09:00:00-07:00")))
        assertFalse(filters.admits(photo("2023-10-23T09:00:00-07:00")))
    }

    @Test
    fun theLastDayOrWeekKeepsOnlyPhotosTakenWithinIt() {
        val now = epoch("2026-10-24T12:00:00-07:00")
        val today = LocalDate.of(2026, 10, 24)
        val lastDay = Filters(Age(years = 0, days = 1), light = Light.ANY, now = now, today = today)
        assertTrue(lastDay.admits(photo("2026-10-23T13:00:00-07:00")))
        assertFalse(lastDay.admits(photo("2026-10-23T11:00:00-07:00")))
        val lastWeek = Filters(Age(years = 0, days = 7), light = Light.ANY, now = now, today = today)
        assertTrue(lastWeek.admits(photo("2026-10-18T09:00:00-07:00")))
        assertFalse(lastWeek.admits(photo("2026-10-16T09:00:00-07:00")))
        assertTrue(Filters(Age(0), light = Light.ANY, now = now, today = today).admits(photo("2001-01-01T09:00:00-07:00")))
    }

    @Test
    fun aHistoricPhotoPassesEveryLightAndAnUndatedOneAnyAgeOfOld() {
        val now = epoch("2026-10-24T12:00:00-07:00")
        val today = LocalDate.of(2026, 10, 24)
        val dated = photo("1906-01-01T12:00:00-08:00").copy(kind = Kind.HISTORIC, date = "1906")
        val undated = photo("").copy(sha256 = "undated", kind = Kind.HISTORIC, date = "HABS survey")
        for (light in Light.entries) {
            assertTrue(Lights.admits(light, dated, now, today))
            assertTrue(Lights.admits(light, undated, now, today))
        }
        assertTrue(Filters(Age(years = 30), light = Light.THIS_DAY, now = now, today = today).admits(undated))
        assertFalse(Filters(Age(years = 0, days = 7), light = Light.ANY, now = now, today = today).admits(undated))
    }

    private fun photo(taken: String) = Photo(
        sha256 = taken, fileId = "id", lat = 37.39, lng = -122.08, taken = taken, width = 4000, height = 3000, size = 1L,
    )
}
