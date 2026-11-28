package dev.yveskalume.yvedge.server

import dev.yveskalume.yvedge.core.indicator.IndicatorMetadata
import dev.yveskalume.yvedge.core.indicator.IndicatorRegistry
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.market.Timeframe
import kotlinx.serialization.Serializable

@Serializable
data class ChartBar(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val complete: Boolean,
    val hasAsk: Boolean,
)

@Serializable
data class IndicatorRequest(val id: String, val params: Map<String, Double> = emptyMap(), val key: String? = null)

@Serializable
data class IndicatorSeries(
    val key: String,
    val metadata: IndicatorMetadata,
    val params: Map<String, Double>,
    val outputs: Map<String, List<Double?>>,
    val annotations: List<TimedAnnotation> = emptyList(),
    val segments: List<TimedSegment> = emptyList(),
)

@Serializable
data class TimedAnnotation(val time: Long, val price: Double, val text: String, val position: String, val color: String)

@Serializable
data class TimedSegment(val from: Long, val to: Long, val price: Double, val priceTo: Double?, val label: String, val color: String)

@Serializable
data class ChartView(val timeframe: Timeframe = Timeframe.M15, val limit: Int = 1500, val indicators: List<IndicatorRequest> = emptyList())

@Serializable
data class ChartData(
    val symbol: String,
    val timeframe: Timeframe,
    val bars: List<ChartBar>,
    val indicators: List<IndicatorSeries>,
    /** True when older bars exist before the first returned bar. */
    val truncated: Boolean,
)

object Charts {
    /**
     * Builds chart data from already aggregated bars. Indicators are computed over all [bars]
     * (so warm-up uses the full history available) and then trimmed to the last [ChartView.limit].
     */
    fun build(symbol: String, bars: List<MarketBar>, view: ChartView): ChartData {
        val limit = view.limit.coerceIn(10, 10_000)
        val from = (bars.size - limit).coerceAtLeast(0)
        val candles = bars.map { it.bid }
        val series = view.indicators.mapNotNull { req ->
            val ind = IndicatorRegistry.get(req.id) ?: return@mapNotNull null
            val params = ind.resolve(req.params)
            val result = ind.compute(candles, params)
            IndicatorSeries(
                key = req.key ?: (req.id + params.values.joinToString(",", "(", ")") { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() }),
                metadata = ind.metadata,
                params = params,
                outputs = result.outputs.mapValues { (_, v) -> v.subList(from, v.size) },
                annotations = result.annotations.filter { it.index >= from && it.index < bars.size }
                    .map { TimedAnnotation(bars[it.index].time, it.price, it.text, it.position.name, it.color) },
                segments = result.segments.filter { it.toIndex >= from && it.toIndex < bars.size }
                    .map { TimedSegment(bars[maxOf(it.fromIndex, from)].time, bars[it.toIndex].time, it.price, it.priceTo, it.label, it.color) },
            )
        }
        val out = bars.subList(from, bars.size).map {
            ChartBar(it.time, it.bid.open, it.bid.high, it.bid.low, it.bid.close, it.bid.volume, it.complete, it.ask != null)
        }
        return ChartData(symbol, view.timeframe, out, series, truncated = from > 0)
    }

    /** Cap on M1 bars loaded for one chart request, to keep memory bounded. */
    const val MAX_M1_BARS = 1_500_000

    fun m1Needed(view: ChartView, warmup: Int): Int {
        val perBar = (view.timeframe.millis / Timeframe.M1.millis).toInt()
        val raw = (view.limit.toLong() + warmup) * perBar
        return raw.coerceAtMost(MAX_M1_BARS.toLong()).toInt()
    }

    fun warmupFor(view: ChartView): Int = view.indicators.maxOfOrNull { req ->
        IndicatorRegistry.get(req.id)?.let { it.warmup(it.resolve(req.params)) * 3 + 10 } ?: 0
    } ?: 0
}
