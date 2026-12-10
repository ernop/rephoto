package local.rephoto

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** His walk on the map: which fixes make steps, where the line breaks, and how it fades. */
class TrailTest {
    private val start = 1_762_290_000_000L

    /** A step [north] metres north of the first, [seconds] after it. */
    private fun step(north: Double, seconds: Long) = Trail.point(37.0 + north / 111_195.0, -122.0, start + seconds * 1000)

    private fun walk(vararg steps: TrailPoint) = steps.fold(emptyList<TrailPoint>()) { kept, step -> Trail.add(kept, step) }

    /** The line's stretches at [now]: each one's points' times, and its opacity. */
    private fun stretches(trail: List<TrailPoint>, now: Long): List<Pair<List<Double>, Double>> {
        val features = Json.parseToJsonElement(Trail.geoJson(trail, now)).jsonObject["features"]!!.jsonArray
        return features.map { feature ->
            val coordinates = feature.jsonObject["geometry"]!!.jsonObject["coordinates"]!!.jsonArray
            val norths = coordinates.map { (it.jsonArray[1].jsonPrimitive.double - 37.0) * 111_195.0 }
            norths to feature.jsonObject["properties"]!!.jsonObject["o"]!!.jsonPrimitive.double
        }
    }

    @Test
    fun aFixWithinFiveMetresOfTheLastStepAddsNothing() {
        val trail = walk(step(0.0, 0), step(10.0, 7))
        assertSame(trail, Trail.add(trail, step(13.0, 9)))
        assertEquals(3, Trail.add(trail, step(16.0, 11)).size)
    }

    @Test
    fun theLineBreaksOnlyAfterAGapOfTimeAndDistanceBoth() {
        val trail = walk(step(0.0, 0), step(10.0, 7), step(30.0, 25), step(36.0, 300), step(400.0, 330), step(500.0, 600))
        assertEquals(listOf(false, false, false, false, false, true), trail.map { it.gap })
    }

    @Test
    fun stepsOlderThanAnHourAreDropped() {
        val trail = walk(step(0.0, 0), step(10.0, 60), step(20.0, 120))
        assertEquals(trail.drop(1), Trail.recent(trail, start + 3_660_000))
        assertSame(trail, Trail.recent(trail, start + 3_600_000))
        assertTrue(Trail.recent(trail, start + 4_000_000).isEmpty())
    }

    @Test
    fun theNewestIsStrongestAndAnHourOldIsGone() {
        assertEquals(Trail.STRONGEST, Trail.strength(0), 1e-9)
        assertEquals(Trail.STRONGEST / 2, Trail.strength(Trail.KEEP_MS / 2), 1e-9)
        assertEquals(0.0, Trail.strength(Trail.KEEP_MS), 1e-9)
        assertEquals(0.0, Trail.strength(Trail.KEEP_MS * 2), 1e-9)
    }

    @Test
    fun eachMinuteIsAStretchJoinedToTheNextAndFainterTheOlder() {
        // Ten metres every 20 seconds for three minutes, seen at the last step: the first step, alone in its minute,
        // begins the next minute's stretch.
        val trail = walk(*Array(10) { step(it * 10.0, it * 20L) })
        val lines = stretches(trail, start + 180_000)
        assertEquals(3, lines.size)
        lines.zipWithNext { older, newer ->
            assertEquals(older.first.last(), newer.first.first(), 0.01)
            assertTrue(older.second < newer.second)
        }
        assertEquals(Trail.strength(30_000), lines.last().second, 0.001)
        assertEquals(listOf(0.0, 90.0), listOf(lines.first().first.first(), lines.last().first.last()).map { Math.round(it).toDouble() })
    }

    @Test
    fun noLineCrossesAGapNorDrawsWhatIsOverAnHourOld() {
        val trail = walk(step(0.0, 0), step(10.0, 10), step(20.0, 20), step(400.0, 600), step(410.0, 610))
        val lines = stretches(trail, start + 620_000)
        assertEquals(2, lines.size)
        assertTrue(lines.none { line -> line.first.any { it < 100 } && line.first.any { it > 100 } })
        assertEquals(listOf(400.0, 410.0), stretches(trail, start + 3_625_000).single().first.map { Math.round(it).toDouble() })
        assertEquals("""{"type":"FeatureCollection","features":[]}""", Trail.geoJson(walk(step(0.0, 0)), start))
    }

    @Test
    fun aSavedWalkReadsBackAndAJoinedStepSavesNoGap() {
        val trail = walk(step(0.0, 0), step(10.0, 10), step(400.0, 600))
        val text = Store.json.encodeToString(trail)
        assertEquals(1, Regex("\"gap\"").findAll(text).count())
        assertEquals(trail, Store.json.decodeFromString<List<TrailPoint>>(text))
    }
}
