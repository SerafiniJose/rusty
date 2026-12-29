package dev.rusty.app

import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runs the real client against a real Frigate. Skipped unless the environment names one:
 * `frigate_url`, plus `frigate_user` / `frigate_password` when it wants a login.
 */
class FrigateLiveTest {
    @Test fun `a real Frigate lists its cameras and serves a still Rusty accepts`() {
        val url = System.getenv("frigate_url")
        assumeTrue("frigate_url is not set", !url.isNullOrBlank())
        val login = System.getenv("frigate_user")?.takeIf { it.isNotEmpty() }?.let { it to System.getenv("frigate_password").orEmpty() }
        val http = UrlConnectionFrigateHttp()

        val found = Frigate.lookup(http, Frigate.baseCandidates(url!!), login)
        if (login == null && found == FrigateLookup.NeedsLogin) {
            println("FRIGATE-LIVE: server answered and wants a login; set frigate_user / frigate_password for the rest")
            return
        }
        found as FrigateLookup.Cameras
        println("FRIGATE-LIVE: base=${found.base} signedIn=${found.cookie != null} cameras=${found.cameras.size}")
        for (cam in found.cameras) println("FRIGATE-LIVE:   ${cam.id} | ${cam.name} | ${cam.rtspUrl} | main=${cam.mainRtspUrl}")
        assertTrue("Frigate listed no cameras", found.cameras.isNotEmpty())

        // The still, fetched the way the wall does: session cookie, no redirects, an image, under the cap.
        val session = FrigateSession(http, { found.base }, { login?.first to login?.second }, { 0L })
        val still = found.cameras.first().snapshotUrl
        assertTrue(session.owns(still))
        val c = URL(still).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        session.adopt(found.base, found.cookie)
        session.cookie()?.let { c.setRequestProperty("Cookie", it) }
        assertEquals(200, c.responseCode)
        assertTrue("not an image: ${c.contentType}", c.contentType.startsWith("image/"))
        val bytes = c.inputStream.use { it.readBytes() }
        println("FRIGATE-LIVE: still ${c.contentType} ${bytes.size} bytes")
        assertTrue(SnapshotGuards.acceptContentLength(bytes.size.toLong()))
    }
}
