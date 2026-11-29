package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.live.Quote
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import kotlinx.serialization.Serializable

/** Receives everything a live provider produces. Called from provider threads. */
interface LiveSink {
    fun onQuote(quote: Quote)
    /** The connection dropped or the provider stopped; the service decides whether to reconnect. */
    fun onDisconnected(reason: String)
    fun onInfo(message: String) {}
}

/**
 * Replaceable source of real-time prices (and, for brokers, read-only account data). Providers
 * do not reconnect on their own: [LiveMarketService] owns the reconnection policy.
 */
interface LiveDataProvider {
    val id: String
    val name: String
    /** True for the offline simulator: data shown must be labelled as not live. */
    val simulated: Boolean

    /** Connects, authenticates and subscribes; returns when quotes can start flowing. Throws on failure. */
    suspend fun start(instruments: List<Instrument>, sink: LiveSink)
    suspend fun stop()

    /** Completed M1 bars in [from, to) for gap recovery. May return bid-only bars. */
    suspend fun history(instrument: Instrument, from: Long, to: Long): List<MarketBar>

    /** Provider clock (the simulator runs its own). */
    fun now(): Long = System.currentTimeMillis()

    /** How fast the provider clock runs relative to real time (1 for live feeds). */
    val clockRate: Double get() = 1.0

    /** Read-only broker access, when the provider is a broker. */
    val broker: BrokerReadOnly? get() = null
}

@Serializable
data class BrokerAccount(
    val accountId: Long,
    val broker: String,
    val live: Boolean,
    val currency: String,
    val balance: BigDecimalAsString,
    val leverage: String,
    val accountType: String,
)

@Serializable
data class BrokerPosition(
    val id: Long,
    val symbol: String,
    val side: Side,
    val lots: BigDecimalAsString,
    val price: Double?,
    val stopLoss: Double?,
    val takeProfit: Double?,
    val openedAt: Long?,
    val swap: BigDecimalAsString,
    val commission: BigDecimalAsString,
)

@Serializable
data class BrokerOrder(
    val id: Long,
    val symbol: String,
    val side: Side,
    val type: String,
    val lots: BigDecimalAsString,
    val price: Double?,
    val stopLoss: Double?,
    val takeProfit: Double?,
    val createdAt: Long?,
)

/** Contract specification as reported by the broker, to compare with the local [Instrument]. */
@Serializable
data class BrokerSymbolSpec(
    val symbol: String,
    val brokerSymbol: String,
    val digits: Int,
    val pipSize: BigDecimalAsString,
    val contractSize: BigDecimalAsString?,
    val minLots: BigDecimalAsString?,
    val lotStep: BigDecimalAsString?,
)

/** Read-only view of a broker account. There is deliberately no method that places or changes orders. */
interface BrokerReadOnly {
    suspend fun account(): BrokerAccount
    suspend fun positions(): List<BrokerPosition>
    suspend fun orders(): List<BrokerOrder>
    suspend fun symbolSpecs(): List<BrokerSymbolSpec>
}
