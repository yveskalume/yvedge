package dev.yveskalume.yvedge.core.replay

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.execution.ExecutionConfig
import dev.yveskalume.yvedge.core.execution.ExitReason
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.core.execution.RiskLimits
import dev.yveskalume.yvedge.core.execution.SimulatedBroker
import dev.yveskalume.yvedge.core.execution.SubmitResult
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.market.aggregate
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ReplayConfig(
    val symbol: String,
    /** First bar that is hidden when the session starts (epoch ms, UTC). */
    val startTime: Long,
    val execution: ExecutionConfig = ExecutionConfig(),
    val limits: RiskLimits = RiskLimits(),
)

/**
 * A user action, recorded with the cursor (number of revealed M1 bars) at which it happened.
 * Sessions are persisted as config + actions + cursor and rebuilt deterministically.
 */
@Serializable
sealed interface ReplayAction {
    val cursor: Int

    @Serializable @SerialName("submit")
    data class Submit(override val cursor: Int, val request: OrderRequest) : ReplayAction

    @Serializable @SerialName("cancel")
    data class Cancel(override val cursor: Int, val orderId: Long) : ReplayAction

    @Serializable @SerialName("modify")
    data class Modify(
        override val cursor: Int,
        val positionId: Long,
        val stopLoss: BigDecimalAsString?,
        val takeProfit: BigDecimalAsString?,
    ) : ReplayAction

    @Serializable @SerialName("close")
    data class Close(override val cursor: Int, val positionId: Long, val lots: BigDecimalAsString? = null) : ReplayAction
}

/**
 * Historical market replay. Holds every loaded M1 bar but only ever exposes the first [cursor]
 * of them. All views (any timeframe, indicators, account state) are derived from the revealed
 * prefix, so future bars cannot leak by construction.
 */
class ReplaySession(
    val instrument: Instrument,
    private val m1: List<MarketBar>,
    val config: ReplayConfig,
    actions: List<ReplayAction> = emptyList(),
    targetCursor: Int? = null,
) {
    /** Index of the first bar at or after the start time: bars before it are visible history. */
    val startIndex: Int = m1.indexOfFirst { it.time >= config.startTime }.let { if (it < 0) m1.size else it }

    var cursor: Int = startIndex
        private set

    var broker = newBroker()
        private set

    private val _actions = mutableListOf<ReplayAction>()
    val actions: List<ReplayAction> get() = _actions.toList()

    val totalBars: Int get() = m1.size
    val finished: Boolean get() = cursor >= m1.size

    init {
        val target = (targetCursor ?: actions.maxOfOrNull { it.cursor } ?: startIndex).coerceIn(startIndex, m1.size)
        rebuild(actions, target)
    }

    /** Simulation time: close of the last revealed bar. */
    val time: Long
        get() = if (cursor == 0) config.startTime else m1[cursor - 1].time + Timeframe.M1.millis

    fun revealed(): List<MarketBar> = m1.subList(0, cursor)

    /** Revealed bars aggregated to [timeframe]; the last bar may be incomplete. */
    fun bars(timeframe: Timeframe): List<MarketBar> = aggregate(revealed(), timeframe, asOf = time)

    /** Reveals up to [count] M1 bars. */
    fun stepM1(count: Int = 1): Int {
        var n = 0
        while (n < count && cursor < m1.size) { advanceOne(); n++ }
        return n
    }

    /**
     * Advances until the [timeframe] bucket containing the next bar is complete, i.e. reveals one
     * candle of that timeframe (finishing the current partial candle if there is one).
     */
    fun stepTimeframe(timeframe: Timeframe): Int {
        if (cursor >= m1.size) return 0
        val bucket = timeframe.bucketStart(m1[cursor].time)
        var n = 0
        while (cursor < m1.size && timeframe.bucketStart(m1[cursor].time) == bucket) { advanceOne(); n++ }
        return n
    }

    /** Moves to [time]: forward by stepping, backward by deterministic rebuild (later actions dropped). */
    fun jumpTo(time: Long) {
        val idx = m1.indexOfFirst { it.time >= time }.let { if (it < 0) m1.size else it }.coerceAtLeast(startIndex)
        if (idx >= cursor) {
            while (cursor < idx) advanceOne()
        } else {
            rebuild(_actions.filter { it.cursor <= idx }, idx)
        }
    }

    fun restart() = rebuild(emptyList(), startIndex)

    fun submit(request: OrderRequest): SubmitResult = record(ReplayAction.Submit(cursor, request)) as SubmitResult
    fun cancel(orderId: Long): Boolean = record(ReplayAction.Cancel(cursor, orderId)) as Boolean
    @Suppress("UNCHECKED_CAST")
    fun modify(positionId: Long, sl: java.math.BigDecimal?, tp: java.math.BigDecimal?): List<String> =
        record(ReplayAction.Modify(cursor, positionId, sl, tp)) as List<String>
    @Suppress("UNCHECKED_CAST")
    fun close(positionId: Long, lots: java.math.BigDecimal? = null): List<String> =
        record(ReplayAction.Close(cursor, positionId, lots)) as List<String>

    private fun record(action: ReplayAction): Any {
        val result = apply(action)
        // Rejected actions do not change state, but keeping them would make rebuilds noisy.
        val accepted = when (result) {
            is SubmitResult.Accepted -> true
            is Boolean -> result
            is List<*> -> result.isEmpty()
            else -> false
        }
        if (accepted) _actions += action
        return result
    }

    private fun apply(action: ReplayAction): Any = when (action) {
        is ReplayAction.Submit -> broker.submit(action.request)
        is ReplayAction.Cancel -> broker.cancelOrder(action.orderId)
        is ReplayAction.Modify -> broker.modifyPosition(action.positionId, action.stopLoss, action.takeProfit)
        is ReplayAction.Close -> broker.requestClose(action.positionId, action.lots, ExitReason.MANUAL)
    }

    private fun advanceOne() {
        broker.onBar(m1[cursor])
        cursor++
    }

    private fun rebuild(actions: List<ReplayAction>, target: Int) {
        broker = newBroker()
        cursor = startIndex
        _actions.clear()
        val byCursor = actions.groupBy { it.cursor }
        while (true) {
            byCursor[cursor]?.forEach { record(it) }
            if (cursor >= target) break
            advanceOne()
        }
    }

    private fun newBroker() = SimulatedBroker(instrument, config.execution, config.limits)
}
