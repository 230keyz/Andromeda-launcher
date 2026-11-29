package com.keyz.andromeda

import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.os.Handler
import android.os.Looper

/**
 * What the TV's own guide (Android's TV provider) knows about channels, for the Sports Hub's one-press Watch: the live
 * channels of apps that add them to the TV (Live Channels, some IPTV apps), and the cards of the rows apps put on the
 * home screen (an IPTV app's Favourites row: each card opens that channel). Each comes with the intent that opens it.
 * Android shows only what each app shares, so on many TVs this is empty; then the hub opens the app instead.
 */
internal object TvGuide {
    /** A channel to open: its [name] as the app wrote it ("US: ESPN HD"), the app's [pkg], and how to open it. */
    class Channel(val name: String, val pkg: String, val intent: Intent)

    /** A guide entry for a game: what the guide calls it, and the channel it is on. */
    class Show(val title: String, val channel: Channel)

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var kept: List<Channel>? = null
    @Volatile private var keptAt = 0L

    /** Every channel the guide shares, read once every ten minutes at most. [done] runs on the main thread. */
    fun channels(ctx: Context, done: (List<Channel>) -> Unit) {
        kept?.takeIf { System.currentTimeMillis() - keptAt < 10 * 60_000L }?.let { return done(it) }
        val app = ctx.applicationContext
        Thread {
            // Below the screen: on a slow TV box this work must never starve the remote's key presses.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val list = read(app)
            kept = list
            keptAt = System.currentTimeMillis()
            main.post { done(list) }
        }.start()
    }

    /** Drops the kept list, so the next [channels] reads the guide again. */
    fun forget() { keptAt = 0L }

    /** The kept list, without asking again (empty until [channels] has run). */
    fun known(): List<Channel> = kept.orEmpty()

    private fun read(ctx: Context): List<Channel> = try {
        val out = ArrayList<Channel>()
        val cr = ctx.contentResolver
        cr.query(TvContract.Channels.CONTENT_URI,
            arrayOf("_id", "display_name", "package_name", "type", "app_link_intent_uri", "browsable"), null, null, null)?.use { c ->
            fun str(col: String) = c.getColumnIndex(col).let { if (it < 0 || c.isNull(it)) null else c.getString(it) }
            while (c.moveToNext()) {
                val id = c.getLong(c.getColumnIndexOrThrow("_id"))
                val pkg = str("package_name") ?: continue
                if (pkg == ctx.packageName) continue
                if (str("type") == TvContract.Channels.TYPE_PREVIEW) {
                    // A home-screen row: its cards are the channels (or shows) it offers.
                    out += cards(ctx, id, pkg)
                } else {
                    val name = str("display_name") ?: continue
                    val intent = str("app_link_intent_uri")?.let(::parse) ?: Intent(Intent.ACTION_VIEW, TvContract.buildChannelUri(id))
                    out += Channel(name, pkg, intent)
                }
            }
        }
        out
    } catch (e: Exception) {
        android.util.Log.w("Andromeda", "tv guide channels failed ($e)")
        emptyList()
    }

    private fun cards(ctx: Context, channelId: Long, pkg: String): List<Channel> = try {
        val out = ArrayList<Channel>()
        ctx.contentResolver.query(TvContract.buildPreviewProgramsUriForChannel(channelId),
            arrayOf("title", "intent_uri", "browsable"), null, null, null)?.use { c ->
            while (c.moveToNext() && out.size < 400) {
                val title = c.getString(0) ?: continue
                val intent = c.getString(1)?.let(::parse) ?: continue
                out += Channel(title, pkg, intent)
            }
        }
        out
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * The guide's live shows around [start] whose title names both teams, with their channel. Most TVs do not share
     * other apps' guides; then this is empty. Blocks: call it off the main thread.
     */
    fun shows(ctx: Context, start: Long, words: List<String>): List<Show> = try {
        val out = ArrayList<Show>()
        val byId = HashMap<Long, Channel>()
        ctx.contentResolver.query(TvContract.Channels.CONTENT_URI,
            arrayOf("_id", "display_name", "package_name", "app_link_intent_uri"), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1) ?: continue
                val pkg = c.getString(2) ?: continue
                byId[id] = Channel(name, pkg, c.getString(3)?.let(::parse) ?: Intent(Intent.ACTION_VIEW, TvContract.buildChannelUri(id)))
            }
        }
        if (byId.isNotEmpty()) ctx.contentResolver.query(TvContract.Programs.CONTENT_URI,
            arrayOf("channel_id", "title", "start_time_utc_millis", "end_time_utc_millis"),
            "end_time_utc_millis > ? AND start_time_utc_millis < ?", arrayOf("$start", "${start + 3 * 3_600_000L}"), null)?.use { c ->
            while (c.moveToNext() && out.size < 20) {
                val title = c.getString(1) ?: continue
                if (!hubTitleNames(title, words)) continue
                byId[c.getLong(0)]?.let { out += Show(title, it) }
            }
        }
        out
    } catch (e: Exception) {
        emptyList()
    }

    /** An intent from another app's row, made safe to start: a new task, and no access to our own files. */
    private fun parse(uri: String): Intent? = try {
        Intent.parseUri(uri, Intent.URI_INTENT_SCHEME).apply {
            selector = null
            flags = (flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION).inv()) or Intent.FLAG_ACTIVITY_NEW_TASK
        }
    } catch (e: Exception) {
        null
    }
}

// ---------- plain rules (no Android), tested in SportsHubTest ----------

/** Words that only dress a channel's name: the country, the picture quality, the coast. */
private val hubNoise = setOf("us", "usa", "uk", "ca", "hd", "fhd", "uhd", "4k", "sd", "hevc", "east", "west", "e", "w", "tv", "channel", "network", "live")

/** A channel name as plain words: "US: ESPN 2 HD" is [espn, 2], "ESPN+" is [espn, plus], "FOX (East)" is [fox]. */
internal fun hubChannelWords(name: String): List<String> = hubKept(hubWordLists, name) {
    name.lowercase().replace("+", " plus ").split(hubSplit).filter { it.isNotEmpty() && it !in hubNoise }
}

// Built once: a page can match hundreds of games against thousands of channels, and making these each time froze it.
private val hubSplit = Regex("[^a-z0-9]+")
private val hubSd = Regex("\\bSD\\b")
private val hubWordLists = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
private val hubWordLines = java.util.concurrent.ConcurrentHashMap<String, String>()

/** [make]'s answer for [key], kept in [map] (emptied when it gets big, as a playlist can have tens of thousands). */
private fun <V : Any> hubKept(map: java.util.concurrent.ConcurrentHashMap<String, V>, key: String, make: () -> V): V {
    map[key]?.let { return it }
    if (map.size > 60_000) map.clear()
    return make().also { map[key] = it }
}

/** A name's words, lower case, as " giants at colts ", so a whole word is " word ". */
private fun hubWordLine(name: String) = hubKept(hubWordLines, name) {
    " " + name.lowercase().split(hubSplit).filter { it.isNotEmpty() }.joinToString(" ") + " "
}

// Words that, after a network's name, make another channel: Fox Sports is not FOX, ESPN News is not ESPN.
private val hubOtherNetwork = setOf("sports", "sport", "news", "business", "deportes", "life", "kids", "soccer", "college",
    "plus", "classic", "classics", "movies", "family", "xtra", "extra", "now", "one", "u", "sec", "acc", "nfl", "nba", "mlb",
    "nhl", "network", "international", "latino", "espanol")

/**
 * A guide channel shows [network] when their words are the same once the dressing is gone, a number joined to the
 * word before ("ESPN 2" and "ESPN2" match; "ESPN" and "ESPN2" do not). A one-word network also matches its local
 * stations ("CBS 2 New York", "FOX (WNYW) New York"), but not a sister channel ("Fox Sports 1", "ESPN News").
 */
internal fun hubChannelMatches(network: String, channel: String): Boolean {
    val net = hubChannelWords(network)
    val ch = hubChannelWords(channel)
    if (net.isEmpty() || ch.isEmpty()) return false
    if (net.joinToString("") == ch.joinToString("")) return true
    if (net.size != 1 || net[0].length < 3) return false
    val at = ch.indexOf(net[0])
    if (at < 0) return false
    val next = ch.getOrNull(at + 1) ?: return true
    if (next in hubOtherNetwork) return false
    // A number right after is the station ("CBS 2 New York") only with more words after it; "ESPN 2" is ESPN2.
    return next.toIntOrNull() == null || ch.size > at + 2
}

/** A guide title names the game: it holds a word of each team ("Bills at Cowboys", "NFL: Buffalo vs Dallas"). */
internal fun hubTitleNames(title: String, teams: List<String>): Boolean {
    val t = title.lowercase()
    return teams.size >= 2 && teams.all { name -> name.lowercase().split(' ').filter { it.length >= 4 }.any { it in t } }
}

/**
 * An IPTV game channel shows the game when its name holds both teams as whole words: "NFL 07: 1pm Giants at Colts".
 * A team counts by its whole name ("Trail Blazers") or by one word of four letters or more; "Nets" is not "Hornets".
 */
internal fun hubGameChannel(channel: String, teams: List<String>): Boolean = hubGameMatcher(teams)?.invoke(channel) ?: false

/** [hubGameChannel] for one game, with the teams' words worked out once; null without two teams. */
private fun hubGameMatcher(teams: List<String>): ((String) -> Boolean)? {
    if (teams.size < 2) return null
    // Per team: its whole name as " trail blazers ", and its words of four letters or more as " blazers ".
    val keys = teams.map { team ->
        val parts = team.lowercase().split(hubSplit).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        listOf(" ${parts.joinToString(" ")} ") + parts.filter { it.length >= 4 }.map { " $it " }
    }
    return { channel -> val words = hubWordLine(channel); keys.all { k -> k.any { it in words } } }
}

/** The game channels among [channels] by [name], the full-quality ones first ("NFL 07" before "NFL SD 07"). */
internal fun <T> hubGameChannels(channels: List<T>, teams: List<String>, name: (T) -> String): List<T> {
    val match = hubGameMatcher(teams) ?: return emptyList()
    return channels.filter { match(name(it)) }.sortedBy { if (hubSd.containsMatchIn(name(it))) 1 else 0 }
}
