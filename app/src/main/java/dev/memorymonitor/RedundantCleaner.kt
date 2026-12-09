package dev.memorymonitor

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager

/**
 * On-demand cleaner for reclaimable processes.
 *
 * LOW-FOOTPRINT design: no background service, no polling, no timers.
 * Everything runs only when the user explicitly taps the tile / overlay
 * button / dialog confirm, on a short-lived caller thread, then releases.
 *
 * It covers two groups (the user asked to allow cleaning system processes):
 *  1) system apps with a package name that are not critical components
 *  2) background user apps that are safe to force-stop
 * Only truly critical components (system_server / native daemons / SystemUI /
 * launcher / Shizuku / this app) stay protected; ordinary system apps are now
 * included. The remembered selection (Prefs.redundantSelection) decides
 * inclusion per package: a package stored as false is excluded; everything
 * else is included.
 */
object RedundantCleaner {

    /**
     * 清理候选的过滤规则，全部来自设置面板。
     * 每项为 true 表示「把这一类也列入候选」；自身进程永远排除，不受配置影响。
     */
    data class CleanFilter(
        val includeForeground: Boolean = false,
        val includeCritical: Boolean = false,
        val includeNoPkg: Boolean = false,
        val includeSystem: Boolean = true,
    ) {
        companion object {
            fun from(prefs: Prefs) = CleanFilter(
                includeForeground = prefs.cleanIncludeForeground,
                includeCritical = prefs.cleanIncludeCritical,
                includeNoPkg = prefs.cleanIncludeNoPkg,
                includeSystem = prefs.cleanIncludeSystem,
            )
        }
    }

    data class Result(
        val ok: Int,
        val total: Int,
        val freedKb: Long,
        val okNames: List<String>,
        val failNames: List<String>
    ) {
        val summary: String
            get() = when {
                total == 0 -> "没有可清理的进程"
                failNames.isEmpty() -> "已清理 $ok 项，释放约 ${MemoryReader.formatKb(freedKb)}"
                ok == 0 -> "清理失败：${failNames.joinToString("、")}"
                else -> "已清理 $ok/$total 项，释放约 ${MemoryReader.formatKb(freedKb)}；失败：${failNames.joinToString("、")}"
            }
    }

    /**
     * The package the user is currently in front of. Never cleaned: stopping it
     * would kill the app in use and switch tasks (looks like an unwanted jump).
     */
    private fun foreground(): String? = ProcScanner.foregroundPackage()

    /** System apps that are safe to force-stop (not critical, not foreground). */
    fun cachedSystemCandidates(pm: PackageManager, am: ActivityManager, selfPid: Int): List<ProcScanner.Proc> {
        val fg = foreground()
        return ProcScanner.scan(pm, am).filter { p ->
            p.isSystem &&
                    !p.packageName.isNullOrBlank() &&
                    p.pid != selfPid &&
                    p.packageName != fg &&
                    ProcessKiller.protectionReason(p, selfPid) == null
        }
    }

    /** Background user apps that are safe to force-stop (not foreground). */
    fun userAppCandidates(procs: List<ProcScanner.Proc>, selfPid: Int): List<ProcScanner.Proc> {
        val fg = foreground()
        return procs.filter { p ->
            !p.isSystem &&
                    !p.packageName.isNullOrBlank() &&
                    p.pid != selfPid &&
                    p.packageName != fg &&
                    ProcessKiller.protectionReason(p, selfPid) == null
        }
    }

    /**
     * 纯内存过滤：从「已扫描好的进程列表」里挑出可清理候选。
     * 不触发任何扫描/shell，因此复用快照时可以瞬间得到结果。
     *
     * 同一个应用的多个进程（:push / :remote / :sandbox 等）会合并成一条，
     * 内存按总和计：清理一个包实际会 force-stop 它所有进程，
     * 释放量应是这些进程之和，而不是只算最大那个。
     * 无包名进程无法用 am force-stop 清理，因此不进入候选。
     */
    fun smartCandidatesFrom(
        all: List<ProcScanner.Proc>,
        selfPid: Int,
        filter: CleanFilter = CleanFilter()
    ): List<ProcScanner.Proc> {
        val fg = foreground()
        val eligible = all.filter { p ->
            val pkg = p.packageName
            // 自身进程永远排除：force-stop 自己会导致应用自杀，不受设置影响。
            if (p.pid == selfPid) return@filter false
            // 无包名进程（native daemon / 内核线程）：默认排除，可在设置里放行。
            // 放行时仍需满足「关键组件」开关——内核/系统原生进程即使放行无包名也
            // 属于高危，由 critical 开关统一把关，避免误停 system_server / zygote。
            if (pkg.isNullOrBlank()) {
                if (!filter.includeNoPkg) return@filter false
                val native = p.uid in 0..9999 || p.comm.startsWith("[")
                if (native && !filter.includeCritical) return@filter false
            } else {
                // 前台应用：默认排除。
                if (!filter.includeForeground && pkg == fg) return@filter false
                // 关键组件（SystemUI / launcher / Phone / Shizuku / 本应用等）。
                if (!filter.includeCritical && ProcessKiller.isCriticalPackage(pkg)) return@filter false
                // 系统应用：默认包含，可关闭只看用户应用。
                if (!filter.includeSystem && p.isSystem) return@filter false
            }
            true
        }
        return eligible
            .groupBy { it.packageName ?: it.identifier }
            .map { (_, group) ->
                val lead = group.maxByOrNull { it.totalKb }!!
                if (group.size == 1) lead else {
                    // 合并同一应用的多个进程（主进程 + :push / :remote / :sandbox）：
                    // 总量与细分必须一起累加，否则会出现「总 = 全部进程之和，
                    // 独立/共享却只有主进程」——明细凭空少一大截，正是用户看到的错乱。
                    val rss = group.sumOf { it.rssKb }
                    val pss = group.sumOf { it.breakdown.pssKb }
                    val priv = group.sumOf { it.breakdown.privateKb }
                    val sharedRaw = group.sumOf { it.breakdown.sharedKb }
                    val anyValid = group.any { it.breakdown.usable }
                    val merged = if (anyValid) {
                        ProcScanner.MemBreakdown(
                            rssKb = rss, pssKb = pss, privateKb = priv,
                            sharedKb = sharedRaw, valid = true
                        )
                    } else lead.breakdown
                    lead.copy(
                        rssKb = if (rss > 0L) rss else lead.rssKb,
                        breakdown = merged
                    )
                }
            }
            .sortedByDescending { it.totalKb }
    }

    /** Both groups, de-duplicated by package, sorted by memory. Filter comes from settings. */
    fun smartCandidates(pm: PackageManager, am: ActivityManager, selfPid: Int): List<ProcScanner.Proc> =
        smartCandidatesFrom(ProcScanner.scan(pm, am), selfPid)

    /**
     * 只做「扫描 + 过滤」，不读 smaps 细分。
     * 用于两阶段加载的第一阶段：先把可用列表显示出来（几百毫秒），
     * 细分内存随后异步补，避免用户对着"扫描中…"干等。
     */
    fun smartCandidatesFast(context: Context, forceRefresh: Boolean = false): List<ProcScanner.Proc> {
        val selfPid = android.os.Process.myPid()
        val filter = CleanFilter.from(Prefs(context))
        if (forceRefresh) ProcScanner.invalidateSnapshot()
        val all = if (!forceRefresh) ProcScanner.takeSnapshot() else null
        val source = if (all != null) {
            all
        } else {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            ProcScanner.scan(context.packageManager, am)
        }
        return smartCandidatesFrom(source, selfPid, filter)
    }

    /**
     * 清理页 / 悬浮窗的统一入口：
     * - 非强制时优先复用进程页刚发布的共享快照（含细分内存），零扫描、秒开；
     * - 未命中（首次直接进清理页）才现场扫描 + 读 smaps，并把结果发布为快照，
     *   供紧随其后的再次进入复用。
     *
     * @param forceRefresh true=用户点了「刷新」，跳过快照重新扫描。
     */
    fun smartCandidatesCached(
        context: Context,
        forceRefresh: Boolean = false
    ): List<ProcScanner.Proc> {
        val selfPid = android.os.Process.myPid()
        val filter = CleanFilter.from(Prefs(context))
        if (forceRefresh) ProcScanner.invalidateSnapshot()
        val all = if (!forceRefresh) ProcScanner.takeSnapshot() else null
        if (all != null) {
            // 快照已含细分内存，过滤即可，零 shell、零 smaps。
            return smartCandidatesFrom(all, selfPid, filter)
        }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val scanned = ProcScanner.scan(context.packageManager, am)
        // 只给候选进程读 smaps：整机几百个进程里真正可清理的通常只有几十个，
        // 少读一大截，清理页首次打开也快得多。
        val enriched = ProcScanner.withBreakdowns(smartCandidatesFrom(scanned, selfPid, filter))
        ProcScanner.publishSnapshot(enriched)
        return enriched
    }

    /** Kept for compatibility with callers that only want system apps. */
    fun candidates(pm: PackageManager, am: ActivityManager, selfPid: Int): List<ProcScanner.Proc> =
        cachedSystemCandidates(pm, am, selfPid).sortedByDescending { it.totalKb }

    /** Scan and clean in one shot — used by the tile and process-page callers. */
    fun clean(context: Context): Result {
        ProcScanner.invalidateSnapshot() // 一键清理始终现场重扫，不吃旧快照
        return cleanSnapshot(preview(context))
    }

    /**
     * Clean exactly the packages captured in [snapshot].
     *
     * The overlay shows "可清理 N 项" from a snapshot and then cleans from that
     * SAME snapshot. No second scan happens between the label and the action,
     * so the number the user saw is exactly the set that gets force-stopped.
     *
     * Returned [Result.ok] = packages actually stopped; [Result.total] = the
     * snapshot size. When everything succeeds the two are equal.
     */
    fun cleanSnapshot(snapshot: Preview): Result {
        if (snapshot.packages.isEmpty()) return Result(0, 0, 0L, emptyList(), emptyList())
        val (okPkgCount, failPkgs) = ProcessKiller.killPackages(snapshot.packages)
        val failPkgNames = failPkgs.map { it.substringBefore('(') }.toSet()
        val okNames = snapshot.packages.filter { it !in failPkgNames }
        val freed = snapshot.pkgRss.filterKeys { it !in failPkgNames }.values.sum()
        // 只丢弃与内存相关的缓存（快照 + smaps），保留图标/包名解析缓存：
        // 后者重建要遍历安装包，是"清理后再扫一次很慢"的另一半原因。
        ProcScanner.invalidateSnapshot()
        return Result(okPkgCount, snapshot.packages.size, freed, okNames, failPkgs)
    }

    /**
     * Snapshot of one clean operation: the concrete package list plus its
     * estimated memory. Created once on preview, reused by [cleanSnapshot].
     */
    data class Preview(
        val count: Int,
        val kb: Long,
        val packages: List<String>,
        val pkgRss: Map<String, Long>,
        /** 包名 → 应用名，供清理勾选列表显示；查不到时回退为包名 */
        val pkgLabel: Map<String, String> = emptyMap()
    )

    /** Build a snapshot with the same filter + de-dup that cleaning uses. */
    fun preview(context: Context): Preview {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val prefs = Prefs(context)
        val selection = prefs.redundantSelection
        val selfPid = android.os.Process.myPid()
        val targets = smartCandidatesFrom(
            ProcScanner.scan(context.packageManager, am),
            selfPid,
            CleanFilter.from(prefs)
        ).filter { selection[it.packageName] != false }
        val byPkg: Map<String, Long> = targets
            .groupBy { it.packageName ?: it.pid.toString() }
            .mapValues { (_, group) -> group.sumOf { it.totalKb } }
        // 应用名只在展开勾选列表时查一次，随快照一起带过去；查不到的包名原样显示。
        val labels = byPkg.keys.associateWith { pkg ->
            runCatching {
                val info = context.packageManager.getApplicationInfo(pkg, 0)
                context.packageManager.getApplicationLabel(info).toString()
            }.getOrDefault(pkg)
        }
        // 只丢弃内存快照；包名/图标解析缓存留着，否则下一次扫描要重新遍历安装包。
        ProcScanner.invalidateSnapshot()
        return Preview(byPkg.size, byPkg.values.sum(), byPkg.keys.toList(), byPkg, labels)
    }
}
