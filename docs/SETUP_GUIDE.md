# Setup & Build Guide

## 1. Prerequisites

- **JDK**: JDK 17+ (Verified with Android Studio bundled JetBrains Runtime `JBR 25.0.4`).
- **Android SDK**: `compileSdk = 36`, `buildToolsVersion = "36.0.0"`, `minSdk = 27` (Android 8.1 Oreo), `targetSdk = 35`.
- **Python (Optional Backend & MCP Server)**: Python 3.10+ (Verified on `Python 3.12.0`).
- **No OpenAI key or paid third-party SDKs required.**

---

## 2. Building & Testing the Android Application

On Windows PowerShell:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

cd android
.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease
```

Generated installable APKs:
- Debug APK: `android/app/build/outputs/apk/debug/app-debug.apk`
- Optimised Signed Tablet APK: `dist/TradeOS-AI-v1.0.0-tablet.apk`

---

## 3. Setting Up the Optional Protected FastAPI Backend

1. Copy `.env.example` to `backend/.env` and set a strong random 32-byte `TRADEOS_BACKEND_AUTH_TOKEN`:
   ```powershell
   Copy-Item .env.example backend\.env
   ```
2. Create a virtual environment and install dependencies:
   ```powershell
   python -m venv backend\.venv
   .\backend\.venv\Scripts\python.exe -m pip install -r backend\requirements.txt
   ```
3. Start the server (bind behind TLS reverse proxy or LAN loopback):
   ```powershell
   .\backend\.venv\Scripts\python.exe -m uvicorn backend.app.main:app --host 127.0.0.1 --port 8420
   ```

---

## 4. Running the Optional Read-Only TradeOS MCP Server

The MCP server requires **zero external Python packages** beyond Python 3.10+ standard library and opens SQLite strictly with `?mode=ro` + a C-level write-denying authorizer:

```powershell
python backend/mcp_server/tradeos_mcp_server.py
```

Example MCP client configuration (`mcp_config.json`):

```json
{
  "mcpServers": {
    "tradeos-readonly": {
      "command": "python",
      "args": ["C:/Users/Home/.gemini/antigravity/scratch/TradingOS/backend/mcp_server/tradeos_mcp_server.py"],
      "env": {
        "TRADEOS_DB_PATH": "C:/Users/Home/.gemini/antigravity/scratch/TradingOS/backend/data/tradeos.sqlite3"
      }
    }
  }
}
```
