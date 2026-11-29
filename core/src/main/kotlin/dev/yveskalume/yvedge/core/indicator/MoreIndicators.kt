package dev.yveskalume.yvedge.core.indicator

import dev.yveskalume.yvedge.core.market.Candle
import kotlin.math.abs
import kotlin.math.max

private fun p(key: String, label: String, default: Double, min: Double = 1.0, max: Double = 1000.0, integer: Boolean = true) =
    ParameterSpec(key, label, default, min, max, integer)

/** Highest high / lowest low over the last n candles (null while warming up). */
internal fun highest(c: List<Candle>, n: Int): List<Double?> = c.indices.map { i -> if (i < n - 1) null else (i - n + 1..i).maxOf { c[it].high } }
internal fun lowest(c: List<Candle>, n: Int): List<Double?> = c.indices.map { i -> if (i < n - 1) null else (i - n + 1..i).minOf { c[it].low } }

/** Price differences below this are treated as equal (prices are quantised to a tick grid). */
private const val EPS = 1e-12

object AdxIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "adx", name = "Average Directional Index",
        description = "Wilder's ADX with +DI and -DI. DM and TR are Wilder-smoothed (RMA); ADX is the RMA of DX.",
        parameters = listOf(p("period", "Period", 14.0)),
        outputs = listOf(
            OutputSpec("adx", "ADX", defaultColor = "#e2e8f0"),
            OutputSpec("plusDi", "+DI", defaultColor = "#22c55e"),
            OutputSpec("minusDi", "-DI", defaultColor = "#ef4444"),
        ),
        requiredData = RequiredData.OHLC, placement = Placement.PANE, referenceLevels = listOf(20.0, 25.0),
    )
    override fun warmup(params: Map<String, Double>) = 2 * resolve(params).int("period") - 1
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val n = resolve(params).int("period")
        val plusDm = candles.indices.map { i ->
            if (i == 0) null else {
                val up = candles[i].high - candles[i - 1].high
                val down = candles[i - 1].low - candles[i].low
                if (up - down > EPS && up > EPS) up else 0.0
            }
        }
        val minusDm = candles.indices.map { i ->
            if (i == 0) null else {
                val up = candles[i].high - candles[i - 1].high
                val down = candles[i - 1].low - candles[i].low
                if (down - up > EPS && down > EPS) down else 0.0
            }
        }
        val tr = Series.trueRange(candles).mapIndexed { i, v -> if (i == 0) null else v }
        val sp = Series.rma(plusDm, n); val sm = Series.rma(minusDm, n); val st = Series.rma(tr, n)
        val pdi = candles.indices.map { i -> val t = st[i]; val a = sp[i]; if (t == null || a == null || t == 0.0) null else 100 * a / t }
        val mdi = candles.indices.map { i -> val t = st[i]; val a = sm[i]; if (t == null || a == null || t == 0.0) null else 100 * a / t }
        val dx = candles.indices.map { i -> val a = pdi[i]; val b = mdi[i]; if (a == null || b == null) null else if (a + b == 0.0) 0.0 else 100 * abs(a - b) / (a + b) }
        return IndicatorResult(mapOf("adx" to Series.rma(dx, n), "plusDi" to pdi, "minusDi" to mdi), warmup(params))
    }
}

object SupertrendIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "supertrend", name = "Supertrend",
        description = "ATR bands around (high + low) / 2 that trail price; the line flips when a close crosses it. ATR is Wilder's.",
        parameters = listOf(p("period", "ATR period", 10.0), p("multiplier", "Multiplier", 3.0, 0.1, 20.0, integer = false)),
        outputs = listOf(
            OutputSpec("up", "Uptrend", defaultColor = "#22c55e"),
            OutputSpec("down", "Downtrend", defaultColor = "#ef4444"),
        ),
        requiredData = RequiredData.OHLC, placement = Placement.OVERLAY,
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period") - 1
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val r = resolve(params)
        val atr = Series.atr(candles, r.int("period"))
        val m = r.getValue("multiplier")
        val up = arrayOfNulls<Double>(candles.size)
        val down = arrayOfNulls<Double>(candles.size)
        var finalUpper = Double.NaN; var finalLower = Double.NaN; var trendUp = true
        for (i in candles.indices) {
            val a = atr[i] ?: continue
            val c = candles[i]
            val mid = (c.high + c.low) / 2
            val basicUpper = mid + m * a
            val basicLower = mid - m * a
            val prevClose = if (i > 0) candles[i - 1].close else c.close
            if (finalUpper.isNaN()) {
                finalUpper = basicUpper; finalLower = basicLower; trendUp = c.close >= mid
            } else {
                finalUpper = if (basicUpper < finalUpper || prevClose > finalUpper) basicUpper else finalUpper
                finalLower = if (basicLower > finalLower || prevClose < finalLower) basicLower else finalLower
                if (trendUp && c.close < finalLower) trendUp = false
                else if (!trendUp && c.close > finalUpper) trendUp = true
            }
            if (trendUp) up[i] = finalLower else down[i] = finalUpper
        }
        return IndicatorResult(mapOf("up" to up.toList(), "down" to down.toList()), warmup(params))
    }
}

object StochasticIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "stoch", name = "Stochastic Oscillator",
        description = "%K = 100 x (close - lowest low) / (highest high - lowest low) over N, smoothed by an SMA; %D = SMA of %K. Undefined when the range is zero.",
        parameters = listOf(p("period", "%K period", 14.0), p("smoothK", "%K smoothing", 3.0), p("d", "%D period", 3.0)),
        outputs = listOf(OutputSpec("k", "%K", defaultColor = "#3b82f6"), OutputSpec("d", "%D", defaultColor = "#f59e0b")),
        requiredData = RequiredData.OHLC, placement = Placement.PANE, referenceLevels = listOf(20.0, 80.0),
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).let { it.int("period") + it.int("smoothK") - 2 }
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val r = resolve(params)
        val n = r.int("period")
        val hh = highest(candles, n); val ll = lowest(candles, n)
        val raw = candles.indices.map { i -> val h = hh[i]; val l = ll[i]; if (h == null || l == null || h == l) null else 100 * (candles[i].close - l) / (h - l) }
        val k = Series.sma(raw, r.int("smoothK"))
        return IndicatorResult(mapOf("k" to k, "d" to Series.sma(k, r.int("d"))), warmup(params))
    }
}

object RocIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "roc", name = "Rate of Change", description = "100 x (close / close N bars ago - 1).",
        parameters = listOf(p("period", "Period", 12.0)),
        outputs = listOf(OutputSpec("value", "ROC", defaultColor = "#06b6d4")),
        requiredData = RequiredData.CLOSE, placement = Placement.PANE, referenceLevels = listOf(0.0),
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period")
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val n = resolve(params).int("period")
        return IndicatorResult(mapOf("value" to candles.indices.map { i -> if (i < n || candles[i - n].close == 0.0) null else 100 * (candles[i].close / candles[i - n].close - 1) }), warmup(params))
    }
}

object CciIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "cci", name = "Commodity Channel Index",
        description = "(typical price - SMA) / (0.015 x mean absolute deviation) over N; typical price = (H + L + C) / 3.",
        parameters = listOf(p("period", "Period", 20.0)),
        outputs = listOf(OutputSpec("value", "CCI", defaultColor = "#a855f7")),
        requiredData = RequiredData.OHLC, placement = Placement.PANE, referenceLevels = listOf(-100.0, 100.0),
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period") - 1
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val n = resolve(params).int("period")
        val tp = candles.map { (it.high + it.low + it.close) / 3 }
        val sma = Series.sma(tp, n)
        val out = candles.indices.map { i ->
            val m = sma[i] ?: return@map null
            val md = (i - n + 1..i).sumOf { abs(tp[it] - m) } / n
            if (md == 0.0) null else (tp[i] - m) / (0.015 * md)
        }
        return IndicatorResult(mapOf("value" to out), warmup(params))
    }
}

object WilliamsRIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "willr", name = "Williams %R",
        description = "-100 x (highest high - close) / (highest high - lowest low) over N. Undefined when the range is zero.",
        parameters = listOf(p("period", "Period", 14.0)),
        outputs = listOf(OutputSpec("value", "%R", defaultColor = "#f97316")),
        requiredData = RequiredData.OHLC, placement = Placement.PANE, referenceLevels = listOf(-80.0, -20.0),
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period") - 1
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val n = resolve(params).int("period")
        val hh = highest(candles, n); val ll = lowest(candles, n)
        return IndicatorResult(mapOf("value" to candles.indices.map { i -> val h = hh[i]; val l = ll[i]; if (h == null || l == null || h == l) null else -100 * (h - candles[i].close) / (h - l) }), warmup(params))
    }
}

object KeltnerIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "keltner", name = "Keltner Channels",
        description = "EMA(N) of closes +/- multiplier x ATR(M).",
        parameters = listOf(p("period", "EMA period", 20.0), p("multiplier", "Multiplier", 2.0, 0.1, 20.0, integer = false), p("atr", "ATR period", 10.0)),
        outputs = listOf(
            OutputSpec("upper", "Upper", defaultColor = "#64748b"),
            OutputSpec("middle", "Middle", defaultColor = "#14b8a6"),
            OutputSpec("lower", "Lower", defaultColor = "#64748b"),
        ),
        requiredData = RequiredData.OHLC, placement = Placement.OVERLAY,
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).let { max(it.int("period"), it.int("atr")) - 1 }
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val r = resolve(params)
        val mid = Series.ema(candles.map { it.close }, r.int("period"))
        val atr = Series.atr(candles, r.int("atr"))
        val m = r.getValue("multiplier")
        val upper = mid.indices.map { i -> val a = mid[i]; val b = atr[i]; if (a == null || b == null) null else a + m * b }
        val lower = mid.indices.map { i -> val a = mid[i]; val b = atr[i]; if (a == null || b == null) null else a - m * b }
        return IndicatorResult(mapOf("upper" to upper, "middle" to mid, "lower" to lower), warmup(params))
    }
}

object DonchianIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "donchian", name = "Donchian Channels",
        description = "Highest high and lowest low of the last N candles, including the current one; middle is their average.",
        parameters = listOf(p("period", "Period", 20.0)),
        outputs = listOf(
            OutputSpec("upper", "Upper", defaultColor = "#3b82f6"),
            OutputSpec("middle", "Middle", defaultColor = "#64748b"),
            OutputSpec("lower", "Lower", defaultColor = "#3b82f6"),
        ),
        requiredData = RequiredData.OHLC, placement = Placement.OVERLAY,
    )
    override fun warmup(params: Map<String, Double>) = resolve(params).int("period") - 1
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val n = resolve(params).int("period")
        val hh = highest(candles, n); val ll = lowest(candles, n)
        return IndicatorResult(mapOf("upper" to hh, "middle" to hh.indices.map { i -> val h = hh[i]; val l = ll[i]; if (h == null || l == null) null else (h + l) / 2 }, "lower" to ll), warmup(params))
    }
}

object ObvIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "obv", name = "On-Balance Volume",
        description = "Running total of volume added on up closes and subtracted on down closes. With FX data this uses provider tick volume, not traded volume.",
        parameters = emptyList(),
        outputs = listOf(OutputSpec("value", "OBV", defaultColor = "#94a3b8")),
        requiredData = RequiredData.VOLUME, placement = Placement.PANE,
    )
    override fun warmup(params: Map<String, Double>) = 0
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        var total = 0.0
        val out = candles.indices.map { i ->
            if (i > 0) {
                val d = candles[i].close - candles[i - 1].close
                if (d > 0) total += candles[i].volume else if (d < 0) total -= candles[i].volume
            }
            total
        }
        return IndicatorResult(mapOf("value" to out), 0)
    }
}

object VwapIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "vwap", name = "VWAP (daily, UTC)",
        description = "Volume-weighted average of typical price, reset at 00:00 UTC. FX data only has provider tick volume, so this is a tick-volume-weighted average, not a true VWAP. Undefined while volume is zero.",
        parameters = emptyList(),
        outputs = listOf(OutputSpec("value", "VWAP", defaultColor = "#eab308")),
        requiredData = RequiredData.VOLUME, placement = Placement.OVERLAY,
    )
    override fun warmup(params: Map<String, Double>) = 0
    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        var day = Long.MIN_VALUE
        var pv = 0.0; var v = 0.0
        val out = candles.map { c ->
            val d = Math.floorDiv(c.time, 86_400_000L)
            if (d != day) { day = d; pv = 0.0; v = 0.0 }
            pv += (c.high + c.low + c.close) / 3 * c.volume
            v += c.volume
            if (v == 0.0) null else pv / v
        }
        return IndicatorResult(mapOf("value" to out), 0)
    }
}
