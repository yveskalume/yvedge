package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.execution.AccountSnapshot
import dev.yveskalume.yvedge.core.execution.Position
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.indicator.Indicator
import dev.yveskalume.yvedge.core.indicator.ParameterSpec
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class ConditionStatus { SATISFIED, PENDING, FAILED, INVALIDATED }

/** One human-readable rule of a strategy and whether it currently holds. */
@Serializable
data class Condition(val label: String, val status: ConditionStatus, val detail: String = "")

@Serializable
sealed interface Decision {
    /** Open a position. Size comes from the runner's risk settings unless [riskPercent] overrides it. */
    @Serializable @SerialName("enter")
    data class Enter(val side: Side, val stopLoss: Double, val takeProfit: Double?, val riskPercent: Double? = null) : Decision

    /** Close this strategy's positions (all of them when [positionId] is null). */
    @Serializable @SerialName("exit")
    data class Exit(val positionId: Long? = null, val reason: String) : Decision

    @Serializable @SerialName("modifyStop")
    data class ModifyStop(val positionId: Long, val price: Double) : Decision

    @Serializable @SerialName("modifyTarget")
    data class ModifyTarget(val positionId: Long, val price: Double) : Decision
}

/**
 * Result of evaluating a strategy on one closed candle. [decisions] may be empty (hold / no
 * action). [conditions] explain the current reasoning, including why the strategy is waiting.
 */
@Serializable
data class Evaluation(
    val decisions: List<Decision> = emptyList(),
    val conditions: List<Condition> = emptyList(),
    /** Short state label, e.g. "Waiting for retest". */
    val state: String = "",
) {
    fun summary(): String = conditions.joinToString("; ") { "${it.label}${if (it.detail.isNotEmpty()) " (${it.detail})" else ""}" }
}

/**
 * Completed bars of one timeframe for the whole data set, with indicator results cached.
 * Only ever exposed to strategies through a [FrameView] limited to bars that have closed.
 */
class Frame(val timeframe: Timeframe, val bars: List<MarketBar>) {
    val candles: List<Candle> = bars.map { it.bid }
    val closeTimes: LongArray = LongArray(bars.size) { timeframe.bucketEnd(bars[it].time) }
    private val cache = HashMap<String, Any>()

    fun indicator(indicator: Indicator, params: Map<String, Double>): Map<String, List<Double?>> {
        val p = indicator.resolve(params)
        @Suppress("UNCHECKED_CAST")
        return cache.getOrPut("ind:${indicator.metadata.id}:$p") { indicator.compute(candles, p).outputs } as Map<String, List<Double?>>
    }

    fun swings(left: Int, right: Int): List<Swing> {
        @Suppress("UNCHECKED_CAST")
        return cache.getOrPut("swings:$left:$right") { MarketStructure.swings(candles, left, right) } as List<Swing>
    }

    /** Structure breaks (BOS/CHoCH) over the whole frame; filter by `knownAt` before use. */
    fun structureBreaks(left: Int, right: Int): List<dev.yveskalume.yvedge.core.indicator.Annotation> {
        @Suppress("UNCHECKED_CAST")
        return cache.getOrPut("structure:$left:$right") {
            MarketStructureIndicator.compute(candles, mapOf("left" to left.toDouble(), "right" to right.toDouble(), "maxZones" to 0.0))
                .annotations.filter { it.text == "BOS" || it.text == "CHoCH" }
        } as List<dev.yveskalume.yvedge.core.indicator.Annotation>
    }

    /** Number of bars that have closed at simulation time [now]. */
    fun closedCount(now: Long, hint: Int = 0): Int {
        var i = hint
        while (i < closeTimes.size && closeTimes[i] <= now) i++
        return i
    }
}

/**
 * Look-ahead-safe view of a [Frame]: index 0 is the oldest bar, [size] - 1 the most recently
 * CLOSED bar. Bars that are still forming are never visible here.
 */
class FrameView(private val frame: Frame, val size: Int) {
    val timeframe: Timeframe get() = frame.timeframe

    fun candle(i: Int): Candle {
        require(i in 0 until size) { "Bar $i is not available (only $size closed ${frame.timeframe} bars)" }
        return frame.candles[i]
    }

    /** k = 0 is the latest closed bar, k = 1 the one before, ... */
    fun last(k: Int = 0): Candle? = (size - 1 - k).takeIf { it >= 0 }?.let { frame.candles[it] }

    fun closeTime(i: Int): Long = frame.closeTimes[i]

    /** Indicator value on the latest closed bar minus [k]. Null while warming up. */
    fun value(indicator: Indicator, params: Map<String, Double>, output: String = "value", k: Int = 0): Double? {
        val i = size - 1 - k
        if (i < 0) return null
        return frame.indicator(indicator, params)[output]?.get(i)
    }

    /** BOS/CHoCH events known by the latest closed bar. */
    fun structureBreaks(left: Int, right: Int) = frame.structureBreaks(left, right).filter { it.knownAt < size }

    /** Swings whose confirmation bar has closed. */
    fun confirmedSwings(left: Int, right: Int): List<Swing> = frame.swings(left, right).filter { it.confirmedAt < size }
}

class StrategyContext(
    val time: Long,
    val instrument: Instrument,
    val account: AccountSnapshot,
    /** Open positions opened by this strategy. */
    val positions: List<Position>,
    private val frames: Map<Timeframe, FrameView>,
    /** Current executable prices (last close), when known. */
    val bid: Double?,
    val ask: Double?,
) {
    fun frame(timeframe: Timeframe): FrameView = frames[timeframe] ?: throw IllegalArgumentException("Timeframe $timeframe was not declared by the strategy")
}

/** A strategy type with its parameters. Implementations must be deterministic. */
interface StrategyDefinition {
    val id: String
    val name: String
    val description: String
    /** Bumped whenever the rules change so stored backtests stay attributable. */
    val version: Int
    val parameters: List<ParameterSpec>

    fun timeframes(params: Map<String, Double>): Set<Timeframe>
    /** Evaluated on every close of this timeframe. */
    fun entryTimeframe(params: Map<String, Double>): Timeframe
    fun create(params: Map<String, Double>): StrategyInstance

    fun resolve(params: Map<String, Double>): Map<String, Double> = parameters.associate { spec ->
        val v = (params[spec.key] ?: spec.default).coerceIn(spec.min, spec.max)
        spec.key to if (spec.integer || spec.choices.isNotEmpty()) Math.round(v).toDouble() else v
    }
}

/** Stateful evaluator; state may only depend on bars already seen. */
fun interface StrategyInstance {
    fun evaluate(ctx: StrategyContext): Evaluation
}

val TIMEFRAME_CHOICES = Timeframe.entries.map { it.name }
fun Map<String, Double>.tf(key: String): Timeframe = Timeframe.entries[getValue(key).toInt()]
fun Map<String, Double>.i(key: String): Int = getValue(key).toInt()
fun Map<String, Double>.d(key: String): Double = getValue(key)
fun tfParam(key: String, label: String, default: Timeframe) =
    ParameterSpec(key, label, default.ordinal.toDouble(), 0.0, (Timeframe.entries.size - 1).toDouble(), choices = TIMEFRAME_CHOICES)
