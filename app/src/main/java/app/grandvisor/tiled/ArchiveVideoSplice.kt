package app.grandvisor.tiled

import app.grandvisor.CameraDecision
import app.grandvisor.CameraDecision.Companion.Splice
import java.io.IOException
import kotlinx.coroutines.flow.first

/** Routes unopened segments through a stable Media3 video graph. Publication
 * requires a submitted frame from the exact new boundary. */
internal class ArchiveVideoSplice<T : Any>(private val nowNs: () -> Long = System::nanoTime) {
    data class Timing(val group:Int,val armed:Long,val claimed:Long,val opened:Long,val submitted:Long,val ptsUs:Long,val swapNs:Long = 0L)
    private var yieldedLaterLoad = false
    private var armNs = 0L
    private var claimNs = 0L
    private var submissionNs = 0L
    private var swapNs = 0L
    data class Spec<T>(val source: T, val group: Int, val startUs: Long, val endUs: Long,
                       val retainedSlots: Set<Int>, val adaptive: Boolean = false, val internalCut: Boolean = false,
                       val pinnedIdr: Boolean = false, val pinnedParent: Boolean = false,
                       val progressiveEpoch: Long? = null, val lateProgressive: Boolean = false,
                       val entryTransfer: CameraDecision.Transfer? = null) {
        fun entryCurrent() = entryTransfer?.currentFor(group, startUs) != false

        // The decision lock protects only the irreversible reader mutation.
        // Finish storage and Media3 queue checks before entering this block.
        fun claimEntry(commit: () -> Unit): Boolean {
            val ticket = entryTransfer
            if (ticket != null) return ticket.claimIfCurrent(group, startUs, commit)
            commit()
            return true
        }
    }
    data class Publication<T>(val retiredSource: T?)

    private var highestOpened = -1
    private var pending: Spec<T>? = null
    private var claimed = false
    private var openedAtNs = 0L
    private var firstSubmittedUs = -1L
    private val submissionReady = kotlinx.coroutines.flow.MutableStateFlow(false)

    suspend fun waitForSubmission(source:T, timeoutMs:Long):Boolean {
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { submissionReady.first { it } }
        return firstSubmission(source) != null
    }
    // An early reveal still owns the original cut. The scheduler may
    // discard older candidates, but arm() is always the final authority.
    @Volatile private var publishedSeekFloorUs = -1L
    val reservedThroughUs: Long get() = publishedSeekFloorUs
    @Volatile private var published: Spec<T>? = null
    @Volatile private var retired = false
    // Adaptive DASH chunk sources bind their own DataSource.Factory. Media3 may
    // retain the previous factory or a partial open past a boundary claim.
    @Volatile private var adaptiveReader: Spec<T>? = null

    // Only Media3's retained queue can prove that a backward seek cannot
    // land on samples from an earlier layout. Never infer this from wall time.
    private var cleanQueue: Spec<T>? = null

    // Captured by Media3 on its playback thread at the exact reader change.
    // A seek *before* this independently indexed queue prefix cannot be served
    // by an old layout. ChunkSampleStream must reset its sample queue. Never
    // treat currentPosition, buffered duration or the splice PTS as that proof.
    private var claimHeadUs: Long? = null
    @Synchronized fun invalidateQueueEvidence() {
        claimHeadUs = null
        cleanQueue = null
    }

    @Synchronized fun observeQueueHead(source: T, group: Long, startUs: Long) {
        val current = published ?: return
        if (retired || pending != null || source !== current.source || adaptiveReader !== current) return
        // An internal splice can start halfway through a parent. Chunks in
        // that parent before the cut belong to the incumbent. At and after
        // the claimed IDR only the new reader could have produced the head.
        cleanQueue = current.takeIf { it.adaptive && (
            group == it.group.toLong() && startUs in it.startUs until it.endUs ||
            group > it.group && startUs >= it.endUs) }
    }

    @Synchronized fun rebaseForSeek(source: T, targetUs: Long): Boolean {
        val current = published ?: return false
        if (retired || pending != null || adaptiveReader !== current ||
            current.source !== source || targetUs < 0 || targetUs > publishedSeekFloorUs) return false
        // Require a full millisecond of separation to cover the exact-seek
        // microsecond conversion. A target in the old prefix still rebuilds.
        if (current !== cleanQueue && targetUs > (claimHeadUs ?: return false) - 1_000L) return false
        val wholeTimeline = current.copy(group = 0, startUs = 0L, internalCut = false, pinnedParent = false,
            pinnedIdr = false, progressiveEpoch = null, lateProgressive = false, entryTransfer = null)
        adaptiveReader = wholeTimeline
        published = wholeTimeline
        publishedSeekFloorUs = -1L
        invalidateQueueEvidence()
        return true
    }

    fun allowsLoad() = !retired

    fun acceptsReader(graph: T?, source: T, group: Int? = null): Boolean {
        if (retired) return false
        if (graph == null) return true
        val reader = adaptiveReader ?: return graph === source
        return reader.source === source && (group == null || group >= reader.group)
    }

    fun checkReader(graph: T?, source: T, group: Int? = null) {
        if (!acceptsReader(graph, source, group)) throw IOException("Obsolete archive video reader")
    }

    @Synchronized fun nextAfter(group: Int): Int? =
        if (retired || pending != null) null else maxOf(group, highestOpened) + 1

    // Called only under this splice's reader lock. No second mutable phase
    // exists in Rust, so resets and late callbacks cannot desynchronise it.
    private fun phase():Long = when {
        retired -> -1
        pending==null -> 0
        !claimed -> 1
        firstSubmittedUs>=0 -> 4
        openedAtNs>0 -> 3
        else -> 2
    }

    @Synchronized fun arm(spec: Spec<T>): Boolean {
        if (!spec.entryCurrent() || spec.source === published?.source || (!spec.adaptive && spec.group <= highestOpened) ||
            !CameraDecision.permits(Splice.ARM,phase(),spec.startUs,publishedSeekFloorUs,
                spec.endUs,spec.retainedSlots.size.toLong())) return false
        yieldedLaterLoad = false
        armNs = nowNs()
        pending = spec
        return true
    }

    // Visibility may shrink from arm until publication, including after
    // Media3 has claimed the source. No change of reader or admission.
    @Synchronized fun pendingAdaptive(source: T): Boolean =
        !retired && pending?.let { it.adaptive && it.source === source } == true

    // Only Media3 knows which queued, compressed groups the renderer has
    // already consumed. Ask it to trim the unread tail at a prepared keyframe.
    @Synchronized fun discardSpec(current: (Spec<T>) -> Boolean): Spec<T>? =
        pending?.takeIf { it.adaptive && !claimed && current(it) && it.entryCurrent() }

    fun discardFrom(current: (Spec<T>) -> Boolean = { true }): Int? = discardSpec(current)?.group

    // Media3 can immediately request another load after cancellation, before
    // reevaluating its buffered queue. Never loop cancelling that new load.
    @Synchronized fun yieldLaterLoad(boundary: Int): Boolean {
        if (yieldedLaterLoad || discardFrom() != boundary) return false
        yieldedLaterLoad = true
        return true
    }

    @Synchronized fun yieldIndexLoad(boundary: Int, index: Long, queuedWithPrefix: Boolean): Boolean =
        queuedWithPrefix && index > boundary && yieldLaterLoad(boundary)

    @Synchronized fun discardTimeUs(): Long? =
        pending?.takeIf { it.adaptive && !claimed && it.internalCut && it.entryCurrent() }?.startUs

    @Synchronized fun claimBoundary(group: Int, continuationUs: Long? = null,
                                    indexedHeadUs: Long? = null, current: (Spec<T>) -> Boolean = { true }): T? {
        val change = pending ?: return null
        if (!change.adaptive || (continuationUs!=null)!=change.internalCut ||
            !CameraDecision.permits(Splice.CLAIM,phase(),change.group.toLong(),group.toLong(),
                continuationUs ?: -1L,if (change.internalCut) change.startUs else -1L)) return null
        if (!current(change)) return null
        val at = nowNs()
        val head = indexedHeadUs?.takeIf { it in 1L until change.startUs }
        val accepted = change.claimEntry {
            claimNs = at
            claimed = true
            claimHeadUs = head
            adaptiveReader = change
        }
        return if (accepted) change.source else null
    }

    @Synchronized fun sourceFor(group: Int): T? {
        if (retired) throw IOException("Archive video graph retired")
        val incumbent = published
        // A backwards seek crossing the current mapping must reopen a complete
        // graph, so bytes from a retired mapping can never enter this decoder.
        if (incumbent != null && group < incumbent.group) throw IOException("Archive video group precedes installed mapping")
        highestOpened = maxOf(highestOpened, group)
        val route = pending
        if (route != null && group >= route.group) {
            if (route.adaptive && !claimed) throw IOException("Adaptive boundary requires Media3 queue claim")
            if (!claimed) {
                val at = nowNs()
                val accepted = route.claimEntry {
                    claimNs = at
                    claimed = true
                }
                if (!accepted) return incumbent?.source
            }
            return route.source
        }
        return incumbent?.source
    }

    @Synchronized fun opened(source: T, group: Int, atNs: Long) {
        val route = pending ?: return
        if (!retired && route.source === source && group == route.group && claimed && openedAtNs == 0L)
            openedAtNs = atNs
    }

    // Keep the loader's original unread cut intact. Only a claimed, opened
    // replacement can also deliver an earlier, decoder-owned picture.
    private var catchUpFloorUs: Long? = null
    @Synchronized fun allowCatchUp(source:T, cutUs:Long, revealUs:Long):Boolean {
        val route = pending ?: return false
        if (route.source !== source || !route.adaptive || route.startUs != cutUs ||
            !CameraDecision.permits(Splice.REVEAL,phase(),revealUs,cutUs,publishedSeekFloorUs,
                if (catchUpFloorUs==null) 0 else 1)) return false
        catchUpFloorUs = revealUs
        return true
    }

    @Synchronized fun submitted(ptsUs: Long, codecCallbackNs: Long): Boolean {
        val route = pending ?: return false
        if (firstSubmittedUs>=0 || !CameraDecision.permits(Splice.SUBMIT,phase(),ptsUs,
                catchUpFloorUs ?: route.startUs,route.endUs,if (codecCallbackNs>=openedAtNs) 1 else 0)) return false
        submissionNs = codecCallbackNs
        swapNs = nowNs()
        firstSubmittedUs = ptsUs
        submissionReady.value = true
        return true
    }

    // The claimed group and its lease survive a renderer reset. Its first
    // swap receipt does not. Never reopen the group or affect a later owner.
    @Synchronized fun invalidateSubmission(source: T) {
        if (retired || pending?.source !== source || !claimed) return
        firstSubmittedUs = -1L
        submissionReady.value = false
        submissionNs = 0L
        swapNs = 0L
    }

    @Synchronized fun timing(source: T): Timing? {
        val frame = firstSubmission(source) ?: return null
        if (armNs <= 0L || claimNs < armNs || openedAtNs < claimNs || submissionNs < openedAtNs) return null
        return Timing(requireNotNull(pending).group,armNs,claimNs,openedAtNs,submissionNs,frame,swapNs)
    }

    @Synchronized fun firstSubmission(source: T): Long? =
        firstSubmittedUs.takeIf { !retired && it >= 0 && pending?.source === source }

    @Synchronized fun publish(source: T): Publication<T>? {
        val first = firstSubmission(source) ?: return null
        if (!CameraDecision.permits(Splice.PUBLISH,phase(),first,requireNotNull(pending).endUs)) return null
        val old = published?.source
        cleanQueue = null
        published = pending
        publishedSeekFloorUs = maxOf(first, requireNotNull(pending).startUs)
        resetPending()
        return Publication(old)
    }

    @Synchronized fun visibleOldSlots(): Set<Int>? = pending?.takeUnless { it.adaptive }?.retainedSlots

    fun active(): T? = published?.source

    @Synchronized fun sourceForSeekReset(targetUs: Long): T? =
        if (retired) null else pending?.takeIf { claimed }?.source ?: published?.source?.takeIf { targetUs <= publishedSeekFloorUs }

    @Synchronized fun cancelBeforeRead(source: T): Boolean {
        if (pending?.source !== source || !CameraDecision.permits(Splice.CANCEL,phase())) return false
        resetPending()
        return true
    }

    // After the loader has claimed a boundary, restoring the old mapping on
    // this graph would allow new compressed bytes under old coordinates.
    // Keep both leases for closeExcept, and reject all subsequent work.
    @Synchronized fun rejectClaim(source: T): Boolean {
        if (pending?.source !== source || !CameraDecision.permits(Splice.RETIRE,phase())) return false
        retired = true
        return true
    }

    @Synchronized fun closeExcept(retained: T?): List<T> {
        retired = true
        val removed = listOfNotNull(published?.source, pending?.source).filter { it !== retained }
        cleanQueue = null
        published = null
        adaptiveReader = null
        resetPending()
        return removed
    }

    private fun resetPending() {
        catchUpFloorUs = null
        pending = null
        claimed = false
        armNs = 0L
        claimNs = 0L
        submissionNs = 0L
        swapNs = 0L
        openedAtNs = 0L
        firstSubmittedUs = -1L
        submissionReady.value = false
    }
}
