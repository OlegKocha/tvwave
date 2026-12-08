package tv.tvwave.app

import android.app.Activity
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackDecoderDiagnosticsTest {
    @Test fun followsCodecLifetimeAcrossMediaItems() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync {
            val player = ExoPlayer.Builder(context).build()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val display = PlaybackDisplayMode(Activity(), player)
            try {
                val diagnostics = PlaybackDiagnostics(player, scope, PlaybackLog(context), display) { "" }
                val event = AnalyticsListener.EventTime(0, Timeline.EMPTY, 0, null, 0, Timeline.EMPTY, 0, null, 0, 0)
                val format = Format.Builder().setSampleMimeType("video/avc").build()
                val codec = "test.avc"
                val reuse = DecoderReuseEvaluation(codec, format, format, DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_FLUSH, 0)
                fun decoder() = diagnostics.snapshot(60f).decoder

                diagnostics.onVideoDecoderInitialized(event, codec, 0, 1)
                diagnostics.onMediaItemTransition(event, null, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
                assertEquals(codec, decoder())
                diagnostics.onVideoInputFormatChanged(event, format, reuse)
                assertEquals(codec, decoder())
                diagnostics.onVideoDecoderReleased(event, codec)
                assertNull(decoder())

                // A reuse evaluation also identifies the codec without a fresh init callback.
                diagnostics.onVideoInputFormatChanged(event, format, reuse)
                assertEquals(codec, decoder())
                diagnostics.onVideoDecoderInitialized(event, "replacement.avc", 1, 1)
                diagnostics.onVideoDecoderReleased(event, codec)
                assertEquals("replacement.avc", decoder())
            } finally {
                scope.cancel()
                display.release()
                player.release()
            }
        }
    }
}
