package dev.rusty.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64

class RtspBasicAuthFixTest {

    private fun fixed(message: String): String {
        val bytes = message.toByteArray(Charsets.ISO_8859_1)
        return String(RtspBasicAuthFix.unwrap(bytes, 0, bytes.size), Charsets.ISO_8859_1)
    }

    @Test fun `a login the player wrapped over two lines goes out on one`() {
        // What media3 sends for a 58-byte user:password: Android's default encoder breaks the
        // line after 76 characters (the trailing break is already trimmed by media3 itself).
        val login = ("u".repeat(9) + ":" + "p".repeat(48)).toByteArray()
        val wrapped = Base64.getMimeEncoder(76, "\n".toByteArray()).encodeToString(login)
        val oneLine = Base64.getEncoder().encodeToString(login)
        assertEquals(80, oneLine.length)
        val head = "OPTIONS rtsp://cam:8554/front RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: x\r\nAuthorization: Basic "
        assertEquals("$head$oneLine\r\n\r\n", fixed("$head$wrapped\r\n\r\n"))
    }

    @Test fun `a request with a short login is left as it is`() {
        val message = "DESCRIBE rtsp://cam/x RTSP/1.0\r\nCSeq: 2\r\nAuthorization: Basic dTpw\r\nAccept: application/sdp\r\n\r\n"
        assertEquals(message, fixed(message))
    }

    @Test fun `a body after the headers keeps its line breaks`() {
        val message = "SET_PARAMETER rtsp://cam/x RTSP/1.0\r\nAuthorization: Basic AAAA\nBBBB\r\nContent-Length: 4\r\n\r\na\nb\n"
        assertEquals("SET_PARAMETER rtsp://cam/x RTSP/1.0\r\nAuthorization: Basic AAAABBBB\r\nContent-Length: 4\r\n\r\na\nb\n", fixed(message))
    }

    @Test fun `binary data and other requests pass through untouched`() {
        val frame = byteArrayOf('$'.code.toByte(), 0, 0, 3, 10, 65, 10)
        assertArrayEquals(frame, RtspBasicAuthFix.unwrap(frame, 0, frame.size))
        val digest = "PLAY rtsp://cam/x RTSP/1.0\r\nAuthorization: Digest username=\"a\"\r\n\r\n"
        assertEquals(digest, fixed(digest))
    }

    @Test fun `only the given slice of the buffer is sent`() {
        val bytes = "xxOPTIONS a RTSP/1.0\r\nAuthorization: Basic AA\nBB\r\n\r\nyy".toByteArray(Charsets.ISO_8859_1)
        assertEquals("OPTIONS a RTSP/1.0\r\nAuthorization: Basic AABB\r\n\r\n", String(RtspBasicAuthFix.unwrap(bytes, 2, bytes.size - 4), Charsets.ISO_8859_1))
    }
}
