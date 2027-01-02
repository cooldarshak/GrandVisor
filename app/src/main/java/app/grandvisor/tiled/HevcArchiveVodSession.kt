package app.grandvisor.tiled

import android.net.Uri
import app.grandvisor.CameraCoordinator
import app.grandvisor.CameraDecision
import app.grandvisor.CameraCoordinator.Candidate
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.abs

internal open class ArchiveVodBackendRequired(message: String) : IOException(message)
internal class ProtectedArchiveBackendRequired : ArchiveVodBackendRequired("Protected archive requires the existing Widevine composition backend")
internal data class ArchiveTimelineBarrier(val label: String, val positionMs: Long)
internal class ArchiveVodMediaException(val reason: String, val retryable: Boolean, cause: Throwable? = null,
                                       val barrier: ArchiveTimelineBarrier? = null) : IOException(reason, cause)

internal class ArchiveVodLoadErrorPolicy : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(info: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val failure = generateSequence(info.exception as Throwable) { it.cause }.filterIsInstance<ArchiveVodMediaException>().firstOrNull()
        if (failure?.retryable == false) return C.TIME_UNSET
        val bounded = app.grandvisor.NetworkRetryBudget.staggeredDelayFor(info.exception, info.errorCount, info.loadEventInfo.loadTaskId)
        if (bounded != null) return app.grandvisor.NetworkRetryBudget.reserveShared(
            bounded,info.loadEventInfo.loadTaskId,info.exception)
        return super.getRetryDelayMsFor(info)
    }
    override fun onLoadTaskConcluded(loadTaskId:Long) {
        app.grandvisor.SharedOriginRetrySlots.process.conclude(loadTaskId)
        super.onLoadTaskConcluded(loadTaskId)
    }
}

/**
 * Tizen-style replay delivery, implemented natively: one finite MPD, numbered on-demand
 * composed segments, a bounded cache and one warm-ahead task. No source player clock drives it.
 * Audio is supplied to the same Media3 player through an audio-only native HLS media source.
 * The clear composer independently rejects protected tracks; no DRM data is removed.
 */
internal class HevcArchiveVodSession(
    private val reader: CmafHttpReader,
    inputs: List<Input>,
    val clockLabel: String,
    private val maximumOutputWidth: Int = 4096,
    val audioUri: Uri? = null,
    val audioUris: Map<String, Uri> = emptyMap(),
    stableAudioUris: Set<Uri> = emptySet(),
    captionSources: Map<String, ArchiveCaptionSource> = emptyMap(),
    val offeredSourceDimensions: Map<String, List<Pair<Int, Int>>> = emptyMap(),
    private val compactTrialBaseline: ClearCompactAtlasTrial.Baseline? = null,
    private val finiteReuse: FiniteArchiveMetadataReuse.Scope? = null,
    private val requireNativeOutput: Boolean = false,
    private val preparedProgrammePlaylists: PreparedArchivePlaylistStore? = null,
    private val actionTrace: app.grandvisor.SelectionPresentationTrace? = null,
    val reservedAtlasSlots: Int? = null,
    private val fragmentNetworkScope: () -> Any? = app.grandvisor.PlanRMediaTransport::metadataCacheScope,
    private val progressiveAdaptiveDelivery: Boolean = false,
) : AutoCloseable {
    @Volatile private var actionProbe: Pair<Int, Long>? = null
    private inline fun <T> traceSourceStage(stage: app.grandvisor.PlanAActionTrace.Stage, number: Int,
                                              epoch: Long, lane: Int, block: () -> T): T {
        val trace = actionTrace.takeIf { lane in 0..7 && actionProbe == (number to epoch) }
        val began = trace?.beginStage(stage, lane) == true
        try {
            val result = block()
            if (began) trace?.endStage(stage, app.grandvisor.PlanAActionTrace.End.COMPLETE, lane)
            return result
        } catch (failure: Throwable) {
            if (began) trace?.endStage(stage, if (Thread.currentThread().isInterrupted ||
                failure is java.util.concurrent.CancellationException || failure is InterruptedException)
                app.grandvisor.PlanAActionTrace.End.CANCELLED else app.grandvisor.PlanAActionTrace.End.FAILED, lane)
            throw failure
        }
    }
    private val transportOwner = app.grandvisor.PlanRProduction.current
    private val transportAttempt = transportOwner?.comparison
    private val transportEpoch = transportAttempt?.sourceEpoch ?: 0L
    private fun activeDiagnosticTrial() = app.grandvisor.PlanRProduction.current?.takeIf {
        if(it.comparison==null)transportAttempt==null else it===transportOwner && it.comparison.acceptsSource(transportEpoch)
    }
    class Input(val label: String, val playlist: HlsMediaPlaylist, val format: Format?,
                val initialization: ByteArray, val report: CmafBoxInspector.Report,
                val initializationMap: HlsMediaPlaylist.Segment)
    private data class Group(val startUs: Long, val durationUs: Long, val indexes: List<Int>,
                             val partIndex: Int? = null)
    internal data class TrackOffers(val stableAudioUris: Set<Uri>, val captions: Map<String, ArchiveCaptionSource>)
    internal data class ProgrammeOffer(val stableAudio: Uri?, val captions: ArchiveCaptionSource?)
    @Volatile private var preparedTracks = TrackOffers(stableAudioUris.toSet(), captionSources.toMap())
    val stableAudioUris: Set<Uri> get() = preparedTracks.stableAudioUris
    val captionSources: Map<String, ArchiveCaptionSource> get() = preparedTracks.captions
    internal fun trackOffersSnapshot(): TrackOffers = preparedTracks

    private val sidecars = ArchiveSidecarDiscovery<ProgrammeOffer>(failure = { _, error ->
        android.util.Log.w("GrandVisorPlaybackOffer", "ARCHIVE_OPTIONAL_SIDECAR_FAILED type=${error.javaClass.simpleName}")
    })

    /** Primary/selected programme validation is required before handoff.
     * The video-only proof does not depend on separate sidecar playlists. */
    internal fun installPreparedTracks(audio: Set<Uri>, captions: Map<String, ArchiveCaptionSource>) {
        synchronized(cacheLock) {
            checkOpen()
            require(audio.all { it in audioUris.values })
            require(captions.keys.all { it in audioUris })
            preparedTracks = TrackOffers(audio.toSet(), captions.toMap())
        }
    }

    /** Alternate programmes are discovered after the primary is validated.
     * Their exact authorized offer and metadata are captured by the loader.
     * A consumer can wait for its requested programme, never the entire list. */
    internal fun discoverOptionalTracks(labels: List<String>, deferUntilPlayback: Boolean, load: suspend (String) -> ProgrammeOffer) {
        require(labels.all { it in audioUris })
        sidecars.start(labels, load, deferUntilPlayback) { label, offer ->
            synchronized(cacheLock) {
                checkOpen()
                require(offer.stableAudio == null || audioUris[label] == offer.stableAudio)
                val current = preparedTracks
                preparedTracks = TrackOffers(
                    current.stableAudioUris + listOfNotNull(offer.stableAudio),
                    if (offer.captions == null) current.captions else current.captions + (label to offer.captions))
            }
        }
    }

    internal fun startOptionalProgrammeDiscovery() = sidecars.playbackStarted()

    internal fun programmePending(label: String): Boolean = sidecars.isPending(label)
    internal suspend fun awaitProgramme(label: String) = sidecars.await(label)

    private data class SourceInput(val label: String, val playlist: HlsMediaPlaylist,
                                   val format: Format?, val initializationMap: HlsMediaPlaylist.Segment)

    // The actual-media progressive profile may consume explicitly advertised
    // independently decodable units. Ordinary playback remains on the proven
    // whole-segment route until the part route is physically qualified.
    private val groups = align(inputs, clockLabel, requireNativeOutput && inputs.size > 1 && !progressiveAdaptiveDelivery &&
        app.grandvisor.PlanRProduction.current?.profile == app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE)

    // A stable local-only representation for the complete session. The
    // advertised HLS part path and cast/HTTP immutable resources stay unchanged.
    private val productionProgressive = progressiveAdaptiveDelivery && app.grandvisor.PlanRProduction.current == null
    private val localProgressiveEnabled=requireNativeOutput && inputs.size>1 &&
        compactTrialBaseline==null && groups.none{it.partIndex!=null} &&
        (productionProgressive ||
            app.grandvisor.PlanRProduction.current?.profile==app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE)
    internal val observesProgressiveEgl get() = localProgressiveEnabled
    private val localProgressive=java.util.concurrent.atomic.AtomicReference<ProgressiveCmafLocalRead?>()
    private val coldPrepared=java.util.concurrent.atomic.AtomicReference<ProgressiveCmafLocalRead?>()
    private sealed interface CameraParent {
        val transfer: app.grandvisor.CameraDecision.Transfer?
    }
    private class ProgressiveParent(val number: Int, val epoch: Long, val network: Any?, val readIdentity: Any,
                                  override val transfer: CameraDecision.Transfer?,
                                  val receipts: List<CameraDecision.LaneReceipt>?) : CameraParent

    // One producer, one read identity. A prefix may win before the fetch
    // workers reach EOF. Neither path credits a lane twice.
    private class PrefixSupply(val ticket: CameraDecision.Transfer, val reader: Any, size: Int) {
        private val origins = arrayOfNulls<CameraDecision.LaneReceipt>(size)
        private data class PendingRead(val intent: Long, val group: Int, val read: app.grandvisor.A4SwitchTiming.Read)
        private val networkReads = arrayOfNulls<PendingRead>(size)
        private val delivered = BooleanArray(size)

        @Synchronized fun bindNetworkRead(lane: Int, intent: Long, group: Int, read: app.grandvisor.A4SwitchTiming.Read) {
            if (receipts == null) networkReads[lane] = PendingRead(intent, group, read)
        }
        @Volatile var receipts: List<CameraDecision.LaneReceipt>? = null
            private set

        @Synchronized fun origin(lane: Int, cached: Boolean, joined: Boolean) {
            origins[lane] = CameraDecision.LaneReceipt(cached, joined, 0)
        }

        // The capture monitor is held by the sink. Only copy evidence here.
        @Synchronized fun snapshot(counts: IntArray?): Boolean {
            if (counts == null || counts.size != origins.size || origins.any { it == null }) return false
            receipts = origins.mapIndexed { lane, origin ->
                val source = requireNotNull(origin)
                val open = networkReads[lane]?.takeUnless { source.cached || source.joined }
                val request = open?.read?.openedNetworkRequest()
                source.copy(bytes = counts[lane], networkRead = if (open != null && request != null)
                    CameraDecision.NetworkRead(open.intent, open.group, lane, request, counts[lane], prefix = true)
                else null)
            }
            return true
        }

        fun deliver(lane: Int, cached: Boolean, joined: Boolean, bytes: Int) {
            // Separate from the capture monitor and the evidence snapshot.
            // Staging cannot overtake an in-flight full-body receipt.
            synchronized(delivered) {
                if (!delivered[lane]) delivered[lane] = ticket.received(lane, cached, joined, bytes)
            }
        }
    }
    private val preparingPrefix = java.util.concurrent.atomic.AtomicReference<PrefixSupply?>()
    private val progressiveResource = java.util.concurrent.atomic.AtomicReference<ProgressiveParent?>()
    private data class ProgressiveReadReceipt(val group: Int, val epoch: Long, val token: String?)
    private val progressiveReadReceipt = java.util.concurrent.atomic.AtomicReference<ProgressiveReadReceipt?>()

    private fun recordProgressiveDelivery(group: Int, epoch: Long, token: String?) {
        val parent = progressiveResource.get() ?: return
        if (parent.number != group || parent.epoch != epoch || epoch != productionEpoch) return
        progressiveReadReceipt.updateAndGet { previous ->
            val sameParent = previous?.group == group && previous.epoch == epoch
            ProgressiveReadReceipt(group, epoch, if (!sameParent || previous?.token == token) token else null)
        }
    }

    internal fun progressiveReaderForSubmission(group: Int, epoch: Long): String? =
        progressiveReadReceipt.get()?.takeIf {
            it.group == group && it.epoch == epoch && epoch == productionEpoch
        }?.token

    /** Only the admitted parent owns the progressive byte layout. A retry in
     * that generation must see the same layout, including fragment headers. */
    internal fun usesProgressiveParentResource(number: Int): Boolean {
        if (!progressiveAdaptiveDelivery || !localProgressiveEnabled) return false
        val resource = progressiveResource.get() ?: return false
        return resource.number == number && resource.epoch == productionEpoch
    }

    private fun recoveryParent(number: Int, cutUs: Long, epoch: Long, identity: Any): Boolean {
        val handle = progressiveResource.get() ?: return false
        return !closed && committedSeek.get() == null && productionEpoch == epoch &&
            handle.readIdentity === identity && handle.epoch == epoch && handle.number == number &&
            handle.network != null && handle.network == fragmentNetworkScope() &&
            number > 0 && groups.getOrNull(number)?.startUs == cutUs && samePeriodAsPrevious(number)
    }

    /** The normal successor can be a queued progressive resource. Only a
     * complete, independently indexed prior parent can supply recovery. */
    internal fun canRecoverProgressive(number: Int, cutUs: Long): Boolean {
        val pending = coldPrepared.get() ?: return false
        if (!usesProgressiveParentResource(number) || pending.number != number ||
            !recoveryParent(number, cutUs, pending.epoch, pending.readIdentity) ||
            pending.preparedTransfer(2) == null) return false
        return try {
            synchronized(cacheLock) {
                recoveryPredecessor.identity(number, cutUs, pending.epoch, fragmentNetworkScope()) != null ||
                    cachedProbeSegment(number - 1)?.use { lease ->
                        pieces(number - 1, lease).any { it.endUs == cutUs }
                    } == true
            }
        } catch (_: ArchiveVodMediaException) {
            // A speculative proof may lose a lease slot to normal playback.
            // Keep the independently verified progressive cut as fallback.
            false
        }
    }

    internal fun hasPreparedProgressiveCut(spec: ArchiveVideoSplice.Spec<HevcArchiveVodSession>, positionUs: Long): Boolean {
        val group = groups.getOrNull(spec.group) ?: return false
        return positionUs in 0L..spec.startUs && spec.source === this &&
            spec.progressiveEpoch == productionEpoch && !spec.internalCut &&
            spec.startUs == group.startUs && spec.endUs == group.startUs + group.durationUs &&
            usesProgressiveParentResource(spec.group) &&
            progressiveResource.get()?.network?.let { it == fragmentNetworkScope() } == true &&
            coldPrepared.get()?.let { read ->
                read.epoch == spec.progressiveEpoch && read.number == spec.group &&
                    read.tailFits((spec.startUs - positionUs) / 1000L, frameRate, android.os.SystemClock.elapsedRealtime())
            } == true
    }

    private fun progressiveParentCut(next: HevcArchiveVodSession, number: Int, positionUs: Long,
                                     speed: Float, readUs: Long, parents: List<Long>,
                                     retained: Set<Int>): ArchiveVideoSplice.Spec<HevcArchiveVodSession>? {
        val group = groups.getOrNull(number) ?: return null
        if (speed != 1f || group.startUs !in parents || readUs < 0L ||
            !ArchiveCameraChange.unread(group.startUs, readUs)) return null
        val result = ArchiveVideoSplice.Spec(next, number, group.startUs, group.startUs + group.durationUs,
            retained, adaptive = true, progressiveEpoch = next.productionEpoch,
            lateProgressive = group.startUs-positionUs <= ArchiveCameraChange.queueLeadUs(speed) &&
                lateEditUntilMs > android.os.SystemClock.elapsedRealtime())
        return result.takeIf {
            ArchiveCameraChange.canArmAt(it, positionUs / 1000L, speed) && next.hasPreparedProgressiveCut(it, positionUs)
        }
    }
    private data class LocalFrameProof(val epoch:Long,val number:Int,val openedNs:Long,val evidence:ProgressiveGroupFrameEvidence)
    // At most eight recent local groups; no media payload or credentials.
    // A later EGL timestamp can arrive after the reader has closed.
    private val frameProofLock=Any()
    private val localFrameProofs=LinkedHashMap<Int,LocalFrameProof>()
    private fun rememberFrameProof(proof:LocalFrameProof)=synchronized(frameProofLock){
        localFrameProofs[proof.number]=proof
        while(localFrameProofs.size>8)localFrameProofs.remove(localFrameProofs.keys.first())
    }
    private fun frameProof(number:Int,epoch:Long):LocalFrameProof?=synchronized(frameProofLock){
        localFrameProofs[number]?.takeIf{it.epoch==epoch}
    }
    private fun retireFrameProof(number:Int,epoch:Long):Unit=synchronized(frameProofLock){
        if(localFrameProofs[number]?.epoch==epoch)localFrameProofs.remove(number)
    }
    private fun clearFrameProofs()=synchronized(frameProofLock){localFrameProofs.clear()}
    private fun proofForPosition(positionUs:Long):LocalFrameProof?{
        if(closed || positionUs<0L || positionUs>=durationUs)return null
        val number=segmentAt(positionUs)
        val group=groups[number]
        return frameProof(number,productionEpoch)?.takeIf {
            positionUs>=group.startUs && positionUs<group.startUs+group.durationUs
        }
    }
    internal fun noteProgressiveFirstRenderedFrame(at: Long, eventPositionMs: Long) {
        // Media3 first-frame callback is not physical scanout.
        if (eventPositionMs < 0 || eventPositionMs > Long.MAX_VALUE / 1000L) return
        proofForPosition(eventPositionMs*1000L)?.evidence?.codecRendered(at)
    }
    internal fun noteProgressiveEglObserved(formatId:String?,ptsUs:Long,callbackNs:Long,
                                            latchNs:Long,observedElapsedMs:Long){
        // Media3 1.11.1 VideoFrameMetadataListener gets period-relative PTS
        // (output stream offset subtracted); this static single-period MPD
        // uses presentationTimeOffset. No inference for rolling/protected.
        if(!localProgressiveEnabled || formatId!=codecFormatId)return
        proofForPosition(ptsUs)?.takeIf { callbackNs>=it.openedNs && latchNs>=it.openedNs }
            ?.evidence?.eglObserved(observedElapsedMs)
    }
    private fun coldReady(number:Int,epoch:Long):Boolean=
        coldPrepared.get()?.let{it.number==number && it.epoch==epoch && it.ready}==true
    @Volatile private var localProgressivePoison:Pair<Int,Long>?=null
    private val localProgressiveRetries=ProgressiveRetryLedger()
    private val localProgressiveWorker=ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(1),java.util.concurrent.ThreadFactory { task ->
            Thread(task,"GrandVisorVodProgressiveLocal").apply{isDaemon=true}
        })

    private fun sourceUnit(number: Int, index: Int): HlsMediaPlaylist.SegmentBase {
        val group = groups[number]
        val parent = sourceInputs[index].playlist.segments[group.indexes[index]]
        return group.partIndex?.let { parent.parts[it] } ?: parent
    }
    // Re-parse each exact owned initialization ONCE, not once per 5.76-second segment.
    // The initial read also checks that these immutable reports correspond to the bytes we own.
    private val validatedInitializations = inputs.map { input -> CmafBoxInspector.inspect(input.initialization).also {
            require(it.errors.isEmpty() && it.tracks.size == 1) { "Invalid archive source initialization" }
        }
    }
    private val sourceInitialization = ArchiveInitializationBacking(inputs.map { it.initialization })
    // Keep only delivery metadata, not capture-owned initialization bytes and
    // duplicate parsed reports. SourceInitialization is the last-reader owner.
    private val sourceInputs = inputs.map { SourceInput(it.label, it.playlist, it.format, it.initializationMap) }
    private val clockLane = sourceInputs.indexOfFirst { it.label == clockLabel }.coerceAtLeast(0)
    @Volatile private var timelineAnchor = 0

    private data class TimelineWindow(val anchor: Int, val first: Int,
                                      val barriers: Map<String, Long>)
    @Volatile private var guardedWindow: TimelineWindow? = null

    /** Admit the current cut and the full loader runway. A discontinuity
     * many laps later must not veto an otherwise compatible camera now.
     * The anchor remains fixed for this session, including across seeks. */
    private fun checkForwardTimeline(positionMs: Long, handoff: Boolean) {
        if (sourceInputs.size < 2) return
        val anchor = segmentAt(ArchiveTimelineSearch.msToUs(positionMs))
        val last = when {
            !handoff -> anchor
            adaptiveVideoEligible -> guardLast(anchor)
            // A fixed atlas cannot shed an incompatible lane without a restart.
            else -> groups.lastIndex
        }
        for (number in anchor..last) checkTimelineGroup(number, anchor, "PREFLIGHT")
        timelineAnchor = anchor
        if (handoff && app.grandvisor.DiagnosticLogs.recording)
            android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_TIMELINE_WINDOW first=$anchor last=$last total=${groups.size}")
    }

    private fun guardLast(first: Int) =
        FiniteCameraTimeline.guardLast(first, groups.size) { groups[it].startUs }

    private fun timelineConflict(number: Int, anchor: Int, lane: Int): FiniteCameraTimeline.Conflict? {
        val segment = sourceUnit(number, lane)
        return FiniteCameraTimeline.conflict(
            sourceUnit(number, clockLane).relativeDiscontinuitySequence,
            sourceUnit(anchor, clockLane).relativeDiscontinuitySequence,
            segment.relativeDiscontinuitySequence, sourceUnit(anchor, lane).relativeDiscontinuitySequence,
            groups[number].durationUs, segment.durationUs, segment.hasGapTag, segment.initializationSegment != null,
        )
    }

    /** Inspect immutable playlist metadata once per playback group. Return
     * the earliest unsafe time for each affected camera, including hidden
     * cameras still encoded by the installed session. No media or IO here. */
    internal fun timelineBarriers(positionMs: Long): Map<String, Long> {
        if (sourceInputs.size < 2) return emptyMap()
        val first = segmentAt(ArchiveTimelineSearch.msToUs(positionMs))
        val anchor = timelineAnchor
        guardedWindow?.takeIf { it.first == first && it.anchor == anchor }?.let { return it.barriers }
        val last = guardLast(first)
        val barriers = buildMap<String, Long> {
            for (i in sourceInputs.indices) for (number in first..last) {
                if (timelineConflict(number, anchor, i) != null) {
                    put(sourceInputs[i].label, groups[number].startUs / 1000L)
                    break
                }
            }
        }
        guardedWindow = TimelineWindow(anchor, first, barriers)
        return barriers
    }

    /** An autonomous HTTP receiver has no local edit loop. Check its
     * remaining immutable timeline on IO before transferring ownership. */
    internal fun checkRelayTimeline(positionMs: Long) {
        if (sourceInputs.size < 2) return
        val anchor = timelineAnchor
        val first = segmentAt(ArchiveTimelineSearch.msToUs(positionMs))
        for (number in first..groups.lastIndex) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Cast timeline validation cancelled")
            checkTimelineGroup(number, anchor, "RELAY")
        }
    }

    private fun checkTimelineGroup(number: Int, anchor: Int, stage: String) {
        for (i in sourceInputs.indices) {
            val reason = timelineConflict(number, anchor, i) ?: continue
            // Report only aligned indexes, sequence numbers and timing. A
            // playlist URI or a provider credential must never enter the log.
            val rows = maxOf(0, number - 1)..minOf(groups.lastIndex, number + 1)
            val lanes = sourceInputs.indices.joinToString(";") { lane ->
                val base = sourceInputs[lane].playlist.discontinuitySequence
                val samples = rows.joinToString(",") { n ->
                    val item = sourceUnit(n, lane)
                    "$n/${base.toLong() + item.relativeDiscontinuitySequence}/${item.durationUs}"
                }
                "$lane=$samples"
            }
            android.util.Log.w("GrandVisorSingleDecoder",
                "ARCHIVE_TIMELINE_CONFLICT stage=$stage reason=$reason group=$number anchor=$anchor " +
                    "clockLane=$clockLane lane=$i feedHash=${sourceInputs[i].label.hashCode()} " +
                    "laneGroupPeriodDurationUs=$lanes")
            throw ArchiveVodMediaException("Archive camera timing is incompatible at segment $number ($reason)", false,
                barrier = if (stage == "PREFLIGHT" && i != clockLane)
                    ArchiveTimelineBarrier(sourceInputs[i].label, groups[number].startUs / 1000L) else null)
        }
    }

    private val stitchVideo = sourceInputs.size > 1 || reservedAtlasSlots != null
    val encodedSlotCount: Int get() = reservedAtlasSlots ?: sourceInputs.size

    init {
        require(reservedAtlasSlots == null || reservedAtlasSlots in maxOf(2, sourceInputs.size)..8)
    }
    private val atlasDiagnosticSession = nextAtlasDiagnosticSession.incrementAndGet()
    internal val codecFormatId: String = ClearAtlasCodecIdentity.representationId(atlasDiagnosticSession)
    private var fillerDiagnosticEpoch: Int? = null // serialized archive producer
    private var tileMapReceipt: Pair<Int, String>? = null
    private var lastRapEvidenceMs = Long.MIN_VALUE // serialized archive producer
    private val archiveTrace = app.grandvisor.PlanA31OwnerTrace.Owner()
    private val nativeClear = NativeClearArchiveBridge(requireNativeOutput = requireNativeOutput && stitchVideo)
    private val nativeBudgetObservation = NativeStitchingBudgetObservation()
    internal val bufferProduction = app.grandvisor.ArchiveForwardBufferPolicy.ProductionWindow()
    @Volatile private var nativeBudgetContext: android.content.Context? = null
    private data class ObservedRead(val completedNs: Long, val durationMs: Long)
    @Volatile private var lastColdRead: ObservedRead? = null

    internal fun recentCameraReadMs(): Long = lastColdRead?.takeIf {
        System.nanoTime() - it.completedNs in 0L..12_000_000_000L
    }?.durationMs ?: 0L

    private val httpCoalescedBytes = java.util.concurrent.atomic.AtomicLong()
    private val media3DeliveredBytes = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var nativeDemand: ArchiveBufferPolicy.NativeDemand? = null

    // Clock-only update. A real Media3 transition can happen between two
    // monitor samples. Do not touch cache eviction or rewind ownership
    // from player callbacks or while a candidate is still being verified.
    internal fun observePlaybackClock(positionMs: Long, bufferedMs: Long, speed: Float, advancing: Boolean,
                                      allocatorBytes: Long = 0L, softBudgetBytes: Long = 0L,
                                      qualifiedHighMs: Long = 0L) {
        if (closed || positionMs < 0L || bufferedMs < 0L || !speed.isFinite() || speed <= 0f) return
        nativeDemand = ArchiveBufferPolicy.NativeDemand(positionMs, bufferedMs, speed, advancing,
            android.os.SystemClock.elapsedRealtime(), allocatorBytes, softBudgetBytes, qualifiedHighMs)
    }

    internal fun playbackDemandEpoch(): Long = productionEpoch

    // Only the installed owner may publish this hint. Expire between monitor
    // samples if the owner disappears, and revoke before the next edit.
    @Volatile private var mainOnlyEpoch = -1L
    @Volatile private var mainOnlyAtMs = -1L
    internal fun observeMainOnlyCommit(epoch:Long, confirmed:Boolean) {
        if (!confirmed || closed || epoch!=productionEpoch || sourceInputs.size!=1 ||
            sourceInputs[0].label!=clockLabel || committedSeek.get()!=null || cameraGroupBeingPrepared!=null) {
            mainOnlyAtMs=-1L
            return
        }
        mainOnlyEpoch=epoch
        mainOnlyAtMs=android.os.SystemClock.elapsedRealtime()
    }
    private fun mainOnlyCurrent(epoch:Long):Boolean {
        val sampled=mainOnlyAtMs
        return sampled>=0L && android.os.SystemClock.elapsedRealtime()-sampled in 0L..750L &&
            !closed && productionEpoch==epoch && mainOnlyEpoch==epoch && committedSeek.get()==null &&
            cameraGroupBeingPrepared==null && nativeDemand?.advancing==true && !baseReleased.get() &&
            mainOnlyAtMs==sampled
    }

    fun updateNativePlaybackDemand(positionMs: Long, bufferedMs: Long, speed: Float, advancing: Boolean,
                                   allocatorBytes: Long = 0L, softBudgetBytes: Long = 0L, qualifiedHighMs: Long = 0L,
                                   observedEpoch: Long = productionEpoch) {
        synchronized(cacheLock) {
            if (closed || observedEpoch != productionEpoch) return
            observePlaybackClock(positionMs, bufferedMs, speed, advancing, allocatorBytes, softBudgetBytes, qualifiedHighMs)
            if (positionMs >= 0L && (advancing || bufferedMs > 0L))
                finiteReuse?.playbackPosition(ArchiveTimelineSearch.msToUs(positionMs), advancing)
            preparedHandoff.expire()
            if (recoveryPredecessor.holding) recoveryPredecessor.expire(observedEpoch, fragmentNetworkScope())
            if (advancing && positionMs >= 0L && owners.get() == 1 && !baseReleased.get()) {
                val before = rewindGroup(positionMs)
                cache.reserveRewindPair(before)
                cache.retirePlayed(before, localDeliveryEpoch)
            }
        }
    }

    private fun rewindGroup(positionMs: Long): Int =
        segmentAt(ArchiveTimelineSearch.msToUs((positionMs - ArchiveBufferPolicy.REWIND_WINDOW_MS).coerceAtLeast(0L)))

    /** Enable only for an explicit Rust request. No arena allocation in G-A. */
    fun configureNativeBudget(context: android.content.Context) {
        nativeBudgetContext=context.applicationContext
        nativeBudgetObservation.log(context.applicationContext)
    }

    val nativeStitchingDecision: NativeStitchingSelection.Decision get() = nativeClear.decision
    val nativeStitchingCandidate: Boolean get() = nativeClear.candidate

    /** The cold local clear probe uses its JVM result for the first native comparison. */
    internal fun enableColdProbe(context: android.content.Context) {
        if (stitchVideo) nativeClear.enable(context.applicationContext)
    }

    fun configureNativeClear(context: android.content.Context) {
        if (!stitchVideo) return
        synchronized(cacheLock) {
            if (closed || initialization == null) return
            nativeClear.enable(context)
        }
        configureNativeBudget(context)
    }

    fun disableNativeClear(reason: String, requested: Boolean) {
        if (requireNativeOutput && stitchVideo) {
            android.util.Log.i("GrandVisorSingleDecoder", "S_NATIVE_REQUIRED routeChange=$reason preference=$requested")
            return
        }
        synchronized(cacheLock) { nativeClear.disable(reason, requested) }
        // Memory pressure policy applies to Kotlin as well as Rust. Keep the
        // application context until the archive owner retires.
    }

    private val cache = BoundedArchiveFragmentCache()
    private val sourceInitDigests by lazy {
        sourceInitialization.read { inits -> inits.map(ClearCompositionCertificates::digest) }
    }
    private fun reuseBudget(): Long {
        val context = nativeBudgetContext
        val headroom = if (finiteReuse != null && app.grandvisor.PlanRProduction.reuse && context != null)
            runCatching { NativeStitchingDeviceBudget.sample(context) }.getOrNull() else null
        val budget = if (headroom != null && !headroom.lowRam && !headroom.lowMemory &&
            !NativeStitchingDeviceBudget.observePressure(headroom)) {
            finiteReuse?.sourceBudget(headroom.available - headroom.threshold, headroom.jvmHeadroom,
                observedHeat in 0..3, sourceInputs.size >= 5) ?: 0L
        } else 0L
        if (pickerSourceBudget != budget) {
            pickerSourceBudget = budget
            if (app.grandvisor.DiagnosticLogs.recording && headroom != null && finiteReuse != null)
                android.util.Log.i("GrandVisorSingleDecoder","CAMERA_CACHE_TIER bytes=$budget feeds=${sourceInputs.size} " +
                    "heapFree=${headroom.jvmHeadroom} availableAboveThreshold=${headroom.available-headroom.threshold} " +
                    "retained=${finiteReuse.retainedBytes()} heat=$observedHeat recentCapacityMiss=${finiteReuse.recentlyFull()}")
        }
        return budget
    }
    @Volatile internal var pickerSourceBudget = -1L
        private set
    private val compatibleMaps = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val cacheLock = Any()
    private val preparedHandoff = ArchivePreparedHandoff(android.os.SystemClock::elapsedRealtime)
    private val recoveryPredecessor = app.grandvisor.RecoveryPredecessor(android.os.SystemClock::elapsedRealtime)
    private val startupCreatedMs = android.os.SystemClock.elapsedRealtime()
    private val startupTimeline=ArchiveStartupTimeline(startupCreatedMs)
    @Volatile private var startupProbeProducerMs = 0L
    private val shadowForecast = ArchiveShadowForecast()
    private val ahead=ArchiveAheadFetch<StartupSources>()
    @Volatile private var startupSourceClock:Pair<ArchiveStartupClock,Long>?=null

    private class StartupSources(val feeds:List<FetchedFeed>,val owner:Any,
                                 private val reservation:AutoCloseable,
                                 val networkScope:Any?, val transferOwner:ArchiveFragmentFlights?,
                                 val deferredUsage:Array<FiniteArchiveMetadataReuse.FragmentUsage?>?):AutoCloseable{
        private var moved=false
        fun transfer(target:Any):List<FetchedFeed>{
            check(!moved)
            // Do not transfer a list which the caller will never receive
            // if retiring the forecast itself fails.
            reservation.close()
            app.grandvisor.MediaMemoryAccounting.process.transfer(owner,target,
                app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,feeds.sumOf{it.bytes.size.toLong()})
            moved=true
            return feeds
        }
        override fun close(){
            if(!moved){
                moved=true
                val retirement=ArchiveRetirementSteps()
                feeds.forEach{feed->retirement.run{feed.prepared?.close()};retirement.run{feed.bytes.fill(0)}}
                retirement.run{app.grandvisor.MediaMemoryAccounting.process.record(owner,
                    app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,0L)}
                retirement.run{reservation.close()}
                retirement.finish()
            }
        }
    }

    private data class ColdAheadProof(val number: Int, val epoch: Long, val inputBytes: Long)
    private val pendingColdAhead = java.util.concurrent.atomic.AtomicReference<ColdAheadProof?>()

    internal fun onStartupAudioPrepared() {
        if (audioUri !in stableAudioUris) return
        val proof = pendingColdAhead.getAndSet(null) ?: return
        startAheadDuringProof(proof.number, proof.epoch, proof.inputBytes)
    }

    /** Once the first group's input bytes are complete, use the observed
     * transfer cost and advancing source clock to start at most one useful
     * next-group download while initial Rust/JVM proof runs. Full composition
     * still starts only when that exact group is actually requested. */
    private fun startAheadDuringProof(number: Int, epoch: Long, inputBytes: Long) {
        val (clock,observedNs)=startupSourceClock?:return
        val cold = clock.coldLocalStart && !clock.advancing && !clock.upcomingCameraChange
        fun declined(reason: String) {
            if (cold && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_COLD_AHEAD_DECLINED group=$number epoch=$epoch reason=$reason")
        }
        if (!app.grandvisor.PlanRProduction.prefetch) return declined("PREFETCH_DISABLED")
        if (epoch != productionEpoch) return declined("EPOCH_CHANGED")
        if (programmeRecovering()) return declined("AUDIO_RECOVERY")
        if((!clock.advancing && !cold)||!clock.speed.isFinite()||clock.speed<=0||closed||warmLimit<=0||
            Thread.currentThread().name=="GrandVisorVodWarm"||ahead.hasWork())return declined("NOT_IDLE_OR_ADMITTED")
        if(segmentAt(ArchiveTimelineSearch.msToUs(clock.positionMs))!=number)return declined("CLOCK_GROUP_CHANGED")
        val elapsed=(System.nanoTime()-observedNs)/1_000_000L
        if(!cold && elapsed<=0)return declined("CLOCK_UNAVAILABLE")
        if (committedSeek.get() != null) return declined("SEEK_PENDING")
        if (cold && audioUri !in stableAudioUris) {
            val proof = ColdAheadProof(number, epoch, inputBytes)
            pendingColdAhead.set(proof)
            // Audio can become ready between the initial check and registration.
            if (audioUri !in stableAudioUris || !pendingColdAhead.compareAndSet(proof, null)) return
        }
        val programmeReads = app.grandvisor.MediaOriginRecovery.programmeReads.get()
        val mode = if (cold && programmeReads == 0 && audioUri in stableAudioUris) ArchiveCameraChange.ProofOverlap.FETCH
            else if (cold) ArchiveCameraChange.ProofOverlap.REUSE_ONLY
            else ArchiveCameraChange.proofOverlap(clock,elapsed,programmeReads,sourceInputs.singleOrNull()?.label,clockLabel)
        if (mode == ArchiveCameraChange.ProofOverlap.NONE) return
        val reuseOnly = mode == ArchiveCameraChange.ProofOverlap.REUSE_ONLY
        val estimatedPosition = if (cold) clock.positionMs
            else (clock.positionMs+elapsed*clock.speed.toDouble()).toLong().coerceAtLeast(0L)
        val positionUs=ArchiveTimelineSearch.msToUs(estimatedPosition)
        val current=segmentAt(positionUs)
        val remaining=((groups[current].startUs+groups[current].durationUs-positionUs)/1000L).coerceAtLeast(0L)
        val nextDuration=groups.getOrNull(current+1)?.durationUs?.div(1000L)?:0L
        val candidate = if (cold) archiveColdStartupSuccessor(current, groups.lastIndex,
            groups[current].startUs + groups[current].durationUs - positionUs, clock.speed)
        else archiveStartupWarmCandidate(current,groups.lastIndex,remaining,nextDuration,elapsed,clock.speed,current==number)
        if (candidate == null) return declined("NO_NEAR_BOUNDARY")
        if(candidate<=number||candidate-number>ArchiveBufferPolicy.RETAINED_SEGMENTS-1)return declined("LOOKAHEAD_WINDOW")
        val context=nativeBudgetContext?:return declined("NO_MEMORY_OBSERVATION")
        val output=maxOf(nativeBudgetObservation.sizes().output,inputBytes*2L)
        val charge=SpeculativeMemoryAdmission.charge(inputBytes,output)?:return declined("UNKNOWN_MEMORY_CHARGE")
        val headroom=runCatching{NativeStitchingDeviceBudget.sample(context)}.getOrNull()?:return declined("NO_MEMORY_OBSERVATION")
        if(headroom.lowRam||NativeStitchingDeviceBudget.observePressure(headroom)||
            !cache.canSpeculate(candidate,output))return declined("MEMORY_PRESSURE")
        synchronized(warmLock){
            if(closed||epoch!=productionEpoch||warmTask?.isDone==false||ahead.hasWork()||programmeRecovering())
                return declined("WORKER_OR_EPOCH_CHANGED")
            if(ahead.start(candidate,epoch,warmer){ receipt ->
                if (programmeRecovering()) return@start null
                val fresh=runCatching{NativeStitchingDeviceBudget.sample(context)}.getOrNull()
                    ?:return@start null
                if(closed||productionEpoch!=epoch||committedSeek.get()!=null||warmLimit<=0||fresh.lowRam||
                    NativeStitchingDeviceBudget.observePressure(fresh)||!cache.canSpeculate(candidate,output)||
                    !app.grandvisor.PlanRProduction.prefetch || programmeRecovering()) {
                    declined("WORKER_ADMISSION_CHANGED")
                    return@start null
                }
                // Mandatory programme audio may open after choosing the
                // candidate. Keep overlap useful without opening new I/O.
                val workerReuseOnly = reuseOnly || cold && (audioUri !in stableAudioUris ||
                    app.grandvisor.MediaOriginRecovery.programmeReads.get() != 0)
                val networkScope = if (workerReuseOnly) fragmentNetworkScope() ?: return@start null else null
                val transferOwner = if (workerReuseOnly) finiteReuse?.activeTransfers() ?: return@start null else null
                val reservation=SpeculativeMemoryAdmission.process.tryReserve(charge,
                    SpeculativeMemoryAdmission.limit(fresh))?:return@start null
                val owner=Any()
                var deferred:Array<FiniteArchiveMetadataReuse.FragmentUsage?>? = null
                try{
                    val feeds = fetch(candidate,System.nanoTime(),owner,receipt=receipt,
                        reuseOnly=workerReuseOnly, deferUsage={ deferred=it })
                    StartupSources(feeds,owner,reservation,networkScope,transferOwner,deferred)
                }catch(error:Throwable){
                    reservation.close()
                    // A local-only miss leaves regular demand untouched.
                    if (workerReuseOnly && error is java.util.concurrent.ExecutionException &&
                        error.cause is ArchiveWarmupCancelledException) return@start null
                    throw error
                }
            }) android.util.Log.i("GrandVisorSingleDecoder",
                "ARCHIVE_STARTUP_AHEAD_FETCH first=$number target=$candidate epoch=$epoch forecastBytes=$charge mode=$mode cold=$cold")
        }
    }

    /** Exactly one non-blocking startup hint, with real observed bytes and
     * process-wide speculative admission. No extra thread, decoder or cache.
     * The foreground handoff joins only its actual target or cancels this work. */
    internal fun startStartupWarmup(clock: ArchiveStartupClock) {
        // The incumbent supplies the current group. Do not fetch it again
        // or evict the validated future group with a speculative older one.
        if (clock.upcomingCameraChange && adaptiveVideoEligible) return
        if(!app.grandvisor.PlanRProduction.prefetch)return
        if (!clock.advancing || closed || warmLimit <= 0 || ahead.hasWork() || programmeRecovering()) return
        val positionUs = ArchiveTimelineSearch.msToUs(clock.positionMs)
        val current = segmentAt(positionUs)
        val group = groups[current]
        val remainingMs = ((group.startUs + group.durationUs - positionUs) / 1000L).coerceAtLeast(0L)
        val nextMs = groups.getOrNull(current + 1)?.durationUs?.div(1000L) ?: 0L
        val currentCached = synchronized(cacheLock) { !closed && cache.contains(current) }
        val candidate = archiveStartupWarmCandidate(current, groups.lastIndex, remainingMs,
            nextMs, startupProbeProducerMs, clock.speed, currentCached) ?: return
        val context = nativeBudgetContext ?: return
        val headroom = runCatching { NativeStitchingDeviceBudget.sample(context) }.getOrNull() ?: return
        val sizes = nativeBudgetObservation.sizes()
        val charge = SpeculativeMemoryAdmission.charge(sizes.input, sizes.output) ?: return
        if (NativeStitchingDeviceBudget.observePressure(headroom) ||
            ArchiveBufferPolicy.memoryWarmLimit(warmLimit, headroom, sizes.input, sizes.output) == 0 ||
            !cache.canSpeculate(candidate, sizes.output)) return
        val epoch = productionEpoch
        synchronized(warmLock) {
            if (closed || epoch != productionEpoch || warmTask?.isDone == false || programmeRecovering() ||
                cache.contains(candidate)) return
            warmer.purge()
            // Reserve inside the worker so cancellation before execution
            // cannot leak a reservation. Re-check all mutable admission facts.
            warmTaskEpoch=epoch
            warmTask = warmer.submit {
                if (programmeRecovering()) return@submit
                val fresh = runCatching { NativeStitchingDeviceBudget.sample(context) }.getOrNull()
                    ?: return@submit
                if (closed || productionEpoch != epoch || warmLimit <= 0 ||
                    NativeStitchingDeviceBudget.observePressure(fresh) || !app.grandvisor.PlanRProduction.prefetch ||
                    !cache.canSpeculate(candidate, sizes.output)) return@submit
                val reservation = SpeculativeMemoryAdmission.process.tryReserve(charge,
                    SpeculativeMemoryAdmission.limit(fresh)) ?: return@submit
                try {
                    val receipt = app.grandvisor.OptionalGroupReceipt()
                    synchronized(warmLock) {
                        if (programmeRecovering()) return@submit
                        warmReceipt = receipt
                        warmActiveNumber = candidate
                        warmActiveTid = android.os.Process.myTid()
                        warmPromoted = null
                    }
                    delivery.obtain(candidate, copyForCaller = false, owner = receipt) {
                        !closed && productionEpoch == epoch
                    }
                } catch (failure: Exception) {
                    if (failure is InterruptedException) Thread.currentThread().interrupt()
                    android.util.Log.i("GrandVisorSingleDecoder",
                        "ARCHIVE_STARTUP_WARM_STOP segment=$candidate type=${failure.javaClass.simpleName}")
                } finally {
                    reservation.close()
                    synchronized(warmLock) {
                        warmActiveNumber = null
                        warmActiveTid = null
                        warmPromoted = null
                        warmReceipt = null
                        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                    }
                }
            }
        }
    }

    private class OptionalPause(val untilMs: Long)
    private val optionalPause = java.util.concurrent.atomic.AtomicReference<OptionalPause?>()

    /** Give camera preparation brief headroom only when the incumbent has
     * buffered video. A warm read already in progress can still become demand. */
    internal fun deferOptionalForCameraChange(bufferedMs: Long, durationMs: Long? = null): AutoCloseable? {
        val duration = durationMs ?: ArchiveCameraChange.optionalPauseMs(bufferedMs, nativeDemand?.speed ?: 1f)
        if (duration !in 1L..8_000L || bufferedMs < duration + 4_000L) return null
        val pause = OptionalPause(android.os.SystemClock.elapsedRealtime() + duration)
        optionalPause.set(pause)
        startupStage("CAMERA_OPTIONAL_PREFETCH_DEFERRED")
        return AutoCloseable { optionalPause.compareAndSet(pause,null) }
    }

    @Volatile private var videoPrefetchRetired = false
    private fun deferRead(seekTarget:Boolean) = videoPrefetchRetired || (!seekTarget && optionalDeferred())
    // Closing an edit reservation must not cancel the owning sink's recovery.
    @Volatile private var programmeRecovery: app.grandvisor.ProgrammeRecovery? = null
    internal fun protectProgramme(recovery: app.grandvisor.ProgrammeRecovery) { programmeRecovery = recovery }
    internal fun programmeRecovering(nowMs: Long = android.os.SystemClock.elapsedRealtime()): Boolean =
        programmeRecovery?.active(nowMs) == true

    private fun optionalDeferred(): Boolean = videoPrefetchRetired || programmeRecovering() ||
        optionalPause.get()?.let {
        android.os.SystemClock.elapsedRealtime() < it.untilMs
    } == true
    /** Predict at most four groups forward using measured production cost.
     * A future group is never allowed to authorize freezing the current clock. */
    internal fun predictedHandoffPositionMs(clock: ArchiveStartupClock): Long {
        if (!clock.advancing || !clock.speed.isFinite() || clock.speed <= 0f) return clock.positionMs
        val positionUs = ArchiveTimelineSearch.msToUs(clock.positionMs)
        val current = segmentAt(positionUs)
        return synchronized(cacheLock) {
            if (closed || cache.contains(current)) return@synchronized clock.positionMs
            val next = groups.getOrNull(current + 1) ?: return@synchronized clock.positionMs
            val estimatedAdvanceUs = (startupProbeProducerMs.coerceIn(0L, 24_000L) * clock.speed * 1000.0).toLong()
            val forecast = segmentAt(positionUs + estimatedAdvanceUs).coerceIn(current, minOf(groups.lastIndex, current + 4))
            // Prefer an already-ready imminent group over another download.
            val candidate = if (cache.contains(current + 1)) current + 1 else forecast
            if (app.grandvisor.DiagnosticLogs.recording) shadowForecast.estimateMs()?.let { estimate ->
                val shadow = segmentAt(positionUs + (estimate * clock.speed * 1000.0).toLong())
                    .coerceIn(current, minOf(groups.lastIndex, current + 4))
                android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_HANDOFF_FORECAST_SHADOW current=$current actualCandidate=$candidate shadowCandidate=$shadow observedMaxMs=$estimate scope=DIAGNOSTIC_ONLY")
            }
            if (candidate > current) (groups[candidate].startUs + 999L) / 1000L else clock.positionMs
        }
    }

    internal data class ReadyHandoffBoundary(val positionMs: Long, val waitMs: Long)

    internal fun readyHandoffBoundary(clock:ArchiveStartupClock):ReadyHandoffBoundary?{
        val positionUs=ArchiveTimelineSearch.msToUs(clock.positionMs)
        val current=segmentAt(positionUs)
        val next=groups.getOrNull(current+1)?:return null
        val remaining=(next.startUs-positionUs+999L)/1000L
        return synchronized(cacheLock){
            val wait = if(closed)0L else archiveHandoffBoundaryWaitMs(remaining,clock.speed,clock.advancing,
                cache.contains(current),cache.contains(current+1),startupProbeProducerMs)
            if (wait > 0L) ReadyHandoffBoundary((next.startUs + 999L) / 1000L, wait) else null
        }
    }
    internal fun startupStage(stage: String) {
        val now=android.os.SystemClock.elapsedRealtime()
        val epoch=productionEpoch
        startupTimeline.record(epoch,stage,now)
        android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_STARTUP_STAGE atlasSession=$atlasDiagnosticSession epoch=$epoch stage=$stage elapsedMs=${now-startupCreatedMs}")
    }
    internal fun startupTimelineEvidence():Map<String,Any?> =
        startupTimeline.snapshot(productionEpoch)+("atlasSession" to atlasDiagnosticSession)
    internal enum class StartupMediaStage {
        MEDIA3_FIRST_FRAGMENT_READ, MEDIA3_VIDEO_TRACK_SELECTED, MEDIA3_AUDIO_TRACK_SELECTED,
        MEDIA3_TEXT_TRACK_SELECTED, MEDIA3_VIDEO_INPUT_FORMAT, MEDIA3_FIRST_VIDEO_FRAME_RELEASE_REQUEST
    }
    private val startupMediaStages=java.util.concurrent.atomic.AtomicInteger()
    internal fun startupMediaStageOnce(stage:StartupMediaStage){
        if(!app.grandvisor.DiagnosticLogs.recording || closed)return
        val bit=1 shl stage.ordinal
        while(true){
            val old=startupMediaStages.get()
            if(old and bit != 0)return
            if(startupMediaStages.compareAndSet(old,old or bit)){
                startupStage(stage.name)
                return
            }
        }
    }
    internal fun finishPreparedHandoff() {
        synchronized(cacheLock) {
            preparedHandoff.clear()
            recoveryPredecessor.clear()
        }
        coldPrepared.getAndSet(null)?.let(::closeLocalProgressive)
    }
    /** S-25: a cache presence test is insufficient; the decoder must own a pinned exact lease. */
    internal fun hasRetainedHandoffAt(positionMs: Long): Boolean = synchronized(cacheLock) {
        !closed && !baseReleased.get() && owners.get() == 1 &&
            (coldReady(segmentAt(ArchiveTimelineSearch.msToUs(positionMs)),productionEpoch) ||
                preparedHandoff.matches(segmentAt(ArchiveTimelineSearch.msToUs(positionMs)), productionEpoch))
    }

    /** Pin the actual advancing playhead from the already verified cache.
     * No I/O, composition, speculative cancellation or new byte array. */
    /** Probe diversity is opportunistic and must not cause another archive download. */
    internal fun cachedProbeSegment(number: Int): ArchiveFragmentLease? = synchronized(cacheLock) {
        if (closed || number !in groups.indices) null else cache.readLease(number)
    }

    internal fun tryRetainCachedHandoffAt(positionMs: Long): Boolean = synchronized(cacheLock) {
        if (closed || baseReleased.get() || owners.get() != 1 || positionMs < 0L) return@synchronized false
        val number = segmentAt(ArchiveTimelineSearch.msToUs(positionMs))
        val epoch = productionEpoch
        if (coldReady(number,epoch) || preparedHandoff.matches(number, epoch)) return@synchronized true
        val lease = cache.readLease(number) ?: return@synchronized false
        preparedHandoff.install(number, epoch, lease)
        true
    }

    // S-26: the preflight already parses the exact immutable finite video MPD.
    // Never sideload a dynamic or unvalidated manifest, or reuse across sessions.
    private val firstMedia3FragmentOpened = java.util.concurrent.atomic.AtomicBoolean(false)
    private var validatedStaticManifest: androidx.media3.exoplayer.dash.manifest.DashManifest? = null
    internal fun preparedStaticManifest() = synchronized(cacheLock) { checkOpen(); validatedStaticManifest }
    private val production = ArchiveSegmentSingleFlight()
    internal fun segmentSubscribers(number: Int) = production.subscribers(number, productionEpoch)
    private val schedulerShadow=if(ArchiveSchedulerShadow.enabled)ArchiveSchedulerShadow() else null
    private val delivery = ArchiveSegmentDelivery(
        cache = cache, cacheLock = cacheLock, production = production,
        checkOpen = ::checkOpen, composeAndPublish = { number -> composeAndPublish(number,System.nanoTime(),null,productionEpoch) },
        generationOf={productionEpoch},composeAndPublishScoped=::composeAndPublish,
        onCancelledWarmupRecovery = { number ->
            android.util.Log.i("GrandVisorSingleDecoder",
                "ARCHIVE_VOD_FOREGROUND_RECOVER segment=$number cause=CANCELLED_PREFETCH")
        },
        onEvictionRace = { number, attempt ->
            android.util.Log.w("GrandVisorSingleDecoder",
                "ARCHIVE_VOD_DELIVERY_CACHE_RACE segment=$number retry=$attempt")
        },
    )
    // These snapshots are lock-free and scoped to this finite archive owner.
    // A post-production acquisition is deliberately not a cache hit.
    internal fun cacheEvidence(): Map<String, Long> =
        delivery.lookupTotals().mapKeys { "COMPOSED_${it.key}" } +
            preparedHandoff.lookupTotals().mapKeys { "HANDOFF_${it.key}" } +
            ahead.lookupTotals().mapKeys { "AHEAD_${it.key}" }

    @Volatile private var cachedMixedAtlas: HevcMixedArchiveAtlasPlan.Plan? = null

    // Sources, SPS/PPS and coded atlas geometry cannot change within this one
    // finite CMAF session. Previously every ~5.76s segment reallocated source
    // descriptors, searched the uniform atlas and reconstructed all tile cells.
    // Keep the immutable geometry once; each fragment still independently
    // validates its HEVC initialization, sync picture and sample timing.
    // Runs on the existing idle metadata worker. Planning does not read a
    // media sample or allocate a decoder. Foreground code validates again.
    internal fun prepareNextGeometry(report:CmafBoxInspector.Report, rate:Float, bitrate:Int?,
                                    current:()->Boolean) {
        if (closed || !current() || reservedAtlasSlots!=null || sourceInputs.size>=10 ||
            !rate.isFinite() || kotlin.math.abs(rate-frameRate)>0.001) return
        val onboard=OnboardPreview.source(report)?.copy(advertisedAverageBitrate=bitrate) ?: return
        val plan=HevcMixedArchiveAtlasPlan.choose(sourceTiles+onboard,maximumOutputWidth,
            HevcArchiveAtlasPlan.MAX_CODED_HEIGHT, checkCancelled={
                if (closed || !current()) throw kotlinx.coroutines.CancellationException("Geometry retired")
            })
        if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
            "A7_LAYOUT result=${if (plan!=null) "PREPARED" else "INCOMPATIBLE"} feeds=${sourceInputs.size+1}")
    }

    private data class SpareFormat(
        val bytes: ByteArray, val tile: HevcMixedArchiveAtlasPlan.Source,
        val clock: Pair<Int, Int>, val network: Any, val ticket: Long, val observedMs: Long,
    )

    @Volatile private var spareFormat: SpareFormat? = null
    private val prebuildRetry = CutRetry()
    private val prebuildSession = Any()
    private data class CutAttempt(val epoch: Long, val window: PrebuiltCameraCut.Window,
                                  val spareObservedMs: Long, val owners: List<Any?>)
    @Volatile private var previousStageBlock: String? = null
    private fun stageBlock(reason: String) {
        if (app.grandvisor.DiagnosticLogs.recording && previousStageBlock != reason) {
            previousStageBlock = reason
            android.util.Log.i("PitwallPlanS", "A11_STAGE_GATE feeds=${sourceInputs.size+1} reason=$reason")
        }
    }

    // Use an authorized compatible initialization to describe the empty slot.
    // Its track or camera ID conveys no rights to the subsequent selection.
    internal fun observeSpareFormat(bytes: ByteArray, report: CmafBoxInspector.Report,
                                    rate: Float, averageBitrate: Int?) {
        val reuse = finiteReuse ?: return
        val ticket = reuse.fragmentTicket() ?: return
        val network = fragmentNetworkScope() ?: return
        if (closed || bytes.size !in 1..128*1024 || rate != 50f ||
            report.errors.isNotEmpty() || report.tracks.size != 1) return
        val track = report.tracks.single()
        val scale = track.timescale ?: return
        if (track.encrypted || scale <= 0L || scale % 50L != 0L ||
            validatedInitializations.any { it.tracks.single().timescale != scale }) return
        val tile = OnboardPreview.source(report)?.copy(advertisedAverageBitrate=averageBitrate) ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        // Repeated windows for the same authorized initialization must not
        // invalidate an in-progress draft, whose identity includes this donor.
        synchronized(prebuildSession) {
            val prior = spareFormat
            if (prior != null && prior.ticket == ticket && prior.network == network &&
                now - prior.observedMs in 0L..15_000L && prior.tile.advertisedAverageBitrate == averageBitrate &&
                prior.bytes.contentEquals(bytes)) return
            spareFormat = SpareFormat(bytes.copyOf(), tile, reducePositiveHevcFrameRate(scale, scale / 50),
                network, ticket, now)
        }
    }

    /** Try the existing queued cut using cache-only inputs and a spare tile.
     * A graph with a rolling or secure owner cannot supply this clear window. */
    internal fun prebuildUpcomingCut(positionMs: Long, reserveMs: Long, current: () -> Boolean) {
        val context = nativeBudgetContext ?: return stageBlock("NO_CONTEXT")
        val reuse = finiteReuse ?: return stageBlock("NO_CACHE")
        val store = reuse.prebuiltCut() ?: return stageBlock("NO_TICKET")
        val epoch = productionEpoch
        when {
            closed || !current() -> return stageBlock("STALE_OWNER")
            sourceInputs.size !in 1..9 -> return stageBlock("FEED_COUNT")
            frameRate != 50.0 -> return stageBlock("FRAME_RATE")
            reservedAtlasSlots != null -> return stageBlock("RESERVED_ATLAS")
            !adaptiveVideoEligible -> return stageBlock("NO_ADAPTIVE_VIDEO")
            compactTrialBaseline != null -> return stageBlock("COMPACT_TRIAL")
            !pickerPreparationEligible -> return stageBlock("PICKER_INELIGIBLE")
            !recoveryThermalRoom -> return stageBlock("THERMAL")
            reserveMs < 6_000L -> return stageBlock("PROGRAMME_RESERVE")
            committedSeek.get() != null -> return stageBlock("SEEK_PENDING")
        }
        val busy = PrebuiltCameraCut.submit {
            if (closed || !current() || epoch != productionEpoch) return@submit
            val currentWindow = catchUpMediaWindow(positionMs)
            val next = nextPickerMediaWindow(positionMs,1f)
            val preferred = app.grandvisor.CameraDemand.deliveryParent(positionMs,currentWindow,next,recentCameraReadMs(),sourceInputs.size)
            val positionUs = ArchiveTimelineSearch.msToUs(positionMs)
            fun reachable(number: Int): Boolean {
                val group = groups[number]
                return prebuiltWindowHasUnreadEntry(group.startUs, group.startUs + group.durationUs,
                    positionUs, rendererReadUs, localVideoSplice.reservedThroughUs, currentQueue().cuts)
            }
            // Prefer the first reachable window, not a missing early body.
            // Digest lookup and resident metadata scans stay off the UI thread.
            val candidates = listOfNotNull(preferred, next, currentWindow)
                .map { segmentAt(it.positionMs*1_000L) }.distinct()
            var blocked = "NO_WINDOW"
            var partial: Triple<Int, PrebuiltCameraCut.Window, List<FiniteArchiveMetadataReuse.FragmentUsage?>>? = null
            val (number, target, owners) = candidates.firstNotNullOfOrNull { n ->
                if (!reachable(n)) { blocked = "NO_UNREAD_ENTRY"; return@firstNotNullOfOrNull null }
                val key = prebuiltWindow(n,sourceInputs.size)
                if (key == null) { blocked = "NO_BINDING"; return@firstNotNullOfOrNull null }
                if (store.contains(key)) { blocked = "ALREADY_STAGED"; return@firstNotNullOfOrNull null }
                val keys = cameraKeys(n) ?: run { blocked = "INELIGIBLE_RESOURCE"; return@firstNotNullOfOrNull null }
                val resident = reuse.prebuiltLanes(keys,key)
                    ?: run { blocked = "MISSING_INCUMBENT"; return@firstNotNullOfOrNull null }
                if (resident.any { it == null }) {
                    if (partial == null && resident.any { it != null } && store.roomForDraft())
                        partial = Triple(n,key,resident)
                    blocked = "MISSING_INCUMBENT"
                    return@firstNotNullOfOrNull null
                }
                Triple(n,key,resident)
            } ?: partial ?: return@submit stageBlock(blocked)
            fun fresh() = spareFormat?.takeIf { it.ticket==target.scope && it.network==target.network &&
                android.os.SystemClock.elapsedRealtime()-it.observedMs in 0L..15_000L }
            // A successor graph can reuse an installed camera's validated
            // initialization. Do not depend on a second idle roster sweep.
            if (fresh()==null && !closed && current() && frameRate==50.0) {
                try {
                    sourceInitialization.read { bytes ->
                        for ((lane, input) in sourceInputs.withIndex()) {
                            val height = actualSourceDimensions[input.label]?.second ?: input.format?.height
                            if (input.label == clockLabel || height != 270 && height != 360 && height != 540) continue
                            observeSpareFormat(bytes[lane],validatedInitializations[lane],50f,
                                input.format?.averageBitrate?.takeIf { it>0 })
                            if (fresh() != null) break
                        }
                    }
                } catch (_: java.io.IOException) { return@submit stageBlock("DONOR_RELEASED") }
            }
            val donor = fresh() ?: return@submit stageBlock("NO_COMPATIBLE_DONOR")
            val attempt = CutAttempt(epoch, target, donor.observedMs, owners)
            if (prebuildRetry.deferred(attempt, android.os.SystemClock.elapsedRealtime())) return@submit
            fun valid() = !closed && epoch == productionEpoch && current() &&
                reuse.fragmentTicket() == donor.ticket && fragmentNetworkScope() == donor.network &&
                committedSeek.get() == null && recoveryThermalRoom &&
                app.grandvisor.MediaOriginRecovery.programmeReads.get() == 0
            val start = System.nanoTime()
            var rows = 0
            var reusableBytes = 0L
            var handle = 0L
            var parked = false
            var resumed = 0
            val ready = store.prepare(target) {
                if (!valid() || !reachable(number)) return@prepare null
                val memory = NativeStitchingDeviceBudget.sample(context) ?: return@prepare null
                if (memory.lowMemory || NativeStitchingDeviceBudget.observePressure(memory)) return@prepare null
                val cap = minOf(PrebuiltCameraCut.SOURCE_LIMIT.toLong() - 1L,
                    (4L + 2L * sourceInputs.size) * 1024 * 1024)
                if (owners.sumOf { it?.size?.toLong() ?: 0L } > cap) return@prepare null
                val keys = cameraKeys(number) ?: return@prepare null
                fun openDraft(): PrebuiltCameraCut.Draft? {
                    // Never evict a complete usable cut for speculative partial work.
                    if (owners.any { it == null } && !store.roomForDraft()) return null
                    val geometry = progressiveGeometry(sourceTiles + donor.tile, 50.0)
                        ?.copy(fullCodedCanvas = true) ?: return null
                    val reservation = SpeculativeMemoryAdmission.process.tryReserve(
                        2L*cap + 2L*1024*1024, SpeculativeMemoryAdmission.limit(memory)) ?: return null
                    var transferred = false
                    try {
                        val sizes = IntArray(owners.size+1) { i -> owners.getOrNull(i)?.size ?: 1 }
                        val packet = sourceInitialization.read { inits ->
                            encodeProgressivePacket(1L, number+1L, donor.clock, geometry,
                                inits + donor.bytes, ByteArray(0), sizes)
                        }
                        val deadline = android.os.SystemClock.elapsedRealtime() + PrebuiltCameraCut.HOLD_MS
                        try {
                            if (!valid() || !reachable(number) || !store.makeRoom(target)) return null
                            handle = NativeProgressiveDownload.openStaged(packet, NativeClearArchiveJob.MAX_PACKET,
                                NativeClearArchiveJob.MAX_PACKET, store.owner, target.startUs, target.durationUs)
                        } finally { packet.fill(0) }
                        if (handle <= 0L) return null
                        return PrebuiltCameraCut.Draft(target, prebuildSession, epoch, donor, handle,
                            reservation,deadline).also { transferred = true }
                    } finally {
                        if (!transferred && (handle <= 0L || NativeProgressiveDownload.close(handle)))
                            reservation.close()
                    }
                }
                val draft = store.resume(target,prebuildSession,epoch,donor,owners) ?: openDraft() ?: return@prepare null
                handle = draft.handle
                resumed = draft.lanes.count { it != null }
                var handedOff = false
                try {
                    // Copy one immutable, inspected body at a time. Native parses
                    // each lane as it arrives. Only all-lane rows are adoptable.
                    for ((lane,receipt) in owners.withIndex()) {
                        if (receipt == null || draft.lanes[lane] != null) continue
                        if (!valid() || android.os.SystemClock.elapsedRealtime() >= draft.until) return@prepare null
                        val input = reuse.prebuiltInputs(listOf(keys[lane]),target,cap-draft.bytes)
                            ?.singleOrNull() ?: return@prepare null
                        try {
                            if (input.token !== receipt || input.bytes.size != receipt.size || receipt.size <= 1)
                                return@prepare null
                            var offset = 0
                            while (offset < input.bytes.size) {
                                if (!valid()) return@prepare null
                                val count = minOf(64*1024, input.bytes.size-offset)
                                if (NativeProgressiveDownload.push(handle,lane,input.bytes,offset,count) < 0)
                                    return@prepare null
                                offset += count
                            }
                            draft.record(lane,input)
                        } finally { input.bytes.fill(0) }
                    }
                    reusableBytes = draft.bytes
                    val latest = reuse.prebuiltLanes(keys,target) ?: return@prepare null
                    if (!valid() || !reachable(number) || spareFormat !== donor || !draft.matches(target,prebuildSession,epoch,
                            donor,latest,android.os.SystemClock.elapsedRealtime())) return@prepare null
                    if (draft.lanes.any { it == null }) {
                        parked = store.park(draft)
                        return@prepare null
                    }
                    rows = NativeProgressiveDownload.incumbentRows(handle)
                    if (rows !in 1..96 || !valid()) return@prepare null
                    val receipts = draft.lanes.map { requireNotNull(it).copy(expiresAtMs=draft.until) }
                    Triple(handle,receipts,draft.reservation).also { handedOff = true }
                } finally {
                    if (!handedOff && !parked) store.discard(draft)
                }
            }
            prebuildRetry.result(attempt, android.os.SystemClock.elapsedRealtime(), ready)
            if (ready) previousStageBlock = null
            if (parked && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("PitwallPlanS","A11_STAGE_PARTIAL sequence=${number+1} lanes=${owners.count { it != null }} " +
                    "required=${owners.size} resumed=$resumed residentBytes=$reusableBytes")
            if (!ready && !parked && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("PitwallPlanS","A11_STAGE_DECLINED feeds=${sourceInputs.size+1} sequence=${number+1} native=${handle>0} current=${valid()}")
            if (ready && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("PitwallPlanS", "A7_PREBUILD result=STAGED sequence=${number+1} stage=$handle " +
                    "feeds=${sourceInputs.size+1} rows=$rows resumed=$resumed residentBytes=$reusableBytes slot=${target.vacantIndex} " +
                    "readyNs=${System.nanoTime()} precomputeUs=${(System.nanoTime()-start)/1_000}")
        }
        if (busy != 0L) stageBlock("WORKER_BUSY_$busy")
    }

    private fun prebuiltWindow(number: Int, incumbents: Int): PrebuiltCameraCut.Window? {
        if (incumbents !in 1..10 || incumbents > sourceInputs.size) return null
        val ticket = finiteReuse?.fragmentTicket() ?: return null
        val network = fragmentNetworkScope() ?: return null
        val group = groups.getOrNull(number)?.takeIf { it.partIndex == null } ?: return null
        val clock = sourceInputs.singleOrNull { it.label == clockLabel }?.playlist ?: return null
        if (!clock.hasProgramDateTime) return null
        // A different driver at the same feed count needs its own stage.
        // Keep the exact ordered resident-token check at adoption as well.
        val lanes = List(incumbents) { i ->
            val source = sourceInputs[i]
            val unit = sourceUnit(number,i)
            val sps = sourceTiles[i].sps
            PrebuiltCameraCut.Lane(source.label, sourceInitDigests[i],
                source.playlist.discontinuitySequence + unit.relativeDiscontinuitySequence,
                sps.displayHeight, sps.displayWidth,
                validatedInitializations[i].tracks.single().timescale ?: return null,
                unit.relativeStartTimeUs, unit.durationUs, source.playlist.mediaSequence + group.indexes[i])
        }
        return PrebuiltCameraCut.Window(ticket, network, clock.startTimeUs+group.startUs,
            group.durationUs,incumbents,lanes,clockLabel,maximumOutputWidth)
    }

    internal fun previewPreflight(report: CmafBoxInspector.Report, height: Int, fps: Float,
                                  codec: String, current: () -> Boolean): String {
        val candidate = OnboardPreview.source(report) ?: return "INITIALIZATION"
        if (closed || !adaptiveVideoEligible || reservedAtlasSlots != null || !current()) return "EXPIRED"
        return OnboardPreview.preflight(sourceTiles, candidate, height, fps.toDouble(), frameRate,
            { w,h -> w <= maximumOutputWidth &&
                HevcArchiveDecoderCapability.supportsExactClearAtlas(codec,w,h,frameRate,sourceTiles.first().sps) },
            { !closed && current() })
    }

    private val sourceTiles by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        validatedInitializations.mapIndexed { index, report ->
            val cfg = requireNotNull(report.tracks.single { it.handler == "vide" }.hevcConfiguration)
            HevcMixedArchiveAtlasPlan.Source(cfg.vps.single(), cfg.sps.single(), cfg.pps.single(),
                sourceInputs[index].format?.averageBitrate?.takeIf { it > 0 })
        }
    }
    private val uniformAtlasPlan: HevcArchiveAtlasPlan? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val sps = sourceTiles.first().sps
        HevcArchiveAtlasPlan.chooseUniform(encodedSlotCount, sps.width, sps.height, sps.ctbSize,
            maximumOutputWidth, HevcArchiveAtlasPlan.MAX_CODED_HEIGHT)
    }
    // Chosen before the first publication, then frozen for every subsequent
    // segment, seek and renderer mapping. Never switch geometry in-place.
    @Volatile private var compactCandidate: HevcUniformArchiveLayout.Candidate? = null
    private var compactDecisionMade = false
    val compactTrialActive: Boolean get() = compactCandidate != null
    fun compactTrialCodecConfigured(actualCodec: String?): Boolean =
        compactTrialBaseline?.codec == actualCodec && actualCodec != null &&
            ClearCompactAtlasTrial.isConfigured(atlasDiagnosticSession)

    private val compactSourceKeys: List<ClearCompactAtlasTrial.SourceKey>? by lazy {
        sourceInputs.mapIndexed { i, input ->
            val format = input.format ?: return@lazy null
            if (format.width <= 0 || format.height <= 0 || format.bitrate <= 0) return@lazy null
            val config = validatedInitializations[i].tracks.single().hevcConfiguration ?: return@lazy null
            val identity = ClearAtlasCodecIdentity.fingerprint(config.parameterSetFingerprints) ?: return@lazy null
            ClearCompactAtlasTrial.SourceKey(input.label,identity,format.id,format.width,format.height,format.bitrate)
        }
    }

    /** Caller must have observed this exact session's actual rendered hardware
     * codec. A candidate session can never certify another candidate. */
    fun compactBaseline(codecName: String, speed: Float): ClearCompactAtlasTrial.Baseline? = synchronized(cacheLock) {
        if (closed || initialization == null || compactTrialActive || mixedSourceRects.isNotEmpty() ||
            codecName.isBlank() || !speed.isFinite() || speed !in 0.5f..1.5f) return@synchronized null
        val keys = compactSourceKeys ?: return@synchronized null
        ClearCompactAtlasTrial.Baseline(keys,codedWidth,codedHeight,frameRate,speed,codecName)
    }

    private fun compactUniformCandidate(rate: Double): HevcUniformArchiveLayout.Candidate? {
        if (compactDecisionMade) return compactCandidate
        compactDecisionMade = true
        val baseline = compactTrialBaseline ?: return null
        val atlas = uniformAtlasPlan ?: return null
        val sps = sourceTiles.first().sps
        if (!baseline.matches(compactSourceKeys,atlas.columns*sps.width,atlas.rows*sps.height,rate)) return null
        // A trial must not require a decoder switch when the user changes
        // from 1x to the existing supported 1.5x playback mode.
        try {
            compactCandidate = HevcUniformArchiveLayout.candidate(sourceTiles,maximumOutputWidth,
                HevcArchiveAtlasPlan.MAX_CODED_HEIGHT) { candidate ->
                HevcArchiveDecoderCapability.supportsExactClearAtlas(baseline.codec,
                    candidate.geometry.codedWidth,candidate.geometry.codedHeight,rate*1.5,sps)
            }
        } catch (invalid: IllegalArgumentException) {
            android.util.Log.w("GrandVisorSingleDecoder","ARCHIVE_COMPACT_TRIAL_REJECTED reason=INVALID_GRID")
        } catch (invalid: IllegalStateException) {
            android.util.Log.w("GrandVisorSingleDecoder","ARCHIVE_COMPACT_TRIAL_REJECTED reason=INVALID_GRID_STATE")
        }
        return compactCandidate
    }

    private val uniformCells: List<HevcTizenGridComposer.CellSelection> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val plan = requireNotNull(uniformAtlasPlan) { "No valid equal-source atlas geometry" }
        val pps = sourceTiles.first().pps
        val columns = if (pps.tilesEnabled) pps.numTileColumns else 1
        val rows = if (pps.tilesEnabled) pps.numTileRows else 1
        HevcUniformArchiveLayout.cells(plan,sourceInputs.size,columns,rows)
    }
    // Separate bounded execution lanes. The group permit limits admission before
    // submitting per-feed jobs; a canceled Future is purged rather than occupying
    // a queue slot until a slow HTTP operation finishes.
    private val foregroundAdmission = ArchiveWorkAdmission(maxWaiters = 4)
    private val prefetchAdmission = ArchiveWorkAdmission(maxWaiters = 1, prefetch = true)
    private fun boundedFetchPool(name: String): ThreadPoolExecutor {
        val workers = sourceInputs.size.coerceIn(1, 4)
        val maximum=if(name=="GrandVisorVodFetch")sourceInputs.size.coerceIn(1,8)else workers
        return ThreadPoolExecutor(workers, maximum, 15L, TimeUnit.SECONDS,
            ArrayBlockingQueue<Runnable>(sourceInputs.size.coerceAtLeast(1)),
            java.util.concurrent.ThreadFactory { r -> Thread(r, name).apply { isDaemon = true } })
    }
    private val fetchers = boundedFetchPool("GrandVisorVodFetch")
    private val prefetchFetchers = boundedFetchPool("GrandVisorVodPrefetchNet")
    private val fetchOrder=ArchiveFetchOrder(sourceInputs.size)

    private val useFullCodedCanvas: Boolean
        get() = stitchVideo && compactTrialBaseline == null && adaptiveVideoEligible &&
            transportOwner?.profile != app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE

    // Offered cadence and geometry only propose a cold native candidate.
    // The exact source moof timing, aligned IDR, native initialization and
    // independent output inspection must agree before any early handoff.
    private fun progressiveGeometry(sources: List<HevcMixedArchiveAtlasPlan.Source>,
                                    rate: Double): NativeClearArchiveJob.Geometry? {
        val first=sources.first()
        val mixed=sources.any{it.sps.width!=first.sps.width||it.sps.height!=first.sps.height||
            it.pps.tileColumnWidthsInCtbs!=first.pps.tileColumnWidthsInCtbs||
            it.pps.tileRowHeightsInCtbs!=first.pps.tileRowHeightsInCtbs}
        val candidate=if(mixed)HevcMixedArchiveAtlasPlan.choose(sources,maximumOutputWidth,
            HevcArchiveAtlasPlan.MAX_CODED_HEIGHT){w,hg->HevcArchiveDecoderCapability.supportsClearAtlas(w,hg,rate)}?:return null else null
        val atlas=if(candidate==null)HevcArchiveAtlasPlan.chooseUniform(sources.size,
            first.sps.width,first.sps.height,first.sps.ctbSize,maximumOutputWidth,
            HevcArchiveAtlasPlan.MAX_CODED_HEIGHT)?:return null else null
        val cells=candidate?.cells?:HevcUniformArchiveLayout.cells(requireNotNull(atlas),sources.size,
            if(first.pps.tilesEnabled)first.pps.numTileColumns else 1,
            if(first.pps.tilesEnabled)first.pps.numTileRows else 1)
        val width=candidate?.codedWidth?:Math.multiplyExact(first.sps.width,requireNotNull(atlas).columns)
        val height=candidate?.codedHeight?:Math.multiplyExact(first.sps.height,requireNotNull(atlas).rows)
        if(!HevcArchiveDecoderCapability.supportsClearAtlas(width,height,rate))return null
        val colCount=candidate?.grid?.columns?:((if(first.pps.tilesEnabled)first.pps.numTileColumns else 1)*requireNotNull(atlas).columns)
        val rowCount=candidate?.grid?.rows?:((if(first.pps.tilesEnabled)first.pps.numTileRows else 1)*requireNotNull(atlas).rows)
        if(colCount !in 1..20||rowCount !in 1..22)return null
        val columns=IntArray(colCount);val rows=IntArray(rowCount)
        for(cell in cells){
            val source=sources[cell.feedIndex]
            val cw=source.pps.tileColumnWidthsInCtbs?:return null
            val rh=source.pps.tileRowHeightsInCtbs?:return null
            val w=cw.getOrNull(cell.sourceTileIndex%cw.size)?:return null
            val hh=rh.getOrNull(cell.sourceTileIndex/cw.size)?:return null
            if(columns[cell.outputColumn]!=0&&columns[cell.outputColumn]!=w||rows[cell.outputRow]!=0&&rows[cell.outputRow]!=hh)return null
            columns[cell.outputColumn]=w;rows[cell.outputRow]=hh
        }
        if(columns.any{it<=0}||rows.any{it<=0})return null
        return NativeClearArchiveJob.Geometry(width, height, columns.toList(), rows.toList(), cells,
            fullCodedCanvas = useFullCodedCanvas)
    }

    private fun coldProgressiveCandidate(number:Int):ProgressiveNetworkCapture?{
        if(compactTrialBaseline!=null||!nativeClear.candidate||reservedAtlasSlots!=null||sourceInputs.size<2)return null
        val context=nativeBudgetContext?:return null
        val h=NativeStitchingDeviceBudget.sample(context)?:return null
        if(h.lowMemory||h.lowRam||NativeStitchingDeviceBudget.observePressure(h))return null
        val offered=sourceInputs.map{it.format?.frameRate?:return null}
        val rate=offered.first().toDouble()
        if(!rate.isFinite()||rate<=0.0||offered.any{kotlin.math.abs(it.toDouble()-rate)>0.0001})return null
        val tracks=validatedInitializations.map{it.tracks.single()}
        if(tracks.any{it.encrypted})return null
        val scale=tracks.first().timescale?:return null
        if(scale<=0||tracks.any{it.timescale!=scale})return null
        val step=kotlin.math.round(scale.toDouble()/rate).toLong()
        if(step<=0||kotlin.math.abs(scale.toDouble()/step-rate)>0.001)return null
        val rational=reducePositiveHevcFrameRate(scale,step)
        val geometry = progressiveGeometry(sourceTiles, rate) ?: return null
        // The additional progressive arena is separately admitted when the
        // response lengths become known, not by trusting this size forecast.
        val limit=minOf(NativeClearArchiveJob.MAX_PACKET.toLong(),(h.available-h.threshold)/64,h.jvmHeadroom/16).toInt()
        if(limit<512*1024)return null
        return sourceInitialization.read { inits ->
            nativeClear.beginColdNetworkProgressive(inits, number + 1L, rational, geometry, limit, productionProgressive)
        }
    }
    /** Admit the actual independently packaged Rust IDR and initialization,
     * not the HLS rate hint. Metadata publication and the first-unit lease
     * are one transaction, fenced by both session and native generations.
     * The full producer later has to match this exact initialization. */
    private fun installColdProgressiveInit(number:Int,epoch:Long,capture:ProgressiveNetworkCapture,
        unit:NativeFragmentLease,clock:Long,init:ByteArray,step:Long):Boolean{
        if(init.isEmpty() || clock<0 || step<=0 || !requireNativeOutput || !localProgressiveEnabled)return false
        val report=CmafBoxInspector.inspect(init)
        val output=report.tracks.singleOrNull()?:return false
        val config=output.hevcConfiguration?:return false
        val sps=config.sps.singleOrNull()?:return false
        val pps=config.pps.singleOrNull()?:return false
        val geometry=capture.geometry
        val scale=validatedInitializations.first().tracks.single().timescale?:return false
        val rate=scale.toDouble()/step
        if(report.errors.isNotEmpty() || output.encrypted || output.trackEncryption!=null ||
            output.trackId!=1L || output.timescale!=scale || output.handler!="vide" ||
            output.sampleEncryptionBoxPresent || output.sampleAuxiliarySizesPresent || output.sampleAuxiliaryOffsetsPresent ||
            output.seigSampleGroupDescription!=null || output.seigSampleToGroupPresent ||
            sps.width!=geometry.width || sps.height!=geometry.height ||
            pps.tileColumnWidthsInCtbs!=geometry.columns || pps.tileRowHeightsInCtbs!=geometry.rows ||
            (pps.loopFilterAcrossTiles==true)!=geometry.loopAcrossTiles ||
            !HevcArchiveDecoderCapability.supportsClearAtlas(sps.width,sps.height,rate))return false
        val displayWidth=output.width?:return false
        val displayHeight=output.height?:return false
        if (displayWidth != sps.displayWidth || displayHeight != sps.displayHeight ||
            geometry.fullCodedCanvas != useFullCodedCanvas ||
            geometry.fullCodedCanvas && (displayWidth != geometry.width || displayHeight != geometry.height)) return false
        val inspected=unit.inspect(report)
        val fragment=inspected.fragments.singleOrNull()?:return false
        val sample=fragment.sampleTimings.singleOrNull()?:return false
        if(inspected.errors.isNotEmpty() || fragment.trackId!=output.trackId || fragment.timescale!=scale ||
            !fragment.timingComplete || fragment.baseDecodeTimeTicks!=clock || fragment.totalDurationTicks!=step ||
            fragment.sampleCount!=1 || sample.decodeTimeTicks!=clock || sample.durationTicks!=step ||
            sample.sampleFlags?.let{it and 0x10000L==0L}!=true ||
            fragment.sampleEncryptionBoxPresent || fragment.sampleAuxiliarySizesPresent ||
            fragment.sampleAuxiliaryOffsetsPresent || fragment.sampleGroupEncryptionPresent)return false
        val header=ByteArray(4)
        unit.readTo(header,0,0,4)
        val firstNal=java.nio.ByteBuffer.wrap(header).int.toLong()+8L+config.nalLengthSize
        if(firstNal !in 0L until unit.size.toLong())return false
        unit.readTo(header,0,firstNal.toInt(),1)
        if(((header[0].toInt() ushr 1) and 63) !in 19..20)return false
        val sources=sourceTiles
        val source=sources.first().sps
        val first=sources.first()
        val mixed=sources.any{it.sps.width!=source.width || it.sps.height!=source.height ||
            it.pps.tileColumnWidthsInCtbs!=first.pps.tileColumnWidthsInCtbs ||
            it.pps.tileRowHeightsInCtbs!=first.pps.tileRowHeightsInCtbs}
        val plan=if(mixed)HevcMixedArchiveAtlasPlan.choose(sources,maximumOutputWidth,
            HevcArchiveAtlasPlan.MAX_CODED_HEIGHT){w,h->HevcArchiveDecoderCapability.supportsClearAtlas(w,h,rate)}?:return false else null
        val uniform=if(plan==null)uniformAtlasPlan?:return false else null
        if(geometry.cells!=(plan?.cells?:uniformCells) ||
            geometry.width!=(plan?.codedWidth?:Math.multiplyExact(source.width,requireNotNull(uniform).columns)) ||
            geometry.height!=(plan?.codedHeight?:Math.multiplyExact(source.height,requireNotNull(uniform).rows)))return false
        val cols=uniform?.columns?:minOf(requireNotNull(plan).grid.columns,sourceInputs.size)
        val rows=uniform?.rows?:requireNotNull(plan).grid.rows
        val rects=plan?.sourceRects?:if(geometry.fullCodedCanvas || sources.any{it.sps.displayWidth!=source.displayWidth ||
            it.sps.displayHeight!=source.displayHeight || it.sps.conformanceWindowLeft!=0 ||
            it.sps.conformanceWindowTop!=0}){
            sources.mapIndexed{i,s->HevcMixedArchiveAtlasPlan.visibleRect(
                (i%cols)*source.width,(i/cols)*source.height,s.sps)}
        }else emptyList()
        val offset=Math.subtractExact(clock,scaleUs(groups[number].startUs,scale))
        return synchronized(cacheLock){
            if(closed || productionEpoch!=epoch || initialization!=null ||
                owners.get()!=1 || baseReleased.get() ||
                coldPrepared.get()?.let{it.number==number && it.epoch==epoch}!=true)return@synchronized false
            nativeClear.publish(capture.epoch){
                // Compute every fallible field before transferring ownership.
                val owned=HeapFragmentLease.take(init.copyOf())
                timescale=scale;presentationOffsetTicks=offset
                width=displayWidth;height=displayHeight;frameRate=rate
                codedWidth=sps.width;codedHeight=sps.height;atlasColumns=cols;atlasRows=rows
                sourceCodedWidth=source.width;sourceCodedHeight=source.height
                sourceDisplayWidth=source.displayWidth;sourceDisplayHeight=source.displayHeight
                mixedSourceRects=rects
                if(plan!=null)cachedMixedAtlas=plan
                initialization=owned
                true
            }
        }
    }

    private val warmer = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(1), java.util.concurrent.ThreadFactory { r -> Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "GrandVisorVodWarm").apply { isDaemon = true } })
    private val warmLock = Any()
    private var warmActiveNumber: Int? = null
    private var warmActiveTid: Int? = null
    private var warmReceipt: app.grandvisor.OptionalGroupReceipt? = null
    @Volatile private var warmPromoted: Pair<Int, Long>? = null
    @Volatile private var warmTask: Future<*>? = null
    private var warmTaskEpoch = -1L // guarded by warmLock, including queued work
    @Volatile private var warmLimit = ArchiveBufferPolicy.speculativeWarmLimit(-1)

    @Volatile private var observedHeat = -1
    internal val recoveryThermalRoom get() = observedHeat in 0..2

    fun updateThermalStatus(status: Int) {
        observedHeat = status
        val next = ArchiveBufferPolicy.speculativeWarmLimit(status)
        if (warmLimit == next) return
        warmLimit = next
        if(next==0)ahead.cancel()
        android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_PREFETCH_THERMAL status=$status maxFollowing=$next foregroundUnchanged=true")
    }
    @Volatile private var closed = false
    private val owners = java.util.concurrent.atomic.AtomicInteger(1)
    private val baseReleased = java.util.concurrent.atomic.AtomicBoolean(false)
    // Guarded by cacheLock. Shared relay ownership and seeks invalidate local delivery proof.
    private var localDeliveryEpoch = 0L
    // Separate production generation: relay lease changes do not invalidate valid media.
    @Volatile private var productionEpoch = 0L
    private class SeekTarget(val epoch:Long, val number:Int, val rewindFromUs:Long?,
                             val priorBody:java.lang.ref.WeakReference<Any>?, val successor:Int?)
    private val committedSeek = java.util.concurrent.atomic.AtomicReference<SeekTarget?>()
    private fun noteSeekRead(number:Int, epoch:Long, storage:Any, bytes:Int) {
        val seek=committedSeek.get() ?: return
        if (number!=seek.number || epoch!=seek.epoch || productionEpoch!=epoch ||
            !committedSeek.compareAndSet(seek,null)) return
        if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
            "CAMERA_SEEK_DELIVERY atlas=$atlasDiagnosticSession epoch=$epoch segment=$number " +
            "rewind=${seek.rewindFromUs!=null} composedAtCommit=${seek.priorBody!=null} " +
            "reusedComposition=${seek.priorBody?.get()===storage} bytes=$bytes scope=FIRST_LOCAL_READ")
    }
    private fun captureLocalDeliveryEpoch(): Long? = synchronized(cacheLock) {
        if (!closed && owners.get() == 1 && !baseReleased.get()) localDeliveryEpoch else null
    }
    private fun completeLocalDelivery(number: Int, lease: ArchiveFragmentLease, epoch: Long): PickerReadProof? {
        var publication: PickerReadProof? = null
        val freed = synchronized(cacheLock) {
            if (closed || owners.get() != 1 || baseReleased.get() || epoch != localDeliveryEpoch) 0L
            else {
                if (actionTrace != null) publication = cache.pickerPublication(number,lease)
                    ?.takeIf { it.production == productionEpoch && it.session == atlasDiagnosticSession }
                val demand = nativeDemand
                val rewind = demand?.takeIf { it.advancing &&
                    android.os.SystemClock.elapsedRealtime()-it.observedMs in 0L..2_000L }
                    ?.let { rewindGroup(it.positionMs) }
                cache.completeLocalDelivery(number, lease, epoch, rewind = rewind != null, rewindGroup = rewind)
            }
        }
        if (freed > 0L) android.util.Log.i("GrandVisorSingleDecoder",
            "GC_ARCHIVE_DELIVERED_TRIM number=$number retiredLogicalBytes=$freed foregroundUnchanged=true")
        return publication
    }
    fun acquireLease(): AutoCloseable {
        synchronized(cacheLock) {
            checkOpen()
            preparedHandoff.clear()
            recoveryPredecessor.clear()
            cache.invalidateLocalDelivery()
            owners.incrementAndGet()
            localDeliveryEpoch++
        }
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        return AutoCloseable { if (released.compareAndSet(false, true)) releaseOwner() }
    }
    private var initialization: HeapFragmentLease? = null
    private var presentationOffsetTicks: Long? = null
    private var timescale: Long = 0
    var width: Int = 0
        private set
    var height: Int = 0
        private set
    var frameRate: Double = 0.0
        private set
    var codedWidth: Int = 0
        private set
    var codedHeight: Int = 0
        private set
    var atlasColumns: Int = 0
        private set
    var atlasRows: Int = 0
        private set
    var sourceCodedWidth: Int = 0
        private set
    var sourceCodedHeight: Int = 0
        private set
    var sourceDisplayWidth: Int = 0
        private set
    var sourceDisplayHeight: Int = 0
        private set
    @Volatile internal var standbyGrid: StandbyGrid? = null
        private set
    var mixedSourceRects: List<HevcMixedArchiveAtlasPlan.SourceRect> = emptyList()
        private set
    val durationUs: Long get() = groups.last().let { it.startUs + it.durationUs }
    val sourceLabels: List<String> = sourceInputs.map { it.label }
    val segmentCount: Int get() = groups.size
    /** Actual visible source pictures from the selected hvcC/SPS, not the user's quality cap. */
    val actualSourceDimensions: Map<String, Pair<Int, Int>> by lazy {
        sourceInputs.indices.associate { i ->
            val sps = requireNotNull(validatedInitializations[i].tracks.single { it.handler == "vide" }
                .hevcConfiguration).sps.single()
            sourceInputs[i].label to (sps.displayWidth to sps.displayHeight)
        }
    }
    val selectedHeight: Int? get() = sourceInputs.first().format?.height
    val archiveStartTimeMs: Long? get() = sourceInputs.firstOrNull { it.label == clockLabel }?.playlist?.let {
        if (it.hasProgramDateTime) it.startTimeUs / 1000L else null
    }

    /** A fixed probe proves composition. It is never required to catch another player's clock. */
    fun prepare(positionMs: Long,clock:ArchiveStartupClock?=null) {
        checkForwardTimeline(positionMs, handoff = clock?.upcomingCameraChange == true)
        prepareProbe(positionMs, clock, cameraGroup = null)
    }

    // The interrupted probe cannot wait on its own cancellation path. Its
    // successor runs on IO and must observe real network-worker retirement.
    private val retiringCameraBatch = java.util.concurrent.atomic.AtomicReference<ArchiveFetchBatch<*>?>()
    private val watchingCameraBatch = java.util.concurrent.atomic.AtomicReference<ArchiveFetchBatch<*>?>()
    @Volatile private var activeShadow: CameraCoordinator.Plan? = null
    internal fun cameraShadowAtArm(group: Int) = activeShadow?.takeIf { it.group == group }
    private class ArmedCameraEntry(val epoch: Long, val parent: CameraParent,
                                   val ticket: app.grandvisor.CameraDecision.Transfer)
    private var armedCameraEntry: ArmedCameraEntry? = null // cacheLock

    // A dispatched prefix must never fall through to an unversioned splice,
    // even when the native owner declined its receipts or has been replaced.
    internal fun hasCameraTransfer(group: Int): Boolean = synchronized(cacheLock) {
        val bound = armedCameraEntry
        if (usesProgressiveParentResource(group)) progressiveResource.get()?.transfer != null
        else gopIndex[group]?.let { it.transfer != null || bound?.parent === it } == true
    }

    private fun parentCurrent(group: Int, proof: CameraParent, epoch: Long): Boolean {
        if (closed || baseReleased.get() || owners.get()!=1 || productionEpoch!=epoch ||
            committedSeek.get()!=null) return false
        return when (proof) {
            is ProgressiveParent -> progressiveResource.get() === proof && proof.number == group &&
                proof.epoch == epoch && coldPrepared.get()?.readIdentity === proof.readIdentity
            is IndexedParent -> {
                val parent = groups.getOrNull(group) ?: return false
                !usesProgressiveParentResource(group) && gopIndex[group] === proof &&
                    holdsIndexedParent(group, parent.startUs, parent.startUs + parent.durationUs)
            }
        }
    }

    internal fun cameraEntryCurrent(spec: ArchiveVideoSplice.Spec<HevcArchiveVodSession>): Boolean {
        val ticket = spec.entryTransfer ?: return !hasCameraTransfer(spec.group)
        return synchronized(cacheLock) {
            val bound = armedCameraEntry ?: return@synchronized false
            spec.source === this && bound.ticket === ticket && parentCurrent(spec.group, bound.parent, bound.epoch)
        }
    }

    // Capture at arm, never resolve a plan by group after the asynchronous
    // splice. A retry may already own this same group when the surface fires.
    internal fun cameraTransferAtArm(group:Int,cutUs:Long,endUs:Long,clock:ArchiveStartupClock):
        app.grandvisor.CameraDecision.Transfer? {
        val decision=clock.decision ?: return null
        val parent=groups.getOrNull(group) ?: return null
        val epoch=productionEpoch
        val proof: CameraParent = synchronized(cacheLock) {
            if (closed || baseReleased.get() || owners.get()!=1 || productionEpoch!=epoch ||
                committedSeek.get()!=null || cutUs<parent.startUs || endUs!=parent.startUs+parent.durationUs)
                return null
            if (usesProgressiveParentResource(group)) {
                val progressive = progressiveResource.get() ?: return null
                if (cutUs != parent.startUs || !parentCurrent(group, progressive, epoch)) return null
                progressive
            } else {
                val index=gopIndex[group] ?: return null
                if (!holdsIndexedParent(group,parent.startUs,endUs) ||
                    cutUs!=parent.startUs && index.second.none { it.startUs==cutUs } ||
                    index.receipts.size!=sourceInputs.size) return null
                index
            }
        }
        // Do not hold the cache lock while crossing JNI. The same immutable
        // storage must still own the pin when we return the submission ticket.
        // A verified later cut may already have replanned this exact
        // parent. A subsequent rearm must continue from that ticket.
        val original = synchronized(cacheLock) {
            armedCameraEntry?.takeIf { it.epoch == epoch && it.parent === proof }?.ticket ?: proof.transfer
        }
        val receipts = when (proof) {
            is IndexedParent -> proof.receipts
            is ProgressiveParent -> proof.receipts ?: return null
        }
        val ticket = decision.armVerified(group, cutUs, endUs, clock, receipts, original) ?: return null
        // A second arm may win while this ticket waits for the cache. Publish
        // the exact proof only while the reducer still holds this ticket.
        return synchronized(cacheLock) {
            if (!parentCurrent(group, proof, epoch) || !ticket.ownsArmForPublication())
                return@synchronized null
            armedCameraEntry = ArmedCameraEntry(epoch, proof, ticket)
            ticket
        }
    }

    @Volatile private var cameraGroupBeingPrepared: Int? = null
    @Volatile private var cameraPriorIndex: CameraPriorIndex? = null
    @Volatile private var programmeMediaOpened = false
    private var failedCameraProbe: Int? = null
    // Separate from startupSourceClock: a rearm needs network admission
    // but must not launch another speculative startup group.
    private val cameraDemand = java.util.concurrent.atomic.AtomicReference<Pair<ArchiveStartupClock,Long>?>()
    internal var preparedMovingCameraGroup: Int? = null
        private set

    private fun awaitRetiringCameraReaders() {
        retiringCameraBatch.get()?.let { prior ->
            if (!prior.awaitWorkerExit(java.util.concurrent.TimeUnit.SECONDS.toNanos(1))) {
                throw IOException("Previous camera readers are still retiring")
            }
            retiringCameraBatch.compareAndSet(prior, null)
            checkOpen()
        }
    }

    private fun prepareProbe(positionMs: Long, clock: ArchiveStartupClock?, cameraGroup: Int?,
                             progressiveMoving: Boolean = false,
                             dispatch: app.grandvisor.CameraDecision.Transfer? = null) {
        if (cameraGroup != null) awaitRetiringCameraReaders()
        if (cameraGroup != null && coldPrepared.get()?.number != cameraGroup)
            coldPrepared.getAndSet(null)?.let(::closeLocalProgressive)
        cameraGroupBeingPrepared = cameraGroup
        startupSourceClock=clock?.let{it to System.nanoTime()}
        if (cameraGroup != null) cameraDemand.set(startupSourceClock)
        try {
            prepareInternal(positionMs, cameraGroup, progressiveMoving, dispatch)
        } finally {
            startupSourceClock = null
            preparingPrefix.get()?.takeIf { it.ticket === dispatch }?.let { preparingPrefix.compareAndSet(it, null) }
            if (!progressiveMoving || cameraGroup == null || !usesProgressiveParentResource(cameraGroup)) {
                cameraDemand.set(null)
                cameraGroupBeingPrepared = null
            }
        }
    }

    // The cold-read runway can skip an entire 5.76 s group. When all exact
    // inputs are already local, try the nearest safe group first. Consumption,
    // format validation and clock checks still happen in the regular loader.
    private fun localCameraInputs(number: Int): Boolean {
        val reuse = finiteReuse ?: return false
        val budget = reuseBudget()
        if (budget <= 0) return false
        val keys = cameraKeys(number) ?: return false
        return reuse.hasCameraFragments(keys, budget, fragmentNetworkScope())
    }

    internal fun incomingSupply(window: F1HlsFeedCapture.PickerMediaWindow,
                                requests: Map<String, Pair<String, Int>>, network: Any, handlerNs: Long,
                                warm: FiniteArchiveMetadataReuse.WarmReceipt?) =
        if (closed || fragmentNetworkScope() != network) null else
            finiteReuse?.pickerSupply(requests, network, handlerNs, window.programmeStartUs, window.durationUs, warm)

    // Use the last admitted budget to avoid a system-memory query on Apply.
    internal fun residentPickerIncumbents(window: F1HlsFeedCapture.PickerMediaWindow,
                                          retainedHeights: Map<String, Int>, network: Any, handlerNs: Long): Boolean =
        residentPickerIncumbentInputs(window, retainedHeights, network, handlerNs) != null

    internal fun residentPickerIncumbentInputs(window: F1HlsFeedCapture.PickerMediaWindow,
                                                retainedHeights: Map<String, Int>, network: Any, handlerNs: Long):
        Map<FiniteArchiveMetadataReuse.FragmentKey, Int>? {
        val reuse = finiteReuse ?: return null
        val budget = pickerSourceBudget
        if (closed || budget <= 0 || retainedHeights.isEmpty() || fragmentNetworkScope() != network) return null
        val clock = sourceInputs.singleOrNull { it.label == clockLabel }?.playlist ?: return null
        if (!clock.hasProgramDateTime || window.programmeStartUs < clock.startTimeUs) return null
        val startUs = window.programmeStartUs - clock.startTimeUs
        val number = segmentAt(startUs)
        val group = groups.getOrNull(number) ?: return null
        if (group.partIndex != null || group.startUs != startUs || group.durationUs != window.durationUs) return null
        val keys = cameraKeys(number) ?: return null
        val retainedKeys = retainedHeights.map { (label, height) ->
            val lane = sourceLabels.indexOf(label)
            if (lane < 0 || sourceInputs[lane].format?.height != height) return null
            keys[lane]
        }
        return reuse.residentCameraInputs(retainedKeys, budget, network, handlerNs)
    }

    private fun cameraKeys(number:Int):List<FiniteArchiveMetadataReuse.FragmentKey>? {
        return sourceInputs.mapIndexed { i, input ->
            val segment = sourceUnit(number, i)
            val map = segment.initializationSegment ?: return null
            val expected = input.initializationMap
            if (segment.hasGapTag || segment.fullSegmentEncryptionKeyUri != null ||
                map.fullSegmentEncryptionKeyUri != null || map.url != expected.url ||
                map.byteRangeOffset != expected.byteRangeOffset || map.byteRangeLength != expected.byteRangeLength)
                return null
            val uri = UriUtil.resolveToUri(input.playlist.baseUri,segment.url)
            fragmentKey(i, segment, uri, input.playlist.discontinuitySequence + segment.relativeDiscontinuitySequence)
                ?: return null
        }
    }

    private fun fragmentKey(i:Int, segment:HlsMediaPlaylist.SegmentBase, uri:Uri, discontinuity:Int):
        FiniteArchiveMetadataReuse.FragmentKey? {
        if (!sourceInputs[i].playlist.hasEndTag || segment.drmInitData!=null ||
            segment.initializationSegment?.drmInitData!=null) return null
        return FiniteArchiveMetadataReuse.FragmentKey(uri.toString(),segment.byteRangeOffset,segment.byteRangeLength,
            sourceInitDigests[i],segment.relativeStartTimeUs,segment.durationUs,discontinuity)
    }

    // Incumbent IO-only hint. Only the selected offer's prior body can
    // overlap its init. It still needs final admission on the new owner.
    internal fun priorPickerWindow(window: F1HlsFeedCapture.PickerMediaWindow): F1HlsFeedCapture.PickerMediaWindow? {
        if (closed || !adaptiveVideoEligible || !recoveryThermalRoom ||
            frameRate != 50.0 || committedSeek.get() != null || window.positionMs != window.queueBoundaryMs) return null
        val clock = sourceInputs.singleOrNull { it.label == clockLabel }?.playlist ?: return null
        val nextUs = window.programmeStartUs - clock.startTimeUs
        if (!clock.hasProgramDateTime || nextUs < 0L || nextUs !in currentQueue().parents) return null
        val number = segmentAt(nextUs)
        val next = groups.getOrNull(number) ?: return null
        val prev = groups.getOrNull(number - 1) ?: return null
        if (next.startUs != nextUs || next.durationUs != window.durationUs ||
            prev.startUs + prev.durationUs != nextUs || prev.durationUs < 1_920_000L ||
            prev.partIndex != null || next.partIndex != null || !samePeriodAsPrevious(number)) return null
        val sample = nativeDemand ?: return null
        val age = android.os.SystemClock.elapsedRealtime() - sample.observedMs
        if (!priorOverlapEligible(sample, age, nextUs, rendererReadUs, localVideoSplice.reservedThroughUs) ||
            !localCameraInputs(number - 1)) return null
        return F1HlsFeedCapture.PickerMediaWindow(prev.startUs / 1000L, clock.startTimeUs + prev.startUs, prev.durationUs)
    }

    // An optional local index may overlap bodies already in flight.
    // Never hold the first request for a cold successor behind prior proof.
    private fun successorTransferring(number:Int):Boolean {
        val reuse=finiteReuse ?: return false
        val network=fragmentNetworkScope() ?: return false
        val keys=cameraKeys(number) ?: return false
        val hits=reuse.prioritizeCamera(keys,reuseBudget(),network) ?: return false
        val transfers=reuse.activeTransfers() ?: return false
        return hits.size<keys.size && keys.indices.all { lane ->
            if (lane in hits) return@all true
            val input=sourceInputs[lane]
            if (!input.playlist.hasProgramDateTime) return@all false
            val time=input.playlist.startTimeUs+sourceUnit(number,lane).relativeStartTimeUs
            val limit=app.grandvisor.PickerWarmSelectionPolicy.videoLimit(input.format?.height ?: 0).toLong()
            transfers.advancingPrior(ArchiveFragmentFlights.Key(keys[lane],network,input.label,time),limit,System.nanoTime())
        }
    }

    // Request just the incoming lane of the preceding parent, in parallel
    // with the regular edit. Never use the incumbent composition as new media.
    private fun priorWindow(clock: ArchiveStartupClock, number: Int):
            Pair<Int, F1HlsFeedCapture.PickerMediaWindow>? {
        val next = groups.getOrNull(number) ?: return null
        val prev = groups.getOrNull(number - 1) ?: return null
        val playlist = sourceInputs.singleOrNull { it.label == clockLabel }?.playlist ?: return null
        if (!playlist.hasProgramDateTime || prev.partIndex != null || next.partIndex != null ||
            prev.startUs + prev.durationUs != next.startUs || prev.durationUs < 1_920_000L ||
            clockLabel !in clock.incumbentLabels || !samePeriodAsPrevious(number)) return null
        val network = fragmentNetworkScope() ?: return null
        val keys = cameraKeys(number - 1) ?: return null
        val hits = finiteReuse?.prioritizeCamera(keys, reuseBudget(), network) ?: return null
        val lane = priorCameraLane(clock, next.startUs, sourceLabels, sourceInputs.map { it.format?.height },
            hits, observedHeat, app.grandvisor.MediaOriginRecovery.programmeReads.get()) ?: return null
        return lane to F1HlsFeedCapture.PickerMediaWindow(prev.startUs / 1000L,
            playlist.startTimeUs + prev.startUs, prev.durationUs)
    }

    private fun samePeriodAsPrevious(number: Int): Boolean =
        number in 1 until groups.size && sourceInputs.indices.all { lane ->
            sourceUnit(number, lane).relativeDiscontinuitySequence ==
                sourceUnit(number - 1, lane).relativeDiscontinuitySequence
        }

    /** The initial format proof must obey the same admissible window as the later handoff. */
    internal suspend fun prepareMovingCamera(clock: ArchiveStartupClock, observeClock: suspend () -> ArchiveStartupClock,
        overlapPrior: (Int, F1HlsFeedCapture.PickerMediaWindow) -> kotlinx.coroutines.Job? = { _, _ -> null }) {
        require(clock.upcomingCameraChange && adaptiveVideoEligible)
        checkForwardTimeline(clock.positionMs, handoff = true)
        finiteReuse?.noteCameraEdit()
        var currentClock = clock
        var forecastGroup = -1
        var forecastRead = -1L
        var forecastMeasured = false
        // F1HlsFeedCapture just sampled the playing owner. Reuse that one
        // observation for the first probe only. Every watcher and the final
        // confirmation still cross to Main for a fresh playback clock.
        var firstObservation = true
        var probeStartedNs = 0L
        var progressiveProbe = -1
        var lookbackGroup = -1
        var priorRead: kotlinx.coroutines.Job? = null
        var priorProgress: (() -> ArchiveFragmentFlights.Publisher?)? = null
        var deferredByProgramme = false
        // The probe watcher checks on the last programme release and on its
        // clock cadence. The earlier read must pass the same current clock,
        // deadline and capacity checks on either wake.
        data class DeferredPrior(val group: Int, val expiresNs: Long, val opening: Boolean)
        val deferredPrior = java.util.concurrent.atomic.AtomicReference<DeferredPrior?>()
        fun launchPrior(group: Int, choice: Pair<Int, F1HlsFeedCapture.PickerMediaWindow>, reason: String) {
            lookbackGroup = group - 1
            val scope = finiteReuse
            val network = fragmentNetworkScope()
            val ticket = scope?.fragmentTicket()
            val transfer = scope?.activeTransfers()
            val epoch = productionEpoch
            val media = cameraKeys(group - 1)?.getOrNull(choice.first)
            priorProgress = if (scope == null || network == null || ticket == null ||
                transfer == null || media == null) null else {
                val key = ArchiveFragmentFlights.Key(media, network, sourceLabels[choice.first],
                    choice.second.programmeStartUs)
                val limit = app.grandvisor.PickerWarmSelectionPolicy.videoLimit(
                    sourceInputs[choice.first].format?.height ?: 0).toLong()
                fun advancing(): ArchiveFragmentFlights.Publisher? {
                    if (closed || committedSeek.get()!=null || epoch!=productionEpoch ||
                        network!=fragmentNetworkScope() || scope.fragmentTicket()!=ticket ||
                        scope.activeTransfers()!==transfer) return null
                    return transfer.progressingPublisher(key,limit,System.nanoTime())
                }
                ::advancing
            }
            priorRead = overlapPrior(choice.first, choice.second)
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                "A7_PRIOR group=$lookbackGroup stage=${if (priorRead==null) "NOT_STARTED" else "REQUESTED"} reason=$reason")
        }
        val prepared = ArchiveCameraChange.prepare(
            next = { minimumGroup ->
                if (firstObservation) firstObservation = false else currentClock = observeClock()
                if (!currentClock.upcomingCameraChange || currentClock.speed != clock.speed)
                    throw CancellationException("Camera probe clock changed")
                currentClock.programmeBufferMs?.let { reserve ->
                    observePlaybackClock(currentClock.positionMs, reserve, currentClock.speed, currentClock.advancing)
                }
                // Reuse the existing deadline watcher's clock. Queued lanes
                // can use a refill immediately or back off if audio is at risk.
                cameraDemand.get()?.let { old ->
                    if (cameraDemand.compareAndSet(old, currentClock to System.nanoTime()))
                        watchingCameraBatch.get()?.capacityChanged()
                }
                // This session is still the candidate. Only the incumbent renderer
                // can issue a deadline. Never grant extra time to a new cold read.
                lateEditUntilMs = currentClock.pendingParentDeadlineMs
                val ordinary = nextSplice(this, currentClock.positionMs, emptySet(), clock.speed, minimumGroup,
                    currentClock.queuedCutsUs, currentClock.rendererReadUs, currentClock.queuedParentsUs,
                    currentClock.reservedThroughUs)
                val earlier = if (!currentClock.previousKeyframeTrial && progressiveAdaptiveDelivery && localProgressiveEnabled)
                    currentClock.queuedParentsUs.asSequence().map(::segmentAt).distinct().sorted()
                        .filter { it >= minimumGroup && groups[it].startUs in currentClock.queuedParentsUs }
                        .firstNotNullOfOrNull { number ->
                            val group = groups[number]
                            val end = group.startUs + group.durationUs
                            val pending = number == progressiveProbe &&
                                lateEditUntilMs > android.os.SystemClock.elapsedRealtime()
                            if (!progressiveMovingParentEligible(currentClock, group.startUs, end, pending)) null
                            else if (usesProgressiveParentResource(number))
                                progressiveParentCut(this, number, ArchiveTimelineSearch.msToUs(currentClock.positionMs),
                                    clock.speed, currentClock.rendererReadUs, currentClock.queuedParentsUs, emptySet())
                            else ArchiveVideoSplice.Spec(this, number, group.startUs, end, emptySet(), adaptive = true)
                        }
                else null
                val choice = listOfNotNull(ordinary, earlier).minByOrNull { it.startUs }
                val pending = deferredPrior.get()
                if (pending != null && (choice?.group != pending.group ||
                    choice.startUs != groups[pending.group].startUs || System.nanoTime() >= pending.expiresNs ||
                    usesProgressiveParentResource(pending.group))) {
                    deferredPrior.compareAndSet(pending, null)
                } else if (pending != null && app.grandvisor.MediaOriginRecovery.programmeReads.get() == 0 &&
                    (!pending.opening || priorWindowOpensInUs(currentClock,groups[pending.group].startUs)==null) &&
                    deferredPrior.compareAndSet(pending, null)) {
                    priorWindow(currentClock, pending.group)?.let {
                        deferredByProgramme = !pending.opening
                        launchPrior(pending.group, it, if (pending.opening) "WINDOW_OPEN" else "PROGRAMME_IDLE")
                    }
                }
                choice
            },
            speed = clock.speed,
            current = { checkOpen() },
            load = { spec ->
                if (actionTrace != null) probeStartedNs = System.nanoTime()
                val sample = currentClock
                val group = groups[spec.group]
                var dispatch: app.grandvisor.CameraDecision.Transfer? = null
                if (sample.decision!=null || actionTrace!=null && CameraCoordinator.plan(actionTrace,spec.group)==null) {
                    val busy=app.grandvisor.MediaOriginRecovery.programmeReads.get()
                    val workers=ArchiveCameraChange.cameraReadLimit(
                        ArchiveNetworkParallelism.measured(nativeBudgetContext,sourceInputs.size),sample,0,busy,sourceInputs.size)
                    dispatch=sample.decision?.acquire(spec.group,sample,spec.startUs,spec.endUs,workers,busy,
                        if (spec.group==forecastGroup) forecastRead else sample.recentReadMs.takeIf { it>0 } ?: -1L,
                        spec.group==forecastGroup && forecastMeasured)
                    if (actionTrace!=null && CameraCoordinator.plan(actionTrace,spec.group)==null)
                        CameraCoordinator.forecast(actionTrace,spec.group,sample,spec.startUs,spec.endUs,
                        workers,busy,sample.recentReadMs.takeIf { it>0 } ?: -1L,false,false)
                }
                activeShadow = actionTrace?.let { CameraCoordinator.plan(it,spec.group) }
                val considerPrior = (sample.previousKeyframeTrial || sample.ordinaryRecovery) &&
                    lookbackGroup < 0 && spec.startUs == group.startUs
                val programmeBusy = considerPrior && app.grandvisor.MediaOriginRecovery.programmeReads.get() != 0
                val prior = if (considerPrior) priorWindow(sample, spec.group) else null
                val parentBlock = progressiveMovingParentBlock(sample, group.startUs, group.startUs + group.durationUs)
                val progressiveBlock = when {
                    sample.previousKeyframeTrial -> "INDEXED_TRIAL"
                    !progressiveAdaptiveDelivery || !localProgressiveEnabled -> "ROUTE"
                    fragmentNetworkScope() == null -> "NETWORK_SCOPE"
                    parentBlock != null -> parentBlock
                    localCameraInputs(spec.group) -> "ALL_INPUTS_RESIDENT"
                    preferCompleteCameraEdit(sample,sourceLabels,group.startUs) -> "COMPLETE_EDIT_PROOF"
                    protectInnerCameraCuts(sample, group.startUs, group.startUs + group.durationUs) ->
                        "PRESERVE_UNREAD_IDRS"
                    // The experiment may prefer a prefix to a speculative prior
                    // only when there is no queued inner opportunity to lose.
                    actionTrace!=null && CameraCoordinator.enabled(actionTrace,Candidate.PROGRESSIVE) &&
                        sample.queuedCutsUs.none { it>group.startUs && it<group.startUs+group.durationUs } &&
                        sample.rendererReadUs>=0 && !programmeBusy && recoveryThermalRoom -> null
                    prior != null && sample.recentReadMs in 1L..1_200L &&
                        group.startUs / 1000L - sample.positionMs >=
                            maxOf(700L, sample.recentReadMs * 5 / 4) + 100L + ArchiveCameraChange.QUEUE_LEAD_MS ->
                        "RETAIN_PRIOR_CUT"
                    preferIndexedCameraParent(sample, group.startUs, group.startUs + group.durationUs,
                        sourceLabels) -> "RETAIN_INNER_CUTS"
                    else -> null
                }
                val progressiveMoving = progressiveBlock == null
                if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                    "A7_PROGRESSIVE_PROBE group=${spec.group} admitted=$progressiveMoving reason=${progressiveBlock ?: "ELIGIBLE"} " +
                        "positionMs=${sample.positionMs} rendererReadUs=${sample.rendererReadUs} " +
                        "parentStartUs=${group.startUs} candidateStartUs=${spec.startUs}")
                progressiveProbe = if (progressiveMoving) spec.group else -1
                // If the earlier request has already landed, build its GOP
                // index before opening the streaming successor. Never close,
                // wait on or replace a progressive reader to fetch a prior.
                var priorIndexed = false
                val localPrior = progressiveMoving && prior != null && localCameraInputs(spec.group - 1)
                if (localPrior) priorIndexed = retainCurrentRecoveryParent(spec.group,group.startUs)
                if (localPrior && !priorIndexed && successorTransferring(spec.group)) {
                    val budget = priorCompletionBudgetMs(sample, group.startUs, recoveryThermalRoom,
                        app.grandvisor.MediaOriginRecovery.programmeReads.get())
                    val stage = if (budget <= 0L) "NO_BUDGET" else try {
                        kotlinx.coroutines.withTimeoutOrNull(minOf(85L, budget)) {
                            runInterruptible(Dispatchers.IO) {
                                prepareHandoffAt((groups[spec.group - 1].startUs + 999L) / 1_000L,
                                    cameraClock = sample, beforeSuccessor = spec.group)
                                cachedProbeSegment(spec.group - 1)?.use { parent ->
                                    if (pieces(spec.group - 1, parent).any { it.endUs == group.startUs })
                                        "INDEXED" else "NO_MATCHING_GOP"
                                } ?: "MISSING_PARENT"
                            }
                        } ?: "TIMEOUT"
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (failure: Exception) { "DECLINED_${failure.javaClass.simpleName}" }
                    priorIndexed = stage == "INDEXED"
                    if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                        "A7_PRIOR group=${spec.group-1} stage=PROGRESSIVE_PREPARE indexed=$priorIndexed result=$stage")
                }
                // A progressive probe can finish as an indexed whole parent
                // (no early unit). Keep the exact prior in flight for that
                // case. Never wait for it if a streaming resource won.
                if (considerPrior) {
                    val opensUs = priorWindowOpensInUs(sample,group.startUs)
                    when {
                        priorIndexed -> lookbackGroup = spec.group - 1
                        // Recheck resident inputs after prepareProbe if the successor
                        // became a whole parent. A local hit needs no new flight.
                        localPrior -> lookbackGroup = spec.group - 1
                        prior != null -> launchPrior(spec.group, prior, if (progressiveMoving) "STREAM_PROBE" else "INDEXED")
                        opensUs != null && recoveryThermalRoom -> {
                            // No delay. The regular 50 ms watcher can do one
                            // fresh full admission check up to two ticks late.
                            deferredPrior.set(DeferredPrior(spec.group, System.nanoTime() + (opensUs+100_000L)*1_000L, true))
                            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                "A7_PRIOR group=${spec.group-1} stage=DEFERRED reason=WINDOW opensUs=$opensUs")
                        }
                        programmeBusy -> {
                            deferredPrior.set(DeferredPrior(spec.group, System.nanoTime() + 300_000_000L, false))
                            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                "A7_PRIOR group=${spec.group-1} stage=DEFERRED reason=PROGRAMME_READ")
                        }
                        app.grandvisor.DiagnosticLogs.recording -> android.util.Log.i("GrandVisorSingleDecoder",
                            "A7_PRIOR group=${spec.group-1} stage=INELIGIBLE")
                    }
                }
                try {
                    runInterruptible(Dispatchers.IO) { prepareProbe(sample.positionMs, sample, spec.group, progressiveMoving, dispatch) }
                } finally { deferredPrior.set(null) }
                tryRetainCachedHandoffAt((spec.startUs + 999L) / 1000L)
            },
            positionMs = { currentClock.positionMs },
            startupMediaPreparation = true,
            inputsReady = ::localCameraInputs,
            initialForecast = { spec ->
                val keys = cameraKeys(spec.group)
                val local = keys?.let { finiteReuse?.prioritizeCamera(it, reuseBudget(), fragmentNetworkScope()) }
                val hits = local?.size
                val programmeReads = app.grandvisor.MediaOriginRecovery.programmeReads.get()
                val workers = ArchiveCameraChange.cameraReadLimit(
                    ArchiveNetworkParallelism.measured(nativeBudgetContext,sourceInputs.size), currentClock, 0,
                    programmeReads,sourceInputs.size)
                val observed = fetchOrder.upperForecastMs(
                    LongArray(sourceInputs.size) { sourceUnit(spec.group,it).byteRangeLength },
                    IntArray(sourceInputs.size) { sourceInputs[it].format?.bitrate ?: 0 },
                    groups[spec.group].durationUs, local.orEmpty(), workers.coerceAtLeast(1))
                val estimate = observed ?: ArchiveCameraChange.forecastMs(
                    sourceInputs.size, hits ?: 0, workers, currentClock.recentReadMs)
                val last = ArchiveCameraChange.lastUsableCut(spec, currentClock.queuedCutsUs,
                    currentClock.rendererReadUs) ?: spec.startUs
                val available = ((last / 1000.0 - currentClock.positionMs) / clock.speed).toLong() -
                    ArchiveCameraChange.QUEUE_LEAD_MS
                val reserve = currentClock.programmeBufferMs ?: -1L
                val projected = if (observed == null && hits!=null && hits==sourceInputs.size-1 &&
                    currentClock.recentReadMs in 1L..5000L)
                    app.grandvisor.CameraDemand.deliveryRunway(currentClock.recentReadMs,hits) -
                        ArchiveCameraChange.QUEUE_LEAD_MS else estimate
                if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                    "A11_FORECAST trace=${actionTrace?.id} group=${spec.group} readMs=$estimate projectedMs=$projected " +
                        "availableMs=$available workers=$workers hits=$hits rendererUs=${currentClock.rendererReadUs}")
                // Compare an unseen camera with recent programme deliveries.
                // Never treat a prediction as a hit or skip a cut on this evidence.
                var comparable:Long?=null
                // Keep the raw estimate for shadow rejection statistics. comparable
                // is filtered by the rescue policy and would bias the sample.
                var shadowOriginMs:Long?=null
                if ((app.grandvisor.DiagnosticLogs.recording || currentClock.decision!=null &&
                        observed==null && estimate>available) && keys!=null && local!=null &&
                    keys.size-local.size==1 && finiteReuse!=null) {
                    val lane=keys.indices.firstOrNull { it !in local }
                    val net=fragmentNetworkScope()
                    val ticket=finiteReuse.fragmentTicket()
                    if (lane!=null && net!=null && ticket!=null) {
                        val key=keys[lane]
                        val uri=android.net.Uri.parse(key.uri)
                        val bytes=key.length.takeIf { it>0 } ?: ((sourceInputs[lane].format?.bitrate ?: 0)
                            .toLong()*key.durationUs.coerceIn(0,60_000_000)/8_000_000L)
                        val cost=uri.encodedAuthority?.takeIf { uri.scheme=="https" && uri.userInfo==null }
                            ?.let { finiteReuse.runway(ticket)?.estimate(it,net,bytes,android.os.SystemClock.elapsedRealtime()) }
                        shadowOriginMs=cost
                        val runway=if (cost==null) -1L else reserve-
                            kotlin.math.ceil((cost+ArchiveCameraChange.QUEUE_LEAD_MS)*clock.speed.toDouble()).toLong()
                        val verdict=when {
                            cost==null -> "UNKNOWN"
                            !recoveryThermalRoom || workers<=0 || programmeReads>0 ||
                                runway<app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS || cost>available -> "DEFER"
                            else -> "ADMIT"
                        }
                        if (observed==null && currentClock.rendererReadUs>=0 && currentClock.advancing)
                            comparable=ArchiveCameraChange.comparableReadMs(cost,available,estimate,reserve,
                                workers,programmeReads,recoveryThermalRoom,currentClock.speed)
                        if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT","A12_ORIGIN_SHADOW trace=${actionTrace?.id} group=${spec.group} " +
                            "lane=$lane bytes=$bytes currentMs=$estimate measuredMs=$cost remainingMs=$runway " +
                            "availableMs=$available programmeReads=$programmeReads verdict=$verdict")
                    }
                }
                // A forecast may rescue a safe earlier probe. It must never
                // suppress a previously feasible indexed cut.
                val predictedMiss = estimate > 0 && minOf(estimate,projected) > available && currentClock.advancing &&
                    ArchiveCameraChange.indexedCutsAllowed(clock.speed)
                val observedEarlierCut = (last > spec.startUs && ArchiveCameraChange.hasFutureCut(
                    spec, currentClock.positionMs, clock.speed, currentClock.queuedCutsUs,
                    currentClock.rendererReadUs)) || ArchiveCameraChange.unread(spec.startUs, currentClock.rendererReadUs) &&
                    (spec.startUs in currentClock.queuedParentsUs || spec.startUs in currentClock.queuedCutsUs)
                val rate = currentClock.programmeFrameRate?.takeIf { it.isFinite() && it > 0.0 }
                    ?: sourceInputs.firstOrNull { it.label == clockLabel }?.format?.frameRate?.toDouble()
                val frameTimeMs = rate?.takeIf { it.isFinite() && it > 0.0 }
                    ?.let { kotlin.math.ceil(1_000.0 / it).toLong() } ?: 0L
                val group = groups[spec.group]
                val prefixCandidate = progressiveAdaptiveDelivery && localProgressiveEnabled &&
                    progressiveMovingParentEligible(currentClock, group.startUs, group.startUs + group.durationUs)
                // This candidate may keep a current probe. All existing
                // admission, reference, renderer and final arm checks remain.
                val entry = CameraCoordinator.permitted(actionTrace,Candidate.ENTRY) &&
                    CameraExperimentPolicy.tryCurrent(currentClock,observedEarlierCut,available,reserve,
                        sourceInputs.size-(hits ?: 0),programmeReads,recoveryThermalRoom)
                forecastGroup=spec.group
                val baselineRead=minOf(estimate,projected)
                val rescue=comparable?.takeIf { predictedMiss && observedEarlierCut && it<baselineRead }
                val decision = currentClock.decision?.plan(currentClock,spec.startUs,spec.endUs,
                    workers,hits==sourceInputs.size,rescue ?: baselineRead)
                val admitted=rescue!=null && decision!=null && decision.entryUs>=0
                forecastRead=if (admitted) requireNotNull(rescue) else baselineRead
                forecastMeasured=observed!=null || admitted
                if (decision!=null && app.grandvisor.DiagnosticLogs.recording)
                    android.util.Log.i("PitwallPlanT","CAMERA_DECISION trace=${actionTrace?.id} group=${spec.group} " +
                        "mode=${decision.acquisition} entryUs=${decision.entryUs} flags=${decision.flags} originRescue=$admitted readMs=$forecastRead")
                // A forecast commits only the choice of parent to read. The
                // replacement index must still prove the exact entry later.
                val probe = decision!=null && decision.entryUs>=0 || prefixCandidate || entry || predictedMiss && (ArchiveCameraChange.canMeasureEarlierGroup(
                    available, currentClock.recentReadMs, reserve, clock.speed,
                    observedEarlierCut, frameTimeMs) ||
                    (hits != null && recoveryThermalRoom && workers > 0 && ArchiveCameraChange.canProbeSingleMissingInput(
                        available, baselineRead, reserve, clock.speed, sourceInputs.size - hits,
                        programmeReads, observedEarlierCut)) ||
                    ArchiveCameraChange.canProbePartlyCachedCut(available, estimate, reserve, clock.speed,
                        sourceInputs.size, hits ?: 0, workers, programmeReads, observedEarlierCut))
                val skip = predictedMiss && !probe
                if (actionTrace!=null && app.grandvisor.DiagnosticLogs.recording) {
                    val pressure=finiteReuse?.recentlyFull()
                    val missing=hits?.let { sourceInputs.size-it } ?: -1
                    val measured=observed ?: shadowOriginMs
                    val comparison=CameraAdmissionComparison.evaluate(reserve,currentClock.speed,measured,
                        available,observedEarlierCut && last>currentClock.reservedThroughUs,
                        observedHeat,pressure,programmeReads,workers,missing)
                    app.grandvisor.A12Trace.event(actionTrace.id,"admissionComparison",System.nanoTime(),
                        "group" to spec.group.toLong(),"reserveMs" to reserve,"floors" to comparison.passedFloors,
                        "legacyMs" to app.grandvisor.CameraDemand.deliveryRunway(currentClock.recentReadMs,hits ?: sourceInputs.size),
                        "leadMs" to ArchiveCameraChange.QUEUE_LEAD_MS,"forecastMs" to baselineRead,
                        "measuredMs" to (measured ?: -1L),"consumedMs" to comparison.consumedMs,
                        "availableMs" to available,"workers" to workers.toLong(),"missing" to missing.toLong(),
                        "programme" to programmeReads.toLong(),"heat" to observedHeat.toLong(),
                        "cachePressure" to (pressure?.let { if (it) 1L else 0L } ?: -1L),
                        "probeAllowed" to (if (skip) 0L else 1L),"wouldAdmit" to comparison.verdict)
                }
                actionTrace?.let { trace ->
                    CameraCoordinator.forecast(trace,spec.group,currentClock,spec.startUs,spec.endUs,
                        workers,programmeReads,estimate,observed!=null,skip)
                }
                actionTrace?.switchTiming?.forecast(spec.group,hits,sourceInputs.size,workers,estimate,available,skip,
                    currentClock.recentReadMs,probe)
                when {
                    probe -> ArchiveCameraChange.ProbeForecast.TRY_CURRENT
                    skip -> ArchiveCameraChange.ProbeForecast.TRY_LATER
                    else -> ArchiveCameraChange.ProbeForecast.DEFAULT
                }
            },
            coldCutTooClose = { spec -> ArchiveCameraChange.coldInternalCutTooClose(
                spec, currentClock.positionMs, clock.speed, currentClock.queuedCutsUs, currentClock.recentReadMs) },
            // Even if the start passes, this exact download can still serve
            // a later queued cut. The final claim checks both stream clocks.
            laterCutQueued = { target -> ArchiveCameraChange.hasFutureCut(
                target, currentClock.positionMs, clock.speed, currentClock.queuedCutsUs, currentClock.rendererReadUs) },
            // Only the initial estimate changes. Live clock and dual IDR
            // verification still decide whether a prepared group may arm.
            probeMs = ArchiveCameraChange.probeRunwayMs(sourceInputs.size,clock,
                sourceInputs.singleOrNull()?.label?.takeIf { it==clockLabel }),
            programmeReserveMs = { currentClock.programmeBufferMs ?: -1L },
            singleMissingReadMs = { group ->
                val keys = cameraKeys(group)
                if (keys != null && keys.size > 1 && finiteReuse?.prioritizeCamera(
                        keys,reuseBudget(),fragmentNetworkScope())?.size == keys.size-1)
                    currentClock.recentReadMs else null
            },
            lastQueuedCutUs = { target -> ArchiveCameraChange.lastUsableCut(
                target,currentClock.queuedCutsUs,currentClock.rendererReadUs) },
        ) { outcome, group, budget ->
            if (probeStartedNs > 0L) actionTrace?.recordStartupCameraGroup(group,probeStartedNs,System.nanoTime(),budget,outcome)
            if (outcome != "READY") {
                failedCameraProbe = group
                actionTrace?.switchTiming?.abandoned(group,outcome)
            }
            android.util.Log.i("GrandVisorSingleDecoder",
                "CAMERA_STARTUP_PROBE group=$group result=$outcome budgetMs=$budget")
        }
        if (prepared == null) throw IOException("No independent camera group could be prepared in time")
        preparedMovingCameraGroup = prepared.group
        val preparedParent: CameraParent? = synchronized(cacheLock) {
            if (usesProgressiveParentResource(prepared.group)) progressiveResource.get()
            else gopIndex[prepared.group]
        }
        preparedParent?.transfer?.let { transfer ->
            // openLength admitted a queued unit. Rust still requires
            // the independently observed lane origins to authorize staging.
            if (preparedParent is ProgressiveParent) transfer.usable()
            transfer.staged()
        }
        cameraShadowAtArm(prepared.group)?.let(CameraCoordinator::staged)
        val previous = groups.getOrNull(prepared.group - 1)
        val canUsePrior = (currentClock.previousKeyframeTrial || currentClock.ordinaryRecovery) &&
            prepared.startUs == groups[prepared.group].startUs && recoveryThermalRoom
        // Prefer the verified proof that is already resident. This path
        // performs no composition or network reads, even if normal playback
        // is loading. It does not authorize a particular renderer cut.
        val retainedPrior = canUsePrior && retainCurrentRecoveryParent(prepared.group, prepared.startUs)
        if (!retainedPrior && previous != null && lookbackGroup != prepared.group - 1 &&
            prepared.startUs == groups[prepared.group].startUs &&
            !usesProgressiveParentResource(prepared.group) && !usesProgressiveParentResource(prepared.group - 1) &&
            previous.startUs + previous.durationUs == prepared.startUs &&
            reclaimPriorIndex(currentClock, previous.startUs, prepared.startUs) &&
            samePeriodAsPrevious(prepared.group) && localCameraInputs(prepared.group - 1)) {
            lookbackGroup = prepared.group - 1
            priorRead = null // never wait for a different parent
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                "A7_PRIOR group=$lookbackGroup stage=LOCAL_RECHECK")
        }
        if (!retainedPrior && lookbackGroup >= 0 && lookbackGroup == prepared.group - 1 && canUsePrior &&
            !usesProgressiveParentResource(prepared.group)) {
            // Only the overlapping job for this exact prior lane may finish.
            // It is never restarted. Keep the pinned successor as the fallback
            // and require a fresh clock before any local, cache-only proof.
            val prior = groups[lookbackGroup]
            val slackMs = prepared.startUs / 1000L - currentClock.positionMs
            val started = System.nanoTime()
            val resident = localCameraInputs(lookbackGroup)
            fun remaining(clock: ArchiveStartupClock, local: Boolean) = priorCompletionBudgetMs(clock, prepared.startUs,
                recoveryThermalRoom, app.grandvisor.MediaOriginRecovery.programmeReads.get(),
                pinnedLocalOnly = local, deferredByProgramme = deferredByProgramme)
            val baseBudget = remaining(currentClock, resident)
            val pending = priorRead
            // #196 edit 88. The optional job returned immediately while a
            // different read of the exact same previous segment was running.
            // Only observe a progressing owner, inside the original budget.
            val observed = if (baseBudget>85L && !resident && pending?.isActive!=true)
                priorProgress?.invoke() else null
            val budget=priorPublisherBudgetMs(baseBudget,observed!=null,slackMs,
                prepared.startUs-currentClock.rendererReadUs,currentClock.programmeBufferMs ?: 0L)
            val waitMs=(budget-85L).coerceAtLeast(0L)
            fun stillReading() = if (observed!=null) priorProgress?.invoke()===observed else pending?.isActive==true
            suspend fun awaitPrior(ms:Long) {
                kotlinx.coroutines.withTimeoutOrNull(ms) {
                    if (observed==null) pending?.join()
                    else while (stillReading() && recoveryThermalRoom &&
                        app.grandvisor.MediaOriginRecovery.programmeReads.get()==0 &&
                        !localCameraInputs(lookbackGroup)) {
                        // Wake immediately on exact publisher completion. The
                        // timer only rechecks independent health/clock changes.
                        kotlinx.coroutines.withTimeoutOrNull(8L) { observed.awaitRetirement() }
                    }
                }
            }
            val waited = waitMs > 0L && !resident && (observed!=null || pending?.isActive==true)
            if (waited) {
                awaitPrior(waitMs)
                currentClock = observeClock()
            }
            // Build 178: the exact prior had delivered 243,988 bytes at the
            // soft timeout. Allow that body to finish once. Never issue a
            // second request or extend a stalled, retired or header-only read.
            val grace = if (waited && stillReading() &&
                hasRetainedHandoffAt((prepared.startUs + 999L) / 1000L))
                priorBodyGraceMs(budget, (System.nanoTime() - started) / 1_000_000L,
                    remaining(currentClock, false), priorProgress?.invoke() != null)
            else 0L
            if (grace > 0L) {
                awaitPrior(grace)
                currentClock = observeClock()
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            // The prior can have completed during the normal probe or
            // our clock refresh. A zero socket wait budget does not
            // invalidate a local proof that still fits the unread margin.
            val localProof = priorLocalProofMs(currentClock, prepared.startUs, sourceLabels.size,
                recoveryThermalRoom, app.grandvisor.MediaOriginRecovery.programmeReads.get())
            val proofMs = if (!waited) localProof
                else minOf(localProof, budget + grace - elapsedMs)
            val result = when {
                proofMs <= 0L || committedSeek.get() != null ||
                    !hasRetainedHandoffAt((prepared.startUs + 999L) / 1_000L) -> "DEADLINE"
                !localCameraInputs(lookbackGroup) -> if (waited && stillReading()) "READ_TIMEOUT" else "MISS"
                else -> try {
                    kotlinx.coroutines.withTimeoutOrNull(proofMs) {
                        runInterruptible(Dispatchers.IO) {
                            prepareHandoffAt((prior.startUs + 999L) / 1000L, cameraClock = currentClock)
                        }
                        "INDEXED"
                    } ?: "TIMEOUT"
                } catch (cancel: CancellationException) { throw cancel }
                catch (failed: Exception) { "DECLINED_${failed.javaClass.simpleName}" }
            }
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                "A7_PRIOR group=$lookbackGroup stage=$result slackMs=$slackMs waited=$waited observedPublisher=${observed!=null} " +
                    "budgetMs=$budget graceMs=$grace proofBudgetMs=$proofMs beforeProofMs=$elapsedMs elapsedUs=${(System.nanoTime()-started)/1000} " +
                    "programmeReads=${app.grandvisor.MediaOriginRecovery.programmeReads.get()} localInputs=$resident " +
                    "reserveMs=${currentClock.programmeBufferMs} rendererLeadUs=${prepared.startUs-currentClock.rendererReadUs} " +
                    "queued=${prepared.startUs in currentClock.queuedParentsUs}")
        }
    }

    // A moving cut changes the media group only. Keep the immutable
    // initialization proof on this session. A failed proof is never cached.
    private val checkedCameraInitializations by lazy {
        validatedInitializations.forEach { report ->
            val track = report.tracks.single { it.handler == "vide" }
            if (track.encrypted) throw ProtectedArchiveBackendRequired()
            require(track.hevcConfiguration != null) { "Archive input is not HEVC CMAF" }
        }
        true
    }

    private fun prepareInternal(positionMs: Long, cameraGroup: Int?, progressiveMoving: Boolean,
                                dispatch: app.grandvisor.CameraDecision.Transfer?) {
        val started = System.nanoTime()
        startupTimeline.begin(productionEpoch,android.os.SystemClock.elapsedRealtime())
        startupStage("PREPARE_ENTER")
        require(sourceInputs.size in 1..app.grandvisor.AppState.MAX_SINGLE_DECODER_FEEDS)
        check(checkedCameraInitializations)
        val probe = cameraGroup ?: segmentAt(ArchiveTimelineSearch.msToUs(positionMs))
        actionProbe = probe to productionEpoch
        val coldNativeRequested = nativeClear.requested
        // Prepare and verify the manifest without borrowing a full extra CMAF copy.
        var prefixPrepared=false
        try {
            // Both paths use the same verified native bytes. A moving edit
            // must have its own unread whole-parent cut and programme reserve.
            val cold = startupSourceClock?.first
            val canStreamEdit = progressiveMoving && (cold?.decision == null || dispatch != null)
            if (localProgressiveEnabled && (canStreamEdit || cold?.advancing == false &&
                (!progressiveAdaptiveDelivery || cold.coldLocalStart && cameraGroup == null && reservedAtlasSlots == null))) {
                val epoch=synchronized(cacheLock){checkOpen();productionEpoch}
                val network = fragmentNetworkScope()
                val load=openLocalProgressive(probe,epoch,0L,C.LENGTH_UNSET.toLong(),preflight=true,dispatch=dispatch)
                try {
                    prefixPrepared = if (progressiveMoving) {
                        val parent = groups[probe]
                        val endUs = parent.startUs + parent.durationUs
                        load.awaitMovingPrefix(frameRate, { android.os.SystemClock.elapsedRealtime() }) {
                            val (sample, observedNs) = cameraDemand.get() ?: return@awaitMovingPrefix null
                            val now = System.nanoTime()
                            val position = sample.positionMs + (now - observedNs).coerceAtLeast(0L) / 1_000_000L
                            val fresh = sample.copy(positionMs = position)
                            val late = lateEditUntilMs > android.os.SystemClock.elapsedRealtime()
                            if (!progressiveMovingParentEligible(fresh, parent.startUs, endUs, late)) null
                            else parent.startUs / 1_000L - position
                        }
                    } else load.openLength() == C.LENGTH_UNSET.toLong()
                } catch (failure: IOException) {
                    closeLocalProgressive(load)
                    if (!progressiveAdaptiveDelivery || Thread.currentThread().isInterrupted ||
                        closed || epoch != productionEpoch || failure is InterruptedIOException) throw failure
                    // No decoder has seen these bytes. Try the ordinary
                    // resource contract, including the full native proof.
                    startupStage("STARTUP_PREFIX_PRECOMMIT_FALLBACK")
                    delivery.prove(probe, dispatch)
                } catch (failure: Throwable) {
                    closeLocalProgressive(load)
                    throw failure
                }
                if (progressiveAdaptiveDelivery) {
                    if (prefixPrepared) {
                        val supply = preparingPrefix.get()?.takeIf { it.ticket === dispatch && it.reader === load.readIdentity }
                        val receipts = supply?.receipts
                        if (dispatch != null && receipts == null) {
                            closeLocalProgressive(load)
                            throw IOException("Camera prefix lost its producer")
                        }
                        if (supply != null) receipts?.forEachIndexed { lane, r ->
                            supply.deliver(lane, r.cached, r.joined, r.bytes)
                        }
                        progressiveResource.set(ProgressiveParent(probe, epoch, network, load.readIdentity, dispatch, receipts))
                    } else closeLocalProgressive(load)
                }
                if(!prefixPrepared)startupStage("PARENT_WAIT_NO_EARLY_UNIT")
            }else {
                // Exact reason the old decoder cannot exchange ownership for
                // an incomplete parent. A moving clock may only hand off a
                // pinned, validated resource at the actual position.
                startupStage(when {
                    !localProgressiveEnabled -> "PARENT_WAIT_INELIGIBLE_LOCAL_ROUTE"
                    startupSourceClock?.first?.advancing==true -> "PARENT_WAIT_MOVING_HANDOFF"
                    else -> "PARENT_WAIT_STATIONARY_CLOCK_UNAVAILABLE"
                })
                delivery.prove(probe, dispatch)
            }
        } catch (error: ArchiveVodMediaException) {
            // A rejected trial may retry the exact existing geometry once,
            // but only before any initialization/fragment has been published.
            if (!compactTrialActive || Thread.currentThread().isInterrupted ||
                synchronized(cacheLock) { initialization != null || closed }) throw error
            compactCandidate = null
            compactDecisionMade = true
            ClearCompactAtlasTrial.retire(atlasDiagnosticSession)
            nativeClear.invalidateForSeek()
            fillerDiagnosticEpoch = null
            android.util.Log.w("GrandVisorSingleDecoder","ARCHIVE_COMPACT_TRIAL_REJECTED retry=BASELINE_BEFORE_PUBLICATION")
            delivery.prove(probe, dispatch)
        }
        startupStage(if(prefixPrepared)"PROGRESSIVE_PREFIX_READY" else "COMPLETE_PARENT_READY")
        if (prefixPrepared && progressiveMoving) startupStage("CAMERA_PROGRESSIVE_PARENT_READY")
        val mediaReadyMs = (System.nanoTime() - started) / 1_000_000L
        startupProbeProducerMs = mediaReadyMs
        if (app.grandvisor.DiagnosticLogs.recording) shadowForecast.observe(mediaReadyMs)
        // A missed camera boundary changes the required media, but this
        // session owns one immutable MPD until retirement. Never skip the
        // fragment proof above or share a parsed manifest across sessions.
        val pendingManifest = synchronized(cacheLock) {
            checkOpen()
            if (validatedStaticManifest == null) manifestOwner(cameraGroup != null).retain() else null
        }
        if (pendingManifest != null) {
            val parsed = pendingManifest.use { manifest ->
                manifest.readStream { stream ->
                    androidx.media3.exoplayer.dash.manifest.DashManifestParser().parse(MANIFEST_URI, stream)
                }
            }
            require(!parsed.dynamic && parsed.periodCount == 1) { "Archive MPD must have one finite period" }
            synchronized(cacheLock) {
                checkOpen()
                if (validatedStaticManifest == null) validatedStaticManifest = parsed
            }
        }
        startupStage("STATIC_MPD_VALIDATED")
        if (app.grandvisor.DiagnosticLogs.recording)
            android.util.Log.i("PitwallPlanS", "S37_PART_TIMELINE units=${groups.size} advertisedPartUnits=${groups.count { it.partIndex != null }} " +
                "scope=SELECTED_AUTHORIZED_FINITE_HLS_PARTS completeNativeProof=MANDATORY")
        android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_PREPARED feeds=${sourceInputs.size} segments=$segmentCount " +
            "sourceHeight=$selectedHeight output=${width}x$height probe=$probe fullFrames=${!prefixPrepared} earlyNativePrefix=$prefixPrepared clock=ONE_PLAYER " +
            "probeReadyMs=$mediaReadyMs preparedMs=${(System.nanoTime() - started) / 1_000_000L} " +
            "coldRequestedRust=$coldNativeRequested coldActual=${nativeClear.decision.actual} " +
            "coldReason=${nativeClear.decision.reason}")
        android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_SOURCE_RENDITIONS " +
            sourceInputs.mapIndexed { index, input ->
                val actual = actualSourceDimensions.getValue(input.label)
                val sps = requireNotNull(validatedInitializations[index].tracks.single { it.handler == "vide" }
                    .hevcConfiguration).sps.single()
                "${input.label}=${actual.first}x${actual.second}" +
                    "(coded=${sps.width}x${sps.height}," +
                    "hls=${input.format?.width ?: "unknown"}x${input.format?.height ?: "unknown"})"
            }.joinToString(", "))
    }

    /** A single catch-up group after the cold proof, before disturbing a working
     * decoder. Retain the verified geometry and first fragment, never restart
     * manifests or native proof for ordinary forward clock movement. The caller
     * chooses the final handoff clock once; this must not chase it in a loop. */
    internal fun prepareHandoffAt(positionMs: Long, retainForDecoder: Boolean = false,
                                  cameraChange: Boolean = false, cameraClock: ArchiveStartupClock? = null,
                                  beforeSuccessor: Int? = null) {
        val target = segmentAt(ArchiveTimelineSearch.msToUs(positionMs))
        if(coldReady(target,productionEpoch)){
            if(retainForDecoder)startupStage("FINAL_NATIVE_PREFIX_READY")
            return
        }
        val cacheOnly = cameraClock != null && (beforeSuccessor != null || target < (preparedMovingCameraGroup ?: 0))
        fun hasProgressiveOwner() =
            coldPrepared.get() != null || localProgressive.get() != null || progressiveResource.get() != null
        if (beforeSuccessor != null) {
            // This optional proof cannot close a reader, consume a new
            // transfer, or displace a previously prepared successor.
            if (cameraClock == null || retainForDecoder || beforeSuccessor != target + 1 ||
                beforeSuccessor !in groups.indices || !samePeriodAsPrevious(beforeSuccessor) ||
                preparedMovingCameraGroup != null || hasProgressiveOwner() ||
                !localCameraInputs(target)) throw IOException("Prior camera index unavailable")
        } else if (!cacheOnly) {
            // A different frozen group needs its ordinary exact proof.
            coldPrepared.getAndSet(null)?.let(::closeLocalProgressive)
        }
        // Actual frozen demand wins over startup speculation. A matching
        // producer is promoted and joined rather than downloaded twice.
        if (!cacheOnly) preemptUnrelatedWarmup(target)
        val epoch = synchronized(cacheLock) { checkOpen(); productionEpoch }
        val started = System.nanoTime()
        // A contains-only check is not a lease. Verify actual ownership for
        // this exact segment and seek epoch, even on a cache hit.
        val cached = synchronized(cacheLock) { checkOpen(); cache.readLease(target) }
        val lease = cached ?: run {
            // The streaming successor owns a reader and its production work.
            // An optional earlier cut can use an existing lease, but must
            // leave that fallback intact when it needs fresh composition.
            if (cacheOnly && hasProgressiveOwner()) throw IOException("Keeping prepared streaming camera fallback")
            val isCamera = cameraChange || cameraClock != null
            if (isCamera) {
                awaitRetiringCameraReaders()
                cameraPriorIndex = if (cacheOnly)
                    CameraPriorIndex(target, epoch, beforeSuccessor, fragmentNetworkScope()) else null
                cameraGroupBeingPrepared = target
                cameraDemand.set(cameraClock?.let { it to System.nanoTime() })
            }
            try {
                delivery.obtainLease(target, loaderOwnsRetry=cacheOnly) {
                    !closed && productionEpoch == epoch && (!cacheOnly || committedSeek.get()==null)
                }
            } finally {
                if (isCamera) {
                    cameraDemand.set(null)
                    cameraGroupBeingPrepared = null
                    cameraPriorIndex = null
                }
            }
        }
        var transferred = false
        var heldPrevious = false
        try {
            synchronized(cacheLock) {
                if (closed || productionEpoch != epoch || Thread.currentThread().isInterrupted)
                    throw ArchiveWarmupCancelledException()
                if (cached == null && !cacheOnly) {
                    // Feed measured catch-up cost into the next moving-target forecast.
                    // A cache hit must never train the network/producer estimate.
                    startupProbeProducerMs = ((System.nanoTime() - started) / 1_000_000L)
                        .coerceIn(1L, 24_000L)
                    if (app.grandvisor.DiagnosticLogs.recording) shadowForecast.observe(startupProbeProducerMs)
                }
                if (retainForDecoder && owners.get() == 1 && !baseReleased.get()) {
                    preparedHandoff.install(target, epoch, lease)
                    transferred = true
                } else if (cacheOnly && (beforeSuccessor ?: preparedMovingCameraGroup) == target + 1) {
                    val cut = groups[target + 1].startUs
                    heldPrevious = retainRecoveryParent(target + 1, cut, epoch, lease)
                    transferred = heldPrevious
                }
            }
            if (heldPrevious && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("PitwallPlanT", "A7_PRIOR group=$target stage=PINNED bytes=${lease.size}")
            android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_HANDOFF_PREPARE atlasSession=$atlasDiagnosticSession segment=$target cached=${cached!=null} " +
                "waitMs=${(System.nanoTime()-started)/1_000_000L} epoch=$epoch bytes=${lease.size} retained=$transferred proof=LEASE_VERIFIED cacheOnly=$cacheOnly")
            if (retainForDecoder) startupStage("FINAL_FRAGMENT_READY")
        } finally { if (!transferred) lease.close() }
    }

    private val wholeArchiveGroups by lazy { groups.none { it.partIndex != null } }
    internal fun retainRemovedInputs(next: HevcArchiveVodSession, number: Int) {
        val reuse = finiteReuse ?: return
        if (!reuse.snapshotsEnabled() || closed || number !in groups.indices) return
        val removed = sourceLabels.indices.filter { sourceLabels[it] !in next.sourceLabels }
        if (removed.isEmpty()) return
        val network = fragmentNetworkScope() ?: return
        val keys = buildList<FiniteArchiveMetadataReuse.FragmentKey> {
            for (group in number..minOf(number+1, groups.lastIndex)) {
                val all = cameraKeys(group) ?: continue
                for (lane in removed) add(all[lane])
            }
        }
        val retained = reuse.retainForUndo(keys,network)
        if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
            "CAMERA_RETAIN_INPUTS removed=${removed.size} keys=${keys.size} retained=$retained")
    }

    internal fun retireVideoPrefetch() {
        // The original session may remain the audio owner. Stop scheduling
        // its old video layout without interrupting promoted foreground reads.
        videoPrefetchRetired = true
        ahead.cancel()
    }

    /**
     * The old session can be the programme audio owner for the rest of the
     * race. Once Media3 has irrevocably claimed a single-source replacement,
     * free just its obsolete stitched pictures. Never touch raw undo inputs,
     * programme resources, the codec or the queued prefix. Cache retirement
     * preserves outstanding leases until the final reader drops them.
     */
    internal fun releaseClaimedVideo(graph:HevcArchiveVodSession, next:HevcArchiveVodSession, number:Int) {
        if (sourceInputs.size<2 || next.sourceInputs.size!=1 || next.clockLabel !in sourceLabels ||
            !adaptiveVideoEligible || !next.adaptiveVideoEligible || !videoPrefetchRetired ||
            graph.localVideoSplice.acceptsReader(graph,this) ||
            !graph.localVideoSplice.acceptsReader(graph,next,number)) return
        val epoch = productionEpoch
        val started = System.nanoTime()
        try {
            // Serialized behind any running old warmup. Its in-flight input
            // transfers may have a subscriber, so do not cancel those reads.
            warmer.execute {
                try {
                    val released = synchronized(cacheLock) {
                        if (closed || productionEpoch!=epoch || owners.get()!=1 || baseReleased.get() ||
                            committedSeek.get()!=null || !videoPrefetchRetired) return@execute
                        val before = cache.memorySnapshot()
                        preparedHandoff.clear()
                        recoveryPredecessor.clear()
                        cache.clear()
                        gopIndex.clear()
                        phaseWindows.clear()
                        val after = cache.memorySnapshot()
                        before.unique-after.unique to after.retiredPinned
                    }
                    if (app.grandvisor.DiagnosticLogs.recording)
                        android.util.Log.i("GrandVisorSingleDecoder",
                            "CAMERA_CLAIM_RELEASE atlas=$atlasDiagnosticSession group=$number " +
                            "oldFeeds=${sourceInputs.size} releasedBytes=${released.first} " +
                            "pinnedBytes=${released.second} elapsedUs=${(System.nanoTime()-started)/1000L} scope=OLD_VIDEO_CACHE")
                } catch (failure:Exception) {
                    android.util.Log.w("GrandVisorSingleDecoder",
                        "CAMERA_CLAIM_RELEASE_FAILED reason=${failure.javaClass.simpleName}")
                }
            }
        } catch (_:java.util.concurrent.RejectedExecutionException) {
            // The queue is full or this owner is already shutting down.
            // Its regular final cleanup still owns all unreleased entries.
            if (app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("GrandVisorSingleDecoder","CAMERA_CLAIM_RELEASE_DEFERRED group=$number")
        }
    }

    internal val adaptiveVideoEligible get() = reservedAtlasSlots == null &&
        (!localProgressiveEnabled || progressiveAdaptiveDelivery) &&
        !compactTrialActive && archiveStartTimeMs != null && wholeArchiveGroups
    internal val pickerPreparationEligible get() = adaptiveVideoEligible ||
        (reservedAtlasSlots != null && !localProgressiveEnabled && !compactTrialActive &&
            archiveStartTimeMs != null && wholeArchiveGroups)

    internal fun supportsAdaptiveOutput(codec: String, speed: Float): Boolean =
        HevcArchiveDecoderCapability.supportsExactClearAtlas(codec, codedWidth, codedHeight,
            frameRate * speed, sourceTiles.first().sps)

    internal fun adaptiveTimelineMatches(next: HevcArchiveVodSession, programme: String): Boolean =
        adaptiveTimelineBlock(next, programme) == null

    internal fun adaptiveTimelineBlock(next: HevcArchiveVodSession, programme: String): ArchiveCameraChange.Block? {
        if (!adaptiveVideoEligible || !next.adaptiveVideoEligible) return ArchiveCameraChange.Block.ROUTE
        if (closed || next.closed || owners.get() != 1 || next.owners.get() != 1) return ArchiveCameraChange.Block.OWNER
        val primary = audioUris[programme] ?: return ArchiveCameraChange.Block.AUDIO
        if (primary != next.audioUris[programme] || primary !in stableAudioUris || primary !in next.stableAudioUris)
            return ArchiveCameraChange.Block.AUDIO
        if (!canRetainCaptions(next, programme)) return ArchiveCameraChange.Block.CAPTIONS
        if (archiveStartTimeMs != next.archiveStartTimeMs || frameRate != next.frameRate ||
            groups.size != next.groups.size) return ArchiveCameraChange.Block.CLOCK
        if (next.preparedStaticManifest() == null) return ArchiveCameraChange.Block.PROVIDER
        val before = sourceTiles.first().sps
        val after = next.sourceTiles.first().sps
        if (before.bitDepthLuma != after.bitDepthLuma || before.bitDepthChroma != after.bitDepthChroma ||
            before.chromaFormatIdc != after.chromaFormatIdc ||
            before.profileTierLevel.profileIdc != after.profileTierLevel.profileIdc) return ArchiveCameraChange.Block.FORMAT
        // Each extractor applies its own presentation offset and timescale.
        if (groups.indices.any { i ->
            groups[i].startUs != next.groups[i].startUs || groups[i].durationUs != next.groups[i].durationUs
        }) return ArchiveCameraChange.Block.CLOCK
        return null
    }

    private fun canRetainCaptions(next: HevcArchiveVodSession, programme: String): Boolean {
        val before = captionSources[programme]
        val after = next.captionSources[programme]
        val retain = ArchiveCaptionSource.canRetain(before, after)
        if (before != after && app.grandvisor.DiagnosticLogs.recording) {
            android.util.Log.i("GrandVisorSingleDecoder", "CAMERA_TEXT_CHECK retain=$retain " +
                "masterSame=${before?.masterUri == after?.masterUri} renditionsSame=${before?.renditions == after?.renditions} " +
                "videoFrom=${before?.streamKeys?.firstOrNull()?.streamIndex} videoTo=${after?.streamKeys?.firstOrNull()?.streamIndex} " +
                "textKeysSame=${before?.streamKeys?.drop(1) == after?.streamKeys?.drop(1)}")
        }
        return retain
    }

    internal val localVideoSplice = ArchiveVideoSplice<HevcArchiveVodSession>()

    /** A static DASH source hashes its own representation ID and publishes a
     * fixed segment timeline. Reuse its video loader only for exact media
     * times, coded layout, programme, and complete initialization bytes. */
    internal fun spliceCompatible(next: HevcArchiveVodSession, programme: String): Boolean =
        owners.get() == 1 && next.owners.get() == 1 && sameSpliceMedia(next, programme)

    internal val hasRelayBitrateEvidence: Boolean
        get() = !closed && adaptiveVideoEligible && !localProgressiveEnabled &&
            sourceInputs.all { (it.format?.averageBitrate ?: 0) > 0 }

    /** The relay already owns a lease and cannot change its published layout,
     * playlists or initialization. Only a declared bitrate improvement within
     * that exact geometry is eligible. Check all seekable parents on IO. */
    internal fun relayBitrateImproves(next: HevcArchiveVodSession, programme: String,
                                     eligibleOnboards: Set<String>?): Boolean {
        if (this === next || next.owners.get() != 1 || next.baseReleased.get() ||
            !adaptiveVideoEligible || !next.adaptiveVideoEligible ||
            clockLabel != next.clockLabel || clockLabel !in sourceLabels || programme !in sourceLabels ||
            sourceLabels != next.sourceLabels || actualSourceDimensions != next.actualSourceDimensions ||
            atlasRows != next.atlasRows || timescale <= 0 || presentationOffsetTicks == null)
            return false
        // A passive retry can upgrade only an eligible onboard. Preserve the
        // exact compressed source resources on every other lane.
        val retainedLanes = if (eligibleOnboards == null) emptySet() else sourceInputs.indices.filterTo(mutableSetOf()) {
            val label = sourceInputs[it].label
            label == programme || label == clockLabel || label !in eligibleOnboards
        }
        var improved = false
        for (lane in sourceInputs.indices) {
            val before = sourceInputs[lane]
            val after = next.sourceInputs[lane]
            val a = before.format ?: return false
            val b = after.format ?: return false
            if (a.averageBitrate <= 0 || b.averageBitrate < a.averageBitrate ||
                a.peakBitrate > 0 && b.peakBitrate < a.peakBitrate) return false
            if (lane in retainedLanes) {
                if (a != b || !sameRelayResource(before.initializationMap, before.playlist.baseUri,
                        after.initializationMap, after.playlist.baseUri)) return false
            } else if (b.averageBitrate > a.averageBitrate) improved = true
            val left = before.playlist
            val right = after.playlist
            if (!left.hasEndTag || !right.hasEndTag || !left.hasProgramDateTime || !right.hasProgramDateTime ||
                left.startTimeUs != right.startTimeUs || left.discontinuitySequence != right.discontinuitySequence ||
                left.mediaSequence != right.mediaSequence) return false
        }
        if (!improved || !sameSpliceMedia(next, programme) || !sourceGroupsMatch(next,retainedLanes)) return false
        next.checkRelayTimeline(0L)
        return true
    }

    /** Verify the current, still-unopened parent after the archive-wide checks. */
    internal fun relayCutCompatible(next: HevcArchiveVodSession, target: Int, boundaryUs: Long): Boolean =
        target in 1 until groups.size && target < next.groups.size &&
            samePeriodAsPrevious(target) && next.samePeriodAsPrevious(target) &&
            groups[target].startUs == boundaryUs &&
            groups[target - 1].let { it.startUs + it.durationUs } == boundaryUs

    /** The baked receiver keeps its fixed stream. Only the selected silent
     * camera may change in the sender's adaptive decoder. */
    internal fun preservesBakedUpgradeInputs(next: HevcArchiveVodSession, programme: String, upgraded: String): Boolean {
        if (this === next || upgraded == programme || upgraded == clockLabel || upgraded !in sourceLabels ||
            clockLabel != next.clockLabel || sourceLabels != next.sourceLabels ||
            !adaptiveTimelineMatches(next,programme)) return false
        val retained = sourceInputs.indices.filterTo(mutableSetOf()) { sourceInputs[it].label != upgraded }
        if (retained.any { lane ->
            val before = sourceInputs[lane]
            val after = next.sourceInputs[lane]
            before.format == null || before.format != after.format ||
                !sameRelayResource(before.initializationMap,before.playlist.baseUri,
                    after.initializationMap,after.playlist.baseUri)
        }) return false
        return sourceGroupsMatch(next,retained)
    }

    private fun sourceGroupsMatch(next: HevcArchiveVodSession, retainedLanes: Set<Int>): Boolean {
        for (number in groups.indices) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            for (lane in sourceInputs.indices) {
                val before = sourceUnit(number, lane)
                val after = next.sourceUnit(number, lane)
                if (before.hasGapTag || after.hasGapTag || before.relativeStartTimeUs != after.relativeStartTimeUs ||
                    before.durationUs != after.durationUs ||
                    before.relativeDiscontinuitySequence != after.relativeDiscontinuitySequence) return false
                if (lane in retainedLanes) {
                    val beforeBase = sourceInputs[lane].playlist.baseUri
                    val afterBase = next.sourceInputs[lane].playlist.baseUri
                    val beforeMap = before.initializationSegment ?: return false
                    val afterMap = after.initializationSegment ?: return false
                    if (!sameRelayResource(before, beforeBase, after, afterBase) ||
                        !sameRelayResource(beforeMap, beforeBase, afterMap, afterBase)) return false
                }
            }
        }
        return true
    }

    private fun sameRelayResource(before: HlsMediaPlaylist.SegmentBase, beforeBase: String,
                                  after: HlsMediaPlaylist.SegmentBase, afterBase: String): Boolean =
        before.byteRangeOffset == after.byteRangeOffset && before.byteRangeLength == after.byteRangeLength &&
            (beforeBase == afterBase && before.url == after.url ||
                UriUtil.resolve(beforeBase, before.url) == UriUtil.resolve(afterBase, after.url))

    private fun sameSpliceMedia(next: HevcArchiveVodSession, programme: String): Boolean {
        val primary = audioUris[programme] ?: return false
        if (closed || next.closed ||
            localProgressiveEnabled || next.localProgressiveEnabled || compactTrialActive || next.compactTrialActive ||
            reservedAtlasSlots != next.reservedAtlasSlots ||
            archiveStartTimeMs == null || archiveStartTimeMs != next.archiveStartTimeMs ||
            primary != next.audioUris[programme] || primary !in stableAudioUris || primary !in next.stableAudioUris ||
            !canRetainCaptions(next, programme) ||
            width != next.width || height != next.height || codedWidth != next.codedWidth || codedHeight != next.codedHeight ||
            atlasColumns != next.atlasColumns || sourceCodedWidth != next.sourceCodedWidth ||
            sourceCodedHeight != next.sourceCodedHeight || sourceDisplayWidth != next.sourceDisplayWidth ||
            sourceDisplayHeight != next.sourceDisplayHeight || mixedSourceRects != next.mixedSourceRects ||
            frameRate != next.frameRate ||
            timescale != next.timescale || presentationOffsetTicks != next.presentationOffsetTicks ||
            groups.size != next.groups.size) return false
        if (groups.indices.any {
            val before = groups[it]; val after = next.groups[it]
            before.startUs != after.startUs || before.durationUs != after.durationUs
        }) return false
        return matchesInitialization(next)
    }

    private fun unopenedVideoGroup(positionMs: Long, speed: Float = 1f, readUs: Long = rendererReadUs,
                                   reservedThroughUs: Long = localVideoSplice.reservedThroughUs): Int? {
        val positionUs = ArchiveTimelineSearch.msToUs(positionMs)
        if (adaptiveVideoEligible) {
            // Leave time to queue the new parameter sets before the first IDR.
            val future = ArchiveCameraChange.switchFenceUs(positionUs, speed, readUs)
            val next = segmentAt(maxOf(future, reservedThroughUs)) + 1
            return next.takeIf { it in groups.indices }
        }
        val number = localVideoSplice.nextAfter(segmentAt(positionUs)) ?: return null
        val group = groups.getOrNull(number) ?: return null
        return number.takeIf { group.startUs - positionUs in 1..7_000_000 }
    }

    /** Use only a real, published group. This is the byte identity for preparation,
     * never a licence to overwrite a renderer input or a sample queue. */
    internal fun catchUpMediaWindow(positionMs: Long): F1HlsFeedCapture.PickerMediaWindow? {
        if (closed || !adaptiveVideoEligible || positionMs < 0 || groups.isEmpty()) return null
        val position = ArchiveTimelineSearch.msToUs(positionMs)
        val group = groups.getOrNull(segmentAt(position)) ?: return null
        if (group.partIndex != null || position !in group.startUs until group.startUs + group.durationUs) return null
        val clock = sourceInputs.singleOrNull { it.label == clockLabel }?.playlist ?: return null
        if (!clock.hasProgramDateTime) return null
        return F1HlsFeedCapture.PickerMediaWindow((group.startUs + 999L) / 1000L,
            clock.startTimeUs + group.startUs,group.durationUs,positionMs)
    }

    @Volatile internal var catchUpRequest: app.grandvisor.CatchUpRequest? = null
        set(value) {
            if (field !== value) field?.releasePictures()
            field = value
        }

    private fun recoveryPriorEligible(number: Int, cutUs: Long, epoch: Long): Boolean {
        if (closed || baseReleased.get() || epoch != productionEpoch || committedSeek.get() != null ||
            owners.get() != 1 || !recoveryThermalRoom || !adaptiveVideoEligible || frameRate != 50.0 ||
            number !in 1 until groups.size || groups[number].startUs != cutUs ||
            !samePeriodAsPrevious(number)) return false
        val previous = groups[number - 1]
        return previous.startUs + previous.durationUs == cutUs
    }

    /** Called under cacheLock after the previous composed output is indexed.
     * Transfer the existing lease without copying or preserving an unproved
     * partial response. The ordinary successor retains its own lease. */
    private fun retainRecoveryParent(number: Int, cutUs: Long, epoch: Long, lease: ArchiveFragmentLease): Boolean {
        if (!recoveryPriorEligible(number, cutUs, epoch)) return false
        val network = fragmentNetworkScope() ?: return false
        return recoveryPredecessor.install(number, cutUs, epoch, network, lease, pieces(number - 1, lease))
    }

    private fun retainCurrentRecoveryParent(number: Int, cutUs: Long): Boolean = synchronized(cacheLock) {
        val epoch = productionEpoch
        if (!recoveryPriorEligible(number, cutUs, epoch)) return@synchronized false
        val network = fragmentNetworkScope() ?: return@synchronized false
        if (recoveryPredecessor.identity(number, cutUs, epoch, network) != null) return@synchronized true
        val lease = try { cache.readLease(number - 1) } catch (_: ArchiveVodMediaException) { null }
            ?: return@synchronized false
        if (retainRecoveryParent(number, cutUs, epoch, lease)) true
        else { lease.close(); false }
    }

    internal fun claimRecoveryParent(request: app.grandvisor.CatchUpRequest?) = synchronized(cacheLock) {
        val epoch = productionEpoch
        val network = if (request != null && request.source === this &&
            recoveryPriorEligible(request.group, request.cutUs, epoch)) fragmentNetworkScope() else null
        if (request == null || network == null) {
            recoveryPredecessor.clear()
            return@synchronized
        }
        // The exact final cut may have moved after preflight. Borrow only a
        // complete resident output. Never wait for the origin or compose here.
        recoveryPredecessor.claimOrPin(request.group, request.cutUs, epoch, network) {
            val previous = request.group - 1
            val lease = try { cache.readLease(previous) } catch (_: ArchiveVodMediaException) { null }
                ?: return@claimOrPin null
            app.grandvisor.RecoveryPredecessor.Proof(lease, pieces(previous, lease))
        }
    }

    private fun previousRecoveryRead(request: app.grandvisor.CatchUpRequest, epoch: Long,
                                     loader: Boolean): app.grandvisor.RecoveryPredecessor.Proof? {
        val number = request.group
        val cutUs = request.cutUs
        var failure = "PREVIOUS_NOT_RESIDENT"
        var supply = "CACHE"
        val proof = synchronized(cacheLock) {
            if (request.source !== this || !recoveryPriorEligible(number, cutUs, epoch)) {
                failure = "PREVIOUS_SCOPE_CHANGED"
                return@synchronized null
            }
            val network = if (recoveryPredecessor.holding) fragmentNetworkScope() else null
            val pinned = recoveryPredecessor.identity(number, cutUs, epoch, network)
            if (pinned != null) {
                // The worker can borrow the pinned backing. Only the actual
                // loader consumes the held lease after opening the successor.
                // A different resident output is never substituted.
                val currentIdentity = cache.identityAt(number - 1)?.get()
                if (currentIdentity != null && currentIdentity !== pinned) {
                    recoveryPredecessor.clear()
                    failure = "PREVIOUS_IDENTITY_CHANGED"
                    return@synchronized null
                }
                if (loader) {
                    val retained = recoveryPredecessor.take(number, cutUs, epoch, network)
                    if (retained != null) {
                        supply = "PINNED"
                        return@synchronized retained
                    }
                } else {
                    return@synchronized try {
                        recoveryPredecessor.borrow(number, cutUs, epoch, network, cache::borrowPinned)
                    } catch (_: ArchiveVodMediaException) {
                        null
                    }
                }
            }
            val lease = try { cache.readLease(number - 1) }
            catch (_: ArchiveVodMediaException) { failure = "PREVIOUS_LEASE_LIMIT"; null }
                ?: return@synchronized null
            val index = pieces(number - 1, lease)
            if (index.none { it.endUs == cutUs }) {
                lease.close()
                failure = "PREVIOUS_GOP_NOT_INDEXED"
                return@synchronized null
            }
            app.grandvisor.RecoveryPredecessor.Proof(lease, index)
        }
        if (loader) {
            if (proof == null) request.unavailable(failure)
            else if (app.grandvisor.DiagnosticLogs.recording)
                request.diagnostic("PREVIOUS_PARENT", "supply=$supply bytes=${proof.lease.size}")
        }
        return proof
    }

    /** Race only local proof against Media3's normal claim. Never wait on
     * the worker or transfer a loader lease to it. The opening reader must
     * identify both parent bodies again before the plan can become visible. */
    internal fun startRecoveryProof(request: app.grandvisor.CatchUpRequest) {
        val candidate = request.source
        val epoch = candidate.productionEpoch
        if (request !== catchUpRequest || closed || candidate.closed || !candidate.recoveryThermalRoom) return
        try {
            proofWorker.execute {
                try {
                    if (request !== catchUpRequest || closed || !candidate.recoveryThermalRoom ||
                        epoch != candidate.productionEpoch || candidate.committedSeek.get() != null) return@execute
                    if (candidate.usesProgressiveParentResource(request.group)) {
                        candidate.progressiveResource.get()?.let { parent ->
                            candidate.inspectProgressiveRecovery(request, epoch, parent.readIdentity, loader = false)
                        }
                        return@execute
                    }
                    candidate.cachedProbeSegment(request.group)?.use { lease ->
                        if (request === catchUpRequest && epoch == candidate.productionEpoch)
                            candidate.inspectRecovery(request, lease, epoch, loader = false)
                    }
                } catch (failure: Exception) {
                    if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.d("PitwallPlanT",
                        "A7_RECOVERY_PROOF stage=SKIPPED reason=${failure.javaClass.simpleName}")
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // No waiting work or additional owner. The loader retains its usual proof path.
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.d("PitwallPlanT",
                "A7_RECOVERY_PROOF stage=SKIPPED reason=BUSY")
        }
    }

    private fun inspectProgressiveRecovery(request: app.grandvisor.CatchUpRequest, epoch: Long,
                                           identity: Any, loader: Boolean) {
        val number = request.group
        fun eligible() = request.source === this && recoveryThermalRoom &&
            recoveryParent(number, request.cutUs, epoch, identity)
        if (!eligible()) {
            if (loader) request.unavailable("PROGRESSIVE_PARENT_SCOPE")
            return
        }
        previousRecoveryRead(request, epoch, loader)?.use { prior ->
            if (!eligible()) {
                if (loader) request.unavailable("PROGRESSIVE_PARENT_SCOPE")
                return
            }
            request.prepare(prior.index, prior.lease,
                app.grandvisor.RecoveryParents(epoch, identity, prior.lease.storageIdentity), loader)
            if (!eligible()) request.unavailable("PROGRESSIVE_PARENT_SCOPE")
        }
    }

    private fun inspectRecovery(request: app.grandvisor.CatchUpRequest, body: ArchiveFragmentLease,
                                epoch: Long, loader: Boolean) {
        val number = request.group
        fun inspect(indexed: List<ArchiveGop>, prior: ArchiveFragmentLease) {
            if (!loader && indexed.isEmpty()) return
            if (closed || epoch != productionEpoch) {
                if (loader) request.unavailable("PRODUCTION_EPOCH_CHANGED")
                return
            }
            request.prepare(indexed, prior, app.grandvisor.RecoveryParents(
                epoch, body.storageIdentity, prior.storageIdentity), loader)
        }
        if (number > 0 && request.cutUs == groups[number].startUs) {
            previousRecoveryRead(request, epoch, loader)?.use { inspect(it.index, it.lease) }
        } else inspect(pieces(number, body), body)
    }

    @Volatile internal var trialPacingUntilMs = 0L

    internal fun nextPickerMediaWindow(positionMs: Long, speed: Float): F1HlsFeedCapture.PickerMediaWindow? {
        // Warm the parent actually targeted by nextSplice. A queued internal
        // keyframe belongs to the current parent, not the next segment. Keep
        // the media identity separate from the deadline for joining the read.
        val lead = if (adaptiveVideoEligible && ArchiveCameraChange.indexedCutsAllowed(speed))
            ArchiveCameraChange.switchFenceUs(ArchiveTimelineSearch.msToUs(positionMs), speed, rendererReadUs) else null
        val queue = currentQueue()
        val fallback = unopenedVideoGroup(positionMs, speed)?.let { groups[it].startUs }
        val cut = if (lead == null) fallback else {
            val parent = queue.parents.firstOrNull { it > lead }
            val internal = queue.cuts.firstOrNull { it > lead }
            minOf(parent ?: Long.MAX_VALUE, internal ?: Long.MAX_VALUE,
                fallback?.takeIf { it > lead } ?: Long.MAX_VALUE).takeUnless { it == Long.MAX_VALUE }
        } ?: return null
        val group = groups.getOrNull(segmentAt(cut)) ?: return null
        if (group.partIndex != null) return null
        val clock = sourceInputs.singleOrNull { it.label == clockLabel }?.playlist ?: return null
        if (!clock.hasProgramDateTime) return null
        return F1HlsFeedCapture.PickerMediaWindow((group.startUs + 999L) / 1_000L,
            clock.startTimeUs + group.startUs, group.durationUs, (cut + 999L) / 1_000L)
    }

    // No media retained here. Advertise only observed chunk starts and the
    // exact next continuation after an independently verified, queued prefix.
    internal class QueueEvidence(val parents:List<Long> = emptyList(), val cuts:List<Long> = emptyList()) {
        // Never modify Media3's raw observation or its compare-and-set identity.
        // A queue may survive a publication and, after a proved seek, a rebase.
        @Volatile private var filtered: Pair<Long, QueueEvidence>? = null
        fun after(floor: Long): QueueEvidence {
            if (floor < 0L) return this
            filtered?.let { if (it.first == floor) return it.second }
            val eligible = if (parents.none { it <= floor } && cuts.none { it <= floor }) this
                else QueueEvidence(parents.filter { it > floor }, cuts.filter { it > floor })
            filtered = floor to eligible
            return eligible
        }
    }
    private val queueEvidence = java.util.concurrent.atomic.AtomicReference(QueueEvidence())
    internal fun observedQueue() = queueEvidence.get()
    internal fun currentQueue() = observedQueue().after(localVideoSplice.reservedThroughUs)
    // A refresh begun before seek, release or a newer refresh must not
    // republish observations from an obsolete Media3 queue.
    internal fun publishQueue(expected:QueueEvidence, parents:List<Long>, cuts:List<Long>) =
        queueEvidence.compareAndSet(expected,QueueEvidence(parents,cuts))
    internal fun invalidateCameraQueue() {
        rendererReadUs = -1L
        protectedPickerCut = null
        queueEvidence.set(QueueEvidence())
    }
    internal val queuedParentsUs get() = currentQueue().parents
    internal val queuedCutsUs get() = currentQueue().cuts
    @Volatile internal var rendererReadUs = -1L
    @Volatile internal var editReadAheadUntilMs = 0L
    @Volatile internal var lateEditUntilMs = 0L
    internal data class ProtectedPickerCut(val positionUs: Long, val expiresMs: Long)
    @Volatile internal var protectedPickerCut: ProtectedPickerCut? = null
    internal fun unreadCuts(): List<Long> {
        val read = rendererReadUs
        val cuts = queuedCutsUs
        return if (read < 0) cuts else cuts.filter { ArchiveCameraChange.unread(it, read) }
    }
    internal fun recordCameraBoundary(
        stage:String, positionMs:Long, speed:Float, timing:app.grandvisor.A4SwitchTiming?,
        selected:ArchiveVideoSplice.Spec<HevcArchiveVodSession>?=null,
    ) {
        if (!app.grandvisor.DiagnosticLogs.recording || !adaptiveVideoEligible || positionMs<0 ||
            !ArchiveCameraChange.indexedCutsAllowed(speed)) return
        val positionUs = ArchiveTimelineSearch.msToUs(positionMs)
        val read = rendererReadUs
        val fence = ArchiveCameraChange.switchFenceUs(positionUs,speed,read)
        val floor = localVideoSplice.reservedThroughUs
        val evidence = ArchiveCameraChange.boundaryEvidence(positionUs,speed,read,observedQueue().after(floor).cuts,
            groups.getOrNull(segmentAt(maxOf(positionUs,floor))+1)?.startUs,
            groups.getOrNull(segmentAt(maxOf(fence,floor))+1)?.startUs,
            selected?.startUs,selected?.pinnedIdr==true || selected?.pinnedParent==true)
        val waitMs = evidence.firstUnreadUs?.let { (it-positionUs)/(1000.0*speed) }
        timing?.boundary(stage,positionUs,read,evidence,waitMs,selected?.startUs)
        android.util.Log.i("GrandVisorSingleDecoder",
            "CAMERA_BOUNDARY stage=$stage positionUs=$positionUs rendererReadUs=$read reservedThroughUs=$floor " +
            "nextStartUs=${evidence.nextStartUs} firstUnreadUs=${evidence.firstUnreadUs} " +
            "minimumWaitMs=$waitMs selectedUs=${selected?.startUs} reason=${evidence.reason}")
    }

    private data class PublishedStage(val epoch:Long, val id:Long, val storage:java.lang.ref.WeakReference<Any>)
    private val stagedGroups = linkedMapOf<Int, PublishedStage>()

    // Match the inspected fragment again at decoder handoff. A native bind
    // followed by ordinary recovery must not be credited as a prebuilt cut.
    internal fun submittedStage(group:Int):Long? = synchronized(cacheLock) {
        val stage=stagedGroups[group] ?: return@synchronized null
        val owner=stage.storage.get() ?: return@synchronized null
        stage.id.takeIf { stage.epoch==productionEpoch && gopIndex[group]?.first?.get() === owner }
    }

    // Playback can be 50+ seconds behind the reader. Keep timing only,
    // never leases, CMAF headers or a claim that these samples are resident.
    private val phaseWindows = linkedMapOf<Int,List<Pair<Long,Long>>>()
    internal fun inspectedWindow(positionUs:Long):Pair<Long,Long>? = synchronized(cacheLock) {
        if (closed || positionUs<0L || groups.isEmpty()) return@synchronized null
        phaseWindows[segmentAt(positionUs)]?.firstOrNull { positionUs>=it.first && positionUs<it.second }
    }

    // Receipts travel with the bounded weak storage index. No camera bytes
    // or network authority are held after the original fetch.
    private class IndexedParent(val first:java.lang.ref.WeakReference<Any>,val second:List<ArchiveGop>,
                                val receipts:List<app.grandvisor.CameraDecision.LaneReceipt>,
                                override val transfer: app.grandvisor.CameraDecision.Transfer?,
                                val originReads: List<F1DashFeedCapture.SourceRead>) : CameraParent {
        val resourceId: String by lazy { java.util.UUID.randomUUID().toString() }
    }
    private val gopIndex = linkedMapOf<Int, IndexedParent>()
    internal fun hasIndexedGops() = synchronized(cacheLock) { gopIndex.values.any { it.second.isNotEmpty() } }
    internal fun pieces(number: Int, lease: ArchiveFragmentLease? = null) = synchronized(cacheLock) {
        val entry = gopIndex[number]
        if (entry == null || lease != null && entry.first.get() !== lease.storageIdentity) emptyList()
        else entry.second
    }

    // A relay lease can outlive the cache entry. Never certify a different
    // generation of the same group or mistake a partial group for its parent.
    internal fun verifiedParentEndUs(number: Int, lease: ArchiveFragmentLease): Long? = synchronized(cacheLock) {
        val entry = gopIndex[number] ?: return@synchronized null
        if (closed || entry.first.get() !== lease.storageIdentity) return@synchronized null
        val group = groups.getOrNull(number) ?: return@synchronized null
        if (group.partIndex != null || group.startUs < 0 || group.durationUs <= 0 ||
            group.startUs > Long.MAX_VALUE - group.durationUs) return@synchronized null
        val end = group.startUs + group.durationUs
        if (entry.second.isNotEmpty() &&
            (entry.second.first().startUs != group.startUs || entry.second.last().endUs != end)) return@synchronized null
        end
    }

    internal fun relayIndexedPhase(number: Int, lease: ArchiveFragmentLease): Pair<String, List<ArchivePhaseWindow>>? =
        synchronized(cacheLock) {
            val entry = gopIndex[number] ?: return@synchronized null
            if (entry.second.isEmpty() || verifiedParentEndUs(number, lease) == null) return@synchronized null
            val rate = frameRate.takeIf { it in 1.0..240.0 } ?: return@synchronized null
            val windows = entry.second.map { cut ->
                val exactFrames = (cut.endUs-cut.startUs)*rate/1_000_000
                val frames = Math.round(exactFrames).toInt()
                if (frames !in 2..512 || kotlin.math.abs(exactFrames-frames) > .01) return@synchronized null
                ArchivePhaseWindow(cut.startUs, cut.endUs, frames)
            }
            entry.resourceId to windows
        }

    internal fun relayOriginReads(number: Int, lease: ArchiveFragmentLease): List<app.grandvisor.PairedCameraOrigin> =
        synchronized(cacheLock) {
            val entry = gopIndex[number] ?: return@synchronized emptyList()
            if (entry.originReads.isEmpty() || verifiedParentEndUs(number, lease) == null)
                return@synchronized emptyList()
            entry.originReads.map { app.grandvisor.PairedCameraOrigin(entry.resourceId, number.toLong()+1L, it) }
        }

    internal fun holdsIndexedCut(number:Int, cutUs:Long, endUs:Long):Boolean = synchronized(cacheLock) {
        val start = groups.getOrNull(number)?.startUs ?: return@synchronized false
        cutUs > start && holdsIndexedParent(number,start,endUs) &&
            gopIndex[number]?.second?.any { it.startUs == cutUs } == true
    }

    internal fun holdsIndexedParent(number:Int, startUs:Long, endUs:Long):Boolean = synchronized(cacheLock) {
        if (closed || baseReleased.get() || owners.get()!=1 || !adaptiveVideoEligible) return@synchronized false
        val group=groups.getOrNull(number) ?: return@synchronized false
        val index=gopIndex[number] ?: return@synchronized false
        group.partIndex==null && group.startUs==startUs && group.startUs+group.durationUs==endUs &&
            (index.second.isEmpty() || (index.second.first().startUs==startUs && index.second.last().endUs==endUs)) &&
            preparedHandoff.holds(number,productionEpoch,index.first.get())
    }

    /**
     * Startup success in a later parent is a probe result, not an arming floor.
     * A preceding exact retained parent can still win if its cut is unread.
     * This never starts I/O or permits retrying a displaced cut.
     */
    internal fun earliestRetainedSplice(next: HevcArchiveVodSession, positionMs: Long, speed: Float,
                                        retainedSlots: Set<Int>): ArchiveVideoSplice.Spec<HevcArchiveVodSession>? {
        val read = rendererReadUs
        if (!adaptiveVideoEligible || read < 0 || positionMs < 0 ||
            !ArchiveCameraChange.indexedCutsAllowed(speed)) return null
        val positionUs = ArchiveTimelineSearch.msToUs(positionMs)
        val queue = currentQueue()
        // Use the renderer's actual pending parents rather than treating the
        // preparation probe's group as the set of eligible proof leases.
        // Resolve only those queue timestamps to parent indices in the MPD.
        val candidates = java.util.TreeSet<Int>()
        val floorUs = maxOf(positionUs, read)
        for (cutUs in queue.parents) if (cutUs > floorUs) candidates.add(segmentAt(cutUs))
        for (cutUs in queue.cuts) if (cutUs > floorUs) candidates.add(segmentAt(cutUs))
        for (number in candidates) {
            val ready = retainedSpliceInGroup(next, number, positionMs, speed, retainedSlots) ?: continue
            if (ready.progressiveEpoch != null && number - 1 in candidates &&
                committedSeek.get() == null && samePeriodAsPrevious(number) &&
                groups[number - 1].let { it.startUs + it.durationUs == ready.startUs }) {
                retainedSpliceInGroup(next, number - 1, positionMs, speed, retainedSlots,
                    residentBeforeProgressive = ready)?.let { return it }
            }
            return ready
        }
        return null
    }

    private fun pinResidentPredecessor(number: Int, startUs: Long, endUs: Long,
                                       successor: ArchiveVideoSplice.Spec<HevcArchiveVodSession>): Boolean = synchronized(cacheLock) {
        if (closed || baseReleased.get() || owners.get() != 1 || committedSeek.get() != null ||
            successor.source !== this || successor.progressiveEpoch != productionEpoch ||
            successor.group != number + 1 || !usesProgressiveParentResource(successor.group) ||
            endUs != successor.startUs || !samePeriodAsPrevious(successor.group)) return@synchronized false
        val group = groups.getOrNull(number) ?: return@synchronized false
        val index = gopIndex[number] ?: return@synchronized false
        val storage = index.first.get() ?: return@synchronized false
        if (group.partIndex != null || group.startUs != startUs || group.startUs + group.durationUs != endUs ||
            index.second.isEmpty() || index.second.first().startUs != startUs || index.second.last().endUs != endUs)
            return@synchronized false
        preparedHandoff.retainIfVacant(number, productionEpoch, storage) {
            try { cache.readLease(number) } catch (_: ArchiveVodMediaException) { null }
        }
    }

    private fun retainedSpliceInGroup(next: HevcArchiveVodSession, number: Int, positionMs: Long,
                                      speed: Float, retained: Set<Int>,
                                      residentBeforeProgressive: ArchiveVideoSplice.Spec<HevcArchiveVodSession>? = null,
    ): ArchiveVideoSplice.Spec<HevcArchiveVodSession>? {
        val group = groups.getOrNull(number) ?: return null
        val endUs = group.startUs + group.durationUs
        val queue = currentQueue()
        val readUs = rendererReadUs
        if (next.usesProgressiveParentResource(number)) return progressiveParentCut(next, number,
            ArchiveTimelineSearch.msToUs(positionMs), speed, readUs, queue.parents, retained)
        if (residentBeforeProgressive == null && !next.holdsIndexedParent(number, group.startUs, endUs)) return null
        val pieces = next.pieces(number)
        val plan = ArchiveCameraChange.retainedPlan(ArchiveTimelineSearch.msToUs(positionMs), speed,
            readUs, group.startUs, endUs, queue.parents, queue.cuts) { pts ->
            pieces.any { it.startUs == pts }
        } ?: return null
        if (residentBeforeProgressive != null &&
            !next.pinResidentPredecessor(number, group.startUs, endUs, residentBeforeProgressive)) return null
        for (cut in listOfNotNull(plan.normal, plan.following)) {
            val current = currentQueue()
            val read = rendererReadUs
            val queued = if (cut.internal) current.cuts else current.parents
            if (read < 0 || cut.positionUs !in queued || !ArchiveCameraChange.unread(cut.positionUs, read)) continue
            val pinned = if (cut.internal) next.holdsIndexedCut(number, cut.positionUs, endUs)
                else next.holdsIndexedParent(number, group.startUs, endUs)
            if (!pinned) continue
            if (app.grandvisor.DiagnosticLogs.recording) {
                val prior = pieces.singleOrNull { it.endUs == cut.positionUs }?.startUs
                android.util.Log.i("GrandVisorSingleDecoder", "A7_CUT_PLAN group=$number readUs=$read " +
                    "normalUs=${plan.normal.positionUs} followingUs=${plan.following?.positionUs} " +
                    "selectedUs=${cut.positionUs} previousInParentUs=$prior")
            }
            return ArchiveVideoSplice.Spec(next, number, cut.positionUs, endUs, retained,
                adaptive = true, internalCut = cut.internal, pinnedIdr = cut.internal && cut.shortLead,
                pinnedParent = !cut.internal && cut.shortLead)
        }
        return null
    }

    // Forecasts only control preparation. The retained splice independently
    // verifies the same cut against the built media and current renderer.
    internal fun hasUpcomingPickerCut(number: Int, positionMs: Long, speed: Float): Boolean {
        if (!adaptiveVideoEligible) return unopenedVideoGroup(positionMs, speed) == number
        val group = groups.getOrNull(number) ?: return false
        val queue = currentQueue()
        val fence = ArchiveCameraChange.switchFenceUs(ArchiveTimelineSearch.msToUs(positionMs),
            speed, rendererReadUs)
        return queue.parents.any { it == group.startUs && it > fence } ||
            queue.cuts.any { it > fence && it > group.startUs && it - group.startUs < group.durationUs } ||
            unopenedVideoGroup(positionMs, speed) == number
    }

    internal fun preparedPickerSplice(next: HevcArchiveVodSession, number: Int, positionMs: Long,
                                      speed: Float, replacementIndex: Int? = null): ArchiveVideoSplice.Spec<HevcArchiveVodSession>? {
        val incumbent = localVideoSplice.active() ?: this
        val labels = incumbent.sourceLabels
        if (positionMs < 0 || speed != 1f || !pickerPreparationEligible || !next.pickerPreparationEligible ||
            incumbent !== this && (!adaptiveVideoEligible || !incumbent.adaptiveVideoEligible) ||
            labels.isEmpty()) return null
        if (replacementIndex == null) {
            if (next.sourceLabels.size <= labels.size) return null
        } else if (replacementIndex !in 1..labels.lastIndex || next.sourceLabels.size != labels.size) return null
        if (labels.indices.any { index ->
                if (index == replacementIndex) next.sourceLabels[index] in labels
                else next.sourceLabels[index] != labels[index]
            } ||
            next.reservedAtlasSlots != reservedAtlasSlots ||
            next.preparedMovingCameraGroup != number) return null
        val retained = labels.indices.filterTo(mutableSetOf()) { it != replacementIndex }
        val group = groups.getOrNull(number) ?: return null
        if (!adaptiveVideoEligible) {
            if (unopenedVideoGroup(positionMs, speed) != number || !spliceCompatible(next, sourceLabels.first()) ||
                !next.hasRetainedHandoffAt((group.startUs + 999L) / 1_000L)) return null
            return ArchiveVideoSplice.Spec(next, number, group.startUs, group.startUs + group.durationUs, retained)
        }
        return retainedSpliceInGroup(next, number, positionMs, speed, retained)
    }

    internal fun retainPreparedPickerGroup(number: Int, positionMs: Long): Boolean {
        if (!pickerPreparationEligible || positionMs < 0 || segmentAt(ArchiveTimelineSearch.msToUs(positionMs)) != number ||
            !tryRetainCachedHandoffAt(positionMs)) return false
        preparedMovingCameraGroup = number
        return true
    }

    /** Keep only the exact indexed parent for an unclaimed retry. A
     * completed progressive reader can yield its role to the indexed cache,
     * provided Media3 has never taken ownership of that reader. */
    private fun retainIndexedRetry(group: Int, cutUs: Long, endUs: Long): Boolean {
        var retiredReader: ProgressiveCmafLocalRead? = null
        val retained = synchronized(cacheLock) {
            if (closed || baseReleased.get() || owners.get() != 1 || committedSeek.get() != null)
                return@synchronized false
            val epoch = productionEpoch
            val resource = progressiveResource.get()?.takeIf { it.number == group && it.epoch == epoch }
            val reader = if (resource == null) null else coldPrepared.get()?.takeIf {
                it.readIdentity === resource.readIdentity && localProgressive.get() === it &&
                    it.preparedTransfer() == ProgressiveCmafLocalRead.PreparedTransfer.VALIDATED_PARENT
            } ?: return@synchronized false
            val index = gopIndex[group] ?: return@synchronized false
            if (index.second.none { it.startUs == cutUs } || index.second.last().endUs != endUs)
                return@synchronized false
            if (!holdsIndexedCut(group, cutUs, endUs)) {
                val lease = try { cache.readLease(group) } catch (_: ArchiveVodMediaException) { null }
                    ?: return@synchronized false
                if (verifiedParentEndUs(group, lease) != endUs) {
                    lease.close()
                    return@synchronized false
                }
                preparedHandoff.install(group, epoch, lease)
            }
            if (!holdsIndexedCut(group, cutUs, endUs)) return@synchronized false
            if (reader != null) {
                if (!coldPrepared.compareAndSet(reader, null)) return@synchronized false
                progressiveResource.compareAndSet(resource, null)
                retiredReader = reader
            }
            true
        }
        retiredReader?.let { reader ->
            retireFrameProof(reader.number, reader.epoch)
            closeLocalProgressive(reader)
        }
        return retained
    }

    /** After an unclaimed switch, select a later unread IDR from the same
     * verified parent. No network read and no inference from cadence. */
    internal fun retryQueuedCut(
        missed: ArchiveVideoSplice.Spec<HevcArchiveVodSession>, positionMs: Long, speed: Float,
    ): ArchiveVideoSplice.Spec<HevcArchiveVodSession>? {
        if (!adaptiveVideoEligible || !missed.adaptive || !ArchiveCameraChange.indexedCutsAllowed(speed) ||
            positionMs < 0 || !missed.source.adaptiveVideoEligible) return null
        val readUs = rendererReadUs
        val positionUs = ArchiveTimelineSearch.msToUs(positionMs)
        val reservation = localVideoSplice.reservedThroughUs
        val standardFence = maxOf(reservation, ArchiveCameraChange.switchFenceUs(positionUs, speed, readUs))
        if (standardFence < missed.startUs) return null
        val group = groups.getOrNull(missed.group) ?: return null
        if (group.startUs + group.durationUs != missed.endUs || missed.startUs < group.startUs) return null
        val starts = missed.source.pieces(missed.group)
        val queued = queuedCutsUs
        val minimum = maxOf(missed.startUs, reservation)
        val pinned = readUs >= 0 && speed == 1f &&
            missed.source.holdsIndexedParent(missed.group, group.startUs, missed.endUs)
        val near = if (pinned) ArchiveCameraChange.indexedCut(queued, starts, positionUs,
            minimum, missed.endUs, speed, true, readUs) else null

        fun eligible(cut: Long) = cut > localVideoSplice.reservedThroughUs &&
            ArchiveCameraChange.unread(cut, rendererReadUs) && cut in queuedCutsUs

        fun retry(cut: Long, shortLead: Boolean): ArchiveVideoSplice.Spec<HevcArchiveVodSession>? {
            if (!eligible(cut) || !missed.source.retainIndexedRetry(missed.group, cut, missed.endUs) ||
                !eligible(cut) || shortLead && rendererReadUs < 0) return null
            // The previous reader ticket and progressive resource apply only
            // to the missed cut. The normal arm path binds this exact IDR.
            return missed.copy(startUs = cut, internalCut = true, pinnedIdr = shortLead,
                pinnedParent = false, progressiveEpoch = null, lateProgressive = false, entryTransfer = null)
        }

        if (near != null) retry(near, near - positionUs <= ArchiveCameraChange.queueLeadUs(speed))?.let { return it }
        val cut = ArchiveCameraChange.indexedCut(queued, starts,
            positionUs, standardFence, missed.endUs, speed, false) ?: return null
        return retry(cut, false)
    }

    /** A long prerequisite or a sidecar refresh can leave the handoff in
     * the parent *after* the startup proof. A local hit is worth indexing
     * before jumping another full parent. Never use this hint for arming. */
    internal suspend fun firstLocalCut(
        next: HevcArchiveVodSession, positionMs: () -> Long, retainedSlots: Set<Int>,
        speed: Float, minimumGroup: Int, bufferedMs: () -> Long, allowForwardRead: Boolean = false,
        predecessorOnly: Boolean = false,
    ): ArchiveVideoSplice.Spec<HevcArchiveVodSession>? {
        if (!adaptiveVideoEligible || !next.adaptiveVideoEligible ||
            !ArchiveCameraChange.indexedCutsAllowed(speed)) return null
        val queue = currentQueue()
        if (queue.cuts.isEmpty() && queue.parents.isEmpty()) return null
        fun hint(evidence: QueueEvidence, at: Long = positionMs()) =
            nextSplice(next, at, retainedSlots, speed, minimumGroup,
                startupCuts = evidence.cuts, startupParents = evidence.parents)
        val position = positionMs()
        if (CameraCoordinator.permitted(next.actionTrace,Candidate.REUSE) &&
            committedSeek.get()==null && next.committedSeek.get()==null && !closed && !next.closed) {
            // Prefer an already composed and indexed parent to another
            // cache lookup. Never assume that a cached fragment is pinned.
            retainedSpliceInGroup(next,minimumGroup,position,speed,retainedSlots)?.let { existing ->
                if (existing.startUs>localVideoSplice.reservedThroughUs &&
                    ArchiveCameraChange.canArmAt(existing,positionMs(),speed) &&
                    rendererReadUs.let { it>=0 && ArchiveCameraChange.unread(existing.startUs,it) }) return existing
            }
        }
        val earlierParent = groups.getOrNull(minimumGroup)?.takeIf { group ->
            group.partIndex == null && group.startUs in queue.parents &&
                next.preparedMovingCameraGroup == minimumGroup + 1 &&
                ArchiveCameraChange.earlierLocalProofAllowed(group.startUs, position, rendererReadUs, speed,
                    bufferedMs(), next.sourceInputs.size)
        }?.let { group -> ArchiveVideoSplice.Spec(next, minimumGroup, group.startUs,
            group.startUs + group.durationUs, retainedSlots, adaptive = true) }
        val first = earlierParent ?: hint(queue, position) ?: return null
        val group = first.group
        if (predecessorOnly && group != minimumGroup) return null
        if (next.failedCameraProbe == group) return null
        val epoch = next.productionEpoch
        if (!first.internalCut) {
            // The cold forecast skipped this parent. One resident-only probe
            // can reclaim its first IDR even on a queue with no internal cuts.
            val incumbentEpoch = productionEpoch
            if (group != minimumGroup || groups[group].partIndex != null ||
                next.groups[group].partIndex != null) return null
            fun allowed(at:Long, parents:List<Long>) =
                !closed && !next.closed && productionEpoch == incumbentEpoch && next.productionEpoch == epoch &&
                    committedSeek.get() == null && next.committedSeek.get() == null &&
                    next.preparedMovingCameraGroup == group + 1 && first.startUs in parents &&
                    ArchiveCameraChange.earlierLocalProofAllowed(first.startUs,at,rendererReadUs,speed,
                        bufferedMs(),next.sourceInputs.size)
            if (!allowed(position,queue.parents) ||
                !kotlinx.coroutines.withContext(Dispatchers.IO) { next.localCameraInputs(group) }) return null
            return first.takeIf { allowed(positionMs(),queuedParentsUs) }
        }
        val earlier = group < (next.preparedMovingCameraGroup ?: 0)
        fun safe(startUs:Long) = !earlier || (committedSeek.get()==null && next.committedSeek.get()==null &&
            ArchiveCameraChange.earlierLocalProofAllowed(startUs,positionMs(),rendererReadUs,speed,bufferedMs(),
                next.sourceInputs.size))
        // A near IDR may lack proof time while another in this same parent
        // remains usable. Re-read the queue after the asynchronous local check.
        fun eligible(): ArchiveVideoSplice.Spec<HevcArchiveVodSession>? {
            val observed = currentQueue()
            val evidence = if (earlier) QueueEvidence(observed.parents, observed.cuts.filter(::safe)) else observed
            return hint(evidence)?.takeIf { it.internalCut && it.group == group && safe(it.startUs) }
        }
        if (!safe(first.startUs) && eligible()==null) return null
        // A preceding parent gets only a resident proof. Never wait for a shared
        // flight, interrupt the prepared successor, or reopen a failed read.
        val resident = !earlier && next.ahead.ready(group,epoch) ||
            kotlinx.coroutines.withContext(Dispatchers.IO) { next.localCameraInputs(group) }
        if (closed || next.closed || next.productionEpoch != epoch) return null
        val candidate = eligible() ?: return null
        if (resident) return candidate
        // The original probe may have aged out during metadata validation.
        // Read the current parent if there is still an unread internal IDR
        // with enough measured runway. Never re-open a skipped predecessor.
        val probe = next.preparedMovingCameraGroup ?: return null
        if (!allowForwardRead || group <= probe || next.failedCameraProbe == group ||
            committedSeek.get() != null || next.committedSeek.get() != null ||
            next.pieces(group).isNotEmpty() || !ArchiveCameraChange.forwardReadFits(
                candidate,unreadCuts(),rendererReadUs,positionMs(),bufferedMs(),recentCameraReadMs(),speed)) return null
        android.util.Log.i("GrandVisorSingleDecoder","CAMERA_FORWARD_PROBE group=$group firstUs=${candidate.startUs}")
        return candidate
    }

    internal fun nextSplice(
        next: HevcArchiveVodSession, positionMs: Long, retainedSlots: Set<Int>, speed: Float = 1f,
        minimumGroup: Int = 0, startupCuts: List<Long>? = null,
        readUs: Long = rendererReadUs, startupParents:List<Long> = emptyList(),
        reservedThroughUs: Long = localVideoSplice.reservedThroughUs,
    ): ArchiveVideoSplice.Spec<HevcArchiveVodSession>? {
        if (adaptiveVideoEligible && ArchiveCameraChange.indexedCutsAllowed(speed)) {
            val positionUs=ArchiveTimelineSearch.msToUs(positionMs)
            val current = segmentAt(maxOf(reservedThroughUs,
                ArchiveCameraChange.switchFenceUs(positionUs, speed, readUs)))
            val queue = if (startupCuts == null) currentQueue() else null
            val parents = queue?.parents ?: startupParents
            val options = queue?.cuts ?: startupCuts.orEmpty()
            // The normal fence can fall in the following parent. Check the
            // trailing IDRs of a pinned predecessor before advancing to it.
            val margin = ArchiveCameraChange.indexedLeadUs(speed, true)
            val firstCandidate = if (readUs >= 0 && speed == 1f)
                segmentAt(maxOf(readUs, positionUs.coerceAtMost(Long.MAX_VALUE - margin) + margin)) else current
            for (number in maxOf(0, minimumGroup, firstCandidate)..current) {
                val group = groups.getOrNull(number) ?: continue
                val end = group.startUs + group.durationUs
                if (next.usesProgressiveParentResource(number)) {
                    progressiveParentCut(next, number, positionUs, speed, readUs, parents, retainedSlots)?.let { return it }
                    continue
                }
                // segmentAt(fence)+1 skips the current parent even when its
                // exact lease is already prepared. Only the installed graph
                // supplies the actual renderer watermark and queue.
                // The post-load startup check can cross the 350 ms
                // fence while pinning a valid parent. Only the incumbent
                // supplies the observed parents, even for a startup probe.
                val pinnedParent = next.holdsIndexedParent(number, group.startUs, end)
                if (pinnedParent) {
                    val proved = ArchiveCameraChange.retainedCut(positionUs, speed, readUs,
                        group.startUs, end, parents, options, next.pieces(number))
                    if (proved != null && (!proved.internal ||
                            next.holdsIndexedCut(number, proved.positionUs, end))) {
                        return ArchiveVideoSplice.Spec(next, number, proved.positionUs, end, retainedSlots,
                            adaptive = true, internalCut = proved.internal,
                            pinnedIdr = proved.internal && proved.shortLead,
                            pinnedParent = !proved.internal && proved.shortLead)
                    }
                }
                // During startup the incumbent is only a hint. At handoff the
                // replacement must independently prove the exact same IDR.
                // In the post-load startup check the candidate already owns
                // the exact lease but the read watermark belongs to the old
                // graph. Use the sampled watermark, never this new session's.
                val pinned = readUs >= 0 && options.isNotEmpty() && speed==1f &&
                    next.holdsIndexedParent(number,group.startUs,end)
                if (number < current && !pinned) continue
                val verified = if (startupCuts==null || pinned) next.pieces(number) else null
                val cut = ArchiveCameraChange.indexedCut(options,verified,positionUs,group.startUs,end,speed,pinned,readUs)
                if (cut != null) {
                    val short = pinned && cut-positionUs <= ArchiveCameraChange.queueLeadUs(speed)
                    if (!short || next.holdsIndexedCut(number, cut, end)) {
                        return ArchiveVideoSplice.Spec(next,number,cut,end,retainedSlots,
                            adaptive=true,internalCut=true,pinnedIdr=short)
                    }
                    // Pin churn can invalidate a shortened cut while a normal
                    // later IDR in the same verified index is still usable.
                    val later = ArchiveCameraChange.indexedCut(options, verified, positionUs,
                        group.startUs, end, speed, pinned = false, readUs = readUs)
                    if (later != null) return ArchiveVideoSplice.Spec(next,number,later,end,retainedSlots,
                        adaptive=true,internalCut=true)
                }
            }
        }
        val first = unopenedVideoGroup(positionMs, speed, readUs, reservedThroughUs) ?: return null
        if (!adaptiveVideoEligible && first < minimumGroup) return null
        val number = maxOf(first, minimumGroup)
        val group = groups.getOrNull(number) ?: return null
        if (next.usesProgressiveParentResource(number)) {
            return progressiveParentCut(next, number, ArchiveTimelineSearch.msToUs(positionMs), speed, readUs,
                if (startupCuts == null) currentQueue().parents else startupParents, retainedSlots)
        }
        return ArchiveVideoSplice.Spec(next, number, group.startUs, group.startUs + group.durationUs, retainedSlots, adaptiveVideoEligible)
    }

    internal fun closeAfterReplacingGraph(retained: HevcArchiveVodSession?) {
        val steps = ArchiveRetirementSteps()
        localVideoSplice.closeExcept(retained).forEach { source -> steps.run { source.close() } }
        steps.run { close() }
        steps.finish()
    }

    fun dataSourceFactory(): DataSource.Factory = DataSource.Factory { ResourceDataSource(this) }
    internal fun videoChunkDataSource(graph: HevcArchiveVodSession): DataSource.Factory =
        DataSource.Factory { ResourceDataSource(this, graph) }

    internal fun preparedProgrammeDataSourceFactory(fallback: DataSource.Factory): DataSource.Factory =
        preparedProgrammePlaylists?.factory(fallback) ?: fallback

    internal fun preparedProgrammePlaylist(uri: Uri): ByteArray? =
        preparedProgrammePlaylists?.lookup(DataSpec(uri))?.bytes

    fun segmentAt(positionUs: Long): Int = ArchiveTimelineSearch.floorIndex(groups.size, positionUs) { groups[it].startUs }

    internal fun hasPreparedSeek(positionMs:Long):Boolean=synchronized(cacheLock){
        !closed&&positionMs>=0L&&cache.contains(segmentAt(ArchiveTimelineSearch.msToUs(positionMs)))
    }

    /** A scrub preview is not a committed seek. Cancel/promote speculative
     * work early but keep the current loader generation valid until commit. */
    fun hintSeek(positionMs: Long) {
        val target = segmentAt(ArchiveTimelineSearch.msToUs(positionMs))
        preemptUnrelatedWarmup(target, seek = true)
    }

    /** Fence publication exactly once at the committed Media3 seek. */
    fun prioritizeSeek(positionMs: Long) {
        val started = System.nanoTime()
        val target = segmentAt(ArchiveTimelineSearch.msToUs(positionMs))
        invalidateCameraQueue()
        // Capture direction before resetting the clock. A seek promoted on
        // the prefetch pool is demand and must count against the old cursor.
        val targetUs=ArchiveTimelineSearch.msToUs(positionMs)
        val rewindFromUs=finiteReuse?.previousPlaybackPositionUs()?.takeIf { it>targetUs }
        val group=groups[target]
        val successor=if (sourceInputs.size==1 && adaptiveVideoEligible && nativeBudgetContext!=null)
            ArchiveBufferPolicy.seekSuccessor(target,groups.lastIndex,targetUs,group.startUs,group.durationUs,
                nativeDemand?.speed ?: 1f,rewindFromUs!=null)
        else null
        nativeDemand = null // never use the pre-seek clock for the new target
        finiteReuse?.playbackPosition(targetUs)
        activeShadow = null
        preparedMovingCameraGroup = null
        bufferProduction.reset()
        synchronized(cacheLock) {
            armedCameraEntry = null
            if (!closed) {
                preparedHandoff.clear()
                recoveryPredecessor.clear()
                cache.invalidateLocalDelivery()
                localDeliveryEpoch++
                val localOwner = owners.get() == 1 && !baseReleased.get()
                if (localOwner) cache.reserveRewindPair(target)
                committedSeek.set(SeekTarget(productionEpoch+1,target,rewindFromUs,cache.identityAt(target),
                    successor?.takeIf { localOwner && !cache.contains(it) }))
                productionEpoch++
                nativeClear.invalidateForSeek()
            }
        }
        clearFrameProofs()
        coldPrepared.getAndSet(null)?.let(::closeLocalProgressive)
        localProgressive.get()?.let(::closeLocalProgressive)
        localProgressiveRetries.clear()
        localProgressivePoison=null
        preemptUnrelatedWarmup(target, seek = true)
        // Preview seeks never enter this path. Start at most one urgent
        // neighbour on the existing worker after fencing the old epoch.
        primeCommittedSeek(positionMs)
        android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_SEEK_COMMIT epoch=$productionEpoch targetMs=$positionMs segment=$target indexAndFenceMs=${(System.nanoTime() - started) / 1_000_000L}")
    }

    internal fun primeCommittedSeek(positionMs:Long) {
        if (closed || positionMs < 0 || !adaptiveVideoEligible || nativeBudgetContext == null) return
        val target = segmentAt(ArchiveTimelineSearch.msToUs(positionMs))
        val epoch=productionEpoch
        val seek=committedSeek.get()?.takeIf { it.epoch==epoch && it.number==target }
        val cached=hasPreparedSeek(positionMs)
        if (seek?.successor!=null) {
            // One warmer only. On a miss leave the target to Media3's
            // foreground lane, then launch its successor once the first
            // source request has been submitted. Never queue both serially.
            if (cached) warmSeekSuccessor(seek)
        } else if (!cached && target in groups.indices)
            scheduleFollowingWarmup(target, epoch, seekTarget = true)
    }

    private fun warmSeekSuccessor(seek:SeekTarget) {
        val next=seek.successor ?: return
        if (committedSeek.get()!==seek || productionEpoch!=seek.epoch || closed ||
            owners.get()!=1 || baseReleased.get() || cache.contains(next)) return
        scheduleFollowingWarmup(next,seek.epoch,seekTarget=true,seekParent=seek.number)
    }

    // Cast/HTTP callers keep their existing independent mutable payload contract.
    fun segment(number: Int): ByteArray =
        requestSegment(number, { delivery.obtain(number, copyForCaller = true)!! }, { it.fill(0) })

    internal fun segmentLease(number: Int): ArchiveFragmentLease =
        requestSegment(number, { delivery.obtainLease(number) }, { it.close() })

    // Only the local Media3 loader is seek-fenced. Independent Cast HTTP readers
    // keep their immutable segment contract even if the local clock changes.
    private fun localSegmentLease(number: Int, epoch: Long,
                                  dispatch: app.grandvisor.CameraDecision.Transfer? = null): ArchiveFragmentLease {
        // The preflight has already admitted this exact immutable resource.
        // Queue optional warmup only after transfer; all memory sampling and
        // speculative admission happen on the background worker.
        val transferStarted = System.nanoTime()
        if (sourceInputs.size > 1) checkTimelineGroup(number, timelineAnchor, "HANDOFF")
        val prepared = synchronized(cacheLock) {
            checkOpen()
            if (productionEpoch != epoch) throw ArchiveWarmupCancelledException()
            preparedHandoff.take(number, epoch)
        }
        if (prepared != null) {
            try {
                if (closed || productionEpoch != epoch) throw ArchiveWarmupCancelledException()
                startupStage("PREPARED_FRAGMENT_TRANSFER")
                android.util.Log.i("GrandVisorSingleDecoder",
                    "ARCHIVE_VOD_REQUEST number=$number cached=true waitMs=${(System.nanoTime()-transferStarted)/1_000_000L} epoch=$epoch preparedFastPath=true")
                scheduleFollowingWarmup(number, epoch, trimOnWorker = true)
                return prepared
            } catch (failure: Throwable) {
                prepared.close()
                throw failure
            }
        }
        return requestSegment(number, { delivery.obtainLease(number, loaderOwnsRetry = true, entry = dispatch) { !closed && productionEpoch == epoch } },
            { it.close() }, epoch)
    }

    private fun openLocalProgressive(number:Int,epoch:Long,position:Long,length:Long,
        preflight:Boolean=false, dispatch: app.grandvisor.CameraDecision.Transfer? = null):ProgressiveCmafLocalRead{
        require(number in groups.indices)
        if (sourceInputs.size > 1) checkTimelineGroup(number, timelineAnchor, "PROGRESSIVE")
        if(!preflight){
            val candidate=coldPrepared.getAndSet(null)
            if(candidate!=null){
                if(candidate.number==number && candidate.epoch==epoch &&
                    position==0L && length==C.LENGTH_UNSET.toLong()){
                    val transfer = candidate.preparedTransfer()
                    if (transfer != null) {
                        startupStage(when (transfer) {
                            ProgressiveCmafLocalRead.PreparedTransfer.QUEUED_NATIVE_UNIT -> "COLD_QUEUED_NATIVE_UNIT_TRANSFER"
                            ProgressiveCmafLocalRead.PreparedTransfer.VALIDATED_PARENT -> "COLD_VALIDATED_PARENT_TRANSFER"
                        })
                        return candidate
                    }
                }
                retireFrameProof(candidate.number,candidate.epoch)
                closeLocalProgressive(candidate)
            }
        }
        if(localProgressivePoison==(number to epoch))
            throw ArchiveVodMediaException("Progressive generation requires fresh preparation",false)
        val diagnosticRun=activeDiagnosticTrial()?.let{app.grandvisor.PlanSProgressiveDiagnostics.forTrial(it.id)}
        val faultScope=app.grandvisor.PlanSProgressiveFault.Scope(atlasDiagnosticSession,number,epoch)
        val evidence=if(preflight || diagnosticRun!=null || app.grandvisor.DiagnosticLogs.recording)
            ProgressiveGroupFrameEvidence(
                codec={readAt,receivedAt,renderAt,beforeParent->
                    if(productionEpoch==epoch && !closed){
                        diagnosticRun?.render(beforeParent)
                        if(app.grandvisor.DiagnosticLogs.recording)android.util.Log.i("PitwallPlanS",
                            "S37_PROGRESSIVE_FIRST_RENDER atlasSession=$atlasDiagnosticSession segment=$number epoch=$epoch " +
                            "earlyReadElapsedMs=$readAt parentReceivedElapsedMs=$receivedAt firstRenderElapsedMs=$renderAt " +
                            "renderBeforeParent=$beforeParent parentValidated=true scope=MEDIA3_RENDER_CALLBACK_NOT_PHYSICAL_SCANOUT")
                    }
                },
                egl={readAt,receivedAt,observedAt,beforeParent->
                    if(productionEpoch==epoch && !closed){
                        diagnosticRun?.eglObserved(beforeParent)
                        if(app.grandvisor.DiagnosticLogs.recording)android.util.Log.i("PitwallPlanS",
                            "S37_PROGRESSIVE_EGL_OBSERVED atlasSession=$atlasDiagnosticSession segment=$number epoch=$epoch " +
                            "earlyReadElapsedMs=$readAt parentReceivedElapsedMs=$receivedAt eglObservedElapsedMs=$observedAt " +
                            "observedBeforeParent=$beforeParent parentValidated=true scope=EXACT_EGL_TIMESTAMP_NOT_PHYSICAL_SCANOUT")
                    }
                }) else null
        val read=ProgressiveCmafLocalRead(number,epoch,position,length,
            { !closed && productionEpoch==epoch && !baseReleased.get() },
            { if(productionEpoch==epoch)localProgressivePoison=number to epoch },
            {
                evidence?.read(android.os.SystemClock.elapsedRealtime())
                diagnosticRun?.read(faultScope)
                if(app.grandvisor.DiagnosticLogs.recording)android.util.Log.i("PitwallPlanS",
                    "S37_LOCAL_MEDIA3_EARLY_READ atlasSession=$atlasDiagnosticSession segment=$number epoch=$epoch scope=DATASOURCE_BYTES_BEFORE_LOCAL_PARENT_VALIDATION_NOT_SCANOUT")
            },
            retryProofs=localProgressiveRetries.take(number,epoch),
            saveRetry={proofs->
                !closed && productionEpoch==epoch && localProgressiveRetries.store(number,epoch,proofs)
            })
        if (preflight || dispatch != null)
            actionTrace?.let { read.bindDelivery(it.id, atlasDiagnosticSession) }
        try {
            synchronized(cacheLock) {
                checkOpen()
                if (baseReleased.get() || productionEpoch != epoch) throw ArchiveWarmupCancelledException()
                if(!localProgressive.compareAndSet(null,read)){
                    throw IOException("Another local progressive load is active")
                }
                if(preflight)check(coldPrepared.compareAndSet(null,read))
                if (preflight && dispatch != null)
                    preparingPrefix.set(PrefixSupply(dispatch, read.readIdentity, sourceInputs.size))
                evidence?.let { rememberFrameProof(LocalFrameProof(epoch,number,System.nanoTime(),it)) }
                localProgressiveWorker.purge()
                read.attach(localProgressiveWorker.submit{
                    var parent:ArchiveFragmentLease?=null
                    try{
                        val acquired=localSegmentLease(number,epoch,dispatch)
                        parent=acquired
                        val prefix=ByteArray(4)
                        acquired.readInto(prefix,0,0,4)
                        val moof=java.nio.ByteBuffer.wrap(prefix).int
                        require(moof in 108..(92+16*4096) && moof<=acquired.size-8)
                        val header=ByteArray(moof+8)
                        acquired.readInto(header,0,0,header.size)
                        val init=initialization()
                        val descriptor=try{
                            requireNotNull(NativeProgressiveDownload.splitParentHeaders(init,header,acquired.size,number+1))
                        }finally{init.fill(0);header.fill(0)}
                        val view=try{
                            ProgressiveCmafView(acquired.size,descriptor,acquired::readInto,acquired::close)
                        }finally{descriptor.fill(0)}
                        parent=null
                        if(read.finish(view)){
                            evidence?.validated()
                            if(read.recovering)diagnosticRun?.fault?.noteRetryVerified(faultScope)
                        }
                    }catch(failure:Exception){read.fail(failure)}
                    catch(failure:LinkageError){read.fail(failure)}
                    finally{parent?.close()}
                })
            }
            return read
        } catch (failure: Throwable) {
            closeLocalProgressive(read)
            throw failure
        }
    }
    private fun closeLocalProgressive(read:ProgressiveCmafLocalRead){
        try{read.close()}finally{
            coldPrepared.compareAndSet(read,null)
            localProgressive.compareAndSet(read,null)
            localProgressiveWorker.purge()
        }
    }

    private fun <T> requestSegment(number: Int, acquire: () -> T, discard: (T) -> Unit,
                                   localEpoch: Long? = null): T {
        require(number in groups.indices) { "Archive segment is outside the finite timeline" }
        if (localEpoch != null && localEpoch != productionEpoch) throw ArchiveWarmupCancelledException()
        if (sourceInputs.size > 1) checkTimelineGroup(number, timelineAnchor, "DELIVERY")
        preemptUnrelatedWarmup(number)
        val requestEpoch = productionEpoch
        val started = System.nanoTime()
        val wasCached = synchronized(cacheLock) { cache.contains(number) }
        val resource = acquire()
        try {
        if (localEpoch != null && localEpoch != productionEpoch) throw ArchiveWarmupCancelledException()
        val waitMs = (System.nanoTime() - started) / 1_000_000L
        // Record every foreground request. Only logging misses/slow hits biases the
        // sample and makes a real p95 impossible to calculate from exported logs.
        android.util.Log.i("GrandVisorSingleDecoder",
            "ARCHIVE_VOD_REQUEST number=$number cached=$wasCached waitMs=$waitMs epoch=$requestEpoch")
        if (wasCached && !MediaPressurePolicy.process.currentConstrained()) {
            // An already-owned fragment does not need a fresh allocation
            // admission. Keep Binder sampling and global trims off its
            // delivery path. One executing sample is sufficient process-wide.
            if (nativeBudgetContext != null) pressureWorker.execute {
                if (!closed && requestEpoch == productionEpoch) trimArchivePressure(number)
            }
        } else trimArchivePressure(number)
        scheduleFollowingWarmup(number, requestEpoch)
            if (localEpoch != null && localEpoch != productionEpoch) throw ArchiveWarmupCancelledException()
            return resource
        } catch (failure: Throwable) {
            discard(resource)
            throw failure
        }
    }

    private fun trimArchivePressure(number: Int) {
        val headroom = nativeBudgetContext?.let { context ->
            runCatching { NativeStitchingDeviceBudget.sample(context) }.getOrNull()
        }
        NativeStitchingDeviceBudget.observePressure(headroom)
        if (headroom != null && (headroom.lowMemory || headroom.available <= headroom.threshold)) {
            val freed = cache.trimBehind(number)
            if (freed > 0L) android.util.Log.i("GrandVisorSingleDecoder",
                "GC_ARCHIVE_PRESSURE_TRIM behindBytes=$freed foregroundUnchanged=true")
        }
    }

    /** Optional admission and memory sampling run on the existing background worker. */
    private fun scheduleFollowingWarmup(number: Int, requestEpoch: Long, trimOnWorker: Boolean = false,
                                        seekTarget: Boolean = false, seekParent:Int?=null) {
        synchronized(warmLock) {
            if (closed || requestEpoch != productionEpoch || (!seekTarget && number >= groups.lastIndex) || deferRead(seekTarget) ||
                !app.grandvisor.PlanRProduction.prefetch || warmTask?.isDone == false) return
            warmer.purge()
            try {
                warmTaskEpoch=requestEpoch
                warmTask = warmer.submit {
                    if (closed || requestEpoch != productionEpoch || Thread.currentThread().isInterrupted) return@submit
                    val headroom = nativeBudgetContext?.let { context ->
                        runCatching { NativeStitchingDeviceBudget.sample(context) }.getOrNull()
                    }
                    if (closed || requestEpoch != productionEpoch || Thread.currentThread().isInterrupted) return@submit
                    val constrained = NativeStitchingDeviceBudget.observePressure(headroom)
                    if (trimOnWorker && headroom != null && (headroom.lowMemory || headroom.available <= headroom.threshold)) {
                        val freed = cache.trimBehind(number)
                        if (freed > 0L) android.util.Log.i("GrandVisorSingleDecoder",
                            "GC_ARCHIVE_PRESSURE_TRIM behindBytes=$freed foregroundUnchanged=true")
                    }
                    val observed = nativeBudgetObservation.sizes()
                    val localLimit = ArchiveBufferPolicy.demandWarmLimit(1,warmLimit, nativeDemand,
                        android.os.SystemClock.elapsedRealtime(), owners.get() == 1 && !baseReleased.get(),
                        trace=archiveTrace,generation=requestEpoch,group=number)
                    val memoryWarmLimit = if (constrained || !app.grandvisor.PlanRProduction.prefetch) 0 else
                        ArchiveBufferPolicy.memoryWarmLimit(localLimit, headroom, observed.input, observed.output)
                    val budgetWarmLimit = ArchiveBufferPolicy.demandWarmLimit(2,memoryWarmLimit, nativeDemand,
                        android.os.SystemClock.elapsedRealtime(), owners.get() == 1 && !baseReleased.get(),
                        cache.memorySnapshot().unique, SpeculativeMemoryAdmission.charge(observed.input, observed.output),
                        trace=archiveTrace,generation=requestEpoch,group=number)
                    if (memoryWarmLimit > 0 && budgetWarmLimit == 0)
                        android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_OPTIONAL_PREFETCH_SUPPRESSED reason=QUALIFIED_COMPRESSED_FORECAST foregroundUnchanged=true")
                    val next = if (seekTarget) {
                        if (budgetWarmLimit == 0) return@submit
                        number..number
                    } else ArchiveBufferPolicy.warmFollowing(number, groups.lastIndex, budgetWarmLimit)
                    for (candidate in next) {
                        val currentLimit = ArchiveBufferPolicy.demandWarmLimit(1,warmLimit, nativeDemand,
                            android.os.SystemClock.elapsedRealtime(), owners.get() == 1 && !baseReleased.get(),
                            trace=archiveTrace,generation=requestEpoch,group=candidate)
                        if (closed || requestEpoch != productionEpoch || Thread.currentThread().isInterrupted || currentLimit == 0 || candidate - number > currentLimit) break
                        if (!app.grandvisor.PlanRProduction.prefetch || deferRead(seekTarget)) break
                        val currentMemory = nativeBudgetContext?.let { context ->
                            runCatching { NativeStitchingDeviceBudget.sample(context) }.getOrNull()
                        }
                        if (NativeStitchingDeviceBudget.observePressure(currentMemory)) break
                        val currentSizes = nativeBudgetObservation.sizes()
                        if (maxOf(1,candidate - number) > ArchiveBufferPolicy.memoryWarmLimit(warmLimit, currentMemory,
                            currentSizes.input, currentSizes.output)) break
                        if (!cache.canSpeculate(candidate, currentSizes.output)) break
                        // A parent already buffered well ahead is speculation
                        // even when it is the first one on this warm task.
                        // Never starve a seek, a promoted read, or a low reserve.
                        if (!seekTarget && finiteReuse!=null) {
                            val now=android.os.SystemClock.elapsedRealtime()
                            val demand=nativeDemand
                            val group=groups[candidate]
                            val admission=finiteReuse.warmAdmission(currentSizes.input,
                                group.startUs,group.durationUs,demand?.speed ?: 1f,
                                candidate-number>1 || ArchiveCameraChange.spareLookahead(demand,now))
                            if (admission!=FiniteArchiveMetadataReuse.WarmAdmission.ALLOW) {
                                if (admission==FiniteArchiveMetadataReuse.WarmAdmission.DISTANT_PRESSURE &&
                                    requestEpoch==productionEpoch && !closed && committedSeek.get()==null &&
                                    owners.get()==1 && !baseReleased.get() && adaptiveVideoEligible) {
                                    bufferProduction.noteDistantPressure(now)
                                    if (app.grandvisor.DiagnosticLogs.recording)
                                        android.util.Log.i("GrandVisorSingleDecoder",
                                            "CAMERA_DISTANT_PREFETCH_DEFER atlas=$atlasDiagnosticSession epoch=$requestEpoch " +
                                                "parent=$number candidate=$candidate forecastBytes=${currentSizes.input} " +
                                                "bufferMs=${demand?.bufferedMs ?: -1} stage=BEFORE_OPEN")
                                }
                                break
                            }
                        }
                        val estimate = SpeculativeMemoryAdmission.charge(currentSizes.input, currentSizes.output)
                        if (ArchiveBufferPolicy.demandWarmLimit(2,currentLimit, nativeDemand,
                                android.os.SystemClock.elapsedRealtime(), owners.get() == 1 && !baseReleased.get(),
                                cache.memorySnapshot().unique, estimate,
                                trace=archiveTrace,generation=requestEpoch,group=candidate) == 0) break
                        val reservation = if (currentMemory != null && estimate != null) {
                            SpeculativeMemoryAdmission.process.tryReserve(estimate,
                                SpeculativeMemoryAdmission.limit(currentMemory)) ?: break
                        } else null
                        try {
                            val receipt = app.grandvisor.OptionalGroupReceipt()
                            if (seekTarget) receipt.promote()
                            synchronized(warmLock) {
                                if (closed || requestEpoch != productionEpoch || Thread.currentThread().isInterrupted || deferRead(seekTarget))
                                    return@submit
                                warmActiveNumber = candidate
                                warmActiveTid = android.os.Process.myTid()
                                warmPromoted = null
                                warmReceipt = receipt
                            }
                            // Prefetch populates the bounded cache, not a DataSource reader.
                            // Do NOT allocate a second multi-MB ByteArray just to zero it.
                            try {
                                val evidence=if(seekParent!=null && app.grandvisor.DiagnosticLogs.recording)
                                    "CAMERA_SEEK_SUCCESSOR atlas=$atlasDiagnosticSession epoch=$requestEpoch " +
                                        "target=$seekParent segment=$candidate" else null
                                if (evidence!=null) android.util.Log.i("GrandVisorSingleDecoder","$evidence stage=START")
                                delivery.obtain(candidate, copyForCaller = false, owner = receipt) { !closed && requestEpoch == productionEpoch }
                                if (evidence!=null) android.util.Log.i("GrandVisorSingleDecoder","$evidence stage=READY")
                            } catch (failure: Exception) {
                                // The previous runCatching().isFailure silently hid production errors.
                                // Never include exception messages: URLs can carry F1 credentials.
                                val reason = ArchiveWarmupFailurePolicy.classify(
                                    failure, closed, Thread.currentThread().isInterrupted)
                                val entry = "ARCHIVE_VOD_PREFETCH_STOP segment=$candidate " +
                                    "reason=$reason exception=${failure.javaClass.simpleName}"
                                if (reason == ArchiveWarmupStopReason.CANCELLED)
                                    android.util.Log.i("GrandVisorSingleDecoder", entry)
                                else android.util.Log.w("GrandVisorSingleDecoder", entry)
                                if (failure is InterruptedException) Thread.currentThread().interrupt()
                                break
                            }
                        } finally {
                            reservation?.close()
                            synchronized(warmLock) {
                                warmActiveNumber = null
                                warmActiveTid = null
                                warmPromoted = null
                                warmReceipt = null
                                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                            }
                        }
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // Concurrent retirement may close the executor after the lease was taken.
            }
        }
    }

    private fun preemptUnrelatedWarmup(number: Int, seek: Boolean = false) {
        ahead.cancelUnless(number,productionEpoch)
        val cached = synchronized(cacheLock) {
            // A UI prefetch-priority hint can race normal session retirement.
            // Foreground DataSource requests still fail closed as before.
            if (seek && closed) return
            checkOpen(); cache.contains(number)
        }
        if(!seek && !cached)ahead.promoteExact(number,productionEpoch)
        synchronized(warmLock) {
            // A committed seek may target the same index as an obsolete
            // transfer. Single-flight keys include the production epoch.
            // Retire that transfer before admitting a new successor.
            val stale=warmTaskEpoch!=productionEpoch
            if (!stale && !cached && warmActiveNumber == number && warmTask?.isDone == false) {
                // Playback is joining this single-flight producer, not speculative work anymore.
                // Promote only this group; its finally block restores background priority.
                warmPromoted = number to productionEpoch
                warmReceipt?.promote()
                warmActiveTid?.let { tid ->
                    runCatching { android.os.Process.setThreadPriority(tid, android.os.Process.THREAD_PRIORITY_DEFAULT) }
                        .onFailure { android.util.Log.w("GrandVisorSingleDecoder", "ARCHIVE_VOD_PREFETCH_PROMOTION_UNAVAILABLE") }
                }
            }
            if (warmTask?.isDone == false && (stale || ArchiveBufferPolicy.preemptWarmup(
                    number, cached, warmActiveNumber, seek))) {
                if (warmTask?.cancel(true) == true) warmReceipt?.retire()
                warmer.purge()
            }
        }
    }

    private fun composeAndPublish(number: Int, requestedAt: Long, receipt: app.grandvisor.OptionalGroupReceipt?,epoch:Long,
                                  acquisition: app.grandvisor.CameraDecision.Transfer? = null) {
        synchronized(cacheLock) { checkOpen();if(epoch!=productionEpoch)throw ArchiveWarmupCancelledException() }
        require(number in groups.indices) { "Archive segment is outside the finite timeline" }
        val warm = Thread.currentThread().name == "GrandVisorVodWarm"
        // Admission can outlive this probe. A later dispatch to the same
        // group must never receive this producer's lane or staging receipts.
        check(acquisition == null || acquisition.group == number)
        val admission = if (warm) prefetchAdmission else foregroundAdmission
        // Retire unrelated optional network work before waiting for the mandatory
        // group permit. Exact-target work remains joinable by its sole owner.
        if (!warm) ahead.cancelUnless(number,epoch)
        val shadowTicket=schedulerShadow?.let { shadow ->
            val observed=nativeBudgetObservation.sizes()
            val charge=SpeculativeMemoryAdmission.charge(observed.input,observed.output)
                ?.takeIf{it>0}?:SpeculativeMemoryAdmission.sourceForecast(sourceInputs.size,8*1024*1024)
            shadow.admit(epoch,number,warm,ArchiveFetchDeadline.remainingNs(requestedAt,System.nanoTime()),charge)
        }
        var shadowStarted=false
        try {
            admission.run(ArchiveFetchDeadline.remainingNs(requestedAt, System.nanoTime()), generation = epoch) {
                shadowStarted=true
                schedulerShadow?.start(shadowTicket,number)
                try {
                    checkOpen()
                    android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_WORK_ADMISSION segment=$number " +
                        "worker=${if (warm) "PREFETCH" else "PLAYBACK"} " +
                        "waitMs=${(System.nanoTime() - requestedAt) / 1_000_000L} queuedGroups=${admission.queued()}")
                    val observed = nativeBudgetObservation.sizes()
                    val foreground = if (warm) null else SpeculativeMemoryAdmission.process.beginGroup(
                        SpeculativeMemoryAdmission.charge(observed.input, observed.output)
                            ?: SpeculativeMemoryAdmission.sourceForecast(sourceInputs.size, 8 * 1024 * 1024))
                    try { composeAndPublishAdmitted(number, requestedAt, epoch, receipt, foreground, acquisition) }
                    finally { foreground?.close() }
                } finally { schedulerShadow?.finish(shadowTicket,number,true) }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ArchiveWarmupCancelledException()
        } finally { if(!shadowStarted)schedulerShadow?.finish(shadowTicket,number,false) }
    }

    private fun composeAndPublishAdmitted(number: Int, requestedAt: Long, epoch: Long,
                                          receipt: app.grandvisor.OptionalGroupReceipt?,
                                          foreground: SpeculativeMemoryAdmission.Group?,
                                          acquisition: app.grandvisor.CameraDecision.Transfer?) {
        synchronized(cacheLock) {
            checkOpen()
            if (productionEpoch != epoch) throw ArchiveWarmupCancelledException()
        }
        val started = System.nanoTime()
        val shadowPlan = if (cameraGroupBeingPrepared==number && actionTrace!=null)
            cameraShadowAtArm(number) else null
        val cpuAtStart = android.os.Debug.threadCpuTimeNanos()
        // ART process-wide counters include concurrent player/UI allocation; this is a
        // diagnostic upper bound during production, not thread-exclusive compositor bytes.
        val allocatedAtStart = android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
        val gcAtStart = android.os.Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull()
        val batches = mutableListOf<List<ByteArray>>()
        val preparedInputs=mutableListOf<HevcClearCmafGridComposer.PreparedFeed?>()
        val sourceOwner = Any()
        val planRTrial=activeDiagnosticTrial()
        var networkCapture:ProgressiveNetworkCapture?=null
        var streamedResult:ProgressiveNetworkCapture.Result?=null
        var primaryFailure:Throwable?=null
        try {
        try {
            val anchor = number
            val priorIndex = cameraPriorIndex?.takeIf { it.group == number }
            val cacheOnly = priorIndex != null
            if (!cacheOnly) ahead.cancelUnless(number,epoch)
            val mandatory=receipt==null||receipt.isPromoted()
            val prefetched=if (cacheOnly) null else ahead.take(number,epoch,ArchiveFetchDeadline.remainingNs(requestedAt,System.nanoTime()),
                mandatory=mandatory)?.let { owned ->
                if (owned.networkScope != null && (owned.networkScope != fragmentNetworkScope() ||
                        owned.transferOwner !== finiteReuse?.activeTransfers())) {
                    owned.close()
                    null
                } else owned
            }
            val fetched=if(prefetched!=null){
                prefetched.use{it.transfer(sourceOwner)}.also{
                    android.util.Log.i("GrandVisorSingleDecoder",
                        "ARCHIVE_STARTUP_AHEAD_JOIN segment=$number epoch=$epoch")
                }
            }else {
                // The first independent JVM reference is usually needed for
                // geometry/certification. Move that feed-local work into
                // capture workers on sufficiently capable devices only.
                val firstProof=synchronized(cacheLock){initialization==null}
                val proofHeadroom=if(firstProof&&sourceInputs.size>1&&
                    Runtime.getRuntime().availableProcessors()>=4)
                    nativeBudgetContext?.let{runCatching{NativeStitchingDeviceBudget.sample(it)}.getOrNull()}
                    else null
                val preparse=!requireNativeOutput&&app.grandvisor.PlanRProduction.earlyInspection&&proofHeadroom!=null&&!proofHeadroom.lowRam&&!proofHeadroom.lowMemory&&
                    proofHeadroom.jvmHeadroom>=128L*1024*1024&&
                    proofHeadroom.available-proofHeadroom.threshold>=128L*1024*1024
                val earlyReader=localProgressive.get()?.takeIf{it.number==number&&it.epoch==epoch}
                val expectedSupply = preparingPrefix.get()?.takeIf { it.reader === earlyReader?.readIdentity }
                val prefixSupply = expectedSupply?.takeIf { it.ticket === acquisition }
                val progressiveTrial = planRTrial?.profile == app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE
                val indexedRecovery = productionProgressive && localProgressiveEnabled &&
                    cameraGroupBeingPrepared == number && recoveryThermalRoom &&
                    cameraDemand.get()?.first?.let { sample ->
                        (sample.ordinaryRecovery || sample.previousKeyframeTrial) && sample.upcomingCameraChange &&
                            sample.advancing && sample.speed == 1f && sample.programmeFrameRate == 50.0 &&
                            (sample.programmeBufferMs ?: 0L) >= maxOf(8_000L,
                                groups[number].durationUs / 1000L + 2L * app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS)
                    } == true
                if(!cacheOnly&&sourceInputs.size>1&&reservedAtlasSlots==null&&
                    (progressiveTrial || productionProgressive && (earlyReader != null || indexedRecovery) && !localCameraInputs(number))&&
                    Thread.currentThread().name!="GrandVisorVodWarm"){
                    val prior=synchronized(cacheLock){checkOpen();initialization?.retain()}
                    try{
                        networkCapture=prior?.withReadOnlyBytes {
                            nativeClear.beginNetworkProgressive(it, number + 1L, productionProgressive)
                        }
                        if(prior==null)networkCapture=runCatching{coldProgressiveCandidate(number)}.getOrNull()
                    }finally{prior?.close()}
                }
                val capture=networkCapture
                if (app.grandvisor.CameraDeliveryPolicy.GROUP_ADMISSION && productionProgressive && foreground!=null) capture?.useGroupBudget(foreground)
                if (indexedRecovery && earlyReader == null) capture?.prepareIndexed()
                if (productionProgressive && capture != null && (indexedRecovery || earlyReader != null)) {
                    val cut = prebuiltWindow(number,sourceInputs.size)
                    val store = finiteReuse?.prebuiltCut()
                    if (cut != null && store != null) capture.adoptPrebuilt(store,cut)
                }
                if (indexedRecovery && app.grandvisor.DiagnosticLogs.recording) {
                    val mode = when {
                        capture?.indexed == true -> "INDEXED"
                        capture != null && earlyReader != null -> "STREAM"
                        cacheOnly -> "CACHE_ONLY"
                        reservedAtlasSlots != null -> "RESERVED_SLOTS"
                        localCameraInputs(number) -> "RESIDENT"
                        else -> "COMPLETE"
                    }
                    android.util.Log.i("GrandVisorSingleDecoder",
                        "A7_RECONSTRUCTION group=$number mode=$mode feeds=${sourceInputs.size}")
                }
                if (acquisition != null || cameraGroupBeingPrepared == number || earlyReader != null && coldPrepared.get() === earlyReader)
                    actionTrace?.let { capture?.bindDeliveryTrace(it.id, atlasDiagnosticSession, number) }
                if(earlyReader!=null && capture!=null && expectedSupply?.ticket === acquisition){
                    // Decline before transferring any unit if even one origin
                    // is unknown. The same download still verifies as a parent.
                    fun canPublish(ordinal: Int) = ordinal != 0 || prefixSupply == null ||
                        prefixSupply.snapshot(capture.submittedPrefixBytes())
                    val proof=frameProof(number,epoch)
                    val scale=validatedInitializations.first().tracks.single().timescale?:0L
                    val offeredStep=if(scale>0L && capture.rate.first>0){
                        val numerator=Math.multiplyExact(scale,capture.rate.second.toLong())
                        if(numerator%capture.rate.first==0L)numerator/capture.rate.first else 0L
                    }else 0L
                    val timeline=synchronized(cacheLock){
                        presentationOffsetTicks?.let{offset->
                            (offset+scaleUs(groups[number].startUs,timescale)) to scaleUs(groups[number].durationUs,timescale)
                        }
                    }
                    if(timeline!=null)capture.enableEarlyDelivery(timeline.first,timeline.second,offeredStep,
                        earlyReader::canOffer,received={at->earlyReader.parentReceived(at);proof?.evidence?.received(at)},
                        faultScope=app.grandvisor.PlanSProgressiveFault.Scope(atlasDiagnosticSession,number,epoch),
                        forecast = earlyReader::observeTail) {
                            ordinal,unit,_,_->canPublish(ordinal) && earlyReader.offer(ordinal,unit)
                        }
                    else if(coldPrepared.get()===earlyReader && scale>0 && offeredStep>0){
                        capture.enableEarlyDelivery(-1L,scaleUs(groups[number].durationUs,scale),offeredStep,
                            earlyReader::canOffer,received={at->earlyReader.parentReceived(at);proof?.evidence?.received(at)},
                            forecast = earlyReader::observeTail) { ordinal, unit, clock, init ->
                            canPublish(ordinal) && earlyReader.offer(ordinal,unit){
                                installColdProgressiveInit(number,epoch,capture,unit,clock,init,offeredStep)
                            }
                        }
                    }
                }
                val inputs = fetch(number,requestedAt,sourceOwner,prepareReference=preparse,networkCapture=networkCapture,
                    receipt=receipt,reuseOnly=cacheOnly,acquisition=acquisition,prefixSupply=prefixSupply)
                // A fast last lane can reach EOF before the first local unit.
                // Only a still-current, unpublished camera probe can finish
                // that same capture as a whole, independently checked parent.
                if (indexedRecovery && earlyReader != null && capture != null &&
                    productionEpoch == epoch && cameraGroupBeingPrepared == number && recoveryThermalRoom &&
                    localProgressive.get() === earlyReader && coldPrepared.get() === earlyReader &&
                    earlyReader.canOffer()) capture.indexUnpublishedParent()
                inputs
            }
            batches += fetched.map { it.bytes }
            preparedInputs.addAll(fetched.map{it.prepared})
            // An adopted prefetch bypassed this request's fetch workers. Carry
            // its actual lane origins once, only after ownership transferred.
            if (prefetched != null && acquisition != null) fetched.forEachIndexed { lane, input ->
                acquisition.received(lane, input.cached, input.joined, input.bytes.size)
            }
            // A speculative hit earns foreground reuse only after an exact
            // group and epoch transfer. Cancelled or discarded work earns none.
            if (mandatory && productionEpoch == epoch)
                prefetched?.deferredUsage?.let { finiteReuse?.consumedSources(it) }
            // Local readers compare their prefix against the independent
            // parent. Indexed edits handed no bytes to a reader and can adopt
            // a completed native parent through the ordinary output inspector.
            if (networkCapture?.indexed == true ||
                planRTrial?.profile == app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE)
                streamedResult=networkCapture?.finish()
            networkCapture?.close();networkCapture=null
            // A completed transfer can still satisfy a subscriber. There is no
            // benefit in stitching its obsolete atlas after irreversible claim.
            if (videoPrefetchRetired && sourceInputs.size>1 && receipt!=null && !receipt.isPromoted() &&
                warmPromoted?.let { it.first==number && it.second==epoch }!=true)
                throw ArchiveWarmupCancelledException()
            if (!cacheOnly) startAheadDuringProof(number, epoch, fetched.sumOf { it.bytes.size.toLong() })
            // Each finished feed is inspected while slower feeds are still
            // downloading. Whole-fragment validation remains mandatory.
            val inspectedMedia = fetched.map { it.inspected }
            val inspected = inspectedMedia.mapIndexed { i, media ->
                val report = media.reportFor(batches.single()[i], validatedInitializations[i])
                require(report.errors.isEmpty()) { "Invalid source CMAF fragment" }
                report.fragments.single()
            }
            if (groups[number].partIndex != null) {
                val candidates = inspected.mapIndexed { i, fragment ->
                    HevcClearCmafGridComposer.rapCandidates(batches.single()[i], fragment, validatedInitializations[i])
                }
                require(PlanSRapEvidence.hasAlignedInitialIdr(candidates)) {
                    "Advertised HLS part lacks independently aligned IDR proof"
                }
                inspected.forEach { fragment ->
                    val scale = requireNotNull(fragment.timescale)
                    val expected = scaleUs(groups[number].durationUs, scale)
                    require(abs(requireNotNull(fragment.totalDurationTicks) - expected) <= 1L) {
                        "Advertised HLS part duration disagrees with its CMAF samples"
                    }
                }
            }
            val preflightInspectMs = fetched.sumOf { it.inspectMs }
            val rapNow = android.os.SystemClock.elapsedRealtime()
            if (app.grandvisor.DiagnosticLogs.recording &&
                (lastRapEvidenceMs == Long.MIN_VALUE || rapNow - lastRapEvidenceMs >= 30_000L)) {
                lastRapEvidenceMs = rapNow
                try {
                    val candidates = inspected.mapIndexed { i, fragment ->
                        HevcClearCmafGridComposer.rapCandidates(batches.single()[i], fragment, validatedInitializations[i])
                    }
                    android.util.Log.i("PitwallPlanS", "S37_CMAF_RAP_CANDIDATES atlasSession=$atlasDiagnosticSession " +
                        "segment=$number " + PlanSRapEvidence.describe(candidates))
                } catch (cancelled: InterruptedException) {
                    throw cancelled
                } catch (cancelled: java.io.InterruptedIOException) {
                    throw cancelled
                } catch (cancelled: java.util.concurrent.CancellationException) {
                    throw cancelled
                } catch (invalid: RuntimeException) {
                    android.util.Log.w("PitwallPlanS", "S37_CMAF_RAP_UNAVAILABLE type=${invalid.javaClass.simpleName}")
                }
            }
            require(inspected.all { fragment ->
                fragment.sampleTimings.first().sampleFlags?.let { (it and 0x00010000L) == 0L } == true
            }) {
                "Archive segment starts mid-GOP; independent CMAF segment starts are required for native replay seeking"
            }
            val fetchMs = (System.nanoTime() - started) / 1_000_000L
            checkOpen() // A seek may have interrupted a background fetch.
            val firstTrack = validatedInitializations.first().tracks.single { it.handler == "vide" }
            val config = requireNotNull(firstTrack.hevcConfiguration)
            val sourceSps = config.sps.single()
            val sourcePps = config.pps.single()
            val columns = if (sourcePps.tilesEnabled) sourcePps.numTileColumns else 1
            val rows = if (sourcePps.tilesEnabled) sourcePps.numTileRows else 1
            val mixedInputs = sourceTiles
            val mixed = mixedInputs.any { it.sps.width != sourceSps.width || it.sps.height != sourceSps.height ||
                it.pps.tileColumnWidthsInCtbs != sourcePps.tileColumnWidthsInCtbs ||
                it.pps.tileRowHeightsInCtbs != sourcePps.tileRowHeightsInCtbs }
            require(reservedAtlasSlots == null || (!mixed && mixedInputs.all {
                it.sps.displayWidth == sourceSps.displayWidth && it.sps.displayHeight == sourceSps.displayHeight &&
                    it.sps.conformanceWindowLeft == sourceSps.conformanceWindowLeft &&
                    it.sps.conformanceWindowTop == sourceSps.conformanceWindowTop
            })) { "Incoming camera does not fit the running archive atlas" }
            // Resolve the real per-sample rate before choosing geometry. A smaller
            // atlas that cannot decode at the advertised rate is not eligible.
            val trackScale = requireNotNull(firstTrack.timescale)
            val firstFragment = inspected.first()
            val step = requireNotNull(firstFragment.sampleTimings.first().durationTicks)
            require(firstFragment.sampleTimings.all { it.durationTicks == step }) { "Mixed source sample cadence" }
            require(step > 0L && trackScale > 0L) { "Invalid source sample cadence" }
            val sourceRate = trackScale.toDouble() / step.toDouble()
            val mixedAtlas = if (mixed) requireNotNull(cachedMixedAtlas ?: HevcMixedArchiveAtlasPlan.choose(mixedInputs,
                maximumOutputWidth, HevcArchiveAtlasPlan.MAX_CODED_HEIGHT,
                checkCancelled = {
                    checkOpen()
                    if (productionEpoch != epoch) throw ArchiveWarmupCancelledException()
                },
                outputEligible = { width, height ->
                    HevcArchiveDecoderCapability.supportsClearAtlas(width, height, sourceRate)
                })?.also { candidate ->
                    synchronized(cacheLock) { checkOpen(); if (cachedMixedAtlas == null) cachedMixedAtlas = candidate }
                }) {
                "Selected source resolutions have incompatible HEVC tile geometry for one decoder"
            } else null
            val compact = if (reservedAtlasSlots == null && mixedAtlas == null && sourceInputs.size > 1)
                compactUniformCandidate(sourceRate) else null
            val atlas = if (mixedAtlas == null) requireNotNull(compact?.atlas ?: uniformAtlasPlan) {
                "Full archive feeds exceed composed picture size; choose fewer feeds or a lower common HEVC rendition"
            } else null
            val (frameRateNumerator, frameRateDenominator) = reducePositiveHevcFrameRate(trackScale, step)
            val cells = mixedAtlas?.cells ?: compact?.cells ?: uniformCells
            // A uniform crop can become a mixed crop during a camera switch with
            // unchanged coded dimensions. Keep the adaptive video canvas stable
            // and let the scene sample each source's visible rectangle.
            val fullCodedCanvas = useFullCodedCanvas
            checkOpen()
            val sourceInputBytes=batches.sumOf { batch -> batch.sumOf { it.size.toLong() } }
            val compositionStarted = System.nanoTime()
            val produced = sourceInitialization.read { inits ->
                // Exact source arrays are immutable and borrowed through the
                // entire synchronous reference/native job. Closing the session
                // retires the owner without erasing in-flight validation data.
                val composingFeeds = sourceInputs.mapIndexed { i, input -> HevcClearCmafGridComposer.Feed(
                    inits[i], batches.map { it[i] }, input.label, validatedInitializations[i], listOf(inspectedMedia[i])) }
                checkOpen()
                if (!stitchVideo) NativeClearArchiveBridge.Produced(
                    HevcClearCmafGridComposer.passThrough(composingFeeds.single(), transferMediaOwnership = true,
                        window = if (adaptiveVideoEligible)
                            ArchiveGop.Window(groups[number].startUs,groups[number].durationUs) else null))
                else {
                    val request = HevcClearCmafGridComposer.Request(
                        composingFeeds,
                        mixedAtlas?.grid ?: HevcOutputGridDimensions(columns * requireNotNull(atlas).columns, rows * atlas.rows), cells,
                        firstOutputSequenceNumber = anchor + 1L,
                        frameRateNumerator = frameRateNumerator, frameRateDenominator = frameRateDenominator,
                        fullCodedCanvas = fullCodedCanvas)
                    // The published init is immutable. Pin its independent reader
                    // rather than allocating and wiping a duplicate on every job.
                    val expectedInit = if (nativeClear.candidate) synchronized(cacheLock) {
                        checkOpen(); initialization?.retain()
                    } else null
                    try {
                        if (!nativeClear.candidate) {
                            if (requireNativeOutput) throw java.io.IOException("Rust composition unavailable: native owner not admitted")
                            NativeClearArchiveBridge.Produced(HevcClearCmafGridComposer.compose(request,preparedFeeds=preparedInputs))
                        } else {
                            val timeout = ArchiveBufferPolicy.nativeJobTimeoutMs(groups[number].startUs / 1_000L,
                                groups[number].durationUs / 1_000L, nativeDemand, android.os.SystemClock.elapsedRealtime())
                            fun compose(prior: ByteArray?): NativeClearArchiveBridge.Produced {
                                val foreground = Thread.currentThread().name != "GrandVisorVodWarm"
                                if (requireNativeOutput) return nativeClear.composeProduction(request, prior,
                                    foreground = foreground, timeoutMs = timeout,
                                    retainNativeArchiveMedia = true, streamed = streamedResult)
                                // Only explicit legacy/differential fixtures reach reference computation.
                                return nativeClear.compose(request, prior, foreground = foreground,
                                    timeoutMs = timeout, retainNativeArchiveMedia = true, streamed = streamedResult) {
                                    check(!requireNativeOutput) { "JVM reference stitching is not permitted in production" }
                                    HevcClearCmafGridComposer.compose(request,preparedFeeds=preparedInputs)
                                }
                            }
                            if (expectedInit == null) compose(null)
                            else expectedInit.withReadOnlyBytes { compose(it) }
                        }
                    } finally { expectedInit?.close() }
                }
            }
            val composed = produced.output
            var publishedFragment: ByteArray? = null
            var publishedInitialization = false
            val nativeFragment = produced.nativeMedia
            var publishedNative = false
            var outputFailure:Throwable?=null
            try {
                // Validation/composition has finished borrowing the source.
                // The single-source pass-through transferred its source
                // backing; every other fetched array can now be wiped.
                batches.forEach { batch -> batch.forEach { source ->
                    if (composed.mediaFragments.none { it === source }) source.fill(0)
                } }
                batches.clear()
                app.grandvisor.MediaMemoryAccounting.process.record(sourceOwner, app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE, 0L)
                checkOpen()
                val compositionMs = (System.nanoTime() - compositionStarted) / 1_000_000L
                val verificationStarted = System.nanoTime()
                // Native bridge already independently inspected these exact
                // transferred immutable bytes and checked all sample timing.
                // JVM/reference routes have no such proof and inspect as before.
                val report = produced.verifiedInitialization ?: CmafBoxInspector.inspect(composed.initializationSegment)
                val outputTrack = report.tracks.single()
                // Independently validated actual output, not the source SPS
                // or a geometry-only guess. The candidate must also pass
                // exact selected-codec capabilities for its emitted profile.
                val compactProof = if (compact != null &&
                    synchronized(cacheLock) { initialization == null }) {
                    val baseline = requireNotNull(compactTrialBaseline)
                    val cfg = requireNotNull(outputTrack.hevcConfiguration)
                    val sps = cfg.sps.single()
                    require(!outputTrack.encrypted && sps.width == compact.geometry.codedWidth &&
                        sps.height == compact.geometry.codedHeight &&
                        HevcArchiveDecoderCapability.supportsExactClearAtlas(baseline.codec,
                            sps.width,sps.height,sourceRate*1.5,sps)) {
                        "Compact atlas output is not supported by the exact baseline codec"
                    }
                    ClearCompactAtlasTrial.CodecProof(baseline.codec,
                        requireNotNull(ClearAtlasCodecIdentity.fingerprint(cfg.parameterSetFingerprints)))
                } else null
                // Container sync flags are insufficient proof of random access. The clear
                // writer emits moof + mdat containing length-prefixed VCL NALs only.
                val outputBytes = if (nativeFragment == null) composed.mediaFragments.single() else {
                    check(composed.mediaFragments.isEmpty()) { "Native fragment must not also retain a JVM media copy" }
                    null
                }
                val outputSize = nativeFragment?.size ?: requireNotNull(outputBytes).size
                fun readHeader(offset: Int, count: Int): ByteArray {
                    require(offset >= 0 && count >= 0 && offset <= outputSize - count)
                    return ByteArray(count).also { bytes ->
                        if (nativeFragment != null) nativeFragment.readTo(bytes, 0, offset, count)
                        else requireNotNull(outputBytes).copyInto(bytes, 0, offset, offset + count)
                    }
                }
                val mdat = java.nio.ByteBuffer.wrap(readHeader(0, 4)).int
                val firstNal = Math.addExact(mdat, 8 + config.nalLengthSize)
                require(!stitchVideo || ((readHeader(firstNal, 1)[0].toInt() ushr 1) and 63) in 16..21) {
                    "Archive sync sample does not begin with a real HEVC IRAP picture"
                }
                val last = produced.verifiedFragments?.single() ?: (nativeFragment?.inspect(report)
                    ?: CmafBoxInspector.inspect(requireNotNull(outputBytes), report)).fragments.single()
                HevcArchiveTrace.emit("OUTPUT_FRAGMENT") {
                    "atlas=$atlasDiagnosticSession epoch=$epoch group=$number native=${produced.nativeEpoch != null} " +
                        "bytes=$outputSize mediaDataOffset=$mdat ${HevcArchiveTrace.fragment(last)}"
                }
                val traceEpoch = HevcArchiveTrace.captureEpoch()
                if (traceEpoch != null) runCatching {
                    val inputPps = config.pps.singleOrNull()
                    val outputConfig = outputTrack.hevcConfiguration
                    val pps = outputConfig?.pps?.singleOrNull()
                    val sps = outputConfig?.sps?.singleOrNull { it.spsId == pps?.spsId }
                    val cols = pps?.tileColumnWidthsInCtbs
                    val rows = pps?.tileRowHeightsInCtbs
                    val gridMatches = cols != null && rows != null && sps != null &&
                        cols.sum() == sps.picWidthInCtbs && rows.sum() == sps.picHeightInCtbs &&
                        sps.width == composed.codedWidth && sps.height == composed.codedHeight &&
                        (cells.isEmpty() || cells.size == cols.size * rows.size &&
                            cells.all { it.outputColumn in cols.indices && it.outputRow in rows.indices })
                    val geometry = "coded=${composed.codedWidth}x${composed.codedHeight} " +
                        "display=${composed.displayWidth}x${composed.displayHeight} " +
                        "cols=${cols?.joinToString(",")} rows=${rows?.joinToString(",")} ctb=${sps?.ctbSize} " +
                        "sourceCols=${inputPps?.tileColumnWidthsInCtbs?.joinToString(",")} " +
                        "sourceRows=${inputPps?.tileRowHeightsInCtbs?.joinToString(",")} gridMatches=$gridMatches " +
                        "cells=${cells.joinToString("|") { "${it.feedIndex}:${it.sourceTileIndex}:${it.outputColumn}:${it.outputRow}" }}"
                    val receipt = traceEpoch to geometry
                    if (tileMapReceipt != receipt) {
                        tileMapReceipt = receipt
                        HevcArchiveTrace.write(traceEpoch, "TILE_MAP",
                            "atlas=$atlasDiagnosticSession epoch=$epoch group=$number $geometry")
                    }
                }
                // Diagnostic-only, one bounded observation per session. The
                // existing verified clear writer emits moof + mdat, one VCL
                // per raster cell. Never copy the payload or inspect protected
                // or pass-through samples. Count exact filler slots, not the
                // first occurrence of a repeated source tile.
                val fillerDiagnostic = if (traceEpoch != null && fillerDiagnosticEpoch != traceEpoch && stitchVideo) {
                    fillerDiagnosticEpoch = traceEpoch
                    val began = System.nanoTime()
                    val mask = if (mixedAtlas != null) BooleanArray(cells.size).apply {
                        mixedAtlas.fillerSlots.forEach { this[it] = true }
                    } else {
                        val uniform = requireNotNull(atlas)
                        val outputColumns = uniform.columns * columns
                        BooleanArray(cells.size) { index ->
                            val row = index / outputColumns
                            val col = index % outputColumns
                            (row / rows) * uniform.columns + col / columns >= sourceInputs.size
                        }
                    }
                    val counted = if (outputTrack.encrypted || last.sampleEncryptionBoxPresent ||
                        last.sampleAuxiliarySizesPresent || last.sampleAuxiliaryOffsetsPresent ||
                        last.sampleGroupEncryptionPresent) null else runCatching {
                        ClearAtlasFillerAccounting.measure(outputSize, config.nalLengthSize, mask,
                            last.sampleTimings.size, { last.sampleTimings[it].sampleSizeBytes ?: -1L }) { target, start, count ->
                            if (nativeFragment != null) nativeFragment.readTo(target, 0, start, count)
                            else requireNotNull(outputBytes).copyInto(target, 0, start, start + count)
                        }
                    }.getOrNull()
                    HevcArchiveTrace.emit("TILE_PAYLOAD", traceEpoch) {
                        "atlas=$atlasDiagnosticSession epoch=$epoch group=$number " +
                            (counted?.let {
                                "samples=${it.samples} perCellBytes=${it.cellBytes.joinToString(",")} " +
                                    "fillerIndexes=${mask.indices.filter { index -> mask[index] }.joinToString(",")} " +
                                    "nalTypes=${it.nalTypes.joinToString(",")} temporalLayers=${it.temporalLayers.joinToString(",")}"
                            } ?: "result=UNAVAILABLE")
                    }
                    "ARCHIVE_ATLAS_FILLER atlasSession=$atlasDiagnosticSession epoch=$epoch number=$number " +
                        "elapsedMs=${android.os.SystemClock.elapsedRealtime()} durationMs=${(System.nanoTime()-began)/1_000_000L} " +
                        (counted?.let { "scope=EXACT_CLEAR_EMITTED_VCL samples=${it.samples} cells=${mask.size} fillerCells=${it.fillerCells} " +
                            "uniqueVclBytes=${it.uniqueBytes} fillerVclBytes=${it.fillerBytes} containerBytes=${it.containerBytes} mediaBytes=$outputSize" }
                            ?: "scope=UNAVAILABLE mediaBytes=$outputSize")
                } else null
                val offset = requireNotNull(last.baseDecodeTimeTicks) - scaleUs(groups[number].startUs, trackScale)
                checkOpen()
                val verificationMs = (System.nanoTime() - verificationStarted) / 1_000_000L
                val picker = actionTrace?.let { trace ->
                    val lane = fetched.indexOfFirst { it.pickerId != null && it.pickerCacheEpoch != null }
                    if (lane < 0 || !trace.requests(sourceInputs[lane].label)) null else {
                        val input = fetched[lane]
                        PickerReadProof(trace.id, trace.startNs, checkNotNull(input.pickerId),
                            checkNotNull(input.pickerCacheEpoch), atlasDiagnosticSession, epoch,
                            number, lane, input.bytes.size, outputSize, produced.nativeEpoch != null)
                    }
                }
                var verifiedParent=false
                val pieces = if (adaptiveVideoEligible && !outputTrack.encrypted &&
                    !last.sampleEncryptionBoxPresent && !last.sampleGroupEncryptionPresent &&
                    !last.sampleAuxiliarySizesPresent && !last.sampleAuxiliaryOffsetsPresent) {
                    if (!stitchVideo) composed.sourcePieces else ArchiveGop.inspect(
                        outputSize,trackScale,groups[number].startUs,groups[number].durationUs,
                        config.nalLengthSize,{ verifiedParent=true },::readHeader)
                } else emptyList()
                if (verifiedParent || pieces.isNotEmpty()) acquisition?.usable()
                if (shadowPlan!=null && (verifiedParent || pieces.isNotEmpty()))
                    CameraCoordinator.usable(shadowPlan,compositionMs+verificationMs)
                if (cameraGroupBeingPrepared == number) actionTrace?.switchTiming?.group(number,
                    fetchMs, compositionMs, verificationMs, pieces.map { it.startUs })
                if (app.grandvisor.DiagnosticLogs.recording && cameraGroupBeingPrepared == number)
                    android.util.Log.i("GrandVisorSingleDecoder",
                        "CAMERA_GOP_INDEX group=$number pieces=${pieces.size} starts=${pieces.map { it.startUs }}")
                var atlasDiagnostic: (() -> String)? = null
                // Protect only state ownership/publication. Debug/ART counters and logcat
                // writes can block on JVM/system locks and must not delay a foreground
                // DataSource request behind a speculative producer's cacheLock.
                val (cacheEntries, cachedByteCount) = synchronized(cacheLock) {
                    checkOpen()
                    if (productionEpoch != epoch) throw ArchiveWarmupCancelledException()
                    if (ArchiveFetchDeadline.remainingNs(requestedAt, System.nanoTime()) == 0L)
                        throw java.util.concurrent.TimeoutException("Archive production deadline expired before publication")
                    // The optional nearer proof must never evict the safe
                    // successor and turn a cache miss into a new download.
                    if (priorIndex != null && (cameraPriorIndex !== priorIndex ||
                        Thread.currentThread().isInterrupted || committedSeek.get() != null ||
                        !priorIndex.canStore(number, epoch, fragmentNetworkScope(), preparedMovingCameraGroup,
                            retained = preparedMovingCameraGroup?.let { cache.contains(it) } == true,
                            privateCandidate = owners.get() == 1 && !baseReleased.get() &&
                                initialization == null && coldPrepared.get() == null &&
                                localProgressive.get() == null && progressiveResource.get() == null,
                            entries = cache.size, bytes = cache.bytesRetained, size = outputSize.toLong())))
                        throw IOException("Keeping prepared camera fallback")
                    check(!requireNativeOutput || !stitchVideo || produced.nativeEpoch != null) {
                        "Production clear multiview must publish verified Rust output"
                    }
                    nativeClear.publish(produced.nativeEpoch) {
                    if (initialization == null) {
                        compactProof?.let { ClearCompactAtlasTrial.register(atlasDiagnosticSession,it) }
                        initialization = HeapFragmentLease.take(composed.initializationSegment)
                        publishedInitialization = true
                        timescale = trackScale
                        presentationOffsetTicks = offset
                        width = requireNotNull(outputTrack.width)
                        height = requireNotNull(outputTrack.height)
                        frameRate = trackScale.toDouble() / step
                        codedWidth = composed.codedWidth
                        codedHeight = composed.codedHeight
                        atlasColumns = atlas?.columns ?: minOf(mixedAtlas!!.grid.columns, sourceInputs.size)
                        atlasRows = atlas?.rows ?: mixedAtlas!!.grid.rows
                        sourceCodedWidth = sourceSps.width; sourceCodedHeight = sourceSps.height
                        sourceDisplayWidth = sourceSps.displayWidth; sourceDisplayHeight = sourceSps.displayHeight
                        // Equal coded sizes may contain different visible pictures.
                        if (stitchVideo && reservedAtlasSlots == null) {
                            val filler = mixedAtlas?.fillerSlots?.toSet() ?: cells.indices.filterTo(mutableSetOf()) { i ->
                                val cell = cells[i]
                                (cell.outputRow / rows) * atlasColumns + cell.outputColumn / columns >= sourceInputs.size
                            }
                            standbyGrid = StandbyGrid(codedWidth, codedHeight, sourceLabels, cells.toList(), filler,
                                mixedAtlas?.sourceRects ?: mixedInputs.mapIndexed { i, source ->
                                    HevcMixedArchiveAtlasPlan.visibleRect((i % atlasColumns) * sourceSps.width,
                                        (i / atlasColumns) * sourceSps.height, source.sps)
                                })
                        }
                        mixedSourceRects = mixedAtlas?.sourceRects ?: if (reservedAtlasSlots != null) {
                            List(encodedSlotCount) { i ->
                                HevcMixedArchiveAtlasPlan.visibleRect((i % atlasColumns) * sourceSps.width,
                                    (i / atlasColumns) * sourceSps.height, sourceSps)
                            }
                        } else if (fullCodedCanvas || sourceInputs.size > 1 &&
                            mixedInputs.any { it.sps.displayWidth != sourceSps.displayWidth ||
                                it.sps.displayHeight != sourceSps.displayHeight ||
                                it.sps.conformanceWindowLeft != 0 || it.sps.conformanceWindowTop != 0 }) {
                            mixedInputs.mapIndexed { i, source ->
                                HevcMixedArchiveAtlasPlan.visibleRect((i % atlasColumns) * sourceSps.width,
                                    (i / atlasColumns) * sourceSps.height, source.sps)
                            }
                        } else emptyList()
                        val publicationMs = android.os.SystemClock.elapsedRealtime()
                        val publishedRects = mixedSourceRects
                        val publishedColumns = atlasColumns
                        val publishedRows = atlasRows
                        // Only freeze immutable metadata/coordinates under the publication lock.
                        atlasDiagnostic = {
                            val uniqueSourcePixels = mixedInputs.sumOf { it.sps.width.toLong() * it.sps.height }
                            val decodedPixels = composed.codedWidth.toLong() * composed.codedHeight
                            val areaEvidence = HevcAtlasAreaEvidence.classify(decodedPixels, uniqueSourcePixels,
                                mixedAtlas?.let { it.smallestAreaProven && !it.searchBudgetLimited } == true,
                                mixedAtlas?.rectangleLowerBoundPixels)
                            // This identifies the exact publication, not decoder selection or presentation.
                            // Scalar dimensions only: never log source URLs, tokens, IDs or payload.
                            val sourceGeometry = mixedInputs.mapIndexed { i, source ->
                                val pps = source.pps
                                val tileCols = if (pps.tilesEnabled) pps.numTileColumns else 1
                                val tileRows = if (pps.tilesEnabled) pps.numTileRows else 1
                                "${i}:${source.sps.width}x${source.sps.height}:" +
                                    "${source.sps.displayWidth}x${source.sps.displayHeight}:" +
                                    "${source.sps.ctbSize}:${tileCols}x${tileRows}"
                            }.joinToString(",")
                            val outputIdentity = ClearAtlasCodecIdentity.fingerprint(
                                outputTrack.hevcConfiguration?.parameterSetFingerprints.orEmpty()) ?: "UNKNOWN"
                            val sourceParameterSets = validatedInitializations.joinToString(",") { source ->
                                ClearAtlasCodecIdentity.fingerprint(source.tracks.single().hevcConfiguration?.parameterSetFingerprints.orEmpty()) ?: "UNKNOWN"
                            }
                            val sourceCoding = mixedInputs.mapIndexed { i, source ->
                                val sp = source.sps
                                "$i:${sp.profileTierLevel.profileIdc}:${sp.profileTierLevel.levelIdc}:" +
                                    "${sp.bitDepthLuma}:${sp.bitDepthChroma}:${sp.chromaFormatIdc}"
                            }.joinToString(",")
                            val sourceCrops = mixedInputs.joinToString(",") { source ->
                                source.sps.let { "${it.conformanceWindowLeft}:${it.conformanceWindowRight}:${it.conformanceWindowTop}:${it.conformanceWindowBottom}" }
                            }
                            val visibleRects = publishedRects.joinToString(",") { "${it.x}:${it.y}:${it.width}:${it.height}" }
                            "ARCHIVE_VOD_ATLAS atlasSession=$atlasDiagnosticSession atlasEpoch=$epoch " +
                                "atlasPublicationElapsedMs=$publicationMs " +
                                "atlasCoded=${composed.codedWidth}x${composed.codedHeight} " +
                                "atlasDisplay=${composed.displayWidth}x${composed.displayHeight} " +
                                "atlasRate=$frameRateNumerator/$frameRateDenominator sourceGeometry=$sourceGeometry sourceCoding=$sourceCoding " +
                                "sourceCrops=$sourceCrops visibleRects=$visibleRects " +
                                "atlasParameterSets=$outputIdentity sourceParameterSets=$sourceParameterSets " +
                                "feeds=${sourceInputs.size} cells=${publishedColumns}x${publishedRows} " +
                                "compactTrial=${compact != null} mixed=$mixed sourceCoded=${sourceSps.width}x${sourceSps.height} " +
                                "sourceDisplay=${sourceSps.displayWidth}x${sourceSps.displayHeight} ctb=${sourceSps.ctbSize} " +
                                "decodedPixels=$decodedPixels uniqueSourcePixels=$uniqueSourcePixels " +
                                "atlasExtraPixels=${decodedPixels - uniqueSourcePixels} " +
                                "atlasShapesEvaluated=${mixedAtlas?.evaluatedShapes ?: 0} " +
                                "atlasGridValidationsRejected=${mixedAtlas?.rejectedGridValidations ?: 0} " +
                                "atlasDecoderCandidatesRejected=${mixedAtlas?.rejectedDecoderCapabilities ?: 0} " +
                                "atlasRectBoundMax=${maximumOutputWidth}x${HevcArchiveAtlasPlan.MAX_CODED_HEIGHT} " +
                                "atlasRectBoundPixels=${mixedAtlas?.rectangleLowerBoundPixels ?: 0L} " +
                                "atlasSearchNodes=${mixedAtlas?.searchNodes ?: 0L} " +
                                "atlasMinimumAreaProven=${areaEvidence == HevcAtlasAreaEvidence.SOURCE_LOWER_BOUND || areaEvidence == HevcAtlasAreaEvidence.RECTANGLE_LOWER_BOUND} " +
                                "atlasProofScope=$areaEvidence " +
                                "atlasSearchBudgetLimited=${mixedAtlas?.searchBudgetLimited ?: false}"
                        }
                    } else {
                        require(initialization!!.matches(composed.initializationSegment)) {
                            "Archive representation changed its initialization"
                        }
                        require(abs(requireNotNull(presentationOffsetTicks) - offset) <= 1L) {
                            "Archive decode timestamps differ from the VOD timeline"
                        }
                    }
                    // Independent immutable read lease survives cache eviction/engine retirement.
                    if (nativeFragment != null) {
                        cache.putNative(number, nativeFragment)
                        publishedNative = true
                    } else {
                        val output = requireNotNull(outputBytes)
                        cache.put(number, output)
                        publishedFragment = output
                    }
                    stagedGroups.remove(number)
                    if (produced.stagedId>0 && nativeFragment!=null) {
                        if (stagedGroups.size>=12) stagedGroups.remove(stagedGroups.keys.first())
                        stagedGroups[number]=PublishedStage(epoch,produced.stagedId,
                            java.lang.ref.WeakReference<Any>(nativeFragment.storageIdentity))
                    }
                    phaseWindows.remove(number)
                    if (pieces.isNotEmpty()) {
                        if (phaseWindows.size>=96) phaseWindows.remove(phaseWindows.keys.first())
                        phaseWindows[number]=pieces.map { it.startUs to it.endUs }
                    }
                    gopIndex.remove(number)
                    if (verifiedParent || pieces.isNotEmpty()) {
                        if (gopIndex.size >= 12) gopIndex.remove(gopIndex.keys.first())
                        val identity = nativeFragment?.storageIdentity ?: requireNotNull(outputBytes)
                        gopIndex[number] = IndexedParent(java.lang.ref.WeakReference<Any>(identity),pieces,
                            fetched.map { CameraDecision.LaneReceipt(it.cached,it.joined,it.bytes.size,it.networkRead) },
                            acquisition, fetched.mapNotNull { it.originRead })
                    }
                    if (picker != null) cache.markPickerPublication(picker)
                    cache.size to cache.bytesRetained
                    }
                }
                if (produced.stagedId>0 && app.grandvisor.DiagnosticLogs.recording)
                    android.util.Log.i("PitwallPlanT","A11_PUBLISHED stage=${produced.stagedId} trace=${actionTrace?.id} group=$number")
                // Publish the diagnostic outside cacheLock only after the
                // validated group has actually entered the delivery cache.
                if (stitchVideo) produced.nativeEpoch?.let { nativeGeneration ->
                    archiveTrace.decision("archive.stitch", nativeGeneration, number.toLong(),
                        true,true,true,false,"CACHE_PUBLICATION")
                }
                if (picker != null) actionTrace.recordPickerPublication(picker,sourceInputs[picker.lane].label)
                if (groups[number].partIndex != null && produced.nativeEpoch != null)
                    android.util.Log.i("PitwallPlanS", "S37_PART_PLAYABLE_NATIVE atlasSession=$atlasDiagnosticSession " +
                        "unit=$number part=${groups[number].partIndex} durationUs=${groups[number].durationUs} " +
                        "parentRequestIssued=false proof=ALIGNED_IDR_AND_NATIVE_OUTPUT scope=CACHE_PUBLICATION_NOT_SCANOUT")
                // The counter proves accepted cache publication, not merely a
                // native worker completion subsequently rejected by the epoch.
                if (produced.nativeIndependent)
                    produced.planRProof?.nativeIndependentProof(produced.progressiveProof,produced.networkPictures,produced.networkOverlapMs)
                else produced.planRProof?.nativeProof(produced.progressiveProof,produced.networkPictures,produced.networkOverlapMs)
                if(stitchVideo&&produced.nativeEpoch==null)planRTrial?.nativeFallback(nativeClear.decision.reason)
                if (produced.nativeEpoch != null) android.util.Log.i("GrandVisorSingleDecoder",
                    nativeClear.decision.diagnostic(NativeStitchingSelection.Path.VERIFIED_CLEAR))
                atlasDiagnostic?.let { format -> android.util.Log.i("GrandVisorSingleDecoder", format()) }
                fillerDiagnostic?.let { android.util.Log.i("GrandVisorSingleDecoder", it) }
                val worker = if (Thread.currentThread().name == "GrandVisorVodWarm") "PREFETCH" else "PLAYBACK"
                val allocatedDuringProduction = allocatedAtStart?.let { first ->
                    android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
                        ?.let { (it - first).coerceAtLeast(0L) }
                }
                val gcDuringProduction = gcAtStart?.let { first ->
                    android.os.Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull()
                        ?.let { (it - first).coerceAtLeast(0L) }
                }
                // Reuse the exact verified fragment already in scope, not a
                // second local with the same name or a new payload allocation.
                if(nativeBudgetObservation.observe(sourceInputBytes,outputSize.toLong())) {
                    nativeBudgetContext?.let { nativeBudgetObservation.log(it) }
                }
                val producerMs = (System.nanoTime() - started) / 1_000_000L
                val mediaMs = groups[number].durationUs / 1000L
                bufferProduction.record(producerMs, mediaMs, android.os.SystemClock.elapsedRealtime())
                val memory = cache.memorySnapshot()
                HevcArchiveTrace.emit("BUFFER_OWNERS") {
                    val owners = app.grandvisor.MediaMemoryAccounting.process.snapshot()
                    "atlas=$atlasDiagnosticSession epoch=$epoch group=$number cachedBytes=${memory.unique} " +
                        "cachePinned=${memory.pinned} retiredPinned=${memory.retiredPinned} " +
                        "processOwnedPinned=${owners.entries.joinToString("|") { "${it.key}:${it.value.owned}:${it.value.pinned}" }}"
                }
                android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_SEGMENT number=$number fetchMs=$fetchMs epoch=$epoch atlasSession=$atlasDiagnosticSession " +
                    "segmentDiagnosticElapsedMs=${android.os.SystemClock.elapsedRealtime()} " +
                    "composeMs=$compositionMs verifyMs=$verificationMs totalMs=${(System.nanoTime() - started) / 1_000_000L} " +
                    "parseMs=${composed.parseMs} rewriteMs=${composed.rewriteMs} packageMs=${composed.packageMs} " +
                    "parseCpuMs=${composed.parseCpuMs} rewriteCpuMs=${composed.rewriteCpuMs} " +
                    "packageCpuMs=${composed.packageCpuMs} " +
                    "cmafInspectorMs=${composed.cmafInspectorMs + preflightInspectMs} cmafParallelInspectionMs=$preflightInspectMs inspectionScope=AGGREGATE_WORKER_TIME reusedCmafReports=${inspectedMedia.size} nalInspectorMs=${composed.nalInspectorMs} " +
                    "producerCpuMs=${((android.os.Debug.threadCpuTimeNanos() - cpuAtStart) / 1_000_000L).coerceAtLeast(0)} " +
                    "processAllocBytesDuringSegment=${allocatedDuringProduction ?: -1L} " +
                    "processGcDuringSegment=${gcDuringProduction ?: -1L} " +
                    "sourceInputBytes=$sourceInputBytes httpCoalescedBytesTotal=${httpCoalescedBytes.get()} " +
                    "media3DeliveredBytesTotal=${media3DeliveredBytes.get()} " +
                    "outputBytes=$outputSize archiveStorage=${if (nativeFragment != null) "NATIVE_FRAGMENT" else "HEAP"} " +
                    "sourceAnnexBBytesAvoided=${composed.sourceAnnexBBytesAvoided} " +
                    "sourceNalCopyBytesAvoided=${composed.sourceNalCopyBytesAvoided} " +
                    "rewrittenTailStagingBytesAvoided=${composed.rewrittenTailStagingBytesAvoided} " +
                    "durationMs=$mediaMs producerSlackMs=${mediaMs - producerMs} " +
                    "producerSlackAt1_5xMs=${mediaMs * 2 / 3 - producerMs} " +
                    "worker=$worker actualStitcher=${if (produced.nativeEpoch != null) "RUST" else "JVM"} " +
                    "requestedRust=${nativeClear.requested} stitcherReason=${nativeClear.decision.reason} " +
                    "clock=PLAYER_REQUEST cache=$cacheEntries cachedBytes=$cachedByteCount " +
                    "cacheUniqueBytes=${memory.unique} cachePinnedBytes=${memory.pinned} cacheRetiredPinnedBytes=${memory.retiredPinned} " +
                    "cacheDeferredRetiredBytesTotal=${memory.deferredRetiredBytes} cacheDeferredRetiredEntriesTotal=${memory.deferredRetiredEntries}")
            } catch(error:Throwable) {
                outputFailure=error
                throw error
            } finally {
                val retirement=ArchiveRetirementSteps(outputFailure)
                if (!publishedInitialization) retirement.run{composed.initializationSegment.fill(0)}
                composed.mediaFragments.forEach { if (it !== publishedFragment) retirement.run{it.fill(0)} }
                if (!publishedNative) retirement.run{nativeFragment?.close()}
                retirement.finish()
            }
        } catch (error: Exception) {
            bufferProduction.reset()
            val root = (error as? java.util.concurrent.ExecutionException)?.cause as? Exception ?: error
            if (root is ArchiveWarmupCancelledException) throw root
            if (archivePreparationCancelled(error, root)) throw ArchiveWarmupCancelledException()
            if (error is ProtectedArchiveBackendRequired) throw error
            // Preserve the exact timeline rejection and its non-retryable
            // classification on a load after a seek beyond the preflight span.
            if (root is ArchiveVodMediaException) throw root
            val message = if (root is IllegalArgumentException || root is IllegalStateException)
                app.grandvisor.DiagnosticRedaction.redact(root.message.orEmpty()).take(220)
                else CaptureFailure.from(root).reason
            val retryable = root !is IllegalArgumentException && root !is IllegalStateException && CaptureFailure.from(root).retryable
            throw ArchiveVodMediaException("Archive segment $number: $message", retryable, root)
        }
        } catch(error:Throwable){
            primaryFailure=error
            throw error
        } finally {
            val retirement=ArchiveRetirementSteps(primaryFailure)
            retirement.run{networkCapture?.close()}
            retirement.run{streamedResult?.close()}
            preparedInputs.forEach{input->retirement.run{input?.close()}}
            batches.forEach { batch -> batch.forEach { retirement.run{it.fill(0)} } }
            retirement.run{app.grandvisor.MediaMemoryAccounting.process.record(sourceOwner, app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE, 0L)}
            retirement.finish()
        }
    }

    private data class FetchedFeed(val bytes:ByteArray,val inspected:HevcClearCmafGridComposer.InspectedMedia,
                                   val inspectMs:Long,val prepared:HevcClearCmafGridComposer.PreparedFeed?=null,
                                   val pickerId:Long?=null,val pickerCacheEpoch:Long?=null,
                                   val cached:Boolean,val joined:Boolean,
                                   val networkRead: CameraDecision.NetworkRead?,
                                   val originRead: F1DashFeedCapture.SourceRead?)
    private fun fetch(number: Int, fetchStartedNs: Long, sourceOwner: Any,
                      prepareReference:Boolean=false,networkCapture:ProgressiveNetworkCapture?=null,
                      receipt:app.grandvisor.OptionalGroupReceipt?=null,reuseOnly:Boolean=false,
                      acquisition:app.grandvisor.CameraDecision.Transfer?=null,
                      prefixSupply:PrefixSupply?=null,
                      deferUsage:((Array<FiniteArchiveMetadataReuse.FragmentUsage?>)->Unit)?=null): List<FetchedFeed> {
        val planRTrial=activeDiagnosticTrial()
        val transportPhase=planRTrial?.comparison?.phaseForSource(transportEpoch)
        val lane = if (Thread.currentThread().name == "GrandVisorVodWarm") prefetchFetchers else fetchers
        val fetchEpoch = productionEpoch
        val seek=committedSeek.get()?.takeIf { it.epoch==fetchEpoch && it.number==number }
        // Classification is captured immediately before each new network open.
        // In-flight requests keep their original admission and are never duplicated.
        fun promoted() = receipt?.isPromoted()==true ||
            warmPromoted?.let { it.first==number && it.second==fetchEpoch }==true
        fun speculativeOpen() = lane === prefetchFetchers && !promoted()
        val preparingCamera = cameraGroupBeingPrepared == number
        val coldStartupProbe = lane === fetchers && sourceInputs.size == 1 && !programmeMediaOpened &&
            committedSeek.get() == null && !reuseOnly && planRTrial == null &&
            startupSourceClock?.first?.let {
                it.coldLocalStart && !it.advancing && !it.upcomingCameraChange &&
                    segmentAt(ArchiveTimelineSearch.msToUs(it.positionMs)) == number
            } == true
        if (preparingCamera) actionTrace?.switchTiming?.verifyLaneOrder(sourceInputs.map { it.label })
        val shadowPlan = if (preparingCamera && actionTrace!=null)
            cameraShadowAtArm(number) else null
        fun recoveryPriority() = if (preparingCamera && !programmeMediaOpened)
            app.grandvisor.OriginRecoveryPriority.PREPARATION
        else if (promoted() || (seek != null && productionEpoch == fetchEpoch) ||
            nativeDemand?.let { demand ->
                val age = android.os.SystemClock.elapsedRealtime() - demand.observedMs
                age in 0..2_000L && demand.advancing &&
                    demand.bufferedMs - (age * demand.speed).toLong() <= groups[number].durationUs / 1000L
            } == true) app.grandvisor.OriginRecoveryPriority.PROGRAMME else null
        val retained = mutableListOf<ByteArray>()
        val retainedProofs=mutableListOf<HevcClearCmafGridComposer.PreparedFeed>()
        val aborted = java.util.concurrent.atomic.AtomicBoolean(false)
        val batch = ArchiveFetchBatch<FetchedFeed>(lane, sourceInputs.size)
        var refreshWorkers:(()->Int)?=null
        if (lane === fetchers) {
            val normal = ArchiveNetworkParallelism.measured(nativeBudgetContext,sourceInputs.size)
            val snapshot = cameraDemand.get()?.takeIf { cameraGroupBeingPrepared==number && it.first.upcomingCameraChange }
            if(snapshot!=null && (snapshot.first.programmeBufferMs ?: -1L)>=0 && normal>1){
                refreshWorkers={
                    val latest = cameraDemand.get() ?: snapshot
                    val age=(System.nanoTime()-latest.second)/1_000_000L
                    val busy=app.grandvisor.MediaOriginRecovery.programmeReads.get()
                    val admitted=ArchiveCameraChange.cameraReadLimit(normal,latest.first,age,busy,sourceInputs.size)
                    if (actionTrace!=null && CameraCoordinator.enabled(actionTrace,Candidate.ADMISSION))
                        CameraExperimentPolicy.boundedWorkers(admitted,latest.first,age,busy)
                    else admitted
                }
            }
            lane.corePoolSize=refreshWorkers?.invoke() ?: normal
        }
        val initialWorkers=lane.corePoolSize
        if (refreshWorkers != null && app.grandvisor.DiagnosticLogs.recording) {
            val clock = cameraDemand.get()?.first
            android.util.Log.i("GrandVisorSingleDecoder", "CAMERA_MEDIA_PLAN segment=$number " +
                "feeds=${sourceInputs.size} initialWorkers=$initialWorkers programmeReads=${app.grandvisor.MediaOriginRecovery.programmeReads.get()} " +
                "recentReadMs=${clock?.recentReadMs} reserveMs=${clock?.programmeBufferMs}")
        }
        val fragmentBudget=reuseBudget()
        // A graph without its budget context cannot reuse media yet. That
        // is not evidence of memory pressure on the incumbent graph.
        if (fragmentBudget == 0L && lane === fetchers && nativeBudgetContext != null)
            finiteReuse?.trimFragments()
        // Most useful source bytes arrive on the incumbent lookahead lane.
        // Allow it to fill spare slots only, never evict foreground media.
        // Prefix production consumes the same independently inspected source
        // bytes as whole-parent production. Do not discard an exact picker
        // transfer or replay cache receipt just because a prefix was attempted.
        val sharedSourceEligible = networkCapture == null || planRTrial == null
        val snapshots = pickerPreparationEligible && finiteReuse?.snapshotsEnabled() == true &&
            sharedSourceEligible && transportAttempt == null
        val cacheTicket=if(fragmentBudget>0L && (lane===fetchers || snapshots)) finiteReuse?.fragmentTicket() else null
        val transfers = if (fragmentBudget > 0L && adaptiveVideoEligible && sharedSourceEligible &&
            transportAttempt == null) finiteReuse?.activeTransfers() else null
        val sharedReads = BooleanArray(sourceInputs.size)
        val cacheHits=BooleanArray(sourceInputs.size)
        val receipts=if (snapshots) arrayOfNulls<FiniteArchiveMetadataReuse.FragmentUsage>(sourceInputs.size) else null
        val queueMs = LongArray(sourceInputs.size)
        val readMs = LongArray(sourceInputs.size)
        val transportMs = LongArray(sourceInputs.size)
        val readBytes = IntArray(sourceInputs.size)
        try {
        checkOpen()
        if (ArchiveFetchDeadline.remainingNs(fetchStartedNs, System.nanoTime()) == 0L)
            throw java.util.concurrent.TimeoutException("Archive fetch deadline expired during admission")
        lane.purge()
        android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_FETCH_ADMISSION segment=$number " +
            "worker=${if (lane === prefetchFetchers) "PREFETCH" else "PLAYBACK"} " +
            "waitMs=${(System.nanoTime() - fetchStartedNs) / 1_000_000L} queued=${lane.queue.size} active=${lane.activeCount}")
        checkTimelineGroup(number, timelineAnchor, "LOAD")
        val discontinuities = sourceInputs.mapIndexed { i, input ->
            val segment = sourceUnit(number, i)
            input.playlist.discontinuitySequence + segment.relativeDiscontinuitySequence
        }
        val localLanes = if (cameraGroupBeingPrepared==number && snapshots && fragmentBudget>0)
            cameraKeys(number)?.let { finiteReuse?.prioritizeCamera(it,fragmentBudget,fragmentNetworkScope()) }
                .orEmpty() else emptySet()
        val incumbent = cameraDemand.get()?.first?.incumbentLabels.orEmpty()
        val incoming = if (cameraGroupBeingPrepared == number && incumbent.isNotEmpty())
            sourceInputs.indices.filterTo(mutableSetOf()) { sourceInputs[it].label !in incumbent }
        else emptySet()
        val order=if(planRTrial?.profile==app.grandvisor.PlanRProductionProfile.SOURCE_ORDER)sourceInputs.indices.toList() else fetchOrder.order(
            LongArray(sourceInputs.size){i->sourceUnit(number, i).byteRangeLength},
            IntArray(sourceInputs.size){i->sourceInputs[i].format?.bitrate?:0},groups[number].durationUs,localLanes,incoming)
        fun loadSource(i: Int, enqueuedNs: Long, residentOnly: Boolean): FetchedFeed? {
            val input=sourceInputs[i]
            queueMs[i] = (System.nanoTime() - enqueuedNs) / 1_000_000L
            checkOpen()
            val segment = sourceUnit(number, i)
            require(!segment.hasGapTag && segment.fullSegmentEncryptionKeyUri == null) { "Unsupported HLS gap or full-segment encryption" }
            val map = requireNotNull(segment.initializationSegment) { "Archive segment has no CMAF map" }
            require(map.fullSegmentEncryptionKeyUri == null) { "Encrypted HLS initialization is unsupported" }
            val expected = input.initializationMap
            if (map.url != expected.url || map.byteRangeOffset != expected.byteRangeOffset ||
                map.byteRangeLength != expected.byteRangeLength) {
                // A producer may rotate the EXT-X-MAP URI across a VOD discontinuity without
                // changing its bytes. Allow only exact equality with our validated init.
                val identity = "$i:${map.url}:${map.byteRangeOffset}:${map.byteRangeLength}"
                if (!compatibleMaps.contains(identity)) {
                    if (residentOnly) return null
                    if (reuseOnly && cameraPriorIndex?.group==number) throw IOException("Camera initialization changed")
                    if (reuseOnly) throw ArchiveWarmupCancelledException()
                    val alternate = reader.read(UriUtil.resolveToUri(input.playlist.baseUri, map.url),
                        2 * 1024 * 1024, map.byteRangeOffset, map.byteRangeLength,
                        speculative = speculativeOpen(), optionalReceipt = receipt,
                        recoveryPriority = recoveryPriority(), programmeSegmentGroup = true).bytes
                    try {
                        sourceInitialization.read { inits ->
                            require(alternate.contentEquals(inits[i])) {
                                "Archive initialization changed at segment $number; a new decoder period is required"
                            }
                        }
                        checkOpen()
                        compatibleMaps.add(identity)
                    } finally { alternate.fill(0) }
                }
            }
            val uri=UriUtil.resolveToUri(input.playlist.baseUri,segment.url)
            val reuseKey=if(fragmentBudget>0L) fragmentKey(i,segment,uri,discontinuities[i]) else null
            val readStarted = System.nanoTime()
            val network = if (reuseKey != null) fragmentNetworkScope() else null
            val candidate = cameraGroupBeingPrepared == number
            val scopedRead = residentOnly || candidate || coldStartupProbe || seek?.rewindFromUs != null
            var hit=reuseKey?.let { finiteReuse?.fragmentHit(it,fragmentBudget,network,
                optional=seek==null && speculativeOpen(),rewindFromUs=seek?.rewindFromUs,
                requireNetworkScope = scopedRead) }
            // The cache lookup is the proof. A hint can race eviction or a
            // scope change. In that case only the bounded network lane can
            // join a flight or start a new read for this source.
            if (residentOnly && hit == null) return null
            // Only an exact foreground camera candidate can subscribe. A
            // rolling replay often targets an unread IDR inside this parent,
            // so derive the wait from the live cuts, not a fixed 160 ms.
            var pickerDelivery: PickerFragmentTransfer.Delivery? = null
            if (candidate && hit == null && reuseKey != null && network != null && !reuseOnly &&
                cacheTicket != null && transfers != null && input.playlist.hasProgramDateTime && finiteReuse?.selectedReads != null) {
                val source = PickerFragmentTransfer.Source(reuseKey,network,input.label,
                    input.format?.height ?: 0,input.playlist.baseUri,
                    input.playlist.startTimeUs + segment.relativeStartTimeUs)
                val read = finiteReuse.pickerTransfer(source,cacheTicket)
                if (read != null) {
                    fun current() = !closed && !aborted.get() && !Thread.currentThread().isInterrupted &&
                        productionEpoch == fetchEpoch && cameraGroupBeingPrepared == number &&
                        network == fragmentNetworkScope() && finiteReuse.fragmentTicket() == cacheTicket
                    pickerDelivery = read.take(fragmentBudget) {
                        val sample = cameraDemand.get()
                        if (sample == null || !current()) 0L else PickerFragmentTransfer.waitMs(
                            sample.first,(System.nanoTime()-sample.second)/1_000_000L,
                            groups[number].startUs,groups[number].durationUs)
                    }
                    if (!current()) {
                        pickerDelivery?.bytes?.fill(0)
                        throw IOException("Picker transfer invalidated")
                    }
                    // The picker may have finished between the initial cache
                    // miss and subscription. Recover its ordinary one-shot entry.
                    if (pickerDelivery == null) hit = finiteReuse.fragmentHit(reuseKey,fragmentBudget,network,
                        requireNetworkScope = true)
                    if (app.grandvisor.DiagnosticLogs.recording)
                        android.util.Log.i("GrandVisorSingleDecoder","CAMERA_PICKER_TRANSFER group=$number lane=$i " +
                            "result=${when { pickerDelivery != null -> "JOINED"; hit != null -> "CACHE"; else -> "FALLBACK" }} " +
                            "elapsedMs=${(System.nanoTime()-readStarted)/1_000_000L} bytes=${pickerDelivery?.bytes?.size ?: hit?.bytes?.size ?: 0}")
                }
            }
            val key = if (hit == null && pickerDelivery == null && transfers != null && reuseKey != null && network != null &&
                input.playlist.hasProgramDateTime) ArchiveFragmentFlights.Key(
                    reuseKey, network, input.label, input.playlist.startTimeUs + segment.relativeStartTimeUs)
                else null
            // Only the replacement may wait. Programme demand is always independent
            // and keeps its original priority, cancellation and reader ownership.
            // The picker can arrive while this batch waits on earlier
            // cameras. Do not start another speculative network transfer
            // after a switch pause. Already-open transfers can still finish.
            if (!reuseOnly && !candidate && hit==null && speculativeOpen() && seek == null &&
                (optionalDeferred() || activeCandidateReads.get() > 0) &&
                ArchiveCameraChange.spareLookahead(nativeDemand,android.os.SystemClock.elapsedRealtime()))
                throw ArchiveWarmupCancelledException()
            // A proof-only subscriber gets a bounded head start. The producer
            // remains independently owned by the playing graph. A miss cannot
            // open a network read until regular foreground demand takes over.
            var earlyFlight: FiniteArchiveMetadataReuse.FragmentUsage? = null
            val group = groups[number]
            fun available(completing: Boolean): Long {
                val sample = cameraDemand.get() ?: return 0L
                if (closed || aborted.get() || productionEpoch != fetchEpoch || Thread.currentThread().isInterrupted ||
                    cameraGroupBeingPrepared != number || network != fragmentNetworkScope() ||
                    transfers !== finiteReuse?.activeTransfers() || cacheTicket != finiteReuse?.fragmentTicket()) return 0L
                return PickerFragmentTransfer.waitMs(sample.first, (System.nanoTime() - sample.second) / 1_000_000L,
                    group.startUs, group.durationUs, completing)
            }
            val runway: (() -> Long)? = if (!candidate || reuseOnly ||
                cameraDemand.get()?.first?.programmeBufferMs == null) null else ({ available(false) })
            val completion: (() -> Long)? = if (runway == null) null else ({ available(true) })
            val joinBudget = when {
                key == null || hit != null || pickerDelivery != null -> 0L
                // If a local predecessor lost its cache entry, do not spend
                // the proof window waiting for an unrelated network reader.
                reuseOnly && cameraPriorIndex?.group == number -> 0L
                reuseOnly -> 1_200L
                candidate -> runway?.invoke() ?: ArchiveCameraChange.preparationMs(group.durationUs, 1f)
                seek?.rewindFromUs != null -> ArchiveBufferPolicy.REWIND_JOIN_MS
                else -> 0L
            }
            val progressiveFeed=networkCapture?.feed(i)
            val receiver = if (key != null && hit == null && pickerDelivery == null &&
                (joinBudget > 0L || (completion?.invoke() ?: 0L) > 0L))
                if (candidate) transfers?.successor(key, fragmentBudget) else transfers?.join(key, fragmentBudget)
            else null
            val startupReceiver = if (coldStartupProbe && key != null && receiver == null)
                transfers?.joinColdProgramme(key, fragmentBudget, System.nanoTime()) else null
            fun startupCurrent() = !closed && !aborted.get() && !Thread.currentThread().isInterrupted &&
                productionEpoch == fetchEpoch && committedSeek.get() == null && !programmeMediaOpened &&
                network == fragmentNetworkScope() && transfers === finiteReuse?.activeTransfers() &&
                cacheTicket == finiteReuse?.fragmentTicket()
            val startupBytes = startupReceiver?.takeStartup(::startupCurrent) { earlyFlight = it }
            if (startupReceiver != null && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_COLD_PROGRAMME_JOIN group=$number " +
                    "result=${if (startupBytes == null) "FALLBACK" else "VALIDATED"}")
            val joined = pickerDelivery?.bytes ?: startupBytes ?: receiver?.takeIndexed(joinBudget, runway,
                progressiveFeed.takeIf { networkCapture?.indexed == true }, completion) { earlyFlight = it }
            if (receiver != null && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("GrandVisorSingleDecoder", "CAMERA_EXACT_JOIN group=$number lane=$i " +
                    "budgetMs=$joinBudget elapsedMs=${(System.nanoTime() - readStarted)/1_000_000L} " +
                    "result=${if (joined == null) "FALLBACK" else "VALIDATED"}")
            // The producer stores before withdrawing its flight. If it
            // finished between lookup and subscription, recover that exact
            // entry before starting a second transfer for the same segment.
            if ((candidate || coldStartupProbe || joinBudget > 0L) && key != null && hit == null && joined == null &&
                finiteReuse?.hasCameraFragments(listOf(key.media), fragmentBudget, key.network) == true) {
                hit = finiteReuse.fragmentHit(key.media, fragmentBudget, key.network,
                    optional = seek == null && speculativeOpen(), rewindFromUs = seek?.rewindFromUs,
                    requireNetworkScope = true)
            }
            if (reuseOnly && hit == null && joined == null) {
                if (candidate) throw IOException("Earlier camera input evicted")
                throw ArchiveWarmupCancelledException()
            }
            if (joined != null && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("GrandVisorSingleDecoder", "CAMERA_JOINED_TRANSFER group=$number lane=$i bytes=${joined.size}")
            if (coldStartupProbe && (hit != null || startupBytes != null) && !startupCurrent() ||
                (residentOnly || reuseOnly || joined != null || (key != null && candidate)) &&
                (closed || aborted.get() || Thread.currentThread().isInterrupted ||
                    network != fragmentNetworkScope() || transfers !== finiteReuse?.activeTransfers() ||
                    residentOnly && cacheTicket != finiteReuse?.fragmentTicket() ||
                    productionEpoch != fetchEpoch || (reuseOnly && committedSeek.get() != null))) {
                hit?.bytes?.fill(0)
                joined?.fill(0)
                throw IOException("Camera transfer invalidated")
            }
            if (candidate && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("GrandVisorSingleDecoder","CAMERA_WINDOW group=$number lane=$i cameraHash=${input.label.hashCode()} " +
                    "startUs=${segment.relativeStartTimeUs} durationUs=${segment.durationUs} " +
                    "origin=${when { pickerDelivery!=null || hit?.pickerId!=null -> "PICKER"; hit!=null -> "CACHE"; joined!=null -> "SHARED"; else -> "NETWORK" }}")
            sharedReads[i] = joined != null
            val cachedSource=hit?.bytes ?: joined
            prefixSupply?.origin(i, hit != null, joined != null)
            // A superseding selection may subscribe while this exact candidate
            // is still downloading. Only the validated producer publishes.
            val publisher = if (key != null && joined == null && hit == null) transfers?.publish(key) else null
            val timing = if (candidate) actionTrace?.switchTiming else null
            val switchRead = if (cachedSource == null)
                timing?.Read(app.grandvisor.A4SwitchTiming.Role.VIDEO,number,i,queueMs[i]) else null
            if (switchRead != null) {
                if (reuseKey != null) switchRead.history = finiteReuse?.bodyHistory(reuseKey.body())
                actionTrace?.id?.let { prefixSupply?.bindNetworkRead(i, it, number, switchRead) }
            }
            var delegatedRead = false
            var originRead: F1DashFeedCapture.SourceRead? = null
            val response = try {
                if (cachedSource == null) traceSourceStage(app.grandvisor.PlanAActionTrace.Stage.BODY,
                    number, fetchEpoch, i) {
                    val startNs = System.nanoTime()
                    val concurrent = activeSourceReads.incrementAndGet()
                    val cameras = if (candidate) activeCandidateReads.incrementAndGet() else activeCandidateReads.get()
                    var outcome = "INTERRUPTED"
                    var received = 0
                    val optionalAtOpen=speculativeOpen()
                    try {
                        val priority = recoveryPriority()
                        fun readBody(cancelled: () -> Boolean) = reader.read(
                            uri,8*1024*1024,segment.byteRangeOffset,segment.byteRangeLength,
                            speculative=optionalAtOpen, cacheMetadata=publisher!=null || (reuseKey!=null && cacheTicket!=null),
                            validateClearFraming=true,progressive=progressiveFeed,trackClearMemory=planRTrial==null,
                            optionalReceipt=receipt,recoveryPriority=priority,programmeSegmentGroup=true,
                            switchRead=switchRead,clearFlight=publisher,playbackReadCancelled=cancelled)
                        // Only a foreground clear replacement with no borrowed
                        // parser buffer can outlive this batch. Keep programme,
                        // prefetch and native observer ownership unchanged.
                        val body = if (publisher != null && candidate && lane === fetchers && !optionalAtOpen &&
                            receipt == null && progressiveFeed == null && planRTrial == null && cacheTicket != null &&
                            finiteReuse != null && transfers != null && network != null && snapshots) {
                            val init = validatedInitializations[i]
                            fun authorized() = network == fragmentNetworkScope() &&
                                transfers === finiteReuse.activeTransfers() && cacheTicket == finiteReuse.fragmentTicket() &&
                                ArchiveFetchDeadline.remainingNs(fetchStartedNs,System.nanoTime()) > 0L
                            delegatedRead = true
                            publisher.readForSubscribers(
                                authority = ::authorized,
                                ownerCurrent = { !aborted.get() && !closed && productionEpoch == fetchEpoch },
                                load = ::readBody,
                                deliverDetached = detached@{ response ->
                                    val until = if (response.metadataTtlMs > 0L) response.metadataExpiresAtMs
                                        else response.clearMediaUntilMs
                                    if (response.uri != uri || until <= android.os.SystemClock.elapsedRealtime())
                                        return@detached
                                    // This immutable report survives the old initialization
                                    // backing. Never access its retired source arrays.
                                    val report = CmafBoxInspector.inspect(response.bytes, priorInitialization = init)
                                    val fragment = report.fragments.singleOrNull() ?: return@detached
                                    if (report.errors.isEmpty() && report.tracks.none { it.encrypted } &&
                                        !fragment.sampleEncryptionBoxPresent && !fragment.sampleAuxiliarySizesPresent &&
                                        !fragment.sampleAuxiliaryOffsetsPresent && !fragment.sampleGroupEncryptionPresent &&
                                        fragment.timingComplete && fragment.sampleTimings.firstOrNull()?.sampleFlags
                                            ?.let { it and 0x10000L == 0L } == true &&
                                        !Thread.currentThread().isInterrupted && authorized() &&
                                        until > android.os.SystemClock.elapsedRealtime()) {
                                        publisher.finish(response.bytes, response.metadataFreshness,
                                            fragmentNetworkScope(), switchRead?.foregroundReceipt(cacheTicket,response.bytes.size), until)
                                    }
                                },
                                discard = { response ->
                                    response.bytes.fill(0)
                                    response.closeCharge()
                                })
                        } else readBody { aborted.get() || closed }
                        received = body.bytes.size
                        if (body.coalescedCopyBytes == 0L && body.uri == uri) body.observedRequest?.let {
                            originRead = F1DashFeedCapture.SourceRead(i, it, received, startNs, System.nanoTime(),
                                protocol = app.grandvisor.ManifestProtocol.HLS)
                        }
                        if (body.coalescedCopyBytes==0L)
                            transportMs[i]=(System.nanoTime()-startNs)/1_000_000L
                        outcome = "COMPLETE"
                        body
                    } catch (e: Throwable) {
                        outcome = e.javaClass.simpleName
                        throw e
                    } finally {
                        if (candidate) activeCandidateReads.decrementAndGet()
                        activeSourceReads.decrementAndGet()
                        if (app.grandvisor.DiagnosticLogs.recording) {
                            val us = ((System.nanoTime() - startNs) / 1000L).coerceAtLeast(1L)
                            android.util.Log.i("GrandVisorSingleDecoder",
                                "CAMERA_TRANSFER group=$number lane=$i candidate=$candidate optional=$optionalAtOpen auxiliaryLane=${lane!==fetchers} " +
                                "activeAtOpen=$concurrent camerasAtOpen=$cameras elapsedUs=$us bytes=$received " +
                                "kbps=${received * 8000L / us} result=$outcome aborted=${aborted.get()}")
                        }
                    }
                } else null
            } catch (error: Throwable) {
                if (!delegatedRead) publisher?.close()
                throw error
            }
            val bytes=cachedSource?:requireNotNull(response).bytes
            val inspectionOwner=Any()
            var published=false
            var proof:HevcClearCmafGridComposer.PreparedFeed?=null
            var workerFailure:Throwable?=null
            try {
            if(response?.transferCharge(inspectionOwner)!=true)
                app.grandvisor.MediaMemoryAccounting.process.record(inspectionOwner,
                    app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,bytes.size.toLong())
            val freshUntil=response?.metadataExpiresAtMs?:0L
            cacheHits[i]=hit!=null
            if (receipts!=null) receipts[i]=hit?.usage ?: earlyFlight
            readMs[i] = (System.nanoTime() - readStarted) / 1_000_000L
            readBytes[i] = bytes.size
            if (cachedSource != null) timing?.reused(number,i,queueMs[i],readMs[i],bytes.size,joined != null,
                early = (hit?.usage ?: earlyFlight)?.early)
            if(response!=null){
                httpCoalescedBytes.addAndGet(response.coalescedCopyBytes)
                fetchOrder.observe(i,bytes.size,transportMs[i])
                if (cacheTicket!=null && network!=null && network==fragmentNetworkScope() &&
                    response.coalescedCopyBytes==0L && uri.scheme=="https" && uri.userInfo==null)
                    uri.encodedAuthority?.let { origin ->
                        finiteReuse?.runway(cacheTicket)?.observe(origin,network,bytes.size,
                            transportMs[i],android.os.SystemClock.elapsedRealtime())
                    }
            }
            // The worker owns these bytes until inspection and admission
            // finish. Cancellation may wipe retained peers but never this
            // worker's still-inspected array.
                if(aborted.get()||closed||Thread.currentThread().isInterrupted)throw IOException("Archive session closed")
                val inspectStart=System.nanoTime()
                val inspected=traceSourceStage(app.grandvisor.PlanAActionTrace.Stage.INSPECTION, number, fetchEpoch, i) {
                    HevcClearCmafGridComposer.InspectedMedia.inspect(bytes,validatedInitializations[i])
                }
                val report=inspected.reportFor(bytes,validatedInitializations[i])
                require(report.errors.isEmpty()&&report.fragments.size==1){"Invalid source CMAF fragment"}
                val f=report.fragments.single()
                HevcArchiveTrace.emit("SOURCE_FRAGMENT") {
                    "atlas=$atlasDiagnosticSession epoch=$fetchEpoch group=$number lane=$i feed=${input.label.hashCode()} " +
                        "readId=${response?.diagnosticReadId} cacheHit=${hit != null} joined=${joined != null} " +
                        "startUs=${segment.relativeStartTimeUs} durationUs=${segment.durationUs} bytes=${bytes.size} " +
                        "boxes=${HevcArchiveTrace.boxes(report)} ${HevcArchiveTrace.fragment(f)}"
                }
                if (response != null && "sidx" in report.topLevelBoxes && report.tracks.none { it.encrypted } &&
                    !f.sampleEncryptionBoxPresent && !f.sampleAuxiliarySizesPresent &&
                    !f.sampleAuxiliaryOffsetsPresent && !f.sampleGroupEncryptionPresent) {
                    HevcArchiveTrace.emit("SIDX") {
                        "atlas=$atlasDiagnosticSession epoch=$fetchEpoch group=$number lane=$i " +
                            "readId=${response.diagnosticReadId} ${HevcArchiveTrace.segmentIndex(bytes)}"
                    }
                }
                // Cache bytes enter the progressive owner only after normal
                // independent source inspection, and never count as a read.
                if(cachedSource!=null)progressiveFeed?.cached(bytes,hit?.usage)
                if(reuseKey!=null && response!=null && response.uri==uri &&
                    report.tracks.none{it.encrypted}&&!f.sampleEncryptionBoxPresent&&
                    !f.sampleAuxiliarySizesPresent&&!f.sampleAuxiliaryOffsetsPresent&&
                    !f.sampleGroupEncryptionPresent&&f.timingComplete&&
                    f.sampleTimings.firstOrNull()?.sampleFlags?.let{it and 0x10000L==0L}==true&&
                    !aborted.get()&&!closed&&!Thread.currentThread().isInterrupted){
                    val verified = cacheTicket != null && snapshots && network != null && network == fragmentNetworkScope()
                    val transfer = if (verified && cacheTicket != null) switchRead?.foregroundReceipt(cacheTicket,bytes.size) else null
                    val until = if (response.metadataTtlMs > 0L) freshUntil else response.clearMediaUntilMs
                    if (cacheTicket != null && snapshots && network != null && network == fragmentNetworkScope()) {
                        val optionalStore = speculativeOpen()
                        val stored = until > 0L && finiteReuse?.rememberReplayFragment(reuseKey,bytes,
                            until-android.os.SystemClock.elapsedRealtime(),fragmentBudget,cacheTicket,network,
                            optional=optionalStore,early=transfer,expiresAtMs=until,programme=input.label==clockLabel,positionUs=nativeDemand?.takeIf {
                                it.advancing && android.os.SystemClock.elapsedRealtime()-it.observedMs in 0L..2_000L
                            }?.let { ArchiveTimelineSearch.msToUs(it.positionMs) },
                            committedMainOnly={ !candidate && lane===fetchers && !aborted.get() &&
                                !Thread.currentThread().isInterrupted && mainOnlyCurrent(fetchEpoch) }) == true
                        if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                            "CAMERA_SOURCE_STORE group=$number lane=$i optional=$optionalStore cameraHash=${input.label.hashCode()} startUs=${segment.relativeStartTimeUs} bytes=${bytes.size} " +
                                "freshness=${response.metadataFreshness} stored=$stored auxiliaryLane=${lane!==fetchers} " +
                                "programme=${input.label==clockLabel} promoted=${promoted()}")
                    } else if (!snapshots && cacheTicket != null && lane===fetchers && response.metadataTtlMs > 0L)
                        // Never downgrade a replay read to an unscoped cache
                        // entry when its network vanished or changed in flight.
                        finiteReuse?.rememberFragment(reuseKey,bytes,
                            freshUntil-android.os.SystemClock.elapsedRealtime(),fragmentBudget,cacheTicket)
                    // Stay joinable through the store. A replacement racing
                    // finish can then recover the exact entry on its recheck.
                    // A refused store still permits a live validated handoff.
                    if (publisher != null && !aborted.get() && !closed && !Thread.currentThread().isInterrupted &&
                        productionEpoch == fetchEpoch && transfers === finiteReuse?.activeTransfers() &&
                        (cacheTicket == null || cacheTicket == finiteReuse?.fragmentTicket()) &&
                        until > android.os.SystemClock.elapsedRealtime())
                        publisher.finish(bytes, response.metadataFreshness, fragmentNetworkScope(), transfer, until)
                }
                if(prepareReference&&lane===fetchers){
                    proof=sourceInitialization.read{inits->
                        HevcClearCmafGridComposer.prepareFeed(HevcClearCmafGridComposer.Feed(
                            inits[i],listOf(bytes),input.label,validatedInitializations[i],listOf(inspected)),i)
                    }
                }
                val inspectMs=(System.nanoTime()-inspectStart)/1_000_000L
                synchronized(retained) {
                    if (aborted.get() || closed || Thread.currentThread().isInterrupted)
                        throw IOException("Archive session closed")
                    retained += bytes
                    proof?.let{retainedProofs.add(it)}
                    // Charge actual fetched arrays until compose consumes or transfers them.
                    app.grandvisor.MediaMemoryAccounting.process.transfer(inspectionOwner,sourceOwner,
                        app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,bytes.size.toLong())
                    published=true
                }
                if (productionEpoch==fetchEpoch && !aborted.get() && !closed) {
                    if (prefixSupply != null) prefixSupply.deliver(i,cacheHits[i],sharedReads[i],readBytes[i])
                    else acquisition?.received(i,cacheHits[i],sharedReads[i],readBytes[i])
                }
                val networkRead = if (response?.coalescedCopyBytes == 0L && !cacheHits[i] && !sharedReads[i]) {
                    actionTrace?.id?.let { intent ->
                        switchRead?.completedNetworkRequest(bytes.size)?.let { request ->
                            CameraDecision.NetworkRead(intent, number, i, request, bytes.size)
                        }
                    }
                } else null
                return FetchedFeed(bytes,inspected,inspectMs,proof,pickerDelivery?.pickerId ?: hit?.pickerId,
                    pickerDelivery?.epoch ?: hit?.cacheEpoch,cacheHits[i],sharedReads[i],networkRead,originRead)
            } catch(error:Throwable) {
                workerFailure=error
                throw error
            } finally {
                val retirement=ArchiveRetirementSteps(workerFailure)
                retirement.run { publisher?.close() }
                if(!published){
                    retirement.run{progressiveFeed?.decline()}
                    retirement.run{proof?.close()}
                    retirement.run{bytes.fill(0)}
                }
                retirement.run{response?.closeCharge()}
                retirement.run{app.grandvisor.MediaMemoryAccounting.process.record(inspectionOwner,
                    app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,0L)}
                retirement.finish()
            }
        }
            // Submit missing inputs in the normal order. Inspect the
            // retained lanes on this existing preparation worker while the
            // socket runs. Opening even one extra request here is forbidden.
            val inspectResident = preparingCamera && lane === fetchers && planRTrial == null && !reuseOnly &&
                seek == null && localLanes.isNotEmpty() && localLanes.size < sourceInputs.size &&
                initialWorkers < sourceInputs.size
            var inlineCacheHits = 0
            for (i in order) {
                val enqueuedNs = System.nanoTime()
                val local = if (inspectResident && i in localLanes &&
                    ArchiveFetchDeadline.remainingNs(fetchStartedNs,enqueuedNs) > 0L)
                    loadSource(i,enqueuedNs,residentOnly=true) else null
                if (local == null) batch.submit(i) {
                    checkNotNull(loadSource(i,enqueuedNs,residentOnly=false))
                } else {
                    inlineCacheHits++
                    batch.completeLocal(i,local)
                }
            }
            if (lane===fetchers && seek?.successor!=null) warmSeekSuccessor(seek)
            val result = try {
                val refresh = refreshWorkers
                val remaining = { ArchiveFetchDeadline.remainingNs(fetchStartedNs,System.nanoTime()) }
                if (refresh != null && acquisition != null && watchingCameraBatch.compareAndSet(null, batch)) {
                    try { batch.awaitChanges(refresh, remaining) }
                    finally { watchingCameraBatch.compareAndSet(batch, null) }
                } else batch.awaitAll(refresh, remaining)
            } catch (timeout:java.util.concurrent.TimeoutException) {
                android.util.Log.w("GrandVisorSingleDecoder","ARCHIVE_VOD_FETCH_TIMEOUT segment=$number " +
                    "groupTimeoutMs=${ArchiveFetchDeadline.GROUP_TIMEOUT_MS} worker=${if(lane===prefetchFetchers)"PREFETCH" else "PLAYBACK"}")
                throw timeout
            }
            checkOpen()
            if (productionEpoch==fetchEpoch && deferUsage!=null && receipts!=null && receipts.any { it != null }) {
                deferUsage(receipts)
            } else if (productionEpoch==fetchEpoch && (seek!=null || !speculativeOpen())) {
                if (receipts!=null && receipts.any { it != null }) finiteReuse?.consumedSources(receipts)
                if (seek!=null && app.grandvisor.DiagnosticLogs.recording) {
                    val hits=cacheHits.count { it }
                    val joined=sharedReads.count { it }
                    val fromCache=readBytes.indices.sumOf { if (cacheHits[it]) readBytes[it].toLong() else 0L }
                    android.util.Log.i("GrandVisorSingleDecoder",
                        "CAMERA_SEEK_SOURCE atlas=$atlasDiagnosticSession epoch=$fetchEpoch segment=$number " +
                        "rewind=${seek.rewindFromUs!=null} cacheHits=$hits joined=$joined " +
                        "networkReads=${readBytes.size-hits-joined} cacheBytes=$fromCache scope=INSPECTED_INPUTS")
                }
            }
            if (adaptiveVideoEligible) {
                var slowest = 0L
                for (i in readMs.indices) if (!cacheHits[i] && !sharedReads[i])
                    slowest = maxOf(slowest, transportMs[i])
                if (slowest > 0) lastColdRead = ObservedRead(System.nanoTime(), slowest)
            }
            // Future.get publishes each worker's scalar timings. No URLs or headers.
            if (shadowPlan!=null && productionEpoch==fetchEpoch) for (i in readBytes.indices)
                CameraCoordinator.received(shadowPlan,i,cacheHits[i],sharedReads[i],readBytes[i],queueMs[i],readMs[i])
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                "ARCHIVE_VOD_FETCH_DETAIL segment=$number worker=${if (lane === prefetchFetchers) "PREFETCH" else "PLAYBACK"} " +
                    "feedQueueMs=${queueMs.joinToString(",")} feedReadMs=${readMs.joinToString(",")} transportMs=${transportMs.joinToString(",")} " +
                    "feedBytes=${readBytes.joinToString(",")} sourceCacheHits=${cacheHits.count{it}} sourceJoinedReads=${sharedReads.count{it}} inlineCacheHits=$inlineCacheHits sourceReuseBudget=$fragmentBudget ${finiteReuse?.sourceStats().orEmpty()} workers=${lane.corePoolSize} initialWorkers=$initialWorkers submitOrder=${order.joinToString(",")} feedOrder=SOURCE_INDEX " +
                    "groupElapsedMs=${(System.nanoTime() - fetchStartedNs) / 1_000_000L}")
            if (transportPhase != null) transportAttempt?.group(transportPhase,number,lane.corePoolSize,order.toList(),
                cacheHits.count{it},lane===fetchers,queueMs,readMs,System.nanoTime()-fetchStartedNs)
            planRTrial?.group(cacheHits.count{it})
            return result
        } catch (error: Throwable) {
            // Future.get clears the interrupt flag before throwing InterruptedException.
            // Restore it so cancelled warm producers cannot publish stale media.
            if (error is InterruptedException) Thread.currentThread().interrupt()
            aborted.set(true)
            val retirement=ArchiveRetirementSteps(error)
            retirement.run{batch.cancel()}
            retirement.run{networkCapture?.close()}
            // A cancelled Future may complete before its reader exits.
            // Wait only inside the remaining original group deadline, with a
            // short ceiling and no wait at all for interrupted callers.
            retirement.run{
                val drained=batch.awaitWorkerExit(minOf(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(250),
                    ArchiveFetchDeadline.remainingNs(fetchStartedNs,System.nanoTime())))
                if (!drained && cameraGroupBeingPrepared == number)
                    retiringCameraBatch.compareAndSet(null, batch)
                if(app.grandvisor.DiagnosticLogs.recording)android.util.Log.i("GrandVisorSingleDecoder",
                    "A2_ARCHIVE_FETCH_DRAIN segment=$number workerExit=$drained outstanding=${batch.outstandingWorkers()} providerClose=SEPARATE_EVIDENCE")
            }
            synchronized(retained) {
                retainedProofs.forEach{proof->retirement.run{proof.close()}}
                retainedProofs.clear()
                retained.forEach { retirement.run{it.fill(0)} }
                retained.clear()
                retirement.run{app.grandvisor.MediaMemoryAccounting.process.record(sourceOwner,
                    app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE, 0L)}
            }
            retirement.finish()
            throw error
        }
    }

    private fun randomAccess(bytes: List<ByteArray>): Boolean = sourceInputs.indices.all { i ->
        val first = CmafBoxInspector.inspect(bytes[i], validatedInitializations[i]).fragments.single()
        first.sampleTimings.first().sampleFlags?.let { (it and 0x00010000L) == 0L } == true
    }

    // Preflight and local DASH previously built the same immutable manifest.
    private var manifestBacking: HeapFragmentLease? = null
    fun manifest(): ByteArray = synchronized(cacheLock) {
        checkOpen(); manifestOwner().copyBytes()
    }
    private fun manifestLease(): ArchiveFragmentLease = synchronized(cacheLock) {
        checkOpen(); ArchiveFragmentLease.shared(manifestOwner())
    }
    private fun manifestOwner(cameraEdit: Boolean = false): HeapFragmentLease {
        manifestBacking?.let { return it }
        val pto = requireNotNull(presentationOffsetTicks) { "Archive session is not prepared" }
        val segments = if (cameraEdit && adaptiveVideoEligible) {
            cameraSegmentTemplate(groups.size, timescale, pto,
                { scaleUs(groups[it].startUs, timescale) },
                { scaleUs(groups[it].durationUs, timescale) })
        } else {
            val timeline = groups.joinToString("") { "<S t=\"${pto + scaleUs(it.startUs, timescale)}\" d=\"${scaleUs(it.durationUs, timescale)}\"/>" }
            val urls = groups.indices.joinToString("") { "<SegmentURL media=\"s-$it.m4s\"/>" }
            """<SegmentList timescale="$timescale" presentationTimeOffset="$pto" startNumber="0"><Initialization sourceURL="init.mp4"/><SegmentTimeline>$timeline</SegmentTimeline>$urls</SegmentList>"""
        }
        val duration = java.math.BigDecimal.valueOf(durationUs, 6).stripTrailingZeros().toPlainString()
        // Preserve the verified HLS epoch as presentation metadata. Media3 intentionally leaves
        // static DASH windowStartTimeMs unset; FeedPlayer uses archiveStartTimeMs for overlays.
        val epoch = archiveStartTimeMs?.let { " availabilityStartTime=\"${java.time.Instant.ofEpochMilli(it)}\"" }.orEmpty()
        val bytes = """<?xml version="1.0" encoding="UTF-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" minBufferTime="PT1S" mediaPresentationDuration="PT${duration}S"$epoch>
<Period id="archive-grid" start="PT0S" duration="PT${duration}S"><AdaptationSet contentType="video" mimeType="video/mp4" segmentAlignment="true">
<Representation id="${codecFormatId}" codecs="${codecString()}" width="$width" height="$height" bandwidth="${sourceInputs.sumOf { it.format?.bitrate?.coerceAtLeast(0) ?: 0 }.coerceAtLeast(1)}">
$segments
</Representation></AdaptationSet></Period></MPD>""".toByteArray()
        return HeapFragmentLease.take(bytes).also { manifestBacking = it }
    }

    fun hlsPlaylist(): String = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MEDIA-SEQUENCE:0\n")
        append("#EXT-X-TARGETDURATION:${kotlin.math.ceil(groups.maxOf { it.durationUs } / 1_000_000.0).toInt()}\n")
        append("#EXT-X-MAP:URI=\"init.mp4\"\n")
        archiveStartTimeMs?.let { append("#EXT-X-PROGRAM-DATE-TIME:${java.time.Instant.ofEpochMilli(it)}\n") }
        groups.forEachIndexed { i, group -> append("#EXTINF:${java.math.BigDecimal.valueOf(group.durationUs, 6).toPlainString()},\ns-$i.m4s\n") }
        append("#EXT-X-ENDLIST\n")
    }

    fun codecString(): String {
        val bytes = initialization()
        try {
            val c = requireNotNull(CmafBoxInspector.inspect(bytes).tracks.single().hevcConfiguration)
            val compatibility = java.lang.Integer.toHexString(java.lang.Integer.reverse(c.compatibilityFlags.toInt())).uppercase()
            val space = listOf("", "A", "B", "C")[c.profileSpace]
            val constraints = (0..5).map { ((c.constraintIndicatorFlags ushr ((5 - it) * 8)) and 255).toInt() }.toMutableList()
            while (constraints.isNotEmpty() && constraints.last() == 0) constraints.removeAt(constraints.lastIndex)
            return "hvc1.$space${c.profileIdc}.$compatibility.${if (c.tierFlag) "H" else "L"}${c.levelIdc}" +
                constraints.joinToString("") { ".%02X".format(it) }
        } finally { bytes.fill(0) }
    }

    // One diagnostic candidate per owned clear session. Keep offsets and
    // dependency decisions only. The two immutable leases and the virtual
    // moof must still be the same objects. Never pin a media allocation.
    private class PriorInspection(
        val epoch: Long, val delivery: Long, body: Any, init: Any, part: ArchiveGop,
        val words: IntArray
    ) {
        private val storage = java.lang.ref.WeakReference(body)
        private val header = java.lang.ref.WeakReference(init)
        private val piece = java.lang.ref.WeakReference(part)
        fun matches(body: Any, init: Any, part: ArchiveGop) =
            storage.get() === body && header.get() === init && piece.get() === part
    }
    private var priorInspection: PriorInspection? = null

    internal fun inspectPrevious(epoch: Long, part: ArchiveGop, lease: ArchiveFragmentLease,
                                 fragment: ByteArray, request: app.grandvisor.CatchUpRequest): Pair<ByteArray,HevcCatchUpProof.Proof> {
        val enabled = CameraCoordinator.permitted(actionTrace,Candidate.REUSE)
        val body = lease.storageIdentity
        val initIdentity: Any
        val delivery: Long
        val init: ByteArray
        val hit = synchronized(cacheLock) {
            checkOpen()
            check(epoch == productionEpoch && committedSeek.get() == null && fragment.size == part.size)
            val source = requireNotNull(initialization)
            initIdentity = source.storageIdentity
            delivery = localDeliveryEpoch
            init = source.copyBytes()
            priorInspection?.takeIf { enabled && it.epoch == epoch && it.delivery == delivery &&
                it.matches(body,initIdentity,part) }
        }
        val start = System.nanoTime()
        // Recheck the word vector and reapply any verified IDR edits to a
        // private copy. Do not cache a reveal choice, queue or clock verdict.
        val reused = hit?.let { HevcCatchUpProof.decodePlan(fragment,95,it.words) }?.takeIf { it.samples != null }
        val proof = reused ?: HevcCatchUpProof.inspect(fragment,95,init) { words ->
            if (enabled && words.size <= 2500) synchronized(cacheLock) {
                if (!closed && epoch == productionEpoch && committedSeek.get() == null &&
                    delivery == localDeliveryEpoch && initialization?.storageIdentity === initIdentity)
                    priorInspection = PriorInspection(epoch,delivery,body,initIdentity,part,words)
            }
        }
        if (app.grandvisor.DiagnosticLogs.recording) request.diagnostic("DEPENDENCY_INDEX",
            "enabled=$enabled reused=${reused != null} inputBytes=${fragment.size} " +
            "nativeInspectionRequested=${if (reused == null) 1 else 0} inspectionNs=${System.nanoTime()-start}")
        return init to proof
    }

    fun initialization(): ByteArray = synchronized(cacheLock) { checkOpen(); requireNotNull(initialization).copyBytes() }

    /** Exact initialization equality with independent owner pins, not a
     * digest approximation or transient pair of full heap copies. */
    internal fun matchesInitialization(other:HevcArchiveVodSession):Boolean {
        val left=synchronized(cacheLock){checkOpen();requireNotNull(initialization).retain()}
        return left.use {
            val right=synchronized(other.cacheLock){other.checkOpen();requireNotNull(other.initialization).retain()}
            right.use { left.matches(right) }
        }
    }

    internal fun probeGroupStartUs(number: Int): Long? = groups.getOrNull(number)?.startUs

    internal fun probeGroupDurationUs(number: Int): Long? = groups.getOrNull(number)?.durationUs

    internal class ProbeSizeException(val bytes: Long, val cap: Long) :
        IOException("Clear replay sample outside probe budget")

    internal fun copyClearProbeVideo(number: Int, file: java.io.File, limit: Long = 32_000_000L) {
        initializationLease().use { init ->
            segmentLease(number).use { media ->
                val bytes = init.size.toLong() + media.size
                if (bytes !in 1L..limit) throw ProbeSizeException(bytes, limit)
                file.outputStream().use { output ->
                    init.writeTo(output,0,init.size)
                    media.writeTo(output,0,media.size)
                }
            }
        }
    }

    internal fun copyProgrammeProbeAudio(programme: String, group: Int, file: java.io.File): Long? {
        checkOpen()
        val uri = audioUris[programme] ?: return null
        if (uri !in stableAudioUris) return null
        val source = groups.getOrNull(group) ?: return null
        val clock = sourceInputs.firstOrNull { it.label == clockLabel }?.playlist ?: return null
        if (!clock.hasProgramDateTime) return null
        val next = groups.getOrNull(group + 1)?.takeIf { it.startUs == source.startUs + source.durationUs }
        return ProgrammeAudioProbeSample.copy(reader, uri, clock.startTimeUs, clock.durationUs, source.startUs,
            source.durationUs + (next?.durationUs ?: 0L), file)
    }

    internal fun initializationLease(): ArchiveFragmentLease = synchronized(cacheLock) {
        checkOpen(); ArchiveFragmentLease.shared(requireNotNull(initialization))
    }

    override fun close() = closeBase(false)

    // Only a source replaced at a published video splice can take this path.
    // The root, Media3 output, programme and surviving external leases stay owned.
    internal fun retirePublishedVideo() = closeBase(true)

    /** Media3 has released its producer. Fence this graph synchronously so
     * the bounded cleanup worker can retire the lease-backed bytes off main. */
    internal fun retireAfterPlayerRelease(cleanup: ArchiveSpliceCleanup = ArchiveSpliceCleanup.process) {
        if (!baseReleased.compareAndSet(false, true)) return
        val children = localVideoSplice.closeExcept(null)
        catchUpRequest = null
        val last = dropOwner()
        val queued = System.nanoTime()
        cleanup.retire { background ->
            val started = System.nanoTime()
            val steps = ArchiveRetirementSteps()
            children.forEach { source -> steps.run { source.close() } }
            if (last) {
                steps.run { shutdown() }
            } else synchronized(cacheLock) {
                steps.run { preparedHandoff.clear() }
                steps.run { recoveryPredecessor.clear() }
            }
            val result = try {
                steps.finish()
                "RETIRED"
            } catch (failure: Exception) {
                android.util.Log.w("GrandVisorSingleDecoder",
                    "ARCHIVE_TERMINAL_CLEANUP_FAILED atlas=$atlasDiagnosticSession class=${failure.javaClass.simpleName}")
                "FAILED"
            }
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                "ARCHIVE_TERMINAL_CLEANUP atlas=$atlasDiagnosticSession background=$background " +
                    "queuedUs=${(started-queued)/1000L} workUs=${(System.nanoTime()-started)/1000L} " +
                    "lastOwner=$last result=$result")
        }
    }

    private fun closeBase(publishedVideo: Boolean) {
        if (baseReleased.compareAndSet(false, true)) {
            catchUpRequest = null
            val retirement=ArchiveRetirementSteps()
            localVideoSplice.closeExcept(null).forEach { source -> retirement.run { source.close() } }
            synchronized(cacheLock) {
                retirement.run { preparedHandoff.clear() }
                retirement.run { recoveryPredecessor.clear() }
            }
            retirement.run { releaseOwner(publishedVideo) }
            retirement.finish()
        }
    }

    private fun dropOwner(): Boolean = synchronized(cacheLock) {
        val remaining = owners.decrementAndGet()
        if (remaining == 0) { closed = true; true } else false
    }

    private fun releaseOwner(publishedVideo: Boolean = false) {
        if (!dropOwner()) return
        if (!publishedVideo) return shutdown()
        // closed and the lease count are final before any work can move.
        val queued = System.nanoTime()
        ArchiveSpliceCleanup.process.retire { background ->
            val started=System.nanoTime()
            try { shutdown() }
            catch (failure:Exception) {
                android.util.Log.w("GrandVisorSingleDecoder",
                    "ARCHIVE_SPLICE_RETIRE_FAILED class=${failure.javaClass.simpleName}")
            } finally {
                if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                    "CAMERA_CLEANUP atlas=$atlasDiagnosticSession background=$background " +
                        "queuedUs=${(started-queued)/1000L} workUs=${(System.nanoTime()-started)/1000L}")
            }
        }
    }

    private fun shutdown() {
        closed = true
        // Cancel before clearing the immutable session's authorized offer
        // owner. No optional network completion can publish into a closed session.
        val retirement = ArchiveRetirementSteps()
        retirement.run { sidecars.close() }
        retirement.run { preparedProgrammePlaylists?.close() }
        // Wake foreground waiters even if native cleanup failed.
        clearFrameProofs()
        coldPrepared.set(null)
        retirement.run { localProgressive.getAndSet(null)?.close() }
        retirement.run { localProgressiveWorker.shutdownNow() }
        retirement.run { localProgressiveRetries.clear() }
        retirement.run { production.close() }
        retirement.run { schedulerShadow?.close() }
        retirement.run { foregroundAdmission.close() }
        retirement.run { prefetchAdmission.close() }
        retirement.run { ahead.cancel() }
        retirement.run { synchronized(warmLock) { if (warmTask?.cancel(true) == true) warmReceipt?.retire() } }
        retirement.run { warmer.shutdownNow() }
        retirement.run { fetchers.shutdownNow() }
        retirement.run { prefetchFetchers.shutdownNow() }
        retirement.run { nativeClear.close() }
        retirement.run { ClearCompactAtlasTrial.retire(atlasDiagnosticSession) }
        synchronized(cacheLock) {
            val initOwner = initialization
            initialization = null
            retirement.run { initOwner?.close() }
            val manifestOwner = manifestBacking
            manifestBacking = null
            validatedStaticManifest = null
            retirement.run { manifestOwner?.close() }
            retirement.run { preparedHandoff.clear() }
            retirement.run { recoveryPredecessor.clear() }
            retirement.run { cache.clear() }
            retirement.run { sourceInitialization.close() }
        }
        retirement.run { compatibleMaps.clear() }
        nativeBudgetContext = null
        retirement.finish()
    }

    private fun checkOpen() { if (closed || Thread.currentThread().isInterrupted) throw IOException("Archive VOD session closed") }

    private class ResourceDataSource(private val session: HevcArchiveVodSession, private val graph: HevcArchiveVodSession? = null) : DataSource {
        private var uri: Uri? = null
        private var resource: ArchiveFragmentLease? = null
        private var progressive:ProgressiveCmafLocalRead?=null
        private var progressiveOwner: HevcArchiveVodSession? = null
        private var cursor = 0
        private var end = 0
        private var delivered = 0L
        private var diagnosticRead: (() -> Unit)? = null
        private var pickerReader: PickerReadProof.Reader? = null
        private val pieceDelivery = ArchiveGopDelivery()
        private var piece: ArchiveGop? = null
        private var deliveryNumber: Int? = null
        private var deliveryEpoch: Long? = null
        private var deliveryProduction = -1L
        private var deliverySession: HevcArchiveVodSession? = null
        override fun addTransferListener(listener: TransferListener) {}
        override fun getUri(): Uri? = uri
        private val route = (graph ?: session).localVideoSplice
        override fun open(spec: DataSpec): Long = archiveLoaderIo {
            route.checkReader(graph, session)
            val size = openResource(spec)
            try {
                route.checkReader(graph, session, deliveryNumber)
                size
            } catch (obsolete: IOException) {
                close()
                throw obsolete
            }
        }

        private fun openResource(spec: DataSpec): Long {
            close(); uri = spec.uri
            val body = when (val name = spec.uri.lastPathSegment) {
                "manifest.mpd" -> session.manifestLease().also { session.startupStage("MEDIA3_MPD_OPEN") }
                "init.mp4" -> session.initializationLease().also { session.startupStage("MEDIA3_INIT_OPEN") }
                else -> {
                    val number = name?.let { Regex("s-(\\d+)\\.m4s").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
                        ?: throw IOException("Unknown archive resource")
                    if (graph != null) route.checkReader(graph, session, number)
                    val source = if (graph != null) session else route.sourceFor(number) ?: session
                    val epoch = source.captureLocalDeliveryEpoch()
                    source.programmeMediaOpened = true
                    source.reader.prioritizeProgramme()
                    val production = source.productionEpoch
                    val fault = source.activeDiagnosticTrial()?.let {
                        app.grandvisor.PlanSProgressiveDiagnostics.forTrial(it.id)?.segmentOpen
                    }
                    if (fault != null && fault.isArmed()) {
                        val key = app.grandvisor.PlanTSegmentOpenFault.Request(
                            app.grandvisor.PlanSProgressiveFault.Scope(session.atlasDiagnosticSession,number,production),
                            spec.position,spec.length)
                        if (fault.failOpen(key)) throw java.net.SocketTimeoutException("Diagnostic local segment open")
                        diagnosticRead = { fault.readAfterOpen(key) }
                    }
                    if (source.usesProgressiveParentResource(number) ||
                        source.localProgressiveEnabled && !source.progressiveAdaptiveDelivery) {
                        val load=source.openLocalProgressive(number,production,spec.position,spec.length)
                        progressive=load
                        progressiveOwner=source
                        try{
                            val extent=load.openLength()
                            deliveryNumber = number
                            deliveryProduction = production
                            val owner = graph ?: session
                            if (source !== owner && spec.position == 0L)
                                route.opened(source, number, System.nanoTime())
                            if (source !== owner) {
                                owner.catchUpRequest?.takeIf { it.source === source && it.group == number }?.let { request ->
                                    if (spec.position != 0L || spec.length != C.LENGTH_UNSET.toLong())
                                        request.unavailable("PROGRESSIVE_PARTIAL_READ")
                                    else source.inspectProgressiveRecovery(request, production, load.readIdentity, loader = true)
                                }
                            }
                            if (app.grandvisor.DiagnosticLogs.recording && !source.firstMedia3FragmentOpened.getAndSet(true))
                                source.startupStage("MEDIA3_FIRST_FRAGMENT_OPEN")
                            return extent
                        }catch(failure:Throwable){close();throw failure}
                    }
                    val request = if (source.actionTrace != null) System.nanoTime() else 0L
                    source.localSegmentLease(number, production).also { lease ->
                        pickerReader = if (request > 0 && epoch != null)
                            source.cache.pickerPublication(number,lease)?.open(epoch,request,System.nanoTime()) else null
                        if (app.grandvisor.DiagnosticLogs.recording && !source.firstMedia3FragmentOpened.getAndSet(true))
                            source.startupStage("MEDIA3_FIRST_FRAGMENT_OPEN")
                        deliveryNumber = number
                        deliveryEpoch = epoch
                        deliveryProduction = production
                        deliverySession = source
                    }
                }
            }
            val cut = ArchiveGopChunk.loading.get()
            if (cut != null && deliveryNumber != null) {
                piece = session.pieces(requireNotNull(deliveryNumber),body).singleOrNull {
                    it.startUs == cut.startUs && it.endUs == cut.endUs && it.size == cut.size
                }
                if (piece == null) { body.close(); throw IOException("Archive GOP changed before read") }
                pickerReader = null
            }
            val extent = piece?.size ?: body.size
            if (spec.position !in 0..extent.toLong()) { body.close(); throw IOException("Archive range is out of bounds") }
            if (spec.length < 0L && spec.length != C.LENGTH_UNSET.toLong()) {
                body.close()
                throw IOException("Invalid archive resource range length")
            }
            resource = body
            cursor = spec.position.toInt()
            // Avoid position+length overflow on a malformed DataSpec. Do not
            // over-read or silently publish a negative length to Media3.
            val available = extent.toLong() - spec.position
            end = (spec.position + if (spec.length == C.LENGTH_UNSET.toLong())
                available else minOf(available, spec.length)).toInt()
            val source = deliverySession
            val number = deliveryNumber
            if (source != null && source !== (graph ?: session) && number != null && cursor == 0 && end == extent) {
                val owner = graph ?: session
                owner.localVideoSplice.opened(source, number, System.nanoTime())
                // The loader owns this exact retained lease. A stale parent, a progressive
                // partial load or a different candidate cannot authorize a prefix.
                owner.catchUpRequest?.takeIf { it.source === source && it.group == number }?.let { trial ->
                    source.inspectRecovery(trial, body, deliveryProduction, loader = true)
                }
            }
            return (end - cursor).toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            archiveLoaderIo {
                // Keep IO outside the splice monitor. Never commit bytes if the
                // owner changed while a read or an injected fault was blocked.
                route.checkReader(graph, session, deliveryNumber)
                val count = readResource(buffer, offset, length)
                route.checkReader(graph, session, deliveryNumber)
                if (count > 0) progressive?.ownerConsumed()
                if (count>0 && delivered==count.toLong()) {
                    // The progressive path has no ArchiveFragmentLease. Only
                    // clear the seek after a positive read and both owner checks.
                    val owner=progressiveOwner ?: deliverySession
                    val storage=progressive?.readIdentity ?: resource?.storageIdentity
                    if (owner!=null && storage!=null) {
                        val number = requireNotNull(deliveryNumber)
                        owner.recordProgressiveDelivery(number, deliveryProduction, progressive?.deliveryToken)
                        owner.noteSeekRead(number,deliveryProduction,storage,count)
                    }
                }
                count
            }

        private fun readResource(buffer: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || offset > buffer.size - length) {
                throw IndexOutOfBoundsException("Invalid archive data source read bounds")
            }
            if (length == 0) return 0
            progressive?.let { load ->
                val count=load.read(buffer,offset,length)
                if(count>0){
                    diagnosticRead?.invoke(); diagnosticRead = null
                    if(delivered==0L)progressiveOwner?.startupMediaStageOnce(StartupMediaStage.MEDIA3_FIRST_FRAGMENT_READ)
                    delivered+=count
                }
                return count
            }
            val body = resource ?: throw IOException("Archive resource is closed")
            if (cursor >= end) return C.RESULT_END_OF_INPUT
            val count = minOf(length, end - cursor)
            piece?.read(body,buffer,offset,cursor,count) ?: body.readInto(buffer, offset, cursor, count)
            diagnosticRead?.invoke(); diagnosticRead = null
            if(delivered==0L)deliverySession?.startupMediaStageOnce(StartupMediaStage.MEDIA3_FIRST_FRAGMENT_READ)
            delivered += count
            cursor += count
            return count
        }
        override fun close() {
            diagnosticRead = null
            val streaming=progressive;progressive=null
            val streamingOwner = progressiveOwner;progressiveOwner = null
            if(streaming!=null)requireNotNull(streamingOwner).closeLocalProgressive(streaming)
            val body = resource
            val number = deliveryNumber
            val epoch = deliveryEpoch
            val source = streamingOwner ?: deliverySession ?: session
            if (delivered > 0) source.media3DeliveredBytes.addAndGet(delivered)
            try {
                if (body != null && number != null && epoch != null && route.acceptsReader(graph, session, number) &&
                    (piece?.let { part ->
                        cursor == end && delivered == part.size.toLong() && end == part.size &&
                            pieceDelivery.complete(body.storageIdentity, epoch,
                                part.startUs == source.groups[number].startUs, part)
                    } ?: (delivered == body.size.toLong() && cursor == end && end == body.size))) {
                    val published = source.completeLocalDelivery(number, body, epoch)
                    val reader = pickerReader
                    if (reader != null && reader.belongsTo(published))
                        reader.complete(delivered,epoch,System.nanoTime())?.let { source.actionTrace?.recordPickerDelivery(it) }
                }
            } finally {
                delivered = 0
                pickerReader = null
                deliveryNumber = null; deliveryEpoch = null; deliverySession = null
                piece = null; resource = null; uri = null; cursor = 0; end = 0
                body?.close()
            }
        }
    }

    companion object {
        private val pressureWorker by lazy {
            ThreadPoolExecutor(0, 1, 5L, TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
                java.util.concurrent.ThreadFactory { work ->
                    Thread({
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                        work.run()
                    }, "GrandVisorArchivePressure").apply { isDaemon = true }
                }, ThreadPoolExecutor.DiscardPolicy())
        }
        private val proofWorker by lazy {
            ThreadPoolExecutor(0, 1, 5L, TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
                java.util.concurrent.ThreadFactory { work ->
                    Thread(work, "GrandVisorHevcProof").apply { isDaemon = true }
                })
        }
        // Cross-session pressure on the same network, including the
        // incumbent, prefetch workers and the incoming camera graph.
        private val activeSourceReads = java.util.concurrent.atomic.AtomicInteger()
        private val activeCandidateReads = java.util.concurrent.atomic.AtomicInteger()
        private val nextAtlasDiagnosticSession = java.util.concurrent.atomic.AtomicLong()
        val MANIFEST_URI: Uri = Uri.parse("grandvisor-archive:///manifest.mpd")
        private fun scaleUs(us: Long, scale: Long): Long = scaleHevcMicrosToTicks(us, scale)

        private fun align(inputs: List<Input>, clockLabel: String, allowParts: Boolean): List<Group> {
            require(inputs.isNotEmpty())
            val clock = inputs.firstOrNull { it.label == clockLabel } ?: inputs.first()
            val usePdt = inputs.all { it.playlist.hasProgramDateTime }
            val offsets = inputs.map { if (usePdt) it.playlist.startTimeUs - clock.playlist.startTimeUs else 0L }
            val shared = FiniteHlsTimeline.canShareIndexes(clock.playlist, inputs.map { it.playlist })
            val parents = if (shared) {
                clock.playlist.segments.mapIndexed { index, reference ->
                    Group(reference.relativeStartTimeUs, reference.durationUs,
                        java.util.Collections.nCopies(inputs.size, index))
                }
            } else {
                val starts = inputs.mapIndexed { i, input ->
                    LongArray(input.playlist.segments.size) { j -> input.playlist.segments[j].relativeStartTimeUs + offsets[i] }
                }
                clock.playlist.segments.mapNotNull { reference ->
                    val indexes = inputs.indices.map { i ->
                        val found = starts[i].binarySearch(reference.relativeStartTimeUs)
                        if (found >= 0) found else {
                            val at = -found - 1
                            val left = at - 1
                            val source = starts[i]
                            when {
                                left !in source.indices -> at.takeIf { it in source.indices } ?: -1
                                at !in source.indices -> left
                                abs(source[left] - reference.relativeStartTimeUs) <= abs(source[at] - reference.relativeStartTimeUs) -> left
                                else -> at
                            }
                        }
                    }
                    if (indexes.indices.any { i ->
                        indexes[i] < 0 || abs(starts[i][indexes[i]] - reference.relativeStartTimeUs) > 250_000
                    }) null else {
                        // Validate advertised periods after aligning indexes. Actual
                        // CMAF media is verified when the fragment is requested.
                        Group(reference.relativeStartTimeUs, reference.durationUs, indexes)
                    }
                }
            }
            require(parents.isNotEmpty()) { "Archive feeds have no aligned segments" }
            require(parents.first().startUs == 0L) { "Archive feeds do not share the audio timeline's beginning" }
            for (i in 1 until parents.size) {
                val previous = parents[i - 1]
                require(abs(previous.startUs + previous.durationUs - parents[i].startUs) <= 1_000L) {
                    "Archive timeline has a feed coverage gap"
                }
            }
            HevcArchiveTrace.emit("TIMELINE_INDEX") {
                "feeds=${inputs.size} parents=${parents.size} shared=$shared programmeDateTime=$usePdt"
            }
            if (!allowParts || inputs.any { !it.playlist.hasEndTag || it.playlist.protectionSchemes != null } ||
                parents.size > 8192) return parents
            val result = ArrayList<Group>(parents.size)
            for (parent in parents) {
                val metadata = inputs.mapIndexed { i, input ->
                    val segment = input.playlist.segments[parent.indexes[i]]
                    val parts = segment.parts
                    if (parts.size !in 2..64) emptyList() else {
                        // Duplicate URI is valid only with separate, explicit
                        // nonoverlapping ranges; never interpret the full parent
                        // resource as a smaller advertised part.
                        val extents = parts.groupBy { it.url }
                        parts.map { part ->
                            val peers = extents.getValue(part.url)
                            val ranged = part.byteRangeLength > 0L && part.byteRangeOffset >= 0L &&
                                part.byteRangeOffset <= Long.MAX_VALUE - part.byteRangeLength
                            val parentRange = segment.byteRangeLength > 0L && segment.byteRangeOffset >= 0L &&
                                segment.byteRangeOffset <= Long.MAX_VALUE - segment.byteRangeLength
                            val distinct = (part.url != segment.url || ranged && parentRange &&
                                part.byteRangeLength < segment.byteRangeLength &&
                                part.byteRangeOffset >= segment.byteRangeOffset &&
                                part.byteRangeOffset + part.byteRangeLength <= segment.byteRangeOffset + segment.byteRangeLength) &&
                                (peers.size == 1 || ranged && peers.all { other ->
                                    other === part || other.byteRangeLength > 0L && other.byteRangeOffset >= 0L &&
                                        other.byteRangeOffset <= Long.MAX_VALUE-other.byteRangeLength &&
                                        (part.byteRangeOffset + part.byteRangeLength <= other.byteRangeOffset ||
                                            other.byteRangeOffset + other.byteRangeLength <= part.byteRangeOffset)
                                })
                            val map = part.initializationSegment
                            PlanSIndependentParts.Part(part.relativeStartTimeUs + offsets[i], part.durationUs,
                                part.isIndependent, part.isPreload, part.hasGapTag || segment.hasGapTag ||
                                    part.relativeDiscontinuitySequence != segment.relativeDiscontinuitySequence,
                                map != null && part.drmInitData == null && part.fullSegmentEncryptionKeyUri == null &&
                                    segment.drmInitData == null && segment.fullSegmentEncryptionKeyUri == null &&
                                    map.drmInitData == null && map.fullSegmentEncryptionKeyUri == null,
                                distinct)
                        }
                    }
                }
                val units = PlanSIndependentParts.plan(parent.startUs,parent.durationUs,metadata)
                if (units == null) result += parent
                else units.forEachIndexed { index, unit ->
                    result += Group(unit.startUs, unit.durationUs, parent.indexes, index)
                }
                if (result.size > 8192) return parents
            }
            return result
        }
    }
}

// Only a direct InterruptedException clears the waiting thread's interrupt flag.
// A cancelled worker or interrupted socket must not poison the next edit on this dispatcher.
internal fun archivePreparationCancelled(error: Exception, root: Exception): Boolean {
    if (error is InterruptedException) Thread.currentThread().interrupt()
    return Thread.currentThread().isInterrupted ||
        root is InterruptedException || root is java.util.concurrent.CancellationException ||
        (root is java.io.InterruptedIOException && root !is java.net.SocketTimeoutException)
}
