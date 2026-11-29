package dev.yveskalume.yvedge.core.paper

import dev.yveskalume.yvedge.core.MIN
import dev.yveskalume.yvedge.core.bar
import dev.yveskalume.yvedge.core.bd
import dev.yveskalume.yvedge.core.execution.ExecutionConfig
import dev.yveskalume.yvedge.core.execution.ExitReason
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.core.execution.OrderType
import dev.yveskalume.yvedge.core.execution.RiskLimits
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.flat
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.randomWalk
import dev.yveskalume.yvedge.core.strategy.Decision
import dev.yveskalume.yvedge.core.t
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** All prices are SYNTHETIC test data chosen so expected fills can be checked by hand. */
class PaperAccountTest {
    private val eur = Instrument.EURUSD
    private val noLimits = RiskLimits(maxRiskPerTradePercent = null, maxDailyLossPercent = null, maxOpenPositions = null)
    private val config = PaperConfig("EURUSD", ExecutionConfig(commissionPerLotPerSide = bd("3.50")), noLimits)

    private fun account(startedAt: Long = t(0) + 10_000) = PaperAccount(eur, config, startedAt)

    /** Gives [command] at feed time [now], as the server does. */
    private fun PaperAccount.give(now: Long, command: PaperCommand) = enqueue(PaperAction(nextSeq(), now, effectiveTime(now), command))

    /** A strategy decision taken on the close of the last processed bar. */
    private fun PaperAccount.decide(d: Decision) = enqueue(PaperAction(nextSeq(), broker.time, broker.time, PaperCommand.Strategy(d, "test-strategy", "test rule")))

    private fun buy(lots: String = "1.00", sl: String? = null, tp: String? = null, type: OrderType = OrderType.MARKET, price: String? = null) =
        PaperCommand.Submit(OrderRequest(Side.BUY, type, bd(lots), price?.let(::bd), sl?.let(::bd), tp?.let(::bd), source = "paper"))

    @Test
    fun `the account starts with the first full minute after it was created`() {
        val a = account(startedAt = t(0) + 10_000)
        assertEquals(t(1), a.firstBarTime)
        assertFalse(a.onBar(flat(0, 1.1)), "the minute in progress at creation is not taken")
        assertTrue(a.onBar(flat(1, 1.1)))
        assertFalse(a.onBar(flat(1, 1.1)), "duplicates are ignored")
        assertEquals(1, a.barsProcessed)
    }

    @Test
    fun `a market order given mid-minute fills at the open of the first bar after the next minute boundary`() {
        val a = account()
        a.onBar(flat(1, 1.1000, spread = 0.0001))
        // Given at 00:02:30 while the 00:02 bar is forming: its open (1.1010) was already visible.
        a.give(t(2) + 30_000, buy())
        assertEquals(t(3), a.queued.single().at)
        a.onBar(bar(2, 1.1010, 1.1012, 1.1008, 1.1011, spread = 0.0001))
        assertTrue(a.broker.positions.isEmpty(), "never filled at the open of the minute in which it was given")
        assertEquals(1, a.queued.size)

        a.onBar(bar(3, 1.1020, 1.1025, 1.1015, 1.1022, spread = 0.0001))
        val p = a.broker.positions.single()
        assertEquals(bd("1.10210"), p.entryPrice, "ask open of the 00:03 bar")
        assertEquals(t(3), p.entryTime)
        val r = a.results.single()
        assertTrue(r.ok)
        assertEquals(t(3), r.appliedAt)
        assertTrue(a.queued.isEmpty())
    }

    @Test
    fun `a changed stop is not tested against prices from before the change`() {
        val a = account()
        a.onBar(flat(1, 1.1000, spread = 0.0001))
        a.give(t(1) + 61_000, buy(lots = "0.10"))           // at 00:02:01 -> applies before the 00:03 bar
        a.onBar(flat(2, 1.1000, spread = 0.0001))
        a.onBar(flat(3, 1.1000, spread = 0.0001))           // filled at 1.10010
        val id = a.broker.positions.single().id
        a.give(t(4) + 20_000, PaperCommand.Modify(id, bd("1.09950"), null))
        // The 00:04 bar dips to 1.0990 but the stop was set during it: not stopped out.
        a.onBar(bar(4, 1.1000, 1.1002, 1.0990, 1.1000, spread = 0.0001))
        assertNull(a.broker.positions.single().stopLoss)
        a.onBar(flat(5, 1.1000, spread = 0.0001))
        assertEquals(bd("1.09950"), a.broker.positions.single().stopLoss)
        a.onBar(bar(6, 1.1000, 1.1001, 1.0990, 1.0992, spread = 0.0001))
        assertEquals(ExitReason.STOP_LOSS, a.broker.trades.single().exitReason)
        assertEquals(bd("1.09950"), a.broker.trades.single().exitPrice)
    }

    @Test
    fun `a strategy decision is sized from equity and fills at the next M1 open`() {
        val a = account()
        a.onBar(flat(1, 1.1000, spread = 0.0001))
        // Ask 1.10010, stop 1.09810: 20 pips = 200 USD per lot + 7 USD round-trip commission.
        // 0.5% of 10 000 = 50 USD -> 50 / 207 = 0.2415 -> rounded DOWN to 0.24 lots.
        a.decide(Decision.Enter(Side.BUY, 1.0981, 1.1041))
        a.onBar(bar(2, 1.1003, 1.1004, 1.1000, 1.1002, spread = 0.0001))
        val p = a.broker.positions.single()
        assertEquals(bd("0.24"), p.lots)
        assertEquals(bd("1.10040"), p.entryPrice, "ask open of the next bar")
        assertEquals("test-strategy", p.source)
        assertTrue(a.results.single().message.startsWith("Strategy entry"))

        a.decide(Decision.Exit(null, "test exit"))
        a.onBar(flat(3, 1.1010, spread = 0.0001))
        val tr = a.broker.trades.single()
        assertEquals(ExitReason.STRATEGY, tr.exitReason)
        assertEquals(bd("1.10100"), tr.exitPrice)
    }

    @Test
    fun `stop cancels orders, closes positions at the next open and then ignores bars`() {
        val a = account()
        a.onBar(flat(1, 1.1000, spread = 0.0001))
        a.give(t(2) + 1_000, buy(lots = "0.10"))
        a.give(t(2) + 2_000, buy(lots = "0.10", type = OrderType.LIMIT, price = "1.09000"))
        a.onBar(flat(2, 1.1000, spread = 0.0001))
        a.onBar(flat(3, 1.1000, spread = 0.0001))
        assertEquals(1, a.broker.positions.size)
        assertEquals(1, a.broker.pendingOrders.size)
        a.give(t(4) + 5_000, PaperCommand.Stop())
        assertTrue(a.stopRequested)
        a.onBar(flat(4, 1.1000, spread = 0.0001))
        assertEquals(PaperStatus.ACTIVE, a.status)
        a.onBar(flat(5, 1.1020, spread = 0.0001))
        assertEquals(PaperStatus.STOPPED, a.status)
        assertTrue(a.broker.positions.isEmpty() && a.broker.pendingOrders.isEmpty())
        assertEquals(bd("1.10200"), a.broker.trades.single().exitPrice, "closed at the open of the bar after the stop")
        assertFalse(a.onBar(flat(6, 1.2)))
    }

    @Test
    fun `missing market minutes are reported as gaps, closed hours are not`() {
        val a = account()
        a.onBar(flat(1, 1.1))
        a.onBar(flat(5, 1.1))                 // 00:02-00:04 missing on a Monday
        assertEquals(listOf(PaperGap(t(2), t(5), 3)), a.gaps)
        // Friday 2024-01-12 21:58 UTC (16:58 New York) to Sunday 22:01 UTC: only Friday 21:59 and Sunday 22:00
        // (17:00 New York, the reopen) were market minutes; the weekend in between is not a gap.
        val fri = t(4 * 1440 + 21 * 60 + 58)
        val b = PaperAccount(eur, config, fri - 30_000)
        b.onBar(MarketBar(Candle(fri, 1.1, 1.1, 1.1, 1.1)))
        b.onBar(MarketBar(Candle(t(6 * 1440 + 22 * 60 + 1), 1.1, 1.1, 1.1, 1.1)))
        assertEquals(2, b.gaps.single().marketMinutes)
    }

    @Test
    fun `actions cannot act on bars that were already processed`() {
        val a = account()
        a.onBar(flat(1, 1.1))
        a.onBar(flat(2, 1.1))
        assertFailsWith<IllegalArgumentException> { a.enqueue(PaperAction(a.nextSeq(), t(2), t(2), buy())) }
        assertFailsWith<IllegalArgumentException> { a.enqueue(PaperAction(a.nextSeq() + 1, t(3), t(3), buy())) }
        assertEquals(t(3), a.effectiveTime(t(2) + 59_999))
    }

    @Test
    fun `positions at a past time are rebuilt from trades for strategy warm-up`() {
        val a = account()
        a.onBar(flat(1, 1.1000, spread = 0.0001))
        a.decide(Decision.Enter(Side.BUY, 1.0981, null))
        (2..5).forEach { a.onBar(flat(it, 1.1000, spread = 0.0001)) } // filled at the 00:02 open
        a.decide(Decision.Exit(null, "done"))
        a.onBar(flat(6, 1.1000, spread = 0.0001))                    // closed at the 00:06 open
        assertTrue(a.positionsAt(t(2), "test-strategy").isEmpty(), "not yet filled when the 00:02 decision was taken")
        assertEquals(1, a.positionsAt(t(3), "test-strategy").size)
        assertEquals(1, a.positionsAt(t(6), "test-strategy").size, "the close was only queued at 00:06")
        assertTrue(a.positionsAt(t(7), "test-strategy").isEmpty())
        assertTrue(a.positionsAt(t(4), "other").isEmpty())
    }

    /** A mixed script of manual commands and strategy decisions over synthetic random-walk bars. */
    private fun scripted(bars: List<MarketBar>): PaperAccount {
        val a = PaperAccount(eur, config, bars.first().time - 30_000)
        for ((i, b) in bars.withIndex()) {
            a.onBar(b)
            val now = b.time + MIN + 15_000 // 15 s into the next minute
            when (i % 40) {
                3 -> a.give(now, buy(lots = "0.30", sl = "1.09000", tp = "1.12000"))
                9 -> a.decide(Decision.Enter(Side.SELL, b.bid.close + 0.0015, b.bid.close - 0.0030))
                15 -> a.broker.positions.firstOrNull()?.let { a.give(now, PaperCommand.Modify(it.id, bd("1.09500"), null)) }
                21 -> a.give(now, buy(lots = "0.10", type = OrderType.LIMIT, price = "%.5f".format(b.bid.close - 0.0003)))
                27 -> a.broker.positions.firstOrNull()?.let { a.give(now, PaperCommand.Close(it.id, bd("0.10"))) }
                33 -> a.broker.pendingOrders.firstOrNull()?.let { a.give(now, PaperCommand.Cancel(it.id)) }
                37 -> a.decide(Decision.Exit(null, "scripted exit"))
            }
        }
        return a
    }

    @Test
    fun `rebuilding from the stored bars and actions gives the same account`() {
        val bars = randomWalk(600, seed = 11, startMinute = 1)
        val live = scripted(bars)
        assertTrue(live.broker.trades.size >= 5, "the script should trade")
        val rebuilt = PaperAccount.rebuild(eur, config, live.startedAt, bars, live.actions)
        assertEquals(live.broker.trades, rebuilt.broker.trades)
        assertEquals(live.broker.positions, rebuilt.broker.positions)
        assertEquals(live.broker.pendingOrders, rebuilt.broker.pendingOrders)
        assertEquals(live.broker.balance, rebuilt.broker.balance)
        assertEquals(live.results, rebuilt.results)
        assertEquals(live.equity, rebuilt.equity)
        assertEquals(live.metrics(), rebuilt.metrics())
    }

    @Test
    fun `changing later bars does not change earlier fills or results`() {
        val bars = randomWalk(600, seed = 5, startMinute = 1)
        val original = scripted(bars)
        val cut = bars[300].time
        val mutated = bars.map { if (it.time >= cut) bar(((it.time - t(0)) / MIN).toInt(), 1.2, 1.25, 1.15, 1.2, spread = 0.0001) else it }
        val changed = PaperAccount.rebuild(eur, config, original.startedAt, mutated, original.actions.filter { it.at <= cut })
        assertEquals(original.broker.trades.filter { it.exitTime < cut }, changed.broker.trades.filter { it.exitTime < cut })
        assertEquals(original.results.filter { it.appliedAt < cut }, changed.results.filter { it.appliedAt < cut })
    }
}
