package local.rephoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CopiesTest {
    @Test
    fun keepsTheLongSideAtMost2400EitherWayUp() {
        assertEquals(2400 to 1800, fitted(4032, 3024, Copies.LONG_SIDE))
        assertEquals(1800 to 2400, fitted(3024, 4032, Copies.LONG_SIDE))
        assertEquals(2400 to 1807, fitted(4080, 3072, Copies.LONG_SIDE))
        assertEquals(2400 to 1350, fitted(8160, 4590, Copies.LONG_SIDE))
        assertEquals(2400 to 1, fitted(9000, 2, Copies.LONG_SIDE))
    }

    @Test
    fun leavesAPhotoNoLargerAsItIs() {
        assertNull(fitted(2400, 1800, Copies.LONG_SIDE))
        assertNull(fitted(1600, 1200, Copies.LONG_SIDE))
        assertNull(fitted(1800, 2400, Copies.LONG_SIDE))
    }
}
