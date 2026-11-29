package dev.yveskalume.yvedge.server

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.execution.ConversionUnavailableException
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.core.indicator.IndicatorRegistry
import dev.yveskalume.yvedge.core.market.DataValidator
import dev.yveskalume.yvedge.core.market.Instrument
import dev.yveskalume.yvedge.core.market.Timeframe
import dev.yveskalume.yvedge.core.market.TradingSessions
import dev.yveskalume.yvedge.core.market.aggregate
import dev.yveskalume.yvedge.core.risk.PositionSizer
import dev.yveskalume.yvedge.core.risk.SizingRequest
import dev.yveskalume.yvedge.server.db.JournalEntry
import dev.yveskalume.yvedge.server.calendar.calendarRoutes
import dev.yveskalume.yvedge.server.live.liveRoutes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.http.content.singlePageApplication
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import dev.yveskalume.yvedge.server.paper.paperRoutes
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.slf4j.event.Level
import java.time.LocalDate
import java.time.ZoneId

@Serializable
data class ApiError(val error: String, val details: List<String> = emptyList())

@Serializable
data class StepRequest(val view: ChartView = ChartView(), val count: Int = 1, val timeframe: Timeframe? = null)

@Serializable
data class JumpRequest(val view: ChartView = ChartView(), val time: Long)

@Serializable
data class ViewRequest(val view: ChartView = ChartView())

@Serializable
data class OrderCommand(val view: ChartView = ChartView(), val order: OrderRequest)

@Serializable
data class ModifyCommand(val view: ChartView = ChartView(), val stopLoss: BigDecimalAsString? = null, val takeProfit: BigDecimalAsString? = null)

@Serializable
data class CloseCommand(val view: ChartView = ChartView(), val lots: BigDecimalAsString? = null)

@Serializable
data class DownloadRequest(val provider: String = "dukascopy", val symbol: String, val from: String, val to: String, val refresh: Boolean = false)

@Serializable
data class MarketViewRequest(val view: ChartView = ChartView(), val to: Long? = null)

/** A pattern detection with bar indexes resolved to times (ms, close of the bar where it became known). */
@Serializable
data class PatternView(
    val type: String, val bias: String, val status: String, val detectedAt: Long, val statusAt: Long,
    val confirmationLevel: Double?, val invalidationLevel: Double?, val explanation: String, val pointTimes: List<Long>,
)

@Serializable
data class CoverageResponse(
    val coverage: dev.yveskalume.yvedge.server.db.Coverage,
    val gaps: List<dev.yveskalume.yvedge.core.market.DataGap>,
    val missingGapCount: Int,
)

fun Application.module(ctx: AppContext) {
    install(ContentNegotiation) { json(AppJson) }
    install(CallLogging) { level = Level.INFO; filter { it.request.local.uri.startsWith("/api") } }
    install(StatusPages) {
        exception<NotFoundException> { call, e -> call.respond(HttpStatusCode.NotFound, ApiError(e.message ?: "Not found")) }
        exception<ConflictException> { call, e -> call.respond(HttpStatusCode.Conflict, ApiError(e.message ?: "Not possible right now")) }
        exception<IllegalArgumentException> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError(e.message ?: "Bad request")) }
        exception<ConversionUnavailableException> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError(e.message ?: "Conversion unavailable")) }
        exception<kotlinx.serialization.SerializationException> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError("Invalid request body: ${e.message}")) }
        exception<io.ktor.server.plugins.BadRequestException> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError(e.cause?.message ?: e.message ?: "Bad request")) }
        exception<Throwable> { call, e ->
            call.application.environment.log.error("Unhandled error", e)
            call.respond(HttpStatusCode.InternalServerError, ApiError(e.message ?: e.toString()))
        }
    }

    routing {
        route("/api") {
            get("/health") { call.respond(mapOf("status" to "ok")) }

            // ---------------------------------------------------------------- instruments
            get("/instruments") { call.respond(ctx.instruments.all()) }
            put("/instruments/{symbol}") {
                val spec = call.receive<Instrument>()
                require(spec.symbol == call.parameters["symbol"]) { "Symbol mismatch" }
                require(spec.pricePrecision in 0..10 && spec.tickSize.signum() > 0 && spec.contractSize.signum() > 0 &&
                    spec.minQuantity.signum() > 0 && spec.quantityStep.signum() > 0) { "Invalid instrument specification" }
                ctx.instruments.save(spec)
                call.respond(spec)
            }

            get("/indicators") { call.respond(IndicatorRegistry.all.map { it.metadata }) }
            get("/sessions") { call.respond(TradingSessions.DEFAULT) }

            // ---------------------------------------------------------------- market data
            get("/market/{symbol}/coverage") {
                val symbol = call.symbol(ctx)
                val cov = ctx.bars.coverage(symbol)
                val gaps = if (cov.first != null && cov.bars <= 3_000_000) {
                    DataValidator.validate(ctx.bars.load(symbol, cov.first, cov.last!! + 1)).gaps
                } else emptyList()
                val missing = gaps.filter { !it.expectedClosure }
                call.respond(CoverageResponse(cov, missing.sortedByDescending { it.missingMinutes }.take(200), missing.size))
            }
            post("/market/{symbol}/chart") {
                val symbol = call.symbol(ctx)
                val req = call.receive<MarketViewRequest>()
                val view = req.view
                val to = req.to ?: ((ctx.bars.coverage(symbol).last ?: 0L) + 60_000L)
                val need = Charts.m1Needed(view, Charts.warmupFor(view))
                val from = ctx.bars.timeBefore(symbol, to, need) ?: to
                val m1 = ctx.bars.load(symbol, view.timeframe.bucketStart(from), to)
                call.respond(Charts.build(symbol, aggregate(m1, view.timeframe), view))
            }
            post("/market/{symbol}/patterns") {
                val symbol = call.symbol(ctx)
                val req = call.receive<MarketViewRequest>()
                val tf = req.view.timeframe
                val to = req.to ?: ((ctx.bars.coverage(symbol).last ?: 0L) + 60_000L)
                val from = ctx.bars.timeBefore(symbol, to, Charts.m1Needed(ChartView(tf, 400), 0)) ?: to
                val bars = aggregate(ctx.bars.load(symbol, tf.bucketStart(from), to), tf)
                val found = dev.yveskalume.yvedge.core.strategy.PatternDetector.detect(bars.map { it.bid })
                call.respond(found.takeLast(40).reversed().map { d ->
                    PatternView(d.type, d.bias.name, d.status.name, bars[d.detectedAt].time + tf.millis, bars[d.knownAt].time + tf.millis,
                        d.confirmationLevel, d.invalidationLevel, d.explanation, d.points.map { bars[it.index].time })
                })
            }
            delete("/market/{symbol}/bars") {
                val symbol = call.symbol(ctx)
                val from = call.request.queryParameters["from"]?.toLong() ?: throw IllegalArgumentException("from is required")
                val to = call.request.queryParameters["to"]?.toLong() ?: throw IllegalArgumentException("to is required")
                call.respond(mapOf("deleted" to ctx.bars.delete(symbol, from, to)))
            }

            // ---------------------------------------------------------------- imports
            get("/imports") { call.respond(ctx.imports.list()) }
            get("/imports/{id}") { call.respond(ctx.imports.get(call.id()) ?: throw NotFoundException("Job not found")) }
            post("/imports/{id}/cancel") { call.respond(mapOf("cancelled" to ctx.imports.cancel(call.id()))) }
            post("/imports/{id}/retry") { call.respond(ctx.imports.retry(call.id()) ?: throw NotFoundException("Job not found")) }
            post("/imports/csv") {
                val symbol = call.request.queryParameters["symbol"] ?: throw IllegalArgumentException("symbol is required")
                ctx.instruments.get(symbol) ?: throw IllegalArgumentException("Unknown instrument $symbol")
                val zone = ZoneId.of(call.request.queryParameters["tz"] ?: "UTC")
                val name = call.request.queryParameters["filename"] ?: "upload.csv"
                call.respond(ctx.imports.importCsv(symbol, call.receiveText(), zone, name))
            }
            post("/imports/download") {
                val req = call.receive<DownloadRequest>()
                ctx.instruments.get(req.symbol) ?: throw IllegalArgumentException("Unknown instrument ${req.symbol}")
                call.respond(ctx.imports.download(req.provider, req.symbol, LocalDate.parse(req.from), LocalDate.parse(req.to), req.refresh))
            }

            // ---------------------------------------------------------------- replay
            get("/replays") { call.respond(ctx.replayService.list()) }
            post("/replays") {
                val id = ctx.replayService.create(call.receive<CreateReplayRequest>())
                call.respond(ctx.replayService.state(id, ChartView()))
            }
            route("/replays/{id}") {
                post("/view") { call.respond(ctx.replayService.state(call.id(), call.receive<ViewRequest>().view)) }
                post("/assistant") { call.respond(ctx.replayService.assistant(call.id(), call.receive<AssistantRequest>())) }
                delete { ctx.replayService.delete(call.id()); call.respond(HttpStatusCode.NoContent) }
                post("/step") {
                    val r = call.receive<StepRequest>()
                    call.respond(ctx.replayService.step(call.id(), r.view, r.count, r.timeframe))
                }
                post("/jump") { val r = call.receive<JumpRequest>(); call.respond(ctx.replayService.jump(call.id(), r.view, r.time)) }
                post("/restart") { call.respond(ctx.replayService.restart(call.id(), call.receive<ViewRequest>().view)) }
                post("/orders") { val r = call.receive<OrderCommand>(); call.respond(ctx.replayService.submit(call.id(), r.view, r.order)) }
                post("/orders/{orderId}/cancel") {
                    call.respond(ctx.replayService.cancel(call.id(), call.receive<ViewRequest>().view, call.parameters["orderId"]!!.toLong()))
                }
                post("/positions/{pid}/modify") {
                    val r = call.receive<ModifyCommand>()
                    call.respond(ctx.replayService.modify(call.id(), r.view, call.parameters["pid"]!!.toLong(), r.stopLoss, r.takeProfit))
                }
                post("/positions/{pid}/close") {
                    val r = call.receive<CloseCommand>()
                    call.respond(ctx.replayService.close(call.id(), r.view, call.parameters["pid"]!!.toLong(), r.lots))
                }
            }

            // ---------------------------------------------------------------- strategies & backtests
            get("/strategies") { call.respond(ctx.backtests.strategies()) }
            get("/strategy-configs") { call.respond(ctx.backtests.configs()) }
            post("/strategy-configs") { call.respond(ctx.backtests.saveConfig(call.receive<StrategyConfig>())) }
            delete("/strategy-configs/{id}") { ctx.backtests.deleteConfig(call.id()); call.respond(HttpStatusCode.NoContent) }
            get("/backtests") { call.respond(ctx.backtests.list()) }
            post("/backtests") { call.respond(ctx.backtests.start(call.receive<BacktestRequest>())) }
            get("/backtests/{id}") { call.respond(ctx.backtests.get(call.id())) }
            post("/backtests/{id}/cancel") { call.respond(mapOf("cancelled" to ctx.backtests.cancel(call.id()))) }
            delete("/backtests/{id}") { ctx.backtests.delete(call.id()); call.respond(HttpStatusCode.NoContent) }

            // ---------------------------------------------------------------- live market (Phase 5)
            liveRoutes(ctx)
            paperRoutes(ctx)

            // ---------------------------------------------------------------- economic calendar and sessions
            calendarRoutes(ctx)

            // ---------------------------------------------------------------- risk
            post("/risk/size") {
                val req = call.receive<SizingRequest>()
                val instrument = ctx.instruments.get(req.symbol) ?: throw IllegalArgumentException("Unknown instrument ${req.symbol}")
                call.respond(PositionSizer.size(req, instrument))
            }

            // ---------------------------------------------------------------- journal
            get("/trades") {
                val q = call.request.queryParameters
                call.respond(ctx.trades.list(q["symbol"], q["source"]))
            }
            put("/trades/{key}/journal") {
                ctx.trades.saveJournal(call.parameters["key"]!!, call.receive<JournalEntry>())
                call.respond(HttpStatusCode.NoContent)
            }
            get("/trades.csv") {
                val q = call.request.queryParameters
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"yvedge-trades.csv\"")
                call.respondText(Journal.toCsv(ctx.trades.list(q["symbol"], q["source"])), ContentType.Text.CSV)
            }

            // ---------------------------------------------------------------- drawings & settings
            get("/drawings/{symbol}") { call.respond(ctx.drawings.get(call.parameters["symbol"]!!) ?: kotlinx.serialization.json.JsonArray(emptyList())) }
            put("/drawings/{symbol}") {
                ctx.drawings.put(call.parameters["symbol"]!!, call.receive<JsonElement>())
                call.respond(HttpStatusCode.NoContent)
            }
            get("/settings") { call.respond(JsonObject(ctx.settings.all())) }
            put("/settings/{key}") {
                ctx.settings.put(call.parameters["key"]!!, call.receive<JsonElement>())
                call.respond(HttpStatusCode.NoContent)
            }
        }

        // Compiled React app (web/dist, bundled at build time) with client-side routing fallback.
        singlePageApplication {
            useResources = true
            filesPath = "static"
            defaultPage = "index.html"
        }
    }
}

private fun RoutingCall.id(): String = parameters["id"]!!
private fun RoutingCall.symbol(ctx: AppContext): String {
    val s = parameters["symbol"]!!
    ctx.instruments.get(s) ?: throw NotFoundException("Unknown instrument $s")
    return s
}
