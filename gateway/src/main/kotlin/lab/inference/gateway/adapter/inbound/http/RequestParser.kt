package lab.inference.gateway.adapter.inbound.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import lab.inference.gateway.application.port.ApiKind
import lab.inference.gateway.application.port.CompletionCommand
import lab.inference.gateway.application.port.Message
import lab.inference.gateway.application.port.Prompt

class InvalidRequest(message: String) : RuntimeException(message)

data class RequestLimits(val maxOutputTokens: Int, val defaultMaxTokens: Int)

class RequestParser(private val limits: RequestLimits) {

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(raw: String, kind: ApiKind, requestId: String, user: String, task: String? = null): CompletionCommand {
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: throw InvalidRequest("request body must be a JSON object")

        for (key in listOf("n", "best_of")) {
            val value = root[key]?.let { int(it, key) }
            if (value != null && value != 1) throw InvalidRequest("'$key' > 1 is not supported")
        }
        val prompt = when (kind) {
            ApiKind.CHAT -> Prompt.Messages(messages(root["messages"]))
            ApiKind.COMPLETION -> prompt(root["prompt"])
        }
        val requested = listOf("max_completion_tokens", "max_tokens")
            .firstNotNullOfOrNull { key -> root[key]?.takeUnless { it is JsonNull }?.let { int(it, key) } }
        if (requested != null && requested !in 1..limits.maxOutputTokens) {
            throw InvalidRequest("max_tokens must be between 1 and ${limits.maxOutputTokens}")
        }
        val maxTokens = requested ?: minOf(limits.defaultMaxTokens, limits.maxOutputTokens)
        val stream = root["stream"]?.takeUnless { it is JsonNull }
            ?.let { (it as? JsonPrimitive)?.booleanOrNull ?: throw InvalidRequest("'stream' must be a boolean") } ?: false
        val wantsUsage = ((root["stream_options"] as? JsonObject)?.get("include_usage") as? JsonPrimitive)?.booleanOrNull ?: false

        val body = buildJsonObject {
            root.filterKeys { it !in setOf("max_tokens", "max_completion_tokens", "stream_options") }.forEach { (k, v) -> put(k, v) }
            put("max_tokens", maxTokens)
            if (stream) {
                val options = (root["stream_options"] as? JsonObject).orEmpty() + ("include_usage" to JsonPrimitive(true))
                put("stream_options", JsonObject(options))
            }
        }
        return CompletionCommand(requestId, user, kind, prompt, maxTokens, stream, wantsUsage, body.toString(), task)
    }

    private fun int(element: JsonElement, key: String) =
        (element as? JsonPrimitive)?.intOrNull ?: throw InvalidRequest("'$key' must be an integer")

    private fun messages(element: JsonElement?): List<Message> {
        val messages = element as? JsonArray
        if (messages.isNullOrEmpty()) throw InvalidRequest("'messages' must be a non-empty array")
        return messages.map { message ->
            val obj = message as? JsonObject ?: throw InvalidRequest("each message must be an object")
            val role = (obj["role"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw InvalidRequest("each message needs a string 'role'")
            val text = when (val content = obj["content"]) {
                null, is JsonNull -> ""
                is JsonPrimitive -> content.takeIf { it.isString }?.content ?: throw InvalidRequest("'content' must be text")
                is JsonArray -> content.joinToString(" ") { part ->
                    val p = part.jsonObject
                    if ((p["type"] as? JsonPrimitive)?.content != "text") throw InvalidRequest("only text content parts are supported")
                    (p["text"] as? JsonPrimitive)?.content.orEmpty()
                }
                else -> throw InvalidRequest("'content' must be text")
            }
            Message(role, text)
        }
    }

    private fun prompt(element: JsonElement?): Prompt = when {
        element is JsonPrimitive && element.isString -> Prompt.Text(element.content)
        element is JsonArray && element.isNotEmpty() && element.all { it is JsonPrimitive && !it.isString } ->
            Prompt.TokenIds(element.size)
        element is JsonArray && element.size == 1 && (element[0] as? JsonPrimitive)?.isString == true ->
            Prompt.Text((element[0] as JsonPrimitive).content)
        element is JsonArray && element.size > 1 -> throw InvalidRequest("batched prompts are not supported")
        else -> throw InvalidRequest("'prompt' is required")
    }
}
