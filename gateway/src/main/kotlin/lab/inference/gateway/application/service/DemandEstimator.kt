package lab.inference.gateway.application.service

import lab.inference.gateway.application.port.CompletionCommand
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
            is Prompt.Messages -> prompt.texts.map { tokens.count(it) + perMessageOverhead }
            is Prompt.Text -> listOf(tokens.count(prompt.text))
            is Prompt.TokenIds -> listOf(prompt.count)
        }
        val prefix = (command.prompt as? Prompt.Messages)?.let { boundaries(it.texts, sizes) }.orEmpty()
        return Demand(command.requestId, command.user, sizes.sum(), command.maxOutputTokens, prefix)
    }

    /**
     * One boundary after every message, keyed by a hash of every message up to it. The last message is
     * included: it becomes part of the history on the next turn, which then reads it from the cache.
     */
    private fun boundaries(texts: List<String>, sizes: List<Int>): List<PrefixBoundary> {
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0
        return texts.mapIndexed { i, text ->
            val bytes = text.toByteArray()
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
            offset += sizes[i]
            PrefixBoundary(ByteBuffer.wrap((digest.clone() as MessageDigest).digest()).long, offset)
        }
    }
}
