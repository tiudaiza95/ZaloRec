# Automated Release Build & DPAPI Keystore Signer for ZaloRec Android
# Mirrors TienLenCute's AndroidBuildPipeline.cs signing & OTA manifest workflow.
$ErrorActionPreference = 'Stop'

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$dataDir = 'C:\Users\Admin\AppData\Local\Programs\ZaloRec\Data'
$distDir = 'C:\Users\Admin\AppData\Local\Programs\ZaloRec'

$env:JAVA_HOME = 'C:\Program Files\Unity\Hub\Editor\6000.6.8f1\Editor\Data\PlaybackEngines\AndroidPlayer\OpenJDK'
$env:ANDROID_HOME = 'C:\Program Files\Unity\Hub\Editor\6000.6.8f1\Editor\Data\PlaybackEngines\AndroidPlayer\SDK'

$gradleLauncher = 'C:\Program Files\Unity\Hub\Editor\6000.6.8f1\Editor\Data\PlaybackEngines\AndroidPlayer\Tools\gradle\lib\gradle-launcher-9.3.1.jar'
$keytool = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
$zipalign = Join-Path $env:ANDROID_HOME 'build-tools\36.0.0\zipalign.exe'
$apksigner = Join-Path $env:ANDROID_HOME 'build-tools\36.0.0\apksigner.bat'

if (-not (Test-Path $dataDir)) {
    New-Item -ItemType Directory -Path $dataDir -Force | Out-Null
}

# 1. Resolve or generate Windows DPAPI-protected PKCS12 RSA-3072 release keystore
$keystorePath = Join-Path $dataDir 'ZaloRec_Release.keystore'
$dpapiPath = "$keystorePath.dpapi"

if (Test-Path $dpapiPath) {
    $encText = [System.IO.File]::ReadAllText($dpapiPath).Trim()
    $secPass = ConvertTo-SecureString $encText
    $password = (New-Object System.Net.NetworkCredential('', $secPass)).Password
} else {
    if (Test-Path $keystorePath) {
        throw "Missing DPAPI credential file: $dpapiPath"
    }
    $password = ([guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N'))
    $secPass = ConvertTo-SecureString $password -AsPlainText -Force
    $encText = ConvertFrom-SecureString $secPass
    [System.IO.File]::WriteAllText($dpapiPath, $encText, [System.Text.Encoding]::ASCII)

    $env:ZALOREC_SIGN_PASS = $password
    & $keytool -genkeypair `
        -alias zalorec `
        -keyalg RSA `
        -keysize 3072 `
        -validity 18250 `
        -storetype PKCS12 `
        -dname 'CN=ZaloRec Android, OU=Personal, O=ZaloRec, L=HCM, ST=HCM, C=VN' `
        -keystore $keystorePath `
        -storepass:env ZALOREC_SIGN_PASS `
        -keypass:env ZALOREC_SIGN_PASS
    Remove-Item Env:\ZALOREC_SIGN_PASS -ErrorAction SilentlyContinue
    if ($LASTEXITCODE -ne 0) { throw "keytool failed with exit code $LASTEXITCODE" }
}

# 2. Read versionName & versionCode from app/build.gradle
$gradleText = Get-Content (Join-Path $scriptDir 'app\build.gradle') -Raw
$versionName = [regex]::Match($gradleText, "versionName\s+'([^']+)'").Groups[1].Value
$versionCode = [int][regex]::Match($gradleText, "versionCode\s+(\d+)").Groups[1].Value
if ([string]::IsNullOrWhiteSpace($versionName) -or $versionCode -le 0) {
    throw 'Could not parse versionName / versionCode from app/build.gradle'
}

# 3. Run Android JVM unit tests and build Release APK
Push-Location $scriptDir
try {
    $env:ORG_GRADLE_PROJECT_zalorecStorePass = $password
    $env:ORG_GRADLE_PROJECT_zalorecKeyPass = $password
    & "$env:JAVA_HOME\bin\java.exe" -Xmx2048m `
        -classpath $gradleLauncher `
        org.gradle.launcher.GradleMain `
        :app:test :app:assembleRelease `
        "-PzalorecStoreFile=$keystorePath" `
        '-PzalorecKeyAlias=zalorec' `
        --no-daemon --console=plain
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed with exit code $LASTEXITCODE" }
} finally {
    Remove-Item Env:\ORG_GRADLE_PROJECT_zalorecStorePass, Env:\ORG_GRADLE_PROJECT_zalorecKeyPass -ErrorAction SilentlyContinue
    Pop-Location
}

# 4. Align + explicitly sign v1/v2/v3 + verify final distributable APKs
$builtApk = Join-Path $scriptDir 'app\build\outputs\apk\release\app-release.apk'
if (-not (Test-Path $builtApk)) {
    $builtApk = Join-Path $scriptDir 'app\build\outputs\apk\release\app-release-unsigned.apk'
}
$alignedTemp = Join-Path $env:TEMP 'zalorec-aligned.apk'
$versionedApk = Join-Path $distDir "ZaloRec-Android-$versionName.apk"
$stableApk = Join-Path $distDir 'ZaloRec-Android.apk'

& $zipalign -f -p 4 $builtApk $alignedTemp
if ($LASTEXITCODE -ne 0) { throw "zipalign failed with exit code $LASTEXITCODE" }

$env:ZALOREC_SIGN_PASS = $password
& $apksigner sign `
    --ks $keystorePath `
    --ks-key-alias zalorec `
    --ks-pass env:ZALOREC_SIGN_PASS `
    --key-pass env:ZALOREC_SIGN_PASS `
    --v1-signing-enabled true `
    --v2-signing-enabled true `
    --v3-signing-enabled true `
    --out $versionedApk `
    $alignedTemp
Remove-Item Env:\ZALOREC_SIGN_PASS -ErrorAction SilentlyContinue
Remove-Item $alignedTemp -Force -ErrorAction SilentlyContinue
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed with exit code $LASTEXITCODE" }

Write-Output '=== ZIPALIGN VERIFY ==='
& $zipalign -c -p 4 $versionedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign verify failed with exit code $LASTEXITCODE" }

Write-Output '=== APKSIGNER VERIFY ==='
$verified = & $apksigner verify --verbose --print-certs $versionedApk
$verified
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed with exit code $LASTEXITCODE" }

if (-not ($verified -match 'Verified using v2 scheme .*: true') -or
    -not ($verified -match 'Verified using v3 scheme .*: true')) {
    throw "The APK must have valid v2 and v3 signatures."
}
if (Test-Path -LiteralPath $stableApk) {
    $old = & $apksigner verify --print-certs $stableApk
    $digest = '^Signer #1 certificate SHA-256 digest: '
    $oldDigest = $old -match $digest
    $newDigest = $verified -match $digest
    if ($LASTEXITCODE -ne 0 -or !$oldDigest -or !$newDigest -or "$oldDigest" -ne "$newDigest") {
        throw "Release certificate mismatch. Keeping the previous stable APK."
    }
}
Copy-Item -LiteralPath $versionedApk -Destination $stableApk -Force

# 5. Update android/version.json for OTA checks
$sha256 = (Get-FileHash $versionedApk -Algorithm SHA256).Hash.ToLowerInvariant()
$versionObj = [ordered]@{
    version      = $versionName
    version_code = $versionCode
    apk_url      = "https://github.com/tiudaiza95/ZaloRec/releases/download/android-v$versionName/ZaloRec-Android-$versionName.apk"
    apk_sha256   = $sha256
    notes        = "ZaloRec v$versionName. Tạm tắt từ màn hình chính, ô nhanh hoặc widget trước khi dùng Ngân hàng, VNeID, MoMo. Giữ cả bản ghi ngắn khi tạm tắt. Chỉ báo đã tắt sau khi kiểm tra. Cải thiện xử lý loa ngoài và micro bị tắt tiếng."
    force_update = $false
}
$jsonOut = ($versionObj | ConvertTo-Json -Depth 4).Replace("`r`n", "`n")
[System.IO.File]::WriteAllText((Join-Path $scriptDir 'version.json'), "$jsonOut`n", [System.Text.UTF8Encoding]::new($false))

$info = Get-Item $versionedApk
Write-Output '=== BUILD COMPLETE ==='
Write-Output ("Version: $versionName ($versionCode)")
Write-Output ("Versioned APK: $($info.FullName) ($([math]::Round($info.Length / 1MB, 2)) MB / $($info.Length) bytes)")
Write-Output ("Stable APK: $stableApk")
Write-Output ("SHA256: $sha256")
