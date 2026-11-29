# API Configuration Guide (Anthropic Claude & Zerodha Kite)

TradeOS AI works **immediately out-of-the-box** in clearly-labelled `HISTORICAL REPLAY (OFFLINE)` mode with $0.00 API cost. When you are ready to enable live NSE market data or Claude Haiku market interpretations, configure your keys as below.

---

## 1. Anthropic Claude API Configuration ($5.00 Budget Guard)

1. Generate an official API key from the Anthropic Console (`https://console.anthropic.com/`).
2. **Option A — Protected Backend Provisioning (Recommended):**
   - Set `ANTHROPIC_API_KEY=sk-ant-...` in `backend/.env` (never committed to Git), **or** enter your Backend URL + Bearer Token in TradeOS AI (`6. EOD & SETTINGS`).
3. **Option B — Direct Tablet Vault Mode:**
   - Open TradeOS AI on your tablet -> navigate to **`6. EOD & SETTINGS`**.
   - Paste your `sk-ant-...` key into **Anthropic API Key** and tap **`SAVE TO KEYSTORE`**. The key is encrypted at rest with a hardware-backed `AndroidKeyStore` 256-bit `AES/GCM/NoPadding` key.
4. Tap **`TEST CLAUDE & DISCOVER HAIKU`**:
   - TradeOS AI queries `GET /v1/models`, lists all models available to your account, and automatically selects an available cost-efficient **Claude Haiku** model without hardcoding unverified model strings.
5. **Budget Controls:**
   - Default Total Cap: **$5.00 USD**
   - Default Daily Cap: **$1.00 USD** (max 40 requests/day)
   - When either limit is reached, Claude invocations suspend automatically while local quantitative analysis, risk validation, and paper-trading simulation continue uninterrupted.

---

## 2. Zerodha Kite Connect v3 Configuration (Read-Only Market Data)

> **Important Compliance Note:** TradeOS AI uses documented Zerodha Kite Connect v3 interfaces strictly for **market data** (`/instruments/NSE`, `/quote`, `/instruments/historical`, and `wss://ws.kite.trade`). It never automates passwords/OTPs/TOTPs and never submits real-money orders.

1. Create a Kite Connect app in the Zerodha Developer Portal (`https://developers.kite.trade/`) and note your `api_key` and `api_secret`.
2. Set your redirect URL to your protected TradeOS Backend (`/api/v1/zerodha/session`) or localhost callback.
3. In the TradeOS AI tablet app (`6. EOD & SETTINGS`):
   - Enter your **Zerodha Kite API Key** and tap **`SAVE TO KEYSTORE`**.
   - Tap **`ZERODHA OAUTH LOGIN`** to complete official browser login on `https://kite.zerodha.com/connect/login?v=3&api_key=...`.
   - Exchange the resulting `request_token` via `POST /api/v1/zerodha/session` on your protected backend to obtain your daily `access_token`, then paste/sync it into the app.
4. Once valid credentials are active during NSE hours (`09:15–15:30 IST`), TradeOS AI dynamically resolves the `NIFTYBEES` `instrument_token` from `/instruments/NSE` and switches its telemetry badge to `LIVE ZERODHA KITE`. Whenever credentials expire (`HTTP 403 TokenException`) or are revoked, it immediately falls back to clearly-labelled offline/paused status.
