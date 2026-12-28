package tv.tvwave.app

/** Monotonic observations of decoder output, not proof of presentation by the TV. */
internal class FrameStallTracker {
    companion object {
        const val POLL_MS = 50L
        const val STALL_MS = 150L
        const val BUFFER_MS = 2_000L
        const val WINDOW_MS = 5_000L
        const val REPEATS = 3
    }

    data class Sample(val time: Long, val rendered: Int, val dropped: Int, val skipped: Int,
                      val incomplete: Int, val position: Long, val buffer: Long, val playing: Boolean = true)
    private var moving: Sample? = null
    private var lastPoll: Sample? = null
    private var stalled = false
    private var buffered = false
    private val starts = java.util.ArrayDeque<Long>()

    fun reset(reason: String, sample: Sample?, emit: (String) -> Unit) {
        val first = moving
        if (stalled && first != null && sample != null) {
            emit("videoStall=end reason=$reason durationMs=${sample.time-first.time} positionDeltaMs=${sample.position-first.position} " +
                "bufferMs=${sample.buffer} decoderDroppedDelta=${sample.dropped-first.dropped} decoderSkippedDelta=${sample.skipped-first.skipped} " +
                "incompleteFieldsDelta=${sample.incomplete-first.incomplete}")
        }
        moving = null
        lastPoll = null
        stalled = false
        if (reason != "frames_advanced") starts.clear()
    }

    fun observe(sample: Sample, emit: (String) -> Unit) {
        val elapsed = lastPoll?.let { sample.time - it.time }
        if (elapsed != null && elapsed >= STALL_MS) {
            emit("diagnosticPollGapMs=$elapsed")
            reset("sampling_gap", lastPoll, emit)
        }
        val first = moving
        val healthy = sample.playing && sample.buffer >= BUFFER_MS
        if (!healthy) starts.clear()
        if (first == null || first.rendered != sample.rendered) {
            reset("frames_advanced", sample, emit)
            moving = sample
            buffered = healthy
        } else {
            buffered = buffered && healthy
            if (!stalled && sample.time-first.time >= STALL_MS) {
                stalled = true
                emit("videoStall=start observedGapMs=${sample.time-first.time} positionMs=${sample.position} " +
                    "positionDeltaMs=${sample.position-first.position} bufferMs=${sample.buffer} rendered=${sample.rendered} " +
                    "decoderDropped=${sample.dropped} decoderSkipped=${sample.skipped} incompleteFields=${sample.incomplete} buffered=$buffered")
                if (buffered) {
                    while (starts.isNotEmpty() && first.time - starts.first > WINDOW_MS) starts.removeFirst()
                    starts.addLast(first.time)
                    if (starts.size == REPEATS) {
                        emit("videoStall=cluster count=$REPEATS spanMs=${first.time-starts.first} minBufferMs=$BUFFER_MS")
                        starts.clear()
                    }
                }
            }
        }
        lastPoll = sample
    }
}
