package app.grandvisor.tiled

import android.net.Uri
import app.grandvisor.ManifestProtocol
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import java.io.ByteArrayInputStream
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.dash.DashSegmentIndex
import androidx.media3.exoplayer.dash.DashUtil
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.Period
import androidx.media3.exoplayer.dash.manifest.Representation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import java.util.concurrent.Executors
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlin.math.abs

/** One indexed owner per selected lane. The caller joins all producers before
 * closing, including on cancellation. Inspection never occupies an HTTP slot. */
internal class DashInitializationReads(count: Int, private val requests: Semaphore) : AutoCloseable {
    private val owned = arrayOfNulls<ByteArray>(count)
    private val inspections = Semaphore(2)

    suspend fun <T> load(index: Int, read: () -> ByteArray, inspect: suspend (ByteArray) -> T): T {
        requests.withPermit {
            runInterruptible {
                check(owned[index] == null)
                // Transfer ownership before an interruptible return can be
                // discarded. The outer finally also wipes failed inspections.
                owned[index] = read()
            }
        }
        return inspections.withPermit {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            inspect(bytes(index))
        }
    }

    fun bytes(index: Int): ByteArray = requireNotNull(owned[index])

    override fun close() {
        owned.forEachIndexed { index, bytes ->
            bytes?.fill(0)
            owned[index] = null
        }
    }
}

/**
 * Acquires real CMAF inputs from the per-channel DASH URLs returned by F1's single multifeed
 * PLAY session. This deliberately uses Media3 DataSource + DashManifest/DashSegmentIndex only:
 * it does not create an ExoPlayer, MediaCodec, Surface, or additional DRM session.
 *
 * The selected protected fragments are handed to [ProtectedHevcLiveComposition]. That component
 * validates the actual CMAF track, HEVC tile metadata, CBCS protection, picture order and timing
 * before producing any output. No clear samples or DRM keys are requested here.
 *
 * F1 can publish the newest segment before every CDN edge has it. We therefore consider a small
 * recent window and only fetch a segment when every selected feed has a presentation-time match.
 */
@OptIn(UnstableApi::class)
internal class F1DashFeedCapture(
    userAgent: String,
    ascendon: String,
    entitlement: String,
    private val maximumVideoHeight: Int = 2160,
    private val segmentTimeToleranceUs: Long = 250_000L,
    dataSourceFactory: DataSource.Factory? = null,
    private val minimumVideoHeight: Int = 0,
    private val autoPreferredHeight: Int? = null,
    private val autoBandwidthBps: Long? = null,
    private val prepareProtectedPrefixes: () -> Boolean = { false },
    private val rollingAuthority: RollingFeedAuthority =
        RollingFeedAuthority(userAgent, ascendon, entitlement, dataSourceFactory),
    private val rollingSources: RollingSourceHistory? = null,
) : CmafCaptureLifecycle {
    data class Feed(
        val label: String,
        val manifestUrl: String,
        /** Per-feed resolution ceiling. Null retains the existing common-rendition selection. */
        val preferredHeight: Int? = null,
        val alternativeManifestUrls: List<String> = emptyList(),
    ) {
        override fun toString() = "Feed(label=$label, preferredHeight=$preferredHeight)"
    }

    data class Snapshot(
        val selectedWidth: Int?,
        val selectedHeight: Int?,
        val selectedCodecs: String?,
        val alignedSegmentTimeUs: Long?,
        val capturedFeeds: Int,
        val compositionStatus: String,
        val detail: String? = null,
        val failure: CaptureFailure? = null,
        val actualManifests: Map<String, ManifestProtocol> = emptyMap(),
        val outputTiming: CmafWindowTiming? = null,
    )

    private data class LoadedFeed(
        val feed: Feed,
        val manifest: DashManifest,
        val period: Period,
        val periodIndex: Int,
        // Reuse exactly the validated index/init/base URL set across selection,
        // warm handoff and refresh. A higher unindexed offer cannot win again.
        val usable: List<Representation>,
        val representation: Representation,
        val index: DashSegmentIndex,
        val baseUrl: String,
        val initializationUri: androidx.media3.exoplayer.dash.manifest.RangedUri,
        val periodDurationUs: Long,
        val prepared: Boolean = false,
        val manifestRead: PrerequisiteRead? = null,
    )

    private class PreparedWindowUnavailable : IOException()

    private class PublishedInput(
        override val window: PublishedMediaWindow,
        val availabilityStartMs: Long,
        val handoff: RollingFeedHandoff<LoadedFeed>,
    ) : RollingFeedPreparation {
        override fun reusable(nowMs:Long) = handoff.reusable(nowMs)
        override fun close() = handoff.clear()
    }

    private class StaticManifest(
        val manifest: DashManifest, val scope: Any, val expires: Long, val weight: Int,
    ) {
        private val declared = HashMap<Int,List<Representation>>()
        @Synchronized fun representations(period:Int, load:()->List<Representation>):List<Representation> =
            declared.getOrPut(period,load)
    }
    private val staticManifests = LinkedHashMap<String,StaticManifest>(8,.75f,true)
    private var staticManifestRetired=false
    private fun cachedManifest(uri:String,scope:Any?):StaticManifest? = synchronized(staticManifests) {
        val now=android.os.SystemClock.elapsedRealtime()
        staticManifests.entries.removeAll{it.value.scope!=scope||it.value.expires<=now}
        if(scope==null||staticManifestRetired)null else staticManifests[uri]
    }
    private fun rememberManifest(uri:String,value:StaticManifest) = synchronized(staticManifests) {
        if(staticManifestRetired)return@synchronized
        staticManifests[uri]=value
        while(staticManifests.size>8||staticManifests.values.sumOf{it.weight}>4*1024*1024) {
            val iterator=staticManifests.entries.iterator();iterator.next();iterator.remove()
        }
    }

    private data class SegmentCandidate(
        val number: Long,
        val absoluteStartUs: Long,
    )

    private data class InitializationKey(
        val group: String, val manifest: String, val periodIndex: Int, val periodStartMs: Long,
        val format: Format, val base: String, val range: androidx.media3.exoplayer.dash.manifest.RangedUri,
    ) {
        override fun toString() = "InitializationKey(redacted)"
    }

    private data class InitState(
        val key: InitializationKey,
        val report: CmafBoxInspector.Report,
        val rollingId: String?,
        val initializationRead: PrerequisiteRead? = null,
    )

    private val httpFactory: DataSource.Factory = dataSourceFactory ?: app.grandvisor.MediaOriginRecovery.Factory(
        app.grandvisor.PlanRMediaTransport.factory(userAgent,mapOf("ascendontoken" to ascendon,"entitlementtoken" to entitlement))
        )

    private val reader = CmafHttpReader(httpFactory, traceArchive = true)
    private val compositionDispatcher: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor { task ->
        Thread({
            // Active rolling composition is playback-critical: prefer it over
            // speculative warmup, but below UI and the display-priority GL thread.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + 2)
            task.run()
        }, "PitwallDashHevcComposition").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val actualProtocols = java.util.concurrent.ConcurrentHashMap<String, ManifestProtocol>()
    private val advertised = java.util.concurrent.ConcurrentHashMap<String, List<Pair<Int, Int>>>()
    val offeredSourceDimensions: Map<String, List<Pair<Int, Int>>> get() = advertised.toMap()
    private val initializationByLabel = java.util.concurrent.ConcurrentHashMap<String, InitState>()
    @Volatile private var latestWidevinePssh: ByteArray? = null
    internal data class PrerequisiteRead(val requestId: Long, val bytes: Int, val beginNs: Long, val endNs: Long)
    internal data class SourceRead(val lane: Int, val requestId: Long, val bytes: Int,
                                   val beginNs: Long, val endNs: Long,
                                   val manifest: PrerequisiteRead? = null, val initialization: PrerequisiteRead? = null,
                                   val bodyHistory: ObservedMediaBodyHistory.Result? = null,
                                   val protocol: ManifestProtocol = ManifestProtocol.DASH,
                                   val playlist: PrerequisiteRead? = null, val directMedia: Boolean = false)

    private fun CmafHttpReader.Response.prerequisiteRead(beginNs: Long): PrerequisiteRead? =
        observedRequest?.takeIf { beginNs > 0L }?.let { PrerequisiteRead(it,bytes.size,beginNs,System.nanoTime()) }
    private data class PublishedReads(val group: String, val version: Long, val reads: List<SourceRead>)
    @Volatile private var publishedReads: PublishedReads? = null

    internal fun sourceRead(group: String, version: Long, lane: Int): SourceRead? =
        publishedReads?.takeIf { it.group == group && it.version == version }?.reads?.singleOrNull { it.lane == lane }

    private var lastCapturedSegmentStartUs: Long? = null
    internal var finiteReplaySuccessorReady = false
        private set
    internal var publishedLiveSuccessorOriginMs: Long? = null
        private set
    internal var liveEdgeSuccessorTiming: CmafWindowTiming? = null
        private set
    private class SuccessorIndex(val publicationOriginMs: Long? = null)

    init {
        require(userAgent.isNotBlank()) { "F1 media User-Agent is required" }
        require(ascendon.isNotBlank() && entitlement.isNotBlank()) {
            "F1 media authorization tokens are required for DASH segment capture"
        }
        require(maximumVideoHeight > 0) { "Maximum HEVC rendition height must be positive" }
        require(segmentTimeToleranceUs in 1..1_000_000L) {
            "DASH feed alignment tolerance is outside the supported range"
        }
    }

    /**
     * Fetches one newest common CMAF segment from all selected F1 feeds.
     *
     * This method is safe to call repeatedly from a single background coroutine. Manifest refresh,
     * CDN retries, and composition are intentionally serialized per instance so two polls cannot
     * overwrite a feed's initialization or process one live segment twice.
     */
    suspend fun captureNext(group: String, feeds: List<Feed>,
                            published: List<RollingFeedPreparation> = emptyList(),
                            prerequisiteLanes: Set<Int> = emptySet(),
                            openedOffer: PublishedFeedRead? = null): Snapshot = withContext(Dispatchers.IO) {
        require(group.isNotBlank()) { "Composition group is required" }
        val reservedProgramme = feeds.singleOrNull()?.let {
            ProtectedHevcLiveComposition.reservesProgrammeSlot(group, it.label)
        } == true
        require(feeds.size in 2..8 || reservedProgramme) {
            "Live protected HEVC composition supports two to eight selected feeds"
        }
        require(feeds.map { it.label }.distinct().size == feeds.size &&
            feeds.all { it.label.isNotBlank() && it.manifestUrl.isNotBlank() }) {
            "Selected F1 feed labels and DASH URLs must be present and unique"
        }

        try {
            withSelected(group, feeds, null, published, prerequisiteLanes = prerequisiteLanes, openedOffer = openedOffer) { selectedWithIndexes, awaitInitialization ->
                val chosenSize = selectedWithIndexes.first().representation.format.let { it.width to it.height }
                val candidateWindows = selectedWithIndexes.map { item -> publishedCandidates(item, recentSegments(item)) }
                val aligned = findNewestAligned(candidates = candidateWindows, afterUs = lastCapturedSegmentStartUs,
                    allowSingle = reservedProgramme)
                    ?: if (selectedWithIndexes.any { it.prepared }) throw PreparedWindowUnavailable()
                    else throw IOException("Waiting for a common published F1 HEVC segment across selected feeds")
                val previous = lastCapturedSegmentStartUs
                if (previous != null && aligned.first().absoluteStartUs <= previous) {
                    return@withSelected Snapshot(
                        selectedWidth = chosenSize.first,
                        selectedHeight = chosenSize.second,
                        selectedCodecs = selectedWithIndexes.first().representation.format.codecs,
                        alignedSegmentTimeUs = aligned.first().absoluteStartUs,
                        capturedFeeds = 0,
                        compositionStatus = ProtectedHevcLiveComposition.status(group),
                        actualManifests = actualProtocols.toMap(),
                        detail = "Waiting for the next F1 segment",
                    )
                }

                val overlap = isPublishedAlignment(selectedWithIndexes, aligned)
                if (!overlap && selectedWithIndexes.any { it.prepared }) throw PreparedWindowUnavailable()
                val media = captureAlignedMedia(group, selectedWithIndexes, aligned, archive = false,
                    waitForInitialization = awaitInitialization, overlapInitialization = overlap)
                lastCapturedSegmentStartUs = aligned.first().absoluteStartUs
                liveEdgeSuccessorTiming = if (overlap) exactLiveEdgeTiming(selectedWithIndexes, aligned) else null
                publishedLiveSuccessorOriginMs = liveEdgeSuccessorTiming?.let {
                    selectedWithIndexes.first().manifest.availabilityStartTimeMs
                }

                Snapshot(
                    selectedWidth = chosenSize.first,
                    selectedHeight = chosenSize.second,
                    selectedCodecs = selectedWithIndexes.first().representation.format.codecs,
                    alignedSegmentTimeUs = aligned.first().absoluteStartUs,
                    capturedFeeds = media.size,
                    compositionStatus = ProtectedHevcLiveComposition.status(group),
                    actualManifests = actualProtocols.toMap(),
                )
            }
        } catch (_: PreparedWindowUnavailable) {
            captureNext(group, feeds, prerequisiteLanes = prerequisiteLanes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Snapshot(
                selectedWidth = null,
                selectedHeight = null,
                selectedCodecs = null,
                alignedSegmentTimeUs = null,
                capturedFeeds = 0,
                compositionStatus = ProtectedHevcLiveComposition.status(group),
                actualManifests = actualProtocols.toMap(),
                detail = CaptureFailure.from(error).reason.take(240),
                failure = CaptureFailure.from(error),
            )
        }
    }

    /**
     * Captures the next aligned encrypted CMAF segment at the current VOD playback position.
     * Unlike [captureNext], this does not choose the newest segment in the manifest, which would
     * jump an archive straight to its final segment. Calls are serialized by the owning test job.
     */
    suspend fun captureAtPosition(
        group: String,
        feeds: List<Feed>,
        playbackPositionMs: Long,
        published: List<RollingFeedPreparation> = emptyList(),
        prerequisiteLanes: Set<Int> = emptySet(),
        openedOffer: PublishedFeedRead? = null,
    ): Snapshot = captureArchive(group, feeds, playbackPositionMs, published, prerequisiteLanes = prerequisiteLanes,
        openedOffer = openedOffer)

    internal suspend fun captureFiniteSuccessor(
        group: String, feeds: List<Feed>, playbackPositionMs: Long, exactStartUs: Long?,
        onExactEarlyOutput: ((Snapshot) -> Unit)? = null,
    ): Snapshot = captureArchive(group, feeds, playbackPositionMs, emptyList(),
        successor = SuccessorIndex(), exactStartUs = exactStartUs, onExactEarlyOutput = onExactEarlyOutput)

    internal suspend fun capturePublishedSuccessor(
        group: String, feeds: List<Feed>, playbackPositionMs: Long, exactStartUs: Long?, publicationOriginMs: Long,
        published: List<RollingFeedPreparation> = emptyList(),
        prerequisiteLanes: Set<Int> = emptySet(),
        openedOffer: PublishedFeedRead? = null,
    ): Snapshot = captureArchive(group, feeds, playbackPositionMs, published,
        successor = SuccessorIndex(publicationOriginMs), exactStartUs = exactStartUs,
        prerequisiteLanes = prerequisiteLanes, openedOffer = openedOffer)

    private suspend fun captureArchive(
        group: String, feeds: List<Feed>, playbackPositionMs: Long, published: List<RollingFeedPreparation>,
        successor: SuccessorIndex? = null, exactStartUs: Long? = null,
        prerequisiteLanes: Set<Int> = emptySet(),
        openedOffer: PublishedFeedRead? = null,
        onExactEarlyOutput: ((Snapshot) -> Unit)? = null,
    ): Snapshot = withContext(Dispatchers.IO) {
        require(group.isNotBlank()) { "Composition group is required" }
        val reservedProgramme = feeds.singleOrNull()?.let {
            ProtectedHevcLiveComposition.reservesProgrammeSlot(group, it.label)
        } == true
        require(feeds.size in 2..8 || reservedProgramme) {
            "Protected archive HEVC composition supports two to eight selected feeds"
        }
        require(playbackPositionMs >= 0L) { "Archive playback position cannot be negative" }
        require(feeds.map { it.label }.distinct().size == feeds.size &&
            feeds.all { it.label.isNotBlank() && it.manifestUrl.isNotBlank() }) {
            "Selected F1 feed labels and DASH URLs must be present and unique"
        }

        try {
            withSelected(group, feeds, playbackPositionMs, published, successor, prerequisiteLanes, openedOffer) { selectedWithIndexes, awaitInitialization ->
                val chosenSize = selectedWithIndexes.first().representation.format.let { it.width to it.height }
                val candidateWindows = selectedWithIndexes.map { item ->
                    val candidates = publishedCandidates(item, archiveSegmentsNearPosition(item, playbackPositionMs),
                        requirePublished = successor?.publicationOriginMs != null)
                    if (exactStartUs == null) candidates else candidates.filter { it.absoluteStartUs == exactStartUs }
                }
                val previous = lastCapturedSegmentStartUs
                val aligned = ArchiveDashSegmentSelector.selectAligned(
                    candidateWindows = candidateWindows.map { window ->
                        window.map { ArchiveDashSegmentSelector.Candidate(it.number, it.absoluteStartUs) }
                    },
                    targetTimeUs = exactStartUs ?: Math.multiplyExact(playbackPositionMs, 1_000L),
                    previousStartUs = previous,
                    toleranceUs = segmentTimeToleranceUs,
                    allowSingle = reservedProgramme,
                )?.map { SegmentCandidate(it.number, it.absoluteStartUs) }
                    ?: if (selectedWithIndexes.any { it.prepared }) throw PreparedWindowUnavailable()
                    else return@withSelected Snapshot(
                        selectedWidth = chosenSize.first,
                        selectedHeight = chosenSize.second,
                        selectedCodecs = selectedWithIndexes.first().representation.format.codecs,
                        alignedSegmentTimeUs = null,
                        capturedFeeds = 0,
                        compositionStatus = ProtectedHevcLiveComposition.status(group),
                        actualManifests = actualProtocols.toMap(),
                        detail = if (successor?.publicationOriginMs != null) "Waiting for the exact published DASH fragment"
                            else if (previous == null) "Fragment alignment failure at the current archive position"
                            else "Waiting for the next contiguous archive segment",
                        failure = if (previous == null && successor?.publicationOriginMs == null)
                            CaptureFailure("Fragment alignment failure at the current archive position", false) else null,
                    )

                val publishedAlignment = isPublishedAlignment(selectedWithIndexes, aligned)
                val finiteAlignment = isFiniteReplayAlignment(selectedWithIndexes, aligned)
                if (successor != null) {
                    if (successor.publicationOriginMs != null && !publishedAlignment)
                        throw IOException("Waiting for the exact published DASH fragment")
                    if (successor.publicationOriginMs == null && !finiteAlignment)
                        throw PermanentCaptureException("DASH successor lost its finite archive index")
                }
                if (!publishedAlignment && !finiteAlignment && selectedWithIndexes.any { it.prepared })
                    throw PreparedWindowUnavailable()
                val exactEarly = onExactEarlyOutput?.takeIf {
                    finiteAlignment && successor != null && successor.publicationOriginMs == null &&
                        exactStartUs != null && feeds.size == 2 && aligned.all { unit -> unit.absoluteStartUs == exactStartUs }
                }
                val media = captureAlignedMedia(group, selectedWithIndexes, aligned, archive = true,
                    waitForInitialization = awaitInitialization,
                    overlapInitialization = publishedAlignment ||
                        finiteAlignment && selectedWithIndexes.all { it.index.isExplicit },
                    onExactEarlyOutput = exactEarly?.let { callback ->
                        {
                            callback(Snapshot(chosenSize.first, chosenSize.second,
                                selectedWithIndexes.first().representation.format.codecs,
                                aligned.first().absoluteStartUs, feeds.size,
                                ProtectedHevcLiveComposition.status(group), actualManifests = actualProtocols.toMap()))
                        }
                    })
                ProtectedHevcLiveComposition.rejectionReason(group)?.let {
                    throw PermanentCaptureException("HEVC/CMAF composition rejected: $it")
                }
                lastCapturedSegmentStartUs = aligned.first().absoluteStartUs
                val explicit = selectedWithIndexes.all { it.index.isExplicit }
                finiteReplaySuccessorReady = finiteAlignment && explicit
                publishedLiveSuccessorOriginMs = if (publishedAlignment && explicit)
                    selectedWithIndexes.first().manifest.availabilityStartTimeMs.takeIf { origin ->
                        selectedWithIndexes.all { sameLiveOrigin(it, origin) }
                    } else null
                liveEdgeSuccessorTiming = publishedLiveSuccessorOriginMs?.let {
                    exactLiveEdgeTiming(selectedWithIndexes, aligned)
                }

                Snapshot(
                    selectedWidth = chosenSize.first,
                    selectedHeight = chosenSize.second,
                    selectedCodecs = selectedWithIndexes.first().representation.format.codecs,
                    alignedSegmentTimeUs = aligned.first().absoluteStartUs,
                    capturedFeeds = media.size,
                    compositionStatus = ProtectedHevcLiveComposition.status(group),
                    actualManifests = actualProtocols.toMap(),
                )
            }
        } catch (_: PreparedWindowUnavailable) {
            captureArchive(group, feeds, playbackPositionMs, emptyList(), successor, exactStartUs, prerequisiteLanes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Snapshot(
                selectedWidth = null,
                selectedHeight = null,
                selectedCodecs = null,
                alignedSegmentTimeUs = null,
                capturedFeeds = 0,
                compositionStatus = ProtectedHevcLiveComposition.status(group),
                actualManifests = actualProtocols.toMap(),
                detail = CaptureFailure.from(error).reason.take(240),
                failure = CaptureFailure.from(error),
            )
        }
    }

    internal fun a13LiveHistory(authority: RollingFeedAuthority): RollingSourceHistory? =
        rollingSources?.takeIf { rollingAuthority.matches(authority) }

    internal suspend fun warmProtectedA13(feed: Feed, positionMs: Long, token: Any, current: () -> Boolean,
                                           live: Boolean = false): Int? {
        val history = rollingSources ?: return null
        val epoch = rollingAuthority.network().takeIf { it.known } ?: return null
        fun admitted() = current() && epoch == rollingAuthority.network() && !Thread.currentThread().isInterrupted &&
            app.grandvisor.MediaOriginRecovery.programmeReads.get() == 0
        if (!admitted()) return null
        val loaded = loadFeed(feed, positionMs.takeUnless { live })
        if (loaded.manifest.dynamic != live || !admitted()) return null
        val height = app.grandvisor.CameraReadPolicy.a13InitialHeight(loaded.usable.map { it.format.height }) ?: return null
        val representation = loaded.usable.filter { it.format.height == height }.maxByOrNull { it.format.bitrate } ?: return null
        val item = selectRepresentation(loaded, representation)
        val origin = if (live) loaded.manifest.availabilityStartTimeMs else 0L
        val sourceMs = if (live) {
            if (!sameLiveOrigin(item, origin)) return null
            val window = PublishedMediaWindow.dash(item.manifest, item.periodIndex, item.index,
                System.currentTimeMillis()) ?: return null
            app.grandvisor.A13WarmPolicy.livePosition(positionMs, origin, window.firstMs, window.endMs) ?: return null
        } else positionMs
        val near = archiveSegmentsNearPosition(item, sourceMs)
        val candidates = if (live) publishedCandidates(item, near, requirePublished = true) else near
        val at = candidates.indexOfLast { it.absoluteStartUs <= sourceMs * 1000L }
        val centre = candidates.getOrNull(at) ?: return null
        if (sourceMs * 1000L - centre.absoluteStartUs >= item.index.getDurationUs(centre.number, item.periodDurationUs)) return null
        return runInterruptible(Dispatchers.IO) {
            val init = item.initializationUri
            val request = DashUtil.buildDataSpec(representation, item.baseUrl, init, 0, emptyMap())
            val response = reader.read(request, MAX_INITIALIZATION_BYTES, verifyEnd = true, speculative = true,
                recoveryPriority = app.grandvisor.OriginRecoveryPriority.PREPARATION, playbackReadCancelled = { !admitted() })
            try {
                if (!admitted() || response.uri != request.uri) return@runInterruptible null
                val report = CmafBoxInspector.inspect(response.bytes)
                val track = report.tracks.singleOrNull { it.handler == "vide" } ?: return@runInterruptible null
                if (report.errors.isNotEmpty() || !track.encrypted || track.protectionScheme != "cbcs" ||
                    track.trackEncryption?.defaultIsProtected != true) return@runInterruptible null
                val id = RollingSourceHistory.initializationId(response.bytes)
                var ready = false
                val indices = listOf(at, at + 1, at - 1)
                history.advanceA13(token, feed.manifestUrl, indices.mapNotNull { candidates.getOrNull(it)?.absoluteStartUs }.toSet())
                for (i in indices) {
                    if (!admitted()) break
                    val segment = candidates.getOrNull(i) ?: continue
                    val media = item.index.getSegmentUrl(segment.number)
                    val key = RollingSourceHistory.Key(feed.manifestUrl, representation.format.id.orEmpty(),
                        media.resolveUri(item.baseUrl), media.start, media.length,
                        init.resolveUri(item.baseUrl), init.start, init.length, segment.absoluteStartUs,
                        item.index.getDurationUs(segment.number, item.periodDurationUs), item.period.startMs)
                    if (!history.hasA13(token, key, id)) {
                        val spec = DashUtil.buildDataSpec(representation, item.baseUrl, media, 0, emptyMap())
                        val part = reader.read(spec, 2 * 1024 * 1024, verifyEnd = true, speculative = true,
                            cacheMetadata = true, validateContainerFraming = true,
                            recoveryPriority = app.grandvisor.OriginRecoveryPriority.PREPARATION,
                            playbackReadCancelled = { !admitted() })
                        try {
                            if (admitted() && part.uri == key.media &&
                                part.metadataFreshness == ArchiveResponseFreshness.Outcome.FRESH) {
                                history.publishA13(token, key, RollingSourceHistory.Body(part.bytes, id, part.metadataExpiresAtMs),
                                    epoch, response.bytes, feed.label, origin * 1000L + segment.absoluteStartUs, height)
                            }
                        } finally { part.bytes.fill(0) }
                    }
                    if (i == at) ready = history.hasA13(token, key, id)
                }
                height.takeIf { ready && admitted() }
            } finally { response.bytes.fill(0) }
        }
    }

    private fun archiveSegmentsNearPosition(
        feed: LoadedFeed,
        playbackPositionMs: Long
    ): List<SegmentCandidate> {
        val durationUs = feed.periodDurationUs
        if (feed.manifest.dynamic) {
            return LiveDashSegmentWindow.near(feed.index, durationUs, feed.period.startMs * 1000,
                System.currentTimeMillis() * 1000, playbackPositionMs * 1000,
                RECENT_SEGMENT_WINDOW.toLong(), ARCHIVE_LOOKAHEAD_SEGMENTS.toLong())
                .map { SegmentCandidate(it.number, it.absoluteStartUs) }
        }
        if (durationUs <= 0L || durationUs == C.TIME_UNSET) {
            throw PermanentCaptureException("${feed.feed.label}: archive DASH Period has no finite duration")
        }
        val index = feed.index
        val count = index.getSegmentCount(durationUs)
        if (count <= 0L || count == DashSegmentIndex.INDEX_UNBOUNDED.toLong()) {
            throw PermanentCaptureException("${feed.feed.label}: archive DASH index is not a finite VOD index")
        }
        val first = index.firstSegmentNum
        val last = Math.addExact(first, count - 1L)
        val periodStartUs = Math.multiplyExact(feed.period.startMs, 1_000L)
        val absolutePositionUs = Math.multiplyExact(playbackPositionMs, 1_000L)
        val positionInPeriodUs = absolutePositionUs - periodStartUs
        if (positionInPeriodUs < 0L || positionInPeriodUs >= durationUs) {
            throw PermanentCaptureException(
                "${feed.feed.label}: current playback position is outside the final DASH Period"
            )
        }
        val current = index.getSegmentNum(positionInPeriodUs, durationUs).coerceIn(first, last)
        val begin = maxOf(first, current - RECENT_SEGMENT_WINDOW)
        val end = minOf(last, current + ARCHIVE_LOOKAHEAD_SEGMENTS)
        return (begin..end).map { number ->
            SegmentCandidate(
                number = number,
                absoluteStartUs = Math.addExact(periodStartUs, index.getTimeUs(number))
            )
        }
    }

    private suspend fun captureAlignedMedia(
        group: String,
        feeds: List<LoadedFeed>,
        aligned: List<SegmentCandidate>,
        archive: Boolean,
        waitForInitialization: suspend () -> Unit,
        overlapInitialization: Boolean,
        onExactEarlyOutput: (() -> Unit)? = null,
    ): List<String> {
        require(feeds.size == aligned.size)
        val owned = arrayOfNulls<ByteArray>(feeds.size)
        val reports = arrayOfNulls<CmafBoxInspector.Report>(feeds.size)
        val reusedEarlyInspection = BooleanArray(feeds.size)
        val firstUnitBeforeTail = BooleanArray(feeds.size)
        val firstUnitPrepared = BooleanArray(feeds.size)
        val handoffNetwork = app.grandvisor.DefaultNetworkEpoch.snapshot()
        val handoffBodies = arrayOfNulls<RollingSourceHistory.Body>(feeds.size)
        val reusedSources = BooleanArray(feeds.size)
        val sourceReads = if (app.grandvisor.DiagnosticLogs.recording) arrayOfNulls<SourceRead>(feeds.size) else null
        val priorReadVersion = if (sourceReads != null) ProtectedHevcLiveComposition.latestOutputVersion(group) ?: 0L else 0L
        val sourceKeys = if (rollingSources != null && handoffNetwork.known) aligned.mapIndexed { i, selected ->
            val feed = feeds[i]
            val media = feed.index.getSegmentUrl(selected.number)
            val init = feed.initializationUri
            RollingSourceHistory.Key(feed.feed.manifestUrl, feed.representation.format.id.orEmpty(),
                media.resolveUri(feed.baseUrl), media.start, media.length,
                init.resolveUri(feed.baseUrl), init.start, init.length, selected.absoluteStartUs,
                feed.index.getDurationUs(selected.number, feed.periodDurationUs), feed.period.startMs)
        } else emptyList()
        val trial = app.grandvisor.PlanRProduction.current
        val early = app.grandvisor.PlanRProduction.earlyInspection
        val inspectors = Semaphore(2)
        val started = android.os.SystemClock.elapsedRealtime()
        val forecast = SpeculativeMemoryAdmission.process.beginForeground(
            SpeculativeMemoryAdmission.sourceForecast(feeds.size, MAX_MEDIA_FRAGMENT_BYTES))
        val initializationVerified = java.util.concurrent.atomic.AtomicBoolean()
        val mediaReadStartedBeforeInitialization = java.util.concurrent.atomic.AtomicBoolean()
        var earlyGroup: ProtectedHevcLiveComposition.AlignedPreparation? = null
        try {
            val captureOwner = kotlinx.coroutines.currentCoroutineContext()
            val currentTransaction = java.util.concurrent.atomic.AtomicReference<ProtectedHevcLiveComposition.AlignedPreparation?>()
            // Network requests run concurrently without blocking the global
            // encrypted-composition critical section or video display thread.
            val transaction = coroutineScope {
                suspend fun ready() {
                    waitForInitialization()
                    initializationVerified.set(true)
                    if (early) withContext(compositionDispatcher) {
                        ProtectedHevcLiveComposition.beginAlignedPreparation(group, feeds.map { it.feed.label },
                            feeds.map { requireNotNull(initializationByLabel[it.feed.label]).report },
                            prepareProtectedPrefixes = prepareProtectedPrefixes()) {
                            captureOwner[kotlinx.coroutines.Job]?.isActive != false
                        }.also {
                            earlyGroup = it
                            currentTransaction.set(it)
                        }
                    }
                }
                // The media request has its exact authorized range and
                // published segment here. Keep staged bytes private until
                // initialization succeeds, including CBCS/sample validation.
                // Steady-state groups keep their existing early prefix path.
                val init = if (overlapInitialization && feeds.any {
                        initializationByLabel[it.feed.label]?.key != initializationKey(group, it)
                    }) async { ready() }
                    else {
                        ready()
                        null
                    }
                feeds.indices.map { index ->
                    async {
                        val feed = feeds[index]
                        val prefix = if (currentTransaction.get()?.acceptsPrefixes == true ||
                            init != null && early && prepareProtectedPrefixes()) {
                            { bytes: ByteArray, committed: Int ->
                                // Any still-pending network callback can pick up
                                // validated init without restarting this read.
                                currentTransaction.get()?.takeIf { it.acceptsPrefixes }
                                    ?.prefix(feed.feed.label, bytes, committed)
                                Unit
                            }
                        } else null
                        // Transfer the bytes to the indexed owner inside the
                        // interruptible call, before coroutine cancellation can
                        // discard a successfully returned buffer.
                        val key = sourceKeys.getOrNull(index)
                        val retained = runInterruptible {
                            key?.let { rollingSources?.read(it) }?.also { owned[index] = it.bytes }
                        }
                        var inspected: Triple<ByteArray, InitState, Deferred<CmafBoxInspector.Report?>>? = null
                        var firstUnitPreparation: Deferred<Unit>? = null
                        fun freshRead() {
                            inspected = null
                            if (!initializationVerified.get()) mediaReadStartedBeforeInitialization.set(true)
                            val range = feed.index.getSegmentUrl(aligned[index].number)
                            val request = DashUtil.buildDataSpec(feed.representation, feed.baseUrl, range, 0, emptyMap())
                            val inspectBeforeEnd: ((ByteArray, Int) -> Unit)? = if (prefix == null) null else { bytes, committed ->
                                prefix(bytes, committed)
                                // Only the full bounded array may be inspected. The
                                // result remains private until the ordinary EOF probe
                                // and exact initialization/array identity checks pass.
                                if (committed == bytes.size && inspected == null && firstUnitPreparation == null &&
                                    initializationVerified.get()) {
                                    val initState = initializationByLabel[feed.feed.label]
                                    if (initState != null && inspectors.tryAcquire()) {
                                        // The body is no longer writable by the HTTP
                                        // reader. Keep inspection a child of this lane so
                                        // cancellation cannot wipe it while in use.
                                        val inspection = async(Dispatchers.Default) {
                                            try {
                                                inspectAlignedDashBody(bytes, initState)
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } catch (_: RuntimeException) {
                                                // A provisional parse failure must not
                                                // interrupt the authoritative read.
                                                null
                                            }
                                        }
                                        inspection.invokeOnCompletion { inspectors.release() }
                                        inspected = Triple(bytes, initState, inspection)
                                    }
                                }
                            }
                            val offerFirstUnit: ((CmafHttpReader.FramedProtectedCandidate) -> Unit)? =
                                if (!archive || prefix == null && onExactEarlyOutput == null) null else offer@{ candidate ->
                                    val indexedOffer = onExactEarlyOutput != null && candidate.exactBoundedRange
                                    if (!indexedOffer && currentTransaction.get()?.acceptsPrefixes != true) return@offer
                                    val bytes = candidate.takeBytes()
                                    var transferred = false
                                    val task = async(Dispatchers.Default, start = CoroutineStart.LAZY) unit@{
                                        // Cold media can beat initialization. Its
                                        // private bounded copy waits without a CPU permit.
                                        init?.await()
                                        val tx = currentTransaction.get() ?: return@unit
                                        val initState = initializationByLabel[feed.feed.label] ?: return@unit
                                        if (!initializationVerified.get() || !inspectors.tryAcquire()) return@unit
                                        try {
                                            val report = try {
                                                inspectAlignedDashBody(bytes, initState)
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } catch (_: RuntimeException) {
                                                return@unit
                                            }
                                            val durationUs = feed.index.getDurationUs(aligned[index].number, feed.periodDurationUs)
                                            val fragment = report.fragments.singleOrNull()
                                            val exactDuration = fragment?.timescale?.let { scale ->
                                                fragment.totalDurationTicks?.let { ticks ->
                                                    scale > 0 && ticks > 0 && durationUs > 0 &&
                                                        java.math.BigInteger.valueOf(ticks) * java.math.BigInteger.valueOf(1_000_000L) ==
                                                        java.math.BigInteger.valueOf(durationUs) * java.math.BigInteger.valueOf(scale)
                                                }
                                            } == true
                                            val exact = indexedOffer && exactDuration
                                            if (initializationByLabel[feed.feed.label] === initState) {
                                                transferred = tx.stageFirstUnit(
                                                    ProtectedHevcLiveComposition.AlignedMedia(feed.feed.label, bytes, report), exact)
                                                firstUnitPrepared[index] = transferred
                                            }
                                            if (transferred && exact) withContext(compositionDispatcher) {
                                                if (tx.commitExactFirstUnits()) onExactEarlyOutput?.invoke()
                                            }
                                        } finally {
                                            inspectors.release()
                                        }
                                    }
                                    task.invokeOnCompletion { if (!transferred) bytes.fill(0) }
                                    firstUnitPreparation = task
                                    task.start()
                                }
                            val beginNs = if (sourceReads != null) System.nanoTime() else 0L
                            val response = reader.read(request, MAX_MEDIA_FRAGMENT_BYTES, verifyEnd = true,
                                cacheMetadata = key != null, validateContainerFraming = true,
                                programmeSegmentGroup = archive, protectedPrefix = inspectBeforeEnd,
                                onFramedProtectedUnit = offerFirstUnit)
                            owned[index] = response.bytes
                            if (sourceReads != null) response.observedRequest?.let { requestId ->
                                sourceReads[index] = SourceRead(index, requestId, response.bytes.size, beginNs,
                                    System.nanoTime(), bodyHistory = response.observedBodyHistory)
                            }
                            firstUnitBeforeTail[index] = response.firstUnitBytesBeforeTail != null
                            if (response.bytes.size < 8)
                                throw PermanentCaptureException("${feed.feed.label}: media fragment is too small to contain a CMAF box")
                            if (key != null && response.uri == key.media &&
                                response.metadataFreshness == ArchiveResponseFreshness.Outcome.FRESH) {
                                handoffBodies[index] = RollingSourceHistory.Body(response.bytes, "",
                                    response.metadataExpiresAtMs)
                            }
                        }
                        if (retained == null) runInterruptible { freshRead() }
                        init?.await()
                        val sourceInit = requireNotNull(initializationByLabel[feed.feed.label])
                        if (retained != null) {
                            if (retained.initId == sourceInit.rollingId &&
                                android.os.SystemClock.elapsedRealtime() < retained.expiresAtMs &&
                                handoffNetwork == app.grandvisor.DefaultNetworkEpoch.snapshot()) {
                                handoffBodies[index] = retained
                                reusedSources[index] = true
                            } else {
                                retained.bytes.fill(0)
                                owned[index] = null
                                runInterruptible { freshRead() }
                            }
                        }
                        handoffBodies[index]?.takeIf { it.initId.isEmpty() }?.let { fetched ->
                            handoffBodies[index] = RollingSourceHistory.Body(fetched.bytes,
                                requireNotNull(sourceInit.rollingId), fetched.expiresAtMs)
                        }
                        if (early) {
                            firstUnitPreparation?.await()
                            if (firstUnitPrepared[index]) {
                                reports[index] = currentTransaction.get()?.matchFirstUnit(
                                    feed.feed.label, requireNotNull(owned[index]), sourceInit.report)
                                reusedEarlyInspection[index] = reports[index] != null
                            }
                            inspected?.let { (bytes, initState, inspection) ->
                                if (bytes === owned[index] && initState === sourceInit) {
                                    reports[index] = inspection.await()
                                    reusedEarlyInspection[index] = reports[index] != null
                                } else {
                                    inspection.cancel()
                                }
                            }
                            if (reports[index] == null) inspectors.withPermit {
                                runInterruptible {
                                    reports[index] = inspectAlignedDashBody(requireNotNull(owned[index]), sourceInit)
                                }
                            }
                            currentTransaction.get()?.let { verified -> withContext(compositionDispatcher) {
                                verified.prepare(ProtectedHevcLiveComposition.AlignedMedia(
                                    feed.feed.label, requireNotNull(owned[index]), requireNotNull(reports[index])))
                            } }
                        }
                    }
                }.awaitAll()
                currentTransaction.get()
            }
            val fetchMs = android.os.SystemClock.elapsedRealtime() - started
            val composedStarted = android.os.SystemClock.elapsedRealtime()
            val labels = withContext(compositionDispatcher) {
                val owner=kotlinx.coroutines.currentCoroutineContext()
                val alignedMedia=feeds.indices.map { index ->
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val feed = feeds[index]
                    val bytes = requireNotNull(owned[index])
                    val init = initializationByLabel[feed.feed.label]
                        ?: throw PermanentCaptureException(
                            "${feed.feed.label}: source initialization was not captured")
                    // Same immutable bytes and exact initialization, no
                    // skipped encryption, sample or cross-feed validation.
                    val report = reports[index] ?: CmafBoxInspector.inspect(bytes, init.report)
                    if (report.errors.isNotEmpty() || report.initializationSegmentPresent ||
                        report.fragments.none { fragment ->
                            fragment.trackId == init.report.tracks
                                .singleOrNull { it.handler == "vide" }?.trackId
                        }) throw PermanentCaptureException(
                            "${feed.feed.label}: invalid F1 HEVC fragment: " +
                            report.errors.joinToString("; ").take(180))
                    ProtectedHevcLiveComposition.AlignedMedia(feed.feed.label,bytes,report)
                }
                if (transaction != null) transaction.commit(alignedMedia)
                else ProtectedHevcLiveComposition.recordAlignedMediaGroup(group,alignedMedia){
                    owner[kotlinx.coroutines.Job]?.isActive!=false
                }
                coroutineContext.ensureActive()
                publishedReads = ProtectedHevcLiveComposition.latestOutputVersion(group)?.takeIf { it > priorReadVersion }?.let { version ->
                    sourceReads?.let { reads -> PublishedReads(group,version,reads.filterNotNull().map { read ->
                        val item = feeds[read.lane]
                        read.copy(manifest = item.manifestRead,
                            initialization = initializationByLabel[item.feed.label]?.initializationRead)
                    }) }
                }
                rollingSources?.publishVerified(sourceKeys.mapIndexedNotNull { index, key ->
                    handoffBodies[index]?.let { key to it }
                }, handoffNetwork)
                alignedMedia.map{it.label}
            }
            val composeMs = android.os.SystemClock.elapsedRealtime() - composedStarted
            trial?.rollingGroup(reports.count { it!=null })
            android.util.Log.i("GrandVisorSingleDecoder",
                "DASH_CMAF_CAPTURE feeds=${feeds.size} protection=CBCS " +
                "archive=$archive ioParallel=true initReadOverlap=${mediaReadStartedBeforeInitialization.get()} " +
                "compositionWorker=BELOW_UI_PRIORITY " +
                "fetchMs=$fetchMs composeMs=$composeMs retainedSources=${reusedSources.count { it }} " +
                "reusedEarlyInspection=${reusedEarlyInspection.count { it }} " +
                "originFirstFramedUnitBeforeTail=${firstUnitBeforeTail.count { it }} " +
                "firstUnitPrepared=${firstUnitPrepared.count { it }} " +
                "sourceBytes=${owned.sumOf { it?.size?.toLong() ?: 0L }}")
            return labels
        } finally {
            try { earlyGroup?.close() }
            finally {
                owned.forEach { it?.fill(0) }
                forecast.close()
            }
        }
    }

    private fun inspectAlignedDashBody(bytes: ByteArray, init: InitState): CmafBoxInspector.Report =
        CmafBoxInspector.inspect(bytes, init.report)

    /** Defensive copy of the selected DASH representation's Widevine initialization data. */
    fun widevinePssh(): ByteArray? = latestWidevinePssh?.copyOf()

    private fun rememberWidevinePssh(format: Format) {
        val drmInitData = format.drmInitData ?: return
        val schemeData = (0 until drmInitData.schemeDataCount)
            .asSequence()
            .map(drmInitData::get)
            .firstOrNull { it.uuid == C.WIDEVINE_UUID && it.data != null }
            ?: return
        synchronized(this) {
            if (latestWidevinePssh == null) {
                latestWidevinePssh = schemeData.data?.copyOf()
            }
        }
    }

    fun inheritRetainedInputs(previous: F1DashFeedCapture, manifests: Set<String>) {
        if (manifests.isEmpty() || !rollingAuthority.matches(previous.rollingAuthority)) return
        previous.rollingSources?.let { rollingSources?.inherit(it, manifests) }
    }

    override fun reset() {
        initializationByLabel.clear()
        synchronized(staticManifests){staticManifestRetired=true;staticManifests.clear()}
        actualProtocols.clear()
        advertised.clear()
        lastCapturedSegmentStartUs = null
        publishedReads = null
        finiteReplaySuccessorReady = false
        publishedLiveSuccessorOriginMs = null
        liveEdgeSuccessorTiming = null
        latestWidevinePssh?.fill(0)
        latestWidevinePssh = null
        compositionDispatcher.close()
    }

    private suspend fun loadFeed(feed: Feed, playbackPositionMs: Long? = null,
                                 responseExpiry: ((Long) -> Unit)? = null): LoadedFeed = runInterruptible(Dispatchers.IO) {
        val scope=if(app.grandvisor.PlanRProduction.reuse)
            app.grandvisor.PlanRMediaTransport.metadataCacheScope() else null
        val cached = if (responseExpiry == null) cachedManifest(feed.manifestUrl, scope) else null
        val fresh:StaticManifest?
        val manifest:DashManifest
        var manifestRead: PrerequisiteRead? = null
        if(cached!=null){
            fresh=cached
            manifest=cached.manifest
            actualProtocols[feed.label]=ManifestProtocol.DASH
        }else{
            val requested=Uri.parse(feed.manifestUrl)
            val beginNs = if (app.grandvisor.DiagnosticLogs.recording) System.nanoTime() else 0L
            val response = app.grandvisor.MediaRequestRole.withPrerequisite {
                reader.read(DataSpec(requested),MAX_MANIFEST_BYTES,verifyEnd=true,
                    cacheMetadata=scope!=null || responseExpiry!=null)
            }
            val received=android.os.SystemClock.elapsedRealtime()
            val bytes=response.bytes
            if(bytes.size<8){bytes.fill(0);throw PermanentCaptureException("${feed.label} manifest is too small")}
            val protocol=ManifestProtocol.fromBody(bytes)
            actualProtocols[feed.label]=protocol
            android.util.Log.i("GrandVisorPlaybackOffer","${feed.label}: actualManifest=$protocol")
            manifest=try {
                when(protocol){
                    ManifestProtocol.HLS -> throw PermanentCaptureException(
                        "${feed.label}: actual manifest is HLS; DASH source unavailable in this PLAY session")
                    ManifestProtocol.UNKNOWN -> throw PermanentCaptureException("${feed.label}: response is not a DASH manifest")
                    ManifestProtocol.DASH -> DashManifestParser().parse(response.uri,ByteArrayInputStream(bytes))
                }
            }finally{bytes.fill(0)}
            manifestRead = response.prerequisiteRead(beginNs)
            responseExpiry?.invoke(response.metadataExpiresAtMs)
            // Static, explicitly cacheable, exact authorized URI, unchanged
            // trial/account/network. No protected or live metadata is reused.
            fresh=if(scope!=null&&response.metadataTtlMs>0&&response.uri==requested&&!manifest.dynamic&&
                manifest.getPeriodCount() in 1..128 &&
                (0 until manifest.getPeriodCount()).all{period->
                    manifest.getPeriod(period).adaptationSets.all{set->set.representations.all{it.format.drmInitData==null}}
                } && app.grandvisor.PlanRMediaTransport.metadataCacheScope()==scope) {
                StaticManifest(manifest,scope,received+response.metadataTtlMs,bytes.size).also{
                    if(it.expires>android.os.SystemClock.elapsedRealtime())rememberManifest(feed.manifestUrl,it)
                }
            }else null
        }
        HevcArchiveTrace.emit("DASH_MANIFEST") {
            "feed=${feed.label.hashCode()} cached=${cached != null} ${HevcArchiveTrace.dash(manifest)}"
        }
        if (manifest.getPeriodCount() == 0) {
            throw PermanentCaptureException("${feed.label}: F1 DASH manifest contains no Period")
        }
        val periodIndex = if (playbackPositionMs == null) manifest.getPeriodCount() - 1 else {
            (0 until manifest.getPeriodCount()).lastOrNull { manifest.getPeriod(it).startMs <= playbackPositionMs }
                ?: throw PermanentCaptureException("${feed.label}: archive position precedes the DASH Period")
        }
        val period = manifest.getPeriod(periodIndex)
        fun declaredRepresentations()=period.adaptationSets
            .filter { it.type == C.TRACK_TYPE_VIDEO || it.representations.any(::isHevc) }
            .flatMap { it.representations }
            .filter(::isHevc)
            .filter { it.format.width > 0 && it.format.height > 0 &&
                it.index != null && it.baseUrls.isNotEmpty() && hasReadableInitialization(it) }
        val declared = fresh?.representations(periodIndex,::declaredRepresentations) ?: declaredRepresentations()
        val dimensions = declared.map { it.format.width to it.format.height }.distinct()
        if (advertised[feed.label] != dimensions) advertised[feed.label] = dimensions
        val candidates = declared.filter { it.format.height in maxOf(1, minimumVideoHeight)..maximumVideoHeight }
        if (candidates.isEmpty()) {
            throw PermanentCaptureException("${feed.label}: F1 DASH manifest has no supported HEVC video representation")
        }
        val preferred = candidates.maxWithOrNull(
            compareBy<Representation> { it.format.height }
                .thenBy { it.format.width }
                .thenBy { it.format.bitrate }
        ) ?: throw PermanentCaptureException("${feed.label}: no usable HEVC representation")
        val index = preferred.index
            ?: throw PermanentCaptureException("${feed.label}: HEVC representation uses an unsupported external index")
        val init = preferred.initializationUri
            ?: throw PermanentCaptureException("${feed.label}: HEVC representation has no initialization segment")
        val base = preferred.baseUrls.firstOrNull()?.url
            ?: throw PermanentCaptureException("${feed.label}: HEVC representation has no BaseURL")
        LoadedFeed(
            feed = feed,
            manifest = manifest,
            period = period,
            periodIndex = periodIndex,
            usable = declared,
            representation = preferred,
            index = index,
            baseUrl = base,
            initializationUri = init,
            periodDurationUs = manifest.getPeriodDurationUs(periodIndex),
            manifestRead = manifestRead,
        )
    }

    /**
     * Keep real user-selected resolutions for protected feeds. Merely selecting a rendition
     * is not permission to stitch ciphertext: the downstream composer independently
     * checks source HEVC tiles, KID, IV and every encrypted subsample range.
     */
    private fun independentRepresentation(group: String, loaded: LoadedFeed): Representation {
        val cap = loaded.feed.preferredHeight?.takeIf { it > 0 } ?: maximumVideoHeight
        return loaded.usable
            .filter { it.format.width > 0 && it.format.height in maxOf(1, minimumVideoHeight)..cap }
            .maxWithOrNull(representationOrder(group, loaded))
            ?: throw PermanentCaptureException("${loaded.feed.label}: no authorized HEVC rendition at or below ${cap}p")
    }

    // Apply the same size bounds as readBounded before a broken range can
    // displace a usable rung. Unknown lengths still require the bounded read.
    private fun hasReadableInitialization(representation: Representation): Boolean {
        val range = representation.initializationUri ?: return false
        return range.start >= 0L && (range.length == C.LENGTH_UNSET.toLong() ||
            range.length in 8L..MAX_INITIALIZATION_BYTES.toLong() && range.start <= Long.MAX_VALUE - (range.length - 1L))
    }

    private fun initializationKey(group: String, item: LoadedFeed, candidate: Representation = item.representation) =
        InitializationKey(group, item.feed.manifestUrl, item.periodIndex, item.period.startMs,
            candidate.format, candidate.baseUrls.first().url, requireNotNull(candidate.initializationUri))

    // A refreshed MPD may reorder equal offers. Prefer the exact installed
    // initialization only on a tie, always using the fresh segment index.
    private fun representationOrder(group: String?, item: LoadedFeed): Comparator<Representation> {
        val key = group?.let { initializationByLabel[item.feed.label]?.key }
        return compareBy<Representation> { it.format.height }
            .thenBy { it.format.width }.thenBy { it.format.bitrate }
            .thenBy { group != null && key != null && key == initializationKey(group, item, it) }
    }

    private fun selectRepresentation(loaded: LoadedFeed, representation: Representation): LoadedFeed {
        val label = loaded.feed.label
        return loaded.copy(
            representation = representation,
            index = representation.index
                ?: throw PermanentCaptureException("$label: DASH representation has no in-manifest segment index"),
            initializationUri = representation.initializationUri
                ?: throw PermanentCaptureException("$label: DASH representation has no initialization segment"),
            baseUrl = representation.baseUrls.firstOrNull()?.url
                ?: throw PermanentCaptureException("$label: DASH representation has no BaseURL"),
        )
    }

    /** Resolve the exact representations before aligning published segments.
     * Independent lanes still start init as their own manifests finish.
     * Install validated init results in order and wait for all before media validation. */
    private suspend fun <Result> withSelected(
        group: String, feeds: List<Feed>, positionMs: Long?, published: List<RollingFeedPreparation>,
        successor: SuccessorIndex? = null,
        prerequisiteLanes: Set<Int>,
        openedOffer: PublishedFeedRead?,
        capture: suspend (List<LoadedFeed>, suspend () -> Unit) -> Result,
    ): Result = coroutineScope {
        val caps = feeds.map { it.preferredHeight?.takeIf { height -> height > 0 } }
        if (caps.any { it != null && it > maximumVideoHeight })
            throw PermanentCaptureException("Requested manual quality exceeds the supported capture limit of ${maximumVideoHeight}p")
        val priority = prerequisiteLanes.ifEmpty { app.grandvisor.CameraDemand.rollingBatch(feeds.size) }
        val requests = Semaphore(4)
        val order = feeds.indices.sortedBy { it !in priority }
        val start = if (prerequisiteLanes.isNotEmpty()) kotlinx.coroutines.CoroutineStart.UNDISPATCHED
            else kotlinx.coroutines.CoroutineStart.DEFAULT
        suspend fun source(feed: Feed): LoadedFeed {
            val item = takePublished(feed, positionMs, published)
                ?: openedOffer?.invoke(feed, ManifestProtocol.DASH)?.use { takePublished(feed, positionMs, listOf(it)) }
                ?: requests.withPermit {
                    // Joining a prepared read uses the handoff's own permit.
                    // Reserve a capture permit only for a new manifest request.
                    if (start == kotlinx.coroutines.CoroutineStart.UNDISPATCHED) kotlinx.coroutines.yield()
                    loadFeed(feed, positionMs)
                }
            if (successor == null) return item
            val origin = successor.publicationOriginMs
            if (origin != null) {
                if (!sameLiveOrigin(item, origin)) throw PermanentCaptureException("DASH successor lost its live origin")
            } else if (finiteReplayWindow(item) == null) {
                throw PermanentCaptureException("DASH successor requires a finite archive")
            }
            val installed = initializationByLabel[feed.label]?.key
            val indexed = item.usable.filter { candidate ->
                candidate.index?.isExplicit == true && (installed == null || installed == initializationKey(group, item, candidate))
            }
            if (indexed.isEmpty()) throw PermanentCaptureException("DASH successor requires its explicit rendition index")
            return item.copy(usable = indexed)
        }
        val common = if (caps.distinct().size == 1) {
            val byLane = order.associateWith { index -> async(start = start) { source(feeds[index]) } }
            val loaded = feeds.indices.map { byLane.getValue(it).await() }
            val reservedProgramme = feeds.singleOrNull()?.let {
                ProtectedHevcLiveComposition.reservesProgrammeSlot(group, it.label)
            } == true
            val size = chooseCommonHevcSize(loaded, caps.first(), if (reservedProgramme) 2 else loaded.size)
                ?: throw PermanentCaptureException("Selected feeds expose no common HEVC rendition within the decoder atlas")
            loaded.map { selectRepresentation(it, it.representationFor(size.first, size.second, group)) }
        } else null
        // Independent representations have no cross-lane quality decision.
        // Hand the network permit back before queuing init so a slow init
        // cannot block discovery of the fifth manifest and delay alignment.
        val manifests = order.associateWith { i ->
            async(start = start) {
                common?.get(i) ?: source(feeds[i]).let { item ->
                    selectRepresentation(item, independentRepresentation(group, item))
                }
            }
        }
        val resolved = feeds.indices.map(manifests::getValue)
        val initialization = async {
            val reads = DashInitializationReads(feeds.size, requests)
            val ready = arrayOfNulls<InitState>(feeds.size)
            try {
                val selected = coroutineScope {
                    val tasks = order.associateWith { i -> async {
                        val item = resolved[i].await()
                        val label = item.feed.label
                        val key = initializationKey(group, item)
                        if (initializationByLabel[label]?.key != key) {
                            var initializationRead: PrerequisiteRead? = null
                            ready[i] = reads.load(i, read = {
                                app.grandvisor.MediaRequestRole.withPrerequisite {
                                    readBounded(item, item.initializationUri, MAX_INITIALIZATION_BYTES,
                                        if (positionMs == null) "initialization" else "archive initialization",
                                        onRead = { initializationRead = it })
                                }
                            }) { bytes ->
                                runInterruptible {
                                    val report = CmafBoxInspector.inspect(bytes)
                                    if (report.errors.isNotEmpty() || !report.initializationSegmentPresent)
                                        throw PermanentCaptureException("$label: invalid CMAF initialization: " +
                                            report.errors.joinToString("; ").take(180))
                                    HevcArchiveTrace.emit("DASH_INIT") {
                                        val format = item.representation.format
                                        "feed=${label.hashCode()} period=${item.periodIndex} height=${format.height} " +
                                            "fps=${format.frameRate} ${HevcArchiveTrace.initialization(report)}"
                                    }
                                    InitState(key, report, rollingSources?.let { RollingSourceHistory.initializationId(bytes) },
                                        initializationRead)
                                }
                            }
                        }
                        if (app.grandvisor.DiagnosticLogs.recording) {
                            val init = ready[i] ?: initializationByLabel[label]
                            val source = init?.report?.tracks?.singleOrNull { it.hevcConfiguration != null }
                                ?.hevcConfiguration?.sps?.singleOrNull()
                            android.util.Log.i("PitwallPlanT",
                                "A11_DASH lane=$i feeds=${feeds.size} height=${item.representation.format.height} initReused=${ready[i]==null} " +
                                    "requested=${item.feed.preferredHeight ?: 0} actual=${source?.displayWidth ?: 0}x${source?.displayHeight ?: 0}")
                        }
                        item
                    } }
                    feeds.indices.map { tasks.getValue(it) }.awaitAll()
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (common == null) android.util.Log.i("GrandVisorSingleDecoder", "PROTECTED_SOURCE_RENDITIONS " +
                    selected.joinToString(", ") { item ->
                        val format = item.representation.format
                        "${item.feed.label}=${format.width}x${format.height}"
                    } + " cbcsGate=REQUIRED decoderCount=ONE")
                selected.forEachIndexed { i, item ->
                    rememberWidevinePssh(item.representation.format)
                    ready[i]?.let { init ->
                        ProtectedHevcLiveComposition.recordCmafResponse(group, item.feed.label,
                            reads.bytes(i), init.report)
                        initializationByLabel[item.feed.label] = init
                    }
                }
            } finally {
                reads.close()
            }
        }
        capture(resolved.awaitAll()) { initialization.await() }
    }

    private fun chooseCommonHevcSize(
        feeds: List<LoadedFeed>, manualHeight: Int?, codedSlots: Int = feeds.size,
    ): Pair<Int, Int>? {
        val common = feeds.map { loaded ->
            loaded.usable
                .map { it.format.width to it.format.height }
                .filter { (width, height) -> width > 0 && height in maxOf(1, minimumVideoHeight)..maximumVideoHeight }
                .toSet()
        }.reduce { left, right -> left intersect right }
        if (manualHeight != null) {
            if (feeds.all { loaded -> loaded.usable.any { it.format.height == manualHeight } } &&
                common.none { it.second == manualHeight })
                throw PermanentCaptureException("Requested ${manualHeight}p feeds have incompatible advertised geometries or capture bounds")
            return HevcArchiveRenditionPlan.chooseManual(common, manualHeight, minimumVideoHeight, codedSlots, 4096)
        }
        // Existing hard capture bounds and compatibility remain authoritative.
        // A soft Auto preference only applies to the common route.
        val preferred = autoPreferredHeight?.coerceIn(1, maximumVideoHeight)
        val costs = if (autoBandwidthBps != null) HevcArchiveRenditionPlan.aggregateBitrates(feeds.map { loaded ->
            loaded.usable
                .map { Triple(it.format.width, it.format.height, it.format.bitrate) }
        }) else emptyMap()
        return if (codedSlots != feeds.size || maximumVideoHeight <= 1080 || minimumVideoHeight > 0 || preferred != null || autoBandwidthBps != null)
            HevcArchiveRenditionPlan.choose(common, preferred ?: maximumVideoHeight, minimumVideoHeight, codedSlots, 4096,
                costs, autoBandwidthBps)
        else common.maxWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
    }

    private fun LoadedFeed.representationFor(width: Int, height: Int, group: String? = null): Representation {
        return usable
            .filter { it.format.width == width && it.format.height == height }
            .maxWithOrNull(representationOrder(group, this))
            ?: throw PermanentCaptureException("${feed.label}: common HEVC rendition disappeared during selection")
    }

    private fun isHevc(representation: Representation): Boolean {
        val format = representation.format
        return format.sampleMimeType == MimeTypes.VIDEO_H265 ||
            format.codecs?.startsWith("hev1", ignoreCase = true) == true ||
            format.codecs?.startsWith("hvc1", ignoreCase = true) == true
    }

    /** Probe only authorized indexes. Never read a sample or create another CDM. */
    internal suspend fun preparePublishedFeed(feed: Feed, replay:Boolean=false): RollingFeedPreparation? {
        val started = android.os.SystemClock.elapsedRealtime()
        val network = rollingAuthority.network()
        var expiry = 0L
        val loaded = loadFeed(feed, responseExpiry = { expiry = it })
        val manual = feed.preferredHeight?.takeIf { it > 0 }
        if (manual != null && manual > maximumVideoHeight) return null
        val size = chooseCommonHevcSize(listOf(loaded), manual) ?: return null
        val selected = loaded.representationFor(size.first, size.second)
        val window = (if (replay) finiteReplayWindow(loaded)
            else PublishedMediaWindow.dash(loaded.manifest, loaded.periodIndex,
                selected.index ?: return null, System.currentTimeMillis())) ?: return null
        val prepared = loaded.takeIf { expiry > android.os.SystemClock.elapsedRealtime() &&
            network.known && network == rollingAuthority.network() }
        return PublishedInput(window, if (replay) 0L else loaded.manifest.availabilityStartTimeMs,
            RollingFeedHandoff(feed, rollingAuthority, network, started, expiry, window, prepared))
    }

    private fun takePublished(feed: Feed, positionMs: Long?, published: List<RollingFeedPreparation>): LoadedFeed? {
        if (published.isEmpty()) return null
        val network = rollingAuthority.network()
        val now = android.os.SystemClock.elapsedRealtime()
        for (candidate in published.filterIsInstance<PublishedInput>()) {
            val utc = positionMs?.let { Math.addExact(candidate.availabilityStartMs, it) }
            val loaded = candidate.handoff.take(feed, rollingAuthority, network, now, utc) ?: continue
            if (positionMs != null && positionMs < loaded.period.startMs) continue
            actualProtocols[feed.label] = ManifestProtocol.DASH
            advertised[feed.label] = loaded.usable.map { it.format.width to it.format.height }.distinct()
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                "A6_LIVE_PREPARATION protocol=DASH result=ADOPTED")
            return loaded.copy(feed = feed, prepared = true, manifestRead = null)
        }
        return null
    }

    /** Dynamic media may open early only after the exact segment is fully published. */
    private fun isPublishedAlignment(feeds: List<LoadedFeed>, aligned: List<SegmentCandidate>): Boolean {
        val now = System.currentTimeMillis()
        return feeds.indices.all { i ->
            val feed = feeds[i]
            val window = PublishedMediaWindow.dash(feed.manifest, feed.periodIndex, feed.index, now) ?: return@all false
            isPublished(feed, aligned[i], window)
        }
    }

    private fun publishedCandidates(feed: LoadedFeed, candidates: List<SegmentCandidate>,
                                    requirePublished: Boolean = false): List<SegmentCandidate> {
        val window = PublishedMediaWindow.dash(feed.manifest, feed.periodIndex, feed.index, System.currentTimeMillis())
            ?: return if (requirePublished) emptyList() else candidates
        return candidates.filter { isPublished(feed, it, window) }
    }

    private fun sameLiveOrigin(feed: LoadedFeed, originMs: Long): Boolean =
        originMs > 0L && feed.manifest.dynamic && feed.manifest.availabilityStartTimeMs == originMs &&
            feed.manifest.periodCount == 1 && feed.period.startMs == 0L

    private fun exactLiveEdgeTiming(feeds: List<LoadedFeed>, aligned: List<SegmentCandidate>): CmafWindowTiming? {
        val first = feeds.first()
        val startUs = aligned.first().absoluteStartUs
        val durationUs = first.index.getDurationUs(aligned.first().number, first.periodDurationUs)
        val origin = first.manifest.availabilityStartTimeMs
        if (durationUs <= 0L || !feeds.indices.all { i ->
                val feed = feeds[i]
                val segment = aligned[i]
                feed.index.isExplicit && sameLiveOrigin(feed, origin) && segment.absoluteStartUs == startUs &&
                    feed.index.getDurationUs(segment.number, feed.periodDurationUs) == durationUs
            }) return null
        return CmafWindowTiming(startUs, Math.addExact(startUs, durationUs))
    }

    private fun finiteReplayWindow(feed: LoadedFeed): PublishedMediaWindow? {
        if (feed.manifest.dynamic || feed.manifest.periodCount != 1 || feed.period.startMs != 0L ||
            feed.manifest.durationMs <= 0L || feed.periodDurationUs <= 0L) return null
        return PublishedMediaWindow(0L, feed.manifest.durationMs)
    }

    /** Validate the exact selected rendition against its finite index, including adopted manifests. */
    private fun isFiniteReplayAlignment(feeds: List<LoadedFeed>, aligned: List<SegmentCandidate>): Boolean =
        feeds.indices.all { i ->
            val feed = feeds[i]
            val segment = aligned[i]
            finiteReplayWindow(feed) ?: return@all false
            val count = feed.index.getSegmentCount(feed.periodDurationUs)
            val first = feed.index.firstSegmentNum
            if (count <= 0L || segment.number < first || segment.number - first >= count) return@all false
            val startUs = feed.index.getTimeUs(segment.number)
            val durationUs = feed.index.getDurationUs(segment.number, feed.periodDurationUs)
            startUs == segment.absoluteStartUs && startUs in 0 until feed.periodDurationUs &&
                durationUs in 1..(feed.periodDurationUs - startUs)
        }

    private fun isPublished(feed: LoadedFeed, selected: SegmentCandidate, window: PublishedMediaWindow): Boolean {
        val start = Math.addExact(feed.manifest.availabilityStartTimeMs, selected.absoluteStartUs / 1000L)
        val length = feed.index.getDurationUs(selected.number, feed.periodDurationUs)
        return length > 0L && start >= window.firstMs &&
            Math.addExact(start, Math.addExact(length, 999L) / 1000L) <= window.endMs
    }

    private fun recentSegments(feed: LoadedFeed): List<SegmentCandidate> {
        val index = feed.index
        val periodDurationUs = feed.periodDurationUs
        var first = index.firstSegmentNum
        var count = index.getSegmentCount(periodDurationUs)
        if (count == DashSegmentIndex.INDEX_UNBOUNDED.toLong() || count <= 0L) {
            val nowUnixTimeUs = System.currentTimeMillis() * 1_000L
            first = index.getFirstAvailableSegmentNum(periodDurationUs, nowUnixTimeUs)
            count = index.getAvailableSegmentCount(periodDurationUs, nowUnixTimeUs)
        }
        if (count <= 0L) return emptyList()
        val last = Math.addExact(first, count - 1L)
        val begin = maxOf(first, last - RECENT_SEGMENT_WINDOW + 1L)
        return (begin..last).map { number ->
            SegmentCandidate(
                number = number,
                absoluteStartUs = Math.addExact(
                    feed.period.startMs * 1_000L,
                    index.getTimeUs(number)
                )
            )
        }
    }

    private fun findNewestAligned(
        candidates: List<List<SegmentCandidate>>, afterUs: Long? = null, allowSingle: Boolean = false,
    ): List<SegmentCandidate>? {
        if (candidates.size < (if (allowSingle) 1 else 2) || candidates.any { it.isEmpty() }) return null
        val master = if (afterUs == null) candidates.first().asReversed() else candidates.first().filter { it.absoluteStartUs > afterUs }
        for (candidate in master) {
            val match = candidates.drop(1).map { window ->
                window.minByOrNull { abs(it.absoluteStartUs - candidate.absoluteStartUs) }
            }
            if (match.all { it != null && abs(it.absoluteStartUs - candidate.absoluteStartUs) <= segmentTimeToleranceUs }) {
                return listOf(candidate) + match.filterNotNull()
            }
        }
        return null
    }

    private fun readBounded(
        feed: LoadedFeed,
        range: androidx.media3.exoplayer.dash.manifest.RangedUri,
        maximumBytes: Int,
        kind: String,
        mediaFraming:Boolean=false,
        programmeSegmentGroup: Boolean = false,
        protectedPrefix:((ByteArray,Int)->Unit)?=null,
        onRead: ((PrerequisiteRead?) -> Unit)? = null,
    ): ByteArray {
        val dataSpec = DashUtil.buildDataSpec(
            feed.representation,
            feed.baseUrl,
            range,
            0,
            emptyMap(),
        )
        return readDataSpec(dataSpec, maximumBytes, "${feed.feed.label} $kind", mediaFraming,
            programmeSegmentGroup=programmeSegmentGroup,protectedPrefix=protectedPrefix,onRead=onRead)
    }

    private fun readDataSpec(
        dataSpec: DataSpec, maximumBytes: Int, context: String, mediaFraming:Boolean=false,
        programmeSegmentGroup: Boolean = false,
        protectedPrefix:((ByteArray,Int)->Unit)?=null,
        onOpened: (Uri) -> Unit = {},
        onRead: ((PrerequisiteRead?) -> Unit)? = null,
    ): ByteArray {
        val beginNs = if (onRead != null && app.grandvisor.DiagnosticLogs.recording) System.nanoTime() else 0L
        val response = if(mediaFraming) reader.read(dataSpec,maximumBytes,verifyEnd=true,validateContainerFraming=true,
            programmeSegmentGroup=programmeSegmentGroup,protectedPrefix=protectedPrefix)
            else reader.read(dataSpec, maximumBytes, verifyEnd = true)
        if (response.bytes.size < 8) {
            response.bytes.fill(0)
            throw PermanentCaptureException("$context is too small to contain a CMAF box")
        }
        onOpened(response.uri)
        onRead?.invoke(response.prerequisiteRead(beginNs))
        return response.bytes
    }

    private companion object {
        const val RECENT_SEGMENT_WINDOW = 6L
        const val ARCHIVE_LOOKAHEAD_SEGMENTS = 3L
        const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
        const val MAX_INITIALIZATION_BYTES = 2 * 1024 * 1024
        const val MAX_MEDIA_FRAGMENT_BYTES = 8 * 1024 * 1024
    }
}
