package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.execution.AccountSnapshot
import dev.yveskalume.yvedge.core.execution.Position
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.market.aggregate
import kotlinx.serialization.Serializable

@Serializable
data class TimedEvaluation(val time: Long, val evaluation: Evaluation)

/**
 * Runs a strategy over M1 bars without executing anything, e.g. to explain what a strategy sees
 * during a replay. Uses the same closed-bar frames as the backtester, so the strategy cannot see
 * the future. Evaluations start at [from]; earlier data only warms up indicators.
 */
object StrategyEvaluator {
    fun run(
        instrument: Instrument,
        m1: List<MarketBar>,
        definition: StrategyDefinition,
        params: Map<String, Double>,
        from: Long,
        account: AccountSnapshot,
        positions: List<Position> = emptyList(),
        /** Positions the strategy holds at each evaluation time; defaults to [positions] for every evaluation. */
        positionsAt: (Long) -> List<Position> = { positions },
    ): List<TimedEvaluation> {
        val p = definition.resolve(params)
        val entry = definition.entryTimeframe(p)
        val tfs = definition.timeframes(p) + entry
        val frames = tfs.associateWith { Frame(it, aggregate(m1, it).filter { b -> b.complete }) }
        val counts = tfs.associateWith { 0 }.toMutableMap()
        val instance = definition.create(p)
        val out = mutableListOf<TimedEvaluation>()
        for (bar in m1) {
            val now = bar.time + Timeframe.M1.millis
            var closed = false
            for (tf in tfs) {
                val before = counts.getValue(tf)
                val after = frames.getValue(tf).closedCount(now, before)
                if (after != before) { counts[tf] = after; if (tf == entry) closed = true }
            }
            if (!closed || now <= from) continue
            val ctx = StrategyContext(now, instrument, account, positionsAt(now),
                tfs.associateWith { FrameView(frames.getValue(it), counts.getValue(it)) }, bar.bid.close, bar.ask?.close)
            out += TimedEvaluation(now, instance.evaluate(ctx))
        }
        return out
    }
}
