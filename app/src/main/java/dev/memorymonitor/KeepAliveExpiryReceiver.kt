package dev.memorymonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 保活到期的兜底撤销。
 *
 * 之所以需要独立的闹钟接收器：内存检测器自身可能已经被系统回收，
 * 但"到期必须撤销"不能因此失效——否则目标应用会一直挂在 Doze 白名单里白耗电。
 * 该闹钟用 setExactAndAllowWhileIdle，Doze 下也能按时唤醒。
 *
 * 撤销需要执行多条 shell 命令，所以走 goAsync + 后台线程，不阻塞广播主线程。
 */
class KeepAliveExpiryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION) return
        val app = context.applicationContext ?: context
        val pending = goAsync()
        Thread {
            try {
                val st = ForegroundKeepAlive.stored(app) ?: return@Thread
                if (st.until > 0L && System.currentTimeMillis() < st.until) {
                    // 提前触发的重复闹钟（或用户刚续期）：重新排到真正的到期时刻。
                    ForegroundKeepAlive.scheduleExpiry(app, st.until)
                } else {
                    ForegroundKeepAlive.cancel(app)
                }
            } catch (_: Throwable) {
                // 撤销失败不抛给系统；下次服务 tick / 用户手动取消仍会重试。
            } finally {
                try {
                    pending.finish()
                } catch (_: Throwable) {
                }
            }
        }.start()
    }

    companion object {
        const val ACTION = "dev.memorymonitor.KEEPALIVE_EXPIRE"
    }
}
