package tv.tvwave.app

import java.io.File
import java.io.FileOutputStream

/** Owned exclusively by the recording coroutine. Partial files never enter the seekable window. */
internal class CaptureFiles(private val folder: File, private val limit: () -> Long) {
    private class Pending(val file: File, val stream: FileOutputStream, var size: Long = 0)
    private val pending = mutableMapOf<PlaybackCapture.Transfer,Pending>()
    private val dependencies = LinkedHashMap<PlaybackCapture.Resource,File>()
    private val skipped = mutableSetOf<PlaybackCapture.Transfer>()

    fun accept(capture: PlaybackCapture,event: PlaybackCapture.Event): Pair<PlaybackCapture.Entry,List<File>>? {
        val transfer = event.transfer
        when (event) {
            is PlaybackCapture.Event.Bytes -> try {
                if (transfer in skipped) return null
                val p = pending.getOrPut(transfer) {
                    val f = File.createTempFile("capture-", ".part",folder)
                    Pending(f,FileOutputStream(f))
                }
                p.size += event.count
                if (p.size > minOf(limit()/4,64L*1024*1024) || (transfer.asset.entry==null && p.size>1024*1024)) {
                    capture.log?.trace?.emit("recordingSegment result=skipped reason=size_limit")
                    skipped.add(transfer); pending.remove(transfer); p.stream.close(); p.file.delete()
                } else p.stream.write(event.bytes,0,event.count)
                return null
            } finally { capture.recycle(event.bytes) }
            is PlaybackCapture.Event.End -> {
                skipped.remove(transfer)
                val p=pending.remove(transfer) ?: return null
                p.stream.close()
                if (!event.complete) { p.file.delete(); return null }
                val entry=transfer.asset.entry
                if (entry==null) {
                    dependencies.put(transfer.asset.resource,p.file)?.delete()
                    if (dependencies.size>8) dependencies.remove(dependencies.keys.first())?.delete()
                    return null
                }
                val refs=listOfNotNull(entry.init,entry.key)
                if (refs.any { it !in dependencies }) { capture.log?.trace?.emit("recordingSegment result=skipped reason=missing_dependency"); p.file.delete(); return null }
                val files=refs.map { dependencies.getValue(it).copyTo(File.createTempFile("copy-",".part",folder),overwrite=true) }
                return entry to files+p.file
            }
        }
    }
    fun close() { pending.values.forEach { runCatching { it.stream.close() } };pending.clear() }
}
