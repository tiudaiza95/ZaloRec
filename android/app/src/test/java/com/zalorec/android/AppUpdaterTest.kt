package com.zalorec.android

import com.zalorec.android.update.AppUpdater
import com.zalorec.android.update.UpdateInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppUpdaterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseReleaseJsonAndCompareVersionCodes() {
        val raw = """
            {
              "version": "1.2.0",
              "version_code": 10200,
              "apk_url": "/downloads/ZaloRec-Android-1.2.0.apk",
              "apk_sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
              "notes": "Cập nhật thử nghiệm",
              "force_update": true
            }
        """.trimIndent()

        val parsed = AppUpdater.parseReleaseJson(raw)
        assertNotNull(parsed)
        assertEquals("1.2.0", parsed!!.version)
        assertEquals(10200, parsed.versionCode)
        assertTrue(parsed.forceUpdate)
        assertTrue(AppUpdater.isNewerVersion(parsed.versionCode, 10100))
        assertFalse(AppUpdater.isNewerVersion(10100, 10100))
    }

    @Test
    fun resolveAndValidateApkUrlEnforcesSameOriginOrTrustedGitHub() {
        val githubManifest = "https://raw.githubusercontent.com/tiudaiza95/ZaloRec/main/android/version.json"
        assertEquals(
            "https://github.com/tiudaiza95/ZaloRec/releases/download/android-v1.1.0/ZaloRec-Android-1.1.0.apk",
            AppUpdater.resolveAndValidateApkUrl(
                githubManifest,
                "https://github.com/tiudaiza95/ZaloRec/releases/download/android-v1.1.0/ZaloRec-Android-1.1.0.apk"
            )
        )

        val lanManifest = "http://192.168.2.1:47779/api/version"
        assertEquals(
            "http://192.168.2.1:47779/downloads/ZaloRec.apk",
            AppUpdater.resolveAndValidateApkUrl(lanManifest, "/downloads/ZaloRec.apk")
        )

        // Reject untrusted public third-party host and plain HTTP public host
        assertNull(AppUpdater.resolveAndValidateApkUrl(githubManifest, "https://evil.example.com/fake.apk"))
        assertNull(AppUpdater.resolveAndValidateApkUrl(githubManifest, "http://github.com/tiudaiza95/ZaloRec/a.apk"))
    }

    @Test
    fun sha256ValidationMatchesExactDigestAndRejectsCorruptFile() {
        val file = tempFolder.newFile("sample.apk")
        file.writeBytes("zalorec-ota-payload".toByteArray())
        val expected = AppUpdater.computeSha256(file)

        assertTrue(AppUpdater.isValidSha256(file, expected))
        assertTrue(AppUpdater.isValidSha256(file, expected.uppercase()))
        assertFalse(AppUpdater.isValidSha256(file, "0".repeat(64)))
        assertFalse(AppUpdater.isValidSha256(file, "too-short"))
    }

    @Test
    fun redirectValidationAllowsGitHubReleaseHopsAndBlocksEvilOrWildcardRedirects() {
        val manifest = "https://raw.githubusercontent.com/tiudaiza95/ZaloRec/main/android/version.json"
        val releaseDownload = "https://github.com/tiudaiza95/ZaloRec/releases/download/android-v1.2.1/ZaloRec-Android-1.2.1.apk"

        assertEquals(
            "https://release-assets.githubusercontent.com/github-production-release-asset/12345.apk",
            AppUpdater.resolveAndValidateRedirectHop(
                manifest,
                releaseDownload,
                "https://release-assets.githubusercontent.com/github-production-release-asset/12345.apk"
            )
        )
        assertEquals(
            "https://objects.githubusercontent.com/github-production-release-asset/12345.apk?token=abc",
            AppUpdater.resolveAndValidateRedirectHop(
                manifest,
                "https://release-assets.githubusercontent.com/step1",
                "https://objects.githubusercontent.com/github-production-release-asset/12345.apk?token=abc"
            )
        )
        assertEquals(
            "http://192.168.1.50:8080/files/update.apk",
            AppUpdater.resolveAndValidateRedirectHop(
                "http://192.168.1.50:8080/version.json",
                "http://192.168.1.50:8080/version.json",
                "/files/update.apk"
            )
        )

        assertNull(AppUpdater.resolveAndValidateRedirectHop(manifest, releaseDownload, "https://evil.example.com/pwn.apk"))
        assertNull(AppUpdater.resolveAndValidateRedirectHop(manifest, releaseDownload, "https://github.com.evil.com/pwn.apk"))
        assertNull(AppUpdater.resolveAndValidateRedirectHop(manifest, releaseDownload, "https://random.githubusercontent.com/pwn.apk"))
        assertNull(AppUpdater.resolveAndValidateRedirectHop(manifest, releaseDownload, "http://objects.githubusercontent.com/downgrade.apk"))
    }

    @Test
    fun cleanupStaleUpdatesRemovesPartialsAndOldApksWhileKeepingValidTarget() {
        val updatesDir = tempFolder.newFolder("updates")
        val validApk = java.io.File(updatesDir, "zalorec-update.apk").apply {
            writeBytes("valid-zalorec-apk".toByteArray())
        }
        val validSha = AppUpdater.computeSha256(validApk)
        val stalePart = java.io.File(updatesDir, "zalorec-update.apk.part").apply { writeBytes(ByteArray(32)) }
        val oldApk = java.io.File(updatesDir, "old-1.1.0.apk").apply { writeBytes(ByteArray(64)) }

        val deletedKeep = AppUpdater.cleanupStaleUpdates(updatesDir, keepFile = validApk, validKeepSha256 = validSha)
        assertEquals(2, deletedKeep)
        assertTrue(validApk.exists())
        assertFalse(stalePart.exists())
        assertFalse(oldApk.exists())

        // Without valid SHA keep, even the leftover update APK is cleaned
        val deletedAll = AppUpdater.cleanupStaleUpdates(updatesDir)
        assertEquals(1, deletedAll)
        assertFalse(validApk.exists())
    }

    @Test
    fun rejectsMalformedChecksumsBeforeDownload() {
        val body = """{"version":"1.3.0","version_code":10300,"apk_url":"app.apk","apk_sha256":"BAD"}"""
        assertNull(AppUpdater.parseReleaseJson(body))
        assertNull(AppUpdater.parseReleaseJson(body.replace("BAD", "Z".repeat(64))))
        assertNotNull(AppUpdater.parseReleaseJson(body.replace("BAD", "a".repeat(64))))
    }

    @Test
    fun rejectsAmbiguousRedirectsAndNonstandardGithubPorts() {
        val origin = "https://raw.githubusercontent.com/tiudaiza95/ZaloRec/main/android/version.json"
        assertNull(AppUpdater.resolveAndValidateApkUrl(origin, "https://user@github.com/file.apk"))
        assertNull(AppUpdater.resolveAndValidateApkUrl(origin, "https://github.com:8443/file.apk"))
        assertNull(AppUpdater.resolveAndValidateApkUrl(origin, "https://github.com/file.apk#other"))
    }

    @Test
    fun installerRejectsMissingEmptyAndPartialDownloads() {
        val apk = tempFolder.newFile("update.apk")
        val partial = tempFolder.newFile("update.apk.part").apply { writeText("partial") }
        assertFalse(UpdateInstaller.isInstallableFile(partial))
        assertFalse(UpdateInstaller.isInstallableFile(apk))
        apk.writeText("ready")
        assertTrue(UpdateInstaller.isInstallableFile(apk))
        assertTrue(apk.delete())
        assertFalse(UpdateInstaller.isInstallableFile(apk))
    }
}
