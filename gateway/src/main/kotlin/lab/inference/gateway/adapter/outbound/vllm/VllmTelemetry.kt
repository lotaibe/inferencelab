package lab.inference.gateway.adapter.outbound.vllm

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import lab.inference.gateway.application.port.EngineTelemetry
import lab.inference.gateway.domain.EngineSignals

class VllmTelemetry(
    private val client: HttpClient,
    private val metricsUrl: String,
    private val clock: () -> Long = System::nanoTime,
) : EngineTelemetry {

    override suspend fun read(): EngineSignals {
        val response = client.get(metricsUrl)
        check(response.status.isSuccess()) { "metrics returned ${response.status}" }
        return parse(response.bodyAsText(), clock())
    }

    companion object {
        fun parse(text: String, now: Long): EngineSignals {
            val samples = PromText.parse(text)
            fun first(vararg names: String) = names.firstNotNullOfOrNull { PromText.sum(samples, it) }
            val cache = samples.firstOrNull { it.name == "vllm:cache_config_info" }?.labels
            return EngineSignals(
                atNanos = now,
                kvUsage = first("vllm:kv_cache_usage_perc", "vllm:gpu_cache_usage_perc") ?: error("no KV usage metric"),
                running = first("vllm:num_requests_running") ?: 0.0,
                waiting = first("vllm:num_requests_waiting") ?: 0.0,
                preemptionsTotal = first("vllm:num_preemptions_total", "vllm:num_preemptions") ?: 0.0,
                numGpuBlocks = cache?.get("num_gpu_blocks")?.toDoubleOrNull()?.toLong(),
                blockSize = cache?.get("block_size")?.toDoubleOrNull()?.toLong(),
            )
        }
    }
}

object PromText {
    data class Sample(val name: String, val labels: Map<String, String>, val value: Double)

    private val line = Regex("""^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{[^}]*\})?\s+(\S+)""")
    private val label = Regex("""([a-zA-Z_][a-zA-Z0-9_]*)="((?:[^"\\]|\\.)*)"""")

    fun parse(text: String): List<Sample> = text.lineSequence()
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .mapNotNull { l ->
            val m = line.find(l) ?: return@mapNotNull null
            val value = m.groupValues[3].toDoubleOrNull() ?: return@mapNotNull null
            Sample(m.groupValues[1], label.findAll(m.groupValues[2]).associate { it.groupValues[1] to it.groupValues[2] }, value)
        }
        .toList()

    fun sum(samples: List<Sample>, name: String): Double? =
        samples.filter { it.name == name }.takeIf { it.isNotEmpty() }?.sumOf { it.value }
}
