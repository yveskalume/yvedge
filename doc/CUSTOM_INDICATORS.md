# Writing a custom indicator

Indicators live in `core` and implement `dev.yveskalume.yvedge.core.indicator.Indicator`. The
same object serves the chart, replay and strategies.

```kotlin
object MomentumIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "momentum",                       // unique, used in the API and saved charts
        name = "Momentum",
        description = "close - close N bars ago",
        parameters = listOf(ParameterSpec("period", "Period", 10.0, 1.0, 500.0)),
        outputs = listOf(OutputSpec("value", "Momentum", SeriesStyle.HISTOGRAM, "#64748b")),
        requiredData = RequiredData.CLOSE,
        placement = Placement.PANE,             // OVERLAY draws on the price chart
        referenceLevels = listOf(0.0),
    )

    override fun warmup(params: Map<String, Double>) = resolve(params).int("period")

    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val n = resolve(params).int("period")
        val out = candles.indices.map { i -> if (i < n) null else candles[i].close - candles[i - n].close }
        return IndicatorResult(mapOf("value" to out), warmup(params))
    }
}
```

Register it once at startup (for example in `AppContext`): `IndicatorRegistry.register(MomentumIndicator)`.
It then appears in the Indicators picker and can be used by strategies through
`FrameView.value(MomentumIndicator, params)`.

## Rules

- **Causal**: output `i` may only depend on candles `0..i`. Use the helpers in `Series` (SMA,
  EMA, RMA, WMA, stdev, RSI, ATR); they already respect this.
- Return `null` while warming up or when undefined; never `NaN` or `0` as a placeholder.
- `resolve(params)` fills defaults and clamps to declared bounds; always go through it.
- Volume: check `Instrument.volumeKind`. Dukascopy FX volume is not traded volume.

## Tests to add

1. Hand-calculated values on 5-10 candles.
2. Warm-up: the first `warmup` values are null.
3. No look-ahead: the generic test in `IndicatorTest` (`changing future candles never changes past
   indicator values`) covers every registered built-in; add your indicator to the registry or to
   that test.
4. If a reference implementation exists (TA4J is available in tests), compare after convergence.

## Labels, levels and zones

Besides numeric outputs, `IndicatorResult` can carry `annotations` (a label on a candle, e.g.
"HH" or "BOS") and `segments` (a level or, with `priceTo`, a zone between two candles). Each has a
`knownAt` index: the candle at whose close it became known. The chart draws them; see
`MarketStructureIndicator` and `PatternIndicator`. Test that labels known by a candle do not change
when later candles change (see `MarketStructureIndicatorTest`).

Not supported in this version: user scripts or a scripting language (by design).
