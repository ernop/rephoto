package local.rephoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LevelCueTest {
    @Test
    fun withinOneDegreeIsLevel() {
        for (roll in listOf(0.0, 0.4, -0.9, 0.99)) {
            val cue = levelCue(roll)
            assertTrue("expected level for $roll", cue.level)
            assertEquals(0f, cue.sweepDeg, 0f)
        }
    }

    @Test
    fun clockwiseTiltInstructsCounterClockwiseTurn() {
        val small = levelCue(2.0)
        val medium = levelCue(10.0)
        val steep = levelCue(40.0)
        assertFalse(small.level)
        assertTrue(small.rotateCcw)
        assertTrue(small.sweepDeg < 0f)
        assertTrue(medium.sweepDeg < small.sweepDeg)
        assertTrue(steep.sweepDeg <= medium.sweepDeg)
        assertEquals(-52f, steep.sweepDeg, 0.01f)
    }

    @Test
    fun counterClockwiseTiltInstructsClockwiseTurnSymmetrically() {
        val pos = levelCue(7.5)
        val neg = levelCue(-7.5)
        assertFalse(neg.level)
        assertFalse(neg.rotateCcw)
        assertTrue(neg.sweepDeg > 0f)
        assertEquals(pos.degrees, neg.degrees, 1e-6)
        assertEquals(-pos.sweepDeg, neg.sweepDeg, 1e-6f)
    }
}
