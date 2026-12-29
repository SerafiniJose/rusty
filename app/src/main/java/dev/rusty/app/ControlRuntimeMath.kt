package dev.rusty.app

import kotlin.math.roundToInt

/**
 * The `/api/volume` arithmetic, as pure functions of what [android.media.AudioManager] reports.
 *
 * Extracted from `ControlServiceRuntime` — a private class inside a [ControlService] — purely so
 * that it can be unit-tested off-device, the same reason
 * [dev.rusty.app.renderer.MediaRendererController.shouldRun] is a standalone one-liner. These three
 * decisions are named verbatim in the design doc ("the response reports the *actual* resulting
 * percentage (quantized), plus `fixed` from `isVolumeFixed`. `max <= 0` and exceptions →
 * `volume.fixed: true`"), so they are pinned by tests rather than by inspection.
 */
object ControlVolumeMath {

    /**
     * Whether the music stream cannot be changed. `max <= 0` is folded in on purpose: a device with
     * no controllable music stream (fixed HDMI/dock output) must be reported as *fixed*, never as
     * "0%" — the latter reads as "muted, turn it up", which is a control the caller does not have.
     */
    fun isFixed(max: Int, systemReportsFixed: Boolean): Boolean = max <= 0 || systemReportsFixed

    /** The percentage a stream at [value] of [max] actually sits at. 0 when there is no stream to
     *  divide by, which pairs with [isFixed] reporting that stream as fixed. */
    fun percent(value: Int, max: Int): Int =
        if (max <= 0) 0 else (value * 100f / max).roundToInt()

    /**
     * The stream step a requested [percent] maps to. Rounded (not truncated) so a request lands on
     * the nearest real step, and clamped into `0..max`: the router already validates 0..100, but
     * `setStreamVolume` throws on an out-of-range index and this is the last line before it.
     */
    fun step(percent: Int, max: Int): Int =
        if (max <= 0) 0 else (percent / 100f * max).roundToInt().coerceIn(0, max)
}

/**
 * Assembly of the address set [ControlProtocol]'s DNS-rebinding guard matches the Host header
 * against. Pure for the same reason as [ControlVolumeMath]: the guard is a security control, so
 * "loopback is always allowed" and "a zone suffix never reaches the comparison" should be facts a
 * test states, not ones a reader has to re-derive.
 */
object ControlHosts {

    /**
     * [addresses] are the device's own interface addresses as reported by
     * [java.net.InetAddress.getHostAddress]. Loopback is seeded unconditionally so `adb forward`
     * debugging works even with no network; IPv6 zone suffixes (`fe80::1%wlan0`) are stripped
     * because a Host header never carries one, and blanks/duplicates collapse.
     */
    fun localHosts(addresses: List<String>): Set<String> {
        val hosts = LinkedHashSet<String>()
        hosts += "localhost"
        hosts += "127.0.0.1"
        hosts += "::1"
        for (address in addresses) {
            val bare = address.substringBefore('%').trim()
            if (bare.isNotEmpty()) hosts += bare
        }
        return hosts
    }

    /**
     * The address a Host header names, or null when it is missing or malformed. An IPv6 literal
     * must be bracketed per RFC 3986 (`[fe80::1]:8765`); an unbracketed one is rejected rather
     * than misread as a hostname. A zone suffix (`[fe80::1%wlan0]`) is stripped: a Host header
     * should not carry one, but the comparison must not hinge on that. Only addresses are
     * accepted — never arbitrary names like `rusty.local`, which would weaken the DNS-rebinding
     * guard.
     */
    fun hostHeaderName(hostHeader: String): String? {
        val host = hostHeader.trim()
        if (host.isEmpty()) return null
        val name = if (host.startsWith("[")) {
            val close = host.indexOf(']')
            if (close < 0) return null
            // Only an optional :port may follow the closing bracket.
            val after = host.substring(close + 1)
            if (after.isNotEmpty() && !after.startsWith(":")) return null
            host.substring(1, close)
        } else {
            // A bare Host may carry one colon (the port); two or more is an unbracketed IPv6
            // literal, which RFC 3986 forbids and the old substringBefore(':') misread.
            if (host.indexOf(':') != host.lastIndexOf(':')) return null
            host.substringBefore(':').trim()
        }
        val bare = name.substringBefore('%').trim().lowercase()
        return bare.ifEmpty { null }
    }
}
