package local.rephoto

import java.time.LocalDate
import kotlinx.serialization.decodeFromString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListingTest {
    @Test
    fun readsPhotosJsonList() {
        val text = """
            {"made": "2026-10-23T18:00:00-07:00", "tiles": "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
             "b2_user_agent": "Mozilla/5.0", "without_b2": 3, "later": true,
             "photos": [
               {"sha256": "ab", "b2_file_id": "4_z1", "lat": 37.4, "lng": -122.1, "taken": "2016-05-03T10:20:30-07:00",
                "bearing": 271.5, "fov": 65.2, "width": 4000, "height": 3000, "camera": "Galaxy Note 3", "size": 2048000},
               {"sha256": "cd", "b2_file_id": "4_z2", "lat": 37.5, "lng": -122.2, "taken": "2012-01-01T00:00:00+00:00",
                "width": 3000, "height": 4000, "size": 1}
             ]}
        """.trimIndent()
        val listing = Store.json.decodeFromString<Listing>(text)
        assertEquals(2, listing.photos.size)
        assertEquals(3, listing.withoutB2)
        val first = listing.photos[0]
        assertEquals(LocalDate.of(2016, 5, 3), first.day)
        assertEquals(271.5, first.bearing!!, 0.0)
        assertTrue(first.landscape)
        val second = listing.photos[1]
        assertFalse(second.landscape)
        assertNull(second.fov)
        assertNull(second.bearing)
        assertEquals(emptyList<List<String>>(), listing.subjects)
    }

    @Test
    fun readsTheKindsOfPhotoForShows() {
        val text = list("new", "a").removeSuffix("}") +
            """, "subjects": [["outdoors", "Outdoors"], ["indoors", "Indoors"], ["unread", "Not read yet"]]}"""
        val listing = Store.json.decodeFromString<Listing>(text)
        assertEquals(listOf("outdoors", "indoors", "unread"), listing.subjects.map { it[0] })
        assertEquals("Not read yet", listing.subjects.last()[1])
        assertEquals("people", listing.photos.single().shows)
        val unread = Store.json.decodeFromString<Photo>(
            """{"sha256": "ff", "b2_file_id": "4_ff", "lat": 37.4, "lng": -122.1,
                "taken": "2016-05-03T10:20:30-07:00", "width": 4000, "height": 3000, "size": 1, "subject": null}""",
        )
        assertEquals(UNREAD, unread.shows)
    }

    @Test
    fun readsAHistoricPhotoAndMarksEachKindOfFavoriteApart() {
        val historic = Store.json.decodeFromString<Photo>(
            """{"sha256": "h1", "b2_file_id": "4_h1", "lat": 37.63, "lng": -122.41, "radius": 15, "by": "proposed",
                "taken": "1906-01-01T12:00:00-08:00", "bearing": 200.0, "fov": null, "width": 1522, "height": 1000,
                "size": 1, "subject": "outdoors", "kind": "historic", "title": "St. Matthew's Church", "date": "1906"}""",
        )
        assertTrue(historic.historic)
        assertEquals(PlacedBy.PROPOSED, historic.placedBy)
        assertEquals("1906", historic.dateWords)
        assertEquals(1906, historic.year)
        val undated = historic.copy(sha256 = "h2", taken = "", date = "HABS survey")
        assertFalse(undated.dated)
        assertEquals("HABS survey", undated.dateWords)
        assertEquals("Undated", undated.copy(date = null).dateWords)
        val own = Store.json.decodeFromString<Photo>(entry("own"))
        assertFalse(own.historic)
        assertEquals(Favorite.HISTORIC, favoriteKind(historic, setOf("h1")))
        assertEquals(Favorite.NEW_SPOT, favoriteKind(own, setOf("own")))
        assertEquals(Favorite.OWN, favoriteKind(own, emptySet()))
    }

    private fun entry(sha: String) = """{"sha256": "$sha", "b2_file_id": "4_$sha", "lat": 37.4, "lng": -122.1,
        "taken": "2016-05-03T10:20:30-07:00", "width": 4000, "height": 3000, "size": 1, "subject": "people"}"""

    private fun list(made: String, vararg shas: String) = """{"made": "$made", "tiles": "t", "b2_user_agent": "u",
        "photos": [${shas.joinToString { entry(it) }}], "left_out": 7}"""

    @Test
    fun aNewListKeepsTheChosenPhotosItLeftOut() {
        val kept = keepChosen(list("old", "a", "b", "c"), list("new", "c", "d"), setOf("a", "c", "z"))
        val listing = Store.json.decodeFromString<Listing>(kept)
        assertEquals("new", listing.made)
        assertEquals(listOf("c", "d", "a"), listing.photos.map { it.sha256 })
        assertEquals("4_a", listing.photos.last().fileId)
        assertTrue(Regex("\"left_out\":\\s*7").containsMatchIn(kept))
        assertEquals(3, Regex("\"subject\":\\s*\"people\"").findAll(kept).count())
    }

    @Test
    fun streamingKeepChosenHandlesEmptyPushedEscapesAndUtf8() {
        val historic = """{"sha256": "h1", "b2_file_id": "4_h1", "lat": 37.2, "lng": -121.9,
            "path": [[37.2, -121.9], [37.21, -121.91]], "taken": "1895-01-01T12:00:00-08:00",
            "width": 950, "height": 568, "size": 1, "kind": "historic",
            "title": "St. \"Matthew's\" Hotel", "date": "1895\u20131905"}"""
        val old = """{"made": "old", "tiles": "t", "b2_user_agent": "u", "photos": [$historic]}"""
        val emptyPushed = """{"made": "new", "tiles": "t", "b2_user_agent": "u", "photos": []}"""
        val kept = keepChosen(old, emptyPushed, setOf("h1"))
        val listing = Store.json.decodeFromString<Listing>(kept)
        assertEquals(listOf("h1"), listing.photos.map { it.sha256 })
        assertEquals("St. \"Matthew's\" Hotel", listing.photos.single().title)
        assertEquals("1895\u20131905", listing.photos.single().date)
        assertEquals(2, listing.photos.single().path?.size)
    }

    @Test
    fun fastTimestampMatchesOffsetDateTimeAcrossFormats() {
        val samples = listOf(
            "2016-05-03T10:20:30-07:00",
            "2012-01-01T00:00:00+00:00",
            "2020-02-29T23:59:59Z",
            "2024-03-01T00:00:00+05:30",
            "1895-01-01T12:00:00-08:00",
            "1900-02-28T12:00:00Z",
            "2000-02-29T12:00:00-08:00",
            "2026-10-23T19:34:40.192593-07:00",
        )
        for (s in samples) {
            val photo = Store.json.decodeFromString<Photo>(
                """{"sha256": "aa", "b2_file_id": "4_aa", "lat": 37.4, "lng": -122.1,
                    "taken": "$s", "width": 4000, "height": 3000, "size": 1}""",
            )
            val expected = java.time.OffsetDateTime.parse(s)
            assertEquals("epoch for $s", expected.toEpochSecond(), photo.epoch)
            assertEquals("day for $s", expected.toLocalDate(), photo.day)
            assertEquals("year for $s", expected.year, photo.year)
        }
    }

    @Test
    fun aNewListWithEveryChosenPhotoComesAsItIs() {
        val pushed = list("new", "a", "b")
        assertEquals(pushed, keepChosen(list("old", "a", "c"), pushed, setOf("a", "b")))
        assertEquals(pushed, keepChosen(list("old", "a", "c"), pushed, emptySet()))
    }

    @Test
    fun anOldPhotoThatIsOneOfTheAppsRetakesMatchesAtTheZoomItWasTakenAt() {
        val photo = Store.json.decodeFromString<Photo>(
            """{"sha256": "ff", "b2_file_id": "4_ff", "lat": 37.37648, "lng": -122.07346,
                "taken": "2026-10-23T19:34:40-07:00", "width": 4064, "height": 3060, "size": 1}""",
        )
        val unhashed = Retake("IMG_20261023_193440192", "a9", "content://1", "2026-10-23T19:34:40.192593-07:00", 0.508f,
            lat = 37.376480782, lng = -122.073456253)
        assertEquals(0.508f, ownZoom(photo, listOf(unhashed))!!, 0f)
        val hashed = Retake("IMG_20261024_125950071", "a9", "content://2", "2026-10-24T12:59:50-07:00", 0.64f, sha256 = "ff")
        assertEquals(0.64f, ownZoom(photo, listOf(unhashed, hashed))!!, 0f)
        assertNull(ownZoom(photo, listOf(unhashed.copy(taken = "2026-10-23T19:34:42-07:00"))))
        assertNull(ownZoom(photo, listOf(unhashed.copy(lat = 37.38))))
        assertNull(ownZoom(photo, listOf(unhashed.copy(sha256 = "ee"))))
        assertNull(ownZoom(photo, emptyList()))
    }

    @Test
    fun anUnreadableListLeavesThePushedOne() {
        val pushed = list("new", "b")
        assertEquals(pushed, keepChosen("{\"made\": ", pushed, setOf("a")))
        assertEquals("not a list", keepChosen(list("old", "a"), "not a list", setOf("a")))
    }

    @Test
    fun theAppForgetsTheRetakesHeSaidAreNotAMatch() {
        val pushed = list("new", "a").removeSuffix("}") +
            """, "not_matches": [["a9", "IMG_20261023_192903274.jpg"], ["bad"]]}"""
        assertEquals(listOf(listOf("a9", "IMG_20261023_192903274.jpg"), listOf("bad")), notMatchesOf(pushed))
        assertEquals(notMatchesOf(pushed), Store.json.decodeFromString<Listing>(pushed).notMatches)
        assertEquals(emptyList<List<String>>(), notMatchesOf(list("old", "a")))
        assertEquals(emptyList<List<String>>(), notMatchesOf("not a list"))
        val notAMatch = Retake("IMG_20261023_192903274", "a9", "content://1", "2026-10-23T19:29:03-07:00", 1f)
        val sameOldPhoto = notAMatch.copy(id = "IMG_20261024_122548954")
        val otherOldPhoto = notAMatch.copy(old = "b7")
        assertEquals(listOf(sameOldPhoto, otherOldPhoto),
            withoutNotMatches(listOf(notAMatch, sameOldPhoto, otherOldPhoto), notMatchesOf(pushed)))
        assertEquals(listOf(notAMatch), withoutNotMatches(listOf(notAMatch), emptyList()))
    }
}
