package dev.yveskalume.yvedge.core.replay

import dev.yveskalume.yvedge.core.bd
import dev.yveskalume.yvedge.core.execution.ExecutionConfig
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.core.execution.RiskLimits
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.execution.SubmitResult
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.randomWalk
import dev.yveskalume.yvedge.core.t
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ReplaySessionTest {
    private val config = ReplayConfig(
        symbol = "EURUSD",
        startTime = t(300),
        execution = ExecutionConfig(commissionPerLotPerSide = bd("3.5")),
        limits = RiskLimits(maxRiskPerTradePercent = null),
    )

    private fun session(bars: List<dev.yveskalume.yvedge.core.market.MarketBar> = randomWalk(1200, seed = 5)) =
        ReplaySession(Instrument.EURUSD, bars, config)

    @Test
    fun `starts with history visible and the future hidden`() {
        val s = session()
        assertEquals(300, s.cursor)
        assertEquals(t(300), s.time)
        assertEquals(300, s.revealed().size)
        assertTrue(s.bars(Timeframe.M1).all { it.time < t(300) })
    }

    @Test
    fun `future data cannot influence anything visible`() {
        val a = randomWalk(1200, seed = 5)
        // Same history up to bar 700, completely different afterwards.
        val b = a.take(700) + randomWalk(500, seed = 999, start = 1.2, startMinute = 700)
        val sa = ReplaySession(Instrument.EURUSD, a, config)
        val sb = ReplaySession(Instrument.EURUSD, b, config)
        for (s in listOf(sa, sb)) {
            s.stepM1(50)
            s.submit(OrderRequest(Side.BUY, lots = bd("0.10"), stopLoss = bd("1.0500"), takeProfit = bd("1.1500")))
            s.stepM1(330) // cursor 680
        }
        for (tf in Timeframe.entries) assertEquals(sa.bars(tf), sb.bars(tf), "bars differ for $tf")
        assertEquals(sa.broker.snapshot(), sb.broker.snapshot())
        assertEquals(sa.broker.trades, sb.broker.trades)
        assertEquals(sa.broker.positions, sb.broker.positions)
    }

    @Test
    fun `stepping a higher timeframe reveals exactly one candle and never a finished one early`() {
        val s = session()
        s.stepM1(15) // 05:15 -> inside the 05:00 H1 candle
        val h1 = s.bars(Timeframe.H1)
        assertFalse(h1.last().complete)
        val revealed = s.stepTimeframe(Timeframe.H1)
        assertEquals(45, revealed)
        assertTrue(s.bars(Timeframe.H1).last().complete)
        assertEquals(60, s.stepTimeframe(Timeframe.H1))
    }

    @Test
    fun `sessions rebuild deterministically from config and actions`() {
        val bars = randomWalk(1200, seed = 5)
        val s = ReplaySession(Instrument.EURUSD, bars, config)
        s.stepM1(10)
        val r = assertIs<SubmitResult.Accepted>(s.submit(OrderRequest(Side.SELL, lots = bd("0.20"), stopLoss = bd("1.2000"))))
        s.stepM1(30)
        s.modify(r.orderId, bd("1.1500"), null)
        s.stepM1(25)
        s.close(r.orderId, bd("0.10"))
        s.stepM1(100)

        val json = Json { classDiscriminator = "kind" }
        val saved = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ReplayAction.serializer()), s.actions)
        val actions = json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(ReplayAction.serializer()), saved)
        val restored = ReplaySession(Instrument.EURUSD, bars, config, actions, targetCursor = s.cursor)

        assertEquals(s.cursor, restored.cursor)
        assertEquals(s.broker.snapshot(), restored.broker.snapshot())
        assertEquals(s.broker.trades, restored.broker.trades)
        assertEquals(s.broker.positions, restored.broker.positions)
        assertEquals(s.actions, restored.actions)
    }

    @Test
    fun `jumping back drops later actions and restart clears everything`() {
        val s = session()
        s.stepM1(10)
        s.submit(OrderRequest(Side.BUY, lots = bd("0.10")))
        s.stepM1(10)
        s.submit(OrderRequest(Side.BUY, lots = bd("0.10")))
        s.stepM1(10)
        assertEquals(2, s.broker.positions.size)
        s.jumpTo(t(315))
        assertEquals(315, s.cursor)
        assertEquals(1, s.broker.positions.size)
        assertEquals(1, s.actions.size)
        s.restart()
        assertEquals(300, s.cursor)
        assertTrue(s.actions.isEmpty())
        assertTrue(s.broker.positions.isEmpty())
    }
}
