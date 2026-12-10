package local.rephoto

import java.util.Random
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMatchTest {
    /** A made-up scene at twice the 160 x 120 grid: disks and boxes of many sizes and shades on a soft ramp. */
    private fun scene(seed: Long): Gray {
        val w = 320
        val h = 240
        val random = Random(seed)
        val p = FloatArray(w * h) { 60f + 80f * (it / w) / h }
        repeat(60) {
            val cx = random.nextDouble() * w
            val cy = random.nextDouble() * h
            val radius = 3 + random.nextDouble() * 22
            val shade = random.nextFloat() * 255
            val box = random.nextBoolean()
            for (y in max(0, (cy - radius).toInt()) until min(h, (cy + radius + 1).toInt())) {
                for (x in max(0, (cx - radius).toInt()) until min(w, (cx + radius + 1).toInt())) {
                    val inside = box || (x - cx) * (x - cx) + (y - cy) * (y - cy) <= radius * radius
                    if (inside) p[y * w + x] = shade
                }
            }
        }
        return Gray(w, h, p)
    }

    private val old = scene(1)

    /** The grid's focal length at 70 degrees across 160 pixels. */
    private val focal = 80 / tan(Math.toRadians(35.0))

    private fun view(scale: Double = 1.0, roll: Double = 0.0, dx: Double = 0.0, dy: Double = 0.0) =
        LiveMatch.view(old, scale, roll, dx, dy)

    /** [frames] readings of the same view, the last returned. */
    private fun settle(match: LiveMatch, live: Gray, frames: Int = 12): Reading {
        var reading = match.next(live, 70.0)
        repeat(frames - 1) { reading = match.next(live, 70.0) }
        return reading
    }

    private fun mapped(picture: Gray, f: (Float) -> Float) = Gray(picture.width, picture.height, FloatArray(picture.pixels.size) { f(picture.pixels[it]) })

    @Test
    fun theFftComesBackWhereItStarted() {
        val n = 16
        val random = Random(3)
        val re = FloatArray(n * n) { random.nextFloat() - 0.5f }
        val im = FloatArray(n * n) { random.nextFloat() - 0.5f }
        val wasRe = re.copyOf()
        val wasIm = im.copyOf()
        val fft = Fft(n)
        fft.forward2d(re, im, n)
        // One value against the sum that defines it.
        var sumRe = 0.0
        var sumIm = 0.0
        for (y in 0 until n) {
            for (x in 0 until n) {
                val a = -2 * PI * (3 * x + 5 * y) / n
                sumRe += wasRe[y * n + x] * cos(a) - wasIm[y * n + x] * sin(a)
                sumIm += wasRe[y * n + x] * sin(a) + wasIm[y * n + x] * cos(a)
            }
        }
        assertEquals(sumRe, re[5 * n + 3].toDouble(), 1e-3)
        assertEquals(sumIm, im[5 * n + 3].toDouble(), 1e-3)
        fft.inverse2d(re, im, 7)
        for (y in (0..7) + (9 until n)) {
            for (x in 0 until n) {
                assertEquals(wasRe[y * n + x], re[y * n + x] / (n * n), 1e-4f)
                assertEquals(wasIm[y * n + x], im[y * n + x] / (n * n), 1e-4f)
            }
        }
    }

    @Test
    fun theSameViewScoresNearlyOneAndNeedsNoMove() {
        val r = LiveMatch(old).next(view(), 70.0)
        assertTrue("score ${r.score}", r.score > 0.95)
        assertTrue("confidence ${r.confidence}", r.found)
        assertEquals(0.0, r.turn, 0.05)
        assertEquals(0.0, r.tilt, 0.05)
        assertEquals(0.0, r.rotate, 0.2)
        assertEquals(1.0, r.scale, 0.01)
    }

    @Test
    fun lightAndShadeBarelyChangeTheScore() {
        val inverted = LiveMatch(old).next(mapped(view()) { 255 - it }, 70.0)
        assertTrue("inverted ${inverted.score}", inverted.score > 0.95)
        val dull = LiveMatch(old).next(mapped(view()) { 40 + 0.3f * it }, 70.0)
        assertTrue("dull ${dull.score}", dull.score > 0.95)
        val curved = LiveMatch(old).next(mapped(view()) { 255 * (it / 255).pow(0.5f) }, 70.0)
        assertTrue("curved ${curved.score}", curved.score > 0.8)
        assertTrue(curved.found)
    }

    @Test
    fun anUnrelatedViewScoresLowAndIsNotFound() {
        val r = LiveMatch(old).next(LiveMatch.view(scene(2), 1.0, 0.0, 0.0, 0.0), 70.0)
        assertTrue("score ${r.score}", r.score < 0.25)
        assertFalse("confidence ${r.confidence}", r.found)
        assertNull(r.aim)
    }

    @Test
    fun linedUpUnderOtherLightTheMatchIsFull() {
        // A shadow across the right part and the rest brighter: edges the old photo lacks, as night and day give.
        val relit = view().let { v -> Gray(v.width, v.height, FloatArray(v.pixels.size) { i -> if (i % v.width > 100) 0.3f * v.pixels[i] else 30 + v.pixels[i] }) }
        val r = LiveMatch(old).next(relit, 70.0)
        assertTrue(r.found)
        assertTrue("score ${r.score}", r.score < 0.9)
        assertTrue("match ${r.aim}", r.aim!! > 0.97)
    }

    @Test
    fun theMatchFallsAsThePhonePointsAwayWhileTheViewIsStillFound() {
        val readings = listOf(0.0, 2.0, 4.0, 8.0, 16.0).map { LiveMatch(old).next(view(dx = it), 70.0) }
        assertTrue(readings.all { it.found })
        val aims = readings.map { it.aim!! }
        for (k in 1..4) assertTrue("matches $aims", aims[k] < aims[k - 1])
        // The share of the frame in common: 8 pixels of 160 off leaves 152 columns of 168.
        assertTrue("matches $aims", aims[0] > 0.98)
        assertEquals(152.0 / 168, aims[3], 0.015)
        assertEquals(144.0 / 176, aims[4], 0.015)
        assertEquals(0.92, settle(LiveMatch(old), view(roll = 5.0)).aim!!, 0.015)
    }

    @Test
    fun theMatchIsTheShareTheFramesHaveInCommon() {
        assertEquals(1.0, LiveMatch.overlap(160.0, 120.0, 0.0, 0.0, 1.0, 0.0), 1e-12)
        assertEquals(152.0 / 168, LiveMatch.overlap(160.0, 120.0, 8.0, 0.0, 1.0, 0.0), 1e-12)
        assertEquals(152.0 / 168, LiveMatch.overlap(160.0, 120.0, -8.0, 0.0, 1.0, 0.0), 1e-12)
        // Larger or smaller, one frame holds the other.
        assertEquals(0.64, LiveMatch.overlap(160.0, 120.0, 0.0, 0.0, 1.25, 0.0), 1e-12)
        assertEquals(0.64, LiveMatch.overlap(160.0, 120.0, 0.0, 0.0, 0.8, 0.0), 1e-12)
        // A square turned 45 degrees about its middle loses its corners: a regular octagon.
        assertEquals(1 / sqrt(2.0), LiveMatch.overlap(100.0, 100.0, 0.0, 0.0, 1.0, 45.0), 1e-12)
        // Against points counted on a fine grid.
        assertEquals(0.9197, LiveMatch.overlap(160.0, 120.0, 0.0, 0.0, 1.0, 5.0), 1e-3)
        assertEquals(0.8216, LiveMatch.overlap(160.0, 120.0, 6.0, -4.0, 1.1, 3.0), 1e-3)
        assertEquals(0.0, LiveMatch.overlap(160.0, 120.0, 200.0, 0.0, 1.0, 0.0), 0.0)
    }

    @Test
    fun standingTooNearShowsInTheMatch() {
        // As on 2026-10-25 at 12:30: things 1.27 times as large as in the old photo, a little off; Match said 99%.
        val r = settle(LiveMatch(old, priorScale = 1.25), view(scale = 1.27, dx = -10.0, dy = 12.0))
        assertTrue(r.found)
        assertEquals(1.27, r.scale, 0.02)
        assertEquals(1 / 1.27 / 1.27, r.aim!!, 0.03)
    }

    @Test
    fun theZoomTheCameraLocksAtCountsAsLinedUp() {
        // The camera locks at 1x where the old photo's angle wants 0.96x: from its spot, things look 1.04 times as large.
        val r = settle(LiveMatch(old, priorScale = 1.04, linedScale = 1.04), view(scale = 1.04))
        assertEquals(1.04, r.scale, 0.01)
        assertTrue("match ${r.aim}", r.aim!! > 0.98)
        assertTrue(settle(LiveMatch(old, priorScale = 1.04), view(scale = 1.04)).aim!! < 0.94)
    }

    @Test
    fun afterLosingTheViewTheSearchGoesBackToWhereItWasFound() {
        // As on 2026-10-25 at 12:30: found 1.12 times as large where the lens said 1, then lost for 2 seconds.
        val match = LiveMatch(old)
        assertEquals(1.12, settle(match, view(scale = 1.12), 20).scale, 0.01)
        val elsewhere = LiveMatch.view(scene(2), 1.0, 0.0, 0.0, 0.0)
        repeat(16) { assertFalse(match.next(elsewhere, 70.0).found) }
        val back = match.next(view(scale = 1.12), 70.0)
        assertTrue(back.found)
        assertEquals(1.12, back.scale, 0.01)
    }

    @Test
    fun aViewFarFromWhereItWasFoundMustBeSurer() {
        assertEquals(LiveMatch.FOUND, LiveMatch.needed(remembered = false, near = true, held = false), 0.0)
        assertEquals(LiveMatch.FOUND, LiveMatch.needed(remembered = true, near = true, held = false), 0.0)
        assertEquals(LiveMatch.HOLD, LiveMatch.needed(remembered = true, near = true, held = true), 0.0)
        assertEquals(LiveMatch.SURE, LiveMatch.needed(remembered = true, near = false, held = false), 0.0)
        assertEquals(LiveMatch.SURE, LiveMatch.needed(remembered = true, near = false, held = true), 0.0)
        assertTrue(LiveMatch.HOLD < LiveMatch.FOUND && LiveMatch.FOUND < LiveMatch.SURE)
    }

    @Test
    fun theScoreFallsAsTheViewMovesOff() {
        val scores = listOf(0.0, 1.0, 2.0, 4.0, 8.0).map { LiveMatch(old).next(view(dx = it), 70.0).score }
        for (k in 1 until scores.size) assertTrue("scores $scores", scores[k] < scores[k - 1])
        // Further off it stays near nothing: there the guide, not the score, leads the way.
        assertTrue(LiveMatch(old).next(view(dx = 16.0), 70.0).score < 0.2)
        val rolled = listOf(0.0, 1.0, 3.0, 8.0).map { LiveMatch(old).next(view(roll = it), 70.0).score }
        for (k in 1 until rolled.size) assertTrue("rolled $rolled", rolled[k] < rolled[k - 1])
        val zoomed = listOf(1.0, 1.03, 1.1, 1.25).map { LiveMatch(old).next(view(scale = it), 70.0).score }
        for (k in 1 until zoomed.size) assertTrue("zoomed $zoomed", zoomed[k] < zoomed[k - 1])
    }

    @Test
    fun theOldViewToTheRightSaysTurnRight() {
        // Things in the view sit 6 pixels right of where the old photo has them: the old view is to the right.
        val r = LiveMatch(old).next(view(dx = 6.0), 70.0)
        assertTrue(r.found)
        assertEquals(Math.toDegrees(atan(6 / focal)), r.turn, 0.1)
        assertEquals(0.0, r.tilt, 0.1)
        val left = LiveMatch(old).next(view(dx = -10.0), 70.0)
        assertEquals(-Math.toDegrees(atan(10 / focal)), left.turn, 0.1)
    }

    @Test
    fun theOldViewBelowSaysTiltDown() {
        val r = LiveMatch(old).next(view(dy = 5.0), 70.0)
        assertTrue(r.found)
        assertEquals(-Math.toDegrees(atan(5 / focal)), r.tilt, 0.1)
        assertEquals(0.0, r.turn, 0.1)
    }

    @Test
    fun aViewRolledClockwiseSaysRotateClockwise() {
        // Things in the view are turned clockwise from the old photo's: the phone is turned anticlockwise.
        val r = settle(LiveMatch(old), view(roll = 4.0))
        assertTrue(r.found)
        assertEquals(4.0, r.rotate, 0.3)
        assertEquals(-3.0, settle(LiveMatch(old), view(roll = -3.0)).rotate, 0.3)
    }

    @Test
    fun aViewLargerThanTheOldSaysZoomOut() {
        val r = settle(LiveMatch(old), view(scale = 1.08))
        assertTrue(r.found)
        assertEquals(1.08, r.scale, 0.01)
        assertEquals(0.92, settle(LiveMatch(old), view(scale = 0.92)).scale, 0.01)
    }

    @Test
    fun allAtOnce() {
        val r = settle(LiveMatch(old), view(scale = 1.06, roll = -2.0, dx = -4.0, dy = 3.0), 16)
        assertTrue(r.found)
        assertEquals(1.06, r.scale, 0.01)
        assertEquals(-2.0, r.rotate, 0.3)
        assertEquals(-Math.toDegrees(atan(4 / focal)), r.turn, 0.15)
        assertEquals(-Math.toDegrees(atan(3 / focal)), r.tilt, 0.15)
    }

    @Test
    fun thePriorStartsTheSearchNearTheZoom() {
        val r = LiveMatch(old, priorScale = 1.4).next(view(scale = 1.4), 70.0)
        assertTrue(r.found)
        assertEquals(1.4, r.scale, 0.02)
    }

    @Test
    fun zoomingCarriesTheEstimateAlong() {
        val match = LiveMatch(old)
        settle(match, view(), 3)
        match.zoomBy(1.1)
        val r = match.next(view(scale = 1.1), 70.0)
        assertTrue(r.found)
        assertEquals(1.1, r.scale, 0.02)
    }

    @Test
    fun aFrameIsTurnedUprightAndCropped() {
        // As the sensor gives it, 4 x 2 in rows of 6 bytes; one value above 127, which a signed byte would turn negative.
        val luma = byteArrayOf(10, 20, 30, 40, 0, 0, 50, 60, 70, 200.toByte(), 0, 0)
        fun upright(rotation: Int, w: Int, h: Int) = Gray.ofLuma(luma, 6, 0, 0, 4, 2, rotation, w, h).pixels
        assertArrayEquals(floatArrayOf(10f, 20f, 30f, 40f, 50f, 60f, 70f, 200f), upright(0, 4, 2), 0f)
        assertArrayEquals(floatArrayOf(50f, 10f, 60f, 20f, 70f, 30f, 200f, 40f), upright(90, 2, 4), 0f)
        assertArrayEquals(floatArrayOf(200f, 70f, 60f, 50f, 40f, 30f, 20f, 10f), upright(180, 4, 2), 0f)
        assertArrayEquals(floatArrayOf(40f, 200f, 30f, 70f, 20f, 60f, 10f, 50f), upright(270, 2, 4), 0f)
        assertArrayEquals(floatArrayOf(20f, 30f, 60f, 70f), Gray.ofLuma(luma, 6, 1, 0, 2, 2, 0, 2, 2).pixels, 0f)
        assertArrayEquals(floatArrayOf(35f, 85f), Gray.ofLuma(luma, 6, 0, 0, 4, 2, 0, 2, 1).pixels, 0f)
    }

    @Test
    fun aPictureIsAveragedDownByItsBrightness() {
        fun gray(v: Int) = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        val argb = intArrayOf(gray(10), gray(20), gray(100), gray(200), gray(30), gray(40), gray(0), gray(100))
        assertArrayEquals(floatArrayOf(25f, 100f), Gray.ofArgb(argb, 4, 2, 2, 1).pixels, 1e-3f)
        val red = Gray.ofArgb(intArrayOf((0xFF shl 24) or (200 shl 16)), 1, 1, 1, 1)
        assertEquals(0.299f * 200, red.pixels[0], 1e-3f)
    }

    @Test
    fun theGridKeepsThePicturesShape() {
        assertEquals(160 to 120, LiveMatch.grid(4000, 3000))
        assertEquals(120 to 160, LiveMatch.grid(3000, 4000))
        assertEquals(160 to 90, LiveMatch.grid(1920, 1080))
        assertEquals(160 to 160, LiveMatch.grid(500, 500))
    }

    @Test
    fun theSameViewDrawnAgainIsThePicture() {
        val back = view()
        for (y in 0 until 120) {
            for (x in 0 until 160) {
                val want = (old.pixels[2 * y * 320 + 2 * x] + old.pixels[2 * y * 320 + 2 * x + 1] +
                    old.pixels[(2 * y + 1) * 320 + 2 * x] + old.pixels[(2 * y + 1) * 320 + 2 * x + 1]) / 4
                assertEquals(want, back.pixels[y * 160 + x], 1e-3f)
            }
        }
    }
}
