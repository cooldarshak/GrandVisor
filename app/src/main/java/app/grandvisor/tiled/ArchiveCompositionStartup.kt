package app.grandvisor.tiled

/** Preserve an already visible picture. Build 910 proved that a cold,
 * unrendered phone fallback also competes with Rust proof/decoder ownership. */
internal fun deferColdArchiveFallback(nativeRequested: Boolean,
                                      replacing: Boolean, casting: Boolean, rendered: Boolean, visibleSurvivor: Boolean = false): Boolean =
    nativeRequested && !replacing && !casting && !rendered && !visibleSurvivor

/** Select the original audible feed before opening any optional offer. */
internal fun <T> archiveStartupProgramme(feeds: List<T>, savedProgramme: T?, isDefault: (T) -> Boolean): T? =
    savedProgramme?.takeIf { it in feeds } ?: feeds.firstOrNull(isDefault) ?: feeds.firstOrNull()

/** Optional camera work starts only after the programme has a frame on the
 * chosen output, its audio owner is ready, and it has a refill margin. */
internal fun archiveStartupCanRestoreCameras(outputReady: Boolean, programmeReady: Boolean,
                                              decoders: Int, bufferedMs: Long, speed: Float): Boolean =
    outputReady && programmeReady && decoders == 1 && speed.isFinite() && speed > 0f &&
        bufferedMs >= app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS * maxOf(1.0, speed.toDouble())

/** A progressive reader can replace a whole parent. Internal IDRs require
 * the complete parent's independently indexed byte ranges. */
internal fun progressiveMovingParentEligible(clock: ArchiveStartupClock, startUs: Long, endUs: Long,
                                             preparedLate: Boolean = false): Boolean =
    progressiveMovingParentBlock(clock, startUs, endUs, preparedLate) == null

internal fun progressiveMovingParentBlock(clock: ArchiveStartupClock, startUs: Long, endUs: Long,
                                          preparedLate: Boolean = false): String? {
    // A whole progressive resource hides its inner entry points from the
    // next edit and has no inspectable previous GOP for the current edit.
    if (clock.previousKeyframeTrial) return "INDEXED_TRIAL"
    if (!clock.upcomingCameraChange || !clock.advancing || clock.speed != 1f ||
        clock.positionMs < 0L || clock.rendererReadUs < 0L || endUs <= startUs) return "CLOCK"
    val remainingUs = startUs - ArchiveTimelineSearch.msToUs(clock.positionMs)
    val floor = app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS
    return when {
        !ArchiveCameraChange.unread(startUs, clock.rendererReadUs) -> "RENDERER_READ"
        startUs <= clock.reservedThroughUs -> "PARENT_RESERVED"
        startUs !in clock.queuedParentsUs -> "PARENT_NOT_QUEUED"
        remainingUs <= ArchiveCameraChange.indexedLeadUs(clock.speed, preparedLate) -> "PARENT_TOO_CLOSE"
        (clock.programmeBufferMs ?: 0L) < (endUs - startUs) / 1_000L + 2 * floor -> "PROGRAMME_RESERVE"
        else -> null
    }
}

/** Superseding network/preflight is safe while the exact old video
 * owner still holds the sole decoder. Once handoff or release starts, the
 * existing retirement/rollback transaction must finish instead. */
internal fun retainIncumbentDuringSupersession(
    exactInstalledOwner:Boolean, rendered:Boolean, ownerDecoders:Int, totalDecoders:Int,
    handoffStarted:Boolean, releaseStarted:Boolean,
):Boolean = exactInstalledOwner && rendered && ownerDecoders == 1 && totalDecoders == 1 &&
    !handoffStarted && !releaseStarted

/** A visible, advancing fallback can cover one current-segment warmup.
 * Cold starts and existing composition/Cast owners never do speculative work.
 * The final frozen playhead is still authoritative. */
internal fun shouldWarmArchiveHandoff(rendered: Boolean, advancing: Boolean,
    replacing: Boolean, casting: Boolean, initialSegment: Int, currentSegment: Int): Boolean =
    rendered && advancing && !replacing && !casting &&
        initialSegment >= 0 && currentSegment >= 0 && initialSegment != currentSegment

/** An optional synchronous warm-up is worthwhile only when its estimated
 * completion precedes the next segment boundary. The final frozen lease still
 * determines the exact handoff position; never skip or rewind source video. */
internal fun archiveWarmupFits(remainingMediaMs: Long, measuredProducerMs: Long,
                               speed: Float, alreadyCached: Boolean): Boolean {
    if (alreadyCached) return true
    if (remainingMediaMs <= 0L || measuredProducerMs <= 0L ||
        !speed.isFinite() || speed <= 0f) return false
    val wallBudget = remainingMediaMs.toDouble() / speed
    // Reserve 25% of the observed producer time for download variation and
    // decoder ownership work; derive the budget from real measured work.
    return measuredProducerMs * 1.25 < wallBudget
}

/** After pausing an incumbent the exact frozen position may be in the
 * next group. Only already-retained/cache-owned proof is permitted here.
 * Never use a previous forecast to jump or perform a frozen network fetch. */
internal fun frozenArchiveHandoffPosition(actualPositionMs:Long,
    retainExactCached:(Long)->Boolean):Long? =
    actualPositionMs.takeIf { it>=0 && retainExactCached(it) }

/** Immutable main-looper clock observation; no player access from capture I/O. */
internal data class ArchiveStartupClock(
    val positionMs: Long, val speed: Float, val advancing: Boolean,
    val upcomingCameraChange: Boolean = false,
    val queuedCutsUs: List<Long> = emptyList(),
    val recentReadMs: Long = 0,
    val programmeBufferMs: Long? = null,
    val incumbentLabels: Set<String> = emptySet(),
    val rendererReadUs: Long = -1L,
    val queuedParentsUs: List<Long> = emptyList(),
    val programmeFrameRate: Double? = null,
    val coldLocalStart: Boolean = false,
    val pendingParentDeadlineMs: Long = 0L,
    val previousKeyframeTrial: Boolean = false,
    val reservedThroughUs: Long = -1L,
    val ordinaryRecovery: Boolean = false,
    val decision: app.grandvisor.CameraDecision.Snapshot? = null,
)

/** A streamed parent is indivisible. If its first timestamp is likely
 * to pass during the read, keep the same request indexable through its
 * remaining IDRs. This decides the resource form only, never a cut. */
internal fun preferCompleteCameraEdit(clock: ArchiveStartupClock, labels: List<String>, startUs: Long): Boolean {
    if (!clock.upcomingCameraChange || !clock.advancing || clock.speed != 1f ||
        clock.positionMs < 0L || clock.incumbentLabels.isEmpty() || startUs !in clock.queuedParentsUs) return false
    val incoming = labels.count { it !in clock.incumbentLabels }
    // #199 intent 58 had two complete incoming bodies and a third still
    // streaming. The transient tail proof passed during capture but failed
    // at handoff, leaving no independent fallback. Keep the ordinary index
    // for batches, including replacements with unchanged total feed count.
    if (incoming > 1) return true
    // Intent 19 lost an entire 5760 ms parent after a 977 ms read on
    // a 949 ms runway. A recent fast programme read is a poor estimate
    // of the first transfer from a different camera. Keep inner IDRs.
    val remainingUs = startUs - ArchiveTimelineSearch.msToUs(clock.positionMs)
    return incoming == 1 && clock.ordinaryRecovery && clock.programmeFrameRate == 50.0 &&
        remainingUs in 1..1_100_000L && clock.rendererReadUs >= 0L &&
        (clock.programmeBufferMs ?: 0L) >= 12_000L
}

internal fun protectInnerCameraCuts(clock: ArchiveStartupClock, startUs: Long, endUs: Long): Boolean {
    if (!clock.upcomingCameraChange || !clock.advancing || clock.speed != 1f ||
        clock.positionMs < 0 || clock.rendererReadUs < 0 || startUs !in clock.queuedParentsUs ||
        clock.recentReadMs <= 0 || startUs <= clock.reservedThroughUs) return false
    val position = ArchiveTimelineSearch.msToUs(clock.positionMs)
    val fence = ArchiveCameraChange.switchFenceUs(position, clock.speed, clock.rendererReadUs)
    if (clock.queuedCutsUs.none { it > maxOf(startUs, fence) && it < endUs }) return false
    // Estimate against the renderer as well as the playhead. In #175
    // group 255 only 300 ms of unread data remained with a 2310 ms read.
    return (startUs - fence) / 1_000L <= clock.recentReadMs.coerceAtMost(6_000L) + 100L
}

/** A missed probe may finish in the shared fragment cache as the next
 * parent is being verified. A local index can rescue an earlier cut
 * without re-opening the network or replacing an active prefix reader. */
internal fun reclaimPriorIndex(clock: ArchiveStartupClock, startUs: Long, endUs: Long): Boolean {
    if (!clock.ordinaryRecovery || !clock.upcomingCameraChange || !clock.advancing ||
        clock.speed != 1f || clock.positionMs < 0 || clock.rendererReadUs < 0 ||
        clock.programmeFrameRate != 50.0 || endUs !in clock.queuedParentsUs ||
        endUs - startUs !in 1L..6_000_000L || (clock.programmeBufferMs ?: 0L) < 12_100L) return false
    val fence = maxOf(startUs, clock.reservedThroughUs, ArchiveCameraChange.switchFenceUs(
        ArchiveTimelineSearch.msToUs(clock.positionMs), clock.speed, clock.rendererReadUs))
    return clock.queuedCutsUs.any { it > fence + 85_000L && it < endUs }
}

/** A complete resource preserves the next edit's inner cuts. For regular
 * edits choose it only if the incoming lanes and programme have a measured
 * transfer window, with separate margins for transfer variance and arming.
 * The actual proof and renderer fence stay authoritative. */
internal fun preferIndexedCameraParent(clock: ArchiveStartupClock, startUs: Long, endUs: Long,
                                      labels: List<String>): Boolean {
    val additions = labels.size - clock.incumbentLabels.size
    val pair = additions == 2 && clock.ordinaryRecovery && clock.programmeFrameRate == 50.0 &&
        labels.size <= HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS
    if (!clock.upcomingCameraChange || !clock.advancing || clock.speed != 1f ||
        clock.positionMs < 0 || clock.recentReadMs !in 1..4_000 ||
        (clock.programmeBufferMs ?: 0L) < 12_000L || startUs !in clock.queuedParentsUs ||
        clock.incumbentLabels.isEmpty() || (additions != 1 && !pair) ||
        labels.distinct().size != labels.size ||
        !labels.containsAll(clock.incumbentLabels) ||
        clock.queuedCutsUs.none { it > startUs && it < endUs }) return false
    val runwayMs = startUs / 1000L - clock.positionMs
    // Count both transfers even if the worker budget permits overlap.
    val transferMs = maxOf(700L, (clock.recentReadMs * 5L + 3) / 4) * additions
    return runwayMs >= transferMs + 100L + ArchiveCameraChange.QUEUE_LEAD_MS
}

/** A previous early swap can reserve the final GOP of the preceding parent.
 * The same group then remains the only useful lookback even while the playhead
 * is still completing the earlier swap. Never fetch two groups back. */
private fun previousParentRunwayUs(cutUs: Long, reservedThroughUs: Long): Long =
    if (reservedThroughUs >= 0L && cutUs - reservedThroughUs == 1_920_000L) 3_840_000L else 2_520_000L

/** #199 groups 270 and 305 were checked 10 and 572 ms before the
 * lookback window opened. Permit the ordinary probe watcher to reconsider
 * this same parent once. This is not permission to read or extend a probe. */
internal fun priorWindowOpensInUs(clock: ArchiveStartupClock, cutUs: Long): Long? {
    if (!clock.ordinaryRecovery || !clock.upcomingCameraChange || !clock.advancing ||
        clock.speed != 1f || clock.programmeFrameRate != 50.0 || clock.positionMs < 0L ||
        clock.rendererReadUs < 0L || cutUs <= clock.reservedThroughUs ||
        cutUs !in clock.queuedParentsUs || (clock.programmeBufferMs ?: 0L) < 12_700L) return null
    val lead = cutUs - ArchiveTimelineSearch.msToUs(clock.positionMs)
    val opens = lead - previousParentRunwayUs(cutUs, clock.reservedThroughUs)
    return opens.takeIf { it in 1L..600_000L && cutUs - clock.rendererReadUs >= it + 300_000L }
}

/** A cache-only two-feed proof took ~120 ms in #199. Spend additional
 * CPU time only after the socket wait ends and the exact successor is
 * retained. This never increases the download or combined wait deadline. */
internal fun priorLocalProofMs(clock: ArchiveStartupClock, cutUs: Long, lanes: Int,
                               heatOk: Boolean, programmeReads: Int): Long {
    val base = priorCompletionBudgetMs(clock, cutUs, heatOk, programmeReads, pinnedLocalOnly = true)
    if (base != 85L || lanes != 2 || !clock.ordinaryRecovery ||
        (clock.programmeBufferMs ?: 0L) < 18_000L || cutUs / 1_000L - clock.positionMs < 900L ||
        cutUs - clock.rendererReadUs < 350_000L) return base
    return minOf(140L, cutUs / 1_000L - clock.positionMs - ArchiveCameraChange.PINNED_IDR_LEAD_US / 1_000L - 115L,
        (cutUs - clock.rendererReadUs - ArchiveCameraChange.UNREAD_MARGIN_US) / 1_000L - 90L)
}

/** One optional read at the selected onboard rung may overlap the successor.
 * The prior uses the identical rendition, byte cap and body reservation. Every
 * incumbent and any second new onboard must be resident. No programme
 * re-fetch. This is permission to prepare, never to render. */
internal fun priorCameraLane(clock: ArchiveStartupClock, cutUs: Long, labels: List<String>,
                             heights: List<Int?>, resident: Set<Int>, heat: Int, programmeReads: Int): Int? {
    if (!(clock.previousKeyframeTrial || clock.ordinaryRecovery) || !clock.upcomingCameraChange || !clock.advancing ||
        clock.speed != 1f || clock.programmeFrameRate != 50.0 || clock.positionMs < 0 ||
        clock.rendererReadUs < 0 || cutUs !in clock.queuedParentsUs || cutUs <= clock.reservedThroughUs ||
        (clock.programmeBufferMs ?: 0) < 12_000L || heat !in 0..2 || programmeReads != 0 ||
        clock.incumbentLabels.isEmpty() || labels.size != heights.size ||
        labels.distinct().size != labels.size || !labels.containsAll(clock.incumbentLabels)) return null
    val deadline = cutUs - ArchiveTimelineSearch.msToUs(clock.positionMs)
    if (deadline !in 600_000L..previousParentRunwayUs(cutUs, clock.reservedThroughUs) ||
        cutUs - clock.rendererReadUs < 300_000L) return null
    val incoming = labels.indices.filter { labels[it] !in clock.incumbentLabels }
    if (incoming.size != 1 && !(clock.ordinaryRecovery && labels.size <= HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS &&
            incoming.size == 2)) return null
    return incoming.firstOrNull { lane ->
        app.grandvisor.CameraDemand.smallCameraRung(heights[lane]) &&
            labels.indices.all { it == lane || it in resident }
    }
}

/** Authority for one local-only predecessor index. During preflight the
 * streaming successor has not even opened yet. The only permissible write
 * at that point is into an empty, private candidate. Once a fallback exists
 * it must remain resident. Neither path grants a splice or a network read. */
internal class CameraPriorIndex(
    val group: Int, val epoch: Long, val beforeSuccessor: Int?, val network: Any?,
) {
    fun canStore(number: Int, currentEpoch: Long, currentNetwork: Any?, prepared: Int?,
                 retained: Boolean, privateCandidate: Boolean, entries: Int, bytes: Long, size: Long): Boolean {
        if (group < 0 || group != number || epoch != currentEpoch ||
            entries !in 0 until ArchiveBufferPolicy.RETAINED_SEGMENTS ||
            size !in 1L..ArchiveBufferPolicy.MAX_RETAINED_MEDIA_BYTES ||
            bytes !in 0L..(ArchiveBufferPolicy.MAX_RETAINED_MEDIA_BYTES - size)) return false
        if (beforeSuccessor == null) return prepared != null && group < prepared && retained
        return beforeSuccessor > 0 && beforeSuccessor - 1 == group && prepared == null &&
            network != null && network == currentNetwork && privateCandidate && entries == 0 && bytes == 0L
    }
}

/** Budget on the candidate's preparation worker, never the Media3 loader.
 * Leave the full normal queue lead plus 115 ms dispatch margin and 85 ms
 * for local proof. The renderer watermark and programme reserve can veto
 * the wait independently of playhead time. */
internal fun priorPublisherBudgetMs(base:Long, observed:Boolean, runwayMs:Long,
                                    unreadUs:Long, reserveMs:Long):Long =
    if (observed && base==205L && runwayMs>=1600L && unreadUs>=1_300_000L && reserveMs>=18_000L)
        325L else base

internal fun priorCompletionBudgetMs(clock: ArchiveStartupClock, cutUs: Long, heatOk: Boolean,
                                     programmeReads: Int, pinnedLocalOnly: Boolean = false,
                                     deferredByProgramme: Boolean = false): Long {
    if (!heatOk || programmeReads != 0 || clock.speed != 1f || !clock.advancing ||
        !clock.upcomingCameraChange || !(clock.previousKeyframeTrial || clock.ordinaryRecovery) ||
        clock.programmeFrameRate != 50.0 || clock.positionMs < 0L || clock.rendererReadUs < 0L ||
        cutUs <= clock.reservedThroughUs || cutUs !in clock.queuedParentsUs) return 0
    val reserve = clock.programmeBufferMs ?: return 0L
    val runway = cutUs / 1_000L - clock.positionMs
    if (reserve < 12_000L || runway > previousParentRunwayUs(cutUs, clock.reservedThroughUs) / 1_000L &&
        !(pinnedLocalOnly && runway <= 6_000L && reclaimPriorIndex(clock, cutUs - 6_000_000L, cutUs))) return 0
    // No socket wait for a completed lookback. A pinned parent may use the
    // existing short dispatch margin, reserving the renderer's unread lead
    // independently. The actual queue and lease are checked again at arm.
    if (pinnedLocalOnly) {
        val local = minOf(85L, runway - ArchiveCameraChange.PINNED_IDR_LEAD_US / 1_000L - 115L,
            (cutUs - clock.rendererReadUs - ArchiveCameraChange.UNREAD_MARGIN_US) / 1_000L - 90L,
            reserve - 12_000L)
        return local.takeIf { it >= 25L } ?: 0L
    }
    if (runway < 550L || cutUs - clock.rendererReadUs < 300_000L) return 0
    val slack = minOf(runway - 550L, (cutUs - clock.rendererReadUs) / 1_000L - 300L,
        reserve - 12_000L)
    // A consecutive edit can lose its first transfer window to programme
    // demand. Only a genuinely deferred read with over a second of spare
    // renderer lead can recover a further 120 ms. Never start a late read.
    val deferred = deferredByProgramme && clock.reservedThroughUs >= 0L &&
        cutUs - clock.reservedThroughUs == 1_920_000L && runway >= 1_700L &&
        cutUs - clock.rendererReadUs >= 1_300_000L && reserve >= 18_000L
    return 85L + slack.coerceIn(0L, if (deferred) 240L else 120L)
}

/** One non-renewable completion grace for the exact previous-group transfer.
 * The caller has sampled a new owner clock and observed recent body bytes.
 * Retain the ordinary renderer, reserve and proof margins independently. */
internal fun priorBodyGraceMs(originalBudgetMs: Long, elapsedMs: Long, freshBudgetMs: Long,
                              advancingBody: Boolean): Long {
    if (!advancingBody || originalBudgetMs !in 86L..325L || freshBudgetMs !in 86L..325L ||
        elapsedMs !in (originalBudgetMs - 85L)..originalBudgetMs) return 0L
    return minOf(80L, originalBudgetMs + 80L - elapsedMs - 85L, freshBudgetMs - 85L).coerceAtLeast(0L)
}

/** The starting fragment's tail may not cover Media3's buffer floor. */
internal fun archiveColdStartupSuccessor(current: Int, last: Int, remainingUs: Long, speed: Float): Int? {
    if (current !in 0 until last || remainingUs <= 0 || !speed.isFinite() || speed <= 0f) return null
    val floorUs = app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS * 1_000.0 * speed
    return (current + 1).takeIf { remainingUs < floorUs }
}

/** Predict at most one following group. This is a prefetch hint, never a seek
 * or a permission to publish a group at a different media position. */
internal fun archiveStartupWarmCandidate(current: Int, last: Int, remainingMediaMs: Long,
    nextDurationMs: Long, producerMs: Long, speed: Float, currentCached: Boolean): Int? {
    if (current < 0 || last < current || remainingMediaMs < 0 || producerMs <= 0 ||
        !speed.isFinite() || speed <= 0f) return null
    if (!currentCached && archiveWarmupFits(remainingMediaMs, producerMs, speed, false)) return current
    // If the current group is likely to be obsolete, warm its successor only
    // if it is expected to remain useful when production finishes.
    if (current == last || nextDurationMs <= 0) return null
    val projected = producerMs * 1.25 * speed
    if (projected >= remainingMediaMs.toDouble() + nextDurationMs) return null
    return current + 1
}

/** Diagnostic-only recent complete production costs. Cache hits and unavailable
 * observations must not train a network estimate. Never drives handoff. */
internal class ArchiveShadowForecast {
    private val samples = LongArray(3)
    private var count = 0
    private var next = 0
    @Synchronized fun observe(ms: Long) {
        if (ms <= 0) return
        samples[next] = ms.coerceAtMost(12_000L)
        next = (next + 1) % samples.size
        count = minOf(count + 1, samples.size)
    }
    @Synchronized fun estimateMs(): Long? = if (count == 0) null else samples.take(count).maxOrNull()
}

/** A ready following fragment can avoid a much longer frozen fetch if the
 * real playing clock will reach its boundary almost immediately. Never seek,
 * never wait for an unproved fragment, and never loop across boundaries. */
internal fun archiveHandoffBoundaryWaitMs(remainingMediaMs:Long,speed:Float,
    advancing:Boolean,currentCached:Boolean,nextCached:Boolean,producerMs:Long):Long{
    if(!advancing||currentCached||!nextCached||!speed.isFinite()||speed<=0||
        remainingMediaMs<=0||producerMs<=0)return 0L
    val wait=kotlin.math.ceil(remainingMediaMs/speed.toDouble()).toLong()
    return if(wait in 1..350L&&producerMs>=2*wait)wait else 0L
}

/** Distinguish freezing an existing programme clock from actually changing
 * decoder ownership. A failed frozen-position download is not a decoder
 * retirement and must never cause teardown of the old validated scene. */
internal class ClearHandoffBoundary {
    var clockFrozen=false
        private set
    var decoderReleaseStarted=false
        private set
    var claimFailed=false
        private set
    val requiresRecovery get() = decoderReleaseStarted || claimFailed
    // ArchiveCompositionStartup enters releaseSources before checking the
    // splice. That callback alone does not mean a decoder was released.
    fun canDiscardDraft(sameScene: Boolean, transferred: Boolean, hostReplaced: Boolean): Boolean =
        sameScene && !requiresRecovery && !transferred && !hostReplaced
    fun rejectClaim(){claimFailed=true}
    fun freezeClock(){clockFrozen=true}
    fun beginDecoderRelease(){decoderReleaseStarted=true}
}

/** Keeps validation outside decoder ownership. Also covers cancellation during the handoff. */
internal class ArchiveCompositionStartup(
    private val stage: (String, Long) -> Unit = { _, _ -> },
    private val nowNs: () -> Long = System::nanoTime,
) {
    private val admitted = java.util.concurrent.atomic.AtomicBoolean(false)
    var sourceDecodersTouched = false
        private set
    var hostReplaced = false
        private set

    suspend fun <T> start(
        preflight: suspend () -> T,
        releaseSources: suspend () -> Unit,
        replaceHost: suspend (T) -> Unit,
        restoreSources: (Boolean) -> Unit,
        dispose: suspend (T) -> Unit,
        validatePrepared: () -> Unit = {},
        beforeRelease: suspend (T) -> Unit = {},
    ) {
        check(admitted.compareAndSet(false,true)) { "Archive startup transaction already used" }
        val started = nowNs()
        fun mark(name: String) = stage(name, ((nowNs() - started) / 1_000_000L).coerceAtLeast(0))
        suspend fun checkCurrent() {
            kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.let { job ->
                if (!job.isActive) throw kotlinx.coroutines.CancellationException("Archive preflight cancelled")
            }
            validatePrepared()
        }
        mark("PREFLIGHT")
        val prepared = try {
            preflight()
        } catch (error: Throwable) {
            // The most expensive startup stage can fail before any decoder
            // is touched. Report it without changing rollback semantics.
            try { mark(if (error is kotlinx.coroutines.CancellationException) "PREFLIGHT_SUPERSEDED" else "PREFLIGHT_FAILED") }
            catch (diagnosticError: Throwable) { if (diagnosticError !== error) error.addSuppressed(diagnosticError) }
            throw error
        }
        var primaryFailure: Throwable? = null
        try {
            mark("VALIDATED")
            checkCurrent()
            // Readiness may fail without changing decoder ownership.
            beforeRelease(prepared)
            checkCurrent()
            sourceDecodersTouched = true
            releaseSources()
            mark("SOURCES_RELEASED")
            checkCurrent()
            // Replacement can fail after setMediaSource. Roll it back in that case too.
            hostReplaced = true
            replaceHost(prepared)
            // Post-install selection validators may refer to the incumbent,
            // which was intentionally replaced. However, a cancelled
            // transaction can never publish a successful host-install receipt.
            kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.let { job ->
                if (!job.isActive) throw kotlinx.coroutines.CancellationException("Archive host install cancelled")
            }
            mark("HOST_INSTALLED")
        } catch (error: Throwable) {
            primaryFailure = error
            // Diagnostics must not prevent rollback, and cleanup must not
            // replace the original cancellation/decoder failure.
            try { mark(if (error is kotlinx.coroutines.CancellationException) "SUPERSEDED" else "FAILED") }
            catch (diagnosticError: Throwable) { if (diagnosticError !== error) error.addSuppressed(diagnosticError) }
            if (sourceDecodersTouched) try { restoreSources(hostReplaced) }
            catch (restoreError: Throwable) { if (restoreError !== error) error.addSuppressed(restoreError) }
            throw error
        } finally {
            try { dispose(prepared) }
            catch (disposeError: Throwable) {
                val failure = primaryFailure
                if (failure == null) throw disposeError
                if (disposeError !== failure) failure.addSuppressed(disposeError)
            }
        }
    }
}

/** Independently retire archive-owned resources, preserving the primary error. */
internal class ArchiveRetirementSteps(primaryFailure: Throwable? = null) {
    private var failure: Throwable? = primaryFailure
    fun run(action: () -> Unit) {
        try { action() } catch (error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        }
    }
    fun finish() { failure?.let { throw it } }
}


/** Earlier media is optional. Age the incumbent observation while metadata
 * is resolving and leave room for both active playback and decoder lead. */
internal fun priorOverlapEligible(sample: ArchiveBufferPolicy.NativeDemand, ageMs: Long,
                                  cutUs: Long, rendererUs: Long, reservedThroughUs: Long = -1L): Boolean {
    if (ageMs !in 0L..2_000L || !sample.advancing || sample.speed != 1f ||
        sample.positionMs < 0L || sample.bufferedMs < 12_000L + ageMs || rendererUs < 0L ||
        cutUs < rendererUs || cutUs - rendererUs < 300_000L) return false
    return cutUs > reservedThroughUs && cutUs - ArchiveTimelineSearch.msToUs(sample.positionMs) - ageMs * 1000L in
        600_000L..previousParentRunwayUs(cutUs, reservedThroughUs)
}
