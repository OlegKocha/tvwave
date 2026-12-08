package tv.tvwave.app

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistTracker
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory

/** IPTV H.264 streams can use non-IDR I-frames as their only entry points. */
internal class PlaybackSources(private val dataSource: DataSource.Factory, localDataSource: DataSource.Factory = dataSource, private val log: PlaybackLog? = null) : MediaSource.Factory {
    private val standard = DefaultMediaSourceFactory(DataSource.Factory { measured(dataSource) })
    private fun measured(factory: DataSource.Factory): DataSource {
        val input = factory.createDataSource()
        return if (log == null) input else TimedMediaDataSource(input, log)
    }
    private fun hlsFactory(dataSource: DataSource.Factory): HlsMediaSource.Factory {
        val extractors = DefaultHlsExtractorFactory(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES, true)
            .experimentalSetCodecsToParseWithinGopSampleDependencies(C.VIDEO_CODEC_FLAG_H264 or C.VIDEO_CODEC_FLAG_H265)
        val factory = androidx.media3.exoplayer.hls.HlsDataSourceFactory { type ->
            if (type == C.DATA_TYPE_MEDIA) measured(dataSource) else dataSource.createDataSource()
        }
        return HlsMediaSource.Factory(factory).setExtractorFactory(FieldPairingHlsFactory(extractors) {
            log?.trace?.incompleteFields?.incrementAndGet()
        })
    }
    private val hls = hlsFactory(dataSource)
    // The recorder publishes complete segments in order. A slow download can leave
    // this local playlist unchanged longer than Media3's network-playlist deadline.
    // Timeshift owns the bounded no-progress timeout and falls back to the source.
    companion object {
        internal val localPlaylistTrackerFactory = HlsPlaylistTracker.Factory { source, policy, parser, cmcd, executor ->
            DefaultHlsPlaylistTracker(source, policy, parser, cmcd, Double.MAX_VALUE, executor)
        }
    }
    private var drm: DrmSessionManagerProvider? = null
    private var errors: LoadErrorHandlingPolicy? = null
    private val localHls = hlsFactory(localDataSource)
        .setPlaylistTrackerFactory(localPlaylistTrackerFactory)

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val local = mediaItem.localConfiguration
        val isHls = local != null &&
            Util.inferContentTypeForUriAndMimeType(local.uri, local.mimeType) == C.CONTENT_TYPE_HLS
        val capture = local?.tag as? PlaybackCapture
        return when {
            local?.uri?.scheme == "tvwave-timeshift" -> TimeshiftMediaSource(localHls.createMediaSource(mediaItem), local.tag as? PlaybackTrace.Entry) { positionUs ->
                log?.trace?.seekEntry(mediaItem, positionUs)
            }
            isHls && capture!=null -> hlsFactory(capture.tap(dataSource)).apply {
                setPlaylistParserFactory(capture.parserFactory)
                drm?.let(::setDrmSessionManagerProvider)
                errors?.let(::setLoadErrorHandlingPolicy)
            }.createMediaSource(mediaItem)
            isHls -> hls.createMediaSource(mediaItem)
            else -> standard.createMediaSource(mediaItem)
        }
    }

    override fun getSupportedTypes(): IntArray = standard.supportedTypes

    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): PlaybackSources {
        drm = provider
        standard.setDrmSessionManagerProvider(provider)
        hls.setDrmSessionManagerProvider(provider)
        localHls.setDrmSessionManagerProvider(provider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): PlaybackSources {
        errors = policy
        standard.setLoadErrorHandlingPolicy(policy)
        hls.setLoadErrorHandlingPolicy(policy)
        localHls.setLoadErrorHandlingPolicy(policy)
        return this
    }
}
