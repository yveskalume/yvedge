package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.core.live.LiveBarBuilder
import dev.yveskalume.yvedge.core.live.Quote
import dev.yveskalume.yvedge.core.live.TradingCalendar
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.server.ChartBar
import dev.yveskalume.yvedge.server.db.BarStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

@Serializable
enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

@Serializable
data class SymbolLiveStatus(
    val symbol: String,
    val bid: Double?,
    val ask: Double?,
    val spread: Double?,
    /** Median spread of the last quotes, null until enough quotes were seen. */
    val typicalSpread: Double?,
    val quoteTime: Long?,
    val quoteAgeMs: Long?,
    val stale: Boolean,
    val marketOpen: Boolean,
    val forming: ChartBar?,
    val lastBarTime: Long?,
)

@Serializable
data class LiveEvent(val time: Long, val message: String, val error: Boolean = false)

@Serializable
data class LiveStatus(
    val provider: String?,
    val providerName: String?,
    /** True when prices come from the simulator, not from a live market. */
    val simulated: Boolean,
    val state: ConnectionState,
    /** Current time on the provider's clock (wall clock or simulated). */
    val now: Long,
    val connectedSince: Long?,
    val reconnects: Int,
    val lastError: String?,
    val staleAfterMs: Long,
    val symbols: List<SymbolLiveStatus>,
    val events: List<LiveEvent>,
)

/**
 * Owns the live connection: (re)connects with exponential backoff, builds M1 bars from quotes,
 * stores real live bars, recovers missed minutes from the provider's history after every
 * (re)connect, and tracks spreads, staleness and market hours per symbol.
 */
class LiveMarketService(
    private val bars: BarStore,
    private val scope: CoroutineScope,
    var staleAfterMs: Long = 15_000,
) {
    private class SymbolState(val instrument: Instrument) {
        @Volatile var quote: Quote? = null
        val builder = LiveBarBuilder(instrument.symbol)
        val spreads = ArrayDeque<Double>()
        @Volatile var lastBar: MarketBar? = null
    }

    @Volatile private var provider: LiveDataProvider? = null
    @Volatile var state = ConnectionState.DISCONNECTED
        private set
    @Volatile private var wanted = false
    @Volatile private var connectedSince: Long? = null
    @Volatile private var reconnects = 0
    @Volatile private var lastError: String? = null
    @Volatile private var persistFrom = Long.MAX_VALUE
    private val symbols = ConcurrentHashMap<String, SymbolState>()
    private val events = ArrayDeque<LiveEvent>()
    private val barListeners = CopyOnWriteArrayList<(String, MarketBar, Long) -> Unit>()
    private val tickListeners = CopyOnWriteArrayList<(Long) -> Unit>()
    private var loop: Job? = null
    private var ticker: Job? = null
    @Volatile private var recovery: Job? = null

    val activeProvider: LiveDataProvider? get() = provider

    fun now(): Long = provider?.now() ?: System.currentTimeMillis()

    /**
     * Age (provider time) after which a quote counts as stale: [baseMs] plus two seconds of real
     * scheduling slack, scaled by the provider clock rate so an accelerated simulator is not
     * flagged stale by ordinary jitter.
     */
    fun staleThreshold(baseMs: Long): Long = baseMs + (2_000 * (provider?.clockRate ?: 1.0)).toLong()

    /** Called for every completed M1 bar (symbol, bar, provider time). */
    fun onBar(listener: (String, MarketBar, Long) -> Unit) { barListeners += listener }

    /** Called about once per second with the provider time. */
    fun onTick(listener: (Long) -> Unit) { tickListeners += listener }

    fun quote(symbol: String): Quote? = symbols[symbol]?.quote

    fun typicalSpread(symbol: String): Double? = symbols[symbol]?.let { s -> synchronized(s.spreads) { median(s.spreads) } }

    fun instrument(symbol: String): Instrument? = symbols[symbol]?.instrument

    fun start(p: LiveDataProvider, instruments: List<Instrument>) {
        stopBlocking()
        provider = p
        wanted = true
        reconnects = 0
        lastError = null
        symbols.clear()
        instruments.forEach { symbols[it.symbol] = SymbolState(it) }
        log("Starting ${p.name}${if (p.simulated) " (SIMULATED)" else ""}")
        loop = scope.launch {
            var attempt = 0
            while (isActive && wanted) {
                state = if (attempt == 0) ConnectionState.CONNECTING else ConnectionState.RECONNECTING
                val closed = CompletableDeferred<String>()
                try {
                    p.start(instruments, object : LiveSink {
                        override fun onQuote(quote: Quote) = handleQuote(quote)
                        override fun onDisconnected(reason: String) { closed.complete(reason) }
                        override fun onInfo(message: String) = log(message)
                    })
                    state = ConnectionState.CONNECTED
                    connectedSince = p.now()
                    attempt = 0
                    // The minute in progress started before we were connected: do not store it from
                    // quotes; history recovery fills it once it is complete.
                    persistFrom = Timeframe.M1.bucketEnd(p.now())
                    // Recovery runs beside the connection loop: a failure there must never stop the loop.
                    recovery?.cancel()
                    if (!p.simulated) recovery = scope.launch { recover(p, instruments); delay(maxOf(1_000L, persistFrom - p.now() + 5_000)); recover(p, instruments) }
                    val reason = closed.await()
                    if (wanted) log("Disconnected: $reason", error = true)
                    lastError = reason
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e.message ?: e.toString()
                    log("Connection failed: $lastError", error = true)
                }
                connectedSince = null
                runCatching { p.stop() }
                if (!wanted) break
                attempt++
                reconnects++
                state = ConnectionState.RECONNECTING
                val wait = backoffMs(attempt)
                log("Reconnecting in ${wait / 1000}s (attempt $attempt)")
                delay(wait)
            }
            state = ConnectionState.DISCONNECTED
        }
        ticker = scope.launch {
            while (isActive) {
                delay(1_000)
                val now = now()
                for (s in symbols.values) synchronized(s.builder) { s.builder.flush(now) }?.let { completed(s, it, now) }
                tickListeners.forEach { runCatching { it(now) } }
            }
        }
    }

    fun stop() {
        if (provider == null) return
        log("Stopped by user")
        stopBlocking()
    }

    private fun stopBlocking() {
        wanted = false
        loop?.cancel(); ticker?.cancel(); recovery?.cancel()
        loop = null; ticker = null
        provider?.let { p -> scope.launch { runCatching { p.stop() } } }
        state = ConnectionState.DISCONNECTED
        connectedSince = null
    }

    private fun handleQuote(q: Quote) {
        val s = symbols[q.symbol] ?: return
        if (q.ask < q.bid || q.bid <= 0) { log("Ignored invalid quote for ${q.symbol}: bid ${q.bid} ask ${q.ask}", error = true); return }
        s.quote = q
        synchronized(s.spreads) { s.spreads.addLast(q.spread); while (s.spreads.size > 600) s.spreads.removeFirst() }
        synchronized(s.builder) { s.builder.onQuote(q) }?.let { completed(s, it, now()) }
    }

    private fun completed(s: SymbolState, bar: MarketBar, now: Long) {
        s.lastBar = bar
        val p = provider ?: return
        if (!p.simulated && bar.time >= persistFrom) bars.insert(s.instrument.symbol, listOf(bar), "${p.id}-live")
        barListeners.forEach { l -> runCatching { l(s.instrument.symbol, bar, now) }.onFailure { log("Scanner error: ${it.message}", error = true) } }
    }

    /** Fills missing minutes since the last stored bar (at most 7 days back) from provider history. */
    private suspend fun recover(p: LiveDataProvider, instruments: List<Instrument>) {
        val now = p.now()
        val to = Timeframe.M1.bucketStart(now)
        for (inst in instruments) {
            val last = bars.lastTime(inst.symbol)
            val from = maxOf((last ?: 0L) + 60_000L, to - 7 * 86_400_000L)
            if (from >= to) continue
            try {
                val got = p.history(inst, from, to)
                val r = bars.insert(inst.symbol, got, "${p.id}-history")
                if (r.inserted > 0) log("Recovered ${r.inserted} missing ${inst.symbol} minute(s) from ${p.name}")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("History recovery for ${inst.symbol} failed: ${e.message ?: e::class.simpleName}", error = true)
            }
        }
    }

    fun status(): LiveStatus {
        val p = provider
        val now = now()
        return LiveStatus(
            provider = p?.id, providerName = p?.name, simulated = p?.simulated ?: false, state = state, now = now,
            connectedSince = connectedSince, reconnects = reconnects, lastError = lastError, staleAfterMs = staleThreshold(staleAfterMs),
            symbols = symbols.values.sortedBy { it.instrument.symbol }.map { s ->
                val q = s.quote
                val f = synchronized(s.builder) { s.builder.forming() }
                SymbolLiveStatus(
                    symbol = s.instrument.symbol, bid = q?.bid, ask = q?.ask, spread = q?.spread,
                    typicalSpread = synchronized(s.spreads) { median(s.spreads) },
                    quoteTime = q?.time, quoteAgeMs = q?.let { now - it.time },
                    stale = q == null || now - q.time > staleThreshold(staleAfterMs),
                    marketOpen = TradingCalendar.isOpen(s.instrument, now),
                    forming = f?.let { ChartBar(it.time, it.bid.open, it.bid.high, it.bid.low, it.bid.close, it.bid.volume, false, it.ask != null) },
                    lastBarTime = s.lastBar?.time,
                )
            },
            events = synchronized(events) { events.toList().asReversed().take(50) },
        )
    }

    fun event(message: String, error: Boolean = false) = log(message, error)

    private fun log(message: String, error: Boolean = false) {
        synchronized(events) {
            events.addLast(LiveEvent(now(), message, error))
            while (events.size > 200) events.removeFirst()
        }
    }

    companion object {
        /** 1, 2, 4, ... seconds, capped at 60. */
        fun backoffMs(attempt: Int): Long = (1_000L shl (attempt - 1).coerceIn(0, 6)).coerceAtMost(60_000L)

        fun median(xs: Collection<Double>): Double? {
            if (xs.size < 20) return null
            val s = xs.sorted()
            return s[s.size / 2]
        }
    }
}
