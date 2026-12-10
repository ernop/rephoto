package local.rephoto

import java.util.Random
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PointsTest {
    private val w = 320
    private val h = 240

    private class Area(val name: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

    // Three buildings, each its own shape, standing on the line where the sky meets the ground.
    private val buildings = listOf(Area("block", 20, 40, 105, 120), Area("tower", 140, 25, 175, 120), Area("hall", 225, 35, 300, 120))

    /**
     * A made-up scene at twice the live match's grid: the three buildings, leaves (small disks of every shade) low on
     * the left, and a fence of one post again and again low on the right.
     */
    private fun scene(): Gray {
        val p = FloatArray(w * h) { if (it / w < 120) 170f else 110f }
        fun rect(left: Int, top: Int, right: Int, bottom: Int, shade: Float) {
            for (y in top until bottom) for (x in left until right) p[y * w + x] = shade
        }
        rect(20, 40, 70, 120, 60f)
        rect(70, 80, 105, 120, 90f)
        rect(35, 95, 50, 120, 230f)
        rect(140, 25, 175, 120, 230f)
        rect(150, 45, 163, 62, 40f)
        rect(225, 55, 300, 120, 30f)
        rect(250, 35, 285, 55, 30f)
        rect(232, 70, 246, 86, 200f)
        val random = Random(5)
        repeat(500) {
            val cx = 10 + random.nextDouble() * 110
            val cy = 140 + random.nextDouble() * 95
            val radius = 2 + random.nextDouble() * 3
            val shade = random.nextFloat() * 255
            for (y in max(0, (cy - radius).toInt()) until min(h, (cy + radius + 1).toInt())) {
                for (x in max(0, (cx - radius).toInt()) until min(w, (cx + radius + 1).toInt())) {
                    if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= radius * radius) p[y * w + x] = shade
                }
            }
        }
        for (k in 0 until 8) {
            val x = 190 + 15 * k
            rect(x, 160, x + 6, 230, 30f)
            rect(x - 2, 156, x + 8, 160, 30f)
        }
        return Gray(w, h, p)
    }

    @Test
    fun pointsStartOnTheBuildingsNotTheLeavesTheLineOrTheFence() {
        val picked = Points.pick(scene())
        assertEquals(3, picked.found)
        assertEquals(3, picked.points.size)
        val r = Points.side(w, h)
        val on = picked.points.map { point ->
            val x = point.x * w
            val y = point.y * h
            buildings.firstOrNull { x >= it.left - r / 2 && x <= it.right + r / 2 && y >= it.top - r / 2 && y <= it.bottom + r / 2 }?.name
        }
        assertEquals("one point on each building: $on at ${Points.describe(picked.points)}", buildings.map { it.name }, on)
        // Left to right, at least two sides apart.
        assertEquals(picked.points.sortedBy { it.x }, picked.points)
        for (a in picked.points) for (b in picked.points) {
            if (a !== b) assertTrue(hypot((a.x - b.x) * w, (a.y - b.y) * h) >= 2 * r)
        }
    }

    @Test
    fun aPlainPictureGetsThreePointsPlacedEvenly() {
        val picked = Points.pick(Gray(w, h, FloatArray(w * h) { 128f }))
        assertEquals(0, picked.found)
        assertEquals(listOf(ComparePoint(0.25f, 0.35f), ComparePoint(0.5f, 0.7f), ComparePoint(0.75f, 0.35f)), picked.points)
    }

    @Test
    fun aSquareStaysInsideThePicture() {
        assertEquals(PixelSquare(142, 102, 36), Points.square(ComparePoint(0.5f, 0.5f), w, h))
        assertEquals(PixelSquare(0, 204, 36), Points.square(ComparePoint(0f, 1f), w, h))
        assertEquals(PixelSquare(284, 0, 36), Points.square(ComparePoint(0.99f, 0.01f), w, h))
        val moved = Points.inside(ComparePoint(-0.2f, 1.3f), 400f, 300f)
        assertEquals(22.5f / 400, moved.x, 1e-6f)
        assertEquals(1 - 22.5f / 300, moved.y, 1e-6f)
        assertEquals(ComparePoint(0.5f, 0.5f), Points.inside(ComparePoint(0.5f, 0.5f), 400f, 300f))
    }

    // Squares 45 px a side on a 400 x 300 picture, the old photo's 6 px from the view's.
    private val gap = 6f

    @Test
    fun theOldPhotosSquareGoesRightOfTheViewsElseLeft() {
        val olds = Points.beside(listOf(ComparePoint(0.2f, 0.5f), ComparePoint(0.95f, 0.2f)), 400f, 300f, gap)
        // Right of the view's square at 57.5, 127.5.
        assertEquals(ScreenSquare(108.5f, 127.5f, 45f), olds[0])
        // The view's square kept inside at 355, so no room on the right.
        assertEquals(ScreenSquare(304f, 37.5f, 45f), olds[1])
    }

    @Test
    fun theOldPhotosSquareKeepsClearOfTheOtherPoints() {
        // Three in a row, a square and a gap apart: the middle one has the others' squares on both sides, so goes below.
        val points = listOf(ComparePoint(149f / 400, 0.5f), ComparePoint(0.5f, 0.5f), ComparePoint(251f / 400, 0.5f))
        val olds = Points.beside(points, 400f, 300f, gap)
        assertEquals(ScreenSquare(75.5f, 127.5f, 45f), olds[0])
        assertEquals(ScreenSquare(177.5f, 178.5f, 45f), olds[1])
        assertEquals(ScreenSquare(279.5f, 127.5f, 45f), olds[2])
        // Clear of every view's square and of each other.
        val views = points.map { Points.onScreen(it, 400f, 300f) }
        for (old in olds) {
            assertTrue(views.none { it.overlaps(old) })
            assertEquals(1, olds.count { it.overlaps(old) })
        }
    }

    @Test
    fun theOldPhotosSquareIsAlwaysInsideThePicture() {
        for (width in listOf(400f, 300f)) {
            val height = 700f - width
            for (i in 0..20) for (j in 0..20) {
                val point = Points.inside(ComparePoint(i / 20f, j / 20f), width, height)
                val old = Points.beside(listOf(point), width, height, gap).single()
                assertTrue("$point on $width x $height: $old", old.left >= 0 && old.top >= 0 && old.right <= width && old.bottom <= height)
                assertFalse(Points.onScreen(point, width, height).overlaps(old))
            }
        }
    }

    @Test
    fun aTouchOnEitherSquareOrJustBesideGrabsThePoint() {
        // Reaching 10 px beyond: the view's square of the first point spans 57.5 to 102.5, the old photo's 108.5 to 153.5.
        val points = listOf(ComparePoint(0.2f, 0.5f), ComparePoint(0.7f, 0.5f))
        assertEquals(0, Points.grab(points, 80f, 150f, 400f, 300f, 10f, gap))
        assertEquals(0, Points.grab(points, 130f, 150f, 400f, 300f, 10f, gap))
        assertEquals(0, Points.grab(points, 57.5f - 9f, 150f, 400f, 300f, 10f, gap))
        assertEquals(0, Points.grab(points, 153.5f + 9f, 150f, 400f, 300f, 10f, gap))
        assertNull(Points.grab(points, 57.5f - 11f, 150f, 400f, 300f, 10f, gap))
        assertNull(Points.grab(points, 153.5f + 11f, 150f, 400f, 300f, 10f, gap))
        assertNull(Points.grab(points, 130f, 127.5f - 11f, 400f, 300f, 10f, gap))
        assertEquals(1, Points.grab(points, 280f, 150f, 400f, 300f, 10f, gap))
        assertEquals(1, Points.grab(points, 330f, 150f, 400f, 300f, 10f, gap))
    }

    @Test
    fun whereSquaresOverlapTheNearerCentreGrabs() {
        val points = listOf(ComparePoint(0.5f, 0.5f), ComparePoint(0.56f, 0.5f))
        assertEquals(0, Points.grab(points, 205f, 150f, 400f, 300f, 10f, gap))
        assertEquals(1, Points.grab(points, 220f, 150f, 400f, 300f, 10f, gap))
    }

}
