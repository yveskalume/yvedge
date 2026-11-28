package dev.yveskalume.yvedge.server

import dev.yveskalume.yvedge.core.backtest.BacktestCancelledException
import dev.yveskalume.yvedge.core.backtest.BacktestConfig
import dev.yveskalume.yvedge.core.backtest.BacktestResult
import dev.yveskalume.yvedge.core.backtest.Backtester
import dev.yveskalume.yvedge.core.backtest.Metrics
import dev.yveskalume.yvedge.core.indicator.ParameterSpec
import dev.yveskalume.yvedge.core.strategy.RuleStrategy
import dev.yveskalume.yvedge.core.strategy.RuleStrategySpec
import dev.yveskalume.yvedge.core.strategy.StrategyDefinition
import dev.yveskalume.yvedge.core.strategy.StrategyRegistry
import dev.yveskalume.yvedge.server.db.BarStore
import dev.yveskalume.yvedge.server.db.Database
import dev.yveskalume.yvedge.server.db.InstrumentStore
import dev.yveskalume.yvedge.server.db.TradeStore
import dev.yveskalume.yvedge.server.db.query
import dev.yveskalume.yvedge.server.db.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class StrategyInfo(
    val id: String,
    val name: String,
    val description: String,
    val version: Int,
    val parameters: List<ParameterSpec>,
)

@Serializable
data class StrategyConfig(
    val id: String = "",
    val name: String,
    val strategyId: String,
    val params: Map<String, Double>,
    val notes: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    /** Rules for visual strategies (strategyId = "rule-builder"). */
    val spec: RuleStrategySpec? = null,
)

@Serializable
enum class ValidationMode { NONE, IN_OUT_OF_SAMPLE, WALK_FORWARD }

@Serializable
data class ValidationRequest(
    val mode: ValidationMode = ValidationMode.NONE,
    /** For IN_OUT_OF_SAMPLE: share of the window used as in-sample, the rest is out-of-sample. */
    val inSamplePercent: Int = 70,
    /** For WALK_FORWARD: number of consecutive, non-overlapping windows. */
    val folds: Int = 4,
)

@Serializable
data class BacktestRequest(
    val name: String = "",
    val config: BacktestConfig,
    val validation: ValidationRequest = ValidationRequest(),
)

@Serializable
data class SegmentResult(val label: String, val from: Long, val to: Long, val kind: String, val metrics: Metrics, val trades: Int)

@Serializable
data class BacktestRun(
    val id: String,
    val name: String,
    val request: BacktestRequest,
    val status: String,
    val progress: Double,
    val error: String? = null,
    val summary: Metrics? = null,
    val createdAt: Long,
    val finishedAt: Long? = null,
)

@Serializable
data class BacktestDetail(val run: BacktestRun, val result: BacktestResult?, val segments: List<SegmentResult>)

@Serializable
private data class StoredResult(val result: BacktestResult, val segments: List<SegmentResult>)

/**
 * Runs backtests in the background, persists their configuration and results, and mirrors
 * the trades into the journal (source "backtest").
 */
class BacktestService(
    private val instruments: InstrumentStore,
    private val bars: BarStore,
    private val db: Database,
    private val trades: TradeStore,
    private val scope: CoroutineScope,
) {
    private val progress = ConcurrentHashMap<String, Double>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val paramsSerializer = MapSerializer(String.serializer(), Double.serializer())

    init {
        // Runs interrupted by a server restart cannot resume: mark them as such.
        db.transaction { it.update("UPDATE backtests SET status = 'FAILED', error = 'Interrupted by a server restart' WHERE status = 'RUNNING'") }
    }

    fun strategies(): List<StrategyInfo> = StrategyRegistry.all.map { StrategyInfo(it.id, it.name, it.description, it.version, it.parameters) }

    // ---------------------------------------------------------------- saved strategy configurations

    fun configs(): List<StrategyConfig> = db.read { c ->
        c.query("SELECT * FROM strategy_configs ORDER BY updated_at DESC") { rs ->
            StrategyConfig(rs.getString("id"), rs.getString("name"), rs.getString("strategy_id"),
                AppJson.decodeFromString(paramsSerializer, rs.getString("params")), rs.getString("notes"), rs.getLong("created_at"), rs.getLong("updated_at"),
                rs.getString("spec")?.let { AppJson.decodeFromString(RuleStrategySpec.serializer(), it) })
        }
    }

    fun saveConfig(cfg: StrategyConfig): StrategyConfig {
        val def = definition(cfg.strategyId, cfg.spec?.copy(name = cfg.name))
        val params = def.resolve(cfg.params)
        def.create(params) // validates parameter combinations
        require(cfg.name.isNotBlank()) { "A name is required" }
        val spec = cfg.spec?.copy(name = cfg.name)?.takeIf { cfg.strategyId == RuleStrategy.ID }
        val now = System.currentTimeMillis()
        val id = cfg.id.ifBlank { UUID.randomUUID().toString() }
        val created = configs().firstOrNull { it.id == id }?.createdAt ?: now
        db.transaction { c ->
            c.update("""INSERT INTO strategy_configs(id, name, strategy_id, params, notes, created_at, updated_at, spec) VALUES (?,?,?,?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET name=excluded.name, strategy_id=excluded.strategy_id, params=excluded.params, notes=excluded.notes,
                updated_at=excluded.updated_at, spec=excluded.spec""",
                id, cfg.name, cfg.strategyId, AppJson.encodeToString(paramsSerializer, params), cfg.notes, created, now,
                spec?.let { AppJson.encodeToString(RuleStrategySpec.serializer(), it) })
        }
        return configs().first { it.id == id }
    }

    fun deleteConfig(id: String) = db.transaction { it.update("DELETE FROM strategy_configs WHERE id = ?", id) }

    // ---------------------------------------------------------------- backtests

    fun list(): List<BacktestRun> = db.read { c ->
        c.query("SELECT id, name, request, status, error, summary, created_at, finished_at FROM backtests ORDER BY created_at DESC") { rs -> row(rs) }
    }

    fun get(id: String): BacktestDetail {
        val (run, stored) = db.read { c ->
            c.query("SELECT * FROM backtests WHERE id = ?", id) { rs -> row(rs) to rs.getString("result") }.firstOrNull()
        } ?: throw NotFoundException("Backtest $id not found")
        val r = stored?.let { AppJson.decodeFromString(StoredResult.serializer(), it) }
        return BacktestDetail(run, r?.result, r?.segments ?: emptyList())
    }

    fun delete(id: String) {
        jobs[id]?.cancel()
        db.transaction { it.update("DELETE FROM backtests WHERE id = ?", id) }
        trades.deleteSource(SOURCE, id)
    }

    fun cancel(id: String): Boolean = jobs[id]?.let { it.cancel(); true } ?: false

    fun start(request: BacktestRequest): BacktestRun {
        val cfg = request.config
        val def = definition(cfg.strategyId, cfg.rules)
        val instrument = instruments.get(cfg.symbol) ?: throw IllegalArgumentException("Unknown instrument ${cfg.symbol}")
        require(cfg.to > cfg.from) { "The end date must be after the start date" }
        def.create(def.resolve(cfg.params))
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val name = request.name.ifBlank { "${def.name} on ${instrument.displayName}" }
        db.transaction { c ->
            c.update("INSERT INTO backtests(id, name, request, status, created_at) VALUES (?,?,?,?,?)",
                id, name, AppJson.encodeToString(BacktestRequest.serializer(), request), "RUNNING", now)
        }
        progress[id] = 0.0
        jobs[id] = scope.launch {
            try {
                val m1 = bars.load(instrument.symbol, cfg.from - cfg.warmupDays.coerceIn(0, 365) * DAY, cfg.to)
                val segments = segmentsFor(cfg, request.validation)
                val parts = 1 + segments.size
                val cancelled = { jobs[id]?.isCancelled == true }
                val result = Backtester.run(instrument, m1, cfg, def, { p -> progress[id] = p / parts }, cancelled)
                val segmentResults = segments.mapIndexed { i, (label, kind, window) ->
                    val r = Backtester.run(instrument, m1, cfg.copy(from = window.first, to = window.second), def,
                        { p -> progress[id] = (i + 1 + p) / parts }, cancelled)
                    SegmentResult(label, window.first, window.second, kind, r.metrics, r.trades.size)
                }
                val stored = StoredResult(result, segmentResults)
                db.transaction { c ->
                    c.update("UPDATE backtests SET status = 'COMPLETED', summary = ?, result = ?, finished_at = ? WHERE id = ?",
                        AppJson.encodeToString(Metrics.serializer(), result.metrics), AppJson.encodeToString(StoredResult.serializer(), stored), System.currentTimeMillis(), id)
                }
                trades.replaceAll(SOURCE, id, name, result.trades)
            } catch (e: Throwable) {
                val cancelled = e is BacktestCancelledException || e is kotlinx.coroutines.CancellationException
                db.transaction { c ->
                    c.update("UPDATE backtests SET status = ?, error = ?, finished_at = ? WHERE id = ?",
                        if (cancelled) "CANCELLED" else "FAILED", if (cancelled) "Cancelled" else (e.message ?: e.toString()), System.currentTimeMillis(), id)
                }
            } finally {
                jobs.remove(id)
                progress.remove(id)
            }
        }
        return list().first { it.id == id }
    }

    /** Coded strategies come from the registry; visual ones are built (and validated) from their rules. */
    fun definition(strategyId: String, rules: RuleStrategySpec?): StrategyDefinition =
        if (strategyId == RuleStrategy.ID) RuleStrategy(rules ?: throw IllegalArgumentException("A visual strategy needs its rules"))
        else StrategyRegistry.get(strategyId) ?: throw IllegalArgumentException("Unknown strategy $strategyId")

    /** Chronological validation windows. Segments never overlap and never reorder time. */
    private fun segmentsFor(cfg: BacktestConfig, v: ValidationRequest): List<Triple<String, String, Pair<Long, Long>>> {
        val span = cfg.to - cfg.from
        return when (v.mode) {
            ValidationMode.NONE -> emptyList()
            ValidationMode.IN_OUT_OF_SAMPLE -> {
                val pct = v.inSamplePercent.coerceIn(10, 90)
                val split = cfg.from + span * pct / 100 / DAY * DAY
                listOf(
                    Triple("In-sample ($pct%)", "IN_SAMPLE", cfg.from to split),
                    Triple("Out-of-sample (${100 - pct}%)", "OUT_OF_SAMPLE", split to cfg.to),
                )
            }
            ValidationMode.WALK_FORWARD -> {
                val k = v.folds.coerceIn(2, 12)
                (0 until k).map { i ->
                    val a = cfg.from + span * i / k
                    val b = if (i == k - 1) cfg.to else cfg.from + span * (i + 1) / k
                    Triple("Window ${i + 1} of $k", "WALK_FORWARD", a to b)
                }
            }
        }
    }

    private fun row(rs: java.sql.ResultSet): BacktestRun {
        val id = rs.getString("id")
        val status = rs.getString("status")
        return BacktestRun(
            id = id,
            name = rs.getString("name"),
            request = AppJson.decodeFromString(BacktestRequest.serializer(), rs.getString("request")),
            status = status,
            progress = if (status == "RUNNING") progress[id] ?: 0.0 else 1.0,
            error = rs.getString("error"),
            summary = rs.getString("summary")?.let { AppJson.decodeFromString(Metrics.serializer(), it) },
            createdAt = rs.getLong("created_at"),
            finishedAt = rs.getLong("finished_at").takeIf { !rs.wasNull() },
        )
    }

    companion object {
        const val SOURCE = "backtest"
        private const val DAY = 86_400_000L
    }
}
