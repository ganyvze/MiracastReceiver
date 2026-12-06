@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package top.jast.miracastreceiver.util

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import java.io.File

/**
 * 播放器与缩略图取帧器共享的网络字节缓存。
 *
 * - 主播放器通过 [playerDataSourceFactory] 读写缓存，播放过的字节会落盘；
 * - 取帧器通过 [extractorDataSourceFactory] 只读同一缓存，主播放器已缓冲的区间
 *   直接命中，零网络开销；未命中的区间才按 Range 请求上游；
 * - 只缓存 http/https，file/content 等本地地址交给默认数据源，避免把本地大文件
 *   复制进缓存目录。
 */
object PlaybackCache {

    /** 缓存上限：够覆盖一部影片的已播区间与邻近预读，又不至于挤占电视存储。 */
    private const val MAX_CACHE_BYTES = 256L * 1024L * 1024L

    private const val CACHE_DIR_NAME = "media_cache"

    /** 播放器写入缓存的分片大小；分片越小，已缓冲区间越快对取帧器可见。 */
    private const val CACHE_FRAGMENT_BYTES = 1L * 1024L * 1024L

    @Volatile
    private var cache: SimpleCache? = null

    /** 播放与取帧共用的 HTTP 参数：允许跨协议重定向，CDN 跳转不会直接报错。 */
    private val httpDataSourceFactory: DefaultHttpDataSource.Factory by lazy {
        DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
    }

    private fun cache(context: Context): SimpleCache {
        cache?.let { return it }
        return synchronized(this) {
            cache ?: SimpleCache(
                File(context.applicationContext.cacheDir, CACHE_DIR_NAME),
                LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES),
                StandaloneDatabaseProvider(context.applicationContext)
            ).also { cache = it }
        }
    }

    /** 主播放器数据源：命中缓存直接读，未命中时读取上游并写入缓存。 */
    fun playerDataSourceFactory(context: Context): DataSource.Factory {
        val upstream = DefaultDataSource.Factory(context.applicationContext, httpDataSourceFactory)
        // 缓存目录初始化失败时退回普通数据源，不能因为缓存问题影响正片播放
        val cache = runCatching { cache(context) }.getOrNull() ?: return upstream
        val writeSinkFactory = CacheDataSink.Factory()
            .setCache(cache)
            .setFragmentSize(CACHE_FRAGMENT_BYTES)
        val cached = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setCacheWriteDataSinkFactory(writeSinkFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return SchemeAwareDataSourceFactory(cached, upstream)
    }

    /**
     * 主播放器打开媒体后写入缓存的内容长度；取帧器据此设置 MediaDataSource 的大小，
     * 不必再为 MP4 发 HEAD 请求。缓存里没有记录时返回 -1。
     */
    fun contentLength(context: Context, uri: String): Long = runCatching {
        val key = Uri.parse(uri).toString()
        val length = ContentMetadata.getContentLength(
            cache(context).getContentMetadata(key)
        )
        if (length == C.LENGTH_UNSET.toLong()) -1 else length
    }.getOrDefault(-1L)

    /** 取帧器数据源：只读缓存，绝不写入；未命中区间按 Range 请求上游。 */
    fun extractorDataSourceFactory(context: Context): DataSource.Factory {
        val upstream = DefaultDataSource.Factory(context.applicationContext, httpDataSourceFactory)
        val cache = runCatching { cache(context) }.getOrNull() ?: return upstream
        val cached = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return SchemeAwareDataSourceFactory(cached, upstream)
    }
}

/**
 * 按 URI 分流：
 * - http/https 的媒体字节走缓存；
 * - HLS/DASH 清单不走缓存（直播清单会反复刷新同一地址，缓存会读到旧版本）；
 * - file/content 等本地地址走默认数据源。
 */
private class SchemeAwareDataSourceFactory(
    private val cachedFactory: DataSource.Factory,
    private val plainFactory: DataSource.Factory,
) : DataSource.Factory {

    override fun createDataSource(): DataSource =
        SchemeAwareDataSource(cachedFactory.createDataSource(), plainFactory.createDataSource())
}

private class SchemeAwareDataSource(
    private val cached: DataSource,
    private val plain: DataSource,
) : DataSource {

    private var delegate: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        cached.addTransferListener(transferListener)
        plain.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        delegate?.close()
        val target = if (isNetworkUri(dataSpec.uri) && !isManifestUri(dataSpec.uri)) {
            cached
        } else {
            plain
        }
        delegate = target
        return target.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        (delegate ?: throw IllegalStateException("DataSource not opened"))
            .read(buffer, offset, length)

    override fun getUri(): Uri? = delegate?.uri

    override fun close() {
        val current = delegate
        delegate = null
        current?.close()
    }

    private fun isNetworkUri(uri: Uri): Boolean =
        uri.scheme == "http" || uri.scheme == "https"

    private fun isManifestUri(uri: Uri): Boolean {
        val path = uri.path?.lowercase().orEmpty()
        return path.endsWith(".m3u8") ||
            path.endsWith(".mpd") ||
            path.contains("/playlist/m3u8")
    }
}
