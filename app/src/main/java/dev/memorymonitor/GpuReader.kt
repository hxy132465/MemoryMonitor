package dev.memorymonitor

/**
 * 全设备 CPU / GPU 占用率读取器。
 *
 * 口径说明（重要，UI 必须如实标注）：
 * - Android 没有「按进程 GPU 占用率」的公开 API，sysfs 里的 GPU 计数器都是**全设备**的。
 *   因此这里给出的 GPU 占用率是全设备口径，不能归因到单个 App。CPU 同样是全设备（所有核合计）。
 * - GPU 数据源不写死单一路径，而是**动态扫描**所有常见候选节点，按可靠性回退：
 *   1) 高通 Adreno `gpubusy`（busy/total 两个累计计数）→ 取两次差值算占用率（最准）；
 *   2) `gpu_busy_percentage` / devfreq `loading`（已是 0~100 百分比，直接读）；
 *   3) Mali `utilisation` / `utilisation_clamped`、联发科 GED `gpu_utilisation`（0~100）。
 * - 累计型计数器必须两次采样取差才有「当前占用率」意义，因此首次采样 GPU 返回 null，第二次起才有值。
 * - 读不到就返回 null，并把「Shizuku 授权状态 / 找到几个节点 / 每个节点的值或 NO_READ」写进
 *   detail 供长按诊断，明确区分「无权限」与「机型无对应节点」，绝不编造数字。
 *
 * 所有 shell 走 [ShellExec]，Shizuku（ADB/root）授权后可读到普通权限读不到的节点。
 */
object GpuReader {

    data class Usage(
        val cpuPercent: Float?,   // 全设备 CPU 占用率，null = 尚未建立基线/读不到
        val gpuPercent: Float?,   // 全设备 GPU 占用率，null = 不支持/无权限/尚未建立基线
        val gpuSource: String,    // 数据源标签，供 UI 标注
        val detail: String        // 原始读数诊断，供长按查看
    ) {
        val hasGpu: Boolean get() = gpuPercent != null
    }

    /** 单个候选 GPU 节点：类型 / 路径 / 读数（NO_READ = 存在但无权限读）。 */
    private data class Probe(val type: String, val path: String, val value: String)

    // 一次 shell 调用抓全部候选节点。probe 对每个候选：存在且可读→"TYPE|路径|值"；
    // 存在但不可读→"TYPE|路径|NO_READ"；不存在→不输出。这样诊断能精确区分三种情况。
    private val SCRIPT = """
        echo "CPU|${'$'}(head -n 1 /proc/stat 2>/dev/null)"
        probe() { pp="${'$'}2"; if [ -e "${'$'}pp" ]; then if [ -r "${'$'}pp" ]; then vv=${'$'}(head -n 1 "${'$'}pp" 2>/dev/null); echo "${'$'}1|${'$'}pp|${'$'}vv"; else echo "${'$'}1|${'$'}pp|NO_READ"; fi; fi; }
        for f in /sys/class/kgsl/*/gpubusy /sys/devices/platform/kgsl*/kgsl/*/gpubusy /sys/devices/platform/kgsl-3d0/kgsl/kgsl-3d0/gpubusy; do probe KS "${'$'}f"; done
        for d in /sys/class/devfreq/*; do for n in gpu_busy_percentage loading; do probe GP "${'$'}d/${'$'}n"; done; done
        for d in /sys/class/misc/mali* /sys/devices/platform/mali* /sys/devices/platform/*/mali*; do for n in utilisation utilisation_clamped utilization; do probe ML "${'$'}d/device/${'$'}n"; probe ML "${'$'}d/${'$'}n"; done; done
        for f in /sys/kernel/ged/hal/gpu_utilisation /sys/module/ged/parameters/gpu_utilisation /sys/kernel/gpu/gpu_busy; do probe ML "${'$'}f"; done
    """.trimIndent()

    // CPU 差值基线：/proc/stat 的 total jiffies 与 busy jiffies
    private var prevCpuTotal: Long = -1L
    private var prevCpuBusy: Long = -1L
    // GPU 差值基线：gpubusy 的 busy / total 累计计数（按节点路径隔离，换节点自动重建）
    private var prevGpuBusy: Long = -1L
    private var prevGpuTotal: Long = -1L
    private var prevGpuPath = ""

    private var lastMs = 0L
    private var cached = Usage(null, null, "待采样", "")
    /** 两个 UI（悬浮窗 + 任务管理器）可能几乎同时触发，短间隔内直接复用缓存，避免差值被抖成 0。 */
    private const val MIN_GAP_MS = 350L

    /** 重置基线：切后台久置后回来、或授权状态变化时调用，避免拿陈旧的累计值算差值。 */
    fun reset() {
        prevCpuTotal = -1L; prevCpuBusy = -1L
        prevGpuBusy = -1L; prevGpuTotal = -1L; prevGpuPath = ""
        lastMs = 0L
        cached = Usage(null, null, "待采样", "")
    }

    fun sample(force: Boolean = false): Usage {
        val now = System.currentTimeMillis()
        if (!force && now - lastMs < MIN_GAP_MS) return cached
        lastMs = now

        val r = try {
            ShellExec.run(arrayOf("sh", "-c", SCRIPT))
        } catch (_: Throwable) {
            return cached
        }
        val lines = r.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

        // ---- CPU：/proc/stat 第一行取差 ----
        val cpuLine = lines.firstOrNull { it.startsWith("CPU|") }?.removePrefix("CPU|")?.trim()
        val cpuPct = computeCpu(cpuLine)

        // ---- 解析候选节点 ----
        val probes = lines.mapNotNull { ln ->
            val parts = ln.split("|", limit = 3)
            if (parts.size == 3 && (parts[0] == "KS" || parts[0] == "GP" || parts[0] == "ML"))
                Probe(parts[0], parts[1], parts[2]) else null
        }

        var gpuPct: Float? = null
        var source = "不支持 / 无权限"

        // ① gpubusy 差值（最准）：内容是 "busy total" 两个累计计数
        val ks = probes.firstOrNull { it.type == "KS" && it.value != "NO_READ" }
        if (ks != null) {
            val nums = ks.value.split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
            if (nums.size >= 2) {
                val busy = nums[0]; val total = nums[1]
                // 节点换了就重建基线，避免拿 A 节点的累计值给 B 节点算差
                if (ks.path != prevGpuPath) {
                    prevGpuBusy = -1L; prevGpuTotal = -1L; prevGpuPath = ks.path
                }
                if (total > 0 && prevGpuBusy >= 0 && prevGpuTotal >= 0 && total >= prevGpuTotal) {
                    val db = (busy - prevGpuBusy).coerceAtLeast(0)
                    val dt = (total - prevGpuTotal).coerceAtLeast(0)
                    if (dt > 0) {
                        gpuPct = ((db.toDouble() / dt) * 100.0).toFloat().coerceIn(0f, 100f)
                        source = "高通 Adreno（gpubusy 差值）"
                    }
                }
                prevGpuBusy = busy; prevGpuTotal = total
            }
        }

        // ② 单值百分比：gpu_busy_percentage / devfreq loading / Mali utilisation / GED。
        //    只认路径里带 gpu/kgsl/mali/utilisation 关键字的，避免把 DDR/CPU 的 loading 误当 GPU。
        if (gpuPct == null) {
            val cand = probes.firstOrNull { p ->
                val readable = p.value != "NO_READ" && p.value.isNotEmpty()
                val path = p.path.lowercase()
                val isGpuish = path.contains("gpu") || path.contains("kgsl") || path.contains("mali") ||
                        path.contains("utilisation") || path.contains("utilization")
                readable && isGpuish
            }
            if (cand != null) {
                val v = cand.value.split(Regex("\\s+")).firstOrNull()?.toFloatOrNull()
                if (v != null) {
                    gpuPct = v.coerceIn(0f, 100f)
                    source = when {
                        cand.path.contains("gpu_busy_percentage", true) -> "GPU busy percentage"
                        cand.path.contains("loading", true) -> "devfreq loading"
                        cand.path.contains("ged", true) -> "联发科 GED utilisation"
                        else -> "Mali utilisation"
                    }
                }
            }
        }

        // ---- 诊断：明确区分「无权限」与「机型无节点」 ----
        val authorized = ShellExec.isAuthorized()
        val diag = StringBuilder()
        diag.append(if (authorized) "Shizuku已授权" else "Shizuku未授权(仅app级)")
        if (probes.isEmpty()) {
            diag.append(" · 未发现任何GPU节点(机型无对应路径或路径被隐藏)")
        } else {
            diag.append(" · 发现${probes.size}个GPU节点: ")
            diag.append(probes.take(6).joinToString(", ") {
                "${it.path.substringAfterLast('/')}=${it.value}"
            })
        }
        cached = Usage(cpuPct, gpuPct, source, diag.toString())
        return cached
    }

    /** /proc/stat: cpu user nice system idle iowait irq softirq steal ...；busy = 非 idle/非 iowait。 */
    private fun computeCpu(line: String?): Float? {
        if (line == null) return null
        val nums = line.split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (nums.size < 4) return null
        val total = nums.sum()
        val idle = nums.getOrNull(3) ?: 0L
        val iowait = nums.getOrNull(4) ?: 0L
        val busy = (total - idle - iowait).coerceAtLeast(0L)
        if (total <= prevCpuTotal) {           // 首次或计数回退（重启/溢出），重建基线
            prevCpuTotal = total; prevCpuBusy = busy
            return null
        }
        val dt = total - prevCpuTotal
        val db = (busy - prevCpuBusy).coerceAtLeast(0L)
        prevCpuTotal = total; prevCpuBusy = busy
        return ((db.toDouble() / dt) * 100.0).toFloat().coerceIn(0f, 100f)
    }
}
