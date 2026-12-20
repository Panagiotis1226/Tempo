package app.tempo.player

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.VerticalGridView
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import app.tempo.player.data.Kind
import app.tempo.player.data.PlayEntry
import app.tempo.player.ui.BrowseActivity
import app.tempo.player.ui.HomeActivity
import app.tempo.player.ui.LoginActivity
import app.tempo.player.ui.Multi
import app.tempo.player.ui.MultiActivity
import app.tempo.player.ui.PlayerActivity
import app.tempo.player.ui.Playlist
import app.tempo.player.ui.ScreenGrid
import app.tempo.player.ui.SearchActivity
import app.tempo.player.ui.TextField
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
import kotlin.math.abs

/** Multi-screen, the names text fields give the keyboard, and searching by voice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class MultiScreenTest {
    private lateinit var panel: FakePanel
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        panel = FakePanel(channels = 50)
        Playlist.forgetWatched()
    }

    @After
    fun tearDown() {
        TextField.coversScreen = false
        panel.server.shutdown()
    }

    private fun waitFor(what: String, timeoutMs: Long = 8000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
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

    private fun asked(path: String) = synchronized(panel.paths) { panel.paths.contains(path) }
    private fun dialogTitle() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.findViewById<TextView>(R.id.title)?.text?.toString()
    private fun dialogOptions() = ShadowDialog.getLatestDialog().findViewById<ViewGroup>(R.id.options).let { box ->
        (0 until box.childCount).map { box.getChildAt(it) }
    }
    private fun label(row: View) = row.findViewById<TextView>(R.id.name).text.toString()

    // ------------------------------------------------------------------ arrangement
    @Test
    fun every_place_has_the_shape_of_the_whole_screen_and_none_overlap() {
        for (count in 2..4) {
            val slots = (0 until Multi.MAX).map { Multi.slot(count, it) }
            assertEquals(count, slots.count { it != null })
            val shown = slots.filterNotNull()
            for (s in shown) {
                assertTrue(s.left >= 0f && s.top >= 0f && s.right <= 1.0001f && s.bottom <= 1.0001f)
                assertTrue("a place $count-up is not the screen's shape", abs((s.right - s.left) - (s.bottom - s.top)) < 0.001f)
            }
            for (a in shown) for (b in shown) if (a !== b) {
                val apart = a.right <= b.left + 0.001f || b.right <= a.left + 0.001f || a.bottom <= b.top + 0.001f || b.bottom <= a.top + 0.001f
                assertTrue("two places overlap $count-up", apart)
            }
        }
        // Made full size, one screen has everything and the others have no place.
        assertEquals(1f, Multi.slot(4, 2, expanded = 2)!!.right - Multi.slot(4, 2, expanded = 2)!!.left)
        assertNull(Multi.slot(4, 0, expanded = 2))
    }

    @Test
    fun a_stream_the_provider_cut_off_for_the_limit_is_told_from_one_that_just_dropped() {
        assertTrue(Multi.cutOffByLimit(limit = 1, open = 2, cutAfterOtherMs = 3_000))
        assertTrue(Multi.cutOffByLimit(limit = 2, open = 3, cutAfterOtherMs = 3_000))
        assertFalse("within the limit", Multi.cutOffByLimit(limit = 2, open = 2, cutAfterOtherMs = 3_000))
        assertFalse("the provider gave no limit", Multi.cutOffByLimit(limit = 0, open = 4, cutAfterOtherMs = 3_000))
        assertFalse("nothing else was opened lately", Multi.cutOffByLimit(limit = 1, open = 2, cutAfterOtherMs = 120_000))
        assertFalse("nothing else is open", Multi.cutOffByLimit(limit = 1, open = 1, cutAfterOtherMs = Long.MAX_VALUE))
        assertFalse("it stopped well before the other screen opened", Multi.cutOffByLimit(limit = 1, open = 2, cutAfterOtherMs = -8_000))
    }

    // ------------------------------------------------------------------ the screen itself
    @Test
    fun channels_are_put_on_screens_heard_one_at_a_time_and_remembered() {
        signedIn()
        val controller = Robolectric.buildActivity(MultiActivity::class.java).setup()
        val a = controller.get()
        val grid = a.findViewById<ScreenGrid>(R.id.grid)
        fun screen(i: Int) = grid.getChildAt(i)
        fun name(i: Int) = screen(i).findViewById<TextView>(R.id.name).text.toString()
        fun player(i: Int) = screen(i).findViewById<PlayerView>(R.id.picture).player
        fun note() = a.findViewById<TextView>(R.id.note).takeIf { it.visibility == View.VISIBLE }?.text?.toString()
        assertEquals(4, grid.childCount)
        assertTrue((0..3).all { screen(it).visibility == View.VISIBLE && screen(it).findViewById<View>(R.id.empty).visibility == View.VISIBLE })

        /** Opens the picker on a screen, goes into a category and chooses a row. */
        fun choose(on: Int, category: Int, row: Int) {
            screen(on).performClick()
            val picker = ShadowDialog.getLatestDialog()
            val list = picker.findViewById<VerticalGridView>(R.id.list)
            // All channels, News, Sports: the category with nothing in it is left out.
            waitFor("categories") { dialogTitle() == "Screen ${on + 1}" && list.adapter!!.itemCount == 3 && list.findViewHolderForAdapterPosition(2) != null }
            assertEquals("All channels", label(list.findViewHolderForAdapterPosition(0)!!.itemView))
            list.findViewHolderForAdapterPosition(category)!!.itemView.performClick()
            waitFor("channels") { dialogTitle() != "Screen ${on + 1}" && list.findViewHolderForAdapterPosition(row) != null }
            list.findViewHolderForAdapterPosition(row)!!.itemView.performClick()
            assertFalse(picker.isShowing)
        }

        choose(on = 0, category = 2, row = 0)       // Sports: the even channels
        assertEquals("Channel 2 HD", name(0))
        assertEquals(View.GONE, screen(0).findViewById<View>(R.id.empty).visibility)
        assertNotNull(player(0))
        waitFor("the stream to be asked for", 15000) { asked("/live/demo/demo/1002.ts") }
        assertEquals(listOf(1002, 0, 0, 0), app.repo.multiChannels)

        // The same channel on a second screen would spend two streams on one picture.
        choose(on = 1, category = 2, row = 0)
        assertEquals("Channel 2 HD is already on screen 1", note())
        assertNull(player(1))
        choose(on = 1, category = 1, row = 0)       // News
        assertEquals("Channel 1 SD", name(1))
        assertEquals(listOf(1002, 1001, 0, 0), app.repo.multiChannels)

        // The sound goes with the highlight.
        screen(1).requestFocus()
        assertEquals(1f, player(1)!!.volume)
        assertEquals(0f, player(0)!!.volume)
        assertEquals(View.VISIBLE, screen(1).findViewById<View>(R.id.sound).visibility)
        assertEquals(View.GONE, screen(0).findViewById<View>(R.id.sound).visibility)
        screen(0).requestFocus()
        assertEquals(1f, player(0)!!.volume)
        assertEquals(0f, player(1)!!.volume)

        // OK makes it full size; the others keep their streams out of sight; BACK brings them back.
        screen(0).performClick()
        assertEquals(0, grid.expanded)
        assertEquals(View.GONE, screen(1).visibility)
        assertNotNull(player(1))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        assertEquals(-1, grid.expanded)
        assertEquals(View.VISIBLE, screen(1).visibility)
        assertFalse(a.isFinishing)

        // MENU: what can be done with this screen, and how many there are.
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU))
        waitFor("options") { dialogTitle() == "Channel 2 HD" }
        assertEquals(
            listOf("Full screen", "Change channel", "Close this screen", "Video decoder  ·  Hardware", "Screens  ·  Four"),
            dialogOptions().map { label(it) },
        )
        dialogOptions().last().performClick()
        waitFor("screens") { dialogTitle() == "Screens" }
        assertEquals(listOf("Two", "Three", "Four"), dialogOptions().map { label(it) })
        dialogOptions()[0].performClick()
        assertEquals(2, grid.count)
        assertEquals(2, app.repo.multiCount)
        assertEquals(listOf(View.VISIBLE, View.VISIBLE, View.GONE, View.GONE), (0..3).map { screen(it).visibility })

        // Close this screen.
        screen(1).performLongClick()
        waitFor("options for the other") { dialogTitle() == "Channel 1 SD" }
        dialogOptions()[2].performClick()
        assertNull(player(1))
        assertEquals(View.VISIBLE, screen(1).findViewById<View>(R.id.empty).visibility)
        assertEquals(listOf(1002, 0, 0, 0), app.repo.multiChannels)

        // Leaving hands every stream back; coming back finds the screens as they were left.
        controller.pause().stop()
        assertNull(player(0))
        controller.destroy()
        val again = Robolectric.buildActivity(MultiActivity::class.java).setup()
        val grid2 = again.get().findViewById<ScreenGrid>(R.id.grid)
        assertEquals(2, grid2.count)
        assertEquals("Channel 2 HD", grid2.getChildAt(0).findViewById<TextView>(R.id.name).text.toString())
        waitFor("the stream to be opened again") { grid2.getChildAt(0).findViewById<PlayerView>(R.id.picture).player != null }
        again.pause().stop().destroy()
    }

    @Test
    fun over_the_providers_limit_a_refused_screen_says_so_and_stops_asking() {
        signedIn()
        assertEquals(2, app.repo.account!!.maxConnections)      // what the fake panel allows
        app.repo.multiChannels = listOf(1001, 1002, 1003, 0)
        val controller = Robolectric.buildActivity(MultiActivity::class.java).setup()
        val a = controller.get()
        val grid = a.findViewById<ScreenGrid>(R.id.grid)
        fun status(i: Int) = grid.getChildAt(i).findViewById<TextView>(R.id.status).text.toString()
        assertTrue(a.findViewById<TextView>(R.id.note).text.contains("This account may open 2 streams at a time."))
        // The fake panel refuses every stream. With three wanted and two allowed, the first screen to
        // be refused in both formats names the limit and gives up instead of taking turns with the others.
        waitFor("the limit to be named", 30000) { (0..2).any { status(it).contains("This account may open 2 streams at a time.") } }
        val stopped = (0..2).first { status(it).contains("may open 2 streams") }
        assertTrue(status(stopped).startsWith("The provider refused this stream (error 404)."))
        assertTrue(status(stopped).endsWith("OK to try again"))
        assertTrue(asked("/live/demo/demo/${1001 + stopped}.ts") && asked("/live/demo/demo/${1001 + stopped}.m3u8"))
        val before = synchronized(panel.paths) { panel.paths.count { it.contains("/${1001 + stopped}.") } }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(20))
        assertEquals("a stopped screen asks for nothing more", before, synchronized(panel.paths) { panel.paths.count { it.contains("/${1001 + stopped}.") } })
        controller.pause().stop().destroy()
    }

    @Test
    fun a_channel_locked_away_since_is_not_brought_back() {
        signedIn()
        app.repo.multiChannels = listOf(1001, 1002, 0, 0)
        app.repo.db.setLocked(Kind.LIVE, "1", true)      // News, where channel 1001 is
        app.repo.setPin("4321")
        val controller = Robolectric.buildActivity(MultiActivity::class.java).setup()
        val grid = controller.get().findViewById<ScreenGrid>(R.id.grid)
        assertEquals("", grid.getChildAt(0).findViewById<TextView>(R.id.name).text.toString())
        assertEquals("Channel 2 HD", grid.getChildAt(1).findViewById<TextView>(R.id.name).text.toString())
        controller.pause().stop().destroy()
    }

    @Test
    fun home_and_the_player_both_lead_to_multi_screen() {
        signedIn()
        val home = Robolectric.buildActivity(HomeActivity::class.java).setup().get()
        home.findViewById<View>(R.id.multi).performClick()
        assertEquals(MultiActivity::class.java.name, shadowOf(app).nextStartedActivity.component!!.className)

        val base = "http://127.0.0.1:${panel.server.port}"
        Playlist.set(3, 0) { i -> PlayEntry("l$i", "Channel $i", "", "$base/live/demo/demo/${1001 + i}.ts", "", true, 1001 + i, i + 1) }
        val controller = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        val player = controller.get()
        player.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU))
        player.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU))
        waitFor("options") { dialogTitle() == "Playback options" }
        dialogOptions().first { label(it) == "Multi-screen" }.performClick()
        val started = shadowOf(app).nextStartedActivity
        assertEquals(MultiActivity::class.java.name, started.component!!.className)
        // Its own stream is closed first, so the account never holds one more than is on screen.
        assertNull(player.findViewById<PlayerView>(R.id.player).player)

        // What was being watched is on a screen when multi-screen opens.
        val multi = Robolectric.buildActivity(MultiActivity::class.java, started).setup()
        val grid = multi.get().findViewById<ScreenGrid>(R.id.grid)
        assertEquals("Channel 1 SD", grid.getChildAt(0).findViewById<TextView>(R.id.name).text.toString())
        assertEquals(1001, app.repo.multiChannels[0])
        multi.pause().stop().destroy()
        controller.pause().stop().destroy()
    }

    // ------------------------------------------------------------------ text fields
    @Test
    fun sign_in_fields_tell_the_keyboard_what_they_are_for() {
        val login = Robolectric.buildActivity(LoginActivity::class.java).setup().get()
        val fields = listOf(R.id.url to "Server address, e.g. http://example.com:8080", R.id.user to "Username", R.id.pass to "Password")
        for ((id, name) in fields) {
            val field = login.findViewById<EditText>(id)
            // A keyboard that leaves the screen visible is asked not to cover it with a text area.
            TextField.coversScreen = false
            var info = EditorInfo()
            field.onCreateInputConnection(info)
            assertEquals(name, info.hintText.toString())
            assertEquals(name, info.label.toString())
            assertTrue(info.imeOptions and EditorInfo.IME_FLAG_NO_EXTRACT_UI != 0)
            // Fire TV's keyboard covers everything: its own text area, with the field's name, must stay.
            TextField.coversScreen = true
            info = EditorInfo()
            field.onCreateInputConnection(info)
            assertEquals(name, info.hintText.toString())
            assertEquals(0, info.imeOptions and (EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN))
        }
        // The action keys are untouched: Next between the fields, Done on the last.
        val last = EditorInfo()
        login.findViewById<EditText>(R.id.pass).onCreateInputConnection(last)
        assertEquals(EditorInfo.IME_ACTION_DONE, last.imeOptions and EditorInfo.IME_MASK_ACTION)
    }

    // ------------------------------------------------------------------ voice
    @Test
    fun search_boxes_are_plain_text_so_the_keyboard_will_take_dictation() {
        signedIn()
        fun kind(field: EditText): Int {
            val info = EditorInfo()
            field.onCreateInputConnection(info)
            return info.inputType
        }
        fun isPassword(type: Int) = type and android.text.InputType.TYPE_MASK_VARIATION in setOf(
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD, android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )
        val search = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        assertFalse(isPassword(kind(search.findViewById(R.id.search))))
        val browse = Robolectric.buildActivity(BrowseActivity::class.java, Intent(app, BrowseActivity::class.java)).setup().get()
        assertFalse(isPassword(kind(browse.findViewById(R.id.search))))
        val multi = Robolectric.buildActivity(MultiActivity::class.java).setup()
        multi.get().findViewById<ScreenGrid>(R.id.grid).getChildAt(0).performClick()
        assertFalse(isPassword(kind(ShadowDialog.getLatestDialog().findViewById(R.id.search))))
        multi.pause().stop().destroy()
        // The sign-in fields stay as they were: nobody dictates a password.
        val login = Robolectric.buildActivity(LoginActivity::class.java).setup().get()
        assertTrue(isPassword(kind(login.findViewById(R.id.pass))))
    }

    @Test
    fun search_takes_what_was_said_where_the_device_can_listen() {
        signedIn()
        // No speech screen on the device: no button, and on Fire TV a pointer to the keyboard's own dictation.
        TextField.coversScreen = true
        val without = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        assertEquals(View.GONE, without.findViewById<View>(R.id.voice).visibility)
        assertTrue(without.findViewById<TextView>(R.id.status).text.contains("hold the microphone button"))
        TextField.coversScreen = false

        val listener = ComponentName("com.example.speech", "com.example.speech.Listen")
        shadowOf(app.packageManager).addActivityIfNotPresent(listener)
        shadowOf(app.packageManager).addIntentFilterForActivity(
            listener, IntentFilter(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply { addCategory(Intent.CATEGORY_DEFAULT) }
        )
        val a = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        val voice = a.findViewById<View>(R.id.voice)
        assertEquals(View.VISIBLE, voice.visibility)
        assertTrue(a.findViewById<TextView>(R.id.status).text.contains("choose Speak"))
        voice.performClick()
        val asked = shadowOf(a).nextStartedActivityForResult
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, asked.intent.action)
        shadowOf(a).receiveResult(asked.intent, android.app.Activity.RESULT_OK, Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("channel 4", "channel for")))
        assertEquals("channel 4", a.findViewById<EditText>(R.id.search).text.toString())
        val row = a.findViewById<HorizontalGridView>(R.id.liveRow)
        waitFor("what was said to be searched for") { row.visibility == View.VISIBLE && row.adapter!!.itemCount == 14 }
    }
}
