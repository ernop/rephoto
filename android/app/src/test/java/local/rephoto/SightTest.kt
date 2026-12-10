package local.rephoto

import kotlin.math.atan
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Test

class SightTest {
    /** A 4:3 sensor, 6.4 by 4.8 mm, behind a 5 mm lens. */
    private val lens = Sight.Lens(6.4, 4.8, 5.0)

    private fun fov(halfWidthMm: Double) = Math.toDegrees(2 * atan(halfWidthMm / 5.0))

    @Test
    fun theCamerasOwnAngleIsOneX() {
        assertEquals(1.0, Sight.matchZoom(lens, 4.0 / 3, fov(3.2)), 1e-9)
        // A wider box crops the sensor's top and bottom, so it keeps the full width.
        assertEquals(1.0, Sight.matchZoom(lens, 16.0 / 9, fov(3.2)), 1e-9)
    }

    @Test
    fun halfTheWidthIsTwoX() {
        assertEquals(2.0, Sight.matchZoom(lens, 4.0 / 3, fov(1.6)), 1e-9)
    }

    @Test
    fun aSquareBoxCropsTheSidesSoItsWidthIsTheSensorsHeight() {
        assertEquals(1.0, Sight.matchZoom(lens, 1.0, fov(2.4)), 1e-9)
    }

    /** Reference angleAcross() formula from a 35 mm equivalent focal length and aspect ratio. */
    private fun angleAcrossFov(focal35: Double, aspect: Double): Double {
        val frameWidth = hypot(36.0, 24.0) * aspect / hypot(aspect, 1.0)
        return Math.toDegrees(2 * atan(frameWidth / (2 * focal35)))
    }

    @Test
    fun theEquivalentFocalMatchesExpectedHorizontalAngle() {
        assertEquals(fov(3.2), angleAcrossFov(Sight.equivalentFocal(lens, 4.0 / 3, 1.0), 4.0 / 3), 1e-9)
        assertEquals(fov(3.2), angleAcrossFov(Sight.equivalentFocal(lens, 16.0 / 9, 1.0), 16.0 / 9), 1e-9)
        assertEquals(fov(1.6), angleAcrossFov(Sight.equivalentFocal(lens, 4.0 / 3, 2.0), 4.0 / 3), 1e-9)
        assertEquals(fov(2.4), angleAcrossFov(Sight.equivalentFocal(lens, 1.0, 1.0), 1.0), 1e-9)
    }

    @Test
    fun angleAcrossMatchesReferenceFormula() {
        // Reference angles across for 27 mm upright, 24 mm 4:3, and 26 mm 4:3.
        assertEquals(51.35092642994376, Sight.angleAcross(27.0, 3024.0 / 4032), 1e-9)
        assertEquals(71.51474600634563, Sight.angleAcross(24.0, 4080.0 / 3072), 1e-9)
        assertEquals(67.29866699741999, Sight.angleAcross(26.0, 4000.0 / 3000), 1e-9)
    }

    @Test
    fun thisPhonesMainLensIs24mm() {
        val pixel = Sight.Lens(9.792, 7.3728, 6.9)
        assertEquals(24.36, Sight.equivalentFocal(pixel, 4064.0 / 3060, 1.0), 0.01)
        // Upright, the sensor's short side runs across the picture, and the whole sensor still makes it.
        assertEquals(24.36, Sight.equivalentFocal(pixel.turned(), 3060.0 / 4064, 1.0), 0.01)
    }

    private val pixel = Sight.Lens(9.792, 7.3728, 6.9)

    @Test
    fun thisPhonesOwnPhotosLockAtOneXThoughEXIFRoundsTo24mm() {
        // 24.36 mm kept as 24: exactly, 0.985x, which the ultrawide would take.
        val wide = 4080.0 / 3072
        assertEquals(Sight.Lock(1.0, 1.0), Sight.lock(pixel, wide, angleAcrossFov(24.0, wide)))
        assertEquals(Sight.Lock(1.0, 1.0), Sight.lock(pixel.turned(), 1 / wide, angleAcrossFov(24.0, 1 / wide)))
    }

    @Test
    fun aLegacyNarrowerPhotoLocksAtItsOwnZoom() {
        val lock = Sight.lock(pixel.turned(), 0.75, angleAcrossFov(27.0, 0.75))
        assertEquals(1.107, lock.zoom, 0.001)
        assertEquals(lock.zoom, lock.same, 0.0)
    }

    @Test
    fun aFrameUpTo5PercentWiderStaysOnTheMainLens() {
        // A cropped 2949 x 3106 legacy photo whose horizontal field of view is 57.8 degrees.
        val lock = Sight.lock(pixel.turned(), 2949.0 / 3106, 57.8)
        assertEquals(1.0, lock.zoom, 0.0)
        assertEquals(0.968, lock.same, 0.001)
    }

    @Test
    fun aWideOldPhotoLocksOnTheUltrawide() {
        val lock = Sight.lock(pixel, 4.0 / 3, angleAcrossFov(16.0, 4.0 / 3))
        assertEquals(0.656, lock.zoom, 0.001)
        assertEquals(lock.zoom, lock.same, 0.0)
    }

    @Test
    fun uprightTheCamerasOwnAngleAcrossThePictureIsOneX() {
        val upright = lens.turned()
        assertEquals(1.0, Sight.matchZoom(upright, 3.0 / 4, fov(2.4)), 1e-9)
        assertEquals(fov(2.4), angleAcrossFov(Sight.equivalentFocal(upright, 3.0 / 4, 1.0), 3.0 / 4), 1e-9)
        // A 9:16 box is narrower than the upright sensor, so it crops the sides: 6.4 mm x 9 / 16 = 3.6 mm across.
        assertEquals(1.0, Sight.matchZoom(upright, 9.0 / 16, fov(1.8)), 1e-9)
    }
}
