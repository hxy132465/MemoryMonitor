package dev.memorymonitor

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/**
 * 「可清理」标签页：候选进程的勾选与批量清理。
 *
 * 从独立清理页迁移而来，与「全部进程」同处一个页面，只是切换标签，
 * 不再有"清理列表 / 一键清理 / 清理系统进程"多个入口和多种叫法。
 */
class CleanableView(private val host: ProcessListActivity) : LinearLayout(host) {

    private val handler = Handler(Looper.getMainLooper())
    private val prefs get() = host.prefs

    private lateinit var tvHeader: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvLast: TextView
    private lateinit var cbRemember: CheckBox
    private lateinit var btnClean: Button
    private lateinit var listView: ListView
    private lateinit var btnRefresh: Button

    private var items = listOf<ProcScanner.Proc>()          // 按包名去重后的候选
    private val selection = mutableMapOf<String, Boolean>() // 包名 -> 是否勾选
    private var refreshing = false
    private var cleaning = false
    private var loadedOnce = false
    // 列表代际号：清理后在途的旧结果自动作废，不会把已清理项刷回列表。
    private var listGeneration = 0
    // 展开后的进程/线程数据：仅点开某应用时按需加载，折叠或刷新即丢弃。
    private val expandedKeys = mutableSetOf<String>()
    private val treeCache = mutableMapOf<String, List<ProcScanner.ProcInfo>>()
    // 每个 key 的树视图只淡入一次（数据到达那次），滚动复用/勾选刷新不重复动画。
    private val treeAnimated = mutableSetOf<String>()
    private var treeGeneration = 0

    /** 扁平显示行：一个应用 + 可选的展开区。 */
    private sealed class DisplayRow {
        data class App(val proc: ProcScanner.Proc) : DisplayRow()
        data class Tree(val key: String, val proc: ProcScanner.Proc) : DisplayRow()
    }

    private var displayRows = listOf<DisplayRow>()

    private fun rebuildDisplayRows() {
        val out = mutableListOf<DisplayRow>()
        for (p in items) {
            out.add(DisplayRow.App(p))
            if (expandedKeys.contains(p.key())) out.add(DisplayRow.Tree(p.key(), p))
        }
        displayRows = out
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = displayRows.size
        override fun getItem(position: Int): Any = displayRows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int =
            if (displayRows[position] is DisplayRow.Tree) 1 else 0

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            return when (val d = displayRows[position]) {
                is DisplayRow.App -> appView(d.proc, convertView, parent)
                is DisplayRow.Tree -> treeView(d.key, d.proc, convertView)
            }
        }
    }

    private fun appView(p: ProcScanner.Proc, convertView: View?, parent: ViewGroup?): View {
        val row: View
        val h: Row
        if (convertView is SwipeReveal && convertView.tag is Row) {
            row = convertView
            h = row.tag as Row
        } else {
            h = Row(host) { pkg, label -> keepAliveBySwipe(pkg, label) }
            row = h.reveal
            row.tag = h
        }
        // 复用的行可能还停在上一次的打开位移上：先复位，菜单选项按当前应用重填。
        h.reveal.closeNow()
        val key = p.key()
        // 长按保活：光线绕满一圈触发；仅对有包名且非本应用的目标启用。
        val canKeep = !p.packageName.isNullOrBlank() && p.packageName != host.packageName
        h.swipe?.bind(canKeep)
        h.keepPkg = p.packageName
        h.keepLabel = p.label
        // 先摘掉监听，避免复用时 isChecked 赋值触发误改
        h.check.setOnCheckedChangeListener(null)
        h.check.isChecked = selection[key] ?: true
        h.check.setOnCheckedChangeListener { _, checked ->
            selection[key] = checked
            updateStats()
        }
        val keptPkg = ForegroundKeepAlive.active(host)?.pkg
        val isKept = keptPkg != null && keptPkg == p.packageName
        h.name.text = if (isKept) "🛡 ${p.label}" else p.label
        // 保活状态翻转时播放一次成功动效（渐变 + 弹跳）；滚动复用直接设色，不残留动画。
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
        h.sub.text = p.identifier
        // 口径：总 = PSS 分摊；独立 = Private（清理可回收）；共享 = PSS−Private。
        // 三者恒满足 独立 + 共享 = 总，且跨进程相加不重复。
        h.rss.text = "总 ${MemoryReader.formatKb(p.totalKb)}"
        h.privateMem.text = "独立 ${mem(p, p.breakdown.privateKb)}"
        h.sharedMem.text = "共享 ${mem(p, p.breakdown.sharedPssKb)}"
        val isExpanded = expandedKeys.contains(key)
        h.expand.text = if (isExpanded) "▾" else "▸"
        h.expand.setOnClickListener { toggleExpand(key) }
        // 侧滑时按当前行的应用状态现填选项（保活 / 延长 / 取消）。
        h.prepareMenu = { fillKeepMenu(h, p) }
        return row
    }

    /** 侧滑露出的选项：三个按钮填满行高，点完立刻收回。 */
    private fun fillKeepMenu(h: Row, p: ProcScanner.Proc) {
        val host = h.reveal.menuHost
        host.removeAllViews()
        host.setBackgroundColor(Color.parseColor("#263238"))
        val pkg = p.packageName ?: ""
        val label = p.label
        val cfgMin = prefs.keepAliveMinutesFor(pkg)
        val cur = ForegroundKeepAlive.active(this.host)
        val isThis = cur != null && cur.pkg == pkg

        fun item(text: String, bg: String, click: () -> Unit) {
            val b = TextView(this.host).apply {
                this.text = text
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor(bg))
                    cornerRadius = px(3).toFloat()
                }
                setOnClickListener {
                    h.reveal.close()
                    click()
                }
            }.also { Anim.bindPress(it) }
            host.addView(b, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = px(2)
                marginEnd = px(2)
                topMargin = px(4)
                bottomMargin = px(4)
            })
        }

        if (isThis) {
            item("＋${cfgMin}分", "#2E7D32") { keepAliveMenuAction(pkg, label, Mode.EXTEND, cfgMin) }
            item("不定时", "#00838F") { keepAliveMenuAction(pkg, label, Mode.EXTEND, 0) }
            item("取消保活", "#C62828") { keepAliveMenuAction(pkg, label, Mode.CANCEL, 0) }
        } else {
            item("保活${cfgMin}分", "#2E7D32") { keepAliveMenuAction(pkg, label, Mode.PROTECT, cfgMin) }
            item("不定时", "#00838F") { keepAliveMenuAction(pkg, label, Mode.PROTECT, 0) }
            if (cur != null) {
                item("取消保活", "#C62828") {
                    keepAliveMenuAction(cur.pkg, cur.label, Mode.CANCEL, 0)
                }
            } else {
                item("收起", "#455A64") { }
            }
        }
    }

    private enum class Mode { PROTECT, EXTEND, CANCEL }

    /** 侧滑选项的执行入口：与悬浮窗、全部进程页共用同一套保活逻辑。 */
    private fun keepAliveMenuAction(pkg: String, label: String, mode: Mode, minutes: Int) {
        if (mode != Mode.CANCEL && pkg == host.packageName) {
            Toast.makeText(host, "不能保护本应用自身", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ShellExec.isAuthorized()) {
            Toast.makeText(host, "保活需要 Shizuku 授权", Toast.LENGTH_LONG).show()
            return
        }
        if (mode != Mode.CANCEL) Toast.makeText(host, "正在保活 $label…", Toast.LENGTH_SHORT).show()
        Thread {
            val r = when (mode) {
                Mode.PROTECT -> ForegroundKeepAlive.protect(host, pkg, label, minutes)
                Mode.EXTEND -> ForegroundKeepAlive.extend(host, minutes)
                Mode.CANCEL -> ForegroundKeepAlive.cancel(host)
            }
            handler.post {
                if (host.isFinishing) return@post
                Toast.makeText(host, r.message, Toast.LENGTH_LONG).show()
                adapter.notifyDataSetChanged()
            }
        }.start()
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.parseColor("#F5F5F5"))
        build()
    }

    private fun build() {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        tvHeader = TextView(host).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.WHITE)
            setPadding(px(12), px(9), px(12), px(9))
        }
        addView(tvHeader, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        val actions = LinearLayout(host).apply {
            orientation = HORIZONTAL
            setPadding(px(10), px(8), px(10), px(6))
        }
        val btnAll = Button(host).apply {
            text = "全选"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener {
                val all = items.isNotEmpty() && items.all { selection[it.key()] != false }
                items.forEach { selection[it.key()] = !all }
                adapter.notifyDataSetChanged()
                updateStats()
            }
        }
        btnRefresh = Button(host).apply {
            text = "刷新"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener { refresh(forceRefresh = true) }
        }
        actions.addView(btnAll, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        (btnAll.layoutParams as LayoutParams).rightMargin = px(4)
        actions.addView(btnRefresh, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(actions, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        tvStats = TextView(host).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#616161"))
            setPadding(px(14), 0, px(14), px(4))
        }
        addView(tvStats, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        tvLast = TextView(host).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#2E7D32"))
            setPadding(px(14), 0, px(14), px(6))
            visibility = GONE
        }
        addView(tvLast, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        listView = ListView(host).apply {
            dividerHeight = 1
            setDivider(android.graphics.drawable.ColorDrawable(Color.parseColor("#E0E0E0")))
            cacheColorHint = Color.TRANSPARENT
            adapter = this@CleanableView.adapter
        }
        addView(listView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        val footer = LinearLayout(host).apply {
            orientation = VERTICAL
            setPadding(px(12), px(8), px(12), px(12))
            setBackgroundColor(Color.parseColor("#ECEFF1"))
        }
        cbRemember = CheckBox(host).apply {
            text = "记住本次勾选（下次进入自动恢复）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#37474F"))
            isChecked = prefs.rememberCleanSelection
            setOnCheckedChangeListener { _, checked -> prefs.rememberCleanSelection = checked }
        }
        footer.addView(cbRemember, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        btnClean = Button(host).apply {
            text = "清理所选"
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#6A1B9A"))
                cornerRadius = px(8).toFloat()
            }
            setOnClickListener { cleanSelected() }
        }
        footer.addView(btnClean, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = px(6)
        })
        addView(footer, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    }

    private fun px(v: Int): Int = (v * host.resources.displayMetrics.density).toInt()

    private fun ProcScanner.Proc.key(): String = packageName ?: identifier

    /** 读不到细分内存时显示 —，不显示误导性的 0；读到 0 就是 0（用 valid 区分）。 */
    private fun mem(p: ProcScanner.Proc, kb: Long): String =
        if (!p.breakdown.usable) "—" else MemoryReader.formatKb(kb)

    // ---- 数据 ----

    fun onShown() {
        if (!loadedOnce) refresh()
    }

    fun refresh(forceRefresh: Boolean = false) {
        if (refreshing) return
        refreshing = true
        btnRefresh.isEnabled = false
        loadedOnce = true
        tvHeader.text = if (ShellExec.isAuthorized()) {
            val root = ProcessKiller.shizukuIsRoot()
            "● Shizuku ${if (root) "Root" else "ADB"} 模式 —— 可勾选清理用户 + 系统应用"
        } else {
            "● 普通模式 —— 授权 Shizuku 后可查看 / 清理更多进程"
        }
        tvHeader.setBackgroundColor(Color.parseColor(if (ShellExec.isAuthorized()) "#2E7D32" else "#EF6C00"))
        if (items.isEmpty()) tvStats.text = "扫描中…"
        val gen = ++listGeneration

        Thread {
            try {
                // 阶段一：只扫描 + 过滤，不读 smaps；快照命中时零扫描。
                val raw = RedundantCleaner.smartCandidatesFast(host, forceRefresh)
                handler.post {
                    if (host.isFinishing || host.isDestroyed || gen != listGeneration) return@post
                    applyItems(raw)
                }
                // 阶段二：只给候选进程补细分内存，快照命中时直接吃缓存。
                val enriched = ProcScanner.withBreakdowns(raw)
                handler.post {
                    if (host.isFinishing || host.isDestroyed || gen != listGeneration) return@post
                    ProcScanner.publishSnapshot(enriched)
                    applyItems(enriched)
                }
            } catch (_: Throwable) {
                handler.post {
                    if (host.isFinishing || host.isDestroyed || gen != listGeneration) return@post
                    if (items.isEmpty()) tvStats.text = "扫描失败，请点「刷新」重试"
                }
            } finally {
                // 统一复位刷新态：即使 post 被代际号/生命周期跳过，按钮也不会永久灰掉。
                handler.post {
                    if (host.isFinishing || host.isDestroyed) return@post
                    refreshing = false
                    btnRefresh.isEnabled = true
                }
            }
        }.start()
    }

    private fun applyItems(newItems: List<ProcScanner.Proc>) {
        // 显示上限来自设置（0=不限），与悬浮窗口径一致。
        val limit = prefs.cleanMaxRows
        items = if (limit > 0) newItems.take(limit) else newItems
        val remembered = prefs.redundantSelection
        if (selection.isEmpty()) {
            items.forEach { selection[it.key()] = remembered[it.key()] != false }
        } else {
            items.forEach { if (!selection.containsKey(it.key())) selection[it.key()] = remembered[it.key()] != false }
        }
        // 丢弃已不在列表里的展开项，避免残留显示。
        val liveKeys = items.map { it.key() }.toSet()
        expandedKeys.retainAll(liveKeys)
        treeCache.keys.retainAll(liveKeys)
        treeGeneration++
        rebuildDisplayRows()
        adapter.notifyDataSetChanged()
        updateStats()
    }

    // ---- 展开：进程 / 线程 ----

    private fun toggleExpand(key: String) {
        if (expandedKeys.contains(key)) {
            expandedKeys.remove(key)
            treeCache.remove(key)
            treeAnimated.remove(key)
        } else {
            expandedKeys.add(key)
            if (!treeCache.containsKey(key)) loadTree(key)
        }
        rebuildDisplayRows()
        adapter.notifyDataSetChanged()
    }

    private fun loadTree(key: String) {
        val gen = treeGeneration
        Thread {
            val tree = try { ProcScanner.processTree(key) } catch (_: Throwable) { emptyList() }
            handler.post {
                if (host.isFinishing || host.isDestroyed || gen != treeGeneration) return@post
                treeCache[key] = tree
                if (expandedKeys.contains(key)) {
                    rebuildDisplayRows()
                    adapter.notifyDataSetChanged()
                }
            }
        }.start()
    }

    private fun treeView(key: String, app: ProcScanner.Proc, convertView: View?): View {
        val wrap = (convertView as? LinearLayout)?.takeIf { it.tag == "tree" } ?: LinearLayout(host).apply {
            orientation = VERTICAL
            tag = "tree"
            setBackgroundColor(Color.parseColor("#EEEEEE"))
            setPadding(px(20), px(2), px(8), px(6))
        }
        wrap.removeAllViews()
        val tree = treeCache[key]
        if (tree == null) {
            wrap.addView(TextView(host).apply {
                text = "读取进程 / 线程…"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTextColor(Color.parseColor("#757575"))
                setPadding(px(4), px(3), 0, px(3))
            })
            return wrap
        }
        if (tree.isEmpty()) {
            wrap.addView(TextView(host).apply {
                text = "未读到进程（可能已退出，或权限不足）"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTextColor(Color.parseColor("#757575"))
                setPadding(px(4), px(3), 0, px(3))
            })
            return wrap
        }
        for (proc in tree) {
            val row = LinearLayout(host).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(4), px(4), 0, px(1))
            }
            val info = TextView(host).apply {
                val shortName = proc.name.substringAfterLast('/')
                text = "$shortName  pid=${proc.pid}  ${MemoryReader.formatKb(proc.rssKb)}\n线程 ${proc.threads.size}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(Color.parseColor("#37474F"))
            }
            row.addView(info, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            wrap.addView(row)
            val shown = proc.threads.take(8)
            shown.forEach { t ->
                wrap.addView(TextView(host).apply {
                    text = "└ tid=${t.tid} ${t.name}${if (t.state.isNotBlank()) " [${t.state}]" else ""}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    setTextColor(Color.parseColor("#607D8B"))
                    setPadding(px(14), 0, 0, 0)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            if (proc.threads.size > 8) {
                wrap.addView(TextView(host).apply {
                    text = "   …另有 ${proc.threads.size - 8} 个线程"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    setTextColor(Color.parseColor("#90A4AE"))
                    setPadding(px(14), 0, 0, 0)
                })
            }
        }
        // 数据首次到达时淡入一次；滚动复用/勾选刷新不重复动画。
        if (treeAnimated.add(key)) Anim.fadeIn(wrap)
        return wrap
    }

    private fun selectedItems(): List<ProcScanner.Proc> = items.filter { selection[it.key()] != false }

    private fun updateStats() {
        val sel = selectedItems()
        // 只统计细分真正可用的项：否则「总」把无法细分的进程也算进来、
        // 「独立/共享」却为 0，就会出现「总 ≠ 独立+共享」的错觉。
        val valid = sel.filter { it.breakdown.usable }
        val anyPss = valid.any { it.breakdown.pssBased }
        val total = valid.sumOf { it.breakdown.totalKb }   // PSS 口径跨进程不重复；映射口径为 RSS
        val priv = valid.sumOf { it.breakdown.privateKb }  // 独占页：清理后可直接回收
        val shared = valid.sumOf { it.breakdown.sharedPssKb }
        val unknown = sel.size - valid.size
        tvStats.text = if (items.isEmpty() && loadedOnce) {
            "无候选进程：普通模式权限受限，请授权 Shizuku 后点「刷新」"
        } else if (valid.isEmpty()) {
            "已选 ${sel.size} / ${items.size} 项 · 细分不可用（行内「总」为 RSS，需 Shizuku 授权后刷新）"
        } else {
            buildString {
                append("已选 ${sel.size} / ${items.size} 项 · 合计 ${MemoryReader.formatKb(total)}")
                append(" · 独立 ${MemoryReader.formatKb(priv)}（可回收）")
                append(" · 共享 ${MemoryReader.formatKb(shared)}")
                if (!anyPss) append("（映射口径，跨进程相加会重复）")
                if (unknown > 0) append(" · $unknown 项细分不可用")
            }
        }
        btnClean.text = "清理所选 (${sel.size})"
        btnClean.isEnabled = sel.isNotEmpty() && !cleaning
    }

    private fun cleanSelected() {
        if (cleaning) return
        if (!ShellExec.isAuthorized()) {
            Toast.makeText(host, "清理需要 Shizuku 授权", Toast.LENGTH_LONG).show()
            host.requestShizuku()
            return
        }
        val sel = selectedItems()
        if (sel.isEmpty()) {
            Toast.makeText(host, "未勾选任何应用", Toast.LENGTH_SHORT).show()
            return
        }

        // 是否记住本次勾选：开启才写记忆，关闭则保持已有记忆不变
        if (prefs.rememberCleanSelection) {
            val merged = prefs.redundantSelection.toMutableMap()
            items.forEach { merged[it.key()] = selection[it.key()] != false }
            prefs.redundantSelection = merged
        }

        val snap = RedundantCleaner.Preview(
            count = sel.size,
            // 预计可释放：用独立内存（Private）估算——共享页要等所有引用进程都退出
            // 才真正还回系统，按 RSS 算会明显虚高。细分不可用时回退 RSS。
            kb = sel.sumOf { if (it.breakdown.usable) it.breakdown.privateKb else it.rssKb },
            packages = sel.map { it.key() },
            pkgRss = sel.associate { it.key() to it.rssKb },
            pkgLabel = sel.associate { it.key() to it.label }
        )
        cleaning = true
        btnClean.text = "清理中…"
        btnClean.isEnabled = false
        Thread {
            val result = RedundantCleaner.cleanSnapshot(snap)
            handler.post {
                if (host.isFinishing || host.isDestroyed) return@post
                cleaning = false
                Toast.makeText(host, result.summary, Toast.LENGTH_LONG).show()
                // 清理完不再重扫：按确实成功的包名在本地精确移除，列表立即可用。
                val okSet = result.okNames.toSet()
                if (okSet.isNotEmpty()) {
                    listGeneration++
                    refreshing = false
                    items = items.filter { it.key() !in okSet }
                    okSet.forEach { selection.remove(it) }
                    adapter.notifyDataSetChanged()
                    if (items.isNotEmpty()) ProcScanner.publishSnapshot(items)
                }
                showLastResult(result.summary)
                updateStats()
            }
        }.start()
    }

    private fun showLastResult(summary: String) {
        tvLast.text = "上次清理：$summary"
        tvLast.visibility = VISIBLE
    }

    /**
     * 长按光线绕满一圈后触发：对指定应用保活（时长取分应用配置）。
     * 与悬浮窗、全部进程页共用 ForegroundKeepAlive 逻辑。
     */
    private fun keepAliveBySwipe(pkg: String, label: String) {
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
            // 已在保活：长按一次 = 延长配置时长
            Thread {
                val r = ForegroundKeepAlive.extend(host, prefs.keepAliveMinutesFor(pkg))
                handler.post { Toast.makeText(host, r.message, Toast.LENGTH_SHORT).show() }
            }.start()
            return
        }
        Toast.makeText(host, "正在保活 $label…", Toast.LENGTH_SHORT).show()
        Thread {
            val r = ForegroundKeepAlive.protect(host, pkg, label, prefs.keepAliveMinutesFor(pkg))
            handler.post {
                if (host.isFinishing) return@post
                Toast.makeText(host, r.message, Toast.LENGTH_LONG).show()
                adapter.notifyDataSetChanged()
            }
        }.start()
    }

    /** 行 View 复用容器。 */
    private class Row(
        ctx: android.content.Context,
        onKeepAlive: (String, String) -> Unit
    ) {
        val dp = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        // 当前行绑定的保活目标（随复用更新），以及长按手势组件。
        var keepPkg: String? = null
        var keepLabel: String = ""
        var swipe: SwipeKeepAlive? = null
        var lastKept: Boolean? = null   // 保活状态翻转检测，用于一次性动效
        /** 侧滑刚成立时由外部填选项（需要知道当前行的应用）。 */
        var prepareMenu: (() -> Unit)? = null

        val root = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(8), px(7), px(10), px(7))
            setBackgroundColor(Color.WHITE)
        }
        /** 侧滑露出选项的容器：内容(root)在上层，选项藏在背后贴边。 */
        val reveal = SwipeReveal(ctx, root)
        val check = CheckBox(ctx).apply { isFocusable = false }
        val name = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#212121"))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.parseColor("#8A8A8A"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val rss = TextView(ctx).apply {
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
        val expand = TextView(ctx).apply {
            text = "▸"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.parseColor("#757575"))
            gravity = Gravity.CENTER
            setPadding(px(6), 0, 0, 0)
            isClickable = true
        }

        init {
            root.addView(check, LinearLayout.LayoutParams(px(34), LinearLayout.LayoutParams.WRAP_CONTENT))
            val mid = LinearLayout(ctx).apply {
                orientation = VERTICAL
                addView(name)
                addView(sub)
            }
            root.addView(mid, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val right = LinearLayout(ctx).apply {
                orientation = VERTICAL
                gravity = Gravity.END
                addView(rss)
                addView(privateMem)
                addView(sharedMem)
            }
            root.addView(right, LinearLayout.LayoutParams(px(92), LinearLayout.LayoutParams.WRAP_CONTENT))
            root.addView(expand, LinearLayout.LayoutParams(px(24), LinearLayout.LayoutParams.WRAP_CONTENT))
            swipe = SwipeKeepAlive(root) {
                val pkg = keepPkg
                if (pkg != null) SwipeKeepAlive.KeepTarget(pkg, keepLabel) else null
            }.also { sk ->
                sk.onFired = { t -> onKeepAlive(t.pkg, t.label) }
                // 侧滑：整行跟着手指平移，选项从空出来的那一侧滑入。
                sk.onSwipeStart = {
                    prepareMenu?.invoke()
                    reveal.beginDrag()
                }
                sk.onSwipeDrag = { dx -> reveal.drag(dx) }
                sk.onSwipeEnd = { reveal.endDrag() }
                // 点空白处：菜单开着就先收回，否则什么也不做（勾选走复选框）。
                sk.onPress = { if (reveal.isOpen) reveal.close() }
            }
        }
    }
}
