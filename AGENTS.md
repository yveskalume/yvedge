# AGENTS.md: working on YvEdge

YvEdge is a local-first trading research lab (see `doc/PRODUCT.md`). Correctness of the
simulation matters more than feature count. Read this file before changing code.

## Layout

| Path | What lives there | May depend on |
|---|---|---|
| `core/` | Pure Kotlin domain: market data model, aggregation, indicators, market structure, strategies, execution engine, risk, replay, backtester, metrics | kotlinx-serialization only |
| `server/` | Ktor HTTP API, SQLite persistence, data providers (Dukascopy, CSV), live feeds (cTrader, simulator), scanner, notifications, background jobs | `core`, Ktor, sqlite-jdbc, xz, protobuf-java |
| `web/` | React + TypeScript UI (Vite, Tailwind, Lightweight Charts) | the HTTP API only |
| `doc/` | Product spec, architecture, simulation assumptions, data sources, decisions, limitations | |

Core must never import Ktor, JDBC or anything UI related. The browser is never the source of
truth for balances, positions or results: it renders what the server computes.

## Commands

```bash
./gradlew test                      # all Kotlin tests (core + server)
./gradlew :core:test                # domain tests only
cd web && npm install && npm test   # Vitest unit tests
cd web && npm run build             # typecheck + production bundle into web/dist
./gradlew :server:installDist && (cd web && npx playwright test --trace off)   # browser E2E
./gradlew :server:run               # run the app at http://127.0.0.1:8787 (serves web/dist)
cd web && npm run dev               # UI dev server on :5173, proxies /api to :8787
```

Run `./gradlew test` and `cd web && npm test && npx tsc --noEmit` before every commit.

## Financial correctness rules

1. **No look-ahead.** Strategies and indicators may only use closed bars. Higher-timeframe bars
   are visible only after `Timeframe.bucketEnd(time) <= now`. Swings are usable only after their
   confirmation bars closed (`Swing.confirmedAt`). Every new indicator or strategy needs a test
   that mutates future data and asserts past outputs/decisions are unchanged (see
   `IndicatorTest` and `BacktesterTest`).
2. **Fills never use a price that was already visible when the decision was made.** Decisions
   taken on a candle close execute at the next M1 open (buy at ask, sell at bid).
3. **Money is `BigDecimal`.** Never use the `/` operator on `BigDecimal` in Kotlin: it keeps the
   dividend's scale and silently rounds (2.5 becomes 2). Always `divide(x, MathContext.DECIMAL64)`
   or `divide(x, scale, RoundingMode)`. Book money with `setScale(2, HALF_EVEN)`.
4. **Prices** are doubles in candles (for statistics) and are converted with
   `Instrument.roundPrice` (half-even on the tick grid) before any execution maths.
5. **Never round a position size up.** `Instrument.floorQuantity` only. If the minimum size
   breaks the risk budget, reject with an explanation.
6. **Instrument specs come from `Instrument`.** No hardcoded pip values, lot sizes or contract
   sizes anywhere else.
7. **Undefined metrics are `Metric(null, note)`**, never infinity, zero or NaN.
8. **All timestamps are epoch milliseconds UTC.** Only the UI converts to the display time zone.
9. **Never present synthetic data as market data.** Test data is generated in tests and labelled.
10. Document every new execution assumption in `doc/SIMULATION.md` and, if it is a judgement
    call, in `doc/DECISIONS.md`.

## Live trading rules

- YvEdge never sends orders. Broker adapters implement `BrokerReadOnly` only; do not add a method
  or protobuf request that places, modifies or closes orders, and keep the OAuth scope `accounts`.
- Credentials go through `CredentialStore`. Never return a secret from the API, log it, or put it
  in an exception message; the API only reports whether each one is saved.
- Anything from `SimulatedLiveProvider` is labelled simulated in the UI and is never written to the
  bar store. Live trades (`live_trades`, journal source `live`) stay apart from simulated ones.
- Paper accounts (`PaperAccount`, journal source `paper`) are simulated execution on live bars.
  Commands take effect at the next minute boundary (`PaperAccount.effectiveTime`); never apply one
  to the minute in progress. An account only takes bars from the feed kind it was created on, and
  must stay a pure function of its stored bars and actions (see `PaperAccountTest`).
- Alerts only for fresh signals (signal candle closed at most 2 minutes ago).

## Conventions

- Keep modules few. Extract a new Gradle module only when a dependency boundary needs enforcing.
- Prefer immutable data classes, explicit state machines and pure functions; no DI framework.
- Strategies implement `StrategyDefinition`; bump `version` when rules change. Register in
  `StrategyRegistry`. Indicators implement `Indicator` and are registered in `IndicatorRegistry`.
- API DTOs are the core models serialised with kotlinx-serialization; BigDecimal is a JSON
  string (`BigDecimalSerializer`).
- UI: neutral colours; green/red only for direction and P&L; no emojis, gradients or decorative
  cards; dense tables (`table.data-table`, not `grid`, which clashes with Tailwind).
- When something is not implemented, say so in the UI and in `doc/KNOWN_LIMITATIONS.md` rather
  than shipping a placeholder that looks real.

## Testing guidance

- Use tiny deterministic datasets whose expected values can be computed by hand
  (`core/src/test/.../TestData.kt`, `StrategyHarness.kt`).
- Indicators are cross-checked against TA4J (test dependency only; pinned to 0.22.6, the last
  release built for Java 21).
- `server/src/test/.../WorkflowTest.kt` covers import -> replay -> trade -> journal and
  import -> strategy -> backtest -> inspect -> metrics over HTTP.
- `web/e2e/workflow.spec.ts` (replay -> trade -> journal), `web/e2e/backtest.spec.ts`
  (strategy config -> backtest -> inspect -> validation) and `web/e2e/live.spec.ts` (simulated
  feed -> scanner -> setup -> record manual trade -> journal) `web/e2e/paper.spec.ts` (simulated feed -> paper account -> order -> close -> journal) and
  `web/e2e/calendar.spec.ts`
  (calendar CSV -> week view -> news-filtered backtest) run in a real browser against one
  server and data directory, so each spec uses its own date range (the calendar spec reuses the
  sample's January 2024 days; its calendar only affects runs with the news filter on).
- News filter code needs a test where no calendar covers the period, asserting NOT EVALUATED
  rather than "clear" (see `NewsFilterTest`).
- Live code is tested without network: `FakeCTraderServer` speaks the framed protobuf protocol,
  `FakeProvider` drives `LiveMarketService` with a controlled clock.
