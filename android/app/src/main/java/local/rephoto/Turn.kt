package local.rephoto

import java.util.Random
import java.util.stream.Collectors
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import org.opencv.core.Core
import org.opencv.core.CvException
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video

/** A photo's camera as a pinhole: its upright picture's size, and its focal length in pixels. */
internal class Pinhole(val width: Int, val height: Int, val focal: Double) {
    fun matrix(zoom: Double = 1.0) = doubleArrayOf(focal * zoom, 0.0, width / 2.0, 0.0, focal * zoom, height / 2.0, 0.0, 0.0, 1.0)
}

/** 3 x 3 homographies, row by row, and the turn of a camera as one. */
internal object Homography {
    /** A photo without a field of view is taken to see what a phone's main camera sees, 26 mm on a 35 mm camera. */
    const val DEFAULT_FOCAL_35MM = 26.0

    /** The camera of an upright picture [width] x [height] that saw [fov] degrees across it. */
    fun camera(width: Int, height: Int, fov: Double?): Pinhole {
        val across = fov ?: Sight.angleAcross(DEFAULT_FOCAL_35MM, width.toDouble() / height)
        return Pinhole(width, height, width / 2.0 / tan(Math.toRadians(across) / 2))
    }

    /**
     * From the retake's pixels to the old photo's, for a retake that looked [turn] degrees right of the old photo and
     * [tilt] up, whose picture turns [roll] degrees clockwise to line up, through a lens [zoom] times as long as its
     * field of view says: K_old R K_retake^-1.
     */
    fun turned(old: Pinhole, new: Pinhole, turn: Double, tilt: Double, roll: Double, zoom: Double): DoubleArray {
        val t = Math.toRadians(turn)
        val p = Math.toRadians(tilt)
        val r = Math.toRadians(roll)
        val right = doubleArrayOf(cos(t), 0.0, sin(t), 0.0, 1.0, 0.0, -sin(t), 0.0, cos(t))
        val up = doubleArrayOf(1.0, 0.0, 0.0, 0.0, cos(p), -sin(p), 0.0, sin(p), cos(p))
        val clockwise = doubleArrayOf(cos(r), -sin(r), 0.0, sin(r), cos(r), 0.0, 0.0, 0.0, 1.0)
        return normalized(old.matrix() * right * up * clockwise * inverse(new.matrix(zoom)))
    }

    operator fun DoubleArray.times(b: DoubleArray) = DoubleArray(9) { k ->
        val i = 3 * (k / 3)
        val j = k % 3
        this[i] * b[j] + this[i + 1] * b[3 + j] + this[i + 2] * b[6 + j]
    }

    fun inverse(m: DoubleArray): DoubleArray {
        val c00 = m[4] * m[8] - m[5] * m[7]
        val c01 = m[5] * m[6] - m[3] * m[8]
        val c02 = m[3] * m[7] - m[4] * m[6]
        val det = m[0] * c00 + m[1] * c01 + m[2] * c02
        return doubleArrayOf(
            c00 / det, (m[2] * m[7] - m[1] * m[8]) / det, (m[1] * m[5] - m[2] * m[4]) / det,
            c01 / det, (m[0] * m[8] - m[2] * m[6]) / det, (m[2] * m[3] - m[0] * m[5]) / det,
            c02 / det, (m[1] * m[6] - m[0] * m[7]) / det, (m[0] * m[4] - m[1] * m[3]) / det,
        )
    }

    fun normalized(h: DoubleArray) = DoubleArray(9) { h[it] / h[8] }

    fun scaling(x: Double, y: Double = x) = doubleArrayOf(x, 0.0, 0.0, 0.0, y, 0.0, 0.0, 0.0, 1.0)

    fun project(h: DoubleArray, x: Double, y: Double): kotlin.Pair<Double, Double> {
        val w = h[6] * x + h[7] * y + h[8]
        return (h[0] * x + h[1] * y + h[2]) / w to (h[3] * x + h[4] * y + h[5]) / w
    }

    /** The share of the old frame the retake covers once drawn into it by [h], on a 32 x 24 grid. */
    fun coverage(h: DoubleArray, oldWidth: Int, oldHeight: Int, newWidth: Int, newHeight: Int): Double {
        val back = inverse(h)
        var inside = 0
        for (row in 0 until 24) for (col in 0 until 32) {
            val (x, y) = project(back, (col + 0.5) * oldWidth / 32, (row + 0.5) * oldHeight / 24)
            if (x >= 0 && x < newWidth && y >= 0 && y < newHeight) inside++
        }
        return inside / (32.0 * 24.0)
    }

    /** How far apart [one] and [other] put the retake's points, at most, on a 3 x 3 grid from 10% to 90% of its
     * [width] x [height]. */
    fun moved(one: DoubleArray, other: DoubleArray, width: Int, height: Int): Double {
        var most = 0.0
        for (x in doubleArrayOf(0.1, 0.5, 0.9)) for (y in doubleArrayOf(0.1, 0.5, 0.9)) {
            val (ax, ay) = project(one, x * width, y * height)
            val (bx, by) = project(other, x * width, y * height)
            most = max(most, hypot(ax - bx, ay - by))
        }
        return most
    }
}

/** SIFT's matches between the two photos, in the pixels of the pictures given to [Turn.find]: x and y of each match
 * after the other, in the old photo and in the retake. */
internal class Matches(val old: DoubleArray, val new: DoubleArray) {
    val count get() = old.size / 2
}

/**
 * The retake as its camera would have seen the old photo's view from where it stood: turned, tilted, rolled and
 * zoomed, or bent from there to line up one flat surface filling much of the frame, matching Python
 * rephoto_adjust.first() number for number. Each camera comes from its
 * photo's field of view; a photo without one is taken to see what the other does, as a retake framed like its old
 * photo would, and with neither, what [Homography.DEFAULT_FOCAL_35MM] sees.
 *
 * The search compares edge directions, the live match's measure: for each zoom from 0.6 to 1.6 times what the fields
 * of view say, 4% apart, and each roll up to 6 degrees either way, 2 apart, the turn and tilt that line the edges up
 * best, by FFT on pictures [SEARCH_SIDE] long. The [STARTS] surest, and the turns SIFT's matches agree with
 *, are refined on all four numbers on pictures [ROUGH_SIDE] long, by steps that halve,
 * and the best of them again at [WORK_SIDE], where ECC tries the bend.
 */
internal object Turn {
    private const val ZOOM_LOW = 0.6
    private const val ZOOM_HIGH = 1.6
    private const val ZOOM_STEP = 1.04
    private const val ROLLS = 6.0
    private const val ROLL_STEP = 2.0
    private const val SEARCH_SIDE = 256
    private const val SEARCH_BLUR = 2.0
    // How many of the search's surest finds are refined: by the correlation peak's height over the rest of the
    // search area, in standard deviations, within GUARD pixels of it left out.
    private const val STARTS = 3
    private const val GUARD = 3
    // The search also starts from the turns that put the most of SIFT's matches within each of MATCHED_TOLERANCES of
    // the old frame's diagonal, when at least MATCHED_AGREE of them are and there are MIN_MATCHES to fit.
    // Edges that run mostly level (a horizon, a shore, strata) line up along themselves at any turn, so the
    // correlation peaks where the pictures overlap most, at no turn, and the right turn can be none of its surest.
    // Wrong matches agree with some turn too, mostly 2 to 5 of them on his pairs. Each turn is the best of the turns
    // through TURN_TRIES random pairs of matches, then refined with a bounded loss (matching fit_turn()).
    private val MATCHED_TOLERANCES = listOf(0.005, 0.01, 0.02)
    const val MATCHED_AGREE = 8
    private const val MIN_MATCHES = 12
    private const val TURN_TRIES = 500
    // The refinement's first steps: turn, tilt and roll in degrees, and the zoom's logarithm. They halve when no step
    // does better: on pictures ROUGH_SIDE long until ROUGH_FINEST times smaller, then on pictures WORK_SIDE long from
    // twice that until FINEST times smaller.
    private val STEPS = doubleArrayOf(0.5, 0.5, 0.75, 0.015)
    private const val ROUGH_SIDE = 400
    private const val ROUGH_FINEST = 8
    private const val WORK_SIDE = 800
    private const val FINEST = 32
    private val LIMITS = arrayOf(-30.0..30.0, -30.0..30.0, -10.0..10.0, ln(0.5)..ln(2.0))
    private val SCORE_BLURS = doubleArrayOf(1.0, 2.0, 4.0)
    // The edge field's floor, a share of the picture's mean gradient energy, as in LiveMatch.
    private const val EPS = 0.25
    // ECC's bend of the turn, all eight numbers free, on the two pictures' edge strength (blurred EDGE_BLUR, then each
    // of ECC_BLURS in turn): kept when it lines up BEND_GAIN more and puts no point of the retake (on a 3 x 3 grid from
    // 10% to 90% of it) farther from where the turn put it than BEND_MOVE of the old frame's diagonal.
    private const val EDGE_BLUR = 1.5
    private val ECC_BLURS = doubleArrayOf(4.0, 2.0, 1.0)
    private const val BEND_GAIN = 0.25
    private const val BEND_MOVE = 0.1
    /** A turn must cover this much of the old frame. */
    const val MIN_COVERAGE = 0.35

    /** The best turn, or its bend: the homography from the retake's pixels to the old photo's, as given to [find], and
     * the turn's numbers. */
    class Found(
        val homography: DoubleArray,
        /** ECC bent the turn to line up one flat surface; [homography] is the bend. */
        val bent: Boolean,
        /** Degrees the retake looked right of the old photo; negative, left. */
        val turn: Double,
        /** Degrees it looked up; negative, down. */
        val tilt: Double,
        /** Degrees its picture turns clockwise to line up; negative, anticlockwise. */
        val roll: Double,
        /** How many times as large things look in it as in the old photo, each against its width. */
        val scale: Double,
        val coverage: Double,
        /** How well its edges run with the old photo's, -1 to 1, by [homography] and as taken. */
        val agreement: Double,
        val asTaken: Double,
    ) {
        /** It lines the retake up better than as taken, over enough of the old frame. */
        val linesUp get() = agreement > asTaken && coverage >= MIN_COVERAGE

        /** Alignment method identifier. */
        val method get() = if (bent) "plane" else "turn"
    }

    /** [old] and [new] upright, RGBA, each with its field of view across in degrees, or null where unknown; [matches],
     * SIFT's between them, where found. */
    fun find(old: Mat, new: Mat, oldFov: Double?, newFov: Double?, matches: Matches? = null): Found {
        val oldCamera = Homography.camera(old.cols(), old.rows(), oldFov ?: newFov)
        val newCamera = Homography.camera(new.cols(), new.rows(), newFov ?: oldFov)
        val starts = Work(old, new, SEARCH_SIDE).use { search(it, oldCamera, newCamera) } +
            (matches?.let { matchedTurns(oldCamera, newCamera, it) } ?: emptyList())
        val roughly = Work(old, new, ROUGH_SIDE).use { rough ->
            IntStream.range(0, starts.size).parallel()
                .mapToObj { refine(rough, oldCamera, newCamera, starts[it], 1, ROUGH_FINEST) }
                .collect(Collectors.toList())
                .maxBy { it.second }.first
        }
        return Work(old, new, WORK_SIDE).use { work ->
            val (best, turnScore) = refine(work, oldCamera, newCamera, roughly, 2 * ROUGH_FINEST, FINEST)
            val turned = Homography.turned(oldCamera, newCamera, best[0], best[1], best[2], best[3])
            var homography = turned
            var score = turnScore
            val bend = work.bend(turned)
            if (bend != null &&
                Homography.moved(bend, turned, new.cols(), new.rows()) <= BEND_MOVE * hypot(old.cols().toDouble(), old.rows().toDouble())
            ) {
                val bendScore = work.score(bend)
                if (bendScore > turnScore + BEND_GAIN * abs(turnScore)) {
                    homography = bend
                    score = bendScore
                }
            }
            val asTaken = work.score(Homography.scaling(old.cols().toDouble() / new.cols(), old.rows().toDouble() / new.rows()))
            Found(
                homography, homography !== turned, best[0], best[1], best[2],
                scale = (newCamera.focal * best[3] / newCamera.width) / (oldCamera.focal / oldCamera.width),
                coverage = Homography.coverage(homography, old.cols(), old.rows(), new.cols(), new.rows()),
                agreement = score,
                asTaken = asTaken,
            )
        }
    }

    /** The [STARTS] surest (turn, tilt, roll, zoom): for each zoom and roll on the grid, the retake drawn into the old
     * frame and the shift that lines its edges up with the old photo's best, by FFT; a shift is a turn and a tilt. */
    private fun search(small: Work, old: Pinhole, new: Pinhole): List<DoubleArray> {
        val width = small.old.cols()
        val height = small.old.rows()
        val oldSpectrum = spectrum(field(small.old, SEARCH_BLUR), null, width, height)
        val focal = old.focal * small.oldScale
        val reachX = width / 2
        val reachY = height / 2
        val rows = 2 * height
        val cols = 2 * width
        val zooms = (ceil(ln(ZOOM_LOW) / ln(ZOOM_STEP)).toInt()..floor(ln(ZOOM_HIGH) / ln(ZOOM_STEP)).toInt()).map { ZOOM_STEP.pow(it) }
        val rolls = generateSequence(-ROLLS) { it + ROLL_STEP }.takeWhile { it < ROLLS + ROLL_STEP / 2 }.toList()
        val tries = zooms.flatMap { zoom -> rolls.map { roll -> zoom to roll } }
        val found = try {
            IntStream.range(0, tries.size).parallel().mapToObj { k ->
                val (zoom, roll) = tries[k]
                val (warped, valid) = small.warp(Homography.turned(old, new, 0.0, 0.0, roll, zoom))
                val spectrum = try { spectrum(field(warped, SEARCH_BLUR), valid, width, height) } finally { warped.release() }
                val correlation = correlate(oldSpectrum, spectrum, rows, cols)
                fun at(dx: Int, dy: Int) = correlation[((dy + rows) % rows) * cols + (dx + cols) % cols]
                var best = -Float.MAX_VALUE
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
                var sum = 0.0
                var squares = 0.0
                var n = 0
                for (dy in -reachY..reachY) {
                    for (dx in -reachX..reachX) {
                        if (abs(dx - bx) <= GUARD && abs(dy - by) <= GUARD) continue
                        val v = at(dx, dy).toDouble()
                        sum += v
                        squares += v * v
                        n++
                    }
                }
                val mean = sum / n
                val confidence = (best - mean) / (sqrt(max(squares / n - mean * mean, 0.0)) + 1e-12)
                doubleArrayOf(confidence, Math.toDegrees(atan(bx / focal)), -Math.toDegrees(atan(by / focal)), roll, zoom)
            }.collect(Collectors.toList())
        } finally {
            oldSpectrum.release()
        }
        return found.sortedByDescending { it[0] }.take(STARTS).map { it.copyOfRange(1, 5) }
    }

    /** (turn, tilt, roll, zoom) from [start], refined on the edge measure: each number a step either way, the best
     * kept, the steps halved when none does better, from STEPS / [coarsest] to STEPS / [finest]; and its score. */
    private fun refine(work: Work, old: Pinhole, new: Pinhole, start: DoubleArray, coarsest: Int, finest: Int): kotlin.Pair<DoubleArray, Double> {
        var numbers = doubleArrayOf(start[0], start[1], start[2], ln(start[3]))
        var steps = DoubleArray(4) { STEPS[it] / coarsest }
        fun score(trial: DoubleArray) = work.score(Homography.turned(old, new, trial[0], trial[1], trial[2], exp(trial[3])))
        var best = score(numbers)
        while (steps[0] >= STEPS[0] / finest) {
            var moved = false
            for (i in 0 until 4) {
                for (sign in intArrayOf(1, -1)) {
                    val trial = numbers.copyOf()
                    trial[i] += sign * steps[i]
                    if (trial[i] !in LIMITS[i]) continue
                    val value = score(trial)
                    if (value > best) {
                        numbers = trial
                        best = value
                        moved = true
                    }
                }
            }
            if (!moved) steps = DoubleArray(4) { steps[it] / 2 }
        }
        return doubleArrayOf(numbers[0], numbers[1], numbers[2], exp(numbers[3])) to best
    }

    /** For each of MATCHED_TOLERANCES, the turn (turn, tilt, roll, zoom) that puts the most of [matches] within it,
     * when at least MATCHED_AGREE matches agree (matching matched_turns()). */
    fun matchedTurns(old: Pinhole, new: Pinhole, matches: Matches): List<DoubleArray> {
        val n = matches.count
        if (n < MIN_MATCHES) return emptyList()
        val random = Random(0)
        val tries = arrayListOf(doubleArrayOf(0.0, 0.0, 0.0, 1.0))
        repeat(TURN_TRIES) {
            val a = random.nextInt(n)
            val b = random.nextInt(n)
            if (a != b) turnThrough(old, new, matches, a, b)?.let { tries += it }
        }
        val diagonal = hypot(old.width.toDouble(), old.height.toDouble())
        return MATCHED_TOLERANCES.mapNotNull { share ->
            val tolerance = share * diagonal
            fitTurn(old, new, matches, tries, tolerance).takeIf { agreeing(old, new, it, matches, tolerance) >= MATCHED_AGREE }
        }
    }

    /** The turn through matches [a] and [b]: the zoom that makes the angle between their rays in the retake what it is
     * in the old photo, by bisection, then the rotation that turns the retake's two rays onto the old photo's; null
     * when no zoom within LIMITS does, or the turn is beyond them. */
    fun turnThrough(old: Pinhole, new: Pinhole, matches: Matches, a: Int, b: Int): DoubleArray? {
        val oldA = ray(old, matches.old, a, 1.0)
        val oldB = ray(old, matches.old, b, 1.0)
        val wanted = dot(oldA, oldB)
        fun cosine(logZoom: Double) = dot(ray(new, matches.new, a, exp(logZoom)), ray(new, matches.new, b, exp(logZoom)))
        var low = LIMITS[3].start
        var high = LIMITS[3].endInclusive
        // A longer lens narrows the angle.
        if (cosine(low) > wanted || wanted > cosine(high)) return null
        repeat(40) {
            val middle = (low + high) / 2
            if (cosine(middle) > wanted) high = middle else low = middle
        }
        val zoom = exp((low + high) / 2)
        // With their angles alike, the two rays fix the rotation: each pair's orthonormal frame (TRIAD), the same
        // rotation via Wahba's problem.
        val oldFrame = frame(oldA, oldB) ?: return null
        val newFrame = frame(ray(new, matches.new, a, zoom), ray(new, matches.new, b, zoom)) ?: return null
        val r = with(Homography) { oldFrame * transposed(newFrame) }
        // turned()'s rotation is right(turn) up(tilt) clockwise(roll), turning the retake's rays into the old photo's.
        val tilt = Math.toDegrees(asin((-r[5]).coerceIn(-1.0, 1.0)))
        val roll = Math.toDegrees(atan2(r[3], r[4]))
        val turn = Math.toDegrees(atan2(r[2], r[8]))
        if (turn !in LIMITS[0] || tilt !in LIMITS[1] || roll !in LIMITS[2]) return null
        return doubleArrayOf(turn, tilt, roll, zoom)
    }

    /** The turn that puts the most of [matches] within [tolerance] pixels: the first best of [tries], then refined on
     * all of them with a bounded loss, unless that puts fewer within. */
    private fun fitTurn(old: Pinhole, new: Pinhole, matches: Matches, tries: List<DoubleArray>, tolerance: Double): DoubleArray {
        var best = tries[0]
        var most = agreeing(old, new, best, matches, tolerance)
        for (k in 1 until tries.size) {
            val count = agreeing(old, new, tries[k], matches, tolerance)
            if (count > most) {
                best = tries[k]
                most = count
            }
        }
        val refined = bounded(old, new, matches, best, tolerance)
        return if (agreeing(old, new, refined, matches, tolerance) >= most) refined else best
    }

    /** How many of [matches] the turn [numbers] puts within [tolerance] pixels of their old points. */
    private fun agreeing(old: Pinhole, new: Pinhole, numbers: DoubleArray, matches: Matches, tolerance: Double): Int {
        val h = Homography.turned(old, new, numbers[0], numbers[1], numbers[2], numbers[3])
        var count = 0
        for (i in 0 until matches.count) {
            val (x, y) = Homography.project(h, matches.new[2 * i], matches.new[2 * i + 1])
            if (hypot(x - matches.old[2 * i], y - matches.old[2 * i + 1]) <= tolerance) count++
        }
        return count
    }

    /**
     * [start] refined on all of [matches] by Levenberg-Marquardt on a bounded loss, the arctangent of each distance's
     * square in [tolerance]s, which a part that does not fit cannot pull off the part that does (scipy's least_squares
     * with arctan loss). The numbers stay within LIMITS.
     */
    private fun bounded(old: Pinhole, new: Pinhole, matches: Matches, start: DoubleArray, tolerance: Double): DoubleArray {
        val n = matches.count
        val scale = doubleArrayOf(1.0, 1.0, 1.0, 0.05)
        fun residuals(x: DoubleArray): DoubleArray {
            val h = Homography.turned(old, new, x[0], x[1], x[2], exp(x[3]))
            val r = DoubleArray(2 * n)
            for (i in 0 until n) {
                val (ax, ay) = Homography.project(h, matches.new[2 * i], matches.new[2 * i + 1])
                r[i] = ax - matches.old[2 * i]
                r[n + i] = ay - matches.old[2 * i + 1]
            }
            return r
        }
        fun cost(r: DoubleArray) = r.sumOf { atan((it / tolerance).pow(2)) }
        fun within(x: DoubleArray) = DoubleArray(4) { x[it].coerceIn(LIMITS[it]) }
        fun turn(x: DoubleArray) = doubleArrayOf(x[0], x[1], x[2], exp(x[3]))
        var x = within(doubleArrayOf(start[0], start[1], start[2], ln(start[3])))
        var r = residuals(x)
        var c = cost(r)
        var damping = 1e-3
        repeat(100) {
            val jacobian = Array(4) { k ->
                val step = 1e-6 * scale[k]
                val up = residuals(x.copyOf().also { it[k] += step })
                val down = residuals(x.copyOf().also { it[k] -= step })
                DoubleArray(2 * n) { (up[it] - down[it]) / (2 * step) }
            }
            // Each distance weighted by the loss's slope there.
            val weights = DoubleArray(2 * n) { 1 / (1 + (r[it] / tolerance).pow(4)) }
            val normal = Array(4) { DoubleArray(4) }
            val gradient = DoubleArray(4)
            for (i in 0 until 2 * n) {
                for (p in 0 until 4) {
                    gradient[p] += jacobian[p][i] * weights[i] * r[i]
                    for (q in 0 until 4) normal[p][q] += jacobian[p][i] * weights[i] * jacobian[q][i]
                }
            }
            while (true) {
                if (damping > 1e8) return turn(x)
                val damped = Array(4) { p -> DoubleArray(4) { q -> normal[p][q] + if (p == q) damping * (normal[p][p] + 1e-12) else 0.0 } }
                val step = solve(damped, DoubleArray(4) { -gradient[it] }) ?: return turn(x)
                val trial = within(DoubleArray(4) { x[it] + step[it] })
                val tried = residuals(trial)
                val trialCost = cost(tried)
                if (trialCost < c) {
                    val moved = (0 until 4).maxOf { abs(trial[it] - x[it]) / scale[it] }
                    x = trial
                    r = tried
                    c = trialCost
                    damping /= 3
                    if (moved < 1e-9) return turn(x)
                    break
                }
                damping *= 3
            }
        }
        return turn(x)
    }

    /** x where [m] x = [b], by Gaussian elimination with partial pivoting; null when [m] is singular. */
    private fun solve(m: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val a = Array(n) { i -> DoubleArray(n + 1) { j -> if (j < n) m[i][j] else b[i] } }
        for (col in 0 until n) {
            val pivot = (col until n).maxBy { abs(a[it][col]) }
            if (abs(a[pivot][col]) < 1e-300) return null
            a[col] = a[pivot].also { a[pivot] = a[col] }
            for (row in col + 1 until n) {
                val f = a[row][col] / a[col][col]
                for (j in col..n) a[row][j] -= f * a[col][j]
            }
        }
        val x = DoubleArray(n)
        for (row in n - 1 downTo 0) {
            var s = a[row][n]
            for (j in row + 1 until n) s -= a[row][j] * x[j]
            x[row] = s / a[row][row]
        }
        return x
    }

    /** The unit ray of [camera] through match [i] of [points], its lens [zoom] times as long. */
    private fun ray(camera: Pinhole, points: DoubleArray, i: Int, zoom: Double): DoubleArray {
        val x = (points[2 * i] - camera.width / 2.0) / (camera.focal * zoom)
        val y = (points[2 * i + 1] - camera.height / 2.0) / (camera.focal * zoom)
        val length = sqrt(x * x + y * y + 1)
        return doubleArrayOf(x / length, y / length, 1 / length)
    }

    /** The orthonormal frame of rays [u] and [v], its columns [u], then across both, then across those two; null when
     * they are one ray. */
    private fun frame(u: DoubleArray, v: DoubleArray): DoubleArray? {
        val w = cross(u, v)
        val length = sqrt(dot(w, w))
        if (length < 1e-12) return null
        val across = DoubleArray(3) { w[it] / length }
        val third = cross(u, across)
        return doubleArrayOf(u[0], across[0], third[0], u[1], across[1], third[1], u[2], across[2], third[2])
    }

    private fun transposed(m: DoubleArray) = doubleArrayOf(m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8])

    private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    private fun cross(a: DoubleArray, b: DoubleArray) =
        doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

    private class Field(val re: FloatArray, val im: FloatArray)

    /** Edge directions, doubled so a light-to-dark edge counts as its reverse, weighted by strength against the
     * picture's typical edge. [picture] is one channel of floats. */
    private fun field(picture: Mat, blur: Double): Field {
        val smooth = Mat()
        val gx = Mat()
        val gy = Mat()
        try {
            Imgproc.GaussianBlur(picture, smooth, Size(0.0, 0.0), blur)
            Imgproc.Sobel(smooth, gx, CvType.CV_32F, 1, 0, 3)
            Imgproc.Sobel(smooth, gy, CvType.CV_32F, 0, 1, 3)
            val n = picture.rows() * picture.cols()
            val x = FloatArray(n).also { gx.get(0, 0, it) }
            val y = FloatArray(n).also { gy.get(0, 0, it) }
            var total = 0.0
            for (i in 0 until n) total += x[i] * x[i] + y[i] * y[i]
            val floor = (EPS * total / n + 1e-9).toFloat()
            val re = FloatArray(n)
            val im = FloatArray(n)
            for (i in 0 until n) {
                val a = x[i]
                val b = y[i]
                val w = 1f / (a * a + b * b + floor)
                re[i] = (a * a - b * b) * w
                im[i] = 2 * a * b * w
            }
            return Field(re, im)
        } finally {
            smooth.release()
            gx.release()
            gy.release()
        }
    }

    /** The FFT of [field], [width] x [height], times [valid] where given, padded with zeros to twice each side. */
    private fun spectrum(field: Field, valid: FloatArray?, width: Int, height: Int): Mat {
        val padded = FloatArray(4 * width * height * 2)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val v = valid?.get(i) ?: 1f
                val o = 2 * (y * 2 * width + x)
                padded[o] = field.re[i] * v
                padded[o + 1] = field.im[i] * v
            }
        }
        val input = Mat(2 * height, 2 * width, CvType.CV_32FC2)
        val out = Mat()
        try {
            input.put(0, 0, padded)
            Core.dft(input, out)
        } finally {
            input.release()
        }
        return out
    }

    /** The real part of the inverse FFT of [old] times [new]'s conjugate, [rows] x [cols]; releases [new]. */
    private fun correlate(old: Mat, new: Mat, rows: Int, cols: Int): FloatArray {
        val product = Mat()
        val back = Mat()
        try {
            Core.mulSpectrums(old, new, product, 0, true)
            Core.idft(product, back)
            val both = FloatArray(rows * cols * 2).also { back.get(0, 0, it) }
            return FloatArray(rows * cols) { both[2 * it] }
        } finally {
            new.release()
            product.release()
            back.release()
        }
    }

    /** Both photos small, gray and contrast-equalized: the old photo [side] pixels along its long side, the retake as
     * wide (at the old photo's scale as taken); the old photo's edge fields kept. */
    private class Work(old: Mat, new: Mat, side: Int) : AutoCloseable {
        private val width = (side.toDouble() * old.cols() / max(old.cols(), old.rows())).roundToInt()
        val oldScale = width.toDouble() / old.cols()
        val newScale = width.toDouble() / new.cols()
        val old: Mat = gray(old, width)
        val new: Mat = gray(new, width)
        private val ones: Mat = Mat.ones(this.new.size(), CvType.CV_32F)
        private val kernel: Mat = Mat.ones(9, 9, CvType.CV_8U)
        private val cells = this.old.rows() * this.old.cols()
        private val oldFields = SCORE_BLURS.map { field(this.old, it) }

        private fun toWork(h: DoubleArray): DoubleArray = with(Homography) { scaling(oldScale) * h * scaling(1 / newScale) }

        /** The retake drawn into the old photo's frame, and where it has pixels, a few pixels in from its edge. */
        fun warp(h: DoubleArray): kotlin.Pair<Mat, FloatArray> {
            val m = Mat(3, 3, CvType.CV_64F).apply { put(0, 0, *toWork(h)) }
            val warped = Mat()
            val valid = Mat()
            val eroded = Mat()
            try {
                Imgproc.warpPerspective(new, warped, m, old.size(), Imgproc.INTER_LINEAR)
                Imgproc.warpPerspective(ones, valid, m, old.size(), Imgproc.INTER_NEAREST)
                Imgproc.erode(valid, eroded, kernel)
                return warped to FloatArray(cells).also { eroded.get(0, 0, it) }
            } finally {
                m.release()
                valid.release()
                eroded.release()
            }
        }

        /** How well the retake drawn in by [h] runs with the old photo: the two edge fields' normalized correlation where
         * the retake has pixels, averaged over SCORE_BLURS. */
        fun score(h: DoubleArray): Double {
            val (warped, valid) = warp(h)
            try {
                var total = 0.0
                for ((k, blur) in SCORE_BLURS.withIndex()) {
                    val o = oldFields[k]
                    val f = field(warped, blur)
                    var dot = 0.0
                    var a = 0.0
                    var b = 0.0
                    for (i in 0 until cells) {
                        if (valid[i] == 0f) continue
                        dot += o.re[i] * f.re[i] + o.im[i] * f.im[i]
                        a += o.re[i] * o.re[i] + o.im[i] * o.im[i]
                        b += f.re[i] * f.re[i] + f.im[i] * f.im[i]
                    }
                    val energy = sqrt(a * b)
                    if (energy > 0) total += dot / energy
                }
                return total / SCORE_BLURS.size
            } finally {
                warped.release()
            }
        }

        /** ECC from [h] on the two pictures' edge strength, coarse to fine, all eight numbers free; null when it does
         * not converge. */
        fun bend(h: DoubleArray): DoubleArray? {
            val oldEdges = edges(old)
            val newEdges = edges(new)
            val a = Mat()
            val b = Mat()
            val everywhere = Mat()
            val start = Homography.normalized(Homography.inverse(toWork(h)))
            val warp = Mat(3, 3, CvType.CV_32F).apply { put(0, 0, FloatArray(9) { start[it].toFloat() }) }
            try {
                val criteria = TermCriteria(TermCriteria.EPS + TermCriteria.COUNT, 200, 1e-6)
                for (blur in ECC_BLURS) {
                    Imgproc.GaussianBlur(oldEdges, a, Size(0.0, 0.0), blur)
                    Imgproc.GaussianBlur(newEdges, b, Size(0.0, 0.0), blur)
                    try {
                        Video.findTransformECC(a, b, warp, Video.MOTION_HOMOGRAPHY, criteria, everywhere, 5)
                    } catch (e: CvException) {
                        return null
                    }
                }
                val found = FloatArray(9).also { warp.get(0, 0, it) }
                val back = Homography.inverse(DoubleArray(9) { found[it].toDouble() })
                return Homography.normalized(with(Homography) { scaling(1 / oldScale) * back * scaling(newScale) })
            } finally {
                listOf(oldEdges, newEdges, a, b, everywhere, warp).forEach(Mat::release)
            }
        }

        override fun close() {
            old.release()
            new.release()
            ones.release()
            kernel.release()
        }

        private companion object {
            /** Edge strength for ECC, log-compressed so strong and faint edges both count. */
            fun edges(picture: Mat): Mat {
                val smooth = Mat()
                val gx = Mat()
                val gy = Mat()
                val strength = Mat()
                try {
                    Imgproc.GaussianBlur(picture, smooth, Size(0.0, 0.0), EDGE_BLUR)
                    Imgproc.Sobel(smooth, gx, CvType.CV_32F, 1, 0)
                    Imgproc.Sobel(smooth, gy, CvType.CV_32F, 0, 1)
                    Core.magnitude(gx, gy, strength)
                    Core.add(strength, Scalar(1.0), strength)
                    Core.log(strength, strength)
                    return strength
                } finally {
                    smooth.release()
                    gx.release()
                    gy.release()
                }
            }

            /** [rgba] [width] pixels wide, gray, contrast-equalized, as floats. */
            fun gray(rgba: Mat, width: Int): Mat {
                val small = Mat()
                val gray = Mat()
                val out = Mat()
                try {
                    val height = max(1, (rgba.rows().toDouble() * width / rgba.cols()).roundToInt())
                    Imgproc.resize(rgba, small, Size(width.toDouble(), height.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                    Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGBA2GRAY)
                    Imgproc.createCLAHE(2.0, Size(8.0, 8.0)).apply(gray, gray)
                    gray.convertTo(out, CvType.CV_32F)
                    return out
                } finally {
                    small.release()
                    gray.release()
                }
            }
        }
    }
}
