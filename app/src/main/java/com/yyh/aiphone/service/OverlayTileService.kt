package com.yyh.aiphone.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.yyh.aiphone.MainActivity

/**
 * Quick Settings tile that loads/removes the floating ball on demand.
 *
 * TileService is bound by the system only while the Quick Settings panel is open, so this adds no
 * background process, notification, foreground service or polling to the idle state.
 */
class OverlayTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val service = TriggerAccessibilityService.current()
        if (service == null || !service.isConnected) {
            Toast.makeText(this, "请先开启 AI Phone 无障碍服务", Toast.LENGTH_SHORT).show()
            openMainActivity()
            refreshTile()
            return
        }

        if (service.isOverlayVisible) {
            service.hideOverlay()
        } else if (!service.activateOverlay()) {
            Toast.makeText(this, "悬浮球已在设置中关闭", Toast.LENGTH_SHORT).show()
            openMainActivity()
        }
        refreshTile()
    }

    private fun refreshTile() {
        val visible = TriggerAccessibilityService.current()?.isOverlayVisible == true
        qsTile?.apply {
            label = "AI 悬浮球"
            state = if (visible) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
