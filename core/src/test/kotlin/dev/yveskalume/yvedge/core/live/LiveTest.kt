package dev.yveskalume.yvedge.core.live

import dev.yveskalume.yvedge.core.bd
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.risk.PositionSizer
import dev.yveskalume.yvedge.core.risk.SizingRequest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveTest {
    private val t0 = Instant.parse("2024-01-09T10:00:00Z").toEpochMilli()
    private fun q(sec: Int, bid: Double, spread: Double = 0.00002) = Quote("EURUSD", t0 + sec * 1000L, bid, bid + spread)

    @Test
    fun `builds bid and ask M1 bars from quotes`() {
        val b = LiveBarBuilder("EURUSD")
        assertNull(b.onQuote(q(1, 1.1000)))
        assertNull(b.onQuote(q(20, 1.1005)))
        assertNull(b.onQuote(q(40, 1.0998)))
        assertNull(b.onQuote(q(59, 1.1002)))
        val bar = b.onQuote(q(61, 1.1010))!!
        assertEquals(t0, bar.time)
        assertEquals(listOf(1.1000, 1.1005, 1.0998, 1.1002), listOf(bar.bid.open, bar.bid.high, bar.bid.low, bar.bid.close))
        assertEquals(1.10052, bar.ask!!.high, 1e-12)
        assertEquals(4.0, bar.bid.volume)
        assertTrue(bar.complete)
        assertEquals(t0 + 60_000, b.forming()!!.time)
        assertFalse(b.forming()!!.complete)
    }

    @Test
    fun `flushes a quiet minute and drops late quotes`() {
        val b = LiveBarBuilder("EURUSD")
        b.onQuote(q(5, 1.1))
        assertNull(b.flush(t0 + 59_999))
        val bar = b.flush(t0 + 60_000)!!
        assertEquals(t0, bar.time)
        assertNull(b.onQuote(q(30, 1.2)), "a quote for an already emitted minute is late")
        assertEquals(1, b.droppedLateQuotes)
        assertNull(b.onQuote(q(65, 1.3)))
        assertNull(b.onQuote(q(50, 1.4)))
        assertEquals(2, b.droppedLateQuotes)
    }

    @Test
    fun `trading calendar follows New York time including DST`() {
        val eur = Instrument.EURUSD
        // Winter: Friday 17:00 New York = 22:00 UTC.
        assertTrue(TradingCalendar.isOpen(eur, Instant.parse("2024-01-12T21:59:00Z").toEpochMilli()))
        assertFalse(TradingCalendar.isOpen(eur, Instant.parse("2024-01-12T22:00:00Z").toEpochMilli()))
        assertFalse(TradingCalendar.isOpen(eur, Instant.parse("2024-01-14T21:59:00Z").toEpochMilli()))
        assertTrue(TradingCalendar.isOpen(eur, Instant.parse("2024-01-14T22:00:00Z").toEpochMilli()))
        // Summer: Friday 17:00 New York = 21:00 UTC.
        assertFalse(TradingCalendar.isOpen(eur, Instant.parse("2024-07-12T21:00:00Z").toEpochMilli()))
        // Gold daily break 17:00-18:00 New York (Tuesday 22:30 UTC in winter).
        assertFalse(TradingCalendar.isOpen(Instrument.XAUUSD, Instant.parse("2024-01-09T22:30:00Z").toEpochMilli()))
        assertTrue(TradingCalendar.isOpen(eur, Instant.parse("2024-01-09T22:30:00Z").toEpochMilli()))
    }

    private fun setup(now: Long) = TradeSetup(
        id = "s1", symbol = "EURUSD", side = Side.BUY, strategyKey = "k", strategyName = "Test", detectedAt = now,
        bidAtDetection = 1.10000, askAtDetection = 1.10002, proposedEntry = 1.10002, stopLoss = 1.09802, takeProfit = 1.10402,
        sizing = PositionSizer.size(SizingRequest("EURUSD", equity = bd("10000"), riskPercent = bd("0.5"), side = Side.BUY, entry = bd("1.10002"), stopLoss = bd("1.09802")), Instrument.EURUSD),
        spreadAtDetection = 0.00002, typicalSpread = 0.00002, expiresAt = now + 30 * 60_000, invalidationConditions = emptyList(),
        conditions = emptyList(), warnings = emptyList(), status = SetupStatus.CONFIRMED, statusChangedAt = now,
    )

    private fun check(now: Long, quote: Quote?, open: Boolean = true) = MarketCheck(now, quote, 10_000, open, 0.00002, 3.0, null, 0.5, false)

    @Test
    fun `safety rules block stale, wide, closed and moved markets`() {
        val s = setup(t0)
        assertEquals(emptyList(), SetupRules.blockers(s, check(t0 + 1000, q(0, 1.10001))))
        assertTrue(SetupRules.blockers(s, check(t0 + 60_000, q(0, 1.10001))).single().startsWith("Market data is stale"))
        assertTrue(SetupRules.blockers(s, check(t0 + 1000, q(0, 1.10001, spread = 0.0001))).single().startsWith("Spread"))
        assertEquals("Market is closed", SetupRules.blockers(s, check(t0 + 1000, q(0, 1.10001), open = false)).single())
        assertTrue(SetupRules.blockers(s, check(t0 + 1000, q(0, 1.10120))).single().contains("above the proposed entry"))
        assertEquals("Signal expired", SetupRules.blockers(s, check(t0 + 31 * 60_000, Quote("EURUSD", t0 + 31 * 60_000, 1.10001, 1.10003))).single())
        assertEquals("No live price", SetupRules.blockers(s, check(t0, null)).single())
    }

    @Test
    fun `setups expire or are invalidated by price, and stay final`() {
        val s = setup(t0)
        assertEquals(SetupStatus.CONFIRMED, SetupRules.update(s, check(t0 + 1000, q(0, 1.10001, spread = 0.001))).status, "a wide spread blocks entry but does not kill the setup")
        val stopped = SetupRules.update(s, check(t0 + 1000, q(0, 1.09800)))
        assertEquals(SetupStatus.INVALIDATED, stopped.status)
        assertTrue(stopped.statusReason.contains("stop loss"))
        val expired = SetupRules.update(s, check(t0 + 31 * 60_000, null))
        assertEquals(SetupStatus.EXPIRED, expired.status)
        assertEquals(expired, SetupRules.update(expired, check(t0 + 40 * 60_000, q(0, 1.09))))
    }

    @Test
    fun `news blackout blocks and invalidates setups, an unevaluated filter only per policy`() {
        val s = setup(t0)
        val event = dev.yveskalume.yvedge.core.calendar.EconomicEvent(t0 + 10 * 60_000, "USD", "SYNTHETIC release",
            dev.yveskalume.yvedge.core.calendar.Impact.HIGH, dev.yveskalume.yvedge.core.calendar.EventCategory.OTHER)
        val blocked = dev.yveskalume.yvedge.core.calendar.NewsCheck(dev.yveskalume.yvedge.core.calendar.NewsStatus.BLOCKED, "USD SYNTHETIC release at 10:10", event)
        val unknown = dev.yveskalume.yvedge.core.calendar.NewsCheck(dev.yveskalume.yvedge.core.calendar.NewsStatus.NOT_EVALUATED, "no calendar data")
        val base = check(t0 + 1000, q(0, 1.10001))
        assertEquals("News blackout: USD SYNTHETIC release at 10:10", SetupRules.blockers(s, base.copy(news = blocked)).single())
        val inv = SetupRules.update(s, base.copy(news = blocked))
        assertEquals(SetupStatus.INVALIDATED, inv.status)
        assertTrue(inv.statusReason.startsWith("News blackout"))
        assertEquals(emptyList(), SetupRules.blockers(s, base.copy(news = unknown)))
        assertTrue(SetupRules.blockers(s, base.copy(news = unknown, newsUnavailableBlocks = true)).single().startsWith("News filter could not be evaluated"))
        assertEquals(SetupStatus.CONFIRMED, SetupRules.update(s, base.copy(news = unknown, newsUnavailableBlocks = true)).status)
    }

    @Test
    fun `manual trades become journal trades with exact P&L and R`() {
        val r = LiveTradeRecord("t1", "s1", "EURUSD", Side.BUY, bd("0.25"), bd("1.10010"), t0, bd("1.09810"), bd("1.10410"),
            exitPrice = bd("1.10410"), exitTime = t0 + 3_600_000, commission = bd("1.75"), swap = bd("-0.40"))
        val trade = LiveTrades.toTrade(r, Instrument.EURUSD, "USD", 7)
        assertEquals(bd("100.00"), trade.grossPnl)       // 0.004 x 25 000
        assertEquals(bd("97.85"), trade.netPnl)          // - 1.75 - 0.40
        assertEquals(bd("51.75"), trade.riskAmount)      // 0.002 x 25 000 + 1.75
        assertEquals(bd("1.89"), trade.rMultiple)
        assertEquals("live-manual", trade.source)
    }
}
