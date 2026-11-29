package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.execution.AccountSnapshot
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.calendar.CalendarData
import dev.yveskalume.yvedge.core.calendar.NewsFilterConfig
import dev.yveskalume.yvedge.core.calendar.NewsStatus
import dev.yveskalume.yvedge.core.calendar.UnavailablePolicy
import dev.yveskalume.yvedge.core.live.MarketCheck
import dev.yveskalume.yvedge.core.live.SetupRules
import dev.yveskalume.yvedge.core.live.SetupStatus
import dev.yveskalume.yvedge.core.live.TradeSetup
import dev.yveskalume.yvedge.core.live.TradingCalendar
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.risk.PositionSizer
import dev.yveskalume.yvedge.core.risk.SizingRequest
import dev.yveskalume.yvedge.core.strategy.Condition
import dev.yveskalume.yvedge.core.strategy.Decision
import dev.yveskalume.yvedge.core.strategy.RuleStrategySpec
import dev.yveskalume.yvedge.core.strategy.StrategyEvaluator
import dev.yveskalume.yvedge.server.AppJson
import dev.yveskalume.yvedge.server.BacktestService
import dev.yveskalume.yvedge.server.db.BarStore
import dev.yveskalume.yvedge.server.db.Database
import dev.yveskalume.yvedge.server.db.InstrumentStore
import dev.yveskalume.yvedge.server.db.KeyValueStore
import dev.yveskalume.yvedge.server.db.query
import dev.yveskalume.yvedge.server.db.update
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One strategy watched on some symbols. Either a saved configuration or a strategy with parameters. */
@Serializable
data class ScannerEntry(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val strategyId: String,
    val params: Map<String, Double> = emptyMap(),
    val rules: RuleStrategySpec? = null,
    val symbols: List<String>,
    val enabled: Boolean = true,
)

@Serializable
data class ScannerSettings(
    val enabled: Boolean = false,
    val entries: List<ScannerEntry> = emptyList(),
    val accountCurrency: String = "USD",
    /** Equity used to size setups; set it to your broker account's equity. */
    val equity: BigDecimalAsString = BigDecimal("10000"),
    val riskPercent: BigDecimalAsString = BigDecimal("0.5"),
    val leverage: BigDecimalAsString = BigDecimal("30"),
    val commissionPerLotPerSide: BigDecimalAsString = BigDecimal("3.50"),
    /** Days of stored M1 history each evaluation uses (indicator warm-up and state machines). */
    val lookbackDays: Int = 20,
    val expiryMinutes: Int = 30,
    val maxQuoteAgeSeconds: Int = 15,
    val maxSpreadMultiple: Double = 3.0,
    /** Absolute spread limits in price units by symbol (optional). */
    val maxSpread: Map<String, Double> = emptyMap(),
    val maxEntryDeviationR: Double = 0.5,
    /** Blocks new setups once realised losses of manual live trades today reach this % of equity. */
    val maxDailyLossPercent: BigDecimalAsString = BigDecimal("3"),
    val telegram: Boolean = false,
    val telegramChatId: String = "",
    /** Blocks setups around scheduled economic events (needs calendar data for the current period). */
    val newsFilter: NewsFilterConfig = NewsFilterConfig(),
)

/** What a strategy currently sees on a symbol, including why it is waiting. */
@Serializable
data class WatchRow(
    val entryId: String,
    val entryName: String,
    val symbol: String,
    val evaluatedAt: Long,
    val state: String,
    val conditions: List<Condition>,
)

/**
 * Live market scanner. Evaluates each enabled strategy when one of its entry-timeframe candles
 * closes, using only stored, closed bars up to that moment (the same engine as backtests).
 * Entry decisions become [TradeSetup]s sized from the scanner settings at the current executable
 * price and checked against the safety rules; confirmed setups are re-checked every second.
 */
class ScannerService(
    private val db: Database,
    private val settingsStore: KeyValueStore,
    private val instruments: InstrumentStore,
    private val bars: BarStore,
    private val live: LiveMarketService,
    private val backtests: BacktestService,
    private val notifications: NotificationCenter,
    private val dailyRealisedPnl: (Long) -> BigDecimal,
    /** Calendar around a given time, for the news filter. */
    private val calendar: (Long) -> CalendarData = { CalendarData.EMPTY },
) {
    private val watch = ConcurrentHashMap<String, WatchRow>()

    init {
        live.onBar { symbol, bar, now -> runCatching { onBar(symbol, bar, now) }.onFailure { live.event("Scanner: ${it.message}", error = true) } }
        live.onTick { now -> refresh(now) }
    }

    fun settings(): ScannerSettings = settingsStore.get(KEY)?.let { AppJson.decodeFromJsonElement(ScannerSettings.serializer(), it) } ?: ScannerSettings()

    fun saveSettings(s: ScannerSettings): ScannerSettings {
        require(s.equity.signum() > 0) { "Equity must be positive" }
        require(s.riskPercent.signum() > 0 && s.riskPercent <= BigDecimal(10)) { "Risk per trade must be between 0 and 10%" }
        require(s.expiryMinutes in 1..1440) { "Expiry must be 1-1440 minutes" }
        require(s.lookbackDays in 2..120) { "Lookback must be 2-120 days" }
        if (s.newsFilter.enabled) s.newsFilter.validate()
        for (e in s.entries) {
            backtests.definition(e.strategyId, e.rules).let { def -> def.create(def.resolve(e.params)) }
            require(e.symbols.isNotEmpty()) { "${e.name}: choose at least one instrument" }
            e.symbols.forEach { sym -> requireNotNull(instruments.get(sym)) { "Unknown instrument $sym" } }
        }
        settingsStore.put(KEY, AppJson.encodeToJsonElement(ScannerSettings.serializer(), s))
        return s
    }

    fun watchRows(): List<WatchRow> = watch.values.sortedWith(compareBy({ it.entryName }, { it.symbol }))

    fun setups(limit: Int = 200): List<TradeSetup> = db.read { c ->
        c.query("SELECT data FROM live_setups ORDER BY created_at DESC LIMIT ?", limit) { AppJson.decodeFromString(TradeSetup.serializer(), it.getString(1)) }
    }

    fun setup(id: String): TradeSetup? = db.read { c ->
        c.query("SELECT data FROM live_setups WHERE id = ?", id) { AppJson.decodeFromString(TradeSetup.serializer(), it.getString(1)) }.firstOrNull()
    }

    fun dismiss(id: String, now: Long) {
        val s = setup(id) ?: return
        if (s.status == SetupStatus.CONFIRMED) save(s.copy(status = SetupStatus.INVALIDATED, statusReason = "Dismissed by you", statusChangedAt = now))
    }

    /** Safety check inputs for [symbol] at [now]. */
    fun marketCheck(symbol: String, now: Long, s: ScannerSettings = settings()): MarketCheck {
        val inst = instruments.get(symbol)
        val lossLimit = (s.equity * s.maxDailyLossPercent).divide(BigDecimal(100), java.math.MathContext.DECIMAL64)
        return MarketCheck(
            now = now,
            quote = live.quote(symbol),
            maxQuoteAgeMs = live.staleThreshold(s.maxQuoteAgeSeconds * 1000L),
            marketOpen = inst != null && TradingCalendar.isOpen(inst, now),
            typicalSpread = live.typicalSpread(symbol),
            maxSpreadMultiple = s.maxSpreadMultiple,
            maxSpread = s.maxSpread[symbol],
            maxEntryDeviationR = s.maxEntryDeviationR,
            dailyLossReached = dailyRealisedPnl(now).negate() >= lossLimit,
            news = if (s.newsFilter.enabled && inst != null) calendar(now).check(now, s.newsFilter, inst) else null,
            newsUnavailableBlocks = s.newsFilter.whenUnavailable == UnavailablePolicy.SKIP_ENTRY,
        )
    }

    internal fun onBar(symbol: String, bar: MarketBar, now: Long) {
        val s = settings()
        if (!s.enabled) return
        val inst = instruments.get(symbol) ?: return
        val closeTime = bar.time + Timeframe.M1.millis
        for (entry in s.entries.filter { it.enabled && symbol in it.symbols }) {
            val def = backtests.definition(entry.strategyId, entry.rules)
            val params = def.resolve(entry.params)
            val tf = def.entryTimeframe(params)
            if (tf.bucketEnd(bar.time) != closeTime) continue // this minute does not close an entry candle
            val m1 = bars.load(symbol, closeTime - s.lookbackDays * DAY, closeTime)
            if (m1.isEmpty()) continue
            val account = AccountSnapshot(now, s.accountCurrency, s.equity, s.equity, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, s.equity, null, s.equity * s.leverage)
            val evals = StrategyEvaluator.run(inst, m1, def, params, from = closeTime - minOf(s.lookbackDays, 5) * DAY, account = account)
            val latest = evals.lastOrNull { it.time == closeTime } ?: continue
            watch["${entry.id}:$symbol"] = WatchRow(entry.id, entry.name, symbol, closeTime, latest.evaluation.state, latest.evaluation.conditions)
            for (d in latest.evaluation.decisions.filterIsInstance<Decision.Enter>()) createSetup(entry, def.name, symbol, d, latest.evaluation.conditions, closeTime, now, s)
        }
    }

    private fun createSetup(entry: ScannerEntry, strategyName: String, symbol: String, d: Decision.Enter, conditions: List<Condition>, signalTime: Long, now: Long, s: ScannerSettings) {
        val key = "${entry.id}:$symbol:$signalTime:${d.side}"
        if (db.read { c -> c.query("SELECT 1 FROM live_setups WHERE dedupe_key = ?", key) { 1 }.isNotEmpty() }) return
        // Never turn an old signal into a current opportunity (e.g. after a long recovery).
        if (now - signalTime > 2 * 60_000L) return
        val inst = instruments.get(symbol) ?: return
        val check = marketCheck(symbol, now, s)
        val q = check.quote ?: return
        val entryPrice = if (d.side == Side.BUY) q.ask else q.bid
        val stop = inst.roundPrice(d.stopLoss).toDouble()
        val target = d.takeProfit?.let { inst.roundPrice(it).toDouble() }
        val wrongSide = if (d.side == Side.BUY) stop >= entryPrice else stop <= entryPrice
        val sizing = if (wrongSide) null else runCatching {
            PositionSizer.size(SizingRequest(symbol, s.accountCurrency, s.equity, d.riskPercent?.let { BigDecimal.valueOf(it) } ?: s.riskPercent, d.side,
                inst.roundPrice(entryPrice), inst.roundPrice(stop), takeProfit = target?.let { inst.roundPrice(it) }, leverage = s.leverage,
                commissionPerLotPerSide = s.commissionPerLotPerSide), inst)
        }.getOrNull()
        val expiresAt = now + s.expiryMinutes * 60_000L
        val warnings = buildList {
            check.typicalSpread?.let { t -> if (q.spread > 1.5 * t) add("Spread %.5f is above the typical %.5f".format(q.spread, t)) }
            if (wrongSide) add("The stop is on the wrong side of the current executable price")
            check.news?.takeIf { it.status == NewsStatus.NOT_EVALUATED && !check.newsUnavailableBlocks }?.let { add("News filter could not be evaluated: ${it.reason}") }
            add("Historical performance of this strategy is not a forecast; check its backtest sample size and out-of-sample results.")
        }
        var setup = TradeSetup(
            id = UUID.randomUUID().toString(), symbol = symbol, side = d.side, strategyKey = entry.id, strategyName = "${entry.name} ($strategyName)",
            detectedAt = signalTime, bidAtDetection = q.bid, askAtDetection = q.ask, proposedEntry = entryPrice, stopLoss = stop, takeProfit = target,
            sizing = sizing, spreadAtDetection = q.spread, typicalSpread = check.typicalSpread, expiresAt = expiresAt,
            invalidationConditions = SetupRules.invalidationConditions(d.side, stop, entryPrice, s.maxEntryDeviationR, expiresAt, s.newsFilter.enabled),
            conditions = conditions, warnings = warnings, status = SetupStatus.CONFIRMED, statusChangedAt = now,
        )
        val blockers = SetupRules.blockers(setup, check) + (if (wrongSide) listOf("Invalid stop placement") else emptyList())
        if (blockers.isNotEmpty()) setup = setup.copy(status = SetupStatus.INVALIDATED, statusReason = blockers.joinToString("; "))
        db.transaction { c -> c.update("INSERT INTO live_setups(id, dedupe_key, created_at, data) VALUES (?,?,?,?)", setup.id, key, now, AppJson.encodeToString(TradeSetup.serializer(), setup)) }
        if (setup.status == SetupStatus.CONFIRMED) {
            notifications.post(now, dev.yveskalume.yvedge.server.live.NotificationKind.SETUP_CONFIRMED,
                "${if (d.side == Side.BUY) "BUY" else "SELL"} $symbol: ${entry.name}",
                "Entry ~%s, stop %s, target %s, %s lots. Expires in %d min.".format(fmt(entryPrice, inst.pricePrecision), fmt(stop, inst.pricePrecision),
                    target?.let { fmt(it, inst.pricePrecision) } ?: "none", sizing?.lots?.toPlainString() ?: "?", s.expiryMinutes),
                setup.id, toTelegram = s.telegram)
        }
    }

    /** Re-checks confirmed setups (expiry, stop reached, price ran away). */
    internal fun refresh(now: Long) {
        val s = settings()
        for (setup in setups(50).filter { it.status == SetupStatus.CONFIRMED }) {
            val next = SetupRules.update(setup, marketCheck(setup.symbol, now, s))
            if (next.status == setup.status) continue
            save(next)
            val kind = if (next.status == SetupStatus.EXPIRED) NotificationKind.SETUP_EXPIRED else NotificationKind.SETUP_INVALIDATED
            notifications.post(now, kind, "${setup.symbol} setup ${next.status.name.lowercase()}", "${setup.strategyName}: ${next.statusReason}", setup.id, toTelegram = s.telegram)
        }
    }

    private fun save(s: TradeSetup) = db.transaction { c -> c.update("UPDATE live_setups SET data = ? WHERE id = ?", AppJson.encodeToString(TradeSetup.serializer(), s), s.id) }

    private fun fmt(x: Double, p: Int) = "%.${p}f".format(x)

    companion object {
        const val KEY = "scanner"
        private const val DAY = 86_400_000L
    }
}
