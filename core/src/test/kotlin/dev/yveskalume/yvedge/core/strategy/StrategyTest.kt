package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Timeframe
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StrategyTest {

    @Test
    fun `swings are confirmed only after the right-hand bars close`() {
        val highs = listOf(1.0, 2.0, 3.0, 5.0, 4.0, 3.5, 6.0, 2.0)
        val candles = highs.mapIndexed { i, h -> Candle(i.toLong(), h - 0.5, h, h - 1.0, h - 0.2) }
        val sw = MarketStructure.swings(candles, left = 2, right = 2).filter { it.type == SwingType.HIGH }
        assertEquals(1, sw.size)
        assertEquals(3, sw[0].index)
        assertEquals(5.0, sw[0].price)
        assertEquals(5, sw[0].confirmedAt)
        // A FrameView with 5 closed bars (indexes 0..4) must not see it yet.
        val frame = Frame(Timeframe.M1, candles.map { dev.yveskalume.yvedge.core.market.MarketBar(it) })
        assertTrue(FrameView(frame, 5).confirmedSwings(2, 2).none { it.type == SwingType.HIGH })
        assertEquals(1, FrameView(frame, 6).confirmedSwings(2, 2).count { it.type == SwingType.HIGH })
    }

    @Test
    fun `clusters group nearby levels`() {
        val c = MarketStructure.clusters(listOf(1.1000, 1.1002, 1.1010, 1.1003), 0.00025)
        assertEquals(2, c.size)
        assertEquals(Triple(1.1000, 1.1003, 3), c[0])
    }

    private val params = mapOf(
        "trendEma" to 3.0, "slopeBars" to 1.0, "swingLeft" to 2.0, "swingRight" to 2.0, "atr" to 3.0,
        "session" to 0.0, "lookback" to 60.0,
    )

    // 2024-01-08 (Monday) 00:00 UTC
    private val start = Instant.parse("2024-01-08T00:00:00Z").toEpochMilli()

    /** Uptrend, swing high P, pullback, breakout, retest, bullish confirmation. */
    private fun scenario(): Pair<List<DoubleArray>, Double> {
        val path = mutableListOf<DoubleArray>()
        var c = 1.1000
        repeat(40) { c += 0.0004; path += doubleArrayOf(c - 0.0003, c + 0.0003, c - 0.0006, c) }
        val c41 = c + 0.0004
        val peak = c41 + 0.0006
        path += doubleArrayOf(c, peak, c - 0.0002, c41)                                     // 40: swing high candle
        path += doubleArrayOf(c41, c41 + 0.0001, c41 - 0.0006, c41 - 0.0005)                // 41
        path += doubleArrayOf(c41 - 0.0005, c41 - 0.0004, c41 - 0.0011, c41 - 0.0010)       // 42
        path += doubleArrayOf(c41 - 0.0010, c41 - 0.0002, c41 - 0.0012, c41 - 0.0003)       // 43
        path += doubleArrayOf(c41 - 0.0003, c41 + 0.0003, c41 - 0.0004, c41 + 0.0002)       // 44
        path += doubleArrayOf(c41 + 0.0002, peak - 0.0001, c41, peak - 0.0002)              // 45
        path += doubleArrayOf(peak - 0.0002, peak + 0.0008, peak - 0.0003, peak + 0.0006)   // 46: breakout
        path += doubleArrayOf(peak + 0.0006, peak + 0.0007, peak - 0.0001, peak + 0.0002)   // 47: retest (bearish)
        path += doubleArrayOf(peak + 0.0002, peak + 0.0011, peak + 0.0001, peak + 0.0010)   // 48: bullish confirmation
        repeat(4) { path += doubleArrayOf(peak + 0.0010, peak + 0.0012, peak + 0.0008, peak + 0.0011) }
        return path to peak
    }

    @Test
    fun `breakout and retest walks through its states and enters on confirmation`() {
        val (path, peak) = scenario()
        val evals = evaluateOver(BreakoutRetestStrategy, params, m1FromM15Path(start, path))
        fun at(index: Int) = evals.first { it.first == start + (index + 1) * 15 * 60_000L }.second

        assertTrue(at(46).state.startsWith("Long: waiting for retest"), at(46).state + " " + at(46).summary())
        assertTrue(at(47).state.startsWith("Long: waiting for confirmation"), at(47).state)
        val entries = evals.flatMap { (t, e) -> e.decisions.filterIsInstance<Decision.Enter>().map { t to it } }
        assertEquals(1, entries.size, evals.joinToString("\n") { "${Instant.ofEpochMilli(it.first)} ${it.second.state}" })
        val (time, enter) = entries.single()
        assertEquals(start + 49 * 15 * 60_000L, time, "entry signal on the close of the confirmation candle")
        assertEquals(Side.BUY, enter.side)
        assertTrue(enter.stopLoss < peak - 0.0001, "stop below the retest low")
        val close = peak + 0.0010
        assertEquals(close + 2 * (close - enter.stopLoss), enter.takeProfit!!, 1e-9)
        assertTrue(at(48).conditions.any { it.status == ConditionStatus.SATISFIED && it.label.contains("confirmation") })
    }

    @Test
    fun `short side mirrors the long side`() {
        val (path, _) = scenario()
        val mirrored = path.map { (o, h, l, c) -> doubleArrayOf(2.2 - o, 2.2 - l, 2.2 - h, 2.2 - c) }
        val evals = evaluateOver(BreakoutRetestStrategy, params, m1FromM15Path(start, mirrored))
        val entries = evals.flatMap { (_, e) -> e.decisions.filterIsInstance<Decision.Enter>() }
        assertEquals(1, entries.size)
        assertEquals(Side.SELL, entries.single().side)
        assertTrue(entries.single().stopLoss > entries.single().takeProfit!!)
    }

    @Test
    fun `no entry when the retest closes back through the zone`() {
        val (path, peak) = scenario()
        val broken = path.toMutableList()
        broken[47] = doubleArrayOf(peak + 0.0006, peak + 0.0007, peak - 0.0010, peak - 0.0008) // closes below zone
        val evals = evaluateOver(BreakoutRetestStrategy, params, m1FromM15Path(start, broken))
        assertTrue(evals.none { (_, e) -> e.decisions.any { it is Decision.Enter && it.side == Side.BUY } })
        assertTrue(evals.any { (_, e) -> e.conditions.any { it.status == ConditionStatus.INVALIDATED } })
    }

    @Test
    fun `ema crossover signals on the closed candle of the cross`() {
        // Falling then rising closes on H1.
        val closes = (0 until 60).map { if (it < 30) 1.2 - it * 0.001 else 1.17 + (it - 30) * 0.002 }
        val path = closes.flatMap { c -> List(4) { doubleArrayOf(c, c + 0.0002, c - 0.0002, c) } }
        val evals = evaluateOver(EmaCrossoverStrategy, mapOf("fast" to 3.0, "slow" to 8.0, "atr" to 3.0), m1FromM15Path(start, path))
        val buys = evals.filter { (_, e) -> e.decisions.any { it is Decision.Enter && it.side == Side.BUY } }
        assertEquals(1, buys.size)
        assertTrue(buys.single().second.conditions.first().status == ConditionStatus.SATISFIED)
    }
}

private operator fun DoubleArray.component4() = this[3]

class MarketStructureIndicatorTest {
    private fun c(i: Int, h: Double, l: Double, close: Double) = Candle(i * 60_000L, (h + l) / 2, h, l, close)

    @Test
    fun `labels swings and classifies BOS and CHoCH`() {
        // Highs: 2 (H) ... 3 (HH); lows 1 (L) ... 1.5 (HL); then a close above 3 (BOS up), then a close below 1.5 (CHoCH down).
        val bars = listOf(
            c(0, 1.6, 1.4, 1.5), c(1, 1.8, 1.5, 1.7), c(2, 2.0, 1.6, 1.8), c(3, 1.7, 1.2, 1.3), c(4, 1.5, 1.0, 1.2),
            c(5, 1.8, 1.3, 1.7), c(6, 2.5, 1.7, 2.4), c(7, 3.0, 2.3, 2.6), c(8, 2.6, 1.8, 2.0), c(9, 2.0, 1.5, 1.7),
            c(10, 2.4, 1.7, 2.3), c(11, 2.9, 2.2, 2.8), c(12, 3.4, 2.8, 3.3), c(13, 3.2, 2.0, 2.1), c(14, 2.2, 1.2, 1.3),
            c(15, 1.6, 1.1, 1.4),
        )
        val r = MarketStructureIndicator.compute(bars, mapOf("left" to 1.0, "right" to 1.0, "minTouches" to 5.0))
        val labels = r.annotations.map { "${it.index}:${it.text}" }
        assertTrue(labels.containsAll(listOf("2:H", "4:L", "7:HH", "9:HL")), labels.toString())
        val bos = r.annotations.filter { it.text == "BOS" }
        // Bar 6 closes at 2.4 above the first swing high (2.0); bar 12 closes above the 3.0 higher high.
        assertEquals(listOf(6 to 2.0, 12 to 3.0), bos.map { it.index to it.price })
        val choch = r.annotations.first { it.text == "CHoCH" }
        assertEquals(14, choch.index)     // first close below the 1.5 higher low after an up break
        assertEquals(1.5, choch.price)
        // Swing labels are only known after their confirmation bar.
        assertTrue(r.annotations.filter { it.text in setOf("H", "L", "HH", "HL", "LH", "LL") }.all { it.knownAt == it.index + 1 })
    }

    @Test
    fun `annotations known by a bar do not change when later candles change`() {
        val bars = dev.yveskalume.yvedge.core.randomWalk(600, seed = 9).map { it.bid }
        val full = MarketStructureIndicator.compute(bars, emptyMap())
        for (cut in listOf(100, 300, 599)) {
            val prefix = MarketStructureIndicator.compute(bars.take(cut + 1), emptyMap())
            assertEquals(full.annotations.filter { it.knownAt <= cut }, prefix.annotations, "cut $cut")
            assertEquals(full.segments.filter { it.priceTo == null && it.knownAt <= cut }, prefix.segments.filter { it.priceTo == null })
        }
    }
}
