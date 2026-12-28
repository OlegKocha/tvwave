package tv.tvwave.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Opt-in session. Playback callbacks only offer redacted, structured events to a bounded queue. */
internal class PlaybackLog(private val context: Context) {
    enum class Phase { OFF, RECORDING, SAVING, FAILED }
    data class Status(val phase: Phase = Phase.OFF, val file: ScopedDocument? = null, val limitReached: Boolean = false)
    private class Session {
        val started = SystemClock.elapsedRealtime()
        val events = Channel<String>(256)
        val omitted = AtomicInteger()
        val trace = PlaybackTrace(started, ::event)
        fun event(line: String) {
            if (events.trySend("+${SystemClock.elapsedRealtime()-started}ms $line").isFailure) omitted.incrementAndGet()
        }
    }
    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableStatus = MutableStateFlow(Status())
    val status = mutableStatus.asStateFlow()
    @Volatile private var session: Session? = null
    val active get() = session != null

    val trace get() = session?.trace
    fun event(line: String) { session?.event(line) }
    @Synchronized fun start() {
        if (session != null || status.value.phase == Phase.SAVING) return
        val current = Session()
        session = current
        mutableStatus.value = Status(Phase.RECORDING)
        writer.launch {
            val resources = launch {
                try {
                    PlaybackResources(context).collect(current::event)
                } catch (_: RuntimeException) {
                    if (session === current) current.event("resources=unavailable")
                }
            }
            try { write(current) } finally { resources.cancel() }
        }
    }
    @Synchronized fun stop() {
        val current = session ?: return
        mutableStatus.value = status.value.copy(phase = Phase.SAVING)
        current.trace.cancel("log_stopped")
        session = null
        current.events.close()
    }
    private fun writeName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        return "TVWave-diagnostics-$stamp-${UUID.randomUUID().toString().take(6)}.txt"
    }
    @Suppress("DEPRECATION") private suspend fun write(current: Session) {
        val resolver = context.contentResolver
        var file: ScopedDocument? = null
        var published = false
        var limited = false
        var failed = false
        try {
            val name = writeName()
            val uri = if (Build.VERSION.SDK_INT >= 29) {
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, ScopedDocuments.DIRECTORY)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }) ?: throw IOException("create")
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TVWave")
                if (!dir.isDirectory && !dir.mkdirs()) throw IOException("directory")
                FileProvider.getUriForFile(context, "${context.packageName}.updates", File(dir, name))
            }
            file = ScopedDocument(uri, name)
            val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException("open")
            stream.bufferedWriter().use { out ->
                out.appendLine("TV Wave playback diagnostics v3")
                out.appendLine("version=${BuildConfig.VERSION_NAME} manufacturer=${Build.MANUFACTURER} model=${Build.MODEL} hardware=${Build.HARDWARE} android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT}")
                out.appendLine("startEpochMs=${System.currentTimeMillis() - (SystemClock.elapsedRealtime()-current.started)}")
                out.flush()
                // Publish immediately so a crash or force-stop still leaves a readable trace.
                if (Build.VERSION.SDK_INT >= 29 && resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) != 1) throw IOException("publish")
                published = true
                synchronized(this) { mutableStatus.value = status.value.copy(file=file) }
                var length = 0
                var lastFlush = SystemClock.elapsedRealtime()
                for (line in current.events) {
                    out.appendLine(line)
                    length += line.length + 1
                    if (length >= 4 * 1024 * 1024) { limited = true; break }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastFlush >= 1000) { out.flush(); lastFlush = now }
                }
                out.write("+${SystemClock.elapsedRealtime()-current.started}ms end reason=${if(limited) "size-limit" else "stop"} omitted=${current.omitted.get()}")
            }
            // The early publication indexed only the header. Publish again after close
            // so clients querying OpenableColumns.SIZE send the complete file.
            if (Build.VERSION.SDK_INT >= 29 && resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null) != 1) throw IOException("finalize")
        } catch (_: Exception) {
            failed = true
            if (!published) file?.let { runCatching { resolver.delete(it.uri,null,null) } }
        } finally {
            synchronized(this) {
                current.events.cancel()
                if (session === current) session = null
                mutableStatus.value = Status(if (failed) Phase.FAILED else Phase.OFF, if(published) file else null, limited)
            }
        }
    }
}
