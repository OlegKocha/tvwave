package tv.tvwave.app

import android.app.Activity
import android.hardware.display.DisplayManager
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import kotlin.math.abs

/** Amlogic IPTV frequently omits frameRate in Format. Measure PTS, not network arrival timing.
 * Request only a same-resolution HDMI mode for this playback window; never change OS settings. */
internal class PlaybackDisplayMode(
    private val activity: Activity,
    private val player: ExoPlayer,
    private val supported: Boolean = Build.HARDWARE.contains("amlogic", ignoreCase = true),
    private val diagnostic: (String) -> Unit = {},
    val avSync: AvSyncMonitor = AvSyncMonitor()
):VideoFrameMetadataListener {
    private val main=Handler(Looper.getMainLooper())
    private var foreground=false
    private var fullscreen=false
    val presentation get() = if (fullscreen) "fullscreen" else "preview"
    private var displayManager: DisplayManager? = null
    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            @Suppress("DEPRECATION")
            if (id != activity.windowManager.defaultDisplay.displayId) return
            val mode = displayManager?.getDisplay(id)?.mode ?: return
            diagnostic("displayChanged view=$presentation mode=${mode.modeId} screen=${mode.physicalWidth}x${mode.physicalHeight} screenHz=${mode.refreshRate}")
        }
    }
    private var requested=false
    var requestedHz: Float? = null
        private set
    var measuredFps: String = "unknown"
        private set
    private var originalMode=0
    private var rate=0.0
    private var previous=Long.MIN_VALUE
    private val intervals=ArrayList<Long>(60)
    private var candidate=0.0
    private var stable=0
    private var reported=0.0
    private var released=false
    @Volatile private var generation=0
    private var frameGeneration=-1
    @Volatile private var tracing=false
    private var lastPts=Long.MIN_VALUE
    private var lastRelease=Long.MIN_VALUE
    private var samples=0
    private var ptsGaps=0
    private var releaseGaps=0
    private var cadenceUs=0L
    private var cadenceIntervals=0
    private var maxPtsUs=0L
    private var maxReleaseNs=0L
    fun traceFrames(enabled:Boolean){
        if(released || tracing==enabled)return
        tracing=enabled;resetFrameTrace()
        avSync.configure(enabled && player.isPlaying, player.playbackParameters.speed)
        if (enabled) {
            displayManager = activity.getSystemService(DisplayManager::class.java)
            displayManager?.registerDisplayListener(listener, main)
        } else {
            displayManager?.unregisterDisplayListener(listener)
            displayManager = null
        }
        if(!supported){if(enabled)player.setVideoFrameMetadataListener(this) else player.clearVideoFrameMetadataListener(this)}
    }
    @Synchronized fun resetFrameTrace(){
        avSync.reset()
        lastPts=Long.MIN_VALUE;lastRelease=Long.MIN_VALUE
        measuredFps="unknown"
        samples=0;ptsGaps=0;releaseGaps=0;cadenceUs=0;cadenceIntervals=0;maxPtsUs=0;maxReleaseNs=0
    }
    @Synchronized private fun trace(pts:Long,releaseNs:Long){
        if(lastPts!=Long.MIN_VALUE){
            val deltaPts=pts-lastPts;val deltaRelease=releaseNs-lastRelease
            if(deltaPts in 10_000L..100_000L){cadenceUs+=deltaPts;cadenceIntervals++}
            if(deltaPts>100_000)ptsGaps++
            if(deltaRelease>100_000_000)releaseGaps++
            maxPtsUs=maxOf(maxPtsUs,deltaPts);maxReleaseNs=maxOf(maxReleaseNs,deltaRelease)
        }
        samples++;lastPts=pts;lastRelease=releaseNs
    }
    @Synchronized fun frameSample():String{
        // IPTV often omits Format.frameRate. Estimate content cadence from media timestamps.
        val fps=if(cadenceIntervals>0)java.lang.String.format(java.util.Locale.ROOT,"%.2f",1_000_000.0*cadenceIntervals/cadenceUs) else "unknown"
        if (cadenceIntervals > 0) measuredFps = fps
        val result="framesScheduled=$samples measuredPtsFps=$fps ptsGapsOver100ms=$ptsGaps maxPtsGapMs=${maxPtsUs/1000} scheduledGapsOver100ms=$releaseGaps maxScheduledGapMs=${maxReleaseNs/1_000_000}"
        samples=0;ptsGaps=0;releaseGaps=0;cadenceUs=0;cadenceIntervals=0;maxPtsUs=0;maxReleaseNs=0
        return result
    }
    init {
        if (supported) {
            // Amlogic already uses the PTS-based controller below. A second, independent
            // Surface frame-rate hint can change HDMI output even for a small preview.
            player.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            player.setVideoFrameMetadataListener(this)
        }
    }
    override fun onVideoFrameAboutToBeRendered(pts:Long,releaseTimeNs:Long,format:Format,mediaFormat:MediaFormat?){
        if(tracing){
            avSync.video(pts,releaseTimeNs,System.nanoTime())
            trace(pts,releaseTimeNs)
        }
        if(!supported)return
        val currentGeneration=generation
        if(frameGeneration!=currentGeneration){frameGeneration=currentGeneration;previous=Long.MIN_VALUE;intervals.clear();stable=0;reported=0.0}
        val delta=pts-previous;previous=pts
        if(delta !in 10000L..100000L){intervals.clear();stable=0;return}
        intervals.add(delta)
        if(intervals.size<50)return
        val sorted=intervals.sorted();intervals.clear()
        val measured=1000000.0/sorted[sorted.size/2]
        val next=listOf(23.976,24.0,25.0,29.97,30.0,50.0,59.94,60.0).minBy{abs(it-measured)}
        if(abs(next-measured)>.15){stable=0;return}
        if(abs(candidate-next)<.01)stable++ else {candidate=next;stable=1}
        if(stable>=2&&abs(reported-next)>.01){reported=next;main.post{if(!released&&generation==currentGeneration){rate=next;apply()}}}
    }
    fun channelChanged(){generation++;rate=0.0}
    fun setForeground(value:Boolean){foreground=value;apply()}
    fun setFullscreen(value: Boolean) {
        if (released || fullscreen == value) return
        fullscreen = value
        if (tracing) diagnostic("view=$presentation")
        apply()
    }
    private fun apply(){
        if(!supported||released)return
        if(!foreground){restore();return}
        // Keep the current mode on Back. Restoring it here can itself blank the guide.
        // The last measured rate is still available on the second OK.
        if(!fullscreen || rate==0.0)return
        @Suppress("DEPRECATION") val display=activity.windowManager.defaultDisplay
        val current=display.mode
        // 25 fps / 50 fields per second should use 50 Hz; 30/60 should use 60 Hz.
        val target=when{rate in 24.8..25.2||rate in 49.8..50.2->50.0;rate>29.0->if(rate==29.97||rate==59.94)59.94 else 60.0;else->rate}
        val mode=display.supportedModes.filter{it.physicalWidth==current.physicalWidth&&it.physicalHeight==current.physicalHeight&&abs(it.refreshRate-target)<.2}.minByOrNull{abs(it.refreshRate-target)}?:return
        if(!requested&&abs(current.refreshRate-target)<.2)return
        val attrs=activity.window.attributes
        if(attrs.preferredDisplayModeId==mode.modeId)return
        if(!requested){originalMode=attrs.preferredDisplayModeId;requested=true}
        requestedHz=mode.refreshRate
        attrs.preferredDisplayModeId=mode.modeId;activity.window.attributes=attrs
        if (tracing) diagnostic("displayRequest view=$presentation mode=${mode.modeId} requestedHz=${mode.refreshRate} measuredFps=$rate")
        Log.i("TVWavePlayback","display requestedHz=${mode.refreshRate} measuredFps=$rate mode=${mode.modeId}")
    }
    private fun restore(){
        requestedHz=null
        if(requested){val attrs=activity.window.attributes;attrs.preferredDisplayModeId=originalMode;activity.window.attributes=attrs;requested=false}
    }
    fun release(){traceFrames(false);restore();released=true;main.removeCallbacksAndMessages(null)}
}
