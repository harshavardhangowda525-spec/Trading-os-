# Security & Least-Privilege Report

## 1. Threat Model & Mitigations

| Threat / Risk | Mitigation Implemented in TradeOS AI | Verification |
| :--- | :--- | :--- |
| **Accidental Real-Money Order Execution** | Zero order-submission endpoints exist in `ZerodhaKiteAdapter`. `SimulatedOrder` & `SimulatedPosition` throw `IllegalArgumentException` if `isSimulated != true`. SQLite tables enforce `CHECK (is_simulated = 1)`. FastAPI `/api/v1/orders/live` returns `HTTP 403`. | Automated JUnit & Python tests |
| **Plaintext API Key Exposure at Rest** | `KeystoreCredentialVault` encrypts secrets with a hardware-backed `AndroidKeyStore` 256-bit `AES/GCM/NoPadding` master key and randomized 96-bit IVs. `android:allowBackup="false"` prevents cloud/ADB backup leakage. | Code & Manifest audit |
| **Credential Leakage in Logs / Git** | `CredentialKeys.sanitizeLogMessage()` scrubs `sk-ant-*`, `Bearer *`, and `token *:*` tokens before any UI/DB error logging. `.gitignore` blocks `.env`, `local.properties`, and keystores. | Automated tests & Git status audit |
| **Untrusted AI Output / Prompt Injection** | `AiResponseValidator` parses strict JSON schemas, rejects `place_live_order` / `override risk engine` injection strings, rejects stale timestamps, rejects >20% hallucinated index prices, and enforces BUY/SELL stop/target geometry. | `TradeOsComprehensiveSuiteTest` |
| **Unbounded AI Token Spend** | Pre-flight token & USD cost estimator + SHA-256 duplicate snapshot cache + hard $5.00 total / $1.00 daily caps in both Android SQLite and FastAPI proxy. Claude receives **zero** tool definitions. | `TradeOsComprehensiveSuiteTest` |
| **Unrestricted MCP Device/DB Access** | `tradeos_mcp_server.py` opens SQLite with `?mode=ro` AND registers `conn.set_authorizer(_readonly_authorizer)` denying all `INSERT`/`UPDATE`/`DELETE`/`DDL` and denying `SELECT` on `security_audit_logs`. Exposes only 7 read-only tools. | `test_mcp_and_security.py` |
| **Cleartext Network Interception** | `network_security_config.xml` enforces `cleartextTrafficPermitted="false"` globally for all external internet domains (`api.kite.trade`, `api.anthropic.com`). | Manifest & XML config |
| **Unauthorized Backend Access** | All state-changing and AI proxy routes on FastAPI require `Authorization: Bearer <token>` verified via constant-time `hmac.compare_digest`. | `backend/app/main.py` |

## 2. Credential Revocation Procedure

- **On Android Tablet:** Open **`6. EOD & SETTINGS`** → tap **`REVOKE ALL SECRETS`**. This immediately clears encrypted preferences, deletes and rotates the `AndroidKeyStore` master key alias (`tradeos_master_aes256_key_v1`), disconnects active Zerodha WebSockets, and writes a redacted `REVOKE_ALL_CREDENTIALS` record to `security_audit_logs`.
- **On Protected Backend:** Send `POST /api/v1/credentials/revoke` with the Bearer token to wipe all in-memory API keys immediately.
