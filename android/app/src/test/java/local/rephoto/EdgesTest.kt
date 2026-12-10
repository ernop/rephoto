package local.rephoto

import org.junit.Assert.assertEquals
import org.junit.Test

class EdgesTest {
    @Test
    fun theOldPhotosEdgesAndTheViewsHaveOneSizeOfThePicturesShape() {
        assertEquals(480 to 640, Edges.size(1344, 1792))
        assertEquals(640 to 480, Edges.size(1792, 1344))
        assertEquals(360 to 640, Edges.size(1080, 1920))
        assertEquals(640 to 640, Edges.size(900, 900))
    }
}
