package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.backtest.BacktestConfig
import dev.yveskalume.yvedge.core.backtest.Backtester
import dev.yveskalume.yvedge.core.bd
import dev.yveskalume.yvedge.core.execution.RiskLimits
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.randomWalk
import dev.yveskalume.yvedge.core.t
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RuleStrategyTest {
    private val json = Json { classDiscriminator = "kind"; encodeDefaults = true }
    private val fast = Operand.Ind("ema", mapOf("period" to 10.0))
    private val slow = Operand.Ind("ema", mapOf("period" to 30.0))

    private val emaRules = RuleStrategySpec(
        name = "EMA 10/30 rules",
        entryTimeframe = Timeframe.M15,
        long = RuleSide(Cond.CrossAbove(fast, slow), StopRule.Atr(2.0, 14), 2.0),
        short = RuleSide(Cond.CrossBelow(fast, slow), StopRule.Atr(2.0, 14), 2.0),
    )

    @Test
    fun `rule-built EMA crossover matches the coded strategy`() {
        val data = randomWalk(8_000, seed = 31, step = 0.0006)
        val coded = evaluateOver(EmaCrossoverStrategy, mapOf("timeframe" to Timeframe.M15.ordinal.toDouble(), "fast" to 10.0, "slow" to 30.0), data)
            .flatMap { (time, e) -> e.decisions.filterIsInstance<Decision.Enter>().map { time to it } }
        val rules = evaluateOver(RuleStrategy(emaRules), emptyMap(), data)
            .flatMap { (time, e) -> e.decisions.filterIsInstance<Decision.Enter>().map { time to it } }
        assertTrue(coded.size > 10)
        assertEquals(coded.map { it.first to it.second.side }, rules.map { it.first to it.second.side })
        coded.zip(rules).forEach { (a, b) ->
            assertEquals(a.second.stopLoss, b.second.stopLoss, 1e-12)
            assertEquals(a.second.takeProfit!!, b.second.takeProfit!!, 1e-12)
        }
    }

    @Test
    fun `specs round-trip through versioned JSON`() {
        val spec = emaRules.copy(
            long = emaRules.long!!.copy(condition = Cond.All(listOf(
                Cond.CrossAbove(fast, slow),
                Cond.Compare(Operand.Price(PriceField.CLOSE, Timeframe.H1), CompareOp.GT, Operand.Ind("ema", mapOf("period" to 50.0), timeframe = Timeframe.H1)),
                Cond.Not(Cond.Session(5)),
                Cond.AnyOf(listOf(Cond.Structure(bullish = true), Cond.Compare(Operand.Ind("rsi"), CompareOp.GT, Operand.Const(50.0)))),
            ))),
            exitLong = Cond.CrossBelow(fast, slow),
        )
        val text = json.encodeToString(RuleStrategySpec.serializer(), spec)
        assertTrue(text.contains("\"kind\":\"crossAbove\"") && text.contains("\"formatVersion\":1"))
        assertEquals(spec, json.decodeFromString(RuleStrategySpec.serializer(), text))
        assertEquals(setOf(Timeframe.M15, Timeframe.H1), RuleStrategy(spec).timeframes(emptyMap()))
    }

    @Test
    fun `invalid specs are rejected with readable reasons`() {
        val bad = RuleStrategySpec(
            name = "bad",
            long = RuleSide(Cond.All(listOf(
                Cond.Compare(Operand.Ind("nope"), CompareOp.GT, Operand.Const(1.0)),
                Cond.Compare(Operand.Ind("bb", output = "value"), CompareOp.GT, Operand.Const(1.0)),
                Cond.AnyOf(emptyList()),
            )), rewardRisk = -1.0),
        )
        val e = assertFailsWith<RuleValidationException> { RuleStrategy(bad) }
        assertTrue(e.problems.any { it.contains("unknown indicator 'nope'") }, e.problems.toString())
        assertTrue(e.problems.any { it.contains("has no output 'value'") })
        assertTrue(e.problems.any { it.contains("OR group is empty") })
        assertTrue(e.problems.any { it.contains("reward:risk") })
        assertFailsWith<RuleValidationException> { RuleStrategy(RuleStrategySpec(name = "empty")) }
    }

    @Test
    fun `rule strategies backtest deterministically without seeing the future`() {
        val data = randomWalk(10_000, seed = 5, step = 0.0006)
        val spec = emaRules.copy(long = emaRules.long!!.copy(condition = Cond.All(listOf(Cond.CrossAbove(fast, slow), Cond.Structure(bullish = true)))))
        val cfg = BacktestConfig(RuleStrategy.ID, emptyMap(), "EURUSD", t(1440), t(10_000), limits = RiskLimits(maxRiskPerTradePercent = bd("5")), riskPercent = bd("1"))
        val a = Backtester.run(Instrument.EURUSD, data, cfg, RuleStrategy(spec))
        assertEquals(a.trades, Backtester.run(Instrument.EURUSD, data, cfg, RuleStrategy(spec)).trades)
        val cut = t(6_000)
        val altered = data.map { if (it.time < cut) it else it.copy(bid = it.bid.copy(close = it.bid.close - 0.003, low = it.bid.low - 0.003)) }
        val b = Backtester.run(Instrument.EURUSD, altered, cfg, RuleStrategy(spec))
        assertEquals(a.log.filter { it.time < cut }, b.log.filter { it.time < cut })
        assertTrue(a.trades.isNotEmpty())
    }
}
