package lab.inference.gateway.application

import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import lab.inference.gateway.adapter.outbound.metrics.MicrometerMetrics
import lab.inference.gateway.application.port.ApiKind
import lab.inference.gateway.application.port.CompletionCommand
import lab.inference.gateway.application.port.EngineRequest
import lab.inference.gateway.application.port.EventWriter
import lab.inference.gateway.application.port.FailureReason
import lab.inference.gateway.application.port.GenerationProgress
import lab.inference.gateway.application.port.GenerationResult
import lab.inference.gateway.application.port.InferenceEngine
import lab.inference.gateway.application.port.Prompt
import lab.inference.gateway.application.port.ResponseSink
import lab.inference.gateway.application.port.TokenCounter
import lab.inference.gateway.application.service.Admission
import lab.inference.gateway.application.service.AdmissionController
import lab.inference.gateway.application.service.CompletionService
import lab.inference.gateway.application.service.QueueSettings
import lab.inference.gateway.application.service.Saga
import lab.inference.gateway.domain.Demand
import lab.inference.gateway.domain.Outcome
import lab.inference.gateway.domain.Usage
import lab.inference.gateway.domain.capacity.CapacityPolicy
import lab.inference.gateway.domain.capacity.ConcurrencyLimit
import lab.inference.gateway.domain.capacity.TokenBudget
import lab.inference.gateway.domain.queue.Ordering
import lab.inference.gateway.domain.quota.TokenQuota
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun demand(id: Int, input: Int = 10, output: Int = 10, user: String = "u") = Demand("r$id", user, input, output)

class AdmissionControllerTest {
    private val metrics = MicrometerMetrics()

    private fun controller(
        policy: CapacityPolicy,
        queue: QueueSettings = QueueSettings(16, 2_000, Ordering.FIFO, 16),
        perUser: Int = 0,
    ) = AdmissionController(policy, queue, perUser, metrics)

    @Test fun `concurrency limit queues then admits on release`() = runBlocking {
        val c = controller(ConcurrencyLimit(1))
        val first = assertIs<Admission.Admitted>(c.acquire(demand(1)))
        val second = async { c.acquire(demand(2)) }
        delay(50)
        assertEquals(1, c.snapshot().queueDepth)
        first.lease.release()
        val admitted = assertIs<Admission.Admitted>(second.await())
        assertTrue(admitted.queuedNanos > 0)
        admitted.lease.release()
        assertEquals(0, c.snapshot().activeRequests)
    }

    @Test fun `no queue rejects immediately`() = runBlocking {
        val c = controller(ConcurrencyLimit(1), QueueSettings(0, 0, Ordering.FIFO, 0))
        c.acquire(demand(1))
        assertEquals(FailureReason.CAPACITY, assertIs<Admission.Rejected>(c.acquire(demand(2))).reason)
    }

    @Test fun `full queue rejects`() = runBlocking {
        val c = controller(ConcurrencyLimit(1), QueueSettings(1, 5_000, Ordering.FIFO, 0))
        c.acquire(demand(1))
        val queued = launch { c.acquire(demand(2)) }
        delay(20)
        assertEquals(FailureReason.QUEUE_FULL, assertIs<Admission.Rejected>(c.acquire(demand(3))).reason)
        queued.cancel()
    }

    @Test fun `queue timeout rejects and frees the slot`() = runBlocking {
        val c = controller(ConcurrencyLimit(1), QueueSettings(4, 50, Ordering.FIFO, 0))
        c.acquire(demand(1))
        assertEquals(FailureReason.QUEUE_TIMEOUT, assertIs<Admission.Rejected>(c.acquire(demand(2))).reason)
        assertEquals(0, c.snapshot().queueDepth)
    }

    @Test fun `cancellation while queued leaves no trace`() = runBlocking {
        val c = controller(ConcurrencyLimit(1))
        val first = assertIs<Admission.Admitted>(c.acquire(demand(1)))
        val job = launch { c.acquire(demand(2)) }
        delay(20)
        job.cancel()
        job.join()
        first.lease.release()
        val s = c.snapshot()
        assertEquals(0, s.queueDepth)
        assertEquals(0, s.activeRequests)
        assertEquals(0L, s.activeReservedTokens)
    }

    @Test fun `token budget admits while the sum fits`() = runBlocking {
        val c = controller(TokenBudget("t", { 100 }))
        val first = assertIs<Admission.Admitted>(c.acquire(demand(1, 30, 30)))
        val second = async(start = CoroutineStart.UNDISPATCHED) { c.acquire(demand(2, 30, 30)) }
        assertFalse(second.isCompleted)
        assertEquals(60, c.snapshot().activeReservedTokens)
        first.lease.release()
        assertIs<Admission.Admitted>(second.await()).lease.release()
    }

    @Test fun `second release is counted and ignored`() = runBlocking {
        val c = controller(ConcurrencyLimit(2))
        val lease = assertIs<Admission.Admitted>(c.acquire(demand(1))).lease
        lease.release()
        lease.release()
        assertEquals(0, c.snapshot().activeRequests)
        assertTrue(metrics.scrape().contains("gateway_reservation_double_release_total 1.0"))
    }

    @Test fun `per-user cap does not block other users`() = runBlocking {
        val c = controller(ConcurrencyLimit(10), perUser = 1)
        val alice = assertIs<Admission.Admitted>(c.acquire(demand(1, user = "alice")))
        val aliceAgain = async(start = CoroutineStart.UNDISPATCHED) { c.acquire(demand(2, user = "alice")) }
        val bob = assertIs<Admission.Admitted>(c.acquire(demand(3, user = "bob")))
        assertFalse(aliceAgain.isCompleted)
        alice.lease.release()
        assertIs<Admission.Admitted>(aliceAgain.await()).lease.release()
        bob.lease.release()
    }

    @Test fun `no leaked reservations under random workloads`() = runBlocking<Unit> {
        checkAll(40, Arb.list(Arb.int(1..400), 5..60), Arb.long(50L..400L), Arb.int(0..2)) { sizes, budget, ordering ->
            val c = controller(TokenBudget("t", { budget * 2 }), QueueSettings(20, 40, Ordering.entries[ordering], 3))
            var results = 0
            val jobs = sizes.mapIndexed { i, size ->
                launch {
                    try {
                        val admission = c.acquire(demand(i, size / 2, size - size / 2, "u${i % 3}"))
                        if (admission is Admission.Admitted) {
                            try {
                                delay((i % 4).toLong() * 3)
                            } finally {
                                admission.lease.release()
                            }
                        }
                        results++
                    } catch (e: CancellationException) {
                        results++
                        throw e
                    }
                }
            }
            jobs.filterIndexed { i, _ -> i % 7 == 3 }.forEach { yield(); it.cancel() }
            withTimeout(10_000) { jobs.forEach { it.join() } }
            val s = c.snapshot()
            assertEquals(sizes.size, results)
            assertEquals(0, s.activeRequests)
            assertEquals(0, s.queueDepth)
            assertEquals(0L, s.activeReservedTokens)
            assertEquals(0L, s.queuedTokens)
        }
    }
}

class SagaTest {
    @Test fun `rolls back completed steps in reverse order`() {
        val log = mutableListOf<String>()
        val saga = Saga()
        saga.step("a") { log += "a" }
        saga.step("b") { error("boom") }
        saga.step("c") { log += "c" }
        saga.rollback()
        assertEquals(listOf("c", "a"), log)
    }

    @Test fun `commit drops compensations`() {
        var ran = false
        val saga = Saga()
        saga.step("a") { ran = true }
        saga.commit()
        saga.rollback()
        assertFalse(ran)
    }
}

class CompletionServiceTest {
    private class RecordingSink : ResponseSink {
        var failure: FailureReason? = null
        override val committed get() = failure != null
        override fun header(name: String, value: String) = Unit
        override suspend fun fail(reason: FailureReason, retryAfterSeconds: Long?) {
            failure = reason
        }
        override suspend fun passthrough(status: Int, body: String) = Unit
        override suspend fun complete(body: String) = Unit
        override suspend fun stream(block: suspend (EventWriter) -> Unit) = block { _, _ -> }
    }

    private class FakeEngine(val behaviour: suspend (GenerationProgress) -> GenerationResult) : InferenceEngine {
        override suspend fun generate(request: EngineRequest, sink: ResponseSink, progress: GenerationProgress) =
            behaviour(progress)
    }

    private val words = object : TokenCounter {
        override val name = "words"
        override fun count(text: String) = text.split(' ').size
    }

    private class Fixture(val service: CompletionService, val quota: TokenQuota, val admission: AdmissionController)

    private fun fixture(engine: InferenceEngine): Fixture {
        val metrics = MicrometerMetrics()
        val quota = TokenQuota(1_000) { 0 }
        val admission = AdmissionController(ConcurrencyLimit(4), QueueSettings(4, 1_000, Ordering.FIFO, 0), 0, metrics)
        val service = CompletionService(admission, quota, engine, words, metrics, perMessageOverhead = 0, maxInputTokens = 1_000)
        return Fixture(service, quota, admission)
    }

    private fun command(maxTokens: Int = 100) =
        CompletionCommand("r1", "alice", ApiKind.CHAT, Prompt.Messages(listOf("a b c")), maxTokens, false, false, "{}")

    @Test fun `completed request refunds unused quota and releases capacity`() = runBlocking {
        val f = fixture(FakeEngine { GenerationResult.Completed(Usage(3, 10)) })
        assertEquals(Outcome.COMPLETED, f.service.complete(command(), RecordingSink()))
        assertEquals(0, f.admission.snapshot().activeRequests)
        assertNull(f.quota.charge("alice", 987))
    }

    @Test fun `engine crash rolls back quota and reservation`() = runBlocking {
        val f = fixture(FakeEngine { error("adapter bug") })
        assertFailsWith<IllegalStateException> { f.service.complete(command(), RecordingSink()) }
        assertEquals(0, f.admission.snapshot().activeRequests)
        assertNull(f.quota.charge("alice", 1_000))
        assertEquals(0, f.service.openRequests)
    }

    @Test fun `cancellation mid generation charges only what was produced`() = runBlocking {
        val f = fixture(FakeEngine { progress ->
            progress.chunks = 7
            throw CancellationException("client gone")
        })
        assertFailsWith<CancellationException> { f.service.complete(command(), RecordingSink()) }
        assertEquals(0, f.admission.snapshot().activeRequests)
        assertNull(f.quota.charge("alice", 990))
        assertTrue(f.quota.charge("alice", 1) != null)
    }

    @Test fun `quota rejection never reserves capacity`() = runBlocking {
        val f = fixture(FakeEngine { GenerationResult.Completed(Usage()) })
        val sink = RecordingSink()
        assertEquals(Outcome.REJECTED, f.service.complete(command(maxTokens = 5_000), sink))
        assertEquals(FailureReason.USER_QUOTA, sink.failure)
        assertEquals(0, f.admission.snapshot().activeRequests)
    }
}
