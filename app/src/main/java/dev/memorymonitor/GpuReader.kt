package dev.memorymonitor

/**
 * 全设备 CPU / GPU 占用率读取器。
 *
 * 口径说明（重要，UI 必须如实标注）：
 * - Android 没有「按进程 GPU 占用率」的公开 API，sysfs 里的 GPU 计数器都是**全设备**的。
 *   因此这里给出的 GPU 占用率是全设备口径，不能归因到单个 App。CPU 同样是全设备（所有核合计）。
 * - GPU 数据源按可靠性回退：
 *   1) 高通 Adreno  `/sys/class/kgsl/kgsl-3d0/gpubusy`（两个累计计数 busy/total）→ 取两次差值算占用率；
 *   2) kgsl/devfreq `gpu_busy_percentage`（已是 0~100 百分比，直接读）；
 *   3) Mali         `utilisation` / `utilisation_clamped`（0~100）；
 *   4) 联发科 GED    `gpu_utilisation`。
 * - 这些计数器绝大多数是**累计值**（自开机以来的 busy/total），单次读只能得到平均值，
 *   必须两次采样取差才有「当前占用率」意义。因此首次采样返回 null，第二次起才有值。
 * - 任何一步读不到都返回 null（GPU=不支持/无权限），绝不编造数字。
 *
 * 所有 shell 走 [ShellExec]，因此 Shizuku（ADB/root）授权后可读到普通权限读不到的节点。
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

    // 一次 shell 调用抓全部候选节点，带键前缀便于解析。
    private val SCRIPT = """
        echo "CPU|${'$'}(head -n 1 /proc/stat 2>/dev/null)"
        for f in /sys/class/kgsl/kgsl-3d0/gpubusy \
                 /sys/devices/platform/kgsl-3d0.0/kgsl/kgsl-3d0/gpubusy \
                 /sys/devices/platform/kgsl-3d0/kgsl/kgsl-3d0/gpubusy; do
            [ -r "${'$'}f" ] && echo "KS|${'$'}(cat "${'$'}f" 2>/dev/null)"
        done
        for f in /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage \
                 /sys/class/devfreq/*/gpu_busy_percentage; do
            [ -r "${'$'}f" ] && echo "GP|${'$'}(cat "${'$'}f" 2>/dev/null)"
        done
        for f in /sys/class/misc/mali0/device/utilisation \
                 /sys/class/misc/mali0/device/utilisation_clamped \
                 /sys/kernel/ged/hal/gpu_utilisation \
                 /sys/kernel/gpu/gpu_busy; do
            [ -r "${'$'}f" ] && echo "ML|${'$'}(cat "${'$'}f" 2>/dev/null)"
        done
    """.trimIndent()

    // CPU 差值基线：/proc/stat 的 total jiffies 与 busy jiffies
    private var prevCpuTotal: Long = -1L
    private var prevCpuBusy: Long = -1L
    // GPU 差值基线：gpubusy 的 busy / total 累计计数
    private var prevGpuBusy: Long = -1L
    private var prevGpuTotal: Long = -1L

    private var lastMs = 0L
    private var cached = Usage(null, null, "待采样", "")
    /** 两个 UI（悬浮窗 + 任务管理器）可能几乎同时触发，短间隔内直接复用缓存，避免差值被抖成 0。 */
    private const val MIN_GAP_MS = 350L

    /** 重置基线：切后台久置后回来、或授权状态变化时调用，避免拿陈旧的累计值算差值。 */
    fun reset() {
        prevCpuTotal = -1L; prevCpuBusy = -1L
        prevGpuBusy = -1L; prevGpuTotal = -1L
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

        // ---- GPU：按优先级解析 ----
        val ksRaw = lines.firstOrNull { it.startsWith("KS|") }?.removePrefix("KS|")?.trim()
        val gpRaw = lines.firstOrNull { it.startsWith("GP|") }?.removePrefix("GP|")?.trim()
        val mlRaw = lines.firstOrNull { it.startsWith("ML|") }?.removePrefix("ML|")?.trim()

        var gpuPct: Float? = null
        var source = "不支持 / 无权限"
        val diag = StringBuilder()

        // ① gpubusy 差值（最准）：内容是 "busy total" 两个累计计数
        val ks = ksRaw?.split(Regex("\\s+"))?.mapNotNull { it.toLongOrNull() }
        if (ks != null && ks.size >= 2) {
            val busy = ks[0]; val total = ks[1]
            diag.append("gpubusy busy=$busy total=$total")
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

        // ② gpu_busy_percentage：已是百分比，直接读
        if (gpuPct == null) {
            val v = gpRaw?.split(Regex("\\s+"))?.firstOrNull()?.toFloatOrNull()
            if (v != null) {
                gpuPct = v.coerceIn(0f, 100f)
                source = "GPU busy percentage"
                diag.append(if (diag.isEmpty()) "" else " · ").append("busy%=$v")
            }
        }

        // ③ Mali / GED utilisation：0~100
        if (gpuPct == null) {
            val v = mlRaw?.split(Regex("\\s+"))?.firstOrNull()?.toFloatOrNull()
            if (v != null) {
                gpuPct = v.coerceIn(0f, 100f)
                source = "Mali / GED utilisation"
                diag.append(if (diag.isEmpty()) "" else " · ").append("util=$v")
            }
        }

        if (cpuLine != null) {
            diag.append(if (diag.isEmpty()) "" else " · ").append("/proc/stat 已读")
        }
        if (diag.isEmpty()) diag.append("无可用 GPU 节点")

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
