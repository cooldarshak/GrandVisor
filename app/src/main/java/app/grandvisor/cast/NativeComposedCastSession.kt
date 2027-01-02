package app.grandvisor.cast

import app.grandvisor.PairedCameraOrigin

import app.grandvisor.ManifestProtocol
import app.grandvisor.CameraLaneRebase
import app.grandvisor.CameraReadPolicy
import app.grandvisor.PlayInfo
import app.grandvisor.scene.VideoScene
import app.grandvisor.tiled.*
import androidx.media3.datasource.DataSource
import java.net.InetAddress
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlin.coroutines.coroutineContext

/** Video packaging consumes the verified video window. Sidecar discovery
 * uses the same timestamp but must wait for the programme audio only. */
internal suspend fun <V> prepareNativeCastPackage(
    overlapVideo: Boolean, prepareVideo: suspend () -> V,
    capturePrimary: suspend () -> Unit, captureSidecars: suspend () -> Unit,
): V {
    if (!overlapVideo) {
        capturePrimary()
        captureSidecars()
        return prepareVideo()
    }
    return coroutineScope {
        val programmeAudio = async { capturePrimary() }
        val video = async { prepareVideo() }
        programmeAudio.await()
        captureSidecars()
        video.await()
    }
}

/** Decoder-free protected/live producer. The TV independently obtains its Widevine licence. */
internal class NativeComposedCastSession(
    val feeds: List<F1DashFeedCapture.Feed>,
    val contentId: Long,
    userAgent: String, ascendon: String, entitlement: String, private val factory: DataSource.Factory,
    address: String, peer: InetAddress, private val preferredHeight: Int, private val language: String,
    val live: Boolean, val durationMs: Long, private val dashClockOffsetMs: Long, private val hlsClockOffsetMs: Long,
    audioLabel: String, private val startAtLiveEdge: Boolean = false, val phoneWindowStartMs: Long? = null,
    tls: app.grandvisor.cast.local.PitwallTls.Session,
    private val nativeContext: android.content.Context? = null,
    initialNativeRequested: Boolean = false,
    private val autoBandwidthBps: Long? = null,
    private val trackLiveHandoffCoverage: Boolean = false,
    private val reserveProgrammeSlot: Boolean = false,
) : AutoCloseable {
    // The spare slot is coded from the programme picture. It is not an
    // authorized feed, an audio track or a second network source.
    val sourceLabels = feeds.map { it.label }
    val encodedSlotCount: Int get() = if (reserveProgrammeSlot) 2 else feeds.size
    internal var installedLayout: VideoScene? = null
        private set
    internal var installedWindowIds: Map<Int, Int> = emptyMap()
        private set
    private var installedOffers: Map<String, PlayInfo> = emptyMap()

    fun bindInstalledSources(layout: VideoScene, offers: List<PlayInfo>) {
        check(layout.sources == encodedSlotCount && layout.windows.size == feeds.size)
        if (reserveProgrammeSlot) {
            check(layout.windows.single().source == 0)
            // Validate crops and atlas geometry before binding a receiver LOAD.
            layout.quads()
        }
        check(offers.map { it.profileLabel } == sourceLabels)
        installedWindowIds = layout.windows.associate { it.source to it.id }
        check(installedWindowIds.size == feeds.size)
        installedOffers = offers.associateBy { it.profileLabel }
        installedLayout = layout
    }

    fun ownsInstalledOffer(offer: PlayInfo): Boolean = installedOffers[offer.profileLabel] == offer

    /** The new TV receives a relay tied to its own paired connection and authorizes its local playback separately. */
    fun forHandoffPeer(userAgent: String, token: String, entitlement: String, factory: DataSource.Factory,
                       address: String, peer: InetAddress, tls: app.grandvisor.cast.local.PitwallTls.Session): NativeComposedCastSession {
        check(ready && !closed && (!live || phoneWindowStartMs != null))
        return NativeComposedCastSession(feeds, contentId, userAgent, token, entitlement, factory,
            address, peer, preferredHeight, language, live, durationMs, dashClockOffsetMs, hlsClockOffsetMs,
            audioLabel, phoneWindowStartMs = phoneWindowStartMs, tls = tls, nativeContext = nativeContext,
            initialNativeRequested = nativeRequested, autoBandwidthBps = autoBandwidthBps,
            trackLiveHandoffCoverage = live, reserveProgrammeSlot = reserveProgrammeSlot)
    }
    val offeredSourceDimensions: Map<String, List<Pair<Int, Int>>> get() = capture.offeredSourceDimensions
    private val group = "cast-${UUID.randomUUID()}"
    val videoRepresentationId = "$group-video"
    val compositionGroup: String get() = group
    init {
        require((if (reserveProgrammeSlot) feeds.size == 1 else feeds.size in 2..NativeCastFeedLimit.CURRENT) &&
            sourceLabels.distinct().size == feeds.size && sourceLabels.all { it.isNotBlank() })
        require(!reserveProgrammeSlot || feeds.single().label == audioLabel) {
            "The reserved picture must belong to the authorized programme"
        }
    }
    @Volatile private var nativeRequested = initialNativeRequested
    @Volatile private var preparingProtectedWindow = false
    fun setNativePreference(enabled: Boolean) { nativeRequested = enabled }
    private val capture = F1ArchiveFeedCapture(userAgent, ascendon, entitlement, factory, 0, preferredHeight,
        fullPictures = true, nativeContext = nativeContext, nativeRequested = { nativeRequested },
        autoBandwidthBps = autoBandwidthBps, prepareProtectedPrefixes = { preparingProtectedWindow })
    private val sourceAuthority = app.grandvisor.tiled.RollingFeedAuthority(userAgent, ascendon, entitlement, null)
    private val preparationNetwork = sourceAuthority.network()

    // A quality retry may discard its draft only for the same installed programme.
    // Keep the broader layout and Director offer comparisons independent.
    fun matchesQualityRetry(next: NativeComposedCastSession, offers: List<PlayInfo>): Boolean {
        if (closed || next.closed || !ready || !next.ready ||
            !sourceAuthority.matches(next.sourceAuthority) || preparationNetwork != sourceAuthority.network()) return false
        return qualityOwner().matches(next.qualityOwner(), installedOffers.values.toList(), offers)
    }

    private fun qualityOwner() = NativeCastQualityOwner(
        language, programmeInitializationIdentity, protectedOutput,
        preparationNetwork.takeIf { it.known }?.generation
    )

    private var attemptedRecovery = false
    var qualityRecovery = false
        private set

    /** At most one candidate for this installed programme. A successful
     * successor inherits the spent budget, including after a rollback. */
    fun claimQualityRecovery(offers: List<PlayInfo>, heights: List<Int>, commentary: String,
                             eligibleOnboards: Set<String>): Boolean {
        if (attemptedRecovery || closed || !ready || language != commentary ||
            !preparationNetwork.known || sourceAuthority.network() != preparationNetwork ||
            offers.size != feeds.size || heights.size != feeds.size || feeds.indices.any { i ->
                installedOffers[feeds[i].label] !== offers[i] || heights[i] != (feeds[i].preferredHeight ?: 0)
            }) return false
        val actual = measuredSizes
        val available = offeredSourceDimensions
        if (feeds.none { feed ->
                val target = feed.preferredHeight ?: return@none false
                val current = actual[feed.label] ?: return@none false
                feed.label in eligibleOnboards && feed.label != audioLabel &&
                    CameraReadPolicy.hasMeasuredUpgrade(current,target,available[feed.label].orEmpty())
            }) return false
        attemptedRecovery = true
        return true
    }

    fun markQualityRecovery() {
        attemptedRecovery = true
        qualityRecovery = true
    }

    fun changesAtlasSize(next: NativeComposedCastSession): Boolean =
        width != next.width || height != next.height || codedWidth != next.codedWidth || codedHeight != next.codedHeight

    // The candidate has a distinct representation and private relay. Only a
    // measured improvement under the installed policy can request a queued
    // quality cut. A newly advertised ladder is insufficient.
    fun improvesInstalledCrop(next: NativeComposedCastSession, offers: List<PlayInfo>,
                              eligibleOnboards: Set<String>? = null, allowAtlasResize: Boolean = false): Boolean {
        if (contentId != next.contentId || live != next.live || audioLabel != next.audioLabel ||
            !matchesQualityRetry(next, offers) || videoRepresentationId == next.videoRepresentationId ||
            (!allowAtlasResize && changesAtlasSize(next)) ||
            (geometry == next.geometry && !changesAtlasSize(next))) return false
        if (!measuredSizes.keys.containsAll(sourceLabels) || !next.measuredSizes.keys.containsAll(sourceLabels)) return false
        val targets = NativeCastQualityOwner.upgradeTargets(feeds, next.feeds, audioLabel, eligibleOnboards, measuredSizes)
            ?: return false
        return CameraReadPolicy.measuredUpgradesOnly(measuredSizes,next.measuredSizes,targets)
    }

    fun successorTransport(userAgent: String, token: String, entitlement: String): DataSource.Factory? =
        factory.takeIf { sourceAuthority.matches(app.grandvisor.tiled.RollingFeedAuthority(userAgent, token, entitlement, null)) }

    suspend fun warmReplayCamera(feed: F1DashFeedCapture.Feed, positionMs: Long,
                                  token: Any, current: () -> Boolean): Int? {
        if ((live && liveProgrammeClock() == null) || closed || !ready || feed.label in sourceLabels ||
            preparationNetwork != sourceAuthority.network()) return null
        return capture.warmProtectedA13(feed, positionMs, token, live = live) {
            !closed && preparationNetwork == sourceAuthority.network() && current()
        }
    }

    fun a13Coverage(token: Any, positionMs: Long) = capture.a13Coverage(token, positionMs)

    fun stopReplayWarm(token: Any) = capture.stopProtectedA13(token)
    fun replayWarmBytes(token: Any) = capture.protectedA13Bytes(token)

    fun inheritRollingSources(previous: NativeComposedCastSession, offers: List<PlayInfo>) {
        if (previous.contentId != contentId || previous.live != live || previous.closed ||
            offers.map { it.profileLabel } != sourceLabels) return
        val slots = previous.sourceLabels.withIndex().associate { it.value to it.index }
        val before = previous.feeds.mapIndexed { i, feed ->
            CameraLaneRebase.Lane(i, previous.installedOffers[feed.label] ?: return, feed.preferredHeight ?: 0)
        }
        val after = feeds.mapIndexed { i, feed ->
            CameraLaneRebase.Lane(slots[feed.label] ?: (before.size + i), offers[i], feed.preferredHeight ?: 0)
        }
        val delta = CameraLaneRebase.between(before, after) ?: return
        val manifests = delta.retained.mapTo(mutableSetOf()) { previous.feeds[it].manifestUrl }
        // New lanes may have exact, encrypted speculative responses. The
        // history also checks the same authorization, transport and network.
        after.forEachIndexed { index, lane ->
            if (lane.id in delta.added) manifests.add(feeds[index].manifestUrl)
        }
        capture.inheritRollingSources(previous.capture, manifests)
    }
    fun prebuildRollingSuccessor() = capture.prebuildRollingSuccessor()

    private val initialAudioIndex = feeds.indexOfFirst { it.label == audioLabel }.also { require(it >= 0) }
    private val audioReader = CmafHttpReader(factory)
    private val sidecarMetadata = CastSidecarMetadata(audioReader,{ !live && capture.clearOutput })
    private val sidecars = RelayMediaBudget()
    private val textTracks = linkedMapOf<Int, CmafCastText>()
    private val audioTracks = linkedMapOf(initialAudioIndex to CmafCastAudio(audioReader, language, initialAudioIndex, sidecars, { nativeRequested }, sidecarMetadata))
    private val audio get() = audioTracks.getValue(initialAudioIndex)
    @Volatile var audioLabel: String = audioLabel
        private set
    @Volatile private var selectableAudioIndices: Set<Int> = emptySet()
    @Volatile private var audioInitializationIdentities: Map<Int, String> = emptyMap()
    val selectedAudioIndex: Int get() = sourceLabels.indexOf(audioLabel)
    val programmeInitializationIdentity: String? get() = audioInitializationIdentities[selectedAudioIndex]
    fun selectAudio(label: String): Int? {
        val index = sourceLabels.indexOf(label)
        if (index !in selectableAudioIndices) return null
        audioLabel = label
        return index
    }
    private val captionsPerFeed = (NativeCastFeedLimit.CURRENT / feeds.size).coerceIn(1, 4)
    private val resources = 2 + (feeds.size + 1 + feeds.size * captionsPerFeed) * (1 + ArchiveBufferPolicy.RETAINED_SEGMENTS)
    private val relay = ComposedCmafRelay(address, peer, tls = tls, maximumResources = maxOf(64, resources))
    val mediaUrl get() = relay.url
    internal val diagnosticRelayId get() = relay.diagnosticRelayId
    private var sourceStartUs: Long? = null
    private var pto = 0L
    private val ast = System.currentTimeMillis() - 60_000L
    private var captured = false
    @Volatile private var cameraOriginReads = emptyList<PairedCameraOrigin>()
    internal fun cameraOriginReads() = cameraOriginReads
    @Volatile private var indexedVideo = emptyMap<String, app.grandvisor.tiled.ArchivePhaseWindow>()
    internal fun indexedPhase(resource: String, lowerMs: Long, upperMs: Long, submittedUs: Long): org.json.JSONObject? {
        if (lowerMs !in originMs..604_801_000L || upperMs !in lowerMs..604_801_000L) return null
        val window = indexedVideo[resource] ?: return null
        val phase = window.submittedPhase((lowerMs-originMs)*1_000, (upperMs-originMs)*1_000, submittedUs) ?: return null
        return org.json.JSONObject().put("scope", "INDEXED_RECEIVER_SUBMISSION_INTERVAL")
            .put("entryUs", window.startUs).put("entryEndUs", window.endUs).put("entryFrames", window.frames)
            .put("phase", phase).put("controllerOriginMs", originMs)
    }

    private val videoPublication = app.grandvisor.tiled.RollingPublicationVersion()
    private val gate = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var closed = false
    @Volatile private var releaseFailed = false
    @Volatile private var captureRetired = false
    private val captureReleaseCompleted = kotlinx.coroutines.CompletableDeferred<Unit>()
    internal fun retirementVerified(): Boolean = closed && captureRetired && !releaseFailed && relay.retirementVerified()
    internal suspend fun awaitRetirement(): Boolean {
        captureReleaseCompleted.await()
        return captureRetired && !releaseFailed && relay.awaitRetirement() && retirementVerified()
    }
    var originUs = 0L
        private set
    val originMs: Long get() = originUs / 1_000L
    var geometry: ProtectedHevcLiveComposition.SourceGeometry? = null
        private set
    var width = 0
        private set
    var height = 0
        private set
    var codedWidth = 0
        private set
    var codedHeight = 0
        private set
    @Volatile private var publishedSizes: Map<String, Pair<Int, Int>> = emptyMap()
    @Volatile private var measuredSizes: Map<String, Pair<Int, Int>> = emptyMap()
    // Source SPS dimensions from a successful media publication. The
    // receiver may still have earlier segments in its playout buffer.
    val actualSourceDimensions: Map<String, Pair<Int, Int>>
        get() = if (closed) emptyMap() else publishedSizes
    val ready get() = geometry != null
    fun liveProgrammeClock(): CastLiveProgrammeClock? = phoneWindowStartMs
        ?.takeIf { live && it > 0L }
        ?.let { CastLiveProgrammeClock(it, dashClockOffsetMs, hlsClockOffsetMs) }
    @Volatile private var publishedCoverage: CmafWindowTiming? = null
    fun coversReplayClock(positionMs: Long): Boolean = !live && coversHandoffClock(positionMs)
    fun coversHandoffClock(positionMs: Long): Boolean = publishedCoverage?.let {
        app.grandvisor.cast.PreparedCastClock.covers(it.startUs, it.endUs, positionMs, durationMs)
    } == true
    @Volatile var protectedOutput = true
        private set
    private var registered=false
    suspend fun update(
        phoneClockMs: Long,
        preparation: Boolean = false,
        published: List<app.grandvisor.tiled.RollingFeedPreparation> = emptyList(),
        prerequisiteLanes: Set<Int> = emptySet(),
    ): F1DashFeedCapture.Snapshot = withContext(Dispatchers.IO) {
      gate.withLock {
        check(!closed)
        coroutineContext.ensureActive()
        // The constructor is used by the main-looper Cast controller.
        // Registration can wait for another HEVC owner; do it on IO under
        // the same gate that serializes capture and retirement.
        if(!registered){
            ProtectedHevcLiveComposition.selectProductionFeeds(group, sourceLabels, fullPictures = true,
                castNativeHeader = true, requireFreeSlot = true, nativeContext = requireNotNull(nativeContext) {
                    "Production cast composition requires native memory admission"
                }, reserveProgrammeSlot = reserveProgrammeSlot)
            registered=true
            coroutineContext.ensureActive()
            check(!closed)
        }
        // Preference changes are applied at a complete validated publication boundary.
        ProtectedHevcLiveComposition.updateCastNativeHeaderPreference(group, nativeRequested)
        val ahead = if (captured&&!preparation) 12_000 else 0L
        preparingProtectedWindow = preparation && nativeRequested
        val snapshot = try {
            val priority = prerequisiteLanes.takeIf { preparation }.orEmpty()
            if (live && startAtLiveEdge && !captured) capture.captureNext(group, feeds, published = published,
                prerequisiteLanes = priority)
            else if (live) capture.captureLiveAtPosition(group, feeds,
                (phoneClockMs - dashClockOffsetMs + ahead).coerceAtLeast(0),
                (phoneClockMs - hlsClockOffsetMs + ahead).coerceAtLeast(0), published = published,
                prerequisiteLanes = priority)
            else capture.captureAtPosition(group, feeds, (phoneClockMs + ahead).coerceAtLeast(0), published = published,
                prerequisiteLanes = priority)
        } finally {
            preparingProtectedWindow = false
        }
        coroutineContext.ensureActive(); check(!closed)
        snapshot.failure?.takeUnless { it.retryable }?.let { throw PermanentCaptureException(it.reason) }
        ProtectedHevcLiveComposition.rejectionReason(group)?.let { throw PermanentCaptureException(it) }
        if (snapshot.capturedFeeds == 0) return@withContext snapshot
        val outputVersion = capture.latestOutputVersion(group)
        if (!videoPublication.shouldPublish(outputVersion)) return@withContext snapshot
        val sourceUs = requireNotNull(snapshot.alignedSegmentTimeUs)
        val window = capture.outputWindow(group, shareNative = true) ?: return@withContext snapshot
        val pssh = capture.widevinePssh()
        var packaged: ProtectedHevcComposedDashPackageBuilder.Package? = null
        var windowTransferred = false
        try {
            if (reserveProgrammeSlot) {
                // A licence URL is not proof that the selected media is CBCS.
                // Validate the actual initialization, frame geometry and
                // encrypted track before exposing a reserved Cast atlas.
                require(!capture.clearOutput) { "A reserved protected programme requires CBCS media" }
                if (ManifestProtocol.HLS in snapshot.actualManifests.values) {
                    require(!live && capture.finiteProtectedHlsReplay() != null) {
                        "A reserved HLS programme requires a verified finite playlist and programme clock"
                    }
                }
                val scene = ProtectedHevcSceneGeometry.fromWindow(window, feeds = 1, clearOutput = false)
                require(scene.geometry.atlasColumns * scene.geometry.atlasRows == encodedSlotCount)
            }
            val sizes = castPublishedSourceSizes(sourceLabels, window.fragments.lastOrNull()?.sourceSizes.orEmpty()) {
                window.sourceGeometry?.let { geometry ->
                    app.grandvisor.ComposedSourceRenditions.fromSourceRects(sourceLabels,
                        geometry.displayWidth to geometry.displayHeight,
                        geometry.mixedSourceRects.map { it.width to it.height })
                }.orEmpty()
            }
            val shape = requireNotNull(window.sourceGeometry) { "Full source-picture geometry was not prepared" }
            if (sourceStartUs == null) {
                sourceStartUs = sourceUs; pto = window.fragments.first().baseDecodeTimeTicks
                val actualHls = snapshot.actualManifests.values.firstOrNull() == ManifestProtocol.HLS
                val offsetMs = if (!live) 0L else if (actualHls) hlsClockOffsetMs else dashClockOffsetMs
                originUs = Math.addExact(sourceUs, Math.multiplyExact(offsetMs, 1_000L))
            }
            val programmes = capture.hlsProgrammes
            val selected = feeds[initialAudioIndex]
            // Initial audio is mandatory. Alternate tracks are independent,
            // but the representation inventory must be frozen before LOAD.
            // Limit concurrency on low-memory senders and do not change a
            // current receiver's track identities during rolling publication.
            val primary = audio
            // The memory query only affects initial track discovery. Rolling
            // updates already use one lane and do not need another OS sample.
            val headroom = if (captured) null else nativeContext?.let {
                runCatching { NativeStitchingDeviceBudget.sample(it) }.getOrNull()
            }
            val parallelism = if (headroom != null && !headroom.lowRam && !headroom.lowMemory &&
                headroom.available > headroom.threshold && headroom.jvmHeadroom >= 64L * 1024 * 1024) 2 else 1
            fun capturePrimary() = primary.capture(selected.manifestUrl, sourceUs, live, programmes[selected.label])
            fun prepareVideo(): ProtectedHevcComposedDashPackageBuilder.Package {
                val video = ProtectedHevcComposedDashPackageBuilder.build(window, pssh, pto, ast,
                    clearOutput = capture.clearOutput, takeOwnership = true, representationId = videoRepresentationId,
                    describeConstantFrameRate = true,
                    collectPhaseWindows = app.grandvisor.DiagnosticLogs.recording)
                packaged = video
                windowTransferred = true
                // The detached window's tokens can end once the package retains its own leases.
                window.fragments.forEach { it.closeRetained() }
                return video
            }
            suspend fun captureSidecars() {
                if(!captured){
                    // Construct all owner records on the coordinator before
                    // launching any work. Session retirement still waits for gate.
                    val alternates=feeds.indices.filter{it!=initialAudioIndex}.map{index->
                        index to (audioTracks[index]?:CmafCastAudio(audioReader,language,index,sidecars,{nativeRequested},sidecarMetadata)
                            .also{audioTracks[index]=it})
                    }
                    val accepted = mapArchiveFeedsBounded(alternates, concurrency = parallelism) { (index, alternate) ->
                        try {
                            runInterruptible { alternate.capture(feeds[index].manifestUrl, sourceUs, live, programmes[feeds[index].label]) }
                            alternate.compatibleWith(primary)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            coroutineContext.ensureActive()
                            android.util.Log.i("PitwallCast", "NATIVE_AUDIO_ALTERNATE_UNAVAILABLE index=$index type=${failure.javaClass.simpleName}")
                            false
                        }
                    }
                    alternates.forEachIndexed{i,(index,alternate)->
                        if(!accepted[i]){audioTracks.remove(index);alternate.close()}
                    }
                }else{
                    for ((index,alternate) in audioTracks){
                        if(index==initialAudioIndex)continue
                        coroutineContext.ensureActive()
                        try{alternate.capture(feeds[index].manifestUrl,sourceUs,live,programmes[feeds[index].label])}
                        catch(failure:Exception){
                            coroutineContext.ensureActive()
                            if(index==selectedAudioIndex)throw failure
                            android.util.Log.w("PitwallCast","NATIVE_AUDIO_ALTERNATE_STALE index=$index type=${failure.javaClass.simpleName}")
                        }
                    }
                }
                val captionWork=audioTracks.keys.mapNotNull{index->
                    val feed=feeds[index]
                    if(snapshot.actualManifests[feed.label]==ManifestProtocol.HLS&&feed.label !in programmes)null
                    else index to textTracks.getOrPut(index) { CmafCastText(audioReader, sidecars, index, captionsPerFeed, sidecarMetadata) }
                }
                val videoStart=requireNotNull(sourceStartUs)
                mapArchiveFeedsBounded(captionWork, concurrency = parallelism) { (index, captions) ->
                    try {
                        val feed = feeds[index]
                        runInterruptible { captions.capture(feed.manifestUrl, sourceUs, videoStart, programmes[feed.label]) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        coroutineContext.ensureActive()
                        android.util.Log.w("PitwallCast", "NATIVE_TEXT_MANIFEST_UNAVAILABLE index=$index type=${failure.javaClass.simpleName}")
                    }
                }
            }
            // Allow independent packaging to finish alongside optional
            // sidecars, with audio and caption admission in their existing order.
            val overlapVideo = parallelism > 1
            val startedNs = System.nanoTime()
            var audioMs = 0L
            var videoMs = 0L
            var sidecarsMs = 0L
            var audioDoneNs = startedNs
            var videoDoneNs = startedNs
            val video = prepareNativeCastPackage(overlapVideo, prepareVideo = {
                val packageStartNs = System.nanoTime()
                prepareVideo().also {
                    videoDoneNs = System.nanoTime()
                    videoMs = (videoDoneNs - packageStartNs) / 1_000_000L
                }
            }, capturePrimary = {
                val audioStartNs = System.nanoTime()
                if (overlapVideo) runInterruptible { capturePrimary() } else capturePrimary()
                audioDoneNs = System.nanoTime()
                audioMs = (audioDoneNs - audioStartNs) / 1_000_000L
            }, captureSidecars = {
                val sidecarStartNs = System.nanoTime()
                captureSidecars()
                sidecarsMs = (System.nanoTime() - sidecarStartNs) / 1_000_000L
            })
            if (overlapVideo) {
                val joinedMs = (maxOf(audioDoneNs, videoDoneNs) - startedNs) / 1_000_000L
                val readyMs = (System.nanoTime() - startedNs) / 1_000_000L
                android.util.Log.i("PitwallCast", "NATIVE_CAST_STARTUP_PACKAGE audioMs=$audioMs videoMs=$videoMs joinedMs=$joinedMs " +
                    "sidecarsMs=$sidecarsMs readyMs=$readyMs")
            }
            val nextCoverage = if (!live || trackLiveHandoffCoverage) {
                val timing=requireNotNull(CmafWindowTiming.from(window.fragments))
                val first=window.fragments.first()
                val shift=Math.subtractExact(originUs,CmafWindowTiming.ticksToUs(pto,first.timescale))
                timing.shifted(shift)
            }else null
            val publication = CastDashPublication(video)
            for (track in audioTracks.values) track.appendTo(publication, requireNotNull(sourceStartUs))
            textTracks.values.forEach { it.appendTo(publication) }
            check(!closed); coroutineContext.ensureActive()
            publication.publish(relay); packaged = null
            indexedVideo = video.phaseWindows.mapNotNull { (sequence, window) ->
                relay.videoResourceId(sequence)?.let { it to window }
            }.toMap()
            val version = requireNotNull(outputVersion)
            videoPublication.published(version)
            if (app.grandvisor.DiagnosticLogs.recording && preparation && window.publicationVersion == version) {
                val sequence = window.fragments.lastOrNull()?.sequenceNumber
                val reads = prerequisiteLanes.mapNotNull { capture.protectedSourceRead(group, version, it) }
                if (sequence != null && reads.isNotEmpty()) relay.videoResourceId(sequence)?.let { fragment ->
                    cameraOriginReads = (cameraOriginReads + reads.map { PairedCameraOrigin(fragment, version, it) })
                        .takeLast(32)
                }
            }
            if (!captured) audioInitializationIdentities = audioTracks.mapNotNull { (index, track) ->
                track.initializationIdentity?.let { index to it }
            }.toMap()
            selectableAudioIndices = audioTracks.filterValues { it.latestSourceUs == sourceUs }.keys.toSet()
            publishedCoverage = nextCoverage
            publishedSizes = sizes
            measuredSizes = if (window.fragments.lastOrNull()?.sourceSizes.isNullOrEmpty()) emptyMap() else sizes
            geometry = shape; width = video.width; height = video.height
            codedWidth = video.codedWidth; codedHeight = video.codedHeight
            protectedOutput = !capture.clearOutput || audioTracks.values.any { it.encrypted }
            captured = true
            android.util.Log.i("PitwallCast", "GC_CAST_STITCHING requested=${if (nativeRequested) "RUST" else "JVM"} " +
                "route=${capture.stitchingRoute(group)} nativePublishedBytes=${video.nativeResources.values.sumOf { it.size.toLong() }} sharedHeapPublishedBytes=${video.sharedHeapResources.values.sumOf { it.size.toLong() }}")
            android.util.Log.i("PitwallCast", "PROTECTED_CMAF_RELAY sources=${feeds.size} source=${shape.displayWidth}x${shape.displayHeight} atlas=${width}x$height encrypted=$protectedOutput frames=${video.sampleCount} fullPictures=true sharedPublicationBytes=${publication.reusedBytes} sharedRetainedBytes=${sidecars.bytesInUse()}")
        } finally { packaged?.zero(); if (!windowTransferred) window.zero(); pssh?.fill(0) }
        snapshot
      }
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        fun release(owner: String, action: () -> Unit) {
            try { action() }
            catch (error: Exception) {
                releaseFailed = true
                android.util.Log.w("PitwallCast", "NATIVE_CAST_RELEASE_FAILED owner=$owner", error)
            }
        }
        try { release("relay") { relay.close() } }
        finally {
            cleanup.launch {
                try {
                    gate.withLock {
                        release("capture") { capture.reset() }
                        val audio = audioTracks.values.toList()
                        audioTracks.clear()
                        val text = textTracks.values.toList()
                        textTracks.clear()
                        audio.forEach { release("audio-track") { it.close() } }
                        text.forEach { release("text-track") { it.close() } }
                        release("sidecar-metadata") { sidecarMetadata.close() }
                        if(registered) release("composition") {
                            ProtectedHevcLiveComposition.clearSelection(group, discardInitialization = true)
                            registered=false
                        }
                    }
                    captureRetired = true
                } finally {
                    captureReleaseCompleted.complete(Unit)
                    cleanup.cancel()
                }
            }
        }
    }
}
