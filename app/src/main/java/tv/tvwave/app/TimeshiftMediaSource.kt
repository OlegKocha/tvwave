package tv.tvwave.app

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/** Start decoding local HLS video at the preceding sync sample on entry and on seek. */
internal class TimeshiftMediaSource(
    source: MediaSource,
    private val entry: PlaybackTrace.Entry? = null,
    private val seekTrace: (Long) -> PlaybackTrace.Entry? = { null }
) : WrappingMediaSource(source) {
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        RecordedPeriod(super.createPeriod(id, allocator, startPositionUs), entry, seekTrace)

    override fun releasePeriod(mediaPeriod: MediaPeriod) = super.releasePeriod((mediaPeriod as RecordedPeriod).child)
}

private class RecordedPeriod(
    val child: MediaPeriod,
    private var entry: PlaybackTrace.Entry?,
    private val seekTrace: (Long) -> PlaybackTrace.Entry?
) : MediaPeriod by child {
    private var videoStreams: List<RecordedVideo> = emptyList()

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        child.prepare(object : MediaPeriod.Callback {
            override fun onPrepared(period: MediaPeriod) = callback.onPrepared(this@RecordedPeriod)
            override fun onContinueLoadingRequested(period: MediaPeriod) = callback.onContinueLoadingRequested(this@RecordedPeriod)
        }, positionUs)
    }

    override fun selectTracks(
        selections: Array<out ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long
    ): Long {
        val originals = Array(streams.size) { i -> (streams[i] as? RecordedVideo)?.child ?: streams[i] }
        val start = child.selectTracks(selections, mayRetainStreamFlags, originals, streamResetFlags, positionUs)
        for (i in streams.indices) {
            val original = originals[i]
            val previous = streams[i] as? RecordedVideo
            streams[i] = when {
                original == null || selections[i]?.selectedFormat?.sampleMimeType != MimeTypes.VIDEO_H264 -> original
                previous?.child === original && !streamResetFlags[i] -> previous
                else -> RecordedVideo(original, start, entry) { child.bufferedPositionUs }
            }
        }
        videoStreams = streams.filterIsInstance<RecordedVideo>()
        return start
    }

    // A seek can reload the same TS segment from its beginning. Start decoding at
    // the preceding sync sample for the new target, just as on initial entry.
    override fun seekToUs(positionUs: Long): Long {
        val actualUs = child.seekToUs(positionUs)
        entry = seekTrace(positionUs)
        videoStreams.forEach { it.seek(actualUs, entry) }
        return actualUs
    }

    override fun readDiscontinuity(): Long = child.readDiscontinuity().also { positionUs ->
        if (positionUs != C.TIME_UNSET) videoStreams.forEach { it.cancelPendingSkip() }
    }
}

internal class RecordedVideo(
    val child: SampleStream,
    startUs: Long,
    private var entry: PlaybackTrace.Entry? = null,
    private val bufferedPositionUs: () -> Long
) : SampleStream by child {
    private var targetUs = if (startUs > 0) startUs else C.TIME_UNSET
    private var deadlineMs = C.TIME_UNSET

    fun seek(positionUs: Long, trace: PlaybackTrace.Entry?) {
        targetUs = if (positionUs > 0) positionUs else C.TIME_UNSET
        deadlineMs = C.TIME_UNSET
        entry = trace
    }

    fun cancelPendingSkip() {
        targetUs = C.TIME_UNSET
    }

    override fun skipData(positionUs: Long): Int {
        cancelPendingSkip()
        return child.skipData(positionUs)
    }

    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        if (targetUs != C.TIME_UNSET && readFlags and SampleStream.FLAG_REQUIRE_FORMAT == 0) {
            val now = SystemClock.elapsedRealtime()
            if (deadlineMs == C.TIME_UNSET) deadlineMs = now + MAX_QUEUE_WAIT_MS
            val loaded = bufferedPositionUs()
            if (loaded <= targetUs && loaded != C.TIME_END_OF_SOURCE && now < deadlineMs) return C.RESULT_NOTHING_READ
            // HLS queues complete access units. skipData retains the preceding keyframe
            // and Media3 still decodes forward to the original, exact presentation time.
            val skipped = child.skipData(targetUs)
            entry?.let { if (it.skippedBeforeKey == null) it.skippedBeforeKey = skipped }
            cancelPendingSkip()
        }
        return child.readData(holder, buffer, readFlags)
    }

    private companion object {
        const val MAX_QUEUE_WAIT_MS = 250L
    }
}
