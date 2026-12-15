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
import lab.inference.gateway.domain.capacity.PrefixLedger
import lab.inference.gateway.domain.capacity.TaskTable
import lab.inference.gateway.domain.queue.AdmissionQueue
import lab.inference.gateway.domain.queue.Ordering
import java.util.concurrent.atomic.AtomicBoolean

data class QueueSettings(val maxLength: Int, val maxWaitMs: Long, val ordering: Ordering, val maxBypass: Int)

data class TaskSettings(val idleMs: Long, val headroom: Double)

sealed interface Admission {
    val queuedNanos: Long

    data class Admitted(val lease: Lease, override val queuedNanos: Long) : Admission
    data class Rejected(val reason: FailureReason, val retryAfterSeconds: Long, override val queuedNanos: Long) :
        Admission
}

class Lease internal constructor(
    val demand: Demand,
    val cost: Long,
    internal val shared: List<PrefixLedger.Segment>,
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
    val sharedPrefixTokens: Long?,
    val savedPrefixTokens: Long?,
    val tasks: Int?,
    val taskHeldTokens: Long?,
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
 *
 * With a [PrefixLedger], a request is charged its own tokens plus any shared prefix no admitted request
 * holds yet. That depends on who is running, so the charge is worked out when the request is dispatched.
 * The queue still orders by the full cost.
 *
 * With [TaskSettings], a request from a task that already has one admitted skips the queue and the budget
 * check: refusing it would throw away the task's earlier work. When it finishes, the task keeps its
 * reservation until the next request replaces it or the task goes idle. A request that opens a task must
 * fit with the headroom left free.
 */
class AdmissionController(
    private val policy: CapacityPolicy,
    private val queue: QueueSettings,
    private val maxConcurrentPerUser: Int,
    private val metrics: GatewayMetrics,
    private val prefixes: PrefixLedger? = null,
    private val taskSettings: TaskSettings? = null,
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
    private val tasks = taskSettings?.let { TaskTable<Lease>(it.idleMs * 1_000_000) }

    suspend fun acquire(demand: Demand): Admission {
        val arrival = clock()
        metrics.received()
        val waiter = Waiter(demand, policy.cost(demand), arrival)
        synchronized(lock) {
            continueTask(waiter)?.let { return it }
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

    /** Frees what idle tasks hold. */
    fun expireTasks() = synchronized(lock) {
        val held = tasks?.expire(clock()).orEmpty()
        held.forEach(::uncharge)
        if (held.isNotEmpty()) dispatch()
    }

    fun utilisation(): Double = synchronized(lock) {
        policy.budget()?.let { activeCost.toDouble() / it } ?: 0.0
    }

    fun snapshot(): AdmissionSnapshot = synchronized(lock) {
        AdmissionSnapshot(
            policy = policy.name,
            ordering = queue.ordering.name.lowercase(),
            activeRequests = activeCount,
            activeReservedTokens = activeCost,
            sharedPrefixTokens = prefixes?.sharedTokens,
            savedPrefixTokens = prefixes?.savedTokens,
            tasks = tasks?.size,
            taskHeldTokens = tasks?.held()?.sumOf { it.cost },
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
        if (!fits(waiter)) return reject(FailureReason.CAPACITY, waiter.arrivalNanos)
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
                fits = ::fits,
            ) ?: return
            waiting.remove(next)
            next.lease.complete(admit(next))
        }
    }

    private fun continueTask(waiter: Waiter): Admission? {
        val id = waiter.demand.task ?: return null
        if (tasks?.get(id) == null) return null
        if (!eligible(waiter.demand.user)) return reject(FailureReason.USER_CONCURRENCY, waiter.arrivalNanos)
        waiter.lease.complete(admit(waiter))
        metrics.admissionDecision(clock() - waiter.arrivalNanos)
        return Admission.Admitted(waiter.lease.getCompleted(), 0)
    }

    private fun fits(waiter: Waiter): Boolean {
        val budget = policy.budget()
        val opensTask = taskSettings != null && waiter.demand.task != null
        val headroom = if (opensTask && budget != null) (budget * taskSettings!!.headroom).toLong() else 0
        val holding = tasks?.held()?.count() ?: 0
        return policy.fits(activeCount + holding, activeCost + headroom, charge(waiter))
    }

    /** What admitting a request costs right now: its shared segments, its own tokens, and the total charge. */
    private class Plan(val shared: List<PrefixLedger.Segment>, val own: Long, val charge: Long)

    private fun plan(waiter: Waiter): Plan {
        val ledger = prefixes
        val block = policy.blockSize()
        if (ledger == null || block == null) return Plan(emptyList(), waiter.cost, waiter.cost)
        val shared = ledger.segments(waiter.demand.prefix, block)
        val own = waiter.cost - shared.sumOf { it.tokens }
        return Plan(shared, own, own + ledger.unheld(shared))
    }

    private fun charge(waiter: Waiter) = plan(waiter).charge

    private fun admit(waiter: Waiter): Lease {
        val plan = plan(waiter)
        activeCount++
        activeCost += plan.own + (prefixes?.hold(plan.shared) ?: 0)
        activeByUser.merge(waiter.demand.user, 1, Int::plus)
        maxBypassObserved = maxOf(maxBypassObserved, waiter.bypassed)
        waiter.demand.task?.let { id ->
            tasks?.open(id, clock())?.let { task ->
                task.running++
                task.held?.let(::uncharge)
                task.held = null
            }
        }
        metrics.admitted()
        return Lease(waiter.demand, plan.own, plan.shared, clock(), ::release, metrics::doubleRelease)
    }

    private fun uncharge(lease: Lease) {
        activeCost -= lease.cost + (prefixes?.release(lease.shared) ?: 0)
    }

    private fun release(lease: Lease) = synchronized(lock) {
        activeCount--
        val task = lease.demand.task?.let { tasks?.get(it) }
        if (task == null) {
            uncharge(lease)
        } else {
            task.running--
            task.lastSeen = clock()
            task.held?.let(::uncharge)
            task.held = lease
        }
        check(activeCount >= 0 && activeCost >= 0) { "reservation accounting went negative" }
        activeByUser.computeIfPresent(lease.demand.user) { _, n -> (n - 1).takeIf { it > 0 } }
        dispatch()
    }
}
