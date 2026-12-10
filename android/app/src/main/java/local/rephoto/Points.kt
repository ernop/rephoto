package local.rephoto

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.serialization.Serializable

/** A point he compares at: its square's centre, in shares of the picture's width and height from the top left. */
@Serializable
data class ComparePoint(val x: Float, val y: Float)

/** A square of a picture, in its pixels. */
data class PixelSquare(val left: Int, val top: Int, val side: Int)

/** A square on the picture as the screen shows it, in the screen's pixels. */
data class ScreenSquare(val left: Float, val top: Float, val side: Float) {
    val right get() = left + side
    val bottom get() = top + side
    val centreX get() = left + side / 2
    val centreY get() = top + side / 2

    fun overlaps(other: ScreenSquare) = abs(left - other.left) < side && abs(top - other.top) < side
}

/**
 * Points: at each of three places where he wants a part of the scene, the view's square
 * there and the old photo's same square beside it, so each part is judged by itself, the two at full strength side by
 * side, without the old photo laid over the whole view. They start on what the eye can place and the years leave
 * alone, corners of buildings and such, apart; he drags either square of a point to move it.
 */
object Points {
    /** A square's side, of the picture's short side. On his pairs, squares of 10% to 25% were found again about as often. */
    const val SIDE = 0.15f

    const val COUNT = 3

    /** Squares tried for each point: the best, each a side clear of the others, before their uniqueness is weighed. */
    private const val CANDIDATES = 12

    /** The points start at least this many sides apart where the picture has three good squares so. */
    private const val APART = 2

    /** Pixels, at the picture's size, within which a square's own place does not count against its uniqueness. */
    private const val SLACK = 3

    private const val BINS = 12

    /** Where points go that the old photo gives no place for: a triangle across the picture. */
    private val EVEN = listOf(ComparePoint(0.25f, 0.35f), ComparePoint(0.75f, 0.35f), ComparePoint(0.5f, 0.7f))

    /** [COUNT] points, left to right, the first [found] picked of them from the picture, the rest placed evenly. */
    class Picked(val points: List<ComparePoint>, val found: Int)

    private class Candidate(val left: Int, val top: Int, val score: Double)

    /** A square's side in pixels, in a picture [width] x [height]. */
    fun side(width: Int, height: Int): Int = max(1, (SIDE * min(width, height)).roundToInt())

    /** [point]'s square in a picture [width] x [height], [side] pixels a side, kept inside it. */
    fun square(point: ComparePoint, width: Int, height: Int, side: Int = side(width, height)): PixelSquare = PixelSquare(
        (point.x * width - side / 2f).roundToInt().coerceIn(0, max(0, width - side)),
        (point.y * height - side / 2f).roundToInt().coerceIn(0, max(0, height - side)),
        side,
    )

    /** [point] moved, if need be, so its square lies inside a picture [width] x [height]. */
    fun inside(point: ComparePoint, width: Float, height: Float): ComparePoint {
        val half = SIDE * min(width, height) / 2
        return ComparePoint(point.x.coerceIn(half / width, 1 - half / width), point.y.coerceIn(half / height, 1 - half / height))
    }

    /** [point]'s square of the view on a picture [width] x [height] as the screen shows it, kept inside it. */
    fun onScreen(point: ComparePoint, width: Float, height: Float): ScreenSquare {
        val side = SIDE * min(width, height)
        return ScreenSquare(
            (point.x * width - side / 2).coerceIn(0f, max(0f, width - side)),
            (point.y * height - side / 2).coerceIn(0f, max(0f, height - side)),
            side,
        )
    }

    /**
     * Where each of [points]' squares of the old photo goes on a picture [width] x [height]: beside the
     * view's square at its point, [gap] from it, to the right, else the left, else below, else above; the first of
     * those inside the picture and clear of every point's square of the view and of the old photo's squares placed
     * before it, else the first inside the picture.
     */
    fun beside(points: List<ComparePoint>, width: Float, height: Float, gap: Float): List<ScreenSquare> {
        val views = points.map { onScreen(it, width, height) }
        val placed = ArrayList<ScreenSquare>(points.size)
        for (view in views) {
            val step = view.side + gap
            val tries = listOf(
                view.copy(left = view.left + step),
                view.copy(left = view.left - step),
                view.copy(top = view.top + step),
                view.copy(top = view.top - step),
            )
            val inside = tries.filter { it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height }
            placed += inside.firstOrNull { square -> views.none { it.overlaps(square) } && placed.none { it.overlaps(square) } }
                ?: inside.firstOrNull()
                ?: tries.first()
        }
        return placed
    }

    /**
     * Which point [x], [y] grabs on a picture [width] x [height]: the point whose square of the view, or of the old
     * photo beside it [gap] away, it touches or comes within [reach] of; the nearest centre where they overlap. Null
     * for none.
     */
    fun grab(points: List<ComparePoint>, x: Float, y: Float, width: Float, height: Float, reach: Float, gap: Float): Int? {
        val olds = beside(points, width, height, gap)
        return points.indices
            .flatMap { k -> listOf(k to onScreen(points[k], width, height), k to olds[k]) }
            .filter { (_, s) -> x >= s.left - reach && x <= s.right + reach && y >= s.top - reach && y <= s.bottom + reach }
            .minByOrNull { (_, s) -> hypot(s.centreX - x, s.centreY - y) }
            ?.first
    }

    /** "0.21,0.33 0.62,0.30 0.48,0.71", for the log. */
    fun describe(points: List<ComparePoint>): String = points.joinToString(" ") { String.format(Locale.US, "%.2f,%.2f", it.x, it.y) }

    /**
     * Picks [COUNT] points on [picture], the old photo at twice the live match's grid. Each square is scored by its
     * corners (the structure tensor's smaller eigenvalue: edges both ways, so the eye can place it), times how few
     * directions its edges run (buildings, poles and signs rather than leaves), times how unlike its surroundings it
     * is (not one window of many, nor a plain line, which matches all along itself). The three with the highest total
     * at least [APART] sides apart, else the three best. On his 54 pairs the squares so scored were found again in
     * the retake, searching a side either way, 44% of the time, random squares 31% and squares by corners alone 41%;
     * three apart, 41% (`experiments/rephoto-points/`).
     */
    fun pick(picture: Gray): Picked {
        val w = picture.width
        val h = picture.height
        val r = side(w, h)
        require(r >= 4 && r < min(w, h)) { "a $w x $h picture is too small to pick points on" }
        val blurred = blur(picture.pixels, w, h)
        val gx = FloatArray(w * h)
        val gy = FloatArray(w * h)
        sobel(blurred, w, h, gx, gy)

        val cols = w - r + 1
        val rows = h - r + 1
        val score = DoubleArray(cols * rows)
        val xx = integral(w, h) { gx[it] * gx[it] }
        val yy = integral(w, h) { gy[it] * gy[it] }
        val xy = integral(w, h) { gx[it] * gy[it] }
        val area = (r * r).toDouble()
        for (top in 0 until rows) {
            for (left in 0 until cols) {
                val a = box(xx, w, left, top, r) / area
                val b = box(yy, w, left, top, r) / area
                val c = box(xy, w, left, top, r) / area
                val root = sqrt((a - b) * (a - b) / 4 + c * c)
                score[top * cols + left] = sqrt(max((a + b) / 2 - root, 0.0))
            }
        }

        // How few directions the edges run: 1 minus the entropy of their directions, weighted by strength.
        val magnitude = FloatArray(w * h) { hypot(gx[it], gy[it]) }
        val bin = IntArray(w * h) {
            val a = atan2(gy[it], gx[it]).let { angle -> if (angle < 0) angle + PI.toFloat() else angle }
            min((a / PI * BINS).toInt(), BINS - 1)
        }
        val total = DoubleArray(cols * rows)
        val weighted = DoubleArray(cols * rows)
        for (k in 0 until BINS) {
            val sums = integral(w, h) { if (bin[it] == k) magnitude[it] else 0f }
            for (top in 0 until rows) {
                for (left in 0 until cols) {
                    val s = box(sums, w, left, top, r)
                    if (s > 0) {
                        total[top * cols + left] += s
                        weighted[top * cols + left] += s * ln(s)
                    }
                }
            }
        }
        for (i in score.indices) {
            val t = total[i]
            val structure = if (t > 0) 1 - (ln(t) - weighted[i] / t) / ln(BINS.toDouble()) else 0.0
            score[i] *= structure.coerceIn(0.0, 1.0)
        }

        // The best squares, each a side clear of the others.
        val candidates = ArrayList<Candidate>()
        while (candidates.size < CANDIDATES) {
            var best = -1
            for (i in score.indices) if (score[i] > 0 && (best < 0 || score[i] > score[best])) best = i
            if (best < 0) break
            val left = best % cols
            val top = best / cols
            candidates += Candidate(left, top, score[best])
            for (y in max(0, top - r)..min(rows - 1, top + r)) {
                for (x in max(0, left - r)..min(cols - 1, left + r)) score[y * cols + x] = 0.0
            }
        }

        val unique = Uniqueness(gx, gy, w, h, r)
        val scored = candidates.map { Candidate(it.left, it.top, it.score * unique.of(it.left, it.top)) }.filter { it.score > 0 }
        val chosen = best(scored, APART * r.toDouble()) ?: scored.sortedByDescending { it.score }.take(COUNT)
        val points = chosen.map { ComparePoint((it.left + r / 2f) / w, (it.top + r / 2f) / h) }.toMutableList()
        for (even in EVEN) {
            if (points.size == COUNT) break
            if (points.none { hypot((it.x - even.x) * w, (it.y - even.y) * h) < r }) points += even
        }
        for (even in EVEN) if (points.size < COUNT) points += even
        return Picked(points.sortedBy { it.x }, chosen.size)
    }

    /** The [COUNT] candidates with the highest total whose centres all stand [apart] pixels apart; null if none. */
    private fun best(candidates: List<Candidate>, apart: Double): List<Candidate>? {
        var best: List<Candidate>? = null
        var bestTotal = 0.0
        for (i in candidates.indices) {
            for (j in i + 1 until candidates.size) {
                if (distance(candidates[i], candidates[j]) < apart) continue
                for (k in j + 1 until candidates.size) {
                    if (distance(candidates[i], candidates[k]) < apart || distance(candidates[j], candidates[k]) < apart) continue
                    val total = candidates[i].score + candidates[j].score + candidates[k].score
                    if (best == null || total > bestTotal) {
                        best = listOf(candidates[i], candidates[j], candidates[k])
                        bestTotal = total
                    }
                }
            }
        }
        return best
    }

    private fun distance(a: Candidate, b: Candidate) = hypot((a.left - b.left).toDouble(), (a.top - b.top).toDouble())

    /**
     * 1 minus a square's best correlation with the picture around it, shifted more than [SLACK] pixels and up to a
     * side: the edge directions doubled, as the live match takes them, so it is the same whichever side is brighter.
     */
    private class Uniqueness(gx: FloatArray, gy: FloatArray, private val w: Int, private val h: Int, private val r: Int) {
        private val re = FloatArray(w * h)
        private val im = FloatArray(w * h)
        private val power: DoubleArray

        init {
            var sum = 0.0
            for (i in gx.indices) sum += gx[i] * gx[i] + gy[i] * gy[i]
            val eps = (0.25 * sum / gx.size).toFloat() + 1e-9f
            for (i in gx.indices) {
                val a = gx[i]
                val b = gy[i]
                val m = a * a + b * b + eps
                re[i] = (a * a - b * b) / m
                im[i] = 2 * a * b / m
            }
            power = integral(w, h) { re[it] * re[it] + im[it] * im[it] }
        }

        fun of(left: Int, top: Int): Double {
            val own = box(power, w, left, top, r)
            var best = 0.0
            for (dy in -r..r) {
                val y0 = top + dy
                if (y0 < 0 || y0 > h - r) continue
                for (dx in -r..r) {
                    val x0 = left + dx
                    if (x0 < 0 || x0 > w - r || (abs(dx) <= SLACK && abs(dy) <= SLACK)) continue
                    var dot = 0.0
                    for (y in 0 until r) {
                        var a = (top + y) * w + left
                        var b = (y0 + y) * w + x0
                        var row = 0f
                        for (x in 0 until r) {
                            row += re[a] * re[b] + im[a] * im[b]
                            a++
                            b++
                        }
                        dot += row
                    }
                    val value = dot / sqrt(max(box(power, w, x0, y0, r), 1e-9) * (own + 1e-9))
                    if (value > best) best = value
                }
            }
            return 1 - best
        }
    }

    /** A Gaussian of one pixel, seven taps, summing to 1. */
    private val KERNEL = FloatArray(7) { exp(-((it - 3) * (it - 3)) / 2.0).toFloat() }.also { k ->
        val sum = k.sum()
        for (i in k.indices) k[i] /= sum
    }

    /** A Gaussian blur of one pixel into [out], the picture's edge repeated beyond it; [across] holds the first pass. */
    internal fun blur(src: FloatArray, w: Int, h: Int, across: FloatArray = FloatArray(w * h), out: FloatArray = FloatArray(w * h)): FloatArray {
        val kernel = KERNEL
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0f
                for (k in -3..3) s += kernel[k + 3] * src[y * w + (x + k).coerceIn(0, w - 1)]
                across[y * w + x] = s
            }
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0f
                for (k in -3..3) s += kernel[k + 3] * across[(y + k).coerceIn(0, h - 1) * w + x]
                out[y * w + x] = s
            }
        }
        return out
    }

    /** Sobel's gradients over 8: brightness steps a pixel, the picture's edge repeated beyond it. */
    internal fun sobel(p: FloatArray, w: Int, h: Int, gx: FloatArray, gy: FloatArray) {
        for (y in 0 until h) {
            val up = max(0, y - 1) * w
            val row = y * w
            val down = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                val l = max(0, x - 1)
                val r = min(w - 1, x + 1)
                gx[row + x] = ((p[up + r] + 2 * p[row + r] + p[down + r]) - (p[up + l] + 2 * p[row + l] + p[down + l])) / 8
                gy[row + x] = ((p[down + l] + 2 * p[down + x] + p[down + r]) - (p[up + l] + 2 * p[up + x] + p[up + r])) / 8
            }
        }
    }

    /** The summed-area table of [value] over a [w] x [h] picture, (w + 1) x (h + 1). */
    private inline fun integral(w: Int, h: Int, value: (Int) -> Float): DoubleArray {
        val table = DoubleArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0.0
            for (x in 0 until w) {
                row += value(y * w + x)
                table[(y + 1) * (w + 1) + x + 1] = table[y * (w + 1) + x + 1] + row
            }
        }
        return table
    }

    /** The sum over the [side] x [side] square at [left], [top], from a summed-area table of a picture [w] wide. */
    private fun box(table: DoubleArray, w: Int, left: Int, top: Int, side: Int): Double {
        val stride = w + 1
        val a = top * stride + left
        val b = (top + side) * stride + left
        return table[b + side] - table[b] - table[a + side] + table[a]
    }
}
