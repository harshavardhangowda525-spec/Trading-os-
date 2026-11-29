# ============================================================================
# TradeOS AI — Complete Automated Test Suite Runner (Android JUnit + Python MCP)
# ============================================================================
$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot

Write-Host "=== [1/2] Running Python Read-Only MCP & SQLite Security Tests ===" -ForegroundColor Cyan
Set-Location $repoRoot
python -m unittest backend/tests/test_mcp_and_security.py -v
if ($LASTEXITCODE -ne 0) { throw "Python test suite failed!" }

Write-Host "=== [2/2] Running Android Kotlin JUnit + SQLite-JDBC + MockWebServer Suite ===" -ForegroundColor Cyan
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
Set-Location (Join-Path $repoRoot "android")
.\gradlew.bat testDebugUnitTest --info
if ($LASTEXITCODE -ne 0) { throw "Android JUnit test suite failed!" }

Write-Host "=== ALL AUTOMATED TESTS PASSED ===" -ForegroundColor Green
