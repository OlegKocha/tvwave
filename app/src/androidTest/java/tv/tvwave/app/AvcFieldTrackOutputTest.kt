package tv.tvwave.app

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class AvcFieldTrackOutputTest {
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val start = byteArrayOf(0, 0, 0, 1)
    private fun format(progressive: Boolean = false) = Format.Builder()
        .setContainerMimeType(MimeTypes.VIDEO_MP2T).setSampleMimeType(MimeTypes.VIDEO_H264)
        .setInitializationData(if (progressive)
            listOf(start + hex("6742c028da01e0089f97011000000300100000030320f1832a"), start + hex("68ce0fc8"))
        else listOf(start + hex("67640028ac34a501e0111f780a10101014000003000400000300ca50"), start + hex("68ea575250")))
        .build()

    // first_mb=0, P slice, PPS 0, nine frame_num bits, field_pic_flag, bottom_field_flag.
    private fun slice(number: Int, bottom: Boolean?) : ByteArray {
        val bits = "111" + number.toString(2).padStart(9, '0') +
            when (bottom) { null -> "0"; true -> "11"; false -> "10" } + "1"
        return start + byteArrayOf(0x41) + bits.padEnd(16, '0').chunked(8).map { it.toInt(2).toByte() }.toByteArray()
    }

    private class Sink : ForwardingTrackOutput(DiscardingTrackOutput()) {
        val data = ByteArrayOutputStream()
        val samples = mutableListOf<ByteArray>()
        val timestamps = mutableListOf<Long>()
        val flags = mutableListOf<Int>()
        override fun sampleData(input: ParsableByteArray, size: Int) = sampleData(input, size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        override fun sampleData(input: ParsableByteArray, size: Int, part: Int) {
            data.write(input.data, input.position, size)
            input.skipBytes(size)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val end = data.size() - offset
            samples.add(data.toByteArray().copyOfRange(end-size,end))
            timestamps.add(timeUs)
            this.flags.add(flags)
        }
    }

    @Test fun missingTopOrBottomSkipsOnlyThatPictureEvenWithExtractorLookahead() {
        val sink = Sink()
        var discarded = 0
        val output = AvcFieldTrackOutput(sink) { discarded++ }
        val units = listOf(slice(0,false),slice(0,true),slice(1,false),slice(2,true),slice(3,false),slice(3,true))
        val data = units.reduce { a,b -> a+b }
        // TS extraction may pass read-ahead bytes before declaring the format or boundaries.
        output.sampleData(ParsableByteArray(data), data.size)
        output.format(format())
        var remaining = data.size
        units.forEachIndexed { index, bytes ->
            remaining -= bytes.size
            output.sampleMetadata(index * 20_000L, if(index==0) C.BUFFER_FLAG_KEY_FRAME else 0, bytes.size, remaining, null)
        }
        assertEquals(2,discarded)
        assertEquals(listOf(0L,80_000L),sink.timestamps)
        assertArrayEquals(units[0]+units[1],sink.samples[0])
        assertArrayEquals(units[4]+units[5],sink.samples[1])
        assertEquals(listOf(C.BUFFER_FLAG_KEY_FRAME,0),sink.flags)
    }

    @Test fun switchingToProgressiveKeepsAlreadyWrittenLookahead() {
        val sink = Sink()
        val output = AvcFieldTrackOutput(sink)
        output.format(format())
        val orphan = slice(5, false)
        val nextFrame = hex("123456")
        val bytes = orphan + nextFrame
        output.sampleData(ParsableByteArray(bytes), bytes.size)
        output.sampleMetadata(0, 0, orphan.size, nextFrame.size, null)
        output.format(format(progressive = true))
        output.sampleMetadata(40_000, C.BUFFER_FLAG_KEY_FRAME, nextFrame.size, 0, null)
        assertEquals(listOf(40_000L), sink.timestamps)
        assertArrayEquals(nextFrame, sink.samples.single())
    }

    @Test fun resetDropsPendingFieldAndCompletePicturesPassThrough() {
        val sink = Sink()
        val output = AvcFieldTrackOutput(sink)
        output.format(format())
        fun send(data: ByteArray, time: Long) {
            output.sampleData(ParsableByteArray(data),data.size)
            output.sampleMetadata(time,0,data.size,0,null)
        }
        send(slice(0,false),0)
        output.reset()
        send(slice(0,true),20_000)
        val frame = slice(1,null)
        val paired = slice(2,true)+slice(2,false)
        send(frame,40_000);send(paired,80_000)
        output.format(format(progressive=true))
        val untouched = hex("123456")
        send(untouched,120_000)
        assertEquals(listOf(40_000L,80_000L,120_000L),sink.timestamps)
        listOf(frame,paired,untouched).forEachIndexed { index, bytes -> assertArrayEquals(bytes,sink.samples[index]) }
    }
}
