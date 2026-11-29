package dev.yveskalume.yvedge.server.calendar

import dev.yveskalume.yvedge.core.calendar.EconomicEvent
import dev.yveskalume.yvedge.core.calendar.EventCategory
import dev.yveskalume.yvedge.core.calendar.EventClassifier
import dev.yveskalume.yvedge.core.calendar.Impact
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

data class CalendarParseResult(
    val events: List<EconomicEvent>,
    val skipped: Int,
    val errors: List<String>,
    val notes: List<String>,
)

/**
 * Parses economic calendar CSV files. A header row is required; columns are matched by name
 * (case-insensitive, `,` `;` or tab separated, double quotes for fields containing separators):
 *
 * - time: one `datetime` / `timestamp` / `time` column (ISO-8601 with offset, or a local
 *   `yyyy-MM-dd HH:mm[:ss]`), or separate `date` and `time` columns. Times like `8:30am`,
 *   `All Day` or `Tentative` are accepted; the last two mark the event as having no exact time.
 * - currency (or `country`, `ccy`): ISO code (USD) or a common country code/name (US, Euro Zone).
 * - impact (or `importance`): high/medium/low, H/M/L, 3/2/1; `holiday` and `non-economic` are low.
 * - event (or `title`, `name`).
 * - optional: category, actual, forecast (or consensus), previous (or prior).
 *
 * Local times are interpreted in [zone]. Dates with slashes or dashes and the year last are read
 * month-first unless a first component above 12 shows the file is day-first.
 */
object CalendarCsv {
    private val countryToCurrency = mapOf(
        "US" to "USD", "USA" to "USD", "UNITED STATES" to "USD", "EU" to "EUR", "EZ" to "EUR", "EMU" to "EUR", "EUROZONE" to "EUR", "EURO ZONE" to "EUR", "EURO AREA" to "EUR",
        "DE" to "EUR", "GERMANY" to "EUR", "FR" to "EUR", "FRANCE" to "EUR", "IT" to "EUR", "ITALY" to "EUR", "ES" to "EUR", "SPAIN" to "EUR",
        "UK" to "GBP", "GB" to "GBP", "UNITED KINGDOM" to "GBP", "JP" to "JPY", "JAPAN" to "JPY", "CH" to "CHF", "SWITZERLAND" to "CHF",
        "CA" to "CAD", "CANADA" to "CAD", "AU" to "AUD", "AUSTRALIA" to "AUD", "NZ" to "NZD", "NEW ZEALAND" to "NZD", "CN" to "CNY", "CHINA" to "CNY",
    )
    private val clock12 = DateTimeFormatter.ofPattern("h:mma", Locale.ENGLISH)
    private val clock12s = DateTimeFormatter.ofPattern("h:mm:ssa", Locale.ENGLISH)

    fun parse(text: String, zone: ZoneId = ZoneOffset.UTC, source: String = "csv", maxErrors: Int = 50): CalendarParseResult {
        val lines = text.lineSequence().map { it.removePrefix("﻿").trimEnd('\r') }.filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return CalendarParseResult(emptyList(), 0, listOf("The file is empty"), emptyList())
        val sep = listOf(',', ';', '\t').maxBy { s -> lines.first().count { it == s } }
        val header = split(lines.first(), sep).map { it.trim().lowercase().replace(Regex("[^a-z]+"), "_").trim('_') }
        fun col(vararg names: String) = header.indexOfFirst { it in names }.takeIf { it >= 0 }
        val dateTimeCol = col("datetime", "date_time", "timestamp", "time_utc", "datetime_utc", "gmt_time")
        val dateCol = col("date", "day")
        val timeCol = col("time")
        val currencyCol = col("currency", "ccy", "cur", "country")
        val impactCol = col("impact", "importance", "volatility", "impact_level")
        val titleCol = col("event", "title", "name", "event_name")
        val missing = listOfNotNull(
            "time (datetime, or date and time)".takeIf { dateTimeCol == null && dateCol == null && timeCol == null },
            "currency".takeIf { currencyCol == null }, "impact".takeIf { impactCol == null }, "event".takeIf { titleCol == null },
        )
        if (missing.isNotEmpty()) return CalendarParseResult(emptyList(), lines.size - 1, listOf("Missing column(s): ${missing.joinToString()}. Found: ${header.joinToString()}"), emptyList())
        val categoryCol = col("category", "type")
        val actualCol = col("actual")
        val forecastCol = col("forecast", "consensus", "expected")
        val previousCol = col("previous", "prior")

        val rows = lines.drop(1).map { split(it, sep).map(String::trim) }
        val notes = mutableListOf<String>()
        // Date order of d/m/y-style dates, decided once for the whole file.
        val dateValues = rows.mapNotNull { r -> (dateCol ?: dateTimeCol ?: timeCol)?.let { r.getOrNull(it) } }
        val dayFirst = detectDayFirst(dateValues, notes)

        val events = mutableListOf<EconomicEvent>()
        val errors = mutableListOf<String>()
        var skipped = 0
        rows.forEachIndexed { idx, cells ->
            try {
                fun cell(i: Int?) = i?.let { cells.getOrNull(it) }?.takeIf { it.isNotEmpty() }
                val (time, allDay) = when {
                    dateTimeCol != null -> parseDateTime(cell(dateTimeCol) ?: error("missing time"), zone, dayFirst)
                    dateCol != null -> parseDateAndTime(cell(dateCol) ?: error("missing date"), cell(timeCol), zone, dayFirst)
                    else -> parseDateTime(cell(timeCol) ?: error("missing time"), zone, dayFirst)
                }
                val currency = currency(cell(currencyCol) ?: error("missing currency"))
                val (impact, holiday) = impact(cell(impactCol) ?: error("missing impact"))
                val title = cell(titleCol) ?: error("missing event name")
                val category = cell(categoryCol)?.let { c -> EventCategory.entries.firstOrNull { it.name.equals(c.replace(' ', '_'), true) } } ?: EventClassifier.category(title)
                events += EconomicEvent(time, currency, title, impact, category, allDay || holiday, cell(actualCol), cell(forecastCol), cell(previousCol), source = source)
            } catch (e: Exception) {
                skipped++
                if (errors.size < maxErrors) errors += "Line ${idx + 2}: ${e.message ?: e::class.simpleName}"
            }
        }
        return CalendarParseResult(events, skipped, errors, notes)
    }

    /** Splits one CSV line, honouring double quotes ("" is an escaped quote). */
    fun split(line: String, sep: Char): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                quoted && ch == '"' && line.getOrNull(i + 1) == '"' -> { sb.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                ch == sep && !quoted -> { out += sb.toString(); sb.clear() }
                else -> sb.append(ch)
            }
            i++
        }
        out += sb.toString()
        return out
    }

    /** Impact level and whether it marks a non-timed event (holiday). */
    private fun impact(raw: String): Pair<Impact, Boolean> {
        val s = raw.trim().lowercase()
        return when {
            s in setOf("h", "3", "red", "high") || s.startsWith("high") -> Impact.HIGH to false
            s in setOf("m", "2", "orange", "medium", "med", "moderate") || s.startsWith("medium") -> Impact.MEDIUM to false
            s in setOf("l", "1", "yellow", "low") || s.startsWith("low") -> Impact.LOW to false
            s in setOf("holiday", "bank holiday") -> Impact.LOW to true
            s in setOf("non-economic", "none", "0", "gray", "grey") -> Impact.LOW to false
            else -> throw IllegalArgumentException("unknown impact '$raw' (use high, medium or low)")
        }
    }

    private fun currency(raw: String): String {
        val s = raw.trim().uppercase()
        countryToCurrency[s]?.let { return it }
        if (s.matches(Regex("[A-Z]{3}"))) return s
        throw IllegalArgumentException("unknown currency '$raw' (use an ISO code such as USD)")
    }

    private val numericDate = Regex("""^(\d{1,2})[/\-.](\d{1,2})[/\-.](\d{4})""")

    private fun detectDayFirst(values: List<String>, notes: MutableList<String>): Boolean {
        val parts = values.mapNotNull { numericDate.find(it.trim())?.groupValues }.map { it[1].toInt() to it[2].toInt() }
        if (parts.isEmpty()) return false
        return when {
            parts.any { it.first > 12 } -> { notes += "Dates read as day/month/year."; true }
            parts.any { it.second > 12 } -> { notes += "Dates read as month/day/year."; false }
            else -> { notes += "Dates were ambiguous (day and month both 12 or less); read as month/day/year."; false }
        }
    }

    private fun parseDateTime(raw: String, zone: ZoneId, dayFirst: Boolean): Pair<Long, Boolean> {
        val s = raw.trim()
        runCatching { return Instant.parse(s).toEpochMilli() to false }
        runCatching { return OffsetDateTime.parse(s).toInstant().toEpochMilli() to false }
        s.toLongOrNull()?.let { return (if (it < 100_000_000_000L) it * 1000 else it) to false }
        val m = Regex("""^(\S+)[ T](.+)$""").find(s) ?: return parseDateAndTime(s, null, zone, dayFirst)
        return parseDateAndTime(m.groupValues[1], m.groupValues[2], zone, dayFirst)
    }

    private fun parseDateAndTime(dateRaw: String, timeRaw: String?, zone: ZoneId, dayFirst: Boolean): Pair<Long, Boolean> {
        val date = parseDate(dateRaw.trim(), dayFirst)
        val t = timeRaw?.trim()?.removeSuffix("Z")?.removeSuffix(" UTC")?.removeSuffix(" GMT")
        val utc = t != null && t != timeRaw.trim()
        val z = if (utc) ZoneOffset.UTC else zone
        if (t.isNullOrEmpty() || t.lowercase() in setOf("all day", "allday", "tentative", "day 1", "day 2", "day 3", "tba", "-")) {
            return date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() to true
        }
        val time = parseTime(t)
        return LocalDateTime.of(date, time).atZone(z).toInstant().toEpochMilli() to false
    }

    private fun parseDate(s: String, dayFirst: Boolean): LocalDate {
        Regex("""^(\d{4})[-./](\d{1,2})[-./](\d{1,2})$""").find(s)?.groupValues?.let { return LocalDate.of(it[1].toInt(), it[2].toInt(), it[3].toInt()) }
        Regex("""^(\d{4})(\d{2})(\d{2})$""").find(s)?.groupValues?.let { return LocalDate.of(it[1].toInt(), it[2].toInt(), it[3].toInt()) }
        numericDate.find(s)?.takeIf { it.value == s }?.groupValues?.let {
            val a = it[1].toInt(); val b = it[2].toInt()
            return if (dayFirst) LocalDate.of(it[3].toInt(), b, a) else LocalDate.of(it[3].toInt(), a, b)
        }
        throw IllegalArgumentException("unrecognised date '$s'")
    }

    private fun parseTime(s: String): LocalTime {
        val compact = s.replace(" ", "").uppercase()
        runCatching { return LocalTime.parse(compact, clock12) }
        runCatching { return LocalTime.parse(compact, clock12s) }
        Regex("""^(\d{1,2}):(\d{2})(?::(\d{2})(?:\.\d+)?)?$""").find(s)?.groupValues?.let {
            return LocalTime.of(it[1].toInt(), it[2].toInt(), it[3].ifEmpty { "0" }.toInt())
        }
        throw IllegalArgumentException("unrecognised time '$s'")
    }
}
