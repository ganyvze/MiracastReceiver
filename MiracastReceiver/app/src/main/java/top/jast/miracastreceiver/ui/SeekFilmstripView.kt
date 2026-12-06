package top.jast.miracastreceiver.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

/**
 * 进度预览胶片条：中间是当前选中位置的主缩略图，两侧是相邻位置的缩略图。
 *
 * 两侧缩略图数量由屏幕宽度决定，固定为主图的 0.9 倍大小；选中位置变化时整条胶片
 * 沿时间轴滑动，移动过程中在主图与小图尺寸之间平滑缩放，效果接近云视听极光。
 * 动画期间同时保留新旧两组帧，避免长距离跳转时中间出现空洞。
 */
class SeekFilmstripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** 一帧缩略图；bitmap 为空表示尚未加载完成，绘制灰色占位图。 */
    class Frame(val positionMs: Long, val bitmap: Bitmap?)

    /** 缩略图的采样间隔，与预加载第一轮一致（10 秒）。 */
    var stepMs: Long = 10_000L

    var accentColor: Int = Color.WHITE

    private var centerWidth = 0
    private var centerHeight = 0
    private var viewportWidth = 0
    private var anchorX = 0f
    private var frames: List<Frame> = emptyList()
    private var previousFrames: List<Frame> = emptyList()
    private var animatedIndex = 0f
    private var hasCenter = false
    private var animator: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6000000.toInt() }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3B3B3B.toInt()
    }
    private val placeholderIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFF9E9E9E.toInt()
    }
    private val placeholderIconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF9E9E9E.toInt()
    }
    private val frameRect = RectF()
    private val bitmapRect = RectF()
    private val iconRect = RectF()
    private val clipPath = Path()
    private val iconPath = Path()

    fun setCenterSize(width: Int, height: Int) {
        if (centerWidth == width && centerHeight == height) return
        centerWidth = width
        centerHeight = height
        invalidate()
    }

    /** 主缩略图中心的屏幕横坐标（View 内坐标）。 */
    fun setAnchorX(x: Float) {
        if (anchorX == x) return
        anchorX = x
        invalidate()
    }

    /** 胶片条可用的屏幕宽度。View 还没显示（GONE）时拿不到 width，需要外部先告知。 */
    fun setViewportWidth(value: Int) {
        if (viewportWidth == value) return
        viewportWidth = value
        invalidate()
    }

    /**
     * 当前屏幕宽度下，主图左右两侧最多能显示的小缩略图数量。
     * 播放页据此决定需要解码/传入多少帧；数量随屏幕宽度和选中位置变化。
     */
    fun visibleSideCount(): Int {
        val availableWidth = if (viewportWidth > 0) viewportWidth else width
        if (centerWidth <= 0 || availableWidth <= 0) return FALLBACK_SIDE_COUNT
        val spacing = slotSpacing()
        if (spacing <= 0f) return FALLBACK_SIDE_COUNT
        // 主图与第一张邻图之间额外留出一段间距，向两侧逐格递增
        val extraGap = spacing * CENTER_GAP_EXTRA_RATIO
        // 以缩略图中心是否还在屏幕内为准：中心出屏说明这一张已经“到达屏幕之外”
        val left = visibleSlots(anchorX, spacing, extraGap)
        val right = visibleSlots(availableWidth - anchorX, spacing, extraGap)
        return maxOf(left, right).coerceIn(0, MAX_SIDE_SLOTS)
    }

    /** [available] 宽度内能放下几张缩略图（含主图与邻图之间的额外间距）。 */
    private fun visibleSlots(available: Float, spacing: Float, extraGap: Float): Int {
        if (available < spacing + extraGap) return 0
        return (1 + ((available - spacing - extraGap) / spacing).toInt()).coerceAtLeast(0)
    }

    /**
     * 更新当前选中位置附近的帧。
     *
     * @param targetMs 选中位置，主缩略图取离它最近的一帧
     * @param animateFrames 是否播放滑动/缩放动画；解码补帧或刷新内容时传 false
     */
    fun setFrames(targetMs: Long, newFrames: List<Frame>, animateFrames: Boolean) {
        val center = newFrames.minByOrNull { abs(it.positionMs - targetMs) } ?: return
        val targetIndex = center.positionMs.toFloat() / stepMs
        val moved = abs(targetIndex - animatedIndex) > 0.01f
        if (animateFrames && hasCenter && moved) {
            previousFrames = frames
            frames = newFrames
            startSlide(targetIndex)
        } else {
            animator?.cancel()
            animator = null
            previousFrames = emptyList()
            frames = newFrames
            animatedIndex = targetIndex
            hasCenter = true
            invalidate()
        }
    }

    fun clear() {
        animator?.cancel()
        animator = null
        frames = emptyList()
        previousFrames = emptyList()
        hasCenter = false
        invalidate()
    }

    private fun startSlide(targetIndex: Float) {
        animator?.cancel()
        val distance = abs(targetIndex - animatedIndex)
        animator = ValueAnimator.ofFloat(animatedIndex, targetIndex).apply {
            duration = (150 + 45f * distance.coerceAtMost(FAR_SLIDE_SLOTS)).toLong()
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                animatedIndex = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    previousFrames = emptyList()
                    invalidate()
                }
            })
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (centerWidth <= 0 || centerHeight <= 0) return

        // 新旧帧按位置合并，新帧优先；切换动画期间两边都要画，避免中间留空
        val merged = LinkedHashMap<Long, Frame>()
        previousFrames.forEach { merged[it.positionMs] = it }
        frames.forEach { merged[it.positionMs] = it }
        if (merged.isEmpty()) return

        val centerY = height / 2f
        val spacing = slotSpacing()

        // 离中心远的先画，中心帧最后画，形成层叠的胶片效果
        val ordered = merged.values.sortedByDescending {
            abs(it.positionMs.toFloat() / stepMs - animatedIndex)
        }
        for (frame in ordered) {
            val bitmap = frame.bitmap
            val offset = frame.positionMs.toFloat() / stepMs - animatedIndex
            val distance = abs(offset)

            val scale = scaleFor(distance)
            val halfWidth = centerWidth * scale / 2f
            val halfHeight = centerHeight * scale / 2f
            val centerX = anchorX + slotPosition(offset, spacing)
            frameRect.set(
                centerX - halfWidth,
                centerY - halfHeight,
                centerX + halfWidth,
                centerY + halfHeight
            )
            // 已经完全滑出屏幕的帧不再绘制（画布本身也会裁掉超出部分）
            if (frameRect.right <= 0f || frameRect.left >= width) continue
            val radius = dp(12f) * scale

            if (bitmap == null) {
                // 尚未加载完成：灰色底 + “图片”标志占位，加载完成后原地替换
                canvas.drawRoundRect(frameRect, radius, radius, placeholderPaint)
                drawPlaceholderIcon(canvas, frameRect, scale)
            } else {
                fillPaint.alpha = 0xE6
                canvas.drawRoundRect(frameRect, radius, radius, fillPaint)

                canvas.save()
                clipPath.reset()
                clipPath.addRoundRect(frameRect, radius, radius, Path.Direction.CW)
                canvas.clipPath(clipPath)
                // 竖屏片源的缩略图比框窄，按 fitCenter 居中显示，避免被拉伸变形
                val bitmapScale = minOf(
                    frameRect.width() / bitmap.width.coerceAtLeast(1),
                    frameRect.height() / bitmap.height.coerceAtLeast(1)
                )
                val bitmapWidth = bitmap.width * bitmapScale
                val bitmapHeight = bitmap.height * bitmapScale
                bitmapRect.set(
                    centerX - bitmapWidth / 2f,
                    centerY - bitmapHeight / 2f,
                    centerX + bitmapWidth / 2f,
                    centerY + bitmapHeight / 2f
                )
                bitmapPaint.alpha = 255
                canvas.drawBitmap(bitmap, null, bitmapRect, bitmapPaint)
                canvas.restore()
            }

            // 主图用主题色描边，两侧小图用白色细边
            strokePaint.strokeWidth = if (distance < 0.5f) dp(2f) else dp(1f)
            strokePaint.color = if (distance < 0.5f) accentColor else 0x55FFFFFF
            canvas.drawRoundRect(frameRect, radius, radius, strokePaint)
        }
    }

    /** 在占位框中央画一个“图片”标志：相框轮廓 + 太阳 + 山峦。 */
    private fun drawPlaceholderIcon(canvas: Canvas, rect: RectF, scale: Float) {
        val iconWidth = minOf(rect.width(), rect.height()) * PLACEHOLDER_ICON_RATIO
        if (iconWidth <= 0f) return
        val iconHeight = iconWidth * 0.78f
        val left = rect.centerX() - iconWidth / 2f
        val top = rect.centerY() - iconHeight / 2f
        iconRect.set(left, top, left + iconWidth, top + iconHeight)

        placeholderIconPaint.strokeWidth = dp(1.5f) * scale.coerceAtLeast(0.6f)
        canvas.drawRoundRect(iconRect, dp(3f), dp(3f), placeholderIconPaint)

        // 太阳
        canvas.drawCircle(
            left + iconWidth * 0.27f,
            top + iconHeight * 0.27f,
            iconWidth * 0.07f,
            placeholderIconFillPaint
        )
        // 前后两座山
        iconPath.reset()
        iconPath.moveTo(left + iconWidth * 0.1f, top + iconHeight * 0.84f)
        iconPath.lineTo(left + iconWidth * 0.38f, top + iconHeight * 0.44f)
        iconPath.lineTo(left + iconWidth * 0.6f, top + iconHeight * 0.84f)
        iconPath.close()
        canvas.drawPath(iconPath, placeholderIconFillPaint)
        iconPath.reset()
        iconPath.moveTo(left + iconWidth * 0.46f, top + iconHeight * 0.84f)
        iconPath.lineTo(left + iconWidth * 0.68f, top + iconHeight * 0.5f)
        iconPath.lineTo(left + iconWidth * 0.9f, top + iconHeight * 0.84f)
        iconPath.close()
        canvas.drawPath(iconPath, placeholderIconFillPaint)
    }

    /** 中心 1.0，两侧固定为主图的 [SIDE_SCALE]；移动过程中在这两个尺寸间平滑过渡。 */
    private fun scaleFor(distance: Float): Float = when {
        distance >= 1f -> SIDE_SCALE
        else -> 1f - (1f - SIDE_SCALE) * distance
    }

    private fun slotSpacing(): Float = centerWidth * SLOT_SPACING_RATIO

    /**
     * 槽位中心相对主图中心的水平偏移。
     * 在离主图最近的这一格额外拉开 [CENTER_GAP_EXTRA_RATIO] 的间距，
     * 动画过程中随距离平滑增加，不会在滑动时跳变。
     */
    private fun slotPosition(offset: Float, spacing: Float): Float {
        val extraGap = spacing * CENTER_GAP_EXTRA_RATIO
        val sign = if (offset < 0f) -1f else 1f
        return offset * spacing + sign * abs(offset).coerceAtMost(1f) * extraGap
    }

    private fun dp(value: Float): Float = value * density

    private companion object {
        /** 相邻帧中心距与主图宽度之比，略小于 1 让胶片有少量层叠并留出间距。 */
        const val SLOT_SPACING_RATIO = 0.86f

        /** 主图与左右第一张邻图之间额外增加的间距（相对基础间距）。 */
        const val CENTER_GAP_EXTRA_RATIO = 0.14f

        /** 两侧小缩略图固定为主图大小的 0.8 倍。 */
        const val SIDE_SCALE = 0.8f

        /** 占位图“图片”标志的宽度相对缩略图框短边的比例。 */
        const val PLACEHOLDER_ICON_RATIO = 0.34f

        /** 两侧最多取出多少个位置，防止超宽屏解码过多缩略图。 */
        const val MAX_SIDE_SLOTS = 8

        /** 尚未完成布局时，两侧先按这个数量预取。 */
        const val FALLBACK_SIDE_COUNT = 2

        /** 动画最多按几个槽位计算时长，避免长跳转动画拖沓。 */
        const val FAR_SLIDE_SLOTS = 4f
    }
}
