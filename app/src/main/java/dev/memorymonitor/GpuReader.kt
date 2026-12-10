package dev.memorymonitor

/**
 * 全设备 CPU 占用率 + GPU 当前频率读取器。
 *
 * 口径说明（重要，UI 必须如实标注）：
 * - CPU：全设备所有核合计的占用率（/proc/stat 差值），可正常读取。
 * - GPU：显示**当前频率**而非占用率。原因：Android 没有按进程 GPU 占用率的公开 API；
 *   很多 ROM（如华为麒麟）也不暴露整机 GPU 占用率节点，但普遍提供 devfreq 的当前频率。
 *   频率是真实、可读的硬件状态，比编一个占用率数字更诚实有用。
 * - GPU 频率来源按优先级：
 *   1) devfreq `cur_freq`（Hz，自动换算 MHz）——优先取路径含 gpu 的设备（如 gpufreq）；
 *   2) 高通 kgsl `gpuclk` / `clock_mhz`；
 *   3) Mali `clock` / `cur_freq`。
 * - 读不到就返回 null，并把「Shizuku 授权状态 / 找到几个节点 / 原始值」写进 detail 供长按诊断。
 *
 * 所有 shell 走 [ShellExec]，Shizuku（ADB/root）授权后可读到普通权限读不到的节点。
 */
object GpuReader {

    data class Usage(
        val cpuPercent: Float?,   // 全设备 CPU 占用率，null = 尚未建立基线/读不到
        val gpuFreqMhz: Long?,    // GPU 当前频率(MHz)，null = 读不到
        val gpuSource: String,    // 数据源标签，供 UI 标注
        val detail: String        // 原始读数诊断，供长按查看
    ) {
        val hasGpu: Boolean get() = gpuFreqMhz != null
    }

    /** 单个候选节点：类型 / 路径 / 读数（NO_READ = 存在但无权限读）。 */
    private data class Probe(val type: String, val path: String, val value: String)

    // 一次 shell 调用抓全部候选节点。probe：存在且可读→"TYPE|路径|值"；
    // 存在但不可读→"TYPE|路径|NO_READ"；不存在→不输出。
    // CF=cur_freq(Hz)  CM=clock_mhz(MHz)  CK=gpuclk(Hz)  MC=Mali clock
    private val SCRIPT = """
        echo "CPU|${'$'}(head -n 1 /proc/stat 2>/dev/null)"
        probe() { pp="${'$'}2"; if [ -e "${'$'}pp" ]; then if [ -r "${'$'}pp" ]; then vv=${'$'}(head -n 1 "${'$'}pp" 2>/dev/null); echo "${'$'}1|${'$'}pp|${'$'}vv"; else echo "${'$'}1|${'$'}pp|NO_READ"; fi; fi; }
        for d in /sys/class/devfreq/*; do probe CF "${'$'}d/cur_freq"; done
        for f in /sys/class/kgsl/*/gpuclk /sys/class/kgsl/kgsl-3d0/gpuclk; do probe CK "${'$'}f"; done
        for f in /sys/class/kgsl/kgsl-3d0/clock_mhz; do probe CM "${'$'}f"; done
        for f in /sys/class/misc/mali0/device/clock /sys/class/misc/mali0/device/cur_freq /sys/devices/platform/e82c0000.mali/clock; do probe MC "${'$'}f"; done
    """.trimIndent()

    // CPU 差值基线
    private var prevCpuTotal: Long = -1L
    private var prevCpuBusy: Long = -1L

    private var lastMs = 0L
    private var cached = Usage(null, null, "待采样", "")
    /** 两个 UI（悬浮窗 + 任务管理器）可能几乎同时触发，短间隔内直接复用缓存。 */
    private const val MIN_GAP_MS = 350L

    fun reset() {
        prevCpuTotal = -1L; prevCpuBusy = -1L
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

        // ---- CPU ----
        val cpuLine = lines.firstOrNull { it.startsWith("CPU|") }?.removePrefix("CPU|")?.trim()
        val cpuPct = computeCpu(cpuLine)

        // ---- 解析候选节点 ----
        val probes = lines.mapNotNull { ln ->
            val parts = ln.split("|", limit = 3)
            if (parts.size == 3 && parts[0] in setOf("CF", "CM", "CK", "MC"))
                Probe(parts[0], parts[1], parts[2]) else null
        }

        var freqMhz: Long? = null
        var source = "不支持 / 无权限"

        // 优先选路径含 gpu 的 CF（如 gpufreq），其次其它 CF，再 CK/CM/MC。
        val cfSorted = probes.filter { it.type == "CF" }
            .sortedByDescending { it.path.lowercase().contains("gpu") }
        val ordered = cfSorted + probes.filter { it.type == "CK" } +
                probes.filter { it.type == "CM" } + probes.filter { it.type == "MC" }

        for (p in ordered) {
            if (p.value == "NO_READ") continue
            val raw = p.value.split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: continue
            if (raw <= 0) continue
            // 单位换算：CM 已是 MHz；cur_freq 常见 Hz（如 710000000），
            // 也有 kHz（如 498000=498MHz）或直接 MHz（如 710）。按量级自动识别。
            val mhz = when (p.type) {
                "CM" -> raw
                else -> when {
                    raw >= 100_000_000L -> raw / 1_000_000L   // Hz
                    raw >= 10_000L -> raw / 1_000L            // kHz
                    else -> raw                                // 已是 MHz
                }
            }
            if (mhz !in 1L..20_000L) continue   // 过滤异常值
            freqMhz = mhz
            source = when {
                p.path.contains("gpufreq", true) -> "GPU devfreq（gpufreq）"
                p.path.contains("gpu", true) -> "GPU devfreq"
                p.type == "CK" -> "高通 kgsl gpuclk"
                p.type == "CM" -> "高通 kgsl clock_mhz"
                else -> "Mali clock"
            }
            break
        }

        // ---- 诊断 ----
        val authorized = ShellExec.isAuthorized()
        val diag = StringBuilder()
        diag.append(if (authorized) "Shizuku已授权" else "Shizuku未授权(仅app级)")
        if (probes.isEmpty()) {
            diag.append(" · 未发现GPU频率节点")
        } else {
            diag.append(" · 发现${probes.size}个频率节点: ")
            diag.append(probes.take(6).joinToString(", ") {
                "${it.path.substringAfterLast('/')}=${it.value}"
            })
        }
        cached = Usage(cpuPct, freqMhz, source, diag.toString())
        return cached
    }

    /** /proc/stat: cpu user nice system idle iowait ...；busy = 非 idle/非 iowait。 */
    private fun computeCpu(line: String?): Float? {
        if (line == null) return null
        val nums = line.split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (nums.size < 4) return null
        val total = nums.sum()
        val idle = nums.getOrNull(3) ?: 0L
        val iowait = nums.getOrNull(4) ?: 0L
        val busy = (total - idle - iowait).coerceAtLeast(0L)
        if (total <= prevCpuTotal) {
            prevCpuTotal = total; prevCpuBusy = busy
            return null
        }
        val dt = total - prevCpuTotal
        val db = (busy - prevCpuBusy).coerceAtLeast(0L)
        prevCpuTotal = total; prevCpuBusy = busy
        return ((db.toDouble() / dt) * 100.0).toFloat().coerceIn(0f, 100f)
    }
}
