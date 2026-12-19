package app.tempo.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.ByteArrayOutputStream

/** One sample as the decoder would get it. */
class Got(val timeUs: Long, val flags: Int, val bytes: ByteArray) {
    /** The types of the units in it, in order. */
    val units: List<Int> by lazy {
        val out = ArrayList<Int>()
        var i = 0
        while (i + 3 < bytes.size) {
            if (bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0 && bytes[i + 2].toInt() == 1) {
                out.add(bytes[i + 3].toInt() and 0x1F); i += 3
            } else i++
        }
        out
    }
    val pictures get() = units.count { it == 1 || it == 5 }
    val key get() = flags and C.BUFFER_FLAG_KEY_FRAME != 0
}

/** Collects what is written to one track. */
class Collector : TrackOutput {
    val data = ByteArrayOutputStream()
    val samples = ArrayList<Got>()
    var format: Format? = null
    override fun format(format: Format) { this.format = format }
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        val b = ByteArray(length)
        val n = input.read(b, 0, length)
        if (n > 0) data.write(b, 0, n)
        return n
    }
    override fun sampleData(d: ParsableByteArray, length: Int, sampleDataPart: Int) {
        data.write(d.data, d.position, length)
        d.skipBytes(length)
    }
    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        val all = data.toByteArray()
        val end = all.size - offset
        samples.add(Got(timeUs, flags, all.copyOfRange(end - size, end)))
    }
}

class Tracks : ExtractorOutput {
    val byType = HashMap<Int, Collector>()
    override fun track(id: Int, type: Int): TrackOutput = byType.getOrPut(type) { Collector() }
    override fun endTracks() = Unit
    override fun seekMap(seekMap: SeekMap) = Unit
    val video get() = byType[C.TRACK_TYPE_VIDEO]!!
}

/** Reads a whole transport stream with the given readers and returns what came out. */
fun readTs(bytes: ByteArray, readers: TsPayloadReader.Factory): Tracks {
    val extractor = TsExtractor(TsExtractor.MODE_SINGLE_PMT, 0, DefaultSubtitleParserFactory(), TimestampAdjuster(0), readers, TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES)
    val out = Tracks()
    extractor.init(out)
    var at = 0
    val reader = DataReader { target, offset, length ->
        if (at >= bytes.size) C.RESULT_END_OF_INPUT else minOf(length, bytes.size - at).also { System.arraycopy(bytes, at, target, offset, it); at += it }
    }
    val input = DefaultExtractorInput(reader, 0, C.LENGTH_UNSET.toLong())   // no length, as with a live stream
    val seek = PositionHolder()
    while (true) {
        val r = extractor.read(input, seek)
        if (r == Extractor.RESULT_END_OF_INPUT) break
        check(r != Extractor.RESULT_SEEK) { "did not expect a seek" }
    }
    return out
}
