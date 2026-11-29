package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.indicator.AtrIndicator
import dev.yveskalume.yvedge.core.indicator.BollingerIndicator
import dev.yveskalume.yvedge.core.indicator.EmaIndicator
import dev.yveskalume.yvedge.core.indicator.ParameterSpec
import dev.yveskalume.yvedge.core.indicator.RsiIndicator
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.market.TradingSessions
import kotlin.math.abs

/** Session filter shared by the reference strategies. */
val SESSION_CHOICES = listOf("Any time", "London", "New York", "London or New York", "London/New York overlap", "Asian")

fun sessionParam(default: Int = 0) =
    ParameterSpec("session", "Entry session", default.toDouble(), 0.0, (SESSION_CHOICES.size - 1).toDouble(), choices = SESSION_CHOICES,
        description = "Entries are only taken while this session is open (DST-aware). Exits are never blocked.")

fun sessionCondition(time: Long, choice: Int): Condition {
    val active = TradingSessions.active(time).map { it.name }.toSet()
    val ok = when (choice) {
        0 -> true
        1 -> "London" in active
        2 -> "New York" in active
        3 -> "London" in active || "New York" in active
        4 -> "London" in active && "New York" in active
        5 -> "Asian" in active
        else -> true
    }
    val now = if (active.isEmpty()) "no major session open" else active.joinToString("/") + " open"
    return Condition("Session: ${SESSION_CHOICES[choice]}", if (ok) ConditionStatus.SATISFIED else ConditionStatus.FAILED, now)
}

private fun fmt(x: Double?, d: Int = 5) = x?.let { "%.${d}f".format(it) } ?: "n/a"
private fun ok(b: Boolean) = if (b) ConditionStatus.SATISFIED else ConditionStatus.FAILED

// ------------------------------------------------------------------------------------------------
// Strategy A: EMA crossover

object EmaCrossoverStrategy : StrategyDefinition {
    override val id = "ema-crossover"
    override val name = "EMA crossover"
    override val description = "Long when the fast EMA crosses above the slow EMA on a closed candle, short on the opposite cross. " +
        "Stop at a multiple of ATR, target at a reward:risk multiple. An opposite cross closes the open position."
    override val version = 1
    override val parameters = listOf(
        tfParam("timeframe", "Timeframe", Timeframe.H1),
        ParameterSpec("fast", "Fast EMA", 20.0, 2.0, 500.0),
        ParameterSpec("slow", "Slow EMA", 50.0, 3.0, 1000.0),
        ParameterSpec("atr", "ATR period", 14.0, 2.0, 200.0),
        ParameterSpec("slAtr", "Stop (x ATR)", 2.0, 0.1, 20.0, integer = false),
        ParameterSpec("rr", "Reward : risk", 2.0, 0.2, 20.0, integer = false),
        sessionParam(),
    )

    override fun timeframes(params: Map<String, Double>) = setOf(resolve(params).tf("timeframe"))
    override fun entryTimeframe(params: Map<String, Double>) = resolve(params).tf("timeframe")

    override fun create(params: Map<String, Double>): StrategyInstance {
        val p = resolve(params)
        require(p.i("fast") < p.i("slow")) { "The fast EMA period must be shorter than the slow one" }
        return StrategyInstance { ctx ->
            val f = ctx.frame(p.tf("timeframe"))
            val fast = mapOf("period" to p.d("fast")); val slow = mapOf("period" to p.d("slow"))
            val f0 = f.value(EmaIndicator, fast); val f1 = f.value(EmaIndicator, fast, k = 1)
            val s0 = f.value(EmaIndicator, slow); val s1 = f.value(EmaIndicator, slow, k = 1)
            val atr = f.value(AtrIndicator, mapOf("period" to p.d("atr")))
            val close = f.last()?.close
            if (f0 == null || f1 == null || s0 == null || s1 == null || atr == null || close == null) {
                return@StrategyInstance Evaluation(conditions = listOf(Condition("Indicators warmed up", ConditionStatus.PENDING, "need ${p.i("slow") + 1} closed bars")), state = "Warming up")
            }
            val up = f1 <= s1 && f0 > s0
            val down = f1 >= s1 && f0 < s0
            val conds = listOf(
                Condition("EMA ${p.i("fast")} crossed above EMA ${p.i("slow")}", ok(up), "${fmt(f0)} vs ${fmt(s0)}"),
                Condition("EMA ${p.i("fast")} crossed below EMA ${p.i("slow")}", ok(down), "${fmt(f0)} vs ${fmt(s0)}"),
            )
            val decisions = mutableListOf<Decision>()
            val open = ctx.positions
            if (up) open.filter { it.side == Side.SELL }.forEach { decisions += Decision.Exit(it.id, "Opposite (bullish) crossover") }
            if (down) open.filter { it.side == Side.BUY }.forEach { decisions += Decision.Exit(it.id, "Opposite (bearish) crossover") }
            val session = sessionCondition(ctx.time, p.i("session"))
            val side = if (up) Side.BUY else if (down) Side.SELL else null
            if (side != null && open.none { it.side == side } && session.status == ConditionStatus.SATISFIED) {
                val risk = atr * p.d("slAtr")
                val sl = if (side == Side.BUY) close - risk else close + risk
                val tp = if (side == Side.BUY) close + risk * p.d("rr") else close - risk * p.d("rr")
                decisions += Decision.Enter(side, sl, tp)
            }
            Evaluation(decisions, conds + session, state = if (side == null) "No crossover" else "${side} crossover")
        }
    }
}

// ------------------------------------------------------------------------------------------------
// Strategy C: RSI mean reversion

object RsiMeanReversionStrategy : StrategyDefinition {
    override val id = "rsi-mean-reversion"
    override val name = "RSI mean reversion"
    override val description = "Long when RSI crosses back above the oversold level, short when it crosses back below overbought. " +
        "Optional regime filter: longs only above the trend EMA, shorts only below it. Exits at the RSI exit level, the stop or the target."
    override val version = 1
    override val parameters = listOf(
        tfParam("timeframe", "Timeframe", Timeframe.H1),
        ParameterSpec("rsi", "RSI period", 14.0, 2.0, 200.0),
        ParameterSpec("oversold", "Oversold", 30.0, 1.0, 49.0, integer = false),
        ParameterSpec("overbought", "Overbought", 70.0, 51.0, 99.0, integer = false),
        ParameterSpec("exit", "Exit RSI level", 50.0, 1.0, 99.0, integer = false),
        ParameterSpec("regime", "Regime filter EMA (0 = off)", 200.0, 0.0, 1000.0),
        ParameterSpec("atr", "ATR period", 14.0, 2.0, 200.0),
        ParameterSpec("slAtr", "Stop (x ATR)", 1.5, 0.1, 20.0, integer = false),
        ParameterSpec("rr", "Reward : risk", 1.5, 0.2, 20.0, integer = false),
        sessionParam(),
    )

    override fun timeframes(params: Map<String, Double>) = setOf(resolve(params).tf("timeframe"))
    override fun entryTimeframe(params: Map<String, Double>) = resolve(params).tf("timeframe")

    override fun create(params: Map<String, Double>): StrategyInstance {
        val p = resolve(params)
        return StrategyInstance { ctx ->
            val f = ctx.frame(p.tf("timeframe"))
            val rp = mapOf("period" to p.d("rsi"))
            val r0 = f.value(RsiIndicator, rp); val r1 = f.value(RsiIndicator, rp, k = 1)
            val atr = f.value(AtrIndicator, mapOf("period" to p.d("atr")))
            val close = f.last()?.close
            val regimeN = p.i("regime")
            val trend = if (regimeN > 0) f.value(EmaIndicator, mapOf("period" to regimeN.toDouble())) else null
            if (r0 == null || r1 == null || atr == null || close == null || (regimeN > 0 && trend == null)) {
                return@StrategyInstance Evaluation(conditions = listOf(Condition("Indicators warmed up", ConditionStatus.PENDING)), state = "Warming up")
            }
            val decisions = mutableListOf<Decision>()
            for (pos in ctx.positions) {
                if (pos.side == Side.BUY && r0 >= p.d("exit")) decisions += Decision.Exit(pos.id, "RSI reached ${fmt(p.d("exit"), 0)}")
                if (pos.side == Side.SELL && r0 <= p.d("exit")) decisions += Decision.Exit(pos.id, "RSI reached ${fmt(p.d("exit"), 0)}")
            }
            val longSig = r1 < p.d("oversold") && r0 >= p.d("oversold")
            val shortSig = r1 > p.d("overbought") && r0 <= p.d("overbought")
            val regimeLong = trend == null || close > trend
            val regimeShort = trend == null || close < trend
            val session = sessionCondition(ctx.time, p.i("session"))
            val conds = listOf(
                Condition("RSI crossed up through ${fmt(p.d("oversold"), 0)}", ok(longSig), "RSI ${fmt(r1, 1)} -> ${fmt(r0, 1)}"),
                Condition("RSI crossed down through ${fmt(p.d("overbought"), 0)}", ok(shortSig), "RSI ${fmt(r1, 1)} -> ${fmt(r0, 1)}"),
                Condition(if (regimeN > 0) "Regime: price vs EMA $regimeN" else "Regime filter off", if (regimeN == 0) ConditionStatus.SATISFIED else ok((longSig && regimeLong) || (shortSig && regimeShort) || (!longSig && !shortSig)),
                    trend?.let { "close ${fmt(close)} / EMA ${fmt(it)}" } ?: ""),
                session,
            )
            if (ctx.positions.isEmpty() && session.status == ConditionStatus.SATISFIED) {
                val risk = atr * p.d("slAtr")
                if (longSig && regimeLong) decisions += Decision.Enter(Side.BUY, close - risk, close + risk * p.d("rr"))
                else if (shortSig && regimeShort) decisions += Decision.Enter(Side.SELL, close + risk, close - risk * p.d("rr"))
            }
            Evaluation(decisions, conds, state = if (ctx.positions.isEmpty()) "Flat" else "In position")
        }
    }
}

// ------------------------------------------------------------------------------------------------
// Strategy D: Bollinger Bands breakout

object BollingerBreakoutStrategy : StrategyDefinition {
    override val id = "bollinger-breakout"
    override val name = "Bollinger Bands breakout"
    override val description = "Volatility breakout: long on a fresh close above the upper band, short on a fresh close below the lower band. " +
        "Optional squeeze filter requires the band width to be below its median of the last N bars before the breakout. " +
        "Positions are closed when price closes back across the middle band."
    override val version = 1
    override val parameters = listOf(
        tfParam("timeframe", "Timeframe", Timeframe.H1),
        ParameterSpec("period", "Band period", 20.0, 2.0, 500.0),
        ParameterSpec("k", "Std. deviations", 2.0, 0.5, 5.0, integer = false),
        ParameterSpec("squeeze", "Squeeze lookback (0 = off)", 100.0, 0.0, 1000.0),
        ParameterSpec("atr", "ATR period", 14.0, 2.0, 200.0),
        ParameterSpec("slAtr", "Stop (x ATR)", 1.5, 0.1, 20.0, integer = false),
        ParameterSpec("rr", "Reward : risk", 2.0, 0.2, 20.0, integer = false),
        sessionParam(),
    )

    override fun timeframes(params: Map<String, Double>) = setOf(resolve(params).tf("timeframe"))
    override fun entryTimeframe(params: Map<String, Double>) = resolve(params).tf("timeframe")

    override fun create(params: Map<String, Double>): StrategyInstance {
        val p = resolve(params)
        val bp = mapOf("period" to p.d("period"), "k" to p.d("k"))
        return StrategyInstance { ctx ->
            val f = ctx.frame(p.tf("timeframe"))
            val up0 = f.value(BollingerIndicator, bp, "upper"); val up1 = f.value(BollingerIndicator, bp, "upper", 1)
            val lo0 = f.value(BollingerIndicator, bp, "lower"); val lo1 = f.value(BollingerIndicator, bp, "lower", 1)
            val mid = f.value(BollingerIndicator, bp, "middle")
            val atr = f.value(AtrIndicator, mapOf("period" to p.d("atr")))
            val c0 = f.last()?.close; val c1 = f.last(1)?.close
            if (up0 == null || up1 == null || lo0 == null || lo1 == null || mid == null || atr == null || c0 == null || c1 == null) {
                return@StrategyInstance Evaluation(conditions = listOf(Condition("Indicators warmed up", ConditionStatus.PENDING)), state = "Warming up")
            }
            val decisions = mutableListOf<Decision>()
            for (pos in ctx.positions) {
                if (pos.side == Side.BUY && c0 < mid) decisions += Decision.Exit(pos.id, "Closed back below the middle band")
                if (pos.side == Side.SELL && c0 > mid) decisions += Decision.Exit(pos.id, "Closed back above the middle band")
            }
            val n = p.i("squeeze")
            // Squeeze measured on the bar BEFORE the breakout so the breakout bar's expansion does not count.
            val squeeze = if (n == 0) true else {
                val widths = (1..n).mapNotNull { k ->
                    val u = f.value(BollingerIndicator, bp, "upper", k); val l = f.value(BollingerIndicator, bp, "lower", k); val m = f.value(BollingerIndicator, bp, "middle", k)
                    if (u == null || l == null || m == null || m == 0.0) null else (u - l) / m
                }
                if (widths.size < n) false else widths.first() <= widths.sorted()[widths.size / 2]
            }
            val longSig = c1 <= up1 && c0 > up0
            val shortSig = c1 >= lo1 && c0 < lo0
            val session = sessionCondition(ctx.time, p.i("session"))
            val conds = listOf(
                Condition("Fresh close above upper band", ok(longSig), "close ${fmt(c0)} / upper ${fmt(up0)}"),
                Condition("Fresh close below lower band", ok(shortSig), "close ${fmt(c0)} / lower ${fmt(lo0)}"),
                Condition(if (n == 0) "Squeeze filter off" else "Band width below its $n-bar median before the breakout", if (n == 0) ConditionStatus.SATISFIED else ok(squeeze)),
                session,
            )
            if (ctx.positions.isEmpty() && squeeze && session.status == ConditionStatus.SATISFIED) {
                val risk = atr * p.d("slAtr")
                if (longSig) decisions += Decision.Enter(Side.BUY, c0 - risk, c0 + risk * p.d("rr"))
                else if (shortSig) decisions += Decision.Enter(Side.SELL, c0 + risk, c0 - risk * p.d("rr"))
            }
            Evaluation(decisions, conds, state = if (ctx.positions.isEmpty()) "Flat" else "In position")
        }
    }
}

object StrategyRegistry {
    private val builtins: List<StrategyDefinition> = listOf(BreakoutRetestStrategy, EmaCrossoverStrategy, RsiMeanReversionStrategy, BollingerBreakoutStrategy)
    private val custom = mutableListOf<StrategyDefinition>()
    val all: List<StrategyDefinition> get() = builtins + custom
    fun get(id: String): StrategyDefinition? = all.firstOrNull { it.id == id }
    fun register(def: StrategyDefinition) {
        require(all.none { it.id == def.id }) { "Duplicate strategy id ${def.id}" }
        custom += def
    }
}

internal fun near(a: Double, b: Double, tol: Double) = abs(a - b) <= tol
