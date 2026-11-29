# ============================================================================
# TradeOS AI — Reproducible Tablet APK Builder
# Builds Debug & Release APKs and stages the installable APK in dist/
# ============================================================================
$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

Set-Location (Join-Path $repoRoot "android")
.\gradlew.bat assembleDebug assembleRelease

$distDir = Join-Path $repoRoot "dist"
New-Item -ItemType Directory -Force -Path $distDir | Out-Null

$relApk = Join-Path $repoRoot "android\app\build\outputs\apk\release\app-release.apk"
$dbgApk = Join-Path $repoRoot "android\app\build\outputs\apk\debug\app-debug.apk"

if (Test-Path $relApk) {
    Copy-Item $relApk (Join-Path $distDir "TradeOS-AI-v1.0.0-tablet.apk") -Force
    Write-Host "Staged Release Tablet APK -> dist\TradeOS-AI-v1.0.0-tablet.apk" -ForegroundColor Green
} elseif (Test-Path $dbgApk) {
    Copy-Item $dbgApk (Join-Path $distDir "TradeOS-AI-v1.0.0-tablet.apk") -Force
    Write-Host "Staged Debug Tablet APK -> dist\TradeOS-AI-v1.0.0-tablet.apk" -ForegroundColor Green
}
