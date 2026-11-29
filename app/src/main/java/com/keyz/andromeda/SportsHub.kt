package com.keyz.andromeda

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * The Sports Hub's data: which leagues it shows, which app watches them, and the games, from the same ESPN site API
 * as Cue's scores (no key, no account). It asks only while the hub is open. Every answer is saved on the TV, so a
 * request that fails shows the last saved games instead of nothing.
 */
internal object SportsHub {
    /** The leagues on Live now and Today, as "sport/league". Unset: [DEFAULT_LEAGUES]. */
    const val PREF_LEAGUES = "hub_leagues"
    /** The package of the app that watches every game, unless a league has its own ([PREF_APP_FOR] + "sport/league"). */
    const val PREF_APP = "hub_app"
    const val PREF_APP_FOR = "hub_app_"

    /** The big leagues, until the user picks: most people find their sport here. */
    val DEFAULT_LEAGUES = setOf(
        "football/nfl", "football/college-football", "basketball/nba", "baseball/mlb", "hockey/nhl",
        "soccer/eng.1", "soccer/uefa.champions", "soccer/usa.1", "racing/f1", "mma/ufc",
    )

    private const val CACHE = "sports-hub.json"
    private const val KEEP_MS = 8 * 24 * 60 * 60_000L
    private val main = Handler(Looper.getMainLooper())

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("home", Context.MODE_PRIVATE)

    // ---------- what the hub shows ----------

    fun shownLeagues(ctx: Context): Set<String> = prefs(ctx).getStringSet(PREF_LEAGUES, null) ?: DEFAULT_LEAGUES

    fun showLeague(ctx: Context, key: String, on: Boolean) {
        val set = HashSet(shownLeagues(ctx))
        if (on) set += key else set -= key
        prefs(ctx).edit().putStringSet(PREF_LEAGUES, set).apply()
    }

    /** The leagues Live now and Today ask for: the ones switched on, and every league a followed team plays in. */
    fun leagues(ctx: Context): List<CueSports.League> {
        val keys = shownLeagues(ctx) + CueSports.followed(ctx).map { "${it.sport}/${it.league}" }
        return CueSports.LEAGUES.filter { it.key in keys }
    }

    fun league(key: String) = CueSports.LEAGUES.firstOrNull { it.key == key }

    /** The app picked for [leagueKey]'s games, else the one for every game; null when none is picked. */
    fun app(ctx: Context, leagueKey: String?): String? =
        leagueKey?.let { prefs(ctx).getString(PREF_APP_FOR + it, null) } ?: prefs(ctx).getString(PREF_APP, null)

    /** The app saved for exactly [leagueKey] (null: every game), without falling back. */
    fun ownApp(ctx: Context, leagueKey: String?): String? = prefs(ctx).getString(leagueKey?.let { PREF_APP_FOR + it } ?: PREF_APP, null)

    fun setApp(ctx: Context, leagueKey: String?, pkg: String?) {
        val key = leagueKey?.let { PREF_APP_FOR + it } ?: PREF_APP
        prefs(ctx).edit().apply { if (pkg == null) remove(key) else putString(key, pkg) }.apply()
    }

    /** The apps every game offers a Watch on row for (packages). Unset: the IPTV apps found on the TV ([hubLooksLikeIptv]). */
    const val PREF_APPS = "hub_watch_apps"

    fun watchApps(ctx: Context): Set<String>? = prefs(ctx).getStringSet(PREF_APPS, null)

    /** Ticks or unticks [pkg]; the first change starts from [now], what the page showed. */
    fun setWatchApp(ctx: Context, pkg: String, on: Boolean, now: Collection<String>) {
        val set = (watchApps(ctx) ?: now.toSet()).toMutableSet()
        if (on) set += pkg else set -= pkg
        prefs(ctx).edit().putStringSet(PREF_APPS, set).apply()
    }

    /**
     * The teams this TV starts with, by league and ESPN's full name. They are followed once per league, the first
     * time the hub opens with the network up; unfollowing one later sticks. Matching by name, not by ESPN's number,
     * so a wrong guess can never follow the wrong team.
     */
    private val STARTER_TEAMS = mapOf(
        "football/nfl" to listOf("New York Giants", "Dallas Cowboys", "Philadelphia Eagles", "Washington Commanders", "Miami Dolphins", "Buffalo Bills"),
        "basketball/nba" to listOf("Chicago Bulls", "New York Knicks", "Minnesota Timberwolves", "San Antonio Spurs", "Boston Celtics", "Los Angeles Lakers"),
        "baseball/mlb" to listOf("New York Yankees", "New York Mets"),
        "hockey/nhl" to listOf("New York Rangers"),
        "basketball/mens-college-basketball" to listOf("Syracuse Orange", "North Carolina Tar Heels", "Duke Blue Devils", "Arizona Wildcats"),
        "football/college-football" to listOf("Miami Hurricanes", "Georgia Bulldogs", "Texas Longhorns", "Indiana Hoosiers",
            "Texas Tech Red Raiders", "Notre Dame Fighting Irish"),
    )

    /** Follows the [STARTER_TEAMS] of each league not done yet; [added] runs on the main thread when some were. */
    fun seed(ctx: Context, added: () -> Unit) {
        for ((key, names) in STARTER_TEAMS) {
            val flag = "hub_seeded_$key"
            if (prefs(ctx).getBoolean(flag, false)) continue
            val l = league(key) ?: continue
            CueSports.teams(l.sport, l.league) { teams ->
                // An empty list is a failed request: try again next time.
                if (teams.isEmpty()) return@teams
                val mine = CueSports.followed(ctx).filter { it.sport == l.sport && it.league == l.league }.map { it.teamId }.toSet()
                val new = teams.filter { t -> names.any { it.equals(t.name, ignoreCase = true) } && t.id !in mine }
                new.forEach { CueSports.follow(ctx, l.sport, l.league, it) }
                prefs(ctx).edit().putBoolean(flag, true).apply()
                if (new.isNotEmpty()) { CueSports.start(ctx); added() }
            }
        }
    }

    // ---------- my channels ----------

    /** The channels the user's own app (their IPTV playlist) has, as [hubNetKey]s. Unset: not said, so any may be. */
    const val PREF_MINE = "hub_my_channels"

    /** The usual sports channels, so My channels has a list before any game has loaded. */
    val COMMON_CHANNELS = listOf("ABC", "CBS", "NBC", "FOX", "ESPN", "ESPN2", "ESPNU", "ESPN Deportes", "FS1", "FS2", "TNT", "TBS",
        "truTV", "USA Net", "NFL Network", "NBA TV", "MLB Network", "NHL Network", "CBS Sports Network", "Big Ten Network",
        "SEC Network", "ACC Network", "Golf Channel", "Telemundo", "Universo", "Univision", "TUDN", "Peacock", "Prime Video",
        "Paramount+", "ESPN+", "Netflix", "Apple TV", "Max")

    fun mine(ctx: Context): Set<String>? = prefs(ctx).getStringSet(PREF_MINE, null)

    fun setMine(ctx: Context, network: String, have: Boolean) {
        // Saying one channel says the rest too: the first change starts from "have none".
        val set = HashSet(mine(ctx).orEmpty())
        if (have) set += hubNetKey(network) else set -= hubNetKey(network)
        prefs(ctx).edit().putStringSet(PREF_MINE, set).apply()
    }

    fun clearMine(ctx: Context) = prefs(ctx).edit().remove(PREF_MINE).apply()

    // ---------- loading ----------

    /**
     * What a load found. [savedAt] is 0 when every answer is fresh, else the time of the oldest saved answer that
     * stood in for a failed request. [failed]: some request failed with nothing saved to show.
     */
    class Load(val games: List<SportsGame>, val savedAt: Long, val failed: Boolean, val early: Boolean = false)

    /** Today's games (local day) in the hub's leagues. [done] runs on the main thread. */
    fun today(ctx: Context, done: (Load) -> Unit) {
        val zone = ZoneId.systemDefault()
        val days = hubDays(System.currentTimeMillis(), zone, 1)
        run(ctx, leagues(ctx).flatMap { dayJobs(it, days) }, done)
    }

    /** One league's next seven days. [done] runs on the main thread. */
    fun week(ctx: Context, l: CueSports.League, done: (Load) -> Unit) =
        run(ctx, dayJobs(l, hubDays(System.currentTimeMillis(), ZoneId.systemDefault(), 7)), done)

    /**
     * Every followed team's season, with today's scoreboards of their leagues first, so a game on now has its live
     * score (a team schedule can lag behind). [done] runs on the main thread.
     */
    fun teams(ctx: Context, done: (Load) -> Unit) {
        val teams = CueSports.followed(ctx)
        val days = hubDays(System.currentTimeMillis(), ZoneId.systemDefault(), 1)
        val boards = teams.map { "${it.sport}/${it.league}" }.distinct().mapNotNull { league(it) }.flatMap { dayJobs(it, days) }
        val schedules = teams.map { t -> "team:${t.sport}/${t.league}/${t.teamId}" to { CueSports.schedule(t) } }
        run(ctx, boards + schedules, done)
    }

    /** A league's requests for [days]: one per day, or one without a date for the leagues with no teams. */
    private fun dayJobs(l: CueSports.League, days: List<String>): List<Pair<String, () -> List<SportsGame>?>> =
        if (!l.teams) listOf("day:${l.key}" to { CueSports.day(l, null) })
        else days.map { d -> "day:${l.key}:$d" to { CueSports.day(l, d) } }

    /**
     * Runs [jobs] four at a time on a thread of its own, saving each answer and using the saved one when a job fails.
     * When some jobs have a saved answer, [done] first gets those right away ([Load.early]), then the fresh ones, so a
     * page shows at once instead of waiting on every request. A team's schedule saved in the last three hours is used
     * as it is (today's scoreboards, asked every time, carry the live scores).
     */
    private fun run(ctx: Context, jobs: List<Pair<String, () -> List<SportsGame>?>>, done: (Load) -> Unit) {
        val app = ctx.applicationContext
        Thread {
            // Below the screen: on a slow TV box this work must never starve the remote's key presses.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val now = System.currentTimeMillis()
            val kept = jobs.map { (key, _) -> saved(app, key) }
            val have = kept.filterNotNull()
            if (have.isNotEmpty()) {
                val games = have.flatMap { it.second }.distinctBy { it.id }
                val oldest = have.minOf { it.first }
                main.post { done(Load(games, oldest, false, early = true)) }
            }
            val pool = Executors.newFixedThreadPool(4) { r ->
                Thread { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }
            }
            val answers = try {
                pool.invokeAll(jobs.mapIndexed { i, (key, job) ->
                    Callable {
                        val k = kept[i]
                        if (k != null && key.startsWith("team:") && now - k.first < SCHEDULE_FRESH_MS) k.second else job()
                    }
                }).map { f -> try { f.get() } catch (e: Exception) { null } }
            } finally {
                pool.shutdown()
            }
            // Saved in one write: writing the whole file after each answer kept a slow TV's processor busy.
            save(app, jobs.indices.mapNotNull { i ->
                val k = kept[i]
                answers[i]?.takeIf { k == null || it !== k.second }?.let { jobs[i].first to it }
            })
            var savedAt = 0L
            var failed = false
            val games = jobs.indices.flatMap { i ->
                answers[i] ?: kept[i]?.let { (at, list) ->
                    savedAt = if (savedAt == 0L) at else minOf(savedAt, at)
                    list
                } ?: run { failed = true; emptyList() }
            }.distinctBy { it.id }
            main.post { done(Load(games, savedAt, failed)) }
        }.start()
    }

    private const val SCHEDULE_FRESH_MS = 3 * 3_600_000L

    // ---------- the saved answers ----------

    private val lock = Any()
    @Volatile private var memory: JSONObject? = null

    private fun file(ctx: Context) = File(ctx.cacheDir, CACHE)

    private fun cache(ctx: Context): JSONObject = memory ?: (try {
        JSONObject(file(ctx).readText())
    } catch (e: Exception) {
        JSONObject()
    }).also { memory = it }

    private fun save(ctx: Context, answers: List<Pair<String, List<SportsGame>>>) = synchronized(lock) {
        if (answers.isEmpty()) return@synchronized
        val all = cache(ctx)
        val now = System.currentTimeMillis()
        answers.forEach { (key, games) -> all.put(key, JSONObject().put("at", now).put("games", JSONArray().apply { games.forEach { put(toJson(it)) } })) }
        // Old days go, so the file stays small.
        all.keys().asSequence().toList().forEach { k -> if (now - (all.optJSONObject(k)?.optLong("at") ?: 0L) > KEEP_MS) all.remove(k) }
        try { file(ctx).writeText(all.toString()) } catch (e: Exception) { android.util.Log.w("Andromeda", "sports hub save failed ($e)") }
    }

    private fun saved(ctx: Context, key: String): Pair<Long, List<SportsGame>>? = synchronized(lock) {
        val o = cache(ctx).optJSONObject(key) ?: return null
        val a = o.optJSONArray("games") ?: return null
        o.optLong("at") to (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::fromJson) }
    }

    private fun sideJson(s: SportsSide?) = s?.let {
        JSONObject().put("id", it.id).put("abbreviation", it.abbreviation).put("name", it.name).put("score", it.score).put("logo", it.logo ?: "")
    }

    private fun side(o: JSONObject?) = o?.let {
        SportsSide(it.optString("id"), it.optString("abbreviation"), it.optString("name"), it.optString("score"), it.optString("logo").ifEmpty { null })
    }

    private fun toJson(g: SportsGame) = JSONObject().put("id", g.id).put("league", g.league).put("start", g.start).put("state", g.state)
        .put("completed", g.completed).put("short", g.shortDetail).put("detail", g.detail).put("away", sideJson(g.away))
        .put("home", sideJson(g.home)).put("name", g.name ?: "").put("logo", g.logo ?: "").put("cricket", g.cricket)
        .put("channels", JSONArray(g.channels))

    private fun fromJson(o: JSONObject): SportsGame? {
        val id = o.optString("id").ifEmpty { return null }
        val ch = o.optJSONArray("channels")
        return SportsGame(id, o.optString("league"), o.optLong("start"), o.optString("state"), o.optBoolean("completed"),
            o.optString("short"), o.optString("detail"), side(o.optJSONObject("away")), side(o.optJSONObject("home")),
            o.optString("name").ifEmpty { null }, o.optString("logo").ifEmpty { null }, o.optBoolean("cricket"),
            (0 until (ch?.length() ?: 0)).map { ch!!.optString(it) })
    }
}

// ---------- plain rules (no Android, no org.json), tested in SportsHubTest ----------

// ESPN's scoreboard days are US Eastern days.
private val hubEspnZone = ZoneId.of("America/New_York")

/**
 * The ESPN days ("20261129") to ask for so every game of [count] local days from today comes back: a local day can
 * cross ESPN's midnight, so it may take two.
 */
internal fun hubDays(now: Long, zone: ZoneId, count: Int): List<String> {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return (0 until count).flatMap { i ->
        val day = today.plusDays(i.toLong())
        val start = day.atStartOfDay(zone).toInstant()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant().minusMillis(1)
        listOf(start, end).map { it.atZone(hubEspnZone).toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE) }
    }.distinct()
}

/** The local day a game starts on. */
internal fun hubDay(g: SportsGame, zone: ZoneId): LocalDate = Instant.ofEpochMilli(g.start).atZone(zone).toLocalDate()

/** Today's games, as three lists: on now, still to come (soonest first), and over (latest first). */
internal class HubToday(val live: List<SportsGame>, val next: List<SportsGame>, val done: List<SportsGame>)

internal fun hubToday(games: List<SportsGame>, now: Long, zone: ZoneId): HubToday {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val day = games.filter { it.state == "in" || hubDay(it, zone) == today }
    return HubToday(
        day.filter { it.state == "in" }.sortedBy { it.start },
        day.filter { it.state == "pre" }.sortedBy { it.start },
        day.filter { it.state == "post" }.sortedByDescending { it.start },
    )
}

/** Games by local day, from [from] on, each day's games by start time. */
internal fun hubByDay(games: List<SportsGame>, from: LocalDate, zone: ZoneId): List<Pair<LocalDate, List<SportsGame>>> =
    games.filter { it.state == "in" || !hubDay(it, zone).isBefore(from) }
        .groupBy { if (it.state == "in") maxOf(from, hubDay(it, zone)) else hubDay(it, zone) }
        .toSortedMap().map { (d, list) -> d to list.sortedBy { it.start } }

/**
 * One team's games for My teams: its last result (from the past week), the game on now, and its next [next] games
 * (within 30 days), in time order.
 */
internal fun hubTeamGames(games: List<SportsGame>, teamId: String, now: Long, days: Int = 7, league: String? = null): List<SportsGame> {
    // ESPN numbers teams per league: the Yankees and the Titans are both 10, so the league must match too.
    val mine = games.filter { (league == null || it.league == league) && (it.away?.id == teamId || it.home?.id == teamId) }
    val span = days * 24 * 3_600_000L
    // The past week's results, anything on now, and the coming week's games.
    return mine.filter {
        when (it.state) {
            "in" -> true
            "post" -> it.completed && now - it.start < span
            else -> it.start - now < span && it.start > now - 12 * 3_600_000L
        }
    }.distinctBy { it.id }.sortedBy { it.start }
}

/**
 * The apps that may show a channel, by words in ESPN's channel names, lower case. Only installed ones are offered,
 * so a package a TV does not have does no harm.
 */
private val hubChannelApps = listOf(
    listOf("prime video", "amazon") to listOf("com.amazon.amazonvideo.livingroom", "com.amazon.avod"),
    listOf("apple tv", "mls season pass", "apple") to listOf("com.apple.atve.androidtv.appletv", "com.apple.atve.amazon.appletv"),
    listOf("netflix") to listOf("com.netflix.ninja"),
    listOf("peacock", "nbc", "usa net") to listOf("com.peacocktv.peacockandroid"),
    listOf("paramount", "cbs") to listOf("com.cbs.ott"),
    listOf("espn", "abc", "secn", "accn", "sec network", "acc network") to listOf("com.espn.score_center"),
    listOf("fox", "fs1", "fs2", "big ten", "btn") to listOf("com.foxsports.android", "com.foxsports.videogo"),
    listOf("tnt", "tbs", "trutv", "max", "hbo") to listOf("com.wbd.stream", "com.hbo.hbonow"),
    listOf("youtube", "sunday ticket") to listOf("com.google.android.youtube.tvunplugged", "com.google.android.youtube.tv"),
    listOf("nfl network", "nfl+") to listOf("com.gotv.nflgamecenter.us.lite"),
    listOf("nba tv", "nba league pass") to listOf("com.nbaimd.gametime.nba2011"),
    listOf("mlb.tv", "mlb network") to listOf("com.bamnetworks.mobile.android.gameday.atbat"),
    listOf("dazn") to listOf("com.dazn"),
    listOf("f1 tv") to listOf("com.formulaone.production"),
    listOf("sling") to listOf("com.sling"),
    listOf("fubo") to listOf("com.fubo.firetv.screen", "com.fubo.android"),
)

/** The packages that may show [channel] ("Prime Video", "ESPN+"), best first. */
internal fun hubChannelPackages(channel: String): List<String> {
    val c = channel.lowercase()
    return hubChannelApps.filter { (words, _) -> words.any { it in c } }.flatMap { it.second }.distinct()
}

/**
 * The Watch on buttons, as (package, channel): the app the user picked (for the league, then for every game) first,
 * then an installed app for each of the game's [channels]. Each package once.
 */
internal fun hubWatch(channels: List<String>, picked: String?, installed: (String) -> Boolean): List<Pair<String, String?>> {
    val out = LinkedHashMap<String, String?>()
    picked?.takeIf(installed)?.let { out[it] = null }
    for (ch in channels) hubChannelPackages(ch).firstOrNull(installed)?.let { if (it !in out) out[it] = ch }
    return out.toList()
}

/**
 * One-press Watch: for each of [networks] in order, the guide channels that show it, the [picked] app's first, one
 * per app. Returns (network, channel) pairs.
 */
internal fun <T> hubGuideMatches(networks: List<String>, guide: List<T>, name: (T) -> String, pkg: (T) -> String, picked: String?): List<Pair<String, T>> =
    networks.flatMap { net ->
        guide.filter { hubChannelMatches(net, name(it)) }.sortedBy { if (pkg(it) == picked) 0 else 1 }.distinctBy(pkg).map { net to it }
    }

/** A network as one key, the same however it is dressed: "USA Net", "usa net" and "USA NET HD" are "usa net". */
internal fun hubNetKey(name: String): String = name.lowercase().replace("+", " plus ").split(hubKeySplit)
    .filter { it.isNotEmpty() && it !in hubKeyDressing }.joinToString(" ")

private val hubKeySplit = Regex("[^a-z0-9]+")
private val hubKeyDressing = setOf("hd", "fhd", "uhd", "4k", "sd", "hevc")

/**
 * The channel to look for in the user's own app: the first of the game's [channels] they have. With [mine] unset
 * (never said), the first channel. Null when they said which channels they have and the game is on none of them.
 */
internal fun hubLookFor(channels: List<String>, mine: Set<String>?): String? =
    if (mine == null) channels.firstOrNull() else channels.firstOrNull { hubNetKey(it) in mine }

/** How soon the hub asks again while it is open: soon while a game is on, otherwise every five minutes. */
internal fun hubRefreshMs(games: List<SportsGame>): Long = if (games.any { it.state == "in" }) 30_000L else 5 * 60_000L

/** "Bills 21 – 17 Chiefs" for a game on or over, "Bills at Chiefs" before it; an event shows by its name. */
internal fun hubTitle(g: SportsGame): String {
    val a = g.away
    val h = g.home
    return when {
        g.cricket -> cricketScore(g)
        g.name != null || a == null || h == null -> g.name ?: ""
        g.state == "pre" || g.state == "post" && !g.completed -> "${a.name} at ${h.name}"
        else -> "${a.name} ${a.score.ifEmpty { "0" }} – ${h.score.ifEmpty { "0" }} ${h.name}"
    }
}

// ---------- watch apps ----------

/** Words in an app's name or package that say it plays an IPTV playlist (TiviMate, TubPlayer, Channelbox, Smarters...). */
private val hubIptvWords = listOf("iptv", "tivimate", "tiviate", "tvplayer", "tubplayer", "tub player", "channelbox", "channel box",
    "smarters", "xciptv", "ott navigator", "ottnavigator", "perfect player", "sparkle", "purple", "televizo", "m3u", "xtream")

internal fun hubLooksLikeIptv(pkg: String, label: String): Boolean {
    val words = "${pkg.lowercase()} ${label.lowercase()}"
    return hubIptvWords.any { it in words }
}

/**
 * The apps a game offers, in order: the one picked for its league (or every game), then the ticked watch apps, or,
 * when none were ticked, every installed app that looks like an IPTV player. [installed] is (package, name).
 */
internal fun hubWatchApps(picked: String?, ticked: Set<String>?, installed: List<Pair<String, String>>): List<String> {
    val have = installed.map { it.first }.toSet()
    val rest = ticked?.let { t -> installed.map { it.first }.filter { it in t } }
        ?: installed.filter { (p, l) -> hubLooksLikeIptv(p, l) }.map { it.first }
    return (listOfNotNull(picked) + rest).filter { it in have }.distinct()
}

/** The group an IPTV playlist usually files a league's games under ("NFL", "NCAA football"); null when there's none. */
internal fun hubGroup(leagueKey: String): String? = when (leagueKey) {
    "football/nfl" -> "NFL"
    "football/college-football" -> "NCAA football"
    "basketball/nba" -> "NBA"
    "basketball/wnba" -> "WNBA"
    "basketball/mens-college-basketball" -> "NCAA basketball"
    "baseball/mlb" -> "MLB"
    "hockey/nhl" -> "NHL"
    "mma/ufc" -> "UFC"
    else -> null
}

/** The tab Left or Right goes to: the next one along, stopping at either end. */
internal fun hubNextTab(at: Int, right: Boolean, count: Int): Int = (at + if (right) 1 else -1).coerceIn(0, count - 1)

/**
 * A team's logo on ESPN's picture server, for a team with no game to take it from (the Yankees in winter): pro
 * leagues by abbreviation ("mlb/500/nyy.png"), college and soccer by ESPN's number. Null for a league it can't guess.
 */
internal fun hubTeamLogo(sport: String, league: String, abbreviation: String, id: String): String? {
    val base = "https://a.espncdn.com/i/teamlogos"
    return when {
        league in setOf("nfl", "nba", "wnba", "mlb", "nhl") && abbreviation.isNotEmpty() -> "$base/$league/500/${abbreviation.lowercase()}.png"
        league.startsWith("mens-college") || league.startsWith("womens-college") || league == "college-football" -> "$base/ncaa/500/$id.png"
        sport == "soccer" && id.isNotEmpty() -> "$base/soccer/500/$id.png"
        else -> null
    }
}
