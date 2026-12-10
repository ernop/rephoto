package local.rephoto

import android.graphics.Bitmap
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * The camera's Edges: where a picture's brightness changes sharply (Canny, its thresholds from the picture's median
 * brightness, so dark and bright scenes both give lines). The old photo and the view are read at one size, [SIDE]
 * pixels along the long side, so they show the same detail and fall on the same pixels where the views line up; the
 * lines are found at [width] x [height], the picture's size on the screen, so they are a screen pixel wide
 *. They come as a mask (ALPHA_8), tinted where drawn. Each thread needs its own: it keeps its working
 * memory.
 */
class Edges(val width: Int, val height: Int) {
    init {
        check(ready) { "OpenCV did not load" }
    }

    /** The size pictures are read at: the lines' shape, [SIDE] pixels along the long side. */
    val detail: kotlin.Pair<Int, Int> = size(width, height)

    private val gray = Mat(detail.second, detail.first, CvType.CV_8UC1)
    private val stretched = Mat()
    private val lines = Mat()
    private val bytes = ByteArray(detail.first * detail.second)
    private val mask = ByteArray(width * height)

    /** [picture], at [detail], as lines drawn into [into], an ALPHA_8 bitmap of [width] x [height]. */
    fun draw(picture: Gray, into: Bitmap) {
        require(picture.width == detail.first && picture.height == detail.second) {
            "Edges read at ${detail.first}x${detail.second}, not ${picture.width}x${picture.height}"
        }
        require(into.width == width && into.height == height && into.config == Bitmap.Config.ALPHA_8) {
            "Edges into a ${into.config} ${into.width}x${into.height}, not an ALPHA_8 $width x $height"
        }
        val pixels = picture.pixels
        for (i in bytes.indices) bytes[i] = pixels[i].roundToInt().coerceIn(0, 255).toByte()
        gray.put(0, 0, bytes)
        Imgproc.GaussianBlur(gray, gray, Size(3.0, 3.0), 0.0)
        val median = median()
        Imgproc.resize(gray, stretched, Size(width.toDouble(), height.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        // Stretched, an edge's change in brightness spreads over more pixels, so the thresholds shrink with it.
        val stretch = width.toDouble() / detail.first
        Imgproc.Canny(stretched, lines, max(20.0, 0.66 * median) / stretch, max(40.0, 1.33 * median) / stretch)
        lines.get(0, 0, mask)
        val row = into.rowBytes
        if (row == width) {
            into.copyPixelsFromBuffer(ByteBuffer.wrap(mask))
        } else {
            val padded = ByteArray(row * height)
            for (y in 0 until height) System.arraycopy(mask, y * width, padded, y * row, width)
            into.copyPixelsFromBuffer(ByteBuffer.wrap(padded))
        }
    }

    private fun median(): Double {
        gray.get(0, 0, bytes)
        val histogram = IntArray(256)
        for (b in bytes) histogram[b.toInt() and 0xFF]++
        var seen = 0
        for (level in 0 until 256) {
            seen += histogram[level]
            if (seen * 2 >= bytes.size) return level.toDouble()
        }
        return 128.0
    }

    companion object {
        const val SIDE = 640

        private val ready by lazy { OpenCVLoader.initLocal() }

        /** The size pictures are read at for lines at [width] x [height]: that shape, [SIDE] pixels along the long side. */
        fun size(width: Int, height: Int): kotlin.Pair<Int, Int> =
            if (width >= height) SIDE to max(1, (SIDE.toDouble() * height / width).roundToInt())
            else max(1, (SIDE.toDouble() * width / height).roundToInt()) to SIDE

        /** [picture]'s edges as lines at [width] x [height], an ALPHA_8 mask. */
        fun of(picture: Bitmap, width: Int, height: Int): Bitmap {
            val argb = IntArray(picture.width * picture.height)
            picture.getPixels(argb, 0, picture.width, 0, 0, picture.width, picture.height)
            val edges = Edges(width, height)
            val (readWidth, readHeight) = edges.detail
            val out = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
            edges.draw(Gray.ofArgb(argb, picture.width, picture.height, readWidth, readHeight), out)
            return out
        }
    }
}
