package lab.inference.gateway.adapter.outbound.vllm

import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import lab.inference.gateway.application.port.ApiKind
import lab.inference.gateway.application.port.ClientDisconnected
import lab.inference.gateway.application.port.EngineRequest
import lab.inference.gateway.application.port.FailureReason
import lab.inference.gateway.application.port.GenerationProgress
import lab.inference.gateway.application.port.GenerationResult
import lab.inference.gateway.application.port.InferenceEngine
import lab.inference.gateway.application.port.ResponseSink
import lab.inference.gateway.domain.Outcome
import lab.inference.gateway.domain.Usage
import java.io.IOException
import java.net.ConnectException

data class VllmSettings(val baseUrl: String, val connectTimeoutMs: Long, val requestTimeoutMs: Long, val idleTimeoutMs: Long)

class VllmEngine(
    private val client: HttpClient,
    private val settings: VllmSettings,
    private val clock: () -> Long = System::nanoTime,
) : InferenceEngine {

    private val json = Json { ignoreUnknownKeys = true }
    private val usageField = Regex(""""usage"\s*:\s*\{""")
    private val emptyChoices = Regex(""""choices"\s*:\s*\[\s*]""")
    private val content = Regex(""""(content|text)"\s*:\s*"[^"]""")

    override suspend fun generate(request: EngineRequest, sink: ResponseSink, progress: GenerationProgress): GenerationResult =
        try {
            client.preparePost(settings.baseUrl + path(request.kind)) {
                contentType(ContentType.Application.Json)
                header("X-Request-Id", request.requestId)
                setBody(request.body)
                timeout {
                    requestTimeoutMillis = settings.requestTimeoutMs
                    socketTimeoutMillis = settings.idleTimeoutMs
                    connectTimeoutMillis = settings.connectTimeoutMs
                }
            }.execute { response ->
                when {
                    response.status != HttpStatusCode.OK -> {
                        sink.passthrough(response.status.value, response.bodyAsText())
                        GenerationResult.UpstreamError(response.status.value, Usage())
                    }
                    request.stream -> relay(response, request, sink, progress)
                    else -> {
                        val body = response.bodyAsText()
                        progress.firstTokenAt = clock()
                        sink.complete(body)
                        GenerationResult.Completed(usage(body))
                    }
                }
            }
        } catch (e: ClientDisconnected) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: ConnectException) {
            failed(FailureReason.ENGINE_UNAVAILABLE, Outcome.UPSTREAM_UNAVAILABLE, e, progress)
        } catch (e: ConnectTimeoutException) {
            failed(FailureReason.ENGINE_UNAVAILABLE, Outcome.UPSTREAM_UNAVAILABLE, e, progress)
        } catch (e: HttpRequestTimeoutException) {
            failed(FailureReason.ENGINE_TIMEOUT, Outcome.TIMEOUT, e, progress)
        } catch (e: SocketTimeoutException) {
            failed(FailureReason.ENGINE_TIMEOUT, Outcome.TIMEOUT, e, progress)
        } catch (e: IOException) {
            failed(FailureReason.ENGINE_FAILED, Outcome.STREAM_BROKEN, e, progress)
        }

    private suspend fun relay(
        response: HttpResponse,
        request: EngineRequest,
        sink: ResponseSink,
        progress: GenerationProgress,
    ): GenerationResult {
        var done = false
        var broken: Throwable? = null
        sink.stream { out ->
            val channel = response.bodyAsChannel()
            var dropBlank = false
            while (true) {
                val line = try {
                    channel.readUTF8Line()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    broken = e
                    null
                } ?: break
                if (line.startsWith("data:")) {
                    val data = line.substring(5).trim()
                    if (data == "[DONE]") {
                        done = true
                    } else {
                        if (usageField.containsMatchIn(data)) {
                            progress.usage = usage(data)
                            // vLLM always reports usage for us; hide it unless the client asked.
                            if (!request.forwardUsage && emptyChoices.containsMatchIn(data)) {
                                dropBlank = true
                                continue
                            }
                        }
                        if (content.containsMatchIn(data) && progress.chunks++ == 0) progress.firstTokenAt = clock()
                    }
                } else if (line.isEmpty() && dropBlank) {
                    dropBlank = false
                    continue
                }
                out.write(line + "\n", flush = line.isEmpty())
            }
            out.write("", flush = true)
        }
        return when {
            done -> GenerationResult.Completed(progress.usage)
            broken is HttpRequestTimeoutException || broken is SocketTimeoutException ->
                GenerationResult.Failed(FailureReason.ENGINE_TIMEOUT, Outcome.TIMEOUT, broken.toString(), progress.usage)
            else -> GenerationResult.Failed(FailureReason.ENGINE_FAILED, Outcome.STREAM_BROKEN, broken?.toString(), progress.usage)
        }
    }

    private fun failed(reason: FailureReason, outcome: Outcome, e: Throwable, progress: GenerationProgress) =
        GenerationResult.Failed(reason, outcome, e.toString().take(200), progress.usage)

    private fun path(kind: ApiKind) = when (kind) {
        ApiKind.CHAT -> "/v1/chat/completions"
        ApiKind.COMPLETION -> "/v1/completions"
    }

    private fun usage(body: String): Usage = runCatching {
        val usage = (json.parseToJsonElement(body) as JsonObject)["usage"] as? JsonObject ?: return Usage()
        Usage(usage["prompt_tokens"]?.jsonPrimitive?.intOrNull, usage["completion_tokens"]?.jsonPrimitive?.intOrNull)
    }.getOrDefault(Usage())
}
