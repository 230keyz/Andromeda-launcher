package com.keyz.andromeda

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * The user's own IPTV playlist, read over the Xtream API they type in once on the TV (server, username, password).
 * The Sports Hub searches its live channel names for a game's teams ("NFL 07: 1pm Giants at Colts"): IPTV apps keep
 * most of their channels to themselves, so the TV's guide alone rarely has them. The details stay in their own
 * preferences file on the TV, never in settings exports; the channel list is kept in the cache for six hours.
 */
internal object Xtream {
    /** One live channel: its [name], its playlist [group], and the address that plays it. */
    class Stream(val name: String, val group: String, val url: String)

    private const val PREFS = "xtream"
    private const val KEPT = 6 * 3_600_000L
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var kept: List<Stream>? = null
    @Volatile private var keptAt = 0L
    @Volatile private var loading = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun server(ctx: Context): String = prefs(ctx).getString("server", "").orEmpty()
    fun user(ctx: Context): String = prefs(ctx).getString("user", "").orEmpty()
    fun hasPassword(ctx: Context) = prefs(ctx).getString("pass", "").orEmpty().isNotEmpty()
    fun ready(ctx: Context) = server(ctx).isNotEmpty() && user(ctx).isNotEmpty() && hasPassword(ctx)

    /** Saves one detail ("server", "user" or "pass") and drops the channels read with the old ones. */
    fun set(ctx: Context, key: String, value: String) {
        val v = if (key == "server") hubXtreamServer(value) else value.trim()
        prefs(ctx).edit().putString(key, v).apply()
        forget(ctx)
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().clear().apply()
        forget(ctx)
    }

    private fun forget(ctx: Context) {
        kept = null
        keptAt = 0L
        file(ctx).delete()
    }

    private fun file(ctx: Context) = File(ctx.cacheDir, "xtream-live.tsv")

    /** The kept channels, without asking (empty until [load] has run, or with no playlist). */
    fun known(): List<Stream> = kept.orEmpty()

    /**
     * Reads the channel list when it is older than six hours (from the cache first, then the server), and calls
     * [done] on the main thread with it: null when the playlist could not be read, empty with no playlist set.
     */
    fun load(ctx: Context, force: Boolean = false, done: (List<Stream>?) -> Unit = {}) {
        if (!ready(ctx)) return done(emptyList())
        val now = System.currentTimeMillis()
        kept?.takeIf { !force && now - keptAt < KEPT }?.let { return done(it) }
        if (loading) return
        loading = true
        val app = ctx.applicationContext
        Thread {
            val list = try {
                read(app, force)
            } catch (e: Exception) {
                android.util.Log.w("Andromeda", "playlist failed ($e)")
                null
            }
            if (list != null) { kept = list; keptAt = System.currentTimeMillis() }
            loading = false
            main.post { done(list) }
        }.start()
    }

    private fun read(ctx: Context, force: Boolean): List<Stream> {
        val f = file(ctx)
        if (!force && f.exists() && System.currentTimeMillis() - f.lastModified() < KEPT) {
            return f.readLines().mapNotNull { line -> line.split('\t').takeIf { it.size == 3 }?.let { Stream(it[0], it[1], it[2]) } }
        }
        val server = server(ctx)
        val user = user(ctx)
        val pass = prefs(ctx).getString("pass", "").orEmpty()
        val api = "$server/player_api.php?username=${enc(user)}&password=${enc(pass)}"
        val groups = HashMap<String, String>()
        JSONArray(get("$api&action=get_live_categories")).let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { groups[it.optString("category_id")] = it.optString("category_name") }
        }
        val out = ArrayList<Stream>()
        JSONArray(get("$api&action=get_live_streams")).let { a ->
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val name = o.optString("name").replace('\t', ' ').replace('\n', ' ').trim()
                val id = o.optString("stream_id")
                if (name.isEmpty() || id.isEmpty()) continue
                out += Stream(name, groups[o.optString("category_id")].orEmpty().replace('\t', ' '), "$server/live/${enc(user)}/${enc(pass)}/$id.ts")
            }
        }
        f.writeText(out.joinToString("\n") { "${it.name}\t${it.group}\t${it.url}" })
        return out
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): String {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "Andromeda")
        }
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** Plays [s] in [pkg] when given (the user's IPTV player), else in whichever video player the TV offers. */
    fun play(s: Stream, pkg: String?): Intent =
        Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(s.url), "video/*").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply {
            if (pkg != null) setPackage(pkg)
        }
}

/** "myhost.tv:8080/" or "http://myhost.tv:8080/get.php?..." as "http://myhost.tv:8080": the part Xtream calls are made on. */
internal fun hubXtreamServer(typed: String): String {
    var s = typed.trim().trimEnd('/')
    if (s.isEmpty()) return ""
    if (!s.contains("://")) s = "http://$s"
    val scheme = s.substringBefore("://")
    val rest = s.substringAfter("://").substringBefore('/').substringBefore('?')
    return "$scheme://$rest"
}
