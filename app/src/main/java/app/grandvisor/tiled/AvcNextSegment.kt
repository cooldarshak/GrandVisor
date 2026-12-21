package app.grandvisor.tiled

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One outstanding window. On cancellation the producer releases late results.
 * A successful claim transfers exactly one cleanup responsibility to the consumer. */
internal class AvcNextSegment<K : Any, T : Any>(
    private val executor: Executor,
    private val discard: (T) -> Unit
) : AutoCloseable {
    private class Slot<T>(val result: CompletableFuture<T> = CompletableFuture()) {
        private var retired = false
        private var worker: Thread? = null

        @Synchronized fun begin(): Boolean {
            if (retired) return false
            worker = Thread.currentThread()
            return true
        }

        @Synchronized fun finish() {
            if (retired) Thread.interrupted()
            worker = null
        }

        @Synchronized fun retire() {
            retired = true
            worker?.interrupt()
        }
    }
    private var pending: Pair<K, Slot<T>>? = null

    internal fun isReady(key: K): Boolean = pending?.let { (expected, slot) ->
        expected == key && slot.result.isDone
    } == true

    fun schedule(key: K, read: () -> T) {
        check(pending == null)
        val slot = Slot<T>()
        pending = key to slot
        try {
            executor.execute {
                if (!slot.begin()) return@execute
                val outcome = try {
                    runCatching(read)
                } finally {
                    slot.finish()
                }
                outcome.fold(slot.result::complete, slot.result::completeExceptionally)
            }
        } catch (rejected: java.util.concurrent.RejectedExecutionException) {
            pending = null
            throw rejected
        }
    }

    fun take(key: K, active: () -> Boolean): T? {
        val (expected, slot) = pending ?: return null
        if (expected != key) {
            close()
            return null
        }
        while (active()) {
            try {
                val data = slot.result.get(100, TimeUnit.MILLISECONDS)
                if (!active()) break
                pending = null
                return data
            } catch (_: TimeoutException) {
                // Recheck the epoch without detaching the in-flight producer.
            }
        }
        close()
        throw CancellationException("AVC read owner changed")
    }

    override fun close() {
        val slot = pending?.second ?: return
        pending = null
        slot.retire()
        slot.result.thenAccept { discard(it) }
    }
}
