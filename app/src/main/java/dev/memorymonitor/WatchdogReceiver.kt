package dev.memorymonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * 低频看门狗：由 AlarmManager 周期性唤醒（约 60 秒一次）。
 *
 * 纯后台服务没有前台通知，进程被系统 LMK 杀掉后 START_STICKY 在部分 ROM 上
 * 并不可靠——表现为悬浮窗"掉线"。看门狗用一个系统级 alarm（进程被杀后依然
 * 有效）检查：只要用户仍希望悬浮窗显示（monitorEnabled）且当前进程内服务没在
 * 运行，就把它拉起来。
 *
 * 低占用：接收器只在 alarm 触发瞬间运行，没有常驻线程 / 定时器；不做内存采样，
 * 不影响悬浮窗本身的刷新频率。
 */
class WatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION) return
        val prefs = Prefs(context)
        // 用户主动停止或从未启动：不再续约看门狗，让循环自然终止
        if (!prefs.monitorEnabled) return
        // 悬浮窗权限被关：拉起来也会立刻 stopSelf，别做无用功
        if (!Settings.canDrawOverlays(context)) return

        // setExactAndAllowWhileIdle 一次只触发一次，这里重新调度下一次，形成循环。
        MonitorService.scheduleWatchdog(context)

        // 服务在本进程内确实在跑：无需重复启动
        if (MonitorServiceHolder.running) return
        try {
            MonitorService.start(context)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val ACTION = "dev.memorymonitor.WATCHDOG"
    }
}
