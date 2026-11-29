package dev.yveskalume.yvedge.core.live

import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId

/** A live executable quote. [time] is when it was received or stamped by the provider (epoch ms UTC). */
@Serializable
data class Quote(val symbol: String, val time: Long, val bid: Double, val ask: Double) {
    val spread: Double get() = ask - bid
}

/**
 * Builds M1 bid/ask bars from a stream of quotes for one symbol.
 *
 * - A bar covers [minute, minute + 60s). It is emitted as complete when a quote for a later minute
 *   arrives or when [flush] is called at or after the end of the minute.
 * - Quotes older than the bar being built are dropped (and counted) instead of rewriting a
 *   finished bar.
 * - Volume is the number of quotes (tick count).
 */
class LiveBarBuilder(val symbol: String) {
    private var minute = Long.MIN_VALUE
    private var bid: Candle? = null
    private var ask: Candle? = null
    var droppedLateQuotes = 0
        private set

    /** Returns the previous minute's bar when [q] starts a new minute. */
    fun onQuote(q: Quote): MarketBar? {
        val m = Timeframe.M1.bucketStart(q.time)
        if (minute != Long.MIN_VALUE && m < minute) { droppedLateQuotes++; return null }
        // The minute was already flushed as complete: a quote for it now is late.
        if (m == minute && bid == null) { droppedLateQuotes++; return null }
        val done = if (minute != Long.MIN_VALUE && m > minute && bid != null) build(complete = true) else null
        if (m != minute) {
            minute = m
            bid = Candle(m, q.bid, q.bid, q.bid, q.bid, 1.0)
            ask = Candle(m, q.ask, q.ask, q.ask, q.ask, 1.0)
        } else {
            bid = merge(bid!!, q.bid)
            ask = merge(ask!!, q.ask)
        }
        return done
    }

    /** Emits the current bar if its minute has ended at [now]. */
    fun flush(now: Long): MarketBar? {
        if (minute == Long.MIN_VALUE || bid == null || now < minute + Timeframe.M1.millis) return null
        val b = build(complete = true)
        bid = null; ask = null
        return b
    }

    /** The bar still forming at [now], if any. */
    fun forming(): MarketBar? = if (bid == null) null else build(complete = false)

    private fun build(complete: Boolean) = MarketBar(bid!!, ask, complete)

    private fun merge(c: Candle, price: Double) = c.copy(high = maxOf(c.high, price), low = minOf(c.low, price), close = price, volume = c.volume + 1)
}

/**
 * Approximate FX/metal trading calendar, DST-aware through the America/New_York zone:
 * the market is closed from Friday 17:00 to Sunday 17:00 New York time, and metals (XAU, XAG)
 * also pause daily 17:00-18:00 New York time. Broker holidays are not modelled.
 */
object TradingCalendar {
    private val NY: ZoneId = ZoneId.of("America/New_York")

    fun isOpen(instrument: Instrument, time: Long): Boolean {
        val t = Instant.ofEpochMilli(time).atZone(NY)
        val minutes = t.hour * 60 + t.minute
        val weekendClosed = when (t.dayOfWeek) {
            DayOfWeek.SATURDAY -> true
            DayOfWeek.FRIDAY -> minutes >= 17 * 60
            DayOfWeek.SUNDAY -> minutes < 17 * 60
            else -> false
        }
        if (weekendClosed) return false
        val metal = instrument.baseCurrency in setOf("XAU", "XAG", "XPT", "XPD")
        return !(metal && minutes in 17 * 60 until 18 * 60)
    }
}
