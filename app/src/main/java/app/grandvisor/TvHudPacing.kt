package app.grandvisor

/** Main-thread input and frame feedback. Never observed by Compose. Sampling
 * uses the programme clock even after skipped UI work, including seeks. */
internal class TvHudPacing {
    private var lastKey = Long.MIN_VALUE
    private var lastSlow = Long.MIN_VALUE
    private var observedFrame = Long.MIN_VALUE
    private var misses = 0

    fun input(nowNs: Long, queuedMs: Long) {
        lastKey = nowNs
        if (queuedMs >= 100) lastSlow = nowNs
    }

    fun videoLate(nowNs: Long) { lastSlow = nowNs }

    fun observe(frameNs: Long, nowNs: Long) {
        if (frameNs == observedFrame || nowNs < frameNs) return
        observedFrame = frameNs
        val lag = nowNs - frameNs
        misses = if (lag >= 32_000_000L) (misses + 1).coerceAtMost(3) else 0
        if (misses >= 2 || lag >= 100_000_000L) lastSlow = nowNs
    }

    fun pressed(now: Long) = lastKey != Long.MIN_VALUE && now - lastKey in 0..250_000_000L
    fun late(now: Long) = lastSlow != Long.MIN_VALUE && now - lastSlow in 0..2_000_000_000L
    // A key press is itself the selection signal. Permit only explicit
    // metadata work through that quiet period; actual frame lag still wins.
    fun canStartCamera(now: Long, foregroundMetadata: Boolean = false) =
        !late(now) && (foregroundMetadata || !pressed(now))

    fun localMarkerNs(normal: Long, constrained: Boolean, sharing: Boolean): Long =
        if (constrained && sharing) maxOf(normal, 48_000_000L) else normal

    fun markerNs(normal: Long, now: Long) = when {
        pressed(now) || late(now) -> maxOf(normal, 48_000_000L)
        else -> normal
    }

    fun towerMs(normal: Long, now: Long, constrainedOverlayLoad: Boolean = false): Long = when {
        pressed(now) || late(now) -> maxOf(500L, normal)
        constrainedOverlayLoad -> maxOf(350L, normal)
        else -> normal
    }

    // Wake one UI tick early. The media clock, not this timer, decides when a sample is due.
    fun rearmMs(frameNs: Long, nowNs: Long, interval: Long): Long =
        ((interval - (nowNs - frameNs).coerceAtLeast(0L) - 16_666_667L) / 1_000_000L).coerceAtLeast(0L)
}
