package local.rephoto

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class NoteTest {
    @Test
    fun readsRetakesSavedBeforeNotes() {
        val text = """
            [{"id": "IMG_20261023_193440192", "old": "a967960f15e6", "uri": "content://media/external/images/media/1",
              "taken": "2026-10-23T19:34:39.781-07:00", "zoom": 0.5, "heading": 207.78, "lat": 37.37, "lng": -122.07,
              "align": {"matches": 68, "inliers": 8, "coverage": 0.9, "k1": 0.0, "good": false}}]
        """.trimIndent()
        val retake = Store.json.decodeFromString<List<Retake>>(text).single()
        assertFalse(retake.noted)
        assertNull(retake.sha256)
    }

    @Test
    fun serializesAllRetakeNoteFields() {
        val retake = Retake(
            id = "IMG_20261024_120000000", old = "a".repeat(64), uri = "content://media/external/images/media/2",
            taken = "2026-10-24T12:00:00-07:00", zoom = 1.5f, heading = 90.25, lat = 37.5, lng = -122.25, sha256 = "b".repeat(64),
        )
        val fields = Store.json.parseToJsonElement(Store.json.encodeToString(Note.of(retake))).jsonObject
        assertEquals("IMG_20261024_120000000.jpg", fields.getValue("retake").jsonPrimitive.content)
        assertEquals("a".repeat(64), fields.getValue("old").jsonPrimitive.content)
        assertEquals("b".repeat(64), fields.getValue("sha256").jsonPrimitive.content)
        assertEquals("2026-10-24T12:00:00-07:00", fields.getValue("taken").jsonPrimitive.content)
        assertEquals("90.25", fields.getValue("heading").jsonPrimitive.content)
        assertEquals(setOf("retake", "sha256", "old", "taken", "zoom", "heading", "lat", "lng"), fields.keys)
    }

    @Test
    fun notesWhatThePositionHintHadFound() {
        val standing = Standing(0.2349, -0.181, 0.052, 1.0, -0.5, 0.2, 0.61234, 0.41, true, 1_000L, 900.0, 3650)
        val retake = Retake(
            id = "IMG_1", old = "c".repeat(64), uri = "u", taken = "2026-10-23T19:29:02-07:00", zoom = 1f,
            stand = StandNote.of(standing, 1_700L),
        )
        val stand = Store.json.parseToJsonElement(Store.json.encodeToString(Note.of(retake))).jsonObject.getValue("stand").jsonObject
        assertEquals(
            mapOf("right" to "0.23", "up" to "-0.18", "ahead" to "0.05", "score" to "0.612", "rival" to "0.41", "sure" to "true", "age" to "700"),
            stand.mapValues { it.value.jsonPrimitive.content },
        )
    }

    @Test
    fun bringsBackTheRetakesItForgotButNotHisNotAMatches() {
        val kept = Retake("IMG_20261024_120000000", "a9", "content://1", "2026-10-24T12:00:00-07:00", 1f, noted = true)
        val stand = StandNote(0.23, -0.18, 0.05, 0.612, 0.41, true, 700)
        val dismissed = Note(
            retake = "IMG_20261023_193440192.jpg", sha256 = "f".repeat(64), old = "a9", taken = "2026-10-23T19:34:39.781-07:00",
            zoom = 0.5f, heading = 207.78, lat = 37.37, lng = -122.07, stand = stand,
        )
        val notAMatch = Note(retake = "IMG_20261023_192903274.jpg", old = "a9", taken = "2026-10-23T19:29:03-07:00", zoom = 1f)
        val deletedFromDcim = Note(retake = "IMG_20261025_100000000.jpg", old = "b7", taken = "2026-10-25T10:00:00-07:00", zoom = 1f)
        val photos = mapOf(
            "IMG_20261024_120000000.jpg" to "content://1",
            "IMG_20261023_193440192.jpg" to "content://2",
            "IMG_20261023_192903274.jpg" to "content://3",
        )
        val lost = lostRetakes(
            listOf(Note.of(kept), dismissed, notAMatch, deletedFromDcim, dismissed), photos, listOf(kept),
            listOf(listOf("a9", "IMG_20261023_192903274.jpg")),
        )
        val back = Retake(
            id = "IMG_20261023_193440192", old = "a9", uri = "content://2", taken = "2026-10-23T19:34:39.781-07:00", zoom = 0.5f,
            heading = 207.78, lat = 37.37, lng = -122.07, sha256 = "f".repeat(64), noted = true, stand = stand,
        )
        assertEquals(listOf(back), lost)
        assertNull(lost.single().align)
        assertEquals(listOf(back, kept), oldestFirst(listOf(kept) + lost))
        assertEquals(emptyList<Retake>(), lostRetakes(listOf(Note.of(kept)), photos, listOf(kept), emptyList()))
    }

    @Test
    fun ordersRetakesByTheInstantAcrossTheClockChange() {
        val before = Retake("IMG_20261101_014500000", "a9", "u", "2026-11-01T01:45:00-07:00", 1f)
        val after = Retake("IMG_20261101_013000000", "a9", "u", "2026-11-01T01:30:00-08:00", 1f)
        assertEquals(listOf(before, after), oldestFirst(listOf(after, before)))
    }

    @Test
    fun leavesOutWhatTheRetakeLacks() {
        val retake = Retake(id = "IMG_1", old = "c".repeat(64), uri = "u", taken = "2026-10-23T19:29:02-07:00", zoom = 1f)
        val fields = Store.json.parseToJsonElement(Store.json.encodeToString(Note.of(retake))).jsonObject
        assertEquals(setOf("retake", "old", "taken", "zoom"), fields.keys)
    }
}
