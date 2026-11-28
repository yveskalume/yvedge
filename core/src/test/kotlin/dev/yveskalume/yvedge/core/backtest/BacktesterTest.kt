package dev.yveskalume.yvedge.core.backtest

import dev.yveskalume.yvedge.core.bd
import dev.yveskalume.yvedge.core.execution.AskSource
import dev.yveskalume.yvedge.core.execution.ExecutionConfig
import dev.yveskalume.yvedge.core.execution.ExitReason
import dev.yveskalume.yvedge.core.execution.RiskLimits
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.execution.Trade
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.randomWalk
import dev.yveskalume.yvedge.core.strategy.BollingerBreakoutStrategy
import dev.yveskalume.yvedge.core.strategy.BreakoutRetestStrategy
import dev.yveskalume.yvedge.core.strategy.EmaCrossoverStrategy
import dev.yveskalume.yvedge.core.strategy.RsiMeanReversionStrategy
import dev.yveskalume.yvedge.core.t
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BacktesterTest {
    // ~10 days of synthetic M1 data (random walk, clearly not market data).
    private val data: List<MarketBar> = randomWalk(14_400, seed = 2024, step = 0.0006)
    private val config = BacktestConfig(
        strategyId = EmaCrossoverStrategy.id,
        params = mapOf("timeframe" to 2.0, "fast" to 10.0, "slow" to 30.0), // M15
        symbol = "EURUSD",
        from = t(1440),
        to = t(14_400),
        execution = ExecutionConfig(commissionPerLotPerSide = bd("3.5")),
        limits = RiskLimits(maxRiskPerTradePercent = bd("5")),
        riskPercent = bd("1"),
    )

    @Test
    fun `backtests are deterministic`() {
        val a = Backtester.run(Instrument.EURUSD, data, config, EmaCrossoverStrategy)
        val b = Backtester.run(Instrument.EURUSD, data, config, EmaCrossoverStrategy)
        assertTrue(a.trades.size > 5, "expected some trades, got ${a.trades.size}")
        assertEquals(a.trades, b.trades)
        assertEquals(a.metrics, b.metrics)
        assertEquals(a.dataFingerprint, b.dataFingerprint)
        assertEquals(a.log, b.log)
    }

    @Test
    fun `changing future candles does not change past decisions or trades`() {
        val cut = t(8_000)
        val altered = data.map { if (it.time < cut) it else it.copy(bid = it.bid.copy(close = it.bid.close + 0.002, high = it.bid.high + 0.002), ask = it.ask!!.copy(close = it.ask!!.close + 0.002, high = it.ask!!.high + 0.002)) }
        for (strategy in listOf(EmaCrossoverStrategy, BreakoutRetestStrategy, RsiMeanReversionStrategy, BollingerBreakoutStrategy)) {
            val cfg = config.copy(strategyId = strategy.id, params = if (strategy == EmaCrossoverStrategy) config.params else emptyMap())
            val a = Backtester.run(Instrument.EURUSD, data, cfg, strategy)
            val b = Backtester.run(Instrument.EURUSD, altered, cfg, strategy)
            assertEquals(a.trades.filter { it.exitTime < cut - 60_000 }, b.trades.filter { it.exitTime < cut - 60_000 }, strategy.id)
            assertEquals(a.log.filter { it.time < cut }, b.log.filter { it.time < cut }, strategy.id)
        }
    }

    @Test
    fun `positions are sized from risk and closed at the end of the window`() {
        val r = Backtester.run(Instrument.EURUSD, data, config, EmaCrossoverStrategy)
        val t = r.trades
        // Every trade risks at most ~1% of equity at the stop (rounded down to the lot step).
        for (trade in t.filter { it.exitReason != ExitReason.END_OF_DATA }) {
            assertTrue(trade.riskAmount!! <= bd("110"), "risk ${trade.riskAmount} too large")
            assertEquals(AskSource.DATA, trade.askSource)
            assertTrue(trade.entryTime >= config.from)
        }
        assertTrue(r.trades.all { it.exitTime <= config.to })
        assertEquals(r.metrics.trades, r.trades.size)
        assertEquals(r.metrics.finalCapital, (bd("10000.00") + r.trades.fold(BigDecimal.ZERO) { a, x -> a + x.netPnl }).setScale(2))
        assertTrue(r.entryContexts.keys.containsAll(r.trades.map { it.positionId }))
        assertTrue(r.warnings.any { it.startsWith("Overfitting risk") })
    }

    @Test
    fun `equity curve is sampled across the whole window and ends at final capital`() {
        val r = Backtester.run(Instrument.EURUSD, data, config, EmaCrossoverStrategy)
        assertTrue(r.equity.size > 1000, "only ${r.equity.size} equity points")
        assertEquals(r.equity.map { it.time }, r.equity.map { it.time }.sorted())
        assertEquals(r.equity.size, r.equity.map { it.time }.toSet().size, "duplicate timestamps")
        assertTrue(r.equity.first().time < config.from + 10 * 60_000L)
        assertEquals(r.metrics.finalCapital, r.equity.last().balance)
        assertEquals(r.equity.last().balance, r.equity.last().equity)
    }

    private fun trade(id: Long, net: String, side: Side = Side.BUY, r: String? = null, entry: Long = t(0), exit: Long = t(60)) = Trade(
        id, id, "EURUSD", side, bd("1.00"), entry, bd("1.10000"), exit, bd("1.10100"), bd("1.09900"), bd("1.10200"),
        bd(net), bd("0"), bd("0"), bd(net), bd("100.00"), r?.let(::bd), ExitReason.MANUAL, false, false, bd("0.00010"),
        AskSource.DATA, "test", "", "",
    )

    @Test
    fun `metrics match hand calculations`() {
        val trades = listOf(trade(1, "200"), trade(2, "-100", Side.SELL), trade(3, "-100"), trade(4, "300", r = "3.00"), trade(5, "-50"))
        val m = MetricsCalculator.compute(bd("10000"), trades, emptyList(), t(0), t(600), Instrument.EURUSD)
        assertEquals(bd("250.00"), m.netProfit)
        assertEquals(bd("500.00"), m.grossProfit)
        assertEquals(bd("-250.00"), m.grossLoss)
        assertEquals(bd("2.00"), m.profitFactor.value)
        assertEquals(bd("40.00"), m.winRate.value)
        assertEquals(bd("50.00"), m.expectancy.value)
        assertEquals(bd("250.00"), m.averageWin.value)
        assertEquals(bd("-83.33"), m.averageLoss.value)
        assertEquals(bd("2.00"), m.averagePlannedRewardRisk.value)
        assertEquals(2, m.maxConsecutiveLosses) // trades 2 and 3
        assertEquals(1, m.maxConsecutiveWins)
        assertEquals(bd("2.50"), m.totalReturnPercent.value)
        assertEquals(bd("50.00"), m.estimatedSpreadCost) // 5 trades x 0.0001 x 100 000
        assertNull(m.sharpe.value)
        assertTrue(m.sharpe.note.isNotEmpty())
        assertEquals(1, m.short.trades)
        assertEquals(bd("10.00"), m.exposurePercent.value) // all trades overlap [0, 60) of 600 minutes
    }

    @Test
    fun `undefined metrics are explicit`() {
        val m = MetricsCalculator.compute(bd("10000"), listOf(trade(1, "100")), emptyList(), t(0), t(60), Instrument.EURUSD)
        assertNull(m.profitFactor.value)
        assertTrue(m.profitFactor.note.contains("no losing trades"))
        val empty = MetricsCalculator.compute(bd("10000"), emptyList(), emptyList(), t(0), t(60), Instrument.EURUSD)
        assertNull(empty.winRate.value)
        assertEquals(bd("0.00"), empty.netProfit)
    }

    @Test
    fun `drawdown tracker measures peak to trough and duration`() {
        val d = DrawdownTracker(bd("1000"))
        listOf(1000, 1100, 1050, 900, 1000, 1200, 1150).forEachIndexed { i, v -> d.mark(t(i), BigDecimal(v)) }
        assertEquals(bd("200"), d.maxDrawdown)
        assertEquals(bd("18.1818"), d.maxDrawdownPercent)
        assertEquals(3 * 60_000L, d.maxDurationMs) // from the 1100 peak (t1) to t4
    }
}
