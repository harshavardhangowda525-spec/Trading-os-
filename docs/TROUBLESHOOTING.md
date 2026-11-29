# Troubleshooting Guide

## 1. Feed Badge Shows `HISTORICAL REPLAY (OFFLINE)` or `SESSION_EXPIRED`
- **Cause:** Zerodha Kite API credentials are not yet configured, or your daily Kite `access_token` expired (`HTTP 403 TokenException`).
- **Resolution:** Open **`6. EOD & SETTINGS`**, verify your Zerodha API Key, complete official OAuth login (`ZERODHA OAUTH LOGIN`), exchange the `request_token` for a fresh `access_token`, and tap **`SAVE TO KEYSTORE`**.

## 2. Claude AI Panel Reports `BUDGET_SUSPENDED`
- **Cause:** Cumulative Anthropic token spend reached the configured total budget (**$5.00 USD** default) or daily cap (**$1.00 USD** / 40 requests).
- **Impact:** Local quantitative indicator calculation, strategy detection, deterministic risk validation, and paper-trading execution **continue operating normally** without interruption.
- **Resolution:** Inspect `ai_requests_ledger` spend in **`1. COMMAND CENTRE`** or adjust the USD cap in **`6. EOD & SETTINGS`** if you wish to allocate additional research credits.

## 3. Candidate Signals Are Generated But No Simulated Position Opens
- **Cause:** Either **Emergency Stop** is active, **Human Order-Review Approval** mode is enabled (staging orders in the approval queue), or `DeterministicRiskEngine` rejected the trade (e.g., outside `09:15–15:10 IST` entry window, R:R `< 1.6`, max concurrent positions reached, or loss cooldown active).
- **Resolution:** Tap the latest `RISK` event in the **AI Activity Monitor** (right-hand panel of Command Centre) or open **`3. JOURNAL & EXPORT`** to inspect the exact `violations` array recorded by `DeterministicRiskEngine`.

## 4. Foreground Service Stops When Tablet Screen Turns Off for Hours
- **Cause:** OEM Android battery optimization / sleeping-apps policy killed background network access while on battery power.
- **Resolution:** Open Android **Settings → Apps → TradeOS AI → Battery → Unrestricted**, grant Notification permission (Android 13+), and keep the tablet plugged into wall power during NSE market hours (`09:15–15:30 IST`).

## 5. ADB Does Not Detect Connected Tablet (`.\scripts\inspect_tablet.ps1`)
- **Cause:** USB cable is charge-only, USB mode is not set to File Transfer/PTP, or the RSA USB Debugging prompt on the tablet screen has not been accepted.
- **Resolution:** Unlock the tablet screen, enable **Developer Options → USB Debugging**, reconnect with a data-capable USB cable, and tap **Allow** on the tablet's RSA fingerprint dialog.
