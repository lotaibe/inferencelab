package lab.inference.gateway.adapter.outbound.metrics

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import lab.inference.gateway.application.port.FailureReason
import lab.inference.gateway.application.port.GatewayMetrics
import lab.inference.gateway.domain.Outcome
import lab.inference.gateway.domain.Usage
import java.time.Duration
import java.util.concurrent.TimeUnit

class MicrometerMetrics(private val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)) :
    GatewayMetrics {

    private val latency = seconds(0.001, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 4.0, 8.0, 15.0, 30.0, 60.0, 120.0, 300.0)
    private val decision = seconds(1e-6, 5e-6, 1e-5, 5e-5, 1e-4, 5e-4, 1e-3, 5e-3, 1e-2)
    private val tokenBuckets = doubleArrayOf(16.0, 64.0, 128.0, 256.0, 512.0, 1024.0, 2048.0, 4096.0, 8192.0, 16384.0, 32768.0)

    private val received = counter("gateway.requests.received")
    private val admitted = counter("gateway.requests.admitted")
    private val cancelledQueued = Counter.builder("gateway.requests.cancelled").tag("stage", "queued").register(registry)
    private val doubleRelease = counter("gateway.reservation.double.release")
    private val rejected = FailureReason.entries.filter { it.admission }.associateWith {
        Counter.builder("gateway.requests.rejected").tag("reason", it.code).register(registry)
    }
    private val outcomes = Outcome.entries.associateWith {
        Counter.builder("gateway.request.outcomes").tag("outcome", it.label).register(registry)
    }
    private val decisionTimer = timer("gateway.admission.decision", decision)
    private val queueWaitTimer = timer("gateway.queue.wait", latency)
    private val durationTimer = timer("gateway.request.duration", latency)
    private val ttftTimer = timer("gateway.upstream.ttft", latency)
    private val estimatedInput = tokens("gateway.estimated.input.tokens")
    private val estimatedOutput = tokens("gateway.estimated.output.tokens")
    private val actualInput = tokens("gateway.actual.input.tokens")
    private val actualOutput = tokens("gateway.actual.output.tokens")
    private val estimateRatio = DistributionSummary.builder("gateway.input.estimate.error.ratio")
        .serviceLevelObjectives(0.5, 0.8, 0.9, 0.95, 1.0, 1.05, 1.1, 1.25, 1.5, 2.0)
        .register(registry)

    override fun received() = received.increment()
    override fun admitted() = admitted.increment()
    override fun rejected(reason: FailureReason) = rejected.getValue(reason).increment()
    override fun cancelledWhileQueued() = cancelledQueued.increment()
    override fun doubleRelease() = doubleRelease.increment()
    override fun outcome(outcome: Outcome) = outcomes.getValue(outcome).increment()
    override fun admissionDecision(nanos: Long) = decisionTimer.record(nanos, TimeUnit.NANOSECONDS)
    override fun queueWait(nanos: Long) = queueWaitTimer.record(nanos, TimeUnit.NANOSECONDS)
    override fun requestDuration(nanos: Long) = durationTimer.record(nanos, TimeUnit.NANOSECONDS)
    override fun upstreamTtft(nanos: Long) = ttftTimer.record(nanos, TimeUnit.NANOSECONDS)

    override fun estimated(inputTokens: Int, outputTokens: Int) {
        estimatedInput.record(inputTokens.toDouble())
        estimatedOutput.record(outputTokens.toDouble())
    }

    override fun actual(usage: Usage, estimatedInput: Int) {
        usage.promptTokens?.let {
            actualInput.record(it.toDouble())
            if (it > 0) estimateRatio.record(estimatedInput.toDouble() / it)
        }
        usage.completionTokens?.let { actualOutput.record(it.toDouble()) }
    }

    fun gauge(name: String, value: () -> Number) {
        Gauge.builder(name) { value().toDouble() }.register(registry)
    }

    fun scrape(): String = registry.scrape()

    private fun counter(name: String) = Counter.builder(name).register(registry)

    private fun timer(name: String, buckets: Array<Duration>) =
        Timer.builder(name).serviceLevelObjectives(*buckets).register(registry)

    private fun tokens(name: String) = DistributionSummary.builder(name).serviceLevelObjectives(*tokenBuckets).register(registry)

    private fun seconds(vararg values: Double) = values.map { Duration.ofNanos((it * 1e9).toLong()) }.toTypedArray()
}
