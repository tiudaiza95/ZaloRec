package com.zalorec.android.util

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.zalorec.android.data.AppSettings
import com.zalorec.android.service.CallRecordingService
import com.zalorec.android.service.DiagnosticLog
import com.zalorec.android.service.LogEvent
import com.zalorec.android.service.RecordingSessionController
import com.zalorec.android.service.VoipAudioMonitor
import com.zalorec.android.service.ZaloCallAccessibilityService

object PermissionHelper {

    fun hasMicPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isAccessibilityEnabled(context: Context): Boolean =
        ZaloCallAccessibilityService.isServiceConnected || isServiceListed(context) == true

    // Do not substitute the last connection callback for the actual system setting.
    // unflattenFromString handles both package/.service.Name and package/package.service.Name.
    fun isServiceListed(context: Context): Boolean? = runCatching {
        val expected = ComponentName(context, ZaloCallAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        enabled.split(':').any { ComponentName.unflattenFromString(it) == expected }
    }.getOrNull()

    fun pauseMode(context: Context): PauseMode {
        val settings = AppSettings(context)
        return PausePolicy.resolve(
            paused = settings.bankSafePaused,
            listed = isServiceListed(context),
            connected = ZaloCallAccessibilityService.isServiceConnected,
            busy = CallRecordingService.isServiceRunning || RecordingSessionController.hasCaptureResources() ||
                VoipAudioMonitor.isAttached() || PauseSync.pauseSaveFailed ||
                (settings.bankSafePaused && CallRecordingService.hasRecorderNotifications(context)),
            hasMic = hasMicPermission(context),
            auto = settings.autoRecordZalo,
            waiting = PauseSync.waiting
        )
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun buildAccessibilitySettingsIntent(context: Context): Intent {
        val component = ComponentName(context, ZaloCallAccessibilityService::class.java).flattenToString()
        val args = Bundle().apply {
            putString(":settings:fragment_args_key", component)
        }
        return Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(":settings:fragment_args_key", component)
            putExtra(":settings:show_fragment_args", args)
        }
    }

    fun openAccessibilitySettings(context: Context) {
        val target = buildAccessibilitySettingsIntent(context)
        runCatching { context.startActivity(target) }.onFailure {
            val fallback = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }.onFailure {
                android.widget.Toast.makeText(context, "Hãy mở Cài đặt và chọn ZaloRec.", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun pauseForBanking(context: Context) {
        val app = context.applicationContext
        // All entry points run on the main looper. Latch before saving, so no callback,
        // pending start or teardown can reopen the mic or promote standby.
        val persisted = AppSettings(app).beginBankPause()
        PauseSync.beginShutdown(persisted)
        DiagnosticLog.init(app.filesDir)
        DiagnosticLog.event(LogEvent.bankPause)
        RecordingSessionController.setOnTickCallback(null)
        runCatching { RecordingSessionController.stopAndSave() }.onFailure {
            DiagnosticLog.event(LogEvent.saveErr)
            RecordingSessionController.postErrorNotice("Không thể xác nhận đã lưu bản ghi.")
        }
        RecordingSessionController.releaseWakeLockSafely()
        ZaloCallAccessibilityService.disableForBanking()
        CallRecordingService.shutdownForBanking(app)
        VoipAudioMonitor.detachAll(app)
        if (!persisted) {
            android.widget.Toast.makeText(app, "Không lưu được chế độ tạm tắt. Hãy kiểm tra bộ nhớ.",
                android.widget.Toast.LENGTH_LONG).show()
        }
        PauseSync.changed(app)
    }

    fun resumeFromBanking(context: Context) {
        val settings = AppSettings(context)
        when (pauseMode(context)) {
            PauseMode.OFF -> settings.confirmDisabled()
            PauseMode.SETUP -> settings.autoRecordZalo = true
            else -> return
        }
        // Only an actual enable in system Settings can end the pause.
        openAccessibilitySettings(context)
    }

    fun openAppDetailsSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            android.widget.Toast.makeText(context, "Hãy mở Cài đặt và chọn ZaloRec.", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    fun openBatterySettings(context: Context) {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { openAppDetailsSettings(context) }
    }

    fun isZaloInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo("com.zing.zalo", 0)
            true
        } catch (_: Exception) {
            false
        }
    }
}
