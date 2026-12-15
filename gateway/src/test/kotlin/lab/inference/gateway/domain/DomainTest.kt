package lab.inference.gateway.domain

import lab.inference.gateway.domain.capacity.AdaptiveBudget
import lab.inference.gateway.domain.capacity.PrefixBoundary
import lab.inference.gateway.domain.capacity.PrefixLedger
import lab.inference.gateway.domain.capacity.TaskTable
import lab.inference.gateway.domain.capacity.TokenBudget
import lab.inference.gateway.domain.queue.AdmissionQueue
import lab.inference.gateway.domain.queue.Ordering
import lab.inference.gateway.domain.quota.TokenQuota
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdmissionQueueTest {
    private class E(override val cost: Long, override val arrivalNanos: Long) : AdmissionQueue.Entry {
        override var bypassed = 0
    }

    private fun queue(ordering: Ordering, maxBypass: Int = 2, vararg costs: Long): Pair<AdmissionQueue<E>, List<E>> {
        val q = AdmissionQueue<E>(ordering, maxBypass)
        val entries = costs.mapIndexed { i, c -> E(c, i.toLong()).also(q::add) }
        return q to entries
    }

    @Test fun `fifo blocks behind a head that does not fit`() {
        val (q, _) = queue(Ordering.FIFO, costs = longArrayOf(100, 10))
        assertNull(q.next({ true }, { it.cost <= 50 }))
    }

    @Test fun `sjf picks the smallest`() {
        val (q, _) = queue(Ordering.SJF, costs = longArrayOf(100, 10, 30))
        assertEquals(10, q.next({ true }, { true })!!.cost)
    }

    @Test fun `backfill passes a blocked head at most maxBypass times`() {
        val (q, _) = queue(Ordering.BACKFILL, 2, 100, 10, 10, 10)
        val fits = { e: E -> e.cost <= 50 }
        repeat(2) { q.remove(q.next({ true }, fits)!!) }
        assertNull(q.next({ true }, fits))
        assertEquals(100, q.next({ true }, { true })!!.cost)
    }

    @Test fun `ineligible entries do not block others`() {
        val (q, _) = queue(Ordering.FIFO, costs = longArrayOf(10, 20))
        assertEquals(20, q.next({ it.cost != 10L }, { true })!!.cost)
    }

    @Test fun `queued cost tracks adds and removes`() {
        val (q, entries) = queue(Ordering.FIFO, costs = longArrayOf(10, 20, 30))
        q.remove(entries[1])
        assertEquals(40, q.queuedCost)
    }
}

class CapacityTest {
    @Test fun `kv budget rounds reservations up to whole blocks`() {
        val policy = TokenBudget("kv", { 1000 }) { 16 }
        assertEquals(32, policy.cost(Demand("r", "u", 10, 7)))
        assertEquals(64, TokenBudget("kv", { 1000 }) { 64 }.cost(Demand("r", "u", 10, 7)))
    }

    @Test fun `idle gateway admits a request larger than the budget`() {
        assertTrue(TokenBudget("t", { 100 }).fits(activeCount = 0, activeCost = 0, cost = 1000))
    }
}

class TokenQuotaTest {
    @Test fun `charges until empty and refunds unused tokens`() {
        val quota = TokenQuota(1_000) { 0 }
        assertNull(quota.charge("alice", 900))
        assertTrue(quota.charge("alice", 900)!! > 0)
        assertNull(quota.charge("bob", 900))
        quota.refund("alice", 750)
        assertNull(quota.charge("alice", 800))
    }

    @Test fun `refills over time`() {
        var now = 0L
        val quota = TokenQuota(600) { now }
        assertNull(quota.charge("u", 600))
        now = 30_000_000_000
        assertNull(quota.charge("u", 300))
    }
}

class AdaptiveBudgetTest {
    private val settings = AdaptiveBudget.Settings(
        minBudget = 1_000, maxBudget = 10_000, initialBudget = 5_000, kvHigh = 0.9, kvLow = 0.7,
        preemptionsPerSecHigh = 0.5, waitingHigh = 2.0, decreaseFactor = 0.5, increaseStep = 1_000,
        ewmaAlpha = 1.0, decreaseCooldownMs = 1_000, safeModeBudget = 2_000,
    )
    private val s = 1_000_000_000L

    private fun signals(t: Long, kv: Double, preemptions: Double = 0.0) =
        EngineSignals(t, kv, 1.0, 0.0, preemptions, null, null)

    @Test fun `decreases under kv pressure with a cooldown`() {
        val a = AdaptiveBudget(settings)
        assertEquals(2_500, a.update(signals(0, 0.95), false, 1.0, 0))
        assertEquals(2_500, a.update(signals(s / 2, 0.95), false, 1.0, s / 2))
        assertEquals(1_250, a.update(signals(2 * s, 0.95), false, 1.0, 2 * s))
        assertEquals(1_000, a.update(signals(4 * s, 0.95), false, 1.0, 4 * s))
    }

    @Test fun `holds inside the hysteresis band`() {
        assertEquals(5_000, AdaptiveBudget(settings).update(signals(0, 0.8), false, 1.0, 0))
    }

    @Test fun `grows only when healthy and the budget is binding`() {
        val a = AdaptiveBudget(settings)
        assertEquals(5_000, a.update(signals(0, 0.3), false, 0.2, 0))
        assertEquals(6_000, a.update(signals(s, 0.3), false, 0.95, s))
    }

    @Test fun `preemption rate triggers a decrease`() {
        val a = AdaptiveBudget(settings)
        a.update(signals(0, 0.5), false, 0.0, 0)
        assertEquals(2_500, a.update(signals(s, 0.5, preemptions = 3.0), false, 1.0, s))
    }

    @Test fun `stale metrics clamp to the safe budget`() {
        val a = AdaptiveBudget(settings)
        assertEquals(2_000, a.update(null, true, 1.0, 0))
        assertTrue(a.state().safeMode)
        assertEquals(2_000, a.update(null, true, 1.0, s))
    }
}

class TaskTableTest {
    private val table = TaskTable<String>(idleNanos = 100)

    @Test fun `an idle task expires and gives back what it held`() {
        table.open("a", now = 0).held = "lease"
        assertEquals(emptyList(), table.expire(now = 100))
        assertEquals(listOf("lease"), table.expire(now = 101))
        assertNull(table["a"])
    }

    @Test fun `a task with a request running never expires`() {
        table.open("a", now = 0).running = 1
        assertEquals(emptyList(), table.expire(now = 1_000))
        assertEquals(1, table.size)
    }
}

class PrefixLedgerTest {
    private val ledger = PrefixLedger()
    private val system = PrefixBoundary(1, 1_500)
    private val withDoc = PrefixBoundary(2, 4_000)

    @Test fun `segments cover whole blocks between boundaries`() {
        val segments = ledger.segments(listOf(system, withDoc), 64)
        assertEquals(listOf(PrefixLedger.Segment(1, 1_472), PrefixLedger.Segment(2, 2_496)), segments)
    }

    @Test fun `a boundary inside the first block shares nothing`() {
        assertEquals(emptyList(), ledger.segments(listOf(PrefixBoundary(1, 40)), 64))
    }

    @Test fun `a held prefix is charged once`() {
        val a = ledger.segments(listOf(system, withDoc), 64)
        val b = ledger.segments(listOf(system, PrefixBoundary(3, 3_000)), 64)
        assertEquals(3_968, ledger.hold(a))
        assertEquals(b.last().tokens, ledger.unheld(b))
        assertEquals(b.last().tokens, ledger.hold(b))
        assertEquals(3_968 + b.last().tokens, ledger.heldTokens)
        assertEquals(1_472, ledger.savedTokens)
        assertEquals(1_472, ledger.sharedTokens)
    }

    @Test fun `a prefix with one holder is not shared`() {
        ledger.hold(ledger.segments(listOf(system, withDoc), 64))
        assertEquals(3_968, ledger.heldTokens)
        assertEquals(0, ledger.sharedTokens)
    }

    @Test fun `a prefix is freed when its last holder leaves`() {
        val a = ledger.segments(listOf(system), 64)
        ledger.hold(a)
        ledger.hold(a)
        assertEquals(1_472, ledger.savedTokens)
        assertEquals(0, ledger.release(a))
        assertEquals(0, ledger.savedTokens)
        assertEquals(1_472, ledger.release(a))
        assertEquals(0, ledger.heldTokens)
        assertEquals(0, ledger.savedTokens)
    }

    @Test fun `releasing an unheld prefix fails`() {
        assertFailsWith<IllegalStateException> { ledger.release(ledger.segments(listOf(system), 64)) }
    }
}
