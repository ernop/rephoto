package local.rephoto

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Test

/** settings.json from one version to the next: the panes he chose come back. */
class SettingsTest {
    @Test
    fun aFileFromBeforeThePanesShowsBothAndKeepsTheFilters() {
        val saved = Store.json.decodeFromString<Settings>("""{"min_years":3,"light":"DAY_NIGHT","shows":["outdoor"]}""")
        assertEquals(Panes.BOTH, saved.panes)
        assertEquals(Settings(minYears = 3, light = Light.DAY_NIGHT, shows = listOf("outdoor")), saved)
    }

    @Test
    fun eachChoiceOfPanesComesBack() {
        Panes.entries.forEach { panes ->
            val text = Store.json.encodeToString(Settings(minYears = 2, panes = panes))
            assertEquals(Settings(minYears = 2, panes = panes), Store.json.decodeFromString<Settings>(text))
        }
    }

    @Test
    fun eachChoiceOfAutoShutterComesBackAndDefaultsOff() {
        val legacy = Store.json.decodeFromString<Settings>("""{"min_years":1,"panes":"MAP"}""")
        assertEquals(AutoShutter.OFF, legacy.autoShutter)
        AutoShutter.entries.forEach { mode ->
            val text = Store.json.encodeToString(Settings(autoShutter = mode))
            assertEquals(Settings(autoShutter = mode), Store.json.decodeFromString<Settings>(text))
        }
    }
}
