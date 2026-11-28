package dev.yveskalume.yvedge.core.execution

import dev.yveskalume.yvedge.core.bar
import dev.yveskalume.yvedge.core.bd
import dev.yveskalume.yvedge.core.flat
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.t
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SimulatedBrokerTest {
    private val eur = Instrument.EURUSD
    private val noLimits = RiskLimits(maxRiskPerTradePercent = null, maxDailyLossPercent = null, maxOpenPositions = null)

    private fun broker(
        config: ExecutionConfig = ExecutionConfig(commissionPerLotPerSide = bd("3.5")),
        limits: RiskLimits = noLimits,
        instrument: Instrument = eur,
    ) = SimulatedBroker(instrument, config, limits)

    private fun SimulatedBroker.buy(lots: String = "1.00", sl: String? = null, tp: String? = null, type: OrderType = OrderType.MARKET, price: String? = null) =
        submit(OrderRequest(Side.BUY, type, bd(lots), price?.let(::bd), sl?.let(::bd), tp?.let(::bd)))

    private fun SimulatedBroker.sell(lots: String = "1.00", sl: String? = null, tp: String? = null, type: OrderType = OrderType.MARKET, price: String? = null) =
        submit(OrderRequest(Side.SELL, type, bd(lots), price?.let(::bd), sl?.let(::bd), tp?.let(::bd)))

    @Test
    fun `market buy fills at the next bar open ask and take profit books net P&L`() {
        val b = broker()
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        assertIs<SubmitResult.Accepted>(b.buy(sl = "1.09800", tp = "1.10400"))
        assertTrue(b.positions.isEmpty(), "nothing fills before the next bar")

        b.onBar(bar(1, 1.1002, 1.1010, 1.0995, 1.1005, spread = 0.0001))
        val pos = b.positions.single()
        assertEquals(bd("1.10030"), pos.entryPrice)
        assertEquals(t(1), pos.entryTime)
        assertEquals(AskSource.DATA, pos.askSource)

        b.onBar(bar(2, 1.1005, 1.1045, 1.1000, 1.1030, spread = 0.0001))
        val trade = b.trades.single()
        assertEquals(ExitReason.TAKE_PROFIT, trade.exitReason)
        assertEquals(bd("1.10400"), trade.exitPrice)
        assertEquals(bd("370.00"), trade.grossPnl)
        assertEquals(bd("7.00"), trade.commission)
        assertEquals(bd("363.00"), trade.netPnl)
        assertEquals(bd("237.00"), trade.riskAmount) // 230 at the stop + 7 commission
        assertEquals(bd("1.53"), trade.rMultiple)
        assertFalse(trade.ambiguous)
        assertEquals(bd("10363.00"), b.balance)
        assertEquals(bd("10363.00"), b.snapshot().equity)
    }

    @Test
    fun `a stop hit exactly gives minus one R`() {
        val b = broker()
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        b.buy(sl = "1.09800")
        b.onBar(flat(1, 1.1000, spread = 0.0001)) // fills at 1.10010
        b.onBar(bar(2, 1.0995, 1.0996, 1.0975, 1.0990, spread = 0.0001))
        val trade = b.trades.single()
        assertEquals(ExitReason.STOP_LOSS, trade.exitReason)
        assertEquals(bd("1.09800"), trade.exitPrice)
        assertEquals(bd("-1.00"), trade.rMultiple)
    }

    @Test
    fun `stop loss gapped through fills at the open, worse than requested`() {
        val b = broker()
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        b.buy(sl = "1.09800")
        b.onBar(flat(1, 1.1000, spread = 0.0001))
        b.onBar(bar(2, 1.0970, 1.0975, 1.0960, 1.0965, spread = 0.0001))
        val trade = b.trades.single()
        assertEquals(bd("1.09700"), trade.exitPrice)
        assertTrue(trade.gapped)
        assertTrue(trade.rMultiple!! < bd("-1"))
    }

    @Test
    fun `stop and target inside one bar is ambiguous and conservative by default`() {
        for ((policy, expected) in listOf(AmbiguityPolicy.STOP_LOSS_FIRST to ExitReason.STOP_LOSS, AmbiguityPolicy.TAKE_PROFIT_FIRST to ExitReason.TAKE_PROFIT)) {
            val b = broker(ExecutionConfig(commissionPerLotPerSide = bd("0"), ambiguityPolicy = policy))
            b.onBar(flat(0, 1.1000, spread = 0.0001))
            b.buy(sl = "1.09800", tp = "1.10200")
            b.onBar(flat(1, 1.1000, spread = 0.0001))
            b.onBar(bar(2, 1.1000, 1.1030, 1.0970, 1.1000, spread = 0.0001))
            val trade = b.trades.single()
            assertEquals(expected, trade.exitReason)
            assertTrue(trade.ambiguous)
        }
    }

    @Test
    fun `short positions exit on the ask`() {
        val b = broker(ExecutionConfig(commissionPerLotPerSide = bd("0")))
        b.onBar(flat(0, 1.1000, spread = 0.0002))
        b.sell(sl = "1.10300", tp = "1.09600")
        b.onBar(flat(1, 1.1000, spread = 0.0002))
        assertEquals(bd("1.10000"), b.positions.single().entryPrice)
        b.onBar(bar(2, 1.0990, 1.0990, 1.0959, 1.0970, spread = 0.0002)) // ask low 1.0961: not yet
        assertTrue(b.trades.isEmpty())
        b.onBar(bar(3, 1.0970, 1.0970, 1.0957, 1.0960, spread = 0.0002)) // ask low 1.0959
        val trade = b.trades.single()
        assertEquals(bd("1.09600"), trade.exitPrice)
        assertEquals(bd("400.00"), trade.netPnl)
    }

    @Test
    fun `without ask data the configured spread is used and recorded`() {
        val b = broker(ExecutionConfig(commissionPerLotPerSide = bd("0"), fallbackSpread = bd("0.00015")))
        b.onBar(flat(0, 1.1000))
        b.buy()
        b.onBar(flat(1, 1.1000))
        val pos = b.positions.single()
        assertEquals(bd("1.10015"), pos.entryPrice)
        assertEquals(AskSource.MODELED_SPREAD, pos.askSource)
        assertEquals(bd("-15.00"), b.snapshot().unrealizedPnl)
    }

    @Test
    fun `slippage is adverse on market entries and stop exits`() {
        val b = broker(ExecutionConfig(commissionPerLotPerSide = bd("0"), slippage = bd("0.00002")))
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        b.buy(sl = "1.09900")
        b.onBar(flat(1, 1.1000, spread = 0.0001))
        assertEquals(bd("1.10012"), b.positions.single().entryPrice)
        b.onBar(bar(2, 1.0995, 1.0995, 1.0980, 1.0990, spread = 0.0001))
        assertEquals(bd("1.09898"), b.trades.single().exitPrice)
    }

    @Test
    fun `buy limit fills intrabar and a reachable stop in the same bar is assumed hit`() {
        val b = broker(ExecutionConfig(commissionPerLotPerSide = bd("0")))
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        b.buy(type = OrderType.LIMIT, price = "1.09900", sl = "1.09850", tp = "1.10100")
        b.onBar(bar(1, 1.1000, 1.1005, 1.0983, 1.0995, spread = 0.0001))
        val trade = b.trades.single()
        assertEquals(bd("1.09900"), trade.entryPrice)
        assertEquals(ExitReason.STOP_LOSS, trade.exitReason)
        assertTrue(trade.ambiguous)
    }

    @Test
    fun `take profit is never taken in the bar of an intrabar fill`() {
        val b = broker(ExecutionConfig(commissionPerLotPerSide = bd("0")))
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        b.buy(type = OrderType.LIMIT, price = "1.09900", sl = "1.09500", tp = "1.10050")
        b.onBar(bar(1, 1.1000, 1.1010, 1.0985, 1.0995, spread = 0.0001))
        assertTrue(b.trades.isEmpty())
        assertEquals(1, b.positions.size)
        b.onBar(bar(2, 1.0995, 1.1010, 1.0990, 1.1000, spread = 0.0001))
        assertEquals(ExitReason.TAKE_PROFIT, b.trades.single().exitReason)
    }

    @Test
    fun `buy stop gapped through fills at the open`() {
        val b = broker(ExecutionConfig(commissionPerLotPerSide = bd("0")))
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        b.buy(type = OrderType.STOP, price = "1.10100")
        b.onBar(bar(1, 1.1019, 1.1025, 1.1015, 1.1020, spread = 0.0001))
        assertEquals(bd("1.10200"), b.positions.single().entryPrice)
    }

    @Test
    fun `pending orders expire`() {
        val b = broker()
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        b.submit(OrderRequest(Side.BUY, OrderType.LIMIT, bd("1"), bd("1.09000"), expiresAt = t(2)))
        b.onBar(flat(1, 1.1000, spread = 0.0001))
        assertEquals(1, b.pendingOrders.size)
        b.onBar(flat(2, 1.1000, spread = 0.0001))
        assertTrue(b.pendingOrders.isEmpty())
        assertTrue(b.events.any { it.type == EventType.ORDER_EXPIRED })
    }

    @Test
    fun `rejects invalid quantities and wrong-side protective levels`() {
        val b = broker()
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        val tooSmall = assertIs<SubmitResult.Rejected>(b.buy(lots = "0.005"))
        assertTrue(tooSmall.reasons.single().contains("below the minimum"))
        val offStep = assertIs<SubmitResult.Rejected>(b.buy(lots = "0.015"))
        assertTrue(offStep.reasons.single().contains("not a multiple"))
        val wrongSl = assertIs<SubmitResult.Rejected>(b.buy(sl = "1.10500"))
        assertTrue(wrongSl.reasons.single().contains("must be below"))
        assertIs<SubmitResult.Rejected>(b.buy(type = OrderType.LIMIT, price = "1.10500"))
    }

    @Test
    fun `rejects orders that need more margin than is free`() {
        val b = broker()
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        val r = assertIs<SubmitResult.Rejected>(b.buy(lots = "5.00"))
        assertTrue(r.reasons.single().startsWith("Insufficient free margin"))
    }

    @Test
    fun `enforces risk per trade and daily loss limits`() {
        val b = broker(limits = RiskLimits(maxRiskPerTradePercent = bd("2"), maxDailyLossPercent = bd("1")))
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        val tooRisky = assertIs<SubmitResult.Rejected>(b.buy(lots = "1.00", sl = "1.09500"))
        assertTrue(tooRisky.reasons.single().contains("exceeds the maximum 2%"))

        assertIs<SubmitResult.Accepted>(b.buy(lots = "1.00", sl = "1.09850"))
        b.onBar(flat(1, 1.1000, spread = 0.0001))
        b.onBar(bar(2, 1.0990, 1.0990, 1.0980, 1.0985, spread = 0.0001)) // stopped: about -167
        val blocked = assertIs<SubmitResult.Rejected>(b.buy(lots = "0.10", sl = "1.09700"))
        assertTrue(blocked.reasons.single().startsWith("Daily loss limit"))
    }

    @Test
    fun `partial close pro-rates commission and keeps the remainder open`() {
        val b = broker()
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        b.buy(lots = "1.00")
        b.onBar(flat(1, 1.1000, spread = 0.0001)) // entry 1.10010, commission 3.50
        val id = b.positions.single().id
        assertTrue(b.requestClose(id, bd("0.40")).isEmpty())
        b.onBar(flat(2, 1.1020, spread = 0.0001)) // exit at bid open 1.10200
        val trade = b.trades.single()
        assertEquals(bd("0.40"), trade.lots)
        assertEquals(bd("76.00"), trade.grossPnl) // 0.0019 x 40 000
        assertEquals(bd("2.80"), trade.commission)
        assertEquals(bd("73.20"), trade.netPnl)
        val rest = b.positions.single()
        assertEquals(bd("0.60"), rest.lots)
        assertEquals(bd("2.10"), rest.entryCommission)
        assertTrue(b.requestClose(id, bd("0.595")).single().contains("multiple"))
        assertTrue(b.requestClose(id, bd("0.70")).single().contains("between"))
    }

    @Test
    fun `financing is charged once per rollover held`() {
        val b = broker(ExecutionConfig(commissionPerLotPerSide = bd("0"), swapLongPerLot = bd("-5.00")))
        b.onBar(flat(1317, 1.1000, spread = 0.0001)) // 21:57 UTC Monday
        b.buy()
        b.onBar(flat(1318, 1.1000, spread = 0.0001))
        b.onBar(flat(1319, 1.1000, spread = 0.0001))
        assertEquals(bd("0.00"), b.positions.single().swap)
        b.onBar(flat(1320, 1.1000, spread = 0.0001)) // 22:00 rollover
        assertEquals(bd("-5.00"), b.positions.single().swap)
        b.onBar(flat(1321, 1.1000, spread = 0.0001))
        assertEquals(bd("-5.00"), b.positions.single().swap)
        val id = b.positions.single().id
        b.requestClose(id)
        b.onBar(flat(1322, 1.1000, spread = 0.0001))
        assertEquals(bd("-15.00"), b.trades.single().netPnl) // -10 spread, -5 swap
    }

    @Test
    fun `EUR account converts USD profit at the exit rate`() {
        val b = broker(ExecutionConfig(accountCurrency = "EUR", commissionPerLotPerSide = bd("0")))
        b.onBar(flat(0, 1.1000, spread = 0.0))
        b.buy()
        b.onBar(flat(1, 1.1000, spread = 0.0))
        b.requestClose(b.positions.single().id)
        b.onBar(flat(2, 1.1100, spread = 0.0))
        assertEquals(bd("900.90"), b.trades.single().netPnl) // 1000 USD / 1.11
    }

    @Test
    fun `unsupported currency conversion fails loudly`() {
        val b = broker(ExecutionConfig(accountCurrency = "GBP", commissionPerLotPerSide = bd("0")))
        assertFailsWith<ConversionUnavailableException> { b.onBar(flat(0, 1.1, spread = 0.0)); b.buy() }
    }

    @Test
    fun `stop-out closes positions at the worst price of the bar`() {
        val b = broker(ExecutionConfig(initialBalance = bd("1000"), leverage = bd("100"), commissionPerLotPerSide = bd("0")))
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        assertIs<SubmitResult.Accepted>(b.buy(lots = "0.50"))
        b.onBar(flat(1, 1.1000, spread = 0.0001))
        b.onBar(bar(2, 1.0990, 1.0995, 1.0850, 1.0900, spread = 0.0001))
        val trade = b.trades.single()
        assertEquals(ExitReason.STOP_OUT, trade.exitReason)
        assertEquals(bd("1.08500"), trade.exitPrice)
        assertTrue(b.positions.isEmpty())
    }

    @Test
    fun `orders submitted before the first bar fill on it`() {
        val b = broker()
        b.buy()
        b.onBar(flat(0, 1.1000, spread = 0.0001))
        assertEquals(bd("1.10010"), b.positions.single().entryPrice)
    }

    @Test
    fun `bars must be chronological`() {
        val b = broker()
        b.onBar(flat(5, 1.1))
        assertFailsWith<IllegalArgumentException> { b.onBar(flat(3, 1.1)) }
    }

    @Test
    fun `XAUUSD P&L uses the 100 oz contract`() {
        val b = broker(ExecutionConfig(commissionPerLotPerSide = bd("0"), fallbackSpread = bd("0.300")), instrument = Instrument.XAUUSD)
        b.onBar(flat(0, 2030.0))
        b.buy(lots = "0.10", tp = "2035.000")
        b.onBar(flat(1, 2030.0)) // entry 2030.300
        b.onBar(bar(2, 2031.0, 2036.0, 2030.5, 2035.5))
        assertEquals(bd("47.00"), b.trades.single().netPnl) // 4.70 x 10 oz
    }
}
