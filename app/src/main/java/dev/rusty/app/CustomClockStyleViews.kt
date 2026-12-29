package dev.rusty.app

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import androidx.core.content.res.ResourcesCompat

/** The Android half of [CustomClockStyle]: maps its tokens onto views. */
object CustomClockStyleViews {
    fun typeface(context: Context, style: CustomClockStyle): Typeface? {
        val res = when (style.displayFont) {
            "hanken_regular" -> R.font.hanken_regular
            "hanken_medium" -> R.font.hanken_medium
            "hanken_semibold" -> R.font.hanken_semibold
            "bricolage_bold" -> R.font.bricolage_bold
            else -> R.font.bricolage_regular
        }
        return ResourcesCompat.getFont(context, res)
    }

    /** Same diagonal two-stop field the built-in clock backdrops use. */
    fun background(style: CustomClockStyle): Drawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(style.backgroundStart, style.backgroundEnd),
    )
}
