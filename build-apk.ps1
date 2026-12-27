# 1-Click Local Build Script for Windows 10 (Pixel 9 arm64-v8a APK)
# Requires: JDK 17 + Android SDK (API 35) + Gradle (or Android Studio)

$ErrorActionPreference = "Stop"

if (Get-Command gradle -ErrorAction SilentlyContinue) {
    gradle assembleRelease --no-daemon
} elseif (Test-Path ".\gradlew.bat") {
    .\gradlew.bat assembleRelease --no-daemon
} else {
    Write-Host "Gradle not found in PATH. Open this folder in Android Studio -> Build -> Build APK(s)," -ForegroundColor Yellow
    Write-Host "OR push this folder to a private GitHub repo to auto-build via GitHub Actions!" -ForegroundColor Cyan
    exit 1
}

$apk = "app\build\outputs\apk\release\app-release.apk"
if (Test-Path $apk) {
    Write-Host "`nSUCCESS! Pixel 9 APK built at: $apk" -ForegroundColor Green
    Write-Host "Install via ADB: adb install -r $apk" -ForegroundColor Cyan
}
