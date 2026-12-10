package dev.memorymonitor

import android.app.ActivityManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable

/**
 * Collects process information. All shell work goes through ShellExec so that
 * Shizuku (ADB/root level) is used automatically when authorized.
 *
 * - PID -> package: ActivityManager.getRunningAppProcesses() first, then
 *   PackageManager.getPackagesForUid(uid) as fallback.
 * - CPU%: delta of utime+stime from /proc/<pid>/stat between two scans.
 * - Icon / label: PackageManager cache, looked up once per package.
 */
object ProcScanner {

    /**
     * 包级元数据。刻意不含 Drawable：文本元数据很轻，可以缓存几百条；
     * 图标是大头，单独用很小的 LRU 缓存，避免几百个 Drawable 常驻。
     */
    private data class PkgMeta(val label: String, val system: Boolean)

    /**
     * 进程内存细分，来自 /proc/<pid>/smaps_rollup（无 rollup 时回退 smaps 汇总）：
     * - rssKb     驻留内存       = Rss，与 private+shared 同源同刻，作为"总内存"权威值
     * - privateKb 独立内存 (USS) = Private_Clean + Private_Dirty，进程独占、杀掉即可回收
     * - sharedKb  共享内存       = Shared_Clean + Shared_Dirty，与其他进程共享的库/页
     * - pssKb     比例分摊内存   = Pss，共享页按引用进程数折算后的真实占用
     * - valid     是否真的读到了该进程的 smaps（区分"读到 0"与"读不到"）
     *
     * 关键：这四项在同一次 shell 调用、同一时刻读取，保证 rss ≈ private+shared。
     * 不再让"总内存(ps)"与"细分(smaps)"来自两个数据源/两个时刻而对不上。
     */
    data class MemBreakdown(
        val rssKb: Long = 0,
        val pssKb: Long = 0,
        val privateKb: Long = 0,
        val sharedKb: Long = 0,
        val valid: Boolean = false,
        /**
         * 数据来源是否 PSS 口径（smaps / ActivityManager 官方 API）。
         * false 表示来自 statm 的映射口径：共享页包含各进程重复映射的库页，
         * 单行仍满足「总 = 独立 + 共享」，但跨进程相加会重复，UI 必须标注。
         */
        val pssBased: Boolean = false
    ) {
        /**
         * 分摊到本进程的共享内存。
         *
         * PSS 口径：Pss − Private。Shared_Clean/Shared_Dirty 是「该进程映射了多少共享页」
         * 的视角值：framework、libc、libart 被几十个进程同时映射，每个进程都会整份算进来，
         * 跨进程相加会重复几十倍（实测 systemui 映射 121MB，实际只分摊 10MB）。
         *
         * 非 PSS 口径（无 Shizuku 时的 statm 兜底）：直接返回 sharedKb，
         * 让「独立 + 共享 = 总」继续成立，同时在界面上标明这是映射口径。
         */
        val sharedPssKb: Long
            get() = if (pssBased) (pssKb - privateKb).coerceAtLeast(0L) else sharedKb

        /**
         * 展示用总量：优先 PSS（分摊、可加），PSS 缺失时回退 Private+Shared（此时等于 RSS）。
         * 保证 独立 + 共享 = 总量，三个数字永远自洽。
         */
        val totalKb: Long get() = if (pssKb > 0L) pssKb else privateKb + sharedKb

        /** 细分是否真正可用：读到了 smaps 且至少有一项非零。 */
        val usable: Boolean get() = valid && totalKb > 0L
    }

    data class Proc(
        val pid: Int,
        val uid: Int,
        val comm: String,
        val processName: String,
        val packageName: String?,
        val label: String,
        val rssKb: Long,
        val cpu: Float,
        val isSystem: Boolean,
        val oomAdj: Int = -1,
        val breakdown: MemBreakdown = MemBreakdown()
    ) {
        /** The package / process identifier shown as the second line. */
        val identifier: String
            get() = packageName ?: processName.ifBlank { comm }

        /**
         * 展示、排序、配色统一使用的内存口径：细分可用时取 PSS（分摊值），
         * 否则回退 ps 的 RSS。避免列表按 RSS 排序、行内却显示 PSS 导致顺序错乱。
         */
        val totalKb: Long
            get() = if (breakdown.usable) breakdown.totalKb else rssKb
    }

    data class Detail(
        val name: String = "",
        val state: String = "",
        val threads: String = "",
        val nice: String = "",
        val cmdline: String = "",
        val exe: String = ""
    )

    /** 线程条目：tid + 内核 comm 名（/proc/<pid>/task/<tid>/comm）。 */
    data class ThreadInfo(val tid: Int, val name: String, val state: String = "")

    /** 进程条目：下拉展开时展示，一个 Proc 可能对应多个进程（主进程 + :remote 等）。 */
    data class ProcInfo(val pid: Int, val name: String, val rssKb: Long, val threads: List<ThreadInfo> = emptyList())

    private const val HZ = 100.0 // Android standard USER_HZ
    /** Cap cached icons: only the few rows currently on screen need a Drawable. */
    private const val MAX_ICON_CACHE = 32
    /** 文本元数据缓存上限（label / 是否系统应用），数量级远小于内存占用。 */
    private const val MAX_META_CACHE = 600
    private var prevJiffies: Map<Int, Long> = emptyMap()
    private var prevTimeMs: Long = 0L
    private var oomAdjMap: Map<Int, Int> = emptyMap()

    private val metaCache = HashMap<String, PkgMeta>()
    // 包名是否存在（含"不存在"）：进程名逐级裁剪时会反复查询，缓存避免重复抛异常。
    private val pkgExistsCache = HashMap<String, Boolean>()
    // Access-ordered LRU: least-recently-seen icons are evicted first.
    private val iconCache = object : LinkedHashMap<String, Drawable>(MAX_ICON_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Drawable>?): Boolean =
            size > MAX_ICON_CACHE
    }
    private var genericIcon: Drawable? = null

    // ---- 页面间共享的短 TTL 扫描快照：消除「进程页 → 清理页」的重复扫描 ----
    // 进程页扫描后发布一次完整结果（含细分内存），随后打开的清理页/悬浮窗
    // 在 TTL 内直接复用，避免再跑一遍 ps / /proc 遍历 / smaps，做到秒开。
    private var sharedSnapshot: List<Proc>? = null
    private var sharedSnapshotAt = 0L
    // 20 秒内认为快照仍然可用：进程页 → 清理页、面板反复展开、清理后再次查看
    // 这些连续操作都落在窗口内，不必重新跑 ps / 遍历 /proc / 读 smaps。
    // 超过窗口或用户点「刷新」才真正重扫，保证数据不会长期陈旧。
    private const val SNAPSHOT_TTL_MS = 20_000L

    // smaps 读取结果缓存：同一批 pid 在 TTL 内不再重复读（清理页刷新/来回切页时命中）。
    private var breakdownCache: Map<Int, MemBreakdown> = emptyMap()
    private var breakdownCacheAt = 0L

    /** scan() 传入的 ActivityManager，供 readViaActivityManager 直接复用，避免反射失败。 */
    @Volatile private var lastAm: ActivityManager? = null

    /**
     * 最近一次细分读取的诊断信息（模式 · smaps 命中数 · 官方 API 命中数 · 首条错误）。
     * 直接显示在进程页底部：用户截一张图即可定位卡在哪一层。
     */
    @Volatile var lastDiag: String = ""
        private set

    /** 最近一次 smaps 批读的 stderr 首行（用来诊断 awk/cat 不可用、权限拒绝等）。 */
    @Volatile private var lastSmapsErr: String = ""

    /** 最近一次 dumpsys meminfo 的错误（命令不存在 / 权限不足 / 超时）。 */
    @Volatile private var dumpErr: String = ""
    // 与快照同一时间窗：同一批 pid 反复读 smaps 直接命中，来回切页不再重复读。
    private const val BREAKDOWN_TTL_MS = 20_000L

    /** Called when the Shizuku state changes so packages become visible. */
    fun resetCache() {
        metaCache.clear()
        pkgExistsCache.clear()
        iconCache.clear()
        genericIcon = null
        prevJiffies = emptyMap()
        prevTimeMs = 0L
        oomAdjMap = emptyMap()
        invalidateSnapshot()
    }

    /** 进程页扫描完成后发布共享快照（结果已含 breakdown）。 */
    fun publishSnapshot(procs: List<Proc>) {
        sharedSnapshot = procs
        sharedSnapshotAt = System.currentTimeMillis()
    }

    /**
     * 取共享快照。TTL 内且非空才命中；过期返回 null 让调用方重新扫描。
     * Proc 已不含 Drawable（图标按需取），快照只是轻量的文本/数值列表。
     */
    fun takeSnapshot(): List<Proc>? {
        val s = sharedSnapshot ?: return null
        return if (System.currentTimeMillis() - sharedSnapshotAt < SNAPSHOT_TTL_MS && s.isNotEmpty()) s else null
    }

    /** 共享快照的有效期（毫秒），供 UI 复用同一套「多久内不必重扫」口径。 */
    fun snapshotTtlMs(): Long = SNAPSHOT_TTL_MS

    /** 清理进程后 / 授权变化后让快照与 smaps 缓存失效，确保下次拿到真实数据。 */
    fun invalidateSnapshot() {
        sharedSnapshot = null
        sharedSnapshotAt = 0L
        breakdownCache = emptyMap()
        breakdownCacheAt = 0L
    }

    /**
     * Drop every retained Drawable/Map when the process manager closes. Keeping
     * icons alive after the UI is gone was the single largest controllable
     * contributor to the app's resident set on low-RAM devices.
     */
    fun releaseCache() {
        resetCache()
    }

    /**
     * @param onEach 每解析出一个进程就回调一次（在调用方线程执行，UI 端需自行 post 回主线程）。
     *               用于「边扫边显示」：先扫到的先呈现，不必等整表解析完。可选，默认 null。
     */
    fun scan(pm: PackageManager, am: ActivityManager, onEach: ((Proc) -> Unit)? = null): List<Proc> {
        lastAm = am
        val now = System.currentTimeMillis()
        val jiffies = readJiffies()
        val elapsedSec = if (prevTimeMs > 0) (now - prevTimeMs) / 1000.0 else 0.0
        val totalJiffies = jiffies.values.sum()
        val prevTotal = prevJiffies.values.sum()
        val totalDelta = (totalJiffies - prevTotal).coerceAtLeast(0).toDouble()

        val table = readProcessTable()
        val out = ArrayList<Proc>(table.size)

        for (raw in table) {
            val uid = raw.uid
            val procName = raw.name
            val isKernel = procName.startsWith("[")
            // 关键修正：包名从「完整进程名」解析，而不是拿 uid 去猜。
            // 共享 uid（system_server / SystemUI / Settings 等共用 uid 1000）下
            // getPackagesForUid 会返回几十个包，取第一个会让这些进程全部同名、
            // 被去重合并成一条 —— 这正是"有的进程扫不到 / 系统与用户混在一起"。
            val pkg = if (isKernel) null else resolvePackage(pm, uid, procName)
            val meta = if (pkg != null) metaFor(pm, pkg) else null

            // 系统判定：内核线程、系统 uid 域（<10000）、或系统分区应用。
            // 被用户更新过的系统应用（Chrome / YouTube 等）按用户应用对待，
            // 更符合"系统程序"的直觉，也不会被误当成系统应用清理。
            val isSystem = isKernel || uid in 0..9999 || (meta?.system == true)

            val label = when {
                isKernel -> procName
                meta != null -> meta.label
                procName.contains('.') -> procName.substringAfterLast('.')
                procName.isNotBlank() -> procName
                else -> "未知进程"
            }

            val cpu = if (elapsedSec > 0.5 && totalDelta > 0) {
                val d = (jiffies[raw.pid] ?: 0L) - (prevJiffies[raw.pid] ?: 0L)
                if (d > 0) ((d.toDouble() / HZ) / elapsedSec * 100.0).toFloat().coerceAtMost(100f) else 0f
            } else 0f

            val proc = Proc(
                pid = raw.pid,
                uid = uid,
                comm = procName,
                processName = if (isKernel) "" else procName,
                packageName = pkg,
                label = label,
                rssKb = raw.rssKb,
                cpu = cpu,
                isSystem = isSystem,
                oomAdj = oomAdjMap[raw.pid] ?: -1
            )
            out.add(proc)
            // 每解析出一个就回调，供 UI「边扫边显示」。回调在扫描线程执行。
            onEach?.invoke(proc)
        }

        prevJiffies = jiffies
        prevTimeMs = now
        return out
    }

    /**
     * 轻量刷新 CPU%：只重读 /proc jiffies 并按新的时间差重算每个进程占用，
     * 不重跑 ps、不读 smaps、不做包名/图标解析。供进程页 2s 定时调用，
     * 让 CPU 真正实时更新，而开销只有一次极快的 /proc 遍历。
     *
     * 关键：先用旧基线算完所有进程差值，再覆盖 prevJiffies，不能在 map 中途覆盖。
     * 间隔过短（<0.2s）或全局 jiffies 没推进时保留原值，避免抖动成 0 或虚高。
     */
    fun refreshCpu(procs: List<Proc>): List<Proc> {
        if (procs.isEmpty()) return procs
        val now = System.currentTimeMillis()
        val jiffies = readJiffies()
        val old = prevJiffies
        val elapsedSec = if (prevTimeMs > 0) (now - prevTimeMs) / 1000.0 else 0.0
        val totalDelta = (jiffies.values.sum() - old.values.sum()).coerceAtLeast(0).toDouble()
        prevJiffies = jiffies
        prevTimeMs = now
        if (elapsedSec <= 0.2 || totalDelta <= 0) return procs
        return procs.map { p ->
            val d = (jiffies[p.pid] ?: 0L) - (old[p.pid] ?: 0L)
            val cpu = if (d > 0) ((d.toDouble() / HZ) / elapsedSec * 100.0).toFloat().coerceAtMost(100f) else 0f
            p.copy(cpu = cpu)
        }
    }

    /** 进程表一行：来自 ps，name 为完整进程名（args 首段）或内核 comm。 */
    private data class RawProc(val pid: Int, val uid: Int, val rssKb: Long, val name: String)

    /**
     * 读全量进程表。
     *
     * 必须用 `args` 而不是 `comm`：内核把 comm 截断到 15 字符，而
     * ActivityManager.runningAppProcesses 在新系统上只返回本应用自己的进程，
     * 两者都拿不到进程名时就只能按 uid 猜包名，共享 uid 必然张冠李戴。
     * 字段名用大写/小写、是否支持 args 各 ROM 不同，因此按优先级回退。
     */
    private fun readProcessTable(): List<RawProc> {
        for (fields in listOf("pid,uid,rss,args", "pid,uid,rss,comm", "pid,uid,rss,name")) {
            val r = ShellExec.run(arrayOf("ps", "-A", "-o", fields))
            val list = parseProcessTable(r.stdout)
            if (list.size >= 3) {
                lastTableSource = fields.substringAfterLast(',')
                return list
            }
        }
        lastTableSource = "none"
        return emptyList()
    }

    /**
     * 上一次扫描实际使用的字段（args / comm / name / none），
     * 供排查"某些 ROM 上字段不支持、进程变少"时使用。
     */
    @Volatile
    var lastTableSource: String = "-"
        private set

    private fun parseProcessTable(text: String): List<RawProc> {
        val list = ArrayList<RawProc>(256)
        for (line in text.lines()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val parts = t.split(Regex("\\s+"))
            if (parts.size < 4) continue
            // 第一列不是数字就是表头，直接跳过（不同 ROM 表头文案不一样）。
            val pid = parts[0].toIntOrNull() ?: continue
            val uid = parts[1].toIntOrNull() ?: -1
            val rss = parts[2].toLongOrNull() ?: 0L
            var name = parts.drop(3).joinToString(" ").trim()
            if (name.isEmpty()) continue
            // args 会带命令行参数，只取第一段作为进程名/可执行路径。
            val head = name.substringBefore(' ')
            if (head.isNotEmpty()) name = head
            list.add(RawProc(pid, uid, rss, name))
        }
        return list
    }

    /**
     * 从进程名解析所属包名。优先级：
     *  1. 进程名本身就是包名（com.foo.bar / com.foo.bar:push）
     *  2. 进程名是包名加后缀（com.foo.bar.bg）→ 逐级去掉末段再试
     *  3. uid 只唯一对应一个包时才用 uid，共享 uid 一律不猜
     */
    private fun resolvePackage(pm: PackageManager, uid: Int, name: String): String? {
        if (name.isBlank() || name.startsWith("[")) return null
        val base = name.substringBefore(':')
        if (isPackageLike(base) && packageExists(pm, base)) return base
        if (isPackageLike(base)) {
            var cut = base
            while (cut.contains('.')) {
                cut = cut.substringBeforeLast('.')
                if (packageExists(pm, cut)) return cut
            }
        }
        val byUid = try { pm.getPackagesForUid(uid) } catch (_: Throwable) { null }
        if (byUid != null && byUid.size == 1) return byUid[0]
        return null
    }

    private fun isPackageLike(s: String): Boolean =
        s.contains('.') && !s.startsWith("/") && !s.contains(' ')

    private fun packageExists(pm: PackageManager, pkg: String): Boolean {
        pkgExistsCache[pkg]?.let { return it }
        val ok = try {
            pm.getPackageInfo(pkg, 0)
            true
        } catch (_: Throwable) {
            false
        }
        if (pkgExistsCache.size > 1000) pkgExistsCache.clear()
        pkgExistsCache[pkg] = ok
        return ok
    }

    private fun metaFor(pm: PackageManager, pkg: String): PkgMeta? {
        metaCache[pkg]?.let { return it }
        val m = try {
            val ai = pm.getApplicationInfo(pkg, 0)
            val updatedSystem = (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val sys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 && !updatedSystem
            PkgMeta(ai.loadLabel(pm).toString(), sys)
        } catch (_: Throwable) {
            null
        }
        if (m != null) {
            if (metaCache.size > MAX_META_CACHE) metaCache.clear()
            metaCache[pkg] = m
        }
        return m
    }

    private fun iconFor(pm: PackageManager, pkg: String): Drawable? {
        iconCache[pkg]?.let { return it }
        val d = try { pm.getApplicationIcon(pkg) } catch (_: Throwable) { null }
        if (d != null) iconCache[pkg] = d
        return d ?: genericIcon(pm)
    }

    /**
     * 为列表可见行按需取图标。Proc 不再持有 Drawable（几百个图标 Bitmap 常驻是内存大头），
     * 只在 getView 渲染这一行时才查 LRU 缓存，缓存外的 Drawable 可被 GC 回收。
     */
    fun iconForProc(pm: PackageManager, p: Proc): Drawable? =
        if (p.packageName != null) iconFor(pm, p.packageName) else genericIcon(pm)

    private fun genericIcon(pm: PackageManager): Drawable =
        genericIcon ?: try {
            pm.getApplicationIcon("android")
        } catch (_: Throwable) {
            android.graphics.drawable.ColorDrawable(android.graphics.Color.parseColor("#607D8B"))
        }.also { genericIcon = it }

    /**
     * 批量读取一组进程的独立/共享/PSS 内存，一次 shell 调用完成。
     * 只在进程页/清理页按需调用，不进入常驻监控循环。
     * 用 awk 累加 smaps（兼容无 smaps_rollup 的旧内核）：有 rollup 就读 rollup，
     * 否则回退到 smaps；读不到（权限不足）返回全 0。
     */
    fun readBreakdowns(pids: List<Int>): Map<Int, MemBreakdown> {
        val distinct = pids.distinct()
        if (distinct.isEmpty()) return emptyMap()

        // 缓存命中：TTL 内的 pid 直接用上次结果，不再读 smaps（来回切页/刷新时提速）。
        val now = System.currentTimeMillis()
        val cacheFresh = breakdownCache.isNotEmpty() && now - breakdownCacheAt < BREAKDOWN_TTL_MS
        val result = HashMap<Int, MemBreakdown>()
        val missing = ArrayList<Int>()
        for (pid in distinct) {
            if (cacheFresh) {
                breakdownCache[pid]?.let { result[pid] = it; continue }
            }
            missing.add(pid)
        }
        if (missing.isEmpty()) return result

        // ① 首选 dumpsys meminfo —— Scene / 内存快照同款路径。
        //    由 system_server 的 MemBinder 以 system 权限读 smaps 再返回，
        //    Shizuku ADB（shell）权限即可，无需 Root 直接 open /proc/pid/smaps。
        val dumpMap = readViaDumpsys(missing)
        result.putAll(dumpMap)

        // ② dumpsys 没覆盖到的进程，再试 smaps（Shizuku Root 下可直读）。
        var smapsHit = 0
        var lastErr = ""
        val rest1 = missing.filter { result[it]?.usable != true }
        for (batch in rest1.chunked(48)) {
            val m = readSmapsBatch(batch)
            smapsHit += m.size
            if (lastSmapsErr.isNotBlank()) lastErr = lastSmapsErr
            result.putAll(m)
        }

        // ③ 官方 API 兜底。
        val rest = missing.filter { result[it]?.usable != true }
        var amHit = 0
        if (rest.isNotEmpty()) {
            val m = readViaActivityManager(rest)
            amHit = m.size
            result.putAll(m)
        }

        lastDiag = buildString {
            append("诊断：")
            append(when {
                !ShellExec.isShizukuAvailable() -> "普通模式"
                !ShellExec.isAuthorized() -> "Shizuku 未授权"
                ProcessKiller.shizukuIsRoot() -> "Shizuku Root"
                else -> "Shizuku ADB"
            })
            append(" · dumpsys ").append(dumpMap.size).append('/').append(missing.size)
            if (rest1.isNotEmpty()) append(" · smaps ").append(smapsHit).append('/').append(rest1.size)
            if (rest.isNotEmpty()) append(" · 官方 ").append(amHit).append('/').append(rest.size)
            if (lastErr.isNotBlank()) append(" · ").append(lastErr)
            if (dumpErr.isNotBlank()) append(" · ").append(dumpErr)
        }

        // 合并进缓存：上次缓存的项 + 本次新读到的项，整体刷新时间戳。
        val merged = HashMap(breakdownCache)
        merged.putAll(result)
        breakdownCache = merged
        breakdownCacheAt = System.currentTimeMillis()
        return result
    }

    /**
     * 通过 `dumpsys meminfo` 读取全部进程的 PSS 细分——Scene / 内存快照同款路径。
     *
     * 为什么这是首选：dumpsys 只是客户端，真正读 smaps 的是 system_server 的
     * MemBinder（system 权限），再通过 binder 把结果吐回来。因此 Shizuku ADB
     * （shell uid）权限就能拿到所有进程的 PSS，而 app 直接 open /proc/pid/smaps
     * 会被内核 ptrace 检查拒绝——这正是之前「独/享一直是横杠」的根因。
     *
     * 参考 AOSP dumpsys meminfo 的 App Summary 输出：
     *   ** MEMINFO in pid 1234 [com.foo] **
     *    App Summary
     *      Java Heap:  1,024
     *      ...
     *      TOTAL PSS:  8,664   TOTAL RSS: 12,345
     * 新版有 TOTAL PSS，旧版只有 TOTAL:。PSS 即「总」，私有/共享用官方口径。
     */
    private fun readViaDumpsys(pids: List<Int>): Map<Int, MemBreakdown> {
        dumpErr = ""
        if (pids.isEmpty()) return emptyMap()

        // 提速关键：优先只 dump 关心的进程，而不是无脑全量 dump。
        // `dumpsys meminfo --local <pid1> <pid2> ...` 让 system_server 只遍历指定进程，
        // 清理页通常只有几十个候选，比全量（数百进程）快数倍；这也是「五六秒」的主因之一。
        // 若指定 pid 解析不到（部分 ROM 对多 pid 参数支持不一），再回退全量一次。
        val wanted = pids.distinct()
        var map: Map<Int, MemBreakdown> = emptyMap()
        for (batch in wanted.chunked(32)) {
            val argv = arrayOf("/system/bin/dumpsys", "meminfo", "--local") +
                    batch.map { it.toString() }.toTypedArray()
            val r = ShellExec.run(argv, 20L)
            map = map + parseDumpsysMeminfo(r.stdout)
        }
        if (map.isEmpty()) {
            // 指定 pid 完全拿不到：回退全量一次（含详细表格 TOTAL 行 = USS）。
            val r = ShellExec.run(arrayOf("/system/bin/dumpsys", "meminfo", "--local"), 20L)
            map = parseDumpsysMeminfo(r.stdout)
            if (map.isEmpty()) {
                // 全量超时/被裁：退 -s 摘要模式（只输出 App Summary，极快）。
                val r2 = ShellExec.run(arrayOf("/system/bin/dumpsys", "meminfo", "-s", "--local"), 20L)
                map = parseDumpsysMeminfo(r2.stdout)
                if (map.isEmpty()) {
                    dumpErr = r.stderr.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(50)
                        ?: r2.stderr.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(50)
                        ?: "dumpsys 无输出 (exit ${r.exitCode})"
                } else {
                    dumpErr = "摘要模式"
                }
            }
        }
        return map
    }

    /**
     * 解析 dumpsys meminfo 完整输出。
     *
     * 详细表格的 TOTAL 行是官方口径的权威值：
     *   TOTAL  <Pss Total>  <Private Dirty>  <Private Clean>  ...
     * 其中 Pss = 总（分摊）、Private Dirty + Private Clean = 独立(USS)。
     * 共享 = Pss − 独立，与 v4.6 建立的口径一致，且 总 = 独立 + 共享 恒成立。
     * 同时兼容 App Summary 的 TOTAL PSS / TOTAL RSS（旧版与摘要模式兜底）。
     */
    private fun parseDumpsysMeminfo(text: String): Map<Int, MemBreakdown> {
        val out = HashMap<Int, MemBreakdown>()
        val header = Regex("""^\s*\*\*\s*MEMINFO in pid\s+(\d+)\s+\[([^\]]*)\]""")
        // 表格 TOTAL 行：Pss Total / Private Dirty / Private Clean（后面还有 SwapPss 等，忽略）
        val tableTotal = Regex("""^\s*TOTAL\s+([\d,]+)\s+([\d,]+)\s+([\d,]+)""")
        val pssRe = Regex("""\bTOTAL PSS:\s*([\d,]+)""")
        val totalRe = Regex("""^\s*TOTAL:\s*([\d,]+)""")
        val rssRe = Regex("""\bTOTAL RSS:\s*([\d,]+)""")

        // 每行形如 "  Native Heap  1024  900  0  0 ..."：第 2 个数字起依次 Pss/PrivDirty/PrivClean。
        // 只需 TOTAL 行，逐分区行不累加（TOTAL 已是官方汇总）。
        data class Acc(var pss: Long = 0L, var rss: Long = 0L, var privDirty: Long = 0L,
            var privClean: Long = 0L, var systemFallback: Long = 0L, var inSummary: Boolean = false)
        var cur: Pair<Int, Acc>? = null

        fun finish() {
            val (pid, a) = cur ?: return
            val pss = a.pss
            if (pid <= 0 || pss <= 0L) return
            // 优先用表格 TOTAL 行的 Private Dirty+Clean（真实 USS）；
            // 摘要模式没有该行时，退化为 PSS − System 的近似（在 App Summary 段解析）。
            val priv = if (a.privDirty + a.privClean > 0L) a.privDirty + a.privClean else a.pss - a.systemFallback
            val safePriv = priv.coerceIn(0L, pss)
            out[pid] = MemBreakdown(
                rssKb = a.rss,
                pssKb = pss,
                privateKb = safePriv,
                sharedKb = pss - safePriv,
                valid = true,
                pssBased = true
            )
        }

        for (line in text.lineSequence()) {
            val h = header.find(line)
            if (h != null) { finish(); cur = (h.groupValues[1].toIntOrNull() ?: -1) to Acc(); continue }
            val c = cur ?: continue
            val a = c.second
            tableTotal.find(line)?.let { m ->
                a.pss = m.groupValues[1].replace(",", "").toLongOrNull() ?: a.pss
                a.privDirty = m.groupValues[2].replace(",", "").toLongOrNull() ?: a.privDirty
                a.privClean = m.groupValues[3].replace(",", "").toLongOrNull() ?: a.privClean
            }
            pssRe.find(line)?.let { if (a.pss == 0L) a.pss = it.groupValues[1].replace(",", "").toLongOrNull() ?: 0L }
            totalRe.find(line)?.let { if (a.pss == 0L) a.pss = it.groupValues[1].replace(",", "").toLongOrNull() ?: 0L }
            rssRe.find(line)?.let { a.rss = it.groupValues[1].replace(",", "").toLongOrNull() ?: 0L }
            if (line.contains("App Summary", ignoreCase = true)) a.inSummary = true
            if (a.inSummary && line.trimStart().startsWith("System:")) {
                a.systemFallback = line.substringAfter(':').trim().replace(",", "").split(Regex("\\s+"))[0].toLongOrNull() ?: 0L
            }
        }
        finish()
        return out
    }

    /**
     * 一批 pid 的 smaps 汇总。
     *
     * 用 cat 逐进程输出并插入 `@@<pid>` 分隔行，再由一个 awk 流式汇总：
     * 这是关键——awk 直接接文件参数时，只要批次里有一个文件打不开
     * （init/kernel 线程、其他 uid 的进程在 SELinux 下必被拒），整个 awk
     * 立即报错退出，整批进程全部拿不到数据，表现就是「独/享永远是横杠」。
     * 改成 cat 后，单个进程失败只丢它自己，其余照常输出。
     */
    private fun readSmapsBatch(batch: List<Int>): Map<Int, MemBreakdown> {
        lastSmapsErr = ""
        val out = HashMap<Int, MemBreakdown>()
        val cmd = StringBuilder()
        cmd.append("(for p in ${batch.joinToString(" ")}; do echo \"@@\$p\"; ")
        // 用绝对路径：Shizuku 的远程进程环境未必带完整 PATH，靠 PATH 找 cat/awk 会全空。
        cmd.append("/system/bin/cat /proc/\$p/smaps_rollup 2>/dev/null || ")
        cmd.append("/system/bin/cat /proc/\$p/smaps 2>/dev/null; done) | /system/bin/awk '")
        cmd.append("/^@@/{if(p!=\"\")printf \"%s %d %d %d %d\\n\",p,rss,pss,pc+pd,sc+sd;")
        cmd.append("p=substr(\$0,3);rss=pss=pc=pd=sc=sd=0;next} ")
        cmd.append("/^Rss:/{rss+=\$2} /^Pss:/{pss+=\$2} ")
        cmd.append("/^Private_Clean:/{pc+=\$2} /^Private_Dirty:/{pd+=\$2} ")
        cmd.append("/^Shared_Clean:/{sc+=\$2} /^Shared_Dirty:/{sd+=\$2} ")
        cmd.append("END{if(p!=\"\")printf \"%s %d %d %d %d\\n\",p,rss,pss,pc+pd,sc+sd}'")
        val r = ShellExec.run(arrayOf("sh", "-c", cmd.toString()))
        if (r.exitCode != 0) {
            lastSmapsErr = r.stderr.lineSequence()
                .firstOrNull { it.isNotBlank() }
                ?.trim()?.take(60)
                ?: "exit ${r.exitCode}"
        }
        for (line in r.stdout.lines()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 5) continue
            val pid = parts[0].toIntOrNull() ?: continue
            val rss = parts[1].toLongOrNull() ?: 0L
            val pss = parts[2].toLongOrNull() ?: 0L
            val priv = parts[3].toLongOrNull() ?: 0L
            val shared = parts[4].toLongOrNull() ?: 0L
            // 全 0 说明只读到空映射（权限受限或进程已退出），按不可用处理，
            // 避免 UI 把「读不到」当成「占用 0」。
            if (rss <= 0L && pss <= 0L && priv + shared <= 0L) continue
            out[pid] = MemBreakdown(
                rssKb = rss,
                pssKb = pss,
                privateKb = priv,
                sharedKb = shared,
                valid = true,
                pssBased = true
            )
        }
        return out
    }

    /**
     * 普通模式的官方兜底：ActivityManager.getProcessMemoryInfo。
     * 数据在 system_server 侧读取，不经过本应用的 SELinux/proc 权限，
     * 因此在没有 Shizuku 时经常仍能返回真实 PSS。
     * 拿不到（系统对第三方隐藏）时返回全 0，这里直接跳过，交给 statm。
     */
    private fun readViaActivityManager(pids: List<Int>): Map<Int, MemBreakdown> {
        val am = appActivityManager() ?: return emptyMap()
        val out = HashMap<Int, MemBreakdown>()
        for (chunk in pids.chunked(64)) {
            val infos = try {
                am.getProcessMemoryInfo(chunk.toIntArray())
            } catch (_: Throwable) {
                continue
            }
            if (infos == null) continue
            for (i in chunk.indices) {
                val mi = infos.getOrNull(i) ?: continue
                val pss = mi.totalPss.toLong()
                if (pss <= 0L) continue
                val priv = mi.totalPrivateClean.toLong() + mi.totalPrivateDirty.toLong()
                val shared = (pss - priv).coerceAtLeast(0L)
                out[chunk[i]] = MemBreakdown(
                    // 官方 API 不提供 RSS，留 0 让调用方保留 ps 的驻留值，不要伪造。
                    rssKb = 0L,
                    pssKb = pss,
                    privateKb = priv,
                    sharedKb = shared,
                    valid = true,
                    pssBased = true
                )
            }
        }
        return out
    }

    /** 优先用 scan() 传进来的 ActivityManager；拿不到再反射全局 Application。 */
    private fun appActivityManager(): ActivityManager? = lastAm ?: try {
        val app = Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? android.content.Context
        app?.getSystemService(ActivityManager::class.java)
    } catch (_: Throwable) {
        null
    }

    /**
     * 给一批 Proc 填充内存细分（原地返回新列表，Proc 是不可变 data class）。
     *
     * 读到 smaps 时，用同源同刻的 smaps Rss 覆盖 ps 的 rss：RSS / 独立 / 共享 / PSS
     * 因此来自同一次读取，Rss ≡ Private+Shared 恒成立，明细永远自洽。
     *
     * 不再用「smaps Rss 是否 ≥ ps 的一半」做取舍——那种混用会让总量与明细来自
     * 两个数据源两个时刻，正是此前「总 ≠ 独立+共享」的根源。
     */
    fun withBreakdowns(procs: List<Proc>): List<Proc> {
        if (procs.isEmpty()) return procs
        val map = try {
            readBreakdowns(procs.map { it.pid })
        } catch (_: Throwable) {
            // 细分内存是增强项，任何失败都不能影响进程列表本身
            emptyMap()
        }
        return procs.map { p ->
            val bd = map[p.pid]
            if (bd != null && bd.usable) {
                p.copy(rssKb = if (bd.rssKb > 0L) bd.rssKb else p.rssKb, breakdown = bd)
            } else p
        }
    }

    /**
     * Read utime+stime (jiffies) and oom_score_adj for every process in one shell call.
     *
     * 提速关键：用 shell 内建 `read < file` 读取文件，绝不在循环里 `$(cat ...)`。
     * 后者每读一个进程就 fork 一次 cat，几百个进程 = 几百次 fork，是"扫描五六秒"
     * 的头号来源。改成内建 read 后整段仍是"一次 shell 调用、零 fork"，毫秒级完成。
     */
    private fun readJiffies(): Map<Int, Long> {
        val cmd = "for d in /proc/[0-9]*; do p=\${d##*/}; " +
                "IFS= read -r line < \"\$d/stat\" 2>/dev/null || continue; " +
                "rest=\${line#*) }; set -- \$rest; " +
                "a=x; IFS= read -r a < \"\$d/oom_score_adj\" 2>/dev/null || a=x; " +
                "echo \"\$p \$(( \${12:-0} + \${13:-0} )) \${a:-x}\"; done"
        val map = mutableMapOf<Int, Long>()
        val adj = mutableMapOf<Int, Int>()
        val r = ShellExec.run(arrayOf("sh", "-c", cmd))
        for (line in r.stdout.lines()) {
            val p = line.trim().split(Regex("\\s+"))
            if (p.size >= 2) {
                val pid = p[0].toIntOrNull() ?: continue
                map[pid] = p[1].toLongOrNull() ?: 0L
                if (p.size >= 3) p[2].toIntOrNull()?.let { adj[pid] = it }
            }
        }
        oomAdjMap = adj
        return map
    }

    /**
     * oom_score_adj >= 900 means the process is in the cached/empty LRU bucket
     * (Android's CACHED_APP_MIN_ADJ = 900). These are "redundant" processes that
     * can be reclaimed at any time — the ideal set for a safe mass clean-up.
     */
    fun isRedundant(p: Proc): Boolean = p.oomAdj >= 900

    /**
     * Best-effort current foreground package via dumpsys (works under Shizuku).
     *
     * Cleaning must NEVER force-stop the app the user is actively looking at:
     * that kills the app, the system switches to the next task, and the user
     * gets "kicked out" — often onto this app's own main screen. Detecting the
     * foreground package lets us exclude it from every candidate list.
     */
    private var fgCache: String? = null
    private var fgCacheAt = 0L
    /** 前台包缓存有效期：一次扫描/清理操作内多次取前台只跑一次 dumpsys。 */
    private const val FG_CACHE_MS = 10_000L

    fun foregroundPackage(ignoreCache: Boolean = false): String? {
        val now = System.currentTimeMillis()
        // 提速 + 去重：预览/过滤/清理/扫描在同一次用户操作里会连续取前台，
        // 缓存延长到 10s 可避免每一次都跑重量级 dumpsys（这是"扫描慢"的另一主因）。
        // 临时保活要锁定「此刻」前台，调用方传 ignoreCache=true 绕过缓存。
        if (!ignoreCache) fgCache?.let { if (now - fgCacheAt < FG_CACHE_MS) return it }
        // dumpsys window 只 dump 窗口栈，比 dumpsys activity activities 快得多；
        // 且 mCurrentFocus 正是用户此刻看到的应用。先跑它，拿不到再退回 activity。
        val w = ShellExec.run(arrayOf("sh", "-c",
            "dumpsys window 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | head -n 1"))
        var pkg = parsePkg(w.stdout)
        if (pkg == null || pkg == "null") {
            val a = ShellExec.run(arrayOf("sh", "-c",
                "dumpsys activity activities 2>/dev/null | grep -E 'mResumedActivity|topResumedActivity|mFocusedActivity' | head -n 1"))
            pkg = parsePkg(a.stdout)
        }
        fgCache = pkg
        fgCacheAt = now
        return pkg
    }

    private fun parsePkg(s: String): String? {
        if (s.isBlank()) return null
        Regex("""\bu\d+\s+([A-Za-z0-9_.]+)/""").find(s)?.let { return it.groupValues[1] }
        return Regex("""\su\d+\s+([A-Za-z0-9_.]+)""").find(s)?.groupValues?.get(1)
    }

    /**
     * 按包名读取其所有进程及每个进程的线程，供清理列表展开时按需调用。
     *
     * 低占用：一次 shell 调用读 /proc，用 awk 一次性输出，不在 App 内常驻任何数据；
     * 只有用户点开某个应用时才执行，折叠/刷新后结果由调用方丢弃。
     * 线程名取内核 comm（/proc/<pid>/task/<tid>/comm），最多 15 字符，符合 Linux 限制。
     */
    fun processTree(packageName: String): List<ProcInfo> {
        if (packageName.isBlank()) return emptyList()
        // 主进程名即包名，子进程为 包名:后缀；comm 可能被截断，用 cmdline 匹配更稳。
        // 一次 awk 遍历 /proc/[0-9]*，匹配 cmdline 以 包名 或 包名: 开头的进程，
        // 再读它 /task 下的线程。输出协议：P<pid>\t<rss>\t<name> / T<pid>\t<tid>\t<name>\t<state>
        val script = "base='$packageName'; " +
                "for d in /proc/[0-9]*; do " +
                "  p=\${d##*/}; " +
                "  n=\$(tr '\\0' ' ' < \"\$d/cmdline\" 2>/dev/null | cut -d' ' -f1); " +
                "  case \"\$n\" in \"\$base\"|\"\$base\":*) ;; *) continue;; esac; " +
                "  rss=\$(awk '/^Rss:/{print \$2;exit}' \"\$d/smaps_rollup\" 2>/dev/null); " +
                "  [ -z \"\$rss\" ] && rss=\$(awk '/^Rss:/{s+=\$2}END{print s+0}' \"\$d/smaps\" 2>/dev/null); " +
                "  short=\${n##*/}; echo \"P\t\$p\t\${rss:-0}\t\$n\"; " +
                "  for t in \"\$d/task/[0-9]*\"; do " +
                "    [ -d \"\$t\" ] || continue; tid=\${t##*/}; " +
                "    tn=\$(cat \"\$t/comm\" 2>/dev/null); " +
                "    ts=\$(awk '{print \$3}' \"\$t/stat\" 2>/dev/null); " +
                "    echo \"T\t\$p\t\$tid\t\${tn:-?}\t\${ts:-?}\"; " +
                "  done; " +
                "done"
        val r = ShellExec.run(arrayOf("sh", "-c", script))
        val procs = LinkedHashMap<Int, MutableList<ThreadInfo>>()
        val names = HashMap<Int, String>()
        val rss = HashMap<Int, Long>()
        for (line in r.stdout.lines()) {
            val x = line.split('\t')
            if (x.size < 3) continue
            when (x[0]) {
                "P" -> if (x.size >= 4) {
                    val pid = x[1].toIntOrNull() ?: continue
                    names[pid] = x[3]
                    rss[pid] = x[2].toLongOrNull() ?: 0L
                    procs.putIfAbsent(pid, ArrayList())
                }
                "T" -> if (x.size >= 4) {
                    val pid = x[1].toIntOrNull() ?: continue
                    val tid = x[2].toIntOrNull() ?: continue
                    procs.getOrPut(pid) { ArrayList() }.add(ThreadInfo(tid, x[3], x.getOrNull(4) ?: ""))
                }
            }
        }
        return procs.map { (pid, threads) ->
            ProcInfo(pid, names[pid] ?: pid.toString(), rss[pid] ?: 0L, threads.sortedBy { it.tid })
        }.sortedByDescending { it.rssKb }
    }

    /** Detailed information for one PID, read on demand when the user taps a row. */
    fun detail(pid: Int): Detail {
        val script = "echo \"NAME=\$(sed -n 's/^Name:[[:space:]]*//p' /proc/$pid/status 2>/dev/null)\"; " +
                "echo \"STATE=\$(sed -n 's/^State:[[:space:]]*//p' /proc/$pid/status 2>/dev/null)\"; " +
                "echo \"THREADS=\$(sed -n 's/^Threads:[[:space:]]*//p' /proc/$pid/status 2>/dev/null)\"; " +
                "echo \"NICE=\$(awk '{print \$19}' /proc/$pid/stat 2>/dev/null)\"; " +
                "echo \"CMDLINE=\$(tr '\\0' ' ' < /proc/$pid/cmdline 2>/dev/null)\"; " +
                "echo \"EXE=\$(readlink /proc/$pid/exe 2>/dev/null)\""
        val r = ShellExec.run(arrayOf("sh", "-c", script))
        val map = mutableMapOf<String, String>()
        for (line in r.stdout.lines()) {
            val i = line.indexOf('=')
            if (i > 0) map[line.substring(0, i)] = line.substring(i + 1).trim()
        }
        return Detail(
            name = map["NAME"] ?: "",
            state = map["STATE"] ?: "",
            threads = map["THREADS"] ?: "",
            nice = map["NICE"] ?: "",
            cmdline = map["CMDLINE"]?.trim() ?: "",
            exe = map["EXE"] ?: ""
        )
    }
}
