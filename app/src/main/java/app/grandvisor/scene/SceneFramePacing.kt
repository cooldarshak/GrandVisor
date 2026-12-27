package app.grandvisor.scene

import app.grandvisor.TimingBuckets

/** Serialized counters shared by the independent latch and presentation GL owners. */
internal class SceneFramePacing {
    data class Snapshot(
        val latched: Long,
        val presented: Long,
        val callbackGaps: Long,
        val displayGaps: Long,
        val slowSwaps: Long,
        val slowDraws: Long,
        val slowLatches: Long,
        val maxCallbackGapMs: Long,
        val maxDisplayGapMs: Long,
        val maxSwapMs: Long,
        val maxDrawMs: Long,
        val maxLatchMs: Long,
        val maxVsyncCallbackDelayMs: Long,
        val surfaceTimestampRegressions: Long,
        val maxTimestampBackstepNs: Long,
        val noNewVideoDraws: Long,
        val pacingDeferrals: Long,
        val callbackIntervals: TimingBuckets.Snapshot,
        val textureTimestampIntervals: TimingBuckets.Snapshot,
        val displayIntervals: TimingBuckets.Snapshot,
        val allVsyncIntervals: TimingBuckets.Snapshot,
        val eglBindDurations: TimingBuckets.Snapshot,
        val latchDurations: TimingBuckets.Snapshot,
        val glDrawDurations: TimingBuckets.Snapshot,
        val eglSwapDurations: TimingBuckets.Snapshot,
        val callbackDelays: TimingBuckets.Snapshot,
        val glQueueDelays: TimingBuckets.Snapshot,
        val unavailableDraws: Long,
        val timestampEpochTransitions: Long,
        val crossEpochBacksteps: Long,
    )

    private var lastCallbackNs = 0L
    private var lastPresentNs = 0L
    private var latched = 0L
    private var presented = 0L
    private var callbackGaps = 0L
    private var displayGaps = 0L
    private var slowSwaps = 0L
    private var slowDraws = 0L
    private var slowLatches = 0L
    private var maxCallbackGapMs = 0L
    private var maxDisplayGapMs = 0L
    private var maxSwapMs = 0L
    private var maxDrawMs = 0L
    private var maxLatchMs = 0L
    private var maxVsyncCallbackDelayMs = 0L
    private var lastSurfaceTimestampNs = 0L
    private var lastTimestampEpoch = Long.MIN_VALUE
    private var timestampEpochTransitions = 0L
    private var crossEpochBacksteps = 0L
    private var surfaceTimestampRegressions = 0L
    private var maxTimestampBackstepNs = 0L
    private var noNewVideoDraws = 0L
    private var pacingDeferrals = 0L
    private var unavailableDraws = 0L
    private var lastVsyncNs = 0L
    private val callbackIntervals = TimingBuckets()
    private val textureTimestampIntervals = TimingBuckets()
    private val displayIntervals = TimingBuckets()
    private val allVsyncIntervals = TimingBuckets()
    private val eglBindDurations = TimingBuckets()
    private val latchDurations = TimingBuckets()
    private val glDrawDurations = TimingBuckets()
    private val eglSwapDurations = TimingBuckets()
    private val callbackDelays = TimingBuckets()
    private val glQueueDelays = TimingBuckets()

    /** Measures handler enqueue-to-run delay, not SurfaceFlinger presentation latency. */
    @Synchronized fun onGlQueueProbe(delayNs: Long) { glQueueDelays.record(delayNs) }

    @Synchronized fun onTextureLatched(nowNs: Long, latchDurationNs: Long = 0L, surfaceTimestampNs: Long = 0L,
                         eglBindNs: Long = 0L, callbackArrivalNs: Long = nowNs,
                         timestampEpoch: Long = 0L) {
        if (lastCallbackNs > 0 && callbackArrivalNs > lastCallbackNs) {
            callbackIntervals.record(callbackArrivalNs - lastCallbackNs)
            val gapMs = (callbackArrivalNs - lastCallbackNs) / 1_000_000L
            maxCallbackGapMs = maxOf(maxCallbackGapMs, gapMs)
            if (gapMs > 45) callbackGaps++
        }
        lastCallbackNs = callbackArrivalNs
        latched++
        val latchMs = latchDurationNs.coerceAtLeast(0L) / 1_000_000L
        latchDurations.record(latchDurationNs)
        eglBindDurations.record(eglBindNs)
        maxLatchMs = maxOf(maxLatchMs, latchMs)
        if (latchMs > 18L) slowLatches++
        // A seek or codec reset permits a new PTS origin. Preserve interval
        // statistics across camera edits and count epoch crossings separately.
        if (surfaceTimestampNs > 0 && lastTimestampEpoch != timestampEpoch) {
            if (lastSurfaceTimestampNs > 0) {
                timestampEpochTransitions++
                if (surfaceTimestampNs < lastSurfaceTimestampNs) crossEpochBacksteps++
            }
            lastSurfaceTimestampNs = 0
            lastTimestampEpoch = timestampEpoch
        }
        if (lastSurfaceTimestampNs > 0L && surfaceTimestampNs > 0L && surfaceTimestampNs < lastSurfaceTimestampNs) {
            surfaceTimestampRegressions++
            maxTimestampBackstepNs = maxOf(maxTimestampBackstepNs,lastSurfaceTimestampNs-surfaceTimestampNs)
        }
        if (lastSurfaceTimestampNs > 0L && surfaceTimestampNs > lastSurfaceTimestampNs) {
            textureTimestampIntervals.record(surfaceTimestampNs - lastSurfaceTimestampNs)
        }
        if (surfaceTimestampNs > 0L) lastSurfaceTimestampNs = surfaceTimestampNs
    }

    @Synchronized fun onDisplayFrame(frameTimeNs: Long, swapNs: Long, newVideo: Boolean,
                       drawNs: Long = 0L, callbackStartNs: Long = frameTimeNs) {
        if (lastVsyncNs > 0 && frameTimeNs > lastVsyncNs) allVsyncIntervals.record(frameTimeNs - lastVsyncNs)
        lastVsyncNs = frameTimeNs
        recordDrawCost(swapNs, drawNs)
        if (callbackStartNs >= frameTimeNs) {
            callbackDelays.record(callbackStartNs - frameTimeNs)
            maxVsyncCallbackDelayMs = maxOf(maxVsyncCallbackDelayMs,
                (callbackStartNs - frameTimeNs) / 1_000_000L)
        }
        if (!newVideo) { noNewVideoDraws++; return }
        if (lastPresentNs > 0 && frameTimeNs > lastPresentNs) {
            displayIntervals.record(frameTimeNs - lastPresentNs)
            val gapMs = (frameTimeNs - lastPresentNs) / 1_000_000L
            maxDisplayGapMs = maxOf(maxDisplayGapMs, gapMs)
            if (gapMs > 45) displayGaps++
        }
        lastPresentNs = frameTimeNs
        presented++
    }

    @Synchronized fun onPacingDeferred() { pacingDeferrals++ }

    /** Measure geometry cost separately from advancing video and display vsync. */
    @Synchronized fun onLayoutDraw(swapNs: Long, drawNs: Long) {
        recordDrawCost(swapNs, drawNs)
        noNewVideoDraws++
    }

    private fun recordDrawCost(swapNs: Long, drawNs: Long) {
        eglSwapDurations.record(swapNs)
        val swapMs = swapNs.coerceAtLeast(0L) / 1_000_000L
        maxSwapMs = maxOf(maxSwapMs, swapMs)
        if (swapMs > 18) slowSwaps++
        val drawMs = drawNs.coerceAtLeast(0L) / 1_000_000L
        glDrawDurations.record(drawNs)
        maxDrawMs = maxOf(maxDrawMs, drawMs)
        if (drawMs > 18L) slowDraws++
    }

    @Synchronized fun onDrawUnavailable() { unavailableDraws++ }

    @Synchronized fun snapshotAndReset(): Snapshot {
        val result = Snapshot(latched, presented, callbackGaps, displayGaps, slowSwaps,
            slowDraws, slowLatches, maxCallbackGapMs, maxDisplayGapMs, maxSwapMs,
            maxDrawMs, maxLatchMs, maxVsyncCallbackDelayMs, surfaceTimestampRegressions, maxTimestampBackstepNs,
            noNewVideoDraws, pacingDeferrals, callbackIntervals.snapshotAndReset(), textureTimestampIntervals.snapshotAndReset(),
            displayIntervals.snapshotAndReset(), allVsyncIntervals.snapshotAndReset(),
            eglBindDurations.snapshotAndReset(), latchDurations.snapshotAndReset(),
            glDrawDurations.snapshotAndReset(), eglSwapDurations.snapshotAndReset(),
            callbackDelays.snapshotAndReset(), glQueueDelays.snapshotAndReset(),
            unavailableDraws, timestampEpochTransitions, crossEpochBacksteps)
        // Retain timestamps so a boundary between windows does not hide a long stall.
        latched = 0; presented = 0; callbackGaps = 0; displayGaps = 0; slowSwaps = 0
        slowDraws = 0; slowLatches = 0
        noNewVideoDraws = 0
        pacingDeferrals = 0
        unavailableDraws = 0
        timestampEpochTransitions = 0; crossEpochBacksteps = 0
        maxCallbackGapMs = 0; maxDisplayGapMs = 0; maxSwapMs = 0
        maxDrawMs = 0; maxLatchMs = 0; maxVsyncCallbackDelayMs = 0; surfaceTimestampRegressions = 0; maxTimestampBackstepNs = 0L
        return result
    }

    @Synchronized fun reset() {
        lastCallbackNs = 0; lastPresentNs = 0; lastSurfaceTimestampNs = 0; lastVsyncNs = 0
        snapshotAndReset()
    }
}
