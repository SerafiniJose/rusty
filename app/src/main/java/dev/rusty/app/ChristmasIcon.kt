package dev.rusty.app

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import java.time.LocalDate
import java.time.Month

/**
 * Easter egg: the launcher icon wears a Santa hat from 21 December to 6 January. A launcher icon cannot be
 * redrawn at runtime, so the manifest declares two launcher aliases and this enables one of them.
 */
object ChristmasIcon {
    fun isSeason(date: LocalDate): Boolean =
        (date.month == Month.DECEMBER && date.dayOfMonth >= 21) ||
            (date.month == Month.JANUARY && date.dayOfMonth <= 6)

    fun sync(context: Context) {
        fun set(alias: String, state: Int) = context.packageManager.setComponentEnabledSetting(
            ComponentName(context, "dev.rusty.app.$alias"), state, PackageManager.DONT_KILL_APP,
        )
        // Enable before disabling, so the launcher never sees the app without an entry.
        // DEFAULT is the manifest state: normal icon on, Christmas icon off.
        if (isSeason(LocalDate.now())) {
            set("LauncherChristmas", PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
            set("LauncherDefault", PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
        } else {
            set("LauncherDefault", PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            set("LauncherChristmas", PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        }
    }
}
