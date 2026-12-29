package dev.rusty.app

import android.content.SharedPreferences

/**
 * Backdrop choices for the clock screensaver. They exist for one reason: the large thin clock
 * needs a predictable field behind it. The ambient mesh is the original look, but on some panels
 * its moving blooms sit right under the numerals; the flat choices trade that motion for a
 * quieter, higher-contrast field (and [PAPER] flips the face to dark ink). [SNOWFALL] is a looping
 * video, dark enough above its treeline to carry the clock there.
 *
 * Declaration order is the settings-selector order.
 */
enum class ClockBackdrop {
    AMBIENT, MIDNIGHT, SLATE, EMBER, PAPER, SNOWFALL;

    val prefValue: String get() = name

    /** Light backdrops need dark ink; everything else keeps the app's warm off-white ink. */
    val isLight: Boolean get() = this == PAPER

    companion object {
        fun fromPrefValue(value: String?): ClockBackdrop =
            values().firstOrNull { it.name == value } ?: AMBIENT
    }
}

/**
 * Reads the clock face's appearance prefs. Kept separate from [ClockTheme] so the settings binder
 * and the 1 Hz screensaver tick agree on defaults and clamping without sharing a view.
 */
object ClockAppearance {
    const val KEY_BACKDROP = "clock_backdrop"
    const val KEY_SCRIM_PERCENT = "clock_scrim_percent"

    /** Enough darkening to lift the clock off a busy mesh without hiding the backdrop. */
    const val DEFAULT_SCRIM_PERCENT = 40

    const val MIN_SCRIM_PERCENT = 0
    const val MAX_SCRIM_PERCENT = 80
    const val SCRIM_STEP = 5

    fun backdrop(prefs: SharedPreferences): ClockBackdrop =
        ClockBackdrop.fromPrefValue(prefs.getString(KEY_BACKDROP, null))

    fun scrimPercent(prefs: SharedPreferences): Int =
        prefs.getInt(KEY_SCRIM_PERCENT, DEFAULT_SCRIM_PERCENT)
            .coerceIn(MIN_SCRIM_PERCENT, MAX_SCRIM_PERCENT)

    /** Snowfall moves only while no music is on and the panel is lit: decoding video beside the
     *  music risks its audio on a two-core device, and behind a dark panel nobody sees it. */
    fun snowfallMoves(visual: VisualState, dlnaPlaying: Boolean, screenDark: Boolean): Boolean =
        visual == VisualState.IDLE && !dlnaPlaying && !screenDark

    /** Quantises an arbitrary slider position to the persisted 5% steps. */
    fun snapScrimPercent(percent: Int): Int {
        val clamped = percent.coerceIn(MIN_SCRIM_PERCENT, MAX_SCRIM_PERCENT)
        return (clamped / SCRIM_STEP) * SCRIM_STEP
    }

    /** The one checked entry in the Clock style list: "OLED", [CustomClockStyles.SELECTED] or a
     *  [ClockBackdrop.prefValue]. */
    fun styleKey(prefs: SharedPreferences, theme: ScreensaverThemeId): String = when {
        theme == ScreensaverThemeId.OLED -> theme.prefValue
        CustomClockStyles.active(prefs) != null -> CustomClockStyles.SELECTED
        else -> backdrop(prefs).prefValue
    }

    /** The theme the picker shows: OLED is listed under Clock; its stored/wire id stays "OLED"/"oled". */
    fun pickerTheme(id: ScreensaverThemeId): ScreensaverThemeId =
        if (id == ScreensaverThemeId.OLED) ScreensaverThemeId.CLOCK else id

    /** True for the themes that show the Clock-style row (the backdrops + OLED). */
    fun showsClockStyles(id: ScreensaverThemeId): Boolean =
        id == ScreensaverThemeId.CLOCK || id == ScreensaverThemeId.OLED

    /** The scrim is read by ClockTheme AND CanvasTheme — never by OledTheme. */
    fun showsScrim(id: ScreensaverThemeId): Boolean =
        id == ScreensaverThemeId.CLOCK || id == ScreensaverThemeId.CANVAS
}
