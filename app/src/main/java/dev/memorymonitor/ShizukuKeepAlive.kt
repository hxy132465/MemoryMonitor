package dev.memorymonitor

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.util.Log
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Method

/**
 * Keeps our process at "foreground" importance through Shizuku's elevated
 * Activity Manager binder, so the overlay survives without a foreground-service
 * notification.
 *
 * Modern Android exposes IActivityManager.setProcessForeground(IBinder,int,boolean)
 * or its newer name setProcessImportant(IBinder,int,boolean,String). Both are
 * invoked through a ShizukuBinderWrapper so the call is executed with shell/root
 * privileges instead of our (unprivileged) app uid.
 *
 * This is best-effort: if Shizuku is not installed / not authorized, promote()
 * simply returns false and the service keeps running with plain START_STICKY
 * semantics (a background service may be reclaimed by the system).
 */
object ShizukuKeepAlive {

    private const val TAG = "ShizukuKeepAlive"

    /** Stable binder token used by ActivityManager to identify our "foreground" claim. */
    private val token: IBinder = Binder()

    private var iam: Any? = null
    private var method: Method? = null
    private var resolved = false

    @Volatile
    var lastStatus: String = "未启用"
        private set

    val isActive: Boolean get() = method != null && iam != null

    /**
     * Raise our own process to foreground priority. Safe to call repeatedly;
     * resolution is cached and the binder call is cheap.
     * @return true when a Shizuku-backed priority call was made successfully.
     */
    fun promote(): Boolean {
        if (!ShellExec.isAuthorized()) {
            lastStatus = "Shizuku 未授权（普通后台服务）"
            return false
        }
        return try {
            ensureResolved()
            val m = method ?: throw IllegalStateException("未找到进程优先级接口")
            val target = iam ?: throw IllegalStateException("ActivityManager 不可用")
            val pid = android.os.Process.myPid()
            val args: Array<Any?> = when (m.parameterTypes.size) {
                3 -> arrayOf(token, pid, true)
                4 -> arrayOf(token, pid, true, "memory-monitor-keepalive")
                else -> arrayOf(token, pid, true)
            }
            m.invoke(target, *args)
            lastStatus = "Shizuku 保活生效（进程优先级已提升，无通知）"
            true
        } catch (t: Throwable) {
            Log.w(TAG, "promote failed: ${t.message}")
            reset()
            lastStatus = "Shizuku 保活调用失败：${t.message ?: t.javaClass.simpleName}"
            false
        }
    }

    /** Drop the foreground claim when the user stops the overlay. */
    fun demote() {
        try {
            val m = method
            val target = iam
            if (m != null && target != null) {
                val pid = android.os.Process.myPid()
                val args: Array<Any?> = when (m.parameterTypes.size) {
                    3 -> arrayOf(token, pid, false)
                    4 -> arrayOf(token, pid, false, "memory-monitor-stop")
                    else -> arrayOf(token, pid, false)
                }
                m.invoke(target, *args)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "demote failed: ${t.message}")
        }
        reset()
        lastStatus = "未启用"
    }

    private fun ensureResolved() {
        if (resolved) return
        resolved = true

        val raw: IBinder = SystemServiceHelper.getSystemService(Context.ACTIVITY_SERVICE)
            ?: throw IllegalStateException("无法获取 ActivityManager binder")
        val wrapped = ShizukuBinderWrapper(raw)

        val stubClass = Class.forName("android.app.IActivityManager\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        val manager = asInterface.invoke(null, wrapped) as Any
        iam = manager

        // Prefer the current name; fall back to the legacy name on older ROMs.
        method = findMethod(manager, "setProcessImportant")
            ?: findMethod(manager, "setProcessForeground")
            ?: throw IllegalStateException("设备上没有可用的进程优先级接口")
    }

    private fun findMethod(target: Any, name: String): Method? =
        target.javaClass.methods.firstOrNull {
            it.name == name && (it.parameterTypes.size == 3 || it.parameterTypes.size == 4)
        }

    private fun reset() {
        resolved = false
        iam = null
        method = null
    }
}
