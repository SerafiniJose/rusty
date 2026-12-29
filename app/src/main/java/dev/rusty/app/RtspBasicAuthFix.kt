package dev.rusty.app

import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Works around media3's RTSP client (1.11.0, androidx/media issue 3661) encoding a Basic login
 * with `Base64.DEFAULT`, which breaks the line every 76 characters: a `user:password` of 58 bytes
 * or more goes out as an `Authorization` header with a bare line feed in it, and a server such as
 * go2rtc drops the connection. media3 builds the header itself, so the only place left to mend it
 * is the socket it writes to.
 *
 * shortcut: leans on media3 writing each RTSP request in a single write; delete this file and the
 * three `setSocketFactory` calls once media3 ships the fix.
 */
object RtspBasicAuthFix {

    private val MARK = "Authorization: Basic ".toByteArray(Charsets.ISO_8859_1)
    private val HEAD_END = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

    private fun ByteArray.indexOf(what: ByteArray, from: Int, to: Int): Int {
        var i = from
        while (i + what.size <= to) {
            var j = 0
            while (j < what.size && this[i + j] == what[j]) j++
            if (j == what.size) return i
            i++
        }
        return -1
    }

    /** The bytes to send for one write: a Basic `Authorization` header joined back onto one line
     *  (bare line feeds dropped from the headers), anything else exactly as given. */
    fun unwrap(b: ByteArray, off: Int, len: Int): ByteArray {
        val end = off + len
        val plain = b.copyOfRange(off, end)
        val mark = b.indexOf(MARK, off, end)
        if (len == 0 || b[off] == '$'.code.toByte() || mark < 0) return plain
        val headEnd = b.indexOf(HEAD_END, mark, end).let { if (it < 0) end else it }
        val out = java.io.ByteArrayOutputStream(len)
        for (i in off until end) {
            val bareLineFeed = b[i] == '\n'.code.toByte() && i in mark until headEnd && b[i - 1] != '\r'.code.toByte()
            if (!bareLineFeed) out.write(b[i].toInt())
        }
        return out.toByteArray()
    }

    private class MendingSocket(host: String, port: Int) : Socket(host, port) {
        override fun getOutputStream(): OutputStream = object : FilterOutputStream(super.getOutputStream()) {
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(unwrap(b, off, len))
        }
    }

    /** For `RtspMediaSource.Factory.setSocketFactory`. media3 only ever asks for (host, port),
     *  and like the default factory this connects in the constructor. */
    val socketFactory: SocketFactory = object : SocketFactory() {
        override fun createSocket(host: String, port: Int): Socket = MendingSocket(host, port)
        override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket = createSocket(host, port)
        override fun createSocket(host: InetAddress, port: Int): Socket = createSocket(host.hostAddress.orEmpty(), port)
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket = createSocket(address, port)
    }
}
