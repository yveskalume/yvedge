package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.server.AppContext
import dev.yveskalume.yvedge.server.AppJson
import dev.yveskalume.yvedge.server.module
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveApiTest {
    private val day = Instant.parse("2024-01-08T00:00:00Z").toEpochMilli() // Monday

    /** Synthetic random-walk M1 bars (not market data) with a 0.2 pip spread. */
    private fun synthetic(minutes: Int): List<MarketBar> {
        val rnd = Random(3)
        var p = 1.1
        return (0 until minutes).map { i ->
            val o = p; val c = o + (rnd.nextDouble() - 0.5) * 0.0006
            val h = maxOf(o, c) + rnd.nextDouble() * 0.0002; val l = minOf(o, c) - rnd.nextDouble() * 0.0002
            p = c
            val r = { x: Double -> Math.round(x * 100000) / 100000.0 }
            val t = day + i * 60_000L
            MarketBar(Candle(t, r(o), r(h), r(l), r(c), 5.0), Candle(t, r(o) + 0.00002, r(h) + 0.00002, r(l) + 0.00002, r(c) + 0.00002, 5.0))
        }
    }

    private suspend fun ApplicationTestBuilder.call(method: String, path: String, body: String? = null): Pair<HttpStatusCode, JsonElement> {
        val res = when (method) {
            "GET" -> client.get(path)
            "PUT" -> client.put(path) { contentType(ContentType.Application.Json); setBody(body ?: "{}") }
            else -> client.post(path) { contentType(ContentType.Application.Json); setBody(body ?: "{}") }
        }
        val text = res.bodyAsText()
        return res.status to (if (text.isBlank()) JsonObject(emptyMap()) else AppJson.parseToJsonElement(text))
    }

    private fun waitFor(timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) { require(System.currentTimeMillis() < end) { "timed out" }; Thread.sleep(50) }
    }

    @Test
    fun `credentials are write-only and OAuth stores tokens`() {
        val dir = Files.createTempDirectory("yvedge-live-api")
        val urls = CopyOnWriteArrayList<String>()
        testApplication {
            val ctx = AppContext(dir, providers = emptyList(), credentialStore = MemoryCredentialStore(),
                tokenExchanger = { url -> urls += url; """{"accessToken":"acc-123","refreshToken":"ref-456","expiresIn":2628000}""" })
            application { module(ctx) }
            val (s1, status) = call("PUT", "/api/live/credentials", """{"clientId":"my-client","clientSecret":"super-secret"}""")
            assertEquals(HttpStatusCode.OK, s1)
            assertEquals("true", status.jsonObject["clientSecret"]!!.jsonPrimitive.content)
            assertFalse(status.toString().contains("super-secret"), "secret values are never returned")
            val (_, auth) = call("GET", "/api/live/ctrader/auth-url")
            val url = auth.jsonObject["url"]!!.jsonPrimitive.content
            assertTrue(url.startsWith("https://openapi.ctrader.com/apps/auth?client_id=my-client"))
            assertTrue(url.contains("scope=accounts"), "read-only scope")
            val noRedirect = createClient { followRedirects = false }
            val cb = noRedirect.get("/api/live/ctrader/callback?code=abc")
            assertEquals(HttpStatusCode.Found, cb.status)
            assertTrue(cb.headers["Location"]!!.contains("oauth=ok"))
            assertTrue(urls.single().contains("grant_type=authorization_code&code=abc"))
            assertEquals("acc-123", ctx.credentials.get(LiveController.ACCESS))
            assertEquals("ref-456", ctx.credentials.get(LiveController.REFRESH))
            val (_, all) = call("GET", "/api/live/credentials")
            assertFalse(all.toString().contains("acc-123"))
            val (cs, err) = call("POST", "/api/live/connect")
            assertEquals(HttpStatusCode.OK, cs, err.toString()) // credentials complete: connection attempt starts (fails in background)
            call("POST", "/api/live/disconnect")
            ctx.db.close()
        }
    }

    @Test
    fun `simulated feed drives the scanner, setups, notifications and manual trades`() {
        val dir = Files.createTempDirectory("yvedge-live-api")
        val telegrams = CopyOnWriteArrayList<String>()
        testApplication {
            val ctx = AppContext(dir, providers = emptyList(), credentialStore = MemoryCredentialStore(),
                telegram = { token, chat, text -> telegrams += "$token|$chat|$text"; null })
            application { module(ctx) }
            ctx.bars.insert("EURUSD", synthetic(4 * 1440), "csv:synthetic")
            call("PUT", "/api/live/credentials", """{"telegramBotToken":"bot-token"}""")

            val (scanStatus, scan) = call("PUT", "/api/live/scanner", """{"enabled":true,"expiryMinutes":1,"lookbackDays":2,"telegram":true,"telegramChatId":"chat-1",
                "maxSpreadMultiple":10,"maxEntryDeviationR":5,
                "entries":[{"id":"e1","name":"EMA 3/8 M1","strategyId":"ema-crossover","params":{"timeframe":0,"fast":3,"slow":8,"slAtr":2},"symbols":["EURUSD"]}]}""")
            assertEquals(HttpStatusCode.OK, scanStatus, scan.toString())
            val (badStatus, bad) = call("PUT", "/api/live/scanner", """{"entries":[{"name":"x","strategyId":"nope","symbols":["EURUSD"]}]}""")
            assertEquals(HttpStatusCode.BadRequest, badStatus, bad.toString())

            // Tuesday 10:00 UTC, 600x: one simulated minute every 0.1 s.
            val (simStatus, sim) = call("POST", "/api/live/simulate", """{"from":${day + 1440 * 60_000L + 600 * 60_000L},"speed":600}""")
            assertEquals(HttpStatusCode.OK, simStatus, sim.toString())
            assertEquals("true", sim.jsonObject["simulated"]!!.jsonPrimitive.content)

            var setups: JsonArray = JsonArray(emptyList())
            waitFor {
                val kinds = kotlinx.coroutines.runBlocking { call("GET", "/api/live/notifications").second.jsonArray }.map { it.jsonObject["kind"]!!.jsonPrimitive.content }
                kinds.any { it == "SETUP_EXPIRED" || it == "SETUP_INVALIDATED" }
            }
            setups = call("GET", "/api/live/setups").second.jsonArray
            println("Setup outcomes: " + setups.map { it.jsonObject["status"]!!.jsonPrimitive.content + " " + it.jsonObject["statusReason"]!!.jsonPrimitive.content })
            val (_, status) = call("GET", "/api/live/status")
            assertEquals("CONNECTED", status.jsonObject["state"]!!.jsonPrimitive.content)
            val eur = status.jsonObject["symbols"]!!.jsonArray.first { it.jsonObject["symbol"]!!.jsonPrimitive.content == "EURUSD" }.jsonObject
            assertEquals("false", eur["stale"]!!.jsonPrimitive.content)
            call("POST", "/api/live/disconnect")

            val first = setups.first().jsonObject
            for (field in listOf("symbol", "side", "strategyName", "detectedAt", "proposedEntry", "stopLoss", "takeProfit", "sizing", "spreadAtDetection", "expiresAt", "invalidationConditions", "conditions", "warnings")) {
                assertTrue(first[field] != null, "setup has $field")
            }
            assertTrue(first["conditions"]!!.jsonArray.isNotEmpty())
            // Simulated data is never written back as live bars.
            assertEquals(listOf("csv:synthetic"), ctx.bars.coverage("EURUSD").sources)
            // One setup per signal.
            val keys = setups.map { it.jsonObject.let { o -> o["strategyKey"]!!.jsonPrimitive.content + o["detectedAt"]!!.jsonPrimitive.content + o["side"]!!.jsonPrimitive.content } }
            assertEquals(keys.size, keys.toSet().size)

            val (_, notes) = call("GET", "/api/live/notifications")
            val kinds = notes.jsonArray.map { it.jsonObject["kind"]!!.jsonPrimitive.content }
            assertTrue("SETUP_CONFIRMED" in kinds, kinds.toString())
            assertTrue(kinds.any { it == "SETUP_EXPIRED" || it == "SETUP_INVALIDATED" }, kinds.toString())
            assertTrue(telegrams.isNotEmpty() && telegrams.all { it.startsWith("bot-token|chat-1|") })
            val (_, watch) = call("GET", "/api/live/watch")
            assertEquals("EURUSD", watch.jsonArray.first().jsonObject["symbol"]!!.jsonPrimitive.content)

            // Manual execution: record the trade taken at the broker, then close it.
            val setupId = first["id"]!!.jsonPrimitive.content
            val (os, opened) = call("POST", "/api/live/trades", """{"id":"","setupId":"$setupId","symbol":"EURUSD","side":"BUY","lots":"0.10","entryPrice":"1.10010","entryTime":${day + 2 * 86_400_000L},"stopLoss":"1.09810","takeProfit":"1.10410"}""")
            assertEquals(HttpStatusCode.OK, os, opened.toString())
            val tid = opened.jsonObject["id"]!!.jsonPrimitive.content
            val (cs, closed) = call("POST", "/api/live/trades/$tid/close", """{"exitPrice":"1.10410","exitTime":${day + 2 * 86_400_000L + 3_600_000L},"commission":"0.70"}""")
            assertEquals(HttpStatusCode.OK, cs, closed.toString())
            val (_, journal) = call("GET", "/api/trades?source=live")
            val t = journal.jsonArray.single().jsonObject["trade"]!!.jsonObject
            assertEquals("40.00", t["grossPnl"]!!.jsonPrimitive.content)
            assertEquals("39.30", t["netPnl"]!!.jsonPrimitive.content)
            val (_, simulatedJournal) = call("GET", "/api/trades?source=replay")
            assertTrue(simulatedJournal.jsonArray.isEmpty(), "live and simulated trades are kept apart")
            val (bs, broker) = call("GET", "/api/live/broker")
            assertEquals(HttpStatusCode.OK, bs)
            assertEquals("false", broker.jsonObject["connected"]!!.jsonPrimitive.content)
            ctx.db.close()
        }
    }
}
