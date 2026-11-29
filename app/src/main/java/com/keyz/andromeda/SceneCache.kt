package com.keyz.andromeda

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Makes streamed live wallpapers start fast. For each scene it keeps, in the app's cache folder:
 * - a still picture of its first frame (.jpg), shown the moment the scene is picked, while the video gets going;
 * - the start of the video (.part), so playing starts from storage, growing as it plays, until it is
 *   a complete copy that plays with no network at all;
 * - the end of the video (.tail), where many videos keep the index the player reads first.
 * The scene after the one on show gets its picture and first [HEAD] bytes in the background, so Next is quick.
 * The whole folder stays under [LIMIT] (oldest scenes go first) and never takes the TV's last [SPARE] bytes.
 */
internal object SceneCache {
    const val HEAD = 16L shl 20
    const val TAIL = 4L shl 20
    private const val LIMIT = 2L shl 30
    private const val SPARE = 1L shl 30

    class Entry(val name: String, val part: File, val full: File, val tail: File, val poster: File)

    private val busy = ConcurrentHashMap.newKeySet<String>()

    /** One reader at a time writes a scene's files; a second one just streams. */
    fun claim(e: Entry) = busy.add(e.name)
    fun release(e: Entry) { busy.remove(e.name) }

    private fun dir(c: Context) = File(c.externalCacheDir ?: c.cacheDir, "scenes").apply { mkdirs() }

    fun entry(c: Context, file: String): Entry {
        val d = dir(c)
        return Entry(file, File(d, "$file.part"), File(d, file), File(d, "$file.tail"), File(d, "$file.jpg"))
    }

    /** A complete copy kept from earlier plays, or null. */
    fun full(c: Context, file: String): File? = entry(c, file).full.takeIf { it.isFile }

    /** IO thread. The scene's first frame, read once over the network (from what is already kept, if any) and kept. */
    fun poster(c: Context, scene: VideoScene, w: Int, h: Int): Bitmap? {
        val e = entry(c, scene.file)
        if (e.poster.isFile) BitmapFactory.decodeFile(e.poster.path)?.let { e.poster.setLastModified(System.currentTimeMillis()); return it }
        val source = HttpMediaSource(scene.url, e)
        val r = MediaMetadataRetriever()
        return try {
            if (e.full.isFile) r.setDataSource(e.full.path) else r.setDataSource(source)
            val at = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            val frame = if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(0, at, w, h)
                else r.getFrameAtTime(0, at)?.let { f -> if (f.width <= w) f else Bitmap.createScaledBitmap(f, w, maxOf(1, f.height * w / f.width), true).also { f.recycle() } }
            frame?.also { f -> e.poster.outputStream().use { f.compress(Bitmap.CompressFormat.JPEG, 88, it) } }
        } catch (_: Exception) {
            null
        } finally {
            try { r.release() } catch (_: Exception) {}
            source.close()
        }
    }

    /** IO thread. Gets [scene] ready to start at once: its still picture, its first [HEAD] bytes and its end. */
    fun prefetch(c: Context, scene: VideoScene, w: Int, h: Int, keep: Set<String>) {
        val e = entry(c, scene.file)
        if (e.name in busy) return
        poster(c, scene, w, h)?.recycle()
        if (!e.full.isFile && e.part.length() < HEAD) {
            val source = HttpMediaSource(scene.url, e)
            try { source.warm(HEAD) } catch (_: Exception) {} finally { source.close() }
        }
        trim(c, keep + scene.file)
    }

    /** Oldest scenes go first, until the folder fits; the ones in [keep] or in use stay. */
    fun trim(c: Context, keep: Set<String>) {
        val d = dir(c)
        val files = d.listFiles()?.toList().orEmpty()
        val limit = minOf(LIMIT, files.sumOf { it.length() } + d.usableSpace - SPARE).coerceAtLeast(0)
        val groups = files.groupBy { f -> listOf(".part", ".tail", ".jpg").fold(f.name) { n, s -> n.removeSuffix(s) } }
        var total = files.sumOf { it.length() }
        for ((name, group) in groups.entries.sortedBy { (_, g) -> g.maxOf { it.lastModified() } }) {
            if (total <= limit) break
            if (name in keep || name in busy) continue
            group.forEach { total -= it.length(); it.delete() }
        }
    }
}
