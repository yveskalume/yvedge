package dev.yveskalume.yvedge.core.risk

import dev.yveskalume.yvedge.core.bd
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.market.Instrument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PositionSizerTest {

    @Test
    fun `EURUSD sizing rounds down and derives take profit`() {
        // 10 000 USD, 1% = 100 USD. Stop 20 pips = 0.0020 x 100 000 = 200 USD per lot -> 0.5 lots.
        val r = PositionSizer.size(
            SizingRequest("EURUSD", equity = bd("10000"), riskPercent = bd("1"), side = Side.BUY,
                entry = bd("1.10000"), stopLoss = bd("1.09800"), rewardRisk = bd("2"), leverage = bd("30")),
            Instrument.EURUSD,
        )
        assertTrue(r.ok, r.messages.toString())
        assertEquals(bd("0.50"), r.lots)
        assertEquals(bd("50000.00"), r.units)
        assertEquals(bd("20.00"), r.stopDistancePips)
        assertEquals(bd("1.10400"), r.takeProfit)
        assertEquals(bd("100.00"), r.estimatedLoss)
        assertEquals(bd("200.00"), r.estimatedProfit)
        // Margin: 0.5 x 100 000 x 1.1 / 30 = 1833.33 USD
        assertEquals(bd("1833.33"), r.requiredMargin)
    }

    @Test
    fun `costs reduce the size so the total risk stays inside the budget`() {
        val r = PositionSizer.size(
            SizingRequest("EURUSD", equity = bd("10000"), riskPercent = bd("1"), side = Side.BUY,
                entry = bd("1.10000"), stopLoss = bd("1.09800"), commissionPerLotPerSide = bd("3.5")),
            Instrument.EURUSD,
        )
        // per lot = 200 + 7 = 207 -> 100 / 207 = 0.483 -> 0.48
        assertEquals(bd("0.48"), r.lots)
        assertTrue(r.estimatedLoss <= bd("100"))
    }

    @Test
    fun `XAUUSD sizing uses the 100 oz contract`() {
        // 5 000 USD, 0.5% = 25 USD. Stop 5.00 USD x 100 oz = 500 USD per lot -> 0.05 lots.
        val r = PositionSizer.size(
            SizingRequest("XAUUSD", equity = bd("5000"), riskPercent = bd("0.5"), side = Side.SELL,
                entry = bd("2030.000"), stopLoss = bd("2035.000"), rewardRisk = bd("2")),
            Instrument.XAUUSD,
        )
        assertEquals(bd("0.05"), r.lots)
        assertEquals(bd("2020.000"), r.takeProfit)
        assertEquals(bd("500.00"), r.stopDistancePips)
    }

    @Test
    fun `refuses when the minimum size exceeds the budget instead of rounding up`() {
        val r = PositionSizer.size(
            SizingRequest("XAUUSD", equity = bd("500"), riskPercent = bd("0.5"), side = Side.BUY,
                entry = bd("2030.000"), stopLoss = bd("2020.000")),
            Instrument.XAUUSD,
        )
        assertFalse(r.ok)
        assertEquals(bd("0"), r.lots)
        assertTrue(r.messages.single().contains("never rounded up"))
    }

    @Test
    fun `rejects stop on the wrong side`() {
        val r = PositionSizer.size(
            SizingRequest("EURUSD", equity = bd("10000"), riskPercent = bd("1"), side = Side.SELL,
                entry = bd("1.10000"), stopLoss = bd("1.09000")),
            Instrument.EURUSD,
        )
        assertFalse(r.ok)
    }

    @Test
    fun `EUR account converts USD amounts`() {
        // Account in EUR: 200 USD per lot / 1.1 = 181.82 EUR per lot -> 100 / 181.82 = 0.55 lots.
        val r = PositionSizer.size(
            SizingRequest("EURUSD", accountCurrency = "EUR", equity = bd("10000"), riskPercent = bd("1"), side = Side.BUY,
                entry = bd("1.10000"), stopLoss = bd("1.09800")),
            Instrument.EURUSD,
        )
        assertEquals(bd("0.55"), r.lots)
    }
}
