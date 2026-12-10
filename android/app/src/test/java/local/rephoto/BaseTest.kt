package local.rephoto

import kotlin.math.cos
import kotlin.math.sin
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BaseTest {
    private val sha = "b".repeat(64)

    /** [north] and [east] metres from a point in Foster City. */
    private fun reading(north: Double, east: Double, accuracy: Float, atMs: Long, speed: Float? = null) =
        GpsFix(37.55 + north / 111_195.0, -122.27 + east / (111_195.0 * cos(Math.toRadians(37.55))), accuracy, atMs, speed)

    private fun base(lat: Double? = 37.55, focal35: Int? = 24) = Base(
        id = "IMG_20261028_134500123", sha256 = sha, uri = "content://media/external/images/media/1",
        taken = "2026-10-28T13:45:00.123-07:00", lat = lat, lng = lat?.let { -122.27 }, accuracy = 3.4f, fixes = 12,
        steadySeconds = 11, altitude = 4.0, heading = 212.5, pitch = 3.2, roll = -0.4, zoom = 1f, focal35 = focal35,
        width = 4064, height = 3060, size = 4_200_000, camera = "Sample Phone",
    )

    @Test
    fun noFixNoSpot() {
        assertNull(steady(emptyList()))
    }

    @Test
    fun heldStillItAveragesTheFixesWeightedByHowSureEachIs() {
        val spot = steady(listOf(reading(0.0, 0.0, 4f, 0), reading(2.0, 0.0, 4f, 1_000), reading(1.0, 0.0, 8f, 2_000)))!!
        // Weights 1/16, 1/16 and 1/64: (0 + 2 + 1/4) / (2 + 1/4) = 1 m north.
        assertEquals(1.0, Geo.meters(37.55, -122.27, spot.lat, spot.lng), 0.01)
        assertEquals(Triple(4f, 3, 2), Triple(spot.accuracy, spot.fixes, spot.seconds))
    }

    @Test
    fun fixesFromBeforeHeStoppedWalkingDoNotCount() {
        val walk = (0..5).map { reading(0.0, 1.4 * it, 3f, it * 1_000L).copy(speed = 1.4f) }
        val still = (6..10).map { reading(0.0, 1.4 * 6, 3f, it * 1_000L).copy(speed = 0.1f) }
        val spot = steady(walk + still)!!
        assertEquals(1.4 * 6, Geo.meters(37.55, -122.27, spot.lat, spot.lng), 0.01)
        assertEquals(5 to 4, spot.fixes to spot.seconds)
        // Without speeds, the fixes of the last steps within 3 m of where he stopped count too: 1.4 and 2.8 m back.
        assertEquals(7, steady(walk.map { it.copy(speed = null) } + still)!!.fixes)
    }

    @Test
    fun theNewestFixCountsHoweverFastItMoved() {
        val spot = steady(listOf(reading(0.0, 0.0, 3f, 0, speed = 1.4f)))!!
        assertEquals(1, spot.fixes)
    }

    @Test
    fun onlyTheLastHalfMinuteCounts() {
        val spot = steady(listOf(reading(0.0, 0.0, 3f, 0), reading(0.0, 0.0, 3f, 29_000), reading(0.0, 0.0, 3f, 31_000)))!!
        assertEquals(2 to 2, spot.fixes to spot.seconds)
    }

    @Test
    fun pitchIsAboveTheHorizonAndRollClockwiseFromTheNearestWayOfHoldingIt() {
        // Upright and level: the world's up runs along the screen, and the camera looks at the horizon.
        assertEquals(0.0 to 0.0, attitude(0.0, 1.0, 0.0))
        val tenDegrees = Math.toRadians(10.0)
        // Turned 10 degrees clockwise as he sees the screen: up leans towards the screen's left.
        val (_, clockwise) = attitude(-sin(tenDegrees), cos(tenDegrees), 0.0)
        assertEquals(10.0, clockwise, 1e-9)
        // Sideways, the top to his left, then 10 degrees back anticlockwise from it.
        assertEquals(0.0, attitude(1.0, 0.0, 0.0).second, 1e-9)
        assertEquals(-10.0, attitude(cos(tenDegrees), -sin(tenDegrees), 0.0).second, 1e-9)
        // Looking 10 degrees up: the screen leans back, its face towards the sky.
        assertEquals(10.0, attitude(0.0, cos(tenDegrees), -sin(tenDegrees)).first, 1e-9)
    }

    @Test
    fun aNewSpotIsListedAsTheListWouldHaveIt() {
        val photo = base().asPhoto()!!
        assertEquals(Triple(37.55, -122.27, 3), Triple(photo.lat, photo.lng, photo.radius))
        assertEquals(PlacedBy.FIX to 0, photo.placedBy to photo.fixAge)
        assertEquals(212.5, photo.bearing!!, 0.0)
        // Main 24 mm eq lens at 1x on a 4:3 frame: about 71.5 degrees across.
        assertEquals(71.5, photo.fov!!, 0.6)
        assertEquals(2026, photo.year)
        assertNull(base(focal35 = null).asPhoto()!!.fov)
        assertNull(base(lat = null).asPhoto())
    }

    @Test
    fun theListsEntryWinsAndANewSpotWithoutAPlaceIsNotListed() {
        val listed = base().asPhoto()!!.copy(fileId = "4_z1", subject = "outdoors")
        val other = base().copy(id = "IMG_2", sha256 = "c".repeat(64))
        val lost = base(lat = null).copy(id = "IMG_3", sha256 = "d".repeat(64))
        val photos = withBases(listOf(listed), listOf(base(), other, lost))
        assertEquals(listOf(sha, "c".repeat(64)), photos.map { it.sha256 })
        assertEquals("4_z1", photos.first().fileId)
    }

    @Test
    fun serializesAllBaseNoteFieldsIncludingNulls() {
        val note = Store.json.parseToJsonElement(Store.json.encodeToString(BaseNote.of(base()))).jsonObject
        assertEquals(
            setOf("photo", "sha256", "taken", "lat", "lng", "accuracy", "fixes", "steady_seconds", "altitude", "heading", "pitch", "roll", "zoom", "focal35"),
            note.keys,
        )
        assertEquals("IMG_20261028_134500123.jpg", note.getValue("photo").jsonPrimitive.content)
        assertEquals(sha, note.getValue("sha256").jsonPrimitive.content)
        val unplaced = Store.json.parseToJsonElement(Store.json.encodeToString(BaseNote.of(base(lat = null)))).jsonObject
        assertEquals(JsonNull, unplaced.getValue("lat"))
    }

    @Test
    fun keepsItsNewSpotsAcrossRestarts() {
        val bases = listOf(base().copy(noted = true), base(lat = null).copy(id = "IMG_2"))
        assertEquals(bases, Store.json.decodeFromString<List<Base>>(Store.json.encodeToString(bases)))
    }
}
