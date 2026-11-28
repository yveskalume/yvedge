# Reference strategies

These are research baselines, not systems known to be profitable. Defaults come from the product
specification and are not optimised. Every parameter is editable on the Strategies page and saved
with each backtest. All strategies only see closed candles, decide on a candle close and are
filled at the next M1 open. Exits from stops and targets are handled by the execution engine.

Position size for every entry: risk % of equity (Backtesting form, default 0.5%) divided by the
loss at the stop plus round-trip commission, rounded down to the lot step.

The entry session filter (`session`) is DST-aware: London 08:00-17:00 Europe/London,
New York 08:00-17:00 America/New_York, Asian 09:00-18:00 Asia/Tokyo, weekdays.

## A. EMA crossover (`ema-crossover`, v1)

- Long when EMA(fast) crosses above EMA(slow) on the latest closed candle
  (`fast[1] <= slow[1]` and `fast[0] > slow[0]`); short on the opposite cross.
- Stop: close -/+ `slAtr` x ATR(`atr`). Target: `rr` x the stop distance.
- An opposite cross closes the open position (and may open the new direction).
- Defaults: H1, fast 20, slow 50, ATR 14, stop 2 ATR, 1:2.

## B. Breakout and retest (`breakout-retest`, v1)

State machine per direction: **waiting for breakout -> waiting for retest -> waiting for
confirmation -> entry**, with **invalidated** and **expired** exits back to waiting for breakout.
Longs are described; shorts use exactly the same code on mirrored prices.

1. **Trend** (trend timeframe, default H1): the latest closed candle closes above EMA(`trendEma`=50)
   and EMA now > EMA `slopeBars` (5) closed candles ago.
2. **Levels** (entry timeframe, default M15): swing highs = bars whose high is strictly above the
   previous `swingLeft` (5) highs and at least the next `swingRight` (3) highs. A swing is usable
   only once its `swingRight` confirmation bars have closed. Swings from the last `lookback` (120)
   bars are clustered when within `clusterAtr` (0.25) x ATR; a cluster's level is its highest swing.
   A level is ignored if any close since its last swing was above it, or if it was already used.
3. **Breakout**: a closed candle closes above the level by at least `breakoutAtr` (0.10) x ATR.
   If the trend filter fails at that moment the breakout is ignored and the level discarded.
   Breakout zone = level +/- `retestAtr` (0.20) x ATR.
4. **Retest**: within `maxRetestBars` (12) candles a candle's low reaches the zone top. A close
   below the zone bottom invalidates the setup; no retest in time expires it.
5. **Confirmation**: within `maxConfirmBars` (4) candles of the retest (the retest candle itself
   counts), a bullish candle with body >= `bodyPct` (30%) of its range closes above the zone top.
   The trend filter must still hold, otherwise the setup is invalidated. A close below the zone
   invalidates it; running out of candles expires it (signal expiry).
6. **Entry**: next M1 open. Stop = lowest low since the retest - `bufferAtr` (0.25) x ATR.
   Target = entry + `rr` (2) x risk.
7. Entries are blocked (and the reason logged) when a position is already open, `maxTradesDay`
   (2) entries were taken this UTC day, or the session filter (default London or New York) is
   closed.

All distances are ATR(`atr`=14) multiples so the defaults behave similarly on EUR/USD and XAU/USD.

## C. RSI mean reversion (`rsi-mean-reversion`, v1)

- Long when RSI(14) crosses back above `oversold` (30); short when it crosses back below
  `overbought` (70).
- Regime filter (default EMA 200, 0 = off): longs only when the close is above the EMA, shorts
  only below.
- Exit when RSI reaches `exit` (50), or at the stop (`slAtr` 1.5 x ATR) or target (`rr` 1.5).

## D. Bollinger Bands breakout (`bollinger-breakout`, v1)

- Long on a fresh close above the upper band (previous close at or below it), short on a fresh
  close below the lower band. Bands: SMA(20) +/- 2 population standard deviations.
- Squeeze filter (default lookback 100, 0 = off): the band width (upper - lower) / middle on the
  candle before the breakout must be at or below its median over the lookback.
- Exit when price closes back across the middle band, or at the stop (1.5 ATR) or target (1:2).

## Visual strategies (`rule-builder`)

Built on the Strategies page without code. A strategy is a JSON document
(`RuleStrategySpec`, `formatVersion` 1) with optional long and short entry rules, optional early
exit rules, a stop rule (ATR multiple, or beyond the last confirmed swing plus an ATR buffer), a
reward:risk target and an optional risk % override. Conditions:

- groups: ALL (AND), ANY (OR), NOT;
- `compare`: operand `>` `>=` `<` `<=` operand;
- `crossAbove` / `crossBelow`: `left[1] <= right[1]` and `left[0] > right[0]` (and the mirror);
- operands: a price field, an indicator output (any registered indicator, parameters, output,
  timeframe) or a number; price and indicator operands can look `barsAgo` closed bars back;
- `session`: one of the session filters above;
- `structure`: the latest BOS/CHoCH on a timeframe is bullish or bearish.

Specs are validated (known indicators and outputs, parameter ranges, non-empty groups, depth and
size limits) and interpreted by `RuleStrategy`; nothing is evaluated as code. Visual strategies
run on the same frames, runner and broker as coded ones, so the same no-look-ahead guarantees and
execution assumptions apply. Export/import uses the same JSON (`format: yvedge-strategy-config`).

## Explanations

Every evaluation returns a list of conditions with a status (satisfied, pending, failed,
invalidated) and details, e.g. "Long: H1 close above EMA 50 and EMA rising (close 1.09520, EMA
1.09410, EMA 5 bars ago 1.09380)". Backtests keep the conditions that led to each entry and a
decision log of state changes; the trade inspector shows them next to the chart.
