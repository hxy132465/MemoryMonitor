package dev.memorymonitor

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

/**
 * 「进程与清理」页：两个标签 —— 全部进程 / 可清理。
 *
 * 之前进程管理和清理是两个独立页面、多个入口、多种叫法；现在合成一页两个标签，
 * 查看、搜索、结束单个、批量勾选清理都在同一处完成。
 */
class ProcessListActivity : Activity() {

    companion object {
        const val EXTRA_TAB = "tab"
        const val TAB_ALL = 0
        const val TAB_CLEAN = 1

        /** 统一的入口构造：默认进「全部进程」，清理入口进「可清理」。 */
        fun intentFor(context: Context, tab: Int): Intent =
            Intent(context, ProcessListActivity::class.java).putExtra(EXTRA_TAB, tab)
    }

    val prefs: Prefs by lazy { Prefs(this) }

    private lateinit var allView: AllProcessView
    private lateinit var cleanView: CleanableView
    private lateinit var tabAllText: TextView
    private lateinit var tabCleanText: TextView
    private lateinit var tabAllBar: View
    private lateinit var tabCleanBar: View
    private var currentTab = TAB_ALL

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        ProcScanner.resetCache()
        runOnUiThread {
            if (::allView.isInitialized) allView.refresh(forceRefresh = true)
            if (::cleanView.isInitialized) cleanView.refresh(forceRefresh = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "进程与清理"
        ShellExec.addPermissionListener(permissionListener)
        setContentView(buildUi())
        selectTab(intent.getIntExtra(EXTRA_TAB, TAB_ALL))
    }

    override fun onDestroy() {
        ShellExec.removePermissionListener(permissionListener)
        if (::allView.isInitialized) allView.onHidden()
        // 离开页面释放图标/映射，回到只保留悬浮窗的基线占用。
        ProcScanner.releaseCache()
        super.onDestroy()
    }

    private fun buildUi(): View {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F5F5F5"))
        }

        // 标签栏
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.WHITE)
            setPadding(px(4), px(2), px(4), 0)
        }
        val (tabAll, textAll, barAll) = tabView("全部进程", ::px)
        val (tabClean, textClean, barClean) = tabView("可清理", ::px)
        tabAllText = textAll
        tabAllBar = barAll
        tabCleanText = textClean
        tabCleanBar = barClean
        tabAll.setOnClickListener { selectTab(TAB_ALL) }
        tabClean.setOnClickListener { selectTab(TAB_CLEAN) }
        bar.addView(tabAll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(tabClean, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(bar, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        allView = AllProcessView(this)
        cleanView = CleanableView(this)
        cleanView.visibility = View.GONE
        container.addView(allView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        container.addView(cleanView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        root.addView(container, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        return root
    }

    /** 单个标签：文字 + 底部指示条。 */
    private fun tabView(label: String, px: (Int) -> Int): Triple<LinearLayout, TextView, View> {
        val text = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, px(11), 0, px(9))
        }
        val indicator = View(this)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            addView(indicator, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, px(2)
            ))
        }
        return Triple(wrap, text, indicator)
    }

    private fun selectTab(tab: Int) {
        currentTab = tab
        val allSelected = tab == TAB_ALL
        allView.visibility = if (allSelected) View.VISIBLE else View.GONE
        cleanView.visibility = if (allSelected) View.GONE else View.VISIBLE
        styleTab(tabAllText, tabAllBar, allSelected)
        styleTab(tabCleanText, tabCleanBar, !allSelected)
        // 占用率定时刷新只在「全部进程」可见时跑，切到「可清理」立即暂停。
        if (allSelected) allView.onShown() else allView.onHidden()
        // 清理页首次显示才扫描，之后切回直接复用已有列表。
        if (!allSelected) cleanView.onShown()
    }

    private fun styleTab(text: TextView, indicator: View, selected: Boolean) {
        text.setTextColor(Color.parseColor(if (selected) "#2E7D32" else "#757575"))
        text.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        indicator.setBackgroundColor(Color.parseColor(if (selected) "#2E7D32" else "#00000000"))
    }

    fun showCleanTab() = selectTab(TAB_CLEAN)

    fun requestShizuku() {
        if (ShellExec.isShizukuAvailable()) {
            ShellExec.requestPermission(4001)
        } else {
            Toast.makeText(this, "未检测到 Shizuku，请先安装 Shizuku Manager", Toast.LENGTH_LONG).show()
        }
    }
}
