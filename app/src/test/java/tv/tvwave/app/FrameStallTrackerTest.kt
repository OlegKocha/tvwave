package tv.tvwave.app

import org.junit.Assert.*
import org.junit.Test

class FrameStallTrackerTest {
    private val tracker = FrameStallTracker()
    private val lines = mutableListOf<String>()
    private fun sample(ms: Long, rendered: Int) = FrameStallTracker.Sample(ms, rendered, 0, 0, 0, ms, 30_000)

    @Test fun oneStartAndEndForFrozenPictureWithFullBuffer() {
        for (ms in listOf(0L,200,400,600,800)) tracker.observe(sample(ms, 20), lines::add)
        tracker.observe(sample(1000, 21), lines::add)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("videoStall=start observedGapMs=600"))
        assertTrue(lines[0].contains("bufferMs=30000"))
        assertTrue(lines[1].contains("reason=frames_advanced durationMs=1000 positionDeltaMs=1000"))
    }

    @Test fun pauseAndSeekDoNotAccumulateTimeIntoTheNextObservation() {
        tracker.observe(sample(0, 12), lines::add)
        tracker.observe(sample(200, 12), lines::add)
        tracker.reset("paused", sample(250, 12), lines::add)
        tracker.observe(sample(5000, 13), lines::add)
        tracker.reset("discontinuity", sample(5100, 13), lines::add)
        tracker.observe(sample(8000, 25), lines::add)
        assertTrue(lines.isEmpty())
    }
}
