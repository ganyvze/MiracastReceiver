@file:OptIn(UnstableApi::class)

package top.jast.miracastreceiver.util

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.AdaptationSet
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.dash.manifest.Period
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.ParsingLoadable
import java.io.InputStream

/** 是否为 HLS/DASH 这类需要走 FrameExtractor 的流。 */
fun isAdaptivePreviewUri(uri: String): Boolean {
    val path = uri.substringBefore('?').substringBefore('#').lowercase()
    return isHlsPreviewPath(path) || path.endsWith(".mpd")
}

private fun isHlsPreviewPath(path: String): Boolean =
    path.endsWith(".m3u8") || path.contains("/playlist/m3u8")

/**
 * 只给预览取帧器使用的 MediaSource 工厂：
 * - HLS 走 [LowestBitrateHlsPlaylistParserFactory]，主清单只保留最低码率 Variant；
 * - DASH 走 [LowestBitrateDashManifestParser]，视频 AdaptationSet 只保留最低码率 Representation。
 * 这样取帧只需要下载最小切片，不会跟着主播放器拉 4K 数据。
 */
@UnstableApi
class AdaptivePreviewMediaSourceFactory(
    private val hlsFactory: HlsMediaSource.Factory,
    private val dashFactory: DashMediaSource.Factory,
) : MediaSource.Factory {

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider,
    ): MediaSource.Factory = this

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    ): MediaSource.Factory = this

    override fun getSupportedTypes(): IntArray =
        intArrayOf(C.CONTENT_TYPE_HLS, C.CONTENT_TYPE_DASH)

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val path = mediaItem.localConfiguration?.uri?.toString()
            ?.substringBefore('?')
            ?.substringBefore('#')
            ?.lowercase()
            .orEmpty()
        val mimeType = mediaItem.localConfiguration?.mimeType
        val isHls = mimeType == MimeTypes.APPLICATION_M3U8 ||
            (mimeType != MimeTypes.APPLICATION_MPD && isHlsPreviewPath(path))
        return if (isHls) {
            hlsFactory.createMediaSource(mediaItem)
        } else {
            dashFactory.createMediaSource(mediaItem)
        }
    }
}

/** 解析 HLS 主清单后只保留带宽最低的 Variant。 */
@UnstableApi
class LowestBitrateHlsPlaylistParserFactory(
    private val delegate: HlsPlaylistParserFactory = DefaultHlsPlaylistParserFactory(),
) : HlsPlaylistParserFactory {

    override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> =
        LowestBitrateHlsPlaylistParser(delegate.createPlaylistParser())

    override fun createPlaylistParser(
        multivariantPlaylist: HlsMultivariantPlaylist,
        previousMediaPlaylist: HlsMediaPlaylist?,
    ): ParsingLoadable.Parser<HlsPlaylist> =
        delegate.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist)
}

private class LowestBitrateHlsPlaylistParser(
    private val delegate: ParsingLoadable.Parser<HlsPlaylist>,
) : ParsingLoadable.Parser<HlsPlaylist> {

    override fun parse(uri: Uri, inputStream: InputStream): HlsPlaylist {
        val playlist = delegate.parse(uri, inputStream)
        if (playlist !is HlsMultivariantPlaylist || playlist.variants.size < 2) return playlist
        // 避免挑到纯音频 Variant，否则取帧器没有视频轨可解
        val videoVariants = playlist.variants.filter { variant ->
            variant.videoGroupId != null ||
                variant.format.width > 0 || variant.format.height > 0 ||
                isVideoCodec(variant.format.codecs)
        }
        val candidates = videoVariants.ifEmpty { playlist.variants }
        val lowest = candidates.minByOrNull { previewBitrate(it.format) } ?: return playlist
        return HlsMultivariantPlaylist(
            playlist.baseUri,
            playlist.tags,
            listOf(lowest),
            playlist.videos,
            playlist.audios,
            playlist.subtitles,
            playlist.closedCaptions,
            playlist.muxedAudioFormat,
            playlist.muxedCaptionFormats,
            playlist.hasIndependentSegments,
            playlist.variableDefinitions,
            playlist.sessionKeyDrmInitData,
            playlist.contentSteeringInfo,
        )
    }
}

/** 解析 DASH MPD 后把视频 AdaptationSet 裁剪到最低码率 Representation。 */
@UnstableApi
class LowestBitrateDashManifestParser : ParsingLoadable.Parser<DashManifest> {

    private val delegate = DashManifestParser()

    override fun parse(uri: Uri, inputStream: InputStream): DashManifest {
        val manifest = delegate.parse(uri, inputStream)
        val periods = (0 until manifest.periodCount).map { index ->
            val period = manifest.getPeriod(index)
            val adaptationSets = period.adaptationSets.map { set ->
                if (set.type != C.TRACK_TYPE_VIDEO || set.representations.size < 2) {
                    set
                } else {
                    // DRM 表示无法用 FrameExtractor 解，优先从可解的代表里挑最低码率
                    val previewable = set.representations.filter { it.format.drmInitData == null }
                    val candidates = previewable.ifEmpty { set.representations }
                    val lowest = candidates.minByOrNull { previewBitrate(it.format) } ?: candidates.first()
                    AdaptationSet(
                        set.id,
                        set.type,
                        listOf(lowest),
                        set.accessibilityDescriptors,
                        set.essentialProperties,
                        set.supplementalProperties,
                    )
                }
            }
            Period(period.id, period.startMs, adaptationSets, period.eventStreams, period.assetIdentifier)
        }
        return DashManifest(
            manifest.availabilityStartTimeMs,
            manifest.durationMs,
            manifest.minBufferTimeMs,
            manifest.dynamic,
            manifest.minUpdatePeriodMs,
            manifest.timeShiftBufferDepthMs,
            manifest.suggestedPresentationDelayMs,
            manifest.publishTimeMs,
            manifest.programInformation,
            manifest.utcTiming,
            manifest.serviceDescription,
            periods,
            manifest.locations,
        )
    }
}

private fun previewBitrate(format: Format): Int = when {
    format.bitrate > 0 -> format.bitrate
    format.averageBitrate > 0 -> format.averageBitrate
    else -> Int.MAX_VALUE
}

private fun isVideoCodec(codecs: String?): Boolean {
    val value = codecs?.lowercase() ?: return false
    return VIDEO_CODEC_PREFIXES.any { value.contains(it) }
}

private val VIDEO_CODEC_PREFIXES = listOf(
    "avc", "hvc", "hev", "av01", "vp09", "dvh", "dav1"
)
