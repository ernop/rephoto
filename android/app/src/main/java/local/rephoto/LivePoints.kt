package local.rephoto

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where the square of the old photo at [of] is in the view: its centre, in shares of the picture's width and height
 * from the top left; [peak], how well the square's edge directions match the view's there, 1 for a copy; and [rival],
 * the best of the rest of the search over the peak, both above the rest's mean, near 1 where the square fits all along
 * an edge or a pattern.
 */
data class SeenPoint(val x: Float, val y: Float, val peak: Double, val rival: Double, val of: ComparePoint)

/**
 * Finds each point's square of the old photo in the view, so the picture can show where that part of
 * the scene is now beside where he wants it. Only once the live match has found the old view: then the square's edge
 * directions, doubled as the live match takes them, are looked for among the view's up to a side either way of where
 * it puts the square, turned and sized as it sees the old view. Searched for so in the retakes of his 56 pairs, years
 * on, a square was found within 3 pixels of 320 a third of the time, and the rule [shown] showed 25% of them, 93% of
 * those right; in the old photo itself moved, noisier and brighter, as a view minutes on, it found 92% and showed 89%,
 * all right. In views of something else it showed 5%, hence the live match first, whose unrelated views never came
 * near its own threshold (`experiments/rephoto-points/sure.py`). [old] is the old photo at twice the live match's
 * grid, the size the points are picked at; each frame comes at that size. Not thread-safe: one thread feeds it.
 */
class LivePoints(private val old: Gray) {
    private val w = old.width
    private val h = old.height
    private val side = Points.side(w, h)
    private val reach = side
    private val span = side + 2 * reach
    private val n = Integer.highestOneBit(span - 1) shl 1
    private val fft = Fft(n)
    private val patchSide = side + 2 * MARGIN

    private val across = FloatArray(w * h)
    private val blurred = FloatArray(w * h)
    private val gx = FloatArray(w * h)
    private val gy = FloatArray(w * h)
    private val liveRe = FloatArray(w * h)
    private val liveIm = FloatArray(w * h)
    private val regionRe = FloatArray(n * n)
    private val regionIm = FloatArray(n * n)
    private val squareRe = FloatArray(n * n)
    private val squareIm = FloatArray(n * n)
    private val power = DoubleArray((span + 1) * (span + 1))
    private val scores = DoubleArray((span - side + 1) * (span - side + 1))
    private val patch = FloatArray(patchSide * patchSide)
    private val patchAcross = FloatArray(patchSide * patchSide)
    private val patchBlurred = FloatArray(patchSide * patchSide)
    private val patchGx = FloatArray(patchSide * patchSide)
    private val patchGy = FloatArray(patchSide * patchSide)

    /** The old photo's ε, from its gradients as a whole, as each frame's comes from its own. */
    private val oldEps: Float

    init {
        require(side >= 8 && side < min(w, h)) { "a $w x $h picture is too small to find points in" }
        Points.blur(old.pixels, w, h, across, blurred)
        Points.sobel(blurred, w, h, gx, gy)
        oldEps = eps(gx, gy)
    }

    /**
     * Each of [points]' squares found in [live], the frame at the old photo's size, near where [reading] puts it; all
     * null until [reading] has found the old view, and null where too little of the search lies in the frame.
     */
    fun find(live: Gray, points: List<ComparePoint>, reading: Reading): List<SeenPoint?> {
        require(live.width == w && live.height == h) { "the frame is ${live.width} x ${live.height}, the old photo $w x $h" }
        if (!reading.found) return points.map { null }
        Points.blur(live.pixels, w, h, across, blurred)
        Points.sobel(blurred, w, h, gx, gy)
        val eps = eps(gx, gy)
        for (i in 0 until w * h) {
            val a = gx[i]
            val b = gy[i]
            val m = a * a + b * b + eps
            liveRe[i] = (a * a - b * b) / m
            liveIm[i] = 2 * a * b / m
        }
        return points.map { find(it, reading) }
    }

    private fun find(point: ComparePoint, lined: Reading): SeenPoint? {
        val square = Points.square(point, w, h, side)
        val ox = square.left + side / 2.0
        val oy = square.top + side / 2.0
        // Where the live match puts the square in the view, and a step there's in the old photo: [[a, b], [-b, a]].
        val angle = Math.toRadians(lined.rotate)
        val c = cos(angle)
        val s = sin(angle)
        val cx = w / 2.0
        val cy = h / 2.0
        val px = cx + 2 * lined.dx + lined.scale * (c * (ox - cx) - s * (oy - cy))
        val py = cy + 2 * lined.dy + lined.scale * (s * (ox - cx) + c * (oy - cy))
        val a = c / lined.scale
        val b = s / lined.scale

        // The search, the square's top left from x0, y0 on: within the frame, and enough of it to tell a peak.
        val left = (px - side / 2.0).roundToInt() - reach
        val top = (py - side / 2.0).roundToInt() - reach
        val x0 = max(0, left)
        val y0 = max(0, top)
        val rw = min(w, left + span) - x0
        val rh = min(h, top + span) - y0
        val cols = rw - side + 1
        val rows = rh - side + 1
        if (cols <= reach || rows <= reach) return null

        val squareEnergy = template(ox, oy, a, b)
        regionRe.fill(0f)
        regionIm.fill(0f)
        for (y in 0 until rh) {
            System.arraycopy(liveRe, (y0 + y) * w + x0, regionRe, y * n, rw)
            System.arraycopy(liveIm, (y0 + y) * w + x0, regionIm, y * n, rw)
        }
        val stride = rw + 1
        power.fill(0.0, 0, (rh + 1) * stride)
        for (y in 0 until rh) {
            var row = 0.0
            for (x in 0 until rw) {
                val i = y * n + x
                row += regionRe[i] * regionRe[i] + regionIm[i] * regionIm[i]
                power[(y + 1) * stride + x + 1] = power[y * stride + x + 1] + row
            }
        }

        // The correlation over every shift at once: the region's spectrum times the square's, conjugated.
        fft.forward2d(regionRe, regionIm, rh)
        fft.forward2d(squareRe, squareIm, side)
        for (k in 0 until n * n) {
            val fr = regionRe[k]
            val fi = regionIm[k]
            val tr = squareRe[k]
            val ti = squareIm[k]
            regionRe[k] = fr * tr + fi * ti
            regionIm[k] = fi * tr - fr * ti
        }
        for (x in 0 until n) fft.transform(regionRe, regionIm, x, n, true)
        for (y in 0 until rows) fft.transform(regionRe, regionIm, y * n, 1, true)

        val unscale = 1.0 / (n.toDouble() * n)
        var best = -Double.MAX_VALUE
        var bx = 0
        var by = 0
        for (sy in 0 until rows) {
            for (sx in 0 until cols) {
                val e = box(stride, sx, sy)
                val v = regionRe[sy * n + sx] * unscale / sqrt(max(e, 1e-9) * (squareEnergy + 1e-9))
                scores[sy * cols + sx] = v
                if (v > best) {
                    best = v
                    bx = sx
                    by = sy
                }
            }
        }
        var sum = 0.0
        var count = 0
        var runnerUp = -Double.MAX_VALUE
        for (sy in 0 until rows) {
            for (sx in 0 until cols) {
                if (abs(sx - bx) <= GUARD && abs(sy - by) <= GUARD) continue
                val v = scores[sy * cols + sx]
                sum += v
                count++
                if (v > runnerUp) runnerUp = v
            }
        }
        val mean = sum / count
        val rival = (runnerUp - mean) / max(best - mean, 1e-30)
        fun at(x: Int, y: Int) = scores[y * cols + x]
        val fx = if (bx in 1 until cols - 1) LiveMatch.parabola(at(bx - 1, by), best, at(bx + 1, by)) else 0.0
        val fy = if (by in 1 until rows - 1) LiveMatch.parabola(at(bx, by - 1), best, at(bx, by + 1)) else 0.0
        return SeenPoint(
            ((x0 + bx + fx + side / 2.0) / w).toFloat(),
            ((y0 + by + fy + side / 2.0) / h).toFloat(),
            best,
            rival,
            point,
        )
    }

    /**
     * Fills the top left of [squareRe] and [squareIm] with the field of the old photo's square centred at [ox], [oy]
     * as the view would show it, a step in the view [a], [b] in the old photo; the rest zero. Its energy.
     */
    private fun template(ox: Double, oy: Double, a: Double, b: Double): Double {
        val half = patchSide / 2.0
        for (j in 0 until patchSide) {
            val qy = j + 0.5 - half
            for (i in 0 until patchSide) {
                val qx = i + 0.5 - half
                patch[j * patchSide + i] = sample(ox + a * qx + b * qy - 0.5, oy - b * qx + a * qy - 0.5)
            }
        }
        Points.blur(patch, patchSide, patchSide, patchAcross, patchBlurred)
        Points.sobel(patchBlurred, patchSide, patchSide, patchGx, patchGy)
        squareRe.fill(0f)
        squareIm.fill(0f)
        var energy = 0.0
        for (v in 0 until side) {
            for (u in 0 until side) {
                val p = (v + MARGIN) * patchSide + u + MARGIN
                val gxv = patchGx[p]
                val gyv = patchGy[p]
                val m = gxv * gxv + gyv * gyv + oldEps
                val re = (gxv * gxv - gyv * gyv) / m
                val im = 2 * gxv * gyv / m
                squareRe[v * n + u] = re
                squareIm[v * n + u] = im
                energy += re * re + im * im
            }
        }
        return energy
    }

    /** The old photo at [x], [y], pixel centres at whole numbers, between its pixels; beyond it, its edge. */
    private fun sample(x: Double, y: Double): Float {
        val xc = x.coerceIn(0.0, w - 1.0)
        val yc = y.coerceIn(0.0, h - 1.0)
        val x0 = xc.toInt()
        val y0 = yc.toInt()
        val x1 = min(x0 + 1, w - 1)
        val y1 = min(y0 + 1, h - 1)
        val fx = (xc - x0).toFloat()
        val fy = (yc - y0).toFloat()
        val p = old.pixels
        val upper = p[y0 * w + x0] + (p[y0 * w + x1] - p[y0 * w + x0]) * fx
        val lower = p[y1 * w + x0] + (p[y1 * w + x1] - p[y1 * w + x0]) * fx
        return upper + (lower - upper) * fy
    }

    /** The view's field energy over the square at [left], [top] of the search, from [power], [stride] wide. */
    private fun box(stride: Int, left: Int, top: Int): Double {
        val a = top * stride + left
        val b = (top + side) * stride + left
        return power[b + side] - power[b] - power[a + side] + power[a]
    }

    private fun eps(gx: FloatArray, gy: FloatArray): Float {
        var total = 0.0
        for (i in gx.indices) total += gx[i] * gx[i] + gy[i] * gy[i]
        return (EPS * total / gx.size).toFloat() + 1e-9f
    }

    companion object {
        /**
         * Shown: a peak this high, with the rest's best at most [SHOW_RIVAL] of it, else the square fits elsewhere
         * nearly as well. On his pairs years on, the right had medians of 0.74 and 0.59, the wrong 0.36 and 0.92.
         */
        const val SHOW_PEAK = 0.5
        const val SHOW_RIVAL = 0.7

        /** One shown the frame before stays shown down to these. */
        const val HOLD_PEAK = 0.4
        const val HOLD_RIVAL = 0.8

        /** Whether [seen] is shown, [before] the square was shown the frame before. */
        fun shown(seen: SeenPoint, before: Boolean): Boolean =
            if (before) seen.peak >= HOLD_PEAK && seen.rival <= HOLD_RIVAL else seen.peak >= SHOW_PEAK && seen.rival <= SHOW_RIVAL

        private const val EPS = 0.25

        /** Shifts this near the peak are its own slope, a soft square's broad, not the rest of the search. */
        private const val GUARD = 6

        /** Pixels around the square sampled for its blur and gradients. */
        private const val MARGIN = 4
    }
}

/** Where the picture shows the points' squares in the view, main thread only: each found surely enough, steadied. */
class SeenPoints {
    var seen by mutableStateOf<List<SeenPoint?>>(emptyList())
        private set

    fun take(fresh: List<SeenPoint?>) {
        val before = seen
        seen = fresh.mapIndexed { k, now ->
            val was = before.getOrNull(k)?.takeIf { now != null && it.of == now.of }
            when {
                now == null || !LivePoints.shown(now, was != null) -> null
                was == null -> now
                else -> now.copy(x = was.x + SMOOTH * (now.x - was.x), y = was.y + SMOOTH * (now.y - was.y))
            }
        }
    }

    fun clear() {
        seen = emptyList()
    }

    private companion object {
        /** Each search moves a square this share of the way to where it found it. */
        const val SMOOTH = 0.5f
    }
}
