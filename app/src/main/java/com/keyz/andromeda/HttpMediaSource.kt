package com.keyz.andromeda

import android.media.MediaDataSource
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

private const val AHEAD = 32L shl 20 // how far ahead of the download a read waits for it, rather than fetching on its own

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
internal class HttpMediaSource(private val url: String, cache: SceneCache.Entry? = null, private val readAhead: Boolean = false) : MediaDataSource() {
    private val cache = cache?.takeIf { SceneCache.claim(it) }
    private var conn: HttpURLConnection? = null
    private var input: InputStream? = null
    private var at = -1L // where the open connection's next byte is
    private var length = -1L
    private var local: RandomAccessFile? = null // the .part file (or, once complete, the full copy)
    private var localLength = 0L
    private var tail: ByteArray? = null
    @Volatile private var closed = false
    // Read-ahead (playback only): a background download keeps filling the .part file ahead of the player, so a slow
    // moment on Wi-Fi is soaked up by what is already on the TV instead of making the picture stutter.
    private val lock = Object()
    @Volatile private var filled = -1L // the .part file's length while the download runs, -1 when none runs
    private var filler: Thread? = null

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
        if (readAhead && cache != null && !cache.full.isFile) {
            if (filler == null && filled < 0) startFiller()
            if (filled >= 0 && position >= localLength && position < filled + AHEAD) {
                // Wait for the download to reach this point (it is close), then read from storage.
                synchronized(lock) {
                    val until = System.currentTimeMillis() + 20_000
                    while (!closed && filled in 0..position && System.currentTimeMillis() < until) lock.wait(200)
                }
                val have = maxOf(filled, localLength)
                if (position < have) {
                    val f = reader ?: RandomAccessFile(if (cache.part.isFile) cache.part else cache.full, "r").also { reader = it }
                    f.seek(position)
                    return f.read(buffer, offset, minOf(size.toLong(), have - position).toInt())
                }
            }
        }
        if (stopped >= 0) { // the download ended (done, or cut short): read what it left from storage from now on
            reader?.let { local?.close(); local = it; reader = null }
            localLength = maxOf(localLength, stopped)
            stopped = -1
        }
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
            if (filler == null && position == localLength && c != null && !c.full.isFile) {
                f.seek(localLength)
                f.write(buffer, offset, n)
                localLength += n
                if (localLength == length) finish(c)
            }
        }
        return n
    }

    private var reader: RandomAccessFile? = null
    @Volatile private var stopped = -1L // set once the download ends: how much of the file is now on the TV

    private fun startFiller() {
        val c = cache ?: return
        val start = localLength
        val total = getSize()
        if (total <= 0 || start >= total) return
        // The player's own handle stops writing; the download owns the .part file from here.
        try { local?.close() } catch (_: IOException) {}
        local = RandomAccessFile(c.part, "r")
        filled = start
        filler = Thread({
            var conn: HttpURLConnection? = null
            try {
                conn = connect(start)
                RandomAccessFile(c.part, "rw").use { out ->
                    out.seek(start)
                    val buf = ByteArray(256 * 1024)
                    var pos = start
                    conn.inputStream.use { input ->
                        while (!closed && pos < total) {
                            if (pos % (64L shl 20) < buf.size && c.part.usableSpace < SceneCache.SPARE) break // TV nearly full
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            pos += n
                            synchronized(lock) { filled = pos; lock.notifyAll() }
                        }
                    }
                }
                // Open handles keep reading the same file after the rename.
                if (!closed && filled == total) c.part.renameTo(c.full)
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
                synchronized(lock) {
                    stopped = if (c.full.isFile) c.full.length() else c.part.length()
                    filled = -1
                    lock.notifyAll()
                }
            }
        }, "scene-download").apply { isDaemon = true; start() }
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
        synchronized(lock) { lock.notifyAll() }
        closeConnection()
        try { reader?.close() } catch (_: IOException) {}
        try { local?.close() } catch (_: IOException) {}
        local = null
        cache?.let { SceneCache.release(it) }
    }

}
