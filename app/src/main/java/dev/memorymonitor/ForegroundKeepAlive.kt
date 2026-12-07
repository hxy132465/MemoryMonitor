package dev.memorymonitor

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * 临时保活：通过 Shizuku 的 shell / root 权限，让指定应用在短时间内不容易被系统回收。
 *
 * 只使用真实存在、且 shell 权限确实可用的系统接口：
 *  1. Doze 白名单 `dumpsys deviceidle whitelist +<pkg>`（Android 6+；新版也可用
 *     `cmd deviceidle whitelist +<pkg>`，两种写法都会尝试）
 *     —— 由 DeviceIdleController 处理，要求 DEVICE_POWER，shell(uid 2000) 持有。
 *     效果：熄屏进入 Doze 时不被强制 idle，网络与后台任务不被切断。
 *  2. 活跃分组 `am set-standby-bucket <pkg> active`
 *     —— 要求 CHANGE_APP_IDLE_STATE，shell 持有。效果：不被 App Standby 降级限制。
 *  3. 标记活跃 `am set-inactive <pkg> false`
 *     —— 同上，阻止系统把该应用判定为闲置。
 *  4. root 模式额外：把该应用所有进程的 oom_score_adj 压到 [KEEP_OOM_ADJ]。
 *     这是唯一能直接影响 LMK 回收顺序的手段，ADB 模式下无权限。
 *
 * 明确的能力边界：ADB 模式（Shizuku 以 shell 身份运行，最常见）**改不了 oom_score_adj**，
 * 所以内存压力极大时 LMK 仍可能回收进程。本功能抑制的是「Doze / App Standby / 闲置判定
 * 导致的杀后台」，不是「绝对杀不掉」。这一点在 UI 与交付说明中都如实呈现，不夸大。
 *
 * 全部措施都是可逆的：生效前记录原来的 standby bucket 与该包是否本来就在白名单里，
 * 到期或手动取消时按原状还原，不会把应用永久留在白名单。
 */
object ForegroundKeepAlive {

    private const val TAG = "KeepAlive"
    private const val EXPIRY_REQUEST_CODE = 2001

    /** 默认保活时长（分钟）：10 分钟。设置页可改全局默认值，也可对单个应用配置。 */
    const val DEFAULT_MINUTES = Prefs.DEFAULT_KA_MINUTES

    /** 按设置解析某应用的保活时长：分应用配置优先，否则全局默认。 */
    fun minutesFor(context: Context, pkg: String): Int =
        Prefs(app(context)).keepAliveMinutesFor(pkg)
    /** 上限 24 小时，避免误操作留下长期状态。 */
    const val MAX_MINUTES = 24 * 60

    /** root 模式下压到的 oom_score_adj：低于普通应用（0~900），高于不可杀（-1000）。 */
    private const val KEEP_OOM_ADJ = -800

    /** AMS 在应用状态变化时会重算 oom_adj，root 模式下需要周期性重施。 */
    private const val OOM_REAPPLY_MS = 15_000L

    data class State(
        val pkg: String,
        val label: String,
        /** 到期时间戳（毫秒）；0 表示"直到手动取消"。 */
        val until: Long,
        /** 生效前该应用的 standby bucket 原始输出，用于取消时还原。 */
        val origBucket: String,
        /** 生效前该应用是否本来就在 Doze 白名单里；本来就是则取消时不动它。 */
        val wasWhitelisted: Boolean
    ) {
        val indefinite: Boolean get() = until <= 0L

        fun remainingMs(): Long =
            if (indefinite) 0L else (until - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    data class Outcome(
        val ok: Boolean,
        val message: String,
        val measures: List<String> = emptyList()
    )

    private var lastOomAt = 0L

    /** 撤销进行中标志，防止 tick 在撤销未完成时重复发起（跨线程，需 volatile）。 */
    @Volatile
    private var cancelling = false

    // ---- 状态读写 ----

    /** 已保存的状态，不看是否过期（撤销时必须能拿到原始信息）。 */
    fun stored(context: Context): State? {
        val p = Prefs(app(context))
        val pkg = p.keepAlivePkg
        if (pkg.isBlank()) return null
        return State(
            pkg = pkg,
            label = p.keepAliveLabel.ifBlank { pkg },
            until = p.keepAliveUntil,
            origBucket = p.keepAliveOrigBucket,
            wasWhitelisted = p.keepAliveWasWhitelisted
        )
    }

    /** 当前真正生效中的状态：已保存且未过期。 */
    fun active(context: Context): State? {
        val st = stored(context) ?: return null
        if (st.until > 0L && System.currentTimeMillis() >= st.until) return null
        return st
    }

    /** 剩余时间的展示文本：不定时显示「手动取消」，否则 mm:ss / h:mm。 */
    fun remainingText(st: State): String {
        if (st.indefinite) return "手动取消"
        val ms = st.remainingMs()
        val totalSec = (ms + 999) / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    // ---- 开启 ----

    /**
     * 对 [pkg] 开启临时保活。会阻塞（多次 shell 调用），必须在后台线程调用。
     *
     * @param minutes 时长；<=0 表示直到手动取消。
     */
    fun protect(context: Context, pkg: String, label: String, minutes: Int): Outcome {
        val app = app(context)
        if (pkg.isBlank()) return Outcome(false, "没有识别到应用包名")
        if (pkg == app.packageName) {
            return Outcome(false, "不能保护本应用自身，请先切换到要保护的应用")
        }
        if (!ShellExec.isAuthorized()) {
            return Outcome(false, "保活需要 Shizuku 授权")
        }

        // 切换目标：先把上一个收回，避免两条保活状态互相覆盖、还原信息丢失。
        val prev = stored(app)
        if (prev != null && prev.pkg != pkg) cancel(app)

        val prefs = Prefs(app)
        val origBucket = readBucket(pkg)
        val wasWhitelisted = isWhitelisted(pkg)
        val measures = mutableListOf<String>()
        val errors = mutableListOf<String>()

        // 每一步都用"事后实测"确认是否真的生效，而不是只看命令退出码——
        // 与项目里结束进程的判定口径保持一致（dumpsys/am 对不支持的参数
        // 也常常返回 0，只看退出码会虚报成功）。
        if (whitelistAdd(pkg, wasWhitelisted)) measures.add("Doze 白名单") else errors.add("白名单未生效")

        if (setBucket(pkg, "active", "10")) measures.add("活跃分组") else errors.add("活跃分组未生效")

        // set-inactive 没有可回读的状态，作为辅助措施：失败不阻断，也不虚报。
        ShellExec.run(arrayOf("am", "set-inactive", pkg, "false"))

        val isRoot = ProcessKiller.shizukuIsRoot()
        if (isRoot && applyOom(pkg)) measures.add("内存优先级(root)")

        if (measures.isEmpty()) {
            return Outcome(false, "保活失败：${errors.firstOrNull() ?: "系统不支持相关命令"}")
        }

        val until = if (minutes <= 0) 0L else
            System.currentTimeMillis() + minutes.coerceIn(1, MAX_MINUTES) * 60_000L

        prefs.setKeepAlive(pkg, label.ifBlank { pkg }, until, origBucket, wasWhitelisted)

        scheduleExpiry(app, until)

        val scope = if (isRoot) "Root 模式" else "ADB 模式（无法调内存优先级）"
        val timeText = if (until == 0L) "直到手动取消" else "${minutes.coerceIn(1, MAX_MINUTES)} 分钟"
        val partial = if (errors.isNotEmpty()) "（部分措施未生效）" else ""
        return Outcome(
            ok = true,
            message = "已保活 ${label.ifBlank { pkg }} · $timeText · $scope$partial",
            measures = measures
        )
    }

    /**
     * 延长当前保活的时长。
     *
     * 白名单 / 活跃分组 / oom 优先级已经生效，延长只需把到期时间往后推、
     * 并重设闹钟——不做任何重复 shell 命令，开销极低（不会碰采样频率）。
     *
     * @param extraMinutes 在当前剩余时间基础上追加的分钟数；<=0 表示改为不定时。
     */
    fun extend(context: Context, extraMinutes: Int): Outcome {
        val app = app(context)
        val st = stored(app) ?: return Outcome(false, "当前没有生效的保活")
        val prefs = Prefs(app)
        val now = System.currentTimeMillis()
        val newUntil = if (extraMinutes <= 0) 0L else {
            val base = if (st.until > now) st.until else now
            (base + extraMinutes.toLong() * 60_000L).coerceAtMost(now + MAX_MINUTES * 60_000L)
        }
        prefs.setKeepAlive(st.pkg, st.label, newUntil, st.origBucket, st.wasWhitelisted)
        scheduleExpiry(app, newUntil)
        val timeText = if (newUntil == 0L) "改为直到手动取消" else "剩余 ${remainingText(st.copy(until = newUntil))}"
        return Outcome(true, "已延长对 ${st.label} 的保活 · $timeText")
    }

    // ---- 取消 ----

    /** 撤销并把应用恢复到生效前的状态。会阻塞，必须在后台线程调用。 */
    fun cancel(context: Context): Outcome {
        val app = app(context)
        val st = stored(app) ?: return Outcome(false, "当前没有生效的保活")
        val prefs = Prefs(app)
        val measures = mutableListOf<String>()

        // 本来就是白名单里的应用：不要误删用户原有的设置。
        if (!st.wasWhitelisted && whitelistRemove(st.pkg)) measures.add("移除白名单")

        if (st.origBucket.isNotBlank()) {
            val ok = setBucket(st.pkg, bucketName(st.origBucket), bucketNumeric(st.origBucket))
            if (ok) measures.add("恢复分组")
        }

        if (ProcessKiller.shizukuIsRoot()) restoreOom(st.pkg)

        prefs.clearKeepAlive()
        cancelExpiry(app)
        lastOomAt = 0L

        return Outcome(true, "已取消对 ${st.label} 的保活", measures)
    }

    // ---- 周期维护（由 MonitorService 的采样 tick 驱动，幂等且极廉价）----

    /**
     * 检查到期并（root 模式）重施 oom 优先级。
     * 无保活状态时只是一次 SharedPreferences 读取，不影响采样频率。
     *
     * 注意：本方法由采样 tick 在主线程调用，而撤销/重施都要执行多条 shell 命令
     * （几十到几百毫秒），所以真正的 shell 动作一律丢到后台线程，绝不卡住悬浮窗。
     */
    fun tick(context: Context) {
        val app = app(context)
        val st = stored(app) ?: return
        val now = System.currentTimeMillis()

        if (st.until > 0L && now >= st.until) {
            // 防重入：撤销通常要几百毫秒，期间 tick 会再次看到"未清理"的状态。
            if (cancelling) return
            cancelling = true
            Log.i(TAG, "到期，自动撤销 ${st.pkg}")
            Thread {
                try {
                    cancel(app)
                } finally {
                    cancelling = false
                }
            }.start()
            return
        }

        if (ProcessKiller.shizukuIsRoot() && now - lastOomAt >= OOM_REAPPLY_MS) {
            lastOomAt = now
            val pkg = st.pkg
            Thread { applyOom(pkg) }.start()
        }
    }

    // ---- 到期闹钟：进程被杀后依然能撤销，避免状态残留 ----

    fun scheduleExpiry(context: Context, at: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        if (at <= 0L) {
            cancelExpiry(context)
            return
        }
        try {
            val pi = expiryIntent(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                @Suppress("DEPRECATION")
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "到期闹钟设置失败: ${t.message}")
            // 闹钟失败也不影响手动取消与 tick 兜底，如实记录不静默。
        }
    }

    fun cancelExpiry(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            am.cancel(expiryIntent(context))
        } catch (_: Throwable) {
        }
    }

    /**
     * 服务启动时补齐到期闹钟。若发现状态已过期却没被撤销（例如 ROM 清掉了
     * alarm、或进程长期不在），立即排一个马上触发的闹钟，让接收器尽快收尾，
     * 避免应用一直挂在白名单里白耗电。
     */
    fun ensureExpiry(context: Context) {
        val st = stored(context) ?: return
        if (st.until > 0L && System.currentTimeMillis() >= st.until) {
            scheduleExpiry(context, System.currentTimeMillis() + 1_000L)
            return
        }
        scheduleExpiry(context, st.until)
    }

    private fun expiryIntent(context: Context): PendingIntent {
        val intent = Intent(context, KeepAliveExpiryReceiver::class.java).apply {
            action = KeepAliveExpiryReceiver.ACTION
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(context, EXPIRY_REQUEST_CODE, intent, flags)
    }

    // ---- 系统命令辅助 ----

    private fun app(context: Context): Context = context.applicationContext ?: context

    /** `am get-standby-bucket` 的结果（提取其中的数字，10=active 20=working_set …）。 */
    private fun readBucket(pkg: String): String {
        val r = ShellExec.run(arrayOf("am", "get-standby-bucket", pkg))
        if (r.exitCode != 0) return ""
        val line = r.stdout.replace("\r", "").trim().lines().lastOrNull()?.trim().orEmpty()
        return Regex("\\d+").find(line)?.value ?: line.take(16)
    }

    /** 数字 bucket 转 `am set-standby-bucket` 接受的名字；未知值回落到 working_set。 */
    private fun bucketName(raw: String): String {
        return when (raw.trim().toIntOrNull()) {
            10 -> "active"
            20 -> "working_set"
            30 -> "frequent"
            40 -> "rare"
            45 -> "restricted"
            50 -> "never"
            else -> {
                val s = raw.trim().lowercase()
                if (s.matches(Regex("[a-z_]+"))) s else "working_set"
            }
        }
    }

    /** 名字对应的数值，用于部分 ROM 只接受数字的兜底重试。 */
    private fun bucketNumeric(raw: String): String = when (bucketName(raw)) {
        "active" -> "10"
        "working_set" -> "20"
        "frequent" -> "30"
        "rare" -> "40"
        "restricted" -> "45"
        "never" -> "50"
        else -> "20"
    }

    /**
     * 设置 standby bucket 并回读验证。
     * 不同 ROM 的 `am` 对「名字 / 数字」的接受度不一致，先语义名、再数值，
     * 最终以 `am get-standby-bucket` 的实际读数为准（不信任退出码）。
     */
    private fun setBucket(pkg: String, name: String, numeric: String): Boolean {
        if (readBucket(pkg) == numeric) return true
        ShellExec.run(arrayOf("am", "set-standby-bucket", pkg, name))
        if (readBucket(pkg) == numeric) return true
        ShellExec.run(arrayOf("am", "set-standby-bucket", pkg, numeric))
        return readBucket(pkg) == numeric
    }

    /**
     * 该包是否已在 Doze 白名单里。
     * 优先 `dumpsys deviceidle whitelist`（Android 6 起就支持），
     * 读不到再用 Android 9+ 的 `cmd deviceidle whitelist`。
     * 输出形如 `system,com.foo,1000` / `user,com.foo,10123`。
     */
    private fun isWhitelisted(pkg: String): Boolean {
        val d = ShellExec.run(arrayOf("dumpsys", "deviceidle", "whitelist"))
        if (matchesWhitelist(d.stdout, pkg)) return true
        val c = ShellExec.run(arrayOf("cmd", "deviceidle", "whitelist"))
        return matchesWhitelist(c.stdout, pkg)
    }

    private fun matchesWhitelist(out: String, pkg: String): Boolean =
        out.replace("\r", "").lines().any { line ->
            line.contains(",$pkg,") || line.trim().endsWith(",$pkg")
        }

    /** 加入白名单，并用"能否读到"验证；dumpsys 与 cmd 两种写法都试。 */
    private fun whitelistAdd(pkg: String, alreadyThere: Boolean): Boolean {
        if (alreadyThere || isWhitelisted(pkg)) return true
        ShellExec.run(arrayOf("dumpsys", "deviceidle", "whitelist", "+$pkg"))
        if (isWhitelisted(pkg)) return true
        ShellExec.run(arrayOf("cmd", "deviceidle", "whitelist", "+$pkg"))
        return isWhitelisted(pkg)
    }

    /** 移出白名单，同样以实测为准；已经不在名单里视为成功（幂等）。 */
    private fun whitelistRemove(pkg: String): Boolean {
        if (!isWhitelisted(pkg)) return true
        ShellExec.run(arrayOf("dumpsys", "deviceidle", "whitelist", "-$pkg"))
        if (!isWhitelisted(pkg)) return true
        ShellExec.run(arrayOf("cmd", "deviceidle", "whitelist", "-$pkg"))
        return !isWhitelisted(pkg)
    }

    /** root 模式：把该包所有进程的 oom_score_adj 压低。 */
    private fun applyOom(pkg: String): Boolean {
        val out = ShellExec.run(arrayOf("pidof", pkg)).stdout
        val pids = out.split(Regex("\\s+")).mapNotNull { it.trim().toIntOrNull() }
        if (pids.isEmpty()) return false
        var any = false
        for (pid in pids) {
            val r = ShellExec.run(arrayOf("sh", "-c", "echo $KEEP_OOM_ADJ > /proc/$pid/oom_score_adj"))
            if (r.exitCode == 0) any = true
        }
        return any
    }

    /** root 模式：恢复到系统默认可管理的水平（0 会让 AMS 重新接管）。 */
    private fun restoreOom(pkg: String) {
        val out = ShellExec.run(arrayOf("pidof", pkg)).stdout
        val pids = out.split(Regex("\\s+")).mapNotNull { it.trim().toIntOrNull() }
        for (pid in pids) {
            ShellExec.run(arrayOf("sh", "-c", "echo 0 > /proc/$pid/oom_score_adj"))
        }
    }
}
