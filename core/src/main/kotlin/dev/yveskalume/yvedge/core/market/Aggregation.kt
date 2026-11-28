package dev.yveskalume.yvedge.core.market

/**
 * Aggregates M1 bars into a higher timeframe.
 *
 * Look-ahead safety: the output is a pure function of the input bars. Callers that simulate time
 * (replay, backtests) pass only the M1 bars revealed so far, so a forming higher-timeframe bar can
 * only contain information that has already happened.
 *
 * @param m1 M1 bars sorted by time, no duplicates.
 * @param asOf current simulation time (epoch ms). A bucket is [MarketBar.complete] only when
 *   `bucketEnd <= asOf`. Defaults to the close time of the last M1 bar.
 */
fun aggregate(m1: List<MarketBar>, timeframe: Timeframe, asOf: Long? = null): List<MarketBar> {
    if (m1.isEmpty()) return emptyList()
    val now = asOf ?: (m1.last().time + Timeframe.M1.millis)
    if (timeframe == Timeframe.M1) {
        return m1.map { if (it.time + Timeframe.M1.millis <= now) it else it.copy(complete = false) }
    }

    val out = ArrayList<MarketBar>(m1.size / (timeframe.millis / Timeframe.M1.millis).toInt().coerceAtLeast(1) + 1)
    var bucket = timeframe.bucketStart(m1.first().time)
    var acc = Accumulator(bucket, m1.first())
    for (i in 1 until m1.size) {
        val bar = m1[i]
        val b = timeframe.bucketStart(bar.time)
        if (b == bucket) {
            acc.add(bar)
        } else {
            out += acc.build(complete = timeframe.bucketEnd(bucket) <= now)
            bucket = b
            acc = Accumulator(bucket, bar)
        }
    }
    out += acc.build(complete = timeframe.bucketEnd(bucket) <= now)
    return out
}

private class Accumulator(private val start: Long, first: MarketBar) {
    private var bid = first.bid.copy(time = start)
    private var ask: Candle? = first.ask?.copy(time = start)
    private var askMissing = first.ask == null

    fun add(bar: MarketBar) {
        bid = merge(bid, bar.bid)
        val a = bar.ask
        if (a == null) {
            askMissing = true
        } else {
            ask = ask?.let { merge(it, a) } ?: a.copy(time = start)
        }
    }

    // Ask is only reported when every M1 bar in the bucket had an ask side.
    fun build(complete: Boolean) = MarketBar(bid = bid, ask = if (askMissing) null else ask, complete = complete)

    private fun merge(a: Candle, b: Candle) = Candle(
        time = a.time,
        open = a.open,
        high = maxOf(a.high, b.high),
        low = minOf(a.low, b.low),
        close = b.close,
        volume = a.volume + b.volume,
    )
}
