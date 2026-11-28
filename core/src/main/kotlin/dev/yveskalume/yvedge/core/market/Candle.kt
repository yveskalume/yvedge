package dev.yveskalume.yvedge.core.market

import kotlinx.serialization.Serializable

/**
 * One OHLC candle. [time] is the bucket open time in epoch milliseconds (UTC).
 *
 * Prices are doubles because they come from data feeds with a fixed number of decimals and
 * are used for indicator statistics. Anything that moves money (fills, P&L, sizing) converts
 * them to BigDecimal with the instrument's explicit rounding rules first.
 */
@Serializable
data class Candle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double = 0.0,
)

/** What the volume number of a data set actually means. Shown in the UI; never mixed silently. */
@Serializable
enum class VolumeKind {
    /** Exchange-reported traded volume. */
    TRADED,
    /** Provider-specific activity measure (e.g. Dukascopy FX volume, tick counts). Not traded volume. */
    TICK,
    /** No volume information. */
    NONE,
}

/**
 * A market bar with both sides of the book. [bid] is always present; [ask] is present when the
 * data source provides ask prices. When [ask] is missing, the execution model derives ask prices
 * from the configured spread and says so in the trade record.
 *
 * [complete] is false for a higher-timeframe bar that is still forming (built only from the
 * M1 bars revealed so far).
 */
@Serializable
data class MarketBar(
    val bid: Candle,
    val ask: Candle? = null,
    val complete: Boolean = true,
) {
    val time: Long get() = bid.time
}
