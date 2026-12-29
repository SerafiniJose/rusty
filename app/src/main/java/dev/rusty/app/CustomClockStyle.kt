package dev.rusty.app

import android.content.SharedPreferences
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * A clock style the user added from a file: five opaque colours and one bundled face for the Clock
 * lock screen, nothing else. No code, URLs or files are referenced, so an imported style can only
 * recolour/re-face existing views. Colours are ARGB ints (always opaque).
 */
data class CustomClockStyle(
    val name: String,
    val text: Int,
    val textMuted: Int,
    val backgroundStart: Int,
    val backgroundEnd: Int,
    val accent: Int,
    /** One of [CustomClockStyles.FONTS]. */
    val displayFont: String,
) {
    /** Text darker than its field: the scrim must be white, since a black one would hide the text. */
    val isLight: Boolean
        get() = CustomClockStyles.luminance(text) <
            (CustomClockStyles.luminance(backgroundStart) + CustomClockStyles.luminance(backgroundEnd)) / 2

    /** The versioned interchange form; [CustomClockStyles.parse] accepts exactly this shape. */
    fun toJson(): String = """
        |{
        |  "format": "${CustomClockStyles.FORMAT}",
        |  "version": ${CustomClockStyles.VERSION},
        |  "name": ${JSONObject.quote(name)},
        |  "colors": {
        |    "text": "${hex(text)}",
        |    "textMuted": "${hex(textMuted)}",
        |    "backgroundStart": "${hex(backgroundStart)}",
        |    "backgroundEnd": "${hex(backgroundEnd)}",
        |    "accent": "${hex(accent)}"
        |  },
        |  "typography": {
        |    "display": "$displayFont"
        |  }
        |}
        |""".trimMargin()

    private fun hex(color: Int) = "#%06X".format(color and 0xFFFFFF)
}

/** Raised for any style that must not be stored; [message] is shown to the user as-is. */
class ClockStyleException(message: String) : IllegalArgumentException(message)

object CustomClockStyles {
    const val FORMAT = "rusty-clock-style"
    const val VERSION = 1

    /** Import/editor ceiling. A v1 style is ~350 bytes; anything near this is not one. */
    const val MAX_BYTES = 4096
    const val MAX_NAME_LENGTH = 40

    /** WCAG AA for body text, and the large-text/UI-component floor for secondary text + accent. */
    const val MIN_TEXT_CONTRAST = 4.5
    const val MIN_SECONDARY_CONTRAST = 3.0

    /** Bundled faces only (res/font) — a style can never point at a file or a download. */
    val FONTS = listOf("hanken_regular", "hanken_medium", "hanken_semibold", "bricolage_regular", "bricolage_bold")

    /** The one added style. It stays stored while a built-in style is in use. */
    const val KEY_SAVED = "custom_clock_style_json"

    /** The [ClockAppearance.KEY_BACKDROP] value while the added style is in use. That key is the only
     *  record of the choice, so the added style and a built-in one can never both be in effect. */
    const val SELECTED = "CUSTOM"

    /** The app's own palette expressed as a style: the editor's starting point. */
    val TEMPLATE = CustomClockStyle(
        name = "My style",
        text = 0xFFF3EEE7.toInt(),            // @color/ink
        textMuted = 0xFFB7B1AA.toInt(),       // @color/muted
        backgroundStart = 0xFF101D30.toInt(), // @color/clock_midnight_start
        backgroundEnd = 0xFF05080E.toInt(),   // @color/clock_midnight_end
        accent = 0xFF1DB954.toInt(),          // @color/accent_fallback
        displayFont = "bricolage_regular",
    )

    private val TOP_KEYS = setOf("format", "version", "name", "colors", "typography")
    private val COLOR_KEYS = setOf("text", "textMuted", "backgroundStart", "backgroundEnd", "accent")
    private val TYPO_KEYS = setOf("display")
    private val HEX = Regex("^#[0-9A-Fa-f]{6}$")

    /** Strict parse + validation. Throws [ClockStyleException] naming the first problem. */
    fun parse(text: String): CustomClockStyle {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) throw ClockStyleException("The text is too large (max $MAX_BYTES bytes).")
        val root = try {
            val tokener = JSONTokener(text)
            val value = tokener.nextValue()
            if (tokener.nextClean() != 0.toChar()) throw ClockStyleException("Unexpected text after the clock style.")
            value as? JSONObject ?: throw ClockStyleException("A clock style must be a JSON object.")
        } catch (e: JSONException) {
            throw ClockStyleException("Not valid JSON.")
        }
        exactKeys(root, TOP_KEYS, "the clock style")
        if (root.opt("format") != FORMAT) throw ClockStyleException("\"format\" must be \"$FORMAT\".")
        val version = root.opt("version")
        if (version !is Int || version != VERSION) {
            throw ClockStyleException("Unsupported version: $version (this Rusty reads version $VERSION).")
        }
        val name = (root.opt("name") as? String)?.trim()
            ?: throw ClockStyleException("\"name\" must be text.")
        if (name.isEmpty() || name.length > MAX_NAME_LENGTH || name.any { it.isISOControl() }) {
            throw ClockStyleException("\"name\" must be 1-$MAX_NAME_LENGTH printable characters.")
        }
        val colors = root.opt("colors") as? JSONObject ?: throw ClockStyleException("\"colors\" must be an object.")
        exactKeys(colors, COLOR_KEYS, "colors")
        fun color(key: String): Int {
            val raw = colors.opt(key) as? String
            if (raw == null || !HEX.matches(raw)) throw ClockStyleException("colors.$key must be #RRGGBB.")
            return (0xFF000000 or raw.substring(1).toLong(16)).toInt()
        }
        val typography = root.opt("typography") as? JSONObject
            ?: throw ClockStyleException("\"typography\" must be an object.")
        exactKeys(typography, TYPO_KEYS, "typography")
        val font = typography.opt("display") as? String
        if (font !in FONTS) throw ClockStyleException("typography.display must be one of: ${FONTS.joinToString()}.")

        val style = CustomClockStyle(
            name = name,
            text = color("text"),
            textMuted = color("textMuted"),
            backgroundStart = color("backgroundStart"),
            backgroundEnd = color("backgroundEnd"),
            accent = color("accent"),
            displayFont = font!!,
        )
        checkContrast(style)
        return style
    }

    private fun exactKeys(obj: JSONObject, expected: Set<String>, where: String) {
        val keys = obj.keys().asSequence().toSet()
        (keys - expected).firstOrNull()?.let { throw ClockStyleException("Unknown key in $where: \"$it\".") }
        (expected - keys).firstOrNull()?.let { throw ClockStyleException("Missing key in $where: \"$it\".") }
    }

    private fun checkContrast(style: CustomClockStyle) {
        for (bg in listOf(style.backgroundStart, style.backgroundEnd)) {
            fun require(fg: Int, min: Double, label: String) {
                val ratio = contrast(fg, bg)
                if (ratio < min) {
                    throw ClockStyleException("colors.$label contrast %.2f:1 is below %.1f:1.".format(ratio, min))
                }
            }
            require(style.text, MIN_TEXT_CONTRAST, "text")
            require(style.textMuted, MIN_SECONDARY_CONTRAST, "textMuted")
            require(style.accent, MIN_SECONDARY_CONTRAST, "accent")
        }
    }

    /** WCAG relative luminance of an sRGB colour (alpha ignored). */
    fun luminance(color: Int): Double {
        fun channel(shift: Int): Double {
            val c = ((color shr shift) and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }

    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** Reads at most [MAX_BYTES] of strict UTF-8; larger or malformed input is refused unread. */
    fun readBounded(input: InputStream): String {
        // InputStream.readNBytes is API 33+; minSdk is 26.
        val buffer = ByteArray(MAX_BYTES + 1)
        var size = 0
        while (size < buffer.size) {
            val n = input.read(buffer, size, buffer.size - size)
            if (n < 0) break
            size += n
        }
        val bytes = buffer.copyOf(size)
        if (size > MAX_BYTES) throw ClockStyleException("The file is too large (max $MAX_BYTES bytes).")
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (e: CharacterCodingException) {
            throw ClockStyleException("The file is not UTF-8 text.")
        }
    }

    // ---- Persistence ------------------------------------------------------------------------

    fun saved(prefs: SharedPreferences): CustomClockStyle? = stored(prefs.getString(KEY_SAVED, null))

    /** The added style if it is the one in use, else null. Called at 1 Hz by the clock face, so the
     *  parse is cached on the raw string. */
    fun active(prefs: SharedPreferences): CustomClockStyle? =
        if (prefs.getString(ClockAppearance.KEY_BACKDROP, null) == SELECTED) saved(prefs) else null

    /** Stores [style], replacing any earlier one, and puts it in use. */
    fun add(prefs: SharedPreferences, style: CustomClockStyle) {
        prefs.edit()
            .putString(KEY_SAVED, style.toJson())
            .putString(ClockAppearance.KEY_BACKDROP, SELECTED)
            .apply()
    }

    private var cachedRaw: String? = null
    private var cachedStyle: CustomClockStyle? = null

    /** A stored value that no longer validates (hand-edited prefs, future build) reads as absent. */
    @Synchronized
    private fun stored(raw: String?): CustomClockStyle? {
        if (raw == null) return null
        if (raw == cachedRaw) return cachedStyle
        cachedStyle = runCatching { parse(raw) }.getOrNull()
        cachedRaw = raw
        return cachedStyle
    }
}
