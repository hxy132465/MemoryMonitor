package dev.memorymonitor

import rikka.shizuku.Shizuku

/**
 * Ends processes with methods that actually work under Shizuku.
 *
 * Key fact: in ADB mode Shizuku's shell (uid 2000) has CapEff=0, so
 * `kill -9 <pid>` on an app process (uid u0_a*) returns EPERM and the process
 * survives. `am force-stop <package>` is dispatched by ActivityManager and DOES
 * work from the shell uid, so it is the primary method for packaged apps —
 * this includes system apps with a package name (the user asked to allow
 * cleaning system processes). Raw `kill -9` is only used for package-less
 * native processes when Shizuku is running as root.
 *
 * Safety model: only a tiny set of CRITICAL components is protected (those
 * whose death would reboot the phone, black out the screen or cut Shizuku).
 * All other system apps are allowed to be force-stopped; persistent ones will
 * simply be recreated by the system.
 */
object ProcessKiller {

    data class Outcome(
        val success: Boolean,
        val method: String,
        val detail: String
    )

    /**
     * Only truly critical packages are protected. Killing any of these would
     * black out the screen, drop the launcher / SystemUI, cut Shizuku access,
     * or kill this app itself. Everything else with a package name — including
     * ordinary system apps — is now allowed to be force-stopped.
     */
    private val CRITICAL_PACKAGES = setOf(
        // 框架自身：force-stop 它等于自毁系统
        "android",
        "com.android.systemui",
        "com.android.launcher3",
        "com.android.launcher",
        "com.google.android.launcher",
        "com.android.settings",
        "com.android.shell",
        // 通信/连接类：停掉会丢信号/断蓝牙，且不一定能自行恢复
        "com.android.phone",
        "com.android.bluetooth",
        "com.android.nfc",
        "moe.shizuku.privileged.api",
        "moe.shizuku.manager",
        "dev.memorymonitor"
    )

    /** True when the Shizuku service itself runs as root (not ADB shell). */
    fun shizukuIsRoot(): Boolean = try {
        ShellExec.isAuthorized() && Shizuku.getUid() == 0
    } catch (_: Throwable) {
        false
    }

    /** Whether [pkg] is one of the critical packages that must stay out of the clean list. */
    fun isCriticalPackage(pkg: String?): Boolean = pkg != null && pkg in CRITICAL_PACKAGES

    /**
     * Returns a non-null reason when the process must not be killed.
     *
     * System processes are NO LONGER blocked wholesale. We only guard:
     *   - this app itself
     *   - package-less native / kernel processes (system_server, zygote,
     *     surfaceflinger, netd, kernel threads ...): killing them would reboot
     *     or corrupt the system, and ADB mode cannot signal them anyway
     *   - a tiny list of critical packages (SystemUI, launcher, Shizuku, ...)
     * Every system app that has a package name and is not critical is allowed.
     */
    fun protectionReason(p: ProcScanner.Proc, selfPid: Int): String? {
        if (p.pid == selfPid) return "自身进程"
        val pkg = p.packageName
        if (pkg.isNullOrBlank()) {
            // No package: native daemon or kernel thread. System-level ones are
            // dangerous (and unreachable in ADB mode) — keep them protected.
            if (p.uid in 0..9999 || p.comm.startsWith("[")) return "系统原生进程/内核线程"
            return null
        }
        if (pkg in CRITICAL_PACKAGES) return "关键组件（$pkg）"
        return null
    }

    /**
     * Kill a single process. Call from a background thread.
     */
    fun kill(p: ProcScanner.Proc): Outcome {
        val pkg = p.packageName
        if (!pkg.isNullOrBlank()) {
            // Works from shell UID because ActivityManager performs the kill.
            val r = ShellExec.run(arrayOf("am", "force-stop", pkg))
            val alive = waitGone(p.pid)
            return Outcome(
                success = !alive,
                method = "am force-stop $pkg",
                detail = when {
                    !alive -> "已强制停止该应用（含其所有进程）"
                    r.exitCode != 0 -> "force-stop 失败：${r.stderr.ifBlank { "退出码 ${r.exitCode}" }}"
                    else -> "命令已执行，但进程仍存活"
                }
            )
        }

        // Package-less native process: only root can signal an arbitrary UID.
        if (!shizukuIsRoot()) {
            return Outcome(
                success = false,
                method = "kill -9",
                detail = "无包名进程需要 Shizuku Root 模式；ADB 模式无权限结束"
            )
        }
        val r = ShellExec.run(arrayOf("kill", "-9", p.pid.toString()))
        val alive = waitGone(p.pid)
        return Outcome(
            success = !alive,
            method = "kill -9 ${p.pid}",
            detail = if (!alive) "已结束" else "命令已执行，但进程仍存活：${r.stderr}"
        )
    }

    /**
     * End all processes belonging to the given packages in one pass.
     *
     * 成功与否用"进程是否真的消失"实测，而不是 am force-stop 的 exitCode：
     * force-stop 对未运行的包、persistent 系统应用都会返回 0，但内存并未释放，
     * 只看 exitCode 会让"已清理 N 项"虚高（与用户此前反馈的"数字对不上"同源）。
     * 口径与单进程 kill() 的 waitGone 保持一致。
     */
    fun killPackages(packages: Collection<String>): Pair<Int, List<String>> {
        val failures = mutableListOf<String>()
        var ok = 0
        for (pkg in packages.distinct()) {
            val r = ShellExec.run(arrayOf("am", "force-stop", pkg))
            // 命令本身失败：直接记失败
            if (r.exitCode != 0) {
                failures.add("$pkg(${r.stderr.ifBlank { r.exitCode.toString() }})")
                continue
            }
            // 命令成功但进程仍存活（未运行包 / persistent 被系统立即重建）：
            // 短轮询实测，与单进程 waitGone 同口径。
            if (packageGone(pkg)) ok++
            else failures.add("$pkg(进程仍存活)")
        }
        return ok to failures
    }

    /** force-stop 是异步的：短暂轮询 pidof，确认该包进程确实消失。 */
    private fun packageGone(pkg: String, attempts: Int = 5): Boolean {
        repeat(attempts) {
            val r = ShellExec.run(arrayOf("pidof", pkg))
            val alive = r.stdout.split(Regex("\\s+")).any { it.toIntOrNull() != null }
            if (!alive) return true
            try { Thread.sleep(120) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        val r = ShellExec.run(arrayOf("pidof", pkg))
        return r.stdout.split(Regex("\\s+")).none { it.toIntOrNull() != null }
    }

    /** Poll a few times because force-stop / SIGKILL are asynchronous. */
    private fun waitGone(pid: Int, attempts: Int = 6): Boolean {
        repeat(attempts) {
            if (!isAlive(pid)) return false
            try { Thread.sleep(150) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        return isAlive(pid)
    }

    private fun isAlive(pid: Int): Boolean {
        val r = ShellExec.run(arrayOf("ps", "-p", pid.toString(), "-o", "PID="))
        return r.stdout.lines().any { it.trim() == pid.toString() }
    }
}
