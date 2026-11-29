package dev.yveskalume.yvedge.server.live

import com.google.protobuf.ByteString
import com.google.protobuf.MessageLite
import com.xtrader.protocol.openapi.v2.ProtoOAAccountAuthRes
import com.xtrader.protocol.openapi.v2.ProtoOAApplicationAuthReq
import com.xtrader.protocol.openapi.v2.ProtoOAApplicationAuthRes
import com.xtrader.protocol.openapi.v2.ProtoOAAssetListRes
import com.xtrader.protocol.openapi.v2.ProtoOAErrorRes
import com.xtrader.protocol.openapi.v2.ProtoOAGetAccountListByAccessTokenReq
import com.xtrader.protocol.openapi.v2.ProtoOAGetAccountListByAccessTokenRes
import com.xtrader.protocol.openapi.v2.ProtoOAGetTrendbarsReq
import com.xtrader.protocol.openapi.v2.ProtoOAGetTrendbarsRes
import com.xtrader.protocol.openapi.v2.ProtoOAReconcileRes
import com.xtrader.protocol.openapi.v2.ProtoOARefreshTokenReq
import com.xtrader.protocol.openapi.v2.ProtoOARefreshTokenRes
import com.xtrader.protocol.openapi.v2.ProtoOASpotEvent
import com.xtrader.protocol.openapi.v2.ProtoOASubscribeSpotsRes
import com.xtrader.protocol.openapi.v2.ProtoOASymbolByIdRes
import com.xtrader.protocol.openapi.v2.ProtoOASymbolsListRes
import com.xtrader.protocol.openapi.v2.ProtoOATraderRes
import com.xtrader.protocol.openapi.v2.model.ProtoOAAsset
import com.xtrader.protocol.openapi.v2.model.ProtoOACtidTraderAccount
import com.xtrader.protocol.openapi.v2.model.ProtoOALightSymbol
import com.xtrader.protocol.openapi.v2.model.ProtoOAOrder
import com.xtrader.protocol.openapi.v2.model.ProtoOAOrderStatus
import com.xtrader.protocol.openapi.v2.model.ProtoOAOrderType
import com.xtrader.protocol.openapi.v2.model.ProtoOAPayloadType
import com.xtrader.protocol.openapi.v2.model.ProtoOAPosition
import com.xtrader.protocol.openapi.v2.model.ProtoOAPositionStatus
import com.xtrader.protocol.openapi.v2.model.ProtoOASymbol
import com.xtrader.protocol.openapi.v2.model.ProtoOATradeData
import com.xtrader.protocol.openapi.v2.model.ProtoOATradeSide
import com.xtrader.protocol.openapi.v2.model.ProtoOATrader
import com.xtrader.protocol.openapi.v2.model.ProtoOATrendbar
import com.xtrader.protocol.openapi.v2.model.ProtoOATrendbarPeriod
import com.xtrader.protocol.proto.commons.ProtoMessage
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Minimal cTrader Open API server for tests: plain TCP, same framing and messages. Accepts one
 * access token; [validToken] can be rotated through the refresh flow. Records every request.
 */
class FakeCTraderServer(var validToken: String = "good-token", private val refreshToken: String = "refresh-1") : AutoCloseable {
    private val server = ServerSocket(0)
    val port: Int get() = server.localPort
    val received = CopyOnWriteArrayList<Int>()
    private val clients = CopyOnWriteArrayList<Socket>()
    @Volatile private var out: DataOutputStream? = null
    /** Trendbars returned by history requests (low/deltas in 1/100000). */
    var trendbars: List<ProtoOATrendbar> = emptyList()

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                clients += s
                thread(isDaemon = true) { serve(s) }
            }
        }
    }

    private fun serve(s: Socket) {
        val input = DataInputStream(s.getInputStream())
        val o = DataOutputStream(s.getOutputStream())
        out = o
        try {
            while (true) {
                val len = input.readInt()
                val buf = ByteArray(len)
                input.readFully(buf)
                val m = ProtoMessage.parseFrom(buf)
                received += m.payloadType
                if (m.payloadType == 51) continue
                respond(o, m)
            }
        } catch (_: Exception) {
        }
    }

    private fun send(o: DataOutputStream, type: Int, msg: MessageLite, id: String?) = synchronized(o) {
        val b = ProtoMessage.newBuilder().setPayloadType(type).setPayload(ByteString.copyFrom(msg.toByteArray()))
        if (id != null) b.clientMsgId = id
        val bytes = b.build().toByteArray()
        o.writeInt(bytes.size); o.write(bytes); o.flush()
    }

    private fun error(o: DataOutputStream, id: String, code: String) =
        send(o, ProtoOAPayloadType.PROTO_OA_ERROR_RES_VALUE, ProtoOAErrorRes.newBuilder().setErrorCode(code).setDescription("test").build(), id)

    private fun respond(o: DataOutputStream, m: ProtoMessage) {
        val id = m.clientMsgId
        val p = m.payload
        when (m.payloadType) {
            ProtoOAPayloadType.PROTO_OA_APPLICATION_AUTH_REQ_VALUE -> {
                val r = ProtoOAApplicationAuthReq.parseFrom(p)
                if (r.clientSecret != "secret") error(o, id, "CH_CLIENT_AUTH_FAILURE")
                else send(o, ProtoOAPayloadType.PROTO_OA_APPLICATION_AUTH_RES_VALUE, ProtoOAApplicationAuthRes.getDefaultInstance(), id)
            }
            ProtoOAPayloadType.PROTO_OA_GET_ACCOUNTS_BY_ACCESS_TOKEN_REQ_VALUE -> {
                val r = ProtoOAGetAccountListByAccessTokenReq.parseFrom(p)
                if (r.accessToken != validToken) error(o, id, "CH_ACCESS_TOKEN_INVALID")
                else send(o, ProtoOAPayloadType.PROTO_OA_GET_ACCOUNTS_BY_ACCESS_TOKEN_RES_VALUE, ProtoOAGetAccountListByAccessTokenRes.newBuilder().setAccessToken(r.accessToken)
                    .addCtidTraderAccount(ProtoOACtidTraderAccount.newBuilder().setCtidTraderAccountId(999).setIsLive(true).setBrokerTitleShort("LiveBroker"))
                    .addCtidTraderAccount(ProtoOACtidTraderAccount.newBuilder().setCtidTraderAccountId(42).setIsLive(false).setBrokerTitleShort("DemoBroker")).build(), id)
            }
            ProtoOAPayloadType.PROTO_OA_REFRESH_TOKEN_REQ_VALUE -> {
                val r = ProtoOARefreshTokenReq.parseFrom(p)
                if (r.refreshToken != refreshToken) error(o, id, "CH_ACCESS_TOKEN_INVALID") else {
                    validToken = "refreshed-token"
                    send(o, ProtoOAPayloadType.PROTO_OA_REFRESH_TOKEN_RES_VALUE, ProtoOARefreshTokenRes.newBuilder().setAccessToken(validToken).setTokenType("bearer").setExpiresIn(2_628_000).setRefreshToken("refresh-2").build(), id)
                }
            }
            ProtoOAPayloadType.PROTO_OA_ACCOUNT_AUTH_REQ_VALUE -> send(o, ProtoOAPayloadType.PROTO_OA_ACCOUNT_AUTH_RES_VALUE, ProtoOAAccountAuthRes.newBuilder().setCtidTraderAccountId(42).build(), id)
            ProtoOAPayloadType.PROTO_OA_SYMBOLS_LIST_REQ_VALUE -> send(o, ProtoOAPayloadType.PROTO_OA_SYMBOLS_LIST_RES_VALUE, ProtoOASymbolsListRes.newBuilder().setCtidTraderAccountId(42)
                .addSymbol(ProtoOALightSymbol.newBuilder().setSymbolId(1).setSymbolName("EURUSD").setEnabled(true))
                .addSymbol(ProtoOALightSymbol.newBuilder().setSymbolId(41).setSymbolName("GOLD").setEnabled(true))
                .addSymbol(ProtoOALightSymbol.newBuilder().setSymbolId(2).setSymbolName("GBPUSD").setEnabled(true)).build(), id)
            ProtoOAPayloadType.PROTO_OA_SUBSCRIBE_SPOTS_REQ_VALUE -> send(o, ProtoOAPayloadType.PROTO_OA_SUBSCRIBE_SPOTS_RES_VALUE, ProtoOASubscribeSpotsRes.newBuilder().setCtidTraderAccountId(42).build(), id)
            ProtoOAPayloadType.PROTO_OA_GET_TRENDBARS_REQ_VALUE -> {
                val r = ProtoOAGetTrendbarsReq.parseFrom(p)
                send(o, ProtoOAPayloadType.PROTO_OA_GET_TRENDBARS_RES_VALUE, ProtoOAGetTrendbarsRes.newBuilder().setCtidTraderAccountId(42).setPeriod(ProtoOATrendbarPeriod.M1).setSymbolId(r.symbolId)
                    .addAllTrendbar(trendbars.filter { it.utcTimestampInMinutes * 60_000L in r.fromTimestamp until r.toTimestamp }).build(), id)
            }
            ProtoOAPayloadType.PROTO_OA_TRADER_REQ_VALUE -> send(o, ProtoOAPayloadType.PROTO_OA_TRADER_RES_VALUE, ProtoOATraderRes.newBuilder().setCtidTraderAccountId(42)
                .setTrader(ProtoOATrader.newBuilder().setCtidTraderAccountId(42).setBalance(1_234_567).setMoneyDigits(2).setDepositAssetId(7).setLeverageInCents(3000)).build(), id)
            ProtoOAPayloadType.PROTO_OA_ASSET_LIST_REQ_VALUE -> send(o, ProtoOAPayloadType.PROTO_OA_ASSET_LIST_RES_VALUE, ProtoOAAssetListRes.newBuilder().setCtidTraderAccountId(42)
                .addAsset(ProtoOAAsset.newBuilder().setAssetId(7).setName("USD")).build(), id)
            ProtoOAPayloadType.PROTO_OA_RECONCILE_REQ_VALUE -> send(o, ProtoOAPayloadType.PROTO_OA_RECONCILE_RES_VALUE, ProtoOAReconcileRes.newBuilder().setCtidTraderAccountId(42)
                .addPosition(ProtoOAPosition.newBuilder().setPositionId(5).setPositionStatus(ProtoOAPositionStatus.POSITION_STATUS_OPEN).setSwap(-120).setMoneyDigits(2).setPrice(1.1).setStopLoss(1.09)
                    .setTradeData(ProtoOATradeData.newBuilder().setSymbolId(1).setVolume(2_500_000).setTradeSide(ProtoOATradeSide.BUY).setOpenTimestamp(1_000)))
                .addOrder(ProtoOAOrder.newBuilder().setOrderId(6).setOrderType(ProtoOAOrderType.LIMIT).setOrderStatus(ProtoOAOrderStatus.ORDER_STATUS_ACCEPTED).setLimitPrice(2000.0)
                    .setTradeData(ProtoOATradeData.newBuilder().setSymbolId(41).setVolume(1_000).setTradeSide(ProtoOATradeSide.SELL))).build(), id)
            ProtoOAPayloadType.PROTO_OA_SYMBOL_BY_ID_REQ_VALUE -> send(o, ProtoOAPayloadType.PROTO_OA_SYMBOL_BY_ID_RES_VALUE, ProtoOASymbolByIdRes.newBuilder().setCtidTraderAccountId(42)
                .addSymbol(ProtoOASymbol.newBuilder().setSymbolId(1).setDigits(5).setPipPosition(4).setLotSize(10_000_000).setMinVolume(100_000).setStepVolume(100_000))
                .addSymbol(ProtoOASymbol.newBuilder().setSymbolId(41).setDigits(2).setPipPosition(1).setLotSize(10_000).setMinVolume(100).setStepVolume(100)).build(), id)
            else -> error(o, id, "UNSUPPORTED_MESSAGE")
        }
    }

    /** Pushes a spot event to the connected client. Omit a side to simulate partial updates. */
    fun spot(symbolId: Long, bid: Long?, ask: Long?, timestamp: Long) {
        val o = out ?: error("no client")
        val b = ProtoOASpotEvent.newBuilder().setCtidTraderAccountId(42).setSymbolId(symbolId).setTimestamp(timestamp)
        bid?.let { b.bid = it }; ask?.let { b.ask = it }
        send(o, ProtoOAPayloadType.PROTO_OA_SPOT_EVENT_VALUE, b.build(), null)
    }

    /** Drops every client connection (simulates a network failure). */
    fun dropClients() { clients.forEach { runCatching { it.close() } }; clients.clear() }

    override fun close() { dropClients(); server.close() }
}
