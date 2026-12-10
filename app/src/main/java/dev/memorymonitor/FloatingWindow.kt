package dev.memorymonitor

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * The draggable overlay. Built entirely from framework views to keep memory low.
 * All visual settings (size, opacity, bar, position) can be re-applied at runtime
 * via [applySettings] without recreating the window.
 *
 * 清理功能就地内嵌：点「⚡清理进程」在展开面板里勾选 + 清理，不跳转任何页面。
 * 列表 View 固定上限复用、扫描/清理只在用户主动触发时于短生命周期线程执行，
 * 不新增常驻服务或定时器，保持低占用。
 */
class FloatingWindow(
    private val context: Context,
    private val onClose: () -> Unit
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = Prefs(context)
    private val handler = Handler(Looper.getMainLooper())

    private var root: LinearLayout? = null
    private var tvPercent: TextView? = null
    private var tvSummary: TextView? = null
    private var tvUsage: TextView? = null
    private var lastUsageText = ""
    private var usageTickCount = 0   // 悬浮窗降频：每 3 轮采样读一次，控制 app 自身开销
    private var bar: ProgressBar? = null
    private var detailBox: LinearLayout? = null
    private var tvDetail: TextView? = null
    private var btnClean: TextView? = null
    private var btnProtect: TextView? = null
    private var lastProtectText = ""
    private var expanded = false
    private var added = false
    private var lastInfo: MemInfo? = null
    private var lastPercent = -1
    private var lastSummary = ""
    private var lastDetail = ""

    // ---- 就地清理面板 ----
    private var cleanPanel: LinearLayout? = null
    private var tvCleanStatus: TextView? = null
    private var listBox: LinearLayout? = null
    private var listScroll: ScrollView? = null
    private var tvCleanStats: TextView? = null
    private var btnSelectAll: TextView? = null
    private var btnRefreshClean: TextView? = null
    private var cbRemember: CheckBox? = null
    private var btnDoClean: TextView? = null

    private val cleanRows = mutableListOf<CleanRow>()
    private var cleanItems = listOf<ProcScanner.Proc>()
    private val selection = mutableMapOf<String, Boolean>()
    // 展开后的进程/线程数据：仅用户点开某应用时按需加载，折叠或刷新即丢弃，不常驻。
    private val expandedKeys = mutableSetOf<String>()
    private val treeCache = mutableMapOf<String, List<ProcScanner.ProcInfo>>()
    // 每个 key 的树视图只淡入一次（数据到达那次），后续勾选/刷新重建不再动画，避免闪烁。
    private val treeAnimated = mutableSetOf<String>()
    private var treeGen = 0
    private var cleanPanelVisible = false
    // 侧滑露出选项：同一时刻只允许一行打开，打开新行会自动收起旧行。
    private var openReveal: SwipeReveal? = null
    private var scanning = false
    private var cleaning = false
    // 上次成功扫描候选的时刻：面板反复展开/收起、短时间重复点击时直接复用，
    // 不再每次都跑一遍扫描（用户看到的"点清理就重新加载"就是这个）。
    private var cleanScannedAt = 0L
    // 代际号：清理后自增，让仍在途的旧扫描结果自动作废，不会把已清理项刷回来。
    private var cleanGeneration = 0

    private val params = WindowManager.LayoutParams().apply {
        type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        format = PixelFormat.TRANSLUCENT
        gravity = Gravity.TOP or Gravity.START
        width = WindowManager.LayoutParams.WRAP_CONTENT
        height = WindowManager.LayoutParams.WRAP_CONTENT
    }

    fun show() {
        if (added) return
        root = buildView()
        // Initial expand state comes from the preference, set ONCE here.
        expanded = prefs.defaultExpanded
        try {
            wm.addView(root, params)
            added = true
            applySettings()
        } catch (_: Exception) {
            root = null
        }
    }

    fun hide() {
        if (!added) return
        handler.removeCallbacksAndMessages(null)
        scanning = false
        cleaning = false
        try {
            root?.let { wm.removeView(it) }
        } catch (_: Exception) {
        }
        added = false
        clearRefs()
    }

    private fun clearRefs() {
        // 先释放行 View 与展开树（含 removeAllViews），再断开窗口根引用。
        releaseCleanViews()
        root = null
        tvPercent = null
        tvSummary = null
        tvUsage = null
        lastUsageText = ""
        usageTickCount = 0
        bar = null
        detailBox = null
        tvDetail = null
        btnClean = null
        btnProtect = null
        lastProtectText = ""
        cleanPanel = null
        tvCleanStatus = null
        listBox = null
        tvCleanStats = null
        btnSelectAll = null
        btnRefreshClean = null
        cbRemember = null
        btnDoClean = null
        cleanItems = emptyList()
        selection.clear()
        cleanPanelVisible = false
        lastInfo = null
        lastPercent = -1
        lastSummary = ""
        lastDetail = ""
    }

    fun isShowing(): Boolean = added

    /** Re-read all preferences and apply them to the live overlay immediately. */
    fun applySettings() {
        if (!added) return
        val scale = prefs.windowScale / 100f
        val padding = (10 * scale).toInt()

        // Background with configurable opacity
        val alpha = (prefs.opacity.coerceIn(20, 100) * 255 / 100)
        val bgColor = Color.argb(alpha, 32, 32, 32)
        root?.background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp((14 * scale).toInt()).toFloat()
            setStroke(dp(1), Color.parseColor("#33FFFFFF"))
        }
        root?.setPadding(padding, dp((8 * scale).toInt()), padding, dp((8 * scale).toInt()))

        // Font sizes
        tvPercent?.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f * scale)
        tvSummary?.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f * scale)
        tvSummary?.setPadding(dp((8 * scale).toInt()), 0, dp((20 * scale).toInt()), 0)
        tvDetail?.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f * scale)
        tvDetail?.setLineSpacing(dp((2 * scale).toInt()).toFloat(), 1f)

        // Progress bar visibility + height + tint
        bar?.visibility = if (prefs.showBar) View.VISIBLE else View.GONE
        val barLp = bar?.layoutParams as? LinearLayout.LayoutParams
        barLp?.height = dp((6 * scale).toInt())
        bar?.layoutParams = barLp
        tintBar(if (lastPercent >= prefs.warnThreshold) COLOR_HIGH else COLOR_OK)

        // Keep the CURRENT expanded state — do NOT reset it from defaultExpanded
        // here. Resetting it used to collapse the panel (and re-scan, wiping the
        // clean result) every time any setting was re-applied.
        detailBox?.visibility = if (expanded) View.VISIBLE else View.GONE
        lastDetail = "" // force detail re-render

        // Re-dock after layout settles so size/expand changes keep the window on screen.
        root?.post { applyPosition() }
        lastPercent = -1 // force percent color re-render

    }

    /** Compute x/y from the docking preset, or restore the remembered custom position. */
    private fun applyPosition() {
        if (!added) return
        val screen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds
        } else {
            @Suppress("DEPRECATION")
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getMetrics(dm)
            android.graphics.Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
        val w = root?.width?.takeIf { it > 0 }?.let { it } ?: dp(150)
        val h = root?.height?.takeIf { it > 0 }?.let { it } ?: dp(70)
        val margin = dp(12)

        // Clamp helper: keep the window inside the screen. 顶部不再强制留状态栏
        // 高度——窗口可以一直拖到屏幕最上沿（y = 0）。
        fun clampX(x: Int) = x.coerceIn(0, (screen.width() - w - margin).coerceAtLeast(0))
        fun clampY(y: Int) = y.coerceIn(0, (screen.height() - h - margin).coerceAtLeast(0))

        when (prefs.positionPreset) {
            Prefs.PRESET_TOP_LEFT -> {
                params.gravity = Gravity.TOP or Gravity.START
                params.x = clampX(margin)
                params.y = dp(90)
            }
            Prefs.PRESET_TOP_RIGHT -> {
                params.gravity = Gravity.TOP or Gravity.START
                params.x = clampX(screen.width() - w - margin)
                params.y = dp(90)
            }
            Prefs.PRESET_BOTTOM_LEFT -> {
                params.gravity = Gravity.TOP or Gravity.START
                params.x = clampX(margin)
                params.y = clampY(screen.height() - h - margin)
            }
            Prefs.PRESET_BOTTOM_RIGHT -> {
                params.gravity = Gravity.TOP or Gravity.START
                params.x = clampX(screen.width() - w - margin)
                params.y = clampY(screen.height() - h - margin)
            }
            else -> {
                params.gravity = Gravity.TOP or Gravity.START
                params.x = clampX(prefs.posX)
                params.y = clampY(prefs.posY)
            }
        }
        // 统一兜底：无论来自预设、记忆位置还是展开后重新贴边，都再过一遍
        // 屏幕范围限制，确保窗口始终完整可见、不压状态栏。
        val safe = clampWindowPos(params.x, params.y)
        params.x = safe[0]
        params.y = safe[1]
        try { wm.updateViewLayout(root, params) } catch (_: Exception) {}
    }

    fun update(info: MemInfo) {
        if (!added) return
        lastInfo = info
        val pct = info.usedPercent
        val color = if (pct >= prefs.warnThreshold) COLOR_HIGH else COLOR_OK

        if (pct != lastPercent) {
            tvPercent?.apply {
                text = "$pct%"
                setTextColor(color)
            }
            bar?.progress = pct
            tintBar(color)
            lastPercent = pct
        }

        val summary = "已用 ${MemoryReader.formatKb(info.usedKb)} / ${MemoryReader.formatKb(info.totalKb)}"
        if (summary != lastSummary) {
            tvSummary?.text = summary
            lastSummary = summary
        }

        val sb = StringBuilder()
        sb.append("可用  ").append(MemoryReader.formatKb(info.availableKb)).append('\n')
        sb.append("缓存  ").append(MemoryReader.formatKb(info.cachedKb)).append('\n')
        sb.append("空闲  ").append(MemoryReader.formatKb(info.freeKb))
        if (prefs.showSwap && info.swapTotalKb > 0) {
            sb.append('\n').append("Swap  ")
                .append(MemoryReader.formatKb(info.swapUsedKb))
                .append(" / ")
                .append(MemoryReader.formatKb(info.swapTotalKb))
        }
        val detail = sb.toString()
        if (detail != lastDetail) {
            tvDetail?.text = detail
            lastDetail = detail
        }
        // 跟随采样节奏（默认 2s）刷新倒计时；文本未变时不做任何 View 操作。
        refreshProtect()
        refreshUsage()
    }

    /**
     * 全设备 CPU 占用 / GPU 频率：在 update 的采样节奏上起一次性后台线程读 sysfs，
     * 回主线程更新。GpuReader 内部有 350ms 节流与差值基线，重复调用开销很小；
     * 文本未变时不碰 View。读不到 GPU 时如实显示「不支持」，不造假。
     */
    private fun refreshUsage() {
        // 悬浮窗以低占用为先：每 3 轮采样（默认约 6s）才读一次 sysfs。
        // 首次（tickCount==0）立即读，让占用行尽快有值。
        if (usageTickCount++ % 3 != 0) return
        Thread {
            val u = GpuReader.sample()
            val cpu = u.cpuPercent?.let { String.format("%.0f%%", it) } ?: "--%"
            val gpu = u.gpuFreqMhz?.let { "${it}MHz" } ?: "不支持"
            val text = "CPU $cpu · GPU $gpu（全设备）"
            handler.post {
                if (!added || text == lastUsageText) return@post
                tvUsage?.text = text
                lastUsageText = text
            }
        }.start()
    }

    /** 保活按钮文案与配色：未开启是灰色引导，生效中是绿色倒计时。 */
    private fun refreshProtect() {
        val btn = btnProtect ?: return
        val st = ForegroundKeepAlive.active(context)
        val cfg = Prefs(context.applicationContext)
        val defMin = cfg.keepAliveMinutes
        val defText = if (defMin <= 0) "不定时" else "$defMin 分钟"
        val text = if (st == null) {
            "🛡 保护当前应用 $defText（长按=不定时）"
        } else {
            "🛡 ${st.label} · 剩 ${ForegroundKeepAlive.remainingText(st)}（点取消·长按延长）"
        }
        if (text == lastProtectText) return
        lastProtectText = text
        btn.text = text
        btn.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (st == null) "#455A64" else "#2E7D32"))
            cornerRadius = dp(4).toFloat()
        }
    }

    /**
     * 开启 / 取消 / 延长临时保活。
     * - 未生效：单击=按配置时长保活，长按=不定时。
     * - 已生效：单击=取消，长按=延长（追加该应用配置的时长）。
     */
    private fun onProtectClick(indefinite: Boolean = false) {
        if (!added) return
        if (!ShellExec.isAuthorized()) {
            Toast.makeText(context, "保活需要 Shizuku 授权", Toast.LENGTH_LONG).show()
            return
        }
        val active = ForegroundKeepAlive.active(context)
        if (active != null) {
            // 已生效时长按 = 延长：只推后到期并重设闹钟，不重跑 shell 命令。
            if (indefinite) {
                val extra = Prefs(context.applicationContext).keepAliveMinutesFor(active.pkg)
                btnProtect?.text = "延长中…"
                lastProtectText = "延长中…"
                Thread {
                    val r = ForegroundKeepAlive.extend(context, extra)
                    handler.post {
                        if (!added) return@post
                        lastProtectText = ""
                        refreshProtect()
                        Toast.makeText(context, r.message, Toast.LENGTH_SHORT).show()
                    }
                }.start()
                return
            }
            // 已生效时单击 = 取消
            btnProtect?.text = "取消中…"
            lastProtectText = "取消中…"
            Thread {
                val r = ForegroundKeepAlive.cancel(context)
                handler.post {
                    if (!added) return@post
                    lastProtectText = ""
                    refreshProtect()
                    Toast.makeText(context, r.message, Toast.LENGTH_SHORT).show()
                }
            }.start()
            return
        }

        // ignoreCache=true：绕开 3 秒前台包缓存，确保锁定的是"现在"的前台，
        // 而不是上一次扫描时（比如清理面板刷新时）留下的旧值。
        // dumpsys 较慢，必须放在后台线程，否则会卡住悬浮窗的主线程。
        btnProtect?.text = "设置中…"
        lastProtectText = "设置中…"
        Thread {
            val fg = ProcScanner.foregroundPackage(ignoreCache = true)
            if (fg.isNullOrBlank() || fg == context.packageName) {
                handler.post {
                    if (!added) return@post
                    lastProtectText = ""
                    refreshProtect()
                    Toast.makeText(context, "请先切换到要保护的应用，再点这里", Toast.LENGTH_LONG).show()
                }
                return@Thread
            }
            val minutes = if (indefinite) 0 else ForegroundKeepAlive.minutesFor(context, fg)
            val r = ForegroundKeepAlive.protect(context, fg, appLabel(fg), minutes)
            handler.post {
                if (!added) return@post
                lastProtectText = ""
                refreshProtect()
                Toast.makeText(context, r.message, Toast.LENGTH_LONG).show()
                root?.post { applyPosition() }
            }
        }.start()
    }

    /**
     * 清理列表保活动作：长按=按配置时长直接保活；侧滑菜单可选指定时长 / 不定时 / 延长 / 取消。
     * 与悬浮窗保活按钮、全部进程页共用 ForegroundKeepAlive。
     *
     * @param mode protect=新开/切换，extend=延长，cancel=取消当前保活
     * @param minutes <=0 表示不定时（直到手动取消）
     */
    private fun keepAliveAction(
        pkg: String, label: String,
        mode: KeepMode = KeepMode.PROTECT,
        minutes: Int = ForegroundKeepAlive.minutesFor(context, pkg)
    ) {
        if (!added) return
        if (!ShellExec.isAuthorized()) {
            Toast.makeText(context, "保活需要 Shizuku 授权", Toast.LENGTH_LONG).show()
            return
        }
        if (mode != KeepMode.CANCEL && pkg == context.packageName) {
            Toast.makeText(context, "不能保护本应用自身", Toast.LENGTH_SHORT).show()
            return
        }
        when (mode) {
            KeepMode.CANCEL -> {
                Thread {
                    val r = ForegroundKeepAlive.cancel(context)
                    handler.post {
                        if (!added) return@post
                        Toast.makeText(context, r.message, Toast.LENGTH_SHORT).show()
                        renderRows()
                    }
                }.start()
            }
            KeepMode.EXTEND -> {
                Thread {
                    val r = ForegroundKeepAlive.extend(context, minutes)
                    handler.post {
                        if (!added) return@post
                        Toast.makeText(context, r.message, Toast.LENGTH_SHORT).show()
                        renderRows()
                    }
                }.start()
            }
            KeepMode.PROTECT -> {
                Toast.makeText(context, "正在保活 $label…", Toast.LENGTH_SHORT).show()
                Thread {
                    val r = ForegroundKeepAlive.protect(context, pkg, label, minutes)
                    handler.post {
                        if (!added) return@post
                        Toast.makeText(context, r.message, Toast.LENGTH_LONG).show()
                        renderRows()
                    }
                }.start()
            }
        }
    }

    private enum class KeepMode { PROTECT, EXTEND, CANCEL }

    /** 长按：若已是当前保活目标则延长，否则按配置时长直接保活。 */
    private fun keepAliveBySwipe(pkg: String, label: String) {
        val cur = ForegroundKeepAlive.active(context)
        if (cur != null && cur.pkg == pkg) {
            keepAliveAction(pkg, label, KeepMode.EXTEND,
                Prefs(context.applicationContext).keepAliveMinutesFor(pkg))
        } else {
            keepAliveAction(pkg, label, KeepMode.PROTECT)
        }
    }

    /**
     * 侧滑开始：先把别的行收起，再把这一行的选项条准备好。
     *
     * 选项是"藏在这一行背后"的，行往一侧滑、选项从同侧填满空出来的位置，
     * 不再是以前那种在行下方插一条菜单把列表整体撑高的做法。
     */
    private fun prepareKeepMenu(reveal: SwipeReveal, p: ProcScanner.Proc) {
        val prev = openReveal
        if (prev != null && prev !== reveal) prev.closeNow()
        fillKeepMenu(reveal, p)
        openReveal = reveal
    }

    /** 侧滑选项：按当前保活状态给出 保活 / 延长 / 不定时 / 取消，点完立即收回。 */
    private fun fillKeepMenu(reveal: SwipeReveal, p: ProcScanner.Proc) {
        val host = reveal.menuHost
        host.removeAllViews()
        host.setBackgroundColor(Color.parseColor("#263238"))

        val pkg = p.packageName ?: ""
        val label = p.label
        val cfgMin = Prefs(context.applicationContext).keepAliveMinutesFor(pkg)
        val cur = ForegroundKeepAlive.active(context)
        val isThis = cur != null && cur.pkg == pkg

        fun item(text: String, bg: String, click: () -> Unit) {
            val b = TextView(context).apply {
                this.text = text
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(2), 0, dp(2), 0)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bg))
                    cornerRadius = dp(3).toFloat()
                }
                setOnClickListener {
                    reveal.close()
                    click()
                }
            }.also { Anim.bindPress(it) }
            host.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(1)
                marginEnd = dp(1)
            })
        }

        if (isThis) {
            item("＋${cfgMin}分", "#2E7D32") {
                keepAliveAction(pkg, label, KeepMode.EXTEND, cfgMin)
            }
            item("不定时", "#00838F") {
                keepAliveAction(pkg, label, KeepMode.EXTEND, 0)
            }
            item("取消保活", "#C62828") {
                keepAliveAction(pkg, label, KeepMode.CANCEL)
            }
        } else {
            item("保活${cfgMin}分", "#2E7D32") {
                keepAliveAction(pkg, label, KeepMode.PROTECT, cfgMin)
            }
            item("不定时", "#00838F") {
                keepAliveAction(pkg, label, KeepMode.PROTECT, 0)
            }
            if (cur != null) {
                item("取消保活", "#C62828") {
                    keepAliveAction(cur.pkg, cur.label, KeepMode.CANCEL)
                }
            } else {
                // 没有正在保活的应用：第三格给个"收起"，避免出现无效按钮。
                item("收起", "#455A64") { }
            }
        }
    }

    private fun appLabel(pkg: String): String = try {
        val pm = context.packageManager
        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
    } catch (_: Throwable) {
        pkg
    }

    private fun tintBar(color: Int) {
        bar?.let { pb ->
            val bg = GradientDrawable().apply {
                setColor(Color.parseColor("#33FFFFFF"))
                cornerRadius = dp(3).toFloat()
            }
            val progress = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(3).toFloat()
            }
            val clip = android.graphics.drawable.ClipDrawable(
                progress, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL
            )
            val layer = android.graphics.drawable.LayerDrawable(
                arrayOf(bg, clip)
            ).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            pb.progressDrawable = layer
        }
    }

    private fun buildView(): LinearLayout {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#D9202020"))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        tvPercent = TextView(context).apply {
            text = "--%"
            setTextColor(COLOR_OK)
            typeface = Typeface.DEFAULT_BOLD
        }
        tvSummary = TextView(context).apply {
            text = "读取中..."
            setTextColor(Color.parseColor("#D9FFFFFF"))
        }
        header.addView(tvPercent)
        header.addView(tvSummary)
        root.addView(header)

        // 全设备 CPU 占用 / GPU 频率行：移入展开区（detailBox），仅展开后可见。
        // GPU 是整机口径（Android 无按进程 GPU API），长按看数据源说明。
        tvUsage = TextView(context).apply {
            text = "CPU --% · GPU --MHz"
            setTextColor(Color.parseColor("#B3FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setPadding(dp(10), dp(2), dp(10), dp(2))
            setOnLongClickListener {
                val u = GpuReader.sample(force = true)
                Toast.makeText(context, "全设备口径（非单个进程）\nCPU=占用率，GPU=当前频率\nGPU 来源：${u.gpuSource}\n${u.detail}", Toast.LENGTH_LONG).show()
                true
            }
        }

        bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6)
            ).apply { topMargin = dp(6) }
        }
        tintBar(COLOR_OK)
        root.addView(bar)

        detailBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        // CPU/GPU 行作为展开区第一行，折叠时随 detailBox 一起隐藏。
        tvUsage?.let { detailBox?.addView(it) }
        tvDetail = TextView(context).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
        }
        detailBox?.addView(tvDetail)

        // 清理入口按钮：就地展开/收起清理面板，不再跳转独立页面。
        btnClean = TextView(context).apply {
            text = "⚡ 内存清理（点此勾选）"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            gravity = Gravity.CENTER
            // Taller padding: a larger hit area means a tap near the edge lands
            // on the button instead of the panel background (which would toggle
            // collapse and look like an unexpected "jump").
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#6A1B9A"))
                cornerRadius = dp(4).toFloat()
            }
            setOnClickListener { toggleCleanPanel() }
        }.also { Anim.bindPress(it) }
        detailBox?.addView(btnClean, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        // 临时保活：对"此刻正在前台的应用"生效。悬浮窗不抢焦点，所以这里取到的
        // 前台包就是用户真正在用的应用——比在主界面里猜要可靠得多。
        btnProtect = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#455A64"))
                cornerRadius = dp(4).toFloat()
            }
            setOnClickListener { onProtectClick() }
            // 长按 = 保活到手动取消，适合长时间下载/挂机，不需要反复续时。
            setOnLongClickListener {
                onProtectClick(indefinite = true)
                true
            }
        }.also { Anim.bindPress(it) }
        detailBox?.addView(btnProtect, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        lastProtectText = ""
        refreshProtect()

        buildCleanPanel()?.let { detailBox?.addView(it) }

        root.addView(detailBox)

        attachTouch(root)
        // 展开清理列表后高度会变：每次真正完成布局都再夹一次，保证整窗（含底部
        // 清理键）留在屏幕内。已收缩过就不会再触发，不会反复抖动。
        root.addOnLayoutChangeListener { v, _, t, _, b, _, oldT, _, oldB ->
            if (cleanPanelVisible && (b - t) != (oldB - oldT)) {
                // 放到下一帧处理：布局过程中改 LayoutParams 会触发额外的请求，
                // 延后一拍既安全又只多跑一次（收缩后高度不再变化，不会循环）。
                v.post {
                    if (added && cleanPanelVisible) {
                        fitCleanPanel()
                        applyPosition()
                    }
                }
            }
        }
        return root
    }

    /** 就地清理面板：状态 / 勾选列表 / 统计 / 全选刷新 / 记住勾选 / 清理所选。 */
    private fun buildCleanPanel(): LinearLayout? {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            // 固定宽度撑开悬浮窗以容纳列表；收起(GONE)时不参与测量，悬浮窗自动缩回。
            setBackgroundColor(Color.parseColor("#2B2B2B"))
        }
        cleanPanel = panel
        // 注意：绝不能给 panel 设 setOnTouchListener 返回 true —— 那会让整个清理面板
        // （列表行、全选/刷新、勾选）收不到任何触摸，侧滑/长按/勾选全部失效。
        // 防误触 root 拖动/收起由 panel 作为独立 ViewGroup 天然隔离（子 View 消费事件后
        // 不会冒泡到 root），无需额外拦截。

        tvCleanStatus = TextView(context).apply {
            setTextColor(Color.parseColor("#B0BEC5"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setPadding(dp(8), dp(6), dp(8), dp(2))
        }
        panel.addView(tvCleanStatus)

        val scroll = ScrollView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        listScroll = scroll
        listBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        // 尺寸按屏幕算，保证展开后整个面板（尤其是底部「清理所选」）一定在屏幕内：
        // 列表高度 = min(190dp, 屏高 − 顶部状态栏 − 底部余量 − 其余控件占用)。
        val dm0 = context.resources.displayMetrics
        val listW = minOf(dp(244), (dm0.widthPixels - dp(24)).coerceAtLeast(dp(150)))
        // 其余控件（顶部内存块/两个按钮/状态行/统计/全选刷新/记住勾选/清理键/内边距）约 290dp
        val listMaxH = (dm0.heightPixels - dp(8) - dp(290)).coerceAtLeast(dp(72))
        val listH = minOf(dp(190), listMaxH)
        panel.addView(scroll, LinearLayout.LayoutParams(
            listW, listH
        ).apply { topMargin = dp(4) })

        tvCleanStats = TextView(context).apply {
            setTextColor(Color.parseColor("#CFD8DC"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setPadding(dp(8), dp(4), dp(8), dp(2))
        }
        panel.addView(tvCleanStats)

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        btnSelectAll = miniButton("全选").apply {
            setOnClickListener {
                val all = cleanItems.isNotEmpty() && cleanItems.all { selection[key(it)] != false }
                cleanItems.forEach { selection[key(it)] = !all }
                renderRowStates()
                updateCleanStats()
            }
        }.also { Anim.bindPress(it) }
        btnRefreshClean = miniButton("刷新").apply {
            setOnClickListener { scanClean(forceRefresh = true) }
        }.also { Anim.bindPress(it) }
        actions.addView(btnSelectAll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(3) })
        actions.addView(btnRefreshClean, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(3) })
        panel.addView(actions, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        cbRemember = CheckBox(context).apply {
            text = "记住本次勾选"
            setTextColor(Color.parseColor("#ECEFF1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            isChecked = prefs.rememberCleanSelection
            setOnCheckedChangeListener { _, checked -> prefs.rememberCleanSelection = checked }
        }
        panel.addView(cbRemember, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(4) })

        btnDoClean = TextView(context).apply {
            text = "清理所选 (0)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            gravity = Gravity.CENTER
            // 固定高度：文字永远有完整的一行空间，不会被列表挤成"没有字"的紫色条。
            minHeight = dp(36)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#6A1B9A"))
                cornerRadius = dp(4).toFloat()
            }
            setOnClickListener { doClean() }
        }.also { Anim.bindPress(it) }
        panel.addView(btnDoClean, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(36)
        ).apply { topMargin = dp(4) })

        return panel
    }

    private fun miniButton(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
        gravity = Gravity.CENTER
        setPadding(dp(4), dp(6), dp(4), dp(6))
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#455A64"))
            cornerRadius = dp(4).toFloat()
        }
    }

    /**
     * 悬浮窗位置限制：把窗口左上角夹紧在屏幕可视范围内。
     *
     * 规则（悬浮窗带 FLAG_LAYOUT_NO_LIMITS，不加限制就能被拖到屏幕外找不回来）：
     * - 水平：0 ≤ x ≤ 屏宽 − 窗宽，左右都不许出界；
     * - 垂直：0 ≤ y ≤ 屏高 − 窗高，可以一直拖到屏幕最顶部（允许盖住状态栏）；
     * - 窗口本身比屏幕还高时（展开清理列表），贴顶显示，先保证顶部完整可见。
     */
    private fun clampWindowPos(x: Int, y: Int): IntArray {
        val dm = context.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val w = root?.width?.takeIf { it > 0 } ?: dp(150)
        val h = root?.height?.takeIf { it > 0 } ?: dp(70)
        val edge = dp(2)   // 留 2dp 余量，避免圆角/阴影被屏幕边缘切掉
        val maxX = (sw - w - edge).coerceAtLeast(0)
        val maxY = (sh - h - edge).coerceAtLeast(0)
        return intArrayOf(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
    }

    private fun attachTouch(view: View) {
        var downX = 0f
        var downY = 0f
        var initX = 0
        var initY = 0
        var moved = false
        val touchSlop = dp(6)

        view.setOnTouchListener { v, event ->
            // Fixed position: ignore drag, but keep tap-to-expand.
            if (prefs.fixedPosition) {
                if (event.actionMasked == MotionEvent.ACTION_UP) toggleExpand()
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    initX = params.x
                    initY = params.y
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        // 位置限制：拖动过程中实时夹紧，窗口永远不会被拖出屏幕，
                        // 也不会盖住状态栏（顶部至少留出 statusBar 高度的空隙）。
                        val p = clampWindowPos(initX + dx.toInt(), initY + dy.toInt())
                        params.x = p[0]
                        params.y = p[1]
                        try { wm.updateViewLayout(v, params) } catch (_: Exception) {}
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    // 松手时按「按下点 → 抬起点」的总位移重算一次再夹紧：
                    // 系统会合并 MOVE，最后一个 MOVE 往往不是抬起点，只信 params
                    // 会丢掉最后一小段位移（表现为拖不到位）。同时再夹一次边界，
                    // 保证窗口完整留在屏幕内、不压状态栏。
                    if (moved) {
                        val tx = initX + (event.rawX - downX).toInt()
                        val ty = initY + (event.rawY - downY).toInt()
                        val p = clampWindowPos(tx, ty)
                        params.x = p[0]
                        params.y = p[1]
                        try { wm.updateViewLayout(v, params) } catch (_: Exception) {}
                    } else {
                        val p = clampWindowPos(params.x, params.y)
                        if (p[0] != params.x || p[1] != params.y) {
                            params.x = p[0]
                            params.y = p[1]
                            try { wm.updateViewLayout(v, params) } catch (_: Exception) {}
                        }
                    }
                    if (!moved && event.actionMasked == MotionEvent.ACTION_UP) {
                        toggleExpand()
                    }
                    // Remember custom position after a drag
                    if (moved) {
                        prefs.posX = params.x
                        prefs.posY = params.y
                        if (prefs.positionPreset != Prefs.PRESET_CUSTOM) {
                            prefs.positionPreset = Prefs.PRESET_CUSTOM
                        }
                    }
                    moved = false
                    true
                }

                else -> false
            }
        }
    }

    private fun toggleExpand() {
        expanded = !expanded
        detailBox?.visibility = if (expanded) View.VISIBLE else View.GONE
        // 展开时淡入一次；收起直接隐藏（要立刻缩回尺寸并重排位置）。
        if (expanded) Anim.fadeIn(detailBox)
        lastDetail = ""
        // Height changed after expand/collapse - re-dock to keep the whole window on screen.
        root?.post { applyPosition() }
    }

    /** 点「⚡清理」就地展开清理面板并扫描候选，不打开任何页面。 */
    private fun toggleCleanPanel() {
        if (!added) return
        cleanPanelVisible = !cleanPanelVisible
        cleanPanel?.visibility = if (cleanPanelVisible) View.VISIBLE else View.GONE
        btnClean?.text = if (cleanPanelVisible) "▾ 收起清理列表" else "⚡ 内存清理（点此勾选）"
        // 收起时释放较重的行 View 与展开态缓存；只保留轻量的 Proc 快照
        // （TTL 内再打开无需重扫），避免几百个 CleanRow 常驻内存。
        if (cleanPanelVisible) Anim.fadeIn(cleanPanel) else releaseCleanViews()
        root?.post {
            // 先用真实布局高度兜一次底（不同 ROM 字体缩放会让"估算值"失效），
            // 再贴边——顺序不能反，否则会按溢出前的高度算位置。
            fitCleanPanel()
            applyPosition()
        }
        if (cleanPanelVisible) scanClean()
    }

    /**
     * 收起清理面板时释放"重"对象：行 View（CleanRow 内含 SwipeReveal、
     * SwipeKeepAlive、多个 TextView）、展开的进程/线程树缓存与选项动画。
     * 只保留轻量的 Proc 快照（cleanItems）与勾选状态（selection），
     * 因此再次打开在 TTL 内无需重扫，且不会有几百个行 View 常驻。
     */
    private fun releaseCleanViews() {
        listBox?.removeAllViews()
        cleanRows.clear()
        treeCache.clear()
        expandedKeys.clear()
        treeAnimated.clear()
        treeGen++
        openReveal?.closeNow()
        openReveal = null
    }

    /**
     * 面板实测高度超出屏幕可用高度时，压缩列表区域。
     *
     * 这是「打开清理列表后清理键没有字」的根因修复：面板比屏幕高时，底部
     * 「清理所选」被裁到屏幕外，只剩一条没有文字的紫色边。压缩列表后，
     * 清理键一定完整落在屏幕内。列表仍可滚动，不丢内容。
     */
    private fun fitCleanPanel() {
        if (cleanPanel == null) return
        val s = listScroll ?: return
        val r = root ?: return
        // 用整窗高度判断：面板只是窗口的一部分，只量面板会低估溢出量。
        if (r.height <= 0) return
        val dm = context.resources.displayMetrics
        // 窗口现在可以贴到屏幕最顶部（y=0），可用高度就是整块屏幕减去极小余量。
        val avail = dm.heightPixels - dp(6)
        val over = r.height - avail
        if (over <= 0) return
        val lp = s.layoutParams
        val newH = (lp.height - over).coerceAtLeast(dp(60))
        if (newH < lp.height) {
            lp.height = newH
            s.layoutParams = lp
            // 列表压缩后窗口会变矮，必须重排完再贴边，否则按旧高度算位置。
            r.post { if (added && cleanPanelVisible) applyPosition() }
        }
    }

    private fun key(p: ProcScanner.Proc): String = p.packageName ?: p.identifier

    /** 读不到细分内存时显示 —，不显示误导性的 0；读到 0 就是 0（用 valid 区分）。 */
    private fun mem(p: ProcScanner.Proc, kb: Long): String =
        if (!p.breakdown.usable) "—" else MemoryReader.formatKb(kb)

    /** 短生命周期线程扫描候选 + 补细分，主线程更新列表。 */
    private fun scanClean(forceRefresh: Boolean = false) {
        if (scanning || !added) return
        // 非强制刷新时，若刚才已经扫过且仍在有效期内，直接用现有列表渲染，
        // 零扫描、不闪"扫描中…"。只有超时或用户点「刷新」才真正重扫。
        if (!forceRefresh && cleanItems.isNotEmpty() &&
            System.currentTimeMillis() - cleanScannedAt < ProcScanner.snapshotTtlMs()
        ) {
            tvCleanStatus?.text = if (ShellExec.isAuthorized()) {
                "Shizuku 已授权 · 可清理 ${cleanItems.size} 项"
            } else {
                "未授权 Shizuku · 部分进程不可清理"
            }
            renderRows()
            updateCleanStats()
            root?.post { applyPosition() }
            return
        }
        scanning = true
        tvCleanStatus?.text = if (cleanItems.isEmpty()) "扫描中…" else "更新中…"
        btnRefreshClean?.isEnabled = false
        val gen = ++cleanGeneration
        Thread {
            try {
                // 优先复用共享快照（进程页/清理页刚扫过），零扫描、秒开。
                val raw = RedundantCleaner.smartCandidatesCached(context, forceRefresh)
                handler.post {
                    if (!added || gen != cleanGeneration) return@post
                    scanning = false
                    btnRefreshClean?.isEnabled = true
                    cleanScannedAt = System.currentTimeMillis()
                    cleanItems = raw
                    // 保留已勾选项；新项按记忆恢复；已消失的项移除。
                    val remembered = prefs.redundantSelection
                    val newSel = mutableMapOf<String, Boolean>()
                    cleanItems.forEach { p ->
                        newSel[key(p)] = selection[key(p)] ?: (remembered[key(p)] != false)
                    }
                    selection.clear()
                    selection.putAll(newSel)
                    tvCleanStatus?.text = if (ShellExec.isAuthorized()) {
                        "Shizuku 已授权 · 可清理 ${cleanItems.size} 项"
                    } else {
                        "未授权 Shizuku · 部分进程不可清理"
                    }
                    renderRows()
                    updateCleanStats()
                    root?.post { applyPosition() }
                }
            } catch (_: Throwable) {
                handler.post {
                    if (!added || gen != cleanGeneration) return@post
                    scanning = false
                    btnRefreshClean?.isEnabled = true
                    tvCleanStatus?.text = "扫描失败，点「刷新」重试"
                }
            }
        }.start()
    }

    /** 行 View 复用，固定上限，避免候选很多时无限 addView 拉高占用。 */
    private inner class CleanRow(ctx: Context) {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            setBackgroundColor(Color.parseColor("#383838"))
        }
        var keepPkg: String? = null
        var keepLabel: String = ""
        var lastKept: Boolean? = null   // 保活状态翻转检测，用于一次性动效
        /** 轻点整行时执行（切换勾选）。由 renderRows 按当前 key 注入。 */
        var onTap: (() -> Unit)? = null
        /** 侧滑刚成立：收掉别的行、把本行选项准备好。 */
        var onSwipePrepare: (() -> Unit)? = null

        /** 侧滑露出选项的容器：内容(root)在上层，选项条藏在背后贴边。 */
        val reveal = SwipeReveal(ctx, root)
        val swipe: SwipeKeepAlive = SwipeKeepAlive(root) {
            keepPkg?.let { SwipeKeepAlive.KeepTarget(it, keepLabel) }
        }.also { sk ->
            sk.onFired = { t -> keepAliveBySwipe(t.pkg, t.label) }   // 长按：直接保活
            // 侧滑：行跟着手指平移，选项从空出来的那一侧滑入。
            sk.onSwipeStart = {
                onSwipePrepare?.invoke()
                reveal.beginDrag()
            }
            sk.onSwipeDrag = { dx -> reveal.drag(dx) }
            sk.onSwipeEnd = { reveal.endDrag() }
            // 轻点：菜单开着就先收回菜单，否则切换勾选。SwipeKeepAlive 在 DOWN 时
            // 消费了事件，行的 OnClickListener 不会被触发，必须由这里回调。
            sk.onPress = {
                if (reveal.isOpen) reveal.close() else onTap?.invoke()
            }
        }
        val check = CheckBox(ctx).apply {
            isClickable = false
            isFocusable = false
            // 部分 ROM 的 CheckBox 默认 minWidth≈48dp，会挤压中间文字把字压扁；
            // 归零后由下面的固定 LayoutParams 精确控制宽度。
            minWidth = 0
            minHeight = 0
            setPadding(0, 0, 0, 0)
        }
        val name = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
            setTextColor(Color.parseColor("#90A4AE"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val memLine = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
            setTextColor(Color.parseColor("#81C784"))
            gravity = Gravity.END
            // 固定两行，禁止数值过长时自动折行把整行撑高（会导致 CheckBox 被拉伸压字）。
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        /** 下拉展开箭头：▸ 收起 / ▾ 展开，点击显示该应用的进程与线程。 */
        val expand = TextView(ctx).apply {
            text = "▸"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Color.parseColor("#B0BEC5"))
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(2), 0)
            isClickable = true
        }

        init {
            root.addView(check, LinearLayout.LayoutParams(dp(26), dp(26)))
            val mid = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(name)
                addView(sub)
            }
            root.addView(mid, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            root.addView(memLine, LinearLayout.LayoutParams(dp(84), LinearLayout.LayoutParams.WRAP_CONTENT))
            root.addView(expand, LinearLayout.LayoutParams(dp(18), LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun renderRows() {
        val box = listBox ?: return
        box.removeAllViews()
        // 重建列表时把所有"露出选项"的行复位，避免复用后停在一半的位置。
        openReveal?.closeNow()
        openReveal = null
        // 显示上限来自设置（0=不限）。列表本身是 ScrollView，可完整滚动。
        val limit = cleanRowLimit()
        val shown = if (limit > 0) cleanItems.take(limit) else cleanItems
        shown.forEachIndexed { idx, p ->
            val h = if (idx < cleanRows.size) cleanRows[idx] else CleanRow(context).also { cleanRows.add(it) }
            val k = key(p)
            h.keepPkg = p.packageName
            h.keepLabel = p.label
            h.swipe.bind(!p.packageName.isNullOrBlank() && p.packageName != context.packageName)
            val keptPkg = ForegroundKeepAlive.active(context)?.pkg
            val isKept = keptPkg != null && keptPkg == p.packageName
            h.name.text = if (isKept) "🛡 ${p.label}" else p.label
            // 保活状态翻转时播放一次成功动效；滚动复用直接设色。
            val keptColor = Color.parseColor("#2E4A32")
            val normalColor = Color.parseColor("#383838")
            if (h.lastKept == null || h.lastKept == isKept) {
                h.root.setBackgroundColor(if (isKept) keptColor else normalColor)
            } else if (isKept) {
                Anim.keepAliveBurst(h.root, normalColor, keptColor)
            } else {
                Anim.colorTransition(h.root, keptColor, normalColor)
            }
            h.lastKept = isKept
            h.check.isChecked = selection[k] != false
            h.sub.text = p.identifier
            // 总=PSS 分摊，共享=PSS−独立，保证 独+享=总 且跨进程可加。
            h.memLine.text = "总 ${MemoryReader.formatKb(p.totalKb)}\n独 ${mem(p, p.breakdown.privateKb)} · 享 ${mem(p, p.breakdown.sharedPssKb)}"
            val isExpanded = expandedKeys.contains(k)
            h.expand.text = if (isExpanded) "▾" else "▸"
            h.onTap = {
                val checked = !(selection[k] != false)
                selection[k] = checked
                h.check.isChecked = checked
                updateCleanStats()
            }
            h.onSwipePrepare = {
                // 复用行可能还停在上一次打开的偏移上，先复位再按当前应用重填选项。
                h.reveal.closeNow()
                prepareKeepMenu(h.reveal, p)
            }
            h.expand.setOnClickListener { toggleExpand(k) }
            box.addView(h.reveal, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(2) })
            if (isExpanded) box.addView(buildTreeView(k, p))
        }
        // 上限调小 / 列表变短后，裁掉池里多余的行 View，避免它们常驻内存。
        if (cleanRows.size > shown.size) {
            repeat(cleanRows.size - shown.size) { cleanRows.removeAt(cleanRows.size - 1) }
        }
        if (limit > 0 && cleanItems.size > limit) {
            val tip = TextView(context).apply {
                text = "仅显示占用最高 $limit 项（共 ${cleanItems.size} 项，可在设置调高上限）"
                setTextColor(Color.parseColor("#90A4AE"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
                setPadding(dp(6), dp(4), dp(6), dp(4))
            }
            box.addView(tip)
        }
    }

    /** 点箭头切换展开：首次展开后台读进程/线程，结果只缓存在 treeCache，收起即移除。 */
    private fun toggleExpand(k: String) {
        if (!added) return
        if (expandedKeys.contains(k)) {
            expandedKeys.remove(k)
            treeCache.remove(k)
            treeAnimated.remove(k)
        } else {
            expandedKeys.add(k)
            if (!treeCache.containsKey(k)) loadTree(k)
        }
        renderRows()
        root?.post { applyPosition() }
    }

    private fun loadTree(k: String) {
        val gen = treeGen
        Thread {
            val tree = try { ProcScanner.processTree(k) } catch (_: Throwable) { emptyList() }
            handler.post {
                if (!added || gen != treeGen) return@post
                treeCache[k] = tree
                if (expandedKeys.contains(k)) {
                    renderRows()
                    root?.post { applyPosition() }
                }
            }
        }.start()
    }

    /** 展开区：每个进程一行（pid/内存 + 结束按钮），其线程缩进显示在下方。 */
    private fun buildTreeView(k: String, app: ProcScanner.Proc): View {
        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#2F2F2F"))
            setPadding(dp(8), dp(2), dp(4), dp(4))
        }
        val tree = treeCache[k]
        if (tree == null) {
            wrap.addView(TextView(context).apply {
                text = "读取进程 / 线程…"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
                setTextColor(Color.parseColor("#90A4AE"))
                setPadding(dp(4), dp(3), dp(2), dp(3))
            })
            return wrap
        }
        if (tree.isEmpty()) {
            wrap.addView(TextView(context).apply {
                text = "未读到进程（可能已退出，或权限不足）"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
                setTextColor(Color.parseColor("#90A4AE"))
                setPadding(dp(4), dp(3), dp(2), dp(3))
            })
            return wrap
        }
        for (proc in tree) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(3), dp(2), dp(1))
            }
            val info = TextView(context).apply {
                val shortName = proc.name.substringAfterLast('/')
                text = "$shortName  pid=${proc.pid}  ${MemoryReader.formatKb(proc.rssKb)}\n" +
                        "线程 ${proc.threads.size}"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
                setTextColor(Color.parseColor("#CFD8DC"))
            }
            row.addView(info, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            wrap.addView(row)
            // 线程：单独一行缩进展示，最多 6 条，避免拉高面板。
            val shownThreads = proc.threads.take(6)
            shownThreads.forEach { t ->
                wrap.addView(TextView(context).apply {
                    text = "└ tid=${t.tid} ${t.name}${if (t.state.isNotBlank()) " [${t.state}]" else ""}"
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 8f)
                    setTextColor(Color.parseColor("#78909C"))
                    setPadding(dp(16), 0, dp(2), 0)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            if (proc.threads.size > 6) {
                wrap.addView(TextView(context).apply {
                    text = "   …另有 ${proc.threads.size - 6} 个线程"
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 8f)
                    setTextColor(Color.parseColor("#607D8B"))
                    setPadding(dp(16), 0, dp(2), 0)
                })
            }
        }
        // 数据首次到达时淡入一次；后续勾选/刷新重建不重复动画。
        if (treeAnimated.add(k)) Anim.fadeIn(wrap)
        return wrap
    }

    /** 只更新勾选框状态，不重建列表（全选/刷新统计时用）。 */
    private fun renderRowStates() {
        val limit = cleanRowLimit()
        val shown = if (limit > 0) cleanItems.take(limit) else cleanItems
        shown.forEachIndexed { idx, p ->
            if (idx < cleanRows.size) cleanRows[idx].check.isChecked = selection[key(p)] != false
        }
    }

    /** 显示上限（来自设置，0=不限）。 */
    private fun cleanRowLimit(): Int = prefs.cleanMaxRows

    private fun selectedItems(): List<ProcScanner.Proc> =
        cleanItems.filter { selection[key(it)] != false }

    private fun updateCleanStats() {
        val sel = selectedItems()
        // 与清理页同口径：只统计细分可用的项，总=PSS 分摊，独立=Private，共享=PSS−独立。
        // 这样跨进程相加不会因共享页重复而虚高，也保证 总 = 独立 + 共享。
        val valid = sel.filter { it.breakdown.usable }
        val anyPss = valid.any { it.breakdown.pssBased }
        val total = valid.sumOf { it.breakdown.totalKb }
        val priv = valid.sumOf { it.breakdown.privateKb }
        val shared = valid.sumOf { it.breakdown.sharedPssKb }
        val unknown = sel.size - valid.size
        tvCleanStats?.text = if (valid.isEmpty()) {
            "已选 ${sel.size}/${cleanItems.size} · 细分不可用（总为 RSS）"
        } else {
            buildString {
                append("已选 ${sel.size}/${cleanItems.size} · 合计 ${MemoryReader.formatKb(total)}")
                append(" · 独 ${MemoryReader.formatKb(priv)}")
                append(" · 享 ${MemoryReader.formatKb(shared)}")
                if (!anyPss) append("（映射口径）")
                if (unknown > 0) append(" · $unknown 项无细分")
            }
        }
        btnDoClean?.text = "清理所选 (${sel.size})"
        btnDoClean?.isEnabled = sel.isNotEmpty() && !cleaning
        btnSelectAll?.text = if (cleanItems.isNotEmpty() && sel.size == cleanItems.size) "全不选" else "全选"
    }

    private fun doClean() {
        if (cleaning || !added) return
        if (!ShellExec.isAuthorized()) {
            Toast.makeText(context, "清理需要 Shizuku 授权", Toast.LENGTH_LONG).show()
            return
        }
        val sel = selectedItems()
        if (sel.isEmpty()) {
            Toast.makeText(context, "未勾选任何应用", Toast.LENGTH_SHORT).show()
            return
        }

        // 是否记住本次勾选：开启才写记忆，关闭则保持已有记忆不变
        if (prefs.rememberCleanSelection) {
            val merged = prefs.redundantSelection.toMutableMap()
            cleanItems.forEach { merged[key(it)] = selection[key(it)] != false }
            prefs.redundantSelection = merged
        }

        val snap = RedundantCleaner.Preview(
            count = sel.size,
            // 预计可释放：用独立内存（Private）估算——共享页要等所有引用进程都退出
            // 才真正还回系统，按 RSS 算会明显虚高。细分不可用时回退 RSS。
            kb = sel.sumOf { if (it.breakdown.usable) it.breakdown.privateKb else it.rssKb },
            packages = sel.map { key(it) },
            pkgRss = sel.associate { key(it) to it.rssKb },
            pkgLabel = sel.associate { key(it) to it.label }
        )
        cleaning = true
        btnDoClean?.text = "清理中…"
        btnDoClean?.isEnabled = false
        Thread {
            val result = RedundantCleaner.cleanSnapshot(snap)
            handler.post {
                if (!added) return@post
                cleaning = false
                Toast.makeText(context, result.summary, Toast.LENGTH_LONG).show()
                // 关键：清理完不再重扫整机进程。按确实成功的包名在本地精确移除，
                // 失败项留在列表里；面板原地刷新，用户看不到第二次"加载"。
                val okSet = result.okNames.toSet()
                if (okSet.isNotEmpty()) {
                    // 作废在途扫描结果，并把仍在"扫描中"的状态复位
                    cleanGeneration++
                    scanning = false
                    btnRefreshClean?.isEnabled = true
                    cleanItems = cleanItems.filter { key(it) !in okSet }
                    okSet.forEach { selection.remove(it) }
                    cleanScannedAt = System.currentTimeMillis()
                    // 20 秒内再次展开面板 / 进入清理页可零扫描复用
                    if (cleanItems.isNotEmpty()) ProcScanner.publishSnapshot(cleanItems)
                    renderRows()
                }
                updateCleanStats()
                root?.post { applyPosition() }
            }
        }.start()
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    companion object {
        private val COLOR_OK = Color.parseColor("#66BB6A")
        private val COLOR_HIGH = Color.parseColor("#EF5350")
    }
}
