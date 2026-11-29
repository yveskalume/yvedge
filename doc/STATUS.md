# Roadmap status

Status of each item in `PRODUCT.md` section 22. "Done" means implemented and covered by tests;
"partial" says what is missing.

## Vertical slice (section 24): done

Import EUR/USD or XAU/USD data -> candlestick chart -> EMA -> replay without future leakage ->
open a simulated position -> stop loss / take profit executes -> P&L -> trade persisted and
shown. Verified by `WorkflowTest` (HTTP) and `web/e2e/workflow.spec.ts` (browser), and manually
on real Dukascopy data for January 2024.

## Phase 1: foundation and market workspace: done

| Item | Status |
|---|---|
| Project setup, local backend and frontend, single local service | Done |
| Historical CSV import | Done (several layouts, validation, duplicates, progress, retry) |
| Dukascopy provider | Done (bid + ask M1, cache per day, backoff, cancel, retry, incremental update) |
| SQLite persistence | Done |
| Instrument specifications | Done (editable in Settings) |
| Candle aggregation M1 -> W1 | Done |
| Candlestick charts, timeframe switching | Done (candles/line, volume, zoom, crosshair, OHLC legend) |
| EMA, SMA, RSI, ATR | Done (plus WMA, MACD, Bollinger) |
| Basic drawing tools | Done (horizontal, vertical, trend, rectangle, zone, Fibonacci, long/short measure, text, remove; persisted) |

## Phase 2: manual backtesting: done

| Item | Status |
|---|---|
| Historical replay | Done (step candle/minute, play/pause, speed, jump, restart, save/resume, no future leakage) |
| Simulated account | Done (balance, equity, margin, free margin, buying power, stop-out) |
| Buy and sell orders | Done (market, limit, stop; expiry) |
| Stop loss and take profit | Done (modify, partial close, gaps, ambiguity flags) |
| Position sizing calculator | Done (server-side BigDecimal, never rounds up) |
| Trade history, basic journal | Done (notes, tags, rule adherence, mistakes, screenshots, filters, calendar, CSV) |

## Phase 3: automated backtesting: done

| Item | Status |
|---|---|
| Strategy interface, execution engine | Done (shared with replay; explainable conditions) |
| EMA crossover, Breakout and Retest | Done (plus RSI mean reversion and Bollinger breakout) |
| Strategy tester | Done (progress, cancel, saved configs and results, decision log, rejected entries) |
| Performance metrics | Done (all metrics in section 13; undefined values explicit) |
| Equity and drawdown charts | Done (plus monthly returns and distributions) |

## Phase 4: research tools: done

| Item | Status |
|---|---|
| Additional indicators | Done: ADX, Supertrend, Stochastic, ROC, CCI, Williams %R, Keltner, Donchian, OBV, VWAP (tick-volume) |
| Market structure detection | Done: swings, HH/HL/LH/LL, BOS, CHoCH, support/resistance zones (chart overlay) |
| Chart pattern detection | Done: engulfing, hammer, shooting star, doji, double and triple tops/bottoms, head and shoulders and its inverse, ascending/descending/symmetrical triangles, rising/falling wedges, rectangles, bull/bear flags; developing vs confirmed vs invalidated; no probability scores |
| Strategy comparison | Done (side-by-side table of selected runs) |
| Out-of-sample validation, walk-forward | Done (fixed-parameter segments; no optimiser) |
| Visual strategy builder | Done: AND/OR/NOT groups, comparisons, crossovers, price and indicator operands on any timeframe with bars-ago, session and market-structure conditions, ATR or swing stops, early exits; versioned validated JSON with import/export; same engine as coded strategies (a test checks a rule-built EMA crossover matches the coded one exactly) |
| Parameter sensitivity analysis | Done: one-at-a-time -20/-10/+10/+20% variants of up to 8 numeric parameters, with a warning when results flip sign or the profit factor moves by more than 50% |
| Advanced journal | Done: calendar, analysis by plan adherence, tag, session, exit reason, source and recorded mistakes |

Also added beyond the roadmap: a strategy assistant in Market Replay that explains a strategy's
rules on the revealed candles and can copy its latest signal into the order ticket (manual
execution assistance).

## Phase 5: live market analysis: done (cTrader not yet verified against a real account)

Started at the user's request (see `DECISIONS.md` 20). Covers the "Live Trading Assistant and
Broker Integration" section of the product spec, with manual execution only at the broker and
simulated execution in paper accounts.

| Item | Status |
|---|---|
| Real-time market data | Done: cTrader Open API (protobuf over TLS) behind a replaceable `LiveDataProvider`; reconnection with backoff, M1 bar building, gap recovery from broker history, staleness and spread tracking, market-hours calendar |
| Offline simulated feed | Done: replays stored history as quotes on a fast clock; labelled SIMULATED everywhere and never stored as market data |
| Optional broker demo API | Done, read-only: account, positions, pending orders, contract specs compared with local instruments. OAuth with the read-only `accounts` scope; no order-placing code exists |
| Market scanner | Done: saved or default strategies per symbol, evaluated on each closed candle; "why waiting" view of every condition |
| Trade setups and explainable signals | Done: entry, stop, target, size, money at risk, costs, margin, expiry, invalidation conditions, live blockers; confirmed / expired / invalidated lifecycle |
| Signal notifications | Done: in-app toasts, desktop notifications (opt-in), Telegram bot |
| Manual execution workflow | Done: copy parameters, record the trade placed at the broker with the real fill, record the close; goes to the journal as source `live`, kept apart from simulated trades |
| Trading safety rules | Done: stale data, wide spread, market closed, expired signal, price moved past entry, daily loss limit, missing or invalid sizing all block a setup |
| Live paper trading | Done: Paper Trading page; simulated accounts (one instrument each, several side by side) on completed live M1 bars with the shared simulated broker; manual market/limit/stop orders, modify, partial close, stop; optional strategy (built-in, saved or visual) trading automatically with the backtest engine and decision code, risk-based sizing and optional news filter; commands take effect at the next minute boundary; deterministic rebuild after restart; gaps reported; metrics and equity like a backtest; journal source `paper`; scanner setups can be sent to a paper account. Bound to the feed kind it was created on; simulated-feed accounts are labelled everywhere |
| Economic calendar integration | Done: Calendar page (week view, currency/impact/type filters, DST-aware sessions), CSV import with declared coverage, optional Forex Factory weekly feed behind a replaceable `EconomicCalendarProvider`; news filter for backtests (per-run report, flagged unevaluated entries) and the live scanner (blocks and invalidates setups); "not evaluated" wherever no calendar covers the period |
| Tested against a real cTrader account | Not done from the build environment (no credentials); covered by a fake protocol server in tests |
