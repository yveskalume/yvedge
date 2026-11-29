package dev.yveskalume.yvedge.core.indicator

import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.randomWalk
import org.ta4j.core.BaseBarSeriesBuilder
import org.ta4j.core.indicators.CCIIndicator
import org.ta4j.core.indicators.ROCIndicator
import org.ta4j.core.indicators.StochasticOscillatorKIndicator
import org.ta4j.core.indicators.WilliamsRIndicator as Ta4jWilliamsR
import org.ta4j.core.indicators.adx.ADXIndicator
import org.ta4j.core.indicators.adx.PlusDIIndicator
import org.ta4j.core.indicators.donchian.DonchianChannelUpperIndicator
import org.ta4j.core.indicators.helpers.ClosePriceIndicator
import org.ta4j.core.indicators.volume.OnBalanceVolumeIndicator
import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoreIndicatorsTest {
    private val candles: List<Candle> = randomWalk(1500, seed = 17, start = 1.0850).mapIndexed { i, b -> b.bid.copy(volume = 10.0 + (i * 7 % 13)) }
    private val series = BaseBarSeriesBuilder().withName("ref").build().also { s ->
        candles.forEach { k ->
            s.barBuilder().timePeriod(Duration.ofMinutes(1)).endTime(Instant.ofEpochMilli(k.time + 60_000))
                .openPrice(k.open).highPrice(k.high).lowPrice(k.low).closePrice(k.close).volume(k.volume).add()
        }
    }

    private fun check(name: String, ours: List<Double?>, from: Int, tol: Double = 1e-9, ref: (Int) -> Double) {
        for (i in from until candles.size) {
            val a = ours[i] ?: error("$name is null at $i")
            val b = ref(i)
            assertTrue(abs(a - b) <= tol * maxOf(1.0, abs(b)), "$name differs at $i: ours=$a ta4j=$b")
        }
    }

    @Test
    fun `match TA4J reference implementations`() {
        val close = ClosePriceIndicator(series)
        check("CCI20", CciIndicator.compute(candles, mapOf("period" to 20.0)).outputs["value"]!!, 19) { CCIIndicator(series, 20).getValue(it).doubleValue() }
        check("WillR14", WilliamsRIndicator.compute(candles, mapOf("period" to 14.0)).outputs["value"]!!, 13) { Ta4jWilliamsR(series, 14).getValue(it).doubleValue() }
        check("ROC12", RocIndicator.compute(candles, mapOf("period" to 12.0)).outputs["value"]!!, 12) { ROCIndicator(close, 12).getValue(it).doubleValue() }
        check("OBV", ObvIndicator.compute(candles, emptyMap()).outputs["value"]!!, 0) { OnBalanceVolumeIndicator(series).getValue(it).doubleValue() }
        check("StochK raw", StochasticIndicator.compute(candles, mapOf("period" to 14.0, "smoothK" to 1.0, "d" to 1.0)).outputs["k"]!!, 13) { StochasticOscillatorKIndicator(series, 14).getValue(it).doubleValue() }
        check("Donchian upper", DonchianIndicator.compute(candles, mapOf("period" to 20.0)).outputs["upper"]!!, 19) { DonchianChannelUpperIndicator(series, 20).getValue(it).doubleValue() }
        // Wilder smoothing is seeded differently; compare after convergence.
        val adx = AdxIndicator.compute(candles, mapOf("period" to 14.0)).outputs
        check("+DI14", adx["plusDi"]!!, 1000, 1e-6) { PlusDIIndicator(series, 14).getValue(it).doubleValue() }
        check("ADX14", adx["adx"]!!, 1000, 1e-6) { ADXIndicator(series, 14).getValue(it).doubleValue() }
    }

    @Test
    fun `supertrend flips when the close crosses the band`() {
        // Flat range then a collapse: the trend must flip to down once.
        val c = (0 until 30).map { i -> val p = if (i < 20) 1.0 else 0.8 - (i - 20) * 0.01; Candle(i * 60_000L, p, p + 0.01, p - 0.01, p) }
        val r = SupertrendIndicator.compute(c, mapOf("period" to 3.0, "multiplier" to 1.0)).outputs
        assertNull(r["up"]!![0]); assertNull(r["down"]!![0])
        assertTrue(r["up"]!![10] != null && r["down"]!![10] == null, "uptrend in the flat part")
        assertTrue(r["down"]!![25] != null && r["up"]!![25] == null, "downtrend after the drop")
        val flips = (1 until c.size).count { (r["up"]!![it] == null) != (r["up"]!![it - 1] == null) && r["up"]!![it - 1] != null }
        assertEquals(1, flips)
    }

    @Test
    fun `vwap resets daily and weights by volume`() {
        val day = 86_400_000L
        val c = listOf(
            Candle(0, 1.0, 1.0, 1.0, 1.0, 1.0),
            Candle(60_000, 2.0, 2.0, 2.0, 2.0, 3.0),
            Candle(day, 5.0, 5.0, 5.0, 5.0, 2.0),
        )
        val v = VwapIndicator.compute(c, emptyMap()).outputs["value"]!!
        assertEquals(1.0, v[0]!!, 1e-12)
        assertEquals((1.0 + 6.0) / 4.0, v[1]!!, 1e-12)
        assertEquals(5.0, v[2]!!, 1e-12)
    }

    @Test
    fun `zero ranges are undefined rather than misleading`() {
        val flat = (0 until 20).map { Candle(it * 60_000L, 1.0, 1.0, 1.0, 1.0) }
        assertTrue(StochasticIndicator.compute(flat, emptyMap()).outputs["k"]!!.all { it == null })
        assertTrue(WilliamsRIndicator.compute(flat, emptyMap()).outputs["value"]!!.all { it == null })
        assertTrue(CciIndicator.compute(flat, mapOf("period" to 5.0)).outputs["value"]!!.all { it == null })
    }
}
