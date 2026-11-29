package dev.yveskalume.yvedge.server.db

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Thin JDBC wrapper around one SQLite file. SQLite serializes writers anyway, so a single
 * connection guarded by a lock keeps things simple and correct for a local single-user app.
 */
class Database(val path: Path) {
    private val lock = ReentrantLock()
    private val connection: Connection

    init {
        path.parent?.let { Files.createDirectories(it) }
        connection = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
        connection.createStatement().use {
            it.execute("PRAGMA journal_mode=WAL")
            it.execute("PRAGMA synchronous=NORMAL")
            it.execute("PRAGMA foreign_keys=ON")
        }
        migrate()
    }

    fun <T> read(block: (Connection) -> T): T = lock.withLock { block(connection) }

    fun <T> transaction(block: (Connection) -> T): T = lock.withLock {
        connection.autoCommit = false
        try {
            val r = block(connection)
            connection.commit()
            r
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    fun close() = lock.withLock { connection.close() }

    private fun migrate() {
        val current = read { c ->
            c.createStatement().use { s -> s.executeQuery("PRAGMA user_version").use { it.next(); it.getInt(1) } }
        }
        MIGRATIONS.forEachIndexed { index, sql ->
            val version = index + 1
            if (version > current) transaction { c ->
                c.createStatement().use { s -> sql.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach(s::execute) }
                c.createStatement().use { it.execute("PRAGMA user_version = $version") }
            }
        }
    }

    companion object {
        private val MIGRATIONS = listOf(
            """
            CREATE TABLE instruments (
                symbol TEXT PRIMARY KEY,
                spec TEXT NOT NULL
            );
            CREATE TABLE bars (
                symbol TEXT NOT NULL,
                time INTEGER NOT NULL,
                bo REAL NOT NULL, bh REAL NOT NULL, bl REAL NOT NULL, bc REAL NOT NULL,
                ao REAL, ah REAL, al REAL, ac REAL,
                volume REAL NOT NULL DEFAULT 0,
                source TEXT NOT NULL,
                PRIMARY KEY (symbol, time)
            ) WITHOUT ROWID;
            CREATE TABLE provider_days (
                provider TEXT NOT NULL,
                symbol TEXT NOT NULL,
                day TEXT NOT NULL,
                bars INTEGER NOT NULL,
                fetched_at INTEGER NOT NULL,
                PRIMARY KEY (provider, symbol, day)
            );
            CREATE TABLE replay_sessions (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                symbol TEXT NOT NULL,
                config TEXT NOT NULL,
                range_start INTEGER NOT NULL,
                range_end INTEGER NOT NULL,
                actions TEXT NOT NULL,
                cursor INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE TABLE trades (
                key TEXT PRIMARY KEY,
                source TEXT NOT NULL,
                source_id TEXT NOT NULL,
                symbol TEXT NOT NULL,
                entry_time INTEGER NOT NULL,
                exit_time INTEGER NOT NULL,
                data TEXT NOT NULL
            );
            CREATE INDEX trades_source ON trades(source, source_id);
            CREATE TABLE journal (
                trade_key TEXT PRIMARY KEY,
                notes TEXT NOT NULL DEFAULT '',
                tags TEXT NOT NULL DEFAULT '[]',
                followed_plan INTEGER,
                mistakes TEXT NOT NULL DEFAULT '',
                screenshots TEXT NOT NULL DEFAULT '[]',
                updated_at INTEGER NOT NULL
            );
            CREATE TABLE drawings (
                symbol TEXT PRIMARY KEY,
                data TEXT NOT NULL
            );
            CREATE TABLE settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE strategy_configs (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                strategy_id TEXT NOT NULL,
                params TEXT NOT NULL,
                notes TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE TABLE backtests (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                request TEXT NOT NULL,
                status TEXT NOT NULL,
                error TEXT,
                summary TEXT,
                result TEXT,
                created_at INTEGER NOT NULL,
                finished_at INTEGER
            )
            """.trimIndent(),
            """
            ALTER TABLE strategy_configs ADD COLUMN spec TEXT
            """.trimIndent(),
            """
            CREATE TABLE live_setups (
                id TEXT PRIMARY KEY,
                dedupe_key TEXT NOT NULL UNIQUE,
                created_at INTEGER NOT NULL,
                data TEXT NOT NULL
            );
            CREATE TABLE live_trades (
                id TEXT PRIMARY KEY,
                created_at INTEGER NOT NULL,
                data TEXT NOT NULL
            );
            CREATE TABLE notifications (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                time INTEGER NOT NULL,
                kind TEXT NOT NULL,
                title TEXT NOT NULL,
                body TEXT NOT NULL,
                setup_id TEXT,
                telegram TEXT
            )
            """.trimIndent(),
            """
            CREATE TABLE calendar_imports (
                id TEXT PRIMARY KEY,
                source TEXT NOT NULL,
                label TEXT NOT NULL,
                from_ms INTEGER NOT NULL,
                to_ms INTEGER NOT NULL,
                currencies TEXT NOT NULL,
                min_impact TEXT NOT NULL,
                imported_at INTEGER NOT NULL
            );
            CREATE TABLE economic_events (
                import_id TEXT NOT NULL REFERENCES calendar_imports(id) ON DELETE CASCADE,
                time INTEGER NOT NULL,
                currency TEXT NOT NULL,
                title TEXT NOT NULL,
                impact TEXT NOT NULL,
                category TEXT NOT NULL,
                all_day INTEGER NOT NULL DEFAULT 0,
                actual TEXT,
                forecast TEXT,
                previous TEXT,
                PRIMARY KEY (import_id, time, currency, title)
            );
            CREATE INDEX economic_events_time ON economic_events(time)
            """.trimIndent(),
            // Live paper trading: each account keeps the exact bars and commands it processed so it
            // can be rebuilt deterministically. These bars are never part of the market bar store.
            """
            CREATE TABLE paper_accounts (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                symbol TEXT NOT NULL,
                feed TEXT NOT NULL,
                provider TEXT NOT NULL,
                config TEXT NOT NULL,
                started_at INTEGER NOT NULL,
                created_at INTEGER NOT NULL
            );
            CREATE TABLE paper_bars (
                account_id TEXT NOT NULL REFERENCES paper_accounts(id) ON DELETE CASCADE,
                time INTEGER NOT NULL,
                bo REAL NOT NULL, bh REAL NOT NULL, bl REAL NOT NULL, bc REAL NOT NULL,
                ao REAL, ah REAL, al REAL, ac REAL,
                volume REAL NOT NULL DEFAULT 0,
                origin TEXT NOT NULL,
                PRIMARY KEY (account_id, time)
            ) WITHOUT ROWID;
            CREATE TABLE paper_actions (
                account_id TEXT NOT NULL REFERENCES paper_accounts(id) ON DELETE CASCADE,
                seq INTEGER NOT NULL,
                data TEXT NOT NULL,
                PRIMARY KEY (account_id, seq)
            )
            """.trimIndent(),
        )
    }
}

fun Connection.update(sql: String, vararg args: Any?): Int = prepareStatement(sql).use { ps -> ps.bind(args); ps.executeUpdate() }

fun <T> Connection.query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { ps ->
        ps.bind(args)
        ps.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
    }

fun PreparedStatement.bind(args: Array<out Any?>) {
    args.forEachIndexed { i, a ->
        when (a) {
            null -> setObject(i + 1, null)
            is Int -> setInt(i + 1, a)
            is Long -> setLong(i + 1, a)
            is Double -> setDouble(i + 1, a)
            is Boolean -> setInt(i + 1, if (a) 1 else 0)
            else -> setString(i + 1, a.toString())
        }
    }
}

fun ResultSet.getDoubleOrNull(column: String): Double? = getDouble(column).let { if (wasNull()) null else it }
