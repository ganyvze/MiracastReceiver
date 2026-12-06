@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package top.jast.miracastreceiver.ui

import top.jast.miracastreceiver.util.VideoContent
import top.jast.miracastreceiver.util.applyVideoTextureTransform
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.media.MediaMetadataRetriever
import android.os.Build
import android.view.Display
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.LruCache
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.inspector.frame.FrameExtractor
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import androidx.media3.ui.TimeBar
import androidx.media3.ui.AspectRatioFrameLayout
import top.jast.miracastreceiver.R
import top.jast.miracastreceiver.cast.CastPlayerBridge
import top.jast.miracastreceiver.airplay.StreamStats
import top.jast.miracastreceiver.airplay.UxPlaySubtitles
import top.jast.miracastreceiver.miracast.RtpReceiver
import top.jast.miracastreceiver.util.AccentTheme
import top.jast.miracastreceiver.util.AdaptivePreviewMediaSourceFactory
import top.jast.miracastreceiver.util.ApLat
import top.jast.miracastreceiver.util.AppSettings
import top.jast.miracastreceiver.util.CacheMediaDataSource
import top.jast.miracastreceiver.util.LastCastArtworkStore
import top.jast.miracastreceiver.util.LowestBitrateDashManifestParser
import top.jast.miracastreceiver.util.LowestBitrateHlsPlaylistParserFactory
import top.jast.miracastreceiver.util.PlaybackCache
import top.jast.miracastreceiver.util.isAdaptivePreviewUri
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.net.URL
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * 投屏播放页面
 */
class PlayerActivity : AppCompatActivity() {

    companion object {
        const val ACTION_REPLACED = "top.jast.miracastreceiver.PLAYBACK_REPLACED"
        const val EXTRA_MEDIA_URI = "media_uri"
        const val EXTRA_MEDIA_TITLE = "media_title"
        const val EXTRA_MEDIA_COVER = "media_cover"
        const val EXTRA_MEDIA_URIS = "media_uris"
        const val EXTRA_MEDIA_TITLES = "media_titles"
        const val EXTRA_START_INDEX = "start_index"
        const val EXTRA_START_POSITION_MS = "start_position_ms"
        const val EXTRA_IS_AIRPLAY_MIRROR = "is_airplay_mirror"

        // Miracast 额外参数
        const val EXTRA_SOURCE_TYPE = "SOURCE_TYPE"
        const val EXTRA_RTP_PORT = "RTP_PORT"
        const val EXTRA_SESSION_ID = "SESSION_ID"

        // 广播 Action
        const val ACTION_PLAY = "top.jast.miracastreceiver.ACTION_PLAY"
        const val ACTION_PAUSE = "top.jast.miracastreceiver.ACTION_PAUSE"
        const val ACTION_STOP = "top.jast.miracastreceiver.ACTION_STOP"
        const val ACTION_SEEK = "top.jast.miracastreceiver.ACTION_SEEK"
        const val ACTION_SET_VOLUME = "top.jast.miracastreceiver.ACTION_SET_VOLUME"
        const val ACTION_SET_PLAYLIST = "top.jast.miracastreceiver.ACTION_SET_PLAYLIST"
        const val ACTION_SET_SPEED = "top.jast.miracastreceiver.ACTION_SET_SPEED"
        const val ACTION_SET_QUALITY_URL = "top.jast.miracastreceiver.ACTION_SET_QUALITY_URL"

        const val EXTRA_SEEK_POSITION = "seek_position"
        const val EXTRA_VOLUME = "volume"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_QUALITY_URI = "quality_uri"

        private val mirrorSurfaces = MirrorSurfaceRegistry<Surface>()
        val mirrorSurface: Surface? get() = mirrorSurfaces.surface
        val airPlaySurface: Surface? get() = mirrorSurfaces.surfaceFor(MirrorSurfaceSource.AIRPLAY)
        val miracastSurface: Surface? get() = mirrorSurfaces.surfaceFor(MirrorSurfaceSource.MIRACAST)

        private fun updatePublishedMirrorSurface(owner: Any, surface: Surface?, source: MirrorSurfaceSource?) {
            if (mirrorSurfaces.publish(owner, surface, source)) mirrorSurfaceListener?.invoke()
        }

        /** Surface 重建时通知 AirPlay 的 URL 视频播放器与镜像解码器恢复输出。 */
        @Volatile
        var mirrorSurfaceListener: (() -> Unit)? = null

        private const val IMAGE_SLIDE_INTERVAL_MS = 5_000L
        private const val QUALITY_AUTO = -1

        /** 预览进度模式：最后一次按键后多久自动完成跳转 */
        private const val PREVIEW_IDLE_COMMIT_MS = 1_000L

        /** 进度预览框宽度（在当前尺寸基础上放大到 1.1 倍） */
        private const val PREVIEW_BOX_WIDTH_DP = 145

        /** 进度预览框高度范围：竖屏片源也不至于占掉半屏 */
        private const val PREVIEW_BOX_MIN_HEIGHT_DP = 64
        private const val PREVIEW_BOX_MAX_HEIGHT_DP = 99

        /** 缩略图预加载第一轮：进度条上每 10 秒一张 */
        private const val THUMBNAIL_PRIMARY_STEP_MS = 10_000L

        /** 第二轮补点：5、15、25… 秒（10 的整数倍已在第一轮加载） */
        private const val THUMBNAIL_SECONDARY_OFFSET_MS = 5_000L
        private const val THUMBNAIL_SECONDARY_STEP_MS = 10_000L

        /** 第三轮补点：每 2 秒一张（已加载的位置自动跳过） */
        private const val THUMBNAIL_FINE_STEP_MS = 2_000L

        /** 第四轮补点：每 1 秒一张（已加载的位置自动跳过） */
        private const val THUMBNAIL_DENSE_STEP_MS = 1_000L

        /** 预览位置与已有缩略图的最大匹配距离，超出则不显示预览 */
        private const val THUMBNAIL_MATCH_WINDOW_MS = 10_000L

        /** 相邻两张缩略图之间的间隔，避免预加载占满播放带宽 */
        private const val THUMBNAIL_PRELOAD_INTERVAL_MS = 150L

        /** 快进/快退时等按键停顿这么久再发起真实取帧，跳过中间位置 */
        private const val THUMBNAIL_PRIORITY_DEBOUNCE_MS = 150L

        /** 带宽估计低于此值时放慢预加载 */
        private const val THUMBNAIL_MIN_BANDWIDTH_BPS = 800_000L

        /** 连续取帧失败达到该次数后停止预加载（片源不支持或网络异常） */
        private const val THUMBNAIL_MAX_CONSECUTIVE_FAILURES = 3

        /** 缩略图以 JPEG 字节缓存，避免整段视频的位图占用大量内存 */
        private const val THUMBNAIL_JPEG_QUALITY = 70

        /** 屏幕宽度未知时，胶片条左右各预取的缩略图数量 */
        private const val PREVIEW_SIDE_THUMBNAIL_FALLBACK = 2

        /** 预览用的已解码位图缓存数量：需覆盖宽屏两侧所有小图，避免补帧时把主图挤掉 */
        private const val PREVIEW_BITMAP_CACHE_SIZE = 24

        /** 播放中每 4 秒采样一张已播画面，快退/快进时先秒出最近邻 */
        private const val SAMPLED_FRAME_INTERVAL_MS = 4_000L
        private const val SAMPLED_FRAME_WIDTH = 160
        private const val SAMPLED_FRAME_HEIGHT = 90
        private const val SAMPLED_FRAME_CACHE_SIZE = 64
        private const val SAMPLED_FRAME_MATCH_WINDOW_MS = 5_000L

        /** HLS/DASH 取帧统一缩到 180p，并只请求最低码率清单 */
        private const val PREVIEW_EXTRACTOR_HEIGHT = 180
        private const val PREVIEW_EXTRACT_TIMEOUT_MS = 10_000L

        /** 上次投屏进度最多每隔多久落盘一次，播放器被系统回收时也能接着播 */
        private const val LAST_CAST_SAVE_INTERVAL_MS = 10_000L

        /** 距离片尾不足该时长时，下次继续视为已看完，从头播放 */
        private const val LAST_CAST_FINISH_MARGIN_MS = 5_000L

        /** 加载圆圈下方的速度刷新间隔 */
        private const val LOADING_SPEED_INTERVAL_MS = 500L

        /** 加载速度文字与圆圈底部的间距 */
        private const val LOADING_SPEED_GAP_DP = 8f

        private const val ACTION_PLAYBACK_STOPPED = "top.jast.miracastreceiver.ACTION_PLAYBACK_STOPPED"

        private const val ACTION_DISCONNECT_SENDER = "top.jast.miracastreceiver.DISCONNECT_SENDER"

        private const val ROTATE_BUTTON_HIDE_DELAY_MS = 4_000L
        private val ROTATE_REVEAL_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN
        )

        /** 连按两次返回退出投屏的间隔上限 */
        private const val EXIT_BACK_INTERVAL_MS = 2_000L

        /** 长按左/右键时，每隔多久把快进/快退步进值翻一倍 */
        private const val SEEK_ACCEL_STEP_MS = 2_000L

        /** 长按加速的步进上限（基础步进的 16 倍） */
        private const val SEEK_ACCEL_MAX_MULTIPLIER = 16
    }

    private lateinit var playerView: PlayerView
    private lateinit var mirrorSurfaceView: SurfaceView
    private lateinit var imageView: ImageView
    private lateinit var tvStatus: TextView
    private lateinit var tvTitle: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var tvError: TextView
    private lateinit var speedIndicator: TextView
    private lateinit var tvStreamInfo: TextView
    private lateinit var bufferingIndicator: ProgressBar
    private lateinit var tvLoadingSpeed: TextView

    // 加载速度：复用 StreamInfoTracker 把 ExoPlayer 的累计下载字节换算成速率
    private val loadingSpeedTracker = StreamInfoTracker()
    private var loadingSpeedJob: Job? = null
    private var loadedBytesTotal = 0L

    private var player: ExoPlayer? = null
    private var castToken: String? = null
    private var castIdleReason: String? = null
    private var castStoppedBySender = false
    private var trackSelector: DefaultTrackSelector? = null
    private var mediaUri: String? = null
    private var mediaTitle: String? = null
    private var playlist: List<String> = emptyList()
    private var playlistTitles: List<String> = emptyList()
    private var currentIndex: Int = 0
    private var slideJob: Job? = null
    private var progressUpdateJob: Job? = null
    private var qualityHeight: Int = QUALITY_AUTO
    private var isMiracastSession = false
    private var isAirPlayMirrorSession = false
    private var isPlayerVisible = false
    private var screenOnSessionActive = false
    private var mirrorAspectJob: Job? = null
    private lateinit var btnRotateOverlay: ImageButton
    private var rotateButtonHideJob: Job? = null

    // 手动旋转画面：只转画面内容，不改屏幕方向，所以电视上也有效
    /** 当前手动旋转角度（0/90/180/270，顺时针）。 */
    private var rotationDegrees = 0
    private var manualRotationDegrees = 0
    private var autoRotationDegrees = 0
    private var miracastContent = RectF(0f, 0f, 1f, 1f)
    private var cropCandidate: RectF? = null
    private var cropConfirmations = 0
    private var cropCopyPending = false
    private var lastCropSampleAt = 0L
    private var cropSession = 0
    private var autoRotateToFit = false
    /** 镜像旋转用的 TextureView 层：0° 时隐藏，仍走 SurfaceView 保住电视上的性能。 */
    private lateinit var mirrorRotateLayer: FrameLayout
    private lateinit var mirrorRotateTexture: TextureView
    private var mirrorHolderSurface: Surface? = null
    private val mirrorSurfaceToken = Any()
    private var surfacePublisherStopped = false
    private var mirrorTextureSurface: Surface? = null
    /** 点播视频旋转用的 TextureView，挂在 PlayerView 的 overlay 层（画面之上、控制条之下）。 */
    private var exoRotateLayer: FrameLayout? = null
    private var exoRotateTexture: TextureView? = null
    private var currentSpeed = 1f

    // 视频流信息面板
    private val streamInfoTracker = StreamInfoTracker()
    private var streamInfoJob: Job? = null
    private var isStreamInfoVisible = false
    private var bandwidthEstimateBps = 0L

    // 预览进度模式：按方向键只移动进度条和预览框，播放器继续从原位置播放；
    // 按 OK 或 1 秒无按键后才真正跳到所选位置。
    private var previewPositionMs: Long? = null
    private var previewIdleJob: Job? = null
    private var previewDecodeJob: Job? = null
    private var previewDecodeSeq = 0
    private var isSeekKeyDown = false
    private lateinit var previewFilmstrip: SeekFilmstripView
    private val previewBitmapCache = object : LruCache<Long, Bitmap>(PREVIEW_BITMAP_CACHE_SIZE) {}

    // 缩略图按时间点缓存为 JPEG 字节：先 10 秒一张，全部完成后补 5、15、25… 秒
    private val thumbnailCache = TreeMap<Long, ByteArray>()
    private var thumbnailPreloadJob: Job? = null
    private var thumbnailCompletedFor: String? = null

    /** 预览进度打开时优先补齐胶片条窗口内的取帧任务（与后台预加载互斥） */
    private var thumbnailPriorityJob: Job? = null

    /** 优先取帧失败的位置，避免反复重试同一个取不出的时间点 */
    private val thumbnailPriorityFailed = mutableSetOf<Long>()

    /** 取帧共用同一个 HTTP 客户端：长度探测走 keep-alive，回退整段 URL 时也复用它 */
    private val thumbnailHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /** 当前 MP4 取帧用的缓存数据源；一次取帧一个实例，取消时立即断开读取 */
    @Volatile
    private var activeCacheMediaDataSource: CacheMediaDataSource? = null

    /** 缓存路径取帧失败的地址：后续回退整段 URL，避免每次都先失败一遍 */
    private val thumbnailCacheSourceUnsupported: MutableSet<String> =
        java.util.Collections.synchronizedSet(mutableSetOf())

    /** HLS/DASH 取帧器：跨多次取帧复用，切换媒体时关闭 */
    private var previewFrameExtractor: FrameExtractor? = null
    private var previewFrameExtractorUri: String? = null
    private var previewFrameExtractorFuture: ListenableFuture<FrameExtractor.Frame>? = null

    /** 自适应流已确认无法取帧（如 DRM / SAMPLE-AES），后续直接画占位图 */
    @Volatile
    private var adaptivePreviewUnsupported = false

    /** 播放中每 4 秒采样的已播画面（160x90 RGB_565），快退时先秒出最近邻 */
    private val sampledFrames = object : LruCache<Long, Bitmap>(SAMPLED_FRAME_CACHE_SIZE) {}
    private var frameSampleJob: Job? = null
    private var lastSampledAt = 0L
    private var sampledFrameGeneration = 0

    /** 每次预览窗口变化递增，用来丢弃按旧位置取回的帧 */
    private var thumbnailRequestGeneration = 0

    /** 当前胶片条中心所在的 10 秒整点，用于判断是否需要中断旧请求 */
    private var previewThumbnailCenterMs: Long? = null

    /** 从“继续上次投屏”进入时待跳转的位置，只对本次首个媒体项生效 */
    private var pendingStartPositionMs = 0L
    private var lastCastSavedAt = 0L

    /** stopPlayback 已经把最终进度写入记录，后续 onStop/onDestroy 不要再用 0 覆盖 */
    private var lastCastFinalized = false

    /** 已请求过截帧的位置，避免 onStop/onDestroy 对同一位置重复取帧 */
    private var lastArtworkCapturePositionMs = -1L

    /** 新投屏真正进入 READY 后再清空并重建胶囊图片，避免加载失败时误删上一次的封面 */
    private var artworkSessionPending = false
    private var pendingCoverUrl: String? = null

    private var isDialogShowing = false
    private var okLongPressJob: Job? = null
    private var isLongPressSpeedActive = false
    private var okPressCommittedSeek = false

    // 长按左/右键的步进加速状态（只影响跳转步进，不碰播放速率，与 OK 长按倍速无关）
    private var seekAccelJob: Job? = null
    /** 长按时的当前步进倍数：每次长按从 1 开始，每 2 秒翻倍，上限 16。 */
    private var seekAccelMultiplier = 1

    // 连按两次返回退出投屏：记录第一次按下的时间，0 表示未处于待确认状态
    private var exitBackArmedAt = 0L

    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_REPLACED) {
                stopPlayback(endCastSession = true)
                finish() // Do not finishAffinity: a new protocol player is taking over.
                return
            }
            if (intent?.action == CastPlayerBridge.ACTION_COMMAND) {
                if (castToken == null || intent.getStringExtra(CastPlayerBridge.TOKEN) != castToken) return
                val value = intent.getDoubleExtra(CastPlayerBridge.VALUE, 0.0)
                when (intent.getStringExtra(CastPlayerBridge.COMMAND)) {
                    "PLAY" -> player?.play()
                    "PAUSE" -> player?.pause()
                    "SEEK" -> player?.seekTo(value.toLong().coerceAtLeast(0))
                    "VOLUME" -> player?.volume = value.toFloat().coerceIn(0f, 1f)
                    "STOP" -> { castStoppedBySender = true; stopPlayback(); exitPlayer() }
                }
                reportCastState()
                return
            }
            // Legacy DLNA/AirPlay commands have no Cast token and must not control
            // a newer Cast load. Global service shutdown uses the scoped bridge too.
            if (castToken != null) return
            when (intent?.action) {
                ACTION_PLAY -> if (isCurrentImage()) startImageSlideShow() else player?.play()
                ACTION_PAUSE -> if (isCurrentImage()) stopImageSlideShow() else player?.pause()
                ACTION_STOP -> {
                    // A late stop from the previous protocol must not close its replacement.
                    when (intent.getStringExtra(EXTRA_SOURCE_TYPE)) {
                        "AIRPLAY" -> if (!isAirPlayMirrorSession) return
                        "MIRACAST" -> if (!isMiracastSession) return
                    }
                    stopPlayback()
                    exitPlayer()
                }
                ACTION_SEEK -> {
                    val position = intent.getLongExtra(EXTRA_SEEK_POSITION, 0L)
                    player?.seekTo(position)
                    reportPlaybackPosition()
                }
                ACTION_SET_VOLUME -> {
                    val volume = intent.getIntExtra(EXTRA_VOLUME, 50)
                    player?.volume = volume / 100f
                }
                ACTION_SET_PLAYLIST -> handleIntent(intent)
                ACTION_SET_SPEED -> {
                    val speed = intent.getFloatExtra(EXTRA_SPEED, 1f).coerceIn(0.25f, 4f)
                    player?.setPlaybackSpeed(speed)
                    currentSpeed = speed
                    tvStatus.text = getString(R.string.status_speed, "${speed}x")
                    reportPlaybackPosition()
                }
                ACTION_SET_QUALITY_URL -> {
                    val uri = intent.getStringExtra(EXTRA_QUALITY_URI)
                    if (!uri.isNullOrBlank()) {
                        playMedia(uri)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AccentTheme.apply(this)
        super.onCreate(savedInstanceState)
        autoRotateToFit = top.jast.miracastreceiver.util.AppSettings.isAutoRotateToFit(this)
        setContentView(R.layout.activity_player)

        // 播放期间保持屏幕常亮：索尼等电视对无操作计时较激进，
        // 不加这个标志播放一段时间后会进系统屏保
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        initViews()
        initPlayer()
        handleIntent(intent)
        val airPlaySubtitles = findViewById<SubtitleView>(R.id.airplay_subtitles)
        airPlaySubtitles.setUserDefaultStyle()
        airPlaySubtitles.setUserDefaultTextSize()
        lifecycleScope.launch {
            UxPlaySubtitles.cues.collect { cues ->
                val visible = isAirPlayMirrorSession && cues.isNotEmpty()
                airPlaySubtitles.setCues(if (visible) cues else emptyList())
                airPlaySubtitles.visibility = if (visible) View.VISIBLE else View.GONE
            }
        }
        registerControlReceiver()

        Timber.i("PlayerActivity created")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun initViews() {
        playerView = findViewById(R.id.player_view)
        playerView.setControllerShowTimeoutMs(AppSettings.getControllerTimeoutMs(this))
        mirrorSurfaceView = findViewById(R.id.airplay_mirror_surface)
        imageView = findViewById(R.id.image_view)
        tvStatus = findViewById(R.id.tv_status)
        tvTitle = findViewById(R.id.tv_title)
        progressBar = findViewById(R.id.progress_bar)
        tvError = findViewById(R.id.tv_error)
        tvStreamInfo = findViewById(R.id.tv_stream_info)
        bufferingIndicator = findViewById(R.id.buffering_indicator)
        tvLoadingSpeed = findViewById(R.id.tv_loading_speed)
        // 速度文字与圆圈同为居中约束，用 translationY 下移到圆圈正下方；
        // 它不参与圆圈布局，圆圈尺寸与居中位置保持原状。
        tvLoadingSpeed.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val gapPx = LOADING_SPEED_GAP_DP * resources.displayMetrics.density
            tvLoadingSpeed.translationY =
                progressBar.height / 2f + gapPx + tvLoadingSpeed.height / 2f
        }
        speedIndicator = findViewById(R.id.tv_speed_indicator)
        previewFilmstrip = findViewById(R.id.seek_filmstrip)
        previewFilmstrip.stepMs = THUMBNAIL_PRIMARY_STEP_MS
        previewFilmstrip.accentColor = AccentTheme.currentColor(this)

        // 控制条播放中会周期性（约每秒）用真实播放位置刷新进度条。预览进度模式下
        // 必须在该回调里同步把预览位置写回去（同一帧内完成），否则进度条会跟着播放走动。
        playerView.findViewById<PlayerControlView?>(androidx.media3.ui.R.id.exo_controller)
            ?.setProgressUpdateListener { _, _ ->
                if (previewPositionMs != null) renderPreviewPosition()
            }
        btnRotateOverlay = findViewById(R.id.btn_rotate_overlay)
        btnRotateOverlay.setOnClickListener {
            rotateClockwise()
            showRotateButton(focus = false)
        }
        mirrorRotateLayer = findViewById(R.id.mirror_rotate_layer)
        mirrorRotateTexture = findViewById(R.id.mirror_rotate_texture)
        mirrorRotateTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                mirrorTextureSurface = Surface(st)
                updateMirrorSurfaceTarget()
                applyRotation()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = applyRotation()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                val old = mirrorTextureSurface
                mirrorTextureSurface = null
                updateMirrorSurfaceTarget()
                old?.release()
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
        // 屏幕尺寸/方向变化后重新计算旋转后的缩放
        findViewById<View>(android.R.id.content).addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) applyRotation()
        }
    }

    /**
     * @param lowLatency 实时投屏（Miracast）用。默认的缓冲策略是为点播设计的
     *   （起播要缓冲 2.5 秒、重缓冲后要 5 秒），而实时流的数据严格按实时速率到达，
     *   永远攒不出那么多缓冲，会陷入「解几帧 → 缓冲耗尽 → 转圈」的循环。
     */
    private fun initPlayer(lowLatency: Boolean = false) {
        player?.release()

        // 默认不限制分辨率（对应画质菜单的「自动」）。原先默认 setMaxVideoSizeSd() 会把所有
        // 播放压到标清，Miracast 的 1080p 视频轨会被直接排除，导致选不出轨道、
        // loader 停止加载，最终报 "stuck buffering and not loading"。
        trackSelector = DefaultTrackSelector(this).apply {
            setParameters(buildUponParameters().clearVideoSizeConstraints())
        }

        val loadControl = DefaultLoadControl.Builder()
            .apply {
                if (lowLatency) {
                    // maxBufferMs 不能压太小：到达上限后 ExoPlayer 会停止读取数据源，
                    // 而 RTP 仍按实时速率灌进管道，管道溢出丢数据就会把 TS 流打出空洞，
                    // 解码器拿不到完整 PES 直接黑屏。留出足够余量让它持续排空管道。
                    setBufferDurationsMs(
                        /* minBufferMs = */ 1_000,
                        /* maxBufferMs = */ 8_000,
                        /* bufferForPlaybackMs = */ 500,
                        /* bufferForPlaybackAfterRebufferMs = */ 1_000
                    )
                    setPrioritizeTimeOverSizeThresholds(true)
                }
            }
            .build()

        // 主播放器写入共享缓存（DefaultHttpDataSource 已允许跨协议重定向，
        // 避免 CDN 的 http→https 301 被当成播放错误），取帧器只读同一份缓存。
        val mediaSourceFactory = DefaultMediaSourceFactory(PlaybackCache.playerDataSourceFactory(this))

        player = ExoPlayer.Builder(this)
            .setTrackSelector(trackSelector!!)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        updateScreenOn()
                        reportCastState()
                    }
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        updateBufferingState(playbackState == Player.STATE_BUFFERING)
                        when (playbackState) {
                            Player.STATE_IDLE -> Timber.d("Player state: IDLE")
                            Player.STATE_BUFFERING -> {
                                Timber.d("Player state: BUFFERING")
                                tvStatus.text = getString(R.string.status_buffering)
                            }
                            Player.STATE_READY -> {
                                Timber.d("Player state: READY")
                                tvError.visibility = View.GONE
                                tvStatus.text = getString(R.string.playing)
                                adaptOrientationToVideo()
                                startProgressUpdates()
                                maybeStartThumbnailPreload()
                                startLastCastArtworkSession()
                                rememberLastCast()
                            }
                            Player.STATE_ENDED -> {
                                Timber.d("Player state: ENDED")
                                tvStatus.text = getString(R.string.status_finished)
                                reportPlaybackPosition()
                                playNextOrFinish()
                            }
                        }
                    }

                    override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                        val uri = mediaItem?.localConfiguration?.uri?.toString() ?: return
                        if (uri != mediaUri) {
                            mediaUri = uri
                            resetThumbnailCache()
                        }
                        if (playbackState == Player.STATE_READY) maybeStartThumbnailPreload()
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        // 缓冲中 isPlaying 也是 false，此时别把 onPlaybackStateChanged
                        // 刚写好的「正在缓冲...」覆盖成「已暂停」，那会让人以为是暂停了
                        tvStatus.text = when {
                            isPlaying -> getString(R.string.playing)
                            playbackState == Player.STATE_READY -> getString(R.string.status_paused)
                            else -> return
                        }
                    }

                    override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                        applyRotation()
                    }

                    override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                        if (castToken == null) return
                        val video = tracks.groups.filter { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                        val audio = tracks.groups.filter { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO }
                        Timber.i("Cast media tracks: video=%d, audio=%d", video.sumOf { it.length }, audio.sumOf { it.length })
                        tracks.groups.forEach { group ->
                            for (index in 0 until group.length) {
                                val format = group.getTrackFormat(index)
                                Timber.i("Cast track: type=%d, mime=%s, codec=%s, size=%dx%d, selected=%s, supported=%s",
                                    group.type, format.sampleMimeType, format.codecs, format.width, format.height,
                                    group.isTrackSelected(index), group.isTrackSupported(index))
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        castIdleReason = "ERROR"
                        reportCastState("IDLE")
                        Timber.e(error, "Player error")
                        updateBufferingState(false)
                        showPlaybackError(describePlaybackError(error))
                        tvError.visibility = View.VISIBLE
                    }
                })
                // 视频信息面板的「网速」取自带宽估计（ExoPlayer 默认的 DefaultBandwidthMeter 采样）
                addAnalyticsListener(object : AnalyticsListener {
                    override fun onBandwidthEstimate(
                        eventTime: AnalyticsListener.EventTime,
                        totalLoadTimeMs: Int,
                        totalBytesLoaded: Long,
                        bitrateEstimate: Long
                    ) {
                        bandwidthEstimateBps = bitrateEstimate
                        loadedBytesTotal = totalBytesLoaded
                    }
                })
            }

        playerView.player = player
        playerView.setShowNextButton(true)
        playerView.setShowPreviousButton(true)
    }

    /** 「更多」弹窗：控制条精简后，低频功能都收到这里。 */
    private fun showMoreMenu() {
        val labels = arrayOf(
            getString(if (isStreamInfoVisible) R.string.menu_stream_info_hide else R.string.menu_stream_info),
            getString(R.string.menu_quality),
            getString(R.string.menu_speed, formatSpeedLabel(currentSpeed)),
            getString(R.string.menu_subtitles),
            getString(R.string.cd_rotate_screen)
        )
        isDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle(R.string.more)
            .setItems(labels) { _, which ->
                // 本弹窗关闭后再打开下一级弹窗，否则 onDismiss 会把 isDialogShowing 误置回 false
                tvStatus.post {
                    when (which) {
                        0 -> toggleStreamInfo()
                        1 -> showQualityDialog()
                        2 -> showSpeedDialog()
                        3 -> Toast.makeText(this, if (isAirPlayMirrorSession) R.string.subtitles_follow_sender else R.string.subtitles_auto, Toast.LENGTH_SHORT).show()
                        4 -> rotateClockwise()
                    }
                }
            }
            .setOnDismissListener { isDialogShowing = false }
            .show()
    }

    private fun formatSpeedLabel(speed: Float): String =
        if (speed == 1f) "1.0x" else "${speed}x"

    /**
     * 按左/右键进入「预览进度模式」：只把进度条和预览框移到目标位置，播放器不 seek，
     * 画面继续从原位置播放。按 OK 或 1 秒无按键后才真正跳到所选位置。
     *
     * @param multiplier 长按加速时的步进倍数（1 表示正常单击）
     */
    private fun handleSeekPress(forward: Boolean, multiplier: Int = 1) {
        val currentPlayer = player ?: return
        if (!canPreviewSeek()) return
        val duration = currentPlayer.duration.takeIf { it > 0 } ?: return
        val base = previewPositionMs ?: currentPlayer.currentPosition
        val configuredValue = if (forward) AppSettings.getForwardValue(this) else AppSettings.getRewindValue(this)
        val baseStep = if (AppSettings.isSeekByPercent(this)) {
            (duration * configuredValue / 100f).toLong()
        } else {
            (configuredValue * 1000).toLong()
        }
        if (baseStep <= 0) return
        val step = baseStep * multiplier
        val target = (base + if (forward) step else -step).coerceIn(0L, duration)
        previewPositionMs = target
        renderPreviewPosition()
        schedulePreviewCommit()
        showNearestPreviewThumbnail(target)
    }

    /** 只有可 seek 的点播内容才启用预览进度；镜像/直播流既不跳转也不弹任何提示。 */
    private fun canPreviewSeek(): Boolean {
        if (isMirrorSession() || isCurrentImage()) return false
        val currentPlayer = player ?: return false
        if (currentPlayer.currentMediaItem == null) return false
        if (currentPlayer.duration <= 0) return false
        return currentPlayer.isCurrentMediaItemSeekable
    }

    /** 把进度条、时间文字和预览框统一画到 [previewPositionMs] 所指位置。 */
    private fun renderPreviewPosition() {
        val target = previewPositionMs ?: return
        (playerView.findViewById<View?>(R.id.exo_progress) as? TimeBar)?.setPosition(target)
        playerView.findViewById<TextView?>(R.id.exo_position)?.text = formatTimeMs(target)
        playerView.showController()
        positionPreviewFrameBox(target)
    }

    /** 每次按键都重新计时；按键仍按着时不提交，等抬起后再从 1 秒重新计时。 */
    private fun schedulePreviewCommit() {
        previewIdleJob?.cancel()
        previewIdleJob = lifecycleScope.launch {
            delay(PREVIEW_IDLE_COMMIT_MS)
            if (isSeekKeyDown) return@launch
            commitPreviewSeek()
        }
    }

    /** 退出预览进度并从进度条所选位置开始播放。 */
    private fun commitPreviewSeek() {
        val target = previewPositionMs ?: return
        previewPositionMs = null
        previewIdleJob?.cancel()
        previewIdleJob = null
        previewThumbnailCenterMs = null
        invalidateThumbnailRequest()
        player?.seekTo(target)
        hidePreviewFrameBox()
        reportPlaybackPosition()
    }

    /** 放弃预览（切源/退出投屏/退到后台）：不跳转；已预加载的缩略图保留复用。 */
    private fun cancelPreviewSeek() {
        isSeekKeyDown = false
        previewPositionMs = null
        previewIdleJob?.cancel()
        previewIdleJob = null
        previewDecodeJob?.cancel()
        previewDecodeJob = null
        previewDecodeSeq++
        previewThumbnailCenterMs = null
        invalidateThumbnailRequest()
        hidePreviewFrameBox()
    }

    /** 松开方向键：如果预览模式还在，从此刻开始 1 秒后自动完成跳转。 */
    private fun onSeekKeyReleased() {
        isSeekKeyDown = false
        if (previewPositionMs != null) schedulePreviewCommit()
    }

    // ─── 预览帧与预览框 ────────────────────────────────────────────────────

    /** 胶片条横向锚定在进度条所选位置，主缩略图保持在屏幕内。 */
    private fun positionPreviewFrameBox(target: Long) {
        val bar = playerView.findViewById<View?>(R.id.exo_progress) ?: return
        val duration = player?.duration?.takeIf { it > 0 } ?: return
        val root = findViewById<View>(android.R.id.content) ?: return
        if (bar.width <= 0 || root.width <= 0) return
        updatePreviewBoxSize()
        val (boxWidth, boxHeight) = previewBoxSizePx()
        if (boxWidth <= 0 || boxHeight <= 0) return
        val fraction = (target.toFloat() / duration).coerceIn(0f, 1f)
        val barLocation = IntArray(2).also(bar::getLocationOnScreen)
        val rootLocation = IntArray(2).also(root::getLocationOnScreen)
        val margin = dp(8)
        val rawCenterX = barLocation[0] - rootLocation[0] + bar.width * fraction
        val minCenterX = margin + boxWidth / 2f
        val maxCenterX = (root.width - margin - boxWidth / 2f).coerceAtLeast(minCenterX)
        previewFilmstrip.setViewportWidth(root.width)
        previewFilmstrip.setAnchorX(rawCenterX.coerceIn(minCenterX, maxCenterX))
        previewFilmstrip.y = (barLocation[1] - rootLocation[1] - boxHeight - margin).toFloat()
    }

    private fun previewBoxSizePx(): Pair<Int, Int> {
        val size = player?.videoSize
        val aspect = if (size != null && size.width > 0 && size.height > 0) {
            size.width.toFloat() / size.height.toFloat()
        } else {
            16f / 9f
        }
        val width = dp(PREVIEW_BOX_WIDTH_DP)
        val height = (width / aspect).toInt()
            .coerceIn(dp(PREVIEW_BOX_MIN_HEIGHT_DP), dp(PREVIEW_BOX_MAX_HEIGHT_DP))
        return width to height
    }

    private fun updatePreviewBoxSize() {
        val (width, height) = previewBoxSizePx()
        previewFilmstrip.setCenterSize(width, height)
        val params = previewFilmstrip.layoutParams
        if (params.height != height) {
            params.height = height
            previewFilmstrip.layoutParams = params
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * 自动预加载进度条缩略图：按 10 秒、5 秒、2 秒、1 秒四轮依次加密，
     * 每轮全部完成后才开始下一轮。播放缓冲时暂停，带宽偏低时放慢，避免影响正片播放。
     */
    private fun maybeStartThumbnailPreload() {
        val currentPlayer = player ?: return
        if (!isPlayerVisible) return
        if (thumbnailPreloadJob?.isActive == true) return
        // 预览优先取帧期间不启动后台预加载，避免两条取帧链路同时抢占带宽
        if (thumbnailPriorityJob?.isActive == true) return
        if (isMirrorSession() || isCurrentImage()) return
        if (currentPlayer.currentMediaItem == null) return
        if (currentPlayer.playbackState != Player.STATE_READY) return
        val uri = mediaUri ?: return
        val duration = currentPlayer.duration.takeIf { it > 0 } ?: return
        if (!currentPlayer.isCurrentMediaItemSeekable) return
        if (!canExtractPreviewFrame(uri)) return

        val cacheKey = "$uri@$duration"
        if (thumbnailCompletedFor == cacheKey) return

        thumbnailPreloadJob = lifecycleScope.launch {
            var consecutiveFailures = 0
            var aborted = false
            // 胶片条只按 10 秒整点取图；渐进式片源再补更密的轮次。
            // HLS/DASH 每张图都要拉低码率切片，不做超出界面需求的加密轮次。
            val primaryPass = generateSequence(THUMBNAIL_PRIMARY_STEP_MS) {
                it + THUMBNAIL_PRIMARY_STEP_MS
            }
            val passes = if (isAdaptivePreviewMedia(uri)) {
                listOf(primaryPass)
            } else {
                listOf(
                    primaryPass,
                    generateSequence(THUMBNAIL_SECONDARY_OFFSET_MS) {
                        it + THUMBNAIL_SECONDARY_STEP_MS
                    },
                    generateSequence(THUMBNAIL_FINE_STEP_MS) { it + THUMBNAIL_FINE_STEP_MS },
                    generateSequence(THUMBNAIL_DENSE_STEP_MS) { it + THUMBNAIL_DENSE_STEP_MS }
                )
            }
            for ((passIndex, positions) in passes.withIndex()) {
                for (position in positions.takeWhile { it < duration }) {
                    if (!isActive) return@launch
                    if (thumbnailCache.containsKey(position)) continue

                    // 播放缓冲时先暂停预加载，把带宽让给正片
                    while (isActive && player?.playbackState == Player.STATE_BUFFERING) delay(500)
                    if (!isActive) return@launch
                    // 带宽估计偏低时进一步放慢预加载节奏
                    if (bandwidthEstimateBps in 1 until THUMBNAIL_MIN_BANDWIDTH_BPS) delay(1_000)

                    val (width, height) = previewBoxSizePx()
                    val bytes = extractThumbnailBytes(uri, position, width, height)
                    if (!isActive) return@launch
                    if (bytes != null) {
                        consecutiveFailures = 0
                        thumbnailCache[position] = bytes
                        // 预览框正开着时，用新到的缩略图刷新“最近一张”
                        previewPositionMs?.let { refreshPreviewFilmstrip(it, animate = false) }
                    } else {
                        consecutiveFailures++
                        if (consecutiveFailures >= THUMBNAIL_MAX_CONSECUTIVE_FAILURES) {
                            Timber.w("Thumbnail preload aborted after %d consecutive failures", consecutiveFailures)
                            aborted = true
                            break
                        }
                    }
                    delay(THUMBNAIL_PRELOAD_INTERVAL_MS)
                }
                if (aborted || !isActive) break
                Timber.i("Thumbnail preload pass %d complete", passIndex + 1)
            }
            if (!aborted && isActive) {
                thumbnailCompletedFor = cacheKey
                Timber.i("Thumbnail preload complete: %d thumbnails", thumbnailCache.size)
            }
        }
    }

    /** 退到后台时暂停预加载；已加载的缩略图保留，回到前台后从缺口继续。 */
    private fun pauseThumbnailPreload() {
        thumbnailPreloadJob?.cancel()
        thumbnailPreloadJob = null
        thumbnailPriorityJob?.cancel()
        thumbnailPriorityJob = null
        // 协程取消不会中断 MediaMetadataRetriever/FrameExtractor 的阻塞调用，
        // 这里主动断开数据源，避免旧任务继续占着 IO 与网络
        activeCacheMediaDataSource?.cancel()
        previewFrameExtractorFuture?.cancel(true)
    }

    /** 切换媒体/退出播放时清空缩略图与解码状态。 */
    private fun resetThumbnailCache() {
        pauseThumbnailPreload()
        previewDecodeJob?.cancel()
        previewDecodeJob = null
        previewDecodeSeq++
        previewBitmapCache.evictAll()
        thumbnailCache.clear()
        thumbnailCompletedFor = null
        thumbnailPriorityFailed.clear()
        activeCacheMediaDataSource?.cancel()
        activeCacheMediaDataSource = null
        thumbnailCacheSourceUnsupported.clear()
        previewFrameExtractorFuture?.cancel(true)
        previewFrameExtractorFuture = null
        runCatching { previewFrameExtractor?.close() }
        previewFrameExtractor = null
        previewFrameExtractorUri = null
        adaptivePreviewUnsupported = false
        sampledFrameGeneration++
        sampledFrames.evictAll()
        lastSampledAt = 0L
        previewThumbnailCenterMs = null
        thumbnailRequestGeneration++
        if (::previewFilmstrip.isInitialized) {
            hidePreviewFrameBox()
        }
    }

    /**
     * 显示选中位置附近的胶片条：窗口内所有槽位立即铺开，已缓存的帧直接显示，
     * 未加载的帧由胶片条画灰色占位图；缺失的帧交给优先取帧任务补齐。
     *
     * @param animate 是否播放滑动/缩放动画（按键移动时开启，补帧刷新时关闭）
     */
    private fun showNearestPreviewThumbnail(positionMs: Long, animate: Boolean = true) {
        val positions = refreshPreviewFilmstrip(positionMs, animate)
        if (positions.isEmpty()) return
        // 中心位置变化说明窗口已经翻页：中断旧请求，只服务最新位置
        if (positions.first() != previewThumbnailCenterMs) {
            previewThumbnailCenterMs = positions.first()
            invalidateThumbnailRequest()
        }
        if (positions.any { !thumbnailCache.containsKey(it) && it !in thumbnailPriorityFailed }) {
            ensurePriorityThumbnails()
        }
    }

    /** 让正在进行的取帧立即作废：缓存读取 / FrameExtractor 任务会被取消，旧结果自动丢弃。 */
    private fun invalidateThumbnailRequest() {
        thumbnailRequestGeneration++
        activeCacheMediaDataSource?.cancel()
        previewFrameExtractorFuture?.cancel(true)
    }

    /**
     * 快进/快退时优先补齐胶片条窗口内的缩略图：先取离选中位置最近的一帧，
     * 再依次向两侧补 10 秒整点；每取到一张立即刷新显示。
     * 取帧期间暂停后台预加载，避免两条取帧链路同时抢占播放带宽。
     */
    private fun ensurePriorityThumbnails() {
        if (thumbnailPriorityJob?.isActive == true) return
        val uri = mediaUri ?: return
        if (!canExtractPreviewFrame(uri)) return
        pauseThumbnailPreload()
        thumbnailPriorityJob = lifecycleScope.launch {
            try {
                var lastTarget = Long.MIN_VALUE
                while (isActive) {
                    val target = previewPositionMs ?: break
                    // 位置还在快速变化时先等按键停顿，不去取中间位置的帧
                    if (target != lastTarget) {
                        lastTarget = target
                        delay(THUMBNAIL_PRIORITY_DEBOUNCE_MS)
                        if (previewPositionMs != target) continue
                    }
                    val position = previewFramePositions(target).firstOrNull {
                        !thumbnailCache.containsKey(it) && it !in thumbnailPriorityFailed
                    } ?: break
                    // 正片缓冲时先暂停取帧，把带宽让给播放
                    while (isActive && player?.playbackState == Player.STATE_BUFFERING) delay(500)
                    if (!isActive) break
                    val generation = thumbnailRequestGeneration
                    val (width, height) = previewBoxSizePx()
                    val bytes = extractThumbnailBytes(uri, position, width, height)
                    if (!isActive) break
                    if (bytes != null) {
                        thumbnailCache[position] = bytes
                        // 每加载完一张立即显示，占位图逐个换成缩略图
                        previewPositionMs?.let { refreshPreviewFilmstrip(it, animate = false) }
                    } else if (generation == thumbnailRequestGeneration) {
                        // 只有确实失败才拉黑；被新按键取消的旧请求不算失败
                        thumbnailPriorityFailed.add(position)
                    }
                }
            } finally {
                // 预览取帧结束（跳转完成或取消）后恢复后台预加载；
                // 已被取消的旧任务不能清掉后来新建任务的引用
                if (thumbnailPriorityJob === coroutineContext[Job]) {
                    thumbnailPriorityJob = null
                    if (isActive) maybeStartThumbnailPreload()
                }
            }
        }
    }

    /**
     * 把窗口内所有位置的帧推到胶片条（未加载的帧传空位图作灰色占位），
     * 并逐张解码缓存里的 JPEG，解出一张刷新一张。
     *
     * @return 窗口内的所有位置，按离选中位置由近到远排序；为空表示无法预览
     */
    private fun refreshPreviewFilmstrip(positionMs: Long, animate: Boolean): List<Long> {
        if (previewPositionMs == null) return emptyList()
        // 先按当前位置摆好胶片条，visibleSideCount() 需要最新的屏幕宽度和锚点
        previewPositionMs?.let { positionPreviewFrameBox(it) }
        val positions = previewFramePositions(positionMs)
        if (positions.isEmpty()) {
            previewDecodeJob?.cancel()
            previewDecodeJob = null
            previewDecodeSeq++
            hidePreviewFrameBox()
            return emptyList()
        }
        previewDecodeJob?.cancel()
        val seq = ++previewDecodeSeq
        previewDecodeJob = lifecycleScope.launch {
            fun push(animateFrames: Boolean) {
                val frames = positions.mapIndexed { index, position ->
                    // 已解码的正式缩略图优先；还没有时用播放中采样的最近邻画面秒出图。
                    // 中心槽位如果没有落在窗口内的采样，就用离选中位置最近的已播画面兜底。
                    val bitmap = previewBitmapCache.get(position)
                        ?: nearestSampledFrame(position)
                        ?: if (index == 0) nearestSampledFrame(positionMs) else null
                    SeekFilmstripView.Frame(position, bitmap)
                }
                previewFilmstrip.setFrames(positionMs, frames, animateFrames)
                previewFilmstrip.visibility = View.VISIBLE
                previewPositionMs?.let { positionPreviewFrameBox(it) }
            }
            // 先用已解码的帧和占位图立即出图，缺的帧在后台补上后逐张刷新
            push(animate)
            for (position in positions) {
                if (!isActive || seq != previewDecodeSeq || previewPositionMs == null) break
                if (previewBitmapCache.get(position) != null) continue
                val bytes = thumbnailCache[position] ?: continue
                val bitmap = withContext(Dispatchers.IO) {
                    runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                }
                if (!isActive || seq != previewDecodeSeq || previewPositionMs == null) break
                if (bitmap != null) {
                    previewBitmapCache.put(position, bitmap)
                    push(false)
                }
            }
        }
        return positions
    }

    /**
     * 选中位置附近按 10 秒间隔取整的帧位置：主图取离选中位置最近的 10 秒整点，
     * 两侧按屏幕宽度向左右展开到 10 秒整点；未加载的位置同样返回，由胶片条画占位图。
     */
    private fun previewFramePositions(targetMs: Long): List<Long> {
        val uri = mediaUri ?: return emptyList()
        if (!canExtractPreviewFrame(uri)) return emptyList()
        val sideCount = if (::previewFilmstrip.isInitialized) {
            previewFilmstrip.visibleSideCount()
        } else {
            PREVIEW_SIDE_THUMBNAIL_FALLBACK
        }
        val step = THUMBNAIL_PRIMARY_STEP_MS
        val centerIndex = Math.round(targetMs.toDouble() / step)
        val duration = player?.duration?.takeIf { it > 0 }
        val positions = ArrayList<Long>(sideCount * 2 + 1)
        for (offset in -sideCount..sideCount) {
            val position = (centerIndex + offset) * step
            if (position < 0) continue
            if (duration != null && position >= duration) continue
            positions.add(position)
        }
        // 主图优先解码：先离选中位置最近的，再依次向两侧补小图
        positions.sortBy { abs(it - targetMs) }
        return positions
    }

    private fun findNearestThumbnail(positionMs: Long): Map.Entry<Long, ByteArray>? {
        val floor = thumbnailCache.floorEntry(positionMs)
        val ceiling = thumbnailCache.ceilingEntry(positionMs)
        return listOfNotNull(floor, ceiling)
            .minByOrNull { abs(it.key - positionMs) }
            ?.takeIf { abs(it.key - positionMs) <= THUMBNAIL_MATCH_WINDOW_MS }
    }

    /** 在播放采样缓存里找离 [positionMs] 最近的已播画面；超出窗口不用，避免显示错位内容。 */
    private fun nearestSampledFrame(positionMs: Long): Bitmap? {
        val nearest = sampledFrames.snapshot().entries
            .minByOrNull { abs(it.key - positionMs) } ?: return null
        return nearest.value.takeIf { abs(nearest.key - positionMs) <= SAMPLED_FRAME_MATCH_WINDOW_MS }
    }

    /** 播放中按固定间隔采样已播画面，快退时无需联网即可先出图。 */
    private fun startPlayedFrameSampling() {
        if (frameSampleJob?.isActive == true) return
        frameSampleJob = lifecycleScope.launch {
            while (isActive) {
                delay(1_000)
                samplePlayedFrameIfNeeded()
            }
        }
    }

    private fun stopPlayedFrameSampling() {
        frameSampleJob?.cancel()
        frameSampleJob = null
    }

    private fun samplePlayedFrameIfNeeded() {
        if (!isPlayerVisible || isMirrorSession() || isCurrentImage()) return
        // 预览进度只移动进度条，正片仍在原位播放，继续采样可以覆盖这一段播放进度
        val current = player ?: return
        if (current.playbackState != Player.STATE_READY || !current.isPlaying) return
        if (current.currentMediaItem == null || !current.isCurrentMediaItemSeekable) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSampledAt < SAMPLED_FRAME_INTERVAL_MS) return
        lastSampledAt = now
        capturePlayedFrame(current.currentPosition, sampledFrameGeneration)
    }

    /** 从当前视频输出取一张小图：SurfaceView 用 PixelCopy，TextureView 直接 getBitmap。 */
    private fun capturePlayedFrame(positionMs: Long, generation: Int) {
        // 旋转播放时画面输出到 overlay 层的 TextureView，优先从它取
        val rotateTexture = exoRotateTexture
        if (rotateTexture != null && rotateTexture.isAvailable &&
            exoRotateLayer?.visibility == View.VISIBLE
        ) {
            rotateTexture.getBitmap(SAMPLED_FRAME_WIDTH, SAMPLED_FRAME_HEIGHT)?.let {
                storeSampledFrame(positionMs, it, generation)
            }
            return
        }
        (playerView.videoSurfaceView as? TextureView)?.takeIf { it.isAvailable }?.let { texture ->
            texture.getBitmap(SAMPLED_FRAME_WIDTH, SAMPLED_FRAME_HEIGHT)?.let {
                storeSampledFrame(positionMs, it, generation)
            }
            return
        }
        if (Build.VERSION.SDK_INT < 24) return
        val surfaceView = playerView.videoSurfaceView as? SurfaceView ?: return
        val surface = surfaceView.holder.surface
        if (!surface.isValid) return
        val raw = Bitmap.createBitmap(
            SAMPLED_FRAME_WIDTH, SAMPLED_FRAME_HEIGHT, Bitmap.Config.ARGB_8888
        )
        try {
            PixelCopy.request(surface, raw, { result ->
                if (result == PixelCopy.SUCCESS && !isDestroyed) {
                    storeSampledFrame(positionMs, raw, generation)
                } else {
                    raw.recycle()
                }
            }, Handler(Looper.getMainLooper()))
        } catch (_: IllegalArgumentException) {
            raw.recycle()
        }
    }

    /** 转成 160x90 的 RGB_565（约 28KB）；不主动 recycle，避免胶片条正在绘制时被回收。 */
    private fun storeSampledFrame(positionMs: Long, source: Bitmap, generation: Int) {
        val small = try {
            source.copy(Bitmap.Config.RGB_565, false)
        } catch (_: Throwable) {
            null
        } finally {
            source.recycle()
        }
        if (small != null && generation == sampledFrameGeneration) {
            sampledFrames.put(positionMs, small)
        }
    }

    /** 渐进式文件走系统取帧器；HLS/DASH 走 FrameExtractor；确认不可用时不再弹空框。 */
    private fun canExtractPreviewFrame(uri: String): Boolean {
        if (uri.startsWith("http://") || uri.startsWith("https://")) {
            if (isAdaptivePreviewMedia(uri)) return !adaptivePreviewUnsupported
            return true
        }
        return uri.startsWith("content://") || uri.startsWith("file://")
    }

    /** 路径或 MediaItem MIME 任一表明是 HLS/DASH，就绝不交给 MediaMetadataRetriever。 */
    private fun isAdaptivePreviewMedia(uri: String): Boolean {
        if (isAdaptivePreviewUri(uri)) return true
        val mimeType = player?.currentMediaItem?.localConfiguration?.mimeType
        return mimeType == MimeTypes.APPLICATION_M3U8 ||
            mimeType == MimeTypes.APPLICATION_MPD
    }

    /**
     * 后台解码关键帧并压缩成 JPEG 字节。
     *
     * 渐进式片源沿用 MediaMetadataRetriever，但通过共享缓存数据源读取；
     * HLS/DASH 使用 FrameExtractor，只请求最低码率清单并缩到 180p。
     */
    private suspend fun extractThumbnailBytes(
        uri: String,
        positionMs: Long,
        width: Int,
        height: Int,
    ): ByteArray? {
        val bitmap = loadPreviewFrame(uri, positionMs, width, height) ?: return null
        return withContext(Dispatchers.IO) {
            try {
                ByteArrayOutputStream().use { out ->
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, THUMBNAIL_JPEG_QUALITY, out)) {
                        out.toByteArray()
                    } else null
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    private suspend fun loadPreviewFrame(
        uri: String,
        positionMs: Long,
        width: Int,
        height: Int,
    ): Bitmap? {
        if (isAdaptivePreviewMedia(uri)) {
            return loadAdaptivePreviewFrame(uri, positionMs)
        }
        return withContext(Dispatchers.IO) {
            loadProgressivePreviewFrame(uri, positionMs, width, height)
        }
    }

    /**
     * MP4 等渐进式片源：系统取帧器通过共享缓存数据源随机读取。主播放器已缓冲的区间
     * 直接命中缓存，未命中的区间由 CacheDataSource 按 Range 拉取；缓存路径失败时
     * 回退整段 URL 再试一次。
     */
    private fun loadProgressivePreviewFrame(
        uri: String,
        positionMs: Long,
        width: Int,
        height: Int,
    ): Bitmap? {
        fun decodeWith(configure: (MediaMetadataRetriever) -> Unit): Bitmap? {
            val retriever = MediaMetadataRetriever()
            return try {
                configure(retriever)
                val timeUs = positionMs * 1000
                if (Build.VERSION.SDK_INT >= 27) {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        width.coerceAtLeast(1),
                        height.coerceAtLeast(1)
                    )
                } else {
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            } catch (t: Throwable) {
                Timber.w(t, "Preview frame extraction failed at $positionMs ms")
                null
            } finally {
                runCatching { retriever.release() }
            }
        }

        if (uri.startsWith("http://") || uri.startsWith("https://")) {
            if (uri !in thumbnailCacheSourceUnsupported) {
                val dataSource = runCatching {
                    CacheMediaDataSource(
                        uri,
                        PlaybackCache.extractorDataSourceFactory(this),
                        thumbnailHttpClient,
                    ) { PlaybackCache.contentLength(this, uri) }
                }.onFailure {
                    Timber.w(it, "Unable to use shared cache for preview")
                }.getOrNull()
                if (dataSource != null) {
                    activeCacheMediaDataSource = dataSource
                    val bitmap = try {
                        decodeWith { it.setDataSource(dataSource) }
                    } finally {
                        // 取帧可能被取消后已有新实例接管，只有自己还是当前实例时才清空引用
                        if (activeCacheMediaDataSource === dataSource) {
                            activeCacheMediaDataSource = null
                        }
                        dataSource.close()
                    }
                    if (bitmap != null) return bitmap
                    // 被新按键取消的旧请求不算失败，也不回退
                    if (dataSource.wasCancelled) return null
                    // 缓存路径失败：回退整段 URL，成功后记住该地址不再尝试缓存路径
                    val fallback = decodeWith { it.setDataSource(uri, emptyMap<String, String>()) }
                    if (fallback != null) thumbnailCacheSourceUnsupported.add(uri)
                    return fallback
                }
            }
            return decodeWith { it.setDataSource(uri, emptyMap<String, String>()) }
        }
        return decodeWith { it.setDataSource(this, Uri.parse(uri)) }
    }

    /**
     * HLS/DASH：FrameExtractor 使用只读缓存数据源与最低码率清单，CLOSEST_SYNC 只解
     * 关键帧，效果链把画面缩到 180p。DRM/SAMPLE-AES 会失败，随后整条流降级为占位图。
     */
    private suspend fun loadAdaptivePreviewFrame(uri: String, positionMs: Long): Bitmap? {
        val future = withContext(Dispatchers.Main) {
            try {
                obtainPreviewFrameExtractor(uri).getFrame(positionMs)
            } catch (t: Throwable) {
                Timber.w(t, "Unable to create preview frame extractor")
                return@withContext null
            }
        } ?: return null
        previewFrameExtractorFuture = future
        return try {
            withContext(Dispatchers.IO) {
                future.get(PREVIEW_EXTRACT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }.bitmap
        } catch (t: Throwable) {
            future.cancel(true)
            when (t) {
                is java.util.concurrent.TimeoutException,
                is java.util.concurrent.CancellationException -> Unit

                is java.util.concurrent.ExecutionException -> {
                    val cause = t.cause ?: t
                    if (isDrmPreviewFailure(cause)) {
                        // DRM / SAMPLE-AES 无法用 FrameExtractor 解，整条流跳过预览
                        adaptivePreviewUnsupported = true
                    }
                    Timber.w(cause, "Adaptive preview frame extraction failed")
                }

                else -> Timber.w(t, "Adaptive preview frame extraction failed")
            }
            null
        } finally {
            if (previewFrameExtractorFuture === future) previewFrameExtractorFuture = null
        }
    }

    /** DRM/SAMPLE-AES 的失败不值得按位置重试，直接整条流降级为占位图。 */
    private fun isDrmPreviewFailure(cause: Throwable): Boolean {
        val chain = generateSequence(cause) { it.cause }.toList()
        val playbackError = chain.filterIsInstance<PlaybackException>().firstOrNull()
        if (playbackError?.errorCodeName?.startsWith("ERROR_CODE_DRM") == true) return true
        return chain.any { error ->
            val message = error.message ?: return@any false
            message.contains("SAMPLE-AES", ignoreCase = true) ||
                (error is PlaybackException && message.contains("DRM", ignoreCase = true))
        }
    }

    /** 同一媒体复用取帧器；切换媒体时关闭旧的。只在主线程调用。 */
    private fun obtainPreviewFrameExtractor(uri: String): FrameExtractor {
        previewFrameExtractor?.let { if (previewFrameExtractorUri == uri) return it }
        previewFrameExtractorFuture?.cancel(true)
        previewFrameExtractorFuture = null
        runCatching { previewFrameExtractor?.close() }
        previewFrameExtractor = null

        val dataSourceFactory = PlaybackCache.extractorDataSourceFactory(this)
        val mediaSourceFactory = AdaptivePreviewMediaSourceFactory(
            HlsMediaSource.Factory(dataSourceFactory)
                .setPlaylistParserFactory(LowestBitrateHlsPlaylistParserFactory()),
            DashMediaSource.Factory(dataSourceFactory)
                .setManifestParser(LowestBitrateDashManifestParser())
        )
        // 沿用主播放器识别出的 MIME，避免无扩展名的 HLS/DASH 地址被工厂分错流
        val mimeType = player?.currentMediaItem?.localConfiguration?.mimeType
        val mediaItem = MediaItem.Builder()
            .setUri(uri)
            .apply {
                if (mimeType == MimeTypes.APPLICATION_M3U8 ||
                    mimeType == MimeTypes.APPLICATION_MPD
                ) {
                    setMimeType(mimeType)
                }
            }
            .build()
        val extractor = FrameExtractor.Builder(this, mediaItem)
            .setSeekParameters(SeekParameters.CLOSEST_SYNC)
            .setEffects(listOf<Effect>(Presentation.createForHeight(PREVIEW_EXTRACTOR_HEIGHT)))
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
        previewFrameExtractorUri = uri
        previewFrameExtractor = extractor
        return extractor
    }

    private fun hidePreviewFrameBox() {
        if (!::previewFilmstrip.isInitialized) return
        previewFilmstrip.visibility = View.GONE
        previewFilmstrip.clear()
    }

    private fun formatTimeMs(ms: Long): String {
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format("%d:%02d", minutes, seconds)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 镜像/图片模式：遥控器按 OK 或上下键先呼出旋转按钮并给它焦点，再按 OK 就旋转
        if (event.action == KeyEvent.ACTION_DOWN && !isDialogShowing && usesRotateOverlay() &&
            event.keyCode in ROTATE_REVEAL_KEYS) {
            val alreadyFocused = btnRotateOverlay.visibility == View.VISIBLE && btnRotateOverlay.isFocused
            showRotateButton(focus = true)
            if (!alreadyFocused) return true
        }
        val isOkKey = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        if (isOkKey && !isCurrentImage() && !isDialogShowing && player != null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                // 预览进度模式下按 OK：从进度条所选位置开始播放
                if (previewPositionMs != null) {
                    commitPreviewSeek()
                    okPressCommittedSeek = true
                    return true
                }
                isLongPressSpeedActive = false
                okLongPressJob?.cancel()
                okLongPressJob = lifecycleScope.launch {
                    delay(500)
                    val speed = AppSettings.getLongPressSpeed(this@PlayerActivity)
                    player?.setPlaybackSpeed(speed)
                    isLongPressSpeedActive = true
                    speedIndicator.text = String.format("%.1f倍速中", speed)
                    speedIndicator.visibility = View.VISIBLE
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN) return true
            if (event.action == KeyEvent.ACTION_UP) {
                if (okPressCommittedSeek) {
                    okPressCommittedSeek = false
                    return true
                }
                okLongPressJob?.cancel()
                if (isLongPressSpeedActive) {
                    player?.setPlaybackSpeed(1f)
                    currentSpeed = 1f
                    speedIndicator.visibility = View.GONE
                } else {
                    player?.let { if (it.isPlaying) it.pause() else it.play() }
                }
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && !isDialogShowing) {
            // 镜像/Miracast 没有控制条，INFO 键是信息面板入口；MENU 键弹出「更多」菜单
            if (event.keyCode == KeyEvent.KEYCODE_INFO) {
                toggleStreamInfo()
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                showMoreMenu()
                return true
            }
            // 面板打开时返回键先关面板；否则连按两次才退出投屏
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.repeatCount == 0) return handleBackPressed()
                return true
            }
        }
        val isForwardKey = event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
            event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        val isRewindKey = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND
        if ((isForwardKey || isRewindKey) && !isCurrentImage() && !isDialogShowing && player != null) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) {
                    isSeekKeyDown = true
                    startSeekRepeatAcceleration()
                    handleSeekPress(forward = isForwardKey)
                } else if (!AppSettings.isSeekByPercent(this)) {
                    // 长按产生的重复事件每个都推进一次，倍数由 2 秒定时器单独翻倍。
                    // 按比例模式下不加速，重复事件一律忽略，等同普通单击。
                    handleSeekPress(forward = isForwardKey, multiplier = seekAccelMultiplier)
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                finishSeekRepeatAcceleration()
                onSeekKeyReleased()
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && !isCurrentImage() && !isDialogShowing) {
            val isPlayPauseKey = event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            if (isPlayPauseKey && player != null) {
                player?.let { activePlayer ->
                    if (activePlayer.isPlaying) activePlayer.pause() else activePlayer.play()
                }
                playerView.showController()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * 返回键：第一次只提示，2 秒内再按一次才真正退出投屏。
     *
     * @return 是否已消费该按键
     */
    private fun handleBackPressed(): Boolean {
        if (isStreamInfoVisible) {
            hideStreamInfo()
            return true
        }
        val now = SystemClock.uptimeMillis()
        if (exitBackArmedAt != 0L && now - exitBackArmedAt <= EXIT_BACK_INTERVAL_MS) {
            exitBackArmedAt = 0L
            exitCast()
            return true
        }
        exitBackArmedAt = now
        Toast.makeText(this, "再按一次返回退出投屏", Toast.LENGTH_SHORT).show()
        return true
    }

    /** 用户主动退出：先断开当前投屏会话，再关界面，避免会话留在后台。 */
    private fun exitCast() {
        val disconnect = Intent(ACTION_DISCONNECT_SENDER).apply { setPackage(packageName) }
        when {
            isMiracastSession -> {
                disconnect.putExtra("miracast", true)
                sendBroadcast(disconnect)
            }
            isAirPlayMirrorSession -> {
                disconnect.putExtra("miracast", false)
                sendBroadcast(disconnect)
            }
        }
        stopPlayback(endCastSession = true)
        exitPlayer()
    }

    /**
     * 开始一次长按：倍数从 1 起步，按住期间每 2 秒翻倍（上限 16 倍）。
     * 这里只负责维护倍数，实际推进由系统按键重复事件驱动，所以进度条会连续移动，
     * 不会出现「每 2 秒才走一步」。
     *
     * 按比例跳转模式下不启用加速，倍数固定为 1，重复事件也不会推进。
     */
    private fun startSeekRepeatAcceleration() {
        seekAccelMultiplier = 1
        seekAccelJob?.cancel()
        if (AppSettings.isSeekByPercent(this) || !canPreviewSeek()) return
        seekAccelJob = lifecycleScope.launch {
            while (isActive) {
                delay(SEEK_ACCEL_STEP_MS)
                seekAccelMultiplier = (seekAccelMultiplier * 2).coerceAtMost(SEEK_ACCEL_MAX_MULTIPLIER)
            }
        }
    }

    /** 松开按键：立即停止加速并清除累计倍数，下次长按重新从 1 倍开始。 */
    private fun finishSeekRepeatAcceleration() {
        seekAccelJob?.cancel()
        seekAccelJob = null
        seekAccelMultiplier = 1
    }

    private fun handleIntent(intent: Intent?) {
        // 换源/换会话时先丢掉上一个内容的预览状态、缩略图与预加载任务
        cancelPreviewSeek()
        resetThumbnailCache()
        // 镜像会话不走媒体播放，不会重建胶囊图片
        artworkSessionPending = false
        pendingCoverUrl = null
        findViewById<SubtitleView>(R.id.airplay_subtitles).apply {
            setCues(emptyList())
            visibility = View.GONE
        }
        top.jast.miracastreceiver.castplus.CastPlusReceiver.current?.end()
        val nextCastToken = if (intent?.getStringExtra(EXTRA_SOURCE_TYPE) == "CAST")
            intent.getStringExtra(CastPlayerBridge.TOKEN) else null
        if (castToken != null && castToken != nextCastToken) reportCastState("IDLE", "INTERRUPTED", endSession = true)
        if (castToken == null && nextCastToken != null) reportPlaybackStopped()
        // Stop the old media before assigning the new load token: its callbacks must not
        // report IDLE/ERROR against the next Cast LOAD.
        if (castToken != null || nextCastToken != null) {
            castToken = null
            player?.stop()
            player?.clearMediaItems()
        }
        castToken = nextCastToken
        castIdleReason = null
        castStoppedBySender = false
        // 每次新的投屏请求都从 0° 开始
        rotationDegrees = 0
        manualRotationDegrees = 0
        autoRotationDegrees = 0
        cropSession++
        miracastContent = RectF(0f, 0f, 1f, 1f)
        cropCandidate = null
        cropConfirmations = 0
        lastCropSampleAt = 0L
        // Activity 可被新投屏请求复用；清角度之外还要清掉旧 TextureView 变换和输出目标。
        mirrorRotateTexture.setTransform(Matrix())
        mirrorRotateLayer.visibility = View.GONE
        exoRotateTexture?.setTransform(Matrix())
        exoRotateTexture?.let { player?.clearVideoTextureView(it) }
        exoRotateLayer?.visibility = View.GONE
        playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        (playerView.videoSurfaceView as? SurfaceView)?.let { player?.setVideoSurfaceView(it) }
        resetImageRotation()
        updateMirrorSurfaceTarget()
        if (intent?.getStringExtra(EXTRA_SOURCE_TYPE) == "MIRACAST") {
            manualRotationDegrees = top.jast.miracastreceiver.util.AppSettings.getMiracastManualRotation(this)
            startMiracastPlayback(intent.getIntExtra(EXTRA_RTP_PORT, 0), intent.getStringExtra(EXTRA_SESSION_ID))
            return
        }

        if (intent?.getBooleanExtra(EXTRA_IS_AIRPLAY_MIRROR, false) == true) {
            manualRotationDegrees = top.jast.miracastreceiver.util.AppSettings.getAirPlayManualRotation(this)
            startAirPlayMirrorPlayback()
            return
        }

        val list = intent?.getStringArrayListExtra(EXTRA_MEDIA_URIS)
            ?: intent?.getStringExtra(EXTRA_MEDIA_URI)?.let { arrayListOf(it) }
            ?: arrayListOf()
        val titles = intent?.getStringArrayListExtra(EXTRA_MEDIA_TITLES)
            ?: intent?.getStringExtra(EXTRA_MEDIA_TITLE)?.let { arrayListOf(it) }
            ?: arrayListOf()

        playlist = list.filter { it.isNotBlank() }
        playlistTitles = titles
        currentIndex = intent?.getIntExtra(EXTRA_START_INDEX, 0)?.coerceIn(0, (playlist.size - 1).coerceAtLeast(0)) ?: 0
        // 「继续上次投屏」带进来的续播位置，只对本次首个媒体项生效
        pendingStartPositionMs = intent?.getLongExtra(EXTRA_START_POSITION_MS, 0L) ?: 0L

        // 从胶囊续播时保留上一次的封面/截帧；图片投屏不写入上次投屏记录，也不要动原来的封面
        val isResume = intent?.getStringExtra(EXTRA_SOURCE_TYPE) == "RESUME"
        val firstUri = playlist.firstOrNull()
        val isImageCast = firstUri != null && isImageUri(firstUri)
        lastArtworkCapturePositionMs = -1L
        artworkSessionPending = playlist.isNotEmpty() && !isResume && !isImageCast
        pendingCoverUrl = if (artworkSessionPending) {
            intent?.getStringExtra(EXTRA_MEDIA_COVER)
        } else {
            null
        }

        if (playlist.isNotEmpty()) {
            playCurrent()
        }
    }

    private fun playCurrent() {
        mediaUri = playlist.getOrNull(currentIndex)
        mediaTitle = playlistTitles.getOrNull(currentIndex) ?: getString(R.string.title_dlna_indexed, currentIndex + 1, playlist.size)
        tvTitle.text = mediaTitle
        val uri = mediaUri ?: return
        if (castToken == null && isImageUri(uri)) {
            showImage(uri)
        } else {
            playMedia(uri)
        }
    }

    private fun startAirPlayMirrorPlayback() {
        Timber.i("Starting AirPlay mirror playback")
        ApLat.mark("PLAYER_MIRROR_BEGIN", "")
        requestBestDisplayMode()
        isAirPlayMirrorSession = true
        isMiracastSession = false
        // AirPlay 镜像由发送端决定画面方向，不再提供右下角旋转按钮
        rotateButtonHideJob?.cancel()
        btnRotateOverlay.visibility = View.GONE
        streamInfoTracker.reset()
        screenOnSessionActive = true
        updateScreenOn()
        stopImageSlideShow()
        player?.clearVideoSurface()
        player?.pause()
        playerView.player = null
        playerView.visibility = View.GONE
        mirrorSurfaceView.visibility = View.VISIBLE
        imageView.visibility = View.GONE
        tvTitle.text = getString(R.string.title_iphone_mirror)
        tvStatus.text = getString(R.string.status_receiving_iphone)
        tvError.visibility = View.GONE
        updateBufferingState(false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        publishMirrorSurface()
        applyRotation()
        showRotateButton(focus = false)
    }

    /**
     * 把手屏镜像窗口切到面板的最大显示模式（通常是 3840x2160@60）。
     *
     * Android TV 的窗口合成层默认可能只有 1080p：SurfaceView 里的 4K 视频会先被系统缩到
     * 1080p，再由电视放大回 4K，文字和细线明显发虚。preferredDisplayModeId 让窗口直接
     * 跑在 4K 模式，硬解输出的 4K 帧走 HWC 视频层直出。已经是最大模式时不做切换。
     */
    private fun requestBestDisplayMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val display = (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
            ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        // Display.getMode() may be null on devices without mode support (minSdk 21 handled above).
        val current = display.mode ?: return
        val modes = display.supportedModes
        // 优先 16:9（3840x2160），避免选到 DCI 4096x2160 之类的模式给画面加黑边。
        val candidates = modes.filter {
            it.physicalWidth.toLong() * 9 == it.physicalHeight.toLong() * 16
        }.ifEmpty { modes.toList() }
        val best = candidates.maxWithOrNull(
            compareBy<Display.Mode> { it.physicalWidth.toLong() * it.physicalHeight }
                .thenBy { it.refreshRate }
        ) ?: return
        if (best.modeId == current.modeId) return
        if (best.physicalWidth < current.physicalWidth || best.physicalHeight < current.physicalHeight) return
        val attrs = window.attributes
        attrs.preferredDisplayModeId = best.modeId
        window.attributes = attrs
        Timber.i("Requested display mode ${best.physicalWidth}x${best.physicalHeight}" +
            "@${best.refreshRate}Hz (was ${current.physicalWidth}x${current.physicalHeight}" +
            "@${current.refreshRate}Hz)")
    }

    /**
     * 把镜像 SurfaceView 的 Surface 发布给解码器。AirPlay 镜像和 Miracast 共用这一块
     * Surface —— 两者都是「解码器直接送显」的实时镜像，不经过 ExoPlayer。
     *
     * 应用切后台时 SurfaceView 会销毁 Surface、回到前台再造一个新的，所以必须持续跟踪
     * 变化并置空，否则解码器会往失效的 Surface 上写，画面一直黑。
     */
    private fun publishMirrorSurface() {
        val waitingText = getString(
            if (isMiracastSession) R.string.status_waiting_windows else R.string.status_waiting_airplay
        )
        val activeText = getString(
            if (isMiracastSession) R.string.status_receiving_windows else R.string.status_receiving_iphone
        )

        fun publish(holder: SurfaceHolder) {
            mirrorHolderSurface = holder.surface.takeIf { it.isValid }
            updateMirrorSurfaceTarget()
            ApLat.mark("SURFACE", "valid=${mirrorSurface != null}")
            Timber.i("Mirror surface ${if (mirrorSurface == null) "not ready" else "ready"}")
            tvStatus.text = if (mirrorSurface == null) waitingText else activeText
        }

        mirrorSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = publish(holder)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = publish(holder)
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                Timber.i("Mirror surface destroyed")
                mirrorHolderSurface = null
                updateMirrorSurfaceTarget()
            }
        })
        mirrorSurfaceView.post { publish(mirrorSurfaceView.holder) }
        startMirrorAspectFitUpdates()
    }

    private fun startMirrorAspectFitUpdates() {
        mirrorAspectJob?.cancel()
        mirrorAspectJob = lifecycleScope.launch {
            var lastW = 0
            var lastH = 0
            var lastParentW = 0
            var lastParentH = 0
            while (isActive) {
                sampleMiracastContent()
                val videoW = StreamStats.videoWidth
                val videoH = StreamStats.videoHeight
                // 手动旋转后父视图宽高会对调，也要重新适配，否则画面仍按旋转前的框显示
                val parent = mirrorSurfaceView.parent as? View
                val parentW = parent?.width ?: 0
                val parentH = parent?.height ?: 0
                // 只有真正适配成功才记下尺寸：上一会话残留的尺寸会在布局完成前就读到，
                // 此时父视图宽高为 0 无法适配，若提前记下就不再重试，画面会一直被拉伸铺满。
                if (videoW > 0 && videoH > 0 &&
                    (videoW != lastW || videoH != lastH || parentW != lastParentW || parentH != lastParentH) &&
                    fitMirrorSurface(videoW, videoH)) {
                    lastW = videoW
                    lastH = videoH
                    lastParentW = parentW
                    lastParentH = parentH
                    applyRotation()
                }
                delay(300)
            }
        }
    }

    /** 按视频比例缩放镜像 Surface；父视图尚未完成布局时返回 false，由调用方稍后重试。 */
    private fun fitMirrorSurface(videoW: Int, videoH: Int): Boolean {
        val parent = mirrorSurfaceView.parent as? View ?: return false
        val parentW = parent.width
        val parentH = parent.height
        if (parentW <= 0 || parentH <= 0) return false

        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val parentAspect = parentW.toFloat() / parentH.toFloat()
        val (targetW, targetH) = if (videoAspect > parentAspect) {
            parentW to (parentW / videoAspect).toInt()
        } else {
            (parentH * videoAspect).toInt() to parentH
        }

        mirrorSurfaceView.layoutParams = mirrorSurfaceView.layoutParams.apply {
            width = targetW.coerceAtLeast(1)
            height = targetH.coerceAtLeast(1)
        }
        Timber.i("AirPlay mirror aspect-fit: video=${videoW}x$videoH view=${targetW}x$targetH parent=${parentW}x$parentH")
        return true
    }

    /**
     * Miracast 显示。RTP 接收、TS 解复用和解码都由
     * [top.jast.miracastreceiver.miracast.WfdServer] 那条链路完成，这里只负责把镜像
     * Surface 交出去 —— 和 AirPlay 镜像完全同一套机制。
     *
     * 刻意不经过 ExoPlayer：播放器的缓冲和时钟同步会引入秒级延迟（实测超过 10 秒），
     * 而第二屏幕这种用途要的是「收到即解码、解完即送显」。
     */
    private fun startMiracastPlayback(rtpPort: Int, sessionId: String?) {
        Timber.i("Starting Miracast display: rtpPort=$rtpPort session=$sessionId")
        isMiracastSession = true
        isAirPlayMirrorSession = false
        streamInfoTracker.reset()
        screenOnSessionActive = true
        updateScreenOn()
        stopImageSlideShow()

        player?.clearVideoSurface()
        player?.pause()
        playerView.player = null
        playerView.visibility = View.GONE
        imageView.visibility = View.GONE
        mirrorSurfaceView.visibility = View.VISIBLE
        tvTitle.text = getString(R.string.title_windows_display)
        tvStatus.text = getString(R.string.status_receiving_windows)
        tvError.visibility = View.GONE
        updateBufferingState(false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        publishMirrorSurface()
        applyRotation()
        showRotateButton(focus = false)
    }

    private fun playMedia(uri: String) {
        Timber.i("Playing media: $uri")
        lastCastFinalized = false
        resetThumbnailCache()
        isMiracastSession = false
        isAirPlayMirrorSession = false
        screenOnSessionActive = true
        streamInfoTracker.reset()
        stopImageSlideShow()
        imageView.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        hideRotateButton()
        applyRotation()

        try {
            tvError.visibility = View.GONE
            updateBufferingState(true)

            // 根据 URI 判断媒体类型
            val mediaItem = createMediaItem(uri)

            val items = playlist.mapIndexedNotNull { index, itemUri ->
                if (!isImageUri(itemUri)) {
                    createMediaItem(itemUri).also { if (index == currentIndex) mediaUri = itemUri }
                } else null
            }
            if (playlist.size > 1 && items.isNotEmpty()) {
                val videoIndex = playlist.take(currentIndex + 1).count { !isImageUri(it) } - 1
                player?.setMediaItems(items, videoIndex.coerceAtLeast(0), 0L)
            } else {
                player?.setMediaItem(mediaItem)
            }
            player?.prepare()
            if (castToken != null) {
                player?.seekTo(intent.getLongExtra(CastPlayerBridge.POSITION, 0))
                player?.volume = intent.getFloatExtra(CastPlayerBridge.VOLUME, 1f).coerceIn(0f, 1f)
                player?.playWhenReady = intent.getBooleanExtra(CastPlayerBridge.AUTOPLAY, true)
                reportCastState()
            } else {
                if (pendingStartPositionMs > 0) {
                    player?.seekTo(pendingStartPositionMs)
                    pendingStartPositionMs = 0L
                }
                player?.play()
            }
            updateScreenOn()
        } catch (e: Exception) {
            screenOnSessionActive = false
            updateScreenOn()
            castIdleReason = "ERROR"
            reportCastState("IDLE")
            Timber.e(e, "Error playing media")
            showPlaybackError(e.message)
            tvError.visibility = View.VISIBLE
            updateBufferingState(false)
        }
    }

    private fun showPlaybackError(message: String?) {
        tvStatus.text = getString(R.string.status_playback_error)
        tvError.text = getString(R.string.error_playback_detail, message ?: getString(R.string.error_unknown))
    }

    /** “Source error” 这类顶层文案不包含原因，展示错误码与最底层异常信息便于定位。 */
    private fun describePlaybackError(error: PlaybackException): String {
        val causeMessage = generateSequence(error.cause) { it.cause }
            .mapNotNull { it.message }
            .firstOrNull { it.isNotBlank() }
        return if (causeMessage.isNullOrBlank()) error.errorCodeName
        else "${error.errorCodeName}: $causeMessage"
    }

    private fun createMediaItem(uri: String): MediaItem {
        castToken?.let { token ->
            return MediaItem.Builder().setMediaId(token).setUri(uri)
                .setMimeType(intent.getStringExtra(CastPlayerBridge.MIME)).build()
        }
        // 检测 HLS 流
        val isHls = uri.contains(".m3u8") || uri.contains("/playlist/m3u8")

        return if (isHls) {
            // HLS 流：明确指定 MIME 类型
            MediaItem.Builder()
                .setUri(uri)
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build()
        } else {
            // 其他格式：让 ExoPlayer 自动检测
            MediaItem.fromUri(uri)
        }
    }

    private fun showImage(uri: String) {
        Timber.i("Showing image: $uri")
        isMiracastSession = false
        isAirPlayMirrorSession = false
        screenOnSessionActive = true
        player?.pause()
        playerView.visibility = View.GONE
        imageView.visibility = View.VISIBLE
        updateScreenOn()
        tvError.visibility = View.GONE
        tvStatus.text = getString(R.string.status_showing_image)
        updateBufferingState(true)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
        applyRotation()
        showRotateButton(focus = false)

        lifecycleScope.launch {
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    if (uri.startsWith("http://") || uri.startsWith("https://")) {
                        URL(uri).openStream().use { BitmapFactory.decodeStream(it) }
                    } else {
                        contentResolver.openInputStream(Uri.parse(uri))?.use { BitmapFactory.decodeStream(it) }
                    }
                }
                updateBufferingState(false)
                if (bitmap != null) {
                    imageView.setImageBitmap(bitmap)
                    adaptOrientationToImage(bitmap.width, bitmap.height)
                    imageView.post { applyRotation() }
                    startImageSlideShow()
                } else {
                    throw IllegalArgumentException(getString(R.string.error_image_decode))
                }
            } catch (e: Exception) {
                screenOnSessionActive = false
                updateScreenOn()
                Timber.e(e, "Error showing image")
                updateBufferingState(false)
                tvStatus.text = getString(R.string.status_image_error)
                tvError.text = getString(R.string.error_image_detail, e.message ?: getString(R.string.error_unknown))
                tvError.visibility = View.VISIBLE
            }
        }
    }

    private fun startImageSlideShow() {
        if (playlist.count { isImageUri(it) } <= 1) return
        slideJob?.cancel()
        slideJob = lifecycleScope.launch {
            while (isActive && isCurrentImage()) {
                delay(IMAGE_SLIDE_INTERVAL_MS)
                playNextOrFinish(loopImages = true)
            }
        }
    }

    private fun stopImageSlideShow() {
        slideJob?.cancel()
        slideJob = null
        if (isCurrentImage()) tvStatus.text = getString(R.string.status_slideshow_paused)
    }

    private fun playNextOrFinish(loopImages: Boolean = false) {
        if (playlist.isEmpty()) return
        if (currentIndex < playlist.lastIndex) {
            currentIndex++
            playCurrent()
        } else if (loopImages) {
            currentIndex = 0
            playCurrent()
        } else {
            updateBufferingState(false)
            reportPlaybackStopped()
        }
    }

    private fun isCurrentImage(): Boolean = mediaUri?.let { isImageUri(it) } == true

    private fun isImageUri(uri: String): Boolean {
        val clean = uri.substringBefore('?').lowercase()
        return clean.endsWith(".jpg") || clean.endsWith(".jpeg") || clean.endsWith(".png") ||
            clean.endsWith(".gif") || clean.endsWith(".webp") || clean.endsWith(".bmp") ||
            clean.startsWith("content://") && clean.contains("image")
    }

    private fun updateBufferingState(isBuffering: Boolean) {
        progressBar.visibility = if (isBuffering) View.VISIBLE else View.GONE
        bufferingIndicator.visibility = if (isBuffering) View.VISIBLE else View.GONE
        if (isBuffering) startLoadingSpeedUpdates() else stopLoadingSpeedUpdates()
    }

    /**
     * 加载圆圈显示期间，每 [LOADING_SPEED_INTERVAL_MS] 采样一次 ExoPlayer 的累计下载
     * 字节数并差分出真实加载速率，显示在圆圈正下方；没有可统计的下载时显示 0 KB/s。
     */
    private fun startLoadingSpeedUpdates() {
        loadingSpeedTracker.reset()
        // 首次采样完成前保持隐藏，避免刚进入加载就先闪一下 0 KB/s
        tvLoadingSpeed.visibility = View.GONE
        loadingSpeedJob?.cancel()
        loadingSpeedJob = lifecycleScope.launch {
            while (isActive) {
                delay(LOADING_SPEED_INTERVAL_MS)
                val sample = loadingSpeedTracker.sample(loadedBytesTotal, 0L)
                // 复用信息面板的格式化：≥1 MiB/s 用 MB/s 一位小数，否则 KB/s 整数；
                // 速度为 0 时 formatSpeed 会返回占位符，这里固定显示 0 KB/s。
                tvLoadingSpeed.text = if (sample.bytesPerSec > 0) {
                    StreamInfoTracker.formatSpeed(sample.bytesPerSec)
                } else {
                    "0 KB/s"
                }
                tvLoadingSpeed.visibility = View.VISIBLE
            }
        }
    }

    /** 圆圈消失时同步隐藏加载速度，不残留文字。 */
    private fun stopLoadingSpeedUpdates() {
        loadingSpeedJob?.cancel()
        loadingSpeedJob = null
        tvLoadingSpeed.visibility = View.GONE
    }

    // ─── 视频流信息面板 ────────────────────────────────────────────────────
    /** 切换信息面板。镜像/Miracast 没有控制条，只能靠遥控 INFO / MENU 键触发。 */
    private fun toggleStreamInfo() {
        if (isStreamInfoVisible) hideStreamInfo() else showStreamInfo()
    }

    private fun showStreamInfo() {
        isStreamInfoVisible = true
        streamInfoTracker.reset()
        tvStreamInfo.text = buildStreamInfoText()
        tvStreamInfo.visibility = View.VISIBLE
        streamInfoJob?.cancel()
        streamInfoJob = lifecycleScope.launch {
            while (isActive) {
                delay(1000)
                tvStreamInfo.text = buildStreamInfoText()
            }
        }
    }

    private fun hideStreamInfo() {
        isStreamInfoVisible = false
        streamInfoJob?.cancel()
        streamInfoJob = null
        tvStreamInfo.visibility = View.GONE
    }

    private fun buildStreamInfoText(): String = when {
        isAirPlayMirrorSession -> buildAirPlayStreamInfo()
        isMiracastSession -> buildMiracastStreamInfo()
        else -> buildExoPlayerStreamInfo()
    }

    /** DLNA / 普通网络播放：分辨率、帧率、码率取自当前视频轨，网速取带宽估计。 */
    private fun buildExoPlayerStreamInfo(): String {
        val currentPlayer = player
        val format = currentPlayer?.videoFormat
        val videoSize = currentPlayer?.videoSize
        val bitrateBps = listOfNotNull(format?.bitrate, format?.averageBitrate, format?.peakBitrate)
            .firstOrNull { it != Format.NO_VALUE }?.toLong() ?: 0L
        return streamInfoLines(
            resolution = StreamInfoTracker.formatResolution(videoSize?.width ?: 0, videoSize?.height ?: 0),
            codec = StreamInfoTracker.formatCodec(format?.sampleMimeType),
            fps = StreamInfoTracker.formatFps(format?.frameRate ?: 0f),
            bitrate = StreamInfoTracker.formatBitrate(bitrateBps),
            speed = StreamInfoTracker.formatSpeed(bandwidthEstimateBps / 8)
        )
    }

    /** AirPlay 镜像：码率只算视频流，网速把音频流字节也算进去。 */
    private fun buildAirPlayStreamInfo(): String {
        val videoBytes = StreamStats.videoBytesTotal
        val totalBytes = videoBytes + StreamStats.audioBytesTotal
        val sample = streamInfoTracker.sample(totalBytes, StreamStats.videoFramesTotal)
        // 视频码率 = 总码率中扣掉音频部分，按本次采样的视频/总字节比例折算
        val videoShare = if (totalBytes > 0) videoBytes.toDouble() / totalBytes else 1.0
        return streamInfoLines(
            resolution = StreamInfoTracker.formatResolution(StreamStats.videoWidth, StreamStats.videoHeight),
            codec = StreamInfoTracker.formatCodec(StreamStats.videoCodec),
            fps = StreamInfoTracker.formatFps(sample.fps.toFloat()),
            bitrate = StreamInfoTracker.formatBitrate((sample.bitrateBps * videoShare).toLong()),
            speed = StreamInfoTracker.formatSpeed(sample.bytesPerSec)
        )
    }

    /**
     * Miracast：不经过 ExoPlayer，所以分辨率取解码器上报的值（[StreamStats]，由
     * VideoDecoder 写入），码率和网速取 [RtpReceiver] 的累计字节数。
     * 帧率暂不统计 —— 解码路径上没有帧计数器。
     */
    private fun buildMiracastStreamInfo(): String {
        val sample = streamInfoTracker.sample(RtpReceiver.active?.bytesReceived ?: 0L, 0L)
        return streamInfoLines(
            resolution = StreamInfoTracker.formatResolution(StreamStats.videoWidth, StreamStats.videoHeight),
            codec = StreamInfoTracker.formatCodec("video/avc"),
            fps = StreamInfoTracker.formatFps(0f),
            bitrate = StreamInfoTracker.formatBitrate(sample.bitrateBps),
            speed = StreamInfoTracker.formatSpeed(sample.bytesPerSec)
        )
    }

    private fun streamInfoLines(
        resolution: String,
        codec: String,
        fps: String,
        bitrate: String,
        speed: String
    ): String {
        val (displayW, displayH) = currentDisplaySize()
        val rows = listOf(
            getString(R.string.info_source_resolution) to resolution,
            getString(R.string.info_display_resolution) to StreamInfoTracker.formatResolution(displayW, displayH),
            getString(R.string.info_codec) to codec,
            getString(R.string.info_frame_rate) to fps,
            getString(R.string.info_bitrate) to bitrate,
            getString(R.string.info_network_speed) to speed
        )
        // 各语言标签长短差别很大（英文、俄文远比中文长），按最长标签对齐值列
        val columns = rows.maxOf { StreamInfoTracker.labelWidth(it.first) } + 2
        return rows.joinToString("\n", prefix = getString(R.string.info_title) + "\n") { (label, value) ->
            StreamInfoTracker.padLabel(label, columns) + value
        }
    }

    /**
     * 画面实际渲染到屏幕上的像素尺寸。
     * PlayerView 会按比例把内容框缩到片源宽高比，所以这里拿到的是去掉黑边后的真实显示尺寸；
     * 镜像模式则读 [fitMirrorSurface] 调整过的镜像 Surface。视图还没测量时退回屏幕分辨率。
     */
    private fun currentDisplaySize(): Pair<Int, Int> {
        val renderView = if (isAirPlayMirrorSession) mirrorSurfaceView else playerView.videoSurfaceView
        val width = renderView?.width ?: 0
        val height = renderView?.height ?: 0
        if (width > 0 && height > 0) return width to height
        val metrics = resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun showQualityDialog() {
        val labels = arrayOf(
            getString(R.string.quality_auto),
            getString(R.string.quality_480),
            getString(R.string.quality_720),
            getString(R.string.quality_1080),
            getString(R.string.quality_original)
        )
        val heights = intArrayOf(QUALITY_AUTO, 480, 720, 1080, Int.MAX_VALUE)
        val checked = heights.indexOf(qualityHeight).takeIf { it >= 0 } ?: 0
        isDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle(R.string.quality_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                qualityHeight = heights[which]
                applyQuality(qualityHeight)
                dialog.dismiss()
            }
            .setOnDismissListener { isDialogShowing = false }
            .show()
    }

    private fun applyQuality(height: Int) {
        val builder = trackSelector?.buildUponParameters() ?: return
        when (height) {
            QUALITY_AUTO -> builder.clearVideoSizeConstraints()
            Int.MAX_VALUE -> builder.setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
            else -> builder.setMaxVideoSize(Int.MAX_VALUE, height)
        }
        trackSelector?.setParameters(builder)
        tvStatus.text = getString(
            R.string.status_quality,
            if (height == QUALITY_AUTO) getString(R.string.quality_auto) else "${height}p"
        )
    }

    private fun showSpeedDialog() {
        val labels = arrayOf("0.5x", "0.75x", "1.0x", "1.25x", "1.5x", "2.0x")
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        isDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle(R.string.speed_title)
            .setItems(labels) { _, which ->
                player?.setPlaybackSpeed(speeds[which])
                currentSpeed = speeds[which]
                tvStatus.text = getString(R.string.status_speed, labels[which])
            }
            .setOnDismissListener { isDialogShowing = false }
            .show()
    }

    private fun adaptOrientationToVideo() {
        // TV 端固定横屏显示，竖屏视频由播放器按比例居中渲染。
        // 不再根据视频宽高切换 Activity 方向，避免 Surface 重建导致竖屏投屏反复缓冲/黑屏。
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private fun adaptOrientationToImage(width: Int, height: Int) {
        requestedOrientation = if (width >= height) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }

    /**
     * 手动把画面顺时针转 90°。每次都朝同一方向转，转满一圈回到 0°。
     * 只旋转画面内容、不改屏幕方向，所以电视（忽略方向请求）上也有效。
     */
    private fun rotateClockwise() {
        manualRotationDegrees = (manualRotationDegrees + 90) % 360
        Timber.i("Manual rotation offset -> $manualRotationDegrees°")
        applyRotation()
    }

    /** 按当前模式把 [rotationDegrees] 应用到画面上；尺寸变化时也会被反复调用，要保证幂等。 */
    private fun applyRotation() {
        autoRotateToFit = top.jast.miracastreceiver.util.AppSettings.isAutoRotateToFit(this)
        if (autoRotateToFit && (isMirrorSession() || !isCurrentImage())) {
            val content = findViewById<View>(android.R.id.content)
            val size = player?.videoSize
            val w = if (isMirrorSession()) StreamStats.videoWidth.toFloat() * activeMirrorCrop().width()
                else (size?.width ?: 0) * (size?.pixelWidthHeightRatio ?: 1f)
            val h = if (isMirrorSession()) StreamStats.videoHeight * activeMirrorCrop().height() else (size?.height ?: 0).toFloat()
            if (w > 0 && h > 0 && content.width > 0 && content.height > 0) {
                val targetRotation = if ((w > h) != (content.width > content.height)) 90 else 0
                if (autoRotationDegrees != targetRotation) {
                    Timber.i("Auto rotation: video=${w}x$h screen=${content.width}x${content.height} -> $targetRotation")
                    autoRotationDegrees = targetRotation
                }
            }
        } else {
            autoRotationDegrees = 0
        }
        rotationDegrees = (autoRotationDegrees + manualRotationDegrees) % 360
        if (isAirPlayMirrorSession && top.jast.miracastreceiver.util.AppSettings.setAirPlayRotation(
                this, manualRotationDegrees, rotationDegrees)) {
            Toast.makeText(this, R.string.airplay_resolution_reconnect, Toast.LENGTH_LONG).show()
        }
        if (isMiracastSession && top.jast.miracastreceiver.util.AppSettings.setMiracastRotation(
                this, manualRotationDegrees, rotationDegrees)) {
            Toast.makeText(this, R.string.miracast_resolution_reconnect, Toast.LENGTH_LONG).show()
        }
        when {
            isMirrorSession() -> applyMirrorRotation()
            isCurrentImage() -> applyImageRotation()
            else -> applyExoRotation()
        }
        // 离开的模式恢复原状，避免残留的变换带到下一个模式
        if (!isMirrorSession()) setMirrorRotateLayerVisible(false)
        if (!isCurrentImage() || isMirrorSession()) resetImageRotation()
    }

    private fun applyMirrorRotation() {
        val needsTexture = rotationDegrees != 0 || activeMirrorCrop().width() < 0.99f
        setMirrorRotateLayerVisible(needsTexture)
        if (needsTexture) {
            setTextureRotation(mirrorRotateTexture, StreamStats.videoWidth, StreamStats.videoHeight)
        }
    }

    private fun setMirrorRotateLayerVisible(visible: Boolean) {
        val target = if (visible) View.VISIBLE else View.GONE
        if (mirrorRotateLayer.visibility != target) mirrorRotateLayer.visibility = target
        updateMirrorSurfaceTarget()
    }

    /**
     * 选出解码器该往哪块 Surface 送帧：旋转时用 TextureView（可以做变换），
     * 0° 时用 SurfaceView（走硬件视频层，电视上 4K 也不卡）。解码器检测到 Surface
     * 变化会原地切换输出（见 VideoDecoder.switchOutputSurface）。
     */
    private fun updateMirrorSurfaceTarget() {
        if (surfacePublisherStopped || isFinishing) return
        // TextureView 第一次显示时 SurfaceTexture 要等一帧绘制才就绪。这段时间继续用 SurfaceView，
        // 千万不能发布 null：解码器会当成 Surface 丢失而重建，重建后要等 iPhone 的下一个关键帧，
        // 静止画面下可能一直黑屏。就绪后再原地切过去。
        val useTexture = isMirrorSession() && (rotationDegrees != 0 || activeMirrorCrop().width() < 0.99f) && mirrorTextureSurface != null
        val source = when {
            isAirPlayMirrorSession -> MirrorSurfaceSource.AIRPLAY
            isMiracastSession -> MirrorSurfaceSource.MIRACAST
            else -> null
        }
        val target = if (source == null) null else if (useTexture) mirrorTextureSurface else mirrorHolderSurface
        if (target !== mirrorSurface) {
            Timber.i("Mirror render target -> ${if (useTexture) "TextureView" else "SurfaceView"} (${if (target == null) "not ready" else "ready"})")
        }
        updatePublishedMirrorSurface(mirrorSurfaceToken, target, source)
    }

    private fun applyExoRotation() {
        val currentPlayer = player ?: return
        // overlay 位于 PlayerView 的内容框内。旋转时先让内容框占满屏幕，
        // 否则竖屏片源会先被缩成窄条，旋转后再次缩放，画面始终很小。
        val resizeMode = if (rotationDegrees == 0) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
        if (playerView.resizeMode != resizeMode) playerView.resizeMode = resizeMode
        if (rotationDegrees == 0) {
            if (exoRotateLayer?.visibility == View.VISIBLE) {
                exoRotateLayer?.visibility = View.GONE
                exoRotateTexture?.let { currentPlayer.clearVideoTextureView(it) }
                (playerView.videoSurfaceView as? SurfaceView)?.let { currentPlayer.setVideoSurfaceView(it) }
            }
            return
        }
        val texture = exoRotateTexture ?: createExoRotateLayer() ?: return
        if (exoRotateLayer?.visibility != View.VISIBLE) {
            exoRotateLayer?.visibility = View.VISIBLE
            currentPlayer.setVideoTextureView(texture)
        }
        val size = currentPlayer.videoSize
        setTextureRotation(texture, (size.width * size.pixelWidthHeightRatio).toInt(), size.height)
    }

    /** 在 PlayerView 的 overlay 层（视频之上、控制条之下）放一块黑底 TextureView 承接旋转后的画面。 */
    private fun createExoRotateLayer(): TextureView? {
        val overlay = playerView.overlayFrameLayout ?: return null
        val texture = TextureView(this)
        val layer = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            visibility = View.GONE
            addView(texture, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        // 尺寸变化（转屏、首次布局）后重新算变换
        texture.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (rotationDegrees != 0) applyRotation() }
        overlay.addView(layer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        exoRotateLayer = layer
        exoRotateTexture = texture
        return texture
    }

    /**
     * TextureView 默认把画面拉伸铺满整个视图。这里先还原成视频本身的宽高、绕中心旋转，
     * 再按旋转后的宽高等比缩放到能完整放进视图，效果等同 fitCenter + 旋转。
     */
    private fun setTextureRotation(texture: TextureView, videoW: Int, videoH: Int) {
        val viewW = texture.width.toFloat()
        val viewH = texture.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return
        val w = if (videoW > 0) videoW.toFloat() else viewW
        val h = if (videoH > 0) videoH.toFloat() else viewH
        val crop = if (texture === mirrorRotateTexture) activeMirrorCrop() else RectF(0f, 0f, 1f, 1f)
        applyVideoTextureTransform(texture, videoW, videoH, rotationDegrees,
            VideoContent(crop.left, crop.top, crop.right, crop.bottom))
    }

    /** 图片直接转 ImageView；转 90°/270° 时按旋转后的宽高重新等比缩放，保证完整显示。 */
    private fun applyImageRotation() {
        val drawable = imageView.drawable
        val viewW = imageView.width.toFloat()
        val viewH = imageView.height.toFloat()
        var scale = 1f
        if (drawable != null && viewW > 0f && viewH > 0f && rotationDegrees % 180 != 0) {
            val iw = drawable.intrinsicWidth.toFloat()
            val ih = drawable.intrinsicHeight.toFloat()
            if (iw > 0f && ih > 0f) {
                val fitNormal = minOf(viewW / iw, viewH / ih)
                val fitRotated = minOf(viewW / ih, viewH / iw)
                scale = fitRotated / fitNormal
            }
        }
        imageView.rotation = rotationDegrees.toFloat()
        imageView.scaleX = scale
        imageView.scaleY = scale
    }

    private fun resetImageRotation() {
        if (imageView.rotation != 0f || imageView.scaleX != 1f) {
            imageView.rotation = 0f
            imageView.scaleX = 1f
            imageView.scaleY = 1f
        }
    }

    private fun isMirrorSession() = isAirPlayMirrorSession || isMiracastSession

    private fun activeMirrorCrop(): RectF =
        if (isMiracastSession && (autoRotateToFit || manualRotationDegrees != 0)) miracastContent else RectF(0f, 0f, 1f, 1f)

    /** 只分析 Miracast 原始解码帧，避免把旋转后的显示结果再次当作输入。 */
    private fun sampleMiracastContent() {
        if (Build.VERSION.SDK_INT < 24 || !isMiracastSession ||
            (!top.jast.miracastreceiver.util.AppSettings.isAutoRotateToFit(this) && manualRotationDegrees == 0) || cropCopyPending) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCropSampleAt < 1000) return
        val surface = mirrorSurface?.takeIf { it.isValid } ?: return
        lastCropSampleAt = now
        val session = cropSession
        val bitmap = Bitmap.createBitmap(192, 108, Bitmap.Config.ARGB_8888)
        cropCopyPending = true
        try {
            PixelCopy.request(surface, bitmap, { result ->
                cropCopyPending = false
                try {
                    if (result == PixelCopy.SUCCESS && session == cropSession && !isDestroyed && isMiracastSession) {
                        detectMiracastContent(bitmap)
                    }
                } finally { bitmap.recycle() }
            }, Handler(Looper.getMainLooper()))
        } catch (_: IllegalArgumentException) {
            cropCopyPending = false
            bitmap.recycle()
        }
    }

    private fun detectMiracastContent(bitmap: Bitmap) {
        fun darkColumn(x: Int): Boolean {
            var lit = 0
            for (y in 0 until bitmap.height) {
                val pixel = bitmap.getPixel(x, y)
                if (maxOf((pixel shr 16) and 255, (pixel shr 8) and 255, pixel and 255) > 24) lit++
            }
            return lit <= 1
        }
        var left = 0
        var right = bitmap.width - 1
        while (left < right && darkColumn(left)) left++
        while (right > left && darkColumn(right)) right--
        val width = right - left + 1
        // 全黑、极窄内容和不对称暗区不参与判断，保留上一次可靠结果。
        if (width < bitmap.width / 5 || kotlin.math.abs(left - (bitmap.width - 1 - right)) > 6) {
            cropCandidate = null
            cropConfirmations = 0
            return
        }
        // 留出两列保护边界，只处理两侧都存在的明显黑边。
        val candidate = if (left >= 6 && bitmap.width - 1 - right >= 6)
            RectF((left - 2f) / bitmap.width, 0f, (right + 3f) / bitmap.width, 1f)
            else RectF(0f, 0f, 1f, 1f)
        val old = cropCandidate
        cropConfirmations = if (old != null && kotlin.math.abs(old.left - candidate.left) < 0.02f &&
            kotlin.math.abs(old.right - candidate.right) < 0.02f) cropConfirmations + 1 else 1
        cropCandidate = candidate
        if (cropConfirmations >= 3 && (kotlin.math.abs(miracastContent.left - candidate.left) > 0.02f ||
                kotlin.math.abs(miracastContent.right - candidate.right) > 0.02f)) {
            miracastContent = candidate
            Timber.i("Miracast content detected: $candidate")
            applyRotation()
        }
    }


    /** Miracast 镜像和图片没有控制条，用浮动按钮旋转；AirPlay 镜像由发送端控制方向，不显示。 */
    private fun usesRotateOverlay() = isMiracastSession || isCurrentImage()

    /** 呼出浮动旋转按钮，几秒无操作后自动隐藏。[focus] 为 true 时让遥控器焦点落在按钮上，按 OK 即可旋转。 */
    private fun showRotateButton(focus: Boolean) {
        if (!usesRotateOverlay()) return
        btnRotateOverlay.visibility = View.VISIBLE
        if (focus) btnRotateOverlay.requestFocus()
        rotateButtonHideJob?.cancel()
        rotateButtonHideJob = lifecycleScope.launch {
            delay(ROTATE_BUTTON_HIDE_DELAY_MS)
            btnRotateOverlay.visibility = View.GONE
        }
    }

    private fun hideRotateButton() {
        rotateButtonHideJob?.cancel()
        btnRotateOverlay.visibility = View.GONE
    }

    // 镜像/图片模式没有控制条，点一下屏幕任意位置呼出旋转按钮
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) showRotateButton(focus = false)
        return super.dispatchTouchEvent(ev)
    }

    private fun registerControlReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_REPLACED)
            addAction(ACTION_PLAY)
            addAction(CastPlayerBridge.ACTION_COMMAND)
            addAction(ACTION_PAUSE)
            addAction(ACTION_STOP)
            addAction(ACTION_SEEK)
            addAction(ACTION_SET_VOLUME)
            addAction(ACTION_SET_PLAYLIST)
            addAction(ACTION_SET_SPEED)
            addAction(ACTION_SET_QUALITY_URL)
        }
        // 同上：带 flags 的 registerReceiver 是 API 26 起才有的重载
        ContextCompat.registerReceiver(
            this, controlReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStart() {
        super.onStart()
        isPlayerVisible = true
        if (isCurrentImage()) startImageSlideShow() else {
            if (castToken == null) player?.play()
            startProgressUpdates()
        }
        if (isStreamInfoVisible) showStreamInfo()
        updateScreenOn()
        maybeStartThumbnailPreload()
        startPlayedFrameSampling()
    }

    override fun onStop() {
        isPlayerVisible = false
        // 退到后台时收不到按键抬起事件，这里兜底清掉长按跳转加速和预览进度状态
        finishSeekRepeatAcceleration()
        cancelPreviewSeek()
        okLongPressJob?.cancel()
        updateScreenOn()
        super.onStop()
        if (isCurrentImage()) stopImageSlideShow() else player?.pause()
        stopProgressUpdates()
        // 保留 isStreamInfoVisible，回到前台时自动恢复刷新
        streamInfoJob?.cancel()
        streamInfoJob = null
        pauseThumbnailPreload()
        stopPlayedFrameSampling()
        if (!lastCastFinalized) rememberLastCast(captureArtwork = true)
        reportPlaybackPosition()
    }

    /** TV 屏保依据前台窗口的常亮标志，不能依赖解码器或 PlayerView 的 Surface。 */
    private fun updateScreenOn() {
        val current = player
        val playing = current != null && current.playerError == null && current.playWhenReady &&
            (current.playbackState == Player.STATE_BUFFERING || current.playbackState == Player.STATE_READY)
        val keepOn = isPlayerVisible && screenOnSessionActive &&
            (isMirrorSession() || isCurrentImage() || playing)
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun stopPlayback(endCastSession: Boolean = false) {
        screenOnSessionActive = false
        finishSeekRepeatAcceleration()
        // 先记录进度并抓取胶囊图片，再清空缩略图缓存
        if (!lastCastFinalized) {
            rememberLastCast(captureArtwork = true)
            lastCastFinalized = true
        }
        cancelPreviewSeek()
        resetThumbnailCache()
        stopImageSlideShow()
        stopProgressUpdates()
        mirrorAspectJob?.cancel()
        mirrorAspectJob = null
        updateScreenOn()
        player?.stop()
        reportPlaybackStopped(endCastSession)
    }

    private fun startProgressUpdates() {
        stopProgressUpdates()
        progressUpdateJob = lifecycleScope.launch {
            while (isActive) {
                delay(1000)
                reportPlaybackPosition()
            }
        }
    }

    private fun stopProgressUpdates() {
        progressUpdateJob?.cancel()
        progressUpdateJob = null
    }

    private fun reportPlaybackPosition() {
        if (castToken != null) { reportCastState(); return }
        val currentPlayer = player ?: return
        val position = currentPlayer.currentPosition
        val duration = currentPlayer.duration.takeIf { it > 0 } ?: 0L
        maybeRememberLastCast(position)

        // 发送广播以更新 DLNA renderer 状态
        val intent = Intent("top.jast.miracastreceiver.ACTION_UPDATE_POSITION").apply {
            putExtra("position", position)
            putExtra("duration", duration)
            putExtra("is_playing", currentPlayer.isPlaying)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    /**
     * 记录最后一次可续播的投屏链接与进度，供主界面「继续上次投屏」使用。
     * 镜像会话、图片和本地 URI 不参与记录。
     */
    private fun rememberLastCast(positionMs: Long? = null, captureArtwork: Boolean = false) {
        if (isMirrorSession() || isCurrentImage()) return
        val uri = mediaUri ?: return
        if (!uri.startsWith("http://") && !uri.startsWith("https://")) return
        val current = player
        val duration = current?.duration?.takeIf { it > 0 } ?: 0L
        var position = positionMs ?: current?.currentPosition ?: 0L
        if (position < 0) position = 0L
        val watchedPosition = position
        // 已经播到片尾的视为看完，下次从头开始，而不是一进去就结束
        if (duration > 0 && position >= duration - LAST_CAST_FINISH_MARGIN_MS) position = 0L
        AppSettings.saveLastCast(this, uri, mediaTitle, position)
        lastCastSavedAt = SystemClock.elapsedRealtime()
        if (captureArtwork) captureLastCastFrame(watchedPosition)
    }

    /** 真正开始播放新内容后，重建胶囊图片：优先下载元数据封面，失败则由退出截帧兜底。 */
    private fun startLastCastArtworkSession() {
        if (!artworkSessionPending) return
        artworkSessionPending = false
        val cover = pendingCoverUrl
        pendingCoverUrl = null
        LastCastArtworkStore.newSession(this)
        if (!cover.isNullOrBlank()) LastCastArtworkStore.saveCover(this, cover)
    }

    /** 没有封面时，保存退出位置附近的画面作为胶囊的圆形图片。 */
    private fun captureLastCastFrame(positionMs: Long) {
        if (isMirrorSession() || isCurrentImage()) return
        val uri = mediaUri ?: return
        if (!uri.startsWith("http://") && !uri.startsWith("https://")) return
        if (LastCastArtworkStore.hasCover(this)) return
        if (abs(positionMs - lastArtworkCapturePositionMs) < 2_000L) return
        lastArtworkCapturePositionMs = positionMs
        // 预加载缓存里通常已有位置附近的帧，可直接落盘，省去退出时再联网取帧
        val cached = findNearestThumbnail(positionMs)?.value
        // 自适应流没有现成缩略图时不能用系统取帧器去解析清单
        if (cached == null && isAdaptivePreviewMedia(uri)) return
        LastCastArtworkStore.saveFrame(this, uri, positionMs, cached)
    }

    private fun maybeRememberLastCast(positionMs: Long) {
        if (mediaUri == null || isMirrorSession() || isCurrentImage()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCastSavedAt < LAST_CAST_SAVE_INTERVAL_MS) return
        if (player?.isPlaying != true) return
        rememberLastCast(positionMs)
    }

    /**
     * TV 端本地退出/播放结束时通知 DLNA 渲染器状态归零，
     * 否则 Emby 会一直认为该设备处于播放中，无法取消投屏或切换到新文件。
     */
    private fun reportPlaybackStopped(endCastSession: Boolean = false) {
        if (castToken != null) {
            reportCastState("IDLE", castIdleReason ?: "CANCELLED", endSession = endCastSession)
            return
        }
        val intent = Intent(ACTION_PLAYBACK_STOPPED).apply {
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun reportCastState(forcedState: String? = null, reason: String? = null, endSession: Boolean = false) {
        val token = castToken ?: return
        val current = player
        if (forcedState == null && current?.currentMediaItem?.mediaId != token) return
        val state = forcedState ?: when {
            current?.playerError != null -> "IDLE"
            current?.playbackState == Player.STATE_ENDED -> "IDLE"
            current?.playbackState == Player.STATE_BUFFERING -> "BUFFERING"
            current?.playbackState == Player.STATE_READY -> if (current.playWhenReady) "PLAYING" else "PAUSED"
            else -> "IDLE"
        }
        if (reason != null) castIdleReason = reason
        else if (current?.playerError != null) castIdleReason = "ERROR"
        else if (current?.playbackState == Player.STATE_ENDED) castIdleReason = "FINISHED"
        sendBroadcast(Intent(CastPlayerBridge.ACTION_STATE).setPackage(packageName).apply {
            putExtra(CastPlayerBridge.TOKEN, token)
            putExtra(CastPlayerBridge.SESSION_ENDED, endSession)
            putExtra("state", state)
            putExtra("position", current?.currentPosition?.coerceAtLeast(0) ?: 0L)
            putExtra("duration", current?.duration?.takeIf { it > 0 } ?: 0L)
            putExtra("idle_reason", if (state == "IDLE") castIdleReason else null)
            putExtra(CastPlayerBridge.VOLUME, current?.volume ?: 1f)
        })
    }

    override fun onDestroy() {
        surfacePublisherStopped = true
        screenOnSessionActive = false
        isPlayerVisible = false
        cropSession++ // 丢弃退出前尚未返回的取帧结果。
        seekAccelJob?.cancel()
        seekAccelJob = null
        stopPlayedFrameSampling()
        cancelPreviewSeek()
        resetThumbnailCache()
        super.onDestroy()
        try {
            unregisterReceiver(controlReceiver)
        } catch (e: Exception) {
            Timber.e(e, "Error unregistering receiver")
        }
        stopImageSlideShow()
        mirrorAspectJob?.cancel()
        mirrorAspectJob = null
        streamInfoJob?.cancel()
        streamInfoJob = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // RTP 接收器归 WfdServer 所有（会话结束时由它停止），这里不要碰
        updatePublishedMirrorSurface(mirrorSurfaceToken, null, null)
        mirrorTextureSurface?.release()
        mirrorTextureSurface = null
        if (!lastCastFinalized) rememberLastCast(captureArtwork = true)
        player?.release()
        player = null
        reportPlaybackStopped(endCastSession = isFinishing && !castStoppedBySender)
        Timber.i("PlayerActivity destroyed")
    }

    /**
     * 退出播放界面的统一出口。遥控器返回键和手机端「停止投屏」都走这里。
     *
     * 开关关闭时回电视桌面，但这里不能只用 finish()：设置页经常已经压在同一个任务栈底下
     * （用户先在电视上打开过 App 看 IP 或改设置），单 finish() 只是把播放页弹掉，
     * 露出来的是下面那一页，看起来就是「退出投屏又回到了这个应用」。
     * 用 finishAffinity() 把同一任务里同 affinity 的页面一起结束，任务空下来才回到桌面。
     * 实测 finishAndRemoveTask() 在部分电视固件上只关掉播放页、不动下面的页面，不可用。
     *
     * 开关打开时走另一条路：把设置页带到栈顶再结束播放页。用 CLEAR_TOP + SINGLE_TOP
     * 复用已经在栈里的实例（否则会再叠一个设置页，返回一次才退干净）。
     */
    private fun exitPlayer() {
        if (AppSettings.isReturnToAppAfterCast(this)) {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
            finish()
        } else {
            finishAffinity()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBackPressed()
    }
}
