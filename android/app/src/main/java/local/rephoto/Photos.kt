package local.rephoto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Deserialized inbox/photos.json library catalog. */
@Serializable
data class Listing(
    val made: String,
    /** The map's tile address, OpenStreetMap's. */
    val tiles: String,
    /** User-Agent sent for B2 downloads, if specified in photos.json. */
    @SerialName("b2_user_agent") val b2UserAgent: String,
    val photos: List<Photo>,
    @SerialName("without_b2") val withoutB2: Int = 0,
    /** [old photo's SHA-256, retake's file name] of each pair he said on the web is not a match. */
    @SerialName("not_matches") val notMatches: List<List<String>> = emptyList(),
    /**
     * Available subjects in display order, each [value, name] ("outdoors", "Outdoors"), "unread" last, for a photo not
     * read yet: what the Shows menu offers. Empty in a list made before it.
     */
    val subjects: List<List<String>> = emptyList(),
    /** Marks included in photos.json to merge with local phone marks. */
    val marks: Map<String, Mark> = emptyMap(),
)

/** Fallback subject when a photo has not been classified yet or photos.json omitted subjects. */
const val UNREAD = "unread"

/** Shares one String instance for repeated categorical fields (placedBy, camera, subject, kind) across 100k+ photos. */
object PooledString : KSerializer<String> {
    private const val MAX_INTERNED = 1024
    private val pool = ConcurrentHashMap<String, String>()
    override val descriptor = PrimitiveSerialDescriptor("PooledString", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: String) = encoder.encodeString(value)
    override fun deserialize(decoder: Decoder): String {
        val value = decoder.decodeString()
        return if (pool.size < MAX_INTERNED) pool.putIfAbsent(value, value) ?: value else value
    }
}

/** [retakes] but those he said on the web are not a match of their old photo; the app forgets them. */
fun withoutNotMatches(retakes: List<Retake>, notMatches: List<List<String>>): List<Retake> {
    val pairs = notMatches.mapNotNullTo(HashSet()) { pair -> if (pair.size == 2) pair[0] to pair[1] else null }
    return if (pairs.isEmpty()) retakes else retakes.filterNot { (it.old to "${it.id}.jpg") in pairs }
}

/**
 * The retakes [notes] record that [retakes] lacks, but for those he said on the web are not a match: each forgotten
 * under a list that named more than his not-a-matches, or a not-a-match he took back. [photos] gives each
 * retake's photo in DCIM/Camera by file name; one he deleted there stays out.
 */
fun lostRetakes(notes: List<Note>, photos: Map<String, String>, retakes: List<Retake>, notMatches: List<List<String>>): List<Retake> {
    val have = retakes.mapTo(HashSet()) { it.id }
    val lost = notes.mapNotNull { note -> photos[note.retake]?.let(note::toRetake) }.filter { it.id !in have }.distinctBy { it.id }
    return withoutNotMatches(lost, notMatches)
}

/** [retakes] oldest first, as retakes.json keeps them. */
fun oldestFirst(retakes: List<Retake>): List<Retake> = retakes.sortedBy { OffsetDateTime.parse(it.taken).toInstant() }

/** A pushed list's marks and not-a-match pairs, read by streaming past its photos array. */
internal class ListingMeta(
    val marks: Map<String, Mark> = emptyMap(),
    val notMatches: List<List<String>> = emptyList(),
)

/** Reads only `marks` and `not_matches` from a pushed list stream without buffering `photos`. */
internal fun listingMeta(open: () -> InputStream): ListingMeta = try {
    open().use { stream ->
        val scanner = JsonByteScanner(stream)
        val buf = ByteArrayOutputStream(1024)
        var marks: Map<String, Mark> = emptyMap()
        var notMatches: List<List<String>> = emptyList()
        scanner.expect('{')
        scanner.skipWs()
        if (scanner.peek() != '}'.code) {
            while (true) {
                val key = scanner.readString()
                scanner.expect(':')
                when (key) {
                    "marks" -> {
                        scanner.captureValue(buf)
                        marks = Store.json.decodeFromString(buf.toString(Charsets.UTF_8))
                    }
                    "not_matches" -> {
                        scanner.captureValue(buf)
                        notMatches = Store.json.decodeFromString(buf.toString(Charsets.UTF_8))
                    }
                    else -> scanner.skipValue()
                }
                scanner.skipWs()
                when (scanner.peek()) {
                    ','.code -> scanner.nextByte()
                    '}'.code -> break
                    else -> throw IllegalArgumentException("Bad listing JSON at ${scanner.pos}")
                }
            }
        }
        scanner.expect('}')
        ListingMeta(marks, notMatches)
    }
} catch (_: Exception) {
    ListingMeta()
}

/** A pushed list's not-a-match pairs, read without its photos; none when it has none or cannot be read. */
fun notMatchesOf(pushed: String): List<List<String>> =
    listingMeta { ByteArrayInputStream(pushed.toByteArray(Charsets.UTF_8)) }.notMatches

/** A pushed list's marks, read without its photos; none when it has none or cannot be read. */
fun marksOf(pushed: String): Map<String, Mark> =
    listingMeta { ByteArrayInputStream(pushed.toByteArray(Charsets.UTF_8)) }.marks

/** Where in the pushed stream to splice the old list's raw photo entries that it lacks. */
internal class KeepPlan(val insertAt: Long, val hasPhotos: Boolean, val kept: List<ByteArray>)

/** Result of single-pass streaming validation and scanning of a pushed `photos.json`. */
internal class PushedListingScan(
    val insertAt: Long,
    val hasPhotos: Boolean,
    val marks: Map<String, Mark>,
    val notMatches: List<List<String>>,
    val missingChosen: Set<String>,
)

/**
 * Streams a pushed `photos.json` once, validating its JSON structure through EOF and extracting `marks`,
 * `not_matches`, `photos` splice position, and which [chosen] SHAs were absent. Throws if malformed.
 */
internal fun scanPushedListing(open: () -> InputStream, chosen: Set<String>): PushedListingScan {
    open().use { stream ->
        val scanner = JsonByteScanner(stream)
        val buf = ByteArrayOutputStream(1024)
        val missing = chosen.toMutableSet()
        var marks: Map<String, Mark> = emptyMap()
        var notMatches: List<List<String>> = emptyList()
        var insertAt = -1L
        var hasPhotos = false
        scanner.expect('{')
        scanner.skipWs()
        if (scanner.peek() != '}'.code) {
            while (true) {
                val key = scanner.readString()
                scanner.expect(':')
                when (key) {
                    "marks" -> {
                        scanner.captureValue(buf)
                        marks = Store.json.decodeFromString(buf.toString(Charsets.UTF_8))
                    }
                    "not_matches" -> {
                        scanner.captureValue(buf)
                        notMatches = Store.json.decodeFromString(buf.toString(Charsets.UTF_8))
                    }
                    "photos" -> {
                        scanner.expect('[')
                        scanner.skipWs()
                        if (scanner.peek() != ']'.code) {
                            hasPhotos = true
                            while (true) {
                                scanner.scanPhotoSha()?.let { missing.remove(it) }
                                scanner.skipWs()
                                when (scanner.peek()) {
                                    ','.code -> {
                                        scanner.nextByte()
                                        scanner.skipWs()
                                    }
                                    ']'.code -> break
                                    else -> throw IllegalArgumentException("Bad photos array at ${scanner.pos}")
                                }
                            }
                        }
                        insertAt = scanner.pos
                        scanner.nextByte()
                    }
                    else -> scanner.skipValue()
                }
                scanner.skipWs()
                when (scanner.peek()) {
                    ','.code -> scanner.nextByte()
                    '}'.code -> break
                    else -> throw IllegalArgumentException("Bad listing JSON at ${scanner.pos}")
                }
            }
        }
        scanner.expect('}')
        scanner.expectEof()
        if (insertAt < 0) throw IllegalArgumentException("Pushed listing lacks photos")
        return PushedListingScan(insertAt, hasPhotos, marks, notMatches, missing)
    }
}

/** Collects raw JSON objects from [old]'s `photos` array for each SHA in [missing]. */
internal fun collectChosenFromOld(old: () -> InputStream, missing: MutableSet<String>): List<ByteArray> {
    val kept = ArrayList<ByteArray>(missing.size)
    var oldHasPhotos = false
    old().use { stream ->
        val scanner = JsonByteScanner(stream)
        val entryBuf = ByteArrayOutputStream(512)
        scanner.expect('{')
        scanner.skipWs()
        if (scanner.peek() != '}'.code) {
            while (true) {
                val key = scanner.readString()
                scanner.expect(':')
                if (key == "photos") {
                    oldHasPhotos = true
                    scanner.expect('[')
                    scanner.skipWs()
                    if (scanner.peek() != ']'.code) {
                        while (true) {
                            scanner.skipWs()
                            val sha = if (missing.isNotEmpty()) {
                                entryBuf.reset()
                                scanner.capture = entryBuf
                                try {
                                    scanner.scanPhotoSha()
                                } finally {
                                    scanner.capture = null
                                }
                            } else {
                                scanner.skipValue()
                                null
                            }
                            if (sha != null && missing.remove(sha)) kept += entryBuf.toByteArray()
                            scanner.skipWs()
                            when (scanner.peek()) {
                                ','.code -> {
                                    scanner.nextByte()
                                    scanner.skipWs()
                                }
                                ']'.code -> break
                                else -> throw IllegalArgumentException("Bad old photos array at ${scanner.pos}")
                            }
                        }
                    }
                    scanner.nextByte()
                } else {
                    scanner.skipValue()
                }
                scanner.skipWs()
                when (scanner.peek()) {
                    ','.code -> scanner.nextByte()
                    '}'.code -> break
                    else -> throw IllegalArgumentException("Bad old listing JSON at ${scanner.pos}")
                }
            }
        }
        scanner.expect('}')
        scanner.expectEof()
    }
    return if (oldHasPhotos) kept else emptyList()
}

/**
 * Streams [pushed] then [old] to find any [chosen] entries that [pushed] lacks, without holding either list in memory.
 * Returns null when nothing needs adding or either stream is unreadable.
 */
internal fun planKeepChosen(old: () -> InputStream, pushed: () -> InputStream, chosen: Set<String>): KeepPlan? {
    if (chosen.isEmpty()) return null
    return try {
        val scan = scanPushedListing(pushed, chosen)
        val missing = scan.missingChosen.toMutableSet()
        if (missing.isEmpty()) return null
        val kept = collectChosenFromOld(old, missing)
        if (kept.isEmpty()) null else KeepPlan(scan.insertAt, scan.hasPhotos, kept)
    } catch (_: Exception) {
        null
    }
}

/** Copies [pushed] to [out], splicing [plan]'s kept photo entries before the closing `]` of `photos` when present. */
internal fun writeKeepChosen(pushed: () -> InputStream, plan: KeepPlan?, out: OutputStream) {
    val buf = ByteArray(65_536)
    pushed().use { input ->
        if (plan == null) {
            input.copyTo(out, buf.size)
            return
        }
        var remaining = plan.insertAt
        while (remaining > 0) {
            val want = minOf(remaining, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, want)
            if (n < 0) throw IllegalStateException("Pushed list ended early")
            out.write(buf, 0, n)
            remaining -= n
        }
        plan.kept.forEachIndexed { i, entry ->
            if (plan.hasPhotos || i > 0) out.write(','.code)
            out.write(entry)
        }
        input.copyTo(out, buf.size)
    }
}

/**
 * The pushed list, with the old list's entries for the photos in [chosen] that it lacks, each as it came, so a photo
 * he starred or retook stays whatever rule made the new list. Either list unreadable: the pushed one.
 */
fun keepChosen(old: String, pushed: String, chosen: Set<String>): String {
    if (chosen.isEmpty()) return pushed
    val oldBytes = old.toByteArray(Charsets.UTF_8)
    val pushedBytes = pushed.toByteArray(Charsets.UTF_8)
    val plan = planKeepChosen({ ByteArrayInputStream(oldBytes) }, { ByteArrayInputStream(pushedBytes) }, chosen) ?: return pushed
    val out = ByteArrayOutputStream(pushedBytes.size + plan.kept.sumOf { it.size + 1 })
    writeKeepChosen({ ByteArrayInputStream(pushedBytes) }, plan, out)
    return out.toString(Charsets.UTF_8)
}

/** Minimal RFC 8259 UTF-8 byte scanner for streaming `photos.json` without building a DOM tree. */
private class JsonByteScanner(private val input: InputStream) {
    private val buf = ByteArray(65_536)
    private var bufPos = 0
    private var bufLen = 0
    private val strBuf = ByteArrayOutputStream(128)
    var pos: Long = 0L
        private set
    var capture: ByteArrayOutputStream? = null

    fun peek(): Int {
        if (bufPos >= bufLen) {
            bufLen = input.read(buf)
            bufPos = 0
            if (bufLen <= 0) return -1
        }
        return buf[bufPos].toInt() and 0xFF
    }

    fun nextByte(): Int {
        val b = peek()
        if (b < 0) return -1
        bufPos++
        pos++
        capture?.write(b)
        return b
    }

    fun skipWs() {
        while (true) {
            when (peek()) {
                ' '.code, '\t'.code, '\r'.code, '\n'.code -> nextByte()
                else -> return
            }
        }
    }

    fun expect(ch: Char) {
        skipWs()
        val b = nextByte()
        if (b != ch.code) throw IllegalArgumentException("Expected '$ch' at $pos, got $b")
    }

    fun expectEof() {
        skipWs()
        if (peek() != -1) throw IllegalArgumentException("Trailing content at $pos")
    }

    fun readString(): String {
        skipWs()
        if (nextByte() != '"'.code) throw IllegalArgumentException("Expected string at $pos")
        strBuf.reset()
        var escaped = false
        while (true) {
            val b = nextByte()
            if (b < 0x20) throw IllegalArgumentException("Unterminated or control byte in string at $pos")
            if (b == '"'.code) break
            if (b == '\\'.code) {
                escaped = true
                strBuf.write(b)
                val esc = nextByte()
                if (esc < 0) throw IllegalArgumentException("Unterminated escape at $pos")
                strBuf.write(esc)
            } else {
                strBuf.write(b)
            }
        }
        val raw = strBuf.toString(Charsets.UTF_8)
        return if (!escaped) raw else Store.json.decodeFromString<String>("\"$raw\"")
    }

    fun captureValue(out: ByteArrayOutputStream) {
        skipWs()
        out.reset()
        capture = out
        try {
            skipValue()
        } finally {
            capture = null
        }
    }

    fun scanPhotoSha(): String? {
        expect('{')
        skipWs()
        if (peek() == '}'.code) {
            nextByte()
            return null
        }
        var sha: String? = null
        while (true) {
            val key = readString()
            expect(':')
            skipWs()
            if (key == "sha256" && peek() == '"'.code) sha = readString() else skipValue()
            skipWs()
            when (peek()) {
                ','.code -> nextByte()
                '}'.code -> {
                    nextByte()
                    return sha
                }
                else -> throw IllegalArgumentException("Bad photo object at $pos")
            }
        }
    }

    fun skipValue() {
        skipWs()
        when (val c = peek()) {
            '{'.code -> skipObject()
            '['.code -> skipArray()
            '"'.code -> skipString()
            't'.code -> expectLiteral("true")
            'f'.code -> expectLiteral("false")
            'n'.code -> expectLiteral("null")
            '-'.code, in '0'.code..'9'.code -> skipNumber()
            else -> throw IllegalArgumentException("Unexpected byte $c at $pos")
        }
    }

    private fun skipObject() {
        expect('{')
        skipWs()
        if (peek() == '}'.code) {
            nextByte()
            return
        }
        while (true) {
            skipString()
            expect(':')
            skipValue()
            skipWs()
            when (peek()) {
                ','.code -> nextByte()
                '}'.code -> {
                    nextByte()
                    return
                }
                else -> throw IllegalArgumentException("Bad object at $pos")
            }
        }
    }

    private fun skipArray() {
        expect('[')
        skipWs()
        if (peek() == ']'.code) {
            nextByte()
            return
        }
        while (true) {
            skipValue()
            skipWs()
            when (peek()) {
                ','.code -> nextByte()
                ']'.code -> {
                    nextByte()
                    return
                }
                else -> throw IllegalArgumentException("Bad array at $pos")
            }
        }
    }

    private fun skipString() {
        skipWs()
        if (nextByte() != '"'.code) throw IllegalArgumentException("Expected string at $pos")
        while (true) {
            val b = nextByte()
            if (b < 0x20) throw IllegalArgumentException("Bad byte in string at $pos")
            if (b == '"'.code) return
            if (b == '\\'.code && nextByte() < 0) throw IllegalArgumentException("Unterminated escape at $pos")
        }
    }

    private fun expectLiteral(word: String) {
        for (ch in word) {
            if (nextByte() != ch.code) throw IllegalArgumentException("Expected $word at $pos")
        }
    }

    private fun skipNumber() {
        if (peek() == '-'.code) nextByte()
        if (peek() !in '0'.code..'9'.code) throw IllegalArgumentException("Bad number at $pos")
        while (peek() in '0'.code..'9'.code) nextByte()
        if (peek() == '.'.code) {
            nextByte()
            if (peek() !in '0'.code..'9'.code) throw IllegalArgumentException("Bad fraction at $pos")
            while (peek() in '0'.code..'9'.code) nextByte()
        }
        if (peek() == 'e'.code || peek() == 'E'.code) {
            nextByte()
            if (peek() == '+'.code || peek() == '-'.code) nextByte()
            if (peek() !in '0'.code..'9'.code) throw IllegalArgumentException("Bad exponent at $pos")
            while (peek() in '0'.code..'9'.code) nextByte()
        }
    }
}

/**
 * The zoom [photo] was taken at, when it is one of the app's own retakes: same phone, lens and frame, so that zoom
 * matches it, where the first retakes' EXIF has no field of view to match by. Known by its SHA-256, or, for retakes
 * saved before the app hashed them, by the same second and place.
 */
fun ownZoom(photo: Photo, retakes: List<Retake>): Float? =
    retakes.firstOrNull { it.sha256 == photo.sha256 }?.zoom ?: retakes.firstOrNull { retake ->
        val at = runCatching { OffsetDateTime.parse(retake.taken).toEpochSecond() }.getOrNull()
        val lat = retake.lat
        val lng = retake.lng
        retake.sha256 == null && at != null && lat != null && lng != null &&
            kotlin.math.abs(at - photo.epoch) <= 1 && Geo.meters(lat, lng, photo.gps.first, photo.gps.second) < OWN_METERS
    }?.zoom

/** A retake's fix and its photo's GPS are the same reading; this allows for rounding in the EXIF. */
private const val OWN_METERS = 5.0

/** Placement provenance for a photo in photos.json. */
object PlacedBy {
    /** Its own GPS fix. */
    const val FIX = "fix"
    /** A GPS track of his at the shutter: GPSLogger, Strava or Google's Timeline. */
    const val TRACK = "track"
    /** His retakes of it. */
    const val RETAKE = "retake"
    /** His Here mark. */
    const val HERE = "here"
    /** On his way between the fixes before and after a fix it took that was stale. */
    const val BETWEEN = "between"
    /** A historic photo's spot as research proposed it from its caption, not checked on site yet. */
    const val PROPOSED = "proposed"
}

/** What an old photo is, beside one of his own. */
object Kind {
    /** A curated archival or historic photo from a library or museum collection. */
    const val HISTORIC = "historic"
    /** A user-captured New spot already imported into the pushed library list. */
    const val NEW_SPOT = "new-spot"
}

/** The time of a historic photo whose holder gives no year: first of all, never shown. */
private val UNDATED: OffsetDateTime = OffsetDateTime.of(1, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)
private val UNDATED_EPOCH: Long = UNDATED.toEpochSecond()
private val UNDATED_YMD: Int = packYmd(1, 1, 1)

/** Packs a proleptic Gregorian calendar date into one monotonically ordered Int. */
internal fun packYmd(year: Int, month: Int, day: Int): Int = (year shl 9) or (month shl 5) or day

/** Howard Hinnant's civil-to-days formula: days since 1970-01-01, matching LocalDate.toEpochDay(). */
private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = (if (month <= 2) year - 1 else year).toLong()
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val doy = (153 * (month + (if (month > 2) -3 else 9)) + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146_097 + doe - 719_468
}

private fun digits(s: String, start: Int, count: Int): Int {
    var v = 0
    for (i in start until start + count) {
        val d = s[i] - '0'
        if (d !in 0..9) return -1
        v = v * 10 + d
    }
    return v
}

/** Zero-allocation fast path for RFC 3339 timestamps (`YYYY-MM-DDTHH:MM:SS(Z|±HH:MM)`), falling back to OffsetDateTime. */
private fun parseTakenYmd(taken: String): Int {
    if (taken.isEmpty()) return UNDATED_YMD
    if (taken.length >= 10 && taken[4] == '-' && taken[7] == '-') {
        val y = digits(taken, 0, 4)
        val m = digits(taken, 5, 2)
        val d = digits(taken, 8, 2)
        if (y >= 0 && m in 1..12 && d in 1..31) return packYmd(y, m, d)
    }
    val parsed = OffsetDateTime.parse(taken)
    return packYmd(parsed.year, parsed.monthValue, parsed.dayOfMonth)
}

private fun parseTakenEpoch(taken: String): Long {
    if (taken.isEmpty()) return UNDATED_EPOCH
    val n = taken.length
    if ((n == 20 || n == 25) && taken[4] == '-' && taken[7] == '-' && (taken[10] == 'T' || taken[10] == 't') &&
        taken[13] == ':' && taken[16] == ':'
    ) {
        val y = digits(taken, 0, 4)
        val m = digits(taken, 5, 2)
        val d = digits(taken, 8, 2)
        val hh = digits(taken, 11, 2)
        val mm = digits(taken, 14, 2)
        val ss = digits(taken, 17, 2)
        if (y >= 0 && m in 1..12 && d in 1..31 && hh in 0..23 && mm in 0..59 && ss in 0..59) {
            val offsetSec = when {
                n == 20 && (taken[19] == 'Z' || taken[19] == 'z') -> 0
                n == 25 && (taken[19] == '+' || taken[19] == '-') && taken[22] == ':' -> {
                    val oh = digits(taken, 20, 2)
                    val om = digits(taken, 23, 2)
                    if (oh in 0..18 && om in 0..59) {
                        val mag = oh * 3600 + om * 60
                        if (taken[19] == '-') -mag else mag
                    } else Int.MIN_VALUE
                }
                else -> Int.MIN_VALUE
            }
            if (offsetSec != Int.MIN_VALUE) {
                return daysFromCivil(y, m, d) * 86_400L + hh * 3600L + mm * 60L + ss - offsetSec
            }
        }
    }
    return OffsetDateTime.parse(taken).toEpochSecond()
}

/** One old photo: where its file is in B2, where and when it was taken, which way it looked and how wide. */
@Serializable
data class Photo(
    val sha256: String,
    @SerialName("b2_file_id") val fileId: String,
    /** Where it was taken, by [placedBy]: its GPS, or where a track, his retake, his Here mark or his way put it. */
    val lat: Double,
    val lng: Double,
    /** How far from [lat], [lng] it can have been taken, m; null for a fix whose time is unknown. */
    val radius: Int? = null,
    /** A [PlacedBy]. Older lists default to GPS placement. */
    @SerialName("by") @Serializable(with = PooledString::class) val placedBy: String = PlacedBy.FIX,
    /** Seconds from its GPS fix to the shutter, negative for a fix after it; null when unknown. */
    @SerialName("fix_age") val fixAge: Int? = null,
    /** Its own GPS, [lat, lng], where it is put elsewhere. */
    val recorded: List<Double>? = null,
    /** For [PlacedBy.BETWEEN], the way between the two fixes: [[lat, lng], [lat, lng]]. */
    val path: List<List<Double>>? = null,
    /**
     * Local time with its UTC offset. For a historic photo, the start of the date its
     * holder gives ("Circa 1945": 1945-01-01, at noon), and empty where that gives no year.
     */
    val taken: String,
    /** The camera's true compass bearing, degrees. */
    val bearing: Double? = null,
    /** The horizontal angle of view across the upright photo, degrees. */
    val fov: Double? = null,
    /** Upright. */
    val width: Int,
    val height: Int,
    @Serializable(with = PooledString::class) val camera: String? = null,
    val size: Long,
    /** Primary scene/subject category (e.g. "outdoors"); null until classified. */
    @Serializable(with = PooledString::class) val subject: String? = null,
    /** [Kind.HISTORIC] for a historic photo, [Kind.NEW_SPOT] for a new spot; null for one of his own. */
    @Serializable(with = PooledString::class) val kind: String? = null,
    /** A historic photo's title, as its holder gives it. */
    val title: String? = null,
    /** A historic photo's date, as its holder gives it: "1906", "Circa 1945", "1910–1934", "HABS survey". */
    val date: String? = null,
) {
    /** Its subject under Shows: [UNREAD] for one not read yet. */
    val shows: String get() = subject ?: UNREAD

    /** Its own GPS: [recorded] where it is put elsewhere. */
    val gps: Pair<Double, Double> get() = recorded?.takeIf { it.size == 2 }?.let { it[0] to it[1] } ?: (lat to lng)

    val historic: Boolean get() = kind == Kind.HISTORIC
    val newSpot: Boolean get() = kind == Kind.NEW_SPOT
    /** Whether [taken] gives a time; a historic photo's holder may give no year. */
    val dated: Boolean get() = taken.isNotEmpty()
    /** When it was taken as its facts say it: a historic photo's date as its holder gives it, no time of day. */
    val dateWords: String get() = date?.takeIf { it.isNotBlank() } ?: "Undated"

    // Packed calendar date and epoch seconds kept as primitives so 100k+ photos retain zero Lazy or OffsetDateTime objects.
    @Transient internal val ymd: Int = parseTakenYmd(taken)
    @Transient val epoch: Long = parseTakenEpoch(taken)

    val year: Int get() = ymd shr 9
    internal val monthValue: Int get() = (ymd shr 5) and 0xF
    internal val dayOfMonth: Int get() = ymd and 0x1F
    val day: LocalDate get() = LocalDate.of(year, monthValue, dayOfMonth)
    val takenAt: OffsetDateTime get() = if (dated) OffsetDateTime.parse(taken) else UNDATED
    val aspect: Float get() = width.toFloat() / height

    /** The sun where and when the photo was taken. */
    val sun: Sun.Moment get() = Sun.at(lat, lng, epoch)

    /** Landscape or square, retaken with the phone sideways; a portrait photo is retaken with it upright. */
    val landscape: Boolean get() = width >= height
}
