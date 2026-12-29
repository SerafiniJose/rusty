package dev.rusty.app

import android.content.SharedPreferences

/**
 * The Now Playing cover size choice. [SMALL] is the 2.9 layout (height percent, no margins),
 * [LARGE] is the 2.8.2 layout (spread with 56dp/8dp margins); [MEDIUM] sits between them.
 */
enum class CoverSize {
    SMALL, MEDIUM, LARGE;

    val prefValue: String get() = name

    companion object {
        fun fromPrefValue(value: String?): CoverSize =
            values().firstOrNull { it.name == value } ?: SMALL
    }
}

/**
 * Reads/writes the cover-size pref and turns a size + content box into the cover card's
 * ConstraintLayout numbers. Pure math (no views) so CoverSizeTest can pin the layout values.
 */
object CoverSizeSettings {
    const val KEY = "now_playing_cover_size"

    // SMALL = the 2.9 layout (height percent, no margins); LARGE = the 2.8.2 layout (56dp/8dp margins).
    const val SMALL_PERCENT = 0.52f
    /** Midway between the SMALL and LARGE covers on the reference panel (Echo Show 8). */
    const val MEDIUM_PERCENT = 0.70f
    const val LARGE_MARGIN_TOP_DP = 56
    const val LARGE_MARGIN_BOTTOM_DP = 8
    /** The info column's own margins (40dp start + 24dp end) — the width [fit] must keep free. */
    const val INFO_MARGINS_DP = 64

    fun get(prefs: SharedPreferences): CoverSize =
        CoverSize.fromPrefValue(prefs.getString(KEY, null))

    fun set(prefs: SharedPreferences, size: CoverSize) {
        prefs.edit().putString(KEY, size.prefValue).apply()
    }

    /** Cover side in px as ConstraintLayout will lay it out for [size] in a content area of [contentHeightPx]. */
    fun sidePx(size: CoverSize, contentHeightPx: Int, density: Float): Int = when (size) {
        CoverSize.SMALL -> (SMALL_PERCENT * contentHeightPx).toInt()
        CoverSize.MEDIUM -> (MEDIUM_PERCENT * contentHeightPx).toInt()
        // Spread with the two margins: the card takes the whole content height minus them.
        CoverSize.LARGE -> (contentHeightPx - ((LARGE_MARGIN_TOP_DP + LARGE_MARGIN_BOTTOM_DP) * density).toInt())
            .coerceAtLeast(0)
    }

    /**
     * The largest size <= [requested] whose cover still leaves the info column room for its
     * transport row ([infoMinWidthPx] wide, plus the column's own margins); SMALL when none fits.
     */
    fun fit(
        requested: CoverSize,
        contentWidthPx: Int,
        contentHeightPx: Int,
        density: Float,
        infoMinWidthPx: Int,
    ): CoverSize {
        val infoMarginsPx = (INFO_MARGINS_DP * density).toInt()
        for (index in requested.ordinal downTo 0) {
            val size = CoverSize.entries[index]
            if (sidePx(size, contentHeightPx, density) + infoMarginsPx + infoMinWidthPx <= contentWidthPx) {
                return size
            }
        }
        return CoverSize.SMALL
    }
}