# TradeOS AI — Autonomous Tablet Market Analysis & Paper-Trading Operating System

**TradeOS AI** is a native Android tablet operating system (`minSdk = 27`, Android 8.1 Oreo+) paired with an optional protected Python FastAPI backend and read-only Model Context Protocol (MCP) server for autonomous quantitative market research and **simulated paper trading** on **NSE:NIFTYBEES**.

> **STRICT SIMULATION INVARIANT:** TradeOS AI executes **zero real-money orders**. Every order, position, and journal record is strictly simulated (`is_simulated = 1` enforced at both Kotlin runtime and SQLite `CHECK` constraint levels). No Zerodha live-order endpoints (`/orders/*`) exist anywhere in the codebase.

---

## Primary Configuration

| Parameter | Default Value | Configurable |
| :--- | :--- | :--- |
| **Primary Broker Market Data** | Zerodha Kite Connect v3 (Read-Only Market Data) | Yes |
| **Primary Instrument** | `NIFTYBEES` (`NSE`) — dynamically resolved | Yes |
| **Currency & Time Zone** | `INR (₹)` / `Asia/Kolkata (IST, 09:15–15:30)` | Fixed NSE Standard |
| **Timeframes** | **15m** (default), 5m, 30m, 1h, Daily (`1D`) | Yes |
| **AI Intelligence Engine** | Anthropic Claude API (dynamic Claude Haiku discovery) | Yes |
| **Initial AI Spending Budget** | **USD $5.00** total / **USD $1.00** daily | Yes |
| **Default Virtual Capital** | **₹1,00,000.00** | Yes |
| **Target Platform** | Android Tablet (`API 27` / Android 8.1 through `API 36`) | Landscape Command Centre |

---

## Repository Structure

```text
TradingOS/
├── android/                          # Native Kotlin Android Tablet Application (minSdk 27)
│   └── app/src/
│       ├── main/java/com/tradeos/ai/
│       │   ├── core/                 # Domain models, Asia/Kolkata NSE calendar, Keystore AES-256-GCM vault, device inspector
│       │   ├── data/                 # SQLite WAL persistence & Zerodha Kite v3 HTTPS + binary WebSocket adapter
│       │   ├── domain/               # Local Quant Engine, Anthropic AI + Budget Guard, 7 Strategies, Risk Gate, Paper Broker, Lifecycle FSM, Analytics, Replay, EOD
│       │   ├── service/              # Visible MarketMonitorForegroundService + network auto-recovery
│       │   └── ui/                   # Landscape Graphite Command Centre + hardware-accelerated CandlestickChartView & EquityCurveView
│       └── test/java/com/tradeos/ai/ # Automated JUnit + SQLite-JDBC + MockWebServer test suite
├── backend/
│   ├── app/main.py                   # Protected FastAPI proxy (Bearer auth, $5.00 server-side budget ledger, Kite OAuth helper)
│   ├── mcp_server/                   # Optional Read-Only TradeOS MCP Server (7 controlled tools, C-level SQLite read-only authorizer)
│   └── tests/                        # Automated Python MCP & SQLite security unit tests
├── database/schema.sql               # Canonical SQLite WAL schema with hard simulation CHECK constraints
├── dist/                             # Installable Android Tablet APK output
├── scripts/                          # Tablet ADB hardware inspector, test runner, and APK build scripts
├── docs/                             # Architecture, Setup, API Config, Tablet Install, Security, Compatibility, Limitations, Troubleshooting
└── .env.example                      # Backend environment configuration template
```

---

## Documentation Index

- [Architecture & State Machine Diagram](docs/ARCHITECTURE.md)
- [Environment & Build Setup Guide](docs/SETUP_GUIDE.md)
- [Anthropic & Zerodha API Configuration Guide](docs/API_CONFIGURATION_GUIDE.md)
- [Android Tablet Installation Instructions](docs/TABLET_INSTALLATION.md)
- [Security & Least-Privilege Report](docs/SECURITY_REPORT.md)
- [Android Tablet Compatibility Report](docs/COMPATIBILITY_REPORT.md)
- [Known Limitations](docs/KNOWN_LIMITATIONS.md)
- [Troubleshooting Guide](docs/TROUBLESHOOTING.md)
