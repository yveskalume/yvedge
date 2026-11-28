package dev.yveskalume.yvedge.server

import dev.yveskalume.yvedge.server.data.DukascopyProvider
import dev.yveskalume.yvedge.server.data.HistoricalDataProvider
import dev.yveskalume.yvedge.server.data.ImportJobs
import dev.yveskalume.yvedge.server.db.BarStore
import dev.yveskalume.yvedge.server.db.Database
import dev.yveskalume.yvedge.server.db.InstrumentStore
import dev.yveskalume.yvedge.server.db.KeyValueStore
import dev.yveskalume.yvedge.server.db.ReplayStore
import dev.yveskalume.yvedge.server.db.TradeStore
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.nio.file.Path
import java.nio.file.Paths

/** Wiring of the application's services. No DI framework: plain constructor injection. */
class AppContext(
    dataDir: Path,
    providers: List<HistoricalDataProvider> = listOf(DukascopyProvider()),
) {
    val db = Database(dataDir.resolve("yvedge.db"))
    val instruments = InstrumentStore(db)
    val bars = BarStore(db)
    val replays = ReplayStore(db)
    val trades = TradeStore(db)
    val drawings = KeyValueStore(db, "drawings", "symbol", "data")
    val settings = KeyValueStore(db, "settings", "key", "value")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val imports = ImportJobs(scope, bars, providers)
    val replayService = ReplayService(instruments, bars, replays, trades)
    val backtests = BacktestService(instruments, bars, db, trades, scope)
}

fun main() {
    val port = System.getenv("YVEDGE_PORT")?.toIntOrNull() ?: 8787
    // Bind to loopback only: there is no authentication in this version.
    val host = System.getenv("YVEDGE_HOST") ?: "127.0.0.1"
    val dataDir = Paths.get(System.getenv("YVEDGE_DATA") ?: "data")
    val ctx = AppContext(dataDir)
    println("YvEdge running at http://$host:$port  (data: ${dataDir.toAbsolutePath()})")
    embeddedServer(Netty, port = port, host = host) { module(ctx) }.start(wait = true)
}
