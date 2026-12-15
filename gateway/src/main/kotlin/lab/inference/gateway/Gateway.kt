package lab.inference.gateway

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import lab.inference.gateway.adapter.inbound.http.httpApi
import lab.inference.gateway.adapter.outbound.metrics.MicrometerMetrics
import lab.inference.gateway.adapter.outbound.tokenizer.HeuristicTokenCounter
import lab.inference.gateway.adapter.outbound.tokenizer.HuggingFaceTokenCounter
import lab.inference.gateway.adapter.outbound.vllm.VllmEngine
import lab.inference.gateway.adapter.outbound.vllm.VllmSettings
import lab.inference.gateway.adapter.outbound.vllm.VllmTelemetry
import lab.inference.gateway.application.port.TokenCounter
import lab.inference.gateway.application.service.AdmissionController
import lab.inference.gateway.application.service.CapacityTuner
import lab.inference.gateway.application.service.CompletionService
import lab.inference.gateway.application.service.DemandEstimator
import lab.inference.gateway.application.service.PressureMonitor
import lab.inference.gateway.application.service.QueueSettings
import lab.inference.gateway.application.service.TaskSettings
import lab.inference.gateway.config.GatewayConfig
import lab.inference.gateway.config.Policy
import lab.inference.gateway.config.TokenizerConfig
import lab.inference.gateway.config.settings
import lab.inference.gateway.domain.capacity.AdaptiveBudget
import lab.inference.gateway.domain.capacity.CapacityPolicy
import lab.inference.gateway.domain.capacity.ConcurrencyLimit
import lab.inference.gateway.domain.capacity.PrefixLedger
import lab.inference.gateway.domain.capacity.TokenBudget
import lab.inference.gateway.domain.capacity.Unrestricted
import lab.inference.gateway.domain.quota.TokenQuota
import org.slf4j.LoggerFactory
import java.nio.file.Path

fun main() {
    val config = GatewayConfig.fromEnv()
    embeddedServer(Netty, port = config.port, host = "0.0.0.0") { gatewayModule(config) }.start(wait = true)
}

class Gateway(
    val config: GatewayConfig,
    val metrics: MicrometerMetrics,
    val admission: AdmissionController,
    val completions: CompletionService,
    val pressure: PressureMonitor,
    val adaptive: AdaptiveBudget?,
)

fun upstreamClient(config: GatewayConfig) = HttpClient(CIO) {
    expectSuccess = false
    install(HttpTimeout)
    engine {
        maxConnectionsCount = 16_384
        endpoint.maxConnectionsPerRoute = 16_384
        endpoint.connectTimeout = config.upstream.connectTimeoutMs
        endpoint.keepAliveTime = 30_000
    }
}

fun Application.gatewayModule(
    config: GatewayConfig,
    client: HttpClient = upstreamClient(config),
    metrics: MicrometerMetrics = MicrometerMetrics(),
): Gateway {
    val scope = CoroutineScope(SupervisorJob())
    monitor.subscribe(ApplicationStopping) {
        scope.cancel()
        client.close()
    }

    val adaptive = if (config.admission.policy == Policy.ADAPTIVE) AdaptiveBudget(config.adaptive.settings()) else null
    val tuner = capacityTuner(config, adaptive)
    val policy = capacityPolicy(config, tuner, adaptive)
    val q = config.queue
    val admission = AdmissionController(policy, QueueSettings(q.maxLength, q.maxWaitMs, q.ordering, q.maxBypass),
        config.users.maxConcurrent, metrics, PrefixLedger().takeIf { config.admission.sharePrefixes },
        TaskSettings(config.tasks.idleMs, config.tasks.headroom).takeIf { config.tasks.admitWhole })
    val tokens = tokenCounter(config.tokenizer)
    val u = config.upstream
    val completions = CompletionService(
        admission = admission,
        quota = TokenQuota(config.users.tokensPerMinute),
        engine = VllmEngine(client, VllmSettings(u.baseUrl, u.connectTimeoutMs, u.requestTimeoutMs, u.idleTimeoutMs)),
        demands = DemandEstimator(tokens, config.tokenizer.perMessageOverhead),
        metrics = metrics,
        maxInputTokens = config.limits.maxInputTokens,
    )
    val pressure = PressureMonitor(VllmTelemetry(client, config.pressure.metricsUrl), config.pressure.intervalMs,
        config.pressure.staleAfterMs)

    registerGauges(metrics, admission, completions, pressure)
    if (config.pressure.enabled) {
        pressure.start(scope) { signals ->
            if (tuner.apply(signals, pressure.isStale(), admission.utilisation(), System.nanoTime())) admission.reevaluate()
        }
    }
    if (config.tasks.admitWhole) {
        scope.launch {
            while (isActive) {
                delay(config.tasks.idleMs / 4)
                admission.expireTasks()
            }
        }
    }
    log.info("gateway starting: policy={} ordering={} share_prefixes={} admit_tasks={} tokenizer={} upstream={}",
        policy.name, q.ordering, config.admission.sharePrefixes, config.tasks.admitWhole, tokens.name, u.baseUrl)

    val gateway = Gateway(config, metrics, admission, completions, pressure, adaptive)
    httpApi(gateway)
    return gateway
}

private val log = LoggerFactory.getLogger("gateway")

private fun capacityTuner(config: GatewayConfig, adaptive: AdaptiveBudget?): CapacityTuner {
    val a = config.admission
    val followEngine = a.policy == Policy.KV_BUDGET && a.budgetFromEngine
    return CapacityTuner(a.tokenBudget, a.blockSize.toLong(), a.engineBudgetFraction.takeIf { followEngine }, adaptive)
}

private fun capacityPolicy(config: GatewayConfig, tuner: CapacityTuner, adaptive: AdaptiveBudget?): CapacityPolicy =
    when (config.admission.policy) {
        Policy.UNRESTRICTED -> Unrestricted
        Policy.CONCURRENCY -> ConcurrencyLimit(config.admission.maxConcurrency)
        Policy.TOKEN_BUDGET -> TokenBudget("token_budget", { config.admission.tokenBudget })
        Policy.KV_BUDGET -> TokenBudget("kv_budget", tuner::engineBudget, tuner::blockSize)
        Policy.ADAPTIVE -> TokenBudget("adaptive", { adaptive!!.budget })
    }

private fun tokenCounter(config: TokenizerConfig): TokenCounter {
    if (config.kind != "hf") return HeuristicTokenCounter(config.charsPerToken)
    val path = requireNotNull(config.path) { "TOKENIZER=hf needs TOKENIZER_PATH" }
    return HuggingFaceTokenCounter(Path.of(path))
}

private fun registerGauges(
    metrics: MicrometerMetrics,
    admission: AdmissionController,
    completions: CompletionService,
    pressure: PressureMonitor,
) {
    metrics.gauge("gateway.active.requests") { admission.snapshot().activeRequests }
    metrics.gauge("gateway.estimated.active.tokens") { admission.snapshot().activeReservedTokens }
    metrics.gauge("gateway.shared.prefix.tokens") { admission.snapshot().sharedPrefixTokens ?: -1 }
    metrics.gauge("gateway.saved.prefix.tokens") { admission.snapshot().savedPrefixTokens ?: -1 }
    metrics.gauge("gateway.sessions") { admission.snapshot().tasks ?: -1 }
    metrics.gauge("gateway.session.held.tokens") { admission.snapshot().taskHeldTokens ?: -1 }
    metrics.gauge("gateway.estimated.queued.tokens") { admission.snapshot().queuedTokens }
    metrics.gauge("gateway.queue.depth") { admission.snapshot().queueDepth }
    metrics.gauge("gateway.admission.budget.tokens") { admission.snapshot().budgetTokens ?: -1 }
    metrics.gauge("gateway.open.requests") { completions.openRequests }
    metrics.gauge("gateway.engine.metrics.stale") { if (pressure.isStale()) 1 else 0 }
    metrics.gauge("gateway.engine.kv.usage.observed") { pressure.latest?.kvUsage ?: -1.0 }
}
