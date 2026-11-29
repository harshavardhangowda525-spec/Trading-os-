"""
Automated Unit & Security Tests for the Read-Only TradeOS MCP Server & Database Schema (Sections 18, 19, 21).
Runs on pure Python 3.12 unittest with real SQLite enforcement.
"""
from __future__ import annotations

import contextlib
import csv
import datetime
import json
import pathlib
import sqlite3
import tempfile
import unittest

from backend.mcp_server.tradeos_mcp_server import TradeOsReadOnlyMcpServer, open_readonly_db

IST = datetime.timezone(datetime.timedelta(hours=5, minutes=30))
REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
SCHEMA_SQL = (REPO_ROOT / "database" / "schema.sql").read_text(encoding="utf-8")
SAMPLE_CSV = REPO_ROOT / "android" / "app" / "src" / "main" / "assets" / "historical_niftybees_15m.csv"


class TestTradeOsMcpAndSecurity(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp_dir = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.db_path = pathlib.Path(self.tmp_dir.name) / "test_tradeos.sqlite3"
        with contextlib.closing(sqlite3.connect(str(self.db_path))) as conn:
            conn.executescript(SCHEMA_SQL)
            now_ms = 1_764_215_700_000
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
            conn.execute(
                "INSERT INTO security_audit_logs (actor, action, status, redacted_detail, created_at_ms) VALUES ('TEST', 'PUT', 'OK', 'sk-ant-***', ?)",
                (now_ms,),
            )
            with SAMPLE_CSV.open("r", encoding="utf-8") as fh:
                reader = csv.reader(line for line in fh if line.strip() and not line.startswith("#"))
                next(reader, None)
                for cols in reader:
                    conn.execute(
                        """
                        INSERT INTO candles (
                            instrument_token, symbol, exchange, timeframe, open_time_ms, close_time_ms,
                            open_price, high_price, low_price, close_price, volume, data_source, is_complete
                        ) VALUES (2707457, 'NIFTYBEES', 'NSE', '15m', ?, ?, ?, ?, ?, ?, ?, 'HISTORICAL_REPLAY', 1)
                        """,
                        (int(cols[0]), int(cols[1]), float(cols[2]), float(cols[3]), float(cols[4]), float(cols[5]), int(cols[6])),
                    )
            conn.commit()
        self.mcp = TradeOsReadOnlyMcpServer(db_path=self.db_path)

    def tearDown(self) -> None:
        self.tmp_dir.cleanup()

    def test_mcp_exposes_only_seven_readonly_tools(self) -> None:
        resp = self.mcp.handle_jsonrpc({"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
        tools = resp["result"]["tools"]
        names = {t["name"] for t in tools}
        expected = {
            "get_market_snapshot",
            "read_completed_candles",
            "get_technical_indicators",
            "read_simulated_positions",
            "get_journal_entries",
            "get_performance_report",
            "inspect_system_status",
        }
        self.assertEqual(names, expected)
        for name in names:
            self.assertNotIn("order", name)
            self.assertNotIn("shell", name)
            self.assertNotIn("secret", name)

    def test_mcp_tools_return_accurate_indicators_and_status(self) -> None:
        ind = self.mcp.call_tool("get_technical_indicators", {"symbol": "NIFTYBEES", "timeframe": "15m"})
        self.assertEqual(ind["symbol"], "NIFTYBEES")
        self.assertIsNotNone(ind["ema_9"])
        self.assertIsNotNone(ind["ema_200"])
        self.assertIsNotNone(ind["rsi_14"])

        status_res = self.mcp.call_tool("inspect_system_status", {})
        self.assertFalse(status_res["real_money_execution_exposed"])
        self.assertFalse(status_res["credentials_exposed"])

        perf = self.mcp.call_tool("get_performance_report", {})
        self.assertFalse(perf["statistically_sufficient_sample"])
        self.assertIn("insufficient", perf["warning"].lower())

    def test_readonly_authorizer_blocks_writes_and_audit_log_access(self) -> None:
        with contextlib.closing(open_readonly_db(self.db_path)) as ro_conn:
            with self.assertRaises(sqlite3.DatabaseError):
                ro_conn.execute("DELETE FROM candles;")
            with self.assertRaises(sqlite3.DatabaseError):
                ro_conn.execute("SELECT * FROM security_audit_logs;")

    def test_schema_forbids_non_simulated_orders(self) -> None:
        with contextlib.closing(sqlite3.connect(str(self.db_path))) as rw_conn:
            with self.assertRaises(sqlite3.IntegrityError):
                rw_conn.execute(
                    """
                    INSERT INTO simulated_orders (
                        order_id, correlation_id, is_simulated, symbol, exchange, strategy_id, side, order_type,
                        approval_status, order_status, requested_qty, filled_qty, requested_price,
                        slippage_inr, estimated_fees_inr, stop_loss_price, target_price, data_source, created_at_ms, updated_at_ms
                    ) VALUES ('LIVE_BAD', 'C1', 0, 'NIFTYBEES', 'NSE', 'trend_following', 'BUY', 'MARKET',
                              'AUTO_APPROVED_SIM', 'PENDING', 1, 0, 270.0, 0.0, 0.0, 268.0, 274.0, 'ZERODHA_LIVE', 1, 1)
                    """
                )


if __name__ == "__main__":
    unittest.main()
