package lab.inference.gateway.application.service

import kotlinx.coroutines.CancellationException
import lab.inference.gateway.application.port.ClientDisconnected
import lab.inference.gateway.application.port.CompletionCommand
import lab.inference.gateway.application.port.CompletionUseCase
import lab.inference.gateway.application.port.EngineRequest
import lab.inference.gateway.application.port.FailureReason
import lab.inference.gateway.application.port.GatewayMetrics
import lab.inference.gateway.application.port.GenerationProgress
import lab.inference.gateway.application.port.GenerationResult
import lab.inference.gateway.application.port.InferenceEngine
import lab.inference.gateway.application.port.Prompt
import lab.inference.gateway.application.port.ResponseSink
import lab.inference.gateway.application.port.TokenCounter
import lab.inference.gateway.domain.Demand
import lab.inference.gateway.domain.Outcome
import lab.inference.gateway.domain.Usage
import lab.inference.gateway.domain.capacity.PrefixBoundary
import lab.inference.gateway.domain.quota.TokenQuota
import net.logstash.logback.argument.StructuredArguments.kv
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs one request as a saga: charge quota, reserve capacity, generate, settle.
 * Any failure or cancellation rolls back the completed steps in reverse order.
 */
class CompletionService(
    private val admission: AdmissionController,
    private val quota: TokenQuota,
    private val engine: InferenceEngine,
    private val tokens: TokenCounter,
    private val metrics: GatewayMetrics,
    private val perMessageOverhead: Int,
    private val maxInputTokens: Int,
    private val clock: () -> Long = System::nanoTime,
) : CompletionUseCase {

    private val inFlight = AtomicInteger()
    val openRequests: Int get() = inFlight.get()

    override suspend fun complete(command: CompletionCommand, sink: ResponseSink): Outcome {
        val started = clock()
        inFlight.incrementAndGet()
        val demand = demand(command)
        metrics.estimated(demand.inputTokens, demand.maxOutputTokens)
        val progress = GenerationProgress()
        val saga = Saga()
        var outcome = Outcome.GATEWAY_ERROR
        var detail: String? = null
        try {
            if (demand.inputTokens > maxInputTokens) {
                sink.fail(FailureReason.INPUT_TOO_LONG)
                outcome = Outcome.INVALID
                return outcome
            }
            quota.charge(demand.user, demand.tokens)?.let { retryAfter ->
                sink.fail(FailureReason.USER_QUOTA, retryAfter)
                metrics.rejected(FailureReason.USER_QUOTA)
                outcome = Outcome.REJECTED
                return outcome
            }
            saga.step("refund quota") { quota.refund(demand.user, demand.tokens - progress.consumed(demand.inputTokens)) }

            outcome = Outcome.CANCELLED_QUEUED
            val admitted = admission.acquire(demand)
            sink.header("X-Gateway-Queue-Ms", "%.3f".format(admitted.queuedNanos / 1e6))
            val lease = when (admitted) {
                is Admission.Rejected -> {
                    saga.rollback()
                    sink.fail(admitted.reason, admitted.retryAfterSeconds)
                    detail = admitted.reason.code
                    outcome = Outcome.REJECTED
                    return outcome
                }
                is Admission.Admitted -> admitted.lease
            }
            saga.step("release reservation") { lease.release() }

            outcome = Outcome.CANCELLED_INFLIGHT
            val result = engine.generate(engineRequest(command), sink, progress)
            progress.usage = result.usage
            progress.firstTokenAt?.let { metrics.upstreamTtft(it - lease.admittedAt) }
            outcome = when (result) {
                is GenerationResult.Completed -> Outcome.COMPLETED
                is GenerationResult.UpstreamError -> Outcome.UPSTREAM_ERROR
                is GenerationResult.Failed -> {
                    sink.fail(result.reason)
                    detail = result.detail
                    result.outcome
                }
            }
            quota.refund(demand.user, demand.tokens - progress.consumed(demand.inputTokens))
            lease.release()
            saga.commit()
            return outcome
        } catch (e: ClientDisconnected) {
            outcome = Outcome.CANCELLED_INFLIGHT
            saga.rollback()
            return outcome
        } catch (e: CancellationException) {
            saga.rollback()
            throw e
        } catch (e: Throwable) {
            outcome = Outcome.GATEWAY_ERROR
            detail = e.toString().take(200)
            saga.rollback()
            throw e
        } finally {
            inFlight.decrementAndGet()
            finish(command, demand, outcome, progress.usage, detail, clock() - started)
        }
    }

    private fun demand(command: CompletionCommand): Demand {
        val sizes = when (val prompt = command.prompt) {
            is Prompt.Messages -> prompt.texts.map { tokens.count(it) + perMessageOverhead }
            is Prompt.Text -> listOf(tokens.count(prompt.text))
            is Prompt.TokenIds -> listOf(prompt.count)
        }
        val prefix = (command.prompt as? Prompt.Messages)?.let { prefix(it.texts, sizes) }.orEmpty()
        return Demand(command.requestId, command.user, sizes.sum(), command.maxOutputTokens, prefix)
    }

    /** One boundary after each message but the last, keyed by a hash of every message up to it. */
    private fun prefix(texts: List<String>, sizes: List<Int>): List<PrefixBoundary> {
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0
        return texts.dropLast(1).mapIndexed { i, text ->
            val bytes = text.toByteArray()
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
            offset += sizes[i]
            PrefixBoundary(ByteBuffer.wrap((digest.clone() as MessageDigest).digest()).long, offset)
        }
    }

    private fun engineRequest(command: CompletionCommand) =
        EngineRequest(command.requestId, command.kind, command.engineBody, command.stream, command.clientWantsUsage)

    private fun finish(command: CompletionCommand, demand: Demand, outcome: Outcome, usage: Usage, detail: String?, nanos: Long) {
        metrics.outcome(outcome)
        if (outcome != Outcome.REJECTED) metrics.requestDuration(nanos)
        metrics.actual(usage, demand.inputTokens)
        log.info(
            "request finished",
            kv("request_id", command.requestId), kv("user", command.user), kv("outcome", outcome.label),
            kv("detail", detail), kv("duration_ms", nanos / 1e6), kv("est_input", demand.inputTokens),
            kv("max_output", demand.maxOutputTokens), kv("actual_input", usage.promptTokens),
            kv("actual_output", usage.completionTokens),
        )
    }

    private companion object {
        val log = LoggerFactory.getLogger("requests")
    }
}
