"""
TradeOS AI — Protected Backend API (FastAPI, Sections 3, 5, 7, 8, 19).

Security & Architectural Guarantees:
- Protects all sensitive endpoints with constant-time Bearer token authentication.
- Holds Anthropic & Zerodha API secrets off-device when provisioned, never logging plaintext secrets.
- Enforces server-side USD spending limits ($5.00 initial cap) before forwarding to Anthropic /v1/messages.
- Strictly forbids real-money order placement (SIMULATED_PAPER_ONLY).
"""
from __future__ import annotations

import contextlib
import csv
import datetime
import hashlib
import hmac
import json
import os
import pathlib
import sqlite3
from typing import Any, Dict, List, Optional

import httpx
from fastapi import Depends, FastAPI, Header, HTTPException, status
from pydantic import BaseModel, Field

IST = datetime.timezone(datetime.timedelta(hours=5, minutes=30))
REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
SCHEMA_SQL_PATH = REPO_ROOT / "database" / "schema.sql"
SAMPLE_CSV_PATH = REPO_ROOT / "android" / "app" / "src" / "main" / "assets" / "historical_niftybees_15m.csv"

ANTHROPIC_API_URL = "https://api.anthropic.com"
ANTHROPIC_VERSION = "2023-06-01"
KITE_API_URL = "https://api.kite.trade"


class RuntimeSecretStore:
    """In-memory credential holder with redaction and instant revocation."""

    def __init__(self) -> None:
        self.anthropic_api_key: str = os.getenv("ANTHROPIC_API_KEY", "").strip()
        self.preferred_model: str = os.getenv("ANTHROPIC_PREFERRED_MODEL", "").strip()
        self.zerodha_api_key: str = os.getenv("ZERODHA_API_KEY", "").strip()
        self.zerodha_api_secret: str = os.getenv("ZERODHA_API_SECRET", "").strip()
        self.zerodha_access_token: str = os.getenv("ZERODHA_ACCESS_TOKEN", "").strip()

    def revoke_all(self) -> None:
        self.anthropic_api_key = ""
        self.preferred_model = ""
        self.zerodha_api_key = ""
        self.zerodha_api_secret = ""
        self.zerodha_access_token = ""

    @staticmethod
    def redact(secret: str) -> str:
        if not secret:
            return "<EMPTY>"
        if len(secret) <= 8:
            return "****"
        return f"{secret[:4]}...****...{secret[-3:]}"


SECRETS = RuntimeSecretStore()


def get_db_path() -> pathlib.Path:
    raw = os.getenv("TRADEOS_DB_PATH", str(REPO_ROOT / "backend" / "data" / "tradeos.sqlite3"))
    p = pathlib.Path(raw)
    p.parent.mkdir(parents=True, exist_ok=True)
    return p


@contextlib.contextmanager
def open_db():
    conn = sqlite3.connect(str(get_db_path()))
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode = WAL;")
    conn.execute("PRAGMA foreign_keys = ON;")
    try:
        yield conn
    finally:
        conn.close()


def init_database() -> None:
    with open_db() as conn:
        if SCHEMA_SQL_PATH.exists():
            conn.executescript(SCHEMA_SQL_PATH.read_text(encoding="utf-8"))
        row = conn.execute("SELECT singleton_id FROM engine_lifecycle_state WHERE singleton_id = 1").fetchone()
        now_ms = int(datetime.datetime.now(tz=IST).timestamp() * 1000)
        if row is None:
            default_cap = float(os.getenv("DEFAULT_VIRTUAL_BALANCE_INR", "100000.0"))
            conn.execute(
                """
                INSERT INTO engine_lifecycle_state (
                    singleton_id, current_state, data_feed_mode, emergency_stop_active,
                    autonomous_enabled, require_human_order_approval, virtual_cash_inr,
                    initial_capital_inr, consecutive_losses, cooldown_until_ms,
                    last_processed_candle_ms, updated_at_ms
                ) VALUES (1, 'MARKET_MONITORING', 'HISTORICAL_REPLAY', 0, 1, 0, ?, ?, 0, 0, 0, ?)
                """,
                (default_cap, default_cap, now_ms),
            )
        candle_count = conn.execute("SELECT COUNT(*) AS c FROM candles").fetchone()["c"]
        if candle_count == 0 and SAMPLE_CSV_PATH.exists():
            with SAMPLE_CSV_PATH.open("r", encoding="utf-8") as fh:
                reader = csv.reader(line for line in fh if line.strip() and not line.startswith("#"))
                header = next(reader, None)
                if header:
                    rows_to_insert = []
                    for cols in reader:
                        if len(cols) >= 7:
                            rows_to_insert.append(
                                (
                                    2707457,
                                    "NIFTYBEES",
                                    "NSE",
                                    "15m",
                                    int(cols[0]),
                                    int(cols[1]),
                                    float(cols[2]),
                                    float(cols[3]),
                                    float(cols[4]),
                                    float(cols[5]),
                                    int(cols[6]),
                                    "HISTORICAL_REPLAY",
                                    1,
                                )
                            )
                    conn.executemany(
                        """
                        INSERT OR IGNORE INTO candles (
                            instrument_token, symbol, exchange, timeframe, open_time_ms, close_time_ms,
                            open_price, high_price, low_price, close_price, volume, data_source, is_complete
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        rows_to_insert,
                    )
        conn.commit()


def require_bearer_auth(authorization: Optional[str] = Header(default=None)) -> None:
    expected = os.getenv("TRADEOS_BACKEND_AUTH_TOKEN", "").strip()
    if not expected or expected == "replace_with_32_byte_cryptographic_token":
        raise HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail="Backend authentication token is not configured in environment.",
        )
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Missing Bearer authentication header.")
    provided = authorization[len("Bearer ") :].strip()
    if not hmac.compare_digest(provided.encode("utf-8"), expected.encode("utf-8")):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid Bearer token.")


def estimate_cost_usd(model_id: str, input_tokens: int, output_tokens: int) -> float:
    m = model_id.lower()
    if "3-haiku" in m:
        in_rate, out_rate = 0.25, 1.25
    elif "haiku" in m:
        in_rate, out_rate = 1.00, 5.00
    else:
        in_rate, out_rate = 3.00, 15.00
    return ((input_tokens / 1_000_000.0) * in_rate) + ((output_tokens / 1_000_000.0) * out_rate)


def current_budget_status(conn: sqlite3.Connection) -> Dict[str, Any]:
    total_cap = float(os.getenv("ANTHROPIC_TOTAL_BUDGET_USD", "5.00"))
    daily_cap = float(os.getenv("ANTHROPIC_DAILY_BUDGET_USD", "1.00"))
    max_daily_req = int(os.getenv("ANTHROPIC_MAX_DAILY_REQUESTS", "40"))
    today_ist = datetime.datetime.now(tz=IST).strftime("%Y-%m-%d")

    total_spent = float(
        conn.execute("SELECT COALESCE(SUM(actual_cost_usd), 0.0) AS s FROM ai_requests_ledger WHERE cache_hit = 0").fetchone()["s"]
    )
    daily_row = conn.execute(
        "SELECT COUNT(*) AS c, COALESCE(SUM(actual_cost_usd), 0.0) AS s FROM ai_requests_ledger WHERE trading_date_ist = ? AND cache_hit = 0",
        (today_ist,),
    ).fetchone()
    daily_count = int(daily_row["c"])
    daily_spent = float(daily_row["s"])

    suspended_reason = None
    if total_spent >= total_cap:
        suspended_reason = f"Total AI budget reached (${total_spent:.4f} / ${total_cap:.2f} USD)"
    elif daily_spent >= daily_cap:
        suspended_reason = f"Daily AI budget reached (${daily_spent:.4f} / ${daily_cap:.2f} USD)"
    elif daily_count >= max_daily_req:
        suspended_reason = f"Daily request limit reached ({daily_count} / {max_daily_req})"

    return {
        "total_budget_usd": total_cap,
        "total_spent_usd": round(total_spent, 6),
        "remaining_total_usd": round(max(0.0, total_cap - total_spent), 6),
        "daily_budget_usd": daily_cap,
        "daily_spent_usd": round(daily_spent, 6),
        "daily_request_count": daily_count,
        "max_daily_requests": max_daily_req,
        "is_suspended": suspended_reason is not None,
        "suspension_reason": suspended_reason,
    }


class ProvisionCredentialsRequest(BaseModel):
    anthropic_api_key: Optional[str] = None
    preferred_model: Optional[str] = None
    zerodha_api_key: Optional[str] = None
    zerodha_api_secret: Optional[str] = None
    zerodha_access_token: Optional[str] = None


class ClaudeAnalyzeProxyRequest(BaseModel):
    model: str
    max_tokens: int = Field(default=600, ge=64, le=1200)
    temperature: float = Field(default=0.1, ge=0.0, le=0.5)
    system: str
    messages: List[Dict[str, str]]


class ZerodhaTokenExchangeRequest(BaseModel):
    request_token: str
    api_key: Optional[str] = None
    api_secret: Optional[str] = None


app = FastAPI(
    title="TradeOS AI Protected Backend",
    version="1.0.0",
    description="Protected API proxy & state sync service for TradeOS AI (SIMULATED PAPER TRADING ONLY).",
)


@app.on_event("startup")
def _on_startup() -> None:
    init_database()


@app.get("/api/v1/health")
def health_check() -> Dict[str, Any]:
    init_database()
    return {
        "status": "ok",
        "service": "TradeOS AI Protected Backend",
        "execution_mode": "SIMULATED_PAPER_ONLY",
        "live_orders_supported": False,
        "timezone": "Asia/Kolkata",
        "timestamp_ist": datetime.datetime.now(tz=IST).isoformat(),
    }


@app.post("/api/v1/credentials/provision", dependencies=[Depends(require_bearer_auth)])
def provision_credentials(req: ProvisionCredentialsRequest) -> Dict[str, Any]:
    now_ms = int(datetime.datetime.now(tz=IST).timestamp() * 1000)
    if req.anthropic_api_key is not None:
        SECRETS.anthropic_api_key = req.anthropic_api_key.strip()
    if req.preferred_model is not None:
        SECRETS.preferred_model = req.preferred_model.strip()
    if req.zerodha_api_key is not None:
        SECRETS.zerodha_api_key = req.zerodha_api_key.strip()
    if req.zerodha_api_secret is not None:
        SECRETS.zerodha_api_secret = req.zerodha_api_secret.strip()
    if req.zerodha_access_token is not None:
        SECRETS.zerodha_access_token = req.zerodha_access_token.strip()

    with open_db() as conn:
        conn.execute(
            "INSERT INTO security_audit_logs (actor, action, status, redacted_detail, created_at_ms) VALUES (?, ?, ?, ?, ?)",
            (
                "TABLET_CLIENT",
                "PROVISION_CREDENTIALS",
                "SUCCESS",
                f"anthropic={RuntimeSecretStore.redact(SECRETS.anthropic_api_key)} zerodha={RuntimeSecretStore.redact(SECRETS.zerodha_access_token)}",
                now_ms,
            ),
        )
        conn.commit()
    return {
        "status": "provisioned",
        "anthropic_key_redacted": RuntimeSecretStore.redact(SECRETS.anthropic_api_key),
        "zerodha_token_redacted": RuntimeSecretStore.redact(SECRETS.zerodha_access_token),
    }


@app.post("/api/v1/credentials/revoke", dependencies=[Depends(require_bearer_auth)])
def revoke_credentials() -> Dict[str, str]:
    SECRETS.revoke_all()
    now_ms = int(datetime.datetime.now(tz=IST).timestamp() * 1000)
    with open_db() as conn:
        conn.execute(
            "INSERT INTO security_audit_logs (actor, action, status, redacted_detail, created_at_ms) VALUES (?, ?, ?, ?, ?)",
            ("TABLET_CLIENT", "REVOKE_ALL_CREDENTIALS", "SUCCESS", "Cleared all in-memory API keys", now_ms),
        )
        conn.commit()
    return {"status": "revoked"}


@app.get("/api/v1/ai/budget", dependencies=[Depends(require_bearer_auth)])
def get_ai_budget() -> Dict[str, Any]:
    with open_db() as conn:
        return current_budget_status(conn)


@app.get("/api/v1/ai/models", dependencies=[Depends(require_bearer_auth)])
async def discover_anthropic_models() -> Dict[str, Any]:
    if not SECRETS.anthropic_api_key:
        raise HTTPException(status_code=400, detail="Anthropic API key is not provisioned on backend.")
    async with httpx.AsyncClient(timeout=15.0) as client:
        resp = await client.get(
            f"{ANTHROPIC_API_URL}/v1/models",
            headers={
                "x-api-key": SECRETS.anthropic_api_key,
                "anthropic-version": ANTHROPIC_VERSION,
            },
        )
    if resp.status_code != 200:
        raise HTTPException(status_code=resp.status_code, detail="Anthropic /v1/models request failed.")
    payload = resp.json()
    models = payload.get("data", [])
    models.sort(key=lambda m: ("haiku" not in str(m.get("id", "")).lower(), str(m.get("id", ""))))
    return {"data": models}


@app.post("/api/v1/ai/analyze", dependencies=[Depends(require_bearer_auth)])
async def proxy_claude_analysis(req: ClaudeAnalyzeProxyRequest) -> Dict[str, Any]:
    if not SECRETS.anthropic_api_key:
        raise HTTPException(status_code=400, detail="Anthropic API key is not provisioned on backend.")

    with open_db() as conn:
        budget = current_budget_status(conn)
        if budget["is_suspended"]:
            raise HTTPException(status_code=402, detail=budget["suspension_reason"])

        prompt_text = json.dumps(req.messages, ensure_ascii=False)
        est_in = max(150, len(prompt_text) // 4)
        est_cost = estimate_cost_usd(req.model, est_in, req.max_tokens)
        if est_cost > budget["remaining_total_usd"]:
            raise HTTPException(status_code=402, detail="Estimated request cost exceeds remaining USD budget.")

    # Forward to official Anthropic /v1/messages with ZERO tools attached (AI can never invoke order execution)
    upstream_body = {
        "model": req.model,
        "max_tokens": req.max_tokens,
        "temperature": req.temperature,
        "system": req.system,
        "messages": req.messages,
    }
    async with httpx.AsyncClient(timeout=35.0) as client:
        resp = await client.post(
            f"{ANTHROPIC_API_URL}/v1/messages",
            headers={
                "x-api-key": SECRETS.anthropic_api_key,
                "anthropic-version": ANTHROPIC_VERSION,
                "content-type": "application/json",
            },
            json=upstream_body,
        )

    if resp.status_code != 200:
        raise HTTPException(status_code=resp.status_code, detail="Anthropic messages call failed.")

    data = resp.json()
    usage = data.get("usage", {})
    in_tok = int(usage.get("input_tokens", est_in))
    out_tok = int(usage.get("output_tokens", 200))
    actual_cost = estimate_cost_usd(req.model, in_tok, out_tok)
    now_ms = int(datetime.datetime.now(tz=IST).timestamp() * 1000)
    today_ist = datetime.datetime.now(tz=IST).strftime("%Y-%m-%d")
    req_hash = hashlib.sha256((req.model + prompt_text).encode("utf-8")).hexdigest()

    with open_db() as conn:
        conn.execute(
            """
            INSERT INTO ai_requests_ledger (
                request_hash, trigger_reason, model_id, symbol, timeframe, candle_timestamp_ms,
                input_tokens, output_tokens, estimated_cost_usd, actual_cost_usd, cache_hit,
                validation_status, structured_response_json, error_message, trading_date_ist, created_at_ms
            ) VALUES (?, 'BACKEND_PROXY', ?, 'NIFTYBEES', '15m', ?, ?, ?, ?, ?, 0, 'VALID', ?, NULL, ?, ?)
            """,
            (req_hash, req.model, now_ms, in_tok, out_tok, est_cost, actual_cost, json.dumps(data), today_ist, now_ms),
        )
        conn.commit()
    return data


@app.post("/api/v1/zerodha/session", dependencies=[Depends(require_bearer_auth)])
async def exchange_zerodha_token(req: ZerodhaTokenExchangeRequest) -> Dict[str, Any]:
    api_key = (req.api_key or SECRETS.zerodha_api_key).strip()
    api_secret = (req.api_secret or SECRETS.zerodha_api_secret).strip()
    if not api_key or not api_secret or not req.request_token.strip():
        raise HTTPException(status_code=400, detail="api_key, api_secret, and request_token are required.")

    checksum = hashlib.sha256(f"{api_key}{req.request_token.strip()}{api_secret}".encode("utf-8")).hexdigest()
    async with httpx.AsyncClient(timeout=15.0) as client:
        resp = await client.post(
            f"{KITE_API_URL}/session/token",
            headers={"X-Kite-Version": "3"},
            data={"api_key": api_key, "request_token": req.request_token.strip(), "checksum": checksum},
        )
    if resp.status_code != 200:
        raise HTTPException(status_code=resp.status_code, detail="Zerodha token exchange failed.")
    token = resp.json().get("data", {}).get("access_token", "")
    SECRETS.zerodha_api_key = api_key
    SECRETS.zerodha_access_token = token
    return {"status": "authenticated", "access_token": token}


@app.post("/api/v1/orders/live")
def reject_any_live_order_attempt() -> None:
    """Explicit hard-fail sentinel guaranteeing real-money order placement is forbidden."""
    raise HTTPException(
        status_code=status.HTTP_403_FORBIDDEN,
        detail="SECURITY INVARIANT: Real-money order submission is permanently disabled in TradeOS AI.",
    )
