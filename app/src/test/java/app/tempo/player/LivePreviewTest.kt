package app.tempo.player

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.leanback.widget.VerticalGridView
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.tempo.player.data.Kind
import app.tempo.player.data.PlayEntry
import app.tempo.player.ui.BrowseActivity
import app.tempo.player.ui.MultiActivity
import app.tempo.player.ui.PlayerActivity
import app.tempo.player.ui.ScreenGrid
import app.tempo.player.ui.Playlist
import app.tempo.player.ui.Preview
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
import java.time.Duration

/** The small picture beside the Live TV list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class LivePreviewTest {
    private lateinit var panel: FakePanel
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        panel = FakePanel(channels = 50)
        Playlist.forgetWatched()
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)     // a remote, not a finger
    }

    @After
    fun tearDown() {
        panel.server.shutdown()
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun waitFor(what: String, timeoutMs: Long = 8000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            idle(20)
            if (condition()) return
            Thread.sleep(15)
        }
        throw AssertionError("timed out waiting for: $what")
    }

    private fun signedIn() = runBlocking {
        app.repo.login(panel.url, "demo", "demo")
        app.repo.sync()
    }

    private fun asked(path: String) = synchronized(panel.paths) { panel.paths.count { it == path } }
    private fun streamsAsked() = synchronized(panel.paths) { panel.paths.count { it.startsWith("/live/") } }

    private fun live() = Robolectric.buildActivity(BrowseActivity::class.java, Intent(app, BrowseActivity::class.java).putExtra(BrowseActivity.KIND, Kind.LIVE)).setup()

    @Test
    fun the_highlighted_channel_plays_beside_the_list_one_stream_at_a_time() {
        signedIn()
        val controller = live()
        val a = controller.get()
        val items = a.findViewById<VerticalGridView>(R.id.items)
        val view = a.findViewById<PlayerView>(R.id.preview)
        fun name() = a.findViewById<TextView>(R.id.previewName).text.toString()
        fun status() = a.findViewById<TextView>(R.id.previewStatus).let { if (it.visibility == View.VISIBLE) it.text.toString() else "" }
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.previewColumn).visibility)
        waitFor("the first category") { items.adapter!!.itemCount == 25 && items.findViewHolderForAdapterPosition(1) != null }

        // The highlight starts in the categories: nothing is previewed and no stream is asked for.
        idle(3 * Preview.WAIT_MS)
        assertEquals("", name())
        assertEquals("Stay on a channel to see it here", status())
        assertEquals(0, streamsAsked())

        // Into the list. The stream is not asked for until the highlight has rested there.
        assertTrue(items.requestFocus())
        assertEquals("Channel 1 SD", name())
        idle(Preview.WAIT_MS / 2)
        assertEquals(0, streamsAsked())
        waitFor("the stream of the highlighted channel", 15000) { asked("/live/demo/demo/1001.ts") == 1 }
        assertNotNull(view.player)

        // Passing over a row opens nothing; the row the highlight stops on is opened once the last is closed.
        items.selectedPosition = 1
        waitFor("the highlight to move") { name() == "Channel 3 SD" }
        assertEquals(androidx.media3.common.Player.STATE_IDLE, view.player!!.playbackState)
        items.selectedPosition = 2
        waitFor("the highlight to move again") { name() == "Channel 5 SD" }
        waitFor("the stream of the row it stopped on", 15000) { asked("/live/demo/demo/1005.ts") == 1 }
        assertEquals("a row that was only passed is never asked for", 0, asked("/live/demo/demo/1003.ts"))

        // The fake panel refuses every stream: the other format is tried once and then the channel is left alone.
        waitFor("the preview to give up", 20000) { status() == "No preview for this channel" }
        assertEquals(1, asked("/live/demo/demo/1005.m3u8"))
        val before = streamsAsked()
        idle(20_000)
        assertEquals("a channel with no preview is not asked for again", before, streamsAsked())

        // Leaving the list ends the preview.
        a.findViewById<View>(R.id.categories).requestFocus()
        assertEquals("", name())

        // Opening anything else hands the stream and the decoder back first.
        assertTrue(items.requestFocus())
        controller.pause()
        assertNull(view.player)
        controller.stop().destroy()
    }

    @Test
    fun a_player_that_is_closing_hands_its_stream_back_before_the_list_returns() {
        signedIn()
        val base = "http://127.0.0.1:${panel.server.port}"
        Playlist.set(1, 0) { i -> PlayEntry("l$i", "Channel $i", "", "$base/live/demo/demo/1001.ts", "", true, 1001, 1) }
        val player = Robolectric.buildActivity(PlayerActivity::class.java).setup()
        val view = player.get().findViewById<PlayerView>(R.id.player)
        assertNotNull(view.player)
        // Only covered by another screen, it keeps playing until it is stopped.
        player.pause()
        assertNotNull(view.player)
        player.resume()
        player.get().finish()
        player.pause()
        assertNull("the stream is still held after BACK", view.player)
        player.stop().destroy()

        app.repo.multiChannels = listOf(1001, 1002, 0, 0)
        val multi = Robolectric.buildActivity(MultiActivity::class.java).setup()
        val screen = multi.get().findViewById<ScreenGrid>(R.id.grid).getChildAt(0).findViewById<PlayerView>(R.id.picture)
        waitFor("the first screen to open") { screen.player != null }
        multi.get().finish()
        multi.pause()
        assertNull("multi-screen still holds a stream after BACK", screen.player)
        multi.stop().destroy()
    }

    @Test
    fun the_preview_can_be_turned_off_and_is_not_shown_for_movies() {
        signedIn()
        app.repo.livePreview = false
        var controller = live()
        var a = controller.get()
        val items = a.findViewById<VerticalGridView>(R.id.items)
        waitFor("the first category") { items.adapter!!.itemCount == 25 && items.findViewHolderForAdapterPosition(0) != null }
        assertEquals(View.GONE, a.findViewById<View>(R.id.previewColumn).visibility)
        assertTrue(items.requestFocus())
        idle(4 * Preview.WAIT_MS)
        assertEquals(0, streamsAsked())
        assertNull(a.findViewById<PlayerView>(R.id.preview).player)
        controller.pause().stop().destroy()

        app.repo.livePreview = true
        controller = Robolectric.buildActivity(BrowseActivity::class.java, Intent(app, BrowseActivity::class.java).putExtra(BrowseActivity.KIND, Kind.MOVIE)).setup()
        a = controller.get()
        assertEquals(View.GONE, a.findViewById<View>(R.id.previewColumn).visibility)
        controller.pause().stop().destroy()
    }
}
