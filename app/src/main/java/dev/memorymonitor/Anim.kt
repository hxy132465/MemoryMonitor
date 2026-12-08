package dev.memorymonitor

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.TextView

/**
 * 一次性轻量动画工具。
 *
 * 设计约束（与内存检测器「低占用」目标一致）：
 *  - 所有动画都是短促的一次性效果，播放完即结束，不注册常驻监听、不开定时器；
 *  - 不介入每秒/每两秒的实时监测刷新路径，只在「入场 / 展开 / 点击」等
 *    用户主动触发的离散事件上播放；
 *  - 尊重系统「动画缩放」设置（开发者选项里关掉动画时直接跳过，不播放）；
 *  - 全部基于 View 属性动画，不创建额外线程、不持有 View 引用。
 */
object Anim {
    private const val DUR = 220L          // 常规淡入/滑动
    private const val DUR_FAST = 150L     // 按压反馈
    private const val DUR_COUNT = 480L    // 数字滚动

    /** 系统动画缩放是否被关闭（开发者选项「动画程序时长缩放 = 0」）。 */
    private fun enabled(context: Context): Boolean = try {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) > 0f
    } catch (_: Throwable) {
        true
    }

    /** 淡入 + 轻微上移。用于首屏卡片/按钮依次入场、展开区出现。 */
    fun fadeInUp(view: View?, delayMs: Long = 0L) {
        val v = view ?: return
        if (!enabled(v.context)) return
        val rise = (10 * v.resources.displayMetrics.density).toInt()
        v.alpha = 0f
        v.translationY = rise.toFloat()
        v.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(DUR)
            .setStartDelay(delayMs)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** 纯淡入（不改变位置）。用于高度会变的展开区，避免位移叠加滚动。 */
    fun fadeIn(view: View?, delayMs: Long = 0L) {
        val v = view ?: return
        if (!enabled(v.context)) return
        v.alpha = 0f
        v.animate()
            .alpha(1f)
            .setDuration(DUR)
            .setStartDelay(delayMs)
            .start()
    }

    /**
     * 给按钮绑定「按下即反馈」的按压动效：ACTION_DOWN 立即缩小，
     * ACTION_UP/CANCEL 松手弹回。返回 false，不吞事件，点击/长按照常触发。
     * 这样视觉反馈与手指同步，而不是等到 onClick（松手）才播放。
     */
    fun bindPress(view: View?) {
        val v = view ?: return
        bindGlow(v)
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                // 关键：这里不能手动改 isPressed。View.onTouchEvent 在 ACTION_UP
                // 时靠 PFLAG_PRESSED 判断是否 performClick——若在 touch listener
                // 里提前把 isPressed 清成 false，onClick 就永远不会触发（表现为
                // 「点按钮没反应」，例如悬浮窗的内存清理面板打不开）。系统自会
                // 在 DOWN/UP 时维护 pressed，RippleDrawable 的水波纹照常显示。
                MotionEvent.ACTION_DOWN -> pressAlpha(v, 0.72f, 90)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pressAlpha(v, 1f, 120)
            }
            false // 不拦截，保证 OnClick / OnLongClick 正常
        }
    }

    /** 只改透明度、不碰 isPressed 的按压反馈，专供 bindPress 这类可点击控件使用。 */
    private fun pressAlpha(view: View, to: Float, duration: Long) {
        if (!enabled(view.context)) return
        view.animate().alpha(to).setDuration(duration)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    /**
     * 按压「光圈」：在控件上叠一层水波纹，手指一沾就从按下点向外扩散。
     *
     * 之所以用 foreground 而不是 background：这些按钮/行的 background 已经被
     * 圆角纯色占用，foreground 是独立图层，不会覆盖底色，也不会参与测量，
     * 因此绝不会改变文字布局或把字压扁。minSdk 26，各版本 View 都支持 foreground。
     */
    fun bindGlow(view: View?, cornerRadiusDp: Float = 4f, color: Int = 0x59FFFFFF) {
        val v = view ?: return
        val d = v.resources.displayMetrics.density
        val mask = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = cornerRadiusDp * d
        }
        try {
            v.foreground = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(color), null, mask
            )
        } catch (_: Throwable) {
            // 极少数定制 ROM 关闭了 foreground，降级为仅 alpha 反馈。
        }
    }

    /**
     * 按下：立即变暗反馈（按下瞬间即生效）。
     *
     * 关键：绝不再用 scaleX/scaleY 缩放包含文字的 View —— 缩放会把 TextView 的
     * 字在纵向压扁，正是"清理按钮把字压扁"的根因。alpha 不改变字形，反馈同样明确。
     */
    fun pressDown(view: View) {
        // 先取消上一次还没跑完的透明度动画：列表行会被复用，旧动画若继续，
        // 会把刚绑定上来的另一行也压暗，看起来就是一块跟着走的残影。
        view.animate().cancel()
        // 先置 pressed，让水波纹（foreground）立刻从按下点扩散；
        // 这一步与动画缩放设置无关，即使系统关了动画也看得到光圈。
        view.isPressed = true
        if (!enabled(view.context)) return
        view.animate().alpha(0.72f)
            .setDuration(90).setInterpolator(DecelerateInterpolator()).start()
    }

    /** 松手：恢复不透明，水波纹自行淡出。 */
    fun pressUp(view: View) {
        view.animate().cancel()
        view.isPressed = false
        if (!enabled(view.context)) return
        view.animate().alpha(1f)
            .setDuration(120).setInterpolator(DecelerateInterpolator()).start()
    }

    /** 兼容旧调用：一次性「变暗再恢复」（松手后才播的场景仍可用）。 */
    fun press(view: View?) {
        val v = view ?: return
        if (!enabled(v.context)) return
        v.animate()
            .alpha(0.78f)
            .setDuration(DUR_FAST)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                v.animate().alpha(1f).setDuration(DUR_FAST).start()
            }
            .start()
    }

    /**
     * 背景色平滑过渡（如长按保活后行染色）。一次性，播完即止。
     */
    fun colorTransition(view: View?, fromColor: Int, toColor: Int) {
        val v = view ?: return
        if (!enabled(v.context)) {
            v.setBackgroundColor(toColor)
            return
        }
        ValueAnimator.ofObject(
            android.animation.ArgbEvaluator(), fromColor, toColor
        ).apply {
            duration = DUR
            addUpdateListener { v.setBackgroundColor(it.animatedValue as Int) }
            start()
        }
    }

    /**
     * 保活成功反馈：背景色先「过冲」到偏亮的目标色，再回落到保活色。
     *
     * 关键：绝不对整行做 scaleX/scaleY 缩放——行内含 TextView，缩放会把字纵向
     * 压扁；且在 RecyclerView/ListView 复用时若动画中途被打断，scale 会停在非 1
     * 的值，字持续变形（"清理按钮压字"根因）。改用纯颜色过冲，同样有成功闪烁感，
     * 但完全不碰几何属性，字形永远不变。
     * 只在保活状态「翻转」时调用一次，播完即止；滚动复用时直接设色不播放。
     */
    fun keepAliveBurst(view: View?, fromColor: Int, toColor: Int) {
        val v = view ?: return
        // 目标色向白色混合 32%，作为短暂过冲的"高亮"色。
        val peak = Color.rgb(
            (Color.red(toColor) * 0.68f + 255 * 0.32f).toInt(),
            (Color.green(toColor) * 0.68f + 255 * 0.32f).toInt(),
            (Color.blue(toColor) * 0.68f + 255 * 0.32f).toInt()
        )
        if (!enabled(v.context)) {
            v.setBackgroundColor(toColor)
            return
        }
        ValueAnimator.ofObject(android.animation.ArgbEvaluator(), fromColor, peak, toColor).apply {
            duration = DUR + DUR_FAST
            addUpdateListener { v.setBackgroundColor(it.animatedValue as Int) }
            start()
        }
        // 兜底复位：确保任何情况下都不残留几何形变。
        v.scaleX = 1f
        v.scaleY = 1f
    }

    /**
     * 百分比数字从 0 滚动到目标值——仅首屏调用一次，播完不再触发。
     * 不介入 onResume 后每秒的仪表盘刷新。
     */
    fun countUpPercent(tv: TextView?, target: Int) {
        val v = tv ?: return
        if (!enabled(v.context) || target <= 0) {
            v.text = "$target%"
            return
        }
        ValueAnimator.ofInt(0, target).apply {
            duration = DUR_COUNT
            interpolator = DecelerateInterpolator()
            addUpdateListener { v.text = "${it.animatedValue}%" }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    v.text = "$target%"
                }
            })
            start()
        }
    }
}
