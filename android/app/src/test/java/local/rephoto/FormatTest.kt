package local.rephoto

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class FormatTest {
    @Test
    fun spanIsWholeYearsThenDays() {
        assertEquals("10 years, 173 days", Format.span(LocalDate.of(2016, 5, 3), LocalDate.of(2026, 10, 23)))
        assertEquals("1 year, 1 day", Format.span(LocalDate.of(2025, 10, 22), LocalDate.of(2026, 10, 23)))
    }

    @Test
    fun spanUnderAYearIsDaysOnly() {
        assertEquals("1 day", Format.span(LocalDate.of(2026, 10, 22), LocalDate.of(2026, 10, 23)))
        assertEquals("173 days", Format.span(LocalDate.of(2026, 5, 3), LocalDate.of(2026, 10, 23)))
    }

    @Test
    fun spanFromALeapDayCountsTheYearOnMarchFirst() {
        assertEquals("365 days", Format.span(LocalDate.of(2016, 2, 29), LocalDate.of(2017, 2, 28)))
        assertEquals("1 year, 1 day", Format.span(LocalDate.of(2016, 2, 29), LocalDate.of(2017, 3, 1)))
    }

    @Test
    fun distanceSwitchesUnitsWithoutShowingTheNextOnesValue() {
        assertEquals("0m", Format.distance(0.4))
        assertEquals("999m", Format.distance(999.4))
        assertEquals("1.0km", Format.distance(999.6))
        assertEquals("9.9km", Format.distance(9_940.0))
        assertEquals("10km", Format.distance(9_960.0))
        assertEquals("1,234km", Format.distance(1_234_000.0))
    }

    @Test
    fun weekdaysInThreeLetters() {
        val week = (19..25).map { Format.weekday(LocalDate.of(2026, 10, it)) }
        assertEquals(listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"), week)
    }

    @Test
    fun datesWithoutLeadingZeros() {
        assertEquals("2026-3-3", Format.date(LocalDate.of(2026, 3, 3)))
        assertEquals("2026-10-25", Format.date(LocalDate.of(2026, 10, 25)))
        assertEquals("0987-1-9", Format.date(LocalDate.of(987, 1, 9)))
    }

    @Test
    fun compassPointsInLowerCase() {
        assertEquals("n", Format.compass(0.0))
        assertEquals("n", Format.compass(22.4))
        assertEquals("ne", Format.compass(22.6))
        assertEquals("n", Format.compass(359.0))
        assertEquals("nw", Format.compass(-45.0))
    }

    @Test
    fun awayLeavesOutTheWayAtNoDistance() {
        assertEquals("320m ne", Format.away(320.0, 40.0))
        assertEquals("1m n", Format.away(0.6, 0.0))
        assertEquals("0m", Format.away(0.4, 200.0))
    }

    @Test
    fun turnTakesTheShortWay() {
        assertEquals(20.0, Geo.turn(350.0, 10.0), 1e-9)
        assertEquals(-20.0, Geo.turn(10.0, 350.0), 1e-9)
        assertEquals(0.0, Geo.turn(90.0, 90.0), 1e-9)
    }
}
