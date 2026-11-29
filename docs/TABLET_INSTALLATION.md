# Android Tablet Installation Instructions

## 1. Pre-Installation Hardware Inspection (ADB)

1. On your Android tablet (Android 8.1 / API 27 or newer), open **Settings → About Tablet** and tap **Build Number** 7 times to enable **Developer Options**.
2. Enable **USB Debugging** in **Settings → System → Developer Options** and connect the tablet via USB.
3. Run the included hardware compatibility inspector from PowerShell:
   ```powershell
   .\scripts\inspect_tablet.ps1
   ```
   Confirm the script outputs `[COMPATIBLE] Device meets TradeOS AI minSdk 27 (Android 8.1+) requirement.`

---

## 2. Installing the APK via ADB

Install the built APK directly onto your tablet:

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r .\dist\TradeOS-AI-v1.0.0-tablet.apk
```

---

## 3. Sideloading Directly on the Tablet (Without USB Cable)

1. Copy `dist/TradeOS-AI-v1.0.0-tablet.apk` to your tablet via USB file transfer, SD card, or private LAN share.
2. Tap the APK file in the tablet's **Files** app and allow installation when prompted by Android Package Installer.
3. Launch **TradeOS AI** in landscape orientation.

---

## 4. Recommended Tablet Operating Settings

- **Notifications (Android 13+):** Accept the notification permission prompt on first launch so the persistent `MarketMonitorForegroundService` telemetry bar (`NIFTYBEES LTP`, engine state, and quick `EMERGENCY STOP` button) remains visible.
- **Battery Optimization:** For continuous intra-session monitoring during `09:15–15:30 IST`, keep the tablet plugged into wall power and optionally set **Settings → Apps → TradeOS AI → Battery → Unrestricted**.
- **Fullscreen Kiosk Pinning:** Tap **`KIOSK PIN`** in the top-right ribbon of the Command Centre to engage Android's native `startLockTask()` screen pinning and immersive status-bar hiding without bypassing Android lock-screen security.
