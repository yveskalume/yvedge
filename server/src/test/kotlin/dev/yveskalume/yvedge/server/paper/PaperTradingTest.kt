package dev.yveskalume.yvedge.server.paper

import dev.yveskalume.yvedge.core.execution.ExecutionConfig
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.core.execution.RiskLimits
import dev.yveskalume.yvedge.core.execution.Side
import dev.yveskalume.yvedge.core.market.Candle
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.MarketBar
import dev.yveskalume.yvedge.core.paper.PaperStatus
import dev.yveskalume.yvedge.server.AppContext
import dev.yveskalume.yvedge.server.AppJson
import dev.yveskalume.yvedge.server.ConflictException
import dev.yveskalume.yvedge.server.db.query
import dev.yveskalume.yvedge.server.live.ConnectionState
import dev.yveskalume.yvedge.server.live.FakeProvider
import dev.yveskalume.yvedge.server.live.MemoryCredentialStore
import dev.yveskalume.yvedge.server.module
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigDecimal
import java.nio.file.Files
import java.time.Instant
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Live paper trading over a controlled fake feed and over the simulated feed. All prices are SYNTHETIC. */
class PaperTradingTest {
    private val minute = 60_000L
    private val noLimits = RiskLimits(maxRiskPerTradePercent = null, maxDailyLossPercent = null, maxOpenPositions = null)

    private fun waitFor(timeoutMs: Long = 20_000, what: () -> String = { "" }, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) { require(System.currentTimeMillis() < end) { "timed out ${what()}" }; Thread.sleep(20) }
    }

    @Test
    fun `manual orders fill at the open of the minute after they were given, survive a restart and reach the journal`() {
        val dir = Files.createTempDirectory("yvedge-paper")
        val ctx = AppContext(dir, providers = emptyList(), credentialStore = MemoryCredentialStore())
        val start = Instant.parse("2024-01-09T10:00:00Z").toEpochMilli() // Tuesday
        val p = FakeProvider(start + 30_000)
        assertFailsWith<ConflictException>("needs a connected feed") { ctx.paper.create(CreatePaperAccountRequest(symbol = "EURUSD")) }
        ctx.live.start(p, listOf(Instrument.EURUSD, Instrument.XAUUSD))
        waitFor { ctx.live.state == ConnectionState.CONNECTED }

        val created = ctx.paper.create(CreatePaperAccountRequest(name = "manual", symbol = "EURUSD", execution = ExecutionConfig(commissionPerLotPerSide = BigDecimal("3.50")), limits = noLimits))
        val id = created.meta.id
        assertEquals("live", created.meta.feed)
        assertEquals(start + minute, created.firstBarTime)
        assertTrue(created.feedConnected, created.feedNote ?: "")

        p.quote("EURUSD", start + minute + 5_000, 1.10000)
        p.quote("EURUSD", start + minute + 40_000, 1.10020)
        // Given at 10:01:40 while the 10:01 bar is forming: takes effect at 10:02.
        val queued = ctx.paper.submit(id, OrderRequest(Side.BUY, lots = BigDecimal("0.10")))
        assertEquals(start + 2 * minute, queued.queued.single().at)
        p.quote("EURUSD", start + 2 * minute + 500, 1.10050)   // completes 10:01
        p.quote("EURUSD", start + 2 * minute + 30_000, 1.10070)
        p.quote("EURUSD", start + 3 * minute + 1_000, 1.10100) // completes 10:02
        waitFor { ctx.paper.state(id).positions.isNotEmpty() }
        val pos = ctx.paper.state(id).positions.single().position
        assertEquals(BigDecimal("1.10052"), pos.entryPrice, "ask at the 10:02 open, not the 10:01 open or the price when the order was given")
        assertEquals(start + 2 * minute, pos.entryTime)

        ctx.paper.close(id, pos.id, null)                       // at 10:03:01 -> takes effect at 10:04
        p.quote("EURUSD", start + 4 * minute + 1_000, 1.10200) // completes 10:03
        p.quote("EURUSD", start + 5 * minute + 1_000, 1.10300) // completes 10:04: closed at its bid open
        waitFor { ctx.paper.state(id).trades.isNotEmpty() }
        val trade = ctx.paper.state(id).trades.single()
        assertEquals(BigDecimal("1.10200"), trade.exitPrice)
        assertEquals(BigDecimal("14.80"), trade.grossPnl) // 14.8 pips x 0.1 lot x 100 000
        assertEquals(BigDecimal("14.10"), trade.netPnl)   // minus 2 x 0.35 commission
        val journal = ctx.trades.list(source = "paper")
        assertEquals(trade, journal.single().trade)
        assertEquals("Paper: manual", journal.single().sourceName)
        assertTrue(ctx.trades.list(source = "live").isEmpty(), "paper trades stay apart from manual broker trades")

        // Restart: a new service rebuilds the same account from its stored bars and commands.
        val before = ctx.paper.state(id)
        val restarted = PaperTradingService(ctx.db, ctx.instruments, ctx.bars, ctx.live, ctx.backtests, ctx.trades, ctx.notifications)
        val after = restarted.state(id)
        assertEquals(before.trades, after.trades)
        assertEquals(before.account.copy(time = 0), after.account.copy(time = 0))
        assertEquals(before.results, after.results)

        // A minute with no quotes is reported; commands need a connected feed of the account's kind.
        p.quote("EURUSD", start + 8 * minute + 1_000, 1.10300) // completes 10:05; no quotes in 10:06-10:07
        p.quote("EURUSD", start + 9 * minute + 1_000, 1.10300) // completes 10:08
        waitFor { ctx.paper.state(id).gaps.isNotEmpty() }
        assertEquals(2, ctx.paper.state(id).gaps.single().marketMinutes)
        ctx.live.stop()
        waitFor { ctx.live.state == ConnectionState.DISCONNECTED }
        val e = assertFailsWith<ConflictException> { ctx.paper.submit(id, OrderRequest(Side.SELL, lots = BigDecimal("0.10"))) }
        assertTrue(e.message!!.contains("no feed is connected"), e.message)
        ctx.db.close()
    }

    /** Synthetic random-walk M1 bars (not market data) with a 0.2 pip spread. */
    private fun synthetic(day: Long, minutes: Int): List<MarketBar> {
        val rnd = Random(3)
        var p = 1.1
        return (0 until minutes).map { i ->
            val o = p; val c = o + (rnd.nextDouble() - 0.5) * 0.0006
            val h = maxOf(o, c) + rnd.nextDouble() * 0.0002; val l = minOf(o, c) - rnd.nextDouble() * 0.0002
            p = c
            val r = { x: Double -> Math.round(x * 100000) / 100000.0 }
            val t = day + i * minute
            MarketBar(Candle(t, r(o), r(h), r(l), r(c), 5.0), Candle(t, r(o) + 0.00002, r(h) + 0.00002, r(l) + 0.00002, r(c) + 0.00002, 5.0))
        }
    }

    private suspend fun ApplicationTestBuilder.call(method: String, path: String, body: String? = null): Pair<HttpStatusCode, JsonElement> {
        val res = when (method) {
            "GET" -> client.get(path)
            "DELETE" -> client.delete(path)
            else -> client.post(path) { contentType(ContentType.Application.Json); setBody(body ?: "{}") }
        }
        val text = res.bodyAsText()
        return res.status to (if (text.isBlank()) JsonObject(emptyMap()) else AppJson.parseToJsonElement(text))
    }

    @Test
    fun `a strategy trades a paper account on the simulated feed with fills at the next M1 open`() {
        val dir = Files.createTempDirectory("yvedge-paper-api")
        val day = Instant.parse("2024-01-08T00:00:00Z").toEpochMilli() // Monday
        testApplication {
            val ctx = AppContext(dir, providers = emptyList(), credentialStore = MemoryCredentialStore())
            application { module(ctx) }
            ctx.bars.insert("EURUSD", synthetic(day, 4 * 1440), "csv:synthetic")
            val (noFeed, _) = call("POST", "/api/paper", """{"symbol":"EURUSD"}""")
            assertEquals(HttpStatusCode.Conflict, noFeed)

            // Tuesday 10:00 UTC, 600x: one simulated minute every 0.1 s.
            call("POST", "/api/live/simulate", """{"from":${day + 1440 * minute + 600 * minute},"speed":600}""")
            val (cs, created) = call("POST", "/api/paper", """{"name":"ema","symbol":"EURUSD","lookbackDays":2,"riskPercent":"1",
                "limits":{"maxRiskPerTradePercent":null,"maxDailyLossPercent":null,"maxOpenPositions":null},
                "strategy":{"name":"EMA 3/8 M1","strategyId":"ema-crossover","params":{"timeframe":0,"fast":3,"slow":8,"slAtr":2}}}""")
            assertEquals(HttpStatusCode.OK, cs, created.toString())
            val id = created.jsonObject["meta"]!!.jsonObject["id"]!!.jsonPrimitive.content
            assertEquals("simulated", created.jsonObject["meta"]!!.jsonObject["feed"]!!.jsonPrimitive.content)

            waitFor(40_000, { ctx.paper.state(id).let { "trades ${it.trades.size}, bars ${it.barsProcessed}, results ${it.results.take(3)}" } }) {
                ctx.paper.state(id).trades.size >= 3
            }
            call("POST", "/api/live/disconnect")
            waitFor { ctx.live.state == ConnectionState.DISCONNECTED }

            val (_, state) = call("GET", "/api/paper/$id")
            val s = state.jsonObject
            assertEquals("true", s["simulated"]!!.jsonPrimitive.content)
            assertTrue(s["warnings"]!!.jsonArray.any { it.jsonPrimitive.content.startsWith("SIMULATED feed") })
            assertTrue(s["watch"]!!.jsonObject["conditions"]!!.jsonArray.isNotEmpty(), "the strategy explains what it sees")
            val (blocked, err) = call("POST", "/api/paper/$id/orders", """{"side":"BUY","lots":"0.10"}""")
            assertEquals(HttpStatusCode.Conflict, blocked, err.toString())

            // Every strategy entry filled at the ask (buy) or bid (sell) OPEN of a bar that started at
            // or after the candle close on which the decision was taken.
            val paperState = ctx.paper.state(id)
            val stored = ctx.db.read { c ->
                c.query("SELECT time, bo, ao FROM paper_bars WHERE account_id = ?", id) { Triple(it.getLong(1), it.getDouble(2), it.getDouble(3)) }
            }.associateBy { it.first }
            val strategyEntries = paperState.results.filter { it.kind == "strategy" && it.ok && it.message.startsWith("Strategy entry") }
            assertTrue(strategyEntries.isNotEmpty())
            for (t in paperState.trades.filter { it.source == "ema-crossover" }) {
                val b = stored.getValue(t.entryTime)
                val open = if (t.side == Side.BUY) b.third else b.second
                assertEquals(Instrument.EURUSD.roundPrice(open), t.entryPrice, "trade ${t.id} filled at the bar open")
                assertTrue(strategyEntries.any { it.appliedAt == t.entryTime }, "trade ${t.id} comes from a decision applied before its bar")
            }

            // Simulated minutes are never written to the market bar store, and the journal labels them.
            assertEquals(listOf("csv:synthetic"), ctx.bars.coverage("EURUSD").sources)
            val journal = ctx.trades.list(source = "paper")
            assertTrue(journal.isNotEmpty() && journal.all { it.sourceName == "Paper: ema (simulated feed)" })
            val (_, perf) = call("GET", "/api/paper/$id/performance")
            assertEquals(paperState.trades.size, perf.jsonObject["metrics"]!!.jsonObject["trades"]!!.jsonPrimitive.content.toInt())

            // Rebuilding from what the account stored reproduces it exactly.
            val rebuilt = PaperTradingService(ctx.db, ctx.instruments, ctx.bars, ctx.live, ctx.backtests, ctx.trades, ctx.notifications).state(id)
            assertEquals(paperState.trades, rebuilt.trades)
            assertEquals(paperState.positions, rebuilt.positions)
            assertEquals(paperState.results, rebuilt.results)

            val (stopStatus, _) = call("POST", "/api/paper/$id/stop")
            assertEquals(HttpStatusCode.Conflict, stopStatus, "stopping also needs the feed, to close positions at a real next open")
            val (ds, _) = call("DELETE", "/api/paper/$id")
            assertEquals(HttpStatusCode.NoContent, ds)
            assertTrue(ctx.trades.list(source = "paper").isEmpty())
            ctx.db.close()
        }
    }

    @Test
    fun `stopping closes positions at the next open and the account then ignores bars`() {
        val dir = Files.createTempDirectory("yvedge-paper-stop")
        val ctx = AppContext(dir, providers = emptyList(), credentialStore = MemoryCredentialStore())
        val start = Instant.parse("2024-01-09T12:00:00Z").toEpochMilli()
        val p = FakeProvider(start + 10_000)
        ctx.live.start(p, listOf(Instrument.EURUSD))
        waitFor { ctx.live.state == ConnectionState.CONNECTED }
        val id = ctx.paper.create(CreatePaperAccountRequest(symbol = "EURUSD", limits = noLimits)).meta.id
        p.quote("EURUSD", start + minute + 1_000, 1.1)
        ctx.paper.submit(id, OrderRequest(Side.SELL, lots = BigDecimal("0.01")))
        p.quote("EURUSD", start + 2 * minute + 1_000, 1.1) // completes 12:01
        p.quote("EURUSD", start + 3 * minute + 1_000, 1.1) // completes 12:02: filled
        waitFor { ctx.paper.state(id).positions.isNotEmpty() }
        ctx.paper.stop(id)
        assertFailsWith<ConflictException> { ctx.paper.submit(id, OrderRequest(Side.SELL, lots = BigDecimal("0.01"))) }
        p.quote("EURUSD", start + 4 * minute + 1_000, 1.1) // completes 12:03
        p.quote("EURUSD", start + 5 * minute + 1_000, 1.1) // completes 12:04: closed at its open
        waitFor { ctx.paper.state(id).status == PaperStatus.STOPPED }
        val s = ctx.paper.state(id)
        assertEquals(start + 4 * minute, s.trades.single().exitTime)
        val processed = s.barsProcessed
        p.quote("EURUSD", start + 6 * minute + 1_000, 1.1)
        assertEquals(processed, ctx.paper.state(id).barsProcessed)
        ctx.paper.delete(id)
        assertTrue(ctx.trades.list(source = "paper").isEmpty())
        assertTrue(ctx.db.read { c -> c.query("SELECT COUNT(*) FROM paper_bars") { it.getInt(1) } }.single() == 0)
        ctx.live.stop()
        ctx.db.close()
    }
}
