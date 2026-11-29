package dev.yveskalume.yvedge.core.market

import dev.yveskalume.yvedge.core.BASE
import dev.yveskalume.yvedge.core.MIN
import dev.yveskalume.yvedge.core.bar
import dev.yveskalume.yvedge.core.randomWalk
import dev.yveskalume.yvedge.core.t
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AggregationTest {

    @Test
    fun `bucket alignment is UTC and weeks start on Sunday`() {
        val wed = Instant.parse("2024-01-10T13:47:00Z").toEpochMilli()
        assertEquals(Instant.parse("2024-01-10T13:45:00Z").toEpochMilli(), Timeframe.M15.bucketStart(wed))
        assertEquals(Instant.parse("2024-01-10T12:00:00Z").toEpochMilli(), Timeframe.H2.bucketStart(wed))
        assertEquals(Instant.parse("2024-01-10T12:00:00Z").toEpochMilli(), Timeframe.H4.bucketStart(wed))
        assertEquals(Instant.parse("2024-01-10T00:00:00Z").toEpochMilli(), Timeframe.D1.bucketStart(wed))
        assertEquals(Instant.parse("2024-01-07T00:00:00Z").toEpochMilli(), Timeframe.W1.bucketStart(wed))
        val sundayOpen = Instant.parse("2024-01-14T22:00:00Z").toEpochMilli()
        assertEquals(Instant.parse("2024-01-14T00:00:00Z").toEpochMilli(), Timeframe.W1.bucketStart(sundayOpen))
    }

    @Test
    fun `aggregates OHLC and volume from M1`() {
        val m1 = listOf(
            bar(0, 1.0, 1.5, 0.9, 1.2, spread = 0.1),
            bar(1, 1.2, 1.3, 0.8, 1.1, spread = 0.1),
            bar(2, 1.1, 1.6, 1.0, 1.4, spread = 0.1),
            bar(3, 1.4, 1.4, 1.3, 1.35, spread = 0.1),
            bar(4, 1.35, 1.36, 1.2, 1.25, spread = 0.1),
            bar(5, 1.25, 1.3, 1.2, 1.28, spread = 0.1),
        )
        val m5 = aggregate(m1, Timeframe.M5)
        assertEquals(2, m5.size)
        val first = m5[0]
        assertEquals(BASE, first.time)
        assertEquals(1.0, first.bid.open)
        assertEquals(1.6, first.bid.high)
        assertEquals(0.8, first.bid.low)
        assertEquals(1.25, first.bid.close)
        assertEquals(5.0, first.bid.volume)
        assertEquals(1.7, first.ask!!.high, 1e-12)
        assertTrue(first.complete)
        assertFalse(m5[1].complete, "the second M5 bar only has one minute of data")
    }

    @Test
    fun `ask is dropped when any minute in the bucket lacks it`() {
        val m1 = listOf(bar(0, 1.0, 1.0, 1.0, 1.0, spread = 0.1), bar(1, 1.0, 1.0, 1.0, 1.0, spread = null))
        assertNull(aggregate(m1, Timeframe.M5)[0].ask)
    }

    @Test
    fun `H1 candle is not complete until the hour has ended`() {
        // 45 minutes revealed: M15 x3 complete, H1 forming.
        val m1 = randomWalk(60)
        val revealed = m1.take(45)
        val asOf = t(45)
        val h1 = aggregate(revealed, Timeframe.H1, asOf)
        assertEquals(1, h1.size)
        assertFalse(h1[0].complete)
        // The forming candle only uses revealed data.
        assertEquals(revealed.last().bid.close, h1[0].bid.close)
        assertEquals(revealed.maxOf { it.bid.high }, h1[0].bid.high)
        val m15 = aggregate(revealed, Timeframe.M15, asOf)
        assertTrue(m15.all { it.complete })

        val full = aggregate(m1, Timeframe.H1, t(60))
        assertTrue(full[0].complete)
    }

    @Test
    fun `aggregating a prefix never changes completed bars`() {
        val m1 = randomWalk(600, seed = 7)
        for (tf in Timeframe.entries) {
            val full = aggregate(m1, tf)
            for (cut in listOf(37, 120, 333, 599)) {
                val prefix = aggregate(m1.take(cut), tf, asOf = m1[cut - 1].time + MIN)
                prefix.filter { it.complete }.forEachIndexed { i, b -> assertEquals(full[i], b, "$tf cut=$cut index=$i") }
            }
        }
    }
}
