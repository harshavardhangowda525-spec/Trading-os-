-- ============================================================================
-- TradeOS AI — Canonical SQLite Persistence Schema (WAL Mode, API 27+ & FastAPI)
-- Enforces SIMULATED-ONLY execution invariants, deterministic state restoration,
-- strict Anthropic USD budget tracking, and immutable audit logging.
-- ============================================================================

PRAGMA journal_mode = WAL;
PRAGMA foreign_keys = ON;
PRAGMA synchronous = NORMAL;

-- 1. System Configuration & Budget Guard State
CREATE TABLE IF NOT EXISTS system_config (
    config_key TEXT PRIMARY KEY NOT NULL,
    config_value TEXT NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

-- 2. Resolved Instrument Metadata (Dynamic Zerodha Kite discovery for NSE:NIFTYBEES)
CREATE TABLE IF NOT EXISTS instruments (
    instrument_token INTEGER PRIMARY KEY NOT NULL,
    exchange_token INTEGER NOT NULL,
    tradingsymbol TEXT NOT NULL,
    exchange TEXT NOT NULL,
    name TEXT NOT NULL,
    tick_size REAL NOT NULL DEFAULT 0.01,
    lot_size INTEGER NOT NULL DEFAULT 1,
    instrument_type TEXT NOT NULL DEFAULT 'EQ',
    resolved_at_ms INTEGER NOT NULL,
    source TEXT NOT NULL CHECK (source IN ('ZERODHA_LIVE', 'CACHED_VERIFIED', 'HISTORICAL_OFFLINE'))
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_instruments_exchange_symbol
    ON instruments(exchange, tradingsymbol);

-- 3. Completed Multi-Timeframe OHLCV Candlesticks (5m, 15m, 30m, 1h, 1D)
CREATE TABLE IF NOT EXISTS candles (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    instrument_token INTEGER NOT NULL,
    symbol TEXT NOT NULL,
    exchange TEXT NOT NULL,
    timeframe TEXT NOT NULL CHECK (timeframe IN ('5m', '15m', '30m', '1h', '1d')),
    open_time_ms INTEGER NOT NULL,
    close_time_ms INTEGER NOT NULL,
    open_price REAL NOT NULL CHECK (open_price > 0),
    high_price REAL NOT NULL CHECK (high_price >= open_price AND high_price >= close_price AND high_price >= low_price),
    low_price REAL NOT NULL CHECK (low_price > 0 AND low_price <= open_price AND low_price <= close_price),
    close_price REAL NOT NULL CHECK (close_price > 0),
    volume INTEGER NOT NULL CHECK (volume >= 0),
    data_source TEXT NOT NULL CHECK (data_source IN ('ZERODHA_LIVE', 'ZERODHA_HISTORICAL', 'HISTORICAL_REPLAY')),
    is_complete INTEGER NOT NULL DEFAULT 1 CHECK (is_complete IN (0, 1)),
    UNIQUE(symbol, exchange, timeframe, open_time_ms)
);
CREATE INDEX IF NOT EXISTS idx_candles_lookup
    ON candles(symbol, exchange, timeframe, open_time_ms DESC);

-- 4. Cached Quantitative Indicator Snapshots
CREATE TABLE IF NOT EXISTS indicator_snapshots (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    symbol TEXT NOT NULL,
    timeframe TEXT NOT NULL,
    candle_close_time_ms INTEGER NOT NULL,
    regime TEXT NOT NULL CHECK (regime IN ('TRENDING', 'RANGING', 'HIGH_VOLATILITY', 'LOW_VOLATILITY', 'UNCERTAIN')),
    trend_direction TEXT NOT NULL CHECK (trend_direction IN ('BULLISH', 'BEARISH', 'NEUTRAL')),
    ema_9 REAL,
    ema_20 REAL,
    ema_50 REAL,
    ema_200 REAL,
    sma_20 REAL,
    rsi_14 REAL,
    macd_line REAL,
    macd_signal REAL,
    macd_hist REAL,
    vwap REAL,
    atr_14 REAL,
    bb_upper REAL,
    bb_middle REAL,
    bb_lower REAL,
    relative_volume REAL,
    trend_strength REAL,
    support_zones_json TEXT NOT NULL,
    resistance_zones_json TEXT NOT NULL,
    structure_json TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL,
    UNIQUE(symbol, timeframe, candle_close_time_ms)
);

-- 5. Deterministic Trade Lifecycle State Machine (Singleton Active Engine Row + History)
CREATE TABLE IF NOT EXISTS engine_lifecycle_state (
    singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    current_state TEXT NOT NULL CHECK (
        current_state IN (
            'MARKET_MONITORING',
            'SIGNAL_DETECTED',
            'AI_REVIEW',
            'RISK_VALIDATION',
            'SIMULATED_ORDER',
            'SIMULATED_POSITION',
            'EXIT',
            'JOURNAL',
            'PERFORMANCE_REVIEW'
        )
    ),
    active_correlation_id TEXT,
    active_position_id TEXT,
    active_order_id TEXT,
    data_feed_mode TEXT NOT NULL CHECK (data_feed_mode IN ('ZERODHA_LIVE', 'HISTORICAL_REPLAY', 'OFFLINE_PAUSED')),
    emergency_stop_active INTEGER NOT NULL DEFAULT 0 CHECK (emergency_stop_active IN (0, 1)),
    autonomous_enabled INTEGER NOT NULL DEFAULT 1 CHECK (autonomous_enabled IN (0, 1)),
    require_human_order_approval INTEGER NOT NULL DEFAULT 0 CHECK (require_human_order_approval IN (0, 1)),
    virtual_cash_inr REAL NOT NULL,
    initial_capital_inr REAL NOT NULL,
    consecutive_losses INTEGER NOT NULL DEFAULT 0,
    cooldown_until_ms INTEGER NOT NULL DEFAULT 0,
    last_processed_candle_ms INTEGER NOT NULL DEFAULT 0,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS lifecycle_transitions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    correlation_id TEXT NOT NULL,
    from_state TEXT NOT NULL,
    to_state TEXT NOT NULL,
    reason TEXT NOT NULL,
    evidence_json TEXT NOT NULL,
    transitioned_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_transitions_time
    ON lifecycle_transitions(transitioned_at_ms DESC);

-- 6. Versioned Strategy Configurations (Human-Reviewed Activation Only)
CREATE TABLE IF NOT EXISTS strategy_versions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    strategy_id TEXT NOT NULL,
    version_number INTEGER NOT NULL,
    display_name TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('APPROVED_ACTIVE', 'DISABLED', 'PROPOSED_HYPOTHESIS', 'REJECTED')),
    compatible_regimes_json TEXT NOT NULL,
    parameters_json TEXT NOT NULL,
    assumptions_doc TEXT NOT NULL,
    proposed_by TEXT NOT NULL CHECK (proposed_by IN ('SYSTEM_DEFAULT', 'USER', 'AI_HYPOTHESIS')),
    reviewed_by_user INTEGER NOT NULL DEFAULT 0 CHECK (reviewed_by_user IN (0, 1)),
    created_at_ms INTEGER NOT NULL,
    UNIQUE(strategy_id, version_number)
);

-- 7. Anthropic Claude AI Requests & Spend Ledger (Hard USD Budget Enforcement)
CREATE TABLE IF NOT EXISTS ai_requests_ledger (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    request_hash TEXT NOT NULL,
    trigger_reason TEXT NOT NULL,
    model_id TEXT NOT NULL,
    symbol TEXT NOT NULL,
    timeframe TEXT NOT NULL,
    candle_timestamp_ms INTEGER NOT NULL,
    input_tokens INTEGER NOT NULL CHECK (input_tokens >= 0),
    output_tokens INTEGER NOT NULL CHECK (output_tokens >= 0),
    estimated_cost_usd REAL NOT NULL CHECK (estimated_cost_usd >= 0),
    actual_cost_usd REAL NOT NULL CHECK (actual_cost_usd >= 0),
    cache_hit INTEGER NOT NULL DEFAULT 0 CHECK (cache_hit IN (0, 1)),
    validation_status TEXT NOT NULL CHECK (validation_status IN ('VALID', 'REJECTED_SCHEMA', 'REJECTED_STALE', 'REJECTED_INCONSISTENT', 'API_ERROR', 'BUDGET_SUSPENDED')),
    structured_response_json TEXT,
    error_message TEXT,
    trading_date_ist TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ai_ledger_date ON ai_requests_ledger(trading_date_ist);
CREATE INDEX IF NOT EXISTS idx_ai_ledger_hash ON ai_requests_ledger(request_hash);

-- 8. Simulated Orders (Hard CHECK enforcing is_simulated = 1; NO live orders)
CREATE TABLE IF NOT EXISTS simulated_orders (
    order_id TEXT PRIMARY KEY NOT NULL,
    correlation_id TEXT NOT NULL UNIQUE,
    is_simulated INTEGER NOT NULL DEFAULT 1 CHECK (is_simulated = 1),
    symbol TEXT NOT NULL,
    exchange TEXT NOT NULL,
    strategy_id TEXT NOT NULL,
    side TEXT NOT NULL CHECK (side IN ('BUY', 'SELL')),
    order_type TEXT NOT NULL CHECK (order_type IN ('MARKET', 'LIMIT', 'STOP_LOSS', 'TARGET')),
    approval_status TEXT NOT NULL CHECK (approval_status IN ('AUTO_APPROVED_SIM', 'PENDING_HUMAN_REVIEW', 'HUMAN_APPROVED_SIM', 'HUMAN_REJECTED', 'RISK_REJECTED')),
    order_status TEXT NOT NULL CHECK (order_status IN ('PENDING', 'PARTIALLY_FILLED', 'FILLED', 'CANCELLED', 'REJECTED')),
    requested_qty INTEGER NOT NULL CHECK (requested_qty > 0),
    filled_qty INTEGER NOT NULL DEFAULT 0 CHECK (filled_qty >= 0 AND filled_qty <= requested_qty),
    requested_price REAL NOT NULL CHECK (requested_price > 0),
    average_fill_price REAL,
    slippage_inr REAL NOT NULL DEFAULT 0.0,
    estimated_fees_inr REAL NOT NULL DEFAULT 0.0,
    stop_loss_price REAL NOT NULL CHECK (stop_loss_price > 0),
    target_price REAL NOT NULL CHECK (target_price > 0),
    data_source TEXT NOT NULL,
    rejection_reason TEXT,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

-- 9. Simulated Positions (Hard CHECK enforcing is_simulated = 1)
CREATE TABLE IF NOT EXISTS simulated_positions (
    position_id TEXT PRIMARY KEY NOT NULL,
    entry_order_id TEXT NOT NULL,
    correlation_id TEXT NOT NULL,
    is_simulated INTEGER NOT NULL DEFAULT 1 CHECK (is_simulated = 1),
    symbol TEXT NOT NULL,
    exchange TEXT NOT NULL,
    strategy_id TEXT NOT NULL,
    ai_assisted INTEGER NOT NULL DEFAULT 0 CHECK (ai_assisted IN (0, 1)),
    side TEXT NOT NULL CHECK (side IN ('LONG', 'SHORT')),
    status TEXT NOT NULL CHECK (status IN ('OPEN', 'CLOSED')),
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    entry_price REAL NOT NULL CHECK (entry_price > 0),
    current_ltp REAL NOT NULL CHECK (current_ltp > 0),
    stop_loss_price REAL NOT NULL CHECK (stop_loss_price > 0),
    target_price REAL NOT NULL CHECK (target_price > 0),
    invalidation_level REAL NOT NULL,
    unrealised_pnl_inr REAL NOT NULL DEFAULT 0.0,
    realised_gross_pnl_inr REAL NOT NULL DEFAULT 0.0,
    estimated_total_fees_inr REAL NOT NULL DEFAULT 0.0,
    realised_net_pnl_inr REAL NOT NULL DEFAULT 0.0,
    exit_price REAL,
    exit_reason TEXT,
    opened_at_ms INTEGER NOT NULL,
    closed_at_ms INTEGER
);
CREATE INDEX IF NOT EXISTS idx_positions_status ON simulated_positions(status, opened_at_ms DESC);

-- 10. Comprehensive Simulated Trading Journal (Executed & Rejected Signals)
CREATE TABLE IF NOT EXISTS trading_journal (
    journal_id TEXT PRIMARY KEY NOT NULL,
    correlation_id TEXT NOT NULL,
    position_id TEXT,
    is_simulated INTEGER NOT NULL DEFAULT 1 CHECK (is_simulated = 1),
    event_outcome TEXT NOT NULL CHECK (event_outcome IN ('SIMULATED_TRADE_CLOSED', 'SIGNAL_REJECTED_RISK', 'SIGNAL_REJECTED_AI', 'HUMAN_REJECTED')),
    symbol TEXT NOT NULL,
    exchange TEXT NOT NULL,
    strategy_id TEXT NOT NULL,
    ai_assisted INTEGER NOT NULL DEFAULT 0 CHECK (ai_assisted IN (0, 1)),
    trading_date_ist TEXT NOT NULL,
    hour_ist INTEGER NOT NULL,
    entry_time_ms INTEGER NOT NULL,
    exit_time_ms INTEGER,
    entry_price REAL,
    exit_price REAL,
    quantity INTEGER,
    stop_loss_price REAL,
    target_price REAL,
    market_regime TEXT NOT NULL,
    indicator_snapshot_json TEXT NOT NULL,
    ai_interpretation_json TEXT,
    risk_result_json TEXT NOT NULL,
    estimated_fees_inr REAL NOT NULL DEFAULT 0.0,
    gross_pnl_inr REAL NOT NULL DEFAULT 0.0,
    net_pnl_inr REAL NOT NULL DEFAULT 0.0,
    chart_snapshot_path TEXT,
    errors_text TEXT,
    lessons_notes TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_journal_date ON trading_journal(trading_date_ist DESC, created_at_ms DESC);

-- 11. AI & Engine Chronological Activity Monitor
CREATE TABLE IF NOT EXISTS activity_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    correlation_id TEXT,
    category TEXT NOT NULL CHECK (category IN ('MARKET_DATA', 'CANDLE', 'QUANT', 'STRUCTURE', 'STRATEGY', 'AI', 'RISK', 'EXECUTION', 'LIFECYCLE', 'SECURITY', 'ERROR')),
    headline TEXT NOT NULL,
    evidence_json TEXT NOT NULL,
    severity TEXT NOT NULL CHECK (severity IN ('INFO', 'SUCCESS', 'WARNING', 'CRITICAL')),
    created_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_activity_created ON activity_events(created_at_ms DESC);

-- 12. End-of-Day Intelligence Reports
CREATE TABLE IF NOT EXISTS eod_reports (
    report_id TEXT PRIMARY KEY NOT NULL,
    trading_date_ist TEXT NOT NULL UNIQUE,
    symbol TEXT NOT NULL,
    market_behaviour_summary TEXT NOT NULL,
    total_simulated_trades INTEGER NOT NULL,
    gross_pnl_inr REAL NOT NULL,
    net_pnl_inr REAL NOT NULL,
    strategy_breakdown_json TEXT NOT NULL,
    missed_opportunities_json TEXT NOT NULL,
    false_signals_json TEXT NOT NULL,
    risk_effectiveness_json TEXT NOT NULL,
    ai_accuracy_score REAL,
    api_spend_usd REAL NOT NULL,
    technical_failures_json TEXT NOT NULL,
    proposed_backtest_hypotheses_json TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL
);

-- 13. Security & Credential Audit Logs (Redacted — NEVER stores secret values)
CREATE TABLE IF NOT EXISTS security_audit_logs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    actor TEXT NOT NULL,
    action TEXT NOT NULL,
    status TEXT NOT NULL,
    redacted_detail TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL
);
