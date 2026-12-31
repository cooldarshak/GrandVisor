package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Playback-thread only. During an edit leave more of the buffered old layout
 * unread in Media3, where the chunk source can still replace it. The codec
 * keeps draining. Never sleep, flush, drop a frame or hold an input index.
 */
internal class ArchiveCameraReadAhead {
    private companion object {
        const val RESERVE_US = 300_000L
        const val MAX_GRACE_US = 20_000L
    }
    class Recovered(val source:app.grandvisor.tiled.HevcArchiveVodSession,fromUs:Long,untilUs:Long) {
        val receipts=RecoveryReceipts(fromUs,untilUs)
    }
    var visible:Recovered?=null
    var request:CatchUpRequest?=null
    var offsetUs=-1L
    var rendererUs=-1L
    var advancing=false
    private var lastOutputUs = -1L
    private var positionUs = -1L
    private var queuedUs = -1L
    private var enabled = false
    private var stepUs = 0L
    private var guardedCutUs = Long.MAX_VALUE
    private var deferredThisRender = false
    private var previousRenderUs = -1L
    private var protectedThroughUs = -1L
    private var late = false
    private var preparingRecovery = false
    private var prefillOwner: CatchUpRequest? = null
    private var heldCut = -1L
    private var releaseAt = -1L
    @Volatile var lateRenders = 0L
        private set
    @Volatile var guardedBursts = 0L
        private set
    @Volatile var deferredRenders = 0L
        private set

    fun reset() {
        visible=null
        request=null
        advancing=false
        late=false
        preparingRecovery=false
        prefillOwner=null
        heldCut=-1L
        releaseAt=-1L
        lastOutputUs = -1L
        positionUs = -1L
        queuedUs = -1L
        enabled = false
        previousRenderUs = -1L
        protectedThroughUs = -1L
        deferredThisRender = false
        guardedCutUs = Long.MAX_VALUE
    }

    fun output(nowUs: Long) { lastOutputUs = nowUs }

    fun begin(position: Long, nowUs: Long, requestedUntilMs: Long, active: Boolean, readUs: Long,
              cutUs: Long? = null, allowLate: Boolean = false, recovery: Boolean = false) {
        // A codec can dequeue several inputs between two application callbacks.
        // A subsequent render must not renew the original protection deadline.
        val continued = deferredThisRender && cutUs != null && cutUs == guardedCutUs &&
            readUs == queuedUs && previousRenderUs >= 0 && nowUs >= previousRenderUs
        previousRenderUs = nowUs
        deferredThisRender = false
        // Require advancing playback and recent decoded output. Pauses,
        // decoder joins, starvation and discontinuities restore normal feeding.
        enabled = active && requestedUntilMs > nowUs / 1000L &&
            lastOutputUs >= 0 && nowUs - lastOutputUs in 0L..65_000L &&
            positionUs >= 0 && position - positionUs in 1L..80_000L
        if (!enabled || !continued) protectedThroughUs = -1L
        stepUs = if (enabled) (position - positionUs).coerceAtMost(MAX_GRACE_US) else 0L
        positionUs = position
        queuedUs = readUs
        guardedCutUs = cutUs ?: Long.MAX_VALUE
        late = enabled && allowLate && cutUs != null
        preparingRecovery = enabled && recovery
        if (!late && heldCut >= 0) releaseAt=-1L
    }

    fun queued(timeUs: Long) {
        val owner = prefillOwner
        prefillOwner = null
        if (owner != null && request === owner) owner.stagedPackets++
        if (timeUs > queuedUs) queuedUs = timeUs
    }

    fun deferInput(): Boolean {
        prefillOwner = null
        if (!enabled) return false
        // Keep the one still-replaceable entry unread, never the whole GOP.
        // The real chunk loader needs 225 ms to arm. Its watermark must stay
        // >60 ms behind that entry. Do not copy the lab's raw-codec 40 ms
        // limit into the production chunk loader or renew the wall deadline.
        // Begin before a burst crosses the last replaceable sample. Keep
        // the same 150 ms absolute cap and the codec and loader floors.
        if (late && CameraPacing.nearUnreadCut(guardedCutUs,queuedUs) &&
            guardedCutUs-positionUs in (ArchiveCameraChange.PINNED_IDR_LEAD_US+1L)..500_000L &&
            queuedUs-positionUs >= 145_000L) {
            if (heldCut != guardedCutUs) {
                heldCut=guardedCutUs
                releaseAt=previousRenderUs+minOf(150_000L,guardedCutUs-positionUs-ArchiveCameraChange.PINNED_IDR_LEAD_US)
            }
            if (previousRenderUs < releaseAt) {
                if (!deferredThisRender) {
                    lateRenders++
                    deferredRenders++
                    deferredThisRender=true
                    CameraPacing.recordDeferral()
                }
                return true
            }
            return false
        }
        // Preserve a near cut over several fast render callbacks for at most
        // one 50 Hz frame in both clocks. Keep the 300 ms nominal reserve
        // and the existing 280 ms hard floor. Never extend the probe arms.
        val atCut = guardedCutUs != Long.MAX_VALUE && CameraPacing.nearUnreadCut(guardedCutUs, queuedUs)
        val near = atCut && guardedCutUs - positionUs > RESERVE_US
        val continuing = near && previousRenderUs <= protectedThroughUs
        val grace = when {
            continuing -> MAX_GRACE_US
            near && protectedThroughUs < 0L -> stepUs
            else -> 0L
        }
        val reserve = queuedUs - positionUs
        // While an armed request is proving a long prefix, allow up to
        // one extra reorder window of ordinary input before the first
        // cover check. After proof the measured FIFO owns this hint.
        // Neither path can consume across a protected entry.
        if (preparingRecovery && !atCut && guardedCutUs - queuedUs > 240_000L) {
            val pending = request
            if (pending != null && advancing && offsetUs >= 0L && queuedUs >= offsetUs &&
                pending.stagedPackets < 3 && pending.stagingReserve() &&
                RecoveryPictures.prefillPackets(pending.cutUs - (queuedUs - offsetUs), reserve) > 0) {
                prefillOwner = pending
                return false
            }
            if (pending?.plan != null && pending.savedUs == 0L && pending.swapUs < 0L &&
                offsetUs >= 0 && pending.cutUs - (queuedUs - offsetUs) > RecoveryPictures.MIN_GAIN_US + 60_000L &&
                pending.extraPackets in 1..3 && reserve < RESERVE_US + 20_000L * pending.extraPackets)
                return false
        }
        if (reserve !in (RESERVE_US - grace)..1_000_000L) return false
        // A healthy pending addition also needs a short decode prefix away
        // from the next IDR. Keep the ordinary 300 ms of renderer lead. The
        // shorter near-IDR grace above is still scoped to that exact cut.
        if (!preparingRecovery && guardedCutUs != Long.MAX_VALUE && !atCut) return false
        if (!deferredThisRender) {
            if (near && reserve >= RESERVE_US && protectedThroughUs < 0L) {
                // The deadline is relative to when this exact watermark
                // falls below reserve. Neither clock can stretch the hold.
                protectedThroughUs = previousRenderUs + (reserve - RESERVE_US) + MAX_GRACE_US
            } else if (continuing && reserve < RESERVE_US - stepUs) {
                guardedBursts++
            }
            deferredThisRender = true
            deferredRenders++
            CameraPacing.recordDeferral()
        }
        return true
    }
}

/** In production protect only a known upcoming splice during the edit.
 * Both probe arms override the automatic policy to isolate their exposure. */
internal object CameraPacing {
    @Volatile var enabled = false
    @Volatile var comparing = false
    fun nearUnreadCut(cutUs: Long, readUs: Long): Boolean =
        readUs >= 0 && cutUs - readUs in ArchiveCameraChange.UNREAD_MARGIN_US + 1..180_000L

    fun earliestUnreadCut(readUs: Long, cuts: List<Long>, parents: List<Long>): Long? {
        if (readUs < 0) return null
        var earliest = Long.MAX_VALUE
        for (cut in cuts) if (cut < earliest && ArchiveCameraChange.unread(cut, readUs)) earliest = cut
        for (cut in parents) if (cut < earliest && ArchiveCameraChange.unread(cut, readUs)) earliest = cut
        return earliest.takeUnless { it == Long.MAX_VALUE }
    }
    fun unreadCut(readUs: Long, cuts: List<Long>, parents: List<Long>, preparedUs: Long?): Long? =
        preparedUs?.takeIf {
            nearUnreadCut(it, readUs) && (it in cuts || it in parents)
        } ?: earliestUnreadCut(readUs, cuts, parents)

    private val paced = java.util.concurrent.atomic.AtomicLong()
    val pacedRenders: Long get() = paced.get()
    fun recordDeferral() { paced.incrementAndGet() }
}

/** A recent audio starvation event revokes optional editing work, never demand or playback. */
internal class ProgrammeRecovery {
    private val deadline = MutableStateFlow(0L)
    @Volatile var observingPcm = false
        private set
    private var startedMs = -1L
    private var bufferMs = 0L
    private var firstPositionUs = -1L
    private var lastPositionUs = -1L
    private var lastPositionMs = -1L
    private var lastWriteMs = -1L
    private var lastWritePtsUs = -1L
    private var wroteDistinctPcm = false

    @Synchronized fun underrun(nowMs: Long, sinkBufferMs: Long = 0L) {
        if (nowMs < 0L || nowMs > Long.MAX_VALUE - 2_500L || nowMs < startedMs) return
        startedMs = nowMs
        bufferMs = sinkBufferMs.takeIf { it in 1L until 2_500L } ?: 0L
        deadline.value = nowMs + 2_500L
        resetPcmProof()
        observingPcm = bufferMs > 0L
    }

    fun active(nowMs: Long) = nowMs < deadline.value

    /** A waiter owns its own deadline. Recovery can end on a PCM proof or
     * expire on the recovery clock even if the sink stops emitting callbacks. */
    suspend fun awaitReady(nowMs: () -> Long) {
        while (true) {
            val observed = deadline.value
            val left = observed - nowMs()
            if (left <= 0L) return
            withTimeoutOrNull(left) { deadline.first { it != observed } }
        }
    }

    @Synchronized fun resetPcmProof() {
        firstPositionUs = -1L
        lastPositionUs = -1L
        lastPositionMs = -1L
        lastWriteMs = -1L
        lastWritePtsUs = -1L
        wroteDistinctPcm = false
    }

    private fun canObserve(nowMs: Long): Boolean {
        if (!active(nowMs)) observingPcm = false
        return observingPcm && nowMs >= startedMs
    }

    @Synchronized fun pcmWritten(ptsUs: Long, nowMs: Long) {
        if (!canObserve(nowMs) || ptsUs < 0L || nowMs < lastWriteMs) return
        if (lastWriteMs >= 0L && (nowMs - lastWriteMs > bufferMs || ptsUs < lastWritePtsUs)) resetPcmProof()
        if (lastWritePtsUs >= 0L && ptsUs > lastWritePtsUs) wroteDistinctPcm = true
        lastWritePtsUs = ptsUs
        lastWriteMs = nowMs
    }

    @Synchronized fun position(positionUs: Long, nowMs: Long) {
        if (!canObserve(nowMs) || positionUs < 0L || nowMs < lastPositionMs || lastWriteMs < 0L) return
        val elapsed = nowMs - lastPositionMs
        if (nowMs - lastWriteMs > bufferMs || positionUs < lastPositionUs ||
            lastPositionMs >= 0L && (elapsed > bufferMs || positionUs - lastPositionUs > elapsed * 2_000L + 20_000L)) {
            resetPcmProof()
            return
        }
        if (firstPositionUs < 0L) firstPositionUs = positionUs
        lastPositionUs = positionUs
        lastPositionMs = nowMs
        if (wroteDistinctPcm && positionUs - firstPositionUs >= bufferMs * 1_000L) {
            // Wait for one configured sink buffer of new media progress,
            // drawn from actual PCM output. Do not infer recovery from
            // ExoPlayer's upstream queue or one partial write.
            observingPcm = false
            deadline.value = nowMs
        }
    }
}
