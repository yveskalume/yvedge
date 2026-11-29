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

/**
 * Market structure with explicit, configurable rules:
 *
 * - **Swings**: pivot highs/lows with `left` bars before and `right` confirmation bars after
 *   ([MarketStructure.swings]). Drawn on the pivot bar, known only at its confirmation bar.
 * - **HH / LH / HL / LL**: a swing high is HH when above the previous swing high, LH when below
 *   (EQH when equal); swing lows likewise (HL, LL, EQL).
 * - **BOS / CHoCH**: a candle CLOSE beyond the most recent confirmed, unbroken swing high (low) is
 *   a bullish (bearish) break. It is a Break of Structure when it agrees with the current
 *   structure direction (or there is none yet) and a Change of Character when it reverses it.
 *   Each swing level can be broken once.
 * - **Support / resistance zones**: swings from the last `zoneLookback` bars clustered within
 *   `zoneAtr` x ATR(14) of the last bar (a zone is at most twice that wide); clusters with at
 *   least `minTouches` swings are zones.
 *   The `maxZones` with the most touches (ties: closest to price) are kept, padded by 0.1 ATR.
 *   Zones describe the market as of the last bar shown.
 */
object MarketStructureIndicator : Indicator {
    override val metadata = IndicatorMetadata(
        id = "structure",
        name = "Market structure (swings, BOS, CHoCH, S/R)",
        description = "Swing highs/lows labelled HH/LH/HL/LL once confirmed, Break of Structure and Change of Character on closes beyond the last swing, and clustered support/resistance zones.",
        parameters = listOf(
            ParameterSpec("left", "Swing bars left", 5.0, 1.0, 50.0),
            ParameterSpec("right", "Swing confirmation bars", 3.0, 1.0, 50.0),
            ParameterSpec("zoneLookback", "Zone lookback (bars)", 300.0, 20.0, 5000.0),
            ParameterSpec("zoneAtr", "Zone clustering (x ATR)", 0.3, 0.05, 5.0, integer = false),
            ParameterSpec("minTouches", "Min touches per zone", 3.0, 1.0, 10.0),
            ParameterSpec("maxZones", "Max zones shown", 4.0, 0.0, 20.0),
        ),
        outputs = emptyList(),
        requiredData = RequiredData.OHLC,
        placement = Placement.OVERLAY,
    )

    private const val UP = "#16a34a"
    private const val DOWN = "#dc2626"
    private const val NEUTRAL = "#94a3b8"
    private const val ZONE = "#3b82f6"

    override fun warmup(params: Map<String, Double>) = resolve(params).let { it.int("left") + it.int("right") }

    override fun compute(candles: List<Candle>, params: Map<String, Double>): IndicatorResult {
        val p = resolve(params)
        val swings = MarketStructure.swings(candles, p.int("left"), p.int("right"))
        val annotations = mutableListOf<Annotation>()
        val segments = mutableListOf<LevelSegment>()

        var prevHigh: Double? = null
        var prevLow: Double? = null
        for (s in swings) {
            if (s.type == SwingType.HIGH) {
                val label = when { prevHigh == null -> "H"; s.price > prevHigh -> "HH"; s.price < prevHigh -> "LH"; else -> "EQH" }
                annotations += Annotation(s.index, s.confirmedAt, s.price, label, AnnotationPosition.ABOVE, NEUTRAL)
                prevHigh = s.price
            } else {
                val label = when { prevLow == null -> "L"; s.price > prevLow -> "HL"; s.price < prevLow -> "LL"; else -> "EQL" }
                annotations += Annotation(s.index, s.confirmedAt, s.price, label, AnnotationPosition.BELOW, NEUTRAL)
                prevLow = s.price
            }
        }

        // Structure breaks, walking forward in time with only confirmed swings.
        val byConfirmation = swings.groupBy { it.confirmedAt }
        var lastHigh: Swing? = null
        var lastLow: Swing? = null
        var direction = 0
        for (k in candles.indices) {
            byConfirmation[k]?.forEach { s -> if (s.type == SwingType.HIGH) lastHigh = s else lastLow = s }
            // A swing confirmed on this bar can only be broken from the next bar on.
            val close = candles[k].close
            val h = lastHigh
            if (h != null && h.confirmedAt < k && close > h.price) {
                val kind = if (direction < 0) "CHoCH" else "BOS"
                annotations += Annotation(k, k, h.price, kind, AnnotationPosition.ABOVE, UP)
                segments += LevelSegment(h.index, k, k, h.price, null, kind, UP)
                direction = 1
                lastHigh = null
            }
            val l = lastLow
            if (l != null && l.confirmedAt < k && close < l.price) {
                val kind = if (direction > 0) "CHoCH" else "BOS"
                annotations += Annotation(k, k, l.price, kind, AnnotationPosition.BELOW, DOWN)
                segments += LevelSegment(l.index, k, k, l.price, null, kind, DOWN)
                direction = -1
                lastLow = null
            }
        }

        // Support / resistance zones as of the last bar.
        val last = candles.lastIndex
        val atr = Series.atr(candles, 14).lastOrNull()
        if (atr != null && last >= 0) {
            val recent = swings.filter { it.index >= last - p.int("zoneLookback") }
            val tol = p.getValue("zoneAtr") * atr
            val close = candles[last].close
            val zones = MarketStructure.clusters(recent.map { it.price }, tol, maxWidth = 2 * tol)
                .filter { it.third >= p.int("minTouches") }
                .sortedWith(compareByDescending<Triple<Double, Double, Int>> { it.third }.thenBy { kotlin.math.abs((it.first + it.second) / 2 - close) })
                .take(p.int("maxZones"))
            val pad = 0.1 * atr
            for ((lo, hi, touches) in zones) {
                val members = recent.filter { it.price in lo..hi }
                val resistance = (lo + hi) / 2 > close
                segments += LevelSegment(
                    fromIndex = members.minOf { it.index }, toIndex = last, knownAt = members.maxOf { it.confirmedAt },
                    price = lo - pad, priceTo = hi + pad, label = "${if (resistance) "Resistance" else "Support"} ($touches touches)",
                    color = ZONE,
                )
            }
        }
        return IndicatorResult(emptyMap(), warmup(params), annotations.sortedBy { it.index }, segments)
    }
}
