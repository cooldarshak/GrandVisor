package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange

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
    private var stepUs = 0L
    private var guardedCutUs = Long.MAX_VALUE
    private var deferredThisRender = false
    @Volatile var deferredRenders = 0L
        private set

    fun reset() {
        lastOutputUs = -1L
        positionUs = -1L
        queuedUs = -1L
        enabled = false
        guardedCutUs = Long.MAX_VALUE
    }

    fun output(nowUs: Long) { lastOutputUs = nowUs }

    fun begin(position: Long, nowUs: Long, requestedUntilMs: Long, active: Boolean, readUs: Long,
              cutUs: Long? = null) {
        deferredThisRender = false
        // Require advancing playback and recent decoded output. Pauses,
        // decoder joins, starvation and discontinuities restore normal feeding.
        enabled = active && requestedUntilMs > nowUs / 1000L &&
            lastOutputUs >= 0 && nowUs - lastOutputUs in 0L..65_000L &&
            positionUs >= 0 && position - positionUs in 1L..80_000L
        stepUs = if (enabled) (position - positionUs).coerceAtMost(20_000L) else 0L
        positionUs = position
        queuedUs = readUs
        guardedCutUs = cutUs ?: Long.MAX_VALUE
    }

    fun queued(timeUs: Long) { if (timeUs > queuedUs) queuedUs = timeUs }

    fun deferInput(): Boolean {
        if (!enabled) return false
        // Keep the last render quantum across a near, still-unread camera cut.
        // Never extend the diagnostic arms, the cut fence or a depleted queue.
        val grace = if (guardedCutUs != Long.MAX_VALUE && guardedCutUs - positionUs > 300_000L)
            stepUs else 0L
        if (queuedUs - positionUs !in (300_000L - grace)..1_000_000L) return false
        if (guardedCutUs != Long.MAX_VALUE &&
            !CameraPacing.nearUnreadCut(guardedCutUs, queuedUs)) return false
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
    fun nearUnreadCut(cutUs: Long, readUs: Long): Boolean =
        readUs >= 0 && cutUs - readUs in ArchiveCameraChange.UNREAD_MARGIN_US + 1..180_000L

    fun earliestUnreadCut(readUs: Long, cuts: List<Long>, parents: List<Long>): Long? {
        if (readUs < 0) return null
        var earliest = Long.MAX_VALUE
        for (cut in cuts) if (cut < earliest && ArchiveCameraChange.unread(cut, readUs)) earliest = cut
        for (cut in parents) if (cut < earliest && ArchiveCameraChange.unread(cut, readUs)) earliest = cut
        return earliest.takeUnless { it == Long.MAX_VALUE }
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
