package com.zalorec.android.update

data class AppReleaseInfo(
    val version: String,
    val versionCode: Int,
    val apkUrl: String,
    val apkSha256: String,
    val notes: String,
    val forceUpdate: Boolean
)

sealed class UpdateCheckResult {
    data class UpToDate(val currentVersion: String) : UpdateCheckResult()
    data class UpdateAvailable(val release: AppReleaseInfo, val resolvedApkUrl: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}
