package dev.memorymonitor

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 主界面：一屏内完成「看内存 + 清理」。
 *
 * 信息层级（从使用角度重排）：
 *  1. 内存仪表盘 —— 打开就能读懂当前占用
 *  2. 启动/停止悬浮窗 —— 核心开关
 *  3. 一键清理（直接执行并报结果）/ 自定义清理（进勾选标签）
 *  4. 工具 —— 进程与清理、Shell 终端
 *  5. Shizuku 状态（可点授权）
 *  6. 设置（默认折叠，见 [SettingsPanel]）
 *
 * 命名统一为「内存清理」，不再有清理列表 / 清理进程 / 清理系统进程多种叫法。
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private val handler = Handler(Looper.getMainLooper())
    private var previewTick: Runnable? = null

    private lateinit var tvPercent: TextView
    private lateinit var bar: ProgressBar
    private lateinit var tvDetail: TextView
    private lateinit var btnToggle: Button
    private lateinit var btnPermission: Button
    private lateinit var tvStatus: TextView
    private lateinit var btnOneTap: Button
    private lateinit var tvCleanResult: TextView
    private lateinit var btnSettings: TextView
    private lateinit var settingsPanel: SettingsPanel
    private lateinit var tvShizukuStatus: TextView
    private lateinit var tvKeepAlive: TextView
    private var lastKeepAliveText = ""

    private var cleaning = false
    // 百分比数字只在首屏滚动一次，后续每秒刷新直接 setText，不重复动画。
    private var firstDashboardRender = true

    // 授权结果回来后立即刷新状态行，不必等下一次 onResume。
    private val permissionListener = rikka.shizuku.Shizuku.OnRequestPermissionResultListener { _, _ ->
        runOnUiThread { updateShizukuStatus() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        ShellExec.addPermissionListener(permissionListener)
        setContentView(buildUi())
        checkPermissions()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        startPreview()
    }

    override fun onPause() {
        super.onPause()
        stopPreview()
    }

    override fun onDestroy() {
        ShellExec.removePermissionListener(permissionListener)
        stopPreview()
        super.onDestroy()
    }

    // ---- 布局 ----

    private fun buildUi(): View {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F5F5F5"))
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(20), px(20), px(36))
        }
        scroll.addView(content, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(scroll, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        // 1. 内存仪表盘
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = px(14).toFloat()
            }
            setPadding(px(18), px(16), px(18), px(16))
        }
        tvPercent = TextView(this).apply {
            text = "--%"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
            setTextColor(Color.parseColor("#2E7D32"))
            typeface = Typeface.DEFAULT_BOLD
        }
        card.addView(tvPercent)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, px(8)
            ).apply { topMargin = px(8) }
            progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#2E7D32"))
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#E8E8E8"))
        }
        card.addView(bar)
        tvDetail = TextView(this).apply {
            text = "读取中…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#616161"))
            setLineSpacing(px(3).toFloat(), 1f)
            setPadding(0, px(10), 0, 0)
        }
        card.addView(tvDetail)
        content.addView(card, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        (card.layoutParams as LinearLayout.LayoutParams).bottomMargin = px(14)

        // 2. 启停悬浮窗
        btnToggle = Button(this).apply {
            text = "启动悬浮窗"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#2E7D32"))
                cornerRadius = px(10).toFloat()
            }
            setOnClickListener { onToggleClick() }
        }
        content.addView(btnToggle, LP())

        tvStatus = TextView(this).apply {
            text = ""
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#757575"))
            gravity = Gravity.CENTER
            setPadding(0, px(6), 0, px(4))
        }
        content.addView(tvStatus, LP())

        btnPermission = Button(this).apply {
            text = "授予悬浮窗权限（必须）"
            textSize = 14f
            setOnClickListener { requestOverlayPermission() }
        }
        content.addView(btnPermission, LP())
        bottomMargin(btnPermission, px(4))

        // 3. 一键清理 + 自定义清理
        btnOneTap = Button(this).apply {
            text = "一键清理"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#6A1B9A"))
                cornerRadius = px(10).toFloat()
            }
            setOnClickListener { oneTapClean() }
        }
        content.addView(btnOneTap, LP())
        topMargin(btnOneTap, px(12))

        val custom = TextView(this).apply {
            text = "自定义清理（勾选要清理的应用）›"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#6A1B9A"))
            gravity = Gravity.CENTER
            setPadding(0, px(10), 0, 0)
            setOnClickListener {
                startActivity(ProcessListActivity.intentFor(this@MainActivity, ProcessListActivity.TAB_CLEAN))
            }
        }
        content.addView(custom, LP())

        tvCleanResult = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#2E7D32"))
            gravity = Gravity.CENTER
            setPadding(0, px(6), 0, 0)
            visibility = View.GONE
        }
        content.addView(tvCleanResult, LP())

        // 3.5 临时保活状态卡：有生效中的保活时显示目标与倒计时，点一下取消。
        // 开启动作放在悬浮窗 / 进程详情里——主界面前台就是本应用自身，
        // 在这里"保护当前应用"只会锁到自己，反而误导。
        tvKeepAlive = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#37474F"))
            setPadding(px(14), px(12), px(14), px(12))
            setLineSpacing(px(2).toFloat(), 1f)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = px(12).toFloat()
            }
            setOnClickListener { onKeepAliveClick() }
        }
        content.addView(tvKeepAlive, LP())
        topMargin(tvKeepAlive, px(14))
        renderKeepAlive()

        // 4. 工具
        content.addView(sectionTitle("工具"))
        val toolsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnProcesses = toolButton("进程与清理") {
            startActivity(ProcessListActivity.intentFor(this@MainActivity, ProcessListActivity.TAB_ALL))
        }
        val btnTerminal = toolButton("Shell 终端") {
            startActivity(Intent(this@MainActivity, TerminalActivity::class.java))
        }
        toolsRow.addView(btnProcesses, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        (btnProcesses.layoutParams as LinearLayout.LayoutParams).rightMargin = px(6)
        toolsRow.addView(btnTerminal, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(toolsRow, LP())

        // 5. Shizuku 状态（可点）
        tvShizukuStatus = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#616161"))
            setPadding(0, px(12), 0, px(2))
            setOnClickListener { onShizukuClick() }
        }
        content.addView(tvShizukuStatus, LP())

        // 6. 设置（默认折叠）
        btnSettings = TextView(this).apply {
            text = "设置  ▾"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.parseColor("#212121"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, px(18), 0, px(10))
            setOnClickListener {
                val open = settingsPanel.visibility != View.VISIBLE
                settingsPanel.visibility = if (open) View.VISIBLE else View.GONE
                text = if (open) "设置  ▴" else "设置  ▾"
            }
        }
        content.addView(btnSettings, LP())

        settingsPanel = SettingsPanel(this, prefs) { notifySettings() }
        content.addView(settingsPanel, LP())

        // 首屏一次性入场：可见卡片/按钮依次淡入上移，间隔 45ms。
        // 只在 onCreate 构建时播放一次；GONE 的项（权限按钮、结果、设置面板）不参与，
        // 避免稍后变可见时残留 alpha。系统关动画时 Anim 内部直接跳过。
        content.post {
            var order = 0
            for (i in 0 until content.childCount) {
                val child = content.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                Anim.fadeInUp(child, order * 45L)
                order++
            }
        }

        return root
    }

    private fun LP() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun topMargin(v: View, px: Int) {
        (v.layoutParams as? LinearLayout.LayoutParams)?.topMargin = px
    }

    private fun bottomMargin(v: View, px: Int) {
        (v.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = px
    }

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(Color.parseColor("#212121"))
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(20), 0, dp(10))
    }

    private fun toolButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.parseColor("#37474F"))
            cornerRadius = dp(10).toFloat()
        }
        setOnClickListener { onClick() }
    }

    // ---- 行为 ----

    /**
     * 一键清理：按当前记忆的勾选（默认全选安全项）直接执行，不跳页；
     * 完成后在原地显示「清理 N 项，释放 X」。需要精细控制走「自定义清理」。
     */
    private fun oneTapClean() {
        if (cleaning) return
        if (!ShellExec.isAuthorized()) {
            Toast.makeText(this, "清理需要 Shizuku 授权", Toast.LENGTH_LONG).show()
            requestShizuku()
            return
        }
        cleaning = true
        btnOneTap.isEnabled = false
        btnOneTap.text = "清理中…"
        tvCleanResult.visibility = View.GONE
        Thread {
            try {
                val snap = RedundantCleaner.preview(this)
                val result = RedundantCleaner.cleanSnapshot(snap)
                handler.post {
                    if (isFinishing || isDestroyed) return@post
                    cleaning = false
                    btnOneTap.isEnabled = true
                    btnOneTap.text = "一键清理"
                    tvCleanResult.text = result.summary
                    tvCleanResult.visibility = View.VISIBLE
                    Anim.fadeInUp(tvCleanResult)
                }
            } catch (_: Throwable) {
                handler.post {
                    if (isFinishing || isDestroyed) return@post
                    cleaning = false
                    btnOneTap.isEnabled = true
                    btnOneTap.text = "一键清理"
                    tvCleanResult.text = "清理失败，请重试"
                    tvCleanResult.visibility = View.VISIBLE
                    Anim.fadeInUp(tvCleanResult)
                }
            }
        }.start()
    }

    private fun onShizukuClick() {
        when {
            ShellExec.isAuthorized() -> Toast.makeText(this, "Shizuku 已授权", Toast.LENGTH_SHORT).show()
            ShellExec.isShizukuAvailable() -> requestShizuku()
            else -> Toast.makeText(this, "请先安装 Shizuku Manager", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestShizuku() {
        if (ShellExec.isShizukuAvailable()) {
            ShellExec.requestPermission(4002)
        } else {
            Toast.makeText(this, "未检测到 Shizuku，请先安装 Shizuku Manager", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateShizukuStatus() {
        if (!::tvShizukuStatus.isInitialized) return
        val keep = if (MonitorServiceHolder.running) " · ${ShizukuKeepAlive.lastStatus}" else ""
        tvShizukuStatus.text = when {
            ShellExec.isAuthorized() -> "Shizuku：已授权（可清理 / 结束进程）$keep"
            ShellExec.isShizukuAvailable() -> "Shizuku：已安装，未授权 · 点此授权$keep"
            else -> "Shizuku：未安装（功能受限）· 点此了解$keep"
        }
    }

    private fun requestOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            try {
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "无法打开权限设置", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "悬浮窗权限已授予", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkPermissions() {
        if (!Settings.canDrawOverlays(this)) requestOverlayPermission()
    }

    private fun onToggleClick() {
        if (MonitorServiceHolder.running) {
            prefs.monitorEnabled = false
            MonitorService.stop(this)
            MonitorServiceHolder.running = false
            Toast.makeText(this, "已停止", Toast.LENGTH_SHORT).show()
        } else {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                requestOverlayPermission()
                return
            }
            MonitorService.start(this)
            MonitorServiceHolder.running = true
            Toast.makeText(this, "已启动", Toast.LENGTH_SHORT).show()
        }
        refreshStatus()
    }

    private fun notifySettings() {
        // 只有服务真正在运行时才转发设置变更，避免创建空壳服务常驻。
        if (!MonitorServiceHolder.running) return
        val intent = Intent(this, MonitorService::class.java).apply {
            action = MonitorService.ACTION_REFRESH_SETTINGS
        }
        try {
            startService(intent)
        } catch (_: Exception) {
        }
    }

    private fun refreshStatus() {
        val running = MonitorServiceHolder.running
        btnToggle.text = if (running) "停止悬浮窗" else "启动悬浮窗"
        (btnToggle.background as? android.graphics.drawable.GradientDrawable)?.setColor(
            Color.parseColor(if (running) "#C62828" else "#2E7D32")
        )
        val overlayOk = Settings.canDrawOverlays(this)
        btnPermission.visibility = if (overlayOk) View.GONE else View.VISIBLE
        tvStatus.text = if (running) "● 运行中 — 悬浮窗正在显示（无前台通知）" else "○ 未运行"
        updateShizukuStatus()
    }

    // ---- 仪表盘 ----

    private fun startPreview() {
        stopPreview()
        val tick = object : Runnable {
            override fun run() {
                try {
                    renderDashboard(MemoryReader.read(this@MainActivity))
                } catch (_: Throwable) {
                }
                renderKeepAlive()
                handler.postDelayed(this, 1000)
            }
        }
        previewTick = tick
        handler.post(tick)
    }

    private fun stopPreview() {
        previewTick?.let { handler.removeCallbacks(it) }
        previewTick = null
    }

    private fun renderDashboard(info: MemInfo) {
        if (firstDashboardRender) {
            firstDashboardRender = false
            Anim.countUpPercent(tvPercent, info.usedPercent)
        } else {
            tvPercent.text = "${info.usedPercent}%"
        }
        val color = when {
            info.usedPercent >= prefs.warnThreshold -> Color.parseColor("#E53935")
            info.usedPercent >= 70 -> Color.parseColor("#FB8C00")
            else -> Color.parseColor("#2E7D32")
        }
        tvPercent.setTextColor(color)
        bar.progress = info.usedPercent
        bar.progressTintList = android.content.res.ColorStateList.valueOf(color)

        val sb = StringBuilder()
        sb.append("已用 ").append(MemoryReader.formatKb(info.usedKb))
        sb.append(" / ").append(MemoryReader.formatKb(info.totalKb))
        sb.append("\n可用 ").append(MemoryReader.formatKb(info.availableKb))
        sb.append(" · 缓存 ").append(MemoryReader.formatKb(info.cachedKb))
        if (info.swapTotalKb > 0) {
            sb.append("\nSwap ").append(MemoryReader.formatKb(info.swapUsedKb))
            sb.append(" / ").append(MemoryReader.formatKb(info.swapTotalKb))
        }
        tvDetail.text = sb.toString()
    }

    // ---- 临时保活 ----

    /** 状态卡：倒计时随仪表盘每秒刷新；文本未变化时不碰 View。 */
    private fun renderKeepAlive() {
        if (!::tvKeepAlive.isInitialized) return
        val st = ForegroundKeepAlive.active(this)
        val text = if (st == null) {
            "🛡 临时保活：未开启\n在悬浮窗点「保护当前应用」，或在进程详情里对任一应用开启（默认 30 分钟）"
        } else {
            val mode = if (ProcessKiller.shizukuIsRoot()) "Root" else "ADB"
            "🛡 保活中：${st.label} · 剩 ${ForegroundKeepAlive.remainingText(st)}\n$mode 模式 · 点此取消"
        }
        if (text == lastKeepAliveText) return
        lastKeepAliveText = text
        tvKeepAlive.text = text
        (tvKeepAlive.background as? android.graphics.drawable.GradientDrawable)?.setColor(
            Color.parseColor(if (st == null) "#FFFFFF" else "#E8F5E9")
        )
    }

    private fun onKeepAliveClick() {
        val st = ForegroundKeepAlive.active(this)
        if (st == null) {
            Toast.makeText(
                this,
                "请在悬浮窗点「保护当前应用」，或在进程详情里对应用开启",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        Thread {
            val r = ForegroundKeepAlive.cancel(this)
            handler.post {
                if (isFinishing || isDestroyed) return@post
                lastKeepAliveText = ""
                renderKeepAlive()
                Toast.makeText(this, r.message, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }
}

/** Tracks service running state in-process (cheap, avoids binding). */
object MonitorServiceHolder {
    @Volatile
    var running: Boolean = false
}
