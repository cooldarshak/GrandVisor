package app.grandvisor.tiled

import android.os.SystemClock
import app.grandvisor.DefaultNetworkEpoch
import app.grandvisor.DefaultNetworkEpochReducer
import app.grandvisor.ManifestProtocol
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource

internal interface CmafCaptureLifecycle { fun reset() }

/** Selects a real protocol acquisition path. The DASH parser still rejects HLS. */
internal class F1ArchiveFeedCapture(
    userAgent: String, ascendon: String, entitlement: String,
    dataSourceFactory: DataSource.Factory? = null,
    private val minimumHeight: Int = 0, private val maximumHeight: Int = 2160, fullPictures: Boolean = minimumHeight > 0,
    private val nativeContext: android.content.Context? = null,
    nativeRequested: () -> Boolean = { false },
    autoPreferredHeight: Int? = null,
    autoBandwidthBps: Long? = null,
    finiteMetadataReuse: FiniteArchiveMetadataReuse? = null,
    private val actionTrace: app.grandvisor.SelectionPresentationTrace? = null,
    recoveryPriority: app.grandvisor.OriginRecoveryPriority = app.grandvisor.OriginRecoveryPriority.PROGRAMME,
    prepareProtectedPrefixes: () -> Boolean = { recoveryPriority == app.grandvisor.OriginRecoveryPriority.PREPARATION },
    finiteOnly: Boolean = false,
) : CmafCaptureLifecycle {
    // Establish the generation when capture is created, not after a delayed
    // coroutine starts. A stop/sign-out invalidates all late publications.
    private val finiteReuseScope=finiteMetadataReuse?.takeIf{app.grandvisor.PlanRProduction.reuse}?.scope(userAgent,ascendon,entitlement)
    private val pickerArchiveAccess = dataSourceFactory as? PickerArchiveAccess
    init { app.grandvisor.MediaOriginRecovery.configure(nativeContext) }
    private val factory = dataSourceFactory ?: app.grandvisor.MediaOriginRecovery.Factory(
        app.grandvisor.PlanRMediaTransport.factory(userAgent,mapOf("ascendontoken" to ascendon, "entitlementtoken" to entitlement)),
        recoveryPriority)
    private val rollingAuthority = RollingFeedAuthority(userAgent, ascendon, entitlement, dataSourceFactory)
    private val rollingSources = nativeContext?.takeUnless { finiteOnly }?.let { context ->
        RollingSourceHistory.forPlayback(rollingAuthority, context)
    }
    @Volatile private var rollingGroup: String? = null
    private var preparedSuccessor: PreparedSuccessor? = null
    private data class PreparedSuccessor(
        val protected: ProtectedHevcLiveComposition.SuccessorParameters?,
        val clear: ClearCmafArchiveComposition.SuccessorLayout?,
        val network: DefaultNetworkEpochReducer.Snapshot,
        val readyAtMs: Long,
    )

    @Volatile private var programmePriority = false
    private val preparePrefixes = { !programmePriority && prepareProtectedPrefixes() }
    private val dashCapture = if (finiteOnly) null else
        F1DashFeedCapture(userAgent, ascendon, entitlement, dataSourceFactory = factory,
            maximumVideoHeight = maximumHeight, minimumVideoHeight = minimumHeight, autoPreferredHeight = autoPreferredHeight,
            autoBandwidthBps = autoBandwidthBps, prepareProtectedPrefixes = preparePrefixes,
            rollingAuthority = rollingAuthority, rollingSources = rollingSources)
    private val hlsCapture = if (finiteOnly) null else
        F1HlsFeedCapture(factory, maximumHeight, minimumCaptureHeight = minimumHeight,
            fullPictures = fullPictures, nativeContext = nativeContext, nativeRequested = nativeRequested,
            autoPreferredHeight = autoPreferredHeight, autoBandwidthBps = autoBandwidthBps,
            prepareProtectedPrefixes = preparePrefixes, rollingAuthority = rollingAuthority, rollingSources = rollingSources)
    private val dash get() = checkNotNull(dashCapture)
    private val hls get() = checkNotNull(hlsCapture)
    private var usingHls = false
    private var finiteOffers: Map<String, List<Pair<Int, Int>>> = emptyMap()
    internal val recoveredOfferRevision get() = if (usingHls) hls.recoveredOfferRevision else 0L
    internal val finiteDashSuccessorReady get() = !usingHls && dashCapture?.finiteReplaySuccessorReady == true
    internal fun admitsPublishedDashSuccessor(clock: app.grandvisor.cast.CastLiveProgrammeClock): Boolean =
        !usingHls && dashCapture?.publishedLiveSuccessorOriginMs == clock.dashPublicationOriginMs
    val offeredSourceDimensions: Map<String, List<Pair<Int, Int>>>
        get() = if (usingHls) hls.offeredSourceDimensions
            else dashCapture?.offeredSourceDimensions.orEmpty().ifEmpty { finiteOffers }
    val clearOutput get() = usingHls && hls.clearOutput == true
    val protection get() = if (usingHls) when (hls.clearOutput) { true -> "CLEAR"; false -> "CBCS"; null -> "UNVERIFIED" } else "CBCS"

    private val preparationFactory by lazy {
        dataSourceFactory ?: app.grandvisor.MediaOriginRecovery.Factory(
            app.grandvisor.PlanRMediaTransport.factory(userAgent,
                mapOf("ascendontoken" to ascendon, "entitlementtoken" to entitlement)),
            app.grandvisor.OriginRecoveryPriority.PREPARATION)
    }

    internal fun a13Coverage(token: Any, positionMs: Long) =
        rollingSources?.a13Coverage(token, positionMs).orEmpty()

    internal fun stopProtectedA13(token: Any) { rollingSources?.stopA13(token) }
    internal fun protectedA13Bytes(token: Any): Long = rollingSources?.a13Bytes(token) ?: 0L

    // Keep probe state out of the installed producer. Only the authorized
    // history is shared, never the compositor, license or decoder.
    internal fun liveHistoryOf(owner: F1DashFeedCapture): RollingSourceHistory? =
        owner.a13LiveHistory(rollingAuthority)

    internal suspend fun warmProtectedA13(feed: F1DashFeedCapture.Feed, positionMs: Long, token: Any,
                                           live: Boolean = false, liveOwner: F1DashFeedCapture? = null,
                                           current: () -> Boolean): Int? {
        val history = if (liveOwner != null) {
            if (!live || ManifestProtocol.fromUrl(feed.manifestUrl) != ManifestProtocol.DASH) return null
            liveHistoryOf(liveOwner) ?: return null
        } else rollingSources ?: return null
        val clearHls = clearOutput && ManifestProtocol.fromUrl(feed.manifestUrl) == ManifestProtocol.HLS
        if (positionMs < 0 || (!clearHls && protection != "CBCS") || !current() ||
            !feed.manifestUrl.startsWith("https://", ignoreCase = true)) return null
        val memory = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            nativeContext?.let { NativeStitchingDeviceBudget.sample(it) }?.takeUnless {
                it.lowRam || it.lowMemory || NativeStitchingDeviceBudget.observePressure(it)
            }
        } ?: return null
        if (!current()) return null
        val lease = SpeculativeMemoryAdmission.process.tryReserve(6L * 1024 * 1024,
            SpeculativeMemoryAdmission.limit(memory)) ?: return null
        return lease.use {
            when (ManifestProtocol.fromUrl(feed.manifestUrl)) {
                ManifestProtocol.DASH -> {
                    val probe = F1DashFeedCapture("", "", "", dataSourceFactory = preparationFactory,
                        rollingAuthority = rollingAuthority, rollingSources = history)
                    try { probe.warmProtectedA13(feed, positionMs, token, current, live) } finally { probe.reset() }
                }
                ManifestProtocol.HLS -> {
                    val probe = F1HlsFeedCapture(preparationFactory, rollingAuthority = rollingAuthority, rollingSources = history)
                    try {
                        probe.warmRollingA13(feed, positionMs, token, {
                            current() && if (clearHls) clearOutput else protection == "CBCS"
                        }, live, clearHls)
                    } finally { probe.reset() }
                }
                else -> null
            }
        }
    }

    fun inheritRollingSources(previous: F1ArchiveFeedCapture, manifests: Set<String>? = null) {
        if (!rollingAuthority.matches(previous.rollingAuthority)) return
        previous.rollingSources?.let { rollingSources?.inherit(it, manifests) }
        val network = DefaultNetworkEpoch.snapshot().takeIf { it.known } ?: return
        val priorGroup = previous.rollingGroup ?: return
        val protected = ProtectedHevcLiveComposition.successorParameters(priorGroup)
        val clear = previous.hlsCapture?.clearSuccessorLayout()
        if (protected != null || clear != null) {
            preparedSuccessor = PreparedSuccessor(protected, clear, network, SystemClock.elapsedRealtime())
        }
    }

    fun prebuildRollingSuccessor() {
        val group = rollingGroup ?: return
        val clear = hlsCapture?.hasClearLayoutSource() == true
        val eligible = if (clear) hlsCapture?.canPrebuildClearSuccessorLayout() == true
            else ProtectedHevcLiveComposition.canPrebuildSuccessorParameters(group)
        if (!eligible) return
        PrebuiltCameraCut.submit {
            if (rollingGroup != group) return@submit
            if (clear) hlsCapture?.prebuildClearSuccessorLayout()
            else if (hlsCapture?.hasClearLayoutSource() != true)
                ProtectedHevcLiveComposition.prebuildSuccessorParameters(group)
        }
    }

    private var isolatedGroup: String? = null

    /** Call after reserving a fresh local production group with requireFreeSlot,
     * before its first capture. This never imports media or a presentation clock. */
    @Synchronized internal fun seedIsolatedSuccessor(group: String, nextSequence: Long, protocol: ManifestProtocol): Boolean {
        if (rollingGroup != null || isolatedGroup != null) return false
        val seeded = when (protocol) {
            ManifestProtocol.HLS -> hlsCapture?.seedIsolatedSuccessor(group, nextSequence) == true
            ManifestProtocol.DASH -> dashCapture != null && ProtectedHevcLiveComposition.seedIsolatedSuccessor(group, nextSequence)
            else -> false
        }
        if (!seeded) return false
        if (protocol == ManifestProtocol.HLS) usingHls = true
        isolatedGroup = group
        return true
    }

    internal fun finiteProtectedHlsReplay() = if (usingHls) hls.finiteProtectedReplay else null

    internal suspend fun captureReservedHlsReplaySuccessor(group: String, feeds: List<F1DashFeedCapture.Feed>,
                                                            startUs: Long, retained: F1HlsFeedCapture.FiniteProtectedReplay):
        F1DashFeedCapture.Snapshot {
        check(isolatedGroup == group && usingHls)
        beginRollingCapture(group)
        return hls.captureAtPosition(group, feeds, startUs / 1_000L, exactStartUs = startUs, retainedReplay = retained)
    }

    internal suspend fun captureDashSuccessor(group: String, feeds: List<F1DashFeedCapture.Feed>,
                                              positionMs: Long, exactStartUs: Long?,
                                              clock: app.grandvisor.cast.CastLiveProgrammeClock?,
                                              onExactEarlyOutput: ((F1DashFeedCapture.Snapshot) -> Unit)? = null): F1DashFeedCapture.Snapshot {
        check(isolatedGroup == group && !usingHls)
        beginRollingCapture(group)
        val snapshot = if (clock == null) dash.captureFiniteSuccessor(group, feeds, positionMs, exactStartUs,
            onExactEarlyOutput?.let { callback ->
                { partial -> dashOutputTiming(group, partial)?.let { callback(partial.copy(outputTiming = it)) } }
            })
            else dash.capturePublishedSuccessor(group, feeds, clock.dashPosition(positionMs),
                exactStartUs?.let(clock::dashSourceTimeUs), clock.dashPublicationOriginMs)
        val source = dashOutputTiming(group, snapshot) ?: return snapshot
        return snapshot.copy(outputTiming = if (clock == null) source
            else clock.windowOnProgrammeClock(source, ManifestProtocol.DASH))
    }

    @Synchronized private fun beginRollingCapture(group: String) {
        check(isolatedGroup == null || isolatedGroup == group) { "Isolated rolling owner changed" }
        if (rollingGroup == group) return
        rollingGroup = group
        val staged = preparedSuccessor ?: return
        preparedSuccessor = null
        if (DefaultNetworkEpoch.snapshot() == staged.network &&
            SystemClock.elapsedRealtime() - staged.readyAtMs in 0L..3_200L) {
            staged.protected?.let { ProtectedHevcLiveComposition.offerSuccessorParameters(group, it) }
            staged.clear?.let { hlsCapture?.offerClearSuccessorLayout(it) }
        }
    }

    /** Timing hint and opaque single-use continuation within an authorized owner. */
    internal suspend fun preparePublishedFeed(feed: F1DashFeedCapture.Feed, replay:Boolean=false): RollingFeedPreparation? =
        when (ManifestProtocol.fromUrl(feed.manifestUrl)) {
            ManifestProtocol.HLS -> hls.preparePublishedFeed(feed,replay)
            ManifestProtocol.DASH -> dash.preparePublishedFeed(feed,replay)
            else -> null
        }

    fun prioritizeProgramme() {
        programmePriority = true
        (factory as? app.grandvisor.MediaOriginRecovery.Factory)?.prioritizeProgramme()
    }

    suspend fun prepareVod(feeds: List<F1DashFeedCapture.Feed>, positionMs: Long, clockLabel: String,
                           preferredHeight: Int, commentary: String, minimumHeight: Int = 0,
                           preferredHeights: Map<String, Int> = emptyMap(),
                           autoBandwidthBps: Long? = null,
                           coldNativeProbe: android.content.Context? = null,
                           primaryProgramme: String = clockLabel,
                           compactTrialBaseline: ClearCompactAtlasTrial.Baseline? = null,
                           startupClock: (suspend () -> ArchiveStartupClock)? = null,
                           startupContext: android.content.Context? = null,
                           expectedWarmReceipt: FiniteArchiveMetadataReuse.WarmReceipt? = null,
                           allowLocalCompatibleRung: Boolean = false,
                           reservedAtlasSlots: Int? = null,
                           expandReservedAtlas: Boolean = false,
                           exactHeights: Map<String, Int> = emptyMap(),
                           initialThermalStatus: Int = -1,
                           programmeReserveMs: Long = -1L,
                           incumbentLabels: Set<String> = emptySet(),
                           currentReserve: (suspend () -> Long)? = null,
                           earlyWindow: (suspend () -> F1HlsFeedCapture.PickerMediaWindow?)? = null,
                           tvReplaySpeed: Float? = null,
                           wideAutoLabels: Set<String> = emptySet(),
                           wideDecoderName: String? = null,
                           progressiveAdaptiveDelivery: Boolean = false,
                           quickOnboards: Set<String> = emptySet(),
                           runningFrameRate: Double? = null,
                           coldFitOnboards: Set<String> = emptySet(),
                           earlyPrior: ((F1HlsFeedCapture.PickerMediaWindow) -> F1HlsFeedCapture.PickerMediaWindow?)? = null,
                           relayProbePosition: (suspend () -> Long)? = null,
                           programmeRecovery: app.grandvisor.ProgrammeRecovery? = null,
                           relayCameraLabels: Set<String> = emptySet(),
                           ): HevcArchiveVodSession {
        // A cancellation/reset of an older capture cannot zero an in-flight preparation's maps.
        val worker = F1HlsFeedCapture(factory, autoBandwidthBps = autoBandwidthBps, tvReplaySpeed = tvReplaySpeed,
            finiteReuse = finiteReuseScope?.expectingReceipt(expectedWarmReceipt, pickerArchiveAccess), actionTrace = actionTrace)
        // A context-backed production capture stays strict even when a
        // new caller omits the optional startup/cold-probe context.
        val productionContext = startupContext ?: nativeContext
        return prepareWithCaptureRetirement(
            prepare = { worker.prepareVod(feeds, positionMs, clockLabel, preferredHeight, commentary, minimumHeight,
                preferredHeights, coldNativeProbe, primaryProgramme, compactTrialBaseline, startupClock, productionContext,
                allowLocalCompatibleRung, reservedAtlasSlots, expandReservedAtlas, exactHeights, initialThermalStatus, programmeReserveMs, incumbentLabels, currentReserve, earlyWindow.takeIf { expectedWarmReceipt == null && pickerArchiveAccess == null },
                wideAutoLabels, wideDecoderName, progressiveAdaptiveDelivery, quickOnboards, runningFrameRate,
                coldFitOnboards = coldFitOnboards, earlyPrior = earlyPrior, relayProbePosition = relayProbePosition,
                programmeRecovery = programmeRecovery, relayCameraLabels = relayCameraLabels) },
            retire = {
                val retirement=ArchiveRetirementSteps()
                retirement.run { finiteOffers = worker.offeredSourceDimensions }
                retirement.run { worker.reset() }
                retirement.finish()
            })
    }

    suspend fun captureNext(group: String, feeds: List<F1DashFeedCapture.Feed>,
                            published: List<RollingFeedPreparation> = emptyList(),
                            prerequisiteLanes: Set<Int> = emptySet(),
                            openedOffer: PublishedFeedRead? = null): F1DashFeedCapture.Snapshot {
        beginRollingCapture(group)
        if (feeds.all { ManifestProtocol.fromUrl(it.manifestUrl) == ManifestProtocol.HLS }) usingHls = true
        if (usingHls) return hls.captureAtPosition(group, feeds, 0, live = true, published = published,
            prerequisiteLanes = prerequisiteLanes, openedOffer = openedOffer)
        val snapshot = dash.captureNext(group, feeds, published, prerequisiteLanes, openedOffer)
        if (snapshot.failure != null && snapshot.actualManifests.values.any { it == ManifestProtocol.HLS } &&
            snapshot.actualManifests.values.none { it == ManifestProtocol.DASH }) {
            usingHls = true
            return hls.captureAtPosition(group, feeds, 0, live = true, published = published,
                prerequisiteLanes = prerequisiteLanes, openedOffer = openedOffer)
        }
        return snapshot
    }

    suspend fun captureLiveAtPosition(group: String, feeds: List<F1DashFeedCapture.Feed>, dashPositionMs: Long,
                                      hlsPositionMs: Long,
                                      published: List<RollingFeedPreparation> = emptyList(),
                                      prerequisiteLanes: Set<Int> = emptySet(),
                                      mediaPriority: Set<Int> = emptySet(),
                                      openedOffer: PublishedFeedRead? = null,
                                      exactHlsStartUs: Long? = null): F1DashFeedCapture.Snapshot {
        beginRollingCapture(group)
        if (feeds.all { ManifestProtocol.fromUrl(it.manifestUrl) == ManifestProtocol.HLS }) usingHls = true
        if (usingHls) return hls.captureAtPosition(group, feeds, hlsPositionMs, live = true, followLiveEdge = false,
            published = published, prerequisiteLanes = prerequisiteLanes, mediaPriority = mediaPriority, openedOffer = openedOffer, exactStartUs = exactHlsStartUs)
        require(exactHlsStartUs == null) { "Exact DASH live cuts require the successor capture" }
        val snapshot = dash.captureAtPosition(group, feeds, dashPositionMs, published, prerequisiteLanes, openedOffer)
        if (snapshot.failure != null && snapshot.actualManifests.values.any { it == ManifestProtocol.HLS } &&
            snapshot.actualManifests.values.none { it == ManifestProtocol.DASH }) {
            usingHls = true
            return hls.captureAtPosition(group, feeds, hlsPositionMs, live = true, followLiveEdge = false,
                published = published, prerequisiteLanes = prerequisiteLanes, mediaPriority = mediaPriority, openedOffer = openedOffer, exactStartUs = exactHlsStartUs)
        }
        return snapshot
    }

    /** Capture a timeshifted window and express its coverage in the active Cast programme clock. */
    suspend fun captureLiveProgramme(
        group: String,
        feeds: List<F1DashFeedCapture.Feed>,
        clock: app.grandvisor.cast.CastLiveProgrammeClock,
        positionMs: Long,
        published: List<RollingFeedPreparation> = emptyList(),
        prerequisiteLanes: Set<Int> = emptySet(),
        mediaPriority: Set<Int> = emptySet(),
        openedOffer: PublishedFeedRead? = null,
        exactStartUs: Long? = null,
    ): F1DashFeedCapture.Snapshot {
        val snapshot = captureLiveAtPosition(group, feeds, clock.dashPosition(positionMs), clock.hlsPosition(positionMs),
            published, prerequisiteLanes, mediaPriority, openedOffer,
            exactStartUs?.let { Math.subtractExact(it, Math.multiplyExact(clock.hlsOffsetMs, 1_000L)) })
        val protocol = snapshot.actualManifests.values.toSet().singleOrNull() ?: return snapshot.copy(outputTiming = null)
        val sourceWindow = if (protocol == ManifestProtocol.DASH) dashOutputTiming(group, snapshot) else snapshot.outputTiming
        return snapshot.copy(outputTiming = sourceWindow?.let { clock.windowOnProgrammeClock(it, protocol) })
    }

    private fun dashOutputTiming(group: String, snapshot: F1DashFeedCapture.Snapshot): CmafWindowTiming? {
        val aligned = snapshot.alignedSegmentTimeUs ?: return null
        val window = ProtectedHevcLiveComposition.outputTiming(group) ?: return null
        val latestStart = ProtectedHevcLiveComposition.latestOutputStartUs(group) ?: return null
        return window.shifted(Math.subtractExact(aligned, latestStart))
    }

    suspend fun captureAtPosition(group: String, feeds: List<F1DashFeedCapture.Feed>, playbackPositionMs: Long,
                                  growingReference: GrowingHlsClock.Reference? = null,
                                  allowGrowing: Boolean = false,
                                  published: List<RollingFeedPreparation> = emptyList(),
                                  prerequisiteLanes: Set<Int> = emptySet(),
                                  mediaPriority: Set<Int> = emptySet(),
                                  openedOffer: PublishedFeedRead? = null,
                                  exactStartUs: Long? = null): F1DashFeedCapture.Snapshot {
        beginRollingCapture(group)
        if (feeds.all { ManifestProtocol.fromUrl(it.manifestUrl) == ManifestProtocol.HLS }) usingHls = true
        if (usingHls) return hls.captureAtPosition(group, feeds, playbackPositionMs,
            growingReference = growingReference, allowGrowing = allowGrowing, published = published,
            prerequisiteLanes = prerequisiteLanes, mediaPriority = mediaPriority, openedOffer = openedOffer, exactStartUs = exactStartUs)
        require(exactStartUs == null) { "Exact DASH replay cuts require the successor capture" }
        val snapshot = dash.captureAtPosition(group, feeds, playbackPositionMs, published, prerequisiteLanes, openedOffer)
        // Extensionless/redirected HLS responses are identified by their bodies, then reparsed
        // by the HLS parser. This opens no extra F1 playback session.
        if (snapshot.failure != null && snapshot.actualManifests.values.any { it == ManifestProtocol.HLS } &&
            snapshot.actualManifests.values.none { it == ManifestProtocol.DASH }) {
            usingHls = true
            return hls.captureAtPosition(group, feeds, playbackPositionMs,
                growingReference = growingReference, allowGrowing = allowGrowing, published = published,
                prerequisiteLanes = prerequisiteLanes, mediaPriority = mediaPriority, openedOffer = openedOffer, exactStartUs = exactStartUs)
        }
        val timing = dashOutputTiming(group, snapshot) ?: return snapshot
        return snapshot.copy(outputTiming = timing)
    }

    val hlsProgrammes get() = if (usingHls) hls.programmes else emptyMap()

    fun stitchingRoute(group: String): String = if (usingHls) hls.stitchingRoute(group)
        else ProtectedHevcLiveComposition.stitchingRoute(group)

    internal fun protectedSourceRead(group: String, version: Long, lane: Int): F1DashFeedCapture.SourceRead? =
        if (usingHls) hls.protectedSourceRead(group,version,lane) else dash.sourceRead(group,version,lane)

    fun latestOutputVersion(group: String): Long? =
        if (usingHls) hls.latestOutputVersion(group)
        else ProtectedHevcLiveComposition.latestOutputVersion(group)

    fun outputWindow(group: String, shareNative: Boolean = false) =
        if (usingHls) hls.outputWindow(group, shareNative)
        else ProtectedHevcLiveComposition.outputWindow(group, shareNative)
    fun widevinePssh(): ByteArray? = if (usingHls) hls.widevinePssh() else dash.widevinePssh()
    override fun reset() {
        usingHls = false
        rollingGroup = null
        preparedSuccessor = null
        finiteOffers = emptyMap()
        val retirement=ArchiveRetirementSteps()
        retirement.run { dashCapture?.reset() }
        retirement.run { hlsCapture?.reset() }
        retirement.run { rollingSources?.close() }
        retirement.finish()
    }
}

/** A capture worker is retired before handing its independently owned result
 * to the caller. A throwing retirement must not discard that result, nor
 * replace the primary preparation failure. */
internal suspend fun <T:AutoCloseable> prepareWithCaptureRetirement(
    prepare:suspend ()->T, retire:()->Unit
):T {
    val result:T
    try { result=prepare() }
    catch(failure:Throwable){
        val retirement=ArchiveRetirementSteps(failure)
        retirement.run(retire)
        retirement.finish()
        throw failure
    }
    try { retire() }
    catch(failure:Throwable){
        val retirement=ArchiveRetirementSteps(failure)
        retirement.run { result.close() }
        retirement.finish()
        throw failure
    }
    return result
}
