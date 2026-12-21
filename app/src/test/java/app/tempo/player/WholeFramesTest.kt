package app.tempo.player

import androidx.media3.common.C
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.H264Reader
import androidx.media3.extractor.ts.SeiReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import app.tempo.player.ui.FrameStats
import app.tempo.player.ui.TempoExtractors
import app.tempo.player.ui.WholeFrameReaders
import app.tempo.player.ui.WholeFrames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * What the video decoder is handed from an MPEG-TS stream. Each test feeds H.264 through the
 * stock reader, with and without [WholeFrames] behind it, and looks at the buffers that come out.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class WholeFramesTest {
    private val liveFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS

    // ------------------------------------------------------------------ a real stream
    private val tiny: ByteArray get() = javaClass.classLoader!!.getResourceAsStream("tiny.ts")!!.readBytes()

    @Test
    fun every_buffer_holds_exactly_one_picture() {
        // As the app was set up before: a buffer with only headers in front of every picture.
        val before = readTs(tiny, DefaultTsPayloadReaderFactory(liveFlags)).video.samples
        assertTrue(before.count { it.pictures == 0 } >= 29)
        assertTrue(before.groupBy { it.timeUs }.any { it.value.size > 1 })

        for (hardware in listOf(false, true)) {
            val stats = FrameStats()
            val now = readTs(tiny, WholeFrameReaders(liveFlags, hardware, stats)).video.samples
            assertEquals(29, now.size)                      // 30 frames; the last waits for a successor that never comes
            assertTrue(now.all { it.pictures == 1 })
            assertTrue(now.all { it.units.first() == 9 })   // each starts at its delimiter, headers included
            assertEquals(now.size, now.map { it.timeUs }.toSet().size)
            assertTrue(now.first().key)
            assertEquals(listOf(9, 7, 8), now.first().units.take(3))   // the parameter sets travel with the keyframe
            assertEquals(3, now.count { it.key })
            assertEquals(0, stats.fieldPairs.get())
            // Nothing is lost or reordered: the buffers are the same stream, cut in different places.
            val was = before.fold(ByteArray(0)) { all, it -> all + it.bytes }
            val isNow = now.fold(ByteArray(0)) { all, it -> all + it.bytes }
            assertTrue(isNow.size > 3000 && was.copyOf(isNow.size).contentEquals(isNow))
        }
    }

    @Test
    fun the_players_extractors_use_it_for_transport_streams() {
        val made = TempoExtractors(liveFlags, joinFields = true).createExtractors()
        assertEquals(1, made.count { it is TsExtractor })
        assertTrue(made.size > 10)       // every other format is still there
    }

    // ------------------------------------------------------------------ streams built by hand
    private class Bits {
        private val out = ByteArrayOutputStream()
        private var current = 0
        private var count = 0
        fun bit(b: Int) = apply {
            current = (current shl 1) or (b and 1)
            if (++count == 8) { out.write(current); current = 0; count = 0 }
        }
        fun u(n: Int, value: Int) = apply { for (i in n - 1 downTo 0) bit(value shr i) }
        fun ue(value: Int) = apply {
            val v = value + 1
            val length = 32 - Integer.numberOfLeadingZeros(v)
            u(length - 1, 0); u(length, v)
        }
        fun done(): ByteArray {
            bit(1)
            while (count != 0) bit(0)
            return out.toByteArray()
        }
    }

    private fun nal(header: Int, payload: ByteArray): ByteArray {
        for (i in 0 until payload.size - 1) check(payload[i].toInt() != 0 || payload[i + 1].toInt() != 0) { "payload would need escaping" }
        return byteArrayOf(0, 0, 1, header.toByte()) + payload
    }

    private val aud = nal(0x09, byteArrayOf(0xF0.toByte()))

    private fun sps(interlaced: Boolean) = nal(
        0x67,
        Bits().u(8, 66).u(8, 0).u(8, 30)      // profile, constraints, level
            .ue(0)                            // id
            .ue(0)                            // frame numbers are 4 bits
            .ue(0).ue(0)                      // picture order type 0, 4 bits
            .ue(1).bit(0)                     // reference frames, no gaps
            .ue(10).ue(8)                     // size
            .bit(if (interlaced) 0 else 1)    // frame_mbs_only_flag
            .apply { if (interlaced) bit(0) } // no MBAFF
            .bit(1).bit(0).bit(0)             // direct 8x8, no cropping, no VUI
            .done(),
    )

    private val pps = nal(0x68, Bits().ue(0).ue(0).bit(0).bit(0).ue(0).ue(0).ue(0).done())

    private val top = 1
    private val bottom = 2

    /** One picture: a whole frame when [parity] is 0, otherwise one field of an interlaced frame. */
    private fun picture(interlaced: Boolean, frameNum: Int, parity: Int = 0, idr: Boolean = false, order: Int = frameNum * 2 + (if (parity == bottom) 1 else 0)): ByteArray {
        val b = Bits().ue(0).ue(if (idr) 7 else 5).ue(0).u(4, frameNum)
        if (interlaced) {
            b.bit(if (parity == 0) 0 else 1)
            if (parity != 0) b.bit(if (parity == bottom) 1 else 0)
        }
        if (idr) b.ue(0)
        b.u(4, order and 15)
        return nal(if (idr) 0x65 else 0x41, b.done() + ByteArray(40) { 0xAA.toByte() })
    }

    /** Feeds packets (a time, or null for none, and the bytes) through the stock reader. */
    private fun read(packets: List<Pair<Long?, ByteArray>>, whole: Boolean, joinFields: Boolean = true, stats: FrameStats? = null, seekBefore: Int = -1): List<Got> {
        val collector = Collector()
        val frames = WholeFrames(collector, joinFields, stats)
        val reader = H264Reader(SeiReader(emptyList(), "video/mp2t"), true, true, "video/mp2t")
        reader.createTracks(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = if (whole) frames else collector
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) = Unit
        }, TsPayloadReader.TrackIdGenerator(0, 1))
        packets.forEachIndexed { i, (time, bytes) ->
            if (i == seekBefore) { reader.seek(); frames.reset() }
            reader.packetStarted(time ?: C.TIME_UNSET, 0)
            // In pieces of awkward size, as packets of a transport stream are.
            var at = 0
            while (at < bytes.size) {
                val n = minOf(7 + (at % 5), bytes.size - at)
                reader.consume(ParsableByteArray(bytes.copyOfRange(at, at + n)))
                at += n
            }
            reader.packetFinished(false)
        }
        reader.packetFinished(true)
        return collector.samples
    }

    private fun ms(n: Int) = n * 40_000L

    @Test
    fun headers_go_with_their_picture() {
        val packets = (0 until 6).map { i ->
            ms(i) to (if (i == 0) aud + sps(false) + pps + picture(false, 0, idr = true) else aud + picture(false, i))
        }
        val before = read(packets, whole = false)
        assertEquals(listOf(listOf(9, 7, 8), listOf(5), listOf(9), listOf(1)), before.take(4).map { it.units })

        val now = read(packets, whole = true)
        assertEquals(listOf(listOf(9, 7, 8, 5)) + List(5) { listOf(9, 1) }, now.map { it.units })
        assertEquals((0 until 6).map { ms(it) }, now.map { it.timeUs })
        assertEquals(listOf(true, false, false, false, false, false), now.map { it.key })
    }

    @Test
    fun a_stream_without_delimiters_still_comes_out_a_picture_at_a_time() {
        val packets = (0 until 6).map { i ->
            ms(i) to (if (i == 0) sps(false) + pps + picture(false, 0, idr = true) else picture(false, i))
        }
        val now = read(packets, whole = true)
        assertEquals(listOf(listOf(5), listOf(1), listOf(1), listOf(1), listOf(1), listOf(1)), now.map { it.units })
        assertEquals((0 until 6).map { ms(it) }, now.map { it.timeUs })
    }

    @Test
    fun two_fields_sent_together_become_one_frame_for_the_hardware_decoder() {
        // One packet, one time, both fields: how broadcasters usually send interlaced pictures.
        val packets = (0 until 6).map { i ->
            val head = if (i == 0) aud + sps(true) + pps else aud
            ms(i) to (head + picture(true, i, top, idr = i == 0) + aud + picture(true, i, bottom))
        }
        val stats = FrameStats()
        val hardware = read(packets, whole = true, joinFields = true, stats = stats)
        assertEquals(listOf(9, 7, 8, 5, 9, 1), hardware.first().units)
        assertTrue(hardware.drop(1).all { it.units == listOf(9, 1, 9, 1) })
        assertEquals((0 until 6).map { ms(it) }, hardware.map { it.timeUs })
        assertEquals(listOf(true, false, false, false, false, false), hardware.map { it.key })
        assertEquals(6, stats.fieldPairs.get())

        // The software decoder keeps getting fields, as before, minus the empty buffers.
        val software = read(packets, whole = true, joinFields = false)
        assertTrue(software.all { it.pictures == 1 })
        assertEquals(listOf(ms(0), ms(0), ms(1), ms(1)), software.take(4).map { it.timeUs })
    }

    @Test
    fun a_second_field_sent_without_a_time_is_not_lost() {
        val packets = ArrayList<Pair<Long?, ByteArray>>()
        for (i in 0 until 6) {
            packets += ms(i) to ((if (i == 0) aud + sps(true) + pps else aud) + picture(true, i, top, idr = i == 0))
            packets += null to (aud + picture(true, i, bottom))
        }
        // The stock reader drops what has no time: the decoder would get half of every frame.
        assertEquals(0, read(packets, whole = false).count { it.units.contains(1) && it.units.contains(5) })
        assertTrue(read(packets, whole = false).filter { it.pictures > 0 }.all { it.pictures == 1 })
        assertEquals(6, read(packets, whole = false).count { it.pictures == 1 })

        val stats = FrameStats()
        val now = read(packets, whole = true, stats = stats)
        assertEquals(listOf(9, 7, 8, 5, 9, 1), now.first().units)
        assertTrue(now.drop(1).all { it.units == listOf(9, 1, 9, 1) })
        assertEquals((0 until 5).map { ms(it) }, now.map { it.timeUs })
        assertEquals(5, stats.lostFields.get())
    }

    @Test
    fun a_stream_is_known_to_be_interlaced_however_its_pictures_are_sent() {
        // Interlaced pictures sent as whole frames: nothing to join, but picture enhancement
        // has to know, because the device only deinterlaces on its own route to the screen.
        val frames = (0 until 4).map { i ->
            ms(i) to (if (i == 0) aud + sps(true) + pps + picture(true, 0, idr = true) else aud + picture(true, i))
        }
        var stats = FrameStats()
        read(frames, whole = true, stats = stats)
        assertTrue(stats.interlaced.get())
        assertEquals(0, stats.fieldPairs.get())

        val progressive = (0 until 4).map { i ->
            ms(i) to (if (i == 0) aud + sps(false) + pps + picture(false, 0, idr = true) else aud + picture(false, i))
        }
        stats = FrameStats()
        read(progressive, whole = true, stats = stats)
        assertFalse(stats.interlaced.get())
    }

    @Test
    fun pictures_that_are_not_two_halves_of_one_frame_are_left_apart() {
        val packets = listOf(
            ms(0) to (aud + sps(true) + pps + picture(true, 0, top, idr = true)),
            ms(1) to (aud + picture(true, 1, top)),                 // a top field of another frame
            ms(2) to (aud + picture(true, 2)),                      // a whole frame
            ms(3) to (aud + picture(true, 3, bottom)),              // bottom first...
            ms(4) to (aud + picture(true, 3, top)),                 // ...then its top: a pair
            ms(5) to (aud + picture(true, 4)),
            ms(6) to (aud + picture(true, 5)),
        )
        val now = read(packets, whole = true)
        assertEquals(
            listOf(listOf(9, 7, 8, 5), listOf(9, 1), listOf(9, 1), listOf(9, 1, 9, 1), listOf(9, 1), listOf(9, 1)),
            now.map { it.units },
        )
        assertEquals(listOf(ms(0), ms(1), ms(2), ms(3), ms(5), ms(6)), now.map { it.timeUs })
    }

    @Test
    fun nothing_is_joined_across_a_seek() {
        val packets = listOf(
            ms(0) to (aud + sps(true) + pps + picture(true, 0, top, idr = true)),
            ms(50) to (aud + sps(true) + pps + picture(true, 0, bottom)),      // same numbers, another place in the stream
            ms(51) to (aud + picture(true, 1)),
            ms(52) to (aud + picture(true, 2)),
        )
        val now = read(packets, whole = true, seekBefore = 1)
        assertTrue(now.none { it.pictures > 1 })
        assertEquals(listOf(ms(50), ms(51), ms(52)), now.map { it.timeUs })
    }
}
