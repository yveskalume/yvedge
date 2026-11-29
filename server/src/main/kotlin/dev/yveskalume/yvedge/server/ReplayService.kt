package dev.yveskalume.yvedge.server

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.execution.AccountSnapshot
import dev.yveskalume.yvedge.core.execution.ExecutionConfig
import dev.yveskalume.yvedge.core.execution.ExecutionEvent
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.core.execution.PendingOrder
import dev.yveskalume.yvedge.core.execution.Position
import dev.yveskalume.yvedge.core.execution.RiskLimits
import dev.yveskalume.yvedge.core.execution.SubmitResult
import dev.yveskalume.yvedge.core.execution.Trade
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.replay.ReplayAction
import dev.yveskalume.yvedge.core.replay.ReplayConfig
import dev.yveskalume.yvedge.core.replay.ReplaySession
import dev.yveskalume.yvedge.server.db.BarStore
import dev.yveskalume.yvedge.server.db.InstrumentStore
import dev.yveskalume.yvedge.server.db.ReplayStore
import dev.yveskalume.yvedge.server.db.StoredReplay
import dev.yveskalume.yvedge.server.db.TradeStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class CreateReplayRequest(
    val name: String = "",
    val symbol: String,
    val startTime: Long,
    /** Last bar to load (exclusive). Defaults to 90 days after start. */
    val endTime: Long? = null,
    /** Days of visible history before the start. */
    val historyDays: Int = 10,
    val execution: ExecutionConfig = ExecutionConfig(),
    val limits: RiskLimits = RiskLimits(),
)

@Serializable
data class ReplaySummary(
    val id: String,
    val name: String,
    val symbol: String,
    val startTime: Long,
    val time: Long,
    val updatedAt: Long,
    val trades: Int,
    val balance: BigDecimalAsString?,
)

@Serializable
data class PositionView(val position: Position, val unrealizedPnl: BigDecimalAsString)

@Serializable
data class Quote(val bid: BigDecimalAsString, val ask: BigDecimalAsString, val spread: BigDecimalAsString)

@Serializable
data class ReplayState(
    val id: String,
    val name: String,
    val symbol: String,
    val config: ReplayConfig,
    val time: Long,
    val cursor: Int,
    val startIndex: Int,
    val totalBars: Int,
    val finished: Boolean,
    val rangeEnd: Long,
    val chart: ChartData,
    val account: AccountSnapshot,
    val positions: List<PositionView>,
    val orders: List<PendingOrder>,
    val trades: List<Trade>,
    val events: List<ExecutionEvent>,
    val quote: Quote?,
    /** Result message of the last command, e.g. why an order was rejected. */
    val messages: List<String> = emptyList(),
)

class NotFoundException(message: String) : RuntimeException(message)

/** The request is valid but cannot be carried out in the current state (e.g. no feed connected). */
class ConflictException(message: String) : RuntimeException(message)

@Serializable
data class AssistantRequest(
    val strategyId: String,
    val params: Map<String, Double> = emptyMap(),
    val rules: dev.yveskalume.yvedge.core.strategy.RuleStrategySpec? = null,
)

@Serializable
data class AssistantSignal(val time: Long, val decision: dev.yveskalume.yvedge.core.strategy.Decision, val conditions: List<dev.yveskalume.yvedge.core.strategy.Condition>)

@Serializable
data class AssistantResponse(
    val strategyName: String,
    val entryTimeframe: Timeframe,
    /** Simulation time of the latest evaluation (close of the latest entry-timeframe candle). */
    val evaluatedAt: Long?,
    val state: String,
    val conditions: List<dev.yveskalume.yvedge.core.strategy.Condition>,
    /** Entry signals since the session start, newest first. */
    val signals: List<AssistantSignal>,
)

/**
 * Owns live replay sessions. Every mutation is persisted (config + actions + cursor) and the
 * session's closed trades are mirrored into the journal.
 */
class ReplayService(
    private val instruments: InstrumentStore,
    private val bars: BarStore,
    private val store: ReplayStore,
    private val trades: TradeStore,
) {
    private class Live(val stored: StoredReplay, val session: ReplaySession)

    private val live = ConcurrentHashMap<String, Live>()
    private val actionsSerializer = ListSerializer(ReplayAction.serializer())

    fun list(): List<ReplaySummary> = store.all().map { s ->
        val l = live[s.id]
        val cfg = AppJson.decodeFromString(ReplayConfig.serializer(), s.config)
        ReplaySummary(s.id, s.name, s.symbol, cfg.startTime, l?.session?.time ?: cfg.startTime, s.updatedAt,
            l?.session?.broker?.trades?.size ?: 0, l?.session?.broker?.balance)
    }

    fun create(req: CreateReplayRequest): String {
        val instrument = instruments.get(req.symbol) ?: throw IllegalArgumentException("Unknown instrument ${req.symbol}")
        val rangeStart = req.startTime - req.historyDays.coerceIn(1, 120) * DAY
        val rangeEnd = req.endTime ?: (req.startTime + 90 * DAY)
        require(rangeEnd > req.startTime) { "End must be after the start" }
        val m1 = bars.load(instrument.symbol, rangeStart, rangeEnd)
        require(m1.any { it.time >= req.startTime }) { "No ${instrument.symbol} data after the start date. Import data in Market Data first." }
        require(m1.any { it.time < req.startTime }) { "No ${instrument.symbol} data before the start date to show as history." }
        val config = ReplayConfig(instrument.symbol, req.startTime, req.execution, req.limits)
        val session = ReplaySession(instrument, m1, config)
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val name = req.name.ifBlank { "${instrument.displayName} from ${java.time.Instant.ofEpochMilli(req.startTime).toString().take(16).replace('T', ' ')} UTC" }
        val stored = StoredReplay(id, name, instrument.symbol, AppJson.encodeToString(ReplayConfig.serializer(), config),
            rangeStart, rangeEnd, "[]", session.cursor, now, now)
        store.save(stored)
        live[id] = Live(stored, session)
        return id
    }

    fun delete(id: String) {
        live.remove(id)
        store.delete(id)
        trades.deleteSource(SOURCE, id)
    }

    fun state(id: String, view: ChartView, messages: List<String> = emptyList()): ReplayState = withSession(id) { l -> render(l, view, messages) }

    fun step(id: String, view: ChartView, count: Int, timeframe: Timeframe?): ReplayState = mutate(id, view) { s ->
        if (timeframe == null || timeframe == Timeframe.M1) s.stepM1(count.coerceIn(1, 100_000))
        else repeat(count.coerceIn(1, 10_000)) { s.stepTimeframe(timeframe) }
        emptyList()
    }

    fun jump(id: String, view: ChartView, time: Long) = mutate(id, view) { it.jumpTo(time); emptyList() }
    fun restart(id: String, view: ChartView) = mutate(id, view) { it.restart(); emptyList() }

    fun submit(id: String, view: ChartView, order: OrderRequest) = mutate(id, view) { s ->
        when (val r = s.submit(order.copy(source = "replay"))) {
            is SubmitResult.Accepted -> listOf("Order ${r.orderId} accepted; it executes from the next bar")
            is SubmitResult.Rejected -> r.reasons
        }
    }

    fun cancel(id: String, view: ChartView, orderId: Long) = mutate(id, view) { s ->
        if (s.cancel(orderId)) listOf("Order $orderId cancelled") else listOf("Order $orderId not found")
    }

    fun modify(id: String, view: ChartView, positionId: Long, sl: BigDecimal?, tp: BigDecimal?) = mutate(id, view) { it.modify(positionId, sl, tp) }

    fun close(id: String, view: ChartView, positionId: Long, lots: BigDecimal?) = mutate(id, view) { s ->
        s.close(positionId, lots).ifEmpty { listOf("Close queued for the next bar open") }
    }

    /**
     * Evaluates a strategy over the revealed bars only, without trading. Evaluation starts two days
     * before the session start so recent setups are already being tracked when the replay begins.
     */
    fun assistant(id: String, req: AssistantRequest): AssistantResponse = withSession(id) { l ->
        val def = if (req.strategyId == dev.yveskalume.yvedge.core.strategy.RuleStrategy.ID)
            dev.yveskalume.yvedge.core.strategy.RuleStrategy(req.rules ?: throw IllegalArgumentException("A visual strategy needs its rules"))
        else dev.yveskalume.yvedge.core.strategy.StrategyRegistry.get(req.strategyId) ?: throw IllegalArgumentException("Unknown strategy ${req.strategyId}")
        val s = l.session
        val evals = dev.yveskalume.yvedge.core.strategy.StrategyEvaluator.run(
            s.instrument, s.revealed(), def, req.params, s.config.startTime - 2 * DAY, s.broker.snapshot(),
        )
        val last = evals.lastOrNull()
        val signals = evals.filter { it.time > s.config.startTime }.flatMap { e ->
            e.evaluation.decisions.filterIsInstance<dev.yveskalume.yvedge.core.strategy.Decision.Enter>().map { AssistantSignal(e.time, it, e.evaluation.conditions) }
        }.reversed()
        AssistantResponse(def.name, def.entryTimeframe(def.resolve(req.params)), last?.time, last?.evaluation?.state ?: "Not enough closed candles yet",
            last?.evaluation?.conditions ?: emptyList(), signals.take(50))
    }

    private fun mutate(id: String, view: ChartView, block: (ReplaySession) -> List<String>): ReplayState = withSession(id) { l ->
        val messages = block(l.session)
        persist(l)
        render(l, view, messages)
    }

    private fun <T> withSession(id: String, block: (Live) -> T): T {
        val l = live[id] ?: load(id)
        return synchronized(l) { block(l) }
    }

    private fun load(id: String): Live = synchronized(this) {
        live[id]?.let { return it }
        val s = store.get(id) ?: throw NotFoundException("Replay session $id not found")
        val config = AppJson.decodeFromString(ReplayConfig.serializer(), s.config)
        val instrument = instruments.get(s.symbol) ?: throw IllegalStateException("Instrument ${s.symbol} missing")
        val m1 = bars.load(s.symbol, s.rangeStart, s.rangeEnd)
        val actions = AppJson.decodeFromString(actionsSerializer, s.actions)
        val session = ReplaySession(instrument, m1, config, actions, targetCursor = s.cursor)
        Live(s, session).also { live[id] = it }
    }

    private fun persist(l: Live) {
        val s = l.session
        store.save(l.stored.copy(actions = AppJson.encodeToString(actionsSerializer, s.actions), cursor = s.cursor, updatedAt = System.currentTimeMillis()))
        trades.replaceAll(SOURCE, l.stored.id, l.stored.name, s.broker.trades)
    }

    private fun render(l: Live, view: ChartView, messages: List<String>): ReplayState {
        val s = l.session
        val b = s.broker
        val q = b.quote()
        return ReplayState(
            id = l.stored.id,
            name = l.stored.name,
            symbol = l.stored.symbol,
            config = s.config,
            time = s.time,
            cursor = s.cursor,
            startIndex = s.startIndex,
            totalBars = s.totalBars,
            finished = s.finished,
            rangeEnd = l.stored.rangeEnd,
            chart = Charts.build(l.stored.symbol, s.bars(view.timeframe), view),
            account = b.snapshot(),
            positions = b.positions.map { PositionView(it, b.unrealized(it)) },
            orders = b.pendingOrders,
            trades = b.trades,
            events = b.events.takeLast(100),
            quote = q?.let { (bid, ask) -> Quote(bid, ask, ask - bid) },
            messages = messages,
        )
    }

    companion object {
        const val SOURCE = "replay"
        private const val DAY = 86_400_000L
    }
}
