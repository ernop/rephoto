package local.rephoto

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Where he stands from the old photo's camera, in its axes, as [Stand] found it from one frame. */
data class Standing(
    /** Metres right of the old camera; negative, left. */
    val right: Double,
    /** Metres above it; negative, below. */
    val up: Double,
    /** Metres ahead of it, the way it looked; negative, behind. */
    val ahead: Double,
    /** Degrees the camera is turned right of the old one, tilted up and rolled clockwise. */
    val turn: Double,
    val tilt: Double,
    val roll: Double,
    /** How well the frame lines up with the old photo seen from there, about 0.2 to 0.8 where it is the same place. */
    val score: Double,
    /** The best score of the starts that ended more than [Stand.APART] metres away: near [score], where he stands is
     * not known. -1 when none did. */
    val rival: Double,
    /** Sure enough to say: [score] at least [Stand.SHOW_SCORE], within [Stand.SHOW_WITHIN] of the old camera, and
     * [Stand.MARGIN] above [rival]. */
    val sure: Boolean,
    /** The frame's time, ms since boot. */
    val at: Long,
    /** How long the fit took, ms, and the scores it computed. */
    val millis: Double,
    val evaluations: Int,
)

/**
 * Where he stands, from the old photo's distances and one camera frame. Each of the old photo's grid pixels with a
 * distance is a point in front of its camera; a pose of the frame's camera, turned and moved, scores by how well it
 * lines up those points' edges with the frame's: the live match's doubled-angle fields without its window, each old
 * pixel's turned as the pose turns the picture there, correlated with the frame's where the pose puts the point, at
 * three blurs, over every old pixel with a distance, so a pose that leaves some out of the frame loses what they would
 * have matched. A pattern search climbs from the turn the live match found, from [STARTS] places around the old
 * camera.
 *
 * experiments/rephoto-step/phone_fit.py is the same in Python. On 61 pairs it found that a fit scoring [SHOW_SCORE] or
 * more, within [SHOW_WITHIN] of the old camera and [MARGIN] above every start that ended more than [APART] away put
 * the retake within 7 cm left or right and up or down of where MapAnything put it from both photos. Fits farther off
 * were often 2 to 8 times off, from the one photo's distances alone (REPHOTO.md, In the guide).
 *
 * [old] is the old photo at twice the grid, as the live match has it, [depth] its distances. Thread-safe once made.
 */
class Stand(old: Gray, depth: Depth) {
    val width = old.width / 2
    val height = old.height / 2
    private val cx = width / 2.0 - 0.5
    private val cy = height / 2.0 - 0.5
    private val oldFocal = focal(width, depth.fov)
    private val xs: DoubleArray
    private val ys: DoubleArray
    private val px: DoubleArray
    private val py: DoubleArray
    private val pz: DoubleArray
    private val oldRe: Array<FloatArray>
    private val oldIm: Array<FloatArray>
    private val oldEnergy: DoubleArray

    /** The step in metres for the camera's place that moves a thing at the median distance by a degree. */
    val unit: Double

    /** The old photo's pixels with a distance. */
    val known: Int

    init {
        val grid = depth.onGrid(width, height).metres
        val n = grid.count { it.isFinite() && it > 0 }
        known = n
        xs = DoubleArray(n)
        ys = DoubleArray(n)
        px = DoubleArray(n)
        py = DoubleArray(n)
        pz = DoubleArray(n)
        val pixels = IntArray(n)
        var k = 0
        for (i in grid.indices) {
            val z = grid[i]
            if (!(z.isFinite() && z > 0)) continue
            val x = (i % width).toDouble()
            val y = (i / width).toDouble()
            xs[k] = x
            ys[k] = y
            px[k] = (x - cx) / oldFocal * z
            py[k] = (y - cy) / oldFocal * z
            pz[k] = z.toDouble()
            pixels[k] = i
            k++
        }
        val small = half(old)
        oldRe = Array(BLURS.size) { FloatArray(n) }
        oldIm = Array(BLURS.size) { FloatArray(n) }
        oldEnergy = DoubleArray(BLURS.size)
        for (level in BLURS.indices) {
            val (re, im) = field(small, width, height, BLURS[level])
            var energy = 0.0
            for (j in 0 until n) {
                val r = re[pixels[j]]
                val m = im[pixels[j]]
                oldRe[level][j] = r
                oldIm[level][j] = m
                energy += r.toDouble() * r + m.toDouble() * m
            }
            oldEnergy[level] = energy
        }
        unit = if (n == 0) 0.0 else median(pz) * PI / 180
    }

    /**
     * Where the camera that took [live], [fov] degrees across, stands: the best of [STARTS] searches from the turn
     * [turn] right, [tilt] up and [roll] clockwise of the old camera's, run on [pool] when given. [at] is the frame's
     * time.
     */
    fun fit(live: Gray, fov: Double, turn: Double, tilt: Double, roll: Double, at: Long, pool: ExecutorService? = null): Standing {
        require(live.width == width && live.height == height) { "the frame is ${live.width} x ${live.height}, not $width x $height" }
        val started = System.nanoTime()
        val view = View(live, fov)
        val searches = STARTS.map { (x, z) -> Callable { view.fit(doubleArrayOf(turn, tilt, roll, x / unit, 0.0, z / unit)) } }
        val found = if (pool == null) searches.map { it.call() } else pool.invokeAll(searches).map { it.get() }
        val best = found.maxBy { it.score }
        val rival = found.filter { apart(it.q, best.q) > APART }.maxOfOrNull { it.score } ?: -1.0
        val right = best.q[3] * unit
        val down = best.q[4] * unit
        val ahead = best.q[5] * unit
        val sure = best.score >= SHOW_SCORE && sqrt(right * right + down * down + ahead * ahead) < SHOW_WITHIN &&
            best.score - rival >= MARGIN
        return Standing(
            right, -down, ahead, best.q[0], best.q[1], best.q[2], best.score, rival, sure, at,
            (System.nanoTime() - started) / 1e6, found.sumOf { it.evaluations },
        )
    }

    private fun apart(a: DoubleArray, b: DoubleArray): Double {
        val x = (a[3] - b[3]) * unit
        val y = (a[4] - b[4]) * unit
        val z = (a[5] - b[5]) * unit
        return sqrt(x * x + y * y + z * z)
    }

    /** One search's end: turn, tilt and roll in degrees, then the camera's place in units of [unit]. */
    internal class Found(val q: DoubleArray, val score: Double, val evaluations: Int)

    /** One frame's fields, scored against the old photo's points; each search its own counter. */
    internal inner class View(live: Gray, fov: Double) {
        private val focal = focal(width, fov)
        private val re = Array(BLURS.size) { FloatArray(0) }
        private val im = Array(BLURS.size) { FloatArray(0) }

        init {
            for (level in BLURS.indices) {
                val (r, m) = field(live.pixels, width, height, BLURS[level])
                re[level] = r
                im[level] = m
            }
        }

        fun fit(start: DoubleArray): Found {
            val counter = IntArray(1)
            val coarse = climb(start, false, COARSE, BUDGET / 2, counter)
            val fine = climb(coarse.q, true, FINE, BUDGET / 2, counter)
            return Found(fine.q, fine.score, counter[0])
        }

        /** A pattern search from [from]: a step either way along each of [WAYS], the first that scores higher taken;
         * the step halved when none does, down to the least; within [budget] scores, checked between rounds. */
        private fun climb(from: DoubleArray, all: Boolean, steps: DoubleArray, budget: Int, counter: IntArray): Found {
            var q = from.copyOf()
            var best = score(q, all)
            counter[0]++
            var step = steps[0]
            var spent = 1
            while (step >= steps[1] && spent < budget) {
                var moved = false
                for (way in WAYS) {
                    for (sign in SIGNS) {
                        val trial = DoubleArray(6) { q[it] + sign * step * way[it] }
                        val found = score(trial, all)
                        counter[0]++
                        spent++
                        if (found > best) {
                            q = trial
                            best = found
                            moved = true
                            break
                        }
                    }
                }
                if (!moved) step /= 2
            }
            return Found(q, best, 0)
        }

        /**
         * The score of the pose [q], at the coarsest blur alone or, when [all], averaged over all three; -1 when it
         * puts too few of the old photo's points in the frame.
         */
        fun score(q: DoubleArray, all: Boolean): Double {
            val r = rotation(q[0], q[1], q[2])
            val ox = q[3] * unit
            val oy = q[4] * unit
            val oz = q[5] * unit
            // The picture's turn alone, old pixels to the frame's: K_live R K_old^-1.
            val h = DoubleArray(9) { i ->
                val col = i % 3
                when (i / 3) {
                    0 -> focal * r[col] + cx * r[6 + col]
                    1 -> focal * r[3 + col] + cy * r[6 + col]
                    else -> r[6 + col]
                }
            }
            val m = DoubleArray(9) { i ->
                val row = i / 3
                when (i % 3) {
                    0 -> h[row * 3] / oldFocal
                    1 -> h[row * 3 + 1] / oldFocal
                    else -> h[row * 3 + 2] - (h[row * 3] * cx + h[row * 3 + 1] * cy) / oldFocal
                }
            }
            val first = if (all) 0 else BLURS.size - 1
            var top0 = 0.0
            var top1 = 0.0
            var top2 = 0.0
            var e0 = 0.0
            var e1 = 0.0
            var e2 = 0.0
            var inside = 0
            val lastX = width - 1.0
            val lastY = height - 1.0
            for (j in xs.indices) {
                val dx = px[j] - ox
                val dy = py[j] - oy
                val dz = pz[j] - oz
                val sz = r[6] * dx + r[7] * dy + r[8] * dz
                val ahead = max(sz, 1e-6)
                val u = focal * (r[0] * dx + r[1] * dy + r[2] * dz) / ahead + cx
                val v = focal * (r[3] * dx + r[4] * dy + r[5] * dz) / ahead + cy
                if (!(sz > 0.05 && u >= 0 && u <= lastX && v >= 0 && v <= lastY)) continue
                inside++
                val x = xs[j]
                val y = ys[j]
                val p0 = m[0] * x + m[1] * y + m[2]
                val p1 = m[3] * x + m[4] * y + m[5]
                val d = m[6] * x + m[7] * y + m[8]
                // The turn's derivatives there, times d², which leaves their angle as it is.
                val a0 = m[0] * d - p0 * m[6]
                val a1 = m[1] * d - p0 * m[7]
                val b0 = m[3] * d - p1 * m[6]
                val b1 = m[4] * d - p1 * m[7]
                // e^{2i phi}, phi the picture's local turn there.
                val sa = a0 + b1
                val sb = b0 - a1
                val norm = sa * sa + sb * sb
                val sr = if (norm > 0) (sa * sa - sb * sb) / norm else 1.0
                val si = if (norm > 0) 2 * sa * sb / norm else 0.0
                val x0 = floor(u).toInt()
                val y0 = floor(v).toInt()
                val fx = u - x0
                val fy = v - y0
                val x1 = min(x0 + 1, width - 1)
                val y1 = min(y0 + 1, height - 1)
                val i00 = y0 * width + x0
                val i01 = y0 * width + x1
                val i10 = y1 * width + x0
                val i11 = y1 * width + x1
                for (level in first until BLURS.size) {
                    val fr = re[level]
                    val fi = im[level]
                    val lr = (1 - fy) * ((1 - fx) * fr[i00] + fx * fr[i01]) + fy * ((1 - fx) * fr[i10] + fx * fr[i11])
                    val li = (1 - fy) * ((1 - fx) * fi[i00] + fx * fi[i01]) + fy * ((1 - fx) * fi[i10] + fx * fi[i11])
                    val or = oldRe[level][j].toDouble()
                    val oi = oldIm[level][j].toDouble()
                    val tr = or * sr - oi * si
                    val ti = or * si + oi * sr
                    val top = tr * lr + ti * li
                    val energy = lr * lr + li * li
                    when (level) {
                        0 -> { top0 += top; e0 += energy }
                        1 -> { top1 += top; e1 += energy }
                        else -> { top2 += top; e2 += energy }
                    }
                }
            }
            if (inside < 200) return -1.0
            var total = top2 / sqrt(oldEnergy[2] * e2 + TINY)
            if (all) total += top0 / sqrt(oldEnergy[0] * e0 + TINY) + top1 / sqrt(oldEnergy[1] * e1 + TINY)
            return total / (BLURS.size - first)
        }
    }

    companion object {
        /** Shown only from this score up. */
        const val SHOW_SCORE = 0.45

        /** And within this many metres of the old camera: farther, one photo's distances are too far off to say. */
        const val SHOW_WITHIN = 0.6

        /** And this much above every start that ended more than [APART] metres away. On 61 pairs, a retake taken 4 m
         * behind the old spot, which the best start put 21 cm from it, scored 0.025 above the best start elsewhere;
         * those it was right for, 0.13 or more. */
        const val MARGIN = 0.05
        const val APART = 1.0

        /** The searches' starts, metres right of and ahead of the old camera. */
        val STARTS = listOf(-3.0, 0.0, 3.0).flatMap { x -> listOf(-4.0, 0.0, 4.0).map { z -> x to z } }

        internal val BLURS = doubleArrayOf(1.0, 2.0, 4.0)

        /** The search's steps, first at the coarsest blur, then at all three: in degrees, or [unit]s; and the least. */
        private val COARSE = doubleArrayOf(1.0, 0.1)
        private val FINE = doubleArrayOf(0.25, 0.02)
        private const val BUDGET = 600

        /** Turn, tilt and roll alone; a step right with the turn left that keeps what is at the median distance where
         * it was, and a step down with the tilt up that does; a step ahead: along the score's ridges, which a step or
         * a turn alone would cross. */
        private val WAYS = listOf(
            doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0, 0.0), doubleArrayOf(0.0, 1.0, 0.0, 0.0, 0.0, 0.0),
            doubleArrayOf(0.0, 0.0, 1.0, 0.0, 0.0, 0.0), doubleArrayOf(-1.0, 0.0, 0.0, 1.0, 0.0, 0.0),
            doubleArrayOf(0.0, 1.0, 0.0, 0.0, 1.0, 0.0), doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 1.0),
        )
        private val SIGNS = doubleArrayOf(1.0, -1.0)
        private const val EPS = 0.25
        private const val TINY = 1e-30

        private fun focal(width: Int, fov: Double) = width / 2.0 / tan(Math.toRadians(fov) / 2)

        /**
         * The old camera's axes (x right, y down, z ahead) to those of a camera turned [yaw] degrees right of it,
         * [pitch] up and [roll] clockwise, row by row.
         */
        internal fun rotation(yaw: Double, pitch: Double, roll: Double): DoubleArray {
            val y = Math.toRadians(yaw)
            val p = Math.toRadians(pitch)
            val r = Math.toRadians(roll)
            val turn = doubleArrayOf(cos(y), 0.0, -sin(y), 0.0, 1.0, 0.0, sin(y), 0.0, cos(y))
            val tilt = doubleArrayOf(1.0, 0.0, 0.0, 0.0, cos(p), sin(p), 0.0, -sin(p), cos(p))
            val spin = doubleArrayOf(cos(r), sin(r), 0.0, -sin(r), cos(r), 0.0, 0.0, 0.0, 1.0)
            return times(spin, times(tilt, turn))
        }

        private fun times(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
            val row = i / 3
            val col = i % 3
            a[row * 3] * b[col] + a[row * 3 + 1] * b[3 + col] + a[row * 3 + 2] * b[6 + col]
        }

        /** [picture] at twice the grid, each 2 x 2 averaged. */
        private fun half(picture: Gray): FloatArray {
            val w = picture.width / 2
            val h = picture.height / 2
            val p = picture.pixels
            return FloatArray(w * h) { i ->
                val x = 2 * (i % w)
                val y = 2 * (i / w)
                (p[y * picture.width + x] + p[y * picture.width + x + 1] + p[(y + 1) * picture.width + x] + p[(y + 1) * picture.width + x + 1]) / 4
            }
        }

        /**
         * The live match's doubled-angle field of [pixels], blurred by [sigma], without its window:
         * (gx + i gy)² / (|g|² + ε), ε [EPS] times the mean |g|², gradients by central differences, zero on the border.
         */
        internal fun field(pixels: FloatArray, width: Int, height: Int, sigma: Double): kotlin.Pair<FloatArray, FloatArray> {
            val b = blur(pixels, width, height, sigma)
            val gx = FloatArray(width * height)
            val gy = FloatArray(width * height)
            var total = 0.0
            for (y in 1 until height - 1) {
                for (x in 1 until width - 1) {
                    val i = y * width + x
                    val a = (b[i + 1] - b[i - 1]) * 0.5f
                    val c = (b[i + width] - b[i - width]) * 0.5f
                    gx[i] = a
                    gy[i] = c
                    total += a * a + c * c
                }
            }
            val eps = (EPS * total / (width * height)).toFloat() + 1e-9f
            val re = FloatArray(width * height)
            val im = FloatArray(width * height)
            for (y in 1 until height - 1) {
                for (x in 1 until width - 1) {
                    val i = y * width + x
                    val a = gx[i]
                    val c = gy[i]
                    val w = 1 / (a * a + c * c + eps)
                    re[i] = (a * a - c * c) * w
                    im[i] = 2 * a * c * w
                }
            }
            return re to im
        }

        /** A Gaussian blur of [sigma] pixels, the picture's edge repeated beyond it. */
        private fun blur(src: FloatArray, width: Int, height: Int, sigma: Double): FloatArray {
            val r = ceil(3 * sigma).toInt()
            val kernel = FloatArray(2 * r + 1) { exp(-((it - r) * (it - r)) / (2 * sigma * sigma)).toFloat() }
            val sum = kernel.sum()
            for (i in kernel.indices) kernel[i] /= sum
            val rows = FloatArray(width * height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    var s = 0f
                    for (k in -r..r) s += kernel[k + r] * src[y * width + (x + k).coerceIn(0, width - 1)]
                    rows[y * width + x] = s
                }
            }
            val out = FloatArray(width * height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    var s = 0f
                    for (k in -r..r) s += kernel[k + r] * rows[(y + k).coerceIn(0, height - 1) * width + x]
                    out[y * width + x] = s
                }
            }
            return out
        }

        private fun median(values: DoubleArray): Double {
            val sorted = values.sortedArray()
            val n = sorted.size
            return if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) / 2
        }
    }
}
