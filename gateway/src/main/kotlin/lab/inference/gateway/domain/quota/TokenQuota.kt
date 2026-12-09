package lab.inference.gateway.domain.quota

/** Per-user token bucket refilled at tokensPerMinute, holding at most one minute of tokens. */
class TokenQuota(private val tokensPerMinute: Long, private val clock: () -> Long = System::nanoTime) {

    private class Bucket(var tokens: Double, var refilledAt: Long)

    private val buckets = HashMap<String, Bucket>()
    private val capacity = tokensPerMinute.toDouble()
    private val perNano = tokensPerMinute / 60e9

    val enabled get() = tokensPerMinute > 0

    /** Returns null when charged, otherwise seconds until the charge would fit. */
    @Synchronized
    fun charge(user: String, tokens: Long): Long? {
        if (!enabled) return null
        if (tokens > capacity) return 60
        val bucket = refill(user)
        if (bucket.tokens >= tokens) {
            bucket.tokens -= tokens
            return null
        }
        return ((tokens - bucket.tokens) / (perNano * 1e9)).toLong() + 1
    }

    @Synchronized
    fun refund(user: String, tokens: Long) {
        if (!enabled || tokens <= 0) return
        val bucket = refill(user)
        bucket.tokens = minOf(capacity, bucket.tokens + tokens)
        if (bucket.tokens >= capacity) buckets.remove(user)
    }

    private fun refill(user: String): Bucket {
        val now = clock()
        val bucket = buckets.getOrPut(user) { Bucket(capacity, now) }
        bucket.tokens = minOf(capacity, bucket.tokens + (now - bucket.refilledAt) * perNano)
        bucket.refilledAt = now
        return bucket
    }
}
