package dev.memorymonitor

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.provider.Settings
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

    /** 按压反馈：短暂缩小再弹回，播完即止。 */
    fun press(view: View?) {
        val v = view ?: return
        if (!enabled(v.context)) return
        v.animate()
            .scaleX(0.94f)
            .scaleY(0.94f)
            .setDuration(DUR_FAST)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                v.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(DUR_FAST)
                    .start()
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
     * 保活成功反馈：背景由普通色渐变到保活色，同时整行轻微弹跳一下。
     * 只在保活状态「翻转」时调用一次，播完即止；滚动复用时直接设色不播放。
     */
    fun keepAliveBurst(view: View?, fromColor: Int, toColor: Int) {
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
        v.animate()
            .scaleX(1.035f).scaleY(1.035f)
            .setDuration(DUR_FAST)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                v.animate().scaleX(1f).scaleY(1f).setDuration(DUR_FAST).start()
            }
            .start()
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
