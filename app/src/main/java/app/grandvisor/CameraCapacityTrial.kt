package app.grandvisor

/**
 * Run only against a real, authorized composition. The caller provides a
 * measured count from the installed generation, never the number requested.
 * A changed source set, stale counter or discontinuity cannot pass a step.
 */
internal class CameraCapacityTrial(
    val ceiling: Int, startMs: Long, val output: MovingCameraPool.Output,
    val owner: Any, val epoch: Long, val contentId: Long, val sourceIds: List<Int>,
    val grid: FullGridExperiment.Plan? = null,
) {
    init { require(ceiling > 0 && (grid == null || grid.limit == ceiling)) }
    data class Evidence(
        val now: Long, val generation: Long, val moving270: Int, val frames: Int,
        val ptsUs: Long, val audioMs: Long, val drops: Int, val underruns: Long,
        val audioErrors: Long, val breaks: Long, val decoderEvents: Long, val trackEvents: Long,
        val frameRate: Double, val decoderCount: Int, val audible: Boolean,
        val drivers: Set<String> = emptySet(), val codedWidth: Int = 0, val codedHeight: Int = 0,
    )
    private var requestedAt = startMs
    private var armedUntil: Long? = null
    private var since: Evidence? = null
    private var prior: Evidence? = null
    private var baseline: Evidence? = null
    var best = 0
        private set
    val goal get() = if (best == 0) grid?.firstGoal ?: 1 else best + 1
    var verifiedDrivers: Set<String> = emptySet()
        private set
    val sampled get() = baseline != null
    val passedMs get() = lastHoldMs
    private var lastHoldMs = 0L
    private var lastRevision = -1L
    val stepAgeMs get() = (prior?.now ?: requestedAt) - requestedAt
    var result: String? = null
        private set
    private val obstacles = linkedMapOf<String,Int>()
    val diagnostics get() = obstacles.entries.joinToString(",") { "${it.key}=${it.value}" }
    fun blocked(stage: String) {
        if (result != null || measuring) return
        obstacles[stage] = (obstacles[stage] ?: 0) + 1
    }

    val timeoutReason get() = if (measuring || armedUntil != null) waitingFor else
        obstacles.maxByOrNull { it.value }?.key ?: waitingFor
    var waitingFor = "NO_VERIFIED_270P"
    val measuring get() = since != null

    fun finish(reason: String) {
        if (result == null) result = reason
    }

    // A scheduled cut has already passed admission. Give it its measured
    // runway once, then give verified motion its own uninterrupted hold.
    fun armed(now: Long, remainingMs: Long) {
        if (result != null || measuring || armedUntil != null || now < requestedAt || timedOut(now)) return
        armedUntil = now + remainingMs.coerceIn(0L, MAX_CUT_MS) + PRESENTATION_GRACE_MS
        waitingFor = "CUT_NOT_PRESENTED"
    }

    fun timedOut(now: Long): Boolean {
        val start = since?.now
        if (start != null) return now - start >= HOLD_MS + PRESENTATION_GRACE_MS
        return now - requestedAt >= TIMEOUT_MS && now >= (armedUntil ?: 0L)
    }

    fun sample(v: Evidence, fault: String? = null) {
        if (result != null) return
        val base = baseline ?: v.also { baseline = it }
        val old = prior
        prior = v
        val reason = when {
            v.decoderCount != 1 -> "DECODER_COUNT"
            !v.audible -> "PROGRAMME_AUDIO"
            v.frames < 0 || v.drops < 0 || v.audioMs < 0 || v.underruns < 0 || v.audioErrors < 0 ||
                v.breaks < 0 || v.decoderEvents < 0 || v.trackEvents < 0 -> "NO_COUNTERS"
            v.underruns != base.underruns || v.audioErrors != base.audioErrors -> "AUDIO"
            v.decoderEvents != base.decoderEvents || v.trackEvents != base.trackEvents -> "OWNER_CHANGED"
            v.breaks != base.breaks -> "PRESENTATION_GAP"
            v.drops != base.drops -> "FRAME_DROPS"
            old != null && v.now - old.now !in 1..1_500 -> "MISSING_SAMPLE"
            fault != null -> fault
            grid != null && old != null && (v.audioMs <= old.audioMs || v.frames <= old.frames) -> "PROGRAMME_STALLED"
            grid != null && v.moving270 == goal && (v.drivers.size != goal ||
                !grid.roster.containsAll(v.drivers)) -> "UNVERIFIED_ROSTER"
            else -> null
        }
        if (reason != null) return finish(reason)
        if (timedOut(v.now)) return finish(timeoutReason)
        val first = since
        if (first == null) {
            if (v.generation > 0 && v.moving270 == goal && v.ptsUs >= 0 &&
                v.frameRate.isFinite() && v.frameRate > 0) {
                if (grid != null && (v.generation == lastRevision ||
                        !v.drivers.containsAll(verifiedDrivers))) return finish("ROSTER_CHANGED")
                since = v
                waitingFor = "INCOMPLETE_HOLD"
            }
            return
        }
        if (v.generation != first.generation || v.moving270 != goal) return finish("PREVIEW_LOST")
        if (grid != null && (v.drivers != first.drivers || v.codedWidth != first.codedWidth ||
                v.codedHeight != first.codedHeight || v.frameRate != first.frameRate)) return finish("SOURCE_CHANGED")
        if (old == null || v.ptsUs <= old.ptsUs || v.frames <= old.frames || v.audioMs <= old.audioMs)
            return finish("CLOCK_STALLED")
        val elapsed = v.now-first.now
        if (elapsed < HOLD_MS) return
        if (v.frames-first.frames < v.frameRate*elapsed*0.9/1000 ||
            v.ptsUs-first.ptsUs < elapsed*900 || v.audioMs-first.audioMs < elapsed*0.9)
            return finish("BELOW_RATE")
        best = goal
        verifiedDrivers = v.drivers.toSet()
        lastRevision = v.generation
        lastHoldMs = elapsed
        obstacles.clear()
        requestedAt = v.now
        armedUntil = null
        since = null
        waitingFor = "NO_VERIFIED_270P"
        if (best == ceiling) finish(grid?.endReason(best) ?: "AVAILABLE_LIMIT")
    }

    companion object {
        const val HOLD_MS = 8_000L
        const val TIMEOUT_MS = 45_000L
        private const val MAX_CUT_MS = 8_000L
        private const val PRESENTATION_GRACE_MS = 2_000L
    }
}
