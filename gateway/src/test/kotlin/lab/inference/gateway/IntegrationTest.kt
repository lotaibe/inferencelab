package lab.inference.gateway

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lab.inference.gateway.config.AdaptiveConfig
import lab.inference.gateway.config.AdmissionConfig
import lab.inference.gateway.config.GatewayConfig
import lab.inference.gateway.config.Policy
import lab.inference.gateway.config.PressureConfig
import lab.inference.gateway.config.QueueConfig
import lab.inference.gateway.config.UpstreamConfig
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IntegrationTest {
    private val python = System.getProperty("mock.python")
    private val repo = File(System.getProperty("repo.root"))
    private val procs = mutableListOf<Process>()
    private val servers = mutableListOf<EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>>()
    private val http = HttpClient(CIO) { install(HttpTimeout); expectSuccess = false }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun startMock(vararg args: String): String {
        val port = freePort()
        val p = ProcessBuilder(python, "-m", "mockengine.server", "--port", "$port", *args)
            .directory(repo).redirectErrorStream(true).redirectOutput(File.createTempFile("mock", ".log")).start()
        procs += p
        val url = "http://127.0.0.1:$port"
        runBlocking {
            withTimeout(20_000) {
                while (runCatching { http.get("$url/health").status.value }.getOrNull() != 200) delay(100)
            }
        }
        return url
    }

    private fun startGateway(cfg: GatewayConfig): Pair<String, Gateway> {
        var gw: Gateway? = null
        val port = freePort()
        val server = embeddedServer(Netty, port = port, host = "127.0.0.1") { gw = gatewayModule(cfg.copy(port = port)) }
        server.start(wait = false)
        servers += server
        return "http://127.0.0.1:$port" to gw!!
    }

    private fun cfg(upstream: String, policy: Policy = Policy.TOKEN_BUDGET, budget: Long = 100_000,
                    queue: QueueConfig = QueueConfig(), upstreamCfg: UpstreamConfig = UpstreamConfig(),
                    adaptive: AdaptiveConfig = AdaptiveConfig()) = GatewayConfig(
        upstream = upstreamCfg.copy(baseUrl = upstream),
        admission = AdmissionConfig(policy = policy, tokenBudget = budget, maxConcurrency = 4),
        queue = queue,
        pressure = PressureConfig(metricsUrl = "$upstream/metrics", intervalMs = 100, staleAfterMs = 500),
        adaptive = adaptive,
    ).validate()

    @AfterTest fun tearDown() {
        servers.forEach { it.stop(100, 1000) }
        procs.forEach { it.destroy(); it.waitFor(5, TimeUnit.SECONDS) }
        http.close()
    }

    private fun body(maxTokens: Int, stream: Boolean = true, words: Int = 20) =
        """{"model":"m","messages":[{"role":"user","content":"${"word ".repeat(words)}"}],"max_tokens":$maxTokens,"ignore_eos":true,"stream":$stream}"""

    private suspend fun chat(gw: String, b: String, user: String = "u") = http.post("$gw/v1/chat/completions") {
        contentType(ContentType.Application.Json); header("X-User-Id", user); setBody(b)
        timeout { requestTimeoutMillis = 30_000 }
    }

    private suspend fun fault(mock: String, json: String) = http.post("$mock/admin/faults") {
        contentType(ContentType.Application.Json); setBody(json)
    }

    private suspend fun assertClean(g: Gateway) {
        withTimeout(5_000) {
            while (g.admission.snapshot().activeRequests > 0 || g.completions.openRequests > 0) delay(20)
        }
        val s = g.admission.snapshot()
        assertEquals(0, s.activeRequests, "leaked active requests")
        assertEquals(0, s.activeReservedTokens, "leaked reservation")
        assertEquals(0, s.queueDepth, "leaked queue entries")
        assertEquals(0, g.completions.openRequests, "open requests")
        assertTrue(g.metrics.scrape().contains("gateway_reservation_double_release_total 0.0"))
    }

    @Test fun `streams incrementally and reconciles usage`() = runBlocking {
        val mock = startMock("--time-scale", "0.2")
        val (gw, g) = startGateway(cfg(mock))
        val times = mutableListOf<Long>()
        http.preparePost("$gw/v1/chat/completions") {
            contentType(ContentType.Application.Json); setBody(body(40))
        }.execute { r ->
            assertEquals(200, r.status.value)
            val ch = r.bodyAsChannel()
            while (true) {
                val line = ch.readUTF8Line() ?: break
                if (line.contains("\"content\":\" w")) times += System.nanoTime()
            }
        }
        assertEquals(40, times.size)
        assertTrue((times.last() - times.first()) / 1e6 > 100, "stream was buffered")
        val m = g.metrics.scrape()
        assertTrue(m.contains("gateway_actual_output_tokens_sum 40.0"), m.lines().filter { "actual_output" in it }.toString())
        assertClean(g)
    }

    @Test fun `upstream errors are preserved`() = runBlocking {
        val mock = startMock("--max-model-len", "64")
        val (gw, g) = startGateway(cfg(mock))
        val r = chat(gw, body(500, stream = false))
        assertEquals(400, r.status.value)
        assertTrue(r.bodyAsText().contains("maximum context length"))
        fault(mock, """{"engine_dead": true}""")
        assertEquals(500, chat(gw, body(5, stream = false)).status.value)
        assertClean(g)
    }

    @Test fun `engine unavailable gives a controlled 503`() = runBlocking {
        val dead = "http://127.0.0.1:${freePort()}"
        val (gw, g) = startGateway(cfg(dead))
        val r = chat(gw, body(5))
        assertEquals(503, r.status.value)
        assertTrue(r.bodyAsText().contains("upstream_unavailable"))
        assertClean(g)
    }

    @Test fun `broken upstream stream releases the reservation`() = runBlocking {
        val mock = startMock("--time-scale", "0.1")
        val (gw, g) = startGateway(cfg(mock))
        fault(mock, """{"drop_after_tokens": 5}""")
        runCatching { chat(gw, body(50)).bodyAsText() }
        assertClean(g)
        assertTrue(g.metrics.scrape().contains("""gateway_request_outcomes_total{outcome="stream_broken"} 1.0"""))
    }

    @Test fun `idle upstream times out and releases`() = runBlocking {
        val mock = startMock("--time-scale", "1.0")
        val (gw, g) = startGateway(cfg(mock, upstreamCfg = UpstreamConfig(idleTimeoutMs = 300)))
        fault(mock, """{"slow_factor": 50}""")
        val r = chat(gw, body(5, stream = false))
        assertEquals(504, r.status.value)
        assertClean(g)
    }

    @Test fun `client disconnects while queued and in flight leak nothing and abort upstream`() = runBlocking {
        val mock = startMock("--time-scale", "0.2")
        val (gw, g) = startGateway(cfg(mock, policy = Policy.CONCURRENCY, queue = QueueConfig(maxLength = 64)))
        coroutineScope {
            (1..12).map {
                launch {
                    withTimeoutOrNull(600) { chat(gw, body(2_000)).bodyAsText() }
                }
            }
        }
        assertClean(g)
        withTimeout(5_000) {
            while (Json.parseToJsonElement(http.get("$mock/admin/state").bodyAsText()).jsonObject["running"]!!
                    .jsonPrimitive.int > 0) delay(50)
        }
        val m = g.metrics.scrape()
        assertTrue(m.contains("""gateway_requests_cancelled_total{stage="queued"}"""), "queued cancellations counted")
    }

    @Test fun `overload gets explicit rejections and everything else completes`() = runBlocking {
        val mock = startMock("--time-scale", "0.05")
        val (gw, g) = startGateway(cfg(mock, budget = 2_000, queue = QueueConfig(maxLength = 5, maxWaitMs = 10_000)))
        val statuses = coroutineScope {
            (1..40).map { async { chat(gw, body(400, stream = false)).status.value } }.awaitAll()
        }
        assertTrue(statuses.all { it == 200 || it == 503 }, statuses.toString())
        assertTrue(statuses.count { it == 503 } > 0, "some requests must be shed")
        assertTrue(statuses.count { it == 200 } >= 5)
        assertClean(g)
    }

    @Test fun `metrics outage puts the adaptive controller in safe mode`() = runBlocking {
        val mock = startMock("--time-scale", "0.1")
        val (gw, g) = startGateway(cfg(mock, policy = Policy.ADAPTIVE,
            adaptive = AdaptiveConfig(initialBudget = 50_000, safeModeBudget = 10_000, minBudget = 4_096)))
        assertEquals(200, chat(gw, body(5, stream = false)).status.value)
        fault(mock, """{"metrics_down": true}""")
        withTimeout(5_000) { while (g.adaptive!!.budget != 10_000L) delay(50) }
        val q = Json.parseToJsonElement(http.get("$gw/admin/queue").bodyAsText()).jsonObject
        assertEquals(true, q["engine_metrics_stale"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(10_000.0, q["controller"]!!.jsonObject["budgetTokens"]!!.jsonPrimitive.double)
        assertEquals(200, chat(gw, body(5, stream = false)).status.value)
        fault(mock, """{"metrics_down": false}""")
        withTimeout(5_000) { while (g.adaptive!!.state().safeMode) delay(50) }
        assertFalse(g.adaptive!!.state().safeMode)
        assertClean(g)
    }

    @Test fun `kv budget is derived from the engine cache size`() = runBlocking {
        val mock = startMock("--num-gpu-blocks", "1000")
        val (_, g) = startGateway(cfg(mock, policy = Policy.KV_BUDGET))
        withTimeout(5_000) { while (g.admission.snapshot().budgetTokens != (1000 * 16 * 0.95).toLong()) delay(50) }
    }

    @Test fun `gateway restart starts with no reservations`() = runBlocking {
        val mock = startMock("--time-scale", "0.2")
        val (gw, g) = startGateway(cfg(mock))
        val inflight = launch { runCatching { chat(gw, body(2_000)).bodyAsText() } }
        withTimeout(5_000) { while (g.admission.snapshot().activeRequests == 0) delay(20) }
        servers.removeLast().stop(0, 100)
        inflight.cancel()
        val (gw2, g2) = startGateway(cfg(mock))
        assertEquals(0, g2.admission.snapshot().activeRequests)
        assertEquals(200, chat(gw2, body(5, stream = false)).status.value)
        withTimeout(5_000) {
            while (Json.parseToJsonElement(http.get("$mock/admin/state").bodyAsText()).jsonObject["running"]!!
                    .jsonPrimitive.int > 0) delay(50)
        }
        assertClean(g2)
    }
}
