package local.rephoto

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies turn/tilt/roll/scale sign conventions matching rephoto_adjust.py. */
class TurnTest {
    private val camera = Pinhole(400, 300, 350.0)

    @Test
    fun noTurnIsNoChange() {
        assertArrayEquals(Homography.scaling(1.0), Homography.turned(camera, camera, 0.0, 0.0, 0.0, 1.0), 1e-12)
    }

    @Test
    fun aRetakeThatLookedRightShowsAtItsMiddleWhatLiesRightOfTheOldMiddle() {
        val (x, y) = Homography.project(Homography.turned(camera, camera, 5.0, 0.0, 0.0, 1.0), 200.0, 150.0)
        assertEquals(200 + 350 * tan(Math.toRadians(5.0)), x, 1e-9)
        assertEquals(150.0, y, 1e-9)
    }

    @Test
    fun aRetakeThatLookedUpShowsAtItsMiddleWhatLiesAboveTheOldMiddle() {
        val (x, y) = Homography.project(Homography.turned(camera, camera, 0.0, 5.0, 0.0, 1.0), 200.0, 150.0)
        assertEquals(200.0, x, 1e-9)
        assertEquals(150 - 350 * tan(Math.toRadians(5.0)), y, 1e-9)
    }

    @Test
    fun aPositiveRollTurnsThePictureClockwise() {
        // Right of the middle moves down, y growing down the picture.
        val (x, y) = Homography.project(Homography.turned(camera, camera, 0.0, 0.0, 10.0, 1.0), 300.0, 150.0)
        assertEquals(200 + 100 * cos(Math.toRadians(10.0)), x, 1e-9)
        assertEquals(150 + 100 * sin(Math.toRadians(10.0)), y, 1e-9)
    }

    @Test
    fun aRetakeThroughALongerLensShrinksIntoTheOldFrame() {
        val h = Homography.turned(camera, camera, 0.0, 0.0, 0.0, 2.0)
        val (x, y) = Homography.project(h, 300.0, 250.0)
        assertEquals(250.0, x, 1e-9)
        assertEquals(200.0, y, 1e-9)
        assertEquals(0.25, Homography.coverage(h, 400, 300, 400, 300), 1e-12)
        assertEquals(1.0, Homography.coverage(Homography.scaling(1.0), 400, 300, 400, 300), 1e-12)
    }

    @Test
    fun aCameraComesFromItsFieldOfViewOrWhatAPhoneSees() {
        assertEquals(200.0, Homography.camera(400, 300, 90.0).focal, 1e-9)
        // None: default phone main camera, 26 mm eq on 4:3 frame (angle_across(26, 4000, 3000)).
        assertEquals(200 / tan(Math.toRadians(67.29866699741999) / 2), Homography.camera(400, 300, null).focal, 1e-9)
    }

    @Test
    fun theInverseUndoes() {
        val h = Homography.turned(camera, Pinhole(300, 400, 320.0), 3.0, -2.0, 1.5, 1.2)
        with(Homography) { assertArrayEquals(scaling(1.0), normalized(h * inverse(h)), 1e-9) }
    }

    @Test
    fun aTurnCountsOnlyIfItBeatsTheRetakeAsTakenAndCoversEnough() {
        fun found(agreement: Double, coverage: Double) =
            Turn.Found(Homography.scaling(1.0), false, 0.0, 0.0, 0.0, 1.0, coverage, agreement, asTaken = 0.061)
        // Representative agreement and coverage thresholds.
        assertTrue(found(0.165, 0.638).linesUp)
        assertFalse(found(0.05, 0.9).linesUp)
        assertFalse(found(0.165, 0.3).linesUp)
        assertEquals("turn", found(0.165, 0.638).method)
    }

    @Test
    fun twoMatchesGiveTheTurnThroughThem() {
        val retake = Pinhole(300, 400, 320.0)
        val h = Homography.turned(camera, retake, 3.0, -2.0, 2.0, 1.06)
        val new = doubleArrayOf(80.0, 90.0, 220.0, 310.0)
        val old = DoubleArray(4)
        for (i in 0..1) Homography.project(h, new[2 * i], new[2 * i + 1]).let { (x, y) -> old[2 * i] = x; old[2 * i + 1] = y }
        assertArrayEquals(doubleArrayOf(3.0, -2.0, 2.0, 1.06), Turn.turnThrough(camera, retake, Matches(old, new), 0, 1), 1e-6)
    }

    @Test
    fun aTurnTooFewOfSiftsMatchesAgreeWithIsNoStart() {
        val random = java.util.Random(0)
        val toRetake = Homography.inverse(Homography.turned(camera, camera, 3.0, -2.0, 2.0, 1.06))
        val old = DoubleArray(200) { random.nextDouble() * if (it % 2 == 0) 400 else 300 }
        val wrong = DoubleArray(200) { random.nextDouble() * if (it % 2 == 0) 400 else 300 }
        assertEquals(0, Turn.matchedTurns(camera, camera, Matches(old, wrong)).size)
        val agreeing = 2 * Turn.MATCHED_AGREE
        val some = wrong.copyOf()
        for (i in 0 until agreeing) Homography.project(toRetake, old[2 * i], old[2 * i + 1]).let { (x, y) -> some[2 * i] = x; some[2 * i + 1] = y }
        val found = Turn.matchedTurns(camera, camera, Matches(old, some))
        // Reference fit_turn() outputs at 0.5%, 1% and 2% of the diagonal: bounded arctan loss still
        // feels the wrong matches a few tolerances off.
        val expectedTurns = listOf(
            doubleArrayOf(3.0011, -2.0072, 1.9786, 1.0605),
            doubleArrayOf(2.9922, -2.0100, 1.9647, 1.0619),
            doubleArrayOf(3.0291, -2.0061, 2.3204, 1.0660),
        )
        assertEquals(3, found.size)
        for ((numbers, expected) in found.zip(expectedTurns)) assertArrayEquals(expected, numbers, 1e-3)
    }

    @Test
    fun howFarABendMovesTheRetakeIsItsFarthestPoint() {
        val h = Homography.turned(camera, camera, 0.0, 0.0, 0.0, 1.0)
        assertEquals(0.0, Homography.moved(h, h, 400, 300), 0.0)
        // Shifted 6 right and 8 down: 10 everywhere.
        val shifted = doubleArrayOf(1.0, 0.0, 6.0, 0.0, 1.0, 8.0, 0.0, 0.0, 1.0)
        assertEquals(10.0, Homography.moved(shifted, h, 400, 300), 1e-12)
        // Twice as large about the corner: the grid's farthest point, at 90% of each side, moves its own distance.
        assertEquals(hypot(360.0, 270.0), Homography.moved(Homography.scaling(2.0), h, 400, 300), 1e-9)
    }
}
