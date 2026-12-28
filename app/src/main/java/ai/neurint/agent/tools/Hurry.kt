package ai.neurint.agent.tools

import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Network calls that must not keep the user waiting: a site that does not answer can block for a minute. */
object Hurry {
    private val threads = Executors.newCachedThreadPool { Thread(it, "web").apply { isDaemon = true } }

    /**
     * The first result of [tasks] that is not null. The next one starts when the one before failed, or beside it when that
     * is slow. Null when all failed or the time is up.
     */
    fun <T : Any> firstOf(tasks: List<() -> T?>, slowMs: Long = 4_000, limitMs: Long = 20_000): T? {
        val done = ExecutorCompletionService<T?>(threads)
        val started = mutableListOf<Future<T?>>()
        val end = System.nanoTime() + limitMs * 1_000_000
        var finished = 0
        try {
            var next = 0
            while (finished < tasks.size) {
                if (next < tasks.size) { val task = tasks[next++]; started += done.submit(java.util.concurrent.Callable { task() }) }
                while (true) {
                    val left = (end - System.nanoTime()) / 1_000_000
                    if (left <= 0) return null
                    val result = done.poll(if (next < tasks.size) minOf(slowMs, left) else left, TimeUnit.MILLISECONDS) ?: break
                    finished++
                    runCatching { result.get() }.getOrNull()?.let { return it }
                    if (finished == started.size) break
                }
            }
            return null
        } finally {
            started.forEach { it.cancel(true) }
        }
    }

    /** [task]'s result or failure, or a failure after [limitMs]. */
    fun <T> within(limitMs: Long, task: () -> T): T {
        val job = threads.submit(java.util.concurrent.Callable { task() })
        try {
            return job.get(limitMs, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            error("the site did not answer in ${limitMs / 1000} seconds")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        } finally {
            job.cancel(true)
        }
    }
}
