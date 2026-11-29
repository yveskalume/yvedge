# Writing a custom strategy

Strategies live in `core` and implement `StrategyDefinition`. The same code runs in backtests and
(later) in replay automation and live scanning; it never talks to the broker directly. It returns
an `Evaluation` (decisions + explained conditions) and the runner executes it.

```kotlin
object InsideBarStrategy : StrategyDefinition {
    override val id = "inside-bar"
    override val name = "Inside bar breakout"
    override val description = "Trades the break of an inside bar's mother candle."
    override val version = 1                                   // bump when the rules change
    override val parameters = listOf(
        tfParam("timeframe", "Timeframe", Timeframe.H1),       // choice parameter (index into Timeframe)
        ParameterSpec("rr", "Reward : risk", 2.0, 0.5, 10.0, integer = false),
        sessionParam(),
    )
    override fun timeframes(params: Map<String, Double>) = setOf(resolve(params).tf("timeframe"))
    override fun entryTimeframe(params: Map<String, Double>) = resolve(params).tf("timeframe")

    override fun create(params: Map<String, Double>): StrategyInstance {
        val p = resolve(params)
        return StrategyInstance { ctx ->
            val f = ctx.frame(p.tf("timeframe"))
            val mother = f.last(2) ?: return@StrategyInstance Evaluation(state = "Warming up")
            val inside = f.last(1)!!
            val now = f.last()!!
            val isInside = inside.high < mother.high && inside.low > mother.low
            val breakUp = isInside && now.close > mother.high
            val conditions = listOf(
                Condition("Inside bar formed", if (isInside) ConditionStatus.SATISFIED else ConditionStatus.FAILED),
                Condition("Close above the mother bar high", if (breakUp) ConditionStatus.SATISFIED else ConditionStatus.PENDING),
            )
            val decisions = if (breakUp && ctx.positions.isEmpty()) {
                val stop = inside.low
                listOf(Decision.Enter(Side.BUY, stop, now.close + (now.close - stop) * p.d("rr")))
            } else emptyList()
            Evaluation(decisions, conditions, state = if (isInside) "Inside bar" else "Waiting")
        }
    }
}
```

Register it: `StrategyRegistry.register(InsideBarStrategy)`. It then appears on the Strategies and
Backtesting pages with a form generated from `parameters`.

## What a strategy can use (`StrategyContext`)

- `frame(tf)`: closed candles of any timeframe returned by `timeframes()`: `last(k)`, `candle(i)`,
  `size`, `value(indicator, params, output, k)` (cached, causal), `confirmedSwings(left, right)`.
- `positions` (this strategy's open positions), `account` (balance, equity, margin), `bid`/`ask`
  (last close), `time` (simulation time = close of the current candle), `instrument`.

## Decisions

`Enter(side, stopLoss, takeProfit?, riskPercent?)`, `Exit(positionId?, reason)`,
`ModifyStop(positionId, price)`, `ModifyTarget(positionId, price)`. No decision = hold / no action;
explain why with `Condition`s (status pending/failed) so the user sees why the strategy waits.

## Rules

- Deterministic: no randomness, system clock or I/O.
- State inside the instance (e.g. a state machine) may only be derived from candles already seen.
- Never index past `size - 1`; `FrameView` throws if you try.
- Do not compute position sizes; the runner sizes from the risk settings.
- Test with `StrategyHarness.evaluateOver` on a hand-built path (see `StrategyTest`), and add your
  strategy to the future-mutation test in `BacktesterTest`.
