package com.keyz.andromeda

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * The user's own IPTV playlists, read over the Xtream API of each provider they add once (from their phone, or typed:
 * the provider's link holds the server, username and password).
 * Every settings backup carries them, and restoring one adds them, so a new box needs no typing.
 * The Sports Hub searches its live channel names for a game's teams ("NFL 07: 1pm Giants at Colts"): IPTV apps keep
 * most of their channels to themselves, so the TV's guide alone rarely has them. The details stay in their own
 * preferences file on the TV; the channel list is kept in the cache for six hours.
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

    /** One provider's Xtream details: what the IPTV apps on the TV use too. */
    class Provider(val server: String, val user: String, val pass: String, val name: String = "") {
        /** What the hub calls it: the name they gave it, else the server's address. */
        val label get() = name.ifEmpty { server.substringAfter("://") }
    }

    /** Every provider added, oldest first. */
    fun providers(ctx: Context): List<Provider> {
        val p = prefs(ctx)
        return try {
            val a = JSONArray(p.getString("providers", "[]"))
            (0 until a.length()).mapNotNull { i ->
                a.optJSONObject(i)?.let { Provider(it.optString("server"), it.optString("user"), it.optString("pass"), it.optString("name")) }
            }.filter { it.server.isNotEmpty() && it.user.isNotEmpty() && it.pass.isNotEmpty() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun ready(ctx: Context) = providers(ctx).isNotEmpty()

    /** Adds [p], or replaces the one with the same server and username (a new password). */
    fun add(ctx: Context, p: Provider) {
        val fixed = Provider(hubXtreamServer(p.server), p.user.trim(), p.pass, p.name.trim())
        save(ctx, providers(ctx).filterNot { it.server == fixed.server && it.user == fixed.user } + fixed)
    }

    fun remove(ctx: Context, at: Int) = save(ctx, providers(ctx).filterIndexed { i, _ -> i != at })

    private fun save(ctx: Context, list: List<Provider>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("server", it.server).put("user", it.user).put("pass", it.pass).put("name", it.name)) }
        prefs(ctx).edit().putString("providers", a.toString()).apply()
        kept = null
        keptAt = 0L
        file(ctx).delete()
    }

    private fun file(ctx: Context) = File(ctx.cacheDir, "xtream-live.tsv")

    private fun backupFile(settings: File) = File(settings.parentFile, "sports-hub-playlists.json")

    /** Next to every settings backup: the providers, so a box set up from it feeds the Sports Hub right away. */
    fun saveBackup(ctx: Context, settings: File) {
        val f = backupFile(settings)
        if (!ready(ctx)) { f.delete(); return }
        f.writeText(prefs(ctx).getString("providers", "[]").orEmpty())
    }

    /** Restoring a backup adds the providers saved with it (a new TV set up from it gets them without typing). */
    fun loadBackup(ctx: Context, settings: File) {
        val f = backupFile(settings).takeIf { it.isFile && it.length() in 1..262_144L } ?: return
        val a = JSONArray(f.readText())
        for (i in 0 until a.length()) a.optJSONObject(i)?.let {
            val p = Provider(it.optString("server"), it.optString("user"), it.optString("pass"), it.optString("name"))
            if (hubXtreamServer(p.server).substringAfter("://").isNotEmpty() && p.user.isNotEmpty() && p.pass.isNotEmpty()) add(ctx, p)
        }
    }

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
            // Below the screen: on a slow TV box this work must never starve the remote's key presses.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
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
            return f.useLines { lines -> lines.mapNotNull { line -> line.split('\t').takeIf { it.size == 3 }?.let { Stream(it[0], it[1], it[2]) } }.toList() }
        }
        val out = ArrayList<Stream>()
        var read = 0
        for (p in providers(ctx)) {
            try {
                out += streams(p)
                read++
            } catch (e: Exception) {
                android.util.Log.w("Andromeda", "playlist ${p.label} failed ($e)")
            }
        }
        if (read == 0) throw java.io.IOException("no playlist could be read")
        f.bufferedWriter().use { w -> out.forEach { w.write("${it.name}\t${it.group}\t${it.url}\n") } }
        return out
    }

    private fun streams(p: Provider): List<Stream> {
        val api = "${p.server}/player_api.php?username=${enc(p.user)}&password=${enc(p.pass)}"
        val groups = HashMap<String, String>()
        JSONArray(get("$api&action=get_live_categories")).let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { groups[it.optString("category_id")] = it.optString("category_name") }
        }
        val out = ArrayList<Stream>()
        // Read as it arrives, keeping only three fields: a big playlist's list is tens of MB as one piece of text.
        open("$api&action=get_live_streams") { input ->
            android.util.JsonReader(input.bufferedReader()).use { r ->
                r.beginArray()
                while (r.hasNext()) {
                    var name = ""
                    var id = ""
                    var cat = ""
                    r.beginObject()
                    while (r.hasNext()) {
                        val key = r.nextName()
                        if (r.peek() == android.util.JsonToken.NULL) { r.nextNull(); continue }
                        when (key) {
                            "name" -> name = if (r.peek() == android.util.JsonToken.STRING) r.nextString() else { r.skipValue(); "" }
                            "stream_id" -> id = if (r.peek() == android.util.JsonToken.STRING || r.peek() == android.util.JsonToken.NUMBER) r.nextString() else { r.skipValue(); "" }
                            "category_id" -> cat = if (r.peek() == android.util.JsonToken.STRING || r.peek() == android.util.JsonToken.NUMBER) r.nextString() else { r.skipValue(); "" }
                            else -> r.skipValue()
                        }
                    }
                    r.endObject()
                    name = name.replace('\t', ' ').replace('\n', ' ').trim()
                    if (name.isEmpty() || id.isEmpty()) continue
                    out += Stream(name, groups[cat].orEmpty().replace('\t', ' ').replace('\n', ' '),
                        "${p.server}/live/${enc(p.user)}/${enc(p.pass)}/$id.ts")
                }
                r.endArray()
            }
        }
        return out
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): String = open(url) { it.bufferedReader().readText() }

    private fun <T> open(url: String, read: (java.io.InputStream) -> T): T {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "Andromeda")
        }
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            return c.inputStream.use(read)
        } finally {
            c.disconnect()
        }
    }

    /** Where [s] plays, best first: the provider's own stream (.ts), then its HLS one, which some providers prefer. */
    fun urls(s: Stream): List<String> =
        if (s.url.endsWith(".ts")) listOf(s.url, s.url.removeSuffix(".ts") + ".m3u8") else listOf(s.url)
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

/**
 * A provider's link, as their welcome message gives it ("http://host:8080/get.php?username=U&password=P&type=m3u"),
 * as (server, username, password); null when it does not hold all three.
 */
internal fun hubXtreamLink(link: String): Triple<String, String, String>? {
    val t = link.trim()
    if (t.isEmpty() || t.any { it.isWhitespace() }) return null
    val query = t.substringAfter('?', "")
    val q = query.split('&').mapNotNull { kv ->
        val k = kv.substringBefore('=', "")
        if (k.isEmpty()) null else k.lowercase() to java.net.URLDecoder.decode(kv.substringAfter('='), "UTF-8")
    }.toMap()
    val user = q["username"].orEmpty()
    val pass = q["password"].orEmpty()
    val server = hubXtreamServer(t)
    if (user.isEmpty() || pass.isEmpty() || server.substringAfter("://").isEmpty()) return null
    return Triple(server, user, pass)
}
