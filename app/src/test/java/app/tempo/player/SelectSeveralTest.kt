package app.tempo.player

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.leanback.widget.VerticalGridView
import androidx.test.core.app.ApplicationProvider
import app.tempo.player.data.Kind
import app.tempo.player.ui.BrowseActivity
import app.tempo.player.ui.Playlist
import app.tempo.player.ui.SettingsActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowToast
import java.time.Duration

/** Ticking several channels or titles to change their favourite state together, and Settings in sections. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class SelectSeveralTest {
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
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            if (condition()) return
            Thread.sleep(15)
        }
        throw AssertionError("timed out waiting for: $what")
    }

    private fun signedIn() = runBlocking {
        app.repo.login(panel.url, "demo", "demo")
        app.repo.sync()
        app.repo.livePreview = false
    }

    private fun browse(kind: Int) =
        Robolectric.buildActivity(BrowseActivity::class.java, Intent(app, BrowseActivity::class.java).putExtra(BrowseActivity.KIND, kind)).setup().get()

    private fun dialogTitle() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.findViewById<TextView>(R.id.title)?.text?.toString()
    private fun options() = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options).let { box ->
        (0 until box.childCount).map { box.getChildAt(it).findViewById<TextView>(R.id.name).text.toString() }
    }
    private fun choose(label: String) {
        val box = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options)
        val at = options().indexOf(label)
        assertTrue("no option called $label in ${options()}", at >= 0)
        box.getChildAt(at).performClick()
    }

    /** What one list screen needs to be driven: its rows, their ticks and the selection bar. */
    private inner class Screen(val a: BrowseActivity) {
        val cats: VerticalGridView = a.findViewById(R.id.categories)
        val items: VerticalGridView = a.findViewById(R.id.items)
        fun row(i: Int): View {
            waitFor("row $i") { items.findViewHolderForAdapterPosition(i) != null }
            return items.findViewHolderForAdapterPosition(i)!!.itemView
        }
        fun ticked(i: Int) = row(i).findViewById<View>(R.id.tick).let { it.visibility == View.VISIBLE && it.isSelected }
        fun starred(i: Int) = row(i).findViewById<View>(R.id.star).visibility == View.VISIBLE
        fun selecting() = a.findViewById<View>(R.id.pickBar).visibility == View.VISIBLE
        fun count() = a.findViewById<TextView>(R.id.pickCount).text.toString()
        fun favourites(): String {
            waitFor("favourites row") { cats.findViewHolderForAdapterPosition(0) != null }
            return cats.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<TextView>(R.id.count).text.toString()
        }
        fun back() {
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        }
    }

    @Test
    fun several_channels_are_added_to_favourites_together_and_removed_together() {
        signedIn()
        val s = Screen(browse(Kind.LIVE))
        waitFor("the first category") { s.items.adapter!!.itemCount == 25 }
        assertFalse(s.selecting())

        // Hold OK keeps its menu; selecting is one more line in it, straight after the favourite.
        s.row(0).performLongClick()
        assertEquals("Channel 1 SD", dialogTitle())
        assertEquals(listOf("Add to favourites", "Select several"), options().take(2))
        choose("Select several")
        assertTrue(s.selecting())
        assertEquals("1 selected", s.count())
        assertTrue("the row it was started on is ticked", s.ticked(0))
        assertFalse(s.ticked(1))

        // OK now ticks and unticks instead of opening the channel.
        s.row(1).performClick()
        s.row(2).performClick()
        assertEquals("3 selected", s.count())
        s.row(1).performClick()
        assertEquals("2 selected", s.count())
        assertFalse(s.ticked(1))
        assertNull("no channel was opened", shadowOf(app).nextStartedActivity)

        // Hold OK while selecting: what to do with them. None is a favourite, so there is nothing to remove.
        s.row(0).performLongClick()
        assertEquals("2 selected", dialogTitle())
        assertEquals(listOf("Add 2 to favourites", "Select all in this list", "Untick all", "Stop selecting"), options())
        choose("Add 2 to favourites")
        waitFor("both saved") { app.repo.db.favCount(Kind.LIVE) == 2 }
        waitFor("selecting to end") { !s.selecting() }
        assertEquals(setOf(1001, 1005), app.repo.db.items(Kind.LIVE, null, true, null).map { it.id }.toSet())
        assertEquals("2 added to favourites", ShadowToast.getTextOfLatestToast())
        assertTrue(s.starred(0)); assertFalse(s.starred(1)); assertTrue(s.starred(2))
        assertEquals("2", s.favourites())
        assertEquals("the list stays where it was", 25, s.items.adapter!!.itemCount)

        // In Favourites: tick everything and take it all out again.
        s.cats.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        waitFor("the favourites") { s.items.adapter!!.itemCount == 2 }
        s.row(0).performLongClick()
        choose("Select several")
        s.row(0).performLongClick()
        assertEquals(listOf("Remove 1 from favourites", "Select all in this list", "Untick all", "Stop selecting"), options())
        choose("Select all in this list")
        waitFor("all ticked") { s.count() == "2 selected" }
        assertTrue(s.ticked(1))
        s.row(1).performLongClick()
        choose("Remove 2 from favourites")
        waitFor("none left") { app.repo.db.favCount(Kind.LIVE) == 0 && s.items.adapter!!.itemCount == 0 }
        assertFalse(s.selecting())
        assertEquals("0", s.favourites())
    }

    @Test
    fun back_or_another_list_ends_selecting_and_nothing_is_changed() {
        signedIn()
        val s = Screen(browse(Kind.LIVE))
        waitFor("the first category") { s.items.adapter!!.itemCount == 25 }
        s.row(0).performLongClick()
        choose("Select several")
        s.row(3).performClick()
        assertEquals("2 selected", s.count())

        s.back()
        assertFalse(s.selecting())
        assertFalse("the screen is still there", s.a.isFinishing)
        assertEquals(View.GONE, s.row(0).findViewById<View>(R.id.tick).visibility)
        // OK opens a channel again.
        s.row(0).performClick()
        assertEquals("Channel 1 SD", Playlist.current().title)

        // A selection belongs to its list: opening another category drops it.
        s.row(0).performLongClick()
        choose("Select several")
        assertTrue(s.selecting())
        s.cats.findViewHolderForAdapterPosition(4)!!.itemView.performClick()
        waitFor("the other category") { !s.selecting() }
        // A mixed selection offers both, and "Untick all" keeps selecting going.
        app.repo.db.setFav(Kind.LIVE, 1002, true)
        s.cats.findViewHolderForAdapterPosition(3)!!.itemView.performClick()       // All
        waitFor("every channel") { s.items.adapter!!.itemCount == 50 }
        s.row(0).performLongClick()
        choose("Select several")
        s.row(1).performClick()
        s.row(0).performLongClick()
        assertEquals(listOf("Add 2 to favourites", "Remove 2 from favourites"), options().take(2))
        choose("Untick all")
        assertTrue(s.selecting())
        assertEquals("0 selected", s.count())
        s.row(0).performLongClick()
        assertEquals("Nothing selected", dialogTitle())
        assertEquals(listOf("Select all in this list", "Stop selecting"), options())
        choose("Stop selecting")
        assertFalse(s.selecting())
        assertEquals(1, app.repo.db.favCount(Kind.LIVE))
    }

    @Test
    fun movies_and_series_can_be_selected_too() {
        signedIn()
        for (kind in listOf(Kind.MOVIE, Kind.SERIES)) {
            val s = Screen(browse(kind))
            waitFor("titles") { s.items.adapter!!.itemCount > 0 }
            s.row(0).performLongClick()
            choose("Select several")
            assertTrue(s.ticked(0))
            s.row(0).performLongClick()
            choose("Add 1 to favourites")
            waitFor("saved and shown") { app.repo.db.favCount(kind) == 1 && s.starred(0) }
        }
    }

    @Test
    fun settings_are_in_sections_short_enough_to_see_whole() {
        signedIn()
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val sections = a.findViewById<VerticalGridView>(R.id.sections)
        val list = a.findViewById<VerticalGridView>(R.id.list)
        fun names(grid: VerticalGridView): List<String> {
            waitFor("rows") { grid.adapter!!.itemCount == 0 || grid.findViewHolderForAdapterPosition(grid.adapter!!.itemCount - 1) != null }
            return (0 until grid.adapter!!.itemCount).map { grid.findViewHolderForAdapterPosition(it)!!.itemView.findViewById<TextView>(R.id.name).text.toString() }
        }
        val all = names(sections)
        assertEquals(listOf("Library", "Playback", "Picture and sound", "Guide", "Connection", "Parental control", "Storage", "Account"), all.take(8))

        // It opens on the first section, with only that section's settings listed.
        assertEquals("Library", a.findViewById<TextView>(R.id.sectionTitle).text.toString())
        assertEquals("Refresh Live TV", names(list).first())
        assertFalse("Buffer" in names(list))

        val seen = ArrayList<String>()
        for ((i, name) in all.withIndex()) {
            sections.findViewHolderForAdapterPosition(i)!!.itemView.performClick()
            assertEquals(name, a.findViewById<TextView>(R.id.sectionTitle).text.toString())
            val rows = names(list)
            assertTrue("$name is empty", rows.isNotEmpty())
            // Nine rows of 50dp fit under the heading on a 540dp screen: every row is laid out, none is scrolled away.
            assertTrue("$name has ${rows.size} settings", rows.size <= 9)
            assertTrue("$name is activated", sections.findViewHolderForAdapterPosition(i)!!.itemView.isActivated)
            seen += rows
        }
        assertEquals("no setting is listed twice", seen.size, seen.toSet().size)
        for (wanted in listOf("Refresh everything", "Hidden categories", "Channel preview", "Buffer", "Video decoder", "Picture enhancement (beta)", "Subtitles", "Clock", "User-Agent", "Set a PIN", "Clear cache", "Subscription", "Remove this user")) {
            assertTrue("$wanted is missing", wanted in seen)
        }

        // Back from a setting goes to the sections; Back from the sections leaves.
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        val b = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val bSections = b.findViewById<VerticalGridView>(R.id.sections)
        val bList = b.findViewById<VerticalGridView>(R.id.list)
        fun back() {
            b.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            b.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        }
        waitFor("sections") { bSections.findViewHolderForAdapterPosition(1) != null }
        assertTrue("the highlight starts in the sections", bSections.hasFocus())
        assertEquals("", b.findViewById<TextView>(R.id.helpTitle).text.toString())
        bSections.findViewHolderForAdapterPosition(1)!!.itemView.performClick()
        waitFor("into the settings") { bList.hasFocus() }
        assertEquals("the highlighted setting is explained", "Live stream format", b.findViewById<TextView>(R.id.helpTitle).text.toString())
        back()
        assertTrue(bSections.hasFocus())
        assertFalse(b.isFinishing)
        back()
        assertTrue(b.isFinishing)
    }
}
