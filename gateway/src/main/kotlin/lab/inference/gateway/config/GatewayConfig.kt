package lab.inference.gateway.config

import kotlinx.serialization.Serializable
import lab.inference.gateway.domain.queue.Ordering

@Serializable
data class GatewayConfig(
    val port: Int = 9000,
    val upstream: UpstreamConfig = UpstreamConfig(),
    val limits: LimitsConfig = LimitsConfig(),
    val admission: AdmissionConfig = AdmissionConfig(),
    val queue: QueueConfig = QueueConfig(),
    val users: UserConfig = UserConfig(),
    val tasks: TaskConfig = TaskConfig(),
    val tokenizer: TokenizerConfig = TokenizerConfig(),
    val pressure: PressureConfig = PressureConfig(),
    val adaptive: AdaptiveConfig = AdaptiveConfig(),
) {
    fun validate(): GatewayConfig {
        require(limits.maxOutputTokens >= 1) { "maxOutputTokens must be >= 1" }
        require(admission.maxConcurrency >= 1) { "maxConcurrency must be >= 1" }
        require(admission.tokenBudget >= 1) { "tokenBudget must be >= 1" }
        require(queue.maxLength >= 0) { "queue maxLength must be >= 0" }
        require(adaptive.minBudget <= adaptive.maxBudget) { "adaptive minBudget > maxBudget" }
        require(adaptive.kvLow < adaptive.kvHigh) { "adaptive kvLow must be < kvHigh" }
        require(tasks.headroom in 0.0..<1.0) { "task headroom must be in [0, 1)" }
        return this
    }

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): GatewayConfig {
            fun s(k: String) = env["GATEWAY_$k"]
            fun i(k: String, d: Int) = s(k)?.toInt() ?: d
            fun l(k: String, d: Long) = s(k)?.toLong() ?: d
            fun f(k: String, d: Double) = s(k)?.toDouble() ?: d
            fun b(k: String, d: Boolean) = s(k)?.toBooleanStrict() ?: d
            val d = GatewayConfig()
            return GatewayConfig(
                port = i("PORT", d.port),
                upstream = UpstreamConfig(
                    baseUrl = s("UPSTREAM_URL") ?: d.upstream.baseUrl,
                    connectTimeoutMs = l("UPSTREAM_CONNECT_TIMEOUT_MS", d.upstream.connectTimeoutMs),
                    requestTimeoutMs = l("UPSTREAM_REQUEST_TIMEOUT_MS", d.upstream.requestTimeoutMs),
                    idleTimeoutMs = l("UPSTREAM_IDLE_TIMEOUT_MS", d.upstream.idleTimeoutMs),
                ),
                limits = LimitsConfig(
                    maxOutputTokens = i("MAX_OUTPUT_TOKENS", d.limits.maxOutputTokens),
                    defaultMaxTokens = i("DEFAULT_MAX_TOKENS", d.limits.defaultMaxTokens),
                    maxInputTokens = i("MAX_INPUT_TOKENS", d.limits.maxInputTokens),
                    maxBodyBytes = l("MAX_BODY_BYTES", d.limits.maxBodyBytes),
                ),
                admission = AdmissionConfig(
                    policy = Policy.parse(s("POLICY") ?: d.admission.policy.name),
                    maxConcurrency = i("MAX_CONCURRENCY", d.admission.maxConcurrency),
                    tokenBudget = l("TOKEN_BUDGET", d.admission.tokenBudget),
                    budgetFromEngine = b("BUDGET_FROM_ENGINE", d.admission.budgetFromEngine),
                    engineBudgetFraction = f("ENGINE_BUDGET_FRACTION", d.admission.engineBudgetFraction),
                    blockSize = i("BLOCK_SIZE", d.admission.blockSize),
                    sharePrefixes = b("SHARE_PREFIXES", d.admission.sharePrefixes),
                ),
                queue = QueueConfig(
                    maxLength = i("QUEUE_MAX_LENGTH", d.queue.maxLength),
                    maxWaitMs = l("QUEUE_MAX_WAIT_MS", d.queue.maxWaitMs),
                    ordering = Ordering.parse(s("QUEUE_ORDERING") ?: d.queue.ordering.name),
                    maxBypass = i("QUEUE_MAX_BYPASS", d.queue.maxBypass),
                ),
                users = UserConfig(
                    header = s("USER_HEADER") ?: d.users.header,
                    maxConcurrent = i("USER_MAX_CONCURRENT", d.users.maxConcurrent),
                    tokensPerMinute = l("USER_TOKENS_PER_MINUTE", d.users.tokensPerMinute),
                ),
                tasks = TaskConfig(
                    header = s("TASK_HEADER") ?: d.tasks.header,
                    admitWhole = b("ADMIT_TASKS", d.tasks.admitWhole),
                    idleMs = l("TASK_IDLE_MS", d.tasks.idleMs),
                    headroom = f("TASK_HEADROOM", d.tasks.headroom),
                ),
                tokenizer = TokenizerConfig(
                    kind = s("TOKENIZER") ?: d.tokenizer.kind,
                    path = s("TOKENIZER_PATH") ?: d.tokenizer.path,
                    charsPerToken = f("TOKENIZER_CHARS_PER_TOKEN", d.tokenizer.charsPerToken),
                    perMessageOverhead = i("TOKENIZER_MESSAGE_OVERHEAD", d.tokenizer.perMessageOverhead),
                ),
                pressure = PressureConfig(
                    metricsUrl = s("ENGINE_METRICS_URL") ?: (s("UPSTREAM_URL") ?: d.upstream.baseUrl) + "/metrics",
                    intervalMs = l("PRESSURE_INTERVAL_MS", d.pressure.intervalMs),
                    staleAfterMs = l("PRESSURE_STALE_AFTER_MS", d.pressure.staleAfterMs),
                    enabled = b("PRESSURE_ENABLED", d.pressure.enabled),
                ),
                adaptive = AdaptiveConfig(
                    minBudget = l("ADAPTIVE_MIN_BUDGET", d.adaptive.minBudget),
                    maxBudget = l("ADAPTIVE_MAX_BUDGET", d.adaptive.maxBudget),
                    initialBudget = l("ADAPTIVE_INITIAL_BUDGET", d.adaptive.initialBudget),
                    kvHigh = f("ADAPTIVE_KV_HIGH", d.adaptive.kvHigh),
                    kvLow = f("ADAPTIVE_KV_LOW", d.adaptive.kvLow),
                    preemptionsPerSecHigh = f("ADAPTIVE_PREEMPT_RATE_HIGH", d.adaptive.preemptionsPerSecHigh),
                    waitingHigh = f("ADAPTIVE_WAITING_HIGH", d.adaptive.waitingHigh),
                    decreaseFactor = f("ADAPTIVE_DECREASE", d.adaptive.decreaseFactor),
                    increaseStep = l("ADAPTIVE_INCREASE_STEP", d.adaptive.increaseStep),
                    ewmaAlpha = f("ADAPTIVE_EWMA_ALPHA", d.adaptive.ewmaAlpha),
                    decreaseCooldownMs = l("ADAPTIVE_DECREASE_COOLDOWN_MS", d.adaptive.decreaseCooldownMs),
                    safeModeBudget = l("ADAPTIVE_SAFE_BUDGET", d.adaptive.safeModeBudget),
                ),
            ).validate()
        }
    }
}

@Serializable
data class UpstreamConfig(
    val baseUrl: String = "http://127.0.0.1:8000",
    val connectTimeoutMs: Long = 2_000,
    val requestTimeoutMs: Long = 600_000,
    val idleTimeoutMs: Long = 120_000,
)

@Serializable
data class LimitsConfig(
    val maxOutputTokens: Int = 4096,
    val defaultMaxTokens: Int = 512,
    val maxInputTokens: Int = 30_000,
    val maxBodyBytes: Long = 4L * 1024 * 1024,
)

@Serializable
enum class Policy {
    UNRESTRICTED,
    CONCURRENCY,
    TOKEN_BUDGET,
    KV_BUDGET,
    ADAPTIVE;

    companion object {
        fun parse(s: String) = valueOf(s.trim().uppercase().replace('-', '_'))
    }
}

@Serializable
data class AdmissionConfig(
    val policy: Policy = Policy.UNRESTRICTED,
    val maxConcurrency: Int = 32,
    val tokenBudget: Long = 60_000,
    val budgetFromEngine: Boolean = true,
    val engineBudgetFraction: Double = 0.95,
    val blockSize: Int = 16,
    val sharePrefixes: Boolean = false,
)

@Serializable
data class QueueConfig(
    val maxLength: Int = 256,
    val maxWaitMs: Long = 30_000,
    val ordering: Ordering = Ordering.FIFO,
    val maxBypass: Int = 16,
)

@Serializable
data class UserConfig(
    val header: String = "X-User-Id",
    val maxConcurrent: Int = 0,
    val tokensPerMinute: Long = 0,
)

/**
 * With [admitWhole], only a task's first request can be queued or refused for capacity. The task keeps its
 * last request's reservation between requests and gives it up after [idleMs] without one. New tasks must
 * leave [headroom] of the budget free for admitted tasks to grow into.
 */
@Serializable
data class TaskConfig(
    val header: String = "X-Task-Id",
    val admitWhole: Boolean = false,
    val idleMs: Long = 10_000,
    val headroom: Double = 0.15,
)

@Serializable
data class TokenizerConfig(
    val kind: String = "heuristic",
    val path: String? = null,
    val charsPerToken: Double = 4.0,
    val perMessageOverhead: Int = 4,
)

@Serializable
data class PressureConfig(
    val metricsUrl: String = "http://127.0.0.1:8000/metrics",
    val intervalMs: Long = 500,
    val staleAfterMs: Long = 3_000,
    val enabled: Boolean = true,
)

@Serializable
data class AdaptiveConfig(
    val minBudget: Long = 8_192,
    val maxBudget: Long = 120_000,
    val initialBudget: Long = 40_000,
    val kvHigh: Double = 0.90,
    val kvLow: Double = 0.70,
    val preemptionsPerSecHigh: Double = 0.2,
    val waitingHigh: Double = 2.0,
    val decreaseFactor: Double = 0.7,
    val increaseStep: Long = 2_048,
    val ewmaAlpha: Double = 0.3,
    val decreaseCooldownMs: Long = 2_000,
    val safeModeBudget: Long = 16_384,
)

fun AdaptiveConfig.settings() = lab.inference.gateway.domain.capacity.AdaptiveBudget.Settings(
    minBudget, maxBudget, initialBudget, kvHigh, kvLow, preemptionsPerSecHigh, waitingHigh,
    decreaseFactor, increaseStep, ewmaAlpha, decreaseCooldownMs, safeModeBudget,
)
