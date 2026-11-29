package dev.yveskalume.yvedge.core.indicator

import dev.yveskalume.yvedge.core.market.Candle

private fun period(default: Double, label: String = "Period") =
    ParameterSpec("period", label, default, 1.0, 1000.0)

private fun closes(candles: List<Candle>): List<Double?> = candles.map { it.close }

object SmaIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "sma", name = "Simple Moving Average",
        description = "Arithmetic mean of the last N closes.",
        parameters = listOf(period(20.0)),
        outputs = listOf(OutputSpec("value", "SMA", defaultColor = "#3b82f6")),
        requiredData = RequiredData.CLOSE, placement = Placement.OVERLAY,
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period") - 1
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val p = resolve(params)
        return IndicatorResult(mapOf("value" to Series.sma(closes(candles), p.int("period"))), warmup(p))
    }
}

object EmaIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "ema", name = "Exponential Moving Average",
        description = "EMA of closes, alpha = 2/(N+1), seeded with the SMA of the first N closes.",
        parameters = listOf(period(50.0)),
        outputs = listOf(OutputSpec("value", "EMA", defaultColor = "#f59e0b")),
        requiredData = RequiredData.CLOSE, placement = Placement.OVERLAY,
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period") - 1
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val p = resolve(params)
        return IndicatorResult(mapOf("value" to Series.ema(closes(candles), p.int("period"))), warmup(p))
    }
}

object WmaIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "wma", name = "Weighted Moving Average",
        description = "Linearly weighted mean of the last N closes (most recent has weight N).",
        parameters = listOf(period(20.0)),
        outputs = listOf(OutputSpec("value", "WMA", defaultColor = "#a855f7")),
        requiredData = RequiredData.CLOSE, placement = Placement.OVERLAY,
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period") - 1
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val p = resolve(params)
        return IndicatorResult(mapOf("value" to Series.wma(closes(candles), p.int("period"))), warmup(p))
    }
}

object RsiIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "rsi", name = "Relative Strength Index",
        description = "Wilder RSI of closes. Average gain/loss use Wilder smoothing seeded with a simple average.",
        parameters = listOf(period(14.0)),
        outputs = listOf(OutputSpec("value", "RSI", defaultColor = "#8b5cf6")),
        requiredData = RequiredData.CLOSE, placement = Placement.PANE,
        referenceLevels = listOf(30.0, 50.0, 70.0),
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period")
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val p = resolve(params)
        return IndicatorResult(mapOf("value" to Series.rsi(closes(candles), p.int("period"))), warmup(p))
    }
}

object AtrIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "atr", name = "Average True Range",
        description = "Wilder-smoothed true range. The first true range is high - low.",
        parameters = listOf(period(14.0)),
        outputs = listOf(OutputSpec("value", "ATR", defaultColor = "#14b8a6")),
        requiredData = RequiredData.OHLC, placement = Placement.PANE,
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period") - 1
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val p = resolve(params)
        return IndicatorResult(mapOf("value" to Series.atr(candles, p.int("period"))), warmup(p))
    }
}

object BollingerIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "bb", name = "Bollinger Bands",
        description = "SMA of closes +/- K population standard deviations.",
        parameters = listOf(period(20.0), ParameterSpec("k", "Std. deviations", 2.0, 0.1, 10.0, integer = false)),
        outputs = listOf(
            OutputSpec("upper", "Upper", defaultColor = "#64748b"),
            OutputSpec("middle", "Basis", defaultColor = "#f59e0b"),
            OutputSpec("lower", "Lower", defaultColor = "#64748b"),
        ),
        requiredData = RequiredData.CLOSE, placement = Placement.OVERLAY,
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period") - 1
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val p = resolve(params)
        val n = p.int("period"); val k = p.getValue("k")
        val c = closes(candles)
        val mid = Series.sma(c, n)
        val sd = Series.stdev(c, n)
        val upper = mid.indices.map { i -> mid[i]?.let { m -> m + k * sd[i]!! } }
        val lower = mid.indices.map { i -> mid[i]?.let { m -> m - k * sd[i]!! } }
        return IndicatorResult(mapOf("upper" to upper, "middle" to mid, "lower" to lower), warmup(p))
    }
}

object MacdIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "macd", name = "MACD",
        description = "EMA(fast) - EMA(slow) of closes, with an EMA signal line and histogram.",
        parameters = listOf(
            ParameterSpec("fast", "Fast", 12.0, 1.0, 500.0),
            ParameterSpec("slow", "Slow", 26.0, 1.0, 500.0),
            ParameterSpec("signal", "Signal", 9.0, 1.0, 500.0),
        ),
        outputs = listOf(
            OutputSpec("macd", "MACD", defaultColor = "#3b82f6"),
            OutputSpec("signal", "Signal", defaultColor = "#f59e0b"),
            OutputSpec("histogram", "Histogram", SeriesStyle.HISTOGRAM, "#64748b"),
        ),
        requiredData = RequiredData.CLOSE, placement = Placement.PANE,
        referenceLevels = listOf(0.0),
    )
    override fun warmup(params: Map<String, Double>): Int {
        val p = resolve(params)
        return maxOf(p.int("fast"), p.int("slow")) - 1 + p.int("signal") - 1
    }
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val p = resolve(params)
        val c = closes(candles)
        val macd = Series.subtract(Series.ema(c, p.int("fast")), Series.ema(c, p.int("slow")))
        val signal = Series.ema(macd, p.int("signal"))
        return IndicatorResult(
            mapOf("macd" to macd, "signal" to signal, "histogram" to Series.subtract(macd, signal)),
            warmup(p),
        )
    }
}

object IndicatorRegistry {
    private val builtins: List<Indicator> = listOf(
        SmaIndicator, EmaIndicator, WmaIndicator, MacdIndicator, AdxIndicator, SupertrendIndicator,
        RsiIndicator, StochasticIndicator, RocIndicator, CciIndicator, WilliamsRIndicator,
        AtrIndicator, BollingerIndicator, KeltnerIndicator, DonchianIndicator,
        ObvIndicator, VwapIndicator, dev.yveskalume.yvedge.core.strategy.MarketStructureIndicator,
        dev.yveskalume.yvedge.core.strategy.PatternIndicator,
    )
    private val custom = mutableListOf<Indicator>()

    val all: List<Indicator> get() = builtins + custom

    fun register(indicator: Indicator) {
        require(all.none { it.metadata.id == indicator.metadata.id }) { "Duplicate indicator id ${indicator.metadata.id}" }
        custom += indicator
    }

    fun get(id: String): Indicator? = all.firstOrNull { it.metadata.id == id }
}
