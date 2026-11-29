# Known limitations

What is missing, approximated or not yet verified. Each item is visible in the UI where it
matters.

## Not implemented yet

- Pattern detection is rule-based with fixed geometric thresholds (documented in
  `Patterns.kt`); it will disagree with a human eye on borderline shapes. Multi-parameter (grid)
  sensitivity is not implemented (one parameter at a time only).
- Visual strategy builder: no pattern conditions yet, no trailing stops, one position at a time.
- **Phase 5 leftovers**: OANDA and MT5 adapters. cTrader is the only live provider.
- **Live paper trading** works on completed M1 bars: stops and targets are checked once a minute,
  equity is marked at minute closes, and every command takes effect at the next minute boundary
  (up to a minute later than at a real broker). One instrument per account. A strategy's warm-up
  sees no positions before the account existed. Minutes missed while disconnected are not
  replayed later (only those already in the bar store when the next live minute arrives); they
  are reported as gaps. No trailing stops, no account reset (stop it and start a new one).
  Commands are refused while no feed of the account's kind is connected.
- **Economic calendar**: no historical calendar ships with the app and no free history provider
  is built in; backtests need calendar CSV files. The optional weekly feed covers the current
  week only. The news filter gates new entries only (open positions are not closed or protected
  before news), uses one window for every matching event (no per-category windows), ignores
  all-day and tentative events, and assumes historical release times were known in advance.
  Event categories are derived from titles by keyword and can be wrong for unusual names.
  Visual strategies cannot use news as a rule condition (the filter is a run setting). Events are
  not drawn on charts, and Market Replay does not show the calendar.
- **Trading sessions** are fixed (Asian 09:00-18:00 Tokyo, London 08:00-17:00 London, New York
  08:00-17:00 New York); they are not configurable yet.
- **Live**: broker holidays and early closes are not modelled (only the weekly FX close and the
  daily metals break); setups during a holiday are blocked only by the stale-data rule. The first
  partial live minute is not stored from quotes; it is filled from broker history later.
  Recovered history bars from cTrader are bid-only (no ask candle), so spreads on those minutes
  fall back to the instrument's default. One position per setup; partial closes are not
  recorded.
- **Tick data** import and tick-level execution. M1 is the finest resolution, so stop/target
  ordering inside one minute is an assumption (flagged per trade).
- Strategies do not trade automatically inside Market Replay; the strategy assistant explains
  and proposes, and the user places the order.
- Indicator styling is basic (colour and parameters; no line width/style). Structure and pattern
  labels can overlap when many are shown at once.
- Drawing tools: no drag-to-edit; remove and redraw instead. Long/short measurement uses a fixed
  1:2 target.
- VWAP uses Dukascopy tick volume and resets at 00:00 UTC; it is not an exchange VWAP.

## Approximations

- Swap: per calendar rollover, no triple-swap day; static per-lot amounts.
- Stop-out: at the worst price of the bar for all positions at once.
- Currency conversion: exact for USD-quoted instruments in a USD account and for base-currency
  accounts; other combinations need a static rate.
- Daily candles start at 00:00 UTC (see `DECISIONS.md`).
- Gap detection treats the weekend heuristically; holidays and the gold daily break are reported
  as gaps.
- Charts load at most ~1.5 million M1 bars per request; very long D1/W1 histories are truncated
  (the chart says so).
- Equity and drawdown charts are sampled for display; metrics use every M1 close.

## Not verified in this build

- **Forex Factory weekly export.** Not reachable from the build environment; the parser follows
  the published JSON format and is tested with synthetic data.
- **cTrader Open API against a real account.** The protocol code follows Spotware's published
  `.proto` files and documentation and is tested against a fake server; it has not been run
  against a real demo account from the build environment. Expect small fixes on first use
  (symbol names that differ by broker, for example).
- **macOS keychain**: the `security` tool takes the secret as an argument, so it is visible in the
  local process list for the instant the command runs. Linux `secret-tool` reads it from stdin.
  Without either tool, secrets go to `data/credentials.json` with owner-only permissions, and the
  UI says so.

- Dukascopy's terms of use (see `DATA_SOURCES.md`).
- Downloads of many months were not completed from the build environment because the feed
  throttled it heavily; the downloader, cache and retry were verified on real data for January
  2024 (EUR/USD and XAU/USD) and with synthetic files in tests.
- Behaviour on Windows was not tested (the server is plain JVM; `run.sh` is for macOS/Linux; on
  Windows use `cd web && npm install && npm run build` then `gradlew.bat :server:run`).

## Statistical caution

- A backtest with fewer than ~100 trades, over one market regime, or tuned on the same data it is
  evaluated on, says little about the future. The app warns about small samples, high drawdown,
  costs, ambiguous fills, data gaps and overfitting, but cannot detect every bias.
- Survivorship bias is not relevant for the two built-in instruments but would be for equity
  universes.
