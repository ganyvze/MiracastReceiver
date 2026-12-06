@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package top.jast.miracastreceiver.util

import android.media.MediaDataSource
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * 把 Media3 的 [DataSource]（内部是 [androidx.media3.datasource.cache.CacheDataSource]）
 * 包装成 [MediaMetadataRetriever] 需要的 [MediaDataSource]。
 *
 * 这样 MP4 仍可沿用系统取帧器，但每次读取都会先查主播放器写入的共享缓存：
 * 已缓冲的字节区间零网络命中，未命中的区间由 CacheDataSource 按 Range 拉取。
 * 不访问 ExoPlayer 的任何私有内部缓冲。
 *
 * 实例由单次取帧独占，取帧结束即 [close]；[cancel] 可让阻塞中的读取尽快失败。
 */
class CacheMediaDataSource(
    private val sourceUrl: String,
    private val dataSourceFactory: DataSource.Factory,
    private val httpClient: OkHttpClient,
    /** 共享缓存里已经记录的内容长度；返回 -1 表示未知，才需要网络探测。 */
    private val knownLengthProvider: () -> Long = { -1L },
) : MediaDataSource() {

    @Volatile
    var wasCancelled: Boolean = false
        private set

    @Volatile
    private var closed = false

    /** 长度探测请求：取消时一并中断，避免取帧被 HEAD 卡住。 */
    @Volatile
    private var lengthCall: Call? = null

    /** 串行化 open/close，读线程与取消线程可能来自不同线程。 */
    private val streamLock = Any()

    private var dataSource: DataSource? = null
    private var streamPosition = -1L
    private var totalLength = -2L

    /** 取消正在进行的读取；后续 readAt 会立即抛 IOException，让取帧尽早结束。 */
    fun cancel() {
        wasCancelled = true
        lengthCall?.cancel()
        closeStream()
    }

    override fun getSize(): Long {
        if (closed || wasCancelled) return -1
        val known = synchronized(streamLock) { totalLength }
        if (known > 0) return known
        // 主播放器已经打开过该媒体时，长度就记在共享缓存元数据里，直接零网络读取
        val cachedLength = runCatching { knownLengthProvider() }.getOrDefault(-1L)
        if (cachedLength > 0) {
            synchronized(streamLock) { totalLength = cachedLength }
            return cachedLength
        }
        if (known == -1L) return -1
        val resolved = resolveLength()
        synchronized(streamLock) {
            if (totalLength == -2L) totalLength = resolved
            return totalLength
        }
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || wasCancelled) throw IOException("MediaDataSource closed")
        if (position < 0 || size <= 0) return 0
        if (totalLength >= 0 && position >= totalLength) return -1

        try {
            val stream = obtainStream(position)
            if (wasCancelled) throw IOException("MediaDataSource cancelled")
            val read = stream.read(buffer, offset, size)
            if (read > 0) {
                synchronized(streamLock) {
                    if (dataSource === stream) streamPosition = position + read
                }
            }
            return read
        } catch (e: IOException) {
            throw e
        } catch (t: Throwable) {
            // 取消时另一线程可能正在 close，把底层异常统一成 IOException，
            // 让 MediaMetadataRetriever 正常放弃本次取帧而不是崩溃
            throw IOException(t)
        }
    }

    /** retriever 释放时会调用；实例随后不再复用。 */
    override fun close() {
        closed = true
        closeStream()
    }

    private fun obtainStream(position: Long): DataSource {
        val source: DataSource
        synchronized(streamLock) {
            dataSource?.let { existing ->
                if (streamPosition == position) return existing
                closeStreamLocked()
            }
            source = dataSourceFactory.createDataSource()
            dataSource = source
            streamPosition = position
        }
        // open 可能阻塞在网络请求上，不能占着锁，否则取消逻辑会被卡住
        val spec = DataSpec.Builder()
            .setUri(Uri.parse(sourceUrl))
            .setPosition(position)
            .setLength(C.LENGTH_UNSET.toLong())
            .build()
        try {
            source.open(spec)
        } catch (t: Throwable) {
            synchronized(streamLock) {
                if (dataSource === source) {
                    dataSource = null
                    streamPosition = -1
                }
            }
            runCatching { source.close() }
            throw t
        }
        return source
    }

    private fun closeStream() {
        synchronized(streamLock) { closeStreamLocked() }
    }

    private fun closeStreamLocked() {
        val current = dataSource
        dataSource = null
        streamPosition = -1
        current?.let { runCatching { it.close() } }
    }

    /**
     * 系统取帧器需要知道文件总长（moov 在文件尾部时要定位到末尾）。
     * 优先 HEAD；不支持 HEAD 的服务器退回一次 `Range: bytes=0-0` 探测。
     * 探测结果按实例缓存，取帧过程中不会重复请求。
     */
    private fun resolveLength(): Long {
        if (wasCancelled) return -1
        try {
            val head = Request.Builder()
                .url(sourceUrl)
                .head()
                .header("Accept-Encoding", "identity")
                .build()
            val call = httpClient.newCall(head)
            lengthCall = call
            try {
                call.execute().use { response ->
                    if (response.isSuccessful) {
                        response.header("Content-Range")
                            ?.substringAfterLast('/')?.trim()?.toLongOrNull()
                            ?.let { return it }
                        if (response.code == 200) {
                            response.header("Content-Length")?.toLongOrNull()?.let { return it }
                        }
                    }
                }
            } finally {
                if (lengthCall === call) lengthCall = null
            }
        } catch (_: Throwable) {
            // 网络瞬断或被取消时不要拉黑地址，交给上层回退
        }
        if (wasCancelled) return -1
        try {
            val probe = Request.Builder()
                .url(sourceUrl)
                .header("Range", "bytes=0-0")
                .header("Accept-Encoding", "identity")
                .build()
            val call = httpClient.newCall(probe)
            lengthCall = call
            try {
                call.execute().use { response ->
                    val contentRange = response.header("Content-Range")
                    contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull()?.let { return it }
                    if (response.code == 200) {
                        response.header("Content-Length")?.toLongOrNull()?.let { return it }
                    }
                }
            } finally {
                if (lengthCall === call) lengthCall = null
            }
        } catch (_: Throwable) {
            // 保持未知长度，读取端仍然可以工作
        }
        return -1
    }
}
