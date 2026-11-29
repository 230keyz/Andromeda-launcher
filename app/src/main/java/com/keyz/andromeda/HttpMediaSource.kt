package com.keyz.andromeda

import android.media.MediaDataSource
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Streams a video over HTTPS for MediaPlayer without saving it. MediaPlayer's own network code runs outside the app
 * and doesn't trust the certificates the app adds (Apple's aerial server needs one, see network_security_config), so
 * the app fetches the bytes itself. Reads follow on from each other on one connection; a jump (the player looking for
 * the index at the end of the file, or looping back to the start) opens a new one from that point with a Range request.
 */
internal class HttpMediaSource(private val url: String) : MediaDataSource() {
    private var conn: HttpURLConnection? = null
    private var input: InputStream? = null
    private var at = -1L // where the open connection's next byte is
    private var length = -1L

    @Synchronized
    override fun getSize(): Long {
        if (length < 0) open(0)
        return length
    }

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (length >= 0 && position >= length) return -1
        if (input == null || position != at) open(position)
        val n = input!!.read(buffer, offset, size)
        if (n < 0) return -1
        at += n
        return n
    }

    private fun open(position: Long) {
        closeConnection()
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 30_000
            if (position > 0) setRequestProperty("Range", "bytes=$position-")
        }
        val code = c.responseCode
        if (code != 200 && code != 206) { c.disconnect(); throw IOException("HTTP $code") }
        if (position > 0 && code != 206) { c.disconnect(); throw IOException("no range support") }
        if (length < 0) {
            length = if (code == 206) c.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1
                else c.contentLengthLong
        }
        conn = c
        input = c.inputStream.buffered(256 * 1024)
        at = position
    }

    private fun closeConnection() {
        try { input?.close() } catch (_: IOException) {}
        conn?.disconnect()
        input = null
        conn = null
        at = -1
    }

    @Synchronized
    override fun close() = closeConnection()
}
