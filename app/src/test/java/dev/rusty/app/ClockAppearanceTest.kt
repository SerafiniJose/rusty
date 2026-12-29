package dev.rusty.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockAppearanceTest {

    @Test fun `unknown backdrop falls back to ambient`() {
        assertEquals(ClockBackdrop.AMBIENT, ClockBackdrop.fromPrefValue(null))
        assertEquals(ClockBackdrop.AMBIENT, ClockBackdrop.fromPrefValue("bogus"))
    }

    @Test fun `backdrops round-trip through their pref value`() {
        for (backdrop in ClockBackdrop.values()) {
            assertEquals(backdrop, ClockBackdrop.fromPrefValue(backdrop.prefValue))
        }
    }

    @Test fun `paper is the only light backdrop`() {
        assertTrue(ClockBackdrop.PAPER.isLight)
        for (backdrop in ClockBackdrop.values().filter { it != ClockBackdrop.PAPER }) {
            assertFalse(backdrop.isLight)
        }
    }

    @Test fun `snowfall moves only when idle on a lit screen`() {
        assertTrue(ClockAppearance.snowfallMoves(VisualState.IDLE, dlnaPlaying = false, screenDark = false))
        assertFalse(ClockAppearance.snowfallMoves(VisualState.ACTIVE, dlnaPlaying = false, screenDark = false))
        assertFalse(ClockAppearance.snowfallMoves(VisualState.IDLE, dlnaPlaying = true, screenDark = false))
        assertFalse(ClockAppearance.snowfallMoves(VisualState.IDLE, dlnaPlaying = false, screenDark = true))
    }

    @Test fun `scrim snaps to the persisted five percent steps and clamps`() {
        assertEquals(0, ClockAppearance.snapScrimPercent(-20))
        assertEquals(40, ClockAppearance.snapScrimPercent(42))
        assertEquals(80, ClockAppearance.snapScrimPercent(100))
    }

    @Test fun `oled is presented as a clock style but keeps its own ids`() {
        assertEquals(ScreensaverThemeId.CLOCK, ClockAppearance.pickerTheme(ScreensaverThemeId.CLOCK))
        assertEquals(ScreensaverThemeId.CLOCK, ClockAppearance.pickerTheme(ScreensaverThemeId.OLED))
        assertEquals(ScreensaverThemeId.CANVAS, ClockAppearance.pickerTheme(ScreensaverThemeId.CANVAS))
        assertEquals(ScreensaverThemeId.SLIDESHOW, ClockAppearance.pickerTheme(ScreensaverThemeId.SLIDESHOW))
        // Contract unchanged: the stored pref value and the remote wire id for OLED.
        assertEquals("OLED", ScreensaverThemeId.OLED.prefValue)
        assertEquals("oled", ControlLockscreenThemes.wire(ScreensaverThemeId.OLED))
    }

    @Test fun `clock styles show for clock and oled only`() {
        assertTrue(ClockAppearance.showsClockStyles(ScreensaverThemeId.CLOCK))
        assertTrue(ClockAppearance.showsClockStyles(ScreensaverThemeId.OLED))
        assertFalse(ClockAppearance.showsClockStyles(ScreensaverThemeId.CANVAS))
        assertFalse(ClockAppearance.showsClockStyles(ScreensaverThemeId.SLIDESHOW))
    }

    @Test fun `scrim shows for clock and canvas only`() {
        assertTrue(ClockAppearance.showsScrim(ScreensaverThemeId.CLOCK))
        assertFalse(ClockAppearance.showsScrim(ScreensaverThemeId.OLED))
        assertTrue(ClockAppearance.showsScrim(ScreensaverThemeId.CANVAS))
        assertFalse(ClockAppearance.showsScrim(ScreensaverThemeId.SLIDESHOW))
    }
}
