package app.grandvisor.cast

/** Receiver's own media clock remains authoritative. An estimate is used
 * only to select a window of measured samples, never to move video or invent
 * driver coordinates. Start slightly before the estimated position to absorb
 * small asymmetric RTT error without requiring unmeasured extrapolation. */
internal object CastMapCoverage {
    data class Window(val headroomMs: Long, val expired: Boolean, val startsAhead: Boolean)
    fun sampleWindowStart(estimatedMs: Long, advancing: Boolean, speed: Float): Long {
        val margin = if (advancing && speed.isFinite()) (100f * speed.coerceIn(.25f, 4f)).toLong() else 0L
        return (estimatedMs.coerceAtLeast(0L) - margin).coerceAtLeast(0L)
    }

    fun coverage(startMs: Long, videoMs: Long, measuredIntervals: Int): Window {
        val headroom = measuredIntervals.coerceIn(0, CastTimingProtocol.MAX_PREDICTION_STEPS) *
            CastTimingProtocol.POSITION_STEP_MS
        if (headroom == 0L) return Window(0L, false, false)
        val delta = videoMs - startMs
        return Window(headroom, delta > headroom, delta < -300L)
    }
}
