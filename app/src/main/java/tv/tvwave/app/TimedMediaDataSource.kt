package tv.tvwave.app

import android.os.SystemClock
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec

/** Measures bytes delivered to the player. Wall time between reads can include extractor work. */
internal class TimedMediaDataSource(private val input: DataSource, private val log: PlaybackLog) : DataSource by input {
    private var trace: PlaybackTrace? = null
    private var resource = 0
    private var source = ""
    private var start = 0L
    private var first = 0L
    private var last = 0L
    private var busy = 0L
    private var bytes = 0L
    private var failed = false

    override fun open(dataSpec: DataSpec): Long {
        trace = log.trace
        trace?.let {
            resource = it.resource(dataSpec.uri)
            source = mediaOrigin(dataSpec.uri)
            start = SystemClock.elapsedRealtimeNanos()
            first = 0; last = 0; busy = 0; bytes = 0; failed = false
        }
        try { return input.open(dataSpec) } catch (e: java.io.IOException) { failed = true; throw e }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (trace == null || trace !== log.trace) return input.read(buffer, offset, length)
        val begin = SystemClock.elapsedRealtimeNanos()
        try {
            val n = input.read(buffer, offset, length)
            val now = SystemClock.elapsedRealtimeNanos()
            busy += now - begin
            if (n > 0) {
                if (first == 0L) first = now
                last = now
                bytes += n
            }
            return n
        } catch (e: java.io.IOException) { failed = true; throw e }
    }

    override fun close() {
        try { input.close() } finally {
            trace?.takeIf { it === log.trace }?.emit("mediaRead source=$source resource=$resource bytes=$bytes " +
                "firstByteMs=${if (first > 0) (first-start)/1_000_000 else "unknown"} transferSpanMs=${(last-first)/1_000_000} " +
                "readBusyMs=${busy/1_000_000} readFailed=$failed")
            trace = null
        }
    }
}
