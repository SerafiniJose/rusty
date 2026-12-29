package dev.rusty.app

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class CustomClockStyleTest {

    /** In-memory prefs for the style strings. */
    private class FakePrefs : SharedPreferences {
        val map = HashMap<String, Any?>()
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(k: String, v: String?) = apply { map[k] = v }
            override fun remove(k: String) = apply { map.remove(k) }
            override fun apply() {}
            override fun commit() = true
            override fun putBoolean(k: String, v: Boolean) = this
            override fun putStringSet(k: String, v: MutableSet<String>?) = this
            override fun putInt(k: String, v: Int) = this
            override fun putLong(k: String, v: Long) = this
            override fun putFloat(k: String, v: Float) = this
            override fun clear() = this
        }
        override fun getAll() = map
        override fun getString(k: String, d: String?) = map[k] as? String ?: d
        override fun getBoolean(k: String, d: Boolean) = d
        override fun getStringSet(k: String, d: MutableSet<String>?) = d
        override fun getInt(k: String, d: Int) = d
        override fun getLong(k: String, d: Long) = d
        override fun getFloat(k: String, d: Float) = d
        override fun contains(k: String) = map.containsKey(k)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private val valid = CustomClockStyles.TEMPLATE.toJson()

    private fun rejects(json: String, messagePart: String) {
        try {
            CustomClockStyles.parse(json)
            fail("accepted: $json")
        } catch (e: ClockStyleException) {
            assertTrue("'${e.message}' lacks '$messagePart'", e.message!!.contains(messagePart))
        }
    }

    // ---- Model / round trip -------------------------------------------------------------------

    @Test fun templateRoundTrips() {
        assertEquals(CustomClockStyles.TEMPLATE, CustomClockStyles.parse(valid))
    }

    @Test fun documentedExampleIsValid() {
        // Unit tests run from the app/ module directory.
        val example = File("../docs/clock-styles/amber-night.json").readText()
        val style = CustomClockStyles.parse(example)
        assertEquals("Amber Night", style.name)
        assertEquals(0xFFF2A541.toInt(), style.accent)
        assertFalse(style.isLight)
        // The page people copy from must show the same file.
        assertTrue(File("../docs/clock-styles.md").readText().contains(example.trim()))
    }

    @Test fun lightFieldIsDetected() {
        val paper = valid.replace("#F3EEE7", "#1B1815").replace("#B7B1AA", "#5F574E")
            .replace("#101D30", "#F4EFE6").replace("#05080E", "#E5DCCD").replace("#1DB954", "#0B6B2C")
        assertTrue(CustomClockStyles.parse(paper).isLight)
    }

    /** A mid-tone field with dark text needs the white scrim: a black one would hide the text. */
    @Test fun darkTextOnAMidToneFieldIsLight() {
        val midTone = valid.replace("#F3EEE7", "#000000").replace("#B7B1AA", "#101010").replace("#1DB954", "#101010")
            .replace("#101D30", "#8A8A8A").replace("#05080E", "#8A8A8A")
        assertTrue(CustomClockStyles.parse(midTone).isLight)
    }

    @Test fun lowercaseHexAndSurroundingWhitespaceAccepted() {
        assertEquals(CustomClockStyles.TEMPLATE, CustomClockStyles.parse("\n  " + valid.replace("#1DB954", "#1db954") + "  \n"))
    }

    // ---- Rejections ---------------------------------------------------------------------------

    @Test fun rejectsNonJson() = rejects("not a style", "JSON")
    @Test fun rejectsTruncatedJson() = rejects(valid.dropLast(3), "JSON")
    @Test fun rejectsArray() = rejects("[$valid]", "object")
    @Test fun rejectsTrailingText() = rejects("$valid {}", "after")
    @Test fun rejectsWrongFormat() = rejects(valid.replace("rusty-clock-style", "rusty-theme"), "format")
    @Test fun rejectsUnknownVersion() = rejects(valid.replace("\"version\": 1", "\"version\": 2"), "Unsupported version: 2")
    @Test fun rejectsStringVersion() = rejects(valid.replace("\"version\": 1", "\"version\": \"1\""), "Unsupported")
    @Test fun rejectsFractionalVersion() = rejects(valid.replace("\"version\": 1", "\"version\": 1.5"), "Unsupported")
    @Test fun rejectsUnknownTopKey() = rejects(valid.replace("\"name\"", "\"script\": \"x\", \"name\""), "Unknown key in the clock style: \"script\"")
    @Test fun rejectsUnknownColorKey() = rejects(valid.replace("\"text\":", "\"link\": \"#FFFFFF\", \"text\":"), "Unknown key in colors")
    @Test fun rejectsUnknownTypographyKey() = rejects(valid.replace("\"display\":", "\"url\": \"http://x\", \"display\":"), "Unknown key in typography")
    @Test fun rejectsMissingColor() = rejects(valid.replace("\"accent\": \"#1DB954\"", "\"accent2\": \"#1DB954\""), "accent")
    @Test fun rejectsShortHex() = rejects(valid.replace("#1DB954", "#1DB"), "colors.accent must be #RRGGBB")
    @Test fun rejectsAlphaHex() = rejects(valid.replace("#1DB954", "#801DB954"), "colors.accent must be #RRGGBB")
    @Test fun rejectsNamedColor() = rejects(valid.replace("\"#1DB954\"", "\"green\""), "#RRGGBB")
    @Test fun rejectsNumericColor() = rejects(valid.replace("\"#1DB954\"", "1947988"), "#RRGGBB")
    @Test fun rejectsFontOutsideWhitelist() = rejects(valid.replace("bricolage_regular", "../../sdcard/evil.ttf"), "typography.display")
    @Test fun rejectsEmptyName() = rejects(valid.replace("My style", "   "), "name")
    @Test fun rejectsLongName() = rejects(valid.replace("My style", "x".repeat(41)), "name")
    @Test fun rejectsControlCharInName() = rejects(valid.replace("My style", "My\\u0007theme"), "name")
    @Test fun rejectsLowTextContrast() = rejects(valid.replace("#F3EEE7", "#202A3A"), "colors.text contrast")
    @Test fun rejectsLowMutedContrast() = rejects(valid.replace("#B7B1AA", "#2A3442"), "colors.textMuted contrast")
    @Test fun rejectsLowAccentContrast() = rejects(valid.replace("#1DB954", "#14213A"), "colors.accent contrast")

    @Test fun rejectsOversizedText() {
        val padded = valid.replace("{", "{" + " ".repeat(CustomClockStyles.MAX_BYTES))
        rejects(padded, "too large")
    }

    // ---- Bounded file read --------------------------------------------------------------------

    @Test fun readsAFileAtTheLimit() {
        val bytes = ByteArray(CustomClockStyles.MAX_BYTES) { ' '.code.toByte() }
        assertEquals(CustomClockStyles.MAX_BYTES, CustomClockStyles.readBounded(ByteArrayInputStream(bytes)).length)
    }

    @Test fun refusesAFileOverTheLimit() {
        val bytes = ByteArray(CustomClockStyles.MAX_BYTES + 1) { ' '.code.toByte() }
        try {
            CustomClockStyles.readBounded(ByteArrayInputStream(bytes))
            fail("read an oversized file")
        } catch (e: ClockStyleException) {
            assertTrue(e.message!!.contains("too large"))
        }
    }

    @Test fun refusesMalformedUtf8() {
        try {
            CustomClockStyles.readBounded(ByteArrayInputStream(byteArrayOf(0x7B, 0xC3.toByte(), 0x28, 0x7D)))
            fail("decoded malformed UTF-8")
        } catch (e: ClockStyleException) {
            assertTrue(e.message!!.contains("UTF-8"))
        }
    }

    @Test fun stripsUtf8Bom() {
        val withBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + valid.toByteArray()
        assertEquals(CustomClockStyles.TEMPLATE, CustomClockStyles.parse(CustomClockStyles.readBounded(ByteArrayInputStream(withBom))))
    }

    // ---- Persistence: one added style, and one record of which style is in use -----------------

    private val amber = CustomClockStyles.parse(File("../docs/clock-styles/amber-night.json").readText())
    private fun FakePrefs.key(theme: ScreensaverThemeId = ScreensaverThemeId.CLOCK) = ClockAppearance.styleKey(this, theme)

    @Test fun nothingAddedMeansTheBuiltInDefault() {
        val prefs = FakePrefs()
        assertNull(CustomClockStyles.saved(prefs))
        assertNull(CustomClockStyles.active(prefs))
        assertEquals("AMBIENT", prefs.key())
    }

    @Test fun addingAStyleUsesIt() {
        val prefs = FakePrefs()
        CustomClockStyles.add(prefs, amber)
        assertEquals(amber, CustomClockStyles.active(prefs))
        assertEquals(CustomClockStyles.SELECTED, prefs.key())
    }

    @Test fun addingAnotherReplacesTheFirst() {
        val prefs = FakePrefs()
        CustomClockStyles.add(prefs, amber)
        CustomClockStyles.add(prefs, CustomClockStyles.TEMPLATE)
        assertEquals(CustomClockStyles.TEMPLATE, CustomClockStyles.active(prefs))
    }

    @Test fun pickingABuiltInStyleKeepsTheAddedOneForLater() {
        val prefs = FakePrefs()
        CustomClockStyles.add(prefs, amber)
        prefs.map[ClockAppearance.KEY_BACKDROP] = ClockBackdrop.EMBER.prefValue
        assertNull(CustomClockStyles.active(prefs))
        assertEquals("EMBER", prefs.key())
        assertEquals(amber, CustomClockStyles.saved(prefs))
        prefs.map[ClockAppearance.KEY_BACKDROP] = CustomClockStyles.SELECTED
        assertEquals(amber, CustomClockStyles.active(prefs))
    }

    @Test fun oledWinsOverAnAddedStyle() {
        val prefs = FakePrefs()
        CustomClockStyles.add(prefs, amber)
        assertEquals("OLED", prefs.key(ScreensaverThemeId.OLED))
    }

    @Test fun damagedStoredStyleFallsBackToAmbient() {
        val prefs = FakePrefs()
        CustomClockStyles.add(prefs, amber)
        prefs.map[CustomClockStyles.KEY_SAVED] = "{"
        assertNull(CustomClockStyles.active(prefs))
        assertEquals("AMBIENT", prefs.key())
        assertEquals(ClockBackdrop.AMBIENT, ClockAppearance.backdrop(prefs))
    }

    @Test fun contrastMatchesWcagReference() {
        assertEquals(21.0, CustomClockStyles.contrast(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), 0.01)
        assertEquals(1.0, CustomClockStyles.contrast(0xFF777777.toInt(), 0xFF777777.toInt()), 0.001)
    }
}
