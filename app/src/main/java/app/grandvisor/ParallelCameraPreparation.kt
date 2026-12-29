package app.grandvisor

import app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owned by the playback looper. These workers prepare compressed inputs only.
 * One slow or unsuccessful child must never form a barrier for another or
 * cancel the active player. A job's completion is never a readiness proof.
 */
internal class ParallelCameraPreparation<K : Any>(private val workers: Int = 2) {
    private val permits = Semaphore(workers)
    private val jobs = linkedMapOf<K, Job>()
    private val attempted = linkedMapOf<K, Long>()

    fun clear() {
        jobs.values.toList().forEach { it.cancel() }
        jobs.clear()
        attempted.clear()
    }

    // Cancelled IO can outlive clear(). Every permit is returned only when
    // the corresponding worker has finished publishing or discarding its data.
    fun drained() = jobs.isEmpty() && permits.availablePermits == workers

    fun active(key: K): Boolean = jobs[key]?.isActive == true

    /** A press may displace guesses, but never another requested camera or
     * a playback reader. Keep the request history so scrolling cannot lift
     * the per-window cap. The semaphore remains held until I/O has exited. */
    fun retain(keep: (K) -> Boolean) {
        for ((key,job) in jobs.toMap()) if (!keep(key)) {
            jobs.remove(key,job)
            job.cancel()
        }
    }

    fun hasRoom(limit: Int, now: Long): Boolean {
        if (jobs.size >= minOf(workers, limit)) return false
        attempted.entries.removeAll { now - it.value !in 0 until PickerWarmSelectionPolicy.PICKER_BUDGET_MS }
        return attempted.size < workers * 2
    }

    fun submit(scope: CoroutineScope, key: K, now: Long, limit: Int,
               failed: (Exception) -> Unit, run: suspend () -> Unit): Boolean {
        val budget = PickerWarmSelectionPolicy.PICKER_BUDGET_MS
        if (!hasRoom(limit,now) || key in jobs || key in attempted) return false
        attempted[key] = now
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withTimeoutOrNull(budget) { permits.withPermit { run() } }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                failed(failure)
            } finally {
                jobs.remove(key, coroutineContext[Job])
            }
        }
        jobs[key] = job
        job.start()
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
