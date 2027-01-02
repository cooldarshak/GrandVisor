package app.grandvisor.scene

/** Two consecutive complete, healthy GL windows permit an accelerated-output trial.
 * Stale or unhealthy observations revoke it. These are submissions, not physical scanout. */
internal class ScenePipelineHealth {
    companion object {
        const val FRESH_NS = 7_000_000_000L
    }
    @Volatile private var pressureAtNs = Long.MIN_VALUE
    @Volatile private var retryOnlyPressureAtNs = Long.MIN_VALUE
    @Volatile private var visibleWindows = 0
    fun underPressure(nowNs: Long): Boolean {
        val sample = pressureAtNs
        return sample != Long.MIN_VALUE && nowNs - sample in 0L..FRESH_NS
    }
    @Synchronized fun underCameraEditPressure(nowNs: Long, advancingOutput: Boolean): Boolean {
        if (!underPressure(nowNs)) return false
        return !advancingOutput || pressureAtNs != retryOnlyPressureAtNs
    }

    fun sustained(nowNs: Long, visible: Int) = visible > 0 && visible == visibleWindows && allows(nowNs)

    private var goodWindows = 0
    private var lastSampleNs = Long.MIN_VALUE
    @Volatile private var healthyAtNs = Long.MIN_VALUE

    @Synchronized fun observe(nowNs: Long, durationNs: Long, expectedFps: Float,
                              latched: Long, submitted: Long, callbackGaps: Long,
                              displayGaps: Long, slowSwaps: Long, slowDraws: Long,
                              slowLatches: Long, unavailable: Long, visible: Int = 1,
                              latchContentionDraws: Long = 0L, completeCodecWindow: Boolean = false,
                              correlatedLatches: Boolean = false) {
        if (visible <= 0) { reset(); return }
        if (visible != visibleWindows) {
            reset()
            visibleWindows = visible
        }
        val expected = durationNs / 1_000_000_000.0 * expectedFps
        // Retried latches share the unavailable counter with a missing surface.
        // The second retry needs complete codec correlation and a rendered
        // submission for every latched picture. Neither case earns a healthy
        // window or clears a previous pressure event.
        val recoveredLatchContention = unavailable == latchContentionDraws &&
            (unavailable == 1L || unavailable == 2L && completeCodecWindow && submitted == latched)
        if (durationNs in 4_000_000_000L..6_500_000_000L && expectedFps.isFinite() && expectedFps >= 20f &&
            recoveredLatchContention &&
            latched >= expected * 0.98 && submitted >= expected * 0.98 &&
            callbackGaps == 0L && displayGaps == 0L && slowSwaps == 0L &&
            slowDraws == 0L && slowLatches == 0L) {
            goodWindows = 0
            healthyAtNs = Long.MIN_VALUE
            return
        }
        val healthy = durationNs in 4_000_000_000L..6_500_000_000L &&
            expectedFps.isFinite() && expectedFps >= 20f &&
            latched >= expected * 0.90 && submitted >= expected * 0.88 &&
            callbackGaps <= latched * 0.02 && displayGaps <= submitted * 0.02 &&
            slowSwaps <= submitted * 0.02 && slowDraws <= submitted * 0.02 &&
            slowLatches <= latched * 0.02 && unavailable == 0L
        if (!healthy) {
            val previousHardPressure = underCameraEditPressure(nowNs, advancingOutput = true)
            // A bounded latch retry can suppress a couple of draw submissions
            // even while all actual latches correlate and the cadence holds.
            // Keep pressure for acceleration. The edit path must separately
            // confirm fresh swaps and still validate the exact cut.
            val retryOnly = !previousHardPressure && correlatedLatches &&
                unavailable == 2L && latchContentionDraws == unavailable &&
                latched - submitted in 0L..unavailable &&
                latched >= expected * 0.98 && submitted >= expected * 0.98 &&
                callbackGaps == 0L && displayGaps == 0L && slowSwaps == 0L &&
                slowDraws == 0L && slowLatches == 0L
            reset()
            visibleWindows = visible
            if (durationNs in 4_000_000_000L..6_500_000_000L && expectedFps.isFinite() && expectedFps >= 20f) {
                pressureAtNs = nowNs
                if (retryOnly) retryOnlyPressureAtNs = nowNs
            }
            return
        }
        if (lastSampleNs != Long.MIN_VALUE && nowNs - lastSampleNs !in 1L..FRESH_NS) goodWindows = 0
        lastSampleNs = nowNs
        goodWindows = (goodWindows + 1).coerceAtMost(2)
        healthyAtNs = if (goodWindows >= 2) nowNs else Long.MIN_VALUE
    }

    fun allows(nowNs: Long): Boolean {
        val sample = healthyAtNs
        return sample != Long.MIN_VALUE && nowNs - sample in 0L..FRESH_NS
    }

    @Synchronized fun reset() {
        pressureAtNs = Long.MIN_VALUE; retryOnlyPressureAtNs = Long.MIN_VALUE; visibleWindows = 0
        goodWindows = 0; lastSampleNs = Long.MIN_VALUE; healthyAtNs = Long.MIN_VALUE
    }
}
