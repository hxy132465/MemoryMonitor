package dev.memorymonitor

import android.app.AlarmManager
import android.app.Service
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast

/**
 * Background service that samples memory and keeps the overlay alive.
 *
 * Keep-alive is provided by Shizuku (raising our process priority through the
 * elevated Activity Manager), NOT by a foreground-service notification. When
 * Shizuku is unavailable the service still runs with START_STICKY semantics.
 *
 * A low-frequency AlarmManager watchdog is armed while running: if the process
 * is reclaimed by the system LMK (START_STICKY is unreliable on some ROMs), the
 * alarm survives and re-launches us as long as the user still wants the overlay.
 */
class MonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var floating: FloatingWindow? = null
    private var prefs: Prefs? = null
    private var running = false

    // 亮屏广播动态注册（ACTION_SCREEN_ON 受 Android 8+ 隐式广播限制，不能静态注册）。
    private var screenReceiver: ScreenReceiver? = null
    private var screenReceiverRegistered = false

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            sampleOnce()
            // Always re-arm on the next line so one bad sample never kills the
            // whole update chain (which would freeze the overlay forever).
            handler.postDelayed(this, interval)
        }
    }

    /** 单次采样 + 刷新 + 提升优先级。tick 与亮屏恢复共用，不自行重新调度。 */
    private fun sampleOnce() {
        try {
            val info = MemoryReader.read(this@MonitorService)
            floating?.update(info)
            // Re-assert priority on every sample as before; ROMs may reset it on
            // activity changes. Keep-alive strength is unchanged.
            ShizukuKeepAlive.promote()
            // 临时保活：检查是否到期、（root 模式下）重施目标应用的 oom 优先级。
            // 没有生效中的保活时，这里只是一次 SharedPreferences 读取，不增加采样开销。
            ForegroundKeepAlive.tick(this@MonitorService)
        } catch (_: Throwable) {
            // Swallow a single failed sample; the overlay simply keeps its last
            // values until the next successful read.
        }
    }

    private var interval: Long = Prefs.DEFAULT_INTERVAL

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        interval = prefs!!.intervalMs.coerceAtLeast(500L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // Explicit user stop: clear the intent flag and disarm the watchdog so
            // it never resurrects an overlay the user closed on purpose.
            prefs?.monitorEnabled = false
            cancelWatchdog(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH_SETTINGS || intent?.action == ACTION_REFRESH_INTERVAL) {
            // 服务未运行时（例如残留的 REFRESH intent、或空壳实例被 START_STICKY
            // 重建）：立即自杀且不粘滞，杜绝无悬浮窗的空壳服务常驻。
            if (!running) {
                prefs?.monitorEnabled = false
                cancelWatchdog(this)
                stopSelf()
                return START_NOT_STICKY
            }
            interval = (prefs?.intervalMs ?: Prefs.DEFAULT_INTERVAL).coerceAtLeast(500L)
            floating?.applySettings()
            return START_STICKY
        }
        if (intent?.action == ACTION_SCREEN_ON) {
            // 亮屏：Doze 期间主线程 timer 被冻结、或进程一度被 LMK 回收后刚被
            // 拉起。立即重新提升优先级并强制采样一次，让悬浮窗在亮屏瞬间
            // 就显示最新数据，而不是等下一个 tick。
            if (running) {
                ShizukuKeepAlive.promote()
                sampleOnce()
            }
            scheduleWatchdog(this)
            return START_STICKY
        }

        // A system restart delivers null intent; the compile-time "running" flag
        // is false in that fresh process, so this falls through and re-shows the
        // overlay. Guard only against a genuine double-start in the same process,
        // and additionally ensure the view really exists before trusting the flag.
        if (running && floating?.isShowing() == true) return START_STICKY
        if (running && floating == null) {
            // Flag drifted out of sync with reality — reset and rebuild.
            running = false
        }
        running = true
        MonitorServiceHolder.running = true
        prefs?.monitorEnabled = true

        floating = FloatingWindow(this) { stopSelf() }
        floating?.show()

        // 动态注册亮屏接收器，亮屏瞬间恢复悬浮窗数据。
        registerScreenReceiver()

        // No foreground notification. Use Shizuku to keep the process alive instead.
        ShizukuKeepAlive.promote()
        // Arm the low-frequency watchdog as a fallback for hard LMK kills.
        scheduleWatchdog(this)
        // 进程重启后补一次保活到期闹钟（ROM 清 alarm 的兜底），到期仍会撤销。
        ForegroundKeepAlive.ensureExpiry(this)
        handler.removeCallbacks(tick)
        handler.post(tick)

        if (!android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "悬浮窗权限已关闭", Toast.LENGTH_SHORT).show()
            stopSelf()
        }
        return START_STICKY
    }

    /** 用户从最近任务划掉 App：只要仍想显示悬浮窗，就重新拉起服务。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (prefs?.monitorEnabled == true) {
            scheduleWatchdog(this)
            MonitorService.start(this)
        }
    }

    override fun onDestroy() {
        running = false
        MonitorServiceHolder.running = false
        handler.removeCallbacks(tick)
        unregisterScreenReceiver()
        ShizukuKeepAlive.demote()
        floating?.hide()
        floating = null
        // 配对告警：只在"用户已不想显示"或"悬浮窗权限被关"时撤销 alarm，
        // 避免遗留看门狗反复唤醒。注意不能无条件取消——系统若以非 LMK 方式
        // 正常停止服务（LMK 走 SIGKILL 不触发 onDestroy），用户仍想显示时应保留
        // 看门狗以便自愈，这正是"掉线自动恢复"的核心诉求。
        val stillWanted = prefs?.monitorEnabled == true &&
                android.provider.Settings.canDrawOverlays(this)
        if (!stillWanted) cancelWatchdog(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        try {
            screenReceiver = ScreenReceiver()
            val filter = android.content.IntentFilter(Intent.ACTION_SCREEN_ON)
            registerReceiver(screenReceiver, filter)
            screenReceiverRegistered = true
        } catch (_: Throwable) {
            screenReceiver = null
        }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Throwable) {
        }
        screenReceiver = null
        screenReceiverRegistered = false
    }

    companion object {
        const val ACTION_STOP = "dev.memorymonitor.STOP"
        const val ACTION_REFRESH_INTERVAL = "dev.memorymonitor.REFRESH_INTERVAL"
        const val ACTION_REFRESH_SETTINGS = "dev.memorymonitor.REFRESH_SETTINGS"
        const val ACTION_SCREEN_ON = "dev.memorymonitor.SCREEN_ON"

        const val WATCHDOG_INTERVAL_MS = 60_000L
        private const val WATCHDOG_REQUEST_CODE = 1001

        /**
         * 注册低频看门狗 alarm（系统级，进程被杀后依然有效）。
         *
         * 旧实现用 setInexactRepeating + ELAPSED_REALTIME_WAKEUP：在熄屏进入
         * Doze 后，系统会把 inexact alarm 合并、推迟到维护窗口（可能几十分钟
         * 才触发一次），进程被 LMK 杀掉后悬浮窗长时间无法自愈——这正是
         * "熄屏就失效"的根因。改为 setExactAndAllowWhileIdle：即使 Doze 也
         * 按时唤醒。由于该 API 一次只触发一次，由 WatchdogReceiver 每次触发后
         * 重新调用本方法调度下一次，形成循环。
         */
        fun scheduleWatchdog(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = watchdogPendingIntent(context)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS,
                        pi
                    )
                } else {
                    @Suppress("DEPRECATION")
                    am.setExact(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS,
                        pi
                    )
                }
            } catch (_: Throwable) {
            }
        }

        /** 用户停止或卸载前取消 alarm，避免反复唤醒。 */
        fun cancelWatchdog(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            try {
                am.cancel(watchdogPendingIntent(context))
            } catch (_: Throwable) {
            }
        }

        private fun watchdogPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, WatchdogReceiver::class.java).apply {
                action = WatchdogReceiver.ACTION
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            return PendingIntent.getBroadcast(context, WATCHDOG_REQUEST_CODE, intent, flags)
        }

        /**
         * 拉起服务。Android 8+ 对后台 startService() 有限制：看门狗由 alarm 唤醒、
         * 开机自启由 BOOT_COMPLETED 唤醒，两种场景 app 都在后台，普通 startService
         * 会抛 IllegalStateException 而被静默吞掉——这正是"掉线后看门狗没生效"的根因。
         *
         * 优先用 Shizuku 的 shell uid 执行 `am startservice`：shell 属于特权 uid，
         * 不受后台服务限制，且不需要前台通知（符合低占用诉求）。无 Shizuku 时才
         * 回退普通 startService，并记录警告而非静默吞异常。
         */
        fun start(context: Context) {
            if (ShellExec.isAuthorized()) {
                val r = ShellExec.run(arrayOf(
                    "am", "startservice", "-n",
                    "${context.packageName}/${MonitorService::class.java.name}"
                ))
                if (r.exitCode == 0) return
                Log.w(TAG, "am startservice 失败(exit=${r.exitCode}): ${r.stderr}，回退 startService")
            }
            try {
                // Plain background service; no startForeground() and no notification.
                context.startService(Intent(context, MonitorService::class.java))
            } catch (e: IllegalStateException) {
                // 无 Shizuku 时，8+ 后台调用确实受限，如实记录，不再静默失败。
                Log.w(TAG, "后台 startService 受限且无 Shizuku 授权: ${e.message}")
            }
        }

        private const val TAG = "MonitorService"

        fun stop(context: Context) {
            context.startService(Intent(context, MonitorService::class.java).apply {
                action = ACTION_STOP
            })
        }
    }
}
