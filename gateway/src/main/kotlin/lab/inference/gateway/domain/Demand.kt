package lab.inference.gateway.domain

import lab.inference.gateway.domain.capacity.PrefixBoundary

data class Demand(
    val requestId: String,
    val user: String,
    val inputTokens: Int,
    val maxOutputTokens: Int,
    val prefix: List<PrefixBoundary> = emptyList(),
    val task: String? = null,
) {
    val tokens: Long get() = inputTokens.toLong() + maxOutputTokens
}

data class Usage(val promptTokens: Int? = null, val completionTokens: Int? = null) {
    fun total(estimatedInput: Int): Long = (promptTokens ?: estimatedInput).toLong() + (completionTokens ?: 0)
}

enum class Outcome(val label: String) {
    COMPLETED("completed"),
    INVALID("invalid"),
    REJECTED("rejected"),
    CANCELLED_QUEUED("cancelled_queued"),
    CANCELLED_INFLIGHT("cancelled_inflight"),
    UPSTREAM_ERROR("upstream_error"),
    UPSTREAM_UNAVAILABLE("upstream_unavailable"),
    STREAM_BROKEN("stream_broken"),
    TIMEOUT("timeout"),
    GATEWAY_ERROR("gateway_error"),
}

data class EngineSignals(
    val atNanos: Long,
    val kvUsage: Double,
    val running: Double,
    val waiting: Double,
    val preemptionsTotal: Double,
    val numGpuBlocks: Long?,
    val blockSize: Long?,
) {
    val kvCapacityTokens: Long? get() = if (numGpuBlocks != null && blockSize != null) numGpuBlocks * blockSize else null
}
