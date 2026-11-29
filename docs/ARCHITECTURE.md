# TradeOS AI — System Architecture

## 1. High-Level Component Architecture

```mermaid
flowchart LR
    subgraph External["Authorised External Services"]
        ZK["Zerodha Kite v3\n(HTTPS + Binary WSS\nRead-Only Market Data)"]
        ANT["Anthropic API\n(/v1/models & /v1/messages\nClaude Haiku)"]
    end

    subgraph Backend["Optional Protected Server Sidecar (Python)"]
        FAPI["FastAPI Protected Proxy\n(Bearer Auth + $5 USD Cap)"]
        MCP["TradeOS Read-Only MCP Server\n(7 Inspection Tools, ?mode=ro)"]
    end

    subgraph Tablet["TradeOS AI Native Android Tablet App (Kotlin, API 27+)"]
        FGS["MarketMonitorForegroundService\n(Persistent Notification + Net Recovery)"]
        AGG["CandleAggregator\n(09:15 IST Aligned, Causal)"]
        QUANT["QuantIndicatorEngine\n(EMA/SMA/RSI/MACD/VWAP/ATR/BB/S&R/BOS)"]
        STRAT["StrategyEngine\n(7 Versioned Human-Reviewed Strategies)"]
        AIE["AnthropicIntelligenceEngine\n(Event-Driven + Validator + $5 Guard)"]
        RISK["DeterministicRiskEngine\n(Highest Authority + Kill Switch)"]
        BRK["SimulatedBrokerEngine\n(Paper Orders, Slippage, NSE Fees, OCO)"]
        DB[("SQLite WAL DB +\nAndroid Keystore AES-256")]
        UI["Landscape Graphite Command Centre\n(6 Workspaces + Canvas Candlestick Chart)"]
    end

    ZK --> FGS
    FGS --> AGG --> QUANT --> STRAT
    QUANT --> AIE
    AIE <--> FAPI <--> ANT
    AIE -. "Optional Direct HTTPS" .-> ANT
    STRAT --> RISK
    AIE --> RISK
    RISK --> BRK --> DB
    DB <--> UI
    DB -. "Synced Read-Only Snapshot" .-> MCP
```

## 2. Deterministic 9-Stage Trade Lifecycle State Machine

Every transition is persisted atomically in `engine_lifecycle_state` and `lifecycle_transitions` so application restarts restore the exact in-flight position without duplicating simulated orders:

```mermaid
stateDiagram-v2
    [*] --> MARKET_MONITORING
    MARKET_MONITORING --> SIGNAL_DETECTED : Strategy candidate on completed bar
    SIGNAL_DETECTED --> AI_REVIEW : Event-driven trigger warranted
    SIGNAL_DETECTED --> RISK_VALIDATION : Local rules-only / AI budget suspended
    AI_REVIEW --> MARKET_MONITORING : AI contradicts signal (logged to Journal)
    AI_REVIEW --> RISK_VALIDATION : AI validated & aligned
    RISK_VALIDATION --> MARKET_MONITORING : Violates deterministic risk gate (logged to Journal)
    RISK_VALIDATION --> SIMULATED_ORDER : Approved quantity & R:R >= min
    SIMULATED_ORDER --> SIMULATED_POSITION : Filled within candle [low, high]
    SIMULATED_ORDER --> MARKET_MONITORING : Unfilled limit / human rejected
    SIMULATED_POSITION --> EXIT : OCO Stop-Loss, Target, or 15:30 IST Square-off
    EXIT --> JOURNAL : Persist Gross/Fees/Net P&L & snapshot
    JOURNAL --> PERFORMANCE_REVIEW : Recompute Expectancy, Drawdown, Win Rate
    PERFORMANCE_REVIEW --> MARKET_MONITORING : Ready for next NSE candle
```

## 3. Authority Hierarchy

1. **Emergency Stop (`KILL_SWITCH`)** — Highest priority; halts all new simulated entries and cancels staged orders immediately.
2. **Deterministic Risk Engine (`DeterministicRiskEngine`)** — Vetoes any trade violating position caps, daily loss caps, R:R thresholds, stale data, volatility limits, cooldowns, or closing-window restrictions regardless of AI output.
3. **Strict AI Schema Validator (`AiResponseValidator`)** — Treats Claude responses as untrusted input; rejects malformed JSON, stale timestamps, inverted stop/target geometry, or prompt injection.
4. **Local Quantitative & Strategy Engines** — Reproducible deterministic math; continues full operation even when the $5.00 USD AI budget is exhausted or offline.
