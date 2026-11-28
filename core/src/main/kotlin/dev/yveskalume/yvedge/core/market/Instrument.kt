package dev.yveskalume.yvedge.core.market

import dev.yveskalume.yvedge.core.BigDecimalAsString
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Contract specification of a tradable instrument. Nothing about lot sizes or pip values is
 * hardcoded elsewhere: every calculation reads it from here.
 *
 * Quantities are expressed in lots; one lot = [contractSize] units of [baseCurrency]
 * (e.g. 100 000 EUR for EUR/USD, 100 troy ounces for XAU/USD).
 */
@Serializable
data class Instrument(
    val symbol: String,
    val displayName: String,
    val baseCurrency: String,
    val quoteCurrency: String,
    /** Number of decimals prices are quoted with. */
    val pricePrecision: Int,
    val tickSize: BigDecimalAsString,
    val pipSize: BigDecimalAsString,
    val contractSize: BigDecimalAsString,
    val minQuantity: BigDecimalAsString,
    val quantityStep: BigDecimalAsString,
    val volumeKind: VolumeKind = VolumeKind.TICK,
    /** Human-readable trading hours, e.g. "Sun 22:00 - Fri 22:00 UTC (approx.)". Informational. */
    val tradingHours: String = "",
) {
    /** Rounds a raw price to the instrument's tick grid (half-even). */
    fun roundPrice(price: Double): BigDecimal = roundPrice(BigDecimal.valueOf(price))

    fun roundPrice(price: BigDecimal): BigDecimal {
        val ticks = price.divide(tickSize, 0, RoundingMode.HALF_EVEN)
        return ticks.multiply(tickSize).setScale(pricePrecision, RoundingMode.HALF_EVEN)
    }

    /** Rounds a quantity DOWN to the quantity step. Never rounds up. */
    fun floorQuantity(lots: BigDecimal): BigDecimal {
        val steps = lots.divide(quantityStep, 0, RoundingMode.FLOOR)
        return steps.multiply(quantityStep).setScale(quantityStep.scale(), RoundingMode.UNNECESSARY)
    }

    fun isValidQuantity(lots: BigDecimal): Boolean =
        lots >= minQuantity && lots.remainder(quantityStep).signum() == 0

    /** Distance between two prices, in pips. */
    fun pips(distance: BigDecimal): BigDecimal = distance.divide(pipSize, 2, RoundingMode.HALF_EVEN)

    companion object {
        /** Reasonable starting specifications; every field is editable in Settings. */
        val EURUSD = Instrument(
            symbol = "EURUSD",
            displayName = "EUR/USD",
            baseCurrency = "EUR",
            quoteCurrency = "USD",
            pricePrecision = 5,
            tickSize = BigDecimal("0.00001"),
            pipSize = BigDecimal("0.0001"),
            contractSize = BigDecimal("100000"),
            minQuantity = BigDecimal("0.01"),
            quantityStep = BigDecimal("0.01"),
            volumeKind = VolumeKind.TICK,
            tradingHours = "Sun ~22:00 - Fri ~22:00 UTC (varies with DST)",
        )

        val XAUUSD = Instrument(
            symbol = "XAUUSD",
            displayName = "XAU/USD",
            baseCurrency = "XAU",
            quoteCurrency = "USD",
            pricePrecision = 3,
            tickSize = BigDecimal("0.001"),
            pipSize = BigDecimal("0.01"),
            contractSize = BigDecimal("100"),
            minQuantity = BigDecimal("0.01"),
            quantityStep = BigDecimal("0.01"),
            volumeKind = VolumeKind.TICK,
            tradingHours = "Sun ~23:00 - Fri ~22:00 UTC with a daily break (varies with DST)",
        )

        val DEFAULTS = listOf(EURUSD, XAUUSD)
    }
}
