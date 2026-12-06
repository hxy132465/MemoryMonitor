package dev.memorymonitor

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/**
 * Quick Settings tile：点击打开「进程与清理」的清理标签，勾选/是否记住/内存细分都在页面内完成。
 * Low footprint: 本服务不在磁贴里跑清理，只有用户点击时才启动页面。
 */
class CleanTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile("内存清理", Tile.STATE_ACTIVE)
    }

    override fun onClick() {
        super.onClick()
        val intent = ProcessListActivity.intentFor(this, ProcessListActivity.TAB_CLEAN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            // 从 QS 面板启动 Activity 需要 unlock，API 28+ 用 startActivityAndCollapse
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startActivityAndCollapse(intent)
            } else {
                @Suppress("DEPRECATION")
                startActivity(intent)
            }
        } catch (_: Exception) {
            showMsg("无法打开清理页，请先解锁屏幕")
        }
    }

    private fun updateTile(label: String, state: Int) {
        try {
            qsTile?.let {
                it.state = state
                it.label = label
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) it.subtitle = "内存检测器"
                it.updateTile()
            }
        } catch (_: Throwable) {
        }
    }

    private fun runOnUi(action: () -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post(action)
    }

    private fun showMsg(text: String) {
        runOnUi {
            try {
                Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
        }
    }
}
