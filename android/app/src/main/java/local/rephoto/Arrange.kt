package local.rephoto

import java.time.LocalDate

enum class Status { TODO, SKIPPED, RETAKEN }

/** Which source/type of photo Browse shows. */
enum class PhotoType(val label: String, val short: String = label) {
    ALL("All photos"),
    MINE("My old photos", "My photos"),
    HISTORIC("Historic"),
    NEW_SPOTS("New spots"),
    REPHOTOS("Rephotos"),
}

/** An order key and its direction: [label] names it in the menu, [short] on the chip. */
enum class Key(val label: String, val short: String = label) {
    NEAREST("Nearest"),
    FARTHEST("Farthest"),
    OLDEST_YEAR("Oldest year", "Oldest yr"),
    NEWEST_YEAR("Newest year", "Newest yr"),
    OLDEST("Oldest"),
    NEWEST("Newest"),
}

/** The list's order: [first], then [then] among photos [first] puts level. */
data class Order(val first: Key = Key.NEAREST, val then: Key = Key.OLDEST)

data class Item(val photo: Photo, val meters: Double?, val bearing: Double?)

/** The age filter: taken at least [years] years ago or, to try the app out on the day, within the last [days] days. */
data class Age(val years: Int, val days: Int = 0)

/**
 * The filters over the whole list and map: the [age], light that matches the light [now], [type] (all photos, his own
 * old photos, historic photos, new spots, or rephotos), and with [subjects], the kinds he chose under Shows, only photos
 * of those kinds.
 */
data class Filters(
    val age: Age,
    val light: Light,
    val now: Long,
    val today: LocalDate,
    val type: PhotoType = PhotoType.ALL,
    val subjects: Set<String> = emptySet(),
) {
    private val takenBy = Arrange.takenBy(today, age.years)
    private val takenByYmd = takenBy?.let { packYmd(it.year, it.monthValue, it.dayOfMonth) }
    private val since = Arrange.takenSince(now, age.days)

    fun admits(photo: Photo) =
        (takenByYmd == null || !photo.dated || photo.ymd <= takenByYmd) &&
            (since == null || photo.epoch >= since) &&
            Lights.admits(light, photo, now, today)

    /** A kind he chose to see; every kind while he has chosen none. */
    fun kind(photo: Photo) = subjects.isEmpty() || photo.shows in subjects

    /** Whether [photo] (with [status] and [newSpots]) belongs to [wanted]. */
    fun matchesType(photo: Photo, status: Status, wanted: PhotoType = type, newSpots: Set<String> = emptySet()): Boolean =
        when (wanted) {
            PhotoType.ALL -> true
            PhotoType.MINE -> !photo.historic && !photo.newSpot && photo.sha256 !in newSpots
            PhotoType.HISTORIC -> photo.historic
            PhotoType.NEW_SPOTS -> !photo.historic && (photo.newSpot || photo.sha256 in newSpots)
            PhotoType.REPHOTOS -> status == Status.RETAKEN
        }

    /**
     * Whether the list and map show [photo]: not skipped, matching [type], and a favorite or let through by age, light,
     * and Shows.
     */
    fun shows(photo: Photo, status: Status, favorite: Boolean, newSpots: Set<String> = emptySet()): Boolean =
        status != Status.SKIPPED &&
            matchesType(photo, status, type, newSpots) &&
            (favorite || (admits(photo) && kind(photo)))

    /**
     * The photos the list and map show, how many of each kind they would show if Shows took every kind, and how many of
     * each [PhotoType] pass the remaining filters.
     */
    fun shown(
        photos: List<Photo>,
        status: (Photo) -> Status,
        favorites: Set<String>,
        newSpots: Set<String> = emptySet(),
    ): Shown {
        val counts = HashMap<String, Int>()
        val types = IntArray(PhotoType.entries.size)
        val shown = ArrayList<Photo>()
        for (photo in photos) {
            val st = status(photo)
            if (st == Status.SKIPPED) continue
            val favorite = photo.sha256 in favorites
            if (!favorite && !admits(photo)) continue
            val passesKind = favorite || kind(photo)
            if (passesKind) {
                types[PhotoType.ALL.ordinal]++
                val bucket = when {
                    photo.historic -> PhotoType.HISTORIC
                    photo.newSpot || photo.sha256 in newSpots -> PhotoType.NEW_SPOTS
                    else -> PhotoType.MINE
                }
                types[bucket.ordinal]++
                if (st == Status.RETAKEN) types[PhotoType.REPHOTOS.ordinal]++
            }
            if (!matchesType(photo, st, type, newSpots)) continue
            counts.merge(photo.shows, 1, Int::plus)
            if (passesKind) shown += photo
        }
        val typeCounts = PhotoType.entries.associateWith { types[it.ordinal] }
        return Shown(shown, counts, typeCounts)
    }
}

/** What the filters show, the count of each kind under Shows by subject, and the count per [PhotoType]. */
data class Shown(val photos: List<Photo>, val kinds: Map<String, Int>, val types: Map<PhotoType, Int> = emptyMap())

object Arrange {
    /** As the first key, distance counts in rings out to these radii, so the second key orders the photos in each. */
    val RINGS_M = listOf(10.0, 100.0, 250.0, 500.0, 1_000.0, 2_500.0, 5_000.0, 10_000.0, 25_000.0, 50_000.0,
        100_000.0, 250_000.0, 500_000.0, 1_000_000.0)
    private val RINGS = RINGS_M.toDoubleArray()

    /** The ring [meters] falls in: 0 up to the first radius, [RINGS_M]'s size beyond the last. */
    fun ring(meters: Double): Int {
        for (i in RINGS.indices) if (meters <= RINGS[i]) return i
        return RINGS.size
    }

    /** The day a photo must be taken on or before to be at least [years] old on [today]; null for any age. */
    fun takenBy(today: LocalDate, years: Int): LocalDate? = if (years <= 0) null else today.minusYears(years.toLong())

    /** The epoch second a photo must be taken at or after to be under [days] days old at [now]; null for no limit. */
    fun takenSince(now: Long, days: Int): Long? = if (days <= 0) null else now - days * 86_400L

    /** An undated historic photo is old enough for any age. */
    fun oldEnough(photo: Photo, takenBy: LocalDate?) =
        takenBy == null || !photo.dated || photo.ymd <= packYmd(takenBy.year, takenBy.monthValue, takenBy.dayOfMonth)

    /** The photos [admits] lets through, in [order], with their distance and bearing from [lat], [lng] when given. */
    fun items(photos: List<Photo>, order: Order, lat: Double?, lng: Double?, admits: (Photo) -> Boolean = { true }): List<Item> {
        val items = ArrayList<Item>(photos.size)
        val havePos = lat != null && lng != null
        for (photo in photos) {
            if (!admits(photo)) continue
            items += if (!havePos) Item(photo, null, null)
            else Item(photo, Geo.meters(lat!!, lng!!, photo.lat, photo.lng), Geo.bearing(lat, lng, photo.lat, photo.lng))
        }
        items.sortWith(comparator(order))
        return items
    }

    fun comparator(order: Order): Comparator<Item> {
        val first = key(order.first, ringed = true)
        val then = key(order.then, ringed = false)
        return Comparator { a, b ->
            var c = first.compare(a, b)
            if (c != 0) return@Comparator c
            c = then.compare(a, b)
            if (c != 0) return@Comparator c
            c = java.lang.Double.compare(a.meters ?: Double.MAX_VALUE, b.meters ?: Double.MAX_VALUE)
            if (c != 0) return@Comparator c
            java.lang.Long.compare(a.photo.epoch, b.photo.epoch)
        }
    }

    private fun key(key: Key, ringed: Boolean): Comparator<Item> = when (key) {
        Key.NEAREST -> Comparator { a, b ->
            val da = a.meters?.let { if (ringed) ring(it).toDouble() else it } ?: Double.MAX_VALUE
            val db = b.meters?.let { if (ringed) ring(it).toDouble() else it } ?: Double.MAX_VALUE
            java.lang.Double.compare(da, db)
        }
        // Photos without a distance stay last either way.
        Key.FARTHEST -> Comparator { a, b ->
            val am = a.meters
            val bm = b.meters
            when {
                am == null && bm == null -> 0
                am == null -> 1
                bm == null -> -1
                else -> java.lang.Double.compare(
                    if (ringed) ring(bm).toDouble() else bm,
                    if (ringed) ring(am).toDouble() else am,
                )
            }
        }
        Key.OLDEST_YEAR -> Comparator { a, b -> Integer.compare(a.photo.year, b.photo.year) }
        Key.NEWEST_YEAR -> Comparator { a, b -> Integer.compare(b.photo.year, a.photo.year) }
        Key.OLDEST -> Comparator { a, b -> java.lang.Long.compare(a.photo.epoch, b.photo.epoch) }
        Key.NEWEST -> Comparator { a, b -> java.lang.Long.compare(b.photo.epoch, a.photo.epoch) }
    }
}
