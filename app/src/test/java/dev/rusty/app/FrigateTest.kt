package dev.rusty.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrigateTest {
    private val base = "https://frigate.example"

    // Shape of GET /api/config, cut down to the fields the import reads.
    private val config = """
        {"cameras": {
            "front_door": {"enabled": true, "live": {"streams": {"Main": "front_door", "Sub": "front_door_sub"}}},
            "garden": {"enabled": true, "friendly_name": "Back garden", "live": {"streams": {"garden": "garden"}}},
            "old_style": {"enabled": true, "live": {"stream_name": "old_restream"}},
            "garage": {"enabled": true, "live": {"streams": {"garage": "garage"}}},
            "off": {"enabled": false, "live": {"streams": {"off": "off"}}}
         },
         "go2rtc": {"streams": {"front_door": ["x"], "front_door_sub": ["x"], "garden": ["x"], "old_restream": ["x"], "off": ["x"]}}}
    """.trimIndent()

    private fun cams() = Frigate.parseCameras(config, base)!!.associateBy { it.id }

    @Test fun `a typed address without a scheme tries https then http`() {
        assertEquals(listOf("https://nvr.lan", "http://nvr.lan"), Frigate.baseCandidates(" nvr.lan/ "))
        assertEquals(listOf("https://10.0.0.5:5000", "http://10.0.0.5:5000"), Frigate.baseCandidates("10.0.0.5:5000"))
    }

    @Test fun `a typed scheme is kept, and anything but http or https is refused`() {
        assertEquals(listOf("http://10.0.0.5:5000"), Frigate.baseCandidates("http://10.0.0.5:5000/"))
        assertEquals(emptyList<String>(), Frigate.baseCandidates("rtsp://10.0.0.5"))
        assertEquals(emptyList<String>(), Frigate.baseCandidates("   "))
    }

    @Test fun `a sub stream becomes the required stream and the camera-named one the main`() {
        val cam = cams().getValue("front_door")
        assertEquals("Front door", cam.name)
        assertEquals("rtsp://frigate.example:8554/front_door_sub", cam.rtspUrl)
        assertEquals("rtsp://frigate.example:8554/front_door", cam.mainRtspUrl)
        assertEquals("https://frigate.example/api/front_door/latest.jpg?h=720", cam.snapshotUrl)
    }

    @Test fun `a single restream is the required stream, and a friendly name wins`() {
        val cam = cams().getValue("garden")
        assertEquals("Back garden", cam.name)
        assertEquals("rtsp://frigate.example:8554/garden", cam.rtspUrl)
        assertNull(cam.mainRtspUrl)
    }

    @Test fun `the older stream_name field is read too`() {
        assertEquals("rtsp://frigate.example:8554/old_restream", cams().getValue("old_style").rtspUrl)
    }

    @Test fun `a camera Frigate does not restream is listed without a stream`() {
        assertNull(cams().getValue("garage").rtspUrl)
    }

    @Test fun `disabled cameras are left out, and the list is sorted by name`() {
        assertEquals(listOf("Back garden", "Front door", "Garage", "Old style"), Frigate.parseCameras(config, base)!!.map { it.name })
    }

    @Test fun `the rtsp host drops the web port and any path of the address`() {
        val cam = Frigate.parseCameras(config, "http://10.0.0.5:5000/frigate")!!.first { it.id == "garden" }
        assertEquals("rtsp://10.0.0.5:8554/garden", cam.rtspUrl)
        assertEquals("http://10.0.0.5:5000/frigate/api/garden/latest.jpg?h=720", cam.snapshotUrl)
    }

    @Test fun `a body that is not a Frigate config is not a camera list`() {
        assertNull(Frigate.parseCameras("<html>hello</html>", base))
        assertNull(Frigate.parseCameras("""{"version": 1}""", base))
    }

    @Test fun `only urls under the saved address belong to Frigate`() {
        assertTrue(Frigate.owns(base, "https://frigate.example/api/garden/latest.jpg"))
        assertFalse(Frigate.owns(base, "https://frigate.example.evil.test/api/garden/latest.jpg"))
        assertFalse(Frigate.owns(base, "http://frigate.example/api/garden/latest.jpg"))
        assertFalse(Frigate.owns(null, "https://frigate.example/api/garden/latest.jpg"))
        assertFalse(Frigate.owns("", "https://frigate.example/api/garden/latest.jpg"))
    }

    private val fromFrigate = CameraRecord("cam_1", "Garden", "rtsp://frigate.example:8554/garden", null, "$base/api/garden/latest.jpg?h=720", false, true, 0)
    private val ownCamera = CameraRecord("cam_2", "Shed", "rtsp://10.0.0.9/live", null, "http://10.0.0.9/snap.jpg", false, true, 1)

    @Test fun `only cameras that take their stills from that address count as Frigate's`() {
        assertEquals(listOf(fromFrigate), Frigate.owned(base, listOf(ownCamera, fromFrigate)))
        assertEquals(emptyList<CameraRecord>(), Frigate.owned(null, listOf(ownCamera, fromFrigate)))
    }

    @Test fun `the section header says where Frigate is and how many of its cameras are on the wall`() {
        assertEquals("Not connected", Frigate.summary(null, listOf(fromFrigate)))
        assertEquals("frigate.example · none on the wall", Frigate.summary(base, listOf(ownCamera)))
        assertEquals("frigate.example · 1 on the wall", Frigate.summary(base, listOf(ownCamera, fromFrigate)))
    }

    @Test fun `a Frigate camera goes on the wall with its streams and its still`() {
        val garden = Frigate.parseCameras(config, base)!!.first { it.id == "garden" }
        val edit = Frigate.edit(garden)!!
        assertNull(edit.id); assertEquals(garden.name, edit.name)
        assertEquals(garden.rtspUrl, edit.rtspUrl); assertEquals(garden.mainRtspUrl, edit.mainRtspUrl); assertEquals(garden.snapshotUrl, edit.snapshotUrl)
        assertTrue(edit.forceTcp); assertFalse(edit.audioEnabled)
        val saved = CameraSettingsModel.applyEdit(listOf(ownCamera), edit).cameras
        assertEquals(saved.last(), Frigate.onWall(garden, saved))
        assertNull(Frigate.onWall(garden, listOf(ownCamera)))
    }

    @Test fun `the one stream login is copied to every Frigate camera and to no other`() {
        val secrets = InMemorySecretStore()
        secrets.put(Frigate.KEY_RTSP_USER, "go"); secrets.put(Frigate.KEY_RTSP_PASS, "secret")
        secrets.put("camera_user_cam_2", "shed"); secrets.put("camera_pass_cam_2", "own")
        Frigate.shareStreamLogin(base, listOf(fromFrigate, ownCamera), secrets)
        assertEquals("go", secrets.get("camera_user_cam_1")); assertEquals("secret", secrets.get("camera_pass_cam_1"))
        assertEquals("shed", secrets.get("camera_user_cam_2")); assertEquals("own", secrets.get("camera_pass_cam_2"))
    }

    @Test fun `a stream login that was taken away is taken from the Frigate cameras too`() {
        val secrets = InMemorySecretStore()
        secrets.put("camera_user_cam_1", "old"); secrets.put("camera_pass_cam_1", "old")
        Frigate.shareStreamLogin(base, listOf(fromFrigate), secrets)
        assertNull(secrets.get("camera_user_cam_1")); assertNull(secrets.get("camera_pass_cam_1"))
    }

    @Test fun `the stream check tells a missing login from an unreachable port from a camera that is just down`() {
        assertEquals(Frigate.StreamAnswer.OK, Frigate.streamAnswer(null))
        assertEquals(Frigate.StreamAnswer.NEEDS_LOGIN, Frigate.streamAnswer("DESCRIBE 401"))
        assertEquals(Frigate.StreamAnswer.UNREACHABLE, Frigate.streamAnswer("ConnectException"))
        assertEquals(Frigate.StreamAnswer.UNREACHABLE, Frigate.streamAnswer("SocketTimeoutException"))
        assertEquals(Frigate.StreamAnswer.OK, Frigate.streamAnswer("DESCRIBE 404"))
        assertEquals(Frigate.StreamAnswer.OK, Frigate.streamAnswer("no H.264 video track"))
    }

    @Test fun `cameras taken off the wall go with their logins, and the rest close ranks`() {
        val secrets = InMemorySecretStore()
        for (key in listOf("camera_user_cam_1", "camera_pass_cam_1", "camera_pass_cam_2")) secrets.put(key, "x")
        val left = Frigate.takeOffWall(listOf(fromFrigate), listOf(fromFrigate, ownCamera), secrets)
        assertEquals(listOf(ownCamera.copy(position = 0)), left)
        assertNull(secrets.get("camera_user_cam_1")); assertNull(secrets.get("camera_pass_cam_1"))
        assertEquals("x", secrets.get("camera_pass_cam_2"))
    }

    @Test fun `a camera Frigate does not restream cannot go on the wall`() {
        assertNull(Frigate.edit(FrigateCamera("x", "X", null, null, "$base/api/x/latest.jpg?h=720")))
    }

    @Test fun `forgetting Frigate drops its web login and its stream login, nothing else`() {
        val secrets = InMemorySecretStore()
        for (key in listOf(Frigate.KEY_USER, Frigate.KEY_PASS, Frigate.KEY_RTSP_USER, Frigate.KEY_RTSP_PASS, "camera_pass_cam_1")) secrets.put(key, "x")
        Frigate.forgetLogins(secrets)
        assertNull(secrets.get(Frigate.KEY_USER)); assertNull(secrets.get(Frigate.KEY_PASS))
        assertNull(secrets.get(Frigate.KEY_RTSP_USER)); assertNull(secrets.get(Frigate.KEY_RTSP_PASS))
        assertEquals("x", secrets.get("camera_pass_cam_1"))
    }

    // ---- lookup ------------------------------------------------------------------------------

    /** A Frigate that wants a login: `ada` / `pw` earns the cookie `frigate_token=jwt`. */
    private class FakeFrigate(private val config: String, private val open: Boolean = false) : FrigateHttp {
        val calls = ArrayList<String>()
        override fun call(method: String, url: String, cookie: String?, json: String?): FrigateReply? {
            calls += "$method $url"
            return when {
                !url.startsWith("https://frigate.example/") -> null
                url.endsWith("/api/login") ->
                    if (json == """{"user":"ada","password":"pw"}""") FrigateReply(200, "{}", "frigate_token=jwt")
                    else FrigateReply(401, "", null)
                url.endsWith("/api/config") ->
                    if (open || cookie == "frigate_token=jwt") FrigateReply(200, config, null) else FrigateReply(401, "", null)
                else -> FrigateReply(404, "", null)
            }
        }
    }

    @Test fun `an open Frigate lists its cameras without a login`() {
        val found = Frigate.lookup(FakeFrigate(config, open = true), listOf(base), null) as FrigateLookup.Cameras
        assertEquals(base, found.base); assertEquals(4, found.cameras.size); assertNull(found.cookie)
    }

    @Test fun `a Frigate that wants a login says so before any login is sent`() {
        val http = FakeFrigate(config)
        assertEquals(FrigateLookup.NeedsLogin, Frigate.lookup(http, listOf(base), null))
        assertEquals(listOf("GET $base/api/config"), http.calls)
    }

    @Test fun `the right login lists the cameras`() {
        val found = Frigate.lookup(FakeFrigate(config), listOf(base), "ada" to "pw") as FrigateLookup.Cameras
        assertEquals(4, found.cameras.size); assertEquals("frigate_token=jwt", found.cookie)
    }

    @Test fun `a session that is still good lists the cameras without signing in again`() {
        val http = FakeFrigate(config)
        val found = Frigate.lookup(http, listOf(base), "ada" to "pw", known = base to "frigate_token=jwt") as FrigateLookup.Cameras
        assertEquals("frigate_token=jwt", found.cookie)
        assertEquals(listOf("GET $base/api/config"), http.calls)
    }

    @Test fun `a session that ran out signs in again`() {
        val http = FakeFrigate(config)
        val found = Frigate.lookup(http, listOf(base), "ada" to "pw", known = base to "frigate_token=old") as FrigateLookup.Cameras
        assertEquals("frigate_token=jwt", found.cookie)
        assertEquals(listOf("GET $base/api/config", "POST $base/api/login", "GET $base/api/config"), http.calls)
    }

    @Test fun `a session is never offered to another address`() {
        val seen = ArrayList<String?>()
        val http = FrigateHttp { _, _, cookie, _ -> seen += cookie; FrigateReply(404, "", null) }
        Frigate.lookup(http, listOf("http://frigate.example", base), null, known = base to "frigate_token=jwt")
        assertEquals(listOf(null, "frigate_token=jwt"), seen)
    }

    @Test fun `a wrong login is reported as wrong`() {
        assertEquals(FrigateLookup.WrongLogin, Frigate.lookup(FakeFrigate(config), listOf(base), "ada" to "nope"))
    }

    @Test fun `the first address that answers wins, and silence everywhere is no answer`() {
        val found = Frigate.lookup(FakeFrigate(config, open = true), listOf("https://dead.example", base), null) as FrigateLookup.Cameras
        assertEquals(base, found.base)
        assertEquals(FrigateLookup.NoAnswer, Frigate.lookup(FakeFrigate(config), listOf("https://dead.example"), null))
    }

    @Test fun `a server that answers something else is not Frigate`() {
        assertEquals(FrigateLookup.NotFrigate, Frigate.lookup(FakeFrigate("<html></html>", open = true), listOf(base), null))
    }

    @Test fun `a proxy that turns this device away is reported as refused, not as something else`() {
        val http = FrigateHttp { _, url, _, _ -> if (url.startsWith("https://")) FrigateReply(403, "LAN access only", null) else FrigateReply(308, "", null) }
        assertEquals(FrigateLookup.Refused, Frigate.lookup(http, listOf(base, "http://frigate.example"), null))
    }

    @Test fun `a login with quotes in it is sent as valid json`() {
        var sent: String? = null
        val http = FrigateHttp { _, _, _, json -> sent = json; FrigateReply(401, "", null) }
        Frigate.login(http, base, "a\"b", "p\\w")
        assertEquals("""{"user":"a\"b","password":"p\\w"}""", sent)
    }

    // ---- session -----------------------------------------------------------------------------

    @Test fun `the session logs in once and keeps the cookie`() {
        val http = FakeFrigate(config)
        val session = FrigateSession(http, { base }, { "ada" to "pw" }, { 0L })
        assertNull(session.cookie())
        assertEquals("frigate_token=jwt", session.renew())
        assertEquals("frigate_token=jwt", session.cookie())
        assertTrue(session.owns("$base/api/garden/latest.jpg"))
    }

    // Frigate rate-limits sign-ins, so the wall must reuse the session the Add card just opened.
    @Test fun `a cookie handed over by the lookup is used without another login`() {
        val http = FakeFrigate(config)
        val session = FrigateSession(http, { base }, { "ada" to "pw" }, { 0L })
        session.adopt(base, "frigate_token=handed")
        assertEquals("frigate_token=handed", session.cookie())
        assertEquals(emptyList<String>(), http.calls)
    }

    @Test fun `a cookie from another address is never offered`() {
        val session = FrigateSession(FakeFrigate(config), { base }, { "ada" to "pw" }, { 0L })
        session.adopt("https://other.example", "frigate_token=theirs")
        assertNull(session.cookie())
    }

    @Test fun `a failed login is not tried again for a minute`() {
        val http = FakeFrigate(config)
        var now = 0L
        val session = FrigateSession(http, { base }, { "ada" to "nope" }, { now })
        assertNull(session.renew())
        now = 59_000L
        assertNull(session.renew())
        assertEquals(1, http.calls.size)
        now = 60_000L
        assertNull(session.renew())
        assertEquals(2, http.calls.size)
    }

    @Test fun `no stored login means no login attempt`() {
        val http = FakeFrigate(config)
        assertNull(FrigateSession(http, { base }, { null to null }, { 0L }).renew())
        assertEquals(emptyList<String>(), http.calls)
    }
}
