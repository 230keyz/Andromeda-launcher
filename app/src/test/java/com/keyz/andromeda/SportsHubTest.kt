package com.keyz.andromeda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class SportsHubTest {
    private val ny = ZoneId.of("America/New_York")
    private val london = ZoneId.of("Europe/London")
    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun at(y: Int, m: Int, d: Int, h: Int, zone: ZoneId = ny) = ZonedDateTime.of(y, m, d, h, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun game(id: String, state: String, start: Long, away: String = "2", home: String = "6", completed: Boolean = state == "post",
                     channels: List<String> = emptyList()) = SportsGame(
        id, "football/nfl", start, state, completed, "8:12 - 3rd", "8:12 - 3rd Quarter",
        SportsSide(away, "BUF", "Bills", "21", null), SportsSide(home, "DAL", "Cowboys", "17", null), channels = channels,
    )

    // ---------- days ----------

    @Test fun newYorkDayIsOneEspnDay() = assertEquals(listOf("20261129"), hubDays(at(2026, 11, 29, 12), ny, 1))

    @Test fun londonDayCrossesEspnMidnight() =
        // London's 29 November runs from 19:00 on the 28th to 18:59 on the 29th in New York.
        assertEquals(listOf("20261128", "20261129"), hubDays(at(2026, 11, 29, 12, london), london, 1))

    @Test fun weekHasSevenDaysInNewYork() =
        assertEquals((29..30).map { "202611$it" } + (1..5).map { "2026120$it" }, hubDays(at(2026, 11, 29, 12), ny, 7))

    // ---------- today ----------

    @Test fun todaySplitsLiveNextAndDone() {
        val now = at(2026, 11, 29, 15)
        val t = hubToday(listOf(
            game("late", "pre", at(2026, 11, 29, 20)), game("soon", "pre", at(2026, 11, 29, 16)),
            game("on", "in", at(2026, 11, 29, 13)), game("over", "post", at(2026, 11, 29, 10)),
            game("tomorrow", "pre", at(2026, 11, 30, 13)), game("yesterday", "post", at(2026, 11, 28, 20)),
        ), now, ny)
        assertEquals(listOf("on"), t.live.map { it.id })
        assertEquals(listOf("soon", "late"), t.next.map { it.id })
        assertEquals(listOf("over"), t.done.map { it.id })
    }

    @Test fun gameFromLastNightStillOnIsLive() {
        val now = at(2026, 11, 29, 0) + hour / 2
        assertEquals(listOf("ot"), hubToday(listOf(game("ot", "in", at(2026, 11, 28, 22))), now, ny).live.map { it.id })
    }

    @Test fun byDayGroupsAndSorts() {
        val from = LocalDate.of(2026, 11, 29)
        val days = hubByDay(listOf(
            game("b", "pre", at(2026, 11, 30, 20)), game("a", "pre", at(2026, 11, 30, 13)),
            game("c", "pre", at(2026, 11, 29, 20)), game("old", "post", at(2026, 11, 28, 20)),
        ), from, ny)
        assertEquals(listOf(from, from.plusDays(1)), days.map { it.first })
        assertEquals(listOf("a", "b"), days[1].second.map { it.id })
    }

    // ---------- my teams ----------

    @Test fun teamShowsLastWeekAndNextWeek() {
        val now = at(2026, 11, 29, 15)
        val games = listOf(
            game("old", "post", now - 10 * day), game("last", "post", now - 3 * day), game("before", "post", now - 6 * day),
            game("now", "in", now - hour), game("n1", "pre", now + day), game("n2", "pre", now + 6 * day),
            game("n3", "pre", now + 8 * day), game("other", "pre", now + day, away = "19", home = "21"),
        )
        assertEquals(listOf("before", "last", "now", "n1", "n2"), hubTeamGames(games, "2", now).map { it.id })
    }

    @Test fun postponedGameIsNoResult() {
        val now = at(2026, 11, 29, 15)
        assertTrue(hubTeamGames(listOf(game("pp", "post", now - day, completed = false)), "2", now).isEmpty())
    }

    // ---------- watch on ----------

    @Test fun channelFindsItsApp() = assertEquals("com.amazon.amazonvideo.livingroom", hubChannelPackages("Prime Video").first())
    @Test fun espnPlusIsEspn() = assertEquals(listOf("com.espn.score_center"), hubChannelPackages("ESPN+"))
    @Test fun unknownChannelHasNoApp() = assertTrue(hubChannelPackages("WGN").isEmpty())

    @Test fun pickedAppComesFirstThenChannels() {
        val installed = setOf("com.iptv.app", "com.cbs.ott", "com.espn.score_center")
        assertEquals(
            listOf("com.iptv.app" to null, "com.cbs.ott" to "CBS", "com.espn.score_center" to "ESPN+"),
            hubWatch(listOf("CBS", "Paramount+", "ESPN+", "Prime Video"), "com.iptv.app") { it in installed },
        )
    }

    @Test fun pickedAppNotInstalledIsLeftOut() =
        assertEquals(listOf("com.cbs.ott" to "CBS"), hubWatch(listOf("CBS"), "com.gone") { it == "com.cbs.ott" })

    @Test fun pickedAppThatIsAlsoTheChannelShowsOnce() =
        assertEquals(listOf("com.cbs.ott" to null), hubWatch(listOf("CBS"), "com.cbs.ott") { true })

    // ---------- words ----------

    @Test fun liveTitleHasTheScore() = assertEquals("Bills 21 – 17 Cowboys", hubTitle(game("1", "in", 0L)))
    @Test fun upcomingTitleHasNoScore() = assertEquals("Bills at Cowboys", hubTitle(game("1", "pre", 0L)))
    @Test fun postponedTitleHasNoScore() = assertEquals("Bills at Cowboys", hubTitle(game("1", "post", 0L, completed = false)))

    @Test fun eventShowsByName() = assertEquals("UFC 320", hubTitle(SportsGame("9", "mma/ufc", 0L, "pre", false, "", "", null, null, "UFC 320")))

    @Test fun refreshIsQuickWhileLive() = assertEquals(30_000L, hubRefreshMs(listOf(game("1", "pre", 0L), game("2", "in", 0L))))
    @Test fun refreshIsSlowOtherwise() = assertEquals(300_000L, hubRefreshMs(listOf(game("1", "pre", 0L))))

    // ---------- channels on the TV guide ----------

    @Test fun iptvNameMatchesNetwork() = assertTrue(hubChannelMatches("ESPN", "US: ESPN HD"))
    @Test fun espnIsNotEspn2() = assertFalse(hubChannelMatches("ESPN", "US: ESPN2 FHD"))
    @Test fun spacedNumberJoins() = assertTrue(hubChannelMatches("ESPN2", "ESPN 2 HD"))
    @Test fun espnIsNotEspnNews() = assertFalse(hubChannelMatches("ESPN", "ESPN News"))
    @Test fun foxIsNotFoxSports() = assertFalse(hubChannelMatches("FOX", "US: Fox Sports 1"))
    @Test fun localStationMatches() = assertTrue(hubChannelMatches("CBS", "CBS 2 New York"))
    @Test fun coastIsDressing() = assertTrue(hubChannelMatches("TNT", "TNT (East)"))
    @Test fun plusIsAWord() = assertFalse(hubChannelMatches("ESPN", "ESPN+ 12"))
    @Test fun shortNameNeedsExact() = assertFalse(hubChannelMatches("NBC", "CNBC"))

    @Test fun guidePrefersPickedAppOncePerApp() {
        val guide = listOf("a" to "US: ESPN", "b" to "ESPN HD", "b" to "ESPN FHD", "b" to "CBS")
        assertEquals(listOf("ESPN" to ("b" to "ESPN HD"), "ESPN" to ("a" to "US: ESPN"), "CBS" to ("b" to "CBS")),
            hubGuideMatches(listOf("ESPN", "CBS"), guide, { it.second }, { it.first }, "b"))
    }

    @Test fun guideTitleNamesBothTeams() = assertTrue(hubTitleNames("NFL: Buffalo Bills vs Dallas Cowboys", listOf("Bills", "Cowboys")))
    @Test fun guideTitleNeedsBoth() = assertFalse(hubTitleNames("NFL Live: Bills preview", listOf("Bills", "Cowboys")))

    // ---------- my channels ----------

    @Test fun netKeyIgnoresDressing() = assertEquals("usa net", hubNetKey("USA NET HD"))
    @Test fun lookForFirstWhenNotSaid() = assertEquals("USA Net", hubLookFor(listOf("USA Net", "Universo"), null))
    @Test fun lookForOneTheyHave() = assertEquals("Universo", hubLookFor(listOf("USA Net", "Universo"), setOf("universo")))
    @Test fun lookForNoneTheyHave() = assertEquals(null, hubLookFor(listOf("USA Net"), setOf("espn")))

    // ---------- watch apps ----------

    private val tv = listOf("ar.tvplayer.tv" to "TiviMate", "com.tub.player" to "TubPlayer", "com.netflix.ninja" to "Netflix",
        "com.cbs.ott" to "Paramount+")

    @Test fun iptvAppsAreFound() = assertEquals(listOf("ar.tvplayer.tv", "com.tub.player"), hubWatchApps(null, null, tv))
    @Test fun pickedAppComesFirstOnce() =
        assertEquals(listOf("com.tub.player", "ar.tvplayer.tv"), hubWatchApps("com.tub.player", null, tv))
    @Test fun tickedAppsReplaceFound() = assertEquals(listOf("com.netflix.ninja"), hubWatchApps(null, setOf("com.netflix.ninja", "gone"), tv))
    @Test fun noneTickedIsNone() = assertTrue(hubWatchApps(null, emptySet(), tv).isEmpty())

    @Test fun nflGamesAreInTheNflGroup() = assertEquals("NFL", hubGroup("football/nfl"))
    @Test fun collegeFootballGroup() = assertEquals("NCAA football", hubGroup("football/college-football"))
    @Test fun soccerHasNoGroup() = assertEquals(null, hubGroup("soccer/eng.1"))

    // ---------- tabs ----------

    @Test fun rightFromLiveIsToday() = assertEquals(1, hubNextTab(0, true, 5))
    @Test fun leftFromTeamsIsToday() = assertEquals(1, hubNextTab(2, false, 5))
    @Test fun tabsStopAtTheEnds() = assertEquals(listOf(0, 4), listOf(hubNextTab(0, false, 5), hubNextTab(4, true, 5)))

    // ---------- game channels ----------

    @Test fun gameChannelNamesBothTeams() = assertTrue(hubGameChannel("NFL 07: 1pm Giants at Colts", listOf("Giants", "Colts")))
    @Test fun gameChannelNeedsBoth() = assertFalse(hubGameChannel("NFL 08: 1pm Jets at Dolphins", listOf("Giants", "Dolphins")))
    @Test fun netsAreNotHornets() = assertFalse(hubGameChannel("NBA 03: Hornets vs Knicks", listOf("Nets", "Knicks")))
    @Test fun shortCollegeNameCountsWhole() = assertTrue(hubGameChannel("NCAAF 04: UCF at Texas Tech", listOf("UCF", "Texas Tech")))
    @Test fun fullQualityFirst() = assertEquals(listOf("NFL 07: 1pm Giants at Colts", "NFL SD 07: 1pm Giants at Colts"),
        hubGameChannels(listOf("NFL SD 07: 1pm Giants at Colts", "FOX (WXXA) Albany NY", "NFL 07: 1pm Giants at Colts"),
            listOf("Giants", "Colts")) { it })

    // ---------- my teams by league ----------

    @Test fun sameNumberInAnotherLeagueIsNotMyTeam() {
        val now = at(2026, 11, 29, 15)
        val nfl = game("titans", "pre", now + day)
        val mlb = SportsGame("yanks", "baseball/mlb", now + day, "pre", false, "", "", SportsSide("2", "NYY", "Yankees", "", null),
            SportsSide("9", "BOS", "Red Sox", "", null))
        assertEquals(listOf("yanks"), hubTeamGames(listOf(nfl, mlb), "2", now, league = "baseball/mlb").map { it.id })
    }

    @Test fun yankeesLogoByAbbreviation() =
        assertEquals("https://a.espncdn.com/i/teamlogos/mlb/500/nyy.png", hubTeamLogo("baseball", "mlb", "NYY", "10"))
    @Test fun collegeLogoByNumber() =
        assertEquals("https://a.espncdn.com/i/teamlogos/ncaa/500/183.png", hubTeamLogo("basketball", "mens-college-basketball", "SYR", "183"))

    // ---------- playlist ----------

    @Test fun serverGetsAScheme() = assertEquals("http://myhost.tv:8080", hubXtreamServer(" myhost.tv:8080/ "))
    @Test fun serverDropsThePath() = assertEquals("https://myhost.tv", hubXtreamServer("https://myhost.tv/get.php?username=a&password=b"))
    @Test fun emptyServerStaysEmpty() = assertEquals("", hubXtreamServer("  "))

    @Test fun providerLinkGivesAllThree() = assertEquals(Triple("http://myhost.tv:8080", "keyz", "p@ss"),
        hubXtreamLink("http://myhost.tv:8080/get.php?username=keyz&password=p%40ss&type=m3u_plus&output=ts"))
    @Test fun linkWithoutPasswordIsNone() = assertEquals(null, hubXtreamLink("http://myhost.tv:8080/get.php?username=keyz"))
    @Test fun notALinkIsNone() = assertEquals(null, hubXtreamLink("hello there"))
}
