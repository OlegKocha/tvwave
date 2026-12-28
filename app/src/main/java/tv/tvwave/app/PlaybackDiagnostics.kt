package tv.tvwave.app

import android.util.Log
import android.os.SystemClock
import android.os.Build
import android.media.MediaCodecList
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.common.Format
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource

/** Timing/counters only. Never logs stream URLs, headers or provider credentials. */
internal class PlaybackDiagnostics(private val player:ExoPlayer,scope:CoroutineScope,
    private val log:PlaybackLog,private val display:PlaybackDisplayMode,private val playbackContext:()->String):AnalyticsListener {
    private var decoderName:String?=null
    // Lifetime counters remain available when the user starts logging after the first stutter.
    private val playerStarted = SystemClock.elapsedRealtime()
    private var playingSince: Long? = null
    private var decoderSince: Long? = null
    private var decoderStarts = 0
    private var decoderReuses = 0
    private var currentReuses = 0
    private var hardware:Boolean?=null
    private val dropped=java.util.ArrayDeque<Pair<Long,Int>>()
    private fun pruneDrops(now:Long){while(dropped.peekFirst()?.let{now-it.first>=60000}==true)dropped.removeFirst()}
    fun snapshot(refreshRate:Float):PlaybackHealth {
        val now=SystemClock.elapsedRealtime();pruneDrops(now)
        val speed=player.playbackParameters.speed.coerceAtLeast(.1f)
        val buffered=(player.totalBufferedDuration.coerceAtLeast(0)/speed).toLong()
        val target=DefaultLoadControl.DEFAULT_MAX_BUFFER_MS.toLong()
        val f=player.videoFormat
        return PlaybackHealth(buffered,target,dropped.sumOf{it.second},f?.frameRate?.takeIf{it>0},refreshRate.takeIf{it>0},f?.sampleMimeType,decoderName,hardware)
    }
    private val stalls = FrameStallTracker()
    private val firstFrameWait = FirstFrameWait()
    private var waitCause = "initial"
    private var lastFrameSample: FrameStallTracker.Sample? = null
    private var awaitingProgress = false
    private var countAtReset = 0
    private var lastCounters: androidx.media3.exoplayer.DecoderCounters? = null
    private fun stallEvent(line: String) {
        val source = player.currentMediaItem?.localConfiguration?.uri?.let(::mediaOrigin) ?: "none"
        log.event("$line source=$source state=${stateName(player.playbackState)} measuredFps=${display.measuredFps} decoder=$decoderName ${playbackContext()}")
    }
    private fun resetStall(reason: String) {
        stalls.reset(reason, lastFrameSample, ::stallEvent)
        firstFrameWait.reset()
        waitCause = reason
        lastFrameSample = null
        awaitingProgress = true
        countAtReset = player.videoDecoderCounters?.renderedOutputBufferCount ?: 0
    }
    private fun checkFrames() {
        val counters = player.videoDecoderCounters
        if (counters !== lastCounters) { resetStall("decoder_changed"); lastCounters = counters }
        if (!player.playWhenReady || player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
            player.playbackState !in Player.STATE_BUFFERING..Player.STATE_READY || player.videoFormat == null || counters == null) {
            resetStall("playback_interrupted")
            return
        }
        counters.ensureUpdated()
        if (awaitingProgress) {
            val progressed = counters.renderedOutputBufferCount > 0 && counters.renderedOutputBufferCount != countAtReset
            val now = SystemClock.elapsedRealtime()
            firstFrameWait.observe(now, player.isPlaying && player.playbackState == Player.STATE_READY,
                progressed, display.avSync.recentAudioMs(System.nanoTime())) { line ->
                stallEvent("$line after=$waitCause bufferMs=${player.totalBufferedDuration} " +
                    "positionMs=${player.currentPosition} decoderAgeMs=${decoderSince?.let { now-it } ?: "unknown"}")
            }
            if (!progressed) return
        }
        awaitingProgress = false
        val sample = FrameStallTracker.Sample(SystemClock.elapsedRealtime(), counters.renderedOutputBufferCount,
            counters.droppedBufferCount, counters.skippedOutputBufferCount, log.trace?.incompleteFields?.get() ?: 0,
            player.currentPosition, player.totalBufferedDuration, player.isPlaying)
        lastFrameSample = sample
        stalls.observe(sample, ::stallEvent)
    }
    private fun recordSample(){
        val now = SystemClock.elapsedRealtime()
        val lifetime = "playerAgeMs=${now-playerStarted} playingForMs=${playingSince?.let { now-it } ?: 0} " +
            "decoderAgeMs=${decoderSince?.let { now-it } ?: "unknown"} decoderStarts=$decoderStarts " +
            "decoderReuses=$decoderReuses currentDecoderReuses=$currentReuses"
        val counters=player.videoDecoderCounters
        counters?.ensureUpdated()
        val f=player.videoFormat
        val source=when(player.currentMediaItem?.localConfiguration?.uri?.scheme){null->"none";"tvwave-timeshift"->"timeshift";else->"provider"}
        log.event("sample ${playbackContext()} source=$source state=${stateName(player.playbackState)} playing=${player.isPlaying} playWhenReady=${player.playWhenReady} suppression=${suppressionName(player.playbackSuppressionReason)} positionMs=${player.currentPosition} bufferMs=${player.totalBufferedDuration} speed=${player.playbackParameters.speed} video=${f?.sampleMimeType} resolution=${f?.width}x${f?.height} fps=${f?.frameRate} decoder=$decoderName hardware=$hardware rendered=${counters?.renderedOutputBufferCount} dropped=${counters?.droppedBufferCount} skipped=${counters?.skippedOutputBufferCount} incompleteFields=${log.trace?.incompleteFields?.get()} ${display.frameSample()} $lifetime ${display.avSync.sample(System.nanoTime())}")
    }
    private fun suppressionName(reason: Int) = when (reason) {
        Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "none"
        Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "audio_focus"
        Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT -> "audio_output"
        Player.PLAYBACK_SUPPRESSION_REASON_SCRUBBING -> "scrubbing"
        else -> reason.toString()
    }

    override fun onPlayWhenReadyChanged(e: AnalyticsListener.EventTime, playWhenReady: Boolean, reason: Int) {
        if (!log.active) return
        if (!playWhenReady) resetStall("paused") else if (awaitingProgress) waitCause = "resume"
        val cause = when (reason) {
            Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "player_api"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "audio_focus_loss"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "audio_route_change"
            Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote"
            Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "end_of_item"
            Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "suppressed_too_long"
            else -> reason.toString()
        }
        log.event("playWhenReady=$playWhenReady reason=$cause")
    }

    override fun onPlaybackSuppressionReasonChanged(e: AnalyticsListener.EventTime, reason: Int) {
        if (log.active) log.event("suppression=${suppressionName(reason)}")
    }

    override fun onRenderedFirstFrame(e: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
        val trace = log.trace ?: return
        val callback = SystemClock.elapsedRealtime()
        val item = if (e.windowIndex in 0 until e.timeline.windowCount)
            e.timeline.getWindow(e.windowIndex, androidx.media3.common.Timeline.Window()).mediaItem else null
        val origin = item?.localConfiguration?.uri?.let(::mediaOrigin) ?: "unknown"
        trace.emit("firstFrame decoder=$decoderName source=$origin renderAtMs=${renderTimeMs-trace.started} " +
            "callbackAtMs=${callback-trace.started} callbackDelayMs=${callback-renderTimeMs} view=${display.presentation}")
        trace.firstFrame(item, renderTimeMs, callback, player.videoDecoderCounters)
    }
    private fun stateName(state:Int)=when(state){Player.STATE_IDLE->"idle";Player.STATE_BUFFERING->"buffering";Player.STATE_READY->"ready";Player.STATE_ENDED->"ended";else->"unknown"}
    override fun onPlaybackStateChanged(e:AnalyticsListener.EventTime,state:Int){
        if(log.active)log.event("state=${stateName(state)} bufferMs=${player.totalBufferedDuration}")
    }
    override fun onIsPlayingChanged(e:AnalyticsListener.EventTime,isPlaying:Boolean){
        playingSince = if (isPlaying) SystemClock.elapsedRealtime() else null
        if(log.active){
            if (!isPlaying) resetStall("not_playing")
            log.event("playing=$isPlaying")
            display.resetFrameTrace()
            display.avSync.configure(isPlaying, player.playbackParameters.speed)
        }
    }
    override fun onPlaybackParametersChanged(e: AnalyticsListener.EventTime, parameters: androidx.media3.common.PlaybackParameters) {
        if (log.active) display.avSync.configure(player.isPlaying, parameters.speed)
    }
    override fun onAudioPositionAdvancing(e: AnalyticsListener.EventTime, start: Long) {
        if (log.active) log.event("audioPositionAdvancing=true")
    }
    override fun onAudioSinkError(e: AnalyticsListener.EventTime, error: Exception) {
        if (log.active) log.event("audioSinkError=${error.javaClass.simpleName}")
    }
    override fun onAudioCodecError(e: AnalyticsListener.EventTime, error: Exception) {
        if (log.active) log.event("audioCodecError=${error.javaClass.simpleName}")
    }
    override fun onVideoFrameProcessingOffset(e: AnalyticsListener.EventTime, totalProcessingOffsetUs: Long, frameCount: Int) {
        if (log.active && frameCount > 0) log.event("videoProcessingOffsetAvgUs=${totalProcessingOffsetUs/frameCount} frames=$frameCount")
    }
    override fun onPositionDiscontinuity(e:AnalyticsListener.EventTime,old:Player.PositionInfo,new:Player.PositionInfo,reason:Int){
        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)
            log.trace?.seekAcknowledged(new.mediaItem, new.positionMs)
        if(log.active){resetStall(if(reason == Player.DISCONTINUITY_REASON_SEEK) "seek" else "discontinuity");log.event("discontinuity reason=$reason");display.resetFrameTrace()}
    }
    override fun onPlayerError(e:AnalyticsListener.EventTime,error:PlaybackException){
        if(log.active){log.trace?.cancel("player_error");log.event("playerError=${error.errorCodeName}")}
    }
    override fun onAudioUnderrun(e:AnalyticsListener.EventTime,bufferSize:Int,bufferSizeMs:Long,elapsedSinceLastFeedMs:Long){
        if(log.active)log.event("audioUnderrun bufferMs=$bufferSizeMs sinceFeedMs=$elapsedSinceLastFeedMs")
    }
    private fun event(line:String){Log.i("TVWavePlayback",line);log.event(line)}
    override fun onMediaItemTransition(e:AnalyticsListener.EventTime,item:androidx.media3.common.MediaItem?,reason:Int){dropped.clear();if(log.active){resetStall("media_change");log.event("mediaItemChanged reason=$reason");display.resetFrameTrace()}}
    override fun onVideoDisabled(e:AnalyticsListener.EventTime,counters:androidx.media3.exoplayer.DecoderCounters){dropped.clear()}
    init {
        player.addAnalyticsListener(this)
        scope.launch {
            log.status.map { it.phase==PlaybackLog.Phase.RECORDING }.distinctUntilChanged().collectLatest { enabled ->
                display.traceFrames(enabled)
                resetStall("log_session")
                if (enabled) {
                    var nextSample = 0L
                    while (true) {
                        val now = SystemClock.elapsedRealtime()
                        if (now >= nextSample) { recordSample(); nextSample = now + 1000 }
                        checkFrames()
                        delay(FrameStallTracker.POLL_MS)
                    }
                }
            }
        }
        scope.launch { while(true){
            delay(10000)
            if(player.playWhenReady){
                val c=player.videoDecoderCounters;c?.ensureUpdated()
                val f=player.videoFormat
                Log.i("TVWavePlayback","sample state=${player.playbackState} playing=${player.isPlaying} bufferMs=${player.totalBufferedDuration} speed=${player.playbackParameters.speed} size=${f?.width}x${f?.height} fps=${f?.frameRate} rendered=${c?.renderedOutputBufferCount} dropped=${c?.droppedBufferCount} skipped=${c?.skippedOutputBufferCount} maxDrop=${c?.maxConsecutiveDroppedBufferCount}")
            }
        }}
    }
    // A media item may change while the renderer keeps the very same codec.
    private fun rememberDecoder(name: String) {
        if (decoderName == name) return
        decoderName = name
        hardware = if (Build.VERSION.SDK_INT >= 29) runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { it.name == name }?.isHardwareAccelerated
        }.getOrNull() else null
    }

    override fun onVideoDecoderInitialized(e: AnalyticsListener.EventTime, name: String, t: Long, duration: Long) {
        decoderStarts++
        decoderSince = SystemClock.elapsedRealtime()
        currentReuses = 0
        rememberDecoder(name)
        event("decoder=$name initMs=$duration")
    }

    override fun onVideoDecoderReleased(e: AnalyticsListener.EventTime, name: String) {
        if (log.active) log.event("decoderReleased=$name")
        if (decoderName == name) {
            decoderSince = null
            currentReuses = 0
            decoderName = null
            hardware = null
        }
    }

    override fun onVideoInputFormatChanged(e: AnalyticsListener.EventTime, f: Format, reuse: DecoderReuseEvaluation?) {
        if (reuse != null && reuse.result != DecoderReuseEvaluation.REUSE_RESULT_NO) {
            if (decoderName != reuse.decoderName) {
                decoderSince = null
                currentReuses = 0
            }
            decoderReuses++
            currentReuses++
            rememberDecoder(reuse.decoderName)
        }
        event("video mime=${f.sampleMimeType} codecs=${f.codecs} size=${f.width}x${f.height} fps=${f.frameRate} reuse=${reuse?.result} evaluatedDecoder=${reuse?.decoderName} discardReasons=${reuse?.discardReasons} view=${display.presentation} colorTransfer=${f.colorInfo?.colorTransfer} colorSpace=${f.colorInfo?.colorSpace} colorRange=${f.colorInfo?.colorRange}")
    }
    override fun onDroppedVideoFrames(e:AnalyticsListener.EventTime,count:Int,elapsed:Long){val now=SystemClock.elapsedRealtime();pruneDrops(now);dropped.addLast(now to count);event("dropped=$count elapsedMs=$elapsed")}
    override fun onLoadCompleted(e:AnalyticsListener.EventTime,info:LoadEventInfo,data:MediaLoadData){
        if (data.dataType == androidx.media3.common.C.DATA_TYPE_MEDIA) {
            val line = "segment bytes=${info.bytesLoaded} loadMs=${info.loadDurationMs} mediaMs=${data.mediaEndTimeMs-data.mediaStartTimeMs}"
            Log.i("TVWavePlayback", line)
            log.trace?.let { it.emit("$line source=${mediaOrigin(info.dataSpec.uri)} resource=${it.resource(info.dataSpec.uri)}") }
        }
    }
    override fun onLoadError(e:AnalyticsListener.EventTime,info:LoadEventInfo,data:MediaLoadData,error:java.io.IOException,canceled:Boolean){event("loadError type=${error.javaClass.simpleName} http=${(error as? HttpDataSource.InvalidResponseCodeException)?.responseCode} canceled=$canceled")}
}

/** Percentage is relative to the time target, not programme completion or RAM usage. */
data class PlaybackHealth(
    val bufferedMs:Long=0,val targetMs:Long=DefaultLoadControl.DEFAULT_MAX_BUFFER_MS.toLong(),val droppedLastMinute:Int=0,
    val fps:Float?=null,val refreshHz:Float?=null,val mime:String?=null,val decoder:String?=null,val hardware:Boolean?=null
){
    val percent:Int get()=if(targetMs>0)((bufferedMs*100/targetMs).coerceIn(0,100)).toInt()else 0
    val seconds:String get()=String.format(java.util.Locale.ROOT,"%.1f",bufferedMs/1000.0)
}
