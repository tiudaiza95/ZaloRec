package com.zalorec.android.ui

import android.app.Activity
import android.os.Bundle
import com.zalorec.android.util.PauseAction
import com.zalorec.android.util.PauseSync
import com.zalorec.android.util.PermissionHelper

/** Direct activity PendingIntent for the tile and widget. Never grant a permission here. */
class ResumeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = PermissionHelper.pauseMode(this).action
        if (intent.action == action.name) {
            when (action) {
                PauseAction.RESUME -> PermissionHelper.resumeFromBanking(this)
                PauseAction.REVIEW -> PermissionHelper.openAccessibilitySettings(this)
                else -> Unit
            }
        }
        PauseSync.changed(this)
        finish()
    }
}
