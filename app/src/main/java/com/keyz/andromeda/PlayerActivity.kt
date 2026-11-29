package com.keyz.andromeda

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * Plays one live channel from the user's own playlist (see [Xtream]) full screen, with ExoPlayer, so a provider added
 * only to the Sports Hub plays without being set up in an IPTV app too. Built for hours of live sport: a deep buffer
 * once playing, a quick start, and it keeps going on its own. A stream that drops, ends, stalls or falls behind the
 * live edge is opened again (soon at first, then less often) until Back. Each address it is given is tried in turn
 * (the provider's plain stream first, then its HLS one) until one plays; after that, reconnecting stays on that one.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class PlayerActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private lateinit var surface: SurfaceView
    private lateinit var label: TextView
    private var urls: List<String> = emptyList()
    private var name = ""
    private var at = 0
    private var played = false // some address has shown a picture: from then on, problems reconnect to it
    private var tries = 0 // reconnects in a row without a picture
    private var stuckSince = 0L
    private var lastPos = -1L
    private var waiting = false // a reconnect is coming

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        urls = intent.getStringArrayExtra(EXTRA_URLS)?.toList().orEmpty()
        name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        if (urls.isEmpty()) return finish()
        surface = SurfaceView(this)
        label = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            setShadowLayer(8f, 0f, 0f, Color.BLACK)
            val pad = (32 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(surface, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            addView(label, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        })
    }

    override fun onStart() {
        super.onStart()
        if (urls.isEmpty()) return
        build()
        open()
        ui.postDelayed(watch, WATCH_MS)
    }

    override fun onStop() {
        super.onStop()
        ui.removeCallbacksAndMessages(null)
        player?.release()
        player = null
    }

    private fun build() {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
        // Starts after 2.5 s of video, then keeps up to a minute ahead so a slow moment on Wi-Fi never shows.
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 60_000, 2_500, 5_000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        player = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(http))
            .setLoadControl(load)
            .build().also { p ->
                p.setVideoSurfaceView(surface)
                p.playWhenReady = true
                p.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() = showing()

                    override fun onPlaybackStateChanged(state: Int) {
                        when (state) {
                            Player.STATE_BUFFERING -> if (played) say(getString(R.string.player_buffering))
                            Player.STATE_READY -> if (played) label.visibility = View.GONE
                            // A live stream that "ends" has dropped: open it again.
                            Player.STATE_ENDED -> trouble()
                            else -> {}
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        // Fell too far behind the live edge: jump back to live on the same stream.
                        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                            p.seekToDefaultPosition()
                            p.prepare()
                        } else trouble()
                    }

                    override fun onVideoSizeChanged(size: VideoSize) = fit(size)
                })
            }
    }

    /** Letterboxes the picture to its own shape. */
    private fun fit(size: VideoSize) {
        if (size.width == 0 || size.height == 0) return
        val parent = surface.parent as View
        val w = parent.width.toFloat()
        val h = parent.height.toFloat()
        if (w == 0f || h == 0f) return
        val ratio = size.width * size.pixelWidthHeightRatio / size.height
        val lp = surface.layoutParams
        if (w / h > ratio) { lp.height = h.toInt(); lp.width = (h * ratio).toInt() } else { lp.width = w.toInt(); lp.height = (w / ratio).toInt() }
        surface.layoutParams = lp
    }

    private fun open() {
        val p = player ?: return
        ui.removeCallbacks(retry)
        waiting = false
        stuckSince = 0L
        lastPos = -1L
        say(getString(if (played) R.string.player_reconnecting else R.string.player_tuning, name))
        val url = urls[at]
        p.setMediaItem(MediaItem.Builder().setUri(Uri.parse(url)).apply {
            if (url.substringBefore('?').endsWith(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build())
        p.prepare()
    }

    private fun showing() {
        played = true
        tries = 0
        label.visibility = View.GONE
    }

    private fun say(s: String) {
        label.text = s
        label.visibility = View.VISIBLE
    }

    /** The stream failed, ended or stalled: the next address while none has played, else the same one again. */
    private fun trouble() {
        if (waiting) return
        player?.stop()
        if (!played && at < urls.size - 1) { at++; return open() }
        if (!played && tries >= GIVE_UP) {
            say(getString(R.string.player_failed))
            return
        }
        if (!played) at = 0
        tries++
        say(getString(R.string.player_reconnecting, name))
        waiting = true
        ui.postDelayed(retry, minOf(1_000L * tries, 10_000L))
    }

    private val retry = Runnable { open() }

    /** Every few seconds: a picture that stopped moving for too long (a stream gone quiet without an error) reconnects. */
    private val watch: Runnable = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && p.playWhenReady && (played || p.playbackState == Player.STATE_BUFFERING)) {
                val now = System.currentTimeMillis()
                val pos = p.currentPosition
                if (p.playbackState == Player.STATE_READY && pos != lastPos) { lastPos = pos; stuckSince = 0L }
                else if (stuckSince == 0L) stuckSince = now
                else if (now - stuckSince > STALL_MS) { stuckSince = 0L; trouble() }
            }
            ui.postDelayed(this, WATCH_MS)
        }
    }

    companion object {
        private const val EXTRA_URLS = "urls"
        private const val EXTRA_NAME = "name"
        private const val WATCH_MS = 3_000L
        private const val STALL_MS = 20_000L
        // Rounds without any picture before saying the channel is not on (a game channel can be dark until near kickoff).
        private const val GIVE_UP = 3
        // Some providers turn away players they do not know; this is the name most IPTV players send.
        private const val USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"

        fun intent(ctx: Context, name: String, urls: List<String>): Intent =
            Intent(ctx, PlayerActivity::class.java).putExtra(EXTRA_NAME, name).putExtra(EXTRA_URLS, urls.toTypedArray())
    }
}
