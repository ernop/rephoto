package local.rephoto

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JournalTest {
    @Test
    fun formatsValidCompactJsonAndSkipsNullsAndNonFinite() {
        val line = Journal.formatEvent(
            "camera.open",
            "sha" to "ab12cd34ef56",
            "dist_m" to Journal.round1(12.36),
            "omitted" to null,
            "bad_d" to Double.NaN,
            "bad_f" to Float.POSITIVE_INFINITY,
            "locked" to true,
            "shows" to listOf("outdoors", "nature"),
            "title" to "St. \"Matthew's\"\nLine\\2",
            "whole" to 5.0,
        )
        assertTrue(line.startsWith("camera.open {"))
        val json = Store.json.parseToJsonElement(line.substringAfter(' ')).jsonObject
        assertEquals("ab12cd34ef56", json.getValue("sha").jsonPrimitive.content)
        assertEquals("12.4", json.getValue("dist_m").jsonPrimitive.content)
        assertFalse("omitted" in json)
        assertFalse("bad_d" in json)
        assertFalse("bad_f" in json)
        assertTrue(json.getValue("locked").jsonPrimitive.boolean)
        assertEquals(listOf("outdoors", "nature"), json.getValue("shows").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("St. \"Matthew's\"\nLine\\2", json.getValue("title").jsonPrimitive.content)
        assertEquals(5, json.getValue("whole").jsonPrimitive.int)
    }
}
