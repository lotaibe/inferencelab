package lab.inference.gateway.application.service

import lab.inference.gateway.application.port.CompletionCommand
import lab.inference.gateway.application.port.Message
import lab.inference.gateway.application.port.Prompt
import lab.inference.gateway.application.port.TokenCounter
import lab.inference.gateway.domain.Demand
import lab.inference.gateway.domain.capacity.PrefixBoundary
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Sizes a request in tokens and marks the points in its prompt that another prompt could share. */
class DemandEstimator(private val tokens: TokenCounter, private val perMessageOverhead: Int) {

    fun estimate(command: CompletionCommand): Demand {
        val sizes = when (val prompt = command.prompt) {
            is Prompt.Messages -> prompt.messages.map { tokens.count(it.text) + perMessageOverhead }
            is Prompt.Text -> listOf(tokens.count(prompt.text))
            is Prompt.TokenIds -> listOf(prompt.count)
        }
        val prefix = (command.prompt as? Prompt.Messages)?.let { boundaries(it.messages, sizes) }.orEmpty()
        return Demand(command.requestId, command.user, sizes.sum(), command.maxOutputTokens, prefix, command.task)
    }

    /**
     * One boundary after every message, keyed by a hash of every message up to it. The last message is
     * included: it becomes part of the history on the next turn, which then reads it from the cache.
     *
     * A prompt with a system message shares nothing. Mistral's template moves that message into the last
     * user turn, so message order no longer says which blocks two prompts have in common.
     */
    private fun boundaries(messages: List<Message>, sizes: List<Int>): List<PrefixBoundary> {
        if (messages.any { it.role == "system" }) return emptyList()
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0
        return messages.mapIndexed { i, message ->
            digest.updateSized(message.role)
            digest.updateSized(message.text)
            offset += sizes[i]
            PrefixBoundary(ByteBuffer.wrap((digest.clone() as MessageDigest).digest()).long, offset)
        }
    }

    private fun MessageDigest.updateSized(text: String) {
        val bytes = text.toByteArray()
        update(ByteBuffer.allocate(4).putInt(bytes.size).array())
        update(bytes)
    }
}
