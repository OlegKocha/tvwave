package tv.tvwave.app

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DecoderCounters
import java.util.concurrent.atomic.AtomicInteger

/** State is scoped to one opt-in log. Resource numbers have meaning only inside that file. */
internal class PlaybackTrace(val started: Long, val emit: (String) -> Unit) {
    val incompleteFields = AtomicInteger()
    private val resources = object : LinkedHashMap<Uri, Int>(128, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uri, Int>?) = size > 128
    }
    private var nextResource = 0
    @Synchronized fun resource(uri: Uri): Int = resources.getOrPut(uri) { ++nextResource }

    class Entry(val id: Int, val action: String, val onDisk: Boolean, val start: Long) {
        var item: MediaItem? = null
        var opened = 0L
        var baseline: DecoderCounters? = null
        var skippedAtOpen = 0
        var nativeSeekMs: Long? = null
        var periodSeekUs: Long? = null
        var seekAcknowledged = false
        @Volatile var skippedBeforeKey: Int? = null
    }

    private var sequence = 0
    private var pending: Entry? = null

    @Synchronized fun begin(action: String, onDisk: Boolean, startMs: Long = SystemClock.elapsedRealtime()): Entry {
        cancel("superseded")
        return Entry(++sequence, action, onDisk, startMs).also { pending = it }
    }

    @Synchronized fun opened(entry: Entry?, item: MediaItem, counters: DecoderCounters?, seekMs: Long? = null, windowOffsetUs: Long = 0) {
        if (entry == null || pending !== entry) return
        entry.item = item
        counters?.ensureUpdated()
        entry.baseline = counters
        entry.skippedAtOpen = counters?.skippedOutputBufferCount ?: 0
        entry.nativeSeekMs = seekMs
        entry.periodSeekUs = seekMs?.let { windowOffsetUs + it * 1000 }
        entry.opened = SystemClock.elapsedRealtime()
    }

    @Synchronized fun seekEntry(item: MediaItem, positionUs: Long): Entry? =
        pending?.takeIf { it.item == item && it.periodSeekUs == positionUs }

    @Synchronized fun seekAcknowledged(item: MediaItem?, positionMs: Long) {
        pending?.let { if (it.item == item && it.nativeSeekMs == positionMs) it.seekAcknowledged = true }
    }

    @Synchronized fun cancel(reason: String) {
        val op = pending ?: return
        emit("timeshiftAction id=${op.id} action=${op.action} onDisk=${op.onDisk} result=$reason elapsedMs=${SystemClock.elapsedRealtime()-op.start}")
        op.baseline = null
        pending = null
    }

    @Synchronized fun firstFrame(item: MediaItem?, renderMs: Long, callbackMs: Long, counters: DecoderCounters?) {
        val op = pending ?: return
        if (op.item == null || op.item != item || renderMs < op.opened) return
        if (op.nativeSeekMs != null && !op.seekAcknowledged) return
        counters?.ensureUpdated()
        val decodedSkips = counters?.let { it.skippedOutputBufferCount - if (it === op.baseline) op.skippedAtOpen else 0 }
        val seekPath = if (op.nativeSeekMs == null) "open_recording" else "player_seek"
        emit("timeshiftAction id=${op.id} action=${op.action} onDisk=${op.onDisk} recordWaitMs=${if(op.onDisk) 0 else op.opened-op.start} " +
            "path=$seekPath decoderSkippedByCallback=${decodedSkips ?: "unknown"} skippedBeforeKey=${op.skippedBeforeKey ?: "unreported"} openToFrameMs=${renderMs-op.opened} totalToFrameMs=${renderMs-op.start} " +
            "renderAtMs=${renderMs-started} callbackAtMs=${callbackMs-started} result=rendered")
        op.baseline = null
        pending = null
    }
}

internal fun mediaOrigin(uri: Uri): String = when (uri.scheme) {
    "http", "https" -> "network"
    "tvwave-timeshift" -> "timeshift"
    else -> "local"
}
