package app.grandvisor.tiled

import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One optional successor while the codec consumes copied input. The worker
 * can outlive cancellation, so it keeps disposal responsibility until exit. */
internal class AvcPhasedLookahead<T : Any>(
    private val timeoutMs: Long,
    private val invalidate: () -> Unit,
    private val dispose: () -> Unit,
) : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor()
    private val next = AvcNextSegment<Long, T>(executor) { }
    private val stopped = AtomicBoolean()
    private val disposed = AtomicBoolean()
    private val ownership = ReentrantLock()
    private var scheduled: Pair<Long, Long>? = null

    fun schedule(startUs: Long, prepare: () -> T) {
        check(!stopped.get() && scheduled == null)
        next.schedule(startUs) {
            try {
                ownership.withLock {
                    check(!stopped.get())
                    prepare()
                }
            } finally {
                if (stopped.get()) finishDisposal()
            }
        }
        scheduled = startUs to System.nanoTime()
    }

    fun ready(): Boolean {
        val (key, started) = scheduled ?: return true
        if (next.isReady(key)) return true
        if (ArchiveFetchDeadline.remainingNs(started, System.nanoTime(), timeoutMs) == 0L)
            throw TimeoutException("Staggered AVC lookahead deadline expired")
        return false
    }

    fun take(startUs: Long, active: () -> Boolean): T {
        check(scheduled?.first == startUs && ready())
        try {
            return requireNotNull(next.take(startUs) { !stopped.get() && active() }).also { scheduled = null }
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    private fun finishDisposal() {
        if (!ownership.tryLock()) return
        try {
            if (disposed.compareAndSet(false, true)) {
                dispose()
            }
        } finally {
            ownership.unlock()
        }
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        invalidate()
        next.close()
        executor.shutdownNow()
        finishDisposal()
    }
}
