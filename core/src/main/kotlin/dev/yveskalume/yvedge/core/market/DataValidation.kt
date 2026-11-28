package dev.yveskalume.yvedge.core.market

import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset

@Serializable
enum class IssueSeverity { ERROR, WARNING }

@Serializable
data class DataIssue(val time: Long, val severity: IssueSeverity, val message: String)

@Serializable
data class DataGap(
    /** Open time of the last bar before the gap. */
    val after: Long,
    /** Open time of the first bar after the gap. */
    val before: Long,
    val missingMinutes: Long,
    /** True when the gap falls in the usual weekend closure and is expected, not missing data. */
    val expectedClosure: Boolean,
)

@Serializable
data class ValidationReport(
    val barCount: Int,
    val issues: List<DataIssue>,
    val gaps: List<DataGap>,
) {
    val hasErrors: Boolean get() = issues.any { it.severity == IssueSeverity.ERROR }
}

object DataValidator {
    /**
     * Validates M1 bars. Bars must already be sorted; duplicates and disorder are reported.
     *
     * Gap classification is heuristic: a gap that starts Friday >= 19:00 UTC and ends Sunday or
     * Monday before 02:00 UTC is classified as the expected weekend closure. Everything else
     * longer than [minGapMinutes] is reported as possibly missing data.
     */
    fun validate(bars: List<MarketBar>, minGapMinutes: Long = 5): ValidationReport {
        val issues = mutableListOf<DataIssue>()
        val gaps = mutableListOf<DataGap>()
        var prev: MarketBar? = null
        for (bar in bars) {
            checkBar(bar, issues)
            val p = prev
            if (p != null) {
                when {
                    bar.time == p.time -> issues += DataIssue(bar.time, IssueSeverity.ERROR, "Duplicate bar")
                    bar.time < p.time -> issues += DataIssue(bar.time, IssueSeverity.ERROR, "Bar out of chronological order")
                    else -> {
                        val missing = (bar.time - p.time) / Timeframe.M1.millis - 1
                        if (missing >= minGapMinutes) {
                            gaps += DataGap(p.time, bar.time, missing, isWeekendClosure(p.time, bar.time))
                        }
                    }
                }
            }
            prev = bar
        }
        return ValidationReport(bars.size, issues, gaps)
    }

    private fun checkBar(bar: MarketBar, issues: MutableList<DataIssue>) {
        if (bar.time % Timeframe.M1.millis != 0L) {
            issues += DataIssue(bar.time, IssueSeverity.ERROR, "Timestamp is not aligned to a whole minute")
        }
        checkCandle(bar.bid, "bid", issues)
        bar.ask?.let { ask ->
            checkCandle(ask, "ask", issues)
            if (ask.close < bar.bid.close || ask.open < bar.bid.open) {
                issues += DataIssue(bar.time, IssueSeverity.WARNING, "Ask below bid (negative spread)")
            }
        }
    }

    private fun checkCandle(c: Candle, side: String, issues: MutableList<DataIssue>) {
        val values = listOf(c.open, c.high, c.low, c.close)
        if (values.any { it.isNaN() || it.isInfinite() || it <= 0.0 }) {
            issues += DataIssue(c.time, IssueSeverity.ERROR, "Non-positive or invalid $side price")
            return
        }
        if (c.high < maxOf(c.open, c.close) || c.low > minOf(c.open, c.close) || c.low > c.high) {
            issues += DataIssue(c.time, IssueSeverity.ERROR, "Inconsistent $side OHLC (high/low do not contain open/close)")
        }
        if (c.volume < 0) issues += DataIssue(c.time, IssueSeverity.ERROR, "Negative volume")
    }

    fun isWeekendClosure(after: Long, before: Long): Boolean {
        val a = Instant.ofEpochMilli(after).atZone(ZoneOffset.UTC)
        val b = Instant.ofEpochMilli(before).atZone(ZoneOffset.UTC)
        val days = (before - after) / Timeframe.D1.millis
        val startsFridayEvening = a.dayOfWeek == DayOfWeek.FRIDAY && a.hour >= 19
        val endsSundayOrEarlyMonday = b.dayOfWeek == DayOfWeek.SUNDAY ||
            (b.dayOfWeek == DayOfWeek.MONDAY && b.hour < 2)
        return startsFridayEvening && endsSundayOrEarlyMonday && days <= 3
    }
}

/** Removes exact duplicates (same timestamp) keeping the first occurrence, and sorts. */
fun deduplicate(bars: List<MarketBar>): Pair<List<MarketBar>, Int> {
    val seen = HashSet<Long>(bars.size * 2)
    val out = ArrayList<MarketBar>(bars.size)
    for (b in bars.sortedBy { it.time }) if (seen.add(b.time)) out += b
    return out to (bars.size - out.size)
}
