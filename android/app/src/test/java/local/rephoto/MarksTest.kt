package local.rephoto

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** Tests timestamp-ordered mark merging between phone and inbox marks.json. */
class MarksTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val at = 1_793_000_000_000L

    @Test
    fun theLaterAnswerWinsAndOneNeverGivenLoses() {
        assertEquals(false to at + 1, later(true to at, false to at + 1))
        assertEquals(true to at + 1, later(true to at + 1, false to at))
        assertEquals(true to at, later(false to null, true to at))
        assertEquals(true to at, later(true to at, false to null))
    }

    @Test
    fun atTheSameMillisecondYesWinsOnEitherSide() {
        assertEquals(true to at, later(false to at, true to at))
        assertEquals(true to at, later(true to at, false to at))
    }

    @Test
    fun eachQuestionMergesApart() {
        val ours = mapOf(a to Mark(favorite = true, favoriteAt = at))
        val theirs = mapOf(
            a to Mark(favorite = false, favoriteAt = at - 1, skipped = true, skippedAt = at + 5),
            b to Mark(favorite = true, favoriteAt = at),
        )
        assertEquals(
            mapOf(a to Mark(true, at, true, at + 5), b to Mark(favorite = true, favoriteAt = at)),
            mergeMarks(ours, theirs),
        )
    }

    @Test
    fun aSkipTakenBackLaterOnTheWebIsTakenBackHere() {
        val ours = mapOf(a to Mark(skipped = true, skippedAt = at))
        assertEquals(mapOf(a to Mark(skipped = false, skippedAt = at + 1000)), mergeMarks(ours, mapOf(a to Mark(skippedAt = at + 1000))))
    }

    @Test
    fun marksAlreadyHereAndPhotosNeverAnsweredChangeNothing() {
        val ours = mapOf(a to Mark(skipped = true, skippedAt = at))
        assertEquals(ours, mergeMarks(ours, ours + (b to Mark())))
        assertSame(ours.getValue(a), mergeMarks(ours, emptyMap()).getValue(a))
    }

    @Test
    fun theFilesBeforeDecision45GiveEachAnswerWhenItsFileLastChanged() {
        val marks = marksBefore(mapOf(a to "skip", b to "other"), at, setOf(a, b), at + 7)
        assertEquals(
            mapOf(a to Mark(true, at + 7, true, at), b to Mark(favorite = true, favoriteAt = at + 7)),
            marks,
        )
        assertEquals(emptyMap<String, Mark>(), marksBefore(emptyMap(), 0, emptySet(), 0))
    }

    @Test
    fun theListsMarksAreRead() {
        val text = """{"made": "m", "tiles": "t", "b2_user_agent": "u", "photos": [],
            "marks": {"$a": {"favorite": true, "favorite_at": $at, "skipped": false, "skipped_at": null}}}"""
        val expected = mapOf(a to Mark(favorite = true, favoriteAt = at))
        assertEquals(expected, Store.json.decodeFromString<Listing>(text).marks)
        assertEquals(expected, marksOf(text))
        assertEquals(emptyMap<String, Mark>(), marksOf("""{"photos": []}"""))
        assertEquals(emptyMap<String, Mark>(), marksOf("not json"))
    }

    @Test
    fun serializesEveryMarkFieldConsistently() {
        val text = Store.marksJson.encodeToString<Map<String, Mark>>(mapOf(a to Mark(skipped = true, skippedAt = at)))
        assertEquals("""{"$a":{"favorite":false,"favorite_at":null,"skipped":true,"skipped_at":$at}}""", text)
        assertEquals(mapOf(a to Mark(skipped = true, skippedAt = at)), Store.json.decodeFromString<Map<String, Mark>>(text))
    }
}
