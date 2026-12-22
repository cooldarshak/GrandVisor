package app.grandvisor.tiled

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One codec producer and one EGL consumer. Only queue complete rows after
 * MediaCodec has released the output. The consumer lends each row back once
 * the synchronous draw (or late drop) finishes. No pixel data is copied here.
 */
internal class AvcPresentationPipe<T : Any>(private val active: () -> Boolean) {
    private class Message<T>(val value: T? = null, val failure: Throwable? = null)
    private val ready = LinkedBlockingQueue<Message<T>>()
    private val returned = LinkedBlockingQueue<T>()
    private val stopped = AtomicBoolean()
    private val started = AtomicBoolean()
    private var outstanding = 0 // producer only

    fun running() = !stopped.get() && active()

    fun submit(value: T) {
        check(running())
        outstanding++
        ready.add(Message(value))
    }

    /** Called after releasing the codec slot. Reserve one complete future
     * output in the same byte pool before dequeuing the next image. */
    fun reclaim(maximumRows: Int, needsSpace: () -> Boolean, recycle: (T) -> Unit) {
        require(maximumRows > 0)
        while (outstanding > 0) {
            check(running())
            val row = returned.poll() ?: if (needsSpace() || outstanding >= maximumRows)
                returned.poll(50, TimeUnit.MILLISECONDS) ?: continue
            else return
            releaseRow(row, recycle)
        }
    }

    /** Wait only for a row that has already been submitted to the renderer. */
    fun reclaimOne(recycle: (T) -> Unit): Boolean {
        if (outstanding == 0) return false
        while (true) {
            check(running())
            val row = returned.poll(50, TimeUnit.MILLISECONDS) ?: continue
            releaseRow(row, recycle)
            return true
        }
    }

    private fun releaseRow(row: T, recycle: (T) -> Unit) {
        recycle(row)
        outstanding--
    }

    fun run(produce: () -> Unit, present: (T) -> Unit) =
        consume(produce, null, null, null) { row, _ -> present(row) }

    /** Catch up to one authoritative clock sample in one pass. The newest
     * complete due row wins; future rows and terminal messages stay ordered. */
    fun runLatest(produce: () -> Unit, timeUs: (T) -> Long, positionUs: (T) -> Long,
                  superseded: (T) -> Unit, present: (T, Long) -> Unit) =
        consume(produce, timeUs, positionUs, superseded, present)

    private fun consume(produce: () -> Unit, timeUs: ((T) -> Long)?, positionUs: ((T) -> Long)?,
                        superseded: ((T) -> Unit)?, present: (T, Long) -> Unit) {
        check(started.compareAndSet(false, true))
        val decoder = Thread({
            try {
                produce()
                ready.add(Message())
            } catch (failure: Throwable) {
                ready.add(Message(failure = failure))
            }
        }, "GrandVisor-AVC")
        decoder.start()
        var producerTerminal = false
        var deferred: Message<T>? = null
        try {
            while (running()) {
                val message = deferred ?: ready.poll(50, TimeUnit.MILLISECONDS) ?: continue
                deferred = null
                if (message.value == null) producerTerminal = true
                message.failure?.let { throw it }
                var row = message.value ?: break
                if (!running()) break
                val position = positionUs?.invoke(row) ?: -1
                if (timeUs != null) {
                    while (running()) {
                        val next = ready.poll() ?: break
                        val value = next.value
                        if (value == null || timeUs(value) > position) {
                            deferred = next
                            break
                        }
                        superseded?.invoke(row)
                        returned.add(row)
                        row = value
                    }
                }
                if (!running()) break
                present(row, position)
                returned.add(row)
            }
        } finally {
            stopped.set(true)
            // The producer can be waiting on an interruptible lookahead
            // future even though this renderer has already failed or retired.
            if (!producerTerminal && decoder.isAlive) decoder.interrupt()
            // Do not release the extractors, surface or direct buffers while a
            // decoder still owns them. Reader cancellation has a separate epoch.
            var interrupted = false
            while (decoder.isAlive) {
                try { decoder.join() }
                catch (_: InterruptedException) { interrupted = true }
            }
            ready.clear()
            returned.clear()
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
