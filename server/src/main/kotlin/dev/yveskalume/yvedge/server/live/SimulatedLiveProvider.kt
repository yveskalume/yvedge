package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.core.live.Quote
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.server.db.BarStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Offline stand-in for a live feed: replays STORED historical M1 bars as quotes on a simulated
 * clock that starts at [startTime] and runs [speed] times faster than real time. Everything it
 * produces is labelled simulated and is never stored as live data.
 *
 * Each bar becomes four quotes: open at :00, the extreme nearer the open at :15, the other extreme
 * at :30 and close at :59 (bid; ask from the bar's ask or bid + [fallbackSpread]). Market closures
 * are skipped by jumping the clock.
 */
class SimulatedLiveProvider(
    private val bars: BarStore,
    private val startTime: Long,
    private val speed: Double,
    private val scope: CoroutineScope,
    private val fallbackSpread: (Instrument) -> Double = { if (it.symbol == "XAUUSD") 0.3 else 0.0001 },
    private val wallClock: () -> Long = System::currentTimeMillis,
) : LiveDataProvider {
    override val id = "simulated"
    override val name = "Simulated feed (replays stored history)"
    override val simulated = true

    @Volatile private var wallStart = 0L
    @Volatile private var offset = 0L
    private var job: Job? = null

    override val clockRate: Double get() = speed

    override fun now(): Long = startTime + offset + ((wallClock() - wallStart) * speed).toLong()

    override suspend fun start(instruments: List<Instrument>, sink: LiveSink) {
        require(speed in 1.0..10_000.0) { "Speed must be between 1 and 10000" }
        wallStart = wallClock()
        offset = 0
        job = scope.launch(Dispatchers.IO) {
            try {
                var cursor = startTime
                while (isActive) {
                    val chunkEnd = cursor + 6 * 3_600_000L
                    val quotes = instruments.flatMap { inst -> bars.load(inst.symbol, cursor, chunkEnd).flatMap { toQuotes(inst, it) } }.sortedBy { it.time }
                    if (quotes.isEmpty()) {
                        val next = instruments.mapNotNull { bars.timeAfter(it.symbol, chunkEnd) }.minOrNull()
                        if (next == null) { sink.onDisconnected("End of stored data reached"); return@launch }
                        cursor = next
                        continue
                    }
                    for (q in quotes) {
                        val gap = q.time - now()
                        if (gap > 5 * 60_000L) offset += gap // skip closures quickly
                        while (isActive && now() < q.time) delay(((q.time - now()) / speed).toLong().coerceIn(5, 500))
                        sink.onQuote(q)
                    }
                    cursor = chunkEnd
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                sink.onDisconnected("Simulator error: ${e.message}")
            }
        }
        sink.onInfo("Simulated feed started at ${java.time.Instant.ofEpochMilli(startTime)} x$speed")
    }

    private fun toQuotes(inst: Instrument, b: MarketBar): List<Quote> {
        val s = fallbackSpread(inst)
        val bid = b.bid
        val ask = b.ask
        val upFirst = bid.high - bid.open <= bid.open - bid.low
        val prices = listOf(0 to bid.open, 15 to (if (upFirst) bid.high else bid.low), 30 to (if (upFirst) bid.low else bid.high), 59 to bid.close)
        val askOf = { p: Double, i: Int -> ask?.let { listOf(it.open, if (upFirst) it.high else it.low, if (upFirst) it.low else it.high, it.close)[i] } ?: (p + s) }
        return prices.mapIndexed { i, (sec, p) -> Quote(inst.symbol, b.time + sec * 1000L, p, askOf(p, i)) }
    }

    override suspend fun stop() { job?.cancel(); job = null }

    override suspend fun history(instrument: Instrument, from: Long, to: Long): List<MarketBar> =
        bars.load(instrument.symbol, from, minOf(to, now()))
}
