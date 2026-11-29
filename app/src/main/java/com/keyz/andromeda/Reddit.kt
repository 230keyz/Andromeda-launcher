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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wallpapers from a subreddit ("rd_sub", r/at4k_wallpapers by default): a random wide picture from the subreddit's top
 * posts of the month, changed as often as "Change every" says. Reads Reddit's public JSON listing, with no account.
 * Adult (NSFW) posts, videos and pictures narrower than 1600 px or taller than wide are skipped; a gallery offers its
 * first wide picture. When the month has none, the year's and then all-time top posts are tried.
 * Reddit can limit or block apps that read it without signing in; then the last picture stays and [onFailed] says why.
 */
internal object Reddit {
    /** The wallpaper choice, next to [Bing.CHOICE] and [Wallhaven.CHOICE]. */
    const val CHOICE = "reddit"

    /** Subreddits offered in settings, without the "r/". */
    val SUBREDDITS = listOf("at4k_wallpapers", "wallpaper", "wallpapers", "spaceporn", "EarthPorn", "CityPorn", "MinimalWallpaper")
    const val DEFAULT_SUB = "at4k_wallpapers"

    @Volatile
    var onChanged: (() -> Unit)? = null

    /** Called on the main thread when no picture could be fetched, with a short reason. */
    @Volatile
    var onFailed: ((String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue())
    private val inFlight = AtomicBoolean(false)
    private val lock = Any()
    private val IMAGE_HOSTS = setOf("i.redd.it", "i.imgur.com", "preview.redd.it")

    fun file(c: Context) = File(c.filesDir, "reddit.img")

    fun subreddit(prefs: SharedPreferences) = prefs.getString("rd_sub", DEFAULT_SUB)!!.takeIf { it in SUBREDDITS } ?: DEFAULT_SUB

    private fun used(prefs: SharedPreferences) = prefs.getString("wp_light", null) == CHOICE || prefs.getString("wp_dark", null) == CHOICE

    /** Like [Wallhaven.refresh]: a new picture every [everyMinutes], or now when [force]. */
    fun refresh(c: Context, prefs: SharedPreferences, everyMinutes: Int, force: Boolean = false) {
        if (!used(prefs)) return
        val now = System.currentTimeMillis()
        val have = file(c).exists()
        val wait = if (have) everyMinutes * 60_000L else 60_000L
        if (!force && now - prefs.getLong(if (have) "rd_at" else "rd_try", 0) < wait) return
        prefs.edit().putLong("rd_try", now).apply()
        if (!inFlight.compareAndSet(false, true)) return
        val sub = subreddit(prefs)
        val last = prefs.getString("rd_last", null)
        worker.execute {
            try {
                val id = download(c, sub, last)
                synchronized(lock) {
                    if (!used(prefs)) file(c).delete()
                    else {
                        prefs.edit().putLong("rd_at", System.currentTimeMillis()).putString("rd_last", id).apply()
                        main.post { onChanged?.invoke() }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("Andromeda", "Reddit picture failed ($e)") // the last picture stays
                val why = e.message ?: e.javaClass.simpleName
                main.post { onFailed?.invoke(why) }
            } finally {
                inFlight.set(false)
            }
        }
    }

    fun dropIfUnused(c: Context, prefs: SharedPreferences) = synchronized(lock) {
        if (used(prefs)) return@synchronized
        file(c).delete()
        prefs.edit().remove("rd_at").remove("rd_try").remove("rd_last").apply()
        if (!inFlight.get()) File(c.filesDir, "reddit.part").delete()
    }

    /** A new subreddit: forget the picture's age so the next refresh fetches one from it. */
    fun setSubreddit(prefs: SharedPreferences, sub: String) {
        prefs.edit().putString("rd_sub", sub).remove("rd_at").remove("rd_last").apply()
    }

    /** Downloads a random suitable picture other than [last]; returns its post id. */
    private fun download(c: Context, sub: String, last: String?): String {
        var picks = emptyList<Pair<String, String>>()
        for (span in listOf("month", "year", "all")) {
            picks = candidates(sub, span).filter { it.first != last }
            if (picks.isNotEmpty()) break
        }
        if (picks.isEmpty()) throw IOException("no wide pictures in r/$sub")
        val (id, url) = picks.random()
        val part = File(c.filesDir, "reddit.part")
        try {
            val conn = connect(url)
            val copied = conn.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
            if (conn.contentEncoding == null && conn.contentLengthLong.let { it >= 0 && it != copied }) throw IOException("cut short")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(part.path, bounds)
            if (bounds.outWidth <= 0 || !part.renameTo(file(c))) throw IOException("not a picture")
        } finally {
            part.delete()
        }
        return id
    }

    /** (post id, picture address) for each wide, safe picture among r/[sub]'s top posts of [span]. */
    private fun candidates(sub: String, span: String): List<Pair<String, String>> {
        val conn = connect("https://www.reddit.com/r/$sub/top.json?t=$span&limit=100&raw_json=1")
        val code = conn.responseCode
        if (code != 200) throw IOException(if (code == 403 || code == 429) "Reddit blocked the request ($code)" else "Reddit answered $code")
        val listing = JSONObject(conn.inputStream.use { it.readBytes().decodeToString() }).getJSONObject("data").getJSONArray("children")
        return (0 until listing.length()).mapNotNull { i ->
            val post = listing.getJSONObject(i).optJSONObject("data") ?: return@mapNotNull null
            if (post.optBoolean("over_18") || post.optBoolean("is_video")) return@mapNotNull null
            val id = post.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (post.optBoolean("is_gallery")) return@mapNotNull galleryPicture(post)?.let { id to it }
            val url = post.optString("url")
            val size = post.optJSONObject("preview")?.optJSONArray("images")?.optJSONObject(0)?.optJSONObject("source")
            if (!wide(size?.optInt("width") ?: 0, size?.optInt("height") ?: 0)) return@mapNotNull null
            when {
                picture(url) -> id to url
                // A link post (to a site, or a page) still has Reddit's own copy of the picture.
                picture(size?.optString("url").orEmpty()) -> id to size!!.optString("url")
                else -> null
            }
        }
    }

    /** The first wide picture of a gallery post, from its media_metadata. */
    private fun galleryPicture(post: JSONObject): String? {
        val meta = post.optJSONObject("media_metadata") ?: return null
        val order = post.optJSONObject("gallery_data")?.optJSONArray("items")?.let { items ->
            (0 until items.length()).mapNotNull { items.optJSONObject(it)?.optString("media_id") }
        } ?: meta.keys().asSequence().toList()
        for (key in order) {
            val item = meta.optJSONObject(key) ?: continue
            if (item.optString("status") != "valid" || item.optString("e") != "Image") continue
            val s = item.optJSONObject("s") ?: continue
            val url = s.optString("u")
            if (wide(s.optInt("x"), s.optInt("y")) && picture(url)) return url
        }
        return null
    }

    private fun wide(w: Int, h: Int) = w >= 1600 && w > h // phone and square pictures don't fill a TV

    private fun picture(url: String): Boolean {
        val address = try { URL(url) } catch (e: Exception) { return false }
        if (address.protocol != "https" || address.host !in IMAGE_HOSTS) return false
        val path = address.path.lowercase()
        return path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") || path.endsWith(".webp")
    }

    private fun connect(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 8000
        readTimeout = 30000
        // Reddit asks for a descriptive User-Agent and blocks generic ones.
        setRequestProperty("User-Agent", "android:com.keyz.andromeda:v1 (Andromeda TV launcher)")
    }
}
