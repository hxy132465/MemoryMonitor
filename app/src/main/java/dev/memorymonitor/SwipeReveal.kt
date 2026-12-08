package dev.memorymonitor

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.abs

/**
 * 侧滑露出选项的容器（iOS 风格 swipe action）。
 *
 * 结构（FrameLayout，两层）：
 *  - 底层 [menuHost]：停车选项按钮的容器，宽度约为整行 75%，贴左或贴右；
 *  - 上层 content：整行内容。
 *
 * 交互：手指横向拖动时，content 向一侧平移，menuHost 从同侧同步滑入，两者始终
 * 严丝合缝地贴着——空出来的那块区域恰好被选项填满，不会出现"菜单在行下面弹出来
 * 把列表撑高"的突兀感。
 *
 * 方向：向左滑 → 选项停靠右侧、内容左移；向右滑 → 选项停靠左侧、内容右移。
 * 松手后按位移是否过半决定吸附到打开或关闭。
 *
 * 只改 translationX，不动 layout 尺寸，所以不会引起重新测量/列表跳动，也没有
 * 任何缩放，文字永远不会被压扁。
 */
class SwipeReveal(context: Context, val content: View) : FrameLayout(context) {

    companion object {
        private const val SIDE_RIGHT = 1
        private const val SIDE_LEFT = -1
        /** 打开判定阈值：拖过选项宽度的 42% 就吸附到打开。 */
        private const val OPEN_RATIO = 0.42f
        private const val DURATION = 170L
    }

    /** 选项按钮容器；调用方往里 addView 即可，宽度与停靠侧由本类接管。 */
    val menuHost: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private var side = SIDE_RIGHT
    private var menuWidth = 0
    private var offset = 0f          // 0 .. menuWidth，当前露出的宽度
    private var anim: ValueAnimator? = null

    private var dragging = false
    private var dragBase = 0f
    private var openAtDragStart = false

    /** 已吸附在打开位置（动画期间即提前置位，保证点击行为一致）。 */
    var isOpen = false
        private set

    /** 打开/收起状态变化：用于同一列表内"只能开一个"。 */
    var onOpenChanged: ((Boolean) -> Unit)? = null

    init {
        clipChildren = true
        menuHost.visibility = View.INVISIBLE
        menuHost.isClickable = true
        addView(menuHost, LayoutParams(0, LayoutParams.MATCH_PARENT).apply {
            gravity = Gravity.END
        })
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (w <= 0) return
        // 选项宽度：整行的 75%，最多 200dp。窄面板（悬浮窗 244dp）也留得下三个按钮。
        val target = minOf((w * 0.75f).toInt(), dp(200))
        if (target > 0 && target != menuWidth) {
            menuWidth = target
            syncMenuLayout()
            applyOffset(offset.coerceAtMost(menuWidth.toFloat()))
        }
    }

    private fun syncMenuLayout() {
        val lp = menuHost.layoutParams as? LayoutParams ?: return
        val g = if (side == SIDE_RIGHT) Gravity.END else Gravity.START
        if (lp.width == menuWidth && lp.gravity == g) return
        lp.width = menuWidth
        lp.gravity = g
        menuHost.layoutParams = lp
    }

    /** 手势开始：记下起始偏移，之后的 dx 都相对它计算。 */
    fun beginDrag() {
        cancelAnim()
        dragging = true
        dragBase = offset
        openAtDragStart = isOpen
    }

    /**
     * 拖动中。[dx] 是相对手指按下点的水平位移（带符号）。
     * 向左滑为负、向右滑为正；打开方向由停靠侧决定。
     */
    fun drag(dx: Float) {
        if (menuWidth <= 0) return
        if (!dragging) beginDrag()
        // 关闭状态下，按第一次滑动方向决定选项停在哪一侧。
        if (!openAtDragStart && dragBase <= 0f) {
            val want = if (dx < 0f) SIDE_RIGHT else SIDE_LEFT
            if (want != side) {
                side = want
                syncMenuLayout()
            }
        }
        val progress = if (side == SIDE_RIGHT) -dx else dx
        applyOffset((dragBase + progress).coerceIn(0f, menuWidth.toFloat()))
    }

    /** 松手：过半吸附打开，否则弹回关闭。 */
    fun endDrag() {
        if (!dragging) return
        dragging = false
        val open = offset > menuWidth * OPEN_RATIO
        animateTo(if (open) menuWidth.toFloat() else 0f, open)
    }

    fun close() = animateTo(0f, false)

    fun closeNow() {
        cancelAnim()
        dragging = false
        applyOffset(0f)
        isOpen = false
    }

    private fun applyOffset(v: Float) {
        offset = v
        if (menuWidth <= 0) {
            content.translationX = 0f
            menuHost.translationX = 0f
            return
        }
        if (side == SIDE_RIGHT) {
            content.translationX = -v
            menuHost.translationX = menuWidth - v
        } else {
            content.translationX = v
            menuHost.translationX = -(menuWidth - v)
        }
        menuHost.visibility = if (v > 0.5f) View.VISIBLE else View.INVISIBLE
        // 内容整体左/右移后，原本被内容盖住的那条缝隙就该由选项接管。
        menuHost.alpha = 1f
    }

    private fun animateTo(target: Float, open: Boolean) {
        cancelAnim()
        val from = offset
        if (abs(target - from) < 0.5f) {
            applyOffset(target)
            setOpenState(open)
            return
        }
        setOpenState(open)
        val a = ValueAnimator.ofFloat(from, target).apply {
            duration = DURATION
            interpolator = DecelerateInterpolator()
            addUpdateListener { applyOffset(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (anim !== animation) return
                    anim = null
                    if (!open) menuHost.visibility = View.INVISIBLE
                }
            })
        }
        anim = a
        a.start()
    }

    private fun setOpenState(v: Boolean) {
        if (isOpen == v) return
        isOpen = v
        onOpenChanged?.invoke(v)
    }

    private fun cancelAnim() {
        val a = anim
        anim = null
        try { a?.cancel() } catch (_: Throwable) {}
    }
}
