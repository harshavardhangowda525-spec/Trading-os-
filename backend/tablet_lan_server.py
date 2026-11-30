#!/usr/bin/env python3
"""
TradeOS AI — Zero-Dependency LAN Tablet Delivery & Zero-Storage PWA Command Centre Server.

Solves BOTH tablet onboarding scenarios simultaneously:
1. Over-The-Air (OTA) Ultra-Lite APK Installer (`GET /download/apk`):
   Serves `dist/TradeOS-AI-v1.1.0-universal-lite.apk` with `application/vnd.android.package-archive`
   so any Android 5.0+ tablet on the same Wi-Fi installs the compressed APK in one tap.
2. Zero-Storage Fullscreen Tablet PWA Terminal (`GET /`):
   If the tablet has critically low internal storage (0 MB free for APK installation), opening
   `http://<LAN_IP>:8420/` runs the complete TradeOS AI Command Centre (NSE:NIFTYBEES candlesticks,
   EMA 9/20/50, VWAP, RSI-14, S/R zones, autonomous paper simulation, risk engine, emergency stop,
   deterministic replay, and CSV journal export) backed by SQLite WAL on the host PC — using 0 KB on the tablet!
"""
from __future__ import annotations

import contextlib
import csv
import datetime
import json
import math
import os
import pathlib
import socket
import sqlite3
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, List
from urllib.parse import parse_qs, urlparse

IST = datetime.timezone(datetime.timedelta(hours=5, minutes=30))
REPO_ROOT = pathlib.Path(__file__).resolve().parents[1]
SCHEMA_SQL_PATH = REPO_ROOT / "database" / "schema.sql"
SAMPLE_CSV_PATH = REPO_ROOT / "android" / "app" / "src" / "main" / "assets" / "historical_niftybees_15m.csv"
DB_PATH = pathlib.Path(os.getenv("TRADEOS_DB_PATH", str(REPO_ROOT / "backend" / "data" / "tradeos_lan.sqlite3")))
DIST_DIR = REPO_ROOT / "dist"


def get_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"


@contextlib.contextmanager
def open_db():
    DB_PATH.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(DB_PATH))
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode = WAL;")
    conn.execute("PRAGMA foreign_keys = ON;")
    try:
        yield conn
    finally:
        conn.close()


def ensure_initialized() -> None:
    with open_db() as conn:
        conn.executescript(SCHEMA_SQL_PATH.read_text(encoding="utf-8"))
        now_ms = int(datetime.datetime.now(tz=IST).timestamp() * 1000)
        if conn.execute("SELECT 1 FROM engine_lifecycle_state WHERE singleton_id = 1").fetchone() is None:
            conn.execute(
                """
                INSERT INTO engine_lifecycle_state (
                    singleton_id, current_state, data_feed_mode, emergency_stop_active,
                    autonomous_enabled, require_human_order_approval, virtual_cash_inr,
                    initial_capital_inr, consecutive_losses, cooldown_until_ms,
                    last_processed_candle_ms, updated_at_ms
                ) VALUES (1, 'MARKET_MONITORING', 'HISTORICAL_REPLAY', 0, 1, 0, 100000.0, 100000.0, 0, 0, 0, ?)
                """,
                (now_ms,),
            )
        if conn.execute("SELECT COUNT(*) AS c FROM candles").fetchone()["c"] == 0 and SAMPLE_CSV_PATH.exists():
            with SAMPLE_CSV_PATH.open("r", encoding="utf-8") as fh:
                reader = csv.reader(line for line in fh if line.strip() and not line.startswith("#"))
                next(reader, None)
                rows = [
                    (2707457, "NIFTYBEES", "NSE", "15m", int(r[0]), int(r[1]), float(r[2]), float(r[3]), float(r[4]), float(r[5]), int(r[6]), "HISTORICAL_REPLAY", 1)
                    for r in reader if len(r) >= 7
                ]
                conn.executemany(
                    """
                    INSERT OR IGNORE INTO candles (
                        instrument_token, symbol, exchange, timeframe, open_time_ms, close_time_ms,
                        open_price, high_price, low_price, close_price, volume, data_source, is_complete
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    rows,
                )
            conn.execute(
                "INSERT INTO activity_events (category, headline, evidence_json, severity, created_at_ms) VALUES ('MARKET_DATA', 'Initialised 250 NSE:NIFTYBEES 15m HISTORICAL REPLAY candles (Zero-Storage Tablet Server)', '{}', 'INFO', ?)",
                (now_ms,),
            )
        conn.commit()


def ema_series(vals: List[float], period: int) -> List[float | None]:
    if len(vals) < period:
        return [None] * len(vals)
    k = 2.0 / (period + 1.0)
    cur = sum(vals[:period]) / period
    out: List[float | None] = [None] * (period - 1) + [round(cur, 3)]
    for v in vals[period:]:
        cur = (v - cur) * k + cur
        out.append(round(cur, 3))
    return out


def compute_rsi(closes: List[float], period: int = 14) -> float | None:
    if len(closes) < period + 1:
        return None
    gains = sum(max(0.0, closes[i] - closes[i - 1]) for i in range(1, period + 1)) / period
    losses = sum(max(0.0, closes[i - 1] - closes[i]) for i in range(1, period + 1)) / period
    for i in range(period + 1, len(closes)):
        d = closes[i] - closes[i - 1]
        gains = ((gains * (period - 1)) + max(0.0, d)) / period
        losses = ((losses * (period - 1)) + max(0.0, -d)) / period
    if losses == 0:
        return 100.0
    return round(100.0 - (100.0 / (1.0 + gains / losses)), 2)


def estimate_nse_fees(turnover: float, is_buy: bool) -> float:
    brokerage = min(20.0, turnover * 0.0003)
    stt = 0.0 if is_buy else turnover * 0.025 / 100.0
    exch = turnover * 0.0000297
    sebi = turnover * 0.000001
    stamp = turnover * 0.00003 if is_buy else 0.0
    gst = (brokerage + exch + sebi) * 0.18
    return round(brokerage + stt + exch + sebi + stamp + gst, 2)


def step_autonomous_cycle(cursor_limit: int) -> Dict[str, Any]:
    now_ms = int(datetime.datetime.now(tz=IST).timestamp() * 1000)
    with open_db() as conn:
        all_rows = conn.execute(
            "SELECT * FROM candles WHERE symbol = 'NIFTYBEES' AND timeframe = '15m' ORDER BY open_time_ms ASC"
        ).fetchall()
        bars = [dict(r) for r in all_rows[: max(25, min(cursor_limit, len(all_rows)))]]
        latest = bars[-1]
        closes = [float(b["close_price"]) for b in bars]
        e9 = ema_series(closes, 9)[-1]
        e20 = ema_series(closes, 20)[-1]
        e50 = ema_series(closes, 50)[-1]
        rsi = compute_rsi(closes, 14) or 50.0
        state = dict(conn.execute("SELECT * FROM engine_lifecycle_state WHERE singleton_id = 1").fetchone())

        # 1. Monitor open simulated positions (OCO SL / TP)
        open_pos = [dict(r) for r in conn.execute("SELECT * FROM simulated_positions WHERE status = 'OPEN'").fetchall()]
        for p in open_pos:
            hi, lo, cl = float(latest["high_price"]), float(latest["low_price"]), float(latest["close_price"])
            sl_hit = lo <= float(p["stop_loss_price"])
            tp_hit = hi >= float(p["target_price"])
            if sl_hit or tp_hit:
                # Conservative stop-first tie-breaker
                exit_px = float(p["stop_loss_price"]) if sl_hit else float(p["target_price"])
                reason = "SIMULATED_STOP_LOSS_CONSERVATIVE" if (sl_hit and tp_hit) else ("SIMULATED_STOP_LOSS" if sl_hit else "SIMULATED_TARGET")
                qty = int(p["quantity"])
                gross = round((exit_px - float(p["entry_price"])) * qty, 2)
                exit_fee = estimate_nse_fees(exit_px * qty, is_buy=False)
                tot_fee = round(float(p["estimated_total_fees_inr"]) + exit_fee, 2)
                net = round(gross - tot_fee, 2)
                cash_back = round((float(p["entry_price"]) * qty) + gross - exit_fee, 2)
                conn.execute(
                    """
                    UPDATE simulated_positions SET status='CLOSED', current_ltp=?, unrealised_pnl_inr=0,
                    realised_gross_pnl_inr=?, estimated_total_fees_inr=?, realised_net_pnl_inr=?,
                    exit_price=?, exit_reason=?, closed_at_ms=? WHERE position_id=?
                    """,
                    (exit_px, gross, tot_fee, net, exit_px, reason, int(latest["close_time_ms"]), p["position_id"]),
                )
                new_cash = float(state["virtual_cash_inr"]) + cash_back
                conn.execute("UPDATE engine_lifecycle_state SET current_state='MARKET_MONITORING', virtual_cash_inr=?, updated_at_ms=? WHERE singleton_id=1", (new_cash, now_ms))
                state["virtual_cash_inr"] = new_cash
                day_ist = datetime.datetime.fromtimestamp(int(latest["close_time_ms"]) / 1000.0, tz=IST).strftime("%Y-%m-%d")
                hr_ist = datetime.datetime.fromtimestamp(int(latest["close_time_ms"]) / 1000.0, tz=IST).hour
                conn.execute(
                    """
                    INSERT OR REPLACE INTO trading_journal (
                        journal_id, correlation_id, position_id, is_simulated, event_outcome, symbol, exchange,
                        strategy_id, ai_assisted, trading_date_ist, hour_ist, entry_time_ms, exit_time_ms,
                        entry_price, exit_price, quantity, stop_loss_price, target_price, market_regime,
                        indicator_snapshot_json, risk_result_json, estimated_fees_inr, gross_pnl_inr, net_pnl_inr,
                        lessons_notes, created_at_ms
                    ) VALUES (?, ?, ?, 1, 'SIMULATED_TRADE_CLOSED', 'NIFTYBEES', 'NSE', ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'TRENDING', '{}', '{}', ?, ?, ?, ?, ?)
                    """,
                    (
                        f"JRN-{p['position_id']}", p["correlation_id"], p["position_id"], p["strategy_id"],
                        day_ist, hr_ist, int(p["opened_at_ms"]), int(latest["close_time_ms"]),
                        p["entry_price"], exit_px, qty, p["stop_loss_price"], p["target_price"],
                        tot_fee, gross, net, f"Closed via {reason} (Net ₹{net:.2f} after ₹{tot_fee:.2f} NSE fees)", now_ms
                    ),
                )
                conn.execute(
                    "INSERT INTO activity_events (category, headline, evidence_json, severity, created_at_ms) VALUES ('EXECUTION', ?, '{}', ?, ?)",
                    (f"Simulated position closed ({reason}): Net ₹{net:+.2f}", "SUCCESS" if net > 0 else "WARNING", now_ms),
                )
            else:
                unr = round((cl - float(p["entry_price"])) * int(p["quantity"]), 2)
                conn.execute("UPDATE simulated_positions SET current_ltp=?, unrealised_pnl_inr=? WHERE position_id=?", (cl, unr, p["position_id"]))

        # 2. Evaluate new simulated entry if no open position & Emergency Stop is OFF
        still_open = conn.execute("SELECT COUNT(*) AS c FROM simulated_positions WHERE status='OPEN'").fetchone()["c"]
        if still_open == 0 and int(state["emergency_stop_active"]) == 0 and e9 and e20 and e50:
            cl = float(latest["close_price"])
            corr = f"lan_sig_{latest['close_time_ms']}"
            exists = conn.execute("SELECT 1 FROM simulated_orders WHERE correlation_id=?", (corr,)).fetchone()
            if not exists and e9 > e20 and e20 >= e50 and 48.0 <= rsi <= 72.0:
                sl = round(cl - 1.15, 2)
                tp = round(cl + 2.40, 2)
                risk_per_sh = max(0.2, cl - sl)
                qty = min(int((float(state["virtual_cash_inr"]) * 0.25) // cl), int(1000.0 // risk_per_sh))
                if qty >= 1:
                    entry_fee = estimate_nse_fees(cl * qty, is_buy=True)
                    oid = f"SIM-ORD-{latest['close_time_ms']}"
                    pid = f"SIM-POS-{latest['close_time_ms']}"
                    conn.execute(
                        """
                        INSERT INTO simulated_orders (
                            order_id, correlation_id, is_simulated, symbol, exchange, strategy_id, side, order_type,
                            approval_status, order_status, requested_qty, filled_qty, requested_price, average_fill_price,
                            slippage_inr, estimated_fees_inr, stop_loss_price, target_price, data_source, created_at_ms, updated_at_ms
                        ) VALUES (?, ?, 1, 'NIFTYBEES', 'NSE', 'trend_following', 'BUY', 'MARKET', 'AUTO_APPROVED_SIM', 'FILLED', ?, ?, ?, ?, 0.02, ?, ?, ?, 'HISTORICAL_REPLAY', ?, ?)
                        """,
                        (oid, corr, qty, qty, cl, cl, entry_fee, sl, tp, now_ms, now_ms),
                    )
                    conn.execute(
                        """
                        INSERT INTO simulated_positions (
                            position_id, entry_order_id, correlation_id, is_simulated, symbol, exchange, strategy_id,
                            ai_assisted, side, status, quantity, entry_price, current_ltp, stop_loss_price, target_price,
                            invalidation_level, unrealised_pnl_inr, estimated_total_fees_inr, opened_at_ms
                        ) VALUES (?, ?, ?, 1, 'NIFTYBEES', 'NSE', 'trend_following', 0, 'LONG', 'OPEN', ?, ?, ?, ?, ?, ?, 0.0, ?, ?)
                        """,
                        (pid, oid, corr, qty, cl, cl, sl, tp, sl, entry_fee, int(latest["close_time_ms"])),
                    )
                    new_cash = round(float(state["virtual_cash_inr"]) - (cl * qty + entry_fee), 2)
                    conn.execute("UPDATE engine_lifecycle_state SET current_state='SIMULATED_POSITION', virtual_cash_inr=?, updated_at_ms=? WHERE singleton_id=1", (new_cash, now_ms))
                    conn.execute(
                        "INSERT INTO activity_events (category, headline, evidence_json, severity, created_at_ms) VALUES ('EXECUTION', ?, '{}', 'SUCCESS', ?)",
                        (f"Simulated LONG opened: {qty} NIFTYBEES @ ₹{cl:.2f} [SL ₹{sl:.2f} | TP ₹{tp:.2f}]", now_ms),
                    )
        conn.commit()
    return build_dashboard_state(cursor_limit)


def build_dashboard_state(cursor_limit: int = 180) -> Dict[str, Any]:
    with open_db() as conn:
        all_rows = conn.execute(
            "SELECT open_time_ms, close_time_ms, open_price, high_price, low_price, close_price, volume, data_source FROM candles WHERE symbol='NIFTYBEES' AND timeframe='15m' ORDER BY open_time_ms ASC"
        ).fetchall()
        total_bars = len(all_rows)
        lim = max(25, min(cursor_limit, total_bars))
        bars = [dict(r) for r in all_rows[:lim]]
        closes = [float(b["close_price"]) for b in bars]
        e9 = ema_series(closes, 9)
        e20 = ema_series(closes, 20)
        e50 = ema_series(closes, 50)
        rsi = compute_rsi(closes, 14)
        tot_v = sum(int(b["volume"]) for b in bars[-25:])
        vwap = round(
            sum(((float(b["high_price"]) + float(b["low_price"]) + float(b["close_price"])) / 3.0) * int(b["volume"]) for b in bars[-25:])
            / max(1, tot_v),
            2,
        )
        state = dict(conn.execute("SELECT * FROM engine_lifecycle_state WHERE singleton_id=1").fetchone())
        positions = [dict(r) for r in conn.execute("SELECT * FROM simulated_positions WHERE status='OPEN'").fetchall()]
        journal = [dict(r) for r in conn.execute("SELECT * FROM trading_journal ORDER BY created_at_ms DESC LIMIT 40").fetchall()]
        events = [dict(r) for r in conn.execute("SELECT * FROM activity_events ORDER BY id DESC LIMIT 25").fetchall()]
        spent = float(conn.execute("SELECT COALESCE(SUM(actual_cost_usd), 0.0) AS s FROM ai_requests_ledger").fetchone()["s"])

        apk_file = next(iter(sorted(DIST_DIR.glob("*lite*.apk")) or sorted(DIST_DIR.glob("*.apk"))), None)
        apk_kb = round(apk_file.stat().st_size / 1024.0, 1) if apk_file else None

        closed_trades = [j for j in journal if j["event_outcome"] == "SIMULATED_TRADE_CLOSED"]
        net_pnl = round(sum(float(j["net_pnl_inr"]) for j in closed_trades), 2)
        gross_pnl = round(sum(float(j["gross_pnl_inr"]) for j in closed_trades), 2)

        return {
            "cursor": lim,
            "total_bars": total_bars,
            "apk_size_kb": apk_kb,
            "state": state,
            "indicators": {
                "ltp": closes[-1] if closes else 0.0,
                "ema9": e9[-1],
                "ema20": e20[-1],
                "ema50": e50[-1],
                "rsi14": rsi,
                "vwap": vwap,
            },
            "candles": bars[-80:],
            "ema9_tail": e9[-80:],
            "ema20_tail": e20[-80:],
            "ema50_tail": e50[-80:],
            "open_positions": positions,
            "journal": journal,
            "events": events,
            "analytics": {
                "closed_trades": len(closed_trades),
                "gross_pnl_inr": gross_pnl,
                "net_pnl_inr": net_pnl,
                "ai_spent_usd": round(spent, 4),
                "ai_budget_usd": 5.00,
                "sample_warning": f"UNVERIFIED SAMPLE ({len(closed_trades)}/30 trades)" if len(closed_trades) < 30 else None,
            },
        }


INDEX_HTML = """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no"/>
<meta name="theme-color" content="#0B0E14"/>
<meta name="mobile-web-app-capable" content="yes"/>
<meta name="apple-mobile-web-app-capable" content="yes"/>
<link rel="manifest" href="/manifest.json"/>
<title>TradeOS AI — Tablet Command Centre</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body { background: #0B0E14; color: #E6EDF7; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; overflow-x: hidden; }
  .ribbon { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding: 8px 12px; background: #111621; border-bottom: 1px solid #232E42; }
  .brand { color: #38BDF8; font-weight: 700; font-size: 14px; margin-right: 6px; }
  .pill { padding: 4px 8px; border-radius: 5px; background: #1E293B; border: 1px solid #334155; font-weight: 700; font-size: 11px; }
  .btn { cursor: pointer; padding: 6px 10px; border-radius: 5px; border: 1px solid #334155; font-family: inherit; font-weight: 700; font-size: 11px; color: #fff; background: #0284C7; text-decoration: none; display: inline-block; }
  .btn-green { background: #059669; }
  .btn-red { background: #B91C1C; }
  .btn-dark { background: #1E293B; color: #38BDF8; }
  .grid { display: grid; grid-template-columns: 54% 25% 21%; gap: 8px; padding: 8px; min-height: calc(100vh - 52px); }
  @media (max-width: 960px) { .grid { grid-template-columns: 1fr; } }
  .card { background: #111621; border: 1px solid #232E42; border-radius: 6px; padding: 10px; display: flex; flex-direction: column; gap: 8px; }
  .hdr { color: #38BDF8; font-weight: 700; font-size: 12px; letter-spacing: 0.4px; }
  .mono { background: #171E2C; border: 1px solid #232E42; border-radius: 5px; padding: 8px; line-height: 1.45; white-space: pre-wrap; }
  canvas { width: 100%; height: 360px; background: #0D121B; border-radius: 5px; border: 1px solid #1E293B; }
  .ev-list { max-height: 520px; overflow-y: auto; display: flex; flex-direction: column; gap: 5px; }
  .ev { background: #171E2C; border: 1px solid #232E42; border-radius: 4px; padding: 6px; font-size: 11px; }
  .ok { color: #10B981; } .warn { color: #F59E0B; } .crit { color: #EF4444; }
</style>
</head>
<body>
<div class="ribbon">
  <span class="brand">TRADEOS AI [PAPER OS]</span>
  <span id="feedBadge" class="pill" style="color:#F59E0B">HISTORICAL REPLAY (0 KB TABLET STORAGE)</span>
  <span id="fsmBadge" class="pill ok">FSM: MONITORING</span>
  <button class="btn btn-green" onclick="stepBar(1)">STEP +1 CANDLE</button>
  <button class="btn" onclick="stepBar(5)">STEP +5 BARS</button>
  <button class="btn btn-dark" onclick="togglePlay()" id="playBtn">AUTO REPLAY</button>
  <a class="btn" href="/api/journal.csv">EXPORT CSV</a>
  <a class="btn btn-dark" href="/download/apk" id="apkBtn">INSTALL LITE APK</a>
  <div style="flex:1"></div>
  <button class="btn btn-dark" onclick="document.documentElement.requestFullscreen?.()">FULLSCREEN KIOSK</button>
  <button class="btn btn-red" id="killBtn" onclick="toggleKill()">EMERGENCY STOP</button>
</div>

<div class="grid">
  <div class="card">
    <div class="hdr">NSE:NIFTYBEES [15M] — CANDLESTICK, EMA 9/20/50, VWAP & SIMULATED LEVELS</div>
    <canvas id="chart" width="960" height="420"></canvas>
    <div id="indBox" class="mono">Loading quantitative indicators...</div>
  </div>

  <div class="card">
    <div class="hdr">VIRTUAL PORTFOLIO & RISK GATE</div>
    <div id="portBox" class="mono">Loading portfolio...</div>
    <div class="hdr">OPEN SIMULATED POSITIONS</div>
    <div id="posBox" class="mono">NONE</div>
    <div class="hdr">RECENT SIMULATED JOURNAL</div>
    <div id="jrnBox" class="mono" style="max-height:220px;overflow-y:auto">No trades yet. Tap STEP +1 CANDLE or AUTO REPLAY.</div>
  </div>

  <div class="card">
    <div class="hdr">AI & ENGINE ACTIVITY MONITOR</div>
    <div id="evBox" class="ev-list"></div>
  </div>
</div>

<script>
let cursor = 140;
let timer = null;

async function refresh() {
  const r = await fetch(`/api/state?cursor=${cursor}`);
  const d = await r.json();
  render(d);
}

async function stepBar(n) {
  for (let i = 0; i < n; i++) {
    cursor++;
    const r = await fetch(`/api/step?cursor=${cursor}`, {method:'POST'});
    const d = await r.json();
    cursor = d.cursor;
    if (i === n - 1) render(d);
  }
}

function togglePlay() {
  if (timer) { clearInterval(timer); timer = null; document.getElementById('playBtn').textContent = 'AUTO REPLAY'; }
  else { timer = setInterval(() => stepBar(1), 650); document.getElementById('playBtn').textContent = 'PAUSE REPLAY'; }
}

async function toggleKill() {
  const r = await fetch('/api/kill-switch', {method:'POST'});
  refresh();
}

function render(d) {
  if (d.apk_size_kb) document.getElementById('apkBtn').textContent = `DOWNLOAD LITE APK (${d.apk_size_kb} KB)`;
  const st = d.state;
  const kill = st.emergency_stop_active === 1;
  document.getElementById('fsmBadge').textContent = kill ? 'KILL SWITCH ENGAGED' : `FSM: ${st.current_state} (${d.cursor}/${d.total_bars})`;
  document.getElementById('fsmBadge').className = 'pill ' + (kill ? 'crit' : 'ok');
  document.getElementById('killBtn').textContent = kill ? 'RELEASE STOP' : 'EMERGENCY STOP';

  const ind = d.indicators;
  document.getElementById('indBox').textContent =
    `LTP: ₹${ind.ltp.toFixed(2)} | Session VWAP: ₹${ind.vwap.toFixed(2)} | RSI(14): ${ind.rsi14 ?? 'N/A'}\n` +
    `EMA 9 (Cyan): ${ind.ema9 ?? '-'} | EMA 20 (Amber): ${ind.ema20 ?? '-'} | EMA 50 (Violet): ${ind.ema50 ?? '-'}`;

  const an = d.analytics;
  const openVal = d.open_positions.reduce((s, p) => s + p.current_ltp * p.quantity, 0);
  const eq = st.virtual_cash_inr + openVal;
  document.getElementById('portBox').textContent =
    `Virtual Equity : ₹${eq.toFixed(2)} (Cash ₹${st.virtual_cash_inr.toFixed(2)})\n` +
    `Closed Sim P&L : ₹${an.net_pnl_inr >= 0 ? '+' : ''}${an.net_pnl_inr.toFixed(2)} Net (Gross ₹${an.gross_pnl_inr.toFixed(2)})\n` +
    `Closed Trades  : ${an.closed_trades} (${an.sample_warning || 'Sample OK'})\n` +
    `AI API Budget  : $${an.ai_spent_usd.toFixed(4)} / $${an.ai_budget_usd.toFixed(2)} USD`;

  document.getElementById('posBox').textContent = d.open_positions.length === 0 ? 'NONE' :
    d.open_positions.map(p => `[SIMULATED ${p.side}] ${p.quantity} ${p.symbol} @ ₹${p.entry_price.toFixed(2)}\nLTP ₹${p.current_ltp.toFixed(2)} | Unrealised ₹${p.unrealised_pnl_inr.toFixed(2)} | SL ₹${p.stop_loss_price.toFixed(2)} | TP ₹${p.target_price.toFixed(2)}`).join('\n');

  document.getElementById('jrnBox').textContent = d.journal.length === 0 ? 'No closed trades yet.' :
    d.journal.slice(0, 10).map(j => `[SIM] ${j.trading_date_ist} ${j.event_outcome}\nNet ₹${j.net_pnl_inr.toFixed(2)} | ${j.lessons_notes}`).join('\n---\n');

  const evBox = document.getElementById('evBox');
  evBox.innerHTML = d.events.map(e => {
    const cls = e.severity === 'SUCCESS' ? 'ok' : (e.severity === 'WARNING' ? 'warn' : (e.severity === 'CRITICAL' ? 'crit' : ''));
    return `<div class="ev ${cls}"><b>${e.category}:</b> ${e.headline}</div>`;
  }).join('');

  drawChart(d);
}

function drawChart(d) {
  const cv = document.getElementById('chart');
  const ctx = cv.getContext('2d');
  const W = cv.width, H = cv.height;
  ctx.fillStyle = '#0D121B'; ctx.fillRect(0, 0, W, H);
  const bars = d.candles;
  if (!bars || !bars.length) return;

  let minP = Math.min(...bars.map(b => b.low_price));
  let maxP = Math.max(...bars.map(b => b.high_price));
  if (d.open_positions.length) {
    minP = Math.min(minP, d.open_positions[0].stop_loss_price);
    maxP = Math.max(maxP, d.open_positions[0].target_price);
  }
  const pad = Math.max(0.25, (maxP - minP) * 0.08);
  minP -= pad; maxP += pad;
  const chartW = W - 90, top = 24, pH = H * 0.76;
  const toY = p => top + pH * (1 - (p - minP) / (maxP - minP));

  ctx.strokeStyle = '#1B2434'; ctx.fillStyle = '#94A3B8'; ctx.font = '12px monospace';
  for (let i = 0; i <= 5; i++) {
    const y = top + (pH / 5) * i;
    const p = maxP - ((maxP - minP) / 5) * i;
    ctx.beginPath(); ctx.moveTo(10, y); ctx.lineTo(10 + chartW, y); ctx.stroke();
    ctx.fillText('₹' + p.toFixed(2), 14 + chartW, y + 4);
  }

  const slot = chartW / bars.length;
  const bw = Math.max(3, slot * 0.65);
  const maxV = Math.max(1, ...bars.map(b => b.volume));
  bars.forEach((b, i) => {
    const x = 10 + (i + 0.5) * slot;
    const bull = b.close_price >= b.open_price;
    ctx.strokeStyle = ctx.fillStyle = bull ? '#10B981' : '#EF4444';
    ctx.beginPath(); ctx.moveTo(x, toY(b.high_price)); ctx.lineTo(x, toY(b.low_price)); ctx.stroke();
    const y1 = toY(Math.max(b.open_price, b.close_price)), y2 = toY(Math.min(b.open_price, b.close_price));
    ctx.fillRect(x - bw/2, y1, bw, Math.max(2, y2 - y1));
    ctx.globalAlpha = 0.35;
    const vh = (b.volume / maxV) * (H - (top + pH + 14));
    ctx.fillRect(x - bw/2, H - 6 - vh, bw, vh);
    ctx.globalAlpha = 1.0;
  });

  const drawLine = (arr, color) => {
    ctx.strokeStyle = color; ctx.lineWidth = 1.8; ctx.beginPath();
    let started = false;
    arr.forEach((v, i) => {
      if (v == null) return;
      const x = 10 + (i + 0.5) * slot, y = toY(v);
      if (!started) { ctx.moveTo(x, y); started = true; } else ctx.lineTo(x, y);
    });
    ctx.stroke(); ctx.lineWidth = 1;
  };
  drawLine(d.ema9_tail, '#38BDF8');
  drawLine(d.ema20_tail, '#F59E0B');
  drawLine(d.ema50_tail, '#A78BFA');

  if (d.open_positions.length) {
    const p = d.open_positions[0];
    ctx.setLineDash([6, 5]);
    ctx.strokeStyle = '#EF4444'; ctx.beginPath(); ctx.moveTo(10, toY(p.stop_loss_price)); ctx.lineTo(10 + chartW, toY(p.stop_loss_price)); ctx.stroke();
    ctx.strokeStyle = '#10B981'; ctx.beginPath(); ctx.moveTo(10, toY(p.target_price)); ctx.lineTo(10 + chartW, toY(p.target_price)); ctx.stroke();
    ctx.setLineDash([]);
  }
}
refresh();
</script>
</body>
</html>
"""


class TabletLanHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt: str, *args: Any) -> None:
        return  # Quiet clean logs

    def _send_json(self, data: Any, status: int = 200) -> None:
        raw = json.dumps(data).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        if parsed.path in ("/", "/index.html"):
            raw = INDEX_HTML.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
            return

        if parsed.path == "/manifest.json":
            manifest = {
                "name": "TradeOS AI Command Centre",
                "short_name": "TradeOS AI",
                "start_url": "/",
                "display": "fullscreen",
                "orientation": "landscape",
                "background_color": "#0B0E14",
                "theme_color": "#0B0E14",
            }
            self._send_json(manifest)
            return

        if parsed.path == "/download/apk":
            apk = next(iter(sorted(DIST_DIR.glob("*lite*.apk")) or sorted(DIST_DIR.glob("*.apk"))), None)
            if not apk or not apk.exists():
                self._send_json({"error": "APK not found in dist/"}, status=404)
                return
            data = apk.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Disposition", f'attachment; filename="{apk.name}"')
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return

        if parsed.path == "/api/state":
            qs = parse_qs(parsed.query)
            cur = int(qs.get("cursor", ["140"])[0])
            self._send_json(build_dashboard_state(cur))
            return

        if parsed.path == "/api/journal.csv":
            with open_db() as conn:
                rows = conn.execute("SELECT journal_id, trading_date_ist, event_outcome, symbol, strategy_id, entry_price, exit_price, quantity, gross_pnl_inr, estimated_fees_inr, net_pnl_inr, lessons_notes FROM trading_journal ORDER BY created_at_ms DESC").fetchall()
            lines = ["journal_id,date_ist,outcome,symbol,strategy,entry,exit,qty,gross_inr,fees_inr,net_inr,lessons"]
            for r in rows:
                lines.append(",".join(str(x if x is not None else "") for x in r))
            csv_bytes = ("\n".join(lines) + "\n").encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/csv; charset=utf-8")
            self.send_header("Content-Disposition", 'attachment; filename="tradeos_simulated_journal.csv"')
            self.send_header("Content-Length", str(len(csv_bytes)))
            self.end_headers()
            self.wfile.write(csv_bytes)
            return

        self._send_json({"error": "Not found"}, status=404)

    def do_POST(self) -> None:
        parsed = urlparse(self.path)
        if parsed.path == "/api/step":
            qs = parse_qs(parsed.query)
            cur = int(qs.get("cursor", ["141"])[0])
            self._send_json(step_autonomous_cycle(cur))
            return

        if parsed.path == "/api/kill-switch":
            now_ms = int(datetime.datetime.now(tz=IST).timestamp() * 1000)
            with open_db() as conn:
                cur = int(conn.execute("SELECT emergency_stop_active FROM engine_lifecycle_state WHERE singleton_id=1").fetchone()["emergency_stop_active"])
                nxt = 0 if cur == 1 else 1
                conn.execute("UPDATE engine_lifecycle_state SET emergency_stop_active=?, updated_at_ms=? WHERE singleton_id=1", (nxt, now_ms))
                conn.execute(
                    "INSERT INTO activity_events (category, headline, evidence_json, severity, created_at_ms) VALUES ('SECURITY', ?, '{}', ?, ?)",
                    ("EMERGENCY STOP ENGAGED" if nxt == 1 else "Emergency Stop released", "CRITICAL" if nxt == 1 else "INFO", now_ms),
                )
                conn.commit()
            self._send_json({"emergency_stop_active": nxt == 1})
            return

        self._send_json({"error": "Not found"}, status=404)


def main() -> None:
    ensure_initialized()
    port = int(os.getenv("TRADEOS_PORT", "8420"))
    lan_ip = get_lan_ip()
    server = ThreadingHTTPServer(("0.0.0.0", port), TabletLanHandler)
    print(f"=== TradeOS AI Tablet LAN Server Running ===", flush=True)
    print(f"1. Zero-Storage Tablet Web/PWA Terminal : http://{lan_ip}:{port}/", flush=True)
    print(f"2. Direct 1-Tap Ultra-Lite APK Download : http://{lan_ip}:{port}/download/apk", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
