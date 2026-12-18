package app.grandvisor

/** Codec and readiness evidence only; neither establishes physical presentation. */
internal object PlanSTransitionEvidence {
    fun codecLatency(intentMs: Long, observedMs: Long, callbackMs: Long, changedOwnerOrSerial: Boolean): Long? =
        if (changedOwnerOrSerial && intentMs >= 0 && callbackMs in intentMs..observedMs)
            callbackMs - intentMs else null

    /** Rendered-first-frame events for a retired period are not evidence for a newly installed session. */
    fun archiveFrameMatches(expectedFormatId: String, currentFormatId: String?, samePeriod: Boolean): Boolean =
        samePeriod && currentFormatId == expectedFormatId

    // A codec event position is Media3 timeline evidence, not decoded PTS or screen scanout.
    // Account for advancement at the benchmark's fixed 1x speed.
    fun seekPositionStatus(targetMs: Long, eventPositionMs: Long, callbackLatencyMs: Long?): String {
        if (callbackLatencyMs == null) return "NO_NEW_CODEC_CALLBACK"
        if (targetMs < 0 || eventPositionMs < 0 || callbackLatencyMs < 0) return "POSITION_UNAVAILABLE"
        return if (positionMatches(targetMs, eventPositionMs, callbackLatencyMs))
            "CODEC_EVENT_POSITION_CONSISTENT_NOT_PRESENTATION" else "CODEC_EVENT_POSITION_OUTSIDE_WINDOW"
    }
    /** At the diagnostic's fixed 1x rate, a ready clock cannot be many
     * seconds away from the requested target merely because preparation was
     * slow. This is a timeline consistency check, not a frame assertion. */
    fun positionMatches(targetMs: Long, observedMs: Long, elapsedSinceDispatchMs: Long): Boolean {
        if (targetMs < 0L || observedMs < 0L || elapsedSinceDispatchMs < 0L) return false
        val offset = observedMs - targetMs
        return offset >= -250L &&
            offset <= elapsedSinceDispatchMs.coerceAtMost(Long.MAX_VALUE - 250L) + 250L
    }
}
