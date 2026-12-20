package app.tempo.player.ui

import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.tempo.player.data.Item
import app.tempo.player.data.XtreamApi
import app.tempo.player.repo

/**
 * The small picture beside the channel list: the channel under the highlight, playing.
 *
 * A preview is a stream like any other, and the provider counts it. So there is never more than
 * one: the stream of the last channel is closed before the next is asked for, and nothing is
 * asked for until the highlight has rested on a channel for a moment, which keeps a scroll down
 * a long list from opening a stream for every row it passes.
 */
@OptIn(UnstableApi::class)
class Preview(
    private val activity: ComponentActivity,
    private val view: PlayerView,
    private val name: TextView,
    private val status: TextView,
) : Player.Listener {
    private val handler = Handler(Looper.getMainLooper())
    private val repo = activity.repo
    private var player: ExoPlayer? = null
    private var format = "ts"
    private var firstFormat = "ts"
    @Volatile
    private var playedOk = false
    private var tries = 0
    private val start = Runnable { open() }
    private val reopen = Runnable { load() }

    /** The channel being previewed or about to be, null when there is none. */
    var channel: Item? = null
        private set

    /** True between the stream being asked for and it being closed. */
    val open: Boolean get() = player?.let { it.playbackState != Player.STATE_IDLE } == true

    init {
        say(IDLE)
    }

    /** The channel under the highlight, or null when the highlight has left the list. */
    fun show(next: Item?) {
        if (next?.id == channel?.id) return        // still on it: leave it playing, or waiting, or failed
        handler.removeCallbacks(start)
        halt()
        channel = next
        name.text = next?.name ?: ""
        say(if (next == null) IDLE else null)
        if (next != null) handler.postDelayed(start, WAIT_MS)
    }

    /** Hands the stream and the video decoder back, for when another screen is about to need them. */
    fun close() {
        handler.removeCallbacksAndMessages(null)
        view.player = null
        player?.release()
        player = null
        channel = null
        name.text = ""
        say(IDLE)
    }

    private fun halt() {
        handler.removeCallbacks(reopen)
        player?.let {
            it.stop()
            it.clearMediaItems()
        }
    }

    private fun open() {
        val c = channel ?: return
        if (player == null) {
            player = Players.build(activity, repo.softwareVideo, FrameStats(), shared = true) { playedOk }.also {
                it.addListener(this)
                view.player = it
            }
        }
        playedOk = false
        tries = 0
        firstFormat = repo.formatFor(c.id)
        format = firstFormat
        load()
    }

    private fun load() {
        val c = channel ?: return
        val p = player ?: return
        val account = repo.account ?: return
        val item = MediaItem.Builder().setUri(XtreamApi.liveUrl(account, c.id, format))
        if (format == "m3u8") item.setMimeType(MimeTypes.APPLICATION_M3U8)
        p.setMediaItem(item.build())
        p.prepare()
        p.playWhenReady = true
    }

    private fun say(text: String?) {
        status.text = text ?: ""
        status.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    override fun onPlaybackStateChanged(state: Int) {
        when (state) {
            Player.STATE_READY -> if (!playedOk) {
                playedOk = true
                // The full-screen player then starts this channel in the format that worked here.
                channel?.let { repo.reportFormat(it.id, format, firstFormat) }
            }
            Player.STATE_ENDED -> failed()
            else -> Unit
        }
    }

    override fun onPlayerError(error: PlaybackException) = failed()

    /** One more attempt, in the other stream format if the channel never started, and then it is left alone. */
    private fun failed() {
        if (channel == null) return
        if (++tries > 1) {
            halt()
            say("No preview for this channel")
            return
        }
        if (!playedOk) {
            format = if (format == "m3u8") "ts" else "m3u8"
            load()
        } else handler.postDelayed(reopen, 1_500)
    }

    companion object {
        /** How long the highlight rests on a channel before its stream is asked for. */
        const val WAIT_MS = 1_000L
        private const val IDLE = "Stay on a channel to see it here"
    }
}
