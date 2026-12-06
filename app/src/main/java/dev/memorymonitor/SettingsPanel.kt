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

    private lateinit var btnInterval: Button
    private lateinit var btnThreshold: Button
    private lateinit var btnSize: Button
    private lateinit var btnOpacity: Button
    private lateinit var btnPosition: Button
    private lateinit var cbSwap: CheckBox
    private lateinit var cbBar: CheckBox
    private lateinit var cbDefaultExpanded: CheckBox
    private lateinit var cbFixed: CheckBox
    private lateinit var cbBoot: CheckBox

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

        addView(groupLabel("启动"))
        cbBoot = checkBox("开机自动启动") { prefs.bootStart = it }
        addView(cbBoot)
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
