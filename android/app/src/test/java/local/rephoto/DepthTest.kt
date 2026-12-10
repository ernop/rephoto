package local.rephoto

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthTest {
    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    /** A binary depth.bin payload with [entries]. */
    private fun file(vararg entries: String): File {
        val count = entries.size
        val file = File.createTempFile("depth", ".bin")
        file.deleteOnExit()
        file.writeBytes(Depth.MAGIC + byteArrayOf(count.toByte(), 0, 0, 0) + entries.fold(ByteArray(0)) { all, e -> all + bytes(e) })
        return file
    }

    private fun find(file: File, sha: String) = RandomAccessFile(file, "r").use { Depth.find(it.channel, sha) }

    /** Reference entry for SHA-256 ab...ab, 3 x 2, 61.5 degrees: 1, 2.5, none; 0.5, 10, 65504. */
    private val written = "ab".repeat(32) + "0300020000007642003c0041007e00380049ff7b"

    @Test
    fun `reads depth bin records cleanly`() {
        val other = "cd".repeat(32) + "01000100" + "0000b442" + "0044"
        val file = file(other, written)
        val depth = find(file, "ab".repeat(32))!!
        assertEquals(3, depth.width)
        assertEquals(2, depth.height)
        assertEquals(61.5, depth.fov, 1e-9)
        assertArrayEquals(floatArrayOf(1f, 2.5f, Float.NaN, 0.5f, 10f, 65504f), depth.metres, 0f)
        assertEquals(4f, find(file, "cd".repeat(32))!!.metres[0])
        assertNull(find(file, "ef".repeat(32)))
    }

    @Test
    fun `two-byte floats`() {
        assertEquals(1f, Depth.half(0x3C00))
        assertEquals(-2f, Depth.half(0xC000))
        assertEquals(0.333251953125f, Depth.half(0x3555))
        assertEquals(5.9604645e-8f, Depth.half(0x0001))
        assertEquals(Float.POSITIVE_INFINITY, Depth.half(0x7C00))
        assertTrue(Depth.half(0x7E00).isNaN())
    }

    @Test
    fun `on another grid each pixel takes the nearest`() {
        val depth = Depth(2, 2, 60.0, floatArrayOf(1f, 2f, 3f, 4f))
        assertSame(depth, depth.onGrid(2, 2))
        assertArrayEquals(
            floatArrayOf(1f, 1f, 2f, 2f, 3f, 3f, 4f, 4f, 3f, 3f, 4f, 4f),
            depth.onGrid(4, 3).metres, 0f,
        )
    }
}
