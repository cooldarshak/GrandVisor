package app.grandvisor

/** Timing limits for optional compressed camera reads. */
internal object CameraPreparation {
    const val MAX_LEAD_MS = 5_000L
    // Finite replays can identify upcoming demands earlier. This is a
    // preparation window only. The timing clock still owns all decisions.
    const val REPLAY_LOOKAHEAD_MS = 10_000L

    fun lookaheadMs(live: Boolean, reserve: Long, measuredReadMs: Long): Long {
        if (live) return PickerWarmSelectionPolicy.PICKER_BUDGET_MS
        val base = horizonMs(measuredReadMs)
        return if (reserve >= 2 * PickerPredecode.MIN_BUFFER_MS)
            minOf(REPLAY_LOOKAHEAD_MS, base + maxOf(2_000L, measuredReadMs.coerceAtMost(MAX_LEAD_MS)))
        else base
    }

    // Read the current, independently indexed parent if only the incoming
    // camera is missing. A historical network estimate is a fallback and
    // cannot authorize a cut. The renderer and loader recheck both clocks.
    fun preferIndexedParent(waitMs: Long, reserveMs: Long, speed: Float, resident: Boolean,
                            queued: Boolean = false, recentReadMs: Long = 0L, programmeReads: Int = 0): Boolean {
        val runway = waitMs - app.grandvisor.tiled.ArchiveCameraChange.QUEUE_LEAD_MS
        return reserveMs >= PickerPredecode.MIN_BUFFER_MS && speed == 1f && runway > 0L &&
            (resident || queued && programmeReads == 0 && recentReadMs in 1L..runway)
    }

    fun horizonMs(recentReadMs: Long): Long =
        (PickerWarmSelectionPolicy.PICKER_BUDGET_MS + recentReadMs.coerceIn(500L, MAX_LEAD_MS / 2) +
            app.grandvisor.tiled.ArchiveCameraChange.QUEUE_LEAD_MS).coerceAtMost(MAX_LEAD_MS)
}
