package app.grandvisor.tiled

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A committed prefix never changes while the HTTP producer appends to its array. */
internal interface AsyncClearPrefix : ProgressiveReadObserver {
    fun arrived(offset: Int, count: Int)
    fun consume(bytes: ByteArray, offset: Int, count: Int, arrivedAt: Long)
}

/** One bounded mailbox per exact response. It carries offsets rather than copies of media. */
internal class ProgressiveHttpInput(
    private val observer: AsyncClearPrefix,
    private val workers: ThreadPoolExecutor = workerPool,
) {
    private val lock = Any()
    private var queued = CountDownLatch(0)
    private var closed = false
    private var rejected = false
    private var failure: Throwable? = null
    private var backing: ByteArray? = null
    private var exact = false
    private var declared = false
    private var produced = 0
    private var consumed = 0
    private var arrivalNs = 0L
    private var inspectSuffix: (() -> Future<*>?)? = null
    private var suffix: Future<*>? = null
    private val drain = Runnable { drain() }

    fun declare(bytes: ByteArray, exactExtent: Boolean) = synchronized(lock) {
        check(backing == null)
        backing = bytes
        exact = exactExtent
        wake()
    }

    fun read(bytes: ByteArray, offset: Int, count: Int, arrivedAt: Long) = synchronized(lock) {
        if (closed || failure != null) return
        check(bytes === backing && offset == produced && count in 1..bytes.size - offset)
        observer.arrived(offset, count)
        produced += count
        arrivalNs = arrivedAt
        wake()
    }

    fun afterPrefix(probe: () -> Future<*>?) = synchronized(lock) {
        if (closed || rejected || failure != null) return
        check(inspectSuffix == null)
        inspectSuffix = probe
        wake()
    }

    // All work executes with the mailbox monitor released. Continue reading
    // on saturation and join the exact remaining prefix at EOF.
    private fun wake() {
        if (rejected || queued.count != 0L) return
        queued = CountDownLatch(1)
        try { workers.execute(drain) }
        catch (_: RejectedExecutionException) {
            rejected = true
            inspectSuffix = null
            queued.countDown()
        }
    }

    private data class Prefix(val bytes: ByteArray, val start: Int, val end: Int, val at: Long)

    private fun drain() {
        try {
            val first = synchronized(lock) {
                if (closed || declared) null else checkNotNull(backing).also { declared = true }
            }
            if (first != null) observer.declaredBuffer(first, exact)
            while (true) {
                val (prefix, probe) = synchronized(lock) {
                    if (closed || (consumed == produced && inspectSuffix == null)) {
                        queued.countDown()
                        return
                    }
                    val next = if (consumed == produced) null else {
                        Prefix(checkNotNull(backing), consumed, produced, arrivalNs).also { consumed = produced }
                    }
                    next to inspectSuffix.also { inspectSuffix = null }
                }
                if (prefix != null) observer.consume(prefix.bytes, prefix.start, prefix.end - prefix.start, prefix.at)
                if (probe != null) suffix = probe()
            }
        } catch (error: Throwable) {
            synchronized(lock) { failure = error; queued.countDown() }
        }
    }

    // Transfer the buffer only after all accepted callbacks. If the bounded
    // executor saturated mid-response, finish on the existing fetch worker
    // after the socket read completes. Earlier published units retain their
    // original validation state and no additional worker is created.
    fun finish(): Boolean {
        val inline = synchronized(lock) {
            if (!rejected) false else {
                rejected = false
                queued = CountDownLatch(1)
                true
            }
        }
        if (inline) drain.run()
        synchronized(lock) { queued }.await()
        synchronized(lock) { failure?.let { throw it } }
        return inline
    }

    fun cancelSuffix() { suffix?.cancel(true) }

    fun decline() {
        val completed = synchronized(lock) {
            closed = true
            inspectSuffix = null
            if (workers.remove(drain)) queued.countDown()
            queued
        }
        // A worker that already holds the prefix must leave before a
        // cancelled HTTP reader can zero or take a different owner.
        var interrupted = false
        try {
            while (true) {
                try { completed.await(); break }
                catch (_: InterruptedException) { interrupted = true }
            }
            cancelSuffix()
            observer.decline()
        } finally {
            synchronized(lock) { backing = null }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    companion object {
        private val workerPool = ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(16), { task ->
            Thread(task, "GrandVisor clear CMAF prefix").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }).apply { allowCoreThreadTimeOut(true) }
    }
}
