package dev.memorymonitor

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import moe.shizuku.server.IShizukuService
import java.lang.reflect.Constructor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Thin shell executor. Prefers Shizuku (ADB/root level) when available and authorized,
 * otherwise falls back to a normal app-level process (limited but still useful).
 */
object ShellExec {

    data class Result(
        val stdout: String,
        val stderr: String,
        val exitCode: Int,
        val usedShizuku: Boolean
    ) {
        val combined: String
            get() = buildString {
                if (stdout.isNotEmpty()) append(stdout)
                if (stderr.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append("[stderr] ").append(stderr)
                }
                if (exitCode != 0 && isNotEmpty()) append("\n[exit ").append(exitCode).append(']')
            }
    }

    /** Whether the Shizuku service (manager app) is installed and running. */
    fun isShizukuAvailable(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    /** Whether our app has been granted Shizuku permission. */
    fun isAuthorized(): Boolean = try {
        isShizukuAvailable() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun requestPermission(requestCode: Int) {
        try {
            if (isShizukuAvailable()) Shizuku.requestPermission(requestCode)
        } catch (_: Throwable) {
        }
    }

    fun addPermissionListener(listener: Shizuku.OnRequestPermissionResultListener) {
        try { Shizuku.addRequestPermissionResultListener(listener) } catch (_: Throwable) {}
    }

    fun removePermissionListener(listener: Shizuku.OnRequestPermissionResultListener) {
        try { Shizuku.removeRequestPermissionResultListener(listener) } catch (_: Throwable) {}
    }

    /**
     * 单条 shell 命令的最长等待时间。
     *
     * 之前没有超时：readText() 是阻塞读，一旦子进程不关闭 stdout
     * （某些 ROM 的 dumpsys/ps 在异常时会挂住、Shizuku binder 卡死、管道破裂），
     * 调用线程就永久阻塞。进程页的刷新线程正是这样卡死，refreshing 再也不复位。
     * 这里是所有 shell 调用的统一兜底：宁可返回一次失败，也不让 UI 线程链永久挂起。
     */
    private const val TIMEOUT_SEC = 12L

    /** Run a raw argv command, with a hard timeout so no caller can hang forever. */
    fun run(argv: Array<String>): Result = run(argv, TIMEOUT_SEC)

    /**
     * @param timeoutSec 硬超时（秒）。超时后强制销毁子进程并返回超时结果，
     *                   绝不让调用线程（尤其是进程页的刷新线程）永久挂起。
     *
     * 读流逻辑放在独立 FutureTask 里，主线程带超时 get：这样既保留原样
     * 完整读取 stdout/stderr（不丢 smaps 等大输出），又能在任务卡死时脱身。
     */
    internal fun run(argv: Array<String>, timeoutSec: Long): Result {
        val useShizuku = isAuthorized()
        val holder = ProcessHolder()
        val task = FutureTask {
            val process = try {
                if (holder.useShizuku) newShizukuProcess(argv)
                else Runtime.getRuntime().exec(argv)
            } catch (e: Throwable) {
                return@FutureTask Result("", "执行失败: ${e.message}", -1, holder.useShizuku)
            }
            holder.process = process
            val stdout = try {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Throwable) { "" }
            val stderr = try {
                process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Throwable) { "" }
            val code = try { process.waitFor() } catch (_: InterruptedException) { -1 }
            Result(stdout.trimEnd(), stderr.trimEnd(), code, holder.useShizuku)
        }
        holder.useShizuku = useShizuku
        val worker = Thread(task, "mm-shell").apply { isDaemon = true }
        worker.start()
        return try {
            task.get(timeoutSec, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            // 超时：强杀子进程。读流线程会因流关闭而自行结束。
            try { holder.process?.destroyForcibly() } catch (_: Throwable) {}
            Result("", "命令超时(${timeoutSec}s)已终止", -1, useShizuku)
        } catch (e: Throwable) {
            try { holder.process?.destroyForcibly() } catch (_: Throwable) {}
            Result("", "执行失败: ${e.message}", -1, useShizuku)
        }
    }

    private class ProcessHolder {
        @Volatile var process: Process? = null
        @Volatile var useShizuku: Boolean = false
    }

    /** Build a Shizuku remote process through IShizukuService (13.x API). */
    private fun newShizukuProcess(argv: Array<String>): Process {
        val binder = Shizuku.getBinder()
            ?: throw IllegalStateException("Shizuku binder 不可用")
        val service = IShizukuService.Stub.asInterface(binder)
        val remote = service.newProcess(argv, null, null)
            ?: throw IllegalStateException("无法创建远程进程")
        val ctor: Constructor<ShizukuRemoteProcess> =
            ShizukuRemoteProcess::class.java.getDeclaredConstructor(
                Class.forName("moe.shizuku.server.IRemoteProcess")
            ).apply { isAccessible = true }
        return ctor.newInstance(remote)
    }

    /** Run a command through `sh -c`, returning also the shell's final cwd. */
    fun runShell(command: String, cwd: String): ShellResult {
        val safeCwd = cwd.ifEmpty { "/" }.replace("'", "'\\''")
        val wrapped = "cd '$safeCwd' >/dev/null 2>&1 || cd /; $command; " +
                "printf '\\n__MM_PWD__%s\\n' \"\$PWD\""
        val r = run(arrayOf("sh", "-c", wrapped))
        var newCwd = cwd
        val outLines = mutableListOf<String>()
        var capturingPwd = false
        for (line in r.stdout.lines()) {
            if (line.startsWith("__MM_PWD__")) {
                newCwd = line.removePrefix("__MM_PWD__")
                capturingPwd = false
                continue
            }
            outLines.add(line)
        }
        return ShellResult(
            output = outLines.joinToString("\n").trimEnd(),
            error = r.stderr,
            exitCode = r.exitCode,
            cwd = newCwd,
            usedShizuku = r.usedShizuku
        )
    }

    data class ShellResult(
        val output: String,
        val error: String,
        val exitCode: Int,
        val cwd: String,
        val usedShizuku: Boolean
    ) {
        val display: String
            get() = buildString {
                if (output.isNotEmpty()) append(output)
                if (error.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append("[stderr] ").append(error)
                }
            }
    }

    fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
