package local.rephoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuideTest {
    @Test
    fun stepSaysHowFarBackOrForwardAsAShareOfTheDistance() {
        assertEquals("back 6%", stepText(1.06))
        assertEquals("forward 5%", stepText(0.95))
        assertEquals("lined up", stepText(1.02))
        assertEquals("lined up", stepText(0.976))
    }

    /** He stands 21 cm right of and 18 cm above the old camera: he moves left and down. */
    @Test
    fun moveSaysTheWayToTheOldCameraOnceSure() {
        fun at(right: Double, up: Double, sure: Boolean = true) =
            Standing(right, up, 0.1, 0.0, 0.0, 0.0, 0.6, 0.3, sure, 0L, 900.0, 3650)
        assertEquals("21 cm left, 18 cm down", moveText(at(0.21, 0.18)))
        assertEquals("33 cm right, 26 cm up", moveText(at(-0.33, -0.26)))
        assertEquals("5 cm right", moveText(at(-0.05, 0.02)))
        assertEquals("lined up", moveText(at(0.02, -0.024)))
        assertEquals("\u2013", moveText(at(0.21, 0.18, sure = false)))
        assertEquals("\u2013", moveText(null))
    }

    @Test
    fun spotIsTheScoreHereOverTheBestSoFar() {
        val spot = BestSpot()
        assertNull(spot.take(null, 1f))
        assertEquals(1.0, spot.take(0.6, 1f)!!, 1e-9)
        assertEquals(1.0, spot.take(0.8, 1f)!!, 1e-9)
        assertEquals(0.75, spot.take(0.6, 1f)!!, 1e-9)
        assertNull(spot.take(null, 1f))
    }

    @Test
    fun spotStartsAgainWhenTheZoomMoves() {
        val spot = BestSpot()
        spot.take(0.8, 1f)
        assertEquals(0.75, spot.take(0.6, 1.01f)!!, 1e-9)
        assertEquals(1.0, spot.take(0.6, 1.1f)!!, 1e-9)
    }

    @Test
    fun walkGuideGivesRelativeDirectionsAndZoneStatus() {
        assertEquals("ahead", relativeWalkDirection(0.0))
        assertEquals("ahead-right", relativeWalkDirection(45.0))
        assertEquals("right", relativeWalkDirection(90.0))
        assertEquals("back-right", relativeWalkDirection(135.0))
        assertEquals("behind", relativeWalkDirection(175.0))
        assertEquals("behind", relativeWalkDirection(-175.0))
        assertEquals("left", relativeWalkDirection(-90.0))
        assertEquals("ahead-left", relativeWalkDirection(-45.0))

        // Target is ~22 m north; facing east (90 deg) puts the spot to his left.
        val far = walkGuide(37.5000, -122.2500, 4.0, 90.0, 37.5002, -122.2500, 5.0, 180.0)
        assertEquals(false, far.inZone)
        assertEquals("22m left", walkText(far))
        assertEquals("you \u00B14m, spot \u00B15m", walkGpsText(far))

        // Without compass heading, falls back to compass cardinal direction.
        val noCompass = walkGuide(37.5000, -122.2500, 4.0, null, 37.5002, -122.2500, null, null)
        assertEquals("22m n", walkText(noCompass))
        assertEquals("you \u00B14m, spot ?", walkGpsText(noCompass))

        // Inside the spot's confidence radius says In zone.
        val inside = walkGuide(37.5000, -122.2500, 4.0, 0.0, 37.50005, -122.2500, 10.0, 0.0)
        assertEquals(true, inside.inZone)
        assertEquals("In zone (6m)", walkText(inside))

        // Within 1.5 m says At spot.
        val there = walkGuide(37.5000, -122.2500, 4.0, 0.0, 37.500005, -122.2500, 5.0, 0.0)
        assertEquals("At spot", walkText(there))
        assertEquals("No GPS yet", walkText(null))
    }

    @Test
    fun favoriteKindRecognizesPushedNewSpotsWithoutLocalBases() {
        val spot = Photo(
            sha256 = "a".repeat(64), fileId = "4_z1", lat = 37.5, lng = -122.25,
            taken = "2026-11-18T12:00:00-08:00", width = 4000, height = 3000, size = 1, kind = Kind.NEW_SPOT,
        )
        assertEquals(Favorite.NEW_SPOT, favoriteKind(spot, emptySet()))
    }
}
