package dev.memorymonitor

import android.content.Context
import android.content.SharedPreferences

/** Tiny settings holder backed by SharedPreferences. */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("memmon_prefs", Context.MODE_PRIVATE)

    /** Sampling / overlay refresh interval in milliseconds. */
    var intervalMs: Long
        get() = sp.getLong(KEY_INTERVAL, DEFAULT_INTERVAL)
        set(value) = sp.edit().putLong(KEY_INTERVAL, value).apply()

    /** Memory usage percentage that turns the overlay red. */
    var warnThreshold: Int
        get() = sp.getInt(KEY_THRESHOLD, DEFAULT_THRESHOLD)
        set(value) = sp.edit().putInt(KEY_THRESHOLD, value).apply()

    var showSwap: Boolean
        get() = sp.getBoolean(KEY_SWAP, false)
        set(value) = sp.edit().putBoolean(KEY_SWAP, value).apply()

    /** Overlay size as a percentage (80 / 100 / 125 / 150). */
    var windowScale: Int
        get() = sp.getInt(KEY_SCALE, DEFAULT_SCALE)
        set(value) = sp.edit().putInt(KEY_SCALE, value).apply()

    /** Background opacity percentage (40..100). */
    var opacity: Int
        get() = sp.getInt(KEY_OPACITY, DEFAULT_OPACITY)
        set(value) = sp.edit().putInt(KEY_OPACITY, value).apply()

    /** Whether to draw the progress bar. */
    var showBar: Boolean
        get() = sp.getBoolean(KEY_BAR, true)
        set(value) = sp.edit().putBoolean(KEY_BAR, value).apply()

    /** Whether the detail panel starts expanded. */
    var defaultExpanded: Boolean
        get() = sp.getBoolean(KEY_DEFAULT_EXPANDED, false)
        set(value) = sp.edit().putBoolean(KEY_DEFAULT_EXPANDED, value).apply()

    /** Lock the overlay at its position (disable dragging). */
    var fixedPosition: Boolean
        get() = sp.getBoolean(KEY_FIXED, false)
        set(value) = sp.edit().putBoolean(KEY_FIXED, value).apply()

    /** Docking corner: 0=custom (remember x/y), 1=top-left, 2=top-right, 3=bottom-left, 4=bottom-right. */
    var positionPreset: Int
        get() = sp.getInt(KEY_PRESET, PRESET_CUSTOM)
        set(value) = sp.edit().putInt(KEY_PRESET, value).apply()

    /** Remembered custom position (relative to TOP|START). */
    var posX: Int
        get() = sp.getInt(KEY_POS_X, 24)
        set(value) = sp.edit().putInt(KEY_POS_X, value).apply()

    var posY: Int
        get() = sp.getInt(KEY_POS_Y, 120)
        set(value) = sp.edit().putInt(KEY_POS_Y, value).apply()

    /** Start the monitor automatically after boot. */
    var bootStart: Boolean
        get() = sp.getBoolean(KEY_BOOT, false)
        set(value) = sp.edit().putBoolean(KEY_BOOT, value).apply()

    /**
     * 用户的运行意图：true=希望悬浮窗持续显示，false=用户主动停止。
     * 与 MonitorServiceHolder.running（进程内在运行标志）分开：
     * - 进程被系统杀死后，本标志仍为 true，看门狗据此自动拉起；
     * - 用户主动停止时置 false，看门狗不再拉起。
     * 开机自启也依赖它记住"上次是开着的"。
     */
    var monitorEnabled: Boolean
        get() = sp.getBoolean(KEY_MONITOR_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_MONITOR_ENABLED, value).apply()

    /**
     * Remembered selection of redundant system processes to clean.
     * Map of packageName -> selected(true)/excluded(false).
     * A package not present is treated as selected by default.
     */
    var redundantSelection: Map<String, Boolean>
        get() {
            val raw = sp.getString(KEY_REDUNDANT_SELECTION, "") ?: ""
            if (raw.isEmpty()) return emptyMap()
            return raw.split(",").mapNotNull { entry ->
                val i = entry.lastIndexOf('=')
                if (i <= 0) null else {
                    val pkg = entry.substring(0, i)
                    val sel = entry.substring(i + 1).toBooleanStrictOrNull() ?: true
                    pkg to sel
                }
            }.toMap()
        }
        set(value) = sp.edit().putString(
            KEY_REDUNDANT_SELECTION,
            value.entries.joinToString(",") { "${it.key}=${it.value}" }
        ).apply()

    /** Remove all remembered selections (reset to "all selected"). */
    fun clearRedundantSelection() = sp.edit().remove(KEY_REDUNDANT_SELECTION).apply()

    /**
     * 独立清理页：本次勾选是否写入记忆。
     * 开启时点「清理所选」会把勾选状态持久化，下次进入自动恢复；
     * 关闭时本次勾选只对本次清理生效，不改动已有记忆。
     */
    var rememberCleanSelection: Boolean
        get() = sp.getBoolean(KEY_REMEMBER_CLEAN, true)
        set(value) = sp.edit().putBoolean(KEY_REMEMBER_CLEAN, value).apply()

    // ---- 清理候选过滤规则（悬浮窗 + App 内清理页共用）----

    /** 是否把「当前前台应用」也列入清理候选。默认排除，避免误停正在使用的应用。 */
    var cleanIncludeForeground: Boolean
        get() = sp.getBoolean(KEY_CLEAN_INCLUDE_FG, false)
        set(value) = sp.edit().putBoolean(KEY_CLEAN_INCLUDE_FG, value).apply()

    /** 是否把关键组件（SystemUI / launcher / Phone / Shizuku / 本应用等）列入候选。默认排除。 */
    var cleanIncludeCritical: Boolean
        get() = sp.getBoolean(KEY_CLEAN_INCLUDE_CRITICAL, false)
        set(value) = sp.edit().putBoolean(KEY_CLEAN_INCLUDE_CRITICAL, value).apply()

    /** 是否把无包名进程（native daemon / 内核线程）列入候选。默认排除。 */
    var cleanIncludeNoPkg: Boolean
        get() = sp.getBoolean(KEY_CLEAN_INCLUDE_NOPKG, false)
        set(value) = sp.edit().putBoolean(KEY_CLEAN_INCLUDE_NOPKG, value).apply()

    /** 是否把系统应用（uid<10000 或系统分区）列入候选。默认包含。 */
    var cleanIncludeSystem: Boolean
        get() = sp.getBoolean(KEY_CLEAN_INCLUDE_SYSTEM, true)
        set(value) = sp.edit().putBoolean(KEY_CLEAN_INCLUDE_SYSTEM, value).apply()

    /** 清理列表最多显示多少项。默认 500；0=不限制。 */
    var cleanMaxRows: Int
        get() = sp.getInt(KEY_CLEAN_MAX_ROWS, DEFAULT_CLEAN_MAX_ROWS)
        set(value) = sp.edit().putInt(KEY_CLEAN_MAX_ROWS, value).apply()

    // ---- 临时保活状态（见 ForegroundKeepAlive）----
    // 五个字段必须同时写入/清除，否则撤销时会丢失"还原原状"所需的信息
    // （例如原 standby bucket），所以统一用 setKeepAlive/clearKeepAlive，不暴露单字段 setter。

    /** 被保活的目标包名；空串表示当前没有生效的保活。 */
    val keepAlivePkg: String get() = sp.getString(KEY_KEEP_PKG, "") ?: ""
    val keepAliveLabel: String get() = sp.getString(KEY_KEEP_LABEL, "") ?: ""
    /** 到期时间戳（毫秒）；0 = 直到手动取消。 */
    val keepAliveUntil: Long get() = sp.getLong(KEY_KEEP_UNTIL, 0L)
    /** 生效前的 standby bucket 原始输出，用于取消时还原。 */
    val keepAliveOrigBucket: String get() = sp.getString(KEY_KEEP_ORIG_BUCKET, "") ?: ""
    /** 生效前是否本来就在 Doze 白名单（本来就是则取消时不动它）。 */
    val keepAliveWasWhitelisted: Boolean get() = sp.getBoolean(KEY_KEEP_WAS_WHITELISTED, false)

    fun setKeepAlive(
        pkg: String,
        label: String,
        until: Long,
        origBucket: String,
        wasWhitelisted: Boolean
    ) {
        sp.edit()
            .putString(KEY_KEEP_PKG, pkg)
            .putString(KEY_KEEP_LABEL, label)
            .putLong(KEY_KEEP_UNTIL, until)
            .putString(KEY_KEEP_ORIG_BUCKET, origBucket)
            .putBoolean(KEY_KEEP_WAS_WHITELISTED, wasWhitelisted)
            .apply()
    }

    fun clearKeepAlive() {
        sp.edit()
            .remove(KEY_KEEP_PKG)
            .remove(KEY_KEEP_LABEL)
            .remove(KEY_KEEP_UNTIL)
            .remove(KEY_KEEP_ORIG_BUCKET)
            .remove(KEY_KEEP_WAS_WHITELISTED)
            .apply()
    }

    // ---- 保活时长配置 ----

    /** 全局默认保活时长（分钟）；未对某应用单独配置时用这个值。0 = 不定时。 */
    var keepAliveMinutes: Int
        get() = sp.getInt(KEY_KA_MINUTES, DEFAULT_KA_MINUTES)
        set(value) = sp.edit().putInt(KEY_KA_MINUTES, value).apply()

    /**
     * 分应用时长：包名=分钟，多个用逗号分隔。0 表示不定时。
     * 用字符串而非 JSON 是为了零依赖、极小开销（只有设置页读写）。
     */
    val keepAlivePerApp: Map<String, Int>
        get() {
            val raw = sp.getString(KEY_KA_PER_APP, "") ?: ""
            if (raw.isBlank()) return emptyMap()
            val map = LinkedHashMap<String, Int>()
            for (entry in raw.split(',')) {
                val i = entry.lastIndexOf('=')
                if (i <= 0) continue
                val pkg = entry.substring(0, i)
                val min = entry.substring(i + 1).toIntOrNull() ?: continue
                if (min >= 0) map[pkg] = min
            }
            return map
        }

    /** 读取某应用的保活时长：优先分应用配置，否则全局默认。 */
    fun keepAliveMinutesFor(pkg: String): Int = keepAlivePerApp[pkg] ?: keepAliveMinutes

    /** 设置/删除某应用的独立保活时长；minutes<0 表示删除该应用的配置。 */
    fun setKeepAliveMinutesFor(pkg: String, minutes: Int) {
        val map = LinkedHashMap(keepAlivePerApp)
        if (minutes < 0) map.remove(pkg) else map[pkg] = minutes
        sp.edit().putString(KEY_KA_PER_APP, map.entries.joinToString(",") { "${it.key}=${it.value}" }).apply()
    }

    companion object {
        private const val KEY_INTERVAL = "interval_ms"
        private const val KEY_THRESHOLD = "warn_threshold"
        private const val KEY_SWAP = "show_swap"
        private const val KEY_SCALE = "window_scale"
        private const val KEY_OPACITY = "opacity"
        private const val KEY_BAR = "show_bar"
        private const val KEY_DEFAULT_EXPANDED = "default_expanded"
        private const val KEY_FIXED = "fixed_position"
        private const val KEY_PRESET = "position_preset"
        private const val KEY_POS_X = "pos_x"
        private const val KEY_POS_Y = "pos_y"
        private const val KEY_BOOT = "boot_start"
        private const val KEY_MONITOR_ENABLED = "monitor_enabled"
        private const val KEY_REDUNDANT_SELECTION = "redundant_selection"
        private const val KEY_REMEMBER_CLEAN = "remember_clean_selection"
        private const val KEY_CLEAN_INCLUDE_FG = "clean_include_fg"
        private const val KEY_CLEAN_INCLUDE_CRITICAL = "clean_include_critical"
        private const val KEY_CLEAN_INCLUDE_NOPKG = "clean_include_nopkg"
        private const val KEY_CLEAN_INCLUDE_SYSTEM = "clean_include_system"
        private const val KEY_CLEAN_MAX_ROWS = "clean_max_rows"
        private const val KEY_KEEP_PKG = "keepalive_pkg"
        private const val KEY_KEEP_LABEL = "keepalive_label"
        private const val KEY_KEEP_UNTIL = "keepalive_until"
        private const val KEY_KEEP_ORIG_BUCKET = "keepalive_orig_bucket"
        private const val KEY_KEEP_WAS_WHITELISTED = "keepalive_was_whitelisted"
        private const val KEY_KA_MINUTES = "keepalive_minutes"
        private const val KEY_KA_PER_APP = "keepalive_per_app"

        /** 全局默认保活时长：10 分钟（原 30 分钟）。 */
        const val DEFAULT_KA_MINUTES = 10

        const val DEFAULT_INTERVAL = 2000L
        const val DEFAULT_THRESHOLD = 85
        const val DEFAULT_SCALE = 100
        const val DEFAULT_OPACITY = 85
        const val DEFAULT_CLEAN_MAX_ROWS = 500

        const val PRESET_CUSTOM = 0
        const val PRESET_TOP_LEFT = 1
        const val PRESET_TOP_RIGHT = 2
        const val PRESET_BOTTOM_LEFT = 3
        const val PRESET_BOTTOM_RIGHT = 4
    }
}
