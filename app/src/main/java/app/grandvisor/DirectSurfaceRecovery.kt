package app.grandvisor

/** Main-looper watchdog for a valid direct target with playable video.
 * First-frame and sustained post-start output stalls share one retry per
 * surface generation. Counters describe codec output, never physical scanout.
 * Nonblocking BufferQueue refusals are deliberately NOT a recovery trigger. */
internal class DirectSurfaceRecovery {
    enum class Action { NONE, REBIND, FAILED }
    private var since = -1L
    private var attempted = false
    private var acknowledged = false
    private var terminal = false
    val hasAcknowledgedFrame: Boolean get() = acknowledged && !terminal
    private var previousRendered = -1
    private var previousPosition = -1L
    private var previousSample = -1L
    private var stalledSince = -1L
    private var stalledPosition = -1L
    private var samplePeriodMs = 1_000L
    private var firstSampleMs = -1L
    private var firstIntervals=0
    private var stalledSamples = 0
    private fun updateCadence(intervalMs: Long) {
        if (intervalMs in 500L..3_000L)
            samplePeriodMs = (samplePeriodMs * 3 + intervalMs) / 4
    }
    // Three observation intervals are required; bounds protect against bursts of
    // player events and against a sluggish main looper delaying recovery forever.
    internal fun observationBudgetMs(): Long = (samplePeriodMs * 3).coerceIn(1_500L, 6_000L)
    var stage = "AWAITING_FIRST_FRAME"
        private set
    fun newTarget() {
        since = -1L; attempted = false; acknowledged = false; terminal = false
        firstSampleMs = -1L; firstIntervals=0; samplePeriodMs = 1_000L
        resetProgress(); stage = "AWAITING_FIRST_FRAME"
    }
    fun resetProgress() {
        previousRendered = -1; previousPosition = -1L; previousSample = -1L
        stalledSince = -1L; stalledPosition = -1L; stalledSamples = 0
    }
    fun acknowledge() {
        acknowledged = true; since = -1L; firstSampleMs = -1L; firstIntervals=0; terminal = false; resetProgress()
        stage = "FIRST_FRAME_ACKNOWLEDGED"
    }
    private fun recover(nowMs:Long):Action {
        resetProgress()
        if (attempted) {
            if (terminal) return Action.NONE
            terminal = true
            return Action.FAILED
        }
        attempted = true
        acknowledged = false
        since = nowMs
        firstSampleMs = nowMs
        firstIntervals=0
        return Action.REBIND
    }
    fun observe(nowMs: Long, eligible: Boolean): Action {
        if (acknowledged || terminal || !eligible) { since = -1L; firstSampleMs = -1L; firstIntervals=0; return Action.NONE }
        val last = firstSampleMs
        if (since < 0L || last < 0L || nowMs < last || nowMs - last > 3_000L) {
            since = nowMs; firstSampleMs = nowMs; firstIntervals=0; return Action.NONE
        }
        if (nowMs - last < 500L) return Action.NONE
        updateCadence(nowMs - last)
        firstSampleMs = nowMs
        firstIntervals++
        if (firstIntervals<3||nowMs - since < observationBudgetMs()) return Action.NONE
        stage = "FIRST_FRAME_STALLED"
        return recover(nowMs)
    }
    /** Require continuous ready/playing/buffered samples, an advancing media
     * clock and a sustained gap relative to the observed sampling cadence. */
    fun observeProgress(nowMs:Long, eligible:Boolean, rendered:Int, positionMs:Long):Action {
        if (!acknowledged || terminal || !eligible || rendered<0 || positionMs<0L) {
            resetProgress()
            if(acknowledged&&!terminal)stage=if(!eligible)"NOT_ELIGIBLE" else "COUNTERS_UNAVAILABLE"
            return Action.NONE
        }
        val oldRendered=previousRendered
        val oldPosition=previousPosition
        val oldSample=previousSample
        // Events can call refresh multiple times within a single clock tick.
        if(oldSample>=0L && nowMs>=oldSample && nowMs-oldSample<500L) return Action.NONE
        previousRendered=rendered; previousPosition=positionMs; previousSample=nowMs
        if (oldSample<0L || nowMs<oldSample || nowMs-oldSample>3_000L ||
            rendered<oldRendered || positionMs<oldPosition) {
            stalledSince=-1L; stalledPosition=-1L; stalledSamples=0; stage="BASELINE"; return Action.NONE
        }
        updateCadence(nowMs-oldSample)
        if (rendered>oldRendered) {
            stalledSince=-1L; stalledPosition=-1L; stalledSamples=0; stage="CODEC_OUTPUT_PROGRESSING"; return Action.NONE
        }
        if (positionMs==oldPosition) {
            stalledSince=-1L; stalledPosition=-1L; stalledSamples=0; stage="CLOCK_NOT_ADVANCING"; return Action.NONE
        }
        if (stalledSince<0L) { stalledSince=oldSample; stalledPosition=oldPosition }
        stalledSamples++
        stage="CODEC_OUTPUT_GAP"
        val budget=observationBudgetMs()
        if (stalledSamples<3 || nowMs-stalledSince<budget || positionMs-stalledPosition<budget/2) return Action.NONE
        stage="SUSTAINED_CODEC_OUTPUT_STALL"
        return recover(nowMs)
    }
}

/** A SurfaceHolder may reuse the same Surface across generations. Destroying
 * the producer invalidates acknowledgement even before Surface.isValid flips. */
internal class DirectSurfaceEpoch {
    private var startedAtMs: Long? = null
    var generation:Long=0L
        private set
    val available: Boolean get() = startedAtMs != null
    /** attach() may observe a valid holder before its initial created callback.
     * A duplicate callback is not a new producer and must not erase its acknowledgement. */
    fun created(nowMs: Long): Boolean {
        if (available) return false
        startedAtMs = nowMs
        generation=Math.incrementExact(generation)
        return true
    }
    fun destroyed() {
        if(available)generation=Math.incrementExact(generation)
        startedAtMs = null
    }
    fun rebind(nowMs: Long) {
        if (available) {
            startedAtMs = nowMs
            generation=Math.incrementExact(generation)
        }
    }
    fun accepts(sameSurface: Boolean, renderTimeMs: Long): Boolean =
        sameSurface && startedAtMs?.let { renderTimeMs >= it } == true
}
