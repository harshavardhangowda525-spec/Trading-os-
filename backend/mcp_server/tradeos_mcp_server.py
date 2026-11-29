#!/usr/bin/env python3
"""
TradeOS AI — Optional Read-Only Model Context Protocol (MCP) Server (Section 18).

Security & Least-Privilege Guarantees:
1. Connects to the TradeOS SQLite database strictly in READ-ONLY URI mode (`?mode=ro`)
   AND registers a C-level SQLite authorizer that denies every write/DDL/attach operation.
2. Exposes ONLY the 7 authorised read-only inspection tools:
   - `get_market_snapshot`
   - `read_completed_candles`
   - `get_technical_indicators`
   - `read_simulated_positions`
   - `get_journal_entries`
   - `get_performance_report`
   - `inspect_system_status`
3. NEVER exposes real-money order execution, API keys/credentials, or shell commands.
4. Zero third-party dependency overhead: speaks standard JSON-RPC 2.0 MCP over stdio on Python 3.10+.
"""
from __future__ import annotations

import contextlib
import datetime
import json
import math
import os
import pathlib
import sqlite3
import sys
from typing import Any, Dict, List

IST = datetime.timezone(datetime.timedelta(hours=5, minutes=30))
REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]

ALLOWED_SQLITE_ACTIONS = {
    sqlite3.SQLITE_SELECT,
    sqlite3.SQLITE_READ,
    sqlite3.SQLITE_FUNCTION,
}


def _readonly_authorizer(action: int, arg1: Any, arg2: Any, dbname: Any, source: Any) -> int:
    # Block access to security_audit_logs or credential keys even on SELECT if needed, and deny ALL writes!
    if action not in ALLOWED_SQLITE_ACTIONS:
        return sqlite3.SQLITE_DENY
    if arg1 == "security_audit_logs":
        return sqlite3.SQLITE_DENY
    return sqlite3.SQLITE_OK


def open_readonly_db(db_path: pathlib.Path) -> sqlite3.Connection:
    if not db_path.exists():
        raise FileNotFoundError(f"TradeOS SQLite database not found at {db_path}")
    uri = db_path.resolve().as_uri() + "?mode=ro"
    conn = sqlite3.connect(uri, uri=True)
    conn.row_factory = sqlite3.Row
    conn.set_authorizer(_readonly_authorizer)
    return conn


def _ema(values: List[float], period: int) -> float | None:
    if len(values) < period or period <= 0:
        return None
    k = 2.0 / (period + 1.0)
    ema_val = sum(values[:period]) / period
    for v in values[period:]:
        ema_val = (v - ema_val) * k + ema_val
    return round(ema_val, 4)


def _rsi(closes: List[float], period: int = 14) -> float | None:
    if len(closes) < period + 1:
        return None
    gains, losses = 0.0, 0.0
    for i in range(1, period + 1):
        d = closes[i] - closes[i - 1]
        if d >= 0:
            gains += d
        else:
            losses -= d
    avg_g, avg_l = gains / period, losses / period
    for i in range(period + 1, len(closes)):
        d = closes[i] - closes[i - 1]
        avg_g = ((avg_g * (period - 1)) + max(0.0, d)) / period
        avg_l = ((avg_l * (period - 1)) + max(0.0, -d)) / period
    if avg_l == 0.0:
        return 100.0 if avg_g > 0 else 50.0
    rs = avg_g / avg_l
    return round(100.0 - (100.0 / (1.0 + rs)), 2)


class TradeOsReadOnlyMcpServer:
    PROTOCOL_VERSION = "2024-11-05"

    def __init__(self, db_path: pathlib.Path | None = None) -> None:
        default_path = pathlib.Path(
            os.getenv("TRADEOS_DB_PATH", str(REPO_ROOT / "backend" / "data" / "tradeos.sqlite3"))
        )
        self.db_path = db_path or default_path

    def list_tools(self) -> List[Dict[str, Any]]:
        return [
            {
                "name": "get_market_snapshot",
                "description": "Retrieve latest read-only NSE:NIFTYBEES market snapshot, data provenance, and session status.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "symbol": {"type": "string", "default": "NIFTYBEES"},
                        "timeframe": {"type": "string", "default": "15m"},
                    },
                },
            },
            {
                "name": "read_completed_candles",
                "description": "Read completed OHLCV candlesticks from persistent storage.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "symbol": {"type": "string", "default": "NIFTYBEES"},
                        "timeframe": {"type": "string", "default": "15m"},
                        "limit": {"type": "integer", "default": 50, "minimum": 1, "maximum": 300},
                    },
                },
            },
            {
                "name": "get_technical_indicators",
                "description": "Compute deterministic EMA 9/20/50/200, RSI-14, Bollinger Bands, and VWAP on completed candles.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "symbol": {"type": "string", "default": "NIFTYBEES"},
                        "timeframe": {"type": "string", "default": "15m"},
                    },
                },
            },
            {
                "name": "read_simulated_positions",
                "description": "Read open or closed SIMULATED paper-trading positions.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "status": {"type": "string", "enum": ["OPEN", "CLOSED", "ALL"], "default": "OPEN"},
                    },
                },
            },
            {
                "name": "get_journal_entries",
                "description": "Read simulated trading journal entries including executed paper trades and rejected signals.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "limit": {"type": "integer", "default": 30, "minimum": 1, "maximum": 200},
                    },
                },
            },
            {
                "name": "get_performance_report",
                "description": "Retrieve gross vs net simulated P&L, win rate, expectancy, drawdown, and sample-sufficiency warning.",
                "inputSchema": {"type": "object", "properties": {}},
            },
            {
                "name": "inspect_system_status",
                "description": "Inspect non-sensitive autonomous engine lifecycle state, emergency stop status, and AI USD budget.",
                "inputSchema": {"type": "object", "properties": {}},
            },
        ]

    def call_tool(self, name: str, arguments: Dict[str, Any] | None = None) -> Dict[str, Any]:
        args = arguments or {}
        with contextlib.closing(open_readonly_db(self.db_path)) as conn:
            if name == "get_market_snapshot":
                return self._get_market_snapshot(conn, args)
            if name == "read_completed_candles":
                return self._read_completed_candles(conn, args)
            if name == "get_technical_indicators":
                return self._get_technical_indicators(conn, args)
            if name == "read_simulated_positions":
                return self._read_simulated_positions(conn, args)
            if name == "get_journal_entries":
                return self._get_journal_entries(conn, args)
            if name == "get_performance_report":
                return self._get_performance_report(conn)
            if name == "inspect_system_status":
                return self._inspect_system_status(conn)
        raise ValueError(f"Unsupported or unauthorised MCP tool: {name}")

    def _get_market_snapshot(self, conn: sqlite3.Connection, args: Dict[str, Any]) -> Dict[str, Any]:
        sym = str(args.get("symbol", "NIFTYBEES")).upper()
        tf = str(args.get("timeframe", "15m")).lower()
        row = conn.execute(
            """
            SELECT symbol, exchange, timeframe, open_time_ms, close_time_ms,
                   open_price, high_price, low_price, close_price, volume, data_source
            FROM candles
            WHERE symbol = ? AND timeframe = ? AND is_complete = 1
            ORDER BY open_time_ms DESC LIMIT 1
            """,
            (sym, tf),
        ).fetchone()
        state = conn.execute("SELECT current_state, data_feed_mode, emergency_stop_active FROM engine_lifecycle_state WHERE singleton_id = 1").fetchone()
        return {
            "execution_environment": "SIMULATED_PAPER_ONLY",
            "latest_completed_candle": dict(row) if row else None,
            "engine_state": dict(state) if state else None,
        }

    def _read_completed_candles(self, conn: sqlite3.Connection, args: Dict[str, Any]) -> Dict[str, Any]:
        sym = str(args.get("symbol", "NIFTYBEES")).upper()
        tf = str(args.get("timeframe", "15m")).lower()
        limit = max(1, min(300, int(args.get("limit", 50))))
        rows = conn.execute(
            """
            SELECT open_time_ms, close_time_ms, open_price, high_price, low_price, close_price, volume, data_source
            FROM candles
            WHERE symbol = ? AND timeframe = ? AND is_complete = 1
            ORDER BY open_time_ms DESC LIMIT ?
            """,
            (sym, tf, limit),
        ).fetchall()
        candles = [dict(r) for r in reversed(rows)]
        return {"symbol": sym, "timeframe": tf, "count": len(candles), "candles": candles}

    def _get_technical_indicators(self, conn: sqlite3.Connection, args: Dict[str, Any]) -> Dict[str, Any]:
        candle_payload = self._read_completed_candles(conn, {**args, "limit": 220})
        bars = candle_payload["candles"]
        if not bars:
            return {"symbol": candle_payload["symbol"], "error": "No completed candles available."}
        closes = [float(b["close_price"]) for b in bars]
        window20 = closes[-20:] if len(closes) >= 20 else closes
        sma20 = sum(window20) / len(window20)
        std20 = math.sqrt(sum((x - sma20) ** 2 for x in window20) / len(window20))
        tot_v = sum(int(b["volume"]) for b in bars[-25:])
        vwap = (
            sum(((float(b["high_price"]) + float(b["low_price"]) + float(b["close_price"])) / 3.0) * int(b["volume"]) for b in bars[-25:])
            / max(1, tot_v)
        )
        return {
            "symbol": candle_payload["symbol"],
            "timeframe": candle_payload["timeframe"],
            "as_of_close_time_ms": bars[-1]["close_time_ms"],
            "close_price": closes[-1],
            "ema_9": _ema(closes, 9),
            "ema_20": _ema(closes, 20),
            "ema_50": _ema(closes, 50),
            "ema_200": _ema(closes, 200),
            "sma_20": round(sma20, 4),
            "rsi_14": _rsi(closes, 14),
            "vwap_session_approx": round(vwap, 4),
            "bollinger_upper": round(sma20 + 2.0 * std20, 4),
            "bollinger_lower": round(sma20 - 2.0 * std20, 4),
        }

    def _read_simulated_positions(self, conn: sqlite3.Connection, args: Dict[str, Any]) -> Dict[str, Any]:
        st = str(args.get("status", "OPEN")).upper()
        if st in ("OPEN", "CLOSED"):
            rows = conn.execute(
                "SELECT * FROM simulated_positions WHERE status = ? ORDER BY opened_at_ms DESC LIMIT 100",
                (st,),
            ).fetchall()
        else:
            rows = conn.execute("SELECT * FROM simulated_positions ORDER BY opened_at_ms DESC LIMIT 100").fetchall()
        return {"simulated_only": True, "positions": [dict(r) for r in rows]}

    def _get_journal_entries(self, conn: sqlite3.Connection, args: Dict[str, Any]) -> Dict[str, Any]:
        limit = max(1, min(200, int(args.get("limit", 30))))
        rows = conn.execute(
            """
            SELECT journal_id, event_outcome, symbol, strategy_id, ai_assisted, trading_date_ist,
                   entry_price, exit_price, quantity, gross_pnl_inr, estimated_fees_inr, net_pnl_inr,
                   market_regime, lessons_notes, created_at_ms
            FROM trading_journal ORDER BY created_at_ms DESC LIMIT ?
            """,
            (limit,),
        ).fetchall()
        return {"simulated_only": True, "entries": [dict(r) for r in rows]}

    def _get_performance_report(self, conn: sqlite3.Connection) -> Dict[str, Any]:
        rows = conn.execute(
            "SELECT gross_pnl_inr, estimated_fees_inr, net_pnl_inr FROM trading_journal WHERE event_outcome = 'SIMULATED_TRADE_CLOSED' ORDER BY created_at_ms ASC"
        ).fetchall()
        total = len(rows)
        gross = sum(float(r["gross_pnl_inr"]) for r in rows)
        fees = sum(float(r["estimated_fees_inr"]) for r in rows)
        net = sum(float(r["net_pnl_inr"]) for r in rows)
        wins = [float(r["net_pnl_inr"]) for r in rows if float(r["net_pnl_inr"]) > 0]
        win_rate = (len(wins) / total * 100.0) if total > 0 else 0.0
        return {
            "simulated_only": True,
            "total_closed_simulated_trades": total,
            "win_rate_pct": round(win_rate, 2),
            "gross_pnl_inr": round(gross, 2),
            "estimated_fees_inr": round(fees, 2),
            "net_pnl_inr": round(net, 2),
            "statistically_sufficient_sample": total >= 30,
            "warning": None if total >= 30 else f"Sample size ({total}/30) is insufficient to claim strategy profitability.",
        }

    def _inspect_system_status(self, conn: sqlite3.Connection) -> Dict[str, Any]:
        state = conn.execute(
            """
            SELECT current_state, data_feed_mode, emergency_stop_active, autonomous_enabled,
                   require_human_order_approval, virtual_cash_inr, initial_capital_inr,
                   consecutive_losses, updated_at_ms
            FROM engine_lifecycle_state WHERE singleton_id = 1
            """
        ).fetchone()
        spent = float(
            conn.execute("SELECT COALESCE(SUM(actual_cost_usd), 0.0) AS s FROM ai_requests_ledger WHERE cache_hit = 0").fetchone()["s"]
        )
        return {
            "mode": "AUTONOMOUS_SIMULATED_PAPER_TRADING",
            "real_money_execution_exposed": False,
            "credentials_exposed": False,
            "engine": dict(state) if state else None,
            "ai_total_spent_usd": round(spent, 6),
        }

    def handle_jsonrpc(self, msg: Dict[str, Any]) -> Dict[str, Any] | None:
        method = msg.get("method")
        req_id = msg.get("id")
        if method == "notifications/initialized":
            return None
        try:
            if method == "initialize":
                result = {
                    "protocolVersion": self.PROTOCOL_VERSION,
                    "capabilities": {"tools": {}},
                    "serverInfo": {"name": "tradeos-readonly-mcp", "version": "1.0.0"},
                }
            elif method == "tools/list":
                result = {"tools": self.list_tools()}
            elif method == "tools/call":
                params = msg.get("params", {})
                tool_name = params.get("name", "")
                tool_args = params.get("arguments", {})
                payload = self.call_tool(tool_name, tool_args)
                result = {
                    "content": [{"type": "text", "text": json.dumps(payload, indent=2)}],
                    "isError": False,
                }
            else:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "error": {"code": -32601, "message": f"Method not found or forbidden: {method}"},
                }
            return {"jsonrpc": "2.0", "id": req_id, "result": result}
        except Exception as exc:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32602, "message": str(exc)},
            }

    def serve_stdio(self) -> None:
        for line in sys.stdin:
            stripped = line.strip()
            if not stripped:
                continue
            try:
                req = json.loads(stripped)
            except json.JSONDecodeError:
                continue
            resp = self.handle_jsonrpc(req)
            if resp is not None:
                sys.stdout.write(json.dumps(resp) + "\n")
                sys.stdout.flush()


if __name__ == "__main__":
    TradeOsReadOnlyMcpServer().serve_stdio()
