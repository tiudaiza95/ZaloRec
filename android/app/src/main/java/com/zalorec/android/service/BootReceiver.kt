package com.zalorec.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zalorec.android.data.AppSettings
import com.zalorec.android.data.RecordingRepository
import com.zalorec.android.update.AppUpdater
import com.zalorec.android.util.PauseSync

/**
 * Handles BOOT_COMPLETED and MY_PACKAGE_REPLACED safely on Android 14–16 (API 34+):
 * intentionally avoids starting microphone/specialUse ForegroundServices from background boot;
 * ready state syncs automatically when ZaloCallAccessibilityService connects or app opens.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // Never start a detector or change the pause preference after boot or OTA.
            PauseSync.changed(context)
            val pending = goAsync()
            val app = context.applicationContext
            Thread {
                try {
                    runCatching { CallRecordingService.ensureNotificationChannels(app) }
                    runCatching {
                        val days = AppSettings(app).retentionDays
                        if (days > 0) RecordingRepository.defaultFor(app).cleanupExpired(days)
                    }
                    runCatching { AppUpdater.cleanupStaleUpdates(app) }
                } finally {
                    pending.finish()
                }
            }.start()
        }
    }
}
