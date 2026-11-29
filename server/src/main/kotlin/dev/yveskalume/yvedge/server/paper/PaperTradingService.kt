package dev.yveskalume.yvedge.server.paper

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.backtest.EquityPoint
import dev.yveskalume.yvedge.core.backtest.Metrics
import dev.yveskalume.yvedge.core.calendar.CalendarData
import dev.yveskalume.yvedge.core.calendar.NewsFilterConfig
import dev.yveskalume.yvedge.core.calendar.NewsStatus
import dev.yveskalume.yvedge.core.execution.AccountSnapshot
import dev.yveskalume.yvedge.core.execution.EventType
import dev.yveskalume.yvedge.core.execution.ExecutionConfig
import dev.yveskalume.yvedge.core.execution.ExecutionEvent
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.core.execution.PendingOrder
import dev.yveskalume.yvedge.core.execution.RiskLimits
import dev.yveskalume.yvedge.core.execution.Trade
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.paper.PaperAccount
import dev.yveskalume.yvedge.core.paper.PaperAction
import dev.yveskalume.yvedge.core.paper.PaperActionResult
import dev.yveskalume.yvedge.core.paper.PaperCommand
import dev.yveskalume.yvedge.core.paper.PaperConfig
import dev.yveskalume.yvedge.core.paper.PaperGap
import dev.yveskalume.yvedge.core.paper.PaperStatus
import dev.yveskalume.yvedge.core.paper.PaperStrategy
import dev.yveskalume.yvedge.core.strategy.Condition
import dev.yveskalume.yvedge.core.strategy.Decision
import dev.yveskalume.yvedge.core.strategy.StrategyDefinition
import dev.yveskalume.yvedge.core.strategy.StrategyEvaluator
import dev.yveskalume.yvedge.server.AppJson
import dev.yveskalume.yvedge.server.BacktestService
import dev.yveskalume.yvedge.server.ConflictException
import dev.yveskalume.yvedge.server.NotFoundException
import dev.yveskalume.yvedge.server.PositionView
import dev.yveskalume.yvedge.server.db.BarStore
import dev.yveskalume.yvedge.server.db.Database
import dev.yveskalume.yvedge.server.db.InstrumentStore
import dev.yveskalume.yvedge.server.db.TradeStore
import dev.yveskalume.yvedge.server.db.bind
import dev.yveskalume.yvedge.server.db.getDoubleOrNull
import dev.yveskalume.yvedge.server.db.query
import dev.yveskalume.yvedge.server.db.update
import dev.yveskalume.yvedge.server.live.ConnectionState
import dev.yveskalume.yvedge.server.live.LiveMarketService
import dev.yveskalume.yvedge.server.live.NotificationCenter
import dev.yveskalume.yvedge.server.live.NotificationKind
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class CreatePaperAccountRequest(
    val name: String = "",
    val symbol: String,
    val execution: ExecutionConfig = ExecutionConfig(),
    val limits: RiskLimits = RiskLimits(),
    val riskPercent: BigDecimalAsString = BigDecimal("0.5"),
    val strategy: PaperStrategy? = null,
    val lookbackDays: Int = 20,
    val newsFilter: NewsFilterConfig = NewsFilterConfig(),
)

/** Which feed an account trades on. An account never takes bars from the other kind. */
object PaperFeed {
    const val SIMULATED = "simulated"
    const val LIVE = "live"
}

@Serializable
data class PaperAccountMeta(
    val id: String,
    val name: String,
    val symbol: String,
    /** [PaperFeed.SIMULATED] or [PaperFeed.LIVE]. */
    val feed: String,
    val provider: String,
    val startedAt: Long,
    val createdAt: Long,
)

@Serializable
data class PaperSummary(
    val meta: PaperAccountMeta,
    val status: PaperStatus,
    val strategyName: String?,
    val lastBarTime: Long?,
    val balance: BigDecimalAsString,
    val equity: BigDecimalAsString,
    val openPositions: Int,
    val trades: Int,
    val netProfit: BigDecimalAsString,
)

/** What the account's strategy saw on its latest entry candle. */
@Serializable
data class PaperWatch(val evaluatedAt: Long, val state: String, val conditions: List<Condition>)

@Serializable
data class QueuedCommand(val seq: Long, val requestedAt: Long, val at: Long, val command: PaperCommand)

@Serializable
data class PaperQuote(val bid: Double, val ask: Double, val time: Long)

@Serializable
data class PaperState(
    val meta: PaperAccountMeta,
    val config: PaperConfig,
    val status: PaperStatus,
    val simulated: Boolean,
    /** True when a feed of the account's kind is connected, so it receives bars and takes commands. */
    val feedConnected: Boolean,
    /** Why the account is not receiving bars or taking commands, when it is not. */
    val feedNote: String?,
    val feedTime: Long,
    val firstBarTime: Long,
    val lastBarTime: Long?,
    val barsProcessed: Int,
    val recoveredBars: Int,
    val account: AccountSnapshot,
    val positions: List<PositionView>,
    val orders: List<PendingOrder>,
    val queued: List<QueuedCommand>,
    /** Applied commands, newest first. */
    val results: List<PaperActionResult>,
    val trades: List<Trade>,
    /** Broker events, newest first. */
    val events: List<ExecutionEvent>,
    val gaps: List<PaperGap>,
    val watch: PaperWatch?,
    val quote: PaperQuote?,
    val warnings: List<String>,
)

@Serializable
data class PaperPerformance(val equity: List<EquityPoint>, val metrics: Metrics, val from: Long, val to: Long)

/**
 * Live paper trading. Each account runs the shared [SimulatedBroker][dev.yveskalume.yvedge.core.execution.SimulatedBroker]
 * on completed live M1 bars of one instrument, optionally driven by a strategy evaluated with the
 * same engine as backtests. Everything an account processes (bars and commands) is stored with it,
 * so a restart rebuilds exactly the same state. Paper trades go to the journal as source "paper",
 * apart from manual broker trades ("live").
 */
class PaperTradingService(
    private val db: Database,
    private val instruments: InstrumentStore,
    private val bars: BarStore,
    private val live: LiveMarketService,
    private val backtests: BacktestService,
    private val journal: TradeStore,
    private val notifications: NotificationCenter,
    private val calendar: (Long) -> CalendarData = { CalendarData.EMPTY },
) {
    private class Loaded(val meta: PaperAccountMeta, val account: PaperAccount, val strategy: StrategyDefinition?) {
        @Volatile var watch: PaperWatch? = null
        var recovered = 0
        var journalled = -1
        var seenEvents = 0
    }

    private val accounts = ConcurrentHashMap<String, Loaded>()

    init {
        loadAll()
        live.onBar { symbol, bar, now -> onBar(symbol, bar, now) }
    }

    // ---------------------------------------------------------------- queries

    fun list(): List<PaperSummary> = accounts.values.sortedByDescending { it.meta.createdAt }.map { l ->
        synchronized(l) {
            val b = l.account.broker
            val s = b.snapshot()
            PaperSummary(l.meta, l.account.status, l.account.config.strategy?.name, l.account.lastBarTime, s.balance, s.equity,
                b.positions.size, b.trades.size, b.trades.fold(BigDecimal.ZERO) { a, t -> a + t.netPnl })
        }
    }

    fun state(id: String): PaperState {
        val l = get(id)
        return synchronized(l) { render(l) }
    }

    fun performance(id: String): PaperPerformance {
        val l = get(id)
        return synchronized(l) {
            val a = l.account
            PaperPerformance(a.equity, a.metrics(), a.firstBarTime, maxOf(a.broker.time, a.firstBarTime))
        }
    }

    // ---------------------------------------------------------------- lifecycle

    fun create(req: CreatePaperAccountRequest): PaperState {
        val inst = instruments.get(req.symbol) ?: throw IllegalArgumentException("Unknown instrument ${req.symbol}")
        val p = live.activeProvider
        if (p == null || live.state != ConnectionState.CONNECTED) {
            throw ConflictException("Connect a feed on the Live page first (cTrader or the simulated feed): a paper account trades on live minutes from the moment it is created")
        }
        require(req.execution.initialBalance.signum() > 0) { "Initial balance must be positive" }
        require(req.execution.leverage.signum() > 0) { "Leverage must be positive" }
        require(req.execution.commissionPerLotPerSide.signum() >= 0 && req.execution.slippage.signum() >= 0 && req.execution.fallbackSpread.signum() >= 0) {
            "Commission, slippage and spread cannot be negative"
        }
        require(req.lookbackDays in 2..120) { "Lookback must be 2-120 days" }
        require(req.riskPercent.signum() > 0 && req.riskPercent <= BigDecimal(10)) { "Risk per strategy trade must be between 0 and 10%" }
        if (req.newsFilter.enabled) req.newsFilter.validate()
        val def = req.strategy?.let { s -> backtests.definition(s.strategyId, s.rules).also { it.create(it.resolve(s.params)) } }
        val config = PaperConfig(inst.symbol, req.execution, req.limits, req.riskPercent,
            req.strategy?.let { it.copy(name = it.name.ifBlank { def!!.name }) }, req.lookbackDays, req.newsFilter)
        val now = live.now()
        val feed = if (p.simulated) PaperFeed.SIMULATED else PaperFeed.LIVE
        val id = UUID.randomUUID().toString()
        val name = req.name.trim().ifEmpty { "${inst.displayName} ${config.strategy?.name ?: "manual"}" }
        val meta = PaperAccountMeta(id, name, inst.symbol, feed, p.id, now, System.currentTimeMillis())
        db.transaction { c ->
            c.update("INSERT INTO paper_accounts(id, name, symbol, feed, provider, config, started_at, created_at) VALUES (?,?,?,?,?,?,?,?)",
                id, name, inst.symbol, feed, p.id, AppJson.encodeToString(PaperConfig.serializer(), config), now, meta.createdAt)
        }
        val l = Loaded(meta, PaperAccount(inst, config, now), def)
        accounts[id] = l
        live.event("Paper account \"$name\" started on ${inst.symbol}${if (p.simulated) " (SIMULATED feed)" else ""}")
        return state(id)
    }

    fun delete(id: String) {
        val l = accounts.remove(id) ?: throw NotFoundException("Paper account $id not found")
        synchronized(l) {
            db.transaction { c ->
                c.update("DELETE FROM paper_bars WHERE account_id = ?", id)
                c.update("DELETE FROM paper_actions WHERE account_id = ?", id)
                c.update("DELETE FROM paper_accounts WHERE id = ?", id)
            }
            journal.deleteSource(SOURCE, id)
        }
    }

    // ---------------------------------------------------------------- commands

    fun submit(id: String, order: OrderRequest): PaperState = command(id, PaperCommand.Submit(order.copy(source = MANUAL_SOURCE, reason = order.reason.ifBlank { "Manual paper order" })))
    fun cancel(id: String, orderId: Long) = command(id, PaperCommand.Cancel(orderId))
    fun modify(id: String, positionId: Long, sl: BigDecimal?, tp: BigDecimal?) = command(id, PaperCommand.Modify(positionId, sl, tp))
    fun close(id: String, positionId: Long, lots: BigDecimal?) = command(id, PaperCommand.Close(positionId, lots))
    fun stop(id: String) = command(id, PaperCommand.Stop())

    /**
     * Records a manual command. It takes effect at the next minute boundary of the feed clock,
     * so it is never applied to the minute in which it was given.
     */
    private fun command(id: String, cmd: PaperCommand): PaperState {
        val l = get(id)
        return synchronized(l) {
            val a = l.account
            feedProblem(l)?.let { throw ConflictException(it) }
            if (a.stopRequested) throw ConflictException("This paper account is stopped or stopping")
            val now = live.now()
            val at = a.effectiveTime(now)
            val last = a.lastBarTime
            if (last != null && at <= last) throw ConflictException("The feed clock is behind this account (it already processed the minute of ${java.time.Instant.ofEpochMilli(last)}); wait for newer data")
            when (cmd) {
                is PaperCommand.Submit -> {
                    require(cmd.request.lots.signum() > 0) { "Lots must be positive" }
                    require(cmd.request.type == dev.yveskalume.yvedge.core.execution.OrderType.MARKET || cmd.request.price != null) { "${cmd.request.type} orders need a price" }
                }
                is PaperCommand.Cancel -> require(a.broker.pendingOrders.any { it.id == cmd.orderId }) { "Order #${cmd.orderId} is not pending" }
                is PaperCommand.Modify -> require(a.broker.positions.any { it.id == cmd.positionId }) { "Position #${cmd.positionId} is not open" }
                is PaperCommand.Close -> require(a.broker.positions.any { it.id == cmd.positionId }) { "Position #${cmd.positionId} is not open" }
                else -> {}
            }
            record(l, now, at, cmd)
            render(l)
        }
    }

    // ---------------------------------------------------------------- feed

    /** Called for every completed live M1 bar. */
    internal fun onBar(symbol: String, bar: MarketBar, now: Long) {
        val p = live.activeProvider ?: return
        val feed = if (p.simulated) PaperFeed.SIMULATED else PaperFeed.LIVE
        for (l in accounts.values) {
            if (l.meta.symbol != symbol || l.meta.feed != feed) continue
            runCatching { synchronized(l) { process(l, bar, now, p.simulated) } }
                .onFailure { live.event("Paper account \"${l.meta.name}\": ${it.message ?: it::class.simpleName}", error = true) }
        }
    }

    private fun process(l: Loaded, bar: MarketBar, now: Long, simulated: Boolean) {
        val a = l.account
        if (!a.accepts(bar)) return
        // Minutes missed while connected (no quotes, a short drop): use stored broker history when
        // it already has them. The simulator replays stored data, so it never needs this.
        val expected = a.lastBarTime?.let { it + MINUTE } ?: a.firstBarTime
        if (!simulated && bar.time > expected) {
            for (b in bars.load(l.meta.symbol, expected, bar.time)) if (feed(l, b, ORIGIN_RECOVERED)) l.recovered++
        }
        if (!feed(l, bar, ORIGIN_LIVE)) return
        evaluateStrategy(l, bar, now)
        afterBar(l, now)
    }

    private fun feed(l: Loaded, bar: MarketBar, origin: String): Boolean {
        if (!l.account.onBar(bar)) return false
        db.transaction { c ->
            c.update("INSERT OR IGNORE INTO paper_bars(account_id, time, bo, bh, bl, bc, ao, ah, al, ac, volume, origin) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                l.meta.id, bar.time, bar.bid.open, bar.bid.high, bar.bid.low, bar.bid.close,
                bar.ask?.open, bar.ask?.high, bar.ask?.low, bar.ask?.close, bar.bid.volume, origin)
        }
        return true
    }

    /**
     * On the close of an entry-timeframe candle, evaluates the strategy on stored closed history
     * (the same engine and look-ahead rules as a backtest) and records its decisions; they fill at
     * the next M1 open. Decisions from a bar that arrived late are not acted on.
     */
    private fun evaluateStrategy(l: Loaded, bar: MarketBar, now: Long) {
        val def = l.strategy ?: return
        val a = l.account
        val cfg = a.config
        val s = cfg.strategy ?: return
        if (a.stopRequested) return
        val params = def.resolve(s.params)
        val closeTime = bar.time + MINUTE
        if (def.entryTimeframe(params).bucketEnd(bar.time) != closeTime) return
        if (now - closeTime > live.staleThreshold(2 * MINUTE)) {
            record(l, now, a.broker.time, PaperCommand.Note("Strategy not evaluated on the candle closed at ${java.time.Instant.ofEpochMilli(closeTime)}: the bar arrived late"))
            return
        }
        val m1 = bars.load(l.meta.symbol, closeTime - cfg.lookbackDays * DAY, closeTime)
        if (m1.isEmpty()) return
        val evals = StrategyEvaluator.run(a.instrument, m1, def, params, from = closeTime - minOf(cfg.lookbackDays, 5) * DAY,
            account = a.broker.snapshot(), positionsAt = { t -> a.positionsAt(t, def.id) })
        val latest = evals.lastOrNull { it.time == closeTime } ?: return
        l.watch = PaperWatch(closeTime, latest.evaluation.state, latest.evaluation.conditions)
        for (d in latest.evaluation.decisions) {
            if (d is Decision.Enter && cfg.newsFilter.enabled) {
                val check = calendar(closeTime).check(closeTime, cfg.newsFilter, a.instrument)
                if (check.blocksEntry(cfg.newsFilter)) {
                    val what = if (check.status == NewsStatus.BLOCKED) "news blackout" else "news filter could not be evaluated"
                    record(l, now, a.broker.time, PaperCommand.Note("${d.side} entry skipped ($what): ${check.reason}"))
                    continue
                }
            }
            record(l, now, a.broker.time, PaperCommand.Strategy(d, def.id, latest.evaluation.summary()))
        }
    }

    private fun afterBar(l: Loaded, now: Long) {
        val b = l.account.broker
        if (b.trades.size != l.journalled) {
            journal.replaceAll(SOURCE, l.meta.id, journalName(l.meta), b.trades)
            l.journalled = b.trades.size
        }
        val events = b.events
        for (e in events.drop(l.seenEvents)) {
            if (e.type == EventType.ORDER_FILLED || e.type == EventType.POSITION_CLOSED || e.type == EventType.STOP_OUT) {
                notifications.post(now, NotificationKind.PAPER, "Paper: ${l.meta.name}${if (l.meta.feed == PaperFeed.SIMULATED) " (simulated)" else ""}", e.message)
            }
        }
        l.seenEvents = events.size
    }

    private fun record(l: Loaded, now: Long, at: Long, cmd: PaperCommand) {
        val action = PaperAction(l.account.nextSeq(), now, at, cmd)
        l.account.enqueue(action)
        db.transaction { c ->
            c.update("INSERT INTO paper_actions(account_id, seq, data) VALUES (?,?,?)", l.meta.id, action.seq, AppJson.encodeToString(PaperAction.serializer(), action))
        }
    }

    /** Why [l] cannot receive bars or take commands right now, or null. */
    private fun feedProblem(l: Loaded): String? {
        val a = l.account
        if (a.status == PaperStatus.STOPPED) return "This paper account is stopped"
        val p = live.activeProvider
        val kind = if (l.meta.feed == PaperFeed.SIMULATED) "simulated feed" else "live feed"
        if (p == null || live.state != ConnectionState.CONNECTED) return "Paused: no feed is connected. Connect the $kind on the Live page; commands take effect on live minutes only."
        if (p.simulated != (l.meta.feed == PaperFeed.SIMULATED)) {
            return if (p.simulated) "Paused: this account trades on the live feed, but the simulated feed is connected"
            else "Paused: this account trades on the simulated feed, but a live feed is connected"
        }
        val last = a.lastBarTime
        if (last != null && live.now() < last + MINUTE) return "Paused: the feed clock is behind this account's last minute; it resumes when newer minutes arrive"
        return null
    }

    // ---------------------------------------------------------------- persistence

    private fun loadAll() {
        val metas = db.read { c ->
            c.query("SELECT * FROM paper_accounts ORDER BY created_at") { rs ->
                PaperAccountMeta(rs.getString("id"), rs.getString("name"), rs.getString("symbol"), rs.getString("feed"), rs.getString("provider"),
                    rs.getLong("started_at"), rs.getLong("created_at")) to rs.getString("config")
            }
        }
        for ((meta, configJson) in metas) {
            runCatching {
                val config = AppJson.decodeFromString(PaperConfig.serializer(), configJson)
                val inst = instruments.get(meta.symbol) ?: error("instrument ${meta.symbol} missing")
                val stored = loadBars(meta.id)
                val actions = db.read { c ->
                    c.query("SELECT data FROM paper_actions WHERE account_id = ? ORDER BY seq", meta.id) { AppJson.decodeFromString(PaperAction.serializer(), it.getString(1)) }
                }
                val def = config.strategy?.let { backtests.definition(it.strategyId, it.rules) }
                val account = PaperAccount.rebuild(inst, config, meta.startedAt, stored.map { it.first }, actions)
                val l = Loaded(meta, account, def)
                l.recovered = stored.count { it.second == ORIGIN_RECOVERED }
                l.journalled = account.broker.trades.size
                l.seenEvents = account.broker.events.size
                journal.replaceAll(SOURCE, meta.id, journalName(meta), account.broker.trades)
                accounts[meta.id] = l
            }.onFailure { live.event("Paper account \"${meta.name}\" could not be loaded: ${it.message}", error = true) }
        }
    }

    private fun loadBars(id: String): List<Pair<MarketBar, String>> = db.read { c ->
        c.query("SELECT * FROM paper_bars WHERE account_id = ? ORDER BY time", id) { rs ->
            val t = rs.getLong("time")
            val v = rs.getDouble("volume")
            val bid = Candle(t, rs.getDouble("bo"), rs.getDouble("bh"), rs.getDouble("bl"), rs.getDouble("bc"), v)
            val ask = rs.getDoubleOrNull("ao")?.let { Candle(t, it, rs.getDouble("ah"), rs.getDouble("al"), rs.getDouble("ac"), v) }
            MarketBar(bid, ask) to rs.getString("origin")
        }
    }

    private fun get(id: String): Loaded = accounts[id] ?: throw NotFoundException("Paper account $id not found")

    private fun journalName(m: PaperAccountMeta) = "Paper: ${m.name}${if (m.feed == PaperFeed.SIMULATED) " (simulated feed)" else ""}"

    private fun render(l: Loaded): PaperState {
        val a = l.account
        val b = a.broker
        val problem = feedProblem(l)
        val simulated = l.meta.feed == PaperFeed.SIMULATED
        val q = if (problem == null) live.quote(l.meta.symbol) else null
        val warnings = buildList {
            if (simulated) add("SIMULATED feed: this account trades on a replay of stored history, not on live prices.")
            val missing = a.gaps.sumOf { it.marketMinutes }
            if (missing > 0) add("$missing market minute(s) were not received (feed drops or no quotes). Stops and targets were not checked in those minutes; a stop gapped through fills at the next bar's open.")
            if (l.recovered > 0) add("${l.recovered} missed minute(s) were filled from stored broker history; those bars may be bid-only, in which case the ask is modelled with the configured spread.")
            if (b.trades.isNotEmpty() && b.trades.size < 30) add("Only ${b.trades.size} closed trade(s): far too few to judge a strategy.")
            if (a.config.strategy != null && a.config.newsFilter.enabled.not()) add("News filter is off for this account's strategy.")
        }
        return PaperState(
            meta = l.meta, config = a.config, status = a.status, simulated = simulated,
            feedConnected = problem == null, feedNote = problem, feedTime = live.now(),
            firstBarTime = a.firstBarTime, lastBarTime = a.lastBarTime, barsProcessed = a.barsProcessed, recoveredBars = l.recovered,
            account = b.snapshot(),
            positions = b.positions.map { PositionView(it, b.unrealized(it)) },
            orders = b.pendingOrders,
            queued = a.queued.map { QueuedCommand(it.seq, it.requestedAt, it.at, it.command) },
            results = a.results.takeLast(200).asReversed(),
            trades = b.trades,
            events = b.events.takeLast(200).asReversed(),
            gaps = a.gaps.takeLast(100),
            watch = l.watch,
            quote = q?.let { PaperQuote(it.bid, it.ask, it.time) },
            warnings = warnings,
        )
    }

    companion object {
        const val SOURCE = "paper"
        const val MANUAL_SOURCE = "paper-manual"
        private const val ORIGIN_LIVE = "live"
        private const val ORIGIN_RECOVERED = "recovered"
        private const val MINUTE = 60_000L
        private const val DAY = 86_400_000L
    }
}
