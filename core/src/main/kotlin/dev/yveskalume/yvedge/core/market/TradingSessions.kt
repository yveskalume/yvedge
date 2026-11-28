package dev.yveskalume.yvedge.core.market

import kotlinx.serialization.Serializable
import java.time.Instant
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
}

object TradingSessions {
    val ASIAN = MarketSession("Asian", "Asia/Tokyo", "09:00", "18:00")
    val LONDON = MarketSession("London", "Europe/London", "08:00", "17:00")
    val NEW_YORK = MarketSession("New York", "America/New_York", "08:00", "17:00")

    val DEFAULT = listOf(ASIAN, LONDON, NEW_YORK)

    /** Sessions active at [timeMs]. */
    fun active(timeMs: Long, sessions: List<MarketSession> = DEFAULT): List<MarketSession> = sessions.filter { it.contains(timeMs) }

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
