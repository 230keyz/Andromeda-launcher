package com.keyz.andromeda

import android.media.MediaDataSource
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Streams a video over HTTPS for MediaPlayer. MediaPlayer's own network code runs outside the app and doesn't trust
 * the certificates the app adds (Apple's aerial server needs one, see network_security_config), so the app fetches the
 * bytes itself. Reads follow on from each other on one connection; a jump (the player looking for the index at the end
 * of the file, or looping back to the start) opens a new one from that point with a Range request.
 *
 * With [cache] (see SceneCache), what plays is also kept: bytes read in order from the start go into a .part file, so
 * the next start comes from storage, and once the whole video has played through, it becomes a complete copy. The
 * last few MB (where many videos keep their index) are fetched once and kept as well.
 */
internal class HttpMediaSource(private val url: String, cache: SceneCache.Entry? = null) : MediaDataSource() {
    private val cache = cache?.takeIf { SceneCache.claim(it) }
    private var conn: HttpURLConnection? = null
    private var input: InputStream? = null
    private var at = -1L // where the open connection's next byte is
    private var length = -1L
    private var local: RandomAccessFile? = null // the .part file (or, once complete, the full copy)
    private var localLength = 0L
    private var tail: ByteArray? = null
    private var closed = false

    init {
        this.cache?.let { c ->
            if (c.full.isFile) { local = RandomAccessFile(c.full, "r"); localLength = c.full.length(); length = localLength }
            else { local = RandomAccessFile(c.part, "rw"); localLength = c.part.length() }
            c.full.setLastModified(System.currentTimeMillis())
            c.part.setLastModified(System.currentTimeMillis())
        }
    }

    @Synchronized
    override fun getSize(): Long {
        if (length < 0) cache?.tail?.takeIf { it.length() > 8 }?.let { f ->
            RandomAccessFile(f, "r").use { length = it.readLong() }
        }
        if (length < 0) open(localLength)
        return length
    }

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (closed) throw IOException("closed")
        local?.let { f ->
            if (position < localLength) {
                f.seek(position)
                return f.read(buffer, offset, minOf(size.toLong(), localLength - position).toInt())
            }
        }
        if (getSize() in 0..position) return -1
        val c = cache
        if (c != null && length > SceneCache.TAIL * 2 && position >= length - SceneCache.TAIL) {
            val t = tail ?: loadTail(c).also { tail = it }
            val from = (position - (length - t.size)).toInt()
            val n = minOf(size, t.size - from)
            System.arraycopy(t, from, buffer, offset, n)
            return n
        }
        if (input == null || position != at) open(position)
        val n = input!!.read(buffer, offset, size)
        if (n < 0) return -1
        at += n
        local?.let { f ->
            if (position == localLength && c != null && !c.full.isFile) {
                f.seek(localLength)
                f.write(buffer, offset, n)
                localLength += n
                if (localLength == length) finish(c)
            }
        }
        return n
    }

    /** The whole video has been read: the .part file is complete, so it becomes the copy future plays use. */
    private fun finish(c: SceneCache.Entry) {
        try {
            local?.close()
            if (c.part.renameTo(c.full)) { local = RandomAccessFile(c.full, "r"); localLength = c.full.length() }
            else local = null
        } catch (_: IOException) { local = null }
    }

    private fun loadTail(c: SceneCache.Entry): ByteArray {
        if (c.tail.length() > 8) RandomAccessFile(c.tail, "r").use { f ->
            if (f.readLong() == length) return ByteArray((f.length() - 8).toInt()).also { f.readFully(it) }
        }
        val from = length - SceneCache.TAIL
        val conn = connect(from)
        val bytes = try { conn.inputStream.use { it.readBytes() } } finally { conn.disconnect() }
        if (bytes.size.toLong() != length - from) throw IOException("short tail")
        try {
            RandomAccessFile(c.tail, "rw").use { f -> f.setLength(0); f.writeLong(length); f.write(bytes) }
        } catch (_: IOException) {}
        return bytes
    }

    private fun connect(position: Long): HttpURLConnection {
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
        return c
    }

    private fun open(position: Long) {
        closeConnection()
        val c = connect(position)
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

    /** Reads on from the start until [until] bytes are kept (the prefetch of the next scene). */
    @Synchronized
    fun warm(until: Long) {
        val buf = ByteArray(256 * 1024)
        var pos = localLength
        while (!closed && pos < minOf(until, getSize())) {
            val n = readAt(pos, buf, 0, buf.size)
            if (n <= 0) break
            pos += n
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        closeConnection()
        try { local?.close() } catch (_: IOException) {}
        local = null
        cache?.let { SceneCache.release(it) }
    }

}
