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
import com.zalorec.android.service.ZaloCallAccessibilityService
import com.zalorec.android.service.ZaloRecTileService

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

    fun isAccessibilityEnabled(context: Context): Boolean {
        if (ZaloCallAccessibilityService.isServiceConnected) return true
        val expected = ComponentName(context, ZaloCallAccessibilityService::class.java).flattenToString()
        val shortName = "${context.packageName}/.${ZaloCallAccessibilityService::class.java.simpleName}"
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any { entry ->
            entry.equals(expected, ignoreCase = true) || entry.equals(shortName, ignoreCase = true)
        }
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
        val appCtx = context.applicationContext
        AppSettings(appCtx).bankSafePaused = true
        if (RecordingSessionController.isRecordingNow()) {
            CallRecordingService.stopActiveRecording(appCtx)
        }
        CallRecordingService.stopStandby(appCtx)
        ZaloCallAccessibilityService.disableForBanking()
        ZaloRecTileService.requestRefresh(appCtx)
    }

    fun resumeFromBanking(context: Context) {
        val appCtx = context.applicationContext
        val settings = AppSettings(appCtx)
        settings.bankSafePaused = false
        settings.autoRecordZalo = true
        DiagnosticLog.event(LogEvent.bankResume)
        ZaloRecTileService.requestRefresh(appCtx)
        if (!isAccessibilityEnabled(appCtx)) {
            openAccessibilitySettings(appCtx)
        }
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
