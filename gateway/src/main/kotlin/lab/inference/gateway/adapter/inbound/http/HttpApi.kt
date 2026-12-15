package lab.inference.gateway.adapter.inbound.http

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import lab.inference.gateway.Gateway
import lab.inference.gateway.application.port.ApiKind
import lab.inference.gateway.config.GatewayConfig
import lab.inference.gateway.domain.Outcome
import org.slf4j.LoggerFactory
import java.util.UUID

fun Application.httpApi(gateway: Gateway) {
    val log = LoggerFactory.getLogger("http")
    val config = gateway.config
    val parser = RequestParser(RequestLimits(config.limits.maxOutputTokens, config.limits.defaultMaxTokens))

    install(StatusPages) {
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            log.error("unhandled error", cause)
            if (!call.response.isCommitted) {
                call.respondText(errorJson("gateway_error", "internal gateway error", 500), ContentType.Application.Json,
                    HttpStatusCode.InternalServerError)
            }
        }
    }

    suspend fun RoutingContext.complete(kind: ApiKind) {
        val requestId = "gw-" + UUID.randomUUID()
        val user = call.request.header(config.users.header)?.takeIf { it.isNotBlank() }?.take(128) ?: "anonymous"
        val task = call.request.header(config.tasks.header)?.takeIf { it.isNotBlank() }?.take(128)
        call.response.header("X-Gateway-Request-Id", requestId)
        val length = call.request.contentLength()
        if (length != null && length > config.limits.maxBodyBytes) {
            gateway.metrics.outcome(Outcome.INVALID)
            return call.respondText(errorJson("invalid_request", "body too large", 413), ContentType.Application.Json,
                HttpStatusCode.PayloadTooLarge)
        }
        val command = try {
            parser.parse(call.receiveText(), kind, requestId, user, task)
        } catch (e: InvalidRequest) {
            gateway.metrics.outcome(Outcome.INVALID)
            return call.respondText(errorJson("invalid_request", e.message.orEmpty(), 400), ContentType.Application.Json,
                HttpStatusCode.BadRequest)
        }
        val detach = cancelOnDisconnect(call, currentCoroutineContext()[Job]!!)
        try {
            gateway.completions.complete(command, KtorResponseSink(call))
        } finally {
            detach()
        }
    }

    routing {
        post("/v1/chat/completions") { complete(ApiKind.CHAT) }
        post("/v1/completions") { complete(ApiKind.COMPLETION) }
        get("/health") {
            call.respondText("""{"status":"ok","engine_metrics_stale":${gateway.pressure.isStale()}}""",
                ContentType.Application.Json)
        }
        get("/metrics") {
            call.respondText(gateway.metrics.scrape(), ContentType.parse("text/plain; version=0.0.4; charset=utf-8"))
        }
        get("/admin/queue") { call.respondText(adminView(gateway).toString(), ContentType.Application.Json) }
        get("/admin/config") {
            call.respondText(Json.encodeToString(GatewayConfig.serializer(), config), ContentType.Application.Json)
        }
    }
}

private fun adminView(gateway: Gateway): JsonObject {
    fun obj(vararg pairs: Pair<String, Any?>) = JsonObject(pairs.associate { (k, v) -> k to json(v) })
    val engine = gateway.pressure.latest
    val adaptive = gateway.adaptive?.state()
    return JsonObject(buildMap {
        put("controller", Json.encodeToJsonElement(gateway.admission.snapshot()))
        put("engine_metrics_stale", JsonPrimitive(gateway.pressure.isStale()))
        put("open_requests", JsonPrimitive(gateway.completions.openRequests))
        engine?.let {
            put("engine", obj("kvUsage" to it.kvUsage, "running" to it.running, "waiting" to it.waiting,
                "preemptionsTotal" to it.preemptionsTotal, "numGpuBlocks" to it.numGpuBlocks, "blockSize" to it.blockSize))
        }
        adaptive?.let {
            put("adaptive", obj("budget" to it.budget, "kvEwma" to it.kvEwma, "waitingEwma" to it.waitingEwma,
                "preemptionRate" to it.preemptionRate, "safeMode" to it.safeMode, "lastAction" to it.lastAction,
                "decreases" to it.decreases, "increases" to it.increases))
        }
    })
}

private fun json(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    else -> JsonPrimitive(value.toString())
}
