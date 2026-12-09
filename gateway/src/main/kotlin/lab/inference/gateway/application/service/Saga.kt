package lab.inference.gateway.application.service

import org.slf4j.LoggerFactory

/** Records a compensation per completed step and runs them in reverse on rollback. */
class Saga {
    private val compensations = ArrayDeque<Pair<String, () -> Unit>>()

    fun step(name: String, compensation: () -> Unit) {
        compensations.addFirst(name to compensation)
    }

    fun rollback() {
        while (compensations.isNotEmpty()) {
            val (name, compensate) = compensations.removeFirst()
            runCatching(compensate).onFailure { log.error("compensation {} failed", name, it) }
        }
    }

    fun commit() = compensations.clear()

    private companion object {
        val log = LoggerFactory.getLogger(Saga::class.java)
    }
}
