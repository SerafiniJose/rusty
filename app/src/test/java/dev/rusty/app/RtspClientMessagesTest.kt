package dev.rusty.app

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtspClientMessagesTest {

    private fun frame(channel: Int, payload: ByteArray): ByteArray =
        byteArrayOf('$'.code.toByte(), channel.toByte(), (payload.size ushr 8).toByte(), payload.size.toByte()) + payload

    private fun stream(vararg parts: ByteArray): DataInputStream {
        val all = ByteArrayOutputStream()
        parts.forEach { all.write(it) }
        return DataInputStream(all.toByteArray().inputStream())
    }

    private val playOk = "RTSP/1.0 200 OK\r\nCSeq: 4\r\nSession: 53D53BFA\r\n\r\n".toByteArray(Charsets.US_ASCII)

    /** Reolink E1 Pro (BC Streaming Media, fw v3.1.0.4417): after PLAY it sends a 48-byte RTCP
     *  sender report on channel 1 BEFORE the `RTSP/1.0 200 OK`, every time. */
    @Test
    fun `interleaved frames before the status line are skipped`() {
        val rtcp = ByteArray(48) { 0x80.toByte() }
        val resp = RtspClientMessages.readResponse(stream(frame(1, rtcp), playOk))!!
        assertEquals(200, resp.status)
        assertEquals("53D53BFA", resp.headers["SESSION"])
    }

    @Test
    fun `eof inside a skipped frame is a closed connection, not a response`() {
        val truncated = frame(1, ByteArray(48)).copyOf(20)
        val r = runCatching { RtspClientMessages.readResponse(stream(truncated)) }
        assertTrue(r.isFailure && r.exceptionOrNull() is IOException || r.getOrNull() == null)
    }

    @Test
    fun `eof after skipped frames returns null`() {
        assertNull(RtspClientMessages.readResponse(stream(frame(1, ByteArray(8)))))
    }
}
