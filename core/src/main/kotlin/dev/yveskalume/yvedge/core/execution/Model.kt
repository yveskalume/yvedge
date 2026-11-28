package dev.yveskalume.yvedge.core.execution

import dev.yveskalume.yvedge.core.BigDecimalAsString
import kotlinx.serialization.Serializable
import java.math.BigDecimal

@Serializable
enum class Side {
    BUY, SELL;
    val sign: Int get() = if (this == BUY) 1 else -1
}

@Serializable
enum class OrderType { MARKET, LIMIT, STOP }

/** What to assume when stop loss and take profit are both touched inside one bar. */
@Serializable
enum class AmbiguityPolicy {
    /** Conservative default: the stop loss is assumed to have been hit first. */
    STOP_LOSS_FIRST,
    /** Optimistic: take profit first. Results are still flagged as ambiguous. */
    TAKE_PROFIT_FIRST,
}

@Serializable
enum class ExitReason { STOP_LOSS, TAKE_PROFIT, MANUAL, STRATEGY, STOP_OUT, END_OF_DATA }

/** Where an ask price came from. */
@Serializable
enum class AskSource { DATA, MODELED_SPREAD }

@Serializable
data class ExecutionConfig(
    val accountCurrency: String = "USD",
    val initialBalance: BigDecimalAsString = BigDecimal("10000.00"),
    /** Account leverage, e.g. 30 means 1:30. Margin = notional / leverage. */
    val leverage: BigDecimalAsString = BigDecimal("30"),
    /** Commission per lot per side, in account currency. */
    val commissionPerLotPerSide: BigDecimalAsString = BigDecimal("3.50"),
    /** Spread in price units used only when the data has no ask prices. */
    val fallbackSpread: BigDecimalAsString = BigDecimal("0.00010"),
    /** Adverse slippage in price units applied to market and stop fills. */
    val slippage: BigDecimalAsString = BigDecimal.ZERO,
    /** Financing per lot per rollover, in account currency (negative = charge). */
    val swapLongPerLot: BigDecimalAsString = BigDecimal.ZERO,
    val swapShortPerLot: BigDecimalAsString = BigDecimal.ZERO,
    /** UTC hour at which financing is applied to open positions. */
    val rolloverHourUtc: Int = 22,
    /** Positions are force-closed when equity / used margin falls below this ratio. */
    val stopOutLevel: BigDecimalAsString = BigDecimal("0.50"),
    val ambiguityPolicy: AmbiguityPolicy = AmbiguityPolicy.STOP_LOSS_FIRST,
    /**
     * Fixed conversion rates for currencies that cannot be derived from the traded instrument,
     * keyed like "JPYUSD" (1 JPY = x USD). Static rates are a documented approximation.
     */
    val staticRates: Map<String, BigDecimalAsString> = emptyMap(),
)

@Serializable
data class RiskLimits(
    /** Maximum loss at stop, as % of equity, for a single new position. Null = unlimited. */
    val maxRiskPerTradePercent: BigDecimalAsString? = BigDecimal("2"),
    /** New entries are blocked once the day's loss reaches this % of start-of-day balance. */
    val maxDailyLossPercent: BigDecimalAsString? = BigDecimal("5"),
    val maxTradesPerDay: Int? = null,
    val maxOpenPositions: Int? = 5,
    /** Maximum total open quantity in lots. */
    val maxTotalLots: BigDecimalAsString? = null,
    /** Maximum effective leverage (total notional / equity). */
    val maxEffectiveLeverage: BigDecimalAsString? = null,
    /** Require a stop loss on every new position. */
    val requireStopLoss: Boolean = false,
)

@Serializable
data class OrderRequest(
    val side: Side,
    val type: OrderType = OrderType.MARKET,
    val lots: BigDecimalAsString,
    /** Trigger price for LIMIT/STOP orders. */
    val price: BigDecimalAsString? = null,
    val stopLoss: BigDecimalAsString? = null,
    val takeProfit: BigDecimalAsString? = null,
    /** Pending orders are cancelled at this simulation time (epoch ms). */
    val expiresAt: Long? = null,
    val source: String = "manual",
    val reason: String = "",
)

@Serializable
data class PendingOrder(
    val id: Long,
    val request: OrderRequest,
    val createdAt: Long,
)

@Serializable
data class Position(
    val id: Long,
    val side: Side,
    val lots: BigDecimalAsString,
    val entryPrice: BigDecimalAsString,
    val entryTime: Long,
    val stopLoss: BigDecimalAsString?,
    val takeProfit: BigDecimalAsString?,
    val initialStopLoss: BigDecimalAsString?,
    val initialLots: BigDecimalAsString,
    /** Entry commission still attributable to the remaining lots. */
    val entryCommission: BigDecimalAsString,
    val swap: BigDecimalAsString,
    val spreadAtEntry: BigDecimalAsString,
    val askSource: AskSource,
    val source: String,
    val reason: String,
    /** Time at which the position was filled intrabar (pending order); SL/TP in that bar is conservative. */
    val filledIntrabar: Boolean,
)

@Serializable
data class Trade(
    val id: Long,
    val positionId: Long,
    val symbol: String,
    val side: Side,
    val lots: BigDecimalAsString,
    val entryTime: Long,
    val entryPrice: BigDecimalAsString,
    val exitTime: Long,
    val exitPrice: BigDecimalAsString,
    val stopLoss: BigDecimalAsString?,
    val takeProfit: BigDecimalAsString?,
    val grossPnl: BigDecimalAsString,
    val commission: BigDecimalAsString,
    val swap: BigDecimalAsString,
    val netPnl: BigDecimalAsString,
    /** Money at risk at entry (distance to initial stop), null when there was no stop. */
    val riskAmount: BigDecimalAsString?,
    /** Net P&L divided by initial risk. Null when risk is undefined. */
    val rMultiple: BigDecimalAsString?,
    val exitReason: ExitReason,
    /** True when the exit depended on an intrabar ordering assumption. */
    val ambiguous: Boolean,
    /** True when the exit filled at a worse price than requested because price gapped through it. */
    val gapped: Boolean,
    val spreadAtEntry: BigDecimalAsString,
    val askSource: AskSource,
    val source: String,
    val entryReason: String,
    val exitNote: String,
)

@Serializable
data class AccountSnapshot(
    val time: Long,
    val currency: String,
    val balance: BigDecimalAsString,
    val equity: BigDecimalAsString,
    val unrealizedPnl: BigDecimalAsString,
    val realizedPnl: BigDecimalAsString,
    val usedMargin: BigDecimalAsString,
    val freeMargin: BigDecimalAsString,
    /** Equity / used margin, null when no margin is used. */
    val marginLevel: BigDecimalAsString?,
    /** Notional that could still be opened with the free margin, in account currency. */
    val buyingPower: BigDecimalAsString,
)

@Serializable
enum class EventType { ORDER_ACCEPTED, ORDER_REJECTED, ORDER_FILLED, ORDER_CANCELLED, ORDER_EXPIRED, POSITION_MODIFIED, POSITION_CLOSED, SWAP, STOP_OUT, INFO }

@Serializable
data class ExecutionEvent(
    val time: Long,
    val type: EventType,
    val message: String,
    val orderId: Long? = null,
    val positionId: Long? = null,
)

@Serializable
sealed interface SubmitResult {
    @Serializable
    data class Accepted(val orderId: Long) : SubmitResult
    @Serializable
    data class Rejected(val reasons: List<String>) : SubmitResult
}

class ConversionUnavailableException(message: String) : RuntimeException(message)
