package lab.inference.gateway.adapter.inbound.http

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import io.ktor.utils.io.writeStringUtf8
import io.netty.channel.ChannelFutureListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import lab.inference.gateway.application.port.ClientDisconnected
import lab.inference.gateway.application.port.EventWriter
import lab.inference.gateway.application.port.FailureReason
import lab.inference.gateway.application.port.ResponseSink

class KtorResponseSink(private val call: ApplicationCall) : ResponseSink {

    override val committed get() = call.response.isCommitted

    override fun header(name: String, value: String) = call.response.header(name, value)

    override suspend fun fail(reason: FailureReason, retryAfterSeconds: Long?) {
        if (committed) return
        retryAfterSeconds?.let { call.response.header(HttpHeaders.RetryAfter, it.toString()) }
        val status = status(reason)
        call.respondText(errorJson(reason.code, "request failed: ${reason.code}", status), ContentType.Application.Json,
            HttpStatusCode.fromValue(status))
    }

    override suspend fun passthrough(status: Int, body: String) =
        call.respondText(body, ContentType.Application.Json, HttpStatusCode.fromValue(status))

    override suspend fun complete(body: String) = call.respondText(body, ContentType.Application.Json)

    override suspend fun stream(block: suspend (EventWriter) -> Unit) =
        call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
            val channel = this
            block { text, flush ->
                try {
                    channel.writeStringUtf8(text)
                    if (flush) channel.flush()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    throw ClientDisconnected(e)
                }
            }
        }

    private fun status(reason: FailureReason) = when (reason) {
        FailureReason.INPUT_TOO_LONG -> 400
        FailureReason.USER_QUOTA, FailureReason.USER_CONCURRENCY -> 429
        FailureReason.CAPACITY, FailureReason.QUEUE_FULL, FailureReason.QUEUE_TIMEOUT,
        FailureReason.ENGINE_UNAVAILABLE -> 503
        FailureReason.ENGINE_TIMEOUT -> 504
        FailureReason.ENGINE_FAILED -> 502
    }
}

fun errorJson(type: String, message: String, code: Int): String =
    """{"error":{"message":${Json.encodeToString(JsonPrimitive(message))},"type":"$type","code":$code}}"""

/**
 * Netty does not cancel a handler that is not writing, which is where queued requests sit.
 * Cancel the handler when the connection closes; the returned function detaches the listener.
 */
fun cancelOnDisconnect(call: ApplicationCall, job: Job): () -> Unit {
    val engineCall = (call as? RoutingCall)?.pipelineCall?.engineCall ?: call
    val channel = (engineCall as? NettyApplicationCall)?.context?.channel() ?: return {}
    val listener = ChannelFutureListener { job.cancel(CancellationException("client disconnected")) }
    channel.closeFuture().addListener(listener)
    return { channel.closeFuture().removeListener(listener) }
}
