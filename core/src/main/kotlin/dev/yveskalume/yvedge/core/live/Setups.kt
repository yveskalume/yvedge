package dev.yveskalume.yvedge.core.live

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.risk.SizingResult
import dev.yveskalume.yvedge.core.strategy.Condition
import kotlinx.serialization.Serializable
import kotlin.math.abs

@Serializable
enum class SetupStatus {
    /** The strategy's entry conditions were met on the latest closed candle; still actionable. */
    CONFIRMED,
    /** Not acted on within its validity window. */
    EXPIRED,
    /** A safety rule or the market invalidated it (see [TradeSetup.statusReason]). */
    INVALIDATED,
}

/**
 * A live trading opportunity produced by a strategy on closed candles. It is decision support for
 * MANUAL execution at the user's broker: nothing here places orders.
 */
@Serializable
data class TradeSetup(
    val id: String,
    val symbol: String,
    val side: Side,
    val strategyKey: String,
    val strategyName: String,
    /** Close time of the candle on which the strategy signalled. */
    val detectedAt: Long,
    val bidAtDetection: Double,
    val askAtDetection: Double,
    /** Executable price at detection (ask for buys, bid for sells). */
    val proposedEntry: Double,
    val stopLoss: Double,
    val takeProfit: Double?,
    val sizing: SizingResult?,
    val spreadAtDetection: Double,
    val typicalSpread: Double?,
    val expiresAt: Long,
    val invalidationConditions: List<String>,
    val conditions: List<Condition>,
    val warnings: List<String>,
    val status: SetupStatus,
    val statusReason: String = "",
    val statusChangedAt: Long,
) {
    val riskDistance: Double get() = abs(proposedEntry - stopLoss)
}

/** Everything the safety rules need to know about "now". */
@Serializable
data class MarketCheck(
    val now: Long,
    val quote: Quote?,
    val maxQuoteAgeMs: Long,
    val marketOpen: Boolean,
    /** Median recent spread, null when not enough quotes yet. */
    val typicalSpread: Double?,
    /** Spread is too wide above this multiple of the typical spread. */
    val maxSpreadMultiple: Double,
    /** Absolute spread limit in price units (null = none). */
    val maxSpread: Double?,
    /** Setup is invalidated when price moved more than this fraction of the stop distance past the entry. */
    val maxEntryDeviationR: Double,
    val dailyLossReached: Boolean,
    /** News filter result at [now] for the setup's symbol (null = filter not configured). */
    val news: dev.yveskalume.yvedge.core.calendar.NewsCheck? = null,
    /** Whether a NOT_EVALUATED news check blocks entries (policy SKIP_ENTRY). */
    val newsUnavailableBlocks: Boolean = false,
)

object SetupRules {

    fun spreadProblem(quote: Quote, c: MarketCheck): String? {
        val s = quote.spread
        c.maxSpread?.let { if (s > it) return "Spread %.5f is above the limit %.5f".format(s, it) }
        c.typicalSpread?.let { t -> if (t > 0 && s > t * c.maxSpreadMultiple) return "Spread %.5f is more than %.1fx the typical %.5f".format(s, c.maxSpreadMultiple, t) }
        return null
    }

    /** Reasons a setup must not be presented as actionable right now. Empty = OK. */
    fun blockers(setup: TradeSetup, c: MarketCheck): List<String> {
        val out = mutableListOf<String>()
        val q = c.quote
        when {
            q == null -> out += "No live price"
            c.now - q.time > c.maxQuoteAgeMs -> out += "Market data is stale (last price ${(c.now - q.time) / 1000}s old)"
            else -> spreadProblem(q, c)?.let { out += it }
        }
        if (!c.marketOpen) out += "Market is closed"
        if (c.now >= setup.expiresAt) out += "Signal expired"
        if (c.dailyLossReached) out += "Daily loss limit reached"
        newsProblem(c)?.let { out += it }
        val sizing = setup.sizing
        if (sizing == null) out += "Instrument specification missing: position size unknown"
        else if (!sizing.ok) out += sizing.messages.ifEmpty { listOf("Position size outside the risk budget") }.joinToString(" ")
        if (q != null) movedProblem(setup, q, c)?.let { out += it }
        return out
    }

    fun newsProblem(c: MarketCheck): String? {
        val n = c.news ?: return null
        return when {
            n.status == dev.yveskalume.yvedge.core.calendar.NewsStatus.BLOCKED -> "News blackout: ${n.reason}"
            n.status == dev.yveskalume.yvedge.core.calendar.NewsStatus.NOT_EVALUATED && c.newsUnavailableBlocks -> "News filter could not be evaluated: ${n.reason}"
            else -> null
        }
    }

    /** Price-based invalidation: stop already touched, or entry chased too far. */
    fun movedProblem(setup: TradeSetup, q: Quote, c: MarketCheck): String? {
        val r = setup.riskDistance
        return if (setup.side == Side.BUY) {
            when {
                q.bid <= setup.stopLoss -> "Price reached the stop loss before entry"
                q.ask - setup.proposedEntry > c.maxEntryDeviationR * r -> "Price moved %.2f R above the proposed entry".format((q.ask - setup.proposedEntry) / r)
                else -> null
            }
        } else {
            when {
                q.ask >= setup.stopLoss -> "Price reached the stop loss before entry"
                setup.proposedEntry - q.bid > c.maxEntryDeviationR * r -> "Price moved %.2f R below the proposed entry".format((setup.proposedEntry - q.bid) / r)
                else -> null
            }
        }
    }

    /**
     * Next status of a CONFIRMED setup. Expiry wins over other reasons; anything else that blocks
     * the setup invalidates it. EXPIRED and INVALIDATED are final.
     */
    fun update(setup: TradeSetup, c: MarketCheck): TradeSetup {
        if (setup.status != SetupStatus.CONFIRMED) return setup
        if (c.now >= setup.expiresAt) return setup.copy(status = SetupStatus.EXPIRED, statusReason = "Not acted on before it expired", statusChangedAt = c.now)
        val q = c.quote
        // Transient conditions (stale data, wide spread, closed market) are warnings while live;
        // only market moves and limits that cannot recover invalidate the setup.
        // A scheduled news blackout is known in advance and outlasts most signals, so it invalidates.
        val blackout = c.news?.takeIf { it.status == dev.yveskalume.yvedge.core.calendar.NewsStatus.BLOCKED }?.let { "News blackout: ${it.reason}" }
        val hard = listOfNotNull(q?.let { movedProblem(setup, it, c) }, if (c.dailyLossReached) "Daily loss limit reached" else null, blackout)
        return if (hard.isNotEmpty()) setup.copy(status = SetupStatus.INVALIDATED, statusReason = hard.joinToString("; "), statusChangedAt = c.now) else setup
    }

    fun invalidationConditions(side: Side, stop: Double, entry: Double, maxDevR: Double, expiresAt: Long, newsFilter: Boolean = false): List<String> {
        val r = abs(entry - stop)
        return listOfNotNull(
            "Price trades through the stop loss %.5f before entry".format(stop),
            if (side == Side.BUY) "Ask rises above %.5f (%.2f R past the entry)".format(entry + maxDevR * r, maxDevR)
            else "Bid falls below %.5f (%.2f R past the entry)".format(entry - maxDevR * r, maxDevR),
            "Not entered before %s UTC".format(java.time.Instant.ofEpochMilli(expiresAt).toString().take(16).replace('T', ' ')),
            "Market data becomes stale, the spread widens beyond the limit, or the market closes (entry blocked)",
            if (newsFilter) "A scheduled news blackout starts before entry" else null,
        )
    }
}

/** A trade the user placed manually at their broker, recorded for the journal. */
@Serializable
data class LiveTradeRecord(
    val id: String,
    val setupId: String?,
    val symbol: String,
    val side: Side,
    val lots: BigDecimalAsString,
    val entryPrice: BigDecimalAsString,
    val entryTime: Long,
    val stopLoss: BigDecimalAsString?,
    val takeProfit: BigDecimalAsString?,
    val exitPrice: BigDecimalAsString? = null,
    val exitTime: Long? = null,
    /** Actual commission charged by the broker, account currency (positive number). */
    val commission: BigDecimalAsString = java.math.BigDecimal.ZERO,
    /** Actual swap/financing, account currency (negative = paid). */
    val swap: BigDecimalAsString = java.math.BigDecimal.ZERO,
    val notes: String = "",
    val strategyName: String = "",
    val entryReason: String = "",
)

object LiveTrades {
    private val mc = java.math.MathContext.DECIMAL64

    /**
     * Turns a closed manual trade into a journal [dev.yveskalume.yvedge.core.execution.Trade] using the
     * instrument's contract specification. Gross P&L is converted to the account currency exactly
     * when the account currency is the quote or base currency; otherwise this throws.
     */
    fun toTrade(r: LiveTradeRecord, instrument: dev.yveskalume.yvedge.core.market.Instrument, accountCurrency: String, id: Long): dev.yveskalume.yvedge.core.execution.Trade {
        val exit = r.exitPrice ?: throw IllegalArgumentException("Trade ${r.id} is still open")
        val exitTime = r.exitTime ?: throw IllegalArgumentException("Trade ${r.id} has no exit time")
        fun money(quoteAmount: java.math.BigDecimal, rate: java.math.BigDecimal) = when (accountCurrency) {
            instrument.quoteCurrency -> quoteAmount
            instrument.baseCurrency -> quoteAmount.divide(rate, mc)
            else -> throw dev.yveskalume.yvedge.core.execution.ConversionUnavailableException("Cannot convert ${instrument.quoteCurrency} to $accountCurrency")
        }
        val sign = java.math.BigDecimal(if (r.side == Side.BUY) 1 else -1)
        val gross = money((exit - r.entryPrice) * sign * r.lots * instrument.contractSize, exit).setScale(2, java.math.RoundingMode.HALF_EVEN)
        val commission = r.commission.abs().setScale(2, java.math.RoundingMode.HALF_EVEN)
        val swap = r.swap.setScale(2, java.math.RoundingMode.HALF_EVEN)
        val net = gross - commission + swap
        val risk = r.stopLoss?.let { money((r.entryPrice - it).abs() * r.lots * instrument.contractSize, it).add(commission).setScale(2, java.math.RoundingMode.HALF_EVEN) }
        return dev.yveskalume.yvedge.core.execution.Trade(
            id = id, positionId = id, symbol = r.symbol, side = r.side, lots = r.lots,
            entryTime = r.entryTime, entryPrice = r.entryPrice, exitTime = exitTime, exitPrice = exit,
            stopLoss = r.stopLoss, takeProfit = r.takeProfit, grossPnl = gross, commission = commission, swap = swap, netPnl = net,
            riskAmount = risk, rMultiple = risk?.takeIf { it.signum() > 0 }?.let { net.divide(it, 2, java.math.RoundingMode.HALF_EVEN) },
            exitReason = dev.yveskalume.yvedge.core.execution.ExitReason.MANUAL, ambiguous = false, gapped = false,
            spreadAtEntry = java.math.BigDecimal.ZERO, askSource = dev.yveskalume.yvedge.core.execution.AskSource.DATA,
            source = "live-manual", entryReason = r.entryReason, exitNote = "Recorded manually from the broker",
        )
    }
}
