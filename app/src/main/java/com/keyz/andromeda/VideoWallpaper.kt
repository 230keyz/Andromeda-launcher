package com.keyz.andromeda

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Build
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Videos stay in the wallpaper folder; no player runs after the home screen stops. A scene that isn't on disk plays
 * from [stream]'s address when it gives one ("Play without downloading").
 */
internal class VideoWallpaper(private val surface: SurfaceView, private val onFrame: () -> Unit, private val onError: () -> Unit,
                              private val stream: (String) -> android.media.MediaDataSource? = { null },
                              private val matchRate: () -> Boolean = { false }) : SurfaceHolder.Callback {
    private var player: MediaPlayer? = null
    private var file: File? = null
    private var active = false
    private var ready = false
    private var rendered = false // the player has shown a frame of the current file

    init { surface.holder.addCallback(this) }

    fun show(file: File, play: Boolean) {
        if (this.file != file) { release(); this.file = file }
        else if (play && rendered) onFrame() // same video, already on screen: the caller covered it with the picture again
        active = play
        surface.visibility = android.view.View.VISIBLE
        if (ready && active) start()
    }

    fun pause() {
        active = false
        release()
    }

    fun resume() {
        active = true
        if (ready) start()
    }

    fun clear() {
        pause()
        file = null
        surface.visibility = android.view.View.GONE
    }

    override fun surfaceCreated(holder: SurfaceHolder) { ready = true; if (active) start() }
    override fun surfaceDestroyed(holder: SurfaceHolder) { ready = false; release() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    private fun start() {
        val f = file ?: return onError()
        if (player != null) return
        // A scene not in the wallpaper folder: a complete copy kept from earlier plays, else streamed (and kept).
        val kept = if (f.isFile) null else SceneCache.full(surface.context, f.name)
        val source = if (f.isFile || kept != null) null else stream(f.name) ?: return onError()
        try {
            player = MediaPlayer().also { p ->
                p.setOnPreparedListener { it.isLooping = true; it.setVolume(0f, 0f); hintFrameRate(it); it.start() }
                p.setOnInfoListener { _, what, _ ->
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) { rendered = true; onFrame() }
                    false
                }
                p.setOnErrorListener { _, _, _ -> release(); onError(); true }
                if (source != null) p.setDataSource(source) else p.setDataSource((kept ?: f).path)
                p.setDisplay(surface.holder)
                p.prepareAsync()
            }
        } catch (_: Exception) {
            release()
            onError()
        }
    }

    private fun release() {
        if (player != null) clearFrameRate()
        player?.release(); player = null; rendered = false
    }

    /**
     * Tells the TV the video's own frame rate. Aerial scenes are mostly filmed at 24 or 25 frames a second; shown on a
     * 60 Hz screen, frames are held for uneven times and a slow camera move judders. Where the TV can change its rate
     * without a blink, it now does; with [matchRate] ("Smooth motion") it changes even if the screen blinks once.
     */
    private fun hintFrameRate(p: MediaPlayer) {
        if (Build.VERSION.SDK_INT < 30) return
        val fps = try {
            p.trackInfo.firstOrNull { it.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO }?.format?.let { f ->
                if (!f.containsKey(MediaFormat.KEY_FRAME_RATE)) null
                else try { f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() } catch (_: ClassCastException) { f.getFloat(MediaFormat.KEY_FRAME_RATE) }
            }
        } catch (_: Exception) { null } ?: return
        if (fps !in 10f..120f) return
        val s = surface.holder.surface
        if (!s.isValid) return
        try {
            if (Build.VERSION.SDK_INT >= 31) s.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                if (matchRate()) Surface.CHANGE_FRAME_RATE_ALWAYS else Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
            else s.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
        } catch (_: Exception) {}
    }

    private fun clearFrameRate() {
        if (Build.VERSION.SDK_INT < 30) return
        val s = surface.holder.surface
        if (s.isValid) try { s.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) } catch (_: Exception) {}
    }
}

/** Reject mislabeled files and videos outside the TV wallpaper size limit. */
internal fun validVideo(file: File): Boolean {
    if (!file.isFile || file.length() !in 1..VIDEO_LIMIT) return false
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(file.path)
        (0 until extractor.trackCount).any { index ->
            val format = extractor.getTrackFormat(index)
            format.getString(android.media.MediaFormat.KEY_MIME) in setOf("video/avc", "video/hevc") &&
                format.getInteger(android.media.MediaFormat.KEY_WIDTH) <= 1920 &&
                format.getInteger(android.media.MediaFormat.KEY_HEIGHT) <= 1080
        }
    } catch (_: Exception) { false } finally { extractor.release() }
}

internal const val VIDEO_LIMIT = 350L * 1024 * 1024

internal data class VideoScene(val source: String, val category: String, val name: String, val file: String, val url: String)

private var cachedScenes: List<VideoScene>? = null

internal fun parseVideoScenes(input: InputStream): List<VideoScene> {
    val list = mutableListOf<VideoScene>()
    GZIPInputStream(input).bufferedReader(Charsets.UTF_8).useLines { lines ->
        for (line in lines) {
            val parts = line.split('\t')
            if (parts.size >= 5) {
                list.add(VideoScene(parts[0], parts[1], parts[2], parts[3], parts[4]))
            }
        }
    }
    return list
}

internal fun videoScenes(context: Context): List<VideoScene> {
    cachedScenes?.let { return it }
    val list = try {
        context.resources.openRawResource(R.raw.video_scenes).use { parseVideoScenes(it) }
    } catch (_: Exception) { emptyList() }
    cachedScenes = list
    return list
}

/** Download on selection only. A partial or oversized file never replaces a saved video. */
internal fun downloadVideoScene(item: VideoScene, destination: File, cancelled: AtomicBoolean, progress: (Int) -> Unit): Boolean {
    val part = File(destination.parentFile, destination.name + ".part")
    var connection: HttpURLConnection? = null
    return try {
        connection = (URL(item.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 30_000
            instanceFollowRedirects = false
        }
        if (connection.responseCode != 200 || connection.contentLengthLong !in 1..VIDEO_LIMIT) return false
        val needed = connection.contentLengthLong + 20L * 1024 * 1024
        if (destination.parentFile?.let { it.usableSpace < needed } == true) return false
        var count = 0L
        var lastPercent = -1
        connection.inputStream.use { input ->
            part.outputStream().use { output ->
                val bytes = ByteArray(64 * 1024)
                while (true) {
                    if (cancelled.get()) return false
                    val n = input.read(bytes)
                    if (n < 0) break
                    count += n
                    if (count > VIDEO_LIMIT) return false
                    output.write(bytes, 0, n)
                    val percent = (count * 100 / connection.contentLengthLong).toInt()
                    if (percent != lastPercent) { progress(percent); lastPercent = percent }
                }
            }
        }
        if (cancelled.get() || !validVideo(part)) false else part.renameTo(destination)
    } catch (_: IOException) { false } finally { connection?.disconnect(); part.delete() }
}
