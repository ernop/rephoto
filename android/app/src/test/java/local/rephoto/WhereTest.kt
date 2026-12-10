package local.rephoto

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class WhereTest {
    private fun rotX(deg: Double): DoubleArray {
        val r = Math.toRadians(deg)
        val c = cos(r)
        val s = sin(r)
        return doubleArrayOf(
            1.0, 0.0, 0.0,
            0.0, c, -s,
            0.0, s, c,
        )
    }

    private fun rotZ(deg: Double): DoubleArray {
        val r = Math.toRadians(deg)
        val c = cos(r)
        val s = sin(r)
        return doubleArrayOf(
            c, -s, 0.0,
            s, c, 0.0,
            0.0, 0.0, 1.0,
        )
    }

    private fun mul(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (i in 0 until 3) {
            for (j in 0 until 3) {
                out[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
            }
        }
        return out
    }

    /**
     * Device-to-world ENU rotation matrix when facing magnetic azimuth [azDeg] (0=N, 90=E), camera pitched [pitchDeg]
     * above horizon (0=upright, -90=flat screen-up, -105=past flat, +75=looking up), rolled [rollDeg] CW, with the
     * phone physically turned [uiRotDeg] CCW (0=ROTATION_0, 90=ROTATION_90, 270=ROTATION_270).
     */
    private fun devicePose(azDeg: Double, pitchDeg: Double, rollDeg: Double = 0.0, uiRotDeg: Double = 0.0): FloatArray {
        val m = mul(mul(mul(rotZ(-azDeg), rotX(90.0 + pitchDeg)), rotZ(-rollDeg)), rotZ(uiRotDeg))
        return FloatArray(9) { m[it].toFloat() }
    }

    private fun angleDiff(a: Double, b: Double): Double = ((a - b + 540.0) % 360.0) - 180.0

    @Test
    fun walkHeadingStaysContinuousFromUprightThroughFlatAndPastFlat() {
        val azimuth = 215.0
        for (pitch in 75 downTo -110 step 5) {
            val o = orientationFromMatrix(devicePose(azimuth, pitch.toDouble()), Surface.ROTATION_0, 0.0)
            assertTrue(
                "pitch=$pitch got=${o.walkHeading} expected=$azimuth",
                abs(angleDiff(o.walkHeading, azimuth)) < 0.05,
            )
        }
    }

    @Test
    fun walkHeadingHandlesLandscapeAndReverseLandscapeWhenTiltedOrFlat() {
        for ((rot, rotDeg) in listOf(
            Surface.ROTATION_0 to 0.0,
            Surface.ROTATION_90 to 90.0,
            Surface.ROTATION_180 to 180.0,
            Surface.ROTATION_270 to 270.0,
        )) {
            for (pitch in listOf(0.0, -45.0, -90.0, -105.0, 75.0)) {
                val o = orientationFromMatrix(devicePose(300.0, pitch, uiRotDeg = rotDeg), rot, 13.0)
                assertTrue(
                    "rot=$rot pitch=$pitch got=${o.walkHeading}",
                    abs(angleDiff(o.walkHeading, 313.0)) < 0.05,
                )
            }
        }
    }

    @Test
    fun walkHeadingWorksWhenPortraitPhoneIsHeldUprightWhileLockedToLandscape() {
        // Phone physically held upright in portrait facing 120 deg while UI stays locked at Surface.ROTATION_90.
        val o = orientationFromMatrix(devicePose(120.0, 0.0, uiRotDeg = 0.0), Surface.ROTATION_90, 0.0)
        assertTrue("got=${o.walkHeading}", abs(angleDiff(o.walkHeading, 120.0)) < 0.05)
        assertEquals(120.0, o.cameraHeading!!, 0.05)
    }

    @Test
    fun cameraHeadingIsNullOnlyWhenPointingNearlyStraightUpOrDown() {
        val tilted = orientationFromMatrix(devicePose(90.0, -70.0), Surface.ROTATION_0, 0.0)
        assertEquals(90.0, tilted.cameraHeading!!, 0.05)
        assertEquals(90.0, tilted.walkHeading, 0.05)

        val flat = orientationFromMatrix(devicePose(90.0, -90.0), Surface.ROTATION_0, 0.0)
        assertNull(flat.cameraHeading)
        assertEquals(Held.FLAT, flat.held)
        assertEquals(90.0, flat.walkHeading, 0.05)
    }
}
