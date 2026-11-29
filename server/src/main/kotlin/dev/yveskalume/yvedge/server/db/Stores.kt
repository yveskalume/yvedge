package dev.yveskalume.yvedge.server.db

import dev.yveskalume.yvedge.core.execution.Trade
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.server.AppJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement

class InstrumentStore(private val db: Database) {
    init {
        db.transaction { c ->
            for (i in Instrument.DEFAULTS) {
                c.update("INSERT OR IGNORE INTO instruments(symbol, spec) VALUES (?, ?)", i.symbol, AppJson.encodeToString(Instrument.serializer(), i))
            }
        }
    }

    fun all(): List<Instrument> = db.read { c ->
        c.query("SELECT spec FROM instruments ORDER BY symbol") { AppJson.decodeFromString(Instrument.serializer(), it.getString(1)) }
    }

    fun get(symbol: String): Instrument? = all().firstOrNull { it.symbol == symbol }

    fun save(instrument: Instrument) = db.transaction { c ->
        c.update("INSERT INTO instruments(symbol, spec) VALUES (?, ?) ON CONFLICT(symbol) DO UPDATE SET spec = excluded.spec",
            instrument.symbol, AppJson.encodeToString(Instrument.serializer(), instrument))
    }
}

@Serializable
data class Coverage(val symbol: String, val bars: Long, val first: Long?, val last: Long?, val withAsk: Long, val sources: List<String>)

@Serializable
data class InsertResult(val inserted: Int, val duplicates: Int)

class BarStore(private val db: Database) {

    /** Inserts M1 bars; existing timestamps are kept and counted as duplicates. */
    fun insert(symbol: String, bars: List<MarketBar>, source: String): InsertResult = db.transaction { c ->
        var inserted = 0
        c.prepareStatement(
            "INSERT OR IGNORE INTO bars(symbol, time, bo, bh, bl, bc, ao, ah, al, ac, volume, source) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
        ).use { ps ->
            for (b in bars) {
                ps.bind(arrayOf<Any?>(symbol, b.time, b.bid.open, b.bid.high, b.bid.low, b.bid.close,
                    b.ask?.open, b.ask?.high, b.ask?.low, b.ask?.close, b.bid.volume, source))
                inserted += ps.executeUpdate()
            }
        }
        InsertResult(inserted, bars.size - inserted)
    }

    /** M1 bars with open time in [from, to). */
    fun load(symbol: String, from: Long, to: Long): List<MarketBar> = db.read { c ->
        c.query("SELECT * FROM bars WHERE symbol = ? AND time >= ? AND time < ? ORDER BY time", symbol, from, to) { rs ->
            val t = rs.getLong("time")
            val v = rs.getDouble("volume")
            val bid = Candle(t, rs.getDouble("bo"), rs.getDouble("bh"), rs.getDouble("bl"), rs.getDouble("bc"), v)
            val ao = rs.getDoubleOrNull("ao")
            val ask = ao?.let { Candle(t, it, rs.getDouble("ah"), rs.getDouble("al"), rs.getDouble("ac"), v) }
            MarketBar(bid, ask)
        }
    }

    /** The open time of the [count]-th bar before [before] (or the first bar), for windowed loads. */
    fun timeBefore(symbol: String, before: Long, count: Int): Long? = db.read { c ->
        c.query("SELECT time FROM bars WHERE symbol = ? AND time < ? ORDER BY time DESC LIMIT 1 OFFSET ?", symbol, before, count - 1) { it.getLong(1) }.firstOrNull()
            ?: c.query("SELECT MIN(time) FROM bars WHERE symbol = ? AND time < ?", symbol, before) { rs -> rs.getLong(1).takeUnless { rs.wasNull() } }.firstOrNull()
    }

    /** Open time of the first bar at or after [time], if any. */
    fun timeAfter(symbol: String, time: Long): Long? = db.read { c ->
        c.query("SELECT MIN(time) FROM bars WHERE symbol = ? AND time >= ?", symbol, time) { rs -> rs.getLong(1).takeUnless { rs.wasNull() } }.firstOrNull()
    }

    /** Open time of the last stored bar, if any. */
    fun lastTime(symbol: String): Long? = db.read { c ->
        c.query("SELECT MAX(time) FROM bars WHERE symbol = ?", symbol) { rs -> rs.getLong(1).takeUnless { rs.wasNull() } }.firstOrNull()
    }

    fun coverage(symbol: String): Coverage = db.read { c ->
        c.query("SELECT COUNT(*), MIN(time), MAX(time), COUNT(ao) FROM bars WHERE symbol = ?", symbol) { rs ->
            val n = rs.getLong(1)
            Coverage(symbol, n, if (n > 0) rs.getLong(2) else null, if (n > 0) rs.getLong(3) else null, rs.getLong(4), emptyList())
        }.first().copy(sources = c.query("SELECT DISTINCT source FROM bars WHERE symbol = ?", symbol) { it.getString(1) })
    }

    fun delete(symbol: String, from: Long, to: Long): Int = db.transaction { c ->
        c.update("DELETE FROM provider_days WHERE symbol = ? AND day >= ? AND day < ?", symbol,
            java.time.Instant.ofEpochMilli(from).toString().take(10), java.time.Instant.ofEpochMilli(to).toString().take(10))
        c.update("DELETE FROM bars WHERE symbol = ? AND time >= ? AND time < ?", symbol, from, to)
    }

    fun providerDayDone(provider: String, symbol: String, day: String): Boolean = db.read { c ->
        c.query("SELECT 1 FROM provider_days WHERE provider = ? AND symbol = ? AND day = ?", provider, symbol, day) { 1 }.isNotEmpty()
    }

    fun markProviderDay(provider: String, symbol: String, day: String, bars: Int) = db.transaction { c ->
        c.update("INSERT OR REPLACE INTO provider_days(provider, symbol, day, bars, fetched_at) VALUES (?,?,?,?,?)",
            provider, symbol, day, bars, System.currentTimeMillis())
    }
}

@Serializable
data class StoredReplay(
    val id: String,
    val name: String,
    val symbol: String,
    val config: String,
    val rangeStart: Long,
    val rangeEnd: Long,
    val actions: String,
    val cursor: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

class ReplayStore(private val db: Database) {
    fun save(r: StoredReplay) = db.transaction { c ->
        c.update(
            """INSERT INTO replay_sessions(id, name, symbol, config, range_start, range_end, actions, cursor, created_at, updated_at)
               VALUES (?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(id) DO UPDATE SET name=excluded.name, actions=excluded.actions, cursor=excluded.cursor, updated_at=excluded.updated_at""",
            r.id, r.name, r.symbol, r.config, r.rangeStart, r.rangeEnd, r.actions, r.cursor, r.createdAt, r.updatedAt,
        )
    }

    fun all(): List<StoredReplay> = db.read { c -> c.query("SELECT * FROM replay_sessions ORDER BY updated_at DESC", map = ::row) }
    fun get(id: String): StoredReplay? = db.read { c -> c.query("SELECT * FROM replay_sessions WHERE id = ?", id, map = ::row).firstOrNull() }
    fun delete(id: String) = db.transaction { c -> c.update("DELETE FROM replay_sessions WHERE id = ?", id) }

    private fun row(rs: java.sql.ResultSet) = StoredReplay(
        rs.getString("id"), rs.getString("name"), rs.getString("symbol"), rs.getString("config"),
        rs.getLong("range_start"), rs.getLong("range_end"), rs.getString("actions"), rs.getInt("cursor"),
        rs.getLong("created_at"), rs.getLong("updated_at"),
    )
}

@Serializable
data class JournalEntry(
    val notes: String = "",
    val tags: List<String> = emptyList(),
    /** Whether the trader followed the strategy rules: separates strategy failures from execution mistakes. */
    val followedPlan: Boolean? = null,
    val mistakes: String = "",
    val screenshots: List<String> = emptyList(),
)

@Serializable
data class JournalTrade(
    val key: String,
    val source: String,
    val sourceId: String,
    val sourceName: String,
    val trade: Trade,
    val session: String,
    val journal: JournalEntry,
)

class TradeStore(private val db: Database) {
    /** Replaces all trades of one source (replay session or backtest) with [trades]. Journal notes survive. */
    fun replaceAll(source: String, sourceId: String, sourceName: String, trades: List<Trade>) = db.transaction { c ->
        c.update("DELETE FROM trades WHERE source = ? AND source_id = ?", source, sourceId)
        c.prepareStatement("INSERT INTO trades(key, source, source_id, symbol, entry_time, exit_time, data) VALUES (?,?,?,?,?,?,?)").use { ps ->
            for (t in trades) {
                ps.bind(arrayOf<Any?>(key(source, sourceId, t.id), source, sourceId, t.symbol, t.entryTime, t.exitTime,
                    AppJson.encodeToString(StoredTrade.serializer(), StoredTrade(sourceName, t))))
                ps.executeUpdate()
            }
        }
    }

    fun deleteSource(source: String, sourceId: String) = db.transaction { c ->
        c.update("DELETE FROM trades WHERE source = ? AND source_id = ?", source, sourceId)
    }

    fun list(symbol: String? = null, source: String? = null): List<JournalTrade> = db.read { c ->
        val where = buildList {
            if (symbol != null) add("t.symbol = ?")
            if (source != null) add("t.source = ?")
        }
        val sql = "SELECT t.*, j.notes, j.tags, j.followed_plan, j.mistakes, j.screenshots FROM trades t LEFT JOIN journal j ON j.trade_key = t.key" +
            (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")) + " ORDER BY t.exit_time DESC"
        c.query(sql, *listOfNotNull(symbol, source).toTypedArray()) { rs ->
            val stored = AppJson.decodeFromString(StoredTrade.serializer(), rs.getString("data"))
            val fp = rs.getInt("followed_plan").let { if (rs.wasNull()) null else it == 1 }
            JournalTrade(
                key = rs.getString("key"),
                source = rs.getString("source"),
                sourceId = rs.getString("source_id"),
                sourceName = stored.sourceName,
                trade = stored.trade,
                session = dev.yveskalume.yvedge.core.market.TradingSessions.label(stored.trade.entryTime),
                journal = JournalEntry(
                    notes = rs.getString("notes") ?: "",
                    tags = rs.getString("tags")?.let { AppJson.decodeFromString(ListSerializer(String.serializer()), it) } ?: emptyList(),
                    followedPlan = fp,
                    mistakes = rs.getString("mistakes") ?: "",
                    screenshots = rs.getString("screenshots")?.let { AppJson.decodeFromString(ListSerializer(String.serializer()), it) } ?: emptyList(),
                ),
            )
        }
    }

    fun saveJournal(key: String, entry: JournalEntry) = db.transaction { c ->
        c.update(
            """INSERT INTO journal(trade_key, notes, tags, followed_plan, mistakes, screenshots, updated_at) VALUES (?,?,?,?,?,?,?)
               ON CONFLICT(trade_key) DO UPDATE SET notes=excluded.notes, tags=excluded.tags, followed_plan=excluded.followed_plan,
               mistakes=excluded.mistakes, screenshots=excluded.screenshots, updated_at=excluded.updated_at""",
            key, entry.notes, AppJson.encodeToString(ListSerializer(String.serializer()), entry.tags), entry.followedPlan,
            entry.mistakes, AppJson.encodeToString(ListSerializer(String.serializer()), entry.screenshots), System.currentTimeMillis(),
        )
    }

    @Serializable
    private data class StoredTrade(val sourceName: String, val trade: Trade)

    companion object {
        fun key(source: String, sourceId: String, tradeId: Long) = "$source:$sourceId:$tradeId"
    }
}

class KeyValueStore(private val db: Database, private val table: String, private val keyColumn: String, private val valueColumn: String) {
    fun get(key: String): JsonElement? = db.read { c ->
        c.query("SELECT $valueColumn FROM $table WHERE $keyColumn = ?", key) { AppJson.parseToJsonElement(it.getString(1)) }.firstOrNull()
    }

    fun put(key: String, value: JsonElement) = db.transaction { c ->
        c.update("INSERT INTO $table($keyColumn, $valueColumn) VALUES (?, ?) ON CONFLICT($keyColumn) DO UPDATE SET $valueColumn = excluded.$valueColumn", key, value.toString())
    }

    fun all(): Map<String, JsonElement> = db.read { c ->
        c.query("SELECT $keyColumn, $valueColumn FROM $table") { it.getString(1) to AppJson.parseToJsonElement(it.getString(2)) }.toMap()
    }
}
