package local.rephoto

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.pow

/**
 * Per-photo distance grids precomputed offline (depth.bin):
 * for each pixel of the live match's grid, [width] x [height] row by row, metres along the camera's axis, NaN where it
 * says none; and [fov], the horizontal field of view across the photo they assume, degrees.
 */
class Depth(val width: Int, val height: Int, val fov: Double, val metres: FloatArray) {
    init {
        require(metres.size == width * height) { "$width x $height needs ${width * height} distances, not ${metres.size}" }
    }

    /** On a grid of [w] x [h], each pixel the distance at the nearest of these to its centre. */
    fun onGrid(w: Int, h: Int): Depth {
        if (w == width && h == height) return this
        val out = FloatArray(w * h) { i ->
            val x = ((i % w + 0.5) * width / w).toInt().coerceAtMost(width - 1)
            val y = ((i / w + 0.5) * height / h).toInt().coerceAtMost(height - 1)
            metres[y * width + x]
        }
        return Depth(w, h, fov, out)
    }

    companion object {
        /** The file's first bytes, then the number of entries (4 bytes, little-endian). */
        val MAGIC = "RPDEPTH1".toByteArray()

        /** An entry's head: the photo's SHA-256 (32 bytes), the grid's width and height (2 bytes each), the field of
         * view (a 4-byte float). Then 2 bytes a distance. */
        private const val HEAD = 40

        /** The distances of the photo [sha256] in [file], the push's depth.bin; null if it has none. */
        fun find(file: FileChannel, sha256: String): Depth? {
            val wanted = hex(sha256)
            val start = ByteBuffer.allocate(MAGIC.size + 4).order(ByteOrder.LITTLE_ENDIAN)
            readFully(file, start, 0)
            require(MAGIC.indices.all { start.get(it) == MAGIC[it] }) { "not a file of distances" }
            val count = start.getInt(MAGIC.size)
            var at = (MAGIC.size + 4).toLong()
            val head = ByteBuffer.allocate(HEAD).order(ByteOrder.LITTLE_ENDIAN)
            repeat(count) {
                head.clear()
                readFully(file, head, at)
                val width = head.getShort(32).toInt() and 0xFFFF
                val height = head.getShort(34).toInt() and 0xFFFF
                val size = 2L * width * height
                if ((0 until 32).all { head.get(it) == wanted[it] }) {
                    val body = ByteBuffer.allocate(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                    readFully(file, body, at + HEAD)
                    val metres = FloatArray(width * height) { half(body.getShort(2 * it).toInt() and 0xFFFF) }
                    return Depth(width, height, head.getFloat(36).toDouble(), metres)
                }
                at += HEAD + size
            }
            return null
        }

        private fun readFully(file: FileChannel, buffer: ByteBuffer, at: Long) {
            var position = at
            while (buffer.hasRemaining()) {
                val read = file.read(buffer, position)
                if (read < 0) throw EOFException("the file of distances ends early")
                position += read
            }
        }

        private fun hex(sha256: String): ByteArray {
            require(sha256.length == 64) { "not a SHA-256: $sha256" }
            return ByteArray(32) { sha256.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        }

        /** A 2-byte float's value. */
        internal fun half(bits: Int): Float {
            val sign = if (bits and 0x8000 != 0) -1f else 1f
            val exponent = bits shr 10 and 0x1F
            val fraction = bits and 0x3FF
            return when (exponent) {
                0 -> sign * fraction * 2f.pow(-24)
                0x1F -> if (fraction == 0) sign * Float.POSITIVE_INFINITY else Float.NaN
                else -> sign * (1 + fraction / 1024f) * 2f.pow(exponent - 15)
            }
        }
    }
}
