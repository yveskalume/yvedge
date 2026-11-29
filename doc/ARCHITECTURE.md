# Architecture

```
 Browser (React, Vite build)                 Kotlin server (Ktor, one process)              SQLite file
 ───────────────────────────                 ──────────────────────────────────             ───────────
 Workspace / Replay / Backtesting   HTTP     Routes.kt ──► ReplayService ─┐                 instruments
 Journal / Market Data / Settings ─JSON────► (127.0.0.1)   BacktestService ├──► stores ───► bars (M1)
 Lightweight Charts + primitives             ImportJobs ──► providers      │                 replay_sessions
                                                            (Dukascopy,CSV)│                 trades, journal
                                                                           ▼                 backtests, ...
                                             core (pure Kotlin, no I/O)
                                             market ─ indicator ─ strategy ─ execution ─ replay ─ backtest
```

## Modules

- **core**: everything that decides a number. No Ktor, JDBC or UI imports.
  - `market`: `Candle`, `MarketBar` (bid + optional ask), `Timeframe` bucketing, `aggregate()`,
    `Instrument` specs and rounding, `DataValidator`, `TradingSessions` (DST-aware).
  - `indicator`: `Indicator` interface with metadata, causal `Series` functions,
    built-ins (SMA, EMA, WMA, RSI, ATR, Bollinger, MACD), `IndicatorRegistry`.
  - `strategy`: `StrategyDefinition` / `StrategyInstance`, `Evaluation` with explainable
    `Condition`s, `Decision`s, look-ahead-safe `Frame`/`FrameView`, `MarketStructure` (swings,
    clusters), the four reference strategies, `StrategyRegistry`.
  - `execution`: `SimulatedBroker` (orders, fills, exits, costs, margin, swap, stop-out, risk
    limits), models (`OrderRequest`, `Position`, `Trade`, `AccountSnapshot`, events).
  - `risk`: `PositionSizer`.
  - `replay`: `ReplaySession` (cursor over M1 bars, deterministic rebuild from actions).
  - `backtest`: `Backtester`, `MetricsCalculator`, `AnalyticsCalculator`, `Warnings`,
    `DrawdownTracker`.
  - `calendar`: `EconomicEvent`, `CalendarCoverage`, `EventClassifier`, `NewsFilterConfig` and
    `CalendarData.check` (blackout windows, coverage, NOT EVALUATED when data is missing).
  - `live`: `Quote`, `LiveBarBuilder` (quotes to M1 bars), `TradingCalendar`, `TradeSetup` and
    `SetupRules` (safety blockers, setup lifecycle), `LiveTrades` (manual trade P&L).
  - `paper`: `PaperAccount` (a `SimulatedBroker` fed with live bars; commands applied at the next
    minute boundary; deterministic rebuild from bars + actions; gaps, equity, metrics).
  - `strategy/DecisionExecutor`: turns strategy decisions into broker orders; shared by the
    backtester and paper accounts.
- **server**: `Main.kt` wiring (`AppContext`), `Routes.kt` (HTTP API), `db/` (JDBC wrapper,
  migrations, stores), `data/` (providers, CSV parser, import jobs), services.
  - `live/`: `LiveDataProvider` (cTrader in `CTrader.kt`, `SimulatedLiveProvider`),
    `LiveMarketService` (reconnection, bar building, persistence, gap recovery, staleness),
    `ScannerService` (strategy evaluation on closed candles, setups), `NotificationCenter`
    (in-app and Telegram), `LiveTradesService`, `CredentialStore` (keychain or owner-only file),
    `LiveController` (settings, OAuth, connect).
  - `paper/`: `PaperTradingService` (feeds live bars to paper accounts, runs their strategies,
    persists bars and commands, rebuilds on start, journals trades as source `paper`), routes.
  - `calendar/`: `CalendarStore` (imports with coverage, events), `CalendarCsv` (parser),
    `CalendarService` (CSV import, `EconomicCalendarProvider`s such as the Forex Factory weekly
    export, auto-refresh), routes.
- **web**: React app. `api.ts` (typed client), `chart/` (chart wrapper, drawing primitive),
  `pages/`, `format.ts` (pure, tested formatting and time-zone maths).

## Key flows

**Import**: `POST /api/imports/download` or `/api/imports/csv` starts an `ImportJob` on the IO
dispatcher. Each day (provider) or file (CSV) is parsed, deduplicated, validated and inserted with
`INSERT OR IGNORE` so existing minutes are kept and counted as duplicates. Provider days are
recorded in `provider_days` so a retry or an incremental update skips what is cached.

**Chart**: `POST /api/market/{symbol}/chart` loads enough M1 bars for the requested number of
candles plus indicator warm-up, aggregates, computes indicators over everything loaded and returns
the last N candles with aligned indicator values.

**Replay**: `ReplayService` keeps live `ReplaySession`s in memory. Every command returns the
full view (chart, account, positions, orders, trades, events) and persists config + actions +
cursor; closed trades are mirrored into `trades` for the journal.

**Backtest**: `BacktestService` loads M1 data (window + warm-up), runs `Backtester` on a coroutine
with progress and cancellation, then runs validation segments, stores the JSON result and mirrors
trades into the journal. With the news filter on, it passes a `CalendarData` snapshot of the
window; the backtester checks it on each entry decision and reports what it skipped.

**Paper trading**: `PaperTradingService` listens to completed bars from `LiveMarketService`. For
each account on that instrument and feed kind it applies due commands, feeds the bar to the
account's broker, stores the bar, evaluates the account's strategy on an entry-candle close and
records its decisions as commands for the next bar, then mirrors closed trades into the journal.

## Persistence

SQLite with WAL, one connection behind a lock (single user, local). Schema migrations are
ordered SQL blocks in `Database.kt` tracked with `PRAGMA user_version`. Configs and results
are stored as JSON produced by the same serializers the API uses.

## HTTP API (summary)

| Method and path | Purpose |
|---|---|
| `GET /api/instruments`, `PUT /api/instruments/{symbol}` | Instrument specifications |
| `GET /api/indicators`, `GET /api/strategies`, `GET /api/sessions` | Metadata |
| `POST /api/market/{symbol}/chart` | Candles + indicators for a timeframe |
| `GET /api/market/{symbol}/coverage`, `DELETE /api/market/{symbol}/bars` | Data coverage, gaps, deletion |
| `POST /api/imports/download`, `POST /api/imports/csv`, `GET /api/imports[/{id}]`, `POST .../cancel`, `POST .../retry` | Imports |
| `GET/POST /api/replays`, `POST /api/replays/{id}/(view,step,jump,restart,orders,...)` | Market replay |
| `GET/POST/DELETE /api/strategy-configs` | Saved strategy parameters |
| `GET/POST /api/backtests`, `GET/DELETE /api/backtests/{id}`, `POST .../cancel` | Backtests |
| `POST /api/risk/size` | Position size calculator |
| `GET /api/trades`, `PUT /api/trades/{key}/journal`, `GET /api/trades.csv` | Journal |
| `GET/PUT /api/drawings/{symbol}`, `GET /api/settings`, `PUT /api/settings/{key}` | UI state |
| `GET /api/live/status`, `POST /api/live/(connect,simulate,disconnect)` | Live feed state and control |
| `GET/PUT /api/live/settings`, `GET/PUT /api/live/credentials`, `GET /api/live/ctrader/(auth-url,callback)` | Provider settings, write-only credentials, OAuth |
| `GET/PUT /api/live/scanner`, `GET /api/live/watch` | Scanner configuration and per-strategy reasoning |
| `GET /api/live/setups[/{id}]`, `GET .../check`, `POST .../dismiss` | Trade setups and live blockers |
| `GET /api/live/notifications?after=`, `POST /api/live/telegram/test` | Notifications |
| `GET /api/live/broker` | Read-only broker account, positions, orders, specs |
| `GET/POST /api/live/trades`, `POST /api/live/trades/{id}/close` | Trades placed manually at the broker |
| `GET/POST /api/paper`, `GET/DELETE /api/paper/{id}`, `GET .../performance` | Paper accounts, state, metrics and equity |
| `POST /api/paper/{id}/(orders,orders/{oid}/cancel,positions/{pid}/modify,positions/{pid}/close,stop)` | Paper commands (take effect at the next minute) |
| `GET /api/calendar/events?from=&to=&currencies=&minImpact=` | Economic events |
| `GET /api/calendar/imports`, `DELETE /api/calendar/imports/{id}`, `POST /api/calendar/imports/csv` | Calendar imports and their coverage |
| `GET /api/calendar/providers`, `POST .../{id}/fetch`, `PUT .../{id}/auto-refresh` | Online calendar sources |
| `POST /api/calendar/check`, `GET /api/calendar/live` | News filter check at a time; live status per scanned instrument |
| `GET /api/sessions/timeline?from=&to=` | Session and overlap intervals (UTC, DST-aware) |

Monetary values are JSON strings (exact decimals). Errors are `{"error": "...", "details": []}`
with 400/404/500.
