package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.execution.AccountSnapshot
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.market.aggregate
import java.math.BigDecimal

/** Builds 15 M1 bars whose M15 aggregate is exactly (o, h, l, c). Synthetic test data. */
fun m1FromM15(start: Long, o: Double, h: Double, l: Double, c: Double): List<MarketBar> {
    val m = 60_000L
    val bars = mutableListOf(
        Candle(start, o, o, o, o, 1.0),
        Candle(start + m, o, maxOf(o, h), minOf(o, h), h, 1.0),
        Candle(start + 2 * m, h, h, l, l, 1.0),
        Candle(start + 3 * m, l, maxOf(l, c), minOf(l, c), c, 1.0),
    )
    for (i in 4 until 15) bars += Candle(start + i * m, c, c, c, c, 1.0)
    return bars.map { MarketBar(it, it.copy(open = it.open + 0.00002, high = it.high + 0.00002, low = it.low + 0.00002, close = it.close + 0.00002)) }
}

fun m1FromM15Path(start: Long, path: List<DoubleArray>): List<MarketBar> =
    path.flatMapIndexed { i, (o, h, l, c) -> m1FromM15(start + i * 15 * 60_000L, o, h, l, c) }

private operator fun DoubleArray.component4() = this[3]

/** Runs a strategy instance over M1 data the same way the backtester does, without execution. */
fun evaluateOver(def: StrategyDefinition, params: Map<String, Double>, m1: List<MarketBar>): List<Pair<Long, Evaluation>> {
    val p = def.resolve(params)
    val entry = def.entryTimeframe(p)
    val tfs = def.timeframes(p) + entry
    val frames = tfs.associateWith { Frame(it, aggregate(m1, it).filter { b -> b.complete }) }
    val counts = tfs.associateWith { 0 }.toMutableMap()
    val instance = def.create(p)
    val account = AccountSnapshot(0, "USD", BigDecimal("10000"), BigDecimal("10000"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal("10000"), null, BigDecimal.ZERO)
    val out = mutableListOf<Pair<Long, Evaluation>>()
    for (bar in m1) {
        val now = bar.time + Timeframe.M1.millis
        var closed = false
        for (tf in tfs) {
            val before = counts.getValue(tf)
            val after = frames.getValue(tf).closedCount(now, before)
            if (after != before) { counts[tf] = after; if (tf == entry) closed = true }
        }
        if (!closed) continue
        val ctx = StrategyContext(now, Instrument.EURUSD, account, emptyList(), tfs.associateWith { FrameView(frames.getValue(it), counts.getValue(it)) }, bar.bid.close, bar.ask?.close)
        out += now to instance.evaluate(ctx)
    }
    return out
}
