package tv.tvwave.app

import android.app.Activity
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackDisplayModeTest {
    @Test fun amlogicPreviewNeverRequestsDisplayModes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var player: ExoPlayer
        lateinit var display: PlaybackDisplayMode
        instrumentation.runOnMainSync {
            player = ExoPlayer.Builder(instrumentation.targetContext).build()
            // Deliberately unattached: preview must never need an Activity window.
            display = PlaybackDisplayMode(Activity(), player, supported = true)
            display.setForeground(true)
        }
        try {
            val format = Format.Builder().setSampleMimeType("video/avc").build()
            for (stepUs in listOf(40_000L, 33_333L)) {
                instrumentation.runOnMainSync {
                    display.channelChanged()
                    display.setFullscreen(true)
                    display.setFullscreen(false)
                }
                // Two complete measurement batches trigger the asynchronous rate decision.
                repeat(101) { display.onVideoFrameAboutToBeRendered(it * stepUs, 0, format, null) }
                instrumentation.runOnMainSync {
                    assertEquals("preview", display.presentation)
                    assertNull(display.requestedHz)
                    assertEquals(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF, player.videoChangeFrameRateStrategy)
                }
            }
        } finally {
            instrumentation.runOnMainSync { display.release(); player.release() }
        }
    }
}
