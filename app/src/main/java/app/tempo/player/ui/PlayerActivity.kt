package app.tempo.player.ui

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
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TrackSelectionDialogBuilder
import androidx.recyclerview.widget.RecyclerView
import app.tempo.player.R
import app.tempo.player.data.Kind
import app.tempo.player.data.PlayEntry
import app.tempo.player.data.Repo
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

@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity(), Player.Listener {
    private lateinit var playerView: PlayerView
    private lateinit var overlay: View
    private lateinit var title: TextView
    private lateinit var now: TextView
    private lateinit var next: TextView
    private lateinit var icon: ImageView
    private lateinit var message: TextView
    private lateinit var channelPanel: View
    private lateinit var channelList: VerticalGridView
    private lateinit var digits: TextView
    private lateinit var note: TextView
    private val channelAdapter = ChannelAdapter()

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
    private val clock by lazy { repo.clock() }
    private var touchX = 0f
    private var touchY = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Playlist.size == 0) {     // process was restarted; nothing to play
            finish(); return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player)
        overlay = findViewById(R.id.overlay)
        title = findViewById(R.id.title)
        now = findViewById(R.id.now)
        next = findViewById(R.id.next)
        icon = findViewById(R.id.icon)
        message = findViewById(R.id.message)
        digits = findViewById(R.id.digits)
        note = findViewById(R.id.note)
        channelPanel = findViewById(R.id.channelPanel)
        channelList = findViewById(R.id.channelList)
        channelList.setNumColumns(1)
        channelList.setColumnWidth(0)
        channelList.setHasFixedSize(true)
        channelList.itemAnimator = null
        channelList.adapter = channelAdapter
        channelList.setOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                showChannelInfo(position)
            }
        })
        playerView.controllerAutoShow = false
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
            playerView.player = it
        }
        playCurrent()
    }

    override fun onPause() {
        super.onPause()
        // The screen underneath resumes before our onStop, so the position must be stored here
        // for its Resume button to see it.
        saveProgress()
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
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(repo.userAgent)
            .setAllowCrossProtocolRedirects(true)   // panels bounce streams to load balancers
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(15_000)
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorFlags(
                DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                    DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
            )
            .setConstantBitrateSeekingEnabled(true)
        val software = repo.softwareVideo
        // For boxes whose video chip shows a black or broken picture: Android's own software
        // decoders are tried before the chip's. Sound is not affected.
        val codecs = MediaCodecSelector { mime, secure, tunneling ->
            val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
            if (software && MimeTypes.isVideo(mime)) all.sortedBy { if (it.softwareOnly) 0 else 1 } else all
        }
        val renderers = DefaultRenderersFactory(this)
            // Hardware decoders first; the bundled software audio decoders only when the box has none.
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setMediaCodecSelector(codecs)
            .setEnableDecoderFallback(true)
        // min and max held, then how much is needed to start, and to start again after a stall.
        // A small start threshold changes channel fastest; a large one rides out a weak connection.
        val (min, max, start, restart) = when (repo.buffer) {
            Repo.BUFFER_SMALL -> listOf(8_000, 30_000, 500, 1_500)
            Repo.BUFFER_LARGE -> listOf(30_000, 60_000, 5_000, 10_000)
            else -> listOf(15_000, 50_000, 1_000, 2_500)
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(min, max, start, restart)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val tracks = DefaultTrackSelector(this).apply {
            parameters = buildUponParameters()
                .setPreferredAudioLanguage(repo.audioLanguage.ifEmpty { null })
                .setPreferredTextLanguage(repo.subtitleLanguage.ifEmpty { null })
                .build()
        }
        val errors = object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val e = loadErrorInfo.exception
                // The server answered and said no before anything played: asking the same thing
                // again will not help. Failing at once lets retryLive() try the other stream format
                // without a pause. Once a stream is running, a missing piece is retried as usual.
                if (!playedOk && e is HttpDataSource.InvalidResponseCodeException && e.responseCode in 400..499) return C.TIME_UNSET
                return super.getRetryDelayMsFor(loadErrorInfo)
            }
        }
        return ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http), extractors).setLoadErrorHandlingPolicy(errors)
            )
            .setLoadControl(loadControl)
            .setTrackSelector(tracks)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setSeekForwardIncrementMs(30_000)
            .setSeekBackIncrementMs(10_000)
            .build()
    }

    // ------------------------------------------------------------------ playback
    private fun playCurrent() {
        val e = try {
            Playlist.current()
        } catch (ex: Exception) {
            finish(); return
        }
        entry = e
        retries = 0
        playedOk = false
        switchAnnounced = false
        handler.removeCallbacks(markWatched)
        if (e.live) {
            firstFormat = repo.formatFor(e.streamId)
            format = firstFormat
        }
        playerView.useController = !e.live
        if (e.live) lifecycleScope.launch(Dispatchers.IO) { repo.db.touchRecent(Kind.LIVE, e.streamId) }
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
        val url = if (e.live) XtreamApi.withLiveFormat(e.url, format) else e.url
        val item = MediaItem.Builder().setUri(url)
        if (url.substringBefore('?').endsWith(".m3u8")) item.setMimeType(MimeTypes.APPLICATION_M3U8)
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
        channelAdapter.markCurrent()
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
                    repo.db.clearProgress(e.key)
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
        if (e.live) {
            retryLive()
        } else {
            saveProgress()
            showMessage("Cannot play this title (${error.errorCodeName})")
        }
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

    private fun saveProgress() {
        val e = entry ?: return
        val p = player ?: return
        if (e.live) return
        val dur = p.duration
        val pos = p.currentPosition
        if (dur == C.TIME_UNSET || dur <= 0 || pos <= 0) return
        if (dur - pos < 20_000) repo.db.clearProgress(e.key) else repo.db.saveProgress(e.key, pos, dur)
    }

    // ------------------------------------------------------------------ overlay
    private fun showOverlay(e: PlayEntry) {
        title.text = if (e.live && e.number > 0) "${e.number}   ${e.title}" else e.title
        now.text = e.subtitle
        next.text = ""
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
        handler.postDelayed(hideOverlay, 5_000)
        epgJob?.cancel()
        if (e.live) {
            epgJob = lifecycleScope.launch {
                val list = repo.epg(e.streamId)
                if (entry !== e) return@launch
                val t = System.currentTimeMillis() / 1000
                val current = list.firstOrNull { it.start <= t && t < it.end } ?: list.firstOrNull()
                val following = list.firstOrNull { it.start >= (current?.end ?: t) && it !== current }
                if (current != null) {
                    if (current.start <= t && t < current.end) {
                        bar.progress = ((t - current.start) * 100 / (current.end - current.start)).toInt()
                        bar.visibility = View.VISIBLE
                    }
                    now.text = "${clock.format(Date(current.start * 1000))} – ${clock.format(Date(current.end * 1000))}   ${current.title}"
                }
                if (following != null) next.text = "Next  ${clock.format(Date(following.start * 1000))}   ${following.title}"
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
    }

    private fun showTrackMenu() {
        val p = player ?: return
        fun pick(label: String, type: Int) = Option(label) {
            runCatching { TrackSelectionDialogBuilder(this, label, p, type).build().show() }
        }
        val options = ArrayList<Option>()
        if (entry?.live == true) {
            options += Option("Channel list", R.drawable.ic_tv) { showChannels() }
            options += Option("Last channel", R.drawable.ic_replay) { lastChannel() }
        }
        options += pick("Audio track", C.TRACK_TYPE_AUDIO)
        options += pick("Subtitles", C.TRACK_TYPE_TEXT)
        options += Option("Picture size  ·  " + Choices.picture(repo.picture)) { Choices.choosePicture(this) { applyPicture() } }
        panel("Playback options", options)
    }

    // ------------------------------------------------------------------ channel list over the picture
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
        channelAdapter.notifyDataSetChanged()
        findViewById<TextView>(R.id.channelCount).text = "%,d".format(Playlist.size)
        if (channelPanel.visibility != View.VISIBLE) {
            channelPanel.visibility = View.VISIBLE
            channelPanel.translationX = -channelPanel.width.toFloat().coerceAtLeast(1f)
            channelPanel.animate().translationX(0f).setDuration(140).start()
        }
        channelList.selectedPosition = Playlist.index
        if (!channelList.requestFocus()) {
            // The first time, the rows do not exist until the panel has been laid out; the
            // highlight is handed over as soon as they do.
            val observer = channelList.viewTreeObserver
            observer.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    if (channelPanel.visibility != View.VISIBLE || channelList.requestFocus()) {
                        channelList.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    }
                }
            })
        }
        showChannelInfo(Playlist.index)
        keepChannelsOpen()
    }

    private fun hideChannels() {
        handler.removeCallbacks(closeChannels)
        channelInfoJob?.cancel()
        if (channelPanel.visibility != View.VISIBLE) return
        channelPanel.animate().cancel()
        channelPanel.visibility = View.GONE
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
            Playlist.channels(account, repo.liveFormat, all, at)
            then()
        }
    }

    /** What is on now for the highlighted channel, shown under the list. */
    private fun showChannelInfo(position: Int) {
        val nowLine = findViewById<TextView>(R.id.channelNow)
        channelInfoJob?.cancel()
        if (position !in 0 until Playlist.size) return
        val c = Playlist.entry(position)
        nowLine.text = ""
        channelInfoJob = lifecycleScope.launch {
            delay(400)   // only ask once the highlight has settled
            val list = repo.epg(c.streamId)
            val t = System.currentTimeMillis() / 1000
            val current = list.firstOrNull { it.start <= t && t < it.end }
            nowLine.text = current?.title ?: "No programme information"
        }
    }

    private fun pickChannel(position: Int) {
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
        override fun getItemCount() = if (entry?.live == true) Playlist.size else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelHolder {
            val h = ChannelHolder(LayoutInflater.from(parent.context).inflate(R.layout.row_channel, parent, false))
            h.itemView.findViewById<View>(R.id.star).visibility = View.GONE
            h.itemView.setOnClickListener { pickChannel(h.bindingAdapterPosition) }
            return h
        }

        override fun onBindViewHolder(holder: ChannelHolder, position: Int) {
            val c = Playlist.entry(position)
            holder.streamId = c.streamId
            holder.num.text = if (c.number > 0) c.number.toString() else (position + 1).toString()
            holder.name.text = c.title
            holder.initials.text = initials(c.title)
            holder.itemView.isActivated = position == Playlist.index
            if (c.icon.isEmpty()) {
                holder.icon.dispose()
                holder.icon.setImageDrawable(null)
            } else {
                val id = c.streamId
                holder.icon.load(c.icon) {
                    listener(onSuccess = { _, _ -> if (holder.streamId == id) holder.initials.text = "" })
                }
            }
        }

        override fun onViewRecycled(holder: ChannelHolder) {
            holder.icon.dispose()
        }

        /** Moves the "playing" marker without rebuilding the rows. */
        fun markCurrent() {
            for (i in 0 until channelList.childCount) {
                val child = channelList.getChildAt(i)
                child.isActivated = channelList.getChildAdapterPosition(child) == Playlist.index
            }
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
                Playlist.channels(account, repo.liveFormat, all, at)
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
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val e = entry ?: return super.dispatchKeyEvent(event)
        val down = event.action == KeyEvent.ACTION_DOWN
        if (e.live) {
            val first = down && event.repeatCount == 0
            if (channelPanel.visibility == View.VISIBLE) {
                keepChannelsOpen()
                return when (event.keyCode) {
                    KeyEvent.KEYCODE_BACK -> {
                        if (!down) hideChannels(); true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MENU -> {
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
                    if (down && event.repeatCount == 0) {
                        if (overlay.visibility == View.VISIBLE) hideOverlay.run() else showOverlay(e)
                    }
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (down && event.repeatCount == 0) showTrackMenu(); return true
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
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (down && Playlist.size > 1) zap(+1); return true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (down && Playlist.size > 1) zap(-1); return true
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
                    else -> showOverlay(e)
                }
            }
        }
        return true
    }

    private companion object {
        const val MAX_RETRIES = 4
    }
}
