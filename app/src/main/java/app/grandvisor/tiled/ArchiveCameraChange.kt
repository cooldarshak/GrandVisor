package app.grandvisor.tiled

import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** Preparation never owns the running decoder. Each successive unclaimed
 * boundary gets an independent, bounded chance to obtain an exact lease. */
internal object ArchiveCameraChange {
    // Camera switching only. A deliberately disabled track is never proof
    // of an advancing audio sink for continuity or qualification.
    fun programmeReady(decoders: Int, userMuted: Boolean, trackEnabled: Boolean, volume: Float): Boolean =
        decoders == 1 || (decoders == 0 && userMuted && !trackEnabled && volume == 0f)

    fun retainedSelection(
        before: List<String>, after: List<String>, programme: String,
        adaptive: Boolean, renditionChanged: Boolean,
    ): Set<Int>? {
        if (before == after && !(adaptive && renditionChanged)) return null
        val afterLabels = after.toSet()
        val retained = before.indices.filterTo(mutableSetOf()) { index ->
            if (adaptive) before[index] in afterLabels else before[index] == after.getOrNull(index)
        }
        return retained.takeIf {
            before.indexOf(programme) in it && before.intersect(afterLabels).size == it.size
        }
    }

    // Unlike a manual host handoff, Director may only remove silent
    // secondary cameras. Both the secure video and audio owners must survive.
    fun directorSurvivors(installed: List<Int>, retiring: Set<Int>, host: Int?, programme: Int?): List<Int>? {
        if (host == null || programme == null || host == programme || installed.size !in 3..8 ||
            installed.distinct().size != installed.size || host !in installed || programme !in installed ||
            retiring.isEmpty() || !installed.containsAll(retiring) || host in retiring || programme in retiring) return null
        return installed.filterNot(retiring::contains)
    }

    /** A removal may prepare against the installed atlas only when the
     * programme survives or an aligned, independently playable successor
     * has been identified. A video-only host cannot supply its own audio. */
    fun rollingSurvivors(installed:List<Int>, retiring:Set<Int>, host:Int?, programme:Int?,
                         successor:Int?=null):List<Int>? {
        if (installed.size !in 3..8 || installed.distinct().size != installed.size ||
            host == null || programme == null || host == programme || host !in installed ||
            programme !in installed || !installed.containsAll(retiring)) return null
        if (programme in retiring) {
            if (successor == null || successor == host || successor in retiring || successor !in installed) return null
        } else if (host !in retiring || successor != null) return null
        return installed.filterNot(retiring::contains).takeIf { it.size >= 2 }
    }

    fun sameProgrammeWindow(previousStart:Long?,nextStart:Long?,position:Long,duration:Long):Boolean =
        previousStart != null && previousStart > 0 && nextStart == previousStart &&
            position >= 0 && position < duration

    // A focus loss between Apply and preflight can stop the same player.
    // Keep the prepared graph private and let the owner resume it. Never
    // force play or charge an indefinite user pause to a decoder failure.
    fun awaitResume(sameOwner:Boolean, healthy:Boolean, playRequested:Boolean,
                    advancing:Boolean, elapsedMs:Long):Boolean =
        sameOwner && healthy && !playRequested && !advancing && elapsedMs in 0L until 2_500L

    enum class Block(val detail: String) {
        ROUTE("This playback mode cannot switch cameras in place"),
        BUFFERING("Playback is still buffering. The current cameras have been kept."),
        OWNER("The active playback session changed"),
        AUDIO("The programme audio track changed"),
        CAPTIONS("The caption track changed"),
        CLOCK("The cameras have different replay timing"),
        FORMAT("The camera formats do not match"),
        CAPACITY("This layout exceeds the current decoder configuration"),
        SELECTION("The programme or selected cameras changed"),
        BOUNDARY("No future independent camera group is available"),
        PROVIDER("The next camera group could not be read"),
        LEASE("The next camera group was not retained"),
        DEADLINE("The next camera group arrived too late"),
        QUEUE("The decoder already queued the camera change"),
        SUBMISSION("The decoder did not confirm the camera change")
    }

    private const val MAX_OUTPUT_MS = 18_000L
    private const val OUTPUT_MARGIN_MS = 2_000L

    /** Slow playback can put the next admissible boundary over eight seconds
     * away. Wait for the actual media distance, with a bounded output margin. */
    fun outputBudgetMs(startUs: Long, nowMs: Long, speed: Float): Long {
        require(speed.isFinite() && speed > 0 && startUs >= 0 && nowMs >= 0)
        val mediaMs = (startUs / 1000 - nowMs).coerceAtLeast(0L)
        return (mediaMs / speed.toDouble() + OUTPUT_MARGIN_MS).toLong().coerceIn(8_000,MAX_OUTPUT_MS)
    }

    /** A retry may target a later IDR than the first output deadline.
     * Never let a loader claim a group which cannot reach the renderer in
     * time. Both attempts share one cap, below awaitPublication's 19 s. */
    fun outputLimitMs(startedMs: Long): Long {
        require(startedMs in 0..Long.MAX_VALUE - MAX_OUTPUT_MS)
        return startedMs + MAX_OUTPUT_MS
    }

    /** Charge only active playback time before the cut. A ready player
     * paused before the first candidate frame cannot submit that frame.
     * Buffering, renderer stalls and a paused clock past the cut still count. */
    class SubmissionBudget(private var previousMs: Long, deadlineMs: Long) {
        private var held = false
        private var remaining = (deadlineMs - previousMs).coerceAtLeast(0L)

        fun sample(nowMs: Long, paused: Boolean, ready: Boolean, positionMs: Long, cutUs: Long): Long {
            if (nowMs < previousMs) return 0L
            if (!held) remaining = (remaining - (nowMs - previousMs)).coerceAtLeast(0L)
            previousMs = nowMs
            held = paused && ready && positionMs >= 0 && positionMs < cutUs / 1000L
            return remaining
        }
    }

    fun submissionDeadlineMs(startedMs: Long, nowMs: Long, startUs: Long,
                             positionMs: Long, speed: Float): Long? {
        if (nowMs < startedMs || positionMs < 0 || startUs < 0 ||
            !speed.isFinite() || speed <= 0f) return null
        val remaining = outputLimitMs(startedMs) - nowMs
        if (remaining <= OUTPUT_MARGIN_MS || positionMs > startUs / 1000L) return null
        val aheadUs = startUs - positionMs * 1000L
        if (aheadUs <= 0L) return null
        val travel = kotlin.math.ceil(aheadUs / (1000.0 * speed))
        if (travel > remaining - OUTPUT_MARGIN_MS) return null
        val needed = maxOf(outputBudgetMs(startUs, positionMs, speed), travel.toLong() + OUTPUT_MARGIN_MS)
        return nowMs + minOf(remaining, needed)
    }

    // The previous camera operation may have already transferred ownership
    // to Media3. A later picker operation may prepare offers concurrently but
    // must never cancel that graph between arming and scene publication.
    suspend fun awaitPublication(
        publication: kotlinx.coroutines.Deferred<Unit>?,
        stillCurrent: () -> Boolean,
        timeoutMs: Long = 19_000L,
    ): Boolean {
        if (!stillCurrent()) return false
        if (publication == null) return true
        return withTimeoutOrNull(timeoutMs) {
            publication.await()
            stillCurrent()
        } == true
    }

    /** Rolling and cold transfers do not have a splice publication. Wait
     * only for the captured owner to retire both gates. A later producer
     * cannot inherit the old selection or its release permission. */
    suspend fun awaitTransfer(owner: Any, current: () -> Boolean, handoff: () -> Any?,
                              release: () -> Any?, revision: StateFlow<Long>, timeoutMs: Long = 19_000L): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (true) {
                val observed = revision.value
                val handoffOwner = handoff()
                val releaseOwner = release()
                if (!current() || handoffOwner != null && handoffOwner !== owner ||
                    releaseOwner != null && releaseOwner !== owner) return@withTimeoutOrNull false
                if (handoffOwner == null && releaseOwner == null) return@withTimeoutOrNull true
                revision.first { it != observed }
                // Allow the owner to finish clearing adjacent gates before
                // an immediate-dispatch waiter rechecks publication state.
                yield()
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } == true

    // EGL and player callbacks use different queues. A submitted frame
    // cannot authorize publication until the current player has caught up.
    suspend fun awaitDecoderReceipt(current: () -> Boolean, ready: () -> Boolean,
                                    timeoutMs: Long = 500L): Boolean {
        if (!current()) return false
        if (ready()) return true
        return withTimeoutOrNull(timeoutMs) {
            while (true) {
                kotlinx.coroutines.delay(16L)
                if (!current()) return@withTimeoutOrNull false
                if (ready()) break
            }
            true
        } == true
    }

    const val QUEUE_LEAD_MS = 350L
    // #24 maximum arm -> open 175 ms. Spend the smaller margin only on
    // 1x queued internal IDRs with the exact composed parent already pinned.
    const val PINNED_IDR_LEAD_US = 225_000L
    // Leave room for another render/render-to-loader dispatch. A missing
    // watermark allows the standard lead only, never a shortened handoff.
    const val UNREAD_MARGIN_US = 60_000L
    fun retainsQueuePrefix(prefixComplete: Boolean, prefixEndUs: Long, cutUs: Long,
                           nextIndex: Long, cutIndex: Long): Boolean =
        prefixComplete && prefixEndUs == cutUs && nextIndex == cutIndex

    fun unread(cutUs: Long, readUs: Long) = readUs < 0 || cutUs - readUs > UNREAD_MARGIN_US

    /** Unlike admission, an armed cut has no extra lead requirement. Do
     * not abandon it based on an estimate or proximity. Only a consumed
     * sample or an elapsed programme position can retire an unclaimed cut. */
    fun passedBeforeClaim(cutUs: Long, positionMs: Long, readUs: Long): Boolean =
        cutUs >= 0L && (readUs >= cutUs || positionMs >= 0L && ArchiveTimelineSearch.msToUs(positionMs) >= cutUs)

    // The renderer can be in the next segment before the player clock crosses
    // its start. Search that segment for a common IDR, never reuse a read sample.
    fun switchFenceUs(positionUs: Long, speed: Float, readUs: Long): Long {
        val lead = queueLeadUs(speed)
        val byClock = positionUs.coerceAtMost(Long.MAX_VALUE - lead) + lead
        return if (readUs < 0) byClock else maxOf(byClock,
            readUs.coerceAtMost(Long.MAX_VALUE - UNREAD_MARGIN_US) + UNREAD_MARGIN_US)
    }

    fun indexedLeadUs(speed:Float, pinned:Boolean):Long =
        if (pinned && speed == 1f) PINNED_IDR_LEAD_US else queueLeadUs(speed)

    /** At intent the decoder can only supply candidate starts. Even an
     * unread one is not an armable cut until the incoming media proves it. */
    data class BoundaryEvidence(val nextStartUs:Long?, val firstUnreadUs:Long?, val reason:String)

    fun boundaryEvidence(positionUs:Long, speed:Float, readUs:Long, queued:List<Long>,
                         nextParentUs:Long?, nextUnreadParentUs:Long?,
                         selectedUs:Long?=null, pinned:Boolean=false):BoundaryEvidence {
        val lead = queueLeadUs(speed)
        var first=nextParentUs?.takeIf { it>positionUs }
        var firstUnread=nextUnreadParentUs?.takeIf { it-positionUs>lead && unread(it,readUs) }
        for (cut in queued) {
            if (cut <= positionUs) continue
            if (first==null || cut < first) first=cut
            val margin = indexedLeadUs(speed,pinned && cut==selectedUs)
            if (cut-positionUs>margin && unread(cut,readUs) && (firstUnread==null || cut<firstUnread))
                firstUnread=cut
        }
        val reason = when {
            first == null -> "NO_FUTURE_START"
            first == selectedUs -> "FIRST_START_SELECTED"
            !unread(first,readUs) -> "RENDERER_FENCE"
            first-positionUs<=lead -> "QUEUE_LEAD"
            selectedUs == null -> "INCOMING_PROOF_REQUIRED"
            firstUnread != null && firstUnread<selectedUs -> "EARLIER_UNVERIFIED"
            else -> "FIRST_UNREAD_SELECTED"
        }
        return BoundaryEvidence(first,firstUnread,reason)
    }

    // A cache-only retry of the preceding parent is worthwhile only while
    // enough reserve remains for the extra proof. The loader still checks
    // the exact generation, clock, lease and common IDR after the proof.
    fun earlierLocalProofAllowed(cutUs:Long, positionMs:Long, readUs:Long, speed:Float,
                                 bufferedMs:Long, feeds:Int):Boolean {
        if (feeds !in 1..HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS || readUs<0L || positionMs<0L ||
            !indexedCutsAllowed(speed)) return false
        val reserve = when { feeds == 1 -> 4_000L; feeds > 8 -> 12_000L; else -> 8_000L }
        if (bufferedMs < reserve*maxOf(1f,speed)) return false
        val proofUs = kotlin.math.ceil((if (feeds==1) 150_000.0 else 350_000.0)*speed).toLong()
        return cutUs - switchFenceUs(ArchiveTimelineSearch.msToUs(positionMs),speed,readUs) > proofUs
    }

    /** An already queued, verified first IDR can use the same submission
     * margin as a verified internal IDR. Never infer it from segment cadence. */
    fun shortParentWindow(startUs:Long, positionUs:Long, speed:Float, readUs:Long,
                          queued:List<Long>):Boolean =
        positionUs>=0 && speed==1f && readUs>=0 && startUs>positionUs &&
            startUs-positionUs in (PINNED_IDR_LEAD_US+1)..queueLeadUs(speed) &&
            unread(startUs,readUs) && startUs in queued

    fun indexedCut(queued:List<Long>, starts:List<ArchiveGop>?, positionUs:Long, startUs:Long,
                   endUs:Long, speed:Float, pinned:Boolean, readUs:Long = -1L):Long? {
        val margin = indexedLeadUs(speed,pinned && starts != null)
        val fence=maxOf(startUs,positionUs.coerceAtMost(Long.MAX_VALUE-margin)+margin,
            if (readUs<0) -1L else readUs.coerceAtMost(Long.MAX_VALUE-UNREAD_MARGIN_US)+UNREAD_MARGIN_US)
        if (queued.isEmpty() || fence>=endUs) return null
        val ranked=rankEntries(queued,fence,endUs,null) { time ->
            starts==null || starts.any { it.startUs==time }
        }
        return ranked[0].takeIf { it>=0 }
    }

    private inline fun rankEntries(queued:List<Long>,fence:Long,end:Long,parent:Long?,
                                   proved:(Long)->Boolean):LongArray {
        // One bounded JNI round trip per parent. Large indexes and builds
        // without the native library keep a constant-space reference path.
        if (queued.size<=63 && fence>=0) {
            val times=LongArray(maxOf(2,queued.size+1)) { -1L }
            times[0]=parent ?: -1L
            queued.forEachIndexed { index,time ->
                if (time>fence && time<end && proved(time)) times[index+1]=time
            }
            if (app.grandvisor.CameraDecision.rank(times,fence,end)) return times
            return referenceRank(times.asList(),fence,end,null) { true }
        }
        return referenceRank(queued,fence,end,parent,proved)
    }

    private inline fun referenceRank(queued:List<Long>,fence:Long,end:Long,parent:Long?,
                                     proved:(Long)->Boolean):LongArray {
        var first=parent ?: end
        var next=end
        for (time in queued) {
            if (time<=fence || time>=next || time==first || !proved(time)) continue
            if (time<first) { next=first; first=time } else next=time
        }
        return longArrayOf(if (first<end) first else -1,if (next<end) next else -1)
    }

    /** A completed first GOP can prove the second just as a middle GOP
     * proves the third. Neither its chunk index alone nor an incomplete
     * prefix is evidence for a replaceable continuation. */
    fun completedContinuation(prefixGroup: Long, prefixEndUs: Long, complete: Boolean,
                              prefixLast: Boolean, loadingGroup: Long, loadingStartUs: Long): Boolean =
        complete && !prefixLast && prefixGroup == loadingGroup && prefixEndUs == loadingStartUs

    data class RetainedCut(val positionUs: Long, val internal: Boolean, val shortLead: Boolean)
    data class RetainedPlan(val normal: RetainedCut, val following: RetainedCut?)

    /** Call with an owned parent, then recheck its lease and the renderer
     * watermark at arm. Prefer its still-unread first IDR to a later GOP. */
    fun retainedCut(positionUs: Long, speed: Float, readUs: Long, startUs: Long, endUs: Long,
                    queuedParents: List<Long>, queuedCuts: List<Long>, proved: List<ArchiveGop>): RetainedCut? =
        retainedPlan(positionUs, speed, readUs, startUs, endUs, queuedParents, queuedCuts) { cut ->
            proved.any { it.startUs == cut }
        }?.normal

    /** Keep the verified successor in the same decision. A renderer advance
     * while rechecking the first IDR must not skip the rest of this parent.
     * Previous-GOP recovery is always attached to the chosen normal cut,
     * never a reason to select a later cut over an available earlier one. */
    fun retainedPlan(positionUs: Long, speed: Float, readUs: Long, startUs: Long, endUs: Long,
                     queuedParents: List<Long>, queuedCuts: List<Long>, proved: (Long) -> Boolean): RetainedPlan? {
        if (readUs < 0 || positionUs < 0 || startUs < 0 || endUs <= startUs || !indexedCutsAllowed(speed)) return null
        val standard = queueLeadUs(speed)
        val lead = indexedLeadUs(speed, pinned = true)
        val fence=maxOf(positionUs.coerceAtMost(Long.MAX_VALUE-lead)+lead,
            readUs.coerceAtMost(Long.MAX_VALUE-UNREAD_MARGIN_US)+UNREAD_MARGIN_US)
        if (fence>=endUs) return null
        val parent=startUs.takeIf { it>fence && it in queuedParents }
        val (first,following)=rankEntries(queuedCuts,fence,endUs,parent) { it>startUs && proved(it) }
        if (first<0) return null
        fun entry(time: Long) = RetainedCut(time, internal = time > startUs, shortLead = time - positionUs <= standard)
        return RetainedPlan(entry(first), following.takeIf { it >= 0 && it < endUs }?.let(::entry))
    }
    /** Leave four seconds of wall-clock programme in reserve. This affects
     * only future speculative reads. Active reads and player demand continue. */
    fun optionalPauseMs(bufferedMs: Long, speed: Float): Long {
        if (bufferedMs <= 0L || !speed.isFinite() || speed <= 0f) return 0L
        return ((bufferedMs / maxOf(1.0, speed.toDouble())).toLong() - 4_000L).coerceIn(0L, 8_000L)
    }

    // Leave the normal warm path untouched at low reserve, after a seek,
    // while paused, or when sampling is stale. Budget wall time at speed.
    fun spareLookahead(demand: ArchiveBufferPolicy.NativeDemand?, nowMs: Long): Boolean {
        if (demand == null || !demand.advancing || !indexedCutsAllowed(demand.speed)) return false
        val age = nowMs-demand.observedMs
        return age in 0L..2_000L && demand.bufferedMs >= (12_000L+age)*maxOf(1.0,demand.speed.toDouble())
    }

    // Only a stalled owner or a cold read competing for the last two
    // seconds of programme needs backpressure. Hot edits never wait here.
    fun yieldToProgramme(buffering: Boolean, bufferedMs: Long, recentReadMs: Long): Boolean =
        buffering || bufferedMs in 0L until 500L ||
            (recentReadMs >= 1_000L && bufferedMs in 0L until 2_000L)

    /** An unclaimed edit cannot spend repeated network attempts during a
     * sustained programme rebuffer. The capture owns cancellation and the
     * still-installed programme keeps its decoder, samples and recovery. */
    class ProgrammePreflightStalled : IOException(Block.BUFFERING.detail)

    suspend fun <T : AutoCloseable> preflightWithProgrammePriority(
        rebuffering: () -> Boolean,
        nowMs: () -> Long,
        prepare: suspend () -> T,
    ): T {
        var pending: T? = null
        try {
            return coroutineScope {
                val monitor = launch {
                    var stalledAt: Long? = null
                    while (true) {
                        val now = nowMs()
                        stalledAt = if (rebuffering()) stalledAt ?: now else null
                        if (stalledAt != null && now - stalledAt >= app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS)
                            throw ProgrammePreflightStalled()
                        delay(50L)
                    }
                }
                try { prepare().also { pending = it } } finally { monitor.cancel() }
            }
        } catch (failure: Throwable) {
            ArchiveRetirementSteps(failure).also { retirement ->
                retirement.run { pending?.close() }
                retirement.finish()
            }
            throw failure
        }
    }

    // The video worker limit is capped by feed count. The existing primary
    // audio lane is independent, including when a single programme is starting.
    fun <T, U : Any> commonStartupAudio(variants: List<T>, competing: Int, thermal: Int, resolve: (T) -> U?): U? {
        if (variants.isEmpty() || competing != 0 || thermal !in 0..2) return null
        val first = resolve(variants.first()) ?: return null
        for (index in 1 until variants.size) if (resolve(variants[index]) != first) return null
        return first
    }

    // Never reduce the incumbent's lane. Limit new requests on the
    // replacement graph only while the current programme risks starving.
    fun competingReads(programme: Int, preparations: Int, owned: Int): Int =
        programme + (preparations - owned).coerceAtLeast(0)

    const val METADATA_OVERLAP_MS = 8_000L
    private const val METADATA_LANES = 4

    fun metadataWorkers(normal:Int, bufferMs:Long, competing:Int):Int {
        if (bufferMs < 0) return normal
        val ceiling = when {
            bufferMs < 4000 -> 1
            bufferMs < METADATA_OVERLAP_MS -> 2
            else -> 4
        }
        return minOf(normal,ceiling,(4-competing).coerceAtLeast(1))
    }

    // One wave of four incoming onboards can use the available measured
    // lanes when the incumbent has a full parent in reserve. Never take a
    // lane away from audio or exceed the measured connection limit.
    fun editingWorkers(normal: Int, reserveMs: Long, competing: Int, feeds: Int): Int {
        if (feeds < 4 || reserveMs < 7_000 || competing > 1)
            return metadataWorkers(normal, reserveMs, competing)
        return minOf(normal, 4 - competing.coerceAtLeast(0))
    }

    /** Only master/playlist/init requests can spend surplus foreground
     * capacity. Keep a lane free for the programme and preserve the normal
     * backpressure when playback reserve falls or the network is busy. */
    fun prerequisiteWorkers(normal: Int, reserveMs: Long, competing: Int, feeds: Int,
                            editing: Boolean): Int {
        val baseline = editingWorkers(normal, reserveMs, competing, feeds)
        if (!editing || normal <= METADATA_LANES || competing < 0 || competing >= normal || reserveMs < METADATA_OVERLAP_MS)
            return baseline
        val spare = normal - competing - 1
        // Reserve is wall-time headroom. Grow only beyond the existing
        // metadata overlap floor, up to the four-lane metadata scheduler.
        val extra = ((reserveMs - METADATA_OVERLAP_MS) / (METADATA_OVERLAP_MS / METADATA_LANES))
            .coerceAtMost(METADATA_LANES - 1L).toInt()
        return maxOf(baseline, minOf(feeds, METADATA_LANES, spare, baseline + extra))
    }

    // Wall time to complete the *missing* lanes, including one proof per
    // parent. A mixed hit/miss costs a transfer even when most inputs hit.
    fun forecastMs(feeds: Int, hits: Int, workers: Int, recentMs: Long): Long {
        app.grandvisor.CameraDecision.forecast(feeds,hits,workers,recentMs)?.let { return it }
        val missing = (feeds - hits).coerceAtLeast(0)
        if (missing == 0) return 0
        val waves = 1 + (missing - 1) / workers.coerceAtLeast(1)
        // Only use cold-start defaults before the first measured transfer.
        val read = when {
            recentMs > 0 -> recentMs.coerceAtMost(4000L)
            missing >= 4 -> 1400L
            feeds == 4 -> 1200L
            else -> 0L
        }
        return if (read == 0L) 0 else minOf(6000L, waves * read + 100L)
    }

    // A measured transfer belongs to the incumbent. It cannot establish
    // that the candidate will miss all of its remaining internal IDRs.
    // Try the actual load if one measured transfer fits and playback can
    // afford the entire remaining window. The live queue watcher still
    // cancels when the last candidate passes. No extra parallel request.
    fun canMeasureEarlierGroup(availableMs:Long, recentMs:Long, reserveMs:Long,
                               speed:Float, hasInternalCut:Boolean, frameTimeMs:Long=0L):Boolean =
        hasInternalCut && indexedCutsAllowed(speed) && availableMs > 0L && recentMs > 0L &&
            recentMs - availableMs < frameTimeMs.coerceIn(0L,50L) &&
            reserveMs / maxOf(1.0, speed.toDouble()) - availableMs >= 4_000.0

    // Admit an exact incoming camera only as its metadata worker
    // becomes idle. The programme keeps priority and its own connections.
    fun overlapSlots(workers: Int, unfinished: Int, incoming: Int, reserveMs: Long,
                     programmeReads: Int, thermal: Int): Int {
        if (workers < 2 || unfinished !in 0 until workers || incoming < 1 ||
            reserveMs < 12_000L || programmeReads != 0 || thermal !in 0..2) return 0
        return minOf(workers - unfinished, incoming, 2)
    }

    // A transfer from another graph can overestimate a mostly cached
    // candidate by one dispatch or cache lookup. Use one foreground probe
    // when missing lanes fit a single wave and the programme has reserve.
    fun canProbePartlyCachedCut(availableMs: Long, forecastMs: Long, reserveMs: Long, speed: Float,
                              feeds: Int, hits: Int, workers: Int, programmeReads: Int,
                              hasQueuedCut: Boolean = false): Boolean {
        val missing = feeds - hits
        // A half-resident expansion can also be one wave. A wider
        // attempt may spend only idle lanes, with enough headroom for
        // another complete transfer before reaching the playback floor.
        val narrow = missing in 1..2 && programmeReads in 0..1
        val wide = missing in 3..4 && programmeReads == 0 &&
            forecastMs in 1..(reserveMs - 4_000L) / 2 && availableMs >= 1_500L
        val excess = forecastMs - availableMs
        // An incumbent transfer is a weak estimate for two small onboard
        // misses. Try one bounded wave on otherwise idle lanes when the
        // exact target is mostly resident. The live cut watcher still owns
        // cancellation and publication requires an independent proof.
        // Available time already excludes the queue lead. An observed
        // unread entry can use a shorter, bounded foreground probe.
        val minimumRunway = if (hasQueuedCut) QUEUE_LEAD_MS / 2 else QUEUE_LEAD_MS
        val measuredNearCut = availableMs in minimumRunway until 550L &&
            programmeReads == 0 && excess in 1L..QUEUE_LEAD_MS
        return speed == 1f && reserveMs >= 12_000L && (narrow || wide) &&
            feeds in 2..8 && hits >= (feeds + 1) / 2 && missing <= workers &&
            (measuredNearCut || availableMs in 550L..6_000L && excess in 1L..(availableMs / 3))
    }

    /** A comparable origin sample can rescue a parent that a much
     * larger programme response would skip. Preserve the entire arm margin,
     * the existing probe watchdog and enough time for a fallback fetch. */
    fun comparableReadMs(cost:Long?,available:Long,forecast:Long,reserve:Long,
                         workers:Int,busy:Int,thermalRoom:Boolean,speed:Float):Long? {
        if (cost==null || cost !in 1L..4000L || speed!=1f || !thermalRoom || workers<1 ||
            busy!=0 || available !in 150L..6000L || forecast !in (available+1)..120000L) return null
        val budget=cost+(cost+3)/4+100L
        val fallback=available+forecast+QUEUE_LEAD_MS+2L*app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS
        return budget.takeIf { it<=available && reserve>=fallback }
    }

    /** One missing source may fit even when the incumbent's full response
     * slightly exceeds the candidate runway. The existing watcher cancels at
     * the last usable cut. Budget both this probe and one later read against
     * the programme reserve before taking the idle connection. */
    fun canProbeSingleMissingInput(availableMs: Long, forecastMs: Long, reserveMs: Long,
                                   speed: Float, missing: Int, programmeReads: Int,
                                   hasQueuedCut: Boolean): Boolean {
        // The caller has already deducted the queue lead. A fast camera
        // response can fit the remaining runway with the full lead intact.
        val minimumTransferWindowMs = 150L
        if (!hasQueuedCut || speed != 1f || missing != 1 || programmeReads != 0 ||
            availableMs < minimumTransferWindowMs)
            return false
        val excess = forecastMs - availableMs
        // A whole-body forecast includes variation that is unrelated to the
        // queue lead. For a single missing lane, try the current cut when
        // the bounded watch window is at least as long as that variance.
        // Keep enough reserve to abandon it and pay for a second read.
        val forecastToleranceMs = availableMs.coerceIn(QUEUE_LEAD_MS, 2 * QUEUE_LEAD_MS)
        return excess in 1..forecastToleranceMs &&
            reserveMs - availableMs - forecastMs >= 2 * app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS
    }

    // Startup lookahead is optional. An edit should not open another
    // group of speculative requests over an incumbent programme transfer.
    fun canWarmDuringProof(clock: ArchiveStartupClock, elapsedMs: Long, competing: Int): Boolean =
        clock.advancing && indexedCutsAllowed(clock.speed) && competing == 0 &&
            elapsedMs >= 0 && (clock.programmeBufferMs ?: 0L) / maxOf(1.0,clock.speed.toDouble()) >=
                4_000.0 + elapsedMs

    enum class ProofOverlap { NONE, REUSE_ONLY, FETCH }

    // A return to the programme can finish its first proof just as the
    // incumbent is receiving the following fragment. Capture that exact
    // response before it leaves the flight registry. This is never permission
    // to compete for a new network read, even when a producer disappears.
    fun proofOverlap(clock: ArchiveStartupClock, elapsedMs: Long, competing: Int,
                     onlySource: String?, programme: String): ProofOverlap = when {
        !clock.upcomingCameraChange -> ProofOverlap.FETCH
        !clock.advancing || !indexedCutsAllowed(clock.speed) || elapsedMs < 0L -> ProofOverlap.NONE
        onlySource == programme && clock.incumbentLabels.size > 1 &&
            programme in clock.incumbentLabels -> ProofOverlap.REUSE_ONLY
        canWarmDuringProof(clock, elapsedMs, competing) -> ProofOverlap.FETCH
        else -> ProofOverlap.NONE
    }

    fun candidateWorkers(normal: Int, clock: ArchiveStartupClock?): Int {
        val buffer = clock?.programmeBufferMs ?: return normal
        if (!clock.upcomingCameraChange || buffer < 0) return normal
        return if (!clock.advancing || buffer < 4_000L * maxOf(1f,clock.speed)) minOf(normal,2) else normal
    }

    fun cameraReadLimit(normal:Int,clock:ArchiveStartupClock,elapsedMs:Long,competing:Int,feeds:Int=1):Int {
        val reserve=clock.programmeBufferMs ?: return normal
        if(reserve<0 || !clock.upcomingCameraChange)return normal
        if (!clock.advancing || !indexedCutsAllowed(clock.speed)) return 1
        // Compare deadlines in wall time. At 2x, 8 seconds of media is
        // only four seconds of reserve, including the first handoff retry.
        val left = ((reserve / maxOf(1.0, clock.speed.toDouble())).toLong() -
            elapsedMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        val capacity = candidateWorkers(normal, clock)
        app.grandvisor.CameraDecision.workers(capacity,left,competing,feeds,
            if (clock.incumbentLabels.isEmpty()) 0L else clock.recentReadMs)?.let { return it }
        val baseline = editingWorkers(capacity, left, competing, feeds)
        // Only active edits with a measured transfer and spare capacity may
        // borrow lanes. Keep at least one lane for audio/refill. Re-evaluate
        // as the live queue drains. Never accelerate speculative warmup.
        if (clock.recentReadMs <= 0 || clock.incumbentLabels.isEmpty() || feeds <= baseline ||
            capacity <= METADATA_LANES || competing !in 0 until capacity || left <= METADATA_OVERLAP_MS)
            return baseline
        val affordable = (left - METADATA_OVERLAP_MS) / clock.recentReadMs
        val spare = capacity - competing - 1
        return maxOf(baseline, minOf(feeds, METADATA_LANES, spare,
            baseline + affordable.coerceAtMost(METADATA_LANES.toLong()).toInt()))
    }

    // Manual selection 52 had 25.9s buffered and 2.56s until group
    // 459. A fixed three-second estimate skipped it before reading a byte.
    // Permit the shorter probe for three sources only with a healthy clock.
    fun shortStartupProbe(sources:Int,clock:ArchiveStartupClock):Boolean =
        clock.speed==1f && (sources==2 || (sources==3 || sources in 4..8 && clock.recentReadMs in 1L..850L &&
            (clock.programmeBufferMs ?: 0L)>=20_000L) && clock.upcomingCameraChange &&
            clock.advancing && (clock.programmeBufferMs ?: 0L)>=12_000L && clock.recentReadMs in 0..1500L)

    // This changes only which group to fetch. The queue lead and the
    // independent media/clock checks at publication remain mandatory.
    fun probeRunwayMs(sources: Int, clock: ArchiveStartupClock, soleProgramme:String?=null): Long {
        // A single retained programme after a removal has no multi-source
        // stitch. Use its measured one-read cost at a safe reserve instead
        // of skipping a reachable parent on the blanket three-second rule.
        if (sources==1 && soleProgramme!=null && soleProgramme in clock.incumbentLabels &&
            clock.incumbentLabels.size>1 && clock.advancing && clock.upcomingCameraChange &&
            clock.speed==1f && clock.recentReadMs in 1L..1200L && (clock.programmeBufferMs ?: 0L)>=6_000L)
            return (clock.recentReadMs + 250L).coerceIn(500L,1500L)
        if (!shortStartupProbe(sources,clock)) return MIN_ADAPTIVE_PREPARATION_MS
        if (!clock.advancing || !clock.upcomingCameraChange ||
            (clock.programmeBufferMs ?: 0L) < 12_000L || clock.recentReadMs !in 1..850L) return 1500L
        val margin = if (sources <= 3) 250L else 500L
        return (clock.recentReadMs + margin).coerceIn(500L,1500L)
    }

    const val MAX_PREPARATIONS = 2
    private const val MIN_ADAPTIVE_PREPARATION_MS = 3_000L
    private const val MAX_LOOKAHEAD_PREPARATION_MS = 10_000L
    private const val ADJACENT_RETRY_RUNWAY_MS = 2_000L

    /** A rearm is still part of the original overall output cap. Reserve time
     * for the decoder queue and never refetch a discarded group. */
    fun rearmBudgetMs(deadlineMs: Long, nowMs: Long): Long {
        if (nowMs < 0 || deadlineMs <= nowMs) return 0
        return (deadlineMs - nowMs - QUEUE_LEAD_MS).coerceIn(0L,6_000L)
    }

    internal inline fun <T> completedCuts(queue:List<T>, start:(T)->Long?):ArrayList<Long> {
        val cuts=ArrayList<Long>()
        // The first queued chunk has no prefix to retain. Media3 checks
        // the renderer's current read index again at the actual discard.
        for (index in 1 until queue.size) start(queue[index])?.let { cuts.add(it) }
        return cuts
    }

    fun indexedCutsAllowed(speed: Float) = speed.isFinite() && speed in 0.25f..2f

    fun queueLeadUs(speed: Float): Long {
        require(speed.isFinite() && speed > 0)
        // Lead is wall time. A fixed 350 ms of media at quarter speed
        // would skip a usable IDR up to 1.4 seconds before it plays.
        return kotlin.math.ceil(QUEUE_LEAD_MS * 1000.0 * speed).toLong()
    }

    /** Recheck at arming, after the suspending fragment preparation has returned.
     * An already queued fixed-format group only needs to remain in the future. */
    fun canArmAt(spec: ArchiveVideoSplice.Spec<*>, positionMs: Long, speed: Float): Boolean {
        if (positionMs < 0 || !speed.isFinite() || speed <= 0f) return false
        val positionUs = ArchiveTimelineSearch.msToUs(positionMs)
        val leadUs = if (spec.adaptive) indexedLeadUs(speed, spec.internalCut && spec.pinnedIdr ||
            !spec.internalCut && (spec.pinnedParent || spec.lateProgressive && spec.progressiveEpoch != null)) else 0L
        return spec.startUs > positionUs && spec.startUs - positionUs > leadUs
    }

    /** The incumbent can keep a local predecessor check alive. The candidate
     * must independently prove this entry before the final selection. */
    fun queuedLocalStart(spec: ArchiveVideoSplice.Spec<*>, positionMs: Long, speed: Float,
                         readUs: Long, reservedThroughUs: Long, starts: List<Long>): Boolean =
        spec.adaptive && readUs >= 0 && spec.startUs > reservedThroughUs &&
            spec.startUs in starts && unread(spec.startUs, readUs) && canArmAt(spec, positionMs, speed)

    fun preparationMs(durationUs: Long, speed: Float): Long {
        require(speed.isFinite() && speed > 0 && durationUs > 0)
        return (durationUs / (speed.toDouble() * 1000)).toLong().coerceIn(MIN_ADAPTIVE_PREPARATION_MS, 6_000L)
    }

    fun lastUsableCut(spec: ArchiveVideoSplice.Spec<*>, cuts: List<Long>, readUs: Long): Long? {
        var last = -1L
        for (cut in cuts) if (cut > last && cut > spec.startUs && cut < spec.endUs && unread(cut,readUs)) last = cut
        return last.takeIf { it >= 0 }
    }

    /** Only a read hint. A missing index on the replacement is never evidence
     * for a cut. prepare() will query both indexes again after retaining bytes. */
    fun forwardReadFits(spec: ArchiveVideoSplice.Spec<*>, cuts: List<Long>, readUs: Long,
                        positionMs: Long, bufferedMs: Long, recentReadMs: Long, speed: Float): Boolean {
        if (!spec.adaptive || !spec.internalCut || speed != 1f || readUs < 0 || positionMs < 0 ||
            spec.startUs !in cuts || !unread(spec.startUs,readUs)) return false
        // The last observed IDR sets the read deadline. On success, nextSplice
        // can still choose any earlier IDR independently verified in both feeds.
        val last = lastUsableCut(spec,cuts,readUs) ?: spec.startUs
        val estimateMs = if (recentReadMs > 0) maxOf(750L,recentReadMs) else 2_000L
        if (estimateMs > 4_000L || bufferedMs < 4_000L + estimateMs) return false
        return last - switchFenceUs(ArchiveTimelineSearch.msToUs(positionMs),speed,readUs) >
            (estimateMs + 150L) * 1000L
    }

    fun hasFutureCut(spec: ArchiveVideoSplice.Spec<*>, positionMs: Long, speed: Float, cuts: List<Long>,
                     readUs: Long = -1L): Boolean {
        if (!indexedCutsAllowed(speed) || positionMs < 0) return false
        val earliest = maxOf(spec.startUs, switchFenceUs(ArchiveTimelineSearch.msToUs(positionMs), speed, readUs))
        return cuts.any { it > earliest && it < spec.endUs }
    }

    private fun timeToBoundaryMs(spec: ArchiveVideoSplice.Spec<*>, positionMs: Long, speed: Float): Double =
        (spec.startUs - ArchiveTimelineSearch.msToUs(positionMs)) / (1000.0 * speed)

    private fun startupRunwayMs(spec: ArchiveVideoSplice.Spec<*>, speed: Float, targetMs: Long): Double =
        minOf(targetMs.toDouble(), ((spec.endUs - spec.startUs) / (1000.0 * speed) - QUEUE_LEAD_MS).coerceAtLeast(0.0))

    /** Only skip an imminent internal cut when a recent cold transfer on
     * the playing graph exceeded even the last available cut's runway. */
    fun coldInternalCutTooClose(spec: ArchiveVideoSplice.Spec<*>, positionMs: Long, speed: Float,
                                cuts: List<Long>, recentReadMs: Long): Boolean {
        if (!spec.internalCut || !indexedCutsAllowed(speed) || recentReadMs <= 0 || positionMs < 0) return false
        val last = lastUsableCut(spec,cuts,-1L)
            ?: spec.startUs.takeIf { it in cuts } ?: return false
        return (last - ArchiveTimelineSearch.msToUs(positionMs)) / (1000.0 * speed) - QUEUE_LEAD_MS <
            recentReadMs.coerceAtMost(6_000L)
    }

    enum class ProbeForecast { DEFAULT, TRY_CURRENT, TRY_LATER }

    /** The first group can finish after the admissible point has passed.
     * Never repeat a failed group or transfer a stale lease to the renderer. */
    suspend fun <T : Any> prepare(
        next: suspend (minimumGroup: Int) -> ArchiveVideoSplice.Spec<T>?,
        speed: Float,
        current: () -> Unit,
        load: suspend (ArchiveVideoSplice.Spec<T>) -> Boolean,
        discardedGroup: Int? = null,
        initialGroup: Int = 0,
        positionMs: (() -> Long)? = null,
        startupMediaPreparation: Boolean = false,
        inputsReady: (Int) -> Boolean = { false },
        shortPairProbe: Boolean = false,
        probeMs: Long = if (shortPairProbe) 1500L else MIN_ADAPTIVE_PREPARATION_MS,
        initialForecast: (ArchiveVideoSplice.Spec<T>) -> ProbeForecast = { ProbeForecast.DEFAULT },
        coldCutTooClose: (ArchiveVideoSplice.Spec<T>) -> Boolean = { false },
        laterCutQueued: (ArchiveVideoSplice.Spec<T>) -> Boolean = { false },
        lastQueuedCutUs: (ArchiveVideoSplice.Spec<T>) -> Long? = { null },
        programmeReserveMs: () -> Long = { -1L },
        singleMissingReadMs: (Int) -> Long? = { null },
        firstLocalCut: (suspend (Int) -> ArchiveVideoSplice.Spec<T>?)? = null,
        localStartQueued: (ArchiveVideoSplice.Spec<T>) -> Boolean = { false },
        report: (String, Int, Long) -> Unit,
    ): ArchiveVideoSplice.Spec<T>? {
        current()
        var minimum = maxOf(initialGroup, discardedGroup?.plus(1) ?: 0)
        // The playing queue can identify a nearer group whose replacement
        // bytes are already local but unindexed. This hint may start proof
        // only. The result returned below always comes from a fresh next().
        // Metadata can finish while a previously cold earlier parent becomes
        // fully local. Try it once, never reopen a discarded queue boundary.
        val localFloor = if (discardedGroup==null && !startupMediaPreparation && minimum>0)
            minimum-1 else minimum
        val local = firstLocalCut?.invoke(localFloor)
        if (firstLocalCut != null) current()
        // A whole-parent hint is only for the skipped immediate predecessor.
        // No startup, discarded retry or short pinned margin can opt into it.
        var target = local?.takeIf {
            it.adaptive && it.group >= localFloor && (it.internalCut ||
                (localFloor < minimum && it.group == localFloor && !it.pinnedParent && !it.pinnedIdr))
        }
            ?: next(minimum) ?: return null
        if (discardedGroup != null && target.group <= discardedGroup) {
            report("BOUNDARY_MOVED",target.group,0L)
            return null
        }
        suspend fun laterBoundary(spec: ArchiveVideoSplice.Spec<T>): ArchiveVideoSplice.Spec<T>? {
            val later = next(spec.group + 1) ?: return null
            val position = positionMs?.invoke() ?: return null
            return later.takeIf { it.group > spec.group &&
                timeToBoundaryMs(it, position, speed) <= MAX_OUTPUT_MS - OUTPUT_MARGIN_MS }
        }
        var lookedAhead = false
        // Startup needs a complete independent group. The final handoff may
        // use an already cached group, so it still tries the nearest boundary.
        if (startupMediaPreparation && target.adaptive && positionMs != null) {
            val skipCandidate = when (initialForecast(target)) {
                ProbeForecast.TRY_CURRENT -> false
                ProbeForecast.TRY_LATER -> true
                ProbeForecast.DEFAULT -> if (target.internalCut) coldCutTooClose(target)
                else timeToBoundaryMs(target, positionMs(), speed) - QUEUE_LEAD_MS <
                    startupRunwayMs(target, speed, probeMs) && !laterCutQueued(target)
            }
            if (skipCandidate && !inputsReady(target.group)) {
                laterBoundary(target)?.let { later ->
                    target = later
                    minimum = later.group
                    lookedAhead = true
                }
            }
        }
        // A live clock can advance past the retry while the candidate is still
        // loading. Allow one forward move inside AppState's original timeout.
        // Without a clock there is no proof of progress, so retain one attempt.
        val attempts = if (discardedGroup == null || positionMs != null) MAX_PREPARATIONS else 1
        repeat(attempts) { attempt ->
            val spec = target
            // Newly queued cuts in the preceding parent cannot invalidate this read.
            if (spec.adaptive) minimum = spec.group
            val readPosition = positionMs?.invoke()

            val baseBudget = if (spec.adaptive) preparationMs(spec.endUs - spec.startUs, speed) else 2_500L
            // A retry may still switch within the parent after its first IDR.
            // The 50 ms watcher below requires a real queued cut to keep
            // reading past the start. Never wait beyond the existing cap.
            val finalProbe = startupMediaPreparation && spec.adaptive && indexedCutsAllowed(speed) &&
                (attempt > 0 || laterCutQueued(spec))
            val budget = if (finalProbe && readPosition != null)
                (((spec.endUs / 1000.0 - readPosition) / speed).toLong() - QUEUE_LEAD_MS)
                    .coerceIn(baseBudget, MAX_LOOKAHEAD_PREPARATION_MS)
            else if (lookedAhead && readPosition != null)
                (timeToBoundaryMs(spec, readPosition, speed) - QUEUE_LEAD_MS).toLong()
                    .coerceIn(baseBudget, MAX_LOOKAHEAD_PREPARATION_MS)
            else baseBudget
            val loaded = withTimeoutOrNull(budget) {
                if (!spec.adaptive) load(spec)
                else loadWhileAdmissible(spec, {
                    val observed = next(minimum)
                    // A local predecessor can still prove the exact queued
                    // start. This does not admit a cold read or change its
                    // forecast. The post-load next() must verify both inputs.
                    if (observed?.group != spec.group &&
                        (laterCutQueued(spec) || spec === local && spec.group < initialGroup && localStartQueued(spec)))
                        spec else observed
                }, current, load, wakeOnProgrammeRelease = startupMediaPreparation)
            }
            current()
            val remaining = next(minimum)
            val outcome = when {
                remaining == null -> "END_OF_TIMELINE"
                remaining.group != spec.group -> "BOUNDARY_MOVED"
                loaded == null -> "TIMEOUT"
                !loaded -> "LEASE_MISSING"
                else -> "READY"
            }
            report(outcome, spec.group, budget)
            if (loaded == true && remaining?.group == spec.group) return remaining
            if (spec.group < initialGroup && spec === local && attempt + 1 < attempts) {
                // The optional local proof can race eviction. Do not lose the
                // already validated parent, even if this earlier read failed.
                minimum=initialGroup
                target=next(minimum) ?: return null
                return@repeat
            }
            if (remaining == null) return null
            if (attempt + 1 == attempts || !spec.adaptive || loaded == false) return null
            if (remaining.group < spec.group) return null
            if (remaining.group == spec.group) {
                // The startup read timed out before the playhead reached its
                // group. Move forward once rather than retrying the same read.
                if (!startupMediaPreparation) return null
                target = laterBoundary(spec) ?: return null
                minimum = target.group
                lookedAhead = true
            } else {
                target = remaining
                if (positionMs != null) {
                    val now = positionMs()
                    val runway = timeToBoundaryMs(remaining, now, speed) - QUEUE_LEAD_MS
                    val required = if (startupMediaPreparation)
                        startupRunwayMs(remaining, speed, preparationMs(remaining.endUs - remaining.startUs, speed))
                    else ADJACENT_RETRY_RUNWAY_MS.toDouble()
                    // On the last cold attempt, budget at least the read we just
                    // observed. A later incumbent IDR is only a hint until indexed.
                    val observedMs = (now - (readPosition ?: now)).coerceAtLeast(0L) / speed.toDouble()
                    // A missed first IDR need not cost a whole extra parent.
                    // Use an observed later cut for the retry estimate only.
                    // nextSplice still has to verify both streams before arming.
                    val cutRunway = lastQueuedCutUs(remaining)?.takeIf {
                        indexedCutsAllowed(speed) && it>remaining.startUs && it<remaining.endUs
                    }?.let { (it-ArchiveTimelineSearch.msToUs(now))/(1000.0*speed)-QUEUE_LEAD_MS } ?: -1.0
                    val viableCut = cutRunway >= observedMs
                    // An interrupted multi-lane fetch provides only a lower bound.
                    // A queued IDR on the incumbent alone cannot guarantee the
                    // replacement can use it. Count a later IDR for an interrupted
                    // probe only with a full retry window, twice the observed
                    // work and ample programme buffer. Still verify both clocks.
                    val fullBackup = cutRunway >= maxOf(required,2*observedMs) &&
                        programmeReserveMs() >= 12_000L
                    val interruptedRead = loaded == null && indexedCutsAllowed(speed) &&
                        observedMs > 0 && runway < required && !fullBackup
                    // A timed-out multi-camera batch is a poor estimate for
                    // one missing lane. Keep the nearer parent only with measured
                    // headroom at a queued IDR and programme buffer in reserve.
                    val retryOne = startupMediaPreparation && cutRunway > 0 &&
                        singleMissingReadMs(remaining.group)?.let { recent ->
                            recent > 0 && cutRunway >= maxOf(1500.0,recent * 1.5) &&
                                programmeReserveMs() >= 4000.0 + cutRunway * speed
                        } == true
                    val tooClose = if (startupMediaPreparation && retryOne) false
                    else if (startupMediaPreparation)
                        !inputsReady(remaining.group) && (interruptedRead ||
                            (!viableCut && (runway < observedMs ||
                                (!remaining.internalCut && runway < required && !laterCutQueued(remaining)))))
                    else !remaining.internalCut && runway < required && !laterCutQueued(remaining)
                    if (tooClose) laterBoundary(remaining)?.let { later ->
                        target = later
                        minimum = later.group
                        lookedAhead = true
                    }
                }
            }
        }
        return null
    }

    private suspend fun <T : Any> loadWhileAdmissible(spec: ArchiveVideoSplice.Spec<T>,
        next: suspend () -> ArchiveVideoSplice.Spec<T>?, current: () -> Unit,
        load: suspend (ArchiveVideoSplice.Spec<T>) -> Boolean,
        wakeOnProgrammeRelease: Boolean,
    ): Boolean? = coroutineScope {
        val wake = if (wakeOnProgrammeRelease) Channel<Unit>(Channel.CONFLATED) else null
        val observer = wake?.let { signal ->
            val releases = app.grandvisor.MediaOriginRecovery.programmeReleaseEvents
            val initial = releases.value
            launch {
                releases.collect { release ->
                    if (release != initial) signal.trySend(Unit)
                }
            }
        }
        // Start separately even when preparation already runs on the I/O
        // dispatcher. The clock watcher must run while the producer reads.
        val work = async {
            try {
                load(spec)
            } catch (failure: IOException) {
                // Interrupted readers may translate cancellation into an I/O error.
                ensureActive()
                throw failure
            }
        }
        try {
            while (!work.isCompleted) {
                val ready = withTimeoutOrNull(50L) {
                    if (wake == null) work.await()
                    else select<Boolean?> {
                        work.onAwait { it }
                        wake.onReceive { null }
                    }
                }
                if (ready != null) return@coroutineScope ready
                current()
                if (next()?.group != spec.group) {
                    // Cancel the producer before admitting the next group. The
                    // same source must never have two competing candidate reads.
                    work.cancelAndJoin()
                    return@coroutineScope null
                }
            }
            work.await()
        } finally {
            observer?.cancel()
            wake?.close()
        }
    }

    /** A global 1080p preference can exceed the HEVC picture envelope from
     * five sources onward. Keep every explicit feed at its selected height.
     * Only reduce inherited values on this local composition, never in prefs. */
    fun localHeights(requested: Map<String, Int>, pinned: Set<String>): Map<String, Int> {
        // Four 1080p pictures already fill a 2×2 coded atlas. Even a
        // fifth 540p source can overflow it when those four are inherited.
        if (requested.size <= 4 || requested.values.count { it == 1080 } < 4) return requested
        return requested.mapValues { (label, height) ->
            if (label !in pinned && height == 1080) 540 else height
        }
    }
}
