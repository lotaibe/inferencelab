package lab.inference.gateway.application.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import lab.inference.gateway.application.port.EngineTelemetry
import lab.inference.gateway.domain.EngineSignals
import org.slf4j.LoggerFactory

class PressureMonitor(
    private val telemetry: EngineTelemetry,
    private val intervalMs: Long,
    private val staleAfterMs: Long,
    private val clock: () -> Long = System::nanoTime,
) {
    @Volatile
    var latest: EngineSignals? = null
        private set

    private var failures = 0

    fun isStale(now: Long = clock()): Boolean =
        latest?.let { now - it.atNanos > staleAfterMs * 1_000_000 } ?: true

    fun start(scope: CoroutineScope, onUpdate: (EngineSignals?) -> Unit): Job = scope.launch {
        while (isActive) {
            val signals = runCatching { telemetry.read() }
                .onFailure { if (failures++ % 20 == 0) log.warn("engine metrics unavailable: {}", it.toString()) }
                .getOrNull()
            if (signals != null) {
                if (failures > 0) log.info("engine metrics back after {} failed polls", failures)
                failures = 0
                latest = signals
            }
            runCatching { onUpdate(signals) }.onFailure { log.error("pressure update failed", it) }
            delay(intervalMs)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(PressureMonitor::class.java)
    }
}
