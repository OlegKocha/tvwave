package tv.tvwave.app

data class RecordingTrack(val start: Float, val liveEdge: Float)
internal data class PlaybackTimeline(val duration: Long, val position: Long, val recording: RecordingTrack?)

/** All inputs share the broadcast clock. The playback buffer ahead of live is never seekable. */
internal fun playbackTimeline(programme: Programme?, savedStart: Long?, liveEdge: Long?, position: Long): PlaybackTimeline {
    val show = programme?.takeIf { it.end > it.start }
    val start = show?.start ?: savedStart ?: return PlaybackTimeline(0, 0, null)
    val end = show?.end ?: liveEdge ?: return PlaybackTimeline(0, 0, null)
    val duration = end - start
    if (duration <= 0) return PlaybackTimeline(0, 0, null)
    val recording = if (savedStart != null && liveEdge != null) {
        val left = maxOf(start, savedStart)
        val right = minOf(end, liveEdge)
        if (right > left) RecordingTrack((left-start).toFloat()/duration, (right-start).toFloat()/duration) else null
    } else null
    return PlaybackTimeline(duration, position.coerceIn(start, end)-start, recording)
}
