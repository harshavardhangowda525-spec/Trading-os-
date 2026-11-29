# ============================================================================
# TradeOS AI — Target Android Tablet Hardware & Compatibility Inspector
# Inspects connected tablet OS/API level, CPU ABIs, RAM, storage, and display.
# ============================================================================
$ErrorActionPreference = "Continue"
$adb = if (Test-Path "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe") {
    "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
} else {
    "adb"
}

Write-Host "=== TradeOS AI Tablet Pre-Flight Inspector ===" -ForegroundColor Cyan
$devicesRaw = & $adb devices
Write-Host $devicesRaw

$attached = $devicesRaw | Select-String "\tdevice$"
if (-not $attached) {
    Write-Host "[BLOCKER / OFFLINE] No Android tablet is currently attached via USB/Wi-Fi ADB." -ForegroundColor Yellow
    Write-Host "TradeOS AI is configured with universal pure-JVM/Kotlin bytecode targeting minSdk=27 (Android 8.1 Oreo) through API 36."
    Write-Host "Connect your tablet with USB Debugging enabled and re-run .\scripts\inspect_tablet.ps1 to capture live hardware telemetry."
    exit 0
}

$model       = (& $adb shell getprop ro.product.model).Trim()
$brand       = (& $adb shell getprop ro.product.brand).Trim()
$release     = (& $adb shell getprop ro.build.version.release).Trim()
$sdk         = [int]((& $adb shell getprop ro.build.version.sdk).Trim())
$abis        = (& $adb shell getprop ro.product.cpu.abilist).Trim()
$memTotal    = (& $adb shell "grep MemTotal /proc/meminfo").Trim()
$memAvail    = (& $adb shell "grep MemAvailable /proc/meminfo").Trim()
$storage     = (& $adb shell "df -h /data | tail -n 1").Trim()
$wmSize      = (& $adb shell wm size).Trim()
$wmDensity   = (& $adb shell wm density).Trim()

Write-Host "Brand / Model : $brand $model"
Write-Host "Android OS    : Android $release (API $sdk)"
Write-Host "CPU ABIs      : $abis"
Write-Host "Memory        : $memTotal | $memAvail"
Write-Host "Data Storage  : $storage"
Write-Host "Display       : $wmSize | $wmDensity"

if ($sdk -ge 27) {
    Write-Host "[COMPATIBLE] Device meets TradeOS AI minSdk 27 (Android 8.1+) requirement." -ForegroundColor Green
} else {
    Write-Host "[INCOMPATIBLE] Device API $sdk is below minSdk 27 (Android 8.1)." -ForegroundColor Red
}
