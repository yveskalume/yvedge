package dev.yveskalume.yvedge.core.indicator

import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.randomWalk
import org.ta4j.core.BaseBarSeriesBuilder
import org.ta4j.core.indicators.ATRIndicator
import org.ta4j.core.indicators.RSIIndicator
import org.ta4j.core.indicators.averages.EMAIndicator
import org.ta4j.core.indicators.averages.SMAIndicator
import org.ta4j.core.indicators.helpers.ClosePriceIndicator
import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IndicatorTest {
    private fun c(vararg closes: Double) = closes.mapIndexed { i, v -> Candle(i * 60_000L, v, v, v, v) }

    private fun assertSeries(expected: List<Double?>, actual: List<Double?>, eps: Double = 1e-12) {
        assertEquals(expected.size, actual.size)
        expected.indices.forEach { i ->
            val e = expected[i]; val a = actual[i]
            if (e == null) assertNull(a, "index $i") else assertEquals(e, a!!, eps, "index $i")
        }
    }

    @Test
    fun `hand-calculated SMA EMA WMA`() {
        val data = c(1.0, 2.0, 3.0, 4.0, 5.0)
        assertSeries(listOf(null, null, 2.0, 3.0, 4.0), SmaIndicator.compute(data, mapOf("period" to 3.0)).outputs["value"]!!)
        assertSeries(listOf(null, null, 2.0, 3.0, 4.0), EmaIndicator.compute(data, mapOf("period" to 3.0)).outputs["value"]!!)
        assertSeries(listOf(null, null, 14.0 / 6, 20.0 / 6, 26.0 / 6), WmaIndicator.compute(data, mapOf("period" to 3.0)).outputs["value"]!!)
        // EMA with a non-trivial alpha: n=3 -> alpha 0.5; values after the SMA seed.
        val e = Series.ema(listOf(2.0, 4.0, 6.0, 10.0, 2.0), 3)
        assertSeries(listOf(null, null, 4.0, 7.0, 4.5), e)
    }

    @Test
    fun `hand-calculated Wilder RSI`() {
        val rsi = RsiIndicator.compute(c(1.0, 2.0, 1.0, 2.0, 3.0), mapOf("period" to 2.0)).outputs["value"]!!
        assertSeries(listOf(null, null, 50.0, 75.0, 87.5), rsi)
        val allUp = Series.rsi(listOf(1.0, 2.0, 3.0, 4.0), 2)
        assertEquals(100.0, allUp[3])
    }

    @Test
    fun `hand-calculated ATR with a gap`() {
        val data = listOf(
            Candle(0, 1.5, 2.0, 1.0, 1.5),
            Candle(1, 1.5, 2.5, 1.5, 2.0),
            Candle(2, 3.2, 3.5, 3.0, 3.2), // gap up: TR = 3.5 - 2.0 = 1.5
        )
        assertSeries(listOf(null, 1.0, 1.25), AtrIndicator.compute(data, mapOf("period" to 2.0)).outputs["value"]!!)
    }

    @Test
    fun `warm-up values are null and declared warm-up matches`() {
        val data = randomWalk(200).map { it.bid }
        for (ind in IndicatorRegistry.all.filter { it.metadata.outputs.isNotEmpty() }) {
            val params = emptyMap<String, Double>()
            val result = ind.compute(data, params)
            val w = ind.warmup(params)
            assertEquals(w, result.warmup, ind.metadata.id)
            result.outputs.values.forEach { assertEquals(data.size, it.size) }
            // The primary output is undefined during warm-up (secondary outputs such as +DI may start earlier).
            val primary = result.outputs.getValue(ind.metadata.outputs.first().key)
            assertTrue(primary.take(w).all { it == null } || ind.metadata.id == "macd", "${ind.metadata.id} has values during warm-up")
            // After warm-up every bar has a value (Supertrend shows exactly one of its two lines).
            for (i in w + 1 until data.size) {
                assertTrue(result.outputs.values.any { it[i] != null }, "${ind.metadata.id} has no value at $i after warm-up")
            }
        }
    }

    @Test
    fun `changing future candles never changes past indicator values`() {
        val base = randomWalk(400, seed = 3).map { it.bid }
        val rnd = Random(11)
        for (ind in IndicatorRegistry.all) {
            val original = ind.compute(base, emptyMap())
            for (cut in listOf(60, 150, 399)) {
                val mutated = base.mapIndexed { i, k ->
                    if (i <= cut) k else k.copy(high = k.high + rnd.nextDouble(), low = k.low - rnd.nextDouble(), close = k.close + rnd.nextDouble() - 0.5)
                }
                val after = ind.compute(mutated, emptyMap())
                for (key in original.outputs.keys) {
                    assertEquals(original.outputs[key]!!.take(cut + 1), after.outputs[key]!!.take(cut + 1), "${ind.metadata.id}.$key leaked future data at cut $cut")
                }
            }
        }
    }

    @Test
    fun `matches TA4J reference implementations after convergence`() {
        val candles = randomWalk(1500, seed = 99, start = 1.0850).map { it.bid }
        val series = BaseBarSeriesBuilder().withName("ref").build()
        candles.forEach { k ->
            series.barBuilder()
                .timePeriod(Duration.ofMinutes(1))
                .endTime(Instant.ofEpochMilli(k.time + 60_000))
                .openPrice(k.open).highPrice(k.high).lowPrice(k.low).closePrice(k.close).volume(k.volume)
                .add()
        }
        val close = ClosePriceIndicator(series)
        val checks = listOf(
            Triple("SMA20", Series.sma(candles.map { it.close }, 20)) { i: Int -> SMAIndicator(close, 20).getValue(i).doubleValue() },
            Triple("EMA50", Series.ema(candles.map { it.close }, 50)) { i: Int -> EMAIndicator(close, 50).getValue(i).doubleValue() },
            Triple("RSI14", Series.rsi(candles.map { it.close }, 14)) { i: Int -> RSIIndicator(close, 14).getValue(i).doubleValue() },
            Triple("ATR14", Series.atr(candles, 14)) { i: Int -> ATRIndicator(series, 14).getValue(i).doubleValue() },
        )
        for ((name, ours, ref) in checks) {
            // Seeding differs (TA4J starts from the first value); compare once both have converged.
            for (i in 1000 until candles.size) {
                val a = ours[i]!!
                val b = ref(i)
                assertTrue(abs(a - b) <= 1e-9 * maxOf(1.0, abs(b)), "$name differs at $i: ours=$a ta4j=$b")
            }
        }
    }
}
