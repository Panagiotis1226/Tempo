package app.tempo.player

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.media3.effect.LanczosResample
import androidx.test.core.app.ApplicationProvider
import app.tempo.player.data.PlayEntry
import app.tempo.player.ui.Enhance
import app.tempo.player.ui.PlayerActivity
import app.tempo.player.ui.Playlist
import app.tempo.player.ui.Sharpen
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
import java.time.Duration

/** Picture enhancement: what is decided for which picture, and when it is given up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class EnhanceTest {
    private lateinit var panel: FakePanel
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        panel = FakePanel(channels = 50)
        Playlist.forgetWatched()
        Enhance.ceiling = Enhance.UPSCALE
    }

    @After
    fun tearDown() {
        panel.server.shutdown()
    }

    @Test
    fun it_is_off_until_it_is_asked_for() {
        runBlocking { app.repo.login(panel.url, "demo", "demo") }
        assertEquals(Enhance.OFF, app.repo.enhance)
        assertNull(Enhance.plan(Enhance.OFF, 1280, 720, 1920, 1080))
        assertTrue(Enhance.effects(null).isEmpty())
        app.repo.enhance = 7
        assertEquals("a value from nowhere is not kept", Enhance.UPSCALE, app.repo.enhance)
    }

    @Test
    fun small_pictures_are_enlarged_and_sharpened_and_full_hd_is_left_alone() {
        // 720p on a full HD screen: the case it is for.
        assertEquals(Enhance.Plan(1920, 1080, 0.8f), Enhance.plan(Enhance.UPSCALE, 1280, 720, 1920, 1080))
        assertEquals(Enhance.Plan(1920, 1080, 0.8f), Enhance.plan(Enhance.UPSCALE, 720, 576, 1920, 1080))
        // A 4K screen is not drawn above full HD.
        assertEquals(Enhance.Plan(1920, 1080, 0.8f), Enhance.plan(Enhance.UPSCALE, 1280, 720, 3840, 2160))
        // Sharpen alone never enlarges.
        assertEquals(Enhance.Plan(0, 0, 0.6f), Enhance.plan(Enhance.SHARPEN, 1280, 720, 1920, 1080))
        // Nothing to enlarge to: a 720p screen, or a size not known yet.
        assertEquals(Enhance.Plan(0, 0, 0.6f), Enhance.plan(Enhance.UPSCALE, 1280, 720, 1280, 720))
        assertEquals(Enhance.Plan(0, 0, 0.6f), Enhance.plan(Enhance.UPSCALE, 1280, 720, 0, 0))
        // Full HD and above, in either direction, and a stream whose size is not known.
        assertNull(Enhance.plan(Enhance.UPSCALE, 1920, 1080, 1920, 1080))
        assertNull(Enhance.plan(Enhance.SHARPEN, 1920, 1080, 1920, 1080))
        assertNull(Enhance.plan(Enhance.UPSCALE, 3840, 2160, 1920, 1080))
        assertNull(Enhance.plan(Enhance.UPSCALE, 1920, 800, 1920, 1080))
        assertNull(Enhance.plan(Enhance.UPSCALE, 0, 0, 1920, 1080))

        // Stretch: the picture is told to fill the screen, since it no longer does by itself.
        val wide = Enhance.plan(Enhance.UPSCALE, 720, 540, 1920, 1080, stretch = true)
        assertEquals(Enhance.Plan(1920, 1080, 0.8f, 1920, 1080), wide)
        assertTrue(Enhance.effects(wide).last() is androidx.media3.effect.Presentation)
        assertEquals(Enhance.Plan(0, 0, 0.6f, 1920, 1080), Enhance.plan(Enhance.SHARPEN, 720, 540, 1920, 1080, stretch = true))
        assertNull(Enhance.plan(Enhance.UPSCALE, 1920, 1080, 1920, 1080, stretch = true))

        val both = Enhance.effects(Enhance.plan(Enhance.UPSCALE, 1280, 720, 1920, 1080))
        assertEquals(2, both.size)
        assertTrue("enlarged first", both[0] is LanczosResample)
        assertEquals(0.8f, (both[1] as Sharpen).sharpness)
        val one = Enhance.effects(Enhance.plan(Enhance.SHARPEN, 1280, 720, 1920, 1080))
        assertEquals(0.6f, (one.single() as Sharpen).sharpness)

        assertEquals("Enlarged to fit 1920×1080, then sharpened", Enhance.describe(Enhance.UPSCALE, both.let { Enhance.plan(Enhance.UPSCALE, 1280, 720, 1920, 1080) }))
        assertEquals("On, not needed for this picture", Enhance.describe(Enhance.UPSCALE, null))
    }

    @Test
    fun a_device_that_cannot_keep_up_is_asked_for_less() {
        assertEquals(Enhance.UPSCALE, Enhance.mode(Enhance.UPSCALE))
        Enhance.ceiling = Enhance.SHARPEN          // enlarging made it drop pictures
        assertEquals(Enhance.SHARPEN, Enhance.mode(Enhance.UPSCALE))
        assertEquals(Enhance.SHARPEN, Enhance.mode(Enhance.SHARPEN))
        assertEquals(Enhance.OFF, Enhance.mode(Enhance.OFF))
        Enhance.ceiling = Enhance.OFF              // so did sharpening
        assertEquals(Enhance.OFF, Enhance.mode(Enhance.UPSCALE))
        Enhance.ceiling = Enhance.UPSCALE
    }

    @Test
    fun a_picture_it_is_not_for_is_remembered() {
        assertFalse(Enhance.isLeftAlone("l-test-1"))
        Enhance.leaveAlone("l-test-1")
        assertTrue(Enhance.isLeftAlone("l-test-1"))
        assertFalse(Enhance.isLeftAlone("l-test-2"))
    }

    @Test
    fun it_gives_up_when_pictures_are_dropped_but_not_over_a_few() {
        assertFalse("nothing dropped", Enhance.tooSlow(500, 0))
        assertFalse("a few as a stream starts", Enhance.tooSlow(240, 8))
        assertFalse("under one in eight", Enhance.tooSlow(450, 40))
        assertTrue("one in five", Enhance.tooSlow(200, 50))
        assertTrue("hardly anything shown", Enhance.tooSlow(10, 120))
        assertFalse("a short window proves nothing", Enhance.tooSlow(5, 9))
        // One slow stretch can be the device busy with something else.
        assertFalse("once is not enough", Enhance.givesUp(200, 50, slowBefore = false))
        assertTrue("twice in a row is", Enhance.givesUp(200, 50, slowBefore = true))
        assertTrue("more dropped than shown is, at once", Enhance.givesUp(10, 120, slowBefore = false))
        assertFalse("a good stretch after a slow one", Enhance.givesUp(450, 40, slowBefore = true))
    }

    @Test
    fun the_player_offers_it_and_opens_with_it_on() {
        runBlocking {
            app.repo.login(panel.url, "demo", "demo")
            app.repo.sync()
        }
        app.repo.enhance = Enhance.UPSCALE
        val base = panel.url
        Playlist.set(3, 0) { i -> PlayEntry("l$i", "Channel $i", "", "$base/live/demo/demo/${1001 + i}.ts", "", true, 1001 + i, i + 1) }
        val a = Robolectric.buildActivity(PlayerActivity::class.java, Intent(app, PlayerActivity::class.java)).setup().get()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))

        fun options(): List<String> {
            val box = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options)
            return (0 until box.childCount).map { box.getChildAt(it).findViewById<TextView>(R.id.name).text.toString() }
        }
        fun choose(label: String) {
            val box = ShadowDialog.getLatestDialog().findViewById<android.view.ViewGroup>(R.id.options)
            box.getChildAt(options().indexOf(label)).performClick()
        }
        a.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MENU))
        a.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MENU))
        assertTrue(options().toString(), "Enhancement (beta)  ·  Upscale" in options())
        choose("Enhancement (beta)  ·  Upscale")
        assertEquals(listOf("Off", "Sharpen", "Upscale and sharpen"), options())
        choose("Off")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals(Enhance.OFF, app.repo.enhance)
        assertFalse(a.isFinishing)

        // Stepped down by a device that dropped pictures: the menu says so, and choosing again undoes it.
        app.repo.enhance = Enhance.UPSCALE
        Enhance.ceiling = Enhance.SHARPEN
        a.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MENU))
        a.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MENU))
        assertTrue(options().toString(), "Enhancement (beta)  ·  Sharpen only" in options())
        choose("Enhancement (beta)  ·  Sharpen only")
        choose("Upscale and sharpen")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals(Enhance.UPSCALE, Enhance.ceiling)
        assertEquals(Enhance.UPSCALE, app.repo.enhance)
    }
}
