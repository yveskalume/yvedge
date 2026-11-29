package dev.yveskalume.yvedge.server.live

import com.xtrader.protocol.openapi.v2.model.ProtoOAPayloadType
import com.xtrader.protocol.openapi.v2.model.ProtoOATrendbar
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.live.Quote
import dev.yveskalume.yvedge.core.market.Instrument
import kotlinx.coroutines.runBlocking
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CTraderProviderTest {
    private class Sink : LiveSink {
        val quotes = CopyOnWriteArrayList<Quote>()
        val disconnects = CopyOnWriteArrayList<String>()
        override fun onQuote(quote: Quote) { quotes += quote }
        override fun onDisconnected(reason: String) { disconnects += reason }
    }

    private fun provider(server: FakeCTraderServer, token: String = "good-token", secret: String = "secret", refreshed: MutableList<Pair<String, String>> = mutableListOf()) =
        CTraderProvider({ CTraderSettings("127.0.0.1", demo = true, port = server.port, tls = false, clientId = "id", clientSecret = secret, accessToken = token, refreshToken = "refresh-1", accountId = null) },
            { a, r -> refreshed += a to r })

    private fun waitFor(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) { require(System.currentTimeMillis() < end) { "timed out" }; Thread.sleep(20) }
    }

    @Test
    fun `authenticates, maps symbols and streams quotes with partial spot updates`() = runBlocking {
        FakeCTraderServer().use { server ->
            val p = provider(server)
            val sink = Sink()
            p.start(listOf(Instrument.EURUSD, Instrument.XAUUSD), sink)
            val types = server.received.toList()
            assertEquals(listOf(
                ProtoOAPayloadType.PROTO_OA_APPLICATION_AUTH_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_GET_ACCOUNTS_BY_ACCESS_TOKEN_REQ_VALUE,
                ProtoOAPayloadType.PROTO_OA_ACCOUNT_AUTH_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_SYMBOLS_LIST_REQ_VALUE, ProtoOAPayloadType.PROTO_OA_SUBSCRIBE_SPOTS_REQ_VALUE,
            ), types.filter { it != 51 })
            server.spot(1, 110_002, 110_004, 1_700_000_000_000)
            server.spot(1, null, 110_006, 1_700_000_001_000)  // ask only
            server.spot(41, 203_456_789, 203_459_789, 1_700_000_002_000) // "GOLD" mapped to XAUUSD
            server.spot(2, 1, 2, 1_700_000_003_000) // not subscribed by us
            waitFor { sink.quotes.size >= 3 }
            assertEquals(Quote("EURUSD", 1_700_000_000_000, 1.10002, 1.10004), sink.quotes[0])
            assertEquals(Quote("EURUSD", 1_700_000_001_000, 1.10002, 1.10006), sink.quotes[1])
            assertEquals(Quote("XAUUSD", 1_700_000_002_000, 2034.568, 2034.598), sink.quotes[2])
            Thread.sleep(100)
            assertEquals(3, sink.quotes.size)
            p.stop()
        }
    }

    @Test
    fun `refreshes an invalid access token and uses the demo account on the demo host`() = runBlocking {
        FakeCTraderServer(validToken = "new").use { server ->
            val refreshed = mutableListOf<Pair<String, String>>()
            val p = provider(server, token = "expired", refreshed = refreshed)
            p.start(listOf(Instrument.EURUSD), Sink())
            assertEquals(listOf("refreshed-token" to "refresh-2"), refreshed)
            assertTrue(ProtoOAPayloadType.PROTO_OA_REFRESH_TOKEN_REQ_VALUE in server.received)
            assertEquals(42L, p.account().accountId)
            p.stop()
        }
    }

    @Test
    fun `bad application credentials fail with the broker's error code`() {
        FakeCTraderServer().use { server ->
            val e = assertFailsWith<CTraderException> { runBlocking { provider(server, secret = "wrong").start(listOf(Instrument.EURUSD), Sink()) } }
            assertEquals("CH_CLIENT_AUTH_FAILURE", e.code)
        }
    }

    @Test
    fun `history decodes trendbars and read-only account data`() = runBlocking {
        FakeCTraderServer().use { server ->
            val t = 28_333_333L // minutes
            server.trendbars = listOf(ProtoOATrendbar.newBuilder().setLow(109_990).setDeltaOpen(10).setDeltaHigh(25).setDeltaClose(5).setVolume(37).setUtcTimestampInMinutes(t.toInt()).build())
            val p = provider(server)
            p.start(listOf(Instrument.EURUSD, Instrument.XAUUSD), Sink())
            val bars = p.history(Instrument.EURUSD, t * 60_000 - 60_000, t * 60_000 + 120_000)
            val b = bars.single()
            assertEquals(t * 60_000, b.time)
            assertEquals(listOf(1.1, 1.10015, 1.0999, 1.09995), listOf(b.bid.open, b.bid.high, b.bid.low, b.bid.close))
            assertNull(b.ask)
            val acct = p.account()
            assertEquals(BigDecimal("12345.67"), acct.balance)
            assertEquals("USD", acct.currency)
            assertEquals("1:30", acct.leverage)
            val pos = p.positions().single()
            assertEquals(Side.BUY, pos.side)
            assertEquals(BigDecimal("0.25"), pos.lots) // 25 000.00 units / 100 000
            assertEquals(BigDecimal("-1.20"), pos.swap)
            val order = p.orders().single()
            assertEquals("XAUUSD", order.symbol)
            assertEquals(BigDecimal("0.10"), order.lots) // 10.00 oz / 100
            val specs = p.symbolSpecs().associateBy { it.symbol }
            assertEquals(BigDecimal("100000"), specs.getValue("EURUSD").contractSize)
            assertEquals(BigDecimal("0.01"), specs.getValue("EURUSD").minLots)
            assertEquals(BigDecimal("0.0001"), specs.getValue("EURUSD").pipSize)
            assertEquals(BigDecimal("100"), specs.getValue("XAUUSD").contractSize)
            assertEquals("GOLD", specs.getValue("XAUUSD").brokerSymbol)
            p.stop()
        }
    }

    @Test
    fun `a dropped connection is reported to the sink`() = runBlocking {
        FakeCTraderServer().use { server ->
            val sink = Sink()
            val p = provider(server)
            p.start(listOf(Instrument.EURUSD), sink)
            server.dropClients()
            waitFor { sink.disconnects.isNotEmpty() }
            p.stop()
        }
    }
}
