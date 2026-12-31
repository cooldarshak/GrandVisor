package app.grandvisor

/** Clear finite local archive only. All observations belong to real selected
 * Media3 child sources. Producer cost includes upstream fetch and composition,
 * even when Media3 subsequently reads a warm cache hit. Never discard samples. */
internal class ArchiveForwardBufferPolicy(private val guardInFlightService: Boolean = false) {
    enum class Lane { VIDEO, AUDIO, CAPTION }
    private companion object {
        val nextDiagnosticId = java.util.concurrent.atomic.AtomicLong()
    }
    private val diagnosticId = nextDiagnosticId.incrementAndGet()
    private class Samples {
        val load = LongArray(8)
        val media = LongArray(8)
        // Retain only eight scalar observation times, not any media payload.
        val observedMs = LongArray(8)
        val transferred = LongArray(8) { -1L }
        var count = 0
        var cursor = 0
        var lastMs = -1L
        fun add(loadMs: Long, mediaMs: Long, nowMs: Long, transferredBytes: Long = -1L) {
            load[cursor] = loadMs
            media[cursor] = mediaMs
            observedMs[cursor] = nowMs
            transferred[cursor] = transferredBytes.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: -1L
            cursor = (cursor + 1) % load.size
            count = minOf(count + 1, load.size)
            lastMs = nowMs
        }
        fun clear() { count = 0; cursor = 0; lastMs = -1 }
        fun ready(now: Long, requireFreshWindow: Boolean = false): Boolean =
            count >= 6 && now >= lastMs && now - lastMs <= 120_000 &&
                (!requireFreshWindow || (0 until count).all { observedMs[it] in 0..now && now - observedMs[it] <= 120_000 })
        fun maxMedia(): Long = (0 until count).maxOf { media[it] }
        fun largestTransfer(now: Long): Long? = if (ready(now, true) &&
            (0 until count).all { transferred[it] > 0L }) (0 until count).maxOf { transferred[it] } else null
        fun worstLoad(): Long = (0 until count).maxOf { load[it] }
        fun sustainable(speed: Float): Boolean = (0 until count).all { load[it] * speed < media[it] }
    }
    // Owned by the archive session, not by a player or a Media3 callback.
    class ProductionWindow {
        private val samples = Samples()
        @Volatile private var distantPressureAtMs = -1L
        fun noteDistantPressure(nowMs: Long) { distantPressureAtMs = nowMs }
        fun clearDistantPressure() { distantPressureAtMs = -1L }
        fun recentDistantPressure(nowMs: Long): Boolean {
            val at = distantPressureAtMs
            return at >= 0L && nowMs - at in 0L until 2_000L
        }
        @Synchronized fun record(loadMs: Long, mediaMs: Long, nowMs: Long) {
            if (loadMs !in 0..60_000 || mediaMs !in 500..15_000) samples.clear()
            else samples.add(loadMs.coerceAtLeast(1), mediaMs, nowMs)
        }
        @Synchronized fun reset() {
            samples.clear()
            clearDistantPressure()
        }
        @Synchronized fun cost(now: Long, speed: Float, requireFreshWindow: Boolean = false): Long? =
            if (samples.ready(now, requireFreshWindow) && samples.sustainable(speed)) samples.worstLoad() else null
    }
    /** Scalar selected-child state from the actual playback-looper scheduler.
     * One epoch per selected composite; stale retired composites cannot write.
     * This is NOT a byte reservation: unknown pending bytes remain unknown. */
    class SchedulerWindow {
        private var epoch = 0L
        private var observed = -1L
        private var present = 0
        private var loading = 0
        @Synchronized fun begin(): Long {
            observed = -1L; present = 0; loading = 0
            return ++epoch
        }
        @Synchronized fun observe(owner: Long, now: Long, selected: Int, active: Int) {
            if (owner != epoch) return
            observed = now
            present = selected
            loading = active
        }
        @Synchronized fun agrees(now: Long, selected: Int, active: Int): Boolean =
            observed >= 0L && now >= observed && now - observed <= 2_000L &&
                present == selected && loading == active
        @Synchronized fun fields(): String =
            "schedulerEpoch=$epoch schedulerObservedMs=$observed schedulerSelectedMask=$present schedulerLoadingMask=$loading"
    }
    private var scheduler: SchedulerWindow? = null
    private fun schedulerAgrees(now: Long): Boolean {
        val selected = if (captionChild > 0) 7 else 3
        var active = 0
        if (scheduler == null) return true
        for (task in pending.values) {
            val bit = 1 shl task.lane.ordinal
            // One boolean child loader cannot prove two concurrent tasks.
            if (active and bit != 0) return false
            active = active or bit
        }
        return scheduler?.agrees(now,selected,active) == true
    }

    private val video = Samples()
    private val audio = Samples()
    private val caption = Samples()
    private var eligible = false
    private var audioChild = -1
    private var captionChild = -1
    private var production: ProductionWindow? = null
    private var generation = 0L
    private var editingUntilMs = -1L
    private var programmeRecovery: ProgrammeRecovery? = null

    @Synchronized fun bindProgrammeRecovery(recovery: ProgrammeRecovery) {
        programmeRecovery = recovery
    }

    // Media3 may otherwise fetch 50 seconds of the old layout while an edit
    // is preparing. A fresh request can extend the lease, never a loader poll.
    @Synchronized fun beginCameraEdit(nowMs: Long) {
        if (eligible && programmeRecovery?.active(nowMs) != true && nowMs in 0..Long.MAX_VALUE - 2_500L)
            editingUntilMs = nowMs + 2_500L
    }

    @Synchronized fun endCameraEdit() { editingUntilMs = -1L }

    // The buffer is Media3's minimum across selected children. Do not use a
    // video-only queue estimate to infer audio protection. Keep over twelve
    // seconds after a full hold and never interfere with a pending load or a seek.
    enum class HoldReason { CAMERA_EDIT, DISTANT_SOURCE_PRESSURE }
    fun deferDistantLoad(nowMs: Long, bufferedUs: Long, speed: Float): Boolean =
        distantLoadHold(nowMs,bufferedUs,speed)!=null

    @Synchronized fun distantLoadHold(nowMs: Long, bufferedUs: Long, speed: Float): HoldReason? {
        if (!eligible || programmeRecovery?.active(nowMs) == true || nowMs<0 || speed!=1f || bufferedUs<15_000_000L || audioChild<=0 ||
            !pendingInventoryComplete || pending.isNotEmpty()) return null
        val reason = when {
            editingUntilMs-nowMs in 1L..2_500L -> HoldReason.CAMERA_EDIT
            // Don't let an idle loader immediately reopen a distant cache
            // miss rejected by the prefetch worker. Require fresh, independent
            // confirmation of all selected children, including audio. A poll
            // never extends the interval. A drained buffer releases at once.
            scheduler!=null && bufferedUs>=20_000_000L &&
                production?.recentDistantPressure(nowMs)==true -> HoldReason.DISTANT_SOURCE_PRESSURE
            else -> return null
        }
        return if (schedulerAgrees(nowMs)) reason else null
    }

    private data class Pending(val generation: Long, val lane: Lane, val startedMs: Long?,
                               val requestedBytes: Long?)
    private val pending = LinkedHashMap<Long, Pending>()
    private var pendingInventoryComplete = true
    /** Call only for active diagnostics, on either Media3's playback or app looper.
     * Identity is process-local; pending count is observed callbacks, not allocator
     * ownership or a forecast of outstanding bytes. */
    @Synchronized fun diagnosticFields(): String =
        "policyId=$diagnosticId generation=$generation eligible=$eligible inFlightGuard=$guardInFlightService " +
            "audioChild=$audioChild captionChild=$captionChild observedPending=${pending.size} " +
            (scheduler?.fields() ?: "schedulerScope=UNOBSERVED")
    @Synchronized fun bindProduction(window: ProductionWindow, schedulerWindow: SchedulerWindow? = null) {
        production = window
        scheduler = schedulerWindow
        reset(false)
    }
    /** Video bytes changed at a verified boundary within the same MediaPeriod.
     * Its audio/video ranges and outstanding load receipts still apply. */
    @Synchronized fun retargetProduction(window: ProductionWindow) {
        production = window
        window.clearDistantPressure()
        endCameraEdit()
    }
    /** Retire a session-owned production observer only on source ownership
     * retirement, not when changing its captions or selected audio lane. */
    @Synchronized fun unbindProduction() {
        production = null
        scheduler = null
        reset(false)
    }
    @Synchronized fun select(enabled: Boolean, audioIndex: Int, captionIndex: Int) {
        if (eligible == enabled && audioChild == audioIndex && captionChild == captionIndex) return
        audioChild = audioIndex
        captionChild = captionIndex
        reset(enabled)
    }
    @Synchronized fun reset(enabled: Boolean = eligible) {
        eligible = enabled
        production?.clearDistantPressure()
        endCameraEdit()
        generation++
        pending.clear()
        pendingInventoryComplete = true
        video.clear(); audio.clear(); caption.clear()
        if (!enabled) { audioChild = -1; captionChild = -1 }
    }
    // Internal safety invalidation is not a source/seek lifecycle reset.
    // If it drops outstanding task identities, clean future completions
    // cannot establish exact inventory until the next explicit reset.
    private fun invalidateHistory(unknownTask: Boolean = false) {
        val complete = pendingInventoryComplete && pending.isEmpty() && !unknownTask
        reset()
        pendingInventoryComplete = complete
    }
    @Synchronized fun startChild(taskId: Long, child: Int, retryCount: Int = 0, startedMs: Long? = null,
                                 requestedBytes: Long? = null) {
        val lane = when {
            child == 0 -> Lane.VIDEO
            child > 0 && child == audioChild -> Lane.AUDIO
            child > 0 && child == captionChild -> Lane.CAPTION
            else -> return
        }
        if (!eligible) return
        // Media3 1.11.1 reports every retry start. A successful retry is
        // not a clean delivery observation; require fresh selected loads.
        if (retryCount != 0) { invalidateHistory(unknownTask = true); return }
        start(taskId, lane, startedMs, requestedBytes)
    }
    @Synchronized fun start(taskId: Long, lane: Lane, startedMs: Long? = null, requestedBytes: Long? = null) {
        if (!eligible) return
        if (guardInFlightService && (pending.size >= 128 || pending.containsKey(taskId))) {
            // A collision/overflow destroys exact task identity. Clearing history
            // alone must not allow requalification while a discarded task can
            // still be in flight. Wait for an explicit lifecycle reset.
            invalidateHistory(unknownTask = true)
            return
        }
        if (pending.containsKey(taskId)) pendingInventoryComplete = false
        if (pending.size >= 128) {
            pendingInventoryComplete = false
            pending.remove(pending.keys.first())
        }
        pending[taskId] = Pending(generation, lane, startedMs,
            requestedBytes?.takeIf { it in 1..Int.MAX_VALUE.toLong() })
    }
    @Synchronized fun cancel(taskId: Long) { pending.remove(taskId) }
    @Synchronized fun failure(taskId: Long) {
        if (pending.remove(taskId) != null) invalidateHistory(unknownTask = true)
    }
    @Synchronized fun complete(taskId: Long, loadMs: Long, mediaMs: Long, nowMs: Long,
                               transferredBytes: Long = -1L) {
        val owner = pending.remove(taskId) ?: return
        if (!eligible || owner.generation != generation) return
        if (loadMs !in 0..60_000 || mediaMs !in 500..15_000 || nowMs < 0) {
            invalidateHistory(); return
        }
        val samples = when (owner.lane) {
            Lane.VIDEO -> video
            Lane.AUDIO -> audio
            Lane.CAPTION -> caption
        }
        samples.add(loadMs.coerceAtLeast(1), mediaMs, nowMs, transferredBytes)
    }
    data class TransferForecast(val pending: Long, val next: Long, val declaredPending: Long? = null)

    /** Observed full-segment transfer estimates, NOT exact scheduler reservations,
     * SampleQueue ownership, or a bound on future data. Pending tasks and next
     * idle selected lanes are disjoint. Never add either to active allocator
     * bytes, since a partially read segment may already occupy those blocks.
     * Missing timestamps, bytes, selection or a stale window yield unknown. */
    @Synchronized fun transferForecast(now: Long): TransferForecast? {
        if (!eligible || !pendingInventoryComplete || audioChild <= 0 || now < 0L || !schedulerAgrees(now)) return null
        var pendingBytes = 0L
        var nextBytes = 0L
        for (lane in Lane.entries) {
            if (lane == Lane.CAPTION && captionChild <= 0) continue
            val samples = when (lane) { Lane.VIDEO -> video; Lane.AUDIO -> audio; Lane.CAPTION -> caption }
            val size = samples.largestTransfer(now) ?: return null
            val count = pending.values.count { it.lane == lane && it.generation == generation }
            if (pending.values.any { it.lane == lane && (it.startedMs == null || it.startedMs !in 0..now ||
                    now - it.startedMs > 120_000L) }) return null
            if (count == 0) nextBytes += size else pendingBytes += size * count
        }
        // DataSpec.length is a declared total request range, NOT bytes
        // remaining, active SampleQueue allocation or future reservation.
        val declared = if (pending.values.all { it.requestedBytes != null })
            pending.values.sumOf { requireNotNull(it.requestedBytes) } else null
        return TransferForecast(pendingBytes, nextBytes, declared)
    }
    data class Target(val lowUs: Long, val highUs: Long, val generation: Long)
    @Synchronized fun target(nowMs: Long, speed: Float): Target? =
        targetInternal(nowMs, speed, guardInFlightService, guardInFlightService)

    /** Optional upstream prefetch may be deferred only on fresh selected-lane
     * evidence. Do not mutate the existing Media3 loading decision or history
     * from this stricter observation. Unknown/slow pending work restores the
     * existing optional work allowance, not a stricter playback cap. */
    @Synchronized fun optionalTarget(nowMs: Long, speed: Float): Target? =
        if (!pendingInventoryComplete || audioChild <= 0) null
        else targetInternal(nowMs, speed, true, false)

    private fun targetInternal(nowMs: Long, speed: Float, strict: Boolean, resetOnOverrun: Boolean): Target? {
        if (!eligible || programmeRecovery?.active(nowMs) == true ||
            (strict && (!pendingInventoryComplete || !schedulerAgrees(nowMs))) || !speed.isFinite() || speed !in 0.5f..1.5f ||
            !video.ready(nowMs, true) || !audio.ready(nowMs, true) ||
            !video.sustainable(speed) || !audio.sustainable(speed)) return null
        // The real Media3 scheduler can start an unbounded HTTP request.
        // Without a declared range, do not promote a guarded hold from
        // historical completed transfer sizes. Baseline policy unchanged.
        if (strict && scheduler != null && pending.values.any { it.requestedBytes == null }) return null
        val producer = production?.cost(nowMs, speed, true) ?: return null
        val hasCaption = captionChild > 0
        if (hasCaption && (!caption.ready(nowMs, true) || !caption.sustainable(speed))) return null
        // An observed in-flight service overrun invalidates the historical
        // qualification, never the delegate's mandatory loading decision.
        if (strict && pending.values.any { task ->
                val started = task.startedMs
                val bound = when (task.lane) {
                    Lane.VIDEO -> maxOf(producer, video.worstLoad())
                    Lane.AUDIO -> audio.worstLoad()
                    Lane.CAPTION -> if (hasCaption) caption.worstLoad() else 0L
                }
                started == null || started < 0L || nowMs < started || nowMs - started > bound
            }) {
            if (resetOnOverrun) invalidateHistory()
            return null
        }
        val segment = maxOf(video.maxMedia(), audio.maxMedia(), if (hasCaption) caption.maxMedia() else 0L)
        // A cached Media3 read cannot hide slow upstream production.
        // Keep three segments + two worst serial service intervals, never
        // below 25s (observed 5.76s groups). Sparse/unknown captions fail open.
        val service = kotlin.math.ceil((maxOf(producer, video.worstLoad()) + audio.worstLoad() +
            if (hasCaption) caption.worstLoad() else 0L) * speed.toDouble()).toLong()
        val high = maxOf(25_000L, 3 * segment + 2 * service)
        if (high >= 50_000) return null
        val low = maxOf(2 * segment + 2 * service, high - segment, 5_000L)
        return Target(low.coerceAtMost(high - 1) * 1000, high * 1000, generation)
    }
}
