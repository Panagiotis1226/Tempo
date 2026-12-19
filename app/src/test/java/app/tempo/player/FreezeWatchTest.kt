package app.tempo.player

import app.tempo.player.ui.FreezeWatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The player looks every two seconds; each call here is one look: the clock, then pictures drawn so far. */
class FreezeWatchTest {
    @Test
    fun a_moving_picture_is_never_called_frozen() {
        val w = FreezeWatch()
        var frames = 0
        for (i in 0..60) {
            assertFalse(w.check(i * 2_000L, frames))
            frames += 50
        }
    }

    @Test
    fun sound_running_on_under_a_stopped_picture_is_noticed_on_the_third_look() {
        val w = FreezeWatch()
        assertFalse(w.check(0, 0))
        assertFalse(w.check(2_000, 50))
        assertFalse(w.check(4_000, 100))
        assertFalse(w.check(6_000, 100))
        assertFalse(w.check(8_000, 100))
        assertTrue(w.check(10_000, 100))
        // Said once; it has to stay frozen as long again to be said a second time.
        assertFalse(w.check(12_000, 100))
        assertFalse(w.check(14_000, 100))
        assertTrue(w.check(16_000, 100))
    }

    @Test
    fun a_picture_that_never_appears_counts_too() {
        val w = FreezeWatch()
        val said = (0..4).map { w.check(it * 2_000L, 0) }
        assertEquals(listOf(false, false, false, true, false), said)
    }

    @Test
    fun buffering_pausing_and_a_short_hiccup_are_not_freezes() {
        val w = FreezeWatch()
        w.check(0, 0)
        w.check(2_000, 50)
        // The clock is not moving either: the stream is waiting for data, which the player already shows.
        repeat(10) { assertFalse(w.check(2_000, 50)) }
        // Two still looks, then the picture carries on.
        assertFalse(w.check(4_000, 50))
        assertFalse(w.check(6_000, 50))
        assertFalse(w.check(8_000, 90))
        assertFalse(w.check(10_000, 90))
        assertFalse(w.check(12_000, 90))
        w.reset()                              // paused
        repeat(5) { assertFalse(w.check(12_000 + it * 2_000L, 90 + it * 50)) }
    }

    @Test
    fun a_radio_channel_with_a_still_image_is_left_alone() {
        val w = FreezeWatch()
        var frames = 1
        for (i in 0..120) {
            assertFalse(w.check(i * 2_000L, frames))
            if (i % 10 == 9) frames++            // a new slide now and then
        }
    }

    @Test
    fun a_new_decoder_starting_its_count_again_is_not_a_freeze() {
        val w = FreezeWatch()
        w.check(0, 0)
        w.check(2_000, 500)
        assertFalse(w.check(4_000, 0))
        assertFalse(w.check(6_000, 50))
        assertFalse(w.check(8_000, 100))
    }
}
