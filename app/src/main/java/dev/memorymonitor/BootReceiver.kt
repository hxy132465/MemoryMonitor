package dev.memorymonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

/** Starts the monitor after boot if the user enabled auto-start and has overlay permission. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = Prefs(context)
        if (!prefs.bootStart) return
        if (!Settings.canDrawOverlays(context)) return
        try {
            MonitorService.start(context)
        } catch (_: Exception) {
        }
    }
}
