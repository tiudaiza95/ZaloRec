package com.zalorec.android.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * Direct port of TienLenCute's `UpdateInstaller.java`:
 * handles Android 8+ "Install unknown apps" permission prompt cleanly and
 * launches the system APK installer via FileProvider URI.
 */
object UpdateInstaller {

    internal fun isInstallableFile(file: File): Boolean =
        file.isFile && file.extension.equals("apk", ignoreCase = true) && file.length() > 0

    fun canInstallPackages(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    fun openUnknownSourcesSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(intent)
        }
    }

    /**
     * Returns `true` if system package installer was launched;
     * returns `false` if user must first grant "Install unknown apps" in Settings (Settings screen opened).
     */
    fun launchApkInstall(activity: Activity, apkFile: File): Boolean {
        require(isInstallableFile(apkFile)) { "Không tìm thấy gói cập nhật." }
        if (!canInstallPackages(activity)) {
            openUnknownSourcesSettings(activity)
            return false
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
        return true
    }
}
