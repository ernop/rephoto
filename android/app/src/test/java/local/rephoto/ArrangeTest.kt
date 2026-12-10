package local.rephoto

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArrangeTest {
    private val here = 37.0 to -122.0
    private val near = photo("near", metersNorth = 50.0, year = 2016)
    private val nearOlder = photo("nearOlder", metersNorth = 80.0, year = 2010)
    private val far = photo("far", metersNorth = 150.0, year = 2005)
    private val all = listOf(near, nearOlder, far)

    private fun arrange(order: Order, fix: Pair<Double, Double>? = here, photos: List<Photo> = all, takenBy: LocalDate? = null) =
        Arrange.items(photos, order, fix?.first, fix?.second) { Arrange.oldEnough(it, takenBy) }

    private fun order(order: Order, fix: Pair<Double, Double>? = here) = arrange(order, fix).map { it.photo.sha256 }

    @Test
    fun ringsGrowOutward() {
        assertEquals(0, Arrange.ring(0.0))
        assertEquals(0, Arrange.ring(10.0))
        assertEquals(1, Arrange.ring(10.5))
        assertEquals(1, Arrange.ring(100.0))
        assertEquals(2, Arrange.ring(250.0))
        assertEquals(Arrange.RINGS_M.size, Arrange.ring(1_000_001.0))
    }

    @Test
    fun nearestOrdersByRingThenTheSecondKeyWithinEach() {
        assertEquals(listOf("nearOlder", "near", "far"), order(Order(Key.NEAREST, Key.OLDEST)))
        assertEquals(listOf("near", "nearOlder", "far"), order(Order(Key.NEAREST, Key.NEWEST)))
        // 5 m away is in the first ring, so it comes before 60 m away though it is the newer.
        val close = photo("close", metersNorth = 5.0, year = 2020)
        val photos = listOf(nearOlder.copy(lat = here.first + 60.0 / 111_195.08), close)
        assertEquals(listOf("close", "nearOlder"), arrange(Order(Key.NEAREST, Key.OLDEST), photos = photos).map { it.photo.sha256 })
    }

    @Test
    fun aPickedPhotoIsMeasuredFromLikeHisPlace() {
        // From far, 150 m north of here: nearOlder and near lie south of it, 70 and 100 m away.
        val items = arrange(Order(Key.NEAREST, Key.OLDEST), fix = far.lat to far.lng)
        assertEquals(listOf("far", "nearOlder", "near"), items.map { it.photo.sha256 })
        assertEquals(listOf("0m", "70m", "100m"), items.map { Format.distance(it.meters!!) })
        assertEquals("s", Format.compass(items[2].bearing!!))
    }

    @Test
    fun aFavoriteShowsWhateverTheFiltersSayUntilSkipped() {
        val filters = Filters(Age(years = 1), light = Light.ANY, now = 0L, today = LocalDate.of(2026, 10, 23))
        val young = photo("young", metersNorth = 1.0, year = 2026)
        assertTrue(filters.shows(near, Status.TODO, favorite = false))
        assertFalse(filters.shows(young, Status.TODO, favorite = false))
        assertTrue(filters.shows(young, Status.TODO, favorite = true))
        assertFalse(filters.shows(young, Status.SKIPPED, favorite = true))
    }

    @Test
    fun rephotosShowWithTheRestOrAlone() {
        val today = LocalDate.of(2026, 10, 23)
        val all = Filters(Age(years = 1), light = Light.ANY, now = 0L, today = today)
        val rephotos = all.copy(type = PhotoType.REPHOTOS)
        assertTrue(all.shows(near, Status.RETAKEN, favorite = false))
        assertTrue(all.shows(near, Status.TODO, favorite = false))
        assertTrue(rephotos.shows(near, Status.RETAKEN, favorite = false))
        assertFalse(rephotos.shows(near, Status.TODO, favorite = false))
        assertFalse(rephotos.shows(near, Status.SKIPPED, favorite = true))
        assertFalse(rephotos.shows(photo("young", metersNorth = 1.0, year = 2026), Status.RETAKEN, favorite = false))
    }

    @Test
    fun typeFilterSplitsAllMyOldHistoricNewSpotsAndRephotos() {
        val today = LocalDate.of(2026, 10, 23)
        val base = Filters(Age(years = 1), light = Light.ANY, now = 0L, today = today)
        val mineOld = photo("mineOld", metersNorth = 1.0, year = 2016)
        val mineRetaken = photo("mineRetaken", metersNorth = 1.0, year = 2016)
        val historicOld = photo("historicOld", metersNorth = 1.0, year = 1910).copy(kind = Kind.HISTORIC)
        val historicYoungFav = photo("historicYoungFav", metersNorth = 1.0, year = 2026).copy(kind = Kind.HISTORIC)
        val spotListed = photo("spotListed", metersNorth = 1.0, year = 2026).copy(kind = Kind.NEW_SPOT)
        val spotLocal = photo("spotLocal", metersNorth = 1.0, year = 2026)
        val skippedHistoric = photo("skippedHistoric", metersNorth = 1.0, year = 1920).copy(kind = Kind.HISTORIC)
        val photos = listOf(mineOld, mineRetaken, historicOld, historicYoungFav, spotListed, spotLocal, skippedHistoric)
        val status = { p: Photo ->
            when (p.sha256) {
                "mineRetaken" -> Status.RETAKEN
                "skippedHistoric" -> Status.SKIPPED
                else -> Status.TODO
            }
        }
        val favorites = setOf("historicYoungFav", "spotListed", "spotLocal", "skippedHistoric")
        val newSpots = setOf("spotLocal")

        val shownAll = base.shown(photos, status, favorites, newSpots)
        assertEquals(listOf("mineOld", "mineRetaken", "historicOld", "historicYoungFav", "spotListed", "spotLocal"), shownAll.photos.map { it.sha256 })
        assertEquals(
            mapOf(
                PhotoType.ALL to 6,
                PhotoType.MINE to 2,
                PhotoType.HISTORIC to 2,
                PhotoType.NEW_SPOTS to 2,
                PhotoType.REPHOTOS to 1,
            ),
            shownAll.types,
        )
        assertEquals(
            shownAll.types[PhotoType.ALL],
            shownAll.types.getValue(PhotoType.MINE) + shownAll.types.getValue(PhotoType.HISTORIC) + shownAll.types.getValue(PhotoType.NEW_SPOTS),
        )

        val expectedByType = mapOf(
            PhotoType.ALL to listOf("mineOld", "mineRetaken", "historicOld", "historicYoungFav", "spotListed", "spotLocal"),
            PhotoType.MINE to listOf("mineOld", "mineRetaken"),
            PhotoType.HISTORIC to listOf("historicOld", "historicYoungFav"),
            PhotoType.NEW_SPOTS to listOf("spotListed", "spotLocal"),
            PhotoType.REPHOTOS to listOf("mineRetaken"),
        )
        for ((type, expected) in expectedByType) {
            val f = base.copy(type = type)
            val s = f.shown(photos, status, favorites, newSpots)
            assertEquals(expected, s.photos.map { it.sha256 })
            assertEquals(s.types[type], s.photos.size)
            assertEquals(photos.filter { f.shows(it, status(it), it.sha256 in favorites, newSpots) }, s.photos)
        }
    }

    @Test
    fun showsKeepsTheChosenKindsAndEveryFavorite() {
        val filters = Filters(Age(years = 1), light = Light.ANY, now = 0L, today = LocalDate.of(2026, 10, 23))
        val outdoors = photo("outdoors", metersNorth = 1.0, year = 2016, subject = "outdoors")
        val indoors = photo("indoors", metersNorth = 1.0, year = 2016, subject = "indoors")
        val unread = photo("unread", metersNorth = 1.0, year = 2016)
        assertEquals(UNREAD, unread.shows)
        assertTrue(listOf(outdoors, indoors, unread).all { filters.shows(it, Status.TODO, favorite = false) })
        val chosen = filters.copy(subjects = setOf("outdoors", UNREAD))
        assertTrue(chosen.shows(outdoors, Status.TODO, favorite = false))
        assertFalse(chosen.shows(indoors, Status.TODO, favorite = false))
        assertTrue(chosen.shows(unread, Status.TODO, favorite = false))
        assertTrue(chosen.shows(indoors, Status.TODO, favorite = true))
        assertFalse(chosen.shows(indoors, Status.SKIPPED, favorite = true))
    }

    @Test
    fun theKindsCountWhatTheOtherFiltersLeave() {
        val filters = Filters(Age(years = 1), light = Light.ANY, now = 0L, today = LocalDate.of(2026, 10, 23),
            subjects = setOf("outdoors"))
        val photos = listOf(
            photo("a", metersNorth = 1.0, year = 2016, subject = "outdoors"),
            photo("b", metersNorth = 1.0, year = 2016, subject = "indoors"),
            photo("c", metersNorth = 1.0, year = 2016, subject = "indoors"),
            photo("young", metersNorth = 1.0, year = 2026, subject = "indoors"),
            photo("skipped", metersNorth = 1.0, year = 2016, subject = "outdoors"),
            photo("favorite", metersNorth = 1.0, year = 2026, subject = "people"),
        )
        val status = { it: Photo -> if (it.sha256 == "skipped") Status.SKIPPED else Status.TODO }
        val favorites = setOf("favorite", "c")
        val shown = filters.shown(photos, status, favorites)
        assertEquals(listOf("a", "c", "favorite"), shown.photos.map { it.sha256 })
        assertEquals(mapOf("outdoors" to 1, "indoors" to 2, "people" to 1), shown.kinds)
        // shown() and shows() agree, photo by photo.
        val every = filters.copy(subjects = emptySet())
        assertEquals(photos.filter { every.shows(it, status(it), it.sha256 in favorites) }, every.shown(photos, status, favorites).photos)
    }

    @Test
    fun farthestFirst() {
        assertEquals(listOf("far", "nearOlder", "near"), order(Order(Key.FARTHEST, Key.OLDEST)))
    }

    @Test
    fun dateFirstThenExactDistance() {
        assertEquals(listOf("far", "nearOlder", "near"), order(Order(Key.OLDEST, Key.NEAREST)))
        assertEquals(listOf("near", "nearOlder", "far"), order(Order(Key.NEWEST_YEAR, Key.NEAREST)))
    }

    @Test
    fun withoutAFixTheSecondKeyDecides() {
        assertEquals(listOf("far", "nearOlder", "near"), order(Order(Key.NEAREST, Key.OLDEST), fix = null))
    }

    @Test
    fun theAgeFilterKeepsPhotosTakenOnOrBeforeTheDayNYearsAgo() {
        val today = LocalDate.of(2026, 10, 23)
        assertNull(Arrange.takenBy(today, 0))
        val byOneYear = Arrange.takenBy(today, 1)
        assertEquals(LocalDate.of(2025, 10, 23), byOneYear)
        val lastYear = photo("lastYear", metersNorth = 1.0, year = 2025, day = "10-23")
        val lastYearLater = photo("lastYearLater", metersNorth = 1.0, year = 2025, day = "10-24")
        val photos = listOf(lastYear, lastYearLater)
        assertEquals(listOf("lastYear"), arrange(Order(), photos = photos, takenBy = byOneYear).map { it.photo.sha256 })
        assertEquals(2, arrange(Order(), photos = photos, takenBy = null).size)
    }

    private fun photo(sha: String, metersNorth: Double, year: Int, day: String = "06-01", subject: String? = null) = Photo(
        sha256 = sha,
        fileId = "id-$sha",
        lat = here.first + metersNorth / 111_195.08,
        lng = here.second,
        taken = "$year-${day}T12:00:00-07:00",
        width = 4000,
        height = 3000,
        size = 1L,
        subject = subject,
    )
}
