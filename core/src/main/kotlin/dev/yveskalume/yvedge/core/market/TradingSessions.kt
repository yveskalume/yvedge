package dev.yveskalume.yvedge.core.market

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * A market session defined in its own local time zone, so daylight saving time is handled by the
 * time-zone rules rather than by fixed UTC offsets.
 */
@Serializable
data class MarketSession(
    val name: String,
    val zone: String,
    val open: String,
    val close: String,
) {
    fun contains(timeMs: Long): Boolean {
        val local = Instant.ofEpochMilli(timeMs).atZone(ZoneId.of(zone))
        if (local.dayOfWeek.value >= 6) return false
        val t = local.toLocalTime()
        val o = LocalTime.parse(open)
        val c = LocalTime.parse(close)
        return if (o < c) t >= o && t < c else t >= o || t < c
    }

    /**
     * Occurrences of this session overlapping [from, to), as UTC instants. Each occurrence opens
     * at [open] local time on a local weekday, so its UTC times move with daylight saving time.
     */
    fun intervals(from: Long, to: Long): List<SessionInterval> {
        val z = ZoneId.of(zone)
        val o = LocalTime.parse(open)
        val c = LocalTime.parse(close)
        val first = Instant.ofEpochMilli(from).atZone(z).toLocalDate().minusDays(1)
        val last = Instant.ofEpochMilli(to).atZone(z).toLocalDate()
        val out = mutableListOf<SessionInterval>()
        var d: LocalDate = first
        while (!d.isAfter(last)) {
            if (d.dayOfWeek.value < 6) {
                val start = d.atTime(o).atZone(z).toInstant().toEpochMilli()
                val end = (if (o < c) d else d.plusDays(1)).atTime(c).atZone(z).toInstant().toEpochMilli()
                if (end > from && start < to) out += SessionInterval(name, start, end)
            }
            d = d.plusDays(1)
        }
        return out
    }
}

@Serializable
data class SessionInterval(val name: String, val from: Long, val to: Long)

object TradingSessions {
    val ASIAN = MarketSession("Asian", "Asia/Tokyo", "09:00", "18:00")
    val LONDON = MarketSession("London", "Europe/London", "08:00", "17:00")
    val NEW_YORK = MarketSession("New York", "America/New_York", "08:00", "17:00")

    val DEFAULT = listOf(ASIAN, LONDON, NEW_YORK)

    /** Sessions active at [timeMs]. */
    fun active(timeMs: Long, sessions: List<MarketSession> = DEFAULT): List<MarketSession> = sessions.filter { it.contains(timeMs) }

    /** Sessions and their pairwise overlaps within [from, to), sorted by start. */
    fun timeline(from: Long, to: Long, sessions: List<MarketSession> = DEFAULT): List<SessionInterval> {
        val base = sessions.flatMap { it.intervals(from, to) }
        val overlaps = mutableListOf<SessionInterval>()
        for (i in base.indices) for (j in i + 1 until base.size) {
            val a = base[i]; val b = base[j]
            if (a.name == b.name) continue
            val lo = maxOf(a.from, b.from); val hi = minOf(a.to, b.to)
            if (lo < hi) overlaps += SessionInterval("${a.name}/${b.name} overlap", lo, hi)
        }
        return (base + overlaps).sortedWith(compareBy({ it.from }, { it.name }))
    }

    /** Display label, e.g. "London", "London/New York overlap" or "Off-session". */
    fun label(timeMs: Long, sessions: List<MarketSession> = DEFAULT): String {
        val a = active(timeMs, sessions)
        return when (a.size) {
            0 -> "Off-session"
            1 -> a[0].name
            else -> a.joinToString("/") { it.name } + " overlap"
        }
    }
}
