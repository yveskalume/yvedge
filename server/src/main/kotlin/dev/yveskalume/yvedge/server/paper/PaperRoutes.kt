package dev.yveskalume.yvedge.server.paper

import dev.yveskalume.yvedge.core.BigDecimalAsString
import dev.yveskalume.yvedge.core.execution.OrderRequest
import dev.yveskalume.yvedge.server.AppContext
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class PaperModifyRequest(val stopLoss: BigDecimalAsString? = null, val takeProfit: BigDecimalAsString? = null)

@Serializable
data class PaperCloseRequest(val lots: BigDecimalAsString? = null)

fun Route.paperRoutes(ctx: AppContext) {
    route("/paper") {
        get { call.respond(ctx.paper.list()) }
        post { call.respond(ctx.paper.create(call.receive<CreatePaperAccountRequest>())) }
        route("/{id}") {
            get { call.respond(ctx.paper.state(call.parameters["id"]!!)) }
            delete { ctx.paper.delete(call.parameters["id"]!!); call.respond(HttpStatusCode.NoContent) }
            get("/performance") { call.respond(ctx.paper.performance(call.parameters["id"]!!)) }
            post("/orders") { call.respond(ctx.paper.submit(call.parameters["id"]!!, call.receive<OrderRequest>())) }
            post("/orders/{oid}/cancel") { call.respond(ctx.paper.cancel(call.parameters["id"]!!, call.parameters["oid"]!!.toLong())) }
            post("/positions/{pid}/modify") {
                val r = call.receive<PaperModifyRequest>()
                call.respond(ctx.paper.modify(call.parameters["id"]!!, call.parameters["pid"]!!.toLong(), r.stopLoss, r.takeProfit))
            }
            post("/positions/{pid}/close") {
                val r = call.receive<PaperCloseRequest>()
                call.respond(ctx.paper.close(call.parameters["id"]!!, call.parameters["pid"]!!.toLong(), r.lots))
            }
            post("/stop") { call.respond(ctx.paper.stop(call.parameters["id"]!!)) }
        }
    }
}
