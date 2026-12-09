package lab.inference.gateway.domain.capacity

import lab.inference.gateway.domain.EngineSignals

class AdaptiveBudget(private val settings: Settings) {

    data class Settings(
        val minBudget: Long,
        val maxBudget: Long,
        val initialBudget: Long,
        val kvHigh: Double,
        val kvLow: Double,
        val preemptionsPerSecHigh: Double,
        val waitingHigh: Double,
        val decreaseFactor: Double,
        val increaseStep: Long,
        val ewmaAlpha: Double,
        val decreaseCooldownMs: Long,
        val safeModeBudget: Long,
    )

    data class State(
        val budget: Long,
        val kvEwma: Double?,
        val waitingEwma: Double?,
        val preemptionRate: Double?,
        val safeMode: Boolean,
        val lastAction: String,
        val decreases: Long,
        val increases: Long,
    )

    @Volatile
    var budget: Long = settings.initialBudget.coerceIn(settings.minBudget, settings.maxBudget)
        private set

    private var kvEwma: Double? = null
    private var waitingEwma: Double? = null
    private var preemptionRate: Double? = null
    private var previous: EngineSignals? = null
    private var lastDecreaseAt = Long.MIN_VALUE / 2
    private var safeMode = false
    private var lastAction = "init"
    private var decreases = 0L
    private var increases = 0L

    @Synchronized
    fun update(signals: EngineSignals?, stale: Boolean, utilisation: Double, now: Long): Long {
        if (stale) {
            safeMode = true
            budget = minOf(budget, settings.safeModeBudget).coerceAtLeast(settings.minBudget)
            lastAction = "safe_mode"
            return budget
        }
        if (signals == null) return budget
        safeMode = false
        smooth(signals)

        val kv = kvEwma!!
        val preemptions = preemptionRate ?: 0.0
        val waiting = waitingEwma ?: 0.0
        val pressured = kv > settings.kvHigh || preemptions > settings.preemptionsPerSecHigh || waiting > settings.waitingHigh
        val healthy = kv < settings.kvLow && preemptions == 0.0 && waiting < 0.5
        val cooledDown = now - lastDecreaseAt >= settings.decreaseCooldownMs * 1_000_000

        when {
            pressured && cooledDown -> {
                budget = (budget * settings.decreaseFactor).toLong().coerceAtLeast(settings.minBudget)
                lastDecreaseAt = now
                lastAction = "decrease"
                decreases++
            }
            pressured -> lastAction = "hold_cooldown"
            // Only grow when the budget is what limits admission; an idle system proves nothing.
            healthy && utilisation >= 0.8 -> {
                budget = (budget + settings.increaseStep).coerceAtMost(settings.maxBudget)
                lastAction = "increase"
                increases++
            }
            else -> lastAction = "hold"
        }
        return budget
    }

    private fun smooth(signals: EngineSignals) {
        val a = settings.ewmaAlpha
        kvEwma = kvEwma?.let { a * signals.kvUsage + (1 - a) * it } ?: signals.kvUsage
        waitingEwma = waitingEwma?.let { a * signals.waiting + (1 - a) * it } ?: signals.waiting
        previous?.let { prev ->
            val seconds = (signals.atNanos - prev.atNanos) / 1e9
            if (seconds > 0) {
                val rate = maxOf(0.0, signals.preemptionsTotal - prev.preemptionsTotal) / seconds
                preemptionRate = preemptionRate?.let { a * rate + (1 - a) * it } ?: rate
            }
        }
        previous = signals
    }

    @Synchronized
    fun state() = State(budget, kvEwma, waitingEwma, preemptionRate, safeMode, lastAction, decreases, increases)
}
