package local.rephoto

import java.util.Random
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePointsTest {
    private val w = 320
    private val h = 240
    private val points = listOf(ComparePoint(0.25f, 0.3f), ComparePoint(0.55f, 0.6f), ComparePoint(0.8f, 0.35f))

    /** A made-up scene at twice the live match's grid: blocks of every shade, small enough that each square holds corners of several. */
    private fun scene(seed: Long): Gray {
        val random = Random(seed)
        val p = FloatArray(w * h) { 90f + 60f * (it % w) / w }
        repeat(300) {
            val left = random.nextInt(w)
            val top = random.nextInt(h)
            val right = min(w, left + 4 + random.nextInt(24))
            val bottom = min(h, top + 4 + random.nextInt(24))
            val shade = random.nextFloat() * 255
            for (y in top until bottom) for (x in left until right) p[y * w + x] = shade
        }
        return Gray(w, h, p)
    }

    /**
     * [old] as a view would show it that sees things [scale] times as large, rolled [degrees] clockwise, its centre
     * [dx], [dy] grid pixels from the view's, as [LiveMatch.view] has it, but at the old photo's own size.
     */
    private fun view(old: Gray, scale: Double, degrees: Double, dx: Double, dy: Double): Gray {
        val angle = Math.toRadians(degrees)
        val c = cos(angle) / scale
        val s = sin(angle) / scale
        val cx = w / 2.0
        val cy = h / 2.0
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val qx = x + 0.5 - cx - 2 * dx
                val qy = y + 0.5 - cy - 2 * dy
                val ox = (cx + c * qx + s * qy - 0.5).coerceIn(0.0, w - 1.0)
                val oy = (cy - s * qx + c * qy - 0.5).coerceIn(0.0, h - 1.0)
                val x0 = ox.toInt()
                val y0 = oy.toInt()
                val x1 = min(x0 + 1, w - 1)
                val y1 = min(y0 + 1, h - 1)
                val fx = (ox - x0).toFloat()
                val fy = (oy - y0).toFloat()
                val p = old.pixels
                val upper = p[y0 * w + x0] + (p[y0 * w + x1] - p[y0 * w + x0]) * fx
                val lower = p[y1 * w + x0] + (p[y1 * w + x1] - p[y1 * w + x0]) * fx
                out[y * w + x] = upper + (lower - upper) * fy
            }
        }
        return Gray(w, h, out)
    }

    private fun found(scale: Double, degrees: Double, dx: Double, dy: Double) = Reading(
        score = 0.5, found = true, confidence = 20.0, turn = 0.0, tilt = 0.0, rotate = degrees, scale = scale, millis = 0.0, dx = dx, dy = dy,
    )

    /** Where [point]'s square's centre lies in pixels in a view that sees the old photo as [view] draws it. */
    private fun expected(point: ComparePoint, scale: Double, degrees: Double, dx: Double, dy: Double): kotlin.Pair<Double, Double> {
        val square = Points.square(point, w, h)
        val ox = square.left + square.side / 2.0 - w / 2.0
        val oy = square.top + square.side / 2.0 - h / 2.0
        val angle = Math.toRadians(degrees)
        return (w / 2.0 + 2 * dx + scale * (cos(angle) * ox - sin(angle) * oy)) to (h / 2.0 + 2 * dy + scale * (sin(angle) * ox + cos(angle) * oy))
    }

    private fun assertFoundAt(seen: List<SeenPoint?>, scale: Double, degrees: Double, dx: Double, dy: Double) {
        assertEquals(points.size, seen.size)
        for ((k, point) in points.withIndex()) {
            val s = seen[k]
            assertNotNull("point ${k + 1} not searched", s)
            s!!
            val (x, y) = expected(point, scale, degrees, dx, dy)
            assertEquals(point, s.of)
            assertTrue("point ${k + 1} not shown, peak ${s.peak}, rival ${s.rival}", LivePoints.shown(s, before = false))
            assertEquals("point ${k + 1} across", x, s.x * w.toDouble(), 1.5)
            assertEquals("point ${k + 1} down", y, s.y * h.toDouble(), 1.5)
        }
    }

    @Test
    fun eachSquareIsFoundWhereThingsMovedFromWhereTheLiveMatchPutsThem() {
        val old = scene(1)
        // The live match puts the old view where it was; things stand 11 pixels right and 7 up of that, within a side.
        val seen = LivePoints(old).find(view(old, 1.0, 0.0, 5.5, -3.5), points, found(1.0, 0.0, 0.0, 0.0))
        assertFoundAt(seen, 1.0, 0.0, 5.5, -3.5)
    }

    @Test
    fun theSearchFollowsTheLiveMatchsTurnTiltRollAndSize() {
        val old = scene(1)
        // 50 pixels left and 44 down, beyond a side, 8% larger and rolled 4 degrees: found where the live match puts them.
        val live = view(old, 1.08, 4.0, -25.0, 22.0)
        assertFoundAt(LivePoints(old).find(live, points, found(1.08, 4.0, -25.0, 22.0)), 1.08, 4.0, -25.0, 22.0)
    }

    @Test
    fun nothingIsLookedForUntilTheLiveMatchHasTheOldView() {
        val old = scene(1)
        val seen = LivePoints(old).find(old, points, found(1.0, 0.0, 0.0, 0.0).copy(found = false))
        assertEquals(listOf(null, null, null), seen)
    }

    @Test
    fun aSquareOnAPlainEdgeFitsAllAlongItAndIsNotShown() {
        // Dark left, bright right: a square on the line fits anywhere up and down it.
        val edge = Gray(w, h, FloatArray(w * h) { if (it % w < w / 2) 60f else 200f })
        val seen = LivePoints(edge).find(edge, listOf(ComparePoint(0.5f, 0.5f)), found(1.0, 0.0, 0.0, 0.0))
        val s = seen[0]!!
        assertTrue("rivalled only ${s.rival}", s.rival > LivePoints.HOLD_RIVAL)
        val state = SeenPoints()
        state.take(seen)
        assertNull(state.seen[0])
    }

    @Test
    fun aSquareMostlyOutOfTheViewIsNotSearched() {
        val old = scene(1)
        // The live match puts the old view 150 pixels to the left: the first point's square lies off the frame.
        val seen = LivePoints(old).find(view(old, 1.0, 0.0, -75.0, 0.0), points, found(1.0, 0.0, -75.0, 0.0))
        assertNull(seen[0])
    }

    @Test
    fun aSquareShowsFromSureAndStaysDownToHold() {
        val point = points[0]
        val state = SeenPoints()
        // Between the thresholds to show and to hold.
        val middling = (LivePoints.SHOW_PEAK + LivePoints.HOLD_PEAK) / 2
        val sure = LivePoints.SHOW_PEAK + 0.1
        fun take(x: Float, peak: Double, of: ComparePoint = point, rival: Double = 0.5) =
            state.take(listOf(SeenPoint(x, 0.5f, peak, rival, of)))
        take(0.4f, middling)
        assertNull(state.seen[0])
        take(0.4f, 0.99, rival = (LivePoints.SHOW_RIVAL + LivePoints.HOLD_RIVAL) / 2)
        assertNull(state.seen[0])
        take(0.4f, sure)
        assertEquals(0.4f, state.seen[0]!!.x, 1e-6f)
        // Shown, it stays down to the hold thresholds, steadied halfway to each new place.
        take(0.5f, middling, rival = (LivePoints.SHOW_RIVAL + LivePoints.HOLD_RIVAL) / 2)
        assertEquals(0.45f, state.seen[0]!!.x, 1e-6f)
        take(0.5f, LivePoints.HOLD_PEAK - 0.05)
        assertNull(state.seen[0])
        take(0.5f, middling)
        assertNull(state.seen[0])
        // A point he moved starts over: shown only when sure, where it is found, not steadied from the old place.
        take(0.4f, sure)
        take(0.8f, middling, ComparePoint(0.7f, 0.5f))
        assertNull(state.seen[0])
        take(0.8f, sure, ComparePoint(0.7f, 0.5f))
        assertEquals(0.8f, state.seen[0]!!.x, 1e-6f)
    }
}
