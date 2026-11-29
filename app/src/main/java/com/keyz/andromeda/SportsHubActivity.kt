package com.keyz.andromeda

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.style.ForegroundColorSpan
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The Sports Hub: every game of your teams and leagues on one screen, from the top bar's Sports button. Five tabs
 * (Live now, Today, My teams, Leagues, Settings) switch as the cursor moves along them; OK on a game opens Watch on,
 * which starts the app picked for that league, or an installed app for the game's channel. It asks ESPN only while
 * it is open, and shows the saved games when a request fails.
 */
class SportsHubActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    // A tab the cursor moved to whose page is still to be drawn (see TAB_REST_MS).
    private var pendingTab = false
    private val switchTab = Runnable { pendingTab = false; showTab() }
    private lateinit var tabRow: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private val tabs = ArrayList<TextView>()
    private var tab = 0
    // The pages under the one on show, for Back: each draws its page again.
    private val stack = ArrayList<() -> Unit>()
    private var current: () -> Unit = {}
    // Each page takes a new number, so an answer for a page that has gone is dropped.
    private var token = 0
    private var refresh: Runnable? = null
    // Today's games, kept for a minute so Live now and Today share one load.
    private var today: SportsHub.Load? = null
    private var todayAt = 0L

    private val logos = LruCache<String, Bitmap>(120)
    private val failedLogos = HashSet<String>()
    private val logoIo = Executors.newFixedThreadPool(3)

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // Solid deep space, lighter at the top: on some TVs a see-through screen showed the home clock and apps through it.
        window.setBackgroundDrawable(GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(BACKGROUND_TOP, BACKGROUND)))
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        val title = text(getString(R.string.hub_title), 30f, bold = true)
        status = text("", 15f, alpha = 0.7f).apply { gravity = Gravity.END }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(R.string.hub_live, R.string.hub_today, R.string.hub_teams, R.string.hub_leagues, R.string.hub_settings).forEachIndexed { i, s ->
            val t = text(getString(s), 17f).apply {
                setPadding(dp(18), dp(8), dp(18), dp(8))
                isFocusable = true
                background = GradientDrawable().apply { cornerRadius = dp(20).toFloat() }
                setOnFocusChangeListener { _, has ->
                    paintTabs()
                    // The page follows once the cursor rests on the tab, so passing over tabs draws nothing.
                    if (has && tab != i) { tab = i; stack.clear(); paintTabs(); ui.removeCallbacks(switchTab); pendingTab = true; ui.postDelayed(switchTab, TAB_REST_MS) }
                }
                setOnClickListener { ui.removeCallbacks(switchTab); pendingTab = false; stack.clear(); showTab(); focusList() }
            }
            tabs += t
            tabRow.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
        }
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(24))
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(56), dp(32), dp(56), 0)
            addView(header)
            addView(tabRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(16) })
        })
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        // The TV guide's channels, for one-press Watch; usually here long before the games.
        TvGuide.channels(this) {}
        // The user's own playlist, when they set one: once it is read, the page draws again with its channels.
        Xtream.load(this) { got -> if (!got.isNullOrEmpty() && !isDestroyed && stack.isEmpty() && tab <= 2) { today = null; current() } }
        tab = intent.getIntExtra(EXTRA_TAB, 0).coerceIn(0, tabs.size - 1)
        // Back from the player to a hub Android had closed meanwhile: the same tab, the same teams open, the cursor
        // on the channel that played.
        comeBack()
        showTab()
        tabs[tab].requestFocus()
        // The starter teams: once they are followed, the page on show asks again to include them.
        SportsHub.seed(this) {
            if (isDestroyed) return@seed
            today = null
            if (stack.isEmpty() && tab <= 2) current()
        }
    }

    private var started = false

    override fun onResume() {
        super.onResume()
        // Back from an app: the scores may have moved on. The first resume comes right after onCreate drew the page.
        if (started) {
            // A channel may have been added to an app's Favorites meanwhile: read the TV's guide again, then redraw.
            TvGuide.forget()
            // Quietly: the page on show stays until the new one is drawn, with the cursor where it was.
            TvGuide.channels(this) { if (!isDestroyed && stack.isEmpty() && tab <= 2) { today = null; quiet = true; holdingFocus { current() } } }
        }
        started = true
        // Still here after the player: the page and cursor already are where they were.
        getSharedPreferences(RETURN, MODE_PRIVATE).edit().clear().apply()
    }

    override fun onPause() {
        super.onPause()
        refresh?.let(ui::removeCallbacks)
        refresh = null
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacks(switchTab)
        logoIo.shutdownNow()
        transfer?.stop()
    }

    /** Back closes the page on show, then the hub. */
    private fun back() {
        if (stack.isEmpty()) return finish()
        page(stack.removeAt(stack.size - 1))
        focusList()
    }

    // The Back key only where Android still sends it as a key (before 16, or with predictive back off); otherwise
    // Back reaches the callback registered in onCreate, and this key never comes.
    @SuppressLint("GestureBackNavigation")
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_BACK) {
            if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) back()
            return true
        }
        // Left and Right on the tabs go one tab at a time. Android's own search could jump a tab, and drawing a page
        // can take long enough that a short press repeats; a held key's repeats are dropped for the same reason.
        if (e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || e.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            val at = tabs.indexOf(currentFocus)
            if (at >= 0) {
                if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                    tabs.getOrNull(hubNextTab(at, e.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT, tabs.size))?.requestFocus()
                }
                return true
            }
        }
        // Down from a tab whose page has not followed yet draws it first, so the cursor lands on that page.
        if (e.action == KeyEvent.ACTION_DOWN && e.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && pendingTab && currentFocus in tabs) {
            ui.removeCallbacks(switchTab)
            switchTab.run()
        }
        // Up from the first row goes back to the tabs, to the tab on show.
        if (e.action == KeyEvent.ACTION_DOWN && e.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            val f = rowOf(currentFocus)
            if (f != null && list.indexOfChild(f) == firstFocusable()) {
                tabs[tab].requestFocus()
                return true
            }
        }
        return super.dispatchKeyEvent(e)
    }

    // A shelf of tiles is not focusable itself, but its tiles are.
    private fun canFocus(v: View) = v.isFocusable || v is HorizontalScrollView

    private fun firstFocusable() = (0 until list.childCount).firstOrNull { canFocus(list.getChildAt(it)) } ?: -1

    private fun focusList() = list.post { list.getChildAt(firstFocusable().coerceAtLeast(0))?.takeIf { canFocus(it) }?.requestFocus() }

    /** The child of [parent] that holds [v] (on the list, a tile's shelf for a tile); null when [v] is not in it. */
    private fun childOf(v: View?, parent: ViewGroup): View? {
        var at = v
        while (at != null && at.parent !== parent) at = at.parent as? View
        return at
    }

    private fun rowOf(v: View?) = childOf(v, list)

    /**
     * Draws the page again with [draw], keeping the cursor on the same row (and the same tile of a shelf), for new
     * games coming in while the page is on show.
     */
    private fun holdingFocus(draw: () -> Unit) {
        val f = currentFocus
        val row = rowOf(f)
        val at = row?.let { list.indexOfChild(it) } ?: -1
        val tile = ((row as? HorizontalScrollView)?.getChildAt(0) as? ViewGroup)?.let { s -> s.indexOfChild(childOf(f, s)) } ?: -1
        draw()
        if (at < 0) return
        list.post {
            val again = (at downTo 0).map { list.getChildAt(it) }.firstOrNull { it != null && canFocus(it) } ?: return@post
            val inner = ((again as? HorizontalScrollView)?.getChildAt(0) as? ViewGroup)?.let { s -> s.getChildAt(tile.coerceIn(0, s.childCount - 1)) }
            (inner ?: again).requestFocus()
        }
    }

    private fun paintTabs() = tabs.forEachIndexed { i, t ->
        val focused = t.isFocused
        (t.background as GradientDrawable).setColor(when {
            focused -> Color.WHITE
            i == tab -> 0x2EFFFFFF
            else -> Color.TRANSPARENT
        })
        t.setTextColor(if (focused) INK_DARK else Color.WHITE)
        t.alpha = if (focused || i == tab) 1f else 0.7f
    }

    // ---------- pages ----------

    private fun showTab() {
        paintTabs()
        when (tab) {
            0 -> page { livePage() }
            1 -> page { todayPage() }
            2 -> page { teamsPage() }
            3 -> page { leaguesPage() }
            else -> page { settingsPage() }
        }
    }

    /** Draws [draw] as the page on show. */
    private fun page(draw: () -> Unit) {
        // The phone's form lives only while its QR page is on show.
        transfer?.stop()
        transfer = null
        current = draw
        // A setting changed on the page before (an app picked for a league) can change a game's channels.
        memos.clear()
        quiet = false
        keep = null
        refresh?.let(ui::removeCallbacks)
        refresh = null
        token++
        draw()
    }

    /** Opens [draw] on top of the page on show; Back returns to it. */
    private fun push(draw: () -> Unit) {
        stack += current
        page(draw)
        focusList()
    }

    private fun clear() {
        // A row that goes with the cursor on it would hand the cursor to the first tab, and that would switch tabs.
        // Park it on the tab on show (which switches nothing) until the page puts it back.
        if (currentFocus?.parent === list) tabs[tab].requestFocus()
        list.removeAllViews()
        scroll.scrollTo(0, 0)
    }

    /**
     * Draws again in a while (see [hubRefreshMs]), keeping the cursor on the same row, as long as the page is still
     * the one on show.
     */
    private fun again(games: List<SportsGame>) {
        val t = token
        refresh?.let(ui::removeCallbacks)
        val r = Runnable {
            if (t != token || isDestroyed) return@Runnable
            today = null
            val at = currentFocus?.takeIf { it.parent === list }?.let { list.indexOfChild(it) }
            // Quiet: the old games stay until the new ones come, and the page puts the cursor back (see keepFocus).
            keep = at
            quiet = true
            current()
        }
        refresh = r
        ui.postDelayed(r, hubRefreshMs(games))
    }

    private var keep: Int? = null
    private var quiet = false

    private fun keepFocus() {
        quiet = false
        val at = keep ?: return
        keep = null
        list.post { (at downTo 0).map { list.getChildAt(it) }.firstOrNull { it?.isFocusable == true }?.requestFocus() }
    }

    /** Today's games for Live now and Today, kept for a minute. */
    private fun loadToday(done: (SportsHub.Load) -> Unit) {
        val kept = today?.takeIf { System.currentTimeMillis() - todayAt < 60_000L }
        if (kept != null) return done(kept)
        val t = token
        loading()
        SportsHub.today(this) { l ->
            today = l
            todayAt = System.currentTimeMillis()
            if (t == token && !isDestroyed) holdingFocus { done(l) }
        }
    }

    private fun loading() {
        if (quiet) return
        clear()
        list.addView(note(getString(R.string.hub_loading)))
    }

    private fun showStatus(l: SportsHub.Load) {
        status.text = when {
            l.savedAt > 0 -> getString(R.string.hub_saved, CueSports.clock(this, l.savedAt))
            l.failed && l.games.isEmpty() -> getString(R.string.hub_offline)
            else -> getString(R.string.hub_updated, CueSports.clock(this, System.currentTimeMillis()))
        }
    }

    private fun livePage() = loadToday { l ->
        showStatus(l)
        clear()
        val day = hubToday(l.games, System.currentTimeMillis(), ZoneId.systemDefault())
        if (day.live.isEmpty()) {
            list.addView(note(getString(if (l.failed && l.games.isEmpty()) R.string.hub_offline_long else R.string.hub_none_live)))
            if (day.next.isNotEmpty()) {
                list.addView(header(getString(R.string.hub_next_up)))
                day.next.take(6).forEach { list.addView(gameRow(it)) }
            }
        } else day.live.forEach { list.addView(gameRow(it)) }
        keepFocus()
        again(l.games)
    }

    private fun todayPage() = loadToday { l ->
        showStatus(l)
        clear()
        val day = hubToday(l.games, System.currentTimeMillis(), ZoneId.systemDefault())
        if (day.live.isEmpty() && day.next.isEmpty() && day.done.isEmpty()) {
            list.addView(note(getString(if (l.failed) R.string.hub_offline_long else R.string.hub_none_today)))
            list.addView(row(getString(R.string.hub_pick_leagues), "›") { push { leaguesOnPage() } })
        }
        if (day.live.isNotEmpty()) list.addView(header(getString(R.string.hub_live)))
        day.live.forEach { list.addView(gameRow(it)) }
        if (day.next.isNotEmpty()) list.addView(header(getString(R.string.hub_coming_up)))
        day.next.forEach { list.addView(gameRow(it)) }
        if (day.done.isNotEmpty()) list.addView(header(getString(R.string.hub_finals)))
        day.done.forEach { list.addView(gameRow(it)) }
        keepFocus()
        again(l.games)
    }

    private fun teamsPage() {
        val teams = CueSports.followed(this)
        if (teams.isEmpty()) {
            clear()
            list.addView(note(getString(R.string.hub_no_teams)))
            list.addView(row(getString(R.string.hub_pick_teams), "›") { push { sportsPage() } })
            return
        }
        val t = token
        loading()
        SportsHub.teams(this) { l ->
            if (t != token || isDestroyed) return@teams
            showStatus(l)
            holdingFocus { drawTeams(teams, l) }
            keepFocus()
            again(l.games)
        }
    }

    /** The team ("sport/league/id") whose next OK on a game page unfollows it. */
    private var unfollowArmed: String? = null

    /** Teams opened on My teams (by "sport/league/id"); the rest show one line each. */
    private val openTeams = HashSet<String>()

    /** My teams, A to Z: one row per team with its next game; OK opens it to its last result and next games. */
    private fun drawTeams(teams: List<FollowedTeam>, l: SportsHub.Load, focusKey: String? = null) {
        clear()
        val now = System.currentTimeMillis()
        var target: View? = null
        var firstChannel: View? = null
        var played: View? = null
        teams.sortedBy { it.name.lowercase(Locale.getDefault()) }.forEach { team ->
            val key = "${team.sport}/${team.league}/${team.teamId}"
            val games = hubTeamGames(l.games, team.teamId, now, league = "${team.sport}/${team.league}")
            val open = key in openTeams
            val logo = games.firstNotNullOfOrNull { g -> listOfNotNull(g.away, g.home).firstOrNull { it.id == team.teamId }?.logo }
                ?: hubTeamLogo(team.sport, team.league, team.abbreviation, team.teamId)
            val live = games.firstOrNull { it.state == "in" }
            val next = games.firstOrNull { it.state == "pre" }
            val about = when {
                live != null -> getString(R.string.hub_live_badge) + " · " + hubTitle(live)
                next != null -> sub(next).toString()
                games.isNotEmpty() -> hubTitle(games.last())
                else -> getString(if (l.failed) R.string.hub_offline else R.string.hub_team_quiet)
            }
            val v = row(team.name, about + if (open) "  ▾" else "  ▸", logo) {
                if (!openTeams.add(key)) openTeams.remove(key)
                drawTeams(teams, l, key)
            }
            if (key == focusKey) target = v
            list.addView(v)
            if (open) {
                if (games.isEmpty()) list.addView(note(getString(if (l.failed) R.string.hub_offline_long else R.string.hub_team_none)))
                games.forEach { g ->
                    // The game's own channels in every app that shares them, as a row of wide tiles under it: OK plays one.
                    val chans = watchChannels(g)
                    val mine = playlistChannels(g)
                    var firstTile: View? = null
                    // OK on a game with tiles goes down to its first tile; without tiles, to its page.
                    list.addView(gameRow(g, if (chans.isEmpty() && mine.isEmpty()) null else ({ firstTile?.requestFocus(); Unit }))
                        .apply { setPadding(paddingLeft + dp(32), paddingTop, paddingRight, paddingBottom) })
                    if (g.state != "post" && chans.isEmpty() && mine.isEmpty() && hubDay(g, ZoneId.systemDefault()) == LocalDate.now()) {
                        list.addView(note(getString(R.string.hub_no_tiles)).apply { setPadding(paddingLeft + dp(40), paddingTop, paddingRight, paddingBottom) })
                    }
                    if (chans.isNotEmpty() || mine.isNotEmpty()) {
                        // The playlist's own game channels first (they are the game), then what apps share.
                        val tiles = mine.map { st -> tile(st) } + chans.map { ch -> tile(ch) }
                        // Opening a team puts the cursor on its first channel, ready to play.
                        if (key == focusKey && firstChannel == null) firstChannel = tiles.first()
                        val back = returnTile
                        if (back != null && played == null) mine.indexOfFirst { it.name == back }.takeIf { it >= 0 }?.let { played = tiles[it] }
                        firstTile = tiles.first()
                        list.addView(shelf(tiles, dp(40)))
                    }
                }
            }
        }
        list.addView(row(getString(R.string.hub_change_teams), "›") { push { sportsPage() } })
        played?.let { returnTile = null }
        (played ?: (if (focusKey != null && focusKey in openTeams) firstChannel else null) ?: target)?.let { v -> list.post { v.requestFocus() } }
    }

    private fun leaguesPage() {
        clear()
        status.text = ""
        CueSports.LEAGUES.groupBy { it.group }.forEach { (group, leagues) ->
            list.addView(header(getString(group)))
            leagues.forEach { lg -> list.addView(row(lg.name, "›") { push { weekPage(lg) } }) }
        }
    }

    /** One league's next seven days, by day. */
    private fun weekPage(lg: CueSports.League) {
        val t = token
        if (!quiet) {
            clear()
            list.addView(header(lg.name))
            list.addView(note(getString(R.string.hub_loading)))
        }
        SportsHub.week(this, lg) { l ->
            if (t != token || isDestroyed) return@week
            showStatus(l)
            val f = rowOf(currentFocus)?.let { list.indexOfChild(it) }
            if (f != null && keep == null) keep = f
            clear()
            list.addView(header(getString(R.string.hub_week, lg.name)))
            val zone = ZoneId.systemDefault()
            val days = hubByDay(l.games, LocalDate.now(zone), zone)
            if (days.isEmpty()) list.addView(note(getString(if (l.failed) R.string.hub_offline_long else R.string.hub_league_none)))
            days.forEach { (d, games) ->
                list.addView(header(dayName(d)))
                games.forEach { list.addView(gameRow(it)) }
            }
            keepFocus()
            again(l.games)
        }
    }

    private fun settingsPage() {
        clear()
        status.text = ""
        val teams = CueSports.followed(this)
        list.addView(row(getString(R.string.hub_your_teams), teams.size.takeIf { it > 0 }?.let { getString(R.string.hub_n_teams, it) } ?: "›") {
            push { sportsPage() }
        })
        list.addView(row(getString(R.string.hub_leagues_on), getString(R.string.hub_n_on, SportsHub.shownLeagues(this).size)) {
            push { leaguesOnPage() }
        })
        list.addView(row(getString(R.string.hub_app_all), appName(SportsHub.ownApp(this, null)) ?: getString(R.string.hub_app_none)) {
            push { appsPage(null) }
        })
        list.addView(row(getString(R.string.hub_app_league), "›") { push { appLeaguesPage() } })
        list.addView(row(getString(R.string.hub_apps), watchApps(null).size.takeIf { it > 0 }?.let { getString(R.string.hub_n_apps, it) } ?: "›") {
            push { watchAppsPage() }
        })
        list.addView(row(getString(R.string.hub_mine), SportsHub.mine(this)?.size?.let { getString(R.string.hub_n_mine, it) } ?: getString(R.string.hub_mine_unset)) {
            push { minePage() }
        })
        list.addView(row(getString(R.string.hub_playlist), Xtream.providers(this).size.takeIf { it > 0 }?.let { getString(R.string.hub_n_providers, it) } ?: getString(R.string.hub_playlist_unset)) {
            push { playlistPage() }
        })
        list.addView(row(getString(R.string.hub_found), "›") { push { foundPage() } })
        list.addView(note(getString(R.string.hub_about)))
    }

    /**
     * My channels: which sports channels the user's own app has. OK switches one. Then Watch on says which of a game's
     * channels to look for, and a game on none of them says so, instead of sending them to a channel they do not get.
     */
    private fun minePage(focus: Int = -1) {
        clear()
        list.addView(header(getString(R.string.hub_mine)))
        list.addView(note(getString(R.string.hub_mine_about)))
        val mine = SportsHub.mine(this)
        // The usual channels, then any other a game today was on.
        val seen = today?.games.orEmpty().flatMap { it.channels }
        val all = (SportsHub.COMMON_CHANNELS + seen).distinctBy { hubNetKey(it) }.filter { hubNetKey(it).isNotEmpty() }
        var target: View? = null
        all.forEachIndexed { i, net ->
            val have = mine?.contains(hubNetKey(net)) == true
            val v = row(net, getString(if (have) R.string.hub_have else R.string.hub_have_not)) {
                SportsHub.setMine(this, net, !have)
                today = null
                minePage(i)
            }
            if (i == focus) target = v
            list.addView(v)
        }
        if (mine != null) list.addView(row(getString(R.string.hub_mine_reset), "") {
            SportsHub.clearMine(this)
            minePage()
            focusList()
        })
        target?.let { v -> list.post { v.requestFocus() } }
    }

    /** Your playlists: the providers added (OK twice removes one), adding one from the phone or by its link, and a check. */
    private fun playlistPage(focus: Int = -1) {
        clear()
        list.addView(header(getString(R.string.hub_playlist)))
        list.addView(note(getString(R.string.hub_playlist_about)))
        var target: View? = null
        Xtream.providers(this).forEachIndexed { i, p ->
            val armed = removeArmed == i
            val v = row(p.label, if (armed) getString(R.string.hub_xt_remove_again) else p.user) {
                if (armed) { Xtream.remove(this, i); removeArmed = null } else removeArmed = i
                playlistPage(i)
            }
            if (i == focus) target = v
            list.addView(v)
        }
        list.addView(row(getString(R.string.hub_xt_phone), "›") { push { phonePage() } })
        target?.let { v -> list.post { v.requestFocus() } }
    }

    /** The provider list's row that the next OK removes. */
    private var removeArmed: Int? = null

    private fun added(p: Xtream.Provider) {
        Xtream.add(this, p)
        toast(getString(R.string.hub_xt_added, p.label))
        checkPlaylists()
    }

    private fun checkPlaylists() {
        Xtream.load(this, force = true) { got ->
            if (isDestroyed) return@load
            toast(if (got == null) getString(R.string.hub_xt_failed) else getString(R.string.hub_xt_found, got.size))
        }
    }

    private var transfer: XtreamTransfer? = null

    /** A QR code for the phone: its page takes a provider's link, and each one sent is added here. */
    private fun phonePage() {
        clear()
        list.addView(header(getString(R.string.hub_xt_phone)))
        val ip = lanAddress()?.let { java.net.InetAddress.getByName(it) }?.takeIf { it.isSiteLocalAddress }
            ?: return list.addView(note(getString(R.string.hub_xt_no_wifi)))
        val t = try {
            XtreamTransfer(ip) { found -> ui.post { if (!isDestroyed) { added(found) } } }
        } catch (e: Exception) {
            return list.addView(note(getString(R.string.hub_xt_no_wifi)))
        }
        transfer = t
        list.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(ImageView(context).apply { setImageBitmap(qr(t.url, dp(200))) }, LinearLayout.LayoutParams(dp(200), dp(200)))
            addView(text(getString(R.string.hub_xt_scan), 17f).apply { maxLines = 8; setPadding(dp(24), 0, 0, 0) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
        list.addView(row(getString(R.string.hub_xt_done), "") { back() })
    }

    private fun lanAddress(): String? {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        return cm.getLinkProperties(cm.activeNetwork)?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }

    /** A plain black-on-white QR code with a four-module margin, in whole pixels per module. */
    private fun qr(text: String, maxPx: Int): android.graphics.Bitmap {
        val m = Qr.encode(text)
        val n = m.size + 8
        val px = maxOf(1, maxPx / n)
        val bmp = android.graphics.Bitmap.createBitmap(n * px, n * px, android.graphics.Bitmap.Config.RGB_565)
        bmp.eraseColor(Color.WHITE)
        val c = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint().apply { color = Color.BLACK }
        for (r in m.indices) for (col in m[r].indices) if (m[r][col]) {
            c.drawRect(((col + 4) * px).toFloat(), ((r + 4) * px).toFloat(), ((col + 5) * px).toFloat(), ((r + 5) * px).toFloat(), paint)
        }
        return bmp
    }

    /** The channels this TV's guide shares, by app: what one-press Watch can open. */
    private fun foundPage() {
        val t = token
        clear()
        list.addView(header(getString(R.string.hub_found)))
        TvGuide.channels(this) { all ->
            if (t != token || isDestroyed) return@channels
            if (all.isEmpty()) return@channels list.addView(note(getString(R.string.hub_found_none)))
            all.groupBy { it.pkg }.forEach { (pkg, chans) ->
                list.addView(header(getString(R.string.hub_found_app, appName(pkg) ?: pkg, chans.size)))
                chans.take(200).forEach { ch -> list.addView(row(ch.name, "", icon = resolve(pkg)) { start(ch.intent) }) }
            }
        }
    }

    /** Your teams, 1: the sports. */
    private fun sportsPage() {
        clear()
        list.addView(header(getString(R.string.hub_your_teams)))
        val mine = CueSports.followed(this)
        CueSports.LEAGUES.filter { it.teams }.forEach { lg ->
            val n = mine.filter { it.sport == lg.sport && it.league == lg.league }
            list.addView(row(lg.name, n.joinToString(", ") { it.abbreviation }.ifEmpty { "›" }) { push { teamPickPage(lg) } })
        }
    }

    /** Your teams, 2: one league's teams; OK follows or unfollows. */
    private fun teamPickPage(lg: CueSports.League) {
        val t = token
        clear()
        list.addView(header(lg.name))
        list.addView(note(getString(R.string.hub_loading)))
        CueSports.teams(lg.sport, lg.league) { teams ->
            if (t != token || isDestroyed) return@teams
            drawTeams(lg, teams)
        }
    }

    private fun drawTeams(lg: CueSports.League, teams: List<CueSports.Team>, focus: Int = -1) {
        clear()
        list.addView(header(lg.name))
        if (teams.isEmpty()) return list.addView(note(getString(R.string.hub_offline_long)))
        val ids = CueSports.followed(this).filter { it.sport == lg.sport && it.league == lg.league }.map { it.teamId }.toSet()
        teams.forEachIndexed { i, team ->
            list.addView(row(team.name, if (team.id in ids) getString(R.string.hub_following) else "", team.logo) {
                if (team.id in ids) CueSports.unfollow(this, lg.sport, lg.league, team.id) else CueSports.follow(this, lg.sport, lg.league, team)
                CueSports.start(this)
                today = null
                drawTeams(lg, teams, i)
            })
        }
        if (focus >= 0) list.post { list.getChildAt(focus + 1)?.requestFocus() }
    }

    /** The leagues on Live now and Today; OK switches one. A followed team's league is always asked. */
    private fun leaguesOnPage(focus: Int = -1) {
        clear()
        list.addView(header(getString(R.string.hub_leagues_on)))
        val on = SportsHub.shownLeagues(this)
        var at = 1
        var target: View? = null
        CueSports.LEAGUES.forEach { lg ->
            val shown = lg.key in on
            val v = row(lg.name, getString(if (shown) R.string.hub_on else R.string.hub_off)) {
                SportsHub.showLeague(this, lg.key, !shown)
                today = null
                leaguesOnPage(list.indexOfChild(currentFocus ?: list))
            }
            if (at == focus) target = v
            list.addView(v)
            at++
        }
        target?.let { v -> list.post { v.requestFocus() } }
    }

    /** Watch app for one league: each league with its own app, or the one for every game. */
    /** The apps (besides [picked]) every game offers, from what was ticked, or the IPTV players on this TV. */
    private fun watchApps(picked: String?): List<String> =
        hubWatchApps(picked, SportsHub.watchApps(this), apps().map { (pkg, info) -> pkg to info.loadLabel(packageManager).toString() })

    /** Watch apps: OK ticks an app, so every game gets a Watch on row for it. */
    private fun watchAppsPage(focus: Int = -1) {
        clear()
        list.addView(header(getString(R.string.hub_apps)))
        list.addView(note(getString(R.string.hub_apps_about)))
        val on = watchApps(null)
        var target: View? = null
        apps().forEachIndexed { i, (pkg, info) ->
            val have = pkg in on
            val v = row(info.loadLabel(packageManager).toString(), getString(if (have) R.string.hub_app_ticked else R.string.hub_have_not), icon = info) {
                SportsHub.setWatchApp(this, pkg, !have, on)
                watchAppsPage(i)
            }
            if (i == focus) target = v
            list.addView(v)
        }
        target?.let { v -> list.post { v.requestFocus() } }
    }

    private fun appLeaguesPage() {
        clear()
        list.addView(header(getString(R.string.hub_app_league)))
        CueSports.LEAGUES.forEach { lg ->
            list.addView(row(lg.name, appName(SportsHub.ownApp(this, lg.key)) ?: getString(R.string.hub_app_same)) { push { appsPage(lg) } })
        }
    }

    /** The installed apps to pick from, for [lg] or (null) for every game. */
    private fun appsPage(lg: CueSports.League?) {
        clear()
        list.addView(header(lg?.let { getString(R.string.hub_app_for, it.name) } ?: getString(R.string.hub_app_all)))
        val chosen = SportsHub.ownApp(this, lg?.key)
        val pick = { pkg: String? ->
            SportsHub.setApp(this, lg?.key, pkg)
            onBackPressedQuietly()
        }
        list.addView(row(getString(if (lg == null) R.string.hub_app_none else R.string.hub_app_same), if (chosen == null) getString(R.string.hub_chosen) else "") { pick(null) })
        apps().forEach { (pkg, info) ->
            list.addView(row(info.loadLabel(packageManager).toString(), if (pkg == chosen) getString(R.string.hub_chosen) else "", icon = info) { pick(pkg) })
        }
    }

    private fun onBackPressedQuietly() {
        if (stack.isNotEmpty()) { page(stack.removeAt(stack.size - 1)); focusList() }
    }

    /** Watch on: the apps for this game, then following its teams and putting it on Cue. */
    private fun watchPage(g: SportsGame) {
        clear()
        val lg = SportsHub.league(g.league)
        list.addView(text(hubTitle(g), 24f, bold = true).apply { setPadding(dp(8), dp(12), dp(8), 0) })
        list.addView(note(listOfNotNull(sub(g).toString(), g.channels.joinToString(", ").ifEmpty { null }).joinToString(" · ")))
        // The game's own channels in an IPTV app that shares its channels with the TV ("NFL 07: 1pm Giants at Colts"):
        // the best way to watch, so they come first, and the cursor starts on the first.
        val gameChans = gameChannels(g)
        val mineChans = playlistChannels(g)
        if (gameChans.isNotEmpty() || mineChans.isNotEmpty()) {
            list.addView(header(getString(R.string.hub_game_channels)))
            list.addView(shelf(mineChans.map { tile(it) } + gameChans.map { tile(it) }, dp(4)))
        }
        // Where it is in an IPTV playlist, said up top so it shows even when no IPTV app was found on the TV.
        if (gameChans.isEmpty() && mineChans.isEmpty()) hubGroup(g.league)?.let { grp ->
            val look = hubLookFor(g.channels, SportsHub.mine(this))
            list.addView(note(if (look != null) getString(R.string.hub_look_for_or_group, look, grp) else getString(R.string.hub_look_in_group, grp)))
        }
        val t = token
        val picked = SportsHub.app(this, g.league)?.takeIf { launchIntent(it) != null }
        // The game itself in the TV's guide, when an app shares its guide: found after the page is up, so it goes first.
        val guideAt = list.childCount
        val teams = listOfNotNull(g.away?.name, g.home?.name)
        if (teams.size == 2) Thread {
            val shows = TvGuide.shows(applicationContext, g.start, teams)
            ui.post {
                if (t != token || isDestroyed || shows.isEmpty()) return@post
                list.addView(header(getString(R.string.hub_in_guide)), guideAt)
                shows.forEachIndexed { i, sh ->
                    list.addView(row(sh.title, "${sh.channel.name} · ${appName(sh.channel.pkg) ?: ""}", icon = resolve(sh.channel.pkg)) {
                        start(sh.channel.intent)
                    }, guideAt + 1 + i)
                }
            }
        }.start()
        // Every channel ESPN lists, each with every way this TV has to open it.
        if (g.channels.isNotEmpty()) list.addView(header(getString(R.string.hub_channels)))
        var any = false
        // The networks' channels in the apps that share them, as tiles like the game's own.
        val netTiles = g.channels.flatMap { ch -> hubGuideMatches(listOf(ch), TvGuide.known(), { it.name }, { it.pkg }, picked) }
            .map { (_, gc) -> gc }.distinctBy { it.pkg + "|" + it.name }.map { tile(it) }
        if (netTiles.isNotEmpty()) { any = true; list.addView(shelf(netTiles, dp(4))) }
        g.channels.forEach { ch ->
            hubChannelPackages(ch).firstOrNull { launchIntent(it) != null }?.let { pkg ->
                any = true
                list.addView(row(getString(R.string.hub_watch_on, appName(pkg) ?: pkg), ch, icon = resolve(pkg)) { open(pkg) })
            }
        }
        // The user's own apps (their IPTV players): each opens, and says which channel to look for.
        val mine = SportsHub.mine(this)
        val look = hubLookFor(g.channels, mine)
        // They said which channels their playlist has, and this game is on none of them.
        val missing = mine != null && g.channels.isNotEmpty() && look == null
        val own = watchApps(picked)
        // Playlists file games under a league group too ("NFL"), which often has the game when no channel does.
        val group = hubGroup(g.league)
        if (own.isNotEmpty()) {
            list.addView(header(getString(R.string.hub_your_apps)))
            if (missing && group == null) list.addView(note(getString(R.string.hub_not_mine_long, own.joinToString(", ") { appName(it) ?: it })))
        }
        own.forEach { pkg ->
            val hint = when {
                look != null && group != null -> getString(R.string.hub_look_for_or_group, look, group)
                look != null -> getString(R.string.hub_look_for, look)
                group != null -> getString(R.string.hub_look_in_group, group)
                missing -> getString(R.string.hub_not_mine)
                else -> null
            }
            list.addView(row(getString(R.string.hub_watch_on, appName(pkg) ?: pkg), hint ?: getString(R.string.hub_your_pick), icon = resolve(pkg)) {
                hint?.takeIf { look != null || group != null }?.let { toast(it) }
                open(pkg)
            })
            any = true
        }
        if (!any) list.addView(note(getString(R.string.hub_no_app, lg?.name ?: "")))
        lg?.let { list.addView(row(getString(R.string.hub_app_for, it.name), appName(SportsHub.ownApp(this, it.key)) ?: "›") { push { appsPage(it) } }) }
        // Follow either team, so its games come to My teams and to Cue.
        val (sport, league) = g.league.split('/', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val followed = CueSports.followed(this)
        if (g.name == null) listOfNotNull(g.away, g.home).forEach { s ->
            val on = followed.any { it.sport == sport && it.league == league && it.teamId == s.id }
            // Unfollowing takes a second press, so a stray OK on this page never drops a team from My teams.
            val armed = on && unfollowArmed == "${g.league}/${s.id}"
            val v = row(getString(R.string.hub_follow, s.name), when {
                armed -> getString(R.string.hub_unfollow_again)
                on -> getString(R.string.hub_following)
                else -> ""
            }, s.logo ?: hubTeamLogo(sport, league, s.abbreviation, s.id)) {
                val at = list.indexOfChild(currentFocus)
                when {
                    on && !armed -> unfollowArmed = "${g.league}/${s.id}"
                    on -> { CueSports.unfollow(this, sport, league, s.id); unfollowArmed = null }
                    else -> CueSports.follow(this, sport, league, CueSports.Team(s.id, s.name, s.abbreviation, s.logo))
                }
                CueSports.start(this)
                today = null
                page { watchPage(g) }
                if (at >= 0) list.post { list.getChildAt(at)?.requestFocus() }
            }
            list.addView(v)
        }
        if (g.state != "post") {
            val pinned = CueSports.pinned(this).any { it.eventId == g.id }
            list.addView(row(getString(R.string.hub_on_cue), getString(if (pinned) R.string.hub_on else R.string.hub_off)) {
                if (pinned) CueSports.unpinGame(this, g.id)
                else CueSports.pinGame(this, CueSports.NowGame(sport, league, lg?.name ?: league, g.id, hubTitle(g), g.away?.logo ?: g.logo,
                    g.home?.logo, g.state == "in", g.start, name = CueSports.label(this, g)))
                CueSports.start(this)
                page { watchPage(g) }
                focusList()
            })
        }
    }

    // ---------- rows ----------

    private fun text(s: CharSequence, size: Float, bold: Boolean = false, alpha: Float = 1f) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(Color.WHITE)
        this.alpha = alpha
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun header(s: String) = text(s.uppercase(Locale.getDefault()), 14f, bold = true, alpha = 0.6f).apply {
        setPadding(dp(8), dp(18), dp(8), dp(6))
    }

    private fun note(s: String) = text(s, 17f, alpha = 0.8f).apply {
        maxLines = 4
        setPadding(dp(8), dp(10), dp(8), dp(10))
    }

    /** A card the cursor can land on: it lifts and lights when selected. */
    private fun card(onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        minimumHeight = dp(60)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        val bg = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(CARD) }
        background = bg
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
        setOnFocusChangeListener { v, has ->
            bg.setColor(if (has) CARD_LIT else CARD)
            bg.setStroke(if (has) dp(2) else 0, Color.WHITE)
            v.animate().scaleX(if (has) 1.015f else 1f).scaleY(if (has) 1.015f else 1f).setDuration(140).start()
        }
        setOnClickListener { onClick() }
    }

    /** A wide channel tile: the app's icon, the channel's name, and the app (with HD or SD when the name says). */
    private fun tile(ch: TvGuide.Channel) = tile(ch.name, appName(ch.pkg) ?: ch.pkg, resolve(ch.pkg)) { start(ch.intent) }

    /** A channel from the user's own playlist: OK plays it in Andromeda's player. */
    private fun tile(s: Xtream.Stream) = tile(s.name, getString(R.string.hub_playlist_short), null) { playStream(s) }

    /** A row of [tiles] that scrolls sideways, [start] in from the left. */
    private fun shelf(tiles: List<View>, start: Int) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        clipToPadding = false
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(start, dp(4), dp(8), dp(10))
            tiles.forEach { addView(it) }
        })
    }

    private fun tile(name: String, from: String, icon: ResolveInfo?, onClick: () -> Unit) = card(onClick).apply {
        layoutParams = LinearLayout.LayoutParams(dp(270), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
        minimumHeight = dp(56)
        if (icon != null) addView(ImageView(context).apply { setImageDrawable(icon.loadIcon(packageManager)) },
            LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(12) })
        val quality = when {
            Regex("\\bSD\\b").containsMatchIn(name) -> "  ·  SD"
            Regex("\\b(HD|FHD|4K|UHD)\\b", RegexOption.IGNORE_CASE).containsMatchIn(name) -> "  ·  HD"
            else -> ""
        }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(name, 15f, bold = true))
            addView(text(from + quality, 12f, alpha = 0.75f))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun row(title: String, value: String, logo: String? = null, icon: ResolveInfo? = null, onClick: () -> Unit) = card(onClick).apply {
        if (logo != null) addView(logoView(logo), LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(14) })
        if (icon != null) addView(ImageView(context).apply { setImageDrawable(icon.loadIcon(packageManager)) },
            LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(14) })
        addView(text(title, 18f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (value.isNotEmpty()) addView(text(value, 15f, alpha = 0.7f), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(16) })
    }

    /** A game: both logos, who plays (and the score), when or how far along, and who shows it. */
    /**
     * A game. OK goes straight to its channel when the TV's guide has it (in the league's own app first), else to
     * Watch on; holding OK always opens Watch on, with every way to watch it.
     */
    private fun gameRow(g: SportsGame, onClick: (() -> Unit)? = null) = card {
        onClick?.invoke() ?: push { watchPage(g) }
    }.apply {
        val pics = if (g.name == null && (g.away?.logo != null || g.home?.logo != null)) listOf(g.away?.logo, g.home?.logo) else listOf(g.logo)
        pics.forEach { url ->
            addView(if (url != null) logoView(url) else View(context), LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })
        }
        val words = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(hubTitle(g), 19f, bold = g.state == "in"))
            addView(text(sub(g), 15f, alpha = 0.75f))
        }
        addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        val mine = SportsHub.mine(this@SportsHubActivity)
        val side = gameChannels(g).firstOrNull()?.let { "▶ " + getString(R.string.hub_n_game_channels, gameChannels(g).size) }
            ?: direct(g)?.let { (net, ch) -> "▶ $net · ${appName(ch.pkg) ?: ch.pkg}" }
            ?: hubLookFor(g.channels, mine)?.let { have -> if (mine != null) "✓ $have" else g.channels.take(2).joinToString(" · ") }
            ?: hubGroup(g.league)?.let { getString(R.string.hub_group_short, it) }
            ?: if (g.channels.isNotEmpty()) getString(R.string.hub_not_mine) else ""
        // The playlist's league group goes with the channels: "FOX · NFL group".
        val withGroup = hubGroup(g.league)?.takeIf { direct(g) == null && side.isNotEmpty() && !side.endsWith(getString(R.string.hub_group_short, it)) }
            ?.let { "$side · " + getString(R.string.hub_group_short, it) } ?: side
        if (withGroup.isNotEmpty()) addView(text(withGroup, 15f, alpha = 0.75f),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(16) })
    }

    /** The game's channels in the user's own playlist ("NFL 07: 1pm Giants at Colts"), full quality first. */
    private fun playlistChannels(g: SportsGame): List<Xtream.Stream> = memo("playlist", g) {
        val teams = listOfNotNull(g.away?.name, g.home?.name)
        if (g.state == "post" || teams.size < 2) emptyList() else hubGameChannels(Xtream.known(), teams) { it.name }.take(12)
    }

    /**
     * Plays a playlist channel in Andromeda's own player: the provider may be set up only here, in no IPTV app, and
     * IPTV apps don't take a channel handed to them anyway.
     */
    private fun playStream(st: Xtream.Stream) {
        // Kept in case Android closes the hub while the channel plays (see comeBack).
        getSharedPreferences(RETURN, MODE_PRIVATE).edit().putLong("at", System.currentTimeMillis()).putInt("tab", tab)
            .putStringSet("open", HashSet(openTeams)).putString("tile", st.name).apply()
        start(PlayerActivity.intent(this, st.name, Xtream.urls(st)))
    }

    /** The playlist channel whose tile takes the cursor when My teams is drawn, after the player. */
    private var returnTile: String? = null

    /** Puts back the tab and open teams saved when a channel started playing, if that was in the last six hours. */
    private fun comeBack() {
        val p = getSharedPreferences(RETURN, MODE_PRIVATE)
        val at = p.getLong("at", 0L)
        if (at > 0L && System.currentTimeMillis() - at < 6 * 3_600_000L) {
            tab = p.getInt("tab", tab).coerceIn(0, tabs.size - 1)
            openTeams += p.getStringSet("open", emptySet()).orEmpty()
            returnTile = p.getString("tile", null)
        }
        p.edit().clear().apply()
    }

    /**
     * Every channel on the TV's guide that shows [g]: its own game channels ("NFL 07: Giants at Colts") first, then the
     * networks ESPN lists for it (FOX) in each app that shares them. None for a game that is over.
     */
    private fun watchChannels(g: SportsGame): List<TvGuide.Channel> = memo("watch", g) {
        if (g.state == "post") emptyList() else {
            val nets = hubGuideMatches(g.channels, TvGuide.known(), { it.name }, { it.pkg }, SportsHub.app(this, g.league)).map { it.second }
            (gameChannels(g) + nets).distinctBy { it.pkg + "|" + it.name }
        }
    }

    /** The game's own channels on the TV's guide, by both team names; none for a game that is over. */
    private fun gameChannels(g: SportsGame): List<TvGuide.Channel> = memo("game", g) {
        val teams = listOfNotNull(g.away?.name, g.home?.name)
        if (g.state == "post" || teams.size < 2) emptyList() else hubGameChannels(TvGuide.known(), teams) { it.name }
    }

    /** The channel one press opens: the first of the game's channels the guide has, the league's own app first. */
    private fun direct(g: SportsGame): Pair<String, TvGuide.Channel>? = memo("direct", g) {
        listOfNotNull(if (g.state == "post") null
            else hubGuideMatches(g.channels, TvGuide.known(), { it.name }, { it.pkg }, SportsHub.app(this, g.league)).firstOrNull())
    }.firstOrNull()

    // Each game's channels, worked out once while the TV's guide and the playlist stay the same: drawing Today asks
    // for hundreds of games, several times each, and doing the matching every time froze the hub.
    private val memos = HashMap<String, List<Any>>()
    private var memoGuide: Any? = null
    private var memoPlaylist: Any? = null

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> memo(kind: String, g: SportsGame, make: () -> List<T>): List<T> {
        val guide = TvGuide.known()
        val playlist = Xtream.known()
        if (guide !== memoGuide || playlist !== memoPlaylist) { memos.clear(); memoGuide = guide; memoPlaylist = playlist }
        val key = "$kind|${g.id}|${g.state}|${g.league}"
        return memos.getOrPut(key) { make() } as List<T>
    }

    /** "LIVE · 3rd · 8:12 · NFL", "Today 8:20 PM · NFL", or "Final · NFL". */
    private fun sub(g: SportsGame): CharSequence {
        val league = SportsHub.league(g.league)?.name
        val zone = ZoneId.systemDefault()
        val state = when {
            g.state == "in" -> getString(R.string.hub_live_badge) + " · " + (if (g.name != null) g.shortDetail else sportsDetail(g.shortDetail))
            g.state == "pre" -> "${dayName(hubDay(g, zone))} ${CueSports.clock(this, g.start)}"
            g.completed && g.name == null -> getString(R.string.isl_sports_final)
            else -> g.shortDetail
        }
        val s = SpannableString(listOfNotNull(state, league).joinToString(" · "))
        if (g.state == "in") s.setSpan(ForegroundColorSpan(LIVE), 0, getString(R.string.hub_live_badge).length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return s
    }

    private fun dayName(d: LocalDate): String {
        val today = LocalDate.now(ZoneId.systemDefault())
        return when (d) {
            today -> getString(R.string.hub_day_today)
            today.plusDays(1) -> getString(R.string.hub_day_tomorrow)
            else -> DateFormat.format(DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEMMMd"),
                d.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()).toString()
        }
    }

    // ---------- apps ----------

    /** Every app the TV can open, by name, without Andromeda itself. */
    private fun apps(): List<Pair<String, ResolveInfo>> {
        val pm = packageManager
        val found = listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER).flatMap { c ->
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(c), 0)
        }
        return found.map { it.activityInfo.packageName to it }.filter { it.first != packageName }.distinctBy { it.first }
            .sortedBy { it.second.loadLabel(pm).toString().lowercase(Locale.getDefault()) }
    }

    private fun resolve(pkg: String): ResolveInfo? = launchIntent(pkg)?.let { packageManager.resolveActivity(it, 0) }

    private fun appName(pkg: String?): String? = pkg?.let {
        try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(it, 0)).toString() } catch (e: Exception) { null }
    }

    private fun launchIntent(pkg: String): Intent? =
        packageManager.getLeanbackLaunchIntentForPackage(pkg) ?: packageManager.getLaunchIntentForPackage(pkg)

    private fun open(pkg: String) {
        val i = launchIntent(pkg) ?: return toast(getString(R.string.hub_app_gone))
        try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { toast(getString(R.string.hub_app_gone)) }
    }

    private fun start(i: Intent) {
        try { startActivity(i) } catch (e: Exception) { toast(getString(R.string.hub_app_gone)) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------- logos ----------

    private fun logoView(url: String) = ImageView(this).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        tag = url
        logos.get(url)?.let { setImageBitmap(it); return@apply }
        if (url in failedLogos) return@apply
        val px = dp(72)
        logoIo.execute {
            val b = try { fetchLogo(url, px) } catch (e: Exception) { null }
            ui.post {
                if (b == null) failedLogos += url else logos.put(url, b)
                if (b != null && tag == url && !isDestroyed) setImageBitmap(b)
            }
        }
    }

    /** ESPN's 500 px logo, scaled down to about [px] so a long list stays light. */
    private fun fetchLogo(url: String, px: Int): Bitmap? {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("User-Agent", "tvhome-cue")
        }
        val bytes = try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= px) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    companion object {
        /** Which tab opens first: 0 Live now, 1 Today, 2 My teams, 3 Leagues, 4 Settings. */
        const val EXTRA_TAB = "tab"
        // How long the cursor rests on a tab before its page is drawn.
        private const val TAB_REST_MS = 350L
        private const val RETURN = "sports-hub-return"
        private const val BACKGROUND = 0xFF070A14.toInt() // deep space blue
        private const val BACKGROUND_TOP = 0xFF141B38.toInt()
        private const val CARD = 0x17FFFFFF
        private const val CARD_LIT = 0x38FFFFFF
        private const val LIVE = 0xFFFF5A5F.toInt()
        private const val INK_DARK = 0xFF10131F.toInt()
    }
}
