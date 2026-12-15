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
import lab.inference.gateway.application.port.Message
import lab.inference.gateway.application.port.Prompt
import lab.inference.gateway.application.port.ResponseSink
import lab.inference.gateway.application.port.TokenCounter
import lab.inference.gateway.application.service.Admission
import lab.inference.gateway.application.service.AdmissionController
import lab.inference.gateway.application.service.CompletionService
import lab.inference.gateway.application.service.DemandEstimator
import lab.inference.gateway.application.service.QueueSettings
import lab.inference.gateway.application.service.Saga
import lab.inference.gateway.application.service.TaskSettings
import lab.inference.gateway.domain.Demand
import lab.inference.gateway.domain.Outcome
import lab.inference.gateway.domain.Usage
import lab.inference.gateway.domain.capacity.CapacityPolicy
import lab.inference.gateway.domain.capacity.ConcurrencyLimit
import lab.inference.gateway.domain.capacity.PrefixBoundary
import lab.inference.gateway.domain.capacity.PrefixLedger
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
        prefixes: PrefixLedger? = null,
        tasks: TaskSettings? = null,
        clock: () -> Long = System::nanoTime,
    ) = AdmissionController(policy, queue, perUser, metrics, prefixes, tasks, clock)

    private val system = PrefixBoundary(1, 1_500)
    private fun agent(id: Int) = Demand("r$id", "u", 2_000, 200, listOf(system))
    private fun blocks(budget: Long) = TokenBudget("kv", { budget }) { 64 }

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

    @Test fun `a shared prefix is charged once`() = runBlocking {
        val c = controller(blocks(10_000), prefixes = PrefixLedger())
        c.acquire(agent(1))
        c.acquire(agent(2))
        assertEquals(2 * 2_240L - 1_472, c.snapshot().activeReservedTokens)
        assertEquals(1_472L, c.snapshot().sharedPrefixTokens)
    }

    @Test fun `sharing admits what full charging queues`() = runBlocking<Unit> {
        val full = controller(blocks(3_100))
        full.acquire(agent(1))
        val queued = async(start = CoroutineStart.UNDISPATCHED) { full.acquire(agent(2)) }
        assertFalse(queued.isCompleted)
        queued.cancel()

        val shared = controller(blocks(3_100), prefixes = PrefixLedger())
        shared.acquire(agent(1))
        assertIs<Admission.Admitted>(shared.acquire(agent(2)))
    }

    @Test fun `the prefix stays charged until its last holder leaves`() = runBlocking {
        val c = controller(blocks(10_000), prefixes = PrefixLedger())
        val first = assertIs<Admission.Admitted>(c.acquire(agent(1))).lease
        val second = assertIs<Admission.Admitted>(c.acquire(agent(2))).lease
        first.release()
        assertEquals(2_240L, c.snapshot().activeReservedTokens)
        second.release()
        assertEquals(0L, c.snapshot().activeReservedTokens)
        assertEquals(0L, c.snapshot().sharedPrefixTokens)
    }

    private fun turn(id: Int, task: String, input: Int = 2_000) = Demand("r$id", "u", input, 200, task = task)
    private val tasks = TaskSettings(idleMs = 10_000, headroom = 0.2)

    @Test fun `a task's later request is admitted over the budget`() = runBlocking {
        val c = controller(TokenBudget("t", { 5_000 }), tasks = tasks)
        assertIs<Admission.Admitted>(c.acquire(turn(1, "a")))
        assertIs<Admission.Admitted>(c.acquire(turn(2, "a", input = 4_000)))
        assertEquals(6_400, c.snapshot().activeReservedTokens)
        assertEquals(0, c.snapshot().queueDepth)
    }

    @Test fun `a new task must leave the headroom free`() = runBlocking {
        val c = controller(TokenBudget("t", { 5_000 }), QueueSettings(4, 50, Ordering.FIFO, 0), tasks = tasks)
        assertIs<Admission.Admitted>(c.acquire(turn(1, "a")))
        assertEquals(FailureReason.QUEUE_TIMEOUT, assertIs<Admission.Rejected>(c.acquire(turn(2, "b", input = 1_700))).reason)
        assertIs<Admission.Admitted>(c.acquire(demand(3, input = 1_700, output = 200)))
    }

    @Test fun `a task holds its reservation between requests`() = runBlocking {
        val c = controller(TokenBudget("t", { 5_000 }), QueueSettings(4, 50, Ordering.FIFO, 0), tasks = tasks)
        assertIs<Admission.Admitted>(c.acquire(turn(1, "a"))).lease.release()
        assertEquals(2_200, c.snapshot().activeReservedTokens)
        assertEquals(FailureReason.QUEUE_TIMEOUT, assertIs<Admission.Rejected>(c.acquire(turn(2, "b", input = 2_000))).reason)
        assertIs<Admission.Admitted>(c.acquire(turn(3, "a", input = 2_400))).lease.release()
        assertEquals(2_600, c.snapshot().activeReservedTokens)
    }

    @Test fun `an idle task frees its reservation and lets the queue move`() = runBlocking {
        var now = 0L
        val c = controller(TokenBudget("t", { 5_000 }), tasks = tasks) { now }
        assertIs<Admission.Admitted>(c.acquire(turn(1, "a"))).lease.release()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { c.acquire(turn(2, "b", input = 2_000)) }
        assertFalse(waiting.isCompleted)
        now = 10_000_000_001
        c.expireTasks()
        assertIs<Admission.Admitted>(waiting.await()).lease.release()
        assertEquals(1, c.snapshot().tasks)
        now = 30_000_000_000
        c.expireTasks()
        assertEquals(0L, c.snapshot().activeReservedTokens)
        assertEquals(0, c.snapshot().tasks)
    }

    @Test fun `a refused first request opens no task`() = runBlocking {
        val c = controller(TokenBudget("t", { 5_000 }), QueueSettings(0, 0, Ordering.FIFO, 0), tasks = tasks)
        c.acquire(turn(1, "a", input = 3_000))
        assertIs<Admission.Rejected>(c.acquire(turn(2, "b")))
        assertEquals(1, c.snapshot().tasks)
    }

    @Test fun `a task's turns share their prefix while one holds it`() = runBlocking {
        val c = controller(blocks(100_000), prefixes = PrefixLedger(), tasks = tasks)
        val history = listOf(PrefixBoundary(1, 1_984), PrefixBoundary(2, 3_008))
        c.acquire(Demand("r1", "u", 3_008, 200, history.take(1), task = "a")).let { assertIs<Admission.Admitted>(it) }.lease.release()
        c.acquire(Demand("r2", "u", 3_200, 200, history, task = "a")).let { assertIs<Admission.Admitted>(it) }.lease.release()
        // The second turn replaces the first: 3,400 tokens in whole blocks of 64.
        assertEquals(3_008L + 448, c.snapshot().activeReservedTokens)
    }

    @Test fun `no leaked reservations under random workloads`() = runBlocking<Unit> {
        checkAll(40, Arb.list(Arb.int(1..400), 5..60), Arb.long(50L..400L), Arb.int(0..2)) { sizes, budget, ordering ->
            var now = 0L
            val c = controller(
                TokenBudget("t", { budget * 2 }) { 16 },
                QueueSettings(20, 40, Ordering.entries[ordering], 3),
                prefixes = PrefixLedger(),
                tasks = TaskSettings(idleMs = 1, headroom = 0.1),
            ) { now++ }
            var results = 0
            val jobs = sizes.mapIndexed { i, size ->
                launch {
                    try {
                        val prefix = listOf(PrefixBoundary((i % 3).toLong(), size / 4))
                        val admission = c.acquire(Demand("r$i", "u${i % 3}", size / 2, size - size / 2, prefix, "t${i % 5}"))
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
            now += 1_000_000_000
            c.expireTasks()
            val s = c.snapshot()
            assertEquals(sizes.size, results)
            assertEquals(0, s.activeRequests)
            assertEquals(0, s.queueDepth)
            assertEquals(0L, s.activeReservedTokens)
            assertEquals(0L, s.queuedTokens)
            assertEquals(0L, s.sharedPrefixTokens)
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
        val service = CompletionService(admission, quota, engine, DemandEstimator(words, 0), metrics, maxInputTokens = 1_000)
        return Fixture(service, quota, admission)
    }

    private fun command(maxTokens: Int = 100) =
        CompletionCommand("r1", "alice", ApiKind.CHAT, Prompt.Messages(listOf(Message("user", "a b c"))), maxTokens, false, false, "{}")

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

    @Test fun `requests that open with the same messages share a prefix`() = runBlocking {
        val metrics = MicrometerMetrics()
        val admission = AdmissionController(
            TokenBudget("kv", { 100_000 }) { 64 }, QueueSettings(4, 1_000, Ordering.FIFO, 0), 0, metrics, PrefixLedger(),
        )
        val generating = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = FakeEngine { generating.await(); GenerationResult.Completed(Usage()) }
        val service = CompletionService(
            admission, TokenQuota(1_000_000) { 0 }, engine, DemandEstimator(words, 0), metrics, maxInputTokens = 10_000,
        )
        val preamble = List(200) { "w" }.joinToString(" ")
        fun ask(id: String, question: String) = CompletionCommand(
            id, "alice", ApiKind.CHAT, Prompt.Messages(listOf(Message("user", preamble), Message("user", question))), 10, false, false, "{}",
        )
        val a = launch { service.complete(ask("a", "first question"), RecordingSink()) }
        val b = launch { service.complete(ask("b", "second question"), RecordingSink()) }
        delay(50)
        assertEquals(192L, admission.snapshot().sharedPrefixTokens)
        generating.complete(Unit)
        a.join()
        b.join()
        assertEquals(0L, admission.snapshot().sharedPrefixTokens)
    }

    @Test fun `a turn shares the document the previous turn ended with`() = runBlocking {
        val metrics = MicrometerMetrics()
        val admission = AdmissionController(
            TokenBudget("kv", { 100_000 }) { 64 }, QueueSettings(4, 1_000, Ordering.FIFO, 0), 0, metrics, PrefixLedger(),
        )
        val generating = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = FakeEngine { generating.await(); GenerationResult.Completed(Usage()) }
        val service = CompletionService(
            admission, TokenQuota(1_000_000) { 0 }, engine, DemandEstimator(words, 0), metrics, maxInputTokens = 10_000,
        )
        val preamble = List(100) { "p" }.joinToString(" ")
        val document = List(300) { "d" }.joinToString(" ")
        fun ask(id: String, vararg messages: String) = CompletionCommand(
            id, "alice", ApiKind.CHAT, Prompt.Messages(messages.mapIndexed { i, text -> Message(if (i % 2 == 0) "user" else "assistant", text) }), 10, false, false, "{}",
        )
        val first = launch { service.complete(ask("t0", preamble, document), RecordingSink()) }
        val second = launch { service.complete(ask("t1", preamble, document, "an answer", "a follow up"), RecordingSink()) }
        delay(50)
        // 400 tokens of preamble and document are one copy: 6 whole blocks of 64. Each turn adds only
        // its own tail and output, each rounded up to 448 tokens: 2 * (448 - 384).
        assertEquals(384L, admission.snapshot().sharedPrefixTokens)
        assertEquals(512L, admission.snapshot().activeReservedTokens)
        generating.complete(Unit)
        first.join()
        second.join()
        assertEquals(0L, admission.snapshot().sharedPrefixTokens)
    }

    @Test fun `a system message turns sharing off`() {
        val messages = listOf(Message("system", "be brief"), Message("user", "a b c"))
        fun prefix(messages: List<Message>) = DemandEstimator(words, 0)
            .estimate(CompletionCommand("r", "alice", ApiKind.CHAT, Prompt.Messages(messages), 10, false, false, "{}")).prefix
        assertEquals(emptyList(), prefix(messages))
        assertEquals(listOf(3), prefix(messages.drop(1)).map { it.tokens })
    }

    @Test fun `the same text from another role is a different prefix`() {
        fun key(role: String) = DemandEstimator(words, 0).estimate(
            CompletionCommand("r", "alice", ApiKind.CHAT, Prompt.Messages(listOf(Message(role, "a b c"))), 10, false, false, "{}"),
        ).prefix.single().key
        assertTrue(key("user") != key("assistant"))
    }

    @Test fun `quota rejection never reserves capacity`() = runBlocking {
        val f = fixture(FakeEngine { GenerationResult.Completed(Usage()) })
        val sink = RecordingSink()
        assertEquals(Outcome.REJECTED, f.service.complete(command(maxTokens = 5_000), sink))
        assertEquals(FailureReason.USER_QUOTA, sink.failure)
        assertEquals(0, f.admission.snapshot().activeRequests)
    }
}
