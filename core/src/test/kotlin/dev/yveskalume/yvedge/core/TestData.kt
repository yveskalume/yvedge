package dev.yveskalume.yvedge.core

import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.MarketBar
import java.math.BigDecimal
import kotlin.random.Random

/** Monday 2024-01-08 00:00:00 UTC. */
const val BASE: Long = 1_704_672_000_000L
const val MIN: Long = 60_000L

fun t(minute: Int): Long = BASE + minute * MIN

fun bid(minute: Int, o: Double, h: Double, l: Double, c: Double, v: Double = 1.0) = Candle(t(minute), o, h, l, c, v)

/** A bar with a constant spread on the ask side (or no ask when [spread] is null). */
fun bar(minute: Int, o: Double, h: Double, l: Double, c: Double, spread: Double? = null): MarketBar {
    val b = bid(minute, o, h, l, c)
    val a = spread?.let { Candle(b.time, o + it, h + it, l + it, c + it, 1.0) }
    return MarketBar(b, a)
}

fun flat(minute: Int, price: Double, spread: Double? = null) = bar(minute, price, price, price, price, spread)

/** Deterministic random-walk bars for property tests. Clearly synthetic. */
fun randomWalk(count: Int, seed: Int = 42, start: Double = 1.1000, step: Double = 0.0004, startMinute: Int = 0): List<MarketBar> {
    val rnd = Random(seed)
    var price = start
    return (0 until count).map { i ->
        val o = price
        val c = o + (rnd.nextDouble() - 0.5) * step
        val h = maxOf(o, c) + rnd.nextDouble() * step / 2
        val l = minOf(o, c) - rnd.nextDouble() * step / 2
        price = c
        val r = { x: Double -> Math.round(x * 100000) / 100000.0 }
        bar(startMinute + i, r(o), r(h), r(l), r(c), spread = 0.00008)
    }
}

fun bd(s: String) = BigDecimal(s)
