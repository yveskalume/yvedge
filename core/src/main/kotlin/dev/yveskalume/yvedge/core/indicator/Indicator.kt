package dev.yveskalume.yvedge.core.indicator

import dev.yveskalume.yvedge.core.market.Candle
import kotlinx.serialization.Serializable

@Serializable
enum class Placement {
    /** Drawn on top of the price chart. */
    OVERLAY,
    /** Drawn in its own panel under the chart. */
    PANE,
}

@Serializable
enum class SeriesStyle { LINE, HISTOGRAM }

@Serializable
enum class RequiredData { CLOSE, OHLC, VOLUME }

@Serializable
data class ParameterSpec(
    val key: String,
    val label: String,
    val default: Double,
    val min: Double,
    val max: Double,
    val integer: Boolean = true,
    /** When non-empty the value is an index into these choices (e.g. timeframes). */
    val choices: List<String> = emptyList(),
    val description: String = "",
)

@Serializable
data class OutputSpec(
    val key: String,
    val label: String,
    val style: SeriesStyle = SeriesStyle.LINE,
    val defaultColor: String,
)

@Serializable
data class IndicatorMetadata(
    val id: String,
    val name: String,
    val description: String,
    val parameters: List<ParameterSpec>,
    val outputs: List<OutputSpec>,
    val requiredData: RequiredData,
    val placement: Placement,
    /** Horizontal reference lines for pane indicators (e.g. RSI 30/70). */
    val referenceLevels: List<Double> = emptyList(),
)

/**
 * Result of an indicator: one value per input candle for each output, `null` while warming up
 * or when the value is undefined.
 */
@Serializable
data class IndicatorResult(
    val outputs: Map<String, List<Double?>>,
    /** Number of leading candles for which values are not yet valid. */
    val warmup: Int,
)

/**
 * Custom indicators implement this interface (see doc/CUSTOM_INDICATORS.md).
 *
 * Contract: `compute(candles)[i]` must depend only on `candles[0..i]`. The test suite checks this
 * for every registered indicator by mutating future candles and asserting the past is unchanged.
 */
interface Indicator {
    val metadata: IndicatorMetadata

    /** Warm-up period in candles for the given parameters. */
    fun warmup(params: Map<String, Double>): Int

    fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult

    /** Fills in defaults for missing parameters and clamps to declared bounds. */
    fun resolve(params: Map<String, Double>): Map<String, Double> =
        metadata.parameters.associate { spec ->
            val raw = params[spec.key] ?: spec.default
            val v = raw.coerceIn(spec.min, spec.max)
            spec.key to if (spec.integer) Math.round(v).toDouble() else v
        }
}

fun Map<String, Double>.int(key: String): Int = getValue(key).toInt()
