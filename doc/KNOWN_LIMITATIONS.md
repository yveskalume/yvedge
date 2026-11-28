# Known limitations

What is missing, approximated or not yet verified. Each item is visible in the UI where it
matters.

## Not implemented yet

- **Phase 4 remainder**: chart patterns other than engulfing, hammer, shooting star, doji and
  double top/bottom (triple tops/bottoms, head and shoulders, triangles, flags, wedges,
  rectangles); journal analytics per tag or mistake type; multi-parameter (grid) sensitivity.
- Visual strategy builder: no pattern conditions yet, no trailing stops, one position at a time.
- **Phase 5**: live market data, broker adapters (cTrader, OANDA, MT5), market scanner, signal
  notifications (desktop, Telegram), live paper trading, economic calendar and news filter.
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
