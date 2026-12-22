package com.zalorec.android.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.zalorec.android.data.AppSettings
import com.zalorec.android.util.PermissionHelper

/**
 * Quick Settings tile for one-tap disabling before opening Banking/VNeID apps
 * and one-tap jump back to Accessibility Settings when ready to record Zalo again.
 */
class ZaloRecTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        val active = ZaloCallAccessibilityService.isServiceConnected || PermissionHelper.isAccessibilityEnabled(this)
        if (active) {
            PermissionHelper.pauseForBanking(this)
            applyTile(false)
            Toast.makeText(
                applicationContext,
                "Đã tắt ZaloRec — An toàn dùng Ngân hàng & VNeID",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            val settings = AppSettings(this)
            settings.bankSafePaused = false
            settings.autoRecordZalo = true
            DiagnosticLog.event(LogEvent.bankResume)
            val intent = PermissionHelper.buildAccessibilitySettingsIntent(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    31,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }

    private fun syncTileState() {
        val active = ZaloCallAccessibilityService.isServiceConnected || PermissionHelper.isAccessibilityEnabled(this)
        applyTile(active)
    }

    private fun applyTile(active: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Ghi âm Zalo"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) "Đang bật" else "Tắt (An toàn Bank)"
        }
        tile.updateTile()
    }

    companion object {
        fun requestRefresh(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                requestListeningState(appCtx, ComponentName(appCtx, ZaloRecTileService::class.java))
            }
        }
    }
}
