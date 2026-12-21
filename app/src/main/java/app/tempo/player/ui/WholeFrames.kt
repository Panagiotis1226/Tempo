@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package app.tempo.player.ui

import android.net.Uri
import android.util.SparseArray
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.container.NalUnitUtil
import androidx.media3.container.ParsableNalUnitBitArray
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/*
 * Whole frames for the video decoder.
 *
 * The stock MPEG-TS reader cuts H.264 into the pieces the standard calls access units, and with
 * the settings live TV needs it cuts finer still:
 *
 *  - Asked to find picture boundaries itself (needed for streams that carry no delimiters), it
 *    also keeps cutting at the delimiters most streams do carry. Every picture then arrives as
 *    two buffers: one holding only the delimiter and headers, one holding the picture.
 *  - An interlaced picture sent as two fields arrives as two buffers, usually with one time
 *    between them. A field whose packet has no time of its own is left out altogether.
 *
 * Software decoders cope. Hardware decoders on TV sticks often do not: the picture stutters or
 * stops while the sound carries on. Players built on FFmpeg do not have the problem because
 * FFmpeg hands the decoder one buffer per frame. This file does the same, by joining the
 * pieces back together before they are queued for the decoder.
 */

/** Counts of what was joined, for the stream details shown in the player. */
class FrameStats {
    val fieldPairs = AtomicInteger()
    val headersJoined = AtomicInteger()
    val lostFields = AtomicInteger()
    /** The stream says its pictures may be interlaced, whether sent as fields or as frames. */
    val interlaced = AtomicBoolean()
}

/** The usual extractors, with the MPEG-TS one reading H.264 through [WholeFrameReaders]. */
class TempoExtractors(
    private val tsFlags: Int,
    private val joinFields: Boolean,
    private val stats: FrameStats? = null,
) : ExtractorsFactory {
    private val standard = DefaultExtractorsFactory().setTsExtractorFlags(tsFlags).setConstantBitrateSeekingEnabled(true)
    private var transcodeText = true
    private var subtitles: SubtitleParser.Factory = DefaultSubtitleParserFactory()

    @Synchronized
    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
        transcodeText = textTrackTranscodingEnabled
        standard.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        return this
    }

    @Synchronized
    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
        subtitles = subtitleParserFactory
        standard.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    @Synchronized
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): ExtractorsFactory {
        standard.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies)
        return this
    }

    @Synchronized
    override fun createExtractors(): Array<Extractor> = swap(standard.createExtractors())

    @Synchronized
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        swap(standard.createExtractors(uri, responseHeaders))

    private fun swap(list: Array<Extractor>): Array<Extractor> = Array(list.size) { i ->
        if (list[i] is TsExtractor) {
            TsExtractor(
                TsExtractor.MODE_SINGLE_PMT,
                if (transcodeText) 0 else TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                subtitles,
                TimestampAdjuster(0),
                WholeFrameReaders(tsFlags, joinFields, stats),
                TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES,
            )
        } else list[i]
    }
}

/** The usual readers for the streams inside an MPEG-TS, with H.264 video passed through [WholeFrames]. */
class WholeFrameReaders(
    flags: Int,
    private val joinFields: Boolean,
    private val stats: FrameStats? = null,
) : TsPayloadReader.Factory {
    private val standard = DefaultTsPayloadReaderFactory(flags)

    override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> = standard.createInitialPayloadReaders()

    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? {
        val reader = standard.createPayloadReader(streamType, esInfo) ?: return null
        return if (streamType == TsExtractor.TS_STREAM_TYPE_H264) Rewired(reader) else reader
    }

    /** The stock reader, writing its video through [WholeFrames] instead of straight to the queue. */
    private inner class Rewired(private val reader: TsPayloadReader) : TsPayloadReader {
        private var frames: WholeFrames? = null

        override fun init(timestampAdjuster: TimestampAdjuster, extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
            reader.init(timestampAdjuster, object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val track = extractorOutput.track(id, type)
                    return if (type == C.TRACK_TYPE_VIDEO) WholeFrames(track, joinFields, stats).also { frames = it } else track
                }

                override fun endTracks() = extractorOutput.endTracks()
                override fun seekMap(seekMap: SeekMap) = extractorOutput.seekMap(seekMap)
            }, idGenerator)
        }

        override fun seek() {
            reader.seek()
            frames?.reset()
        }

        override fun consume(data: ParsableByteArray, flags: Int) = reader.consume(data, flags)
    }
}

/**
 * Sits between the H.264 reader and the sample queue. The bytes pass straight through; only the
 * marks that say where one sample ends and the next begins are changed, so that
 *
 *  - a sample with no picture in it (a delimiter, parameter sets, SEI) is counted as the start
 *    of the picture that follows, and
 *  - when [joinFields] is set, the two fields of one interlaced frame become one sample.
 *
 * A sample is held back until the next one shows whether it belongs with it, which delays
 * nothing that can be seen: the next one is at most a frame away.
 */
class WholeFrames(
    private val out: TrackOutput,
    private val joinFields: Boolean,
    private val stats: FrameStats? = null,
) : TrackOutput {
    /** Where a picture starts in the bytes written so far, and which part of a frame it is. */
    private class Picture(val at: Long, val frameNum: Int, val parity: Int)

    private class Sample(var start: Long, var end: Long, val timeUs: Long, val flags: Int, val crypto: TrackOutput.CryptoData?, val picture: Picture?)

    private var written = 0L
    private var history = -1                 // the last four bytes, to spot 00 00 01 across calls
    private val pictures = ArrayDeque<Picture>()
    private var sps: NalUnitUtil.SpsData? = null

    // The start of a slice or a parameter set, copied aside to be read once it is complete.
    private val kept = ByteArray(KEEP_SPS)
    private var keptLength = 0
    private var keeping = NOTHING
    private var keepingAt = 0L

    private var heldField: Sample? = null    // a first field, waiting for its second
    private var heldHeaders: Sample? = null  // headers with no picture, waiting for the picture

    /** After a seek: nothing from before the jump may be joined to what comes after it. */
    fun reset() {
        history = -1
        pictures.clear()
        keeping = NOTHING
        heldField = null
        heldHeaders = null
    }

    override fun format(format: Format) = out.format(format)

    override fun durationUs(durationUs: Long) = out.durationUs(durationUs)

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        // Not how the H.264 reader writes; bytes that cannot be seen cannot be searched.
        val n = out.sampleData(input, length, allowEndOfInput, sampleDataPart)
        if (n > 0) {
            written += n
            history = -1
            finishKeeping()
        }
        return n
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        scan(data.data, data.position, length)
        out.sampleData(data, length, sampleDataPart)
    }

    private fun scan(bytes: ByteArray, from: Int, length: Int) {
        var h = history
        var i = from
        val end = from + length
        while (i < end) {
            val b = bytes[i].toInt() and 0xFF
            if (keeping != NOTHING && keptLength < keeping) kept[keptLength++] = b.toByte()
            h = (h shl 8) or b
            if (h and -0x100 == 0x100) {         // 00 00 01, then the unit's first byte
                val at = written + (i - from) - 3
                finishKeeping()
                when (b and 0x1F) {
                    NAL_SPS -> keep(KEEP_SPS, at, b)
                    NAL_SLICE, NAL_IDR -> if (sps?.frameMbsOnlyFlag == false) keep(KEEP_SLICE, at, b) else pictures.add(Picture(at, 0, FRAME))
                    NAL_PARTITION_A -> pictures.add(Picture(at, 0, FRAME))
                }
            }
            i++
        }
        history = h
        written += length
    }

    private fun keep(howMuch: Int, at: Long, firstByte: Int) {
        keeping = howMuch
        keepingAt = at
        kept[0] = firstByte.toByte()
        keptLength = 1
    }

    /** Reads what was copied aside: a parameter set tells whether fields are possible, a slice which field it is. */
    private fun finishKeeping() {
        val what = keeping
        if (what == NOTHING) return
        keeping = NOTHING
        if (what == KEEP_SPS) {
            sps = runCatching { NalUnitUtil.parseSpsNalUnit(kept, 0, keptLength) }.getOrNull() ?: sps
            if (sps?.frameMbsOnlyFlag == false) stats?.interlaced?.set(true)
            return
        }
        val s = sps
        var parity = FRAME
        var frameNum = 0
        var firstInPicture = true
        if (s != null) {
            runCatching {
                val bits = ParsableNalUnitBitArray(kept, 1, keptLength)
                firstInPicture = bits.readUnsignedExpGolombCodedInt() == 0     // first_mb_in_slice
                bits.readUnsignedExpGolombCodedInt()                           // slice_type
                bits.readUnsignedExpGolombCodedInt()                           // pic_parameter_set_id
                if (s.separateColorPlaneFlag) bits.skipBits(2)
                frameNum = bits.readBits(s.frameNumLength)
                if (!s.frameMbsOnlyFlag && bits.readBit()) parity = if (bits.readBit()) BOTTOM else TOP
            }
        }
        // Later slices of a picture say nothing new; only the first is kept.
        if (firstInPicture || pictures.isEmpty()) pictures.add(Picture(keepingAt, frameNum, parity))
    }

    private fun firstPicture(from: Long, to: Long): Picture? {
        for (p in pictures) {
            if (p.at >= to) return null
            if (p.at >= from) return p
        }
        return null
    }

    private fun pair(a: Picture?, b: Picture?) =
        a != null && b != null && a.parity != FRAME && b.parity != FRAME && a.parity != b.parity && a.frameNum == b.frameNum

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        // Whatever was being copied aside lies before the end of the data written, so it can be read now.
        if (keeping != NOTHING && keepingAt < written - offset) finishKeeping()
        val end = written - offset
        val now = Sample(end - size, end, timeUs, flags, cryptoData, firstPicture(end - size, end))

        if (now.picture == null) {
            // Nothing to show in it: it goes in front of the picture that follows.
            val headers = heldHeaders
            if (headers != null && headers.end == now.start) headers.end = now.end else heldHeaders = now
            return
        }
        val headers = heldHeaders
        heldHeaders = null
        if (headers != null && headers.end == now.start) {
            now.start = headers.start
            stats?.headersJoined?.incrementAndGet()
        }

        val first = heldField
        heldField = null
        if (first != null) {
            if (first.end == now.start && pair(first.picture, now.picture)) {
                // Two fields, one frame: shown at the first field's time.
                stats?.fieldPairs?.incrementAndGet()
                emit(Sample(first.start, now.end, first.timeUs, first.flags, first.crypto, first.picture))
                forget(now.end)
                return
            }
            if (first.end < now.start && pair(first.picture, firstPicture(first.end, now.start))) {
                // Its second field had no time of its own and was passed over. It is still in the
                // data, right behind the first, so the first is simply made to reach over it.
                first.end = now.start
                stats?.lostFields?.incrementAndGet()
            }
            emit(first)
        }
        if (joinFields && now.picture.parity != FRAME) heldField = now else emit(now)
        forget((heldField ?: now).start)
    }

    private fun emit(s: Sample) = out.sampleMetadata(s.timeUs, s.flags, (s.end - s.start).toInt(), (written - s.end).toInt(), s.crypto)

    private fun forget(before: Long) {
        while (pictures.isNotEmpty() && pictures.peekFirst().at < before) pictures.removeFirst()
    }

    private companion object {
        const val NAL_SLICE = 1
        const val NAL_PARTITION_A = 2
        const val NAL_IDR = 5
        const val NAL_SPS = 7
        const val FRAME = 0
        const val TOP = 1
        const val BOTTOM = 2
        const val NOTHING = 0
        const val KEEP_SLICE = 24     // enough of a slice to read which picture and which field it is
        const val KEEP_SPS = 512
    }
}
