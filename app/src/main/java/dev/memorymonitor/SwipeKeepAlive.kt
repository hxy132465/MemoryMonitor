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
 * 列表项手势：长按绕圈直接保活 + 横向侧滑弹出选项菜单。
 *
 * 交互：
 * - 长按：手指按住不放 → 光线从顶部顺时针沿边框行进，走满一圈（约 1.1 秒）
 *   即触发保活（[onFired]）；中途松手或纵向滚动则取消。
 * - 侧滑：手指横向滑动（横向位移明显占主导）→ 取消绕圈，开始"跟随手指"，
 *   通过 [onSwipeStart] / [onSwipeDrag] / [onSwipeEnd] 驱动调用方把这一行
 *   向一侧平移并露出选项（见 [SwipeReveal]）。
 *
 * 事件分发要点：
 * - ACTION_DOWN 返回 true 吞掉，确保收到后续 MOVE，并立即开始绕圈 + 按压反馈。
 * - DOWN 落在「可点击子 View」（复选框 / 展开箭头）上返回 false，交还它们，点击照常。
 * - MOVE 纵向为主 = 用户想滚动列表，取消长按并交还父容器；横向为主 = 侧滑，
 *   消费事件避免误滚动，触发侧滑回调。
 * - 按住不动时父容器不会拦截，光线可走满一圈触发保活。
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
    private var swiped = false         // 本轮已判定为侧滑（正在跟随手指），松手前吞掉事件避免误触勾选
    private var enabled = true         // 该项是否可保活（有包名且非本应用）
    private var dirLocked = false      // 本次手势方向是否已锁定（避免横跳）
    private var horizontal = false     // 锁定方向：true=水平(侧滑)，false=纵向(滚动)
    private var dragged = false        // 本次手势位移是否已超过轻点阈值
    private var scrolling = false      // 本次手势已被判定为「滚动列表」，由本类驱动
    private var scrollRef: android.widget.ScrollView? = null
    private var scrollTop0 = 0         // 手势开始时的 scrollY
    private var pressFx: Runnable? = null   // 延迟出效果的计时任务（1 秒空档）
    private var pressShown = false          // 本轮按压动效是否已经出现（出现后松手不算轻点）

    /** 按下后多久才出现按压动效：这段空档内轻点/滑走都不会有光圈。 */
    private val pressDelayMs = 1000L

    /** 判定方向锁定的最小位移：超过它才决定这次是横滑还是竖滚。 */
    private val lockSlop = (view.resources.displayMetrics.density * 8).toInt()

    /** 绕圈走满（长按）后通知外部直接保活（在 UI 线程）。 */
    var onFired: ((KeepTarget) -> Unit)? = null
    /** 横向滑动刚成立：外部可在此收起别的行、准备跟随。 */
    var onSwipeStart: (() -> Unit)? = null
    /** 横向拖动中：dx 为相对按下点的水平位移（带符号，左负右正）。 */
    var onSwipeDrag: ((Float) -> Unit)? = null
    /** 松手：外部按最终位移决定吸附到打开还是关闭。 */
    var onSwipeEnd: (() -> Unit)? = null
    /** 普通点击（未触发长按/侧滑）时的回调，供调用方做按压反馈 / 勾选切换等。 */
    var onPress: (() -> Unit)? = null

    init {
        view.foreground = ring
        view.setOnTouchListener { v, event -> handleTouch(v, event) }
    }

    /** 列表项复用/刷新时调用：复位动画与状态。 */
    fun bind(canKeepAlive: Boolean) {
        enabled = canKeepAlive
        cancel()
        dragged = false
        consumed = false
        swiped = false
        dirLocked = false
        horizontal = false
        // 关键：列表复用时必须复位 scale，否则 keepAliveBurst 的弹跳动画中途被打断后
        // scaleX/scaleY 会停在非 1 的值，把 TextView 的字纵向压扁（"清理按钮压字"根因）。
        // 同时取消可能还在跑的 alpha 动画：行被复用来显示另一个应用时，旧动画
        // 会继续把新内容压到 0.72 透明度，看起来就是"有个残影"。
        view.animate().cancel()
        view.isPressed = false
        pressShown = false
        view.scaleX = 1f
        view.scaleY = 1f
        view.alpha = 1f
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
                // 一律用屏幕绝对坐标 rawX/rawY。关键点：这一行本身就在 ScrollView
                // 里滚动，若用相对坐标 event.y，行滚动会后移改变 event.y，形成
                // 「滚动→event.y变→滚动量被抵消」的反馈循环，表现为滑动发粘、
                // 跟不上手指（滑动慢）。raw 坐标不受行滚动影响，恒等跟手。
                downX = event.rawX
                downY = event.rawY
                armed = false
                consumed = false
                swiped = false
                dirLocked = false
                horizontal = false
                dragged = false
                scrolling = false
                scrollRef = null
                pressShown = false
                // 按在复选框/展开箭头上：交还给它们，点击照常，不做长按/侧滑。
                if (overClickableChild(event.x, event.y)) return false
                // 关键：DOWN 时就阻止父 ScrollView 拦截，否则纵向/横向拖动一开始
                // 就被父容器抢走，行收不到后续 MOVE，侧滑/长按都失效。
                v.parent?.requestDisallowInterceptTouchEvent(true)
                // 先不播任何动效：轻点勾选、快速划动都不该闪光圈。
                // 手指按住满 1 秒才「起效」，避免点一下就出现绕圈/高亮。
                armed = true
                schedulePressFx()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                val adx = abs(dx)
                val ady = abs(dy)
                // 已判定为纵向滚动：由本类直接驱动祖先 ScrollView。
                if (scrolling) {
                    // 绝对定位滚动：只依赖「当前点 − 按下点」，即使中间 MOVE 被系统
                    // 合并、丢帧，滚动量也永远正确，不会跳动或累加错位。
                    scrollRef?.scrollTo(0, (scrollTop0 + (downY - event.rawY)).toInt())
                    return true
                }
                if (swiped) {
                    // 侧滑已成立：继续把位移交给外部，让这一行跟着手指走。
                    onSwipeDrag?.invoke(dx)
                    return true
                }
                // 关键修复：这里不再因 armed=false 就提前吞掉事件。按住满 1.1 秒
                // 触发长按保活后 armed 变 false、consumed 变 true；若此时直接返回，
                // 用户接着滑动列表就会「滑不动/发粘」。armed=false 只表示长按已结束，
                // 不代表手势结束——方向判定照常进行，纵向仍可接管滚动。
                if (adx > lockSlop || ady > lockSlop) dragged = true
                // 方向判定（拖影/误判的关键）：
                //  - 两轴都超过 12dp 之前不锁定，斜着拖时先等方向明确；
                //  - 某一轴比另一轴大 25% 以上才锁定，避免手指抖一下就横跳；
                //  - 横向还要走到 16dp 才弹菜单，纵向只要明确向下就立刻滚动。
                if (!dirLocked) {
                    val lockAt = lockSlop * 1.5f
                    if (adx > lockAt && adx > ady * 1.25f) {
                        dirLocked = true
                        horizontal = true
                    } else if (ady > lockAt && ady > adx * 1.25f) {
                        dirLocked = true
                        horizontal = false
                    }
                }
                if (dirLocked && horizontal) {
                    // 水平手势：阻止父 ScrollView 抢事件，持续消费直到松手。
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    if (!swiped) {
                        // 方向一成立就开始跟随手指，不再等一个固定阈值——否则
                        // 「滑了但没反应」的错觉很明显，菜单也是突然蹦出来的。
                        releasePress()
                        armed = false
                        swiped = true
                        onSwipeStart?.invoke()
                    }
                    onSwipeDrag?.invoke(dx)
                    return true
                }
                if (dirLocked && !horizontal) {
                    // 纵向手势 = 想滚动列表：取消长按，改由本类接管祖先 ScrollView 的
                    // 滚动。不交还父容器，是因为行已经消费了 DOWN，父 ScrollView 只能
                    // 等下一个 MOVE 才可能拦截；真机 MOVE 密集没问题，但系统合并
                    // MOVE 时（如注入事件/低帧率）就可能一个 MOVE 都等不到，
                    // 表现为「列表滑不动」。接管后每次 MOVE 都精确生效。
                    releasePress()
                    armed = false
                    val sv = findScrollView()
                    if (sv != null) {
                        scrollRef = sv
                        scrollTop0 = sv.scrollY
                        scrolling = true
                        sv.scrollTo(0, (scrollTop0 + (downY - event.rawY)).toInt())
                    } else {
                        // 没有可滚动祖先：把事件交还父容器，保持原有滚动行为。
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    return sv != null
                }
                // 方向未定：继续消费，让绕圈继续走（手指微抖不影响长按）。
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelPressFx()
                // 列表行不用 alpha 按压反馈（按压反馈只有 ring 光圈），这里不再
                // 启动 alpha 补间——避免任何可能残留的半透明动画。
                // 滚动中松手：把「按下点 → 抬起点」的最后一段也滚到位，避免
                // 系统合并 MOVE 时丢掉最后一小截（表现为滑到一半就停住）。
                if (scrolling && event.actionMasked == MotionEvent.ACTION_UP) {
                    scrollRef?.scrollTo(0, (scrollTop0 + (downY - event.rawY)).toInt())
                }
                val wasScrolling = scrolling
                scrolling = false
                scrollRef = null
                val wasSwiped = swiped
                val wasConsumed = consumed
                // 轻点判定用「DOWN 与抬起点」的位移，而不只看 MOVE 里累积的 dragged：
                // 父 ScrollView 抢事件后行可能收不到 MOVE，只有 DOWN + UP，
                // 那时若只信 dragged 会把一次拖动误判成点击（误切换勾选）。
                val upDx = abs(event.rawX - downX)
                val upDy = abs(event.rawY - downY)
                // 已经出现过按压动效（按住 ≥1 秒）再松手，不算轻点：否则会长按
                // 亮起光圈、松手却顺手把这一行勾选状态切了，判定很别扭。
                val wasTap = event.actionMasked == MotionEvent.ACTION_UP &&
                        !dragged && !pressShown && upDx <= lockSlop && upDy <= lockSlop &&
                        !overClickableChild(event.x, event.y)
                // 注意：stopRing() 只停动画，不碰 armed/consumed，避免把状态提前清掉。
                stopRing()
                armed = false
                swiped = false
                consumed = false
                pressShown = false
                if (wasScrolling) return true          // 滚动列表后松手，不算点击
                if (wasSwiped) {
                    // 侧滑松手：交给外部按最终位移吸附（打开 / 弹回），并吞掉 UP。
                    onSwipeEnd?.invoke()
                    return true
                }
                if (wasConsumed) return true          // 长按已触发保活，吞掉避免重复
                if (wasTap) {
                    // 轻点：交给调用方切换勾选（因为 DOWN 已被本监听器消费，
                    // 行的 OnClickListener 永远不会被触发，必须在这里回调）。
                    onPress?.invoke()
                    return true
                }
                return true
            }
        }
        return false
    }

    /**
     * 按住满 1 秒后才出效果：按下瞬间只记状态，不画任何东西。
     *
     * 这样「点一下勾选」和「快速上滑列表」都不会闪过光圈；
     * 只有真正想长按保活的人（手指一直按着）才看得到绕圈提示。
     */
    private fun schedulePressFx() {
        cancelPressFx()
        val r = Runnable {
            pressFx = null
            if (!armed || scrolling || swiped || consumed) return@Runnable
            pressShown = true
            // 只启动青色绕圈光圈作为长按反馈，绝不再把整行 alpha 变暗：
            // 半透明的行在滚动时会透出背景、且视觉上滞后于手指，正是"拖影"。
            // 光圈是 foreground drawable，滚动时随行一起走且 stopRing 立即清零，
            // 不会留下任何半透明残块。
            view.animate().cancel()
            startRing()
        }
        pressFx = r
        view.postDelayed(r, pressDelayMs)
    }

    private fun cancelPressFx() {
        pressFx?.let { view.removeCallbacks(it) }
        pressFx = null
    }

    /**
     * 瞬时复位按压态（透明度 + pressed + 光圈 + 计时），不走补间动画。
     *
     * 「按住再滑动有拖影」的根因：按住满 1 秒后 pressDown 已把行变暗到 0.72。
     * 判定滚动/侧滑时若走 Anim.pressUp 的 120ms 渐变，这期间半透明的行会跟着
     * 列表一起移动，看起来就是一块拖影。所以滑动路径上必须瞬时复原，不能渐变。
     *
     * 注意：这里手动改 isPressed 是安全的——本类消费了全部事件，行的点击由
     * onPress 回调处理，不依赖 View 的 performClick。
     */
    private fun resetPressInstant() {
        view.animate().cancel()
        view.isPressed = false
        view.alpha = 1f
    }

    private fun releasePress() {
        cancelPressFx()
        stopRing()
        pressShown = false
        resetPressInstant()
    }

    /**
     * 启动绕圈动画。
     *
     * 关键：这里绝不能调用 cancel()——cancel() 会把 armed 置回 false，
     * 导致紧随其后的 ACTION_MOVE 全部走不进判定分支（方向锁永远锁不上，
     * 侧滑因此"完全没反应"）。只重置动画本身。
     */
    private fun startRing() {
        stopRing()
        ring.progress = 0f
        view.invalidateDrawable(ring)
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100L
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                ring.progress = anim.animatedValue as Float
                view.invalidateDrawable(ring)
            }
            // 首尾相连即触发保活，不必等松手。
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    // 手动停止（stopRing）时 animator 已被置空，不能误触发保活。
                    if (animator !== animation) return
                    animator = null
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
        animator = a
    }

    /** 只停动画，不动 armed / consumed / swiped 这些手势状态。 */
    private fun stopRing() {
        val a = animator
        animator = null
        try { a?.cancel() } catch (_: Throwable) {}
        ring.progress = 0f
        view.invalidateDrawable(ring)
    }

    fun cancel() {
        cancelPressFx()
        val a = animator
        animator = null
        try { a?.cancel() } catch (_: Throwable) {}
        armed = false
        consumed = false
        swiped = false
        dragged = false
        dirLocked = false
        horizontal = false
        pressShown = false
        scrolling = false
        scrollRef = null
        ring.progress = 0f
        view.invalidateDrawable(ring)
        view.alpha = 1f
        view.isPressed = false
    }

    /** 向上找最近的 ScrollView 祖先（列表容器），用于纵向手势时接管滚动。 */
    private fun findScrollView(): android.widget.ScrollView? {
        var p: android.view.ViewParent? = view.parent
        var guard = 0
        while (p != null && guard++ < 12) {
            if (p is android.widget.ScrollView) return p
            p = p.parent
        }
        return null
    }

    /** 沿圆角矩形边框顺时针行进的光线；progress 0→1 对应绕满一圈。 */
    private class RingDrawable : Drawable() {
        var progress: Float = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = Color.parseColor("#00E5FF")
            strokeCap = Paint.Cap.ROUND
        }
        private val tailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = Color.parseColor("#40C4FF")
            strokeCap = Paint.Cap.ROUND
            alpha = 190
        }
        /** 光晕两层（宽 → 中）：不依赖 BlurMaskFilter，硬件加速下也一定画得出来。 */
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 15f
            color = Color.parseColor("#3300E5FF")
            strokeCap = Paint.Cap.ROUND
        }
        private val midPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 9f
            color = Color.parseColor("#6600E5FF")
            strokeCap = Paint.Cap.ROUND
        }
        /** 极淡的完整轨道：一眼能看出"这里正在绕圈"，但不抢文字。 */
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = Color.parseColor("#2600E5FF")
        }

        override fun draw(canvas: Canvas) {
            if (progress <= 0f) return
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w < 8f || h < 8f) return
            val rect = RectF(3f, 3f, w - 3f, h - 3f)
            val radius = 14f
            val path = Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) }
            // 整圈淡轨道：让"正在长按"这件事更醒目。
            canvas.drawPath(path, trackPaint)
            val pm = PathMeasure(path, false)
            val len = pm.length
            val end = len * progress
            // 拖尾一小段，形成「光线绕行」观感
            val tailStart = (end - len * 0.22f).coerceAtLeast(0f)
            if (end > tailStart) {
                val tail = Path()
                pm.getSegment(tailStart, end, tail, true)
                canvas.drawPath(tail, glowPaint)
                canvas.drawPath(tail, midPaint)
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
