package dev.memorymonitor

import android.graphics.Color
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 设置面板：外观 / 刷新与提醒 / 启动 三组，默认折叠。
 *
 * 从 MainActivity 拆出，主界面只负责「看内存 + 清理」，设置细节集中在这里，
 * 避免单个文件过长，也让首屏不被十几项设置淹没。
 */
class SettingsPanel(
    private val host: MainActivity,
    private val prefs: Prefs,
    private val onChange: () -> Unit
) : LinearLayout(host) {

    private val intervalValues = longArrayOf(500L, 1000L, 1500L, 2000L, 3000L, 5000L, 8000L, 10000L)
    private val intervalLabels = arrayOf("0.5 秒", "1 秒", "1.5 秒", "2 秒（推荐）", "3 秒", "5 秒", "8 秒", "10 秒")
    private val thresholdValues = intArrayOf(70, 75, 80, 85, 90, 95)
    private val thresholdLabels = thresholdValues.map { "$it%" }.toTypedArray()
    private val sizeValues = intArrayOf(80, 100, 125, 150)
    private val sizeLabels = arrayOf("小 (80%)", "标准 (100%)", "大 (125%)", "超大 (150%)")
    private val opacityValues = intArrayOf(50, 65, 85, 100)
    private val opacityLabels = arrayOf("50% (最透)", "65%", "85% (推荐)", "100% (不透明)")
    private val positionValues = intArrayOf(
        Prefs.PRESET_CUSTOM, Prefs.PRESET_TOP_LEFT, Prefs.PRESET_TOP_RIGHT,
        Prefs.PRESET_BOTTOM_LEFT, Prefs.PRESET_BOTTOM_RIGHT
    )
    private val positionLabels = arrayOf("自由拖动", "左上角", "右上角", "左下角", "右下角")
    // 保活时长选项：0=不定时，其余为分钟
    private val kaValues = intArrayOf(5, 10, 15, 30, 60, 120, 0)
    private val kaLabels = arrayOf("5 分钟", "10 分钟", "15 分钟", "30 分钟", "1 小时", "2 小时", "不定时")
    // 清理列表显示上限：0=不限
    private val cleanLimitValues = intArrayOf(30, 50, 100, 200, 500, 0)
    private val cleanLimitLabels = arrayOf("30 项", "50 项", "100 项", "200 项", "500 项", "不限制")

    private lateinit var btnInterval: Button
    private lateinit var btnKeepAliveDefault: Button
    private lateinit var btnKeepAliveApps: Button
    private lateinit var btnThreshold: Button
    private lateinit var btnSize: Button
    private lateinit var btnOpacity: Button
    private lateinit var btnPosition: Button
    private lateinit var cbSwap: CheckBox
    private lateinit var cbBar: CheckBox
    private lateinit var cbDefaultExpanded: CheckBox
    private lateinit var cbFixed: CheckBox
    private lateinit var cbBoot: CheckBox
    private lateinit var btnCleanLimit: Button
    private lateinit var cbCleanFg: CheckBox
    private lateinit var cbCleanCritical: CheckBox
    private lateinit var cbCleanNoPkg: CheckBox
    private lateinit var cbCleanSystem: CheckBox

    init {
        orientation = VERTICAL
        visibility = GONE
        build()
        sync()
    }

    private fun build() {
        addView(groupLabel("外观"))
        addView(sectionLabel("悬浮窗大小"))
        btnSize = choiceButton(sizeLabels) { pos, label ->
            prefs.windowScale = sizeValues[pos]
            btnSize.text = label
            onChange()
        }
        addView(btnSize, LP())
        bottomMargin(btnSize)

        addView(sectionLabel("背景透明度"))
        btnOpacity = choiceButton(opacityLabels) { pos, label ->
            prefs.opacity = opacityValues[pos]
            btnOpacity.text = label
            onChange()
        }
        addView(btnOpacity, LP())
        bottomMargin(btnOpacity)

        addView(sectionLabel("停靠位置"))
        btnPosition = choiceButton(positionLabels) { pos, label ->
            prefs.positionPreset = positionValues[pos]
            btnPosition.text = label
            onChange()
        }
        addView(btnPosition, LP())
        bottomMargin(btnPosition, small = true)

        cbFixed = checkBox("固定位置（禁止拖动）") { prefs.fixedPosition = it }
        addView(cbFixed)
        cbBar = checkBox("显示进度条") {
            prefs.showBar = it
            onChange()
        }
        addView(cbBar)
        cbDefaultExpanded = checkBox("默认展开详情") {
            prefs.defaultExpanded = it
            onChange()
        }
        addView(cbDefaultExpanded)
        cbSwap = checkBox("显示 Swap 占用") { prefs.showSwap = it }
        addView(cbSwap)

        addView(groupLabel("刷新与提醒"))
        addView(sectionLabel("刷新间隔（越长越省电）"))
        btnInterval = choiceButton(intervalLabels) { pos, label ->
            prefs.intervalMs = intervalValues[pos]
            btnInterval.text = label
            onChange()
        }
        addView(btnInterval, LP())
        bottomMargin(btnInterval)

        addView(sectionLabel("高占用提醒阈值"))
        btnThreshold = choiceButton(thresholdLabels) { pos, label ->
            prefs.warnThreshold = thresholdValues[pos]
            btnThreshold.text = label
            onChange()
        }
        addView(btnThreshold, LP())
        bottomMargin(btnThreshold, small = true)

        addView(groupLabel("保活时长"))
        addView(sectionLabel("默认时长（未单独配置的应用用此值）"))
        btnKeepAliveDefault = choiceButton(kaLabels) { pos, label ->
            prefs.keepAliveMinutes = kaValues[pos]
            btnKeepAliveDefault.text = label
            onChange()
        }
        addView(btnKeepAliveDefault, LP())
        bottomMargin(btnKeepAliveDefault)

        addView(sectionLabel("分应用配置（可为单个应用设不同时长）"))
        btnKeepAliveApps = Button(host).apply {
            text = "管理应用时长"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#212121"))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#BDBDBD"))
            }
            setOnClickListener { showPerAppKeepAlive() }
        }
        addView(btnKeepAliveApps, LP())
        bottomMargin(btnKeepAliveApps, small = true)

        addView(groupLabel("清理过滤"))
        addView(sectionLabel("清理列表最多显示多少项"))
        btnCleanLimit = choiceButton(cleanLimitLabels) { pos, label ->
            prefs.cleanMaxRows = cleanLimitValues[pos]
            btnCleanLimit.text = label
            onChange()
        }
        addView(btnCleanLimit, LP())
        bottomMargin(btnCleanLimit, small = true)

        addView(sectionLabel("哪些进程列入清理候选（改动后下次展开生效）"))
        cbCleanFg = checkBox("包含前台应用（默认不含，避免误停正在用的应用）") {
            prefs.cleanIncludeForeground = it
            onFilterChanged()
        }
        addView(cbCleanFg)
        cbCleanCritical = checkBox("包含关键组件（SystemUI / 桌面 / 电话等，危险）") {
            prefs.cleanIncludeCritical = it
            onFilterChanged()
        }
        addView(cbCleanCritical)
        cbCleanNoPkg = checkBox("包含无包名进程（原生守护 / 内核线程，危险）") {
            prefs.cleanIncludeNoPkg = it
            onFilterChanged()
        }
        addView(cbCleanNoPkg)
        cbCleanSystem = checkBox("包含系统应用（关闭则只列出用户应用）") {
            prefs.cleanIncludeSystem = it
            onFilterChanged()
        }
        addView(cbCleanSystem)

        addView(groupLabel("启动"))
        cbBoot = checkBox("开机自动启动") { prefs.bootStart = it }
        addView(cbBoot)
    }

    /** 过滤规则变化：作废旧的内存快照，让下次展开按新规则重扫。 */
    private fun onFilterChanged() {
        ProcScanner.invalidateSnapshot()
        onChange()
    }

    /** 分应用保活时长管理：列出已安装应用，逐个设置/清除独立时长。 */
    private fun showPerAppKeepAlive() {
        val pm = host.packageManager
        val apps = try {
            pm.getInstalledPackages(0)
                .map { pi -> pi.packageName to pi.applicationInfo?.loadLabel(pm)?.toString() }
                .filter { (pkg, _) -> pkg != host.packageName }
                .sortedBy { (_, label) -> label ?: "" }
        } catch (_: Throwable) { emptyList() }
        if (apps.isEmpty()) {
            android.widget.Toast.makeText(host, "未读取到应用列表", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val configured = LinkedHashMap(prefs.keepAlivePerApp)
        val names = apps.map { (pkg, label) ->
            val cur = configured[pkg]
            val curText = if (cur == null) "（默认 ${prefs.keepAliveMinutes} 分钟）"
                else if (cur == 0) "不定时" else "$cur 分钟"
            "${label ?: pkg}  —  $curText"
        }.toTypedArray()

        android.app.AlertDialog.Builder(host)
            .setTitle("选择应用设置保活时长")
            .setItems(names) { _, which ->
                val pkg = apps[which].first
                val label = apps[which].second ?: pkg
                val checked = kaValues.indexOf(configured[pkg] ?: prefs.keepAliveMinutes).let { if (it >= 0) it else 1 }
                android.app.AlertDialog.Builder(host)
                    .setTitle("${label} 的保活时长")
                    .setSingleChoiceItems(kaLabels, checked) { d, pos ->
                        val v = kaValues[pos]
                        if (v == prefs.keepAliveMinutes) prefs.setKeepAliveMinutesFor(pkg, -1)
                        else prefs.setKeepAliveMinutesFor(pkg, v)
                        d.dismiss()
                        onChange()
                    }
                    .setNeutralButton("清除（用默认）") { _, _ ->
                        prefs.setKeepAliveMinutesFor(pkg, -1)
                        onChange()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 用 Prefs 里的当前值刷新各控件显示（进入页面时调用一次）。 */
    fun sync() {
        btnInterval.text = intervalLabels[
            intervalValues.indexOf(prefs.intervalMs).let { if (it >= 0) it else 3 }]
        btnThreshold.text = thresholdLabels[
            thresholdValues.indexOf(prefs.warnThreshold).let { if (it >= 0) it else 3 }]
        btnSize.text = sizeLabels[
            sizeValues.indexOf(prefs.windowScale).let { if (it >= 0) it else 1 }]
        btnOpacity.text = opacityLabels[
            opacityValues.indexOf(prefs.opacity).let { if (it >= 0) it else 2 }]
        btnPosition.text = positionLabels[
            positionValues.indexOf(prefs.positionPreset).let { if (it >= 0) it else 0 }]
        cbFixed.isChecked = prefs.fixedPosition
        cbBar.isChecked = prefs.showBar
        cbDefaultExpanded.isChecked = prefs.defaultExpanded
        cbSwap.isChecked = prefs.showSwap
        cbBoot.isChecked = prefs.bootStart
        val ka = prefs.keepAliveMinutes
        btnKeepAliveDefault.text = kaLabels[kaValues.indexOf(ka).let { if (it >= 0) it else 1 }]
        val n = prefs.keepAlivePerApp.size
        btnKeepAliveApps.text = if (n == 0) "管理应用时长" else "管理应用时长（已配置 $n 个）"
        btnCleanLimit.text = cleanLimitLabels[
            cleanLimitValues.indexOf(prefs.cleanMaxRows).let { if (it >= 0) it else 4 }]
        cbCleanFg.isChecked = prefs.cleanIncludeForeground
        cbCleanCritical.isChecked = prefs.cleanIncludeCritical
        cbCleanNoPkg.isChecked = prefs.cleanIncludeNoPkg
        cbCleanSystem.isChecked = prefs.cleanIncludeSystem
    }

    // ---- 小控件 ----

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun LP() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun bottomMargin(v: android.view.View, small: Boolean = false) {
        (v.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = dp(if (small) 6 else 10)
    }

    private fun groupLabel(text: String) = TextView(host).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(Color.parseColor("#9E9E9E"))
        setPadding(0, dp(10), 0, dp(6))
    }

    private fun sectionLabel(text: String) = TextView(host).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(Color.parseColor("#616161"))
    }

    /** 单选对话框按钮，避免框架 Spinner 弹窗的兼容问题。 */
    private fun choiceButton(labels: Array<String>, onPick: (Int, String) -> Unit): Button =
        Button(host).apply {
            text = labels[0]
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#212121"))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#BDBDBD"))
            }
            setOnClickListener {
                android.app.AlertDialog.Builder(host)
                    .setTitle("请选择")
                    .setSingleChoiceItems(labels, labels.indexOf(text)) { dialog, which ->
                        onPick(which, labels[which])
                        dialog.dismiss()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }

    private fun checkBox(text: String, onChange: (Boolean) -> Unit) = CheckBox(host).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(Color.parseColor("#424242"))
        setOnCheckedChangeListener { _, checked -> onChange(checked) }
    }
}
