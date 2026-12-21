package app.grandvisor.tiled

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One outstanding window. On cancellation the producer releases late results.
 * A successful claim transfers exactly one cleanup responsibility to the consumer. */
internal class AvcNextSegment<K : Any, T : Any>(
    private val executor: Executor,
    private val discard: (T) -> Unit
) : AutoCloseable {
    private var pending: Pair<K, CompletableFuture<T>>? = null

    fun schedule(key: K, read: () -> T) {
        check(pending == null)
        val future = CompletableFuture<T>()
        pending = key to future
        executor.execute {
            try { future.complete(read()) }
            catch (failure: Throwable) { future.completeExceptionally(failure) }
        }
    }

    fun take(key: K, active: () -> Boolean): T? {
        val (expected, future) = pending ?: return null
        if (expected != key) {
            close()
            return null
        }
        while (active()) {
            try {
                val data = future.get(100, TimeUnit.MILLISECONDS)
                pending = null
                return data
            } catch (_: TimeoutException) {
                // Recheck the epoch without detaching the in-flight producer.
            }
        }
        close()
        throw java.util.concurrent.CancellationException("AVC read owner changed")
    }

    override fun close() {
        val future = pending?.second ?: return
        pending = null
        future.thenAccept { discard(it) }
    }
}
