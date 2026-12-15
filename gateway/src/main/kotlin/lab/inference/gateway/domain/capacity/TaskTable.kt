package lab.inference.gateway.domain.capacity

/**
 * Tasks with a request admitted, and what each holds while it has none running. Not thread-safe; the owner
 * serialises access.
 */
class TaskTable<T>(private val idleNanos: Long) {

    class Task<T>(var running: Int = 0, var lastSeen: Long, var held: T? = null)

    private val tasks = HashMap<String, Task<T>>()

    val size: Int get() = tasks.size

    fun held(): Sequence<T> = tasks.values.asSequence().mapNotNull { it.held }

    operator fun get(id: String): Task<T>? = tasks[id]

    fun open(id: String, now: Long): Task<T> = tasks.getOrPut(id) { Task(lastSeen = now) }

    /** Removes tasks idle for longer than the limit and returns what they held. */
    fun expire(now: Long): List<T> {
        val idle = tasks.filterValues { it.running == 0 && now - it.lastSeen > idleNanos }
        idle.keys.forEach(tasks::remove)
        return idle.values.mapNotNull { it.held }
    }
}
