package dev.memorymonitor

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.abs

/**
 * 侧滑保活手势 + 「光线顺时针围住选项」动效。
 *
 * 交互：在列表项上向左滑过一小段距离 → 一道光线从顶部开始顺时针沿该项边框行进，
 * 期间手指保持按住；光线走满一圈首尾相连（约 1.1 秒）即触发保活，中途松手则取消。
 * 这与「长按误触」区分开，且给出明确的进行中视觉反馈。
 *
 * 实现要点：
 * - 光线用 [Drawable] 画在 View 的 foreground，不改布局层级，ListView 复用友好。
 * - 单个 [ValueAnimator] 驱动进度，动画走系统时间插值，低开销；不进入常驻监控循环。
 * - bind() 在复用时复位状态，避免滚动残留动画。
 */
class SwipeKeepAlive(
    private val view: View,
    /** 每次触发时实时取目标，适配列表项复用。返回 null 表示当前项不可保活。 */
    private val target: () -> KeepTarget?
) {
    data class KeepTarget(val pkg: String, val label: String)
    private val ring = RingDrawable()
    private var animator: ValueAnimator? = null
    private var downX = 0f
    private var downY = 0f
    private var armed = false          // 已完成侧滑、正在绕圈
    private var consumed = false       // 本轮已触发保活，松手前吞掉事件避免误点
    private var enabled = true         // 该项是否可保活（有包名且非本应用）

    /** 阈值：左滑超过该像素才开始绕圈。 */
    private val swipeSlop = (view.resources.displayMetrics.density * 28).toInt()

    init {
        view.foreground = ring
        view.setOnTouchListener { v, event -> handleTouch(v, event) }
    }

    /** 列表项复用/刷新时调用：复位动画与状态。 */
    fun bind(canKeepAlive: Boolean) {
        enabled = canKeepAlive
        cancel()
        consumed = false
        ring.progress = 0f
        view.invalidateDrawable(ring)
    }

    private fun handleTouch(v: View, event: MotionEvent): Boolean {
        if (!enabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                armed = false
                consumed = false
                return false // 不吞事件，让 ListView / 子 View 正常处理点击
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = downX - event.x // 向左滑为正
                val dy = abs(event.y - downY)
                if (!armed && dx > swipeSlop && dy < dx) {
                    armed = true
                    startRing()
                }
                // 绕圈期间手指明显偏移（改向/大幅滑动）则取消
                if (armed && (event.x - downX) > swipeSlop) cancel()
                return armed // 仅在处理中吞事件
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (armed || consumed) {
                    // 未走满一圈就松手 = 放弃；走满的已在动画结束回调里触发。
                    cancel()
                    consumed = false
                    return true
                }
                return false
            }
        }
        return false
    }

    private fun startRing() {
        cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100L
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                ring.progress = a.animatedValue as Float
                view.invalidateDrawable(ring)
            }
            // 首尾相连即触发保活，不必等松手。
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    val t = target()
                    armed = false
                    consumed = true
                    ring.progress = 0f
                    view.invalidateDrawable(ring)
                    if (t != null) onFired?.invoke(t)
                }
            })
            start()
        }
    }

    /** 动画完成后通知外部执行保活（在 UI 线程）。 */
    var onFired: ((KeepTarget) -> Unit)? = null

    fun cancel() {
        animator?.cancel()
        animator = null
        armed = false
        ring.progress = 0f
        view.invalidateDrawable(ring)
    }

    /** 沿圆角矩形边框顺时针行进的光线；progress 0→1 对应绕满一圈。 */
    private class RingDrawable : Drawable() {
        var progress: Float = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = Color.parseColor("#00E5FF")
            strokeCap = Paint.Cap.ROUND
        }
        private val tailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.parseColor("#1E88E5")
            strokeCap = Paint.Cap.ROUND
            alpha = 150
        }

        override fun draw(canvas: Canvas) {
            if (progress <= 0f) return
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w < 8f || h < 8f) return
            val rect = RectF(3f, 3f, w - 3f, h - 3f)
            val radius = 14f
            val path = Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) }
            val pm = PathMeasure(path, false)
            val len = pm.length
            val end = len * progress
            // 拖尾一小段，形成「光线绕行」观感
            val tailStart = (end - len * 0.18f).coerceAtLeast(0f)
            if (end > tailStart) {
                val tail = Path()
                pm.getSegment(tailStart, end, tail, true)
                canvas.drawPath(tail, tailPaint)
            }
            val head = Path()
            pm.getSegment(end - 2f, end, head, true)
            canvas.drawPath(head, paint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; tailPaint.colorFilter = cf }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
