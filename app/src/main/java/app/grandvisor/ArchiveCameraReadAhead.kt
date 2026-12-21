package app.grandvisor

/**
 * Playback-thread only. During an edit leave more of the buffered old layout
 * unread in Media3, where the chunk source can still replace it. The codec
 * keeps draining. Never sleep, flush, drop a frame or hold an input index.
 */
internal class ArchiveCameraReadAhead {
    private var lastOutputUs = -1L
    private var positionUs = -1L
    private var queuedUs = -1L
    private var enabled = false
    private var deferredThisRender = false
    @Volatile var deferredRenders = 0L
        private set

    fun reset() {
        lastOutputUs = -1L
        positionUs = -1L
        queuedUs = -1L
        enabled = false
    }

    fun output(nowUs: Long) { lastOutputUs = nowUs }

    fun begin(position: Long, nowUs: Long, requestedUntilMs: Long, active: Boolean, readUs: Long) {
        deferredThisRender = false
        // Require advancing playback and recent decoded output. Pauses,
        // decoder joins, starvation and discontinuities restore normal feeding.
        enabled = active && requestedUntilMs > nowUs / 1000L &&
            lastOutputUs >= 0 && nowUs - lastOutputUs in 0L..65_000L &&
            positionUs >= 0 && position - positionUs in 1L..80_000L
        positionUs = position
        queuedUs = readUs
    }

    fun queued(timeUs: Long) { if (timeUs > queuedUs) queuedUs = timeUs }

    fun deferInput(): Boolean {
        if (!enabled || queuedUs - positionUs !in 300_000L..1_000_000L) return false
        if (!deferredThisRender) {
            deferredThisRender = true
            deferredRenders++
            CameraPacing.recordDeferral()
        }
        return true
    }
}

/** In production protect only a known upcoming splice during the edit.
 * Both probe arms override the automatic policy to isolate their exposure. */
internal object CameraPacing {
    @Volatile var enabled = false
    @Volatile var comparing = false
    fun nearCut(readUs:Long, cuts:List<Long>, parents:List<Long>):Boolean {
        if(readUs<0)return false
        // The queue can no longer be replaced inside its 60 ms safety margin.
        // Stop early enough to retain that margin plus a scheduling turn.
        return cuts.any { it-readUs in 60_001L..180_000L } ||
            parents.any { it-readUs in 60_001L..180_000L }
    }
    private val paced = java.util.concurrent.atomic.AtomicLong()
    val pacedRenders: Long get() = paced.get()
    fun recordDeferral() { paced.incrementAndGet() }
}

/** A recent audio starvation event revokes optional editing work, never demand or playback. */
internal class ProgrammeRecovery {
    @Volatile private var untilMs = 0L
    fun underrun(nowMs: Long) { untilMs = nowMs + 2500L }
    fun active(nowMs: Long) = nowMs < untilMs
}
