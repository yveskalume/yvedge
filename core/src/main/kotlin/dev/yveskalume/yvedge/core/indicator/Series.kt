package dev.yveskalume.yvedge.core.indicator

import dev.yveskalume.yvedge.core.market.Candle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Causal series functions. Each output index i uses only inputs 0..i. `null` marks warm-up or
 * undefined values (e.g. gaps in an input series propagate as null).
 *
 * Conventions (match TradingView / Wilder):
 * - EMA is seeded with the SMA of the first `n` values; alpha = 2 / (n + 1).
 * - RSI and ATR use Wilder smoothing (alpha = 1 / n) seeded with a simple average.
 */
object Series {

    fun sma(values: List<Double?>, n: Int): List<Double?> {
        require(n >= 1)
        val out = arrayOfNulls<Double>(values.size)
        var sum = 0.0
        var count = 0 // consecutive non-null values in the window
        for (i in values.indices) {
            val v = values[i]
            if (v == null) { sum = 0.0; count = 0; continue }
            sum += v
            count++
            if (count > n) { sum -= values[i - n]!!; count = n }
            if (count == n) out[i] = sum / n
        }
        return out.toList()
    }

    fun ema(values: List<Double?>, n: Int): List<Double?> = smoothed(values, n, 2.0 / (n + 1))

    /** Wilder's moving average (RMA). */
    fun rma(values: List<Double?>, n: Int): List<Double?> = smoothed(values, n, 1.0 / n)

    private fun smoothed(values: List<Double?>, n: Int, alpha: Double): List<Double?> {
        require(n >= 1)
        val out = arrayOfNulls<Double>(values.size)
        var prev: Double? = null
        var seedSum = 0.0
        var seedCount = 0
        for (i in values.indices) {
            val v = values[i]
            if (v == null) { prev = null; seedSum = 0.0; seedCount = 0; continue }
            val p = prev
            if (p == null) {
                seedSum += v
                seedCount++
                if (seedCount == n) { prev = seedSum / n; out[i] = prev }
            } else {
                val next = alpha * v + (1 - alpha) * p
                prev = next
                out[i] = next
            }
        }
        return out.toList()
    }

    fun wma(values: List<Double?>, n: Int): List<Double?> {
        require(n >= 1)
        val denom = n * (n + 1) / 2.0
        return values.indices.map { i ->
            if (i < n - 1) return@map null
            var s = 0.0
            for (k in 0 until n) {
                val v = values[i - k] ?: return@map null
                s += v * (n - k)
            }
            s / denom
        }
    }

    /** Population standard deviation over a rolling window. */
    fun stdev(values: List<Double?>, n: Int): List<Double?> {
        val mean = sma(values, n)
        return values.indices.map { i ->
            val m = mean[i] ?: return@map null
            var s = 0.0
            for (k in 0 until n) { val d = values[i - k]!! - m; s += d * d }
            sqrt(s / n)
        }
    }

    fun rsi(values: List<Double?>, n: Int): List<Double?> {
        val gains = ArrayList<Double?>(values.size)
        val losses = ArrayList<Double?>(values.size)
        for (i in values.indices) {
            val cur = values[i]
            val prev = if (i > 0) values[i - 1] else null
            if (cur == null || prev == null) { gains += null; losses += null } else {
                val ch = cur - prev
                gains += max(ch, 0.0)
                losses += max(-ch, 0.0)
            }
        }
        val ag = rma(gains, n)
        val al = rma(losses, n)
        return values.indices.map { i ->
            val g = ag[i] ?: return@map null
            val l = al[i] ?: return@map null
            when {
                l == 0.0 && g == 0.0 -> 50.0
                l == 0.0 -> 100.0
                else -> 100.0 - 100.0 / (1.0 + g / l)
            }
        }
    }

    fun trueRange(candles: List<Candle>): List<Double?> = candles.indices.map { i ->
        val c = candles[i]
        if (i == 0) c.high - c.low else {
            val pc = candles[i - 1].close
            maxOf(c.high - c.low, abs(c.high - pc), abs(c.low - pc))
        }
    }

    fun atr(candles: List<Candle>, n: Int): List<Double?> = rma(trueRange(candles), n)

    fun subtract(a: List<Double?>, b: List<Double?>): List<Double?> =
        a.indices.map { i -> val x = a[i]; val y = b[i]; if (x == null || y == null) null else x - y }
}
