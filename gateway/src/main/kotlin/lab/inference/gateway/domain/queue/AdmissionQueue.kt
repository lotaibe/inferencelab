package lab.inference.gateway.domain.queue

@kotlinx.serialization.Serializable
enum class Ordering {
    FIFO,
    SJF,
    BACKFILL;

    companion object {
        fun parse(value: String) = valueOf(value.trim().uppercase())
    }
}

/** Not thread-safe; the owner serialises access. */
class AdmissionQueue<T : AdmissionQueue.Entry>(private val ordering: Ordering, private val maxBypass: Int) {

    interface Entry {
        val cost: Long
        val arrivalNanos: Long
        var bypassed: Int
    }

    private val entries = ArrayList<T>()

    var queuedCost: Long = 0
        private set

    val size get() = entries.size

    fun isEmpty() = entries.isEmpty()

    fun oldestArrivalNanos(): Long? = entries.firstOrNull()?.arrivalNanos

    fun add(entry: T) {
        entries.add(entry)
        queuedCost += entry.cost
    }

    fun remove(entry: T): Boolean {
        val removed = entries.remove(entry)
        if (removed) queuedCost -= entry.cost
        return removed
    }

    fun next(eligible: (T) -> Boolean, fits: (T) -> Boolean): T? {
        val candidates = entries.asSequence().filter(eligible)
        return when (ordering) {
            Ordering.FIFO -> candidates.firstOrNull()?.takeIf(fits)
            Ordering.SJF -> candidates.minWithOrNull(compareBy({ it.cost }, { it.arrivalNanos }))?.takeIf(fits)
            Ordering.BACKFILL -> backfill(candidates, fits)
        }
    }

    private fun backfill(candidates: Sequence<T>, fits: (T) -> Boolean): T? {
        val head = candidates.firstOrNull() ?: return null
        if (fits(head)) return head
        if (head.bypassed >= maxBypass) return null
        val next = candidates.drop(1).firstOrNull(fits) ?: return null
        head.bypassed++
        return next
    }
}
