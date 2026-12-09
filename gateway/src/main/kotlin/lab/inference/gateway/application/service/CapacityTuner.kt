package lab.inference.gateway.application.service

import lab.inference.gateway.domain.EngineSignals
import lab.inference.gateway.domain.capacity.AdaptiveBudget
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

class CapacityTuner(
    initialBudget: Long,
    initialBlockSize: Long,
    private val engineFraction: Double?,
    private val adaptive: AdaptiveBudget?,
) {
    private val engineBudget = AtomicLong(initialBudget)
    private val blockSize = AtomicLong(initialBlockSize)

    fun engineBudget(): Long = engineBudget.get()

    fun blockSize(): Long = blockSize.get()

    /** Returns true when the budget moved, so queued requests need another look. */
    fun apply(signals: EngineSignals?, stale: Boolean, utilisation: Double, now: Long): Boolean {
        signals?.blockSize?.let(blockSize::set)
        return listOf(followEngine(signals), adapt(signals, stale, utilisation, now)).any { it }
    }

    private fun followEngine(signals: EngineSignals?): Boolean {
        val capacity = signals?.kvCapacityTokens ?: return false
        val fraction = engineFraction ?: return false
        val budget = (capacity * fraction).toLong()
        if (engineBudget.getAndSet(budget) == budget) return false
        log.info("kv_budget set from engine: {} tokens", budget)
        return true
    }

    private fun adapt(signals: EngineSignals?, stale: Boolean, utilisation: Double, now: Long): Boolean {
        val budget = adaptive ?: return false
        val before = budget.budget
        return budget.update(signals, stale, utilisation, now) != before
    }

    private companion object {
        val log = LoggerFactory.getLogger(CapacityTuner::class.java)
    }
}
