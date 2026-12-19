package app.tempo.player

import androidx.test.core.app.ApplicationProvider
import app.tempo.player.data.Db
import app.tempo.player.data.Kind
import app.tempo.player.data.PlayEntry
import app.tempo.player.data.Guide
import app.tempo.player.data.Epg
import app.tempo.player.data.Repo
import app.tempo.player.data.SyncState
import app.tempo.player.data.XtreamApi
import app.tempo.player.data.XtreamException
import app.tempo.player.ui.Playlist
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DataTest {
    private val http = OkHttpClient()
    private val api = XtreamApi(http)
    private var panel: FakePanel? = null

    private fun panel(channels: Int = 50, quirks: Boolean = false) = FakePanel(channels, quirks).also { panel = it }
    private fun repo(db: Db = Db(ApplicationProvider.getApplicationContext(), null)) =
        Repo(ApplicationProvider.getApplicationContext(), http, db)

    @After
    fun tearDown() {
        panel?.server?.shutdown()
    }

    @Test
    fun login_reads_account_and_stream_origin() {
        val p = panel()
        val a = api.login(p.url, "demo", "demo")
        assertEquals("http://127.0.0.1:${p.server.port}/", a.baseUrl)
        assertEquals("http://127.0.0.1:${p.server.port}", a.origin)
        assertEquals(1893456000L, a.expDate)
        assertEquals(2, a.maxConnections)
        assertEquals("/player_api.php?username=demo&password=demo", p.paths.first())
    }

    @Test
    fun login_rejects_bad_password_and_non_panels() {
        val p = panel()
        try {
            api.login(p.url, "demo", "nope"); fail()
        } catch (e: XtreamException) {
            assertTrue(e.badCredentials)
        }
        try {
            api.login(p.url + "/somewhere", "demo", "demo"); fail()
        } catch (e: XtreamException) {
            assertFalse(e.badCredentials)
        }
        try {
            api.login("127.0.0.1:1", "demo", "demo"); fail()
        } catch (e: XtreamException) {
            assertTrue(e.message!!.startsWith("Cannot reach"))
        }
    }

    @Test
    fun login_follows_a_redirect_and_keeps_the_new_address() {
        val p = panel()
        val a = api.login(p.url + "/old", "demo", "demo")
        assertEquals("http://127.0.0.1:${p.server.port}/", a.baseUrl)
    }

    @Test
    fun url_helpers() {
        assertEquals("http://example.com:8080/", XtreamApi.normalizeBaseUrl("Example.com:8080"))
        assertEquals("https://h/panel/", XtreamApi.normalizeBaseUrl("https://h/panel"))
        assertEquals("http://h/", XtreamApi.normalizeBaseUrl("http://h/player_api.php?username=a&password=b"))
        assertNull(XtreamApi.normalizeBaseUrl("   "))
        val p = panel()
        val a = api.login(p.url, "demo", "demo")
        assertEquals("${a.origin}/live/demo/demo/7.ts", XtreamApi.liveUrl(a, 7, "ts"))
        assertEquals("${a.origin}/live/demo/demo/7.m3u8", XtreamApi.liveUrl(a, 7, "m3u8"))
        assertEquals("${a.origin}/movie/demo/demo/501.mkv", XtreamApi.movieUrl(a, 501, "mkv"))
        assertEquals("${a.origin}/series/demo/demo/9001.mp4", XtreamApi.episodeUrl(a, "9001", ""))
        assertEquals("Hello", XtreamApi.decodeText("SGVsbG8="))
        assertEquals("Plain title!", XtreamApi.decodeText("Plain title!"))
    }

    @Test
    fun details_and_epg() {
        val p = panel()
        val a = api.login(p.url, "demo", "demo")
        val epg = api.shortEpg(a, 1001)
        assertEquals(listOf("Evening News", "Weather"), epg.map { it.title })
        assertTrue(epg[0].start < epg[0].end)
        assertEquals("Movie plot.", api.movieDetail(a, 501).plot)
        val s = api.seriesDetail(a, 900)
        assertEquals(listOf(1, 2), s.seasons.keys.toList())
        assertEquals(listOf("9001", "9002"), s.seasons[1]!!.map { it.id })   // sorted by episode number
    }

    @Test
    fun series_detail_accepts_array_of_arrays() {
        val p = panel(quirks = true)
        val a = api.login(p.url, "demo", "demo")
        val s = api.seriesDetail(a, 900)
        assertEquals(2, s.seasons[1]!!.size)
        assertEquals(1, s.seasons[2]!!.size)
    }

    @Test
    fun sync_imports_everything_and_queries_work() = runBlocking {
        val p = panel(channels = 50)
        val r = repo()
        r.login(p.url, "demo", "demo")
        r.sync()
        assertEquals(SyncState.Idle, r.sync.value)
        assertEquals(50, r.db.count(Kind.LIVE))
        assertEquals(1, r.db.count(Kind.MOVIE))
        assertEquals(1, r.db.count(Kind.SERIES))
        // the empty category is hidden
        assertEquals(listOf("News" to 25, "Sports" to 25), r.db.categories(Kind.LIVE).map { it.name to it.count })
        assertEquals(25, r.db.items(Kind.LIVE, "2", false, null).size)
        assertEquals("Channel 1 SD", r.db.items(Kind.LIVE, null, false, null, 10, 0).first().name)
        assertEquals(10, r.db.items(Kind.LIVE, null, false, null, 10, 0).size)
        assertEquals(40, r.db.items(Kind.LIVE, null, false, null, -1, 10).size)
        assertEquals(
            listOf("Channel 5 SD", "Channel 15 SD", "Channel 25 SD", "Channel 35 SD", "Channel 45 SD", "Channel 50 HD"),
            r.db.items(Kind.LIVE, null, false, "nel 5").map { it.name },      // each word anywhere in the name
        )
        assertEquals(listOf("Channel 50 HD"), r.db.items(Kind.LIVE, null, false, "nel 50").map { it.name })
        assertEquals(0, r.db.items(Kind.LIVE, null, false, "100%").size)
        assertEquals("mkv", r.db.item(Kind.MOVIE, 501)!!.ext)
        assertFalse(r.needsSync())
    }

    @Test
    fun favourites_and_resume_survive_a_refresh() = runBlocking {
        val p = panel()
        val r = repo()
        r.login(p.url, "demo", "demo")
        r.sync()
        r.db.setFav(Kind.LIVE, 1003, true)
        r.db.saveProgress("m501", 60_000, 5_400_000)
        r.sync()
        assertEquals(listOf(1003), r.db.items(Kind.LIVE, null, true, null).map { it.id })
        assertTrue(r.db.item(Kind.LIVE, 1003)!!.fav)
        assertEquals(1, r.db.favCount(Kind.LIVE))
        assertEquals(60_000L to 5_400_000L, r.db.progress("m501"))
        r.db.setFav(Kind.LIVE, 1003, false)
        assertEquals(0, r.db.favCount(Kind.LIVE))
        assertEquals(50, r.db.count(Kind.LIVE))   // a refresh replaces, it does not duplicate
    }

    @Test
    fun sync_handles_object_shaped_lists_and_string_ids() = runBlocking {
        val p = panel(channels = 30, quirks = true)
        val r = repo()
        r.login(p.url, "demo", "demo")
        r.sync()
        assertEquals(30, r.db.count(Kind.LIVE))
        assertNotNull(r.db.item(Kind.LIVE, 1030))
    }

    @Test
    fun sync_copes_with_a_large_list() = runBlocking {
        val p = panel(channels = 60_000)
        val r = repo()
        r.login(p.url, "demo", "demo")
        val t0 = System.nanoTime()
        r.sync()
        val syncMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(60_000, r.db.count(Kind.LIVE))
        val t1 = System.nanoTime()
        val first = r.db.items(Kind.LIVE, null, false, null, 200, 0)
        val firstMs = (System.nanoTime() - t1) / 1_000_000
        val t2 = System.nanoTime()
        val hits = r.db.items(Kind.LIVE, null, false, "Channel 59999")
        val searchMs = (System.nanoTime() - t2) / 1_000_000
        assertEquals(200, first.size)
        assertEquals(1, hits.size)
        println("PERF 60k channels: sync ${syncMs} ms, first page ${firstMs} ms, search ${searchMs} ms")
    }

    @Test
    fun epg_is_cached() = runBlocking {
        val p = panel()
        val r = repo()
        r.login(p.url, "demo", "demo")
        assertEquals(2, r.epg(1001).size)
        assertEquals(2, r.epg(1001).size)
        assertEquals(1, p.paths.count { it.contains("get_short_epg") })
    }

    @Test
    fun guide_picks_what_is_on_and_the_five_after() {
        fun e(title: String, from: Long, to: Long) = Epg(title, "", from, to)
        val now = 10_000L
        val listings = listOf(
            e("Ended", 8_000, 9_000), e("On now", 9_000, 11_000), e("On now", 9_000, 11_000),
            e("A", 11_000, 12_000), e("A", 11_000, 12_000), e("B", 12_000, 13_000), e("C", 13_000, 14_000),
            e("D", 14_000, 15_000), e("E", 15_000, 16_000), e("F", 16_000, 17_000),
        ).shuffled(java.util.Random(1))
        val g = Guide.at(listings, now)
        assertEquals("On now", g.current!!.title)
        assertEquals(listOf("A", "B", "C", "D", "E"), g.next.map { it.title })    // five, each once, in order
        assertEquals(listOf("A", "B"), Guide.at(listings, now, count = 2).next.map { it.title })

        // Nothing on at this moment: what follows is still listed, and nothing old is passed off as current.
        val gap = Guide.at(listOf(e("Ended", 1, 2), e("Later", 20_000, 21_000)), now)
        assertNull(gap.current)
        assertEquals(listOf("Later"), gap.next.map { it.title })
        val stale = Guide.at(listOf(e("Yesterday", 1, 2)), now)
        assertNull(stale.current)
        assertTrue(stale.next.isEmpty())
    }

    @Test
    fun the_short_guide_asks_for_enough_to_show_five_coming_up() = runBlocking {
        val p = panel()
        p.longGuide = true
        val r = repo()
        r.login(p.url, "demo", "demo")
        val g = Guide.at(r.epg(1001), System.currentTimeMillis() / 1000)
        assertEquals("Evening News", g.current!!.title)
        assertEquals(listOf("Weather", "Quiz Hour", "Documentary", "Football", "Late Film"), g.next.map { it.title })
        // Still one small request per channel.
        assertTrue(p.paths.single { it.contains("get_short_epg") }.contains("limit=8"))
    }

    @Test
    fun one_item_can_be_taken_out_of_recently_watched() = runBlocking {
        val p = panel()
        val r = repo()
        r.login(p.url, "demo", "demo")
        r.sync()
        val db = r.db
        db.touchRecent(Kind.LIVE, 1001)
        db.touchRecent(Kind.LIVE, 1002)
        db.touchRecent(Kind.SERIES, 900)
        db.removeRecent(Kind.LIVE, 1001)
        assertEquals(listOf(1002), db.items(Kind.LIVE, null, false, null, recentOnly = true).map { it.id })
        assertEquals(1, db.recentCount(Kind.SERIES))      // other sections are left alone
        db.removeRecent(Kind.LIVE, 4242)                  // not there: nothing happens
        assertEquals(1, db.recentCount(Kind.LIVE))
    }

    @Test
    fun a_list_that_fails_is_tried_again_and_the_reason_is_kept() = runBlocking {
        val p = panel()
        val r = repo()
        r.retryPauses = longArrayOf(20, 20)
        r.login(p.url, "demo", "demo")
        fun asked(action: String) = synchronized(p.paths) { p.paths.count { it.contains("action=$action&") || it.endsWith("action=$action") } }
        fun fail(action: String, times: Int) = synchronized(p.failing) { p.failing[action] = times }

        // The movie list is refused once, straight after Live TV: it is asked for again and arrives.
        fail("get_vod_streams", 1)
        r.sync()
        assertEquals(SyncState.Idle, r.sync.value)
        assertEquals(2, asked("get_vod_streams"))
        assertEquals(1, asked("get_live_streams"))          // what arrived is not downloaded twice
        assertEquals(1, r.db.count(Kind.MOVIE))
        assertNull(r.lastSyncError(Kind.MOVIE))
        assertTrue(r.staleKinds().isEmpty())
        val firstSeries = r.lastSync(Kind.SERIES)

        // Series keep failing: Live TV and Movies are refreshed, and the state says what was not.
        Thread.sleep(5)
        fail("get_series", -1)
        r.sync()
        val state = r.sync.value
        assertTrue(state.toString(), state is SyncState.Failed && state.message == "Series (HTTP 500 for get_series)")
        assertEquals(1 + 3, asked("get_series"))            // the first time, then twice more after a pause
        assertEquals("HTTP 500 for get_series", r.lastSyncError(Kind.SERIES))
        assertNull(r.lastSyncError(Kind.LIVE))
        assertEquals(firstSeries, r.lastSync(Kind.SERIES))  // its date still says when it last worked
        assertTrue(r.lastSync(Kind.MOVIE) > firstSeries)
        assertEquals(1, r.db.count(Kind.SERIES))            // and the list from then is still there

        // Nothing gets through at all: said at once, with the one reason, and no waiting to retry.
        fail("get_live_streams", -1); fail("get_vod_streams", -1)
        val before = asked("get_live_streams") + asked("get_vod_streams") + asked("get_series")
        r.sync()
        assertEquals(before + 3, asked("get_live_streams") + asked("get_vod_streams") + asked("get_series"))
        assertTrue(r.sync.value.toString(), (r.sync.value as SyncState.Failed).message.startsWith("Live TV (HTTP 500"))
        assertEquals(50, r.db.count(Kind.LIVE))

        // An empty answer is not taken for an empty list.
        synchronized(p.failing) { p.failing.clear(); p.blank.add("get_vod_streams") }
        r.sync()
        assertEquals("Movies (the provider sent an empty list)", (r.sync.value as SyncState.Failed).message)
        assertEquals(1, r.db.count(Kind.MOVIE))
        assertNull(r.lastSyncError(Kind.SERIES))            // series came through this time

        // Once it works again the reason is forgotten.
        synchronized(p.failing) { p.blank.clear() }
        r.sync(listOf(Kind.MOVIE))
        assertEquals(SyncState.Idle, r.sync.value)
        assertNull(r.lastSyncError(Kind.MOVIE))
    }

    @Test
    fun one_section_can_be_refreshed_on_its_own() = runBlocking {
        val p = panel()
        val r = repo()
        r.login(p.url, "demo", "demo")
        r.sync(listOf(Kind.MOVIE))
        assertEquals(0, r.db.count(Kind.LIVE))
        assertEquals(1, r.db.count(Kind.MOVIE))
        assertEquals(0, r.db.count(Kind.SERIES))
        val asked = synchronized(p.paths) { p.paths.toList() }
        assertTrue(asked.any { it.contains("get_vod_streams") })
        assertFalse(asked.any { it.contains("get_live_streams") || it.contains("action=get_series") })
        assertEquals(listOf(Kind.LIVE, Kind.SERIES), r.staleKinds())
        assertTrue(r.lastSync(Kind.MOVIE) > 0)
        r.sync(listOf(Kind.LIVE))
        assertEquals(50, r.db.count(Kind.LIVE))
        assertEquals(listOf(Kind.SERIES), r.staleKinds())
    }

    @Test
    fun sorting_recents_catchup_and_locks() = runBlocking {
        val p = panel()
        val r = repo()
        r.login(p.url, "demo", "demo")
        r.sync()
        val db = r.db
        assertEquals("Channel 1 SD", db.items(Kind.LIVE, null, false, null, 1, 0, sort = Db.SORT_AZ).first().name)
        assertEquals("Channel 9 SD", db.items(Kind.LIVE, null, false, null, 1, 0, sort = Db.SORT_ZA).first().name)

        assertEquals(1, db.archiveCount())
        val archived = db.items(Kind.LIVE, null, false, null, archiveOnly = true)
        assertEquals(listOf(1001), archived.map { it.id })
        assertEquals(3, archived.first().archive)

        db.touchRecent(Kind.LIVE, 1005)
        Thread.sleep(5)
        db.touchRecent(Kind.LIVE, 1010)
        assertEquals(listOf(1010, 1005), db.items(Kind.LIVE, null, false, null, recentOnly = true).map { it.id })
        assertEquals(2, db.recentCount(Kind.LIVE))

        // Category 2 holds the 25 even channels, 1010 among them.
        db.setLocked(Kind.LIVE, "2", true)
        assertEquals(setOf("2"), db.lockedCategories(Kind.LIVE))
        assertEquals(25, db.count(Kind.LIVE, hideLocked = true))
        assertEquals(listOf(1005), db.items(Kind.LIVE, null, false, null, recentOnly = true, hideLocked = true).map { it.id })
        assertEquals(0, db.items(Kind.LIVE, null, false, "Channel 10", hideLocked = true).size)

        assertFalse(r.hideLocked)            // no PIN yet, nothing is hidden
        r.setPin("1234")
        assertTrue(r.hideLocked)
        assertFalse(r.checkPin("0000"))
        assertTrue(r.checkPin("1234"))
        r.unlocked = true
        assertFalse(r.hideLocked)
    }

    @Test
    fun hidden_categories_leave_lists_search_and_counts() = runBlocking {
        val p = panel()
        val r = repo()
        r.login(p.url, "demo", "demo")
        r.sync()
        val db = r.db
        db.setFav(Kind.LIVE, 1010, true)
        db.touchRecent(Kind.LIVE, 1012)

        // Category 2 holds the 25 even channels.
        db.setHidden(Kind.LIVE, "2", true)
        assertEquals(setOf("2"), db.hiddenCategories(Kind.LIVE))
        assertEquals(1, db.hiddenCount(Kind.LIVE))
        assertEquals(listOf("News"), db.categories(Kind.LIVE).map { it.name })
        assertEquals(listOf("News", "Sports"), db.categories(Kind.LIVE, includeHidden = true).map { it.name })
        assertEquals(25, db.count(Kind.LIVE))
        assertEquals(25, db.items(Kind.LIVE, null, false, null).size)                 // "All"
        assertEquals(0, db.items(Kind.LIVE, null, false, "Channel 10").size)          // search
        assertNull(db.itemByNum(Kind.LIVE, 10))
        assertEquals(1011, db.itemByNum(Kind.LIVE, 11)!!.id)
        // Asked for by id it still opens, and what the user picked by hand stays.
        assertEquals(25, db.items(Kind.LIVE, "2", false, null).size)
        assertEquals(listOf(1010), db.items(Kind.LIVE, null, true, null).map { it.id })
        assertEquals(listOf(1012), db.items(Kind.LIVE, null, false, null, recentOnly = true).map { it.id })
        // Movies are a different section and are untouched.
        assertEquals(1, db.categories(Kind.MOVIE).size)

        // The choice survives a refresh of the list.
        r.sync(listOf(Kind.LIVE))
        assertEquals(25, db.count(Kind.LIVE))

        db.setHiddenAll(Kind.LIVE, listOf("1", "2"))
        assertEquals(0, db.count(Kind.LIVE))
        db.setHiddenAll(Kind.LIVE, emptyList())
        assertEquals(50, db.count(Kind.LIVE))
        assertEquals(1010, db.itemByNum(Kind.LIVE, 10)!!.id)
    }

    @Test
    fun stream_format_fallback_is_remembered_for_the_session() {
        val live = "http://h:80/live/u/p/7.ts"
        assertEquals("ts", XtreamApi.liveFormatOf(live))
        assertEquals("m3u8", XtreamApi.liveFormatOf("http://h/live/u/p/7.m3u8?token=1"))
        assertNull(XtreamApi.liveFormatOf("http://h/movie/u/p/7.mkv"))
        assertNull(XtreamApi.liveFormatOf("http://h/timeshift/u/p/60/2026-01-01:08-30/7.ts"))
        assertEquals("http://h:80/live/u/p/7.m3u8", XtreamApi.withLiveFormat(live, "m3u8"))
        assertEquals(live, XtreamApi.withLiveFormat("http://h:80/live/u/p/7.m3u8", "ts"))
        assertEquals("http://h/live/u/p/7.ts?token=1", XtreamApi.withLiveFormat("http://h/live/u/p/7.m3u8?token=1", "ts"))
        assertEquals("http://h/movie/u/p/7.mkv", XtreamApi.withLiveFormat("http://h/movie/u/p/7.mkv", "m3u8"))

        val r = repo()
        assertEquals("ts", r.formatFor(1))
        r.reportFormat(1, "m3u8", "ts")          // channel 1 only played as HLS
        assertEquals("m3u8", r.formatFor(1))     // remembered for that channel
        assertEquals("ts", r.formatFor(2))       // one channel does not change the rest
        r.reportFormat(2, "m3u8", "ts")          // a second in a row does
        assertEquals("m3u8", r.formatFor(3))
        r.reportFormat(3, "m3u8", "m3u8")
        assertEquals("m3u8", r.formatFor(4))
        r.liveFormat = "ts"                      // touching the setting starts over
        assertEquals("ts", r.formatFor(1))
        assertEquals("ts", r.formatFor(4))
        // A lone odd channel between working ones never flips the session.
        r.reportFormat(5, "m3u8", "ts")
        r.reportFormat(6, "ts", "ts")
        r.reportFormat(7, "m3u8", "ts")
        assertEquals("ts", r.formatFor(8))
    }

    @Test
    fun guide_table_and_catchup_address() = runBlocking {
        val p = panel()
        val r = repo()
        val a = r.login(p.url, "demo", "demo")
        val guide = r.epgTable(1001)
        assertEquals(listOf("Morning Show", "Evening News", "Weather"), guide.map { it.title })   // sorted by start
        assertTrue(guide[0].archived)
        assertFalse(guide[1].archived)
        val url = XtreamApi.timeshiftUrl(a, 1001, guide[0].startRaw, guide[0].start, 90)
        assertTrue(url, url.endsWith("/timeshift/demo/demo/90/2026-01-01:08-30/1001.ts"))
        r.epgShift = 2
        // The fake panel stamps times from "now" on every request, so allow a second or two of drift.
        val moved = r.epgTable(1001)[0].start - guide[0].start
        assertTrue("shifted by $moved s", moved in 7200L..7203L)
        r.epgShift = 0
    }

    @Test
    fun catchup_can_be_asked_for_in_the_ways_panels_serve_it() {
        val ways = XtreamApi.catchupWays("http://tv.example:8080/timeshift/bob/s3cret/90/2026-01-01:08-30/1001.ts")
        assertEquals(
            listOf(
                "http://tv.example:8080/timeshift/bob/s3cret/90/2026-01-01:08-30/1001.ts" to false,
                "http://tv.example:8080/timeshift/bob/s3cret/90/2026-01-01:08-30/1001.ts" to true,     // same address, read as a playlist
                "http://tv.example:8080/timeshift/bob/s3cret/90/2026-01-01:08-30/1001.m3u8" to true,
                "http://tv.example:8080/streaming/timeshift.php?username=bob&password=s3cret&stream=1001&start=2026-01-01:08-30&duration=90" to false,
            ),
            ways.map { it.url to it.hls },
        )
        // Anything that is not a recording has no other ways: it is played as it is.
        assertEquals(0, XtreamApi.catchupWays("http://tv.example:8080/movie/bob/s3cret/501.mkv").size)
        assertEquals(0, XtreamApi.catchupWays("http://tv.example:8080/live/bob/s3cret/1001.ts").size)
    }

    @Test
    fun totals_follow_every_refresh_and_what_is_hidden_or_locked() = runBlocking {
        val p = panel(channels = 50)
        val r = repo()
        r.login(p.url, "demo", "demo")
        val db = r.db
        // Three refreshes in a row: the list is written to a spare place and swapped in each time,
        // so this goes there, back, and there again.
        repeat(3) { round ->
            r.sync()
            assertEquals("round $round", 50, db.count(Kind.LIVE))
            assertEquals(50, db.items(Kind.LIVE, null, false, null).size)
            assertEquals(listOf("News" to 25, "Sports" to 25), db.categories(Kind.LIVE).map { it.name to it.count })
            assertEquals(1, db.archiveCount())
            assertEquals(1, db.count(Kind.MOVIE))
            assertEquals(1, db.count(Kind.SERIES))
            assertEquals("Channel 7 SD", db.item(Kind.LIVE, 1007)!!.name)
            assertEquals(1007, db.itemByNum(Kind.LIVE, 7)!!.id)
            assertEquals(50, db.searchCount(Kind.LIVE, "channel"))
        }
        // Nothing of the two earlier copies is left behind.
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM item", null).use { c ->
            c.moveToFirst()
            assertEquals(52, c.getInt(0))
        }
        db.setHidden(Kind.LIVE, "2", true)
        assertEquals(25, db.count(Kind.LIVE))
        db.setLocked(Kind.LIVE, "1", true)        // channel 1, the one with catch-up, is in category 1
        assertEquals(0, db.count(Kind.LIVE, hideLocked = true))
        assertEquals(0, db.archiveCount(hideLocked = true))
        assertEquals(1, db.archiveCount())

        // A second helper on the same file, as after the app is closed and opened again, finds the same list.
        val file = ApplicationProvider.getApplicationContext<android.content.Context>().getDatabasePath("reopen.db")
        file.parentFile!!.mkdirs()
        val first = Db(ApplicationProvider.getApplicationContext(), "reopen.db")
        val r2 = repo(first)
        r2.login(p.url, "demo", "demo")
        r2.sync()
        r2.sync(listOf(Kind.LIVE))
        first.close()
        val again = Db(ApplicationProvider.getApplicationContext(), "reopen.db")
        assertEquals(50, again.count(Kind.LIVE))
        assertEquals(25, again.items(Kind.LIVE, "1", false, null).size)
        assertEquals(1, again.count(Kind.MOVIE))
        again.close()
    }

    @Test
    fun a_library_from_an_older_version_is_carried_over() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val file = context.getDatabasePath("old.db")
        file.parentFile!!.mkdirs()
        // The tables as version 1.6 of the app left them.
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            old.execSQL("CREATE TABLE category(kind INTEGER NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL, pos INTEGER NOT NULL, PRIMARY KEY(kind, id))")
            old.execSQL(
                "CREATE TABLE item(kind INTEGER NOT NULL, id INTEGER NOT NULL, pos INTEGER NOT NULL, num INTEGER NOT NULL, " +
                    "name TEXT NOT NULL, icon TEXT NOT NULL, cat TEXT NOT NULL, ext TEXT NOT NULL, rating TEXT NOT NULL, " +
                    "archive INTEGER NOT NULL DEFAULT 0, added INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(kind, id)) WITHOUT ROWID"
            )
            old.execSQL("CREATE INDEX item_cat ON item(kind, cat, pos)")
            old.execSQL("CREATE INDEX item_pos ON item(kind, pos)")
            old.execSQL("CREATE TABLE fav(kind INTEGER NOT NULL, id INTEGER NOT NULL, PRIMARY KEY(kind, id)) WITHOUT ROWID")
            old.execSQL("CREATE TABLE progress(key TEXT PRIMARY KEY, pos INTEGER NOT NULL, dur INTEGER NOT NULL, at INTEGER NOT NULL)")
            old.execSQL("CREATE TABLE recent(kind INTEGER NOT NULL, id INTEGER NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(kind, id)) WITHOUT ROWID")
            old.execSQL("CREATE TABLE lock(kind INTEGER NOT NULL, cat TEXT NOT NULL, PRIMARY KEY(kind, cat)) WITHOUT ROWID")
            old.execSQL("CREATE TABLE hidden(kind INTEGER NOT NULL, cat TEXT NOT NULL, PRIMARY KEY(kind, cat)) WITHOUT ROWID")
            old.execSQL("INSERT INTO category VALUES(0,'1','News',0),(0,'2','Sports',1),(1,'10','Action',0)")
            for (i in 1..30) old.execSQL("INSERT INTO item VALUES(0,${1000 + i},$i,$i,'Channel $i','','${if (i % 3 == 0) 2 else 1}','','',${if (i <= 4) 2 else 0},0)")
            for (i in 1..5) old.execSQL("INSERT INTO item VALUES(1,${500 + i},$i,$i,'Movie $i','','10','mkv','7',0,0)")
            old.execSQL("INSERT INTO item VALUES(10,7777,0,1,'Half-written channel','','1','','',0,0)")     // an interrupted refresh
            old.execSQL("INSERT INTO fav VALUES(0,1003)")
            old.execSQL("INSERT INTO progress VALUES('m502',60000,5400000,1)")
            old.version = 3
        }
        val db = Db(context, "old.db")
        assertEquals(30, db.count(Kind.LIVE))
        assertEquals(5, db.count(Kind.MOVIE))
        assertEquals(0, db.count(Kind.SERIES))
        assertEquals(listOf("News" to 20, "Sports" to 10), db.categories(Kind.LIVE).map { it.name to it.count })
        assertEquals(4, db.archiveCount())
        assertEquals(listOf(1003), db.items(Kind.LIVE, null, true, null).map { it.id })
        assertEquals(listOf("Movie 2"), db.inProgress(6, false).map { it.first.name })
        assertNull(db.item(Kind.LIVE, 7777))
        assertEquals(30, db.items(Kind.LIVE, null, false, null).size)
        // What this version added is there too.
        assertNull(db.lastEpisode(900))
        db.setLastEpisode(900, "9001", "S1 E1")
        assertEquals("9001", db.lastEpisode(900)!!.episode)
        db.close()
    }

    @Test
    fun the_episode_a_series_was_left_on_is_kept_and_found_again() {
        val p = panel()
        val a = api.login(p.url, "demo", "demo")
        val db = Db(ApplicationProvider.getApplicationContext(), null)
        val episodes = api.seriesDetail(a, 900).seasons.values.flatten()
        assertEquals(listOf("9001", "9002", "9003"), episodes.map { it.id })

        // Nothing watched: nothing to carry on with.
        assertNull(db.lastEpisode(900))
        assertEquals(-1, Playlist.resumeIndex(episodes, null))

        // Part-way through episode 2: that is the one.
        db.setLastEpisode(900, "9002", "S1 E2  ·  Ep 2")
        var last = db.lastEpisode(900)!!
        assertEquals("9002", last.episode)
        assertEquals("S1 E2", last.short)
        assertFalse(last.done)
        assertEquals(1, Playlist.resumeIndex(episodes, last))

        // Finishing some other episode changes nothing; finishing this one moves on, into the next season.
        db.markEpisodeDone(900, "9001")
        assertFalse(db.lastEpisode(900)!!.done)
        db.markEpisodeDone(900, "9002")
        last = db.lastEpisode(900)!!
        assertTrue(last.done)
        assertFalse(last.wasLast)
        assertEquals(2, Playlist.resumeIndex(episodes, last))

        // The final episode watched to the end: nothing after it, until the provider adds one.
        db.setLastEpisode(900, "9003", "S2 E1  ·  Ep 1")
        assertFalse(db.lastEpisode(900)!!.done)
        db.markEpisodeDone(900, "9003", wasLast = true)
        last = db.lastEpisode(900)!!
        assertTrue(last.done && last.wasLast)
        assertEquals(-1, Playlist.resumeIndex(episodes, last))
        val more = episodes + episodes[2].copy(id = "9004", num = 2)
        assertEquals(3, Playlist.resumeIndex(more, last))

        // An episode the provider no longer lists, and another series, are no match.
        db.setLastEpisode(900, "777", "S9 E9")
        assertEquals(-1, Playlist.resumeIndex(episodes, db.lastEpisode(900)))
        assertNull(db.lastEpisode(901))

        // The list handed to the player holds every season, each entry knowing its series.
        Playlist.episodes(a, 900, "Test Show", "", episodes, 1)
        assertEquals(3, Playlist.size)
        assertEquals("Test Show", Playlist.label)
        val second = Playlist.current()
        assertEquals("e9002", second.key)
        assertEquals("9002", second.episodeId)
        assertEquals(900, second.streamId)
        assertEquals("S1 E2  ·  Ep 2", second.subtitle)
        assertTrue(second.url.endsWith("/series/demo/demo/9002.mp4"))
        assertEquals("S2 E1  ·  Ep 1", Playlist.entry(2).subtitle)
        // Movies and channels are not episodes.
        assertNull(PlayEntry("m501", "Movie", "", "u", "", false, 501).episodeId)
        assertNull(PlayEntry("l1001", "Channel", "", "u", "", true, 1001, 1).episodeId)
        db.close()
    }

    @Test
    fun continue_watching_lists_started_movies_newest_first() = runBlocking {
        val r = repo()
        val db = r.db
        val import = db.importer(Kind.MOVIE)
        for (i in 1..400) import.add(500 + i, i, "Movie $i", "", if (i % 2 == 0) "10" else "11", "mkv", "")
        import.commit(listOf("10" to "Action", "11" to "Adults"))
        db.saveProgress("m510", 60_000, 5_400_000)
        Thread.sleep(5)
        db.saveProgress("m511", 90_000, 5_400_000)
        Thread.sleep(5)
        db.saveProgress("m512", 5_000, 5_400_000)          // barely started: not worth offering
        db.saveProgress("e9001", 60_000, 2_700_000)        // an episode, which belongs to its series screen
        db.saveProgress("m99999", 60_000, 5_400_000)       // a movie the provider no longer has
        assertEquals(listOf("Movie 11", "Movie 10"), db.inProgress(6, false).map { it.first.name })
        assertEquals(listOf("Movie 11"), db.inProgress(1, false).map { it.first.name })
        db.setLocked(Kind.MOVIE, "11", true)
        assertEquals(listOf("Movie 10"), db.inProgress(6, true).map { it.first.name })
    }

    @Test
    fun several_users_can_be_kept_and_switched() = runBlocking {
        val p = panel()
        val r = repo()
        val first = r.login(p.url, "demo", "demo")
        val second = r.login("http://${p.url}/old/", "demo", "demo")     // redirects to the same panel
        assertEquals(first.id, second.id)                                 // same server and user: one profile
        assertEquals(1, r.accounts.size)
        // A second repository reads the same stored profiles back.
        assertEquals(listOf("demo"), repo().accounts.map { it.username })
        r.logout()
        assertNull(r.account)
        assertTrue(r.accounts.isEmpty())
    }

    @Test
    fun a_user_can_be_edited_without_losing_what_is_stored_for_it() = runBlocking {
        val p = panel()
        val r = repo()
        r.retryPauses = longArrayOf(20, 20)
        val first = r.login(p.url, "demo", "demo")
        r.sync()
        r.db.setFav(Kind.LIVE, 1003, true)
        r.db.saveProgress("m501", 600_000, 5_400_000)

        // The provider issues a new password. A wrong one is refused and nothing changes.
        p.password = "s3cret"
        try {
            r.editAccount(p.url, "demo", "wrong"); fail("a wrong password was accepted")
        } catch (e: XtreamException) {
            assertEquals("demo", r.account!!.password)
        }
        // The right one is saved on the same user: one profile, same number, nothing lost, lists still current.
        assertFalse(r.editAccount(p.url, "demo", "s3cret"))
        assertEquals(1, r.accounts.size)
        assertEquals(first.id, r.account!!.id)
        assertEquals("s3cret", r.account!!.password)
        assertEquals(1, r.db.favCount(Kind.LIVE))
        assertNotNull(r.db.progress("m501"))
        assertTrue(r.staleKinds().isEmpty())
        assertTrue(XtreamApi.liveUrl(r.account!!, 1003, "ts").contains("/demo/s3cret/"))
        assertEquals("s3cret", repo().account!!.password)           // and it is what a restart reads back

        // The provider moves to a new address with a new username: same user again, lists fetched afresh.
        val moved = FakePanel(channels = 30)
        try {
            moved.username = "newname"
            assertTrue(r.editAccount(moved.url, "newname", "demo"))
            assertEquals(1, r.accounts.size)
            assertEquals(first.id, r.account!!.id)
            assertEquals("newname", r.account!!.username)
            assertTrue(r.account!!.baseUrl.contains(":${moved.server.port}"))
            assertEquals(Repo.ALL, r.staleKinds())
            assertEquals(50, r.db.count(Kind.LIVE))                 // the old list shows until the new one lands
            r.sync()
            assertEquals(SyncState.Idle, r.sync.value)
            assertEquals(30, r.db.count(Kind.LIVE))
            assertEquals(1, r.db.favCount(Kind.LIVE))

            // It cannot be turned into a copy of another saved user.
            val second = r.login(p.url, "demo", "s3cret")
            assertEquals(2, r.accounts.size)
            try {
                r.editAccount(moved.url, "newname", "demo"); fail("two users with the same sign-in")
            } catch (e: XtreamException) {
                assertTrue(e.message!!.contains("already saved"))
            }
            assertEquals(second.id, r.account!!.id)
            assertEquals("demo", r.account!!.username)
        } finally {
            moved.server.shutdown()
        }
    }

    @Test
    fun any_saved_user_can_be_removed_not_only_the_current_one() = runBlocking {
        val p = panel()
        val other = FakePanel(channels = 10)
        try {
            val r = repo()
            val first = r.login(p.url, "demo", "demo")
            val second = r.login(other.url, "demo", "demo")
            assertEquals(2, r.accounts.size)
            assertEquals(second.id, r.account!!.id)

            // The one that is not in use goes; the one in use stays in use.
            r.remove(first.id)
            assertEquals(listOf(second.id), r.accounts.map { it.id })
            assertEquals(second.id, r.account!!.id)
            assertEquals(listOf(second.id), repo().accounts.map { it.id })     // and stays gone after a restart
            r.remove(first.id)                                                  // asking twice does no harm
            assertEquals(1, r.accounts.size)

            // Removing the one in use hands over to whoever is left; here, nobody.
            r.remove(second.id)
            assertNull(r.account)
            assertTrue(r.accounts.isEmpty())
        } finally {
            other.server.shutdown()
        }
    }

    @Test
    fun user_agent_can_be_changed_and_put_back() = runBlocking {
        val p = panel()
        val r = repo()
        r.login(p.url, "demo", "demo")
        assertEquals(XtreamApi.DEFAULT_USER_AGENT, p.agents["/player_api.php"])
        r.userAgent = "  VLC/3.0.21 LibVLC/3.0.21\n"
        assertEquals("VLC/3.0.21 LibVLC/3.0.21", r.userAgent)
        r.sync(listOf(Kind.LIVE))
        assertEquals("VLC/3.0.21 LibVLC/3.0.21", p.agents["/player_api.php"])
        assertEquals("the choice is kept for the next start", "VLC/3.0.21 LibVLC/3.0.21", repo().userAgent)
        r.userAgent = "   "
        assertEquals(XtreamApi.DEFAULT_USER_AGENT, r.userAgent)
        r.sync(listOf(Kind.LIVE))
        assertEquals(XtreamApi.DEFAULT_USER_AGENT, p.agents["/player_api.php"])
    }

    @Test
    fun refresh_interval_decides_which_lists_are_old() = runBlocking {
        val p = panel()
        val r = repo()
        val a = r.login(p.url, "demo", "demo")
        r.sync()
        assertTrue(r.staleKinds().isEmpty())
        val prefs = ApplicationProvider.getApplicationContext<android.content.Context>().getSharedPreferences("account", 0)
        val hour = 60 * 60 * 1000L
        prefs.edit().putLong("synced_${a.id}_${Kind.LIVE}", System.currentTimeMillis() - 7 * hour)
            .putLong("synced_${a.id}_${Kind.MOVIE}", System.currentTimeMillis() - 30 * hour).commit()
        assertEquals(6, r.refreshHours)                    // every 6 hours until the user chooses
        assertEquals(listOf(Kind.LIVE, Kind.MOVIE), r.staleKinds())
        r.refreshHours = 12
        assertEquals(listOf(Kind.MOVIE), r.staleKinds())
        assertEquals("ts", r.liveFormat)                   // MPEG-TS
        assertFalse(r.time24)                              // 12-hour clock
        assertEquals("9:05 PM", r.clock().format(java.util.Date(2026 - 1900, 0, 1, 21, 5)).uppercase())
        assertEquals(3, r.cacheClearDays)                  // cache cleared every 3 days
        r.time24 = true; r.cacheClearDays = 0
        assertEquals("21:05", r.clock().format(java.util.Date(2026 - 1900, 0, 1, 21, 5)))
        assertEquals(0, r.cacheClearDays)                  // "Never" is a choice that sticks
        r.refreshHours = 72
        assertTrue(r.staleKinds().isEmpty())
    }

    @Test
    fun search_matches_words_in_any_order_ranks_and_leaves_out_hidden() = runBlocking {
        val p = panel()
        val r = repo()
        r.login(p.url, "demo", "demo")
        r.sync()
        val db = r.db
        // Names are "Channel 1 SD", "Channel 2 HD", ... Every word has to be there, in any order and any case.
        assertEquals(25, db.searchCount(Kind.LIVE, "hd CHANNEL"))
        assertEquals(10, db.search(Kind.LIVE, "hd channel", 10).size)
        assertEquals(0, db.searchCount(Kind.LIVE, "channel zzz"))
        assertEquals(0, db.searchCount(Kind.LIVE, "   "))
        assertTrue(db.search(Kind.LIVE, "", 10).isEmpty())
        // "1 sd" is inside "Channel 1 SD", "Channel 11 SD", "Channel 21 SD"...; a name that starts with what was typed leads.
        assertEquals("Channel 1 SD", db.search(Kind.LIVE, "channel 1", 5).first().name)
        assertEquals(listOf("Test Movie"), db.search(Kind.MOVIE, "movie te", 5).map { it.name })
        assertEquals(listOf("Test Show"), db.search(Kind.SERIES, "SHOW", 5).map { it.name })
        // A percent sign is looked for as typed, not treated as "anything".
        assertEquals(0, db.searchCount(Kind.LIVE, "%"))

        db.setHidden(Kind.LIVE, "2", true)                 // the HD half
        assertEquals(0, db.searchCount(Kind.LIVE, "hd"))
        assertEquals(25, db.searchCount(Kind.LIVE, "channel"))
        db.setHidden(Kind.LIVE, "2", false)
        db.setLocked(Kind.LIVE, "1", true)
        assertEquals(25, db.searchCount(Kind.LIVE, "channel", hideLocked = true))
        assertEquals(50, db.searchCount(Kind.LIVE, "channel"))
        // The search box inside a section follows the same rule.
        assertEquals(25, db.items(Kind.LIVE, null, false, "hd channel").size)
    }
}
