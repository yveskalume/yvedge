package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.execution.ExecutionConfig
import dev.yveskalume.yvedge.core.execution.ExitReason
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.core.execution.OrderType
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.execution.SimulatedBroker
import dev.yveskalume.yvedge.core.execution.SubmitResult
import dev.yveskalume.yvedge.core.risk.PositionSizer
import dev.yveskalume.yvedge.core.risk.SizingRequest
import java.math.BigDecimal

/** What applying one strategy decision did. At most one of [action] and [rejection] is set. */
data class DecisionOutcome(
    /** Human-readable description of what was done, null when nothing was done. */
    val action: String? = null,
    /** Broker order id of an accepted entry. */
    val orderId: Long? = null,
    /** Why the decision could not be carried out (sizing, risk limits, protective levels). */
    val rejection: String? = null,
)

/**
 * Turns strategy [Decision]s into [SimulatedBroker] commands. Shared by the backtester and live
 * paper trading so a strategy trades the same way in both.
 *
 * Entries are sized from the broker's equity and current executable price (ask for buys, bid for
 * sells) with [PositionSizer], which never rounds a size up; the market order then fills at the
 * next M1 open.
 */
object DecisionExecutor {
    fun apply(
        d: Decision,
        broker: SimulatedBroker,
        execution: ExecutionConfig,
        riskPercent: BigDecimal,
        /** Position source tag; exits and modifications only touch positions with this source. */
        source: String,
        reason: String,
    ): DecisionOutcome {
        val instrument = broker.instrument
        return when (d) {
            is Decision.Enter -> {
                val snap = broker.snapshot()
                val quote = broker.quote()
                val entry = if (d.side == Side.BUY) quote?.second else quote?.first
                if (entry == null) DecisionOutcome(rejection = "entry skipped: no executable price yet") else {
                    val risk = d.riskPercent?.let { BigDecimal.valueOf(it) } ?: riskPercent
                    val sizing = PositionSizer.size(
                        SizingRequest(instrument.symbol, execution.accountCurrency, snap.equity, risk, d.side, entry,
                            instrument.roundPrice(d.stopLoss), takeProfit = d.takeProfit?.let { instrument.roundPrice(it) },
                            leverage = execution.leverage, commissionPerLotPerSide = execution.commissionPerLotPerSide),
                        instrument,
                    )
                    if (!sizing.ok || sizing.lots.signum() == 0) {
                        DecisionOutcome(rejection = "entry skipped: ${sizing.messages.joinToString(" ")}")
                    } else {
                        val res = broker.submit(OrderRequest(d.side, OrderType.MARKET, sizing.lots, null, instrument.roundPrice(d.stopLoss),
                            d.takeProfit?.let { instrument.roundPrice(it) }, source = source, reason = reason))
                        when (res) {
                            is SubmitResult.Accepted -> DecisionOutcome(action = "#${res.orderId}", orderId = res.orderId)
                            is SubmitResult.Rejected -> DecisionOutcome(rejection = res.reasons.joinToString("; "))
                        }
                    }
                }
            }
            is Decision.Exit -> {
                val targets = broker.positions.filter { it.source == source && (d.positionId == null || it.id == d.positionId) }
                targets.forEach { broker.requestClose(it.id, null, ExitReason.STRATEGY, d.reason) }
                DecisionOutcome(action = if (targets.isEmpty()) null else "exit ${targets.joinToString { "#${it.id}" }}: ${d.reason}")
            }
            is Decision.ModifyStop -> {
                val pos = broker.positions.firstOrNull { it.id == d.positionId && it.source == source }
                if (pos == null) DecisionOutcome() else broker.modifyPosition(pos.id, instrument.roundPrice(d.price), pos.takeProfit).let {
                    if (it.isEmpty()) DecisionOutcome(action = "stop #${pos.id} -> ${d.price}") else DecisionOutcome(rejection = it.joinToString())
                }
            }
            is Decision.ModifyTarget -> {
                val pos = broker.positions.firstOrNull { it.id == d.positionId && it.source == source }
                if (pos == null) DecisionOutcome() else broker.modifyPosition(pos.id, pos.stopLoss, instrument.roundPrice(d.price)).let {
                    if (it.isEmpty()) DecisionOutcome(action = "target #${pos.id} -> ${d.price}") else DecisionOutcome(rejection = it.joinToString())
                }
            }
        }
    }
}
