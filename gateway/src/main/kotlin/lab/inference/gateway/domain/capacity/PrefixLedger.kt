package lab.inference.gateway.domain.capacity

/** A point in a prompt that another prompt can share: a hash of everything before it, and its token offset. */
data class PrefixBoundary(val key: Long, val tokens: Int)

/**
 * Prompt prefixes held by admitted requests. vLLM keeps one copy of a cached block however many running
 * requests read it, so a prefix is charged when its first holder is admitted and freed when its last leaves.
 * Not thread-safe; the owner serialises access.
 */
class PrefixLedger {

    data class Segment(val key: Long, val tokens: Long)

    private class Held(val tokens: Long, var holders: Int)

    private val held = HashMap<Long, Held>()

    var heldTokens = 0L
        private set

    private var readTokens = 0L

    /** Held tokens that more than one admitted request reads. */
    val sharedTokens: Long get() = held.values.filter { it.holders > 1 }.sumOf { it.tokens }

    /** What charging every holder in full would add on top of [heldTokens]. */
    val savedTokens: Long get() = readTokens - heldTokens

    /** Whole blocks between consecutive boundaries; vLLM only shares full blocks. */
    fun segments(boundaries: List<PrefixBoundary>, blockSize: Long): List<Segment> {
        val out = ArrayList<Segment>(boundaries.size)
        var start = 0L
        for (b in boundaries) {
            val end = b.tokens / blockSize * blockSize
            if (end > start) out += Segment(b.key, end - start)
            start = maxOf(start, end)
        }
        return out
    }

    fun unheld(segments: List<Segment>): Long = segments.filter { it.key !in held }.sumOf { it.tokens }

    fun hold(segments: List<Segment>): Long {
        var added = 0L
        for (s in segments) {
            val h = held.getOrPut(s.key) { Held(s.tokens, 0).also { added += s.tokens } }
            h.holders++
            readTokens += s.tokens
        }
        heldTokens += added
        return added
    }

    fun release(segments: List<Segment>): Long {
        var freed = 0L
        for (s in segments) {
            val h = checkNotNull(held[s.key]) { "released a prefix that was not held" }
            readTokens -= s.tokens
            if (--h.holders == 0) {
                held.remove(s.key)
                freed += h.tokens
            }
        }
        heldTokens -= freed
        return freed
    }
}
