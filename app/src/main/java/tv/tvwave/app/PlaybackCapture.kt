package tv.tvwave.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.*
import androidx.media3.exoplayer.upstream.ParsingLoadable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** A bounded write-behind tap on the HLS requests made by the live player. */
internal class PlaybackCapture(private val maxBlocks: Int = 128, val log: PlaybackLog? = null) {
    data class Resource(val uri: Uri, val offset: Long, val length: Long)
    data class Entry(val playlist: String, val sequence: Long, val start: Long, val duration: Long,
                     val discontinuity: Int, val init: Resource?, val key: Resource?, val iv: String?)
    data class Asset(val resource: Resource, val entry: Entry?)
    class Transfer(val asset: Asset)
    sealed interface Event {
        val transfer: Transfer
        class Bytes(override val transfer: Transfer, val bytes: ByteArray, val count: Int): Event
        class End(override val transfer: Transfer, val complete: Boolean): Event
    }
    private data class Snapshot(val media: HlsMediaPlaylist, val origin: Long, val assets: Map<Pair<Uri,Long>,Asset>)
    @Volatile private var snapshots = emptyMap<String,Snapshot>()
    val firstFrame = CompletableDeferred<Unit>()
    val rendered get() = firstFrame.isCompleted
    private val modeChanged = Channel<Unit>(Channel.CONFLATED)
    @Volatile var replay = false
        set(value) { field=value; modeChanged.trySend(Unit) }
    suspend fun nextEvent(): Event? = select {
        modeChanged.onReceive { null }
        events.onReceive { it }
    }
    @Volatile private var closed = false
    @Volatile private var externalTracks = false
    private val events = Channel<Event>(Channel.UNLIMITED)
    private val blocks = AtomicInteger()
    private val blockSize = 32 * 1024
    private val freeBlocks = ConcurrentLinkedQueue<ByteArray>()
    fun recycle(bytes: ByteArray) {
        if (!closed) freeBlocks.offer(bytes)
        blocks.decrementAndGet()
    }
    fun close() { closed = true; events.cancel(); modeChanged.cancel(); freeBlocks.clear(); snapshots = emptyMap() }

    private fun origin(previous: Snapshot, media: HlsMediaPlaylist): Long? {
        val delta = media.mediaSequence - previous.media.mediaSequence
        val offset = when {
            delta == previous.media.segments.size.toLong() -> previous.media.durationUs
            delta in 0 until previous.media.segments.size.toLong() -> previous.media.segments[delta.toInt()].relativeStartTimeUs
            -delta in 0 until media.segments.size.toLong() -> -media.segments[(-delta).toInt()].relativeStartTimeUs
            else -> return null
        }
        return previous.origin + offset / 1000
    }
    fun origin(media: HlsMediaPlaylist): Long? = snapshots[media.baseUri]?.let { snapshot ->
        if (media.hasProgramDateTime) media.startTimeUs/1000 else origin(snapshot,media)
    }

    @Synchronized private fun observe(playlist: HlsPlaylist) {
        if (closed) return
        if (playlist is HlsMultivariantPlaylist) {
            externalTracks = playlist.audios.any { it.url != null } || playlist.subtitles.any { it.url != null }
            return
        }
        val media = playlist as? HlsMediaPlaylist ?: return
        if (externalTracks || media.hasEndTag || media.protectionSchemes != null) return
        val start = if (media.hasProgramDateTime) media.startTimeUs/1000 else
            origin(media) ?: (System.currentTimeMillis() - media.durationUs / 1000)
        val assets = HashMap<Pair<Uri,Long>,Asset>()
        fun resource(url: String, offset: Long = 0, length: Long = C.LENGTH_UNSET.toLong()) =
            Resource(UriUtil.resolveToUri(media.baseUri,url),offset,length)
        fun add(r: Resource, entry: Entry? = null) { assets[r.uri to r.offset] = Asset(r,entry) }
        // Long EVENT playlists can contain an entire day. Direct live playback requests
        // only the tail, so building the tap index must remain bounded on the loader.
        for (i in maxOf(0,media.segments.size-256) until media.segments.size) {
            val s=media.segments[i]
            if (s.hasGapTag || s.drmInitData != null || s.initializationSegment?.fullSegmentEncryptionKeyUri != null) continue
            val init = s.initializationSegment?.let { resource(it.url,it.byteRangeOffset,it.byteRangeLength) }
            val key = s.fullSegmentEncryptionKeyUri?.let { resource(it) }
            if (init != null) add(init)
            if (key != null) add(key)
            val seq = media.mediaSequence + i
            add(resource(s.url,s.byteRangeOffset,s.byteRangeLength),Entry(media.baseUri,seq,start+s.relativeStartTimeUs/1000,
                (s.durationUs/1000).coerceAtLeast(1),media.discontinuitySequence+s.relativeDiscontinuitySequence,init,key,s.encryptionIV ?: "0x${seq.toString(16)}"))
        }
        snapshots = (snapshots - media.baseUri).entries.toList().takeLast(7).associate { it.toPair() } +
            (media.baseUri to Snapshot(media,start,assets))
    }
    val parserFactory = object: HlsPlaylistParserFactory {
        private val parser = DefaultHlsPlaylistParserFactory()
        private fun observed(delegate: ParsingLoadable.Parser<HlsPlaylist>) = ParsingLoadable.Parser<HlsPlaylist> { uri, stream ->
            delegate.parse(uri,stream).also { parsed ->
                // A cache metadata error must never turn a playable manifest into a playback error.
                try { observe(parsed) } catch (_: IllegalArgumentException) { snapshots=emptyMap() }
            }
        }
        override fun createPlaylistParser() = observed(parser.createPlaylistParser())
        override fun createPlaylistParser(master: HlsMultivariantPlaylist, previous: HlsMediaPlaylist?) =
            observed(parser.createPlaylistParser(master,previous))
    }

    fun tap(upstream: DataSource.Factory) = DataSource.Factory {
        val input = upstream.createDataSource()
        object: DataSource by input {
            var transfer: Transfer? = null
            var buffer: ByteArray? = null
            var count = 0
            var total = 0L
            var expected = -1L
            var sentBytes = false
            val deliveredBlocks = ArrayDeque<ByteArray>()
            // A read may fill several blocks. Hand them off on the next read/close,
            // after Media3 has already received the bytes from the previous call.
            private fun handOffDelivered(t:Transfer) {
                while(deliveredBlocks.isNotEmpty()) {
                    val block=deliveredBlocks.removeFirst()
                    send(t,block,block.size)
                }
            }
            private fun finish(complete: Boolean, reason: String = "partial_read") {
                val t = transfer ?: return
                transfer = null
                if (!complete && t.asset.entry != null) log?.trace?.emit("recordingSegment result=skipped reason=$reason")
                if(complete) handOffDelivered(t) else while(deliveredBlocks.isNotEmpty()) recycle(deliveredBlocks.removeFirst())
                buffer?.let { if (complete && count > 0) send(t,it,count) else recycle(it) }
                buffer = null; count = 0
                if(sentBytes) events.trySend(Event.End(t,complete && total > 0))
            }
            private fun send(t:Transfer, bytes:ByteArray, size:Int) {
                if (events.trySend(Event.Bytes(t,bytes,size)).isSuccess) sentBytes=true else recycle(bytes)
            }
            override fun open(dataSpec: DataSpec): Long {
                val size = input.open(dataSpec)
                if (!closed && !replay) {
                    val id = dataSpec.uri to dataSpec.position
                    val asset = snapshots.values.firstNotNullOfOrNull { it.assets[id] }
                    if (asset != null && (asset.resource.length < 0 || dataSpec.length == asset.resource.length)) {
                        sentBytes=false; transfer = Transfer(asset); expected = if (asset.resource.length >= 0) asset.resource.length else size; total = 0
                    }
                }
                return size
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                val t = transfer ?: return input.read(bytes,offset,length)
                handOffDelivered(t)
                val n = try { input.read(bytes,offset,length) } catch (e: java.io.IOException) { finish(false,"read_error"); throw e }
                if (n < 0) { finish(expected < 0 || total == expected); return n }
                if (closed || replay) { finish(false,"source_changed"); return n }
                total += n
                var copied = 0
                while (copied < n) {
                    if (buffer == null) {
                        // At most 4 MiB staged for the writer, including partial reads. A full
                        // queue sacrifices this recording segment, never the player's read.
                        if (blocks.incrementAndGet() > maxBlocks) { blocks.decrementAndGet(); finish(false,"queue_full"); break }
                        buffer = freeBlocks.poll() ?: ByteArray(blockSize)
                    }
                    val chunk = buffer!!
                    val take = minOf(n-copied,chunk.size-count)
                    bytes.copyInto(chunk,count,offset+copied,offset+copied+take)
                    count += take; copied += take
                    if (count == chunk.size) { deliveredBlocks.addLast(chunk); buffer=null; count=0 }
                }
                return n
            }
            override fun close() { try { input.close() } finally { finish(expected >= 0 && total == expected) } }
        }
    }
}
