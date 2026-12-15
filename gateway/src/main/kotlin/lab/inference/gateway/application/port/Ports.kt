package lab.inference.gateway.application.port

import lab.inference.gateway.domain.EngineSignals
import lab.inference.gateway.domain.Outcome
import lab.inference.gateway.domain.Usage

enum class ApiKind { CHAT, COMPLETION }

data class Message(val role: String, val text: String)

sealed interface Prompt {
    data class Messages(val messages: List<Message>) : Prompt
    data class Text(val text: String) : Prompt
    data class TokenIds(val count: Int) : Prompt
}

data class CompletionCommand(
    val requestId: String,
    val user: String,
    val kind: ApiKind,
    val prompt: Prompt,
    val maxOutputTokens: Int,
    val stream: Boolean,
    val clientWantsUsage: Boolean,
    val engineBody: String,
    val task: String? = null,
)

enum class FailureReason(val code: String, val admission: Boolean = false) {
    INPUT_TOO_LONG("input_too_long"),
    CAPACITY("capacity", admission = true),
    QUEUE_FULL("queue_full", admission = true),
    QUEUE_TIMEOUT("queue_timeout", admission = true),
    USER_QUOTA("user_quota", admission = true),
    USER_CONCURRENCY("user_concurrency", admission = true),
    ENGINE_UNAVAILABLE("upstream_unavailable"),
    ENGINE_TIMEOUT("upstream_timeout"),
    ENGINE_FAILED("upstream_error"),
}

class ClientDisconnected(cause: Throwable) : RuntimeException("client disconnected", cause)

interface CompletionUseCase {
    suspend fun complete(command: CompletionCommand, sink: ResponseSink): Outcome
}

interface ResponseSink {
    val committed: Boolean
    fun header(name: String, value: String)
    suspend fun fail(reason: FailureReason, retryAfterSeconds: Long? = null)
    suspend fun passthrough(status: Int, body: String)
    suspend fun complete(body: String)

    /** Writes to the stream throw [ClientDisconnected] once the client is gone. */
    suspend fun stream(block: suspend (EventWriter) -> Unit)
}

fun interface EventWriter {
    suspend fun write(text: String, flush: Boolean)
}

data class EngineRequest(
    val requestId: String,
    val kind: ApiKind,
    val body: String,
    val stream: Boolean,
    val forwardUsage: Boolean,
)

class GenerationProgress {
    @Volatile var firstTokenAt: Long? = null
    @Volatile var chunks: Int = 0
    @Volatile var usage: Usage = Usage()

    fun consumed(estimatedInput: Int): Long =
        if (usage.completionTokens != null) usage.total(estimatedInput)
        else if (chunks > 0) estimatedInput.toLong() + chunks
        else 0
}

sealed interface GenerationResult {
    val usage: Usage

    data class Completed(override val usage: Usage) : GenerationResult
    data class UpstreamError(val status: Int, override val usage: Usage) : GenerationResult
    data class Failed(val reason: FailureReason, val outcome: Outcome, val detail: String?, override val usage: Usage) :
        GenerationResult
}

interface InferenceEngine {
    suspend fun generate(request: EngineRequest, sink: ResponseSink, progress: GenerationProgress): GenerationResult
}

interface EngineTelemetry {
    suspend fun read(): EngineSignals
}

interface TokenCounter {
    val name: String
    fun count(text: String): Int
}

interface GatewayMetrics {
    fun received()
    fun admitted()
    fun rejected(reason: FailureReason)
    fun cancelledWhileQueued()
    fun doubleRelease()
    fun outcome(outcome: Outcome)
    fun admissionDecision(nanos: Long)
    fun queueWait(nanos: Long)
    fun requestDuration(nanos: Long)
    fun upstreamTtft(nanos: Long)
    fun estimated(inputTokens: Int, outputTokens: Int)
    fun actual(usage: Usage, estimatedInput: Int)
}
