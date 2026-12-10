package local.rephoto

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** A grayscale picture, row by row. Its brightness scale does not matter: the match ignores it. */
class Gray(val width: Int, val height: Int, val pixels: FloatArray) {
    init {
        require(pixels.size == width * height) { "$width x $height needs ${width * height} pixels, not ${pixels.size}" }
    }

    companion object {
        /** An ARGB picture's brightness, averaged down to [outWidth] x [outHeight]: each pixel the mean of those under it. */
        fun ofArgb(argb: IntArray, width: Int, height: Int, outWidth: Int, outHeight: Int): Gray {
            val out = FloatArray(outWidth * outHeight)
            for (oy in 0 until outHeight) {
                val y0 = oy * height / outHeight
                val y1 = max(y0 + 1, (oy + 1) * height / outHeight)
                for (ox in 0 until outWidth) {
                    val x0 = ox * width / outWidth
                    val x1 = max(x0 + 1, (ox + 1) * width / outWidth)
                    var sum = 0f
                    for (y in y0 until y1) {
                        var i = y * width + x0
                        for (x in x0 until x1) {
                            val p = argb[i++]
                            sum += 0.299f * (p shr 16 and 0xFF) + 0.587f * (p shr 8 and 0xFF) + 0.114f * (p and 0xFF)
                        }
                    }
                    out[oy * outWidth + ox] = sum / ((y1 - y0) * (x1 - x0))
                }
            }
            return Gray(outWidth, outHeight, out)
        }

        /**
         * A camera frame's luminance plane, [rowStride] bytes a row: the crop at [left], [top], [cropWidth] x
         * [cropHeight], turned upright by [rotation] degrees clockwise, averaged down to [outWidth] x [outHeight].
         */
        fun ofLuma(
            luma: ByteArray, rowStride: Int, left: Int, top: Int, cropWidth: Int, cropHeight: Int, rotation: Int,
            outWidth: Int, outHeight: Int,
        ): Gray {
            val out = FloatArray(outWidth * outHeight)
            val turn = (rotation % 360 + 360) % 360
            for (oy in 0 until outHeight) {
                val t0 = oy.toDouble() / outHeight
                val t1 = (oy + 1).toDouble() / outHeight
                for (ox in 0 until outWidth) {
                    val s0 = ox.toDouble() / outWidth
                    val s1 = (ox + 1).toDouble() / outWidth
                    // The upright cell's place in the frame as it came, in fractions of the crop.
                    val bx0: Double
                    val bx1: Double
                    val by0: Double
                    val by1: Double
                    when (turn) {
                        90 -> { bx0 = t0; bx1 = t1; by0 = 1 - s1; by1 = 1 - s0 }
                        180 -> { bx0 = 1 - s1; bx1 = 1 - s0; by0 = 1 - t1; by1 = 1 - t0 }
                        270 -> { bx0 = 1 - t1; bx1 = 1 - t0; by0 = s0; by1 = s1 }
                        else -> { bx0 = s0; bx1 = s1; by0 = t0; by1 = t1 }
                    }
                    val x0 = left + (bx0 * cropWidth).toInt()
                    val x1 = max(x0 + 1, left + (bx1 * cropWidth).toInt())
                    val y0 = top + (by0 * cropHeight).toInt()
                    val y1 = max(y0 + 1, top + (by1 * cropHeight).toInt())
                    var sum = 0
                    for (y in y0 until y1) {
                        var i = y * rowStride + x0
                        for (x in x0 until x1) sum += luma[i++].toInt() and 0xFF
                    }
                    out[oy * outWidth + ox] = sum.toFloat() / ((x1 - x0) * (y1 - y0))
                }
            }
            return Gray(outWidth, outHeight, out)
        }
    }
}

/** One camera frame against the old photo. */
data class Reading(
    /** How well the view as it is matches the old photo: 1 lined up, 0 nothing in common. */
    val score: Double,
    /**
     * The score with the view lined up as the guide says: the most turning, tilting, rotating and zooming can get from
     * where he stands, lower where the light or the scene has changed. Null until found.
     */
    val linedUp: Double? = null,
    /** The old view was found in the frame, surely enough to steer by. */
    val found: Boolean,
    /** The correlation peak's height above the rest of the search area, in standard deviations. */
    val confidence: Double,
    /** Degrees to turn the phone right; negative, left. */
    val turn: Double,
    /** Degrees to tilt it up; negative, down. */
    val tilt: Double,
    /** Degrees to rotate it clockwise; negative, anticlockwise. */
    val rotate: Double,
    /** How much larger things look than in the old photo: above 1, zoom out by it. */
    val scale: Double,
    /** The time this frame took, ms. */
    val millis: Double,
    /**
     * Match: how well the view frames the old photo, the share the two frames have in common as the guide's turn,
     * tilt, rotation and size put the old one in the view (intersection over union), the size against the zoom the
     * camera locks at; 1 lined up exactly at that zoom, whatever the light. Null until found.
     */
    val aim: Double? = null,
    /** Where the search put the old view's centre, grid pixels right of the frame's; meaningful once [found]. */
    val dx: Double = 0.0,
    /** And down from the frame's. */
    val dy: Double = 0.0,
)

/**
 * The camera's live match against the old photo: a score for the view as it is, and how far to turn, tilt, rotate
 * and zoom to line it up. Both pictures become doubled-angle gradient fields, (gx + i gy)² / (|g|² + ε²): the
 * directions of their edges, whichever side of an edge is the brighter, so exposure, the time of day and a sky gone
 * from dark to bright barely change them (orientation correlation: Fitch, Kadyrov, Christmas and Kittler, 2002).
 * The score is their correlation as they lie, at three blurs, so it climbs smoothly as the view comes in line. The
 * correlation's peak over all shifts, found by FFT, gives turn and tilt; a search over zoom and roll, a step a
 * frame, gives those. Light and a changed scene hold the score down even lined up, a day retake of a night photo
 * under a third, and lining up raised it from 0.226 only to 0.228 on a retake eight years on, so what he is shown,
 * Match, comes from where the search found the old view (Reading.aim). [old] is the old photo at twice the grid;
 * [priorScale] is how much larger things should look at first, from the zoom and the old photo's field of view;
 * [linedScale] is how much larger they look from the old photo's spot at the zoom the camera locks at, which Match
 * counts as lined up (Sight.lock). Not thread-safe: one thread feeds it.
 */
class LiveMatch(private val old: Gray, priorScale: Double = 1.0, private val linedScale: Double = 1.0) {
    val width = old.width / 2
    val height = old.height / 2
    private val cells = width * height
    private val reachX = width / 2
    private val reachY = height / 2
    private val fft = Fft(N)
    private val windowX = tukey(width)
    private val windowY = tukey(height)
    private val kernels = HashMap<Double, FloatArray>()

    private val blurred = FloatArray(cells)
    private val temp = FloatArray(cells)
    private val gx = FloatArray(cells)
    private val gy = FloatArray(cells)
    private val fieldRe = FloatArray(cells)
    private val fieldIm = FloatArray(cells)
    // The frame's fields at each of SCORE_BLURS, kept for the score lined up.
    private val liveFieldRe = Array(SCORE_BLURS.size) { FloatArray(cells) }
    private val liveFieldIm = Array(SCORE_BLURS.size) { FloatArray(cells) }
    private val liveEnergies = DoubleArray(SCORE_BLURS.size)
    private val liveRe = FloatArray(N * N)
    private val liveIm = FloatArray(N * N)
    private val corrRe = FloatArray(N * N)
    private val corrIm = FloatArray(N * N)

    private class Field(val re: FloatArray, val im: FloatArray, val energy: Double)

    private class Spectrum(val re: FloatArray, val im: FloatArray, val energy: Double)

    private class Peak(val dx: Double, val dy: Double, val value: Double, val confidence: Double)

    private val oldFields: List<Field>
    private val spectra = object : LinkedHashMap<Long, Spectrum>(CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Spectrum>?) = size > CACHE
    }

    // The search's place: zoom ZOOM_STEP^zoomAt, roll rollAt * ROLL_STEP degrees. The prior, in zoom steps, carries
    // the fraction a step the lattice cannot.
    private var prior = ln(priorScale.coerceIn(0.2, 5.0)) / ln(ZOOM_STEP)
    private var zoomAt = prior.roundToInt().coerceIn(ZOOM_RANGE)
    private var rollAt = 0
    private var zoomDrift = 0.0
    private var misses = 0

    // Where the old view was last found, in zoom and roll steps, the zoom carried along as he zooms; null when it has
    // not been found for FORGET frames. The search goes back there when the view is lost, and a peak elsewhere must be
    // SURE to count: the scene's size and roll change little while he aims, a wrong view's anyhow.
    private var foundZoom: Double? = null
    private var foundRoll = 0.0
    private var held = false
    private var lost = 0

    init {
        require(width + reachX < N && height + reachY < N) { "a $width x $height grid needs a larger FFT than $N" }
        val view = view(old, 1.0, 0.0, 0.0, 0.0).pixels
        oldFields = SCORE_BLURS.map { sigma ->
            val re = FloatArray(cells)
            val im = FloatArray(cells)
            Field(re, im, field(view, sigma, re, im))
        }
    }

    /** The camera zoomed by [factor]: things in the view grew by it. */
    fun zoomBy(factor: Double) {
        val steps = ln(factor) / ln(ZOOM_STEP)
        prior += steps
        foundZoom = foundZoom?.plus(steps)
        zoomDrift += steps
        val whole = zoomDrift.roundToInt()
        zoomDrift -= whole
        zoomAt = (zoomAt + whole).coerceIn(ZOOM_RANGE)
    }

    /** Reads one frame, [live] on the grid, its field of view [fovDegrees] across. */
    fun next(live: Gray, fovDegrees: Double): Reading {
        val start = System.nanoTime()
        require(live.width == width && live.height == height) { "the frame is ${live.width} x ${live.height}, the grid $width x $height" }
        var score = 0.0
        var liveEnergy = 0.0
        for ((k, sigma) in SCORE_BLURS.withIndex()) {
            val re = liveFieldRe[k]
            val im = liveFieldIm[k]
            val energy = field(live.pixels, sigma, re, im)
            liveEnergies[k] = energy
            val o = oldFields[k]
            score += correlation(re, im, energy, o.re, o.im, o.energy)
            if (sigma == SHIFT_BLUR) {
                liveEnergy = energy
                pad(re, im, liveRe, liveIm)
            }
        }
        score = (score / SCORE_BLURS.size).coerceIn(0.0, 1.0)
        fft.forward2d(liveRe, liveIm, height)

        val here = peak(spectrum(zoomAt, rollAt), liveEnergy)
        val around = NEIGHBOURS.mapNotNull { (dz, dr) ->
            val z = zoomAt + dz
            val r = rollAt + dr
            if (z in ZOOM_RANGE && r in ROLL_RANGE) Triple(dz, dr, peak(spectrum(z, r), liveEnergy)) else null
        }
        val best = around.maxByOrNull { it.third.value }
        val at: Peak
        var zoom = zoomAt.toDouble()
        var roll = rollAt.toDouble()
        if (best != null && best.third.value > here.value && best.third.confidence >= MOVE) {
            zoomAt += best.first
            rollAt += best.second
            at = best.third
            zoom = zoomAt.toDouble()
            roll = rollAt.toDouble()
        } else {
            at = here
            fun value(dz: Int, dr: Int) = around.firstOrNull { it.first == dz && it.second == dr }?.third?.value
            val less = value(-1, 0)
            val more = value(1, 0)
            if (less != null && more != null) zoom += parabola(less, here.value, more)
            val left = value(0, -1)
            val right = value(0, 1)
            if (left != null && right != null) roll += parabola(left, here.value, right)
        }

        val last = foundZoom
        val near = last == null || (abs(zoom - last) <= JUMP_ZOOM && abs(roll - foundRoll) <= JUMP_ROLL)
        val found = at.confidence >= needed(last != null, near, held)
        held = found
        if (found) {
            foundZoom = zoom
            foundRoll = roll
            misses = 0
            lost = 0
        } else {
            if (++lost >= FORGET) foundZoom = null
            if (++misses >= MISSES) {
                zoomAt = (foundZoom ?: prior).roundToInt().coerceIn(ZOOM_RANGE)
                rollAt = if (foundZoom != null) foundRoll.roundToInt().coerceIn(ROLL_RANGE) else 0
                misses = 0
            }
        }
        val focal = width / 2.0 / tan(Math.toRadians(fovDegrees) / 2)
        val scale = ZOOM_STEP.pow(zoom)
        return Reading(
            score = score,
            linedUp = if (found) linedUp(scale, roll * ROLL_STEP, at.dx, at.dy) else null,
            found = found,
            confidence = at.confidence,
            turn = Math.toDegrees(atan(at.dx / focal)),
            tilt = -Math.toDegrees(atan(at.dy / focal)),
            rotate = roll * ROLL_STEP,
            scale = scale,
            millis = (System.nanoTime() - start) / 1e6,
            aim = if (found) overlap(width.toDouble(), height.toDouble(), at.dx, at.dy, scale / linedScale, roll * ROLL_STEP) else null,
            dx = at.dx,
            dy = at.dy,
        )
    }

    /**
     * The score of the frame whose fields are kept against the old photo seen zoomed by [scale], rolled [rollDegrees]
     * and shifted by [dx], [dy]: lined up with the frame, where the search found it.
     */
    private fun linedUp(scale: Double, rollDegrees: Double, dx: Double, dy: Double): Double {
        val lined = view(old, scale, rollDegrees, dx, dy).pixels
        var total = 0.0
        for ((k, sigma) in SCORE_BLURS.withIndex()) {
            val energy = field(lined, sigma, fieldRe, fieldIm)
            total += correlation(fieldRe, fieldIm, energy, liveFieldRe[k], liveFieldIm[k], liveEnergies[k])
        }
        return total / SCORE_BLURS.size
    }

    private fun correlation(aRe: FloatArray, aIm: FloatArray, aEnergy: Double, bRe: FloatArray, bIm: FloatArray, bEnergy: Double): Double {
        var dot = 0.0
        for (i in 0 until cells) dot += aRe[i] * bRe[i] + aIm[i] * bIm[i]
        return dot / sqrt(aEnergy * bEnergy + TINY)
    }

    /** The old photo's spectrum zoomed [zoomStep] steps and rolled [rollStep], kept for the next frames. */
    private fun spectrum(zoomStep: Int, rollStep: Int): Spectrum {
        val key = (zoomStep.toLong() shl 32) or (rollStep.toLong() and 0xFFFFFFFFL)
        spectra[key]?.let { return it }
        val view = view(old, ZOOM_STEP.pow(zoomStep), rollStep * ROLL_STEP, 0.0, 0.0)
        val energy = field(view.pixels, SHIFT_BLUR, fieldRe, fieldIm)
        val re = FloatArray(N * N)
        val im = FloatArray(N * N)
        pad(fieldRe, fieldIm, re, im)
        fft.forward2d(re, im, height)
        return Spectrum(re, im, energy).also { spectra[key] = it }
    }

    /** The correlation of the live spectrum with [old]'s over the shifts within reach: its peak and confidence. */
    private fun peak(old: Spectrum, liveEnergy: Double): Peak {
        for (k in 0 until N * N) {
            val lr = liveRe[k]
            val li = liveIm[k]
            val or = old.re[k]
            val oi = old.im[k]
            corrRe[k] = lr * or + li * oi
            corrIm[k] = li * or - lr * oi
        }
        fft.inverse2d(corrRe, corrIm, reachY + 1)
        fun at(dx: Int, dy: Int) = corrRe[((dy + N) % N) * N + (dx + N) % N].toDouble()
        var best = -Double.MAX_VALUE
        var bx = 0
        var by = 0
        for (dy in -reachY..reachY) {
            for (dx in -reachX..reachX) {
                val v = at(dx, dy)
                if (v > best) {
                    best = v
                    bx = dx
                    by = dy
                }
            }
        }
        val fx = parabola(at(bx - 1, by), best, at(bx + 1, by))
        val fy = parabola(at(bx, by - 1), best, at(bx, by + 1))
        var sum = 0.0
        var squares = 0.0
        var n = 0
        for (dy in -reachY..reachY) {
            for (dx in -reachX..reachX) {
                if (abs(dx - bx) <= GUARD && abs(dy - by) <= GUARD) continue
                val v = at(dx, dy)
                sum += v
                squares += v * v
                n++
            }
        }
        val mean = sum / n
        val spread = sqrt(max(squares / n - mean * mean, TINY))
        val norm = N.toDouble() * N * sqrt(liveEnergy * old.energy + TINY)
        return Peak(bx + fx, by + fy, best / norm, (best - mean) / spread)
    }

    /** Fills [re] and [im] with the windowed doubled-angle gradient field of [pixels] blurred by [sigma]; its energy. */
    private fun field(pixels: FloatArray, sigma: Double, re: FloatArray, im: FloatArray): Double {
        blur(pixels, sigma, blurred)
        var total = 0.0
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                val i = y * width + x
                val a = (blurred[i + 1] - blurred[i - 1]) * 0.5f
                val b = (blurred[i + width] - blurred[i - width]) * 0.5f
                gx[i] = a
                gy[i] = b
                total += a * a + b * b
            }
        }
        val eps = (EPS * total / cells).toFloat() + 1e-9f
        var energy = 0.0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                if (x == 0 || y == 0 || x == width - 1 || y == height - 1) {
                    re[i] = 0f
                    im[i] = 0f
                    continue
                }
                val a = gx[i]
                val b = gy[i]
                val w = windowX[x] * windowY[y] / (a * a + b * b + eps)
                val r = (a * a - b * b) * w
                val m = 2 * a * b * w
                re[i] = r
                im[i] = m
                energy += r * r + m * m
            }
        }
        return energy
    }

    /** A Gaussian blur of [sigma] pixels, the picture's edge repeated beyond it. */
    private fun blur(src: FloatArray, sigma: Double, dst: FloatArray) {
        val kernel = kernels.getOrPut(sigma) { gaussian(sigma) }
        val r = kernel.size / 2
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var sum = 0f
                for (k in -r..r) sum += kernel[k + r] * src[row + (x + k).coerceIn(0, width - 1)]
                temp[row + x] = sum
            }
        }
        for (y in 0 until height) {
            for (x in 0 until width) {
                var sum = 0f
                for (k in -r..r) sum += kernel[k + r] * temp[(y + k).coerceIn(0, height - 1) * width + x]
                dst[y * width + x] = sum
            }
        }
    }

    /** [re] and [im] into the top left of an N x N array, the rest zero. */
    private fun pad(re: FloatArray, im: FloatArray, outRe: FloatArray, outIm: FloatArray) {
        outRe.fill(0f)
        outIm.fill(0f)
        for (y in 0 until height) {
            System.arraycopy(re, y * width, outRe, y * N, width)
            System.arraycopy(im, y * width, outIm, y * N, width)
        }
    }

    companion object {
        /** The grid's long side, pixels. */
        const val LONG_SIDE = 160

        /** Zoom and roll search steps: 3% and 1 degree. */
        const val ZOOM_STEP = 1.03
        const val ROLL_STEP = 1.0

        /** The confidence to steer by. On 40 of his photos, made-up views of the same scene never fell below 9.3,
         * and unrelated photos never rose above 5.5. */
        const val FOUND = 7.0

        /** A view found the frame before stays found down to this, above every unrelated photo's 5.5. */
        const val HOLD = 6.0

        /**
         * A peak at a zoom or roll far from where the view was found lately counts only this sure, as made-up views of
         * the same scene stood in 95% of tries. On 2026-10-25 at 12:30 the old view, found 1.27 times as large, was
         * lost; the search, sent back to the zoom the old photo's field of view suggests, locked onto a wrong view
         * 0.97 times as large, 7 to 8 sure.
         */
        const val SURE = 9.3

        /** Far, for [SURE]: zoom steps (12.6% either way) and roll steps (degrees). */
        private const val JUMP_ZOOM = 4.0
        private const val JUMP_ROLL = 4.0

        /** Not found this many frames in a row, 10 seconds, the view is no longer looked for where it was found. */
        private const val FORGET = 80

        private const val N = 256
        private const val EPS = 0.25
        private const val TAPER = 0.4
        private const val SHIFT_BLUR = 1.0
        private val SCORE_BLURS = listOf(1.0, 2.0, 4.0)
        private val ZOOM_RANGE = -30..30
        private val ROLL_RANGE = -20..20
        private val NEIGHBOURS = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        private const val GUARD = 3
        private const val MOVE = 5.0
        private const val MISSES = 16
        private const val CACHE = 24
        private const val TINY = 1e-30

        /** The grid for a picture [width] x [height]: [LONG_SIDE] pixels along its long side. */
        fun grid(width: Int, height: Int): kotlin.Pair<Int, Int> =
            if (width >= height) LONG_SIDE to max(8, (LONG_SIDE.toDouble() * height / width).roundToInt())
            else max(8, (LONG_SIDE.toDouble() * width / height).roundToInt()) to LONG_SIDE

        /**
         * [picture], at twice the grid, as a camera would see it zoomed by [scale], rolled [rollDegrees] clockwise and
         * shifted by [dx], [dy] grid pixels (positive right and down), averaged down to the grid. Beyond the picture
         * its edge repeats.
         */
        fun view(picture: Gray, scale: Double, rollDegrees: Double, dx: Double, dy: Double): Gray {
            val w = picture.width / 2
            val h = picture.height / 2
            val out = FloatArray(w * h)
            val cx = picture.width / 2.0
            val cy = picture.height / 2.0
            val angle = Math.toRadians(rollDegrees)
            val c = cos(angle) / scale
            val s = sin(angle) / scale
            for (oy in 0 until h) {
                for (ox in 0 until w) {
                    var sum = 0f
                    for (sub in 0 until 4) {
                        val qx = 2 * ox + (sub and 1) + 0.5 - cx - 2 * dx
                        val qy = 2 * oy + (sub shr 1) + 0.5 - cy - 2 * dy
                        sum += sample(picture, cx + c * qx + s * qy - 0.5, cy - s * qx + c * qy - 0.5)
                    }
                    out[oy * w + ox] = sum / 4
                }
            }
            return Gray(w, h, out)
        }

        private fun sample(p: Gray, x: Double, y: Double): Float {
            val xc = x.coerceIn(0.0, p.width - 1.0)
            val yc = y.coerceIn(0.0, p.height - 1.0)
            val x0 = xc.toInt()
            val y0 = yc.toInt()
            val x1 = min(x0 + 1, p.width - 1)
            val y1 = min(y0 + 1, p.height - 1)
            val fx = (xc - x0).toFloat()
            val fy = (yc - y0).toFloat()
            val a = p.pixels[y0 * p.width + x0]
            val b = p.pixels[y0 * p.width + x1]
            val c = p.pixels[y1 * p.width + x0]
            val d = p.pixels[y1 * p.width + x1]
            return (a + (b - a) * fx) * (1 - fy) + (c + (d - c) * fx) * fy
        }

        /** The confidence a peak needs to count as found: [SURE] where the view was found lately ([remembered]) but not
         * [near] this zoom and roll, [HOLD] where it was found the frame before ([held]), else [FOUND]. */
        internal fun needed(remembered: Boolean, near: Boolean, held: Boolean): Double = when {
            remembered && !near -> SURE
            held -> HOLD
            else -> FOUND
        }

        /**
         * The share two frames [width] x [height] have in common, intersection over union: the view's, and the old
         * photo's as [view] draws it there, its centre [dx], [dy] from the view's, [scale] times as large and turned
         * [rollDegrees].
         */
        internal fun overlap(width: Double, height: Double, dx: Double, dy: Double, scale: Double, rollDegrees: Double): Double {
            val angle = Math.toRadians(rollDegrees)
            val c = cos(angle) * scale
            val s = sin(angle) * scale
            var shape = listOf(-1.0 to -1.0, 1.0 to -1.0, 1.0 to 1.0, -1.0 to 1.0).map { (sx, sy) ->
                val x = sx * width / 2
                val y = sy * height / 2
                (dx + c * x - s * y) to (dy + s * x + c * y)
            }
            // Cut to the view by each of its sides in turn (Sutherland and Hodgman): what lies within, positive.
            val sides = listOf<(kotlin.Pair<Double, Double>) -> Double>(
                { width / 2 - it.first }, { width / 2 + it.first }, { height / 2 - it.second }, { height / 2 + it.second },
            )
            for (within in sides) {
                val cut = ArrayList<kotlin.Pair<Double, Double>>()
                for (k in shape.indices) {
                    val a = shape[k]
                    val b = shape[(k + 1) % shape.size]
                    val da = within(a)
                    val db = within(b)
                    if (da >= 0) cut += a
                    if ((da >= 0) != (db >= 0)) {
                        val t = da / (da - db)
                        cut += (a.first + t * (b.first - a.first)) to (a.second + t * (b.second - a.second))
                    }
                }
                shape = cut
                if (shape.isEmpty()) return 0.0
            }
            var twice = 0.0
            for (k in shape.indices) {
                val (x0, y0) = shape[k]
                val (x1, y1) = shape[(k + 1) % shape.size]
                twice += x0 * y1 - x1 * y0
            }
            val common = abs(twice) / 2
            return common / (width * height * (1 + scale * scale) - common)
        }

        /** Where a parabola through three equally spaced values peaks, from -0.5 to 0.5 about the middle one. */
        internal fun parabola(before: Double, middle: Double, after: Double): Double {
            val d = before - 2 * middle + after
            return if (d >= 0) 0.0 else (0.5 * (before - after) / d).coerceIn(-0.5, 0.5)
        }

        private fun tukey(n: Int): FloatArray {
            val w = FloatArray(n) { 1f }
            val k = max(1, (TAPER * n / 2).toInt())
            for (i in 0 until k) {
                val v = (0.5 * (1 - cos(PI * (i + 0.5) / k))).toFloat()
                w[i] = v
                w[n - 1 - i] = v
            }
            return w
        }

        private fun gaussian(sigma: Double): FloatArray {
            val r = ceil(3 * sigma).toInt()
            val k = FloatArray(2 * r + 1) { exp(-((it - r) * (it - r)) / (2 * sigma * sigma)).toFloat() }
            val sum = k.sum()
            for (i in k.indices) k[i] /= sum
            return k
        }
    }
}

/** Radix-2 complex FFT of [n] points, in place; n a power of two. */
internal class Fft(private val n: Int) {
    private val bits = Integer.numberOfTrailingZeros(n)
    private val cosines = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val sines = FloatArray(n / 2) { sin(2 * PI * it / n).toFloat() }
    private val reversed = IntArray(n) { Integer.reverse(it) ushr (32 - bits) }

    init {
        require(n >= 2 && n and (n - 1) == 0) { "$n is not a power of two" }
    }

    /** One transform of the [n] values at [offset], [offset] + [stride] and on; [inverse] leaves out the 1/n. */
    fun transform(re: FloatArray, im: FloatArray, offset: Int, stride: Int, inverse: Boolean) {
        for (i in 0 until n) {
            val j = reversed[i]
            if (j > i) {
                val a = offset + i * stride
                val b = offset + j * stride
                val tr = re[a]
                re[a] = re[b]
                re[b] = tr
                val ti = im[a]
                im[a] = im[b]
                im[b] = ti
            }
        }
        val sign = if (inverse) 1f else -1f
        var half = 1
        while (half < n) {
            val step = n / (2 * half)
            var start = 0
            while (start < n) {
                for (k in 0 until half) {
                    val wr = cosines[k * step]
                    val wi = sign * sines[k * step]
                    val a = offset + (start + k) * stride
                    val b = a + half * stride
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                }
                start += 2 * half
            }
            half *= 2
        }
    }

    /** The 2D transform of an [n] x [n] array whose rows from [rows] on are zero. */
    fun forward2d(re: FloatArray, im: FloatArray, rows: Int) {
        for (y in 0 until rows) transform(re, im, y * n, 1, false)
        for (x in 0 until n) transform(re, im, x, n, false)
    }

    /** The inverse 2D transform, without the 1/n², complete only in the rows within [reach] of row 0, wrapping. */
    fun inverse2d(re: FloatArray, im: FloatArray, reach: Int) {
        for (x in 0 until n) transform(re, im, x, n, true)
        for (y in 0..reach) transform(re, im, y * n, 1, true)
        for (y in n - reach until n) transform(re, im, y * n, 1, true)
    }
}
