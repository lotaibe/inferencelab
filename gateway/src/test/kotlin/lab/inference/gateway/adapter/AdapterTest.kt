package lab.inference.gateway.adapter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lab.inference.gateway.adapter.inbound.http.InvalidRequest
import lab.inference.gateway.adapter.inbound.http.RequestLimits
import lab.inference.gateway.adapter.inbound.http.RequestParser
import lab.inference.gateway.adapter.outbound.vllm.VllmTelemetry
import lab.inference.gateway.application.port.ApiKind
import lab.inference.gateway.application.port.Message
import lab.inference.gateway.application.port.Prompt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RequestParserTest {
    private val parser = RequestParser(RequestLimits(maxOutputTokens = 1000, defaultMaxTokens = 256))

    private fun parse(body: String, kind: ApiKind = ApiKind.CHAT) = parser.parse(body, kind, "r", "u")

    private fun engineBody(body: String) = Json.parseToJsonElement(parse(body).engineBody).jsonObject

    @Test fun `the task id travels with the request`() {
        val command = parser.parse("""{"messages":[{"role":"user","content":"hi"}]}""", ApiKind.CHAT, "r", "u", "task-1")
        assertEquals("task-1", command.task)
    }

    @Test fun `applies the default max tokens`() {
        val command = parse("""{"messages":[{"role":"user","content":"abcdefgh"}]}""")
        assertEquals(256, command.maxOutputTokens)
        assertEquals(Prompt.Messages(listOf(Message("user", "abcdefgh"))), command.prompt)
        assertEquals(256, Json.parseToJsonElement(command.engineBody).jsonObject["max_tokens"]!!.jsonPrimitive.int)
    }

    @Test fun `streaming requests always ask the engine for usage`() {
        val command = parse("""{"messages":[{"role":"user","content":"x"}],"stream":true}""")
        assertTrue(command.stream)
        assertFalse(command.clientWantsUsage)
        val options = Json.parseToJsonElement(command.engineBody).jsonObject["stream_options"] as JsonObject
        assertEquals("true", options["include_usage"]!!.jsonPrimitive.content)
    }

    @Test fun `max_completion_tokens is normalised to max_tokens`() {
        val body = engineBody("""{"messages":[{"role":"user","content":"x"}],"max_completion_tokens":7}""")
        assertEquals(7, body["max_tokens"]!!.jsonPrimitive.int)
        assertFalse("max_completion_tokens" in body)
    }

    @Test fun `token id prompts are counted exactly`() {
        assertEquals(Prompt.TokenIds(5), parse("""{"prompt":[1,2,3,4,5],"max_tokens":3}""", ApiKind.COMPLETION).prompt)
    }

    @Test fun `unknown fields pass through`() {
        assertTrue("ignore_eos" in engineBody("""{"messages":[{"role":"user","content":"x"}],"ignore_eos":true}"""))
    }

    @Test fun `rejects invalid payloads`() {
        listOf(
            "not json",
            """{"messages":[]}""",
            """{"messages":[{"content":"no role"}]}""",
            """{"messages":[{"role":"user","content":"x"}],"max_tokens":5000}""",
            """{"messages":[{"role":"user","content":"x"}],"max_tokens":0}""",
            """{"messages":[{"role":"user","content":"x"}],"n":2}""",
            """{"messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"x"}}]}]}""",
        ).forEach { assertFailsWith<InvalidRequest>(it) { parse(it) } }
        assertFailsWith<InvalidRequest> { parse("""{"prompt":["a","b"]}""", ApiKind.COMPLETION) }
    }
}

class VllmTelemetryTest {
    @Test fun `parses vllm metrics including legacy names`() {
        val text = """
            # HELP vllm:gpu_cache_usage_perc x
            vllm:gpu_cache_usage_perc{model_name="m"} 0.42
            vllm:num_requests_running{model_name="m"} 3.0
            vllm:num_requests_waiting{model_name="m"} 1.0
            vllm:num_preemptions_total{model_name="m"} 7.0
            vllm:cache_config_info{block_size="16",num_gpu_blocks="4096"} 1.0
        """.trimIndent()
        val signals = VllmTelemetry.parse(text, 1)
        assertEquals(0.42, signals.kvUsage)
        assertEquals(7.0, signals.preemptionsTotal)
        assertEquals(4096L * 16, signals.kvCapacityTokens)
    }
}
