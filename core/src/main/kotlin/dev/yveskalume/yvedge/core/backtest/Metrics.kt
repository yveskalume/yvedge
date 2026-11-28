package dev.yveskalume.yvedge.core.backtest

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.execution.Trade
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.TradingSessions
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneOffset
import kotlin.math.sqrt

/**
 * A metric that may be undefined. When [value] is null, [note] says why (e.g. "no losing trades")
 * instead of returning a misleading number such as infinity or zero.
 */
@Serializable
data class Metric(val value: BigDecimalAsString?, val note: String = "") {
    companion object {
        fun of(v: BigDecimal, scale: Int = 2) = Metric(v.setScale(scale, RoundingMode.HALF_EVEN))
        fun undefined(why: String) = Metric(null, why)
    }
}

@Serializable
data class SideStats(val trades: Int, val winRate: Metric, val netProfit: BigDecimalAsString, val expectancy: Metric)

@Serializable
data class Metrics(
    val initialCapital: BigDecimalAsString,
    val finalCapital: BigDecimalAsString,
    val netProfit: BigDecimalAsString,
    val grossProfit: BigDecimalAsString,
    val grossLoss: BigDecimalAsString,
    val totalCommission: BigDecimalAsString,
    val totalSwap: BigDecimalAsString,
    /** Spread paid at entry (spread x lots x contract size), already included in gross P&L. */
    val estimatedSpreadCost: BigDecimalAsString,
    val totalReturnPercent: Metric,
    val trades: Int,
    val wins: Int,
    val losses: Int,
    val winRate: Metric,
    val lossRate: Metric,
    val profitFactor: Metric,
    val averageWin: Metric,
    val averageLoss: Metric,
    /** Average planned reward:risk (|target - entry| / |entry - stop|) of trades that had both. */
    val averagePlannedRewardRisk: Metric,
    val averageR: Metric,
    val expectancy: Metric,
    val maxDrawdown: BigDecimalAsString,
    val maxDrawdownPercent: Metric,
    val maxDrawdownDurationMs: Long,
    val maxConsecutiveWins: Int,
    val maxConsecutiveLosses: Int,
    val long: SideStats,
    val short: SideStats,
    /** Share of the test window with at least one open position. */
    val exposurePercent: Metric,
    val sharpe: Metric,
    val sortino: Metric,
    val ambiguousTrades: Int,
    val gappedTrades: Int,
)

/** Tracks drawdown on every equity mark (called once per M1 bar). */
class DrawdownTracker(initial: BigDecimal) {
    private var peak = initial
    private var peakTime = Long.MIN_VALUE
    var maxDrawdown: BigDecimal = BigDecimal.ZERO; private set
    var maxDrawdownPercent: BigDecimal = BigDecimal.ZERO; private set
    var maxDurationMs: Long = 0; private set

    fun mark(time: Long, equity: BigDecimal) {
        if (peakTime == Long.MIN_VALUE) peakTime = time
        if (equity >= peak) {
            peak = equity
            peakTime = time
            return
        }
        val dd = peak - equity
        if (dd > maxDrawdown) maxDrawdown = dd
        if (peak.signum() > 0) {
            val pct = dd.multiply(BigDecimal(100)).divide(peak, 4, RoundingMode.HALF_EVEN)
            if (pct > maxDrawdownPercent) maxDrawdownPercent = pct
        }
        if (time - peakTime > maxDurationMs) maxDurationMs = time - peakTime
    }
}

object MetricsCalculator {
    private val mc = MathContext.DECIMAL64
    private val HUNDRED = BigDecimal(100)

    fun compute(
        initial: BigDecimal, trades: List<Trade>, equity: List<EquityPoint>, from: Long, to: Long, instrument: Instrument,
        drawdown: DrawdownTracker? = null,
    ): Metrics {
        val init = initial.setScale(2, RoundingMode.HALF_EVEN)
        val net = trades.fold(BigDecimal.ZERO) { a, t -> a + t.netPnl }
        val winners = trades.filter { it.netPnl.signum() > 0 }
        val losers = trades.filter { it.netPnl.signum() <= 0 }
        val grossProfit = winners.fold(BigDecimal.ZERO) { a, t -> a + t.netPnl }
        val grossLoss = losers.fold(BigDecimal.ZERO) { a, t -> a + t.netPnl }
        val n = trades.size
        val dd = drawdown ?: DrawdownTracker(init).also { tr -> equity.forEach { tr.mark(it.time, it.equity) } }

        fun ratio(a: Int, b: Int) = if (b == 0) Metric.undefined("no trades") else Metric.of(BigDecimal(a * 100).divide(BigDecimal(b), mc))

        val planned = trades.mapNotNull { t ->
            val sl = t.stopLoss; val tp = t.takeProfit
            if (sl == null || tp == null) null else {
                val risk = (t.entryPrice - sl).abs()
                if (risk.signum() == 0) null else (tp - t.entryPrice).abs().divide(risk, mc)
            }
        }
        val rs = trades.mapNotNull { it.rMultiple }

        var cw = 0; var cl = 0; var maxW = 0; var maxL = 0
        for (t in trades.sortedBy { it.exitTime }) {
            if (t.netPnl.signum() > 0) { cw++; cl = 0; maxW = maxOf(maxW, cw) } else { cl++; cw = 0; maxL = maxOf(maxL, cl) }
        }

        // Exposure: union of [entry, exit) intervals.
        val intervals = trades.map { it.entryTime to it.exitTime }.sortedBy { it.first }
        var covered = 0L; var curS = Long.MIN_VALUE; var curE = Long.MIN_VALUE
        for ((s, e) in intervals) {
            if (s > curE) { if (curE > curS) covered += curE - curS; curS = s; curE = e } else if (e > curE) curE = e
        }
        if (curE > curS) covered += curE - curS
        val window = (to - from).coerceAtLeast(1)

        val (sharpe, sortino) = riskAdjusted(equity, n)

        return Metrics(
            initialCapital = init,
            finalCapital = (init + net).setScale(2, RoundingMode.HALF_EVEN),
            netProfit = net.setScale(2, RoundingMode.HALF_EVEN),
            grossProfit = grossProfit.setScale(2, RoundingMode.HALF_EVEN),
            grossLoss = grossLoss.setScale(2, RoundingMode.HALF_EVEN),
            totalCommission = trades.fold(BigDecimal.ZERO) { a, t -> a + t.commission }.setScale(2, RoundingMode.HALF_EVEN),
            totalSwap = trades.fold(BigDecimal.ZERO) { a, t -> a + t.swap }.setScale(2, RoundingMode.HALF_EVEN),
            estimatedSpreadCost = trades.fold(BigDecimal.ZERO) { a, t -> a + t.spreadAtEntry.abs() * t.lots * instrument.contractSize }.setScale(2, RoundingMode.HALF_EVEN),
            totalReturnPercent = if (init.signum() == 0) Metric.undefined("zero initial capital") else Metric.of((net * HUNDRED).divide(init, mc)),
            trades = n,
            wins = winners.size,
            losses = losers.size,
            winRate = ratio(winners.size, n),
            lossRate = ratio(losers.size, n),
            profitFactor = when {
                n == 0 -> Metric.undefined("no trades")
                grossLoss.signum() == 0 -> Metric.undefined("no losing trades: profit factor is not finite")
                else -> Metric.of(grossProfit.divide(grossLoss.abs(), mc))
            },
            averageWin = if (winners.isEmpty()) Metric.undefined("no winning trades") else Metric.of(grossProfit.divide(BigDecimal(winners.size), mc)),
            averageLoss = if (losers.isEmpty()) Metric.undefined("no losing trades") else Metric.of(grossLoss.divide(BigDecimal(losers.size), mc)),
            averagePlannedRewardRisk = if (planned.isEmpty()) Metric.undefined("no trades with both stop and target") else Metric.of(planned.fold(BigDecimal.ZERO, BigDecimal::add).divide(BigDecimal(planned.size), mc)),
            averageR = if (rs.isEmpty()) Metric.undefined("no trades with a stop loss") else Metric.of(rs.fold(BigDecimal.ZERO, BigDecimal::add).divide(BigDecimal(rs.size), mc)),
            expectancy = if (n == 0) Metric.undefined("no trades") else Metric.of(net.divide(BigDecimal(n), mc)),
            maxDrawdown = dd.maxDrawdown.setScale(2, RoundingMode.HALF_EVEN),
            maxDrawdownPercent = Metric.of(dd.maxDrawdownPercent),
            maxDrawdownDurationMs = dd.maxDurationMs,
            maxConsecutiveWins = maxW,
            maxConsecutiveLosses = maxL,
            long = side(trades.filter { it.side == Side.BUY }),
            short = side(trades.filter { it.side == Side.SELL }),
            exposurePercent = Metric.of(BigDecimal(covered * 100.0 / window)),
            sharpe = sharpe,
            sortino = sortino,
            ambiguousTrades = trades.count { it.ambiguous },
            gappedTrades = trades.count { it.gapped },
        )
    }

    private fun side(ts: List<Trade>): SideStats {
        val net = ts.fold(BigDecimal.ZERO) { a, t -> a + t.netPnl }
        val wins = ts.count { it.netPnl.signum() > 0 }
        return SideStats(
            trades = ts.size,
            winRate = if (ts.isEmpty()) Metric.undefined("no trades") else Metric.of(BigDecimal(wins * 100).divide(BigDecimal(ts.size), mc)),
            netProfit = net.setScale(2, RoundingMode.HALF_EVEN),
            expectancy = if (ts.isEmpty()) Metric.undefined("no trades") else Metric.of(net.divide(BigDecimal(ts.size), mc)),
        )
    }

    /**
     * Sharpe and Sortino from DAILY equity returns (last equity mark of each UTC day), annualised
     * with sqrt(252), risk-free rate 0. Reported only with at least 30 days and 10 trades.
     */
    private fun riskAdjusted(equity: List<EquityPoint>, trades: Int): Pair<Metric, Metric> {
        val daily = equity.groupBy { Math.floorDiv(it.time, 86_400_000L) }.toSortedMap().values.map { it.last().equity.toDouble() }
        if (daily.size < 31) return Metric.undefined("needs at least 30 trading days") to Metric.undefined("needs at least 30 trading days")
        if (trades < 10) return Metric.undefined("needs at least 10 trades") to Metric.undefined("needs at least 10 trades")
        val returns = daily.zipWithNext { a, b -> if (a == 0.0) 0.0 else b / a - 1 }
        val mean = returns.average()
        val sd = sqrt(returns.sumOf { (it - mean) * (it - mean) } / (returns.size - 1))
        val downside = sqrt(returns.sumOf { if (it < 0) it * it else 0.0 } / returns.size)
        val sharpe = if (sd == 0.0) Metric.undefined("no variation in daily returns") else Metric.of(BigDecimal(mean / sd * sqrt(252.0)))
        val sortino = if (downside == 0.0) Metric.undefined("no losing days") else Metric.of(BigDecimal(mean / downside * sqrt(252.0)))
        return sharpe to sortino
    }
}

@Serializable
data class Bucket(val label: String, val trades: Int, val netProfit: BigDecimalAsString, val winRate: Metric)

@Serializable
data class MonthReturn(val month: String, val netProfit: BigDecimalAsString, val returnPercent: Metric, val trades: Int)

@Serializable
data class Analytics(
    val monthly: List<MonthReturn>,
    /** Trade count per R-multiple bucket. */
    val rDistribution: List<Bucket>,
    val durationDistribution: List<Bucket>,
    val bySession: List<Bucket>,
    val byWeekday: List<Bucket>,
    val bySide: List<Bucket>,
    val byRegime: List<Bucket>,
    val byInstrument: List<Bucket>,
)

object BucketStats {
    private val mc = MathContext.DECIMAL64
    fun of(label: String, ts: List<Trade>) = Bucket(
        label, ts.size, ts.fold(BigDecimal.ZERO) { a, t -> a + t.netPnl }.setScale(2, RoundingMode.HALF_EVEN),
        if (ts.isEmpty()) Metric.undefined("no trades") else Metric.of(BigDecimal(ts.count { it.netPnl.signum() > 0 } * 100).divide(BigDecimal(ts.size), mc)),
    )
}

object AnalyticsCalculator {
    private val R_EDGES = listOf(-3.0, -2.0, -1.0, -0.5, 0.0, 0.5, 1.0, 2.0, 3.0)
    private val DURATIONS = listOf(15L to "< 15m", 60L to "15m - 1h", 240L to "1h - 4h", 1440L to "4h - 1d", 4320L to "1d - 3d", Long.MAX_VALUE to "> 3d")

    fun compute(trades: List<Trade>, contexts: Map<Long, EntryContext>, initial: BigDecimal): Analytics {
        val byMonth = trades.groupBy { Instant.ofEpochMilli(it.exitTime).atZone(ZoneOffset.UTC).let { z -> "%04d-%02d".format(z.year, z.monthValue) } }.toSortedMap()
        var balance = initial
        val monthly = byMonth.map { (m, ts) ->
            val net = ts.fold(BigDecimal.ZERO) { a, t -> a + t.netPnl }
            val ret = if (balance.signum() == 0) Metric.undefined("zero balance") else Metric.of((net * BigDecimal(100)).divide(balance, MathContext.DECIMAL64))
            balance += net
            MonthReturn(m, net.setScale(2, RoundingMode.HALF_EVEN), ret, ts.size)
        }
        val withR = trades.filter { it.rMultiple != null }
        val rBuckets = (listOf(Double.NEGATIVE_INFINITY) + R_EDGES + Double.POSITIVE_INFINITY).zipWithNext().map { (lo, hi) ->
            val label = when {
                lo == Double.NEGATIVE_INFINITY -> "< ${hi}R"
                hi == Double.POSITIVE_INFINITY -> ">= ${lo}R"
                else -> "${lo}R to ${hi}R"
            }
            BucketStats.of(label, withR.filter { val r = it.rMultiple!!.toDouble(); r >= lo && r < hi })
        }
        var prev = 0L
        val durations = DURATIONS.map { (max, label) ->
            val lo = prev; prev = max
            BucketStats.of(label, trades.filter { val m = (it.exitTime - it.entryTime) / 60_000; m >= lo && m < max })
        }
        val sessions = trades.groupBy { TradingSessions.label(it.entryTime) }.map { (k, v) -> BucketStats.of(k, v) }.sortedByDescending { it.trades }
        val days = java.time.DayOfWeek.entries.map { d -> BucketStats.of(d.name.lowercase().replaceFirstChar { it.uppercase() }, trades.filter { Instant.ofEpochMilli(it.entryTime).atZone(ZoneOffset.UTC).dayOfWeek == d }) }
        val sides = listOf(BucketStats.of("Long", trades.filter { it.side == Side.BUY }), BucketStats.of("Short", trades.filter { it.side == Side.SELL }))
        val regimes = trades.groupBy { contexts[it.positionId]?.regime ?: "Unknown" }.map { (k, v) -> BucketStats.of(k, v) }.sortedBy { it.label }
        val instruments = trades.groupBy { it.symbol }.map { (k, v) -> BucketStats.of(k, v) }
        return Analytics(monthly, rBuckets, durations, sessions, days, sides, regimes, instruments)
    }
}

object Warnings {
    fun compute(m: Metrics, trades: List<Trade>, coverage: DataCoverage): List<String> = buildList {
        if (m.trades < 30) add("Only ${m.trades} trades: too few to draw statistical conclusions (aim for 100+ across different market conditions).")
        m.maxDrawdownPercent.value?.let { if (it > BigDecimal(20)) add("Maximum drawdown of ${it.setScale(1, RoundingMode.HALF_EVEN)}% is high.") }
        val costs = m.totalCommission.abs() + m.estimatedSpreadCost + m.totalSwap.negate().max(BigDecimal.ZERO)
        val grossMove = (m.grossProfit - m.grossLoss).abs() + costs
        if (grossMove.signum() > 0 && (costs * BigDecimal(100)).divide(grossMove, MathContext.DECIMAL64) > BigDecimal(30)) add("Transaction costs (commission, spread and swap) are over 30% of the gross price movement captured. Results are very sensitive to cost assumptions.")
        if (m.trades > 0 && m.ambiguousTrades * 100 / m.trades > 5) add("${m.ambiguousTrades} trade(s) depended on an intrabar ordering assumption. Import tick data or use a stricter policy to check them.")
        if (m.gappedTrades > 0) add("${m.gappedTrades} stop(s) filled worse than requested because price gapped.")
        if (coverage.unexpectedGaps > 0) add("${coverage.unexpectedGaps} unexpected data gap(s) in the test window (largest ${coverage.largestGapMinutes} minutes). Signals around gaps may be unreliable.")
        if (coverage.barsWithAsk < coverage.m1Bars) add("${coverage.m1Bars - coverage.barsWithAsk} bar(s) had no ask prices; the configured spread was used instead.")
        add("Overfitting risk: results on data used to design or tune a strategy overstate its edge. Confirm on out-of-sample data before trusting them.")
    }
}
