package dev.yveskalume.yvedge.core.market

import dev.yveskalume.yvedge.core.bar
import dev.yveskalume.yvedge.core.bd
import dev.yveskalume.yvedge.core.flat
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DataValidationTest {

    @Test
    fun `detects inconsistent OHLC duplicates and disorder`() {
        val bars = listOf(
            flat(0, 1.1),
            bar(1, 1.1, 1.05, 1.0, 1.08), // high below open
            flat(1, 1.1),                 // duplicate
            flat(0, 1.1),                 // out of order
        )
        val r = DataValidator.validate(bars)
        assertTrue(r.hasErrors)
        val messages = r.issues.map { it.message }
        assertTrue(messages.any { it.startsWith("Inconsistent bid OHLC") })
        assertTrue(messages.contains("Duplicate bar"))
        assertTrue(messages.contains("Bar out of chronological order"))
    }

    @Test
    fun `classifies weekend closure separately from missing data`() {
        val fri = Instant.parse("2024-01-12T21:59:00Z").toEpochMilli()
        val sun = Instant.parse("2024-01-14T22:00:00Z").toEpochMilli()
        val tue1 = Instant.parse("2024-01-14T22:01:00Z").toEpochMilli()
        val tue2 = Instant.parse("2024-01-14T22:31:00Z").toEpochMilli()
        val mk = { time: Long -> MarketBar(Candle(time, 1.0, 1.0, 1.0, 1.0)) }
        val r = DataValidator.validate(listOf(mk(fri), mk(sun), mk(tue1), mk(tue2)))
        assertEquals(2, r.gaps.size)
        assertTrue(r.gaps[0].expectedClosure)
        assertFalse(r.gaps[1].expectedClosure)
        assertEquals(29, r.gaps[1].missingMinutes)
    }

    @Test
    fun `deduplicate keeps first occurrence and sorts`() {
        val (out, removed) = deduplicate(listOf(flat(2, 1.2), flat(1, 1.1), flat(2, 9.9)))
        assertEquals(1, removed)
        assertEquals(listOf(1.1, 1.2), out.map { it.bid.close })
    }

    @Test
    fun `instrument rounding and quantities`() {
        val eur = Instrument.EURUSD
        assertEquals(bd("1.10001"), eur.roundPrice(1.100014))
        assertEquals(bd("1.10002"), eur.roundPrice(1.100015)) // half-even on the tick grid
        val xau = Instrument.XAUUSD
        assertEquals(bd("2034.560"), xau.roundPrice(2034.5601))
        assertEquals(bd("0.12"), eur.floorQuantity(bd("0.1299")))
        assertTrue(eur.isValidQuantity(bd("0.05")))
        assertFalse(eur.isValidQuantity(bd("0.005")))
        assertFalse(eur.isValidQuantity(bd("0.015")))
        assertEquals(bd("12.50"), eur.pips(bd("0.00125")))
        assertEquals(bd("150.00"), xau.pips(bd("1.5")))
    }
}
