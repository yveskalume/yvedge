# Simulation assumptions

Every number YvEdge produces depends on these rules. They are implemented in
`core/.../execution/SimulatedBroker.kt`, `core/.../replay/ReplaySession.kt` and
`core/.../backtest/Backtester.kt`, and covered by tests in `core/src/test`.

## Time and data

- All timestamps are UTC epoch milliseconds. A bar's time is its **open** time. The display
  time zone only changes presentation.
- M1 is the canonical stored resolution. Higher timeframes are aggregated locally:
  - M5..H4 buckets are aligned to multiples of their length since the Unix epoch (H4 starts at
    00:00, 04:00, ... UTC).
  - D1 starts at 00:00 UTC. FX brokers often close the day at 17:00 New York instead, so daily
    candles and the small Sunday candle differ from such charts (see `DECISIONS.md`).
  - W1 starts on Sunday 00:00 UTC so the Sunday evening open belongs to the new week.
- A higher-timeframe bar is **complete** only when its bucket end is at or before the current
  simulation time. A forming bar is built only from the M1 bars already revealed. When data stops
  inside a bucket (Friday close), that bucket completes when the next bar arrives after its end.
- Simulation time is the close of the last processed M1 bar. The system clock is never used.

## What strategies can see

- Only **closed** bars of each declared timeframe (`FrameView`).
- Indicators are causal: value *i* depends only on bars 0..*i*. A property test mutates future
  candles for every registered indicator and checks the past is unchanged.
- Swing points (pivots) are usable only after their `swingRight` confirmation bars have closed.
- The backtester and replay share the same broker, so a strategy behaves the same in both.

## Order execution

| Situation | Fill |
|---|---|
| Market order or manual close submitted at time T | Open of the next M1 bar: buy at ask, sell at bid, plus adverse slippage |
| Decision taken on a candle close | Same: next M1 open, never the close the decision was based on |
| Buy limit L (ask low <= L) | min(ask open, L): a gap below L fills at the better open |
| Buy stop S (ask high >= S) | max(ask open, S) + slippage: a gap above S fills at the worse open |
| Sell limit / sell stop | Mirror of the above on the bid |
| Long exits | On the bid. Short exits on the ask |
| Stop loss gapped through (bar opens beyond it) | Bar open, minus slippage. Trade flagged `gapped` |
| Take profit gapped through | Bar open (better than the target) |
| Stop and target both inside one bar | `ambiguityPolicy`: stop first (default, conservative) or target first. Trade flagged `ambiguous` |
| Pending order filled inside a bar | Its stop is assumed hit in the same bar if the bar reached it (flagged ambiguous). Its target is never taken in the fill bar because the path inside the bar is unknown |
| Pending order with `expiresAt` | Cancelled at the first bar opening at or after that time |

- **Bid/ask**: Dukascopy data has both sides per minute. Without ask data, ask = bid + the
  configured `fallbackSpread` for all four prices, and trades record `askSource = MODELED_SPREAD`.
- Partial fills, order book depth and requotes are not modelled: an order fills completely.
- Prices are rounded half-even to the instrument tick before execution.

## Costs

- **Commission**: per lot per side in account currency, charged at entry and exit; pro-rated
  on partial closes.
- **Spread**: paid implicitly through bid/ask fills. Metrics report an estimate
  (spread at entry x size) that is already inside gross P&L.
- **Slippage**: fixed adverse amount in price units on market fills, stop fills and stop exits.
- **Swap / financing**: per lot, in account currency, charged once for each daily rollover hour
  (default 22:00 UTC) crossed while the position is open. Weekend rollovers are charged as the
  calendar passes them; brokers' triple-swap Wednesday is not modelled, so the weekly total is
  the same but the day differs.

## Account, margin and currency

- Balance changes only on realised P&L, commission and swap. Equity = balance + unrealised P&L
  at the last close (longs at bid, shorts at ask).
- Margin = lots x contract size x price / leverage, converted to the account currency.
- **Stop-out**: after each bar, equity is evaluated at the worst price of the bar for every open
  position. If equity / used margin falls below `stopOutLevel` (default 50%), all positions are
  closed at that worst price (conservative approximation of a broker's intrabar stop-out).
- **Currency conversion**: amounts in the instrument's quote currency are converted to the
  account currency exactly when the account currency is the quote currency (USD for EUR/USD and
  XAU/USD) or the base currency (using the trade price). Other pairs need a static rate in
  `ExecutionConfig.staticRates`; without one the engine refuses to guess and raises an error.
- Money is `BigDecimal`, booked rounded half-even to 2 decimals.

## Risk rules

- Position size = risk budget / (stop distance x contract size converted + round-trip
  commission (+ spread for the calculator)), rounded **down** to the lot step. If the minimum lot
  exceeds the budget the trade is refused with an explanation; the size is never rounded up.
- `RiskLimits` are checked when an order is submitted and again when it fills: risk per trade
  (% of equity, including commission), daily loss (% of start-of-day balance, realised plus
  unrealised), trades per day, simultaneous positions, total lots, effective leverage, required
  stop loss, free margin.
- R multiple = net P&L / (loss at the initial stop + round-trip commission). A clean stop-out
  therefore shows -1R; slippage and gaps make it worse.

## Replay

- A session stores its configuration, the list of user actions (each with the cursor at which it
  happened) and the cursor. Opening it rebuilds the broker deterministically by replaying the
  bars and actions, so results are identical after a restart.
- Jumping backwards rebuilds the session up to that point and drops later actions.
- Stepping one candle of timeframe X reveals M1 bars until the X candle containing the next bar
  is complete.

## Backtesting

- Bars are processed one M1 bar at a time; the strategy is evaluated whenever a candle of its
  entry timeframe closes.
- Data from `warmupDays` before the window is loaded so indicators are warm on the first
  evaluation; no trades are taken before `from`. Strategy state machines start fresh at `from`.
- Open positions are closed at the last bar of the window (`END_OF_DATA`).
- Maximum drawdown is measured on equity at every M1 close (not on the sampled curve shown in the
  chart). Intrabar equity extremes are not captured except by the stop-out check.
- Sharpe and Sortino use daily equity returns (last mark of each UTC day), risk-free rate 0,
  annualised with sqrt(252); they are reported only with at least 30 days and 10 trades.
- Results include a SHA-256 fingerprint of the M1 data, the resolved parameters and the strategy
  version, so a run can be reproduced and identical inputs recognised.
- Validation segments (in/out-of-sample, walk-forward) are independent backtests with fresh
  capital on consecutive, non-overlapping windows. There is no parameter optimisation, so
  walk-forward here evaluates stability of fixed parameters over time. A segment whose window
  holds no stored M1 data is reported as not evaluated (no metrics, with a note) instead of
  failing the whole run or showing zeros that would read as a flat result.
- Parameter sensitivity re-runs the full window with one numeric parameter at a time changed by
  -20%, -10%, +10% and +20% (rounded for integer parameters, clamped to bounds, invalid
  combinations skipped). A warning is added when a variant flips the sign of net profit or moves
  the profit factor by more than 50%.

## News filter (economic calendar)

Optional for backtests (per run) and for the live scanner (scanner settings). Off by default.

- **Blackout.** A new entry signalled at time `t` is skipped when a matching event `E` has
  `E - minutesBefore <= t < E + minutesAfter`. An event matches when its impact is at least the
  configured minimum, its category is ticked (or no category is ticked), and its currency is one
  of the filter's currencies (default: the instrument's base and quote currencies that have a
  calendar; XAU/USD uses USD only). Events without an exact time (all day, tentative, bank
  holidays) never block.
- **Entries only.** Exits, stops, targets and open positions are not affected; positions are not
  closed before news. The check happens at the decision (candle close); the fill follows at the
  next M1 open as usual.
- **Schedule, not results.** Only the scheduled time, currency, impact and category are used.
  Using events after `t` is not look-ahead because release times are published in advance;
  released values (`actual`) are informational and never read by the filter. A historical
  calendar shows final times: an event rescheduled at short notice, or an unscheduled one
  (emergency rate cut), is treated as if it had been known in advance.
- **Coverage.** Every calendar import declares the period, currencies and minimum impact it lists
  completely. The filter is evaluated only when the whole window `[t - after, t + before]` is
  covered for every filter currency at the filter's impact level (adjacent imports join). Outside
  coverage the result is NOT EVALUATED, never "clear". A known event still blocks where another
  currency lacks coverage.
- **Not evaluated.** Default policy: take the entry and flag it (the trade inspector and the news
  filter report show it, and the run gets a warning). Policy "skip entry" skips it instead. The
  report also gives the share of the test window covered for all filter currencies.
- **Live.** The scanner checks the filter when a setup is created and on every refresh: a blackout
  blocks a new setup and invalidates a confirmed one (a scheduled blackout usually outlasts the
  signal). NOT EVALUATED adds a warning, or blocks when the policy is "skip entry". The simulated
  feed uses its simulated clock, so a historical calendar applies to replayed history.

## Live assistant (Phase 5)

Nothing here executes orders. These rules decide what the assistant proposes and when it stays
quiet.

- **Bars from quotes.** Each quote updates the bid and ask candles of its minute. A minute is
  closed by the first quote of a later minute, or by the clock passing the minute's end. Quotes
  older than the forming minute are dropped and counted. The minute that was already running when
  the feed connected is not stored from quotes (its open is unknown); it is filled from broker
  history on the next recovery.
- **Gap recovery.** On every connection, and again after the first full live minute, missing M1
  bars from the last stored bar (at most 7 days back) to the current minute are fetched from the
  provider. They are bid-only.
- **Evaluation.** When a candle of an entry's timeframe closes, the strategy is evaluated on the
  stored bars (the same look-ahead-safe `StrategyEvaluator` as replay and backtests). A setup is
  only created if the signal candle closed at most 2 minutes earlier.
- **Proposed entry** is the current ask for a buy and bid for a sell. Stop and target come from the
  strategy; size from `PositionSizer` with the scanner's equity, risk percent, leverage and
  commission (lots floored, never rounded up).
- **Blockers** (any one makes the setup not actionable; at detection it becomes INVALIDATED):
  no quote; quote older than the stale threshold (configured seconds + 2 s x clock rate); spread
  above `maxSpreadMultiple` x the typical spread (median of the last 600 quotes; at least 20) or
  above the optional per-symbol absolute limit (`maxSpread`, API only); market closed (Friday 17:00 to Sunday 17:00 New York, and the daily
  17:00-18:00 break for metals); signal expired; realised live loss today at or beyond the daily
  limit; sizing missing or rejected; price already moved more than `maxEntryDeviationR` x the
  stop distance past the proposed entry; a news blackout (when the news filter is on).
- **Lifecycle.** Every second, confirmed setups become EXPIRED after `expiryMinutes`, or
  INVALIDATED when price reaches the stop or moves past the deviation limit, or the daily loss
  limit is hit. Each transition sends one notification.
- **Manual live trades** use the prices the user enters. P&L uses the same instrument maths as the
  simulator; commission and swap are the amounts the user enters. They are journalled with source
  `live` and never mixed into simulated statistics.
- **Simulated feed.** Each stored M1 bar becomes four quotes at :00, :15, :30 and :59 seconds
  (open, the extreme nearer the open, the other extreme, close); bars without an ask use a fixed
  spread (1 pip EUR/USD, 0.30 XAU/USD). Closures longer than 5 minutes are skipped by moving the
  clock forward.

## Live paper trading (Phase 5)

A paper account is a simulated account on one instrument that trades on live minutes. It uses the
same `SimulatedBroker` as replay and backtests, so every rule above (bid/ask, costs, gaps,
ambiguity policy, margin, stop-out, risk limits) applies unchanged. What is specific:

- **Input.** The account takes each completed live M1 bar of its instrument (built from quotes as
  described in "Live assistant"), starting with the first full minute after it was created. It
  only takes bars from the feed kind it was created on: an account started on the simulated feed
  never receives live bars and the reverse. Old or duplicate bars are ignored.
- **Commands take effect at the next minute boundary.** An order, change, cancel, close or stop
  given at feed time t is applied just before the first bar that starts at or after the next
  minute boundary after t. A market order therefore fills at the open of a minute that began
  after it was placed (buy at ask, sell at bid, plus slippage), never at the price on screen or at
  the open of the minute in which it was given. A changed stop or target is not tested against
  prices from before the change. The cost is up to one minute of delay compared with a real
  broker, which is the conservative direction for a simulator that only sees M1 bars.
- **Strategy trading.** When a candle of the strategy's entry timeframe closes, the strategy is
  evaluated with `StrategyEvaluator` on stored closed M1 history up to that close (look-ahead safe,
  as in backtests), and its decisions are applied before the next bar: entries fill at the next M1
  open, sized from the account's equity at the current ask (buy) or bid (sell) with
  `PositionSizer` (floored). Decision handling is the backtester's own (`DecisionExecutor`). A
  decision from a candle that reached the account more than 2 minutes (plus clock-rate slack) after
  it closed is not acted on and is logged. With the news filter on, a blocked entry is skipped and
  logged.
- **Strategy state.** Each evaluation replays the strategy over the last days of stored history
  (up to 5 days of evaluations, `lookbackDays` of warm-up). During that replay the strategy sees
  the positions this account actually held at each time (rebuilt from its trades); before the
  account existed it sees none. A strategy whose state depends on past positions can therefore
  differ from a backtest over the same days that started earlier.
- **Marking.** Equity, margin and unrealised P&L are marked at the close of the last processed
  minute (the live quote is shown beside them); stops and targets are checked once per completed
  minute, with the intrabar ambiguity rules of the simulator.
- **Missing minutes.** If minutes are missing while the feed is connected (no quotes, a short
  drop), bars already in the market bar store for those minutes (broker history recovery) are fed
  first; they may be bid-only, in which case the ask uses the configured spread. Market minutes
  that were never received are reported as gaps: stops and targets were not checked in them, and
  a stop gapped through fills at the next bar's open.
- **Disconnected feed.** The account pauses; commands are refused until a feed of its kind is
  connected, because they could not take effect on a real next minute.
- **Stop.** Cancels pending orders and closes every position at the next minute's open, then the
  account ignores further bars.
- **Reproducibility.** The account stores every bar it processed (`paper_bars`, separate from the
  market bar store, so simulated-feed minutes are never stored as market data) and every command
  with the minute it applies at (`paper_actions`). On restart it is rebuilt from them and reaches
  exactly the same balance, positions and trades.
- **Journal.** Closed trades are journalled with source `paper`, apart from manual broker trades
  (`live`), replay and backtests. Names of accounts on the simulated feed say so.

