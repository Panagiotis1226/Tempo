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
        assertEquals(2, Playlist.size)
        assertTrue(Playlist.current().url.endsWith("/series/demo/demo/9002.mp4"))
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
        val last = options.getChildAt(options.childCount - 1)
        assertEquals("Picture size  ·  Zoom", last.findViewById<TextView>(R.id.name).text.toString())
        last.performClick()
        waitFor("picture menu") { dialogTitle() == "Picture size" }
        dialogOption(0).performClick()
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT, view.resizeMode)
        assertEquals(Repo.PICTURE_FIT, app.repo.picture)
        controller.pause().stop().destroy()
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

        assertEquals("12 hours", value("Refresh lists older than"))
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
