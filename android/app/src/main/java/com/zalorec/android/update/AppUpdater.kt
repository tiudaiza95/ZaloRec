package com.zalorec.android.update

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Safe in-app OTA updater inspired by TienLenCute's InAppUpdater.cs:
 * validates manifest origin/trusted GitHub host, streams APK downloads with progress,
 * verifies exact SHA-256 checksums, and reuses already-verified APKs across permission grants.
 */
object AppUpdater {

    private val TRUSTED_PUBLIC_HOSTS = setOf(
        "github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    private val SHA256 = Regex("[0-9a-fA-F]{64}")
    private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

    fun parseReleaseJson(jsonText: String): AppReleaseInfo? {
        return try {
            val obj = JSONObject(jsonText)
            val version = obj.optString("version").trim()
            val code = obj.optInt("version_code", 0)
            val apkUrl = obj.optString("apk_url").trim()
            val sha = obj.optString("apk_sha256").trim()
            val notes = obj.optString("notes").trim()
            val force = obj.optBoolean("force_update", false)
            if (version.isEmpty() || code <= 0 || apkUrl.isEmpty() || !SHA256.matches(sha)) null
            else AppReleaseInfo(version, code, apkUrl, sha, notes, force)
        } catch (_: Exception) {
            null
        }
    }

    fun isNewerVersion(remoteCode: Int, currentCode: Int): Boolean = remoteCode > currentCode

    fun resolveAndValidateApkUrl(manifestUrl: String, rawApkUrl: String): String? {
        val mUri = runCatching { URI(manifestUrl.trim()) }.getOrNull() ?: return null
        val resolved = runCatching { mUri.resolve(rawApkUrl.trim()) }.getOrNull() ?: return null
        if (!isAllowedDownloadUri(mUri, resolved)) return null
        return resolved.toASCIIString()
    }

    fun resolveAndValidateRedirectHop(
        manifestUrl: String,
        currentUrl: String,
        locationHeader: String
    ): String? {
        val cleanLoc = locationHeader.trim()
        if (cleanLoc.isEmpty()) return null
        val mUri = runCatching { URI(manifestUrl.trim()) }.getOrNull() ?: return null
        val cUri = runCatching { URI(currentUrl.trim()) }.getOrNull() ?: return null
        val nextUri = runCatching { cUri.resolve(cleanLoc) }.getOrNull() ?: return null
        if (!isAllowedDownloadUri(mUri, nextUri)) return null
        return nextUri.toASCIIString()
    }

    internal fun isAllowedDownloadUri(manifestUri: URI, candidateUri: URI): Boolean {
        val scheme = candidateUri.scheme?.lowercase(Locale.ROOT) ?: return false
        val host = candidateUri.host?.lowercase(Locale.ROOT) ?: return false

        if (candidateUri.userInfo != null || candidateUri.fragment != null) return false
        val isPrivateLan = isPrivateLanHost(host)
        if (scheme == "http" && !isPrivateLan) return false
        if (scheme != "https" && scheme != "http") return false

        val manifestHost = manifestUri.host?.lowercase(Locale.ROOT).orEmpty()
        val sameAuthority = host == manifestHost && candidateUri.port == manifestUri.port && scheme == manifestUri.scheme
        val trustedGitHub = scheme == "https" && host in TRUSTED_PUBLIC_HOSTS && candidateUri.port in setOf(-1, 443)
        return sameAuthority || trustedGitHub
    }

    private fun isPrivateLanHost(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1") return true
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val addr = runCatching { Inet4Address.getByName(host) }.getOrNull()
            return addr?.isSiteLocalAddress == true || addr?.isLoopbackAddress == true
        }
        return false
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        BufferedInputStream(file.inputStream()).use { inp ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = inp.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun isValidSha256(file: File, expectedHex: String?): Boolean {
        val clean = expectedHex?.trim().orEmpty()
        if (clean.length != 64 || !file.isFile || file.length() == 0L) return false
        val actual = runCatching { computeSha256(file) }.getOrNull() ?: return false
        return actual.equals(clean, ignoreCase = true)
    }

    fun cleanupStaleUpdates(context: Context): Int {
        val updatesDir = File(context.applicationContext.filesDir, "updates")
        return cleanupStaleUpdates(updatesDir)
    }

    @Synchronized
    fun cleanupStaleUpdates(
        updatesDir: File,
        keepFile: File? = null,
        validKeepSha256: String? = null
    ): Int {
        if (!updatesDir.isDirectory) return 0
        val keepPath = if (keepFile != null && validKeepSha256 != null && isValidSha256(keepFile, validKeepSha256)) {
            keepFile.absolutePath
        } else {
            null
        }
        var deleted = 0
        updatesDir.listFiles()?.forEach { f ->
            if (!f.isFile) return@forEach
            val lower = f.name.lowercase(Locale.ROOT)
            val isStaleTemp = lower.endsWith(".part") || lower.endsWith(".tmp")
            val isObsoleteApk = lower.endsWith(".apk") && f.absolutePath != keepPath
            if (isStaleTemp || isObsoleteApk) {
                if (runCatching { f.delete() }.getOrDefault(false)) {
                    deleted++
                }
            }
        }
        return deleted
    }

    fun checkForUpdate(
        manifestUrl: String,
        currentVersionCode: Int,
        currentVersionName: String
    ): UpdateCheckResult {
        val cleanManifest = manifestUrl.trim()
        val mUri = runCatching { URI(cleanManifest) }.getOrNull()
            ?: return UpdateCheckResult.Error("Địa chỉ kiểm tra cập nhật không hợp lệ.")
        if (mUri.scheme?.lowercase(Locale.ROOT) != "https" && !isPrivateLanHost(mUri.host.orEmpty())) {
            return UpdateCheckResult.Error("Địa chỉ cập nhật phải dùng HTTPS bảo mật.")
        }

        var currentUrl = cleanManifest
        var redirects = 0
        var activeConn: HttpURLConnection? = null
        return try {
            while (true) {
                val curUri = runCatching { URI(currentUrl) }.getOrNull()
                    ?: return UpdateCheckResult.Error("Địa chỉ cập nhật không hợp lệ.")
                if (!isAllowedDownloadUri(mUri, curUri)) {
                    return UpdateCheckResult.Error("Chuyển hướng kiểm tra cập nhật không tin cậy.")
                }
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    connectTimeout = 12_000
                    readTimeout = 15_000
                    useCaches = false
                    setRequestProperty("Cache-Control", "no-store")
                }
                activeConn = conn
                val code = conn.responseCode
                if (code in REDIRECT_STATUS_CODES) {
                    val loc = conn.getHeaderField("Location").orEmpty()
                    conn.disconnect()
                    activeConn = null
                    if (redirects >= 5) {
                        return UpdateCheckResult.Error("Chuyển hướng cập nhật vượt quá giới hạn.")
                    }
                    val nextUrl = resolveAndValidateRedirectHop(cleanManifest, currentUrl, loc)
                        ?: return UpdateCheckResult.Error("Chuyển hướng kiểm tra cập nhật tới nguồn không tin cậy.")
                    currentUrl = nextUrl
                    redirects++
                    continue
                }
                break
            }

            val conn = activeConn!!
            val code = conn.responseCode
            if (code !in 200..299) {
                return UpdateCheckResult.Error("Không kiểm tra được bản mới (HTTP $code).")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(4096)
                buildString {
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        require(length + count <= 128 * 1024)
                        append(buffer, 0, count)
                    }
                }
            }
            val release = parseReleaseJson(body)
                ?: return UpdateCheckResult.Error("Dữ liệu phiên bản không hợp lệ.")
            if (!isNewerVersion(release.versionCode, currentVersionCode)) {
                return UpdateCheckResult.UpToDate(currentVersionName)
            }
            val resolvedUrl = resolveAndValidateApkUrl(cleanManifest, release.apkUrl)
                ?: return UpdateCheckResult.Error("Liên kết tải APK không thuộc nguồn tin cậy.")
            UpdateCheckResult.UpdateAvailable(release, resolvedUrl)
        } catch (_: Exception) {
            UpdateCheckResult.Error("Chưa kết nối được máy chủ cập nhật. Hãy kiểm tra Wi-Fi/4G.")
        } finally {
            activeConn?.disconnect()
        }
    }

    @Synchronized
    fun downloadVerifiedApk(
        context: Context,
        manifestUrl: String,
        apkUrl: String,
        expectedSha256: String,
        onProgress: (Int) -> Unit
    ): Result<File> {
        if (!SHA256.matches(expectedSha256)) return Result.failure(IllegalArgumentException("Mã kiểm tra APK không hợp lệ."))
        val updatesDir = File(context.applicationContext.filesDir, "updates").apply { mkdirs() }
        val targetFile = File(updatesDir, "zalorec-update.apk")
        val partFile = File(updatesDir, "zalorec-update.apk.part")

        cleanupStaleUpdates(updatesDir, keepFile = targetFile, validKeepSha256 = expectedSha256)

        if (isValidSha256(targetFile, expectedSha256)) {
            onProgress(100)
            return Result.success(targetFile)
        }

        val originUri = runCatching { URI(manifestUrl.trim()) }.getOrNull()
            ?: return Result.failure(IllegalArgumentException("Origin không hợp lệ."))

        var currentUrl = apkUrl
        var redirects = 0
        var activeConn: HttpURLConnection? = null

        return try {
            while (true) {
                val curUri = URI(currentUrl)
                if (!isAllowedDownloadUri(originUri, curUri)) {
                    return Result.failure(SecurityException("Chuyển hướng tải APK tới nguồn không tin cậy."))
                }
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 60_000
                }
                activeConn = conn
                val code = conn.responseCode
                if (code in REDIRECT_STATUS_CODES) {
                    val loc = conn.getHeaderField("Location").orEmpty()
                    conn.disconnect()
                    activeConn = null
                    if (loc.isBlank() || redirects >= 5) {
                        return Result.failure(RuntimeException("Chuyển hướng tải file không hợp lệ."))
                    }
                    currentUrl = resolveAndValidateRedirectHop(manifestUrl, currentUrl, loc)
                        ?: return Result.failure(SecurityException("Chuyển hướng tải APK tới nguồn không tin cậy."))
                    redirects++
                    continue
                }
                break
            }

            val conn = activeConn!!
            if (conn.responseCode !in 200..299) {
                return Result.failure(RuntimeException("Tải bản cập nhật thất bại (HTTP ${conn.responseCode})."))
            }

            val totalBytes = conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1

            if (partFile.exists()) partFile.delete()
            BufferedInputStream(conn.inputStream).use { inp ->
                FileOutputStream(partFile).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = inp.read(buf)
                        if (read <= 0) break
                        require(downloaded + read <= 64L * 1024 * 1024) { "Gói cập nhật quá lớn." }
                        out.write(buf, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }

            if (!isValidSha256(partFile, expectedSha256)) {
                runCatching { partFile.delete() }
                runCatching { targetFile.delete() }
                return Result.failure(SecurityException("Gói cập nhật không khớp mã kiểm tra SHA-256. Chưa cài đặt."))
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
            onProgress(100)
            Result.success(targetFile)
        } catch (e: Exception) {
            runCatching { partFile.delete() }
            Result.failure(e)
        } finally {
            activeConn?.disconnect()
        }
    }
}
