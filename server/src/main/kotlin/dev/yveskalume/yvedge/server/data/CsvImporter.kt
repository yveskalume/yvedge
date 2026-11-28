package dev.yveskalume.yvedge.server.data

import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.MarketBar
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Serializable
data class CsvParseResult(
    val bars: List<MarketBar>,
    val skippedLines: Int,
    val errors: List<String>,
    val detectedFormat: String,
)

/**
 * Parses M1 OHLC CSV files. Supported layouts (header optional, `,` `;` or tab separated):
 * - `time,open,high,low,close[,volume]` with ISO-8601, epoch seconds/milliseconds,
 *   `yyyy-MM-dd HH:mm[:ss]`, `yyyy.MM.dd HH:mm[:ss]` or `dd.MM.yyyy HH:mm:ss[.SSS]` times
 * - MetaTrader exports: `date,time,open,high,low,close,volume`
 * - Optional ask columns named `ask_open`, `ask_high`, `ask_low`, `ask_close` (bid columns may be
 *   prefixed `bid_`).
 *
 * Times without an offset are interpreted in [zone] (default UTC) and stored in UTC.
 */
object CsvImporter {
    private val localFormats = listOf(
        "yyyy-MM-dd HH:mm:ss.SSS", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm",
        "yyyy.MM.dd HH:mm:ss", "yyyy.MM.dd HH:mm",
        "dd.MM.yyyy HH:mm:ss.SSS", "dd.MM.yyyy HH:mm:ss", "dd.MM.yyyy HH:mm",
        "yyyyMMdd HHmmss", "yyyyMMdd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm",
    ).map { DateTimeFormatter.ofPattern(it) }

    fun parse(text: String, zone: ZoneId = ZoneId.of("UTC"), maxErrors: Int = 50): CsvParseResult {
        val lines = text.lineSequence().map { it.trim().removePrefix("﻿") }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return CsvParseResult(emptyList(), 0, listOf("The file is empty"), "empty")
        val sep = listOf(',', ';', '\t').maxBy { s -> lines.first().count { it == s } }
        val first = lines.first().split(sep).map { it.trim().trim('"').lowercase() }
        val hasHeader = first.any { cell -> cell.any { it.isLetter() } && cell.toDoubleOrNull() == null && !looksLikeDate(cell) }

        val layout = (if (hasHeader) headerLayout(first) else positionalLayout(lines.first().split(sep).map { it.trim().trim('"') }))
            ?: return CsvParseResult(emptyList(), lines.size, listOf("Could not recognise the column layout. Expected time, open, high, low, close[, volume]."), "unknown")

        val bars = ArrayList<MarketBar>(lines.size)
        val errors = mutableListOf<String>()
        var skipped = 0
        val dataLines = if (hasHeader) lines.drop(1) else lines
        dataLines.forEachIndexed { idx, line ->
            val lineNo = idx + (if (hasHeader) 2 else 1)
            val cells = line.split(sep).map { it.trim().trim('"') }
            try {
                val time = parseTime(cells, layout, zone)
                fun num(i: Int?) = i?.let { cells.getOrNull(it)?.replace(",", ".")?.toDouble() ?: throw IllegalArgumentException("missing column ${it + 1}") }
                val bid = Candle(time, num(layout.open)!!, num(layout.high)!!, num(layout.low)!!, num(layout.close)!!, num(layout.volume) ?: 0.0)
                val ask = if (layout.askOpen != null) Candle(time, num(layout.askOpen)!!, num(layout.askHigh)!!, num(layout.askLow)!!, num(layout.askClose)!!, bid.volume) else null
                bars += MarketBar(bid, ask)
            } catch (e: Exception) {
                skipped++
                if (errors.size < maxErrors) errors += "Line $lineNo: ${e.message ?: e::class.simpleName}"
            }
        }
        return CsvParseResult(bars, skipped, errors, layout.description)
    }

    /** Returns an error message when the data is not M1 (the canonical stored resolution). */
    fun checkResolution(bars: List<MarketBar>): String? {
        if (bars.size < 10) return null
        val sorted = bars.map { it.time }.sorted()
        val deltas = sorted.zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
        val median = deltas.getOrNull(deltas.size / 2) ?: return null
        if (median > 60_000L) return "The file looks like ${median / 60_000}-minute data. Only M1 bars can be imported; higher timeframes are aggregated locally."
        if (sorted.any { it % 60_000L != 0L }) return "Some timestamps are not on whole minutes. M1 bars must start at hh:mm:00."
        return null
    }

    private data class Layout(
        val description: String,
        val dateTime: Int? = null, val date: Int? = null, val time: Int? = null,
        val open: Int, val high: Int, val low: Int, val close: Int, val volume: Int? = null,
        val askOpen: Int? = null, val askHigh: Int? = null, val askLow: Int? = null, val askClose: Int? = null,
    )

    private fun headerLayout(h: List<String>): Layout? {
        fun find(vararg names: String) = h.indexOfFirst { it.replace(" ", "_") in names }.takeIf { it >= 0 }
        val dt = find("time", "datetime", "date_time", "timestamp", "gmt_time", "local_time", "utc")
        val date = find("date", "day")
        val timeCol = if (date != null) h.indexOfFirst { it == "time" }.takeIf { it >= 0 && it != date } else null
        val open = find("open", "bid_open", "o", "bidopen") ?: return null
        val high = find("high", "bid_high", "h", "bidhigh") ?: return null
        val low = find("low", "bid_low", "l", "bidlow") ?: return null
        val close = find("close", "bid_close", "c", "bidclose") ?: return null
        val volume = find("volume", "vol", "tickvol", "tick_volume", "v")
        val ao = find("ask_open", "askopen"); val ah = find("ask_high", "askhigh"); val al = find("ask_low", "asklow"); val ac = find("ask_close", "askclose")
        val ask = listOf(ao, ah, al, ac).all { it != null }
        return when {
            date != null && timeCol != null -> Layout("header: date + time columns", date = date, time = timeCol, open = open, high = high, low = low, close = close, volume = volume,
                askOpen = ao.takeIf { ask }, askHigh = ah.takeIf { ask }, askLow = al.takeIf { ask }, askClose = ac.takeIf { ask })
            dt != null || date != null -> Layout("header: single time column", dateTime = dt ?: date, open = open, high = high, low = low, close = close, volume = volume,
                askOpen = ao.takeIf { ask }, askHigh = ah.takeIf { ask }, askLow = al.takeIf { ask }, askClose = ac.takeIf { ask })
            else -> null
        }
    }

    private fun positionalLayout(cells: List<String>): Layout? {
        val secondIsTime = cells.getOrNull(1)?.matches(Regex("\\d{1,2}:\\d{2}(:\\d{2})?")) == true
        return when {
            secondIsTime && cells.size >= 6 -> Layout("no header: date, time, open, high, low, close[, volume]", date = 0, time = 1, open = 2, high = 3, low = 4, close = 5, volume = if (cells.size > 6) 6 else null)
            cells.size >= 5 -> Layout("no header: time, open, high, low, close[, volume]", dateTime = 0, open = 1, high = 2, low = 3, close = 4, volume = if (cells.size > 5) 5 else null)
            else -> null
        }
    }

    private fun looksLikeDate(s: String) = s.firstOrNull()?.isDigit() == true && (s.contains('-') || s.contains('.') || s.contains(':'))

    private fun parseTime(cells: List<String>, l: Layout, zone: ZoneId): Long {
        val raw = if (l.dateTime != null) cells[l.dateTime] else "${cells[l.date!!]} ${cells[l.time!!]}"
        return parseTime(raw, zone)
    }

    fun parseTime(raw: String, zone: ZoneId): Long {
        val s = raw.trim()
        s.toLongOrNull()?.let { return if (it < 100_000_000_000L) it * 1000 else it }
        runCatching { return Instant.parse(s).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(s).toInstant().toEpochMilli() }
        val cleaned = s.removeSuffix(" GMT").removeSuffix(" UTC").removeSuffix("Z")
        val effectiveZone = if (cleaned != s) ZoneId.of("UTC") else zone
        for (f in localFormats) {
            runCatching { return LocalDateTime.parse(cleaned, f).atZone(effectiveZone).toInstant().toEpochMilli() }
        }
        runCatching { return LocalDate.parse(cleaned).atTime(LocalTime.MIDNIGHT).atZone(effectiveZone).toInstant().toEpochMilli() }
        throw IllegalArgumentException("unrecognised time '$raw'")
    }
}
