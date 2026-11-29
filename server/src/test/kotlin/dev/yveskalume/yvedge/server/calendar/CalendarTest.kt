package dev.yveskalume.yvedge.server.calendar

import dev.yveskalume.yvedge.core.calendar.EventCategory
import dev.yveskalume.yvedge.core.calendar.Impact
import dev.yveskalume.yvedge.server.AppContext
import dev.yveskalume.yvedge.server.AppJson
import dev.yveskalume.yvedge.server.module
import io.ktor.client.request.delete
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Calendar parsing, storage and API. Every event here is a SYNTHETIC fixture, not market data. */
class CalendarTest {
    private fun at(s: String) = Instant.parse(s).toEpochMilli()

    @Test
    fun `parses the native ISO layout with quoted titles and optional values`() {
        val csv = """
            datetime,currency,impact,event,actual,forecast,previous
            2024-01-12T13:30:00Z,USD,High,"Synthetic Non-Farm Employment Change, test",216K,170K,173K
            2024-01-11 13:30,usd,H,Synthetic CPI m/m,,0.2%,0.1%
            2024-01-10T10:00:00+01:00,EZ,medium,Synthetic GDP q/q,,,
            2024-01-09,GBP,Holiday,Synthetic Bank Holiday,,,
            2024-01-09T08:00:00Z,XX1,high,bad currency,,,
            2024-01-09T08:00:00Z,USD,urgent,bad impact,,,
        """.trimIndent()
        val r = CalendarCsv.parse(csv)
        assertEquals(4, r.events.size, r.errors.toString())
        assertEquals(2, r.skipped)
        assertTrue(r.errors[0].startsWith("Line 6: unknown currency"), r.errors.toString())
        assertTrue(r.errors[1].startsWith("Line 7: unknown impact"), r.errors.toString())
        val nfp = r.events[0]
        assertEquals(at("2024-01-12T13:30:00Z"), nfp.time)
        assertEquals("Synthetic Non-Farm Employment Change, test", nfp.title)
        assertEquals(EventCategory.NFP, nfp.category)
        assertEquals("216K", nfp.actual)
        assertEquals(at("2024-01-11T13:30:00Z"), r.events[1].time)
        assertEquals("USD", r.events[1].currency)
        assertEquals(EventCategory.CPI, r.events[1].category)
        assertEquals(at("2024-01-10T09:00:00Z"), r.events[2].time)
        assertEquals("EUR", r.events[2].currency)
        assertEquals(Impact.MEDIUM, r.events[2].impact)
        assertTrue(r.events[3].allDay)
        assertEquals(Impact.LOW, r.events[3].impact)
    }

    @Test
    fun `parses separate date and 12-hour time columns in a local time zone`() {
        val csv = """
            Title,Country,Date,Time,Impact,Forecast,Previous
            Synthetic FOMC Statement,USD,01-31-2024,2:00pm,High,,
            Synthetic Unemployment Claims,USD,07-11-2024,8:30am,Medium,,
            Synthetic Holiday,JPY,07-15-2024,All Day,Holiday,,
            Synthetic Tentative Speech,EUR,07-15-2024,Tentative,Low,,
        """.trimIndent()
        val r = CalendarCsv.parse(csv, ZoneId.of("America/New_York"))
        assertEquals(4, r.events.size, r.errors.toString())
        assertEquals(at("2024-01-31T19:00:00Z"), r.events[0].time, "EST")
        assertEquals(EventCategory.FOMC, r.events[0].category)
        assertEquals(at("2024-07-11T12:30:00Z"), r.events[1].time, "EDT")
        assertTrue(r.events[2].allDay && r.events[3].allDay)
        assertTrue(r.notes.single().contains("month/day/year"))
        // A first component above 12 switches the whole file to day-first.
        val dmy = CalendarCsv.parse("date;time;currency;impact;event\n31/01/2024;13:30;USD;3;Synthetic A\n05/02/2024;13:30;USD;3;Synthetic B")
        assertEquals(listOf(at("2024-01-31T13:30:00Z"), at("2024-02-05T13:30:00Z")), dmy.events.map { it.time })
        assertTrue(dmy.notes.single().contains("day/month/year"))
        val missing = CalendarCsv.parse("time,open,close\n2024-01-01,1,2")
        assertTrue(missing.events.isEmpty() && missing.errors.single().startsWith("Missing column(s): currency, impact, event"))
    }

    @Test
    fun `weekly provider export covers its New York week`() {
        val json = """[
            {"title":"Synthetic Bank Holiday","country":"JPY","date":"2024-01-08T00:00:00-05:00","impact":"Holiday","forecast":"","previous":""},
            {"title":"Synthetic CPI m/m","country":"USD","date":"2024-01-11T08:30:00-05:00","impact":"High","forecast":"0.2%","previous":"0.1%"},
            {"title":"Synthetic All","country":"All","date":"2024-01-11T08:30:00-05:00","impact":"Low"}
        ]"""
        val b = ForexFactoryWeeklyProvider(get = { json }).fetch()
        assertEquals(at("2024-01-07T05:00:00Z"), b.from, "Sunday 00:00 New York")
        assertEquals(at("2024-01-14T05:00:00Z"), b.to)
        assertEquals(listOf("JPY", "USD"), b.currencies)
        assertEquals(2, b.events.size)
        assertTrue(b.events[0].allDay)
        assertEquals(at("2024-01-11T13:30:00Z"), b.events[1].time)
        assertEquals(Impact.LOW, b.minImpact)
    }

    private suspend fun ApplicationTestBuilder.call(method: String, path: String, body: String? = null, raw: Boolean = false): Pair<HttpStatusCode, JsonElement> {
        val res = when (method) {
            "GET" -> client.get(path)
            "DELETE" -> client.delete(path)
            "PUT" -> client.put(path) { contentType(ContentType.Application.Json); setBody(body ?: "{}") }
            else -> client.post(path) { if (!raw) contentType(ContentType.Application.Json); setBody(body ?: "{}") }
        }
        val text = res.bodyAsText()
        return res.status to (if (text.isBlank()) JsonObject(emptyMap()) else AppJson.parseToJsonElement(text))
    }

    private fun JsonElement.str(k: String) = jsonObject[k]!!.jsonPrimitive.content

    private val day0 = at("2024-01-08T00:00:00Z")

    /** Synthetic random-walk M1 bars with bid and ask (not market data). */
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
            appendLine("${Instant.ofEpochMilli(day0 + i * 60_000L)},%.5f,%.5f,%.5f,%.5f,%.5f,%.5f,%.5f,%.5f".format(o, h, l, c, o + 0.00008, h + 0.00008, l + 0.00008, c + 0.00008))
        }
    }

    @Test
    fun `import, list, check, backtest with the news filter and delete over HTTP`() {
        val dir = Files.createTempDirectory("yvedge-calendar")
        val fetches = AtomicInteger()
        val provider = object : EconomicCalendarProvider {
            override val id = "fake-week"
            override val name = "Fake weekly feed"
            override val description = "test"
            override val url = "http://localhost/fake"
            override fun fetch(): CalendarBatch {
                fetches.incrementAndGet()
                return ForexFactoryWeeklyProvider(get = { """[{"title":"Synthetic GDP","country":"USD","date":"2024-02-01T08:30:00-05:00","impact":"High"}]""" }).fetch()
            }
        }
        testApplication {
            val ctx = AppContext(dir, providers = emptyList(), calendarProviders = listOf(provider))
            application { module(ctx) }

            // A synthetic USD high-impact release every 3 hours for the whole data period.
            val csv = buildString {
                appendLine("datetime,currency,impact,event")
                var t = day0
                while (t < day0 + 13 * 86_400_000L) { appendLine("${Instant.ofEpochMilli(t)},USD,high,SYNTHETIC release"); t += 3 * 3_600_000L }
            }
            val (impStatus, imported) = call("POST", "/api/calendar/imports/csv?tz=UTC&filename=synthetic.csv&from=2024-01-08&to=2024-01-20&currencies=USD,EUR", csv, raw = true)
            assertEquals(HttpStatusCode.OK, impStatus, imported.toString())
            assertEquals(104, imported.jsonObject["inserted"]!!.jsonPrimitive.content.toInt())
            val coverage = imported.jsonObject["coverage"]!!.jsonObject
            assertEquals(day0.toString(), coverage.str("from"))
            assertEquals((day0 + 13 * 86_400_000L).toString(), coverage.str("to"))
            assertEquals("HIGH", coverage.str("minImpact"))
            assertTrue(imported.jsonObject["notes"]!!.jsonArray.any { it.jsonPrimitive.content.contains("only vouches for high-impact") })

            val (_, events) = call("GET", "/api/calendar/events?from=$day0&to=${day0 + 86_400_000L}&currencies=USD")
            assertEquals(8, events.jsonArray.size)
            val (_, noEur) = call("GET", "/api/calendar/events?from=$day0&to=${day0 + 86_400_000L}&currencies=EUR")
            assertEquals(0, noEur.jsonArray.size)

            val (_, blocked) = call("POST", "/api/calendar/check", """{"symbol":"EURUSD","time":${day0 + 3 * 3_600_000L - 600_000L},"filter":{"minutesBefore":15,"minutesAfter":15}}""")
            assertEquals("BLOCKED", blocked.str("status"), blocked.toString())
            val (_, clear) = call("POST", "/api/calendar/check", """{"symbol":"EURUSD","time":${day0 + 90 * 60_000L},"filter":{"minutesBefore":15,"minutesAfter":15}}""")
            assertEquals("CLEAR", clear.str("status"), clear.toString())
            val (_, medium) = call("POST", "/api/calendar/check", """{"symbol":"EURUSD","time":${day0 + 90 * 60_000L},"filter":{"minImpact":"MEDIUM"}}""")
            assertEquals("NOT_EVALUATED", medium.str("status"), "a high-impact-only file cannot vouch for medium-impact news")

            // Backtest with and without the filter on synthetic prices.
            val jobId = AppJson.parseToJsonElement(client.post("/api/imports/csv?symbol=EURUSD") { setBody(randomCsv(12)) }.bodyAsText()).str("id")
            var job: JsonElement
            do { Thread.sleep(50); job = call("GET", "/api/imports/$jobId").second } while (job.str("status") == "RUNNING")
            suspend fun backtest(news: String): JsonObject {
                val (s, started) = call("POST", "/api/backtests", """{"config":{"strategyId":"ema-crossover","symbol":"EURUSD","from":${day0 + 2 * 86_400_000L},"to":${day0 + 12 * 86_400_000L},
                    "params":{"timeframe":1,"fast":5,"slow":20},"riskPercent":"1","warmupDays":2,"limits":{"maxRiskPerTradePercent":"5"},"newsFilter":$news}}""")
                assertEquals(HttpStatusCode.OK, s, started.toString())
                var d: JsonElement
                var tries = 0
                do { Thread.sleep(100); d = call("GET", "/api/backtests/${started.str("id")}").second } while (d.jsonObject["run"]!!.str("status") == "RUNNING" && tries++ < 300)
                assertEquals("COMPLETED", d.jsonObject["run"]!!.str("status"), d.toString().take(400))
                return d.jsonObject["result"]!!.jsonObject
            }
            val plain = backtest("""{"enabled":false}""")
            val filtered = backtest("""{"enabled":true,"minutesBefore":20,"minutesAfter":20}""")
            val report = filtered["newsFilter"]!!.jsonObject
            assertTrue(report.str("blocked").toInt() > 0, report.toString().take(300))
            assertEquals(0, report.str("notEvaluated").toInt())
            assertEquals("100.0", report.str("windowCoveragePercent"))
            assertEquals(listOf("EUR", "USD"), report["currencies"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertTrue(filtered["trades"]!!.jsonArray.size < plain["trades"]!!.jsonArray.size)
            assertTrue(plain["newsFilter"] == null || plain["newsFilter"].toString() == "null")
            // No trade entered inside a blackout (entries fill one minute after the signal).
            for (t in filtered["trades"]!!.jsonArray) {
                val signal = filtered["entryContexts"]!!.jsonObject[t.str("positionId")]!!.str("signalTime").toLong()
                val sinceEvent = Math.floorMod(signal - day0, 3 * 3_600_000L)
                assertTrue(sinceEvent >= 20 * 60_000L && sinceEvent < 3 * 3_600_000L - 20 * 60_000L, "signal ${Instant.ofEpochMilli(signal)} is in a blackout")
            }
            val (badStatus, _) = call("POST", "/api/backtests", """{"config":{"strategyId":"ema-crossover","symbol":"EURUSD","from":$day0,"to":${day0 + 86_400_000L},"newsFilter":{"enabled":true,"minutesBefore":0,"minutesAfter":0}}}""")
            assertEquals(HttpStatusCode.BadRequest, badStatus)

            // The live scanner's safety check uses the same calendar.
            val (ss, scanner) = call("PUT", "/api/live/scanner", """{"newsFilter":{"enabled":true,"minutesBefore":15,"minutesAfter":15}}""")
            assertEquals(HttpStatusCode.OK, ss, scanner.toString())
            assertEquals(dev.yveskalume.yvedge.core.calendar.NewsStatus.BLOCKED, ctx.scanner.marketCheck("EURUSD", day0 + 3 * 3_600_000L + 60_000L).news!!.status)
            assertEquals(dev.yveskalume.yvedge.core.calendar.NewsStatus.CLEAR, ctx.scanner.marketCheck("EURUSD", day0 + 90 * 60_000L).news!!.status)
            call("PUT", "/api/live/scanner", """{"newsFilter":{"enabled":false}}""")

            // Provider fetch, throttled.
            val (fs, fetched) = call("POST", "/api/calendar/providers/fake-week/fetch")
            assertEquals(HttpStatusCode.OK, fs, fetched.toString())
            val (again, _) = call("POST", "/api/calendar/providers/fake-week/fetch")
            assertEquals(HttpStatusCode.BadRequest, again)
            assertEquals(1, fetches.get())
            val (_, providers) = call("PUT", "/api/calendar/providers/fake-week/auto-refresh", """{"enabled":true}""")
            assertEquals("true", providers.jsonArray.single().str("autoRefresh"))
            assertTrue(providers.jsonArray.single().str("lastResult").contains("1 events"))

            // Deleting an import removes its events and its coverage claim together.
            val (_, imports) = call("GET", "/api/calendar/imports")
            assertEquals(2, imports.jsonArray.size)
            val (ds, _) = call("DELETE", "/api/calendar/imports/${coverage.str("id")}")
            assertEquals(HttpStatusCode.NoContent, ds)
            val (_, after) = call("GET", "/api/calendar/events?from=$day0&to=${day0 + 86_400_000L}")
            assertEquals(0, after.jsonArray.size)
            val (_, gone) = call("POST", "/api/calendar/check", """{"symbol":"EURUSD","time":${day0 + 3 * 3_600_000L},"filter":{}}""")
            assertEquals("NOT_EVALUATED", gone.str("status"))

            val (_, sessions) = call("GET", "/api/sessions/timeline?from=${day0 + 2 * 86_400_000L}&to=${day0 + 3 * 86_400_000L}")
            assertTrue(sessions.jsonArray.any { it.str("name") == "London/New York overlap" })
            val (_, live) = call("GET", "/api/calendar/live")
            assertEquals("DISABLED", live.jsonObject["symbols"]!!.jsonArray.first().jsonObject["check"]!!.str("status"))
            ctx.db.close()
        }
    }
}
