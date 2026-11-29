package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.core.live.Quote
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.server.db.BarStore
import dev.yveskalume.yvedge.server.db.Database
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A provider whose clock and quotes the test controls. */
class FakeProvider(start: Long) : LiveDataProvider {
    override val id = "fake"
    override val name = "Fake"
    override val simulated = false
    val clock = AtomicLong(start)
    @Volatile var sink: LiveSink? = null
    val starts = AtomicInteger()
    val historyCalls = AtomicInteger()
    var historyFn: (Instrument, Long, Long) -> List<MarketBar> = { _, _, _ -> emptyList() }
    var failStarts = 0

    override fun now() = clock.get()
    override suspend fun start(instruments: List<Instrument>, sink: LiveSink) {
        starts.incrementAndGet()
        if (failStarts > 0) { failStarts--; throw IllegalStateException("network down") }
        this.sink = sink
    }
    override suspend fun stop() { sink = null }
    override suspend fun history(instrument: Instrument, from: Long, to: Long): List<MarketBar> { historyCalls.incrementAndGet(); return historyFn(instrument, from, to) }

    fun quote(symbol: String, at: Long, bid: Double, spread: Double = 0.00002) { clock.set(at); sink!!.onQuote(Quote(symbol, at, bid, bid + spread)) }
}

class LiveMarketServiceTest {
    private val dir = Files.createTempDirectory("yvedge-live")
    private val db = Database(dir.resolve("t.db"))
    private val bars = BarStore(db)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val t0 = Instant.parse("2024-01-09T10:00:30Z").toEpochMilli()

    @AfterTest fun close() { scope.cancel(); db.close() }

    private var current: LiveMarketService? = null

    private fun waitFor(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) { require(System.currentTimeMillis() < end) { "timed out; state ${current?.state}; events ${current?.status()?.events}" }; Thread.sleep(20) }
    }

    @Test
    fun `stores completed live minutes except the partial first one and recovers gaps from history`() {
        val minute = 60_000L
        val start = t0 - 30_000 // 10:00:00
        bars.insert("EURUSD", listOf(MarketBar(Candle(start - 10 * minute, 1.1, 1.1, 1.1, 1.1))), "csv")
        val p = FakeProvider(t0)
        p.historyFn = { _, from, to -> (from until to step minute).map { MarketBar(Candle(it, 1.2, 1.2, 1.2, 1.2, 3.0)) } }
        val live = LiveMarketService(bars, scope).also { current = it }
        val completed = mutableListOf<Long>()
        live.onBar { _, b, _ -> synchronized(completed) { completed += b.time } }
        live.start(p, listOf(Instrument.EURUSD))
        waitFor { live.state == ConnectionState.CONNECTED && p.historyCalls.get() >= 1 }
        // History filled the 9 missing minutes between the stored bar and the current minute.
        waitFor { bars.load("EURUSD", start - 9 * minute, start).size == 9 }

        p.quote("EURUSD", t0, 1.10000)                     // 10:00:30, partial minute
        p.quote("EURUSD", start + minute + 1_000, 1.10010) // 10:01:01 closes 10:00
        p.quote("EURUSD", start + minute + 30_000, 1.10030)
        p.quote("EURUSD", start + 2 * minute + 1_000, 1.10020) // closes 10:01
        waitFor { synchronized(completed) { completed.size } >= 2 }
        assertTrue(bars.load("EURUSD", start, start + minute).isEmpty(), "the minute we joined halfway is not stored from quotes")
        val stored = bars.load("EURUSD", start + minute, start + 2 * minute).single()
        assertEquals(1.10010, stored.bid.open)
        assertEquals(1.10030, stored.bid.close)
        assertEquals(1.10032, stored.ask!!.close, 1e-12)
        assertEquals(listOf("csv", "fake-history", "fake-live"), bars.coverage("EURUSD").sources.sorted())
        live.stop()
    }

    @Test
    fun `reconnects with backoff after a drop or a failed start`() {
        val p = FakeProvider(t0)
        p.failStarts = 1
        val live = LiveMarketService(bars, scope).also { current = it }
        live.start(p, listOf(Instrument.EURUSD))
        waitFor(8_000) { live.state == ConnectionState.CONNECTED }
        assertEquals(2, p.starts.get())
        p.sink!!.onDisconnected("socket reset")
        waitFor { live.state == ConnectionState.RECONNECTING }
        waitFor(8_000) { live.state == ConnectionState.CONNECTED && p.starts.get() == 3 }
        val s = live.status()
        assertEquals(2, s.reconnects)
        assertTrue(s.events.any { it.message.contains("socket reset") && it.error })
        live.stop()
        waitFor { live.state == ConnectionState.DISCONNECTED }
    }

    @Test
    fun `tracks spread, staleness and market hours, and ignores invalid quotes`() {
        val p = FakeProvider(t0)
        val live = LiveMarketService(bars, scope, staleAfterMs = 10_000).also { current = it }
        live.start(p, listOf(Instrument.EURUSD, Instrument.XAUUSD))
        waitFor { live.state == ConnectionState.CONNECTED }
        repeat(25) { p.quote("EURUSD", t0 + it * 100L, 1.1, spread = if (it == 24) 0.0005 else 0.00002) }
        p.sink!!.onQuote(Quote("EURUSD", t0 + 3_000, 1.2, 1.1)) // ask below bid
        val s = live.status().symbols.first { it.symbol == "EURUSD" }
        assertEquals(1.1, s.bid)
        assertEquals(0.00002, s.typicalSpread!!, 1e-12)
        assertFalse(s.stale)
        assertTrue(s.marketOpen)
        val gold = live.status().symbols.first { it.symbol == "XAUUSD" }
        assertTrue(gold.stale, "no quote yet")
        p.clock.set(t0 + 15_000) // last quote at +2.4 s; threshold 10 s + 2 s slack
        assertTrue(live.status().symbols.first { it.symbol == "EURUSD" }.stale)
        assertNotNull(live.status().events.firstOrNull { it.message.startsWith("Ignored invalid quote") })
        live.stop()
    }
}
