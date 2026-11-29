package dev.yveskalume.yvedge.core.paper

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.backtest.DrawdownTracker
import dev.yveskalume.yvedge.core.backtest.EquityPoint
import dev.yveskalume.yvedge.core.backtest.Metrics
import dev.yveskalume.yvedge.core.backtest.MetricsCalculator
import dev.yveskalume.yvedge.core.calendar.NewsFilterConfig
import dev.yveskalume.yvedge.core.execution.ExecutionConfig
import dev.yveskalume.yvedge.core.execution.ExitReason
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.core.execution.Position
import dev.yveskalume.yvedge.core.execution.RiskLimits
import dev.yveskalume.yvedge.core.execution.SimulatedBroker
import dev.yveskalume.yvedge.core.execution.SubmitResult
import dev.yveskalume.yvedge.core.live.TradingCalendar
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.strategy.Decision
import dev.yveskalume.yvedge.core.strategy.DecisionExecutor
import dev.yveskalume.yvedge.core.strategy.RuleStrategySpec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.math.BigDecimal

/** A strategy that trades a paper account automatically. */
@Serializable
data class PaperStrategy(
    val name: String,
    val strategyId: String,
    val params: Map<String, Double> = emptyMap(),
    /** Rules of a visual strategy when [strategyId] is "rule-builder". */
    val rules: RuleStrategySpec? = null,
)

@Serializable
data class PaperConfig(
    val symbol: String,
    val execution: ExecutionConfig = ExecutionConfig(),
    val limits: RiskLimits = RiskLimits(),
    /** Risk per strategy entry, as % of equity. Manual orders give their own size. */
    val riskPercent: BigDecimalAsString = BigDecimal("0.5"),
    /** Optional strategy that trades the account; null = manual orders only. */
    val strategy: PaperStrategy? = null,
    /** Days of stored M1 history each strategy evaluation uses (indicator warm-up and state machines). */
    val lookbackDays: Int = 20,
    /** Skips strategy entries around scheduled economic events. */
    val newsFilter: NewsFilterConfig = NewsFilterConfig(),
)

/** Something done to a paper account. Applied to the simulated broker only at a minute boundary. */
@Serializable
sealed interface PaperCommand {
    @Serializable @SerialName("submit")
    data class Submit(val request: OrderRequest) : PaperCommand

    @Serializable @SerialName("cancel")
    data class Cancel(val orderId: Long) : PaperCommand

    @Serializable @SerialName("modify")
    data class Modify(val positionId: Long, val stopLoss: BigDecimalAsString?, val takeProfit: BigDecimalAsString?) : PaperCommand

    @Serializable @SerialName("close")
    data class Close(val positionId: Long, val lots: BigDecimalAsString? = null) : PaperCommand

    /** A decision of the account's strategy, taken on the close of an entry-timeframe candle. */
    @Serializable @SerialName("strategy")
    data class Strategy(val decision: Decision, val source: String, val reason: String) : PaperCommand

    /** Something worth keeping in the account log that changes nothing (e.g. an entry the news filter skipped). */
    @Serializable @SerialName("note")
    data class Note(val text: String) : PaperCommand

    /** Cancels pending orders, closes every position at the next open and stops the account. */
    @Serializable @SerialName("stop")
    data class Stop(val reason: String = "Stopped by you") : PaperCommand
}

/**
 * A recorded command. [at] is a minute boundary: the command is applied just before the first
 * bar that starts at or after it, so nothing it does can use a price that was already visible
 * when it was given.
 */
@Serializable
data class PaperAction(
    val seq: Long,
    /** Feed time when the command was given. */
    val requestedAt: Long,
    val at: Long,
    val command: PaperCommand,
)

@Serializable
data class PaperActionResult(
    val seq: Long,
    val requestedAt: Long,
    /** Open time of the bar the command was applied before (the earliest possible fill). */
    val appliedAt: Long,
    val kind: String,
    val ok: Boolean,
    val message: String,
)

/** Minutes the account did not receive while the market was open. */
@Serializable
data class PaperGap(val from: Long, val to: Long, val marketMinutes: Int)

@Serializable
enum class PaperStatus { ACTIVE, STOPPING, STOPPED }

/**
 * Live paper trading account for one instrument: the same [SimulatedBroker] as backtests and
 * market replay, fed with live M1 bars as they complete.
 *
 * The account is a pure function of (config, start time, bars, actions): rebuilding it from the
 * stored bars and actions gives the same balance, positions and trades. Two rules make that hold
 * and keep fills honest:
 * - Commands never act on the minute in progress. A command given at feed time t is applied
 *   before the first bar starting at or after the next minute boundary, so a market order fills
 *   at the open of a bar that started after the order was placed, and a changed stop is not
 *   tested against prices from before the change.
 * - Strategy decisions are taken when an entry-timeframe candle closes and applied before the
 *   next bar, exactly as in a backtest (fill at the next M1 open).
 */
class PaperAccount(val instrument: Instrument, val config: PaperConfig, val startedAt: Long) {
    init { require(instrument.symbol == config.symbol) { "Instrument ${instrument.symbol} does not match ${config.symbol}" } }

    val broker = SimulatedBroker(instrument, config.execution, config.limits)

    /** First bar the account takes: the first minute that starts after the account was created. */
    val firstBarTime: Long = Timeframe.M1.bucketStart(startedAt) + MINUTE

    var status: PaperStatus = PaperStatus.ACTIVE
        private set
    /** Open time of the last bar processed, null before the first one. */
    var lastBarTime: Long? = null
        private set
    var barsProcessed: Int = 0
        private set

    private val _actions = mutableListOf<PaperAction>()
    private val queue = mutableListOf<PaperAction>()
    private val _results = mutableListOf<PaperActionResult>()
    private val _gaps = mutableListOf<PaperGap>()
    private val _equity = mutableListOf<EquityPoint>()
    private val drawdown = DrawdownTracker(config.execution.initialBalance)
    private var lastSample = Long.MIN_VALUE
    private var lastTradeCount = 0

    val actions: List<PaperAction> get() = _actions.toList()
    val queued: List<PaperAction> get() = queue.toList()
    val results: List<PaperActionResult> get() = _results.toList()
    val gaps: List<PaperGap> get() = _gaps.toList()

    /** Sampled equity curve plus the current mark. */
    val equity: List<EquityPoint>
        get() {
            val s = broker.snapshot()
            val now = EquityPoint(broker.time, s.balance, s.equity)
            return if (lastBarTime == null || _equity.lastOrNull()?.time == now.time) _equity.toList() else _equity + now
        }

    /** True once a stop was requested (queued or applied). */
    val stopRequested: Boolean get() = status != PaperStatus.ACTIVE || queue.any { it.command is PaperCommand.Stop }

    fun nextSeq(): Long = (_actions.lastOrNull()?.seq ?: 0L) + 1

    /** Minute boundary at which a command given at feed time [now] takes effect. */
    fun effectiveTime(now: Long): Long = maxOf(Timeframe.M1.bucketStart(now) + MINUTE, firstBarTime)

    /** Records [action]; it is applied before the first later bar starting at or after [PaperAction.at]. */
    fun enqueue(action: PaperAction) {
        require(action.seq == nextSeq()) { "Action ${action.seq} out of order (expected ${nextSeq()})" }
        require(action.at % MINUTE == 0L) { "Actions take effect on a minute boundary" }
        val last = lastBarTime
        require(last == null || action.at > last) { "Action at ${action.at} would act on a bar that was already processed" }
        _actions += action
        queue += action
    }

    /** Whether [bar] is the next bar this account can take. */
    fun accepts(bar: MarketBar): Boolean =
        status != PaperStatus.STOPPED && bar.time >= firstBarTime && (lastBarTime.let { it == null || bar.time > it })

    /** Processes one completed M1 bar. Returns false when the bar is not taken (old, duplicate, account stopped). */
    fun onBar(bar: MarketBar): Boolean {
        if (!accepts(bar)) return false
        // Commands due at or before this bar's open, in the order they were given.
        val due = queue.filter { it.at <= bar.time }
        queue.removeAll(due)
        due.forEach { apply(it, bar.time) }
        if (status == PaperStatus.STOPPED) return true

        recordGap(bar.time)
        broker.onBar(bar)
        lastBarTime = bar.time
        barsProcessed++

        val snap = broker.snapshot()
        drawdown.mark(broker.time, snap.equity)
        val trades = broker.trades.size
        if (lastSample == Long.MIN_VALUE || broker.time - lastSample >= SAMPLE_EVERY || trades != lastTradeCount) {
            _equity += EquityPoint(broker.time, snap.balance, snap.equity)
            lastSample = broker.time
            lastTradeCount = trades
            if (_equity.size > MAX_POINTS) {
                // Keep the first point and every other one after it.
                val thinned = _equity.filterIndexed { i, _ -> i == 0 || i % 2 == 0 || i == _equity.size - 1 }
                _equity.clear(); _equity += thinned
            }
        }
        if (status == PaperStatus.STOPPING && broker.positions.isEmpty() && broker.pendingOrders.isEmpty()) status = PaperStatus.STOPPED
        return true
    }

    /** Performance of the closed trades so far, computed like a backtest's. */
    fun metrics(): Metrics = MetricsCalculator.compute(
        config.execution.initialBalance, broker.trades, equity, firstBarTime, maxOf(broker.time, firstBarTime + MINUTE), instrument, drawdown,
    )

    /**
     * Positions with [source] that were open when a strategy evaluated at [time]: filled before
     * [time] and not yet closed by a bar that finished by [time]. Rebuilt from closed trades for
     * earlier times so a strategy's warm-up sees the positions it actually had in this account.
     */
    fun positionsAt(time: Long, source: String): List<Position> {
        val open = broker.positions.filter { it.source == source && it.entryTime < time }
        val closed = broker.trades.filter { it.source == source && it.entryTime < time }
            .groupBy { it.positionId }
            .filter { (id, ts) -> open.none { it.id == id } && ts.maxOf { it.exitTime } + MINUTE > time }
            .map { (id, ts) ->
                val t = ts.first()
                Position(id, t.side, ts.fold(BigDecimal.ZERO) { a, x -> a + x.lots }, t.entryPrice, t.entryTime, t.stopLoss, t.takeProfit, t.stopLoss,
                    ts.fold(BigDecimal.ZERO) { a, x -> a + x.lots }, BigDecimal.ZERO, BigDecimal.ZERO, t.spreadAtEntry, t.askSource, t.source, t.entryReason, false)
            }
        return (open + closed).sortedBy { it.id }
    }

    private fun recordGap(barTime: Long) {
        val expected = lastBarTime?.let { it + MINUTE } ?: firstBarTime
        if (barTime <= expected) return
        var open = 0
        var t = expected
        while (t < barTime) { if (TradingCalendar.isOpen(instrument, t)) open++; t += MINUTE }
        if (open > 0) _gaps += PaperGap(expected, barTime, open)
    }

    private fun apply(a: PaperAction, barTime: Long) {
        fun result(kind: String, ok: Boolean, message: String) { _results += PaperActionResult(a.seq, a.requestedAt, barTime, kind, ok, message) }
        if (status == PaperStatus.STOPPED) { result(kindOf(a.command), false, "Ignored: the account is stopped"); return }
        when (val c = a.command) {
            is PaperCommand.Submit -> when (val r = broker.submit(c.request)) {
                is SubmitResult.Accepted -> result("order", true, "Order #${r.orderId} accepted: ${describe(c.request)}")
                is SubmitResult.Rejected -> result("order", false, "Order rejected: ${r.reasons.joinToString("; ")}")
            }
            is PaperCommand.Cancel -> if (broker.cancelOrder(c.orderId)) result("cancel", true, "Order #${c.orderId} cancelled") else result("cancel", false, "Order #${c.orderId} not found (already filled or cancelled)")
            is PaperCommand.Modify -> broker.modifyPosition(c.positionId, c.stopLoss, c.takeProfit).let {
                if (it.isEmpty()) result("modify", true, "Position #${c.positionId}: stop ${c.stopLoss?.toPlainString() ?: "none"}, target ${c.takeProfit?.toPlainString() ?: "none"}")
                else result("modify", false, it.joinToString("; "))
            }
            is PaperCommand.Close -> broker.requestClose(c.positionId, c.lots, ExitReason.MANUAL, "Closed by you at the next bar open").let {
                if (it.isEmpty()) result("close", true, "Close of ${c.lots?.let { l -> "${l.toPlainString()} lots of " } ?: ""}position #${c.positionId} queued for the next bar open")
                else result("close", false, it.joinToString("; "))
            }
            is PaperCommand.Strategy -> {
                val o = DecisionExecutor.apply(c.decision, broker, config.execution, config.riskPercent, c.source, c.reason)
                when {
                    o.rejection != null -> result("strategy", false, o.rejection)
                    o.action != null -> result("strategy", true, if (o.orderId != null) "Strategy entry: order #${o.orderId} (${describeDecision(c.decision)})" else "Strategy ${o.action}")
                    else -> result("strategy", true, "Strategy decision had nothing to act on (${describeDecision(c.decision)})")
                }
            }
            is PaperCommand.Note -> result("note", true, c.text)
            is PaperCommand.Stop -> {
                broker.pendingOrders.forEach { broker.cancelOrder(it.id) }
                broker.positions.forEach { broker.requestClose(it.id, null, ExitReason.MANUAL, "Paper account stopped") }
                status = if (broker.positions.isEmpty()) PaperStatus.STOPPED else PaperStatus.STOPPING
                result("stop", true, c.reason + if (status == PaperStatus.STOPPING) "; open positions close at the next bar open" else "")
            }
        }
    }

    private fun kindOf(c: PaperCommand) = when (c) {
        is PaperCommand.Submit -> "order"; is PaperCommand.Cancel -> "cancel"; is PaperCommand.Modify -> "modify"; is PaperCommand.Close -> "close"
        is PaperCommand.Strategy -> "strategy"; is PaperCommand.Note -> "note"; is PaperCommand.Stop -> "stop"
    }

    private fun describe(r: OrderRequest) = buildString {
        append("${r.side} ${r.type.name.lowercase()} ${r.lots.toPlainString()} lots")
        r.price?.let { append(" @ ${it.toPlainString()}") }
        r.stopLoss?.let { append(", SL ${it.toPlainString()}") }
        r.takeProfit?.let { append(", TP ${it.toPlainString()}") }
    }

    private fun describeDecision(d: Decision) = when (d) {
        is Decision.Enter -> "${d.side} with stop ${instrument.roundPrice(d.stopLoss).toPlainString()}" + (d.takeProfit?.let { ", target ${instrument.roundPrice(it).toPlainString()}" } ?: "")
        is Decision.Exit -> "exit: ${d.reason}"
        is Decision.ModifyStop -> "move stop of #${d.positionId}"
        is Decision.ModifyTarget -> "move target of #${d.positionId}"
    }

    companion object {
        const val MINUTE = 60_000L
        private const val SAMPLE_EVERY = 5 * MINUTE
        private const val MAX_POINTS = 20_000

        /** Rebuilds an account deterministically from its stored bars (chronological) and actions. */
        fun rebuild(instrument: Instrument, config: PaperConfig, startedAt: Long, bars: List<MarketBar>, actions: List<PaperAction>): PaperAccount {
            val account = PaperAccount(instrument, config, startedAt)
            // Actions are re-applied before the same bars as originally; enqueue checks are skipped
            // because they refer to the state at the time each action was first given.
            account._actions += actions
            account.queue += actions
            bars.forEach { account.onBar(it) }
            return account
        }
    }
}
