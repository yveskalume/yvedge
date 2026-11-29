package dev.yveskalume.yvedge.server

import dev.yveskalume.yvedge.server.calendar.CalendarService
import dev.yveskalume.yvedge.server.calendar.CalendarStore
import dev.yveskalume.yvedge.server.calendar.EconomicCalendarProvider
import dev.yveskalume.yvedge.server.calendar.ForexFactoryWeeklyProvider
import dev.yveskalume.yvedge.server.data.DukascopyProvider
import dev.yveskalume.yvedge.server.data.HistoricalDataProvider
import dev.yveskalume.yvedge.server.data.ImportJobs
import dev.yveskalume.yvedge.server.db.BarStore
import dev.yveskalume.yvedge.server.db.Database
import dev.yveskalume.yvedge.server.db.InstrumentStore
import dev.yveskalume.yvedge.server.db.KeyValueStore
import dev.yveskalume.yvedge.server.db.ReplayStore
import dev.yveskalume.yvedge.server.db.TradeStore
import dev.yveskalume.yvedge.server.live.CommandLineKeychain
import dev.yveskalume.yvedge.server.live.CredentialStore
import dev.yveskalume.yvedge.server.live.FileCredentialStore
import dev.yveskalume.yvedge.server.live.HttpTelegramSender
import dev.yveskalume.yvedge.server.live.HttpTokenExchanger
import dev.yveskalume.yvedge.server.live.LiveController
import dev.yveskalume.yvedge.server.live.LiveMarketService
import dev.yveskalume.yvedge.server.live.LiveTradesService
import dev.yveskalume.yvedge.server.live.NotificationCenter
import dev.yveskalume.yvedge.server.live.ScannerService
import dev.yveskalume.yvedge.server.live.TelegramSender
import dev.yveskalume.yvedge.server.live.TokenExchanger
import dev.yveskalume.yvedge.server.paper.PaperTradingService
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
    credentialStore: CredentialStore? = null,
    telegram: TelegramSender = HttpTelegramSender(),
    tokenExchanger: TokenExchanger = HttpTokenExchanger(),
    calendarProviders: List<EconomicCalendarProvider> = listOf(ForexFactoryWeeklyProvider()),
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
    val calendar = CalendarService(CalendarStore(db), settings, calendarProviders, scope)
    val backtests = BacktestService(instruments, bars, db, trades, scope, calendar.store)

    // Live market (Phase 5): read-only data and decision support, never order execution.
    val credentials: CredentialStore = credentialStore ?: CommandLineKeychain.detect() ?: FileCredentialStore(dataDir.resolve("credentials.json"))
    val live = LiveMarketService(bars, scope)
    val liveTrades = LiveTradesService(db, instruments, trades) { scannerSettingsCurrency() }
    val notifications = NotificationCenter(db, credentials, telegram) { scanner.settings().telegramChatId }
    val scanner: ScannerService = ScannerService(db, settings, instruments, bars, live, backtests, notifications, { liveTrades.realisedToday(it) }) { calendar.store.around(it) }
    val liveController = LiveController(settings, credentials, instruments, bars, live, scope, tokenExchanger)
    // Live paper trading: simulated execution on live minutes, journalled as source "paper".
    val paper = PaperTradingService(db, instruments, bars, live, backtests, trades, notifications) { calendar.store.around(it) }

    private fun scannerSettingsCurrency() = scanner.settings().accountCurrency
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
