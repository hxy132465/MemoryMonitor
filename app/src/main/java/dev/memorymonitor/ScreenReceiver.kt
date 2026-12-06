package dev.memorymonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * 亮屏恢复：解决"熄屏后悬浮窗失效"。
 *
 * 熄屏进入 Doze 后，主线程的采样 timer 被冻结、进程也可能被 LMK 回收。
 * 屏幕再次点亮时本接收器被触发：
 *  - 服务没在跑（进程被杀且看门狗尚未拉起）→ 立即拉起服务；
 *  - 服务在跑 → 发 ACTION_SCREEN_ON 让服务重新提升优先级并强制采样一次，
 *    使悬浮窗在亮屏瞬间就显示最新数据，而不是等下一个 tick。
 *
 * 低占用：只在亮屏瞬间运行一次，无常驻线程；不自行采样内存。
 */
class ScreenReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_SCREEN_ON) return
        val prefs = Prefs(context)
        if (!prefs.monitorEnabled) return
        if (!Settings.canDrawOverlays(context)) return

        if (MonitorServiceHolder.running) {
            // 服务仍在本进程内：通知它立即 promote + 刷新，并补一次看门狗调度。
            try {
                context.startService(Intent(context, MonitorService::class.java).apply {
                    action = MonitorService.ACTION_SCREEN_ON
                })
            } catch (_: Throwable) {
                // 后台 startService 受限时忽略：普通 tick 仍会继续刷新。
            }
        } else {
            // 进程被回收后静态 receiver 是在新进程里执行的，走统一拉起逻辑。
            try {
                MonitorService.start(context)
            } catch (_: Throwable) {
            }
        }
    }
}
