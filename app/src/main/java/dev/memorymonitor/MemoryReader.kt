package dev.memorymonitor

import android.app.ActivityManager
import android.content.Context
import java.io.BufferedReader
import java.io.FileReader
import kotlin.math.roundToInt

/**
 * Lightweight memory sampler. Reads /proc/meminfo (single small file, no polling loops),
 * with ActivityManager as a fallback for unavailable kernels.
 */
data class MemInfo(
    val totalKb: Long = 0,
    val availableKb: Long = 0,
    val usedKb: Long = 0,
    val cachedKb: Long = 0,
    val freeKb: Long = 0,
    val swapTotalKb: Long = 0,
    val swapUsedKb: Long = 0
) {
    val usedPercent: Int
        get() = if (totalKb > 0) ((usedKb.toFloat() / totalKb) * 100).roundToInt() else 0
}

object MemoryReader {

    fun read(context: Context): MemInfo {
        val fields = readProcMeminfo()
        val total = fields["MemTotal"] ?: 0L
        var available = fields["MemAvailable"] ?: -1L

        if (available < 0) {
            // Fallback for old kernels: free + cached + reclaimable
            val free = fields["MemFree"] ?: 0L
            val cached = fields["Cached"] ?: 0L
            val reclaimable = fields["SReclaimable"] ?: 0L
            available = free + cached + reclaimable
        }

        // Last-resort fallback via ActivityManager
        if (total <= 0L) {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            val totalBytes = mi.totalMem
            val availBytes = mi.availMem
            return MemInfo(
                totalKb = totalBytes / 1024,
                availableKb = availBytes / 1024,
                usedKb = (totalBytes - availBytes) / 1024,
                cachedKb = 0,
                freeKb = availBytes / 1024,
                swapTotalKb = 0,
                swapUsedKb = 0
            )
        }

        val free = fields["MemFree"] ?: 0L
        val cached = (fields["Cached"] ?: 0L) +
                (fields["Buffers"] ?: 0L) +
                (fields["SReclaimable"] ?: 0L)
        val swapTotal = fields["SwapTotal"] ?: 0L
        val swapFree = fields["SwapFree"] ?: 0L

        return MemInfo(
            totalKb = total,
            availableKb = available,
            usedKb = (total - available).coerceAtLeast(0),
            cachedKb = cached,
            freeKb = free,
            swapTotalKb = swapTotal,
            swapUsedKb = (swapTotal - swapFree).coerceAtLeast(0)
        )
    }

    private fun readProcMeminfo(): Map<String, Long> {
        val map = HashMap<String, Long>(24)
        try {
            BufferedReader(FileReader("/proc/meminfo")).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: break
                    val colon = l.indexOf(':')
                    if (colon <= 0) continue
                    val key = l.substring(0, colon).trim()
                    val rest = l.substring(colon + 1).trim()
                    val space = rest.indexOf(' ')
                    val valueStr = if (space > 0) rest.substring(0, space) else rest
                    val value = valueStr.toLongOrNull() ?: continue
                    map[key] = value
                }
            }
        } catch (_: Exception) {
            // ignore; caller falls back to ActivityManager
        }
        return map
    }

    /**
     * Format KB into a human-readable GB/MB string.
     * MB 保留一位小数，避免 1536KB 显示成"1 MB"丢失精度（细分项数值小时尤其明显）。
     */
    fun formatKb(kb: Long): String = when {
        kb >= 1024 * 1024 -> String.format("%.1f GB", kb / 1048576f)
        kb >= 1024 -> {
            val mb = kb / 1024f
            if (mb >= 100f) String.format("%.0f MB", mb) else String.format("%.1f MB", mb)
        }
        else -> String.format("%d KB", kb)
    }
}
