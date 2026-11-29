package dev.yveskalume.yvedge.server.calendar

import dev.yveskalume.yvedge.core.calendar.CalendarCoverage
import dev.yveskalume.yvedge.core.calendar.CalendarData
import dev.yveskalume.yvedge.core.calendar.EconomicEvent
import dev.yveskalume.yvedge.core.calendar.EventCategory
import dev.yveskalume.yvedge.core.calendar.Impact
import dev.yveskalume.yvedge.server.AppJson
import dev.yveskalume.yvedge.server.NotFoundException
import dev.yveskalume.yvedge.server.db.Database
import dev.yveskalume.yvedge.server.db.bind
import dev.yveskalume.yvedge.server.db.query
import dev.yveskalume.yvedge.server.db.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.util.UUID

/** Events from one calendar file or provider fetch, with the period and currencies it claims to cover completely. */
data class CalendarBatch(
    val source: String,
    val label: String,
    val from: Long,
    val to: Long,
    val currencies: List<String>,
    val minImpact: Impact,
    val events: List<EconomicEvent>,
)

@Serializable
data class CalendarImportResult(
    val coverage: CalendarCoverage,
    val inserted: Int,
    val duplicates: Int,
    val skipped: Int = 0,
    val errors: List<String> = emptyList(),
    val notes: List<String> = emptyList(),
)

/**
 * Economic events and the coverage of each import, in SQLite. Every event belongs to one import;
 * deleting an import removes its events and its coverage claim together, so the news filter never
 * trusts a period whose events are gone.
 */
class CalendarStore(private val db: Database) {
    @Volatile private var version = 0L
    @Volatile private var cached: Triple<Long, Long, CalendarData>? = null
    private val listSer = ListSerializer(String.serializer())

    fun imports(): List<CalendarCoverage> = db.read { c ->
        c.query("""SELECT i.*, (SELECT COUNT(*) FROM economic_events e WHERE e.import_id = i.id) AS n
            FROM calendar_imports i ORDER BY from_ms, imported_at""") { rs ->
            CalendarCoverage(rs.getString("id"), rs.getString("source"), rs.getString("label"), rs.getLong("from_ms"), rs.getLong("to_ms"),
                AppJson.decodeFromString(listSer, rs.getString("currencies")), Impact.valueOf(rs.getString("min_impact")), rs.getLong("imported_at"), rs.getInt("n"))
        }
    }

    /**
     * Stores a batch as a new import. With [replaceSameWindow], an earlier import from the same
     * source over the same period is replaced (a provider re-fetch updating released values).
     */
    fun save(batch: CalendarBatch, now: Long = System.currentTimeMillis(), replaceSameWindow: Boolean = false): CalendarImportResult {
        require(batch.to > batch.from) { "The covered period is empty" }
        require(batch.currencies.isNotEmpty()) { "No currencies covered" }
        val id = UUID.randomUUID().toString()
        var inserted = 0
        db.transaction { c ->
            if (replaceSameWindow) c.update("DELETE FROM calendar_imports WHERE source = ? AND from_ms = ? AND to_ms = ?", batch.source, batch.from, batch.to)
            c.update("INSERT INTO calendar_imports(id, source, label, from_ms, to_ms, currencies, min_impact, imported_at) VALUES (?,?,?,?,?,?,?,?)",
                id, batch.source, batch.label, batch.from, batch.to, AppJson.encodeToString(listSer, batch.currencies.distinct().sorted()), batch.minImpact.name, now)
            c.prepareStatement("""INSERT OR IGNORE INTO economic_events(import_id, time, currency, title, impact, category, all_day, actual, forecast, previous)
                VALUES (?,?,?,?,?,?,?,?,?,?)""").use { ps ->
                for (e in batch.events) {
                    ps.bind(arrayOf<Any?>(id, e.time, e.currency, e.title, e.impact.name, e.category.name, e.allDay, e.actual, e.forecast, e.previous))
                    inserted += ps.executeUpdate()
                }
            }
        }
        changed()
        val coverage = imports().first { it.id == id }
        return CalendarImportResult(coverage, inserted, batch.events.size - inserted)
    }

    fun delete(id: String) {
        val n = db.transaction { it.update("DELETE FROM calendar_imports WHERE id = ?", id) }
        if (n == 0) throw NotFoundException("Calendar import $id not found")
        changed()
    }

    /** Events with time in [from, to), optionally only some currencies and a minimum impact. */
    fun events(from: Long, to: Long, currencies: Collection<String>? = null, minImpact: Impact = Impact.LOW): List<EconomicEvent> = db.read { c ->
        c.query("""SELECT e.*, i.source FROM economic_events e JOIN calendar_imports i ON i.id = e.import_id
            WHERE e.time >= ? AND e.time < ? ORDER BY e.time, e.currency, e.title""", from, to) { rs ->
            EconomicEvent(rs.getLong("time"), rs.getString("currency"), rs.getString("title"), Impact.valueOf(rs.getString("impact")),
                EventCategory.valueOf(rs.getString("category")), rs.getInt("all_day") == 1, rs.getString("actual"), rs.getString("forecast"),
                rs.getString("previous"), rs.getString("import_id"), rs.getString("source"))
        }
    }.filter { (currencies == null || it.currency in currencies) && it.impact >= minImpact }

    /** Calendar for the news filter over [from, to) (padded by a day for blackout windows). */
    fun snapshot(from: Long, to: Long): CalendarData = CalendarData(events(from - DAY, to + DAY), imports())

    /** Snapshot around [now] for the live scanner, cached until the calendar changes or the hour moves on. */
    fun around(now: Long): CalendarData {
        val hour = now / HOUR
        cached?.let { (v, h, data) -> if (v == version && h == hour) return data }
        val data = snapshot(hour * HOUR - DAY, hour * HOUR + 3 * DAY)
        cached = Triple(version, hour, data)
        return data
    }

    private fun changed() { version++; cached = null }

    companion object {
        private const val HOUR = 3_600_000L
        private const val DAY = 86_400_000L
    }
}
