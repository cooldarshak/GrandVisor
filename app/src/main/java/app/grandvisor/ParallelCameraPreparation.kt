package app.grandvisor

import app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow
import app.grandvisor.tiled.PublishedReadPermits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owned by the playback looper. These workers prepare compressed inputs only.
 * One slow or unsuccessful child must never form a barrier for another or
 * cancel the active player. A job's completion is never a readiness proof.
 */
internal class ParallelCameraPreparation<K : Any>(
    private val workers: Int = 2,
    private val foreground: Boolean = false,
    private val retired: (K) -> Unit = {},
    private val observe: (K, String, Long) -> Unit = { _, _, _ -> }
) {
    private val retries = mutableMapOf<K,Long>()
    private val started = mutableMapOf<K,Long>()
    private val permits = PublishedReadPermits(workers, workers)
    private val jobs = linkedMapOf<K, Job>()
    private val attempted = linkedMapOf<K, Long>()

    private fun retryable(error:Exception):Boolean {
        val causes = generateSequence<Throwable>(error) { it.cause }.take(12).toList()
        return causes.none { it is java.net.ProtocolException || it is javax.net.ssl.SSLException ||
            it is java.util.concurrent.CancellationException || it is OriginSpeculativeOverloadException ||
            it is OriginAdmissionCancelledException ||
            it is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException ||
            it is app.grandvisor.tiled.PermanentCaptureException } &&
            causes.any { it is java.net.SocketTimeoutException || it is java.net.SocketException ||
                it is java.io.EOFException || it is java.io.InterruptedIOException && !Thread.currentThread().isInterrupted }
    }

    fun clear() {
        // Cancellation handlers on Main.immediate can dispatch a new owner.
        // Remove only the old generation before invoking those handlers.
        val retiring = jobs.values.toList()
        jobs.clear()
        attempted.clear()
        retries.clear()
        started.clear()
        retiring.forEach { it.cancel() }
    }

    // Cancelled IO can outlive clear(). Every permit is returned only when
    // the corresponding worker has finished publishing or discarding its data.
    private fun reap() {
        // A lazy child cancelled before dispatch never executes its finally.
        // Reap on the owner looper only. A cancelling reader keeps its permit.
        jobs.entries.removeAll { it.value.isCompleted }
    }

    fun drained(): Boolean {
        reap()
        return jobs.isEmpty() && permits.availablePermits == permits.limit
    }

    fun active(key: K): Boolean = jobs[key]?.isActive == true

    /** A press may displace guesses, but never another requested camera or
     * a playback reader. Keep the request history so scrolling cannot lift
     * the per-window cap. The permit remains held until I/O has exited. */
    fun retain(keep: (K) -> Boolean) {
        val retiring = jobs.filterKeys { !keep(it) }
        for ((key,job) in retiring) jobs.remove(key,job)
        retiring.values.forEach { it.cancel() }
    }

    fun hasRoom(limit: Int, now: Long): Boolean {
        reap()
        if (jobs.size >= minOf(workers, limit)) return false
        attempted.entries.removeAll { now - it.value !in 0 until PickerWarmSelectionPolicy.PICKER_BUDGET_MS }
        started.entries.removeAll { now - it.value !in 0 until PickerWarmSelectionPolicy.PICKER_BUDGET_MS }
        retries.keys.retainAll(started.keys)
        return attempted.size < (if (foreground) 20 else workers * 2)
    }

    fun submit(scope: CoroutineScope, key: K, now: Long, limit: Int,
               failed: (Exception) -> Unit, priority: CameraDecision.ReadPriority = CameraDecision.ReadPriority.SPECULATIVE,
               queuedPriority: (() -> CameraDecision.ReadPriority)? = null,
               run: suspend () -> Unit): Boolean {
        val budget = PickerWarmSelectionPolicy.PICKER_BUDGET_MS
        if (scope.coroutineContext[Job]?.isActive==false) {
            observe(key,"CANCELLED",0L)
            return false
        }
        if (!hasRoom(limit,now) || key in jobs || key in attempted || (retries[key] ?: 0L) > now) {
            observe(key, if (key in attempted) "DUPLICATE" else "DEFERRED", 0L)
            return false
        }
        // A transient failure can refund one attempt for that exact key.
        // It must not allow unlimited distinct resources into the window.
        if (key !in started && started.size >= (if (foreground) 20 else workers*2)) {
            observe(key,"DEFERRED",0L)
            return false
        }
        // A detached reader still occupies a physical slot. In particular
        // a phone-to-TV transition can reduce three slots to one while all
        // three retired IO calls are still unwinding.
        permits.resize(minOf(limit, workers))
        val first = started.getOrPut(key) { now }
        val remaining = budget - (now-first)
        val order = CameraDecision.readOrder(priority,first,budget)
        val enqueued = System.nanoTime()
        observe(key,"WAITING",0L)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // jobs prevents duplicates until grant. Do not charge a
                // cancelled waiter as a socket attempt. started still caps
                // distinct keys and owns the original deadline across retries.
                val queuedMs=(System.nanoTime()-enqueued).coerceAtLeast(0L)/1_000_000L
                val done = withTimeoutOrNull(remaining-queuedMs) {
                    permits.acquire {
                        queuedPriority?.invoke()?.let { CameraDecision.readOrder(it, first, budget) } ?: order
                    }
                    try {
                        val elapsedMs = (System.nanoTime() - enqueued).coerceAtLeast(0L) / 1_000_000L
                        if (elapsedMs >= remaining) return@withTimeoutOrNull false
                        attempted[key] = now
                        observe(key,"GRANTED",elapsedMs)
                        run()
                        true
                    } finally { permits.release() }
                }
                observe(key,if (done == true) "RETURNED" else "TIMEOUT",(System.nanoTime()-enqueued)/1_000_000L)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                observe(key,"CANCELLED",(System.nanoTime()-enqueued)/1_000_000L)
                throw cancel
            } catch (failure: Exception) {
                val elapsed=(System.nanoTime()-enqueued)/1_000_000L
                observe(key,"FAILED",elapsed)
                if (foreground && retryable(failure) && jobs[key] === coroutineContext[Job] &&
                    key !in retries && remaining > elapsed + 100) {
                    // A later interest can retry once, under the original window deadline.
                    retries[key] = now + elapsed + 100
                    attempted.remove(key)
                }
                failed(failure)
            } finally {
                // A replacement may already own this key. Only the registered
                // reader can retire the matching controller set, even on a
                // permit timeout before its request block has started.
                if (jobs.remove(key, coroutineContext[Job])) retired(key)
            }
        }
        jobs[key] = job
        if (!job.start()) {
            jobs.remove(key,job)
            attempted.remove(key)
            if (key !in retries) started.remove(key)
            observe(key,"CANCELLED",0L)
            return false
        }
        return true
    }
}

/** A second internal IDR in the same segment does not need another read. */
internal data class CameraParent(val epoch: Long, val content: Long, val network: Any,
                                val stream: PlayInfo, val height: Int, val startUs: Long, val durationUs: Long,
                                val authorization: Long, val output: Long, val media: Long,
                                val scope: Any, val small: Boolean, val headersOnly: Boolean)

/** Foreground publication always looks up the actual unread parent again. */
internal fun nextWarmParent(first: PickerMediaWindow, next: PickerMediaWindow?): PickerMediaWindow? =
    next?.takeIf {
        it.durationUs == first.durationUs && (it.programmeStartUs == first.programmeStartUs ||
            PickerWarmSelectionPolicy.advanceWindow(first.programmeStartUs, first.durationUs, it.programmeStartUs))
    }

/** Bind a forecast to the parent at event time. Only one contiguous
 * neighbour of the current parent can be read speculatively. Neither a
 * later renderer fence nor a slow playlist authorizes fetching past it. */
internal fun forecastParent(current: PickerMediaWindow?, target: PickerMediaWindow?): PickerMediaWindow? {
    if (current == null || target == null || current.durationUs <= 0L ||
        current.positionMs !in 0..Long.MAX_VALUE/1_000L || target.positionMs !in 0..Long.MAX_VALUE/1_000L) return null
    if (PickerWarmSelectionPolicy.sameParent(current, target)) return target
    return nextWarmParent(current, target)?.takeIf {
        PickerWarmSelectionPolicy.advanceWindow(
            current.positionMs * 1_000L, current.durationUs, it.positionMs * 1_000L)
    }
}

/** If the first usable cut crosses into the next parent, that cut cannot
 * use the preceding group's IDR. Warm its actual continuation instead. */
internal fun forecastCutParent(current: PickerMediaWindow, event: PickerMediaWindow?,
                              cut: PickerMediaWindow?): PickerMediaWindow? {
    val containing = forecastParent(current,event) ?: return null
    val next = forecastParent(current,cut) ?: return containing
    return if (next.programmeStartUs > containing.programmeStartUs &&
        next.queueBoundaryMs >= containing.queueBoundaryMs) next else containing
}

/** A forecast has no authority to move the visible clock. Prefer the parent
 * containing the event when the entry history can still be used at display
 * time. With insufficient runway, prepare the continuation instead. */
internal fun forecastVideoParent(current: PickerMediaWindow, event: PickerMediaWindow?,
                                 cut: PickerMediaWindow?, atMs: Long): PickerMediaWindow? {
    val containing = forecastParent(current,event) ?: return null
    val elapsed = atMs - containing.positionMs
    val remaining = containing.durationUs / 1_000L - elapsed
    return if (elapsed >= 0 && remaining > app.grandvisor.tiled.ArchiveCameraChange.QUEUE_LEAD_MS &&
        (cut == null || cut.queueBoundaryMs >= atMs)) containing
    else forecastCutParent(current,event,cut)
}
