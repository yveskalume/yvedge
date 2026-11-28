package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.indicator.AtrIndicator
import dev.yveskalume.yvedge.core.indicator.EmaIndicator
import dev.yveskalume.yvedge.core.indicator.ParameterSpec
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Timeframe
import kotlinx.serialization.Serializable

@Serializable
enum class SetupPhase { WAITING_FOR_BREAKOUT, WAITING_FOR_RETEST, WAITING_FOR_CONFIRMATION }

/**
 * Strategy B: breakout and retest, implemented as an explicit state machine per direction.
 *
 * Long rules (shorts are the exact mirror, see [Mirror]):
 * 1. Trend: the latest CLOSED trend-timeframe candle closes above EMA(n), and EMA(n) is higher
 *    than it was `slopeBars` closed candles earlier.
 * 2. Resistance: confirmed swing highs (pivot with `swingLeft`/`swingRight` bars; a swing is only
 *    used once its `swingRight` confirmation bars have closed) from the last `lookback` entry bars,
 *    clustered within `clusterAtr` x ATR. A level must not have been closed above since its last
 *    swing, and is used once.
 * 3. Breakout: an entry-timeframe candle closes above the level by at least `breakoutAtr` x ATR.
 *    Zone = level +/- `retestAtr` x ATR.
 * 4. Retest: within `maxRetestBars` candles price trades back into the zone (low <= zone top).
 *    A close below the zone invalidates the setup.
 * 5. Confirmation: within `maxConfirmBars` candles of the retest, a bullish candle (body >=
 *    `bodyPct` of its range) closes above the zone.
 * 6. Entry at the next available price (next bar open, handled by the execution engine), stop
 *    below the lowest low since the retest minus `bufferAtr` x ATR, target at `rr` x risk.
 *
 * All tolerances are ATR multiples so the same parameters work for EUR/USD and XAU/USD.
 */
object BreakoutRetestStrategy : StrategyDefinition {
    override val id = "breakout-retest"
    override val name = "Breakout and retest"
    override val description = "Multi-timeframe breakout of a confirmed swing level, retest of the breakout zone and a confirmation candle, " +
        "in the direction of the higher-timeframe EMA trend. Implemented as an explicit state machine."
    override val version = 1
    override val parameters = listOf(
        tfParam("trendTf", "Trend timeframe", Timeframe.H1),
        tfParam("entryTf", "Entry timeframe", Timeframe.M15),
        ParameterSpec("trendEma", "Trend EMA", 50.0, 2.0, 500.0),
        ParameterSpec("slopeBars", "EMA slope lookback (trend bars)", 5.0, 1.0, 100.0),
        ParameterSpec("swingLeft", "Swing lookback (bars left)", 5.0, 1.0, 50.0),
        ParameterSpec("swingRight", "Swing confirmation delay (bars)", 3.0, 1.0, 50.0),
        ParameterSpec("lookback", "Level lookback (entry bars)", 120.0, 10.0, 2000.0),
        ParameterSpec("clusterAtr", "Level clustering tolerance (x ATR)", 0.25, 0.0, 5.0, integer = false),
        ParameterSpec("breakoutAtr", "Minimum breakout distance (x ATR)", 0.10, 0.0, 5.0, integer = false),
        ParameterSpec("retestAtr", "Retest tolerance (x ATR)", 0.20, 0.0, 5.0, integer = false),
        ParameterSpec("maxRetestBars", "Max bars to wait for retest", 12.0, 1.0, 500.0),
        ParameterSpec("maxConfirmBars", "Max bars to wait for confirmation (signal expiry)", 4.0, 1.0, 100.0),
        ParameterSpec("bodyPct", "Confirmation body (% of range)", 0.30, 0.0, 1.0, integer = false),
        ParameterSpec("bufferAtr", "Stop buffer (x ATR)", 0.25, 0.0, 5.0, integer = false),
        ParameterSpec("atr", "ATR period", 14.0, 2.0, 200.0),
        ParameterSpec("rr", "Reward : risk", 2.0, 0.2, 20.0, integer = false),
        ParameterSpec("maxTradesDay", "Max trades per day", 2.0, 1.0, 50.0),
        sessionParam(default = 3),
    )

    override fun timeframes(params: Map<String, Double>): Set<Timeframe> = resolve(params).let { setOf(it.tf("trendTf"), it.tf("entryTf")) }
    override fun entryTimeframe(params: Map<String, Double>) = resolve(params).tf("entryTf")

    override fun create(params: Map<String, Double>): StrategyInstance {
        val p = resolve(params)
        require(p.tf("trendTf").millis >= p.tf("entryTf").millis) { "The trend timeframe must not be lower than the entry timeframe" }
        return Instance(p)
    }

    /** Maps prices so that the short side can run the long-side logic unchanged. */
    private class Mirror(val sign: Int) {
        fun price(x: Double) = sign * x
        fun high(c: Candle) = if (sign > 0) c.high else -c.low
        fun low(c: Candle) = if (sign > 0) c.low else -c.high
        val swingType = if (sign > 0) SwingType.HIGH else SwingType.LOW
        val side = if (sign > 0) Side.BUY else Side.SELL
        val label = if (sign > 0) "Long" else "Short"
        val levelName = if (sign > 0) "resistance" else "support"
    }

    private class SideState(val m: Mirror) {
        var phase = SetupPhase.WAITING_FOR_BREAKOUT
        var level = 0.0
        var zoneLow = 0.0
        var zoneHigh = 0.0
        var waited = 0
        var extreme = 0.0
        val used = mutableListOf<Double>()
        fun reset() { phase = SetupPhase.WAITING_FOR_BREAKOUT; waited = 0 }
    }

    private class Instance(val p: Map<String, Double>) : StrategyInstance {
        private val long = SideState(Mirror(1))
        private val short = SideState(Mirror(-1))
        private var lastIndex = -1
        private var day = Long.MIN_VALUE
        private var entriesToday = 0

        override fun evaluate(ctx: StrategyContext): Evaluation {
            val f = ctx.frame(p.tf("entryTf"))
            val k = f.size - 1
            if (k <= lastIndex) return Evaluation(state = "No new candle")
            lastIndex = k
            val d = Math.floorDiv(ctx.time, 86_400_000L)
            if (d != day) { day = d; entriesToday = 0 }

            val atr = f.value(AtrIndicator, mapOf("period" to p.d("atr")))
            val t = ctx.frame(p.tf("trendTf"))
            val ema = mapOf("period" to p.d("trendEma"))
            val e0 = t.value(EmaIndicator, ema)
            val eN = t.value(EmaIndicator, ema, k = p.i("slopeBars"))
            val tClose = t.last()?.close
            if (atr == null || e0 == null || eN == null || tClose == null || k < 1) {
                return Evaluation(conditions = listOf(Condition("Indicators warmed up", ConditionStatus.PENDING, "ATR and ${p.tf("trendTf")} EMA ${p.i("trendEma")} need more closed bars")), state = "Warming up")
            }
            val decisions = mutableListOf<Decision>()
            val conditions = mutableListOf<Condition>()
            val session = sessionCondition(ctx.time, p.i("session"))
            for (s in listOf(long, short)) {
                val m = s.m
                val trendOk = m.price(tClose) > m.price(e0) && m.price(e0) > m.price(eN)
                val trendCond = Condition("${m.label}: ${p.tf("trendTf")} close ${if (m.sign > 0) "above" else "below"} EMA ${p.i("trendEma")} and EMA ${if (m.sign > 0) "rising" else "falling"}",
                    if (trendOk) ConditionStatus.SATISFIED else ConditionStatus.FAILED, "close %.5f, EMA %.5f, EMA %d bars ago %.5f".format(tClose, e0, p.i("slopeBars"), eN))
                val entryAllowed = ctx.positions.isEmpty() && entriesToday < p.i("maxTradesDay") && session.status == ConditionStatus.SATISFIED
                val result = step(s, f, k, atr, trendOk)
                conditions += trendCond
                conditions += result.conditions
                if (result.entry != null) {
                    if (!entryAllowed) {
                        conditions += Condition("${m.label}: entry allowed now", ConditionStatus.FAILED, when {
                            ctx.positions.isNotEmpty() -> "already in a position"
                            entriesToday >= p.i("maxTradesDay") -> "maximum of ${p.i("maxTradesDay")} trades today reached"
                            else -> session.detail
                        })
                    } else if (decisions.none { it is Decision.Enter }) {
                        decisions += result.entry
                        entriesToday++
                    }
                }
            }
            conditions += session
            val state = listOf(long, short).joinToString(" / ") { "${it.m.label}: ${it.phase.name.lowercase().replace('_', ' ')}" }
            return Evaluation(decisions, conditions, state)
        }

        private class StepResult(val conditions: List<Condition>, val entry: Decision.Enter?)

        private fun step(s: SideState, f: FrameView, k: Int, atr: Double, trendOk: Boolean): StepResult {
            val m = s.m
            val c = f.candle(k)
            val close = m.price(c.close); val open = m.price(c.open); val hi = m.high(c); val lo = m.low(c)
            val conds = mutableListOf<Condition>()
            val tag = m.label
            fun fmtP(x: Double) = "%.5f".format(m.price(x))

            when (s.phase) {
                SetupPhase.WAITING_FOR_BREAKOUT -> {
                    val level = findBrokenLevel(s, f, k, atr)
                    if (level == null) {
                        conds += Condition("$tag: breakout of a confirmed ${m.levelName}", ConditionStatus.PENDING, "no confirmed ${m.levelName} broken by %.2f ATR on this close".format(p.d("breakoutAtr")))
                    } else if (!trendOk) {
                        conds += Condition("$tag: breakout of ${m.levelName} ${fmtP(level)}", ConditionStatus.FAILED, "ignored: higher-timeframe trend does not agree")
                        s.used += level
                    } else {
                        s.phase = SetupPhase.WAITING_FOR_RETEST
                        s.level = level
                        s.zoneLow = level - p.d("retestAtr") * atr
                        s.zoneHigh = level + p.d("retestAtr") * atr
                        s.waited = 0
                        s.used += level
                        conds += Condition("$tag: breakout of ${m.levelName} ${fmtP(level)}", ConditionStatus.SATISFIED, "close ${fmtP(close)}; zone ${fmtP(minOf(s.zoneLow, s.zoneHigh))}-${fmtP(maxOf(s.zoneLow, s.zoneHigh))}")
                    }
                    return StepResult(conds, null)
                }
                SetupPhase.WAITING_FOR_RETEST -> {
                    s.waited++
                    conds += Condition("$tag: breakout of ${m.levelName} ${fmtP(s.level)}", ConditionStatus.SATISFIED)
                    if (close < s.zoneLow) {
                        conds += Condition("$tag: setup still valid", ConditionStatus.INVALIDATED, "closed back through the breakout zone")
                        s.reset(); return StepResult(conds, null)
                    }
                    if (lo <= s.zoneHigh) {
                        s.phase = SetupPhase.WAITING_FOR_CONFIRMATION
                        s.extreme = lo
                        s.waited = 0
                        conds += Condition("$tag: retest of the breakout zone", ConditionStatus.SATISFIED, "price returned to ${fmtP(lo)}")
                        return confirm(s, close, open, hi, lo, atr, trendOk, conds, sameBar = true)
                    }
                    if (s.waited >= p.i("maxRetestBars")) {
                        conds += Condition("$tag: retest within ${p.i("maxRetestBars")} bars", ConditionStatus.INVALIDATED, "expired")
                        s.reset(); return StepResult(conds, null)
                    }
                    conds += Condition("$tag: retest of the breakout zone", ConditionStatus.PENDING, "${s.waited}/${p.i("maxRetestBars")} bars")
                    return StepResult(conds, null)
                }
                SetupPhase.WAITING_FOR_CONFIRMATION -> {
                    conds += Condition("$tag: breakout of ${m.levelName} ${fmtP(s.level)}", ConditionStatus.SATISFIED)
                    conds += Condition("$tag: retest of the breakout zone", ConditionStatus.SATISFIED)
                    s.extreme = minOf(s.extreme, lo)
                    s.waited++
                    return confirm(s, close, open, hi, lo, atr, trendOk, conds, sameBar = false)
                }
            }
        }

        private fun confirm(s: SideState, close: Double, open: Double, hi: Double, lo: Double, atr: Double, trendOk: Boolean, conds: MutableList<Condition>, sameBar: Boolean): StepResult {
            val m = s.m
            val tag = m.label
            if (close < s.zoneLow) {
                conds += Condition("$tag: setup still valid", ConditionStatus.INVALIDATED, "closed back through the breakout zone")
                s.reset(); return StepResult(conds, null)
            }
            val range = hi - lo
            val body = close - open
            val confirmed = body > 0 && (range <= 0 || body >= p.d("bodyPct") * range) && close > s.zoneHigh
            if (confirmed) {
                if (!trendOk) {
                    conds += Condition("$tag: confirmation candle", ConditionStatus.INVALIDATED, "confirmed, but the higher-timeframe trend no longer agrees")
                    s.reset(); return StepResult(conds, null)
                }
                val stop = s.extreme - p.d("bufferAtr") * atr
                val risk = close - stop
                val target = close + p.d("rr") * risk
                conds += Condition("$tag: ${if (m.sign > 0) "bullish" else "bearish"} confirmation candle closed beyond the zone", ConditionStatus.SATISFIED,
                    "close %.5f, stop %.5f (retest extreme - %.2f ATR), target %.5f (1:%.1f)".format(m.price(close), m.price(stop), p.d("bufferAtr"), m.price(target), p.d("rr")))
                s.reset()
                return StepResult(conds, Decision.Enter(m.side, m.price(stop), m.price(target)))
            }
            if (!sameBar && s.waited >= p.i("maxConfirmBars")) {
                conds += Condition("$tag: confirmation within ${p.i("maxConfirmBars")} bars", ConditionStatus.INVALIDATED, "signal expired")
                s.reset(); return StepResult(conds, null)
            }
            conds += Condition("$tag: confirmation candle", ConditionStatus.PENDING, "needs a ${if (m.sign > 0) "bullish" else "bearish"} body of %.0f%% closing beyond the zone".format(p.d("bodyPct") * 100))
            return StepResult(conds, null)
        }

        /** Highest (mirrored) clustered swing level broken by bar k, not broken before and not used yet. */
        private fun findBrokenLevel(s: SideState, f: FrameView, k: Int, atr: Double): Double? {
            val m = s.m
            val tol = p.d("clusterAtr") * atr
            val swings = f.confirmedSwings(p.i("swingLeft"), p.i("swingRight"))
                .filter { it.type == m.swingType && it.index >= k - p.i("lookback") && it.index < k }
            if (swings.isEmpty()) return null
            val close = m.price(f.candle(k).close)
            val minDist = p.d("breakoutAtr") * atr
            var best: Double? = null
            for ((lo, hi, _) in MarketStructure.clusters(swings.map { m.price(it.price) }, tol)) {
                val level = hi
                if (close <= level + minDist) continue
                if (s.used.any { near(it, level, maxOf(tol, 1e-9)) }) continue
                val lastSwing = swings.filter { m.price(it.price) in lo..hi }.maxOf { it.index }
                // The level must not have been closed beyond between its last swing and the previous bar.
                val brokenBefore = (lastSwing + 1 until k).any { m.price(f.candle(it).close) > level }
                if (brokenBefore) continue
                if (best == null || level > best) best = level
            }
            return best
        }
    }
}
