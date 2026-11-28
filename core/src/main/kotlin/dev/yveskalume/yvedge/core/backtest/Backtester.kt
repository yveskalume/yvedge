package dev.yveskalume.yvedge.core.backtest

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.execution.ExecutionConfig
import dev.yveskalume.yvedge.core.execution.ExitReason
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.core.execution.OrderType
import dev.yveskalume.yvedge.core.execution.RiskLimits
import dev.yveskalume.yvedge.core.execution.SimulatedBroker
import dev.yveskalume.yvedge.core.execution.SubmitResult
import dev.yveskalume.yvedge.core.execution.Trade
import dev.yveskalume.yvedge.core.indicator.AtrIndicator
import dev.yveskalume.yvedge.core.indicator.EmaIndicator
import dev.yveskalume.yvedge.core.market.DataValidator
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.market.aggregate
import dev.yveskalume.yvedge.core.risk.PositionSizer
import dev.yveskalume.yvedge.core.risk.SizingRequest
import dev.yveskalume.yvedge.core.strategy.Condition
import dev.yveskalume.yvedge.core.strategy.Decision
import dev.yveskalume.yvedge.core.strategy.Frame
import dev.yveskalume.yvedge.core.strategy.FrameView
import dev.yveskalume.yvedge.core.strategy.StrategyContext
import dev.yveskalume.yvedge.core.strategy.StrategyDefinition
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.security.MessageDigest

@Serializable
data class BacktestConfig(
    val strategyId: String,
    val params: Map<String, Double> = emptyMap(),
    val symbol: String,
    /** Trading window [from, to) in epoch ms UTC. Data before [from] is used only for indicator warm-up. */
    val from: Long,
    val to: Long,
    val execution: ExecutionConfig = ExecutionConfig(),
    val limits: RiskLimits = RiskLimits(),
    /** Risk per trade as % of equity, used to size every entry. */
    val riskPercent: BigDecimalAsString = BigDecimal("0.5"),
    /** Calendar days of data loaded before [from] for warm-up. */
    val warmupDays: Int = 30,
    /** Rules of a visual strategy when [strategyId] is "rule-builder". */
    val rules: dev.yveskalume.yvedge.core.strategy.RuleStrategySpec? = null,
)

@Serializable
data class EquityPoint(val time: Long, val balance: BigDecimalAsString, val equity: BigDecimalAsString)

@Serializable
data class DecisionLogEntry(val time: Long, val state: String, val action: String, val conditions: List<Condition>)

/** What the strategy saw when it decided to enter: used to inspect a trade afterwards. */
@Serializable
data class EntryContext(
    val signalTime: Long,
    val conditions: List<Condition>,
    val indicatorValues: Map<String, Double?>,
    val regime: String,
)

@Serializable
data class DataCoverage(
    val m1Bars: Int,
    val firstBar: Long?,
    val lastBar: Long?,
    val barsWithAsk: Int,
    val unexpectedGaps: Int,
    val largestGapMinutes: Long,
    /** Share of the requested window that has data, by calendar weekdays covered. */
    val requestedFrom: Long,
    val requestedTo: Long,
)

@Serializable
data class BacktestResult(
    val config: BacktestConfig,
    val strategyName: String,
    val strategyVersion: Int,
    val resolvedParams: Map<String, Double>,
    /** SHA-256 of the M1 data used, so identical inputs can be recognised. */
    val dataFingerprint: String,
    val coverage: DataCoverage,
    val trades: List<Trade>,
    val entryContexts: Map<Long, EntryContext>,
    val equity: List<EquityPoint>,
    val metrics: Metrics,
    val analytics: Analytics,
    val warnings: List<String>,
    val log: List<DecisionLogEntry>,
    val rejectedOrders: List<String>,
    val assumptions: List<String>,
)

class BacktestCancelledException : RuntimeException("Backtest cancelled")

/**
 * Event-driven backtester: replays M1 bars chronologically through the same [SimulatedBroker]
 * used by market replay, and evaluates the strategy on every close of its entry timeframe with a
 * [StrategyContext] that only contains closed bars.
 */
object Backtester {
    val ASSUMPTIONS = listOf(
        "Bars are processed in chronological order, one M1 bar at a time; the strategy is evaluated when an entry-timeframe candle closes.",
        "Strategies only see closed candles. Higher-timeframe candles become visible when their period has ended.",
        "Orders from a decision taken at a candle close fill at the OPEN of the next M1 bar (buy at ask, sell at bid) plus slippage.",
        "Without ask data, ask = bid + the configured spread.",
        "Stops gapped through fill at the bar open. Stop and target inside one M1 bar are resolved by the configured ambiguity policy and flagged.",
        "Position size = risk % of equity / (stop distance x contract size + round-trip commission), rounded DOWN to the lot step.",
        "Swap is charged per lot at each rollover hour crossed; triple-swap days are not modelled.",
        "Equity is marked at M1 closes; intrabar equity extremes are not captured in drawdown except for the stop-out check.",
        "Open positions are closed at the last bar of the test window (exit reason END_OF_DATA).",
    )

    fun run(
        instrument: Instrument,
        m1: List<MarketBar>,
        config: BacktestConfig,
        strategy: StrategyDefinition,
        progress: (Double) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ): BacktestResult {
        require(config.to > config.from) { "The end of the test window must be after its start" }
        val params = strategy.resolve(config.params)
        val instance = strategy.create(params)
        val entryTf = strategy.entryTimeframe(params)
        val tfs = strategy.timeframes(params) + entryTf + Timeframe.H4
        val data = m1.filter { it.time < config.to }
        require(data.any { it.time >= config.from }) { "No ${instrument.symbol} data inside the test window" }

        // Completed bars over the whole data set. Exposed to the strategy only up to "now".
        val frames = tfs.associateWith { tf -> Frame(tf, aggregate(data, tf).filter { it.complete }) }
        val counts = tfs.associateWith { 0 }.toMutableMap()

        val broker = SimulatedBroker(instrument, config.execution, config.limits)
        val equity = mutableListOf<EquityPoint>()
        val log = mutableListOf<DecisionLogEntry>()
        val rejected = mutableListOf<String>()
        val contexts = mutableMapOf<Long, EntryContext>()
        val start = data.indexOfFirst { it.time >= config.from }
        val total = data.size - start
        var lastState = ""
        val drawdown = DrawdownTracker(config.execution.initialBalance)
        var lastEquitySample: Long? = null
        val sampleEvery = maxOf(Timeframe.M1.millis, ((config.to - config.from) / 4000L / Timeframe.M1.millis) * Timeframe.M1.millis)

        for (i in start until data.size) {
            if ((i - start) % 2048 == 0) {
                if (cancelled()) throw BacktestCancelledException()
                progress((i - start).toDouble() / total)
            }
            val bar = data[i]
            broker.onBar(bar)
            val now = broker.time
            drawdown.mark(now, if (broker.positions.isEmpty()) broker.balance else broker.snapshot().equity)
            var entryClosed = false
            for (tf in tfs) {
                val before = counts.getValue(tf)
                val after = frames.getValue(tf).closedCount(now, before)
                if (after != before) { counts[tf] = after; if (tf == entryTf) entryClosed = true }
            }
            if (lastEquitySample == null || now - lastEquitySample >= sampleEvery || i == data.size - 1) {
                val s = broker.snapshot()
                equity += EquityPoint(now, s.balance, s.equity)
                lastEquitySample = now
            }
            if (!entryClosed) continue

            val views = tfs.associateWith { FrameView(frames.getValue(it), counts.getValue(it)) }
            val quote = broker.quote()
            val ctx = StrategyContext(
                time = now,
                instrument = instrument,
                account = broker.snapshot(),
                positions = broker.positions.filter { it.source == strategy.id },
                frames = views,
                bid = quote?.first?.toDouble(),
                ask = quote?.second?.toDouble(),
            )
            val evaluation = instance.evaluate(ctx)
            val actions = mutableListOf<String>()
            for (d in evaluation.decisions) {
                actions += apply(d, broker, instrument, config, strategy, evaluation.summary(), rejected, now)?.also { id ->
                    if (id.startsWith("#")) {
                        val orderId = id.drop(1).toLong()
                        contexts[orderId] = EntryContext(now, evaluation.conditions, snapshotIndicators(views, entryTf), regime(views.getValue(Timeframe.H4)))
                    }
                } ?: continue
            }
            if (actions.isNotEmpty() || evaluation.state != lastState) {
                if (log.size < 20_000) log += DecisionLogEntry(now, evaluation.state, actions.joinToString("; ").ifEmpty { "-" }, evaluation.conditions)
                lastState = evaluation.state
            }
        }
        broker.closeAllAtLastPrice(ExitReason.END_OF_DATA)
        val final = broker.snapshot()
        if (equity.lastOrNull()?.time == final.time) equity.removeAt(equity.size - 1)
        equity += EquityPoint(final.time, final.balance, final.equity)
        drawdown.mark(final.time, final.equity)
        progress(1.0)

        val window = data.subList(start, data.size)
        val validation = DataValidator.validate(window)
        val missing = validation.gaps.filter { !it.expectedClosure }
        val coverage = DataCoverage(
            m1Bars = window.size,
            firstBar = window.firstOrNull()?.time,
            lastBar = window.lastOrNull()?.time,
            barsWithAsk = window.count { it.ask != null },
            unexpectedGaps = missing.size,
            largestGapMinutes = missing.maxOfOrNull { it.missingMinutes } ?: 0,
            requestedFrom = config.from,
            requestedTo = config.to,
        )
        val trades = broker.trades
        val metrics = MetricsCalculator.compute(config.execution.initialBalance, trades, equity, config.from, config.to, instrument, drawdown)
        val analytics = AnalyticsCalculator.compute(trades, contexts, config.execution.initialBalance)
        return BacktestResult(
            config = config,
            strategyName = strategy.name,
            strategyVersion = strategy.version,
            resolvedParams = params,
            dataFingerprint = fingerprint(window),
            coverage = coverage,
            trades = trades,
            entryContexts = contexts,
            equity = equity,
            metrics = metrics,
            analytics = analytics,
            warnings = Warnings.compute(metrics, trades, coverage),
            log = log,
            rejectedOrders = rejected.take(500),
            assumptions = ASSUMPTIONS,
        )
    }

    /** Returns "#orderId" for an accepted entry, a description for other actions, or null. */
    private fun apply(
        d: Decision, broker: SimulatedBroker, instrument: Instrument, config: BacktestConfig, strategy: StrategyDefinition,
        reason: String, rejected: MutableList<String>, now: Long,
    ): String? = when (d) {
        is Decision.Enter -> {
            val snap = broker.snapshot()
            val quote = broker.quote()
            val entry = if (d.side == dev.yveskalume.yvedge.core.execution.Side.BUY) quote?.second else quote?.first
            if (entry == null) null else {
                val risk = d.riskPercent?.let { BigDecimal.valueOf(it) } ?: config.riskPercent
                val sizing = PositionSizer.size(
                    SizingRequest(instrument.symbol, config.execution.accountCurrency, snap.equity, risk, d.side, entry,
                        instrument.roundPrice(d.stopLoss), takeProfit = d.takeProfit?.let { instrument.roundPrice(it) },
                        leverage = config.execution.leverage, commissionPerLotPerSide = config.execution.commissionPerLotPerSide),
                    instrument,
                )
                if (!sizing.ok || sizing.lots.signum() == 0) {
                    rejected += "${java.time.Instant.ofEpochMilli(now)}: entry skipped: ${sizing.messages.joinToString(" ")}"
                    null
                } else {
                    val res = broker.submit(OrderRequest(d.side, OrderType.MARKET, sizing.lots, null, instrument.roundPrice(d.stopLoss),
                        d.takeProfit?.let { instrument.roundPrice(it) }, source = strategy.id, reason = reason))
                    when (res) {
                        is SubmitResult.Accepted -> "#${res.orderId}"
                        is SubmitResult.Rejected -> { rejected += "${java.time.Instant.ofEpochMilli(now)}: ${res.reasons.joinToString("; ")}"; null }
                    }
                }
            }
        }
        is Decision.Exit -> {
            val targets = broker.positions.filter { it.source == strategy.id && (d.positionId == null || it.id == d.positionId) }
            targets.forEach { broker.requestClose(it.id, null, ExitReason.STRATEGY, d.reason) }
            if (targets.isEmpty()) null else "exit ${targets.joinToString { "#${it.id}" }}: ${d.reason}"
        }
        is Decision.ModifyStop -> {
            val pos = broker.positions.firstOrNull { it.id == d.positionId }
            if (pos == null) null else broker.modifyPosition(pos.id, instrument.roundPrice(d.price), pos.takeProfit).let { if (it.isEmpty()) "stop #${pos.id} -> ${d.price}" else { rejected += it.joinToString(); null } }
        }
        is Decision.ModifyTarget -> {
            val pos = broker.positions.firstOrNull { it.id == d.positionId }
            if (pos == null) null else broker.modifyPosition(pos.id, pos.stopLoss, instrument.roundPrice(d.price)).let { if (it.isEmpty()) "target #${pos.id} -> ${d.price}" else { rejected += it.joinToString(); null } }
        }
    }

    private fun snapshotIndicators(views: Map<Timeframe, FrameView>, entryTf: Timeframe): Map<String, Double?> {
        val f = views.getValue(entryTf)
        return mapOf(
            "close" to f.last()?.close,
            "ema20" to f.value(EmaIndicator, mapOf("period" to 20.0)),
            "ema50" to f.value(EmaIndicator, mapOf("period" to 50.0)),
            "atr14" to f.value(AtrIndicator, mapOf("period" to 14.0)),
        )
    }

    /** Coarse market regime from H4: EMA(50) slope over 10 bars relative to ATR(14). */
    fun regime(h4: FrameView): String {
        val e0 = h4.value(EmaIndicator, mapOf("period" to 50.0)) ?: return "Unknown"
        val e10 = h4.value(EmaIndicator, mapOf("period" to 50.0), k = 10) ?: return "Unknown"
        val atr = h4.value(AtrIndicator, mapOf("period" to 14.0)) ?: return "Unknown"
        val slope = (e0 - e10) / atr
        return when {
            slope > 0.5 -> "Uptrend"
            slope < -0.5 -> "Downtrend"
            else -> "Range"
        }
    }

    private fun fingerprint(bars: List<MarketBar>): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = java.nio.ByteBuffer.allocate(8 * 10)
        for (b in bars) {
            buf.clear()
            buf.putLong(b.time).putDouble(b.bid.open).putDouble(b.bid.high).putDouble(b.bid.low).putDouble(b.bid.close)
            buf.putDouble(b.ask?.open ?: -1.0).putDouble(b.ask?.high ?: -1.0).putDouble(b.ask?.low ?: -1.0).putDouble(b.ask?.close ?: -1.0).putDouble(b.bid.volume)
            md.update(buf.array(), 0, buf.position())
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(16)
    }
}
