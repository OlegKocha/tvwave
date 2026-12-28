package tv.tvwave.app

import androidx.media3.common.C
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import kotlin.math.abs

/** Video PTS minus the estimated audio media time at the planned frame release.
 * This measures player scheduling, not speaker/HDMI latency or lip sync in the source. */
internal class AvSyncMonitor {
    @Volatile var enabled = false
        private set
    private var audioUs: Long? = null
    private var audioNs = 0L
    private var previousAudioUs: Long? = null
    private var speed = 1f
    private var samples = 0
    private var sumUs = 0L
    private var minUs = Long.MAX_VALUE
    private var maxUs = Long.MIN_VALUE
    private var over80 = 0
    private var rejected = 0

    @Synchronized fun configure(active: Boolean, playbackSpeed: Float) {
        enabled = active
        speed = playbackSpeed
        reset()
    }

    @Synchronized fun reset() {
        audioUs = null
        previousAudioUs = null
        clearStats()
    }

    private fun clearStats() {
        samples = 0
        sumUs = 0
        minUs = Long.MAX_VALUE
        maxUs = Long.MIN_VALUE
        over80 = 0
        rejected = 0
    }

    @Synchronized fun audio(positionUs: Long, nowNs: Long) {
        if (!enabled) return
        audioUs = positionUs
        audioNs = nowNs
    }

    @Synchronized fun video(ptsUs: Long, releaseNs: Long, nowNs: Long) {
        if (!enabled) return
        val audio = audioUs
        if (audio == null || nowNs - audioNs !in 0L..100_000_000L ||
            releaseNs == C.TIME_UNSET || ptsUs == C.TIME_UNSET ||
            releaseNs - nowNs !in -100_000_000L..200_000_000L) {
            rejected++
            return
        }
        val skew = ptsUs - audio - ((releaseNs-audioNs)/1000.0 * speed).toLong()
        sumUs += skew
        samples++
        minUs = minOf(minUs, skew)
        maxUs = maxOf(maxUs, skew)
        if (abs(skew) >= 80_000L) over80++
    }

    @Synchronized fun recentAudioMs(nowNs: Long): Long? =
        audioUs?.takeIf { enabled && nowNs - audioNs in 0L..100_000_000L }?.div(1000L)

    @Synchronized fun sample(nowNs: Long): String {
        val current = audioUs?.takeIf { nowNs - audioNs in 0L..100_000_000L }
        val delta = previousAudioUs?.let { old -> current?.let { (it-old)/1000 } }
        previousAudioUs = current
        val stats = if (samples == 0) "avEstimateMs=unknown" else
            "avEstimateMs=${sumUs/samples/1000} avMinMs=${minUs/1000} avMaxMs=${maxUs/1000} avAbsGe80ms=$over80"
        val result = "audioAdvanceMs=${delta ?: "unknown"} avSamples=$samples avUnavailable=$rejected $stats"
        clearStats()
        return result
    }
}

/** Observe ExoPlayer's own clock reads. Never poll, move, or retain audio buffers. */
internal class ObservedAudioSink(sink: AudioSink, private val sync: AvSyncMonitor) : ForwardingAudioSink(sink) {
    private var offsetUs = C.TIME_UNSET

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
        offsetUs = outputStreamOffsetUs
        if (sync.enabled) sync.reset()
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val position = super.getCurrentPositionUs(sourceEnded)
        if (sync.enabled && offsetUs != C.TIME_UNSET && position != AudioSink.CURRENT_POSITION_NOT_SET) {
            sync.audio(position - offsetUs, System.nanoTime())
        }
        return position
    }

    override fun flush() {
        super.flush()
        if (sync.enabled) sync.reset()
    }

    override fun handleDiscontinuity() {
        super.handleDiscontinuity()
        if (sync.enabled) sync.reset()
    }
}
