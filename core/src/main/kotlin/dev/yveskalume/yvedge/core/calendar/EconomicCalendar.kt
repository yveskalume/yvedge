package dev.yveskalume.yvedge.core.calendar

import dev.yveskalume.yvedge.core.market.Instrument
import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
enum class Impact { LOW, MEDIUM, HIGH }

/** Coarse event families the news filter can target. Assigned from the title when not given. */
@Serializable
enum class EventCategory { NFP, CPI, PPI, FOMC, RATE_DECISION, GDP, OTHER }

/**
 * One scheduled economic release. [time] is the scheduled release time (epoch ms UTC). Events
 * without an exact time (all-day, tentative, bank holidays) have [allDay] set, [time] at the
 * start of their day, and are never used to block entries.
 *
 * Actual values are informational only: the news filter uses the schedule (time, currency,
 * impact), never the released numbers.
 */
@Serializable
data class EconomicEvent(
    val time: Long,
    val currency: String,
    val title: String,
    val impact: Impact,
    val category: EventCategory,
    val allDay: Boolean = false,
    val actual: String? = null,
    val forecast: String? = null,
    val previous: String? = null,
    /** The import (calendar file or provider fetch) this event came from. */
    val importId: String = "",
    val source: String = "",
) {
    val key: String get() = "$time|$currency|${title.lowercase()}"
}

/**
 * A period for which a calendar source claims to list every event of [currencies] with impact
 * at or above [minImpact]. The news filter is only evaluated inside such periods; outside them,
 * "no event found" would not mean "no event happened".
 */
@Serializable
data class CalendarCoverage(
    val id: String,
    val source: String,
    val label: String,
    /** Covered period [from, to) in epoch ms UTC. */
    val from: Long,
    val to: Long,
    val currencies: List<String>,
    val minImpact: Impact,
    val importedAt: Long,
    val events: Int,
)

object EventClassifier {
    private fun rx(vararg p: String) = Regex(p.joinToString("|"), RegexOption.IGNORE_CASE)
    private val rules = listOf(
        EventCategory.NFP to rx("\\bnon[- ]?farm", "\\bNFP\\b"),
        EventCategory.FOMC to rx("\\bFOMC\\b", "federal funds rate", "fed interest rate"),
        EventCategory.RATE_DECISION to rx("rate decision", "rate statement", "\\binterest rate\\b", "\\bcash rate\\b", "\\bbank rate\\b", "refinancing rate",
            "deposit (facility )?rate", "\\bpolicy rate\\b", "overnight rate", "monetary policy (statement|decision)"),
        EventCategory.CPI to rx("\\bCPI\\b", "\\bHICP\\b", "consumer price"),
        EventCategory.PPI to rx("\\bPPI\\b", "producer price"),
        EventCategory.GDP to rx("\\bGDP\\b", "gross domestic product"),
    )

    fun category(title: String): EventCategory = rules.firstOrNull { it.second.containsMatchIn(title) }?.first ?: EventCategory.OTHER
}

@Serializable
enum class UnavailablePolicy {
    /** Take the entry and flag it: the filter could not be evaluated (default, keeps results comparable). */
    ALLOW_AND_FLAG,
    /** Skip entries whenever the filter cannot be evaluated (conservative). */
    SKIP_ENTRY,
}

/**
 * Excludes new entries from [minutesBefore] minutes before to [minutesAfter] minutes after each
 * matching scheduled event. An event matches when its impact is at least [minImpact] and, if
 * [categories] is not empty, its category is listed. Open positions are not touched.
 */
@Serializable
data class NewsFilterConfig(
    val enabled: Boolean = false,
    val minutesBefore: Int = 30,
    val minutesAfter: Int = 30,
    val minImpact: Impact = Impact.HIGH,
    val categories: List<EventCategory> = emptyList(),
    /** Currencies whose events matter; empty = the instrument's own calendar currencies (XAU/USD -> USD). */
    val currencies: List<String> = emptyList(),
    val whenUnavailable: UnavailablePolicy = UnavailablePolicy.ALLOW_AND_FLAG,
) {
    fun validate() {
        require(minutesBefore in 0..1440 && minutesAfter in 0..1440) { "News filter windows must be 0-1440 minutes" }
        require(minutesBefore + minutesAfter > 0) { "The news filter window is empty (0 minutes before and after)" }
        currencies.forEach { require(it.matches(Regex("[A-Z]{3}"))) { "Invalid currency '$it' in the news filter" } }
    }

    fun matches(e: EconomicEvent): Boolean =
        !e.allDay && e.impact >= minImpact && (categories.isEmpty() || e.category in categories)
}

@Serializable
enum class NewsStatus { DISABLED, CLEAR, BLOCKED, NOT_EVALUATED }

@Serializable
data class NewsCheck(
    val status: NewsStatus,
    val reason: String = "",
    /** The event causing a blackout, when [status] is BLOCKED. */
    val event: EconomicEvent? = null,
    val currencies: List<String> = emptyList(),
) {
    /** Whether a new entry must not be taken under [config]. */
    fun blocksEntry(config: NewsFilterConfig): Boolean =
        status == NewsStatus.BLOCKED || (status == NewsStatus.NOT_EVALUATED && config.whenUnavailable == UnavailablePolicy.SKIP_ENTRY)
}

/** In-memory calendar used by the backtester and the live scanner. Pure and thread-safe once built. */
class CalendarData(events: List<EconomicEvent>, val coverage: List<CalendarCoverage>) {
    /** Timed events sorted by time, duplicates across imports removed. */
    val events: List<EconomicEvent> = events.distinctBy { it.key }.sortedWith(compareBy({ it.time }, { it.currency }, { it.title }))
    private val times = LongArray(this.events.size) { this.events[it].time }

    /** Events with time in [from, to), in time order. */
    fun between(from: Long, to: Long): List<EconomicEvent> {
        val a = lowerBound(from)
        val b = lowerBound(to)
        return events.subList(a, maxOf(a, b))
    }

    private fun lowerBound(t: Long): Int {
        var lo = 0; var hi = times.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (times[mid] < t) lo = mid + 1 else hi = mid }
        return lo
    }

    /**
     * Whether a new entry at [time] on [instrument] falls in a blackout. Uses only the event
     * schedule, which is published in advance, so looking at events after [time] is not
     * look-ahead. Coverage must include the whole window [time - after, time + before] for each
     * currency, otherwise the result is NOT_EVALUATED (unless a known event already blocks).
     */
    fun check(time: Long, config: NewsFilterConfig, instrument: Instrument): NewsCheck {
        if (!config.enabled) return NewsCheck(NewsStatus.DISABLED, "News filter disabled")
        val currencies = NewsFilter.currencies(config, instrument)
        if (currencies.isEmpty()) {
            return NewsCheck(NewsStatus.NOT_EVALUATED, "No calendar currency for ${instrument.symbol}; set the filter's currencies explicitly")
        }
        val before = config.minutesBefore * MINUTE
        val after = config.minutesAfter * MINUTE
        // Blackout of event E is [E - before, E + after): time is inside when E in (time - after, time + before].
        val blocking = between(time - after + 1, time + before + 1).firstOrNull { it.currency in currencies && config.matches(it) }
        if (blocking != null) {
            return NewsCheck(NewsStatus.BLOCKED, NewsFilter.describe(blocking, config), blocking, currencies)
        }
        val missing = currencies.filterNot { covered(it, time - after, time + before, config.minImpact) }
        if (missing.isNotEmpty()) {
            return NewsCheck(NewsStatus.NOT_EVALUATED,
                "No economic calendar data for ${missing.joinToString()} covering ${NewsFilter.fmt(time - after)} to ${NewsFilter.fmt(time + before)} UTC", null, currencies)
        }
        return NewsCheck(NewsStatus.CLEAR, "No matching event within ${config.minutesBefore} min before / ${config.minutesAfter} min after", null, currencies)
    }

    /** Whether [currency] is covered for impact [minImpact] over the closed interval [from, to]. */
    fun covered(currency: String, from: Long, to: Long, minImpact: Impact = Impact.HIGH): Boolean {
        val merged = merged(currency, minImpact)
        return merged.any { it.first <= from && to < it.second }
    }

    /** Share (0..100) of [from, to) covered for every one of [currencies]. */
    fun coveredPercent(currencies: List<String>, from: Long, to: Long, minImpact: Impact): Double {
        if (to <= from || currencies.isEmpty()) return 0.0
        // Intersection of the merged coverage of each currency, clipped to the window.
        var acc: List<Pair<Long, Long>> = listOf(from to to)
        for (c in currencies) {
            val m = merged(c, minImpact)
            acc = acc.flatMap { (a, b) -> m.mapNotNull { (x, y) -> val lo = maxOf(a, x); val hi = minOf(b, y); if (lo < hi) lo to hi else null } }
        }
        return acc.sumOf { it.second - it.first } * 100.0 / (to - from)
    }

    private fun merged(currency: String, minImpact: Impact): List<Pair<Long, Long>> {
        val ranges = coverage.filter { currency in it.currencies && it.minImpact <= minImpact }.map { it.from to it.to }.sortedBy { it.first }
        val out = mutableListOf<Pair<Long, Long>>()
        for (r in ranges) {
            val last = out.lastOrNull()
            if (last != null && r.first <= last.second) out[out.size - 1] = last.first to maxOf(last.second, r.second) else out += r
        }
        return out
    }

    companion object {
        val EMPTY = CalendarData(emptyList(), emptyList())
        private const val MINUTE = 60_000L
    }
}

object NewsFilter {
    /** Currencies an economic calendar lists events for. Metals (XAU, XAG) have none of their own. */
    val CALENDAR_CURRENCIES = listOf("USD", "EUR", "GBP", "JPY", "CHF", "CAD", "AUD", "NZD", "CNY")

    fun currencies(config: NewsFilterConfig, instrument: Instrument): List<String> =
        config.currencies.ifEmpty { listOf(instrument.baseCurrency, instrument.quoteCurrency).filter { it in CALENDAR_CURRENCIES }.distinct() }

    fun describe(e: EconomicEvent, c: NewsFilterConfig): String =
        "${e.impact.name.lowercase().replaceFirstChar { it.uppercase() }}-impact ${e.currency} ${e.title} at ${fmt(e.time)} UTC " +
            "(no entries from ${c.minutesBefore} min before to ${c.minutesAfter} min after)"

    fun fmt(t: Long): String = Instant.ofEpochMilli(t).toString().take(16).replace('T', ' ')
}
