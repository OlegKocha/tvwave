package tv.tvwave.app

import org.junit.Assert.*
import org.junit.Test

class FrameStallTrackerTest {
    private val tracker = FrameStallTracker()
    private val lines = mutableListOf<String>()
    private fun sample(ms: Long, rendered: Int) = FrameStallTracker.Sample(ms, rendered, 0, 0, 0, ms, 30_000)

    @Test fun oneStartAndEndForFrozenPictureWithFullBuffer() {
        for (ms in 0L..950L step 50) tracker.observe(sample(ms, 20), lines::add)
        tracker.observe(sample(1000, 21), lines::add)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("videoStall=start observedGapMs=150"))
        assertTrue(lines[0].contains("bufferMs=30000"))
        assertTrue(lines[1].contains("reason=frames_advanced durationMs=1000 positionDeltaMs=1000"))
    }

    @Test fun pauseAndSeekDoNotAccumulateTimeIntoTheNextObservation() {
        tracker.observe(sample(0, 12), lines::add)
        tracker.observe(sample(100, 12), lines::add)
        tracker.reset("paused", sample(250, 12), lines::add)
        tracker.observe(sample(5000, 13), lines::add)
        tracker.reset("discontinuity", sample(5100, 13), lines::add)
        tracker.observe(sample(8000, 25), lines::add)
        assertTrue(lines.isEmpty())
    }

    @Test fun repeatedShortFreezesFormOneCluster() {
        for (ms in 0L..2_200L step 50) {
            val rendered = (ms / 750 * 8 + ((ms % 750) - 350).coerceAtLeast(0) / 50).toInt()
            tracker.observe(sample(ms, rendered), lines::add)
        }
        assertEquals(3, lines.count { "videoStall=start" in it })
        assertEquals(3, lines.count { "videoStall=end" in it })
        assertEquals(1, lines.count { "videoStall=cluster count=3 spanMs=1500" in it })
    }

    @Test fun ignoreLongPollGapsAndDoNotGroupStarvationOrBuffering() {
        tracker.observe(sample(0, 1), lines::add)
        tracker.observe(sample(800, 1), lines::add)
        assertEquals(listOf("diagnosticPollGapMs=800"), lines)
        for (ms in 850L..3_850L step 50) {
            tracker.observe(sample(ms, (ms/300).toInt()).copy(
                buffer = if (ms < 2_000) 50 else 30_000, playing = ms < 2_000), lines::add)
        }
        assertTrue(lines.any { "buffered=false" in it })
        assertFalse(lines.any { "videoStall=cluster" in it })
    }

    @Test fun separateChannelsAndWidelySpacedStallsDoNotFormACluster() {
        for (n in 0..5) {
            if (n == 2 || n == 4) tracker.reset("media_change", null, lines::add)
            val start = n * 350L
            for (ms in start..start+300L step 50) tracker.observe(sample(ms,n),lines::add)
        }
        assertFalse(lines.any { "videoStall=cluster" in it })
        tracker.reset("paused",null,lines::add)
        for (ms in 0L..7_000L step 50) {
            val index = if (ms % 3_000 <= 250) (ms/3_000*60).toInt() else (ms/50).toInt()
            tracker.observe(sample(ms,index),lines::add)
        }
        assertFalse(lines.any { "videoStall=cluster" in it })
    }
}
