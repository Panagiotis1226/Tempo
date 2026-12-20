package app.tempo.player

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.VerticalGridView
import androidx.test.core.app.ApplicationProvider
import app.tempo.player.data.Kind
import app.tempo.player.data.PlayEntry
import app.tempo.player.data.Repo
import app.tempo.player.ui.BrowseActivity
import app.tempo.player.ui.Choices
import app.tempo.player.ui.EpgActivity
import app.tempo.player.ui.Exit
import app.tempo.player.ui.HomeActivity
import app.tempo.player.ui.LoginActivity
import app.tempo.player.ui.MovieActivity
import app.tempo.player.ui.PlayerActivity
import app.tempo.player.ui.Playlist
import app.tempo.player.ui.SearchActivity
import app.tempo.player.ui.SeriesActivity
import app.tempo.player.ui.SettingsActivity
import app.tempo.player.ui.chooseCategories
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Drives the real activities on the JVM against the fake panel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class ScreensTest {
    private lateinit var panel: FakePanel
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        panel = FakePanel(channels = 50)
        Playlist.forgetWatched()
    }

    @After
    fun tearDown() {
        panel.server.shutdown()
    }

    private fun waitFor(what: String, timeoutMs: Long = 8000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            // advances Robolectric's paused clock so delay() and postDelayed() fire
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            if (condition()) return
            Thread.sleep(15)
        }
        throw AssertionError("timed out waiting for: $what")
    }

    private fun signedIn() = runBlocking {
        app.repo.login(panel.url, "demo", "demo")
        app.repo.sync()
    }

    private fun nextActivity(): String? = shadowOf(app).nextStartedActivity?.component?.className

    @Test
    fun first_launch_goes_to_login_then_home() {
        val home = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
        assertTrue(home.isFinishing)
        assertEquals(LoginActivity::class.java.name, nextActivity())

        val login = Robolectric.buildActivity(LoginActivity::class.java).setup().get()
        login.findViewById<View>(R.id.signIn).performClick()
        assertTrue(login.findViewById<TextView>(R.id.error).text.isNotEmpty())   // empty form

        login.findViewById<EditText>(R.id.url).setText(panel.url)
        login.findViewById<EditText>(R.id.user).setText("demo")
        login.findViewById<EditText>(R.id.pass).setText("wrong")
        login.findViewById<View>(R.id.signIn).performClick()
        waitFor("bad password message") { login.findViewById<TextView>(R.id.error).text.contains("Wrong username") }

        login.findViewById<EditText>(R.id.pass).setText("demo")
        login.findViewById<View>(R.id.signIn).performClick()
        waitFor("home to open") { login.isFinishing }
        assertEquals(HomeActivity::class.java.name, nextActivity())
        assertNotNull(app.repo.account)

        waitFor("background sync") { app.repo.db.count(Kind.LIVE) == 50 }
        val home2 = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
        waitFor("counts on home") { home2.findViewById<TextView>(R.id.liveCount).text.toString() == "50 channels" }
        assertTrue(home2.findViewById<TextView>(R.id.account).text.contains("demo"))
    }

    @Test
    fun continue_watching_offers_movies_series_and_channels() {
        signedIn()
        val db = app.repo.db
        db.saveProgress("m501", 600_000, 5_400_000)
        db.touchRecent(Kind.SERIES, 900)
        db.touchRecent(Kind.LIVE, 1005)
        val a = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
        val row = a.findViewById<HorizontalGridView>(R.id.recent)
        waitFor("three cards") { row.adapter!!.itemCount == 3 && row.findViewHolderForAdapterPosition(2) != null }
        fun card(i: Int) = row.findViewHolderForAdapterPosition(i)!!.itemView
        fun text(i: Int, id: Int) = card(i).findViewById<TextView>(id).text.toString()
        assertEquals(listOf("Resume movie", "Continue series", "Live TV"), (0..2).map { text(it, R.id.tag) })
        assertEquals(listOf("Test Movie", "Test Show", "Channel 5 SD"), (0..2).map { text(it, R.id.name) })
        assertEquals(View.VISIBLE, card(0).findViewById<View>(R.id.progress).visibility)
        assertEquals(View.GONE, card(1).findViewById<View>(R.id.progress).visibility)
        card(1).performClick()
        val started = shadowOf(app).nextStartedActivity
        assertEquals(SeriesActivity::class.java.name, started.component?.className)
        assertEquals(900, started.getIntExtra(SeriesActivity.ID, -1))
        card(0).performClick()
        assertEquals(MovieActivity::class.java.name, nextActivity())
        card(2).performClick()
        assertEquals(PlayerActivity::class.java.name, nextActivity())
        assertEquals(1005, Playlist.current().streamId)
        assertEquals(1, Playlist.size)       // only channels are in the list for changing channel
    }

    @Test
    fun browse_live_search_favourite_and_play() {
        signedIn()
        val intent = Intent(app, BrowseActivity::class.java).putExtra(BrowseActivity.KIND, Kind.LIVE)
        val a = Robolectric.buildActivity(BrowseActivity::class.java, intent).setup().get()
        val cats = a.findViewById<VerticalGridView>(R.id.categories)
        val items = a.findViewById<VerticalGridView>(R.id.items)
        // Favourites, Recently watched, Catch-up, All, News, Sports; opens on the first real category
        waitFor("first category to load") { cats.adapter!!.itemCount == 6 && items.adapter!!.itemCount == 25 }
        waitFor("category rows laid out") { cats.findViewHolderForAdapterPosition(5) != null }
        assertEquals("Channel 1 SD", items.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<TextView>(R.id.name).text.toString())

        // Clicking (OK, tap or mouse) a category opens it.
        cats.findViewHolderForAdapterPosition(5)!!.itemView.performClick()
        waitFor("Sports to load") {
            items.findViewHolderForAdapterPosition(0)?.itemView?.findViewById<TextView>(R.id.name)?.text?.toString() == "Channel 2 HD"
        }
        assertTrue(cats.findViewHolderForAdapterPosition(5)!!.itemView.isActivated)
        cats.findViewHolderForAdapterPosition(3)!!.itemView.performClick()
        waitFor("All to load") { items.adapter!!.itemCount == 50 }

        a.findViewById<EditText>(R.id.search).setText("Channel 4")
        waitFor("search results") { items.adapter!!.itemCount == 14 }     // 4, 14, 24, 34 and 40..49

        waitFor("rows laid out") { items.findViewHolderForAdapterPosition(0) != null }
        val row = items.findViewHolderForAdapterPosition(0)!!.itemView
        assertEquals("Channel 4 HD", row.findViewById<TextView>(R.id.name).text.toString())
        row.performLongClick()       // opens the item menu; its first entry is the favourite toggle
        ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options).getChildAt(0).performClick()
        waitFor("favourite saved") { app.repo.db.favCount(Kind.LIVE) == 1 }
        assertEquals(View.VISIBLE, row.findViewById<View>(R.id.star).visibility)

        row.performClick()
        assertEquals(PlayerActivity::class.java.name, nextActivity())
        assertEquals(14, Playlist.size)
        assertTrue(Playlist.current().url.endsWith("/live/demo/demo/1004.ts"))
        assertTrue(Playlist.current().live)
    }

    @Test
    fun movie_screen_plays_and_resumes() {
        signedIn()
        val intent = Intent(app, MovieActivity::class.java).putExtra(MovieActivity.ID, 501)
        val a = Robolectric.buildActivity(MovieActivity::class.java, intent).setup().get()
        waitFor("movie details") { a.findViewById<TextView>(R.id.plot).text.contains("Movie plot.") }
        assertEquals("Test Movie", a.findViewById<TextView>(R.id.title).text.toString())
        assertEquals("Play", a.findViewById<TextView>(R.id.play).text.toString())
        a.findViewById<View>(R.id.play).performClick()
        assertEquals(PlayerActivity::class.java.name, nextActivity())
        assertTrue(Playlist.current().url.endsWith("/movie/demo/demo/501.mkv"))

        app.repo.db.saveProgress("m501", 120_000, 5_400_000)
        val b = Robolectric.buildActivity(MovieActivity::class.java, intent).setup().get()
        waitFor("resume button") { b.findViewById<TextView>(R.id.play).text.toString() == "Resume" }
        assertEquals(View.VISIBLE, b.findViewById<View>(R.id.restart).visibility)
    }

    @Test
    fun series_screen_lists_seasons_and_plays_an_episode() {
        signedIn()
        val intent = Intent(app, SeriesActivity::class.java).putExtra(SeriesActivity.ID, 900)
        val a = Robolectric.buildActivity(SeriesActivity::class.java, intent).setup().get()
        val seasons = a.findViewById<VerticalGridView>(R.id.seasons)
        val episodes = a.findViewById<VerticalGridView>(R.id.episodes)
        waitFor("episodes") { seasons.adapter!!.itemCount == 2 && episodes.adapter!!.itemCount == 2 }
        waitFor("rows laid out") { episodes.findViewHolderForAdapterPosition(1) != null }
        // Clicking a season shows its episodes.
        waitFor("season rows laid out") { seasons.findViewHolderForAdapterPosition(1) != null }
        seasons.findViewHolderForAdapterPosition(1)!!.itemView.performClick()
        waitFor("season 2") { episodes.adapter!!.itemCount == 1 }
        assertTrue(seasons.findViewHolderForAdapterPosition(1)!!.itemView.isActivated)
        seasons.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        waitFor("season 1") { episodes.adapter!!.itemCount == 2 }
        waitFor("rows laid out again") { episodes.findViewHolderForAdapterPosition(1) != null }
        episodes.findViewHolderForAdapterPosition(1)!!.itemView.performClick()
        assertEquals(PlayerActivity::class.java.name, nextActivity())
        assertEquals(3, Playlist.size)      // both seasons, so the player can go on into the next
        assertEquals(1, Playlist.index)
        assertTrue(Playlist.current().url.endsWith("/series/demo/demo/9002.mp4"))
    }

    @Test
    fun series_screen_opens_on_the_episode_that_was_left() {
        signedIn()
        app.repo.db.setLastEpisode(900, "9003", "S2 E1  ·  Ep 1")
        val intent = Intent(app, SeriesActivity::class.java).putExtra(SeriesActivity.ID, 900)
        val a = Robolectric.buildActivity(SeriesActivity::class.java, intent).setup().get()
        val seasons = a.findViewById<VerticalGridView>(R.id.seasons)
        val episodes = a.findViewById<VerticalGridView>(R.id.episodes)
        // Season 2 is shown, with its one episode marked as the one to carry on with.
        waitFor("season 2 shown") { seasons.adapter!!.itemCount == 2 && episodes.adapter!!.itemCount == 1 }
        waitFor("rows laid out") { episodes.findViewHolderForAdapterPosition(0) != null && seasons.findViewHolderForAdapterPosition(1) != null }
        waitFor("season marked") { seasons.findViewHolderForAdapterPosition(1)!!.itemView.isActivated }
        val row = episodes.findViewHolderForAdapterPosition(0)!!.itemView
        assertTrue(row.isActivated)
        assertEquals("Continue", row.findViewById<TextView>(R.id.duration).text.toString())
        // Playing from here hands the player every season, placed on this episode.
        row.performClick()
        assertEquals(PlayerActivity::class.java.name, nextActivity())
        assertEquals(3, Playlist.size)
        assertEquals(2, Playlist.index)
        assertEquals("9003", Playlist.current().episodeId)
    }

    @Test
    fun home_carries_on_with_the_episode_a_series_was_left_on() {
        signedIn()
        val db = app.repo.db
        db.touchRecent(Kind.SERIES, 900)
        db.setLastEpisode(900, "9002", "S1 E2  ·  Ep 2")
        db.saveProgress("e9002", 900_000, 2_700_000)
        fun home(): Pair<HomeActivity, HorizontalGridView> {
            val a = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
            val row = a.findViewById<HorizontalGridView>(R.id.recent)
            waitFor("the series card") { row.adapter!!.itemCount == 1 && row.findViewHolderForAdapterPosition(0) != null }
            return a to row
        }
        fun card(row: HorizontalGridView) = row.findViewHolderForAdapterPosition(0)!!.itemView
        fun tag(row: HorizontalGridView) = card(row).findViewById<TextView>(R.id.tag).text.toString()
        fun option(i: Int) = dialogOption(i).findViewById<TextView>(R.id.name).text.toString()
        fun started(): String? {
            var name: String? = null
            waitFor("a screen to open") { nextActivity()?.also { name = it } != null }
            return name
        }

        // Part-way through S1 E2: the card says so, shows how far, and OK goes straight back into it.
        var (a, row) = home()
        assertEquals("Continue  ·  S1 E2", tag(row))
        val bar = card(row).findViewById<android.widget.ProgressBar>(R.id.progress)
        assertEquals(View.VISIBLE, bar.visibility)
        assertEquals(33, bar.progress)
        card(row).performClick()
        assertEquals(PlayerActivity::class.java.name, started())
        assertEquals(3, Playlist.size)                 // every season, so "next" can go on
        assertEquals(1, Playlist.index)
        assertEquals("9002", Playlist.current().episodeId)
        assertEquals(900, Playlist.current().streamId)

        // The menu still reaches the episode list.
        assertTrue(card(row).performLongClick())
        assertEquals("Test Show", dialogTitle())
        assertEquals(listOf("Continue watching", "All episodes", "Remove from Continue watching"), (0..2).map { option(it) })
        dialogOption(1).performClick()
        assertEquals(SeriesActivity::class.java.name, started())

        // Watched to the end: the next episode is the one that opens, here the first of season 2.
        db.markEpisodeDone(900, "9002")
        home().also { a = it.first; row = it.second }
        assertEquals("Next after S1 E2", tag(row))
        assertEquals(View.GONE, card(row).findViewById<View>(R.id.progress).visibility)
        card(row).performClick()
        assertEquals(PlayerActivity::class.java.name, started())
        assertEquals("9003", Playlist.current().episodeId)

        // The last episode there is, watched to the end: the episode list opens.
        db.setLastEpisode(900, "9003", "S2 E1  ·  Ep 1")
        db.markEpisodeDone(900, "9003", wasLast = true)
        home().also { a = it.first; row = it.second }
        assertEquals("Watched to S2 E1", tag(row))
        card(row).performClick()
        val opened = shadowOf(app).let { s -> waitFor("the series screen") { s.peekNextStartedActivity() != null }; s.nextStartedActivity }
        assertEquals(SeriesActivity::class.java.name, opened.component?.className)
        assertEquals(900, opened.getIntExtra(SeriesActivity.ID, -1))
        assertNotNull(a)
    }

    @Test
    fun player_has_next_episode_and_notes_where_the_series_is() {
        signedIn()
        val repo = app.repo
        val db = repo.db
        val account = repo.account!!
        val episodes = runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { repo.api.seriesDetail(account, 900) } }.seasons.values.flatten()
        Playlist.episodes(account, 900, "Test Show", "", episodes, 0)
        val controller = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        val a = controller.get()
        val view = a.findViewById<androidx.media3.ui.PlayerView>(R.id.player)
        val next = a.findViewById<View>(androidx.media3.ui.R.id.exo_next)
        fun key(code: Int) {
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        fun options(): List<String> {
            key(KeyEvent.KEYCODE_MENU)
            waitFor("playback options") { dialogTitle() == "Playback options" }
            val box = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options)
            return (0 until box.childCount).map { box.getChildAt(it).findViewById<TextView>(R.id.name).text.toString() }
        }
        fun pick(name: String) {
            val box = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options)
            (0 until box.childCount).map { box.getChildAt(it) }.first { it.findViewById<TextView>(R.id.name).text.toString() == name }.performClick()
        }

        // Starting an episode notes it as where the series is.
        assertEquals("9001", db.lastEpisode(900)!!.episode)
        assertFalse(db.lastEpisode(900)!!.done)

        // The controls have a working next button.
        view.showController()
        waitFor("next button ready") { next.visibility == View.VISIBLE && next.isEnabled }
        next.performClick()
        waitFor("episode 2") { Playlist.index == 1 }
        assertEquals("9002", db.lastEpisode(900)!!.episode)
        assertEquals("S1 E2  ·  Ep 2", db.lastEpisode(900)!!.label)

        // The options offer both directions, by name.
        val list = options()
        assertTrue(list.toString(), "Next episode  ·  S2 E1  ·  Ep 1" in list)
        assertTrue(list.toString(), "Previous episode  ·  S1 E1  ·  Ep 1" in list)
        pick("Next episode  ·  S2 E1  ·  Ep 1")
        waitFor("episode 3") { Playlist.index == 2 }
        assertEquals("9003", db.lastEpisode(900)!!.episode)

        // On the last episode there is nothing to go on to, and nothing wraps round to the start.
        view.showController()
        waitFor("next button off") { !next.isEnabled }
        key(KeyEvent.KEYCODE_MEDIA_NEXT)
        assertEquals(2, Playlist.index)
        val atEnd = options()
        assertTrue(atEnd.toString(), atEnd.none { it.startsWith("Next episode") })
        pick("Previous episode  ·  S1 E2  ·  Ep 2")
        waitFor("back to episode 2") { Playlist.index == 1 }
        key(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        assertEquals(0, Playlist.index)
        key(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        assertEquals(0, Playlist.index)
        controller.pause().stop().destroy()

        // A single movie has no next button at all.
        Playlist.set(1, 0) { PlayEntry("m501", "Test Movie", "", "http://${panel.url}/movie/demo/demo/501.mkv", "", false, 501, 0) }
        val movie = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        val m = movie.get()
        m.findViewById<androidx.media3.ui.PlayerView>(R.id.player).showController()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
        assertTrue(m.findViewById<View>(androidx.media3.ui.R.id.exo_next).visibility != View.VISIBLE)
        assertNull(db.lastEpisode(501))
        movie.pause().stop().destroy()
    }

    @Test
    fun player_zaps_and_retries_a_dead_channel() {
        signedIn()
        val base = "http://127.0.0.1:${panel.server.port}"
        Playlist.set(3, 0) { i -> PlayEntry("l$i", "Channel $i", "", "$base/live/demo/demo/$i.ts", "", true, 1001 + i, i + 1) }
        val controller = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        val a = controller.get()
        assertEquals("1   Channel 0", a.findViewById<TextView>(R.id.title).text.toString())
        // The fake panel answers 404 for stream paths. A channel that will not start is tried in the
        // other stream format straight away, then the player keeps retrying.
        waitFor("format fallback", 15000) { synchronized(panel.paths) { panel.paths.contains("/live/demo/demo/0.m3u8") } }
        assertTrue(synchronized(panel.paths) { panel.paths.indexOf("/live/demo/demo/0.ts") in 0 until panel.paths.indexOf("/live/demo/demo/0.m3u8") })
        waitFor("reconnect message", 15000) { a.findViewById<TextView>(R.id.message).text.toString() == "Reconnecting…" }

        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(1, Playlist.index)
        assertEquals("2   Channel 1", a.findViewById<TextView>(R.id.title).text.toString())
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(2, Playlist.index)      // wraps around
        waitFor("epg in overlay") { a.findViewById<TextView>(R.id.now).text.contains("Evening News") }
        controller.pause().stop().destroy()
    }

    @Test
    fun player_channel_list_number_entry_and_last_channel() {
        signedIn()
        val account = app.repo.account!!
        val three = app.repo.db.items(Kind.LIVE, null, false, null, 3, 0)        // channels 1, 2, 3
        Playlist.channels(account, "ts", three, 0)
        val controller = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        val a = controller.get()
        val listPanel = a.findViewById<View>(R.id.channelPanel)
        val list = a.findViewById<VerticalGridView>(R.id.channelList)
        fun key(code: Int) {
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.hint).visibility)
        assertEquals(View.GONE, listPanel.visibility)

        // LEFT opens the list over the picture; picking a row changes channel and closes it.
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(View.VISIBLE, listPanel.visibility)
        assertEquals(3, list.adapter!!.itemCount)
        waitFor("channel rows laid out") { list.findViewHolderForAdapterPosition(2) != null }
        waitFor("highlight inside the list") { list.hasFocus() }
        assertTrue(list.findViewHolderForAdapterPosition(0)!!.itemView.isActivated)
        assertEquals("Channel 3 SD", list.findViewHolderForAdapterPosition(2)!!.itemView.findViewById<TextView>(R.id.name).text.toString())
        list.findViewHolderForAdapterPosition(2)!!.itemView.performClick()
        assertEquals(2, Playlist.index)
        assertEquals(View.GONE, listPanel.visibility)
        assertEquals("3   Channel 3 SD", a.findViewById<TextView>(R.id.title).text.toString())
        // BACK closes the list instead of leaving the player.
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(View.VISIBLE, listPanel.visibility)
        key(KeyEvent.KEYCODE_BACK)
        assertEquals(View.GONE, listPanel.visibility)
        assertTrue(!a.isFinishing)

        // A number typed on the remote is shown, then tuned after a short pause.
        val digits = a.findViewById<TextView>(R.id.digits)
        key(KeyEvent.KEYCODE_2)
        assertEquals("2", digits.text.toString())
        assertEquals(View.VISIBLE, digits.visibility)
        waitFor("jump to channel 2") { Playlist.index == 1 && digits.visibility == View.GONE }
        assertEquals("2   Channel 2 HD", a.findViewById<TextView>(R.id.title).text.toString())

        // A channel outside the list being watched carries on in the full line-up; OK skips the pause.
        key(KeyEvent.KEYCODE_4)
        key(KeyEvent.KEYCODE_0)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("jump to channel 40") { Playlist.size == 50 && Playlist.index == 39 }
        assertEquals(1040, Playlist.current().streamId)
        waitFor("banner for channel 40") { a.findViewById<TextView>(R.id.title).text.toString() == "40   Channel 40 HD" }

        key(KeyEvent.KEYCODE_9)
        key(KeyEvent.KEYCODE_9)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("unknown number") { a.findViewById<TextView>(R.id.note).text.toString() == "No channel 99" }
        assertEquals(39, Playlist.index)

        // Nothing has played long enough to count as watched yet.
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("No previous channel yet", a.findViewById<TextView>(R.id.note).text.toString())

        // Once two channels have been watched, RIGHT swaps between them, lists included.
        Playlist.noteWatched(account.id)                       // channel 40 in the full list
        Playlist.channels(account, "ts", three, 1)
        val back = Playlist.previous(Playlist.current().streamId, account.id)!!
        assertEquals(1040, back.streamId)
        Playlist.noteWatched(account.id)                       // channel 2 in the short list
        Playlist.restore(back)
        assertEquals(50, Playlist.size)
        assertEquals(1040, Playlist.current().streamId)
        assertEquals(1002, Playlist.previous(1040, account.id)!!.streamId)
        assertNull(Playlist.previous(1040, account.id + 1))    // another user's history is not offered
        controller.pause().stop().destroy()
    }

    @Test
    fun channel_list_switches_category_and_shows_what_is_coming_up() {
        panel.longGuide = true
        signedIn()
        val account = app.repo.account!!
        val news = app.repo.db.items(Kind.LIVE, "1", false, null)        // channels 1, 3, 5 ...
        Playlist.channels(account, "ts", news, 0, "News", Playlist.category("1"))
        val controller = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        val a = controller.get()
        val listPanel = a.findViewById<View>(R.id.channelPanel)
        val list = a.findViewById<VerticalGridView>(R.id.channelList)
        val cats = a.findViewById<VerticalGridView>(R.id.categoryList)
        val heading = a.findViewById<TextView>(R.id.channelTitle)
        val card = a.findViewById<View>(R.id.channelGuide)
        fun key(code: Int) {
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        fun line(box: android.view.ViewGroup, i: Int) = ((box.getChildAt(i) as android.view.ViewGroup).getChildAt(1) as TextView).text.toString()
        fun name(grid: VerticalGridView, i: Int) = grid.findViewHolderForAdapterPosition(i)?.itemView?.findViewById<TextView>(R.id.name)?.text?.toString()

        // The banner lists the five programmes after the one that is on.
        val upcoming = a.findViewById<android.view.ViewGroup>(R.id.upcomingList)
        waitFor("coming up in the banner") { upcoming.childCount == 5 }
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.upcoming).visibility)
        assertTrue(a.findViewById<TextView>(R.id.now).text.contains("Evening News"))
        assertEquals(listOf("Weather", "Quiz Hour", "Documentary", "Football", "Late Film"), (0..4).map { line(upcoming, it) })

        // LEFT: the channels of the category being watched, with a guide card for the highlighted one.
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(View.VISIBLE, listPanel.visibility)
        assertEquals("News", heading.text.toString())
        assertEquals("25", a.findViewById<TextView>(R.id.channelCount).text.toString())
        waitFor("channel rows") { name(list, 0) == "Channel 1 SD" && list.hasFocus() }
        waitFor("guide card") { card.visibility == View.VISIBLE && a.findViewById<TextView>(R.id.guideNow).text.contains("Evening News") }
        assertEquals("Channel 1 SD", a.findViewById<TextView>(R.id.guideChannel).text.toString())
        val cardNext = a.findViewById<android.view.ViewGroup>(R.id.guideNext)
        assertEquals(listOf("Weather", "Quiz Hour", "Documentary", "Football", "Late Film"), (0..4).map { line(cardNext, it) })

        // LEFT again: the categories, with the one being watched marked.
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        waitFor("categories") { cats.visibility == View.VISIBLE && cats.hasFocus() && name(cats, 0) != null }
        assertEquals("Categories", heading.text.toString())
        assertEquals(View.GONE, list.visibility)
        assertEquals(View.GONE, card.visibility)
        val names = (0 until cats.adapter!!.itemCount).map { name(cats, it) }
        assertEquals(listOf("All channels", "News", "Sports"), names.filter { it != "Recently watched" })
        assertTrue(cats.findViewHolderForAdapterPosition(names.indexOf("News"))!!.itemView.isActivated)
        assertEquals(names.indexOf("News"), cats.selectedPosition)

        // BACK from the categories returns to the channels; it does not close the list or the player.
        key(KeyEvent.KEYCODE_BACK)
        assertEquals(View.VISIBLE, listPanel.visibility)
        assertEquals(View.VISIBLE, list.visibility)
        assertEquals("News", heading.text.toString())

        // Opening another category shows its channels while the first one keeps playing.
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        waitFor("categories again") { cats.visibility == View.VISIBLE && name(cats, names.indexOf("Sports")) == "Sports" }
        cats.findViewHolderForAdapterPosition(names.indexOf("Sports"))!!.itemView.performClick()
        waitFor("sports channels") { heading.text.toString() == "Sports" && list.adapter!!.itemCount == 25 && name(list, 1) == "Channel 4 HD" }
        assertEquals(View.VISIBLE, list.visibility)
        assertEquals(1001, Playlist.current().streamId)
        assertEquals("News", Playlist.label)
        assertTrue(!list.findViewHolderForAdapterPosition(0)!!.itemView.isActivated)

        // Picking one of them makes that category the one being watched.
        list.findViewHolderForAdapterPosition(1)!!.itemView.performClick()
        assertEquals(View.GONE, listPanel.visibility)
        assertEquals(1004, Playlist.current().streamId)
        assertEquals("Sports", Playlist.label)
        assertEquals(Playlist.category("2"), Playlist.tag)
        assertEquals(25, Playlist.size)
        assertEquals("4   Channel 4 HD", a.findViewById<TextView>(R.id.title).text.toString())
        key(KeyEvent.KEYCODE_DPAD_UP)                      // channel up now moves within Sports
        assertEquals(1006, Playlist.current().streamId)

        // Looking through a category and closing the list without picking changes nothing.
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        waitFor("list on the playing channel") { list.findViewHolderForAdapterPosition(2)?.itemView?.isActivated == true }
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        waitFor("categories a third time") { cats.visibility == View.VISIBLE && cats.hasFocus() }
        cats.selectedPosition = names.indexOf("All channels")
        key(KeyEvent.KEYCODE_DPAD_RIGHT)                   // RIGHT opens a category too
        waitFor("every channel") { heading.text.toString() == "All channels" && list.adapter!!.itemCount == 50 }
        key(KeyEvent.KEYCODE_BACK)
        assertEquals(View.GONE, listPanel.visibility)
        assertEquals(View.GONE, card.visibility)
        assertEquals("Sports", Playlist.label)
        assertEquals(1006, Playlist.current().streamId)
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("Sports", heading.text.toString())
        assertEquals(25, list.adapter!!.itemCount)
        assertTrue(!a.isFinishing)
        controller.pause().stop().destroy()
    }

    @Test
    fun items_can_be_removed_from_continue_watching() {
        signedIn()
        val db = app.repo.db
        db.saveProgress("m501", 600_000, 5_400_000)
        db.touchRecent(Kind.SERIES, 900)
        db.touchRecent(Kind.LIVE, 1005)
        val a = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
        val row = a.findViewById<HorizontalGridView>(R.id.recent)
        val hint = a.findViewById<View>(R.id.recentRemove)
        waitFor("three cards") { row.adapter!!.itemCount == 3 && row.findViewHolderForAdapterPosition(2) != null }
        assertEquals(View.VISIBLE, hint.visibility)
        fun card(i: Int) = row.findViewHolderForAdapterPosition(i)!!.itemView
        fun option(i: Int) = dialogOption(i).findViewById<TextView>(R.id.name).text.toString()

        // Hold OK on the channel.
        assertTrue(card(2).performLongClick())
        assertEquals("Channel 5 SD", dialogTitle())
        assertEquals(listOf("Watch", "Remove from Continue watching"), listOf(option(0), option(1)))
        dialogOption(1).performClick()
        waitFor("channel gone") { row.adapter!!.itemCount == 2 }
        assertEquals(0, db.recentCount(Kind.LIVE))

        // MENU on the movie. Removing it forgets where it was stopped, and the menu says so.
        waitFor("cards redrawn") { row.findViewHolderForAdapterPosition(0) != null }
        assertTrue(card(0).requestFocus())
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU))
        assertEquals("Test Movie", dialogTitle())
        assertTrue(ShadowDialog.getLatestDialog().findViewById<TextView>(R.id.message).text.contains("from the beginning"))
        dialogOption(1).performClick()
        waitFor("movie gone") { row.adapter!!.itemCount == 1 }
        assertNull(db.progress("m501"))

        // The last one: the row gives way to the explanation again.
        waitFor("last card redrawn") { row.findViewHolderForAdapterPosition(0)?.itemView?.findViewById<TextView>(R.id.name)?.text?.toString() == "Test Show" }
        card(0).performLongClick()
        dialogOption(1).performClick()
        waitFor("nothing left") { row.visibility == View.GONE }
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.recentHint).visibility)
        assertEquals(View.GONE, hint.visibility)
        assertEquals(0, db.recentCount(Kind.SERIES))
        assertEquals(1, db.count(Kind.SERIES))       // only the shortcut went, not the show
    }

    @Test
    fun back_on_home_asks_before_exit_and_exit_ends_the_app() {
        signedIn()
        var ended = 0
        val real = Exit.endProcess
        Exit.endProcess = { ended++ }
        try {
            val a = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
            fun back() {
                a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
                a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
            }
            // The end of a BACK press that began on another screen is not a request to leave.
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
            assertNull(dialogTitle())
            back()
            assertEquals("Exit Tempo Player?", dialogTitle())
            assertTrue(!a.isFinishing)
            assertEquals("Stay", dialogOption(1).findViewById<TextView>(R.id.name).text.toString())
            dialogOption(1).performClick()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            assertTrue(!a.isFinishing)
            assertEquals(0, ended)

            back()
            dialogOption(0).performClick()
            assertTrue(a.isFinishing)
            waitFor("app closed") { ended == 1 }

            // The Exit button on Home does the same without asking.
            val b = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
            b.findViewById<View>(R.id.exit).performClick()
            assertTrue(b.isFinishing)
            waitFor("app closed again") { ended == 2 }
        } finally {
            Exit.endProcess = real
        }
    }

    @Test
    fun categories_can_be_hidden_and_brought_back() {
        signedIn()
        val intent = Intent(app, BrowseActivity::class.java).putExtra(BrowseActivity.KIND, Kind.LIVE)
        val a = Robolectric.buildActivity(BrowseActivity::class.java, intent).setup().get()
        val cats = a.findViewById<VerticalGridView>(R.id.categories)
        val items = a.findViewById<VerticalGridView>(R.id.items)
        waitFor("categories") { cats.adapter!!.itemCount == 6 }
        waitFor("category rows laid out") { cats.findViewHolderForAdapterPosition(5) != null }
        fun name(row: Int) = cats.findViewHolderForAdapterPosition(row)?.itemView?.findViewById<TextView>(R.id.name)?.text?.toString()
        fun count(row: Int) = cats.findViewHolderForAdapterPosition(row)?.itemView?.findViewById<TextView>(R.id.count)?.text?.toString()
        assertEquals("Sports", name(5))

        // Hold OK (or MENU) on Sports, then "Hide this category".
        cats.findViewHolderForAdapterPosition(5)!!.itemView.performLongClick()
        val menu = ShadowDialog.getLatestDialog()
        val first = menu.findViewById<android.view.ViewGroup>(R.id.options).getChildAt(0)
        assertEquals("Hide this category", first.findViewById<TextView>(R.id.name).text.toString())
        first.performClick()
        waitFor("Sports gone") { cats.adapter!!.itemCount == 5 && app.repo.db.count(Kind.LIVE) == 25 }
        waitFor("All count") { name(3) == "All" && count(3) == "25" }

        // Edit at the top of the list: untick News as well, then put everything back.
        a.findViewById<View>(R.id.editCats).performClick()
        val chooser = ShadowDialog.getLatestDialog()
        val list = chooser.findViewById<VerticalGridView>(R.id.list)
        waitFor("chooser rows") { list.adapter!!.itemCount == 2 && list.findViewHolderForAdapterPosition(1) != null }
        assertEquals("1 of 2 shown", chooser.findViewById<TextView>(R.id.summary).text.toString())
        assertEquals(View.VISIBLE, list.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<View>(R.id.check).visibility)
        assertEquals(View.INVISIBLE, list.findViewHolderForAdapterPosition(1)!!.itemView.findViewById<View>(R.id.check).visibility)
        list.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        assertEquals("0 of 2 shown", chooser.findViewById<TextView>(R.id.summary).text.toString())
        assertEquals(25, app.repo.db.count(Kind.LIVE))          // nothing is saved until the panel closes
        chooser.findViewById<View>(R.id.showAll).performClick()
        assertEquals("All 2 shown", chooser.findViewById<TextView>(R.id.summary).text.toString())
        chooser.dismiss()
        waitFor("everything back") { cats.adapter!!.itemCount == 6 && app.repo.db.count(Kind.LIVE) == 50 }
        assertTrue(app.repo.db.hiddenCategories(Kind.LIVE).isEmpty())
        assertNotNull(items)
    }

    @Test
    fun guide_replays_an_archived_programme() {
        signedIn()
        val intent = Intent(app, EpgActivity::class.java).putExtra(EpgActivity.ID, 1001)
        val a = Robolectric.buildActivity(EpgActivity::class.java, intent).setup().get()
        val grid = a.findViewById<VerticalGridView>(R.id.programmes)
        waitFor("guide") { grid.adapter!!.itemCount == 3 }
        waitFor("rows laid out") { grid.findViewHolderForAdapterPosition(0) != null }
        val first = grid.findViewHolderForAdapterPosition(0)!!.itemView
        assertEquals("Morning Show", first.findViewById<TextView>(R.id.name).text.toString())
        assertTrue(first.findViewById<TextView>(R.id.duration).text.contains("Replay"))
        first.performClick()
        assertEquals(PlayerActivity::class.java.name, nextActivity())
        assertTrue(Playlist.current().url, Playlist.current().url.endsWith("/timeshift/demo/demo/90/2026-01-01:08-30/1001.ts"))
        assertTrue(!Playlist.current().live)

        grid.findViewHolderForAdapterPosition(1)!!.itemView.performClick()     // on air now: plays live
        assertTrue(Playlist.current().url.endsWith("/live/demo/demo/1001.ts"))
    }

    @Test
    fun a_recording_that_will_not_open_is_asked_for_in_the_other_ways() {
        signedIn()
        val base = "http://127.0.0.1:${panel.server.port}"
        val ts = "/timeshift/demo/demo/90/2026-01-01:08-30/1001.ts"
        fun asked() = synchronized(panel.paths) { panel.paths.filter { it.contains("timeshift") } }

        // A panel that has none of it: each address is tried once, then the reason is given in words.
        Playlist.single(PlayEntry("c1001_1", "Morning Show", "", base + ts, "", false, 1001))
        var controller = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        var message = controller.get().findViewById<TextView>(R.id.message)
        waitFor("gave up", 20000) { message.text.startsWith("The provider refused this recording (error 404)") }
        assertEquals(
            listOf(ts, ts.replace(".ts", ".m3u8"), "/streaming/timeshift.php?username=demo&password=demo&stream=1001&start=2026-01-01:08-30&duration=90"),
            asked(),
        )
        assertTrue(message.text.toString(), message.text.endsWith("IO_BAD_HTTP_STATUS"))
        controller.pause().stop().destroy()

        // A panel that answers the .ts address with a playlist: read as a video it is "unsupported",
        // which is what used to be shown. Now the same address is read again as a playlist.
        synchronized(panel.paths) { panel.paths.clear() }
        synchronized(panel.streams) {
            panel.streams[ts] = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:10.0,\npart0.ts\n#EXTINF:10.0,\npart1.ts\n#EXT-X-ENDLIST\n"
        }
        controller = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        message = controller.get().findViewById(R.id.message)
        waitFor("playlist followed", 20000) { asked().any { it.endsWith("/part0.ts") } }
        assertEquals(listOf(ts, ts), asked().take(2))
        controller.pause().stop().destroy()
    }

    @Test
    fun cache_can_be_cleared_from_settings_and_nothing_else_is_lost() {
        signedIn()
        app.repo.db.setFav(Kind.LIVE, 1003, true)
        val updates = java.io.File(app.cacheDir, "updates").apply { mkdirs() }
        java.io.File(updates, "TempoPlayer-9.apk").writeBytes(ByteArray(3_400_000))
        java.io.File(app.cacheDir, "leftover.tmp").writeBytes(ByteArray(700_000))
        runBlocking { app.repo.epg(1001) }
        val guideAsked = { synchronized(panel.paths) { panel.paths.count { it.contains("get_short_epg") } } }
        assertEquals(1, guideAsked())

        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val list = a.findViewById<VerticalGridView>(R.id.list)
        fun row(): View {
            for (i in 0 until list.adapter!!.itemCount) {
                list.selectedPosition = i
                waitFor("row $i") { list.findViewHolderForAdapterPosition(i) != null }
                val v = list.findViewHolderForAdapterPosition(i)!!.itemView
                if (v.findViewById<TextView>(R.id.name).text.toString() == "Clear cache") return v
            }
            throw AssertionError("no Clear cache row")
        }
        waitFor("size shown") { row().findViewById<TextView>(R.id.value).text.toString() == "4.1 MB" }
        row().performClick()
        assertEquals("Cancel", dialogOption(0).findViewById<TextView>(R.id.name).text.toString())
        dialogOption(1).performClick()
        waitFor("emptied") { row().findViewById<TextView>(R.id.value).text.toString() == "Empty" }
        assertEquals(0, updates.listFiles()?.size ?: 0)
        assertTrue(!java.io.File(app.cacheDir, "leftover.tmp").exists())
        // The guide is asked for afresh; the library and favourites are as they were.
        runBlocking { app.repo.epg(1001) }
        assertEquals(2, guideAsked())
        assertEquals(50, app.repo.db.count(Kind.LIVE))
        assertEquals(1, app.repo.db.favCount(Kind.LIVE))
        assertNotNull(app.repo.account)
    }

    @Test
    fun locked_category_needs_the_pin() {
        signedIn()
        app.repo.db.setLocked(Kind.LIVE, "1", true)
        app.repo.setPin("4321")
        val intent = Intent(app, BrowseActivity::class.java).putExtra(BrowseActivity.KIND, Kind.LIVE)
        val a = Robolectric.buildActivity(BrowseActivity::class.java, intent).setup().get()
        val cats = a.findViewById<VerticalGridView>(R.id.categories)
        val items = a.findViewById<VerticalGridView>(R.id.items)
        // News is locked, so the screen opens on Sports, and "All" only counts what is not locked.
        waitFor("open on the unlocked category") { cats.adapter!!.itemCount == 5 && items.adapter!!.itemCount == 25 }
        waitFor("category rows laid out") { cats.findViewHolderForAdapterPosition(4) != null }
        assertEquals("25", cats.findViewHolderForAdapterPosition(2)!!.itemView.findViewById<TextView>(R.id.count).text.toString())
        cats.findViewHolderForAdapterPosition(3)!!.itemView.performClick()      // the locked one
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(app.repo.hideLocked)
    }

    private fun dialogTitle() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.findViewById<TextView>(R.id.title)?.text?.toString()
    private fun dialogOption(i: Int) = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options).getChildAt(i)

    @Test
    fun settings_finds_downloads_and_hands_over_an_update() {
        signedIn()
        val web = FakeUpdates("")
        try {
            web.manifest = """{"versionCode": 99, "versionName": "9.9", "url": "Tempo.apk", "sha256": "${web.sha256}", "notes": "Faster start"}"""
            app.updater.manifestUrl = web.url
            val pm = shadowOf(app.packageManager)
            pm.setCanRequestPackageInstalls(false)
            pm.setPackageArchiveInfo(app.cacheDir.resolve("updates/tempo-99.apk").path, android.content.pm.PackageInfo().apply {
                packageName = app.packageName
                longVersionCode = 99
            })

            val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
            val list = a.findViewById<VerticalGridView>(R.id.list)
            val row = list.adapter!!.itemCount - 2
            list.selectedPosition = row
            waitFor("update row on screen") { list.findViewHolderForAdapterPosition(row) != null }
            val view = list.findViewHolderForAdapterPosition(row)!!.itemView
            assertEquals("Check for updates", view.findViewById<TextView>(R.id.name).text.toString())
            assertEquals("Version " + BuildConfig.VERSION_NAME, view.findViewById<TextView>(R.id.value).text.toString())
            view.performClick()

            waitFor("the offer") { dialogTitle() == "Update available" }
            val offer = ShadowDialog.getLatestDialog()
            assertTrue(offer.findViewById<TextView>(R.id.message).text.contains("Version 9.9 is ready"))
            assertTrue(offer.findViewById<TextView>(R.id.message).text.contains("Faster start"))
            assertEquals("asked for by hand, so there is nothing to skip", 2, offer.findViewById<android.view.ViewGroup>(R.id.options).childCount)
            assertEquals(0, web.paths.count { it == "/app/Tempo.apk" })
            dialogOption(0).performClick()                              // Update now

            // First update on a device: it has to be allowed to install apps.
            waitFor("the permission explanation") { dialogTitle() == "Allow updates" }
            assertNull(shadowOf(app).nextStartedActivity)
            dialogOption(0).performClick()                              // Continue
            val install = shadowOf(app).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, install.action)
            assertEquals("application/vnd.android.package-archive", install.type)
            assertTrue(app.cacheDir.resolve("updates/tempo-99.apk").readBytes().contentEquals(web.apk))

            // Once allowed, the installer opens straight after the download.
            pm.setCanRequestPackageInstalls(true)
            list.findViewHolderForAdapterPosition(row)!!.itemView.performClick()
            waitFor("the offer again") { dialogTitle() == "Update available" }
            dialogOption(0).performClick()
            waitFor("installer opened") { shadowOf(app).peekNextStartedActivity() != null }
            assertEquals(Intent.ACTION_VIEW, shadowOf(app).nextStartedActivity.action)
            assertEquals("the intact copy was used again", 1, web.paths.count { it == "/app/Tempo.apk" })
        } finally {
            web.server.shutdown()
        }
    }

    @Test
    fun home_offers_an_update_once_and_remembers_a_skip() {
        signedIn()
        val web = FakeUpdates("""{"versionCode": 99, "versionName": "9.9", "url": "Tempo.apk"}""")
        try {
            app.updater.manifestUrl = web.url
            Robolectric.buildActivity(HomeActivity::class.java).setup().get()
            waitFor("the offer") { dialogTitle() == "Update available" }
            val options = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options)
            assertEquals(3, options.childCount)
            assertEquals("Skip this version", options.getChildAt(2).findViewById<TextView>(R.id.name).text.toString())
            options.getChildAt(2).performClick()
            assertEquals(99, app.updater.skipped)
            assertTrue(!app.updater.shouldAutoCheck())

            // Opening the app again does not ask the server again so soon.
            Robolectric.buildActivity(HomeActivity::class.java).setup().get()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
            assertEquals(1, web.paths.size)
        } finally {
            web.server.shutdown()
        }
    }

    @Test
    fun category_chooser_search_narrows_the_list_and_the_buttons() {
        signedIn()
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        a.chooseCategories(Kind.LIVE) {}
        val chooser = ShadowDialog.getLatestDialog()
        val list = chooser.findViewById<VerticalGridView>(R.id.list)
        val search = chooser.findViewById<EditText>(R.id.search)
        val summary = chooser.findViewById<TextView>(R.id.summary)
        val hide = chooser.findViewById<TextView>(R.id.hideAll)
        waitFor("chooser rows") { list.adapter!!.itemCount == 2 }
        assertEquals("All 2 shown", summary.text.toString())
        assertEquals("Hide all", hide.text.toString())

        search.setText("spo")
        waitFor("one match") { list.adapter!!.itemCount == 1 && list.findViewHolderForAdapterPosition(0) != null }
        assertEquals("Sports", list.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<TextView>(R.id.name).text.toString())
        assertEquals("1 found", summary.text.toString())
        assertEquals("Hide these", hide.text.toString())
        hide.performClick()                                         // hides only what was found

        search.setText("zzz")
        assertEquals(0, list.adapter!!.itemCount)
        assertEquals("Nothing found", summary.text.toString())
        search.setText("")
        assertEquals(2, list.adapter!!.itemCount)
        assertEquals("1 of 2 shown", summary.text.toString())
        assertEquals("Hide all", hide.text.toString())
        chooser.dismiss()
        waitFor("saved") { app.repo.db.hiddenCategories(Kind.LIVE) == setOf("2") }
    }

    @Test
    fun player_uses_the_playback_settings() {
        signedIn()
        app.repo.picture = Repo.PICTURE_ZOOM
        app.repo.audioLanguage = "el"
        app.repo.subtitleLanguage = "en"
        app.repo.buffer = Repo.BUFFER_LARGE
        app.repo.softwareVideo = true
        app.repo.userAgent = "TempoPlayer"
        val base = "http://127.0.0.1:${panel.server.port}"
        Playlist.set(1, 0) { i -> PlayEntry("l$i", "Channel $i", "", "$base/live/demo/demo/$i.ts", "", true, 1001 + i, i + 1) }
        val controller = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        val a = controller.get()
        val view = a.findViewById<androidx.media3.ui.PlayerView>(R.id.player)
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM, view.resizeMode)
        val params = view.player!!.trackSelectionParameters
        assertEquals(listOf("el"), params.preferredAudioLanguages.toList())
        assertEquals(listOf("en"), params.preferredTextLanguages.toList())
        waitFor("stream asked for", 15000) { synchronized(panel.paths) { panel.agents["/live/demo/demo/0.ts"] != null } }
        assertEquals("the stream is asked for under the chosen name", "TempoPlayer", synchronized(panel.paths) { panel.agents["/live/demo/demo/0.ts"] })

        // MENU, Picture size, Fit: applied at once and remembered.
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU))
        waitFor("options") { dialogTitle() == "Playback options" }
        val options = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options)
        val size = options.getChildAt(options.childCount - 3)
        assertEquals("Picture size  ·  Zoom", size.findViewById<TextView>(R.id.name).text.toString())
        size.performClick()
        waitFor("picture menu") { dialogTitle() == "Picture size" }
        dialogOption(0).performClick()
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT, view.resizeMode)
        assertEquals(Repo.PICTURE_FIT, app.repo.picture)

        // MENU, Video decoder: switches for this viewing with a new player, and leaves the setting alone.
        fun decoderRow(): View {
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU))
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU))
            waitFor("options again") { dialogTitle() == "Playback options" }
            val rows = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options)
            return rows.getChildAt(rows.childCount - 2)
        }
        val before = view.player
        var decoder = decoderRow()
        assertEquals("Video decoder  ·  Software", decoder.findViewById<TextView>(R.id.name).text.toString())   // the setting above
        decoder.performClick()
        assertTrue(view.player != null && view.player !== before)
        assertEquals(listOf("el"), view.player!!.trackSelectionParameters.preferredAudioLanguages.toList())
        assertEquals(true, app.repo.softwareVideo)
        decoder = decoderRow()
        assertEquals("Video decoder  ·  Hardware", decoder.findViewById<TextView>(R.id.name).text.toString())
        ShadowDialog.getLatestDialog().dismiss()
        controller.pause().stop().destroy()
    }

    @Test
    fun subtitles_can_be_reached_from_a_movie_and_from_live_tv() {
        signedIn()
        val base = "http://127.0.0.1:${panel.server.port}"
        fun dialogMessage() = ShadowDialog.getLatestDialog().findViewById<TextView>(R.id.message).text.toString()

        // A movie: MENU opens the options, and Subtitles is there.
        Playlist.set(1, 0) { PlayEntry("m501", "Test Movie", "", "$base/movie/demo/demo/501.mkv", "", false, 501, 0) }
        var controller = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        var a = controller.get()
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU))
        waitFor("options over a movie") { dialogTitle() == "Playback options" }
        assertEquals("Subtitles  ·  Off", dialogOption(0).findViewById<TextView>(R.id.name).text.toString())
        dialogOption(0).performClick()
        // Nothing has loaded here, so there is nothing to pick: that is said, instead of an empty list.
        waitFor("subtitles") { dialogTitle() == "Subtitles" }
        assertTrue(dialogMessage().startsWith("This video has no subtitles"))
        dialogOption(0).performClick()
        // The movie controls carry a subtitles button of their own.
        val button = a.findViewById<View>(androidx.media3.ui.R.id.exo_subtitle)
        assertTrue(button.hasOnClickListeners())
        controller.pause().stop().destroy()

        // Live TV: holding OK opens the same options, for remotes without a MENU button.
        Playlist.set(1, 0) { i -> PlayEntry("l$i", "Channel $i", "", "$base/live/demo/demo/$i.ts", "", true, 1001 + i, i + 1) }
        controller = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        a = controller.get()
        a.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0))
        a.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 1))
        assertNull("nothing opens while the button is still down", dialogTitle().takeIf { it == "Playback options" })
        a.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
        waitFor("options over a channel") { dialogTitle() == "Playback options" }
        assertEquals("Channel list", dialogOption(0).findViewById<TextView>(R.id.name).text.toString())
        assertEquals("Multi-screen", dialogOption(2).findViewById<TextView>(R.id.name).text.toString())
        assertEquals("Subtitles  ·  Off", dialogOption(3).findViewById<TextView>(R.id.name).text.toString())
        controller.pause().stop().destroy()
    }

    @Test
    fun the_signed_in_user_can_be_edited_from_settings() {
        signedIn()
        val repo = app.repo
        val id = repo.account!!.id
        repo.db.setFav(Kind.LIVE, 1003, true)

        // Settings has the entry, and it opens the form for this user.
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val list = settings.findViewById<VerticalGridView>(R.id.list)
        var row = -1
        for (i in 0 until list.adapter!!.itemCount) {
            list.selectedPosition = i
            waitFor("row $i") { list.findViewHolderForAdapterPosition(i) != null }
            if (list.findViewHolderForAdapterPosition(i)!!.itemView.findViewById<TextView>(R.id.name).text.toString() == "Edit this user") row = i
        }
        assertTrue("no Edit this user row", row >= 0)
        list.selectedPosition = row
        waitFor("the row") { list.findViewHolderForAdapterPosition(row) != null }
        list.findViewHolderForAdapterPosition(row)!!.itemView.performClick()
        val opened = shadowOf(app).nextStartedActivity
        assertEquals(LoginActivity::class.java.name, opened.component?.className)
        assertTrue(opened.getBooleanExtra(LoginActivity.EDIT, false))

        // The form starts with what is saved.
        val a = Robolectric.buildActivity(LoginActivity::class.java, opened).setup().get()
        val pass = a.findViewById<EditText>(R.id.pass)
        val save = a.findViewById<TextView>(R.id.signIn)
        val error = a.findViewById<TextView>(R.id.error)
        assertEquals("Edit user", a.findViewById<TextView>(R.id.heading).text.toString())
        assertEquals("Save", save.text.toString())
        assertEquals(repo.account!!.baseUrl, a.findViewById<EditText>(R.id.url).text.toString())
        assertEquals("demo", a.findViewById<EditText>(R.id.user).text.toString())
        assertEquals("demo", pass.text.toString())

        // The provider has changed the password. A mistyped one is refused and nothing is touched.
        panel.password = "s3cret"
        pass.setText("s3cet")
        save.performClick()
        waitFor("the refusal") { error.text.contains("Nothing was changed") }
        assertEquals("demo", repo.account!!.password)
        assertTrue(save.isEnabled)

        // The right one is saved, and the app carries on as the same user.
        pass.setText("s3cret")
        save.performClick()
        waitFor("Home to open") { nextActivity() == HomeActivity::class.java.name }
        assertEquals("s3cret", repo.account!!.password)
        assertEquals(id, repo.account!!.id)
        assertEquals(1, repo.accounts.size)
        assertEquals(1, repo.db.favCount(Kind.LIVE))
        assertEquals(50, repo.db.count(Kind.LIVE))
    }

    @Test
    fun a_user_can_be_removed_with_the_x_in_the_user_list() {
        signedIn()
        val repo = app.repo
        val first = repo.account!!
        val other = FakePanel(channels = 10)
        try {
            val second = runBlocking { repo.login(other.url, "demo", "demo") }      // now the one in use
            assertEquals(2, repo.accounts.size)
            val a = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
            fun options() = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options)
            fun names() = (0 until options().childCount).map { options().getChildAt(it).findViewById<TextView>(R.id.name).text.toString() }
            fun x(i: Int): View? = options().getChildAt(i).findViewById(R.id.remove)

            a.findViewById<View>(R.id.users).performClick()
            assertEquals(listOf(first.label, second.label, "Add a user", "Edit this user"), names())
            // Each user has an ✕ that can be reached with the remote; the other lines have none.
            assertTrue(x(0)!!.isFocusable && x(1)!!.isFocusable)
            assertNull(x(2)); assertNull(x(3))
            assertEquals("Remove ${first.label}", x(0)!!.contentDescription.toString())

            // ✕ asks first, and Cancel leaves everything as it was, back in the list.
            x(0)!!.performClick()
            assertEquals("Remove demo?", dialogTitle())
            assertTrue(ShadowDialog.getLatestDialog().findViewById<TextView>(R.id.message).text.startsWith(first.label))
            dialogOption(0).performClick()
            assertEquals(2, repo.accounts.size)
            assertEquals("Users", dialogTitle())

            // Removing a user that is not in use: it goes, the list comes back without it, nothing else changes.
            x(0)!!.performClick()
            dialogOption(1).performClick()
            assertEquals(listOf(second.id), repo.accounts.map { it.id })
            assertEquals(second.id, repo.account!!.id)
            assertEquals(listOf(second.label, "Add a user", "Edit this user"), names())
            assertEquals("Removed demo", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            assertNull(nextActivity())

            // Removing the one in use, the last: the app starts over, with nobody signed in.
            x(0)!!.performClick()
            dialogOption(1).performClick()
            assertTrue(repo.accounts.isEmpty())
            assertNull(repo.account)
            assertEquals(HomeActivity::class.java.name, nextActivity())
        } finally {
            other.server.shutdown()
        }
    }

    @Test
    fun settings_say_which_list_could_not_be_refreshed() {
        signedIn()
        app.repo.retryPauses = longArrayOf(20, 20)
        synchronized(panel.failing) { panel.failing["get_series"] = -1 }
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val list = a.findViewById<VerticalGridView>(R.id.list)
        fun rowOf(title: String): Int {
            for (i in 0 until list.adapter!!.itemCount) {
                list.selectedPosition = i
                waitFor("row $i") { list.findViewHolderForAdapterPosition(i) != null }
                if (list.findViewHolderForAdapterPosition(i)!!.itemView.findViewById<TextView>(R.id.name).text.toString() == title) return i
            }
            throw AssertionError("no row called $title")
        }
        fun value(title: String) = list.findViewHolderForAdapterPosition(rowOf(title))!!.itemView.findViewById<TextView>(R.id.value).text.toString()

        assertTrue(value("Refresh Series").startsWith("Updated"))
        list.findViewHolderForAdapterPosition(rowOf("Refresh everything"))!!.itemView.performClick()
        waitFor("the refresh to end") { app.repo.sync.value is app.tempo.player.data.SyncState.Failed }
        waitFor("the series row to say so") { value("Refresh Series") == "Failed" }
        assertTrue(value("Refresh Live TV").startsWith("Updated"))
        assertTrue(value("Refresh Movies").startsWith("Updated"))
        // The reason is in the explanation beside the list, and in a message when the refresh ends.
        list.selectedPosition = rowOf("Refresh Series")
        waitFor("the reason") { a.findViewById<TextView>(R.id.help).text.startsWith("The last refresh failed: HTTP 500 for get_series.") }
        assertEquals("Could not refresh: Series (HTTP 500 for get_series)", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())

        // It works the next time, and the row is back to a time.
        synchronized(panel.failing) { panel.failing.clear() }
        list.findViewHolderForAdapterPosition(rowOf("Refresh Series"))!!.itemView.performClick()
        waitFor("series refreshed") { value("Refresh Series").startsWith("Updated") }
        waitFor("said so") { org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == "Refresh finished" }
    }

    @Test
    fun cache_is_cleared_by_itself_after_the_chosen_time_or_size() {
        signedIn()
        val repo = app.repo
        val tempo = app as App
        val day = 24 * 60 * 60 * 1000L
        val junk = java.io.File(app.cacheDir, "leftover.tmp")
        fun fill(bytes: Int) = junk.writeBytes(ByteArray(bytes))

        // Out of the box: every 3 days, counted from the first time the app looks.
        assertEquals(3, repo.cacheClearDays)
        fill(3_000_000)
        val first = System.currentTimeMillis()
        assertFalse(tempo.tidyCache(first))
        assertFalse(tempo.tidyCache(first + 2 * day))
        assertTrue(junk.exists())
        assertTrue(tempo.tidyCache(first + 4 * day))
        assertFalse(junk.exists())

        // Never: nothing is cleared however long it has been.
        repo.cacheClearDays = 0
        fill(3_000_000)
        assertFalse(tempo.tidyCache(first + 400 * day))
        assertTrue(junk.exists())

        // By size: nothing happens under the limit, everything goes over it.
        repo.cacheLimitMb = 25
        assertFalse(tempo.tidyCache())
        fill(26_000_000)
        assertTrue(tempo.tidyCache())
        assertFalse(junk.exists())
        assertTrue(tempo.cacheSize() < 100_000)
        repo.cacheLimitMb = 0

        // By time: counted from when the option was switched on.
        fill(3_000_000)
        repo.cacheClearDays = 7
        val start = System.currentTimeMillis()
        assertFalse(tempo.tidyCache(start + 6 * day))
        assertTrue(junk.exists())
        // An update downloaded a moment ago is waiting to be installed and is left; an old one goes.
        val updates = java.io.File(app.cacheDir, "updates").apply { mkdirs() }
        val fresh = java.io.File(updates, "tempo-12.apk").apply { writeBytes(ByteArray(1000)) }
        assertTrue(tempo.tidyCache(start + 8 * day))
        assertFalse(junk.exists())
        assertTrue(fresh.exists())
        assertTrue(repo.cacheClearedAt >= start)
        fresh.setLastModified(start - 3 * day)
        repo.cacheClearedAt = start - 8 * day
        assertTrue(tempo.tidyCache())
        assertFalse(fresh.exists())
        // Favourites, the library and the user are not cache.
        assertEquals(50, repo.db.count(Kind.LIVE))
        assertNotNull(repo.account)
        repo.cacheClearDays = 0

        // Both are ordinary choices in Settings.
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val list = a.findViewById<VerticalGridView>(R.id.list)
        fun rowOf(title: String): Int {
            for (i in 0 until list.adapter!!.itemCount) {
                list.selectedPosition = i
                waitFor("row $i") { list.findViewHolderForAdapterPosition(i) != null }
                if (list.findViewHolderForAdapterPosition(i)!!.itemView.findViewById<TextView>(R.id.name).text.toString() == title) return i
            }
            throw AssertionError("no row called $title")
        }
        fun value(title: String) = list.findViewHolderForAdapterPosition(rowOf(title))!!.itemView.findViewById<TextView>(R.id.value).text.toString()
        fun open(title: String) = list.findViewHolderForAdapterPosition(rowOf(title))!!.itemView.performClick()
        assertEquals("Never", value("Clear cache automatically"))
        open("Clear cache automatically")
        assertEquals("Every week", dialogOption(3).findViewById<TextView>(R.id.name).text.toString())
        dialogOption(3).performClick()
        assertEquals(7, repo.cacheClearDays)
        assertEquals("Every week", value("Clear cache automatically"))
        assertEquals("No limit", value("Clear cache when it passes"))
        open("Clear cache when it passes")
        dialogOption(2).performClick()
        assertEquals(50, repo.cacheLimitMb)
        assertEquals("50 MB", value("Clear cache when it passes"))
    }

    @Test
    fun settings_show_and_change_the_new_options() {
        signedIn()
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val list = a.findViewById<VerticalGridView>(R.id.list)
        fun rowOf(title: String): Int {
            for (i in 0 until list.adapter!!.itemCount) {
                list.selectedPosition = i
                waitFor("row $i") { list.findViewHolderForAdapterPosition(i) != null }
                if (list.findViewHolderForAdapterPosition(i)!!.itemView.findViewById<TextView>(R.id.name).text.toString() == title) return i
            }
            throw AssertionError("no row called $title")
        }
        fun value(title: String) = list.findViewHolderForAdapterPosition(rowOf(title))!!.itemView.findViewById<TextView>(R.id.value).text.toString()
        fun open(title: String) = list.findViewHolderForAdapterPosition(rowOf(title))!!.itemView.performClick()

        assertEquals("6 hours", value("Refresh lists older than"))
        open("Refresh lists older than")
        dialogOption(3).performClick()                                  // 3 days
        assertEquals(72, app.repo.refreshHours)
        assertEquals("3 days", value("Refresh lists older than"))

        assertEquals("Normal", value("Buffer"))
        open("Buffer"); dialogOption(2).performClick()
        assertEquals("Large", value("Buffer"))

        assertEquals("Hardware", value("Video decoder"))
        open("Video decoder")
        assertEquals("Software", value("Video decoder"))

        assertEquals("Provider's choice", value("Audio language"))
        open("Audio language")
        val greek = 1 + Choices.LANGUAGES.indexOfFirst { it.second == "el" }
        dialogOption(greek).performClick()
        assertEquals("Greek", value("Audio language"))
        assertEquals("el", app.repo.audioLanguage)
        assertEquals("Off", value("Subtitles"))

        assertEquals("Standard", value("User-Agent"))
        open("User-Agent"); dialogOption(2).performClick()              // VLC
        assertEquals("VLC", value("User-Agent"))
        open("User-Agent"); dialogOption(3).performClick()              // Custom…
        val prompt = ShadowDialog.getLatestDialog()
        prompt.findViewById<EditText>(R.id.field).setText("MyBox/2.0")
        prompt.findViewById<android.view.ViewGroup>(R.id.options).getChildAt(0).performClick()
        assertEquals("MyBox/2.0", app.repo.userAgent)
        assertEquals("Custom", value("User-Agent"))

        // Turning automatic refresh off takes the interval away with it.
        open("Refresh when the app opens")
        assertTrue((0 until list.adapter!!.itemCount).none {
            list.selectedPosition = it
            waitFor("row $it") { list.findViewHolderForAdapterPosition(it) != null }
            list.findViewHolderForAdapterPosition(it)!!.itemView.findViewById<TextView>(R.id.name).text.toString() == "Refresh lists older than"
        })
    }

    @Test
    fun search_screen_finds_across_sections_and_opens_results() {
        signedIn()
        val home = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
        home.findViewById<View>(R.id.search).performClick()
        assertEquals(SearchActivity::class.java.name, nextActivity())

        val a = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        val field = a.findViewById<EditText>(R.id.search)
        val status = a.findViewById<TextView>(R.id.status)
        val live = a.findViewById<HorizontalGridView>(R.id.liveRow)
        val movies = a.findViewById<HorizontalGridView>(R.id.movieRow)
        val series = a.findViewById<HorizontalGridView>(R.id.seriesRow)
        assertTrue(status.text.startsWith("Type at least two letters"))
        assertEquals(View.GONE, live.visibility)

        field.setText("test")
        waitFor("movie and series found") { movies.visibility == View.VISIBLE && series.visibility == View.VISIBLE }
        assertEquals(View.GONE, live.visibility)
        assertEquals(View.GONE, status.visibility)
        assertEquals(1, movies.adapter!!.itemCount)
        assertEquals("Movies  ·  1", a.findViewById<TextView>(R.id.movieLabel).text.toString())
        waitFor("poster laid out") { movies.findViewHolderForAdapterPosition(0) != null }
        assertEquals("Test Movie", movies.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<TextView>(R.id.name).text.toString())
        movies.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        assertEquals(MovieActivity::class.java.name, nextActivity())
        waitFor("series laid out") { series.findViewHolderForAdapterPosition(0) != null }
        series.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        assertEquals(SeriesActivity::class.java.name, nextActivity())

        field.setText("zzzz")
        waitFor("nothing found") { status.visibility == View.VISIBLE && status.text.toString() == "Nothing found for “zzzz”." }
        assertEquals(View.GONE, movies.visibility)

        // More matches than fit in the row: the first ones, then a card that opens the full list.
        field.setText("channel")
        waitFor("channels found") { live.visibility == View.VISIBLE && live.adapter!!.itemCount == SearchActivity.LIMIT + 1 }
        assertEquals("Live TV  ·  50", a.findViewById<TextView>(R.id.liveLabel).text.toString())
        waitFor("first card") { live.findViewHolderForAdapterPosition(0) != null }
        live.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        assertEquals(PlayerActivity::class.java.name, nextActivity())
        assertEquals("the channels that were found become the zapping list", SearchActivity.LIMIT, Playlist.size)
        assertEquals("Channel 1 SD", Playlist.current().title)

        live.selectedPosition = SearchActivity.LIMIT
        waitFor("see-all card") { live.findViewHolderForAdapterPosition(SearchActivity.LIMIT) != null }
        live.findViewHolderForAdapterPosition(SearchActivity.LIMIT)!!.itemView.performClick()
        val all = shadowOf(app).nextStartedActivity
        assertEquals(BrowseActivity::class.java.name, all.component!!.className)
        assertEquals("channel", all.getStringExtra(BrowseActivity.QUERY))

        // That screen opens with the same search typed in, across every category.
        val browse = Robolectric.buildActivity(BrowseActivity::class.java, Intent(app, BrowseActivity::class.java)
            .putExtra(BrowseActivity.KIND, Kind.LIVE).putExtra(BrowseActivity.QUERY, "hd")).setup().get()
        assertEquals("hd", browse.findViewById<EditText>(R.id.search).text.toString())
        assertEquals(BrowseActivity.ALL, all.getIntExtra(BrowseActivity.OPEN, -1))
        val items = browse.findViewById<VerticalGridView>(R.id.items)
        waitFor("searched list") { items.adapter!!.itemCount == 25 }

        // Back from there returns to the search screen in one press instead of only clearing the search.
        items.requestFocus()
        browse.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        browse.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        assertEquals("hd", browse.findViewById<EditText>(R.id.search).text.toString())
        assertTrue(browse.isFinishing)
    }
}
