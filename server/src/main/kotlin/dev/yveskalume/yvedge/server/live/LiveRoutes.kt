package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.live.LiveTradeRecord
import dev.yveskalume.yvedge.server.AppContext
import dev.yveskalume.yvedge.server.ApiError
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import java.math.BigDecimal

@Serializable
data class SimulateRequest(val from: Long, val speed: Double = 60.0)

@Serializable
data class CloseLiveTradeRequest(
    val exitPrice: BigDecimalAsString,
    val exitTime: Long,
    val commission: BigDecimalAsString = BigDecimal.ZERO,
    val swap: BigDecimalAsString = BigDecimal.ZERO,
    val notes: String? = null,
)

@Serializable
data class BrokerView(
    val connected: Boolean,
    val account: BrokerAccount? = null,
    val positions: List<BrokerPosition> = emptyList(),
    val orders: List<BrokerOrder> = emptyList(),
    val specs: List<BrokerSymbolSpec> = emptyList(),
    val error: String? = null,
)

/** The OAuth redirect URI must match the one registered in the cTrader Open API application. */
private fun ApplicationCall.redirectUri(): String {
    val o = request.local
    return "${o.scheme}://${o.serverHost}:${o.serverPort}/api/live/ctrader/callback"
}

fun Route.liveRoutes(ctx: AppContext) {
    route("/live") {
        get("/status") { call.respond(ctx.live.status()) }
        get("/settings") { call.respond(ctx.liveController.settings()) }
        put("/settings") { call.respond(ctx.liveController.saveSettings(call.receive())) }
        get("/credentials") { call.respond(ctx.liveController.credentialStatus()) }
        put("/credentials") { call.respond(ctx.liveController.updateCredentials(call.receive())) }
        post("/connect") { ctx.liveController.connect(); call.respond(ctx.live.status()) }
        post("/simulate") { val r = call.receive<SimulateRequest>(); ctx.liveController.simulate(r.from, r.speed); call.respond(ctx.live.status()) }
        post("/disconnect") { ctx.liveController.disconnect(); call.respond(ctx.live.status()) }

        get("/ctrader/auth-url") { call.respond(mapOf("url" to ctx.liveController.authUrl(call.redirectUri()), "redirectUri" to call.redirectUri())) }
        get("/ctrader/callback") {
            val code = call.request.queryParameters["code"]
            val err = call.request.queryParameters["error"] ?: call.request.queryParameters["error_description"]
            if (code == null) { call.respondRedirect("/#/live?oauth=error&reason=" + java.net.URLEncoder.encode(err ?: "no code returned", Charsets.UTF_8)); return@get }
            val result = runCatching { ctx.liveController.completeOAuth(code, call.redirectUri()) }
            call.respondRedirect(if (result.isSuccess) "/#/live?oauth=ok" else "/#/live?oauth=error&reason=" + java.net.URLEncoder.encode(result.exceptionOrNull()?.message ?: "failed", Charsets.UTF_8))
        }

        get("/scanner") { call.respond(ctx.scanner.settings()) }
        put("/scanner") { call.respond(ctx.scanner.saveSettings(call.receive())) }
        get("/watch") { call.respond(ctx.scanner.watchRows()) }
        get("/setups") { call.respond(ctx.scanner.setups()) }
        get("/setups/{id}") { call.respond(ctx.scanner.setup(call.parameters["id"]!!) ?: throw dev.yveskalume.yvedge.server.NotFoundException("Setup not found")) }
        get("/setups/{id}/check") {
            val s = ctx.scanner.setup(call.parameters["id"]!!) ?: throw dev.yveskalume.yvedge.server.NotFoundException("Setup not found")
            call.respond(dev.yveskalume.yvedge.core.live.SetupRules.blockers(s, ctx.scanner.marketCheck(s.symbol, ctx.live.now())))
        }
        post("/setups/{id}/dismiss") { ctx.scanner.dismiss(call.parameters["id"]!!, ctx.live.now()); call.respond(HttpStatusCode.NoContent) }

        get("/notifications") { call.respond(ctx.notifications.list(call.request.queryParameters["after"]?.toLongOrNull() ?: 0)) }
        post("/telegram/test") { call.respond(mapOf("result" to ctx.notifications.testTelegram())) }

        get("/broker") {
            val b = ctx.live.activeProvider?.broker
            if (b == null || ctx.live.state != ConnectionState.CONNECTED) { call.respond(BrokerView(connected = false)); return@get }
            val view = runCatching { BrokerView(true, b.account(), b.positions(), b.orders(), b.symbolSpecs()) }
            call.respond(view.getOrElse { BrokerView(true, error = it.message ?: it.toString()) })
        }

        get("/trades") { call.respond(ctx.liveTrades.list()) }
        post("/trades") { call.respond(ctx.liveTrades.open(call.receive<LiveTradeRecord>(), ctx.live.now())) }
        post("/trades/{id}/close") {
            val r = call.receive<CloseLiveTradeRequest>()
            call.respond(ctx.liveTrades.close(call.parameters["id"]!!, r.exitPrice, r.exitTime, r.commission, r.swap, r.notes))
        }
    }
}
