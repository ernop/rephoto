package local.rephoto

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class HereTest {
    private val sha = "a".repeat(64)

    private fun photo(extra: String = "") = Store.json.decodeFromString<Photo>(
        """{"sha256": "$sha", "b2_file_id": "4_z1", "lat": 37.5, "lng": -122.25, "taken": "2016-05-03T10:20:30-07:00",
            "width": 4000, "height": 3000, "size": 1$extra}""",
    )

    private fun mark(at: String, lat: Double?, lng: Double? = lat?.let { -122.0 }, accuracy: Float? = lat?.let { 4.6f }) =
        HereMark(id = "m$at", old = sha, at = at, lat = lat, lng = lng, accuracy = accuracy)

    @Test
    fun readsWhereTheListPutsAPhotoAndHowSure() {
        val between = photo(
            """, "radius": 40, "by": "between", "fix_age": 95, "recorded": [37.49, -122.24],
                "path": [[37.49, -122.24], [37.51, -122.26]]""",
        )
        assertEquals(40, between.radius)
        assertEquals(PlacedBy.BETWEEN, between.placedBy)
        assertEquals(37.49 to -122.24, between.gps)
        assertEquals(listOf(37.51, -122.26), between.path!![1])
        assertEquals("Between your fixes; fix 2min old", placedWords(between))
        val before = photo()
        assertEquals(PlacedBy.FIX to null, before.placedBy to before.radius)
        assertEquals(37.5 to -122.25, before.gps)
        assertEquals("Its GPS fix's time is unknown", placedWords(before))
    }

    @Test
    fun saysWhatPutItThereAndHowOldItsFixWas() {
        assertEquals("By its GPS fix 40s old", placedWords(photo(""", "radius": 61, "fix_age": 40""")))
        assertEquals("By its GPS fix 3s after it", placedWords(photo(""", "radius": 5, "fix_age": -3""")))
        assertEquals("By a GPS track; fix 2h 5min old", placedWords(photo(""", "by": "track", "fix_age": 7500""")))
        assertEquals("Where you retook it", placedWords(photo(""", "by": "retake", "fix_age": 600""")))
        assertEquals("Where you pressed Here", placedWords(photo(""", "by": "here"""")))
        assertEquals("By its GPS fix (device accuracy; time unknown)", placedWords(photo(""", "radius": 4""")))
    }

    @Test
    fun detailPlaceNoteOmitsNormalGpsFixAndKeepsNonGpsProvenance() {
        assertNull(placeNote(photo()))
        assertNull(placeNote(photo(""", "radius": 8, "fix_age": 2""")))
        assertNull(placeNote(photo(""", "radius": 4""")))
        assertEquals("From GPS track", placeNote(photo(""", "by": "track", "fix_age": 7500""")))
        assertEquals("Between fixes", placeNote(photo(""", "by": "between", "fix_age": 95""")))
        assertEquals("From retake", placeNote(photo(""", "by": "retake", "fix_age": 600""")))
        assertEquals("Set by Here", placeNote(photo(""", "by": "here"""")))
        assertEquals("Proposed from caption", placeNote(photo(""", "by": "proposed"""")))
    }

    @Test
    fun hisLatestMarkOfEachPhotoWinsByItsTimeWhateverTheZone() {
        val first = mark("2026-10-25T10:00:00-07:00", 37.0)
        val back = mark("2026-10-25T17:30:00Z", null)
        val earlier = mark("2026-10-25T09:00:00-07:00", 38.0)
        assertSame(back, latestHere(listOf(first, back, earlier))[sha])
        assertEquals(setOf(sha), latestHere(listOf(first, back)).keys)
    }

    @Test
    fun aMarkPutsThePhotoWhereHeStoodAsSureAsHisFix() {
        val gps = photo(""", "radius": 89, "fix_age": 60""")
        val here = placed(gps, mark("2026-10-25T10:00:00-07:00", 37.0))
        assertEquals(Triple(37.0, -122.0, 5), Triple(here.lat, here.lng, here.radius))
        assertEquals(PlacedBy.HERE, here.placedBy)
        assertEquals(listOf(37.5, -122.25), here.recorded)
        assertSame(gps, placed(gps, null))
    }

    @Test
    fun takenBackItGoesToItsOwnGpsOnlyWhereTheListHadHisMark() {
        val back = mark("2026-10-25T11:00:00-07:00", null)
        val listedHere = photo(""", "radius": 5, "by": "here", "recorded": [37.5, -122.25]""").copy(lat = 37.0, lng = -122.0)
        val gps = placed(listedHere, back)
        assertEquals(Triple(37.5, -122.25, PlacedBy.FIX), Triple(gps.lat, gps.lng, gps.placedBy))
        assertNull(gps.radius)
        assertNull(gps.recorded)
        val track = photo(""", "radius": 12, "by": "track", "recorded": [37.49, -122.24]""")
        assertSame(track, placed(track, back))
    }

    @Test
    fun serializesAllHereNoteFieldsIncludingNulls() {
        val placedAt = Store.json.parseToJsonElement(Store.json.encodeToString(HereNote.of(mark("2026-10-25T10:00:00-07:00", 37.0)))).jsonObject
        assertEquals(setOf("old", "at", "lat", "lng", "accuracy"), placedAt.keys)
        assertEquals(sha, placedAt.getValue("old").jsonPrimitive.content)
        assertEquals("2026-10-25T10:00:00-07:00", placedAt.getValue("at").jsonPrimitive.content)
        assertEquals("4.6", placedAt.getValue("accuracy").jsonPrimitive.content)
        val back = Store.json.parseToJsonElement(Store.json.encodeToString(HereNote.of(mark("2026-10-25T11:00:00-07:00", null)))).jsonObject
        assertEquals(setOf("old", "at", "lat", "lng", "accuracy"), back.keys)
        assertEquals(JsonNull, back.getValue("lat"))
    }

    @Test
    fun keepsItsMarksAcrossRestarts() {
        val marks = listOf(mark("2026-10-25T10:00:00-07:00", 37.0).copy(noted = true), mark("2026-10-25T11:00:00-07:00", null))
        assertEquals(marks, Store.json.decodeFromString<List<HereMark>>(Store.json.encodeToString(marks)))
    }

    @Test
    fun theRingIsItsRadiusRoundItsPlace() {
        val ring = Geo.round(37.5, -122.25, 62.0)
        assertEquals(65, ring.size)
        assertEquals(ring.first(), ring.last())
        for ((lat, lng) in ring) assertEquals(62.0, Geo.meters(37.5, -122.25, lat, lng), 0.5)
    }

    @Test
    fun spansOfSecondsInShort() {
        assertEquals(listOf("0s", "89s", "2min", "59min", "1h 0min", "2h 5min"), listOf(0, 89, 90, 3_569, 3_570, 7_500).map(Format::seconds))
    }
}
