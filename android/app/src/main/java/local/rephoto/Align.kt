package local.rephoto

import android.graphics.Bitmap
import android.os.SystemClock
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgproc.Imgproc

/**
 * Lines a retake up with its old photo, for flipping between them: the retake as its camera would have seen the old
 * photo's view from where it stood, turned, tilted, rolled and zoomed, or bent from there to line up one flat surface
 *, drawn into the old photo's frame. No lens correction: the retake comes from the phone that
 * took the old photo, through the same lens, and the search for one bent retakes wrong.
 * Points in common, for the verdict, are the SIFT matches that pass the ratio test and are mutual, and that the
 * homography MAGSAC fits explains.
 */
object Align {
    private const val MATCH_SIDE = 1600
    private const val OUT_SIDE = 2400
    private const val FEATURES = 4000
    // The turn's search also starts from SIFT's matches via matched_turns():
    // both photos MATCHED_SIDE pixels along their long sides, up to MATCHED_FEATURES points each.
    private const val MATCHED_SIDE = 2400
    private const val MATCHED_FEATURES = 12000
    private const val RATIO = 0.75
    private const val THRESHOLD_PX = 3.0
    private const val MIN_MATCHES = 12

    // "Good", until field tests say otherwise: enough matches explained, and most of the old frame covered.
    private const val GOOD_INLIERS = 40
    private const val GOOD_SHARE = 0.15
    private const val GOOD_COVERAGE = 0.6

    /** The rule an alignment was made by: 1, the turn of the camera; 2, its search started also from the
     * turns SIFT's matches agree with. A retake aligned by an earlier one is aligned again when its pair
     * is opened. */
    const val VERSION = 2

    const val NOT_DOWNLOADED = "The old photo is not downloaded yet"
    const val NOTHING = "Nothing lined it up better than as taken"

    private val ready by lazy { OpenCVLoader.initLocal() }

    /**
     * [oldSize] is the old photo's upright size and [oldFov] its angle across, degrees; [focal35] is the retake's 35 mm
     * equivalent focal length from its EXIF; null where unknown. [shot] decodes the retake, its long side at most the
     * given pixels.
     */
    suspend fun run(
        oldFile: File, oldSize: kotlin.Pair<Int, Int>, oldFov: Double?, focal35: Int?, shot: (Int) -> Bitmap, out: File,
    ): Alignment = coroutineScope {
        check(ready) { "OpenCV did not load" }
        if (!oldFile.isFile) {
            return@coroutineScope Alignment(0, 0, 0.0, 0.0, good = false, problem = NOT_DOWNLOADED, version = VERSION)
        }
        val oldSmall = argb(Images.decode(oldFile, MATCH_SIDE))
        val newSmall = argb(shot(MATCH_SIDE))
        // Before the points in common start, so the two SIFTs' scale pyramids, near a gigabyte at this size, are not
        // held at once.
        val started = SystemClock.elapsedRealtime()
        val matched = runCatching { turnMatches(oldFile, shot, oldSmall, newSmall) }
            .onSuccess { Journal.i("reshape: ${it.count} SIFT matches for the turn's starts in ${SystemClock.elapsedRealtime() - started} ms") }
            .onFailure { Journal.w("reshape: no SIFT matches for the turn's starts, so from the edges alone", it) }
            .getOrNull()
        val points = async { pointsInCommon(oldSmall, newSmall) }
        val newFov = focal35?.takeIf { it > 0 }?.let { Sight.angleAcross(it.toDouble(), newSmall.width.toDouble() / newSmall.height) }
        val oldRgba = rgba(oldSmall)
        val newRgba = rgba(newSmall)
        val found = try {
            Turn.find(oldRgba, newRgba, oldFov, newFov, matched)
        } finally {
            oldRgba.release()
            newRgba.release()
        }
        val (matches, inliers) = points.await()
        if (!found.linesUp) {
            out.delete()
            return@coroutineScope Alignment(matches, inliers, 0.0, 0.0, good = false, problem = NOTHING, version = VERSION)
        }
        val good = inliers >= GOOD_INLIERS && inliers >= GOOD_SHARE * matches && found.coverage >= GOOD_COVERAGE
        warp(found.homography, oldSmall, oldSize, newSmall.width, shot, out)
        val turned = !found.bent
        Alignment(
            matches, inliers, found.coverage, 0.0, good, version = VERSION, method = found.method,
            turn = found.turn.takeIf { turned }, tilt = found.tilt.takeIf { turned },
            roll = found.roll.takeIf { turned }, scale = found.scale.takeIf { turned },
        )
    }

    private class Matched(val old: MatOfPoint2f, val new: MatOfPoint2f, val count: Int)

    private fun argb(bitmap: Bitmap): Bitmap =
        if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false)

    private fun rgba(bitmap: Bitmap): Mat = Mat().also { Utils.bitmapToMat(bitmap, it) }

    /** [bitmap] gray, [longSide] pixels along its long side where given. */
    private fun gray(bitmap: Bitmap, longSide: Int? = null): Mat {
        val rgba = rgba(bitmap)
        val gray = Mat()
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        rgba.release()
        val scale = longSide?.let { it.toDouble() / max(gray.cols(), gray.rows()) } ?: 1.0
        if (scale != 1.0) {
            val size = Size((gray.cols() * scale).roundToInt().toDouble(), (gray.rows() * scale).roundToInt().toDouble())
            Imgproc.resize(gray, gray, size, 0.0, 0.0, Imgproc.INTER_AREA)
        }
        // Even contrast, so a dull day matches a bright one.
        Imgproc.createCLAHE(2.0, Size(8.0, 8.0)).apply(gray, gray)
        return gray
    }

    /** The mutual matches that pass the ratio test, and how many of them the homography MAGSAC fits explains. */
    private fun pointsInCommon(oldSmall: Bitmap, newSmall: Bitmap): kotlin.Pair<Int, Int> {
        val oldGray = gray(oldSmall)
        val newGray = gray(newSmall)
        val matched = try { match(oldGray, newGray) } finally {
            oldGray.release()
            newGray.release()
        }
        if (matched.count < MIN_MATCHES) return matched.count to 0
        val mask = Mat()
        val homography = Calib3d.findHomography(matched.new, matched.old, Calib3d.USAC_MAGSAC, THRESHOLD_PX, mask, 10_000, 0.999)
        val inliers = if (homography.empty()) 0 else Core.countNonZero(mask)
        listOf(mask, homography, matched.old, matched.new).forEach(Mat::release)
        return matched.count to inliers
    }

    /** SIFT's matches for [Turn]'s starts, in the pixels of [oldSmall] and [newSmall]. */
    private fun turnMatches(oldFile: File, shot: (Int) -> Bitmap, oldSmall: Bitmap, newSmall: Bitmap): Matches {
        fun grayed(decoded: Bitmap): Mat {
            val bitmap = argb(decoded)
            return try { gray(bitmap, MATCHED_SIDE) } finally {
                bitmap.recycle()
                decoded.recycle()
            }
        }
        val oldGray = grayed(Images.decode(oldFile, MATCHED_SIDE))
        val newGray = grayed(shot(MATCHED_SIDE))
        val oldScale = oldSmall.width.toDouble() / oldGray.cols()
        val newScale = newSmall.width.toDouble() / newGray.cols()
        val matched = try { match(oldGray, newGray, MATCHED_FEATURES) } finally {
            oldGray.release()
            newGray.release()
        }
        val old = matched.old.toArray()
        val new = matched.new.toArray()
        matched.old.release()
        matched.new.release()
        // Pixel middle to pixel middle.
        fun pixels(points: Array<Point>, scale: Double) =
            DoubleArray(2 * points.size) { (points[it / 2].let { p -> if (it % 2 == 0) p.x else p.y } + 0.5) * scale - 0.5 }
        return Matches(pixels(old, oldScale), pixels(new, newScale))
    }

    private fun match(oldGray: Mat, newGray: Mat, features: Int = FEATURES): Matched {
        val sift = SIFT.create(features)
        val oldKeys = MatOfKeyPoint()
        val oldDescriptors = Mat()
        sift.detectAndCompute(oldGray, Mat(), oldKeys, oldDescriptors)
        val newKeys = MatOfKeyPoint()
        val newDescriptors = Mat()
        sift.detectAndCompute(newGray, Mat(), newKeys, newDescriptors)
        if (oldDescriptors.rows() < 2 || newDescriptors.rows() < 2) return Matched(MatOfPoint2f(), MatOfPoint2f(), 0)
        val matcher = BFMatcher.create(Core.NORM_L2, false)
        val pairs = ArrayList<MatOfDMatch>()
        matcher.knnMatch(newDescriptors, oldDescriptors, pairs, 2)
        // A match counts only if each point is the other's nearest: one way, many new points can claim one old
        // point, and a homography through a few points held many times is degenerate.
        val back = MatOfDMatch()
        matcher.match(oldDescriptors, newDescriptors, back)
        val nearestNew = IntArray(oldDescriptors.rows()) { -1 }
        for (m in back.toArray()) nearestNew[m.queryIdx] = m.trainIdx
        val oldPoints = oldKeys.toArray()
        val newPoints = newKeys.toArray()
        val old = ArrayList<Point>()
        val new = ArrayList<Point>()
        for (pair in pairs) {
            val two = pair.toArray()
            if (two.size == 2 && two[0].distance < RATIO * two[1].distance && nearestNew[two[0].trainIdx] == two[0].queryIdx) {
                new += newPoints[two[0].queryIdx].pt
                old += oldPoints[two[0].trainIdx].pt
            }
        }
        return Matched(MatOfPoint2f(*old.toTypedArray()), MatOfPoint2f(*new.toTypedArray()), old.size)
    }

    /** Draws the retake into the old photo's frame by [homography], from [oldSmall]'s pixels to the retake's as
     * decoded [newSmallWidth] wide, at the old photo's size up to [OUT_SIDE] pixels. */
    private fun warp(
        homography: DoubleArray, oldSmall: Bitmap, oldSize: kotlin.Pair<Int, Int>, newSmallWidth: Int, shot: (Int) -> Bitmap, out: File,
    ) {
        val scale = min(1.0, OUT_SIDE.toDouble() / max(oldSize.first, oldSize.second))
        val width = max(oldSmall.width, (oldSize.first * scale).roundToInt())
        val height = (width.toDouble() * oldSmall.height / oldSmall.width).roundToInt()
        val toSmall = oldSmall.width.toDouble() / width
        val newBig = argb(shot(OUT_SIDE))
        val toBig = newBig.width.toDouble() / newSmallWidth
        val g = Homography.inverse(homography)
        val mapX = FloatArray(width * height)
        val mapY = FloatArray(width * height)
        var i = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val (u, v) = Homography.project(g, x * toSmall, y * toSmall)
                mapX[i] = (u * toBig).toFloat()
                mapY[i] = (v * toBig).toFloat()
                i++
            }
        }
        val source = Mat()
        Utils.bitmapToMat(newBig, source)
        val xs = Mat(height, width, CvType.CV_32FC1).apply { put(0, 0, mapX) }
        val ys = Mat(height, width, CvType.CV_32FC1).apply { put(0, 0, mapY) }
        val aligned = Mat()
        Imgproc.remap(source, aligned, xs, ys, Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0, 0.0, 0.0, 255.0))
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(aligned, bitmap)
        Images.saveJpeg(bitmap, out, 92)
        listOf(source, xs, ys, aligned).forEach(Mat::release)
        bitmap.recycle()
    }
}
