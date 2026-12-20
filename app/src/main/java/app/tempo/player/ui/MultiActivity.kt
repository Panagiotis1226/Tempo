package app.tempo.player.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.tempo.player.R
import app.tempo.player.data.Item
import app.tempo.player.data.Kind
import app.tempo.player.data.XtreamApi
import app.tempo.player.repo

/**
 * Two, three or four live channels on screen at once. The highlight moves between them and the
 * sound follows it; OK makes the highlighted one full size and back again.
 *
 * Every screen is a stream of its own, opened exactly as the full-screen player opens one, so
 * the provider counts each against the number the account may have open at a time. Nothing a
 * player does can raise that number. What this screen does about it is keep a stream the
 * provider has cut off from fighting the others for a place.
 */
@OptIn(UnstableApi::class)
class MultiActivity : ComponentActivity() {
    private lateinit var grid: ScreenGrid
    private lateinit var hint: TextView
    private lateinit var note: TextView
    private val screens = ArrayList<Screen>()
    private val handler = Handler(Looper.getMainLooper())
    private var running = false       // between onStart and onStop
    private var sounding = 0          // the screen that is heard
    private var limitNoted = false
    private val hideHint = Runnable { hint.visibility = View.GONE }
    private val hideNote = Runnable { note.visibility = View.GONE }
    private val hideLabels = Runnable { for (s in screens) s.label.visibility = View.GONE }
    private val watch = Runnable { checkPictures() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (repo.account == null) {
            finish(); return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_multi)
        grid = findViewById(R.id.grid)
        hint = findViewById(R.id.hint)
        note = findViewById(R.id.note)
        repeat(Multi.MAX) { i ->
            val view = layoutInflater.inflate(R.layout.cell_screen, grid, false)
            grid.addView(view)
            screens += Screen(i, view)
        }
        grid.count = repo.multiCount

        // The channels that were on the screens last time, except any that have since been locked away.
        val saved = repo.multiChannels
        val hide = repo.hideLocked
        val db = repo.db
        for (s in screens) saved.getOrNull(s.index)?.takeIf { it > 0 }?.let { s.channel = db.item(Kind.LIVE, it, hide) }
        // Arriving from the player: what was being watched takes a free screen, or the first one.
        var focus = screens[0]
        val first = intent.getIntExtra(FIRST, 0)
        if (first > 0) {
            val there = screens.firstOrNull { it.active && it.channel?.id == first }
            if (there != null) focus = there
            else db.item(Kind.LIVE, first)?.let { item ->
                focus = screens.firstOrNull { it.active && it.channel == null } ?: screens[0]
                focus.channel = item
            }
            save()
        }
        arrange()
        focus.root.requestFocus()
        soundTo(focus.index)
    }

    override fun onStart() {
        super.onStart()
        if (screens.isEmpty()) return
        running = true
        // One after another rather than all at once: kinder to the provider and to the video chip.
        var wait = 0L
        for (s in screens) if (s.active && s.channel != null) {
            handler.postDelayed({ if (running && s.player == null) s.start() }, wait)
            wait += STAGGER_MS
        }
        handler.postDelayed(watch, WATCH_MS)
        hint.text = (if (screens.any { it.active && it.channel != null }) "OK  Full screen" else "OK  Add a channel") +
            "     MENU or hold OK  Options     BACK  Leave"
        hint.visibility = View.VISIBLE
        handler.postDelayed(hideHint, 8_000)
        noteLimit()
    }

    override fun onPause() {
        super.onPause()
        // Leaving for good: the screen underneath may open a stream as soon as it is back, and
        // Android only stops this one some time later.
        if (isFinishing) shutDown()
    }

    override fun onStop() {
        super.onStop()
        shutDown()
    }

    /** Every stream is handed back as soon as the screen is left. */
    private fun shutDown() {
        running = false
        handler.removeCallbacksAndMessages(null)
        for (s in screens) s.close()
    }

    // ------------------------------------------------------------------ one screen
    private inner class Screen(val index: Int, val root: View) : Player.Listener {
        val picture: PlayerView = root.findViewById(R.id.picture)
        val empty: View = root.findViewById(R.id.empty)
        val status: TextView = root.findViewById(R.id.status)
        val label: View = root.findViewById(R.id.label)
        val name: TextView = root.findViewById(R.id.name)
        val sound: View = root.findViewById(R.id.sound)

        var channel: Item? = null
        var player: ExoPlayer? = null
        var software = repo.softwareVideo
        var stopped = false            // given up on; waits for the user
        var openedAt = 0L              // when the provider was last asked for this screen's stream
        val freeze = FreezeWatch()
        var freezes = 0

        private var format = "ts"
        private var firstFormat = "ts"
        @Volatile
        private var playedOk = false
        private var retries = 0
        private var switchAnnounced = false
        private var loadStoppedAt = 0L   // when the player last stopped reading the stream
        private val reconnect = Runnable { load() }

        /** One of the screens being shown, counting those behind a screen that has been made full size. */
        val active get() = index < grid.count

        init {
            root.setOnFocusChangeListener { _, has ->
                if (has) {
                    soundTo(index); showLabels()
                }
            }
            root.setOnClickListener { primary(this) }
            root.setOnLongClickListener { options(this); true }
        }

        fun render() {
            empty.visibility = if (channel == null) View.VISIBLE else View.GONE
            name.text = channel?.name ?: ""
            root.contentDescription = channel?.name ?: "Screen ${index + 1}, empty"
        }

        /** Opens the screen's channel from the beginning. */
        fun start() {
            val c = channel
            if (c == null || !active || !running) {
                close(); return
            }
            retries = 0
            freezes = 0
            playedOk = false
            switchAnnounced = false
            stopped = false
            firstFormat = repo.formatFor(c.id)
            format = firstFormat
            if (player == null) build()
            load()
        }

        private fun build() {
            player = Players.build(this@MultiActivity, software, FrameStats(), shared = true) { playedOk }.also {
                it.addListener(this)
                it.volume = if (index == sounding) 1f else 0f
                picture.player = it
            }
        }

        /** A new player in place of the old one. Needed to change video decoder. */
        fun rebuild() {
            picture.player = null
            player?.release()
            player = null
            if (channel != null && active && running) {
                build(); load()
            }
        }

        fun load() {
            val c = channel ?: return
            val p = player ?: return
            val account = repo.account ?: return
            say(null)
            val item = MediaItem.Builder().setUri(XtreamApi.liveUrl(account, c.id, format))
            if (format == "m3u8") item.setMimeType(MimeTypes.APPLICATION_M3U8)
            openedAt = SystemClock.elapsedRealtime()
            freeze.reset()
            p.setMediaItem(item.build())
            p.prepare()
            p.playWhenReady = true
        }

        fun close() {
            handler.removeCallbacks(reconnect)
            picture.player = null
            player?.release()
            player = null
            stopped = false
            say(null)
        }

        fun say(text: String?) {
            status.text = text ?: ""
            status.visibility = if (text == null) View.GONE else View.VISIBLE
        }

        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_READY -> {
                    retries = 0
                    say(null)
                    if (!playedOk) {
                        playedOk = true
                        channel?.let { repo.reportFormat(it.id, format, firstFormat) }
                    }
                }
                // A live stream that "ends" has dropped. What was already held kept playing for a
                // while, so the stream was cut when the reading stopped, not now.
                Player.STATE_ENDED -> dropped(null, loadStoppedAt.takeIf { it >= openedAt } ?: SystemClock.elapsedRealtime())
                else -> Unit
            }
        }

        override fun onIsLoadingChanged(isLoading: Boolean) {
            if (!isLoading) loadStoppedAt = SystemClock.elapsedRealtime()
        }

        override fun onPlayerError(error: PlaybackException) = dropped(error, SystemClock.elapsedRealtime())

        /** @param cutAt when the stream stopped arriving */
        private fun dropped(error: PlaybackException?, cutAt: Long) {
            if (channel == null || stopped) return
            val limit = repo.account?.maxConnections ?: 0
            val others = screens.filter { it !== this && it.player != null && !it.stopped }
            val open = others.size + 1
            val afterOther = others.maxOfOrNull { it.openedAt }?.let { cutAt - it } ?: Long.MAX_VALUE
            if (playedOk && Multi.cutOffByLimit(limit, open, afterOther)) {
                giveUp("The provider closed this stream when another screen opened.\n${limitText(limit)}")
                return
            }
            val refused = Players.httpStatus(error)
            // Refused in both stream formats while the account is over its limit: asking again cannot help.
            if (!playedOk && refused != null && refused in 400..499 && retries >= 1 && limit in 1 until open) {
                giveUp("The provider refused this stream (error $refused).\n${limitText(limit)}")
                return
            }
            if (retries >= MAX_RETRIES) {
                giveUp("This channel is not responding")
                return
            }
            retries++
            // As in the full-screen player: a channel that never started is tried in the other
            // format at once, one that was playing gets a plain reconnect first.
            val switch = !playedOk || retries >= 2
            if (switch) format = if (format == "m3u8") "ts" else "m3u8"
            val quick = switch && !switchAnnounced
            say(if (quick) "Trying another stream format…" else "Reconnecting…")
            if (switch) switchAnnounced = true
            handler.removeCallbacks(reconnect)
            handler.postDelayed(reconnect, if (quick && !playedOk) 300L else 1_200L * retries)
        }

        private fun giveUp(text: String) {
            stopped = true
            handler.removeCallbacks(reconnect)
            player?.stop()
            say("$text\nOK to try again")
        }
    }

    private fun limitText(limit: Int) = "This account may open $limit ${if (limit == 1) "stream" else "streams"} at a time."

    // ------------------------------------------------------------------ arrangement, sound, labels
    private fun arrange() {
        val focused = screens.firstOrNull { it.root.isFocused }
        for (s in screens) {
            s.render()
            s.root.visibility = if (Multi.slot(grid.count, s.index, grid.expanded) != null) View.VISIBLE else View.GONE
        }
        if (focused == null || focused.root.visibility != View.VISIBLE) {
            screens.firstOrNull { it.root.visibility == View.VISIBLE }?.root?.requestFocus()
        }
    }

    /** Makes one screen full size, or with -1 shows them all again. The others keep playing out of sight. */
    private fun expand(index: Int) {
        grid.expanded = index
        arrange()
        if (index >= 0) screens[index].root.requestFocus()
        showLabels()
    }

    private fun soundTo(index: Int) {
        sounding = index
        for (s in screens) {
            s.player?.volume = if (s.index == index) 1f else 0f
            s.sound.visibility = if (s.index == index) View.VISIBLE else View.GONE
        }
    }

    /** The name of each channel, for a few seconds; the one that is heard has the speaker beside it. */
    private fun showLabels() {
        for (s in screens) s.label.visibility = if (s.channel != null) View.VISIBLE else View.GONE
        handler.removeCallbacks(hideLabels)
        handler.postDelayed(hideLabels, 4_000)
    }

    private fun flash(text: String, forMs: Long = 4_000) {
        note.text = text
        note.visibility = View.VISIBLE
        handler.removeCallbacks(hideNote)
        handler.postDelayed(hideNote, forMs)
    }

    /** Said once, when more screens are filled than the provider says the account may open. */
    private fun noteLimit() {
        val limit = repo.account?.maxConnections ?: 0
        val wanted = screens.count { it.active && it.channel != null }
        if (limitNoted || limit !in 1 until wanted) return
        limitNoted = true
        flash("${limitText(limit)} That is your provider's limit, not the app's: if a screen stops or will not open, that is why.", 10_000)
    }

    private fun save() {
        repo.multiChannels = screens.map { it.channel?.id ?: 0 }
    }

    // ------------------------------------------------------------------ what the remote does
    private fun primary(s: Screen) {
        when {
            s.channel == null -> pick(s)
            s.stopped -> s.start()
            else -> expand(if (grid.expanded >= 0) -1 else s.index)
        }
    }

    private fun pick(s: Screen) {
        ChannelPicker(this, "Screen ${s.index + 1}") { item ->
            // The same channel twice would spend two of the account's streams on one picture.
            val twin = screens.firstOrNull { it !== s && it.active && it.channel?.id == item.id }
            if (twin != null) {
                flash("${item.name} is already on screen ${twin.index + 1}")
                return@ChannelPicker
            }
            s.channel = item
            s.render()
            save()
            s.start()
            showLabels()
            noteLimit()
        }.show()
    }

    private fun clear(s: Screen) {
        s.channel = null
        s.close()
        s.render()
        save()
        if (grid.expanded == s.index) expand(-1) else showLabels()
    }

    private fun options(s: Screen) {
        val list = ArrayList<Option>()
        if (s.channel == null) {
            list += Option("Add a channel", R.drawable.ic_add) { pick(s) }
        } else {
            list += if (grid.expanded >= 0) Option("Show all screens", R.drawable.ic_grid) { expand(-1) }
            else Option("Full screen", R.drawable.ic_tv) { expand(s.index) }
            list += Option("Change channel", R.drawable.ic_edit) { pick(s) }
            list += Option("Close this screen", R.drawable.ic_close) { clear(s) }
            list += Option("Video decoder  ·  " + if (s.software) "Software" else "Hardware", R.drawable.ic_tune) {
                s.software = !s.software
                s.freezes = 0
                s.rebuild()
                flash(if (s.software) "Software video decoder on this screen" else "Hardware video decoder on this screen")
            }
        }
        list += Option("Screens  ·  " + countName(grid.count), R.drawable.ic_grid) { chooseCount() }
        panel(s.channel?.name ?: "Screen ${s.index + 1}", list)
    }

    private fun countName(n: Int) = when (n) {
        2 -> "Two"
        3 -> "Three"
        else -> "Four"
    }

    private fun chooseCount() {
        panel(
            "Screens",
            (2..Multi.MAX).map { n -> Option(countName(n), checked = n == grid.count) { setCount(n) } },
            "Each screen is a stream of its own. A TV stick plays two more smoothly than four.",
        )
    }

    private fun setCount(n: Int) {
        repo.multiCount = n
        grid.expanded = -1
        grid.count = n
        // Screens that no longer have a place close their stream; they keep their channel for when they return.
        for (s in screens) if (!s.active) s.close() else if (s.player == null && s.channel != null) s.start()
        arrange()
        showLabels()
        noteLimit()
    }

    private fun current(): Screen = screens.firstOrNull { it.root.isFocused } ?: screens[sounding]

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (screens.isEmpty()) return super.dispatchKeyEvent(event)
        val up = event.action == KeyEvent.ACTION_UP && !event.isCanceled
        when (event.keyCode) {
            // BACK from a screen made full size returns to all of them; from there it leaves.
            KeyEvent.KEYCODE_BACK -> if (grid.expanded >= 0) {
                if (up) expand(-1)
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (up) options(current())
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ------------------------------------------------------------------ frozen pictures
    /**
     * A video chip asked for more pictures at once than it can give tends to stop one of them
     * while its sound carries on. As in the full-screen player, that screen's stream is opened
     * again first, and decoded in software if it stops a second time.
     */
    private fun checkPictures() {
        handler.postDelayed(watch, WATCH_MS)
        for (s in screens) {
            val p = s.player
            val counters = p?.videoDecoderCounters
            // A screen out of sight draws nothing, which is not a fault.
            if (p == null || counters == null || s.root.visibility != View.VISIBLE || !p.isPlaying || !p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                s.freeze.reset()
                continue
            }
            counters.ensureUpdated()
            if (!s.freeze.check(p.currentPosition, counters.renderedOutputBufferCount)) continue
            s.freezes++
            when {
                s.freezes == 1 -> s.load()
                s.freezes == 2 && !s.software -> {
                    s.software = true
                    s.rebuild()
                    flash("Screen ${s.index + 1} stopped twice. It now uses the software video decoder.")
                }
            }
        }
    }

    companion object {
        /** Optional: the channel to put on a screen straight away. */
        const val FIRST = "first"
        private const val MAX_RETRIES = 4
        private const val WATCH_MS = 2_000L
        private const val STAGGER_MS = 400L
    }
}
