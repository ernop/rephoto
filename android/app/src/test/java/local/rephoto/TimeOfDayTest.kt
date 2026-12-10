package local.rephoto

import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Test

class TimeOfDayTest {
    private fun at(hour: Int, minute: Int) = LocalTime.of(hour, minute)

    @Test
    fun theClockIsHoursAndMinutes() {
        assertEquals("07:05", Format.clock(at(7, 5)))
        assertEquals("19:29", Format.clock(LocalTime.of(19, 29, 59)))
    }

    @Test
    fun withinTheHourItMatches() {
        assertEquals("matches", Format.timeOfDay(at(10, 0), at(10, 59)))
        assertEquals("matches", Format.timeOfDay(at(10, 59), at(10, 0)))
        assertEquals("matches", Format.timeOfDay(at(23, 30), at(0, 20)))
    }

    @Test
    fun furtherItSaysTheHoursLaterOrEarlier() {
        assertEquals("7 h later", Format.timeOfDay(at(12, 29), at(19, 29)))
        assertEquals("7 h earlier", Format.timeOfDay(at(19, 29), at(12, 29)))
        assertEquals("1 h later", Format.timeOfDay(at(10, 0), at(11, 29)))
        assertEquals("2 h later", Format.timeOfDay(at(10, 0), at(11, 30)))
    }

    @Test
    fun theHoursGoTheShortWayRoundMidnight() {
        assertEquals("2 h later", Format.timeOfDay(at(23, 0), at(1, 0)))
        assertEquals("2 h earlier", Format.timeOfDay(at(1, 0), at(23, 0)))
        assertEquals("12 h later", Format.timeOfDay(at(6, 0), at(18, 0)))
    }
}
