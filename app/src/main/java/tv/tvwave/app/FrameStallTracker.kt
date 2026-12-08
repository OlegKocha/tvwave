package tv.tvwave.app

/** Playback-thread polling of renderer counters. All times are monotonic, with sampling precision. */
internal class FrameStallTracker {
    data class Sample(val time: Long, val rendered: Int, val dropped: Int, val skipped: Int,
                      val incomplete: Int, val position: Long, val buffer: Long)
    private var moving: Sample? = null
    private var stalled = false

    fun reset(reason: String, sample: Sample?, emit: (String) -> Unit) {
        val first = moving
        if (stalled && first != null && sample != null) {
            emit("videoStall=end reason=$reason durationMs=${sample.time-first.time} positionDeltaMs=${sample.position-first.position} " +
                "bufferMs=${sample.buffer} decoderDroppedDelta=${sample.dropped-first.dropped} decoderSkippedDelta=${sample.skipped-first.skipped} " +
                "incompleteFieldsDelta=${sample.incomplete-first.incomplete}")
        }
        moving = null
        stalled = false
    }

    fun observe(sample: Sample, emit: (String) -> Unit) {
        val first = moving
        if (first == null || first.rendered != sample.rendered) {
            reset("frames_advanced", sample, emit)
            moving = sample
        } else if (!stalled && sample.time-first.time >= 500) {
            stalled = true
            emit("videoStall=start observedGapMs=${sample.time-first.time} positionMs=${sample.position} " +
                "positionDeltaMs=${sample.position-first.position} bufferMs=${sample.buffer} rendered=${sample.rendered} " +
                "decoderDropped=${sample.dropped} decoderSkipped=${sample.skipped} incompleteFields=${sample.incomplete}")
        }
    }
}
