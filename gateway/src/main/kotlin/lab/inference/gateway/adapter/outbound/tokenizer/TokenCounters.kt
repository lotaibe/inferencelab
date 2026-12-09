package lab.inference.gateway.adapter.outbound.tokenizer

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer
import lab.inference.gateway.application.port.TokenCounter
import java.nio.file.Path
import kotlin.math.ceil

class HeuristicTokenCounter(private val charsPerToken: Double) : TokenCounter {
    override val name = "heuristic(${charsPerToken}c/t)"
    override fun count(text: String) = if (text.isEmpty()) 0 else ceil(text.length / charsPerToken).toInt()
}

class HuggingFaceTokenCounter(path: Path) : TokenCounter {
    private val tokenizer = HuggingFaceTokenizer.builder()
        .optTokenizerPath(path)
        .optAddSpecialTokens(false)
        .optTruncation(false)
        .build()

    override val name = "hf(${path.fileName})"
    override fun count(text: String) = tokenizer.encode(text, false, false).ids.size
}
