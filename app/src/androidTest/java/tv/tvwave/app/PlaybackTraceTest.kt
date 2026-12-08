package tv.tvwave.app

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DecoderCounters
import org.junit.Assert.*
import org.junit.Test

class PlaybackTraceTest {
    @Test fun rapidSeekAcceptsOnlyTheCurrentRequestAndReportsBothClocks() {
        val lines = mutableListOf<String>()
        val trace = PlaybackTrace(SystemClock.elapsedRealtime(), lines::add)
        val media = MediaItem.fromUri("tvwave-timeshift://0/index.m3u8")
        val counters = DecoderCounters()
        counters.skippedOutputBufferCount = 4
        val pause = trace.begin("pause", false)
        trace.opened(pause, media, counters)
        val seek = trace.begin("seek", true)
        trace.opened(seek, media, counters, 5000, windowOffsetUs = 10_400_000)
        assertNull(trace.seekEntry(media, 5_000_000))
        assertSame(seek, trace.seekEntry(media, 15_400_000))
        trace.seekAcknowledged(media, 1000)
        trace.firstFrame(media, seek.opened+1, seek.opened+2, counters)
        trace.seekAcknowledged(media, 5000)
        trace.firstFrame(media, seek.opened-1, seek.opened+3, counters)
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("result=superseded"))
        counters.skippedOutputBufferCount += 3
        trace.firstFrame(media, seek.opened+15, seek.opened+25, counters)
        assertEquals(2, lines.size)
        assertTrue(lines.last().contains("decoderSkippedByCallback=3"))
        assertTrue(lines.last().contains("openToFrameMs=15"))
        assertTrue(lines.last().contains("result=rendered"))
    }

    @Test fun resourceNumbersRestartAtEachSession() {
        val uri = Uri.parse("https://example.invalid/a")
        val trace = PlaybackTrace(0) {}
        assertEquals(1, trace.resource(uri))
        assertEquals(1, trace.resource(uri))
        val other=Uri.parse("https://example.invalid/b")
        assertEquals(2, trace.resource(other))
        assertEquals(1, PlaybackTrace(0) {}.resource(other))
    }
}
