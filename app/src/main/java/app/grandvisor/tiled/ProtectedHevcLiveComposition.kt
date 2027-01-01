package app.grandvisor.tiled

import app.grandvisor.PlanRProductionProfile
import java.util.LinkedHashMap

internal fun allowProtectedPrefixPlanning(profile: PlanRProductionProfile?, requested: Boolean,
                                          requireNativeOutput: Boolean, provisionalInitialization: Boolean,
                                          privateEmptySelection: Boolean = false): Boolean =
    profile == PlanRProductionProfile.PROGRESSIVE_NATIVE ||
        profile == null && requested && requireNativeOutput &&
            (!provisionalInitialization || privateEmptySelection)

/**
 * Runtime path from selected, authorized F1 CMAF responses to a protected composed CMAF fragment.
 *
 * It stores only the active protected init and one bounded source-fragment sample window per
 * selected feed. Sample bytes and IVs are zeroed when a window is replaced or the selection clears.
 * No media is decrypted, no DRM key is requested, and no independent-feed output is generated.
 *
 * The protected entry point supports two through eight authorized feeds. The original tile-selection POC
 * remains available; fullPictures preserves all source tiles for layout-aware TV playback.
 */
internal object ProtectedHevcLiveComposition {
    data class OutputSegment(
        val initializationSegment: ByteArray,
        val mediaFragment: ByteArray,
        val timescale: Long,
        val baseDecodeTimeTicks: Long,
        val sampleCount: Int,
        val width: Int,
        val height: Int,
        val alignmentOffsetsMillis: Map<String, Long?>
    ) {
        fun zero() {
            initializationSegment.fill(0)
            mediaFragment.fill(0)
        }
    }

    /** One live output fragment. The init is shared by the bounded window, not copied per segment. */
    data class OutputFragment(
        val sequenceNumber: Long,
        val mediaFragment: ByteArray,
        val timescale: Long,
        val baseDecodeTimeTicks: Long,
        val durationTicks: Long,
        val sampleCount: Int,
        val width: Int,
        val height: Int,
        val alignmentOffsetsMillis: Map<String, Long?>,
        // Only local opt-in publication can hold this backing. Legacy and
        // cast callers request a heap-detached window instead.
        internal val nativeMedia: NativeFragmentLease? = null,
        internal val sharedHeapMedia: HeapFragmentLease? = null,
        // Bound to the fragment that passed admission, never the next draft.
        val sourceSizes: Map<String,Pair<Int,Int>> = emptyMap(),
    ) {
        init {
            require(nativeMedia == null || sharedHeapMedia == null)
            require((nativeMedia == null && sharedHeapMedia == null) || mediaFragment.isEmpty())
        }
        val size: Int get() = nativeMedia?.size ?: sharedHeapMedia?.size ?: mediaFragment.size
        fun copyMediaBytes(): ByteArray = nativeMedia?.copyBytes() ?: sharedHeapMedia?.copyBytes() ?: mediaFragment.copyOf()
        fun inspect(init: CmafBoxInspector.Report): CmafBoxInspector.Report =
            nativeMedia?.inspect(init) ?: sharedHeapMedia?.inspect(init) ?: CmafBoxInspector.inspect(mediaFragment, init)
        fun closeRetained() { nativeMedia?.close(); sharedHeapMedia?.close() }
        fun zero() { mediaFragment.fill(0); closeRetained() }

        fun detached() = copy(
            mediaFragment = if (nativeMedia == null && sharedHeapMedia == null) mediaFragment.copyOf() else ByteArray(0),
            alignmentOffsetsMillis = alignmentOffsetsMillis.toMap(),
            nativeMedia = nativeMedia?.retain(), sharedHeapMedia = sharedHeapMedia?.retain()
        )

        fun legacyDetached() = copy(
            mediaFragment = copyMediaBytes(),
            alignmentOffsetsMillis = alignmentOffsetsMillis.toMap(),
            nativeMedia = null, sharedHeapMedia = null
        )
    }

    data class OutputWindow(
        val initializationSegment: ByteArray,
        val fragments: List<OutputFragment>,
        val sourceGeometry: SourceGeometry? = null,
        val publicationVersion: Long? = null,
    ) {
        /** Only the startup handoff needs a second owner: its startup
         * coordinator unconditionally clears the preflight-owned window. */
        fun detached(): OutputWindow {
            val initialization = initializationSegment.copyOf()
            val retained = ArrayList<OutputFragment>(fragments.size)
            try {
                fragments.forEach { retained += it.detached() }
                return copy(initializationSegment = initialization, fragments = retained)
            } catch (failure: Throwable) {
                initialization.fill(0)
                retained.forEach(OutputFragment::zero)
                throw failure
            }
        }

        fun zero() {
            initializationSegment.fill(0)
            fragments.forEach(OutputFragment::zero)
        }
    }

    data class SourceGeometry(val codedWidth: Int, val codedHeight: Int, val displayWidth: Int,
                              val displayHeight: Int, val atlasColumns: Int, val atlasRows: Int,
                              val mixedSourceRects: List<HevcMixedArchiveAtlasPlan.SourceRect> = emptyList())

    /** Only the extractor's private immutable sample ownership can supply
     * reusable parsing evidence. Metadata and payload must all be the same
     * objects at final composition. External or copied inputs use full parsing. */
    internal sealed interface Inspection {
        val layout:ProtectedHevcSampleLayout.Report
        val access:ProtectedHevcAccessUnitInspector.Report
    }
    private class VerifiedSample(
        val bytes:ByteArray,val track:CmafBoxInspector.TrackMetadata,
        val fragment:CmafBoxInspector.FragmentMetadata,val index:Int,
        override val layout:ProtectedHevcSampleLayout.Report,
        override val access:ProtectedHevcAccessUnitInspector.Report
    ):Inspection
    internal fun verifiedInspection(input:ProtectedHevcPictureComposer.FeedSample):Inspection? {
        val proof=input.inspection as? VerifiedSample ?: return null
        return proof.takeIf { it.bytes===input.sampleBytes && it.track===input.track &&
            it.fragment===input.fragment && it.index==input.sampleIndex }
    }

    private data class BufferedPicture(
        val picture: HevcPictureSequenceAligner.PictureSample,
        val sampleBytes: ByteArray,
        val perSampleIvBytes: ByteArray?,
        val perSampleIvIdentity: ProtectedValueFingerprint?,
        val track: CmafBoxInspector.TrackMetadata,
        val fragment: CmafBoxInspector.FragmentMetadata,
        val noRaslOutputFlag: Boolean,
        val pocTrackerBefore: HevcPocTracker,
        val inspection:Inspection?
    ) {
        fun zero() {
            sampleBytes.fill(0)
            perSampleIvBytes?.fill(0)
        }
    }

    // Compare protection identities structurally. Their diagnostic strings deliberately
    // redact every value, so serializing the signature would hide key/IV rotations.
    internal data class RepresentationSignature(
        val trackId: Long?, val width: Int?, val height: Int?, val timescale: Long?,
        val format: String?, val nalLengthSize: Int, val parameterSets: List<String>,
        val encryption: CmafBoxInspector.TrackEncryptionMetadata
    )

    private class FeedState(val label: String) {
        var initializationSegment: ByteArray? = null
        var initializationReport: CmafBoxInspector.Report? = null
        var track: CmafBoxInspector.TrackMetadata? = null
        var representationSignature: RepresentationSignature? = null
        // A prepared source window belongs to this exact init and POC cursor.
        // A response observer, reset or competing transaction invalidates it.
        @Volatile var sourceRevision = 0L
        var formatRevision = 0L
        fun inputSnapshot() = FeedState(label).also { snapshot ->
            snapshot.track = track
            snapshot.initializationReport = initializationReport
            snapshot.pocTracker.commitFrom(pocTracker)
            snapshot.nextSequenceOrdinal = nextSequenceOrdinal
            snapshot.sawCodedPicture = sawCodedPicture
            snapshot.afterEndOfSequence = afterEndOfSequence
            snapshot.sourceRevision = sourceRevision
            snapshot.initializationSegment = requireNotNull(initializationSegment).copyOf()
            snapshot.recordMemory()
        }
        val pocTracker = HevcPocTracker()
        var nextSequenceOrdinal: Long = 0L
        var sawCodedPicture: Boolean = false
        var afterEndOfSequence: Boolean = false
        var window: List<HevcPictureSequenceAligner.PictureSample> = emptyList()
        val picturesByOrdinal = linkedMapOf<Long, BufferedPicture>()
        var pendingResponse:PreparedWindow?=null

        fun recordMemory() = app.grandvisor.MediaMemoryAccounting.process.record(this,
            app.grandvisor.MediaMemoryAccounting.Kind.PROTECTED_SOURCE,
            (initializationSegment?.size?.toLong() ?: 0L) + picturesByOrdinal.values.sumOf {
                it.sampleBytes.size.toLong() + (it.perSampleIvBytes?.size ?: 0)
            })
        fun clearWindow() {
            sourceRevision++
            pendingResponse?.close()
            pendingResponse=null
            picturesByOrdinal.values.forEach(BufferedPicture::zero)
            picturesByOrdinal.clear()
            window = emptyList()
            recordMemory()
        }

        fun clearAll() {
            clearWindow()
            initializationSegment?.fill(0)
            initializationSegment = null
            initializationReport = null
            track = null
            representationSignature = null
            pocTracker.reset()
            nextSequenceOrdinal = 0L
            sawCodedPicture = false
            afterEndOfSequence = false
            recordMemory()
        }
    }

    private class Session(
        val group: String,
        val labels: List<String>,
        val sourceTileIndices: List<Int>,
        val fullPictures: Boolean,
        val localNativeHeader: Boolean,
        val castNativeHeader: Boolean,
        val nativeContext: android.content.Context?,
        nativeHeaderRequested: Boolean,
        val reserveProgrammeSlot: Boolean = false,
    ) {
        val codedFeedSlots: Int get() = if (reserveProgrammeSlot) 2 else labels.size
        @Volatile var retired=false
        val requireNativeOutput = nativeContext != null
        @Volatile var nativeHeaderRequested = requireNativeOutput || nativeHeaderRequested
        @Volatile var nativeHeaderRejected = false
        // Runtime parity belongs to one representation/preference generation.
        // The UI can invalidate without taking the long composition monitor.
        val nativeEpoch = java.util.concurrent.atomic.AtomicLong(0L)
        @Volatile var nativeVerifiedEpoch = -1L
        @Volatile var lastNativePublication = false
        fun invalidateNativeProof() {
            nativeEpoch.incrementAndGet()
            nativeVerifiedEpoch = -1L
            lastNativePublication = false
        }
        var sourceGeometry: SourceGeometry? = null
        // Equivalent to the clear VOD session's cachedMixedAtlas. These keys
        // contain ONLY SHA-256 VPS/SPS/PPS fingerprints (never CBCS identities).
        var mixedAtlasKey: List<List<String>>? = null
        var mixedAtlas: HevcMixedArchiveAtlasPlan.Plan? = null
        var outputParametersKey: Pair<List<List<String>>, HevcOutputParameterSetWriter.Request>? = null
        var outputParameters: HevcOutputParameterSetWriter.Output? = null
        var nativeOutputParameters: HevcOutputParameterSetWriter.Output? = null
        var nativeParameterEpoch = -1L
        var progressiveGeometry: ProgressiveGeometry? = null
        @Volatile var successorParameters: SuccessorParameters? = null
        val successorRetry = RollingLayoutRetry()
        var stagedParameterKey: Pair<List<List<String>>, HevcOutputParameterSetWriter.Request>? = null
        val feeds = labels.associateWith(::FeedState)
        @Volatile var status: String = "WAITING_FOR_ACTIVE_PROTECTED_INIT_SEGMENTS"
        var outputInitializationSegment: ByteArray? = null
        var outputRepresentationSignature: List<Any?>? = null
        var outputSequenceNumber: Long = 1L
        var isolatedSequenceAvailable = false
        var lastComposedMasterSequenceOrdinal: Long = -1L
        val outputHistory = mutableListOf<OutputFragment>()
        @Volatile var composedFragments: Long = 0L
        @Volatile var lastFailure: String? = null
        @Volatile var hasPublishedOutput: Boolean = false
        // Monitor-owned exclusive provisional initialization transaction.
        // This is never a publication or a pending-init cache admission.
        @Volatile var coldOwner:Any?=null

        fun clear() {
            coldOwner=null
            invalidateNativeProof()
            feeds.values.forEach(FeedState::clearAll)
            outputInitializationSegment?.fill(0)
            outputInitializationSegment = null
            outputRepresentationSignature = null
            mixedAtlasKey = null
            mixedAtlas = null
            outputParametersKey = null
            outputParameters = null
            nativeOutputParameters = null
            nativeParameterEpoch = -1L
            progressiveGeometry = null
            successorParameters = null
            stagedParameterKey = null
            outputHistory.forEach(OutputFragment::zero)
            outputHistory.clear()
            if (localNativeHeader || castNativeHeader) NativeFragmentLease.trim()
            hasPublishedOutput = false
            status = "CLEARED"
        }
    }

    private data class PendingInitialization(
        val bytes: ByteArray,
        val report: CmafBoxInspector.Report
    ) {
        fun zero() = bytes.fill(0)
    }

    private val pendingInitializations =
        linkedMapOf<String, LinkedHashMap<String, PendingInitialization>>()
    private val sessions = linkedMapOf<String, Session>()
    // Immutable membership index. UI diagnostics read only volatile scalar fields, never
    // the mutable HEVC sample/fragment maps. This prevents multi-second composition from
    // blocking the main thread when it asks for status or first-output readiness.
    @Volatile private var sessionIndex: Map<String, Session> = emptyMap()
    @Volatile private var pendingIndex:Map<String,Map<String,PendingInitialization>> = emptyMap()

    private fun publishPendingIndex(){
        pendingIndex=pendingInitializations.mapValues{it.value.toMap()}
    }

    /** Capture exact old owners without waiting for a long HEVC composition.
     * The returned retirement runs on the existing cleanup dispatcher.
     * A later group or a replacement init under the same name is untouched. */
    fun retireExcept(retainGroups:Set<String>):()->Unit {
        val oldSessions=sessionIndex.filterKeys{it !in retainGroups}
        val oldPending=pendingIndex.filterKeys{it !in retainGroups}
        oldSessions.values.forEach{it.retired=true;it.invalidateNativeProof()}
        return { retireSnapshot(oldSessions,oldPending) }
    }

    @Synchronized
    private fun retireSnapshot(oldSessions:Map<String,Session>,
                               oldPending:Map<String,Map<String,PendingInitialization>>){
        oldSessions.forEach{(group,old)->
            if(sessions[group]===old)sessions.remove(group)?.clear()
        }
        oldPending.forEach{(group,entries)->
            val current=pendingInitializations[group]?:return@forEach
            entries.forEach{(label,old)->
                if(current[label]===old)current.remove(label)?.zero()
            }
            if(current.isEmpty())pendingInitializations.remove(group)
        }
        sessionIndex=sessions.toMap()
        publishPendingIndex()
    }

    // An overlapping local preflight must never evict a Cast or other
    // composition group. The coordinator permits only one retiring producer.
    internal fun reservesProgrammeSlot(group: String, label: String): Boolean =
        sessionIndex[group]?.let { session ->
            !session.retired && session.reserveProgrammeSlot && session.labels.singleOrNull() == label
        } == true

    fun hasSpareSession():Boolean = sessionIndex.size < MAX_SESSIONS

    /** Only codec parameters for an empty successor slot. Candidate media,
     * protection and programme alignment still enter through the normal proof. */
    internal class SuccessorParameters(
        val key: Pair<List<List<String>>, HevcOutputParameterSetWriter.Request>,
        val output: HevcOutputParameterSetWriter.Output,
        val sourceEpoch: Long,
    )

    private fun needsSuccessor(session: Session, epoch: Long): Boolean =
        !session.retired && session.requireNativeOutput && session.hasPublishedOutput &&
            session.labels.size in 2..7 && session.successorParameters?.sourceEpoch != epoch

    fun canPrebuildSuccessorParameters(group: String): Boolean = sessionIndex[group]?.let { session ->
        val epoch = session.nativeEpoch.get()
        needsSuccessor(session, epoch) && session.successorRetry.canStart(epoch)
    } == true

    fun prebuildSuccessorParameters(group: String) {
        val inputs = synchronized(this) {
            val session = sessions[group] ?: return
            val epoch = session.nativeEpoch.get()
            if (!needsSuccessor(session, epoch) || !session.successorRetry.canStart(epoch)) return
            val configurations = session.labels.map { label ->
                session.feeds.getValue(label).track?.hevcConfiguration ?: return
            }
            if (!session.successorRetry.start(epoch)) return
            Triple(session, configurations, epoch)
        }
        val (session, configurations, epoch) = inputs
        val standby = configurations.lastOrNull { it.sps.singleOrNull()?.displayHeight == 540 }
            ?: configurations.last()
        val successor = configurations + standby
        try {
            // This private layout has no registered group, samples, DRM
            // state, source owner or output. Do the codec work off the
            // incumbent composition monitor.
            val layout = Session(group, session.labels + "", session.sourceTileIndices + 0,
                session.fullPictures, session.localNativeHeader, session.castNativeHeader,
                session.nativeContext, session.nativeHeaderRequested)
            val mixed = successor.map { it.sps.single().width to it.sps.single().height }.distinct().size > 1
            val plan = if (mixed && session.fullPictures) HevcMixedArchiveAtlasPlan.choose(
                successor.map { HevcMixedArchiveAtlasPlan.Source(it.vps.single(), it.sps.single(), it.pps.single()) },
                maximumWidth = 4096, maximumHeight = HevcArchiveAtlasPlan.MAX_CODED_HEIGHT)
                ?: return else null
            val candidate = outputLayout(layout, successor, plan, mixed, codingParametersCompatible = true)
            val key = layout.outputParametersKey ?: return
            synchronized(this) {
                if (!session.retired && sessions[group] === session && session.nativeEpoch.get() == epoch &&
                    session.labels.indices.all { i ->
                        session.feeds.getValue(session.labels[i]).track?.hevcConfiguration === configurations[i]
                    }) session.successorParameters = SuccessorParameters(key, candidate.parameters, epoch)
            }
        } catch (_: RuntimeException) {
            // Geometry is optional. The exact successor still fits normally.
        } catch (_: LinkageError) {
            // Keep the loaded programme running when native work is unavailable.
        }
    }

    fun successorParameters(group: String): SuccessorParameters? =
        sessionIndex[group]?.takeUnless { it.retired }?.let { session ->
            session.successorParameters?.takeIf { it.sourceEpoch == session.nativeEpoch.get() }
        }

    @Synchronized fun offerSuccessorParameters(group: String, prepared: SuccessorParameters) {
        val session = sessions[group]?.takeIf { !it.retired && !it.hasPublishedOutput } ?: return
        if (session.labels.size != prepared.key.first.size) return
        session.outputParametersKey = prepared.key
        session.stagedParameterKey = prepared.key
        session.outputParameters = prepared.output
    }

    @Synchronized
    /** Production entry point: a missing memory-admission context can never
     * accidentally select the JVM-only differential fixture route. */
    fun selectProductionFeeds(
        group: String, labels: List<String>, nativeContext: android.content.Context,
        sourceTileIndices: List<Int> = List(labels.size) { 0 },
        fullPictures: Boolean = false, localNativeHeader: Boolean = false,
        castNativeHeader: Boolean = false, requireFreeSlot:Boolean = false,
        reserveProgrammeSlot: Boolean = false,
    ) {
        require(localNativeHeader || castNativeHeader)
        // Admission was sampled before the IO dispatch. Recheck under
        // the same lock as insertion, so another session cannot be evicted.
        if (requireFreeSlot) check(sessions.size < MAX_SESSIONS && group !in sessions) {
            "Composition slot changed before rolling preparation"
        }
        selectFeeds(group, labels, sourceTileIndices, fullPictures, localNativeHeader,
            nativeHeaderRequested = true, castNativeHeader = castNativeHeader,
            nativeContext = nativeContext.applicationContext, reserveProgrammeSlot = reserveProgrammeSlot)
        // Only a non-evicting, newly reserved local group can be a successor.
        sessions.getValue(group).isolatedSequenceAvailable = requireFreeSlot && localNativeHeader && !castNativeHeader
    }

    /** Set the output writer's first mfhd number before any source arrives.
     * Keep the publication count, sample clocks and protection state independent. */
    @Synchronized internal fun seedIsolatedSuccessor(group: String, nextSequence: Long): Boolean {
        val session = sessions[group] ?: return false
        if (nextSequence !in 1L..0xffff_ffffL || !session.isolatedSequenceAvailable || session.retired ||
            session.coldOwner != null || session.composedFragments != 0L || session.hasPublishedOutput ||
            session.outputHistory.isNotEmpty() || session.lastFailure != null || group in pendingInitializations ||
            session.feeds.values.any { it.sourceRevision != 0L || it.initializationSegment != null }) return false
        session.isolatedSequenceAvailable = false
        session.outputSequenceNumber = nextSequence
        return true
    }

    // Explicit reference-only fixture entry point when context is absent.
    @Synchronized
    fun selectFeeds(
        group: String,
        labels: List<String>,
        sourceTileIndices: List<Int> = List(labels.size) { 0 },
        fullPictures: Boolean = false,
        localNativeHeader: Boolean = false,
        nativeHeaderRequested: Boolean = false,
        castNativeHeader: Boolean = false,
        nativeContext: android.content.Context? = null,
        reserveProgrammeSlot: Boolean = false,
    ) {
        require(group.isNotBlank()) { "Protected composition group is required" }
        val selected = labels.distinct()
        require(!reserveProgrammeSlot || labels.size == 1 && fullPictures) {
            "A protected reserved slot requires one complete programme picture"
        }
        require((reserveProgrammeSlot || selected.size in 2..8) && selected.all(String::isNotBlank)) {
            "Protected composition supports two to eight distinct feeds"
        }
        require(sourceTileIndices.size == selected.size &&
            sourceTileIndices.all { it >= 0 }) {
            "One non-negative source tile index is required per selected feed"
        }
        sessions.remove(group)?.clear()
        val session = Session(group, selected, sourceTileIndices, fullPictures,
            localNativeHeader, castNativeHeader, nativeContext?.applicationContext,
            (localNativeHeader || castNativeHeader) && nativeHeaderRequested, reserveProgrammeSlot)
        sessions[group] = session
        // Media3 may already have fetched the active init before the user selects feeds.
        // Reuse only the bounded, paired init snapshot; media fragments are captured after selection.
        pendingInitializations[group]?.let { pending ->
            selected.forEach { label ->
                val cached = pending[label] ?: return@forEach
                runCatching {
                    captureInitialization(session, session.feeds.getValue(label), cached.bytes, cached.report)
                }.onFailure { error ->
                    stateFailure(session, label + ": cached init rejected: " +
                        (error.message ?: error.javaClass.simpleName).take(160))
                }
            }
        }
        while (sessions.size > MAX_SESSIONS) {
            val oldest = sessions.keys.first()
            sessions.remove(oldest)?.clear()
        }
        sessionIndex = sessions.toMap()
    }

    /** Only explicit local protected routes opt in to the metadata-only
     * experiment. Do not take the long composition monitor from the UI. */
    fun updateLocalNativeHeaderPreference(enabled: Boolean) {
        sessionIndex.values.filter { it.localNativeHeader && !it.requireNativeOutput }.forEach { session ->
            if (enabled != session.nativeHeaderRequested) {
                session.nativeHeaderRequested = enabled
                session.invalidateNativeProof()
                if (enabled) session.nativeHeaderRejected = false
            }
        }
    }

    fun updateCastNativeHeaderPreference(group: String, enabled: Boolean) {
        val session = sessionIndex[group]?.takeIf { it.castNativeHeader && !it.requireNativeOutput } ?: return
        if (enabled != session.nativeHeaderRequested) {
            session.nativeHeaderRequested = enabled
            session.invalidateNativeProof()
            if (enabled) session.nativeHeaderRejected = false
        }
    }

    fun stitchingRoute(group: String): String {
        val session = sessionIndex[group] ?: return "UNAVAILABLE"
        return when {
            session.requireNativeOutput && session.nativeHeaderRejected -> "NOT_PUBLISHED:NATIVE_VALIDATION_REJECTED"
            session.requireNativeOutput && !session.lastNativePublication -> "NOT_PUBLISHED:NATIVE_PENDING"
            !session.nativeHeaderRequested -> "JVM:USER_DISABLED"
            session.nativeHeaderRejected -> "JVM:NATIVE_VALIDATION_REJECTED"
            session.lastNativePublication && session.nativeVerifiedEpoch == session.nativeEpoch.get() -> "RUST:VALIDATED_PROTECTED_COMPUTATION"
            else -> "JVM:REFERENCE_PENDING"
        }
    }

    @Synchronized
    fun clearSelection(group: String, discardInitialization: Boolean = false) {
        sessions.remove(group)?.clear()
        sessionIndex = sessions.toMap()
        if (discardInitialization) pendingInitializations.remove(group)?.values?.forEach(PendingInitialization::zero)
        publishPendingIndex()
    }

    @Synchronized
    fun clearAll(retainGroups: Set<String> = emptySet()) {
        sessions.keys.filter { it !in retainGroups }.forEach { sessions.remove(it)?.clear() }
        sessionIndex = sessions.toMap()
        pendingInitializations.keys.filter { it !in retainGroups }.forEach { group ->
            pendingInitializations.remove(group)?.values?.forEach(PendingInitialization::zero)
        }
        publishPendingIndex()
    }

    /**
     * Called from the existing CMAF response observer while the bytes are still available.
     * Initialization and media are always paired again by the strict protected extractor.
     */
    @Synchronized
    fun recordCmafResponse(
        group: String,
        label: String,
        bytes: ByteArray,
        report: CmafBoxInspector.Report
    ) {
        val session = sessions[group]
        if(session?.retired==true||session?.coldOwner!=null)return
        try {
            if (report.initializationSegmentPresent) {
                // DASH audio and video commonly use separate init segments. Only retain the
                // protected HEVC video init; audio init responses are not composition inputs.
                if (report.tracks.none { it.handler == "vide" }) return
                if (report.errors.isNotEmpty()) {
                    if (session != null) stateFailure(
                        session, "$label: active video CMAF initialization did not parse cleanly"
                    )
                    return
                }
                cacheInitialization(group, label, bytes, report)
                val state = session?.feeds?.get(label)
                if (session != null && state != null) {
                    captureInitialization(session, state, bytes, report)
                }
            } else if (session != null) {
                val state = session.feeds[label] ?: return
                val activeVideoTrackId = state.track?.trackId ?: return
                // Ignore audio-only fragments. A video response with multiple trafs remains
                // unsupported until the extractor can validate and select one traf unambiguously.
                if (report.fragments.none { it.trackId == activeVideoTrackId }) return
                if (report.errors.isNotEmpty()) {
                    stateFailure(session, "$label: active protected video fragment did not parse cleanly")
                    return
                }
                captureMediaFragment(session, state, bytes, report)
            }
        } catch (error: Exception) {
            if (session != null) {
                stateFailure(
                    session,
                    label + ": " + (error.message ?: error.javaClass.simpleName)
                        .filter { it.isLetterOrDigit() || it in " .,:;_-/()" }
                        .take(220)
                )
            }
        }
    }

    /** A real aligned capture is a transaction, not N unrelated source
     * publications. Never attempt to compose a mixture of old/new feed windows.
     * Retain the last valid output; discard obsolete *source* windows first to
     * avoid doubling their ciphertext memory on low-memory TVs. POC cursors
     * advance only after every input has passed the original strict extractor. */
    internal data class AlignedMedia(val label:String,val bytes:ByteArray,val report:CmafBoxInspector.Report)

    private fun requireCaptureCurrent(isCurrent:()->Boolean) {
        if(!isCurrent()) throw kotlinx.coroutines.CancellationException("Protected capture cancelled")
    }

    fun recordAlignedMediaGroup(group:String,media:List<AlignedMedia>,isCurrent:()->Boolean={true}) {
        val byLabel=media.associateBy{it.label}
        val prepared=ArrayList<PreparedWindow>(media.size)
        val snapshots=ArrayList<FeedState>(media.size)
        val session=synchronized(this) {
            sessions[group]?.takeUnless{it.retired} ?: throw java.io.IOException("Protected composition selection retired")
        }
        fun current()= !session.retired && isCurrent() && snapshots.all {
            session.feeds.getValue(it.label).sourceRevision == it.sourceRevision
        }
        try {
            synchronized(this) {
                requireCaptureCurrent { current() && sessions[group]===session && session.coldOwner==null }
                require(media.size==session.labels.size && byLabel.keys==session.labels.toSet()) {
                    "Aligned capture must contain exactly the selected video feeds"
                }
                for(label in session.labels){
                    val item=byLabel.getValue(label)
                    val state=session.feeds.getValue(label)
                    require(state.track!=null && !item.report.initializationSegmentPresent && item.report.errors.isEmpty() &&
                        item.report.fragments.singleOrNull()?.trackId==state.track?.trackId){
                        "Aligned media does not match its selected protected track"
                    }
                }
                for (state in session.feeds.values) {
                    state.clearWindow()
                    snapshots+=state.inputSnapshot()
                }
            }
            // The DASH/HLS caller retains its media arrays through this call.
            // Inspect on its existing bounded composition worker. No global
            // monitor is held during sample extraction, prefix or POC checks.
            for(snapshot in snapshots){
                requireCaptureCurrent(::current)
                val item=byLabel.getValue(snapshot.label)
                prepared+=prepareMediaFragment(snapshot,item.bytes,item.report,::current)
            }
            synchronized(this) {
                requireCaptureCurrent { current() && sessions[group]===session && session.coldOwner==null }
                publishPrepared(session,prepared) { tryCompose(session,isCurrent=isCurrent) }
            }
        } catch(cancelled:kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch(error:Exception) {
            synchronized(this) {
                if (!session.retired && sessions[group]===session && isCurrent() &&
                    (snapshots.isEmpty() || current()))
                    stateFailure(session,(error.message?:error.javaClass.simpleName)
                        .filter{it.isLetterOrDigit()||it in " .,:;_-/()"}.take(450))
            }
            throw error
        } finally {
            prepared.forEach(PreparedWindow::close)
            snapshots.forEach(FeedState::clearAll)
        }
    }

    /** Complete feed-local picture preparation overlaps the other network
     * workers. This is not permission to parse an incomplete encrypted sample.
     * All prepared windows are private until the exact aligned group commits.
     * Use only previously installed initialization objects; changed or unresolved
     * HEV1 configurations use the original complete-input transaction. */
    internal interface AlignedPreparation : AutoCloseable {
        val acceptsPrefixes:Boolean
        fun prefix(label:String, bytes:ByteArray, committed:Int)
        fun prepare(item: AlignedMedia)
        /** Own the offered copy only on success. This never publishes output. */
        fun stageFirstUnit(item: AlignedMedia, exactIndexedUnit: Boolean = false): Boolean
        fun commitExactFirstUnits(): Boolean
        /** Reuse only after the authoritative read returns the identical body. */
        fun matchFirstUnit(label: String, body: ByteArray, init: CmafBoxInspector.Report): CmafBoxInspector.Report?
        fun commit(media: List<AlignedMedia>)
        fun confirmColdInitializations(verified:List<CmafBoxInspector.Report>):Boolean=false
    }

    @Synchronized
    fun beginAlignedPreparation(group: String, labels: List<String>,
                                initializations: List<CmafBoxInspector.Report>,
                                prepareProtectedPrefixes: Boolean = false,
                                isCurrent: () -> Boolean): AlignedPreparation? {
        val session = sessions[group]?.takeUnless { it.retired } ?: return null
        if (!isCurrent() || session.coldOwner!=null || labels != session.labels ||
            initializations.size != labels.size) return null
        val states = labels.map { session.feeds.getValue(it) }
        if (states.indices.any { i ->
                val state = states[i]
                state.initializationSegment == null ||
                    state.initializationReport !== initializations[i] ||
                    state.track == null
            }) return null
        // Published output owns its own bytes. Only obsolete input windows
        // are discarded, avoiding two retained ciphertext sets.
        states.forEach(FeedState::clearWindow)
        return EarlyAlignedPreparation(session, states.map { it.sourceRevision }, isCurrent,
            prepareProtectedPrefixes = prepareProtectedPrefixes)
    }

    /** Start only on an empty exact selection. Provisional in-band parameters
     * may build private prefix plans, but cannot publish or populate the init
     * cache until independent complete discovery has confirmed all reports. */
    @Synchronized
    fun beginColdAlignedPreparation(group:String,labels:List<String>,initializations:List<CmafBoxInspector.Report>,
                                    initBytes:List<ByteArray>,prepareProtectedPrefixes:Boolean=false,
                                    isCurrent:()->Boolean):AlignedPreparation?{
        val session=sessions[group]?.takeUnless{it.retired}?:return null
        if(!isCurrent()||session.coldOwner!=null||labels!=session.labels||
            initializations.size!=labels.size||initBytes.size!=labels.size||
            session.hasPublishedOutput||session.composedFragments!=0L||
            session.feeds.values.any{it.nextSequenceOrdinal!=0L||it.window.isNotEmpty()}||
            !session.nativeHeaderRequested||session.nativeHeaderRejected)return null
        val owner=Any()
        session.coldOwner=owner
        var admitted=false
        try{
            labels.indices.forEach{index->
                requireCaptureCurrent(isCurrent)
                captureInitialization(session,session.feeds.getValue(labels[index]),initBytes[index],initializations[index])
            }
            val states=labels.map{session.feeds.getValue(it)}
            val tx=EarlyAlignedPreparation(session,states.map{it.sourceRevision},isCurrent,owner,
                prepareProtectedPrefixes = prepareProtectedPrefixes)
            if(!tx.acceptsPrefixes){tx.close();return null}
            admitted=true
            return tx
        }catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
        catch(_:Exception){return null}
        catch(_:LinkageError){return null}
        finally{if(!admitted&&session.coldOwner===owner)session.clear()}
    }

    /** Compare full init metadata plus exact raw codec bytes, not object
     * equality of independently recovered ByteArrays or fingerprints alone. */
    internal fun exactColdInitialization(a:CmafBoxInspector.Report,b:CmafBoxInspector.Report):Boolean{
        if(a.tracks.size!=b.tracks.size)return false
        val normalized=a.tracks.mapIndexed{index,left->
            val right=b.tracks[index]
            val x=left.hevcConfiguration
            val y=right.hevcConfiguration
            if(x==null||y==null){
                if(x!=y)return false
                left
            }else{
                val xs=x.rawVpsNals+x.rawSpsNals+x.rawPpsNals
                val ys=y.rawVpsNals+y.rawSpsNals+y.rawPpsNals
                if(xs.size!=3||ys.size!=3||xs.indices.any{!xs[it].contentEquals(ys[it])})return false
                left.copy(hevcConfiguration=x.copy(rawVpsNals=y.rawVpsNals,rawSpsNals=y.rawSpsNals,rawPpsNals=y.rawPpsNals))
            }
        }
        return a.copy(tracks=normalized)==b
    }

    /** The last published, verified output placement. No media or DRM bytes. */
    private data class ProgressiveGeometry(val epoch:Long,
        val sourceSets:List<List<ByteArray>>,val outputSets:List<ByteArray>,
        val destinations:List<List<Pair<Int,Int>>>,
        val outputSps:HevcParameterSets.SpsMetadata,
        val outputPps:HevcParameterSets.PpsMetadata,
        val outputTileStarts:List<Int>,
        val fullColumns:Int?,
        val mixedCells:List<HevcTizenGridComposer.CellSelection>?) {
        fun matches(epoch:Long,sets:List<ByteArray>,starts:List<Int>,columns:Int?,
                    cells:List<HevcTizenGridComposer.CellSelection>?):Boolean =
            this.epoch==epoch&&outputSets.size==sets.size&&
                outputSets.indices.all{outputSets[it].contentEquals(sets[it])}&&
                outputTileStarts==starts&&fullColumns==columns&&mixedCells==cells
    }

    private data class ProtectedOutputLayout(
        val geometry:ProgressiveGeometry,
        val sourceGeometry:SourceGeometry?,
        val request:HevcOutputParameterSetWriter.Request,
        val parameters:HevcOutputParameterSetWriter.Output,
        val width:Int,val height:Int,val columns:Int
    )

    /** Shared clear-parameter geometry computation. No media publication or
     * native epoch certification occurs here; the final aligned proof remains
     * authoritative. Cold candidates may only be reused by differential proof. */
    private fun outputLayout(session:Session,configs:List<CmafBoxInspector.HevcConfiguration>,
                             mixedPlan:HevcMixedArchiveAtlasPlan.Plan?,
                             mixedSizes:Boolean,codingParametersCompatible:Boolean):ProtectedOutputLayout{
        val firstHevc=configs.first()
        val profileKey=configs.map{it.parameterSetFingerprints}
        val stableProfile=profileKey.all{it.isNotEmpty()}
        val sourceVps = firstHevc.rawVpsNals.single()
        val sourceSps = firstHevc.rawSpsNals.single()
        val sourcePps = firstHevc.rawPpsNals.single()
        val spsMetadata = firstHevc.sps.single()
        val ppsMetadata = firstHevc.pps.single()
        require(ppsMetadata.tilesEnabled &&
            ppsMetadata.tileColumnWidthsInCtbs != null &&
            ppsMetadata.tileRowHeightsInCtbs != null) {
            "active F1 source PPS does not expose an explicit tile grid"
        }
        val tileWidthInCtbs = ppsMetadata.tileColumnWidthsInCtbs.first()
        val tileHeightInCtbs = ppsMetadata.tileRowHeightsInCtbs.first()
        val ctbSize = spsMetadata.ctbSize
        require(tileWidthInCtbs > 0 && tileHeightInCtbs > 0 && ctbSize > 0) {
            "active F1 source tile geometry is invalid"
        }

        require(!mixedSizes || session.fullPictures) {
            "Protected mixed-resolution composition requires complete source pictures"
        }
        require(!mixedSizes || mixedPlan != null) {
            "Protected source tiles cannot form a conforming mixed-resolution HEVC atlas"
        }
        require(codingParametersCompatible) {
            "Protected source feeds have incompatible HEVC coding tools; lossless tile stitching is not possible"
        }
        val atlas = if (session.fullPictures && mixedPlan == null) requireNotNull(HevcArchiveAtlasPlan.choose(session.codedFeedSlots,
            spsMetadata.picWidthInCtbs * ctbSize, spsMetadata.picHeightInCtbs * ctbSize, 4096, 2160)) {
            "Complete source pictures exceed the supported TV atlas dimensions; choose a lower HD rendition or fewer feeds"
        } else null
        val gridColumns = mixedPlan?.grid?.columns ?: atlas?.columns ?: when (session.labels.size) {
            2 -> 2; 3 -> 3; 4 -> 2; 5 -> 5; 6 -> 3; 7 -> 7; 8 -> 4
            else -> throw IllegalArgumentException("unsupported live composition feed count")
        }
        val gridRows = mixedPlan?.grid?.rows ?: atlas?.rows ?: (session.labels.size + gridColumns - 1) / gridColumns
        val sourceColumns = ppsMetadata.tileColumnWidthsInCtbs
        val sourceRows = ppsMetadata.tileRowHeightsInCtbs
        // Each mixed output cell inherits CTB width and height from its own independent
        // source tile. The existing source-cell planner validates cross-feed geometry.
        fun widthOf(cell: HevcTizenGridComposer.CellSelection): Int {
            val cols = requireNotNull(configs[cell.feedIndex].pps.single().tileColumnWidthsInCtbs)
            return cols[cell.sourceTileIndex % cols.size]
        }
        fun heightOf(cell: HevcTizenGridComposer.CellSelection): Int {
            val pps = configs[cell.feedIndex].pps.single()
            val cols = requireNotNull(pps.tileColumnWidthsInCtbs)
            val rows = requireNotNull(pps.tileRowHeightsInCtbs)
            return rows[cell.sourceTileIndex / cols.size]
        }
        val outputColumns = if (mixedPlan != null) (0 until gridColumns).map { column ->
            mixedPlan.cells.filter { it.outputColumn == column }.map(::widthOf).distinct().single()
        } else if (session.fullPictures) List(gridColumns) { sourceColumns }.flatten() else List(gridColumns) { tileWidthInCtbs }
        val outputRows = if (mixedPlan != null) (0 until gridRows).map { row ->
            mixedPlan.cells.filter { it.outputRow == row }.map(::heightOf).distinct().single()
        } else if (session.fullPictures) List(gridRows) { sourceRows }.flatten() else List(gridRows) { tileHeightInCtbs }
        val cellWidthInCtbs = if (session.fullPictures) spsMetadata.picWidthInCtbs else tileWidthInCtbs
        val cellHeightInCtbs = if (session.fullPictures) spsMetadata.picHeightInCtbs else tileHeightInCtbs
        val outputWidth = mixedPlan?.codedWidth ?:
            Math.multiplyExact(Math.multiplyExact(gridColumns, cellWidthInCtbs), ctbSize)
        val outputHeight = mixedPlan?.codedHeight ?:
            Math.multiplyExact(Math.multiplyExact(gridRows, cellHeightInCtbs), ctbSize)
        if (session.labels.size > 6) require(outputWidth in 1..4096 &&
            outputHeight in 1..HevcArchiveAtlasPlan.MAX_CODED_HEIGHT) {
            "Extended protected atlas exceeds the 4096x2176 coded-picture budget"
        }
        require(outputColumns.sum() * ctbSize == outputWidth &&
            outputRows.sum() * ctbSize == outputHeight) {
            "Protected mixed atlas coded dimensions differ from its tile grid"
        }
        val sourceGeometry = if (session.fullPictures) {
            val strideX = cellWidthInCtbs * ctbSize
            val strideY = cellHeightInCtbs * ctbSize
            val sourceSps = configs.map { it.sps.single() }
            val rects = mixedPlan?.sourceRects ?: if (sourceSps.any {
                    it.displayWidth != spsMetadata.displayWidth || it.displayHeight != spsMetadata.displayHeight ||
                    it.conformanceWindowLeft != 0 || it.conformanceWindowTop != 0 }) {
                sourceSps.mapIndexed { i, actual ->
                    HevcMixedArchiveAtlasPlan.visibleRect((i % gridColumns) * strideX, (i / gridColumns) * strideY, actual)
                }
            } else emptyList()
            SourceGeometry(strideX, strideY, spsMetadata.displayWidth, spsMetadata.displayHeight,
                gridColumns, gridRows, rects)
        } else null
        val frameRate = deriveFrameRate(firstHevc, spsMetadata)
        val outputRequest = HevcOutputParameterSetWriter.Request(
                vpsId = firstHevc.vps.single().vpsId,
                spsId = spsMetadata.spsId,
                ppsId = ppsMetadata.ppsId,
                codedWidth = outputWidth,
                codedHeight = outputHeight,
                tileColumnWidthsInCtbs = outputColumns,
                tileRowHeightsInCtbs = outputRows,
                loopFilterAcrossTilesEnabled =
                    requireNotNull(ppsMetadata.loopFilterAcrossTiles),
                frameRateNumerator = frameRate.first,
                frameRateDenominator = frameRate.second,
                uncroppedOutputPicture = mixedPlan != null
        )
        val outputParameters = if (stableProfile &&
            session.outputParametersKey == (profileKey to outputRequest)) {
            if (session.stagedParameterKey == session.outputParametersKey) {
                session.stagedParameterKey = null
                if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanS",
                    "A7_ROLLING_PREBUILD result=ADOPTED scope=CODEC_PARAMETERS feeds=${session.labels.size}")
            }
            requireNotNull(session.outputParameters)
        } else {
            session.stagedParameterKey = null
            (if (session.requireNativeOutput) requireNotNull(
                NativeProtectedPlan.matchingOutputParameters(listOf(sourceVps, sourceSps, sourcePps), outputRequest, null)
            ) { "Native protected parameter-set generation rejected" }
            else HevcOutputParameterSetWriter.generate(
                sourceVpsNal = sourceVps,
                sourceSpsNal = sourceSps,
                sourcePpsNal = sourcePps,
                request = outputRequest
            )).also { output ->
                if (stableProfile) {
                    session.outputParametersKey = profileKey to outputRequest
                    session.outputParameters = output
                }
            }
        }
        val outputSps = HevcParameterSets.parseSps(outputParameters.sps)
        val outputPps = HevcParameterSets.parsePps(outputParameters.pps, outputSps)
        val outputTileStarts = if (mixedPlan != null) mixedPlan.cells.map { cell ->
            outputRows.take(cell.outputRow).sum() * outputSps.picWidthInCtbs +
                outputColumns.take(cell.outputColumn).sum()
        } else buildList {
            repeat(gridRows) { row ->
                repeat(gridColumns) { column ->
                    add(row * cellHeightInCtbs * outputSps.picWidthInCtbs + column * cellWidthInCtbs)
                }
            }
        }
        require(outputTileStarts.size >= session.labels.size) {
            "output grid does not contain one tile per selected F1 feed"
        }

        val destinations=List(session.labels.size){mutableListOf<Pair<Int,Int>>()}
        if(mixedPlan!=null){
            mixedPlan.cells.forEachIndexed{index,cell->
                destinations[cell.feedIndex]+=cell.sourceTileIndex to outputTileStarts[index]
            }
        }else if(session.fullPictures){
            repeat(gridColumns*gridRows){slot->
                val feedIndex=minOf(slot,session.labels.lastIndex)
                sourceRows.indices.forEach{row->
                    sourceColumns.indices.forEach{col->
                        val x=(slot%gridColumns)*cellWidthInCtbs+sourceColumns.take(col).sum()
                        val y=(slot/gridColumns)*cellHeightInCtbs+sourceRows.take(row).sum()
                        destinations[feedIndex]+=(row*sourceColumns.size+col) to (y*outputSps.picWidthInCtbs+x)
                    }
                }
            }
        }else session.labels.indices.forEach{index->
            destinations[index]+=session.sourceTileIndices[index] to outputTileStarts[index]
        }

        val geometry=ProgressiveGeometry(session.nativeEpoch.get(),
            configs.map{it.rawVpsNals+it.rawSpsNals+it.rawPpsNals},
            listOf(outputParameters.vps,outputParameters.sps,outputParameters.pps),
            destinations.map{it.sortedBy{entry->entry.second}},
            outputSps,outputPps,outputTileStarts.toList(),
            if(session.fullPictures&&mixedPlan==null)gridColumns else null,mixedPlan?.cells?.toList())
        return ProtectedOutputLayout(geometry,sourceGeometry,outputRequest,outputParameters,
            outputWidth,outputHeight,gridColumns)
    }

    private fun coldProgressiveGeometry(session:Session):ProgressiveGeometry? {
        // Source initializations have already been validated and belong to
        // the exact current selection. Never infer absent in-band parameters.
        val configs=session.labels.map{label->
            session.feeds.getValue(label).track?.hevcConfiguration?:return null
        }
        val protection=session.labels.map{label->
            session.feeds.getValue(label).track?.trackEncryption?:return null
        }
        if(protection.any{it!=protection.first()})return null
        val first=configs.first()
        val compatible=configs.drop(1).all{candidate->
            HevcParameterSetCompatibility.compare(first.vps.single(),first.sps.single(),first.pps.single(),
                candidate.vps.single(),candidate.sps.single(),candidate.pps.single()).compatible
        }
        if(!compatible)return null
        val mixed=configs.map{it.sps.single().width to it.sps.single().height}.distinct().size>1
        val plan=if(mixed&&session.fullPictures) HevcMixedArchiveAtlasPlan.choose(
            configs.map{HevcMixedArchiveAtlasPlan.Source(it.vps.single(),it.sps.single(),it.pps.single())},
            maximumWidth=4096,maximumHeight=HevcArchiveAtlasPlan.MAX_CODED_HEIGHT)else null
        if(mixed&&plan==null)return null
        return outputLayout(session,configs,plan,mixed,compatible).geometry
    }

    private class EarlyAlignedPreparation(
        private val session: Session,
        revisions: List<Long>,
        private val isCurrent: () -> Boolean,
        private val coldOwner:Any?=null,
        prepareProtectedPrefixes: Boolean = false,
    ) : AlignedPreparation {
        @Volatile private var revisions = revisions
        private var coldConfirmed=false
        private var coldCommitted=false
        private data class Candidate(val item: AlignedMedia, val window: PreparedWindow)
        private val prepared = linkedMapOf<String, Candidate>()
        private class FirstUnit(val candidate: Candidate, val exactIndexedUnit: Boolean) {
            var matchedBody: ByteArray? = null
        }
        private val firstUnits = mutableMapOf<String, FirstUnit>()
        private val pendingFirstUnits = mutableSetOf<String>()
        private var firstUnitsCommitted = false
        private class PrefixState(val cursor:ProtectedHevcCmafSampleExtractor.PrefixExtraction,
                                  val builder:SampleWindowBuilder):AutoCloseable {
            override fun close(){try{cursor.close()}finally{builder.close()}}
        }
        private val prefixes=linkedMapOf<String,PrefixState>()
        private val declined=mutableSetOf<String>()
        private val attemptedAt=mutableMapOf<String,Int>()
        private val committedByLabel=mutableMapOf<String,Int>()
        // Publish actual read progress before entering the shared composer
        // monitor. A waiting last-feed callback must not look like pending I/O.
        private val arrivedByLabel=java.util.concurrent.ConcurrentHashMap<String,Pair<Int,Int>>()
        private val trial=app.grandvisor.PlanRProduction.current
        private val prefixRequested = session.nativeHeaderRequested && !session.nativeHeaderRejected &&
            allowProtectedPrefixPlanning(trial?.profile, prepareProtectedPrefixes,
                session.requireNativeOutput, provisionalInitialization = coldOwner != null,
                // Only beginColdAlignedPreparation can reserve this empty, unpublished
                // selection. No released surface or secure sample is ever replaced.
                privateEmptySelection = coldOwner != null && session.coldOwner === coldOwner &&
                    !session.hasPublishedOutput && session.composedFragments == 0L)
        private val reservation=if(prefixRequested)
            session.nativeContext?.let{context->NativeStitchingDeviceBudget.sample(context)}
                ?.takeUnless{it.lowRam||it.lowMemory||NativeStitchingDeviceBudget.observePressure(it)}
                ?.let{SpeculativeMemoryAdmission.process.tryReserve(24L*1024*1024,SpeculativeMemoryAdmission.limit(it))}
            else null
        private val geometry=if(reservation!=null){
            session.progressiveGeometry?.takeIf{
                session.nativeVerifiedEpoch==it.epoch&&session.nativeEpoch.get()==it.epoch
            }?:try{coldProgressiveGeometry(session)}
            catch(_:RuntimeException){null}
            catch(_:LinkageError){null}
        }else null
        private val earlyNative=if(reservation!=null&&geometry!=null)
            NativeProtectedPlan.EarlySlices(geometry.sourceSets,geometry.outputSets) else null
        private val earlyPictures=ProtectedProgressivePictureCache<BufferedPicture,ProtectedHevcPictureComposer.PlannedPicture>()
        private var pictureAttempts=0
        private var assembledPictures=0
        // Constructed while the session owns its initialization. A prefix can
        // outlive retirement of that session, so never pass its mutable bytes
        // to a worker. Only copy init data for lanes that actually send prefixes.
        private val prefixInputs = mutableMapOf<String,FeedState>()
        private val timescales = session.feeds.mapValues { it.value.track?.timescale }
        private val priorOrdinal = session.lastComposedMasterSequenceOrdinal
        private var lastAlignedCount=0
        override val acceptsPrefixes get()=earlyNative!=null&&app.grandvisor.PlanRProduction.current===trial
        @Volatile private var closed = false
        private fun current(): Boolean = !closed && !session.retired &&
            sessionIndex[session.group] === session && session.coldOwner===coldOwner && isCurrent() &&
            session.labels.indices.all { i ->
                session.feeds.getValue(session.labels[i]).sourceRevision == revisions[i]
            }

        override fun prefix(label:String,bytes:ByteArray,committed:Int){
            arrivedByLabel[label]=committed to bytes.size
            synchronized(this){
            // Private, epoch-bound native preparation. A provisional owner must
            // still compare its recovered triplets with the complete response.
            // Optional failures use the original complete-response proof.
            val g=geometry?:return@synchronized
            val cache=earlyNative?:return@synchronized
            if(label in declined||!current()||!acceptsPrefixes||session.nativeEpoch.get()!=g.epoch||
                session.nativeHeaderRejected||!session.nativeHeaderRequested)return@synchronized
            try{
                committedByLabel[label]=committed
                var prefix=prefixes[label]
                if(prefix==null){
                    // Avoid reparsing incomplete metadata on tiny HTTP reads.
                    if(committed<bytes.size&&committed-(attemptedAt[label]?:-16384)<16384)return@synchronized
                    attemptedAt[label]=committed
                    val state=prefixInputs.getOrPut(label) {
                        synchronized(ProtectedHevcLiveComposition) {
                            requireCaptureCurrent(::current)
                            session.feeds.getValue(label).inputSnapshot()
                        }
                    }
                    val cursor=ProtectedHevcCmafSampleExtractor.openPrefix(
                        requireNotNull(state.initializationSegment),bytes,committed,
                        requireNotNull(state.track?.hevcConfiguration),::current)?:return@synchronized
                    try{
                        val index=session.labels.indexOf(label)
                        val builder=SampleWindowBuilder(state,::current,stageNative=stage@{ sample,layout,unit->
                            if((committedByLabel[label]?:bytes.size)<bytes.size&&acceptsPrefixes&&
                                session.nativeEpoch.get()==g.epoch&&session.nativeHeaderRequested&&!session.nativeHeaderRejected){
                                val inputs=g.destinations[index].map{(tile,address)->
                                    val slice=unit.slices.singleOrNull{it.tile.index==tile}
                                        ?:return@stage
                                    if(!slice.readyForCurrentHeaderRewriter)return@stage
                                    val opaque=slice.clearCabacBytes<3
                                    val tail=if(opaque)slice.firstOpaqueCabacByteOffset else slice.thirdClearCabacByteOffset
                                    NativeProtectedPlan.BatchInput(index,sample,layout.nals.single{it.index==slice.nalIndex},
                                        requireNotNull(tail),address,opaque)
                                }
                                cache.prefetch(inputs){current()&&acceptsPrefixes&&session.nativeEpoch.get()==g.epoch&&
                                    session.nativeHeaderRequested&&!session.nativeHeaderRejected}
                            }
                        })
                        prefix=PrefixState(cursor,builder)
                        prefixes[label]=prefix
                    }catch(failure:Throwable){cursor.close();throw failure}
                }
                val ready=requireNotNull(prefix)
                ready.cursor.advance(committed,ready.builder::accept)
                stageAlignedPictures()
            }catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
            catch(error:RuntimeException){
                prefixes.remove(label)?.close()
                declined+=label
                cache.clear()
                earlyPictures.close()
            }catch(error:LinkageError){
                prefixes.remove(label)?.close()
                declined+=label
                cache.clear()
                earlyPictures.close()
            }
            }
        }

        /** Stage complete borrowed output pictures, not merely individual
         * slice headers. A prefix alignment can change when the full windows
         * arrive; the final proof must identify every exact same owner and
         * offset before a staged plan can transfer to the fragment writer. */
        private fun networkPending()=arrivedByLabel.values.any{it.first<it.second}

        private fun stageAlignedPictures(){
            val g=geometry?:return
            if(!earlyPictures.hasCapacity||!acceptsPrefixes||!current()||
                session.nativeEpoch.get()!=g.epoch||
                session.nativeHeaderRejected||!session.nativeHeaderRequested||!networkPending())return
            // Strict production never runs the reference compositor, even
            // during speculative cold-prefix preparation. Final independent
            // source/output validation and exact owner checks still apply.
            val direct=session.requireNativeOutput||session.nativeVerifiedEpoch==g.epoch
            try{
            val windows=session.labels.map{label->
                val pictures=prepared[label]?.window?.pictures?:prefixes[label]?.builder?.picturesForAlignment()
                    ?:return
                HevcPictureSequenceAligner.FeedWindow(label,
                    requireNotNull(timescales[label]),pictures)
            }
            val available=windows.minOf{it.samples.size}
            // Amortize prefix alignment and cap work performed in a read callback.
            if(available<MIN_ALIGN_PICTURES||available<lastAlignedCount+MIN_ALIGN_PICTURES)return
            lastAlignedCount=available
            fun active()=current()&&acceptsPrefixes&&session.nativeEpoch.get()==g.epoch&&
                (session.requireNativeOutput||session.nativeVerifiedEpoch==g.epoch)==direct&&
                session.nativeHeaderRequested&&!session.nativeHeaderRejected
                val proof=HevcPictureSequenceAligner.align(windows,MIN_ALIGN_PICTURES,"Protected prefix alignment",
                    verifySingleProgramme = session.reserveProgrammeSlot)
                if(!proof.compatible||!HevcPictureSequenceAligner.isAuthentic(proof))return
                var attempted=0
                for(match in proof.matches){
                    if(!active()||!networkPending()||!earlyPictures.hasCapacity||attempted>=8)break
                    val ordinal=match.sampleEvidenceByFeed.getValue(session.labels.first()).sequenceSampleOrdinal
                    if(ordinal<=priorOrdinal||earlyPictures.contains(ordinal))continue
                    val buffers=session.labels.map{label->
                        val evidence=match.sampleEvidenceByFeed.getValue(label)
                        prepared[label]?.window?.buffers?.get(evidence.sequenceSampleOrdinal)
                            ?:prefixes[label]?.builder?.pictureAt(evidence.sequenceSampleOrdinal)
                            ?:return
                    }
                    // Check the conservative borrowed output size before any
                    // speculative work. Source arrays retain their existing owner.
                    if(buffers.sumOf{it.sampleBytes.size.toLong()}>8L*1024*1024)continue
                    val inputs=session.labels.mapIndexed{index,label->
                        asFeedSample(session,label,index,buffers[index],g.outputTileStarts)
                    }
                    attempted++
                    pictureAttempts++
                    var rejected=false
                    val native=NativeProtectedPlan(g.outputSets,::active,{rejected=true},direct=direct,
                        earlySlices=earlyNative,requireNativeOutput=session.requireNativeOutput)
                    val picture=ProtectedHevcPictureComposer.plan(inputs,g.outputSps,g.outputPps,
                        context="Protected progressive aligned picture",alignmentProof=proof,
                        fullPictureColumns=g.fullColumns,mixedCells=g.mixedCells,nativePlan=native,
                        reserveProgrammeSlot = session.reserveProgrammeSlot)
                    var admitted=false
                    try{
                        if(active()&&networkPending()&&!rejected&&native.matchedMaps==1&&
                            (!direct||native.matchedBatches==1)&&
                            native.matchedSlices==picture.contributions.size&&native.matchedSlices>0){
                            admitted=earlyPictures.add(ordinal,match,proof,buffers,g.epoch,
                                picture.payload.size.toLong(),picture,native.matchedSlices,direct=direct)
                        }
                    }finally{if(!admitted)picture.close()}
                }
            }catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
            catch(_:RuntimeException){
                // Optional prefix proof is not a full media rejection.
                earlyPictures.close()
            }catch(_:LinkageError){
                earlyPictures.close()
            }
        }

        override fun stageFirstUnit(item: AlignedMedia, exactIndexedUnit: Boolean): Boolean {
            synchronized(this) {
                if ((!acceptsPrefixes && !exactIndexedUnit) || !current() || item.label !in session.labels ||
                    item.label in firstUnits || firstUnits.size + pendingFirstUnits.size >= 2 ||
                    !pendingFirstUnits.add(item.label)) return false
            }
            var snapshot: FeedState? = null
            var pending: PreparedWindow? = null
            return try {
                val state = synchronized(ProtectedHevcLiveComposition) {
                    requireCaptureCurrent(::current)
                    session.feeds.getValue(item.label).inputSnapshot()
                }
                snapshot = state
                if (item.report.initializationSegmentPresent || item.report.errors.isNotEmpty() ||
                    item.report.fragments.singleOrNull()?.trackId != state.track?.trackId) return false
                val window = prepareMediaFragment(state, item.bytes, item.report, ::current)
                pending = window
                synchronized(this) {
                    if (!current() || !acceptsPrefixes && !exactIndexedUnit || item.label in prepared) return false
                    firstUnits[item.label] = FirstUnit(Candidate(item, window), exactIndexedUnit)
                    pending = null
                    true
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                false // The authoritative response still follows the existing path.
            } finally {
                pending?.close()
                snapshot?.clearAll()
                synchronized(this) { pendingFirstUnits.remove(item.label) }
            }
        }

        @Synchronized
        override fun commitExactFirstUnits(): Boolean = synchronized(ProtectedHevcLiveComposition) {
            // Only an isolated, empty successor may publish this way. No
            // prefetched or already submitted programme window is replaced.
            if (!current() || coldOwner != null || session.composedFragments != 0L ||
                firstUnitsCommitted || prepared.isNotEmpty() || firstUnits.keys != session.labels.toSet()) return false
            val windows = session.labels.map { label ->
                val staged = firstUnits.getValue(label)
                val picture = staged.candidate.window.pictures.firstOrNull()?.picture ?: return false
                if (!staged.exactIndexedUnit || picture.nalUnitType !in 19..20) return false
                staged.candidate.window
            }
            try {
                publishPrepared(session, windows) {
                    // Staging these exact windows advances their revisions under
                    // the composition monitor. Keep external invalidation active.
                    revisions = session.labels.map { session.feeds.getValue(it).sourceRevision }
                    tryCompose(session, isCurrent = ::current)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (session.composedFragments != 0L) throw error
            } finally {
                // A rejected attempt also clears its own speculative windows.
                revisions = session.labels.map { session.feeds.getValue(it).sourceRevision }
            }
            firstUnitsCommitted = session.composedFragments != 0L
            if (!firstUnitsCommitted) {
                // Stage transferred the speculative windows to the private
                // session. Do not reuse them during authoritative fallback.
                firstUnits.values.forEach {
                    it.candidate.window.close()
                    it.candidate.item.bytes.fill(0)
                }
                firstUnits.clear()
                session.lastFailure = null
            }
            firstUnitsCommitted
        }

        @Synchronized
        override fun matchFirstUnit(label: String, body: ByteArray,
                                    init: CmafBoxInspector.Report): CmafBoxInspector.Report? {
            val staged = firstUnits[label] ?: return null
            if (!current() || synchronized(ProtectedHevcLiveComposition) {
                    session.feeds[label]?.initializationReport !== init
                }) return null
            if (!staged.candidate.item.bytes.contentEquals(body)) return null
            staged.matchedBody = body
            return staged.candidate.item.report
        }

        override fun prepare(item: AlignedMedia) {
            // Full responses can arrive without a final prefix callback.
            // Mark completion before waiting on the composition monitor.
            arrivedByLabel[item.label]=item.bytes.size to item.bytes.size
            var snapshot:FeedState?=null
            var pending:PreparedWindow?=null
            try {
                val stagedWindow=synchronized(this) {
                    requireCaptureCurrent(::current)
                    firstUnits.remove(item.label)?.let { staged ->
                        val first = staged.candidate
                        val exact = staged.matchedBody === item.bytes && first.item.report === item.report
                        first.item.bytes.fill(0)
                        require(!firstUnitsCommitted || exact) { "Authoritative DASH body differs from the indexed unit" }
                        if (exact) {
                            prefixes.remove(item.label)?.close()
                            prefixInputs.remove(item.label)?.clearAll()
                            check(item.label !in prepared)
                            prepared[item.label] = Candidate(item, first.window)
                            if (!firstUnitsCommitted) stageAlignedPictures()
                            return
                        }
                        first.window.close()
                    }
                    val state = prefixInputs.remove(item.label) ?: synchronized(ProtectedHevcLiveComposition) {
                        requireCaptureCurrent(::current)
                        session.feeds.getValue(item.label).inputSnapshot()
                    }
                    snapshot=state
                    require(item.label !in prepared &&
                        !item.report.initializationSegmentPresent && item.report.errors.isEmpty() &&
                        item.report.fragments.singleOrNull()?.trackId == state.track?.trackId) {
                        "Early aligned media does not match its selected protected track"
                    }
                    val staged=prefixes.remove(item.label)?.use{
                        if(it.cursor.matchesComplete(item.bytes,item.report))it.builder.finish(it.cursor.info)
                        else {earlyNative?.clear();earlyPictures.close();null}
                    }
                    staged
                }
                // The complete extraction can overlap other camera workers.
                // Never read live session maps off-lock or free borrowed bytes.
                val window=stagedWindow ?: prepareMediaFragment(requireNotNull(snapshot), item.bytes, item.report) {
                    !session.retired && isCurrent()
                }
                pending=window
                synchronized(this) {
                    requireCaptureCurrent(::current)
                    require(item.label !in prepared) { "Duplicate protected camera completion" }
                    prepared[item.label] = Candidate(item, window)
                    pending=null
                    stageAlignedPictures()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                synchronized(ProtectedHevcLiveComposition){
                    if (current()) stateFailure(session, (error.message ?: error.javaClass.simpleName)
                        .filter { it.isLetterOrDigit() || it in " .,:;_-/()" }.take(450))
                }
                throw error
            } finally {
                pending?.close()
                snapshot?.clearAll()
            }
        }

        override fun confirmColdInitializations(verified:List<CmafBoxInspector.Report>):Boolean=
            synchronized(ProtectedHevcLiveComposition){
                coldConfirmed=coldOwner!=null&&current()&&verified.size==session.labels.size&&
                    session.labels.indices.all{index->
                        exactColdInitialization(requireNotNull(session.feeds.getValue(session.labels[index]).initializationReport),verified[index])
                    }
                coldConfirmed
            }

        @Synchronized override fun commit(media: List<AlignedMedia>): Unit = synchronized(ProtectedHevcLiveComposition) {
            requireCaptureCurrent(::current)
            try {
                check(coldOwner==null||coldConfirmed){"Cold in-band initialization was not independently confirmed"}
                require(media.size == session.labels.size &&
                    media.map { it.label }.toSet() == session.labels.toSet() &&
                    prepared.keys == session.labels.toSet()) {
                    "Incomplete early protected alignment"
                }
                require(media.all { item ->
                    val candidate = prepared[item.label]?.item
                    candidate != null && candidate.bytes === item.bytes && candidate.report === item.report
                }) { "Early prepared media identity changed" }
                requireCaptureCurrent(::current)
                if (firstUnitsCommitted) return@synchronized
                // No POC cursor advances until every selected source has
                // passed the strict extractor and the final identity check.
                val version=session.composedFragments
                publishPrepared(session,session.labels.map { prepared.getValue(it).window }) {
                    tryCompose(session, earlyNative=earlyNative.takeIf{acceptsPrefixes&&
                        geometry?.epoch==session.nativeEpoch.get()}, earlyTrial=trial,
                        earlyPictures=earlyPictures.takeIf{acceptsPrefixes&&geometry?.epoch==session.nativeEpoch.get()},
                        earlyGeometry=geometry) {
                        !session.retired && isCurrent()
                    }
                }
                coldCommitted=session.composedFragments!=version
                if(coldCommitted) assembledPictures=earlyPictures.matched
                Unit
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!session.retired && sessionIndex[session.group] === session && isCurrent())
                    stateFailure(session, (error.message ?: error.javaClass.simpleName)
                        .filter { it.isLetterOrDigit() || it in " .,:;_-/()" }.take(450))
                throw error
            } finally { close() }
        }

        @Synchronized override fun close(): Unit = synchronized(ProtectedHevcLiveComposition) {
            if (!closed) {
                closed = true
                try{
                    if(pictureAttempts>0 && app.grandvisor.DiagnosticLogs.recording) {
                        android.util.Log.i("GrandVisorSingleDecoder",
                            "PROTECTED_STAGED_PICTURES attempted=$pictureAttempts matched=${earlyPictures.matched} " +
                                "assembledAfterFullValidation=$assembledPictures discarded=${pictureAttempts-assembledPictures}")
                    }
                    prefixes.values.forEach { it.close() }
                    prefixes.clear()
                    prepared.values.forEach { it.window.close() }
                    prepared.clear()
                    firstUnits.values.forEach {
                        it.candidate.window.close()
                        it.candidate.item.bytes.fill(0)
                    }
                    firstUnits.clear()
                }finally{
                    prefixInputs.values.forEach(FeedState::clearAll)
                    prefixInputs.clear()
                    try{earlyPictures.close()}finally{
                        try{earlyNative?.clear()}finally{
                            try{reservation?.close()}finally{
                                if(coldOwner!=null&&session.coldOwner===coldOwner){
                                    if(coldCommitted)session.coldOwner=null
                                    else session.clear()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun status(group: String): String = sessionIndex[group]?.takeUnless{it.retired}?.let { session ->
        buildString {
            append(session.status)
            append("; feeds=")
            append(session.labels.joinToString(","))
            append("; composedFragments=")
            append(session.composedFragments)
            session.lastFailure?.let {
                append("; lastReject=")
                append(it)
            }
        }
    } ?: "PROTECTED_COMPOSITION_NOT_SELECTED"

    /** Typed access for preflight, so callers do not parse the diagnostic status string. */
    fun rejectionReason(group: String): String? = sessionIndex[group]?.takeUnless{it.retired}?.lastFailure

    /** Returns the latest output for diagnostics and one-fragment playback. */
    @Synchronized
    fun latestOutput(group: String): OutputSegment? {
        val session = sessions[group]?.takeUnless{it.retired} ?: return null
        val init = session.outputInitializationSegment ?: return null
        val output = session.outputHistory.lastOrNull() ?: return null
        return OutputSegment(
            initializationSegment = init.copyOf(),
            mediaFragment = output.copyMediaBytes(),
            timescale = output.timescale,
            baseDecodeTimeTicks = output.baseDecodeTimeTicks,
            sampleCount = output.sampleCount,
            width = output.width,
            height = output.height,
            alignmentOffsetsMillis = output.alignmentOffsetsMillis.toMap()
        )
    }

    /** A bounded rolling output window for the live DASH representation. */
    @Synchronized
    fun outputWindow(group: String, shareNative: Boolean = false): OutputWindow? {
        val session = sessions[group]?.takeUnless{it.retired} ?: return null
        val init = session.outputInitializationSegment ?: return null
        if (session.outputHistory.isEmpty()) return null
        val initialization = init.copyOf()
        val retained = ArrayList<OutputFragment>(session.outputHistory.size)
        try {
            session.outputHistory.forEach { fragment ->
                retained += if (shareNative) fragment.detached()
                    else fragment.legacyDetached()
            }
            return OutputWindow(initialization, retained, session.sourceGeometry, session.composedFragments)
        } catch (failure: Throwable) {
            initialization.fill(0)
            retained.forEach(OutputFragment::zero)
            throw failure
        }
    }

    @Synchronized
    fun latestOutputStartUs(group: String): Long? = sessions[group]?.takeUnless{it.retired}?.outputHistory?.lastOrNull()?.let {
        CmafWindowTiming.ticksToUs(it.baseDecodeTimeTicks, it.timescale)
    }

    @Synchronized
    fun outputTiming(group: String): CmafWindowTiming? = sessions[group]?.takeUnless{it.retired}?.let { CmafWindowTiming.from(it.outputHistory) }

    fun hasOutput(group: String): Boolean = sessionIndex[group]?.takeUnless{it.retired}?.hasPublishedOutput == true

    /**
     * Monotonically increasing output publication count. Unlike decode
     * timestamps, this cannot repeat on discontinuity or POC epoch changes.
     * It is volatile metadata, never a protected sample or key.
     */
    fun latestOutputVersion(group: String): Long? = sessionIndex[group]?.takeUnless{it.retired}?.let {
        if (it.hasPublishedOutput) it.composedFragments else null
    }

    private fun cacheInitialization(
        group: String,
        label: String,
        bytes: ByteArray,
        report: CmafBoxInspector.Report
    ) {
        require(bytes.isNotEmpty() && bytes.size <= MAX_INIT_BYTES) {
            "active CMAF initialization segment exceeds its memory bound"
        }
        require(report.initializationSegmentPresent) {
            "only complete initialization responses can be cached"
        }
        val groupCache = pendingInitializations.getOrPut(group) { linkedMapOf() }
        groupCache.remove(label)?.zero()
        groupCache[label] = PendingInitialization(bytes.copyOf(), report)
        while (groupCache.size > MAX_PENDING_FEEDS_PER_GROUP) {
            val oldest = groupCache.keys.first()
            groupCache.remove(oldest)?.zero()
        }
        while (pendingInitializations.size > MAX_PENDING_GROUPS) {
            val oldestGroup = pendingInitializations.keys.first()
            pendingInitializations.remove(oldestGroup)?.values?.forEach(PendingInitialization::zero)
        }
        publishPendingIndex()
    }

    private fun captureInitialization(
        session: Session,
        state: FeedState,
        bytes: ByteArray,
        report: CmafBoxInspector.Report
    ) {
        require(bytes.isNotEmpty() && bytes.size <= MAX_INIT_BYTES) {
            "initialization segment is empty or exceeds its memory bound"
        }
        val videoTracks = report.tracks.filter { it.handler == "vide" }
        require(videoTracks.size == 1) {
            "active initialization must contain exactly one video track"
        }
        val track = videoTracks.single()
        require(track.encrypted && track.sampleEntry == "encv" &&
            track.originalFormat in setOf("hvc1", "hev1") &&
            track.protectionScheme == "cbcs" &&
            track.trackEncryption?.defaultIsProtected == true) {
            "active representation is not protected CBCS HEVC"
        }
        val configuration = requireNotNull(track.hevcConfiguration) {
            "active protected HEVC hvcC is missing"
        }
        require(configuration.parameterSetErrors.isEmpty() &&
            configuration.rawVpsNals.size == 1 &&
            configuration.rawSpsNals.size == 1 &&
            configuration.rawPpsNals.size == 1 &&
            configuration.vps.size == 1 &&
            configuration.sps.size == 1 &&
            configuration.pps.size == 1) {
            "active hvcC does not contain one parsed VPS/SPS/PPS triplet"
        }
        val encryption = requireNotNull(track.trackEncryption)
        require(encryption.defaultKidIdentity != null &&
            encryption.perSampleIvSize in setOf(0, 8, 16)) {
            "active tenc protection defaults are incomplete"
        }
        if (encryption.perSampleIvSize == 0) {
            require(encryption.constantIvSize in setOf(8, 16) &&
                encryption.constantIvIdentity != null) {
                "active tenc constant-IV configuration is incomplete"
            }
        }
        ProtectedCmafSampleGroupCompatibility.requireTrackSafe(
            track, "active protected F1 initialization"
        )

        val signature = RepresentationSignature(
            track.trackId, track.width, track.height, track.timescale, track.originalFormat,
            configuration.nalLengthSize, configuration.parameterSetFingerprints.toList(), encryption
        )
        // The source byte identity includes signalling that is absent from
        // codec fingerprints (e.g. a changed PSSH with an unchanged KID).
        val changed=state.representationSignature != signature ||
            state.initializationSegment?.contentEquals(bytes)!=true
        if (changed) {
            val replacement=bytes.copyOf()
            session.invalidateNativeProof()
            session.progressiveGeometry=null
            session.successorParameters=null
            // An offered empty slot is intentionally set up before initial
            // capture. Keep it until the first exact layout comparison, but
            // discard all stale parameter evidence on a source replacement.
            if(state.initializationSegment!=null){
                session.stagedParameterKey=null
                session.outputParametersKey=null
                session.outputParameters=null
                session.nativeOutputParameters=null
                session.nativeParameterEpoch=-1L
            }
            // The aligner compares epochs across every source. Resetting just
            // the rotated label would leave it permanently one epoch behind.
            val reset=if(state.initializationSegment!=null)session.feeds.values else listOf(state)
            for (input in reset) {
                input.clearWindow()
                input.pocTracker.reset()
                input.nextSequenceOrdinal=0L
                input.sawCodedPicture=false
                input.afterEndOfSequence=false
            }
            session.lastComposedMasterSequenceOrdinal=-1L
            state.formatRevision++
            state.initializationSegment?.fill(0)
            state.initializationSegment=replacement
            // The installed output remains intact until a complete replacement
            // passes all checks. Readers continue to use its own init/history.
        }
        state.recordMemory()
        state.initializationReport = report
        state.track = track
        state.representationSignature = signature
        state.sourceRevision++
        session.status = "ACTIVE_PROTECTED_CBCS_HEVC_INIT_CAPTURED"
        session.lastFailure = null
    }

    private class PreparedWindow(
        val state:FeedState,
        val tracker:HevcPocTracker,
        val nextOrdinal:Long,
        val sawCodedPicture:Boolean,
        val afterEndOfSequence:Boolean,
        val pictures:List<HevcPictureSequenceAligner.PictureSample>,
        val buffers:Map<Long,BufferedPicture>
    ):AutoCloseable {
        private var transferred=false
        init {
            app.grandvisor.MediaMemoryAccounting.process.record(this,
                app.grandvisor.MediaMemoryAccounting.Kind.PROTECTED_SOURCE,
                buffers.values.sumOf { it.sampleBytes.size.toLong() + (it.perSampleIvBytes?.size ?: 0) })
        }
        private fun uncharge() = app.grandvisor.MediaMemoryAccounting.process.record(this,
            app.grandvisor.MediaMemoryAccounting.Kind.PROTECTED_SOURCE, 0L)
        fun stage(session:Session){
            check(!transferred)
            val target=session.feeds.getValue(state.label)
            target.clearWindow()
            target.picturesByOrdinal.putAll(buffers)
            target.window=pictures
            transferred=true
            uncharge()
            target.recordMemory()
            session.status="PROTECTED_F1_SAMPLE_WINDOW_CAPTURED"
            session.lastFailure=null
        }
        fun advance(session:Session){
            val target=session.feeds.getValue(state.label)
            target.pocTracker.commitFrom(tracker)
            target.nextSequenceOrdinal=nextOrdinal
            target.sawCodedPicture=sawCodedPicture
            target.afterEndOfSequence=afterEndOfSequence
        }
        override fun close(){
            if(!transferred)buffers.values.forEach(BufferedPicture::zero)
            uncharge()
        }
    }

    /** Caller owns the composition monitor. Never advance a replay cursor
     * for a rejected or superseded group, even if every source parsed. */
    private inline fun publishPrepared(session:Session,windows:List<PreparedWindow>,compose:()->Unit) {
        val before=session.composedFragments
        try {
            windows.forEach { it.stage(session) }
            compose()
            session.lastFailure?.let { throw PermanentCaptureException("Protected composition rejected: $it") }
        } finally {
            if(session.composedFragments!=before) windows.forEach { it.advance(session) }
            else session.feeds.values.forEach(FeedState::clearWindow)
        }
    }

    private fun captureMediaFragment(
        session: Session,
        state: FeedState,
        bytes: ByteArray,
        report: CmafBoxInspector.Report
    ) {
        // Media3 observers deliver sources independently. Queue at most one
        // candidate per label. No source may advance POC on its own or reuse
        // the previous committed group as evidence for a fresh publication.
        state.clearWindow()
        state.pendingResponse=prepareMediaFragment(state,bytes,report)
        val ready=session.feeds.values.map { it.pendingResponse ?: return }
        session.feeds.values.forEach { it.pendingResponse=null }
        try {
            publishPrepared(session,ready) { tryCompose(session) }
        } finally {
            ready.forEach(PreparedWindow::close)
        }
    }

    private fun prepareMediaFragment(
        state:FeedState,bytes:ByteArray,report:CmafBoxInspector.Report,
        isCurrent:()->Boolean={true}
    ):PreparedWindow {
        val initBytes = requireNotNull(state.initializationSegment)
        requireNotNull(state.initializationReport)
        require(bytes.isNotEmpty() && bytes.size <= MAX_FRAGMENT_BYTES)
        val hevc = requireNotNull(state.track?.hevcConfiguration)
        val fragmentMetadata = report.fragments.singleOrNull()
            ?: throw IllegalArgumentException("active media response must contain exactly one CMAF track fragment")
        require(fragmentMetadata.sampleCount in 1..MAX_FRAGMENT_SAMPLE_COUNT &&
            fragmentMetadata.trackId == state.track?.trackId)
        val selectedIndices = (0 until fragmentMetadata.sampleCount).toSet()
        return SampleWindowBuilder(state, isCurrent).use { builder ->
            val info = ProtectedHevcCmafSampleExtractor.forEachSample(
                initializationSegment = initBytes,
                mediaFragment = bytes,
                sampleIndices = selectedIndices,
                context = "F1 protected feed " + state.label,
                validatedConfiguration = hevc,
                isCurrent = isCurrent
            ) { fragmentInfo, sample -> builder.accept(fragmentInfo, sample) }
            builder.finish(info)
        }
    }

    private class SampleWindowBuilder(
        private val state:FeedState,
        private val isCurrent:()->Boolean,
        private val stageNative:((ByteArray,ProtectedHevcSampleLayout.Report,ProtectedHevcAccessUnitInspector.Report)->Unit)?=null
    ):AutoCloseable {
        private val activeTrack = requireNotNull(state.track)
        private val hevc = requireNotNull(activeTrack.hevcConfiguration)
        private val sps = hevc.sps.single()
        private val workingTracker = state.pocTracker.fork()
        private var nextOrdinal = state.nextSequenceOrdinal
        private var sawCodedPicture = state.sawCodedPicture
        private var afterEndOfSequence = state.afterEndOfSequence
        private val currentPictures = mutableListOf<HevcPictureSequenceAligner.PictureSample>()
        private val currentBuffers = linkedMapOf<Long, BufferedPicture>()
        private var expectedDts:Long?=null
        private var visited = 0
        private var transferred = false
        private var ownedBytes=0L
        fun picturesForAlignment():List<HevcPictureSequenceAligner.PictureSample> = currentPictures.toList()
        fun pictureAt(ordinal:Long):BufferedPicture?=currentBuffers[ordinal]
        fun accept(fragmentInfo:ProtectedHevcCmafSampleExtractor.ExtractedFragmentInfo,
                   sample:ProtectedHevcCmafSampleExtractor.ExtractedSample) {
            check(!transferred)
            requireCaptureCurrent(isCurrent)
            if (visited == 0) {
                val actual = fragmentInfo.track
                val original = requireNotNull(actual.hevcConfiguration)
                // The extractor hands off the verified in-band HEV1 configuration
                // with *original* track encryption values, never the unresolved
                // source hvcC or an unverified representation.
                require(actual.trackId == activeTrack.trackId &&
                    actual.trackEncryption == activeTrack.trackEncryption &&
                    actual.protectionScheme == activeTrack.protectionScheme &&
                    original.nalLengthSize == hevc.nalLengthSize &&
                    original.parameterSetFingerprints == hevc.parameterSetFingerprints) {
                    "media fragment does not match the captured verified HEVC/CBCS representation"
                }
            }
            visited++
            val index = sample.sampleIndex
            val timing = fragmentInfo.fragment.sampleTimings.getOrNull(index)
                ?: throw IllegalArgumentException("sample timing row is missing")
            val dts = requireNotNull(timing.decodeTimeTicks)
            val duration = requireNotNull(timing.durationTicks)
            require(index==visited-1 && dts==(expectedDts ?: fragmentInfo.baseDecodeTimeTicks) && duration>0L) {
                "discontinuous protected decode sequence"
            }
            expectedDts=Math.addExact(dts,duration)
            val encryption = fragmentInfo.fragment.sampleEncryptionMetadata.getOrNull(index)
                ?: throw IllegalArgumentException("sample encryption row is missing")
            val ranges = requireNotNull(encryption.subsampleRanges) {
                "sample has no explicit CBCS subsample map"
            }
            val sampleLayout = ProtectedHevcSampleLayout.inspect(
                sample = sample.sampleBytes,
                nalLengthSize = hevc.nalLengthSize,
                subsampleRanges = ranges,
                context = "F1 protected feed " + state.label + " sample " + index
            )
            val accessUnit = ProtectedHevcAccessUnitInspector.inspectLengthPrefixedSample(
                sample = sample.sampleBytes,
                layout = sampleLayout,
                sps = sps,
                pps = hevc.pps.single(),
                vps = hevc.vps.single(),
                context = "F1 protected feed " + state.label + " sample " + index
            )
            require(accessUnit.slices.isNotEmpty()) {
                "sample contains no parsed independent HEVC slice"
            }
            timing.sampleFlags?.let { flags ->
                if ((flags and 0x03010000L)==0x02000000L)
                    require(accessUnit.isRandomAccessPicture) { "Independent sample flag on a dependent picture" }
            }
            val header = accessUnit.slices.first().header
            val pocLsb = header.picOrderCntLsb
                ?: if (header.nalUnitType in 19..20) 0 else null
            require(pocLsb != null) {
                "sample has no usable POC LSB in its clear slice header"
            }
            val noRaslOutputFlag = when {
                header.nalUnitType in 16..20 -> true
                header.nalUnitType in 21..23 ->
                    !sawCodedPicture || afterEndOfSequence
                else -> false
            }
            val trackerBefore = workingTracker.fork()
            val fullPoc = workingTracker.derive(
                nalUnitType = header.nalUnitType,
                temporalIdPlus1 = header.temporalIdPlus1,
                pocLsb = pocLsb,
                log2MaxPocLsb = sps.log2MaxPicOrderCntLsb,
                noRaslOutputFlag = noRaslOutputFlag
            )
            val hasVerifiedAnchor = workingTracker.hasIrapAnchor &&
                workingTracker.irapAnchorPictureOrderCount != null
            val anchorPoc = workingTracker.irapAnchorPictureOrderCount
            val pictureIdentity = HevcPictureIdentityCompatibility.identify(header, fullPoc)
            val currentOrdinal = nextOrdinal
            nextOrdinal = Math.addExact(nextOrdinal, 1L)

            val firstVclNalIndex = accessUnit.slices.minOf { it.nalIndex }
            val endOfSequenceAfterPicture = accessUnit.nals.any {
                it.index > firstVclNalIndex && it.nalType in 36..37
            }
            afterEndOfSequence = endOfSequenceAfterPicture
            sawCodedPicture = true

            if (hasVerifiedAnchor && anchorPoc != null) {
                val picture = HevcPictureSequenceAligner.PictureSample(
                    sampleIndex = index,
                    timing = timing.copy(),
                    picture = pictureIdentity,
                    irapAnchorPictureOrderCount = anchorPoc,
                    irapEpochOrdinal = workingTracker.irapEpochOrdinal,
                    sequenceSampleOrdinal = currentOrdinal,
                    fragmentBaseDecodeTimeTicks =
                        requireNotNull(fragmentInfo.fragment.baseDecodeTimeTicks)
                )
                val buffered = BufferedPicture(
                    picture = picture,
                    // The extractor has already validated the whole CBCS
                    // range and HEVC picture identity. Transfer ownership
                    // rather than allocating a second multi-MB copy for
                    // every single 50fps source sample.
                    sampleBytes = sample.takeVerifiedSampleBytes(),
                    perSampleIvBytes = sample.perSampleIvBytes?.copyOf(),
                    perSampleIvIdentity = encryption.ivIdentity,
                    track = fragmentInfo.track,
                    fragment = fragmentInfo.fragment,
                    noRaslOutputFlag = noRaslOutputFlag,
                    pocTrackerBefore = trackerBefore,
                    inspection = if (currentBuffers.size<32 && sampleLayout.nals.size<=16 &&
                        sampleLayout.protectionRanges.size<=84) VerifiedSample(
                            sample.sampleBytes,fragmentInfo.track,fragmentInfo.fragment,index,sampleLayout,accessUnit)
                        else null
                )
                currentPictures += picture
                currentBuffers[currentOrdinal] = buffered
            }

            val staged=currentBuffers[currentOrdinal]
            if(staged!=null){
                ownedBytes+=staged.sampleBytes.size.toLong()+(staged.perSampleIvBytes?.size?:0)
                if (stageNative!=null || visited==1 || visited%16==0)
                    app.grandvisor.MediaMemoryAccounting.process.record(this,
                        app.grandvisor.MediaMemoryAccounting.Kind.PROTECTED_SOURCE,ownedBytes)
                stageNative?.invoke(staged.sampleBytes,sampleLayout,accessUnit)
            }
        }

        fun finish(info:ProtectedHevcCmafSampleExtractor.ExtractedFragmentInfo):PreparedWindow {
            check(!transferred)
            requireCaptureCurrent(isCurrent)
            require(visited == info.fragment.sampleCount && visited > 0) {
                "not every sample in the active CMAF fragment was inspected"
            }
            require(currentPictures.size <= MAX_FRAGMENT_SAMPLE_COUNT) {
                "protected picture window exceeds the supported sample count"
            }
            val decodeTimeBase = requireNotNull(info.baseDecodeTimeTicks)
            require(info.fragment.baseDecodeTimeTicks == decodeTimeBase &&
                info.timescale == activeTrack.timescale) {
                "active media fragment timescale/tfdt does not match its initialization segment"
            }
    
    
            // A real 96-sample F1 window may cross multiple IDRs; duplicate
            // numeric POCs in distinct epochs must not be called ambiguous.
            if (app.grandvisor.DiagnosticLogs.recording) {
                val epochCounts = linkedMapOf<Long, Int>()
                val uniqueEpochPocs = HashSet<Pair<Long, Long>>(currentPictures.size)
                val uniquePocs = HashSet<Long>(currentPictures.size)
                var duplicateEpochKeys = 0
                for (picture in currentPictures) {
                    val epoch = picture.irapEpochOrdinal
                    epochCounts[epoch] = (epochCounts[epoch] ?: 0) + 1
                    if (!uniqueEpochPocs.add(epoch to picture.picture.pictureOrderCount)) duplicateEpochKeys++
                    uniquePocs.add(picture.picture.pictureOrderCount)
                }
                val rawDuplicatePocs = currentPictures.size - uniquePocs.size
                android.util.Log.i("GrandVisorSingleDecoder",
                    "REAL_PROTECTED_POC_EPOCHS feed=${state.label} samples=${currentPictures.size} " +
                        "epochs=${epochCounts.size} perEpoch=${epochCounts.values.joinToString(",")} " +
                        "rawDuplicatePocs=${rawDuplicatePocs} " +
                        "sameEpochDuplicates=${duplicateEpochKeys} " +
                        "firstEpoch=${currentPictures.firstOrNull()?.irapEpochOrdinal} " +
                        "lastEpoch=${currentPictures.lastOrNull()?.irapEpochOrdinal}")
            }
            val prepared=PreparedWindow(state,workingTracker,nextOrdinal,sawCodedPicture,
                afterEndOfSequence,currentPictures.toList(),currentBuffers)

            transferred=true
            app.grandvisor.MediaMemoryAccounting.process.record(this,
                app.grandvisor.MediaMemoryAccounting.Kind.PROTECTED_SOURCE,0L)
            return prepared
        }
        override fun close(){
            if(!transferred)currentBuffers.values.forEach(BufferedPicture::zero)
            app.grandvisor.MediaMemoryAccounting.process.record(this,
                app.grandvisor.MediaMemoryAccounting.Kind.PROTECTED_SOURCE,0L)
        }
    }

    private fun asFeedSample(session:Session,label:String,index:Int,buffered:BufferedPicture,
                             outputTileStarts:List<Int>)=ProtectedHevcPictureComposer.FeedSample(
        feedId=label,sampleBytes=buffered.sampleBytes,track=buffered.track,fragment=buffered.fragment,
        sampleIndex=buffered.picture.sampleIndex,sourceTileIndex=session.sourceTileIndices[index],
        destinationAddress=outputTileStarts[index],pocTracker=buffered.pocTrackerBefore.fork(),
        noRaslOutputFlag=buffered.noRaslOutputFlag,
        sequenceSampleOrdinal=buffered.picture.sequenceSampleOrdinal,
        fragmentBaseDecodeTimeTicks=buffered.picture.fragmentBaseDecodeTimeTicks,
        inspection=buffered.inspection)

    private fun tryCompose(session: Session, earlyNative:NativeProtectedPlan.EarlySlices?=null,
                           earlyTrial:app.grandvisor.PlanRProduction.Trial?=null,
                           earlyPictures:ProtectedProgressivePictureCache<BufferedPicture,ProtectedHevcPictureComposer.PlannedPicture>?=null,
                           earlyGeometry:ProgressiveGeometry?=null,
                           isCurrent:()->Boolean={true}) {
        if(session.retired)return
        requireCaptureCurrent(isCurrent)
        android.os.Trace.beginSection("PitwallProtectedCmafCompose")
        try {
        val composeStartedNs = System.nanoTime()
        val composeStartedCpuNs = android.os.Debug.threadCpuTimeNanos()
        val measure=app.grandvisor.DiagnosticLogs.recording
        val allocatedAtStart = if(measure) android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() else null
        val gcAtStart = if(measure) android.os.Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() else null
        if (session.feeds.values.any { it.window.size < MIN_ALIGN_PICTURES }) {
            session.status = "WAITING_FOR_FIVE_ALIGNED_PROTECTED_F1_PICTURES"
            return
        }
        val windows = session.labels.map { label ->
            val feed = session.feeds.getValue(label)
            val timescale = requireNotNull(feed.track?.timescale)
            HevcPictureSequenceAligner.FeedWindow(
                feedId = label,
                timescale = timescale,
                samples = feed.window
            )
        }
        // One coordinated preflight on the REAL encrypted F1 source, before alignment
        // can return early. This checks independent failure dimensions in the same
        // attempt; we must not require another build just to discover a different
        // source-wide crypto or HEVC geometry incompatibility.
        val protectionProfiles = session.labels.map { label ->
            requireNotNull(session.feeds.getValue(label).track?.trackEncryption) {
                "Missing real CBCS track encryption metadata for $label"
            }
        }
        val masterProtection = protectionProfiles.first()
        val protectionShapeMatches = protectionProfiles.all {
            it.copy(defaultKidIdentity = null, constantIvIdentity = null) ==
                masterProtection.copy(defaultKidIdentity = null, constantIvIdentity = null)
        }
        val keyIdentitiesMatch = protectionProfiles.all {
            it.defaultKidIdentity == masterProtection.defaultKidIdentity &&
                it.constantIvIdentity == masterProtection.constantIvIdentity
        }
        val configs = session.labels.map { label ->
            requireNotNull(session.feeds.getValue(label).track?.hevcConfiguration) {
                "Protected HEVC configuration is unavailable for $label"
            }
        }
        val codingParametersCompatible = configs.drop(1).all { candidate ->
            HevcParameterSetCompatibility.compare(
                configs.first().vps.single(), configs.first().sps.single(),
                configs.first().pps.single(),
                candidate.vps.single(), candidate.sps.single(), candidate.pps.single()
            ).compatible
        }
        val mixedSizes = configs.map { it.sps.single().width to it.sps.single().height }
            .distinct().size > 1
        val profileKey = configs.map { it.parameterSetFingerprints }
        val stableProfile = profileKey.all { it.isNotEmpty() }
        val atlasCacheHit = mixedSizes && session.fullPictures && stableProfile &&
            session.mixedAtlasKey == profileKey && session.mixedAtlas != null
        val mixedPlan = if (mixedSizes && session.fullPictures) {
            if (atlasCacheHit) session.mixedAtlas else {
                val plan = HevcMixedArchiveAtlasPlan.choose(
                    configs.map { c ->
                        HevcMixedArchiveAtlasPlan.Source(
                            c.vps.single(), c.sps.single(), c.pps.single()
                        )
                    }, maximumWidth = 4096,
                    maximumHeight = HevcArchiveAtlasPlan.MAX_CODED_HEIGHT
                )
                if (stableProfile && plan != null) {
                    session.mixedAtlasKey = profileKey
                    session.mixedAtlas = plan
                }
                plan
            }
        } else null
        if (mixedSizes && session.fullPictures) android.util.Log.i(
            "GrandVisorSingleDecoder", "PROTECTED_ATLAS_PLAN cacheHit=$atlasCacheHit " +
                "feeds=${session.labels.size} codedSizes=${configs.map { it.sps.single().width to it.sps.single().height }}")
        if (app.grandvisor.DiagnosticLogs.recording) {
            val sourceCoded = configs.joinToString(",") {
                "${it.sps.single().width}x${it.sps.single().height}"
            }
            android.util.Log.i("GrandVisorSingleDecoder",
                "REAL_PROTECTED_PIPELINE_AUDIT feeds=${session.labels.size} " +
                    "samples=${windows.joinToString(",") { it.samples.size.toString() }} " +
                    "epochs=${windows.joinToString(",") {
                        it.samples.map { sample -> sample.irapEpochOrdinal }.distinct().size.toString()
                    }} coded=$sourceCoded " +
                    "tencShapeMatch=$protectionShapeMatches kidMatch=$keyIdentitiesMatch " +
                    "codingToolsMatch=$codingParametersCompatible mixedSizes=$mixedSizes " +
                    "fullPictures=${session.fullPictures} " +
                    "mixedAtlasFit=${if (mixedSizes) mixedPlan != null else "NOT_NEEDED"} " +
                    "ivMatch=AWAITING_PICTURE_ALIGNMENT " +
                    "drmKeysOrIvsLogged=false")
        }
        val alignmentStartedNs = System.nanoTime()
        val proof = HevcPictureSequenceAligner.align(
            feeds = windows,
            minimumConsecutivePictures = MIN_ALIGN_PICTURES,
            context = "Live protected F1 feed alignment",
            verifySingleProgramme = session.reserveProgrammeSlot,
        )
        val alignmentElapsedMs = (System.nanoTime() - alignmentStartedNs) / 1_000_000L
        if (!proof.compatible || !HevcPictureSequenceAligner.isAuthentic(proof)) {
            session.status = "LIVE_PROTECTED_F1_ALIGNMENT_REJECTED"
            session.lastFailure = buildList {
                addAll(proof.reasons)
                if (!protectionShapeMatches) add("CBCS default patterns or IV sizes differ")
                if (!keyIdentitiesMatch) add("source feeds have different protected KIDs")
                if (!codingParametersCompatible) add("HEVC coding tools differ across sources")
                if (mixedSizes && mixedPlan == null) add("mixed-resolution atlas has no conforming tile placement")
            }.joinToString("; ").take(450)
            return
        }

        val masterFeedId = session.labels.first()
        val newMatches = proof.matches.filter { match ->
            val ordinal = match.sampleEvidenceByFeed[masterFeedId]?.sequenceSampleOrdinal
            ordinal != null && ordinal > session.lastComposedMasterSequenceOrdinal
        }
        if (newMatches.isEmpty()) {
            session.status = "LIVE_PROTECTED_F1_ALIGNMENT_STABLE_NO_NEW_PICTURES"
            session.lastFailure = null
            return
        }

        // This final, per-picture crypto test uses precisely the sample pairs
        // attested by the epoch-aware alignment proof, never guessed indices.
        val differentSampleIvCount = newMatches.count { match ->
            var reference: ProtectedValueFingerprint? = null
            var referencePresent = false
            var mismatch = false
            session.labels.forEachIndexed { feedIndex, label ->
                val ordinal = match.sampleEvidenceByFeed.getValue(label).sequenceSampleOrdinal
                val fingerprint = session.feeds.getValue(label).picturesByOrdinal[ordinal]
                    ?.perSampleIvIdentity ?: if (protectionProfiles[feedIndex].perSampleIvSize == 0) {
                    null
                } else {
                    throw IllegalArgumentException(
                        "Aligned protected sample IV evidence is missing for $label"
                    )
                }
                if (!referencePresent) {
                    reference = fingerprint
                    referencePresent = true
                } else if (reference != fingerprint) {
                    mismatch = true
                }
            }
            mismatch
        }
        android.util.Log.i("GrandVisorSingleDecoder",
            "REAL_PROTECTED_SINGLE_SENC_PREFLIGHT feeds=${session.labels.size} " +
                "alignedPictures=${newMatches.size} tencShapeMatches=${protectionShapeMatches} " +
                "kidMatches=${keyIdentitiesMatch} ivMismatches=${differentSampleIvCount} " +
                "ciphertextUnchanged=true")
        require(protectionShapeMatches && keyIdentitiesMatch && differentSampleIvCount == 0) {
            "Source feeds have incompatible per-feed CBCS keys, IVs or encryption patterns; " +
                "one protected output sample cannot carry multiple per-tile crypto identities"
        }

        val firstState = session.feeds.getValue(masterFeedId)
        val firstTrack = requireNotNull(firstState.track)
        val firstHevc = requireNotNull(firstTrack.hevcConfiguration)
        val layout=outputLayout(session,configs,mixedPlan,mixedSizes,codingParametersCompatible)
        val sourceVps=firstHevc.rawVpsNals.single()
        val sourceSps=firstHevc.rawSpsNals.single()
        val sourcePps=firstHevc.rawPpsNals.single()
        val outputRequest=layout.request
        val outputParameters=layout.parameters
        val outputSps=layout.geometry.outputSps
        val outputPps=layout.geometry.outputPps
        val outputWidth=layout.width
        val outputHeight=layout.height
        val gridColumns=layout.columns
        val outputSignature = listOf(
            session.labels.map { session.feeds.getValue(it).formatRevision },
            outputRequest,
            session.labels.size,
            session.sourceTileIndices,
            session.fullPictures,
            outputWidth,
            outputHeight,
            mixedPlan?.cells,
            outputParameters.vps.contentHashCode(),
            outputParameters.sps.contentHashCode(),
            outputParameters.pps.contentHashCode()
        )
        val replacing=session.outputRepresentationSignature!=outputSignature ||
            session.outputInitializationSegment==null
        var candidateInit:ByteArray?=null
        try {
        if (replacing) {
            candidateInit = ProtectedHevcCmafInitSegmentWriter.rewrite(
                source = requireNotNull(firstState.initializationSegment),
                output = outputParameters,
                context = "Live protected F1 composed initialization",
                requireNativeOutput = session.requireNativeOutput)
        }
        val outputTileStarts=layout.geometry.outputTileStarts

        val composedSamples = mutableListOf<ProtectedHevcCmafFragmentWriter.Sample>()
        val outputBytesToClear = mutableListOf<ByteArray>()
        val plannedPictures = mutableListOf<ProtectedHevcPictureComposer.PlannedPicture>()
        val nativeEpoch = session.nativeEpoch.get()
        // A rejection is local to the failed publication, not an instruction
        // to use JVM for the rest of the race. Every later group revalidates.
        if (session.requireNativeOutput) session.nativeHeaderRejected = false
        fun nativeEnabled() = !session.retired && session.nativeHeaderRequested && !session.nativeHeaderRejected &&
            session.nativeEpoch.get() == nativeEpoch
        // Prove and retain the native-generated clear output parameters for
        // the current representation/preference epoch. The initialization
        // remains byte-identical to the existing authorized JVM rewrite.
        if (session.requireNativeOutput) {
            session.nativeOutputParameters = outputParameters
            session.nativeParameterEpoch = nativeEpoch
        } else if (nativeEnabled()) {
            val cached = session.nativeOutputParameters
            val exact = session.nativeParameterEpoch == nativeEpoch && cached != null &&
                cached.vps.contentEquals(outputParameters.vps) &&
                cached.sps.contentEquals(outputParameters.sps) &&
                cached.pps.contentEquals(outputParameters.pps)
            if (!exact) {
                val native = NativeProtectedPlan.matchingOutputParameters(
                    listOf(sourceVps, sourceSps, sourcePps), outputRequest, outputParameters)
                if (nativeEnabled()) {
                    if (native == null) {
                        session.nativeHeaderRejected = true
                        session.nativeVerifiedEpoch = -1L
                    } else {
                        session.nativeOutputParameters = native
                        session.nativeParameterEpoch = nativeEpoch
                    }
                }
            }
        }
        val directNative = nativeEnabled() && (session.requireNativeOutput || session.nativeVerifiedEpoch == nativeEpoch)
        val nativePlan = if (nativeEnabled() && session.nativeParameterEpoch == nativeEpoch)
            requireNotNull(session.nativeOutputParameters).let { nativeParameters ->
            NativeProtectedPlan(listOf(nativeParameters.vps, nativeParameters.sps, nativeParameters.pps),
                enabled = ::nativeEnabled,
                reject = {
                    if (session.nativeEpoch.get() == nativeEpoch) {
                        session.nativeHeaderRejected = true
                        session.nativeVerifiedEpoch = -1L
                    }
                },
                direct = directNative, earlySlices=earlyNative, requireNativeOutput = session.requireNativeOutput)
            }
            else null
        check(!session.requireNativeOutput || (nativePlan != null && directNative)) {
            "Protected production requires native rewriting"
        }
        val fullColumns=if(session.fullPictures&&mixedPlan==null)gridColumns else null
        val earlyGeometryMatches=nativePlan!=null&&earlyGeometry?.matches(nativeEpoch,
            listOf(outputParameters.vps,outputParameters.sps,outputParameters.pps),
            outputTileStarts,fullColumns,mixedPlan?.cells)==true
        var earlyPictureCount=0
        var earlyPictureSlices=0
        var nativeHeaderMatched = false
        var unpublished: ProtectedHevcCmafFragmentWriter.Owned? = null
        try {
            val pictureComposeStartedNs = System.nanoTime()
            var previousDecodeTime: Long? = null
            var previousDuration: Long? = null
            newMatches.forEach { match ->
                // Revocation is intentionally lock-free on the UI owner.
                // Stop at a picture boundary rather than finish obsolete
                // native/JVM work and publish it to a retired session.
                check(!session.retired){"Protected composition selection retired"}
                requireCaptureCurrent(isCurrent)
                val buffers = session.labels.map { label ->
                    val evidence = match.sampleEvidenceByFeed[label]
                        ?: throw IllegalArgumentException("alignment proof omitted feed " + label)
                    val buffered = session.feeds.getValue(label).picturesByOrdinal[
                        evidence.sequenceSampleOrdinal
                    ] ?: throw IllegalArgumentException(
                        "aligned protected sample bytes are no longer retained for feed " + label
                    )
                    require(buffered.picture.sampleIndex == evidence.sampleIndex &&
                        buffered.picture.fragmentBaseDecodeTimeTicks ==
                            evidence.fragmentBaseDecodeTimeTicks) {
                        "retained sample does not match the exact aligner fragment evidence"
                    }
                    buffered
                }
                val staged=if(earlyGeometryMatches&&nativeEnabled()&&
                    app.grandvisor.PlanRProduction.current===earlyTrial)
                    earlyPictures?.take(buffers.first().picture.sequenceSampleOrdinal,match,proof,buffers,nativeEpoch,direct=directNative)
                    else null
                val composed=if(staged!=null){
                    earlyPictureCount++
                    earlyPictureSlices+=staged.slices
                    staged.value
                }else ProtectedHevcPictureComposer.plan(
                    feeds = session.labels.mapIndexed{index,label->
                        asFeedSample(session,label,index,buffers[index],outputTileStarts)
                    },
                    outputSps = outputSps,
                    outputPps = outputPps,
                    outputNalLengthSize = 4,
                    context = "Live protected F1 picture POC " + match.fullPictureOrderCount,
                    alignmentProof = proof,
                    fullPictureColumns = if (session.fullPictures && mixedPlan == null) gridColumns else null,
                    mixedCells = mixedPlan?.cells,
                    nativePlan = nativePlan,
                    reserveProgrammeSlot = session.reserveProgrammeSlot,
                )
                plannedPictures += composed
                val masterBuffered = session.feeds.getValue(masterFeedId).picturesByOrdinal[
                    match.sampleEvidenceByFeed.getValue(masterFeedId).sequenceSampleOrdinal
                ] ?: throw IllegalArgumentException("main-feed protected sample bytes are unavailable")
                val timing = masterBuffered.picture.timing
                val currentDts = requireNotNull(timing.decodeTimeTicks)
                if (previousDecodeTime != null && previousDuration != null) {
                    require(currentDts == Math.addExact(previousDecodeTime, previousDuration)) {
                        "aligned output pictures are not contiguous on the main-feed decode timeline"
                    }
                }
                previousDecodeTime = currentDts
                previousDuration = composed.durationTicks
                val ivBytes = masterBuffered.perSampleIvBytes?.copyOf()
                ivBytes?.let(outputBytesToClear::add)
                composedSamples += ProtectedHevcCmafFragmentWriter.Sample(
                    sampleBytes = ByteArray(0),
                    subsampleRanges = composed.subsampleRanges,
                    perSampleIvBytes = ivBytes,
                    perSampleIvIdentity = masterBuffered.perSampleIvIdentity,
                    durationTicks = composed.durationTicks,
                    sampleFlags = composed.sampleFlags,
                    compositionOffsetTicks = composed.compositionOffsetTicks,
                    plannedPayload = composed.payload
                )
            }

            val pictureComposeElapsedMs = (System.nanoTime() - pictureComposeStartedNs) / 1_000_000L
            require(composedSamples.size >= MIN_ALIGN_PICTURES) {
                "fewer than five contiguous pictures survived protected slice composition"
            }
            val firstPicture = newMatches.first()
            val firstMasterEvidence = firstPicture.sampleEvidenceByFeed.getValue(masterFeedId)
            val firstMasterBuffer = firstState.picturesByOrdinal[
                firstMasterEvidence.sequenceSampleOrdinal
            ] ?: throw IllegalArgumentException("first main-feed sample is not retained")
            val sourceEncryption = requireNotNull(firstTrack.trackEncryption)
            val outputInit = requireNotNull(candidateInit ?: session.outputInitializationSegment)
            val firstComposedDts = requireNotNull(composedSamples.firstOrNull()).let {
                requireNotNull(firstMasterBuffer.picture.timing.decodeTimeTicks)
            }
            check(!session.retired){"Protected composition selection retired"}
            requireCaptureCurrent(isCurrent)
            val fragmentWriteStartedNs = System.nanoTime()
            val ownedFragment = ProtectedHevcCmafFragmentWriter.writeOwned(
                outputInitializationSegment = outputInit,
                request = ProtectedHevcCmafFragmentWriter.Request(
                    trackId = requireNotNull(firstTrack.trackId),
                    baseDecodeTimeTicks = firstComposedDts,
                    sequenceNumber = session.outputSequenceNumber,
                    perSampleIvSize = sourceEncryption.perSampleIvSize,
                    samples = composedSamples
                ),
                context = "Live protected F1 composed fragment",
                preferNativeHeader = nativeEnabled(),
                onNativeHeaderResult = { matched ->
                    nativeHeaderMatched = matched
                    if (!matched && session.nativeEpoch.get() == nativeEpoch) {
                        session.nativeHeaderRejected = true
                        session.nativeVerifiedEpoch = -1L
                    }
                },
                directNativeHeader = directNative,
                preferNativeStorage = directNative && nativeEnabled() && (session.localNativeHeader || session.castNativeHeader),
                nativeContext = session.nativeContext,
                isCurrent = { !session.retired && isCurrent() },
                requireNativeHeader = session.requireNativeOutput
            )
            unpublished = ownedFragment
            check(!session.retired){"Protected composition selection retired"}
            requireCaptureCurrent(isCurrent)
            val fragmentWriteElapsedMs = (System.nanoTime() - fragmentWriteStartedNs) / 1_000_000L
            val nativeComplete = nativePlan != null && nativeEnabled() && nativeHeaderMatched &&
                nativePlan.matchedSlices+earlyPictureSlices > 0 &&
                nativePlan.matchedMaps+earlyPictureCount == composedSamples.size &&
                (!directNative || nativePlan.matchedBatches+earlyPictureCount == composedSamples.size)
            if (nativePlan != null && app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                "GB_PROTECTED_PLANNING matchedSlices=${nativePlan.matchedSlices} " +
                    "matchedMaps=${nativePlan.matchedMaps} batches=${nativePlan.matchedBatches} " +
                    "fallback=${session.nativeHeaderRejected} direct=$directNative " +
                    "nativeComputationComplete=$nativeComplete earlyNativeSlices=${nativePlan.earlyMatchedSlices+earlyPictureSlices} " +
                    "earlyAlignedPictures=$earlyPictureCount")
            check(!session.requireNativeOutput || (nativeComplete && directNative)) {
                "Protected production rejected incomplete Rust composition; no JVM publication"
            }
            val durationTicks = composedSamples.fold(0L) { total, sample ->
                Math.addExact(total, sample.durationTicks)
            }
            val newOutput = OutputFragment(
                sequenceNumber = session.outputSequenceNumber,
                mediaFragment = ByteArray(0),
                timescale = requireNotNull(firstTrack.timescale),
                baseDecodeTimeTicks = firstComposedDts,
                durationTicks = durationTicks,
                sampleCount = composedSamples.size,
                width = outputSps.displayWidth,
                height = outputSps.displayHeight,
                alignmentOffsetsMillis = proof.offsetsByFeed.mapValues { it.value.offsetMillis },
                nativeMedia = ownedFragment.native,
                sourceSizes = session.labels.indices.associate { i ->
                    val source = configs[i].sps.single()
                    session.labels[i] to (source.displayWidth to source.displayHeight)
                },
                sharedHeapMedia = ownedFragment.heap?.let(HeapFragmentLease::take)
            )
            // Validate the new **unpublished** protected fragment together with the
            // previously retained outputs. If an 8-feed bitrate cannot hold the
            // minimum 1.5x startup lead inside our hard byte budget, reject without
            // mutating the committed history or retaining another ciphertext array.
            val nextSequence=Math.addExact(session.outputSequenceNumber,1L)
            val nextVersion=Math.addExact(session.composedFragments,1L)
            val nextOrdinal=newMatches.last().sampleEvidenceByFeed.getValue(masterFeedId).sequenceSampleOrdinal
            val evictions = try {
                ProtectedOutputHistoryPolicy.evictions(
                    if(replacing) listOf(newOutput.size) else session.outputHistory.map { it.size } + newOutput.size
                )
                .also {
                    requireCaptureCurrent(isCurrent)
                    requireCaptureCurrent { !session.retired && sessions[session.group]===session &&
                        session.nativeEpoch.get()==nativeEpoch }
                }
            } catch (failure: Throwable) {
                newOutput.zero()
                unpublished = null // The new output released the owned storage.
                throw failure
            }
            val oldInit=if(replacing)session.outputInitializationSegment else null
            val oldHistory=if(replacing)session.outputHistory.toList() else session.outputHistory.take(evictions)
            if(replacing) {
                session.outputHistory.clear()
                session.outputInitializationSegment=outputInit
                session.outputRepresentationSignature=outputSignature
                candidateInit=null
            } else repeat(evictions){session.outputHistory.removeAt(0)}
            session.outputHistory += newOutput
            unpublished=null
            session.sourceGeometry=layout.sourceGeometry
            session.outputSequenceNumber=nextSequence
            session.lastComposedMasterSequenceOrdinal=nextOrdinal
            session.composedFragments=nextVersion
            session.hasPublishedOutput=true
            oldInit?.fill(0)
            oldHistory.forEach(OutputFragment::zero)
            // Exact first-fragment differential or independent direct checks
            // are only certified once the bounded history actually owns output.
            if (nativeComplete && nativeEnabled()) {
                session.nativeVerifiedEpoch = nativeEpoch
                // Keep the exact placement used by the successfully published
                // picture. Final cache admission rechecks epoch and geometry.
                session.progressiveGeometry=layout.geometry.copy(epoch=nativeEpoch)
            }
            session.lastNativePublication = nativeComplete && nativeEnabled() && directNative
            if(session.lastNativePublication && nativePlan!=null &&
                nativePlan.earlyMatchedSlices+earlyPictureSlices>0 &&
                app.grandvisor.PlanRProduction.current===earlyTrial)
                earlyTrial?.protectedProgressive(nativePlan.earlyMatchedSlices+earlyPictureSlices,earlyPictureCount)
            // First-fragment differential results are not direct Rust
            // publications. Report cold overlap separately, after full proof.
            if(nativeComplete&&!directNative&&nativePlan!=null&&nativePlan.earlyMatchedSlices+earlyPictureSlices>0&&
                app.grandvisor.PlanRProduction.current===earlyTrial)
                earlyTrial?.protectedColdProgressive(nativePlan.earlyMatchedSlices+earlyPictureSlices,earlyPictureCount)
            android.util.Log.i("GrandVisorSingleDecoder",
                "GB_PROTECTED_PUBLICATION requested=${if (session.nativeHeaderRequested) "RUST" else "JVM"} " +
                    "actualComputation=${if (nativeComplete && nativeEnabled() && directNative) "RUST" else "JVM"} " +
                    "proof=${if (nativeComplete && !directNative) "EXACT_REFERENCE" else if (nativeComplete) "INDEPENDENT_VALIDATION" else "JVM_FALLBACK"} " +
                    "storage=${if (newOutput.nativeMedia != null) "RUST_OWNED" else "JVM"} " +
                    "payloadCopy=AUTHORIZED_BORROWED generation=$nativeEpoch")
            session.status = "REAL_PROTECTED_F1_CMAF_COMPOSED_NOT_YET_PLAYED"
            session.lastFailure = null
            if(!measure) return
            val allocated = allocatedAtStart?.let { before ->
                android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
                    ?.let { (it - before).coerceAtLeast(0L) }
            }
            val collections = gcAtStart?.let { before ->
                android.os.Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull()
                    ?.let { (it - before).coerceAtLeast(0L) }
            }
            val composeMs = (System.nanoTime() - composeStartedNs) / 1_000_000L
            val mediaMs = CmafWindowTiming.ticksToUs(newOutput.durationTicks, newOutput.timescale) / 1000L
            android.util.Log.i("GrandVisorSingleDecoder",
                "PROTECTED_CMAF_SEGMENT composeMs=$composeMs " +
                "durationMs=$mediaMs composeSlackMs=${mediaMs - composeMs} " +
                "composeSlackAt1_5xMs=${mediaMs * 2 / 3 - composeMs} " +
                "alignmentMs=$alignmentElapsedMs pictureComposeMs=$pictureComposeElapsedMs " +
                "composerThreadCpuMs=${((android.os.Debug.threadCpuTimeNanos() - composeStartedCpuNs) / 1_000_000L).coerceAtLeast(0)} " +
                "fragmentWriteMs=$fragmentWriteElapsedMs " +
                "feeds=${session.labels.size} sampleCount=${newOutput.sampleCount} " +
                "outputBytes=${newOutput.size} retainedSegments=${session.outputHistory.size} " +
                "retainedBytes=${session.outputHistory.sumOf { it.size.toLong() }} " +
                "processAllocBytesDuringSegment=${allocated ?: -1L} processGcDuringSegment=${collections ?: -1L} " +
                "protectedSampleStagingBytesAvoided=${plannedPictures.sumOf { it.payload.size.toLong() }} " +
                "protectedPayloadUnmodified=true")
        } finally {
            unpublished?.close()
            plannedPictures.forEach { it.close() }
            outputBytesToClear.forEach { it.fill(0) }
        }
        } finally { candidateInit?.fill(0) }
        } finally {
            android.os.Trace.endSection()
        }
    }

    private fun deriveFrameRate(
        configuration: CmafBoxInspector.HevcConfiguration,
        sps: HevcParameterSets.SpsMetadata
    ): Pair<Int, Int> {
        val vps = configuration.vps.single()
        val vui = sps.vuiMetadata
        return protectedFrameRate(vps.timeScale,vps.numUnitsInTick,
            vui?.timeScale,vui?.numUnitsInTick,configuration.averageFrameRate)
    }

    internal fun protectedFrameRate(vpsN:Long?,vpsD:Long?,vuiN:Long?,vuiD:Long?,average:Int):Pair<Int,Int>{
        fun valid(n:Long?,d:Long?):Pair<Int,Int>? {
            if(n==null || d==null || n<=0L || d<=0L)return null
            val rate=reducePositiveHevcFrameRate(n,d)
            require(rate.second<=1_000_000 && rate.first.toLong() in rate.second.toLong()..240L*rate.second) {
                "derived HEVC frame rate is outside supported bounds"
            }
            return rate
        }
        val vps=valid(vpsN,vpsD)
        val vui=valid(vuiN,vuiD)
        require(vps==null || vui==null || vps==vui) { "Conflicting protected HEVC frame rates" }
        return vps ?: vui ?: valid(average.toLong(),256L)
            ?: throw IllegalArgumentException("active HEVC configuration has no complete frame-rate timing")
    }

    private fun stateFailure(session: Session, reason: String) {
        session.status = "LIVE_PROTECTED_F1_COMPOSITION_REJECTED"
        session.lastFailure = reason
    }

    private const val MIN_ALIGN_PICTURES = 5
    private const val MAX_FRAGMENT_SAMPLE_COUNT = 4096
    private const val MAX_PENDING_GROUPS = 2
    // Eight onboards can initialize before selection; retain all eight validated snapshots.
    private const val MAX_PENDING_FEEDS_PER_GROUP = 8
    private const val MAX_INIT_BYTES = 2 * 1024 * 1024
    private const val MAX_FRAGMENT_BYTES = 8 * 1024 * 1024
    private const val MAX_SESSIONS = 2
}
