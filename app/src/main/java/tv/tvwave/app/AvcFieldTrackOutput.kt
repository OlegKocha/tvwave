package tv.tvwave.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput

internal class FieldPairingHlsFactory(private val delegate: HlsExtractorFactory, private val incomplete: () -> Unit = {}) : HlsExtractorFactory by delegate {
    override fun createExtractor(uri: Uri, format: Format, captions: List<Format>?, adjuster: TimestampAdjuster,
                                 headers: Map<String, List<String>>, input: ExtractorInput, playerId: PlayerId): HlsMediaChunkExtractor =
        FieldPairingExtractor(delegate.createExtractor(uri, format, captions, adjuster, headers, input, playerId), incomplete)
}

private class FieldPairingExtractor(private val extractor: HlsMediaChunkExtractor, private val incomplete: () -> Unit) : HlsMediaChunkExtractor by extractor {
    private val video = mutableMapOf<Int, AvcFieldTrackOutput>()
    override fun init(output: ExtractorOutput) {
        video.clear()
        extractor.init(object : ForwardingExtractorOutput(output) {
            override fun track(id: Int, type: Int): TrackOutput {
                val target = super.track(id, type)
                return if (type == C.TRACK_TYPE_VIDEO) video.getOrPut(id) { AvcFieldTrackOutput(target, incomplete) } else target
            }
        })
    }

    override fun recreate(): HlsMediaChunkExtractor = FieldPairingExtractor(extractor.recreate(), incomplete)

    override fun onTruncatedSegmentParsed() {
        video.values.forEach { it.reset() }
        extractor.onTruncatedSegmentParsed()
    }
}

/** Media3's TS reader writes bytes before reporting sample boundaries (including lookahead).
 * Publish only complete field pairs, retaining the first field's PTS and sync flag. */
internal class AvcFieldTrackOutput(private val target: TrackOutput, private val incomplete: () -> Unit = {}) : ForwardingTrackOutput(target) {
    private var parser: AvcFieldSamples? = null
    private var awaitingFormat = true
    private var bytes = ByteArray(0)
    private var length = 0
    private val view = ParsableByteArray()
    private var pending: AvcFieldSamples.Field? = null
    private var firstBytes = ByteArray(0)
    private var firstSize = 0
    private var firstUs = 0L
    private var firstFlags = 0

    fun reset() {
        length = 0
        discardPending()
    }

    private fun discardPending() {
        if (pending != null) incomplete()
        pending = null
    }

    override fun format(format: Format) {
        val next = AvcFieldSamples.from(format)
        // The TS reader may already have written the beginning of the next sample.
        if (parser != null && next == null && length > 0) writeBytes(bytes, 0, length)
        discardPending()
        parser = next
        awaitingFormat = false
        if (next == null) length = 0
        super.format(format)
    }

    override fun sampleData(data: ParsableByteArray, size: Int) = sampleData(data, size, TrackOutput.SAMPLE_DATA_PART_MAIN)

    override fun sampleData(data: ParsableByteArray, size: Int, sampleDataPart: Int) {
        if (parser == null && !awaitingFormat) {
            super.sampleData(data, size, sampleDataPart)
            return
        }
        // TS payloads arrive a packet at a time. Bound memory even if a damaged stream
        // never emits another delimiter. Metadata spanning discarded bytes is skipped.
        if (size > MAX_SAMPLE_BYTES - length) length = 0
        if (size <= MAX_SAMPLE_BYTES) {
            if (bytes.size < length + size) bytes = bytes.copyOf(maxOf(length + size, bytes.size * 2).coerceAtMost(MAX_SAMPLE_BYTES))
            data.data.copyInto(bytes, length, data.position, data.position + size)
            length += size
        }
        // Before the format is known forward normally and retain a copy for a first
        // field whose header has already arrived. Output metadata always uses exact ranges.
        if (awaitingFormat) super.sampleData(data, size, sampleDataPart) else data.skipBytes(size)
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        val fields = parser
        if (fields == null) {
            super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            return
        }
        val end = length - offset
        val start = end - size
        if (start >= 0 && size > 0) {
            val picture = if (cryptoData != null || flags and C.BUFFER_FLAG_ENCRYPTED != 0) AvcFieldSamples.Frame
                          else fields.inspect(bytes, start, end)
            when {
                picture == AvcFieldSamples.Frame -> {
                    discardPending()
                    writeBytes(bytes, start, size)
                    target.sampleMetadata(timeUs, flags, size, 0, cryptoData)
                }
                picture is AvcFieldSamples.Field -> {
                    val first = pending
                    if (first != null && picture.completes(first) && timeUs - firstUs in 0..100_000L) {
                        writeBytes(firstBytes, 0, firstSize)
                        writeBytes(bytes, start, size)
                        val pairFlags = if (flags and C.BUFFER_FLAG_NOT_DEPENDED_ON == 0)
                            firstFlags and C.BUFFER_FLAG_NOT_DEPENDED_ON.inv() else firstFlags
                        target.sampleMetadata(firstUs, pairFlags, firstSize + size, 0, null)
                        pending = null
                    } else {
                        discardPending()
                        if (firstBytes.size < size) firstBytes = ByteArray(size)
                        bytes.copyInto(firstBytes, 0, start, end)
                        pending = picture
                        firstSize = size
                        firstUs = timeUs
                        firstFlags = flags
                    }
                }
                else -> discardPending()
            }
        } else discardPending()

        if (end > 0) {
            bytes.copyInto(bytes, 0, end, length)
            length = offset
        }
    }

    private fun writeBytes(data: ByteArray, start: Int, size: Int) {
        view.reset(data, start + size)
        view.position = start
        target.sampleData(view, size)
    }

    private companion object {
        const val MAX_SAMPLE_BYTES = 4 * 1024 * 1024
    }
}
