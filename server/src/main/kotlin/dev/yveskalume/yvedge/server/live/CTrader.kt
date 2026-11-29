package dev.yveskalume.yvedge.server.live

import com.google.protobuf.ByteString
import com.google.protobuf.MessageLite
import com.xtrader.protocol.openapi.v2.ProtoOAAccountAuthReq
import com.xtrader.protocol.openapi.v2.ProtoOAApplicationAuthReq
import com.xtrader.protocol.openapi.v2.ProtoOAAssetListReq
import com.xtrader.protocol.openapi.v2.ProtoOAAssetListRes
import com.xtrader.protocol.openapi.v2.ProtoOAErrorRes
import com.xtrader.protocol.openapi.v2.ProtoOAGetAccountListByAccessTokenReq
import com.xtrader.protocol.openapi.v2.ProtoOAGetAccountListByAccessTokenRes
import com.xtrader.protocol.openapi.v2.ProtoOAGetTrendbarsReq
import com.xtrader.protocol.openapi.v2.ProtoOAGetTrendbarsRes
import com.xtrader.protocol.openapi.v2.model.ProtoOAPayloadType
import com.xtrader.protocol.openapi.v2.ProtoOAReconcileReq
import com.xtrader.protocol.openapi.v2.ProtoOAReconcileRes
import com.xtrader.protocol.openapi.v2.ProtoOARefreshTokenReq
import com.xtrader.protocol.openapi.v2.ProtoOARefreshTokenRes
import com.xtrader.protocol.openapi.v2.ProtoOASpotEvent
import com.xtrader.protocol.openapi.v2.ProtoOASubscribeSpotsReq
import com.xtrader.protocol.openapi.v2.ProtoOASymbolByIdReq
import com.xtrader.protocol.openapi.v2.ProtoOASymbolByIdRes
import com.xtrader.protocol.openapi.v2.ProtoOASymbolsListReq
import com.xtrader.protocol.openapi.v2.ProtoOASymbolsListRes
import com.xtrader.protocol.openapi.v2.model.ProtoOATradeSide
import com.xtrader.protocol.openapi.v2.ProtoOATraderReq
import com.xtrader.protocol.openapi.v2.ProtoOATraderRes
import com.xtrader.protocol.openapi.v2.model.ProtoOATrendbarPeriod
import com.xtrader.protocol.proto.commons.ProtoErrorRes
import com.xtrader.protocol.proto.commons.ProtoHeartbeatEvent
import com.xtrader.protocol.proto.commons.ProtoMessage
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.live.Quote
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocketFactory

class CTraderException(val code: String, message: String) : RuntimeException("$code: $message")

/**
 * One cTrader Open API connection: TLS TCP, each frame = 4-byte big-endian length + serialized
 * [ProtoMessage] (as in Spotware's official clients). Requests are matched to responses by
 * clientMsgId; everything else is passed to [onEvent]. Sends a heartbeat when idle for 10 s.
 */
class CTraderConnection(
    private val host: String,
    private val port: Int,
    private val tls: Boolean,
    private val onEvent: (ProtoMessage) -> Unit,
    private val onClosed: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<ProtoMessage>>()
    private val ids = AtomicLong()
    private val writeLock = Mutex()
    private lateinit var socket: Socket
    private lateinit var out: DataOutputStream
    @Volatile private var lastSent = 0L
    @Volatile var lastReceived = 0L
        private set
    @Volatile private var closed = false

    fun open() {
        val raw = Socket()
        raw.connect(InetSocketAddress(host, port), 15_000)
        socket = if (tls) (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) else raw
        socket.tcpNoDelay = true
        out = DataOutputStream(socket.getOutputStream().buffered())
        lastReceived = System.currentTimeMillis()
        val input = DataInputStream(socket.getInputStream().buffered())
        scope.launch { readLoop(input) }
        scope.launch {
            while (isActive && !closed) {
                delay(5_000)
                if (System.currentTimeMillis() - lastSent >= 10_000) runCatching { send(ProtoHeartbeatEvent.getDefaultInstance(), HEARTBEAT) }
            }
        }
    }

    private fun readLoop(input: DataInputStream) {
        try {
            while (!closed) {
                val len = input.readInt()
                if (len < 0 || len > 15_000_000) throw IllegalStateException("Invalid frame length $len")
                val buf = ByteArray(len)
                input.readFully(buf)
                lastReceived = System.currentTimeMillis()
                val msg = ProtoMessage.parseFrom(buf)
                if (msg.payloadType == HEARTBEAT) continue
                val waiter = if (msg.hasClientMsgId()) pending.remove(msg.clientMsgId) else null
                if (waiter != null) waiter.complete(msg) else onEvent(msg)
            }
        } catch (e: Exception) {
            close(if (e is EOFException) "Server closed the connection" else (e.message ?: e.toString()))
        }
    }

    suspend fun send(message: MessageLite, payloadType: Int, clientMsgId: String? = null) {
        val b = ProtoMessage.newBuilder().setPayloadType(payloadType).setPayload(ByteString.copyFrom(message.toByteArray()))
        if (clientMsgId != null) b.clientMsgId = clientMsgId
        val bytes = b.build().toByteArray()
        writeLock.withLock {
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            lastSent = System.currentTimeMillis()
        }
    }

    /** Sends a request and waits for the matching response; error responses throw [CTraderException]. */
    suspend fun request(message: MessageLite, payloadType: Int, expected: Int, timeoutMs: Long = 15_000): ProtoMessage {
        val id = "y" + ids.incrementAndGet()
        val d = CompletableDeferred<ProtoMessage>()
        pending[id] = d
        try {
            send(message, payloadType, id)
            val res = withTimeout(timeoutMs) { d.await() }
            when (res.payloadType) {
                expected -> return res
                OA_ERROR -> ProtoOAErrorRes.parseFrom(res.payload).let { throw CTraderException(it.errorCode, it.description) }
                COMMON_ERROR -> ProtoErrorRes.parseFrom(res.payload).let { throw CTraderException(it.errorCode, it.description) }
                else -> throw CTraderException("UNEXPECTED", "Expected payload $expected, got ${res.payloadType}")
            }
        } finally {
            pending.remove(id)
        }
    }

    fun close(reason: String = "Closed by client") {
        if (closed) return
        closed = true
        runCatching { socket.close() }
        pending.values.forEach { it.completeExceptionally(IllegalStateException("Connection closed: $reason")) }
        pending.clear()
        scope.cancel()
        onClosed(reason)
    }

    companion object {
        const val HEARTBEAT = 51
        const val COMMON_ERROR = 50
        val OA_ERROR = ProtoOAPayloadType.PROTO_OA_ERROR_RES_VALUE
    }
}

/** Settings needed to reach a cTrader account. Secrets come from the [CredentialStore]. */
data class CTraderSettings(
    val host: String,
    /** Demo or live environment; must match the account (cTrader rejects the other host). */
    val demo: Boolean,
    val port: Int = 5035,
    val tls: Boolean = true,
    val clientId: String,
    val clientSecret: String,
    val accessToken: String,
    val refreshToken: String?,
    /** Account to use; null = the first account of the environment matching [host]. */
    val accountId: Long?,
)

/**
 * cTrader Open API provider (free with a demo account at any cTrader broker; needs an Open API
 * application). Streams spot bid/ask, fetches M1 trendbars for gap recovery and gives read-only
 * account data. No trading messages are ever sent.
 */
class CTraderProvider(
    private val settings: () -> CTraderSettings,
    private val onTokensRefreshed: (accessToken: String, refreshToken: String) -> Unit,
) : LiveDataProvider, BrokerReadOnly {
    override val id = "ctrader"
    override val name = "cTrader Open API"
    override val simulated = false
    override val broker: BrokerReadOnly get() = this

    private var conn: CTraderConnection? = null
    private var accountId = 0L
    private var live = false
    private var brokerName = ""
    /** our symbol -> broker symbol id, and back. */
    private val symbolIds = ConcurrentHashMap<String, Long>()
    private val symbolNames = ConcurrentHashMap<Long, String>()
    private val brokerSymbolNames = ConcurrentHashMap<Long, String>()
    private val lastBid = ConcurrentHashMap<Long, Long>()
    private val lastAsk = ConcurrentHashMap<Long, Long>()
    private val historyLock = Mutex()
    private var lastHistoryRequest = 0L
    @Volatile private var instruments: List<Instrument> = emptyList()

    override suspend fun start(instruments: List<Instrument>, sink: LiveSink) {
        this.instruments = instruments
        val s = settings()
        val c = CTraderConnection(s.host, s.port, s.tls, onEvent = { handle(it, sink) }, onClosed = { sink.onDisconnected(it) })
        conn = c
        try {
            c.open()
            c.request(ProtoOAApplicationAuthReq.newBuilder().setClientId(s.clientId).setClientSecret(s.clientSecret).build(),
                ProtoOAPayloadType.PROTO_OA_APPLICATION_AUTH_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_APPLICATION_AUTH_RES_VALUE)
            var token = s.accessToken
            val accounts = try {
                accountsFor(c, token)
            } catch (e: CTraderException) {
                val refresh = s.refreshToken
                if (refresh == null || !e.code.contains("TOKEN", ignoreCase = true)) throw e
                token = refreshTokens(c, refresh)
                accountsFor(c, token)
            }
            val isDemoHost = s.demo
            val acct = (if (s.accountId != null) accounts.ctidTraderAccountList.firstOrNull { it.ctidTraderAccountId == s.accountId }
                else accounts.ctidTraderAccountList.firstOrNull { it.isLive == !isDemoHost })
                ?: throw CTraderException("NO_ACCOUNT", "No ${if (isDemoHost) "demo" else "live"} cTrader account is available for this access token")
            if (acct.isLive == isDemoHost) throw CTraderException("WRONG_HOST", "Account ${acct.ctidTraderAccountId} belongs to the ${if (acct.isLive) "live" else "demo"} environment")
            accountId = acct.ctidTraderAccountId
            live = acct.isLive
            brokerName = acct.brokerTitleShort
            c.request(ProtoOAAccountAuthReq.newBuilder().setCtidTraderAccountId(accountId).setAccessToken(token).build(),
                ProtoOAPayloadType.PROTO_OA_ACCOUNT_AUTH_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_ACCOUNT_AUTH_RES_VALUE)
            mapSymbols(c, instruments, sink)
            if (symbolIds.isEmpty()) throw CTraderException("NO_SYMBOLS", "None of ${instruments.joinToString { it.symbol }} were found at the broker")
            c.request(ProtoOASubscribeSpotsReq.newBuilder().setCtidTraderAccountId(accountId).addAllSymbolId(symbolIds.values).setSubscribeToSpotTimestamp(true).build(),
                ProtoOAPayloadType.PROTO_OA_SUBSCRIBE_SPOTS_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_SUBSCRIBE_SPOTS_RES_VALUE)
            sink.onInfo("Connected to $brokerName ${if (live) "live" else "demo"} account $accountId; streaming ${symbolIds.keys.joinToString()}")
        } catch (e: Exception) {
            c.close("Start failed: ${e.message}")
            throw e
        }
    }

    private suspend fun accountsFor(c: CTraderConnection, token: String): ProtoOAGetAccountListByAccessTokenRes =
        ProtoOAGetAccountListByAccessTokenRes.parseFrom(c.request(ProtoOAGetAccountListByAccessTokenReq.newBuilder().setAccessToken(token).build(),
            ProtoOAPayloadType.PROTO_OA_GET_ACCOUNTS_BY_ACCESS_TOKEN_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_GET_ACCOUNTS_BY_ACCESS_TOKEN_RES_VALUE).payload)

    private suspend fun refreshTokens(c: CTraderConnection, refresh: String): String {
        val r = ProtoOARefreshTokenRes.parseFrom(c.request(ProtoOARefreshTokenReq.newBuilder().setRefreshToken(refresh).build(),
            ProtoOAPayloadType.PROTO_OA_REFRESH_TOKEN_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_REFRESH_TOKEN_RES_VALUE).payload)
        onTokensRefreshed(r.accessToken, r.refreshToken)
        return r.accessToken
    }

    private suspend fun mapSymbols(c: CTraderConnection, instruments: List<Instrument>, sink: LiveSink) {
        val list = ProtoOASymbolsListRes.parseFrom(c.request(ProtoOASymbolsListReq.newBuilder().setCtidTraderAccountId(accountId).build(),
            ProtoOAPayloadType.PROTO_OA_SYMBOLS_LIST_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_SYMBOLS_LIST_RES_VALUE).payload)
        symbolIds.clear(); symbolNames.clear(); brokerSymbolNames.clear()
        for (inst in instruments) {
            val wanted = aliases(inst.symbol)
            val match = list.symbolList.filter { it.enabled || !it.hasEnabled() }.firstOrNull { normalise(it.symbolName) in wanted }
            if (match == null) { sink.onInfo("${inst.symbol} not found at the broker"); continue }
            symbolIds[inst.symbol] = match.symbolId
            symbolNames[match.symbolId] = inst.symbol
            brokerSymbolNames[match.symbolId] = match.symbolName
        }
    }

    private fun handle(msg: ProtoMessage, sink: LiveSink) {
        when (msg.payloadType) {
            ProtoOAPayloadType.PROTO_OA_SPOT_EVENT_VALUE -> {
                val e = ProtoOASpotEvent.parseFrom(msg.payload)
                val symbol = symbolNames[e.symbolId] ?: return
                // Spot events only carry the side(s) that changed.
                if (e.hasBid()) lastBid[e.symbolId] = e.bid
                if (e.hasAsk()) lastAsk[e.symbolId] = e.ask
                val bid = lastBid[e.symbolId] ?: return
                val ask = lastAsk[e.symbolId] ?: return
                val time = if (e.hasTimestamp() && e.timestamp > 0) e.timestamp else System.currentTimeMillis()
                sink.onQuote(Quote(symbol, time, price(bid, symbol), price(ask, symbol)))
            }
            ProtoOAPayloadType.PROTO_OA_ACCOUNTS_TOKEN_INVALIDATED_EVENT_VALUE -> conn?.close("Access token invalidated by cTrader")
            ProtoOAPayloadType.PROTO_OA_CLIENT_DISCONNECT_EVENT_VALUE -> conn?.close("Disconnected by cTrader")
            ProtoOAPayloadType.PROTO_OA_ACCOUNT_DISCONNECT_EVENT_VALUE -> conn?.close("Account session ended by cTrader")
            else -> {}
        }
    }

    /** Prices are integers in 1/100000 of a unit; rounded to the instrument's precision. */
    private fun price(raw: Long, symbol: String): Double {
        val inst = instruments.firstOrNull { it.symbol == symbol }
        val p = raw / 100_000.0
        return inst?.roundPrice(p)?.toDouble() ?: p
    }

    override suspend fun stop() {
        conn?.close("Stopped")
        conn = null
    }

    override suspend fun history(instrument: Instrument, from: Long, to: Long): List<MarketBar> {
        val c = conn ?: throw IllegalStateException("Not connected")
        val symbolId = symbolIds[instrument.symbol] ?: return emptyList()
        val out = mutableListOf<MarketBar>()
        var start = from
        // Chunks of one day; historical requests are spaced to respect the rate limit.
        while (start < to) {
            val end = minOf(to, start + 86_400_000L)
            val res = historyLock.withLock {
                val wait = 250 - (System.currentTimeMillis() - lastHistoryRequest)
                if (wait > 0) delay(wait)
                lastHistoryRequest = System.currentTimeMillis()
                ProtoOAGetTrendbarsRes.parseFrom(c.request(
                    ProtoOAGetTrendbarsReq.newBuilder().setCtidTraderAccountId(accountId).setSymbolId(symbolId)
                        .setPeriod(ProtoOATrendbarPeriod.M1).setFromTimestamp(start).setToTimestamp(end).build(),
                    ProtoOAPayloadType.PROTO_OA_GET_TRENDBARS_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_GET_TRENDBARS_RES_VALUE, 30_000).payload)
            }
            for (tb in res.trendbarList) {
                val t = tb.utcTimestampInMinutes * 60_000L
                if (t < from || t >= to) continue
                val low = tb.low
                fun p(raw: Long) = instrument.roundPrice(raw / 100_000.0).toDouble()
                out += MarketBar(Candle(t, p(low + tb.deltaOpen), p(low + tb.deltaHigh), p(low), p(low + tb.deltaClose), tb.volume.toDouble()), null)
            }
            start = end
        }
        val now = System.currentTimeMillis()
        return out.filter { it.time + 60_000 <= now }.distinctBy { it.time }.sortedBy { it.time }
    }

    // ---------------------------------------------------------------- read-only broker data

    override suspend fun account(): BrokerAccount {
        val c = conn ?: throw IllegalStateException("Not connected")
        val t = ProtoOATraderRes.parseFrom(c.request(ProtoOATraderReq.newBuilder().setCtidTraderAccountId(accountId).build(),
            ProtoOAPayloadType.PROTO_OA_TRADER_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_TRADER_RES_VALUE).payload).trader
        val assets = ProtoOAAssetListRes.parseFrom(c.request(ProtoOAAssetListReq.newBuilder().setCtidTraderAccountId(accountId).build(),
            ProtoOAPayloadType.PROTO_OA_ASSET_LIST_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_ASSET_LIST_RES_VALUE).payload).assetList
        val digits = if (t.hasMoneyDigits()) t.moneyDigits else 2
        return BrokerAccount(
            accountId = accountId,
            broker = brokerName.ifEmpty { t.brokerName },
            live = live,
            currency = assets.firstOrNull { it.assetId == t.depositAssetId }?.name ?: "asset ${t.depositAssetId}",
            balance = BigDecimal.valueOf(t.balance, digits),
            leverage = if (t.hasLeverageInCents()) "1:${t.leverageInCents / 100}" else "n/a",
            accountType = t.accountType.name,
        )
    }

    private suspend fun reconcile(): ProtoOAReconcileRes {
        val c = conn ?: throw IllegalStateException("Not connected")
        return ProtoOAReconcileRes.parseFrom(c.request(ProtoOAReconcileReq.newBuilder().setCtidTraderAccountId(accountId).build(),
            ProtoOAPayloadType.PROTO_OA_RECONCILE_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_RECONCILE_RES_VALUE).payload)
    }

    private fun lots(volumeCents: Long, symbol: String): BigDecimal {
        // Volume is in cents of units; lots = units / contract size.
        val inst = instruments.firstOrNull { it.symbol == symbol }
        val units = BigDecimal.valueOf(volumeCents, 2)
        return if (inst == null) units else units.divide(inst.contractSize, MathContext.DECIMAL64).setScale(2, RoundingMode.HALF_EVEN)
    }

    override suspend fun positions(): List<BrokerPosition> = reconcile().positionList.map { p ->
        val sym = symbolNames[p.tradeData.symbolId] ?: "id ${p.tradeData.symbolId}"
        val md = if (p.hasMoneyDigits()) p.moneyDigits else 2
        BrokerPosition(p.positionId, sym, if (p.tradeData.tradeSide == ProtoOATradeSide.BUY) Side.BUY else Side.SELL, lots(p.tradeData.volume, sym),
            if (p.hasPrice()) p.price else null, if (p.hasStopLoss()) p.stopLoss else null, if (p.hasTakeProfit()) p.takeProfit else null,
            if (p.tradeData.hasOpenTimestamp()) p.tradeData.openTimestamp else null, BigDecimal.valueOf(p.swap, md), BigDecimal.valueOf(p.commission, md))
    }

    override suspend fun orders(): List<BrokerOrder> = reconcile().orderList.map { o ->
        val sym = symbolNames[o.tradeData.symbolId] ?: "id ${o.tradeData.symbolId}"
        BrokerOrder(o.orderId, sym, if (o.tradeData.tradeSide == ProtoOATradeSide.BUY) Side.BUY else Side.SELL, o.orderType.name, lots(o.tradeData.volume, sym),
            when { o.hasLimitPrice() -> o.limitPrice; o.hasStopPrice() -> o.stopPrice; else -> null },
            if (o.hasStopLoss()) o.stopLoss else null, if (o.hasTakeProfit()) o.takeProfit else null,
            if (o.tradeData.hasOpenTimestamp()) o.tradeData.openTimestamp else null)
    }

    override suspend fun symbolSpecs(): List<BrokerSymbolSpec> {
        val c = conn ?: throw IllegalStateException("Not connected")
        if (symbolIds.isEmpty()) return emptyList()
        val res = ProtoOASymbolByIdRes.parseFrom(c.request(ProtoOASymbolByIdReq.newBuilder().setCtidTraderAccountId(accountId).addAllSymbolId(symbolIds.values).build(),
            ProtoOAPayloadType.PROTO_OA_SYMBOL_BY_ID_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_SYMBOL_BY_ID_RES_VALUE).payload)
        return res.symbolList.map { s ->
            // lotSize, minVolume and stepVolume are in cents of units.
            val contract = if (s.hasLotSize() && s.lotSize > 0) BigDecimal.valueOf(s.lotSize, 2) else null
            fun plain(x: BigDecimal) = x.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }
            fun inLots(v: Long) = contract?.let { plain(BigDecimal.valueOf(v, 2).divide(it, MathContext.DECIMAL64)) }
            BrokerSymbolSpec(
                symbol = symbolNames[s.symbolId] ?: "id ${s.symbolId}",
                brokerSymbol = brokerSymbolNames[s.symbolId] ?: "",
                digits = s.digits,
                pipSize = BigDecimal.ONE.movePointLeft(s.pipPosition),
                contractSize = contract?.let { plain(it) },
                minLots = if (s.hasMinVolume()) inLots(s.minVolume) else null,
                lotStep = if (s.hasStepVolume()) inLots(s.stepVolume) else null,
            )
        }
    }

    companion object {
        const val DEMO_HOST = "demo.ctraderapi.com"
        const val LIVE_HOST = "live.ctraderapi.com"
        const val AUTH_URI = "https://openapi.ctrader.com/apps/auth"
        const val TOKEN_URI = "https://openapi.ctrader.com/apps/token"

        fun normalise(name: String) = name.uppercase().filter { it.isLetterOrDigit() }

        /** Accepted broker names for our symbols (brokers differ: EURUSD, EUR/USD, XAUUSD, GOLD, ...). */
        fun aliases(symbol: String): Set<String> = when (symbol) {
            "XAUUSD" -> setOf("XAUUSD", "GOLD", "GOLDUSD")
            else -> setOf(normalise(symbol))
        }
    }
}
