package app.tempo.player.ui

import android.util.Log
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextClock
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.common.ColorInfo
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.DefaultTrackNameProvider
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView
import app.tempo.player.R
import app.tempo.player.data.Category
import app.tempo.player.data.Guide
import app.tempo.player.data.Item
import app.tempo.player.data.Kind
import app.tempo.player.data.PlayEntry
import app.tempo.player.data.Repo
import app.tempo.player.data.CatchupWay
import app.tempo.player.data.XtreamApi
import app.tempo.player.repo
import coil.dispose
import coil.load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

private const val TAG = "Tempo"

@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity(), Player.Listener {
    private lateinit var playerView: PlayerView
    private lateinit var overlay: View
    private lateinit var title: TextView
    private lateinit var now: TextView
    private lateinit var upcoming: View
    private lateinit var icon: ImageView
    private lateinit var message: TextView
    private lateinit var channelPanel: View
    private lateinit var channelList: VerticalGridView
    private lateinit var categoryList: VerticalGridView
    private lateinit var channelTitle: TextView
    private lateinit var channelGuide: View
    private lateinit var digits: TextView
    private lateinit var note: TextView
    private val channelAdapter = ChannelAdapter()
    private val categoryAdapter = CategoryAdapter()

    // The channel list over the picture can look through another category without leaving the
    // channel that is playing. Null while it shows the list being watched.
    private var panelItems: List<Item>? = null
    private var panelLabel = ""
    private var panelTag = ""
    private val panelCats = ArrayList<PanelCat>()
    private var showingCats = false
    private var panelJob: Job? = null

    private var player: ExoPlayer? = null
    private var entry: PlayEntry? = null
    private var retries = 0
    private var format = "ts"          // the stream format being tried for the current channel
    private var firstFormat = "ts"     // the one this channel started with
    @Volatile
    private var playedOk = false       // the current entry has shown a picture at least once
    private var switchAnnounced = false
    private var typed = ""             // channel number being keyed in
    private var epgJob: Job? = null
    private var channelInfoJob: Job? = null
    private val handler = Handler(Looper.getMainLooper())
    private val hideOverlay = Runnable { overlay.visibility = View.GONE }
    private val startPlayback = Runnable { playCurrent() }
    private val reconnect = Runnable { entry?.let { load(it, 0) } }
    private val closeChannels = Runnable { hideChannels() }
    private val commitNumber = Runnable { jumpToNumber() }
    private val markWatched = Runnable { repo.account?.let { Playlist.noteWatched(it.id) } }
    private val hideFlash = Runnable { note.visibility = View.GONE }
    private val freeze = FreezeWatch()
    private val watchPicture = Runnable { checkPicture() }
    private var software = false       // video is decoded in software for as long as this screen is open
    // Picture enhancement (see Enhance). The player has to be built for it, so changing any of
    // these means a new player.
    private var enhancing = false              // this player draws its pictures through the graphics chip
    private var enhancePlan: Enhance.Plan? = null
    private var enhanceShown = 0
    private var enhanceDropped = 0
    private var enhanceSlow = false            // the last stretch looked at was too slow
    private var freezes = 0            // times the picture has stopped on what is playing now
    private var looks = 0
    private var frameStats = FrameStats()
    private var videoDecoder = ""
    private var audioDecoder = ""
    private val clock by lazy { repo.clock() }
    private var touchX = 0f
    private var touchY = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Playlist.size == 0) {     // process was restarted; nothing to play
            finish(); return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        software = repo.softwareVideo
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player)
        overlay = findViewById(R.id.overlay)
        title = findViewById(R.id.title)
        now = findViewById(R.id.now)
        upcoming = findViewById(R.id.upcoming)
        icon = findViewById(R.id.icon)
        message = findViewById(R.id.message)
        digits = findViewById(R.id.digits)
        note = findViewById(R.id.note)
        channelPanel = findViewById(R.id.channelPanel)
        channelList = findViewById(R.id.channelList)
        categoryList = findViewById(R.id.categoryList)
        channelTitle = findViewById(R.id.channelTitle)
        channelGuide = findViewById(R.id.channelGuide)
        for (grid in arrayOf(channelList, categoryList)) {
            grid.setNumColumns(1)
            grid.setColumnWidth(0)
            grid.setHasFixedSize(true)
            grid.itemAnimator = null
        }
        channelList.adapter = channelAdapter
        categoryList.adapter = categoryAdapter
        channelTitle.setOnClickListener { if (!showingCats) showCategories() }   // touch screens and mice
        channelList.setOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                showChannelInfo(position)
            }
        })
        playerView.controllerAutoShow = false
        // Movies and episodes: a subtitles button among the controls, opening the same list as the menu.
        playerView.setShowSubtitleButton(true)
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_subtitle)?.setOnClickListener { chooseTrack(C.TRACK_TYPE_TEXT) }
        applyPicture()
        val pattern = if (repo.time24) "HH:mm" else "h:mm a"
        findViewById<TextClock>(R.id.clock).apply { format12Hour = pattern; format24Hour = pattern }
        playerView.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        if (Playlist.size == 0) return
        player = buildPlayer().also {
            it.addListener(this)
            it.addAnalyticsListener(decoderNames)
            playerView.player = EpisodeControls(it)
        }
        playCurrent()
        handler.postDelayed(watchPicture, WATCH_MS)
    }

    override fun onPause() {
        super.onPause()
        // The screen underneath resumes before our onStop, so the position must be stored here
        // for its Resume button to see it.
        saveProgress()
        // Leaving for good: that screen may open a stream of its own as soon as it is back (the
        // channel preview does), and Android only stops this one some time later. The stream is
        // handed back now, so the account never has two open.
        if (isFinishing) {
            playerView.player = null
            player?.release()
            player = null
        }
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacksAndMessages(null)
        if (playedOk && entry?.live == true) markWatched.run()   // so "last channel" can come back here
        cancelNumber()
        hideChannels()
        saveProgress()
        playerView.player = null
        player?.release()     // hand the hardware decoder back as soon as we leave
        player = null
    }

    private fun buildPlayer(): ExoPlayer {
        frameStats = FrameStats()
        val p = Players.build(this, software, frameStats) { playedOk }
        enhancing = wantsEnhancing(entry)
        enhancePlan = null
        enhanceShown = 0
        enhanceDropped = 0
        enhanceSlow = false
        // This has to be said before a stream is opened for the pictures to take that route at
        // all. What is done to them is decided when their size is known.
        if (enhancing) p.setVideoEffects(emptyList())
        return p
    }

    /** The setting, less whatever this device has shown to be too much for it. */
    private val enhanceMode get() = Enhance.mode(repo.enhance)

    private fun wantsEnhancing(e: PlayEntry?) = enhanceMode != Enhance.OFF && (e == null || !Enhance.isLeftAlone(e.key))

    /** Decides what is done to pictures of the size the stream turned out to send. */
    private fun planEnhancement(format: Format) {
        if (!enhancing || format.width <= 0 || format.height <= 0) return
        val plan = Enhance.plan(
            enhanceMode, format.width, format.height, playerView.width, playerView.height,
            stretch = repo.picture == Repo.PICTURE_STRETCH,
        )
        // HDR and interlaced pictures rely on the route straight to the screen, one for its
        // colours and the other for the device's own deinterlacing; and a picture that needs
        // nothing done is better off there too.
        val why = when {
            ColorInfo.isTransferHdr(format.colorInfo) -> "HDR"
            frameStats.interlaced.get() -> "interlaced"
            plan == null -> "full HD already"
            else -> null
        }
        if (why != null) {
            Log.i(TAG, "enhancement: not for this picture (${format.width}x${format.height}, $why)")
            playPlain()
            return
        }
        if (plan == enhancePlan) return
        enhancePlan = plan
        Log.i(TAG, "enhancement: ${format.width}x${format.height} shown in ${playerView.width}x${playerView.height}, ${Enhance.describe(enhanceMode, plan)}")
        player?.setVideoEffects(Enhance.effects(plan))
    }

    /** Plays what is on now without enhancement, leaving it on for whatever is watched next. */
    private fun playPlain() {
        entry?.let { Enhance.leaveAlone(it.key) }
        handler.post { if (enhancing) rebuildPlayer() }
    }

    /** The device is dropping pictures: one step less, which from sharpening alone is none. */
    private fun enhancementIsTooMuch() {
        if (enhanceMode == Enhance.UPSCALE) {
            Enhance.ceiling = Enhance.SHARPEN
            enhanceSlow = false
            // What is done to the pictures can change as they play; only the route cannot.
            player?.videoFormat?.let { planEnhancement(it) }
            flash("Enlarging the picture is too much for this device. It is only sharpened for now.")
        } else {
            enhancementStops("Picture enhancement was switched off: this device cannot keep up with it.")
        }
    }

    private fun enhancementStops(why: String) {
        Enhance.ceiling = Enhance.OFF
        rebuildPlayer()
        flash(why)
    }

    /** Called every couple of seconds while playing: has enhancement made the device fall behind? */
    private fun checkEnhancement(shown: Int, dropped: Int) {
        if (repo.enhance == Enhance.OFF) return
        if (enhancing && frameStats.interlaced.get()) {
            Log.i(TAG, "enhancement: not for this picture (interlaced)")
            playPlain()
            return
        }
        if (looks % 5 != 0) return
        val s = shown - enhanceShown
        val d = dropped - enhanceDropped
        enhanceShown = shown
        enhanceDropped = dropped
        if (!enhancing) {
            // Something to compare with when working out why it was given up.
            Log.i(TAG, "without enhancement: $s pictures shown, $d dropped")
            return
        }
        val over = Enhance.givesUp(s, d, enhanceSlow)
        Log.i(TAG, "enhancement: $s pictures shown, $d dropped" + if (over) ", too much" else "")
        enhanceSlow = Enhance.tooSlow(s, d)
        if (over) enhancementIsTooMuch()
    }

    // ------------------------------------------------------------------ playback
    private var variants: List<CatchupWay> = emptyList()
    private var variant = 0
    private var variantsTried = 0

    private fun playCurrent() {
        val e = try {
            Playlist.current()
        } catch (ex: Exception) {
            finish(); return
        }
        entry = e
        // The player is built with or without picture enhancement; another channel may need the other.
        if (player != null && enhancing != wantsEnhancing(e)) replacePlayer()
        retries = 0
        freezes = 0
        freeze.reset()
        playedOk = false
        switchAnnounced = false
        handler.removeCallbacks(markWatched)
        if (e.live) {
            firstFormat = repo.formatFor(e.streamId)
            format = firstFormat
        }
        variants = if (e.live) emptyList() else XtreamApi.catchupWays(e.url)
        variant = if (variants.isEmpty()) 0 else repo.catchupForm.coerceIn(0, variants.size - 1)
        variantsTried = 0
        playerView.useController = !e.live
        playerView.setShowNextButton(!e.live && Playlist.size > 1)      // movies have nothing to skip to
        if (e.live) lifecycleScope.launch(Dispatchers.IO) { repo.db.touchRecent(Kind.LIVE, e.streamId) }
        // The episode a series is on is noted as soon as it starts, so Home can bring it back.
        e.episodeId?.let { repo.db.setLastEpisode(e.streamId, it, e.subtitle) }
        var resumeAt = 0L
        if (!e.live) {
            repo.db.progress(e.key)?.let { (pos, dur) ->
                if (pos > 10_000 && (dur <= 0 || pos < dur - 20_000)) resumeAt = pos
            }
        }
        showOverlay(e)
        load(e, resumeAt)
    }

    private fun load(e: PlayEntry, positionMs: Long) {
        val p = player ?: return
        message.visibility = View.GONE
        val way = variants.getOrNull(variant)
        val url = if (e.live) XtreamApi.withLiveFormat(e.url, format) else way?.url ?: e.url
        val item = MediaItem.Builder().setUri(url)
        if (way?.hls == true || url.substringBefore('?').endsWith(".m3u8")) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        if (positionMs > 0) p.setMediaItem(item.build(), positionMs) else p.setMediaItem(item.build())
        p.prepare()
        p.playWhenReady = true
    }

    private fun zap(delta: Int) {
        if (Playlist.size < 2) return
        // Wait a beat so holding the button skims the list without opening every stream.
        tune(((Playlist.index + delta) % Playlist.size + Playlist.size) % Playlist.size, 250)
    }

    /** Switches to another place in the list. */
    private fun tune(index: Int, delayMs: Long) {
        if (index !in 0 until Playlist.size) return
        val target = Playlist.entry(index)
        val same = target.live && target.streamId == entry?.streamId
        saveProgress()
        Playlist.index = index
        channelAdapter.markCurrent(target.streamId)
        if (same) {      // already on it
            entry?.let { showOverlay(it) }
            return
        }
        entry = target
        player?.stop()
        message.visibility = View.GONE
        showOverlay(target)
        handler.removeCallbacks(startPlayback)
        handler.removeCallbacks(reconnect)
        handler.removeCallbacks(markWatched)
        handler.postDelayed(startPlayback, delayMs)
    }

    override fun onPlaybackStateChanged(state: Int) {
        val e = entry ?: return
        when (state) {
            Player.STATE_READY -> {
                retries = 0
                message.visibility = View.GONE
                if (!playedOk) {
                    playedOk = true
                    if (variants.isNotEmpty()) repo.catchupForm = variant
                    if (e.live) {
                        repo.reportFormat(e.streamId, format, firstFormat)
                        // Passing a channel while zapping does not make it the "last channel"; staying on it does.
                        handler.postDelayed(markWatched, 3_000)
                    }
                }
            }
            Player.STATE_ENDED -> {
                if (e.live) {
                    retryLive()       // a live stream that "ends" has dropped
                } else {
                    finished(e)
                    if (repo.autoNext && Playlist.index < Playlist.size - 1) {
                        Playlist.index++
                        playCurrent()   // next episode
                    } else finish()
                }
            }
            else -> Unit
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        val e = entry ?: return
        if (enhancing && (error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)) {
            Log.w(TAG, "enhancement: failed (${error.errorCode})", error)
            enhancementStops("Picture enhancement does not work on this device and was switched off.")
            return
        }
        if (e.live) {
            retryLive()
            return
        }
        // A recording that would not open is asked for in the next of the ways panels serve them.
        if (!playedOk && variantsTried < variants.size - 1) {
            val refused = error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
            val failed = variants[variant].url
            do {
                variant = (variant + 1) % variants.size
                variantsTried++
                // The same address read another way cannot help when the server refused the address itself.
            } while (refused && variants[variant].url == failed && variantsTried < variants.size - 1)
            if (!(refused && variants[variant].url == failed)) {
                showMessage("Trying another way to open this recording…")
                load(e, 0)
                return
            }
        }
        saveProgress()
        showMessage(describe(error, catchup = variants.isNotEmpty()))
    }

    /** What went wrong, in words, with the player's own code after it for anyone who needs to look it up. */
    private fun describe(error: PlaybackException, catchup: Boolean): String {
        val code = error.errorCode
        val http = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        val what = when {
            http != null -> "The provider refused this ${if (catchup) "recording" else "title"} (error $http)"
            catchup && code in 3000..3999 -> "The provider did not send this recording. It may no longer be kept."
            code in 3000..3999 -> "The provider sent something that is not a video this app can read"
            code in 4000..4999 -> "This device could not decode the video. Try Settings › Video decoder › Software."
            code in 2000..2999 -> "The connection to the provider failed"
            else -> "This ${if (catchup) "recording" else "title"} cannot be played"
        }
        return "$what\n${error.errorCodeName.removePrefix("ERROR_CODE_")}"
    }

    private fun retryLive() {
        val e = entry ?: return
        if (retries >= MAX_RETRIES) {
            showMessage("This channel is not responding")
            return
        }
        retries++
        // A channel that never started is more likely offered in the other stream format than
        // suffering a bad connection, so the other format is tried at once. A channel that was
        // playing gets a plain reconnect first. After that the two formats take turns.
        val switch = XtreamApi.liveFormatOf(e.url) != null && (!playedOk || retries >= 2)
        if (switch) format = if (format == "m3u8") "ts" else "m3u8"
        val quick = switch && !switchAnnounced
        showMessage(if (quick) "Trying another stream format…" else "Reconnecting…")
        if (switch) switchAnnounced = true
        handler.removeCallbacks(reconnect)
        handler.postDelayed(reconnect, if (quick && !playedOk) 300L else 1_200L * retries)
    }

    // ------------------------------------------------------------------ frozen picture
    /**
     * Sound that carries on under a picture that has stopped is a video decoder that has given up,
     * or a stream it lost its place in. The stream is opened again first; if the picture stops a
     * second time the video is decoded in software instead, which is slower but does not depend on
     * the device's video chip. After that it is left alone rather than interrupted over and over.
     */
    private fun checkPicture() {
        handler.postDelayed(watchPicture, WATCH_MS)
        if (++looks % 5 == 0) rememberPosition()
        val p = player ?: return
        val counters = p.videoDecoderCounters
        if (!p.isPlaying || counters == null || !p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
            freeze.reset()
            return
        }
        counters.ensureUpdated()
        checkEnhancement(counters.renderedOutputBufferCount, counters.droppedBufferCount)
        if (!freeze.check(p.currentPosition, counters.renderedOutputBufferCount)) return
        val e = entry ?: return
        freezes++
        when {
            freezes == 1 -> {
                flash("The picture stopped. Opening the stream again…")
                load(e, if (e.live) 0 else p.currentPosition)
            }
            freezes == 2 && !software -> {
                software = true
                rebuildPlayer()
                flash("The picture stopped again. Using the software video decoder.")
            }
        }
    }

    /** A new player in place of the old one, carrying on where it was. Needed to change video decoder. */
    private fun rebuildPlayer() {
        val e = entry ?: return
        val at = if (e.live) 0 else player?.currentPosition ?: 0
        replacePlayer()
        load(e, at)
    }

    private fun replacePlayer() {
        playerView.player = null
        player?.release()
        freeze.reset()
        player = buildPlayer().also {
            it.addListener(this)
            it.addAnalyticsListener(decoderNames)
            playerView.player = EpisodeControls(it)
        }
    }

    /**
     * Stores the place in a movie or episode every few seconds while it plays. Leaving the player
     * stores it too, but a TV stick powered from the television is simply cut off when the TV is
     * switched off, and nothing gets the chance to run.
     */
    private fun rememberPosition() {
        val e = entry ?: return
        val p = player ?: return
        if (e.live || !p.isPlaying) return
        val dur = p.duration
        val pos = p.currentPosition
        if (dur == C.TIME_UNSET || dur <= 0 || pos <= 0 || dur - pos < 20_000) return
        val db = repo.db
        lifecycleScope.launch(Dispatchers.IO) { db.saveProgress(e.key, pos, dur) }
    }

    private fun saveProgress() {
        val e = entry ?: return
        val p = player ?: return
        if (e.live) return
        val dur = p.duration
        val pos = p.currentPosition
        if (dur == C.TIME_UNSET || dur <= 0 || pos <= 0) return
        if (dur - pos < 20_000) finished(e) else repo.db.saveProgress(e.key, pos, dur)
    }

    /** Watched to the end, or near enough: nothing to resume, and for a series the next episode is where to carry on. */
    private fun finished(e: PlayEntry) {
        repo.db.clearProgress(e.key)
        e.episodeId?.let { repo.db.markEpisodeDone(e.streamId, it, wasLast = Playlist.index >= Playlist.size - 1) }
    }

    // ------------------------------------------------------------------ next and previous episode
    private fun hasNextEpisode() = entry?.live == false && Playlist.size > 1 && Playlist.index < Playlist.size - 1

    private fun hasPreviousEpisode() = entry?.live == false && Playlist.size > 1 && Playlist.index > 0

    /**
     * What the playback controls talk to. It makes their "next" button work for a series, where
     * each episode is opened on its own rather than queued in the player: next goes to the
     * following episode, previous to the one before when the current one has only just begun.
     */
    private inner class EpisodeControls(player: Player) : ForwardingPlayer(player) {
        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
            .addIf(Player.COMMAND_SEEK_TO_NEXT, hasNextEpisode())
            .addIf(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, hasNextEpisode())
            .build()

        override fun isCommandAvailable(command: Int): Boolean =
            ((command == Player.COMMAND_SEEK_TO_NEXT || command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) && hasNextEpisode()) ||
                super.isCommandAvailable(command)

        override fun hasNextMediaItem() = hasNextEpisode() || super.hasNextMediaItem()

        override fun seekToNext() {
            if (hasNextEpisode()) tune(Playlist.index + 1, 0) else super.seekToNext()
        }

        override fun seekToNextMediaItem() = seekToNext()

        override fun seekToPrevious() {
            if (hasPreviousEpisode() && currentPosition < 3_000) tune(Playlist.index - 1, 0) else super.seekToPrevious()
        }
    }

    // ------------------------------------------------------------------ overlay
    /** @param asked the banner was called up with OK, so it stays long enough to read what is coming up */
    private fun showOverlay(e: PlayEntry, asked: Boolean = false) {
        title.text = if (e.live && e.number > 0) "${e.number}   ${e.title}" else e.title
        now.text = e.subtitle
        upcoming.visibility = View.GONE
        val bar = findViewById<ProgressBar>(R.id.progress)
        bar.visibility = View.GONE
        findViewById<View>(R.id.hint).visibility = if (e.live) View.VISIBLE else View.GONE
        (icon.parent as View).visibility = if (e.icon.isEmpty()) View.GONE else View.VISIBLE
        // Without a logo the text lines up with the left edge of the banner.
        ((title.parent as View).layoutParams as ViewGroup.MarginLayoutParams).marginStart =
            if (e.icon.isEmpty()) 0 else (22 * resources.displayMetrics.density).toInt()
        if (e.icon.isEmpty()) {
            icon.dispose(); icon.setImageDrawable(null)
        } else icon.load(e.icon)
        overlay.visibility = View.VISIBLE
        handler.removeCallbacks(hideOverlay)
        handler.postDelayed(hideOverlay, if (asked) 10_000 else 5_000)
        epgJob?.cancel()
        if (e.live) {
            epgJob = lifecycleScope.launch {
                val list = repo.epg(e.streamId)
                if (entry !== e) return@launch
                val t = System.currentTimeMillis() / 1000
                val guide = Guide.at(list, t)
                guide.current?.let { c ->
                    bar.progress = ((t - c.start) * 100 / (c.end - c.start)).toInt()
                    bar.visibility = View.VISIBLE
                    now.text = "${clock.format(Date(c.start * 1000))} – ${clock.format(Date(c.end * 1000))}   ${c.title}"
                }
                if (guide.next.isNotEmpty()) {
                    fillProgrammes(findViewById(R.id.upcomingList), guide.next, clock, !repo.time24)
                    upcoming.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    /** A short note in the corner that goes away by itself; it never hides the stream's own status. */
    private fun flash(text: String) {
        note.text = text
        note.visibility = View.VISIBLE
        handler.removeCallbacks(hideFlash)
        handler.postDelayed(hideFlash, 2_500)
    }

    private fun applyPicture() {
        playerView.resizeMode = when (repo.picture) {
            Repo.PICTURE_STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            Repo.PICTURE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        // An enhanced picture is given its shape by the graphics chip, not by the screen.
        player?.videoFormat?.let { planEnhancement(it) }
    }

    private fun showTrackMenu() {
        val p = player ?: return
        val options = ArrayList<Option>()
        if (entry?.live == true) {
            options += Option("Channel list", R.drawable.ic_tv) { showChannels() }
            options += Option("Last channel", R.drawable.ic_replay) { lastChannel() }
            options += Option(getString(R.string.multi), R.drawable.ic_grid) { openMultiScreen() }
        }
        if (hasNextEpisode()) {
            val at = Playlist.index + 1
            options += Option("Next episode  ·  " + Playlist.entry(at).subtitle, R.drawable.ic_play) { if (hasNextEpisode()) tune(at, 0) }
        }
        if (hasPreviousEpisode()) {
            val at = Playlist.index - 1
            options += Option("Previous episode  ·  " + Playlist.entry(at).subtitle, R.drawable.ic_replay) { if (hasPreviousEpisode()) tune(at, 0) }
        }
        options += Option("Subtitles  ·  " + (playingTrack(p, C.TRACK_TYPE_TEXT) ?: "Off")) { chooseTrack(C.TRACK_TYPE_TEXT) }
        options += Option("Audio track" + (playingTrack(p, C.TRACK_TYPE_AUDIO)?.let { "  ·  $it" } ?: "")) { chooseTrack(C.TRACK_TYPE_AUDIO) }
        options += Option("Picture size  ·  " + Choices.picture(repo.picture)) { Choices.choosePicture(this) { applyPicture() } }
        options += Option("Video decoder  ·  " + if (software) "Software" else "Hardware") {
            software = !software
            freezes = 0
            rebuildPlayer()
            flash(if (software) "Software video decoder, until you leave this screen" else "Hardware video decoder")
        }
        options += Option("Enhancement (beta)  ·  " + when {
            enhanceMode == repo.enhance -> Enhance.short(enhanceMode)
            enhanceMode == Enhance.OFF -> "Stopped"
            else -> "Sharpen only"
        }) { chooseEnhancement() }
        options += Option("Stream details") { showStreamDetails() }
        panel("Playback options", options)
    }

    /** This channel and others side by side. */
    private fun openMultiScreen() {
        val e = entry ?: return
        // The stream is closed before the other screen opens it again, so the provider never
        // sees this account holding one more stream than is on screen.
        playerView.player = null
        player?.release()
        player = null
        startActivity(Intent(this, MultiActivity::class.java).putExtra(MultiActivity.FIRST, e.streamId))
    }

    private fun chooseEnhancement() {
        val now = if (enhanceMode == repo.enhance) enhanceMode else -1      // stepped down: none of them is what is on
        panel(
            "Picture enhancement (beta)",
            listOf(Enhance.OFF, Enhance.SHARPEN, Enhance.UPSCALE).map { mode ->
                Option(Enhance.name(mode), checked = mode == now) {
                    repo.enhance = mode
                    // Chosen by hand: it gets another chance.
                    Enhance.ceiling = Enhance.UPSCALE
                    if (enhancing != wantsEnhancing(entry)) rebuildPlayer() else player?.videoFormat?.let { planEnhancement(it) }
                    flash(when {
                        mode == Enhance.OFF -> "Picture enhancement off"
                        entry?.let { Enhance.isLeftAlone(it.key) } == true -> "Picture enhancement: ${Enhance.name(mode)}. Not used for this picture."
                        else -> "Picture enhancement: ${Enhance.name(mode)}"
                    })
                }
            },
            "For pictures smaller than full HD. Sharpen makes edges crisper. Upscale and sharpen also enlarges the picture with a finer filter first; " +
                "it looks best and asks most of the device. It steps itself down if pictures start being dropped.",
        )
    }

    private val decoderNames = object : AnalyticsListener {
        override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
            planEnhancement(format)
        }

        override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            videoDecoder = decoderName
        }

        override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            audioDecoder = decoderName
        }
    }

    /** What is being played and what is decoding it: the facts needed when a channel misbehaves. */
    private fun showStreamDetails() {
        val p = player ?: return
        fun codec(f: Format) = when (f.sampleMimeType) {
            MimeTypes.VIDEO_H264 -> "H.264"
            MimeTypes.VIDEO_H265 -> "H.265"
            MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
            MimeTypes.AUDIO_AAC -> "AAC"
            MimeTypes.AUDIO_AC3 -> "AC-3"
            MimeTypes.AUDIO_E_AC3 -> "E-AC-3"
            MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L2 -> "MPEG audio"
            else -> f.sampleMimeType?.substringAfter('/') ?: "unknown"
        }
        val lines = ArrayList<String>()
        val v = p.videoFormat
        if (v != null) {
            var line = "Video: ${codec(v)}, ${v.width}×${v.height}"
            if (v.frameRate > 0) line += ", %.0f fps".format(v.frameRate)
            val pairs = frameStats.fieldPairs.get()
            if (pairs > 0) line += ", interlaced (fields joined)" else if (frameStats.lostFields.get() > 0) line += ", interlaced"
            lines += line
            lines += "Video decoder: " + videoDecoder.ifEmpty { "not started" } + if (software) " (software chosen)" else ""
            p.videoDecoderCounters?.let {
                it.ensureUpdated()
                lines += "Pictures shown: %,d, dropped: %,d".format(it.renderedOutputBufferCount, it.droppedBufferCount)
            }
            if (repo.enhance != Enhance.OFF) lines += "Picture enhancement: " + when {
                enhanceMode == Enhance.OFF -> "Switched off, the device could not keep up"
                !enhancing -> "Not used for this picture"
                enhanceMode != repo.enhance -> Enhance.describe(enhanceMode, enhancePlan) + " only, enlarging was too much for the device"
                else -> Enhance.describe(enhanceMode, enhancePlan)
            }
        } else lines += "Video: none"
        val a = p.audioFormat
        if (a != null) {
            lines += "Audio: ${codec(a)}" + (if (a.channelCount > 0) ", ${a.channelCount} ch" else "") + (if (a.sampleRate > 0) ", ${a.sampleRate} Hz" else "")
            lines += "Audio decoder: " + audioDecoder.ifEmpty { "not started" }
        }
        val e = entry
        if (e != null && e.live) lines += "Stream format: " + if (format == "m3u8") "HLS" else "MPEG-TS"
        panel("Stream details", listOf(Option("Close") {}), lines.joinToString("\n"))
    }

    private fun trackName(format: Format) = DefaultTrackNameProvider(resources).getTrackName(format)

    /** The name of the subtitle or audio track in use, or null when there is none. */
    private fun playingTrack(p: Player, type: Int): String? {
        for (group in p.currentTracks.groups) {
            if (group.type != type) continue
            for (i in 0 until group.length) if (group.isTrackSelected(i)) return trackName(group.getTrackFormat(i))
        }
        return null
    }

    /**
     * Subtitles or audio tracks that come inside the stream. The pick holds for what is playing;
     * its language is also preferred for whatever plays next, so a series stays in one language.
     */
    private fun chooseTrack(type: Int) {
        val p = player ?: return
        val text = type == C.TRACK_TYPE_TEXT
        val title = if (text) "Subtitles" else "Audio track"
        val options = ArrayList<Option>()
        var playing = false
        for (group in p.currentTracks.groups) {
            if (group.type != type) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                val selected = group.isTrackSelected(i)
                playing = playing || selected
                options += Option(trackName(format), checked = selected) {
                    val change = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(type, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                    if (text) change.setPreferredTextLanguage(format.language) else change.setPreferredAudioLanguage(format.language)
                    p.trackSelectionParameters = change.build()
                    flash(title + ": " + trackName(format))
                }
            }
        }
        if (options.isEmpty()) {
            val what = if (entry?.live == true) "channel" else "video"
            panel(
                title, listOf(Option("Close") {}),
                if (text) "This $what has no subtitles. Only subtitles that come inside the stream can be shown."
                else "This $what has no other audio tracks.",
            )
            return
        }
        if (text) {
            options.add(0, Option("Off", checked = !playing) {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(type).setTrackTypeDisabled(type, true).build()
                flash("Subtitles: Off")
            })
        }
        panel(title, options)
    }

    // ------------------------------------------------------------------ channel list over the picture
    /** One line of the category list that the channel list can be swapped for. */
    private class PanelCat(val tag: String, val id: String?, val name: String, val count: Int, val locked: Boolean)

    private fun rowCount() = panelItems?.size ?: if (entry?.live == true) Playlist.size else 0

    private fun rowId(position: Int) = panelItems?.get(position)?.id ?: Playlist.entry(position).streamId

    private fun showChannels(mayLoad: Boolean = true) {
        val e = entry ?: return
        if (!e.live) return
        cancelNumber()
        if (Playlist.size < 2) {
            // Opened on a single channel (from the guide, say): offer the whole line-up instead.
            if (mayLoad) loadAllChannels { showChannels(mayLoad = false) } else flash("There are no other channels to show")
            return
        }
        handler.removeCallbacks(hideOverlay)
        overlay.visibility = View.GONE
        if (channelPanel.visibility != View.VISIBLE) {
            channelPanel.visibility = View.VISIBLE
            channelPanel.translationX = -channelPanel.width.toFloat().coerceAtLeast(1f)
            channelPanel.animate().translationX(0f).setDuration(140).start()
        }
        panelItems = null
        showChannelRows(Playlist.label, Playlist.tag, Playlist.index)
        keepChannelsOpen()
    }

    /** Puts channels in the panel: the list being watched, or [panelItems] while another category is looked through. */
    private fun showChannelRows(label: String, tag: String, focus: Int) {
        showingCats = false
        panelLabel = label
        panelTag = tag
        categoryList.visibility = View.GONE
        channelList.visibility = View.VISIBLE
        channelTitle.text = label.ifEmpty { "Channels" }
        findViewById<TextView>(R.id.channelCount).text = "%,d".format(rowCount())
        findViewById<TextView>(R.id.channelHint).text = "LEFT  Categories"
        channelAdapter.notifyDataSetChanged()
        channelList.selectedPosition = focus
        focusWhenReady(channelList)
        showChannelInfo(focus)
    }

    /** Hands the highlight to a list, now or as soon as its rows exist. */
    private fun focusWhenReady(grid: VerticalGridView) {
        if (grid.requestFocus()) return
        grid.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (channelPanel.visibility != View.VISIBLE || grid.visibility != View.VISIBLE || grid.requestFocus()) {
                    grid.viewTreeObserver.removeOnGlobalLayoutListener(this)
                }
            }
        })
    }

    private fun hideChannels() {
        handler.removeCallbacks(closeChannels)
        channelInfoJob?.cancel()
        panelJob?.cancel()
        channelGuide.visibility = View.GONE
        if (channelPanel.visibility != View.VISIBLE) return
        channelPanel.animate().cancel()
        channelPanel.visibility = View.GONE
        panelItems = null
        showingCats = false
        playerView.requestFocus()
    }

    private fun keepChannelsOpen() {
        handler.removeCallbacks(closeChannels)
        handler.postDelayed(closeChannels, 12_000)
    }

    /** Swaps a one-channel list for every channel, staying on what is playing. */
    private fun loadAllChannels(then: () -> Unit) {
        val account = repo.account ?: return
        val playing = entry ?: return
        val hide = repo.hideLocked
        lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { repo.db.items(Kind.LIVE, null, false, null, hideLocked = hide) }
            val at = all.indexOfFirst { it.id == playing.streamId }
            if (entry?.streamId != playing.streamId || at < 0 || all.size < 2) {
                flash("There are no other channels to show")
                return@launch
            }
            Playlist.channels(account, repo.liveFormat, all, at, ALL_CHANNELS, Playlist.ALL)
            then()
        }
    }

    // LEFT again, from the channels: every category, to look through another one while this channel keeps playing.
    private fun showCategories() {
        panelJob?.cancel()
        channelInfoJob?.cancel()
        val hide = repo.hideLocked
        panelJob = lifecycleScope.launch {
            class Loaded(val cats: List<Category>, val total: Int, val favs: Int, val recents: Int, val locks: Set<String>)
            val l = withContext(Dispatchers.IO) {
                val db = repo.db
                Loaded(
                    db.categories(Kind.LIVE), db.count(Kind.LIVE, hide), db.favCount(Kind.LIVE, hide),
                    db.recentCount(Kind.LIVE, hide), db.lockedCategories(Kind.LIVE),
                )
            }
            if (channelPanel.visibility != View.VISIBLE) return@launch
            panelCats.clear()
            if (l.favs > 0) panelCats += PanelCat(Playlist.FAVOURITES, null, getString(R.string.favourites), l.favs, false)
            if (l.recents > 0) panelCats += PanelCat(Playlist.RECENT, null, getString(R.string.recent), l.recents, false)
            panelCats += PanelCat(Playlist.ALL, null, ALL_CHANNELS, l.total, false)
            for (c in l.cats) panelCats += PanelCat(Playlist.category(c.id), c.id, c.name, c.count, c.id in l.locks)
            showingCats = true
            channelGuide.visibility = View.GONE
            channelList.visibility = View.GONE
            categoryList.visibility = View.VISIBLE
            channelTitle.text = "Categories"
            findViewById<TextView>(R.id.channelCount).text = panelCats.size.toString()
            findViewById<TextView>(R.id.channelHint).text = "OK  Open     BACK  Channels"
            categoryAdapter.notifyDataSetChanged()
            categoryList.selectedPosition = panelCats.indexOfFirst { it.tag == panelTag }.coerceAtLeast(0)
            focusWhenReady(categoryList)
        }
    }

    private fun openPanelCategory(position: Int) {
        val c = panelCats.getOrNull(position) ?: return
        if (c.locked && repo.hideLocked) {
            handler.removeCallbacks(closeChannels)     // the list waits behind the PIN prompt
            withPin { loadPanelCategory(c) }
            return
        }
        loadPanelCategory(c)
    }

    private fun loadPanelCategory(c: PanelCat) {
        panelJob?.cancel()
        val hide = repo.hideLocked
        val sort = repo.sort(Kind.LIVE)
        val playing = entry?.streamId
        panelJob = lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                repo.db.items(
                    Kind.LIVE, c.id, c.tag == Playlist.FAVOURITES, null, recentOnly = c.tag == Playlist.RECENT,
                    sort = sort, hideLocked = hide && c.id == null,
                )
            }
            if (channelPanel.visibility != View.VISIBLE) return@launch
            if (list.isEmpty()) {
                flash("No channels in ${c.name}"); return@launch
            }
            panelItems = list
            showChannelRows(c.name, c.tag, list.indexOfFirst { it.id == playing }.coerceAtLeast(0))
            keepChannelsOpen()
        }
    }

    /** BACK from the categories: the channels that were showing before. */
    private fun leaveCategories() {
        panelJob?.cancel()
        val items = panelItems
        if (items == null) showChannelRows(Playlist.label, Playlist.tag, Playlist.index)
        else showChannelRows(panelLabel, panelTag, items.indexOfFirst { it.id == entry?.streamId }.coerceAtLeast(0))
    }

    /** The card beside the list: what the highlighted channel is showing now, and the programmes after it. */
    private fun showChannelInfo(position: Int) {
        channelInfoJob?.cancel()
        if (channelPanel.visibility != View.VISIBLE || showingCats || position !in 0 until rowCount()) {
            channelGuide.visibility = View.GONE; return
        }
        val id = rowId(position)
        val name = panelItems?.get(position)?.name ?: Playlist.entry(position).title
        val body = arrayOf<View>(
            findViewById(R.id.guideNowLabel), findViewById(R.id.guideNow), findViewById(R.id.guideProgress),
            findViewById(R.id.guideNextLabel), findViewById(R.id.guideNext),
        )
        // Until this channel's listings arrive, the last channel's are greyed rather than passed off as its own.
        findViewById<TextView>(R.id.guideChannel).text = name
        for (v in body) v.alpha = 0.3f
        channelInfoJob = lifecycleScope.launch {
            delay(400)   // only ask once the highlight has settled
            val list = repo.epg(id)
            val t = System.currentTimeMillis() / 1000
            val guide = Guide.at(list, t)
            val current = guide.current
            findViewById<TextView>(R.id.guideNow).text =
                if (current != null) "${clock.format(Date(current.start * 1000))} – ${clock.format(Date(current.end * 1000))}   ${current.title}"
                else "No programme information"
            findViewById<ProgressBar>(R.id.guideProgress).apply {
                visibility = if (current != null) View.VISIBLE else View.GONE
                if (current != null) progress = ((t - current.start) * 100 / (current.end - current.start)).toInt()
            }
            findViewById<View>(R.id.guideNowLabel).visibility = if (current != null) View.VISIBLE else View.GONE
            findViewById<View>(R.id.guideNextLabel).visibility = if (guide.next.isEmpty()) View.GONE else View.VISIBLE
            fillProgrammes(findViewById(R.id.guideNext), guide.next, clock, !repo.time24)
            for (v in body) v.alpha = 1f
            channelGuide.visibility = View.VISIBLE
        }
    }

    private fun pickChannel(position: Int) {
        if (position !in 0 until rowCount()) return
        val items = panelItems
        if (items != null) {
            // A channel from the category that was being looked through: that category is now the one being watched.
            val account = repo.account ?: return
            Playlist.channels(account, repo.liveFormat, items, position, panelLabel, panelTag)
        }
        hideChannels()
        tune(position, 0)
    }

    private class ChannelHolder(v: View) : RecyclerView.ViewHolder(v) {
        val num: TextView = v.findViewById(R.id.num)
        val name: TextView = v.findViewById(R.id.name)
        val icon: ImageView = v.findViewById(R.id.icon)
        val initials: TextView = v.findViewById(R.id.initials)
        var streamId = 0
    }

    private inner class ChannelAdapter : RecyclerView.Adapter<ChannelHolder>() {
        override fun getItemCount() = rowCount()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelHolder {
            val h = ChannelHolder(LayoutInflater.from(parent.context).inflate(R.layout.row_channel, parent, false))
            h.itemView.findViewById<View>(R.id.star).visibility = View.GONE
            h.itemView.setOnClickListener { pickChannel(h.bindingAdapterPosition) }
            return h
        }

        override fun onBindViewHolder(holder: ChannelHolder, position: Int) {
            val item = panelItems?.get(position)
            val c = if (item == null) Playlist.entry(position) else null
            val id = item?.id ?: c!!.streamId
            val number = item?.num ?: c!!.number
            val name = item?.name ?: c!!.title
            val logo = item?.icon ?: c!!.icon
            holder.streamId = id
            holder.num.text = if (number > 0) number.toString() else (position + 1).toString()
            holder.name.text = name
            holder.initials.text = initials(name)
            holder.itemView.isActivated = id == entry?.streamId
            if (logo.isEmpty()) {
                holder.icon.dispose()
                holder.icon.setImageDrawable(null)
            } else {
                holder.icon.load(logo) {
                    listener(onSuccess = { _, _ -> if (holder.streamId == id) holder.initials.text = "" })
                }
            }
        }

        override fun onViewRecycled(holder: ChannelHolder) {
            holder.icon.dispose()
        }

        /** Moves the "playing" marker without rebuilding the rows. */
        fun markCurrent(streamId: Int) {
            for (i in 0 until channelList.childCount) {
                val child = channelList.getChildAt(i)
                child.isActivated = (channelList.getChildViewHolder(child) as? ChannelHolder)?.streamId == streamId
            }
        }
    }

    private class CategoryHolder(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val count: TextView = v.findViewById(R.id.count)
        val lock: View = v.findViewById(R.id.lock)
    }

    private inner class CategoryAdapter : RecyclerView.Adapter<CategoryHolder>() {
        override fun getItemCount() = panelCats.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CategoryHolder {
            val h = CategoryHolder(LayoutInflater.from(parent.context).inflate(R.layout.row_category, parent, false))
            h.itemView.setOnClickListener { openPanelCategory(h.bindingAdapterPosition) }
            return h
        }

        override fun onBindViewHolder(holder: CategoryHolder, position: Int) {
            val c = panelCats[position]
            val shut = c.locked && repo.hideLocked
            holder.name.text = c.name
            holder.lock.visibility = if (c.locked) View.VISIBLE else View.GONE
            holder.count.text = if (shut) "" else "%,d".format(c.count)
            holder.itemView.isActivated = c.tag == Playlist.tag     // the category being watched
        }
    }

    // ------------------------------------------------------------------ channel numbers
    private fun typeDigit(d: Int) {
        if (typed.length >= 5) return
        typed += d
        hideFlash.run()
        digits.text = typed
        digits.visibility = View.VISIBLE
        handler.removeCallbacks(commitNumber)
        handler.postDelayed(commitNumber, 1_800)
    }

    private fun cancelNumber() {
        typed = ""
        digits.visibility = View.GONE
        handler.removeCallbacks(commitNumber)
    }

    private fun jumpToNumber() {
        val n = typed.toIntOrNull()
        cancelNumber()
        if (n == null) return
        val account = repo.account ?: return
        val hide = repo.hideLocked
        lifecycleScope.launch {
            val item = withContext(Dispatchers.IO) { repo.db.itemByNum(Kind.LIVE, n, hide) }
            if (item == null) {
                // Panels that do not number their channels: the number is the place in this list.
                if (n in 1..Playlist.size && Playlist.entry(n - 1).number == 0) tune(n - 1, 0) else flash("No channel $n")
                return@launch
            }
            var at = Playlist.indexOf(item.id)
            if (at < 0) {
                // Not in the list being watched (a single category, say): carry on in the full line-up.
                val all = withContext(Dispatchers.IO) { repo.db.items(Kind.LIVE, null, false, null, hideLocked = hide) }
                at = all.indexOfFirst { it.id == item.id }
                if (at < 0) {
                    flash("No channel $n"); return@launch
                }
                Playlist.channels(account, repo.liveFormat, all, at, ALL_CHANNELS, Playlist.ALL)
                channelAdapter.notifyDataSetChanged()
            }
            tune(at, 0)
        }
    }

    // ------------------------------------------------------------------ last channel
    private fun lastChannel() {
        val e = entry ?: return
        val owner = repo.account?.id ?: return
        val previous = Playlist.previous(e.streamId, owner)
        if (previous == null) {
            flash("No previous channel yet"); return
        }
        cancelNumber()
        hideChannels()
        handler.removeCallbacks(markWatched)
        if (playedOk) Playlist.noteWatched(owner)   // so the same button comes back here
        Playlist.restore(previous)
        channelAdapter.notifyDataSetChanged()
        tune(Playlist.index, 0)
    }

    // ------------------------------------------------------------------ remote
    private var okHeld = false

    /**
     * Menus open when their button is let go, not when it goes down. A panel that appears while
     * its button is still held can end up on screen without the remote's attention, and then
     * nothing on it can be picked.
     */
    private fun released(event: KeyEvent) = event.action == KeyEvent.ACTION_UP && !event.isCanceled

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val e = entry ?: return super.dispatchKeyEvent(event)
        val down = event.action == KeyEvent.ACTION_DOWN
        if (e.live) {
            val first = down && event.repeatCount == 0
            if (channelPanel.visibility == View.VISIBLE) {
                keepChannelsOpen()
                return when (event.keyCode) {
                    // From the categories, BACK returns to the channels; from the channels it closes the list.
                    KeyEvent.KEYCODE_BACK -> {
                        if (released(event)) {
                            if (showingCats) leaveCategories() else hideChannels()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (first && !showingCats) showCategories(); true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (first) {
                            if (showingCats) openPanelCategory(categoryList.selectedPosition) else hideChannels()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_MENU -> {
                        if (first) hideChannels(); true
                    }
                    else -> super.dispatchKeyEvent(event)     // the list moves and picks by itself
                }
            }
            val digit = when (event.keyCode) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> event.keyCode - KeyEvent.KEYCODE_0
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> event.keyCode - KeyEvent.KEYCODE_NUMPAD_0
                else -> -1
            }
            if (digit >= 0) {
                if (first) typeDigit(digit); return true
            }
            if (typed.isNotEmpty()) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (first) jumpToNumber(); return true
                    }
                    KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DEL -> {
                        if (!down) cancelNumber(); return true
                    }
                }
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (first) showChannels(); return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_LAST_CHANNEL -> {
                    if (first) lastChannel(); return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (down) zap(+1); return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (down) zap(-1); return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    // A short press shows or hides the banner. Held down, it opens the same menu as
                    // MENU, for remotes without that button.
                    if (down && event.repeatCount == 0) okHeld = false
                    else if (down) okHeld = true
                    else if (!event.isCanceled) {
                        if (okHeld) showTrackMenu()
                        else if (overlay.visibility == View.VISIBLE) hideOverlay.run() else showOverlay(e, asked = true)
                    }
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (released(event)) showTrackMenu(); return true
                }
                KeyEvent.KEYCODE_CAPTIONS -> {
                    if (released(event)) chooseTrack(C.TRACK_TYPE_TEXT); return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (down && event.repeatCount == 0) player?.let { it.playWhenReady = !it.playWhenReady }
                    return true
                }
            }
        } else {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> if (playerView.isControllerFullyVisible) {
                    if (!down) playerView.hideController()
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (released(event)) showTrackMenu(); return true
                }
                KeyEvent.KEYCODE_CAPTIONS -> {
                    if (released(event)) chooseTrack(C.TRACK_TYPE_TEXT); return true
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (down && event.repeatCount == 0 && hasNextEpisode()) tune(Playlist.index + 1, 0); return true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (down && event.repeatCount == 0 && hasPreviousEpisode()) tune(Playlist.index - 1, 0); return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Touch screens and mouse pointers: tap for the channel banner, swipe up or down to change
     * channel, swipe right for the channel list, swipe left for the last channel.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val e = entry
        if (e == null || !e.live) return super.dispatchTouchEvent(ev)
        if (channelPanel.visibility == View.VISIBLE) {
            keepChannelsOpen()
            if (ev.x <= channelPanel.width) return super.dispatchTouchEvent(ev)   // scrolling and picking in the list
            if (ev.actionMasked == MotionEvent.ACTION_UP) hideChannels()          // a tap on the picture closes it
            return true
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchX = ev.x; touchY = ev.y
            }
            MotionEvent.ACTION_UP -> {
                val dx = ev.x - touchX
                val dy = ev.y - touchY
                val threshold = 60 * resources.displayMetrics.density
                when {
                    Math.abs(dx) > Math.abs(dy) && dx > threshold -> showChannels()
                    Math.abs(dx) > Math.abs(dy) && dx < -threshold -> lastChannel()
                    dy < -threshold -> zap(+1)
                    dy > threshold -> zap(-1)
                    overlay.visibility == View.VISIBLE -> hideOverlay.run()
                    else -> showOverlay(e, asked = true)
                }
            }
        }
        return true
    }

    private companion object {
        const val MAX_RETRIES = 4
        const val WATCH_MS = 2_000L     // how often the picture is checked for having stopped
        const val ALL_CHANNELS = "All channels"
    }
}
