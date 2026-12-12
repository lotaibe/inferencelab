package lab.inference.gateway.domain.capacity

import lab.inference.gateway.domain.Demand

interface CapacityPolicy {
    val name: String
    fun cost(demand: Demand): Long = demand.tokens
    fun fits(activeCount: Int, activeCost: Long, cost: Long): Boolean
    fun budget(): Long? = null
    fun concurrencyLimit(): Int? = null
    fun blockSize(): Long? = null
}

object Unrestricted : CapacityPolicy {
    override val name = "unrestricted"
    override fun fits(activeCount: Int, activeCost: Long, cost: Long) = true
}

class ConcurrencyLimit(private val limit: Int) : CapacityPolicy {
    override val name = "concurrency"
    override fun fits(activeCount: Int, activeCost: Long, cost: Long) = activeCount < limit
    override fun concurrencyLimit() = limit
}

class TokenBudget(
    override val name: String,
    private val budget: () -> Long,
    private val block: () -> Long? = { null },
) : CapacityPolicy {
    override fun cost(demand: Demand): Long {
        val block = blockSize() ?: return demand.tokens
        return (demand.tokens + block - 1) / block * block
    }

    // An idle gateway always admits, so a shrinking budget cannot strand a large request.
    override fun fits(activeCount: Int, activeCost: Long, cost: Long) = activeCount == 0 || activeCost + cost <= budget()

    override fun budget() = budget.invoke()

    override fun blockSize() = block.invoke()
}
