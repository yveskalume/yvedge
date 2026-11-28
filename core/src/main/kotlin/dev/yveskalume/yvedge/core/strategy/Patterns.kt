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
 * doji, double and triple tops/bottoms, head and shoulders and its inverse, triangles
 * (ascending, descending, symmetrical), rising/falling wedges, rectangles and bull/bear flags.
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
        out += threePeaks(c, atr, p, top = true)
        out += threePeaks(c, atr, p, top = false)
        out += geometric(c, atr, p)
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

/**
 * Triple top / head and shoulders (and their bullish mirrors) from three consecutive confirmed
 * swing highs P1, P2, P3 with the deepest swing low between each pair (T1, T2):
 * - Triple top: all three peaks within `peakToleranceAtr` x ATR; neckline = the lower trough
 *   (horizontal).
 * - Head and shoulders: P2 above both shoulders by at least 0.5 ATR, shoulders within 2 x
 *   `peakToleranceAtr` x ATR of each other; neckline = the line through T1 and T2.
 * Both need troughs at least `minNecklineDepthAtr` x ATR below the lower shoulder/peak. Developing
 * once P3 is confirmed; confirmed by a close beyond the neckline; invalidated by a close beyond the
 * highest peak first.
 */
private fun threePeaks(c: List<Candle>, atr: List<Double?>, p: PatternDetector.Params, top: Boolean): List<PatternDetection> {
    val sw = MarketStructure.swings(c, p.swingLeft, p.swingRight)
    val peaks = sw.filter { it.type == if (top) SwingType.HIGH else SwingType.LOW }
    val troughs = sw.filter { it.type == if (top) SwingType.LOW else SwingType.HIGH }
    val s = if (top) 1.0 else -1.0
    val out = mutableListOf<PatternDetection>()
    var lastUsed = -1
    for (j in 2 until peaks.size) {
        val (p1, p2, p3) = Triple(peaks[j - 2], peaks[j - 1], peaks[j])
        if (p1.index <= lastUsed) continue
        val a = atr[p3.index] ?: continue
        if (p3.index - p1.index > 2 * p.maxBarsBetween || p2.index - p1.index < p.minBarsBetween || p3.index - p2.index < p.minBarsBetween) continue
        val t1 = troughs.filter { it.index > p1.index && it.index < p2.index }.minByOrNull { s * it.price } ?: continue
        val t2 = troughs.filter { it.index > p2.index && it.index < p3.index }.minByOrNull { s * it.price } ?: continue
        val m = listOf(p1, p2, p3).map { s * it.price }
        val tol = p.peakToleranceAtr * a
        val isTriple = m.max() - m.min() <= tol
        val isHs = !isTriple && m[1] - maxOf(m[0], m[2]) >= 0.5 * a && kotlin.math.abs(m[0] - m[2]) <= 2 * tol
        if (!isTriple && !isHs) continue
        val lowestShoulder = minOf(m[0], m[2])
        if (lowestShoulder - maxOf(s * t1.price, s * t2.price) < p.minNecklineDepthAtr * a) continue
        // Neckline value at bar t (mirrored space).
        val neck: (Int) -> Double = if (isTriple) { _ -> minOf(s * t1.price, s * t2.price) } else { t ->
            s * t1.price + (s * t2.price - s * t1.price) * (t - t1.index).toDouble() / (t2.index - t1.index)
        }
        val extreme = m.max()
        var status = PatternStatus.DEVELOPING
        var knownAt = p3.confirmedAt
        for (t in p3.confirmedAt + 1 until c.size) {
            val close = s * c[t].close
            if (close < neck(t)) { status = PatternStatus.CONFIRMED; knownAt = t; break }
            if (close > extreme) { status = PatternStatus.INVALIDATED; knownAt = t; break }
        }
        val name = when {
            isTriple && top -> "Triple top"; isTriple -> "Triple bottom"
            top -> "Head and shoulders"; else -> "Inverse head and shoulders"
        }
        val confirmLevel = s * neck(if (status == PatternStatus.DEVELOPING) c.lastIndex else knownAt)
        out += PatternDetection(
            type = name,
            bias = if (top) Bias.BEARISH else Bias.BULLISH,
            points = listOf(
                PatternPoint(p1.index, p1.price, if (isTriple) "1" else "LS"), PatternPoint(t1.index, t1.price, "T1"),
                PatternPoint(p2.index, p2.price, if (isTriple) "2" else "H"), PatternPoint(t2.index, t2.price, "T2"),
                PatternPoint(p3.index, p3.price, if (isTriple) "3" else "RS"),
            ),
            startIndex = p1.index,
            endIndex = if (status == PatternStatus.DEVELOPING) c.lastIndex else knownAt,
            confirmationLevel = confirmLevel,
            invalidationLevel = s * extreme,
            status = status,
            detectedAt = p3.confirmedAt,
            knownAt = knownAt,
            explanation = "%s: peaks %.5f / %.5f / %.5f, neckline %s. %s".format(
                name, p1.price, p2.price, p3.price,
                if (isTriple) "%.5f (horizontal)".format(confirmLevel) else "through %.5f and %.5f".format(t1.price, t2.price),
                when (status) {
                    PatternStatus.DEVELOPING -> "Waiting for a close beyond the neckline."
                    PatternStatus.CONFIRMED -> "Confirmed by a close beyond the neckline."
                    PatternStatus.INVALIDATED -> "Invalidated: price closed beyond the highest peak first."
                },
            ),
        )
        lastUsed = p3.index
    }
    return out
}

private data class Line(val slope: Double, val intercept: Double) {
    fun at(i: Int) = intercept + slope * i
}

private fun fit(points: List<Swing>): Line {
    val n = points.size.toDouble()
    val mx = points.sumOf { it.index.toDouble() } / n
    val my = points.sumOf { it.price } / n
    val sxx = points.sumOf { (it.index - mx) * (it.index - mx) }
    val slope = if (sxx == 0.0) 0.0 else points.sumOf { (it.index - mx) * (it.price - my) } / sxx
    return Line(slope, my - slope * mx)
}

/**
 * Triangles, wedges, rectangles and flags from trendlines fitted (least squares) through the last
 * 4-6 confirmed swings (at least two highs and two lows) spanning at most 2 x `maxBarsBetween`
 * bars. Line moves are measured in ATR over the pattern span:
 * - flat: moves less than 0.5 ATR; rising/falling: moves more than 0.5 ATR;
 * - converging: the gap between the lines shrinks to below 70% of its starting width;
 * - every swing lies within 0.5 ATR of its line.
 * Rectangle (both flat), ascending triangle (flat top, rising lows), descending triangle (falling
 * highs, flat bottom), symmetrical triangle (falling highs, rising lows), rising wedge (both rising,
 * converging; bearish), falling wedge (both falling, converging; bullish). A flag is a parallel
 * channel of at most 30 bars sloping against a pole of at least 3 ATR in the preceding 15 bars.
 * Confirmed by a close beyond the line in the pattern's direction (either line for neutral
 * rectangles and symmetrical triangles), invalidated by a close beyond the other line first.
 */
private fun geometric(c: List<Candle>, atr: List<Double?>, p: PatternDetector.Params): List<PatternDetection> {
    val sw = MarketStructure.swings(c, p.swingLeft, p.swingRight)
    val out = mutableListOf<PatternDetection>()
    var lastUsed = -1
    for (e in sw.indices) {
        val end = sw[e]
        val window = sw.subList(maxOf(0, e - 5), e + 1).filter { it.index > lastUsed && it.index >= end.index - 2 * p.maxBarsBetween }
        val highs = window.filter { it.type == SwingType.HIGH }
        val lows = window.filter { it.type == SwingType.LOW }
        if (highs.size < 2 || lows.size < 2) continue
        val a = atr[end.index] ?: continue
        val start = window.first().index
        val span = (end.index - start).coerceAtLeast(1)
        val up = fit(highs); val lo = fit(lows)
        if (highs.any { kotlin.math.abs(it.price - up.at(it.index)) > 0.5 * a } || lows.any { kotlin.math.abs(it.price - lo.at(it.index)) > 0.5 * a }) continue
        val w0 = up.at(start) - lo.at(start); val w1 = up.at(end.index) - lo.at(end.index)
        if (w0 <= 0 || w1 <= 0) continue
        val dH = up.slope * span / a; val dL = lo.slope * span / a
        val converging = w1 < 0.7 * w0
        val flat = { d: Double -> kotlin.math.abs(d) < 0.5 }
        val poleFrom = maxOf(0, start - 15)
        val pole = (c[start].close - c[poleFrom].close) / a
        val parallel = !converging && kotlin.math.abs(dH - dL) < 1.0
        val (name, bias) = when {
            parallel && span <= 30 && pole >= 3 && dH < -0.3 && dL < -0.3 -> "Bull flag" to Bias.BULLISH
            parallel && span <= 30 && pole <= -3 && dH > 0.3 && dL > 0.3 -> "Bear flag" to Bias.BEARISH
            flat(dH) && flat(dL) -> "Rectangle" to Bias.NEUTRAL
            flat(dH) && dL > 0.5 && converging -> "Ascending triangle" to Bias.BULLISH
            dH < -0.5 && flat(dL) && converging -> "Descending triangle" to Bias.BEARISH
            dH < -0.5 && dL > 0.5 -> "Symmetrical triangle" to Bias.NEUTRAL
            dH > 0.5 && dL > 0.5 && converging -> "Rising wedge" to Bias.BEARISH
            dH < -0.5 && dL < -0.5 && converging -> "Falling wedge" to Bias.BULLISH
            else -> continue
        }
        var status = PatternStatus.DEVELOPING
        var knownAt = end.confirmedAt
        var finalBias = bias
        var direction = ""
        for (t in end.confirmedAt + 1 until c.size) {
            val close = c[t].close
            val brokeUp = close > up.at(t); val brokeDown = close < lo.at(t)
            if (!brokeUp && !brokeDown) continue
            knownAt = t
            direction = if (brokeUp) "upward" else "downward"
            status = when (bias) {
                Bias.NEUTRAL -> { finalBias = if (brokeUp) Bias.BULLISH else Bias.BEARISH; PatternStatus.CONFIRMED }
                Bias.BULLISH -> if (brokeUp) PatternStatus.CONFIRMED else PatternStatus.INVALIDATED
                Bias.BEARISH -> if (brokeDown) PatternStatus.CONFIRMED else PatternStatus.INVALIDATED
            }
            break
        }
        val at = if (status == PatternStatus.DEVELOPING) c.lastIndex else knownAt
        val confirm = when (finalBias) { Bias.BULLISH -> up.at(at); Bias.BEARISH -> lo.at(at); Bias.NEUTRAL -> null }
        val invalid = when (finalBias) { Bias.BULLISH -> lo.at(at); Bias.BEARISH -> up.at(at); Bias.NEUTRAL -> null }
        out += PatternDetection(
            type = name,
            bias = finalBias,
            points = window.map { PatternPoint(it.index, it.price, if (it.type == SwingType.HIGH) "H" else "L") },
            startIndex = start,
            endIndex = at,
            confirmationLevel = confirm,
            invalidationLevel = invalid,
            status = status,
            detectedAt = end.confirmedAt,
            knownAt = knownAt,
            explanation = "%s over %d bars: upper line moves %+.1f ATR, lower line %+.1f ATR%s%s. %s".format(
                name, span, dH, dL, if (converging) ", converging" else "", if (name.endsWith("flag")) ", pole %+.1f ATR".format(pole) else "",
                when (status) {
                    PatternStatus.DEVELOPING -> "Waiting for a close beyond a trendline."
                    PatternStatus.CONFIRMED -> "Confirmed by a $direction close beyond the trendline."
                    PatternStatus.INVALIDATED -> "Invalidated by a $direction close beyond the opposite trendline."
                },
            ),
        )
        lastUsed = end.index
    }
    return out
}

object PatternIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "patterns",
        name = "Chart patterns",
        description = "Engulfing, hammer, shooting star and doji candles (range >= 0.5 ATR); double/triple tops and bottoms and (inverse) head and shoulders from confirmed swings, with their status. Descriptive only: no probability of success is implied.",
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
                val top = d.bias == Bias.BEARISH
                val tag = when (d.type) {
                    "Double top" -> "DT"; "Double bottom" -> "DB"; "Triple top" -> "TT"; "Triple bottom" -> "TB"
                    "Head and shoulders" -> "H&S"; "Inverse head and shoulders" -> "iH&S"
                    "Ascending triangle" -> "AscTri"; "Descending triangle" -> "DescTri"; "Symmetrical triangle" -> "SymTri"
                    "Rising wedge" -> "RWedge"; "Falling wedge" -> "FWedge"; "Rectangle" -> "Rect"
                    "Bull flag" -> "BullFlag"; else -> "BearFlag"
                }
                if (d.confirmationLevel == null) {
                    // Neutral and still developing: just label it.
                    annotations += Annotation(d.points.last().index, d.detectedAt, d.points.last().price, tag, AnnotationPosition.ABOVE, color)
                    continue
                }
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
