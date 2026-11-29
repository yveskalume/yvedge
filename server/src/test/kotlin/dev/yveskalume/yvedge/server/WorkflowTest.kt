package dev.yveskalume.yvedge.server

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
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
import java.math.BigDecimal
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end vertical slice over the HTTP API with a small synthetic dataset (clearly not real
 * market data): import CSV -> replay -> open position -> take profit -> P&L -> journal.
 */
class WorkflowTest {
    private val day0 = Instant.parse("2024-01-08T00:00:00Z").toEpochMilli()

    /** Three days of M1 bid data rising 0.1 pip per minute. */
    private fun syntheticCsv(): String = buildString {
        appendLine("time,open,high,low,close,volume")
        for (i in 0 until 3 * 1440) {
            val o = 1.10000 + i * 0.00001
            val c = o + 0.00001
            val t = Instant.ofEpochMilli(day0 + i * 60_000L)
            appendLine("$t,%.5f,%.5f,%.5f,%.5f,1".format(o, c + 0.00002, o - 0.00002, c))
        }
    }

    private suspend fun ApplicationTestBuilder.json(method: String, path: String, body: String? = null): Pair<HttpStatusCode, JsonElement> {
        val res: HttpResponse = when (method) {
            "GET" -> client.get(path)
            "PUT" -> client.put(path) { contentType(ContentType.Application.Json); setBody(body ?: "{}") }
            else -> client.post(path) { contentType(ContentType.Application.Json); setBody(body ?: "{}") }
        }
        val text = res.bodyAsText()
        return res.status to (if (text.isBlank()) JsonObject(emptyMap()) else AppJson.parseToJsonElement(text))
    }

    private fun JsonElement.str(key: String) = jsonObject[key]!!.jsonPrimitive.content

    @Test
    fun `import, replay, trade, persist and reload`() {
        val dir = Files.createTempDirectory("yvedge-test")
        testApplication {
            val ctx = AppContext(dir, providers = emptyList())
            application { module(ctx) }

            // Import
            val csv = client.post("/api/imports/csv?symbol=EURUSD&filename=synthetic.csv") { setBody(syntheticCsv()) }
            assertEquals(HttpStatusCode.OK, csv.status, csv.bodyAsText())
            val jobId = AppJson.parseToJsonElement(csv.bodyAsText()).str("id")
            var job: JsonElement
            var tries = 0
            do {
                Thread.sleep(50)
                job = json("GET", "/api/imports/$jobId").second
            } while (job.str("status") == "RUNNING" && tries++ < 200)
            assertEquals("COMPLETED", job.str("status"), job.toString())
            assertEquals(4320, job.jsonObject["inserted"]!!.jsonPrimitive.content.toInt())

            // Importing the same file again only finds duplicates.
            val again = AppJson.parseToJsonElement(client.post("/api/imports/csv?symbol=EURUSD") { setBody(syntheticCsv()) }.bodyAsText()).str("id")
            do { Thread.sleep(50); job = json("GET", "/api/imports/$again").second } while (job.str("status") == "RUNNING")
            assertEquals(0, job.jsonObject["inserted"]!!.jsonPrimitive.content.toInt())
            assertEquals(4320, job.jsonObject["duplicates"]!!.jsonPrimitive.content.toInt())

            // Chart with an EMA
            val (chartStatus, chart) = json("POST", "/api/market/EURUSD/chart", """{"view":{"timeframe":"H1","limit":50,"indicators":[{"id":"ema","params":{"period":20}}]}}""")
            assertEquals(HttpStatusCode.OK, chartStatus, chart.toString())
            assertEquals(50, chart.jsonObject["bars"]!!.jsonArray.size)
            assertEquals(50, chart.jsonObject["indicators"]!!.jsonArray[0].jsonObject["outputs"]!!.jsonObject["value"]!!.jsonArray.size)

            // Replay from day 1
            val start = day0 + 86_400_000L
            val (createStatus, created) = json("POST", "/api/replays", """{"symbol":"EURUSD","startTime":$start,"historyDays":1,"execution":{"commissionPerLotPerSide":"3.50","fallbackSpread":"0.00010"}}""")
            assertEquals(HttpStatusCode.OK, createStatus, created.toString())
            val id = created.str("id")
            val lastVisible = created.jsonObject["chart"]!!.jsonObject["bars"]!!.jsonArray.last().jsonObject["time"]!!.jsonPrimitive.content.toLong()
            assertTrue(lastVisible < start, "no bar at or after the start is visible")

            val view = """{"timeframe":"M1","limit":200}"""
            json("POST", "/api/replays/$id/step", """{"view":$view,"count":1}""")
            // Bid at the last close: 1.11440 + 0.00001 = 1.11441, modeled ask 1.11451.
            val (orderStatus, afterOrder) = json("POST", "/api/replays/$id/orders",
                """{"view":$view,"order":{"side":"BUY","type":"MARKET","lots":"0.10","stopLoss":"1.11200","takeProfit":"1.11700"}}""")
            assertEquals(HttpStatusCode.OK, orderStatus)
            assertTrue(afterOrder.jsonObject["messages"]!!.jsonArray[0].jsonPrimitive.content.contains("accepted"), afterOrder.toString())

            val (_, stepped) = json("POST", "/api/replays/$id/step", """{"view":$view,"count":400}""")
            val trades = stepped.jsonObject["trades"]!!.jsonArray
            assertEquals(1, trades.size, stepped.jsonObject["events"].toString())
            val trade = trades[0].jsonObject
            assertEquals("TAKE_PROFIT", trade["exitReason"]!!.jsonPrimitive.content)
            // Entry = next bar open 1.11441 + 0.0001 modeled spread; exit 1.11700 -> 0.00249 x 10 000 = 24.90, minus 0.70 commission
            assertEquals("1.11451", trade["entryPrice"]!!.jsonPrimitive.content)
            assertEquals(BigDecimal("24.90"), BigDecimal(trade["grossPnl"]!!.jsonPrimitive.content))
            assertEquals(BigDecimal("24.20"), BigDecimal(trade["netPnl"]!!.jsonPrimitive.content))
            assertEquals(BigDecimal("10024.20"), BigDecimal(stepped.jsonObject["account"]!!.jsonObject["balance"]!!.jsonPrimitive.content))

            // Journal
            val (_, journal) = json("GET", "/api/trades")
            assertEquals(1, (journal as JsonArray).size)
            val key = journal[0].str("key")
            val (putStatus, _) = json("PUT", "/api/trades/$key/journal", """{"notes":"Followed the trend","tags":["trend"],"followedPlan":true}""")
            assertEquals(HttpStatusCode.NoContent, putStatus)
            val csvExport = client.get("/api/trades.csv").bodyAsText()
            assertTrue(csvExport.lines()[1].contains("Followed the trend"))
            ctx.db.close()
        }

        // A fresh server on the same data directory resumes the session at the same point.
        testApplication {
            val ctx = AppContext(dir, providers = emptyList())
            application { module(ctx) }
            val (_, list) = json("GET", "/api/replays")
            val id = (list as JsonArray)[0].str("id")
            val (_, state) = json("POST", "/api/replays/$id/view", """{"view":{"timeframe":"M15"}}""")
            assertEquals(1, state.jsonObject["trades"]!!.jsonArray.size)
            assertEquals(BigDecimal("10024.20"), BigDecimal(state.jsonObject["account"]!!.jsonObject["balance"]!!.jsonPrimitive.content))
            val (_, journal) = json("GET", "/api/trades")
            assertEquals("Followed the trend", (journal as JsonArray)[0].jsonObject["journal"]!!.jsonObject["notes"]!!.jsonPrimitive.content)
            ctx.db.close()
        }
    }

    /** Random-walk M1 bars (synthetic) so strategies produce trades in both directions. */
    private fun randomCsv(days: Int): String = buildString {
        appendLine("time,open,high,low,close,ask_open,ask_high,ask_low,ask_close")
        val rnd = java.util.Random(7)
        var p = 1.1
        for (i in 0 until days * 1440) {
            val o = p
            val c = o + (rnd.nextDouble() - 0.5) * 0.0008
            val h = maxOf(o, c) + rnd.nextDouble() * 0.0003
            val l = minOf(o, c) - rnd.nextDouble() * 0.0003
            p = c
            val t = Instant.ofEpochMilli(day0 + i * 60_000L)
            appendLine("$t,%.5f,%.5f,%.5f,%.5f,%.5f,%.5f,%.5f,%.5f".format(o, h, l, c, o + 0.00008, h + 0.00008, l + 0.00008, c + 0.00008))
        }
    }

    @Test
    fun `import, configure strategy, backtest, inspect trade and review performance`() {
        val dir = Files.createTempDirectory("yvedge-test")
        testApplication {
            val ctx = AppContext(dir, providers = emptyList())
            application { module(ctx) }
            val jobId = AppJson.parseToJsonElement(client.post("/api/imports/csv?symbol=EURUSD") { setBody(randomCsv(12)) }.bodyAsText()).str("id")
            var job: JsonElement
            do { Thread.sleep(50); job = json("GET", "/api/imports/$jobId").second } while (job.str("status") == "RUNNING")
            assertEquals("COMPLETED", job.str("status"))

            val (_, strategies) = json("GET", "/api/strategies")
            assertTrue((strategies as JsonArray).map { it.str("id") }.containsAll(listOf("breakout-retest", "ema-crossover", "rsi-mean-reversion", "bollinger-breakout")))

            val (cfgStatus, cfg) = json("POST", "/api/strategy-configs", """{"name":"EMA 10/30 M15","strategyId":"ema-crossover","params":{"timeframe":2,"fast":10,"slow":30}}""")
            assertEquals(HttpStatusCode.OK, cfgStatus, cfg.toString())
            val (badStatus, bad) = json("POST", "/api/strategy-configs", """{"name":"bad","strategyId":"ema-crossover","params":{"fast":50,"slow":20}}""")
            assertEquals(HttpStatusCode.BadRequest, badStatus)
            assertTrue(bad.str("error").contains("fast EMA"))

            val from = day0 + 2 * 86_400_000L
            val to = day0 + 12 * 86_400_000L
            val (startStatus, started) = json("POST", "/api/backtests", """{"name":"test run","config":{"strategyId":"ema-crossover","symbol":"EURUSD","from":$from,"to":$to,
                "params":{"timeframe":2,"fast":10,"slow":30},"riskPercent":"1","warmupDays":2,"limits":{"maxRiskPerTradePercent":"5"}},
                "validation":{"mode":"IN_OUT_OF_SAMPLE","inSamplePercent":60}}""")
            assertEquals(HttpStatusCode.OK, startStatus, started.toString())
            val id = started.str("id")
            var detail: JsonElement
            var tries = 0
            do { Thread.sleep(100); detail = json("GET", "/api/backtests/$id").second } while (detail.jsonObject["run"]!!.str("status") == "RUNNING" && tries++ < 300)
            assertEquals("COMPLETED", detail.jsonObject["run"]!!.str("status"), detail.toString().take(500))
            val result = detail.jsonObject["result"]!!.jsonObject
            val trades = result["trades"]!!.jsonArray
            assertTrue(trades.size > 3, "trades: ${trades.size}")
            val metrics = result["metrics"]!!.jsonObject
            assertEquals(trades.size, metrics["trades"]!!.jsonPrimitive.content.toInt())
            assertEquals(2, detail.jsonObject["segments"]!!.jsonArray.size)
            // Inspect a trade: entry conditions are stored with it.
            val first = trades[0].jsonObject
            val entryCtx = result["entryContexts"]!!.jsonObject[first["positionId"]!!.jsonPrimitive.content]!!.jsonObject
            assertTrue(entryCtx["conditions"]!!.jsonArray.isNotEmpty())
            // Trades are in the journal as backtest trades.
            val (_, journal) = json("GET", "/api/trades?source=backtest")
            assertEquals(trades.size, (journal as JsonArray).size)
            // Listing shows the summary.
            val (_, list) = json("GET", "/api/backtests")
            assertEquals(metrics["netProfit"], (list as JsonArray)[0].jsonObject["summary"]!!.jsonObject["netProfit"])

            // Visual strategy: saved with its rules, validated, backtested on the same engine.
            val rules = """{"formatVersion":1,"name":"x","entryTimeframe":"M15",
                "long":{"condition":{"kind":"all","conditions":[
                    {"kind":"crossAbove","left":{"kind":"indicator","id":"ema","params":{"period":10}},"right":{"kind":"indicator","id":"ema","params":{"period":30}}},
                    {"kind":"compare","left":{"kind":"indicator","id":"rsi","params":{"period":14}},"op":"GT","right":{"kind":"const","value":45}}]},
                  "stop":{"kind":"atr","multiple":2,"period":14},"rewardRisk":2}}"""
            val (vStatus, visual) = json("POST", "/api/strategy-configs", """{"name":"Visual EMA+RSI","strategyId":"rule-builder","params":{},"spec":$rules}""")
            assertEquals(HttpStatusCode.OK, vStatus, visual.toString())
            assertEquals("Visual EMA+RSI", visual.jsonObject["spec"]!!.jsonObject["name"]!!.jsonPrimitive.content)
            val (badRulesStatus, badRules) = json("POST", "/api/strategy-configs",
                """{"name":"broken","strategyId":"rule-builder","params":{},"spec":{"name":"broken","long":{"condition":{"kind":"compare","left":{"kind":"indicator","id":"nope"},"op":"GT","right":{"kind":"const","value":1}}}}}""")
            assertEquals(HttpStatusCode.BadRequest, badRulesStatus)
            assertTrue(badRules.str("error").contains("unknown indicator 'nope'"))
            val (vbStatus, vb) = json("POST", "/api/backtests", """{"config":{"strategyId":"rule-builder","rules":$rules,"symbol":"EURUSD","from":$from,"to":$to,"warmupDays":2,"limits":{"maxRiskPerTradePercent":"5"}}}""")
            assertEquals(HttpStatusCode.OK, vbStatus, vb.toString())
            var vDetail: JsonElement
            tries = 0
            do { Thread.sleep(100); vDetail = json("GET", "/api/backtests/${vb.str("id")}").second } while (vDetail.jsonObject["run"]!!.str("status") == "RUNNING" && tries++ < 300)
            assertEquals("COMPLETED", vDetail.jsonObject["run"]!!.str("status"), vDetail.toString().take(400))
            assertTrue(vDetail.jsonObject["result"]!!.jsonObject["trades"]!!.jsonArray.isNotEmpty())

            // Parameter sensitivity: one-at-a-time variants of the chosen parameters.
            val (sStatus, sRun) = json("POST", "/api/backtests", """{"config":{"strategyId":"ema-crossover","symbol":"EURUSD","from":$from,"to":$to,
                "params":{"timeframe":2,"fast":10,"slow":30},"warmupDays":2,"limits":{"maxRiskPerTradePercent":"5"}},
                "validation":{"mode":"SENSITIVITY","parameters":["fast","slow"]}}""")
            assertEquals(HttpStatusCode.OK, sStatus, sRun.toString())
            var sDetail: JsonElement
            tries = 0
            do { Thread.sleep(100); sDetail = json("GET", "/api/backtests/${sRun.str("id")}").second } while (sDetail.jsonObject["run"]!!.str("status") == "RUNNING" && tries++ < 600)
            assertEquals("COMPLETED", sDetail.jsonObject["run"]!!.str("status"), sDetail.toString().take(400))
            val variants = sDetail.jsonObject["segments"]!!.jsonArray
            assertEquals(8, variants.size) // fast 8, 9, 11, 12 and slow 24, 27, 33, 36
            assertTrue(variants.all { it.jsonObject["kind"]!!.jsonPrimitive.content == "SENSITIVITY" })
            assertEquals(setOf("fast", "slow"), variants.map { it.jsonObject["parameter"]!!.jsonPrimitive.content }.toSet())

            // Pattern list for the workspace.
            val (pStatus, patterns) = json("POST", "/api/market/EURUSD/patterns", """{"view":{"timeframe":"M15"}}""")
            assertEquals(HttpStatusCode.OK, pStatus, patterns.toString())
            assertTrue((patterns as JsonArray).isNotEmpty())
            assertTrue(patterns.all { it.jsonObject["explanation"]!!.jsonPrimitive.content.isNotEmpty() })

            // Strategy assistant in replay: evaluates only revealed candles.
            val (_, replay) = json("POST", "/api/replays", """{"symbol":"EURUSD","startTime":${day0 + 5 * 86_400_000L},"historyDays":3}""")
            val rid = replay.str("id")
            val (_, stepped) = json("POST", "/api/replays/$rid/step", """{"view":{"timeframe":"M15"},"count":600}""")
            val simTime = stepped.jsonObject["time"]!!.jsonPrimitive.content.toLong()
            val (aStatus, assistant) = json("POST", "/api/replays/$rid/assistant", """{"strategyId":"ema-crossover","params":{"timeframe":2,"fast":10,"slow":30}}""")
            assertEquals(HttpStatusCode.OK, aStatus, assistant.toString())
            val evaluatedAt = assistant.jsonObject["evaluatedAt"]!!.jsonPrimitive.content.toLong()
            assertTrue(evaluatedAt <= simTime, "assistant evaluated at $evaluatedAt beyond simulation time $simTime")
            assertTrue(simTime - evaluatedAt < 15 * 60_000L)
            assertTrue(assistant.jsonObject["conditions"]!!.jsonArray.isNotEmpty())
            assistant.jsonObject["signals"]!!.jsonArray.forEach { sig ->
                assertTrue(sig.jsonObject["time"]!!.jsonPrimitive.content.toLong() <= simTime)
                assertEquals("enter", sig.jsonObject["decision"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
            }
            ctx.db.close()
        }
    }

    @Test
    fun `validation segment without data is reported as not evaluated instead of failing the run`() {
        val dir = Files.createTempDirectory("yvedge-test")
        testApplication {
            val ctx = AppContext(dir, providers = emptyList())
            application { module(ctx) }
            val jobId = AppJson.parseToJsonElement(client.post("/api/imports/csv?symbol=EURUSD") { setBody(randomCsv(12)) }.bodyAsText()).str("id")
            var job: JsonElement
            do { Thread.sleep(50); job = json("GET", "/api/imports/$jobId").second } while (job.str("status") == "RUNNING")
            assertEquals("COMPLETED", job.str("status"))

            // Data covers days 0-11 only; a 50/50 split of days 2-30 leaves the out-of-sample half (16-30) empty.
            val from = day0 + 2 * 86_400_000L
            val to = day0 + 30 * 86_400_000L
            for ((mode, expected) in listOf("IN_OUT_OF_SAMPLE" to listOf(true, false), "WALK_FORWARD" to listOf(true, true, false, false))) {
                val (_, started) = json("POST", "/api/backtests", """{"config":{"strategyId":"ema-crossover","symbol":"EURUSD","from":$from,"to":$to,
                    "params":{"timeframe":2,"fast":10,"slow":30},"warmupDays":2},
                    "validation":{"mode":"$mode","inSamplePercent":50,"folds":4}}""")
                val id = started.str("id")
                var detail: JsonElement
                var tries = 0
                do { Thread.sleep(100); detail = json("GET", "/api/backtests/$id").second } while (detail.jsonObject["run"]!!.str("status") == "RUNNING" && tries++ < 300)
                assertEquals("COMPLETED", detail.jsonObject["run"]!!.str("status"), detail.toString().take(500))
                val segments = detail.jsonObject["segments"]!!.jsonArray.map { it.jsonObject }
                assertEquals(expected, segments.map { it["metrics"] !is kotlinx.serialization.json.JsonNull }, mode)
                segments.filter { it["metrics"] is kotlinx.serialization.json.JsonNull }.forEach {
                    assertEquals(0, it["trades"]!!.jsonPrimitive.content.toInt())
                    assertTrue(it["note"]!!.jsonPrimitive.content.contains("no EURUSD data"), it.toString())
                }
            }
            ctx.db.close()
        }
    }

    @Test
    fun `rejects bad input with readable errors`() {
        val dir = Files.createTempDirectory("yvedge-test")
        testApplication {
            val ctx = AppContext(dir, providers = emptyList())
            application { module(ctx) }
            val (status, body) = json("POST", "/api/replays", """{"symbol":"EURUSD","startTime":0}""")
            assertEquals(HttpStatusCode.BadRequest, status)
            assertTrue(body.str("error").contains("Import data"))
            val (s2, sized) = json("POST", "/api/risk/size", """{"symbol":"XAUUSD","equity":"500","riskPercent":"0.5","side":"BUY","entry":"2030","stopLoss":"2020"}""")
            assertEquals(HttpStatusCode.OK, s2)
            assertEquals("false", sized.jsonObject["ok"]!!.jsonPrimitive.content)
            ctx.db.close()
        }
    }
}
