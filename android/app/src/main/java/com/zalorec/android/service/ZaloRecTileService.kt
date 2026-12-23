package com.zalorec.android.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import com.zalorec.android.ui.ResumeActivity
import com.zalorec.android.util.PauseAction
import com.zalorec.android.util.PauseMode
import com.zalorec.android.util.PausePolicy
import com.zalorec.android.util.PermissionHelper

class ZaloRecTileService : TileService() {
    private var displayedAction: PauseAction? = null

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        val requested = displayedAction ?: PermissionHelper.pauseMode(this).action
        val perform = Runnable {
            // Unlock can be cancelled or finish after another surface has changed mode.
            when (PausePolicy.actionAfterUnlock(requested, PermissionHelper.pauseMode(this))) {
                PauseAction.PAUSE -> PermissionHelper.pauseForBanking(this)
                PauseAction.RESUME, PauseAction.REVIEW -> openSettings(requested)
                PauseAction.WAIT -> Unit
            }
            syncTileState()
        }
        if (isLocked) unlockAndRun(perform) else perform.run()
    }

    private fun openSettings(action: PauseAction) {
        val target = Intent(this, ResumeActivity::class.java)
            .setAction(action.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            // AndroidX selects the PendingIntent overload on API 34+, Intent on 24–33.
            // The wrapper's final argument is isMutable. AndroidX supplies FLAG_IMMUTABLE.
            val launch = PendingIntentActivityWrapper(this, 31, target, PendingIntent.FLAG_UPDATE_CURRENT, false)
            TileServiceCompat.startActivityAndCollapse(this, launch)
        }.onFailure {
            Toast.makeText(this, "Hãy mở Cài đặt → Trợ năng → ZaloRec.", Toast.LENGTH_LONG).show()
        }
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        val mode = PermissionHelper.pauseMode(this)
        displayedAction = mode.action
        // Keep WAIT tappable for a refresh after process death. It cannot enable anything.
        tile.state = if (mode == PauseMode.ON) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "Ghi âm Zalo"
            else "ZaloRec · ${mode.tileLabel}"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = mode.tileLabel
        tile.contentDescription = "Ghi âm Zalo. ${mode.tileLabel}"
        tile.updateTile()
    }

    companion object {
        fun requestRefresh(context: Context) {
            val app = context.applicationContext
            runCatching {
                requestListeningState(app, ComponentName(app, ZaloRecTileService::class.java))
            }
        }
    }
}
