package dev.yveskalume.yvedge.core.strategy

import dev.yveskalume.yvedge.core.indicator.Annotation
import dev.yveskalume.yvedge.core.indicator.AnnotationPosition
import dev.yveskalume.yvedge.core.indicator.Indicator
import dev.yveskalume.yvedge.core.indicator.IndicatorMetadata
import dev.yveskalume.yvedge.core.indicator.IndicatorResult
import dev.yveskalume.yvedge.core.indicator.LevelSegment
import dev.yveskalume.yvedge.core.indicator.ParameterSpec
import dev.yveskalume.yvedge.core.indicator.Placement
import dev.yveskalume.yvedge.core.indicator.RequiredData
import dev.yveskalume.yvedge.core.indicator.Series
import dev.yveskalume.yvedge.core.indicator.int
import dev.yveskalume.yvedge.core.market.Candle
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Serializable
enum class PatternStatus { DEVELOPING, CONFIRMED, INVALIDATED }

@Serializable
enum class Bias { BULLISH, BEARISH, NEUTRAL }

@Serializable
data class PatternPoint(val index: Int, val price: Double, val label: String)

/**
 * A detected pattern. [knownAt] is the candle index at whose close the CURRENT [status] became
 * known; [detectedAt] is when the pattern first became visible as developing (or confirmed).
 * No probability of success is attached: detections are descriptive, not predictive.
 */
@Serializable
data class PatternDetection(
    val type: String,
    val bias: Bias,
    val points: List<PatternPoint>,
    val startIndex: Int,
    val endIndex: Int,
    val confirmationLevel: Double?,
    val invalidationLevel: Double?,
    val status: PatternStatus,
    val detectedAt: Int,
    val knownAt: Int,
    val explanation: String,
)

/**
 * Rule-based pattern detection. Implemented: bullish/bearish engulfing, hammer, shooting star,
 * doji, double top and double bottom. Not implemented yet: triple tops/bottoms, head and
 * shoulders, triangles, flags, wedges and rectangles (see doc/KNOWN_LIMITATIONS.md).
 *
 * Candlestick patterns only count candles whose range is at least `minRangeAtr` x ATR(14) so tiny
 * candles do not produce noise. Double tops/bottoms use confirmed swings (see [MarketStructure]).
 */
object PatternDetector {
    data class Params(
        val minRangeAtr: Double = 0.5,
        val swingLeft: Int = 5,
        val swingRight: Int = 3,
        val peakToleranceAtr: Double = 0.3,
        val minNecklineDepthAtr: Double = 1.0,
        val minBarsBetween: Int = 5,
        val maxBarsBetween: Int = 120,
    )

    fun detect(c: List<Candle>, p: Params = Params()): List<PatternDetection> {
        val atr = Series.atr(c, 14)
        val out = mutableListOf<PatternDetection>()
        for (i in c.indices) {
            val a = atr[i] ?: continue
            val k = c[i]
            val range = k.high - k.low
            if (range < p.minRangeAtr * a || range <= 0) continue
            val body = abs(k.close - k.open)
            val upper = k.high - max(k.open, k.close)
            val lower = min(k.open, k.close) - k.low
            fun single(type: String, bias: Bias, conf: Double?, inval: Double?, why: String) {
                out += PatternDetection(type, bias, listOf(PatternPoint(i, if (bias == Bias.BEARISH) k.high else k.low, type)), i, i, conf, inval, PatternStatus.CONFIRMED, i, i, why)
            }
            if (i > 0) {
                val pr = c[i - 1]
                val prevBody = abs(pr.close - pr.open)
                if (pr.close < pr.open && k.close > k.open && k.open <= pr.close && k.close >= pr.open && body > prevBody) {
                    single("Bullish engulfing", Bias.BULLISH, k.high, k.low, "Bullish body %.5f-%.5f engulfs the previous bearish body %.5f-%.5f".format(k.open, k.close, pr.close, pr.open))
                }
                if (pr.close > pr.open && k.close < k.open && k.open >= pr.close && k.close <= pr.open && body > prevBody) {
                    single("Bearish engulfing", Bias.BEARISH, k.low, k.high, "Bearish body %.5f-%.5f engulfs the previous bullish body %.5f-%.5f".format(k.open, k.close, pr.open, pr.close))
                }
            }
            if (body <= 0.1 * range) {
                single("Doji", Bias.NEUTRAL, null, null, "Body is %.0f%% of the range (<= 10%%)".format(body / range * 100))
            } else if (lower >= 2 * body && upper <= 0.25 * range) {
                single("Hammer", Bias.BULLISH, k.high, k.low, "Lower wick %.1fx the body, upper wick %.0f%% of the range".format(lower / body, upper / range * 100))
            } else if (upper >= 2 * body && lower <= 0.25 * range) {
                single("Shooting star", Bias.BEARISH, k.low, k.high, "Upper wick %.1fx the body, lower wick %.0f%% of the range".format(upper / body, lower / range * 100))
            }
        }
        out += doubles(c, atr, p, top = true)
        out += doubles(c, atr, p, top = false)
        return out.sortedBy { it.detectedAt }
    }

    /**
     * Double top: two confirmed swing highs within `peakToleranceAtr` x ATR of each other,
     * `minBarsBetween`..`maxBarsBetween` bars apart, with a swing low between them at least
     * `minNecklineDepthAtr` x ATR below the lower peak (the neckline). Developing once the second
     * peak is confirmed; confirmed by a close below the neckline; invalidated by a close above the
     * higher peak first. Double bottom mirrors it.
     */
    private fun doubles(c: List<Candle>, atr: List<Double?>, p: Params, top: Boolean): List<PatternDetection> {
        val sw = MarketStructure.swings(c, p.swingLeft, p.swingRight)
        val peaks = sw.filter { it.type == if (top) SwingType.HIGH else SwingType.LOW }
        val troughs = sw.filter { it.type == if (top) SwingType.LOW else SwingType.HIGH }
        val s = if (top) 1.0 else -1.0
        val out = mutableListOf<PatternDetection>()
        var lastUsed = -1
        for (j in peaks.indices) {
            val b = peaks[j]
            val a = atr[b.index] ?: continue
            for (k in j - 1 downTo 0) {
                val first = peaks[k]
                val gap = b.index - first.index
                if (gap > p.maxBarsBetween) break
                if (gap < p.minBarsBetween || first.index <= lastUsed) continue
                if (abs(first.price - b.price) > p.peakToleranceAtr * a) continue
                val neck = troughs.filter { it.index > first.index && it.index < b.index }
                    .minByOrNull { s * it.price } ?: continue
                val lowerPeak = if (top) min(first.price, b.price) else max(first.price, b.price)
                if (s * (lowerPeak - neck.price) < p.minNecklineDepthAtr * a) continue
                val extreme = if (top) max(first.price, b.price) else min(first.price, b.price)
                // Walk forward from the confirmation of the second peak.
                var status = PatternStatus.DEVELOPING
                var knownAt = b.confirmedAt
                for (t in b.confirmedAt + 1 until c.size) {
                    val close = c[t].close
                    if (s * (close - neck.price) < 0) { status = PatternStatus.CONFIRMED; knownAt = t; break }
                    if (s * (close - extreme) > 0) { status = PatternStatus.INVALIDATED; knownAt = t; break }
                }
                val name = if (top) "Double top" else "Double bottom"
                out += PatternDetection(
                    type = name,
                    bias = if (top) Bias.BEARISH else Bias.BULLISH,
                    points = listOf(PatternPoint(first.index, first.price, "1"), PatternPoint(neck.index, neck.price, "neck"), PatternPoint(b.index, b.price, "2")),
                    startIndex = first.index,
                    endIndex = if (status == PatternStatus.DEVELOPING) c.lastIndex else knownAt,
                    confirmationLevel = neck.price,
                    invalidationLevel = extreme,
                    status = status,
                    detectedAt = b.confirmedAt,
                    knownAt = knownAt,
                    explanation = "Peaks %.5f and %.5f (%d bars apart, within %.2f ATR); neckline %.5f. %s".format(
                        first.price, b.price, gap, abs(first.price - b.price) / a, neck.price,
                        when (status) {
                            PatternStatus.DEVELOPING -> "Waiting for a close ${if (top) "below" else "above"} the neckline."
                            PatternStatus.CONFIRMED -> "Confirmed by a close beyond the neckline."
                            PatternStatus.INVALIDATED -> "Invalidated: price closed beyond the ${if (top) "higher" else "lower"} peak first."
                        },
                    ),
                )
                lastUsed = b.index
                break
            }
        }
        return out
    }
}

object PatternIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "patterns",
        name = "Chart patterns",
        description = "Engulfing, hammer, shooting star and doji candles (range >= 0.5 ATR) and double tops/bottoms from confirmed swings, with their status. Descriptive only: no probability of success is implied.",
        parameters = listOf(
            ParameterSpec("candles", "Show candlestick patterns (1 = yes)", 1.0, 0.0, 1.0),
            ParameterSpec("swingLeft", "Swing bars left", 5.0, 1.0, 50.0),
            ParameterSpec("swingRight", "Swing confirmation bars", 3.0, 1.0, 50.0),
        ),
        outputs = emptyList(),
        requiredData = RequiredData.OHLC,
        placement = Placement.OVERLAY,
    )

    override fun warmup(params: Map<String, Double>) = 14

    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val r = resolve(params)
        val found = PatternDetector.detect(candles, PatternDetector.Params(swingLeft = r.int("swingLeft"), swingRight = r.int("swingRight")))
        val annotations = mutableListOf<Annotation>()
        val segments = mutableListOf<LevelSegment>()
        for (d in found) {
            val color = when (d.bias) { Bias.BULLISH -> "#16a34a"; Bias.BEARISH -> "#dc2626"; Bias.NEUTRAL -> "#94a3b8" }
            if (d.points.size == 1) {
                if (r.int("candles") == 0) continue
                val short = when (d.type) { "Bullish engulfing" -> "BuE"; "Bearish engulfing" -> "BeE"; "Hammer" -> "Ham"; "Shooting star" -> "SS"; else -> "Doji" }
                annotations += Annotation(d.startIndex, d.knownAt, d.points[0].price, short, if (d.bias == Bias.BEARISH) AnnotationPosition.ABOVE else AnnotationPosition.BELOW, color)
            } else {
                val top = d.type == "Double top"
                val tag = if (top) "DT" else "DB"
                val peak = d.points.last()
                annotations += Annotation(peak.index, d.detectedAt, peak.price, tag, if (top) AnnotationPosition.ABOVE else AnnotationPosition.BELOW, color)
                if (d.status != PatternStatus.DEVELOPING) {
                    annotations += Annotation(d.knownAt, d.knownAt, d.confirmationLevel!!, "$tag ${d.status.name.lowercase()}", if (top) AnnotationPosition.BELOW else AnnotationPosition.ABOVE, if (d.status == PatternStatus.CONFIRMED) color else "#94a3b8")
                }
                segments += LevelSegment(d.points.first().index, d.endIndex, d.detectedAt, d.confirmationLevel!!, null, "$tag neckline", color)
            }
        }
        return IndicatorResult(emptyMap(), 14, annotations.sortedBy { it.index }, segments)
    }
}
