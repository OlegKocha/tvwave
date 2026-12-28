package tv.tvwave.app

/** Time spent ready for video without decoder output after a reset.
 * Buffering, explicit pause and lost audio focus are not video stalls. */
internal class FirstFrameWait {
    private var start: Long? = null
    private var startAudio: Long? = null
    private var reported = false

    fun reset() {
        start = null
        startAudio = null
        reported = false
    }

    fun observe(now: Long, ready: Boolean, progressed: Boolean, audioMs: Long?, emit: (String) -> Unit) {
        if (!ready) {
            reset()
            return
        }
        val since = start ?: now.also { start = it }
        if (startAudio == null) startAudio = audioMs
        val elapsed = now - since
        if (progressed) {
            if (reported) emit("firstFrameWait=end durationMs=$elapsed")
            reset()
        } else if (!reported && elapsed >= 1000L) {
            val advance = startAudio?.let { initial -> audioMs?.minus(initial) }
            emit("firstFrameWait=start durationMs=$elapsed audioAdvanceMs=${advance ?: "unknown"}")
            reported = true
        }
    }
}
