package local.rephoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoShutterTest {
    private fun reading(found: Boolean = true, aim: Double? = 0.98) = Reading(
        score = 0.3,
        linedUp = if (found) 0.35 else null,
        found = found,
        confidence = if (found) 10.0 else 3.0,
        turn = 0.0,
        tilt = 0.0,
        rotate = 0.0,
        scale = 1.0,
        millis = 60.0,
        aim = if (found) aim else null,
    )

    @Test
    fun cyclesOffTo95To98ToOff() {
        assertEquals(AutoShutter.PCT_95, AutoShutter.OFF.next())
        assertEquals(AutoShutter.PCT_98, AutoShutter.PCT_95.next())
        assertEquals(AutoShutter.OFF, AutoShutter.PCT_98.next())
    }

    @Test
    fun requiresTwoConsecutiveFramesAtDisplayThreshold() {
        val guard = AutoShutterGuard(neededFrames = 2, cooldownMs = 2_000L)
        assertFalse(guard.onFrame(AutoShutter.OFF, reading(aim = 1.0), ready = true, nowMs = 100L))
        assertFalse(guard.onFrame(AutoShutter.PCT_95, reading(aim = 0.944), ready = true, nowMs = 160L))
        assertEquals(0, guard.streak)

        // 0.946 rounds to 95% on screen: frame 1 arms, frame 2 fires.
        assertFalse(guard.onFrame(AutoShutter.PCT_95, reading(aim = 0.946), ready = true, nowMs = 220L))
        assertEquals(1, guard.streak)
        assertTrue(guard.onFrame(AutoShutter.PCT_95, reading(aim = 0.95), ready = true, nowMs = 280L))
        assertEquals(0, guard.streak)
    }

    @Test
    fun resetsOnDipUnfoundOrNotReady() {
        val guard = AutoShutterGuard(neededFrames = 2)
        assertFalse(guard.onFrame(AutoShutter.PCT_98, reading(aim = 0.98), ready = true, nowMs = 100L))
        assertEquals(1, guard.streak)
        // Dip below 98% resets streak.
        assertFalse(guard.onFrame(AutoShutter.PCT_98, reading(aim = 0.97), ready = true, nowMs = 160L))
        assertEquals(0, guard.streak)
        // Not ready resets streak.
        assertFalse(guard.onFrame(AutoShutter.PCT_98, reading(aim = 0.99), ready = true, nowMs = 220L))
        assertEquals(1, guard.streak)
        assertFalse(guard.onFrame(AutoShutter.PCT_98, reading(aim = 0.99), ready = false, nowMs = 280L))
        assertEquals(0, guard.streak)
        // Unfound resets streak.
        assertFalse(guard.onFrame(AutoShutter.PCT_98, reading(aim = 0.99), ready = true, nowMs = 340L))
        assertFalse(guard.onFrame(AutoShutter.PCT_98, reading(found = false), ready = true, nowMs = 400L))
        assertEquals(0, guard.streak)
    }

    @Test
    fun cooldownBlocksRetriesUntilElapsed() {
        val guard = AutoShutterGuard(neededFrames = 2, cooldownMs = 2_000L)
        guard.reset(nowMs = 1_000L, coolDown = true)
        assertFalse(guard.onFrame(AutoShutter.PCT_95, reading(aim = 0.99), ready = true, nowMs = 2_000L))
        assertFalse(guard.onFrame(AutoShutter.PCT_95, reading(aim = 0.99), ready = true, nowMs = 2_999L))
        assertEquals(0, guard.streak)
        assertFalse(guard.onFrame(AutoShutter.PCT_95, reading(aim = 0.99), ready = true, nowMs = 3_000L))
        assertTrue(guard.onFrame(AutoShutter.PCT_95, reading(aim = 0.99), ready = true, nowMs = 3_060L))
    }
}
