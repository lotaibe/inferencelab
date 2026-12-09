package lab.inference.gateway.application.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import lab.inference.gateway.application.port.FailureReason
import lab.inference.gateway.application.port.GatewayMetrics
import lab.inference.gateway.domain.Demand
import lab.inference.gateway.domain.capacity.CapacityPolicy
import lab.inference.gateway.domain.queue.AdmissionQueue
import lab.inference.gateway.domain.queue.Ordering
import java.util.concurrent.atomic.AtomicBoolean

data class QueueSettings(val maxLength: Int, val maxWaitMs: Long, val ordering: Ordering, val maxBypass: Int)

sealed interface Admission {
    val queuedNanos: Long

    data class Admitted(val lease: Lease, override val queuedNanos: Long) : Admission
    data class Rejected(val reason: FailureReason, val retryAfterSeconds: Long, override val queuedNanos: Long) :
        Admission
}

class Lease internal constructor(
    val demand: Demand,
    val cost: Long,
    val admittedAt: Long,
    private val onRelease: (Lease) -> Unit,
    private val onDoubleRelease: () -> Unit,
) {
    private val released = AtomicBoolean(false)

    fun release() {
        if (released.compareAndSet(false, true)) onRelease(this) else onDoubleRelease()
    }
}

@Serializable
data class AdmissionSnapshot(
    val policy: String,
    val ordering: String,
    val activeRequests: Int,
    val activeReservedTokens: Long,
    val budgetTokens: Long?,
    val concurrencyLimit: Int?,
    val queueDepth: Int,
    val queuedTokens: Long,
    val queueMaxLength: Int,
    val oldestQueuedMs: Double?,
    val maxBypassObserved: Int,
    val activeUsers: Int,
)

/**
 * Every request goes through the queue so the ordering policy alone decides who runs next.
 * State is guarded by one monitor and critical sections never suspend.
 */
class AdmissionController(
    private val policy: CapacityPolicy,
    private val queue: QueueSettings,
    private val maxConcurrentPerUser: Int,
    private val metrics: GatewayMetrics,
    private val clock: () -> Long = System::nanoTime,
) {
    private inner class Waiter(val demand: Demand, override val cost: Long, override val arrivalNanos: Long) :
        AdmissionQueue.Entry {
        override var bypassed = 0
        val lease = CompletableDeferred<Lease>()
    }

    private val lock = Any()
    private val waiting = AdmissionQueue<Waiter>(queue.ordering, queue.maxBypass)
    private val activeByUser = HashMap<String, Int>()
    private var activeCount = 0
    private var activeCost = 0L
    private var maxBypassObserved = 0

    suspend fun acquire(demand: Demand): Admission {
        val arrival = clock()
        metrics.received()
        val waiter = Waiter(demand, policy.cost(demand), arrival)
        synchronized(lock) {
            if (queue.maxLength == 0) return admitOrReject(waiter)
            if (waiting.size >= queue.maxLength) return reject(FailureReason.QUEUE_FULL, arrival)
            waiting.add(waiter)
            dispatch()
            metrics.admissionDecision(clock() - arrival)
        }
        if (waiter.lease.isCompleted) return admitted(waiter, arrival)
        return try {
            withTimeout(queue.maxWaitMs) { waiter.lease.await() }
            admitted(waiter, arrival)
        } catch (e: TimeoutCancellationException) {
            synchronized(lock) {
                if (waiting.remove(waiter)) return reject(FailureReason.QUEUE_TIMEOUT, arrival)
            }
            admitted(waiter, arrival)
        } catch (e: CancellationException) {
            val removed = synchronized(lock) { waiting.remove(waiter) }
            if (removed) metrics.cancelledWhileQueued()
            else if (waiter.lease.isCompleted) waiter.lease.getCompleted().release()
            throw e
        }
    }

    fun reevaluate() = synchronized(lock) { dispatch() }

    fun utilisation(): Double = synchronized(lock) {
        policy.budget()?.let { activeCost.toDouble() / it } ?: 0.0
    }

    fun snapshot(): AdmissionSnapshot = synchronized(lock) {
        AdmissionSnapshot(
            policy = policy.name,
            ordering = queue.ordering.name.lowercase(),
            activeRequests = activeCount,
            activeReservedTokens = activeCost,
            budgetTokens = policy.budget(),
            concurrencyLimit = policy.concurrencyLimit(),
            queueDepth = waiting.size,
            queuedTokens = waiting.queuedCost,
            queueMaxLength = queue.maxLength,
            oldestQueuedMs = waiting.oldestArrivalNanos()?.let { (clock() - it) / 1e6 },
            maxBypassObserved = maxBypassObserved,
            activeUsers = activeByUser.size,
        )
    }

    private fun admitOrReject(waiter: Waiter): Admission {
        if (!eligible(waiter.demand.user)) return reject(FailureReason.USER_CONCURRENCY, waiter.arrivalNanos)
        if (!policy.fits(activeCount, activeCost, waiter.cost)) return reject(FailureReason.CAPACITY, waiter.arrivalNanos)
        waiter.lease.complete(admit(waiter))
        metrics.admissionDecision(clock() - waiter.arrivalNanos)
        return Admission.Admitted(waiter.lease.getCompleted(), 0)
    }

    private fun admitted(waiter: Waiter, arrival: Long): Admission.Admitted {
        val queued = clock() - arrival
        metrics.queueWait(queued)
        return Admission.Admitted(waiter.lease.getCompleted(), queued)
    }

    private fun reject(reason: FailureReason, arrival: Long): Admission.Rejected {
        metrics.rejected(reason)
        return Admission.Rejected(reason, retryAfterSeconds = 1, clock() - arrival)
    }

    private fun eligible(user: String) = maxConcurrentPerUser <= 0 || (activeByUser[user] ?: 0) < maxConcurrentPerUser

    private fun dispatch() {
        while (true) {
            val next = waiting.next(
                eligible = { eligible(it.demand.user) },
                fits = { policy.fits(activeCount, activeCost, it.cost) },
            ) ?: return
            waiting.remove(next)
            next.lease.complete(admit(next))
        }
    }

    private fun admit(waiter: Waiter): Lease {
        activeCount++
        activeCost += waiter.cost
        activeByUser.merge(waiter.demand.user, 1, Int::plus)
        maxBypassObserved = maxOf(maxBypassObserved, waiter.bypassed)
        metrics.admitted()
        return Lease(waiter.demand, waiter.cost, clock(), ::release, metrics::doubleRelease)
    }

    private fun release(lease: Lease) = synchronized(lock) {
        activeCount--
        activeCost -= lease.cost
        check(activeCount >= 0 && activeCost >= 0) { "reservation accounting went negative" }
        activeByUser.computeIfPresent(lease.demand.user) { _, n -> (n - 1).takeIf { it > 0 } }
        dispatch()
    }
}
