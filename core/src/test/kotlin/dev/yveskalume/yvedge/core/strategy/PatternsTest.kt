package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.randomWalk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PatternsTest {
    /** 20 neutral candles of range 1.0 so ATR(14) is about 1. */
    private fun base(): MutableList<Candle> = (0 until 20).map { Candle(it * 60_000L, 10.0, 10.5, 9.5, 10.1) }.toMutableList()
    private fun MutableList<Candle>.add(o: Double, h: Double, l: Double, c: Double) = add(Candle(size * 60_000L, o, h, l, c))

    @Test
    fun `candlestick patterns follow their definitions`() {
        val c = base()
        c.add(10.4, 10.5, 9.8, 9.9)   // 20 bearish
        c.add(9.8, 10.7, 9.7, 10.6)   // 21 bullish engulfing
        c.add(10.0, 10.05, 9.0, 9.95) // 22 doji: body 0.05 is under 10% of the 1.05 range
        c.add(10.0, 10.25, 9.4, 10.2) // 23 hammer: body 0.2 (24% of range), lower wick 0.6 = 3x body, upper 0.05
        c.add(10.1, 11.0, 9.85, 9.9)  // 24 shooting star: body 0.2, upper wick 0.9 = 4.5x body, lower 0.05
        val found = PatternDetector.detect(c).associate { it.startIndex to it.type }
        assertEquals("Bullish engulfing", found[21])
        assertEquals("Doji", found[22])
        assertEquals("Hammer", found[23])
        assertEquals("Shooting star", found[24])
        assertTrue(PatternDetector.detect(c).all { it.status == PatternStatus.CONFIRMED && it.knownAt == it.startIndex })
    }

    private fun doubleTopPath(breakNeck: Boolean): List<Candle> {
        val closes = mutableListOf<Double>()
        repeat(15) { closes += 10.0 + it * 0.1 }                     // rise to ~11.4
        closes += listOf(12.0, 12.5, 12.0, 11.5)                      // first peak at 12.5 (index 16)
        closes += listOf(11.0, 10.5, 10.0, 10.5, 11.0)                // neckline ~10.0 (index 21)
        closes += listOf(11.5, 12.0, 12.45, 12.0, 11.5, 11.0, 10.8)   // second peak ~12.45 (index 27)
        closes += if (breakNeck) listOf(10.5, 9.5, 9.0) else listOf(11.5, 12.6, 13.2)
        return closes.mapIndexed { i, x -> Candle(i * 60_000L, x - 0.05, x + 0.1, x - 0.1, x) }
    }

    @Test
    fun `double top is developing, then confirmed by a close below the neckline`() {
        val p = PatternDetector.Params(swingLeft = 2, swingRight = 2, minNecklineDepthAtr = 0.5, peakToleranceAtr = 1.0)
        val d = PatternDetector.detect(doubleTopPath(true), p).single { it.type == "Double top" }
        assertEquals(PatternStatus.CONFIRMED, d.status)
        assertEquals(16, d.points[0].index)
        assertEquals(26, d.points[2].index)
        assertEquals(28, d.detectedAt)                                // second peak confirmed after 2 bars
        assertEquals(9.9, d.confirmationLevel!!, 1e-9)                // neckline swing low (close 10.0 - 0.1)
        assertTrue(d.knownAt > d.detectedAt)
        val inv = PatternDetector.detect(doubleTopPath(false), p).single { it.type == "Double top" }
        assertEquals(PatternStatus.INVALIDATED, inv.status)
        // On a prefix that ends before the break, the same pattern is still developing.
        val prefix = PatternDetector.detect(doubleTopPath(true).take(d.knownAt), p).single { it.type == "Double top" }
        assertEquals(PatternStatus.DEVELOPING, prefix.status)
    }

    private fun path(closes: List<Double>) = closes.mapIndexed { i, x -> Candle(i * 60_000L, x - 0.05, x + 0.1, x - 0.1, x) }

    @Test
    fun `head and shoulders confirms on a close below the sloped neckline`() {
        val closes = mutableListOf<Double>()
        repeat(15) { closes += 10.0 + it * 0.1 }                          // 0-14 rise
        closes += listOf(11.8, 12.2, 11.8, 11.3)                          // 15-18 left shoulder at 16 (12.2)
        closes += listOf(10.8, 10.4, 10.8, 11.3)                          // 19-22 trough T1 at 20 (10.4)
        closes += listOf(12.0, 12.8, 13.4, 12.8, 12.0)                    // 23-27 head at 25 (13.4)
        closes += listOf(11.3, 10.6, 11.2, 11.7)                          // 28-31 trough T2 at 29 (10.6)
        closes += listOf(12.1, 12.25, 12.1, 11.6, 11.0)                   // 32-36 right shoulder at 33 (12.25)
        closes += listOf(10.2, 9.8, 9.5)                                  // 37-39 break
        val p = PatternDetector.Params(swingLeft = 2, swingRight = 2, minNecklineDepthAtr = 0.5, peakToleranceAtr = 1.0)
        val hs = PatternDetector.detect(path(closes), p).single { it.type == "Head and shoulders" }
        assertEquals(listOf(16, 20, 25, 29, 33), hs.points.map { it.index })
        assertEquals(PatternStatus.CONFIRMED, hs.status)
        // Neckline through 10.3 (bar 20 low) and 10.5 (bar 29 low), evaluated at the break bar.
        val expected = 10.3 + (10.5 - 10.3) * (hs.knownAt - 20) / 9.0
        assertEquals(expected, hs.confirmationLevel!!, 1e-9)
        assertTrue(path(closes)[hs.knownAt].close < expected)
        assertEquals(13.5, hs.invalidationLevel!!, 1e-9)
    }

    @Test
    fun `triple bottom is the mirror of a triple top`() {
        val closes = mutableListOf<Double>()
        repeat(15) { closes += 14.0 - it * 0.1 }
        closes += listOf(12.2, 11.8, 12.2, 12.7, 13.2, 13.6, 13.2, 12.7, 12.2, 11.85, 12.2, 12.7, 13.2, 13.5, 13.2, 12.7, 12.2, 11.82, 12.2, 12.8, 13.4, 14.0, 14.5)
        val p = PatternDetector.Params(swingLeft = 2, swingRight = 2, minNecklineDepthAtr = 0.5, peakToleranceAtr = 1.0)
        val tb = PatternDetector.detect(path(closes), p).single { it.type == "Triple bottom" }
        assertEquals(Bias.BULLISH, tb.bias)
        assertEquals(PatternStatus.CONFIRMED, tb.status)
    }

    /** Candles following straight lines between pivots (index, price), then [tail] closes. */
    private fun zigzag(pivots: List<Pair<Int, Double>>, tail: List<Double> = emptyList()): List<Candle> {
        val closes = mutableListOf<Double>()
        for ((a, b) in pivots.zipWithNext()) for (i in a.first until b.first) closes += a.second + (b.second - a.second) * (i - a.first) / (b.first - a.first)
        closes += pivots.last().second
        closes += tail
        return path(closes)
    }

    private val gp = PatternDetector.Params(swingLeft = 2, swingRight = 2)

    private fun geometric(c: List<Candle>) = PatternDetector.detect(c, gp).filter { it.points.size >= 4 && it.type !in setOf("Double top", "Double bottom", "Triple top", "Triple bottom", "Head and shoulders", "Inverse head and shoulders") }

    @Test
    fun `ascending triangle confirms on an upward breakout`() {
        val c = zigzag(listOf(0 to 10.0, 6 to 12.0, 12 to 10.5, 18 to 12.0, 24 to 11.0, 30 to 12.0, 36 to 11.5, 39 to 11.9), listOf(12.3, 12.7, 13.0))
        val d = geometric(c).first()
        assertEquals("Ascending triangle", d.type)
        assertEquals(Bias.BULLISH, d.bias)
        assertEquals(PatternStatus.CONFIRMED, d.status)
        assertTrue(c[d.knownAt].close > 12.0)
    }

    @Test
    fun `rectangle takes the direction of its breakout`() {
        val c = zigzag(listOf(0 to 11.0, 6 to 12.0, 12 to 10.0, 18 to 12.0, 24 to 10.0, 30 to 12.0, 36 to 10.0, 39 to 10.6), listOf(10.2, 9.6, 9.2))
        val d = geometric(c).first()
        assertEquals("Rectangle", d.type)
        assertEquals(PatternStatus.CONFIRMED, d.status)
        assertEquals(Bias.BEARISH, d.bias)
    }

    @Test
    fun `falling wedge and bull flag are recognised`() {
        val wedge = zigzag(listOf(0 to 14.0, 6 to 13.6, 12 to 11.0, 18 to 12.8, 24 to 10.6, 30 to 12.0, 36 to 10.3, 39 to 10.9), listOf(11.6, 12.2))
        assertEquals("Falling wedge", geometric(wedge).first().type)
        val flag = zigzag(listOf(0 to 10.0, 10 to 14.0, 13 to 13.4, 16 to 13.8, 19 to 13.2, 22 to 13.6, 25 to 13.0, 27 to 13.3), listOf(13.9, 14.4))
        val f = geometric(flag).first()
        assertEquals("Bull flag", f.type, f.explanation)
        assertEquals(PatternStatus.CONFIRMED, f.status)
    }

    @Test
    fun `detections never depend on later candles`() {
        val bars = randomWalk(800, seed = 21, step = 0.0012).map { it.bid }
        val full = PatternDetector.detect(bars)
        for (cut in listOf(200, 450, 799)) {
            val prefix = PatternDetector.detect(bars.take(cut + 1))
            val expected = full.filter { it.detectedAt <= cut }.map { it.type to it.points }
            assertEquals(expected, prefix.map { it.type to it.points }, "cut $cut")
            for (d in prefix) {
                val f = full.first { it.type == d.type && it.points == d.points }
                assertEquals(if (f.knownAt <= cut) f.status else PatternStatus.DEVELOPING, d.status)
            }
        }
    }
}
