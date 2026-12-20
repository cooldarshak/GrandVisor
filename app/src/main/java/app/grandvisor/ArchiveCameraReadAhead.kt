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

/** Off in normal playback. Only the matched benchmark arm opts in. */
internal object CameraPacing {
    @Volatile var enabled = false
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
