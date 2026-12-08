package tv.tvwave.app

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import org.junit.Assert.*
import org.junit.Test

class TimeshiftVideoStreamTest {
    private class Queue : SampleStream {
        val skips = mutableListOf<Long>()
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun skipData(positionUs: Long): Int { skips += positionUs; return 0 }
        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int) =
            if (readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) C.RESULT_FORMAT_READ else C.RESULT_BUFFER_READ
    }

    private val holder = FormatHolder()
    private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

    @Test fun queuedVideoSkipsOnceAtOriginalTimeWithoutDelayingFormat() {
        val queue = Queue()
        var loaded = 0L
        val stream = RecordedVideo(queue, 3_540_000L) { loaded }
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, SampleStream.FLAG_REQUIRE_FORMAT))
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, 0))
        assertTrue(queue.skips.isEmpty())
        loaded = 4_000_000L
        repeat(2) { assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0)) }
        assertEquals(listOf(3_540_000L), queue.skips)
    }

    @Test fun supersededEntryCannotSkipOverTheNewPosition() {
        val queue = Queue()
        val stream = RecordedVideo(queue, 8_000_000L) { 0L }
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, 0))
        stream.cancelPendingSkip()
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
        assertTrue(queue.skips.isEmpty())
    }

    @Test fun aSecondSeekReplacesUnconsumedTargetsAndTheirDiagnostics() {
        val queue = Queue()
        var loaded = 0L
        val stream = RecordedVideo(queue, 9_000_000L) { loaded }
        val superseded = PlaybackTrace.Entry(1,"seek",true,0L)
        val current = PlaybackTrace.Entry(2,"seek",true,0L)
        stream.seek(7_000_000L, superseded)
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, 0))
        stream.seek(2_000_000L, current)
        loaded = 3_000_000L
        repeat(2) { assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0)) }
        assertEquals(listOf(2_000_000L), queue.skips)
        assertNull(superseded.skippedBeforeKey)
        assertEquals(0, current.skippedBeforeKey)
        stream.seek(0, null)
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
        assertEquals(listOf(2_000_000L), queue.skips)
    }

    @Test fun slowExtractorEventuallyHandsOffAvailableSamples() {
        val queue = Queue()
        val stream = RecordedVideo(queue, 5_000_000L) { 0L }
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, 0))
        SystemClock.sleep(300)
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
        assertEquals(listOf(5_000_000L), queue.skips)
    }
}
