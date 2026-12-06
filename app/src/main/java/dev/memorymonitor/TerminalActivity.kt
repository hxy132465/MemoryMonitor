package dev.memorymonitor

import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

/** Minimal interactive shell backed by Shizuku (or app-level fallback). */
class TerminalActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val history = mutableListOf<String>()
    private var historyIndex = 0
    private var cwd = "/"
    private var busy = false

    private lateinit var tvOutput: TextView
    private lateinit var tvPrompt: TextView
    private lateinit var scroll: ScrollView
    private lateinit var editCommand: EditText
    private lateinit var btnRun: Button
    private lateinit var tvMode: TextView

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        val granted = grantResult == PackageManager.PERMISSION_GRANTED
        runOnUiThread {
            updateModeBanner()
            if (granted) {
                appendLine("[Shizuku] 授权成功，已切换到高权限 Shell")
            } else {
                appendLine("[Shizuku] 授权被拒绝，使用普通 Shell")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Shell 终端"
        ShellExec.addPermissionListener(permissionListener)
        setContentView(buildUi())
        updateModeBanner()
        appendLine("内存检测器 Shell v1.0")
        appendLine("输入 help 查看可用命令；上/下方向键切换历史。")
        appendLine("")
        updatePrompt()
    }

    override fun onDestroy() {
        ShellExec.removePermissionListener(permissionListener)
        super.onDestroy()
    }

    private fun buildUi(): View {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
        }

        // Mode banner
        tvMode = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2E7D32"))
            setPadding(px(12), px(8), px(12), px(8))
        }
        root.addView(tvMode, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        // Scrollable output
        scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
        }
        tvOutput = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#E0E0E0"))
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(px(12), px(10), px(12), px(10))
        }
        scroll.addView(tvOutput, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // Prompt + input row
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1E1E1E"))
            setPadding(px(8), px(6), px(8), px(6))
        }
        tvPrompt = TextView(this).apply {
            text = "$ "
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#66BB6A"))
            typeface = Typeface.MONOSPACE
        }
        editCommand = EditText(this).apply {
            hint = "输入命令…"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#757575"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
            background = null
            isSingleLine = true
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_GO ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                    runCommand()
                    true
                } else false
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> { recallHistory(-1); true }
                        KeyEvent.KEYCODE_DPAD_DOWN -> { recallHistory(1); true }
                        else -> false
                    }
                } else false
            }
        }
        btnRun = Button(this).apply {
            text = "执行"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#2E7D32"))
                cornerRadius = px(8).toFloat()
            }
            setOnClickListener { runCommand() }
        }
        inputRow.addView(tvPrompt)
        inputRow.addView(editCommand, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(btnRun)
        root.addView(inputRow, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        // Toolbar row
        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#1E1E1E"))
            setPadding(px(8), px(4), px(8), px(8))
        }
        tools.addView(makeToolButton("清屏") { tvOutput.text = "" })
        tools.addView(makeToolButton("授权Shizuku") { requestAuth() })
        tools.addView(makeToolButton("help") { editCommand.setText("help"); runCommand() })
        root.addView(tools, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        return root
    }

    private fun makeToolButton(label: String, click: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#B0BEC5"))
            setBackgroundColor(Color.TRANSPARENT)
            setPadding((6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt())
            setOnClickListener { click() }
        }
    }

    private fun updateModeBanner() {
        val available = ShellExec.isShizukuAvailable()
        val authorized = ShellExec.isAuthorized()
        tvMode.text = when {
            authorized -> "● Shizuku 高权限模式（可访问所有进程）"
            available -> "● Shizuku 已安装但未授权 —— 点击「授权Shizuku」"
            else -> "● 普通模式（仅应用级权限）—— 建议安装 Shizuku 并授权"
        }
        tvMode.setBackgroundColor(
            Color.parseColor(if (authorized) "#2E7D32" else "#EF6C00")
        )
    }

    private fun requestAuth() {
        if (!ShellExec.isShizukuAvailable()) {
            Toast.makeText(this, "未检测到 Shizuku，请先安装并启动 Shizuku", Toast.LENGTH_LONG).show()
            appendLine("[!] 未检测到 Shizuku。请安装 Shizuku Manager 并通过无线调试/ROOT 启动。")
        } else {
            ShellExec.requestPermission(REQ_SHIZUKU)
            appendLine("[*] 已请求 Shizuku 授权，请在弹窗中确认。")
        }
    }

    private fun runCommand() {
        if (busy) return
        val cmd = editCommand.text.toString().trim()
        if (cmd.isEmpty()) return
        editCommand.setText("")
        if (cmd.isNotEmpty() && (history.isEmpty() || history.last() != cmd)) history.add(cmd)
        historyIndex = history.size

        appendLine("$ $cmd")
        if (cmd == "clear") {
            tvOutput.text = ""
            return
        }
        if (cmd == "help") {
            appendLine(
                "内置: help, clear, cd <dir>, pwd, exit\n" +
                "系统: 任意 sh 命令 (ls, cat, ps, top, getprop, pm, am, dumpsys …)\n" +
                "提示: 上/下方向键翻阅历史命令。"
            )
            return
        }

        busy = true
        btnRun.isEnabled = false
        Thread {
            val result = if (cmd == "cd" || cmd.startsWith("cd ")) {
                val target = cmd.removePrefix("cd").trim().ifEmpty { "/" }
                val abs = if (target.startsWith("/")) target else "$cwd/$target"
                val check = ShellExec.runShell("test -d '$abs' && echo ok || echo no", cwd)
                if (check.output.trim() == "ok") {
                    cwd = normalizePath(abs)
                    ShellExec.ShellResult("", "", 0, cwd, check.usedShizuku)
                } else {
                    ShellExec.ShellResult("", "cd: $target: 无此目录", 1, cwd, check.usedShizuku)
                }
            } else if (cmd == "pwd") {
                ShellExec.ShellResult(cwd, "", 0, cwd, ShellExec.isAuthorized())
            } else {
                ShellExec.runShell(cmd, cwd)
            }
            handler.post {
                cwd = result.cwd
                if (result.output.isNotEmpty()) appendLine(result.output)
                if (result.error.isNotEmpty()) appendLine("[stderr] ${result.error}")
                updatePrompt()
                busy = false
                btnRun.isEnabled = true
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }
        }.start()
    }

    private fun normalizePath(path: String): String {
        val parts = path.split("/").fold(mutableListOf<String>()) { acc, p ->
            when {
                p.isEmpty() || p == "." -> acc
                p == ".." -> { if (acc.isNotEmpty()) acc.removeAt(acc.lastIndex); acc }
                else -> { acc.add(p); acc }
            }
        }
        return "/" + parts.joinToString("/")
    }

    private fun recallHistory(delta: Int) {
        if (history.isEmpty()) return
        historyIndex = (historyIndex + delta).coerceIn(0, history.size)
        editCommand.setText(if (historyIndex < history.size) history[historyIndex] else "")
        editCommand.setSelection(editCommand.text.length)
    }

    private fun appendLine(text: String) {
        val cur = tvOutput.text.toString()
        tvOutput.text = if (cur.isEmpty()) text else "$cur\n$text"
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun updatePrompt() {
        val short = if (cwd.length > 18) "…" + cwd.takeLast(17) else cwd
        tvPrompt.text = "$short $ "
    }

    companion object {
        private const val REQ_SHIZUKU = 3001
    }
}
