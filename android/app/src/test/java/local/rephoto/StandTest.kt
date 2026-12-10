package local.rephoto

import java.util.Random
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StandTest {
    /** A made-up street seen from [at] (metres in the old camera's axes: right, down, ahead) along [direction]: the
     * shade there and how far ahead of the old camera, or null. A wall 14 m ahead, the ground 1.6 m below the old
     * camera, a box's face at 7 m and a post at 4 m, each patterned in its own metres. */
    private fun street(at: DoubleArray, direction: DoubleArray): DoubleArray? {
        var nearest = Double.MAX_VALUE
        var shade = 0.0
        fun plane(t: Double, s: Double, u: Double, scale: Double, offset: Double) {
            if (t <= 0 || t >= nearest) return
            nearest = t
            shade = pattern(s * scale, u * scale) + offset
        }
        val (ox, oy, oz) = Triple(at[0], at[1], at[2])
        val (dx, dy, dz) = Triple(direction[0], direction[1], direction[2])
        if (dz > 0) {
            val wall = (14 - oz) / dz
            plane(wall, ox + wall * dx, oy + wall * dy, 1.0, 0.0)
            val box = (7 - oz) / dz
            val bx = ox + box * dx
            val by = oy + box * dy
            if (bx in -2.5..0.5 && by in -1.0..1.6) plane(box, bx, by, 1.3, -25.0)
            val post = (4 - oz) / dz
            val px = ox + post * dx
            val py = oy + post * dy
            if (px in 1.0..1.5 && py in -3.0..1.6) plane(post, px, py, 2.0, 35.0)
        }
        if (dy > 0) {
            val ground = (1.6 - oy) / dy
            val gz = oz + ground * dz
            if (gz < 14) plane(ground, ox + ground * dx, gz, 1.0, 15.0)
        }
        if (nearest == Double.MAX_VALUE) return null
        return doubleArrayOf(shade, oz + nearest * dz)
    }

    private fun pattern(s: Double, t: Double) =
        110 + 45 * sin(2.1 * s + 0.7 * t) + 35 * cos(0.9 * s - 2.3 * t) + 40 * ((floor(s / 0.7) + floor(t / 0.5)).toInt().mod(2))

    private val width = 160
    private val height = 120
    private val fov = 60.0
    private val focal = width / 2.0 / tan(Math.toRadians(fov / 2))
    private val cx = width / 2.0 - 0.5
    private val cy = height / 2.0 - 0.5

    /** The old photo at twice the grid, as the live match has it. */
    private val old = Gray(2 * width, 2 * height, FloatArray(4 * width * height) { i ->
        val x = (i % (2 * width) + 0.5) / 2 - 0.5
        val y = (i / (2 * width) + 0.5) / 2 - 0.5
        street(doubleArrayOf(0.0, 0.0, 0.0), doubleArrayOf((x - cx) / focal, (y - cy) / focal, 1.0))!![0].toFloat()
    })

    private val depth = Depth(width, height, fov, FloatArray(width * height) { i ->
        street(doubleArrayOf(0.0, 0.0, 0.0), doubleArrayOf((i % width - cx) / focal, (i / width - cy) / focal, 1.0))!![1].toFloat()
    })

    /** The street from [right], [up] and [ahead] metres of the old camera, turned [turn] right, [tilt] up and [roll]
     * clockwise, on the grid, each pixel the mean of four. */
    private fun view(right: Double, up: Double, ahead: Double, turn: Double = 0.0, tilt: Double = 0.0, roll: Double = 0.0): Gray {
        val r = Stand.rotation(turn, tilt, roll)
        val at = doubleArrayOf(right, -up, ahead)
        return Gray(width, height, FloatArray(width * height) { i ->
            var sum = 0.0
            for (sub in 0 until 4) {
                val u = (i % width + 0.25 + 0.5 * (sub and 1) - 0.5 - cx) / focal
                val v = (i / width + 0.25 + 0.5 * (sub shr 1) - 0.5 - cy) / focal
                // The camera's ray in the old camera's axes: R transposed.
                val direction = DoubleArray(3) { k -> r[k] * u + r[3 + k] * v + r[6 + k] }
                sum += street(at, direction)?.get(0) ?: 0.0
            }
            (sum / 4).toFloat()
        })
    }

    private val pool = Executors.newFixedThreadPool(4)

    @Test
    fun `near the spot it says where he stands`() {
        val stand = Stand(old, depth)
        val found = stand.fit(view(0.25, 0.15, 0.3, turn = 2.0, tilt = -1.0, roll = 1.5), fov, 1.5, -0.7, 1.0, 0L, pool)
        assertTrue("$found", found.sure)
        assertEquals(0.25, found.right, 0.03)
        assertEquals(0.15, found.up, 0.03)
        assertEquals(0.3, found.ahead, 0.1)
        assertEquals(2.0, found.turn, 0.3)
        assertEquals(-1.0, found.tilt, 0.3)
        assertEquals(1.5, found.roll, 0.3)
    }

    @Test
    fun `from where the old photo was taken it says so`() {
        val found = Stand(old, depth).fit(view(0.0, 0.0, 0.0), fov, 0.0, 0.0, 0.0, 0L, pool)
        assertTrue("$found", found.sure)
        assertEquals(0.0, found.right, 0.02)
        assertEquals(0.0, found.up, 0.02)
    }

    /** Even when it is right: beyond [Stand.SHOW_WITHIN], one photo's distances are often far off. */
    @Test
    fun `far from the spot it says nothing`() {
        val found = Stand(old, depth).fit(view(0.0, 0.0, -3.0), fov, 0.0, 0.0, 0.0, 0L, pool)
        assertEquals(-3.0, found.ahead, 0.2)
        assertFalse("$found", found.sure)
    }

    @Test
    fun `another place says nothing`() {
        val random = Random(3)
        val other = Gray(width, height, FloatArray(width * height) { 60f + 120f * random.nextFloat() })
        assertFalse(Stand(old, depth).fit(LiveMatch.view(scene(), 1.0, 0.0, 0.0, 0.0), fov, 0.0, 0.0, 0.0, 0L, pool).sure)
        assertFalse(Stand(old, depth).fit(other, fov, 0.0, 0.0, 0.0, 0L, pool).sure)
    }

    /** Disks and boxes, as LiveMatchTest's scene, at twice the grid. */
    private fun scene(): Gray {
        val random = Random(5)
        val p = FloatArray(4 * width * height) { 90f }
        repeat(60) {
            val x0 = random.nextInt(2 * width)
            val y0 = random.nextInt(2 * height)
            val side = 6 + random.nextInt(40)
            val shade = random.nextFloat() * 255
            for (y in y0 until minOf(2 * height, y0 + side)) for (x in x0 until minOf(2 * width, x0 + side)) p[y * 2 * width + x] = shade
        }
        return Gray(2 * width, 2 * height, p)
    }

    /** The live match's turn, tilt and rotate are the phone's to undo the camera's: the fit starts from them turned
     * back. */
    @Test
    fun `the fit starts from the live match's turn undone`() {
        val turned = view(0.0, 0.0, 0.0, turn = 3.0, tilt = -2.0, roll = 2.0)
        val match = LiveMatch(old)
        var reading = match.next(turned, fov)
        repeat(11) { reading = match.next(turned, fov) }
        assertTrue("$reading", reading.found)
        assertEquals(3.0, -reading.turn, 0.5)
        assertEquals(-2.0, -reading.tilt, 0.5)
        assertEquals(2.0, -reading.rotate, 0.5)
        val found = Stand(old, depth).fit(turned, fov, -reading.turn, -reading.tilt, -reading.rotate, 0L, pool)
        assertTrue("$found", found.sure)
        assertEquals(2.0, found.roll, 0.3)
    }

    /** experiments/rephoto-step/phone_fit.py --reference: the same scores, from a scene of formulas. */
    @Test
    fun `scores as the Python reference does`() {
        fun shade(x: Long, y: Long) =
            (128 + 50 * sin(0.11 * x + 0.07 * y) + 40 * cos(0.05 * x - 0.13 * y) + 30 * (Math.floorDiv(x, 23L) + Math.floorDiv(y, 17L)).mod(2L)).toFloat()
        val old = Gray(320, 240, FloatArray(320 * 240) { shade((it % 320).toLong(), (it / 320).toLong()) })
        val live = Gray(160, 120, FloatArray(160 * 120) { shade(2L * (it % 160) + 3, 2L * (it / 160) - 2) })
        val depth = Depth(160, 120, 62.0, FloatArray(160 * 120) {
            val y = it / 160
            if (y < 10) Float.NaN else (6 + 4 * y / 120.0 + 2 * sin(0.05 * (it % 160))).toFloat()
        })
        val stand = Stand(old, depth)
        assertEquals(0.148201852, stand.unit, 1e-6)
        val view = stand.View(live, 58.0)
        val expected = listOf(
            doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0) to (0.332763952 to 0.305649476),
            doubleArrayOf(1.5, -0.5, 0.8, 0.3, -0.2, 0.5) to (0.211872175 to 0.201962079),
            doubleArrayOf(-2.0, 1.0, -1.0, -1.2, 0.4, -2.0) to (-0.122128789 to -0.095976682),
        )
        for ((q, scores) in expected) {
            assertEquals(scores.first, view.score(q, false), 2e-5)
            assertEquals(scores.second, view.score(q, true), 2e-5)
        }
    }
}
