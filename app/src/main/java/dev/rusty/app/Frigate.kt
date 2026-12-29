package dev.rusty.app

import android.content.Context
import android.os.SystemClock
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONException
import org.json.JSONObject

/** One answer from a Frigate server. [cookie] is the `name=value` pairs it set, ready to send back. */
internal data class FrigateReply(val code: Int, val body: String, val cookie: String?)

/** The HTTP side of [Frigate], split out so the lookup and the session run in tests without a
 *  socket. Returns null when nothing answered at all. */
internal fun interface FrigateHttp {
    fun call(method: String, url: String, cookie: String?, json: String?): FrigateReply?
}

/** A camera as Frigate lists it. [rtspUrl] is null when Frigate does not restream it, which makes
 *  it a camera Rusty can show in the list but not add. */
internal data class FrigateCamera(
    val id: String,
    val name: String,
    val rtspUrl: String?,
    val mainRtspUrl: String?,
    val snapshotUrl: String,
)

internal sealed interface FrigateLookup {
    /** [cookie] is the session the lookup opened, null when Frigate asked for no login. */
    data class Cameras(val base: String, val cameras: List<FrigateCamera>, val cookie: String?) : FrigateLookup
    data object NeedsLogin : FrigateLookup
    data object WrongLogin : FrigateLookup
    /** `403`: something in front of Frigate (a proxy's network rule) turned this device away. */
    data object Refused : FrigateLookup
    data object NotFrigate : FrigateLookup
    data object NoAnswer : FrigateLookup
}

/**
 * Frigate as a camera source: Rusty reads the camera list once (`GET /api/config`), plays Frigate's
 * go2rtc restream and takes wall stills from `latest.jpg`. Frigate keeps the one connection to the
 * camera, and a still costs the device no decoding.
 *
 * One Frigate server per device, set up in the Frigate settings section
 * ([FrigateSettingsSection]): its address lives in the [KEY_URL] pref and its login in
 * [SecretStore] under [KEY_USER] / [KEY_PASS]. A still belongs to Frigate when it sits under that
 * address ([owns]); nothing on [CameraRecord] marks it.
 *
 * The restream can carry a login of its own (go2rtc's, not a Frigate user), kept under
 * [KEY_RTSP_USER] / [KEY_RTSP_PASS]. The Frigate settings section owns it and copies it into every
 * Frigate camera's ordinary stream credentials, so nothing that plays a stream needs to know.
 */
internal object Frigate {
    const val KEY_URL = "frigate_url"
    const val KEY_USER = "frigate_user"
    const val KEY_PASS = "frigate_pass"
    const val KEY_RTSP_USER = "frigate_rtsp_user"
    const val KEY_RTSP_PASS = "frigate_rtsp_pass"

    private const val RTSP_PORT = 8554

    /** The addresses to try for what the user typed: as typed when it names http or https,
     *  otherwise https first and then http. Empty for anything that cannot be a web address. */
    fun baseCandidates(input: String): List<String> {
        val typed = input.trim().trimEnd('/')
        if (typed.isEmpty()) return emptyList()
        if ("://" !in typed) return listOf("https://$typed", "http://$typed")
        val http = typed.startsWith("http://", ignoreCase = true) || typed.startsWith("https://", ignoreCase = true)
        return if (http) listOf(typed) else emptyList()
    }

    /** True when [url] sits under the Frigate address [base]. The trailing slash is what keeps
     *  `https://nvr.example.evil.test` from passing for `https://nvr.example`. */
    fun owns(base: String?, url: String): Boolean = !base.isNullOrEmpty() && url.startsWith("$base/")

    fun forgetLogins(secrets: SecretStore) =
        listOf(KEY_USER, KEY_PASS, KEY_RTSP_USER, KEY_RTSP_PASS).forEach(secrets::remove)

    /** The cameras that came from the Frigate at [base]: the ones taking their stills from it. */
    fun owned(base: String?, cameras: List<CameraRecord>): List<CameraRecord> =
        cameras.filter { cam -> cam.snapshotUrl?.let { owns(base, it) } == true }

    /** The wall camera made from [cam], if there is one. The still address is what ties them. */
    fun onWall(cam: FrigateCamera, cameras: List<CameraRecord>): CameraRecord? =
        cameras.firstOrNull { it.snapshotUrl == cam.snapshotUrl }

    /** What adding [cam] to the wall saves, or null when Frigate does not restream it. Its stream
     *  login is not in here: [shareStreamLogin] hands that out. */
    fun edit(cam: FrigateCamera): CameraEdit? {
        return CameraEdit(
            id = null, name = cam.name, rtspUrl = cam.rtspUrl ?: return null, mainRtspUrl = cam.mainRtspUrl,
            snapshotUrl = cam.snapshotUrl, username = null, password = null,
            // The Add form's defaults: go2rtc serves RTP over TCP, and audio stays off until asked for.
            audioEnabled = false, forceTcp = true,
        )
    }

    /** Gives every camera from [base] the one stream login, or takes it from them when there is
     *  none. This copy is what keeps the login in one place for the user while everything that
     *  plays a stream goes on reading a camera's own credentials. */
    fun shareStreamLogin(base: String?, cameras: List<CameraRecord>, secrets: SecretStore) {
        val user = secrets.get(KEY_RTSP_USER)
        val pass = secrets.get(KEY_RTSP_PASS)
        for (cam in owned(base, cameras)) {
            val (userKey, passKey) = CameraStore.credentialKeys(cam.id)
            if (user != null) secrets.put(userKey, user) else secrets.remove(userKey)
            if (pass != null) secrets.put(passKey, pass) else secrets.remove(passKey)
        }
    }

    /** [cameras] without [gone], whose stored logins go with them. */
    fun takeOffWall(gone: List<CameraRecord>, cameras: List<CameraRecord>, secrets: SecretStore): List<CameraRecord> =
        gone.fold(cameras) { left, cam ->
            CameraStore.credentialKeys(cam.id).toList().forEach(secrets::remove)
            CameraSettingsModel.delete(left, cam.id)
        }

    enum class StreamAnswer { OK, NEEDS_LOGIN, UNREACHABLE }

    /** What a look at the restream says about the connection. [failure] is
     *  [RtspParamSetFetcher]'s reason, null when the stream played. Only a refused login and a
     *  port that never answered count: a camera that is down says nothing about either. */
    fun streamAnswer(failure: String?): StreamAnswer = when {
        failure == "DESCRIBE 401" -> StreamAnswer.NEEDS_LOGIN
        failure?.endsWith("Exception") == true -> StreamAnswer.UNREACHABLE
        else -> StreamAnswer.OK
    }

    /** The settings section's one-line summary. */
    fun summary(base: String?, cameras: List<CameraRecord>): String {
        val host = base?.let(::hostOf) ?: return "Not connected"
        val count = owned(base, cameras).size
        return "$host · ${if (count == 0) "none" else count.toString()} on the wall"
    }

    /**
     * The cameras in a `GET /api/config` body, sorted by name, or null when the body is not a
     * Frigate config. Disabled cameras are left out. A restream only exists for names listed under
     * `go2rtc.streams`, so every candidate (the camera's `live.streams`, the older
     * `live.stream_name`, and the conventional `<id>` / `<id>_sub`) is checked against that list.
     */
    fun parseCameras(configJson: String, base: String): List<FrigateCamera>? {
        val root = try { JSONObject(configJson) } catch (e: JSONException) { return null }
        val cameras = root.optJSONObject("cameras") ?: return null
        val restreams = root.optJSONObject("go2rtc")?.optJSONObject("streams")?.keys()?.asSequence()?.toSet().orEmpty()
        val host = hostOf(base)
        val found = ArrayList<FrigateCamera>()
        for (id in cameras.keys()) {
            val cam = cameras.optJSONObject(id) ?: continue
            if (!cam.optBoolean("enabled", true)) continue
            val live = cam.optJSONObject("live")
            val named = HashSet<String>()
            live?.optJSONObject("streams")?.let { streams -> streams.keys().forEach { named += streams.optString(it) } }
            live?.optString("stream_name")?.let { named += it }
            named += id
            named += "${id}_sub"
            val streams = named.filter { it in restreams }.sorted()
            // Rusty's required stream is the light one: it feeds the live view by default.
            val sub = streams.firstOrNull { it != id && "sub" in it.lowercase() }
            val required = sub ?: id.takeIf { it in streams } ?: streams.firstOrNull()
            val main = if (sub == null) null else id.takeIf { it in streams } ?: streams.firstOrNull { it != sub }
            fun rtsp(stream: String?) = if (stream == null || host == null) null else "rtsp://$host:$RTSP_PORT/$stream"
            // isNull first: Android's optString turns a JSON null into the text "null".
            val friendly = if (cam.isNull("friendly_name")) "" else cam.optString("friendly_name")
            found += FrigateCamera(
                id = id,
                name = friendly.ifBlank { id.replace('_', ' ').trim().replaceFirstChar { it.uppercase() } },
                rtspUrl = rtsp(required),
                mainRtspUrl = rtsp(main),
                // h=720: a wall tile never needs the camera's full frame.
                snapshotUrl = "$base/api/$id/latest.jpg?h=720",
            )
        }
        return found.sortedBy { it.name.lowercase() }
    }

    /** Signs in and returns the session cookie, or null when Frigate refuses the login. */
    fun login(http: FrigateHttp, base: String, user: String, pass: String): String? {
        val json = "{\"user\":${JSONObject.quote(user)},\"password\":${JSONObject.quote(pass)}}"
        val reply = http.call("POST", "$base/api/login", null, json) ?: return null
        return reply.cookie.takeIf { reply.code in 200..299 }
    }

    /** Asks each of [bases] in turn for its camera list, signing in with [login] where Frigate
     *  wants one. The first address that answers decides the result. [known] is an address and the
     *  session already open there: it is tried first, so a second look costs no second sign-in
     *  (Frigate rate-limits those), and it is sent to that address only. */
    fun lookup(
        http: FrigateHttp,
        bases: List<String>,
        login: Pair<String, String>?,
        known: Pair<String, String>? = null,
    ): FrigateLookup {
        var answered = false
        var refused = false
        for (base in bases) {
            var cookie = known?.second?.takeIf { known.first == base }
            var reply = http.call("GET", "$base/api/config", cookie, null) ?: continue
            if (reply.code == 401) {
                if (login == null) return FrigateLookup.NeedsLogin
                cookie = login(http, base, login.first, login.second) ?: return FrigateLookup.WrongLogin
                reply = http.call("GET", "$base/api/config", cookie, null) ?: continue
            }
            answered = true
            if (reply.code == 403) refused = true
            val cameras = if (reply.code == 200) parseCameras(reply.body, base) else null
            if (cameras != null) return FrigateLookup.Cameras(base, cameras, cookie)
        }
        return if (refused) FrigateLookup.Refused else if (answered) FrigateLookup.NotFrigate else FrigateLookup.NoAnswer
    }
}

/**
 * The signed-in state the still fetch shares: one cookie, renewed with the stored login when
 * Frigate answers `401`. A refused login is not retried for [RETRY_AFTER_MS], so a password changed
 * on the server cannot turn every wall refresh into a failed login.
 *
 * Frigate rate-limits sign-ins (a second one within a second is answered `429`), which is why the
 * settings section hands over the session it opened ([adopt]) instead of leaving the wall to sign
 * in again.
 */
internal class FrigateSession(
    private val http: FrigateHttp,
    private val base: () -> String?,
    private val login: () -> Pair<String?, String?>,
    private val clock: () -> Long,
) {
    private var cookie: String? = null
    private var cookieBase: String? = null
    private var failedAt: Long? = null

    fun owns(url: String): Boolean = Frigate.owns(base(), url)

    /** The cookie to send now, or null before the first login. Never one earned at another address. */
    @Synchronized fun cookie(): String? = cookie.takeIf { cookieBase == base() }

    /** Takes over a session someone else opened at [address]. */
    @Synchronized fun adopt(address: String, cookie: String?) {
        this.cookie = cookie
        cookieBase = address
        failedAt = null
    }

    @Synchronized fun renew(): String? {
        val address = base() ?: return null
        failedAt?.let { if (clock() - it < RETRY_AFTER_MS) return null }
        val (user, pass) = login()
        if (user.isNullOrEmpty()) return null
        cookie = Frigate.login(http, address, user, pass.orEmpty())
        cookieBase = address
        failedAt = if (cookie == null) clock() else null
        return cookie
    }

    companion object {
        const val RETRY_AFTER_MS = 60_000L

        @Volatile private var instance: FrigateSession? = null

        /** Process-wide, so the wall, the settings section and the camera form's Test share one login. */
        fun of(context: Context): FrigateSession =
            instance ?: synchronized(this) {
                instance ?: run {
                    val app = context.applicationContext
                    val prefs = app.getSharedPreferences("spotify_receiver_prefs", Context.MODE_PRIVATE)
                    FrigateSession(
                        http = UrlConnectionFrigateHttp(),
                        base = { prefs.getString(Frigate.KEY_URL, null) },
                        login = { SecretStore.of(app).let { it.get(Frigate.KEY_USER) to it.get(Frigate.KEY_PASS) } },
                        clock = { SystemClock.elapsedRealtime() },
                    ).also { instance = it }
                }
            }
    }
}

/** The real [FrigateHttp]. Plain `java.net`, redirects off so a cookie never follows one to
 *  another host, and the body capped like every other answer read off the LAN. */
internal class UrlConnectionFrigateHttp : FrigateHttp {
    override fun call(method: String, url: String, cookie: String?, json: String?): FrigateReply? {
        val c = try { URL(url).openConnection() as HttpURLConnection } catch (e: Exception) { return null }
        return try {
            c.requestMethod = method
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.instanceFollowRedirects = false
            if (cookie != null) c.setRequestProperty("Cookie", cookie)
            if (json != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.use { readCappedSoapBody(it, MAX_BODY_BYTES) }?.toString(Charsets.UTF_8).orEmpty()
            val cookies = c.headerFields
                .filterKeys { it?.equals("Set-Cookie", ignoreCase = true) == true }
                .values.flatten().map { it.substringBefore(';').trim() }.filter { '=' in it }
            FrigateReply(code, body, cookies.joinToString("; ").ifEmpty { null })
        } catch (e: Exception) {
            null
        } finally {
            c.disconnect()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 8_000
        const val MAX_BODY_BYTES = 4L * 1024 * 1024
    }
}
