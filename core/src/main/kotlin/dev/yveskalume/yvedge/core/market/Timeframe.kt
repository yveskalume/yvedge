package dev.yveskalume.yvedge.core.market

import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters

/**
 * Supported chart/strategy timeframes. M1 is the canonical stored resolution; everything
 * else is aggregated locally from M1.
 *
 * Bucket alignment (all UTC, see doc/SIMULATION.md):
 * - Intraday timeframes (M1..H4) align to multiples of their length since the Unix epoch,
 *   i.e. H4 buckets start at 00:00, 04:00, 08:00 ... UTC.
 * - D1 buckets start at 00:00 UTC.
 * - W1 buckets start on Sunday 00:00 UTC so the Sunday-evening FX open belongs to the new week.
 */
@Serializable
enum class Timeframe(val millis: Long, val label: String) {
    M1(60_000L, "1m"),
    M5(5 * 60_000L, "5m"),
    M15(15 * 60_000L, "15m"),
    M30(30 * 60_000L, "30m"),
    H1(60 * 60_000L, "1h"),
    H2(2 * 60 * 60_000L, "2h"),
    H4(4 * 60 * 60_000L, "4h"),
    D1(24 * 60 * 60_000L, "1D"),
    W1(7 * 24 * 60 * 60_000L, "1W");

    /** Start (inclusive) of the bucket containing [timeMs]. */
    fun bucketStart(timeMs: Long): Long = when (this) {
        W1 -> {
            val date = Instant.ofEpochMilli(timeMs).atZone(ZoneOffset.UTC).toLocalDate()
            val sunday = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
            sunday.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        else -> Math.floorDiv(timeMs, millis) * millis
    }

    /** End (exclusive) of the bucket containing [timeMs]. */
    fun bucketEnd(timeMs: Long): Long = bucketStart(timeMs) + millis
}
