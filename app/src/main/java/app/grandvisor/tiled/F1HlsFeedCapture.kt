package app.grandvisor.tiled

import android.net.Uri
import app.grandvisor.A4SwitchTiming
import app.grandvisor.PickerReadCancellation
import app.grandvisor.ManifestProtocol
import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import java.util.concurrent.Executors
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayInputStream
import kotlin.coroutines.coroutineContext

/** A response can expire during inspection, a cache copy or an ownership check.
 * Storage is optional. A still-current subscriber may accept a fresh, validated
 * response even when no space was available in the replay cache. */
internal inline fun publishEarlyCameraBeforeExpiry(
    expiresAtMs: Long, nowMs: () -> Long, current: () -> Boolean,
    store: (remainingMs: Long) -> Boolean, publish: () -> Unit,
): Boolean? {
    val now = nowMs()
    if (expiresAtMs <= now) return null
    val stored = store(expiresAtMs - now)
    if (current() && expiresAtMs > nowMs()) publish()
    return stored
}

/** Keep archive probing bounded on lower-memory TVs while retaining useful I/O concurrency. */
internal suspend fun <T, R> mapArchiveFeedsBounded(
    items: List<T>,
    concurrency: Int = 4,
    priority: Set<Int> = emptySet(),
    refreshLimit: (suspend () -> Int)? = null,
    block: suspend (T) -> R,
): List<R> = coroutineScope {
    if (refreshLimit == null && concurrency <= 1 && priority.isEmpty()) {
        // A fixed single lane needs no waiting coroutines or semaphore.
        return@coroutineScope items.map { item ->
            coroutineContext.ensureActive()
            block(item)
        }
    }
    // Poll only when another lane can help. A stalled socket cannot own
    // admission for the rest of the graph. Never cancel an admitted read on
    // a limit reduction. The parent still owns and joins all producers.
    if (refreshLimit != null && items.size > 1) {
        val order = items.indices.sortedBy { it !in priority }
        val active = mutableMapOf<Int,kotlinx.coroutines.Deferred<R>>()
        val done = mutableMapOf<Int,R>()
        var cursor = 0
        var lanes = concurrency.coerceIn(1,4)
        while (done.size < items.size) {
            coroutineContext.ensureActive()
            while (cursor < order.size && active.size < lanes) {
                val index = order[cursor++]
                active[index] = async { block(items[index]) }
            }
            suspend fun completed() = kotlinx.coroutines.selects.select<Int> {
                for ((i, job) in active) job.onAwait { i }
            }
            val index = if (cursor < order.size && active.size < 4)
                kotlinx.coroutines.withTimeoutOrNull(100L) { completed() } else completed()
            if (index != null) done[index] = active.remove(index)!!.await()
            if (cursor < order.size) lanes = refreshLimit().coerceIn(1,4)
        }
        return@coroutineScope items.indices.map { done.getValue(it) }
    }
    if (priority.isNotEmpty()) {
        // Assign work when a worker actually starts. Launch order alone is
        // insufficient on Dispatchers.IO. Restore source order for the atlas.
        val order = items.indices.sortedBy { it !in priority }
        val cursor = java.util.concurrent.atomic.AtomicInteger()
        return@coroutineScope List(minOf(items.size,concurrency.coerceAtLeast(1))) {
            async {
                val outputs = mutableListOf<Pair<Int,R>>()
                while (true) {
                    val index=order.getOrNull(cursor.getAndIncrement()) ?: break
                    coroutineContext.ensureActive()
                    outputs += index to block(items[index])
                }
                outputs
            }
        }.awaitAll().flatten().sortedBy { it.first }.map { it.second }
    }
    val permits = Semaphore(concurrency.coerceAtLeast(1))
    items.map { item -> async { permits.withPermit { block(item) } } }.awaitAll()
}

/** Kotlin applies the live programme reserve to the measured foreground cap.
 * A fixed-capacity diagnostic can observe this limit but never freeze it. */
internal class ArchiveMetadataWorkers(
    private val capacity: Int,
    private val feeds: Int,
    editing: Boolean,
    canRefresh: Boolean,
    initialReserveMs: Long,
    private val shadow: ArchiveMetadataSchedulerShadow?,
) {
    val adaptive = editing && canRefresh
    val dynamic = editing && initialReserveMs >= 0
    var observation = ArchiveMetadataSchedulerShadow.Observation.OFF
        private set

    fun limit(reserveMs: Long, competing: Int): Int {
        val workers = ArchiveCameraChange.prerequisiteWorkers(capacity, reserveMs, competing, feeds, adaptive)
        if (shadow != null) observation = shadow.setWorkerLimit(workers)
        return workers
    }
}

/** Confined to the rolling owner's quality lock. A network change can
 * invalidate the read before any usable response. Refund once per lane,
 * preserving the cooldown even under repeated handovers. */
internal class RollingRungBudget {
    private var attempts = 0
    private var refunded = false
    private var nextMs = 0L

    fun reserve(nowMs: Long): Boolean {
        if (attempts >= 2 || nowMs < nextMs) return false
        attempts++
        nextMs = nowMs + 30_000L
        return true
    }

    fun finish(staleNetwork: Boolean, failure: Exception? = null) {
        val staleInterrupt = staleNetwork && failure is java.io.InterruptedIOException && failure.cause == null
        if (failure != null && !staleInterrupt && !CaptureFailure.from(failure).retryable) {
            attempts = 2
        } else if (staleNetwork && !refunded && attempts > 0) {
            attempts--
            refunded = true
        }
    }
}

/** Reads the HLS/CMAF actually supplied by player_tm, without another PLAY or media player. */
internal class F1HlsFeedCapture(factory: DataSource.Factory, private val maximumHeight: Int = 2160,
                                private val maximumOutputWidth: Int = 4096, private val minimumCaptureHeight: Int = 0, fullPictures: Boolean = minimumCaptureHeight > 0,
                                private val nativeContext: android.content.Context? = null,
                                nativeRequested: () -> Boolean = { false },
                                private val autoPreferredHeight: Int? = null,
                                private val autoBandwidthBps: Long? = null,
                                private val finiteReuse: FiniteArchiveMetadataReuse.Scope? = null,
                                private val speculativeMetadata: Boolean = false,
                                private val metadataScope: () -> Any? = app.grandvisor.PlanRMediaTransport::metadataCacheScope,
                                private val actionTrace: app.grandvisor.SelectionPresentationTrace? = null,
                                private val tvReplaySpeed: Float? = null,
                                private val programmeStoreFactory: (() -> PreparedArchivePlaylistStore)? = null,
                                private val prepareProtectedPrefixes: () -> Boolean = { false },
                                private val rollingAuthority: RollingFeedAuthority? = null,
                                private val rollingSources: RollingSourceHistory? = null,
                                private val shareSelectedPrerequisites: (() -> Boolean)? = null) {
    private data class Offer(val feed: F1DashFeedCapture.Feed, val uri: Uri, val format: Format?, val master: HlsMultivariantPlaylist?, val audioGroupId: String? = null, val subtitleGroupId: String? = null)
    private data class PreparedOffers(
        val offers: List<Offer>, val selected: Offer, val playlist: HlsMediaPlaylist, val expiryMs: Long,
        val dimensions: List<Pair<Int, Int>>, val captureLimit: Int,
        val window: PublishedMediaWindow,
        val transientSibling: String?,
        val epoch: app.grandvisor.DefaultNetworkEpochReducer.Snapshot,
    )
    private class PublishedInput(
        override val window: PublishedMediaWindow, val handoff: RollingFeedHandoff<PreparedOffers>?,
    ) : RollingFeedPreparation {
        override fun reusable(nowMs:Long) = handoff?.reusable(nowMs)==true
        override fun close() { handoff?.clear() }
    }
    private class Init(val uri: Uri, val offset: Long, val length: Long, val bytes: ByteArray, val report: CmafBoxInspector.Report,
                       val reuseExpiresMs:Long=0L,val reuseNetworkScope:Any?=null, val exactResponse:Boolean=true){
        val rollingId by lazy { RollingSourceHistory.initializationId(bytes) }
        // Local to this exact init object; never persisted across authorization
        // or an EXT-X-MAP replacement. A new media fragment must re-prove it.
        var verifiedInband:CmafBoxInspector.Report?=null
        var publishedForEdit = false
        var cacheHit = false
        var observedRead: F1DashFeedCapture.PrerequisiteRead? = null
    }
    private fun exactRecoveredConfiguration(a:CmafBoxInspector.Report,b:CmafBoxInspector.Report):Boolean{
        val left=a.tracks.singleOrNull{it.handler=="vide"}?:return false
        val right=b.tracks.singleOrNull{it.handler=="vide"}?:return false
        if(left.trackId!=right.trackId||left.trackEncryption!=right.trackEncryption||
            left.protectionScheme!=right.protectionScheme)return false
        val x=left.hevcConfiguration?:return false
        val y=right.hevcConfiguration?:return false
        if(x.nalLengthSize!=y.nalLengthSize||x.parameterSetFingerprints!=y.parameterSetFingerprints||
            x.parameterSetErrors.isNotEmpty()||y.parameterSetErrors.isNotEmpty())return false
        val xs=x.rawVpsNals+x.rawSpsNals+x.rawPpsNals
        val ys=y.rawVpsNals+y.rawSpsNals+y.rawPpsNals
        return xs.size==3&&ys.size==3&&xs.indices.all{xs[it].contentEquals(ys[it])}
    }
    private data class PendingPlaylist(val playlist:HlsPlaylist,val expires:Long,val raw:ByteArray,val rawScope:Any?,
                                       val snapshot:Boolean=false,val sourceSize:Int=raw.size)
    private val pendingFiniteMetadata=LinkedHashMap<FiniteArchiveMetadataReuse.PlaylistKey,PendingPlaylist>()
    private var editingReplay = false
    @Volatile private var preparedProgrammePlaylists: PreparedArchivePlaylistStore? = null
    private fun publishFiniteMetadata(warmup: Boolean = false, selection: List<Offer> = emptyList()): Boolean {
        val reuse=finiteReuse?:return false
        var stored = false
        synchronized(pendingFiniteMetadata){
            val entries = if (selection.size >= 4 && reuse.snapshotsEnabled() && pendingFiniteMetadata.isNotEmpty()) {
                reuse.prioritizeMasters(selection.mapTo(mutableSetOf()) { it.feed.manifestUrl }, metadataScope())
                // Newly fetched roots also outlive their least recently used children.
                pendingFiniteMetadata.entries.sortedBy { it.value.playlist is HlsMultivariantPlaylist }
            } else pendingFiniteMetadata.entries
            entries.forEach { (key,pending) ->
                try {
                    if (key.verifiedBody != null) {
                        // This never populates the programme HTTP store or a picker warm receipt.
                        if (pending.rawScope != null && pending.rawScope == metadataScope())
                            reuse.rememberParse(key,pending.playlist,pending.raw,pending.rawScope)
                    } else if (pending.snapshot) {
                        // Keep only the parsed replay graph. Never serve raw HTTP
                        // responses to programme loaders without explicit freshness.
                        if (pending.rawScope != null && pending.rawScope == metadataScope() &&
                            reuse.rememberPlaylistUntil(key,pending.playlist,pending.expires,warmup,null,pending.rawScope))
                            stored=true
                    } else if (reuse.rememberPlaylistUntil(key,pending.playlist,pending.expires,warmup,pending.raw,pending.rawScope)) stored = true
                } finally { pending.raw.fill(0) }
            }
            pendingFiniteMetadata.clear()
        }
        initializations.values.forEach{init->
            if(!init.publishedForEdit && init.reuseExpiresMs > 0L && (!reuse.snapshotsEnabled() && !reuse.pickerSnapshotsEnabled() || init.reuseNetworkScope != null && init.reuseNetworkScope == metadataScope()) &&
                init.report.tracks.isNotEmpty() && init.report.tracks.none{it.encrypted} &&
                reuse.rememberInitUntil(FiniteArchiveMetadataReuse.InitKey(init.uri.toString(),init.offset,init.length),
                    init.bytes,init.reuseExpiresMs,warmup,init.reuseNetworkScope)) stored = true
        }
        return stored
    }
    private val rangeFactory = factory
    private val reader = CmafHttpReader(factory, traceArchive = true)
    private val metadataSchedulerShadow=if(ArchiveSchedulerShadow.enabled)ArchiveMetadataSchedulerShadow() else null
    private inline fun <T> observeMetadataRead(kind:Int,key:Any,scope:Any?,cap:Int,read:()->T):T {
        val shadow=metadataSchedulerShadow
        val ticket=shadow?.begin(kind,key,scope,speculativeMetadata,cap.toLong())?:0L
        return try{read()}finally{shadow?.end(kind,key,ticket)}
    }
    private class Ladder(val request: F1DashFeedCapture.Feed, val variants: List<Offer>,
                         val remainingMaster: String? = null,
                         // Never synchronously reopen a transient optional failure
                         // from the foreground rolling manifest loop.
                         val transientSibling: String? = null,
                         val handoffExpiryMs: Long = Long.MAX_VALUE,
                         val handoffEpoch: app.grandvisor.DefaultNetworkEpochReducer.Snapshot? = null)
    private fun Ladder.current() = handoffEpoch == null ||
        (handoffEpoch == rollingAuthority?.network() && android.os.SystemClock.elapsedRealtime() < handoffExpiryMs)
    private class StalePreparedLadder : java.io.IOException("Prepared master expired during selection")
    private val offers = java.util.concurrent.ConcurrentHashMap<String, Ladder>()
    private val advertised = java.util.concurrent.ConcurrentHashMap<String, List<Pair<Int, Int>>>()
    // Idle discoveries describe an offer only on the originating network.
    // Keep them out of both foreground selection and prepared handoffs.
    private class Discovery(val ladder: Ladder, val epoch: app.grandvisor.DefaultNetworkEpochReducer.Snapshot,
                            val dimensions: List<Pair<Int, Int>>)
    private val discoveries = mutableMapOf<String, Discovery>()
    private var offerRevision = 0L

    private fun pruneDiscoveries() {
        if (discoveries.isEmpty()) return
        val epoch = rollingAuthority?.network()
        if (discoveries.entries.removeAll { (label, discovery) ->
                discovery.epoch != epoch || offers[label] !== discovery.ladder || !discovery.ladder.current()
            }) offerRevision++
    }

    val offeredSourceDimensions: Map<String, List<Pair<Int, Int>>> get() = synchronized(qualityLock) {
        pruneDiscoveries()
        advertised.mapValues { (label, sizes) ->
            discoveries[label]?.let { (sizes + it.dimensions).distinct() } ?: sizes
        }
    }

    // Publish withdrawals as well as additions even without a new video window.
    internal val recoveredOfferRevision get() = synchronized(qualityLock) {
        pruneDiscoveries()
        offerRevision
    }
    private val qualityLock = Any()
    private var qualityOwner: Pair<String,List<F1DashFeedCapture.Feed>>? = null
    private var qualityJob: kotlinx.coroutines.Job? = null
    private val qualityAttempts = mutableMapOf<String, RollingRungBudget>()
    private var qualityClosed = false
    private var qualityCommitted = false
    private var isolatedGroup: String? = null

    // Protection is established only after inspecting the real inputs. Seed
    // both fresh writers while the first capture is excluded by qualityLock.
    internal fun seedIsolatedSuccessor(group: String, nextSequence: Long): Boolean = synchronized(qualityLock) {
        if (qualityClosed || qualityOwner != null || isolatedGroup != null ||
            !ProtectedHevcLiveComposition.seedIsolatedSuccessor(group, nextSequence)) return@synchronized false
        check(clearComposition.seedIsolatedSuccessor(nextSequence))
        isolatedGroup = group
        true
    }

    private fun bindQualityOwner(group: String, feeds: List<F1DashFeedCapture.Feed>) = synchronized(qualityLock) {
        check(isolatedGroup == null || isolatedGroup == group) { "Isolated HLS owner changed" }
        val current = qualityOwner
        if (qualityClosed || current != null && current.first == group && current.second == feeds)
            return@synchronized
        qualityJob?.cancel()
        if (discoveries.isNotEmpty()) {
            discoveries.clear()
            offerRevision++
        }
        qualityAttempts.clear()
        qualityCommitted = false
        qualityOwner = group to feeds.map { it.copy(alternativeManifestUrls = it.alternativeManifestUrls.toList()) }
    }

    /** Only an idle poll after successful composition may look for a missing
     * requested height. Keep the current graph pinned. An advertised height
     * enables an explicit retry through normal init, protection and clock
     * checks. It never authorizes a passive geometry change or source restart.
     * One speculative master at a time, two attempts plus one network handover refund. */
    private fun revalidateMissingHeight(group: String, feeds: List<F1DashFeedCapture.Feed>, selected: List<Offer>) {
        val authority = rollingAuthority ?: return
        if (previousStartUs == null || clearOutput == null || latestOutputVersion(group) == null) return
        val epoch = authority.network().takeIf { it.known } ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(qualityLock) {
            val owner = qualityOwner ?: return
            if (!qualityCommitted || group != owner.first || feeds != owner.second || qualityJob?.isCompleted == false) return
            pruneDiscoveries()
            for ((index, request) in owner.second.withIndex()) {
                if (request.label in discoveries) continue
                val target = request.preferredHeight?.takeIf { it in 1..maximumHeight } ?: continue
                val active = selected[index]
                if ((active.format?.height ?: continue) !in 1 until target) continue
                val ladder = offers[request.label] ?: continue
                if (!ladder.current() || ladder.request != request || ladder.variants.none { it === active } ||
                    advertised[request.label].orEmpty().any { it.second == target }) continue
                val sibling = ladder.transientSibling
                val master = if (sibling != null) {
                    if (clearOutput != true || sibling !in request.alternativeManifestUrls ||
                        active.feed.manifestUrl !in request.alternativeManifestUrls) continue
                    sibling
                } else {
                    if (active.feed.manifestUrl != request.manifestUrl) continue
                    request.manifestUrl
                }
                val uri = Uri.parse(master)
                if (uri.scheme != "https" || uri.host.isNullOrEmpty()) continue
                val budget = qualityAttempts.getOrPut(request.label) { RollingRungBudget() }
                if (!budget.reserve(now)) continue
                // An owned job rather than a child of captureAtPosition. Waiting
                // for a speculative network read would block the programme poll.
                qualityJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    val job = coroutineContext[kotlinx.coroutines.Job] ?: return@launch
                    val dimensions: List<Pair<Int, Int>> = try {
                        runInterruptible {
                            fun stale() = !job.isActive || authority.network() != epoch ||
                                offers[request.label] !== ladder || !ladder.current() || ladder.request != request
                            if (stale()) return@runInterruptible emptyList()
                            val response = reader.read(uri, 512 * 1024, speculative = true,
                                recoveryPriority = app.grandvisor.OriginRecoveryPriority.PREPARATION,
                                playbackReadCancelled = { stale() })
                            try {
                                if (response.uri != uri) return@runInterruptible emptyList()
                                val parsed = HlsPlaylistParser().parse(uri, ByteArrayInputStream(response.bytes))
                                    as? HlsMultivariantPlaylist ?: return@runInterruptible emptyList()
                                if (sibling != null && (parsed.sessionKeyDrmInitData.isNotEmpty() ||
                                        parsed.tags.any { it.startsWith("#EXT-X-SESSION-KEY:") }))
                                    return@runInterruptible emptyList()
                                parsed.variants.filter {
                                    it.format.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 &&
                                        it.format.width > 0 && it.format.height == target && declaredHevc(it.format)
                                }.map { it.format.width to it.format.height }
                            } finally { response.bytes.fill(0) }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        synchronized(qualityLock) {
                            if (qualityOwner === owner) budget.finish(authority.network() != epoch, failure)
                        }
                        return@launch
                    }
                    synchronized(qualityLock) {
                        if (!job.isActive || qualityOwner !== owner) return@launch
                        val stale = authority.network() != epoch
                        budget.finish(stale)
                        if (!stale && offers[request.label] === ladder && ladder.current() &&
                            ladder.request == request && dimensions.isNotEmpty()) {
                            discoveries[request.label] = Discovery(ladder, epoch, dimensions.distinct())
                            offerRevision++
                        }
                    }
                }
                return
            }
        }
    }

    private val vodPlaylists = java.util.concurrent.ConcurrentHashMap<FiniteArchiveMetadataReuse.PlaylistKey, HlsMediaPlaylist>()
    private val initializations = java.util.concurrent.ConcurrentHashMap<String, Init>()
    private val actual = java.util.concurrent.ConcurrentHashMap<String, ManifestProtocol>()
    // Emit source-quality changes immediately, but not the identical rendition
    // snapshot on every 200-300ms rolling capture poll.
    private val renditionDiagnostics = BoundedChangeLog()
    // S-37A: bounded passive observation of the exact selected authorized media playlist.
    private val capabilityLogAt = LinkedHashMap<Pair<String, Int>, Long>()
    private val clearComposition = ClearCmafArchiveComposition(fullPictures = fullPictures,
        nativeContext = nativeContext?.applicationContext, nativeRequested = nativeRequested)
    fun hasClearLayoutSource() = clearComposition.hasLayoutSource()
    fun canPrebuildClearSuccessorLayout() = clearComposition.canPrebuildSuccessorLayout()
    fun prebuildClearSuccessorLayout() = clearComposition.prebuildSuccessorLayout()
    fun clearSuccessorLayout() = clearComposition.successorLayout()
    fun offerClearSuccessorLayout(layout: ClearCmafArchiveComposition.SuccessorLayout) =
        clearComposition.offerSuccessorLayout(layout)

    private val compositionDispatcher: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor { task ->
        Thread({
            // Active rolling composition is playback-critical: prefer it over
            // speculative warmup, but below UI and the display-priority GL thread.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + 2)
            task.run()
        }, "PitwallCmafComposition").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private var previousStartUs: Long? = null
    private val discontinuityGate = HlsDiscontinuityBoundaryGate()
    private val growingClock = GrowingHlsClock()
    private val growingClockDiagnostics = BoundedChangeLog()
    private var mediaToArchiveOffsetUs: Long? = null
    private var pssh: ByteArray? = null
    var clearOutput: Boolean? = null
        private set

    data class PickerMediaWindow(val positionMs: Long, val programmeStartUs: Long, val durationUs: Long,
                                 val queueBoundaryMs: Long = positionMs) {
        // Admission evidence is separate from media identity. Never mutate
        // a window retained by another subscriber, or widen a restricted one.
        var selectedOnly: Boolean = false
            private set

        fun withSelectedOnly(limited: Boolean): PickerMediaWindow =
            if (!limited || selectedOnly) this else copy().also { it.selectedOnly=true }
    }

    class WarmProgress {
        internal var a13Owner: Any? = null
        var averageBitrate:Int?=null
        var demandLane:Int?=null
        internal var spareVideoRead: () -> Boolean = { false }
        internal var bodyAdmission: (() -> Boolean)? = null
        internal var selectedRetentionContext: android.content.Context? = null
        var rangeCheck=false
        internal var spareCut: ((ByteArray, CmafBoxInspector.Report, Float) -> Unit)? = null
        var ordinaryControl=false
        var rangeResult:String?=null
        var rangeProof:PlanRRangeReader.Verified?=null
        @Volatile var previewCandidates: List<Int> = emptyList()
        @Volatile var sharedHeight: Int? = null
            internal set
        @Volatile var preflightHeight: Int? = null
        private val edits = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        fun selectionChanged() { edits.trySend(Unit) }
        fun promoted() { edits.close() }
        suspend fun awaitSelectionChange() = edits.receiveCatching().isSuccess
        @Volatile var offerMatched = false
            private set
        private val metadata = kotlinx.coroutines.CompletableDeferred<Boolean>()
        private val video = kotlinx.coroutines.CompletableDeferred<Unit>()
        fun videoReady() { video.complete(Unit) }
        suspend fun awaitVideo(job: kotlinx.coroutines.Job) = kotlinx.coroutines.selects.select<Unit> {
            video.onAwait { }
            job.onJoin { }
        }
        val published get() = metadata.isCompleted && stored
        @Volatile var reusedPrerequisites = false
            internal set
        @Volatile private var stored = false
        fun matched() { offerMatched = true }
        fun published(value: Boolean) { stored = value; metadata.complete(value) }
        suspend fun awaitMetadata(job: kotlinx.coroutines.Job) = kotlinx.coroutines.selects.select<Unit> {
            metadata.onAwait { }
            job.onJoin { }
        }
    }

    /** Use the current offer for a picked clear replay camera. Fixed graphs
     * may also prepare the exact next unopened programme group. */
    suspend fun warmMetadata(feed: F1DashFeedCapture.Feed, positionMs: Long, height: Int,
                             upcoming: PickerMediaWindow? = null, progress: WarmProgress? = null,
                             refreshWindow: (suspend (PickerMediaWindow) -> PickerMediaWindow?)? = null,
                             inspectRendition: ((CmafBoxInspector.Report, Float) -> Boolean)? = null,
                             sharedCamera: Boolean = false,
                             smallOnboard: Boolean = false,
                             stillCurrent: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        require(speculativeMetadata && finiteReuse != null && height > 0)
        require(!finiteReuse.headersOnly || upcoming == null)
        // A later camera may adopt its own metadata while this camera's
        // fragment is still arriving. Only this lane's promotion may stop it.
        val masterRead = finiteReuse.pickerMaster
        val variantRead = finiteReuse.pickerReads?.variantRead
        fun admitted() = stillCurrent() && !Thread.currentThread().isInterrupted &&
            masterRead?.promoted != true && variantRead?.promoted != true
        if (!admitted()) return@withContext false
        progress?.demandLane?.let { traceLanes=mapOf(feed.label to it) }
        val rolling = sharedCamera && progress?.a13Owner != null
        val range = if (rolling || sharedCamera && smallOnboard) 0..height else height..height
        val candidates = PickerReadCancellation.read {
            authorizedOffers(feed, range, preferredTarget = if (rolling) 270 else minOf(540, height).takeIf { sharedCamera && smallOnboard })
        }
        coroutineContext.ensureActive()
        if (!admitted()) return@withContext false
        val small = if (rolling) {
            val rung = app.grandvisor.CameraReadPolicy.a13InitialHeight(candidates.mapNotNull {
                it.format?.takeIf { f -> f.width > 0 && f.height in 1..height }?.height
            }) ?: return@withContext false
            candidates.filter { it.format?.height == rung && it.format.width > 0 }
                .maxByOrNull { it.format?.bitrate ?: 0 } ?: return@withContext false
        } else if (sharedCamera && smallOnboard) initialCameraOffer(candidates, 0, height) else null
        val offer = small ?: candidates.filter { it.format == null || it.format.height == height }
            .maxByOrNull { it.format?.bitrate ?: 0 } ?: return@withContext false
        if (sharedCamera) progress?.sharedHeight = offer.format?.height
        progress?.averageBitrate = offer.format?.averageBitrate?.takeIf { it>0 }
        if (sharedCamera && !finiteReuse.headersOnly && app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
            "A7_COMPRESSED ceiling=$height chosen=${offer.format?.height} preview=${small != null}")
        if (progress != null) progress.previewCandidates = OnboardPreview.candidates(height,
            offer.master?.variants?.map { it.format.height }.orEmpty())
        progress?.matched()
        val playlist = PickerReadCancellation.read { loadMedia(offer) }
        coroutineContext.ensureActive()
        if (!admitted() || !playlist.hasEndTag || playlist.segments.isEmpty() ||
            playlist.protectionSchemes != null ||
            playlist.tags.any { it.startsWith("#EXT-X-SESSION-KEY:") ||
                it.startsWith("#EXT-X-KEY:") && !it.contains("METHOD=NONE") }) return@withContext false
        val segment = playlist.segments[probeSegmentIndexes(listOf(offer),listOf(playlist),positionMs,feed.label).single()]
        val map = segment.initializationSegment ?: return@withContext false
        if (segment.hasGapTag || segment.drmInitData != null || segment.fullSegmentEncryptionKeyUri != null ||
            map.drmInitData != null || map.fullSegmentEncryptionKeyUri != null) return@withContext false
        // Explicit demand only. The playlist, exact time and identical map
        // authorize the read. No body can be published until the actual init
        // arrives and the flight is bound to its verified network and digest.
        val requestedLane = progress?.demandLane
        val overlap = if (sharedCamera && requestedLane != null && upcoming != null &&
            inspectRendition == null && refreshWindow == null && !progress.rangeCheck &&
            playlist.hasProgramDateTime && admitted()) {
            val slot = indexedStarts(playlist,playlist.startTimeUs).lastAtOrBefore(upcoming.programmeStartUs)
            val next = playlist.segments.getOrNull(slot)
            val targetMap = next?.initializationSegment
            val replay = finiteReuse.replayForCamera()
            if (replay != null && next != null && targetMap != null &&
                playlist.startTimeUs + next.relativeStartTimeUs == upcoming.programmeStartUs &&
                next.durationUs == upcoming.durationUs && map.url == targetMap.url &&
                map.byteRangeOffset == targetMap.byteRangeOffset && map.byteRangeLength == targetMap.byteRangeLength &&
                segment.relativeDiscontinuitySequence == next.relativeDiscontinuitySequence) {
                val pending = ArchiveCameraInit<CameraMap>()
                launch {
                    try {
                        PickerReadCancellation.read {
                            readEarlyCamera(LoadedVod(offer,playlist,null),upcoming,requestedLane,null,replay,pending,
                                bodyAdmission=progress?.bodyAdmission, spareRead=progress?.spareVideoRead ?: { false },
                                selectedRetentionContext=progress?.selectedRetentionContext, a13Owner=progress?.a13Owner) {
                                admitted()
                            }
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (failure:Exception) {
                        if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                            "A7_OVERLAP lane=$requestedLane declined=${failure.javaClass.simpleName} parentUs=${upcoming.programmeStartUs} " +
                                app.grandvisor.CameraFailureEvidence.describe(failure))
                    } finally { pending.close() }
                }
                pending
            } else null
        } else null
        val init = try {
            PickerReadCancellation.read { loadInit(offer,playlist,segment) }.also {
                if (overlap != null && admitted())
                    overlap.resolve(cameraMap(it, ClearCompositionCertificates.digest(it.bytes)))
            }
        } finally {
            // Resolve is idempotent. An init exception, revocation or
            // cancellation must also release a body that finished first.
            overlap?.resolve(null)
        }
        coroutineContext.ensureActive()
        if (!admitted() || init.report.tracks.none { it.handler == "vide" && it.hevcConfiguration != null } ||
            init.report.tracks.any { it.encrypted }) return@withContext false
        if (inspectRendition != null && (!playlist.hasProgramDateTime ||
                !inspectRendition(init.report, offer.format?.frameRate ?: -1f))) return@withContext false
        if (playlist.hasProgramDateTime && admitted())
            progress?.spareCut?.invoke(init.bytes, init.report, offer.format?.frameRate ?: -1f)
        if (progress?.rangeCheck==true) {
            val phase=positionMs*1000L-segment.relativeStartTimeUs
            val cameraUri=UriUtil.resolveToUri(playlist.baseUri,segment.url)
            progress.rangeResult=if (segment.byteRangeLength>=0L || offer.master==null ||
                offer.master.sessionKeyDrmInitData.isNotEmpty() || offer.master.tags.any { it.startsWith("#EXT-X-SESSION-KEY:") } ||
                phase !in 0 until segment.durationUs) "UNSUPPORTED_OFFER" else {
                val probe=FiniteArchiveMetadataReuse.CameraBody(cameraUri.toString(),segment.byteRangeOffset,
                    segment.byteRangeLength,segment.relativeStartTimeUs,segment.durationUs,
                    playlist.discontinuitySequence+segment.relativeDiscontinuitySequence)
                if (!finiteReuse.markProbe(probe)) "ALREADY_READ_OR_UNKNOWN"
                else PickerReadCancellation.read { PlanRRangeReader.checkCamera(rangeFactory,cameraUri,
                    phase,segment.durationUs,progress.ordinaryControl,{ progress.rangeProof=it },::admitted) }
            }
            return@withContext false
        }
        val stored = publishFiniteMetadata(warmup = true)
        // A single successful put can mean that only the master survived.
        // Confirm all three exact prerequisites before reporting coverage.
        if (finiteReuse.headersOnly && progress != null && offer.master != null) {
            val network = metadataScope()
            progress.reusedPrerequisites = network != null && admitted() &&
                finiteReuse.prerequisitesResident(offer.master,playlist,FiniteArchiveMetadataReuse.InitKey(
                    init.uri.toString(),init.offset,init.length),network)
        } else if (progress != null && !stored && init.cacheHit && offer.master != null) {
            val network = metadataScope()
            progress.reusedPrerequisites = network != null &&
                finiteReuse.prerequisitesResident(offer.master,playlist,FiniteArchiveMetadataReuse.InitKey(
                    init.uri.toString(),init.offset,init.length),network)
        }
        progress?.published(stored)
        // Media freshness is independent of playlist and init freshness. The
        // foreground still reloads expired metadata and must reconstruct the
        // exact same URI, range, init digest, time and discontinuity key.
        if (upcoming == null || !playlist.hasProgramDateTime || overlap != null) return@withContext stored
        // Playlist and init may have taken an entire GOP. Recheck the
        // target before spending any video bytes, never jump across a seek.
        val target = if (refreshWindow == null) upcoming else refreshWindow(upcoming) ?: return@withContext stored
        if (!admitted() || target.durationUs != upcoming.durationUs ||
            target.programmeStartUs != upcoming.programmeStartUs &&
                !app.grandvisor.PickerWarmSelectionPolicy.advanceWindow(upcoming.programmeStartUs,
                    upcoming.durationUs, target.programmeStartUs)) return@withContext stored
        val sourceIndex = indexedStarts(playlist, playlist.startTimeUs).lastAtOrBefore(target.programmeStartUs + 1_000L)
        val next = playlist.segments.getOrNull(sourceIndex) ?: return@withContext stored
        val nextMap = next.initializationSegment ?: return@withContext stored
        if (kotlin.math.abs(playlist.startTimeUs + next.relativeStartTimeUs - target.programmeStartUs) > 1_000L ||
            kotlin.math.abs(next.durationUs - target.durationUs) > 1_000L || next.hasGapTag ||
            next.drmInitData != null || next.fullSegmentEncryptionKeyUri != null ||
            nextMap.drmInitData != null || nextMap.fullSegmentEncryptionKeyUri != null || nextMap.url != map.url ||
            nextMap.byteRangeOffset != map.byteRangeOffset || nextMap.byteRangeLength != map.byteRangeLength)
            return@withContext stored
        val network = metadataScope() ?: return@withContext stored
        if (sharedCamera) {
            // Independent candidates must be joinable by the next edit, even
            // when its primary picker receipt belongs to a different driver.
            // Publish only through the existing validated replay flight.
            val replay = finiteReuse.replayForCamera() ?: return@withContext stored
            PickerReadCancellation.read {
                readEarlyCamera(LoadedVod(offer, playlist, init), target, progress?.demandLane ?: -1,
                    ClearCompositionCertificates.digest(init.bytes), replay,
                    bodyAdmission=progress?.bodyAdmission, spareRead=progress?.spareVideoRead ?: { false },
                    selectedRetentionContext=progress?.selectedRetentionContext, a13Owner=progress?.a13Owner) {
                    admitted() && network == metadataScope()
                }
            }
            return@withContext stored || replay.pickerSupply(
                mapOf(feed.label to (feed.manifestUrl to (offer.format?.height ?: height))), network, System.nanoTime(),
                target.programmeStartUs, target.durationUs, null)?.singleOrNull() ==
                FiniteArchiveMetadataReuse.Supply.RESIDENT
        }
        val mediaTimeout = if (height >= 1080) 1_600L else 1_200L
        val mediaUntil = android.os.SystemClock.elapsedRealtime() + mediaTimeout
        val prepared = try {
            kotlinx.coroutines.withTimeoutOrNull(mediaTimeout) {
                PickerReadCancellation.read {
                    admitted() && warmPickerFragment(playlist, next, init, network, feed.label, height, mediaUntil, offer) {
                        admitted() && metadataScope() == network
                    }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
        stored || prepared == true
    }

    private fun warmPickerFragment(playlist: HlsMediaPlaylist, segment: HlsMediaPlaylist.Segment, init: Init,
                                   network: Any, label: String, height: Int, mediaUntil: Long, offer: Offer,
                                   admitted: () -> Boolean): Boolean {
        val reuse = finiteReuse ?: return false
        val ticket = reuse.fragmentTicket() ?: return false
        val uri = UriUtil.resolveToUri(playlist.baseUri, segment.url)
        val limit = app.grandvisor.PickerWarmSelectionPolicy.videoLimit(height)
        val key = FiniteArchiveMetadataReuse.FragmentKey(uri.toString(),segment.byteRangeOffset,segment.byteRangeLength,
            ClearCompositionCertificates.digest(init.bytes),segment.relativeStartTimeUs,segment.durationUs,
            playlist.discontinuitySequence+segment.relativeDiscontinuitySequence)
        val estimate = app.grandvisor.PickerWarmSelectionPolicy.earlyBytes(
            key.length, offer.format?.bitrate ?: -1, segment.durationUs, limit)
        val source = PickerFragmentTransfer.Source(key,network,label,height,playlist.baseUri,
            playlist.startTimeUs + segment.relativeStartTimeUs)
        val initKey = FiniteArchiveMetadataReuse.InitKey(init.uri.toString(), init.offset, init.length)
        if (admitted() && offer.master != null &&
            reuse.pickerReads?.noteResident(source, offer.feed.manifestUrl, offer.master, playlist, initKey, limit) == true)
            return true
        val lease = reuse.reservePicker(key, ticket, network, limit.toLong(), estimate) ?: return false
        lease.use {
            if (!admitted()) return false
            val transfer = reuse.beginPicker(source,ticket,mediaUntil) ?: return false
            var handedOff = false
            try {
                val response = reader.read(uri,limit,segment.byteRangeOffset,segment.byteRangeLength,
                    speculative=true,cacheMetadata=true,validateClearFraming=true,trackClearMemory=true)
                try {
                    val deadline = if (reuse.pickerSnapshotsEnabled() && response.snapshotUntilMs>0L)
                        response.snapshotUntilMs else response.metadataExpiresAtMs
                    if (!admitted() || response.uri != uri || deadline <= android.os.SystemClock.elapsedRealtime()) return false
                    val inspected = HevcClearCmafGridComposer.InspectedMedia.inspect(response.bytes,init.report)
                    val report = inspected.reportFor(response.bytes,init.report)
                    val fragment = report.fragments.singleOrNull() ?: return false
                    if (report.errors.isNotEmpty() || report.tracks.any { it.encrypted } ||
                        fragment.sampleEncryptionBoxPresent || fragment.sampleAuxiliarySizesPresent ||
                        fragment.sampleAuxiliaryOffsetsPresent || fragment.sampleGroupEncryptionPresent ||
                        !fragment.timingComplete || fragment.sampleTimings.firstOrNull()?.sampleFlags?.let { it and 0x10000L == 0L } != true ||
                        !admitted()) return false
                    handedOff = transfer.offer(response.bytes,deadline)
                    if (handedOff) return true
                    if (android.os.SystemClock.elapsedRealtime() >= mediaUntil ||
                        reuse.pickerReads?.mediaCurrent(ticket) != true) return false
                    return reuse.rememberPickerFragment(key,response.bytes,deadline-android.os.SystemClock.elapsedRealtime(),
                        maxOf(limit.toLong(),reuse.pickerBudget()),ticket,network).also { stored ->
                            if (stored && offer.master != null) reuse.pickerReads?.noteStored(source,
                                offer.feed.manifestUrl, offer.master, playlist,
                                initKey)
                        }
                } finally {
                    if (!handedOff) response.bytes.fill(0)
                    response.closeCharge()
                }
            } finally { transfer.finish() }
        }
    }

    private fun expandedArchiveReservation(context: android.content.Context?, format: Format?,
                                           report: CmafBoxInspector.Report): Int? {
        val appContext = context ?: return null
        val headroom = NativeStitchingDeviceBudget.sample(appContext) ?: return null
        if (headroom.lowRam || NativeStitchingDeviceBudget.observePressure(headroom)) return null
        val power = appContext.getSystemService(android.os.PowerManager::class.java)
        if (app.grandvisor.VideoThermalBudget.effectiveStatus(power?.currentThermalStatus ?: -1) !in android.os.PowerManager.THERMAL_STATUS_NONE..android.os.PowerManager.THERMAL_STATUS_LIGHT)
            return null
        val config = report.tracks.singleOrNull { it.handler == "vide" }?.hevcConfiguration ?: return null
        val sps = config.sps.singleOrNull() ?: return null
        val pps = config.pps.singleOrNull() ?: return null
        val cells = if (pps.tilesEnabled) pps.numTileColumns * pps.numTileRows else 1
        val fps = format?.frameRate?.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: 60.0
        return HevcArchiveAtlasPlan.expandedReservation(sps.width, sps.height, sps.ctbSize, cells,
            maximumOutputWidth) { width, height ->
            HevcArchiveDecoderCapability.supportsClearAtlas(width, height, fps)
        }
    }

    // Correlate real metadata transactions with the exact incoming video lane.
    // Only a lane ordinal is retained in diagnostic output.
    @Volatile private var traceLanes: Map<String, Int> = emptyMap()

    /** Prepare one fixed replay segment and a full VOD timeline. No player/PLAY session is opened. */
    suspend fun prepareVod(
        feeds: List<F1DashFeedCapture.Feed>, positionMs: Long, clockLabel: String,
        preferredHeight: Int = if (feeds.size > 2) 540 else 720,
        commentary: String? = null,
        minimumHeight: Int = 0,
        preferredHeights: Map<String, Int> = emptyMap(),
        coldNativeProbe: android.content.Context? = null,
        primaryProgramme: String = clockLabel,
        compactTrialBaseline: ClearCompactAtlasTrial.Baseline? = null,
        startupClock: (suspend () -> ArchiveStartupClock)? = null,
        startupContext: android.content.Context? = null,
        allowLocalCompatibleRung: Boolean = false,
        reservedAtlasSlots: Int? = null,
        expandReservedAtlas: Boolean = false,
        exactHeights: Map<String, Int> = emptyMap(),
        initialThermalStatus: Int = -1,
        programmeReserveMs: Long = -1L,
        incumbentLabels: Set<String> = emptySet(),
        currentReserve: (suspend () -> Long)? = null,
        earlyWindow: (suspend () -> PickerMediaWindow?)? = null,
        wideAutoLabels: Set<String> = emptySet(),
        wideDecoderName: String? = null,
        progressiveAdaptiveDelivery: Boolean = false,
        quickOnboards: Set<String> = emptySet(),
        runningFrameRate: Double? = null,
        coldFitOnboards: Set<String> = emptySet(),
        earlyPrior: ((PickerMediaWindow) -> PickerMediaWindow?)? = null,
        relayProbePosition: (suspend () -> Long)? = null,
        programmeRecovery: app.grandvisor.ProgrammeRecovery? = null,
        relayCameraLabels: Set<String> = emptySet(),
    ): HevcArchiveVodSession {
        if (actionTrace != null) {
            actionTrace.switchTiming.verifyLaneOrder(feeds.map { it.label })
            traceLanes = feeds.withIndex().associate { it.value.label to it.index }
        }
        var acquired: HevcArchiveVodSession? = null
        // A one-owner cache of exact, fresh authorized HLS bytes. Never
        // global and never shared with a later account/session.
        val productionContext = startupContext ?: coldNativeProbe ?: nativeContext
        val programmePlaylists = programmeStoreFactory?.invoke() ?: if (productionContext != null)
            PreparedArchivePlaylistStore(currentScope = metadataScope) else null
        preparedProgrammePlaylists = programmePlaylists
        fun isPrimary(label: String) = label == primaryProgramme || label == clockLabel
        if (programmePlaylists != null)
            feeds.filter { isPrimary(it.label) }.forEach { programmePlaylists.prefer(Uri.parse(it.manifestUrl)) }
        val ownedReads = java.util.concurrent.atomic.AtomicInteger()
        val batch = app.grandvisor.MediaOriginRecovery.batchReads.asContextElement(ownedReads)
        try { return withContext(Dispatchers.IO + batch) {
            require(feeds.size in 1..app.grandvisor.AppState.MAX_SINGLE_DECODER_FEEDS && feeds.map { it.label }.distinct().size == feeds.size)
            val prepareStartedMs = android.os.SystemClock.elapsedRealtime()
            editingReplay = incumbentLabels.isNotEmpty() && finiteReuse?.snapshotsEnabled() == true
            val resident = if (editingReplay && feeds.size >= 4)
                finiteReuse?.prioritizeMasters(feeds.mapTo(mutableSetOf()) { it.manifestUrl }, metadataScope()).orEmpty()
            else emptySet()
            val competing = app.grandvisor.MediaOriginRecovery.programmeReads.get() +
                app.grandvisor.MediaOriginRecovery.preparationReads.get()
            val workerLimit=ArchiveNetworkParallelism.measured(productionContext,feeds.size)
            val metadataWorkers = ArchiveMetadataWorkers(workerLimit, feeds.size, editingReplay,
                currentReserve != null, programmeReserveMs, metadataSchedulerShadow)
            val startupWorkers = metadataWorkers.limit(programmeReserveMs, competing)
            var lastLimit = startupWorkers
            var measuredAt = prepareStartedMs
            var reserve = programmeReserveMs
            val overlapUntil = java.util.concurrent.atomic.AtomicLong(
                prepareStartedMs + (programmeReserveMs - ArchiveCameraChange.METADATA_OVERLAP_MS).coerceAtLeast(0L))
            suspend fun mediaWorkers():Int {
                if (programmeReserveMs < 0) return startupWorkers
                val now = android.os.SystemClock.elapsedRealtime()
                if (currentReserve != null && now - measuredAt >= 500L) {
                    reserve = currentReserve()
                    measuredAt = android.os.SystemClock.elapsedRealtime()
                    overlapUntil.set(measuredAt + (reserve - ArchiveCameraChange.METADATA_OVERLAP_MS).coerceAtLeast(0L))
                }
                val remaining = (reserve - (now - measuredAt).coerceAtLeast(0L)).coerceAtLeast(0L)
                val busy = ArchiveCameraChange.competingReads(
                    app.grandvisor.MediaOriginRecovery.programmeReads.get(),
                    app.grandvisor.MediaOriginRecovery.preparationReads.get(), ownedReads.get())
                val lanes = metadataWorkers.limit(remaining, busy)
                if (lanes != lastLimit && app.grandvisor.DiagnosticLogs.recording)
                    android.util.Log.i("GrandVisorSingleDecoder",
                        "CAMERA_METADATA_RESIZE from=$lastLimit to=$lanes reserveMs=$remaining active=$busy " +
                            "limitOwner=KOTLIN shadow=${metadataWorkers.observation}")
                lastLimit = lanes
                return lanes
            }
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                "CAMERA_METADATA_PLAN feeds=${feeds.size} workers=$startupWorkers reserveMs=$programmeReserveMs heat=$initialThermalStatus active=$competing capacity=$workerLimit " +
                    "adaptive=${metadataWorkers.adaptive} limitOwner=KOTLIN shadow=${metadataWorkers.observation}")
            if (preferredHeights.values.any { it > maximumHeight })
                throw PermanentCaptureException("Requested manual quality exceeds the supported capture limit of ${maximumHeight}p")
            val independent = quickOnboards.isNotEmpty() || coldFitOnboards.isNotEmpty() ||
                preferredHeights.values.distinct().size > 1
            val offersReady = java.util.concurrent.atomic.AtomicLong(prepareStartedMs)
            // Individual quality choices do not depend on another feed's master.
            // Keep the same lane through the variant and its unambiguous init.
            val incoming = if (incumbentLabels.isEmpty()) emptySet() else
                feeds.indices.filterTo(mutableSetOf()) { feeds[it].label !in incumbentLabels }
            // The receiver owns this edit. Validate its load before any
            // input opens and refresh its clock again at the actual probe.
            // Admission only reorders existing prerequisite worker slots.
            val relayPrerequisites = relayCameraLabels - primaryProgramme - clockLabel
            val relayIncoming = if (relayProbePosition != null && relayPrerequisites.isNotEmpty() && !speculativeMetadata) {
                relayProbePosition()
                feeds.indices.filterTo(mutableSetOf()) { feeds[it].label in relayPrerequisites }
            } else emptySet()
            // An exact single-offer camera can fetch its variant and shared
            // initialization during its master wave, even in a uniform grid.
            // Only the unchanged common selection may consume that work.
            val overlapped = java.util.concurrent.ConcurrentHashMap<String,LoadedVod>()
            // A committed single camera owns the first prerequisite slot even
            // when early video is disabled or this batch has only one worker.
            // Metadata dispatch does not need a publishable video window.
            val cached = feeds.indices.filterTo(mutableSetOf()) { feeds[it].manifestUrl in resident }
            val selectedFirst = editingReplay && !speculativeMetadata && incoming.size == 1 &&
                relayProbePosition == null
            val priority = if (relayIncoming.isNotEmpty()) relayIncoming
            else if (selectedFirst || incoming.isNotEmpty() && earlyWindow != null &&
                programmeReserveMs >= 6_000L &&
                app.grandvisor.MediaOriginRecovery.programmeReads.get() == 0) incoming
            else cached.ifEmpty { incoming }
            val dynamic = metadataWorkers.dynamic
            // Independent of the metadata child scope: closing its last
            // worker must not wait for a video response. The parent still
            // owns cancellation, including a superseding edit or seek.
            val overlapOwner = this
            val clockIndex = feeds.indexOfFirst { it.label == clockLabel }
            fun audioRendition(offer: Offer): Uri? = offer.master?.audios.orEmpty().filter { it.url != null &&
                    (offer.audioGroupId == null || it.groupId == offer.audioGroupId) }
                    .sortedWith(compareByDescending<HlsMultivariantPlaylist.Rendition> { it.format.language == commentary }
                        .thenByDescending { (it.format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0 }).firstOrNull()?.url
            class StartupAudio(
                val master: HlsMultivariantPlaylist,
                val uri: Uri,
                val network: Any,
                val task: kotlinx.coroutines.Deferred<HlsMediaPlaylist?>,
            )
            val startupAudioCapacity by lazy {
                if (feeds.size < 2 || productionContext == null || speculativeMetadata || incumbentLabels.isNotEmpty() ||
                    competing != 0 || initialThermalStatus !in 0..2) 0
                else ArchiveNetworkParallelism.measured(productionContext,(startupWorkers + 2).coerceIn(5,8))
            }
            // The programme audio playlist is independent of the video map.
            // In a wider startup, charge the video workers and reserve a
            // refill connection before adding the required audio request.
            fun startProgrammeAudio(variants: List<Offer>): StartupAudio? {
                if (productionContext == null || incumbentLabels.isNotEmpty() || speculativeMetadata ||
                    primaryProgramme != clockLabel || variants.firstOrNull()?.feed?.label != clockLabel ||
                    feeds.size > 1 && (startupAudioCapacity < 5 || startupAudioCapacity < startupWorkers + 2)) return null
                val master = variants.first().master?.takeIf { it.sessionKeyDrmInitData.isEmpty() } ?: return null
                val uri = ArchiveCameraChange.commonStartupAudio(variants, competing, initialThermalStatus) {
                    if (it.master === master) audioRendition(it) else null
                } ?: return null
                val network = metadataScope() ?: return null
                programmePlaylists?.prefer(uri)
                val task = overlapOwner.async(Dispatchers.IO) {
                    if (metadataScope() != network) return@async null
                    if (feeds.size > 1) {
                        val active = app.grandvisor.MediaOriginRecovery.programmeReads.get() +
                            app.grandvisor.MediaOriginRecovery.preparationReads.get()
                        if (maxOf(startupWorkers,active) + 2 > startupAudioCapacity) return@async null
                    }
                    try {
                        runInterruptible { parse(uri, master) as? HlsMediaPlaylist }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null // The mandatory path owns fallback and validation.
                    }
                }
                return StartupAudio(master, uri, network, task)
            }
            data class Metadata(val variants: List<Offer>, val video: LoadedVod?, val audio: StartupAudio?)
            val unfinished = java.util.concurrent.atomic.AtomicInteger(feeds.size)
            val earlyReads = java.util.concurrent.ConcurrentLinkedQueue<kotlinx.coroutines.Job>()
            // An optional prior can race the successor only on a spare IO
            // lane. A later camera probe joins this job instead of racing it.
            data class Prior(val lane: LoadedVod, val target: PickerMediaWindow, val task: kotlinx.coroutines.Job)
            val priorFlight = java.util.concurrent.atomic.AtomicReference<Prior?>()
            // One single-camera candidate. The last map completion can
            // recheck a denied slot, never retry an actual network request.
            class PendingPrior(val phase: java.util.concurrent.atomic.AtomicInteger, val schedule: () -> Unit)
            val retryPrior = java.util.concurrent.atomic.AtomicReference<PendingPrior?>()
            val waiting = LinkedHashMap<Int, Pair<LoadedVod, ArchiveCameraInit<CameraMap>>>()
            var cameraRefillWait: kotlinx.coroutines.Job? = null // guarded by waiting
            val editNetwork = if (editingReplay && earlyWindow != null) metadataScope() else null
            // #196: a two-feed edit reused the incoming body, then waited
            // another full transfer for its missing clock parent. The two
            // metadata workers are not the device's transport ceiling.
            val pairHeight = exactHeights[clockLabel]?.takeIf {
                feeds.size == 2 && incoming.size == 1 && incumbentLabels.singleOrNull() == clockLabel &&
                    primaryProgramme == clockLabel && editNetwork != null && currentReserve != null &&
                    productionContext != null && !speculativeMetadata && competing == 0 &&
                    programmeReserveMs >= 12_000L && initialThermalStatus in 0..2
            }
            val pairCapacity = if (pairHeight != null) ArchiveNetworkParallelism.measured(productionContext,5) else 0
            val editCapacity = if (editingReplay && editNetwork != null && currentReserve != null &&
                !speculativeMetadata && productionContext != null && initialThermalStatus in 0..2)
                ArchiveCameraInit.selectedProbeDemand(feeds.size,incoming.size,programmeReserveMs,competing)?.let {
                    ArchiveNetworkParallelism.measured(productionContext,it)
                } ?: 0 else 0
            val pairTarget = if (pairCapacity >= 5) kotlinx.coroutines.CompletableDeferred<PickerMediaWindow>() else null
            val programmeTask = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>()
            // The first programme caption playlist depends on its exact
            // media timeline, not on the HEVC init or first compressed GOP.
            class StartupText(val lane: LoadedVod, val network: Any,
                              val task: kotlinx.coroutines.Deferred<ArchiveCaptionSource?>)
            var startupText: StartupText? = null
            fun overlapIncoming(exact: LoadedVod?, active: java.util.concurrent.atomic.AtomicInteger,
                                workers: Int): ArchiveCameraInit<CameraMap>? {
                // Single-programme replay can start the first body while the
                // shared initialization is in flight. Publish only after the
                // exact init, protection state and network scope are verified.
                if (exact != null && !editingReplay && feeds.size == 1 && incumbentLabels.isEmpty() &&
                    productionContext != null && !speculativeMetadata && positionMs >= 0L &&
                    finiteReuse?.snapshotsEnabled() == true && competing == 0 && initialThermalStatus in 0..2 &&
                    exact.offer.feed.label == clockLabel && earlyReads.isEmpty()) {
                    val media = exact.playlist
                    if (!media.hasProgramDateTime || media.durationUs <= 0L ||
                        positionMs > (media.durationUs - 1) / 1_000L) return null
                    val network = metadataScope() ?: return null
                    // Use the same index as the required video probe. A resume
                    // must never spend its startup budget fetching parent zero.
                    val probe = probeSegmentIndexes(listOf(exact.offer), listOf(media), positionMs, clockLabel).single()
                    val segment = media.segments.getOrNull(probe) ?: return null
                    val target = PickerMediaWindow(segment.relativeStartTimeUs / 1_000L,
                        media.startTimeUs + segment.relativeStartTimeUs, segment.durationUs)
                    val binding = ArchiveCameraInit<CameraMap>()
                    earlyReads.add(overlapOwner.launch(Dispatchers.IO) {
                        val task = coroutineContext[kotlinx.coroutines.Job]
                        try {
                            runInterruptible {
                                readEarlyCamera(exact,target,0,null,pending=binding,coldProgramme=true) {
                                    task?.isActive == true && network == metadataScope()
                                }
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (failure: Exception) {
                            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                                "A11_STARTUP_EARLY fallback=${failure.javaClass.simpleName}")
                        } finally { binding.close() }
                    })
                    if (exact.offer.subtitleGroupId != null && exact.playlist.hasEndTag &&
                        exact.offer.master?.sessionKeyDrmInitData?.isEmpty()==true &&
                        ArchiveNetworkParallelism.measured(productionContext,5) == 5 &&
                        app.grandvisor.MediaOriginRecovery.programmeReads.get()==0) {
                        startupText = StartupText(exact,network,overlapOwner.async(Dispatchers.IO) {
                            if (metadataScope()!=network) return@async null
                            try {
                                archiveCaptionSource(exact.offer,exact.playlist,exact.playlist,workers=1)
                            } catch (cancel:CancellationException) { throw cancel }
                            catch (_:Exception) { null }
                        })
                    }
                    return binding
                }
                val window = earlyWindow ?: return null
                if (editNetwork == null || editNetwork != metadataScope()) return null
                fun pairRoom(height: Int?) = ArchiveCameraInit.pairOverlap(pairCapacity,workers,pairHeight,height,
                    overlapUntil.get()-android.os.SystemClock.elapsedRealtime()+ArchiveCameraChange.METADATA_OVERLAP_MS,
                    initialThermalStatus,app.grandvisor.MediaOriginRecovery.programmeReads.get(),
                    app.grandvisor.MediaOriginRecovery.preparationReads.get(),ownedReads.get())
                if (pairTarget != null && exact != null && exact.offer.feed.label == clockLabel &&
                    pairRoom(exact.offer.format?.height)) {
                    val index = feeds.indexOfFirst { it.label == clockLabel }
                    if (index < 0) return null
                    val binding = ArchiveCameraInit<CameraMap>()
                    // A separate child never takes the selected camera's
                    // slot. Its map may finish first. Never wait on this
                    // child before starting the mandatory probe.
                    val task = overlapOwner.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                        try {
                            val target = pairTarget.await()
                            val fresh = window() ?: return@launch
                            if (fresh.selectedOnly || target.selectedOnly ||
                                !app.grandvisor.PickerWarmSelectionPolicy.sameParent(target,fresh) ||
                                !pairRoom(exact.offer.format?.height)) return@launch
                            val owner = coroutineContext[kotlinx.coroutines.Job] ?: return@launch
                            runInterruptible {
                                readEarlyCamera(exact,fresh,index,null,pending=binding,programme=true) {
                                    owner.isActive && editNetwork == metadataScope()
                                }
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (failure: Exception) {
                            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                                "A12_PROGRAMME_OVERLAP fallback=${failure.javaClass.simpleName}")
                        } finally { binding.close() }
                    }
                    if (!programmeTask.compareAndSet(null,task)) {
                        task.cancel()
                        binding.close()
                        return null
                    }
                    task.start()
                    return binding
                }
                if (exact == null && active.get() <= workers - 2) retryPrior.get()?.let {
                    if (it.phase === active && retryPrior.compareAndSet(it, null)) it.schedule()
                }
                synchronized(waiting) {
                    // A cold camera can reach its map before an incumbent
                    // releases a metadata slot. Recheck waiting cameras on
                    // every completion, counting each ongoing init as busy.
                    var registered: ArchiveCameraInit<CameraMap>? = null
                    if (exact != null && exact.offer.feed.label !in incumbentLabels) {
                        val index = feeds.indexOfFirst { it.label == exact.offer.feed.label }
                        if (index in incoming) {
                            registered = ArchiveCameraInit()
                            waiting[index] = exact to registered
                        }
                    }
                    if (waiting.isEmpty()) return registered
                    // A refreshed programme clock can restore headroom while
                    // upstream reads are in flight. Don't also subtract elapsed
                    // time from the superseded startup measurement.
                    fun remaining() = overlapUntil.get() - android.os.SystemClock.elapsedRealtime() +
                        ArchiveCameraChange.METADATA_OVERLAP_MS
                    fun spare(programmeReads: Int = app.grandvisor.MediaOriginRecovery.programmeReads.get()) =
                        ArchiveCameraInit.spareRead(workerLimit, minOf(active.get(), workers), programmeReads,
                        app.grandvisor.MediaOriginRecovery.preparationReads.get(), ownedReads.get(),
                        remaining(), initialThermalStatus)
                    val programmeAtAdmission = app.grandvisor.MediaOriginRecovery.programmeReads.get()
                    fun ordinarySlots(programmeReads: Int): Int {
                        val idle = ArchiveCameraChange.overlapSlots(workers, active.get(), incoming.size,
                            remaining(), programmeReads, initialThermalStatus)
                        return if (idle == 0 && spare(programmeReads)) 1 else idle
                    }
                    // Queued prerequisites cannot consume more than the
                    // active worker limit. Keep a lane for programme refill.
                    fun selected(lane: LoadedVod, programmeReads: Int = app.grandvisor.MediaOriginRecovery.programmeReads.get()) =
                        !speculativeMetadata && currentReserve != null &&
                        programmeRecovery?.active(android.os.SystemClock.elapsedRealtime()) != true &&
                        (ArchiveCameraInit.extraSelectedRoom(editCapacity,workers,remaining(),incoming.size,
                            lane.offer.format?.height,initialThermalStatus,
                            programmeReads,
                            app.grandvisor.MediaOriginRecovery.preparationReads.get(),ownedReads.get()) ||
                        ArchiveCameraInit.selectedOverlap(if (pairRoom(pairHeight)) 4 else minOf(workers,workerLimit),active.get(),
                            programmeReads,
                            app.grandvisor.MediaOriginRecovery.preparationReads.get(),ownedReads.get(),
                            remaining(),initialThermalStatus,incoming.size,lane.offer.format?.height))
                    val ordinary = ordinarySlots(programmeAtAdmission)
                    val selectedIndex = if (ordinary == 0) ArchiveCameraInit.firstEligible(waiting) {
                        selected(it.first, programmeAtAdmission)
                    } else null
                    val selectedOnly = selectedIndex != null
                    val slots = if (selectedOnly) 1 else ordinary
                    // A programme refill can be the only blocker for either
                    // admission path. Wait on that release while init proceeds.
                    // Recheck live reserve, workers and owner when it arrives.
                    if (slots == 0 && cameraRefillWait == null && programmeAtAdmission > 0 &&
                        (ordinarySlots(0) > 0 || ArchiveCameraInit.firstEligible(waiting) {
                            selected(it.first, programmeReads = 0)
                        } != null)) {
                        val task = overlapOwner.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                            app.grandvisor.MediaOriginRecovery.awaitProgrammeIdle()
                            synchronized(waiting) {
                                coroutineContext.ensureActive()
                                cameraRefillWait = null
                                if (waiting.isNotEmpty()) overlapIncoming(null, active, workers)
                            }
                        }
                        cameraRefillWait = task
                        task.start()
                    }
                    // Completed reads retain their cancellation handles but no
                    // longer consume a lane in a multi-camera edit.
                    while (earlyReads.count { !it.isCompleted } < slots && waiting.isNotEmpty()) {
                        val index = selectedIndex ?: waiting.keys.first()
                        val (lane, pending) = waiting.remove(index)!!
                        val body = overlapOwner.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                            val target = window() ?: return@launch
                            // The window callback validates owner, playback, speed
                            // and fresh reserve. Recheck worker availability after
                            // that main-thread sample, before any transport opens.
                            val limited = target.selectedOnly || selectedOnly || remaining()<12_000L
                            if (limited && !selected(lane)) return@launch
                            if (!limited && earlyPrior != null && incoming.size == 1 && target.queueBoundaryMs == target.positionMs &&
                                runningFrameRate == 50.0 && app.grandvisor.CameraDemand.smallCameraRung(lane.offer.format?.height)) {
                                fun decline(reason: String) {
                                    if (app.grandvisor.DiagnosticLogs.recording)
                                        android.util.Log.i("GrandVisorSingleDecoder",
                                            "A7_PRIOR stage=EARLY_GATE lane=$index reason=$reason")
                                }
                                fun blocker() = ArchiveCameraInit.priorBlock(workers, active.get(), remaining(),
                                    app.grandvisor.MediaOriginRecovery.programmeReads.get(), initialThermalStatus)
                                fun schedule() {
                                    val blocked = blocker()
                                    if (blocked != null) return decline(blocked)
                                    val optional = overlapOwner.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) priorTask@{
                                        val owner = coroutineContext[kotlinx.coroutines.Job] ?: return@priorTask
                                        if (editNetwork != metadataScope()) return@priorTask decline("NETWORK")
                                        blocker()?.let { return@priorTask decline(it) }
                                        val prior = try { earlyPrior(target) }
                                            catch (cancel: CancellationException) { throw cancel }
                                            catch (_: Exception) { null } ?: return@priorTask decline("WINDOW")
                                        val binding = pending.priorBinding() ?: return@priorTask decline("BINDING")
                                        try {
                                            if (!priorFlight.compareAndSet(null, Prior(lane, prior, owner))) return@priorTask
                                            runInterruptible {
                                                readEarlyCamera(lane, prior, index, null, pending = binding) {
                                                    owner.isActive && editNetwork == metadataScope() &&
                                                        app.grandvisor.MediaOriginRecovery.programmeReads.get() == 0
                                                }
                                            }
                                        } catch (cancel: CancellationException) { throw cancel }
                                        catch (failure: Exception) {
                                            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                                "A7_PRIOR stage=EARLY_DECLINED cause=${failure.javaClass.simpleName}")
                                        } finally { binding.close() }
                                    }
                                    earlyReads.add(optional)
                                    optional.start()
                                }
                                if (blocker() == "MAP_BUSY" && active.get() > 0) {
                                    val retry = PendingPrior(active, ::schedule)
                                    retryPrior.set(retry)
                                    // Close the race with the last metadata completion.
                                    if (blocker() == null && retryPrior.compareAndSet(retry, null)) schedule()
                                } else schedule()
                            }
                            try {
                                val task = coroutineContext[kotlinx.coroutines.Job]
                                runInterruptible {
                                    // Recheck after the Main clock sample. Only the
                                    // selected camera, never an optional prior, can
                                    // borrow measured spare capacity.
                                    if (limited) {
                                        if (!selected(lane)) return@runInterruptible
                                        if (app.grandvisor.DiagnosticLogs.recording)
                                            android.util.Log.i("PitwallPlanT",
                                                "A12_SELECTED_OVERLAP lane=$index workers=$workers active=${active.get()} reserveMs=${remaining()}")
                                    }
                                    readEarlyCamera(lane, target, index, null, pending = pending,
                                        afterReservation = { pairTarget?.complete(target) },
                                        spareRead = { !limited && slots == 1 && spare() },
                                        bodyAdmission = if (limited) ({ selected(lane) }) else null,
                                        selectedRetentionContext = productionContext.takeUnless { speculativeMetadata }) {
                                        task?.isActive == true && editNetwork == metadataScope() &&
                                            programmeRecovery?.active(android.os.SystemClock.elapsedRealtime()) != true
                                    }
                                }
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (failure: Exception) {
                                if (app.grandvisor.DiagnosticLogs.recording)
                                    android.util.Log.i("GrandVisorSingleDecoder",
                                        "CAMERA_EARLY_INPUT result=DECLINED reason=${failure.javaClass.simpleName}")
                            }
                        }
                        earlyReads.add(body)
                        if (incoming.size > 1) {
                            ArchiveCameraInit.onBodySlotReleased(body, active) {
                                overlapOwner.launch(Dispatchers.IO) {
                                    synchronized(waiting) {
                                        coroutineContext.ensureActive()
                                        if (waiting.isNotEmpty() && active.get() > 0) {
                                            overlapIncoming(null, active, workers)
                                        }
                                    }
                                }
                            }
                        }
                        body.start()
                        if (selectedOnly) break
                    }
                    return registered
                }
            }
            val ladders = mapArchiveFeedsBounded(feeds, concurrency = startupWorkers, priority = priority,
                refreshLimit = if (dynamic) ::mediaWorkers else null) { feed ->
                val result = runInterruptible {
                    val requested = exactHeights[feed.label]
                    val ceiling = preferredHeights[feed.label]?.takeIf { it > 0 } ?: preferredHeight
                    val range = requested?.let { it..it } ?: if (independent) minimumHeight..ceiling else null
                    val cameraTarget = if (requested == null && feed.label in quickOnboards &&
                        !isPrimary(feed.label)) minOf(540, ceiling) else null
                    val ladder = authorizedOffers(feed, range, preferredTarget = cameraTarget).let { offers ->
                        if (requested == null) offers
                        else offers.filter { it.format == null || it.format.height == requested }.ifEmpty {
                            throw PermanentCaptureException("Selected ${requested}p is not offered for ${feed.label}")
                        }
                    }
                    offersReady.accumulateAndGet(android.os.SystemClock.elapsedRealtime(), ::maxOf)
                    val startupAudio = if (offers[feed.label]?.remainingMaster == null) startProgrammeAudio(ladder)
                    else null
                    val media = if (independent) {
                        val initial = if (requested == null && feed.label in quickOnboards)
                            initialCameraOffer(ladder,minimumHeight,ceiling)
                        else null
                        val selected = initial ?: chooseIndividual(listOf(ladder), preferredHeights, preferredHeight, minimumHeight).single()
                        loadVodPlaylistAndSharedInit(selected) { overlapIncoming(it, unfinished, startupWorkers) }
                    } else {
                        // A single available rendition cannot change while
                        // waiting for the remaining masters. This also covers
                        // exact incumbent slots whose prerequisites expired.
                        val incumbentOverlap = incumbentLabels.isNotEmpty() &&
                            android.os.SystemClock.elapsedRealtime() < overlapUntil.get()
                        val relayPriority = relayIncoming.isNotEmpty() && feed.label in relayPrerequisites
                        if (ladder.size == 1 && offers[feed.label]?.remainingMaster == null &&
                            (incumbentOverlap || relayPriority) && (requested == null ||
                                ladder.single().format?.height == requested))
                            overlapped[feed.label] = loadVodPlaylistAndSharedInit(ladder.single()) {
                                overlapIncoming(it, unfinished, startupWorkers)
                            }
                        null
                    }
                    Metadata(ladder, media, startupAudio)
                }
                unfinished.decrementAndGet()
                overlapIncoming(null, unfinished, startupWorkers)
                result
            }
            var commonLadders = ladders.map { it.variants }
            if (!independent && feeds.any { offers[it.label]?.remainingMaster != null }) {
                val manual = preferredHeights.values.distinct().singleOrNull()?.takeIf { it > 0 }
                try {
                    chooseCommon(commonLadders, preferredHeight, feeds.size, minimumHeight, manual, allowLocalCompatibleRung)
                } catch (_: PermanentCaptureException) {
                    // A declared HEVC master can still be disjoint from the
                    // other cameras. Expand only ordinary AVC alternatives.
                    // The regular fitter below still enforces the decoder cap.
                    commonLadders = mapArchiveFeedsBounded(feeds.indices.toList(), concurrency = mediaWorkers(),
                        priority = incoming, refreshLimit = if (dynamic) ::mediaWorkers else null) { index ->
                        val feed = feeds[index]
                        val ladder = checkNotNull(offers[feed.label])
                        if (ladder.remainingMaster == null) commonLadders[index] else runInterruptible {
                            val expanded = expandAlternative(ladder)
                            val exact = exactHeights[feed.label]
                            if (exact == null) expanded else expanded.filter { it.format?.height == exact }
                        }
                    }
                    offersReady.accumulateAndGet(android.os.SystemClock.elapsedRealtime(), ::maxOf)
                }
            }
            val offersReadyMs = offersReady.get()
            val earlyAudio = ladders.getOrNull(clockIndex)?.audio
                ?: commonLadders.getOrNull(clockIndex)?.let(::startProgrammeAudio)
            var usedStartAudio = false
            val (selected, playlists, inits, probeIndexes, fittedWidth, fittedPositionMs) = loadFittingVod(commonLadders, preferredHeight, minimumHeight,
                positionMs, clockLabel, preferredHeights, ::mediaWorkers, ladders.mapNotNull { it.video },
                allowLocalCompatibleRung, exactHeights, incoming, overlapped, dynamic, ::overlapIncoming,
                wideAutoLabels - incumbentLabels, wideDecoderName, quickOnboards - exactHeights.keys, runningFrameRate,
                coldFitOnboards - exactHeights.keys - clockLabel, relayProbePosition,
                prerequisitePriority = relayIncoming.ifEmpty { incoming })
            val atlasSlots = if (expandReservedAtlas && reservedAtlasSlots == 2 && selected.size == 1)
                expandedArchiveReservation(productionContext, selected.single().format, inits.single().report) ?: reservedAtlasSlots
            else reservedAtlasSlots
            val videoReadyMs = android.os.SystemClock.elapsedRealtime()
            playlists.forEachIndexed { index, playlist ->
                val active = playlist.segments[probeIndexes[index]]
                require(!active.hasGapTag && active.initializationSegment != null) {
                    "Selected archive segment is a gap or has no CMAF initialization"
                }
                // Totals describe the whole race. The session checks aligned
                // transitions from the actual playback position before admission.
                if (!app.grandvisor.DiagnosticLogs.recording) return@forEachIndexed
                val gapCount = playlist.segments.count { it.hasGapTag }
                val discontinuityCount = playlist.segments.count { it.relativeDiscontinuitySequence != active.relativeDiscontinuitySequence }
                android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_PLAYLIST_BOUNDARIES " +
                    "feed=${selected[index].feed.label} probe=${probeIndexes[index]} segments=${playlist.segments.size} " +
                    "remoteGaps=$gapCount differentDiscontinuitySegments=$discontinuityCount " +
                    "period=${playlist.discontinuitySequence.toLong() + active.relativeDiscontinuitySequence} " +
                    "durationUs=${active.durationUs} verification=ALIGNED_PREFLIGHT_AND_LOAD")
            }
            val indexedOffers = selected.mapIndexed { index, offer -> index to offer }
            require(playlists.none { it.tags.any { tag -> tag.startsWith("#EXT-X-KEY:") && !tag.contains("METHOD=NONE") } }) {
                "HLS declares protection but the selected CMAF track is clear"
            }
            val clockPlaylist = playlists[clockIndex.coerceAtLeast(0)]
            // Resolve advertised URIs synchronously, without any network work.
            // The session can prove video while mandatory and optional audio
            // playlist checks run on bounded separate I/O lanes.
            val separateAudio = indexedOffers.associate { (index, offer) -> index to audioRendition(offer) }
            val startAudio = earlyAudio?.takeIf {
                selected.getOrNull(clockIndex)?.master === it.master && separateAudio[clockIndex] == it.uri &&
                    metadataScope() == it.network
            }
            if (startAudio == null) earlyAudio?.task?.cancel()
            val audioUris = indexedOffers.mapNotNull { (index, offer) ->
                val separate = separateAudio[index]
                // Silent video tiles need no audio rendition. Some HLS variants instead carry
                // audio in the same playlist; pass those to Media3's audio-only source.
                val muxed = offer.master?.muxedAudioFormat != null ||
                    inits[index].report.tracks.any { it.handler == "soun" } ||
                    offer.format?.codecs.orEmpty().split(',').any { it.trim().startsWith("mp4a") }
                val audio = separate ?: if (muxed) offer.uri else null
                android.util.Log.i("GrandVisorPlaybackOffer", "${offer.feed.label}: audio=${if (separate != null) "SEPARATE" else if (muxed) "MUXED_ADVERTISED" else "NOT_ADVERTISED"}")
                audio?.let { offer.feed.label to it }
            }.toMap()
            if (programmePlaylists != null) for ((index, offer) in indexedOffers) {
                if (!isPrimary(offer.feed.label)) continue
                programmePlaylists.prefer(offer.uri)
                separateAudio[index]?.let(programmePlaylists::prefer)
                offer.master?.subtitles.orEmpty().asSequence()
                    .filter { it.groupId == offer.subtitleGroupId }.mapNotNull { it.url }.take(4)
                    .forEach(programmePlaylists::prefer)
            }
            suspend fun stableAudio(index: Int, offer: Offer): Uri? {
                val separate = separateAudio[index]
                // Preserve the original mandatory primary-audio validation. For
                // alternate separate renditions, failed or uncertain inspection
                // only excludes the source from stable merging, not audio selection.
                var stable = false
                if (separate != null) {
                    val mandatory = commentary != null && offer.feed.label == clockLabel
                    val proof = offer.master?.let {
                        ArchiveProgrammeProofs.Request(separate.toString(), it, playlists[index], clockPlaylist,
                            if (mandatory) ArchiveProgrammeProofs.Kind.REQUIRED_AUDIO else ArchiveProgrammeProofs.Kind.AUDIO)
                    }
                    if (proof != null && programmeVerified(proof)) {
                        if (index == clockIndex) startAudio?.task?.cancel()
                        return separate
                    }
                    val audioPlaylist = try {
                        val early = if (startAudio != null && index == clockIndex && offer.master === startAudio.master && separate == startAudio.uri &&
                            startAudio.network == metadataScope()) startAudio.task.await()?.takeIf { startAudio.network == metadataScope() }
                        else null
                        if (early != null) usedStartAudio = true
                        early ?: (runInterruptible { parse(separate, offer.master) } as? HlsMediaPlaylist)
                            ?: throw PermanentCaptureException("Archive audio rendition is not a media playlist")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        coroutineContext.ensureActive()
                        if (mandatory) throw failure
                        android.util.Log.w("GrandVisorPlaybackOffer",
                            "ARCHIVE_AUDIO_STABLE_PROBE_FAILED type=${failure.javaClass.simpleName}")
                        null
                    }
                    if (audioPlaylist != null) {
                        val clock = playlists[index]
                        if (mandatory) require(audioPlaylist.hasEndTag && audioPlaylist.segments.isNotEmpty() &&
                            kotlin.math.abs(audioPlaylist.durationUs - clock.durationUs) <= clock.targetDurationUs &&
                            (!audioPlaylist.hasProgramDateTime || !clock.hasProgramDateTime ||
                                kotlin.math.abs(audioPlaylist.startTimeUs - clock.startTimeUs) <= 250_000L)) {
                            "Archive native audio and composed video timelines are incompatible"
                        }
                        stable = audioPlaylist.hasEndTag && audioPlaylist.segments.isNotEmpty() &&
                            audioPlaylist.segments.none { segment ->
                                segment.hasGapTag || segment.drmInitData != null ||
                                    segment.fullSegmentEncryptionKeyUri != null ||
                                    segment.initializationSegment?.fullSegmentEncryptionKeyUri != null ||
                                    segment.initializationSegment?.drmInitData != null
                            } && audioPlaylist.tags.none { it.startsWith("#EXT-X-KEY:") && !it.contains("METHOD=NONE") } &&
                            ArchiveAudioSelectionPlan.sameTimeline(
                                audioPlaylist.startTimeUs.takeIf { audioPlaylist.hasProgramDateTime },
                                clockPlaylist.startTimeUs.takeIf { clockPlaylist.hasProgramDateTime },
                                audioPlaylist.durationUs, clockPlaylist.durationUs)
                        if (stable && proof != null) rememberProgramme(proof,audioPlaylist)
                    }
                }
                return separate.takeIf { stable }
            }
            val audio = audioUris[clockLabel] ?: if (commentary == null) null else {
                // Let the ordinary authorized Media3 HLS path resolve the selected feed's
                // audio when the selected variant doesn't advertise a separate rendition.
                // This may have no audio; it must never reject otherwise compatible video.
                android.util.Log.i("GrandVisorPlaybackOffer", "$clockLabel: audio=ORIGINAL_OFFER_UNVERIFIED")
                Uri.parse(selected.first { it.feed.label == clockLabel }.feed.manifestUrl)
            }
            val selectableAudioUris = if (audio == null) audioUris else audioUris + (clockLabel to audio)
            val sidecarsStartedMs = android.os.SystemClock.elapsedRealtime()
            var session: HevcArchiveVodSession? = null
            val owned = selected.mapIndexed { i, offer -> HevcArchiveVodSession.Input(offer.feed.label, playlists[i], offer.format,
                inits[i].bytes.copyOf(), inits[i].report,
                requireNotNull(playlists[i].segments[probeIndexes[i]].initializationSegment)) }
            try {
                session = HevcArchiveVodSession(reader, owned, clockLabel, maximumOutputWidth = fittedWidth,
                    audioUri = audio, audioUris = selectableAudioUris,
                    offeredSourceDimensions = offeredSourceDimensions, compactTrialBaseline = compactTrialBaseline,
                    finiteReuse=finiteReuse, requireNativeOutput = productionContext != null,
                    preparedProgrammePlaylists = programmePlaylists, actionTrace = actionTrace,
                    reservedAtlasSlots = atlasSlots, fragmentNetworkScope = metadataScope,
                    progressiveAdaptiveDelivery = progressiveAdaptiveDelivery)
                // A seek cancels blocking capture, rather than waiting for
                // the obsolete probe to fetch and compose an entire group.
                val preparedSession = requireNotNull(session)
                programmeRecovery?.let(preparedSession::protectProgramme)
                // Production preflight uses Rust even with a retained old scene.
                productionContext?.let(preparedSession::enableColdProbe)
                productionContext?.let(preparedSession::configureNativeBudget)
                // This session reads shared source bytes before the player adopts it.
                // Start with the incumbent policy instead of trimming to the unknown tier.
                preparedSession.updateThermalStatus(initialThermalStatus)
                // Keep all previously selectable programmes, but do not wait
                // for every optional alternate's playlist before showing video.
                // Primary audio and primary CC are independently validated so
                // CC toggles on the current programme never require a restart.
                val required = setOf(clockLabel, primaryProgramme).filter { it in selectableAudioUris }.toSet()
                val requiredOffers = indexedOffers.filter { it.second.feed.label in required }
                val optionalOffers = indexedOffers.filter { it.second.feed.label in selectableAudioUris && it.second.feed.label !in required }
                    .associateBy { it.second.feed.label }
                suspend fun captions(index: Int, offer: Offer, workers: Int = 1): ArchiveCaptionSource? {
                    val early=startupText
                    if (early!=null && index==0) {
                        if (early.lane.offer === offer && early.lane.playlist === playlists[index] &&
                            clockPlaylist === playlists[index] && metadataScope()==early.network) {
                            val ready=early.task.await()
                            if (ready!=null && metadataScope()==early.network) return ready
                        } else early.task.cancel()
                    }
                    return archiveCaptionSource(offer, playlists[index], clockPlaylist, workers)
                }
                coroutineScope {
                    val stagedAudio = async {
                        val verified = mapArchiveFeedsBounded(requiredOffers, concurrency = 1) { (index, offer) ->
                            stableAudio(index, offer)
                        }.filterNotNull().toSet()
                        val readyMs = android.os.SystemClock.elapsedRealtime()
                        if (atlasSlots != null && selectableAudioUris[primaryProgramme] !in verified)
                            throw java.io.IOException("The programme audio clock cannot be retained in a fixed archive atlas")
                        // The cold successor's video proof observes validated audio immediately.
                        // Handoff still waits for the complete set of primary track offers.
                        preparedSession.installPreparedTracks(verified, emptyMap())
                        preparedSession.onStartupAudioPrepared()
                        verified to readyMs
                    }
                    val requiredTracks = async {
                        val captionTask = async {
                            val sources = mapArchiveFeedsBounded(requiredOffers, concurrency = 1) { (index, offer) ->
                                captions(index, offer, workers = 2)?.let { offer.feed.label to it }
                            }.filterNotNull().toMap()
                            sources to android.os.SystemClock.elapsedRealtime()
                        }
                        val (stableAudioUris, audioReadyMs) = stagedAudio.await()
                        val (captionSources, captionReadyMs) = captionTask.await()
                        preparedSession.installPreparedTracks(stableAudioUris, captionSources)
                        // This scope is owned by the session, not the disposable
                        // capture worker. It holds only exact authorized offers
                        // and playlist metadata; no source CMAF initialization.
                        preparedSession.discoverOptionalTracks(optionalOffers.keys.toList(), deferUntilPlayback = startupClock != null) { label ->
                            val (index, offer) = optionalOffers.getValue(label)
                            HevcArchiveVodSession.ProgrammeOffer(stableAudio(index, offer), captions(index, offer))
                        }
                        android.util.Log.i("GrandVisorPlaybackOffer", "ARCHIVE_AUDIO_STABLE_ELIGIBLE primary=${stableAudioUris.size} optional=${optionalOffers.size}")
                        audioReadyMs to captionReadyMs
                    }
                    // Manifests, init segments and required-sidecar discovery can take
                    // seconds. Read the still-playing owner's clock only now, before
                    // selecting the first media group, not at the UI request.
                    val observedClock=startupClock?.invoke()
                    val probePosition=observedClock?.positionMs?:fittedPositionMs
                    val probeStartedMs = android.os.SystemClock.elapsedRealtime()
                    if (observedClock?.upcomingCameraChange == true && preparedSession.adaptiveVideoEligible) {
                        preparedSession.prepareMovingCamera(observedClock, startupClock) { lane, target ->
                            priorFlight.get()?.takeIf { it.lane.offer == selected[lane] &&
                                it.lane.playlist === playlists[lane] && it.target == target && it.task.isActive
                            }?.let { return@prepareMovingCamera it.task }
                            val exact = LoadedVod(selected[lane], playlists[lane], inits[lane])
                            val digest = ClearCompositionCertificates.digest(inits[lane].bytes)
                            overlapOwner.launch {
                                try {
                                    val task = coroutineContext[kotlinx.coroutines.Job]
                                    runInterruptible(Dispatchers.IO) {
                                        readEarlyCamera(exact, target, lane, digest,
                                            selectedRetentionContext = productionContext.takeUnless { speculativeMetadata }, admitted = {
                                            task?.isActive == true && preparedSession.recoveryThermalRoom &&
                                                app.grandvisor.MediaOriginRecovery.programmeReads.get() == 0
                                        })
                                    }
                                } catch (cancel: CancellationException) { throw cancel }
                                catch (failure: Exception) {
                                    if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                        "A7_PRIOR stage=DECLINED cause=${failure.javaClass.simpleName}")
                                }
                            }.also { earlyReads.add(it) }
                        }
                    } else runInterruptible(Dispatchers.IO) { preparedSession.prepare(probePosition,observedClock) }
                    synchronized(waiting) {
                        cameraRefillWait?.cancel()
                        earlyReads.forEach { it.cancel() }
                        waiting.clear()
                    }
                    programmeTask.get()?.cancel()
                    val probeReadyMs = android.os.SystemClock.elapsedRealtime()
                    // Optional catch-up shares the existing bounded prefetch lane
                    // and overlaps remaining sidecar work; it never blocks preflight.
                    // A moving probe just revalidated the clock at the end of
                    // prepare(). It cannot warm again. Avoid another trip to
                    // Main before the handoff does its own fresh validation.
                    if (preparedSession.preparedMovingCameraGroup == null) {
                        startupClock?.invoke()?.let { clock ->
                            if (clock.advancing) preparedSession.startStartupWarmup(clock)
                        }
                    }
                    val (audioReadyMs, captionReadyMs) = requiredTracks.await()
                    coroutineContext.ensureActive()
                    val preparedMs = android.os.SystemClock.elapsedRealtime()
                    android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_STARTUP_PHASES feeds=${feeds.size} " +
                        "offersMs=${offersReadyMs - prepareStartedMs} videoInitMs=${videoReadyMs - offersReadyMs} " +
                        "audioMs=${audioReadyMs - sidecarsStartedMs} captionsMs=${captionReadyMs - sidecarsStartedMs} " +
                        "probeMs=${probeReadyMs - probeStartedMs} relayProbeAdvanceMs=${if (relayProbePosition != null) fittedPositionMs - positionMs else 0L} " +
                        "totalMs=${preparedMs - prepareStartedMs} overlap=true startupWorkers=$startupWorkers optionalPending=${optionalOffers.keys.count(preparedSession::programmePending)} earlyAudio=$usedStartAudio")
                }
                coroutineContext.ensureActive()
                // Commit remaining entries only after full composition proof.
                // A completed, independent replay lane may already have shared
                // its validated prerequisites with a newer camera edit.
                publishFiniteMetadata(selection = selected)
                acquired = session
                session
            } catch (error: Throwable) {
                val retirement = ArchiveRetirementSteps(error)
                val failedSession = session
                if (failedSession != null) retirement.run { failedSession.close() }
                else owned.forEach { input -> retirement.run { input.initialization.fill(0) } }
                retirement.finish()
                throw error // primary failure, even if cleanup itself failed
            }
        } } catch (error: Throwable) {
            // withContext may cancel while dispatching the resource back to the caller.
            // An advertised HEVC sibling can still fail geometry, init or
            // cadence checks. Preserve the proven ordinary AVC route without
            // accepting a failed sibling or converting cancellation to success.
            val ordinary = if (error is PermanentCaptureException && error !is AvcOnlyHlsOffer)
                feeds.firstOrNull { feed ->
                    feed.alternativeManifestUrls.isNotEmpty() && offers[feed.label]?.let {
                        it.request == feed && it.variants.first().feed.manifestUrl in feed.alternativeManifestUrls
                    } == true
                } else null
            val primary = if (ordinary == null) error else AvcOnlyHlsOffer(ordinary).apply { initCause(error) }
            val retirement = ArchiveRetirementSteps(primary)
            retirement.run { acquired?.close() }
            retirement.run { programmePlaylists?.close() }
            retirement.finish()
            throw error
        }
    }

    private data class LoadedVod(val offer:Offer, val playlist:HlsMediaPlaylist, val sharedInit:Init?)

    private class CameraMap(val network: Any, val digest: String, val report: CmafBoxInspector.Report)

    // Do not retain initialization bytes across a possible geometry retry.
    private fun cameraMap(init: Init, digest: String): CameraMap? {
        val network = init.reuseNetworkScope ?: return null
        if (!init.exactResponse || init.report.tracks.any { it.encrypted } ||
            init.report.tracks.singleOrNull { it.handler == "vide" }?.hevcConfiguration == null) return null
        return CameraMap(network, digest, init.report)
    }

    /** One clear, bounded response on the incumbent programme's actual
     * timeline. It may enter the existing flight/cache, never the decoder.
     * The final fitter still reconstructs every key and proves the bytes. */
    private fun readEarlyCamera(lane: LoadedVod, target: PickerMediaWindow, index: Int, digest: String?,
                                replay: FiniteArchiveMetadataReuse.Scope? = null,
                                pending: ArchiveCameraInit<CameraMap>? = null,
                                programme: Boolean = false,
                                coldProgramme: Boolean = false,
                                afterReservation: (() -> Unit)? = null,
                                spareRead: () -> Boolean = { false },
                                bodyAdmission: (() -> Boolean)? = null,
                                selectedRetentionContext: android.content.Context? = null,
                                a13Owner: Any? = null,
                                admitted: () -> Boolean = { true }) {
        val reuse = replay ?: finiteReuse ?: return
        val playlist = lane.playlist
        val network = metadataScope() ?: return
        val ticket = reuse.fragmentTicket() ?: return
        val budget = reuse.pickerBudget()
        val flights = reuse.activeTransfers() ?: return
        val height = lane.offer.format?.height ?: return
        val master = lane.offer.master ?: return
        val known = if (pending == null) cameraMap(lane.sharedInit ?: return, digest ?: return) ?: return else null
        if (height <= 0 || known != null && known.network != network ||
            !playlist.hasProgramDateTime || !playlist.hasEndTag || playlist.protectionSchemes != null ||
            master.sessionKeyDrmInitData.isNotEmpty() ||
            master.tags.any { it.startsWith("#EXT-X-SESSION-KEY:") } ||
            playlist.tags.any { it.startsWith("#EXT-X-SESSION-KEY:") ||
                it.startsWith("#EXT-X-KEY:") && it != "#EXT-X-KEY:METHOD=NONE" }) return
        val number = indexedStarts(playlist, playlist.startTimeUs).lastAtOrBefore(target.programmeStartUs)
        val segment = playlist.segments.getOrNull(number) ?: return
        val map = segment.initializationSegment ?: return
        if (segment.hasGapTag || segment.fullSegmentEncryptionKeyUri != null || segment.drmInitData != null ||
            map.drmInitData != null || map.fullSegmentEncryptionKeyUri != null || segment.durationUs <= 0L ||
            playlist.startTimeUs + segment.relativeStartTimeUs != target.programmeStartUs ||
            segment.durationUs != target.durationUs) return
        val limit = app.grandvisor.PickerWarmSelectionPolicy.videoLimit(height)
        if (segment.byteRangeLength > limit || budget < limit * 2L) return
        val uri = UriUtil.resolveToUri(playlist.baseUri, segment.url)
        val resource = FiniteArchiveMetadataReuse.CameraBody(uri.toString(), segment.byteRangeOffset,
            segment.byteRangeLength, segment.relativeStartTimeUs, segment.durationUs,
            playlist.discontinuitySequence + segment.relativeDiscontinuitySequence)
        fun current() = !Thread.currentThread().isInterrupted && admitted() && network == metadataScope() &&
            reuse.activeTransfers() === flights && reuse.fragmentTicket() == ticket
        fun canOpen() = current() && bodyAdmission?.invoke() != false &&
            (app.grandvisor.MediaOriginRecovery.programmeReads.get() == 0 || spareRead())
        if (!canOpen()) return
        val estimate = app.grandvisor.PickerWarmSelectionPolicy.earlyBytes(
            segment.byteRangeLength, lane.offer.format.bitrate, segment.durationUs, limit)
        val binding = pending ?: ArchiveCameraInit<CameraMap>().apply { resolve(known) }
        val reservation = reuse.reserveCameraBody(resource, ticket, network, estimate, known?.let { resource.key(it.digest) }, a13Owner)
            ?: return
        try {
            if (!current() || (programme && !flights.vacantForTrial(resource)) || !binding.attach { init ->
                    val key = resource.key(init.digest)
                    if (init.network != network || !current() || reuse.hasFragments(listOf(key), budget, network)) null
                    else flights.publish(ArchiveFragmentFlights.Key(key, network, lane.offer.feed.label, target.programmeStartUs),
                        coldProgramme = coldProgramme)
                }) return
            afterReservation?.invoke()
            // Registration may run while a programme refill takes the last
            // spare slot. Do not turn an earlier admission into a new open.
            if (!canOpen()) return
            val read = actionTrace?.switchTiming?.Read(A4SwitchTiming.Role.VIDEO, number, index, 0L)
            if (read != null) read.history = reuse.bodyHistory(resource)
            val response = reader.read(uri, limit, segment.byteRangeOffset, segment.byteRangeLength,
                speculative = true, cacheMetadata = true, validateClearFraming = true, trackClearMemory = true,
                progressive = binding.prefixObserver(),
                recoveryPriority = app.grandvisor.OriginRecoveryPriority.PREPARATION, switchRead = read)
            try {
                if (!current() || response.uri != uri) return
                val (init, publisher) = binding.await() ?: return
                if (!current() || init.network != network) return
                val key = resource.key(init.digest)
                val body = response.bytes
                val proof = HevcClearCmafGridComposer.InspectedMedia.inspect(body, init.report)
                    .reportFor(body, init.report)
                val f = proof.fragments.singleOrNull() ?: return
                if (proof.errors.isNotEmpty() || proof.tracks.any { it.encrypted } ||
                    f.sampleEncryptionBoxPresent || f.sampleAuxiliarySizesPresent || f.sampleAuxiliaryOffsetsPresent ||
                    f.sampleGroupEncryptionPresent || !f.timingComplete ||
                    f.sampleTimings.firstOrNull()?.sampleFlags?.let { it and 0x10000L == 0L } != true ||
                    !current()) return
                val expiry = if (response.metadataTtlMs > 0L) response.metadataExpiresAtMs else response.clearMediaUntilMs
                val early = FiniteArchiveMetadataReuse.EarlyInput(ticket, body.size,
                    a13Owner = a13Owner, programmeStartUs = target.programmeStartUs.takeIf { a13Owner != null })
                val stored = publishEarlyCameraBeforeExpiry(expiry, android.os.SystemClock::elapsedRealtime,
                    ::current, store = { remaining ->
                        read?.published(early)
                        fun store(capacity: Long) = reuse.rememberReplayFragment(key, body, remaining, capacity,
                            ticket, network, optional = true, expiresAtMs = expiry, early = early, programme = programme)
                        if (store(budget)) true else {
                            val headroom = selectedRetentionContext?.takeIf { !programme && current() }
                                ?.let { runCatching { NativeStitchingDeviceBudget.sample(it) }.getOrNull() }
                            if (headroom == null || NativeStitchingDeviceBudget.observePressure(headroom) ||
                                !current() || android.os.SystemClock.elapsedRealtime() >= expiry) false
                            else reuse.selectedEarlyCameraBudget(key,body.size,budget,ticket,headroom)?.let {
                                current() && store(it)
                            } == true
                        }
                    }, publish = { publisher.finish(body, response.metadataFreshness, network, early, expiry) }) ?: return
                if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                    "CAMERA_EARLY_INPUT lane=$index group=$number bytes=${body.size} stored=$stored parallelInit=${pending != null} programme=$programme")
            } finally {
                binding.close()
                response.bytes.fill(0)
                response.closeCharge()
            }
        } finally {
            binding.close()
            reservation.close()
        }
    }

    private fun loadVodPlaylistAndSharedInit(
        offer: Offer, beforeInit: ((LoadedVod) -> ArchiveCameraInit<CameraMap>?)? = null
    ): LoadedVod {
        val playlist = loadMedia(offer)
        val first = playlist.segments.firstOrNull()
        val map = first?.initializationSegment
        // Build 919: up to 3.1s in playlist/init stage. Only overlap
        // an identical, clear-declared map that every segment uses.
        // The later selected-segment validation and CMAF proof stay mandatory.
        if (playlist.hasEndTag && first != null && map != null &&
            playlist.segments.all { segment ->
                val init = segment.initializationSegment
                !segment.hasGapTag && segment.fullSegmentEncryptionKeyUri == null &&
                    segment.drmInitData == null && init != null &&
                    init.fullSegmentEncryptionKeyUri == null && init.drmInitData == null &&
                    init.url == map.url && init.byteRangeOffset == map.byteRangeOffset &&
                    init.byteRangeLength == map.byteRangeLength
            }) {
            val pending = beforeInit?.invoke(LoadedVod(offer, playlist, null))
            val shared = try {
                loadInit(offer, playlist, first).also { init ->
                    if (pending != null) pending.resolve(cameraMap(init, ClearCompositionCertificates.digest(init.bytes)))
                }
            } catch (failure: Throwable) {
                pending?.resolve(null)
                throw failure
            }
            if (editingReplay) retainEditLane(offer,playlist,shared)
            android.util.Log.i("PitwallArchive", "ARCHIVE_VOD_EXACT_INIT_OVERLAP")
            return LoadedVod(offer,playlist,shared)
        }
        return LoadedVod(offer,playlist,null)
    }

    /**
     * A later edit can supersede the batch while another camera, sidecar
     * or group is pending. Keep just this completed clear finite lane using
     * the same prerequisites as picker warming. No media samples, playback
     * acceptance or candidate handoff are inferred by this operation.
     */
    private fun retainEditLane(offer: Offer, playlist: HlsMediaPlaylist, init: Init) {
        val reuse = finiteReuse ?: return
        val network = metadataScope() ?: return
        val master = offer.master ?: return
        val format = offer.format ?: return
        if (init.reuseNetworkScope != network || init.report.tracks.any { it.encrypted } ||
            playlist.protectionSchemes != null || master.sessionKeyDrmInitData.isNotEmpty()) return
        val size = init.report.tracks.singleOrNull { it.handler == "vide" }
            ?.hevcConfiguration?.sps?.singleOrNull() ?: return
        if (size.displayWidth != format.width || size.displayHeight != format.height) return
        fun publish(key: FiniteArchiveMetadataReuse.PlaylistKey, value: HlsPlaylist): Boolean {
            val completed = synchronized(pendingFiniteMetadata) {
                val item = pendingFiniteMetadata[key] ?: return false
                if (item.playlist !== value || item.rawScope != network) return false
                pendingFiniteMetadata.remove(key)
                item
            }
            return try {
                if (metadataScope() != network) false else reuse.rememberPlaylistUntil(
                    key,value,completed.expires,false,completed.raw.takeUnless { completed.snapshot },network)
            } finally { completed.raw.fill(0) }
        }
        val mediaSaved = publish(FiniteArchiveMetadataReuse.PlaylistKey(offer.uri.toString(),master),playlist)
        val parentSaved = publish(FiniteArchiveMetadataReuse.PlaylistKey(offer.feed.manifestUrl,null),master)
        if (!init.publishedForEdit && init.reuseExpiresMs > 0L && metadataScope() == network)
            init.publishedForEdit = reuse.rememberInitUntil(FiniteArchiveMetadataReuse.InitKey(
                init.uri.toString(),init.offset,init.length),init.bytes,init.reuseExpiresMs,false,network)
        if (app.grandvisor.DiagnosticLogs.recording && (mediaSaved || parentSaved || init.publishedForEdit))
            android.util.Log.i("PitwallPlayback","CAMERA_LANE_READY master=$parentSaved variant=$mediaSaved init=${init.publishedForEdit}")
    }

    // Preserve the exact segment used for the admitted init, including
    // after a rejected rendition has forced another selection attempt.
    private data class FittedVod(
        val offers: List<Offer>, val playlists: List<HlsMediaPlaylist>,
        val initializations: List<Init>, val probes: List<Int>, val fittedWidth: Int,
        val positionMs: Long,
    )

    private suspend fun loadFittingVod(
        perFeed: List<List<Offer>>, preferredHeight: Int, minimumHeight: Int,
        initialPositionMs: Long, clockLabel: String,
        preferredHeights: Map<String, Int> = emptyMap(),
        mediaWorkers: suspend () -> Int,
        preparedIndividual: List<LoadedVod>,
        allowLocalCompatibleRung: Boolean,
        exactHeights: Map<String, Int>,
        incoming: Set<Int>,
        overlapped: Map<String,LoadedVod>,
        dynamic: Boolean,
        onSelectedLaneReady: (LoadedVod?, java.util.concurrent.atomic.AtomicInteger, Int) -> ArchiveCameraInit<CameraMap>?,
        wideAutoLabels: Set<String>,
        wideDecoderName: String?,
        quickOnboards: Set<String>,
        runningFrameRate: Double?,
        coldFitOnboards: Set<String>,
        relayProbePosition: (suspend () -> Long)?,
        prerequisitePriority: Set<Int>,
    ): FittedVod {
        var offers = perFeed
        var firstFit = true
        val independent = preparedIndividual.isNotEmpty()
        var individual = preparedIndividual
        var triedWideRung = false
        var retriedInitialOffer = false
        val manualHeight = preferredHeights.values.distinct().singleOrNull()?.takeIf { it > 0 }
        while (true) {
            val selected = if (independent) individual.map { it.offer }
                else chooseCommon(offers, preferredHeight, perFeed.size, minimumHeight, manualHeight, allowLocalCompatibleRung)
            val loaded = if (independent) individual else {
                val workers = mediaWorkers()
                val remaining = java.util.concurrent.atomic.AtomicInteger(selected.size)
                mapArchiveFeedsBounded(selected, concurrency = workers, priority = prerequisitePriority, refreshLimit = if (dynamic) mediaWorkers else null) { offer ->
                    val resident = overlapped[offer.feed.label]?.takeIf { it.offer === offer }
                    val lane = resident ?: runInterruptible {
                        loadVodPlaylistAndSharedInit(offer) {
                            if (firstFit) onSelectedLaneReady(it, remaining, workers) else null
                        }
                    }
                    remaining.decrementAndGet()
                    // Only first-fit lanes can spend the available read slots.
                    if (firstFit) onSelectedLaneReady(null, remaining, workers)
                    lane
                }
            }
            firstFit = false
            val playlists = loaded.map { it.playlist }
            // A live or still-finalizing feed is not a malformed finite replay.
            // Preserve the finite contract; hand off only after the exact
            // selected authorized playlists have actually been inspected.
            playlists.forEachIndexed { index, playlist ->
                android.util.Log.i("GrandVisorSingleDecoder", "HLS_PLAYLIST_ADMISSION feed=${selected[index].feed.label} " +
                    "endTag=${playlist.hasEndTag} segments=${playlist.segments.size} " +
                    "hasPdt=${playlist.hasProgramDateTime} type=${playlist.playlistType} " +
                    "mediaSequence=${playlist.mediaSequence} durationUs=${playlist.durationUs}")
            }
            if (playlists.any { it.segments.isEmpty() }) {
                if (playlists.any { it.hasEndTag && it.segments.isEmpty() })
                    throw PermanentCaptureException("A selected replay playlist ended without media segments")
                throw ArchivePlaylistPending("A selected feed has not published media segments yet")
            }
            if (playlists.any { !it.hasEndTag }) throw GrowingArchiveBackendRequired()
            loaded.forEach { media ->
                require(media.sharedInit!=null || media.playlist.segments.none { it.fullSegmentEncryptionKeyUri != null || it.initializationSegment?.fullSegmentEncryptionKeyUri != null }) {
                    "HLS AES-128 full-segment encryption is unsupported; no key is requested"
                }
            }
            // The active receiver can advance across a group while its successor
            // loads playlists. Use one position for both map and sample validation.
            val positionMs = relayProbePosition?.invoke() ?: initialPositionMs
            val probes = probeSegmentIndexes(selected, playlists, positionMs, clockLabel)
            // Shared was proven against every segment of this exact playlist.
            // Rotating maps still resolve at the selected probe as before.
            val inits = if (loaded.all { it.sharedInit!=null }) loaded.map { checkNotNull(it.sharedInit) }
            else mapArchiveFeedsBounded(selected.indices.toList(),concurrency=mediaWorkers(),priority=prerequisitePriority, refreshLimit = if (dynamic) mediaWorkers else null) { i ->
                loaded[i].sharedInit ?: runInterruptible { loadInit(selected[i], playlists[i], playlists[i].segments[probes[i]]) }
            }
            val tracks = inits.map { it.report.tracks.singleOrNull { track -> track.handler == "vide" }
                ?: throw PermanentCaptureException("HLS archive must contain one video track") }
            if (tracks.any { it.encrypted }) throw ProtectedArchiveBackendRequired()
            val sizes = tracks.map { track ->
                track.hevcConfiguration?.sps?.singleOrNull()
                    ?: throw PermanentCaptureException("No compatible HEVC CMAF representation")
            }
            for ((index, size) in sizes.withIndex()) {
                val label = selected[index].feed.label
                val requested = exactHeights[label] ?: continue
                if (size.displayHeight != requested)
                    throw PermanentCaptureException("Selected ${requested}p does not match the actual ${size.displayHeight}p picture for $label")
            }
            require(sizes.all { it.displayHeight >= minimumHeight }) {
                "Requested at least ${minimumHeight}p per feed; the actual HEVC pictures are smaller."
            }
            val selectionContext = coroutineContext
            fun fitsMixed(selected: List<Offer>, tracks: List<CmafBoxInspector.TrackMetadata>): Boolean {
                val rates = selected.map { it.format?.frameRate?.takeIf { rate -> rate.isFinite() && rate > 0f } }
                val declaredRate = rates.filterNotNull().maxOrNull()?.takeIf { rates.none { it == null } }
                // While choosing a temporary low rendition, reject a shape that the current
                // decoder cannot run at the observed programme rate. This must happen
                // before fetching the probe group. Keep final measured checks unchanged.
                // A retry must satisfy the same running decoder. In particular
                // it cannot escape a rejected size/rate by changing variants.
                val previewRate = if (quickOnboards.isNotEmpty())
                    runningFrameRate ?: declaredRate?.toDouble() else null
                return HevcMixedArchiveAtlasPlan.choose(tracks.map { track ->
                    val hvc = requireNotNull(track.hevcConfiguration)
                    HevcMixedArchiveAtlasPlan.Source(hvc.vps.single(), hvc.sps.single(), hvc.pps.single())
                }, maximumOutputWidth, HevcArchiveAtlasPlan.MAX_CODED_HEIGHT,
                    checkCancelled = { selectionContext.ensureActive() },
                    outputEligible = { w, h ->
                        (previewRate == null || HevcArchiveDecoderCapability.supportsClearAtlas(
                            w, h, previewRate, wideDecoderName)) &&
                            (perFeed.size <= 8 || wideDecoderName == null || declaredRate == null ||
                                HevcArchiveDecoderCapability.supportsExactClearAtlas(wideDecoderName, w, h,
                                    declaredRate.toDouble(), requireNotNull(tracks.first().hevcConfiguration).sps.single()))
                    }) != null
            }
            val fits = if (independent) fitsMixed(selected, tracks) else sizes.all { shape ->
                HevcArchiveAtlasPlan.chooseUniform(perFeed.size, shape.width, shape.height, shape.ctbSize, maximumOutputWidth, HevcArchiveAtlasPlan.MAX_CODED_HEIGHT) != null
            }
            val withinLocalCap=!allowLocalCompatibleRung||manualHeight==null||sizes.all{it.displayHeight<=manualHeight}
            val first = sizes.first()
            val speed = tvReplaySpeed
            val fittedWidth = if (fits && withinLocalCap && speed != null && !independent &&
                sizes.all { it.width==first.width && it.height==first.height && it.ctbSize==first.ctbSize }) {
                // Inspect real codec padding before downloading the probe group.
                // F1 replays commonly omit the 50 Hz rate in their master.
                // The completed session still checks the measured output rate.
                val fps = (selected.mapNotNull { it.format?.frameRate?.takeIf { rate ->
                    rate.isFinite() && rate > 0f } }.maxOrNull() ?: 50f).toDouble() * speed
                HevcArchiveAtlasPlan.televisionWidth(perFeed.size,first.width,first.height,first.ctbSize,
                    maximumOutputWidth) { width,height ->
                    val ok = HevcArchiveDecoderCapability.supportsClearAtlas(width,height,fps)
                    if (app.grandvisor.DiagnosticLogs.recording)
                        android.util.Log.i("GrandVisorSingleDecoder",
                            "TV_ATLAS_CHECK feeds=${perFeed.size} source=${first.displayHeight} coded=${width}x$height fps=$fps supported=$ok")
                    ok
                }
            } else maximumOutputWidth
            // A low-resolution crop may use as much coded space as 540p.
            // Never retry a rejected shape at a larger advertised size.
            val clockRate = runningFrameRate?.toFloat()
                ?: selected.firstOrNull { it.feed.label == clockLabel }?.format?.frameRate
            val conflicting = if (clockRate == null || clockRate <= 0f) emptySet() else
                selected.filter { offer ->
                    offer.feed.label in quickOnboards && offer.format?.frameRate?.let {
                        it > 0f && kotlin.math.abs(it - clockRate) > 0.001f
                    } == true
                }.mapTo(mutableSetOf()) { it.feed.label }
            // Quick onboards with a running clock are additions to an
            // adaptive graph. Don't discard a fitting 540p lane because of
            // a transition many laps away (#199). Fixed graph and relay
            // preflight, per-group checks and decoder admission still apply.
            val clockIndex = selected.indexOfFirst { it.feed.label == clockLabel }
            fun needsAlternate(playlist: HlsMediaPlaylist, start: Int): Boolean {
                val reference = playlists[clockIndex].segments
                val first = probes[clockIndex]
                val lane = playlist.segments
                return FiniteCameraTimeline.periodMismatch(
                    minOf(lane.size-start,reference.size-first),
                    adaptive = runningFrameRate != null && runningFrameRate > 0,
                    startUs = { reference[first+it].relativeStartTimeUs },
                    clockPeriod = { reference[first+it].relativeDiscontinuitySequence },
                    cameraPeriod = { lane[start+it].relativeDiscontinuitySequence },
                )
            }
            val alternate = if (independent && !retriedInitialOffer && clockIndex >= 0 &&
                quickOnboards.isNotEmpty() && conflicting.isEmpty() && fits && fittedWidth != null && withinLocalCap) {
                incoming.mapNotNull { index ->
                    val offer = selected[index]
                    if (index == clockIndex || offer.feed.label !in quickOnboards ||
                        offer.feed.label in exactHeights) return@mapNotNull null
                    if (!needsAlternate(playlists[index],probes[index])) return@mapNotNull null
                    val ceiling = minOf(540, preferredHeights[offer.feed.label]?.takeIf { it > 0 } ?: preferredHeight)
                    val other = perFeed[index].filter { entry ->
                        val fps = entry.format?.frameRate ?: -1f
                        entry.uri != offer.uri && (entry.format?.height ?: -1) in minimumHeight..ceiling &&
                            (clockRate == null || clockRate <= 0f || fps <= 0f || kotlin.math.abs(fps-clockRate) <= 0.001f)
                    }.maxByOrNull { it.format?.height ?: 0 }
                    other?.let { index to it }
                }
            } else emptyList()
            if (alternate.isNotEmpty()) {
                // A discontinuity probe is optional. It must never replace the
                // incumbent map (or wipe the LoadedVod bytes) while evaluating
                // an unrelated rendition of the same driver.
                val original = FittedVod(selected, playlists, inits, probes, requireNotNull(fittedWidth), positionMs)
                val scope = metadataScope()
                val ticket = finiteReuse?.fragmentTicket()
                if (finiteReuse != null && (scope == null || ticket == null)) return original
                fun requireCurrentProbe() {
                    selectionContext.ensureActive()
                    if (scope != metadataScope() || ticket != finiteReuse?.fragmentTicket())
                        throw CancellationException("Alternate rendition owner changed")
                }
                val limit = if (nativeContext == null) 8L * 1024 * 1024 else
                    NativeStitchingDeviceBudget.sample(nativeContext)?.let { SpeculativeMemoryAdmission.limit(it) } ?: 0L
                val held = arrayOfNulls<AutoCloseable>(selected.size)
                val candidates = arrayOfNulls<Init>(selected.size)
                try {
                    val replacements = mapArchiveFeedsBounded(alternate, concurrency = mediaWorkers(),
                        refreshLimit = if (dynamic) mediaWorkers else null) { (index, offer) ->
                        runInterruptible {
                            try {
                                val playlist = loadMedia(offer)
                                if (!playlist.hasEndTag || playlist.segments.isEmpty() ||
                                    playlist.hasProgramDateTime != playlists[index].hasProgramDateTime ||
                                    playlist.protectionSchemes != null || playlist.tags.any {
                                        it.startsWith("#EXT-X-KEY:") && !it.contains("METHOD=NONE")
                                    }) return@runInterruptible null
                                val start = probeSegmentIndexes(selected, playlists.mapIndexed { i, existing ->
                                    if (i == index) playlist else existing
                                },positionMs,clockLabel)[index]
                                val count = playlist.segments.size-start
                                if (count < playlists[index].segments.size-probes[index] || needsAlternate(playlist,start))
                                    return@runInterruptible null
                                val candidateMap = playlist.segments[start].initializationSegment
                                    ?: return@runInterruptible null
                                // A different rendition claiming the very same map and
                                // range cannot establish new dimensions by reopening it.
                                // Reject this optional probe before touching the active init.
                                val activeMap = inits[index]
                                if (activeMap.uri == UriUtil.resolveToUri(playlist.baseUri, candidateMap.url) &&
                                    activeMap.offset == candidateMap.byteRangeOffset &&
                                    activeMap.length == candidateMap.byteRangeLength &&
                                    offer.format?.height != selected[index].format?.height)
                                    return@runInterruptible null
                                val reference = playlists[clockIndex].segments
                                val first = probes[clockIndex]
                                val span = minOf(count,reference.size-first)
                                val last = if (runningFrameRate != null && runningFrameRate > 0)
                                    FiniteCameraTimeline.guardLast(0,span) { reference[first+it].relativeStartTimeUs }
                                    else span-1
                                for (offset in 0..last) {
                                    val segment = playlist.segments[start+offset]
                                    val clock = reference[first+offset]
                                    val map = segment.initializationSegment ?: return@runInterruptible null
                                    if (map.url != candidateMap.url || map.byteRangeOffset != candidateMap.byteRangeOffset ||
                                        map.byteRangeLength != candidateMap.byteRangeLength ||
                                        segment.fullSegmentEncryptionKeyUri != null || segment.drmInitData != null ||
                                        map.fullSegmentEncryptionKeyUri != null || map.drmInitData != null ||
                                        FiniteCameraTimeline.conflict(clock.relativeDiscontinuitySequence,
                                            reference[first].relativeDiscontinuitySequence,segment.relativeDiscontinuitySequence,
                                            playlist.segments[start].relativeDiscontinuitySequence,clock.durationUs,
                                            segment.durationUs,segment.hasGapTag,segment.initializationSegment!=null)!=null)
                                        return@runInterruptible null
                                }
                                requireCurrentProbe()
                                held[index] = SpeculativeMemoryAdmission.process.tryReserve(MAX_INIT_BYTES.toLong(),limit)
                                    ?: return@runInterruptible null
                                val init = try {
                                    loadInit(offer,playlist,playlist.segments[start],stageOnly=true)
                                } catch (_: IllegalArgumentException) {
                                    // A truncated ISO-BMFF box is an invalid optional candidate.
                                    return@runInterruptible null
                                }
                                candidates[index] = init
                                val track = init.report.tracks.singleOrNull { it.handler=="vide" }
                                val config = track?.hevcConfiguration
                                val size = config?.sps?.singleOrNull()
                                if (track == null || track.encrypted || config == null || config.vps.size != 1 ||
                                    config.pps.size != 1 || config.parameterSetErrors.isNotEmpty() || size == null ||
                                    size.displayHeight != offer.format?.height || size.displayWidth != offer.format?.width ||
                                    size.displayHeight < minimumHeight || !init.exactResponse ||
                                    init.reuseNetworkScope != scope || scope != metadataScope()) return@runInterruptible null
                                index to LoadedVod(offer,playlist,init)
                            } catch (e: java.io.IOException) {
                                if (Thread.currentThread().isInterrupted || e is java.io.InterruptedIOException &&
                                    e !is java.net.SocketTimeoutException) throw e
                                null
                            }
                        }
                    }.filterNotNull().toMap()
                    requireCurrentProbe()
                    if (replacements.isEmpty()) return original
                    val offersNext = selected.mapIndexed { i, old -> replacements[i]?.offer ?: old }
                    val listsNext = playlists.mapIndexed { i, old -> replacements[i]?.playlist ?: old }
                    val initsNext = inits.mapIndexed { i, old -> replacements[i]?.sharedInit ?: old }
                    val tracksNext = initsNext.map { it.report.tracks.single { track -> track.handler=="vide" } }
                    if (!fitsMixed(offersNext,tracksNext)) return original
                    val probesNext = probeSegmentIndexes(offersNext,listsNext,positionMs,clockLabel)
                    requireCurrentProbe()
                    // No partial adoption if a concurrent reset or another
                    // capture replaced even one incumbent during the reads.
                    synchronized(initializations) {
                        requireCurrentProbe()
                        if (selected.indices.any { initializations[selected[it].feed.label] !== inits[it] })
                            throw CancellationException("Alternate initialization owner changed")
                        for ((index, replacement) in replacements) {
                            initializations[replacement.offer.feed.label] = initsNext[index]
                            candidates[index] = null
                        }
                    }
                    replacements.keys.forEach { inits[it].bytes.fill(0) }
                    android.util.Log.i("GrandVisorSingleDecoder",
                        "CAMERA_PERIOD_ALTERNATE count=${replacements.size} inspected=${alternate.size}")
                    return FittedVod(offersNext,listsNext,initsNext,probesNext,fittedWidth,positionMs)
                } finally {
                    candidates.forEach { it?.bytes?.fill(0) }
                    held.forEach { it?.close() }
                }
            }
            if (fits && withinLocalCap && fittedWidth != null && conflicting.isEmpty())
                return FittedVod(selected, playlists, inits, probes, fittedWidth, positionMs)
            if (independent && quickOnboards.isNotEmpty() && !retriedInitialOffer) {
                retriedInitialOffer = true
                val retry = selected.mapIndexedNotNull { index, offer ->
                    if (offer.feed.label !in quickOnboards || offer.feed.label in exactHeights || index == clockIndex ||
                        conflicting.isNotEmpty() && offer.feed.label !in conflicting) return@mapIndexedNotNull null
                    val height = sizes[index].displayHeight
                    val ceiling = minOf(540, preferredHeights[offer.feed.label]?.takeIf { it > 0 } ?: preferredHeight,
                        if (fits) height else height - 1)
                    val alternative = perFeed[index].filter { entry ->
                        val format = entry.format ?: return@filter false
                        val fps = format.frameRate
                        entry.uri != offer.uri && format.width in 1..sizes[index].displayWidth &&
                            format.height in maxOf(minimumHeight,1)..ceiling &&
                            (clockRate == null || clockRate <= 0f || fps <= 0f || kotlin.math.abs(fps-clockRate) <= 0.001f)
                    }.maxWithOrNull(compareBy<Offer> { it.format!!.height }.thenBy { it.format!!.bitrate })
                    alternative?.let { index to it }
                }
                if (retry.isNotEmpty()) {
                    val replacements = mapArchiveFeedsBounded(retry, concurrency = mediaWorkers(),
                        refreshLimit = if (dynamic) mediaWorkers else null) { (index, offer) ->
                        index to runInterruptible { loadVodPlaylistAndSharedInit(offer) }
                    }.toMap()
                    individual = loaded.mapIndexed { index, existing -> replacements[index] ?: existing }
                    if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                        "A7_INITIAL fallback=${retry.size} rateMismatch=${conflicting.size} fits=$fits")
                    continue
                }
            }
            if (conflicting.isNotEmpty()) throw PermanentCaptureException("Incompatible onboard frame rates")
            if (independent && coldFitOnboards.isNotEmpty() && !triedWideRung && !fits) {
                triedWideRung = true
                val alternatives = selected.mapIndexedNotNull { index, offer ->
                    if (offer.feed.label !in coldFitOnboards) return@mapIndexedNotNull null
                    val height = offer.format?.height ?: return@mapIndexedNotNull null
                    val compatible = perFeed[index].filter { other ->
                        other.format?.let { format -> format.width > 0 && format.height in maxOf(1, minimumHeight) until height &&
                            (clockRate == null || clockRate <= 0 || format.frameRate <= 0 ||
                                kotlin.math.abs(format.frameRate - clockRate) <= 0.001f) } == true
                    }
                    (initialCameraOffer(compatible, minimumHeight, height) ?:
                        compatible.minByOrNull { it.format!!.height })?.let { index to it }
                }
                if (alternatives.isNotEmpty()) {
                    val replacements = mapArchiveFeedsBounded(alternatives, concurrency = mediaWorkers(),
                        refreshLimit = if (dynamic) mediaWorkers else null) { (index, alternate) ->
                        index to runInterruptible { loadVodPlaylistAndSharedInit(alternate) }
                    }.toMap()
                    individual = loaded.mapIndexed { index, lane -> replacements[index] ?: lane }
                    if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                        "COLD_ATLAS_RETRY changed=${alternatives.size} retained=${selected.size - alternatives.size}")
                    continue
                }
            }
            if (independent && perFeed.size in 9..HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS && !triedWideRung) {
                triedWideRung = true
                // Retry only the incoming Auto lanes, once, using advertised
                // lower rungs. Reuse every unchanged playlist and init.
                val alternatives = selected.mapIndexedNotNull { index, offer ->
                    if (offer.feed.label !in wideAutoLabels || offer.feed.label in exactHeights) return@mapIndexedNotNull null
                    val height = offer.format?.height ?: return@mapIndexedNotNull null
                    perFeed[index].filter { candidate ->
                        candidate.format?.height?.let { it in maxOf(minimumHeight, 1) until height } == true
                    }.maxByOrNull { it.format?.height ?: 0 }?.let { index to it }
                }
                if (alternatives.isNotEmpty()) {
                    val replacements = mapArchiveFeedsBounded(alternatives, concurrency = mediaWorkers(),
                        refreshLimit = if (dynamic) mediaWorkers else null) { (index, alternate) ->
                        index to runInterruptible { loadVodPlaylistAndSharedInit(alternate) }
                    }.toMap()
                    individual = loaded.mapIndexed { index, lane -> replacements[index] ?: lane }
                    if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                        "WIDE_ATLAS_AUTO_RETRY feeds=${selected.size} changed=${alternatives.size}")
                    continue
                }
            }
            if (independent && perFeed.size > 8) {
                if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                    "WIDE_ATLAS_REJECTED feeds=${perFeed.size} fitted=$fits withinQualityCap=$withinLocalCap " +
                        "coded=${sizes.joinToString { "${it.width}x${it.height}" }}")
                throw PermanentCaptureException("These ${perFeed.size} feeds do not fit a compatible single-decoder " +
                    "layout at the selected qualities. Try lowering an onboard's quality or selecting fewer feeds.")
            }
            if (independent || manualHeight != null && !allowLocalCompatibleRung) throw PermanentCaptureException(
                "Selected per-feed HEVC renditions cannot form one decoder-safe atlas. " +
                    "Source SPS/PPS tile boundaries or codec parameters are incompatible: " +
                    sizes.joinToString { "${it.width}x${it.height}" })
            android.util.Log.w("PitwallCast", "ARCHIVE_CODED_SIZE_REJECT feeds=${perFeed.size} " +
                "coded=${sizes.joinToString { "${it.width}x${it.height}" }}")
            val declared = selected.firstNotNullOfOrNull { it.format }
                ?: throw PermanentCaptureException("The supplied HLS playlists have fixed renditions and their coded pictures do not fit the combined stream")
            offers = offers.map { list -> list.filter { offer ->
                val format = offer.format
                format == null || format.width != declared.width || format.height != declared.height
            } }
            if (offers.any { it.isEmpty() }) throw PermanentCaptureException("No offered HEVC rendition fits the combined archive picture")
        }
    }

    // Media3 publishes immutable playlist instances. Weak keys keep this
    // exact index scoped to the lifetime of the parsed playlist, including
    // replacement of a rolling playlist, without retaining media objects.
    private val segmentStarts = java.util.WeakHashMap<HlsMediaPlaylist,LongArray>()
    private fun indexedStarts(playlist:HlsMediaPlaylist,offset:Long):ArchiveDashSegmentSelector.IndexedWindow {
        val starts=synchronized(segmentStarts){
            segmentStarts.getOrPut(playlist){
                LongArray(playlist.segments.size){playlist.segments[it].relativeStartTimeUs}
            }
        }
        return ArchiveDashSegmentSelector.IndexedWindow(starts,offset)
    }

    /** Pick init segments in the same time window that the finite archive session will probe. */
    private fun probeSegmentIndexes(
        selected: List<Offer>, playlists: List<HlsMediaPlaylist>, positionMs: Long, clockLabel: String
    ): List<Int> {
        val clockIndex = selected.indexOfFirst { it.feed.label == clockLabel }.coerceAtLeast(0)
        val usePdt = playlists.all { it.hasProgramDateTime }
        val targetUs = Math.multiplyExact(positionMs.coerceAtLeast(0L), 1000L)
        return playlists.mapIndexed { index, playlist ->
            val offset = if (usePdt) playlist.startTimeUs - playlists[clockIndex].startTimeUs else 0L
            indexedStarts(playlist,offset).lastAtOrBefore(targetUs).coerceAtLeast(0)
        }
    }

    var programmes: Map<String, HlsProgrammeContext> = emptyMap()
        private set

    internal data class FiniteProtectedReplay(
        val programme: String,
        val rendition: Uri,
        val originUs: Long,
        val discontinuity: Int,
        val initializationId: String,
        val mediaOffsetUs: Long,
    ) {
        fun accepts(successor: FiniteProtectedReplay?, startsUs: List<Long>, boundaryUs: Long): Boolean =
            this == successor && startsUs.size == 2 && startsUs.all { it == boundaryUs }
    }

    @Volatile internal var finiteProtectedReplay: FiniteProtectedReplay? = null
        private set

    suspend fun captureAtPosition(group: String, feeds: List<F1DashFeedCapture.Feed>, positionMs: Long, live: Boolean = false, followLiveEdge: Boolean = true,
                                  growingReference: GrowingHlsClock.Reference? = null,
                                  allowGrowing: Boolean = false,
                                  published: List<RollingFeedPreparation> = emptyList(),
                                  prerequisiteLanes: Set<Int> = emptySet(),
                                  mediaPriority: Set<Int> = emptySet(),
                                  openedOffer: PublishedFeedRead? = null,
                                  exactStartUs: Long? = null,
                                  retainedReplay: FiniteProtectedReplay? = null): F1DashFeedCapture.Snapshot = withContext(Dispatchers.IO) {
        var format: Format? = null
        var stage = "source-manifests"
        val startedMs = android.os.SystemClock.elapsedRealtime()
        val gcAtStart = android.os.Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull()
        val allocatedAtStart = android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
        try {
            require(exactStartUs == null || exactStartUs >= 0L && (!live || !followLiveEdge)) {
                "Exact boundaries require a non-negative positioned clock"
            }
            require(retainedReplay == null || !live && !allowGrowing && exactStartUs != null && feeds.size == 2)
            val reservedProgramme = feeds.singleOrNull()?.let {
                ProtectedHevcLiveComposition.reservesProgrammeSlot(group, it.label)
            } == true
            require((feeds.size in 2..8 || reservedProgramme) && feeds.map { it.label }.distinct().size == feeds.size)
            bindQualityOwner(group, feeds)
            val urgentLanes=app.grandvisor.CameraDemand.rollingBatch(feeds.size)
            val metadataPriority = prerequisiteLanes.ifEmpty { urgentLanes }
            stage = "per-feed-hevc-rendition"
            // Protected HLS is not DASH. Its old chooseCommon() discarded the user's
            // independent quality choices before the mixed HEVC composer ever ran.
            // Read real preferences from the F1ArchiveFeedCapture.Feed objects, with
            // AUTO capped by the authorized maximum. Keep the original common route
            // intact when all feeds request the same source quality.
            val heights = feeds.associate { feed ->
                feed.label to (feed.preferredHeight?.takeIf { it > 0 } ?: maximumHeight)
            }
            val explicit = feeds.map { it.preferredHeight?.takeIf { height -> height > 0 } }
            if (explicit.any { it != null && it > maximumHeight })
                throw PermanentCaptureException("Requested manual quality exceeds the supported capture limit of ${maximumHeight}p")
            val individual = explicit.distinct().size > 1
            val manualHeight = explicit.distinct().singleOrNull()
            val utc = when {
                live && !followLiveEdge -> positionMs
                !live && allowGrowing && growingReference != null ->
                    Math.addExact(growingReference.startUs / 1000L, positionMs)
                else -> null
            }
            fun adopt(feed: F1DashFeedCapture.Feed, candidates: List<RollingFeedPreparation>) =
                takePublished(feed, utc, candidates)?.takeIf { prepared ->
                    if (live) !prepared.playlist.hasEndTag else prepared.playlist.hasEndTag || allowGrowing && utc != null
                }?.also { prepared ->
                    // Retain the authorized ladder with the original expiry.
                    offers[feed.label] = Ladder(feed, prepared.offers,
                        transientSibling = prepared.transientSibling,
                        handoffExpiryMs = prepared.expiryMs, handoffEpoch = prepared.epoch)
                }
            val adopted = feeds.map { adopt(it, published) }.toTypedArray()
            val checked = BooleanArray(feeds.size)
            suspend fun joinOpenedOffer(index: Int) {
                if (openedOffer == null || checked[index] || adopted[index] != null) return
                checked[index] = true
                val feed = feeds[index]
                adopted[index] = openedOffer(feed, ManifestProtocol.HLS)?.use { adopt(feed, listOf(it)) }
            }
            // A slow neighbouring camera can outlive an adopted master's lease.
            // Check at consumption and again at the alignment barrier. Refit
            // the full common ladder once, before reading any init or fragment.
            fun requireCurrent(index: Int) {
                val owner = offers[feeds[index].label] ?: return
                if (!owner.current()) throw StalePreparedLadder()
            }
            fun ladder(index: Int) = authorizedOffers(feeds[index],
                preferredTarget = feeds[index].preferredHeight)
            fun playlist(index: Int, offer: Offer): HlsMediaPlaylist {
                requireCurrent(index)
                val prepared = adopted.getOrNull(index)
                if (prepared != null && prepared.selected === offer &&
                    android.os.SystemClock.elapsedRealtime() < prepared.expiryMs) {
                    observeMediaCapability(offer, prepared.playlist)
                    if (app.grandvisor.DiagnosticLogs.recording)
                        android.util.Log.i("PitwallPlanT","A6_LIVE_PREPARATION protocol=HLS result=ADOPTED")
                    return prepared.playlist
                }
                return loadMedia(offer)
            }
            suspend fun resolve(): Pair<List<Offer>, List<HlsMediaPlaylist>> {
                // A mixed-quality live or protected feed can resolve its own video
                // playlist as soon as its authorized master arrives. Retain the
                // cross-feed barrier for common quality and for segment alignment.
                stage = "source-manifests"
                val independent = if (individual) mapArchiveFeedsBounded(feeds.indices.toList(), priority = metadataPriority) { index ->
                    joinOpenedOffer(index)
                    val offers = runInterruptible { ladder(index) }
                    val offer = chooseIndividual(listOf(offers), heights, maximumHeight, minimumCaptureHeight).single()
                    offer to runInterruptible { playlist(index, offer) }
                } else null
                // Rolling clear/CBCS: if a lane has exactly one authorized
                // variant, another camera's slower master cannot change its
                // playlist. Carry that response into the common fit by identity.
                // Alignment and protection still precede any init or media read.
                val resolved = arrayOfNulls<Pair<Offer,HlsMediaPlaylist>>(feeds.size)
                val selected = independent?.map { it.first } ?: run {
                    val ladders = mapArchiveFeedsBounded(feeds.indices.toList(), priority = metadataPriority) { index ->
                        joinOpenedOffer(index)
                        runInterruptible {
                            val ladder = ladder(index)
                            ladder.singleOrNull()?.takeIf { it.master != null && it.uri.scheme == "https" }?.let {
                                resolved[index] = it to playlist(index, it)
                            }
                            ladder
                        }
                    }
                    feeds.indices.forEach(::requireCurrent)
                    stage = "per-feed-hevc-rendition"
                    chooseCommon(ladders, preferredHeight = autoPreferredHeight?.coerceIn(1, maximumHeight)
                        ?: maximumHeight.takeIf { it <= 1080 },
                        feedCount = if (reservedProgramme) 2 else ladders.size,
                        minimumHeight = minimumCaptureHeight, manualHeight = manualHeight)
                }
                val renditionReport = "REAL_HLS_RENDITIONS policy=${if (individual) "PER_FEED" else "COMMON"} " +
                    selected.joinToString(", ") { offer ->
                        "${offer.feed.label}=${offer.format?.width ?: 0}x${offer.format?.height ?: 0}"
                    } + " protectedValidation=MANDATORY decoderCount=ONE"
                if (renditionDiagnostics.shouldLog(renditionReport, startedMs)) {
                    android.util.Log.i("GrandVisorSingleDecoder", renditionReport)
                }
                stage = "video-playlists"
                val playlists = independent?.map { it.second }
                    ?: mapArchiveFeedsBounded(selected.indices.toList(), priority = metadataPriority) { i ->
                        resolved[i]?.takeIf { it.first === selected[i] }?.second
                            ?: runInterruptible { playlist(i, selected[i]) }
                    }
                feeds.indices.forEach(::requireCurrent)
                return selected to playlists
            }
            val (selected, playlists) = try { resolve() } catch (expired: StalePreparedLadder) {
                coroutineContext.ensureActive()
                // authorizedOffers discards stale handoffs. The second pass
                // uses fresh manifests and does not consume another probe.
                resolve()
            }
            format = selected.first().format
            if (!live && allowGrowing) {
                val evidence = "HLS_ROLLING_CLOCK reference=${growingReference?.label ?: "NONE"} " +
                    "referenceStartUs=${growingReference?.startUs ?: -1L} " +
                    playlists.mapIndexed { i, p ->
                        "${selected[i].feed.label}:end=${p.hasEndTag}:pdt=${p.hasProgramDateTime}:" +
                            "startUs=${p.startTimeUs}:sequence=${p.mediaSequence}:segments=${p.segments.size}"
                    }.joinToString(",")
                if (growingClockDiagnostics.shouldLog(evidence, startedMs))
                    android.util.Log.i("GrandVisorSingleDecoder", evidence)
            }
            val growingOrigin = if (!live && allowGrowing) growingClock.resolve(growingReference,
                playlists.mapIndexed { i, p -> GrowingHlsClock.Playlist(
                    selected[i].feed.label, p.hasEndTag, p.hasProgramDateTime, p.startTimeUs,
                    p.mediaSequence, p.discontinuitySequence, p.segments.size, p.durationUs,
                    p.segments.firstOrNull()?.durationUs ?: 0L)
                }) else null
            if (!live && playlists.any { !it.hasEndTag } && growingOrigin == null)
                throw ArchivePlaylistPending("Selected HLS feeds are still growing; waiting for a verified rolling clock")
            val useProgramTime = playlists.all { it.hasProgramDateTime }
            val masterStartUs = growingOrigin ?: playlists.first().startTimeUs
            if (growingOrigin != null && previousStartUs == null) {
                val positionUs = Math.multiplyExact(positionMs, 1000L)
                if (playlists.any { p ->
                    val start = p.startTimeUs - masterStartUs
                    positionUs < start || positionUs >= start + p.durationUs
                }) throw ArchivePlaylistPending("Waiting for every selected HLS feed to cover the playback position")
            }
            val windows = playlists.map { playlist ->
                val offset=if (useProgramTime) playlist.startTimeUs - (if (live) 0L else masterStartUs)
                    else if (live) throw PermanentCaptureException("Live HLS needs program date time for cross-feed synchronization")
                    else 0L
                indexedStarts(playlist,offset)
            }
            val targetUs = exactStartUs ?: if (live && followLiveEdge) windows.minOf {
                if(it.size==0)0L else it.start(it.size-1)
            } else Math.multiplyExact(positionMs, 1000)
            val master=windows.first()
            val maximumLeadUs=if(master.size==0)0L else {
                val current=master.lastAtOrBefore(targetUs).coerceAtLeast(0)
                (master.start(minOf(master.size-1,current+ArchiveBufferPolicy.RETAINED_SEGMENTS-1))-targetUs).coerceAtLeast(0L)
            }
            val aligned = ArchiveDashSegmentSelector.selectIndexed(windows, targetUs, previousStartUs, 250_000,
                maximumLeadUs = if (exactStartUs == null) maximumLeadUs else 0L, allowSingle = reservedProgramme)
                ?: return@withContext if (adopted.any { it != null })
                    captureAtPosition(group, feeds, positionMs, live, followLiveEdge, growingReference, allowGrowing,
                        prerequisiteLanes = mediaPriority, mediaPriority = mediaPriority, exactStartUs = exactStartUs,
                        retainedReplay = retainedReplay)
                else {
                    revalidateMissingHeight(group, feeds, selected)
                    snapshot(group, format, null, 0,
                        if (exactStartUs != null) CaptureFailure("Requested HLS boundary is unavailable", true)
                        else if (previousStartUs == null) CaptureFailure("HLS fragment alignment failure at the archive position", growingOrigin != null)
                        else null,
                        "Waiting for the next aligned HLS archive segment")
                }
            if (exactStartUs != null && aligned.first().absoluteStartUs != exactStartUs) {
                return@withContext snapshot(group, format, null, 0,
                    CaptureFailure("Requested HLS boundary is unavailable", true))
            }
            val segments = playlists.zip(aligned).map { (playlist, candidate) -> playlist.segments[candidate.number.toInt()] }
            if (segments.indices.any { index ->
                    val prepared = adopted.getOrNull(index) ?: return@any false
                    val playlist = playlists[index]
                    if (playlist !== prepared.playlist) return@any false
                    val segment = segments[index]
                    val start = Math.addExact(playlist.startTimeUs, segment.relativeStartTimeUs)
                    start / 1000L < prepared.window.firstMs ||
                        Math.addExact(start, segment.durationUs) / 1000L > prepared.window.endMs
                }) return@withContext captureAtPosition(group, feeds, positionMs, live, followLiveEdge, growingReference, allowGrowing,
                    prerequisiteLanes = mediaPriority, mediaPriority = mediaPriority, exactStartUs = exactStartUs,
                        retainedReplay = retainedReplay)
            // EXT-X-DISCONTINUITY-SEQUENCE is local to each media rendition.
            // Comparing raw numbers across different feeds falsely rejected aligned
            // F1 HLS streams. Instead require a synchronized *change* of period
            // across consecutive captures; PTS/POC/CMAF checks still validate media.
            val discontinuities = playlists.zip(segments).map { (playlist, segment) ->
                playlist.discontinuitySequence + segment.relativeDiscontinuitySequence
            }
            val labels = selected.map { it.feed.label }
            if (!discontinuityGate.accepts(labels, discontinuities, aligned.first().absoluteStartUs, allowSingle = reservedProgramme)) {
                throw PermanentCaptureException("HLS feeds changed discontinuity periods at different segment boundaries")
            }
            if (segments.any { it.hasGapTag }) throw PermanentCaptureException("Selected HLS archive segment is marked as a gap")
            if (segments.any { it.fullSegmentEncryptionKeyUri != null || it.initializationSegment?.fullSegmentEncryptionKeyUri != null }) {
                throw PermanentCaptureException("HLS AES-128 full-segment encryption is unsupported; no key is requested")
            }
            stage = "cmaf-init"
            val media = MutableList(selected.size) { ByteArray(0) }
            val observedReads = if (app.grandvisor.DiagnosticLogs.recording)
                arrayOfNulls<F1DashFeedCapture.SourceRead>(selected.size) else null
            // Clear and CBCS composition have independent publication counters.
            val previousVersion = if (observedReads != null) latestOutputVersion(group) ?: 0L else 0L
            fun keepRead(lane: Int, beginNs: Long, response: CmafHttpReader.Response) {
                if (observedReads != null) response.observedRequest?.let { id ->
                    observedReads[lane] = F1DashFeedCapture.SourceRead(lane,id,response.bytes.size,beginNs,
                        System.nanoTime(),bodyHistory = response.observedBodyHistory,protocol = ManifestProtocol.HLS)
                }
            }
            val discoveries = arrayOfNulls<Hev1InbandParameterSetRecovery.PrefixDiscovery>(selected.size)
            val forecast = SpeculativeMemoryAdmission.process.beginForeground(
                SpeculativeMemoryAdmission.sourceForecast(selected.size, MAX_MEDIA_BYTES))
            var earlyGroup: ProtectedHevcLiveComposition.AlignedPreparation? = null
            try { coroutineScope {
                // One exact, bounded incoming lane can transfer while init
                // resolves. The complete bytes belong to this capture only.
                val overlapIncoming = retainedReplay != null && previousStartUs == null &&
                    playlists.all { it.hasEndTag && it.hasProgramDateTime } &&
                    aligned.all { it.absoluteStartUs == exactStartUs } &&
                    labels.first() == retainedReplay.programme && selected.first().uri == retainedReplay.rendition &&
                    masterStartUs == retainedReplay.originUs && discontinuities.first() == retainedReplay.discontinuity &&
                    segments.last().byteRangeLength in 1L..MAX_MEDIA_BYTES.toLong()
                val pendingBody = if (overlapIncoming) async {
                    val index = selected.lastIndex
                    val segment = segments[index]
                    val uri = UriUtil.resolveToUri(playlists[index].baseUri, segment.url)
                    runInterruptible {
                        val request = androidx.media3.datasource.DataSpec.Builder().setUri(uri)
                            .setPosition(segment.byteRangeOffset).setLength(segment.byteRangeLength).build()
                        val beginNs = if (observedReads != null) System.nanoTime() else 0L
                        val response = reader.read(request, MAX_MEDIA_BYTES,
                            verifyEnd = true, validateContainerFraming = true)
                        media[index] = response.bytes
                        keepRead(index,beginNs,response)
                    }
                } else null
                val inits = mapArchiveFeedsBounded(selected.indices.toList(), priority = metadataPriority) { index ->
                    runInterruptible { loadInit(selected[index], playlists[index], segments[index]) }
                }
                val handoffNetwork = app.grandvisor.DefaultNetworkEpoch.snapshot()
                val sourceKeys = if (rollingSources != null && handoffNetwork.known) selected.indices.map { index ->
                    val playlist = playlists[index]
                    val segment = segments[index]
                    val init = inits[index]
                    rollingKey(selected[index], playlist, segment, init)
                } else emptyList()
                val handoffBodies = arrayOfNulls<RollingSourceHistory.Body>(selected.size)
                val reusedSources = BooleanArray(selected.size)
                val reports=arrayOfNulls<CmafBoxInspector.Report>(selected.size)
                val inspectedClear = arrayOfNulls<HevcClearCmafGridComposer.InspectedMedia>(selected.size)
                val resolvedDuringFetch=arrayOfNulls<CmafBoxInspector.Report>(selected.size)
                val preparedReports=arrayOfNulls<CmafBoxInspector.Report>(selected.size)
                val transactionInits=inits.map{it.verifiedInband?:it.report}
                val trial=app.grandvisor.PlanRProduction.current
                fun needsInband(index:Int):Boolean{
                    val video=inits[index].report.tracks.singleOrNull{it.handler=="vide"}?:return false
                    val hevc=video.hevcConfiguration?:return false
                    return video.encrypted&&video.originalFormat=="hev1"&&
                        (hevc.vps.size!=1||hevc.sps.size!=1||hevc.pps.size!=1)
                }
                val early=app.grandvisor.PlanRProduction.earlyInspection
                val inspectors=Semaphore(2)
                val fetchStartedMs = android.os.SystemClock.elapsedRealtime()
                var fetchMs = 0L
                var composeMs = 0L
                val captureOwner = coroutineContext
                val overlapProtectedPlanning = prepareProtectedPrefixes()
                val prefixCandidate = trial?.profile==app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE ||
                    trial == null && overlapProtectedPlanning
                val coldProtectedInit = early && clearOutput==null && prefixCandidate &&
                    inits.all{init->
                        val track=init.report.tracks.singleOrNull{it.handler=="vide"}
                        val config=track?.hevcConfiguration
                        init.report.initializationSegmentPresent&&init.report.errors.isEmpty()&&
                            track?.encrypted==true&&track.protectionScheme=="cbcs"&&
                            config!=null&&config.vps.size==1&&config.sps.size==1&&config.pps.size==1&&
                            config.parameterSetErrors.isEmpty()&&config.sps.single().displayHeight>=minimumCaptureHeight
                    }
                val transaction = if (early && (clearOutput == false || coldProtectedInit)) withContext(compositionDispatcher) {
                    if(coldProtectedInit)selected.indices.forEach{index->
                        coroutineContext.ensureActive()
                        ProtectedHevcLiveComposition.recordCmafResponse(group,labels[index],inits[index].bytes,inits[index].report)
                    }
                    ProtectedHevcLiveComposition.beginAlignedPreparation(group, labels,
                        transactionInits, prepareProtectedPrefixes = overlapProtectedPlanning) {
                        captureOwner[kotlinx.coroutines.Job]?.isActive != false
                    }.also { earlyGroup = it }
                } else null
                // First unresolved HEV1 fragment: only a cold, wholly
                // protected selection may hold provisional init ownership.
                // All download callbacks serialize candidate admission; they
                // pass only their own arrived prefix to the composer.
                val coldPossible=transaction==null&&early&&clearOutput==null&&
                    prefixCandidate&&selected.indices.any{needsInband(it)}&&inits.all{init->
                        val track=init.report.tracks.singleOrNull{it.handler=="vide"}
                        init.report.errors.isEmpty()&&track?.encrypted==true&&track.protectionScheme=="cbcs"
                    }
                val coldLock=Any()
                val coldReports=Array<CmafBoxInspector.Report?>(selected.size){index->
                    transactionInits[index].takeUnless{needsInband(index)}
                }
                var coldAttempted=false
                var coldTransaction:ProtectedHevcLiveComposition.AlignedPreparation?=null
                fun offerCold(index:Int,candidate:CmafBoxInspector.Report?){
                    if(!coldPossible||coldAttempted)return
                    if(candidate!=null)coldReports[index]=candidate
                    if(coldReports.any{it==null})return
                    coldAttempted=true
                    coldTransaction=ProtectedHevcLiveComposition.beginColdAlignedPreparation(group,labels,
                        coldReports.map{requireNotNull(it)},inits.map{it.bytes},
                        prepareProtectedPrefixes=overlapProtectedPlanning){
                        captureOwner[kotlinx.coroutines.Job]?.isActive!=false&&app.grandvisor.PlanRProduction.current===trial
                    }.also{earlyGroup=it}
                }
                stage = "cmaf-fragment-download"
                mapArchiveFeedsBounded(selected.indices.toList(), concurrency = 4,
                    priority = mediaPriority.ifEmpty { urgentLanes }) { index ->
                    coroutineContext.ensureActive()
                    val segment = segments[index]
                    val discovery=if(early&&needsInband(index)&&prefixCandidate){
                        Hev1InbandParameterSetRecovery.PrefixDiscovery(labels[index],inits[index].bytes,
                            inits[index].report){captureOwner[kotlinx.coroutines.Job]?.isActive!=false}
                            .also{discoveries[index]=it}
                    }else null
                    if (index == selected.lastIndex) pendingBody?.await()
                    if (media[index].isEmpty()) runInterruptible {
                        val key = sourceKeys.getOrNull(index)
                        val reused = key?.let { rollingSources?.read(it, inits[index].rollingId) }
                        if (reused != null) {
                            handoffBodies[index] = reused
                            reusedSources[index] = true
                            media[index] = reused.bytes
                        } else {
                            val beginNs = if (observedReads != null) System.nanoTime() else 0L
                            val response = reader.read(
                            UriUtil.resolveToUri(playlists[index].baseUri, segment.url),
                            MAX_MEDIA_BYTES, segment.byteRangeOffset, segment.byteRangeLength,
                            cacheMetadata = key != null,
                            validateContainerFraming=true,
                            protectedPrefix=if(transaction?.acceptsPrefixes==true||discovery!=null||coldPossible){
                                {bytes:ByteArray,committed:Int->
                                    discovery?.prefix(bytes,committed)
                                    transaction?.takeIf{it.acceptsPrefixes}?.let{tx->
                                        tx.prefix(selected[index].feed.label,bytes,committed)
                                    }
                                    if(coldPossible)synchronized(coldLock){
                                        offerCold(index,discovery?.provisional())
                                        coldTransaction?.takeIf{it.acceptsPrefixes}?.let{tx->
                                            tx.prefix(labels[index],bytes,committed)
                                        }
                                    }
                                }
                            }else null
                            )
                            media[index] = response.bytes
                            keepRead(index,beginNs,response)
                            if (key != null && response.uri == key.media &&
                                response.metadataFreshness == ArchiveResponseFreshness.Outcome.FRESH) {
                                handoffBodies[index] = RollingSourceHistory.Body(response.bytes,
                                    inits[index].rollingId, response.metadataExpiresAtMs)
                            }
                        }
                    }
                    if(early)inspectors.withPermit {
                        runInterruptible {
                            val init = inits[index].report
                            // Inspect a completed lane while slower camera transfers
                            // are still active. Retain the identity-bound result through
                            // Rust admission, never sharing a clear proof with CBCS.
                            reports[index] = if (init.tracks.singleOrNull()?.encrypted == false) {
                                val inspected = HevcClearCmafGridComposer.InspectedMedia.inspect(media[index], init)
                                inspectedClear[index] = inspected
                                inspected.reportFor(media[index], init)
                            } else CmafBoxInspector.inspect(media[index], init)
                            if(needsInband(index)){
                                // A cold candidate used provisional headers. Rewalk
                                // the complete response independently before approval.
                                val confirmed = if (coldPossible) null else
                                    discovery?.complete(media[index],requireNotNull(reports[index]))
                                val resolved=confirmed ?:Hev1InbandParameterSetRecovery.resolve(labels[index],inits[index].bytes,
                                        media[index],inits[index].report)
                                // Prior geometry is speculative until the
                                // entire current fragment re-proves its exact
                                // in-band bytes. Changed geometry falls back
                                // for the whole aligned transaction.
                                resolvedDuringFetch[index]=transactionInits[index].takeIf{
                                    exactRecoveredConfiguration(it,resolved)
                                }?:resolved
                            }
                        }
                        if(coldPossible)synchronized(coldLock){
                            offerCold(index,resolvedDuringFetch[index])
                        }
                        if (transaction != null && (!needsInband(index)||
                                resolvedDuringFetch[index]===transactionInits[index])) withContext(compositionDispatcher) {
                            val report=if(needsInband(index))
                                CmafBoxInspector.inspect(media[index],transactionInits[index])
                                else requireNotNull(reports[index])
                            transaction.prepare(ProtectedHevcLiveComposition.AlignedMedia(
                                selected[index].feed.label, media[index], report))
                            preparedReports[index]=report
                        }
                    }
                }
                fetchMs = android.os.SystemClock.elapsedRealtime() - fetchStartedMs
                // One bounded, read-only profile for every *real* selected rendition
                // before any individual compatibility gate can stop the capture.
                // Only structural metadata is logged, never media bytes, IVs or KIDs.
                val fragmentProfiles = selected.indices.map { index ->
                    val initVideo = inits[index].report.tracks.singleOrNull { it.handler == "vide" }
                    val profile = reports[index] ?: CmafBoxInspector.inspect(media[index], inits[index].report)
                    val videoFragment = profile.fragments.singleOrNull {
                        it.trackId == initVideo?.trackId
                    }
                    val hvc = initVideo?.hevcConfiguration
                    android.util.Log.i("GrandVisorSingleDecoder",
                        "REAL_HLS_CMAF_STRUCTURE feed=${selected[index].feed.label} " +
                            "entry=${initVideo?.sampleEntry ?: "missing"} " +
                            "original=${initVideo?.originalFormat ?: "missing"} " +
                            "encrypted=${initVideo?.encrypted} " +
                            "hvcCParsed=${hvc?.vps?.size ?: 0}/${hvc?.sps?.size ?: 0}/${hvc?.pps?.size ?: 0} " +
                            "hvcCRaw=${hvc?.vpsCount ?: 0}/${hvc?.spsCount ?: 0}/${hvc?.ppsCount ?: 0} " +
                            "fragmentCount=${profile.fragments.size} " +
                            "groupBoxes=${videoFragment?.sampleGroupDescriptionPresent}/" +
                                "${videoFragment?.sampleToGroupPresent} " +
                            "seigActive=${videoFragment?.sampleGroupEncryptionPresent} " +
                            "seigComplete=${videoFragment?.sampleGroupEncryptionStructureComplete} " +
                            "seigRuns=${videoFragment?.sampleGroupEncryptionMetadata?.runs?.size ?: 0} " +
                            "senc=${videoFragment?.sampleEncryptionBoxPresent} " +
                            "sencComplete=${videoFragment?.sampleEncryptionStructureComplete} " +
                            "auxSaiz=${videoFragment?.sampleAuxiliarySizesPresent} " +
                            "auxSaio=${videoFragment?.sampleAuxiliaryOffsetsPresent} " +
                            "auxComplete=${videoFragment?.sampleAuxiliaryInfoStructureComplete} " +
                            "subsampleComplete=${videoFragment?.sampleEncryptionRangesCoverSamples} " +
                            "samples=${videoFragment?.sampleCount ?: 0} " +
                            "sampleDescriptionIndex=${videoFragment?.sampleDescriptionIndex} " +
                            "inspectionErrors=${profile.errors.size}")
                    profile
                }
                stage = "real-hev1-parameter-validation"
                val resolvedReports = selected.indices.map { index ->
                    resolvedDuringFetch[index]?.let{return@map it}
                    val original = inits[index].report
                    val video = original.tracks.singleOrNull { it.handler == "vide" }
                        ?: throw PermanentCaptureException(
                            "${selected[index].feed.label}: initialization has no unambiguous video track"
                        )
                    val hevc = video.hevcConfiguration
                    if (video.encrypted && video.originalFormat == "hev1" && hevc != null &&
                        (hevc.vps.size != 1 || hevc.sps.size != 1 || hevc.pps.size != 1)) {
                        Hev1InbandParameterSetRecovery.resolve(
                            selected[index].feed.label,
                            inits[index].bytes, media[index], original
                        )
                    } else original
                }
                val tracks = resolvedReports.mapIndexed { index, init ->
                    init.tracks.singleOrNull { it.handler == "vide" }
                        ?: throw PermanentCaptureException(
                            "${selected[index].feed.label}: CMAF init must have exactly one video track"
                        )
                }
                tracks.forEachIndexed { index, track ->
                    val config = track.hevcConfiguration
                    val source = config?.sps?.singleOrNull()
                    android.util.Log.i("GrandVisorSingleDecoder",
                        "REAL_CMAF_HEVC_INIT feed=${selected[index].feed.label} " +
                            "requested=${feeds[index].preferredHeight ?: 0} height=${selected[index].format?.height ?: 0} " +
                            "actual=${source?.displayWidth ?: 0}x${source?.displayHeight ?: 0} " +
                            "entry=${track.sampleEntry ?: "none"} original=${track.originalFormat ?: "none"} " +
                            "encrypted=${track.encrypted} configuration=${config != null} " +
                            "parsed=${config?.vps?.size ?: 0}/${config?.sps?.size ?: 0}/${config?.pps?.size ?: 0} " +
                            "raw=${config?.vpsCount ?: 0}/${config?.spsCount ?: 0}/${config?.ppsCount ?: 0} " +
                            "errors=${config?.parameterSetErrors?.size ?: 0}")
                    val sps = source
                        ?: throw PermanentCaptureException(
                            "${selected[index].feed.label}: HEVC parameter sets are incomplete " +
                                "(hvcC=${config != null}, parsed VPS/SPS/PPS=" +
                                "${config?.vps?.size ?: 0}/${config?.sps?.size ?: 0}/${config?.pps?.size ?: 0}, " +
                                "raw=${config?.vpsCount ?: 0}/${config?.spsCount ?: 0}/${config?.ppsCount ?: 0})"
                        )
                    require(config.vps.size == 1 && config.pps.size == 1 &&
                        config.parameterSetErrors.isEmpty()) {
                        "${selected[index].feed.label}: HEVC VPS/PPS validation failed"
                    }
                    if (sps.displayHeight < minimumCaptureHeight) {
                        throw PermanentCaptureException(
                            "${selected[index].feed.label}: actual HEVC source is below ${minimumCaptureHeight}p"
                        )
                    }
                }
                val clear = tracks.all { !it.encrypted }
                if (reservedProgramme && clear) {
                    throw PermanentCaptureException("A reserved protected programme slot requires a CBCS source")
                }
                if (!clear && tracks.any { !it.encrypted || it.protectionScheme != "cbcs" }) {
                    throw PermanentCaptureException(
                        "HLS composition needs all-clear HEVC or compatible CBCS HEVC; mixed protection is unsupported"
                    )
                }
                if (clearOutput != null && clearOutput != clear) {
                    throw PermanentCaptureException("HLS archive protection changed during composition")
                }
                clearOutput = clear
                if (clear && playlists.any { playlist ->
                        playlist.tags.any { it.startsWith("#EXT-X-KEY:") && !it.contains("METHOD=NONE") }
                    }) {
                    throw PermanentCaptureException(
                        "HLS declares encryption but its selected CMAF track is clear"
                    )
                }
                segments.forEach { rememberPssh(it.drmInitData) }
                selected.forEach { it.master?.sessionKeyDrmInitData?.forEach(::rememberPssh) }
                val coldCommit=if(!clear&&coldTransaction!=null)withContext(compositionDispatcher){
                    val candidate=requireNotNull(coldTransaction)
                    if(!candidate.confirmColdInitializations(resolvedReports)){
                        candidate.close();null
                    }else try{
                        selected.indices.forEach{index->
                            coroutineContext.ensureActive()
                            val report=CmafBoxInspector.inspect(media[index],resolvedReports[index])
                            candidate.prepare(ProtectedHevcLiveComposition.AlignedMedia(labels[index],media[index],report))
                            preparedReports[index]=report
                        }
                        candidate
                    }catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){candidate.close();null}
                }else null
                val commitTransaction=coldCommit?:transaction?.takeIf{preparedReports.all{it!=null}&&
                    selected.indices.all{resolvedReports[it]===transactionInits[it]}}
                // No cursor or borrowed native plan from a previous
                // configuration may survive a changed in-band triplet.
                if(transaction!=null&&commitTransaction==null){
                    withContext(compositionDispatcher){transaction.close()}
                    earlyGroup=null
                }
                if (!clear && commitTransaction == null) selected.indices.forEach { index ->
                    ProtectedHevcLiveComposition.recordCmafResponse(
                        group, selected[index].feed.label, inits[index].bytes, resolvedReports[index]
                    )
                }
                val composeStartedMs = android.os.SystemClock.elapsedRealtime()
                stage = "video-fragment-clock"
                if (mediaToArchiveOffsetUs == null || retainedReplay != null) {
                    val inspected = fragmentProfiles.first()
                    if (inspected.errors.isNotEmpty()) {
                        throw PermanentCaptureException("${selected.first().feed.label}: initial CMAF media fragment failed structural inspection")
                    }
                    // Do not let .first(predicate) silently throw NoSuchElementException
                    // when the genuine media segment does not refer to the video's init
                    // track. Report the actual fragment IDs rather than guessing.
                    val firstFragment = inspected.fragments.firstOrNull { it.trackId == tracks.first().trackId }
                        ?: throw PermanentCaptureException(
                            "${selected.first().feed.label}: video fragment track mismatch " +
                                "initTrack=${tracks.first().trackId} mediaTracks=${inspected.fragments.map { it.trackId }.distinct()} " +
                                "fragments=${inspected.fragments.size}"
                        )
                    val decodeTicks = firstFragment.baseDecodeTimeTicks
                        ?: throw PermanentCaptureException("${selected.first().feed.label}: video fragment has no base decode time")
                    val timescale = tracks.first().timescale
                        ?: throw PermanentCaptureException("${selected.first().feed.label}: video track timescale is missing")
                    val offset = aligned.first().absoluteStartUs - CmafWindowTiming.ticksToUs(decodeTicks, timescale)
                    if (retainedReplay != null && offset != retainedReplay.mediaOffsetUs)
                        throw PermanentCaptureException("Protected HLS programme decode clock changed at the cut")
                    mediaToArchiveOffsetUs = offset
                }
                val finiteReplay = if ((reservedProgramme || retainedReplay != null) && !clear && !live &&
                    playlists.all { it.hasEndTag && it.hasProgramDateTime }) {
                    FiniteProtectedReplay(labels.first(), selected.first().uri, masterStartUs, discontinuities.first(),
                        RollingSourceHistory.initializationId(inits.first().bytes), requireNotNull(mediaToArchiveOffsetUs))
                } else null
                if (retainedReplay != null && !retainedReplay.accepts(finiteReplay,
                        aligned.map { it.absoluteStartUs }, requireNotNull(exactStartUs)))
                    throw PermanentCaptureException("Protected HLS feeds do not preserve the installed programme boundary")
                stage = if (clear) "clear-hevc-tile-composition" else "cbcs-hevc-tile-composition"
                // Both clear and CBCS composition are CPU-bound. Neither should
                // run on the IO/network dispatcher that schedules later fragments.
                // A single priority-lowered worker per capture preserves CBCS
                // sample ordering, avoids blocking the UI and never opens a
                // second decoder or decrypts encrypted payloads.
                val capturedSourceBytes = media.sumOf { it.size.toLong() }
                withContext(compositionDispatcher) {
                    if (clear) {
                        val owner=coroutineContext
                        clearComposition.compose(selected.mapIndexed { index, offer ->
                            HevcClearCmafGridComposer.Feed(inits[index].bytes, listOf(media[index]), offer.feed.label,
                                validatedInitialization = inits[index].report,
                                inspectedMedia = inspectedClear[index]?.let { listOf(it) })
                        }, isCurrent = { owner[kotlinx.coroutines.Job]?.isActive!=false }) { index -> media[index] = ByteArray(0) }
                    } else {
                        val owner=coroutineContext
                        val alignedMedia=selected.mapIndexed { index, offer ->
                            coroutineContext.ensureActive()
                            // The already-validated real CMAF report is reused
                            // unless in-band HEV1 resolution changed the init's
                            // codec configuration; that case demands reinspection.
                            val report = if(commitTransaction!=null)requireNotNull(preparedReports[index])
                            else if (resolvedReports[index] === inits[index].report)
                                fragmentProfiles[index]
                            else CmafBoxInspector.inspect(media[index], resolvedReports[index])
                            if (report.errors.isNotEmpty()) throw PermanentCaptureException("${offer.feed.label}: invalid HLS CMAF fragment")
                            ProtectedHevcLiveComposition.AlignedMedia(offer.feed.label,media[index],report)
                        }
                        if (commitTransaction != null) commitTransaction.commit(alignedMedia)
                        else ProtectedHevcLiveComposition.recordAlignedMediaGroup(group,alignedMedia){
                            owner[kotlinx.coroutines.Job]?.isActive!=false
                        }
                        ProtectedHevcLiveComposition.rejectionReason(group)?.let { throw PermanentCaptureException("HLS HEVC/CMAF composition rejected: $it") }
                        // Cache only after complete aligned input and composer
                        // admission, never from an unverified prefix.
                        selected.indices.forEach{index->
                            if(needsInband(index))inits[index].verifiedInband=if(coldCommit!=null)
                                requireNotNull(coldReports[index]) else resolvedReports[index]
                        }
                    }
                    coroutineContext.ensureActive()
                    publishedReads = if (observedReads != null)
                        latestOutputVersion(group)?.takeIf { it > previousVersion }
                            ?.let { version ->
                                PublishedReads(group,version,observedReads.filterNotNull().map { read ->
                                    val master = selected[read.lane].master
                                    val playlist = playlists[read.lane]
                                    synchronized(playlistReadReceipts) {
                                        read.copy(manifest = playlistReadReceipts[master ?: playlist],
                                            playlist = if (master == null) null else playlistReadReceipts[playlist],
                                            initialization = inits[read.lane].observedRead,directMedia = master == null)
                                    }
                                })
                            }
                    else null
                    rollingSources?.publishVerified(sourceKeys.mapIndexedNotNull { index, key ->
                        if (key == null) null else handoffBodies[index]?.let { key to it }
                    }, handoffNetwork)
                }
                composeMs = android.os.SystemClock.elapsedRealtime() - composeStartedMs
                trial?.rollingGroup(reports.count{it!=null})
                discontinuityGate.commit(labels, discontinuities, aligned.first().absoluteStartUs, allowSingle = reservedProgramme)
                previousStartUs = aligned.first().absoluteStartUs
                finiteProtectedReplay = finiteReplay
                synchronized(qualityLock) {
                    if (qualityOwner?.first == group && qualityOwner?.second == feeds) qualityCommitted = true
                }
                programmes = selected.indices.mapNotNull { index ->
                    val offer = selected[index]
                    val master = offer.master ?: return@mapNotNull null
                    val video = tracks[index]
                    val profile = fragmentProfiles[index].fragments.singleOrNull { it.trackId == video.trackId }
                        ?: return@mapNotNull null
                    val mediaStart = profile.sampleTimings.mapNotNull { it.presentationTimeTicks }.minOrNull()
                        ?: return@mapNotNull null
                    val scale = video.timescale?.takeIf { it > 0 } ?: return@mapNotNull null
                    val playlist = playlists[index]
                    val segment = segments[index]
                    val sourceStart = aligned[index].absoluteStartUs
                    offer.feed.label to HlsProgrammeContext(master, offer.audioGroupId, offer.subtitleGroupId,
                        playlist.startTimeUs.takeIf { playlist.hasProgramDateTime },
                        sourceStart - segment.relativeStartTimeUs, sourceStart, segment.durationUs,
                        CmafWindowTiming.ticksToUs(mediaStart, scale), discontinuities[index], live)
                }.toMap()
                val allocated = allocatedAtStart?.let { before ->
                    android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
                        ?.let { (it - before).coerceAtLeast(0L) }
                }
                val collections = gcAtStart?.let { before ->
                    android.os.Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull()
                        ?.let { (it - before).coerceAtLeast(0L) }
                }
                android.util.Log.i("GrandVisorSingleDecoder", "HLS_CMAF_CAPTURE feeds=${feeds.size} protection=${if (clear) "CLEAR" else "CBCS"} aligned=PASS composed=${if (clear) clearComposition.hasOutput() else ProtectedHevcLiveComposition.hasOutput(group)} fetchMs=$fetchMs composeMs=$composeMs totalMs=${android.os.SystemClock.elapsedRealtime() - startedMs} archiveClockMs=$positionMs segmentStartUs=${aligned.first().absoluteStartUs} retainedSources=${reusedSources.count { it }} " +
                    "processAllocBytesDuringSegment=${allocated ?: -1L} processGcDuringSegment=${collections ?: -1L} " +
                    "sourceBytes=$capturedSourceBytes sourceHistoryTransferBytes=${if (clear) capturedSourceBytes else 0L} ioConcurrency=4 compositionWorker=BELOW_UI_PRIORITY")
                snapshot(group, format, aligned.first().absoluteStartUs, feeds.size)
            }
            } finally {
                try { earlyGroup?.close() }
                finally {
                    try { discoveries.forEach{it?.close()} }
                    finally { media.forEach { it.fill(0) }; forecast.close() }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (error: Exception) {
            // Real F1 troubleshooting needs the failing production location, not
            // "Capture validation failed (NoSuchElementException)". Log only an
            // application stack frame and bounded safe metadata: no URLs, keys,
            // PSSH, cookies, or encrypted bytes are ever written to the log.
            val origin = error.stackTrace.firstOrNull { it.className.startsWith("app.grandvisor.") }
            val at = origin?.let { "${it.className.substringAfterLast('.')}/${it.methodName}:${it.lineNumber}" } ?: "unknown"
            android.util.Log.e("GrandVisorSingleDecoder",
                "REAL_HLS_CAPTURE_FAILURE stage=$stage origin=$at type=${error.javaClass.simpleName} " +
                    "feeds=${feeds.size} outputProtection=${if (clearOutput == true) "CLEAR" else if (clearOutput == false) "CBCS" else "UNVERIFIED"}")
            val normalized = if (error is IllegalArgumentException || error is IllegalStateException ||
                error is NoSuchElementException) {
                PermanentCaptureException("HLS CMAF stage=$stage origin=$at: " +
                    (error.message?.replace(Regex("https?://\\S+"), "[URL]")?.take(130)
                        ?: error.javaClass.simpleName))
            } else error
            snapshot(group, format, null, 0, CaptureFailure.from(normalized))
        }
    }

    fun stitchingRoute(group: String): String = if (clearOutput == true) {
        val route = clearComposition.lastRoute
        "${route.actual}:${route.reason}"
    } else ProtectedHevcLiveComposition.stitchingRoute(group)

    private data class PublishedReads(val group: String, val version: Long, val reads: List<F1DashFeedCapture.SourceRead>)
    @Volatile private var publishedReads: PublishedReads? = null

    internal fun protectedSourceRead(group: String, version: Long, lane: Int): F1DashFeedCapture.SourceRead? =
        publishedReads?.takeIf { it.group == group && it.version == version }?.reads?.singleOrNull { it.lane == lane }

    fun latestOutputVersion(group: String): Long? =
        if (clearOutput == true) clearComposition.latestOutputVersion()
        else ProtectedHevcLiveComposition.latestOutputVersion(group)

    fun outputWindow(group: String, shareNative: Boolean = false): ProtectedHevcLiveComposition.OutputWindow? =
        if (clearOutput == true) clearComposition.outputWindow(shareNative)
        else ProtectedHevcLiveComposition.outputWindow(group, shareNative)

    fun widevinePssh(): ByteArray? = pssh?.copyOf()

    fun reset() {
        publishedReads = null
        synchronized(playlistReadReceipts) { playlistReadReceipts.clear() }
        synchronized(qualityLock) {
            qualityClosed = true
            qualityOwner = null
            qualityJob?.cancel()
            qualityJob = null
            discoveries.clear()
            qualityAttempts.clear()
        }
        metadataSchedulerShadow?.close()
        programmes = emptyMap()
        finiteProtectedReplay = null
        synchronized(initializations) {
            initializations.values.forEach { it.bytes.fill(0) }
            initializations.clear()
        }
        synchronized(pendingFiniteMetadata){pendingFiniteMetadata.values.forEach { it.raw.fill(0) }; pendingFiniteMetadata.clear()}
        offers.clear(); advertised.clear(); vodPlaylists.clear(); actual.clear(); previousStartUs = null; discontinuityGate.reset(); growingClock.reset(); mediaToArchiveOffsetUs = null
        synchronized(capabilityLogAt) { capabilityLogAt.clear() }
        pssh?.fill(0); pssh = null; clearOutput = null; clearComposition.reset()
        compositionDispatcher.close()
    }

    private fun snapshot(group: String, format: Format?, startUs: Long?, count: Int, failure: CaptureFailure? = null, detail: String? = null) =
        F1DashFeedCapture.Snapshot(format?.width, format?.height, format?.codecs, startUs, count,
            if (clearOutput == true) clearComposition.status else ProtectedHevcLiveComposition.status(group),
            failure?.reason ?: detail, failure, actual.toMap(),
            mediaToArchiveOffsetUs?.let { offset ->
                (if (clearOutput == true) clearComposition.outputTiming() else ProtectedHevcLiveComposition.outputTiming(group))?.shifted(offset)
            })

    private suspend fun archiveCaptionSource(
        offer: Offer, programmeVideo: HlsMediaPlaylist, clockVideo: HlsMediaPlaylist, workers: Int = 1,
    ): ArchiveCaptionSource? {
        val master = offer.master ?: return null
        val subtitleGroup = offer.subtitleGroupId ?: return null
        val variant = master.variants.indexOfFirst { it.url == offer.uri && it.subtitleGroupId == subtitleGroup }
        if (variant < 0) return null
        val declared = master.subtitles.withIndex().filter { (_, rendition) ->
            rendition.groupId == subtitleGroup && rendition.url != null
        }.take(4)
        // A missing or protected alternate text playlist must not break clear
        // video startup. Only independently inspected finite clear offers join
        // the native archive merge; no request for encryption keys is made.
        val actual = mapArchiveFeedsBounded(declared, concurrency = workers) { entry ->
            coroutineContext.ensureActive()
            try {
                val uri = requireNotNull(entry.value.url)
                val proof = ArchiveProgrammeProofs.Request(uri.toString(),master,programmeVideo,clockVideo,
                    ArchiveProgrammeProofs.Kind.CAPTION)
                if (programmeVerified(proof)) return@mapArchiveFeedsBounded entry
                val media = runInterruptible { parse(uri, master) } as? HlsMediaPlaylist
                    ?: return@mapArchiveFeedsBounded null
                entry.takeIf { media.hasEndTag && media.segments.isNotEmpty() &&
                    ArchiveCaptionSource.matchesTimeline(media, programmeVideo, clockVideo) &&
                    media.segments.none { segment -> segment.drmInitData != null ||
                        segment.fullSegmentEncryptionKeyUri != null ||
                        segment.initializationSegment?.drmInitData != null ||
                        segment.initializationSegment?.fullSegmentEncryptionKeyUri != null } &&
                    media.tags.none { it.startsWith("#EXT-X-KEY:") && !it.contains("METHOD=NONE") } }
                    ?.also { rememberProgramme(proof,media) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                coroutineContext.ensureActive()
                android.util.Log.w("GrandVisorPlaybackOffer", "ARCHIVE_CAPTION_PROBE_FAILED type=${error.javaClass.simpleName}")
                null
            }
        }.filterNotNull()
        if (actual.isEmpty()) return null
        val keys = listOf(androidx.media3.common.StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_VARIANT, variant)) +
            actual.map { androidx.media3.common.StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_SUBTITLE, it.index) }
        val renditions = actual.map { (_, rendition) ->
            val language = app.grandvisor.CaptionPolicy.normalizeLanguage(rendition.format.language)
                .takeUnless { it == app.grandvisor.CaptionPolicy.AUTO } ?: "und"
            ArchiveCaptionRendition(requireNotNull(rendition.url), language,
                rendition.format.label?.takeIf { it.isNotBlank() }?.take(64) ?: language)
        }
        android.util.Log.i("GrandVisorPlaybackOffer", "ARCHIVE_CAPTION_SOURCE declaredRenditions=${renditions.size}")
        return ArchiveCaptionSource(Uri.parse(offer.feed.manifestUrl), keys, renditions)
    }

    private fun programmeVerified(request: ArchiveProgrammeProofs.Request): Boolean {
        val reuse = finiteReuse ?: return false
        val network = metadataScope() ?: return false
        if (!reuse.programmeVerified(request, network) || metadataScope() != network) return false
        actionTrace?.switchTiming?.metadataHit(A4SwitchTiming.Role.PROGRAMME)
        if (app.grandvisor.DiagnosticLogs.recording)
            android.util.Log.i("PitwallPlayback","CAMERA_TRACK_PROOF role=${request.kind} result=HIT")
        return true
    }

    private fun rememberProgramme(request: ArchiveProgrammeProofs.Request, media: HlsMediaPlaylist) {
        val reuse = finiteReuse ?: return
        val network = metadataScope() ?: return
        val key = FiniteArchiveMetadataReuse.PlaylistKey(request.uri,request.parent)
        val proof = synchronized(pendingFiniteMetadata) {
            val pending = pendingFiniteMetadata[key] ?: return
            // Never substitute this evidence for an HTTP response. Explicitly
            // fresh tracks still use the ordinary raw programme loader.
            if (!pending.snapshot || pending.playlist !== media || pending.rawScope != network) return
            pendingFiniteMetadata.remove(key)
            pending
        }
        reuse.rememberProgramme(request, network, proof.expires, media)
    }

    // Picker promotion is tried first; this also covers overlapping
    // foreground edits, programme tracks and unrelated picker receipts.
    private fun readPrerequisite(uri: Uri, network: Any?, role: A4SwitchTiming.Role,
                                 range: Pair<Long, Long>? = null,
                                 pickerStart:Long? = null,
                                 load: () -> CmafHttpReader.Response): CmafHttpReader.Response {
        fun open() = app.grandvisor.MediaRequestRole.withPrerequisite(load)
        if (network == null || finiteReuse == null) return open()
        if (metadataScope() != network) throw java.io.IOException("Archive metadata network changed")
        val flights = finiteReuse.metadataFlights() ?: throw java.io.IOException("Archive authorization ended")
        val cap = if (role != A4SwitchTiming.Role.INIT) MAX_MANIFEST_BYTES
            else if (speculativeMetadata) 64 * 1024 else MAX_INIT_BYTES
        return flights.readWithin(uri,network,role,range,metadataScope,actionTrace?.switchTiming,cap,false,pickerStart,::open)
    }

    // Media3 playlist objects use identity equality. Weak keys keep the
    // diagnostic receipts from retaining expired playlists.
    private val playlistReadReceipts = java.util.WeakHashMap<HlsPlaylist, F1DashFeedCapture.PrerequisiteRead>()

    private fun CmafHttpReader.Response.hlsPrerequisite(beginNs: Long) = observedRequest
        ?.takeIf { beginNs > 0L }?.let { F1DashFeedCapture.PrerequisiteRead(it,bytes.size,beginNs,System.nanoTime()) }

    private fun parse(uri: Uri, master: HlsMultivariantPlaylist? = null,
                      role: A4SwitchTiming.Role = A4SwitchTiming.Role.PROGRAMME,
                      lane: Int? = null, preparedResponse: ((HlsPlaylist, Long) -> Unit)? = null): HlsPlaylist {
        val key=FiniteArchiveMetadataReuse.PlaylistKey(uri.toString(),master)
        val store = preparedProgrammePlaylists
        finiteReuse?.playlistHit(key,speculativeMetadata,metadataScope(),requireNetworkScope=true,includeRaw=store!=null)?.let { hit ->
            val raw=hit.raw
            val admission=try {
                if (store != null && raw != null) store.remember(uri,raw,hit.expiresAtMs,hit.rawScope)
                else null
            } finally { raw?.fill(0) }
            if (store != null && app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                "ARCHIVE_PROGRAMME_PLAYLIST_STAGE store=${store.observationId} resource=${store.observationKey(uri)} result=${admission ?: "RAW_UNAVAILABLE"}")
            metadataSchedulerShadow?.cacheHit(1,false)
            actionTrace?.switchTiming?.metadataHit(role, lane, hit.storedAtNs)
            return hit.value
        }
        val acquisitionScope = store?.acquisitionScope() ?: metadataScope()
        val cameraPlaylist = role == A4SwitchTiming.Role.MASTER || role == A4SwitchTiming.Role.VIDEO_PLAYLIST
        if (cameraPlaylist && !speculativeMetadata && finiteReuse != null &&
            acquisitionScope != null && acquisitionScope == metadataScope()) {
            val receipt = finiteReuse.selectedReads
            val parent = receipt?.takeParent(key, acquisitionScope)
            if (parent != null && receipt === finiteReuse.selectedReads && acquisitionScope == metadataScope()) {
                // Publish to the shared cache only after normal finite clear
                // validation. Preserve the original absolute expiry and no raw body.
                synchronized(pendingFiniteMetadata) {
                    if (pendingFiniteMetadata.size < 24 && key !in pendingFiniteMetadata)
                        pendingFiniteMetadata[key] = PendingPlaylist(parent.value, parent.expiresAtMs,
                            ByteArray(0), acquisitionScope, snapshot = true)
                }
                receipt.consumedPlaylist()
                actionTrace?.switchTiming?.metadataHit(role, lane)
                if (app.grandvisor.DiagnosticLogs.recording)
                    android.util.Log.i("PitwallPlanT","PICKER_PARENT_CONSUMED role=$role")
                return parent.value
            }
        }
        var directResponse: CmafHttpReader.Response? = null
        var directReceipt: F1DashFeedCapture.PrerequisiteRead? = null
        val response = observeMetadataRead(1,key,acquisitionScope,MAX_MANIFEST_BYTES) {
            fun manifest(receipt:FiniteArchiveMetadataReuse.WarmReceipt?) = when {
                master == null -> receipt?.masterRead
                role == A4SwitchTiming.Role.VIDEO_PLAYLIST -> receipt?.variantRead
                else -> null
            }
            val picker = if (speculativeMetadata && acquisitionScope != null)
                manifest(finiteReuse?.pickerReads)?.takeIf { it.begin(uri,acquisitionScope) } else null
            val selected = if (!speculativeMetadata && acquisitionScope != null)
                manifest(finiteReuse?.selectedReads) else null
            val joinStart = if (selected != null) android.os.SystemClock.elapsedRealtime() else 0L
            val joined = if (selected != null && acquisitionScope != null)
                selected.join(uri, acquisitionScope, 1_800L, deferBusy = editingReplay) else null
            if (joined != null && selected === manifest(finiteReuse?.selectedReads) && acquisitionScope == metadataScope() &&
                (joined.metadataExpiresAtMs == 0L || joined.metadataExpiresAtMs > android.os.SystemClock.elapsedRealtime())) {
                if (app.grandvisor.DiagnosticLogs.recording)
                    android.util.Log.i("PitwallPlanT","PICKER_METADATA_JOINED role=$role bytes=${joined.bytes.size}")
                finiteReuse?.selectedReads?.joinedRead()
                actionTrace?.switchTiming?.metadataJoined(role, android.os.SystemClock.elapsedRealtime() - joinStart, lane)
                joined
            } else {
                joined?.bytes?.fill(0)
                joined?.closeCharge()
                var result: CmafHttpReader.Response? = null
                try {
                    readPrerequisite(uri, acquisitionScope, role, pickerStart=joinStart.takeIf { selected!=null }) {
                        val beginNs = if (cameraPlaylist && app.grandvisor.DiagnosticLogs.recording) System.nanoTime() else 0L
                        reader.read(uri, MAX_MANIFEST_BYTES,
                            speculative = speculativeMetadata,
                            cacheMetadata = finiteReuse!=null || acquisitionScope!=null || preparedResponse!=null,
                            switchRead = actionTrace?.switchTiming?.Read(role, lane=lane)).also {
                            directResponse = it
                            directReceipt = it.hlsPrerequisite(beginNs)
                        }
                    }.also { result = it }
                } finally {
                    picker?.finish(result,metadataScope())
                }
            }
        }
        val expiresAt = response.metadataExpiresAtMs
        try {
            if (ManifestProtocol.fromBody(response.bytes) == ManifestProtocol.DASH) throw ArchiveVodBackendRequired("DASH offer uses the existing CMAF/Widevine backend")
            if (ManifestProtocol.fromBody(response.bytes) != ManifestProtocol.HLS) throw PermanentCaptureException("Expected a real HLS playlist response")
            val snapshot = (finiteReuse?.snapshotsEnabled() == true ||
                speculativeMetadata && finiteReuse?.pickerSnapshotsEnabled() == true) &&
                response.snapshotUntilMs > android.os.SystemClock.elapsedRealtime() &&
                acquisitionScope != null && acquisitionScope == metadataScope() && response.uri == uri
            val parseKey = if (!snapshot && finiteReuse != null &&
                response.metadataFreshness == ArchiveResponseFreshness.Outcome.MISSING_LIFETIME &&
                response.uri == uri && acquisitionScope != null && acquisitionScope == metadataScope() &&
                response.bytes.size in 1..512*1024) key.forBody(response.bytes) else null
            if (parseKey != null && acquisitionScope != null) {
                store?.forget(uri)
                finiteReuse?.verifiedParse(parseKey,response.bytes,acquisitionScope)?.let { verified ->
                    finiteReuse.notePlaylistStoreNoFreshness(response.metadataFreshness)
                    return verified
                }
            }
            val parsed=(if (master == null) HlsPlaylistParser() else HlsPlaylistParser(master, null))
                .parse(response.uri, ByteArrayInputStream(response.bytes))
            if (response === directResponse) directReceipt?.let { receipt ->
                synchronized(playlistReadReceipts) {
                    if (playlistReadReceipts.size < 64) playlistReadReceipts[parsed] = receipt
                }
            }
            preparedResponse?.invoke(parsed, response.metadataExpiresAtMs)
            if (store != null) {
                val exact = response.uri == uri && response.metadataFreshness != ArchiveResponseFreshness.Outcome.URI_MISMATCH
                val finite = parsed is HlsMultivariantPlaylist || parsed is HlsMediaPlaylist && parsed.hasEndTag
                val admission = if (exact && finite)
                    store.remember(uri, response.bytes, expiresAt, acquisitionScope)
                else {
                    store.forget(uri)
                    PreparedArchivePlaylistStore.Admission.UNSUPPORTED_RESPONSE
                }
                if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                    "ARCHIVE_PROGRAMME_PLAYLIST_STAGE store=${store.observationId} resource=${store.observationKey(uri)} result=$admission exact=$exact finite=$finite " +
                        "kind=${if (parsed is HlsMultivariantPlaylist) "MASTER" else "MEDIA"} freshness=${response.metadataFreshness}")
            }
            val finite = parsed is HlsMultivariantPlaylist || parsed is HlsMediaPlaylist && parsed.hasEndTag
            if (finiteReuse != null && finite && response.metadataTtlMs <= 0L)
                finiteReuse.notePlaylistStoreNoFreshness(response.metadataFreshness)
            if (cameraPlaylist && speculativeMetadata && snapshot && finite && acquisitionScope != null &&
                response.bytes.size in 1..512*1024 && acquisitionScope == metadataScope())
                finiteReuse?.pickerReads?.stageParent(key, parsed, response.snapshotUntilMs, acquisitionScope)
            val shared = if (cameraPlaylist && speculativeMetadata && finite && response.uri == uri &&
                response.bytes.size in 1..512*1024 && acquisitionScope != null && acquisitionScope == metadataScope() &&
                (response.metadataTtlMs > 0 || snapshot) && shareSelectedPrerequisites?.invoke() == true) {
                finiteReuse?.publishSelectedPlaylist(key,parsed,if (snapshot) response.snapshotUntilMs else expiresAt,
                    response.bytes.takeUnless { snapshot },acquisitionScope) == true
            } else false
            if(!shared&&finiteReuse!=null&&finite&&response.uri==uri&&(response.metadataTtlMs>0 || parseKey!=null || snapshot)){
                synchronized(pendingFiniteMetadata){
                    if(pendingFiniteMetadata.size<24 && response.bytes.size<=512*1024 &&
                        pendingFiniteMetadata.values.sumOf { it.sourceSize } + response.bytes.size <= 2*1024*1024)
                        // A parsed snapshot can never serve an HTTP read. Keep
                        // the admission weight, skip the full raw body copy.
                        pendingFiniteMetadata.put(parseKey ?: key,PendingPlaylist(parsed,
                            if (snapshot) response.snapshotUntilMs else expiresAt,
                            if (snapshot) ByteArray(0) else response.bytes.copyOf(),
                            acquisitionScope.takeIf { it != null && it == metadataScope() },
                            snapshot,response.bytes.size))?.raw?.fill(0)
                }
            }
            return parsed
        } finally { response.bytes.fill(0) }
    }

    /** A channel label is a UI identity, not an authorized manifest identity.
     * Reuse a parsed ladder only for the exact still-selected offer URL. */
    private fun authorizedOffers(feed: F1DashFeedCapture.Feed, heights: IntRange? = null,
                                 preferredTarget: Int? = null,
                                 preparedResponse: ((HlsPlaylist, Long) -> Unit)? = null): List<Offer> {
        fun fitting(ladder: Ladder): List<Offer> {
            if (ladder.remainingMaster == null) return ladder.variants
            if (heights != null && ladder.variants.none { it.format == null || it.format.height in heights })
                return expandAlternative(ladder)
            // An AVC primary may authorize a low-only sibling first. Probe the
            // remaining sibling once for a requested camera rung. Keep the
            // viable first ladder on optional I/O failure, never on cancellation.
            if (preferredTarget != null && preferredTarget > 0 &&
                ladder.variants.none { it.format == null || it.format.height == preferredTarget })
                return expandAlternative(ladder, preparedResponse, optional = true)
            return ladder.variants
        }
        val priorLadder = offers[feed.label]
        val cached = priorLadder?.takeIf { entry ->
            entry.handoffEpoch == null || (entry.request == feed && entry.current())
        }
        if (preparedResponse == null && cached != null && cached.request.manifestUrl == feed.manifestUrl &&
            cached.request.alternativeManifestUrls == feed.alternativeManifestUrls) {
            val current = if (cached.request == feed) cached else Ladder(feed, cached.variants, cached.remainingMaster, cached.transientSibling)
            if (current !== cached) offers[feed.label] = current
            return fitting(current)
        }
        val variants = try {
            loadOffers(feed, preparedResponse = preparedResponse)
        } catch (ordinary: AvcOnlyHlsOffer) {
            // Only a positive codec rejection permits trying a sibling. Preserve
            // the original source identity for ordinary playback on failure.
            var selected: List<Offer>? = null
            for (url in feed.alternativeManifestUrls) {
                try {
                    val sibling = feed.copy(manifestUrl = url, alternativeManifestUrls = emptyList())
                    selected = loadOffers(sibling, requireMaster = true, preparedResponse = preparedResponse)
                    break
                } catch (_: PermanentCaptureException) {
                    // This master has no usable rendition. Other explicitly
                    // supplied masters may still qualify. Never retry I/O here.
                    continue
                } catch (e: java.io.InterruptedIOException) {
                    throw e
                } catch (_: java.io.IOException) {
                    throw ordinary
                }
            }
            selected ?: throw ordinary
        }
        val urls = feed.alternativeManifestUrls
        val remaining = if (urls.size == 2 && variants.first().feed.manifestUrl == urls.first() &&
            urls.first() != feed.manifestUrl && urls.last() != urls.first()) urls.last() else null
        // Carry only the optional failure identity, never expired offers.
        val deferred = remaining != null && preparedResponse == null && priorLadder?.request == feed &&
            priorLadder.transientSibling == remaining
        val ladder = if (deferred) Ladder(feed, variants, transientSibling = remaining)
            else Ladder(feed, variants, remaining)
        offers[feed.label] = ladder
        return fitting(ladder)
    }

    /** Only a proven AVC primary can reach this path. Each rendition carries
     * its own master for relative URIs, audio, captions and metadata reuse. */
    private fun expandAlternative(ladder: Ladder,
                                  preparedResponse: ((HlsPlaylist, Long) -> Unit)? = null,
                                  optional: Boolean = false): List<Offer> {
        val url = ladder.remainingMaster ?: return ladder.variants
        val feed = ladder.request
        val prior = advertised[feed.label].orEmpty()
        var transientSibling: String? = null
        val extra = try {
            loadOffers(feed.copy(manifestUrl = url, alternativeManifestUrls = emptyList()), requireMaster = true,
                preparedResponse = preparedResponse)
        } catch (_: PermanentCaptureException) {
            emptyList()
        } catch (e: java.net.SocketTimeoutException) {
            if (!optional || Thread.currentThread().isInterrupted) throw e
            transientSibling = url
            emptyList()
        } catch (e: java.io.InterruptedIOException) {
            throw e
        } catch (e: java.io.IOException) {
            if (Thread.currentThread().isInterrupted) throw e
            if (!optional) throw AvcOnlyHlsOffer(feed)
            if (CaptureFailure.from(e).retryable) transientSibling = url
            emptyList()
        }
        advertised[feed.label] = (prior + advertised[feed.label].orEmpty()).distinct()
        val combined = ladder.variants + extra
        offers[feed.label] = Ladder(feed, combined, transientSibling = transientSibling)
        return combined
    }

    private fun declaredHevc(format: Format): Boolean =
        format.width > 0 && format.height > 0 && format.codecs?.split(',')?.any { codec ->
            MimeTypes.getMediaMimeType(codec.trim()) == MimeTypes.VIDEO_H265
        } == true

    private fun loadOffers(feed: F1DashFeedCapture.Feed, requireMaster: Boolean = false,
                           preparedResponse: ((HlsPlaylist, Long) -> Unit)? = null): List<Offer> {
        val playlist = parse(Uri.parse(feed.manifestUrl),role = A4SwitchTiming.Role.MASTER,
            lane = traceLanes[feed.label], preparedResponse = preparedResponse)
        actual[feed.label] = ManifestProtocol.HLS
        android.util.Log.i("GrandVisorPlaybackOffer", "${feed.label}: actualManifest=HLS acquisition=NATIVE_HLS_CMAF")
        return when (playlist) {
            is HlsMultivariantPlaylist -> {
                HevcArchiveTrace.emit("HLS_MASTER") { "feed=${feed.label.hashCode()} ${HevcArchiveTrace.master(playlist)}" }
                val playable = playlist.variants.filter { it.format.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 }
                val videoCodecs = playable.mapNotNull { variant ->
                    val format = variant.format
                    val codecs = format.codecs.orEmpty().split(',').mapNotNull {
                        MimeTypes.getMediaMimeType(it.trim())
                    }.filter(MimeTypes::isVideo)
                    codecs.takeIf { it.isNotEmpty() || format.width > 0 || format.height > 0 }
                }
                if (videoCodecs.isNotEmpty() && videoCodecs.all { codecs ->
                        codecs.isNotEmpty() && codecs.all { it == MimeTypes.VIDEO_H264 }
                    }) throw AvcOnlyHlsOffer(feed)
                val variants = playable.filter { declaredHevc(it.format) }
                // Preserve the complete authorized HEVC ladder, before the current
                // quality cap. Otherwise a 540p selection would hide 1080p forever.
                advertised[feed.label] = variants.map { it.format.width to it.format.height }.distinct()
                variants.filter { it.format.height <= maximumHeight }
                    .map { Offer(feed, it.url, it.format, playlist, it.audioGroupId, it.subtitleGroupId) }
                    .ifEmpty { throw PermanentCaptureException("${feed.label}: HLS offers no supported HEVC variant") }
            }
            is HlsMediaPlaylist -> {
                if (requireMaster) throw PermanentCaptureException("Alternative lacks a declared HEVC ladder")
                advertised[feed.label] = emptyList()
                if (playlist.hasEndTag) vodPlaylists[FiniteArchiveMetadataReuse.PlaylistKey(playlist.baseUri, null)] = playlist
                listOf(Offer(feed, Uri.parse(playlist.baseUri), null, null))
            }
            else -> throw PermanentCaptureException("${feed.label}: unsupported HLS playlist")
        }
    }

    private fun chooseCommon(perFeed: List<List<Offer>>, preferredHeight: Int? = null, feedCount: Int = perFeed.size, minimumHeight: Int = 0, manualHeight: Int? = null, allowLocalCompatibleRung:Boolean=false): List<Offer> {
        // A direct media playlist has no rendition declarations; hvcC validates it later.
        val declared = perFeed.filter { list -> list.any { it.format != null } }
        if (declared.isEmpty()) return perFeed.map { it.first() }
        val common = declared.map { list -> list.map { it.format!!.width to it.format.height }.toSet() }.reduce { a, b -> a intersect b }
        val costs = if (autoBandwidthBps != null && declared.size == perFeed.size)
            HevcArchiveRenditionPlan.aggregateBitrates(declared.map { variants ->
                variants.mapNotNull { offer -> offer.format?.let { Triple(it.width, it.height, it.bitrate) } }
            }) else emptyMap()
        if (!allowLocalCompatibleRung && manualHeight != null && declared.all { list -> list.any { it.format?.height == manualHeight } } &&
            common.none { it.second == manualHeight })
            throw PermanentCaptureException("Requested ${manualHeight}p feeds have incompatible advertised geometries")
        val size = (if (manualHeight != null)
            if(allowLocalCompatibleRung)HevcArchiveRenditionPlan.chooseLocalCompatible(common,manualHeight,minimumHeight,feedCount,maximumOutputWidth)
            else HevcArchiveRenditionPlan.chooseManual(common, manualHeight, minimumHeight, feedCount, maximumOutputWidth)
        else HevcArchiveRenditionPlan.choose(common, preferredHeight, minimumHeight, feedCount, maximumOutputWidth,
            costs, autoBandwidthBps))
            ?: throw PermanentCaptureException(if (manualHeight != null)
                "Requested ${manualHeight}p has no compatible common HEVC rendition; choose another quality or fewer feeds."
                else if (minimumHeight > 0)
                "No common HEVC rendition of at least ${minimumHeight}p fits $feedCount feeds. Try fewer feeds or select a lower quality."
                else "No common HEVC rendition fits $feedCount feeds in the composed picture; choose fewer feeds or a lower source rendition")
        if(allowLocalCompatibleRung&&manualHeight!=null&&size.second<manualHeight)
            android.util.Log.i("GrandVisorSingleDecoder","LOCAL_ATLAS_COMPATIBLE_RUNG requested=${manualHeight}p selected=${size.second}p feeds=$feedCount preferenceUnchanged=true")
        return perFeed.map { list -> list.filter { it.format == null || it.format.width == size.first && it.format.height == size.second }
            .maxByOrNull { it.format?.bitrate ?: 0 } ?: throw PermanentCaptureException("HLS common HEVC rendition unavailable") }
    }

    /** Each user-selected feed gets its own rendition. No decoder/player is allocated here. */
    // A compressed spare and its foreground request must agree on the
    // advertised representation, including tie-breaking at a shared height.
    private fun initialCameraOffer(ladder: List<Offer>, minimum: Int, ceiling: Int): Offer? {
        val height = app.grandvisor.CameraDemand.smallHeight(ladder.mapNotNull {
            it.format?.takeIf { format -> format.width > 0 }?.height
        }, minimum, ceiling) ?: return null
        return ladder.filter { it.format?.height == height && it.format.width > 0 }
            .maxByOrNull { it.format?.bitrate ?: 0 }
    }

    private fun chooseIndividual(perFeed: List<List<Offer>>, heights: Map<String, Int>,
                                 defaultHeight: Int, minimumHeight: Int): List<Offer> = perFeed.map { variants ->
        val label = variants.first().feed.label
        val requested = heights[label]?.takeIf { it > 0 } ?: defaultHeight
        variants.filter { it.format == null ||
            (it.format.height in minimumHeight..requested && it.format.width > 0) }
            .maxWithOrNull(compareBy<Offer> { it.format?.height ?: requested }
                .thenBy { it.format?.bitrate ?: 0 })
            ?: throw PermanentCaptureException("$label has no available HEVC rendition at or below ${requested}p")
    }

    private fun rollingKey(offer: Offer, playlist: HlsMediaPlaylist,
                           segment: HlsMediaPlaylist.Segment, init: Init): RollingSourceHistory.Key? =
        if (!playlist.hasProgramDateTime || !init.exactResponse) null else RollingSourceHistory.Key(
            offer.feed.manifestUrl, playlist.baseUri,
            UriUtil.resolveToUri(playlist.baseUri, segment.url), segment.byteRangeOffset, segment.byteRangeLength,
            init.uri, init.offset, init.length, playlist.startTimeUs + segment.relativeStartTimeUs,
            segment.durationUs, (playlist.discontinuitySequence + segment.relativeDiscontinuitySequence).toLong())

    // A separate speculative reader holds only origin bytes. The foreground
    // must re-establish this exact key, init identity and all composition proofs.
    internal suspend fun warmRollingA13(feed: F1DashFeedCapture.Feed, positionMs: Long,
                                         token: Any, current: () -> Boolean, live: Boolean, clear: Boolean): Int? =
        runInterruptible(Dispatchers.IO) {
            val history = rollingSources ?: return@runInterruptible null
            val network = rollingAuthority?.network?.invoke()?.takeIf { it.known } ?: return@runInterruptible null
            fun admitted() = current() && !Thread.currentThread().isInterrupted &&
                network == app.grandvisor.DefaultNetworkEpoch.snapshot() &&
                app.grandvisor.MediaOriginRecovery.programmeReads.get() == 0
            if (!admitted()) return@runInterruptible null
            val ladder = authorizedOffers(feed, 1..1080, preferredTarget = 270)
            val height = app.grandvisor.CameraReadPolicy.a13InitialHeight(ladder.mapNotNull {
                it.format?.takeIf { format -> format.width > 0 }?.height
            }) ?: return@runInterruptible null
            val offer = ladder.filter { it.format?.height == height && it.format.width > 0 }
                .maxByOrNull { it.format?.bitrate ?: 0 } ?: return@runInterruptible null
            if (!admitted()) return@runInterruptible null
            val playlist = loadMedia(offer)
            if (playlist.hasEndTag == live || !playlist.hasProgramDateTime || playlist.segments.isEmpty())
                return@runInterruptible null
            val window = if (live) PublishedMediaWindow.hls(playlist) ?: return@runInterruptible null else null
            val sourceMs = if (window != null) app.grandvisor.A13WarmPolicy.livePosition(positionMs,
                playlist.startTimeUs / 1000L, window.firstMs, window.endMs) ?: return@runInterruptible null else positionMs
            if (sourceMs !in 0 until (playlist.durationUs + 999L) / 1000L) return@runInterruptible null
            val index = probeSegmentIndexes(listOf(offer), listOf(playlist), sourceMs, feed.label).single()
            val centre = playlist.segments[index]
            if (!admitted() || centre.hasGapTag || centre.fullSegmentEncryptionKeyUri != null)
                return@runInterruptible null
            if (clear && (playlist.protectionSchemes != null || centre.drmInitData != null ||
                    centre.initializationSegment?.drmInitData != null || offer.master?.sessionKeyDrmInitData?.isNotEmpty() == true))
                return@runInterruptible null
            val init = loadInit(offer, playlist, centre)
            val track = init.report.tracks.singleOrNull { it.handler == "vide" } ?: return@runInterruptible null
            if (track.encrypted == clear || init.report.errors.isNotEmpty()) return@runInterruptible null
            val here = rollingKey(offer, playlist, centre, init) ?: return@runInterruptible null
            val indices = listOf(index, index + 1, index - 1)
            history.advanceA13(token, here.manifest, indices.mapNotNull { i ->
                playlist.segments.getOrNull(i)?.let { playlist.startTimeUs + it.relativeStartTimeUs }
            }.toSet())
            for (i in indices) {
                if (!admitted()) break
                val segment = playlist.segments.getOrNull(i) ?: continue
                if (segment.hasGapTag || segment.fullSegmentEncryptionKeyUri != null || clear && segment.drmInitData != null ||
                    segment.relativeDiscontinuitySequence != centre.relativeDiscontinuitySequence ||
                    segment.initializationSegment !== centre.initializationSegment) continue
                val key = rollingKey(offer, playlist, segment, init) ?: continue
                if (history.hasA13(token, key, init.rollingId)) continue
                val response = reader.read(key.media, minOf(MAX_MEDIA_BYTES, 2 * 1024 * 1024),
                    key.mediaOffset, key.mediaLength, speculative = true, cacheMetadata = true,
                    validateContainerFraming = true, recoveryPriority = app.grandvisor.OriginRecoveryPriority.PREPARATION,
                    playbackReadCancelled = { !admitted() })
                try {
                    if (admitted() && response.uri == key.media &&
                        response.metadataFreshness == ArchiveResponseFreshness.Outcome.FRESH) {
                        val body = RollingSourceHistory.Body(response.bytes, init.rollingId, response.metadataExpiresAtMs)
                        val start = if (live) key.startUs else segment.relativeStartTimeUs
                        if (clear) history.publishClearA13(token, key, body, network, init.bytes, feed.label, start, height)
                        else history.publishA13(token, key, body, network, init.bytes, feed.label, start, height)
                    }
                } finally { response.bytes.fill(0) }
            }
            height.takeIf { admitted() && history.hasA13(token, here, init.rollingId) }
        }

    internal suspend fun preparePublishedFeed(feed: F1DashFeedCapture.Feed, replay:Boolean=false): RollingFeedPreparation? =
        runInterruptible(Dispatchers.IO) {
            val started = android.os.SystemClock.elapsedRealtime()
            val authority = rollingAuthority
            val network = authority?.network()
            var expiry: Long? = null
            var direct: HlsMediaPlaylist? = null
            val manual = feed.preferredHeight?.takeIf { it > 0 }
            if (manual != null && manual > maximumHeight) return@runInterruptible null
            val offers = authorizedOffers(feed, preferredTarget = manual, preparedResponse = { playlist, expires ->
                expiry = minOf(expiry ?: expires, expires)
                direct = playlist as? HlsMediaPlaylist
            })
            val selected = chooseCommon(listOf(offers), preferredHeight = autoPreferredHeight,
                minimumHeight = minimumCaptureHeight, manualHeight = manual).singleOrNull() ?: return@runInterruptible null
            val masterExpiry = expiry ?: 0L
            var mediaExpiry: Long? = null
            val playlist = direct?.takeIf { selected.master == null && it.baseUri == selected.uri.toString() }
                ?.also { mediaExpiry = masterExpiry }
                ?: loadMedia(selected) { _, expires -> mediaExpiry = expires }
            val window = if (replay) {
                if (!playlist.hasEndTag || playlist.durationUs <= 0L || playlist.segments.isEmpty()) return@runInterruptible null
                PublishedMediaWindow(playlist.startTimeUs/1000L, Math.addExact(playlist.startTimeUs,playlist.durationUs)/1000L)
            } else PublishedMediaWindow.hls(playlist) ?: return@runInterruptible null
            val now = android.os.SystemClock.elapsedRealtime()
            val deadline = minOf(masterExpiry, mediaExpiry ?: 0L,
                started + app.grandvisor.PickerWarmSelectionPolicy.PICKER_BUDGET_MS)
            val handoff = if (authority != null && network != null && deadline > now && network.known &&
                network == authority.network()) {
                val sibling = this@F1HlsFeedCapture.offers[feed.label]
                    ?.takeIf { it.request == feed && it.variants === offers }?.transientSibling
                val prepared = PreparedOffers(offers, selected, playlist, deadline,
                    advertised[feed.label].orEmpty(), maximumHeight, window, sibling, network)
                RollingFeedHandoff(feed, authority, network, started, deadline, window, prepared)
            } else null
            PublishedInput(window, handoff)
        }

    private fun takePublished(feed: F1DashFeedCapture.Feed, positionUtcMs: Long?,
                              published: List<RollingFeedPreparation>): PreparedOffers? {
        val authority = rollingAuthority ?: return null
        val network = authority.network()
        val now = android.os.SystemClock.elapsedRealtime()
        for (candidate in published.filterIsInstance<PublishedInput>()) {
            val prepared = candidate.handoff?.take(feed, authority, network, now, positionUtcMs) ?: continue
            // Preparation and consumption may have different caps. If the
            // producer omitted usable variants, resolve the full master again.
            if (prepared.dimensions.any { it.second > prepared.captureLimit && it.second <= maximumHeight }) continue
            val fitting = prepared.offers.filter { it.format == null || it.format.height <= maximumHeight }
            val selectedIndex = fitting.indexOfFirst { it === prepared.selected }
            if (selectedIndex < 0) continue
            actual[feed.label] = ManifestProtocol.HLS
            advertised[feed.label] = prepared.dimensions
            val rebound = fitting.map { it.copy(feed = it.feed.copy(label = feed.label)) }
            return prepared.copy(offers = rebound, selected = rebound[selectedIndex])
        }
        return null
    }

    private fun loadMedia(offer: Offer, preparedResponse: ((HlsPlaylist, Long) -> Unit)? = null): HlsMediaPlaylist {
        val key = FiniteArchiveMetadataReuse.PlaylistKey(offer.uri.toString(), offer.master)
        val playlist = vodPlaylists[key] ?: run {
            val parsed = parse(offer.uri, offer.master, A4SwitchTiming.Role.VIDEO_PLAYLIST,
                traceLanes[offer.feed.label], preparedResponse) as? HlsMediaPlaylist
                ?: throw PermanentCaptureException("HLS variant did not return a media playlist")
            if (parsed.hasEndTag) vodPlaylists[key] = parsed
            parsed
        }
        observeMediaCapability(offer, playlist)
        return playlist
    }

    private fun observeMediaCapability(offer: Offer, playlist: HlsMediaPlaylist) {
        if (!app.grandvisor.DiagnosticLogs.recording) return
        val now = android.os.SystemClock.elapsedRealtime()
        val height = offer.format?.height ?: -1
        val key = offer.feed.label to height
        val emit = synchronized(capabilityLogAt) {
            val previous = capabilityLogAt[key]
            if (previous != null && now - previous < 30_000L) false
            else {
                if (previous == null && capabilityLogAt.size >= 24)
                    capabilityLogAt.remove(capabilityLogAt.keys.first())
                capabilityLogAt[key] = now
                true
            }
        }
        if (!emit) return
        HevcArchiveTrace.emit("HLS_MEDIA") {
            "feed=${offer.feed.label.hashCode()} ${HevcArchiveTrace.media(playlist, offer.format)}"
        }
        // Sample both the beginning and end of finite media; rolling windows
        // are observed at their current edge. Never copy playlist bodies or URIs.
        // Scan the entire ordinary replay playlist when bounded. Larger
        // playlists retain both ends, and explicitly disclose sampling.
        val segments = if (playlist.segments.size <= 4096) playlist.segments
            else playlist.segments.take(2048) + playlist.segments.takeLast(2048)
        val sample = PlanSPartCapabilityAccumulator()
        fun inspect(parts: List<HlsMediaPlaylist.Part>) {
            for (part in parts.take(64)) sample.observe(
                independent = part.isIndependent, preload = part.isPreload,
                gap = part.hasGapTag, durationUs = part.durationUs,
                hasMap = part.initializationSegment != null,
                hasRange = part.byteRangeLength > 0L,
                encrypted = part.drmInitData != null || part.fullSegmentEncryptionKeyUri != null)
        }
        var mappedSegments = 0
        var rangedSegments = 0
        var protectedSegments = 0
        var gapSegments = 0
        segments.forEach { segment ->
            if (segment.initializationSegment != null) mappedSegments++
            if (segment.byteRangeLength > 0L) rangedSegments++
            if (segment.drmInitData != null || segment.fullSegmentEncryptionKeyUri != null) protectedSegments++
            if (segment.hasGapTag) gapSegments++
            inspect(segment.parts)
        }
        inspect(playlist.trailingParts)
        android.util.Log.i("PitwallPlanS", "S37_HLS_CAPABILITY feed=${offer.feed.label} height=$height " +
            "finite=${playlist.hasEndTag} segments=${playlist.segments.size} sampledSegments=${segments.size} " +
            "segmentTargetUs=${playlist.targetDurationUs} partTargetUs=${playlist.partTargetDurationUs} " +
            "independentSegmentsDeclared=${playlist.hasIndependentSegments} trailingParts=${playlist.trailingParts.size} " +
            "programDateTime=${playlist.hasProgramDateTime} discontinuitySequence=${playlist.discontinuitySequence} " +
            "sampledDiscontinuities=${segments.map{it.relativeDiscontinuitySequence}.distinct().size} " +
            "playlistDrm=${playlist.protectionSchemes != null} blockReload=${playlist.serverControl.canBlockReload} " +
            "mappedSegments=$mappedSegments rangedSegments=$rangedSegments protectedSegments=$protectedSegments gapSegments=$gapSegments " +
            "sampleCapped=${segments.size < playlist.segments.size || segments.any{it.parts.size > 64} || playlist.trailingParts.size > 64} " +
            sample.diagnosticFields() + " rapCompatibility=UNVERIFIED physicalPublication=NOT_TESTED")
    }

    private fun loadInit(offer: Offer, playlist: HlsMediaPlaylist, segment: HlsMediaPlaylist.Segment,
                         stageOnly: Boolean = false): Init {
        val map = segment.initializationSegment ?: throw PermanentCaptureException("${offer.feed.label}: HLS has no EXT-X-MAP; MPEG-TS is not HEVC CMAF")
        val uri = UriUtil.resolveToUri(playlist.baseUri, map.url)
        val acquisitionScope=metadataScope()
        synchronized(initializations) {
            val active = initializations[offer.feed.label]
            if (active != null && active.uri == uri && active.offset == map.byteRangeOffset &&
                active.length == map.byteRangeLength) {
                if (!stageOnly) {
                    metadataSchedulerShadow?.cacheHit(2,true)
                    return active
                }
                // A different representation or discontinuity can share
                // this label and map URI. The optional candidate owns a
                // private response and never borrows the incumbent storage.
            }
        }
        val key=FiniteArchiveMetadataReuse.InitKey(uri.toString(),map.byteRangeOffset,map.byteRangeLength)
        // The shared init key has no representation or period. A staged
        // alternate must not change its recency or consume a picker receipt.
        val hit=if(playlist.hasEndTag && !stageOnly)
            finiteReuse?.initializationHit(key,speculativeMetadata,acquisitionScope)
            else null
        val reused=hit?.bytes
        val initCap=if(speculativeMetadata)64*1024 else MAX_INIT_BYTES
        var directResponse: CmafHttpReader.Response? = null
        var directReceipt: F1DashFeedCapture.PrerequisiteRead? = null
        val response=if(reused==null)observeMetadataRead(2,key,acquisitionScope,initCap) {
            val range = map.byteRangeOffset to map.byteRangeLength
            val producer = if (speculativeMetadata && acquisitionScope != null)
                finiteReuse?.pickerReads?.initRead?.takeIf { it.begin(uri,acquisitionScope,range) } else null
            // A promoted picker may still own this very init. A producer
            // cannot wait on the receipt it must finish itself.
            val selected = if (speculativeMetadata || stageOnly) null else finiteReuse?.selectedReads
            val joinStart = if (selected != null) android.os.SystemClock.elapsedRealtime() else 0L
            val joined = if (acquisitionScope != null && playlist.hasEndTag)
                selected?.initRead?.join(uri,acquisitionScope,1800L,range, deferBusy = editingReplay) else null
            if (joined != null && selected === finiteReuse?.selectedReads && acquisitionScope == metadataScope() &&
                (joined.metadataExpiresAtMs == 0L || joined.metadataExpiresAtMs > android.os.SystemClock.elapsedRealtime())) {
                selected?.joinedRead()
                actionTrace?.switchTiming?.metadataJoined(A4SwitchTiming.Role.INIT, android.os.SystemClock.elapsedRealtime() - joinStart, traceLanes[offer.feed.label])
                joined
            } else {
                joined?.bytes?.fill(0)
                joined?.closeCharge()
                var result:CmafHttpReader.Response? = null
                try {
                    readPrerequisite(uri, acquisitionScope.takeIf { playlist.hasEndTag },
                        A4SwitchTiming.Role.INIT, range, joinStart.takeIf { selected!=null }) {
                        val beginNs = if (app.grandvisor.DiagnosticLogs.recording) System.nanoTime() else 0L
                        reader.read(uri,initCap,map.byteRangeOffset,map.byteRangeLength,
                            speculative=speculativeMetadata,cacheMetadata=finiteReuse!=null&&playlist.hasEndTag,
                            switchRead = actionTrace?.switchTiming?.Read(A4SwitchTiming.Role.INIT, lane=traceLanes[offer.feed.label])).also {
                            directResponse = it
                            directReceipt = it.hlsPrerequisite(beginNs)
                        }
                    }.also { result=it }
                } finally { producer?.finish(result,metadataScope()) }
            }
        }else null
        // Preserve the original server freshness deadline through parsing
        // and sidecar/video preparation. Never recreate a fresh relative TTL.
        val expiresAt = response?.takeIf { it.uri == uri }?.let {
            if ((finiteReuse?.snapshotsEnabled() == true || speculativeMetadata &&
                    finiteReuse?.pickerSnapshotsEnabled() == true) && it.snapshotUntilMs > 0L &&
                acquisitionScope != null && acquisitionScope == metadataScope()) it.snapshotUntilMs
            else it.metadataExpiresAtMs
        } ?: 0L
        val bytes=reused?:requireNotNull(response).bytes
        try {
            val report = CmafBoxInspector.inspect(bytes)
            HevcArchiveTrace.emit("HLS_INIT") {
                "feed=${offer.feed.label.hashCode()} readId=${response?.diagnosticReadId} " +
                    "height=${offer.format?.height} fps=${offer.format?.frameRate} cached=${hit != null} bytes=${bytes.size} ${HevcArchiveTrace.initialization(report)}"
            }
            if (report.errors.isNotEmpty() || !report.initializationSegmentPresent) throw PermanentCaptureException("${offer.feed.label}: invalid HLS CMAF initialization")
            if (!stageOnly) hit?.confirmValidated(metadataScope())
            if (!stageOnly && hit != null) actionTrace?.switchTiming?.metadataHit(A4SwitchTiming.Role.INIT,
                traceLanes[offer.feed.label], hit.storedAtNs.takeIf {
                    acquisitionScope != null && acquisitionScope == metadataScope()
                })
            if(hit!=null)metadataSchedulerShadow?.cacheHit(2,false)
            val init = Init(uri, map.byteRangeOffset, map.byteRangeLength, bytes, report,
                expiresAt,acquisitionScope.takeIf{it!=null && it==metadataScope()},hit != null || response?.uri == uri)
                .also {
                    it.cacheHit = hit != null
                    if (response != null && response === directResponse) it.observedRead = directReceipt
                }
            if (!stageOnly) synchronized(initializations) {
                initializations.put(offer.feed.label,init)
            }?.bytes?.fill(0)
            return init
        } catch (error: Throwable) { bytes.fill(0); throw error }
    }

    private fun rememberPssh(data: DrmInitData?) {
        if (pssh != null || data == null) return
        for (i in 0 until data.schemeDataCount) {
            val entry = data[i]
            if (entry.uuid == C.WIDEVINE_UUID && entry.data != null) { pssh = entry.data!!.copyOf(); return }
        }
    }

    internal companion object {
        const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
        const val MAX_INIT_BYTES = 2 * 1024 * 1024
        const val MAX_MEDIA_BYTES = 8 * 1024 * 1024
    }
}
