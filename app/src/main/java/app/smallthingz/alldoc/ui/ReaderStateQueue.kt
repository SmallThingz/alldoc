package app.smallthingz.alldoc.ui

import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/** The process-wide state worker. Accepted writes outlive their originating screen. */
internal object ReaderStateQueue {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "alldoc-state").apply { isDaemon = true }
    }
    val dispatcher = worker.asCoroutineDispatcher()
    private val pending = LinkedHashMap<String, () -> Unit>()
    private var scheduled = false

    suspend fun <T> read(block: () -> T): T = withContext(dispatcher) {
        drain()
        block()
    }

    fun afterWrites(block: () -> Unit) = worker.execute {
        drain()
        block()
    }

    fun write(key: String, action: () -> Unit) {
        synchronized(pending) {
            pending[key] = action
            if (!scheduled) {
                scheduled = true
                worker.execute { drain() }
            }
        }
    }

    private fun drain() {
        val batch = synchronized(pending) {
            pending.values.toList().also {
                pending.clear()
                scheduled = false
            }
        }
        batch.forEach { it() }
    }
}
