package dev.yveskalume.yvedge.core.risk

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.execution.ConversionUnavailableException
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.market.Instrument
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

@Serializable
data class SizingRequest(
    val symbol: String,
    val accountCurrency: String = "USD",
    val equity: BigDecimalAsString,
    val riskPercent: BigDecimalAsString,
    val side: Side,
    val entry: BigDecimalAsString,
    val stopLoss: BigDecimalAsString,
    /** Target reward:risk, e.g. 2 for 1:2. Used to derive the take profit. */
    val rewardRisk: BigDecimalAsString? = null,
    val takeProfit: BigDecimalAsString? = null,
    val leverage: BigDecimalAsString = BigDecimal("30"),
    val commissionPerLotPerSide: BigDecimalAsString = BigDecimal.ZERO,
    /** Expected spread in price units, counted as a cost for market entries. */
    val spread: BigDecimalAsString = BigDecimal.ZERO,
    /** Rate for converting the quote currency into the account currency when neither matches. */
    val quoteToAccountRate: BigDecimalAsString? = null,
)

@Serializable
data class SizingResult(
    val ok: Boolean,
    /** Explanations; when [ok] is false these say why no trade fits the risk budget. */
    val messages: List<String>,
    val riskBudget: BigDecimalAsString,
    val lots: BigDecimalAsString,
    val units: BigDecimalAsString,
    val stopDistance: BigDecimalAsString,
    val stopDistancePips: BigDecimalAsString,
    val estimatedLoss: BigDecimalAsString,
    val estimatedProfit: BigDecimalAsString?,
    val takeProfit: BigDecimalAsString?,
    val rewardRisk: BigDecimalAsString?,
    val requiredMargin: BigDecimalAsString,
    val estimatedCosts: BigDecimalAsString,
    val actualRiskPercent: BigDecimalAsString,
)

/**
 * Position sizing from a risk budget. The quantity is always rounded DOWN to the instrument's
 * quantity step; if even the minimum quantity would risk more than the budget, the result is
 * rejected with an explanation instead of being rounded up.
 *
 * Loss per lot = |entry - stop| x contract size (converted) + round-trip commission + spread cost.
 */
object PositionSizer {
    private val mc = MathContext.DECIMAL64
    private val HUNDRED = BigDecimal(100)

    fun size(req: SizingRequest, instrument: Instrument): SizingResult {
        val messages = mutableListOf<String>()
        val entry = instrument.roundPrice(req.entry)
        val stop = instrument.roundPrice(req.stopLoss)
        val distance = (entry - stop).abs()
        val budget = (req.equity * req.riskPercent).divide(HUNDRED, mc).setScale(2, RoundingMode.HALF_EVEN)

        val wrongSide = (req.side == Side.BUY && stop >= entry) || (req.side == Side.SELL && stop <= entry)
        if (wrongSide) messages += "The stop loss must be ${if (req.side == Side.BUY) "below" else "above"} the entry for a ${req.side} trade"
        if (distance.signum() == 0) messages += "Entry and stop loss are equal"
        if (req.riskPercent.signum() <= 0) messages += "Risk percentage must be positive"

        val toAccount: (BigDecimal, BigDecimal) -> BigDecimal = { amount, rate ->
            when (req.accountCurrency) {
                instrument.quoteCurrency -> amount
                instrument.baseCurrency -> amount.divide(rate, mc)
                else -> req.quoteToAccountRate?.let { amount * it }
                    ?: throw ConversionUnavailableException("Provide a ${instrument.quoteCurrency}->${req.accountCurrency} rate")
            }
        }

        val tp = req.takeProfit?.let { instrument.roundPrice(it) } ?: req.rewardRisk?.let { rr ->
            instrument.roundPrice(entry + distance * rr * BigDecimal(if (req.side == Side.BUY) 1 else -1))
        }
        if (messages.isNotEmpty()) return empty(req, budget, distance, instrument, messages, tp)

        val lossPerLot = toAccount(distance * instrument.contractSize, entry)
        val costPerLot = req.commissionPerLotPerSide * BigDecimal(2) + toAccount(req.spread * instrument.contractSize, entry)
        val perLot = lossPerLot + costPerLot
        val rawLots = budget.divide(perLot, mc)
        val lots = instrument.floorQuantity(rawLots)

        if (lots < instrument.minQuantity) {
            val minRisk = (perLot * instrument.minQuantity).setScale(2, RoundingMode.HALF_EVEN)
            messages += "The minimum position of ${instrument.minQuantity.toPlainString()} lots would risk ${minRisk.toPlainString()} ${req.accountCurrency}, " +
                "more than the budget of ${budget.toPlainString()} ${req.accountCurrency} (${req.riskPercent.toPlainString()}% of equity). " +
                "Use a closer stop, a larger risk percentage, or skip the trade. The size is never rounded up."
            return empty(req, budget, distance, instrument, messages, tp)
        }

        val loss = (lossPerLot * lots).setScale(2, RoundingMode.HALF_EVEN)
        val costs = (costPerLot * lots).setScale(2, RoundingMode.HALF_EVEN)
        val profit = tp?.let { (toAccount((tp - entry).abs() * instrument.contractSize, entry) * lots - costs).setScale(2, RoundingMode.HALF_EVEN) }
        val margin = toAccount(lots * instrument.contractSize * entry, entry).divide(req.leverage, mc).setScale(2, RoundingMode.HALF_EVEN)
        val totalRisk = loss + costs
        val actualPct = if (req.equity.signum() == 0) BigDecimal.ZERO else (totalRisk * HUNDRED).divide(req.equity, 3, RoundingMode.HALF_EVEN)
        if (rawLots.compareTo(lots) != 0) messages += "Quantity rounded down from ${rawLots.setScale(4, RoundingMode.DOWN).toPlainString()} to the ${instrument.quantityStep.toPlainString()}-lot step"
        if (margin > req.equity) messages += "Required margin exceeds equity at 1:${req.leverage.toPlainString()} leverage"

        return SizingResult(
            ok = margin <= req.equity,
            messages = messages,
            riskBudget = budget,
            lots = lots,
            units = lots * instrument.contractSize,
            stopDistance = distance,
            stopDistancePips = instrument.pips(distance),
            estimatedLoss = totalRisk,
            estimatedProfit = profit,
            takeProfit = tp,
            rewardRisk = tp?.let { (it - entry).abs().divide(distance, 2, RoundingMode.HALF_EVEN) },
            requiredMargin = margin,
            estimatedCosts = costs,
            actualRiskPercent = actualPct,
        )
    }

    private fun empty(req: SizingRequest, budget: BigDecimal, distance: BigDecimal, instrument: Instrument, messages: List<String>, tp: BigDecimal?) = SizingResult(
        ok = false, messages = messages, riskBudget = budget, lots = BigDecimal.ZERO, units = BigDecimal.ZERO,
        stopDistance = distance, stopDistancePips = instrument.pips(distance), estimatedLoss = BigDecimal.ZERO,
        estimatedProfit = null, takeProfit = tp, rewardRisk = null, requiredMargin = BigDecimal.ZERO,
        estimatedCosts = BigDecimal.ZERO, actualRiskPercent = BigDecimal.ZERO,
    )
}
