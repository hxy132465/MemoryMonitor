package dev.memorymonitor

import android.app.ActivityManager
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

/**
 * 「全部进程」标签页：搜索、排序/种类下拉、进程列表、详情、结束单个进程。
 *
 * 从原来的 ProcessListActivity 拆出，避免单文件过长；页面外壳
 * （标签切换、Shizuku 授权回调）由 [ProcessListActivity] 负责。
 * 低占用：只在进入/手动刷新时扫描，无常驻定时器。
 */
class AllProcessView(private val host: ProcessListActivity) : LinearLayout(host) {

    private val handler = Handler(Looper.getMainLooper())
    // 与悬浮窗共用同一个刷新间隔设置：每次 tick 实时读取，改设置后下一轮即生效。
    private val prefs = Prefs(host)

    private lateinit var tvMode: TextView
    private lateinit var tvUsage: TextView
    private lateinit var tvSummary: TextView
    private lateinit var listView: ListView
    private lateinit var etSearch: EditText
    private lateinit var btnRefresh: Button

    private var processes = listOf<ProcScanner.Proc>()
    private var shown = listOf<ProcScanner.Proc>()   // current filtered/sorted view
    private var maxRssKb = 1L                        // for memory bar scaling
    private var sortMode = 0          // 0 扫描顺序(默认), 1 memory, 2 cpu, 3 name
    private var filterMode = 0        // 0 all, 1 user apps, 2 system
    private var query = ""
    private var refreshing = false
    // 一次扫描是否真正结束。用于区分「扫描中」和「扫描完成但拿到 0 个进程」——
    // 后者在受限 ROM / 无 Shizuku 时很常见，不能永远显示「正在读取进程…」。
    private var scanDone = false
    // Foreground package, fetched off the UI thread during refresh().
    private var foregroundPkg: String? = null
    // 当前保活中的应用包名，用于给列表项染色。仅在刷新/保活变化时读取一次。
    private var keepAlivePkg: String? = null
    private var loadedOnce = false
    // 顶部「全设备状态」行：仅在「全部进程」标签可见时按设置的刷新间隔定时刷新，切走即停，避免常驻开销。
    private var usageVisible = false
    private val usageTick = object : Runnable {
        override fun run() {
            if (!usageVisible || host.isFinishing || host.isDestroyed) return
            Thread {
                // ① 轻量刷新每进程 CPU%（一次 /proc 遍历，不重跑 ps/smaps）
                //    仅在非扫描中做：扫描本身也在更新 jiffies 基线，并发会互相污染。
                if (!refreshing && processes.isNotEmpty()) {
                    val updated = ProcScanner.refreshCpu(processes)
                    handler.post {
                        if (!usageVisible || host.isFinishing || host.isDestroyed) return@post
                        processes = updated
                        renderList()   // 仅替换数字；按 CPU 排序时会重排（合理）
                    }
                }
                // ② 全设备 CPU 占用 / GPU 频率行
                val u = GpuReader.sample()
                handler.post {
                    if (!usageVisible || host.isFinishing || host.isDestroyed) return@post
                    renderUsage(u)
                }
            }.start()
            // 与悬浮窗共用设置的刷新间隔（下限 500ms，防止设得过短导致空转）。
            handler.postDelayed(this, prefs.intervalMs.coerceAtLeast(500L))
        }
    }

    private val sortLabels = arrayOf("按扫描顺序", "按内存排序", "按 CPU 排序", "按名称排序")
    private val filterLabels = arrayOf("全部进程", "用户应用", "系统进程", "大内存 >50MB")

    private val listAdapter = object : BaseAdapter() {
        override fun getCount(): Int = shown.size
        override fun getItem(position: Int): Any = shown[position]
        override fun getItemId(position: Int): Long = shown[position].pid.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val p = shown[position]
            val row: View
            val h: Holder
            if (convertView is LinearLayout && convertView.tag is Holder) {
                row = convertView
                h = row.tag as Holder
            } else {
                h = Holder(host)
                row = h.root
                row.tag = h
                Anim.bindPress(row)   // 按下即反馈（一次绑定，复用不重复）
            }
            h.icon.setImageDrawable(ProcScanner.iconForProc(host.packageManager, p))
            h.name.text = p.label
            // 明确标出系统/用户，避免"看着像用户应用却被归到系统"的困惑
            val kind = if (p.isSystem) "系统" else "用户"
            h.sub.text = "$kind · ${p.identifier} · PID ${p.pid} · CPU ${String.format("%.1f%%", p.cpu)}"
            // 口径：总 = PSS（按引用进程数分摊，跨进程可加不重复）；
            // 独立 = Private（独占，清理即可回收）；共享 = PSS − Private（分摊份额）。
            // 三者恒满足 独立 + 共享 = 总，不会再出现「总对不上明细」。
            h.mem.text = "总 ${MemoryReader.formatKb(p.totalKb)}"
            h.privateMem.text = "独 ${detailMem(p, p.breakdown.privateKb)}"
            h.sharedMem.text = "享 ${detailMem(p, p.breakdown.sharedPssKb)}"
            // Memory bar: two weight-based views, foreground takes the ratio.
            val ratio = (p.totalKb.toFloat() / maxRssKb.coerceAtLeast(1)).coerceIn(0f, 1f)
            h.barFill.layoutParams = LayoutParams(0, h.barHeight, ratio.coerceAtLeast(0.001f))
            h.barRest.layoutParams = LayoutParams(0, h.barHeight, (1f - ratio).coerceAtLeast(0.001f))
            h.barFill.setBackgroundColor(memColor(p))
            // 保活中的应用：整行染成浅绿色，名称追加盾牌标记，和普通进程一眼区分。
            // 仅当保活状态翻转时播放一次颜色过渡；滚动复用时直接设色，避免动画残留。
            val isKept = keepAlivePkg != null && keepAlivePkg == p.packageName
            val keptColor = Color.parseColor("#E8F5E9")
            val normalColor = Color.WHITE
            if (h.lastKept == null || h.lastKept == isKept) {
                h.root.setBackgroundColor(if (isKept) keptColor else normalColor)
            } else if (isKept) {
                Anim.keepAliveBurst(h.root, normalColor, keptColor)
            } else {
                Anim.colorTransition(h.root, keptColor, normalColor)
            }
            h.lastKept = isKept
            h.name.text = if (isKept) "🛡 ${p.label}" else p.label
            h.root.setOnClickListener { showDetail(p) }
            // 长按列表项：直接对该应用临时保活，保活后变色 + 成功动效。
            h.root.setOnLongClickListener {
                keepAlive(p, fromLongPress = true)
                true
            }
            return row
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.parseColor("#F5F5F5"))
        build()
        renderList()
    }

    // ---- 布局 ----

    private fun build() {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        tvMode = TextView(host).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.WHITE)
            setPadding(px(12), px(8), px(12), px(8))
        }
        addView(tvMode, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        // 全设备 CPU 占用率 / GPU 当前频率（均为整机口径）。
        tvUsage = TextView(host).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#37474F"))
            setPadding(px(12), px(7), px(12), px(7))
            setBackgroundColor(Color.parseColor("#ECEFF1"))
            text = "全设备　CPU --% · GPU --MHz"
            // 长按看数据源与说明：CPU 占用率与 GPU 频率都是全设备口径。
            setOnLongClickListener {
                val u = GpuReader.sample(force = true)
                Toast.makeText(host, "全设备口径（非单个进程）\nCPU=占用率，GPU=当前频率\nGPU 来源：${u.gpuSource}\n${u.detail}", Toast.LENGTH_LONG).show()
                true
            }
        }
        addView(tvUsage, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        etSearch = EditText(host).apply {
            hint = "搜索进程名 / 包名 / PID"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setSingleLine(true)
            setPadding(px(12), px(10), px(12), px(10))
            setBackgroundColor(Color.WHITE)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim().orEmpty()
                    renderList()
                }
            })
        }
        addView(etSearch, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        // 排序 + 种类：下拉列表，默认「全部进程」，打开即显示全部。
        val row1 = LinearLayout(host).apply {
            orientation = HORIZONTAL
            setPadding(px(10), px(6), px(10), 0)
        }
        val spSort = dropdown(sortLabels, sortMode) { position ->
            sortMode = position
            renderList()
        }
        val spFilter = dropdown(filterLabels, filterMode) { position ->
            filterMode = position
            renderList()
        }
        row1.addView(spSort, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        (spSort.layoutParams as LayoutParams).rightMargin = px(6)
        row1.addView(spFilter, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(row1, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        // 操作行：批量清理（进清理标签）、刷新、授权。
        val row2 = LinearLayout(host).apply {
            orientation = HORIZONTAL
            setPadding(px(10), px(6), px(10), px(8))
        }
        val btnBatchClean = button("批量清理").apply {
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#6A1B9A"))
                cornerRadius = px(6).toFloat()
            }
        }
        btnRefresh = button("刷新")
        val btnAuth = button("Shizuku 授权")
        btnBatchClean.setOnClickListener { host.showCleanTab() }
        btnRefresh.setOnClickListener { refresh(forceRefresh = true) }
        btnAuth.setOnClickListener { host.requestShizuku() }
        row2.addView(btnBatchClean, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.5f))
        row2.addView(btnRefresh, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(btnAuth, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(row2, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        tvSummary = TextView(host).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#616161"))
            setPadding(px(14), px(4), px(14), px(8))
            // 长按看扫描诊断：进程总数、系统/用户数、实际用的 ps 字段、授权状态。
            // 逐项数不对时，这一条能直接判断是权限问题还是解析回退问题。
            setOnLongClickListener {
                val sys = processes.count { it.isSystem }
                val withPkg = processes.count { !it.packageName.isNullOrBlank() }
                Toast.makeText(
                    host,
                    "进程 ${processes.size}（系统 $sys / 用户 ${processes.size - sys}）\n" +
                            "解析到包名 $withPkg 个\n" +
                            "ps 字段：${ProcScanner.lastTableSource}\n" +
                            "Shizuku：${if (ShellExec.isAuthorized()) "已授权" else "未授权"}",
                    Toast.LENGTH_LONG
                ).show()
                true
            }
        }
        addView(tvSummary, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        listView = ListView(host).apply {
            dividerHeight = 1
            setDivider(android.graphics.drawable.ColorDrawable(Color.parseColor("#E0E0E0")))
            cacheColorHint = Color.TRANSPARENT
            adapter = listAdapter
        }
        addView(listView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun button(text: String) = Button(host).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        isAllCaps = false
    }

    private fun dropdown(items: Array<String>, initial: Int, onPick: (Int) -> Unit): Spinner {
        val sp = Spinner(host)
        sp.adapter = object : ArrayAdapter<String>(host, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                v.setTextColor(Color.parseColor("#37474F"))
                v.setPadding(dp(4), dp(9), dp(4), dp(9))
                v.maxLines = 1
                v.ellipsize = TextUtils.TruncateAt.END
                return v
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                v.setTextColor(Color.parseColor("#212121"))
                v.setPadding(dp(16), dp(13), dp(16), dp(13))
                return v
            }
        }
        sp.setSelection(initial, false)
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                onPick(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        return sp
    }

    // ---- 数据 ----

    /** 首次显示时才扫描；之后切回本标签直接复用现有列表。同时启动占用率定时刷新。 */
    fun onShown() {
        usageVisible = true
        if (!loadedOnce) refresh()
        handler.removeCallbacks(usageTick)
        usageTick.run()   // 立即刷一次，不必等下一个间隔
    }

    /** 切到「可清理」标签时暂停占用率刷新，避免后台常驻开销。 */
    fun onHidden() {
        usageVisible = false
        handler.removeCallbacks(usageTick)
    }

    fun refresh(forceRefresh: Boolean = false) {
        if (refreshing) return
        refreshing = true
        scanDone = false
        btnRefresh.isEnabled = false
        loadedOnce = true
        // 保活状态可能从悬浮窗/别处变化，刷新时同步一次，颜色才准确。
        keepAlivePkg = ForegroundKeepAlive.active(host)?.pkg
        if (forceRefresh) ProcScanner.invalidateSnapshot()
        val authorized = ShellExec.isAuthorized()
        tvMode.text = if (authorized) {
            val root = ProcessKiller.shizukuIsRoot()
            "● Shizuku ${if (root) "Root" else "ADB"} 模式 —— 可查看/结束全部进程"
        } else {
            "● 普通模式 —— 仅部分进程 · 授权后可查看/结束全部"
        }
        tvMode.setBackgroundColor(Color.parseColor(if (authorized) "#2E7D32" else "#EF6C00"))

        Thread {
            try {
                val am = host.getSystemService(ActivityManager::class.java)
                if (am == null) {
                    handler.post {
                        if (host.isFinishing || host.isDestroyed) return@post
                        tvSummary.text = "无法获取系统服务：请重启应用后重试"
                    }
                    return@Thread
                }
                val fg = ProcScanner.foregroundPackage()
                // 边扫边显示：先清空，扫描回调收集批次；渲染时按「递增延迟」逐批追加。
                // 关键：不能全部用 handler.post —— 扫描很快时所有 post 会挤在同一帧里，
                // 主线程只绘制最后一帧，肉眼看不到渐进。给每批一个小的递增延迟，强制
                // 每批跨越多帧，才能看到列表逐批增长。默认排序即「扫描顺序」，不跳动。
                // 提速：步长 40ms→12ms、每批 8→12 个，既保留渐进观感，又把收尾延迟
                // 从「批次数×40ms」压到「批次数×12ms」，不再人为拖慢整次扫描。
                handler.post {
                    if (host.isFinishing || host.isDestroyed) return@post
                    processes = emptyList()
                    renderList()
                }
                val batch = ArrayList<ProcScanner.Proc>()
                val batchSeq = java.util.concurrent.atomic.AtomicInteger()
                val stepMs = 12L
                fun flushBatch() {
                    if (batch.isEmpty()) return
                    val chunk = ArrayList(batch)
                    batch.clear()
                    val delay = batchSeq.getAndIncrement() * stepMs
                    handler.postDelayed({
                        if (host.isFinishing || host.isDestroyed) return@postDelayed
                        processes = processes + chunk
                        renderList()
                    }, delay)
                }
                val scanned = ProcScanner.scan(host.packageManager, am) { proc ->
                    batch.add(proc)
                    if (batch.size >= 12) flushBatch()   // 每 12 个一批
                }
                flushBatch()   // 不足一批的余量
                val enriched = ProcScanner.withBreakdowns(scanned)
                ProcScanner.publishSnapshot(enriched)
                // 明细结果延后到所有增量批次渲染完之后再替换：只更新数字，顺序不变。
                val settleDelay = batchSeq.get() * stepMs + 60L
                handler.postDelayed({
                    if (host.isFinishing || host.isDestroyed) return@postDelayed
                    foregroundPkg = fg
                    processes = enriched
                    scanDone = true
                    renderList()
                }, settleDelay)
            } catch (t: Throwable) {
                handler.post {
                    if (host.isFinishing || host.isDestroyed) return@post
                    scanDone = true
                    renderList()
                    if (processes.isEmpty()) {
                        tvSummary.text = "未读到进程：请点「刷新」，或先完成 Shizuku 授权"
                    }
                }
            } finally {
                // 无论成功/失败/提前返回，都必须复位刷新态，否则按钮永久灰掉、页面卡死。
                handler.post {
                    if (host.isFinishing || host.isDestroyed) return@post
                    refreshing = false
                    scanDone = true
                    btnRefresh.isEnabled = true
                    renderList()
                }
            }
        }.start()
    }

    private fun visibleProcesses(): List<ProcScanner.Proc> {
        val filtered = processes.filter { p ->
            val modeOk = when (filterMode) {
                1 -> !p.isSystem
                2 -> p.isSystem
                3 -> p.totalKb >= 50 * 1024
                else -> true
            }
            val q = query
            val textOk = q.isEmpty() || p.label.contains(q, true) ||
                    (p.packageName ?: "").contains(q, true) ||
                    p.processName.contains(q, true) ||
                    p.comm.contains(q, true) ||
                    p.pid.toString() == q
            modeOk && textOk
        }
        return when (sortMode) {
            0 -> filtered   // 按扫描顺序：先扫到的排前面，边扫边显示时列表稳定不跳动
            1 -> filtered.sortedByDescending { it.totalKb }
            2 -> filtered.sortedByDescending { it.cpu }
            else -> filtered.sortedBy { it.label.lowercase() }
        }
    }

    private fun renderList() {
        shown = visibleProcesses()
        maxRssKb = shown.maxOfOrNull { it.totalKb } ?: 1L
        tvSummary.text = if (processes.isEmpty()) {
            if (scanDone) {
                "未读到进程：普通模式权限受限，请授权 Shizuku 后点「刷新」"
            } else {
                "正在读取进程…"
            }
        } else {
            val sysCount = processes.count { it.isSystem }
            val userCount = processes.size - sysCount
            // 细分的口径分三种，必须如实说明，不能拿映射口径冒充 PSS：
            //  - smaps / 官方 API：PSS 分摊，跨进程可加
            //  - statm 兜底：RSS 映射口径，单行自洽但跨进程相加会重复
            //  - 完全没有：只显示 RSS 总量，独/享留横杠
            val usable = shown.filter { it.breakdown.usable }
            val pssCount = usable.count { it.breakdown.pssBased }
            val mapCount = usable.size - pssCount
            val anyPss = pssCount > 0
            val basis = when {
                anyPss -> "口径：总 = PSS 分摊 ＝ 独立 + 共享（跨进程相加不重复）"
                usable.isNotEmpty() ->
                    "口径：总 = RSS ＝ 独立 + 共享（映射口径，跨进程相加会重复；授权 Shizuku 可升级为 PSS 分摊）"
                else -> "口径：细分需 Shizuku 授权；当前「总」为 RSS，含共享页会偏大"
            } + when {
                usable.isEmpty() -> ""
                mapCount == 0 -> "　[PSS $pssCount 项]"
                pssCount == 0 -> "　[映射 $mapCount 项]"
                else -> "　[PSS $pssCount 项 · 映射 $mapCount 项]"
            }
            val diag = ProcScanner.lastDiag
            "显示 ${shown.size} / ${processes.size} 个进程（系统 $sysCount · 用户 $userCount）· 点击详情 · 长按保活\n$basis" +
                    (if (diag.isNotBlank()) "\n$diag" else "")
        }
        listAdapter.notifyDataSetChanged()
    }

    // ---- 详情 / 结束 ----

    private fun showDetail(p: ProcScanner.Proc) {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        Thread {
            val d = ProcScanner.detail(p.pid)
            handler.post {
                if (host.isFinishing || host.isDestroyed) return@post
                val scroll = ScrollView(host)
                val box = LinearLayout(host).apply {
                    orientation = VERTICAL
                    setPadding(px(20), px(16), px(20), px(8))
                }

                val header = LinearLayout(host).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val iv = ImageView(host).apply {
                    setImageDrawable(ProcScanner.iconForProc(host.packageManager, p))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                header.addView(iv, LayoutParams(px(48), px(48)))
                val titleBox = LinearLayout(host).apply { orientation = VERTICAL }
                titleBox.addView(TextView(host).apply {
                    text = p.label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setTextColor(Color.parseColor("#212121"))
                    typeface = Typeface.DEFAULT_BOLD
                })
                titleBox.addView(TextView(host).apply {
                    text = "${if (p.isSystem) "系统进程" else "用户应用"} · UID ${p.uid}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(Color.parseColor("#757575"))
                })
                header.addView(titleBox, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                box.addView(header)

                val pssBased = p.breakdown.pssBased
                val rows = listOf(
                    "包名" to (p.packageName ?: "—"),
                    "进程名" to p.processName.ifBlank { p.comm },
                    "PID" to p.pid.toString(),
                    "合计内存 (${if (pssBased) "PSS 分摊" else "RSS 映射口径"})" to MemoryReader.formatKb(p.totalKb),
                    "独立内存 (Private)" to detailMem(p, p.breakdown.privateKb),
                    "共享内存 (${if (pssBased) "PSS−独立" else "映射口径"})" to detailMem(p, p.breakdown.sharedPssKb),
                    "驻留内存 (RSS 含共享)" to MemoryReader.formatKb(p.rssKb)
                ) + (if (pssBased) listOf(
                    "共享映射量 (多进程重复)" to detailMem(p, p.breakdown.sharedKb)
                ) else emptyList()) + listOf(
                    "CPU 占用" to String.format("%.1f%%", p.cpu),
                    "内核名称" to p.comm,
                    "线程数" to d.threads.ifBlank { "—" },
                    "优先级 (nice)" to d.nice.ifBlank { "—" },
                    "状态" to d.state.ifBlank { "—" },
                    "可执行文件" to d.exe.ifBlank { "—" },
                    "启动命令" to d.cmdline.ifBlank { "—" }
                )
                for ((k, v) in rows) {
                    val r = LinearLayout(host).apply {
                        orientation = HORIZONTAL
                        setPadding(0, px(9), 0, px(9))
                    }
                    r.addView(TextView(host).apply {
                        text = k
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(Color.parseColor("#757575"))
                    }, LayoutParams(px(90), LayoutParams.WRAP_CONTENT))
                    r.addView(TextView(host).apply {
                        text = v
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(Color.parseColor("#212121"))
                    }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    box.addView(r)
                }
                scroll.addView(box)

                AlertDialog.Builder(host)
                    .setTitle("进程详情")
                    .setView(scroll)
                    .setNeutralButton("临时保活") { _, _ -> keepAlive(p) }
                    .setPositiveButton("结束进程") { _, _ -> confirmKill(p) }
                    .setNegativeButton("关闭", null)
                    .show()
            }
        }.start()
    }

    private fun confirmKill(p: ProcScanner.Proc) {
        if (!ShellExec.isAuthorized()) {
            Toast.makeText(host, "结束进程需要 Shizuku 授权", Toast.LENGTH_LONG).show()
            return
        }
        val reason = ProcessKiller.protectionReason(p, android.os.Process.myPid())
        if (reason != null) {
            Toast.makeText(host, "为安全起见，不能结束：$reason", Toast.LENGTH_LONG).show()
            return
        }
        val pkg = p.packageName
        val hint = if (!pkg.isNullOrBlank()) {
            "将通过 am force-stop 强制停止「${p.label}」($pkg)，该应用的所有进程都会被结束。"
        } else {
            "将通过 kill -9 结束「${p.label}」(PID ${p.pid})。无包名进程仅在 Shizuku Root 模式下可结束。"
        }
        AlertDialog.Builder(host)
            .setTitle("结束进程")
            .setMessage("$hint\n\n系统核心进程、桌面、Shizuku 与自身已受保护；其余系统应用可结束但可能被系统自动重建。未保存的数据可能丢失，确定继续？")
            .setPositiveButton("结束") { _, _ -> killAndRefresh(listOf(p)) }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 对选中的应用临时保活（默认 30 分钟）。
     * 与悬浮窗的「保护当前应用」走同一套 [ForegroundKeepAlive] 逻辑，
     * 差别只是目标来自用户手选的进程而不是前台包。
     */
    private fun keepAlive(p: ProcScanner.Proc, fromLongPress: Boolean = false) {
        val pkg = p.packageName
        if (pkg.isNullOrBlank()) {
            Toast.makeText(host, "无包名的原生进程无法保活", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ShellExec.isAuthorized()) {
            Toast.makeText(host, "保活需要 Shizuku 授权", Toast.LENGTH_LONG).show()
            return
        }
        if (pkg == host.packageName) {
            Toast.makeText(host, "不能保护本应用自身", Toast.LENGTH_SHORT).show()
            return
        }
        val cur = ForegroundKeepAlive.active(host)
        if (cur != null && cur.pkg == pkg) {
            // 长按同一应用：再按一次取消保活，方便切换。
            if (fromLongPress) {
                Thread {
                    val r = ForegroundKeepAlive.cancel(host)
                    handler.post {
                        if (host.isFinishing || host.isDestroyed) return@post
                        keepAlivePkg = null
                        listAdapter.notifyDataSetChanged()
                        Toast.makeText(host, r.message, Toast.LENGTH_LONG).show()
                    }
                }.start()
            } else {
                Toast.makeText(
                    host,
                    "已在保活中：剩 ${ForegroundKeepAlive.remainingText(cur)}（在悬浮窗或首页可取消）",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        Toast.makeText(host, "正在保活 ${p.label}…", Toast.LENGTH_SHORT).show()
        Thread {
            val r = ForegroundKeepAlive.protect(
                host, pkg, p.label, ForegroundKeepAlive.minutesFor(host, pkg)
            )
            handler.post {
                if (host.isFinishing) return@post
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && host.isDestroyed) return@post
                if (r.ok) {
                    keepAlivePkg = pkg
                    listAdapter.notifyDataSetChanged()
                }
                Toast.makeText(host, r.message, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun killAndRefresh(targets: List<ProcScanner.Proc>) {
        Thread {
            val outcomes = targets.map { it to ProcessKiller.kill(it) }
            val okCount = outcomes.count { it.second.success }
            val detail = outcomes.filter { !it.second.success }
                .joinToString("\n") { "${it.first.label}: ${it.second.detail}" }
            handler.post {
                if (host.isFinishing || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && host.isDestroyed)) return@post
                val toast = if (detail.isBlank()) {
                    "已成功结束 $okCount / ${targets.size} 个进程"
                } else {
                    "成功 $okCount / ${targets.size} 个；失败：\n$detail"
                }
                Toast.makeText(host, toast, Toast.LENGTH_LONG).show()
                ProcScanner.resetCache()
                refresh()
            }
        }.start()
    }

    // ---- 小工具 ----

    /** 顶部状态行：全设备口径。CPU=占用率，GPU=当前频率。首次采样为 null 时显示占位。 */
    private fun renderUsage(u: GpuReader.Usage) {
        val cpu = u.cpuPercent?.let { String.format("%.0f%%", it) } ?: "--%"
        val gpu = u.gpuFreqMhz?.let { "${it}MHz" } ?: "不支持"
        tvUsage.text = "全设备　CPU $cpu · GPU $gpu"
    }

    private fun detailMem(p: ProcScanner.Proc, kb: Long): String =
        if (!p.breakdown.usable) "—" else MemoryReader.formatKb(kb)

    // 阈值按 PSS 口径设定：PSS 通常只有 RSS 的 1/2~1/3，不能沿用 RSS 的阈值。
    private fun memColor(p: ProcScanner.Proc): Int = when {
        p.totalKb > 200 * 1024 -> Color.parseColor("#EF5350")
        p.totalKb > 100 * 1024 -> Color.parseColor("#FFA726")
        else -> Color.parseColor("#66BB6A")
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 列表行复用容器。 */
    private class Holder(ctx: android.content.Context) {
        val dp = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(8), px(12), px(8))
            setBackgroundColor(Color.WHITE)
        }
        val icon = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val name = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#212121"))
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.parseColor("#8A8A8A"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val mem = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#2E7D32"))
            gravity = Gravity.END
        }
        val privateMem = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.parseColor("#1565C0"))
            gravity = Gravity.END
        }
        val sharedMem = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.parseColor("#6A1B9A"))
            gravity = Gravity.END
        }
        val barFill = View(ctx)
        val barRest = View(ctx).apply { setBackgroundColor(Color.parseColor("#E8E8E8")) }
        val barHeight = px(3)
        // 记录上次绑定的保活状态，仅在翻转时播放一次颜色过渡（滚动复用不重复动画）。
        var lastKept: Boolean? = null

        init {
            root.addView(icon, LinearLayout.LayoutParams(px(30), px(30)))
            val mid = LinearLayout(ctx).apply {
                orientation = VERTICAL
                addView(name)
                addView(sub)
                val bar = LinearLayout(ctx).apply {
                    orientation = HORIZONTAL
                    setPadding(0, px(3), 0, 0)
                    addView(barFill, LinearLayout.LayoutParams(0, barHeight, 0.001f))
                    addView(barRest, LinearLayout.LayoutParams(0, barHeight, 0.999f))
                }
                addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, barHeight + px(3)))
            }
            root.addView(mid, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val right = LinearLayout(ctx).apply {
                orientation = VERTICAL
                gravity = Gravity.END
                addView(mem)
                addView(privateMem)
                addView(sharedMem)
            }
            root.addView(right, LinearLayout.LayoutParams(px(96), LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }
}
