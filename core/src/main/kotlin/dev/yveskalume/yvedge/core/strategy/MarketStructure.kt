package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.market.Candle
import kotlinx.serialization.Serializable

@Serializable
enum class SwingType { HIGH, LOW }

/**
 * A swing point at bar [index]. It only becomes known when bar [confirmedAt] has closed, i.e.
 * after [MarketStructure.swings]' `right` further bars. Using it earlier would be look-ahead.
 */
@Serializable
data class Swing(val index: Int, val type: SwingType, val price: Double, val confirmedAt: Int)

object MarketStructure {
    /**
     * Pivot swings. A swing high at i has a high strictly above the previous [left] highs and at
     * least as high as the next [right] highs (ties resolve to the earliest bar). Lows mirror this.
     */
    fun swings(candles: List<Candle>, left: Int, right: Int): List<Swing> {
        require(left >= 1 && right >= 1)
        val out = mutableListOf<Swing>()
        for (i in left until candles.size - right) {
            val h = candles[i].high
            val l = candles[i].low
            var isHigh = true
            var isLow = true
            for (k in 1..left) {
                if (candles[i - k].high >= h) isHigh = false
                if (candles[i - k].low <= l) isLow = false
            }
            for (k in 1..right) {
                if (candles[i + k].high > h) isHigh = false
                if (candles[i + k].low < l) isLow = false
            }
            if (isHigh) out += Swing(i, SwingType.HIGH, h, i + right)
            if (isLow) out += Swing(i, SwingType.LOW, l, i + right)
        }
        return out
    }

    /**
     * Groups swing prices that lie within [tolerance] of each other (single-link clustering on
     * sorted prices), never letting a cluster grow wider than [maxWidth]. Returns clusters as
     * (lowest, highest, touches).
     */
    fun clusters(prices: List<Double>, tolerance: Double, maxWidth: Double = Double.POSITIVE_INFINITY): List<Triple<Double, Double, Int>> {
        if (prices.isEmpty()) return emptyList()
        val sorted = prices.sorted()
        val out = mutableListOf<Triple<Double, Double, Int>>()
        var lo = sorted[0]; var hi = sorted[0]; var n = 1
        for (p in sorted.drop(1)) {
            if (p - hi <= tolerance && p - lo <= maxWidth) { hi = p; n++ } else { out += Triple(lo, hi, n); lo = p; hi = p; n = 1 }
        }
        out += Triple(lo, hi, n)
        return out
    }
}
