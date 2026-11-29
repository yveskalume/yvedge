package dev.yveskalume.yvedge.server.calendar

import dev.yveskalume.yvedge.core.calendar.EconomicEvent
import dev.yveskalume.yvedge.core.calendar.Impact
import dev.yveskalume.yvedge.core.calendar.NewsCheck
import dev.yveskalume.yvedge.core.calendar.NewsFilter
import dev.yveskalume.yvedge.core.calendar.NewsFilterConfig
import dev.yveskalume.yvedge.core.market.TradingSessions
import dev.yveskalume.yvedge.server.AppContext
import dev.yveskalume.yvedge.server.NotFoundException
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.ZoneId

@Serializable
data class NewsCheckRequest(val symbol: String, val time: Long, val filter: NewsFilterConfig)

@Serializable
data class SymbolNews(val symbol: String, val currencies: List<String>, val check: NewsCheck, val next: EconomicEvent? = null)

/** News filter status of the live scanner's instruments at the live clock's "now". */
@Serializable
data class LiveNews(
    val now: Long,
    val filter: NewsFilterConfig,
    val symbols: List<SymbolNews>,
    /** Matching events (impact and category per the filter) in the next 48 hours for those instruments. */
    val upcoming: List<EconomicEvent>,
)

@Serializable
data class AutoRefreshRequest(val enabled: Boolean)

fun Route.calendarRoutes(ctx: AppContext) {
    route("/calendar") {
        get("/events") {
            val q = call.request.queryParameters
            val from = q["from"]?.toLong() ?: throw IllegalArgumentException("from is required")
            val to = q["to"]?.toLong() ?: throw IllegalArgumentException("to is required")
            require(to > from && to - from <= 400L * 86_400_000L) { "Choose a period of at most 400 days" }
            val currencies = q["currencies"]?.split(',')?.map { it.trim().uppercase() }?.filter { it.isNotEmpty() }?.ifEmpty { null }
            val minImpact = q["minImpact"]?.let { Impact.valueOf(it) } ?: Impact.LOW
            // Same event from overlapping imports is listed once.
            call.respond(ctx.calendar.store.events(from, to, currencies, minImpact).distinctBy { it.key })
        }
        get("/imports") { call.respond(ctx.calendar.store.imports()) }
        delete("/imports/{id}") { ctx.calendar.store.delete(call.parameters["id"]!!); call.respond(HttpStatusCode.NoContent) }
        post("/imports/csv") {
            val q = call.request.queryParameters
            val zone = ZoneId.of(q["tz"]?.ifBlank { null } ?: "UTC")
            call.respond(ctx.calendar.importCsv(
                call.receiveText(), zone, q["filename"] ?: "calendar.csv",
                q["from"]?.ifBlank { null }?.let(LocalDate::parse), q["to"]?.ifBlank { null }?.let(LocalDate::parse),
                q["currencies"]?.split(','), q["minImpact"]?.ifBlank { null }?.let { Impact.valueOf(it) },
            ))
        }
        get("/providers") { call.respond(ctx.calendar.providers()) }
        post("/providers/{id}/fetch") { call.respond(ctx.calendar.fetch(call.parameters["id"]!!)) }
        put("/providers/{id}/auto-refresh") { call.respond(ctx.calendar.setAutoRefresh(call.parameters["id"]!!, call.receive<AutoRefreshRequest>().enabled)) }
        post("/check") {
            val r = call.receive<NewsCheckRequest>()
            val inst = ctx.instruments.get(r.symbol) ?: throw NotFoundException("Unknown instrument ${r.symbol}")
            r.filter.validate()
            call.respond(ctx.calendar.store.snapshot(r.time, r.time + 1).check(r.time, r.filter.copy(enabled = true), inst))
        }
        get("/live") {
            val now = ctx.live.now()
            val s = ctx.scanner.settings()
            val filter = s.newsFilter
            val data = ctx.calendar.store.around(now)
            val symbols = s.entries.filter { it.enabled }.flatMap { it.symbols }.distinct().ifEmpty { ctx.instruments.all().map { it.symbol } }
            val view = filter.copy(enabled = true)
            val rows = symbols.mapNotNull { sym ->
                val inst = ctx.instruments.get(sym) ?: return@mapNotNull null
                val currencies = NewsFilter.currencies(filter, inst)
                val next = data.between(now, now + 7 * 86_400_000L).firstOrNull { it.currency in currencies && view.matches(it) }
                val check = if (filter.enabled) data.check(now, filter, inst)
                    else NewsCheck(dev.yveskalume.yvedge.core.calendar.NewsStatus.DISABLED, "News filter is off for the scanner", currencies = currencies)
                SymbolNews(sym, currencies, check, next)
            }
            val currencies = rows.flatMap { it.currencies }.toSet()
            val upcoming = data.between(now - 60 * 60_000L, now + 48 * 3_600_000L).filter { it.currency in currencies && view.matches(it) }
            call.respond(LiveNews(now, filter, rows, upcoming))
        }
    }
    get("/sessions/timeline") {
        val q = call.request.queryParameters
        val from = q["from"]?.toLong() ?: throw IllegalArgumentException("from is required")
        val to = q["to"]?.toLong() ?: throw IllegalArgumentException("to is required")
        require(to > from && to - from <= 14L * 86_400_000L) { "Choose a period of at most 14 days" }
        call.respond(TradingSessions.timeline(from, to))
    }
}
