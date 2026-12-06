package top.jast.miracastreceiver.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 「继续上次投屏」胶囊的图片缓存。
 *
 * 优先保存投屏元数据里的封面；没有封面时保存退出位置附近的视频画面。
 * 图片落在应用私有目录，首页只读本地文件，不依赖投屏设备是否仍然在线。
 */
object LastCastArtworkStore {

    private const val COVER_FILE_NAME = "last_cast_cover.jpg"
    private const val FRAME_FILE_NAME = "last_cast_frame.jpg"
    private const val MAX_ARTWORK_SIZE = 256
    private const val JPEG_QUALITY = 85
    private const val MAX_COVER_BYTES = 8L * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionId = AtomicInteger(0)
    private val frameRequestId = AtomicInteger(0)
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun coverFile(context: Context) = File(context.filesDir, COVER_FILE_NAME)
    private fun frameFile(context: Context) = File(context.filesDir, FRAME_FILE_NAME)

    /** 新一次投屏开始：清掉上一次的图片，并让仍在执行的旧任务失效。 */
    fun newSession(context: Context) {
        sessionId.incrementAndGet()
        frameRequestId.incrementAndGet()
        runCatching { coverFile(context).delete() }
        runCatching { frameFile(context).delete() }
    }

    fun hasCover(context: Context): Boolean =
        coverFile(context).let { it.isFile && it.length() > 0 }

    /** 首页读取：封面优先，其次上次退出位置的画面。 */
    fun existingArtwork(context: Context): File? =
        listOf(coverFile(context), frameFile(context))
            .firstOrNull { it.isFile && it.length() > 0 }

    /** 下载并缓存投屏元数据里的封面。 */
    fun saveCover(context: Context, url: String) {
        val session = sessionId.get()
        scope.launch {
            val bitmap = downloadBitmap(url) ?: return@launch
            if (session != sessionId.get()) return@launch
            writeBitmap(coverFile(context), bitmap)
            Timber.i("Last cast cover saved")
        }
    }

    /**
     * 保存指定位置的画面，供没有封面时作为胶囊图片。
     * [cachedJpeg] 可直接复用缩略图缓存里的 JPEG，省去重新联网取帧。
     */
    fun saveFrame(context: Context, uri: String, positionMs: Long, cachedJpeg: ByteArray?) {
        if (hasCover(context)) return
        // HLS/DASH 清单不能交给 MediaMetadataRetriever；没有现成缩略图时直接放弃
        if (cachedJpeg == null && isAdaptivePreviewUri(uri)) return
        val session = sessionId.get()
        val request = frameRequestId.incrementAndGet()
        scope.launch {
            val bytes = cachedJpeg ?: extractFrameJpeg(positionMs, uri)
            if (bytes == null) return@launch
            if (session != sessionId.get() || request != frameRequestId.get()) return@launch
            writeBytes(frameFile(context), bytes)
            Timber.i("Last cast frame artwork saved at %d ms", positionMs)
        }
    }

    private fun downloadBitmap(url: String): Bitmap? {
        return runCatching {
            httpClient.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body ?: return@use null
                if (body.contentLength() > MAX_COVER_BYTES) return@use null
                val bytes = body.bytes()
                if (bytes.size > MAX_COVER_BYTES) return@use null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }.onFailure { Timber.w(it, "Download last cast cover failed") }.getOrNull()
    }

    private fun extractFrameJpeg(positionMs: Long, uri: String): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(uri, emptyMap())
            val timeUs = positionMs.coerceAtLeast(0L) * 1000
            val bitmap = if (Build.VERSION.SDK_INT >= 27) {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    MAX_ARTWORK_SIZE,
                    MAX_ARTWORK_SIZE
                )
            } else {
                retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } ?: return null
            compressBitmap(bitmap)
        } catch (t: Throwable) {
            Timber.w(t, "Extract last cast frame failed")
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun writeBitmap(target: File, bitmap: Bitmap) {
        val scaled = scaleDown(bitmap)
        val tmp = File(target.parentFile, target.name + ".tmp")
        runCatching {
            tmp.outputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        }.onFailure { Timber.w(it, "Write last cast cover failed") }
        if (scaled !== bitmap) scaled.recycle()
        bitmap.recycle()
    }

    private fun writeBytes(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        runCatching {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        }.onFailure { Timber.w(it, "Write last cast frame failed") }
    }

    private fun compressBitmap(bitmap: Bitmap): ByteArray? {
        val scaled = scaleDown(bitmap)
        val out = ByteArrayOutputStream()
        val ok = scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        if (scaled !== bitmap) scaled.recycle()
        bitmap.recycle()
        return if (ok) out.toByteArray() else null
    }

    private fun scaleDown(bitmap: Bitmap): Bitmap {
        val maxSide = maxOf(bitmap.width, bitmap.height)
        if (maxSide <= MAX_ARTWORK_SIZE) return bitmap
        val ratio = MAX_ARTWORK_SIZE.toFloat() / maxSide
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }
}
