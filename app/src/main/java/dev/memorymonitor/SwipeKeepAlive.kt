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
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import kotlin.math.abs

/**
 * 长按保活手势 + 「光线顺时针围住选项」动效。
 *
 * 交互：手指按住列表项不放 → 一道光线从顶部开始顺时针沿该项边框行进，
 * 光线走满一圈首尾相连（约 1.1 秒）即触发保活；中途松手或明显滑动则取消。
 * 与「全部进程」页的长按保活一致，但多了绕圈进度反馈，操作更明确。
 *
 * 事件分发要点：
 * - ACTION_DOWN 返回 true 吞掉，确保收到后续 MOVE，并立即开始绕圈 + 按压反馈。
 * - DOWN 落在「可点击子 View」（复选框 / 展开箭头）上返回 false，交还它们，点击照常。
 * - MOVE 手指明显移动 = 用户想滚动列表，取消长按并交还父 ListView，滚动不受影响。
 * - 按住不动时 ListView 不会拦截，光线可走满一圈触发保活。
 *
 * 低开销：单个 ValueAnimator 驱动，动画播完即结束；bind() 复用时复位，无残留。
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
    private var armed = false          // 已按下、正在绕圈
    private var consumed = false       // 本轮已触发保活，松手前吞掉事件避免误点
    private var enabled = true         // 该项是否可保活（有包名且非本应用）

    /** 手指移动超过该像素视为滚动列表，取消长按。 */
    private val moveSlop = (view.resources.displayMetrics.density * 12).toInt()

    /** 动画完成后通知外部执行保活（在 UI 线程）。 */
    var onFired: ((KeepTarget) -> Unit)? = null
    /** 普通点击（未触发长按）时的回调，供调用方做按压反馈 / 勾选切换等。 */
    var onPress: (() -> Unit)? = null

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

    /** touch 落在可点击子 View（复选框 / 展开箭头）上 → 交还，保证它们点击正常。 */
    private fun overClickableChild(x: Float, y: Float): Boolean {
        val g = view as? ViewGroup ?: return false
        for (i in 0 until g.childCount) {
            val c = g.getChildAt(i)
            if (c.isClickable && x >= c.left && x <= c.right && y >= c.top && y <= c.bottom) return true
        }
        return false
    }

    private fun handleTouch(v: View, event: MotionEvent): Boolean {
        if (!enabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                armed = false
                consumed = false
                // 按在复选框/展开箭头上：交还给它们，点击照常，不做长按保活。
                if (overClickableChild(event.x, event.y)) return false
                // 长按开始：立即按下反馈 + 绕圈。吞掉 DOWN 才能收到 MOVE，
                // 但按住不动时 ListView 不会拦截，光线可走满一圈。
                Anim.pressDown(view)
                armed = true
                startRing()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (armed) {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (dx > moveSlop || dy > moveSlop) {
                        // 手指明显移动 = 想滚动列表，取消长按并交还父 ListView。
                        cancel()
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        return false
                    }
                }
                return armed
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                Anim.pressUp(view)   // 松手弹回（无论是否触发保活）
                if (armed || consumed) {
                    // 未走满一圈就松手 = 放弃；走满的已在动画结束回调里触发。
                    cancel()
                    consumed = false
                    return true
                }
                if (event.actionMasked == MotionEvent.ACTION_UP &&
                    !overClickableChild(event.x, event.y)) {
                    onPress?.invoke()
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
                    Anim.pressUp(view)
                    if (t != null) onFired?.invoke(t)
                }
            })
            start()
        }
    }

    fun cancel() {
        animator?.cancel()
        animator = null
        armed = false
        ring.progress = 0f
        view.invalidateDrawable(ring)
        Anim.pressUp(view)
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
            pm.getSegment((end - 2f).coerceAtLeast(0f), end, head, true)
            canvas.drawPath(head, paint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf; tailPaint.colorFilter = cf }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
