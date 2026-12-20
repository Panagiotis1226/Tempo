package app.tempo.player.ui

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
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
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import app.tempo.player.data.Repo
import app.tempo.player.repo

/** Builds the player the same way for the full-screen player and for each screen of multi-screen. */
@OptIn(UnstableApi::class)
object Players {
    /**
     * @param software decode video in software rather than with the device's video chip
     * @param stats counts what the frame joiner did, for the stream details
     * @param shared one of several players on screen at once: it holds less ahead, and leaves the
     *   device's audio focus alone so that the players do not pause one another
     * @param started whether the stream being opened has shown a picture yet
     */
    fun build(context: Context, software: Boolean, stats: FrameStats, shared: Boolean = false, started: () -> Boolean): ExoPlayer {
        val repo = context.repo
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(repo.userAgent)
            .setAllowCrossProtocolRedirects(true)   // panels bounce streams to load balancers
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(15_000)
        // The hardware decoder is given whole frames (see WholeFrames.kt). The software one keeps
        // getting interlaced pictures a field at a time, which it is known to handle.
        val extractors = TempoExtractors(
            DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS,
            joinFields = !software,
            stats = stats,
        )
        // For boxes whose video chip shows a black or broken picture: Android's own software
        // decoders are tried before the chip's. Sound is not affected.
        val codecs = MediaCodecSelector { mime, secure, tunneling ->
            val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
            if (software && MimeTypes.isVideo(mime)) all.sortedBy { if (it.softwareOnly) 0 else 1 } else all
        }
        val renderers = DefaultRenderersFactory(context)
            // Hardware decoders first; the bundled software audio decoders only when the box has none.
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setMediaCodecSelector(codecs)
            // A video chip that is already busy with another screen refuses; the next decoder is then used.
            .setEnableDecoderFallback(true)
        // min and max held, then how much is needed to start, and to start again after a stall.
        // A small start threshold changes channel fastest; a large one rides out a weak connection.
        val (min, max, start, restart) = when {
            // Several streams share the memory: each keeps a quarter of a minute at most.
            shared -> listOf(5_000, 15_000, 1_000, 2_500)
            repo.buffer == Repo.BUFFER_SMALL -> listOf(8_000, 30_000, 500, 1_500)
            repo.buffer == Repo.BUFFER_LARGE -> listOf(30_000, 60_000, 5_000, 10_000)
            else -> listOf(15_000, 50_000, 1_000, 2_500)
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(min, max, start, restart)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val tracks = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setPreferredAudioLanguage(repo.audioLanguage.ifEmpty { null })
                .setPreferredTextLanguage(repo.subtitleLanguage.ifEmpty { null })
                .build()
        }
        val errors = object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val e = loadErrorInfo.exception
                // The server answered and said no before anything played: asking the same thing
                // again will not help. Failing at once lets the other stream format be tried
                // without a pause. Once a stream is running, a missing piece is retried as usual.
                if (!started() && e is HttpDataSource.InvalidResponseCodeException && e.responseCode in 400..499) return C.TIME_UNSET
                // With several streams on screen, asking again is the screen's decision: a stream
                // the provider cut for the account's limit must not be reopened behind its back.
                if (shared) return C.TIME_UNSET
                return super.getRetryDelayMsFor(loadErrorInfo)
            }
        }
        return ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http), extractors).setLoadErrorHandlingPolicy(errors)
            )
            .setLoadControl(loadControl)
            .setTrackSelector(tracks)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), !shared)
            .setSeekForwardIncrementMs(30_000)
            .setSeekBackIncrementMs(10_000)
            .build()
    }

    /** The status the server answered with, when a stream failed because the server refused it. */
    fun httpStatus(error: Throwable?): Int? {
        var e = error
        while (e != null) {
            if (e is HttpDataSource.InvalidResponseCodeException) return e.responseCode
            e = e.cause
        }
        return null
    }
}
