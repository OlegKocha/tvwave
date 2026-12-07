package tv.tvwave.app

/** A three-hour viewport with overlap for horizontal D-pad navigation in either direction. */
internal data class GuideGridWindow(val from: Long, val until: Long) {
    fun covers(start: Long, end: Long) = from <= start && end <= until

    companion object {
        private const val HOUR = 3_600_000L
        const val SCREEN = 3 * HOUR

        fun at(time: Long): GuideGridWindow {
            val block = Math.floorDiv(time, SCREEN) * SCREEN
            return GuideGridWindow(block - HOUR, block + 2 * SCREEN + HOUR)
        }
    }
}

internal data class LoadedGuideGrid(val window: GuideGridWindow, val channels: Set<String>) {
    fun covers(channel: String?, from: Long, until: Long) =
        channel in channels && window.covers(from, until)
}
