package com.keyz.andromeda

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wallpapers from wallhaven.cc: a random safe-for-work 16:9 picture on the chosen topic ("wh_query"), changed as often
 * as "Change every" says. Uses Wallhaven's public search API, which needs no key for safe-for-work pictures.
 * Like [Bing], one picture is kept on disk, nothing runs in the background, and offline the last picture stays.
 */
internal object Wallhaven {
    /** The wallpaper choice, next to [Bing.CHOICE], "pack:…", "file:…" and "folder:…". */
    const val CHOICE = "wallhaven"

    /** Topic key to search words. The key is stored; the label comes from the topic name itself. */
    val TOPICS = linkedMapOf(
        "space" to "space", "galaxy" to "galaxy", "nebula" to "nebula", "planets" to "planet",
        "nature" to "nature", "mountains" to "mountains", "ocean" to "ocean", "city" to "cityscape",
        "abstract" to "abstract", "minimal" to "minimalism", "cars" to "cars", "anime" to "anime",
        "random" to "",
    )
    const val DEFAULT_TOPIC = "space"

    @Volatile
    var onChanged: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue())
    private val inFlight = AtomicBoolean(false)
    private val lock = Any()

    fun file(c: Context) = File(c.filesDir, "wallhaven.img")

    fun topic(prefs: SharedPreferences) = prefs.getString("wh_query", DEFAULT_TOPIC)!!.takeIf { it in TOPICS } ?: DEFAULT_TOPIC

    private fun used(prefs: SharedPreferences) = prefs.getString("wp_light", null) == CHOICE || prefs.getString("wp_dark", null) == CHOICE

    /**
     * Fetches a new picture when a wallpaper uses Wallhaven and [everyMinutes] have passed since the last one (a minute
     * apart while there is none yet). [force] fetches now: the source or its topic was just chosen.
     */
    fun refresh(c: Context, prefs: SharedPreferences, everyMinutes: Int, force: Boolean = false) {
        if (!used(prefs)) return
        val now = System.currentTimeMillis()
        val have = file(c).exists()
        val wait = if (have) everyMinutes * 60_000L else 60_000L
        if (!force && now - prefs.getLong(if (have) "wh_at" else "wh_try", 0) < wait) return
        prefs.edit().putLong("wh_try", now).apply()
        if (!inFlight.compareAndSet(false, true)) return
        val query = TOPICS.getValue(topic(prefs))
        worker.execute {
            try {
                download(c, query)
                synchronized(lock) {
                    if (!used(prefs)) file(c).delete()
                    else {
                        prefs.edit().putLong("wh_at", System.currentTimeMillis()).apply()
                        main.post { onChanged?.invoke() }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("Andromeda", "Wallhaven picture failed ($e)") // logged only: the last picture stays
            } finally {
                inFlight.set(false)
            }
        }
    }

    /** No wallpaper uses it any more: the picture and its timestamps go. */
    fun dropIfUnused(c: Context, prefs: SharedPreferences) = synchronized(lock) {
        if (used(prefs)) return@synchronized
        file(c).delete()
        prefs.edit().remove("wh_at").remove("wh_try").apply()
        if (!inFlight.get()) File(c.filesDir, "wallhaven.part").delete()
    }

    /** A new topic: forget the picture's age so the next refresh fetches one on that topic. */
    fun setTopic(prefs: SharedPreferences, topic: String) {
        prefs.edit().putString("wh_query", topic).remove("wh_at").apply()
    }

    private fun download(c: Context, query: String) {
        val q = URLEncoder.encode(query, "UTF-8")
        // categories=110: general and anime, not people. purity=100: safe for work only, the one level without an API key.
        val search = "https://wallhaven.cc/api/v1/search?q=$q&categories=110&purity=100&atleast=1920x1080&ratios=16x9&sorting=random"
        val data = JSONObject(connect(search).inputStream.use { it.readBytes().decodeToString() }).getJSONArray("data")
        if (data.length() == 0) throw IOException("no pictures for \"$query\"")
        val path = data.getJSONObject(0).getString("path")
        val host = URL(path).host
        if (URL(path).protocol != "https" || !(host == "wallhaven.cc" || host.endsWith(".wallhaven.cc"))) throw IOException("unexpected picture address")
        val part = File(c.filesDir, "wallhaven.part")
        try {
            val conn = connect(path)
            val copied = conn.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
            if (conn.contentEncoding == null && conn.contentLengthLong.let { it >= 0 && it != copied }) throw IOException("cut short")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(part.path, bounds)
            if (bounds.outWidth <= 0 || !part.renameTo(file(c))) throw IOException("not a picture")
        } finally {
            part.delete()
        }
    }

    private fun connect(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 8000
        readTimeout = 30000
        setRequestProperty("User-Agent", "Andromeda-Launcher")
    }
}
