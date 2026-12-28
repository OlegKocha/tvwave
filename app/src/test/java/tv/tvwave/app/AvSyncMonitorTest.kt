package tv.tvwave.app

import androidx.media3.common.C
import org.junit.Assert.*
import org.junit.Test

class AvSyncMonitorTest {
    private val sync = AvSyncMonitor()
    private val now = 5_000_000_000L

    @Test fun projectAudioToReleaseTimeAndKeepBothDirections() {
        sync.configure(true, 1f)
        sync.audio(1_000_000, now)
        sync.video(1_030_000, now+30_000_000, now+10_000_000)
        sync.video(1_130_000, now+30_000_000, now+10_000_000)
        sync.video(940_000, now+30_000_000, now+10_000_000)
        val line = sync.sample(now+30_000_000)
        assertTrue(line, "avSamples=3" in line && "avMinMs=-90 avMaxMs=100 avAbsGe80ms=2" in line)
        sync.audio(2_000_000, now+1_000_000_000)
        assertTrue("audioAdvanceMs=1000" in sync.sample(now+1_000_000_000))
    }

    @Test fun noInventedSyncWithoutFreshAudioOrKnownReleaseTime() {
        sync.configure(true, 1f)
        sync.video(100_000, now, now)
        sync.audio(100_000, now)
        sync.video(100_000, C.TIME_UNSET, now)
        sync.video(100_000, now+500_000_000, now+500_000_000)
        assertTrue("avSamples=0 avUnavailable=3 avEstimateMs=unknown" in sync.sample(now+500_000_000))
    }

    @Test fun speedAndResetNeverMixMediaClocks() {
        sync.configure(true, 2f)
        sync.audio(1_000_000, now)
        sync.video(1_100_000, now+50_000_000, now)
        assertTrue("avEstimateMs=0" in sync.sample(now))
        sync.reset()
        sync.video(1_100_000, now, now)
        assertTrue("avSamples=0" in sync.sample(now))
        sync.configure(false, 1f)
        sync.audio(100_000, now)
        sync.video(200_000, now, now)
        assertTrue("avSamples=0 avUnavailable=0" in sync.sample(now))
    }
}
