package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange.Block as CameraBlock

import app.grandvisor.tiled.NativeStitchingSelection

import androidx.media3.common.C
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.ui.platform.AndroidUiDispatcher
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.foundation.lazy.LazyListState
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.Calendar
import kotlin.math.abs
import app.grandvisor.tiled.ProtectedHevcLiveComposition
import app.grandvisor.tiled.F1DashFeedCapture
import app.grandvisor.tiled.ArchiveCompositionStartup
import app.grandvisor.tiled.F1ArchiveFeedCapture
import app.grandvisor.tiled.ArchiveBufferPolicy

private fun Channel.key() = channelId ?: -1

/** The sheet for choosing which of a session's feeds to watch. */
/** [live]: on air now, so the sheet asks whether to start live or from the beginning. */
class FeedPicker(val contentId: Long, val title: String, val live: Boolean = false) {
    var channels by mutableStateOf<List<Channel>?>(null)
    var error by mutableStateOf<String?>(null)
    /** New feeds to start. */
    val selected = mutableStateListOf<Channel>()
    internal var undoReservation: RetainedArchiveProjection.PickerReservation? = null
    /** Feeds on screen that were unpicked, to make room. */
    val removing = mutableStateListOf<Channel>()
    /** Shown under the title when a pick doesn't fit. */
    var note by mutableStateOf<String?>(null)
}

class AppState(
    private val context: Context,
    private val scope: CoroutineScope,
    private val userAgent: String,
    private val chromeMajor: String,
    private val openLogin: () -> Unit,
) {
    // Initialized before the thermal listener and its eager startup notice.
    // An init block below must not access a Compose delegated property before
    // the declaration that creates its delegate has executed.
    var message by mutableStateOf<String?>(null)
        private set

    private var api = F1TvApi(userAgent, chromeMajor)
    private val playbackWork = PlaybackWorkCoordinator()
    private var archiveAudioSelectionJob: Job? = null
    private var pendingArchiveAudioIntent:PendingArchiveAudioIntent?=null
    private val timingWork = TimingWorkCoordinator()
    var singleDecoderDiagnostic by mutableStateOf<String?>(null)
        private set
    /** Attempt-scoped diagnostics must not outlive the decoder/session that produced them. */
    private val compositionDiagnosticOwner = CompositionDiagnosticOwner()
    private fun invalidateCompositionDiagnostic() {
        compositionDiagnosticOwner.invalidate()
        singleDecoderDiagnostic = null
    }
    // Diagnostics must include staged and detached owners until the terminal
    // player release is confirmed, not merely the current requested tiles.
    private val playbackOwners = mutableStateListOf<FeedPlayer>()
    private data class DeferredSourceScope(val contentId:Long, val channel:Channel, val stream:PlayInfo,
        val apiOwner:Any, val token:String?, val entitlement:String?, val offer:Any?)
    private val deferredSourceScopes = java.util.IdentityHashMap<FeedPlayer,DeferredSourceScope>()

    private fun trackDeferredSource(feed:FeedPlayer, contentId:Long, channel:Channel) {
        if (feed.isDescriptorOnly) deferredSourceScopes[feed] = DeferredSourceScope(contentId, channel,
            feed.sourceStream, api, api.ascendon, api.entitlement, sessions[contentId])
    }

    private fun ownsDeferredSource(tile:Tile):Boolean {
        val scope = deferredSourceScopes[tile.feed] ?: return false
        return tile in tiles && tile.contentId == scope.contentId && tile.channel == scope.channel &&
            tile.feed.sourceStream === scope.stream && api === scope.apiOwner && api.ascendon == scope.token &&
            api.entitlement == scope.entitlement && sessions[scope.contentId] === scope.offer &&
            auth == AuthState.SIGNED_IN
    }
    internal val avcCodecs = app.grandvisor.tiled.AvcCodecOwners()
    val observedActiveVideoDecoders: Int get() {
        var total = avcCodecs.count
        for (owner in playbackOwners) if (!owner.terminalPlayerReleased) total += owner.activeVideoDecoderCount
        // Offline harness tiles are not constructed via makeFeed.
        for (tile in tiles) if (tile.feed !in playbackOwners && !tile.feed.terminalPlayerReleased)
            total += tile.feed.activeVideoDecoderCount
        return total
    }
    // Compose must observe a host transition independently of the rolling atlas.
    // With a plain field the scene could be published while host was null and
    // PlaybackVideoCanvas would keep the old tile's PlayerView attached to the
    // full decoded atlas until an unrelated layout/orientation recomposition.
    private var protectedCompositionHost by mutableStateOf<Tile?>(null)
    /** One original feed stays visible if the composed archive is still preparing or fails. */
    private var singleDecoderFallbackTileId by mutableStateOf<Int?>(null)
    private var protectedCompositionAudioMaster: Tile? = null
    private var nativeArchiveTiles by mutableStateOf<List<Tile>>(emptyList())
    private data class InstalledSceneBinding(
        val atlas: app.grandvisor.scene.InstalledAtlasDescriptor,
        val tiles: InstalledClearTileBinding,
        val presentation: Map<Int, InstalledClearTilePresentation>,
    )
    private var clearSceneBinding by mutableStateOf<InstalledSceneBinding?>(null)
    private data class RemovedAtlasFeed(val id: Int, val channel: Channel, val offer: PlayInfo)
    private data class ClearProjection(
        val generation: Long,
        val tileIds: Set<Int>,
        val committedNs: Long,
        val removed: List<RemovedAtlasFeed>,
        val layoutOnly: Boolean = true,
        val undoDeadlineMs: Long? = null,
    ) {
        val retirement = PlaybackWorkCoordinator.CameraRetirement()
        val installedAtMs = android.os.SystemClock.elapsedRealtime()
    }
    private val retentionCost = CameraRetentionCost(scope)
    private var clearProjection: ClearProjection? = null
        set(value) {
            if (field === value) return
            val old = field
            val hidden = old?.removed?.size ?: 0
            val nextHidden = value?.removed?.size ?: 0
            if (hidden > 0 || nextHidden > 0) {
                val reason = when {
                    value == null -> "DETACHED"
                    !value.layoutOnly -> "SPLICED"
                    nextHidden == 0 -> "RESTORED"
                    else -> "EDIT"
                }
                retentionCost.transition(old?.generation ?: 0L, hidden, nextHidden, reason)
            }
            field = value
        }
    private var cameraUndoJob: Job? = null
    private var submittedClearScene: app.grandvisor.scene.VideoScene? = null
    private var stableClearScene: Pair<app.grandvisor.scene.InstalledAtlasDescriptor,app.grandvisor.scene.VideoScene>? = null
    private class VideoSplicePreview(val atlas: app.grandvisor.scene.InstalledAtlasDescriptor, val slots: Set<Int>)
    private var videoSplicePreview by mutableStateOf<VideoSplicePreview?>(null)

    private fun videoSpliceVisibleSlots(atlas: app.grandvisor.scene.InstalledAtlasDescriptor): Set<Int>? =
        videoSplicePreview?.takeIf { it.atlas === atlas }?.slots ?:
            singleDecoderScenePlayer?.takeIf { it.installedArchiveAtlas === atlas }?.spliceVisibleSlots()

    internal fun presentingArchiveSplicePreview(atlas: app.grandvisor.scene.InstalledAtlasDescriptor): Boolean =
        videoSpliceVisibleSlots(atlas)!=null

    private fun activeClearProjection(atlas: app.grandvisor.scene.InstalledAtlasDescriptor?): ClearProjection? =
        clearProjection?.takeIf { atlas != null && it.generation == atlas.generation &&
            it.tileIds == tiles.map { tile -> tile.id }.toSet() && selectionMatchesInstalledAtlas(atlas) }

    internal fun onClearSceneSubmitted(host: FeedPlayer, scene: app.grandvisor.scene.VideoScene) {
        val atlas = host.installedArchiveAtlas ?: return
        if (isInstalledClearSceneOwner(host, atlas) && scene.atlasGeneration == atlas.generation) {
            submittedClearScene = scene
            if (scene.windows.isNotEmpty() && videoSpliceVisibleSlots(atlas) == null && selectionMatchesInstalledAtlas(atlas))
                stableClearScene = atlas to scene
        }
    }

    internal fun projectedSelectionReady(sinceNs: Long): Boolean {
        val host = singleDecoderScenePlayer ?: return false
        val atlas = host.installedArchiveAtlas ?: return false
        val projection = activeClearProjection(atlas) ?: return false
        return projection.committedNs >= sinceNs && planRScenarioLayoutReady &&
            submittedClearScene == videoScene(canvasW, canvasH, atlas)
    }

    private data class BatchSelectionIntent(val removedTileIds: List<Int>, val additions: List<Channel>)
    private val selectionTransitions = SelectionTransitionCoordinator<InstalledSceneBinding, BatchSelectionIntent>(
        ::nativeSelectionCandidateEligible)

    /** The A3 scalar owner is exercised only while an installed eligible clear
     * composition is current. Decoder/auth/protected/live/Cast routes stay on
     * their existing platform-owned transition path. */
    internal fun nativeSelectionCandidateEligible(): Boolean {
        val binding = clearSceneBinding ?: return false
        val host = singleDecoderScenePlayer ?: return false
        // The legacy protectedCompositionHost field is also the host of an
        // installed finite CLEAR scene. A non-null host is not a DRM route.
        // Admit only the exact currently installed finite owner, not a
        // pending scene, rolling/protected route, or a guessed offer type.
        return protectedRollingScene == null && !isLive &&
            !castingActive && !castBusy && !castPlaybackHandedOff &&
            !externalDisplayActive && !externalDisplayRequested &&
            isInstalledClearSceneOwner(host, binding.atlas) &&
            binding.atlas.ownsReplay(host, host.archiveSceneSession?.sourceLabels)
    }

    // A4 drives user actions under the benchmark lock, without selecting the
    // cold/experimental playback policies used by the comparative suites.
    private val controlledPlaybackExperiment: Boolean
        get() = PlanRBenchmarkRequest.running && !PlanRProductionBenchmark.runningPickerReplay

    internal val ordinaryNativeHud: Boolean
        get() = ordinaryTimingHud(settings.nativeRustStitching, tiles.isNotEmpty() && !browsing,
            controlledPlaybackExperiment || PlanJBenchmarkRequest.running || planA23ReplayProbePreparing,
            castingActive || castBusy || castPlaybackHandedOff || externalDisplayActive || externalDisplayRequested,
            inPip || replayClipRunning || replayClipRequested)

    internal val ordinaryNativeReplay: Boolean
        get() = settings.nativeRustStitching && !controlledPlaybackExperiment &&
            !PlanJBenchmarkRequest.running && !planA23ReplayProbePreparing && !inPip && !replayClipRunning && !replayClipRequested &&
            nativeSelectionCandidateEligible()

    // Keep automatic routing separate from the explicit one-factor benchmark flags.
    @Volatile private var ordinaryArchiveEpoch: Any? = null
    private val ordinaryArchiveOwner get() = ordinaryArchiveEpoch != null
    private val archivePreparationOwner = ReplayPreparationOwner { active ->
        ordinaryArchiveEpoch = if (active) Any() else null
        updateRustArchiveLaneCandidate(rustArchiveLaneCandidateEnabled)
        updateRustArchiveCacheCandidate(rustArchiveCacheCandidateEnabled)
    }
    private var ordinarySelectionOwner = false

    internal val manualSelectionCandidate get() = rustSelectionCandidateEnabled && !ordinarySelectionOwner

    internal fun awaitingOrdinarySelection() = ordinaryNativeReplay && !rustSelectionCandidateEnabled &&
        !rustSelectionShadowEnabled && (playbackWork.pendingSeek.targetMs != null || selectionTransitions.pending != null)

    internal fun bindOrdinaryReplay(active: Boolean) {
        val enable = active && ordinaryNativeReplay
        archivePreparationOwner.viewer(enable)
        if (!enable && ordinarySelectionOwner) {
            if (rustSelectionCandidateEnabled) disableNativeSelection()
            ordinarySelectionOwner = false
        }
        if (enable && !rustSelectionCandidateEnabled && !rustSelectionShadowEnabled &&
            playbackWork.pendingSeek.targetMs == null && selectionTransitions.pending == null) {
            enableNativeSelection(true, automatic = true)
            ordinarySelectionOwner = rustSelectionCandidateEnabled
        }
    }

    /** Opt-in local Track map pose experiment, independent of other Rust paths. */
    var rustMapPoseEnabled by mutableStateOf(false)
        private set
    fun updateRustMapPose(value:Boolean) {
        rustMapPoseEnabled=value && DiagnosticLogs.recording
    }

    var rustArchiveSchedulerShadowEnabled by mutableStateOf(false)
        private set
    var rustArchiveCacheCandidateEnabled by mutableStateOf(false)
        private set
    private var metadataPayloadRetirement:Job?=null
    var rustArchiveLaneCandidateEnabled by mutableStateOf(false)
        private set
    fun updateRustArchiveSchedulerShadow(value:Boolean) {
        val enabled=value&&DiagnosticLogs.recording
        rustArchiveSchedulerShadowEnabled=enabled
        app.grandvisor.tiled.ArchiveSchedulerShadow.enabled=enabled
        if(!enabled&&!ordinaryArchiveOwner&&!rustArchiveCacheCandidateEnabled)finiteArchiveMetadataReuse.retireIndexObservation()
    }

    fun updateRustArchiveCacheCandidate(value:Boolean) {
        rustArchiveCacheCandidateEnabled=value
        app.grandvisor.tiled.MetadataIndexShadow.candidateEnabled=value || ordinaryArchiveOwner
        if (ordinaryArchiveOwner) return
        if(!value&&!rustArchiveSchedulerShadowEnabled)finiteArchiveMetadataReuse.retireIndexObservation()
        if(!value){
            metadataPayloadRetirement=scope.launch(kotlinx.coroutines.Dispatchers.IO){
                finiteArchiveMetadataReuse.retireNativePayloads()
            }
        }
    }

    internal suspend fun awaitMetadataPayloadRetirement():Boolean {
        val job=metadataPayloadRetirement?:return true
        val finished=kotlinx.coroutines.withTimeoutOrNull(2_000L){job.join();true}==true
        if(finished&&metadataPayloadRetirement===job)metadataPayloadRetirement=null
        return finished&&!job.isCancelled
    }

    fun updateRustArchiveLaneCandidate(value:Boolean) {
        rustArchiveLaneCandidateEnabled=value
        app.grandvisor.tiled.ArchiveLaneCandidate.enabled=value || ordinaryArchiveOwner
    }

    /** The shadow requires logs. The opt-in native owner can run lean on an eligible clear replay. */
    var rustSelectionShadowEnabled by mutableStateOf(false)
        private set
    var rustSelectionCandidateEnabled by mutableStateOf(false)
        private set
    fun updateRustSelectionShadow(value:Boolean) {
        if(!value){
            disableNativeSelection()
        }else if(!rustSelectionShadowEnabled)enableNativeSelection(false)
    }
    fun updateRustSelectionCandidate(value:Boolean) {
        if(!value){
            if(rustSelectionCandidateEnabled)disableNativeSelection()
        }else if(!rustSelectionCandidateEnabled)enableNativeSelection(true)
    }
    private fun disableNativeSelection() {
        playbackWork.pendingSeek.setObserver(null)
        selectionTransitions.disableNativeShadow()
        rustSelectionShadowEnabled=false
        rustSelectionCandidateEnabled=false
    }
    private fun enableNativeSelection(candidate:Boolean, automatic:Boolean=false) {
        if(!candidate&&!DiagnosticLogs.recording)return
        if(candidate&&!nativeSelectionCandidateEligible()){
            rustSelectionCandidateEnabled=false
            message="Rust session authority requires an installed clear replay scene; protected, live and Cast routes remain platform-owned."
            return
        }
        if(playbackWork.pendingSeek.targetMs!=null || selectionTransitions.pending!=null){
            message="Wait for the current seek or selection before switching Rust control."
            return
        }
        disableNativeSelection()
        val report:(String)->Unit={text->
            if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA2",text)
            if("verdict=UNQUALIFIED" in text || "verdict=UNAVAILABLE" in text ||
                "verdict=ROUTE_FALLBACK" in text){
                // The bridge retires its exact native owner. Fall back to Kotlin
                // before the next real effect, preserving pending target intent.
                rustSelectionShadowEnabled=false
                rustSelectionCandidateEnabled=false
                playbackWork.pendingSeek.setObserver(null)
            }
        }
        val enabled=if(candidate && automatic)selectionTransitions.enableOrdinaryCandidate(report)
            else if(candidate)selectionTransitions.enableNativeCandidate(report)
            else selectionTransitions.enableNativeShadow(report)
        rustSelectionCandidateEnabled=enabled&&candidate
        rustSelectionShadowEnabled=enabled&&!candidate
        if(enabled&&candidate)playbackWork.pendingSeek.setAuthority(
            selectionTransitions::reduceSeek, ::disableNativeSelection)
        else if(enabled)playbackWork.pendingSeek.setObserver{op,arg,returned,pending,effect->
            if(!selectionTransitions.observeSeek(op,arg,returned,pending,effect))disableNativeSelection()
        }
        else if (!automatic) message="Rust control unavailable or selection in progress; retry when idle."
    }

    private val controls = PlaybackControlRouter(selectionTransitions,
        { rustSelectionCandidateEnabled }, { rustSelectionShadowEnabled },
        ::nativeSelectionCandidateEligible, ::disableNativeSelection)

    private fun bindInstalledClearScene(host: FeedPlayer, selected: List<Tile>) {
        val atlas = checkNotNull(host.installedArchiveAtlas)
        clearProjection = null
        submittedClearScene = null
        stableClearScene = null
        clearSceneBinding = InstalledSceneBinding(atlas, InstalledClearTileBinding(atlas.sourceLabels,
            selected.map { it.id to it.feed.sourceStream.profileLabel }), installedTilePresentation(selected))
        selectionTransitions.publishInstalled(clearSceneBinding)
    }

    private fun installedTilePresentation(selected:List<Tile>):Map<Int,InstalledClearTilePresentation> =
        selected.associate { tile -> tile.id to InstalledClearTilePresentation(tile.id,
            tile.feed.sourceStream.profileLabel,tile.channel,tile.pinned,isMainTile(tile)) }

    // A second edit can arrive before the composition effect observes an
    // installed scene. Attach only to that exact quiescent owner. A failed
    // ordinary authority stays on its reference path until a new binding.
    private fun beginCameraSelection(binding:InstalledSceneBinding?, request:BatchSelectionIntent):Long {
        if (binding!=null && binding===clearSceneBinding && binding===selectionTransitions.installed &&
            !ordinarySelectionOwner && !rustSelectionCandidateEnabled && !rustSelectionShadowEnabled &&
            selectionTransitions.pending==null && playbackWork.pendingSeek.targetMs==null && ordinaryNativeReplay) {
            bindOrdinaryReplay(true)
        }
        return selectionTransitions.begin(binding,request)
    }

    private fun currentInstalledSceneBinding():InstalledSceneBinding? =
        protectedRollingScene?.binding ?: clearSceneBinding

    private fun bindingFor(atlas:app.grandvisor.scene.InstalledAtlasDescriptor):InstalledSceneBinding? =
        currentInstalledSceneBinding()?.takeIf { it.atlas===atlas && selectionTransitions.installed===it }

    internal fun installedClearTilePresentation(atlas:app.grandvisor.scene.InstalledAtlasDescriptor,
        window:app.grandvisor.scene.VideoWindow):InstalledClearTilePresentation? {
        val binding=bindingFor(atlas) ?: return null
        val tile=binding.presentation[window.id] ?: return null
        return tile.takeIf { atlas.sourceLabels.getOrNull(window.source)==it.sourceLabel &&
            binding.tiles.source(it.id,it.sourceLabel)==window.source }
    }

    internal fun benchmarkViewport(previous: Map<Channel,Int>): JSONObject? {
        val owner = benchmarkPlaybackOwner ?: return null
        if (!planRScenarioLayoutReady || tiles.any { it.layoutMotion?.isActive == true } ||
            castingActive || inPip || externalDisplayActive) return null
        val endpoint = owner.planA31Endpoint()
        val prior = tiles.associate { it.id to previous[it.channel] }
        val scene = if (endpoint.output.startsWith("COMPOSED_")) {
            val atlas = installedAtlasFor(owner) ?: return null
            val current = (if (protectedRollingSceneActive) protectedRollingScene?.submitted else submittedClearScene)
                ?: return null
            if (current.atlasGeneration != atlas.generation || current.sourceRevision != atlas.sourceRevision ||
                current != videoScene(canvasW,canvasH,atlas) || current.windows.size != tiles.size ||
                !selectionMatchesInstalledAtlas(atlas)) return null
            current
        } else null
        val windows = scene?.windows ?: tiles.singleOrNull()?.takeIf { it.feed === owner }?.let {
            listOf(app.grandvisor.scene.VideoWindow(it.id,0,it.x,it.y,it.w,it.h,it.z))
        } ?: return null
        return PlanA31Viewport.capture(endpoint,canvasW,canvasH,windows,prior,scene?.sourceRevision,
            android.os.SystemClock.elapsedRealtimeNanos())
    }

    /** Resolve only against the committed selection. No names, tokens or URLs leave this method. */
    internal fun benchmarkSourceTarget(host: FeedPlayer?, requested: List<Channel>):
        app.grandvisor.scene.SelectionSwapEvidence.Target? {
        if (host == null || host !== benchmarkPlaybackOwner) return null
        val atlas = installedAtlasFor(host) ?: return null
        if (tiles.size != requested.size ||
            tiles.map { it.channel }.toSet() != requested.toSet()) return null
        val binding = bindingFor(atlas) ?: return null
        val slots = tiles.associate { tile ->
            val label = tile.feed.sourceStream.profileLabel
            val index = binding.tiles.source(tile.id,label) ?: return null
            if (binding.presentation[tile.id]?.channel != tile.channel ||
                atlas.sourceLabels.getOrNull(index) != label) return null
            tile.id to index
        }
        return app.grandvisor.scene.SelectionSwapEvidence.Target(atlas.sourceRevision,slots)
    }

    internal fun selectionMatchesInstalledAtlas(atlas: app.grandvisor.scene.InstalledAtlasDescriptor): Boolean {
        val binding = bindingFor(atlas) ?: return false
        return tiles.all { binding.tiles.source(it.id, it.feed.sourceStream.profileLabel) != null }
    }
    private data class ProtectedRollingScene(
        val descriptor: app.grandvisor.scene.InstalledAtlasDescriptor,
        val layout: app.grandvisor.tiled.ProtectedHevcSceneGeometry.Layout,
        val binding: InstalledSceneBinding,
    ) {
        // Retain submitted geometry only, never capture secure surface pixels.
        var submitted: app.grandvisor.scene.VideoScene? = null
        val sourceLabels: List<String> get() = descriptor.sourceLabels
    }

    internal fun onRollingSceneSubmitted(host: FeedPlayer, scene: app.grandvisor.scene.VideoScene) {
        val rolling = protectedRollingScene ?: return
        if (installedAtlasFor(host) === rolling.descriptor &&
            scene.atlasGeneration == rolling.descriptor.generation &&
            scene.sourceRevision == rolling.descriptor.sourceRevision) rolling.submitted = scene
    }

    private fun publishInstalledRollingScene(
        host: FeedPlayer,
        labels: List<String>,
        layout: app.grandvisor.tiled.ProtectedHevcSceneGeometry.Layout,
        selected:List<Tile>,
        mapping:InstalledClearTileBinding,
    ): app.grandvisor.scene.InstalledAtlasDescriptor {
        val geometry = layout.geometry
        check(mapping.matches(selected.map{it.id to it.feed.sourceStream.profileLabel})) {
            "Rolling selection owner changed before publication"
        }
        val presentation=installedTilePresentation(selected)
        val descriptor=app.grandvisor.scene.InstalledAtlasDescriptor(
            host, labels, layout.atlasWidth, layout.atlasHeight, layout.codedWidth, layout.codedHeight,
            geometry.atlasColumns, geometry.codedWidth, geometry.codedHeight,
            geometry.displayWidth, geometry.displayHeight,
            geometry.mixedSourceRects.map { app.grandvisor.scene.VideoSourceRect(it.x, it.y, it.width, it.height) },
            layout.frameRate, host.rollingAtlasRepresentationId(),
        ).also(host::commitRollingAtlas)
        val binding=InstalledSceneBinding(descriptor,mapping,presentation)
        protectedRollingScene=ProtectedRollingScene(descriptor,layout,binding)
        selectionTransitions.publishInstalled(binding)
        return descriptor
    }
    private fun sameRollingAtlasGeometry(a: app.grandvisor.tiled.ProtectedHevcSceneGeometry.Layout,
                                         b: app.grandvisor.tiled.ProtectedHevcSceneGeometry.Layout): Boolean =
        a.atlasWidth == b.atlasWidth && a.atlasHeight == b.atlasHeight &&
            a.codedWidth == b.codedWidth && a.codedHeight == b.codedHeight && a.geometry == b.geometry

    private var protectedRollingScene by mutableStateOf<ProtectedRollingScene?>(null)
    val protectedRollingSceneActive: Boolean
        get() = protectedRollingScene != null && protectedCompositionHost != null
    val protectedRollingScenePlayer: FeedPlayer?
        get() = if (protectedRollingSceneActive) protectedCompositionHost?.feed else null
    val settings = Settings(context)
    var captionsSheetOpen by mutableStateOf(false)
    /** One selected audio/programme feed supplies CC, never every onboard at once. */
    val captionSourceFeed: FeedPlayer?
        get() {
            val audible = tiles.firstOrNull { it.audible }
            // Protected composed video replaces the host's original source. Its
            // text owner must follow the actual current audio feed, not a stale
            // composition-start audio master after the user changes commentary.
            val textMaster = if (protectedRollingSceneActive)
                audible?.takeUnless { it === protectedCompositionHost }
            else protectedCompositionAudioMaster
            return CaptionPolicy.owner(
                tiles, audible, protectedCompositionHost, textMaster,
                protectedRollingSceneActive || singleDecoderSceneActive,
                clearArchiveComposed = singleDecoderSceneActive,
            )?.feed
        }

    private var remoteCaptionTracks by mutableStateOf<List<CaptionTrackOption>>(emptyList())
    val currentCaptionTracks: List<CaptionTrackOption>
        get() = if (localChosen && castPlaybackHandedOff && localCaptionsSupported)
            remoteCaptionTracks else captionSourceFeed?.availableCaptionTracks.orEmpty()

    private fun applyCaptionPreference() {
        val owner = captionSourceFeed
        tiles.forEach { tile ->
            tile.feed.setCaptions(settings.subtitles && tile.feed === owner, settings.captionLanguage)
        }
    }

    private fun sendCaptionPreferenceToReceiver() {
        if (!localChosen || localConnection == null || localLoadId.isEmpty()) return
        if (!localCaptionsSupported) {
            if (settings.subtitles) message = "Update GrandVisor TV on the receiver to enable Cast captions."
            return
        }
        localConnection?.send(app.grandvisor.cast.local.FcastProtocol.UI_CONTROL,
            app.grandvisor.cast.local.CaptionControlProtocol.encode(settings.subtitles, settings.captionLanguage, settings.captionAppearance).apply {
                if (localCaptionOwnerControl) put("playbackId", localLoadId)
            })
    }

    fun saveCaptionAppearance() {
        settings.saveCaptionAppearance()
        if (castingActive) sendCaptionPreferenceToReceiver()
    }

    fun setCaptionsEnabled(enabled: Boolean) {
        settings.updateSubtitles(enabled)
        applyCaptionPreference()
        if (castingActive) sendCaptionPreferenceToReceiver()
        showChrome()
    }

    fun setCaptionLanguage(language: String) {
        settings.updateCaptionLanguage(language)
        if (!settings.subtitles) settings.updateSubtitles(true)
        applyCaptionPreference()
        if (castingActive) sendCaptionPreferenceToReceiver()
        showChrome()
    }

    var decoderMode by mutableStateOf(settings.decoderMode)
        private set
    private data class OrdinaryAvcArchive(val contentId: Long, val inspected: app.grandvisor.tiled.F1DashFeedCapture.Feed)
    private var ordinaryAvcArchive by mutableStateOf<OrdinaryAvcArchive?>(null)
    private fun localAvcArchiveEligible(contentId: Long) = settings.decoderMode == DecoderMode.SINGLE &&
        contentId in knownArchiveContentIds && !isLive &&
        !castingActive && !castBusy && !castPlaybackHandedOff && !externalDisplayActive &&
        !externalDisplayRequested && !replayClipRunning && !replayClipRequested &&
        !controlledPlaybackExperiment && !PlanJBenchmarkRequest.running && !planA23ReplayProbePreparing

    private var avcDeclined by mutableStateOf<List<java.lang.ref.WeakReference<FeedPlayer>>>(emptyList())

    private fun directAvcRoute(): Boolean = ordinaryAvcArchive != null &&
        tiles.size in 2..MAX_AVC_FEEDS && matchesOrdinaryAvcArchive() &&
        (tiles.size != avcDeclined.size || tiles.indices.any { tiles[it].feed !== avcDeclined[it].get() }) && protectedCompositionHost == null &&
        !inPip && !browsing && tiles.count { it.audible } == 1

    private fun avcProgramme() = tiles.firstOrNull { it.audible } ?: tiles.first()

    internal fun declineAvc(cameras: List<AvcCamera>) {
        if (avcArchiveSelection() != cameras) return
        avcDeclined = tiles.map { java.lang.ref.WeakReference(it.feed) }
        if (tiles.size <= MAX_FEEDS && tiles.none { it.feed.deferredClearOrdinarySource }) {
            val position = avcProgramme().feed.player.currentPosition
            tiles.filterNot { it.audible }.forEach { it.feed.seekFromControls(position) }
            finishMultipleDecoderMode()
            message = "Using multiple decoders for this replay’s AVC feeds."
        } else {
            resumeLocalSingleFallback(tiles.toList(), avcProgramme())
            singleDecoderFailure = "The selected AVC feeds exceed this replay or device’s capabilities. Try fewer feeds or a lower quality."
            message = singleDecoderFailure
        }
    }

    private fun prepareAvcProgramme() {
        rememberDirectPreviewGeometry(null)
        decoderMode = DecoderMode.SINGLE
        singleDecoderFailure = null
        avcDeclined = emptyList()
        singleDecoderFallbackTileId = avcProgramme().id
        applyVideoBudget()
        layoutRequest++
    }

    private fun matchesOrdinaryAvcArchive(): Boolean = ordinaryAvcArchive?.let { route ->
        localAvcArchiveEligible(route.contentId) && tiles.all {
            it.contentId == route.contentId && (if (it.feed.isDescriptorOnly)
                !it.audible && ownsDeferredSource(it) else it.feed.playerOrNull != null)
        } && ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(tiles.map { it.feed.sourceStream }, route.inspected)
    } == true

    internal val avcHandoff = AvcHandoffEvidence()
    internal fun avcArchiveSelection(): List<AvcCamera>? {
        if (!directAvcRoute() || archiveCompositionStarting ||
            !playbackSpeed.isFinite() || playbackSpeed <= 0f) return null
        return tiles.sortedByDescending { it.audible }.map { tile ->
            if (!tile.hasLayoutSlot || tile.coolingOff || tile.heldForDecoder || tile.heldForSpeed ||
                tile.protectedCompositionHidden) return null
            AvcCamera(tile, tile.feed, tile.channel.channelId ?: return null)
        }
    }

    internal fun avcQuality(camera: AvcCamera) = qualityFor(camera.tile)

    internal fun avcArchiveReader() = app.grandvisor.tiled.CmafHttpReader(
        MediaOriginRecovery.Factory(PlanRMediaTransport.factory(userAgent)))

    internal val playbackDecoderPreference: DecoderMode
        get() = if (tiles.size in 2..MAX_FEEDS && matchesOrdinaryAvcArchive() && !directAvcRoute()) DecoderMode.MULTIPLE else settings.decoderMode
    private var archiveCompositionStarting by mutableStateOf(false)
    private var compactTrialPreparationOwner: Any? = null
    private val compactTrialPreparing: Boolean get() =
        compactTrialPreparationOwner != null && compactTrialPreparationOwner === playbackWork.capture
    private var qualityRestartPending by mutableStateOf(false)
    // Only the short decoder handoff needs immediate supersession. Network
    // preflight can coalesce repeated choices without opening multiple probes.
    private var compositionHandoffOwner: Any? = null
    // Exact decoder-release epoch: layout, thermal and caption refreshes must
    // not re-enable the old decoder while release acknowledgement is pending.
    private var compositionReleaseGateOwner: Any? = null
    // Only a compatible in-place splice can resume its incumbent while
    // publication is pending. Never resume an owner being detached.
    private class ArmedPlayback(val ticket: Any, val feed: FeedPlayer)
    private var armedPlayback: ArmedPlayback? = null
    private var cameraPublication: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private var reservedArchiveStartupOwner: Any? = null
    /** True during genuine multi-feed archive preflight, never inferred from a timer.
     * The viewer must not show one playable camera as a partially ready four-window scene. */
    val sceneActivationPreparing: Boolean
        get() = archiveCompositionStarting && decoderMode == DecoderMode.SINGLE &&
            tiles.size > 1 && nativeArchiveTiles.isEmpty() && protectedRollingScene == null
    /** Requested scene is being prepared while the current installed picture may
     * still be moving. This is not readiness of the newly selected cameras. */
    internal val pendingLocalScenePreparation: Boolean
        get() = archiveCompositionStarting && settings.decoderMode == DecoderMode.SINGLE &&
            !castingActive && !castPlaybackHandedOff && !externalDisplayActive && !externalDisplayRequested
    internal val awaitingLocalMultiview: Boolean
        get() = avcHandoff.phase != AvcHandoffEvidence.Phase.SINGLE_ACTIVE && playbackDecoderPreference == DecoderMode.SINGLE && tiles.size > 1 &&
            protectedCompositionHost == null && !castingActive && !castPlaybackHandedOff &&
            !externalDisplayActive && !externalDisplayRequested
    // Preserve the exact ordinary output geometry while its sole rendered
    // decoder continues during a batch's background preflight. A changed
    // owner/canvas must fall back to ordinary preview sizing.
    private data class DirectPreviewGeometry(val owner:java.lang.ref.WeakReference<FeedPlayer>,val id:Int,val canvasW:Float,val canvasH:Float,val slot:Slot)
    private var directPreviewGeometry:DirectPreviewGeometry?=null
    private fun rememberDirectPreviewGeometry(tile:Tile?){
        directPreviewGeometry=tile?.takeIf{it.hasLayoutSlot&&it.w>0f&&canvasW>0f&&canvasH>0f}
            ?.let{DirectPreviewGeometry(java.lang.ref.WeakReference(it.feed),it.id,canvasW,canvasH,Slot(it.x,it.y,it.w))}
    }
    internal fun retainedDirectPreviewSlot(tile:Tile,w:Float,h:Float):Slot? =
        directPreviewGeometry?.takeIf{it.owner.get()===tile.feed&&it.id==tile.id&&it.canvasW==w&&it.canvasH==h&&preparingPreviewTile===tile}?.slot

    val preparingPreviewTile: Tile?
        get() = if (awaitingLocalMultiview)
            tiles.firstOrNull { it.id == singleDecoderFallbackTileId && !it.protectedCompositionHidden }
                ?: renderedDirectSurvivor(tiles).takeIf { it?.audible == true && it.feed.playerOrNull?.isPlaying == true }
        else null
    var lastCompositionFailure by mutableStateOf<String?>(null)
        private set
    var singleDecoderFailure by mutableStateOf<String?>(null)
        private set
    val singleDecoderSceneActive: Boolean get() = nativeArchiveTiles.isNotEmpty()
    val singleDecoderScenePlayer: FeedPlayer? get() = if (singleDecoderSceneActive) protectedCompositionHost?.feed else null
    var castBusy by mutableStateOf(false)
        private set
    var googleCastAvailable by mutableStateOf(false)
        private set
    var castStatus by mutableStateOf<String?>(null)
        private set
    private val castResources = app.grandvisor.cast.CastResourceCoordinator()
    private var castRelay: app.grandvisor.cast.SceneCastRelay?
        get() = castResources.archive
        set(value) { castResources.archive = value }
    /** A live, baked picture + commentary stream. Remains on the phone until Cast stops. */
    internal var bakedCastSession: app.grandvisor.cast.BakedCastLiveSession?
        get() = castResources.baked
        private set(value) {
            if (castResources.baked !== value) castResources.stopBakedProducer()
            castResources.baked = value
        }
    private var googleCastRemoteClient: com.google.android.gms.cast.framework.media.RemoteMediaClient? = null
    private var googleCastSession: com.google.android.gms.cast.framework.CastSession? = null
    private var castSceneJob: Job?
        get() = castResources.sceneJob
        set(value) { castResources.sceneJob = value }
    private var castSceneConfirmed by mutableStateOf(false)
    internal val castPlaybackConfirmed get() = castSceneConfirmed
    private val usesLayoutCastReceiver get() = BuildConfig.CAST_RECEIVER_APP_ID.isNotEmpty()
    private var googleCastLoadedUrl: String? = null
    private var castPreparationJob: Job?
        get() = castResources.preparationJob
        set(value) { castResources.preparationJob = value }
    private val castCoordinator = app.grandvisor.cast.CastSessionCoordinator()
    private val castPreparationGeneration get() = castCoordinator.preparation
    private var castRetryAfter = 0L
    private var pendingNativeCastControl:Job?=null
    private var castQualityRestartJob: Job? = null
    private var castQualityRestartPending by mutableStateOf(false)
    private var bakedQualityRestartPending by mutableStateOf(false)
    private var pressurePausedFeed: FeedPlayer? = null
    private var bakedRecoveryJob: Job? = null
    internal var bakedRecoveryPending by mutableStateOf(false)
        private set
    private var bakedRecoveryUsed = false
    internal val bakedQualityTransitionActive get() = bakedQualityRestartPending
    private var reconnectingDirect by mutableStateOf<app.grandvisor.cast.DirectCastRoute?>(null)
    val castingActive: Boolean get() = castResources.active || reconnectingDirect != null
    /** Baked production is not local presentation. */
    internal val castControllerOnly: Boolean get() =
        app.grandvisor.cast.CastRecoveryPolicy.controllerOnly(castPlaybackHandedOff, bakedCastSession != null, bakedQualityRestartPending || bakedRecoveryPending)
    var tvCastingMenuOpen by mutableStateOf(false)
    var castPickerOpen by mutableStateOf(false)
    internal var castVideoOnlyOffer by mutableStateOf(false)
        private set
    private var googleVideoOnlyConsent = false
    /** Explicit opt-in keeps the grid-only fallback without pretending it has overlays. */
    internal fun confirmGoogleVideoOnlyCast() {
        if (!castVideoOnlyOffer || localChosen) return
        googleVideoOnlyConsent = true
        castVideoOnlyOffer = false
        castPickerOpen = false
        startFullSceneCast()
    }
    internal var localCastDevices by mutableStateOf<List<app.grandvisor.cast.local.PitwallDevice>>(emptyList())
        private set
    var localCastDiscoveryStatus by mutableStateOf("Looking for GrandVisor TVs…")
        private set
    private var localDiscovery: app.grandvisor.cast.local.PitwallDiscovery? = null
    private var localConnection: app.grandvisor.cast.local.FcastConnection?
        get() = castResources.connection
        set(value) { castResources.connection = value }
    private var localConnectionJob: Job?
        get() = castResources.connectionJob
        set(value) { castResources.connectionJob = value }
    internal var castPairingCode by mutableStateOf<String?>(null)
        private set
    private var castPairingDecision: kotlinx.coroutines.CompletableDeferred<Boolean>? = null
    internal var castAwaitingTvApprovalCode by mutableStateOf<String?>(null)
        private set
    internal fun confirmCastPairing(matches: Boolean) { castPairingDecision?.complete(matches) }
    private val localConnectionGeneration get() = castCoordinator.connection
    private var localReady = false
    private var localTimingSupported = false
    private var localOvertakesSupported = false
    private var localWidevineSupported = false
    private var localCaptionsSupported = false
    private var localCaptionOwnerControl = false
    private var localMapPredictionSteps = app.grandvisor.cast.CastTimingProtocol.V1_SEND_PREDICTION_STEPS
    private var localDirectSupported = false
    private var localDirectQualitySupported = false
    private var remoteDirectQualityOffers by mutableStateOf<List<Pair<Int, Int>>>(emptyList())
    private var remoteDirectActual by mutableStateOf<Pair<Int, Int>?>(null)
    private var remoteDirectRequested by mutableStateOf<Int?>(null)
    private var directCast: app.grandvisor.cast.DirectCastRoute?
        get() = castResources.direct
        set(value) { castResources.direct = value }
    private var castSourceWallClockBaseMs: Long? = null
    private var remoteWallClockBaseMs: Long? = null
    private var nativeComposedCast: app.grandvisor.cast.NativeComposedCastSession?
        get() = castResources.native
        set(value) { castResources.native = value }
    private var nativeCastPump: Job?
        get() = castResources.nativePump
        set(value) { castResources.nativePump = value }
    private var preparingNativeCast: app.grandvisor.cast.NativeComposedCastSession?
        get() = castResources.preparingNative
        set(value) { castResources.preparingNative = value }
    internal var castTowerBounds: app.grandvisor.cast.CastTimingProtocol.Panel? = null
        private set
    internal fun reportCastTowerBounds(x: Float, y: Float, width: Float, height: Float) {
        castTowerBounds = app.grandvisor.cast.CastTimingProtocol.Panel(x, y, width, height)
    }
    internal val castTimingEpoch get() = if (localChosen) castCoordinator.clockEpoch else googleTimingEpoch
    private var localLoadId: String
        get() = castCoordinator.playbackId
        set(value) {
            castTimingClockProbe.invalidate()
            googleTimingClockProbe.invalidate()
            castCoordinator.beginLoad(value)
            localReceiverDecoderReceipt = null
            watchLocalLoad(value)
            remoteCaptionTracks = emptyList()
            remoteDirectQualityOffers = emptyList()
            remoteDirectActual = null
            remoteDirectRequested = null
        }
    private var localChosen = false
    var castDeviceName by mutableStateOf("TV")
        private set
    var castPlaybackHandedOff by mutableStateOf(false)
        private set
    private val remoteCastClock = app.grandvisor.cast.local.RemotePlaybackClock { android.os.SystemClock.elapsedRealtime() }
    private val castTimingClockProbe = app.grandvisor.cast.local.CastTimingClockProbe {
        android.os.SystemClock.elapsedRealtime()
    }
    private var castRemoteBuffering = false
    private var localReceiverDecoderReceipt: Pair<app.grandvisor.cast.local.ReceiverDecoderReceipt,Long>? = null
    private var googleHasPlayed by mutableStateOf(false)
    private var googleLoadId = ""
    private var googleRenderingAckId: String? = null
    private val googleTimingNegotiation = app.grandvisor.cast.GoogleTimingNegotiation()
    private var googleTimingNegotiationJob: Job? = null
    private var googleTimingLoadId: String? = null
    private var googleTimingAckId: String? = null
    private val googleTimingDrawGate=app.grandvisor.cast.GoogleTimingDrawGate()
    private val googleTimingClockProbe=app.grandvisor.cast.local.CastTimingClockProbe { android.os.SystemClock.elapsedRealtime() }
    private var googleTimingEpoch = 0L
    private var googleTimingSendSerial = 0L
    private var googleTimingSending = false
    private var googleTimingLastResyncMs = Long.MIN_VALUE
    private var googleTimingRefresh: (() -> Unit)? = null
    private fun googleTimingCandidate(): Boolean =
        app.grandvisor.cast.GoogleTimingExperiment.requested && !localChosen &&
            usesLayoutCastReceiver && googleTimingNegotiation.supports(mapMode)
    private fun clearGoogleTimingLoad() {
        googleTimingLoadId = null
        googleTimingAckId = null
        googleTimingDrawGate.clear()
        googleTimingClockProbe.invalidate()
        googleTimingEpoch = 0L
        googleTimingLastResyncMs = Long.MIN_VALUE
        googleTimingSendSerial++
        googleTimingSending = false
        googleTimingRefresh = null
    }
    private val googleReceiverStats = app.grandvisor.cast.GoogleReceiverStatsGate()
    private val googlePendingControls = app.grandvisor.cast.GooglePendingLoadControls()
    private var googleSettingsAppliedId: String? = null
    private var googleLoading = false
    private var googleLoadWatchdog: Job? = null
    private var localLoadWatchdog: Job? = null
    private var googleOwnershipWatchdog: Job? = null

    private fun currentGoogleMediaMatches(client: com.google.android.gms.cast.framework.media.RemoteMediaClient): Boolean =
        app.grandvisor.cast.CastRecoveryPolicy.matchesGoogleLoad(googleCastLoadedUrl, googleLoadId,
            client.mediaInfo?.contentId, client.mediaInfo?.customData?.optString("playbackId"))

    private fun ownedGoogleRemoteClient() = googleCastRemoteClient?.takeIf(::currentGoogleMediaMatches)

    private fun applyGoogleOwnedPlaybackSettings(client: com.google.android.gms.cast.framework.media.RemoteMediaClient): Boolean {
        if (!currentGoogleMediaMatches(client)) return false
        if (googleSettingsAppliedId != googleLoadId) {
            googleSettingsAppliedId = googleLoadId
            client.setStreamMute(mutedAll)
            if (playbackSpeed != 1f) client.setPlaybackRate(playbackSpeed.toDouble())
        }
        val pending = googlePendingControls.take(googleLoadId, true) ?: return false
        pending.seekMs?.let { client.seek(it) }
        pending.playing?.let { if (it) client.play() else client.pause() }
        // Wait for the next matching status before accepting a pre-command clock.
        return true
    }

    private fun checkGoogleOwnership(client: com.google.android.gms.cast.framework.media.RemoteMediaClient) {
        if (!googleHasPlayed || googleLoading || googleOwnershipWatchdog?.isActive == true) return
        val owner = googleLoadId
        // The SDK can transiently clear MediaInfo on an idle callback. Do not
        // apply a foreign clock or stop another sender's media. Restore local
        // playback only if the same client still reports lost ownership.
        googleOwnershipWatchdog = scope.launch {
            kotlinx.coroutines.delay(2_000L)
            googleOwnershipWatchdog = null
            if (!localChosen && googleCastRemoteClient === client && googleLoadId == owner &&
                googleHasPlayed && !googleLoading && !currentGoogleMediaMatches(client)) {
                googleCastSelected = false
                releaseCastRelay()
                castStatus = "Google Cast media ended or changed. Playback returned to this device."
                message = castStatus
            }
        }
    }
    private var googleCastSelected = true
    private val googleRemoteCallback = object : com.google.android.gms.cast.framework.media.RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            if (localChosen || googleLoading) return
            val remote = googleCastRemoteClient ?: return
            bakedCastSession?.let { baked ->
                val matches = googleCastLoadedUrl == baked.url && currentGoogleMediaMatches(remote)
                if (!matches) { checkGoogleOwnership(remote); return }
                googleOwnershipWatchdog?.cancel(); googleOwnershipWatchdog = null
                if (applyGoogleOwnedPlaybackSettings(remote)) return
                val rendered = !usesLayoutCastReceiver ||
                    app.grandvisor.cast.CastRecoveryPolicy.matchesRenderingAck(googleLoadId, googleRenderingAckId)
                if ((remote.isPlaying || usesLayoutCastReceiver && remote.isPaused) && rendered && !baked.receiverRendering) {
                    googleLoadWatchdog?.cancel(); googleLoadWatchdog = null
                    baked.receiverRendering = true
                    singleDecoderScenePlayer?.player?.volume = 0f
                    googleHasPlayed = true
                    castSceneConfirmed = true
                    castResources.confirmRendering()
                    android.util.Log.i("PitwallCast", "CAST_SENDER_MODE transport=GoogleCast mode=BAKED_PRODUCER receiverConfirmed=true visibleVideoRequested=false")
                }
                // The UI flag may already have been set by another callback.
                // Always synchronize demand for the verified current producer.
                baked.updateReceiverBuffering(remote.isBuffering)
                if (castRemoteBuffering != remote.isBuffering) {
                    castRemoteBuffering = remote.isBuffering
                    android.util.Log.i("PitwallCast", "BAKED_RECEIVER_BUFFER buffering=$castRemoteBuffering positionMs=${remote.approximateStreamPosition} ${baked.health()}")
                }
                if (googleHasPlayed && remote.mediaStatus?.playerState == com.google.android.gms.cast.MediaStatus.PLAYER_STATE_IDLE) {
                    googleCastSelected = false
                    releaseCastRelay()
                    castStatus = "TV playback ended. Playback returned to this device."
                }
                return
            }
            val relay = castRelay ?: return
            val matches = googleCastLoadedUrl == relay.googleCastMediaUrl && currentGoogleMediaMatches(remote)
            if (!matches) { checkGoogleOwnership(remote); return }
            googleOwnershipWatchdog?.cancel(); googleOwnershipWatchdog = null
            if (applyGoogleOwnedPlaybackSettings(remote)) return
            if (usesLayoutCastReceiver && !castSceneConfirmed &&
                app.grandvisor.cast.CastRecoveryPolicy.matchesRenderingAck(googleLoadId, googleRenderingAckId)) {
                castSceneConfirmed = true
                castStatus = "TV receiver is rendering the phone video layout."
                message = castStatus
            }
            if (app.grandvisor.cast.CastRecoveryPolicy.canHandOffGoogle(matches,
                    remote.isPlaying || remote.isPaused, usesLayoutCastReceiver, castSceneConfirmed) &&
                (googleTimingLoadId != googleLoadId || googleTimingAckId == googleLoadId) && !googleHasPlayed) {
                googleHasPlayed = true
                googleLoadWatchdog?.cancel(); googleLoadWatchdog = null
                handOffCastPlayback(remote.approximateStreamPosition, remote.streamDuration)
                if (!usesLayoutCastReceiver) castSceneConfirmed = true
            }
            if (!castPlaybackHandedOff) return
            if (googleHasPlayed && remote.mediaStatus?.playerState == com.google.android.gms.cast.MediaStatus.PLAYER_STATE_IDLE) {
                remoteCastClock.update(remote.approximateStreamPosition, false, playbackSpeed, remote.streamDuration)
                if (remote.mediaStatus?.idleReason == com.google.android.gms.cast.MediaStatus.IDLE_REASON_FINISHED) playing = false
                googleCastSelected = false
                releaseCastRelay()
                castStatus = "TV playback ended. Playback returned to this device."
                return
            }
            playing = remote.isPlaying || remote.isBuffering
            castRemoteBuffering = remote.isBuffering
            if (remote.streamDuration > 0) durationMs = remote.streamDuration
            remoteCastClock.reconcile(remote.approximateStreamPosition, remote.isPlaying, playbackSpeed, remote.streamDuration)
        }
    }

    fun openCastPicker() { castPickerOpen = true }
    internal fun startLocalDiscovery() {
        localDiscovery?.close()
        localCastDevices = emptyList(); localCastDiscoveryStatus = "Looking for GrandVisor TVs…"
        localDiscovery = app.grandvisor.cast.local.PitwallDiscovery(context, { devices ->
            localCastDevices = devices
            localCastDiscoveryStatus = if (devices.isEmpty()) "Open TV casting → Receive from phone on the TV. Both devices need the same local network."
                else "Choose a TV. Allow the connection on its screen."
        }, { error -> localCastDiscoveryStatus = error }).also { it.start() }
    }
    internal fun stopLocalDiscovery() { localDiscovery?.close(); localDiscovery = null }
    fun openTvReceiver() {
        stopAll()
        context.startActivity(Intent(context, app.grandvisor.cast.local.PitwallReceiverActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    internal var externalDisplayRequested by mutableStateOf(false)
        private set
    internal var externalDisplayActive by mutableStateOf(false)
        private set
    internal var externalDisplayName by mutableStateOf("Wireless display")
        private set
    internal var stopExternalDisplay: () -> Unit = {}
    private var externalRequestDeadline = 0L
    internal fun reportExternalDisplayStatus(text: String) { message = text }
    internal fun setExternalDisplay(active: Boolean, name: String = externalDisplayName) {
        externalDisplayActive = active; externalDisplayName = name
    }
    internal fun clearExternalDisplayRequest() {
        externalDisplayRequested = false; externalDisplayActive = false
        tiles.forEach { it.feed.setExternalQualityFloor(false) }
    }
    internal fun requestExternalDisplayPlayback() {
        if (tiles.isEmpty()) { message = "Open the feeds before connecting a wireless display."; return }
        externalDisplayRequested = true
        externalRequestDeadline = android.os.SystemClock.elapsedRealtime() + 120_000L
        scope.launch {
            kotlinx.coroutines.delay(120_000)
            if (externalDisplayRequested && !externalDisplayActive && android.os.SystemClock.elapsedRealtime() >= externalRequestDeadline) clearExternalDisplayRequest()
        }
    }
    fun openMiracast() {
        castPickerOpen = false
        stopFullSceneCast()
        requestExternalDisplayPlayback()
        message = if (app.grandvisor.cast.local.Miracast.open(context)) {
            "Choose your TV in wireless display controls. If Android exposes a separate TV display, Pitwall moves the picture there and leaves this phone as the controller."
        } else {
            "Open Quick Settings → Smart View and choose the TV. Pitwall uses a separate TV display when Samsung exposes one; ordinary mirroring otherwise keeps the phone picture visible."
        }
    }
    /** Called immediately before opening Google's standard route dialog. */
    internal fun chooseGoogleCast() {
        stopFullSceneCast()
        localChosen = false
        googleCastSelected = true
        castPickerOpen = false
    }
    internal fun connectLocalCast(device: app.grandvisor.cast.local.PitwallDevice, televisionCode: String? = null) {
        stopFullSceneCast()
        connectLocalCastAttempt(device, null, true, televisionCode)
    }

    private fun connectLocalCastAttempt(device: app.grandvisor.cast.local.PitwallDevice,
                                        reconnectKey: String?, retryAllowed: Boolean, televisionCode: String? = null) {
        val attempt = castCoordinator.beginConnection()
        localChosen = true; localReady = false; castDeviceName = device.name
        castPickerOpen = false; castBusy = true
        castStatus = "Connecting to ${device.name}…"; message = castStatus
        runCatching { app.grandvisor.cast.local.CastConnectionService.start(context) }
            .onFailure { android.util.Log.w("PitwallCast", "Connected-device background service could not start: ${it.javaClass.simpleName}") }
        localConnectionJob = scope.launch {
            var provisional: app.grandvisor.cast.local.PitwallTls.Provisional? = null
            var assigned = false
            val decision = kotlinx.coroutines.CompletableDeferred<Boolean>()
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    provisional = app.grandvisor.cast.local.PitwallTls.connect(
                        app.grandvisor.cast.local.PitwallTls.identity(), device.address, device.port)
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (attempt != localConnectionGeneration || !localChosen) return@launch
                val secured = requireNotNull(provisional)
                val socket = secured.socket
                val remembered = app.grandvisor.cast.local.PitwallRememberedPeers.contains(context, secured.session.trustKey)
                if (reconnectKey != null && (!remembered || secured.session.trustKey != reconnectKey))
                    throw IOException("Remembered TV identity changed")
                // A code entered from the physical screen is an independent
                // authentication of the actual TLS peer, not of its mDNS name.
                val selectedByCode = televisionCode != null
                if (selectedByCode && !app.grandvisor.cast.local.PitwallPairingCode.matchesTelevisionIdentity(
                        requireNotNull(televisionCode), secured.session.peerSelectionIdentity)) {
                    castStatus = "TV identity code does not match. Check the code on the TV."
                    message = castStatus
                    castBusy = false
                    return@launch
                }
                if (!remembered && selectedByCode) {
                    castAwaitingTvApprovalCode = secured.session.code
                    castStatus = "Compare the code and approve on your TV."
                    message = castStatus
                } else if (!remembered) {
                    castPairingDecision = decision
                    castPairingCode = secured.session.code
                    val accepted = kotlinx.coroutines.withTimeoutOrNull(90_000) { decision.await() } == true
                    if (!accepted) throw IOException("Pairing declined or timed out")
                } else {
                    // A forgotten phone on the TV can still compare the code.
                    castStatus = "Connecting to remembered TV. Code: ${secured.session.code}"
                    message = castStatus
                }
                if (attempt != localConnectionGeneration || !localChosen) return@launch
                castPairingCode = null; castPairingDecision = null
                lateinit var next: app.grandvisor.cast.local.FcastConnection
                next = app.grandvisor.cast.local.FcastConnection(scope, socket, { packet ->
                    if (attempt == localConnectionGeneration && localConnection === next) receiveLocalCast(packet, reconnectKey != null)
                }, { reason ->
                    if (attempt == localConnectionGeneration && localConnection === next) {
                        val retry = app.grandvisor.cast.CastRecoveryPolicy.canRetry(
                            retryAllowed, localReady, localChosen, reason,
                            app.grandvisor.cast.local.PitwallRememberedPeers.contains(context, secured.session.trustKey))
                        localConnection = null; localReady = false
                        castAwaitingTvApprovalCode = null
                        // Main.immediate cancellation can execute the old finally inline.
                        // Revoke its slot before cancel so it cannot retire the retained service.
                        val disconnectedJob=localConnectionJob
                        localConnectionJob=null
                        disconnectedJob?.cancel()
                        val disconnectedPreparation=castPreparationJob
                        castPreparationJob=null
                        disconnectedPreparation?.cancel()
                        val reconnectRoute = directCast?.takeIf { route ->
                            retry && castPlaybackHandedOff && tiles.singleOrNull()?.let { tile ->
                                tile.id == route.tileId && tile.contentId == route.contentId &&
                                    tile.channel.channelId == route.channel && tile.feed.sourceStream.profileLabel == route.label
                            } == true
                        }
                        if (reconnectRoute != null) {
                            remoteCastClock.update(castFramePositionMs, false, playbackSpeed, durationMs)
                            reconnectingDirect = reconnectRoute
                            releaseCastRelay(resumeLocal=false, retainConnectionService=true, preserveDirectHandoff=true)
                        } else releaseCastRelay(retainConnectionService=retry)
                        castBusy = false
                        if (retry) {
                            castBusy = true
                            castStatus = "TV connection interrupted. Reconnecting securely…"; message = castStatus
                            localConnectionJob = scope.launch {
                                kotlinx.coroutines.delay(1_500)
                                if (attempt == localConnectionGeneration && localChosen && localConnection == null)
                                    connectLocalCastAttempt(device, secured.session.trustKey, false)
                            }
                        } else {
                            castStatus = "TV disconnected ($reason). Choose the TV again to reconnect."; message = castStatus
                        }
                    }
                }, secureSession = secured.session)
                localConnection = next; assigned = true; next.start(handshakeTimeoutMs = 100_000)
                next.send(app.grandvisor.cast.local.FcastProtocol.VERSION, JSONObject().put("version", 3))
                kotlinx.coroutines.delay(95_000)
                if (!localReady && localConnection === next) {
                    next.close()
                    castStatus = "The TV did not confirm GrandVisor layout support. Reopen Receive from phone on the TV."; message = castStatus
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (attempt == localConnectionGeneration) {
                    if (reconnectingDirect != null) releaseCastRelay()
                    castBusy = false; castStatus = "Unable to connect to the TV: ${error.javaClass.simpleName}"; message = castStatus
                }
            } finally {
                if (!assigned) {
                    runCatching { provisional?.socket?.close() }
                    if (attempt == localConnectionGeneration) castAwaitingTvApprovalCode = null
                }
                if (castPairingDecision === decision) { castPairingDecision = null; castPairingCode = null }
                // A socket-close callback can install a delayed retry before
                // this cancelled attempt finishes. Never clear its job/service.
                if (attempt == localConnectionGeneration &&
                    localConnectionJob === kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]) {
                    localConnectionJob = null
                    if (localConnection == null) app.grandvisor.cast.local.CastConnectionService.stop(context)
                }
            }
        }
    }
    private fun receiveLocalCast(packet: app.grandvisor.cast.local.FcastProtocol.Packet, automaticRetry: Boolean) {
        val body = packet.body
        val protocol = app.grandvisor.cast.local.FcastProtocol
        try {
            when (packet.opcode) {
                protocol.VERSION -> {
                    require(body != null && body.getInt("version") >= 3) { "Receiver does not support the GrandVisor FCast connection" }
                    localConnection?.send(protocol.INITIAL, JSONObject().put("displayName", android.os.Build.MODEL)
                        .put("appName", "GrandVisor TV").put("appVersion", BuildConfig.VERSION_NAME).put("pitwallScene", 1)
                        .put("pitwallOverlays", 1).put("pitwallCaptions", 1).put("pitwallCaptionOwnerControl", 1)
                        .put("pitwallMapPredictionSteps", app.grandvisor.cast.CastTimingProtocol.MAX_PREDICTION_STEPS)
                        .put("pitwallRememberedPeers", 1).put("pitwallAutomaticRetry", automaticRetry))
                }
                protocol.INITIAL -> {
                    require(body?.optInt("pitwallScene") == 1) { "This receiver cannot arrange GrandVisor video windows" }
                    if (!localReady) {
                        localConnection?.handshakeComplete()
                        localTimingSupported = body?.optInt("pitwallOverlays") == 1
                        localOvertakesSupported = localTimingSupported && body?.optInt("pitwallOvertakes") == 1
                        localWidevineSupported = body?.optInt("pitwallWidevine") == 1
                        localDirectSupported = body?.optInt("pitwallDirect") == 1
                        localDirectQualitySupported = body?.optInt("pitwallDirectQuality") == 1
                        localCaptionsSupported = body?.optInt("pitwallCaptions") == 1
                        localCaptionOwnerControl = body?.optInt("pitwallCaptionOwnerControl") == 1
                        remoteCaptionTracks = emptyList()
                        localMapPredictionSteps = app.grandvisor.cast.CastTimingProtocol.predictionStepsForReceiver(
                            body?.optInt("pitwallMapPredictionSteps", 0) ?: 0)
                        android.util.Log.i("PitwallCast", "TIMING_RX_CAPABILITY predictionSteps=$localMapPredictionSteps " +
                            "captions=$localCaptionsSupported nativeDRM=$localWidevineSupported")
                        if (body?.optInt("pitwallRememberedPeers") == 1) {
                            localConnection?.secureSession?.let {
                                app.grandvisor.cast.local.PitwallRememberedPeers.remember(context, it.trustKey)
                            }
                        }
                        castAwaitingTvApprovalCode = null
                        localReady = true; castBusy = false
                        castStatus = "Connected securely to $castDeviceName."
                        message = castStatus
                        val reconnectRoute = reconnectingDirect
                        if (reconnectRoute != null) {
                            val tile = tiles.singleOrNull()?.takeIf {
                                it.id == reconnectRoute.tileId && it.contentId == reconnectRoute.contentId &&
                                    it.channel.channelId == reconnectRoute.channel && it.feed.sourceStream.profileLabel == reconnectRoute.label
                            }
                            if (tile != null && localDirectSupported && localWidevineSupported &&
                                (!(towerOpen || mapMode != MapMode.OFF) || localTimingSupported)) {
                                prepareDirectCast(tile)
                                if (directCast == null) releaseCastRelay()
                            } else {
                                releaseCastRelay()
                                castStatus = "The previous TV route is no longer available. Playback returned to this device."
                                message = castStatus
                            }
                        } else startFullSceneCast()
                    }
                }
                protocol.UI_CONTROL -> if (body != null) {
                    val action = body.optString("action")
                    if (action == "nativeAudioResult") {
                        if (!castCoordinator.accepts(body.optString("playbackId"))) return
                        val session = nativeComposedCast ?: return
                        if (body.optInt("index", -1) != session.selectedAudioIndex) return
                        if (!body.optBoolean("selected", false)) {
                            castStatus = "The TV could not select that native audio track. Reopening the authorized stream."
                            message = castStatus
                            prepareNativeComposedCast(tiles.toList())
                        }
                        return
                    }
                    if (action == "captions") {
                        // For baked output the phone is the only real caption
                        // renderer. A receiver may request settings, never cues.
                        if (!localCaptionOwnerControl || !castingActive ||
                            !castCoordinator.accepts(body.optString("playbackId"))) return
                        val request = app.grandvisor.cast.local.CaptionControlProtocol.decode(body)
                        settings.updateCaptionLanguage(request.language)
                        request.appearance?.let {
                            settings.previewCaptionAppearance(it)
                            settings.saveCaptionAppearance()
                        }
                        if (bakedCastSession != null) setCaptionsEnabled(request.enabled)
                        else {
                            // Native receiver already applied the preference. Mirror
                            // it for the phone menu and eventual local handback.
                            settings.updateSubtitles(request.enabled)
                            applyCaptionPreference()
                        }
                        return
                    }
                    if (!localTimingSupported) return
                    if (body.has("playbackId") && !castCoordinator.accepts(body.optString("playbackId"))) return
                    if (action == "seek") {
                        val target = body.getDouble("time")
                        require(target.isFinite() && target in 0.0..604800.0)
                        seekTo((target * 1000).toLong())
                    } else {
                        val number = body.optString("number")
                        require(number.matches(Regex("[0-9]{1,3}")))
                        val policy=app.grandvisor.cast.CastDriverSelectionPolicy
                        if(!policy.allowed(action,settings.mapDriverSelection,mapMode))return
                        when(action){
                            policy.MAP,policy.TOWER,policy.LEGACY -> showOnboard(number)
                            policy.PIT -> pitDriver = if (pitDriver == number) null else number
                        }
                    }
                }
                protocol.TIMING -> if (localTimingSupported && body != null &&
                    body.optString("playbackId") == localLoadId) {
                    when (body.optString("kind")) {
                        "clockReply" -> {
                            if (castPlaybackHandedOff && bakedCastSession == null &&
                                castTimingClockProbe.accept(body, localLoadId, castTimingEpoch)) {
                                android.util.Log.d("PitwallCast", "TIMING_CLOCK_PROBE_ACCEPTED epoch=$castTimingEpoch")
                            }
                        }
                        "drawn" -> {
                            android.util.Log.i("PitwallCast", "TIMING_UI_INITIAL_DRAW rows=${body.optInt("rows")} cars=${body.optInt("cars")}")
                            // One initial draw is not evidence that subsequent telemetry
                            // continues advancing. Sustained freshness is verified below.
                        }
                        "health" -> {
                            val frameAge = body.optLong("frameAgeMs", -1L)
                            val tableAge = body.optLong("tableAgeMs", -1L)
                            val acceptedFrames = body.optLong("frames", 0L)
                            val acceptedTables = body.optLong("tables", 0L)
                            val epochMismatch = body.optLong("epochMismatch", 0L)
                            val tableMismatch = body.optLong("tableMismatch", 0L)
                            val recoveredTableAhead = body.optLong("recoveredTableAhead", 0L)
                            val mapClockDeltaMs = body.optLong("mapClockDeltaMs", -1L)
                            val mapFutureHeadroomMs = body.optLong("mapFutureHeadroomMs", 0L)
                            val mapPredictionSaturated = body.optBoolean("mapPredictionSaturated", false) ||
                                body.optBoolean("mapStartsAhead", false)
                            android.util.Log.i("PitwallCast", "TIMING_REMOTE_HEALTH " +
                                "frames=$acceptedFrames tables=$acceptedTables " +
                                "frameAgeMs=$frameAge tableAgeMs=$tableAge " +
                                "epochMismatch=$epochMismatch tableMismatch=$tableMismatch recoveredTableAhead=$recoveredTableAhead " +
                                "remoteEpoch=${body.optLong("epoch", -1L)} localEpoch=$castTimingEpoch " +
                                "mapClockDeltaMs=$mapClockDeltaMs mapFutureHeadroomMs=$mapFutureHeadroomMs " +
                                "mapPredictionSaturated=$mapPredictionSaturated")
                            if (castSceneConfirmed && castPlaybackHandedOff &&
                                bakedCastSession == null && (towerOpen || mapMode != MapMode.OFF)) {
                                val good = app.grandvisor.cast.CastTimingHealthPolicy.healthy(
                                    frameAge, tableAge, mapMode != MapMode.OFF, towerOpen,
                                    playing && !castRemoteBuffering,
                                    predictionSaturated = mapPredictionSaturated)
                                castStatus = if (good) {
                                    "Playing on $castDeviceName with current timing tower/map updates."
                                } else {
                                    if (mapPredictionSaturated)
                                        "Pitwall Cast driver motion is waiting for fresh positions on $castDeviceName. Export the phone log."
                                    else "Pitwall Cast timing updates are delayed on $castDeviceName. Export the phone log."
                                }
                            }
                        }
                    }
                }
                protocol.PING -> localConnection?.send(protocol.PONG)
                protocol.RENDERING -> {
                    if (!castCoordinator.accepts(body?.optString("playbackId").orEmpty()) || !castingActive) return
                    localLoadWatchdog?.cancel(); localLoadWatchdog = null
                    castSceneConfirmed = true
                    reconnectingDirect = null
                    android.util.Log.i("PitwallCast", "LOCAL_LOAD_RENDERED id=$localLoadId")
                    castResources.confirmRendering()
                    if (bakedCastSession == null) {
                        val alreadyHandedOff = castPlaybackHandedOff
                        handOffCastPlayback()
                        if (alreadyHandedOff) sendCaptionPreferenceToReceiver()
                    }
                    else { bakedCastSession?.receiverRendering = true; singleDecoderScenePlayer?.player?.volume = 0f; sendCaptionPreferenceToReceiver(); android.util.Log.i("PitwallCast", "BAKED_CAST_RECEIVER_CONFIRMED feeds=${bakedCastSession?.feeds} picture=${bakedCastSession?.width}x${bakedCastSession?.height} senderMode=BAKED_PRODUCER visibleVideoRequested=false") }
                    val height = nativeComposedCast?.geometry?.displayHeight ?: castRelay?.session?.sourceDisplayHeight
                    castStatus = if (bakedCastSession != null) "Streaming the baked phone picture, tower, map and commentary to $castDeviceName."
                        else "Playing on $castDeviceName in the phone video layout." + (height?.let { " ${it}p sources." } ?: "")
                    message = castStatus
                    val native = nativeComposedCast
                    val wanted = tiles.firstOrNull { it.audible }
                    if (native != null && wanted != null && wanted.feed.sourceStream.profileLabel != native.audioLabel)
                        setAudio(wanted)
                }
                protocol.PLAYBACK_UPDATE -> if (localReady && body != null) {
                    val packetId = if (body.has("playbackId")) body.optString("playbackId") else null
                    if (packetId != null && !castCoordinator.accepts(packetId)) return
                    val state = body.optInt("state", -1)
                    val time = body.optDouble("time", Double.NaN)
                    val duration = body.optDouble("duration", Double.NaN)
                    val speed = body.optDouble("speed", playbackSpeed.toDouble())
                    if (!app.grandvisor.cast.CastRecoveryPolicy.validPlaybackStatus(state, time, duration, speed)) {
                        android.util.Log.w("PitwallCast", "CAST_STATUS_REJECTED opcode=${packet.opcode} load=$localLoadId reason=INVALID_CLOCK_OR_STATE")
                        return
                    }
                    // Decode optional metadata before advancing the accepted epoch.
                    val captionOffers = if (localCaptionsSupported) body.optJSONArray("captionTracks")?.let { offered ->
                        try { app.grandvisor.cast.local.CaptionTrackProtocol.decode(offered) }
                        catch (_: IllegalArgumentException) {
                            android.util.Log.w("PitwallCast", "CAST_STATUS_METADATA_REJECTED load=$localLoadId kind=captionTracks")
                            null
                        } catch (_: org.json.JSONException) {
                            android.util.Log.w("PitwallCast", "CAST_STATUS_METADATA_REJECTED load=$localLoadId kind=captionTracks")
                            null
                        }
                    } else null
                    val previousClockEpoch = castTimingEpoch
                    if (!castCoordinator.acceptClock(packetId, body.optLong("clockEpoch", 0L))) return
                    if (previousClockEpoch != castTimingEpoch) castTimingClockProbe.invalidate()
                    if (DiagnosticLogs.recording && packetId == localLoadId && state in 1..2) {
                        app.grandvisor.cast.local.ReceiverDecoderReceipt.decode(body.optJSONObject("decoderReceipt"),
                            localLoadId,castTimingEpoch)?.let { receipt ->
                            val prior = localReceiverDecoderReceipt?.first
                            if (prior == null || receipt.follows(prior))
                                localReceiverDecoderReceipt = receipt to android.os.SystemClock.elapsedRealtime()
                        }
                    }
                    val wall = body.optLong("wallClockMs", 0)
                    if (wall in 946684800000L..4102444800000L) remoteWallClockBaseMs = wall - (time * 1000).toLong()
                    if (directCast != null && localDirectQualitySupported && packetId == localLoadId) {
                        val metadata = runCatching {
                            val offers = body.optJSONArray("directQualityOffers")?.let {
                                app.grandvisor.cast.local.DirectQualityProtocol.decodeOffers(it)
                            }
                            val actual = body.optJSONArray("directQualityActual")?.let {
                                app.grandvisor.cast.local.DirectQualityProtocol.decodeOffers(org.json.JSONArray().put(it)).single()
                            }
                            Triple(offers, body.optInt("directQualityRequested", -1).takeIf { it >= 0 }, actual)
                        }.onFailure {
                            android.util.Log.w("PitwallCast", "CAST_STATUS_METADATA_REJECTED load=$localLoadId kind=directQuality")
                        }.getOrNull()
                        if (metadata != null) {
                            metadata.first?.let { if (remoteDirectQualityOffers != it) remoteDirectQualityOffers = it }
                            remoteDirectRequested = metadata.second
                            remoteDirectActual = metadata.third
                        }
                    }
                    if (captionOffers != null) remoteCaptionTracks = captionOffers
                    if (state == 0 && castPlaybackHandedOff) {
                        remoteCastClock.update((time * 1000).toLong(), false, speed.toFloat(), (duration * 1000).toLong())
                        if (body.optBoolean("finished")) playing = false
                        releaseCastRelay(); castStatus = "TV playback stopped. Playback returned to this device."
                    } else if (state == 0 && packetId == localLoadId && bakedCastSession?.receiverRendering == true) {
                        // The baked sender still owns the source decoder; it never sets
                        // castPlaybackHandedOff. A confirmed receiver stop must retire it.
                        if (body.optBoolean("finished")) playing = false
                        releaseCastRelay()
                        castStatus = "TV playback stopped. Playback returned to this device."
                        message = castStatus
                    } else if (state in 1..2) {
                        if (duration > 0 && bakedCastSession == null) durationMs = (duration * 1000).toLong()
                        val wasAdvancing = playing && !castRemoteBuffering
                        castRemoteBuffering = body.optBoolean("buffering")
                        if (wasAdvancing != (state == 1 && !castRemoteBuffering) ||
                            kotlin.math.abs(speed.toFloat() - playbackSpeed) > .001f)
                            castTimingClockProbe.invalidate()
        googleTimingClockProbe.invalidate()
                        bakedCastSession?.updateReceiverBuffering(castRemoteBuffering)
                        remoteCastClock.reconcile((time * 1000).toLong(), state == 1 && !castRemoteBuffering, speed.toFloat(), (duration * 1000).toLong())
                        if (castPlaybackHandedOff) { playing = state == 1; positionMs = remoteCastClock.positionMs() }
                    }
                }
                protocol.ERROR -> {
                    if (body?.optString("code") == "USER_DISCONNECT") {
                        stopCasting(true)
                        castStatus = "The TV ended the connection."; message = castStatus
                        return
                    }
                    if (body?.has("playbackId") == true && body.optString("playbackId") != localLoadId) return
                    castPreparationJob?.cancel(); castPreparationJob = null
                    releaseCastRelay(); castBusy = false
                    castStatus = DiagnosticRedaction.redact(body?.optString("message") ?: "TV playback failed").take(220)
                    message = castStatus
                }
            }
        } catch (error: Exception) {
            android.util.Log.w("PitwallCast", "CAST_CONTROL_HANDLER_FAILURE opcode=${packet.opcode} load=$localLoadId type=${error.javaClass.simpleName} reason=" +
                DiagnosticRedaction.redact(error.message.orEmpty()).take(160))
            castStatus = DiagnosticRedaction.redact(error.message.orEmpty()).take(220); message = castStatus
            localConnection?.rejectControl()
        }
    }
    private fun loadLocalCastMedia(
        relay: app.grandvisor.cast.SceneCastRelay,
        scene: JSONObject = castVideoScene(relay.session) ?: throw IOException("The phone layout is not ready."),
    ) {
        val link = localConnection ?: throw IOException("TV disconnected during preparation")
        val time = castFramePositionMs.coerceAtLeast(0L)
        val nextLoadId = java.util.UUID.randomUUID().toString()
        val body = JSONObject()
            .put("container", "application/x-mpegURL").put("url", relay.googleCastMediaUrl)
            .put("time", time / 1000.0).put("speed", playbackSpeed).put("volume", if (mutedAll) 0 else 1)
            .put("metadata", JSONObject().put("type", 0).put("title", "GrandVisor TV")
                .put("custom", JSONObject().put("pitwallScene", scene).put("playbackId", nextLoadId)))
        if (!link.sendPlaybackLoad(body, playing)) throw IOException("TV rejected playback load")
        localLoadId = nextLoadId
        android.util.Log.i("PitwallCast", "CAST_RELAY_LOAD id=$localLoadId relay=${relay.diagnosticRelayId} route=PITWALL_ARCHIVE")
        castSceneConfirmed = false
        remoteCastClock.update(time, playing, playbackSpeed, relay.session.durationUs / 1000)
        castStatus = "Waiting for the TV's first rendered frame…"; message = castStatus
    }
    private fun handOffCastPlayback(googlePositionMs: Long? = null, googleDurationMs: Long? = null) {
        if (!castPlaybackHandedOff) castSourceWallClockBaseMs = leaderTile()?.feed?.let { feed ->
            feed.wallClockMs()?.minus(feed.player.currentPosition)
        }
        castResources.confirmRendering()
        if (castPlaybackHandedOff || !castingActive) return
        if (!localChosen) {
            val clock = app.grandvisor.cast.CastRecoveryPolicy.handoffClock(googlePositionMs, googleDurationMs,
                castFramePositionMs, castRelay?.session?.durationUs?.div(1000) ?: durationMs)
            remoteCastClock.update(clock.first, playing, playbackSpeed, clock.second)
        }
        cancelQualityRestart()
        castPlaybackHandedOff = true
        ProtectedHevcLiveComposition.updateLocalNativeHeaderPreference(false)
        sendCaptionPreferenceToReceiver()
        tiles.forEach { it.feed.suspendForRemotePlayback(true) }
        if ((nativeComposedCast != null || directCast != null) && (protectedCompositionHost != null || playbackWork.captureJob != null)) {
            // A late remote acknowledgement must not synchronously restore a
            // still-parked descriptor source. The finite session is already
            // suspended and returnCastPlayback can resume its exact owner.
            if(!needsDeferredModeRestore())stopProtectedCompositionPresentation(keepSourceVideoDisabled = true)
            tiles.forEach { it.feed.suspendForRemotePlayback(true) }
        }
        radioPlayer?.pause()
        android.util.Log.i("PitwallCast", "LOCAL_PLAYBACK_STOPPED transport=${if (localChosen) "FCast" else "GoogleCast"} feeds=${tiles.size} senderMode=REMOTE_CONTROLLER visibleVideoRequested=false audibleAudioRequested=false")
    }
    private fun returnCastPlayback() {
        if (!castPlaybackHandedOff) return
        val target = remoteCastClock.positionMs()
        val receiverOrigin=remoteWallClockBaseMs ?: castSourceWallClockBaseMs
        val returning=tiles.toList()
        val finiteHost=protectedCompositionHost?.takeIf{singleDecoderSceneActive}
        val single=settings.decoderMode==DecoderMode.SINGLE
        val fallback=if(single&&finiteHost==null)
            PlanRNativeFallbackPolicy.choose(returning.map{
                PlanRNativeFallbackPolicy.Candidate(it.id,it.feed.activeVideoDecoderCount,it.audible)
            },returning.firstOrNull{it.audible}?.id) else null
        castPlaybackHandedOff = false
        ProtectedHevcLiveComposition.updateLocalNativeHeaderPreference(settings.nativeRustStitching && !castingActive)
        // Restore the clock and ownership before preparing retired replay
        // periods. Parked video feeds must not compete with the returning
        // composed decoder or the one ordinary preview.
        returning.forEach {
            it.feed.playerOrNull?.playWhenReady=false
            it.feed.suspendForRemotePlayback(false)
            if(single&&returning.size>=2)it.feed.setProtectedCompositionVideoRole(false,1,1)
            else it.feed.clearProtectedCompositionVideoRole()
            val localTarget=app.grandvisor.cast.local.ReceiverTimeline.restorePosition(
                receiverOrigin,target,it.feed.windowStartMs())
            if(finiteHost==null||it===finiteHost){
                val priorAtlas=it.feed.installedArchiveAtlas
                try {
                    if(it===finiteHost && it.feed.archiveSpliceSeekSource(localTarget)?.let { candidate ->
                        candidate.sourceLabels!=returning.map{tile->tile.feed.sourceStream.profileLabel}
                    }==true)throw IOException("Replay camera ownership changed before the receiver returned")
                    it.feed.seekFromControls(localTarget)
                    if(it===finiteHost && it.feed.installedArchiveAtlas!=null && it.feed.installedArchiveAtlas!==priorAtlas){
                        bindInstalledClearScene(it.feed,returning)
                        layoutRequest++
                    }
                } catch(error:Exception){
                    android.util.Log.w("PitwallCast","CAST_RETURN_SEEK_DECLINED type=${error.javaClass.simpleName}")
                    message="Could not restore the receiver's replay position."
                }
            }
        }
        if(single&&finiteHost==null)singleDecoderFallbackTileId=fallback
        applyVideoBudget()
        val audible=returning.firstOrNull{it.audible}
        val ordered=returning.sortedBy{if(it===finiteHost||it.id==fallback)0 else if(it===audible)1 else 2}
        ordered.forEach{
            val ownsProgramme=finiteHost?.let{host->it===host}?:it.audible
            val ownsVideo=if(single)it===finiteHost||it.id==fallback else it.feed.showingVideo
            it.feed.setAudible(ownsProgramme&&!mutedAll)
            // Non-host finite players are parked and must stay parked.
            // Ordinary sources retain their existing future track-switch
            // readiness even when currently video/audio disabled.
            if(finiteHost==null||it===finiteHost)it.feed.prepareAfterRemoteHandback()
            it.feed.playerOrNull?.playWhenReady=playing&&(!single||ownsProgramme||ownsVideo)
        }
        if (singleDecoderSceneActive) {
            if (settings.nativeRustStitching && !castingActive)
                singleDecoderScenePlayer?.archiveSceneSession?.configureNativeClear(context)
            tiles.firstOrNull { it.audible }?.let { tile ->
                singleDecoderScenePlayer?.let { owner ->
                    if (!deferArchiveAudioSelection(owner, tile, false))
                        owner.selectArchiveAudio(tile.feed.sourceStream.profileLabel)
                }
            }
            singleDecoderScenePlayer?.setAudible(!mutedAll)
        } else if (settings.decoderMode == DecoderMode.SINGLE && tiles.size >= 2) {
            tiles.firstOrNull()?.let { startArchiveSingleDecoderComposition(it.contentId) }
        } else tiles.forEach { it.feed.setAudible(it.audible && !mutedAll) }
    }

    fun showGoogleCastStatus() {
        message = if (googleCastAvailable) {
            "Choose a Google Cast device from the Cast button in the player."
        } else {
            "Google Cast is unavailable here. Check that Google Play services is installed and updated."
        }
    }
    fun updateGoogleCastAvailability(available: Boolean) {
        googleCastAvailable = available
        // Discovery availability can disappear while an established SDK session remains active.
        // Only the session lifecycle owns that remote client.
        if (!available && googleCastSession == null) googleCastRemoteClient = null
    }
    fun onGoogleCastSessionAvailable(session: com.google.android.gms.cast.framework.CastSession) {
        if (localChosen || !googleCastSelected) return
        if (googleCastSession !== session) {
            googleTimingNegotiationJob?.cancel(); googleTimingNegotiationJob = null
            googleTimingNegotiation.reset()
            clearGoogleTimingLoad()
            googleVideoOnlyConsent = false
            castVideoOnlyOffer = false
            // A new SDK session cannot inherit the previous receiver's
            // acknowledged media or suppress a load of the same relay URL.
            if (googleCastSession != null) releaseCastRelay()
        }
        googleCastSession = session
        googleCastRemoteClient?.unregisterCallback(googleRemoteCallback)
        googleCastRemoteClient = session.remoteMediaClient
        googleCastRemoteClient?.registerCallback(googleRemoteCallback)
        castDeviceName = session.castDevice?.friendlyName ?: "Google Cast TV"
        if (googleCastRemoteClient == null) return
        // Start while the selected Cast session is becoming available, rather
        // than waiting until the relay has completed expensive preparation.
        runCatching { app.grandvisor.cast.local.CastConnectionService.start(context) }
            .onFailure { android.util.Log.w("PitwallCast", "CAST_BACKGROUND_SERVICE_FAILED route=GOOGLE_SESSION type=${it.javaClass.simpleName}") }
        if (usesLayoutCastReceiver) runCatching {
            session.setMessageReceivedCallbacks(app.grandvisor.cast.CastSceneProtocol.NAMESPACE) { _, _, text ->
                if (googleCastSession !== session || localChosen) return@setMessageReceivedCallbacks
                val event = runCatching { JSONObject(text) }.getOrNull() ?: return@setMessageReceivedCallbacks
                when (event.optString("type")) {
                    "timingCapabilities" -> googleTimingNegotiation.accept(event)
                    "clockReply" -> if(googleTimingLoadId==googleLoadId) {
                        googleTimingClockProbe.accept(event,googleLoadId,googleTimingEpoch)
                    }
                    "timingDrawn" -> {
                        if (googleTimingLoadId == googleLoadId &&
                            googleTimingDrawGate.accept(event,googleLoadId,googleTimingEpoch,mapMode!=MapMode.OFF,towerOpen)) {
                            googleTimingAckId = googleLoadId
                            googleRemoteCallback.onStatusUpdated()
                        }
                    }
                    "timingResync" -> {
                        if (googleTimingLoadId == googleLoadId && event.optString("playbackId") == googleLoadId) {
                            val now=android.os.SystemClock.elapsedRealtime()
                            if(googleTimingLastResyncMs!=Long.MIN_VALUE && now-googleTimingLastResyncMs<250L) return@setMessageReceivedCallbacks
                            googleTimingLastResyncMs=now
                            val minimum=app.grandvisor.cast.GoogleTimingDrawGate.integer(event,"minimumEpoch") ?: return@setMessageReceivedCallbacks
                            if(minimum !in 0L..(googleTimingEpoch+1L))return@setMessageReceivedCallbacks
                            if(minimum>googleTimingEpoch){googleTimingEpoch=minimum;googleTimingAckId=null;googleTimingDrawGate.clear();googleTimingClockProbe.invalidate()}
                            googleTimingDrawGate.retire(googleTimingSendSerial)
                            googleTimingSendSerial++
                            googleTimingSending = false
                            googleTimingRefresh?.invoke()
                        }
                    }
                    "rendering" -> {
                        // Receiver ACK and CAF status can arrive in either order.
                        // Retain only the current identity; onStatusUpdated still
                        // requires matching adopted media before handing off.
                        val acknowledgedId = event.optString("playbackId")
                        if (!app.grandvisor.cast.CastRecoveryPolicy.matchesRenderingAck(googleLoadId, acknowledgedId))
                            return@setMessageReceivedCallbacks
                        googleRenderingAckId = acknowledgedId
                        googleRemoteCallback.onStatusUpdated()
                        android.util.Log.i("PitwallCast", "SCENE_RENDERING_ACK sources=${event.optInt("sources")}")
                    }
                    "receiverStats" -> {
                        if (!DiagnosticLogs.recording) return@setMessageReceivedCallbacks
                        val now = android.os.SystemClock.elapsedRealtime()
                        val id = event.optString("playbackId")
                        val sample = app.grandvisor.cast.GoogleReceiverStatsGate.Sample(
                            event.optLong("seq", -1), event.optLong("receiverElapsedMs", -1),
                            event.optLong("positionMs", -2), event.optLong("bufferedAheadMs", -2),
                            event.optInt("readyState", -2), event.optInt("paused", -2),
                            event.optInt("seeking", -2), event.optLong("totalFrames", -2),
                            event.optLong("droppedFrames", -2))
                        if (googleReceiverStats.accept(googleLoadId, id, now, sample)) {
                            android.util.Log.i("PitwallCast", "GOOGLE_RECEIVER_STATS loadId=$googleLoadId elapsedMs=$now " +
                                "seq=${sample.sequence} receiverElapsedMs=${sample.receiverElapsedMs} " +
                                "positionMs=${sample.positionMs} bufferedAheadMs=${sample.bufferedAheadMs} " +
                                "readyState=${sample.readyState} paused=${sample.paused} seeking=${sample.seeking} " +
                                "totalFrames=${sample.totalFrames} droppedFrames=${sample.droppedFrames} scope=SAMPLED_RECEIVER_MEDIA")
                        }
                    }
                    "error" -> {
                        if (googleLoadId.isEmpty() || event.optString("playbackId") != googleLoadId)
                            return@setMessageReceivedCallbacks
                        castStatus = "TV layout receiver: " + DiagnosticRedaction.redact(event.optString("message")).take(180)
                        message = castStatus
                        android.util.Log.w("PitwallCast", DiagnosticRedaction.redact(castStatus.orEmpty()))
                    }
                }
            }
        }.onFailure { android.util.Log.w("PitwallCast", "Scene channel registration failed: ${it.javaClass.simpleName}") }
        fun proceed() {
            if (googleCastSession !== session || localChosen) return
            val baked = bakedCastSession
            val relay = castRelay
            if (baked != null) { if (baked.playable) loadGoogleBakedCast(baked) }
            else if (relay != null) loadGoogleCastMedia(relay) else startFullSceneCast()
        }
        // Do not change default routing or delay standard receivers. This
        // opt-in proof path waits for capability BEFORE selecting a route.
        if (app.grandvisor.cast.GoogleTimingExperiment.requested && usesLayoutCastReceiver &&
            googleTimingNegotiation.version == 0) {
            if (googleTimingNegotiationJob?.isActive == true) return
            googleTimingNegotiationJob = scope.launch {
                runCatching { session.sendMessage(app.grandvisor.cast.CastSceneProtocol.NAMESPACE,
                    googleTimingNegotiation.probe().toString()) }
                repeat(15) {
                    if (googleTimingNegotiation.version == 1) return@repeat
                    kotlinx.coroutines.delay(100)
                }
                googleTimingNegotiationJob = null
                proceed()
            }
        } else proceed()
    }
    fun onGoogleCastSessionEnded(session: com.google.android.gms.cast.framework.CastSession) {
        if (googleCastSession !== session) return
        googleTimingNegotiationJob?.cancel(); googleTimingNegotiationJob = null
        googleTimingNegotiation.reset()
        clearGoogleTimingLoad()
        castVideoOnlyOffer = false
        googleVideoOnlyConsent = false
        googleCastRemoteClient?.unregisterCallback(googleRemoteCallback)
        googleCastSession = null
        googleCastRemoteClient = null
        if (localChosen) return
        castPreparationJob?.cancel(); castPreparationJob = null
        releaseCastRelay()
        castBusy = false
        castStatus = "Google Cast disconnected."
    }
    fun onGoogleCastStartFailed(reason: String) {
        castStatus = reason.take(220)
        message = castStatus
    }
    fun startFullSceneCast() {
        if (!castBusy && !castingActive) bakedRecoveryUsed = false
        prepareFullSceneCast(false)
    }
    fun retryFullSceneCast() {
        if (!castBusy) bakedRecoveryUsed = false
        prepareFullSceneCast(castingActive)
    }
    private fun prepareFullSceneCast(replace: Boolean, qualityReplacement: Boolean = false) {
        controls.dispatch(5, flags=(if(castingActive)1 else 0) or (if(replace)2 else 0) or (if(castBusy)4 else 0),
            fallback={ PlaybackControlEffectPolicy.castPrepare(castingActive,replace,castBusy) }) {
            applyFullSceneCast(replace,qualityReplacement)
        }
    }

    private fun applyFullSceneCast(replace:Boolean, qualityReplacement:Boolean) {
        if (castResources.hasRetiredMedia) {
            castStatus = "Wait for the current TV transition or stop and reconnect."
            message = castStatus
            return
        }
        if (localChosen && !localReady) { message = "Choose the TV again to reconnect."; return }
        if (!localChosen && googleCastRemoteClient == null) { message = "Choose a Cast device first."; return }
        if (tiles.isEmpty()) {
            castStatus = "Open an authorized archive session before casting."
            message = castStatus
            return
        }
        val castTiles = tiles.toList()
        if (castTiles.map { it.contentId }.distinct().size != 1) {
            castStatus = "Casting needs feeds from one archive session so they can be composed on one shared timeline."
            message = castStatus
            return
        }
        if (compactTrialPreparing) {
            castStatus = "Wait for the local atlas trial to finish, then retry Cast."
            message = castStatus
            return
        }
        // Compact geometry is a clear-local A/B only. Both Cast routes
        // keep their already verified baseline geometry and receiver contract.
        if (singleDecoderScenePlayer?.archiveSceneSession?.compactTrialActive == true) {
            castStatus = "Restoring the standard atlas before Cast. Retry Cast once local playback is ready."
            message = castStatus
            if (!archiveCompositionStarting)
                startArchiveSingleDecoderComposition(castTiles.first().contentId, suppressCompactTrial = true)
            return
        }
        val selectedQualities = castTiles.map(::qualityFor)
        val requestedHeights = castTiles.map { it.feed.sourceStream.profileLabel }
            .zip(selectedQualities.map { it.targetHeight }).toMap()
        val castQuality = PerFeedQualityPolicy.commonDecoderQuality(selectedQualities)
        val verifiedClear = !(qualityReplacement && castRelay != null) && singleDecoderSceneActive &&
            singleDecoderScenePlayer?.archiveSceneSession?.sourceLabels?.toSet() ==
                castTiles.map { it.feed.sourceStream.profileLabel }.toSet()
        val overlayRoute = app.grandvisor.cast.CastOverlayDeliveryPolicy.choose(
            verifiedClear, localChosen, usesLayoutCastReceiver)
        val overlaysRequested = towerOpen || mapMode != MapMode.OFF
        android.util.Log.i("PitwallCast", "CAST_OVERLAY_ROUTE=${overlayRoute.name} " +
            "baked=${overlayRoute.baked} fullOverlays=${overlayRoute.fullOverlays} " +
            "map=$mapMode tower=$towerOpen")
        // The CAF browser receiver renders VIDEO layout, not native timing overlays.
        // Preserve the legacy video-only choice, but never silently omit map/tower.
        if (app.grandvisor.cast.CastOverlayDeliveryPolicy.requiresVideoOnlyConsent(
                overlayRoute, overlaysRequested) && !googleVideoOnlyConsent && !googleTimingCandidate()) {
            castVideoOnlyOffer = true
            castStatus = "Google Cast cannot show the map/tower on this stream. " +
                "Use Pitwall Cast on Android TV for native overlays, or explicitly choose video-only Cast."
            message = castStatus
            castPickerOpen = true
            return
        }
        castVideoOnlyOffer = false
        if (!verifiedClear && localChosen && overlaysRequested && !localTimingSupported) {
            castStatus = "The Pitwall Cast receiver does not support timing overlays. Update its TV app."
            message = castStatus
            return
        }
        if (verifiedClear && !googleTimingCandidate()) {
            // The composed VIDEO track has passed the clear-CMAF gate. Source-player
            // DRM keys or a licence URL do not retroactively encrypt these samples.
            // PixelCopy separately refuses a FLAG_SECURE window.
            android.util.Log.i("PitwallCast", "CAST_SOURCE_ROUTE=VERIFIED_CLEAR_COMPOSED baked=true")
            prepareBakedCast(castTiles)
            return
        }
        if (castTiles.any { it.feed.isDescriptorOnly }) {
            if(needsDeferredModeRestore()&&!castingActive&&!castPlaybackHandedOff) {
                castStatus="Preparing the ordinary feeds for Cast while retaining the current scene."
                message=castStatus
                val generation=castPreparationGeneration
                val connection=localConnection
                val google=googleCastRemoteClient
                val chosenLocal=localChosen
                restoreDeferredOrdinaryRoute("Cast",routeCurrent={
                    generation==castPreparationGeneration&&localChosen==chosenLocal&&
                        (if(chosenLocal)localReady&&localConnection===connection else googleCastRemoteClient===google)
                }){prepareFullSceneCast(replace,qualityReplacement)}
            }else{
                castStatus = "Wait for the selected feeds to finish preparing before casting."
                message = castStatus
            }
            return
        }
        val liveSources = castTiles.any {
            it.contentId in knownLiveContentIds || it.feed.player.isCurrentMediaItemLive
        }
        val sourcePlan = ArchiveCompositionSourcePolicy.select(castTiles.map { it.feed.sourceStream })
        val nativeRequired = liveSources || castTiles.any {
            it.feed.hasLoadedDrmKeys || it.feed.player.videoFormat?.drmInitData != null ||
                it.feed.player.videoFormat == null && it.feed.sourceStream.licenseUrl != null
        }
        // Never infer encrypted VIDEO from a licence URL alone. For a replay,
        // independently inspect the authorized HLS rendition first, if one exists.
        if (localChosen && (liveSources || nativeRequired && !sourcePlan.mayContainClearArchive)) {
            if (!localWidevineSupported) { message = "Update GrandVisor TV on the receiver for protected/live playback."; return }
            if (castTiles.size == 1) prepareDirectCast(castTiles.single()) else prepareNativeComposedCast(castTiles)
            return
        }
        if (castTiles.any { it.contentId in knownLiveContentIds || it.feed.player.isCurrentMediaItemLive }) {
            castStatus = "Direct casting currently supports clear archive replays. Protected/live feeds need legitimate receiver-side Widevine support."
            message = castStatus
            return
        }
        val clockTile = castTiles.firstOrNull { it.id == bigTileId }
            ?: castTiles.firstOrNull { it.audible }
            ?: castTiles.first()
        val requestedProgramme = castTiles.firstOrNull { it.audible }?.feed?.sourceStream?.profileLabel
        val selection = castTiles.map { it.id to it.feed.sourceStream.profileLabel }
        val sourceOwners=castTiles.map{it.id to it.feed}
        val usingLocalReceiver = localChosen
        val originalConnection = localConnection
        val originalGoogleReceiver = googleCastRemoteClient
        castBusy = true; castStatus = "Preparing ${castTiles.size} feed${if (castTiles.size == 1) "" else "s"} for the TV…"
        message = castStatus
        val generation = castCoordinator.beginPreparation()
        castRetryAfter = android.os.SystemClock.elapsedRealtime() + 5_000L
        fun ownsPreparation():Boolean=
            generation==castPreparationGeneration&&tiles.map{it.id to it.feed}==sourceOwners&&
                castTiles.associate{it.feed.sourceStream.profileLabel to qualityFor(it).targetHeight}==requestedHeights&&
                castTiles.firstOrNull{it.audible}?.feed?.sourceStream?.profileLabel==requestedProgramme&&
                (if(usingLocalReceiver)localChosen&&localReady&&originalConnection!=null&&localConnection===originalConnection
                 else !localChosen&&originalGoogleReceiver!=null&&googleCastRemoteClient===originalGoogleReceiver)
        castPreparationJob = scope.launch {
            var relay: app.grandvisor.cast.SceneCastRelay? = null
            var ownedSession: app.grandvisor.tiled.HevcArchiveVodSession? = null
            try {
                val expectedLabels = selection.map { it.second }.toSet()
                val activeComposition = (singleDecoderScenePlayer?.archiveSessionForCast() ?: castRelay?.session)
                    ?.takeIf { it.sourceLabels.toSet() == expectedLabels && it.sourceLabels.size == expectedLabels.size &&
                        QualityDisclosurePolicy.canReuseCastComposition(requestedHeights,
                            it.actualSourceDimensions, it.offeredSourceDimensions, qualityReplacement) }
                val session = activeComposition ?: run {
                    val capture = F1ArchiveFeedCapture(userAgent, api.ascendon.orEmpty(), api.entitlement.orEmpty(),
                            finiteMetadataReuse = finiteArchiveMetadataReuse)
                    try {
                        capture.prepareVod(
                            sourcePlan.feeds,
                            castFramePositionMs.coerceAtLeast(0),
                            clockTile.feed.sourceStream.profileLabel,
                            preferredHeight = castQuality?.targetHeight?.takeIf { it > 0 } ?: 720,
                            commentary = settings.commentary,
                            minimumHeight = 0,
                            preferredHeights = requestedHeights,
                            autoBandwidthBps = compositionBandwidthBudget(selectedQualities),
                            primaryProgramme = requestedProgramme ?: clockTile.feed.sourceStream.profileLabel,
                            startupContext = context,
                        ).also {
                            ownedSession = it
                            it.configureNativeBudget(context)
                            if(settings.nativeRustStitching) it.configureNativeClear(context)
                        }
                    } finally {
                        if (generation == castPreparationGeneration)
                            recordQualityOffers(castTiles, capture.offeredSourceDimensions)
                        capture.reset()
                    }
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if(!ownsPreparation())throw kotlinx.coroutines.CancellationException("Stale cast source owner")
                // The receiver consumes the same validated CMAF bytes. Reuse
                // the active owner rather than create a competing native arena.
                session.configureNativeBudget(context)
                if (settings.nativeRustStitching) {
                    val previous = singleDecoderScenePlayer?.archiveSceneSession
                    if (previous !== session) previous?.disableNativeClear("CAST_OWNER_TRANSFER", true)
                    session.configureNativeClear(context)
                } else session.disableNativeClear("USER_DISABLED", false)
                android.util.Log.i("PitwallCast", "CAST_SOURCE_QUALITY actual=${session.sourceDisplayWidth}x${session.sourceDisplayHeight} feeds=${session.sourceLabels.size} atlas=${session.width}x${session.height} decoderMode=$decoderMode layoutReceiver=$usesLayoutCastReceiver")
                val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
                val network = manager.allNetworks.firstOrNull { network -> manager.getNetworkCapabilities(network)?.let {
                    it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
                } == true } ?: throw IOException("Connect the phone and receiver to the same Wi-Fi or Ethernet network.")
                val address = (if (localChosen) localConnection?.socket?.localAddress?.takeIf { it is java.net.Inet4Address }?.hostAddress else null)
                    ?: manager.getLinkProperties(network)?.linkAddresses?.map { it.address }
                    ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }?.hostAddress
                    ?: throw IOException("No local IPv4 receiver address is available.")
                val factory = PlanRMediaTransport.factory(userAgent,mapOf("ascendontoken" to api.ascendon.orEmpty(), "entitlementtoken" to api.entitlement.orEmpty()))
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val programme = requestedProgramme ?: session.clockLabel
                    session.awaitProgramme(programme)
                    relay = app.grandvisor.cast.SceneCastRelay(session, app.grandvisor.tiled.CmafHttpReader(MediaOriginRecovery.Factory(factory)), address,
                        peer = if (usingLocalReceiver) originalConnection?.socket?.inetAddress else null,
                        tls = if (usingLocalReceiver) requireNotNull(originalConnection?.secureSession) else null,
                        programmeLabel = programme)
                    relay!!.validateAudio()
                }
                val layout = if (usingLocalReceiver || usesLayoutCastReceiver) awaitCastLayout { castVideoScene(session) } else null
                if (!usingLocalReceiver && usesLayoutCastReceiver && session.sourceDisplayHeight < 720)
                    throw IOException("This Google layout receiver requires a source of at least 720p. Choose a compatible quality or use GrandVisor Cast.")
                val stillConnected = if (usingLocalReceiver) {
                    localChosen && localReady && originalConnection != null && localConnection === originalConnection
                } else {
                    !localChosen && originalGoogleReceiver != null && googleCastRemoteClient === originalGoogleReceiver
                }
                if (!stillConnected) throw kotlinx.coroutines.CancellationException("Cast session ended during setup")
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (generation != castPreparationGeneration) throw kotlinx.coroutines.CancellationException("Stale cast preparation")
                if (castTiles.firstOrNull { it.audible }?.feed?.sourceStream?.profileLabel != requestedProgramme) {
                    throw kotlinx.coroutines.CancellationException("Cast programme changed during setup")
                }
                if(!ownsPreparation())throw kotlinx.coroutines.CancellationException("Cast source owner changed")
                if (castTiles.associate { it.feed.sourceStream.profileLabel to qualityFor(it).targetHeight } != requestedHeights)
                    throw kotlinx.coroutines.CancellationException("Cast source quality changed during preparation")
                castResources.ensureReplacementCapacity()
                if (localChosen) loadLocalCastMedia(requireNotNull(relay), requireNotNull(layout))
                castResources.retireBaked()
                castResources.retireArchive(relay)
                castResources.retireNative()
                castRelay = relay
                directCast = null
                castStatus = if (localChosen || usesLayoutCastReceiver) "Sending the phone video layout to the TV…"
                    else "Casting ${session.sourceDisplayHeight}p sources. This build uses the standard receiver, which shows the encoded grid; the phone layout needs the registered Pitwall receiver."
                message = castStatus
                castTiles.forEach { it.feed.setAudible(false) }
                if (localChosen) {
                    castStatus = "Waiting for the TV's first rendered frame…"; message = castStatus
                    startCastSceneUpdates(requireNotNull(relay))
                } else loadGoogleCastMedia(requireNotNull(relay), layout)
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                if (relay != null && castRelay === relay) releaseCastRelay()
                castResources.closeArchiveSession(relay)
                if(ownsPreparation()){
                    castStatus = "The selected feeds could not be composed for the TV in time."; message = castStatus
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                castResources.closeArchiveSession(relay)
                if (cancelled.message != "Cast session ended during setup") throw cancelled
            } catch (error: Exception) {
                if (error is app.grandvisor.tiled.ProtectedArchiveBackendRequired && ownsPreparation() && localChosen && localWidevineSupported) {
                    castResources.closeArchiveSession(relay); castBusy = false
                    if (castTiles.size == 1) prepareDirectCast(castTiles.single()) else prepareNativeComposedCast(castTiles)
                    return@launch
                }
                if (relay != null && castRelay === relay) releaseCastRelay()
                castResources.closeArchiveSession(relay)
                android.util.Log.w("PitwallCast", DiagnosticRedaction.redact(error.stackTraceToString()))
                if(ownsPreparation()){
                    castStatus = DiagnosticRedaction.redact(error.message ?: "Unable to prepare the selected feeds for casting").take(240)
                    message = castStatus
                }
            } finally {
                ownedSession?.close()
                if (generation == castPreparationGeneration) {
                    castBusy = false; castPreparationJob = null
                    if (!castingActive && !castPlaybackHandedOff && settings.nativeRustStitching &&
                        (relay == null || castRelay !== relay))
                        singleDecoderScenePlayer?.archiveSceneSession?.configureNativeClear(context)
                }
                if (relay != null && castRelay !== relay) castResources.closeArchiveSession(relay)
            }
        }
    }

    /** Clear archive only. The TV receives one AVC picture with all on-screen overlays already in it. */
    private fun prepareBakedCast(castTiles: List<Tile>, recovering: Boolean = false) {
        if (castPlaybackHandedOff) {
            returnCastPlayback()
            message = "Wait for the phone picture to resume, then retry continuous Cast."
            return
        }
        val host = singleDecoderScenePlayer ?: return
        val archive = host.archiveSceneSession ?: return
        if (compactTrialPreparing || archive.compactTrialActive) {
            message = "Restore the standard local atlas before starting Cast."
            return
        }
        val secureWindow = controllerSecurity.secure()
        if (secureWindow || protectedRollingSceneActive || canvasSize.first <= 0f || canvasSize.second <= 0f) {
            message = "A clear, authorized video scene is required to start baked Cast."
            return
        }
        if (replayClipRunning || replayClipRequested) {
            message = "Stop replay recording before starting a continuous Cast stream."
            return
        }
        // Recovery has already validated the same archive, source selection and
        // retired the previous graphics graph. Its private surface may need to
        // bind before Media3 can render the first frame again.
        if ((!recovering && (host.activeVideoDecoderCount != 1 || !host.hasRenderedFirstFrame)) ||
            (recovering && host.activeVideoDecoderCount !in 0..1)) {
            message = "Wait for the single hardware decoder's first picture before casting."
            return
        }
        val audible = castTiles.firstOrNull { it.audible }?.feed?.sourceStream?.profileLabel
            ?: castTiles.first().feed.sourceStream.profileLabel
        val audioUri = archive.audioUris[audible] ?: archive.audioUri.takeIf { audible == archive.clockLabel }
        if (audioUri == null) {
            message = "No clear F1 commentary rendition is available for this replay. Continuous Cast needs real audio."
            return
        }
        val originalLocal = localChosen
        val originalConnection = localConnection
        val originalGoogleReceiver = googleCastRemoteClient
        val selected = castTiles.map { it.id to it.feed.sourceStream.profileLabel }
        val generation = castCoordinator.beginPreparation()
        castResources.ensureReplacementCapacity()
        castResources.retireBaked()
        castBusy = true
        chromeVisible = false
        layoutSheetOpen = false
        tvCastingMenuOpen = false
        castStatus = "Preparing the live phone picture and commentary for the TV…"
        message = castStatus
        castPreparationJob?.cancel()
        castPreparationJob = scope.launch {
            var session: app.grandvisor.cast.BakedCastLiveSession? = null
            try {
                // Both baked transports depend on the sender CPU and network.
                if (!localChosen) app.grandvisor.cast.local.CastConnectionService.start(context)
                val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
                val network = manager.allNetworks.firstOrNull { network -> manager.getNetworkCapabilities(network)?.let {
                    it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                        it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
                } == true } ?: throw IOException("Connect the phone and TV to the same local network.")
                val address = (if (localChosen) originalConnection?.socket?.localAddress
                    ?.takeIf { it is java.net.Inet4Address }?.hostAddress else null)
                    ?: manager.getLinkProperties(network)?.linkAddresses?.map { it.address }
                        ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }?.hostAddress
                    ?: throw IOException("The phone has no Wi-Fi IPv4 address for Cast.")
                val peer = if (localChosen) originalConnection?.socket?.inetAddress else null
                val factory = PlanRMediaTransport.factory(userAgent,mapOf("ascendontoken" to api.ascendon.orEmpty(), "entitlementtoken" to api.entitlement.orEmpty()))
                val next = app.grandvisor.cast.BakedCastLiveSession(address, peer,
                    app.grandvisor.tiled.CmafHttpReader(MediaOriginRecovery.Factory(factory)), audioUri, audible, castTiles.size, scope,
                    tls = if (localChosen) requireNotNull(originalConnection?.secureSession) else null,
                    nativeAudioRequested = settings.nativeRustStitching, nativeContext = context) { reason ->
                    scope.launch {
                        if (bakedCastSession === session && generation == castPreparationGeneration) {
                            castStatus = reason.take(220); message = castStatus
                            releaseCastRelay()
                        }
                    }
                }
                session = next
                host.player.volume = 0f // AAC is supplied independently to the receiver.
                radioPlayer?.pause()
                bakedCastSession = next
                bakedRecoveryPending = false
                // The visible viewer removes its decoder output before the
                // private presentation binds the same player. Surface clears
                // are identity guarded by the renderer, not a second decoder.
                val producer = app.grandvisor.cast.local.BakedCastPresentationOwner(
                    context.applicationContext, this@AppState, next, canvasSize.first.toInt(),
                    canvasSize.second.toInt(), context.resources.displayMetrics.densityDpi, scope)
                castResources.installBakedProducer(next, producer)
                producer.start()
                android.util.Log.i("PitwallCast", "CAST_SENDER_MODE mode=BAKED_PRODUCER visibleVideoRequested=false audibleAudioRequested=false sourceDecoderRequired=true")
                kotlinx.coroutines.withTimeout(25_000) { next.awaitPlayable() }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                check(generation == castPreparationGeneration && bakedCastSession === next &&
                    host.archiveSceneSession === archive) { "Cast source changed" }
                check(tiles.map { it.id to it.feed.sourceStream.profileLabel } == selected &&
                    (tiles.firstOrNull { it.audible } ?: tiles.firstOrNull())?.feed?.sourceStream?.profileLabel == audible) {
                    "Feeds or commentary changed before Cast was ready"
                }
                check(localChosen == originalLocal && (if (originalLocal) localReady && localConnection === originalConnection
                    else originalGoogleReceiver != null && googleCastRemoteClient === originalGoogleReceiver)) { "TV disconnected during preparation" }
                android.util.Log.i("PitwallCast", "BAKED_CAST_READY feeds=${castTiles.size} " +
                    "picture=${next.width}x${next.height} sourceDecoder=${host.activeVideoDecoderName} " +
                    "audio=AAC liveHls=true senderMode=BAKED_PRODUCER visibleVideoRequested=false")
                if (originalLocal) loadLocalBakedCast(next)
                castResources.retireArchive()
                castResources.retireNative()
                directCast = null
                if (!originalLocal) loadGoogleBakedCast(next)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (session != null && bakedCastSession === session) bakedCastSession = null
                castResources.closeBakedSession(session)
                if (cancelled !is kotlinx.coroutines.TimeoutCancellationException) throw cancelled
                if (generation == castPreparationGeneration) {
                    releaseCastRelay()
                    castStatus = "Continuous Cast timed out waiting for the first audio/video segment."
                    message = castStatus
                }
            } catch (error: Exception) {
                if (session != null && bakedCastSession === session) bakedCastSession = null
                castResources.closeBakedSession(session)
                android.util.Log.w("PitwallCast", "BAKED_CAST_START_FAILED ${error.javaClass.simpleName}: " +
                    DiagnosticRedaction.redact(error.message.orEmpty()).take(150))
                if (generation == castPreparationGeneration) {
                    releaseCastRelay()
                    castStatus = "Continuous Cast could not start: " +
                        DiagnosticRedaction.redact(error.message ?: error.javaClass.simpleName).take(180)
                    message = castStatus
                }
            } finally {
                if (generation == castPreparationGeneration) { castBusy = false; castPreparationJob = null }
            }
        }
    }

    private fun bakedCastScene(session: app.grandvisor.cast.BakedCastLiveSession): JSONObject =
        app.grandvisor.cast.CastSceneProtocol.encode(app.grandvisor.scene.VideoScene(
            session.width.toFloat(), session.height.toFloat(), session.width, session.height, 1,
            listOf(app.grandvisor.scene.VideoWindow(0, 0, 0f, 0f,
                session.width.toFloat(), session.height.toFloat(), 0f)),
            1, session.width, session.height, session.width, session.height))

    private fun loadLocalBakedCast(session: app.grandvisor.cast.BakedCastLiveSession) {
        val link = localConnection ?: throw IOException("GrandVisor receiver disconnected")
        val nextLoadId = java.util.UUID.randomUUID().toString()
        val body = JSONObject()
            .put("container", "application/x-mpegURL").put("url", session.url)
            .put("time", 0).put("speed", playbackSpeed).put("volume", if (mutedAll) 0 else 1)
            .put("metadata", JSONObject().put("type", 0).put("title", "GrandVisor TV baked live scene")
                .put("custom", JSONObject().put("pitwallScene", bakedCastScene(session))
                    .put("pitwallBaked", true).put("playbackId", nextLoadId)))
        if (!link.sendPlaybackLoad(body, playing = true)) throw IOException("TV rejected playback load")
        localLoadId = nextLoadId
        android.util.Log.i("PitwallCast", "CAST_RELAY_LOAD id=$localLoadId relay=${session.diagnosticRelayId} route=PITWALL_BAKED")
        castSceneConfirmed = false
        castStatus = "Streaming one baked video and commentary track to Pitwall Cast…"
        message = castStatus
    }

    private fun loadGoogleBakedCast(session: app.grandvisor.cast.BakedCastLiveSession) {
        val client = googleCastRemoteClient ?: throw IOException("Google Cast receiver disconnected")
        if (googleCastLoadedUrl == session.url && (googleLoading || currentGoogleMediaMatches(client))) {
            googleRemoteCallback.onStatusUpdated()
            return
        }
        val metadata = com.google.android.gms.cast.MediaMetadata(com.google.android.gms.cast.MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE, "GrandVisor TV live scene")
            putString(com.google.android.gms.cast.MediaMetadata.KEY_SUBTITLE, "${session.feeds} feeds, map, tower and commentary")
        }
        clearGoogleTimingLoad()
        googleLoadId = java.util.UUID.randomUUID().toString()
        googleRenderingAckId = null; googleSettingsAppliedId = null
        googlePendingControls.begin(googleLoadId)
        val media = com.google.android.gms.cast.MediaInfo.Builder(session.url)
            .setContentType("application/x-mpegURL")
            .setStreamType(com.google.android.gms.cast.MediaInfo.STREAM_TYPE_LIVE)
            .setMetadata(metadata).setCustomData(JSONObject().put("pitwallBaked", true)
                .put("pitwallScene", bakedCastScene(session)).put("playbackId", googleLoadId)).build()
        googleCastLoadedUrl = session.url
        castSceneConfirmed = false
        googleLoading = true; googleHasPlayed = false
        val loadId = googleLoadId
        android.util.Log.i("PitwallCast", "CAST_RELAY_LOAD id=$loadId relay=${session.diagnosticRelayId} route=GOOGLE_BAKED")
        watchGoogleLoad(loadId, "BAKED")
        // Rolling live HLS has a moving window; let CAF select its live start.
        val request = com.google.android.gms.cast.MediaLoadRequestData.Builder()
            .setMediaInfo(media).setAutoplay(true).build()
        runCatching { client.load(request).setResultCallback { result ->
            if (bakedCastSession !== session || googleCastRemoteClient !== client || googleLoadId != loadId)
                return@setResultCallback
            googleLoading = false
            if (result.status.isSuccess) {
                // Only status for this load can retire the previous media.
                googleRemoteCallback.onStatusUpdated()
                castStatus = if (castSceneConfirmed) "Google Cast reports playback."
                    else "Google Cast accepted the stream; waiting for playback…"
                message = castStatus
                android.util.Log.i("PitwallCast", "BAKED_GOOGLE_CAST_LOADED picture=${session.width}x${session.height} feeds=${session.feeds}")
            } else failGoogleCastLoad("Google Cast rejected the live scene (${result.status.statusCode}).")
        } }.onFailure { failGoogleCastLoad("Google Cast live load failed: ${it.javaClass.simpleName}") }
    }
    private fun loadGoogleCastMedia(
        relay: app.grandvisor.cast.SceneCastRelay,
        layoutScene: JSONObject? = if (usesLayoutCastReceiver) castVideoScene(relay.session) else null,
    ) {
        val client = googleCastRemoteClient ?: return
        val timingDescriptor = if (googleTimingCandidate())
            googleTimingNegotiation.loadDescriptor(mapMode) else null
        // This typed relay owns the already validated clear archive session.
        // No protected, native Widevine or baked producer uses this descriptor.
        if (app.grandvisor.cast.GoogleTimingExperiment.requested && timingDescriptor == null && (towerOpen || mapMode != MapMode.OFF) && !googleVideoOnlyConsent) {
            castVideoOnlyOffer = true
            failGoogleCastLoad("The TV has no compatible timing overlay receiver. Choose Pitwall Cast or explicitly allow video-only Cast.")
            castVideoOnlyOffer = true
            castPickerOpen = true
            return
        }
        val url = relay.googleCastMediaUrl
        // The phone still serves the authorized archive relay after handoff.
        runCatching { app.grandvisor.cast.local.CastConnectionService.start(context) }
            .onFailure { android.util.Log.w("PitwallCast", "CAST_BACKGROUND_SERVICE_FAILED route=GOOGLE_ARCHIVE type=${it.javaClass.simpleName}") }
        if (googleCastLoadedUrl == url && (googleLoading || currentGoogleMediaMatches(client))) {
            googleRemoteCallback.onStatusUpdated()
            return
        }
        if (usesLayoutCastReceiver && layoutScene == null) {
            failGoogleCastLoad("The phone video layout is not ready. Keep the player open and reconnect Cast.")
            return
        }
        val metadata = com.google.android.gms.cast.MediaMetadata(
            com.google.android.gms.cast.MediaMetadata.MEDIA_TYPE_MOVIE
        ).apply {
            putString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE, "GrandVisor MultiView")
            putString(com.google.android.gms.cast.MediaMetadata.KEY_SUBTITLE, "${relay.session.sourceLabels.size} F1 feeds · one HEVC stream")
        }
        clearGoogleTimingLoad()
        googleLoadId = java.util.UUID.randomUUID().toString()
        if (timingDescriptor != null) googleTimingLoadId = googleLoadId
        googleRenderingAckId = null; googleSettingsAppliedId = null
        googlePendingControls.begin(googleLoadId)
        val media = com.google.android.gms.cast.MediaInfo.Builder(url)
            .setContentType("application/x-mpegURL")
            .setStreamType(com.google.android.gms.cast.MediaInfo.STREAM_TYPE_BUFFERED)
            .setMetadata(metadata)
            .setCustomData(JSONObject().apply {
                if (layoutScene != null) put("pitwallScene", layoutScene)
                if (timingDescriptor != null) put("pitwallTiming", timingDescriptor)
                put("playbackId", googleLoadId)
            })
            .build()
        googleCastLoadedUrl = url
        castSceneConfirmed = false
        googleLoading = true; googleHasPlayed = false
        val loadId = googleLoadId
        android.util.Log.i("PitwallCast", "CAST_RELAY_LOAD id=$loadId relay=${relay.diagnosticRelayId} route=GOOGLE_ARCHIVE")
        watchGoogleLoad(loadId, if (usesLayoutCastReceiver) "CUSTOM_LAYOUT" else "STANDARD_GRID")
        val startPosition = castFramePositionMs.coerceAtLeast(0L)
        remoteCastClock.update(startPosition, playing, playbackSpeed, relay.session.durationUs / 1000)
        runCatching {
            client.load(media, playing, startPosition).setResultCallback { result ->
                if (castRelay !== relay || googleCastRemoteClient !== client || googleLoadId != loadId)
                    return@setResultCallback
                googleLoading = false
                if (result.status.isSuccess) {
                    googleRemoteCallback.onStatusUpdated()
                    startCastSceneUpdates(relay)
                    castStatus = if (usesLayoutCastReceiver) {
                        if (castSceneConfirmed) "TV receiver is rendering the phone video layout."
                        else "TV accepted the stream; waiting for layout rendering confirmation…"
                    } else "Google Cast accepted ${relay.session.sourceLabels.size} feeds with ${relay.session.sourceDisplayHeight}p sources. The standard receiver shows the encoded grid."
                    message = castStatus
                } else {
                    failGoogleCastLoad("Google Cast could not load the composed stream (status ${result.status.statusCode}).")
                }
            }
        }.onFailure { error ->
            failGoogleCastLoad("Google Cast load failed: ${DiagnosticRedaction.redact(error.message ?: error.javaClass.simpleName).take(160)}")
        }
    }
    private fun watchLocalLoad(loadId: String) {
        localLoadWatchdog?.cancel()
        val connection = localConnection ?: return
        android.util.Log.i("PitwallCast", "LOCAL_LOAD_START id=$loadId")
        localLoadWatchdog = scope.launch {
            kotlinx.coroutines.delay(60_000L)
            if (app.grandvisor.cast.CastRecoveryPolicy.localLoadTimedOut(loadId, localLoadId,
                    localConnection === connection, localChosen, castingActive, castSceneConfirmed)) {
                localLoadWatchdog = null
                android.util.Log.w("PitwallCast", "LOCAL_LOAD_TIMEOUT id=$loadId")
                connection.send(app.grandvisor.cast.local.FcastProtocol.STOP)
                releaseCastRelay()
                castStatus = "The TV did not confirm its first frame. Playback returned to this device."
                message = castStatus
            }
        }
    }
    private fun watchGoogleLoad(loadId: String, route: String) {
        googleOwnershipWatchdog?.cancel(); googleOwnershipWatchdog = null
        googleLoadWatchdog?.cancel()
        android.util.Log.i("PitwallCast", "GOOGLE_LOAD_START id=$loadId route=$route")
        googleLoadWatchdog = scope.launch {
            kotlinx.coroutines.delay(45_000)
            if (googleLoadId == loadId && !googleHasPlayed && !localChosen) {
                googleLoadWatchdog = null
                android.util.Log.w("PitwallCast", "GOOGLE_LOAD_TIMEOUT id=$loadId route=$route loading=$googleLoading layout=$castSceneConfirmed")
                failGoogleCastLoad("The TV did not confirm playback. Playback returned to this device.")
            }
        }
    }
    private fun failGoogleCastLoad(reason: String) {
        // A different sender may have taken ownership during our load timeout.
        runCatching { googleCastRemoteClient?.let { if (currentGoogleMediaMatches(it)) it.stop() } }
        releaseCastRelay()
        castBusy = false
        castStatus = reason
        message = reason
    }
    private fun releaseCastRelay(resumeLocal: Boolean = true, preserveQualityRestart: Boolean = false,
                                 preserveBakedRecovery: Boolean = false,retainConnectionService:Boolean=false,
                                 preserveDirectHandoff: Boolean = false) {
        pendingNativeCastControl?.cancel();pendingNativeCastControl=null
        if (!preserveDirectHandoff) reconnectingDirect = null
        if (!preserveBakedRecovery) {
            bakedRecoveryJob?.cancel(); bakedRecoveryJob = null
            bakedRecoveryPending = false
        }
        if (!preserveQualityRestart) cancelCastQualityRestart()
        castTimingClockProbe.invalidate()
        googleTimingClockProbe.invalidate()
        castCoordinator.beginPreparation()
        castCoordinator.endLoad()
        localLoadWatchdog?.cancel(); localLoadWatchdog = null
        googleOwnershipWatchdog?.cancel(); googleOwnershipWatchdog = null
        remoteCaptionTracks = emptyList()
        remoteDirectQualityOffers = emptyList(); remoteDirectActual = null; remoteDirectRequested = null
        googleLoadWatchdog?.cancel(); googleLoadWatchdog = null
        googleLoading = false; googleHasPlayed = false
        castBusy = false
        bakedCastSession?.receiverRendering = false
        val pressureOwner = pressurePausedFeed
        if (!preserveBakedRecovery) pressurePausedFeed = null
        castResources.releaseMedia()
        if (resumeLocal && playing && pressureOwner != null && singleDecoderScenePlayer === pressureOwner)
            pressureOwner.player.playWhenReady = true
        castRemoteBuffering = false
        castSceneConfirmed = false
        googleCastLoadedUrl = null
        clearGoogleTimingLoad()
        googleLoadId = ""
        googleRenderingAckId = null; googleSettingsAppliedId = null
        googlePendingControls.begin(googleLoadId)
        if (localConnection == null && !preserveBakedRecovery && !retainConnectionService) app.grandvisor.cast.local.CastConnectionService.stop(context)
        if (resumeLocal) {
            returnCastPlayback()
            if (settings.nativeRustStitching && !castingActive && !castPlaybackHandedOff)
                singleDecoderScenePlayer?.archiveSceneSession?.configureNativeClear(context)
            if (singleDecoderSceneActive) singleDecoderScenePlayer?.setAudible(!mutedAll)
            else tiles.forEach { it.feed.setAudible(it.audible && !mutedAll) }
        } else if (!preserveDirectHandoff) castPlaybackHandedOff = false
        if (!preserveDirectHandoff) {
            remoteWallClockBaseMs = null
            castSourceWallClockBaseMs = null
        }
    }
    /** Only a confirmed baked route gets one bounded congestion restart. No
     * retry for authentication, protection, format or initial-start failures. */
    private fun recoverBakedPressure(old: app.grandvisor.cast.BakedCastLiveSession) {
        val host = singleDecoderScenePlayer
        val archive = host?.archiveSceneSession
        if (bakedCastSession !== old || bakedRecoveryUsed || !old.receiverRendering ||
            castBusy || !playing || host == null || archive == null) {
            old.captureFailed("Cast publication did not drain after bounded producer pause")
            return
        }
        bakedRecoveryUsed = true
        val selection = tiles.toList()
        val labels = selection.map { it.id to it.feed.sourceStream.profileLabel }
        val local = localChosen
        val connection = localConnection
        val receiver = googleCastRemoteClient
        val graphics = app.grandvisor.scene.SceneGraphicsOwners.process
        val checkpoint = graphics.castRetirementCheckpoint(old.graphicsGroup)
        bakedRecoveryPending = true
        // Keep the authorized source player and foreground service. Do not
        // create a new encoder while the old graph is still retiring.
        releaseCastRelay(resumeLocal = false, preserveBakedRecovery = true)
        val generation = castPreparationGeneration
        castBusy = true
        castStatus = "Recovering the TV stream after congestion…"; message = castStatus
        bakedRecoveryJob = scope.launch {
            val retired = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                if (!old.awaitRetired()) return@withTimeoutOrNull false
                while (!graphics.castRetiredSince(checkpoint)) kotlinx.coroutines.delay(50L)
                true
            } == true
            if (generation != castPreparationGeneration) return@launch
            bakedRecoveryJob = null
            castBusy = false
            val same = retired && playing && singleDecoderScenePlayer === host &&
                host.archiveSceneSession === archive && tiles.map { it.id to it.feed.sourceStream.profileLabel } == labels &&
                localChosen == local && if (local) localReady && localConnection === connection
                else receiver != null && googleCastRemoteClient === receiver
            if (same) {
                pressurePausedFeed = null
                host.player.playWhenReady = true
                prepareBakedCast(selection, recovering = true)
                if (castBusy) return@launch
            }
            releaseCastRelay()
            castStatus = "TV stream could not recover safely. Reconnect to Cast."; message = castStatus
        }
    }
    internal fun forgetLocalCastPeers() {
        stopFullSceneCast()
        app.grandvisor.cast.local.PitwallRememberedPeers.forgetAll(context)
        castStatus = "Paired TVs forgotten. Confirm the code on the next connection."
        message = castStatus
    }

    fun stopFullSceneCast() {
        stopExternalDisplay()
        clearExternalDisplayRequest()
        stopCasting(true)
    }
    private fun stopCasting(resumeLocal: Boolean) {
        cancelDeferredRouteRestore(onlyCast=true)
        playbackWork.cancelCastRestart()
        castVideoOnlyOffer = false
        googleVideoOnlyConsent = false
        castCoordinator.beginConnection()
        castPairingDecision?.complete(false); castPairingDecision = null; castPairingCode = null
        castAwaitingTvApprovalCode = null
        castPreparationJob?.cancel(); castPreparationJob = null
        if (localChosen) localConnection?.send(app.grandvisor.cast.local.FcastProtocol.STOP)
        else runCatching { ownedGoogleRemoteClient()?.stop() }
        castResources.closeConnection()
        localReady = false; localTimingSupported = false; localOvertakesSupported = false; localWidevineSupported = false
        localDirectSupported = false; localDirectQualitySupported = false
        localCaptionsSupported = false; localCaptionOwnerControl = false
        remoteCaptionTracks = emptyList()
        localMapPredictionSteps = app.grandvisor.cast.CastTimingProtocol.V1_SEND_PREDICTION_STEPS
        localChosen = false; googleCastSelected = false
        app.grandvisor.cast.local.CastConnectionService.stop(context)
        releaseCastRelay(resumeLocal); castBusy = false
        castStatus = "Casting stopped."
    }
    private fun prepareDirectCast(tile: Tile) {
        if (castResources.hasRetiredMedia) { message = "Wait for the current TV transition or reconnect."; return }
        if (!localDirectSupported) { message = "Update GrandVisor TV on the receiver for single-channel handoff."; return }
        val channel = tile.channel.channelId ?: run { message = "Choose an explicit F1 channel before direct TV playback."; return }
        val state = app.grandvisor.cast.DirectCastRoute(tile.id, tile.contentId, channel, tile.feed.sourceStream.profileLabel)
        val scene = directCastScene(state) ?: run { message = "Keep the phone player open until its layout is ready."; return }
        val target = castFramePositionMs
        val link = localConnection ?: run { message = "TV disconnected during preparation."; return }
        castResources.ensureReplacementCapacity()
        val nextLoadId = java.util.UUID.randomUUID().toString()
        val custom = JSONObject().put("pitwallDirect", true).put("pitwallScene", scene).put("playbackId", nextLoadId)
            .put("pitwallLicense", app.grandvisor.cast.local.ReceiverLicenseRequest(tile.contentId, listOf(channel), channel).encode())
            .apply { if (localDirectQualitySupported) put("pitwallQualityHeight", qualityFor(tile).targetHeight) }
        val body = JSONObject().put("container", "application/dash+xml")
            .put("time", target / 1000.0).put("speed", playbackSpeed).put("volume", if (mutedAll) 0 else 1)
            .put("metadata", JSONObject().put("type", 0).put("title", "GrandVisor TV").put("custom", custom))
        if (!link.sendPlaybackLoad(body, playing)) { message = "TV rejected playback load."; return }
        castResources.retireBaked()
        castResources.retireNative()
        castResources.retireArchive()
        directCast = state; localLoadId = nextLoadId; castSceneConfirmed = false
        remoteCastClock.update(target, playing && reconnectingDirect == null, playbackSpeed, durationMs)
        castStatus = "The TV is opening its own authorized HD channel. Waiting for its first frame…"; message = castStatus
        castSceneJob?.cancel()
        castSceneJob = scope.launch {
            val timing = app.grandvisor.cast.CastTimingPublisher(context, this@AppState)
            var previous = ""
            try { while (directCast === state) {
                if (tiles.size != 1 || tiles.singleOrNull()?.feed?.sourceStream?.profileLabel != state.label) {
                    if (!castBusy && android.os.SystemClock.elapsedRealtime() >= castRetryAfter) prepareFullSceneCast(true)
                } else if (castSceneConfirmed) {
                    directCastScene(state)?.let { model ->
                        val text = model.toString()
                        if (text != previous) { sendLocalCastScene(model); previous = text }
                    }
                }
                publishLocalCastTiming(timing, state.contentId)
                kotlinx.coroutines.delay(100)
            } } finally { timing.close() }
        }
    }
    private fun directCastScene(state: app.grandvisor.cast.DirectCastRoute): JSONObject? {
        if (canvasW <= 0 || canvasH <= 0) return null
        val tile = tiles.singleOrNull()?.takeIf { it.id == state.tileId && it.w > 0f && it.h > 0f } ?: return null
        return app.grandvisor.cast.CastSceneProtocol.encode(app.grandvisor.scene.VideoScene(canvasW, canvasH, 1920, 1080, 1,
            listOf(app.grandvisor.scene.VideoWindow(tile.id, 0, tile.x, tile.y, tile.w, tile.h, tile.z)), 1, 1920, 1080, 1920, 1080))
    }

    /** Last explicit receiver control wins while a protected relay is preparing.
     * Keep the existing loaded relay until a replacement is actually ready.
     * Never start a new producer before the previous retirement is acknowledged. */
    private fun queueNativeCastControl(selected:List<Tile>,targetMs:Long?,liveEdge:Boolean){
        val connection=localConnection?:return
        val identity=selected.map{it.id to it.feed}
        pendingNativeCastControl?.cancel()
        // Only cancel the uninstalled native candidate, not the loaded relay
        // or an unrelated direct/baked Cast operation.
        if(preparingNativeCast!=null)castPreparationJob?.cancel()
        val job=scope.launch(start=kotlinx.coroutines.CoroutineStart.LAZY){
            try{
                fun valid()=localConnection===connection&&tiles.map{it.id to it.feed}==identity
                val ready=kotlinx.coroutines.withTimeoutOrNull(60_000L){
                    while(valid()&&(castBusy||castResources.hasRetiredMedia))kotlinx.coroutines.delay(40L)
                    valid()
                }
                if(ready==true&&valid()){
                    pendingNativeCastControl=null
                    prepareNativeComposedCast(selected,targetMs,liveEdge)
                }else if(ready==null&&valid())message="TV transition did not retire safely. Retry the seek."
            }finally{
                if(pendingNativeCastControl===coroutineContext[Job])pendingNativeCastControl=null
            }
        }
        pendingNativeCastControl=job;job.start()
    }
    private fun prepareNativeComposedCast(selected: List<Tile>, targetMs: Long? = null, liveEdge: Boolean = false) {
        if (selected.any { it.feed.isDescriptorOnly }) {
            message = "Wait for the selected feeds to finish preparing before casting."
            return
        }
        if ((castBusy||castResources.hasRetiredMedia)&&(targetMs!=null||liveEdge)){
            queueNativeCastControl(selected,targetMs,liveEdge);return
        }
        if (castBusy) return
        if (castResources.hasRetiredMedia) {
            message = "Wait for the current TV transition or reconnect."
            return
        }
        if (selected.size !in 2..6 || selected.any { it.channel.channelId == null }) {
            message = "Protected multiview casting needs two to six explicit F1 channels from one session."
            return
        }
        logStitchingEngine(NativeStitchingSelection.Path.CAST)
        // Native Cast uses the same independently validated mixed protected atlas.
        // No decoder is allocated by the phone's protected CMAF capture.
        val selectedQualities = selected.map(::qualityFor)
        val requestedHeights = selected.map { it.feed.sourceStream.profileLabel }
            .zip(selectedQualities.map { it.targetHeight }).toMap()
        val mixedRequested = PerFeedQualityPolicy.commonDecoderQuality(selectedQualities) == null
        val commonQuality = PerFeedQualityPolicy.commonDecoderQuality(selectedQualities) ?: VideoQuality.AUTO
        val socket = localConnection?.socket ?: return
        val clock = leaderTile()?.feed ?: selected.first().feed
        val live = selected.any { it.contentId in knownLiveContentIds || it.feed.player.isCurrentMediaItemLive }
        val sourceTimeline=clock.player.currentTimeline
        val sourceIndex=clock.player.currentMediaItemIndex
        val windowOffset = if (sourceTimeline.isEmpty || sourceIndex !in 0 until sourceTimeline.windowCount) 0L
            else sourceTimeline.getWindow(sourceIndex, Timeline.Window()).takeUnless{it.isPlaceholder}?.positionInFirstPeriodMs?:0L
        val localWindowUtc = clock.windowStartMs()
        val windowUtc = (if (castPlaybackHandedOff) remoteWallClockBaseMs ?: castSourceWallClockBaseMs else null) ?: localWindowUtc
        val dashOffset = if (live && localWindowUtc != null && windowUtc != null) localWindowUtc - windowOffset - windowUtc else -windowOffset
        val hlsOffset = windowUtc?.let { -it } ?: clock.wallClockMs()?.let { clock.player.currentPosition - it } ?: 0L
        val audio = selected.firstOrNull { it.audible } ?: selected.first()
        val selection = selected.map { it.id to it.feed }
        val initialTarget=targetMs?:castFramePositionMs
        var admittedTarget=initialTarget
        fun requestedClock()=targetMs?:castFramePositionMs
        castBusy = true; castStatus = "Preparing complete HD feeds and protected audio for the TV…"; message = castStatus
        val generation = castCoordinator.beginPreparation()
        castRetryAfter = android.os.SystemClock.elapsedRealtime() + 5_000
        castPreparationJob = scope.launch {
            var owned: app.grandvisor.cast.NativeComposedCastSession? = null
            try {
                val factory = PlanRMediaTransport.factory(userAgent,mapOf("ascendontoken" to api.ascendon.orEmpty(), "entitlementtoken" to api.entitlement.orEmpty()))
                owned = app.grandvisor.cast.NativeComposedCastSession(
                    selected.map { F1DashFeedCapture.Feed(it.feed.sourceStream.profileLabel, it.feed.sourceStream.url,
                        requestedHeights.getValue(it.feed.sourceStream.profileLabel).takeIf { height -> height > 0 }) },
                    userAgent, api.ascendon.orEmpty(), api.entitlement.orEmpty(), factory,
                    socket.localAddress.hostAddress!!, socket.inetAddress,
                    if (mixedRequested) selectedQualities.maxOf { it.targetHeight }.takeIf { it > 0 } ?: 1080
                        else commonQuality.targetHeight.takeIf { it > 0 } ?: 720, settings.commentary,
                    live, if (live) 0L else clock.player.duration.takeIf { it > 0 } ?: durationMs,
                    dashOffset, hlsOffset, audio.feed.sourceStream.profileLabel, liveEdge, windowUtc,
                    tls = requireNotNull(localConnection?.secureSession),
                    nativeContext = context, initialNativeRequested = settings.nativeRustStitching,
                    autoBandwidthBps = compositionBandwidthBudget(selectedQualities))
                val next = requireNotNull(owned)
                preparingNativeCast = next
                fun validateCastSelection() {
                    if (localConnection?.socket !== socket || generation != castPreparationGeneration ||
                        selection != tiles.map { it.id to it.feed } ||
                        selected.associate { it.feed.sourceStream.profileLabel to qualityFor(it).targetHeight } != requestedHeights)
                        throw kotlinx.coroutines.CancellationException("Cast selection, connection or quality changed during preparation")
                }
                // Layout readiness can consume part of the captured media
                // window. Recheck against the real receiver clock and fetch
                // again within the same deadline, without discarding the
                // candidate or interrupting the currently loaded relay.
                val layout = kotlinx.coroutines.withTimeout(60_000L) {
                    var accepted: JSONObject? = null
                    while (accepted == null) {
                        validateCastSelection()
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (!next.ready || (!live && !next.coversReplayClock(requestedClock()))) {
                            admittedTarget = requestedClock()
                            try { next.update(admittedTarget, preparation = true) } finally {
                                if (generation == castPreparationGeneration)
                                    recordQualityOffers(selected, next.offeredSourceDimensions)
                            }
                            validateCastSelection()
                        }
                        if (next.ready) {
                            val candidate = awaitCastLayout { nativeCastScene(next) }
                            validateCastSelection()
                            admittedTarget = if (live) initialTarget else requestedClock()
                            if (live || next.coversReplayClock(admittedTarget)) accepted = candidate
                        }
                        if (accepted == null) kotlinx.coroutines.delay(250L)
                    }
                    requireNotNull(accepted)
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                validateCastSelection()
                val latestAudio = selected.firstOrNull { it.audible } ?: selected.first()
                if (next.audioLabel != latestAudio.feed.sourceStream.profileLabel &&
                    next.selectAudio(latestAudio.feed.sourceStream.profileLabel) == null)
                    throw IOException("Selected TV commentary is not prepared; existing playback retained")
                admittedTarget = if (live) initialTarget else requestedClock()
                if (!live && !next.coversReplayClock(admittedTarget))
                    throw IOException("Prepared Cast media no longer covers the receiver clock; existing playback retained")
                castResources.ensureReplacementCapacity()
                loadNativeComposedCast(next, selected, admittedTarget, layout)
                castResources.retireBaked()
                castResources.retireNative()
                castResources.retireArchive()
                nativeComposedCast = next; directCast = null; owned = null
                if (preparingNativeCast === next) preparingNativeCast = null
                nativeCastPump = scope.launch {
                    try {
                        while (nativeComposedCast === next) {
                            if (playing && (castSceneConfirmed || !next.live)) {
                                next.update(if (castSceneConfirmed) castFramePositionMs else admittedTarget)
                                if (nativeComposedCast === next)
                                    recordQualityOffers(selected, next.offeredSourceDimensions)
                            }
                            kotlinx.coroutines.delay(500)
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        if (nativeComposedCast === next) {
                            localConnection?.send(app.grandvisor.cast.local.FcastProtocol.STOP)
                            releaseCastRelay(); castStatus = DiagnosticRedaction.redact(error.message ?: "Protected stream publication failed").take(220); message = castStatus
                        }
                    }
                }
                startNativeCastSceneUpdates(next, selected.first().contentId)
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                if (generation == castPreparationGeneration) { castStatus = "HD protected feeds did not become ready in time. Retry casting."; message = castStatus }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (generation == castPreparationGeneration) {
                    castStatus = DiagnosticRedaction.redact(error.message ?: "Protected TV preparation failed").take(240); message = castStatus
                    android.util.Log.w("PitwallCast", DiagnosticRedaction.redact(error.stackTraceToString()))
                }
            } finally {
                if (preparingNativeCast === owned) preparingNativeCast = null
                castResources.closeNativeSession(owned)
                if (generation == castPreparationGeneration) { castBusy = false; castPreparationJob = null }
            }
        }
    }
    private suspend fun awaitCastLayout(current: () -> JSONObject?): JSONObject =
        kotlinx.coroutines.withTimeoutOrNull(2_500L) {
            var layout = current()
            while (layout == null) {
                kotlinx.coroutines.delay(50)
                layout = current()
            }
            layout
        } ?: throw IOException("The phone layout is not ready. Keep the player open and retry casting.")

    private fun castWindows(labels: List<String>): List<app.grandvisor.scene.VideoWindow>? {
        if (canvasW <= 0 || canvasH <= 0 || tiles.size != labels.size) return null
        val windows = tiles.mapNotNull { tile ->
            val source = labels.indexOf(tile.feed.sourceStream.profileLabel)
            val saved = protectedCompositionBounds[tile]
            val width = saved?.w ?: tile.w
            val height = saved?.h ?: tile.h
            if (source < 0 || width <= 0 || height <= 0) null
            else app.grandvisor.scene.VideoWindow(tile.id, source, saved?.x ?: tile.x, saved?.y ?: tile.y,
                width, height, saved?.z ?: tile.z)
        }
        return windows.takeIf { it.map { window -> window.source }.distinct().size == labels.size }
    }

    private fun nativeCastScene(session: app.grandvisor.cast.NativeComposedCastSession): JSONObject? {
        val geometry = session.geometry ?: return null
        val windows = castWindows(session.sourceLabels) ?: return null
        return app.grandvisor.cast.CastSceneProtocol.encode(app.grandvisor.scene.VideoScene(canvasW, canvasH,
            session.width, session.height, session.sourceLabels.size, windows, geometry.atlasColumns,
            geometry.codedWidth, geometry.codedHeight, geometry.displayWidth, geometry.displayHeight,
            geometry.mixedSourceRects.map { app.grandvisor.scene.VideoSourceRect(it.x, it.y, it.width, it.height) }))
    }

    private fun loadNativeComposedCast(
        session: app.grandvisor.cast.NativeComposedCastSession, selected: List<Tile>, targetMs: Long, layout: JSONObject,
    ) {
        val channels = selected.map { requireNotNull(it.channel.channelId) }
        val audible = selected.firstOrNull { it.audible } ?: selected.first()
        val license = app.grandvisor.cast.local.ReceiverLicenseRequest(selected.first().contentId, channels, requireNotNull(audible.channel.channelId))
        val link = localConnection ?: throw IOException("TV disconnected during preparation")
        val nextLoadId = java.util.UUID.randomUUID().toString()
        val custom = JSONObject().put("pitwallScene", layout).put("playbackId", nextLoadId)
            .put("pitwallAudio", session.selectedAudioIndex)
            .put("pitwallStream", JSONObject().put("originMs", session.originMs).put("durationMs", session.durationMs).put("live", session.live).apply {
                session.phoneWindowStartMs?.let { put("wallClockBaseMs", it) }
            })
        if (session.protectedOutput) custom.put("pitwallLicense", license.encode())
        val body = JSONObject()
            .put("container", "application/dash+xml").put("url", session.mediaUrl).put("time", targetMs / 1000.0)
            .put("speed", playbackSpeed).put("volume", if (mutedAll) 0 else 1)
            .put("metadata", JSONObject().put("type", 0).put("title", "GrandVisor TV").put("custom", custom))
        if (!link.sendPlaybackLoad(body, playing)) throw IOException("TV rejected playback load")
        localLoadId = nextLoadId; castSceneConfirmed = false
        android.util.Log.i("PitwallCast", "CAST_RELAY_LOAD id=$localLoadId relay=${session.diagnosticRelayId} route=PITWALL_COMPOSED")
        remoteCastClock.update(targetMs, playing, playbackSpeed, session.durationMs)
        castStatus = "TV is authorizing its licence and preparing one decoder. Waiting for its first frame…"; message = castStatus
    }
    private fun sendLocalCastScene(model: JSONObject) {
        localConnection?.send(app.grandvisor.cast.local.FcastProtocol.SCENE, model.put("playbackId", localLoadId))
    }

    // Only timing publication uses the independent, receiver-sampled clock.
    // Playback controls, handoff, duration, video and wall-clock ownership are unchanged.
    internal fun castTimingFramePositionMs(): Long {
        val fallback = castFramePositionMs
        if (!localChosen && googleTimingLoadId == googleLoadId && googleLoadId.isNotEmpty()) {
            val remote = ownedGoogleRemoteClient()
            if (remote != null && !googleLoading) {
                val sampled=googleTimingClockProbe.position(googleLoadId,googleTimingEpoch,remote.isPlaying,playbackSpeed,remote.streamDuration)
                return app.grandvisor.cast.CastMapCoverage.sampleWindowStart(
                    sampled?:remote.approximateStreamPosition.coerceAtLeast(0L),remote.isPlaying,playbackSpeed)
            }
        }
        if (!localChosen || !castPlaybackHandedOff || bakedCastSession != null) return fallback
        val advancing = playing && !castRemoteBuffering
        val estimated = castTimingClockProbe.position(localLoadId, castTimingEpoch,
            advancing, playbackSpeed, durationMs) ?: return fallback
        return app.grandvisor.cast.CastMapCoverage.sampleWindowStart(estimated, advancing, playbackSpeed)
    }

    private suspend fun publishLocalCastTiming(timing: app.grandvisor.cast.CastTimingPublisher, contentId: Long?) {
        if (!localChosen || !localTimingSupported || !castSceneConfirmed || leaderTile()?.contentId != contentId) return
        runCatching {
            if (castPlaybackHandedOff && bakedCastSession == null && (mapMode != MapMode.OFF || towerOpen)) {
                castTimingClockProbe.request(localLoadId, castTimingEpoch)?.let { request ->
                    localConnection?.sendOptionalClock(request)
                }
            }
            val id=localLoadId
            val connection=localConnection
            val packets = timing.messages(id, localMapPredictionSteps, localOvertakesSupported)
            if(id!=localLoadId||connection!==localConnection||!localChosen||!castSceneConfirmed){
                timing.requestFullRefresh();return
            }
            if (connection?.sendTimingBatch(packets) != true) timing.requestFullRefresh()
        }.onFailure {
            if(it is kotlinx.coroutines.CancellationException)throw it
            // Encoding/chunking can fail after the publisher advanced its
            // table/version state. Retry with all prerequisites, just as
            // when a bounded transport queue rejects the completed batch.
            timing.requestFullRefresh()
            android.util.Log.w("PitwallCast", "Timing display update failed: ${it.javaClass.simpleName}")
        }
    }

    /** One ordered optional batch in flight. Do not queue an unbounded CAF
     * backlog if the remote message channel is slower than timing sampling. */
    private suspend fun publishGoogleCastTiming(timing: app.grandvisor.cast.CastTimingPublisher, contentId: Long?) {
        val id = googleTimingLoadId ?: return
        val session = googleCastSession ?: return
        if (id != googleLoadId || localChosen || googleLoading || !castSceneConfirmed ||
            leaderTile()?.contentId != contentId || ownedGoogleRemoteClient() == null) return
        if (!googleTimingCandidate()) {
            failGoogleCastLoad("The selected overlay mode is not supported by this TV timing candidate. Playback returned to this device.")
            return
        }
        if (googleTimingSending) return
        googleTimingRefresh = timing::requestFullRefresh
        googleTimingClockProbe.request(id,googleTimingEpoch)?.let { request ->
            try { session.sendMessage(app.grandvisor.cast.CastSceneProtocol.NAMESPACE,request.put("type","clockProbe").toString()) }
            catch (_:Exception){googleTimingClockProbe.invalidate()}
        }
        val packets = try { timing.messages(id, app.grandvisor.cast.CastTimingProtocol.MAX_PREDICTION_STEPS, googleTimingNegotiation.overtakes) }
        catch (failure: Exception) { if(failure is kotlinx.coroutines.CancellationException)throw failure; timing.requestFullRefresh(); return }
        if (packets.isEmpty() || id!=googleLoadId || googleCastSession!==session ||
            googleTimingLoadId!=id || localChosen || googleLoading || !castSceneConfirmed) return
        val serial = ++googleTimingSendSerial
        val epoch=googleTimingEpoch
        val sequence=timing.lastIssuedSequence
        val geometry=timing.lastIssuedGeometry
        val table=timing.lastIssuedTable
        val mapRequested=mapMode!=MapMode.OFF
        val towerRequested=towerOpen
        googleTimingSending = true
        fun valid() = serial == googleTimingSendSerial && googleTimingLoadId == id &&
            googleCastSession === session && !localChosen && googleTimingEpoch==epoch
        fun finish(success: Boolean) {
            if (!valid()) return
            googleTimingSending = false
            if (!success) {googleTimingDrawGate.retire(serial);timing.requestFullRefresh()}
        }
        fun send(index: Int) {
            if (!valid()) return
            if (index == packets.size) { finish(true); return }
            try {
                val body = JSONObject().put("type","timing").put("playbackId",id).put("epoch",epoch).put("packet",packets[index])
                if(index==packets.lastIndex)googleTimingDrawGate.issue(id,epoch,sequence,serial,mapRequested,towerRequested,geometry,table)
                session.sendMessage(app.grandvisor.cast.CastSceneProtocol.NAMESPACE,body.toString())
                    .setResultCallback { result ->
                        if (valid()) {
                            if (result.isSuccess) send(index+1) else finish(false)
                        }
                    }
            } catch (_: Exception) { finish(false) }
        }
        send(0)
        scope.launch {
            kotlinx.coroutines.delay(2_000L)
            if (valid() && googleTimingSending) {
                // Retire this serial before admitting a replacement batch.
                googleTimingDrawGate.retire(serial)
                googleTimingSendSerial++
                googleTimingSending = false
                timing.requestFullRefresh()
            }
        }
    }

    private fun startNativeCastSceneUpdates(session: app.grandvisor.cast.NativeComposedCastSession, contentId: Long) {
        castSceneJob?.cancel()
        castSceneJob = scope.launch {
            val timing = app.grandvisor.cast.CastTimingPublisher(context, this@AppState)
            var previous = ""
            try { while (nativeComposedCast === session) {
                if (tiles.map { it.feed.sourceStream.profileLabel } != session.sourceLabels || (tiles.firstOrNull { it.audible } ?: tiles.firstOrNull())?.feed?.sourceStream?.profileLabel != session.audioLabel) {
                    if (!castBusy && android.os.SystemClock.elapsedRealtime() >= castRetryAfter) prepareFullSceneCast(true)
                } else if (castSceneConfirmed) {
                    nativeCastScene(session)?.let { model ->
                        val text = model.toString()
                        if (text != previous) { sendLocalCastScene(model); previous = text }
                    }
                }
                publishLocalCastTiming(timing, contentId)
                kotlinx.coroutines.delay(100)
            } } finally { timing.close() }
        }
    }

    private fun castVideoScene(session: app.grandvisor.tiled.HevcArchiveVodSession): JSONObject? {
        val labels = session.sourceLabels
        val windows = castWindows(labels) ?: return null
        return app.grandvisor.cast.CastSceneProtocol.encode(app.grandvisor.scene.VideoScene(
            canvasW, canvasH, session.width, session.height, labels.size, windows,
            session.atlasColumns, session.sourceCodedWidth, session.sourceCodedHeight,
            session.sourceDisplayWidth, session.sourceDisplayHeight,
            session.mixedSourceRects.map { app.grandvisor.scene.VideoSourceRect(it.x, it.y, it.width, it.height) },
        ))
    }

    private fun startCastSceneUpdates(relay: app.grandvisor.cast.SceneCastRelay) {
        castSceneJob?.cancel()
        val contentId = leaderTile()?.contentId
        castSceneJob = scope.launch {
            var last = ""
            var loops = 0
            val timing = app.grandvisor.cast.CastTimingPublisher(context, this@AppState)
            try { while (castRelay === relay) {
                val programme = tiles.firstOrNull { it.audible }?.feed?.sourceStream?.profileLabel
                val programmeChanged = programme in relay.session.audioUris && programme != relay.programmeLabel
                if (programmeChanged || tiles.map { it.feed.sourceStream.profileLabel }.toSet() != relay.session.sourceLabels.toSet()) {
                    // The old load keeps its own audio and caption URLs until the new load takes over.
                    if (!castBusy && android.os.SystemClock.elapsedRealtime() >= castRetryAfter) prepareFullSceneCast(true)
                }
                val scene = castVideoScene(relay.session)
                if (scene != null) {
                    val text = scene.toString()
                    if (text != last || loops % (if (localChosen && localTimingSupported) 50 else 10) == 0) {
                        runCatching {
                            if (localChosen && castSceneConfirmed) sendLocalCastScene(scene)
                            else if (usesLayoutCastReceiver) googleCastSession?.sendMessage(app.grandvisor.cast.CastSceneProtocol.NAMESPACE,
                                JSONObject().put("type", "scene").put("scene", scene)
                                    .put("playbackId", googleLoadId).toString())
                        }.onFailure { android.util.Log.w("PitwallCast", "Scene send failed: ${it.javaClass.simpleName}") }
                        if (!localChosen || castSceneConfirmed) last = text
                    }
                }
                publishLocalCastTiming(timing, contentId)
                publishGoogleCastTiming(timing, contentId)
                if (++loops == (if (localChosen && localTimingSupported) 150 else 30) && !castSceneConfirmed) {
                    castStatus = "TV has not confirmed layout rendering. Check the TV receiver screen and retry casting."
                    message = castStatus
                }
                kotlinx.coroutines.delay(if (localChosen && localTimingSupported || googleTimingLoadId != null) 100L else 500L)
            } } finally { timing.close() }
        }
    }

    val castFramePositionMs: Long get() = if (castPlaybackHandedOff) remoteCastClock.positionMs() else leaderTile()?.feed?.player?.currentPosition ?: 0L

    private var sceneOutputSize by mutableStateOf(0 to 0)
    fun reportSceneOutputSize(width: Int, height: Int) { sceneOutputSize = width to height }
    private var deferredSceneFailureToken:Long?=null

    fun failSingleDecoderScene(reason: String) {
        if(needsDeferredModeRestore()) {
            // Repeated renderer callbacks must not start multiple cold players.
            if(deferredSceneFailureToken?.let(selectionTransitions::isPending)==true)return
            if(selectionTransitions.pending!=null){
                android.util.Log.i("PitwallPlayback","DEFERRED_SCENE_FAILURE_RESTORE_DEFERRED pendingSelection=true")
                return
            }
            val token=selectionTransitions.begin(currentInstalledSceneBinding(),BatchSelectionIntent(emptyList(),emptyList()))
            if (!selectionTransitions.isPending(token)) return
            deferredSceneFailureToken=token
            val selected=tiles.toSet()
            fun owns()=deferredSceneFailureToken==token&&selectionTransitions.isPending(token)&&tiles.toSet()==selected
            val job=playbackWork.launchOffer(scope) {
                try {
                    restoreCompositionForSelection(true,selected,::owns)
                    if(!owns() || !selectionTransitions.accept(token))return@launchOffer
                    finishSingleDecoderSceneFailure(reason)
                } catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
                catch(failure:Exception){
                    if(owns()){
                        singleDecoderFailure=reason
                        message="Could not restore the ordinary feeds; retry."
                    }
                    android.util.Log.w("PitwallPlayback","DEFERRED_SCENE_FAILURE_RESTORE_FAILED type=${failure.javaClass.simpleName}")
                } finally {
                    if(deferredSceneFailureToken==token)deferredSceneFailureToken=null
                    selectionTransitions.cancel(token)
                }
            }
            job.invokeOnCompletion {
                selectionTransitions.cancel(token)
                scope.launch { if(deferredSceneFailureToken==token)deferredSceneFailureToken=null }
            }
            return
        }
        stopProtectedCompositionPresentation()
        finishSingleDecoderSceneFailure(reason)
    }

    private fun finishSingleDecoderSceneFailure(reason:String) {
        decoderMode = settings.decoderMode
        if (settings.decoderMode == DecoderMode.SINGLE) {
            singleDecoderFailure = reason
            val preview = tiles.firstOrNull { it.audible } ?: tiles.firstOrNull()
            singleDecoderFallbackTileId = preview?.id
            applyVideoBudget()
            tiles.forEach { it.feed.playerOrNull?.playWhenReady = playing && it === preview }
        }
        message = reason
    }
    internal fun installedAtlasFor(host: FeedPlayer): app.grandvisor.scene.InstalledAtlasDescriptor? =
        if (protectedRollingSceneActive) protectedRollingScene?.descriptor?.takeIf { it.owner === host }
        else host.installedArchiveAtlas

    internal fun isInstalledClearSceneOwner(host: FeedPlayer, atlas: app.grandvisor.scene.InstalledAtlasDescriptor): Boolean =
        !protectedRollingSceneActive && singleDecoderScenePlayer === host && host.installedArchiveAtlas === atlas

    private fun transferAttachedProgramme(owner: FeedPlayer, successor: Tile): Boolean {
        if (successor !in tiles || owner !== singleDecoderScenePlayer ||
            archiveAudioSelectionJob?.isActive == true || pendingArchiveAudioIntent != null ||
            bakedCastSession != null || castingActive || castBusy || castPlaybackHandedOff ||
            !owner.selectArchiveAudio(successor.feed.sourceStream.profileLabel, inPlaceOnly = true)) return false
        applyComposedProgramme(tiles,successor,owner,!mutedAll,
            select = { source,selected -> source.audible=selected },
            feed = { it.feed }, setAudible = { feed,enabled -> feed.setAudible(enabled) })
        applyCaptionPreference()
        return true
    }

    private class RemovalPreview(val atlas: app.grandvisor.scene.InstalledAtlasDescriptor, val survivor: Tile)
    private var removalPreview by mutableStateOf<RemovalPreview?>(null)

    private fun canStageDirectSurvivor(survivor: Tile): Boolean {
        val host = singleDecoderScenePlayer ?: return false
        val atlas = host.installedArchiveAtlas ?: return false
        return survivor in nativeArchiveTiles && survivor.feed.sourceStream.profileLabel in atlas.sourceLabels &&
            host.archiveSceneSession?.archiveStartTimeMs?.let { it > 0L } == true && host.hasRenderedFirstFrame &&
            observedActiveVideoDecoders == 1 && !archiveCompositionStarting && compositionHandoffOwner == null &&
            settings.decoderMode == DecoderMode.SINGLE && !isTclG09() && !castingActive && !castBusy &&
            !castPlaybackHandedOff && !externalDisplayRequested && !externalDisplayActive &&
            !replayClipRequested && !replayClipRunning && !inPip
    }

    private fun presentedSurvivor(atlas: app.grandvisor.scene.InstalledAtlasDescriptor?): Tile? {
        val preview = removalPreview ?: return null
        if (preview.atlas !== atlas || !canStageDirectSurvivor(preview.survivor) ||
            arranging || laptopActive || browsing || focusTileId != null || activeNamedLayoutId != null ||
            handPlaced || layoutMode == LayoutMode.CUSTOM || !preview.survivor.audible) return null
        return preview.survivor
    }

    fun videoScene(width: Float, height: Float): app.grandvisor.scene.VideoScene? {
        val host = protectedRollingScenePlayer ?: singleDecoderScenePlayer ?: return null
        return installedAtlasFor(host)?.let { videoScene(width, height, it) }
    }

    internal fun videoScene(
        width: Float, height: Float, atlas: app.grandvisor.scene.InstalledAtlasDescriptor,
    ): app.grandvisor.scene.VideoScene? {
        if (atlas.sourceLabels.isEmpty() || width <= 0f || height <= 0f) return null
        val survivor = presentedSurvivor(atlas)
        val visibleTiles = when {
            inPip -> listOfNotNull(pipTile())
            survivor != null -> listOf(survivor)
            else -> tiles
        }
        val binding = bindingFor(atlas)?.tiles
        val retainedSlots = videoSpliceVisibleSlots(atlas)
        if (binding != null && !inPip && !arranging && survivor == null && !protectedRollingSceneActive &&
            !selectionMatchesInstalledAtlas(atlas)) {
            // Keep the visible programme in its last submitted position
            // until the new mapping has a frame on the installed output.
            val previous = stableClearScene?.takeIf { (owner,scene) -> owner === atlas &&
                scene.width == width && scene.height == height }?.second
            if (previous != null) {
                val mask=expandingSelection?.takeIf { it.binding.atlas===atlas &&
                    playbackWork.ownsCapture(it.ticket) && it.mask.changed }?.mask
                if (mask==null && retainedSlots==null) return previous
                return previous.copy(windows=previous.windows.filter {
                    mask?.isHidden(it.id)!=true && (retainedSlots==null || it.source in retainedSlots)
                })
            }
        }
        val windows = visibleTiles.mapNotNull { tile ->
            val label = tile.feed.sourceStream.profileLabel
            val source = binding?.source(tile.id,label) ?: -1
            if (source < 0 || retainedSlots?.contains(source) == false || tile.w <= 0f || tile.h <= 0f) null
            else if (inPip) app.grandvisor.scene.VideoWindow(tile.id, source, 0f, 0f, width, height, tile.z)
            else app.grandvisor.scene.VideoWindow(tile.id, source, tile.x, tile.y, tile.w, tile.h, tile.z)
        }
        return atlas.scene(width, height, windows)
    }
    private fun logStitchingEngine(path: NativeStitchingSelection.Path) {
        // A production candidate is not yet a published Rust fragment.
        // Do not report the JVM reference route for pending validation.
        val choice = NativeStitchingSelection.Decision(true, NativeStitchingSelection.Route.NOT_PUBLISHED,
            if (path == NativeStitchingSelection.Path.NON_COMPOSED) "NO_STITCHING_REQUIRED" else "AWAITING_NATIVE_PROOF")
        android.util.Log.i("GrandVisorSingleDecoder",choice.diagnostic(path))
    }

    private var deferredRouteRestoreToken:Long?=null
    private var deferredRouteRestoreIsCast=false
    private fun cancelDeferredRouteRestore(onlyCast:Boolean=false) {
        if(onlyCast&&!deferredRouteRestoreIsCast)return
        val token=deferredRouteRestoreToken?:return
        deferredRouteRestoreToken=null;deferredRouteRestoreIsCast=false
        if(selectionTransitions.isPending(token)){
            selectionTransitions.cancel(token)
            playbackWork.cancelOffer()
        }
    }

    /** A route that needs ordinary source players may not tear down a clear
     * descriptor atlas until the exact silent replacements have timelines.
     * This transaction is separate from user selection and mode ownership. */
    private fun restoreDeferredOrdinaryRoute(reason:String,routeCurrent:()->Boolean={true},afterRestore:()->Unit) {
        if(deferredRouteRestoreToken?.let(selectionTransitions::isPending)==true)return
        if(selectionTransitions.pending!=null){message="Wait for the current feed selection, then retry.";return}
        val token=selectionTransitions.begin(currentInstalledSceneBinding(),BatchSelectionIntent(emptyList(),emptyList()))
        if (!selectionTransitions.isPending(token)) return
        deferredRouteRestoreToken=token;deferredRouteRestoreIsCast=reason=="Cast"
        val selected=tiles.toSet()
        fun owns()=deferredRouteRestoreToken==token&&selectionTransitions.isPending(token)&&tiles.toSet()==selected&&routeCurrent()
        val job=playbackWork.launchOffer(scope) {
            var committed=false
            try {
                restoreCompositionForSelection(true,selected,::owns)
                if(!owns() || !selectionTransitions.accept(token))return@launchOffer
                deferredRouteRestoreToken=null;deferredRouteRestoreIsCast=false
                committed=true
                resumeLocalSingleFallback(tiles.toList(),tiles.firstOrNull{it.audible})
                afterRestore()
            }catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
            catch(error:Exception){
                if(committed)message="Ordinary feeds restored, but $reason did not start. Retry."
                else if(owns())message="Could not prepare ordinary feeds for $reason; previous presentation retained. Retry."
                android.util.Log.w("PitwallPlayback","DEFERRED_ROUTE_RESTORE_FAILED route=$reason type=${error.javaClass.simpleName}")
            }finally{
                if(deferredRouteRestoreToken==token){deferredRouteRestoreToken=null;deferredRouteRestoreIsCast=false}
                selectionTransitions.cancel(token)
            }
        }
        job.invokeOnCompletion {
            selectionTransitions.cancel(token)
            scope.launch { if(deferredRouteRestoreToken==token){deferredRouteRestoreToken=null;deferredRouteRestoreIsCast=false} }
        }
    }

    private var deferredModeRestoreToken:Long?=null
    private var deferredModeForTileTest=false
    private var deferredModePersistsPreference=false

    private fun needsDeferredModeRestore()=nativeArchiveTiles.isNotEmpty() &&
        tiles.any { deferredSourceScopes.containsKey(it.feed) }

    private fun cancelDeferredModeRestore() {
        val token=deferredModeRestoreToken ?: return
        deferredModeRestoreToken=null;deferredModeForTileTest=false
        if(selectionTransitions.isPending(token)){
            selectionTransitions.cancel(token)
            playbackWork.cancelOffer()
        }
    }

    /** Keep the installed composition and preference until the exact ordinary
     * candidates are ready. A newer selection/mode/route owns cancellation. */
    private fun startDeferredMultipleMode(persistPreference:Boolean,forTileTest:Boolean=false) {
        if(tiles.size>MAX_FEEDS){
            message="Remove feeds until four remain before switching to Multiple decoders."
            return
        }
        if(deferredModeRestoreToken?.let(selectionTransitions::isPending)==true &&
            deferredModeForTileTest==forTileTest && deferredModePersistsPreference==persistPreference)return
        cancelDeferredModeRestore()
        val token=selectionTransitions.begin(currentInstalledSceneBinding(),BatchSelectionIntent(emptyList(),emptyList()))
        if (!selectionTransitions.isPending(token)) return
        deferredModeRestoreToken=token;deferredModeForTileTest=forTileTest
        deferredModePersistsPreference=persistPreference
        val selected=tiles.toSet()
        val preference=settings.decoderMode
        fun owns()=deferredModeRestoreToken==token && selectionTransitions.isPending(token) &&
            settings.decoderMode==preference && tiles.toSet()==selected
        val job=playbackWork.launchOffer(scope) {
            try {
                restoreCompositionForSelection(false,selected,::owns)
                if(!owns() || !selectionTransitions.accept(token))return@launchOffer
                deferredModeRestoreToken=null;deferredModeForTileTest=false
                if(persistPreference)settings.updateDecoderMode(DecoderMode.MULTIPLE)
                finishMultipleDecoderMode()
                if(forTileTest)chooseLayout(LayoutMode.TILE_TEST)
            } catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
            catch(error:Exception){
                if(owns()) message="Could not restore Multiple decoders; retry."
                android.util.Log.w("PitwallPlayback","DEFERRED_MODE_RESTORE_FAILED type=${error.javaClass.simpleName}")
            } finally {
                if(deferredModeRestoreToken==token){deferredModeRestoreToken=null;deferredModeForTileTest=false}
                selectionTransitions.cancel(token)
            }
        }
        job.invokeOnCompletion {
            selectionTransitions.cancel(token)
            scope.launch {
                if(deferredModeRestoreToken==token){deferredModeRestoreToken=null;deferredModeForTileTest=false}
            }
        }
    }

    private fun finishMultipleDecoderMode() {
        singleDecoderFallbackTileId=null
        singleDecoderFailure=null
        playbackWork.cancelRetry()
        decoderMode=DecoderMode.MULTIPLE
        tiles.forEach { it.feed.clearProtectedCompositionVideoRole();it.feed.playerOrNull?.playWhenReady=playing }
        applyVideoBudget()
        layoutRequest++
    }

    fun setDecoderPreference(mode: DecoderMode) {
        if (mode == DecoderMode.MULTIPLE && tiles.size > MAX_FEEDS) {
            message = "Remove feeds until four remain before switching to Multiple decoders."
            return
        }
        if(mode==DecoderMode.MULTIPLE && needsDeferredModeRestore()){
            startDeferredMultipleMode(persistPreference=true)
            return
        }
        cancelDeferredModeRestore()
        settings.updateDecoderMode(mode)
        if (mode == DecoderMode.MULTIPLE) {
            playbackWork.cancelRetry()
            singleDecoderFailure = null
            singleDecoderFallbackTileId = null
        } else if (tiles.size > 1 && !singleDecoderSceneActive) {
            if (playbackDecoderPreference == DecoderMode.MULTIPLE) return
            tiles.forEach { it.feed.playerOrNull?.playWhenReady = false }
            applyVideoBudget()
        }
        if (mode == decoderMode && (mode == DecoderMode.MULTIPLE || singleDecoderSceneActive || tiles.size <= 1)) return
        chooseDecoderMode(mode)
    }

    fun retrySingleDecoder() {
        if (settings.decoderMode != DecoderMode.SINGLE || archiveCompositionStarting ||
            deferredSceneFailureToken?.let(selectionTransitions::isPending)==true ||
            deferredRouteRestoreToken?.let(selectionTransitions::isPending)==true) return
        val leader = leaderTile() ?: return
        playbackWork.cancelRetry()
        android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_RETRY requested=USER")
        startArchiveSingleDecoderComposition(leader.contentId, allowPersistentVideoSplice = false)
    }

    fun chooseDecoderMode(mode: DecoderMode, force:Boolean=false) {
        if(mode==DecoderMode.MULTIPLE && needsDeferredModeRestore()){
            startDeferredMultipleMode(persistPreference=false)
            return
        }
        cancelDeferredModeRestore()
        val exact=when(mode) {
            DecoderMode.MULTIPLE->protectedCompositionHost==null&&playbackWork.captureJob==null&&!archiveCompositionStarting
            DecoderMode.SINGLE->tiles.size<=1 ||
                (singleDecoderScenePlayer?.installedArchiveAtlas?.let(::selectionMatchesInstalledAtlas)==true) ||
                (protectedRollingSceneActive&&protectedRollingScene?.descriptor?.let(::selectionMatchesInstalledAtlas)==true)
        }
        val sameMode=mode==decoderMode
        val failed=singleDecoderFailure!=null
        controls.dispatch(4, flags=(if(sameMode)1 else 0) or (if(exact)2 else 0) or
                (if(force)4 else 0) or (if(failed)8 else 0),
            fallback={ PlaybackControlEffectPolicy.decoder(sameMode,exact,force,failed) }) {
            applyDecoderMode(mode)
        }
    }

    private fun applyDecoderMode(mode:DecoderMode) {
        if (mode == DecoderMode.MULTIPLE) {
            stopProtectedCompositionPresentation()
            finishMultipleDecoderMode()
            return
        }
        val leader = leaderTile() ?: run { decoderMode = mode; return }
        if (tiles.size == 1) { decoderMode = mode; return }
        // Live/growing sources use the same validated rolling backend as
        // normal feed addition. Do not reject an otherwise eligible session
        // solely because the user entered single-decoder mode via Settings.
        if (tiles.any { it.contentId != leader.contentId }) {
            decoderMode = mode
            singleDecoderFailure = "Single decoder needs compatible feeds from one session."
            message = singleDecoderFailure
            applyVideoBudget()
            return
        }
        decoderMode = mode
        startArchiveSingleDecoderComposition(leader.contentId)
    }

    private var composedArchiveOriginMs: Long? = null
    private var composedArchiveFillingBuffer = false
    private var protectedCompositionBounds: Map<Tile, ProtectedTileBounds> = emptyMap()
    private data class ProtectedTileBounds(val x: Float, val y: Float, val w: Float, val h: Float, val z: Float)
    private val prefs = context.getSharedPreferences("f1mv", Context.MODE_PRIVATE)
    private val watchIo=java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task,"PitwallWatchPreferences").apply { isDaemon=true }
    }
    private val watchHistoryWriter=LatestPreferenceSnapshot<Map<Long,Seen>>(watchIo,{ snapshot ->
        JSONObject().apply {
            snapshot.forEach { (id,seen)->put(id.toString(),JSONArray(listOf(seen.at,seen.watchedMs,seen.finished))) }
        }.toString()
    },{encoded->prefs.edit().putString(PREF_HISTORY,encoded).apply()},
        {error->android.util.Log.w("PitwallWatch","History snapshot failed: ${error.javaClass.simpleName}")})
    private val watchRecentsWriter=LatestPreferenceSnapshot<List<SavedWatch>>(watchIo,{ SavedWatch.listToJson(it) },
        {encoded->prefs.edit().putString(PREF_RECENTS,encoded).remove(PREF_SAVED_WATCH).apply()},
        {error->android.util.Log.w("PitwallWatch","Recent snapshot failed: ${error.javaClass.simpleName}")})
    private fun flushWatchPreferences(retire:Boolean=false){
        watchHistoryWriter.flush(history.toMap(),retire)
        watchRecentsWriter.flush(recents.toList(),retire)
        if(retire)watchIo.shutdown()
    }


    // Video budget: only feeds you can see decode video, each at its tile's size, less as the phone heats up.

    private val power = context.getSystemService(android.os.PowerManager::class.java)
    // The same default singleton used by Media3 source players. Only a real
    // transfer callback establishes an estimate; never use its initial guess.
    private val compositionBandwidthMeter =
        androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(context)
    private val compositionConnectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
    private val compositionBandwidthEvidence = NetworkBandwidthEvidence<android.net.Network>()
    private val compositionNetworkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            if (compositionConnectivity?.activeNetwork == network)
                compositionBandwidthEvidence.observe(network, android.os.SystemClock.elapsedRealtime())
        }
        override fun onLost(network: android.net.Network) {
            compositionBandwidthEvidence.lost(network, android.os.SystemClock.elapsedRealtime())
        }
    }
    private var compositionNetworkRegistered = false
    private val compositionBandwidthListener = androidx.media3.exoplayer.upstream.BandwidthMeter.EventListener { elapsed, bytes, estimate ->
        compositionBandwidthEvidence.sample(compositionConnectivity?.activeNetwork,
            elapsed.toLong(), bytes, estimate, android.os.SystemClock.elapsedRealtime())
    }
    private fun compositionBandwidthBudget(qualities: List<VideoQuality>): Long? {
        val observation = compositionBandwidthEvidence.current(compositionConnectivity?.activeNetwork) ?: return null
        val budget = ComposedBandwidthPolicy.budget(qualities, observation.estimate,
            observation.atMs, android.os.SystemClock.elapsedRealtime(), playbackSpeed)
        if (budget != null) android.util.Log.i("GrandVisorSingleDecoder",
            "GC_AUTO_BANDWIDTH feeds=${qualities.size} budgetBps=$budget speed=$playbackSpeed preparationOnly=true")
        return budget
    }
    /** The phone's thermal status (PowerManager.THERMAL_STATUS_*). */
    var thermal by mutableIntStateOf(power?.currentThermalStatus ?: android.os.PowerManager.THERMAL_STATUS_NONE)
        private set
    private val archiveWorkThermalStatus: Int get() = VideoThermalBudget.archiveStatus(thermal, settings.thermalPlaybackAdaptation)
    val playbackThermalStatus: Int get() = VideoThermalBudget.effectiveStatus(thermal, settings.thermalPlaybackAdaptation)

    private val archiveTemperatureLane = kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1)
    private fun refreshArchiveTemperature() {
        // Serialize eviction and release. An older hot event must not win a
        // race with a newer OFF event. Read the policy when the work runs.
        scope.launch(archiveTemperatureLane) {
            finiteArchiveMetadataReuse.constrainMedia(
                playbackThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE)
        }
    }

    fun setThermalPlaybackAdaptation(enabled: Boolean) {
        settings.updateThermalPlaybackAdaptation(enabled)
        refreshArchiveTemperature()
        android.util.Log.i("PitwallThermal", "THERMAL_PLAYBACK_ADAPTATION generationNs=${VideoThermalBudget.policy.generationNs} enabled=$enabled actualStatus=$thermal effectiveStatus=$playbackThermalStatus")
        applyVideoBudget()
    }

    private val thermalListener = android.os.PowerManager.OnThermalStatusChangedListener { status ->
        val before = thermal
        thermal = status
        refreshArchiveTemperature()
        if (settings.thermalPlaybackAdaptation) VideoThermalBudget.transitionNotice(status, before)?.let { message = it }
        android.util.Log.i("PitwallThermal", "THERMAL_STATUS_CHANGE from=$before to=$status " +
            "multipleDecoderScale=${VideoThermalBudget.multipleDecoderScale(playbackThermalStatus)} " +
            "criticalMainOnly=${VideoThermalBudget.mainVideoOnly(playbackThermalStatus)} adaptationEnabled=${settings.thermalPlaybackAdaptation} " +
            "singleDecoderAtlasQualityUnchanged=true")
        applyVideoBudget()
    }

    init {
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        compositionBandwidthMeter.addEventListener(mainHandler, compositionBandwidthListener)
        compositionNetworkRegistered = runCatching {
            compositionConnectivity?.registerDefaultNetworkCallback(compositionNetworkCallback, mainHandler)
            compositionConnectivity != null
        }.getOrDefault(false)
        power?.addThermalStatusListener(context.mainExecutor, thermalListener)
        if (settings.thermalPlaybackAdaptation) VideoThermalBudget.startupNotice(thermal)?.let { message = it }
        // No periodic work while the catalogue has no playback owners.
        // Keep the established visibility/animation watchdog only while a
        // real viewer exists; explicit selection and thermal events still
        // apply the budget immediately.
        scope.launch {
            // This init block precedes tile-state construction.
            kotlinx.coroutines.yield()
            androidx.compose.runtime.snapshotFlow { tiles.isNotEmpty() }.collectLatest { active ->
                if (!active) { speedHeld=false; return@collectLatest }
                applyVideoBudget()
                while (true) { kotlinx.coroutines.delay(500); applyVideoBudget() }
            }
        }
    }

    fun close() {
        // Terminal only: a partially failed stopAll must not strand registered
        // staged feeds, radio, native observers, platform listeners or updater.
        val cleanup=app.grandvisor.tiled.ArchiveRetirementSteps()
        catalogueClosed=true
        cleanup.run { cancelDeferredModeRestore() }
        cleanup.run { cancelDeferredRouteRestore() }
        cleanup.run { updateRustMapPose(false) }
        cleanup.run { archivePreparationOwner.close() }
        cleanup.run { bindOrdinaryReplay(false) }
        cleanup.run { updateRustSelectionShadow(false) }
        cleanup.run { updateRustArchiveSchedulerShadow(false) }
        cleanup.run { updateRustArchiveCacheCandidate(false) }
        cleanup.run { updateRustArchiveLaneCandidate(false) }
        cleanup.run { invalidateCatalogue() }
        cleanup.run { flushWatchPreferences(retire=true) }
        cleanup.run { playbackWork.cancelOffer() }
        cleanup.run { timingWork.close() }
        cleanup.run { playbackWork.cancelControlSeek() }
        cleanup.run { playbackWork.cancelRetry() }
        cleanup.run { stopCasting(false) }
        cleanup.run { stopLocalDiscovery() }
        cleanup.run { googleCastRemoteClient?.unregisterCallback(googleRemoteCallback) }
        cleanup.run { stopProtectedCompositionPresentation(restorePlayer = false) }
        cleanup.run { playbackWork.cancelCapture() }
        cleanup.run { finiteArchiveMetadataReuse.clear() }
        // release() removes successful owners from the live registry. Take a
        // snapshot and preserve failures rather than mutating it while iterating.
        val owners=(playbackOwners.toList()+tiles.map{it.feed}).distinct()
        owners.filterNot{it.terminalPlayerReleased}.forEach { owner -> cleanup.run { owner.release() } }
        cleanup.run { tiles.clear() }
        cleanup.run { retireRadioPlayer() }
        cleanup.run { compositionBandwidthMeter.removeEventListener(compositionBandwidthListener) }
        if (compositionNetworkRegistered) {
            cleanup.run { compositionConnectivity?.unregisterNetworkCallback(compositionNetworkCallback) }
            compositionNetworkRegistered = false
        }
        cleanup.run { compositionBandwidthEvidence.clear() }
        cleanup.run { power?.removeThermalStatusListener(thermalListener) }
        cleanup.run { updater.close() }
        cleanup.finish()
    }

    /**
     * Video only for feeds that can be seen: not while browsing, not behind a full-screen feed,
     * not tucked away in laptop mode or hidden in the pop-out, not off the canvas or entirely
     * under another feed. Hidden ones keep playing their sound and stay in sync, so they come
     * back at the right moment (after a moment's buffering). Each visible feed asks for the size
     * of its tile; warm phones get less (3/4 size when hot, half when hotter), and a phone near
     * its limit shows video in the main feed only.
     */
    fun applyVideoBudget() {
        selectionTrace?.takeIf { trace -> trace.needsWindowIdentities && tiles.all { it.contentId == trace.contentId } }?.let { trace ->
            trace.bindWindowIdentities(tiles.associate { it.id to it.feed.sourceStream.profileLabel })
        }
        // Only changes Media3's text track selector when preference/owner changed.
        // Explicitly preserve the video decoder budget in every rendering mode.
        applyCaptionPreference()
        // The active finite archive owner also serves the local Cast relay.
        // Restrict only speculative work; never change its chosen rendition.
        protectedCompositionHost?.feed?.updateArchiveThermalStatus(archiveWorkThermalStatus)
        if (castPlaybackHandedOff) {
            tiles.forEach { it.feed.suspendForRemotePlayback(true) }
            return
        }
        if ((compositionReleaseGateOwner != null && compositionReleaseGateOwner === playbackWork.capture) ||
            (reservedArchiveStartupOwner != null && reservedArchiveStartupOwner === playbackWork.capture)) {
            tiles.forEach{it.feed.setProtectedCompositionVideoRole(false,it.w.toInt().coerceAtLeast(1),it.h.toInt().coerceAtLeast(1))}
            return
        }
        if (directAvcRoute()) {
            val programme = avcProgramme()
            singleDecoderFallbackTileId = programme.id
            val transferring = avcHandoff.phase == AvcHandoffEvidence.Phase.HANDOFF ||
                avcHandoff.phase == AvcHandoffEvidence.Phase.SINGLE_ACTIVE
            tiles.forEach { tile ->
                tile.coolingOff = false
                tile.heldForDecoder = false
                tile.heldForSpeed = false
                val primary = tile === programme
                tile.feed.setProtectedCompositionVideoRole(primary && !transferring,
                    tile.w.toInt().coerceAtLeast(1), tile.h.toInt().coerceAtLeast(1))
                tile.feed.setAudible(primary)
                if (primary && mutedAll) tile.feed.playerOrNull?.volume = 0f
                tile.feed.playerOrNull?.playWhenReady = primary && playing
            }
            return
        }
        val localPreference = playbackDecoderPreference
        if (singleDecoderSceneActive || singleDecoderVideoRole(localPreference, tiles.size, false, browsing) != null) {
            // A failed/slow archive preflight must not turn a working source into a black
            // screen. The fallback is exactly one native video decoder, never all feeds.
            val owner = protectedCompositionHost ?: tiles.firstOrNull { it.id == singleDecoderFallbackTileId }
            tiles.forEach { tile ->
                tile.coolingOff = false; tile.heldForDecoder = false; tile.heldForSpeed = false
                val enabled = if (singleDecoderSceneActive) tile === owner && !browsing
                    else singleDecoderVideoRole(localPreference, tiles.size, tile === owner, browsing) == true
                tile.feed.setProtectedCompositionVideoRole(enabled,
                    canvasW.toInt().coerceAtLeast(1), canvasH.toInt().coerceAtLeast(1))
            }
            return
        }
        if (localPreference != settings.decoderMode) tiles.forEach { it.feed.clearProtectedCompositionVideoRole() }
        if (tiles.isEmpty()) {
            speedHeld = false
            return
        }
        // A speed this phone already struggled with, with this many feeds: straight to one picture.
        if (!speedHeld && playbackSpeed > 1f && tiles.size > 1 && strainMonitor.wasStrainedAt(tiles.size, playbackSpeed)) {
            speedHeld = true
            message = "Only the main feed's picture plays at ${speedLabel(playbackSpeed)} on this device, to keep it smooth. Back to 1× brings the rest back."
        }
        val shown = if (inPip) pipTile() else null
        val main = protectedCompositionHost ?: tiles.firstOrNull { it.id == bigTileId } ?: tiles.firstOrNull { it.audible } ?: tiles.maxByOrNull { it.w }
        val scale = VideoThermalBudget.multipleDecoderScale(playbackThermalStatus)
        val visibleTiles = tiles.filter { tile ->
            if (tile.protectedCompositionHidden) return@filter false
            when {
                browsing -> false
                inPip -> tile === shown
                laptopActive -> tile.id == bigTileId || tiles.size == 1
                focusTileId != null -> tile.id == focusTileId
                else -> onCanvas(tile) && tiles.none { it !== tile && it.z > tile.z && covers(it, tile) }
            }
        }
        // On TV, the codec's advertised instance count is an upper bound, not a guarantee. Keep
        // one instance in reserve and allocate the remaining slots to the main/audible feeds first.
        val decoderSlots = videoDecoderBudget(clearAvc = localPreference != settings.decoderMode)
        val decoderEligible = if (isTv) {
            visibleTiles.sortedWith(
                compareBy<Tile> { if (it === main) 0 else if (it.audible) 1 else if (it.channel.isDefault) 2 else 3 }
                    .thenByDescending { it.z }
            ).take(decoderSlots).toSet()
        } else visibleTiles.toSet()

        tiles.forEach { tile ->
            val visible = tile in visibleTiles
            // Laptop mode: the feed that was up top before the one there now keeps its picture
            // going out of sight, ready to return instantly. TV never takes this hidden slot.
            val warm = !visible && !browsing && !inPip && laptopActive && tile.id == previousTopId &&
                playbackThermalStatus < android.os.PowerManager.THERMAL_STATUS_MODERATE && !speedHeld
            if (warm) {
                tile.coolingOff = false
                tile.heldForDecoder = false
                tile.feed.keepVideo()
                return@forEach
            }
            val overDecoderBudget = isTv && visible && tile !in decoderEligible
            val hot = VideoThermalBudget.mainVideoOnly(playbackThermalStatus) && tile !== main
            val held = speedHeld && !inPip && tile !== main
            tile.coolingOff = visible && hot
            tile.heldForSpeed = visible && held && !hot
            tile.heldForDecoder = overDecoderBudget
            val cooling = hot || held || overDecoderBudget
            // The pop-out stays on the rendition it has, ready for coming back.
            if (inPip && visible && !cooling) {
                tile.feed.keepVideo()
                return@forEach
            }
            tile.feed.setVideo(visible && !cooling, (tile.w * scale).toInt(), (tile.h * scale).toInt())
        }
        val pictures = tiles.filter { it.feed.showingVideo }
        pictures.zip(bandwidthShares(pictures.map { it.w * it.h })).forEach { (tile, share) ->
            tile.feed.setBandwidthShare(share)
        }
    }

    /** In laptop mode, the feed that was up top before the one there now. */
    private var previousTopId: Int? = null

    private fun onCanvas(t: Tile) =
        canvasW <= 0f || (t.x < canvasW && t.x + t.w > 0f && t.y < canvasH && t.y + t.h > 0f)

    private fun covers(a: Tile, b: Tile) =
        a.x <= b.x && a.y <= b.y && a.x + a.w >= b.x + b.w && a.y + a.h >= b.y + b.h
    val updater = Updater(context, scope)
    private var cachedDecoderPool: TvDecoderPool? = null
    private var cachedDecoderBudget = 1

    private fun videoDecoderBudget(clearAvc: Boolean): Int {
        if (!isTv) return 4
        // Base the query on the DRM level actually active in this session. If the TV
        // refuses L3, the players fall back to L1 and the budget must switch to secure codecs.
        val softwareDrm = tiles.isNotEmpty() && tiles.all { it.feed.usesSoftwareDrm }
        val effectiveMode = if (tiles.isEmpty()) settings.softwareDrm else softwareDrm
        val pool = TvDecoderPool.select(clearAvc, effectiveMode)
        if (cachedDecoderPool != pool) {
            cachedDecoderPool = pool
            cachedDecoderBudget = queryVideoDecoderBudget(pool)
            android.util.Log.i(
                "GrandVisorVideoBudget",
                "TV $pool decoder budget=$cachedDecoderBudget, actualSoftwareDrm=$effectiveMode",
            )
        }
        return cachedDecoderBudget
    }

    var auth by mutableStateOf(AuthState.CHECKING)
        private set
    var tier by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var pastedToken by mutableStateOf("")

    // Browse.

    val backStack = mutableStateListOf<Screen>(Screen.Home)
    val screen get() = backStack.last()
    val season = Calendar.getInstance().get(Calendar.YEAR)
    val weekends = mutableStateListOf<WeekendInfo>()
    val liveNow = mutableStateListOf<CatalogItem>()
    val weekendContent = mutableStateMapOf<String, WeekendContent>()
    var homeError by mutableStateOf<String?>(null)
        private set
    var picker by mutableStateOf<FeedPicker?>(null)
        private set
    private val pickerWarmupEpoch = java.util.concurrent.atomic.AtomicLong()
    private val pickerWarmupLane = Mutex()
    private var pickerWarmupJob: Job? = null
    private var pickerWarmupCandidate: Channel? = null
    private var pickerWarmupAttempts = 0
    private enum class PickerWarmOutcome { PENDING, STORED, DECLINED, TIMEOUT, FAILED, CANCELLED }
    private data class PickerMetadataWarm(
        val contentId:Long,val channel:Channel,val label:String,val uri:String,
        val height:Int,val positionMs:Long,val epoch:Long,val trial:PlanRProduction.Trial?,val job:Job,
        val feedCount:Int,val outcome:java.util.concurrent.atomic.AtomicReference<PickerWarmOutcome>,
        val receipt:app.grandvisor.tiled.FiniteArchiveMetadataReuse.WarmReceipt,
        val network:DefaultNetworkEpochReducer.Snapshot,
        @Volatile var upcoming: app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow?,
        val progress: app.grandvisor.tiled.F1HlsFeedCapture.WarmProgress,
    )
    private data class PickerWarmConsumption(val epoch:Long,
        val receipt:app.grandvisor.tiled.FiniteArchiveMetadataReuse.WarmReceipt,
        val upcoming: app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow?)
    private var pickerMetadataWarm:PickerMetadataWarm?=null
    private var promotedPickerWarm:PickerMetadataWarm?=null
    private val promotedPickerEpoch=java.util.concurrent.atomic.AtomicLong(-1L)
    private fun retirePromotedPickerWarm(){
        promotedPickerEpoch.set(-1L)
        promotedPickerWarm?.receipt?.retireReads()
        promotedPickerWarm?.job?.cancel()
        promotedPickerWarm=null
    }
    private fun pickerWarmStillOwned(epoch:Long)=pickerWarmupEpoch.get()==epoch || promotedPickerEpoch.get()==epoch

    /** Only the explicit direct-source profile uses this owner. No alternate
     * PLAY, archive preparation, sample or decoder before the user's commit. */
    private class DirectPickerPreload(
        val channel: Channel, val stream: PlayInfo,
        private var feed: FeedPlayer?, private val reservation: AutoCloseable,
        private val expires: Long, private val current: () -> Boolean,
    ) : AutoCloseable {
        fun valid(): Boolean = feed != null && android.os.SystemClock.elapsedRealtime() < expires && current()
        fun take(expected: PlayInfo, positionMs: Long): FeedPlayer? {
            val staged = feed?.takeIf { valid() && stream == expected && it.directPreloadReady } ?: return null
            if (!staged.activateDirectPreload(positionMs)) return null
            feed = null
            reservation.close()
            return staged
        }
        override fun close() {
            val staged = feed ?: return
            feed = null
            try { staged.release() } finally { reservation.close() }
        }
    }
    private var directPickerPreload: DirectPickerPreload? = null
    /** Home's scroll position and each row's, kept while pages come and go. */
    val homeList = LazyListState()
    private val rowStates = mutableMapOf<String, LazyListState>()

    fun rowState(key: String) = rowStates.getOrPut(key) { LazyListState() }

    /** True while browsing on top of feeds that keep playing. */
    var browsing by mutableStateOf(false)

    /** Every content's channel list, for switching a tile's feed later. */
    private val channelsByContent = mutableMapOf<Long, List<Channel>>()
    private val sessionRefs = mutableMapOf<Long, SessionRef>()
    /** Catalog session starts are retained when Media3 on a TV exposes no HLS/DASH program clock. */
    private val catalogStartTimes = mutableMapOf<Long, Long>()
    /** Catalog-confirmed live sessions can use live timing before the video timeline is ready. */
    private val knownLiveContentIds = mutableSetOf<Long>()
    /** Catalog-confirmed replays use the archive without waiting for a device-specific player clock. */
    private val knownArchiveContentIds = mutableSetOf<Long>()
    /** Once F1 moves the live timing socket to the next session, the old session uses its archive. */
    private val completedLiveTimingContentIds = mutableSetOf<Long>()
    /** Session titles by content ID, for the viewer's header and its feed sheet. */
    private val titles = mutableMapOf<Long, String>()
    /** Session artwork by content ID, for the Continue watching card. */
    private val images = mutableMapOf<Long, String?>()

    /**
     * The last few sessions watched, newest first, each with where it left off. From storage, so
     * they survive a crash or a force-close. Shown on home as Continue watching. Before 0.16 only
     * one was kept; that one seeds the list.
     */
    val recents = mutableStateListOf<SavedWatch>().apply {
        addAll(
            prefs.getString(PREF_RECENTS, null)?.let(SavedWatch::listFromJson)
                ?: listOfNotNull(SavedWatch.fromJson(prefs.getString(PREF_SAVED_WATCH, null)))
        )
    }
    /** A resume in progress: applied once its feeds are on screen. */
    private var pendingResume: SavedWatch? = null
    private var saveTicks = 0

    /** The title of what the leading tile is playing. */
    val playingTitle get() = leaderTile()?.let { titles[it.contentId] }.orEmpty()

    // Viewer.

    val tiles = mutableStateListOf<Tile>()
    var layoutMode by mutableStateOf(LayoutMode.FEATURED)
        private set
    /** Bumped to ask the canvas to lay the tiles out again. */
    var layoutRequest by mutableIntStateOf(0)
        private set
    private var layoutDone = 0
    private var topZ = 0f
    private var nextTileId = 0
    /** The tile whose menu is open, if any. */
    var tileMenu by mutableStateOf<Tile?>(null)
        private set
    /** The feed in the big slot of the main + strip layout; double-tap changes it. */
    // State, so what depends on which feed is up top in laptop mode (the way back) redraws.
    private var bigTileId by mutableStateOf<Int?>(null)
    /** After a swap, the tile offering its audio for a few seconds. */
    var audioHint by mutableStateOf<Tile?>(null)
        private set
    /** Bumped on each new offer, to restart its fade timer. */
    var audioHintCount by mutableIntStateOf(0)
        private set
    var audioSheetOpen by mutableStateOf(false)
    var mapSheetOpen by mutableStateOf(false)
    var layoutSheetOpen by mutableStateOf(false)
    /**
     * Moving and resizing tiles (and the map) only while unlocked from the top bar, so a stray
     * touch while watching can't knock the layout around.
     */
    var arranging by mutableStateOf(false)
        private set
    /** While arranging: magnetic edges and no overlaps unless pushed hard (Snap), or Free. */
    var snapMode by mutableStateOf(prefs.getBoolean(PREF_SNAP, true))
        private set
    /** Auto resize is independent of edge snapping. Existing saved layouts opt in. */
    var autoResize by mutableStateOf(prefs.getBoolean(PREF_AUTO_RESIZE,
        !prefs.contains(PREF_DEFAULT_LAYOUT) && !prefs.contains(PREF_NAMED_LAYOUTS) && !prefs.contains(PREF_SNAP))
        .also { if (!prefs.contains(PREF_AUTO_RESIZE)) prefs.edit().putBoolean(PREF_AUTO_RESIZE, it).apply() })
        private set
    /** True once feeds have been moved by hand (or put back from a saved session). */
    private var handPlaced by mutableStateOf(false)
    internal val automaticSingleFeedLayout: Boolean
        get() = (tiles.size == 1 || presentedSurvivor(singleDecoderScenePlayer?.installedArchiveAtlas) != null) && !handPlaced && pendingNamedLayout == null &&
            (layoutMode != LayoutMode.CUSTOM || savedLayout(1)?.fits(canvasW, canvasH) != true)
    /** What a fresh stream starts in; Save layout makes it the custom one. */
    private var defaultLayoutMode =
        prefs.getString(PREF_DEFAULT_LAYOUT, null)?.let { runCatching { LayoutMode.valueOf(it) }.getOrNull() } ?: LayoutMode.FEATURED
    /** The TV preset starts the map in its right-hand slot once, then preserves D-pad moves. */
    private var tvLayoutMapNeedsDefault =
        defaultLayoutMode == LayoutMode.TV && prefs.getString(PREF_MAP_PANEL, null).isNullOrBlank()
    /** A resumed session's feed boxes by channel, applied at its first layout. */
    private var resumeLayout: Pair<Map<Int, FloatArray>, SavedLayout>? = null
    /** Named presets are stored in the settings backup domain, never with F1 credentials. */
    internal var namedLayouts by mutableStateOf(
        NamedLayoutPresets.parse(prefs.getString(PREF_NAMED_LAYOUTS, null))
    )
        private set
    var defaultNamedLayoutId by mutableStateOf(prefs.getString(PREF_NAMED_DEFAULT, null))
        private set
    var activeNamedLayoutId by mutableStateOf<String?>(null)
        private set
    private var pendingNamedLayout: NamedLayoutPreset? = null
    /** Every feed silenced at once; the audio choice is kept for when it's turned back on. */
    var mutedAll by mutableStateOf(false)
        private set
    /** The feed the next car tapped on the map replaces, after it was tapped. */
    var targetTile by mutableStateOf<Tile?>(null)
        private set
    /** Bumped on each new target, to restart its glow timer. */
    var targetCount by mutableIntStateOf(0)
        private set

    fun toggleArranging() {
        arranging = !arranging
        message = if (arranging) {
            if (isTv) "Select a feed Move or Resize handle, press OK, use the arrows, then press OK to finish."
            else if (snapMode) "Drag to move; edges snap. Push hard to overlap. Pinch or use the corner to resize. Tap the lock when done."
            else "Drag to move, pinch or use the corner to resize. Tap the lock when done."
        } else null
        if (!arranging) {
            endArrange()
            storeMapPanel()
            storeTowerPanel()
        }
        showChrome()
    }

    // Shared playback controls, driven by the leading tile.
    var chromeVisible by mutableStateOf(true)
    /** Bumped on every interaction with the viewer; the chrome hides a few seconds after. */
    var chromeTouch by mutableIntStateOf(0)
        private set
    var playing by mutableStateOf(true)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set
    var isLive by mutableStateOf(false)
        private set

    // Track map, from F1's timing archive.
    var timing by mutableStateOf<SessionTiming?>(null)
        private set
    var mapStatus by mutableStateOf<String?>(null)
        private set
    /** Recent timing/map diagnostics shown in the TV overlay while data is resolving. */
    var timingDiagnostics by mutableStateOf<List<String>>(emptyList())
        private set
    private var timingDiagnosticStartedAtMs = 0L

    private var previousAvcInventory: String? = null

    private fun avcInventory(): String? {
        if (ordinaryAvcArchive == null || tiles.size !in 2..MAX_FEEDS || !matchesOrdinaryAvcArchive()) return null
        val lanes = tiles.map { tile ->
            val feed = tile.feed
            if (feed.sourceStream.licenseUrl != null || feed.hasLoadedDrmKeys) return null
            val player = feed.playerOrNull ?: return null
            AvcTrackInventory.read(tile.channel.channelId, player.videoFormat, player.currentTracks)
        }
        val timing = AvcSampleWindow.describe(tiles.map { it.feed.avcSyncWindows })
        val playlists = tiles.map {
            (it.feed.playerOrNull?.currentManifest as? androidx.media3.exoplayer.hls.HlsManifest)?.mediaPlaylist
        }
        val position = tiles.first().feed.playerOrNull?.currentPosition ?: return null
        val window = app.grandvisor.tiled.AvcArchiveWindow.locate(playlists,
            if (position in 0..Long.MAX_VALUE / 1000) position * 1000 else -1)
        return "content=${tiles.first().contentId} ${AvcTrackInventory.describe(lanes)} $timing ${window.summary()}"
    }

    internal fun logPlaybackSample() {
        if (tiles.isEmpty()) return
        android.util.Log.i("PitwallPlayback", "event=scene uptimeMs=${android.os.SystemClock.elapsedRealtime()} " +
            "content=${leaderTile()?.contentId} feeds=${tiles.size} layout=${layoutMode.name} " +
            "tower=$towerOpen map=${mapMode.name} cast=$castingActive handoff=$castPlaybackHandedOff " +
            "positionMs=$castFramePositionMs")
        tiles.forEach { it.feed.logPlaybackSample() }
        val inventory = avcInventory()
        if (inventory != null && inventory != previousAvcInventory)
            android.util.Log.i("PitwallPlayback", "event=avcTrackInventory $inventory")
        previousAvcInventory = inventory
    }

    private var replayClockKey: String? = null
    private var replayClockBaseMs: Long? = null
    private val replayTransitionClock = ReplayTransitionClock()
    // Main owns epoch changes; IO readers observe the scalar only. A normal
    // advancing media clock does not create a new preview generation.
    private val replayPreviewGeneration = java.util.concurrent.atomic.AtomicLong()
    internal var hudClockEpoch by mutableLongStateOf(0L)
        private set
    private fun advanceHudClockEpoch(){hudClockEpoch=replayPreviewGeneration.incrementAndGet()}
    private fun invalidateReplayPreviewWork() {
        advanceHudClockEpoch()
        replayPreviewWrite?.cancel()
        replayPreviewWrite = null
        replayPreviewContent = null
        replayPreviewPosition = null
        replayPreviewSavedCoverage = 0
    }

    private data class ReplayIdentityMemo(val contentId:Long,val ref:SessionRef,val channelId:Int?,
        val streamType:String,val platform:String,val playerType:String,val key:String)
    private var replayIdentityMemo:ReplayIdentityMemo?=null
    private fun replayClockIdentity(tile: Tile): String? {
        val feed = tile.feed
        val stream = feed.sourceStream
        val ref = sessionRefs[tile.contentId] ?: return null
        if (castPlaybackHandedOff || tile.contentId != timingContentId ||
            timing?.live == true || feed.player.isCurrentMediaItemLive
        ) return null
        val channelId=tile.channel.channelId
        replayIdentityMemo?.let { memo ->
            if(memo.contentId==tile.contentId && memo.ref===ref && memo.channelId==channelId &&
                memo.streamType==stream.streamType && memo.platform==stream.requestedPlatform && memo.playerType==stream.playerType)
                return memo.key
        }
        val key="replayClock/${tile.contentId}/${ref.year}/${ref.sessionKey}/$channelId/" +
            "${stream.streamType}/${stream.requestedPlatform}/${stream.playerType}"
        replayIdentityMemo=ReplayIdentityMemo(tile.contentId,ref,channelId,stream.streamType,stream.requestedPlatform,stream.playerType,key)
        return key
    }

    // Do not persist an inferred composed-route clock to a source-feed cache.
    private fun replayClockKey(tile: Tile): String? =
        if (tile.feed.isArchiveVodPlayback) null else replayClockIdentity(tile)

    private fun replayPlayhead(contentId: Long, savedPosition: Long?): ReplayPlayhead {
        val tile = leaderTile()?.takeIf { it.contentId == contentId }
            ?: return ReplayPlayhead(savedPosition ?: 0L, null, mapOffsetMs,
                previewGeneration = replayPreviewGeneration.get())
        val position = castFramePositionMs
        val base = if (castPlaybackHandedOff) remoteWallClockBaseMs ?: castSourceWallClockBaseMs
            else tile.feed.windowStartMs()
        val key = replayClockKey(tile)
        if (key != null && key != replayClockKey) {
            replayClockKey = key
            replayClockBaseMs = prefs.getString(key, null)?.let { ReplayClockAnchor.read(it) }?.baseMs
        }
        if (key != null && base != null && base > 0 && base != replayClockBaseMs) {
            replayClockBaseMs?.let {
                recordTimingDiagnostic("Replay clock corrected deltaMs=${base - it}")
            }
            replayClockBaseMs = base
            prefs.edit().putString(key, ReplayClockAnchor(base, System.currentTimeMillis()).encode()).apply()
        }
        val cached = if (key != null) replayClockBaseMs else null
        // Same content/session/channel/delivery time axis survives a renderer or
        // player rebuild. Only an actually observed positive base seeds this
        // transient anchor, not an archive estimate or a cached preference.
        val transition = replayTransitionClock.resolve(replayClockIdentity(tile), base)
        val resolved = base ?: transition ?: cached
        return ReplayPlayhead(position, resolved?.plus(position), mapOffsetMs, base == null && resolved != null,
            replayPreviewGeneration.get())
    }

    private inline fun <T> traceTimingWork(name:String,work:()->T):T {
        if(!android.os.Trace.isEnabled())return work()
        android.os.Trace.beginSection(name)
        try{return work()}finally{android.os.Trace.endSection()}
    }

    private fun recordTimingDiagnostic(message: String, reset: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (reset || timingDiagnosticStartedAtMs == 0L) {
            timingDiagnosticStartedAtMs = now
            timingDiagnostics = emptyList()
        }
        val elapsed = ((now - timingDiagnosticStartedAtMs).coerceAtLeast(0L) / 1000.0)
        val entry = "%05.1fs  %s".format(java.util.Locale.US, elapsed, message)
        if (timing?.outline?.size?.let { it >= 8 } != true) {
            timingDiagnostics = (timingDiagnostics + entry).takeLast(8)
        }
        android.util.Log.i("GrandVisorTiming", "$entry trace=$timingDiagnosticStartedAtMs elapsedMs=${now - timingDiagnosticStartedAtMs}")
    }

    /** Live decoder status for the TV overlay; no codec capability query is repeated here. */
    val tvDecoderDiagnostic: String
        get() = if (!isTv) "Decoder diagnostics: phone" else {
            val visible = tiles.count { it.feed.showingVideo }
            val held = tiles.count { it.heldForDecoder }
            "TV decoder budget $cachedDecoderBudget · video $visible/${tiles.size} · held $held · " +
                lastVideoDecoderDiagnostic.take(150)
        }
    /** Edge by default; the last style picked is remembered. */
    var mapMode by mutableStateOf(savedMapMode())
        private set

    /** The driver the pit circle shows a stop for and measures gaps to; null for none. */
    var pitDriver by mutableStateOf<String?>(null)
    /** The pit circle's gaps: to the leader, or (false) to the car ahead on track. */
    var pitGapsToLeader by mutableStateOf(false)
    /** The pit circle runs the other way round from the circuit. */
    var pitCircleFlipped by mutableStateOf(false)

    /** What a stop cost last time it was measured at this circuit, for before anyone's stopped. */
    fun savedPitLoss(circuitKey: Int?): Long? =
        circuitKey?.let { key -> prefs.getLong(PREF_PIT_LOSS + key, 0L).takeIf { it > 0L } }

    fun rememberPitLoss(circuitKey: Int?, lossMs: Long) {
        val key = circuitKey ?: return
        if (prefs.getLong(PREF_PIT_LOSS + key, 0L) != lossMs) prefs.edit().putLong(PREF_PIT_LOSS + key, lossMs).apply()
    }

    private fun savedMapMode() =
        prefs.getString(PREF_MAP_MODE, null)?.let { runCatching { MapMode.valueOf(it) }.getOrNull() } ?: MapMode.EDGE

    /** Videos that aren't sessions (press conferences, shows, highlights): they start with the map off. */
    private val notSessions = mutableSetOf<Long>()
    val mapPanel = MapPanel()
    /** The track map's window in laptop mode, below the hinge; placed and remembered on its own. */
    val laptopMapPanel = MapPanel()
    /** The map window on screen now. */
    private val logoMapPanel = MapPanel()
    val tvLandscapeLayout get() = layoutMode == LayoutMode.TV && !laptopActive && canvasW > canvasH
    private fun towerColumnFor(width: Float, height: Float): Boolean = towerOpen && !laptopActive && width > height &&
        (layoutMode == LayoutMode.TV || layoutMode.isF1Style || snapMode && (!mapMode.inWindow || !mapReserve || trackLogoAnchored))
    internal val towerColumnActive get() = towerColumnFor(canvasW, canvasH)
    val trackLogoAnchored get() = !laptopActive && mapMode == MapMode.TRACK &&
        (layoutMode == LayoutMode.FEATURED || layoutMode == LayoutMode.GRID || tvLandscapeLayout ||
            layoutMode.isF1Style && !layoutMode.usesMapSlot)
    val activeMapPanel get() = when {
        laptopActive -> laptopMapPanel
        trackLogoAnchored -> logoMapPanel
        else -> mapPanel
    }
    var mapOpacity by mutableFloatStateOf(0.9f)
        private set
    /** Driver marker radius in dp; smaller defaults keep a crowded circuit readable. */
    var mapDotSizeDp by mutableFloatStateOf(prefs.getFloat(PREF_MAP_DOT_SIZE, 5f))
        private set
    /** Three-letter driver abbreviation size in sp. */
    var mapLabelSizeSp by mutableFloatStateOf(prefs.getFloat(PREF_MAP_LABEL_SIZE, 8f))
        private set
    /** Keeps the map still while the feeds under it are arranged. */
    var mapLocked by mutableStateOf(prefs.getBoolean(PREF_MAP_LOCKED, false))
        private set
    /** Feeds make room for the track map instead of lying under it. */
    var mapReserve by mutableStateOf(prefs.getBoolean(PREF_MAP_RESERVE, false))
        private set
    /** How the reserved map and timing tower share the space beside the video. */
    var overlayLayoutMode by mutableStateOf(
        prefs.getString(PREF_OVERLAY_LAYOUT, null)?.let { runCatching { OverlayLayoutMode.valueOf(it) }.getOrNull() }
            ?: OverlayLayoutMode.DOCKED
    )
        private set
    /** The screen regions currently assigned to the combined video/map/tower layout. */
    var combinedOverlayPlan by mutableStateOf<CombinedOverlayPlan?>(null)
        private set
    val combinedOverlaysDocked get() = combinedOverlayPlan?.floating == false
    val combinedOverlaysFloating get() = combinedOverlayPlan?.floating == true
    /**
     * Correction between the picture and the map, in ms. F1 stamps video a few seconds later
     * than timing (about -7 s on the 2026 Japanese GP replay). The last value set is remembered.
     */
    var mapOffsetMs by mutableLongStateOf(prefs.getLong(PREF_MAP_OFFSET, DEFAULT_MAP_OFFSET_MS))
        private set
    /** True when the stream has no clock and the map's time is a guess the user lines up. */
    var mapClockEstimated by mutableStateOf(false)
        private set
    private val timingContentId get() = timingWork.contentId
    // The coordinator creates a distinct owner even when the same content is reopened.
    internal val timingOverlayOwner get() = timingWork.sessionOwner

    /** Play sessions by content ID. Every tile of a content shares one. */
    private val playOfferMutex get() = playbackWork.offerMutex
    private val playOfferEpoch = PlayOfferEpoch()
    private val sharedArchiveMiss = ArchiveOfferHint()
    internal val manualCameraOrder = PlanA401.ManualOrder()
    private val loginEpoch = PlayOfferEpoch()

    private fun invalidatePlayOffers() {
        playOfferEpoch.invalidate()
        manualCameraOrder.clear()
        sharedArchiveMiss.clear()
        avcDeclined = emptyList()
        ordinaryAvcArchive = null
        sessions.clear()
        singleSessionOnly.clear()
    }
    private val sessions = mutableMapOf<Long, MultiPlay>()
    /** Contents whose multiview session F1 refused; their feeds use one session each. */
    private val singleSessionOnly = mutableSetOf<Long>()

    // Sign-in.

    fun restore() {
        val token = TokenStore.load(context)
        if (token == null) {
            auth = AuthState.SIGNED_OUT
            loadHome()
        } else signIn(token)
    }

    // Only a controller which has supplied a real window may authorize
    // private clear presentation. Retain that decision when it detaches;
    // actual clear archive/decoder eligibility is rechecked at every start.
    private val controllerSecurity = ControllerSecurityOwner()
    internal fun attachControllerSecurity(secure: () -> Boolean) = controllerSecurity.attach(secure)
    internal fun detachControllerSecurity() = controllerSecurity.detach()
    internal fun retainForCast(): Boolean = castingActive || castControllerOnly || castBusy

    /** Clear offline lifecycle instrumentation only. There is no media item,
     * entitlement, licence URL or F1 authentication in this fixture.
     * The real Cast protocol and lifecycle are not replaced. */
    internal fun installOfflineCastProof(tile: Tile): app.grandvisor.cast.CastResourceCoordinator {
        check(BuildConfig.DEBUG && tiles.isEmpty() && !retainForCast() &&
            tile.feed.sourceStream.url == "https://offline.invalid/hud.mpd" &&
            tile.feed.sourceStream.licenseUrl == null && tile.feed.player.mediaItemCount == 0)
        canvasW = 640f; canvasH = 360f
        tile.x = 0f; tile.y = 0f; tile.w = 640f; tile.h = 360f
        tiles.add(tile)
        knownLiveContentIds.add(tile.contentId)
        towerOpen = false; mapMode = MapMode.OFF
        return castResources
    }

    fun startLogin() = openLogin()

    private var loginJob: kotlinx.coroutines.Job? = null
    private var retryToken: String? = null
    var canRetryLogin by mutableStateOf(false)
        private set

    fun onLoginFinished() {
        val token = LoginCookie.readToken()
        if (token == null) message = "F1 TV didn't return a session. Please sign in again."
        else signIn(token)
    }

    fun retryLogin() {
        if (!busy && canRetryLogin) retryToken?.let(::signIn)
    }

    fun cancelLogin() {
        if (auth != AuthState.CHECKING) return
        loginEpoch.invalidate()
        loginJob?.cancel()
        loginJob = null
        auth = AuthState.SIGNED_OUT
        canRetryLogin = retryToken != null
        busy = runningTasks > 0
    }

    fun usePastedToken() {
        val token = pastedToken.trim()
        if (token.isEmpty()) return
        pastedToken = ""
        signIn(token)
    }

    private fun signIn(token: String) {
        loginEpoch.invalidate()
        loginJob?.cancel()
        retryToken = token
        canRetryLogin = false
        message = null
        val loginTicket = loginEpoch.ticket()
        playbackWork.cancelOffer()
        invalidatePlayOffers()
        auth = AuthState.CHECKING
        invalidateCatalogue(clearPublished=true)
        // Do not mutate the API owner of a running request. Publish only the
        // latest successfully authenticated owner, even if a prior login drains late.
        val loginOwner = F1TvApi(userAgent, chromeMajor).apply { platform = settings.platform }
        rollingRouteHint.clear()
        cancelPickerWarmup()
        PlanRMediaTransport.authorizationChanged()
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { PlanRMediaTransport.refreshScope() }
        loginJob = scope.launch {
            busy = true
            try {
                val recovery = LoginRecovery(report = { stage, attempt, status, retry ->
                    if (DiagnosticLogs.recording) android.util.Log.i("PitwallAuth",
                        "LOGIN stage=$stage attempt=$attempt status=$status retry=$retry")
                })
                kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                    loginOwner.login(token, recovery)
                } ?: throw java.net.SocketTimeoutException()
                if (!loginEpoch.owns(loginTicket)) return@launch
                TokenStore.save(context, token)
                retryToken = null
                api = loginOwner
                invalidateCatalogue(clearPublished=true)
                tier = api.tier
                planPromptOpen = !hasVideoPlan
                auth = AuthState.SIGNED_IN
                message = null
                loadHome()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (loginEpoch.owns(loginTicket)) {
                    auth = AuthState.SIGNED_OUT
                    canRetryLogin = LoginRecovery.temporary(e) || (e is F1TvHttpException && e.status == 429)
                    if (!canRetryLogin) retryToken = null
                    message = LoginRecovery.message(e)
                    if (DiagnosticLogs.recording) android.util.Log.i("PitwallAuth",
                        "LOGIN outcome=failed type=${e.javaClass.simpleName} retryAvailable=$canRetryLogin")
                }
            } finally {
                if (loginEpoch.owns(loginTicket)) busy = runningTasks > 0
            }
        }
    }

    /**
     * Whether the signed-in account's F1 TV plan includes video. A free account (REG) signs in
     * fine but gets nothing to play. In the US, Premium comes with Apple TV and reaches the F1 TV
     * account once the Apple account is linked to it; until then it's REG.
     */
    val hasVideoPlan get() = tier.isNotEmpty() && tier !in NO_VIDEO_TIERS

    /** A plan with video but no multiview, like Pro: F1 sends it one feed per session. */
    val singleFeedPlan get() = hasVideoPlan && !api.hasMultiview
    /** The last crash's report, waiting for the person to send it or not. */
    var crashReport by mutableStateOf(CrashReports.pending(context))
        private set

    fun closeCrashReport() {
        crashReport = null
        CrashReports.clear(context)
    }

    /** Explains an account without video, once at sign-in and again if a stream is refused. */
    var planPromptOpen by mutableStateOf(false)

    fun closePlanPrompt(signOutToo: Boolean) {
        planPromptOpen = false
        if (signOutToo) signOut()
    }

    fun signOut() {
        // Revoke the old account before any potentially failing player/Cast
        // retirement. An obsolete login or PLAY callback cannot republish it.
        loginEpoch.invalidate()
        loginJob?.cancel()
        loginJob = null
        retryToken = null
        pastedToken = ""
        canRetryLogin = false
        auth = AuthState.SIGNED_OUT
        val cleanup=app.grandvisor.tiled.ArchiveRetirementSteps()
        cleanup.run { invalidatePlayOffers() }
        cleanup.run { playbackWork.cancelOffer() }
        cleanup.run { invalidateCatalogue(clearPublished=true) }
        cleanup.run { cancelPickerWarmup() }
        cleanup.run { PlanRMediaTransport.authorizationChanged() }
        cleanup.run { TokenStore.clear(context) }
        cleanup.run { LoginCookie.clear() }
        cleanup.run { api = F1TvApi(userAgent, chromeMajor) }
        cleanup.run { scope.launch(kotlinx.coroutines.Dispatchers.IO) { PlanRMediaTransport.refreshScope() } }
        cleanup.run { stopAll() }
        cleanup.run {
            busy = runningTasks > 0
            tier = ""
            backStack.clear()
            backStack.add(Screen.Home)
        }
        // Never hide an unconfirmed sign-out/retirement or its original error.
        try { cleanup.finish() } catch(failure:Throwable) {
            message="Sign-out cleanup could not be fully confirmed. Restart the app and check sign-in status."
            throw failure
        }
    }

    fun choosePlatform(value: String) {
        if (value == settings.platform) return
        settings.updatePlatform(value)
        // Tokens and location are fetched per platform, so sign in again under the new one.
        TokenStore.load(context)?.let(::signIn)
    }

    // Browse.

    fun open(screen: Screen) {
        backStack.add(screen)
        when (screen) {
            is Screen.Weekend -> loadWeekend(screen.weekend)
            is Screen.Collection -> loadCollection(screen.pageId)
            Screen.Archive -> loadArchive()
            else -> Unit
        }
    }

    internal fun openBrowseTab(screen: Screen) {
        val index = backStack.indexOfLast { it == screen }
        if (index == -1) open(screen)
        else if (index < backStack.lastIndex) backStack.subList(index + 1, backStack.size).clear()
    }

    /** Returns false when there's nowhere further back to go. */
    fun back(): Boolean = when {
        picker != null -> { closePicker(); true }
        backStack.size > 1 -> { backStack.removeAt(backStack.lastIndex); true }
        browsing && tiles.isNotEmpty() -> { browsing = false; true }
        else -> false
    }

    /** The weekend for the hero: the one in progress, else the next, else the last. */
    fun featuredWeekend(now: Long = System.currentTimeMillis()): WeekendInfo? =
        weekends.firstOrNull { it.isCurrent(now) }
            ?: weekends.firstOrNull { it.startMs > now }
            ?: weekends.lastOrNull()

    /** Finished and running weekends, newest first. */
    fun pastWeekends(now: Long = System.currentTimeMillis()) =
        weekends.filter { it.startMs <= now }.sortedByDescending { it.startMs }

    /** The latest weekend that has sessions to watch: this one if it's under way, else the last. */
    fun latestWeekend(now: Long = System.currentTimeMillis()) =
        weekends.asSequence().filter { it.startMs <= now }.maxByOrNull { it.startMs }

    private var catalogueGeneration = 0L
    // One generation-scoped flight per real catalogue request key. A season
    // and its previous season contain bounded weekend keys; owner replacement
    // cancels the exact old flights and cannot retire their successors.
    private val catalogueFlights = CatalogueGenerationOwner<String, Unit>(maxFlights = 64)
    private var homeLoadJob: Job? = null
    private val weekendLoads = mutableMapOf<String,Job>()
    private val cataloguePageLoads=mutableMapOf<String,Job>()
    private var catalogueClosed=false
    private fun catalogueAccepting()= !catalogueClosed&&auth==AuthState.SIGNED_IN
    private fun invalidateCatalogue(clearPublished:Boolean=false) {
        val retiredHome=homeLoadJob
        val retiredPages=weekendLoads.values.toList()+cataloguePageLoads.values.toList()
        catalogueGeneration++
        // Detach all old job references before cancellation callbacks.
        homeLoadJob=null;weekendLoads.clear();cataloguePageLoads.clear()
        if(clearPublished){
            weekends.clear();liveNow.clear();weekendContent.clear()
            collections.clear();archive=null;homePage=null;lastYearRaces.clear();homeError=null
            pastWeekends.clear();classicVideos.clear();channelsByContent.clear();picker=null
            catalogueQuery = ""
            submittedCatalogueQuery = ""
            // An already installed scene retains its own timing reference until
            // retirement. Future picker offers must use current-account metadata.
            val installedContent=tiles.map{it.contentId}.toSet()
            sessionRefs.keys.retainAll(installedContent)
            notSessions.retainAll(installedContent)
            catalogStartTimes.keys.retainAll(installedContent)
        }
        catalogueFlights.invalidate()
        retiredHome?.cancel()
        retiredPages.forEach{it.cancel()}
    }
    private fun catalogueCurrent(generation: Long, owner: F1TvApi) =
        catalogueAccepting()&&catalogueGeneration == generation && api === owner

    fun loadHome() {
        if (!catalogueAccepting()||homeLoadJob?.isActive == true) return
        val flight = catalogueFlights.begin("home") as? CatalogueGenerationOwner.Admission.Leader<String,Unit>
            ?: return
        val generation = catalogueGeneration
        val owner = api
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                owner.prepare()
                val (newWeekends, newLive) = coroutineScope {
                    val live = async {
                        try { owner.liveNow() }
                        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: Exception) { emptyList() }
                    }
                    owner.calendar(season) to live.await()
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!catalogueCurrent(generation,owner) || !catalogueFlights.isCurrent(flight.ticket)) return@launch
                weekends.clear()
                weekends.addAll(newWeekends)
                liveNow.clear()
                liveNow.addAll(newLive)
                homeError = null
                latestWeekend()?.let(::loadWeekend)
                featuredWeekend()?.takeIf { it != latestWeekend() }?.let(::loadWeekend)
                launch {
                    runCatching { owner.home() }.onSuccess {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (catalogueCurrent(generation,owner) && catalogueFlights.isCurrent(flight.ticket)) homePage = it
                    }
                }
                if (lastYearRaces.isEmpty()) launch {
                    runCatching { owner.raceReplays(season - 1) }.onSuccess {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (catalogueCurrent(generation,owner) && catalogueFlights.isCurrent(flight.ticket)) { lastYearRaces.clear(); lastYearRaces.addAll(it) }
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (catalogueCurrent(generation,owner) && catalogueFlights.isCurrent(flight.ticket))
                    homeError = "Couldn't load F1 TV: " + DiagnosticRedaction.redact(e.message ?: e.javaClass.simpleName).take(180)
            }
        }
        homeLoadJob = job
        job.invokeOnCompletion { failure ->
            when (failure) {
                null -> catalogueFlights.complete(flight,Unit)
                is kotlinx.coroutines.CancellationException -> catalogueFlights.cancel(flight,failure)
                else -> catalogueFlights.fail(flight,failure)
            }
        }
        job.start()
    }

    /**
     * Keeps home current while the app stays open: a session going live or ending changes the
     * carousel and the weekend's schedule. Not while watching, when nothing here is on screen.
     * A failed check leaves things as they are.
     */
    suspend fun refreshLive() {
        if (!catalogueAccepting()) return
        val watching = tiles.isNotEmpty() && !browsing
        // Watching a replay, there's nothing to offer.
        if (watching && !isLive) return
        val flight = catalogueFlights.begin("refresh-live") as? CatalogueGenerationOwner.Admission.Leader<String,Unit>
            ?: return
        try {
            val generation = catalogueGeneration
            val owner = api
            val newLive = try { owner.prepare(); owner.liveNow() }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { return }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!catalogueCurrent(generation,owner) || !catalogueFlights.isCurrent(flight.ticket)) return
            // Demand may have changed while the owner awaited the response.
            // Never launch optional home/weekend refresh into active replay.
            if (tiles.isNotEmpty() && !browsing) {
                if (isLive) offerNextLive(newLive)
                return
            }
            if (newLive.map { it.contentId } == liveNow.map { it.contentId }) return
            liveNow.clear()
            liveNow.addAll(newLive)
            latestWeekend()?.let(::loadWeekend)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            catalogueFlights.cancel(flight,cancelled)
            throw cancelled
        } finally {
            catalogueFlights.complete(flight,Unit)
        }
    }

    // What's on next: the race after the pre-race show, the post-race show after the race.

    /** Something else live to switch to, offered in a note while watching live. */
    var nextLive by mutableStateOf<CatalogItem?>(null)
        private set
    /** What was live when the session on screen was opened, and for which content. */
    private var liveAtStart: Pair<Long, Set<Long>>? = null
    private val declinedLive = mutableSetOf<Long>()

    /**
     * Offers what's next, once: something that's gone live since this session was opened, or,
     * when what's on screen has gone off air, whatever is live in its place.
     */
    internal fun offerNextLive(live: List<CatalogItem>) {
        val watching = leaderTile()?.contentId ?: return
        val ids = live.map { it.contentId }.toSet()
        val atStart = liveAtStart?.takeIf { it.first == watching }?.second
            ?: ids.also { liveAtStart = watching to it }
        nextLive = pickNextLive(live, watching, atStart, tiles.map { it.contentId }.toSet(), declinedLive)
            ?: nextLive?.takeIf { it.contentId in ids }
    }

    fun declineNextLive() {
        nextLive?.let { declinedLive += it.contentId }
        nextLive = null
    }

    /** Leaves what's on screen for what's next, starting on its main broadcast. */
    fun switchToNextLive() {
        val item = nextLive ?: return
        nextLive = null
        stopAll()
        watch(item, start = true)
    }

    /** Fetched fresh each time, so sessions flip from upcoming to live to replay as the weekend runs. */
    fun loadWeekend(weekend: WeekendInfo) {
        val key = weekend.meetingKey
        if (!catalogueAccepting()||weekendLoads[key]?.isActive == true) return
        val flight = catalogueFlights.begin("weekend:$key") as? CatalogueGenerationOwner.Admission.Leader<String,Unit>
            ?: return
        val generation = catalogueGeneration
        val owner = api
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val content = owner.weekend(weekend)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (catalogueCurrent(generation,owner) && catalogueFlights.isCurrent(flight.ticket)) {
                    weekendContent[key] = content
                    syncReminders()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Preserve the previous catalogue on an unsuccessful refresh.
            } finally {
                if (weekendLoads[key] === kotlinx.coroutines.currentCoroutineContext()[Job]) weekendLoads.remove(key)
            }
        }
        weekendLoads[key] = job
        job.invokeOnCompletion { failure ->
            when (failure) {
                null -> catalogueFlights.complete(flight,Unit)
                is kotlinx.coroutines.CancellationException -> catalogueFlights.cancel(flight,failure)
                else -> catalogueFlights.fail(flight,failure)
            }
        }
        job.start()
    }

    // F1 TV's catalog beyond the weekends.

    /** F1 TV's home page: what it features now, and its rows of shows, documentaries and archive races. */
    var homePage by mutableStateOf<HomePage?>(null)
        private set
    /** Show and documentary pages, by F1 TV page ID, fetched when opened. */
    val collections = mutableStateMapOf<Int, CollectionPage>()
    /** Popular races from every season, fetched when the archive page opens. */
    var archive by mutableStateOf<List<CatalogItem>?>(null)
        private set
    /** Last season's race replays, for "last year's race" before a weekend. */
    private val lastYearRaces = mutableStateListOf<CatalogItem>()

    /** Same exact account/generation and single-flight contract as home
     * and weekend loads. A late old account response cannot reach UI. */
    private fun <T> loadCataloguePage(key:String,load:suspend(F1TvApi)->T,publish:(T)->Unit): Job? {
        if (!catalogueAccepting()) return null
        cataloguePageLoads[key]?.takeIf { it.isActive }?.let { return it }
        val flight=catalogueFlights.begin(key) as? CatalogueGenerationOwner.Admission.Leader<String,Unit>?:return null
        val generation=catalogueGeneration
        val owner=api
        val job=scope.launch(start=kotlinx.coroutines.CoroutineStart.LAZY){
            try{
                val loaded=load(owner)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if(catalogueCurrent(generation,owner)&&catalogueFlights.isCurrent(flight.ticket))publish(loaded)
            }catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
            catch(_:Exception){/* Preserve the current account's prior page on failed refresh. */}
            finally{
                if(cataloguePageLoads[key]===kotlinx.coroutines.currentCoroutineContext()[Job])cataloguePageLoads.remove(key)
            }
        }
        cataloguePageLoads[key]=job
        job.invokeOnCompletion{failure->
            when(failure){
                null->catalogueFlights.complete(flight,Unit)
                is kotlinx.coroutines.CancellationException->catalogueFlights.cancel(flight,failure)
                else->catalogueFlights.fail(flight,failure)
            }
        }
        job.start()
        return job
    }

    fun loadCollection(pageId: Int) = loadCataloguePage("collection:$pageId",{it.collection(pageId)}){collections[pageId]=it}

    fun loadArchive() {
        if (archive != null) return
        loadCataloguePage("archive",{it.archiveRaces()}){archive=it}
    }

    /** Plays a catalog item; a show or documentary series opens its page of episodes instead. */
    fun watch(item: CatalogItem, start: Boolean = false) {
        item.pageId?.let { open(Screen.Collection(it, item.title)); return }
        item.startMs.takeIf { it > 0L }?.let { catalogStartTimes[item.contentId] = it }
        // Sessions are titled by their weekend in the viewer ("Mexico City Grand Prix · Race").
        val session = weekendContent.values.any { c -> c.sessions.any { it.contentId == item.contentId } }
        val catalogReplay = item.kind.equals("REPLAY", ignoreCase = true) ||
            (session && !item.live && !item.upcoming && item.startMs > 0L)
        if (item.live) {
            knownArchiveContentIds -= item.contentId
        } else if (catalogReplay && !item.upcoming) {
            // The catalog has already moved this session out of LIVE. Don't make TV wait for a
            // HLS/DASH program clock to learn whether this is a replay.
            knownArchiveContentIds += item.contentId
            knownLiveContentIds -= item.contentId
            completedLiveTimingContentIds -= item.contentId
        }
        // Live events carry their weekend's name as their subtitle.
        val meeting = item.meeting.ifEmpty { if (item.live) item.subtitle.orEmpty() else "" }
        openPicker(item.contentId, if ((session || item.live) && meeting.isNotEmpty()) "$meeting · ${item.title}" else item.title, item.image, start, item.live)
    }

    /** This season's weekend a video belongs to, for its Weekend button. */
    fun weekendOf(item: CatalogItem): WeekendInfo? =
        weekends.firstOrNull { it.name == item.meeting && (item.year == 0 || item.year == season) }

    // Watch history, for the suggestions.

    /** What's been watched, by content ID. Kept to the most recent few hundred. */
    val history = mutableStateMapOf<Long, Seen>().apply { putAll(readHistory()) }

    private fun readHistory(): Map<Long, Seen> = runCatching {
        val json = JSONObject(prefs.getString(PREF_HISTORY, null) ?: return emptyMap())
        json.keys().asSequence().associate { key ->
            val a = json.getJSONArray(key)
            key.toLong() to Seen(a.getLong(0), a.getLong(1), a.getBoolean(2))
        }
    }.getOrDefault(emptyMap())

    /**
     * Notes a few more seconds of [contentId] watched. A session counts as watched once the
     * picture is past its chequered flag, live or replay: the stream runs on well after it (the
     * podium, interviews), and few sit through that. Anything without timing counts at 90%. Live
     * qualifying doesn't count by its flag: each part has one, and more of it may be to come.
     */
    private fun noteSeen(contentId: Long, positionMs: Long, durationMs: Long, live: Boolean) {
        val now = System.currentTimeMillis()
        val before = history[contentId]
        // Saves come every few seconds while watching; a longer gap was time away.
        val gap = before?.let { now - it.at }?.takeIf { it in 0..15_000 } ?: 0
        val watched = (before?.watchedMs ?: 0) + gap
        val flag = timing?.takeIf { timingContentId == contentId && !(live && it.showsPushLaps) }?.finishedUtc
        val pastFlag = flag != null && (mapTimeMs() ?: 0L) >= flag
        val finished = before?.finished == true || pastFlag ||
            (!live && durationMs > 0 && positionMs >= durationMs * 9 / 10)
        history[contentId] = Seen(now, watched, finished)
        if (history.size > MAX_HISTORY) history.entries.sortedBy { it.value.at }.take(history.size - MAX_HISTORY).forEach { history.remove(it.key) }
        watchHistoryWriter.submit(history.toMap())
    }

    /**
     * Home's carousel: the best things to watch next, in order. What's live; a session left
     * part-way; after a session you watched, what follows it (the post-race show, the press
     * conference, highlights), or the session itself if you haven't; what F1 TV features now;
     * before the next weekend, its build-up and last year's race there, then its schedule; and
     * one race from the archive. Anything watched to the end is left out.
     */
    fun suggestions(now: Long = System.currentTimeMillis()): List<Pick> {
        val picks = mutableListOf<Pick>()
        val used = mutableSetOf<Long>()
        fun fresh(item: CatalogItem) = !item.upcoming && history[item.contentId]?.finished != true && item.pageId == null
        fun add(reason: String, item: CatalogItem) {
            if (item.contentId > 0 && fresh(item) && used.add(item.contentId)) picks += Pick(reason, item = item)
        }

        // Always, watched or not: it's still going.
        liveNow.filter { it.contentId > 0 && used.add(it.contentId) }.forEach { picks += Pick("Live now", item = it) }

        // F1 TV's own picks in its order, ahead of anything from your history.
        homePage?.featured?.forEach { add("Featured on F1 TV", it) }

        val latest = latestWeekend(now)
        val content = latest?.let { weekendContent[it.meetingKey] }
        val last = content?.sessions?.filter { !it.upcoming && !it.live }?.maxByOrNull { it.startMs }
        if (latest != null && content != null && last != null) {
            val stage = last.title.lowercase()
            if (history[last.contentId] == null) {
                add(if (now - last.startMs < 2 * DAY_MS) "In case you missed it" else "Catch up", last)
            } else {
                // What follows the session you watched: its show, its press conference, its highlights.
                fun rank(v: CatalogItem): Int {
                    val t = "${v.title} ${v.genre}".lowercase()
                    return when {
                        "post-$stage" in t && "show" in t -> 0
                        "post-$stage" in t -> 1
                        "$stage in 30" in t || "$stage highlights" in t -> 2
                        else -> -1
                    }
                }
                val after = if ("qualifying" in stage) "After $stage" else "After the $stage"
                content.videos.filter { rank(it) >= 0 }.sortedBy(::rank).forEach { add(after, it) }
            }
        }

        // The next weekend: during one, its next session; before one, its build-up.
        val next = weekends.firstOrNull { it.isCurrent(now) && nextSession(it) != null }
            ?: weekends.firstOrNull { it.startMs > now }
        if (next != null) {
            if (next.startMs - now < 7 * DAY_MS) {
                weekendContent[next.meetingKey]?.videos?.forEach { add("Before the ${next.name}", it) }
                lastYearRaces.firstOrNull { it.meeting == next.name }?.let { add("Last year in ${next.place}", it) }
            }
            val session = nextSession(next)
            picks += Pick(
                when {
                    session != null && next.isCurrent(now) -> "Next: ${session.title} · ${session.subtitle}"
                    else -> "Next race weekend · ${DAY.format(java.util.Date(next.startMs))} to ${DAY.format(java.util.Date(next.endMs))}"
                },
                weekend = next,
            )
        }

        // Your own history comes after what F1 TV and the weekend put first.
        recents.firstOrNull { r -> !r.live && history[r.contentId]?.let { now - it.at < 3 * DAY_MS } == true }?.let {
            if (used.add(it.contentId)) picks += Pick("Pick up where you left off", resume = it)
        }

        // One race from the archive, a different one each day.
        homePage?.rows?.firstOrNull { it.tag == CatalogRow.ARCHIVE }?.items?.filter(::fresh)?.takeIf { it.isNotEmpty() }?.let { races ->
            add("From the archive", races[(now / DAY_MS % races.size).toInt()])
        }
        // The next weekend's schedule always makes it, even after a long build-up.
        val schedule = picks.firstOrNull { it.weekend != null }
        if (schedule != null && picks.indexOf(schedule) >= MAX_PICKS) return picks.take(MAX_PICKS - 1) + schedule
        return picks.take(MAX_PICKS)
    }

    // Past seasons, for the calendar.

    /** Seasons F1 TV has weekends for (2018 on) or archive videos for (1981 on), newest first. */
    val archiveSeasons = (season downTo FIRST_ARCHIVE_SEASON).toList()
    /** The season the calendar shows. */
    var calendarSeason by mutableIntStateOf(season)
        private set
    /** Past seasons' weekends (2018 on), fetched when first shown. */
    val pastWeekends = mutableStateMapOf<Int, List<WeekendInfo>>()
    /** Seasons before F1 TV's weekends: their replays and other videos. */
    val classicVideos = mutableStateMapOf<Int, List<CatalogItem>>()

    internal var catalogueQuery by mutableStateOf("")
    internal var submittedCatalogueQuery by mutableStateOf("")

    internal fun catalogueSeasonAvailable(year: Int): Boolean = when {
        year >= FIRST_WEEKEND_SEASON -> (year == season && weekends.isNotEmpty()) || year in pastWeekends
        else -> year in classicVideos
    }

    internal fun loadCatalogueSeason(year: Int): Job? = when {
        year !in archiveSeasons || catalogueSeasonAvailable(year) -> null
        year >= FIRST_WEEKEND_SEASON ->
            loadCataloguePage("calendar:$year", { it.calendar(year) }) { pastWeekends[year] = it }
        else -> loadCataloguePage("classic:$year", { it.seasonVideos(year) }) { classicVideos[year] = it }
    }

    fun chooseCalendarSeason(year: Int) {
        calendarSeason = year
        if (year != season) loadCatalogueSeason(year)
    }

    // Session reminders.

    var remindersOn by mutableStateOf(Reminders.enabled(context))
        private set
    var remindersMainOnly by mutableStateOf(Reminders.mainOnly(context))
        private set

    fun chooseReminders(on: Boolean) {
        remindersOn = on
        Reminders.setEnabled(context, on)
        syncReminders()
    }

    fun chooseRemindersMainOnly(only: Boolean) {
        remindersMainOnly = only
        Reminders.setMainOnly(context, only)
        syncReminders()
    }

    /** Sets reminders for every upcoming session the app knows the time of (the weekends loaded). */
    private fun syncReminders() {
        val now = System.currentTimeMillis()
        // A session under way still wants recording; the weekend's end can come before the race does.
        val sessions = weekends.filter { now < it.endMs + 86_400_000L }.flatMap { w ->
            weekendContent[w.meetingKey]?.sessions.orEmpty()
                .filter { it.startMs > 0 }
                .map { Reminders.Session(it.contentId, w.name, it.title, it.startMs) }
        }
        Reminders.sync(context, sessions.filter { it.startMs > now })
        LiveRecording.sync(context, sessions)
    }

    var recordingOn by mutableStateOf(LiveRecording.enabled(context))
        private set
    var recordingAll by mutableStateOf(LiveRecording.allSessions(context))
        private set

    fun chooseRecording(on: Boolean) {
        recordingOn = on
        LiveRecording.setEnabled(context, on)
        syncReminders()
    }

    fun chooseRecordingAll(all: Boolean) {
        recordingAll = all
        LiveRecording.setAllSessions(context, all)
        syncReminders()
    }

    /** The next Formula 1 session of the featured weekend that hasn't started, if any. */
    fun nextSession(weekend: WeekendInfo): CatalogItem? =
        weekendContent[weekend.meetingKey]?.sessions?.firstOrNull { it.upcoming }

    // Choosing feeds.

    /** Opens the feed sheet for a session; feeds already on screen show as picked. */
    /**
     * [start]: begin on the main broadcast straight away rather than waiting for a choice.
     * [live]: on air now (also known from what's live).
     */
    fun openPicker(contentId: Long, title: String, image: String? = null, start: Boolean = false, live: Boolean = false) {
        if (auth != AuthState.SIGNED_IN) {
            message = "Sign in to watch."
            return
        }
        val isKnownLive = live || liveNow.any { it.contentId == contentId }
        if (isKnownLive) {
            knownLiveContentIds += contentId
            knownArchiveContentIds -= contentId
            completedLiveTimingContentIds -= contentId
        }
        cancelPickerWarmup()
        pickerWarmupAttempts = 0
        val sheet = FeedPicker(contentId, title, isKnownLive)
        titles[contentId] = title
        if (image != null) images[contentId] = image
        picker = sheet
        // Yield only unclaimed preflight. The picker is already visible so
        // the resumed retirement cannot take the graph during selection.
        if (!isKnownLive && !start) prioritizeCameraEdit(contentId)
        scope.launch {
            try {
                val list = channelsOf(contentId)
                // A slower catalogue request for an abandoned picker must
                // never apply its auto-start to the newly selected session.
                if (picker !== sheet) return@launch
                sheet.channels = list
                val playingThis = tiles.any { it.contentId == contentId }
                if (list.size == 1 && !playingThis) {
                    // Highlights and shows have one feed: no choice to make, just play it. Live,
                    // there's still live or from the start to choose, so it waits for that.
                    sheet.selected.add(list.first())
                    if (start || !sheet.live) watchPicked()
                } else if (!playingThis) {
                    // Nothing playing yet: start with the main broadcast ticked.
                    sheet.selected.add(list.firstOrNull { it.isDefault } ?: list.first())
                    if (start) watchPicked()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (picker === sheet) sheet.error = "Couldn't load this session's feeds: " +
                    DiagnosticRedaction.redact(e.message ?: e.javaClass.simpleName).take(180)
            }
        }
    }

    /** A session's feeds, fetched once. */
    private suspend fun channelsOf(contentId: Long): List<Channel> {
        if(!catalogueAccepting())throw kotlinx.coroutines.CancellationException("Channel catalogue superseded")
        channelsByContent[contentId]?.let{return it}
        val owner=api
        val generation=catalogueGeneration
        val video=owner.contentVideo(contentId)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if(!catalogueCurrent(generation,owner))
            throw kotlinx.coroutines.CancellationException("Channel catalogue superseded")
        video.session?.let { ref ->
            val catalogStart = catalogStartTimes[contentId]
            sessionRefs[contentId] = if (ref.sessionStartUtcMs == null && catalogStart != null) {
                ref.copy(sessionStartUtcMs = catalogStart)
            } else ref
        }
        if (!video.isSession) notSessions += contentId else notSessions -= contentId
        return video.channels.ifEmpty { listOf(Channel("Main feed", null, isDefault = true)) }
            .also { channelsByContent[contentId] = it }
    }

    // Saving and resuming.

    private var replayPreviewContent: Long? = null
    private var replayPreviewPosition: Long? = null
    private var replayPreviewWrite: kotlinx.coroutines.Job? = null
    private var replayPreviewSavedCoverage = 0

    private fun saveReplayPreview(contentId: Long, positionMs: Long) {
        // Do not make a fast tower wait for slow position data, or vice versa.
        // Both snapshots remain tied to the observed video clock and content.
        val archive = timing?.takeIf { timingContentId == contentId && !it.live } ?: return
        // A recent complete preview cannot be upgraded by rewalking driver
        // coverage. A map-only or tower-only preview still evaluates the other
        // independently arriving topic and may be upgraded.
        val recentComplete=replayPreviewContent==contentId &&
            replayPreviewPosition?.let { abs(positionMs-it)<25_000L } == true &&
            replayPreviewSavedCoverage == (ReplayPreviewCoverage.MAP or ReplayPreviewCoverage.TOWER)
        val playhead = replayPlayhead(contentId, positionMs)
        val videoUtc = playhead.videoUtcMs ?: return
        if(recentComplete)return
        val targetUtc = videoUtc + playhead.offsetMs
        val coverage = ReplayPreviewCoverage.at(archive, targetUtc)
        if (coverage == 0) return
        if (replayPreviewContent == contentId &&
            replayPreviewPosition?.let { abs(positionMs - it) < 25_000L } == true &&
            replayPreviewSavedCoverage and coverage == coverage
        ) return
        // A healthy write may take longer on a TV. Complete it first; the next
        // saveWatch can upgrade a map-only or tower-only preview immediately.
        if (replayPreviewContent == contentId && replayPreviewWrite?.isActive == true) return
        replayPreviewContent = contentId
        replayPreviewPosition = positionMs
        replayPreviewSavedCoverage = 0
        replayPreviewWrite?.cancel()
        val previewLease = playhead.previewGeneration
        val owner = timingWork.sessionOwner
        replayPreviewWrite = scope.launch {
            val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val job = coroutineContext
                ReplayCoreCache(context.cacheDir, contentId) { detail ->
                    android.util.Log.i("GrandVisorTiming", detail)
                }.writePreview(archive, positionMs, targetUtc) {
                    job.ensureActive()
                    if (replayPreviewGeneration.get() != previewLease || timingWork.sessionOwner !== owner)
                        throw kotlinx.coroutines.CancellationException("Retired replay preview write")
                }
            }
            if (replayPreviewGeneration.get() == previewLease && timingWork.sessionOwner === owner &&
                replayPreviewContent == contentId && replayPreviewPosition == positionMs) {
                replayPreviewSavedCoverage = if (saved) coverage else 0
                android.util.Log.i("GrandVisorTiming", "Replay preview write content=$contentId positionMs=$positionMs saved=$saved coverage=$coverage")
            }
        }
    }

    /**
     * Records the leading session as it stands. Called every few seconds while watching, when
     * the app goes to the background and when the viewer closes. A replay watched to its last
     * minute is done, so the record is dropped.
     */
    fun saveWatch() {
        val leader = leaderTile() ?: return
        val player = leader.feed.player
        val live = leader.contentId in knownLiveContentIds || player.isCurrentMediaItemLive
        val duration = if (castPlaybackHandedOff) durationMs else player.duration.takeIf { it > 0 } ?: 0L
        val position = if (castPlaybackHandedOff) castFramePositionMs else player.currentPosition
        noteSeen(leader.contentId, position, duration, live)
        if (!live && duration > 0 && position > duration - 60_000) {
            clearSavedWatch()
            return
        }
        val session = tiles.filter { it.contentId == leader.contentId }
        val big = session.firstOrNull { it.id == bigTileId } ?: session.first()
        val layout = if (canvasW > 0f) SavedLayout.of(session.map { tile ->
            protectedCompositionBounds[tile]?.let { Slot(it.x, it.y, it.w) } ?: Slot(tile.x, tile.y, tile.w)
        }, canvasW, canvasH) else null
        val saved = SavedWatch(
            contentId = leader.contentId,
            title = titles[leader.contentId] ?: "",
            image = images[leader.contentId],
            positionMs = position,
            durationMs = duration,
            live = live,
            channels = session.map { it.channel.key() },
            bigChannel = big.channel.key(),
            audioChannel = (session.firstOrNull { it.audible } ?: big).channel.key(),
            layoutMode = (if (layoutMode in setOf(LayoutMode.TILE_TEST, LayoutMode.SINGLE_DECODER_TEST)) LayoutMode.GRID else layoutMode).name,
            mapMode = mapMode.name,
            layout = layout,
        )
        if (!live) saveReplayPreview(leader.contentId, position)
        recents.removeAll { it.contentId == saved.contentId }
        recents.add(0, saved)
        while (recents.size > MAX_RECENTS) recents.removeAt(recents.lastIndex)
        storeRecents()
    }

    private fun clearSavedWatch() {
        val leader = leaderTile() ?: return
        if (recents.removeAll { it.contentId == leader.contentId }) storeRecents()
    }

    fun removeContinueWatching(contentId: Long) {
        if (!recents.removeAll { it.contentId == contentId }) return
        storeRecents()
        val pending = replayPreviewWrite.takeIf { replayPreviewContent == contentId }
        if (pending != null) {
            pending.cancel()
            replayPreviewContent = null
            replayPreviewPosition = null
            replayPreviewSavedCoverage = 0
        }
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            pending?.join()
            ReplayCoreCache(context.cacheDir, contentId).deletePreview()
        }
    }

    private fun storeRecents() {
        watchRecentsWriter.submit(recents.toList())
    }

    /** Puts a saved session back: same feeds, layout, big tile, audio and moment. */
    fun resumeWatching(saved: SavedWatch) {
        if (auth != AuthState.SIGNED_IN) return
        // Resolve before retiring the incumbent. The same offer owner is cancelled
        // by a newer play/stop request, including an uncooperative network completion.
        task("Picking up where you left off", playbackOffer = true) {
            val list = channelsOf(saved.contentId)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (auth != AuthState.SIGNED_IN) return@task
            val feeds = saved.channels.mapNotNull { key -> list.firstOrNull { it.key() == key } }
            if (feeds.isEmpty()) throw IOException("those feeds aren't available any more")
            if (tiles.isNotEmpty()) stopAllInternal(cancelOffer = false)
            titles[saved.contentId] = saved.title
            images[saved.contentId] = saved.image
            if (saved.live) {
                knownLiveContentIds += saved.contentId
                knownArchiveContentIds -= saved.contentId
                completedLiveTimingContentIds -= saved.contentId
            } else if (sessionRefs.containsKey(saved.contentId)) {
                // This is a saved replay of a session. Do not wait for the TV's player clock.
                knownArchiveContentIds += saved.contentId
                knownLiveContentIds -= saved.contentId
            }
            val restoredLayout = runCatching { LayoutMode.valueOf(saved.layoutMode) }.getOrNull()
            if (restoredLayout != null) layoutMode = restoredLayout
            runCatching { mapMode = MapMode.valueOf(saved.mapMode) }
            if (restoredLayout == LayoutMode.TV) {
                // Respect the saved disabled-overlay state on Continue Watching.
                if (mapMode != MapMode.OFF) mapMode = MapMode.TRACK
                overlayLayoutMode = OverlayLayoutMode.DOCKED
                tvLayoutMapNeedsDefault = !mapPanel.placed && prefs.getString(PREF_MAP_PANEL, null).isNullOrBlank()
            }
            // Feeds come back where they were, if the screen is the same shape.
            resumeLayout = saved.layout?.let { layout -> saved.channels.zip(layout.boxes).toMap() to layout }
            pendingResume = saved
            browsing = false
            addFeeds(saved.contentId, feeds)
        }
    }

    /** Opens the F1 TV account site in the browser. */
    fun openAccountPage() {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(ACCOUNT_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** Opens the feed sheet for whatever is playing, to add another of its feeds. */
    fun openPickerForPlaying() {
        val leader = leaderTile() ?: return
        openPicker(
            leader.contentId,
            titles[leader.contentId] ?: "Add a feed",
            live = leader.contentId in knownLiveContentIds || liveNow.any { it.contentId == leader.contentId },
        )
    }

    private fun cancelPickerWarmup(keepPromoted:Boolean=false) {
        focusWarmJob?.cancel()
        focusWarmJob = null
        focusWarmChannel = null
        if(!keepPromoted)retirePromotedPickerWarm()
        pickerWarmupEpoch.incrementAndGet()
        pickerMetadataWarm?.receipt?.retireReads()
        pickerMetadataWarm=null
        pickerWarmupJob?.cancel()
        pickerWarmupJob = null
        pickerWarmupCandidate = null
        directPickerPreload?.let { candidate ->
            directPickerPreload = null
            runCatching { candidate.close() }.onFailure {
                android.util.Log.w("PitwallPlanS", "S12_DIRECT_PRELOAD_RETIRE_FAILED type=${it.javaClass.simpleName}")
            }
        }
    }

    /** Source-only Media3 preload for the exact explicit one-to-one direct
     * replay replacement. It is the eventual staged feed, not a duplicate
     * archive player; both its audio and video tracks remain disabled. */
    private fun warmDirectPickedSource(sheet: FeedPicker, candidate: Channel?) {
        val tile = tiles.singleOrNull()
        val trial = PlanRProduction.current
        val eligible = tile != null && candidate != null && sheet.selected.size == 1 &&
            sheet.removing.size == 1 && tile.channel in sheet.removing && tile.contentId == sheet.contentId
        if (!eligible) { cancelPickerWarmup(); return }
        if (pickerWarmupCandidate == candidate) return
        cancelPickerWarmup()
        if (trial?.profile != PlanRProductionProfile.DIRECT_SOURCE_PRELOAD || controlledPlaybackExperiment ||
            sheet.live || isLive || isTv || !playing || tile == null || candidate == null ||
            tile.feed.player.isCurrentMediaItemLive || tile.feed.buffering || tile.feed.player.totalBufferedDuration < 4_000L ||
            singleDecoderSceneActive || protectedRollingSceneActive || archiveCompositionStarting ||
            planRPreparationActive || benchmarkSeekPending || busy || pickerWarmupAttempts >= 2 ||
            castBusy || castingActive || castPlaybackHandedOff || externalDisplayActive || externalDisplayRequested ||
            replayClipRequested || replayClipRunning || inPip) return
        val offer = sessions[sheet.contentId] ?: return
        val stream = runCatching { offer.channelStream(candidate,sheet.contentId) }.getOrNull() ?: return
        if (stream.licenseUrl != null || Uri.parse(stream.url).scheme != "https" ||
            ManifestProtocol.fromUrl(stream.url) !in setOf(ManifestProtocol.HLS,ManifestProtocol.DASH)) return
        val authOwner = api
        val token = api.ascendon ?: return
        val entitlement = api.entitlement ?: return
        val old = tile.feed
        val oldChannel = tile.channel
        val configuration = listOf(settings.platform,settings.softwareDrm,settings.commentary,
            settings.captionLanguage,settings.videoQualityForFeed(stream.profileLabel),settings.decoderMode)
        val network = PlanSProgressiveNetwork.observe(context)
        if (!network.validated) return
        fun stillCurrent() = auth == AuthState.SIGNED_IN && api === authOwner && api.ascendon == token &&
            api.entitlement == entitlement && PlanRProduction.current === trial &&
            !controlledPlaybackExperiment && DiagnosticLogs.recording && playing &&
            playbackThermalStatus in 0..2 &&
            sessions[sheet.contentId] === offer && tiles.singleOrNull() === tile && tile.feed === old && tile.channel == oldChannel &&
            !singleDecoderSceneActive && !protectedRollingSceneActive && !archiveCompositionStarting &&
            !castBusy && !castingActive && !castPlaybackHandedOff && !externalDisplayActive && !externalDisplayRequested &&
            !replayClipRequested && !replayClipRunning && !inPip && !benchmarkSeekPending &&
            listOf(settings.platform,settings.softwareDrm,settings.commentary,settings.captionLanguage,
                settings.videoQualityForFeed(stream.profileLabel),settings.decoderMode) == configuration &&
            PlanSProgressiveNetwork.observe(context) == network
        pickerWarmupCandidate = candidate
        pickerWarmupAttempts++
        val epoch = pickerWarmupEpoch.get()
        pickerWarmupJob = scope.launch {
            val headroom = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                app.grandvisor.tiled.NativeStitchingDeviceBudget.sample(context)?.takeUnless {
                    it.lowRam || it.lowMemory || app.grandvisor.tiled.NativeStitchingDeviceBudget.observePressure(it)
                }
            } ?: return@launch
            if (picker !== sheet || pickerWarmupEpoch.get() != epoch || !stillCurrent() ||
                playbackThermalStatus !in 0..2) return@launch
            val reservation = app.grandvisor.tiled.SpeculativeMemoryAdmission.process.tryReserve(
                8L*1024*1024,app.grandvisor.tiled.SpeculativeMemoryAdmission.limit(headroom)) ?: return@launch
            var holder: DirectPickerPreload? = null
            try {
                val expires = android.os.SystemClock.elapsedRealtime() + DirectSourcePreload.TTL_MS
                val feed = makeFeed(stream,C.TIME_UNSET,startWithVideo=false,preferFastStart=true,
                    directPreloadOnly=true)
                holder = DirectPickerPreload(candidate,stream,feed,reservation,expires,::stillCurrent)
                directPickerPreload = holder
                // Scope checks remain bounded; the source itself is owned by
                // the same manager until commit or disposal, never a cache.
                while (holder.valid() && picker === sheet) kotlinx.coroutines.delay(200)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.i("PitwallPlanS","S12_DIRECT_PRELOAD_DECLINED type=${error.javaClass.simpleName}")
            } finally {
                if (holder == null) reservation.close()
                else if (directPickerPreload === holder) {
                    directPickerPreload = null
                    runCatching { holder.close() }.onFailure {
                        android.util.Log.w("PitwallPlanS","S12_DIRECT_PRELOAD_RETIRE_FAILED type=${it.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    private var focusWarmJob: Job? = null
    private var focusWarmChannel: Channel? = null

    /** TV focus is only a hint. Never tune a channel or renew an offer here.
     * Scrolling past a card should cost neither metadata nor video traffic. */
    internal fun pickerFocusIntent(sheet: FeedPicker, channel: Channel, focused: Boolean) {
        if (picker !== sheet || !isTv || controlledPlaybackExperiment || sheet.live) return
        if (!focused && focusWarmChannel != channel) return
        focusWarmJob?.cancel()
        focusWarmChannel = channel.takeIf { focused }
        if (!focused) {
            if (pickerWarmupCandidate == channel && channel !in sheet.selected) cancelPickerWarmup()
            return
        }
        if (sheet.selected.isNotEmpty() || pickerWarmupAttempts >= 2 || isPlaying(sheet.contentId,channel)) return
        focusWarmJob = scope.launch {
            kotlinx.coroutines.delay(300L)
            if (focusWarmChannel == channel && picker === sheet && sheet.selected.isEmpty() &&
                pickerWarmupAttempts < 2 && benchmarkPlaybackOwner?.let {
                    !it.recoveringProgramme && it.player.totalBufferedDuration >= 12_000L
                } == true) {
                focusWarmJob = null
                pickerPressIntent(sheet, channel, true)
                if (pickerWarmupCandidate == channel) focusWarmChannel = channel
            }
        }
    }

    internal fun pickerPressIntent(sheet: FeedPicker, channel: Channel, pressed: Boolean) {
        if (picker !== sheet || controlledPlaybackExperiment || sheet.live) return
        if (!pressed) {
            if (pickerWarmupCandidate == channel && channel !in sheet.selected) cancelPickerWarmup()
            return
        }
        // Only the first available addition may start early. Leave any
        // existing pick/transfer alone, even if two fingers press at once.
        if (sheet.selected.isNotEmpty() || pickerWarmupCandidate != null || promotedPickerWarm != null ||
            channel !in sheet.channels.orEmpty() || isPlaying(sheet.contentId, channel) ||
            pickedCount(sheet) >= (if (layoutMode == LayoutMode.TILE_TEST) 2 else feedSelectionLimit) ||
            PlanRProduction.current?.profile == PlanRProductionProfile.DIRECT_SOURCE_PRELOAD) return
        if (singleDecoderScenePlayer?.archiveVideoGraph == null) {
            val owner=benchmarkPlaybackOwner ?: return
            val player=owner.playerOrNull ?: return
            if (!PickerWarmSelectionPolicy.allowDirectPress(tiles.size,player.totalBufferedDuration,
                owner.buffering,owner.recoveringProgramme,player.isPlaying,isLive || player.isCurrentMediaItemLive,
                owner.sourceStream.licenseUrl==null,player.playbackParameters.speed)) return
        }
        warmPickedMetadata(sheet, pending = channel)
    }

    private fun pickerMetadataHeight(sheet: FeedPicker, label: String, count: Int = pickedCount(sheet)): Int {
        val graph = singleDecoderScenePlayer?.archiveVideoGraph
        val fixedHeight = graph?.selectedHeight.takeIf {
            graph?.reservedAtlasSlots?.let { count in 2..it } == true &&
                protectedCompositionHost?.contentId == sheet.contentId
        }
        if (count >= 5 && graph?.adaptiveVideoEligible == true && !settings.hasQualityOverride(label)) {
            val offer = sessions[sheet.contentId]
            val labels = buildSet {
                add(label)
                for (tile in tiles) if (tile.contentId == sheet.contentId && tile.channel !in sheet.removing)
                    add(tile.feed.sourceStream.profileLabel)
                if (offer != null) for (channel in sheet.selected)
                    runCatching { offer.channelStream(channel, sheet.contentId) }.getOrNull()?.let { add(it.profileLabel) }
            }
            if (labels.size == count && labels.any(settings::hasQualityOverride)) {
                val heights = app.grandvisor.tiled.ArchiveCameraChange.localHeights(
                    labels.associateWith { settings.videoQualityForFeed(it).targetHeight },
                    labels.filterTo(mutableSetOf(), settings::hasQualityOverride))
                heights[label]?.takeIf { it > 0 }?.let { return it }
            }
        }
        return settings.videoQualityForFeed(label).targetHeight.takeIf { it > 0 } ?: fixedHeight
            ?: ComposedAutoQualityPolicy.finiteReplayBaseline(count)
    }

    // Reservation and Apply must agree on the entire requested layout. In
    // particular a large installed atlas may have capped non-overridden lanes.
    private fun fitsInstalledProjection(
        binding: InstalledSceneBinding, archive: app.grandvisor.tiled.HevcArchiveVodSession,
        adaptive: Boolean, reservedSlots: Int?, retainedHeight: Int?,
        retained: List<Tile>, restored: List<RemovedAtlasFeed>,
    ): Boolean {
        // The installed large atlas may have capped inherited heights. Recompute
        // its original policy over ALL sources. Never relax a per-camera override.
        val atlasLabels = binding.atlas.sourceLabels
        val installedTargets = if (adaptive && atlasLabels.size >= 5) {
            val pinned = atlasLabels.filterTo(mutableSetOf(), settings::hasQualityOverride)
            if (pinned.isEmpty()) emptyMap() else app.grandvisor.tiled.ArchiveCameraChange.localHeights(
                atlasLabels.associateWith { settings.videoQualityForFeed(it).targetHeight }, pinned)
        } else emptyMap()
        val requestedFeeds = ArrayList<RetainedArchiveProjection.Feed>(retained.size + restored.size)
        fun include(id:Int, offer:PlayInfo) {
            val label = offer.profileLabel
            requestedFeeds.add(RetainedArchiveProjection.Feed(id, label,
                installedTargets[label] ?: settings.videoQualityForFeed(label).targetHeight,
                archive.actualSourceDimensions[label]?.second))
        }
        retained.forEach { include(it.id, it.feed.sourceStream) }
        restored.forEach { include(it.id, it.offer) }
        return RetainedArchiveProjection.admitted(binding.tiles, binding.atlas.sourceLabels.size, requestedFeeds,
                retainedHeight ?: ComposedAutoQualityPolicy.finiteReplayBaseline(binding.atlas.sourceLabels.size),
                retainedHeight ?: ComposedAutoQualityPolicy.finiteReplayBaseline(requestedFeeds.size), restoring = restored.isNotEmpty(),
                allowSingle = retainedHeight != null, maximumHidden = when {
                    reservedSlots != null -> reservedSlots - 1
                    !controlledPlaybackExperiment && retainedHeight != null -> binding.atlas.sourceLabels.size - 1
                    else -> 2
                })
    }

    // A press or D-pad focus may warm a camera but cannot keep it decoded.
    // Only a choice committed to this exact sheet may defer background work.
    private fun reservePickerUndo(sheet: FeedPicker): RetainedArchiveProjection.PickerReservation? {
        if (sheet.live || sheet.selected.isEmpty() || sheet!==picker || isLive ||
            decoderMode!=DecoderMode.SINGLE || auth!=AuthState.SIGNED_IN) return null
        val binding=clearSceneBinding ?: return null
        val owner=protectedCompositionHost?.feed ?: return null
        val graph=owner.archiveVideoGraph?.takeIf { it.adaptiveVideoEligible } ?: return null
        val archive=owner.archiveSceneSession ?: return null
        val projection=activeClearProjection(binding.atlas)?.takeIf { it.undoDeadlineMs!=null } ?: return null
        if (!isInstalledClearSceneOwner(owner,binding.atlas) || !binding.atlas.ownsReplay(owner,archive.sourceLabels) ||
            tiles.any { it.contentId!=sheet.contentId }) return null
        val offer=sessions[sheet.contentId] ?: return null
        val restored=sheet.selected.map { channel ->
            val slot=projection.removed.singleOrNull { it.channel==channel } ?: return null
            if (slot.offer!=runCatching { offer.channelStream(channel,sheet.contentId) }.getOrNull()) return null
            slot
        }
        val retained=tiles.filter { it.channel !in sheet.removing }
        if (retained.none { it.audible } || !fitsInstalledProjection(binding,archive,true,graph.reservedAtlasSlots,
                archive.selectedHeight,retained,restored)) return null
        val principal=api
        val entitlement=principal.entitlement ?: return null
        val token=principal.ascendon ?: return null
        val network=DefaultNetworkEpoch.snapshot().takeIf { it.known } ?: return null
        val qualities=binding.atlas.sourceLabels.associateWith(settings::videoQualityForFeed)
        val overrides=qualities.keys.filterTo(mutableSetOf(),settings::hasQualityOverride)
        return RetainedArchiveProjection.PickerReservation(projection.retirement) {
            picker===sheet && !sheet.live && !isLive && clearSceneBinding===binding &&
                singleDecoderScenePlayer===owner && owner.installedArchiveAtlas===binding.atlas &&
                owner.archiveSceneSession===archive && owner.archiveVideoGraph===graph &&
                restored.size==sheet.selected.size && restored.all { it.channel in sheet.selected } &&
                !castingActive && !castBusy && !castPlaybackHandedOff && !protectedRollingSceneActive &&
                !externalDisplayActive && !externalDisplayRequested && !replayClipRunning && !replayClipRequested &&
                !benchmarkSeekPending && !qualityRestartPending && !inPip && decoderMode==DecoderMode.SINGLE &&
                auth==AuthState.SIGNED_IN && api===principal && principal.ascendon==token &&
                principal.entitlement==entitlement && sessions[sheet.contentId]===offer &&
                network==DefaultNetworkEpoch.snapshot() && qualities.all { (label,quality) ->
                    settings.videoQualityForFeed(label)==quality && settings.hasQualityOverride(label)==(label in overrides)
                }
        }
    }

    /** Reuse the current offer only. A press may start the same bounded
     * request the click would have made, never a PLAY call or decoder. */
    private fun warmPickedMetadata(sheet: FeedPicker, allowDiagnosticWarm:Boolean=false, pending: Channel?=null) {
        val candidate = pending ?: sheet.selected.lastOrNull()
        val count = pickedCount(sheet) + if (pending == null) 0 else 1
        if (pending == null && picker === sheet) {
            if (candidate != null) prioritizeCameraEdit(sheet.contentId, sheet.selected)
        }
        if (PlanRProduction.current?.profile == PlanRProductionProfile.DIRECT_SOURCE_PRELOAD) {
            warmDirectPickedSource(sheet,candidate)
            return
        }
        val existing = pickerMetadataWarm
        val trial = PlanRProduction.current
        if (existing != null && existing.receipt.isCurrent() && existing.network==DefaultNetworkEpoch.snapshot() &&
            PickerWarmSelectionPolicy.sameSourceWindow(existing.channel in sheet.selected,
            sheet.contentId==existing.contentId,trial===existing.trial,existing.height,
            pickerMetadataHeight(sheet, existing.label),
            existing.positionMs,castFramePositionMs) &&
            existing.outcome.get() in setOf(PickerWarmOutcome.PENDING, PickerWarmOutcome.STORED)) {
            existing.progress.selectionChanged()
            if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanT",
                "PICKER_WARM epoch=${existing.epoch} result=EXACT_EXISTING_ATTEMPT scheduledFeeds=${existing.feedCount} currentFeeds=${pickedCount(sheet)}")
            return
        }
        cancelPickerWarmup()
        val profile = trial?.profile ?: PlanRProductionProfile.STANDARD
        val epoch = pickerWarmupEpoch.get()
        fun result(outcome: String) {
            if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT","PICKER_WARM epoch=$epoch " +
                "channel=${candidate?.channelId} profile=${profile.name} result=$outcome")
        }
        val decline = when {
            !(profile == PlanRProductionProfile.STANDARD || profile == PlanRProductionProfile.PROGRESSIVE_NATIVE || profile.transportTrial) -> "PROFILE"
            controlledPlaybackExperiment && !allowDiagnosticWarm -> "SCRIPTED_COLD_BASELINE"
            !PlanRProduction.prefetch -> "PREFETCH_OFF"
            sheet.live || isLive ||
                castingActive || castPlaybackHandedOff || decoderMode != DecoderMode.SINGLE -> "ROUTE"
            !playing || tiles.isEmpty() || tiles.any { it.contentId != sheet.contentId } -> "PLAYBACK_CONTEXT"
            planRPreparationActive || benchmarkSeekPending -> "FOREGROUND_PREPARING"
            pickerWarmupAttempts >= 8 -> "PICKER_BUDGET"
            else -> null
        }
        if (decline != null) return result(decline)
        if (candidate == null) return result("NO_SELECTION")
        val owner = benchmarkPlaybackOwner ?: return result("NO_OWNER")
        val reserveMs = owner.player.totalBufferedDuration
        if (owner.recoveringProgramme) return result("AUDIO_RECOVERY")
        if (reserveMs < 4_000L || owner.buffering) return result("FOREGROUND_BUFFER reserveMs=$reserveMs")
        val metadataOnly = reserveMs < 6_000L ||
            MediaOriginRecovery.programmeReads.get() > (if (reserveMs >= 12_000L) 2 else 1)
        val offer = sessions[sheet.contentId] ?: return result("NO_CACHED_OFFER")
        val stream = runCatching { offer.channelStream(candidate,sheet.contentId) }.getOrNull() ?: return result("CHANNEL_NOT_OFFERED")
        val visible = activeClearProjection(owner.installedArchiveAtlas)
        if (visible?.undoDeadlineMs != null &&
            !archiveCompositionStarting && owner.hasRenderedFirstFrame && owner.activeVideoDecoderCount == 1 &&
            visible.removed.any { it.channel == candidate && it.offer == stream })
            return result("ALREADY_DECODED_UNDO")
        // Only an explicit HLS alternative in the same offer is eligible when its primary
        // stream carries a licence. The capture still validates playlist, init and freshness.
        if (stream.licenseUrl != null && stream.authorizedHlsCandidateUrl == null) return result("PROTECTED_PRIMARY")
        val url = stream.authorizedHlsCandidateUrl ?: stream.url
        if (ManifestProtocol.fromUrl(url) != ManifestProtocol.HLS || Uri.parse(url).scheme != "https") return result("NO_HTTPS_HLS")
        if (owner.archiveVideoGraph==null && (owner.sourceStream.licenseUrl!=null ||
            stream.licenseUrl!=null || owner.player.isCurrentMediaItemLive)) return result("DIRECT_PROTECTION_OR_LIVE")
        val authToken = api.ascendon ?: return result("NO_AUTH")
        val entitlement = api.entitlement ?: return result("NO_ENTITLEMENT")
        DefaultNetworkEpoch.configure(context)
        val networkEpoch=DefaultNetworkEpoch.snapshot().takeIf{it.known} ?: return result("NETWORK_EPOCH_UNKNOWN")
        val metadataScope = finiteArchiveMetadataReuse.scope(userAgent,authToken,entitlement)
        val (warmScope, warmReceipt) = metadataScope.withWarmReceipt()
        val height = pickerMetadataHeight(sheet, stream.profileLabel, count)
        val position = castFramePositionMs
        // Direct-to-MultiView needs the segment containing the predicted
        // playback position. No new player, network lookup or synthetic IDR.
        fun directWindow(): app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow? {
            if (metadataOnly || owner.archiveVideoGraph != null || MediaOriginRecovery.programmeReads.get() > 1 ||
                !PlanRProduction.reuse || owner.sourceStream.licenseUrl != null || stream.licenseUrl != null) return null
            val player = owner.playerOrNull ?: return null
            if (!PickerWarmSelectionPolicy.allowDirectPress(tiles.size,player.totalBufferedDuration,
                    owner.buffering,owner.recoveringProgramme,player.isPlaying,isLive || player.isCurrentMediaItemLive,
                    player.videoFormat?.let { it.drmInitData == null } == true,player.playbackParameters.speed) ||
                !PickerWarmSelectionPolicy.directVideoAllowed(player.totalBufferedDuration,
                    player.playbackParameters.speed,MediaOriginRecovery.programmeReads.get())) return null
            val manifest = player.currentManifest as? androidx.media3.exoplayer.hls.HlsManifest ?: return null
            return PickerWarmSelectionPolicy.directWindow(manifest.mediaPlaylist, owner.windowStartMs(),
                player.currentPosition, player.playbackParameters.speed)
        }
        if (!metadataOnly && owner.archiveVideoGraph != null) owner.anticipateArchiveEdit()
        val direct = owner.archiveVideoGraph == null
        val upcoming = owner.archiveVideoGraph?.takeUnless { metadataOnly }?.takeIf {
            it.adaptiveVideoEligible || it.selectedHeight == height && it.reservedAtlasSlots?.let { slots -> count in 2..slots } == true
        }?.let { graph ->
            val player=owner.player
            val speed=player.playbackParameters.speed
            val at=player.currentPosition
            graph.nextPickerMediaWindow(PickerWarmSelectionPolicy.forecastMs(at,speed,
                graph.adaptiveVideoEligible && player.isPlaying, owner.archiveSceneSession?.recentCameraReadMs() ?: 0L),speed) ?: graph.nextPickerMediaWindow(at,speed)
        } ?: directWindow()
        result("SCHEDULED height=$height press=${pending!=null} positionMs=$position reserveMs=$reserveMs metadataOnly=${upcoming==null} direct=$direct heat=$archiveWorkThermalStatus windowMs=${upcoming?.positionMs} cutMs=${upcoming?.queueBoundaryMs}")
        pickerWarmupCandidate = candidate
        pickerWarmupAttempts++
        val pause = if (upcoming != null && reserveMs >= 6500L)
            owner.archiveSceneSession?.deferOptionalForCameraChange(reserveMs,2500L) else null
        val progress = app.grandvisor.tiled.F1HlsFeedCapture.WarmProgress()
        val outcomeReceipt = java.util.concurrent.atomic.AtomicReference(PickerWarmOutcome.PENDING)
        val job = scope.launch(kotlinx.coroutines.Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            pickerWarmupLane.withLock {
                val network = PlanSProgressiveNetwork.observe(context)
                if (owner.recoveringProgramme) return@withLock result("AUDIO_RECOVERY")
                if (!network.validated || !pickerWarmStillOwned(epoch) || !warmReceipt.isCurrent() ||
                    DefaultNetworkEpoch.snapshot()!=networkEpoch || PlanRProduction.current !== trial) return@withLock result("NETWORK_OR_SELECTION_CHANGED")
                val headroom = app.grandvisor.tiled.NativeStitchingDeviceBudget.sample(context) ?: return@withLock result("MEMORY_UNKNOWN")
                if (headroom.lowRam || headroom.lowMemory ||
                    app.grandvisor.tiled.NativeStitchingDeviceBudget.observePressure(headroom)) return@withLock result("MEMORY_PRESSURE")
                if (playbackThermalStatus !in 0..2 || thermal >= 4) return@withLock result("THERMAL")
                val memory = app.grandvisor.tiled.SpeculativeMemoryAdmission.process.tryReserve(
                    2L*PickerWarmSelectionPolicy.videoLimit(if(upcoming==null) 0 else maxOf(height,1080)),
                    app.grandvisor.tiled.SpeculativeMemoryAdmission.limit(headroom)) ?: return@withLock result("RESERVATION_DENIED")
                memory.use {
                    val start = android.os.SystemClock.elapsedRealtime()
                    val factory = MediaOriginRecovery.Factory(PlanRMediaTransport.factory(userAgent,
                        mapOf("ascendontoken" to authToken,"entitlementtoken" to entitlement)))
                    val capture = app.grandvisor.tiled.F1HlsFeedCapture(factory,finiteReuse=warmScope,speculativeMetadata=true)
                    try {
                        fun currentOffer() = pickerWarmStillOwned(epoch) && warmReceipt.isCurrent() &&
                            (!owner.recoveringProgramme || promotedPickerEpoch.get() == epoch) &&
                            DefaultNetworkEpoch.snapshot()==networkEpoch && PlanRProduction.current === trial &&
                            PlanSProgressiveNetwork.observe(context)==network
                        var refreshed = upcoming
                        val warmed = kotlinx.coroutines.withTimeoutOrNull(PickerWarmSelectionPolicy.PICKER_BUDGET_MS) {
                            capture.warmMetadata(F1DashFeedCapture.Feed(stream.profileLabel,url,height,
                                stream.hlsAlternatives?.forSource(stream,url).orEmpty()),position,height,
                                upcoming, progress, refreshWindow = { initial ->
                                    // Apply owns a promoted read. Never wait for UI work or
                                    // change the target of an already joined foreground read.
                                    if (promotedPickerEpoch.get()==epoch) initial else
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                                            if (promotedPickerEpoch.get()==epoch) return@withContext initial
                                            if (picker !== sheet || owner !== benchmarkPlaybackOwner ||
                                                sessions[sheet.contentId] !== offer || pickerWarmupEpoch.get()!=epoch ||
                                                owner.recoveringProgramme || owner.buffering || owner.player.totalBufferedDuration < 6_000L ||
                                                benchmarkSeekPending) return@withContext null
                                            if (direct) {
                                                val next = directWindow() ?: return@withContext null
                                                if (next.durationUs != initial.durationUs ||
                                                    next.programmeStartUs != initial.programmeStartUs &&
                                                    !PickerWarmSelectionPolicy.advanceWindow(initial.programmeStartUs,
                                                        initial.durationUs,next.programmeStartUs)) return@withContext null
                                                pickerMetadataWarm?.takeIf { it.epoch==epoch }?.upcoming=next
                                                refreshed=next
                                                return@withContext next
                                            }
                                            val graph=owner.archiveVideoGraph ?: return@withContext null
                                            val player=owner.player
                                            val speed=player.playbackParameters.speed
                                            val at=player.currentPosition
                                            val forecast=PickerWarmSelectionPolicy.forecastMs(at,speed,
                                                graph.adaptiveVideoEligible && player.isPlaying,
                                                owner.archiveSceneSession?.recentCameraReadMs() ?: 0L)
                                            val next=graph.nextPickerMediaWindow(forecast,speed) ?: return@withContext null
                                            if (next.durationUs!=initial.durationUs ||
                                                next.programmeStartUs!=initial.programmeStartUs &&
                                                !PickerWarmSelectionPolicy.advanceWindow(initial.programmeStartUs,
                                                    initial.durationUs,next.programmeStartUs)) return@withContext null
                                            pickerMetadataWarm?.takeIf { it.epoch==epoch }?.upcoming=next
                                            refreshed=next
                                            next
                                        }
                                }, stillCurrent = ::currentOffer)
                        }
                        // Use only spare time in the existing picker budget.
                        // Reuse the same serial lane and never delay Apply for
                        // another source. A secondary failure cannot invalidate
                        // the primary camera or create a new PLAY authorization.
                        val remaining=PickerWarmSelectionPolicy.PICKER_BUDGET_MS-(android.os.SystemClock.elapsedRealtime()-start)
                        if ((warmed==true && progress.published || progress.reusedPrerequisites) &&
                            (!direct || warmReceipt.hasPreparedFragment) && upcoming!=null && remaining>=500L && currentOffer()) {
                            try {
                                kotlinx.coroutines.withTimeoutOrNull(remaining) {
                                    var window = refreshed ?: upcoming
                                    val visited = mutableSetOf(candidate)
                                    var advanced = window.programmeStartUs != upcoming.programmeStartUs
                                    var wakeMs = PickerWarmSelectionPolicy.PICKER_BUDGET_MS
                                    // Main thread only. A second direct source must never
                                    // extend the original timeout or follow a seek.
                                    fun companionWindow() = PickerWarmSelectionPolicy.directCompanionWindow(
                                        window, directWindow(), owner.player.playbackParameters.speed,
                                        owner.player.totalBufferedDuration, MediaOriginRecovery.programmeReads.get(),
                                        PickerWarmSelectionPolicy.PICKER_BUDGET_MS - (android.os.SystemClock.elapsedRealtime()-start))

                                    while (currentOffer() && pickerWarmupEpoch.get() == epoch) {
                                        var extra: Pair<Channel,F1DashFeedCapture.Feed>? = null
                                        val eligible = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                                            if (picker!==sheet || pickerWarmupEpoch.get()!=epoch || pickerWarmupAttempts>=8 ||
                                                sessions[sheet.contentId]!==offer || owner!==benchmarkPlaybackOwner ||
                                                owner.buffering || owner.player.totalBufferedDuration<12_000L ||
                                                MediaOriginRecovery.programmeReads.get()>1 || thermal>=4 || playbackThermalStatus !in 0..2 ||
                                                candidate !in sheet.selected || pickerMetadataHeight(sheet,stream.profileLabel)!=height ||
                                                benchmarkSeekPending || !owner.player.isPlaying) return@withContext false
                                            val graph = owner.archiveVideoGraph
                                            val at = owner.player.currentPosition
                                            val rate = owner.player.playbackParameters.speed
                                            val nextWindow = if (direct) {
                                                companionWindow()
                                            } else {
                                                graph ?: return@withContext false
                                                val predicted = PickerWarmSelectionPolicy.forecastMs(at,rate,graph.adaptiveVideoEligible,
                                                    owner.archiveSceneSession?.recentCameraReadMs() ?: 0L)
                                                graph.nextPickerMediaWindow(predicted,rate)?.also {
                                                    // Schedule against the same read sample used to choose the cut.
                                                    wakeMs = PickerWarmSelectionPolicy.wakeMs(it.queueBoundaryMs,predicted,rate)
                                                }
                                            } ?: return@withContext false
                                            if (nextWindow.programmeStartUs != window.programmeStartUs) {
                                                if (advanced || graph?.adaptiveVideoEligible != true ||
                                                    !PickerWarmSelectionPolicy.advanceWindow(window.programmeStartUs,
                                                        window.durationUs,nextWindow.programmeStartUs)) return@withContext false
                                                advanced = true
                                                visited.clear()
                                            }
                                            window = nextWindow
                                            pickerMetadataWarm?.takeIf { it.epoch==epoch }?.upcoming = window
                                            for (other in sheet.selected.asReversed()) {
                                                if (!visited.add(other)) continue
                                                val next = runCatching { offer.channelStream(other,sheet.contentId) }.getOrNull() ?: continue
                                                if (direct && (next.licenseUrl != null || next.profileLabel == owner.sourceStream.profileLabel ||
                                                    next.profileLabel == stream.profileLabel)) continue
                                                if (next.licenseUrl != null && next.authorizedHlsCandidateUrl == null ||
                                                    next.profileLabel in owner.archiveSceneSession?.sourceLabels.orEmpty()) continue
                                                val uri = next.authorizedHlsCandidateUrl ?: next.url
                                                if (Uri.parse(uri).scheme != "https" || ManifestProtocol.fromUrl(uri) != ManifestProtocol.HLS) continue
                                                val size = pickerMetadataHeight(sheet,next.profileLabel)
                                                pickerWarmupAttempts++
                                                extra = other to F1DashFeedCapture.Feed(next.profileLabel,uri,size,
                                                    next.hlsAlternatives?.forSource(next,uri).orEmpty())
                                                break
                                            }
                                            true
                                        }
                                        if (!eligible) break
                                        val request = extra
                                        if (request == null) {
                                            if (direct) break // do not hold a direct reservation for a future pick
                                            if (kotlinx.coroutines.withTimeoutOrNull(wakeMs) {
                                                    progress.awaitSelectionChange()
                                                } == false) break
                                            continue
                                        }
                                        val second = app.grandvisor.tiled.F1HlsFeedCapture(factory,finiteReuse=warmScope,speculativeMetadata=true)
                                        try {
                                            val size = checkNotNull(request.second.preferredHeight)
                                            val used = second.warmMetadata(request.second,position,size,window,
                                                refreshWindow = if (!direct) null else { _ ->
                                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                                                        if (picker !== sheet || pickerWarmupEpoch.get() != epoch ||
                                                            sessions[sheet.contentId] !== offer || owner !== benchmarkPlaybackOwner ||
                                                            benchmarkSeekPending || request.first !in sheet.selected || candidate !in sheet.selected ||
                                                            playbackThermalStatus !in 0..2 || thermal >= 4 ||
                                                            pickerMetadataHeight(sheet,request.second.label) != size ||
                                                            pickerMetadataHeight(sheet,stream.profileLabel) != height) null
                                                        else companionWindow()
                                                    }
                                                }) {
                                                currentOffer() && request.first in sheet.selected && candidate in sheet.selected
                                            }
                                            result("ADDITIONAL channelId=${request.first.channelId} stored=$used advanced=$advanced windowMs=${window.positionMs}")
                                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                                            throw cancel
                                        } catch (error: Exception) {
                                            result("ADDITIONAL_DECLINED type=${error.javaClass.simpleName}")
                                        } finally { second.reset() }
                                        if (direct) break // one extra explicit selection, same serial reader
                                    }
                                }
                            } catch (cancel:kotlinx.coroutines.CancellationException) { throw cancel }
                            catch (error:Exception) { result("ADDITIONAL_DECLINED type=${error.javaClass.simpleName}") }
                        }
                        val outcome = when(warmed) { true -> PickerWarmOutcome.STORED; false -> PickerWarmOutcome.DECLINED; null -> PickerWarmOutcome.TIMEOUT }
                        outcomeReceipt.set(outcome)
                        result("${if(outcome==PickerWarmOutcome.DECLINED) "NO_REUSABLE_ENTRY" else outcome.name} elapsedMs=${android.os.SystemClock.elapsedRealtime()-start} videoPrepared=${warmReceipt.hasPreparedFragment}")
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        outcomeReceipt.set(PickerWarmOutcome.CANCELLED)
                        result("CANCELLED")
                        throw cancelled
                    } catch (failure: Exception) {
                        outcomeReceipt.set(PickerWarmOutcome.FAILED)
                        result("FAILED type=${failure.javaClass.simpleName}")
                    } finally { capture.reset() }
                }
            }
        }
        job.invokeOnCompletion { cause ->
            pause?.close()
            val terminal=if(cause is kotlinx.coroutines.CancellationException)PickerWarmOutcome.CANCELLED
                else if(cause!=null)PickerWarmOutcome.FAILED else PickerWarmOutcome.DECLINED
            if(outcomeReceipt.compareAndSet(PickerWarmOutcome.PENDING,terminal))
                result("TERMINAL_${terminal.name} stage=BEFORE_CAPTURE_OR_ADMISSION")
        }
        pickerWarmupJob=job
        pickerMetadataWarm=PickerMetadataWarm(sheet.contentId,candidate,stream.profileLabel,url,height,position,epoch,trial,job,
            count,outcomeReceipt,warmReceipt,networkEpoch,upcoming,progress)
        job.start()
    }

    /** Transfer the selected read without blocking other foreground work.
     * Only the matching HTTP worker may wait on this receipt.
     * Actual playlist, init, rendition and media are still independently
     * validated by prepareVod at the current replay position. */
    private fun promotePickerMetadata(sheet:FeedPicker):Boolean {
        val warm=pickerMetadataWarm ?: return false
        val count=pickedCount(sheet)
        val height=pickerMetadataHeight(sheet, warm.label)
        if(count<2||warm.job.isCancelled||!warm.receipt.isCurrent()||warm.network!=DefaultNetworkEpoch.snapshot()||
            !PickerWarmSelectionPolicy.sameSourceWindow(
            warm.channel in sheet.selected,warm.contentId==sheet.contentId,PlanRProduction.current===warm.trial,
            warm.height,height,warm.positionMs,castFramePositionMs)){
            if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanT","PICKER_WARM epoch=${warm.epoch} result=PROMOTION_SCOPE_MISMATCH")
            return false
        }
        retirePromotedPickerWarm()
        promotedPickerWarm=warm
        warm.progress.promoted()
        promotedPickerEpoch.set(warm.epoch)
        pickerWarmupJob=null
        pickerMetadataWarm=null
        scope.launch {
            kotlinx.coroutines.delay(2_500L)
            if(promotedPickerWarm===warm)retirePromotedPickerWarm()
        }
        if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanT","PICKER_WARM epoch=${warm.epoch} result=PROMOTED")
        return true
    }
    private suspend fun consumePromotedPickerMetadata(contentId:Long,feeds:List<F1DashFeedCapture.Feed>,
            positionMs:Long,preferredHeight:Int,desired:Map<String,Int>):PickerWarmConsumption? {
        val warm=promotedPickerWarm ?: return null
        val matching=feeds.singleOrNull{it.label==warm.label&&it.manifestUrl==warm.uri}
        val currentHeight=matching?.let{desired[it.label]?.takeIf{height->height>0}?:it.preferredHeight?:preferredHeight}?:0
        fun exact()=PickerWarmSelectionPolicy.sameSourceWindow(matching!=null,warm.contentId==contentId,
            PlanRProduction.current===warm.trial,warm.height,currentHeight,warm.positionMs,positionMs) &&
            promotedPickerWarm===warm && warm.receipt.isCurrent() && warm.network==DefaultNetworkEpoch.snapshot()
        var keepPromoted = false
        try{
            // Do not stall the other feeds or discard a still-running offer
            // request. Only its exact foreground reader may join in parallel.
            if (exact() && warm.job.isActive) {
                keepPromoted = true
                val adopted = warm.receipt.promoteActive()
                if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                    "PICKER_WARM epoch=${warm.epoch} result=ASYNC_HANDOFF active=$adopted consumption=NOT_PROVEN")
                return PickerWarmConsumption(warm.epoch,warm.receipt,warm.upcoming.takeIf { warm.progress.published })
            }
            val receipt=warm.outcome.get()
            val complete = warm.job.isCompleted && receipt == PickerWarmOutcome.STORED
            val ready = exact() && !warm.job.isCancelled && (complete ||
                (receipt == PickerWarmOutcome.PENDING && warm.progress.published))
            if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanT",
                "PICKER_WARM epoch=${warm.epoch} result=${when {
                    !exact() -> "FOREGROUND_SCOPE_MISMATCH"
                    complete && ready -> "FOREGROUND_JOINED_STORED"
                    ready -> "FOREGROUND_METADATA_ONLY"
                    !warm.job.isCompleted -> "FOREGROUND_SCOPE_ENDED"
                    else -> "FOREGROUND_JOINED_NO_REUSABLE_ENTRY"
                }} outcome=${receipt.name} async=true consumption=NOT_PROVEN")
            keepPromoted = ready && !complete && warm.upcoming != null
            return if (ready) PickerWarmConsumption(warm.epoch,warm.receipt,
                warm.upcoming.takeIf { keepPromoted || complete && warm.receipt.hasPreparedFragment }) else null
        }finally{
            if(!keepPromoted && promotedPickerWarm===warm)retirePromotedPickerWarm()
        }
    }

    private var selectionTraceSerial = 0L
    private var selectionTrace: SelectionPresentationTrace? = null
    internal var selectionFeedbackTrace by mutableStateOf<SelectionPresentationTrace?>(null)
        private set
    private var selectionTraceJob: Job? = null
    private val selectionTraceOwners = mutableSetOf<FeedPlayer>()
    private var lastSelectionReport: JSONObject? = null
    internal fun planVLatestSelectionTrace():JSONObject? =
        selectionTrace?.report("IN_PROGRESS") ?: lastSelectionReport
    internal fun completedSelection(id:Long) = lastSelectionReport?.takeIf { it.optLong("id",-1L)==id }
    internal val latestSelectionId get() = selectionTraceSerial
    internal fun observedSelectionMotion(id:Long):Boolean {
        if (id<=0 || id!=selectionTraceSerial) return false
        val active=selectionTrace
        if (active!=null) return active.id==id && active.observedMovement()
        return completedSelection(id)?.let { it.optBoolean("hasMovingRequestedEglEdge") || it.optJSONObject("avcMotion") != null } == true
    }
    // Poll only the completion bit. Serializing the whole trace every 50 ms
    // takes the same monitor the GL thread needs to record new frames.
    internal fun recordAvcMotion(content: Long, labels: Set<String>, proof: AvcSwapPair.PairProof): Boolean {
        val trace = selectionTrace?.takeIf { it.contentId == content } ?: return true
        val generation = avcCodecs.activeGeneration() ?: return false
        return observedActiveVideoDecoders == 1 && avcHandoff.recordMotion(trace, generation, labels, proof)
    }

    internal fun selectionMeasurementDone(previous:Long):Boolean =
        selectionTraceSerial>previous && selectionTrace?.observedMovement()!=false
    private var selectionCacheBaseline: LongArray? = null
    var lastPlaybackActionError by mutableStateOf<String?>(null)
        private set

    internal var playbackActionErrorRevision = 0L
        private set

    private fun recordPlaybackActionError(stage: String, cause: String, trace: SelectionPresentationTrace? = selectionTrace) {
        val safeCause = DiagnosticRedaction.redact(cause).take(220)
        playbackActionErrorRevision++
        lastPlaybackActionError = "$stage · $safeCause"
        if (trace != null && selectionTrace === trace)
            android.util.Log.i("PitwallPlanT","SELECTION_ERROR id=${trace.id} stage=$stage cause=$safeCause")
    }

    private fun rejectFeedOffer(trace: SelectionPresentationTrace?, summary: String, detail: String) {
        recordPlaybackActionError("PLAY_OFFER_UNAVAILABLE", detail, trace)
        message = if (detail.isBlank()) summary else "$summary\n$detail"
        if (trace != null) finishSelectionTrace("PLAY_OFFER_UNAVAILABLE", trace)
    }

    private fun feedOfferFailure(channel: Channel, error: Exception): String {
        val detail = (error as? F1TvHttpException)?.playbackMessage()
            ?: DiagnosticRedaction.redact(error.message.orEmpty()).take(180).ifBlank { error.javaClass.simpleName }
        return "${channel.title}: $detail"
    }

    private fun observeSelectionOwner(feed: FeedPlayer?, trace:SelectionPresentationTrace?) {
        if (trace != null && selectionTrace === trace && feed != null && selectionTraceOwners.add(feed))
            feed.sceneCodecCorrelation.selectionTrace = trace
    }

    private fun finishSelectionTrace(reason: String, trace: SelectionPresentationTrace? = selectionTrace) {
        if (trace == null || selectionTrace !== trace) return
        selectionTrace = null
        trace.windowTiming.stop()
        selectionFeedbackTrace = null
        selectionTraceOwners.forEach { it.sceneCodecCorrelation.selectionTrace = null }
        selectionTraceOwners.clear()
        selectionTraceJob?.cancel()
        selectionTraceJob = null
        lastSelectionReport = trace.report(reason).also {
            val differences = finiteArchiveMetadataReuse.lookupTotals(selectionCacheBaseline)
            it.put("cacheLookupDeltas", JSONObject(differences))
            it.put("outputCallbacksAfter",planA31SelectionEndpoints())
            it.put("programme", captionSourceFeed?.planSProgrammeEvidence(
                tiles.firstOrNull { tile -> tile.audible }?.feed?.sourceStream?.profileLabel,
                mutedAll,settings.subtitles) ?: JSONObject.NULL)
            DiagnosticLogs.appendSelection(it)
            val summary = JSONObject()
            for (key in listOf("id","outcome","requestedSources","nextUiFrameCallbackMs","qualifiedEglFrames",
                "eglMotionEvidence","avcMotion","firstMovingRequestedAtlasEglMs","longestObservedEglGapWithinInteractionMs"))
                summary.put(key,it.opt(key) ?: JSONObject.NULL)
            android.util.Log.i("PitwallPlanT", "SELECTION_RESULT_SUMMARY $summary")
        }
    }

    private fun traceSelection(contentId: Long, channels: List<Channel>, origin: String,
                               input: PlanA31InputReceipt? = null): SelectionPresentationTrace? {
        // A new tap can beat the 200 ms trace finalizer after frames already
        // arrived. Preserve that evidence instead of classifying a completed edit as cancelled.
        finishSelectionTrace(selectionTrace?.motionOutcome() ?: "SUPERSEDED")
        if (!DiagnosticLogs.recording || castingActive || castPlaybackHandedOff ||
            externalDisplayActive || inPip || channels.isEmpty()) return null
        val owner = benchmarkPlaybackOwner
        if (!PlanRProductionBenchmark.running && !controlledPlaybackExperiment &&
            !PlanJBenchmarkRequest.running && !isLive && playing && playbackSpeed == 1f) {
            manualCameraOrder.record(contentId, channels, castFramePositionMs)
        }
        val labels = channels.map { channel ->
            tiles.firstOrNull { it.contentId == contentId && it.channel == channel }?.feed?.sourceStream?.profileLabel
                ?: channel.channelId?.let { "channel-$it" } ?: "default-channel"
        }.toSet()
        val trace = SelectionPresentationTrace(++selectionTraceSerial, contentId, System.nanoTime(), labels,
            owner?.planSPresentation(),android.os.SystemClock.elapsedRealtime(),planA31SelectionEndpoints(),
            tiles.filter { it.contentId == contentId && it.channel in channels }
                .associate { it.id to it.feed.sourceStream.profileLabel }, input, castFramePositionMs,
            owner?.sceneCodecCorrelation?.latestTextureSubmission())
        if (owner != null && owner.archiveVideoGraph?.adaptiveVideoEligible == true &&
            tiles.isNotEmpty() && tiles.all { it.contentId == contentId }) {
            installedAtlasFor(owner)?.takeIf { isInstalledClearSceneOwner(owner,it) }?.let { atlas ->
                trace.switchTiming.installed(labels,tiles.map { it.feed.sourceStream.profileLabel }.toSet(),atlas.sourceLabels)
                owner.archiveVideoGraph?.let { graph ->
                    trace.switchTiming.queueAtIntent(owner.player.currentPosition,owner.player.playbackParameters.speed,
                        graph.unreadCuts(),owner.player.isPlaying,graph.rendererReadUs)
                    graph.recordCameraBoundary("INTENT",owner.player.currentPosition,
                        owner.player.playbackParameters.speed,trace.switchTiming)
                }
            }
        }
        selectionTrace = trace
        trace.windowTiming.start()
        selectionCacheBaseline = finiteArchiveMetadataReuse.lookupSnapshot()
        observeSelectionOwner(owner,trace)
        android.util.Log.i("PitwallPlanT", "SELECTION_BEGIN id=${trace.id} origin=$origin " +
            "content=$contentId requested=$labels positionMs=$castFramePositionMs tapNs=${trace.startNs} elapsedMs=${android.os.SystemClock.elapsedRealtime()}")
        android.view.Choreographer.getInstance().postFrameCallback {
            if (trace === selectionTrace) trace.uiFrame(System.nanoTime())
        }
        selectionTraceJob = scope.launch {
            // The render callback timestamps frames. This bounded main-thread check
            // only ends logging and never owns or delays the playback handoff.
            while (trace === selectionTrace) {
                kotlinx.coroutines.delay(200)
                if (trace !== selectionTrace) break
                val reason = when {
                    !DiagnosticLogs.recording -> "LOGGING_STOPPED"
                    castingActive || castPlaybackHandedOff || externalDisplayActive || inPip -> "OUTPUT_CHANGED"
                    trace.observedMovement() -> requireNotNull(trace.motionOutcome())
                    channels.size == 1 && tiles.singleOrNull()?.let {
                        it.contentId == contentId && it.channel == channels.single() &&
                            !singleDecoderSceneActive && !protectedRollingSceneActive &&
                            it.feed.hasRenderedFirstFrame && it.feed.playerOrNull?.isPlaying==true
                    } == true -> {
                        val receipt=tiles.single().feed.directSelectionFrame(checkNotNull(trace.tapElapsedMs),trace.startNs)
                        if(receipt!=null && trace.directRendered(receipt))"DIRECT_CODEC_FRAME_PIXEL_TIMING_UNVERIFIED"
                        else "DIRECT_PLAYING_PIXEL_TIMING_UNVERIFIED"
                    }
                    System.nanoTime() - trace.startNs >= 60_000_000_000L -> "NO_QUALIFIED_FRAME_WITHIN_WINDOW"
                    else -> null
                }
                if (reason != null) finishSelectionTrace(reason)
            }
        }
        return trace
    }

    fun closePicker() {
        cancelPickerWarmup()
        picker = null
    }

    fun isPlaying(contentId: Long, channel: Channel) = tiles.any { it.contentId == contentId && it.channel == channel }

    /** Feeds there would be on screen if the sheet's picks were applied. */
    fun pickedCount(sheet: FeedPicker) = tiles.size - sheet.removing.size + sheet.selected.size

    /**
     * Feeds already on screen start out picked; tapping one unpicks it to make room. New feeds
     * can be picked until the screen would hold four.
     */
    fun togglePick(channel: Channel) {
        val sheet = picker ?: return
        val selectionLimit = if (layoutMode == LayoutMode.TILE_TEST) 2 else feedSelectionLimit
        val full = pickedCount(sheet) >= selectionLimit
        sheet.note = null
        when {
            isPlaying(sheet.contentId, channel) && channel in sheet.removing ->
                if (full) sheet.note = feedLimitNote(selectionLimit) else sheet.removing.remove(channel)
            isPlaying(sheet.contentId, channel) -> sheet.removing.add(channel)
            channel in sheet.selected -> sheet.selected.remove(channel)
            full -> sheet.note = feedLimitNote(selectionLimit)
            else -> sheet.selected.add(channel)
        }
        sheet.undoReservation=reservePickerUndo(sheet)
        warmPickedMetadata(sheet)
    }

    private fun pickerAllReady(sheet: FeedPicker, handlerNs: Long): Boolean {
        val warm = pickerMetadataWarm ?: return false
        val owner = benchmarkPlaybackOwner ?: return false
        val graph = owner.archiveVideoGraph ?: return false
        val player = owner.playerOrNull ?: return false
        if (!graph.adaptiveVideoEligible || !player.isPlaying || owner.recoveringProgramme ||
            warm.network != DefaultNetworkEpoch.snapshot() || sheet.selected.isEmpty()) return false
        val target = graph.nextPickerMediaWindow(player.currentPosition, player.playbackParameters.speed) ?: return false
        // An internal cut still needs independent sync proof on every lane.
        // Only a verified parent start can qualify without that proof.
        if (target.queueBoundaryMs != target.positionMs || target.positionMs <= player.currentPosition) return false
        val offer = sessions[sheet.contentId] ?: return false
        val requests = sheet.selected.associate { channel ->
            val stream = runCatching { offer.channelStream(channel, sheet.contentId) }.getOrNull() ?: return false
            stream.profileLabel to ((stream.authorizedHlsCandidateUrl ?: stream.url) to
                pickerMetadataHeight(sheet, stream.profileLabel))
        }
        return requests.size == sheet.selected.size && warm.receipt.readyBefore(warm.network, handlerNs,
            target.programmeStartUs, target.durationUs, requests)
    }

    /**
     * Applies the sheet. A feed unpicked and another picked in its place take over the same tile,
     * so the layout and the audio stay put; leftovers are removed or added.
     */
    /** [fromStart]: a live session from the beginning of what F1 keeps, rather than at the live edge. */
    internal fun watchPicked(fromStart: Boolean = false, input: PlanA31PickerInput? = null, scripted: Boolean = false) {
        val handler = System.nanoTime()
        val pointer = input?.take(handler)
        val inputReceipt = if (DiagnosticLogs.recording && (input != null || scripted))
            PlanA31InputReceipt(pointer, handler, when {
                scripted -> "APP_SCRIPTED_HANDLER"
                pointer != null -> "ANDROID_POINTER_DISPATCH"
                else -> "NON_POINTER_BUTTON_ACTIVATION"
            }) else null
        fun reject(reason:String) {
            inputReceipt?.let { DiagnosticLogs.append(context, "A31_PICKER_INPUT ${it.json(reason)}") }
        }
        val sheet = picker ?: return reject("REJECTED_NO_PICKER")
        val limit = feedSelectionLimit
        if (pickedCount(sheet) > limit) {
            sheet.note = feedLimitNote(limit)
            return reject("REJECTED_FEED_COUNT")
        }
        if (layoutMode == LayoutMode.TILE_TEST) {
            val count = pickedCount(sheet)
            if (count != 2) {
                sheet.note = "Tile testing needs exactly two feeds from this session. You have $count selected."
                return reject("REJECTED_FEED_COUNT")
            }
            val labels = (
                tiles.filter { it.contentId == sheet.contentId && it.channel !in sheet.removing }.map { it.channel } +
                    sheet.selected
                ).map { channel -> channel.channelId?.let { "channel-$it" } ?: "default-channel" }
            if (labels.size != 2) {
                sheet.note = "Choose exactly two different feeds from the same F1 session."
                return reject("REJECTED_DUPLICATE_FEEDS")
            }
            val compositionGroup = "content-${sheet.contentId}"
            HevcFeedProfileCapture.selectTileTestFeeds(compositionGroup, labels)
            ProtectedHevcLiveComposition.selectProductionFeeds(compositionGroup, labels, localNativeHeader = true,
                nativeContext = context)
            if (sheet.selected.isEmpty() && sheet.removing.isEmpty()) {
                if (isTv) startRealF1DashCapture(sheet.contentId, labels)
                closePicker()
                browsing = false
                handPlaced = false
                layoutRequest++
                message = if (isTv) {
                    "Reading real F1 HEVC segments for one-decoder composition."
                } else {
                    "Tile test selected. Comparing the two chosen HEVC feeds."
                }
                showChrome()
                return
            }
        }
        if (sheet.selected.isEmpty() && sheet.removing.isEmpty()) return reject("REJECTED_NO_CHANGE")
        if (!fromStart) prioritizeCameraEdit(sheet.contentId)
        // Only an exact one-to-one direct replacement can consume the
        // staged owner. Detach it before closing the picker; all other
        // selection changes retire it with the existing warmup lifetime.
        val directCandidate = directPickerPreload?.takeIf {
            sheet.selected.size == 1 && sheet.removing.size == 1 &&
                sheet.selected.single() == it.channel && it.valid()
        }
        if (directCandidate != null) directPickerPreload = null
        val warmEpoch = pickerWarmupEpoch.get()
        val readyBeforeApply = inputReceipt != null && !fromStart && pickerAllReady(sheet, handler)
        val parentsBeforeApply = pickerMetadataWarm?.let { it.receipt.residentMetadata(it.network) }
        val preparedBeforeApply = pickerMetadataWarm?.let { warm ->
            if (warm.receipt.hasPreparedFragment) warm.receipt.residentFragments(warm.network) else 0
        } ?: 0
        val promoted = directCandidate==null && promotePickerMetadata(sheet)
        cancelPickerWarmup(keepPromoted=promoted)
        // Silent tiles are swapped first, so the audio stays on the main broadcast.
        val freed = tiles.filter { it.contentId == sheet.contentId && it.channel in sheet.removing }
            .sortedBy { it.audible }
        val adds = sheet.selected.toList()
        val actionTrace = traceSelection(sheet.contentId, tiles.filter { it !in freed && it.contentId == sheet.contentId }.map { it.channel } + adds,
            "PICKER_APPLY warmEpoch=$warmEpoch", inputReceipt)
        actionTrace?.switchTiming?.pickerPrepared(promoted && preparedBeforeApply > 0, if (promoted) preparedBeforeApply else 0, promoted,
            parentsBeforeApply?.takeIf { promoted }, promoted && readyBeforeApply)
        // One offer owner and one final composition. launchOffer deliberately
        // cancels its previous job, so launching switchFeed for each selected
        // replacement silently discarded all but the last operation.
        when {
            freed.isEmpty() -> addFeeds(sheet.contentId, adds, fromStart, actionTrace)
            freed.size == 1 && adds.isEmpty() -> removeSelected(freed.single(), actionTrace)
            freed.size == 1 && adds.size == 1 -> switchFeed(freed.single(), adds.single(), directCandidate, actionTrace)
            else -> applyPickedFeedBatch(sheet.contentId, freed, adds, fromStart, actionTrace)
        }
        if (directCandidate != null && (freed.size != 1 || adds.size != 1)) directCandidate.close()
        // The exact promoted lane now belongs to foreground preflight, not
        // to the closed sheet. New picker/seek/stop still cancels it.
        picker=null
        if (inputReceipt != null && actionTrace != null && selectionTrace === actionTrace)
            selectionFeedbackTrace = actionTrace
        browsing = false
    }

    /** Observe Media3 timeline/error events and snapshot selection ownership on the application
     * looper. A stale offer cancels immediately, even when the loader never publishes a timeline. */
    private suspend fun awaitPreparedTimelines(
        candidates: List<FeedPlayer>,
        timeoutMs: Long,
        ownsSelection: () -> Boolean,
        stage: String,
    ): Boolean = PreparedTimelineAwaiter.await(candidates.map{it.player},timeoutMs,ownsSelection,stage)

    // Owned by the exact capture ticket, not the content ID. Never reuse a
    // pending set across a new offer, route, seek or programme.
    private class ExpandingSelection(
        val ticket: PlaybackWorkCoordinator.CaptureTicket,
        val binding: InstalledSceneBinding,
        val mask: ArchiveExpansion<FeedPlayer>,
        val authorityCurrent: () -> Boolean,
    )
    private var expandingSelection: ExpandingSelection? = null

    private fun hideDuringExpansion(contentId:Long, remove:List<Tile>):Boolean {
        val pending=expandingSelection ?: return false
        if (!archiveCompositionStarting || !playbackWork.ownsCapture(pending.ticket) ||
            !pending.authorityCurrent() || selectionTransitions.pending!=null || qualityRestartPending ||
            benchmarkSeekPending || (cameraPublication!=null) != (compositionHandoffOwner!=null) ||
            compositionReleaseGateOwner!=null || busy || !playing || singleDecoderFailure!=null ||
            inPip || arranging || handPlaced || radioOpen || laptopActive || browsing ||
            focusTileId!=null || activeNamedLayoutId!=null || pendingNamedLayout!=null ||
            layoutMode !in listOf(LayoutMode.FEATURED, LayoutMode.GRID, LayoutMode.TV)) return false
        val host=protectedCompositionHost ?: return false
        val binding=pending.binding
        if (host.contentId!=contentId || !host.audible || host.feed.recoveringProgramme ||
            !host.feed.hasCameraProgramme(mutedAll) || !host.feed.player.isPlaying ||
            host.feed.player.totalBufferedDuration<4_000L || observedActiveVideoDecoders!=1 ||
            bindingFor(binding.atlas)!==binding || !isInstalledClearSceneOwner(host.feed,binding.atlas) ||
            remove.isEmpty() || remove.any { it !in tiles || it.audible || it.pinned || it===host ||
                it.id==bigTileId || it.feed.activeVideoDecoderCount!=0 || it.contentId!=contentId ||
                binding.tiles.source(it.id,it.feed.sourceStream.profileLabel)==null }) return false
        val ids=remove.map { it.id }
        val token=beginCameraSelection(binding,BatchSelectionIntent(ids,emptyList()))
        if (!selectionTransitions.isPending(token)) return false
        try {
            val handoff=compositionHandoffOwner
            if (!pending.mask.hide(tiles.map { it.id to it.feed }, ids, handoff)) return false
            // A cancelled or failed capture can leave the old graph installed.
            // Its fallback frame must also respect the committed removal.
            stableClearScene?.takeIf { it.first===binding.atlas }?.let { (atlas,scene) ->
                stableClearScene=atlas to scene.copy(windows=scene.windows.filterNot { pending.mask.isHidden(it.id) })
            }
            // No capture cancellation. The decoder continues showing surviving
            // incumbent sources until the new mapping has a real frame.
            remove.forEach { tile ->
                tile.layoutMotion?.cancel()
                if (audioHint===tile) audioHint=null
                if (targetTile===tile) targetTile=null
            }
            tileMenu=null
            tiles.removeAll(remove)
            nativeArchiveTiles=nativeArchiveTiles.filterNot { it in remove }
            selectionTransitions.accept(token)
            requestFeedSelectionLayout(removedFeeds=true)
            if (canvasW>0f && canvasH>0f) layoutIfRequested(canvasW,canvasH)
            selectionTrace?.takeIf { it.contentId==contentId }?.bindWindowIdentities(
                tiles.associate { it.id to it.feed.sourceStream.profileLabel })
            retirePlaybackOwners(remove.map { it.feed }, { it.release() }) {
                android.util.Log.w("PitwallPlayback","EXPANSION_REMOVAL_RELEASE_FAILED type=${it.javaClass.simpleName}")
            }
            if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                "CAMERA_EXPANSION_CONTINUES generation=${binding.atlas.generation} removed=${remove.size} visible=${tiles.size} " +
                    "stage=${if (handoff==null) "PREPARING" else "ARMED"} trace=${selectionTrace?.id}")
            showChrome()
            return true
        } finally {
            selectionTransitions.cancel(token)
        }
    }

    private fun projectFiniteArchiveSelection(
        contentId: Long,
        freed: List<Tile>,
        additions: Map<Channel, PlayInfo> = emptyMap(),
        pendingOffer: Boolean = false,
    ): List<Tile>? {
        fun decline(reason: String): List<Tile>? {
            selectionTrace?.takeIf { it.contentId == contentId }?.switchTiming?.projectionDeclined(reason)
            if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                "CAMERA_PROJECTION_DECLINED reason=$reason removed=${freed.size} incoming=${additions.size}")
            return null
        }
        // Only an already buffered, locally owned adaptive replay may defer retirement.
        val adaptive = singleDecoderScenePlayer?.archiveVideoGraph?.adaptiveVideoEligible == true
        if (adaptive && (controlledPlaybackExperiment || cameraPublication != null ||
            compositionReleaseGateOwner != null || playbackWork.retryPending)) return decline("PENDING_HANDOFF")
        val reserved = singleDecoderScenePlayer?.archiveVideoGraph?.reservedAtlasSlots != null
        val exchange = freed.isNotEmpty() && additions.isNotEmpty()
        if (exchange && (!adaptive || !pendingOffer || freed.any { it.pinned || it.id == bigTileId } ||
            pendingNamedLayout != null)) return decline("EXCHANGE_GUARD")
        if ((freed.isEmpty() && additions.isEmpty()) || freed.distinct().size != freed.size ||
            freed.any { it !in tiles || it.audible && (!adaptive || exchange) } || auth != AuthState.SIGNED_IN ||
            protectedRollingSceneActive || isTclG09() && !reserved || isLive || browsing || inPip || arranging ||
            handPlaced || laptopActive || radioOpen || singleDecoderFailure != null || focusTileId != null || activeNamedLayoutId != null ||
            layoutMode !in listOf(LayoutMode.GRID, LayoutMode.FEATURED) && !((reserved || adaptive) && layoutMode == LayoutMode.TV) ||
            (!pendingOffer && (busy || selectionTransitions.pending != null)) ||
            planRPreparationActive || benchmarkSeekPending || settings.compactClearAtlasTrial) return decline("LAYOUT_OR_ROUTE")
        val host = protectedCompositionHost ?: return decline("NO_HOST")
        val binding = clearSceneBinding ?: return decline("NO_BINDING")
        val archive = host.feed.archiveSceneSession ?: return decline("NO_ARCHIVE")
        val reservedSlots = host.feed.archiveVideoGraph?.reservedAtlasSlots
        val programme = tiles.singleOrNull { it.audible } ?: return decline("NO_PROGRAMME")
        val retained = tiles.filter { it !in freed }
        val priorProjection = activeClearProjection(binding.atlas)
        val transferProgramme = programme in freed
        val previouslyRemoved = priorProjection?.removed.orEmpty()
        // Re-show a hidden window only after receiving the same authorized offer
        // again. A new token, route, camera or licence follows normal preparation.
        val restored = additions.map { (channel, offer) ->
            val hidden = previouslyRemoved.singleOrNull { it.channel == channel } ?: return decline("NOT_INSTALLED")
            if (hidden.offer != offer) return decline("OFFER_CHANGED")
            hidden
        }
        val slots = if (exchange) RetainedArchiveProjection.exchangeSlot(
            tiles.map { it.id }, previouslyRemoved.map { it.id }, freed.map { it.id }, restored.map { it.id },
            binding.atlas.sourceLabels.size) ?: return decline("SLOT_MISMATCH") else null
        val finalOffers = retained.map { it.feed.sourceStream } + additions.values
        val retainedHeight = archive.selectedHeight.takeIf {
            adaptive || reservedSlots != null || finalOffers.size == 1 || priorProjection != null
        }
        val nextHostId = RetainedArchiveProjection.survivingHost(host.id, programme.id,
            tiles.map { it.id }, freed.mapTo(mutableSetOf()) { it.id }) ?: return decline("INVALID_SELECTION")
        val nextHost = retained.singleOrNull { it.id == nextHostId } ?: return decline("NO_SURVIVOR")
        val adopt = if (nextHost !== host) {
            if (!adaptive || exchange || compositionHandoffOwner != null || archiveAudioSelectionJob?.isActive == true ||
                nextHost.feed.isDescriptorOnly && !ownsDeferredSource(nextHost)) return decline("TRANSFER_GUARD")
            host.feed.stageArchiveHost(nextHost.feed, api.ascendon ?: return decline("AUTH_MISSING"),
                api.entitlement ?: return decline("ENTITLEMENT_MISSING"), userAgent) ?: return decline("INCOMPATIBLE_HOST")
        } else null
        if (tiles.any { it.contentId != contentId } ||
            bindingFor(binding.atlas) !== binding || !isInstalledClearSceneOwner(host.feed, binding.atlas) ||
            host.feed.installedArchiveProgrammeLabel != programme.feed.sourceStream.profileLabel ||
            !host.feed.player.isPlaying || !host.feed.hasCameraProgramme(mutedAll) ||
            !canRetainFiniteHost(contentId, finalOffers, allowSingleProjection = retainedHeight != null) ||
            finalOffers.size > feedSelectionLimit) return decline("OWNER_OR_PROGRAMME")
        val atlasLabels = binding.atlas.sourceLabels
        if (!fitsInstalledProjection(binding, archive, adaptive, reservedSlots, retainedHeight, retained, restored))
            return decline("QUALITY_OR_GEOMETRY")

        // Re-adding the last hidden source is a layout change even after the
        // timer fires, provided the original composition is still installed.
        // Never arm a splice from a set of cameras to that same set.
        val deadline = if (adaptive) {
            if (!binding.atlas.ownsReplay(host.feed, archive.sourceLabels)) return decline("STALE_REPLAY")
            val now = android.os.SystemClock.elapsedRealtime()
            val buffered = host.feed.player.totalBufferedDuration
            val speed = host.feed.player.playbackParameters.speed
            val retention = RetainedArchiveProjection.adaptiveRetention(
                now, priorProjection?.undoDeadlineMs, buffered, speed, archiveWorkThermalStatus,
                atlasLabels.size, finalOffers.size, previouslyRemoved.map { it.id }, restored.map { it.id },
                verifiedPartialReveal = priorProjection != null &&
                    stableClearScene?.first === binding.atlas && host.feed.hasRenderedFirstFrame &&
                    host.feed.activeVideoDecoderCount == 1 && observedActiveVideoDecoders == 1,
                outgoingCount = freed.size)
            if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                "CAMERA_UNDO_WINDOW sources=${atlasLabels.size} bufferedMs=$buffered thermal=$archiveWorkThermalStatus " +
                    "speed=$speed remainingMs=${RetainedArchiveProjection.retirementDeadline(now,retention?.retireAtMs,finalOffers.size)?.minus(now)} " +
                    "accepted=${retention != null} visibleAfter=${finalOffers.size}")
            if (retention == null) return decline("RETENTION_BUDGET")
            // A single visible feed should release the hidden atlas promptly.
            // A single survivor has no automatic multi-camera undo window.
            RetainedArchiveProjection.retirementDeadline(now,retention.retireAtMs,finalOffers.size)
        } else null

        // A selected onboard can own commentary while the broadcast owns
        // the decoder. Only transfer to an already attached track, after all
        // projection guards. Unsupported audio keeps the ordinary handoff.
        val removedOffers = freed.map { RemovedAtlasFeed(it.id, it.channel, it.feed.sourceStream) }
        val transition = if (pendingOffer) null else
            beginCameraSelection(binding, BatchSelectionIntent(freed.map { it.id }, emptyList()))
        if (transition != null && !selectionTransitions.isPending(transition)) return emptyList()
        val staged = mutableListOf<Tile>()
        try {
            restored.forEach { hidden ->
                val feed = newFeed(hidden.offer, startWithVideo = false, deferClearOrdinaryPrepare = true,
                    installedProjection = adaptive && !controlledPlaybackExperiment)
                staged += Tile(hidden.id, contentId, hidden.channel, feed)
                trackDeferredSource(feed, contentId, hidden.channel)
                feed.setAudible(false)
                feed.suspendForArchiveComposition()
            }
            // No audio mutation before the transition is accepted for staging.
            // A failed descriptor allocation must leave the incumbent audible.
            if (transferProgramme && !transferAttachedProgramme(host.feed, nextHost)) return decline("AUDIO_HANDOFF")
            if (!pendingOffer) playbackWork.cancelOffer()
            playbackWork.cancelRetry()
            cancelPickerWarmup()
            if (adopt != null) {
                // Retire the parked survivor shell with the removed tile.
                // Capture original identities above so Undo restores the old offer.
                val decoder = host.feed
                val parked = nextHost.feed
                adopt()
                host.feed = parked
                nextHost.feed = decoder
                protectedCompositionHost = nextHost
                if (protectedCompositionAudioMaster === host) protectedCompositionAudioMaster = nextHost
                if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                    "CAMERA_HOST_RETAINED from=${host.id} to=${nextHost.id} generation=${binding.atlas.generation}")
            }
            freed.forEach { tile ->
                if (audioHint === tile) audioHint = null
                if (targetTile === tile) targetTile = null
                if (bigTileId == tile.id) bigTileId = null
                tile.layoutMotion?.cancel()
            }
            // Publish one list mutation for a batch, especially 7 → 1. No
            // intermediate tile sets should invalidate the picker or scene.
            if (freed.isNotEmpty()) tiles.removeAll(freed)
            if (pendingOffer && additions.isEmpty()) selectionTrace?.takeIf { it.contentId == contentId }?.let {
                selectionFeedbackTrace = it
            }
            if (slots != null) {
                // Preserve position, never the outgoing crop identity. Insert
                // replacements in visual order after all removals.
                for ((index, position) in slots.withIndex().sortedBy { it.value }) {
                    val outgoing = freed[index]
                    val incoming = staged[index]
                    incoming.x = outgoing.x
                    incoming.y = outgoing.y
                    incoming.w = outgoing.w
                    incoming.h = outgoing.h
                    incoming.z = outgoing.z
                    incoming.hasLayoutSlot = outgoing.hasLayoutSlot
                    tiles.add(position, incoming)
                }
                staged.drop(slots.size).forEach { tile -> tiles.add(tile); raise(tile) }
                nativeArchiveTiles = tiles.toList()
            } else {
                staged.forEach { tile -> tiles.add(tile); raise(tile) }
                nativeArchiveTiles = nativeArchiveTiles.filter { it in retained } + staged
            }
            tileMenu = null
            handPlaced = false
            val hidden = (previouslyRemoved - restored.toSet()) + removedOffers
            val projection = ClearProjection(binding.atlas.generation, tiles.map { it.id }.toSet(),
                System.nanoTime(), hidden, undoDeadlineMs = deadline?.takeIf { hidden.isNotEmpty() })
            clearProjection = projection
            if (adaptive) scheduleCameraRetirement(nextHost, projection)
            submittedClearScene = null
            stableClearScene = null
            selectionTrace?.takeIf { it.contentId == contentId }?.bindWindowIdentities(
                tiles.associate { it.id to it.feed.sourceStream.profileLabel })
            requestFeedSelectionLayout(removedFeeds = freed.isNotEmpty())
            if (canvasW > 0f && canvasH > 0f) layoutIfRequested(canvasW, canvasH)
            if (transition != null) selectionTransitions.accept(transition)
            retirePlaybackOwners(freed.map { it.feed }, { it.release() }) { error ->
                android.util.Log.w("PitwallPlayback", "PROJECTED_REMOVAL_RETIRE_FAILED type=${error.javaClass.simpleName}")
            }
            showChrome()
            selectionTrace?.takeIf { it.contentId == contentId }?.switchTiming
                ?.projectionCommitted(binding.atlas.generation, staged.size, tiles.size)
            android.util.Log.i("PitwallPlayback", "A25_PROJECTED_CLEAR_SELECTION generation=${binding.atlas.generation} " +
                "visible=${tiles.size} restored=${staged.size} atlas=${binding.atlas.sourceLabels.size} decoder=$observedActiveVideoDecoders")
            return staged
        } finally {
            if (transition != null) selectionTransitions.cancel(transition)
            retirePlaybackOwners(staged.filter { it !in tiles }.map { it.feed }, { it.release() }) { error ->
                android.util.Log.w("PitwallPlayback", "PROJECTED_ADDITION_RETIRE_FAILED type=${error.javaClass.simpleName}")
            }
        }
    }

    private fun currentCameraRetirement(contentId: Long): ClearProjection? {
        val projection = clearProjection ?: return null
        if (!playbackWork.ownsCameraRetirement(projection.retirement) ||
            qualityRestartPending || benchmarkSeekPending || busy || selectionTransitions.pending != null ||
            playbackWork.retryPending || auth != AuthState.SIGNED_IN || isLive || inPip || browsing ||
            castingActive || castBusy || castPlaybackHandedOff || externalDisplayActive ||
            externalDisplayRequested || replayClipRunning || replayClipRequested ||
            decoderMode != DecoderMode.SINGLE || tiles.any { it.contentId != contentId }) return null
        val owner = singleDecoderScenePlayer ?: return null
        if (owner.archiveVideoGraph?.adaptiveVideoEligible != true ||
            protectedCompositionHost?.feed !== owner) return null
        return activeClearProjection(owner.installedArchiveAtlas)?.takeIf { it === projection }
    }

    /** A visible edit takes priority over rebuilding the same replay with fewer
     * sources. Only revoke unclaimed preflight. Keep the installed decoder,
     * offer checks and original retirement deadline, including on dismissal. */
    private fun prioritizeCameraEdit(contentId: Long, selected: Collection<Channel>? = null) {
        if (!isLive && tiles.firstOrNull()?.contentId == contentId)
            benchmarkPlaybackOwner?.anticipateArchiveEdit()
        if (!archiveCompositionStarting || cameraPublication != null) return
        val projection = currentCameraRetirement(contentId) ?: return
        if (selected != null && projection.removed.none { it.channel in selected }) return
        val host = protectedCompositionHost ?: return
        val owner = runningClearProgramme(contentId) ?: return
        if (!app.grandvisor.tiled.retainIncumbentDuringSupersession(
                owner === host.feed && owner.archiveSceneSession != null, owner.hasRenderedFirstFrame,
                owner.activeVideoDecoderCount, observedActiveVideoDecoders,
                compositionHandoffOwner != null, compositionReleaseGateOwner != null)) return
        if (!playbackWork.yieldCameraRetirement(projection.retirement) {
                archiveCompositionStarting = false
                invalidateCompositionDiagnostic()
            }) return
        if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
            "CAMERA_UNDO_YIELD generation=${projection.generation} hidden=${projection.removed.size}")
        if (clearProjection === projection && protectedCompositionHost === host && playbackWork.capture == null)
            scheduleCameraRetirement(host, projection, resume = true)
    }

    private var retentionPressureUntilMs = 0L
    internal fun onPlaybackMemoryPressure() {
        retentionPressureUntilMs = android.os.SystemClock.elapsedRealtime() + RetainedArchiveProjection.UNDO_MS
        cancelPickerWarmup()
        val projection = clearProjection ?: return
        val host = protectedCompositionHost ?: return
        if (projection.undoDeadlineMs != null && !archiveCompositionStarting)
            scheduleCameraRetirement(host,projection,resume=true)
    }

    private fun scheduleCameraRetirement(host: Tile, projection: ClearProjection, resume: Boolean = false) {
        cameraUndoJob?.cancel()
        cameraUndoJob = null
        val deadline = projection.undoDeadlineMs ?: return
        val selectionId = selectionTrace?.id
        val scheduled = android.os.SystemClock.elapsedRealtime()
        if (!resume) selectionTrace?.switchTiming?.projected(projection.removed.size,deadline - scheduled)
        val owner = host.feed
        val atlas = owner.installedArchiveAtlas ?: return
        val graph = owner.archiveSceneSession ?: return
        cameraUndoJob = scope.launch {
            kotlinx.coroutines.yield() // finish the visible layout transaction before starting retirement
            val audioWait = RetainedArchiveProjection.AudioWait()
            var reportedPickerHold=false
            val pause = graph.deferOptionalForCameraChange(owner.player.totalBufferedDuration,
                if (projection.tileIds.size==1) null else
                    (deadline - android.os.SystemClock.elapsedRealtime()).coerceIn(1L,RetainedArchiveProjection.UNDO_MS))
            try {
                while (clearProjection === projection && singleDecoderScenePlayer === owner &&
                    owner.archiveSceneSession === graph && owner.installedArchiveAtlas === atlas &&
                    tiles.size == projection.tileIds.size && tiles.all { it.id in projection.tileIds }) {
                    val now=android.os.SystemClock.elapsedRealtime()
                    val grace = RetainedArchiveProjection.dispatchGraceMs(now-projection.installedAtMs,
                        tiles.size, owner.player.totalBufferedDuration, owner.recoveringProgramme,
                        owner.player.playbackParameters.speed, now<retentionPressureUntilMs || !owner.player.isPlaying,
                        if (now-projection.installedAtMs in 0L until 150L)
                            owner.archiveVideoGraph?.unreadCuts()?.firstOrNull()?.let { it/1000L-owner.player.currentPosition }
                        else null)
                    if (grace>0L) {
                        kotlinx.coroutines.delay(grace)
                        continue
                    }
                    val remaining = deadline - now
                    if (remaining > 0 && now >= retentionPressureUntilMs &&
                        archiveWorkThermalStatus in 0..2 &&
                        owner.player.playbackParameters.speed == 1f &&
                        owner.player.totalBufferedDuration >= remaining + 4_000L) {
                        kotlinx.coroutines.delay(minOf(remaining,250L))
                        continue
                    }
                    // The capture path applies the bounded programme-read guard
                    // at media admission. Do not spend a second reserve waiting
                    // before even checking the surviving camera's cached inputs.
                    // Never replace a newer edit, seek, transfer or route.
                    // Browsing the picker indefinitely cannot keep hidden video alive.
                    // An edit can still yield this work until handoff is claimed.
                    val selectedMs=picker?.undoReservation?.remainingMs(projection.retirement,
                        now,projection.installedAtMs,deadline,owner.player.totalBufferedDuration,
                        owner.player.playbackParameters.speed,now<retentionPressureUntilMs ||
                            archiveWorkThermalStatus !in 0..2 || !playing || !owner.player.isPlaying || owner.recoveringProgramme || owner.buffering) ?: 0L
                    if (selectedMs>0L) {
                        if (!reportedPickerHold && DiagnosticLogs.recording) {
                            reportedPickerHold=true
                            android.util.Log.i("PitwallPlayback","CAMERA_PICKER_RETAIN selection=$selectionId " +
                                "ageMs=${now-projection.installedAtMs} remainingMs=$selectedMs")
                        }
                        audioWait.suspendClock()
                        kotlinx.coroutines.delay(minOf(selectedMs,50L))
                        continue
                    }
                    val editing = picker != null && now>=retentionPressureUntilMs && RetainedArchiveProjection.holdForPicker(
                        now, projection.installedAtMs, deadline, owner.player.totalBufferedDuration, owner.recoveringProgramme)
                    if (!playing || !owner.player.isPlaying || editing || !planA22SelectionSettled || cameraPublication != null || inPip ||
                        castingActive || castBusy || castPlaybackHandedOff || externalDisplayActive ||
                        externalDisplayRequested || replayClipRunning || replayClipRequested ||
                        controlledPlaybackExperiment) {
                        audioWait.suspendClock()
                        // A one-camera retirement must not wait another quarter
                        // second after a transient handoff fence clears.
                        kotlinx.coroutines.delay(if (editing) 50L else if (tiles.size==1 && playing && picker==null &&
                            android.os.SystemClock.elapsedRealtime()-scheduled<1000L) 16L else 250L)
                        continue
                    }
                    if (activeClearProjection(atlas) === projection && host in tiles &&
                        host.feed === owner && !protectedRollingSceneActive && !isLive &&
                        decoderMode == DecoderMode.SINGLE) {
                        val requested = tiles.singleOrNull { it.audible }?.feed?.sourceStream?.profileLabel
                        if (requested == null || requested != owner.installedArchiveProgrammeLabel) {
                            // TrackSelectionOverride is asynchronous. A transient
                            // mismatch must not strand an obsolete multi-feed graph.
                            if (!audioWait.expired(android.os.SystemClock.elapsedRealtime())) {
                                kotlinx.coroutines.delay(32L)
                                continue
                            }
                            recordPlaybackActionError("RETIREMENT_AUDIO_UNCONFIRMED","Programme track did not settle")
                            break
                        }
                        android.util.Log.i("PitwallPlayback","CAMERA_UNDO_RETIRE hidden=${projection.removed.size} " +
                            "selection=$selectionId deferredMs=${android.os.SystemClock.elapsedRealtime() - scheduled}")
                        startArchiveSingleDecoderComposition(host.contentId, preserveProgrammeOnSelection = true,
                            retirement = projection.retirement)
                    }
                    break
                }
            } finally { pause?.close() }
        }
    }

    private suspend fun awaitCameraPublication(current: () -> Boolean): Boolean {
        val fence = cameraPublication
        val owner = compositionHandoffOwner ?: compositionReleaseGateOwner
        val ready = if (fence == null && owner == null) current()
        else if (fence != null) {
            val graph = singleDecoderScenePlayer?.archiveVideoGraph ?: return false
            app.grandvisor.tiled.ArchiveCameraChange.awaitPublication(fence, {
                current() && singleDecoderScenePlayer?.archiveVideoGraph === graph
            })
        } else {
            app.grandvisor.tiled.ArchiveCameraChange.awaitTransfer(checkNotNull(owner),
                current = { current() && playbackWork.capture === owner },
                handoff = { compositionHandoffOwner }, release = { compositionReleaseGateOwner })
        }
        if (ready && cameraPublication == null && compositionHandoffOwner == null &&
            compositionReleaseGateOwner == null) {
            // Releasing the old codec and installing a graph do not prove
            // that its replacement has produced a picture. This includes
            // edits arriving after both transfer gates have already cleared.
            if (castPlaybackHandedOff || castingActive || externalDisplayActive) return current()
            val feed = protectedRollingScenePlayer ?: singleDecoderScenePlayer ?: return current()
            val installedPlayer = feed.playerOrNull
            val scene = currentInstalledSceneBinding()
            val capture = playbackWork.capture
            if (app.grandvisor.tiled.ArchiveCameraChange.awaitInstalledPicture(
                    current = {
                        current() && playbackWork.capture === capture &&
                            currentInstalledSceneBinding() === scene &&
                            (protectedRollingScenePlayer ?: singleDecoderScenePlayer) === feed &&
                            cameraPublication == null && compositionHandoffOwner == null &&
                            compositionReleaseGateOwner == null && installedPlayer != null &&
                            feed.playerOrNull === installedPlayer && installedPlayer.playerError == null
                    },
                    firstFrame = { feed.hasRenderedFirstFrame },
                    filling = { composedArchiveFillingBuffer },
                    decoders = {
                        val total = observedActiveVideoDecoders
                        if (total == 1) feed.activeVideoDecoderCount else total
                    },
                )) return true
        }
        if (current()) {
            recordPlaybackActionError("CAMERA_PUBLICATION", "Prior camera change did not settle")
            message = "Camera change could not be confirmed. The previous selection was kept."
        }
        return false
    }

    /** Resolve every replacement offer before touching the current selection.
     * The F1 PLAY mutex still owns authorization. Never stage a video decoder;
     * the final selection is committed without a suspension on the UI owner.
     * Failed offers leave the selected players and atlas intact. */
    internal fun applyPickedFeedBatch(contentId:Long, freed:List<Tile>, adds:List<Channel>, fromStart:Boolean,
                                      actionTrace:SelectionPresentationTrace? = null,
                                      allowClearProjection:Boolean = true) {
        if (allowClearProjection && adds.isEmpty() && !fromStart &&
            (hideDuringExpansion(contentId,freed) || projectFiniteArchiveSelection(contentId,freed)!=null)) return
        val snapshot = tiles.map { it.id to it.feed }
        val single = playbackDecoderPreference == DecoderMode.SINGLE
        val finalCount = tiles.size - freed.size + adds.size
        if (finalCount !in 0..feedSelectionLimit ||
            settings.decoderMode == DecoderMode.SINGLE && tiles.any { it.contentId != contentId }) {
            message = "Choose compatible feeds within the current decoder limit."
            return
        }
        if (finalCount == 0) { stopAll(); return }
        val plan = FeedSelectionBatch.plan(freed, adds)
        val transition = beginCameraSelection(currentInstalledSceneBinding(),
            BatchSelectionIntent(freed.map { it.id }, adds.toList()))
        if (!selectionTransitions.isPending(transition)) return
        val selectionJob = taskWithJob("Updating selected feeds", playbackOffer = true) {
            fun currentSelection() = selectionTransitions.isPending(transition) &&
                snapshot == tiles.map { it.id to it.feed } &&
                single == (playbackDecoderPreference == DecoderMode.SINGLE)
            if(!currentSelection())return@taskWithJob
            val failures = mutableListOf<String>()
            val offers = linkedMapOf<Channel,PlayInfo>()
            for (channel in adds) {
                val stream = try {
                    streamFor(contentId, channel, failures,
                        standalone = isTclG09() && finalCount == 1, actionTrace = actionTrace)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (currentSelection()) rejectFeedOffer(actionTrace,
                        "The requested feeds could not be selected. Current feeds are still playing.",
                        feedOfferFailure(channel, error))
                    return@taskWithJob
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!currentSelection()) return@taskWithJob
                offers[channel] = stream
            }
            if (allowClearProjection && freed.isEmpty() && !fromStart && failures.isEmpty() &&
                projectFiniteArchiveSelection(contentId, emptyList(), offers, pendingOffer = true) != null) {
                selectionTransitions.accept(transition)
                return@taskWithJob
            }
            val replacementOffers = linkedMapOf<Tile,Pair<Channel,PlayInfo>>()
            plan.replacements.forEach { (tile, channel) ->
                replacementOffers[tile] = channel to offers.getValue(channel)
            }
            // TCL's shared PLAY may supersede its standalone authorization.
            // Treat any affected survivor as part of the same replacement,
            // not as another asynchronous switch.
            val shared = sessions[contentId]
            if (isTclG09() && shared != null && finalCount > 1) {
                tiles.filter { it.contentId == contentId && it !in freed &&
                    it.feed.sourceStream.playerType == "player_bm" }.forEach { tile ->
                    replacementOffers[tile] = tile.channel to shared.channelStream(tile.channel, contentId)
                }
            }
            if (isTclG09() && finalCount == 1 && adds.isEmpty() && !castingActive) {
                val remaining = tiles.singleOrNull { it !in plan.removals }
                if (remaining != null && remaining.feed.sourceStream.playerType == "player_tm") {
                    // This is an optional compatibility improvement. Failure
                    // must not prevent the user from removing other feeds.
                    val standalone = try {
                        streamFor(remaining.contentId, remaining.channel, failures, standalone = true, actionTrace = actionTrace)
                    } catch (cancelled:kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_:Exception) { null }
                    if (standalone != null) replacementOffers[remaining] = remaining.channel to standalone
                }
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!currentSelection()) return@taskWithJob
            if (single && !fromStart &&
                !awaitCameraPublication(::currentSelection)) return@taskWithJob
            // A tile closed during a handoff could not project against the old
            // owner. Retry once on the now published binding before rebuilding.
            if (single && allowClearProjection && adds.isEmpty() && !fromStart &&
                replacementOffers.isEmpty() && currentSelection() &&
                projectFiniteArchiveSelection(contentId,freed,pendingOffer=true)!=null) {
                selectionTransitions.accept(transition)
                return@taskWithJob
            }
            // Keep the outgoing rolling atlas installed while the surviving
            // feeds are validated. No offer or licence may be substituted.
            if (single && !fromStart && adds.isEmpty() && replacementOffers.isEmpty() &&
                !isLive && !needsDeferredModeRestore() && protectedRollingSceneActive &&
                protectedCompositionAudioMaster?.let(::localProgrammeMayAdvance) == true &&
                tiles.all { it.contentId == contentId } && tiles.singleOrNull { it.audible } === protectedCompositionAudioMaster &&
                canRetainRollingHost(contentId,tiles.map { it.feed.sourceStream },backendConfirmed=true)) {
                val retiring = freed.map { it.id }.toSet()
                val successor = protectedCompositionAudioMaster?.takeIf { it in freed }?.let { old ->
                    tiles.firstOrNull { it !in freed && it !== protectedCompositionHost &&
                        alignedRollingProgramme(old,it) }
                }
                val survivors = app.grandvisor.tiled.ArchiveCameraChange.rollingSurvivors(
                    tiles.map { it.id },retiring,protectedCompositionHost?.id,protectedCompositionAudioMaster?.id,successor?.id)
                if (survivors != null) {
                    if (!selectionTransitions.accept(transition)) return@taskWithJob
                    playbackWork.cancelRetry()
                    startRollingArchiveSingleDecoderComposition(contentId,0,actionTrace?.id,retiring,transition,successor?.id)
                    return@taskWithJob
                }
            }
            val clock = leaderTile()?.feed?.player
            val start = if (castPlaybackHandedOff) {
                if (isLive) C.TIME_UNSET else castFramePositionMs.coerceAtLeast(0L)
            } else if (clock?.isCurrentMediaItemLive == true) C.TIME_UNSET
                else clock?.currentPosition?.coerceAtLeast(0L) ?: C.TIME_UNSET
            val finalStreams = tiles.filter { it !in plan.removals }.map {
                replacementOffers[it]?.second ?: it.feed.sourceStream
            } + plan.additions.map { offers.getValue(it) }
            val prospectiveChanged = (plan.removals + replacementOffers.keys).toSet()
            if (!fromStart && prospectiveChanged.none { it.audible || it === protectedCompositionHost } &&
                rejectIncompatibleProgrammeSelection(contentId,finalStreams)) return@taskWithJob
            val adaptiveSingle = allowClearProjection && !fromStart && finalStreams.size == 1 &&
                singleDecoderScenePlayer?.archiveVideoGraph?.adaptiveVideoEligible == true
            // A batch can replace, remove and reveal in one transaction.
            // Only bypass preparation for the exact currently authorized atlas.
            if (single && allowClearProjection && !fromStart && failures.isEmpty() &&
                freed.isNotEmpty() && offers.isNotEmpty() && offers.size == adds.size &&
                replacementOffers.size == plan.replacements.size && currentSelection() &&
                projectFiniteArchiveSelection(contentId, freed, offers, pendingOffer = true) != null) {
                selectionTransitions.accept(transition)
                return@taskWithJob
            }
            val prospectiveKeepHost = (finalStreams.size >= 2 || adaptiveSingle) &&
                canRetainFiniteHost(contentId, finalStreams) &&
                prospectiveChanged.all { canRetainFiniteHost(contentId,finalStreams,it) }
            val staged = linkedMapOf<Tile,Pair<Channel,FeedPlayer>>()
            val stagedAdds = mutableListOf<Pair<Channel,FeedPlayer>>()
            // Verified retained finite host only: hold the authorized offer as
            // a descriptor until all synchronous selection guards have passed.
            // Other routes still construct and prove their ordinary timeline.
            val deferredReplacements = linkedMapOf<Tile,Pair<Channel,PlayInfo>>()
            val deferredAdds = mutableListOf<Pair<Channel,PlayInfo>>()
            fun stage(channel:Channel, stream:PlayInfo, register:(FeedPlayer)->Unit):FeedPlayer {
                val feed = newFeed(stream,start,startWithVideo=false,
                    preferFastStart=contentId in knownArchiveContentIds,
                    deferClearOrdinaryPrepare=deferOrdinaryClearSource(prospectiveKeepHost,stream))
                return configureStagedPlaybackOwner(feed,register) {
                    trackDeferredSource(it,contentId,channel)
                    it.playerOrNull?.playWhenReady=false
                    it.setAudible(false)
                }
            }
            var previewOwner: RemovalPreview? = null
            var previewProgramme: Tile? = null
            try {
                // No new PLAY request. Stage the original authorized direct source without
                // tracks while the current finite atlas still presents the retained camera.
                val directSurvivor = if (!prospectiveKeepHost && single && adds.isEmpty() && finalCount == 1)
                    tiles.singleOrNull { it !in plan.removals }?.takeIf(::canStageDirectSurvivor) else null
                if (directSurvivor != null) {
                    val host = checkNotNull(singleDecoderScenePlayer)
                    val incumbent = directSurvivor.feed
                    val source = incumbent.sourceStream
                    val atlas = checkNotNull(host.installedArchiveAtlas)
                    val origin = host.windowStartMs()
                    val quality = qualityFor(directSurvivor)
                    // When the removed host is also audible, an already attached
                    // survivor track lets the existing atlas fill the screen now.
                    val outgoing = plan.removals.singleOrNull { it.audible && it.feed === host }
                    if (outgoing != null && !directSurvivor.audible && !fromStart &&
                        replacementOffers.isEmpty() && host.archiveVideoGraph?.adaptiveVideoEligible == true &&
                        host.installedArchiveProgrammeLabel == outgoing.feed.sourceStream.profileLabel &&
                        transferAttachedProgramme(host, directSurvivor)) previewProgramme = outgoing
                    val preview = RemovalPreview(atlas, directSurvivor)
                    removalPreview = preview
                    previewOwner = preview
                    if (presentedSurvivor(atlas) != null && canvasW > 0f && canvasH > 0f) {
                        selectionTrace?.takeIf { it.contentId==contentId }?.bindWindowIdentities(
                            mapOf(directSurvivor.id to incumbent.sourceStream.profileLabel))
                        layoutRequest++
                        layoutIfRequested(canvasW, canvasH)
                    }
                    var candidate: FeedPlayer? = null
                    try {
                        val next = stage(directSurvivor.channel,source) { candidate = it }
                        fun current() = currentSelection() && directSurvivor.feed === incumbent &&
                            singleDecoderScenePlayer === host && host.installedArchiveAtlas === atlas &&
                            canStageDirectSurvivor(directSurvivor) && qualityFor(directSurvivor) == quality &&
                            origin != null && origin == host.windowStartMs()
                        val ready = awaitPreparedTimelines(listOf(next), 2_000L, ::current, "Direct survivor")
                        if (!current()) throw kotlinx.coroutines.CancellationException("Removal superseded")
                        if (ready && next.windowStartMs() == origin && !next.player.isCurrentMediaItemLive) {
                            next.player.seekTo(host.player.currentPosition.coerceAtLeast(0L))
                            staged[directSurvivor] = directSurvivor.channel to next
                            candidate = null
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        android.util.Log.w("PitwallPlayback","REMOVE_PREPARATION_DECLINED type=${error.javaClass.simpleName}")
                    } finally {
                        candidate?.release()
                    }
                }
                replacementOffers.forEach { (tile, offer) ->
                    if (deferOrdinaryClearSource(prospectiveKeepHost, offer.second))
                        deferredReplacements[tile] = offer
                    else stage(offer.first,offer.second) { staged[tile] = offer.first to it }
                }
                plan.additions.forEach { channel ->
                    val stream = offers.getValue(channel)
                    if (deferOrdinaryClearSource(prospectiveKeepHost, stream)) deferredAdds += channel to stream
                    else {
                        val feed = stage(channel,stream) { stagedAdds += channel to it }
                        if (fromStart && start == C.TIME_UNSET && tiles.isEmpty()) feed.startFromBeginning()
                    }
                }
                val changed = (plan.removals + staged.keys + deferredReplacements.keys).toSet()
                val keepHost = (finalStreams.size >= 2 || adaptiveSingle) &&
                    canRetainFiniteHost(contentId, finalStreams) &&
                    changed.all { canRetainFiniteHost(contentId,finalStreams,it) }
                if (!keepHost && (deferredReplacements.isNotEmpty() || deferredAdds.isNotEmpty() ||
                    staged.values.any { it.second.deferredClearOrdinarySource } ||
                    stagedAdds.any { it.second.deferredClearOrdinarySource }))
                    throw kotlinx.coroutines.CancellationException("Deferred source owner lost incumbent")
                val priorAudio = tiles.firstOrNull { it.audible }
                // A rolling atlas can lose the non-audible tile that owns
                // video. Keep the independent, unchanged programme clock.
                val rollingProgramme = priorAudio?.takeIf {
                    single && !keepHost && !fromStart && finalCount >= 2 &&
                        protectedRollingSceneActive && protectedCompositionAudioMaster === it &&
                        changed.any { tile -> tile === protectedCompositionHost } && it !in changed && localProgrammeMayAdvance(it)
                }?.feed?.playerOrNull?.takeIf { it.isPlaying }
                // Batch changes need the same non-destructive timeline gate
                // as individual replacements, including when reducing to a
                // single feed. All candidates are silent, video-disabled.
                val candidates=staged.values.map{it.second}+stagedAdds.map{it.second}
                if(single&&!keepHost&&directSurvivor==null&&candidates.isNotEmpty()&&
                    (singleDecoderSceneActive||protectedRollingSceneActive)&&
                    protectedCompositionHost?.feed?.hasRenderedFirstFrame==true&&
                    observedActiveVideoDecoders==1&&!castingActive&&!castBusy&&!castPlaybackHandedOff&&
                    !externalDisplayActive&&!externalDisplayRequested&&!replayClipRunning&&!replayClipRequested){
                    val previousHost=protectedCompositionHost
                    val previousHostFeed=previousHost?.feed
                    val programme=leaderTile()?.feed
                    val qualities=candidates.map{settings.videoQualityForFeed(it.sourceStream.profileLabel)}
                    fun currentBatch()=currentSelection()&&protectedCompositionHost===previousHost&&
                        previousHost?.feed===previousHostFeed&&leaderTile()?.feed===programme&&
                        candidates.map{settings.videoQualityForFeed(it.sourceStream.profileLabel)}==qualities&&
                        !castingActive&&!castBusy&&!castPlaybackHandedOff&&
                        !externalDisplayActive&&!externalDisplayRequested&&!replayClipRunning&&!replayClipRequested
                    val ready=awaitPreparedTimelines(candidates,8_000L,::currentBatch,"Batch replacement")
                    if(!currentBatch())throw kotlinx.coroutines.CancellationException("Batch replacement superseded")
                    candidates.forEach{candidate->
                        candidate.player.playerError?.let{throw IOException("Replacement programme could not be prepared",it)}
                    }
                    if(!ready)throw IOException("Replacement timelines are not ready; previous playback retained")
                    if(programme!=null&&!programme.player.isCurrentMediaItemLive){
                        val origin=programme.windowStartMs()
                        val target=programme.player.currentPosition.coerceAtLeast(0L)
                        candidates.forEach{candidate->
                            if(!candidate.player.isCurrentMediaItemLive&&origin!=null&&origin>0L&&
                                origin==candidate.windowStartMs())candidate.player.seekTo(target)
                        }
                    }
                }
                // Tile currently requires a FeedPlayer. Materialize idle shells
                // only after the incumbent and exact selection were rechecked;
                // never open their source manifests on this retained route.
                if (!currentSelection()) throw kotlinx.coroutines.CancellationException("Batch selection superseded")
                deferredReplacements.forEach { (tile, offer) ->
                    stage(offer.first,offer.second) { staged[tile] = offer.first to it }
                }
                deferredAdds.forEach { (channel, stream) ->
                    stage(channel,stream) { stagedAdds += channel to it }
                }
                stagedAdds.sortBy { (channel, _) -> plan.additions.indexOf(channel) }
                if (!currentSelection() || keepHost &&
                    (!canRetainFiniteHost(contentId, finalStreams) ||
                        changed.any { !canRetainFiniteHost(contentId, finalStreams, it) }))
                    throw kotlinx.coroutines.CancellationException("Batch incumbent changed before commit")
                // All staged feeds have video disabled. Only now retire
                // obsolete capture ownership and the changed source players.
                if (previewOwner != null && removalPreview === previewOwner) removalPreview = null
                endArrange()
                invalidateCompositionDiagnostic()
                playbackWork.cancelRetry()
                cancelControlSeek()
                if (keepHost) {
                    // A benchmark batch can add cameras without revoking any offer.
                    // Let prepareCapture arbitrate overlap just as for picker additions.
                    val pureRollingAddition = single && protectedRollingSceneActive &&
                        !fromStart && changed.isEmpty() && stagedAdds.isNotEmpty()
                    if (!pureRollingAddition) playbackWork.cancelCapture()
                    nativeArchiveTiles = nativeArchiveTiles.filter { it !in changed }
                } else if (protectedCompositionHost != null || archiveCompositionStarting || playbackWork.captureJob != null) {
                    restoreCompositionForSelection(keepSourceVideoDisabled=single,
                        restoreOnly=tiles.filter { it !in changed }.toSet(),ownsSelection=::currentSelection)
                }
                if (single) decoderMode = DecoderMode.SINGLE
                val preview = if (single && !keepHost && finalCount>=2 && !castPlaybackHandedOff &&
                    !castingActive && !castBusy && protectedCompositionHost==null &&
                    observedActiveVideoDecoders==1) {
                    renderedDirectSurvivor(tiles.filter { it !in changed })
                } else null
                rememberDirectPreviewGeometry(preview)
                singleDecoderFallbackTileId = preview?.id
                if (single && finalCount>=2 && !keepHost) tiles.forEach {
                    if (it !== preview) {
                        it.feed.setProtectedCompositionVideoRole(false,1,1)
                        val keepProgramme = rollingProgramme != null && it === priorAudio &&
                            it.feed.playerOrNull === rollingProgramme && localProgrammeMayAdvance(it) &&
                            rollingProgramme.playWhenReady
                        it.feed.playerOrNull?.playWhenReady=keepProgramme ||
                            (preview != null && it !in changed && it.audible && playing)
                    }
                }
                // Retire the old players before granting their replacements
                // any video role. Reuse tile identity/geometry for swaps.
                for ((tile, replacement) in staged) {
                    tile.feed.release()
                    tile.feed = replacement.second
                    tile.channel = replacement.first
                }
                for (tile in plan.removals) {
                    if (audioHint === tile) audioHint=null
                    if (targetTile === tile) targetTile=null
                    if (focusTileId==tile.id) focusTileId=null
                    if (bigTileId==tile.id) bigTileId=null
                    tile.layoutMotion?.cancel()
                    tile.feed.release()
                    tiles.remove(tile)
                }
                if (adds.isEmpty() && actionTrace != null && selectionTrace === actionTrace &&
                    freed.isNotEmpty() && freed.none { it in tiles }) selectionFeedbackTrace = actionTrace
                stagedAdds.forEach { (channel, feed) ->
                    val tile=Tile(nextTileId++,contentId,channel,feed)
                    tiles.add(tile);raise(tile)
                }
                tileMenu=null
                if (plan.additions.isNotEmpty() || plan.removals.isNotEmpty()) {
                    focusTileId=null
                    handPlaced=false
                }
                val audio=priorAudio?.takeIf { it in tiles } ?: tiles.first()
                if (!keepHost) setAudio(audio)
                else applyCaptionPreference()
                leaderTile()?.contentId?.takeIf { it!=timingContentId }?.let(::loadTiming)
                requestFeedSelectionLayout(plan.removals.isNotEmpty())
                if (settings.decoderMode == DecoderMode.SINGLE) decoderMode = playbackDecoderPreference
                if (playbackDecoderPreference == DecoderMode.SINGLE && (tiles.size>=2 || keepHost && adaptiveSingle)) {
                    if (preview != null) preview.feed.playerOrNull?.playWhenReady=playing
                    applyVideoBudget()
                    startArchiveSingleDecoderComposition(contentId, actionTrace = actionTrace,
                        allowPersistentVideoSplice = allowClearProjection, preserveProgrammeOnSelection = true)
                } else {
                    singleDecoderFailure=null
                    tiles.forEach {
                        it.feed.clearProtectedCompositionVideoRole()
                        it.feed.playerOrNull?.playWhenReady=playing&&!castPlaybackHandedOff
                    }
                    applyVideoBudget()
                }
                if (failures.isNotEmpty()) message=failures.joinToString("\n")
                selectionTransitions.accept(transition)
                showChrome()
            } finally {
                // A constructor or retirement failure cannot leak a staged
                // player that was never transferred into the selection.
                if (previewOwner != null && removalPreview === previewOwner) {
                    removalPreview = null
                    previewProgramme?.let { prior ->
                        if (prior in tiles && prior.feed.installedArchiveAtlas === previewOwner.atlas &&
                            previewOwner.survivor.audible && currentSelection()) transferAttachedProgramme(prior.feed, prior)
                    }
                    layoutRequest++
                }
                val installed=tiles.map { it.feed }.toSet()
                retirePlaybackOwners((staged.values.map { it.second }+stagedAdds.map { it.second })
                    .filter { it !in installed }, { it.release() }) { error ->
                    android.util.Log.w("PitwallPlayback","BATCH_STAGED_RELEASE_FAILED type=${error.javaClass.simpleName}")
                }
            }
        }
        selectionJob.invokeOnCompletion { selectionTransitions.cancel(transition) }
    }

    /** Replay composition is a finite on-demand source, not a moving live capture window. */
    private val rollingRouteHint = ArchiveRollingRouteHint<FeedPlayer>()

    private suspend fun prepareArchiveVideoSplice(
        host: FeedPlayer,
        graph: app.grandvisor.tiled.HevcArchiveVodSession,
        incumbent: app.grandvisor.tiled.HevcArchiveVodSession,
        candidate: app.grandvisor.tiled.HevcArchiveVodSession,
        previous: InstalledSceneBinding,
        programme: String,
        current: () -> Unit,
        trace: SelectionPresentationTrace?,
        discarded: app.grandvisor.tiled.ArchiveVideoSplice.Spec<app.grandvisor.tiled.HevcArchiveVodSession>? = null,
        retryBudgetMs: Long = 0L,
        block: (CameraBlock) -> Unit,
    ): app.grandvisor.tiled.ArchiveVideoSplice.Spec<app.grandvisor.tiled.HevcArchiveVodSession>? {
        if (host.installedArchiveProgrammeLabel != programme || !host.hasCameraProgramme(mutedAll)) {
            block(CameraBlock.AUDIO)
            return null
        }
        if (!host.player.isPlaying || installedAtlasFor(host) !== previous.atlas || host.archiveVideoGraph !== graph) {
            block(CameraBlock.OWNER)
            return null
        }
        val before = incumbent.sourceLabels
        val after = candidate.sourceLabels
        val adaptive = graph.adaptiveVideoEligible
        val retained = before.indices.filter {
            if (adaptive) before[it] in after else before[it] == after.getOrNull(it)
        }.toSet()
        if (before == after || before.indexOf(programme) !in retained ||
            before.intersect(after.toSet()).size != retained.size) {
            block(CameraBlock.SELECTION)
            return null
        }
        val refusal = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (adaptive) graph.adaptiveTimelineBlock(candidate, programme)
            else if (!graph.spliceCompatible(candidate, programme)) CameraBlock.FORMAT else null
        }
        if (refusal != null) {
            block(refusal)
            return null
        }
        val discardedGroup = discarded?.group
        block(if (discardedGroup == null) CameraBlock.BOUNDARY else CameraBlock.DEADLINE)
        var readFailed = false
        var cached = false
        var startedNs = 0L
        val speed = host.player.playbackParameters.speed
        if (discarded != null && discarded.source === candidate && retained == discarded.retainedSlots) {
            current()
            val pinStarted = System.nanoTime()
            val later = graph.retryQueuedCut(discarded, host.player.currentPosition, speed)
            if (later != null) {
                trace?.recordCameraGroup(later.group, true, true, pinStarted, System.nanoTime(), retryBudgetMs, "READY")
                android.util.Log.i("GrandVisorSingleDecoder",
                    "CAMERA_REARM_CACHED_IDR group=${later.group} missedUs=${discarded.startUs} cutUs=${later.startUs}")
                block(CameraBlock.QUEUE)
                graph.recordCameraBoundary("REARM",host.player.currentPosition,speed,trace?.switchTiming,later)
                return later
            }
        }
        return app.grandvisor.tiled.ArchiveCameraChange.prepare(
            discardedGroup = discardedGroup,
            initialGroup = candidate.preparedMovingCameraGroup ?: 0,
            positionMs = { host.player.currentPosition },
            laterCutQueued = { target ->
                val cuts = graph.unreadCuts()
                val now = host.player.currentPosition
                (target.internalCut && target.startUs in cuts &&
                    app.grandvisor.tiled.ArchiveCameraChange.unread(target.startUs, graph.rendererReadUs) &&
                    app.grandvisor.tiled.ArchiveCameraChange.canArmAt(target,now,speed)) ||
                    app.grandvisor.tiled.ArchiveCameraChange.hasFutureCut(target,now,speed,cuts,graph.rendererReadUs)
            },
            firstLocalCut = { minimum ->
                graph.firstLocalCut(candidate,{ host.player.currentPosition },retained,speed,minimum,
                    host.player.totalBufferedDuration)
            },
            next = { minimumGroup ->
                graph.nextSplice(candidate, host.player.currentPosition, retained, speed, minimumGroup)
            },
            speed = speed,
            current = {
                current()
                if (host.archiveVideoGraph !== graph || host.player.playbackParameters.speed != speed)
                    throw kotlinx.coroutines.CancellationException("Camera preparation superseded")
            },
            load = { spec ->
                startedNs = System.nanoTime()
                val exactPosition = (spec.startUs + 999L) / 1_000L
                try {
                    cached = false
                    cached = candidate.tryRetainCachedHandoffAt(exactPosition)
                    if (!cached) {
                        // Retrying a parent must use the same programme-first
                        // admission as the initial probe. Read Media3 on Main.
                        val clock = app.grandvisor.tiled.ArchiveStartupClock(
                            host.player.currentPosition, speed, host.player.isPlaying, upcomingCameraChange = true,
                            programmeBufferMs = host.player.totalBufferedDuration,
                            incumbentLabels = before.toSet())
                        kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                            candidate.prepareHandoffAt(exactPosition, retainForDecoder = true, cameraClock = clock)
                        }
                    } else candidate.startupStage("FINAL_FRAGMENT_READY")
                    candidate.hasRetainedHandoffAt(exactPosition)
                } catch (error: IOException) {
                    if (spec.group >= (candidate.preparedMovingCameraGroup ?: 0)) readFailed = true
                    android.util.Log.w("GrandVisorSingleDecoder",
                        "CAMERA_HANDOFF group=${spec.group} load=${error.javaClass.simpleName}")
                    false
                }
            },
            report = { result, group, budget ->
                if (startedNs > 0L) trace?.recordCameraGroup(group,cached,discardedGroup != null,
                    startedNs,System.nanoTime(),budget,result)
                block(when (result) {
                    "TIMEOUT", "BOUNDARY_MOVED" -> CameraBlock.DEADLINE
                    "LEASE_MISSING" -> if (readFailed) CameraBlock.PROVIDER else CameraBlock.LEASE
                    "READY" -> CameraBlock.QUEUE
                    else -> CameraBlock.BOUNDARY
                })
                android.util.Log.i("GrandVisorSingleDecoder",
                    "CAMERA_HANDOFF group=$group result=$result budgetMs=$budget cached=$cached rearm=${discardedGroup!=null}")
            },
        ).also { result ->
            graph.recordCameraBoundary("HANDOFF",host.player.currentPosition,speed,trace?.switchTiming,result)
        }
    }

    private fun startArchiveSingleDecoderComposition(
        contentId: Long, attempt: Int = 0, bakedQualityReplacement: Boolean = false,
        suppressCompactTrial: Boolean = false,
        diagnosticAnchorMs: Long? = null,
        actionTrace:SelectionPresentationTrace? = null,
        allowPersistentVideoSplice: Boolean = !controlledPlaybackExperiment,
        reservedStartupPositionMs: Long? = null,
        preserveProgrammeOnSelection: Boolean = false,
        retirement: PlaybackWorkCoordinator.CameraRetirement? = null,
    ) {
        cancelQualityRestart()
        if (castPlaybackHandedOff) { applyVideoBudget(); return }
        playbackWork.cancelRetry()
        val selected = tiles.filter { it.contentId == contentId }
        if (selected.isNotEmpty() && selected.size == tiles.size &&
            !bakedQualityReplacement && diagnosticAnchorMs == null && !singleDecoderSceneActive &&
            protectedCompositionHost == null && compositionReleaseGateOwner == null && matchesOrdinaryAvcArchive()) {
            if (selected.size in 2..MAX_AVC_FEEDS) prepareAvcProgramme()
            else if (selected.size == 1) {
                decoderMode = DecoderMode.SINGLE
                selected.first().feed.clearProtectedCompositionVideoRole()
                selected.first().feed.playerOrNull?.playWhenReady = playing
                applyVideoBudget()
            }
            else {
                resumeLocalSingleFallback(selected)
                singleDecoderFailure = "Select up to $MAX_AVC_FEEDS AVC cameras."
                message = singleDecoderFailure
            }
            return
        }
        val reserveAtStartup = reservedStartupPositionMs != null && selected.size == 1
        val adaptiveSurvivor = selected.size == 1 && preserveProgrammeOnSelection &&
            singleDecoderScenePlayer?.archiveVideoGraph?.adaptiveVideoEligible == true
        val minimumFeeds = if (reserveAtStartup || adaptiveSurvivor) 1 else 2
        if (selected.size !in minimumFeeds..MAX_SINGLE_DECODER_FEEDS || selected.size != tiles.size ||
            selected.map { it.feed.sourceStream.profileLabel }.distinct().size != selected.size) {
            singleDecoderFailure = "Single decoder needs different feeds from the same archive."
            message = singleDecoderFailure
            if (!singleDecoderSceneActive) {
                decoderMode = settings.decoderMode
                tiles.forEach { it.feed.playerOrNull?.playWhenReady = false }
                applyVideoBudget()
            }
            return
        }
        // A layout selection can keep a working programme when its requested
        // cameras need a new decoder picture. The user can retry explicitly;
        // a quality change and the benchmark control still measure a handoff.
        val runningOwner = runningClearProgramme(contentId)?.takeIf { owner -> selected.any { it.feed === owner } }
        val runningGraph = runningOwner?.archiveVideoGraph
        val preserveProgramme = preserveProgrammeOnSelection && allowPersistentVideoSplice &&
            (runningGraph != null || controlledPlaybackExperiment && singleDecoderScenePlayer?.archiveVideoGraph != null)
        if (preserveProgramme && adaptiveSurvivor && diagnosticAnchorMs == null && !bakedQualityReplacement &&
            playbackWork.capture == null && compositionHandoffOwner == null &&
            compositionReleaseGateOwner == null && cameraPublication == null && observedActiveVideoDecoders == 1) {
            val tile = selected.single()
            val owner = singleDecoderScenePlayer
            val scene = owner?.archiveSceneSession
            val binding = clearSceneBinding
            val label = tile.feed.sourceStream.profileLabel
            val height = qualityFor(tile).targetHeight
            if (owner === tile.feed && scene != null && binding != null && tile.audible &&
                owner.installedArchiveProgrammeLabel == label && scene.sourceLabels.singleOrNull() == label &&
                installedAtlasFor(owner) === binding.atlas && binding.tiles.source(tile.id, label) != null &&
                owner.hasRenderedFirstFrame && owner.player.isPlaying && owner.hasCameraProgramme(mutedAll) &&
                (!settings.hasQualityOverride(label) || height == 0 || scene.actualSourceDimensions[label]?.second == height)) {
                // A failed addition can leave the original one-feed graph live.
                // Restoring that exact selection has no camera splice to perform.
                if (singleDecoderFailure != null && message?.startsWith("Camera change could not finish.") == true)
                    message = null
                singleDecoderFailure = null
                observeSelectionOwner(owner, actionTrace)
                android.util.Log.i("GrandVisorSingleDecoder", "CAMERA_HANDOFF_RETAINED_IDENTICAL_SINGLE")
                return
            }
        }
        fun leaveProgrammePlaying(reason: String) {
            singleDecoderFailure = reason
            recordPlaybackActionError("ARCHIVE_SELECTION_RESTART_REQUIRED",reason)
            message = "$reason. The current programme is still playing. Use Retry to apply the change."
        }
        if (preserveProgramme && runningGraph?.reservedAtlasSlots?.let { selected.size > it } == true) {
            leaveProgrammePlaying("This layout needs a larger decoder picture")
            return
        }
        logStitchingEngine(NativeStitchingSelection.Path.CLEAR_CANDIDATE)
        val sourcePlan = ArchiveCompositionSourcePolicy.select(selected.map { it.feed.sourceStream }, localReplay = true)
        val sourceOwners = selected.map { it.feed }
        val requestedHeights = selected.map { qualityFor(it).targetHeight }
        val allowRouteHint = PlanRProduction.reuse && !bakedQualityReplacement &&
            !castingActive && !castBusy && !castPlaybackHandedOff
        if (!allowRouteHint) rollingRouteHint.clear()
        val knownRolling = allowRouteHint && sourcePlan.mayContainClearArchive &&
            rollingRouteHint.matches(contentId, sourceOwners, requestedHeights,
                android.os.SystemClock.elapsedRealtime())
        // A known actual rolling route may retain its exact host and audio
        // master even if its original offer also contains an HLS candidate.
        val retainForFiniteProbe = sourcePlan.mayContainClearArchive && !knownRolling &&
            !bakedQualityReplacement && protectedRollingScene?.binding?.tiles?.let { installed ->
                val requested = selected.map { it.id to it.feed.sourceStream.profileLabel }
                (protectedRollingScene?.sourceLabels == selected.map { it.feed.sourceStream.profileLabel } &&
                    installed.matches(requested)) || installed.canHoldForResize(requested)
            } == true
        val keepRolling=canRetainRollingHost(contentId,selected.map{it.feed.sourceStream},
            backendConfirmed = knownRolling || retainForFiniteProbe)
        if(protectedCompositionHost!=null&&!singleDecoderSceneActive&&!keepRolling)stopProtectedCompositionPresentation()
        // HLS is only a candidate. A fresh actual finite rejection may avoid
        // repeating discovery for the same owners, never bypass media proof.
        if (!sourcePlan.mayContainClearArchive || knownRolling) {
            if (reserveAtStartup) {
                selected.single().feed.stopProtectedComposedPlayback(reservedStartupPositionMs,
                    playWhenReady = playing, enableVideo = true)
                resumeLocalSingleFallback(selected)
                return
            }
            if (preserveProgramme) {
                leaveProgrammePlaying("These feeds need a different playback format")
                return
            }
            val activeFixed = protectedCompositionHost?.feed?.archiveVideoGraph?.reservedAtlasSlots
            if (playing && allowPersistentVideoSplice && activeFixed != null && selected.size <= activeFixed &&
                !bakedQualityReplacement && diagnosticAnchorMs == null) {
                singleDecoderFailure = "The requested feeds cannot share the running archive format."
                recordPlaybackActionError("ARCHIVE_RESERVED_CANDIDATE", "Incompatible playback route")
                message = singleDecoderFailure
                return
            }
            if(diagnosticAnchorMs!=null && PlanRProduction.current?.comparison!=null){
                PlanRProduction.current?.failTransportPreparation()
                return
            }
            if (bakedQualityReplacement) {
                singleDecoderFailure = "The selected quality has no authorized clear archive for baked Cast."
                message = singleDecoderFailure
                return
            }
            android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_SOURCE_ROUTE=PROTECTED_CMAF " +
                "reason=${if(knownRolling) "EXACT_RECENT_BACKEND_HINT" else "NO_AUTHORIZED_HLS_CANDIDATE"} feeds=${selected.size}")
            startRollingArchiveSingleDecoderComposition(contentId, attempt, actionTrace?.id)
            return
        }
        val composedQuality = PerFeedQualityPolicy.commonDecoderQuality(selected.map { qualityFor(it) })
        val desired = selected.associate { it.feed.sourceStream.profileLabel to qualityFor(it).targetHeight }
        android.util.Log.i("GrandVisorSingleDecoder", "F1_COMPOSITION_SOURCE_QUALITIES " +
            PerFeedQualityPolicy.description(selected.map { it.feed.sourceStream.profileLabel }, selected.map(::qualityFor)))
        singleDecoderFailure = null
        var host = protectedCompositionHost?.takeIf { it in selected } ?: selected.firstOrNull { it.audible } ?: selected.first()
        val replacingActiveScene = singleDecoderSceneActive && singleDecoderScenePlayer === host.feed
        val retainingRollingForClear = keepRolling && retainForFiniteProbe
        val retainedRollingScene = protectedRollingScene.takeIf { retainingRollingForClear }
        val retainedRollingAudio = protectedCompositionAudioMaster.takeIf { retainingRollingForClear }
        val programmeClockTile = retainedRollingAudio ?: host
        val programmeClockFeed = programmeClockTile.feed
        val retainingPreviousScene = replacingActiveScene || retainingRollingForClear
        val fixedDiagnosticTrial=PlanRProduction.current?.takeIf{diagnosticAnchorMs!=null && it.comparison!=null}
        val strictStartupTrial=PlanRProduction.current?.takeIf{
            PlanRBenchmarkRequest.automaticProfileComparison&&it.transportProfile==PlanRProductionProfile.RUST_HTTP3
        }
        fun ownsRetainedRolling(): Boolean = retainingRollingForClear &&
            protectedCompositionHost === host && protectedRollingScene === retainedRollingScene &&
            protectedCompositionAudioMaster === retainedRollingAudio && retainedRollingAudio?.audible == true &&
            programmeClockTile.feed === programmeClockFeed &&
            !castingActive && !castBusy && !castPlaybackHandedOff &&
            !externalDisplayActive && !externalDisplayRequested && !replayClipRunning && !replayClipRequested
        // Only an already rendered, identical local clear scene supplies the
        // baseline decoder identity. No arbitrary codec list selection.
        val compactTrialBaseline = if (settings.compactClearAtlasTrial && !suppressCompactTrial &&
            replacingActiveScene && !bakedQualityReplacement && !castingActive && !castPlaybackHandedOff &&
            !castBusy && !externalDisplayActive && !externalDisplayRequested && !replayClipRunning && !replayClipRequested &&
            host.feed.hasRenderedFirstFrame && host.feed.activeVideoDecoderHardware == "hardware YES" &&
            nativeArchiveTiles.map { it.id } == selected.map { it.id }) {
            host.feed.activeVideoDecoderName?.let { host.feed.archiveSceneSession?.compactBaseline(it,playbackSpeed) }
        } else null
        val previousLayout = layoutMode
        val capture = F1ArchiveFeedCapture(userAgent, api.ascendon.orEmpty(), api.entitlement.orEmpty(),
            finiteMetadataReuse = finiteArchiveMetadataReuse, actionTrace = actionTrace,
            recoveryPriority = if (preserveProgramme || retainingPreviousScene ||
                programmeClockFeed.playerOrNull?.isPlaying == true) OriginRecoveryPriority.PREPARATION
                else OriginRecoveryPriority.PROGRAMME)
        val diagnosticGeneration = compositionDiagnosticOwner.begin()
        singleDecoderDiagnostic = null
        val captureTicket=playbackWork.prepareCapture(capture)
        if(!playbackWork.ownsCapture(captureTicket))return
        if (retirement != null) playbackWork.markCameraRetirement(captureTicket, retirement)
        if (reserveAtStartup) reservedArchiveStartupOwner = capture
        compactTrialPreparationOwner = capture.takeIf { compactTrialBaseline != null }
        val startup = ArchiveCompositionStartup(stage = { stage, elapsed ->
            android.util.Log.i("GrandVisorSingleDecoder", "F1_STARTUP_STAGE path=CLEAR content=$contentId generation=$diagnosticGeneration stage=$stage elapsedMs=$elapsed")
        })
        val sourceIdentity = selected.map { it.id to it.feed }
        val expansion = clearSceneBinding?.takeIf { binding ->
            preserveProgramme && retirement==null && !bakedQualityReplacement && attempt==0 &&
                diagnosticAnchorMs==null && !controlledPlaybackExperiment && !settings.compactClearAtlasTrial &&
                !isTclG09() && host.audible && runningGraph?.adaptiveVideoEligible==true &&
                binding.atlas.sourceLabels.size in 2 until selected.size && selected.size<=8 &&
                sourcePlan.mayContainClearArchive && !knownRolling && !protectedRollingSceneActive &&
                binding.atlas.sourceLabels.all { label ->
                    selected.any { it.feed.sourceStream.profileLabel==label && binding.tiles.source(it.id,label)!=null }
                }
        }?.let { binding ->
            val prior=selected.filter { binding.tiles.source(it.id,it.feed.sourceStream.profileLabel)!=null }
            val principal=api
            val entitlement=principal.entitlement
            val token=principal.ascendon
            val offer=sessions[contentId]
            val network=DefaultNetworkEpoch.snapshot()
            val original=selected.map { it.feed.sourceStream }
            ExpandingSelection(captureTicket,binding,ArchiveExpansion(sourceIdentity,prior.mapTo(mutableSetOf()){it.id},host.id)) {
                network.known && DefaultNetworkEpoch.snapshot()==network &&
                    auth==AuthState.SIGNED_IN && api===principal && entitlement!=null && api.entitlement==entitlement &&
                    token!=null && api.ascendon==token && offer!=null && sessions[contentId]===offer &&
                    !isLive && !castingActive && !castBusy && !castPlaybackHandedOff && !protectedRollingSceneActive &&
                    !externalDisplayActive && !externalDisplayRequested && !replayClipRunning && !replayClipRequested &&
                    decoderMode==DecoderMode.SINGLE && host.audible && host===protectedCompositionHost &&
                    selected.indices.all { i -> selected[i].feed===sourceIdentity[i].second &&
                        selected[i].feed.sourceStream===original[i] && qualityFor(selected[i]).targetHeight==requestedHeights[i] }
            }
        }
        suspend fun <T> traceActionStage(stage:PlanAActionTrace.Stage, block:suspend () -> T):T {
            val opened = actionTrace?.beginStage(stage) == true
            return try {
                block().also { if (opened) actionTrace?.endStage(stage,PlanAActionTrace.End.COMPLETE) }
            } catch (error:Exception) {
                if (opened) actionTrace?.endStage(stage,if (error is kotlinx.coroutines.CancellationException)
                    PlanAActionTrace.End.CANCELLED else PlanAActionTrace.End.FAILED)
                throw error
            }
        }
        fun validateSelection() {
            val selectionValid = if (expansion!=null && expansion.mask.changed)
                expansion.authorityCurrent() && expansion.mask.matches(tiles.map { it.id to it.feed })
            else tiles.size==sourceIdentity.size && tiles.indices.all { index ->
                val tile=tiles[index]
                val (id,feed)=sourceIdentity[index]
                tile.id==id && tile.feed===feed &&
                    qualityFor(tile).targetHeight==desired[feed.sourceStream.profileLabel]
            }
            if (playbackWork.capture !== capture || qualityRestartPending || !selectionValid)
                throw kotlinx.coroutines.CancellationException("Archive selection superseded")
            if (retainingRollingForClear && !ownsRetainedRolling())
                throw kotlinx.coroutines.CancellationException("Retained rolling programme changed")
            if (compactTrialBaseline != null && (!settings.compactClearAtlasTrial ||
                    castingActive || castPlaybackHandedOff || castBusy ||
                    externalDisplayActive || externalDisplayRequested || replayClipRunning || replayClipRequested))
                throw kotlinx.coroutines.CancellationException("Local compact trial superseded by route change")
        }
        var transferred = false
        var released = 0
        var prepared: app.grandvisor.tiled.HevcArchiveVodSession? = null
        var preparedHandoffPosition: Long? = null
        var retainCompatibleHostDecoder = false
        var preparedProgramme:String?=null
        var preparedSourceCandidate:FeedPlayer.ArchiveVodSourceCandidate?=null
        var preparedTileBinding: InstalledClearTileBinding? = null
        var phase = "PREFLIGHT"
        var failure: String? = null
        var useExistingBackend = false
        var retryableFailure = false
        var startupRollbackGeneration: Long? = null
        val clearHandoff=app.grandvisor.tiled.ClearHandoffBoundary()
        val previousScene=host.feed.archiveSceneSession
        val previousVideoGraph=host.feed.archiveVideoGraph
        val previousBinding=clearSceneBinding
        val reservedReplacement = playing && allowPersistentVideoSplice && diagnosticAnchorMs == null && !bakedQualityReplacement &&
            replacingActiveScene && previousVideoGraph?.reservedAtlasSlots?.let { selected.size in 2..it } == true &&
            previousBinding?.tiles?.matches(sourceIdentity.map { (id, feed) -> id to feed.sourceStream.profileLabel }) != true
        val reservedSlots = previousVideoGraph?.reservedAtlasSlots.takeIf { reservedReplacement }
        val reservedHeight = previousVideoGraph?.selectedHeight.takeIf { reservedReplacement }
        var videoSplice:app.grandvisor.tiled.ArchiveVideoSplice.Spec<app.grandvisor.tiled.HevcArchiveVodSession>?=null
        var videoSpliceReady=false
        var publication: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        fun finishCameraPublication() {
            val fence = publication ?: return
            publication = null
            if (cameraPublication === fence) cameraPublication = null
            fence.complete(Unit)
        }
        var cameraBlock = CameraBlock.ROUTE
        // Do not turn transient Media3 starvation into an unsupported route.
        // Share one finite recovery allowance across the entire selection.
        var recoveryLeftMs = 3_000L
        suspend fun protectActivePlayer(mediaAdmission: Boolean = false) {
            if (!preserveProgramme || previousScene == null) return
            val player = host.feed.playerOrNull ?: return
            val start = android.os.SystemClock.elapsedRealtime()
            while (true) {
                validateSelection()
                if (host.feed.archiveSceneSession !== previousScene || host.feed.playerOrNull !== player ||
                    !playing || !player.playWhenReady || player.playerError != null) return
                val stalled = player.playbackState == androidx.media3.common.Player.STATE_BUFFERING
                val elapsed = android.os.SystemClock.elapsedRealtime() - start
                val reserve = mediaAdmission && elapsed < 750L && player.isPlaying &&
                    app.grandvisor.tiled.ArchiveCameraChange.yieldToProgramme(false,
                        player.totalBufferedDuration, previousScene.recentCameraReadMs())
                if ((!stalled && !reserve) || elapsed >= recoveryLeftMs) {
                    recoveryLeftMs = (recoveryLeftMs - elapsed).coerceAtLeast(0L)
                    if (elapsed > 0L && DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                        "CAMERA_PROGRAMME_YIELD elapsedMs=$elapsed stalled=$stalled bufferedMs=${player.totalBufferedDuration}")
                    if (stalled) throw IOException(CameraBlock.BUFFERING.detail)
                    return
                }
                kotlinx.coroutines.delay(25L)
            }
        }
        suspend fun awaitActiveEdit() {
            if (!preserveProgramme || previousScene == null) return
            val player = host.feed.playerOrNull ?: return
            val start = android.os.SystemClock.elapsedRealtime()
            while (app.grandvisor.tiled.ArchiveCameraChange.awaitResume(
                    host.feed.archiveSceneSession === previousScene && host.feed.playerOrNull === player,
                    player.playerError == null, playing && player.playWhenReady, player.isPlaying,
                    android.os.SystemClock.elapsedRealtime() - start)) {
                validateSelection()
                kotlinx.coroutines.delay(32L)
            }
            validateSelection()
            if (!playing || !player.playWhenReady) {
                if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                    "CAMERA_PRECOMMIT_PAUSED elapsedMs=${android.os.SystemClock.elapsedRealtime()-start}")
                // An owned but paused edit must run ordinary selection rollback.
                // Only a superseding owner may use silent coroutine cancellation.
                cameraBlock = CameraBlock.BUFFERING
                throw IOException("Playback paused before camera handoff")
            }
        }

        fun compatibleHostHandoff(session: app.grandvisor.tiled.HevcArchiveVodSession, splice: Boolean = false): Boolean =
            replacingActiveScene && previousScene != null &&
            host.feed.archiveSceneSession === previousScene && compactTrialBaseline == null &&
            !bakedQualityReplacement && !castingActive && !castBusy && !castPlaybackHandedOff &&
            !externalDisplayActive && !externalDisplayRequested && !replayClipRunning &&
            !replayClipRequested && !browsing &&
            observedActiveVideoDecoders == 1 && selected.all { it === host || it.feed.activeVideoDecoderCount == 0 } &&
            host.feed.canRetainArchiveDecoder(session,requireNotNull(preparedProgramme), adaptiveSplice = splice)

        var clearRestored=false
        fun resumeNativeFallback(currentSelection:List<Tile> = selected) {
            if (singleDecoderSceneActive || settings.decoderMode != DecoderMode.SINGLE || host !in tiles) return
            if (reserveAtStartup && host.feed.deferredClearOrdinarySource) {
                host.feed.stopProtectedComposedPlayback(reservedStartupPositionMs,
                    playWhenReady = playing, enableVideo = true)
            }
            if(!resumeLocalSingleFallback(currentSelection,host))return
            android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_NATIVE_FALLBACK feed=${currentSelection.firstOrNull{it.id==singleDecoderFallbackTileId}?.feed?.sourceStream?.profileLabel} " +
                "activeSourceVideos=1 reason=COMPOSITION_NOT_READY")
        }
        fun diagnostic() {
            val recovered=startupRollbackGeneration?.takeIf(compositionDiagnosticOwner::isOwner)
            if(recovered==null&&(!compositionDiagnosticOwner.isOwner(diagnosticGeneration)||playbackWork.capture!==capture))return
            if (!settings.diagnosticLogging && !DiagnosticLogs.recording) {
                if (singleDecoderDiagnostic != null) singleDecoderDiagnostic = null
                return
            }
            singleDecoderDiagnostic = buildString {
                append("Source: F1 Archive · Composition feeds: ${selected.size}\n")
                append("Requested platform: ${selected.map { it.feed.sourceStream.requestedPlatform }.distinct().joinToString()}\n")
                append("Actual manifest: ${if (prepared != null) "HLS → static composed DASH" else "VALIDATING RESPONSE"}\n")
                append("HEVC compatibility / CMAF alignment: ${if (prepared != null) "PASS" else "VALIDATING"}\n")
                prepared?.let { session ->
                    append("Video protection: CLEAR (verified CMAF). Widevine video keys: not required\n")
                    append("Source: ${session.selectedHeight ?: "verified in CMAF"}p · Full feeds: YES\n")
                    append("Composed picture: ${session.width}x${session.height} at ${session.frameRate}fps\n")
                    append("Archive timeline: finite VOD · native audio/video clock\n")
                    append(session.nativeStitchingDecision.diagnostic(NativeStitchingSelection.Path.VERIFIED_CLEAR))
                    append('\n')
                }
                append("Source decoders released (callbacks): $released\n")
                append("Composed decoder: ${if (transferred) host.feed.activeVideoDecoderName ?: "NOT OBSERVED" else "NOT STARTED"}\n")
                if (transferred) {
                    append("${host.feed.activeVideoDecoderHardware} · Active video decoders (callbacks): $observedActiveVideoDecoders\n")
                    append("Selected video tracks: ${host.feed.selectedVideoTrackCount}\n")
                    append("Scene output: ${sceneOutputSize.first}x${sceneOutputSize.second} · decoder texture: 1\n")
                    append("First frame: ${if (host.feed.hasRenderedFirstFrame) "YES" else "NO"} · Rendered frames: ${host.feed.renderedVideoFrames}\n")
                    append("Player buffered: ${host.feed.player.totalBufferedDuration}ms\n")
                }
                append("Playback: $phase")
                failure?.let { append("\n$it") }
            }
        }
        fun restore() {
            if(clearRestored||playbackWork.capture!==capture)return
            clearRestored=true
            if (reservedArchiveStartupOwner === capture) reservedArchiveStartupOwner = null
            if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
            if(!clearHandoff.requiresRecovery){
                // Final frozen-target proof may fail before any decoder role
                // changes. Resume the still-owned picture, never rebuild it.
                if(replacingActiveScene&&singleDecoderSceneActive&&
                    host.feed.archiveSceneSession===previousScene){
                    if(clearHandoff.clockFrozen&&!castPlaybackHandedOff&&!browsing)
                        host.feed.playerOrNull?.playWhenReady=playing
                    return
                }
                if (ownsRetainedRolling()) {
                    if (clearHandoff.clockFrozen && !browsing) {
                        applyVideoBudget()
                        programmeClockFeed.player.playWhenReady=ArchiveBufferPolicy.audioMayPlay(playing,
                            host.feed.player.playbackState==Player.STATE_READY,composedArchiveFillingBuffer)
                        host.feed.playerOrNull?.playWhenReady=playing&&pressurePausedFeed!==host.feed&&
                            !composedArchiveFillingBuffer&&programmeClockFeed.player.playbackState==Player.STATE_READY
                    }
                    return
                }
                resumeNativeFallback()
                return
            }
            // The compatible one-player route may have dispatched a real
            // rollback to the exact previous Media3 source. Do not dismantle
            // that source just because the candidate failed after setMediaSource.
            if(retainCompatibleHostDecoder && previousScene!=null && previousBinding!=null &&
                clearSceneBinding===previousBinding && protectedCompositionHost===host &&
                host.feed.archiveRollbackDispatched(previousScene,previousBinding.atlas) &&
                !castPlaybackHandedOff&&!castingActive&&!castBusy&&!browsing) {
                host.feed.setAudible(!mutedAll)
                host.feed.playerOrNull?.playWhenReady=playing
                layoutRequest++
                android.util.Log.i("GrandVisorSingleDecoder",
                    "ARCHIVE_ROLLBACK_PREVIOUS_SOURCE_DISPATCHED pictureProof=UNVERIFIED")
                return
            }
            if(needsDeferredModeRestore()) {
                // The capture's synchronous rollback cannot wait for cold
                // descriptor timelines. Transfer recovery to the owner-scoped
                // asynchronous fallback, and do not race an automatic retry.
                retryableFailure=false
                failSingleDecoderScene(failure ?: "Composed playback restoration required.")
                return
            }
            // The installed capture can outlive a layout-only change. Restore
            // its verified visible selection before the atlas binding is cleared.
            val currentSelection=if(transferred && host.feed.archiveSceneSession===prepared &&
                activeClearProjection(host.feed.installedArchiveAtlas)!=null)tiles.toList() else selected
            if(nativeArchiveTiles.isNotEmpty() || retainingRollingForClear)
                stopProtectedCompositionPresentation(keepSourceVideoDisabled=settings.decoderMode==DecoderMode.SINGLE,
                    restorePositionOverride=preparedHandoffPosition.takeIf { retainingRollingForClear })
            else {
                currentSelection.forEach { it.feed.clearProtectedCompositionVideoRole() }
                applyVideoBudget()
            }
            decoderMode = settings.decoderMode
            if(settings.decoderMode==DecoderMode.SINGLE)resumeNativeFallback(currentSelection)
            layoutRequest++
        }
        fun recoverAfterRollback(): Long? =
            if (playbackWork.capture !== capture) null
            else compositionDiagnosticOwner.recoverAfterRollback(diagnosticGeneration, ::restore)
        val probePositionMs = reservedStartupPositionMs ?: diagnosticAnchorMs ?:
            programmeClockFeed.player.currentPosition.coerceAtLeast(0)
        selected.forEach { android.util.Log.i("GrandVisorPlaybackOffer", it.feed.sourceStream.offerDiagnostic) }
        // Build 910: 136 provisional decoder timeouts before the first
        // composed input attached on the phone. Cold proof on either form
        // factor must not compete with an unrendered fallback. A visible
        // picture, Cast route and active composition remain untouched.
        val renderedPreview = renderedDirectSurvivor(selected)
        val deferredColdFallback = app.grandvisor.tiled.deferColdArchiveFallback(
            settings.nativeRustStitching, retainingPreviousScene,
            castingActive || castPlaybackHandedOff, host.feed.hasRenderedFirstFrame, visibleSurvivor = renderedPreview != null)
        if (deferredColdFallback || reserveAtStartup) {
            singleDecoderFallbackTileId = null
            selected.forEach { it.feed.playerOrNull?.playWhenReady = false }
            applyVideoBudget()
            android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_COLD_PROOF sourceVideoDeferred=true tv=$isTv")
        } else if (!retainingPreviousScene) resumeNativeFallback() else applyVideoBudget()
        archiveCompositionStarting = true
        diagnostic()
        playbackWork.launchCapture(scope,captureTicket, onRetirementFailure = {
            if (reservedArchiveStartupOwner === capture) reservedArchiveStartupOwner = null
            if (compactTrialPreparationOwner === capture) compactTrialPreparationOwner = null
            archiveCompositionStarting = false
            if (reserveAtStartup) resumeNativeFallback()
            else {
                singleDecoderFailure = "Previous composition resources could not be retired safely. Restart GrandVisor before retrying single decoder."
                message = singleDecoderFailure
            }
            android.util.Log.e("GrandVisorSingleDecoder", "CAPTURE_RETIREMENT_UNVERIFIED replacementBlocked=true")
        }) {
            var optionalPause: AutoCloseable? = null
            var firstMediaCheck = true
            fun protectProgramme(stage: String) {
                if (!preserveProgramme || previousScene == null) return
                val player = host.feed.playerOrNull ?: return
                optionalPause?.close()
                optionalPause = null
                // Never gate user input on a refill. The reserve only controls
                // optional lookahead. Demand reads continue with the original priority.
                if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                    "CAMERA_REFILL stage=$stage bufferedMs=${player.totalBufferedDuration} " +
                        "waitMs=0 recentReadMs=${previousScene.recentCameraReadMs()} " +
                        "inputPacedRenders=${host.feed.cameraReadAheadDeferrals}")
                if (player.isPlaying && host.feed.archiveSceneSession === previousScene) {
                    host.feed.anticipateArchiveEdit()
                    optionalPause = previousScene.deferOptionalForCameraChange(player.totalBufferedDuration)
                }
            }
            try {
                expandingSelection=expansion
                protectProgramme("metadata")
                val programmeReserveMs = if (preserveProgramme && host.feed.recoveringProgramme) 0L
                else if (preserveProgramme && playing)
                    host.feed.playerOrNull?.let { (it.totalBufferedDuration / maxOf(1f,it.playbackParameters.speed)).toLong() }
                        ?: -1L else -1L
                // Limit early ownership to ordinary local finite clear offers.
                // No permissions for protected, experimental or remote routes.
                if (settings.nativeRustStitching && !isLive && !inPip && !castingActive && !castBusy &&
                    !castPlaybackHandedOff && !externalDisplayActive && !externalDisplayRequested &&
                    !replayClipRunning && !replayClipRequested && !planA23ReplayProbePreparing &&
                    !controlledPlaybackExperiment && !PlanJBenchmarkRequest.running &&
                    contentId in knownArchiveContentIds && selected.all { it.feed.sourceStream.licenseUrl == null })
                    archivePreparationOwner.begin(capture)
                startup.start(
                    preflight = {
                        // Capture the selected position once. Slow preparation must not chase an
                        // independently advancing source clock or interrupt working playback.
                        val quality = composedQuality ?: VideoQuality.AUTO
                        val autoBaseline = ComposedAutoQualityPolicy.finiteReplayBaseline(reservedSlots ?: selected.size)
                        val preferredHeight = reservedHeight ?: quality.targetHeight.takeIf { it > 0 }
                            ?: run {
                                val lowMemory = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    compositionLowMemory()
                                }
                                validateSelection()
                                autoCompositionHeight("FINITE_CLEAR", selected, autoBaseline, lowMemory) ?: autoBaseline
                            }
                        // Preserve all explicit camera resolutions through the admission check.
                        if (reservedHeight != null && desired.values.any { it != 0 && it != reservedHeight })
                            throw IOException("Selected camera quality does not fit the running archive atlas")
                        val local = reservedSlots == null && !bakedQualityReplacement && !castingActive &&
                            !castBusy && !castPlaybackHandedOff && !externalDisplayActive && !externalDisplayRequested
                        val pinned = desired.keys.filterTo(mutableSetOf(), settings::hasQualityOverride)
                        val exactQualityTrial = PlanRBenchmarkRequest.running && planA26MixedMain != null && selected.size <= 2
                        val exactLocalHeights = if (local)
                            desired.filter { (label, height) -> height > 0 && (label in pinned || exactQualityTrial) }
                        else emptyMap()
                        val captureHeights = when {
                            reservedHeight != null -> desired.mapValues { reservedHeight }
                            local && pinned.isNotEmpty() -> app.grandvisor.tiled.ArchiveCameraChange.localHeights(desired, pinned)
                            else -> desired
                        }
                        val tvReplaySpeed = playbackSpeed.takeIf {
                            isTv && local && selected.size in 2..8 && pinned.isEmpty() &&
                                !exactQualityTrial && !controlledPlaybackExperiment &&
                                desired.values.distinct().size == 1 && diagnosticAnchorMs == null
                        }
                        val allowLocalCompatibleRung = reservedSlots == null && (tvReplaySpeed != null || desired.values.all { it == 0 } ||
                            local && pinned.isEmpty() && selected.size > 4 && desired.values.all { it == 1080 })
                        val minimumHeight = reservedHeight ?: if (composedQuality == VideoQuality.P1080 &&
                            !allowLocalCompatibleRung && captureHeights == desired) 1080 else 0
                        if (captureHeights != desired && local)
                            android.util.Log.i("GrandVisorSingleDecoder",
                                "LOCAL_CAMERA_HEIGHTS feeds=${selected.size} fixed=${pinned.size} inheritedCap=540")
                        val warmConsumption = consumePromotedPickerMetadata(contentId,sourcePlan.feeds,probePositionMs,preferredHeight,captureHeights)
                        validateSelection()
                        val capturePosition = warmConsumption?.upcoming?.takeIf { window ->
                            val player = host.feed.player
                            previousVideoGraph?.nextPickerMediaWindow(player.currentPosition, player.playbackParameters.speed) == window
                        }?.positionMs ?: probePositionMs
                        // The previous selection is immutable for this capture. The
                        // deadline watcher reads it every 50ms on the main thread.
                        val incumbentLabels = previousScene?.sourceLabels?.toSet().orEmpty()
                        val session = try {
                            capture.prepareVod(sourcePlan.feeds, capturePosition, programmeClockFeed.sourceStream.profileLabel,
                                preferredHeight, settings.commentary, minimumHeight, captureHeights,
                                autoBandwidthBps = compositionBandwidthBudget(selected.map(::qualityFor)),
                                coldNativeProbe = context,
                                primaryProgramme = selected.firstOrNull { it.audible }?.feed?.sourceStream?.profileLabel
                                    ?: host.feed.sourceStream.profileLabel,
                                compactTrialBaseline = compactTrialBaseline,
                                startupContext = context,
                                expectedWarmReceipt = warmConsumption?.receipt,
                                incumbentLabels = incumbentLabels,
                                allowLocalCompatibleRung = allowLocalCompatibleRung,
                                reservedAtlasSlots = reservedSlots,
                                expandReservedAtlas = false,
                                exactHeights = exactLocalHeights,
                                initialThermalStatus = archiveWorkThermalStatus,
                                programmeReserveMs = programmeReserveMs,
                                tvReplaySpeed = tvReplaySpeed,
                                currentReserve = {
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                                        validateSelection()
                                        val player = host.feed.player
                                        if (!player.isPlaying || host.feed.recoveringProgramme) 0L
                                        else (player.totalBufferedDuration / maxOf(1f,player.playbackParameters.speed)).toLong()
                                    }
                                },
                                startupClock = if (!reserveAtStartup && !castingActive && !castPlaybackHandedOff) ({
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                                        validateSelection()
                                        // Subsequent samples are the splice deadline watcher and must never wait.
                                        if (firstMediaCheck && previousVideoGraph?.adaptiveVideoEligible == true) {
                                            firstMediaCheck = false
                                            protectActivePlayer(mediaAdmission = true)
                                            protectProgramme("media")
                                        }
                                        val queue=previousVideoGraph?.currentQueue()
                                        app.grandvisor.tiled.ArchiveStartupClock(
                                            diagnosticAnchorMs ?: programmeClockFeed.player.currentPosition.coerceAtLeast(0L),
                                            playbackSpeed, diagnosticAnchorMs == null && (host.feed.hasRenderedFirstFrame ||
                                                renderedPreview?.feed?.player?.isPlaying == true) &&
                                                programmeClockFeed.player.isPlaying && playing,
                                            upcomingCameraChange = preserveProgramme &&
                                                previousVideoGraph?.adaptiveVideoEligible == true,
                                            queuedCutsUs = queue?.cuts.orEmpty(),
                                            queuedParentsUs = queue?.parents.orEmpty(),
                                            rendererReadUs = previousVideoGraph?.rendererReadUs ?: -1L,
                                            recentReadMs = previousScene?.recentCameraReadMs() ?: 0L,
                                            incumbentLabels = incumbentLabels,
                                            programmeBufferMs = if (host.feed.recoveringProgramme) 0L
                                                else programmeClockFeed.player.totalBufferedDuration)
                                    }
                                }) else null)
                        } finally {
                            if (warmConsumption != null && promotedPickerWarm?.receipt === warmConsumption.receipt)
                                retirePromotedPickerWarm()
                            if (warmConsumption != null && DiagnosticLogs.recording)
                                android.util.Log.i("PitwallPlanT", "PICKER_WARM epoch=${warmConsumption.epoch} " +
                                    "result=FOREGROUND_LOOKUP joined=${warmConsumption.receipt.joinedReads()} consumption=${warmConsumption.receipt.consumedPlaylists()} " +
                                    "initConsumption=${warmConsumption.receipt.consumedInitializations()} " +
                                    "fragmentConsumption=${warmConsumption.receipt.consumedFragments()}")
                            if(warmConsumption!=null)actionTrace?.recordWarmedMetadataConsumption(
                                warmConsumption.receipt.epoch,warmConsumption.receipt.consumedPlaylists(),
                                warmConsumption.receipt.consumedInitializations(),warmConsumption.receipt.consumedFragments(),
                                warmConsumption.receipt.id,warmConsumption.receipt.hasPreparedFragment,warmConsumption.receipt.joinedReads())
                            if (playbackWork.capture === capture)
                                recordQualityOffers(selected, capture.offeredSourceDimensions)
                        }
                        try {
                            session.configureNativeBudget(context)
                            if (settings.nativeRustStitching && !castingActive && !castPlaybackHandedOff) {
                                session.configureNativeClear(context)
                            } else if (session.nativeStitchingDecision.requested) {
                                session.disableNativeClear("PREFLIGHT_ROUTE_CHANGED", settings.nativeRustStitching)
                            }
                            android.util.Log.i("GrandVisorSingleDecoder", "F1_COMPOSITION_QUALITY content=$contentId " +
                                "feeds=${selected.size} requested=${PerFeedQualityPolicy.description(desired.keys.toList(), selected.map(::qualityFor))} " +
                                "source=${session.sourceDisplayWidth}x${session.sourceDisplayHeight} mixed=${session.mixedSourceRects.isNotEmpty()} " +
                                "coded=${session.codedWidth}x${session.codedHeight} fps=${session.frameRate}")
                            host.feed.requireArchiveHardwareSupport(session.codedWidth, session.codedHeight, session.frameRate * playbackSpeed)
                            validateSelection()
                            if (bakedQualityReplacement) {
                                val programme = selected.firstOrNull { it.audible }?.feed?.sourceStream?.profileLabel
                                    ?: session.clockLabel
                                require(session.audioUris[programme] != null ||
                                    programme == session.clockLabel && session.audioUri != null) {
                                    "Selected commentary is unavailable at the new baked Cast quality."
                                }
                                if (selected.associate { it.feed.sourceStream.profileLabel to qualityFor(it).targetHeight } != desired)
                                    throw kotlinx.coroutines.CancellationException("Baked source quality superseded")
                            }
                            // No synchronous moving-position warmup. Capture's
                            // bounded optional producer runs independently, and
                            // the exact frozen target is prepared once below.
                            prepared = session
                            diagnostic()
                            session
                        } catch (error: Throwable) {
                            val retirement = app.grandvisor.tiled.ArchiveRetirementSteps(error)
                            retirement.run { session.close() }
                            retirement.finish()
                            throw error
                        }
                    },
                    releaseSources = release@{
                        // Capture/encoder and audio are tied to the old archive. Keep
                        // them alive through validation, then retire before replacing
                        // the one decoder. The waiting quality job owns reconnection.
                        validateSelection()
                        val session = requireNotNull(prepared)
                        if (retirement != null) playbackWork.claimCameraHandoff(captureTicket)
                        compositionHandoffOwner = capture
                        awaitActiveEdit()
                        protectActivePlayer()
                        val spec=videoSplice
                        if(spec!=null && previousVideoGraph!=null && previousBinding!=null &&
                            compatibleHostHandoff(session, true) && host.feed.player.isPlaying){
                            publication = kotlinx.coroutines.CompletableDeferred<Unit>().also { cameraPublication = it }
                            val preview=VideoSplicePreview(previousBinding.atlas,spec.retainedSlots)
                            if (!spec.adaptive) videoSplicePreview = preview
                            try {
                                val commonSubmitted = if (spec.adaptive) true else kotlinx.coroutines.withTimeoutOrNull(400L){
                                    while(submittedClearScene?.let { common ->
                                            common.atlasGeneration==preview.atlas.generation &&
                                                common.sourceRevision==preview.atlas.sourceRevision &&
                                                common.windows.isNotEmpty() && common.windows.all { it.source in preview.slots }
                                        }!=true){
                                        validateSelection()
                                        kotlinx.coroutines.delay(16L)
                                    }
                                    true
                                }
                                var boundary = requireNotNull(spec)
                                var rearmed = false
                                val startedMs = android.os.SystemClock.elapsedRealtime()
                                val outputLimit = app.grandvisor.tiled.ArchiveCameraChange.outputLimitMs(startedMs)
                                while (commonSubmitted == true && android.os.SystemClock.elapsedRealtime() < outputLimit &&
                                    compatibleHostHandoff(session, true) && host.feed.player.isPlaying) {
                                    validateSelection()
                                    var missReason: String? = null
                                    if (!app.grandvisor.tiled.ArchiveCameraChange.canArmAt(
                                            boundary, host.feed.player.currentPosition, host.feed.player.playbackParameters.speed)) {
                                        cameraBlock = CameraBlock.DEADLINE
                                        session.startupStage("CAMERA_BOUNDARY_EXPIRED_BEFORE_ARM")
                                    } else run arm@{
                                        // Re-pin only this group if its earlier lease expired
                                        // but the validated fragment is still in the cache.
                                        val exactPositionMs = (boundary.startUs + 999L) / 1_000L
                                        if (!session.tryRetainCachedHandoffAt(exactPositionMs)) {
                                            cameraBlock = CameraBlock.LEASE
                                            session.startupStage("CAMERA_LEASE_EXPIRED_BEFORE_ARM")
                                            return@arm
                                        }
                                        // Re-read both clocks after pinning. In particular a retry
                                        // cannot inherit the deadline of an earlier camera group.
                                        val position = host.feed.player.currentPosition
                                        val speed = host.feed.player.playbackParameters.speed
                                        val deadline = app.grandvisor.tiled.ArchiveCameraChange.submissionDeadlineMs(
                                            startedMs, android.os.SystemClock.elapsedRealtime(), boundary.startUs, position, speed)
                                        if (deadline == null || !app.grandvisor.tiled.ArchiveCameraChange.canArmAt(
                                                boundary, position, speed)) {
                                            cameraBlock = CameraBlock.DEADLINE
                                            session.startupStage("CAMERA_OUTPUT_OUTSIDE_BUDGET")
                                            return@arm
                                        }
                                        val readThrough = previousVideoGraph.rendererReadUs
                                        if (boundary.pinnedIdr &&
                                            (boundary.startUs !in previousVideoGraph.queuedCutsUs ||
                                                !boundary.source.holdsIndexedCut(boundary.group,boundary.startUs,boundary.endUs))) {
                                            missReason = "IDR_PROOF_LOST"
                                            cameraBlock = CameraBlock.QUEUE
                                            return@arm
                                        }
                                        if (boundary.pinnedParent &&
                                            (!app.grandvisor.tiled.ArchiveCameraChange.shortParentWindow(
                                                boundary.startUs,position*1000L,speed,readThrough,previousVideoGraph.queuedParentsUs) ||
                                                !boundary.source.holdsIndexedParent(boundary.group,boundary.startUs,boundary.endUs))) {
                                            missReason = "PARENT_PROOF_LOST"
                                            cameraBlock = CameraBlock.QUEUE
                                            return@arm
                                        }
                                        if (boundary.adaptive && (!app.grandvisor.tiled.ArchiveCameraChange.unread(boundary.startUs, readThrough) ||
                                                boundary.pinnedIdr && readThrough < 0)) {
                                            missReason = if (readThrough < 0) "RENDERER_RESET" else "RENDERER_ADVANCED"
                                            cameraBlock = CameraBlock.QUEUE
                                            return@arm
                                        }
                                        if (!host.feed.beginArchiveVideoSplice(previousVideoGraph, boundary, canvasW, canvasH,
                                                selected.mapIndexed { slot, tile ->
                                                    app.grandvisor.scene.VideoWindow(tile.id, slot, tile.x, tile.y, tile.w, tile.h, tile.z)
                                                }, hiddenTileIds = expansion?.mask?.hiddenIds().orEmpty())) {
                                            cameraBlock = CameraBlock.QUEUE
                                            return@arm
                                        }
                                        // The graph owns the candidate until the first submitted boundary
                                        // frame, or until its original source is retired.
                                        transferred=true
                                        cameraBlock = CameraBlock.SUBMISSION
                                        val armed = ArmedPlayback(capture, host.feed)
                                        armedPlayback = armed
                                        try {
                                            if (expansion!=null && boundary.adaptive) {
                                                val publishing=publication
                                                expansion.mask.staged(capture) { ids ->
                                                    publishing!=null && cameraPublication===publishing &&
                                                        host.feed.archiveSceneSession===previousScene &&
                                                        host.feed.archiveVideoGraph===previousVideoGraph &&
                                                        host.feed.reduceArchiveVideoSplice(previousVideoGraph,session,ids)
                                                }
                                            }
                                            actionTrace?.switchTiming?.armed(boundary.group, boundary.startUs,
                                                boundary.internalCut, position, speed, previousVideoGraph.queuedCutsUs, boundary.pinnedIdr, previousVideoGraph.rendererReadUs, boundary.pinnedParent)
                                            session.startupStage("COMPATIBLE_VIDEO_SPLICE_ARMED")
                                            val budget = app.grandvisor.tiled.ArchiveCameraChange.SubmissionBudget(
                                                android.os.SystemClock.elapsedRealtime(), deadline)
                                            val ready = run wait@ {
                                                while(previousVideoGraph.localVideoSplice.firstSubmission(session)==null){
                                                    validateSelection()
                                                    val player = armed.feed.player
                                                    if (host.feed !== armed.feed || armed.feed.archiveVideoGraph !== previousVideoGraph ||
                                                        player.playerError != null) throw IOException("Compatible video splice owner unavailable")
                                                    val left = budget.sample(android.os.SystemClock.elapsedRealtime(),
                                                        !player.playWhenReady, player.playbackState == Player.STATE_READY,
                                                        player.currentPosition, boundary.startUs)
                                                    if (left == 0L) return@wait false
                                                    // A codec may have consumed the target before Media3
                                                    // gets a chance to discard the unread tail. Only an
                                                    // unclaimed group can be cancelled and moved forward.
                                                    if (boundary.adaptive && host.feed.player.currentPosition * 1000L >= boundary.startUs &&
                                                        previousVideoGraph.localVideoSplice.discardFrom() == boundary.group)
                                                        return@wait false
                                                    // Wake on the actual swap, retaining a bounded watchdog for a
                                                    // missed queue boundary or an owner that has gone away.
                                                    previousVideoGraph.localVideoSplice.waitForSubmission(session,
                                                        minOf(left, if(previousVideoGraph.localVideoSplice.discardFrom()==boundary.group)20L else 100L))
                                                }
                                                validateSelection()
                                                true
                                            }
                                            if(ready==true){
                                                val player = host.feed.player
                                                val confirmed = app.grandvisor.tiled.ArchiveCameraChange.awaitDecoderReceipt(
                                                    current = {
                                                        validateSelection()
                                                        host.feed.archiveVideoGraph === previousVideoGraph &&
                                                            host.feed.archiveSceneSession === previousScene &&
                                                            player.playerError == null && observedActiveVideoDecoders <= 1
                                                    },
                                                    ready = {
                                                        host.feed.restoreSpliceFrameReadiness(previousVideoGraph,session)
                                                        previousVideoGraph.localVideoSplice.firstSubmission(session) != null &&
                                                            host.feed.activeVideoDecoderCount == 1 && host.feed.hasRenderedFirstFrame &&
                                                            player.playbackState == androidx.media3.common.Player.STATE_READY
                                                    })
                                                if (!confirmed) throw IOException("Camera decoder receipt unavailable " +
                                                    "count=$observedActiveVideoDecoders state=${player.playbackState} " +
                                                    "frame=${host.feed.hasRenderedFirstFrame} reuse=${host.feed.archiveReuseResult}")
                                                actionTrace?.recordCameraQueue(previousVideoGraph.localVideoSplice.timing(session))
                                                videoSpliceReady=true
                                                return@release
                                            }
                                        } finally {
                                            if (armedPlayback === armed) armedPlayback = null
                                            expansion?.mask?.endStage(capture)
                                            if(!videoSpliceReady && host.feed.cancelArchiveVideoSplice(previousVideoGraph,session))
                                                transferred=false
                                        }
                                    }
                                    if (!videoSpliceReady) {
                                        val reason = missReason ?: when {
                                            transferred -> "OUTPUT_UNCONFIRMED"
                                            cameraBlock == CameraBlock.SUBMISSION -> "UNCLAIMED_BEFORE_DEADLINE"
                                            else -> cameraBlock.name
                                        }
                                        val readUs = previousVideoGraph.rendererReadUs
                                        actionTrace?.switchTiming?.miss(boundary.startUs, readUs, reason)
                                        if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                            "CAMERA_CUT_MISSED group=${boundary.group} startUs=${boundary.startUs} " +
                                            "rendererReadUs=$readUs reason=$reason transferred=$transferred rearmed=$rearmed")
                                    }
                                    if(transferred)throw IOException("Compatible video splice output unconfirmed")
                                    if (!boundary.adaptive || rearmed || previousScene == null) break
                                    val remaining = app.grandvisor.tiled.ArchiveCameraChange.rearmBudgetMs(
                                        outputLimit,android.os.SystemClock.elapsedRealtime())
                                    cameraBlock = CameraBlock.DEADLINE
                                    if (remaining == 0L) break
                                    val retry = kotlinx.coroutines.withTimeoutOrNull(remaining) {
                                        prepareArchiveVideoSplice(host.feed, previousVideoGraph, previousScene,
                                            session, previousBinding, requireNotNull(preparedProgramme), ::validateSelection,
                                            actionTrace, boundary, remaining) { cameraBlock = it }
                                    } ?: break
                                    if (retry.startUs <= boundary.startUs || retry.group < boundary.group ||
                                        android.os.SystemClock.elapsedRealtime() >= outputLimit) break
                                    session.startupStage("ADAPTIVE_UNREAD_BOUNDARY_REARMED")
                                    boundary = retry
                                    rearmed = true
                                }
                            } finally {
                                if(videoSplicePreview===preview)videoSplicePreview=null
                            }
                        }
                        if (preserveProgramme || reservedReplacement) {
                            android.util.Log.w("GrandVisorSingleDecoder",
                                "CAMERA_HANDOFF refused=$cameraBlock playing=$playing requested=${host.feed.player.playWhenReady} " +
                                    "advancing=${host.feed.player.isPlaying} state=${host.feed.player.playbackState} " +
                                    "sameOwner=${host.feed.archiveSceneSession === previousScene} decoders=$observedActiveVideoDecoders " +
                                    "layout=$layoutMode pip=$inPip arranging=$arranging handPlaced=$handPlaced laptop=$laptopActive " +
                                    "adaptive=${previousVideoGraph?.adaptiveVideoEligible} fits=${host.feed.adaptiveDecoderFits(session)} " +
                                    "programme=${host.feed.installedArchiveProgrammeLabel == preparedProgramme} " +
                                    "binding=${previousBinding != null} spliceAllowed=$allowPersistentVideoSplice coded=${session.codedWidth}x${session.codedHeight} " +
                                    "display=${session.width}x${session.height} sources=${session.actualSourceDimensions.values}")
                            throw IOException(cameraBlock.detail)
                        }
                        if (!castingActive && !castPlaybackHandedOff && !bakedQualityReplacement) {
                            val fixedStart = reservedStartupPositionMs ?: diagnosticAnchorMs
                            if(fixedStart!=null){
                                // A reserved first feed has no active transport yet.
                                // Fixed benchmark restarts also use the exact requested group.
                                traceActionStage(PlanAActionTrace.Stage.LEASE) {
                                    kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO){
                                        session.prepareHandoffAt(fixedStart,retainForDecoder=true)
                                    }
                                    validateSelection()
                                    check(session.hasRetainedHandoffAt(fixedStart)) { "Fixed replay handoff lease unavailable" }
                                }
                                session.startupStage(if (reserveAtStartup) "RESERVED_FIRST_FRAGMENT_READY" else "DIAGNOSTIC_FIXED_ANCHOR_READY")
                                clearHandoff.freezeClock()
                                programmeClockFeed.player.playWhenReady=false
                                host.feed.playerOrNull?.playWhenReady=false
                                preparedHandoffPosition=fixedStart
                            }else{
                            // The old source (including a replaced composed scene)
                            // remains visible during all offer/proof work.
                            // Freeze only at the actual ownership transition, so the
                            // prepared fragment and the first decoder request agree.
                            val boundaryWait=traceActionStage(PlanAActionTrace.Stage.CLOCK) { session.readyHandoffBoundaryWaitMs(
                                app.grandvisor.tiled.ArchiveStartupClock(programmeClockFeed.player.currentPosition.coerceAtLeast(0L),
                                    playbackSpeed,playing&&programmeClockFeed.player.isPlaying)) }
                            if(boundaryWait>0){
                                kotlinx.coroutines.delay(boundaryWait)
                                validateSelection()
                            }
                            // S-25: acquire the exact replacement lease while the old clock
                            // is still advancing. Bounded retries may cross a group boundary;
                            // never freeze a working owner to download missing media.
                            val prepareStarted = android.os.SystemClock.elapsedRealtime()
                            var attempts = 0
                            val target = traceActionStage(PlanAActionTrace.Stage.LEASE) {
                            var readyPosition: Long? = null
                            var lastPreparedTarget: Long? = null
                            while (attempts < 4 && readyPosition == null) {
                                validateSelection()
                                val target = programmeClockFeed.player.currentPosition.coerceAtLeast(0L)
                                if (session.tryRetainCachedHandoffAt(target)) {
                                    readyPosition = target
                                    break
                                }
                                val remaining = 30_000L - (android.os.SystemClock.elapsedRealtime() - prepareStarted)
                                if (remaining <= 0L) break
                                // Reuse a currently cached group first, otherwise forecast
                                // at most two groups forward from measured preparation time.
                                val forecast = session.predictedHandoffPositionMs(
                                    app.grandvisor.tiled.ArchiveStartupClock(target, playbackSpeed,
                                        playing && programmeClockFeed.player.isPlaying))
                                // If the old player stalled before an already-pinned forecast,
                                // prepare its actual playhead instead of spending all retries
                                // re-pinning the same future fragment in a few milliseconds.
                                val predictedTarget = if (lastPreparedTarget == forecast) target else forecast
                                lastPreparedTarget = predictedTarget
                                attempts++
                                val completed = kotlinx.coroutines.withTimeoutOrNull(remaining) {
                                    kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                                        session.prepareHandoffAt(predictedTarget, retainForDecoder = true)
                                    }
                                    true
                                } ?: false
                                validateSelection()
                                if (!completed) break
                                // If the forecast arrived slightly early, keep the old
                                // picture moving and recheck its actual position. Never
                                // jump to the predicted timestamp to make a lease match.
                                var observed = programmeClockFeed.player.currentPosition.coerceAtLeast(0L)
                                while (!session.tryRetainCachedHandoffAt(observed) &&
                                    predictedTarget > observed && playing && programmeClockFeed.player.isPlaying &&
                                    session.hasRetainedHandoffAt(predictedTarget)) {
                                    val budget = prepareStarted + 30_000L - android.os.SystemClock.elapsedRealtime()
                                    if (budget <= 0L) break
                                    val waitMs = ((predictedTarget - observed) / playbackSpeed.coerceAtLeast(0.5f))
                                        .toLong().coerceIn(1L, 250L)
                                    kotlinx.coroutines.delay(minOf(waitMs, budget))
                                    validateSelection()
                                    val next = programmeClockFeed.player.currentPosition.coerceAtLeast(0L)
                                    if (next <= observed) break
                                    observed = next
                                }
                                if (session.tryRetainCachedHandoffAt(observed)) readyPosition = observed
                                else {
                                    val wait = session.readyHandoffBoundaryWaitMs(
                                        app.grandvisor.tiled.ArchiveStartupClock(observed, playbackSpeed,
                                            playing && programmeClockFeed.player.isPlaying))
                                    if (wait > 0L) kotlinx.coroutines.delay(wait)
                                }
                            }
                            val exactTarget = readyPosition ?: throw IOException("Replacement fragment not ready at moving playback position")
                            validateSelection()
                            check(session.hasRetainedHandoffAt(exactTarget)) { "Prepared handoff lease expired" }
                            exactTarget
                            }
                            val livePosition = programmeClockFeed.player.currentPosition.coerceAtLeast(0L)
                            if (compatibleHostHandoff(session) && session.tryRetainCachedHandoffAt(livePosition)) {
                                preparedHandoffPosition = livePosition
                                session.startupStage("HANDOFF_LEASE_CONFIRMED")
                                session.startupStage("INCUMBENT_RUNNING_UNTIL_COMPATIBLE_INSTALL")
                            } else {
                                val freezeStarted = android.os.SystemClock.elapsedRealtime()
                                session.startupStage("HANDOFF_LEASE_CONFIRMED")
                                clearHandoff.freezeClock()
                                programmeClockFeed.player.playWhenReady = false
                                host.feed.playerOrNull?.playWhenReady = false
                                // The active Media3 clock may cross a fragment boundary
                                // between the last main-loop observation and pause.
                                // Re-pin only already validated cached media at the
                                // exact frozen playhead. Failure restores the incumbent;
                                // never download or jump while it is frozen.
                                val frozenPosition=app.grandvisor.tiled.frozenArchiveHandoffPosition(
                                    programmeClockFeed.player.currentPosition.coerceAtLeast(0L),
                                    session::tryRetainCachedHandoffAt)
                                    ?:throw IOException("Frozen handoff crossed an unprepared fragment; current presentation retained")
                                validateSelection()
                                check(session.hasRetainedHandoffAt(frozenPosition)) { "Exact frozen handoff lease expired" }
                                preparedHandoffPosition = frozenPosition
                                android.util.Log.i("GrandVisorSingleDecoder",
                                    "ARCHIVE_HANDOFF_FROZEN_PREPARE elapsedMs=${android.os.SystemClock.elapsedRealtime() - freezeStarted} " +
                                        "movingPrepareMs=${freezeStarted - prepareStarted} attempts=$attempts " +
                                        "frozenDeltaMs=${frozenPosition-target} proof=EXACT_FROZEN_RETAINED_LEASE")
                            }
                            }
                        }
                        if (bakedQualityReplacement && bakedCastSession != null)
                            releaseCastRelay(preserveQualityRestart = true)
                        if (preparedHandoffPosition!=null && !clearHandoff.clockFrozen) {
                            check(compatibleHostHandoff(session)) { "Running handoff owner changed" }
                            retainCompatibleHostDecoder = true
                        } else {
                            retainCompatibleHostDecoder = preparedHandoffPosition!=null && compatibleHostHandoff(session)
                        }
                        if (retainCompatibleHostDecoder) {
                            // No suspend point between admission and replacement:
                            // the single existing player is the sole video owner.
                            session.startupStage("COMPATIBLE_HOST_DECODER_RETAIN_CANDIDATE")
                            android.util.Log.i("GrandVisorSingleDecoder",
                                "S_DECODER_HANDOFF candidate=EXACT_INIT_SAME_HOST activeVideoDecoders=1 actualReuse=UNVERIFIED")
                        } else {
                        compositionReleaseGateOwner=capture
                        clearHandoff.beginDecoderRelease()
                        val before = selected.sumOf { it.feed.activeVideoDecoderCount }
                        selected.forEach { tile -> tile.feed.setProtectedCompositionVideoRole(false,
                            tile.w.toInt().coerceAtLeast(1), tile.h.toInt().coerceAtLeast(1)) }
                        val results = coroutineScope { selected.map { async { it.feed.awaitVideoDecoderRelease(3_000L) } }.awaitAll() }
                        released = (before - selected.sumOf { it.feed.activeVideoDecoderCount }).coerceAtLeast(0)
                        if (results.any { !it } || observedActiveVideoDecoders != 0) throw IOException("Source video decoder release was not confirmed")
                        session.startupStage("SOURCE_DECODERS_RELEASED")
                        android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_HANDOFF preflight=PASS observedReleases=$released activeVideoDecoders=0")
                        }
                    },
                    replaceHost = { session -> traceActionStage(PlanAActionTrace.Stage.INSTALL) {
                        val programme=requireNotNull(preparedProgramme)
                        val tileBinding = requireNotNull(preparedTileBinding)
                        validateSelection()
                        if(programme!=(selected.firstOrNull{it.audible}?.feed?.sourceStream?.profileLabel?.takeIf{it in session.audioUris}?:session.clockLabel))
                            throw kotlinx.coroutines.CancellationException("Archive programme changed during handoff")
                        if (videoSpliceReady) {
                            check(previousVideoGraph!=null && compatibleHostHandoff(session, true)) {
                                "Camera host changed before publication count=$observedActiveVideoDecoders " +
                                    "sameScene=${host.feed.archiveSceneSession === previousScene} " +
                                    "hardware=${host.feed.activeVideoDecoderHardware} reuse=${host.feed.archiveReuseResult}"
                            }
                            check(host.feed.publishArchiveVideoSplice(previousVideoGraph,session)) {
                                "Camera frame or surface receipt changed before publication"
                            }
                            val atlas=checkNotNull(host.feed.installedArchiveAtlas)
                            val visible=if (expansion?.mask?.changed==true) tiles.toList() else selected
                            val hidden=selected.filter { expansion?.mask?.isHidden(it.id)==true }
                                .map { RemovedAtlasFeed(it.id,it.channel,it.feed.sourceStream) }
                            visible.filter { it!==host }.forEach { it.feed.suspendForArchiveComposition() }
                            nativeArchiveTiles=visible
                            clearSceneBinding=InstalledSceneBinding(atlas,tileBinding,installedTilePresentation(selected))
                            selectionTransitions.publishInstalled(clearSceneBinding)
                            val projection=ClearProjection(atlas.generation,visible.map{it.id}.toSet(),System.nanoTime(),
                                hidden,layoutOnly=false,undoDeadlineMs=if (hidden.isEmpty()) null else android.os.SystemClock.elapsedRealtime())
                            clearProjection=projection
                            if (expandingSelection===expansion) expandingSelection=null
                            if (hidden.isNotEmpty()) scheduleCameraRetirement(host,projection)
                            submittedClearScene=null
                            stableClearScene = null
                            observeSelectionOwner(host.feed,actionTrace)
                            host.feed.traceInstalledCodec(actionTrace,session,atlas)
                            planRHostInstalledAtMs=android.os.SystemClock.elapsedRealtime()
                            singleDecoderFallbackTileId=null
                            archiveCompositionStarting=false
                            session.startupStage("COMPATIBLE_VIDEO_SPLICE_SUBMITTED")
                            phase="ACTIVE"
                            return@traceActionStage
                        }
                        if (retainCompatibleHostDecoder) {
                            check(observedActiveVideoDecoders == 1 && host.feed.archiveSceneSession === previousScene &&
                                host.feed.canRetainArchiveDecoder(session,programme)) { "Compatible decoder owner changed before installation" }
                            if (!clearHandoff.clockFrozen) {
                                val currentPosition = programmeClockFeed.player.currentPosition.coerceAtLeast(0L)
                                check(session.tryRetainCachedHandoffAt(currentPosition)) {
                                    "Running handoff crossed an unprepared fragment; incumbent retained"
                                }
                                preparedHandoffPosition = currentPosition
                            }
                            clearHandoff.beginDecoderRelease()
                        }
                        val handoffPositionMs = preparedHandoffPosition ?: programmeClockFeed.player.currentPosition.coerceAtLeast(0)
                        sceneOutputSize = 0 to 0
                        // Register the observable host before advertising the
                        // clear HEVC atlas. Otherwise Compose can see a scene
                        // with no host and temporarily expose the raw coded
                        // picture through an old per-tile PlayerView.
                        showProtectedCompositionPresentation(host, selected, sceneLayout = true)
                        check(protectedCompositionHost === host) {
                            "Clear composition host was not registered before atlas activation"
                        }
                        // The previous rolling atlas must never be described
                        // as a finite scene, even if Media3 installation fails.
                        // Its independently owned DASH bytes are retired by
                        // FeedPlayer only after the replacement media is installed.
                        if (retainingRollingForClear) {
                            protectedRollingScene = null
                            protectedCompositionAudioMaster = null
                            composedArchiveOriginMs = null
                            composedArchiveFillingBuffer = false
                            protectedActualRenditions = emptyMap()
                            protectedReportedGeometry = null
                            protectedReportedLabels = emptyList()
                        }
                        nativeArchiveTiles = selected
                        android.util.Log.i("GrandVisorSingleDecoder",
                            "F1_SCENE_UI_ACTIVATED path=CLEAR_ARCHIVE sources=${selected.size} " +
                                "atlas=${session.width}x${session.height} hostRegistered=true " +
                                "view=FULL_CANVAS windowMapping=SOURCE_RECTS")
                        // One Media3 player now loads both the composed video and selected audio.
                        // Stopped originals perform no downloads and cannot move its clock.
                        selected.forEach {
                            if (!retainCompatibleHostDecoder || it !== host) it.feed.suspendForArchiveComposition()
                            if (!retainCompatibleHostDecoder || it !== host) it.feed.setAudible(false)
                        }
                        if (settings.nativeRustStitching && !castingActive && !castPlaybackHandedOff)
                            session.configureNativeClear(context)
                        else session.disableNativeClear("PREFERENCE_OR_CAST_ROUTE", settings.nativeRustStitching)
                        if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
                        if(reservedArchiveStartupOwner===capture)reservedArchiveStartupOwner=null
                        val planRInstalledAt=android.os.SystemClock.elapsedRealtime()
                        host.feed.startArchiveVodPlayback(session, handoffPositionMs, playing, programme,
                            compatibleDecoderCandidate = retainCompatibleHostDecoder,
                            preparedCandidate = preparedSourceCandidate)
                        val installed = checkNotNull(host.feed.installedArchiveAtlas)
                        check(installed.owner === host.feed && installed.sourceLabels == session.sourceLabels) {
                            "Installed clear atlas identity changed during handoff"
                        }
                        clearProjection = null
                        submittedClearScene = null
                        stableClearScene = null
                        clearSceneBinding = InstalledSceneBinding(installed, tileBinding, installedTilePresentation(selected))
                        selectionTransitions.publishInstalled(clearSceneBinding)
                        observeSelectionOwner(host.feed,actionTrace)
                        host.feed.traceInstalledCodec(actionTrace,session,installed)
                        planRHostInstalledAtMs=planRInstalledAt;planRHostGeneration++
                        singleDecoderFallbackTileId = null
                        transferred = true
                        if (compactTrialPreparationOwner === capture) compactTrialPreparationOwner = null
                        archiveCompositionStarting = false
                        host.feed.setAudible(!mutedAll && !castingActive)
                        decoderMode = DecoderMode.SINGLE
                        phase = "BUFFERING"
                    } },
                    restoreSources = {
                        // Startup rolls back before propagating a synchronous
                        // handoff failure. Keep its fresh recovery generation.
                        val attempted = prepared
                        if (transferred && videoSplice != null && attempted != null &&
                            previousVideoGraph != null && playbackWork.capture === capture &&
                            compositionDiagnosticOwner.isOwner(diagnosticGeneration) &&
                            host.feed.rejectClaimedArchiveSplice(previousVideoGraph,attempted)) {
                            clearHandoff.rejectClaim()
                            retryableFailure = false
                            android.util.Log.w("GrandVisorSingleDecoder",
                                "CAMERA_HANDOFF result=CLAIMED_OUTPUT_FAILED recovery=AUTHORIZED_FALLBACK")
                        }
                        if(clearHandoff.requiresRecovery)
                            startupRollbackGeneration = recoverAfterRollback()
                        else restore()
                    },
                    dispose = { session ->
                        val lease = preparedSourceCandidate?.preflight
                        if(lease!=null) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            // Dispatch alone does not establish attachment. The real
                            // MediaPeriod creation on the same source is the receipt.
                            val attached=transferred &&
                                kotlinx.coroutines.withTimeoutOrNull(1500L) { lease.playerAttached.await();true }==true
                            if(transferred) session.startupStage(if(attached)"MEDIA3_SOURCE_ONLY_TRANSFER_ACKNOWLEDGED" else "MEDIA3_SOURCE_ONLY_TRANSFER_UNVERIFIED")
                            val retired=kotlinx.coroutines.withTimeoutOrNull(1500L) { lease.retire().await() }==true
                            PlanA2ActivationEvidence.mark(if(attached&&retired)PlanA2ActivationEvidence.Event.SOURCE_TIMELINE_TRANSFERRED
                                else PlanA2ActivationEvidence.Event.SOURCE_TIMELINE_FALLBACK)
                            if(!retired) {
                                settings.updateArchiveTimelinePreflightExperiment(false)
                                android.util.Log.e("GrandVisorSingleDecoder","MEDIA3_SOURCE_ONLY_RETIREMENT_UNCONFIRMED")
                            }
                        }
                        if (!transferred) session.close()
                    },
                    validatePrepared = ::validateSelection,
                    beforeRelease = { session ->
                        // Mandatory audio readiness must not retire a working scene on failure.
                        val requestedProgramme=selected.firstOrNull{it.audible}?.feed?.sourceStream?.profileLabel?:session.clockLabel
                        if(retainingRollingForClear&&requestedProgramme !in session.audioUris &&
                            (requestedProgramme!=session.clockLabel||session.audioUri==null))
                            throw IOException("Selected programme unavailable for finite handoff; previous rolling scene retained")
                        val programme=requestedProgramme.takeIf{it in session.audioUris}?:session.clockLabel
                        traceActionStage(PlanAActionTrace.Stage.PROGRAMME) { session.awaitProgramme(programme) }
                        validateSelection()
                        if(programme!=(selected.firstOrNull{it.audible}?.feed?.sourceStream?.profileLabel?.takeIf{it in session.audioUris}?:session.clockLabel))
                            throw kotlinx.coroutines.CancellationException("Archive programme changed during preparation")
                        preparedProgramme=programme
                        awaitActiveEdit()
                        protectActivePlayer()
                        val timelineExperiment = settings.archiveTimelinePreflightExperiment && DiagnosticLogs.recording
                        if(allowPersistentVideoSplice && diagnosticAnchorMs==null && previousVideoGraph!=null && previousScene!=null && previousBinding!=null &&
                            playing && (!isTv || reservedReplacement || previousVideoGraph.adaptiveVideoEligible) && !inPip && !arranging && !handPlaced && !laptopActive &&
                            (layoutMode in listOf(LayoutMode.GRID, LayoutMode.FEATURED) || (reservedReplacement || previousVideoGraph.adaptiveVideoEligible) && layoutMode==LayoutMode.TV) &&
                            compatibleHostHandoff(session, true)) {
                            videoSplice=prepareArchiveVideoSplice(host.feed,previousVideoGraph,previousScene,session,
                                previousBinding,programme,::validateSelection,actionTrace) { cameraBlock = it }
                        } else if (previousVideoGraph?.adaptiveVideoEligible == true &&
                            !host.feed.adaptiveDecoderFits(session)) {
                            cameraBlock = CameraBlock.CAPACITY
                        }
                        // Preserve the benchmark control. Ordinary compatible playback can prepare
                        // the exact replacement source while the incumbent is still advancing.
                        val compatibleLookAhead = !controlledPlaybackExperiment && diagnosticAnchorMs == null &&
                            playing && programmeClockFeed.player.isPlaying && compatibleHostHandoff(session)
                        if (videoSplice==null && !preserveProgramme && !reservedReplacement && (timelineExperiment || compatibleLookAhead) &&
                            !retainingRollingForClear && !bakedQualityReplacement && compactTrialBaseline==null &&
                            !castingActive && !castBusy && !castPlaybackHandedOff &&
                            !externalDisplayActive && !externalDisplayRequested && !replayClipRunning &&
                            !replayClipRequested && observedActiveVideoDecoders==1) {
                            preparedSourceCandidate=host.feed.prepareArchiveVodSourceCandidate(
                                context,session,programme,waitMs=if(timelineExperiment)4_000L else 2_500L)
                            if(preparedSourceCandidate?.preflight==null)
                                PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SOURCE_TIMELINE_FALLBACK)
                            validateSelection()
                        }
                        // Validate the immutable tile/source mapping before any
                        // decoder is released or the incumbent atlas is replaced.
                        preparedTileBinding = InstalledClearTileBinding(session.sourceLabels,
                            selected.map { it.id to it.feed.sourceStream.profileLabel })
                    },
                )
                optionalPause?.close()
                if (compositionHandoffOwner === capture) compositionHandoffOwner = null
                if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
                finishCameraPublication()
                var previousLog = ""
                var lastEvidenceAt = 0L
                var readySince: Long? = null
                // Projection can move the installed player to another tile
                // without replacing its session. Follow that exact player only.
                val installedOwner = host.feed
                while (true) {
                    if (host.feed !== installedOwner || host !in tiles) {
                        host = protectedCompositionHost?.takeIf { it in tiles && it.feed === installedOwner }
                            ?: throw kotlinx.coroutines.CancellationException("Archive host retired")
                    }
                    val optionalDemand = installedOwner.archiveOptionalDemand(playbackSpeed)
                    // A splice keeps the player but can replace its active source.
                    // Retire passed lookahead against the scene being played.
                    host.feed.archiveSceneSession?.updateNativePlaybackDemand(host.feed.player.currentPosition,
                        host.feed.player.totalBufferedDuration, playbackSpeed, playing && !host.feed.buffering,
                        optionalDemand.first, optionalDemand.second, optionalDemand.third)
                    host.feed.problem?.let { throw IOException("Composed playback failed: $it") }
                    if (host.feed.hasRenderedFirstFrame && observedActiveVideoDecoders > 1) throw IOException("Expected one active video decoder; callbacks report $observedActiveVideoDecoders")
                    if (host.feed.hasRenderedFirstFrame && host.feed.activeVideoDecoderHardware == "hardware NO") throw IOException("Composed video selected a software decoder")
                    if (host.feed.hasRenderedFirstFrame && prepared?.compactTrialActive == true &&
                        prepared?.compactTrialCodecConfigured(host.feed.activeVideoDecoderName) != true)
                        throw IOException("Compact atlas codec identity was not independently confirmed")
                    phase = when {
                        host.feed.player.playbackState == Player.STATE_ENDED -> "ENDED"
                        browsing -> "VIDEO SUSPENDED WHILE BROWSING"
                        observedActiveVideoDecoders == 0 -> "WAITING FOR VIDEO DECODER"
                        host.feed.buffering -> "BUFFERING"
                        !host.feed.hasRenderedFirstFrame -> "WAITING FOR FIRST FRAME"
                        !playing -> "PAUSED"
                        else -> "ACTIVE"
                    }
                    if (!browsing && host.feed.player.playbackState == Player.STATE_READY && !host.feed.hasRenderedFirstFrame) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (readySince == null) readySince = now
                        if (now - requireNotNull(readySince) > 15_000L) throw IOException("Decoder was ready but did not render a first frame")
                    } else readySince = null
                    diagnostic()
                    val log = "$phase decoder=${host.feed.activeVideoDecoderName} activeVideoDecoders=$observedActiveVideoDecoders firstFrame=${host.feed.hasRenderedFirstFrame}"
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (log != previousLog || now - lastEvidenceAt >= 5_000L) {
                        android.util.Log.i("GrandVisorSingleDecoder", "F1_COMPOSITION_PLAYBACK path=finite " +
                            "content=$contentId attempt=${attempt + 1} feeds=${selected.size} " +
                            "stage=${phase.replace(' ', '_')} activeVideoDecoders=$observedActiveVideoDecoders " +
                            "sceneOutput=${sceneOutputSize.first}x${sceneOutputSize.second} " +
                            host.feed.compositionPlaybackEvidence())
                        previousLog = log
                        lastEvidenceAt = now
                    }
                    kotlinx.coroutines.delay(500L)
                }
            } catch (backend: app.grandvisor.tiled.ArchiveVodBackendRequired) {
                if(reserveAtStartup || reservedReplacement || preserveProgramme){
                    if (reserveAtStartup) {
                        restore()
                        resumeNativeFallback()
                    } else {
                        leaveProgrammePlaying("These feeds need a different playback format")
                    }
                    android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_RESERVED_BACKEND_DECLINED initial=$reserveAtStartup")
                }else if(fixedDiagnosticTrial!=null){
                    fixedDiagnosticTrial.failTransportPreparation()
                    singleDecoderFailure="Transport candidate changed the validated replay route"
                }else if (bakedQualityReplacement) {
                    singleDecoderFailure = if (backend is app.grandvisor.tiled.GrowingArchiveBackendRequired)
                        "The selected feed is still live or finalizing; the existing Cast stream is unchanged."
                    else "The selected quality cannot use the authorized clear baked Cast route."
                    message = singleDecoderFailure
                } else {
                    useExistingBackend = true
                    if (allowRouteHint && PlanRProduction.reuse &&
                        playbackWork.capture === capture &&
                        tiles.map { it.id to it.feed } == sourceIdentity &&
                        selected.map { qualityFor(it).targetHeight } == requestedHeights &&
                        (backend is app.grandvisor.tiled.ProtectedArchiveBackendRequired ||
                            backend is app.grandvisor.tiled.GrowingArchiveBackendRequired)) {
                        rollingRouteHint.remember(contentId, sourceOwners, requestedHeights,
                            android.os.SystemClock.elapsedRealtime())
                    }
                }
                android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_BACKEND_HANDOFF reason=${backend.message ?: "DASH_OR_PROTECTED"} " +
                    "requested=${PerFeedQualityPolicy.description(selected.map { it.feed.sourceStream.profileLabel }, selected.map(::qualityFor))} " +
                    "sourceDecodersTouched=${startup.sourceDecodersTouched}")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (startup.sourceDecodersTouched || deferredColdFallback) restore()
                phase = "CANCELLED"
                diagnostic()
                throw cancelled
            } catch (error: Exception) {
                val rolledBack = startupRollbackGeneration?.takeIf(compositionDiagnosticOwner::isOwner)
                if (rolledBack == null &&
                    (!compositionDiagnosticOwner.isOwner(diagnosticGeneration) || playbackWork.capture !== capture)) {
                    android.util.Log.i("GrandVisorSingleDecoder", "F1_COMPOSITION_IGNORED_OBSOLETE_ERROR path=CLEAR class=${error.javaClass.simpleName}")
                    return@launchCapture
                }
                val avcOffer = generateSequence(error as Throwable) { it.cause }.take(16)
                    .filterIsInstance<app.grandvisor.tiled.AvcOnlyHlsOffer>().firstOrNull()
                if (avcOffer != null && phase == "PREFLIGHT" && rolledBack == null && !transferred && !startup.sourceDecodersTouched &&
                    !bakedQualityReplacement && diagnosticAnchorMs == null && protectedCompositionHost == null &&
                    localAvcArchiveEligible(contentId) && !inPip && !browsing &&
                    selected.all { it.feed.playerOrNull != null && (reserveAtStartup || !it.feed.deferredClearOrdinarySource) } &&
                    ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(selected.map { it.feed.sourceStream }, avcOffer.source)) {
                    validateSelection()
                    ordinaryAvcArchive = OrdinaryAvcArchive(contentId, avcOffer.source)
                    phase = "AVC_MANIFEST_ADMISSION"
                    diagnostic()
                    android.util.Log.i("GrandVisorSingleDecoder",
                        "ARCHIVE_AVC_COMPATIBILITY content=$contentId selected=${selected.size} limit=$MAX_AVC_FEEDS")
                    if (reserveAtStartup) restore()
                    else if (selected.size in 2..MAX_AVC_FEEDS) prepareAvcProgramme() else {
                        resumeNativeFallback()
                        singleDecoderFailure = "Select up to $MAX_AVC_FEEDS AVC cameras."
                        message = singleDecoderFailure
                    }
                    return@launchCapture
                }
                if (reserveAtStartup && !transferred) {
                    restore()
                    android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_RESERVED_STARTUP_DECLINED class=${error.javaClass.simpleName}")
                    return@launchCapture
                }
                failure = DiagnosticRedaction.redact(error.message ?: error.javaClass.simpleName).take(400)
                val failedAt = phase
                phase = "FAILED"
                val retryWithoutCompact = prepared?.compactTrialActive == true && clearHandoff.decoderReleaseStarted
                retryableFailure = when (error) {
                    is app.grandvisor.tiled.ArchiveVodMediaException -> error.retryable
                    else -> app.grandvisor.tiled.CaptureFailure.from(error).retryable
                }
                if (reservedReplacement || preserveProgramme || clearHandoff.claimFailed) retryableFailure = false
                // Strict HTTP/3 cannot silently switch transport. A failed
                // experiment on a retained scene restores STANDARD promptly
                // rather than retrying the same unavailable QUIC path for 60s.
                if(diagnosticAnchorMs!=null){
                    retryableFailure=false
                    if(fixedDiagnosticTrial!=null && PlanRProduction.current===fixedDiagnosticTrial)
                        fixedDiagnosticTrial.failTransportPreparation()
                }
                if(failedAt=="PREFLIGHT"&&retainingPreviousScene&&!clearHandoff.decoderReleaseStarted&&
                    strictStartupTrial!=null&&PlanRProduction.current===strictStartupTrial&&
                    strictStartupTrial.failStrictHttp3Startup(failure.orEmpty())){
                    retryableFailure=false
                }
                decoderMode = settings.decoderMode
                singleDecoderFailure = failure
                recordPlaybackActionError(failedAt, failure.orEmpty())
                lastCompositionFailure = "$failedAt · ${selected.size} feeds · $failure"
                // Preserve the failure evidence before restore cancels this capture's ownership.
                diagnostic()
                if (retryWithoutCompact) {
                    // restore() revokes the failed publisher and cancels this
                    // capture. Fence recovery with a NEW generation, never
                    // allow the failed scene's old callback to start a player.
                    val recoveryGeneration = rolledBack ?: recoverAfterRollback() ?: return@launchCapture
                    val recoveryIds = selected.map { it.id to it.feed }
                    message = "Compact atlas rejected. Restoring the original atlas."
                    android.util.Log.w("GrandVisorSingleDecoder","ARCHIVE_COMPACT_TRIAL_REJECTED retry=BASELINE_AFTER_HANDOFF")
                    playbackWork.scheduleRetry(scope,500L) {
                        if (compositionDiagnosticOwner.isOwner(recoveryGeneration) &&
                            settings.decoderMode == DecoderMode.SINGLE && playbackWork.capture == null &&
                            !singleDecoderSceneActive && !castingActive && !castPlaybackHandedOff && !castBusy &&
                            tiles.map { it.id to it.feed } == recoveryIds &&
                            selected.associate { it.feed.sourceStream.profileLabel to qualityFor(it).targetHeight } == desired)
                            startArchiveSingleDecoderComposition(contentId, attempt + 1, suppressCompactTrial = true,
                                actionTrace = actionTrace?.takeIf { it === selectionTrace })
                    }
                    return@launchCapture
                }
                finishSelectionTrace("ARCHIVE_FAILED_$failedAt", actionTrace)
                if(clearHandoff.requiresRecovery&&!clearRestored)
                    startupRollbackGeneration=recoverAfterRollback()
                else if(startup.sourceDecodersTouched&&!clearRestored)restore()
                if (!clearHandoff.requiresRecovery&&retainingPreviousScene) {
                    // A failed quality preflight must not tear down an already working
                    // one-decoder scene. Its existing atlas and media session remain live.
                    android.util.Log.i("GrandVisorSingleDecoder", "QUALITY_PREFLIGHT_FAILED_PREVIOUS_SCENE_RETAINED")
                } else if(!clearHandoff.requiresRecovery){
                    if (settings.decoderMode == DecoderMode.SINGLE) resumeNativeFallback()
                    else { selected.forEach { it.feed.playerOrNull?.playWhenReady = false }; applyVideoBudget() }
                }
                diagnostic()
                message = if (clearHandoff.claimFailed)
                    "Playback was interrupted during the camera change. Retry when playback resumes."
                else if (preserveProgramme && !clearHandoff.requiresRecovery && singleDecoderSceneActive)
                    "Camera change could not finish. The existing selection was kept. Use Retry."
                else "Single decoder could not start. " +
                    (if (singleDecoderFallbackTileId != null && !singleDecoderSceneActive)
                        "Showing one feed while you retry."
                    else "Use Retry or select Multiple decoders in Settings.")
                android.util.Log.w("GrandVisorSingleDecoder", "ARCHIVE_VOD_FAILED stage=$failedAt " +
                    "retryable=$retryableFailure fallback=${singleDecoderFallbackTileId != null} reason=$failure")
            } finally {
                if (expandingSelection===expansion) expandingSelection=null
                archivePreparationOwner.finish(capture, !catalogueClosed && ordinaryNativeReplay)
                optionalPause?.close()
                if (reservedArchiveStartupOwner === capture) reservedArchiveStartupOwner = null
                if (compositionHandoffOwner === capture) compositionHandoffOwner = null
                if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
                finishCameraPublication()
                if (compactTrialPreparationOwner === capture) compactTrialPreparationOwner = null
                if (playbackWork.capture === capture) {
                    archiveCompositionStarting = false
                    // Protected/rolling fallback must get its normal source ownership.
                    if (deferredColdFallback && !transferred && useExistingBackend) resumeNativeFallback()
                    if (!transferred && !useExistingBackend && settings.decoderMode == DecoderMode.MULTIPLE)
                        selected.filter { it in tiles }.forEach { it.feed.playerOrNull?.playWhenReady = playing }
                }
            }
            if (useExistingBackend && compositionDiagnosticOwner.isOwner(diagnosticGeneration)){
                // A real protected/growing offer cannot inherit a clear atlas
                // owner or its immutable source mapping.
                // An unsupported rolling feed count must not first destroy
                // a working finite host; the rolling admission reports it.
                startRollingArchiveSingleDecoderComposition(contentId, attempt, actionTrace?.id)
            }else if (retryableFailure && !controlledPlaybackExperiment && deferredSceneFailureToken?.let(selectionTransitions::isPending)!=true &&
                compositionDiagnosticOwner.isOwner(startupRollbackGeneration?:diagnosticGeneration) &&
                attempt < SINGLE_DECODER_AUTO_RETRIES && settings.decoderMode == DecoderMode.SINGLE) {
                val recoveryGeneration=startupRollbackGeneration?:diagnosticGeneration
                val originalIds=selected.map{it.id to it.feed}
                android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_RETRY requested=AUTO attempt=${attempt + 1} delayMs=${500L * (attempt + 1)}")
                playbackWork.scheduleRetry(scope, 500L * (attempt + 1)) {
                    if (compositionDiagnosticOwner.isOwner(recoveryGeneration) &&
                        settings.decoderMode == DecoderMode.SINGLE && tiles.map{it.id to it.feed}==originalIds &&
                        selected.associate{it.feed.sourceStream.profileLabel to qualityFor(it).targetHeight}==desired &&
                        (!singleDecoderSceneActive||!clearHandoff.decoderReleaseStarted&&replacingActiveScene&&host.feed.archiveSceneSession===previousScene)) {
                        startArchiveSingleDecoderComposition(contentId, attempt + 1,
                            suppressCompactTrial = suppressCompactTrial, actionTrace = actionTrace?.takeIf { it === selectionTrace })
                    }
                }
            }
        }
    }

    private fun localProgrammeMayAdvance(tile: Tile) =
        tile.audible && playing && !browsing && pressurePausedFeed == null &&
            !castPlaybackHandedOff && !castingActive && !castBusy && !externalDisplayRequested &&
            !externalDisplayActive && !replayClipRequested && !replayClipRunning && !inPip &&
            !tile.feed.isArchiveVodPlayback && !tile.feed.deferredClearOrdinarySource

    private fun alignedRollingProgramme(old:Tile,next:Tile):Boolean {
        val clock=old.feed.playerOrNull ?: return false
        val player=next.feed.playerOrNull ?: return false
        return old !== next && next !== protectedCompositionHost && next.contentId==old.contentId &&
            !next.audible && next.feed.activeVideoDecoderCount==0 && player.playerError==null &&
            !clock.isCurrentMediaItemLive && !player.isCurrentMediaItemLive &&
            player.currentTracks.isTypeSupported(C.TRACK_TYPE_AUDIO) &&
            app.grandvisor.tiled.ArchiveCameraChange.sameProgrammeWindow(
                old.feed.windowStartMs(),next.feed.windowStartMs(),clock.currentPosition,player.duration)
    }

    /** Validate authorised archive media completely before changing any source decoder. */
    private fun startRollingArchiveSingleDecoderComposition(contentId: Long, attempt: Int, traceId: Long?,
        retiringIds:Set<Int> = emptySet(), removalEpoch:Long? = null, successorId:Int? = null) {
        // Rolling captures can outlive the tap by hours. Keep only its ID.
        fun activeTrace() = selectionTrace?.takeIf { it.id == traceId && it.contentId == contentId }
        logStitchingEngine(NativeStitchingSelection.Path.PROTECTED)
        var pendingRemoval = retiringIds.isNotEmpty()
        val selectedTiles = tiles.filter { it.contentId == contentId && it.id !in retiringIds }
        if (pendingRemoval && (selectionTransitions.authority().epoch != removalEpoch ||
            app.grandvisor.tiled.ArchiveCameraChange.rollingSurvivors(tiles.map { it.id },retiringIds,
                protectedCompositionHost?.id,protectedCompositionAudioMaster?.id,successorId) != selectedTiles.map { it.id })) return
        val previousLayout = layoutMode
        if (selectedTiles.size !in 2..8 || selectedTiles.size + retiringIds.size != tiles.size) {
            singleDecoderFailure = "This protected archive backend supports up to eight compatible feeds behind a hardware gate. Clear archives can use up to 24 when their picture fits the decoder."
            message = singleDecoderFailure
            decoderMode = settings.decoderMode
            if (protectedCompositionHost == null &&
                !resumeLocalSingleFallback(tiles.toList(), tiles.firstOrNull { it.audible })) {
                tiles.forEach { it.feed.playerOrNull?.playWhenReady = false }
                applyVideoBudget()
            }
            return
        }
        val labels = selectedTiles.map { it.feed.sourceStream.profileLabel }
        if (labels.distinct().size != labels.size) {
            singleDecoderFailure = "Single decoder needs different feeds from the same archive."
            message = singleDecoderFailure
            decoderMode = settings.decoderMode
            tiles.forEach { it.feed.playerOrNull?.playWhenReady = false }
            applyVideoBudget()
            return
        }
        val rollingTileBinding=InstalledClearTileBinding(labels,selectedTiles.map{it.id to it.feed.sourceStream.profileLabel})
        val selectedQualities = selectedTiles.map(::qualityFor)
        val mixedRequested = PerFeedQualityPolicy.commonDecoderQuality(selectedQualities) == null
        val composedQuality = PerFeedQualityPolicy.commonDecoderQuality(selectedQualities) ?: VideoQuality.AUTO
        // Do not reject different preference labels without looking at the actual
        // protected video. Preserve each requested source resolution; independently
        // validate SPS/PPS tiles and matching CBCS IV/KID before player handoff.
        val feeds = selectedTiles.zip(labels).map { (tile, label) ->
            F1DashFeedCapture.Feed(label, tile.feed.sourceStream.url,
                qualityFor(tile).targetHeight.takeIf { height -> height > 0 })
        }
        // Retain the existing finite decoder while preparing either the exact
        // fixed-clock DASH replacement or a real ordinary HLS programme timeline.
        // HLS cannot borrow the finite atlas's clock without independent PDT proof.
        val fixedDash = feeds.all { ManifestProtocol.fromUrl(it.manifestUrl) == ManifestProtocol.DASH }
        val growingHlsCandidate = feeds.all { ManifestProtocol.fromUrl(it.manifestUrl) == ManifestProtocol.HLS }
        val previousProgramme = selectedTiles.singleOrNull { it.audible }
        val previousFiniteHost = protectedCompositionHost?.takeIf { candidate ->
            singleDecoderSceneActive && settings.decoderMode == DecoderMode.SINGLE &&
                candidate in selectedTiles && candidate.feed.hasRenderedFirstFrame &&
                candidate.feed.activeVideoDecoderCount == 1 && observedActiveVideoDecoders == 1 &&
                candidate.feed.archiveSceneSession?.sourceLabels == labels &&
                previousProgramme != null &&
                (fixedDash || growingHlsCandidate && previousProgramme !== candidate &&
                    previousProgramme.feed.isParkedArchiveProgramme &&
                    candidate.feed.archiveSceneSession?.archiveStartTimeMs?.let { it > 0L } == true) &&
                !archiveCompositionStarting && compositionHandoffOwner == null &&
                !castingActive && !castBusy && !castPlaybackHandedOff &&
                !externalDisplayActive && !externalDisplayRequested &&
                !replayClipRunning && !replayClipRequested
        }
        if(needsDeferredModeRestore() && previousFiniteHost == null) {
            restoreDeferredOrdinaryRoute("rolling playback"){startRollingArchiveSingleDecoderComposition(contentId,attempt,traceId)}
            return
        }
        // A retained finite scene may have descriptor-only ordinary sources.
        // Their exact authorized replacements belong to this transaction until
        // the validated synchronous handoff; never materialize a selected descriptor.
        val deferredFiniteOwners = if(previousFiniteHost!=null)
            selectedTiles.filter{deferredSourceScopes.containsKey(it.feed)}.associateWith{it.feed}
            else emptyMap()
        val stagedFiniteOrdinary = linkedMapOf<Tile,FeedPlayer>()
        val previousFiniteFeed = previousFiniteHost?.feed
        val previousFiniteSession = previousFiniteFeed?.archiveSceneSession
        val previousProgrammeFeed = previousProgramme?.feed
        val retainGrowingFinite = previousFiniteHost != null && growingHlsCandidate && !fixedDash
        var warmedProgramme = false
        var finiteTransitionRetired = false
        var frozenFinitePosition: Long? = null
        fun ownsFiniteFallback(): Boolean = previousFiniteHost != null &&
            !finiteTransitionRetired && protectedCompositionHost === previousFiniteHost &&
            singleDecoderSceneActive && previousFiniteHost.feed === previousFiniteFeed &&
            previousFiniteFeed?.archiveSceneSession === previousFiniteSession &&
            previousProgramme?.audible == true && previousProgramme.feed === previousProgrammeFeed &&
            !castingActive && !castBusy &&
            !castPlaybackHandedOff && !externalDisplayActive && !externalDisplayRequested &&
            !replayClipRunning && !replayClipRequested
        if (singleDecoderSceneActive && previousFiniteHost == null)
            stopProtectedCompositionPresentation(keepSourceVideoDisabled=true)
        val retainedRolling=canRetainRollingHost(contentId,selectedTiles.map{it.feed.sourceStream},
            backendConfirmed = true)
        if (pendingRemoval && !retainedRolling) return
        // Same tile IDs can rebind players during authorization or recovery.
        // Do not let a suspended removal retire a replacement owner.
        var removalVideo = if (pendingRemoval) protectedCompositionHost?.feed?.playerOrNull else null
        var removalAudio = if (pendingRemoval) protectedCompositionAudioMaster?.feed?.playerOrNull else null
        val successor = selectedTiles.singleOrNull { it.id==successorId }
        val host = protectedCompositionHost?.takeIf{retainedRolling&&it in selectedTiles}
            ?: selectedTiles.firstOrNull { !it.audible && it !== successor } ?: selectedTiles.first()
        val audioMaster = successor ?: protectedCompositionAudioMaster?.takeIf{retainedRolling&&it in selectedTiles}
            ?: selectedTiles.firstOrNull { it !== host && it.audible } ?: selectedTiles.first { it !== host }
        fun preflightClock() = when {
            pendingRemoval && successor != null -> requireNotNull(protectedCompositionAudioMaster).feed.player
            !finiteTransitionRetired && previousFiniteFeed != null -> previousFiniteFeed.player
            else -> audioMaster.feed.player
        }
        // A growing HLS window must be anchored to the actual ordinary audio
        // player's timeline, not an inferred session start or the wall clock.
        // The capture rejects missing or shifted origins without publishing video.
        fun growingReference(): app.grandvisor.tiled.GrowingHlsClock.Reference? {
            if(retainGrowingFinite && !finiteTransitionRetired) {
                if(!warmedProgramme)return null
                return app.grandvisor.tiled.GrowingHlsHandoffClock.reference(
                    audioMaster.feed.sourceStream.profileLabel,
                    previousFiniteSession?.archiveStartTimeMs,
                    (stagedFiniteOrdinary[audioMaster]?:audioMaster.feed).windowStartMs())
            }
            val player = (stagedFiniteOrdinary[audioMaster]?:audioMaster.feed).playerOrNull ?: return null
            val timeline = player.currentTimeline
            val index = player.currentMediaItemIndex
            if (timeline.isEmpty || index !in 0 until timeline.windowCount) return null
            val window = timeline.getWindow(index, Timeline.Window())
            val start = window.windowStartTimeMs
            if (window.isPlaceholder || start == C.TIME_UNSET || start <= 0L ||
                start > Long.MAX_VALUE / 1000L) return null
            return app.grandvisor.tiled.GrowingHlsClock.Reference(
                audioMaster.feed.sourceStream.profileLabel, start * 1000L)
        }
        val group = "archive-content-$contentId-${java.util.UUID.randomUUID()}"
        val diagnosticGeneration = compositionDiagnosticOwner.begin()
        singleDecoderDiagnostic = null
        val maxHeight = if (mixedRequested) selectedQualities.maxOf { it.targetHeight }
            .takeIf { it > 0 } ?: 1080
        else if (selectedTiles.size > 6 && composedQuality == VideoQuality.AUTO) {
            // AUTO can request a smaller entitled rendition for an 8-feed
            // atlas. Never silently change a user's explicit quality cap.
            540
        } else if (isTclG09()) {
            // The conservative TV height applies to AUTO only. Explicit
            // renditions must reach the actual atlas/hardware proof, or
            // fail explicitly there; do not cap a requested 1080p to 720p.
            composedQuality.targetHeight.takeIf { it > 0 }
                ?: if (selectedTiles.size > 4) 540 else 720
        } else composedQuality.targetHeight.takeIf { it > 0 } ?: 2160
        val autoPreferredHeight = autoCompositionHeight("ROLLING_LOCAL", selectedTiles, maxHeight)
        val capture = F1ArchiveFeedCapture(userAgent, api.ascendon.orEmpty(), api.entitlement.orEmpty(),
            maximumHeight = maxHeight, fullPictures = mixedRequested,
            nativeContext = context, nativeRequested = { settings.nativeRustStitching && !castingActive && !castPlaybackHandedOff },
            autoPreferredHeight = autoPreferredHeight,
            autoBandwidthBps = compositionBandwidthBudget(selectedQualities),
            recoveryPriority = if (retainedRolling || previousFiniteHost != null || audioMaster.feed.playerOrNull?.isPlaying == true)
                OriginRecoveryPriority.PREPARATION
                else OriginRecoveryPriority.PROGRAMME)
        android.util.Log.i("GrandVisorSingleDecoder", "F1_PROTECTED_MIXED_PREFLIGHT requested=" +
            PerFeedQualityPolicy.description(labels, selectedQualities) +
            " maxSourceHeight=$maxHeight fullPictures=true cbcsGate=REQUIRED")
        val evidence = "content=$contentId attempt=${attempt + 1} feeds=${feeds.size}"
        android.util.Log.i("GrandVisorSingleDecoder", "F1_COMPOSITION_START $evidence path=rolling maxSourceHeight=$maxHeight tclG09=${isTclG09()} " +
            "speed=$playbackSpeed requestedStartupLeadUs=${ArchiveBufferPolicy.protectedLeadUs(playbackSpeed)}")
        // A pure addition preserves every already authorized input and
        // the exact video/programme pair. A replacement can revoke an offer.
        val additive = retainedRolling && !isTclG09() && protectedCompositionHost === host &&
            protectedCompositionAudioMaster === audioMaster && protectedRollingScene?.let { installed ->
                selectedTiles.size > installed.sourceLabels.size &&
                    installed.binding.tiles.canHoldForResize(selectedTiles.map { it.id to it.feed.sourceStream.profileLabel })
            } == true
        val overlap = (pendingRemoval || additive) && ProtectedHevcLiveComposition.hasSpareSession() &&
            castResources.retainedCompositionGroups().isEmpty() &&
            runCatching { app.grandvisor.tiled.NativeStitchingDeviceBudget.sample(context) }.getOrNull()?.let { memory ->
                !memory.lowRam && !memory.lowMemory && memory.jvmHeadroom >= 96L*1024*1024 &&
                    app.grandvisor.tiled.NativeStitchingDeviceBudget.fragmentHeadroom(memory) >= 64L*1024*1024
            } == true
        val captureTicket=playbackWork.prepareCapture(capture,refreshInstalled=overlap) {
            ProtectedHevcLiveComposition.clearSelection(group, discardInitialization = true)
        }
        if(!playbackWork.ownsCapture(captureTicket))return
        var keepingVideoRole=false
        val startup = ArchiveCompositionStartup(stage = { stage, elapsed ->
            val actual = if (keepingVideoRole && stage == "SOURCES_RELEASED") "VIDEO_ROLE_RETAINED" else stage
            android.util.Log.i("GrandVisorSingleDecoder", "F1_STARTUP_STAGE path=ROLLING content=$contentId generation=$diagnosticGeneration stage=$actual elapsedMs=$elapsed")
        })
        var sourceIdentity = tiles.map { it.id to it.feed }
        var removalSuccessor = successor?.feed?.playerOrNull
        fun currentRemoval() = pendingRemoval && selectionTransitions.authority().epoch == removalEpoch &&
            removalVideo != null && protectedCompositionHost?.feed?.playerOrNull === removalVideo &&
            (successor == null || removalSuccessor != null && successor.feed.playerOrNull === removalSuccessor) &&
            removalAudio != null && protectedCompositionAudioMaster?.let { original ->
                original.feed.playerOrNull === removalAudio && original.audible &&
                    (if (successor != null) original.id in retiringIds && successor !== protectedCompositionHost
                     else original === audioMaster && original.feed === previousProgrammeFeed)
            } == true &&
            tiles.map { it.id to it.feed } == sourceIdentity &&
            !castingActive && !castBusy && !castPlaybackHandedOff && !externalDisplayActive &&
            !externalDisplayRequested && !replayClipRunning && !replayClipRequested &&
            settings.decoderMode == DecoderMode.SINGLE
        fun validateSelection() {
            if (pendingRemoval && !currentRemoval())
                throw kotlinx.coroutines.CancellationException("Rolling removal superseded")
            if (pendingRemoval && successor != null &&
                !alignedRollingProgramme(requireNotNull(protectedCompositionAudioMaster),successor))
                throw IOException("Replacement commentary no longer shares the programme clock")
            if (playbackWork.capture !== capture || qualityRestartPending ||
                tiles.map { it.id to it.feed } != sourceIdentity ||
                selectedTiles.map(::qualityFor) != selectedQualities)
                throw kotlinx.coroutines.CancellationException("Rolling selection superseded")
            if (previousFiniteHost != null && !finiteTransitionRetired && !ownsFiniteFallback())
                throw kotlinx.coroutines.CancellationException("Retained finite programme superseded")
            if(!finiteTransitionRetired && deferredFiniteOwners.any{(tile,owner)->
                    tile.feed!==owner || !ownsDeferredSource(tile)})
                throw kotlinx.coroutines.CancellationException("Deferred finite source authorization superseded")
        }
        fun stagedFiniteOriginsReady():Boolean {
            val origin=previousFiniteSession?.archiveStartTimeMs
            return deferredFiniteOwners.isEmpty() || origin!=null && origin>0L &&
                stagedFiniteOrdinary.keys==deferredFiniteOwners.keys &&
                stagedFiniteOrdinary.all{(tile,feed)->
                    feed.sourceStream===deferredFiniteOwners.getValue(tile).sourceStream &&
                        feed.playerOrNull?.playerError==null && feed.windowStartMs()==origin
                }
        }
        fun validateGrowingClock() {
            if(retainGrowingFinite&&!finiteTransitionRetired&&growingReference()==null)
                throw IOException("Ordinary HLS programme clock differs from the retained finite scene")
        }
        val measuredStartupLead=app.grandvisor.tiled.RollingStartupLead()
        val rollingPublication=app.grandvisor.tiled.RollingPublicationVersion()
        val keepRenderedRollingFallback=settings.decoderMode==DecoderMode.SINGLE&&
            protectedCompositionHost==null&&!castingActive&&!castBusy&&!castPlaybackHandedOff&&
            audioMaster.audible&&audioMaster.feed.hasRenderedFirstFrame&&
            audioMaster.feed.activeVideoDecoderCount==1&&observedActiveVideoDecoders==1
        // Removing the video host can leave the existing programme playing
        // with no picture. Its clock remains usable during rolling discovery.
        val programmeOwner = audioMaster.feed.playerOrNull
        val movingSource = !keepRenderedRollingFallback && settings.decoderMode == DecoderMode.SINGLE && protectedCompositionHost == null &&
            previousProgramme === audioMaster && PlanRNativeFallbackPolicy.movingProgramme(
                localProgrammeMayAdvance(audioMaster), programmeOwner?.isPlaying == true,
                audioMaster.feed.activeVideoDecoderCount, observedActiveVideoDecoders)
        fun retainRollingFallback():Boolean{
            if (ownsFiniteFallback()) {
                applyVideoBudget()
                previousFiniteFeed?.player?.playWhenReady = playing && !browsing
                return true
            }
            if (pendingRemoval && protectedRollingSceneActive) {
                if (currentRemoval()) {
                    applyVideoBudget()
                    val incumbent = requireNotNull(protectedCompositionHost).feed.player
                    incumbent.playWhenReady = playing && !browsing && pressurePausedFeed == null
                    preflightClock().playWhenReady = playing && !browsing && pressurePausedFeed == null
                }
                return true
            }
            if(retainedRolling&&protectedCompositionHost===host&&protectedCompositionAudioMaster===audioMaster&&host in tiles&&audioMaster in tiles){
                applyVideoBudget()
                val mayPlay=ArchiveBufferPolicy.audioMayPlay(playing,
                    host.feed.player.playbackState==Player.STATE_READY,composedArchiveFillingBuffer)
                audioMaster.feed.playerOrNull?.playWhenReady=mayPlay
                host.feed.playerOrNull?.playWhenReady=playing&&pressurePausedFeed!==host.feed&&
                    !composedArchiveFillingBuffer&&audioMaster.feed.player.playbackState==Player.STATE_READY
                selectedTiles.filter{it!==host&&it!==audioMaster}.forEach{it.feed.playerOrNull?.playWhenReady=false}
                return true
            }
            val keepAdvancing = movingSource && programmeOwner != null &&
                audioMaster.feed.playerOrNull === programmeOwner && PlanRNativeFallbackPolicy.movingProgramme(
                    localProgrammeMayAdvance(audioMaster), programmeOwner.isPlaying,
                    audioMaster.feed.activeVideoDecoderCount, observedActiveVideoDecoders)
            if((!keepRenderedRollingFallback && !keepAdvancing)||settings.decoderMode!=DecoderMode.SINGLE||
                protectedCompositionHost!=null||castingActive||castPlaybackHandedOff||
                audioMaster !in tiles||!audioMaster.audible)return false
            singleDecoderFallbackTileId=audioMaster.id
            applyVideoBudget()
            selectedTiles.filter{it in tiles}.forEach{
                it.feed.playerOrNull?.playWhenReady=playing&&it===audioMaster
            }
            return true
        }
        var lastSnapshot: F1DashFeedCapture.Snapshot? = null
        var releasedCount = 0
        var playback = "PREFLIGHT"
        var terminalReason: String? = null
        var retryableFailure = false
        var restored = false
        // Retain only an exact, independently audible rolling pair. Never
        // transfer this permission to a different player, MPD or DRM mode.
        val previousRollingAtlas = if (retainedRolling) protectedRollingScene?.descriptor else null
        fun stillOwnsRollingVideo():Boolean = previousRollingAtlas != null &&
            previousFiniteHost == null && protectedRollingScene?.descriptor === previousRollingAtlas &&
            protectedCompositionHost === host &&
            (if (pendingRemoval && successor != null) currentRemoval()
             else protectedCompositionAudioMaster === audioMaster && audioMaster.audible &&
                audioMaster.feed.playerOrNull === programmeOwner) &&
            !castingActive && !castBusy && !castPlaybackHandedOff && !externalDisplayActive &&
            !externalDisplayRequested && !replayClipRunning && !replayClipRequested &&
            observedActiveVideoDecoders == 1 && selectedTiles.none { it !== host && it.feed.activeVideoDecoderCount != 0 } &&
            host.feed.canKeepRollingVideoRole(previousRollingAtlas,capture.clearOutput)
        var rollingReleaseStarted=false
        var rollingRollbackGeneration:Long?=null
        var preflightPassed = false
        var expandedVerifiedGeometry: app.grandvisor.tiled.ProtectedHevcSceneGeometry.DecoderRequirements? = null
        var startupWake: app.grandvisor.tiled.RollingStartupWake? = null
        var movingProgramme: Player? = null
        var releaseBudgetMs = 0L
        var movingInstallMs = 0L
        var preparedProtected:FeedPlayer.PreparedProtectedPlayback?=null
        var composedFirstFrameSeen = false
        var composedCodec: String? = null

        fun diagnostics() {
            val rolledBack=rollingRollbackGeneration?.takeIf(compositionDiagnosticOwner::isOwner)
            if(rolledBack==null&&(!compositionDiagnosticOwner.isOwner(diagnosticGeneration)||playbackWork.capture!==capture))return
            if (!settings.diagnosticLogging && !DiagnosticLogs.recording) {
                if (singleDecoderDiagnostic != null) singleDecoderDiagnostic = null
                return
            }
            val snapshot = lastSnapshot
            singleDecoderDiagnostic = buildString {
                append("Source: F1 Archive · Composition feeds: ${selectedTiles.size}\n")
                append("Requested platform: " + selectedTiles.map { it.feed.sourceStream.requestedPlatform }.distinct().joinToString() + "\n")
                append("Player: " + selectedTiles.map { it.feed.sourceStream.playerType }.distinct().joinToString() + "\n")
                labels.forEach { label ->
                    append("$label manifest: ${snapshot?.actualManifests?.get(label)?.name ?: "UNVERIFIED"}\n")
                }
                append("HEVC/CMAF preflight: " + if (preflightPassed) "PASS\n" else "${snapshot?.detail ?: "VALIDATING"}\n")
                append("Media protection: ${capture.protection}\n")
                append("Composition: ${snapshot?.compositionStatus ?: "VALIDATING"}\n")
                snapshot?.outputTiming?.let { timing ->
                    val aheadMs = (timing.endUs / 1000L - preflightClock().currentPosition).coerceAtLeast(0L)
                    append("Prepared video ahead: ${aheadMs}ms\n")
                }
                if (startup.hostReplaced) append("Player buffered: ${host.feed.playerOrNull?.totalBufferedDuration?.let { "${it}ms" } ?: "NOT AVAILABLE"}\n")
                append("Source decoders released (callbacks): $releasedCount\n")
                append("Composed decoder: ${composedCodec ?: "NOT OBSERVED"}\n")
                append("First composed frame: ${if (composedFirstFrameSeen) "YES" else "NO"}\n")
                append("Playback: $playback")
                terminalReason?.let { append("\n$it") }
            }
        }
        fun restore(replacedHost: Boolean) {
            // A newer layout/test may already own these players after cancelling this job.
            if (restored || playbackWork.capture !== capture) return
            startupWake?.close()
            restored = true
            if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
            // The coordinator invokes rollback even if the final advancing
            // clock check failed before the decoder release actually began.
            if(pendingRemoval) {
                retainRollingFallback()
                return
            }
            if((!rollingReleaseStarted&&!replacedHost) || ownsFiniteFallback()){
                // Old finite media remains installed until the actual owner
                // transfer. Recover its decoder role if release had begun;
                // do not require a cold descriptor restore on this rollback.
                retainRollingFallback()
                return
            }
            val fallbackPosition=frozenFinitePosition ?: audioMaster.feed.player.currentPosition.coerceAtLeast(0L)
            if (protectedCompositionHost != null) {
                stopProtectedCompositionPresentation(keepSourceVideoDisabled=settings.decoderMode==DecoderMode.SINGLE,
                    restorePositionOverride=frozenFinitePosition)
            } else if (startup.sourceDecodersTouched) {
                if (replacedHost) host.feed.stopProtectedComposedPlayback(fallbackPosition,playing,enableVideo=false)
                selectedTiles.forEach { it.feed.clearProtectedCompositionVideoRole() }
            }
            composedArchiveOriginMs = null
            composedArchiveFillingBuffer = false
            if(!resumeLocalSingleFallback(selectedTiles,audioMaster)){
                selectedTiles.filter { it in tiles }.forEach {
                    it.feed.playerOrNull?.playWhenReady = settings.decoderMode == DecoderMode.MULTIPLE && playing
                }
                applyVideoBudget()
            }
            // Preparation never owns the visual preset. In particular a
            // failed media handoff must not undo a layout chosen meanwhile.
            layoutRequest++
        }
        fun restoreRollingAttempt(replacedHost:Boolean){
            if(rollingReleaseStarted||replacedHost){
                rollingRollbackGeneration=compositionDiagnosticOwner.recoverAfterRollback(diagnosticGeneration){
                    restore(replacedHost)
                }
            }else restore(replacedHost)
        }
        selectedTiles.forEach { android.util.Log.i("GrandVisorPlaybackOffer", it.feed.sourceStream.offerDiagnostic) }
        if(!retainRollingFallback()){
            selectedTiles.forEach { it.feed.playerOrNull?.playWhenReady = false }
        }else android.util.Log.i("GrandVisorSingleDecoder",
            "ROLLING_PREFLIGHT_FALLBACK retained=true movingSource=$movingSource activeVideoDecoders=$observedActiveVideoDecoders")
        archiveCompositionStarting = true
        diagnostics()
        playbackWork.launchCapture(scope,captureTicket, onRetirementFailure = {
            archiveCompositionStarting = false
            singleDecoderFailure = "Previous composition resources could not be retired safely. Restart Pitwall before retrying single decoder."
            message = singleDecoderFailure
            android.util.Log.e("GrandVisorSingleDecoder", "CAPTURE_RETIREMENT_UNVERIFIED replacementBlocked=true")
        }) {
            try {
                startup.start(
                    preflight = {
                        validateSelection()
                        if(deferredFiniteOwners.isNotEmpty()) {
                            val target=preflightClock().currentPosition.coerceAtLeast(0L)
                            deferredFiniteOwners.forEach{(tile,owner)->
                                validateSelection()
                                val candidate=newFeed(owner.sourceStream,target,startWithVideo=false,
                                    preferFastStart=contentId in knownArchiveContentIds)
                                configureStagedPlaybackOwner(candidate,{stagedFiniteOrdinary[tile]=it}) {
                                    it.player.playWhenReady=false
                                    it.setAudible(false)
                                    it.setProtectedCompositionVideoRole(false,1,1)
                                }
                            }
                            val ready=awaitPreparedTimelines(stagedFiniteOrdinary.values.toList(),8_000L,{
                                try{validateSelection();true}catch(_:kotlinx.coroutines.CancellationException){false}
                            },"Retained finite ordinary sources")
                            validateSelection()
                            if(!ready||!stagedFiniteOriginsReady())
                                throw IOException("Deferred finite source timelines differ; previous finite scene retained")
                        }
                        if(retainGrowingFinite){
                            check(ownsFiniteFallback() && audioMaster===previousProgramme &&
                                audioMaster.feed===previousProgrammeFeed)
                            warmedProgramme=true
                            val programme=stagedFiniteOrdinary[audioMaster]?:audioMaster.feed
                            if(programme===audioMaster.feed) {
                                // A selected descriptor must be staged under its exact
                                // authorized owner, never materialized in place on error.
                                check(!programme.isDescriptorOnly) { "Deferred programme staging was not admitted" }
                                programme.warmParkedArchiveProgramme(preflightClock().currentPosition.coerceAtLeast(0L))
                            }
                            // Wait on actual Media3 timeline availability, not a fabricated
                            // manifest origin or a new video decoder. Previous scene plays.
                            val originReady=kotlinx.coroutines.withTimeoutOrNull(8_000L){
                                while(programme.windowStartMs()==null){
                                    validateSelection()
                                    programme.problem?.let{throw IOException("HLS programme timeline unavailable: $it")}
                                    kotlinx.coroutines.delay(25L)
                                }
                                true
                            }==true
                            if(!originReady)throw IOException("HLS programme timeline not ready; previous finite scene retained")
                            validateSelection()
                            validateGrowingClock()
                        }
                        // Registration shares the protected composition monitor.
                        // Only the exact outgoing rolling producer may still
                        // refresh. Reserve a separate group without eviction.
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){
                            ProtectedHevcLiveComposition.selectProductionFeeds(group, labels, fullPictures = mixedRequested,
                                localNativeHeader = true, nativeContext = context, requireFreeSlot = overlap)
                        }
                        validateSelection()
                        val deadline = android.os.SystemClock.elapsedRealtime() + 30_000L
                        var prepared: ProtectedHevcLiveComposition.OutputWindow? = null
                        while (prepared == null) {
                            validateGrowingClock()
                            val captureClockMs = preflightClock().currentPosition.coerceAtLeast(0L)
                            val captureStarted = android.os.SystemClock.elapsedRealtime()
                            val clockWasPlaying = preflightClock().isPlaying
                            val snapshot = capture.captureAtPosition(group, feeds, captureClockMs,
                                growingReference = growingReference(), allowGrowing = true)
                            validateSelection()
                            if (playbackWork.capture === capture)
                                recordQualityOffers(selectedTiles, capture.offeredSourceDimensions)
                            // A resumed archive/remote seek can update Media3 directly.
                            // Never keep following the old HLS segment sequence for 30s.
                            val observedClockMs = preflightClock().currentPosition.coerceAtLeast(0L)
                            if (ArchiveBufferPolicy.preflightClockInvalidated(captureClockMs, observedClockMs,
                                    android.os.SystemClock.elapsedRealtime() - captureStarted,
                                    playbackSpeed, clockWasPlaying)) {
                                android.util.Log.i("GrandVisorSingleDecoder",
                                    "F1_PREFLIGHT_SEEK_INVALIDATED phase=CAPTURE clockBeforeMs=" +
                                        captureClockMs + " clockAfterMs=" + observedClockMs)
                                throw IOException("Archive preflight invalidated by playback seek")
                            }
                            lastSnapshot = snapshot
                            measuredStartupLead.observe(snapshot.outputTiming?.endUs,
                                (android.os.SystemClock.elapsedRealtime()-captureStarted).coerceAtLeast(1L),
                                playbackSpeed,snapshot.failure==null&&snapshot.capturedFeeds==feeds.size)
                            diagnostics()
                            snapshot.failure?.takeUnless { it.retryable }?.let { throw app.grandvisor.tiled.PermanentCaptureException(it.reason) }
                            val clockUs = Math.multiplyExact(preflightClock().currentPosition.coerceAtLeast(0L), 1000L)
                            val durationUs = preflightClock().duration.takeIf { it > 0L }?.let { Math.multiplyExact(it, 1000L) }
                            if (ArchiveBufferPolicy.ready(snapshot.outputTiming, clockUs, durationUs,
                                    minimumLeadUs = measuredStartupLead.minimumUs(playbackSpeed))) {
                                prepared = acquireLocalCompositionWindow {
                                    capture.outputWindow(group, shareNative = true)
                                }
                            }
                            if (prepared == null) {
                                if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                                    throw IOException("Archive preflight timed out: ${snapshot.detail ?: "prepared video has insufficient lead over the archive clock"}")
                                }
                                if (snapshot.capturedFeeds == 0) kotlinx.coroutines.delay(250L)
                            }
                        }
                        prepared.also { window ->
                            try {
                            val licenses = selectedTiles.map { it.feed.sourceStream.licenseUrl }
                            if (!capture.clearOutput && !protectedFeedsShareLicense(licenses)) {
                                window.zero()
                                throw app.grandvisor.tiled.PermanentCaptureException("Protected feeds need the same authorised Widevine license endpoint.")
                            }
                            // Video tracks are disabled during preflight, so they may not yet
                            // have requested a license. The composed Media3 source below uses
                            // the host's existing F1 license callback and its preserved PSSH.
                            if (!capture.clearOutput) android.util.Log.i("GrandVisorSingleDecoder", "WIDEVINE_KEYS requestedBy=COMPOSED_PLAYER")
                            if (selectedTiles.size > 6) {
                                val expanded = app.grandvisor.tiled.ProtectedHevcSceneGeometry.fromWindow(
                                    window, labels.size, clearOutput = capture.clearOutput)
                                val proposed = expanded.decoderRequirements(capture.clearOutput, host.feed.usesSoftwareDrm)
                                val codec = host.feed.requireExtendedProtectedAtlasSupport(proposed)
                                expandedVerifiedGeometry = proposed
                                android.util.Log.i("GrandVisorSingleDecoder",
                                    "EXTENDED_HEVC_CAPABILITY_GATE=PASS feeds=${labels.size} coded=" +
                                        "${proposed.width}x${proposed.height} fps=${proposed.frameRate} codec=$codec")
                            }
                            val pssh = capture.widevinePssh()
                            try {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    app.grandvisor.tiled.ProtectedHevcComposedDashPackageBuilder.build(
                                        window, pssh, window.fragments.first().baseDecodeTimeTicks,
                                        System.currentTimeMillis(), clearOutput = capture.clearOutput,
                                        validationOnly = true,
                                    ).let { packaged ->
                                        try {
                                            android.util.Log.i("GrandVisorSingleDecoder", "F1_COMPOSITION_PREFLIGHT $evidence " +
                                                "protection=${capture.protection} picture=${packaged.width}x${packaged.height} " +
                                                "fragments=${window.fragments.size} manifests=${lastSnapshot?.actualManifests?.values?.distinct()}")
                                        } finally { packaged.zero() }
                                    }
                                }
                                preflightPassed = true
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                // A seek, feed switch or session exit must interrupt
                                // validation without misclassifying it as a media
                                // failure or scheduling an automatic retry.
                                window.zero()
                                throw cancelled
                            } catch (error: Exception) {
                                window.zero()
                                throw IOException("Composed source initialization failed: ${DiagnosticRedaction.redact(error.message.orEmpty()).take(180)}")
                            } finally { pssh?.fill(0) }
                            } catch (failure: Throwable) {
                                window.zero()
                                throw failure
                            }
                        }
                    },
                    releaseSources = {
                        validateSelection()
                        playbackWork.drainRollingRefresh(captureTicket)
                        validateSelection()
                        validateGrowingClock()
                        if(!stagedFiniteOriginsReady())
                            throw IOException("Deferred finite source timelines changed before decoder release")
                        // A rolling programme is an independent existing audio
                        // renderer. Keep it moving through video release only
                        // while the validated window still has spare lead.
                        if(keepRenderedRollingFallback||movingSource||retainedRolling||ownsFiniteFallback()){
                            val clock = preflightClock()
                            if (movingSource && (clock !== programmeOwner || !audioMaster.audible))
                                throw kotlinx.coroutines.CancellationException("Programme changed during rolling preparation")
                            val lead = measuredStartupLead.minimumUs(playbackSpeed)
                            if (!ownsFiniteFallback() && playing && !browsing && clock.isPlaying &&
                                audioMaster.audible && clock === audioMaster.feed.playerOrNull &&
                                host.feed !== audioMaster.feed && pressurePausedFeed == null) {
                                releaseBudgetMs = ArchiveBufferPolicy.movingProgrammeBudgetMs(
                                    lastSnapshot?.outputTiming,clock.currentPosition,clock.duration,lead,playbackSpeed)
                            }
                            if (releaseBudgetMs > 0L) {
                                movingProgramme = clock
                            } else {
                                val frozen = ArchiveBufferPolicy.freezeCoveredPosition(
                                    lastSnapshot?.outputTiming, clock.duration, lead,
                                    positionMs = { clock.currentPosition },
                                    freeze = {
                                        if (clock.playWhenReady) {
                                            if (successor != null) activeTrace()?.rollingPause("PROGRAMME_REPLACED")
                                            else activeTrace()?.rollingPause("FREEZE_BEFORE_RELEASE")
                                        }
                                        clock.playWhenReady=false
                                        if(retainedRolling)host.feed.playerOrNull?.playWhenReady=false
                                    }) ?: throw IOException("Prepared rolling window no longer covers the handoff clock")
                                if (ownsFiniteFallback()) frozenFinitePosition = frozen
                            }
                        }
                        compositionHandoffOwner = capture
                        val releaseOwners = if (pendingRemoval) tiles.toList() else selectedTiles
                        val decodersBefore = releaseOwners.sumOf { it.feed.activeVideoDecoderCount }
                        // The output is already owned by the single renderer
                        // receiving the next validated DASH source. Toggling its
                        // track here would force a decoder restart even for an
                        // adaptive codec. Keep every other video role disabled.
                        keepingVideoRole = (!pendingRemoval || successor != null) && stillOwnsRollingVideo()
                        // The global release gate disables *all* video roles.
                        // Keep the handoff gate, but never arm the all-off gate
                        // or yield between the retained checks and installation.
                        if (!keepingVideoRole) compositionReleaseGateOwner=capture
                        rollingReleaseStarted=true
                        val retiring = if (keepingVideoRole) selectedTiles.filter { it !== host } else releaseOwners
                        retiring.forEach { tile ->
                            tile.feed.setProtectedCompositionVideoRole(false,
                                (tile.w * context.resources.displayMetrics.density).toInt().coerceAtLeast(1),
                                (tile.h * context.resources.displayMetrics.density).toInt().coerceAtLeast(1))
                        }
                        val releaseResults = if (keepingVideoRole) emptyList<Boolean>() else coroutineScope {
                            val releases = retiring.map { tile -> async { tile.feed.awaitVideoDecoderRelease(3_000L) } }
                            val clock = movingProgramme
                            if (clock == null) releases.awaitAll()
                            else kotlinx.coroutines.withTimeoutOrNull(releaseBudgetMs) { releases.awaitAll() } ?: run {
                                // Timeout cancels only the wait. Keep the original
                                // decoder-release jobs and their original deadlines.
                                validateSelection()
                                if (audioMaster.feed.playerOrNull === clock) {
                                    if (clock.playWhenReady) activeTrace()?.rollingPause("RELEASE_TIMEOUT")
                                    clock.playWhenReady=false
                                }
                                movingProgramme=null
                                releases.awaitAll()
                            }
                        }
                        releasedCount = (decodersBefore - releaseOwners.sumOf { it.feed.activeVideoDecoderCount }).coerceAtLeast(0)
                        val remaining = observedActiveVideoDecoders
                        android.util.Log.i("GrandVisorSingleDecoder", "F1_COMPOSITION_HANDOFF $evidence releases=$releasedCount activeVideoDecoders=$remaining retainedVideoRole=$keepingVideoRole")
                        if (keepingVideoRole) {
                            if (!stillOwnsRollingVideo()) throw IOException("Rolling video role lost during handoff")
                        } else if (releaseResults.any { !it } || remaining != 0)
                            throw IOException("Source video decoder release was not confirmed")
                    },
                    replaceHost = { window ->
                        validateSelection()
                        if (keepingVideoRole && !stillOwnsRollingVideo())
                            throw IOException("Retained rolling video owner changed before installation")
                        if (releaseBudgetMs > 0L) {
                            val clock = audioMaster.feed.player
                            val at = clock.currentPosition
                            val timing = lastSnapshot?.outputTiming
                            if (at !in 0..Long.MAX_VALUE/1000L || timing == null ||
                                !ArchiveBufferPolicy.ready(timing,at*1000L,null,1L))
                                throw IOException("Rolling programme advanced outside the prepared video")
                        }
                        if (previousFiniteHost != null) {
                            check(ownsFiniteFallback() && rollingReleaseStarted && observedActiveVideoDecoders == 0)
                            val target = requireNotNull(frozenFinitePosition)
                            // The new group is already validated and owns its
                            // prepared DASH source. Do NOT call the general stop
                            // path: it would cancel this capture and retire it.
                            // Restore original players at the frozen programme
                            // clock with all video roles disabled.
                            validateGrowingClock()
                            if(!stagedFiniteOriginsReady())
                                throw IOException("Deferred finite source timelines changed during decoder release")
                            // Seek the staged ordinary owners while still silent. No
                            // selected descriptor is touched if this preparation fails.
                            stagedFiniteOrdinary.values.forEach{it.seekFromControls(target)}
                            validateSelection()
                            if(!stagedFiniteOriginsReady())
                                throw IOException("Deferred finite source timelines changed before owner transfer")
                            // The non-suspending boundary transfers every verified
                            // replacement before mutating the old finite media source.
                            // From this point rollback owns ordinary sources, not the old atlas.
                            stagedFiniteOrdinary.forEach{(tile,feed)->tile.feed=feed}
                            sourceIdentity=selectedTiles.map{it.id to it.feed}
                            finiteTransitionRetired = true
                            retirePlaybackOwners(deferredFiniteOwners.values,{it.release()}){error->
                                android.util.Log.w("PitwallPlayback","ROLLING_DESCRIPTOR_RELEASE_FAILED type=${error.javaClass.simpleName}")
                            }
                            selectedTiles.forEach { tile ->
                                if(tile in stagedFiniteOrdinary){
                                    tile.feed.playerOrNull?.playWhenReady=false
                                    tile.feed.setProtectedCompositionVideoRole(false,1,1)
                                }else if(retainGrowingFinite&&warmedProgramme&&tile===audioMaster){
                                    // Reuse the actual prepared programme timeline; never
                                    // discard it and re-open HLS after decoder release.
                                    tile.feed.seekFromControls(target)
                                    tile.feed.playerOrNull?.playWhenReady=false
                                    tile.feed.setProtectedCompositionVideoRole(false,1,1)
                                }else tile.feed.stopProtectedComposedPlayback(target, playWhenReady=false, enableVideo=false)
                                tile.feed.setAudible(tile === audioMaster && !mutedAll)
                            }
                            nativeArchiveTiles = emptyList()
                            clearSceneBinding = null
                            clearProjection = null
                            submittedClearScene = null
                            stableClearScene = null
                            selectionTransitions.publishInstalled(null)
                            protectedCompositionHost = null
                            protectedCompositionAudioMaster = null
                            protectedCompositionBounds = emptyMap()
                            protectedRollingScene = null
                        }
                        if (pendingRemoval) {
                            // A surviving host may keep its track. A departing
                            // host must already have released the only decoder.
                            validateSelection()
                            if (keepingVideoRole) check(stillOwnsRollingVideo())
                            else check(observedActiveVideoDecoders == 0)
                            if (successor != null) {
                                val at=preflightClock().currentPosition
                                successor.feed.player.playWhenReady=false
                                successor.feed.seekFromControls(at)
                                validateSelection()
                            }
                            val outgoing = tiles.filter { it.id in retiringIds }
                            protectedRollingScene = null
                            protectedCompositionHost = null
                            protectedCompositionBounds = emptyMap()
                            selectionTransitions.publishInstalled(null)
                            tiles.removeAll(outgoing.toSet())
                            selectionTrace?.takeIf { it.id == traceId }?.let { selectionFeedbackTrace = it }
                            pendingRemoval = false
                            removalVideo = null
                            removalAudio = null
                            removalSuccessor = null
                            sourceIdentity = selectedTiles.map { it.id to it.feed }
                            tileMenu = null
                            if (audioHint?.let(outgoing::contains) == true) audioHint = null
                            if (targetTile?.let(outgoing::contains) == true) targetTile = null
                            if (focusTileId?.let(retiringIds::contains) == true) focusTileId = null
                            if (bigTileId?.let(retiringIds::contains) == true) bigTileId = null
                            handPlaced = false
                            requestFeedSelectionLayout(removedFeeds = true)
                            retirePlaybackOwners(outgoing.map { it.feed }, { it.release() }) { error ->
                                android.util.Log.w("PitwallPlayback","ROLLING_HOST_RETIRE_FAILED type=${error.javaClass.simpleName}")
                            }
                            outgoing.forEach { it.layoutMotion?.cancel() }
                            if (successor != null) {
                                successor.audible=true
                                successor.feed.setAudible(!mutedAll)
                                protectedCompositionAudioMaster=successor
                            }
                        }
                        if (host.audible) setAudio(audioMaster)
                        composedArchiveOriginMs = requireNotNull(lastSnapshot?.outputTiming).startUs / 1000L
                        composedArchiveFillingBuffer = true
                        movingProgramme?.let { clock ->
                            check(clock === audioMaster.feed.playerOrNull)
                            val spare = ArchiveBufferPolicy.movingProgrammeBudgetMs(lastSnapshot?.outputTiming,
                                clock.currentPosition,clock.duration,measuredStartupLead.minimumUs(playbackSpeed),playbackSpeed)
                            if (spare == 0L || !playing || browsing || !clock.isPlaying || pressurePausedFeed != null)
                                movingProgramme=null
                        }
                        if (movingProgramme == null && audioMaster.feed.playerOrNull?.playWhenReady == true)
                            activeTrace()?.rollingPause("INSTALL_HOLD")
                        selectedTiles.forEach {
                            if (it !== audioMaster || movingProgramme == null) it.feed.playerOrNull?.playWhenReady = false
                        }
                        val scene = app.grandvisor.tiled.ProtectedHevcSceneGeometry.fromWindow(
                            window, labels.size, clearOutput = capture.clearOutput)
                        // The scene is validated here, but DO NOT publish it to
                        // Compose until the decoder host and its playback surface
                        // have been registered below. Otherwise the old per-tile
                        // PlayerView can display the entire raw 1920x2176 atlas.
                        android.util.Log.i("GrandVisorSingleDecoder",
                            "F1_PROTECTED_SCENE_PREPARED atlas=" + scene.atlasWidth + "x" +
                            scene.atlasHeight + " sources=" + labels.size +
                            " sourceCrops=" + scene.geometry.mixedSourceRects.size +
                            " fps=" + scene.frameRate + " layout=" + previousLayout)
                        // ArchiveCompositionStartup disposes the preflight
                        // window after replaceHost returns, even on success.
                        // Transfer a detached owner into the live DASH source;
                        // otherwise the startup cleanup would zero actively
                        // leased Media3 fragments after our zero-copy publisher.
                        movingInstallMs=android.os.SystemClock.elapsedRealtime()
                        val startPosition = ((frozenFinitePosition ?: audioMaster.feed.player.currentPosition) -
                            requireNotNull(composedArchiveOriginMs)).coerceAtLeast(0L)
                        validateSelection()
                        val planRInstalledAt=android.os.SystemClock.elapsedRealtime()
                        if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
                        host.feed.installPreparedProtectedPlayback(requireNotNull(preparedProtected),
                            startPositionMs=startPosition,playWhenReady=false,validatePrepared=::validateSelection)
                        preparedProtected=null
                        capture.latestOutputVersion(group)?.let { rollingPublication.published(it,lastSnapshot?.outputTiming) }
                        planRHostInstalledAtMs=planRInstalledAt;planRHostGeneration++
                        archiveCompositionStarting = false
                        showProtectedCompositionPresentation(host, selectedTiles,
                            audioMaster, sceneLayout = true)
                        check(protectedCompositionHost === host) {
                            "Composed playback host was not registered before scene activation"
                        }
                        // Atomically make the four-crop GLES scene visible only
                        // after the host is observable and the player is ready.
                        // This state is the final activation signal, including
                        // after orientation changes and repeated seek/restarts.
                        recordProtectedRenditions(labels, window.sourceGeometry)
                        val installed = publishInstalledRollingScene(host.feed, labels, scene, selectedTiles, rollingTileBinding)
                        capture.prioritizeProgramme()
                        activeTrace()?.let { trace ->
                            trace.bindWindowIdentities(selectedTiles.associate { it.id to it.feed.sourceStream.profileLabel })
                            observeSelectionOwner(host.feed, trace)
                            host.feed.traceRollingCodec(trace,installed)
                        }
                        singleDecoderFallbackTileId=null
                        if (finiteTransitionRetired) applyCaptionPreference()
                        android.util.Log.i("GrandVisorSingleDecoder",
                            "F1_SCENE_UI_ACTIVATED path=PROTECTED_ARCHIVE sources=${labels.size} atlas=${scene.atlasWidth}x${scene.atlasHeight} " +
                                "hostRegistered=true view=FULL_CANVAS windowMapping=SOURCE_RECTS")
                    },
                    restoreSources = ::restoreRollingAttempt,
                    dispose = { window ->
                        try{preparedProtected?.close();preparedProtected=null}finally{window.zero()}
                    },
                    validatePrepared = ::validateSelection,
                    beforeRelease={window->
                        var detached:ProtectedHevcLiveComposition.OutputWindow?=null
                        val pssh=capture.widevinePssh()
                        try{
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){detached=window.detached()}
                            validateSelection()
                            val owned=requireNotNull(detached);detached=null
                            preparedProtected=host.feed.prepareProtectedComposedPlayback(owned,pssh,capture.clearOutput)
                            validateSelection()
                        }finally{detached?.zero();pssh?.fill(0)}
                    },
                )
                if (movingProgramme == null && compositionHandoffOwner === capture) compositionHandoffOwner = null
                val startupReady = kotlinx.coroutines.CompletableDeferred<Unit>()
                if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
                val installedVideo = host.feed.player
                val installedAudio = audioMaster.feed.player
                val startupJob = coroutineContext[kotlinx.coroutines.Job]
                val alignment = app.grandvisor.tiled.RollingStartupAlignment()
                val wake = app.grandvisor.tiled.RollingStartupWake(installedVideo, installedAudio, admit = admit@{
                    if (startupJob?.isActive != true || restored || playbackWork.capture !== capture ||
                        (compositionHandoffOwner != null && compositionHandoffOwner !== capture) || qualityRestartPending ||
                        protectedCompositionHost !== host || protectedCompositionAudioMaster !== audioMaster ||
                        host.feed.playerOrNull !== installedVideo || audioMaster.feed.playerOrNull !== installedAudio ||
                        tiles.map { it.id to it.feed } != sourceIdentity ||
                        selectedTiles.map(::qualityFor) != selectedQualities ||
                        observedActiveVideoDecoders > 1 || host.feed.activeVideoDecoderHardware == "hardware NO"
                    ) return@admit false
                    // Never sample a placeholder clock while the finite audio
                    // owner is being restored. Both actual players are READY.
                    val timeline = installedAudio.currentTimeline
                    val index = installedAudio.currentMediaItemIndex
                    if (index !in 0 until timeline.windowCount ||
                        timeline.getWindow(index, Timeline.Window()).isPlaceholder) return@admit false
                    if (finiteTransitionRetired) frozenFinitePosition = null
                    val at = installedAudio.currentPosition
                    val covered = composedArchiveFillingBuffer && frozenFinitePosition == null &&
                        rollingPublication.coversProgramme(at, installedAudio.duration,
                            measuredStartupLead.minimumUs(playbackSpeed))
                    if (covered && movingProgramme === installedAudio && playing && !browsing &&
                        !castPlaybackHandedOff && pressurePausedFeed == null) {
                        composedArchiveOriginMs?.let { origin ->
                            host.feed.alignRollingStartup(at, origin, alignment)
                        }
                    }
                    covered
                }, start = {
                    composedArchiveFillingBuffer = false
                    startupReady.complete(Unit)
                    if (playing && !browsing && !castPlaybackHandedOff && pressurePausedFeed !== host.feed) {
                        installedVideo.playWhenReady = true
                        installedAudio.playWhenReady = true
                    }
                })
                startupWake = wake
                wake.attach()
                if (movingProgramme === installedAudio) {
                    // Spend only spare verified coverage. If startup takes
                    // longer, hold the same programme until the ready event.
                    val spare = ArchiveBufferPolicy.movingProgrammeBudgetMs(lastSnapshot?.outputTiming,
                        installedAudio.currentPosition,installedAudio.duration,
                        measuredStartupLead.minimumUs(playbackSpeed),playbackSpeed)
                    val remainingMs = alignment.waitMs(playbackSpeed, spare,
                        android.os.SystemClock.elapsedRealtime() - movingInstallMs)
                    if (remainingMs > 0L && !startupReady.isCompleted)
                        kotlinx.coroutines.withTimeoutOrNull(remainingMs) { startupReady.await() }
                    validateSelection()
                    // A READY state may already be visible while its batched
                    // onEvents is queued behind this timer on the main looper.
                    wake.checkReady()
                    validateSelection()
                    if (!startupReady.isCompleted && compositionHandoffOwner === capture &&
                        host.feed.playerOrNull === installedVideo && audioMaster.feed.playerOrNull === installedAudio &&
                        installedAudio.isPlaying && playing && !browsing && pressurePausedFeed == null) {
                        val at = installedAudio.currentPosition
                        val lag = composedArchiveOriginMs?.let { host.feed.rollingCorrectionLagMs(at,it) }
                        val recovery = alignment.correctionWaitMs(playbackSpeed,
                            ArchiveBufferPolicy.movingProgrammeBudgetMs(lastSnapshot?.outputTiming,at,
                                installedAudio.duration,measuredStartupLead.minimumUs(playbackSpeed),playbackSpeed),lag)
                        if (recovery > 0L) {
                            kotlinx.coroutines.withTimeoutOrNull(recovery) { startupReady.await() }
                            validateSelection()
                            wake.checkReady()
                            validateSelection()
                        }
                    }
                    if (composedArchiveFillingBuffer && compositionHandoffOwner === capture &&
                        host.feed.playerOrNull === installedVideo && audioMaster.feed.playerOrNull === installedAudio) {
                        if (installedAudio.playWhenReady) activeTrace()?.rollingPause("STARTUP_TIMEOUT")
                        installedAudio.playWhenReady = false
                    }
                    if (compositionHandoffOwner === capture) compositionHandoffOwner = null
                }
                playbackWork.allowRollingRefresh(captureTicket)
                var waitingSince: Long? = null
                var lastStage = ""
                var lastEvidenceAt = 0L
                while (true) {
                    host.feed.problem?.let { throw IOException("Composed decoder/DRM playback failed: $it") }
                    if (!browsing && !host.feed.hasRenderedFirstFrame) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (waitingSince == null) waitingSince = now
                        if (now - requireNotNull(waitingSince) >= 15_000L) throw IOException("Composed decoder did not render a first frame within 15 seconds")
                    } else waitingSince = null
                    composedFirstFrameSeen = host.feed.hasRenderedFirstFrame
                    audioMaster.feed.problem?.let { throw IOException("Selected programme playback failed: $it") }
                    wake.checkReady()
                    val programmePosition = frozenFinitePosition ?: audioMaster.feed.player.currentPosition.coerceAtLeast(0L)
                    host.feed.activeVideoDecoderName?.let { composedCodec = "$it (${host.feed.activeVideoDecoderHardware})" }
                    playback = when {
                        composedArchiveFillingBuffer || host.feed.buffering -> "BUFFERING"
                        composedFirstFrameSeen -> "ACTIVE"
                        else -> "WAITING FOR FIRST FRAME"
                    }
                    val activeDecoders = observedActiveVideoDecoders
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (playback != lastStage || DiagnosticLogs.recording && now - lastEvidenceAt >= 5_000L) {
                        android.util.Log.i("GrandVisorSingleDecoder", "F1_COMPOSITION_PLAYBACK $evidence " +
                            "stage=${playback.replace(' ', '_')} activeVideoDecoders=$activeDecoders " +
                            host.feed.compositionPlaybackEvidence())
                        lastStage = playback
                        lastEvidenceAt = now
                    }
                    if (activeDecoders > 1) throw IOException("Composed playback allocated $activeDecoders active video decoders")
                    if (composedFirstFrameSeen && host.feed.activeVideoDecoderHardware == "hardware NO") {
                        throw IOException("Composed playback selected a software video decoder")
                    }
                    if (playbackWork.refreshing(capture)) {
                        // Do not compete for bandwidth while the incumbent
                        // already has its normal playback runway.
                        if (protectedCompositionHost !== host || protectedCompositionAudioMaster !== audioMaster ||
                            selectedTiles.any { it !in tiles } || selectedTiles.map { it.id to it.feed } != sourceIdentity ||
                            selectedTiles.map(::qualityFor) != selectedQualities || castingActive || castBusy ||
                            castPlaybackHandedOff || externalDisplayRequested || externalDisplayActive)
                            throw kotlinx.coroutines.CancellationException("Rolling refresh no longer eligible")
                        if (rollingPublication.coversProgramme(programmePosition,audioMaster.feed.player.duration,
                                ArchiveBufferPolicy.protectedLeadUs(playbackSpeed))) {
                            kotlinx.coroutines.delay(150L)
                            continue
                        }
                        if (compositionLowMemory())
                            throw kotlinx.coroutines.CancellationException("Rolling refresh under memory pressure")
                    }
                    val captureStarted=android.os.SystemClock.elapsedRealtime()
                    val snapshot = capture.captureAtPosition(group, feeds, programmePosition,
                        growingReference = growingReference(), allowGrowing = true)
                    measuredStartupLead.observe(snapshot.outputTiming?.endUs,
                        (android.os.SystemClock.elapsedRealtime()-captureStarted).coerceAtLeast(1L),
                        playbackSpeed,snapshot.failure==null&&snapshot.capturedFeeds==feeds.size)
                    if (playbackWork.capture === capture)
                        recordQualityOffers(selectedTiles, capture.offeredSourceDimensions)
                    lastSnapshot = snapshot
                    snapshot.failure?.takeUnless { it.retryable }?.let { throw IOException(it.reason) }
                    val outputVersion = capture.latestOutputVersion(group)
                    val updatedWindow = if (rollingPublication.shouldPublish(outputVersion))
                        acquireLocalCompositionWindow {
                            capture.outputWindow(group, shareNative = true)
                        } else null
                    updatedWindow?.let { updated ->
                        var handedOff = false
                        try {
                        coroutineContext.ensureActive()
                        if (protectedCompositionHost !== host ||
                            playbackWork.capture !== capture && !playbackWork.refreshing(capture))
                            throw kotlinx.coroutines.CancellationException("Rolling publication superseded")
                        // A rolling adaptive rendition can change atlas geometry.
                        // Capture source rectangles before publishing zeroes the window;
                        // refresh only scene metadata, never add another decoder.
                        val nextLayout = app.grandvisor.tiled.ProtectedHevcSceneGeometry.fromWindow(
                            updated, labels.size, clearOutput = capture.clearOutput)
                        if (selectedTiles.size > 6) {
                            val proposed = nextLayout.decoderRequirements(capture.clearOutput, host.feed.usesSoftwareDrm)
                            if (proposed != expandedVerifiedGeometry) {
                                host.feed.requireExtendedProtectedAtlasSupport(proposed)
                                expandedVerifiedGeometry = proposed
                            }
                        }
                        val geometryChanged = protectedRollingScene?.layout?.let { sameRollingAtlasGeometry(it, nextLayout) } != true
                        if (geometryChanged && playbackWork.refreshing(capture))
                            throw kotlinx.coroutines.CancellationException("Retiring producer cannot replace the atlas")
                        val pssh = capture.widevinePssh()
                        handedOff = true
                        if (geometryChanged) {
                            host.feed.replaceRollingAtlas(updated, pssh, capture.clearOutput) {
                                validateSelection()
                                check(protectedCompositionHost === host)
                            }
                        } else if(!host.feed.publishProtectedComposedOutput(updated, pssh))
                            throw kotlinx.coroutines.CancellationException("Rolling source owner replaced")
                        coroutineContext.ensureActive()
                        if (protectedCompositionHost !== host ||
                            playbackWork.capture !== capture && !playbackWork.refreshing(capture))
                            throw kotlinx.coroutines.CancellationException("Rolling publication superseded")
                        rollingPublication.published(requireNotNull(outputVersion),snapshot.outputTiming)
                        if (playbackWork.capture === capture) recordProtectedRenditions(labels, updated.sourceGeometry)
                        if (geometryChanged) {
                            publishInstalledRollingScene(host.feed, labels, nextLayout, selectedTiles, rollingTileBinding)
                            android.util.Log.i("GrandVisorSingleDecoder", "F1_PROTECTED_SCENE_GEOMETRY_CHANGED atlas=" +
                                nextLayout.atlasWidth + "x" + nextLayout.atlasHeight + " replacement=VALIDATED_SOURCE")
                        }
                        } finally {
                            if (!handedOff) updated.zero()
                        }
                    }
                    diagnostics()
                    if (audioMaster.feed.player.playbackState == Player.STATE_ENDED) {
                        playback = "ENDED"
                        restore(true)
                        diagnostics()
                        break
                    }
                    if (snapshot.capturedFeeds == 0) kotlinx.coroutines.delay(250L)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (startup.sourceDecodersTouched) restore(startup.hostReplaced)
                playback = "CANCELLED"
                diagnostics()
                throw cancelled
            } catch (error: Exception) {
                if (rollingRollbackGeneration?.let(compositionDiagnosticOwner::isOwner)!=true&&
                    (!compositionDiagnosticOwner.isOwner(diagnosticGeneration) || playbackWork.capture !== capture)) {
                    android.util.Log.i("GrandVisorSingleDecoder", "F1_COMPOSITION_IGNORED_OBSOLETE_ERROR path=PROTECTED class=${error.javaClass.simpleName}")
                    return@launchCapture
                }
                // Do not log raw network exceptions or their signed URLs.
                terminalReason = DiagnosticRedaction.redact(error.message ?: error.javaClass.simpleName).take(400)
                recordPlaybackActionError(playback, terminalReason.orEmpty())
                retryableFailure = app.grandvisor.tiled.CaptureFailure.from(error).retryable
                if (startup.sourceDecodersTouched&&!restored)restoreRollingAttempt(startup.hostReplaced)
                decoderMode = settings.decoderMode
                singleDecoderFailure = terminalReason
                if(!retainRollingFallback()&&!resumeLocalSingleFallback(selectedTiles,audioMaster)){
                    selectedTiles.forEach { it.feed.playerOrNull?.playWhenReady = false }
                    applyVideoBudget()
                }
                playback = "FAILED"
                diagnostics()
                android.util.Log.w("GrandVisorSingleDecoder", "F1_COMPOSITION_FAILED $evidence activeVideoDecoders=$observedActiveVideoDecoders reason=${DiagnosticRedaction.redact(terminalReason.orEmpty())}")
                message = "Single decoder failed: $terminalReason. Use Retry or select Multiple decoders in Settings."
            } finally {
                if (compositionHandoffOwner === capture) compositionHandoffOwner = null
                if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
                startupWake?.close()
                // Detached candidates retire independently, even if a later
                // ordinary programme re-park fails. Never retire installed owners.
                val installed=tiles.map{it.feed}.toSet()
                retirePlaybackOwners(stagedFiniteOrdinary.values.filter{it !in installed},{it.release()}){error->
                    android.util.Log.w("PitwallPlayback","ROLLING_STAGED_RELEASE_FAILED type=${error.javaClass.simpleName}")
                }
                // A newer capture waits for this worker's retirement. Park only
                // the exact original programme we warmed if the finite owner
                // still holds the scene. Never stop a replacement's audio.
                if(warmedProgramme&&!finiteTransitionRetired&&ownsFiniteFallback()&&
                    audioMaster !in stagedFiniteOrdinary && audioMaster.feed===previousProgrammeFeed){
                    audioMaster.feed.setAudible(false)
                    audioMaster.feed.suspendForArchiveComposition()
                }
                if (playbackWork.capture === capture) {
                    archiveCompositionStarting = false
                    if (!startup.sourceDecodersTouched && settings.decoderMode == DecoderMode.MULTIPLE)
                        selectedTiles.filter { it in tiles }.forEach { it.feed.playerOrNull?.playWhenReady = playing }
                }
            }
            // Preparing a removal retired the prior producer, not its
            // independently owned DASH window. Replenish the original
            // selection on failure instead of letting that window run dry.
            if (pendingRemoval && currentRemoval() && playbackWork.capture === capture &&
                !qualityRestartPending && compositionHandoffOwner == null) {
                playbackWork.scheduleRetry(scope, 0L) {
                    if (currentRemoval() && playbackWork.capture === capture &&
                        !archiveCompositionStarting && !qualityRestartPending)
                        startRollingArchiveSingleDecoderComposition(contentId,0,null)
                }
                return@launchCapture
            }
            val retryGeneration=rollingRollbackGeneration?:diagnosticGeneration
            if (retryableFailure && compositionDiagnosticOwner.isOwner(retryGeneration) &&
                attempt < SINGLE_DECODER_AUTO_RETRIES && settings.decoderMode == DecoderMode.SINGLE) {
                val originalIds = selectedTiles.map { it.id to it.feed }
                android.util.Log.i("GrandVisorSingleDecoder", "ARCHIVE_VOD_RETRY requested=AUTO attempt=${attempt + 1} delayMs=${500L * (attempt + 1)} backend=PROTECTED")
                playbackWork.scheduleRetry(scope, 500L * (attempt + 1)) {
                    if (compositionDiagnosticOwner.isOwner(retryGeneration) &&
                        settings.decoderMode == DecoderMode.SINGLE && tiles.map { it.id to it.feed } == originalIds &&
                        selectedTiles.map(::qualityFor)==selectedQualities &&
                        (protectedCompositionHost == null||!rollingReleaseStarted&&(retainedRolling||ownsFiniteFallback()))) {
                        startArchiveSingleDecoderComposition(contentId, attempt + 1, actionTrace = activeTrace())
                    }
                }
            }
        }
    }

    /** Start the protected one-decoder path for a normal Android TV live multiview session. */
    /** A rolling live scene may remain visible only for its exact current
     * source labels and unchanged ordinary programme owner. Its existing
     * Media3 source has independent ownership of the published window. */
    private fun canRetainLiveHost(contentId:Long,labels:List<String>):Boolean {
        val host=protectedCompositionHost?:return false
        val audio=protectedCompositionAudioMaster?:return false
        return settings.decoderMode==DecoderMode.SINGLE&&protectedRollingSceneActive&&
            !singleDecoderSceneActive&&composedArchiveOriginMs==null&&
            protectedRollingScene?.sourceLabels==labels&&host in tiles&&audio in tiles&&
            host!==audio&&host.contentId==contentId&&audio.contentId==contentId&&audio.audible&&
            host.feed.hasRenderedFirstFrame&&host.feed.activeVideoDecoderCount==1&&
            audio.feed.player.isCurrentMediaItemLive&&audio.feed.player.duration>0L&&
            (audio.feed.player.duration-audio.feed.player.currentPosition) in 0L..LIVE_EDGE_MS&&
            observedActiveVideoDecoders==1&&!archiveCompositionStarting&&compositionHandoffOwner==null&&
            !castingActive&&!castBusy&&!castPlaybackHandedOff&&!externalDisplayActive&&!externalDisplayRequested&&
            !replayClipRunning&&!replayClipRequested
    }

    private fun startTvLiveCompositionIfEligible(contentId: Long) {
        if (decoderMode == DecoderMode.MULTIPLE || !isTv || layoutMode == LayoutMode.TILE_TEST || layoutMode == LayoutMode.SINGLE_DECODER_TEST) return
        // Do not retire the existing decoder for a non-live or invalid request.
        val isKnownLive = contentId in knownLiveContentIds || liveNow.any { it.contentId == contentId }
        if (!isKnownLive) return
        val sessionTiles = tiles.filter { it.contentId == contentId }
        if (sessionTiles.size !in 2..8) {
            if (sessionTiles.size > 8) {
                message = "Protected live composition supports up to eight compatible feeds behind the hardware HEVC gate. Clear archive can support 24 when it fits."
                sessionTiles.forEach { it.feed.playerOrNull?.playWhenReady = false }
                applyVideoBudget()
            }
            return
        }
        val labels = sessionTiles.map { tile ->
            tile.channel.channelId?.let { "channel-$it" } ?: "default-channel"
        }
        if (labels.distinct().size != labels.size || sessionTiles.map{it.feed.sourceStream.profileLabel}!=labels) return
        // An exact live owner can keep its last verified window until the
        // replacement is ready; incompatible routes retain explicit retirement.
        if (protectedCompositionHost != null && !canRetainLiveHost(contentId,labels))
            stopProtectedCompositionPresentation()
        logStitchingEngine(NativeStitchingSelection.Path.LIVE)
        startRealF1DashCapture(contentId, labels)
    }

    /**
     * F1 Tizen's live grid fetches each feed's init and aligned media segments independently,
     * then stitches them into one HEVC representation. This is the Android/Media3 equivalent
     * acquisition stage: direct DASH DataSource requests only, never an extra player or decoder.
     */
    private suspend fun acquireLocalCompositionWindow(
        read: () -> ProtectedHevcLiveComposition.OutputWindow?
    ): ProtectedHevcLiveComposition.OutputWindow? {
        var acquired: ProtectedHevcLiveComposition.OutputWindow? = null
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                acquired = read()
            }
            return acquired
        } catch (failure: Throwable) {
            acquired?.zero()
            throw failure
        }
    }

    private fun startRealF1DashCapture(contentId: Long, labels: List<String>) {
        cancelQualityRestart()
        val byLabel = tiles.filter { it.contentId == contentId }.associateBy {
            it.channel.channelId?.let { id -> "channel-$id" } ?: "default-channel"
        }
        val feeds = labels.mapNotNull { label ->
            byLabel[label]?.let { tile ->
                F1DashFeedCapture.Feed(label, tile.feed.sourceStream.url, qualityFor(tile).targetHeight.takeIf { it > 0 })
            }
        }
        if (feeds.size != labels.size || feeds.size !in 2..8) {
            message = "Could not start F1 tile capture: selected feed URLs are not all available."
            return
        }
        val selectedTiles = labels.map { byLabel.getValue(it) }
        val rollingTileBinding=try {
            InstalledClearTileBinding(labels,selectedTiles.map{it.id to it.feed.sourceStream.profileLabel})
        } catch(_:IllegalArgumentException) {
            message="Selected programme identity changed; retry the live selection."
            return
        }
        val retainLive=canRetainLiveHost(contentId,labels)
        val previousScene=protectedRollingScene.takeIf{retainLive}
        val retainedHost=protectedCompositionHost.takeIf{retainLive}
        val retainedAudio=protectedCompositionAudioMaster.takeIf{retainLive}
        val retainedFeed=retainedHost?.feed
        val retainedAudioFeed=retainedAudio?.feed
        if(protectedCompositionHost!=null&&!retainLive)
            stopProtectedCompositionPresentation(keepSourceVideoDisabled=true)
        invalidateCompositionDiagnostic()
        val capture = F1DashFeedCapture(
            userAgent = userAgent,
            ascendon = api.ascendon.orEmpty(),
            entitlement = api.entitlement.orEmpty(),
            autoPreferredHeight = autoCompositionHeight("LIVE_LOCAL", labels.mapNotNull { byLabel[it] }, 2160),
            autoBandwidthBps = compositionBandwidthBudget(labels.mapNotNull { byLabel[it] }.map(::qualityFor)),
        )
        val group = "live-content-$contentId-${java.util.UUID.randomUUID()}"
        val captureTicket=playbackWork.prepareCapture(capture) {
            ProtectedHevcLiveComposition.clearSelection(group, discardInitialization = true)
        }
        if(!playbackWork.ownsCapture(captureTicket))return
        val host = retainedHost?:selectedTiles.firstOrNull { !it.audible } ?: selectedTiles.first()
        val audioTile = retainedAudio?:selectedTiles.firstOrNull { it !== host && it.audible }
        if (audioTile != null && host.audible) setAudio(audioTile)
        var composedPlaybackStarted=false
        var liveReleaseStarted=false
        var liveInstallAttempted=false
        fun ownsRetainedLive()=retainLive&&!composedPlaybackStarted&&
            protectedCompositionHost===retainedHost&&protectedRollingScene===previousScene&&
            protectedCompositionAudioMaster===retainedAudio&&retainedHost?.feed===retainedFeed&&
            retainedAudio?.feed===retainedAudioFeed&&retainedAudio?.audible==true&&
            !castingActive&&!castBusy&&!castPlaybackHandedOff&&!externalDisplayActive&&!externalDisplayRequested&&
            !replayClipRunning&&!replayClipRequested
        val liveIdentity=selectedTiles.map{it.id to it.feed}
        val liveQualities=selectedTiles.map(::qualityFor)
        fun validateLiveSelection(){
            if(playbackWork.capture!==capture||tiles.filter{it.contentId==contentId}.map{it.id to it.feed}.toSet()!=liveIdentity.toSet()||
                selectedTiles.map(::qualityFor)!=liveQualities||castingActive||castPlaybackHandedOff)
                throw kotlinx.coroutines.CancellationException("Live composition superseded")
            if(retainLive&&!composedPlaybackStarted&&!ownsRetainedLive())
                throw kotlinx.coroutines.CancellationException("Retained live programme superseded")
        }
        val ordinaryFallback=selectedTiles.firstOrNull{it.audible&&it.feed.hasRenderedFirstFrame&&it.feed.activeVideoDecoderCount==1}
            ?.takeIf{observedActiveVideoDecoders==1&&protectedCompositionHost==null}
        if(ordinaryFallback!=null){singleDecoderFallbackTileId=ordinaryFallback.id;applyVideoBudget()}
        archiveCompositionStarting=true

        playbackWork.launchCapture(scope,captureTicket, onRetirementFailure = {
            archiveCompositionStarting = false
            singleDecoderFailure = "Previous composition resources could not be retired safely. Restart Pitwall before retrying single decoder."
            message = singleDecoderFailure
            android.util.Log.e("GrandVisorSingleDecoder", "CAPTURE_RETIREMENT_UNVERIFIED replacementBlocked=true")
        }) {
            var lastMessage: String? = null
            var expandedVerifiedGeometry: app.grandvisor.tiled.ProtectedHevcSceneGeometry.DecoderRequirements? = null
            val preflightDeadline=android.os.SystemClock.elapsedRealtime()+30_000L
            var firstFrameDeadline:Long?=null
            fun recoverLiveOwner(){
                if(playbackWork.capture!==capture)return
                if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
                if(compositionHandoffOwner===capture)compositionHandoffOwner=null
                if(ownsRetainedLive()&&!liveInstallAttempted){
                    // Release was either never attempted or targeted this exact
                    // old owner. Only that owner may regain the video role.
                    applyVideoBudget()
                    retainedHost?.feed?.player?.playWhenReady=playing&&!browsing
                    retainedAudio?.feed?.player?.playWhenReady=playing&&!browsing
                    return
                }
                if(liveInstallAttempted||composedPlaybackStarted){
                    if(protectedCompositionHost!=null)
                        stopProtectedCompositionPresentation(keepSourceVideoDisabled=true)
                    else host.feed.stopProtectedComposedPlayback(playWhenReady=false,enableVideo=false)
                }
                // Never admit another decoder while a different retired source
                // still reports an active codec. The ordinary fallback policy
                // selects only the sole actual owner, or the selected programme.
                if(!resumeLocalSingleFallback(selectedTiles,audioTile)){
                    selectedTiles.forEach{it.feed.playerOrNull?.playWhenReady=false}
                    applyVideoBudget()
                }
            }
            val publication = app.grandvisor.tiled.RollingPublicationVersion()
            try{
                validateLiveSelection()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){
                    ProtectedHevcLiveComposition.selectProductionFeeds(group, labels, localNativeHeader = true,
                        nativeContext = context)
                }
                while (true) {
                validateLiveSelection()
                if(!composedPlaybackStarted&&android.os.SystemClock.elapsedRealtime()>=preflightDeadline)
                    throw IOException("Live composition did not produce a validated window before the preflight deadline")
                if(composedPlaybackStarted){
                    host.feed.problem?.let{throw IOException("Live composed playback failed: $it")}
                    if(!browsing&&!host.feed.hasRenderedFirstFrame&&
                        firstFrameDeadline?.let{android.os.SystemClock.elapsedRealtime()>=it}==true)
                        throw IOException("Live composed decoder did not render a first frame")
                    if(host.feed.hasRenderedFirstFrame)firstFrameDeadline=null
                    if(observedActiveVideoDecoders>1)
                        throw IOException("Live composition allocated more than one video decoder")
                }
                val snapshot = capture.captureNext(group, feeds)
                validateLiveSelection()
                snapshot.failure?.takeUnless{it.retryable}?.let{throw IOException(it.reason)}
                if (playbackWork.capture === capture)
                    recordQualityOffers(selectedTiles, capture.offeredSourceDimensions)
                // A waiting-for-next-fragment poll is NOT a new composed output.
                // Compare the monotonic composed-publication count, never a
                // timestamp that can repeat after a legitimate CMAF discontinuity.
                // No media bytes are copied until the version advances.
                // A failed publication must be retried even if the next
                // poll captures no new source segment.
                val latestOutputVersion = ProtectedHevcLiveComposition.latestOutputVersion(group)
                val outputWindow = if (publication.shouldPublish(latestOutputVersion))
                    acquireLocalCompositionWindow {
                        ProtectedHevcLiveComposition.outputWindow(group, shareNative = true)
                    } else null
                if (outputWindow != null) {
                    var pssh: ByteArray? = null
                    var published = false
                    try {
                        pssh = capture.widevinePssh()
                        val expandedLayout = if (labels.size > 6)
                            app.grandvisor.tiled.ProtectedHevcSceneGeometry.fromWindow(
                                outputWindow, labels.size, clearOutput = false) else null
                        expandedLayout?.let { candidate ->
                            val proposed = candidate.decoderRequirements(clearOutput = false, softwareDrm = host.feed.usesSoftwareDrm)
                            if (proposed != expandedVerifiedGeometry) {
                                val codec = host.feed.requireExtendedProtectedAtlasSupport(proposed)
                                expandedVerifiedGeometry = proposed
                                android.util.Log.i("GrandVisorSingleDecoder",
                                    "EXTENDED_TV_HEVC_CAPABILITY_GATE=PASS feeds=${labels.size} coded=" +
                                        "${proposed.width}x${proposed.height} fps=${proposed.frameRate} codec=$codec")
                            }
                        }
                        if (!composedPlaybackStarted) {
                            val layout=expandedLayout?:app.grandvisor.tiled.ProtectedHevcSceneGeometry.fromWindow(outputWindow,labels.size,clearOutput=false)
                            require(protectedFeedsShareLicense(selectedTiles.map{it.feed.sourceStream.licenseUrl})){
                                "Protected live feeds need the same authorized Widevine endpoint."
                            }
                            // Publish the validated media before retiring the working
                            // decoder. The original window is now owned by preparation.
                            published=true
                            val prepared=host.feed.prepareProtectedComposedPlayback(outputWindow,pssh)
                            pssh=null
                            try{
                                validateLiveSelection()
                                compositionHandoffOwner=capture
                                compositionReleaseGateOwner=capture
                                liveReleaseStarted=true
                                if(ownsRetainedLive()){
                                    retainedHost?.feed?.player?.playWhenReady=false
                                    retainedAudio?.feed?.player?.playWhenReady=false
                                }
                                selectedTiles.forEach{tile->tile.feed.setProtectedCompositionVideoRole(false,
                                    tile.w.toInt().coerceAtLeast(1),tile.h.toInt().coerceAtLeast(1))}
                                val released=coroutineScope{selectedTiles.map{async{it.feed.awaitVideoDecoderRelease(2_500L)}}.awaitAll()}
                                validateLiveSelection()
                                if(released.any{!it}||observedActiveVideoDecoders!=0)
                                    throw IOException("Live source decoder retirement was not confirmed")
                                compositionReleaseGateOwner=null
                                val installedAt = android.os.SystemClock.elapsedRealtime()
                                liveInstallAttempted=true
                                host.feed.installPreparedProtectedPlayback(prepared,
                                    playWhenReady = playing, validatePrepared = ::validateLiveSelection)
                                firstFrameDeadline=installedAt+15_000L
                                planRHostInstalledAtMs = installedAt
                                planRHostGeneration++
                                audioTile?.feed?.player?.playWhenReady = playing
                                publication.published(requireNotNull(latestOutputVersion))
                                showProtectedCompositionPresentation(host, selectedTiles, audioTile, sceneLayout = true)
                                check(protectedCompositionHost===host)
                                recordProtectedRenditions(labels,outputWindow.sourceGeometry)
                                publishInstalledRollingScene(host.feed, labels, layout, selectedTiles, rollingTileBinding)
                                singleDecoderFallbackTileId=null
                                archiveCompositionStarting=false
                                composedPlaybackStarted=true
                                android.util.Log.i("GrandVisorSingleDecoder","F1_SCENE_UI_ACTIVATED path=PROTECTED_LIVE sources=${labels.size} atlas=${layout.atlasWidth}x${layout.atlasHeight} hostRegistered=true")
                            }finally{
                                prepared.close()
                                if(compositionHandoffOwner===capture)compositionHandoffOwner=null
                                if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
                            }
                        } else {
                            val layout = expandedLayout ?: app.grandvisor.tiled.ProtectedHevcSceneGeometry.fromWindow(
                                outputWindow, labels.size, clearOutput = false)
                            validateLiveSelection()
                            val geometryChanged = protectedRollingScene?.layout?.let { sameRollingAtlasGeometry(it, layout) } != true
                            published = true
                            if (geometryChanged) {
                                host.feed.replaceRollingAtlas(outputWindow, pssh, false) {
                                    validateLiveSelection()
                                    check(protectedCompositionHost === host)
                                }
                            } else if(!host.feed.publishProtectedComposedOutput(outputWindow, pssh))
                                throw kotlinx.coroutines.CancellationException("Live source owner replaced")
                            validateLiveSelection()
                            publication.published(requireNotNull(latestOutputVersion))
                            recordProtectedRenditions(labels, outputWindow.sourceGeometry)
                            if (geometryChanged) {
                                publishInstalledRollingScene(host.feed, labels, layout, selectedTiles, rollingTileBinding)
                                firstFrameDeadline = android.os.SystemClock.elapsedRealtime() + 15_000L
                                android.util.Log.i("GrandVisorSingleDecoder", "F1_LIVE_SCENE_GEOMETRY_CHANGED atlas=" +
                                    layout.atlasWidth + "x" + layout.atlasHeight + " replacement=VALIDATED_SOURCE")
                            }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        if (!published) outputWindow.zero()
                        pssh?.fill(0)
                        throw cancelled
                    } catch (error: Exception) {
                        if (!published) outputWindow.zero()
                        pssh?.fill(0)
                        if(playbackWork.capture!==capture)throw kotlinx.coroutines.CancellationException("Live publication superseded")
                        if(!composedPlaybackStarted || error is app.grandvisor.scene.RollingAtlasReplacementRequired)throw error
                        message = "Protected composed playback: ${DiagnosticRedaction.redact(error.message.orEmpty()).take(180)}"
                    }
                }
                val nextMessage = when {
                    snapshot.detail != null -> "F1 feed capture: ${snapshot.detail}"
                    composedPlaybackStarted ->
                        "Single-decoder protected F1 grid playing. ${snapshot.compositionStatus}"
                    snapshot.capturedFeeds > 0 ->
                        "Real F1 CMAF captured from ${snapshot.capturedFeeds} feeds. ${snapshot.compositionStatus}"
                    else -> "F1 feed capture: ${snapshot.compositionStatus}"
                }
                if (nextMessage != lastMessage) {
                    message = nextMessage
                    lastMessage = nextMessage
                }
                kotlinx.coroutines.delay(1_000)
            }}catch(cancelled:kotlinx.coroutines.CancellationException){
                if(liveReleaseStarted||liveInstallAttempted)recoverLiveOwner()
                throw cancelled
            }catch(error:Exception){
                if(playbackWork.capture===capture){
                    val reason=DiagnosticRedaction.redact(error.message?:error.javaClass.simpleName).take(220)
                    recoverLiveOwner()
                    singleDecoderFailure="Protected live playback failed: $reason"
                    message=singleDecoderFailure
                }
            }finally{
                if(compositionReleaseGateOwner===capture)compositionReleaseGateOwner=null
                if(compositionHandoffOwner===capture)compositionHandoffOwner=null
                if(playbackWork.capture===capture)archiveCompositionStarting=false
            }
        }
    }

    /**
     * Present the composed video as one full-canvas tile. Other selected tiles are hidden visually,
     * but their audio players keep running so the audible broadcast is preserved.
     */
    private fun showProtectedCompositionPresentation(
        host: Tile,
        selected: List<Tile>,
        audioMaster: Tile? = null,
        sceneLayout: Boolean = false,
    ) {
        if (protectedCompositionHost != null) return
        protectedCompositionHost = host
        protectedCompositionAudioMaster = audioMaster
        protectedCompositionBounds = if (sceneLayout) emptyMap() else selected.associateWith { tile ->
            ProtectedTileBounds(tile.x, tile.y, tile.w, tile.h, tile.z)
        }
        selected.forEach { it.protectedCompositionHidden = !sceneLayout && it !== host }
        if (sceneLayout) { layoutRequest++; return }
        host.x = 0f
        host.y = 0f
        host.w = canvasW.takeIf { it > 0f } ?: host.w
        host.h = canvasH.takeIf { it > 0f } ?: host.h
        topZ += 1f
        host.z = topZ
        layoutRequest++
    }

    private fun clearLocalHevcComposition() {
        val retire=ProtectedHevcLiveComposition.retireExcept(castResources.retainedCompositionGroups())
        playbackWork.retireDetached(retire)
    }

    /** Prepare fresh silent ordinary owners while the current atlas continues
     * presenting. Never materialize the installed descriptor in place: a
     * failed construction then could destroy the only valid source owner.
     * Only a suspendable selection transaction may wait for these timelines. */
    private suspend fun restoreCompositionForSelection(
        keepSourceVideoDisabled:Boolean, restoreOnly:Set<Tile>, ownsSelection:()->Boolean,
    ) {
        val restoreEpoch = selectionTransitions.pending?.epoch
            ?: throw kotlinx.coroutines.CancellationException("Restoration has no pending intent")
        fun claimRestore() {
            if (!ownsSelection() || !selectionTransitions.claimRestore(restoreEpoch,currentInstalledSceneBinding()))
                throw kotlinx.coroutines.CancellationException("Restoration superseded or already applied")
        }
        val descriptors = if(nativeArchiveTiles.isNotEmpty())
            tiles.filter { it in restoreOnly && deferredSourceScopes.containsKey(it.feed) }
            else emptyList()
        if(descriptors.isEmpty()) {
            claimRestore()
            stopProtectedCompositionPresentation(keepSourceVideoDisabled=keepSourceVideoDisabled,restoreOnly=restoreOnly)
            return
        }
        val host = checkNotNull(protectedCompositionHost)
        val hostFeed = host.feed
        val origin = hostFeed.windowStartMs()
        check(origin != null && origin > 0L) { "Deferred restore has no verified archive clock" }
        val before = tiles.map { it.id to it.feed }
        val scopes = descriptors.associateWith { it.feed }
        val qualities = descriptors.map { qualityFor(it) }
        val mode = settings.decoderMode
        val prepared = linkedMapOf<Tile,FeedPlayer>()
        fun current() = ownsSelection() && protectedCompositionHost === host && host.feed === hostFeed &&
            hostFeed.windowStartMs() == origin && before == tiles.map { it.id to it.feed } &&
            settings.decoderMode == mode && descriptors.map { qualityFor(it) } == qualities &&
            !castingActive && !castBusy && !castPlaybackHandedOff && !externalDisplayActive &&
            !externalDisplayRequested && !replayClipRunning && !replayClipRequested &&
            descriptors.all { scopes[it] === it.feed && ownsDeferredSource(it) }
        try {
            if(!current()) throw kotlinx.coroutines.CancellationException("Deferred restoration superseded")
            val position = hostFeed.player.currentPosition.coerceAtLeast(0L)
            descriptors.forEach { tile ->
                val candidate = newFeed(tile.feed.sourceStream,position,startWithVideo=false,
                    preferFastStart=tile.contentId in knownArchiveContentIds)
                configureStagedPlaybackOwner(candidate,{ prepared[tile]=it }) {
                    it.player.playWhenReady=false
                    it.setAudible(false)
                }
            }
            val ready = awaitPreparedTimelines(prepared.values.toList(),8_000L,::current,"Deferred restoration")
            if(!current()) throw kotlinx.coroutines.CancellationException("Deferred restoration superseded")
            if(!ready || prepared.values.any { it.player.isCurrentMediaItemLive || it.windowStartMs()!=origin })
                throw IOException("Deferred restoration timeline not ready; current presentation retained")
            val target = hostFeed.player.currentPosition.coerceAtLeast(0L)
            prepared.values.forEach { it.player.seekTo(target) }
            if (!current()) throw kotlinx.coroutines.CancellationException("Restoration superseded after seek")
            claimRestore()
            stopProtectedCompositionPresentation(keepSourceVideoDisabled=keepSourceVideoDisabled,
                restoreOnly=restoreOnly,restorePositionOverride=target,preparedDescriptors=prepared)
        } finally {
            val installed = tiles.map { it.feed }.toSet()
            retirePlaybackOwners(prepared.values.filter { it !in installed },{it.release()}) {
                android.util.Log.w("PitwallPlayback","DESCRIPTOR_RESTORE_RELEASE_FAILED type=${it.javaClass.simpleName}")
            }
        }
    }

    /** Stop protected capture and restore the original tile arrangement and feed player. */
    fun stopProtectedCompositionPresentation(restorePlayer: Boolean = true, keepSourceVideoDisabled: Boolean = false,
                                                restoreOnly:Set<Tile>?=null,
                                                restorePositionOverride:Long?=null,
                                                preparedDescriptors:Map<Tile,FeedPlayer> = emptyMap()) {
        val native = nativeArchiveTiles
        val resumePositionMs = restorePositionOverride ?: if (native.isNotEmpty()) protectedCompositionHost?.feed?.playerOrNull?.currentPosition
            else protectedCompositionAudioMaster?.feed?.playerOrNull?.currentPosition
        val restores = if (restorePlayer && native.isNotEmpty())
            (native + tiles.filter { it.feed.deferredClearOrdinarySource }).distinct()
                .filter { restoreOnly == null || it in restoreOnly }
        else emptyList()
        // Synchronous callers may reuse an already verified prepared source,
        // but must never construct a cold player and check its timeline in
        // the same stack frame. All cold restoration is a selection transaction.
        val descriptors = restores.filter { deferredSourceScopes.containsKey(it.feed) }
        check(descriptors.all(::ownsDeferredSource) && preparedDescriptors.keys.all { it in descriptors }) {
            "Deferred source authorization changed; refresh the feed offer before restoring"
        }
        if (descriptors.isNotEmpty()) {
            val origin = protectedCompositionHost?.feed?.windowStartMs()
            check(origin != null && origin > 0L && descriptors.all { tile ->
                val feed = preparedDescriptors[tile] ?: tile.feed
                val player = feed.playerOrNull
                player != null && player.playerError == null && !player.isCurrentMediaItemLive &&
                    feed.sourceStream === tile.feed.sourceStream && feed.windowStartMs() == origin
            }) { "Deferred source timeline is not verified; current presentation retained" }
        }
        archiveAudioSelectionJob?.cancel()
        archiveAudioSelectionJob = null
        pendingArchiveAudioIntent=null
        cancelQualityRestart()
        // Revoke the publisher BEFORE cancelling; a late catch/finally must never
        // expose a historical CANCELLED result after native playback resumes.
        invalidateCompositionDiagnostic()
        val wasStarting = archiveCompositionStarting
        compositionReleaseGateOwner=null
        archiveCompositionStarting = false
        compactTrialPreparationOwner = null
        playbackWork.cancelCapture()
        protectedRollingScene = null
        protectedActualRenditions = emptyMap()
        protectedReportedGeometry = null
        protectedReportedLabels = emptyList()
        if (restorePlayer) {
            if (native.isNotEmpty()) restores.forEach {
                val prepared = preparedDescriptors[it]
                if (prepared != null) {
                    val descriptor = it.feed
                    // Install the verified candidate before retiring the
                    // detached descriptor; cleanup failure must not erase it.
                    it.feed = prepared
                    retirePlaybackOwners(listOf(descriptor),{it.release()}) { error ->
                        android.util.Log.w("PitwallPlayback","DETACHED_DESCRIPTOR_RELEASE_FAILED type=${error.javaClass.simpleName}")
                    }
                }
                if (it in descriptors) it.feed.playerOrNull?.playWhenReady = playing
                else it.feed.stopProtectedComposedPlayback(resumePositionMs, playing, enableVideo = false)
                it.feed.setAudible(it.audible && !mutedAll && !castingActive)
            }
            else protectedCompositionHost?.takeIf{restoreOnly==null||it in restoreOnly}?.feed?.stopProtectedComposedPlayback(
                resumePositionMs,playing,enableVideo=!keepSourceVideoDisabled&&settings.decoderMode!=DecoderMode.SINGLE)
        }
        nativeArchiveTiles = emptyList()
        clearSceneBinding = null
        clearProjection = null
        submittedClearScene = null
        stableClearScene = null
        selectionTransitions.publishInstalled(null)
        protectedCompositionAudioMaster = null
        composedArchiveOriginMs = null
        composedArchiveFillingBuffer = false
        tiles.forEach { tile ->
            tile.protectedCompositionHidden = false
            tile.feed.clearProtectedCompositionVideoRole()
            protectedCompositionBounds[tile]?.let { bounds ->
                tile.x = bounds.x
                tile.y = bounds.y
                tile.w = bounds.w
                tile.h = bounds.h
                tile.z = bounds.z
            }
        }
        protectedCompositionBounds = emptyMap()
        protectedCompositionHost = null
        clearLocalHevcComposition()
        HevcFeedProfileCapture.clearTileTestSelection()
        if (keepSourceVideoDisabled) tiles.forEach { it.feed.setProtectedCompositionVideoRole(false, it.w.toInt().coerceAtLeast(1), it.h.toInt().coerceAtLeast(1)) }
        else applyVideoBudget()
        if (restorePlayer && wasStarting && native.isEmpty() && !keepSourceVideoDisabled && settings.decoderMode == DecoderMode.MULTIPLE) {
            tiles.forEach { it.feed.playerOrNull?.playWhenReady = playing }
        }
        layoutRequest++
    }

    /** Keep ordinary authorized video and the selected programme available
     * when composition fails or needs a genuine incompatible host handoff.
     * Only the actual outstanding decoder (if any) may keep the video role. */
    private fun renderedDirectSurvivor(candidates: List<Tile>): Tile? {
        if (protectedCompositionHost != null || observedActiveVideoDecoders != 1 ||
            compositionReleaseGateOwner != null || castingActive || castPlaybackHandedOff ||
            externalDisplayActive || externalDisplayRequested || replayClipRunning || replayClipRequested) return null
        return candidates.singleOrNull { tile ->
            !tile.protectedCompositionHidden && tile.feed.archiveSceneSession == null &&
                tile.feed.hasRenderedFirstFrame && tile.feed.activeVideoDecoderCount == 1
        }
    }

    private fun resumeLocalSingleFallback(selected:List<Tile>,preferred:Tile?=null):Boolean {
        if(settings.decoderMode!=DecoderMode.SINGLE||protectedCompositionHost!=null||
            castingActive||castBusy||castPlaybackHandedOff||externalDisplayActive||externalDisplayRequested||
            selected.isEmpty()||selected.map{it.id}.toSet()!=tiles.map{it.id}.toSet()||
            compositionReleaseGateOwner!=null)return false
        val id=PlanRNativeFallbackPolicy.choose(selected.map{
            PlanRNativeFallbackPolicy.Candidate(it.id,it.feed.activeVideoDecoderCount,it.audible)
        },preferred?.id)?:return false
        singleDecoderFallbackTileId=id
        applyVideoBudget()
        selected.forEach{
            it.feed.setAudible(it.audible&&!mutedAll)
            it.feed.playerOrNull?.playWhenReady=playing&&(it.id==id||it.audible)
        }
        return true
    }

    /** Single-decoder selections are still checked against actual renditions and decoder capacity. */
    // A channel removal can discard the exact player whose manifest proved AVC.
    // Keep the count restriction for that replay even when its URL rotates.
    // This hint cannot authorize a source or select a decoder.
    val feedSelectionLimit: Int get() {
        if (settings.decoderMode != DecoderMode.SINGLE) return MAX_FEEDS
        val replay = ordinaryAvcArchive?.contentId ?: return MAX_SINGLE_DECODER_FEEDS
        return if (tiles.isNotEmpty() && tiles.all { it.contentId == replay } &&
            localAvcArchiveEligible(replay)) MAX_AVC_FEEDS else MAX_SINGLE_DECODER_FEEDS
    }
    private fun feedLimitNote(limit: Int) = "Up to $limit feeds can be selected in this mode. Unpick one to make room."
    val roomForFeeds get() = (feedSelectionLimit - tiles.size).coerceAtLeast(0)

    private fun canRetainRollingHost(contentId:Long,streams:List<PlayInfo>,changedTile:Tile?=null,
                                     backendConfirmed:Boolean=false, prospectiveResize:Boolean=false):Boolean{
        val host=protectedCompositionHost?:return false
        val audio=protectedCompositionAudioMaster?:return false
        return settings.decoderMode==DecoderMode.SINGLE&&protectedRollingSceneActive&&composedArchiveOriginMs!=null&&
            host in tiles&&audio in tiles&&host!==audio&&host.contentId==contentId&&audio.contentId==contentId&&audio.audible&&
            host.feed.hasRenderedFirstFrame&&host.feed.activeVideoDecoderCount==1&&observedActiveVideoDecoders==1&&
            !archiveCompositionStarting&&compositionHandoffOwner==null&&!castingActive&&!castBusy&&!castPlaybackHandedOff&&
            !externalDisplayActive&&!externalDisplayRequested&&!replayClipRunning&&!replayClipRequested&&
            (changedTile==null||changedTile!==host&&changedTile!==audio&&!changedTile.audible)&&
            streams.size in 2..8&&streams.map{it.profileLabel}.distinct().size==streams.size&&
            (backendConfirmed || !ArchiveCompositionSourcePolicy.select(streams).mayContainClearArchive ||
                // Before the picker commits, only admit pure additions or
                // removals that retain both owners. Check actual tile IDs
                // again at finite discovery after committing the selection.
                prospectiveResize && protectedRollingScene?.let { scene ->
                    val requested = streams.map { it.profileLabel }
                    val installed = scene.sourceLabels
                    streams.any { it === host.feed.sourceStream } &&
                        streams.any { it === audio.feed.sourceStream } &&
                        (requested.size > installed.size && requested.containsAll(installed) ||
                            requested.size < installed.size && installed.containsAll(requested))
                } == true)
    }

    private fun canRetainFiniteHost(contentId:Long,streams:List<PlayInfo>,changedTile:Tile?=null,
                                    allowSingleProjection:Boolean=false):Boolean{
        if(canRetainRollingHost(contentId,streams,changedTile,prospectiveResize=true))return true
        val host=protectedCompositionHost?:return false
        val atlas=clearSceneBinding?.atlas
        val retainsExactIncumbent=app.grandvisor.tiled.retainIncumbentDuringSupersession(
            atlas!=null && isInstalledClearSceneOwner(host.feed,atlas) && host.feed.archiveSceneSession!=null,
            host.feed.hasRenderedFirstFrame,host.feed.activeVideoDecoderCount,observedActiveVideoDecoders,
            compositionHandoffOwner!=null,compositionReleaseGateOwner!=null)
        return settings.decoderMode==DecoderMode.SINGLE&&singleDecoderSceneActive&&
            host.contentId==contentId&&retainsExactIncumbent&&
            !castingActive&&!castBusy&&!castPlaybackHandedOff&&!externalDisplayActive&&!externalDisplayRequested&&
            !replayClipRunning&&!replayClipRequested&&
            (changedTile==null||changedTile!==host&&!changedTile.audible)&&
            streams.size in (if(allowSingleProjection || host.feed.archiveVideoGraph?.let { it.adaptiveVideoEligible || it.reservedAtlasSlots != null } == true) 1 else 2)..MAX_SINGLE_DECODER_FEEDS&&
            streams.map{it.profileLabel}.distinct().size==streams.size&&
            ArchiveCompositionSourcePolicy.select(streams).mayContainClearArchive
    }

    private fun deferOrdinaryClearSource(keepHost: Boolean, stream: PlayInfo): Boolean =
        keepHost && singleDecoderSceneActive && !protectedRollingSceneActive &&
            stream.licenseUrl == null && ManifestProtocol.fromUrl(stream.url) != ManifestProtocol.UNKNOWN &&
            singleDecoderScenePlayer?.archiveSceneSession != null

    private fun runningClearProgramme(contentId: Long): FeedPlayer? {
        val host = protectedCompositionHost ?: return null
        if (host.contentId != contentId || !singleDecoderSceneActive || protectedRollingSceneActive ||
            !playing || isLive || inPip || castingActive || castBusy || castPlaybackHandedOff ||
            externalDisplayActive || externalDisplayRequested || replayClipRunning || replayClipRequested ||
            controlledPlaybackExperiment || settings.decoderMode != DecoderMode.SINGLE) return null
        val owner = host.feed
        val programme = tiles.singleOrNull { it.audible }?.feed?.sourceStream?.profileLabel ?: return null
        return owner.takeIf { it.archiveVideoGraph != null && it.playerOrNull?.isPlaying == true &&
            it.hasRenderedFirstFrame && it.hasCameraProgramme(mutedAll) && it.installedArchiveProgrammeLabel == programme }
    }

    private fun rejectIncompatibleProgrammeSelection(contentId: Long, offers: List<PlayInfo>): Boolean {
        if (runningClearProgramme(contentId) == null || ArchiveCompositionSourcePolicy.select(offers, localReplay = true).mayContainClearArchive) return false
        recordPlaybackActionError("ARCHIVE_SELECTION_RESTART_REQUIRED","Selected camera uses a different playback format")
        message = "That camera uses a different playback format. The current programme is still playing."
        return true
    }

    private fun addFeeds(contentId: Long, requested: List<Channel>, fromStart: Boolean = false,
                         actionTrace:SelectionPresentationTrace? = null, added: (Tile) -> Unit = {}) {
        if (requested.isEmpty()) return
        if (roomForFeeds <= 0) {
            message = feedLimitNote(feedSelectionLimit)
            return
        }
        if (settings.decoderMode == DecoderMode.SINGLE && tiles.any { it.contentId != contentId }) {
            message = "Single decoder needs feeds from one archive. Choose Multiple decoders to combine sessions."
            return
        }
        val picks = requested.take(roomForFeeds)
        val dropped = requested.size - picks.size
        val selection=tiles.map{Triple(it.id,it.feed,it.channel)}
        val requestedMode=playbackDecoderPreference
        val transition=beginCameraSelection(currentInstalledSceneBinding(),BatchSelectionIntent(emptyList(),picks))
        if (!selectionTransitions.isPending(transition)) return
        val addJob=task("Starting feeds", playbackOffer = true) {
            fun currentAddition()=selectionTransitions.isPending(transition)&&
                selection==tiles.map{Triple(it.id,it.feed,it.channel)}&&requestedMode==playbackDecoderPreference
            if(!currentAddition())return@task
            val failures = mutableListOf<String>()
            // The catalog already tells us whether this is live or a replay. Start timing
            // immediately instead of waiting for every CONTENT/PLAY request and video prepare.
            // For entries without a catalog classification, the timing job waits for the real
            // Media3 timeline while feed creation proceeds in parallel.
            if (timingContentId != contentId || (timing == null && timingWork.timingJob?.isActive != true)) {
                loadTiming(contentId)
            }
            val offerStartedMs = android.os.SystemClock.elapsedRealtime()
            val standalone = isTclG09() && tiles.isEmpty() && picks.size == 1
            val streams = picks.mapNotNull { channel ->
                try {
                    channel to streamFor(contentId, channel, failures, standalone, actionTrace)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    failures += feedOfferFailure(channel, e)
                    null
                }
            }
            if (DiagnosticLogs.recording) android.util.Log.i(
                "PitwallPlayback",
                "event=offers content=$contentId count=${streams.size} elapsedMs=${android.os.SystemClock.elapsedRealtime() - offerStartedMs}",
            )
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if(!currentAddition())return@task
            if (streams.isEmpty()) {
                if (!hasVideoPlan) {
                    planPromptOpen = true
                    message = null
                    if (actionTrace != null) finishSelectionTrace("PLAY_OFFER_UNAVAILABLE", actionTrace)
                } else {
                    val detail = failures.distinct().joinToString("\n")
                    val summary = if (tiles.isEmpty()) "No feed would start." else
                        "The requested feed could not be added. Current feeds are still selected."
                    rejectFeedOffer(actionTrace, summary, detail)
                }
                return@task
            }
            if (!fromStart && requestedMode == DecoderMode.SINGLE &&
                !awaitCameraPublication(::currentAddition)) return@task
            if (!fromStart && rejectIncompatibleProgrammeSelection(contentId,tiles.map { it.feed.sourceStream } + streams.map { it.second }))
                return@task

            if (!fromStart && dropped == 0 && streams.size == picks.size && failures.isEmpty()) {
                val restored = projectFiniteArchiveSelection(contentId, emptyList(), streams.toMap(), pendingOffer = true)
                if (restored != null) {
                    selectionTransitions.accept(transition)
                    restored.forEach(added)
                    return@task
                }
            }

            // New feeds join at the moment already playing, rather than starting at zero and
            // waiting for the sync loop to jump them forward.
            val joinAt = if (castPlaybackHandedOff) {
                if(isLive||leaderTile()?.contentId!=contentId)null
                else castFramePositionMs.coerceAtLeast(0L)
            }else leaderTile()?.takeIf { it.contentId == contentId && !it.feed.player.isCurrentMediaItemLive }
                    ?.feed?.player?.currentPosition
            // A rejected offer leaves the working composition untouched. Change ownership only
            // after the service has supplied an actual replacement source and its join clock.
            val keepFiniteHost=canRetainFiniteHost(contentId,tiles.map{it.feed.sourceStream}+streams.map{it.second})&&
                !(isTclG09()&&sessions[contentId]!=null&&tiles.any{it.feed.sourceStream.playerType=="player_bm"})
            val first = tiles.isEmpty()
            val reserveInitialAtlas = first && streams.size == 1 && requestedMode == DecoderMode.SINGLE &&
                settings.nativeRustStitching && !settings.compactClearAtlasTrial && contentId in knownArchiveContentIds &&
                !castingActive && !castBusy && !castPlaybackHandedOff && !inPip &&
                !externalDisplayActive && !externalDisplayRequested &&
                streams.single().second.let { offer ->
                    offer.licenseUrl == null && (!isTclG09() || offer.playerType != "player_bm") &&
                        ArchiveCompositionSourcePolicy.select(listOf(offer)).mayContainClearArchive
                }
            val preparingSingle = requestedMode == DecoderMode.SINGLE && (!first || streams.size > 1 || reserveInitialAtlas)
            val resumeAt = pendingResume?.takeIf { it.contentId == contentId && !it.live }?.positionMs
            val startAt = resumeAt ?: joinAt
            val sharedSession = sessions[contentId]
            val tvSurvivors=if(isTclG09()&&sharedSession!=null)
                tiles.filter{it.contentId==contentId&&it.feed.sourceStream.playerType=="player_bm"}else emptyList()
            val staged=linkedMapOf<Channel,FeedPlayer>()
            val stagedSurvivors=linkedMapOf<Tile,FeedPlayer>()
            try {
            // Prepare new owners before revoking an already rendered decoder.
            if(preparingSingle&&!first){
                fun stage(stream:PlayInfo):FeedPlayer=newFeed(stream,startAt?:C.TIME_UNSET,
                    startWithVideo=false,preferFastStart=contentId in knownArchiveContentIds,
                    deferClearOrdinaryPrepare=deferOrdinaryClearSource(keepFiniteHost,stream))
                streams.forEach{(channel,stream)->
                    val feed=stage(stream)
                    staged[channel]=feed
                    trackDeferredSource(feed, contentId, channel)
                    feed.playerOrNull?.playWhenReady=false
                    feed.setAudible(false)
                    feed.setProtectedCompositionVideoRole(false,1,1)
                }
                tvSurvivors.forEach{tile->
                    val feed=stage(requireNotNull(sharedSession).channelStream(tile.channel,contentId))
                    stagedSurvivors[tile]=feed
                    trackDeferredSource(feed,contentId,tile.channel)
                    feed.playerOrNull?.playWhenReady=false
                    feed.setAudible(false)
                    feed.setProtectedCompositionVideoRole(false,1,1)
                }
                val candidates=staged.values+stagedSurvivors.values
                val previousHost=protectedCompositionHost
                val previousHostFeed=previousHost?.feed
                val programme=leaderTile()?.feed
                val qualities=candidates.map{settings.videoQualityForFeed(it.sourceStream.profileLabel)}
                val localRendered=(!keepFiniteHost&&previousHostFeed?.hasRenderedFirstFrame==true&&
                    observedActiveVideoDecoders==1&&!castingActive&&!castBusy&&!castPlaybackHandedOff&&
                    !externalDisplayActive&&!externalDisplayRequested&&!replayClipRunning&&!replayClipRequested)
                if(localRendered){
                    fun currentPrepared()=currentAddition()&&protectedCompositionHost===previousHost&&
                        previousHost?.feed===previousHostFeed&&leaderTile()?.feed===programme&&
                        candidates.map{settings.videoQualityForFeed(it.sourceStream.profileLabel)}==qualities&&
                        !castingActive&&!castBusy&&!castPlaybackHandedOff&&
                        !externalDisplayActive&&!externalDisplayRequested&&!replayClipRunning&&!replayClipRequested
                    val ready=awaitPreparedTimelines(candidates,8_000L,::currentPrepared,"Feed addition")
                    if(!currentPrepared())throw kotlinx.coroutines.CancellationException("Feed addition superseded")
                    candidates.forEach{candidate->
                        candidate.player.playerError?.let{throw IOException("Added programme could not be prepared",it)}
                    }
                    if(!ready)throw IOException("Added timelines are not ready; previous playback retained")
                    if(programme!=null&&!programme.player.isCurrentMediaItemLive){
                        val origin=programme.windowStartMs()
                        val position=programme.player.currentPosition.coerceAtLeast(0L)
                        candidates.forEach{candidate->
                            if(!candidate.player.isCurrentMediaItemLive&&origin!=null&&origin>0L&&
                                origin==candidate.windowStartMs())candidate.player.seekTo(position)
                        }
                    }
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if(!currentAddition())return@task
            }
            if ((singleDecoderSceneActive||protectedRollingSceneActive)&&!keepFiniteHost)
                restoreCompositionForSelection(keepSourceVideoDisabled = true,
                    restoreOnly=tiles.filter{it !in stagedSurvivors}.toSet(),ownsSelection=::currentAddition)
            if (settings.decoderMode == DecoderMode.SINGLE) decoderMode = requestedMode
            // A shared TV offer can supersede the standalone authorization.
            // Transfer only after each staged owner exists, and release before
            // granting the replacement a video role.
            tvSurvivors.forEach { tile ->
                val replacement=stagedSurvivors[tile]
                if(replacement==null)replaceTvFeed(tile,requireNotNull(sharedSession).channelStream(tile.channel,contentId))
                else{
                    tile.feed.release()
                    tile.feed=replacement
                }
            }
            // Keep the sole, already-rendered ordinary decoder through feed
            // creation and applyVideoBudget. Otherwise adding the second tile
            // briefly disables its video before the preflight can retain it.
            // A superseding TV offer has already replaced the original feed;
            // it must not revive that retired owner.
            val directPreview = if (preparingSingle && !keepFiniteHost &&
                compositionHandoffOwner == null && compositionReleaseGateOwner == null &&
                !castingActive && !castBusy && !castPlaybackHandedOff &&
                !externalDisplayActive && !externalDisplayRequested &&
                !replayClipRunning && !replayClipRequested &&
                protectedCompositionHost == null && observedActiveVideoDecoders == 1)
                renderedDirectSurvivor(tiles.filter { it.contentId == contentId })
                else null
            if (directPreview != null) {
                rememberDirectPreviewGeometry(directPreview)
                singleDecoderFallbackTileId = directPreview.id
            }
            if (preparingSingle) tiles.forEach {
                if (it !== directPreview && !(directPreview != null && it.audible) &&
                    (!keepFiniteHost || it !== protectedCompositionHost && it !== protectedCompositionAudioMaster))
                    it.feed.playerOrNull?.playWhenReady = false
            }
            // A press conference or a show has no cars to follow: its map starts off, without
            // touching the style saved for sessions.
            if (first && pendingResume?.contentId != contentId) mapMode = if (contentId in notSessions) MapMode.OFF else savedMapMode()
            // A feed added while one fills the screen brings the whole layout back.
            focusTileId = null
            streams.forEach { (channel, stream) ->
                val feed = staged[channel]?:newFeed(
                    stream,
                    startMs = startAt ?: C.TIME_UNSET,
                    preferFastStart = contentId in knownArchiveContentIds,
                    startWithVideo = !reserveInitialAtlas && !isTv &&
                        (decoderMode != DecoderMode.SINGLE || tiles.isEmpty() && streams.size == 1),
                    deferClearOrdinaryPrepare = reserveInitialAtlas,
                    concreteOwner = reserveInitialAtlas,
                )
                if (preparingSingle) feed.playerOrNull?.playWhenReady = false
                if (decoderMode == DecoderMode.SINGLE && (tiles.isNotEmpty() || streams.size > 1))
                    feed.setProtectedCompositionVideoRole(false, 1, 1)
                // From the start: the first moment F1 keeps, so nothing after it is seen first.
                if (fromStart && startAt == null) feed.startFromBeginning()
                val tile = Tile(nextTileId++, contentId, channel, feed)
                tiles.add(tile)
                raise(tile)
                added(tile)
            }
            // A fresh start uses the layout picked as default (Save layout makes it the custom one).
            if (first && pendingResume?.contentId != contentId) {
                layoutMode = defaultLayoutMode
                if (layoutMode == LayoutMode.TV) {
                    if (mapMode != MapMode.OFF) mapMode = MapMode.TRACK
                    overlayLayoutMode = OverlayLayoutMode.DOCKED
                    tvLayoutMapNeedsDefault = !mapPanel.placed && prefs.getString(PREF_MAP_PANEL, null).isNullOrBlank()
                }
                // A restored Google/Android backup may contain multiple named
                // presets. Apply only the matching feed-count + orientation,
                // otherwise keep the existing built-in/default layout.
                val desired = namedLayouts.firstOrNull {
                    it.id == defaultNamedLayoutId && it.feedCount == tiles.size &&
                        it.landscape == layoutIsLandscape()
                }
                if (desired != null) activateNamedLayout(desired)
            }
            // Keep the audio where it was; new feeds start muted. The default feed gets it first.
            setAudio(tiles.firstOrNull { it.audible } ?: tiles.firstOrNull { it.channel.isDefault } ?: tiles.first())
            pendingResume?.takeIf { it.contentId == contentId }?.let { saved ->
                pendingResume = null
                tiles.firstOrNull { it.channel.key() == saved.audioChannel }?.let(::setAudio)
                tiles.firstOrNull { it.channel.key() == saved.bigChannel }?.let { bigTileId = it.id }
            }
            // A feed more means a fresh fit of the layout in use; the map stays where it is.
            handPlaced = false
            layoutRequest++
            showChrome()
            if (dropped > 0) failures += "Left out $dropped feed(s): this mode allows up to $feedSelectionLimit selections"
            message = if (failures.isEmpty()) null else "Some feeds had problems:\n" + failures.joinToString("\n")
            leaderTile()?.let { leader ->
                // A prior timing job can finish while retaining the same content ID. Restart it
                // instead of leaving the TV's map sheet permanently at its initial Loading text.
                if (timingContentId != leader.contentId || (timing == null && timingWork.timingJob?.isActive != true)) {
                    loadTiming(leader.contentId)
                }
                if (!reserveInitialAtlas) applyVideoBudget()
            }
            // Logical selection is accepted independently of the installed picture.
            selectionTransitions.accept(transition)
            // Normal Android TV live multiview also uses the composed representation. This is
            // not limited to the two-feed diagnostic tile-test workflow.
            if (decoderMode == DecoderMode.SINGLE && (tiles.size >= 2 || reserveInitialAtlas))
                startArchiveSingleDecoderComposition(contentId, actionTrace = actionTrace,
                    reservedStartupPositionMs = if (reserveInitialAtlas) startAt ?: 0L else null,
                    preserveProgrammeOnSelection = !fromStart)
            else startTvLiveCompositionIfEligible(contentId)
            }finally{
                val installed=tiles.map{it.feed}.toSet()
                retirePlaybackOwners((staged.values+stagedSurvivors.values).filter{it !in installed},
                    {it.release()}){error->
                    android.util.Log.w("PitwallPlayback","ADDITION_STAGED_RELEASE_FAILED type=${error.javaClass.simpleName}")
                }
            }
        }
        addJob.invokeOnCompletion { selectionTransitions.cancel(transition) }
    }

    private fun newFeed(
        stream: PlayInfo,
        startMs: Long = C.TIME_UNSET,
        startWithVideo: Boolean = !isTv,
        preferFastStart: Boolean = false,
        deferClearOrdinaryPrepare: Boolean = false,
        concreteOwner: Boolean = false,
        installedProjection: Boolean = false,
    ):FeedPlayer {
        val feed = makeFeed(stream, startMs, startWithVideo, preferFastStart,
            deferClearOrdinaryPrepare = deferClearOrdinaryPrepare, concreteOwner = concreteOwner,
            installedProjection = installedProjection)
        return configureNewPlaybackOwner(feed, { it.release() }) { it.setBaseSpeed(playbackSpeed) }
    }

    private fun makeFeed(stream: PlayInfo, startMs: Long, startWithVideo: Boolean, preferFastStart: Boolean = false,
                         directPreloadOnly: Boolean = false, deferClearOrdinaryPrepare: Boolean = false,
                         concreteOwner: Boolean = false, installedProjection: Boolean = false):FeedPlayer {
        val localFixture = BuildConfig.DEBUG && offlineDirectFixtureSources[stream.profileLabel] === stream
        val descriptorTrial=settings.descriptorOnlyClearTrial
        // A restored clear tile is already decoded in the installed atlas.
        // Leave its standalone player deferred until a mode change needs it.
        val descriptorOnly=(descriptorTrial || installedProjection)&&!concreteOwner&&deferClearOrdinaryPrepare&&!startWithVideo&&
            stream.licenseUrl==null&&!directPreloadOnly&&!localFixture&&
            ManifestProtocol.fromUrl(stream.url)!=ManifestProtocol.UNKNOWN
        if(descriptorTrial){
            PlanA2ActivationEvidence.mark(if(descriptorOnly)
                PlanA2ActivationEvidence.Event.DESCRIPTOR_ELIGIBLE else PlanA2ActivationEvidence.Event.DESCRIPTOR_NOT_ELIGIBLE)
            if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA22","DESCRIPTOR_ADMISSION eligible=$descriptorOnly defer=$deferClearOrdinaryPrepare video=$startWithVideo licensed=${stream.licenseUrl!=null} directPreload=$directPreloadOnly fixture=$localFixture protocolKnown=${ManifestProtocol.fromUrl(stream.url)!=ManifestProtocol.UNKNOWN}")
        }
        val tap=if(settings.decoderMode==DecoderMode.SINGLE&&tiles.isEmpty()&&!castPlaybackHandedOff)
            app.grandvisor.tiled.DirectFiniteArchiveTap(context.applicationContext,
                finiteArchiveMetadataReuse.scope(userAgent,api.ascendon.orEmpty(),api.entitlement.orEmpty()))
            else null
        return FeedPlayer(
        context, stream,
        ascendon = api.ascendon.orEmpty(),
        entitlement = api.entitlement.orEmpty(),
        userAgent = userAgent,
        forceL3 = settings.softwareDrm,
        subtitles = false,
        commentary = settings.commentary,
        captionLanguage = settings.captionLanguage,
        startWithVideo = startWithVideo && !castPlaybackHandedOff,
        videoQuality = settings.videoQualityForFeed(stream.profileLabel),
        startMs = startMs,
        preferFastStart = preferFastStart,
        initialDecoderLowLatencyTrial = settings.decoderLowLatencyTrial,
        initialArchiveSoftBudgetMiB = settings.archiveSoftBudgetMiB,
        initialArchiveInFlightGuardTrial = settings.archiveInFlightGuardTrial,
        mediaSourceDecorator=if(localFixture) { _ -> androidx.media3.datasource.FileDataSource.Factory() } else tap?.let{it::decorate},
        manifestObserver=tap?.let{it::manifest},
        retireMediaObserver=tap?.let{it::close},
        directPreloadOnly=directPreloadOnly,
        onTerminalRelease = { owner -> deferredSourceScopes.remove(owner); playbackOwners.remove(owner) },
        deferClearOrdinaryPrepare = deferClearOrdinaryPrepare,
        descriptorOnly = descriptorOnly,
        deferAvcLoad = !startWithVideo && !deferClearOrdinaryPrepare && !directPreloadOnly &&
            !localFixture && !concreteOwner && matchesOrdinaryAvcArchive() && tiles.isNotEmpty() &&
            stream.profileGroup == tiles.first().feed.sourceStream.profileGroup &&
            stream.licenseUrl == null && ManifestProtocol.fromUrl(stream.url) == ManifestProtocol.HLS,
    ).also {
        playbackOwners.add(it)
        configureNewPlaybackOwner(it, { owner->owner.release() }) { owner ->
            if (castPlaybackHandedOff) owner.suspendForRemotePlayback(true)
        }
    }
    }

    /**
     * A second PLAY request can end the first session, so every feed of a content comes from one
     * multiview session, as in F1's web player and eXViewer. Falls back to one session per feed
     * if F1 refuses the multiview session.
     */
    private suspend fun streamFor(contentId: Long, channel: Channel, failures: MutableList<String>, standalone: Boolean = false,
                                  actionTrace:SelectionPresentationTrace? = null): PlayInfo {
        val trace = actionTrace?.takeIf { it.contentId == contentId }
        if (trace == null) return resolveOffer(contentId,channel,failures,standalone)
        val start = System.nanoTime()
        var waiting = trace.beginStage(PlanAActionTrace.Stage.OFFER_WAIT)
        try {
            return resolveOffer(contentId,channel,failures,standalone,trace,start) {
                if (waiting) trace.endStage(PlanAActionTrace.Stage.OFFER_WAIT,PlanAActionTrace.End.COMPLETE)
                waiting = false
            }.also {
                android.util.Log.i("PitwallPlanT","OFFER_READY id=${trace.id} label=${it.profileLabel} " +
                    "waitMs=${(System.nanoTime()-start)/1_000_000} tapToOfferMs=${(System.nanoTime()-trace.startNs)/1_000_000}")
            }
        } catch (e: Exception) {
            if (waiting) trace.endStage(PlanAActionTrace.Stage.OFFER_WAIT,
                if (e is kotlinx.coroutines.CancellationException) PlanAActionTrace.End.CANCELLED else PlanAActionTrace.End.FAILED)
            val status = (e as? F1TvHttpException)?.status
            android.util.Log.i("PitwallPlanT", "OFFER_ENDED id=${trace.id} content=$contentId " +
                "channel=${channel.channelId} type=${e.javaClass.simpleName} httpStatus=$status")
            throw e
        }
    }

    private suspend fun resolveOffer(contentId: Long, channel: Channel, failures: MutableList<String>, standalone: Boolean,
                                    trace: SelectionPresentationTrace? = null, queuedNs: Long = 0L,
                                    onAcquired: () -> Unit = {}): PlayInfo {
        val ticket = playOfferEpoch.ticket()
        val owner = api
        val token = owner.ascendon
        val entitlement = owner.entitlement
        val platform = owner.platform
        fun current() = playOfferEpoch.owns(ticket) && api === owner &&
            owner.ascendon == token && owner.entitlement == entitlement && owner.platform == platform &&
            auth == AuthState.SIGNED_IN
        fun requireCurrent() {
            if (!current()) throw kotlinx.coroutines.CancellationException("Play offer owner superseded")
        }
        return playOfferMutex.withLock {
            requireCurrent()
            onAcquired()
            suspend fun <T> fetch(phase: String, block: suspend () -> T): T {
                requireCurrent()
                val network = DefaultNetworkEpoch.snapshot()
                val result = try { block() } catch (error: Exception) {
                    requireCurrent()
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    if (PlayOfferEpoch.networkSuperseded(network, DefaultNetworkEpoch.snapshot()))
                        throw PlayOfferNetworkChanged()
                    if (DiagnosticLogs.recording) {
                        val http = error as? F1TvHttpException
                        android.util.Log.i("PitwallPlayback","event=offer_failure content=$contentId " +
                            "channel=${channel.channelId} phase=$phase type=${error.javaClass.simpleName} " +
                            "httpStatus=${http?.status} providerCode=${http?.providerCode}")
                    }
                    throw error
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                requireCurrent()
                if (PlayOfferEpoch.networkSuperseded(network, DefaultNetworkEpoch.snapshot()))
                    throw PlayOfferNetworkChanged()
                return result
            }
            suspend fun <T> traced(stage:PlanAActionTrace.Stage, block:suspend () -> T):T {
                val opened = trace?.beginStage(stage) == true
                return try {
                    block().also { if (opened) trace?.endStage(stage,PlanAActionTrace.End.COMPLETE) }
                } catch (error:Exception) {
                    if (opened) trace?.endStage(stage,if (error is kotlinx.coroutines.CancellationException)
                        PlanAActionTrace.End.CANCELLED else PlanAActionTrace.End.FAILED)
                    throw error
                }
            }
            fun stage(kind: String) {
                if (trace != null) android.util.Log.i("PitwallPlanT","OFFER_STAGE id=${trace.id} stage=$kind elapsedMs=${(System.nanoTime()-queuedNs)/1_000_000}")
            }
            stage("LOCK_ACQUIRED")
            val knownReplay = catalogTimingSource(
                knownLive = contentId in knownLiveContentIds,
                knownArchive = contentId in knownArchiveContentIds,
                completedLive = contentId in completedLiveTimingContentIds,
            ) == false
            suspend fun ordinaryOffer(phase: String, fallback: Boolean = false): PlayInfo {
                val channelId = channel.channelId
                return try {
                    fetch(phase) { owner.contentPlay(contentId, channelId, fallback) }
                } catch (error: F1TvHttpException) {
                    if (!knownReplay || channelId == null || !permitsArchiveDefaultOffer(error) ||
                        channelsByContent[contentId]?.singleOrNull { it.isDefault }?.channelId != channelId) throw error
                    stage("ARCHIVE_DEFAULT_REQUEST")
                    fetch("ARCHIVE_DEFAULT") { owner.archiveDefaultPlay(contentId, channelId) } ?: throw error
                }
            }
            // A known authorised single-feed plan does not need an attempted
            // multiview PLAY. Anonymous/no-video accounts are not such a plan.
            val knownSinglePlan=owner.tier.isNotEmpty()&&owner.tier !in NO_VIDEO_TIERS&&!owner.hasMultiview
            if(knownSinglePlan){
                stage("SINGLE_PLAN_REQUEST")
                return@withLock traced(PlanAActionTrace.Stage.OFFER_FETCH){
                    ordinaryOffer("SINGLE_PLAN")
                }
            }
            var ordinaryOfferAttempted = false
            // G09 renders the 1920x1088 tiled multiview input incorrectly at its cropped 720p size.
            // For one TV window ask F1 for its ordinary single-channel presentation.
            if (standalone) {
                try {
                    ordinaryOfferAttempted = true
                    stage("STANDALONE_REQUEST")
                    val stream = traced(PlanAActionTrace.Stage.OFFER_FETCH) { ordinaryOffer("STANDALONE") }
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    stage("STANDALONE_COMPLETE")
                    sessions.remove(contentId)
                    return@withLock stream
                } catch (e: PlayOfferNetworkChanged) {
                    throw e
                } catch (e: IOException) {
                    if (contentId in singleSessionOnly || e !is F1TvHttpException || e.providerCode != null ||
                        !permitsOrdinaryReplayOffer(e)) throw e
                    android.util.Log.w("PitwallVideo", "Single-channel offer absent. Trying the shared F1 offer.")
                }
            }
            fun canRequestOrdinaryArchive() = !ordinaryOfferAttempted && knownReplay
            suspend fun requestOrdinaryArchive(): PlayInfo {
                stage("ARCHIVE_SINGLE_REQUEST")
                val offer = traced(PlanAActionTrace.Stage.OFFER_FETCH) {
                    ordinaryOffer("ARCHIVE_SINGLE", fallback = true)
                }
                requireCurrent()
                stage("ARCHIVE_SINGLE_COMPLETE")
                return offer
            }
            if (contentId !in singleSessionOnly && contentId !in sessions) {
                val list = channelsByContent[contentId].orEmpty()
                val default = list.firstOrNull { it.isDefault } ?: list.firstOrNull()
                val network = DefaultNetworkEpoch.snapshot()
                if (network.known && canRequestOrdinaryArchive() && sharedArchiveMiss.matches(
                        contentId, default?.channelId, network.generation, platform,
                        android.os.SystemClock.elapsedRealtime(), token, entitlement)) {
                    stage("SHARED_MISS_REUSED")
                    try {
                        return@withLock requestOrdinaryArchive()
                    } catch (error: Exception) {
                        sharedArchiveMiss.clear()
                        throw error
                    }
                }
                try {
                    stage("SHARED_REQUEST")
                    val offer = traced(PlanAActionTrace.Stage.OFFER_FETCH) { fetch("SHARED") { owner.multiPlay(contentId, default?.channelId) } }
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    stage("SHARED_COMPLETE")
                    sessions[contentId] = offer
                } catch (ordinary: SharedPlayOrdinaryOffer) {
                    // Only a successful, explicitly ordinary offer can change
                    // this content's route. A known archive may use an ordinary
                    // offer for this request without changing its stored route.
                    requireCurrent()
                    singleSessionOnly += contentId
                    if(ordinary.channelId==channel.channelId)return@withLock ordinary.offer
                    failures += "F1 supplied an ordinary offer; using the authorized standalone channel."
                } catch (error: Exception) {
                    if (!canRequestOrdinaryArchive() || !permitsOrdinaryReplayOffer(error)) throw error
                    val authorized = requestOrdinaryArchive()
                    if (network.known && network == DefaultNetworkEpoch.snapshot()) {
                        sharedArchiveMiss.rememberAfterSuccess(error, contentId, default?.channelId,
                            network.generation, platform, android.os.SystemClock.elapsedRealtime(), token, entitlement)
                    }
                    return@withLock authorized
                }
            }
            val session = sessions[contentId] ?: run {
                stage("FALLBACK_REQUEST")
                val stream = traced(PlanAActionTrace.Stage.OFFER_FETCH) { ordinaryOffer("ORDINARY_SESSION", fallback = true) }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                stage("FALLBACK_COMPLETE")
                return@withLock stream
            }
            stage("LOCAL_LOOKUP")
            requireCurrent()
            if (channel.channelId != null && channel.channelId !in session.feeds && canRequestOrdinaryArchive())
                return@withLock requestOrdinaryArchive()
            traced(PlanAActionTrace.Stage.LOCAL_LOOKUP) { session.channelStream(channel, contentId) }
        }
    }

    private fun MultiPlay.channelStream(channel: Channel, contentId: Long): PlayInfo {
        val url = if (channel.channelId == null) feeds.values.firstOrNull() else feeds[channel.channelId]
        return stream(
            url ?: throw IOException(
                if (singleFeedPlan) "F1 didn't send this feed to your plan. Watching several at once needs F1 TV Premium."
                else "F1 returned no stream for this channel"
            ),
            channel.channelId,
            contentId
        )
    }

    private fun replaceTvFeed(tile: Tile, stream: PlayInfo) {
        val previous = tile.feed
        val clock = if (singleDecoderSceneActive || protectedRollingSceneActive)
            leaderTile()?.feed?.player ?: previous.player else previous.player
        val startMs = if (castPlaybackHandedOff) {
            if (isLive) C.TIME_UNSET else castFramePositionMs.coerceAtLeast(0L)
        } else if (clock.isCurrentMediaItemLive) C.TIME_UNSET else clock.currentPosition.coerceAtLeast(0L)
        val next = newFeed(stream, startMs, startWithVideo = false,
            preferFastStart = tile.contentId in knownArchiveContentIds)
        try {
            next.player.playWhenReady = false
            next.setAudible(false)
            previous.release()
            tile.feed = next
            next.player.playWhenReady = playing && !castPlaybackHandedOff
            next.setAudible(tile.audible && !mutedAll && !castingActive)
        } finally {
            if (tile.feed !== next) retirePlaybackOwners(listOf(next), { it.release() }) { error ->
                android.util.Log.w("PitwallPlayback","TV_REPLACEMENT_STAGED_RELEASE_FAILED type=${error.javaClass.simpleName}")
            }
        }
    }

    // Track map.

    /**
     * The map for the session on screen: live timing for a live stream, else the archive. Any
     * failure (no login yet, a dropped download, F1 not answering) tries again after a pause
     * rather than leaving the map empty for the rest of the session, until it loads or the
     * viewer moves on.
     */
    private fun loadTiming(contentId: Long) {
        replayClockKey = null
        replayClockBaseMs = null
        replayTransitionClock.reset()
        recordTimingDiagnostic("Starting timing load for content=$contentId", reset = true)
        pitDriver = null
        timing = null
        mapStatus = "Resolving F1 session…"
        // Retry one archive generation without discarding a still-covered map/tower.
        val replayPublication = ReplayStartupPublication()
        timingWork.load(
            scope, contentId,
            target = {
                TimingWorkCoordinator.Target(sessionRefs[contentId], api.ascendon, catalogTimingSource(
                    knownLive = contentId in knownLiveContentIds,
                    knownArchive = contentId in knownArchiveContentIds,
                    completedLive = contentId in completedLiveTimingContentIds,
                ))
            },
            probeLive = { owner -> isLiveStream(contentId, owner) },
            report = { status, detail -> mapStatus = status; recordTimingDiagnostic(detail) },
            diagnostic = { recordTimingDiagnostic(it) },
            live = { owner, ref, token -> followLive(contentId, ref, token, owner) },
            replay = { owner, ref, token, attempt -> followReplayTiming(owner, ref, token, attempt, replayPublication) },
        )
    }

    private suspend fun followReplayTiming(
        timingOwner: TimingWorkCoordinator.Session, ref: SessionRef, token: String, attempt: Int,
        publication: ReplayStartupPublication,
    ): Unit = kotlinx.coroutines.coroutineScope {
        val contentId = timingOwner.contentId
        val trace = timingDiagnosticStartedAtMs
        // When the picture was broadcast: identifies the session if the title can't.
        val savedPosition = pendingResume?.takeIf { it.contentId == contentId && !it.live }?.positionMs
        val initial = replayPlayhead(contentId, savedPosition)
        val playhead = java.util.concurrent.atomic.AtomicReference(initial)
        recordTimingDiagnostic(
            "Archive lookup: videoClock=${initial.videoUtcMs ?: "unavailable"} positionMs=${initial.positionMs} " +
                "catalogStart=${ref.sessionStartUtcMs ?: "unavailable"} attempt=$attempt"
        )
        var towerStableMs: Long? = null
        var mapStableMs: Long? = null
        var towerReadyMs: Long? = null
        var mapReadyMs: Long? = null
        var lastClockBase: Long? = null
        var lastClockSource: String? = null
        var budgetReported = false
        var oneSecondReported = false
        var videoClockObserved = false
        var lastBackingReportMs = Long.MIN_VALUE
        fun inspectPlayback(observed: ReplayPlayhead? = null, updatePublication: Boolean = true) {
            if (!timingWork.owns(timingOwner)) return
            val sample = observed ?: replayPlayhead(contentId, savedPosition)
            playhead.set(sample)
            val base = sample.videoUtcMs?.minus(sample.positionMs)
            val clockSource = when {
                base == null -> "archive-estimate"
                sample.cachedVideoClock -> "cached-video"
                else -> "video"
            }
            if (clockSource == "video") videoClockObserved = true
            if (clockSource != lastClockSource || base != lastClockBase) {
                lastClockSource = clockSource
                lastClockBase = base
                recordTimingDiagnostic("Replay clock source=$clockSource " +
                    "baseUtcMs=$base positionMs=${sample.positionMs} offsetMs=${sample.offsetMs}")
            }
            if (updatePublication) timing?.let { last ->
                traceTimingWork("PitwallReplayPublicationLookup"){publication.at(sample)}?.let { visible ->
                    if (visible !== last) traceTimingWork("PitwallReplayPublicationInstall"){showTiming(visible)}
                }
            }
            val session = timing
            val elapsed = android.os.SystemClock.elapsedRealtime() - trace
            val clock = session?.let { sample.utcAt(it.startUtcMs) }
            val rows = if (session == null || clock == null) 0 else session.laps.count { it.value.hasRankAt(clock) }
            val cars = if (session == null || clock == null || session.outline.size < 8) 0 else
                session.tracks.count { it.value.hasPositionAt(clock) }
            if (session != null && clock != null && leaderTile()?.contentId == contentId) {
                if ((rows > 0) != (towerStableMs != null)) {
                    towerStableMs = elapsed.takeIf { rows > 0 }
                    if (towerReadyMs == null) towerReadyMs = towerStableMs
                    recordTimingDiagnostic("Replay tower readiness utcMs=$clock rankedRows=$rows stableSinceMs=$towerStableMs")
                }
                if ((cars > 0) != (mapStableMs != null)) {
                    mapStableMs = elapsed.takeIf { cars > 0 }
                    if (mapReadyMs == null) mapReadyMs = mapStableMs
                    recordTimingDiagnostic("Replay map readiness utcMs=$clock positionedCars=$cars stableSinceMs=$mapStableMs")
                }
            }
            val budget = when {
                !oneSecondReported && elapsed >= 1_000 -> 1
                !budgetReported && elapsed >= 5_000 -> 5
                else -> null
            }
            if (budget != null) {
                if (budget == 1) oneSecondReported = true else budgetReported = true
                recordTimingDiagnostic("Replay ${budget}s checkpoint towerReadyMs=$towerReadyMs mapReadyMs=$mapReadyMs " +
                    "towerStableSinceMs=$towerStableMs mapStableSinceMs=$mapStableMs " +
                    "clockUtcMs=$clock positionMs=${sample.positionMs} rankedRows=$rows positionedCars=$cars " +
                    "trackFromUtcMs=${session?.firstTrackUtc} trackThroughUtcMs=${session?.lastTrackUtc}")
            }
        }
        var archiveComplete = false
        val clockJob = launch {
            do {
                inspectPlayback()
                kotlinx.coroutines.delay(if (oneSecondReported) 200 else 50)
            } while (!archiveComplete || towerReadyMs == null || mapReadyMs == null ||
                !budgetReported || !videoClockObserved)
        }
        try {
            val loaded = LiveTimingArchive(token, userAgent) { settings.nativeRustStitching }.load(
                ref = ref,
                watchedUtc = initial.videoUtcMs,
                replayPositionMs = initial.positionMs,
                positionScratchDir = context.cacheDir,
                replayCache = ReplayCoreCache(context.cacheDir, contentId) { detail ->
                    android.util.Log.i("GrandVisorTiming", "trace=$trace $detail")
                },
                timingOffsetMs = initial.offsetMs,
                playhead = playhead::get,
                previewGeneration = replayPreviewGeneration::get,
                traceId = trace,
                overtakesRequested = settings.overtakeOptions.enabled,
                onProgress = { status ->
                    if (timingWork.owns(timingOwner)) {
                        if (timing?.outline?.size?.let { it >= 8 } != true) mapStatus = status
                        recordTimingDiagnostic(status)
                    }
                },
                onPartial = { incoming ->
                    if (timingWork.owns(timingOwner)) {
                        val sample = replayPlayhead(contentId, savedPosition)
                        playhead.set(sample)
                        val partial = traceTimingWork("PitwallReplayPublicationMerge"){publication.offer(incoming,sample)}
                        val changed = timing !== partial
                        if (changed) traceTimingWork("PitwallReplayPublicationInstall"){showTiming(partial)}
                        inspectPlayback(observed = sample, updatePublication = false)
                        // Persist whichever panel covers the actual replay
                        // clock. A later topic can upgrade this same checkpoint.
                        if (changed && incoming.publicationStage != ReplayTimingStage.SAVED_WINDOW)
                            saveReplayPreview(contentId,sample.positionMs)
                        val observedAt=android.os.SystemClock.elapsedRealtime()
                        val backing=if(DiagnosticLogs.recording&&changed&&
                            (lastBackingReportMs==Long.MIN_VALUE||observedAt-lastBackingReportMs>=1_000L)){
                            lastBackingReportMs=observedAt
                            traceTimingWork("PitwallReplayBackingInventory"){publication.backingFields(partial)}
                        }else "primitiveScope=NOT_SAMPLED"
                        recordTimingDiagnostic(
                            "Partial data: source=${incoming.publicationStage} changed=$changed $backing drivers=${partial.drivers.size}, laps=${partial.laps.size}, " +
                                "cars=${partial.tracks.size}, outlinePoints=${partial.outline.size / 2} " +
                                "trackFromUtcMs=${partial.firstTrackUtc} trackThroughUtcMs=${partial.lastTrackUtc}"
                        )
                        mapStatus = when {
                            partial.outline.size >= 8 -> null
                            partial.tracks.isEmpty() -> "Loading track positions…"
                            else -> "Track data loaded; waiting for a usable circuit outline…"
                        }
                        incoming.publicationStage != ReplayTimingStage.SAVED_WINDOW ||
                            publication.acceptedSavedWindow(incoming)
                    } else false
                },
            )
            if (!timingWork.owns(timingOwner)) return@coroutineScope
            val visible = traceTimingWork("PitwallReplayPublicationMerge"){publication.offer(loaded,playhead.get())}
            traceTimingWork("PitwallReplayPublicationInstall"){showTiming(visible)}
            saveReplayPreview(contentId, castFramePositionMs)
            archiveComplete = true
            inspectPlayback()
            recordTimingDiagnostic(
                "Archive complete: ${if (DiagnosticLogs.recording) publication.backingFields(loaded) else "primitiveScope=NOT_COLLECTED"} drivers=${loaded.drivers.size}, laps=${loaded.laps.size}, " +
                    "cars=${loaded.tracks.size}, outlinePoints=${loaded.outline.size / 2} " +
                    "towerReadyMs=$towerReadyMs mapReadyMs=$mapReadyMs"
            )
            launch(kotlinx.coroutines.Dispatchers.IO) { rememberOutline(loaded) }
            mapStatus = if (loaded.outline.isEmpty()) "Couldn't trace the track; showing cars only" else null
            // The cached archive may finish before Media3 supplies the playhead.
            // Continue observing briefly so the first usable rows and dots still have a timestamp.
            if (towerReadyMs == null || mapReadyMs == null || !budgetReported || !videoClockObserved) {
                val observed = kotlinx.coroutines.withTimeoutOrNull(15_000) { clockJob.join(); true }
                if (observed == null) recordTimingDiagnostic(
                    "Replay readiness observation ended towerReadyMs=$towerReadyMs mapReadyMs=$mapReadyMs"
                )
            }
            return@coroutineScope
        } finally {
            clockJob.cancel()
        }
    }

    /** A replay's car speeds, fetched the first time an onboard wants them. */
    fun loadSpeeds(session: SessionTiming) {
        // Partial archive previews already contain the same resolved session path.
        // CarData is independent of map/circuit/radio completion; start it immediately.
        if (timing !== session || !TimingWorkCoordinator.canRequestArchiveSpeeds(session.live, session.radioBase)) return
        val token = api.ascendon ?: return
        timingWork.loadSpeeds(
            scope, session.radioBase,
            fetch = { LiveTimingArchive(token, userAgent) { settings.nativeRustStitching }.loadSpeeds(session.radioBase) },
            publish = { loaded ->
                timing?.takeIf { !it.live && it.radioBase == session.radioBase }?.speeds = loaded
            },
            reportFailure = { android.util.Log.w("GrandVisorLive", "car data: ${it.javaClass.simpleName}") },
        )
    }

    /**
     * Whether the stream on screen is live. Known once the player has read the stream's playlist,
     * well before it's ready to play; a slow start used to be taken for a replay after 15 s, and
     * a live session then looked for its map in the archive, where it isn't yet.
     */
    private suspend fun isLiveStream(contentId: Long, timingOwner: TimingWorkCoordinator.Session): Boolean? {
        // FeedPlayer creates its ExoPlayer immediately; the asynchronous part is receiving a usable
        // timeline. A placeholder window is not evidence of a replay and must never trigger an
        // archive lookup for a live session.
        repeat(LIVE_CHECK_TRIES) { attempt ->
            if (!timingWork.owns(timingOwner)) return null
            val player = leaderTile()
                ?.takeIf { it.contentId == contentId }
                ?.feed
                ?.player
            if (player != null) {
                val timeline = player.currentTimeline
                if (!timeline.isEmpty) {
                    val index = player.currentMediaItemIndex.takeIf { it in 0 until timeline.windowCount } ?: 0
                    val window = runCatching { timeline.getWindow(index, Timeline.Window()) }.getOrNull()
                    if (window != null) {
                        val source = liveTimingSourceFor(
                            knownLive = false,
                            hasTimeline = true,
                            placeholder = window.isPlaceholder,
                            playerReportsLive = player.isCurrentMediaItemLive,
                        )
                        if (source != null) {
                            android.util.Log.i(
                                "GrandVisorTiming",
                                "content=$contentId: window live=${player.isCurrentMediaItemLive}, placeholder=${window.isPlaceholder}, state=${player.playbackState}",
                            )
                            return source
                        }
                    }
                }
            }
            if (attempt == 20 && timingWork.owns(timingOwner)) {
                mapStatus = "Waiting for the TV stream's video timeline…"
                recordTimingDiagnostic("No usable player timeline after 5s; checking again")
            }
            kotlinx.coroutines.delay(250)
        }
        if (timingWork.owns(timingOwner))
            recordTimingDiagnostic("No usable video timeline after 10s; source remains undecided")
        return null
    }

    /** Follows a live session through F1's live timing until the viewer closes or moves on. */
    private suspend fun followLive(contentId: Long, ref: SessionRef, token: String, timingOwner: TimingWorkCoordinator.Session) {
        val key = ref.circuitKey
        val known = key?.let { readOutline(it) }
        val feed = LiveTimingFeed(context, token, userAgent, ref, known) { settings.nativeRustStitching }
        var kept = known != null
        try {
            feed.run(
                onTiming = { live ->
                    if (timingWork.owns(timingOwner)) {
                        rememberStartLine(live)
                        showTiming(live)
                        offerVote(contentId, live)
                        // A track traced live is kept, for the replay and the next session there.
                        if (!kept && key != null) feed.newOutline?.let { writeOutline(key, it); kept = true }
                    }
                },
                onStatus = { status ->
                    if (timingWork.owns(timingOwner)) {
                        mapStatus = status
                        recordTimingDiagnostic("LIVE: $status")
                    }
                },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (timingWork.owns(timingOwner)) {
                // WebSocket failures can contain signed endpoints. Keep only the exception type.
                recordTimingDiagnostic("LIVE TIMING ERROR: ${e.javaClass.simpleName}")
                if (e.message?.contains("live timing moved on to another session") == true) {
                    knownLiveContentIds -= contentId
                    completedLiveTimingContentIds += contentId
                    mapStatus = "Live session ended. Loading its timing archive…"
                    android.util.Log.i("GrandVisorTiming", "content=$contentId: live timing moved on; switching to archive")
                } else {
                    mapStatus = "Live map unavailable. Trying again…"
                    android.util.Log.w("GrandVisorTiming", "content=$contentId: live timing failed type=${e.javaClass.simpleName}")
                }
            }
        }
    }

    /** Puts a session's timing on screen; the first time, the map gets its place. */
    private fun showTiming(loaded: SessionTiming) {
        val first = timing == null
        val mapBecameReady = timing?.outline?.size?.let { it < 8 } == true && loaded.outline.size >= 8
        if (!loaded.live && timingWork.speedsFor == loaded.radioBase) loaded.speeds = timingWork.archiveSpeeds
        timing = loaded
        if ((first || mapBecameReady) && loaded.outline.size >= 4 && !mapGrabbed) keepMapOnScreen()
        if (towerOpen) loadSpeeds(loaded)
        if (!first) {
            if (mapBecameReady && canvasW > 0f) placeMapIfNeeded(canvasW, canvasH)
            return
        }
        // A tower reservation is a direct layout constraint, even if the user previously
        // arranged feeds by hand. A map-only reservation retains its existing hand-layout rule.
        val reserveTvLayout = (layoutMode == LayoutMode.TV || layoutMode.isF1Style || radioDocked && radioOpen) && !laptopActive
        val reserveTower = towerOpen && towerReserve && !laptopActive
        val reserveMap = mapMode.inWindow && mapReserve
        if (reserveTvLayout || reserveTower || reserveMap && !handPlaced) {
            handPlaced = false
            layoutRequest++
        } else if (canvasW > 0f) placeMapIfNeeded(canvasW, canvasH)
    }

    // Circuits traced from replays, kept per circuit so a live session there has its map at once.

    private fun outlineFile(circuitKey: Int) = java.io.File(context.filesDir, "outlines/$circuitKey.json")

    private fun readOutline(circuitKey: Int): SavedOutline? =
        runCatching { SavedOutline.fromJson(outlineFile(circuitKey).readText()) }.getOrNull()

    private fun writeOutline(circuitKey: Int, outline: SavedOutline) {
        runCatching {
            outlineFile(circuitKey).apply { parentFile?.mkdirs() }.writeText(outline.toJson())
        }
    }

    private fun rememberOutline(loaded: SessionTiming) {
        val key = loaded.circuitKey ?: return
        if (loaded.hasStartFinish && loaded.outline.size >= 8) writeOutline(key, SavedOutline(loaded.outline, true))
    }

    /**
     * The session time (UTC ms) of the leading tile's picture. Uses the stream's own clock when it
     * has one; otherwise guesses from the timing feed's start and lets the user line it up.
     */
    private var offlineHudProofClock by mutableStateOf<Long?>(null)
    private var offlinePlanJArchiveProof=false
    private var offlineDirectFixtureSources:Map<String,PlayInfo> = emptyMap()
    internal var offlineHudProofCaptionPlayer by mutableStateOf<Player?>(null)
        private set
    internal var offlineHudProofCaptionAppearance by mutableStateOf(CaptionAppearance())
        private set
    internal fun installOfflineHudProofCaptions(player:Player?,appearance:CaptionAppearance=CaptionAppearance()){
        check(BuildConfig.DEBUG&&offlineHudProofClock!=null&&tiles.isEmpty())
        offlineHudProofCaptionPlayer=player;offlineHudProofCaptionAppearance=appearance
    }
    /** Instrumentation-only, clear synthetic timing, no media player or network credentials.
     * Release builds and an occupied viewer cannot install this fixture. */
    internal fun installOfflineHudProof(session:SessionTiming,clock:Long,width:Float,height:Float,
        opacity:Float=0.65f,withTower:Boolean=true,mode:MapMode=MapMode.TRACK,
        towerAlpha:Float=0.9f,towerScale:Float=1f,mapFraction:Float=.60f,rotation:Float=0f,locked:Boolean=true){
        check(BuildConfig.DEBUG&&tiles.isEmpty())
        check(width>0&&height>0&&opacity in 0f..1f&&towerAlpha in 0f..1f&&mapFraction in .25f.. .75f&&towerScale>0f)
        offlineHudProofClock=clock
        if(timing!==session)advanceHudClockEpoch()
        timing=session
        layoutMode=LayoutMode.CUSTOM
        snapMode=false
        mapMode=mode
        mapLocked=locked;towerLocked=locked
        mapOpacity=opacity;towerOpen=withTower;towerOpacity=towerAlpha;towerFontScale=towerScale
        chromeVisible=false
        canvasW=width;canvasH=height
        mapPanel.x=0f;mapPanel.y=0f;mapPanel.w=width*mapFraction;mapPanel.h=height;mapPanel.rotation=rotation
        towerSpot.place(Area(width*mapFraction,0f,width*(1f-mapFraction),height))
    }
    /** Clear, offline instrumentation entry only. Real viewer tiles and
     * normal single-decoder presentation, with parked non-host feed owners.
     * No credentials, network playback or protected sample modifications. */
    internal fun installOfflinePlanJArchiveProof(session:app.grandvisor.tiled.HevcArchiveVodSession,timing:SessionTiming,
        width:Float,height:Float,directFixtureSources:Map<String,PlayInfo> = emptyMap()):FeedPlayer {
        check(BuildConfig.DEBUG&&tiles.isEmpty()&&!retainForCast())
        check(session.sourceLabels.size in 1..8&&session.audioUri==null&&session.audioUris.isEmpty())
        if (directFixtureSources.isNotEmpty()) {
            check(directFixtureSources.keys == session.sourceLabels.toSet())
            val cacheRoot = context.cacheDir.canonicalFile.toPath()
            directFixtureSources.forEach { (label, stream) ->
                val uri = android.net.Uri.parse(stream.url)
                val file = uri.path?.let { java.io.File(it) }?.canonicalFile
                check(stream.profileLabel == label && stream.licenseUrl == null && uri.scheme == "file" &&
                    file != null && file.isFile && file.toPath().startsWith(cacheRoot))
            }
        }
        offlineDirectFixtureSources = directFixtureSources.toMap()
        installOfflineHudProof(timing,0L,width,height,opacity=1f,towerAlpha=1f,withTower=false,mode=MapMode.OFF)
        offlinePlanJArchiveProof=true
        decoderMode=DecoderMode.SINGLE
        val n=session.sourceLabels.size
        val videoWidth=width*.55f
        val cols=kotlin.math.ceil(kotlin.math.sqrt(n.toDouble())).toInt()
        val rows=(n+cols-1)/cols
        for((i,label) in session.sourceLabels.withIndex()){
            val fixtureSource=offlineDirectFixtureSources[label]
            val feed=FeedPlayer(context,fixtureSource ?: PlayInfo("https://offline.invalid/hud.mpd",null,"DASH",profileLabel=label),
                "","","PitwallOfflineProof",false,false,"en",startWithVideo=false,
                offlineHudProof=fixtureSource == null, deferClearOrdinaryPrepare=fixtureSource != null,
                mediaSourceDecorator=if(fixtureSource!=null) { _ -> androidx.media3.datasource.FileDataSource.Factory() } else null)
            val tile=Tile(10_000+i,900_001L,Channel("Clear camera "+(i+1),i+1,i==0),feed)
            val row=i/cols;val count=minOf(cols,n-row*cols)
            tile.w=videoWidth/count;tile.h=height/rows
            tile.x=(i%cols)*tile.w;tile.y=row*tile.h;tile.z=i.toFloat()
            // Normal single-feed TileView requires a placed slot before binding video.
            tile.hasLayoutSlot=true
            tiles.add(tile)
            feed.suspendForArchiveComposition()
        }
        val host=tiles.first()
        if(n>1){
            showProtectedCompositionPresentation(host,tiles.toList(),sceneLayout=true)
            nativeArchiveTiles=tiles.toList()
        }
        // Real reserved layout bounds: FloatingPanel must not expand a narrow
        // timing tower across the map to satisfy the floating minimum height.
        val hudLeft=kotlin.math.ceil(videoWidth)+2f
        val towerTop=kotlin.math.floor(height*.43f)
        val mapArea=Area(hudLeft,0f,width-hudLeft,towerTop)
        val towerArea=Area(hudLeft,towerTop,width-hudLeft,height-towerTop)
        combinedOverlayPlan=CombinedOverlayPlan(tileSlots(),Area(0f,0f,videoWidth,height),
            Area(hudLeft,0f,width-hudLeft,height),towerArea,mapArea,false)
        mapPanel.x=mapArea.x;mapPanel.y=mapArea.y;mapPanel.w=mapArea.w;mapPanel.h=mapArea.h
        towerSpot.place(towerArea)
        host.feed.installOfflinePlanJArchive(session, allowLocalFixture = offlineDirectFixtureSources.isNotEmpty())
        if (n>1) bindInstalledClearScene(host.feed,tiles.toList())
        return host.feed
    }
    internal fun setOfflinePlanJArchiveScope(map:Boolean,tower:Boolean){
        check(BuildConfig.DEBUG&&offlinePlanJArchiveProof&&tiles.isNotEmpty())
        mapMode=if(map)MapMode.TRACK else MapMode.OFF
        towerOpen=tower
        chromeVisible=false
    }
    /** Extra real-playback scenario: free, unlocked, translucent panels on
     * top of each other AND the video. Never changes the decoder or feed slots. */
    internal fun setOfflinePlanJArchiveOverlap(enabled:Boolean){
        check(BuildConfig.DEBUG&&offlinePlanJArchiveProof&&tiles.isNotEmpty())
        val width=canvasW;val height=canvasH
        if(enabled){
            combinedOverlayPlan=null;layoutMode=LayoutMode.FEATURED
            mapPanel.place(Area(width*.12f,height*.12f,width*.55f,height*.55f))
            towerSpot.place(Area(width*.32f,height*.20f,width*.40f,height*.70f))
            mapLocked=false;towerLocked=false;mapOpacity=.72f;towerOpacity=.65f
            chromeVisible=true
        }else{
            val videoWidth=width*.55f;val hudLeft=kotlin.math.ceil(videoWidth)+2f
            val towerTop=kotlin.math.floor(height*.43f)
            val mapArea=Area(hudLeft,0f,width-hudLeft,towerTop)
            val towerArea=Area(hudLeft,towerTop,width-hudLeft,height-towerTop)
            combinedOverlayPlan=CombinedOverlayPlan(tileSlots(),Area(0f,0f,videoWidth,height),
                Area(hudLeft,0f,width-hudLeft,height),towerArea,mapArea,false)
            mapPanel.place(mapArea);towerSpot.place(towerArea)
            mapLocked=true;towerLocked=true;mapOpacity=1f;towerOpacity=1f
            chromeVisible=false;layoutMode=LayoutMode.CUSTOM
        }
    }
    internal fun releaseOfflinePlanJArchiveProof(){
        check(BuildConfig.DEBUG&&offlinePlanJArchiveProof)
        offlinePlanJArchiveProof=false;offlineHudProofClock=null;offlineDirectFixtureSources=emptyMap()
        combinedOverlayPlan=null
        // No normal F1 session is opened. Release the player before the
        // fixture deletes its backing media, then clear test-only scene state.
        nativeArchiveTiles=emptyList()
        clearProjection=null
        submittedClearScene=null
        stableClearScene = null
        clearSceneBinding=null
        selectionTransitions.publishInstalled(null)
        protectedCompositionHost=null
        protectedCompositionBounds=emptyMap()
        val failures=ArrayList<Exception>()
        retirePlaybackOwners(tiles.map{it.feed},{it.release()}){failures.add(it)}
        tiles.clear()
        timing=null
        if(failures.isNotEmpty())throw IllegalStateException("Offline proof owner retirement failed",failures.first()).also{failure->failures.drop(1).forEach(failure::addSuppressed)}
    }
    internal fun updateOfflineHudProofClock(clock:Long){
        check(BuildConfig.DEBUG&&offlineHudProofClock!=null&&tiles.isEmpty())
        offlineHudProofClock=clock
        advanceHudClockEpoch()
    }
    internal fun overtakePlaybackReady(): Boolean {
        if (!playing || inPip || benchmarkSeekPending || mapClockEstimated) return false
        if (castPlaybackHandedOff || bakedCastSession != null) return !castRemoteBuffering
        val feed = leaderTile()?.feed ?: return false
        return !feed.buffering && !composedArchiveFillingBuffer && feed.player.playbackState == Player.STATE_READY
    }

    internal val hudLocalClockPlayer get()=leaderTile()?.feed?.playerOrNull

    fun mapTimeMs(): Long? {
        if(BuildConfig.DEBUG)offlineHudProofClock?.let { return if(offlinePlanJArchiveProof)it+castFramePositionMs else it }
        val tile=leaderTile() ?: return null
        val position=if(castPlaybackHandedOff)remoteCastClock.positionMs() else tile.feed.player.currentPosition
        return mapTimeAt(position,tile)
    }

    internal fun mapTimeAt(position: Long): Long? = leaderTile()?.let { mapTimeAt(position,it) }

    private fun mapTimeAt(position:Long,tile:Tile):Long? {
        val feed = tile.feed
        val current = if (castPlaybackHandedOff) remoteWallClockBaseMs ?: castSourceWallClockBaseMs
            else feed.windowStartMs()
        val identity=replayClockIdentity(tile)
        val remembered = if (current == null && replayClockBaseMs != null &&
            !feed.isArchiveVodPlayback && identity == replayClockKey)
            replayClockBaseMs else null
        val transition = replayTransitionClock.resolve(identity, current)
        val start = current ?: transition ?: remembered
        mapClockEstimated = start == null
        return (start ?: timing?.startUtcMs ?: return null) + position + mapOffsetMs
    }

    /**
     * Where the chequered flags go on the scrubber, as positions in the leading feed: lights out
     * (or the session going green) and the chequered flag. The reverse of [mapTimeMs].
     */
    fun flagPositions(): List<Long> {
        val t = timing ?: return emptyList()
        val leader = leaderTile()?.feed ?: return emptyList()
        if (leader.player.isCurrentMediaItemLive) return emptyList()
        val zero = leader.windowStartMs() ?: t.startUtcMs
        return listOfNotNull(t.startedUtc, t.finishedUtc)
            .map { it - mapOffsetMs - zero }
            .filter { it in 0..durationMs }
    }

    /**
     * A start line seen in a race is kept for its circuit, so qualifying and practice there show
     * it too. Fractions of a lap from the finish line, so it carries between sessions.
     */
    private fun rememberStartLine(loaded: SessionTiming) {
        val key = loaded.circuitKey ?: return
        if (!loaded.hasStartFinish) return
        val found = loaded.startLine
        if (found != null) prefs.edit().putFloat(PREF_START_LINE + key, found).apply()
        else if (prefs.contains(PREF_START_LINE + key)) loaded.startLine = prefs.getFloat(PREF_START_LINE + key, 0f)
    }

    /**
     * Tapping a feed while there's a map marks it as the one the next car tapped replaces. It
     * glows for a few seconds; tapping it again lets it go.
     */
    fun targetForMap(tile: Tile) {
        // The pit circle's cars choose its driver rather than an onboard.
        if (!settings.mapDriverSelection || timing == null || mapMode == MapMode.OFF || mapMode == MapMode.PIT || isMainTile(tile)) return
        targetTile = if (targetTile === tile) null else tile
        targetCount++
    }

    /**
     * The big feed of main + strip (and the saved layout), or the only feed, which cars picked on
     * the map leave alone: double-tap a small one to bring it up instead. Grid has no main feed.
     */
    fun isMainTile(tile: Tile): Boolean {
        if (tiles.size == 1) return true
        if (layoutMode == LayoutMode.GRID || layoutMode == LayoutMode.TILE_TEST || layoutMode == LayoutMode.SINGLE_DECODER_TEST) return false
        val big = tiles.firstOrNull { it.id == bigTileId } ?: tiles.maxByOrNull { it.w }
        return tile === big
    }

    fun releaseTarget(tile: Tile) {
        if (targetTile === tile) targetTile = null
    }

    /**
     * Puts car [number]'s onboard on screen, always in place of a feed already there, so the
     * layout never moves. The feed tapped just before (glowing) goes first. Without one, the
     * least interesting unpinned onboard: a car in the pits or knocked out first, then one on an
     * out or cool-down lap, then a car on a flying lap; ties go to the tile picked longest ago.
     * Non-onboard feeds (F1 Live, data) and the tile with the audio are kept.
     */
    fun showOnboard(number: String) {
        val leader = leaderTile() ?: return
        val channel = channelsByContent[leader.contentId]?.firstOrNull { it.racingNumber?.toString() == number }
        if (channel == null) {
            message = "No onboard for car $number in this session"
            return
        }
        if (laptopActive) rememberBroadcast()
        // A car whose onboard is up already: tapping it again closes that feed, so the tower and
        // the maps work as on/off switches. Laptop mode's one feed up top comes back instead.
        tiles.firstOrNull { it.channel == channel }?.let {
            if (laptopActive) putOnTop(it) else if (tiles.size > 1) removeTileAction(it,false,"MAP_REMOVE") else raise(it)
            return
        }
        val now = mapTimeMs() ?: 0L
        // Laptop mode shows one feed: the onboard takes a feed waiting off screen (never the one
        // with the commentary) and comes up top; with only one feed, that one switches.
        if (laptopActive) {
            val spare = tiles.filter { it.id != bigTileId && !it.audible && !it.pinned }
                .minWithOrNull(compareBy<Tile>({ interest(it, now) }, { it.mapPickedAt }))
            if (spare == null && onboardOverCommentary(channel)) return
            val swap = spare ?: tiles.firstOrNull { it.id == bigTileId } ?: return
            swap.mapPickedAt = System.currentTimeMillis()
            switchFeed(swap, channel, "MAP_REPLACE")
            putOnTop(swap)
            return
        }
        val target = targetTile?.takeIf { it in tiles }
            ?: tiles
                .filter { !it.audible && !it.pinned && !isMainTile(it) }
                .minWithOrNull(compareBy<Tile>({ interest(it, now) }, { it.mapPickedAt }))
        targetTile = null
        // Nothing to swap out, but room for another: the onboard joins as a feed of its own.
        if (target == null && roomForFeeds > 0) {
            addFeeds(leader.contentId, listOf(channel), actionTrace = cameraInput(leader.contentId,
                tiles.filter { it.contentId == leader.contentId }.map { it.channel } + channel, "MAP_ADD"))
            return
        }
        if (target == null) {
            message = if (tiles.size == 1) "Add a feed with +, then tap a car to put its onboard there."
            else if (tiles.none { it.pinned }) "Tap a small feed, then a car, to swap it for the car's onboard."
            else "Every other feed is pinned. Unpin one from its menu (long-press it), or tap a feed and then the car."
            return
        }
        target.mapPickedAt = System.currentTimeMillis()
        switchFeed(target, channel, "MAP_REPLACE")
    }

    /** Lower is less worth keeping on screen. */
    private fun interest(tile: Tile, now: Long): Int {
        val number = tile.channel.racingNumber ?: return 3
        val state = timing?.states?.get(number.toString())?.at(now) ?: LapState.UNKNOWN
        return when {
            state == LapState.PIT || state == LapState.KNOCKED_OUT -> 0
            timing?.showsPushLaps == true && state == LapState.PUSH -> 2
            else -> 1
        }
    }

    // Tiles.

    fun channelsFor(tile: Tile): List<Channel> = channelsByContent[tile.contentId].orEmpty()

    fun openTileMenu(tile: Tile) {
        tileMenu = tile
    }

    fun closeTileMenu() {
        tileMenu = null
    }

    /** A feed chosen from a tile's own menu. In laptop mode the commentary up top keeps playing under an onboard. */
    fun chooseFeed(tile: Tile, channel: Channel) {
        if (laptopActive && tile.id == bigTileId && onboardOverCommentary(channel)) {
            tileMenu = null
            rememberBroadcast()
            return
        }
        switchFeed(tile, channel)
    }

    /**
     * In laptop mode, with the commentary on the broadcast up top and nothing waiting below: the
     * onboard joins as a feed of its own and comes up top, so the broadcast and its commentary
     * carry on out of sight. False if that doesn't apply, for the caller to switch a feed instead.
     */
    private fun onboardOverCommentary(channel: Channel): Boolean {
        val top = tiles.firstOrNull { it.id == bigTileId } ?: return false
        if (!top.audible || top.channel.racingNumber != null || channel.racingNumber == null || roomForFeeds <= 0) return false
        // Already starting from the last tap.
        if (!busy) addFeeds(top.contentId, listOf(channel)) { putOnTop(it) }
        return true
    }

    /** Puts another channel in the tile, keeping its place, size and audio. */
    fun switchFeed(tile: Tile, channel: Channel) = switchFeed(tile,channel,"TILE_MENU")

    private fun cameraInput(contentId: Long, channels: List<Channel>, origin: String): SelectionPresentationTrace? {
        if (!DiagnosticLogs.recording) return null
        val input = PlanA31InputReceipt(null,System.nanoTime(),origin)
        return traceSelection(contentId,channels,origin,input)?.also { selectionFeedbackTrace = it }
    }

    private fun switchFeed(tile: Tile, channel: Channel, origin: String) {
        val actionTrace = if (tile in tiles && tile.channel != channel)
            cameraInput(tile.contentId, tiles.filter { it.contentId == tile.contentId }
                .map { if (it === tile) channel else it.channel }, origin)
        else null
        switchFeed(tile,channel,null,actionTrace)
    }

    private fun switchFeed(tile: Tile, channel: Channel, directCandidate: DirectPickerPreload?,
                           actionTrace:SelectionPresentationTrace? = null) {
        tileMenu = null
        if (tile !in tiles || channel == tile.channel) { directCandidate?.close(); return }
        // Map taps and tile-menu swaps can also reclaim an uncommitted retirement.
        prioritizeCameraEdit(tile.contentId, listOf(channel))
        val restartComposition = playbackDecoderPreference == DecoderMode.SINGLE || isTv && playbackWork.captureJob != null
        // The feed up top in laptop mode switched from its own menu: offer the way back too.
        if (laptopActive && tile.id == bigTileId) rememberBroadcast()
        val requestedOwner = tile.feed
        val requestedChannel = tile.channel
        val requestedMode=playbackDecoderPreference
        val transition=beginCameraSelection(currentInstalledSceneBinding(),BatchSelectionIntent(listOf(tile.id),listOf(channel)))
        if (!selectionTransitions.isPending(transition)) { directCandidate?.close(); return }
        val switchJob = taskWithJob("Switching to ${channel.title}", playbackOffer = true) {
            fun currentSwitch()=selectionTransitions.isPending(transition)&&tile in tiles&&
                tile.feed===requestedOwner&&tile.channel==requestedChannel&&playbackDecoderPreference==requestedMode
            if(!currentSwitch())return@taskWithJob
            val failures = mutableListOf<String>()
            val stream = try {
                streamFor(tile.contentId, channel, failures,
                    standalone = isTclG09() && tiles.size == 1, actionTrace = actionTrace)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (currentSwitch()) rejectFeedOffer(actionTrace,
                    "The camera could not be changed. The current feed is still selected.",
                    feedOfferFailure(channel, error))
                return@taskWithJob
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if(!currentSwitch())return@taskWithJob
            if (requestedMode == DecoderMode.SINGLE && !awaitCameraPublication(::currentSwitch))
                return@taskWithJob
            if (!tile.audible && tile !== protectedCompositionHost && rejectIncompatibleProgrammeSelection(tile.contentId,
                    tiles.map { if (it === tile) stream else it.feed.sourceStream })) return@taskWithJob
            // A picker exchange goes through switchFeed, bypassing both addFeeds and
            // applyPickedFeedBatch. Reuse a decoded camera only after the offer and
            // publication checks, before creating another Media3 composition.
            if (requestedMode == DecoderMode.SINGLE && directCandidate == null && failures.isEmpty() &&
                currentSwitch() && projectFiniteArchiveSelection(tile.contentId, listOf(tile),
                    mapOf(channel to stream), pendingOffer = true) != null) {
                selectionTransitions.accept(transition)
                return@taskWithJob
            }
            val old = requestedOwner
            // Start where the tile was (switching the leader from the start once pulled every
            // other feed back with it), allowing for the time a feed takes to start while playing,
            // and from the beginning of that video chunk: starting mid-chunk means decoding every
            // frame from the chunk's start first, measured at 3 to 4 s against under 1 s from its
            // start. The sync loop then brings it level in one short skip.
            // A rolling atlas host uses a window-relative timeline, while
            // parked source players may be stale. All composed replacements
            // must use the authoritative programme clock, not either of those.
            val clock = if (singleDecoderSceneActive || protectedRollingSceneActive || directAvcRoute())
                leaderTile()?.feed?.player ?: old.player else old.player
            val start = if (castPlaybackHandedOff) {
                if (isLive) C.TIME_UNSET else castFramePositionMs.coerceAtLeast(0L)
            } else if (clock.isCurrentMediaItemLive) C.TIME_UNSET else {
                val position=clock.currentPosition.coerceAtLeast(0L)
                if(requestedMode==DecoderMode.SINGLE)position else{
                    val target=position+if(playing)FeedPlayer.typicalStartMs else 0L
                    val chunk=FeedPlayer.chunkMs
                    if(chunk>0)target/chunk*chunk else target
                }
            }
            val keepFiniteHost=restartComposition&&canRetainFiniteHost(tile.contentId,
                tiles.map{if(it===tile)stream else it.feed.sourceStream},tile)
            // Construct the replacement without a video decoder before changing
            // active capture ownership. A failed constructor must not dismantle
            // the current scene. Keep the replacement silent until ownership transfers.
            val preloaded = try {
                if (tiles.size == 1 && !singleDecoderSceneActive && !protectedRollingSceneActive && start != C.TIME_UNSET)
                    directCandidate?.take(stream,start) else null
            } catch (error: Exception) {
                android.util.Log.i("PitwallPlanS","S12_DIRECT_PRELOAD_HANDOFF_DECLINED type=${error.javaClass.simpleName}")
                null
            }
            if (preloaded == null) directCandidate?.close()
            val feed = preloaded ?: newFeed(stream, start, startWithVideo = false,
                preferFastStart = tile.contentId in knownArchiveContentIds,
                deferClearOrdinaryPrepare=deferOrdinaryClearSource(keepFiniteHost,stream))
            try {
                trackDeferredSource(feed, tile.contentId, channel)
                if (preloaded != null) feed.setBaseSpeed(playbackSpeed)
                feed.playerOrNull?.playWhenReady = false
                feed.setAudible(false)
                if (requestedMode == DecoderMode.SINGLE && tiles.size > 1)
                    feed.setProtectedCompositionVideoRole(false, 1, 1)
                val renderedLocalSource = if (singleDecoderSceneActive || protectedRollingSceneActive)
                    protectedCompositionHost?.feed else old.takeIf { tiles.singleOrNull() === tile &&
                        it.archiveSceneSession == null && it.showingVideo && !it.player.isCurrentMediaItemLive }
                if(restartComposition&&!keepFiniteHost&&settings.decoderMode==DecoderMode.SINGLE&&
                    renderedLocalSource?.hasRenderedFirstFrame==true&&
                    observedActiveVideoDecoders==1&&!castingActive&&!castBusy&&!castPlaybackHandedOff&&
                    !externalDisplayActive&&!externalDisplayRequested&&!replayClipRunning&&!replayClipRequested){
                    val previousSelection=tiles.map{it.id to it.feed}
                    val previousHost=protectedCompositionHost
                    val previousHostFeed=previousHost?.feed
                    val previousProgramme=leaderTile()?.feed
                    val quality=settings.videoQualityForFeed(stream.profileLabel)
                    fun currentReplacement()=currentSwitch()&&tile in tiles&&tile.feed===old&&
                        tile.channel==requestedChannel&&tiles.map{it.id to it.feed}==previousSelection&&
                        protectedCompositionHost===previousHost&&previousHost?.feed===previousHostFeed&&
                        leaderTile()?.feed===previousProgramme&&settings.decoderMode==DecoderMode.SINGLE&&
                        settings.videoQualityForFeed(stream.profileLabel)==quality&&
                        !castingActive&&!castBusy&&!castPlaybackHandedOff&&
                        !externalDisplayActive&&!externalDisplayRequested&&!replayClipRunning&&!replayClipRequested
                    val ready=awaitPreparedTimelines(listOf(feed),8_000L,::currentReplacement,"Replacement source")
                    if(!currentReplacement())throw kotlinx.coroutines.CancellationException("Replacement source superseded")
                    feed.player.playerError?.let{throw IOException("Replacement programme could not be prepared",it)}
                    if(!ready)throw IOException("Replacement timeline is not ready; previous playback retained")
                    if(previousProgramme!=null&&!previousProgramme.player.isCurrentMediaItemLive&&
                        !feed.player.isCurrentMediaItemLive){
                        // Refresh the candidate target only for an attested
                        // common position-zero clock. An incompatible/missing
                        // clock must use the explicit existing handover.
                        val origin=previousProgramme.windowStartMs()
                        if(origin!=null&&origin>0L&&origin==feed.windowStartMs())
                            feed.player.seekTo(previousProgramme.player.currentPosition.coerceAtLeast(0L))
                    }
                }
                if (restartComposition&&!keepFiniteHost) restoreCompositionForSelection(
                    keepSourceVideoDisabled = requestedMode == DecoderMode.SINGLE,
                    restoreOnly=tiles.filter{it!==tile}.toSet(),
                    ownsSelection=::currentSwitch)
                // Never grant replacement video ownership before old release.
                old.release()
                tile.feed = feed
                tile.channel = channel
                feed.setAudible(!keepFiniteHost&&tile.audible && !mutedAll && !castingActive)
                feed.playerOrNull?.playWhenReady = playing&&!keepFiniteHost&&!castPlaybackHandedOff
                if (failures.isNotEmpty()) message = failures.joinToString("\n")
                selectionTransitions.accept(transition)
                if (settings.decoderMode == DecoderMode.SINGLE) decoderMode = playbackDecoderPreference
                if ((restartComposition || settings.decoderMode == DecoderMode.SINGLE) &&
                    decoderMode == DecoderMode.SINGLE && tiles.size >= 2)
                    startArchiveSingleDecoderComposition(tile.contentId, actionTrace = actionTrace, preserveProgrammeOnSelection = true)
                else { tiles.forEach { it.feed.clearProtectedCompositionVideoRole() }; applyVideoBudget() }
            } finally {
                if (tile.feed !== feed) retirePlaybackOwners(listOf(feed), { it.release() }) { error ->
                    android.util.Log.w("PitwallPlayback","SWITCH_STAGED_RELEASE_FAILED type=${error.javaClass.simpleName}")
                }
            }
        }
        switchJob.invokeOnCompletion { selectionTransitions.cancel(transition) }
        // A cancelled queued offer may never enter its coroutine. The
        // explicit source owner must still retire on the player app looper.
        if (directCandidate != null) {
            val main = android.os.Handler(context.mainLooper)
            fun retireCandidate() {
                runCatching { directCandidate.close() }.onFailure {
                    android.util.Log.w("PitwallPlanS","S12_DIRECT_PRELOAD_RETIRE_FAILED type=${it.javaClass.simpleName}")
                }
            }
            main.postDelayed(::retireCandidate, DirectSourcePreload.TTL_MS)
            switchJob.invokeOnCompletion { main.post(::retireCandidate) }
        }
    }

    /** Lays the feeds out afresh in [mode]. */
    fun chooseLayout(mode: LayoutMode) {
        if(deferredModeForTileTest && mode!=LayoutMode.TILE_TEST)cancelDeferredModeRestore()
        if(mode==LayoutMode.TILE_TEST && needsDeferredModeRestore()){
            startDeferredMultipleMode(persistPreference=false,forTileTest=true)
            return
        }
        val layoutFlags = (if (activeNamedLayoutId != null) 1 else 0) or
            (if (handPlaced) 2 else 0) or (if (arranging) 4 else 0) or
            (if (mode == LayoutMode.TILE_TEST || mode == LayoutMode.SINGLE_DECODER_TEST) 8 else 0)
        val decision = controls.dispatch(6,layoutMode.ordinal,mode.ordinal,layoutFlags, fallback={
            if (mode == layoutMode && layoutFlags == 0) PlaybackControlEffectPolicy.Decision.NO_CHANGE
            else PlaybackControlEffectPolicy.Decision.APPLY
        }) { applyLayoutChoice(mode) }
        if (decision == PlaybackControlEffectPolicy.Decision.NO_CHANGE) showChrome()
    }

    private fun applyLayoutChoice(mode: LayoutMode) {
        mapGrabbed = false
        pendingNamedLayout = null
        activeNamedLayoutId = null
        if (mode != layoutMode && !singleDecoderSceneActive && !protectedRollingSceneActive &&
            !archiveCompositionStarting &&
            (protectedCompositionHost != null || playbackWork.captureJob != null)) {
            stopProtectedCompositionPresentation()
        }
        if (mode == LayoutMode.SINGLE_DECODER_TEST) { chooseDecoderMode(DecoderMode.SINGLE,force=true); return }
        if (mode == LayoutMode.TILE_TEST) {
            // The explicit inspector replaces composition. Cosmetic layout changes do not.
            if (protectedRollingSceneActive || archiveCompositionStarting) stopProtectedCompositionPresentation()
            if (singleDecoderSceneActive) chooseDecoderMode(DecoderMode.MULTIPLE)
            val leader = leaderTile()
            if (leader == null) {
                message = "Start an F1 session first, then choose Tile testing."
                showChrome()
                return
            }
            if (tiles.any { it.contentId != leader.contentId }) {
                message = "Tile testing compares two feeds from one F1 session. Close feeds from other sessions first."
                showChrome()
                return
            }
            layoutMode = LayoutMode.TILE_TEST
            handPlaced = false
            layoutRequest++
            layoutSheetOpen = false
            showChrome()
            openPicker(
                leader.contentId,
                titles[leader.contentId].orEmpty().ifBlank { "Current F1 session" },
                images[leader.contentId],
                live = isLive,
            )
            return
        }
        val enteringTvLayout = mode == LayoutMode.TV && layoutMode != LayoutMode.TV
        if ((tvLandscapeLayout || layoutMode.isF1Style) && mode != layoutMode) {
            towerSpot.x = -1f
            towerSpot.y = -1f
            towerSpot.w = -1f
            towerSpot.h = -1f
        }
        // Initial acquisition has no published scene yet. Do not cancel
        // the real source proof or leave archiveCompositionStarting stuck
        // simply because the user chooses another visual arrangement.
        if (!singleDecoderSceneActive && !protectedRollingSceneActive && !archiveCompositionStarting) {
            invalidateCompositionDiagnostic()
            playbackWork.cancelCapture()
            HevcFeedProfileCapture.clearTileTestSelection()
            clearLocalHevcComposition()
        }
        layoutMode = mode
        if (mode.isF1Style) {
            mapPanel.placed = false
            // Switching a visual preset does not replace an explicitly saved default.
            if (defaultNamedLayoutId == null) {
                defaultLayoutMode = mode
                prefs.edit().putString(PREF_DEFAULT_LAYOUT, mode.name).apply()
            }
        }
        if (mode == LayoutMode.TV) {
            // TV has its own geometry, but the user's explicit overlay visibility wins.
            defaultLayoutMode = LayoutMode.TV
            if (mapMode != MapMode.OFF) mapMode = MapMode.TRACK
            overlayLayoutMode = OverlayLayoutMode.DOCKED
            tvLayoutMapNeedsDefault = enteringTvLayout
            defaultNamedLayoutId = null
            prefs.edit()
                .remove(PREF_NAMED_DEFAULT)
                .putString(PREF_DEFAULT_LAYOUT, LayoutMode.TV.name)
                .putString(PREF_MAP_MODE, mapMode.name)
                .putBoolean(PREF_TOWER, towerOpen)
                .putString(PREF_OVERLAY_LAYOUT, OverlayLayoutMode.DOCKED.name)
                .apply()
        }
        handPlaced = false
        layoutRequest++
        showChrome()
    }

    /** The saved arrangement for [n] feeds, if there is one for a screen this shape. */
    fun savedLayout(n: Int): SavedLayout? =
        namedLayouts.firstOrNull { it.id == activeNamedLayoutId &&
            it.feedCount == n && it.landscape == layoutIsLandscape() }?.layout
            ?: SavedLayout.fromJson(prefs.getString(layoutKey(n), null))
                ?.takeIf { canvasW <= 0f || it.fits(canvasW, canvasH) }

    /** Saved layouts are kept per way up: sideways ones carry an L (upright ones predate this). */
    private fun layoutKey(n: Int) = PREF_LAYOUT + n + if (canvasW > canvasH) "L" else ""

    /** Upright or sideways, in words, for messages. */
    val wayUp get() = if (layoutIsLandscape()) "sideways" else "upright"

    private fun layoutIsLandscape(): Boolean = if (canvasW > 0f && canvasH > 0f)
        canvasW > canvasH else context.resources.configuration.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE

    private fun normalizedTower(): JSONObject? {
        if (canvasW <= 0f || canvasH <= 0f || towerSpot.x < 0f || towerSpot.y < 0f ||
            towerSpot.w <= 0f || towerSpot.h <= 0f) return null
        return JSONObject()
            .put("x", towerSpot.x / canvasW).put("y", towerSpot.y / canvasH)
            .put("w", towerSpot.w / canvasW).put("h", towerSpot.h / canvasH)
    }

    private fun namedOverlaySnapshot() = JSONObject()
        .put("layoutMode", layoutMode.name)
        .put("mapMode", mapMode.name)
        .put("mapOpen", mapMode != MapMode.OFF)
        .put("mapReserve", mapReserve).put("mapLocked", mapLocked)
        .put("mapOpacity", mapOpacity).put("mapDotSize", mapDotSizeDp)
        .put("mapLabelSize", mapLabelSizeSp).put("mapOffsetMs", mapOffsetMs)
        .put("mapPanel", if (activeMapPanel.placed && canvasW > 0f && canvasH > 0f)
            JSONObject(activeMapPanel.toJson(canvasW, canvasH, mapOpacity)) else JSONObject.NULL)
        .put("standardMapPanel", if (mapPanel.placed && canvasW > 0f && canvasH > 0f)
            JSONObject(mapPanel.toJson(canvasW, canvasH, mapOpacity)) else JSONObject.NULL)
        .put("logoMapPanel", if (logoMapPanel.placed && canvasW > 0f && canvasH > 0f)
            JSONObject(logoMapPanel.toJson(canvasW, canvasH, mapOpacity)) else JSONObject.NULL)
        .put("laptopMapPanel", if (laptopMapPanel.placed && canvasW > 0f && canvasH > 0f)
            JSONObject(laptopMapPanel.toJson(canvasW, canvasH, mapOpacity)) else JSONObject.NULL)
        .put("radioOpen", radioOpen)
        .put("radioDocked", radioDocked).put("radioDockShare", radioDockShare)
        .put("towerOpen", towerOpen).put("towerReserve", towerReserve)
        .put("towerLocked", towerLocked).put("towerOpacity", towerOpacity)
        .put("towerFontScale", towerFontScale)
        .put("onboardBadgeScale", speedReadoutScale)
        .put("onboardBadgeAnchor", onboardBadgeAnchor.name)
        .put("onboardBadgeX", onboardBadgeXOffsetDp)
        .put("onboardBadgeY", onboardBadgeYOffsetDp)
        .put("onboardBadgeOpacity", onboardBadgeOpacity)
        .put("tvTowerWidthShare", tvTowerWidthShare)
        .put("reservedTowerHeightShare", reservedTowerHeightShare)
        .put("towerPanel", normalizedTower() ?: JSONObject.NULL)
        .put("overlayMode", overlayLayoutMode.name)
        .put("snap", snapMode).put("autoResize", autoResize)
        .toString()

    private fun applyNamedOverlay(json: JSONObject) {
        mapMode = runCatching { MapMode.valueOf(json.optString("mapMode", mapMode.name)) }
            .getOrDefault(mapMode)
        mapReserve = json.optBoolean("mapReserve", mapReserve)
        mapLocked = json.optBoolean("mapLocked", mapLocked)
        mapOpacity = json.optDouble("mapOpacity", mapOpacity.toDouble())
            .toFloat().coerceIn(0.2f, 1f)
        mapDotSizeDp = json.optDouble("mapDotSize", mapDotSizeDp.toDouble())
            .toFloat().coerceIn(MIN_MAP_DOT_SIZE, MAX_MAP_DOT_SIZE)
        mapLabelSizeSp = json.optDouble("mapLabelSize", mapLabelSizeSp.toDouble())
            .toFloat().coerceIn(MIN_MAP_LABEL_SIZE, MAX_MAP_LABEL_SIZE)
        val restoredOffset = json.optLong("mapOffsetMs", mapOffsetMs)
        if (restoredOffset != mapOffsetMs) invalidateReplayPreviewWork()
        mapOffsetMs = restoredOffset
        radioOpen = json.optBoolean("radioOpen", radioOpen)
        if (!radioOpen) stopRadio()
        radioDocked = json.optBoolean("radioDocked", false)
        radioDockShare = RadioUiPolicy.dockShare(json.optDouble("radioDockShare", radioDockShare.toDouble()).toFloat())
        towerOpen = json.optBoolean("towerOpen", towerOpen)
        towerReserve = json.optBoolean("towerReserve", towerReserve)
        towerLocked = json.optBoolean("towerLocked", towerLocked)
        towerOpacity = json.optDouble("towerOpacity", towerOpacity.toDouble())
            .toFloat().coerceIn(0.2f, 1f)
        towerFontScale = json.optDouble("towerFontScale", towerFontScale.toDouble())
            .toFloat().coerceIn(TOWER_MIN_FONT_SCALE, TOWER_MAX_FONT_SCALE)
        speedReadoutScale = SpeedReadoutScale.clamp(
            json.optDouble("onboardBadgeScale", speedReadoutScale.toDouble()).toFloat())
        onboardBadgeAnchor = runCatching { OnboardBadgeAnchor.valueOf(
            json.optString("onboardBadgeAnchor", onboardBadgeAnchor.name)) }
            .getOrDefault(onboardBadgeAnchor)
        onboardBadgeXOffsetDp = OnboardBadgeGeometry.offset(
            json.optDouble("onboardBadgeX", onboardBadgeXOffsetDp.toDouble()).toFloat())
        onboardBadgeYOffsetDp = OnboardBadgeGeometry.offset(
            json.optDouble("onboardBadgeY", onboardBadgeYOffsetDp.toDouble()).toFloat())
        onboardBadgeOpacity = OnboardBadgeGeometry.opacity(
            json.optDouble("onboardBadgeOpacity", onboardBadgeOpacity.toDouble()).toFloat())
        tvTowerWidthShare = json.optDouble("tvTowerWidthShare",
            tvTowerWidthShare.toDouble()).toFloat().coerceIn(
            0.001f, Layouts.tvTowerWidthRange(1f).endInclusive)
        reservedTowerHeightShare = json.optDouble("reservedTowerHeightShare", 1.0).toFloat()
            .takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        overlayLayoutMode = runCatching {
            OverlayLayoutMode.valueOf(json.optString("overlayMode", overlayLayoutMode.name))
        }.getOrDefault(overlayLayoutMode)
        snapMode = json.optBoolean("snap", snapMode)
        autoResize = json.optBoolean("autoResize", false)
        mapPanel.placed = false
        logoMapPanel.placed = false
        laptopMapPanel.placed = false
        towerSpot.x = -1f; towerSpot.y = -1f
        towerSpot.w = -1f; towerSpot.h = -1f
        tvLayoutMapNeedsDefault = false
        // Save the active settings too, so a new stream sees the same map/tower
        // before its video/layout is ready. The preset library is separate.
        prefs.edit()
            .putString(PREF_MAP_MODE, mapMode.name)
            .putBoolean(PREF_MAP_RESERVE, mapReserve)
            .putBoolean(PREF_MAP_LOCKED, mapLocked)
            .putFloat(PREF_MAP_DOT_SIZE, mapDotSizeDp)
            .putFloat(PREF_MAP_LABEL_SIZE, mapLabelSizeSp)
            .putLong(PREF_MAP_OFFSET, mapOffsetMs)
            .putBoolean(PREF_RADIO, radioOpen)
            .putBoolean("radioDocked", radioDocked)
            .putFloat("radioDockShare", radioDockShare)
            .putBoolean(PREF_TOWER, towerOpen)
            .putBoolean(PREF_TOWER_RESERVE, towerReserve)
            .putBoolean(PREF_TOWER_LOCKED, towerLocked)
            .putFloat(PREF_TOWER_OPACITY, towerOpacity)
            .putFloat(PREF_TOWER_FONT_SCALE, towerFontScale)
            .putFloat(PREF_SPEED_READOUT_SCALE, speedReadoutScale)
            .putString(PREF_ONBOARD_BADGE_ANCHOR, onboardBadgeAnchor.name)
            .putFloat(PREF_ONBOARD_BADGE_X, onboardBadgeXOffsetDp)
            .putFloat(PREF_ONBOARD_BADGE_Y, onboardBadgeYOffsetDp)
            .putFloat(PREF_ONBOARD_BADGE_OPACITY, onboardBadgeOpacity)
            .putFloat(PREF_TV_TOWER_WIDTH, tvTowerWidthShare)
            .putFloat(PREF_RESERVED_TOWER_HEIGHT, reservedTowerHeightShare)
            .putString(PREF_OVERLAY_LAYOUT, overlayLayoutMode.name)
            .putBoolean(PREF_SNAP, snapMode).putBoolean(PREF_AUTO_RESIZE, autoResize).apply()
    }

    /** Apply a saved preset without restarting a live, clear, or protected decoder. */
    private fun activateNamedLayout(preset: NamedLayoutPreset) {
        activeNamedLayoutId = preset.id
        // Keep the originating TV / grid / featured layout behavior as
        // well as its exact saved source and overlay geometry.
        val snapshot = JSONObject(preset.overlaySnapshot)
        layoutMode = runCatching {
            LayoutMode.valueOf(snapshot.optString("layoutMode", LayoutMode.CUSTOM.name))
        }.getOrDefault(LayoutMode.CUSTOM).takeUnless {
            it == LayoutMode.TILE_TEST || it == LayoutMode.SINGLE_DECODER_TEST
        } ?: LayoutMode.CUSTOM
        pendingNamedLayout = preset
        applyNamedOverlay(snapshot)
        handPlaced = false
        layoutRequest++
        android.util.Log.i("PitwallLayout", "NAMED_LAYOUT_APPLY feeds=${preset.feedCount} " +
            "orientation=${if (preset.landscape) "landscape" else "portrait"} " +
            "map=${mapMode.name} tower=$towerOpen")
    }

    fun loadNamedLayout(id: String) {
        val preset = namedLayouts.firstOrNull { it.id == id }
        if (preset == null) { message = "That saved layout is unavailable"; return }
        if (tiles.size != preset.feedCount || layoutIsLandscape() != preset.landscape) {
            message = "Choose ${preset.feedCount} feeds in ${if (preset.landscape) "landscape" else "portrait"} to load ${preset.name}."
            return
        }
        activateNamedLayout(preset)
        layoutSheetOpen = false
        showChrome()
        message = "Loaded layout: ${preset.name}"
    }

    private fun persistNamedLayouts(items: List<NamedLayoutPreset>) {
        val serialized = NamedLayoutPresets.encode(items)
        // Commit makes settings immediately durable ahead of an uninstall or
        // Android backup pass. No credentials are stored in this payload.
        check(prefs.edit().putString(PREF_NAMED_LAYOUTS, serialized).commit()) {
            "Could not store the named layout library"
        }
        namedLayouts = items
        // Ask Android's configured backup transport to capture the durable
        // credential-free preset changes. Auto Backup remains OS-controlled:
        // it is not a guarantee of immediate same-device reinstall recovery.
        runCatching { android.app.backup.BackupManager(context).dataChanged() }
    }

    fun saveNamedLayout(name: String) {
        val clean = name.trim()
        if (!NamedLayoutPresets.validName(clean)) {
            message = "Use a layout name from 1 to 48 characters"; return
        }
        if (tiles.isEmpty() || canvasW <= 0f || canvasH <= 0f) {
            message = "Start a session before saving its layout"; return
        }
        val old = namedLayouts.firstOrNull { it.name.equals(clean, true) &&
            it.feedCount == tiles.size && it.landscape == layoutIsLandscape() }
        if (namedLayouts.size >= NamedLayoutPresets.MAX_ITEMS && old == null) {
            message = "You have saved the maximum number of layouts"; return
        }
        storeMapPanel()
        storeTowerPanel()
        val layout = SavedLayout.of(bigFirst().map { Slot(it.x, it.y, it.w) },
            canvasW, canvasH)
        val preset = NamedLayoutPreset(old?.id ?: java.util.UUID.randomUUID().toString(),
            clean, tiles.size, layoutIsLandscape(), layout,
            namedOverlaySnapshot(), old?.createdMs ?: System.currentTimeMillis())
        persistNamedLayouts(if (old == null) namedLayouts + preset else namedLayouts.map {
            if (it.id == old.id) preset else it
        })
        // Retain legacy Save layout compatibility and select the new one as default.
        prefs.edit().putString(layoutKey(tiles.size), layout.toJson())
            .putString(PREF_DEFAULT_LAYOUT, LayoutMode.CUSTOM.name)
            .putString(PREF_NAMED_DEFAULT, preset.id).apply()
        defaultNamedLayoutId = preset.id
        defaultLayoutMode = LayoutMode.CUSTOM
        activeNamedLayoutId = preset.id
        // Saving a TV layout must not suddenly switch it into CUSTOM or
        // make the map and timing tower adopt different docking semantics.
        message = "Saved '${preset.name}' with ${tiles.size} feeds, track map and timing tower."
    }

    /** Upgrade older single-slot layouts without discarding their original keys.
     * The current snapshot includes the map/tower state from old settings
     * so the first upgrade needs no user action and is also backup-eligible. */
    fun migrateLegacyLayoutsIfNeeded() {
        if (prefs.getBoolean(PREF_NAMED_MIGRATED, false) || canvasW <= 0f || canvasH <= 0f) return
        val recovered = buildList {
            for (count in 1..MAX_SINGLE_DECODER_FEEDS) {
                for (suffix in listOf("", "L")) {
                    val legacy = SavedLayout.fromJson(
                        prefs.getString(PREF_LAYOUT + count + suffix, null)
                    ) ?: continue
                    if (legacy.boxes.size != count) continue
                    val landscape = suffix == "L"
                    if ((legacy.aspect > 1f) != landscape) continue
                    val id = "migrated-" + count + "-" + (if (landscape) "L" else "P")
                    if (namedLayouts.any { it.id == id }) continue
                    val snapshot = JSONObject(namedOverlaySnapshot())
                        .put("layoutMode", LayoutMode.CUSTOM.name).toString()
                    add(NamedLayoutPreset(id,
                        "Previous " + count + "-feed " + (if (landscape) "landscape layout" else "portrait layout"),
                        count, landscape, legacy, snapshot, System.currentTimeMillis()))
                }
            }
        }
        if (recovered.isNotEmpty()) {
            persistNamedLayouts((namedLayouts + recovered)
                .take(NamedLayoutPresets.MAX_ITEMS))
        }
        prefs.edit().putBoolean(PREF_NAMED_MIGRATED, true).commit()
    }

    /** Portable, credential-free JSON copy for anyone whose Android backup is off. */
    internal fun reportLayoutMessage(text: String) {
        message = text
        showChrome()
    }

    fun exportNamedLayouts(): String = NamedLayoutPresets.encode(namedLayouts)

    /** Merge presets from a prior installation without changing today's playback.
     * Duplicated IDs overwrite only their corresponding saved layout. */
    fun importNamedLayouts(raw: String) {
        val recovered = runCatching {
            require(raw.length < 1_000_000)
            val root = JSONObject(raw)
            require(root.getInt("version") == 1 && root.has("presets"))
            NamedLayoutPresets.parse(raw)
        }.getOrElse { message = "Not a valid GrandVisor layout backup"; return }
        if (recovered.isEmpty()) { message = "This backup contains no saved layouts"; return }
        // Replace existing ids in place before using free slots for new ids.
        val existing = namedLayouts.map { it.id }.toSet()
        val replacements = recovered.associateBy { it.id }
        val merged = namedLayouts.map { replacements[it.id] ?: it } +
            replacements.values.filter { it.id !in existing }.take((NamedLayoutPresets.MAX_ITEMS - namedLayouts.size).coerceAtLeast(0))
        val restored = merged.count { it.id in replacements }
        if (restored > 0) persistNamedLayouts(merged)
        message = if (restored == replacements.size)
            "Restored $restored named layouts. Feed positions, map and tower are included."
        else "Restored $restored of ${replacements.size} layouts. Delete unused layouts to free up space."
    }

    fun renameNamedLayout(id: String, name: String) {
        val clean = name.trim()
        if (!NamedLayoutPresets.validName(clean)) {
            message = "Use a layout name from 1 to 48 characters"; return
        }
        if (namedLayouts.any { it.id != id && it.name.equals(clean, true) &&
            it.feedCount == namedLayouts.firstOrNull { p -> p.id == id }?.feedCount &&
            it.landscape == namedLayouts.firstOrNull { p -> p.id == id }?.landscape }) {
            message = "A layout with this name already exists"; return
        }
        if (namedLayouts.none { it.id == id }) return
        persistNamedLayouts(namedLayouts.map { if (it.id == id) it.copy(name = clean) else it })
        message = "Renamed layout to $clean"
    }

    fun deleteNamedLayout(id: String) {
        val preset = namedLayouts.firstOrNull { it.id == id } ?: return
        persistNamedLayouts(namedLayouts.filterNot { it.id == id })
        if (activeNamedLayoutId == id) {
            activeNamedLayoutId = null
            pendingNamedLayout = null
        }
        if (defaultNamedLayoutId == id) {
            defaultNamedLayoutId = null
            defaultLayoutMode = LayoutMode.FEATURED
            prefs.edit().remove(PREF_NAMED_DEFAULT)
                .putString(PREF_DEFAULT_LAYOUT, LayoutMode.FEATURED.name).apply()
        }
        message = "Deleted saved layout '${preset.name}'"
    }

    fun makeNamedLayoutDefault(id: String) {
        val preset = namedLayouts.firstOrNull { it.id == id } ?: return
        defaultNamedLayoutId = preset.id
        defaultLayoutMode = LayoutMode.CUSTOM
        prefs.edit().putString(PREF_NAMED_DEFAULT, preset.id)
            .putString(PREF_DEFAULT_LAYOUT, LayoutMode.CUSTOM.name).apply()
        runCatching { android.app.backup.BackupManager(context).dataChanged() }
        message = "'${preset.name}' is now the default for matching sessions"
    }

    /** Restore normalized feed and overlay rectangles AFTER built-in layout solvers.
     * Otherwise TV or reserved panel solvers overwrite a selected preset. */
    private fun finishNamedLayoutIfPending(width: Float, height: Float) {
        val preset = pendingNamedLayout ?: return
        pendingNamedLayout = null
        if (preset.feedCount != tiles.size || preset.landscape != (width > height) ||
            width <= 0f || height <= 0f) return
        val positions = preset.layout.slots(width, height)
        val originalPanels = listOf(mapPanel, logoMapPanel, laptopMapPanel).map { panel ->
            Triple(Area(panel.x, panel.y, panel.w, panel.h), panel.rotation, panel.placed)
        }
        val originalMapOpacity = mapOpacity
        val originalTower = Area(towerSpot.x, towerSpot.y, towerSpot.w, towerSpot.h)
        val snapshot = JSONObject(preset.overlaySnapshot)
        // The on-track logo map, floating map and laptop map have
        // independent positioning lifecycles. Preserving only the active
        // one broke layouts when switching orientations or modes.
        snapshot.optJSONObject("standardMapPanel")?.let {
            mapPanel.restore(it.toString(), width, height)
        }
        snapshot.optJSONObject("logoMapPanel")?.let {
            logoMapPanel.restore(it.toString(), width, height)
        }
        snapshot.optJSONObject("laptopMapPanel")?.let {
            laptopMapPanel.restore(it.toString(), width, height)
        }
        snapshot.optJSONObject("mapPanel")?.let {
            if (!activeMapPanel.placed) activeMapPanel.restore(it.toString(), width, height)
                ?.let { opacity -> mapOpacity = opacity.coerceIn(0.2f, 1f) }
        }
        snapshot.optJSONObject("towerPanel")?.let { area ->
            val x = area.optDouble("x", -1.0).toFloat()
            val y = area.optDouble("y", -1.0).toFloat()
            val w = area.optDouble("w", -1.0).toFloat()
            val h = area.optDouble("h", -1.0).toFloat()
            if (listOf(x, y, w, h).all { it.isFinite() } &&
                x >= 0f && y >= 0f && w > 0f && h > 0f) {
                val restoredTower = Area(x * width, y * height, w * width, h * height)
                if (restoredTower.x + restoredTower.w <= width + 0.5f &&
                    restoredTower.y + restoredTower.h <= height + 0.5f)
                    towerSpot.place(restoredTower)
            }
        }
        val reservedMap = currentReservedMap()
        val reservedTower = currentReservedTower()
        val valid = Layouts.savedSlotsFit(positions, width, height, radioDockArea, reservedTower, reservedMap) &&
            (reservedMap == null || reservedTower == null || !reservedMap.overlaps(reservedTower)) &&
            listOfNotNull(reservedMap, reservedTower).all { panel ->
                panel.x >= -0.5f && panel.y >= -0.5f && panel.x + panel.w <= width + 0.5f &&
                    panel.y + panel.h <= height + 0.5f && radioDockArea?.overlaps(panel) != true
            }
        if (valid) bigFirst().zip(positions).forEach { (tile, slot) -> tile.place(slot) }
        else {
            listOf(mapPanel, logoMapPanel, laptopMapPanel).zip(originalPanels).forEach { (panel, prior) ->
                panel.place(prior.first)
                panel.rotation = prior.second
                panel.placed = prior.third
            }
            mapOpacity = originalMapOpacity
            towerSpot.place(originalTower)
        }
        if (activeMapPanel.placed) storeMapPanel()
        if (towerOpen) storeTowerPanel()
        handPlaced = valid
    }

    /**
     * Makes the arrangement on screen the one every stream with this many feeds starts in, map
     * included. The built-in layouts stay as they were.
     */
    fun saveLayoutAsDefault() {
        if (tiles.isEmpty() || canvasW <= 0f) return
        val ordered = bigFirst()
        val savedMode = if (layoutMode == LayoutMode.TV) LayoutMode.TV else LayoutMode.CUSTOM
        prefs.edit()
            .putString(layoutKey(ordered.size), SavedLayout.of(ordered.map { Slot(it.x, it.y, it.w) }, canvasW, canvasH).toJson())
            .putString(PREF_DEFAULT_LAYOUT, savedMode.name)
            .apply()
        storeMapPanel()
        storeTowerPanel()
        defaultLayoutMode = savedMode
        layoutMode = savedMode
        message = "Saved. Streams with ${ordered.size} feed${if (ordered.size == 1) "" else "s"} start like this when the phone is $wayUp."
    }

    fun chooseSnap(on: Boolean) {
        if (snapMode == on) return
        endArrange()
        snapMode = on
        prefs.edit().putBoolean(PREF_SNAP, on).apply()
        if (towerOpen && (on || combinedOverlayPlan != null) && !layoutMode.isF1Style &&
            layoutMode != LayoutMode.TV) requestOverlayLayout()
    }

    fun chooseAutoResize(on: Boolean) {
        if (autoResize == on) return
        endArrange()
        autoResize = on
        prefs.edit().putBoolean(PREF_AUTO_RESIZE, on).apply()
    }

    /** The big feed (double-tapped in, else the one with the audio) first, then the rest. */
    private fun bigFirst(): List<Tile> {
        val big = tiles.firstOrNull { it.id == bigTileId } ?: tiles.firstOrNull { it.audible } ?: tiles.firstOrNull()
        return listOfNotNull(big) + tiles.filter { it !== big }
    }

    /**
     * Lays out only when asked: feeds added or removed, a layout picked, the phone folded or
     * unfolded. Switching a feed (from the menu or a car on the map) never comes through here, so
     * the feed keeps its spot. The track map is never moved by a layout. Both maps lie over the
     * feeds, unless the track map is set to keep clear, when the feeds make room for it.
     */
    fun layoutIfRequested(width: Float, height: Float) {
        if (layoutDone == layoutRequest || !Layouts.validCanvas(width, height)) return
        val request = layoutRequest
        val observedSingle = if (DiagnosticLogs.recording) tiles.singleOrNull() else null
        val previousSlot = observedSingle?.let { Slot(it.x, it.y, it.w) }
        try {
            traceTimingWork("PitwallLayoutSolve") {
                layOut(width, height)
                finishNamedLayoutIfPending(width, height)
            }
            layoutDone = request
            observedSingle?.let { tile ->
                android.util.Log.i("PitwallLayout",
                    "SINGLE_FEED_FIT mode=$layoutMode canvas=${width}x$height auto=$automaticSingleFeedLayout " +
                        "previous=$previousSlot current=${Slot(tile.x, tile.y, tile.w)} " +
                        "tower=${currentReservedTower()} map=${currentReservedMap()} radio=$radioDockArea")
            }
        } finally {
            glideNextLayout = false
        }
    }

    private fun requestFeedSelectionLayout(removedFeeds: Boolean) {
        layoutRequest++
        // The direct SurfaceView can be created in the same composition that removes
        // the atlas. Give it the final single-camera bounds on its first measurement.
        // Reflow a surviving automatic layout in this same state update when every
        // tile is still bound. Media retirement continues through the normal splice.
        val reflowSurvivors = removedFeeds && tiles.size > 1 && !arranging && !handPlaced &&
            !laptopActive && !browsing && focusTileId == null && activeNamedLayoutId == null &&
            pendingNamedLayout == null && layoutMode != LayoutMode.CUSTOM &&
            singleDecoderScenePlayer?.archiveVideoGraph?.adaptiveVideoEligible == true &&
            singleDecoderScenePlayer?.installedArchiveAtlas?.let(::selectionMatchesInstalledAtlas) == true
        if (removedFeeds) {
            // The retained atlas can submit the new crop before the next
            // applyVideoBudget, even if the replacement graph takes seconds.
            selectionTrace?.takeIf { trace ->
                trace.needsWindowIdentities && tiles.all { it.contentId == trace.contentId }
            }?.bindWindowIdentities(tiles.associate { it.id to it.feed.sourceStream.profileLabel })
        }
        if (removedFeeds && (tiles.size == 1 || reflowSurvivors) && canvasW > 0f && canvasH > 0f &&
            !inPip && !castControllerOnly && !externalDisplayActive && bakedCastSession == null) {
            glideNextLayout = false
            layoutIfRequested(canvasW, canvasH)
        }
    }

    private fun currentReservedMap(): Area? = activeMapPanel.takeIf {
        mapMode.inWindow && !trackLogoAnchored && it.placed && it.w > 0f && it.h > 0f &&
            (mapReserve || layoutMode == LayoutMode.TV ||
                layoutMode.isF1Style && layoutMode.usesMapSlot && mapMode == MapMode.TRACK)
    }?.let { Area(it.x, it.y, it.w, it.h) }

    private fun currentReservedTower(): Area? = towerSpot.takeIf {
        towerOpen && it.w > 0f && it.h > 0f &&
            (towerReserve || towerColumnActive || layoutMode == LayoutMode.TV ||
                layoutMode.isF1Style || snapMode) && combinedOverlayPlan?.floating != true
    }?.let { Area(it.x, it.y, it.w, it.h) }

    private fun restoreReservedResume(saved: Pair<Map<Int, FloatArray>, SavedLayout>?,
                                      ordered: List<Tile>, fullWidth: Float, fullHeight: Float,
                                      area: Area): List<Slot>? {
        val (boxes, layout) = saved ?: return null
        if (!layout.fits(fullWidth, fullHeight) || boxes.size != ordered.size ||
            !ordered.all { it.channel.key() in boxes }) return null
        val slots = ordered.map { tile ->
            val b = boxes.getValue(tile.channel.key())
            Slot(b[0] * fullWidth, b[1] * fullHeight, b[2] * fullWidth)
        }
        return slots.takeIf { Layouts.restoredSlotsFit(it, area,
            listOfNotNull(currentReservedTower(), currentReservedMap(), radioDockArea)) }
    }

    private fun layOut(fullWidth: Float, fullHeight: Float) {
        endArrange()
        val landscape = fullWidth > fullHeight
        val radio = if (canDockRadio() && fullWidth > 0f && fullHeight > 0f)
            Layouts.radioDock(fullWidth, fullHeight, radioDockShare) else null
        if (radioDockArea != radio?.second) {
            radioDockArea = radio?.second
            radio?.second?.let(radioDockSpot::place)
        }
        val width = radio?.first?.w ?: fullWidth
        val height = radio?.first?.h ?: fullHeight
        // Replace the previous reservation in the chosen layout path. Publishing null and
        // then a new plan unnecessarily invalidates overlay composition on every relayout.
        val composed = protectedCompositionHost.takeUnless {
            singleDecoderSceneActive || protectedRollingSceneActive
        }
        val survivor = presentedSurvivor(singleDecoderScenePlayer?.installedArchiveAtlas)
        val ordered = (composed ?: survivor)?.let(::listOf) ?: bigFirst()
        if (composed == null) bigTileId = ordered.firstOrNull()?.id
        if (ordered.isEmpty()) {
            combinedOverlayPlan = null
            return
        }

        // Laptop mode: the main feed fills the screen above the hinge; the rest wait off screen,
        // still playing. Timing and the map take the half below.
        hinge?.takeIf { laptopActive }?.let { (top, bottom) ->
            combinedOverlayPlan = null
            val main = ordered.first()
            placeLaptopMap(width, height, bottom)
            settle(main, Layouts.place(LayoutMode.GRID, 1, width, top).first())
            raise(main)
            // The others slide off to the side, keeping their size, and slide back later.
            tiles.filter { it !== main }.forEach { settle(it, Slot(width + it.w, it.y, it.w)) }
            return
        }

        // One feed filling the screen: it gets the whole canvas, the rest wait off screen.
        // Unfolding to the big screen ends it. When both overlays reserve space, keep the
        // selected main feed in the dedicated feed region instead of bypassing that layout.
        val tvLayoutActive = layoutMode == LayoutMode.TV && !laptopActive &&
            (towerOpen || !landscape && mapMode.inWindow)
        val snapColumn = towerColumnFor(fullWidth, fullHeight) && !tvLayoutActive
        val combinedReservationsActive =
            layoutMode == LayoutMode.TV || layoutMode.isF1Style || radio != null || snapColumn || (mapMode.inWindow && mapReserve && !trackLogoAnchored && towerOpen && towerReserve && timing != null && !laptopActive)
        tiles.firstOrNull { it.id == focusTileId }?.takeIf { composed == null && compactCanvas && !combinedReservationsActive }?.let { focus ->
            combinedOverlayPlan = null
            focus.place(Layouts.place(LayoutMode.GRID, 1, width, height).first())
            raise(focus)
            tiles.filter { it !== focus }.forEach { it.place(Slot(width * 2, 0f, it.w)) }
            placeMapIfNeeded(width, height)
            return
        }
        focusTileId = null

        // The combined map/tower reservation takes precedence over a saved feed-only layout.
        val reservedResume = if (combinedReservationsActive) resumeLayout.also { resumeLayout = null } else null
        // Coming back to a session puts its feeds back where they were.
        if (composed == null) resumeLayout?.let { (boxes, layout) ->
            resumeLayout = null
            if ((ordered.size != 1 || boxes.size == 1) &&
                layout.fits(fullWidth, fullHeight) && ordered.all { it.channel.key() in boxes }) {
                combinedOverlayPlan = null
                ordered.forEach { tile ->
                    val b = boxes.getValue(tile.channel.key())
                    tile.place(Slot(b[0] * width, b[1] * height, b[2] * width))
                }
                handPlaced = true
                placeMapIfNeeded(width, height)
                return
            }
        }

        // When both reservations are on, give the feeds one main region and arrange the
        // tower and map together beside it. The orientation decides whether the workspace is
        // below the video (portrait) or in a right-hand sidebar (landscape). In floating mode
        // this is their starting workspace: the map can later be dragged over the video area.
        // TV owns its video/timing/map regions even while F1 timing is still connecting. This
        // prevents startup latency from collapsing the TV layout back into a feed-only grid.
        val keepMapClear = mapMode.inWindow && (tvLayoutActive || mapReserve && !trackLogoAnchored && timing != null)
        val keepTowerClear = towerOpen && (tvLayoutActive || snapMode || towerReserve && timing != null) && !laptopActive
        if (layoutMode.isF1Style) {
            val density = context.resources.displayMetrics.density
            val reservePit = mapMode == MapMode.PIT && mapReserve
            val plan = Layouts.withF1Panels(layoutMode, ordered.size, width, height,
                towerOpen, mapMode == MapMode.TRACK || reservePit, tvTowerWidthFor(fullWidth), TOWER_MIN_WIDTH_DP * density,
                landscape = landscape, dedicatedMapAllowed = composed == null, forceMapSlot = reservePit)
            combinedOverlayPlan = plan.takeIf { towerOpen || composed == null &&
                (mapMode == MapMode.TRACK && layoutMode.usesMapSlot || reservePit) }
            if (towerOpen) placeReservedTower(plan.tower)
            if (mapMode == MapMode.TRACK) {
                if (!trackLogoAnchored && plan.map.w > 0f) {
                    mapPanel.place(plan.map)
                    mapPanel.placed = true
                }
            } else if (reservePit && plan.map.w > 0f) {
                mapPanel.place(plan.map)
                mapPanel.placed = true
            } else if (mapMode != MapMode.OFF) placeMapIfNeeded(width, height)
            val restored = if (composed == null) restoreReservedResume(reservedResume, ordered,
                fullWidth, fullHeight, plan.feeds) else null
            val feedSlots = restored ?: plan.slots
            if (composed != null) placeComposedViewport(composed, plan.feeds)
            else feedSlots.zip(ordered).forEach { (slot, tile) -> settle(tile, slot) }
            if (trackLogoAnchored) feedSlots.firstOrNull()?.let(::placeLogoMap)
            handPlaced = restored != null
            return
        }
        if (composed != null && !keepMapClear && !keepTowerClear) {
            combinedOverlayPlan = null
            placeComposedViewport(composed, Area(0f, 0f, width, height))
            placeMapIfNeeded(width, height)
            return
        }
        if (tvLayoutActive || snapColumn || keepMapClear && keepTowerClear) {
            val panelLayoutMode = if (tvLayoutActive) LayoutMode.TV else layoutMode
            val panelOverlayMode = if (tvLayoutActive) OverlayLayoutMode.DOCKED else overlayLayoutMode
            val minimum = TOWER_MIN_WIDTH_DP * context.resources.displayMetrics.density
            val plan = if (snapColumn) Layouts.withSnapTower(layoutMode, ordered.size, width, height,
                tvTowerWidthFor(fullWidth), minimum)
            else Layouts.withCombinedOverlays(panelLayoutMode, ordered.size, width, height,
                panelOverlayMode, tvTowerWidth = tvTowerWidthFor(fullWidth), minimumTowerPx = minimum,
                towerVisible = towerOpen, mapVisible = mapMode.inWindow, portrait = !landscape)
            combinedOverlayPlan = plan
            if (tvLayoutActive && !landscape) {
                if (towerOpen) placeReservedTower(plan.tower)
                if (plan.map.w > 0f && mapMode.inWindow) {
                    mapPanel.place(plan.map)
                    mapPanel.placed = true
                }
            } else if (!towerOpen) {
                if (plan.map.w > 0f && mapMode.inWindow) {
                    mapPanel.place(plan.map)
                    mapPanel.placed = true
                }
            } else if (towerColumnFor(fullWidth, fullHeight)) {
                placeReservedTower(plan.tower)
            } else if (plan.floating) {
                keepTowerInArea(plan.workspace, width, height)
                placeMapInAreaIfNeeded(plan.workspace, width, height)
            } else {
                // The stacked map has a separate slot. Preserve its geometry.
                keepTowerInArea(plan.tower, width, height, defaultBounds = plan.tower)
                towerSpot.h = Layouts.reservedTowerPanel(plan.tower, reservedTowerHeightShare,
                    TOWER_MIN_RESERVED_HEIGHT_DP * context.resources.displayMetrics.density).h
                towerSpot.y = plan.tower.y
                if (tvLayoutActive && mapMode.inWindow) {
                    if (tvLayoutMapNeedsDefault) {
                        mapPanel.place(plan.map)
                        mapPanel.placed = true
                        tvLayoutMapNeedsDefault = false
                        storeMapPanel()
                    } else if (!mapPanel.placed) {
                        mapPanel.restore(prefs.getString(PREF_MAP_PANEL, null), width, height)?.let { mapOpacity = it }
                        if (!mapPanel.placed) mapPanel.place(plan.map)
                        mapPanel.placed = true
                    }
                    keepMapOnScreen()
                } else if (mapMode.inWindow && plan.map.w > 0f) {
                    if (!mapPanel.placed) {
                        mapPanel.restore(prefs.getString(PREF_MAP_PANEL, null), width, height)?.let { mapOpacity = it }
                    }
                    mapPanel.place(plan.map)
                    mapPanel.placed = true
                }
            }
            val restored = if (composed == null) restoreReservedResume(reservedResume, ordered,
                fullWidth, fullHeight, plan.feeds) else null
            val feedSlots = restored ?: plan.slots
            handPlaced = restored != null
            if (composed != null) placeComposedViewport(composed, plan.feeds)
            else feedSlots.zip(ordered).forEach { (slot, tile) ->
                if (tvLayoutActive || snapColumn) tile.place(slot) else settle(tile, slot)
            }
            if (trackLogoAnchored) {
                if (composed != null) placeLogoMap(Slot(composed.x, composed.y, composed.w))
                else feedSlots.firstOrNull()?.let(::placeLogoMap)
            }
            if (tvLayoutActive && DiagnosticLogs.recording) android.util.Log.i(
                "PitwallLayout",
                "mode=TV canvas=${width.toInt()}x${height.toInt()} main=${ordered.firstOrNull()?.let { "${it.x},${it.y},${it.w},${it.h}" }}",
            )
            return
        } else {
            combinedOverlayPlan = null
        }
        val custom = if (layoutMode == LayoutMode.CUSTOM && !keepMapClear && !keepTowerClear) {
            savedLayout(ordered.size)?.takeIf { it.fits(fullWidth, fullHeight) }
        } else null
        val slots = when {
            custom != null -> custom.slots(width, height)
            keepTowerClear -> {
                val density = context.resources.displayMetrics.density
                val widthRange = towerWidthRange(width, null)
                val minTowerHeight = minOf(TOWER_MIN_HEIGHT_DP * density, height)
                val maxTowerWidth = widthRange.endInclusive
                val maxTowerHeight = height
                // FloatingPanel normally restores these dimensions when it first appears.
                // A reserved tower is positioned by the layout solver first, so restore the
                // saved dimensions here before asking it to find the matching free rectangle.
                towerSpot.saved(width, height)?.takeIf { it.size >= 4 }?.let { saved ->
                    if (towerSpot.x < 0f && saved[0] >= 0f && saved[1] >= 0f) {
                        towerSpot.x = saved[0] * width
                        towerSpot.y = saved[1] * height
                    }
                    if (towerSpot.w <= 0f && saved[2] > 0f) towerSpot.w = saved[2] * width
                    if (towerSpot.h <= 0f && saved[3] > 0f) towerSpot.h = saved[3] * height
                }
                val requestedWidth = (towerSpot.w.takeIf { it > 0f }
                    ?: minOf(TOWER_DEFAULT_WIDTH_DP * density, maxTowerWidth))
                    .coerceIn(widthRange)
                val requestedHeight = (towerSpot.h.takeIf { it > 0f }
                    ?: minOf(TOWER_DEFAULT_HEIGHT_DP * density, maxTowerHeight))
                    .coerceIn(minTowerHeight, maxTowerHeight)
                val mapMinSide = if (keepMapClear) minOf(width, height) * 0.22f else null
                val arrangement = Layouts.withOverlays(
                    layoutMode, ordered.size, width, height,
                    requestedWidth, requestedHeight, mapMinSide,
                    preferredTower = Area(towerSpot.x, towerSpot.y, requestedWidth, requestedHeight)
                        .takeIf { it.x >= 0f && it.y >= 0f && it.x + it.w <= width && it.y + it.h <= height },
                )
                arrangement.tower?.let { gap ->
                    towerSpot.x = gap.x
                    towerSpot.y = gap.y
                    towerSpot.w = gap.w
                    towerSpot.h = gap.h
                    storeTowerPanel()
                } ?: run {
                    message = "There isn't enough room to keep the timing tower clear of the feeds. Reduce its width or height, then try again."
                }
                arrangement.map?.let { gap ->
                    mapPanel.place(gap)
                    mapPanel.placed = true
                }
                if (keepMapClear && arrangement.map == null) {
                    message = "There isn't enough room to keep both the map and timing tower clear. Try making the tower smaller."
                }
                arrangement.slots
            }
            keepMapClear -> {
                val arrangement = Layouts.withMap(layoutMode, ordered.size, width, height)
                val gap = arrangement.map
                if (gap != null && minOf(gap.w, gap.h) >= minOf(width, height) * 0.22f) {
                    mapPanel.place(gap)
                    mapPanel.placed = true
                }
                arrangement.slots
            }
            // The edge ribbon lies over the feeds' outer edges, like the track map, so sessions
            // without a map (F2, F1 Academy) and maps still loading never leave a bare border.
            else -> Layouts.place(if (layoutMode == LayoutMode.TV && landscape) LayoutMode.FEATURED else layoutMode,
                ordered.size, width, height, landscape = landscape)
        }
        val restored = if (composed == null) restoreReservedResume(reservedResume, ordered,
            fullWidth, fullHeight, Area(0f, 0f, width, height)) else null
        val feedSlots = restored ?: slots
        feedSlots.zip(ordered).forEach { (slot, tile) -> settle(tile, slot) }
        if (restored != null) handPlaced = true
        if (trackLogoAnchored) feedSlots.firstOrNull()?.let(::placeLogoMap)
        else placeMapIfNeeded(width, height)
    }

    private fun placeComposedViewport(host: Tile, area: Area) {
        // A composed representation has its own aspect ratio. PlayerView FIT preserves all cells.
        // Do not pass it through Tile.resize(), which forces every source tile back to 16:9.
        host.layoutMotion?.cancel()
        host.layoutMotion = null
        host.x = area.x
        host.y = area.y
        host.w = area.w
        host.h = area.h
        host.hasLayoutSlot = true
    }

    /** Restores and clamps the tower to the workspace shared with the map. */
    private fun keepTowerInArea(area: Area, width: Float, height: Float, defaultBounds: Area? = null) {
        val density = context.resources.displayMetrics.density
        val saved = if (towerSpot.x < 0f) towerSpot.saved(width, height) else null
        if (towerSpot.x < 0f && saved != null) {
            towerSpot.x = saved[0] * width
            towerSpot.y = saved[1] * height
            if (saved.size >= 4) {
                if (saved[2] > 0f) towerSpot.w = saved[2] * width
                if (saved[3] > 0f) towerSpot.h = saved[3] * height
            }
        }
        val widthRange = towerWidthRange(width, area)
        val minHeight = minOf((if (defaultBounds != null) TOWER_MIN_RESERVED_HEIGHT_DP else TOWER_MIN_HEIGHT_DP) * density,
            defaultBounds?.h ?: area.h)
        val defaultWidth = defaultBounds?.w ?: minOf(TOWER_DEFAULT_WIDTH_DP * density, area.w * 0.92f)
        val defaultHeight = defaultBounds?.h ?: minOf(TOWER_DEFAULT_HEIGHT_DP * density, area.h * 0.58f)
        towerSpot.w = (towerSpot.w.takeIf { it > 0f } ?: defaultWidth).coerceIn(widthRange)
        towerSpot.h = (towerSpot.h.takeIf { it > 0f } ?: defaultHeight).coerceIn(minHeight, area.h)
        if (towerSpot.x < 0f || towerSpot.y < 0f) {
            towerSpot.x = defaultBounds?.x ?: area.x + (area.w - towerSpot.w) / 2f
            towerSpot.y = defaultBounds?.y ?: area.y + (area.h - towerSpot.h) * 0.04f
        }
        towerSpot.x = towerSpot.x.coerceIn(area.x, (area.x + area.w - towerSpot.w).coerceAtLeast(area.x))
        towerSpot.y = towerSpot.y.coerceIn(area.y, (area.y + area.h - towerSpot.h).coerceAtLeast(area.y))
    }

    /** Restores or initially places the map inside the shared floating workspace. */
    private fun placeMapInAreaIfNeeded(area: Area, width: Float, height: Float) {
        if (!mapPanel.placed) {
            mapPanel.restore(prefs.getString(PREF_MAP_PANEL, null), width, height)?.let { mapOpacity = it }
            if (!mapPanel.placed) {
                val panelWidth = area.w * 0.90f
                val panelHeight = area.h * 0.58f
                mapPanel.place(
                    Area(
                        area.x + (area.w - panelWidth) / 2f,
                        area.y + area.h - panelHeight - (area.h - panelHeight) * 0.04f,
                        panelWidth,
                        panelHeight,
                    )
                )
                mapPanel.placed = true
            }
        }
        // In floating mode the saved map is intentionally allowed to sit over the main
        // video area. Keep it on screen, not trapped in the reserved sidebar/workspace.
        keepMapOnScreen()
        expandTowerWhenMapLeavesWorkspace(area)
    }

    /**
     * The track map's first spot: where it was last left (or saved), else a square in the
     * bottom-right corner, over the feeds.
     */
    private fun logoMapKey() = "trackLogo/${layoutMode.name}/${wayUp}"
    private fun canvasTrackMapKey() = "trackCanvas/${layoutMode.name}/${wayUp}"

    private fun placeLogoMap(main: Slot) {
        if (main.w <= 0f || mapGrabbed || canvasW <= 0f || canvasH <= 0f) return
        val panel = logoMapPanel
        panel.rotation = 0f
        panel.place(Layouts.logoMapOver(main))
        val saved = panel.restore(prefs.getString(canvasTrackMapKey(), null), canvasW, canvasH)
            ?: panel.restore(prefs.getString(logoMapKey(), null), main.w, main.h, main.x, main.y)
        saved?.let { mapOpacity = it }
        panel.placed = true
        keepMapOnScreen()
    }

    private fun placeMapIfNeeded(width: Float, height: Float) {
        if (trackLogoAnchored) {
            val main = tiles.firstOrNull { it.id == focusTileId } ?: bigFirst().firstOrNull()
            main?.let { placeLogoMap(Slot(it.x, it.y, it.w)) }
            return
        }
        if (mapPanel.placed) return
        mapPanel.restore(prefs.getString(PREF_MAP_PANEL, null), width, height)?.let { mapOpacity = it }
        if (mapPanel.placed) {
            keepMapOnScreen()
            return
        }
        val side = minOf(width, height) * 0.42f
        mapPanel.place(Area(width - side, height - side, side, side))
        mapPanel.placed = true
    }

    /**
     * The laptop map's first spot: where it was last left, else the right part of the half below
     * the hinge, kept clear of the screen's rounded corners (the timing tower takes the left).
     */
    private fun placeLaptopMap(width: Float, height: Float, hingeBottom: Float) {
        if (laptopMapPanel.placed) return
        laptopMapPanel.restore(prefs.getString(PREF_LAPTOP_MAP, null), width, height)
        if (laptopMapPanel.placed) {
            keepMapOnScreen()
            return
        }
        val d = context.resources.displayMetrics.density
        val gap = 12 * d
        val corner = 40 * d
        val left = width * LAPTOP_TOWER_SHARE + gap
        laptopMapPanel.place(Area(left, hingeBottom + gap, width - left - corner, height - hingeBottom - gap - corner))
        laptopMapPanel.placed = true
    }

    /** The canvas's size in pixels, for keeping things on screen. */
    val canvasSize get() = canvasW to canvasH

    /**
     * Pulls the track map back onto the screen, no bigger than it. Turning the phone for laptop
     * mode swapped the screen's width and height and could leave the map, and its lock, off the
     * right edge with no way to reach it.
     */
    private fun keepMapOnScreen() {
        if (canvasW <= 0f || canvasH <= 0f) return
        // Only the one in use: on the narrow cover screen, this pushed laptop mode's map to the left,
        // over the timing tower, where unfolding found it.
        activeMapPanel.let { panel ->
            if (!panel.placed) return
            val area = Area(panel.x, panel.y, panel.w, panel.h)
            val screen = Area(0f, 0f, canvasW, canvasH)
            val outline = timing?.outline
            // Track windows have transparent fitting margins. Keep the actual
            // circuit reachable, including a previously saved edge placement.
            // Reserved/docked and laptop panels retain their existing contract.
            val freeTrack = mapMode == MapMode.TRACK && !laptopActive &&
                (!mapReserve || trackLogoAnchored || combinedOverlaysFloating) &&
                (!combinedOverlaysDocked || trackLogoAnchored || layoutMode == LayoutMode.TV)
            panel.place(if (freeTrack && outline != null && outline.size >= 4)
                fitTrackPanelInside(area, screen, outline,
                    androidx.compose.ui.unit.Density(context), mapLabelSizeSp, panel.rotation)
            else if (freeTrack && area.w <= screen.w && area.h <= screen.h &&
                area.x + area.w / 2f in 0f..screen.w && area.y + area.h / 2f in 0f..screen.h) {
                // Timing can arrive after saved geometry. Keep a recoverable
                // edge position until the actual projected outline is known.
                area
            } else Layouts.fitMapInside(area, screen))
        }
    }

    /** Keeps the map's place, size, turn and opacity for next time. */
    fun storeMapPanel() {
        val panel = activeMapPanel
        if (canvasW <= 0f || !panel.placed) return
        val key = when {
            laptopActive -> PREF_LAPTOP_MAP
            trackLogoAnchored -> canvasTrackMapKey()
            else -> PREF_MAP_PANEL
        }
        prefs.edit().putString(key, panel.toJson(canvasW, canvasH, mapOpacity)).apply()
    }

    private fun requestOverlayLayout() {
        if (canvasW <= 0f || laptopActive || tiles.isEmpty()) return
        handPlaced = false
        layoutRequest++
    }

    fun toggleMapVisibility() {
        val prior = prefs.getString(PREF_LAST_VISIBLE_MAP_MODE, null)
            ?.let { name -> MapMode.entries.firstOrNull { it.name == name } }
        chooseMapMode(mapMode.toggledVisibility(prior, trackOnly = layoutMode == LayoutMode.TV))
    }

    fun chooseMapMode(mode: MapMode) {
        mapGrabbed = false
        if (layoutMode == LayoutMode.TV && mode != MapMode.TRACK && mode != MapMode.OFF) {
            message = "TV layout uses the Track map. Choose another layout to use Edge or Pit."
            return
        }
        if (mode == mapMode) return
        val visibleMode = if (mode == MapMode.OFF) mapMode else mode
        mapMode = mode
        prefs.edit()
            .putString(PREF_MAP_MODE, mode.name)
            .putString(PREF_LAST_VISIBLE_MAP_MODE, visibleMode.name)
            .apply()
        if (layoutMode == LayoutMode.TV || layoutMode.isF1Style || trackLogoAnchored || mapReserve || towerOpen && (towerReserve || snapMode)) {
            // Overlay reservations take priority over any hand-placed feed layout.
            requestOverlayLayout()
        }
        if (canvasW > 0f && mode.inWindow && !layoutMode.isF1Style && layoutMode != LayoutMode.TV)
            placeMapIfNeeded(canvasW, canvasH)
    }

    fun chooseMapReserve(on: Boolean) {
        if (mapReserve == on) return
        mapReserve = on
        prefs.edit().putBoolean(PREF_MAP_RESERVE, on).apply()
        if (on) mapPanel.placed = false
        if (mapMode.inWindow && !trackLogoAnchored) requestOverlayLayout()
    }

    fun toggleMapLock() {
        mapLocked = !mapLocked
        prefs.edit().putBoolean(PREF_MAP_LOCKED, mapLocked).apply()
        message = if (mapLocked) "Map locked. Feeds underneath can be moved." else "Map unlocked. Drag it by the track line."
    }

    fun rotateMap(degrees: Float) {
        activeMapPanel.rotation = (activeMapPanel.rotation + degrees).mod(360f)
        keepMapOnScreen()
        storeMapPanel()
    }

    fun resetMapRotation() {
        activeMapPanel.rotation = 0f
        keepMapOnScreen()
        storeMapPanel()
    }

    /** Two fingers on the track line while arranging: move, resize and turn the map. */
    fun arrangeMap(pan: androidx.compose.ui.geometry.Offset, zoom: Float, rotation: Float) {
        // Docked overlays stay fixed in the normal layout, but the TV preset exposes D-pad
        // move/resize handles and must let its map be adjusted without unlocking video tiles.
        if (mapLocked || combinedOverlaysDocked && !trackLogoAnchored && layoutMode != LayoutMode.TV) return
        val panel = activeMapPanel
        panel.x += pan.x
        panel.y += pan.y
        if (zoom != 1f) panel.scale(zoom)
        if (rotation != 0f) panel.rotation = (panel.rotation + rotation).mod(360f)
        keepMapOnScreen()
        if (combinedOverlaysFloating && !trackLogoAnchored) {
            combinedOverlayPlan?.workspace?.let(::expandTowerWhenMapLeavesWorkspace)
        }
        showChrome()
    }

    /** Diagnostic moves through the actual map gesture path, never saves user
     * preferences or claims touch/orientation/scanout coverage. */
    internal suspend fun planA22MapGeometry(report:JSONObject,guard:()->Unit) {
        val panel=activeMapPanel
        val outline=timing?.outline
        if(canvasW<=0f||canvasH<=0f||outline==null||outline.size<4||!panel.placed||
            mapMode!=MapMode.TRACK||laptopActive||mapReserve||
            combinedOverlaysDocked&&!trackLogoAnchored&&layoutMode!=LayoutMode.TV) {
            report.put("result","NOT_EXERCISED_LAYOUT_OR_TRACK_UNAVAILABLE")
            return
        }
        val width=canvasW;val height=canvasH
        val saved=panel.toJson(width,height,mapOpacity)
        val wasLocked=mapLocked
        val wasPlaced=panel.placed
        val tower=Area(towerSpot.x,towerSpot.y,towerSpot.w,towerSpot.h)
        val expanded=towerExpandedForMapMove
        val priorHeight=towerHeightBeforeMapMove;val priorY=towerYBeforeMapMove
        val rows=JSONArray()
        report.put("result","IN_PROGRESS").put("positions",rows).put("physicalTouchOrientationReopen","NOT_EXERCISED")
        val density=androidx.compose.ui.unit.Density(context)
        val panelWidth=panel.w
        val panelHeight=panel.h
        val labelSp=mapLabelSizeSp
        val referenceOutline=outline.copyOf()
        val reference=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            PlanA31MapGeometry.run(referenceOutline,density,labelSp,width,height,panelWidth,panelHeight)
        }
        report.put("referenceCanvases",reference)
        guard()
        if(canvasW!=width || canvasH!=height) {
            report.put("result","NOT_EXERCISED_CANVAS_CHANGED")
            return
        }
        try {
            mapLocked=false
            for(scale in listOf(.5f,1f,1.5f)){
                for(turn in listOf(0f,45f,90f,180f)){
                    panel.restore(saved,width,height)
                    arrangeMap(androidx.compose.ui.geometry.Offset.Zero,scale,turn)
                    for(y in listOf(0f,.5f,1f))for(x in listOf(0f,.5f,1f)){
                        guard()
                        if(canvasW!=width||canvasH!=height){
                            report.put("result","NOT_EXERCISED_CANVAS_CHANGED")
                            return
                        }
                        val visible=MapFit.published(outline,panel.w,panel.h,
                            exteriorMapMargin(density,panel.w,panel.h,mapLabelSizeSp),panel.rotation)?.bounds(outline)
                        val centerX=visible?.let { (it.left+it.right)*.5f } ?: (panel.w*.5f)
                        val centerY=visible?.let { (it.top+it.bottom)*.5f } ?: (panel.h*.5f)
                        val dx=when(x){0f->-width*2;1f->width*2;else->width*.5f-(panel.x+centerX)}
                        val dy=when(y){0f->-height*2;1f->height*2;else->height*.5f-(panel.y+centerY)}
                        arrangeMap(androidx.compose.ui.geometry.Offset(dx,dy),1f,0f)
                        val bounds=MapFit.published(outline,panel.w,panel.h,
                            exteriorMapMargin(density,panel.w,panel.h,mapLabelSizeSp),panel.rotation)?.bounds(outline)
                        val inside=bounds!=null&&panel.x+bounds.left>=-1f&&panel.y+bounds.top>=-1f&&
                            panel.x+bounds.right<=width+1f&&panel.y+bounds.bottom<=height+1f
                        val edgeReached=bounds!=null&&
                            (x!=.5f||kotlin.math.abs(panel.x+(bounds.left+bounds.right-width)*.5f)<=1f)&&
                            (y!=.5f||kotlin.math.abs(panel.y+(bounds.top+bounds.bottom-height)*.5f)<=1f)&&
                            (x!=0f||kotlin.math.abs(panel.x+bounds.left)<=1f)&&
                            (x!=1f||kotlin.math.abs(panel.x+bounds.right-width)<=1f)&&
                            (y!=0f||kotlin.math.abs(panel.y+bounds.top)<=1f)&&
                            (y!=1f||kotlin.math.abs(panel.y+bounds.bottom-height)<=1f)
                        rows.put(JSONObject().put("x",x).put("y",y).put("scale",scale).put("turn",turn)
                            .put("inside",inside).put("edgeReached",edgeReached).put("result",if(inside&&edgeReached)"GEOMETRY_PASS" else "GEOMETRY_FAIL"))
                        kotlinx.coroutines.delay(16L)
                    }
                }
            }
            val temporary=panel.toJson(width,height,mapOpacity)
            val expected=Area(panel.x,panel.y,panel.w,panel.h)
            val expectedRotation=panel.rotation
            mapLocked=true
            arrangeMap(androidx.compose.ui.geometry.Offset(200f,200f),1f,0f)
            val lockPreserved=panel.toJson(width,height,mapOpacity)==temporary
            val restored=panel.restore(temporary,width,height)
            // Normalizing and restoring a Float can change the final decimal
            // digit of serialized JSON. Measure the actual restored geometry.
            val roundTrip=restored==mapOpacity && panel.rotation==expectedRotation &&
                kotlin.math.abs(panel.x-expected.x)<=.01f && kotlin.math.abs(panel.y-expected.y)<=.01f &&
                kotlin.math.abs(panel.w-expected.w)<=.01f && kotlin.math.abs(panel.h-expected.h)<=.01f
            val passed=PlanA31MapGeometry.complete(reference)&&rows.length()==108&&(0 until rows.length()).all{rows.getJSONObject(it).optString("result")=="GEOMETRY_PASS"}
            report.put("result",if(passed&&lockPreserved&&roundTrip)"PASS_INTERNAL_GEOMETRY" else "FAIL_INTERNAL_GEOMETRY")
                .put("lockPreserved",lockPreserved).put("snapshotRoundTrip",roundTrip)
        } finally {
            panel.restore(saved,canvasW.takeIf{it>0f}?:width,canvasH.takeIf{it>0f}?:height);panel.placed=wasPlaced;mapLocked=wasLocked
            val scaleX=canvasW.takeIf{it>0f}?.div(width)?:1f
            val scaleY=canvasH.takeIf{it>0f}?.div(height)?:1f
            towerSpot.x=tower.x*scaleX;towerSpot.y=tower.y*scaleY;towerSpot.w=tower.w*scaleX;towerSpot.h=tower.h*scaleY
            towerExpandedForMapMove=expanded;towerHeightBeforeMapMove=priorHeight;towerYBeforeMapMove=priorY
        }
    }

    private fun expandTowerWhenMapLeavesWorkspace(workspace: Area) {
        val centerX = mapPanel.x + mapPanel.w / 2f
        val centerY = mapPanel.y + mapPanel.h / 2f
        val mapIsInOverlayColumn = centerX in workspace.x..(workspace.x + workspace.w) &&
            centerY in workspace.y..(workspace.y + workspace.h)
        if (!mapIsInOverlayColumn && !towerExpandedForMapMove) {
            towerHeightBeforeMapMove = towerSpot.h.takeIf { it > 0f && it < workspace.h }
            towerYBeforeMapMove = towerSpot.y.takeIf { it >= workspace.y && it < workspace.y + workspace.h }
            if (!towerLocked) {
                towerSpot.y = workspace.y
                towerSpot.h = workspace.h
                towerExpandedForMapMove = true
            }
        } else if (mapIsInOverlayColumn && towerExpandedForMapMove) {
            towerSpot.h = (towerHeightBeforeMapMove ?: minOf(TOWER_DEFAULT_HEIGHT_DP *
                context.resources.displayMetrics.density, workspace.h)).coerceIn(
                minOf(TOWER_MIN_HEIGHT_DP * context.resources.displayMetrics.density, workspace.h),
                workspace.h,
            )
            towerSpot.y = (towerYBeforeMapMove ?: workspace.y).coerceIn(
                workspace.y, (workspace.y + workspace.h - towerSpot.h).coerceAtLeast(workspace.y),
            )
            towerHeightBeforeMapMove = null
            towerYBeforeMapMove = null
            towerExpandedForMapMove = false
        }
    }

    fun updateMapOpacity(value: Float) {
        mapOpacity = value
    }

    fun updateMapDotSize(value: Float) {
        mapDotSizeDp = value.coerceIn(MIN_MAP_DOT_SIZE, MAX_MAP_DOT_SIZE)
        prefs.edit().putFloat(PREF_MAP_DOT_SIZE, mapDotSizeDp).apply()
    }

    fun updateMapLabelSize(value: Float) {
        mapLabelSizeSp = value.coerceIn(MIN_MAP_LABEL_SIZE, MAX_MAP_LABEL_SIZE)
        keepMapOnScreen()
        storeMapPanel()
        prefs.edit().putFloat(PREF_MAP_LABEL_SIZE, mapLabelSizeSp).apply()
    }

    // Moving and resizing tiles by hand.

    // The explanation overlay.

    var helpOpen by mutableStateOf(false)
        private set
    /** Where each labelled control is on screen, filled in as they're laid out. */
    val helpAnchors = mutableStateMapOf<String, androidx.compose.ui.geometry.Rect>()
    /** True once the overlay has been seen; before that it opens by itself. */
    val helpSeen get() = prefs.getBoolean(PREF_HELP_SEEN, false)

    fun showHelp() {
        helpOpen = true
        chromeVisible = true
        prefs.edit().putBoolean(PREF_HELP_SEEN, true).apply()
    }

    fun closeHelp() {
        helpOpen = false
        showChrome()
    }

    // Team radio.

    /** The radio panel is shown; on to start with, then remembered. */
    var radioOpen by mutableStateOf(prefs.getBoolean(PREF_RADIO, true))
        private set
    /** The clip playing, if any. */
    var radioPlaying by mutableStateOf<RadioClip?>(null)
        private set
    /** Where the radio panel sits and how big it is. */
    val radioSpot = FloatingSpot(prefs, PREF_RADIO_SPOT)
    internal val radioDockSpot = FloatingSpot(prefs, "radioDockSpot")
    var radioDocked by mutableStateOf(prefs.getBoolean("radioDocked", false))
        private set
    var radioDockShare by mutableFloatStateOf(RadioUiPolicy.dockShare(prefs.getFloat("radioDockShare", 0.25f)))
        private set
    var radioAutoScroll by mutableStateOf(prefs.getBoolean("radioAutoScroll", true))
        private set
    internal var radioDockArea by mutableStateOf<Area?>(null)
        private set

    private fun canDockRadio() = radioDocked && radioOpen && timing != null &&
        !laptopActive && !inPip && !castControllerOnly && !externalDisplayActive && tiles.isNotEmpty()

    internal fun refreshRadioDock() {
        if (canDockRadio() != (radioDockArea != null)) {
            if (laptopActive || tiles.isEmpty()) radioDockArea = null
            else requestOverlayLayout()
        }
    }

    fun chooseRadioDock(on: Boolean) {
        if (radioDocked == on) return
        val wasDocked = radioDockArea != null
        radioDocked = on
        prefs.edit().putBoolean("radioDocked", on).apply()
        if (wasDocked != canDockRadio()) requestOverlayLayout()
    }

    fun updateRadioDockShare(value: Float) {
        radioDockShare = RadioUiPolicy.dockShare(value)
    }

    fun finishRadioDockResize() {
        prefs.edit().putFloat("radioDockShare", radioDockShare).apply()
        if (canDockRadio()) requestOverlayLayout()
    }

    fun chooseRadioAutoScroll(on: Boolean) {
        radioAutoScroll = on
        prefs.edit().putBoolean("radioAutoScroll", on).apply()
    }

    /** The timing tower over the feeds; laptop mode has its own below the hinge. */
    var towerOpen by mutableStateOf(prefs.getBoolean(PREF_TOWER, false))
        private set
    val towerSpot = FloatingSpot(prefs, PREF_TOWER_SPOT, perOrientation = true)
    private var tvTowerWidthShare by mutableFloatStateOf(
        prefs.getFloat(PREF_TV_TOWER_WIDTH, Layouts.DEFAULT_TV_TOWER_SHARE),
    )
    // Independent from width and video reservation. Existing installations default to full height.
    private var reservedTowerHeightShare by mutableFloatStateOf(
        prefs.getFloat(PREF_RESERVED_TOWER_HEIGHT, 1f).takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f,
    )
    var towerOpacity by mutableFloatStateOf(prefs.getFloat(PREF_TOWER_OPACITY, 0.9f))
        private set
    var towerFontScale by mutableFloatStateOf(prefs.getFloat(PREF_TOWER_FONT_SCALE, 1f))
        private set
    var speedReadoutScale by mutableFloatStateOf(
        SpeedReadoutScale.clamp(prefs.getFloat(PREF_SPEED_READOUT_SCALE, SpeedReadoutScale.DEFAULT)),
    )
        private set
    var onboardBadgeAnchor by mutableStateOf(runCatching {
        OnboardBadgeAnchor.valueOf(prefs.getString(
            PREF_ONBOARD_BADGE_ANCHOR, OnboardBadgeAnchor.TOP_LEFT.name)!!)
    }.getOrDefault(OnboardBadgeAnchor.TOP_LEFT))
        private set
    var onboardBadgeXOffsetDp by mutableFloatStateOf(
        OnboardBadgeGeometry.offset(prefs.getFloat(PREF_ONBOARD_BADGE_X, 0f)))
        private set
    var onboardBadgeYOffsetDp by mutableFloatStateOf(
        OnboardBadgeGeometry.offset(prefs.getFloat(PREF_ONBOARD_BADGE_Y, 0f)))
        private set
    var onboardBadgeOpacity by mutableFloatStateOf(
        OnboardBadgeGeometry.opacity(prefs.getFloat(
            PREF_ONBOARD_BADGE_OPACITY, OnboardBadgeGeometry.DEFAULT_OPACITY)))
        private set
    var towerLocked by mutableStateOf(prefs.getBoolean(PREF_TOWER_LOCKED, false))
        private set
    var towerReserve by mutableStateOf(prefs.getBoolean(PREF_TOWER_RESERVE, false))
        private set
    /** The tower's preferred height before the floating map moves over the video area. */
    private var towerHeightBeforeMapMove: Float? = null
    private var towerYBeforeMapMove: Float? = null
    private var towerExpandedForMapMove = false

    fun toggleTower() {
        towerOpen = !towerOpen
        if (towerOpen) timing?.let(::loadSpeeds)
        prefs.edit().putBoolean(PREF_TOWER, towerOpen).apply()
        if ((snapMode || towerReserve || layoutMode == LayoutMode.TV || layoutMode.isF1Style) && canvasW > 0f && !laptopActive) {
            handPlaced = false
            layoutRequest++
        }
    }

    fun updateTowerFontScale(value: Float) {
        towerFontScale = value.coerceIn(TOWER_MIN_FONT_SCALE, TOWER_MAX_FONT_SCALE)
        prefs.edit().putFloat(PREF_TOWER_FONT_SCALE, towerFontScale).apply()
    }

    fun updateSpeedReadoutScale(value: Float) {
        speedReadoutScale = SpeedReadoutScale.clamp(value)
        prefs.edit().putFloat(PREF_SPEED_READOUT_SCALE, speedReadoutScale).apply()
    }

    fun updateOnboardBadgeAnchor(value: OnboardBadgeAnchor) {
        onboardBadgeAnchor = value
        prefs.edit().putString(PREF_ONBOARD_BADGE_ANCHOR, value.name).apply()
    }

    fun updateOnboardBadgeXOffset(value: Float) {
        onboardBadgeXOffsetDp = OnboardBadgeGeometry.offset(value)
        prefs.edit().putFloat(PREF_ONBOARD_BADGE_X, onboardBadgeXOffsetDp).apply()
    }

    fun updateOnboardBadgeYOffset(value: Float) {
        onboardBadgeYOffsetDp = OnboardBadgeGeometry.offset(value)
        prefs.edit().putFloat(PREF_ONBOARD_BADGE_Y, onboardBadgeYOffsetDp).apply()
    }

    fun updateOnboardBadgeOpacity(value: Float) {
        onboardBadgeOpacity = OnboardBadgeGeometry.opacity(value)
        prefs.edit().putFloat(PREF_ONBOARD_BADGE_OPACITY, onboardBadgeOpacity).apply()
    }

    fun resetOnboardBadge() {
        updateSpeedReadoutScale(SpeedReadoutScale.DEFAULT)
        updateOnboardBadgeAnchor(OnboardBadgeAnchor.TOP_LEFT)
        updateOnboardBadgeXOffset(0f)
        updateOnboardBadgeYOffset(0f)
        updateOnboardBadgeOpacity(OnboardBadgeGeometry.DEFAULT_OPACITY)
    }

    fun updateTowerOpacity(value: Float) {
        towerOpacity = value.coerceIn(0.2f, 1f)
        prefs.edit().putFloat(PREF_TOWER_OPACITY, towerOpacity).apply()
    }

    fun toggleTowerLock() {
        towerLocked = !towerLocked
        if (towerLocked) {
            storeTowerPanel()
            towerExpandedForMapMove = false
        }
        prefs.edit().putBoolean(PREF_TOWER_LOCKED, towerLocked).apply()
    }

    fun chooseTowerReserve(on: Boolean) {
        if (towerReserve == on) return
        towerReserve = on
        prefs.edit().putBoolean(PREF_TOWER_RESERVE, on).apply()
        if (towerOpen) requestOverlayLayout()
    }

    fun chooseOverlayLayoutMode(mode: OverlayLayoutMode) {
        if (overlayLayoutMode == mode) return
        overlayLayoutMode = mode
        prefs.edit().putString(PREF_OVERLAY_LAYOUT, mode.name).apply()
        // Re-open the saved floating positions when leaving the fixed, docked arrangement.
        towerSpot.x = -1f
        towerSpot.y = -1f
        towerSpot.w = -1f
        towerSpot.h = -1f
        towerHeightBeforeMapMove = null
        towerYBeforeMapMove = null
        towerExpandedForMapMove = false
        mapPanel.placed = false
        if (mapReserve && towerOpen && towerReserve) requestOverlayLayout()
    }

    /** Docked slots have their own vertical limit, independent of the map and video. */
    internal fun towerHeightBounds(): Area? = combinedOverlayPlan?.let { plan ->
        (if (plan.floating) plan.workspace else plan.tower).takeIf { it.w > 0f && it.h > 0f }
    }

    internal fun towerHeightRange(fallbackHeight: Float = canvasH): ClosedFloatingPointRange<Float> {
        val density = context.resources.displayMetrics.density
        val bounds = towerHeightBounds()
        val reserved = combinedOverlayPlan?.floating == false && bounds != null
        val maxHeight = bounds?.h ?: minOf(fallbackHeight, TOWER_DEFAULT_HEIGHT_DP * density)
        return Layouts.reservedTowerHeightRange(maxHeight, (if (reserved) TOWER_MIN_RESERVED_HEIGHT_DP else TOWER_MIN_HEIGHT_DP) * density)
    }

    private fun placeReservedTower(slot: Area) {
        towerSpot.place(Layouts.reservedTowerPanel(slot, reservedTowerHeightShare,
            TOWER_MIN_RESERVED_HEIGHT_DP * context.resources.displayMetrics.density))
    }

    fun updateTowerHeight(heightPx: Float) {
        if (!heightPx.isFinite()) return
        val range = towerHeightRange()
        val height = heightPx.coerceIn(range)
        val bounds = towerHeightBounds()
        if (combinedOverlayPlan?.floating == false && bounds != null) {
            reservedTowerHeightShare = (height / bounds.h).coerceIn(0f, 1f)
            // Keep the width and reservation unchanged; the docked panel grows downwards.
            towerSpot.h = height
            towerSpot.y = bounds.y
            prefs.edit().putFloat(PREF_RESERVED_TOWER_HEIGHT, reservedTowerHeightShare).apply()
        } else if (towerColumnActive || tvLandscapeLayout) {
            // The reservation may not have been solved yet (startup/layout transition).
            // Store intent without recursing through updateTowerSize.
            if (canvasH > 0f) {
                val minimum = TOWER_MIN_RESERVED_HEIGHT_DP * context.resources.displayMetrics.density
                val share = Layouts.reservedTowerHeightShare(heightPx, canvasH, minimum) ?: return
                reservedTowerHeightShare = share
                towerSpot.h = canvasH * share
                prefs.edit().putFloat(PREF_RESERVED_TOWER_HEIGHT, share).apply()
            }
        } else {
            val width = towerSpot.w.takeIf { it > 0f }
                ?: TOWER_DEFAULT_WIDTH_DP * context.resources.displayMetrics.density
            updateTowerSize(width, height)
        }
    }

    internal fun towerWidthRange(width: Float = canvasW, workspace: Area? = combinedOverlayPlan?.workspace): ClosedFloatingPointRange<Float> {
        val density = context.resources.displayMetrics.density
        if (towerColumnFor(width, canvasH) || tvLandscapeLayout) {
            val usableWidth = radioDockArea?.takeIf { canvasW > canvasH }?.x ?: width
            return Layouts.tvTowerWidthRange(usableWidth, TOWER_MIN_WIDTH_DP * density)
        }
        val maxWidth = workspace?.w ?: (width - 32f * density).coerceAtLeast(1f)
        return minOf(TOWER_MIN_WIDTH_DP * density, maxWidth)..maxWidth
    }

    internal fun tvTowerWidthFor(width: Float) = (width * tvTowerWidthShare).coerceIn(
        Layouts.tvTowerWidthRange(width, TOWER_MIN_WIDTH_DP * context.resources.displayMetrics.density))

    internal val tvTowerWidthPx get() = combinedOverlayPlan?.tower?.w?.takeIf { it > 0f } ?: tvTowerWidthFor(canvasW)

    fun updateTowerWidth(widthPx: Float) {
        if ((towerColumnActive || tvLandscapeLayout) && canvasW > 0f) {
            val share = widthPx.coerceIn(towerWidthRange()) / canvasW
            if (share != tvTowerWidthShare) {
                tvTowerWidthShare = share
                requestOverlayLayout()
            }
        } else {
            val heightPx = towerSpot.h.takeIf { it > 0f }
                ?: TOWER_DEFAULT_HEIGHT_DP * context.resources.displayMetrics.density
            updateTowerSize(widthPx, heightPx)
        }
    }

    /** Width and height are in canvas pixels, like [FloatingSpot]. */
    fun updateTowerSize(widthPx: Float, heightPx: Float) {
        if (towerColumnActive || tvLandscapeLayout) {
            updateTowerWidth(widthPx)
            updateTowerHeight(heightPx)
            return
        }
        val panel = towerSpot
        if (canvasW <= 0f || canvasH <= 0f) {
            panel.w = widthPx
            panel.h = heightPx
            return
        }
        val density = context.resources.displayMetrics.density
        val workspace = combinedOverlayPlan?.workspace
        val widthRange = towerWidthRange()
        val heightRange = towerHeightRange()
        val minHeight = heightRange.start
        val maxWidth = widthRange.endInclusive
        val maxHeight = heightRange.endInclusive
        val oldWidth = panel.w.takeIf { it > 0f } ?: minOf(TOWER_DEFAULT_WIDTH_DP * density, maxWidth)
        val oldHeight = panel.h.takeIf { it > 0f } ?: minOf(TOWER_DEFAULT_HEIGHT_DP * density, maxHeight)
        val centerX = if (panel.x >= 0f) panel.x + oldWidth / 2f else canvasW / 2f
        val centerY = if (panel.y >= 0f) panel.y + oldHeight / 2f else canvasH / 2f
        panel.w = widthPx.coerceIn(widthRange)
        panel.h = heightPx.coerceIn(minHeight, maxHeight)
        panel.x = (centerX - panel.w / 2f).coerceIn(workspace?.x ?: 0f, ((workspace?.x ?: 0f) + maxWidth - panel.w).coerceAtLeast(workspace?.x ?: 0f))
        val verticalBounds = towerHeightBounds()
        val top = verticalBounds?.y ?: 0f
        panel.y = (centerY - panel.h / 2f).coerceIn(top, (top + maxHeight - panel.h).coerceAtLeast(top))
        storeTowerPanel()
    }

    internal fun applyTowerEdit(area: Area) {
        if (!arranging || towerLocked || towerColumnActive || tvLandscapeLayout) return
        towerSpot.place(area)
        if (towerExpandedForMapMove) {
            towerHeightBeforeMapMove = area.h
            towerYBeforeMapMove = area.y
        }
    }

    /** Save the panel and leave room for it in layouts that reserve its space. */
    fun finishTowerResize() {
        storeTowerPanel()
        if (towerOpen && (towerReserve || snapMode) && combinedOverlayPlan == null) requestOverlayLayout()
    }

    fun storeTowerPanel() {
        if (towerColumnActive || tvLandscapeLayout) prefs.edit().putFloat(PREF_TV_TOWER_WIDTH, tvTowerWidthShare).apply()
        if (combinedOverlayPlan?.floating == false) towerHeightBounds()?.let { bounds ->
            if (towerSpot.h > 0f) {
                reservedTowerHeightShare = (towerSpot.h / bounds.h).coerceIn(0f, 1f)
                prefs.edit().putFloat(PREF_RESERVED_TOWER_HEIGHT, reservedTowerHeightShare).apply()
            }
        }
        if (!(towerColumnActive || tvLandscapeLayout) && canvasW > 0f && canvasH > 0f && towerSpot.x >= 0f)
            towerSpot.store(canvasW, canvasH)
    }

    /** Feed rectangles, for finding open space. */
    fun tileSlots() = tiles.map { Slot(it.x, it.y, it.w) }
    private var radioPlayer: androidx.media3.exoplayer.ExoPlayer? = null
    private var radioAllocator: androidx.media3.exoplayer.upstream.DefaultAllocator? = null

    fun toggleRadio() {
        radioOpen = !radioOpen
        prefs.edit().putBoolean(PREF_RADIO, radioOpen).apply()
        if (!radioOpen) stopRadio()
        if (radioDocked) requestOverlayLayout()
        showChrome()
    }

    /**
     * Plays a clip over the feeds, which go silent until it ends. Tapping the clip that's
     * playing stops it. No audio focus: taking it would pause the feeds.
     */
    fun playRadio(clip: RadioClip) {
        if (castControllerOnly) {
            message = "Radio playback on this device is disabled while casting."
            return
        }
        if (radioPlaying?.path == clip.path) {
            stopRadio()
            return
        }
        val base = timing?.radioBase ?: return
        val player = radioPlayer ?: run {
            val allocator = androidx.media3.exoplayer.upstream.DefaultAllocator(true, androidx.media3.common.C.DEFAULT_BUFFER_SEGMENT_SIZE)
            PitwallPlayerMemoryPolicy.build(
                androidx.media3.exoplayer.ExoPlayer.Builder(context),
                allocator, PitwallPlayerMemoryPolicy.Role.RADIO)
                .also { radioAllocator = allocator; Media3MemoryOwners.register(allocator, "radio") }
        }.also { p ->
            radioPlayer = p
            p.setPlaybackSpeed(playbackSpeed)
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (radioPlayer === p && state == Player.STATE_ENDED) stopRadio()
                }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    if (radioPlayer !== p) return
                    message = "Couldn't play that radio clip"
                    stopRadio()
                }
            })
        }
        player.setMediaItem(androidx.media3.common.MediaItem.fromUri(base + clip.path))
        player.prepare()
        player.play()
        radioPlaying = clip
        tiles.forEach { it.feed.playerOrNull?.volume = if (it.audible && !mutedAll) RADIO_DUCK else 0f }
    }

    // Radio transcripts, from the phone's own speech recogniser.

    private val transcriber by lazy { RadioTranscriber(context) }
    private val transcriptStore by lazy { context.getSharedPreferences("radioText", Context.MODE_PRIVATE) }
    /** Only open persisted transcripts at first radio use, never on cold viewer
     * startup. Keep exact source identity and original consent/lookup behavior. */
    private val transcripts by lazy {
        mutableStateMapOf<String, String>().apply {
            transcriptStore.all.forEach { (k, v) ->
                if (k.startsWith("https://") && v is String && v != NO_WORDS) put(k, v)
            }
        }
    }
    var radioTranscriptionEnabled by mutableStateOf(prefs.getBoolean("radioTranscriptionConsentV1", false))
        private set
    fun chooseRadioTranscription(on: Boolean) {
        if (radioTranscriptionEnabled == on) return
        radioTranscriptionEnabled = on
        prefs.edit().putBoolean("radioTranscriptionConsentV1", on).apply()
        if (!on) transcriptBlocked = null
    }
    fun radioTranscriptValue(base: String, path: String): String? = transcripts[RadioUiPolicy.clipKey(base, path)]
    /** The clip being transcribed now. */
    var transcribing by mutableStateOf<String?>(null)
        private set
    /** The permission note, while transcripts need the viewer to allow something; null otherwise. */
    var transcriptBlocked by mutableStateOf<String?>(null)
        private set
    private val failedClips = mutableStateMapOf<String, Int>()
    private val retryClipAt = mutableMapOf<String, Long>()
    val radioTranscriptionAvailable get() = transcriber.available

    fun radioTranscriptText(base: String, path: String): String {
        val key = RadioUiPolicy.clipKey(base, path)
        val value = transcripts[key]
        return when {
            value != null && value != NO_WORDS -> value
            value == NO_WORDS -> "Speech could not be recognised"
            !radioTranscriptionAvailable -> "Transcription unavailable"
            !radioTranscriptionEnabled -> "Automatic transcription off"
            transcriptBlocked != null -> "Permission needed"
            transcribing == key -> "Transcribing…"
            (failedClips[key] ?: 0) >= 2 -> "Transcription unsuccessful"
            key in failedClips -> "Retrying transcription…"
            else -> "Waiting to transcribe…"
        }
    }

    private fun recordRadioFailure(path: String) {
        failedClips[path] = (failedClips[path] ?: 0) + 1
        retryClipAt[path] = System.currentTimeMillis() + 15_000L
    }

    /**
     * Transcribes clips one at a time while the radio panel is open, nearest the picture first
     * (the timing feed runs ahead of the picture, so a clip is usually done before it shows).
     */
    private val transcriptionMutex = Mutex()

    suspend fun transcribeRadio(base: String) = transcriptionMutex.withLock {
        if (!transcriber.available || !radioTranscriptionEnabled || base.isBlank()) return@withLock
        while (radioTranscriptionEnabled) {
            if (timing?.radioBase != base) return@withLock
            val t = timing
            val now = mapTimeMs()
            val waiting = transcriptBlocked != null || System.currentTimeMillis() < transcribeAgainAt
            val next = if (t == null || now == null || waiting) null else {
                val clock = System.currentTimeMillis()
                val eligible: (RadioClip) -> Boolean = {
                    val key = RadioUiPolicy.clipKey(base, it.path)
                    key !in transcripts && (failedClips[key] ?: 0) < 2 &&
                        clock >= (retryClipAt[key] ?: 0L)
                }
                RadioUiPolicy.nearestEligible(t.radio, now, { it.utc }) { eligible(it) && it.utc <= now }
                    ?: RadioUiPolicy.nearestEligible(t.radio, now, { it.utc }) {
                        eligible(it) && it.utc <= now + TRANSCRIBE_AHEAD_MS
                    }
            }
            if (next == null || t == null) {
                kotlinx.coroutines.delay(2_000)
                continue
            }
            val key = RadioUiPolicy.clipKey(base, next.path)
            transcribing = key
            try {
                val text = transcriber.transcribe(key, radioHints(t))
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!radioTranscriptionEnabled || timing?.radioBase != base) return@withLock
                if (text.isBlank()) {
                    recordRadioFailure(key)
                    if ((failedClips[key] ?: 0) >= 2) transcripts[key] = NO_WORDS
                } else {
                    transcripts[key] = text
                    failedClips.remove(key)
                    retryClipAt.remove(key)
                    transcriptStore.edit().putString(key, text).apply()
                }
                radioFailuresInRow = 0
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                // A clip that runs too long is skipped. (This was caught as a cancellation
                // in 0.23, which ended the whole loop: later clips were never transcribed.)
                android.util.Log.w("GrandVisorRadio", "transcribe ${next.path}: timed out")
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                recordRadioFailure(key)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SpeechPermissionNeeded) {
                transcriptBlocked = PERMISSION_NOTE
            } catch (e: Exception) {
                android.util.Log.w("GrandVisorRadio", "transcribe ${next.path}: ${e.message}")
                recordRadioFailure(key)
                // Several in a row: it may only be a bad moment for the recogniser, so wait and try
                // those clips again. Nothing to say about it; the clips still play.
                if (++radioFailuresInRow >= 3) {
                    radioFailuresInRow = 0
                    transcribeAgainAt = System.currentTimeMillis() + TRANSCRIBE_RETRY_MS
                }
            } finally {
                transcribing = null
            }
        }
    }

    /** Names and teams in this session, plus radio talk, for the recogniser to lean toward. */
    private fun radioHints(t: SessionTiming): List<String> =
        (t.drivers.values.flatMap { listOf(it.lastName, it.firstName) } +
            t.drivers.values.map { it.team }.distinct() + RadioTranscriber.RADIO_WORDS)
            .filter { it.isNotBlank() }

    private var radioFailuresInRow = 0
    private var transcribeAgainAt = 0L

    /** After permission is granted, or on an explicit retry of unsuccessful clips. */
    fun retryTranscripts() {
        transcriptBlocked = null
        radioFailuresInRow = 0
        transcribeAgainAt = 0L
        timing?.let { session -> session.radio.forEach { clip ->
            val key = RadioUiPolicy.clipKey(session.radioBase, clip.path)
            failedClips.remove(key)
            retryClipAt.remove(key)
            if (transcripts[key] == NO_WORDS) transcripts.remove(key)
        } }
    }

    private fun retireRadioPlayer() {
        val previous = radioPlayer.also { radioPlayer = null }
        val allocator = radioAllocator.also { radioAllocator = null }
        var released = false
        try { previous?.release(); released = true } catch (error: Exception) {
            android.util.Log.w("PitwallPlayback", "TERMINAL_RADIO_RELEASE_FAILED type=${error.javaClass.simpleName}")
        } finally { allocator?.let { Media3MemoryOwners.retire(it, released) } }
    }

    fun stopRadio() {
        // An ended clip is not an intentionally paused active player.
        retireRadioPlayer()
        radioPlaying = null
        tiles.forEach { it.feed.setAudible(it.audible && !mutedAll && !castingActive) }
    }

    /** True while a finger holds the track map; the feeds under it stay put. */
    var mapGrabbed = false

    private var arrangeResizedVideo = false
    private var arrangeTileId: Int? = null
    private var arrangeMinimumWidth = 1f
    private var arrangeLastAnchor: Slot? = null
    private var arrangeRaw: Box16? = null
    private var arrangeOthers: List<Pair<Tile, Box16>> = emptyList()

    private fun arranger(area: Area, reserved: Boolean, minWidth: Float) = context.resources.displayMetrics.density.let { d ->
        Arranger(area.w, area.h, snap = SNAP_DP * d, breakThrough = BREAK_DP * d,
            minWidth = minOf(minWidth, area.w, area.h * 16f / 9f), reservedBoundary = reserved)
    }

    /** A finger (or two) came down on [tile] to move or resize it. */
    fun beginArrange(tile: Tile) {
        if (!arranging || tile !in tiles || tile.protectedCompositionHidden) return
        if (arrangeTileId != null) endArrange()
        arrangeTileId = tile.id
        arrangeMinimumWidth = minOf(Tile.MIN_WIDTH, tiles.minOf { it.w }).coerceAtLeast(1f)
        arrangeLastAnchor = null
        tile.layoutMotion?.cancel()
        tile.layoutMotion = null
        raise(tile)
        arrangeResizedVideo = false
        arrangeRaw = Box16(tile.x, tile.y, tile.w)
        arrangeOthers = tiles.filter { it !== tile }.map { other ->
            if (autoResize) { other.layoutMotion?.cancel(); other.layoutMotion = null }
            other to Box16(other.x, other.y, other.w)
        }
    }

    /**
     * Moves the tile by [dx], [dy] and resizes it by [dw] (from a pinch or the corner handle). Free
     * mode goes exactly where the finger says. Snap mode applies the [Arranger]'s rules.
     */
    fun arrangeBy(tile: Tile, dx: Float, dy: Float, dw: Float) {
        // A finger on the map moves the map only, whatever is under it.
        if (mapGrabbed || !arranging || arrangeTileId != tile.id || tile !in tiles ||
            !dx.isFinite() || !dy.isFinite() || !dw.isFinite()) return
        val raw = (arrangeRaw ?: Box16(tile.x, tile.y, tile.w)).let { it.copy(x = it.x + dx, y = it.y + dy, w = it.w + dw) }
        arrangeRaw = raw
        if (dw != 0f) arrangeResizedVideo = true
        if (autoResize && arrangeResizedVideo && (dw != 0f || dx != 0f || dy != 0f) &&
            canvasW > 0f && canvasH > 0f &&
            !laptopActive && focusTileId == null &&
            (protectedCompositionHost == null || singleDecoderSceneActive || protectedRollingSceneActive ||
                nativeComposedCast != null) && tiles.size in 2..MAX_SINGLE_DECODER_FEEDS &&
            tiles.all { it.hasLayoutSlot && !it.protectedCompositionHidden }) {
            val area = combinedOverlayPlan?.feeds ?: radioDockArea?.let {
                Area(0f, 0f, if (canvasW > canvasH) it.x else canvasW,
                    if (canvasW > canvasH) canvasH else it.y)
            } ?: Area(0f, 0f, canvasW, canvasH)
            val tower = towerSpot.takeIf { towerOpen && it.w > 0f && it.h > 0f }
                ?.let { Area(it.x, it.y, it.w, it.h) }
            // A logo tracker is an overlay, not a phantom dedicated video slot.
            // Use the current actual reserved map rectangle, never stale plan geometry.
            val dedicatedMap = currentReservedMap()
            val obstacles = listOfNotNull(tower, dedicatedMap, radioDockArea)
            val ordered = bigFirst()
            if (area.w <= 1f || area.h <= 1f) return
            val minimum = arrangeMinimumWidth
            val maxWidth = minOf(area.w, area.h * 16f / 9f).coerceAtLeast(1f)
            val w = raw.w.coerceIn(minOf(minimum, maxWidth), maxWidth)
            // Bound overshoot so reversing direction immediately works at a canvas edge.
            arrangeRaw = raw.copy(w = w)
            val anchored = Slot(raw.x.coerceIn(area.x, (area.x + area.w - w).coerceAtLeast(area.x)),
                raw.y.coerceIn(area.y, (area.y + area.h - w * 9f / 16f).coerceAtLeast(area.y)), w)
            val anchor = if (snapMode) {
                val snapped = arranger(area, true, minimum).snapResizeAnchor(
                    Box16(anchored.x - area.x, anchored.y - area.y, anchored.w), anchored.w,
                    arrangeOthers.map { (_, box) -> box.copy(x = box.x - area.x, y = box.y - area.y) })
                Slot(snapped.x + area.x, snapped.y + area.y, snapped.w)
            } else anchored
            // Repeated snap results need no solver or state publication.
            if (anchor == arrangeLastAnchor) { showChrome(); return }
            arrangeLastAnchor = anchor
            val targets = listOf(tile) + ordered.filter { it !== tile }
            val slots = AdaptiveFeedResize.solve(area, anchor, targets.size, tile === ordered.first(), obstacles, minimum)
            if (slots != null) {
                // Keep the anchor and main fixed, then preserve the nearest
                // secondary positions where possible as the row count changes.
                val fixed = if (tile === ordered.first()) 1 else 2
                for (index in 0 until fixed) targets[index].place(slots[index])
                val remaining = slots.drop(fixed).toMutableList()
                for (index in fixed until targets.size) {
                    val target = targets[index]
                    val nearest = remaining.indices.minByOrNull { j ->
                        val s = remaining[j]
                        val dx = s.x + s.w / 2 - target.x - target.w / 2
                        val dy = s.y + s.h / 2 - target.y - target.h / 2
                        dx * dx + dy * dy
                    } ?: continue
                    target.place(remaining.removeAt(nearest))
                }
            }
            if (slots == null) {
                // Retain the last valid layout and discard impossible drag overshoot.
                arrangeRaw = Box16(tile.x, tile.y, tile.w)
                arrangeLastAnchor = null
            }
            showChrome()
            return
        }
        // A move after an automatic pinch can change the next anchor's position.
        arrangeLastAnchor = null
        if (!snapMode || canvasW <= 0f) {
            tile.x = raw.x
            tile.y = raw.y
            if (dw != 0f) {
                tile.w = raw.w.coerceIn(minOf(Tile.MIN_WIDTH, tile.w), 4000f)
                tile.h = tile.w * 9f / 16f
            }
        } else {
            val reserved = combinedOverlayPlan?.feeds?.takeIf { towerOpen || mapReserve || layoutMode.isF1Style }
                ?: radioDockArea?.let { Area(0f, 0f, if (canvasW > canvasH) it.x else canvasW,
                    if (canvasW > canvasH) canvasH else it.y) }
            val area = reserved ?: Area(0f, 0f, canvasW, canvasH)
            fun local(box: Box16) = box.copy(x = box.x - area.x, y = box.y - area.y)
            fun place(target: Tile, box: Box16) = target.place(Slot(box.x + area.x, box.y + area.y, box.w))
            val minWidth = minOf(Tile.MIN_WIDTH, tile.w, arrangeOthers.minOfOrNull { it.second.w } ?: tile.w)
            val arranger = arranger(area, reserved != null, minWidth)
            val tower = towerSpot.takeIf { towerOpen && it.w > 0f && it.h > 0f }
                ?.let { Area(it.x, it.y, it.w, it.h) }
            val dedicatedMap = currentReservedMap()
            fun allowed(box: Box16): Boolean {
                val slot = Slot(box.x + area.x, box.y + area.y, box.w)
                return tower?.overlaps(slot) != true && dedicatedMap?.overlaps(slot) != true
            }
            if (dw != 0f) {
                val grown = arranger.resizeIndependent(local(Box16(tile.x, tile.y, tile.w)), raw.w,
                    tiles.filter { it !== tile }.map { local(Box16(it.x, it.y, it.w)) })
                if (allowed(grown)) place(tile, grown)
            }
            if (dx != 0f || dy != 0f) {
                val moved = arranger.move(local(raw.copy(w = tile.w)), tiles.filter { it !== tile }.map { local(Box16(it.x, it.y, it.w)) })
                if (allowed(moved)) place(tile, moved)
            }
        }
        showChrome()
    }

    fun endArrange(tileId: Int? = null) {
        val owner = arrangeTileId ?: return
        if (tileId != null && tileId != owner) return
        arrangeTileId = null
        arrangeRaw = null
        arrangeLastAnchor = null
        arrangeOthers = emptyList()
        if (towerColumnActive || tvLandscapeLayout) storeTowerPanel()
        handPlaced = true
        if (trackLogoAnchored && !arrangeResizedVideo) placeMapIfNeeded(canvasW, canvasH)
        arrangeResizedVideo = false
        saveWatch()
    }

    fun nudgeMapOffset(stepMs: Long) {
        invalidateReplayPreviewWork()
        mapOffsetMs += stepMs
        prefs.edit().putLong(PREF_MAP_OFFSET, mapOffsetMs).apply()
    }

    fun togglePin(tile: Tile) {
        tile.pinned = !tile.pinned
    }

    private var canvasW = 0f
    private var canvasH = 0f

    /**
     * Each screen shape's hand-placed arrangement (by the way up and the screen's size), kept on
     * leaving it so that coming back puts the feeds where they were: tile id to x, y, w as
     * fractions of the screen.
     */
    private val arrangements = mutableMapOf<String, Map<Int, FloatArray>>()

    private fun screenKey(w: Float, h: Float) = (if (w > h) "L" else "P") + (minOf(w, h) / 200f).toInt()

    /**
     * Folding, unfolding or turning the phone: lay the feeds out again for the new screen, or put
     * back how they were last arranged on a screen this shape. The inner screen is nearly square,
     * so turning it changes its size by under 4%; it counts all the same (before 0.42 it only
     * nudged the feeds and they ended up overlapping). Smaller changes (system bars, a window
     * resize) only pull tiles back on screen.
     */
    fun onCanvasResized(width: Float, height: Float) {
        if (!Layouts.validCanvas(width, height) || width == canvasW && height == canvasH) return
        endArrange()
        val turned = canvasW > 0f && (canvasW > canvasH) != (width > height)
        val refit = canvasW > 0f && (turned || abs(width - canvasW) > canvasW * 0.1f || abs(height - canvasH) > canvasH * 0.1f)
        if (refit && handPlaced && tiles.isNotEmpty() && focusTileId == null && !laptopActive) {
            arrangements[screenKey(canvasW, canvasH)] =
                tiles.associate { it.id to floatArrayOf(it.x / canvasW, it.y / canvasH, it.w / canvasW) }
        }
        if (refit && mapPanel.placed) {
            // The map keeps its place relative to the screen.
            mapPanel.x *= width / canvasW
            mapPanel.y *= height / canvasH
            mapPanel.w *= width / canvasW
            mapPanel.h *= height / canvasH
        }
        if (turned) {
            towerSpot.place(Area(-1f, -1f, -1f, -1f))
            towerExpandedForMapMove = false
        } else if (refit && towerSpot.w > 0f && towerSpot.h > 0f) {
            towerSpot.place(Area(towerSpot.x * width / canvasW, towerSpot.y * height / canvasH,
                towerSpot.w * width / canvasW, towerSpot.h * height / canvasH))
        }
        canvasW = width
        canvasH = height
        keepMapOnScreen()
        if ((layoutMode == LayoutMode.TV || layoutMode.isF1Style || radioDocked) && !laptopActive) {
            handPlaced = false
            layoutRequest++
            return
        }
        if (!refit) {
            if (automaticSingleFeedLayout) layoutRequest++
            else keepOnScreen(width, height)
            return
        }
        // Back on a screen shape these same feeds were arranged on by hand: put them back.
        val back = arrangements[screenKey(width, height)]
            ?.takeIf { saved -> saved.size == tiles.size && tiles.all { it.id in saved } }
        if (back != null && focusTileId == null && !laptopActive) {
            tiles.forEach { t ->
                val b = back.getValue(t.id)
                t.place(Slot(b[0] * width, b[1] * height, b[2] * width))
            }
            handPlaced = true
        } else {
            handPlaced = false
            layoutRequest++
        }
    }

    /**
     * Back from the pop-out with every feed bunched in a corner, however that came about: they were
     * laid out for its small window, so they get a fresh fit. Any real layout reaches further.
     */
    fun refitIfShrunk() {
        if (tiles.isEmpty() || canvasW <= 0f || arranging || laptopActive || focusTileId != null ||
            tiles.size == 1 && !automaticSingleFeedLayout) return
        val reach = SHRUNK_REACH
        if (tiles.maxOf { it.x + it.w } < canvasW * reach && tiles.maxOf { it.y + it.h } < canvasH * reach) {
            arrangements.remove(screenKey(canvasW, canvasH))
            handPlaced = false
            layoutRequest++
        }
    }

    /** Pulls tiles back so each one is at least partly on screen. */
    fun keepOnScreen(width: Float, height: Float) {
        // Feeds tucked away behind a full-screen one stay tucked away.
        tiles.filter { if (laptopActive) it.id == bigTileId else focusTileId == null || it.id == focusTileId }.forEach { tile ->
            if (tile.w > width) tile.resize(width)
            tile.x = tile.x.coerceIn(-tile.w / 2, width - tile.w / 2)
            tile.y = tile.y.coerceIn(0f, height - tile.h / 2)
        }
    }

    fun raise(tile: Tile) {
        topZ += 1f
        tile.z = topZ
    }

    /** Moves the audio to [tile]. Choosing a feed to listen to also ends Mute all. */
    fun setAudio(tile: Tile, byUser: Boolean = false) {
        // A retired tile-menu callback cannot mute every surviving feed or
        // cancel the current commentary preparation.
        val stillOwned=tile in tiles
        val owner=singleDecoderScenePlayer
        val exactPending=stillOwned&&owner!=null&&archiveAudioSelectionJob?.isActive==true&&(!byUser||!mutedAll)&&
            pendingArchiveAudioIntent?.matches(owner,owner.archiveSceneSession,tile,tile.feed.sourceStream.profileLabel,byUser,
                bakedCastSession,castRelay,nativeComposedCast)==true
        controls.dispatch(2,flags=(if(stillOwned)1 else 0) or (if(exactPending)2 else 0),
            fallback={ PlaybackControlEffectPolicy.audio(stillOwned,exactPending) }) {
            applyAudioChoice(tile,byUser)
        }
    }

    private fun applyAudioChoice(tile:Tile, byUser:Boolean) {
        archiveAudioSelectionJob?.cancel()
        archiveAudioSelectionJob = null
        pendingArchiveAudioIntent=null
        if (byUser) mutedAll = false
        nativeComposedCast?.let { session ->
            tiles.forEach { it.audible = it === tile }
            applyCaptionPreference()
            if (!castSceneConfirmed || castBusy) return
            val index = session.selectAudio(tile.feed.sourceStream.profileLabel)
            if (index != null && localLoadId.isNotEmpty()) {
                remoteCaptionTracks = emptyList()
                localConnection?.send(app.grandvisor.cast.local.FcastProtocol.UI_CONTROL,
                    app.grandvisor.cast.local.NativeAudioControl.command(localLoadId, index))
                localConnection?.send(app.grandvisor.cast.local.FcastProtocol.SET_VOLUME,
                    JSONObject().put("volume", if (mutedAll) 0 else 1))
            } else prepareNativeComposedCast(tiles.toList())
            return
        }
        castRelay?.let { relay ->
            val label = tile.feed.sourceStream.profileLabel
            val selected = tiles.map { it.feed.sourceStream.profileLabel }
            if (selected.size == relay.session.sourceLabels.size && selected.toSet() == relay.session.sourceLabels.toSet()) {
                if (label !in relay.session.audioUris) {
                    message = "This audio feed is unavailable on the TV."
                    return
                }
                tiles.forEach { it.audible = it === tile }
                applyCaptionPreference()
                if (label != relay.programmeLabel) prepareFullSceneCast(true)
                return
            }
            // Removing the audible feed requires a new relay for the new feed set.
            castStatus = "Updating selected feeds and audio on the TV…"
        }
        if (castPlaybackHandedOff) {
            if (byUser) mutedAll = false
            tiles.forEach { it.audible = it === tile }
            applyCaptionPreference()
            return
        }
        if (singleDecoderSceneActive) {
            val owner = protectedCompositionHost?.feed ?: return
            val label = tile.feed.sourceStream.profileLabel
            val session = bakedCastSession
            val restartBaked = session != null && label != session.programmeLabel
            if (restartBaked && label !in owner.archiveSceneSession?.audioUris.orEmpty()) {
                message = "This commentary is unavailable for clear Cast."
                return
            }
            if (deferArchiveAudioSelection(owner, tile, byUser)) return
            if (restartBaked) releaseCastRelay()
            val priorAtlas=owner.installedArchiveAtlas
            if (!owner.selectArchiveAudio(label)) {
                message = "This audio feed is unavailable in the current composition."
                return
            }
            if (owner.installedArchiveAtlas!=null && owner.installedArchiveAtlas!==priorAtlas &&
                tiles.map { it.feed.sourceStream.profileLabel }==owner.archiveSceneLabels) {
                bindInstalledClearScene(owner,tiles.toList())
                layoutRequest++
            }
            if (byUser) mutedAll = false
            applyComposedProgramme(tiles,tile,owner,!mutedAll && !castingActive && bakedCastSession == null,
                select = { source,selected -> source.audible=selected },
                feed = { it.feed }, setAudible = { feed,enabled -> feed.setAudible(enabled) })
            applyCaptionPreference()
            if (restartBaked) playbackWork.scheduleCastRestart(scope) {
                if (singleDecoderScenePlayer === owner && !castingActive) prepareFullSceneCast(false)
            }
            return
        }
        // A protected video-only atlas cannot supply the commentary of
        // the tile whose original source it replaced. Restore that authorized
        // programme and choose a different video host; never select silence.
        if(protectedRollingSceneActive&&tile===protectedCompositionHost&&!castingActive&&!castBusy){
            val selected=tiles.toList()
            stopProtectedCompositionPresentation(keepSourceVideoDisabled=true)
            tiles.forEach {
                it.audible=it===tile
                it.feed.setAudible(it.audible&&!mutedAll)
            }
            resumeLocalSingleFallback(selected,tile)
            startArchiveSingleDecoderComposition(tile.contentId)
            return
        }
        if (byUser) mutedAll = false
        if (directAvcRoute() && !tile.audible) {
            val position = avcProgramme().feed.player.currentPosition
            tile.feed.playerOrNull?.seekTo(position)
        }
        tiles.forEach {
            it.audible = it === tile
            it.feed.setAudible(it.audible && !mutedAll && !castingActive)
        }
        if (directAvcRoute()) applyVideoBudget()
        applyCaptionPreference()
    }

    /** Only a requested alternate waits for its own validation; a superseded
     * request must not reset a different player or revive a retired cast. */
    private fun deferArchiveAudioSelection(owner: FeedPlayer, tile: Tile, byUser: Boolean): Boolean {
        val archive = owner.archiveSceneSession ?: return false
        val label = tile.feed.sourceStream.profileLabel
        if (!archive.programmePending(label)) return false
        val baked = bakedCastSession
        val relay = castRelay
        val nativeCast = nativeComposedCast
        if(archiveAudioSelectionJob?.isActive==true&&pendingArchiveAudioIntent?.matches(owner,archive,tile,label,byUser,baked,relay,nativeCast)==true)return true
        archiveAudioSelectionJob?.cancel()
        val intent=PendingArchiveAudioIntent(owner,archive,tile,label,byUser,baked,relay,nativeCast)
        val receipt=selectionTransitions.reservePlaybackEffect(SelectionTransitionCoordinator.DelayedEffect.COMMENTARY)
        val notice = "Preparing selected commentary…"
        message = notice
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                archive.awaitProgramme(label)
                ensureActive()
                if (archiveAudioSelectionJob===coroutineContext[Job]&&pendingArchiveAudioIntent===intent&&
                    tile in tiles && tile.feed.sourceStream.profileLabel==label && singleDecoderScenePlayer === owner && owner.archiveSceneSession === archive &&
                    !castPlaybackHandedOff && bakedCastSession === baked && castRelay === relay && nativeComposedCast === nativeCast &&
                    selectionTransitions.claimEffect(receipt)) {
                    archiveAudioSelectionJob = null
                    pendingArchiveAudioIntent=null
                    if (message == notice) message = null
                    // The user tap already applied unmute. A later explicit
                    // mute while validation was pending must remain in force.
                    setAudio(tile, byUser=false)
                }
            } finally {
                if (archiveAudioSelectionJob === coroutineContext[Job]) {
                    archiveAudioSelectionJob = null
                    pendingArchiveAudioIntent=null
                    if (message == notice) message = null
                }
            }
        }
        pendingArchiveAudioIntent=intent
        archiveAudioSelectionJob = job
        job.start()
        return true
    }

    /** Silences every feed, keeping track of which one had the audio for when it's turned back on. */
    fun toggleMuteAll() {
        mutedAll = !mutedAll
        if (castingActive) {
            if (localChosen) localConnection?.send(app.grandvisor.cast.local.FcastProtocol.SET_VOLUME, JSONObject().put("volume", if (mutedAll) 0 else 1))
            else ownedGoogleRemoteClient()?.setStreamMute(mutedAll)
        }
        if (directAvcRoute()) avcProgramme().feed.player.volume = if (mutedAll) 0f else 1f
        else if (bakedCastSession != null) singleDecoderScenePlayer?.player?.volume =
            0f
        else if (nativeArchiveTiles.isNotEmpty()) protectedCompositionHost?.feed?.setAudible(!mutedAll && !castingActive)
        else tiles.forEach { it.feed.setAudible(it.audible && !mutedAll && !castingActive) }
        showChrome()
    }

    /**
     * Double-tap: the tile trades places with the biggest one. The audio stays where it was,
     * normally the main broadcast; the tile offers its own audio for a few seconds instead.
     */
    /**
     * On a narrow screen (the cover screen, where feeds stack), a double-tap fills the screen
     * with that feed and tucks the rest away (still playing); double-tap again to bring them
     * back. On the wide screen it swaps the feed into the big spot.
     */
    fun doubleTap(tile: Tile) {
        when {
            // Laptop mode shows one feed: a double-tap on an onboard goes back to the broadcast.
            // (Swapping would trade places with a feed waiting off screen and leave the top black.)
            laptopActive -> if (laptopReturnChannel != null) returnToBroadcast()
            focusTileId != null -> {
                focusTileId = null
                layoutRequest++
            }
            compactCanvas && tiles.size > 1 -> {
                focusTileId = tile.id
                layoutRequest++
            }
            else -> swapIntoBig(tile)
        }
    }

    // Laptop mode: the phone half-open with the hinge across, the stream above it and timing below.

    /** Where the hinge runs across the screen (top, bottom), while half-open like a laptop. */
    var hinge by mutableStateOf<Pair<Float, Float>?>(null)
        private set
    /** Laptop mode is wanted when the phone is in that position. Off until asked. */
    var laptopEnabled by mutableStateOf(prefs.getBoolean(PREF_LAPTOP, false))
        private set
    /** The one-time question, showing. */
    var laptopPromptOpen by mutableStateOf(false)
        private set

    /** Laptop mode is on screen now. */
    val laptopActive get() = laptopEnabled && hinge != null && tiles.isNotEmpty()

    /** Onboards have no clock of their own; the main feed and International carry F1's graphics. */
    val countdownOverScreen get() = !laptopActive &&
        tiles.none { (focusTileId == null || it.id == focusTileId) && it.channel.hasBroadcastGraphics }

    /** From the activity: the fold's posture changed. */
    fun updatePosture(newHinge: Pair<Float, Float>?) {
        val was = laptopActive
        hinge = newHinge
        // The first time the phone is held like a laptop while watching, ask.
        if (newHinge != null && tiles.isNotEmpty() && !prefs.getBoolean(PREF_LAPTOP_ASKED, false)) laptopPromptOpen = true
        if (laptopActive != was) {
            // Fold and hinge news arrive apart, so laptop mode may look active on a screen that
            // isn't its own. Going into it puts its map back where it was last left.
            if (laptopActive) laptopMapPanel.placed = false
            relayoutGliding()
        }
    }

    fun answerLaptopPrompt(use: Boolean) {
        laptopPromptOpen = false
        prefs.edit().putBoolean(PREF_LAPTOP_ASKED, true).apply()
        chooseLaptop(use)
    }

    fun chooseLaptop(on: Boolean) {
        val was = laptopActive
        laptopEnabled = on
        prefs.edit().putBoolean(PREF_LAPTOP, on).apply()
        if (laptopActive != was) relayoutGliding()
    }

    /** The feed in the big spot (up top in laptop mode), for highlighting it elsewhere. */
    val bigTileIdForUi get() = bigTileId

    /** The next layout moves feeds along the app's curve instead of jumping them. */
    private var glideNextLayout = false

    private fun relayoutGliding() {
        glideNextLayout = true
        layoutRequest++
    }

    /** Puts a feed in its slot: straight there, or gliding when the layout asked to. */
    private fun settle(tile: Tile, slot: Slot) {
        if (glideNextLayout) glide(tile, slot) else tile.place(slot)
    }

    /** In laptop mode, puts [tile] in the one spot above the hinge. */
    private fun putOnTop(tile: Tile) {
        if (bigTileId != tile.id) previousTopId = bigTileId
        bigTileId = tile.id
        layoutRequest++
        // Its picture back now, not at the next half-second check.
        applyVideoBudget()
    }

    /** In laptop mode, the broadcast (F1 Live, International...) that was up top before an onboard. */
    var laptopReturn by mutableStateOf<Pair<Int, Channel>?>(null)
        private set

    /** Notes the broadcast on top, once, as an onboard is about to replace it. */
    private fun rememberBroadcast() {
        val top = tiles.firstOrNull { it.id == bigTileId } ?: return
        if (top.channel.racingNumber == null) laptopReturn = top.id to top.channel
    }

    /**
     * The broadcast to go back to while an onboard is up top: the one it replaced, else (a session
     * resumed on an onboard) a broadcast feed waiting below, else the session's main feed.
     */
    private fun broadcastBehind(): Pair<Int, Channel>? {
        val top = tiles.firstOrNull { it.id == bigTileId }?.takeIf { laptopActive && it.channel.racingNumber != null } ?: return null
        laptopReturn?.let { return it }
        tiles.filter { it.channel.racingNumber == null }.sortedByDescending { it.audible }.firstOrNull()?.let { return it.id to it.channel }
        val main = channelsByContent[top.contentId]?.let { list -> list.firstOrNull { it.isDefault } ?: list.firstOrNull { it.racingNumber == null } }
        return main?.let { top.id to it }
    }

    /** The broadcast to offer going back to: only while an onboard is up top. */
    val laptopReturnChannel: Channel?
        get() = broadcastBehind()?.second

    /**
     * Back to the broadcast that was up top: its feed if it's still playing below, else the top
     * feed switches back to it.
     */
    fun returnToBroadcast() {
        val (tileId, channel) = broadcastBehind() ?: return
        laptopReturn = null
        val waiting = tiles.firstOrNull { it.id == tileId && it.channel == channel } ?: tiles.firstOrNull { it.channel == channel }
        if (waiting != null) putOnTop(waiting)
        else tiles.firstOrNull { it.id == bigTileId }?.let { switchFeed(it, channel) }
    }

    // Reminders asked for from home's Notify me: the calendar opens with its reminder settings up.
    private var remindersAsked = false

    fun openReminders() {
        remindersAsked = true
        open(Screen.Calendar)
    }

    /** True once after [openReminders]. */
    fun takeRemindersRequest(): Boolean = remindersAsked.also { remindersAsked = false }

    /** The feed filling a narrow screen after a double-tap, if any. */
    var focusTileId by mutableStateOf<Int?>(null)
        private set

    /**
     * A phone-sized screen (shorter side under 600dp): the cover screen, upright or sideways. The
     * inner screen is far bigger either way.
     */
    private val compactCanvas get() =
        canvasW > 0f && minOf(canvasW, canvasH) / context.resources.displayMetrics.density < COMPACT_DP

    fun swapIntoBig(tile: Tile) {
        val big = tiles.maxByOrNull { it.w } ?: return
        if (big === tile) return
        val tileSlot = Slot(tile.x, tile.y, tile.w)
        val bigSlot = Slot(big.x, big.y, big.w)
        glide(tile, bigSlot)
        glide(big, tileSlot)
        bigTileId = tile.id
        if (trackLogoAnchored) placeLogoMap(bigSlot)
        handPlaced = true
        raise(tile)
        if (!tile.audible) {
            audioHint = tile
            audioHintCount++
        }
    }

    fun dismissAudioHint() {
        audioHint = null
    }

    // Driver of the Day: a note near the end of a live Grand Prix.

    /** The note, showing. Once per race, and never with the setting off. */
    var votePromptOpen by mutableStateOf(false)
        private set
    /** The first note ever also offers to turn them off, without a trip to Settings. */
    var votePromptFirst by mutableStateOf(false)
        private set

    /** On each live update: 6 laps to go, or the race just finished, in a Grand Prix watched live. */
    private fun offerVote(contentId: Long, live: SessionTiming) {
        if (!settings.votePrompt || votePromptOpen || !live.isGrandPrix) return
        if (prefs.getLong(PREF_VOTE_ASKED, 0L) == contentId) return
        val lap = live.currentLap ?: return
        val total = live.totalLaps ?: return
        val finished = live.finishedUtc
        // Laps to go as the lap board counts them: the lap under way is one of them.
        if (finished == null && (lap <= 0 || total - lap + 1 > VOTE_LAPS_LEFT)) return
        // Joined long after the flag: the vote has closed.
        if (finished != null && System.currentTimeMillis() - finished > VOTE_OPEN_AFTER_MS) return
        votePromptFirst = !prefs.getBoolean(PREF_VOTE_SEEN, false)
        prefs.edit().putLong(PREF_VOTE_ASKED, contentId).putBoolean(PREF_VOTE_SEEN, true).apply()
        votePromptOpen = true
    }

    /**
     * Opens F1's vote as a Chrome sheet over part of the screen (up from the bottom, or down the
     * side when unfolded), so the race plays on behind it without leaving the app. A browser that
     * can't do sheets opens it full screen. Popping the race out and then opening the page, as
     * 0.57 did, got the app flagged by Play Protect.
     */
    fun vote(activity: android.app.Activity) {
        votePromptOpen = false
        val screen = activity.resources.displayMetrics
        val sheet = CustomTabsIntent.Builder()
            .setInitialActivityHeightPx((screen.heightPixels * VOTE_SHEET_HEIGHT).toInt(), CustomTabsIntent.ACTIVITY_HEIGHT_ADJUSTABLE)
            .setInitialActivityWidthPx((screen.widthPixels * VOTE_SHEET_WIDTH).toInt())
            .setShowTitle(true)
            .build()
        sheet.intent.data = Uri.parse(VOTE_URL)
        // Chrome only makes a sheet of a tab launched for a result; there's no result to read.
        @Suppress("DEPRECATION")
        runCatching {
            activity.startActivityForResult(sheet.intent, VOTE_REQUEST)
            voteSheetOpen = true
        }.onFailure {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(VOTE_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /** F1's vote is open as a sheet over the app; on a narrow screen the feeds move up clear of it. */
    var voteSheetOpen by mutableStateOf(false)
        private set

    fun onResumed() {
        voteSheetOpen = false
    }

    fun dismissVotePrompt(forGood: Boolean = false) {
        votePromptOpen = false
        if (forGood) settings.updateVotePrompt(false)
    }

    // Pop-out (picture-in-picture) when leaving the app while watching.

    var inPip by mutableStateOf(false)
        private set

    /** Pop out only from the viewer itself, not from browsing or an open sheet. */
    val canPip get() = !castControllerOnly && !externalDisplayRequested && tiles.isNotEmpty() && !browsing && picker == null

    /** The feed the pop-out shows: the big tile in main + strip, else the top-left one. */
    fun pipTile(): Tile? =
        if (layoutMode == LayoutMode.FEATURED) tiles.firstOrNull { it.id == bigTileId } ?: tiles.maxByOrNull { it.w }
        else tiles.minWithOrNull(compareBy<Tile>({ it.y }, { it.x }))

    /**
     * In the pop-out only the shown feed and the one with the audio keep playing; the rest pause
     * to save battery, and the sync loop catches them up on return.
     */
    fun setPip(on: Boolean) {
        inPip = on
        if (castPlaybackHandedOff) return
        val shown = pipTile()
        val finiteHost = singleDecoderScenePlayer
        val rollingHost = protectedRollingScenePlayer
        tiles.forEach { tile ->
            val feed = tile.feed
            // PIP crops the installed composed picture, not an independent
            // source decoder. Keep its actual decoder and programme moving.
            when {
                finiteHost != null -> if (feed === finiteHost) feed.playerOrNull?.playWhenReady = playing
                rollingHost != null -> feed.playerOrNull?.playWhenReady = playing &&
                    (feed === rollingHost || tile.audible || !on)
                else -> feed.playerOrNull?.playWhenReady = playing && (!on || tile === shown || tile.audible)
            }
        }
        if (!on) showChrome()
    }

    /** Leaving the app without a pop-out (or closing the pop-out) pauses everything. */
    fun pauseForBackground() {
        if (retainForCast() || localChosen && localConnection != null || externalDisplayActive || externalDisplayRequested && android.os.SystemClock.elapsedRealtime() < externalRequestDeadline) { saveWatch(); flushWatchPreferences(); return }
        playbackWork.cancelOffer()
        if (radioPlaying != null) stopRadio()
        saveWatch()
        flushWatchPreferences()
        if (tiles.isNotEmpty() && playing) togglePlay()
    }

    /** Moves a tile to a new place and size along the app's one easing curve. */
    private fun glide(tile: Tile, to: Slot) {
        val from = Slot(tile.x, tile.y, tile.w)
        // animate() needs the display's frame clock, which only Compose's UI dispatcher carries;
        // the plain lifecycle scope has none and crashed the double-tap swap in 0.9 and 0.10.
        tile.layoutMotion?.cancel()
        tile.layoutMotion = scope.launch(AndroidUiDispatcher.Main) {
            animate(0f, 1f, animationSpec = tween(Motion.SCREEN_MS, easing = EaseOut)) { f, _ ->
                tile.x = from.x + (to.x - from.x) * f
                tile.y = from.y + (to.y - from.y) * f
                tile.w = (from.w + (to.w - from.w) * f).coerceAtLeast(1f)
                tile.h = tile.w * 9f / 16f
            }
            tile.hasLayoutSlot = true
        }
    }

    fun remove(tile: Tile) {
        removeTileAction(tile, false)
    }

    internal fun benchmarkRemoveTile(tile:Tile) {
        check(PlanRProductionBenchmark.runningPickerReplay && !tile.audible && tile in tiles)
        removeTileAction(tile,true)
    }

    private fun removeTileAction(tile:Tile, scripted:Boolean, origin:String = "TILE_HANDLER") {
        if (tile !in tiles) return
        val input = if (DiagnosticLogs.recording) PlanA31InputReceipt(null,System.nanoTime(),
            if (scripted) "APP_SCRIPTED_TILE_HANDLER" else origin) else null
        val actionTrace = traceSelection(tile.contentId, tiles.filter { it !== tile && it.contentId == tile.contentId }.map { it.channel }, "REMOVE_TILE",input)
        removeSelected(tile, actionTrace)
        if (actionTrace != null && selectionTrace === actionTrace && tile !in tiles)
            selectionFeedbackTrace = actionTrace
    }

    private fun removeSelected(tile: Tile, actionTrace:SelectionPresentationTrace? = null) {
        if (tile !in tiles) return
        prioritizeCameraEdit(tile.contentId)
        if (hideDuringExpansion(tile.contentId,listOf(tile)) ||
            projectFiniteArchiveSelection(tile.contentId, listOf(tile))!=null) return
        val survivor = tiles.singleOrNull { it !== tile }
        // While a splice is armed, canRetainFiniteHost deliberately refuses
        // immediate teardown. Queue the removal behind the same fence as the picker.
        val decoderChanging = !castPlaybackHandedOff && !castingActive && !externalDisplayActive &&
            (protectedRollingScenePlayer ?: singleDecoderScenePlayer)?.let {
                it.activeVideoDecoderCount != 1 || observedActiveVideoDecoders != 1
            } == true
        // On a stable adaptive archive, removing a silent auxiliary needs no
        // direct-player preparation. Keep the audible host and retire the old
        // media through removeCommitted's normal adaptive composition path.
        val retainedPair = survivor != null && survivor.audible && survivor === protectedCompositionHost &&
            !isTclG09() && !inPip && !isLive && !busy && !archiveCompositionStarting &&
            !benchmarkSeekPending && !arranging && !handPlaced && !laptopActive &&
            focusTileId == null && activeNamedLayoutId == null && pendingNamedLayout == null &&
            layoutMode in listOf(LayoutMode.GRID,LayoutMode.FEATURED,LayoutMode.TV) &&
            survivor.feed.archiveVideoGraph?.adaptiveVideoEligible == true &&
            survivor.feed.installedArchiveAtlas?.let(::selectionMatchesInstalledAtlas) == true &&
            runningClearProgramme(tile.contentId) === survivor.feed &&
            canRetainFiniteHost(tile.contentId,listOf(survivor.feed.sourceStream),tile)
        if (((cameraPublication != null || compositionHandoffOwner != null ||
                compositionReleaseGateOwner != null || composedSourceAwaitingFrame ||
                composedArchiveFillingBuffer || decoderChanging) && tiles.size > 1) ||
            ((tile === protectedCompositionHost || tile === protectedCompositionAudioMaster) &&
                protectedRollingSceneActive && tiles.size >= 3 && !isLive) ||
            (!retainedPair && survivor != null && canStageDirectSurvivor(survivor)) ||
            (tiles.any { it !== tile && deferredSourceScopes.containsKey(it.feed) } &&
            !canRetainFiniteHost(tile.contentId,tiles.filter{it!==tile}.map{it.feed.sourceStream},tile))) {
            applyPickedFeedBatch(tile.contentId, listOf(tile), emptyList(), fromStart = false, actionTrace = actionTrace)
        } else removeCommitted(tile, actionTrace)
    }

    private fun removeCommitted(tile:Tile,actionTrace:SelectionPresentationTrace?,preparedSurvivor:Pair<Tile,FeedPlayer>?=null,cancelOffer:Boolean=true){
        if(tile !in tiles)return
        val transition=beginCameraSelection(currentInstalledSceneBinding(),BatchSelectionIntent(listOf(tile.id),emptyList()))
        if (!selectionTransitions.isPending(transition)) return
        try {
            endArrange()
            if(cancelOffer)playbackWork.cancelOffer()
            // Even a failed/finished preflight with no active job can have a terminal
            // diagnostic. Removing a feed changes ownership unconditionally.
            invalidateCompositionDiagnostic()
            playbackWork.cancelRetry()
            // A preflight also owns the selected set, before a composed host exists. Cancel it
            // when a feed is removed so it cannot hand off a released player afterwards.
            val keepFiniteHost=canRetainFiniteHost(tile.contentId,
                tiles.filter{it!==tile}.map{it.feed.sourceStream},tile)
            if(keepFiniteHost){
                playbackWork.cancelCapture()
                nativeArchiveTiles=nativeArchiveTiles.filter{it!==tile}
            }else if (protectedCompositionHost != null || archiveCompositionStarting || playbackWork.captureJob != null)
                stopProtectedCompositionPresentation(keepSourceVideoDisabled = settings.decoderMode == DecoderMode.SINGLE,
                    restoreOnly=tiles.filter{it!==tile&&it!==preparedSurvivor?.first}.toSet())
            if (audioHint === tile) audioHint = null
            if (targetTile === tile) targetTile = null
            tileMenu = null
            tile.layoutMotion?.cancel()
            tile.feed.release()
            tiles.remove(tile)
            // Only after the old video owner is retired may a prepared ordinary
            // programme replace its parked source and receive the video role.
            preparedSurvivor?.let{(survivor,prepared)->
                check(survivor in tiles)
                survivor.feed.release()
                survivor.feed=prepared
            }
            selectionTransitions.accept(transition)
            if (tiles.isEmpty()) {
                stopAll()
                return
            }
            if (tiles.size == 1 || focusTileId == tile.id) focusTileId = null
            if (tile.audible||preparedSurvivor!=null) setAudio(tiles.first())
            if (bigTileId == tile.id) bigTileId = null
            leaderTile()?.contentId?.takeIf { it != timingContentId }?.let(::loadTiming)
            // The rest close up to fill the space.
            handPlaced = false
            requestFeedSelectionLayout(removedFeeds = true)
            if (settings.decoderMode == DecoderMode.SINGLE && tiles.all { it.contentId == tile.contentId })
                decoderMode = playbackDecoderPreference
            if (decoderMode == DecoderMode.SINGLE && (tiles.size >= 2 ||
                    keepFiniteHost && singleDecoderScenePlayer?.archiveVideoGraph?.adaptiveVideoEligible == true))
                startArchiveSingleDecoderComposition(tile.contentId, actionTrace = actionTrace, preserveProgrammeOnSelection = true)
            else {
                singleDecoderFailure = null
                tiles.forEach {
                    it.feed.clearProtectedCompositionVideoRole()
                    it.feed.playerOrNull?.playWhenReady = playing&&!castPlaybackHandedOff
                }
                applyVideoBudget()
                val remaining = tiles.singleOrNull()
                if (isTclG09() && remaining != null && remaining.feed.sourceStream.playerType == "player_tm" &&
                    !castingActive&&!castBusy&&!castPlaybackHandedOff) {
                    val previous = remaining.feed
                    val channel=remaining.channel
                    val ticket = playOfferEpoch.ticket()
                    val owner = api
                    scope.launch {
                        try {
                            playOfferMutex.withLock {
                                fun stillSingle() = tiles.singleOrNull() === remaining && remaining.feed === previous &&
                                    remaining.channel==channel&&!castingActive&&!castBusy&&!castPlaybackHandedOff
                                if (!stillSingle() || !playOfferEpoch.owns(ticket) || api !== owner ||
                                    auth != AuthState.SIGNED_IN) return@withLock
                                val network = DefaultNetworkEpoch.snapshot()
                                val stream = owner.contentPlay(remaining.contentId, channel.channelId)
                                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                if (stillSingle() && playOfferEpoch.owns(ticket) && api === owner &&
                                    auth == AuthState.SIGNED_IN &&
                                    !PlayOfferEpoch.networkSuperseded(network, DefaultNetworkEpoch.snapshot())) {
                                    sessions.remove(remaining.contentId)
                                    replaceTvFeed(remaining, stream)
                                    applyVideoBudget()
                                }
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            android.util.Log.w("PitwallVideo", "Single-channel offer unavailable after removing a feed: ${error.javaClass.simpleName}")
                        }
                    }
                }
            }
        } finally { selectionTransitions.cancel(transition) }
    }

    private val finiteArchiveMetadataReuse = app.grandvisor.tiled.FiniteArchiveMetadataReuse(
        nativeContext=context.applicationContext, ordinaryIndexOwner={ ordinaryArchiveEpoch }, replaySnapshots=true)
    internal fun requestViewerExit(source: CampaignExit.Source) {
        if (PlanRBenchmarkRequest.running && PlanRProductionBenchmark.interceptViewerExit(context, source)) return
        stopAll()
    }

    fun stopAll() = stopAllInternal(cancelOffer = true)

    private fun stopAllInternal(cancelOffer: Boolean) {
        cameraUndoJob?.cancel()
        cameraUndoJob = null
        // End the seek and selection on their original handle before platform
        // effects can fail, cancel jobs or change the route under the reducer.
        try {
            cancelControlSeek()
        } finally {
            playbackWork.pendingSeek.setObserver(null)
            selectionTransitions.retireSession()
            rustSelectionShadowEnabled=false
            rustSelectionCandidateEnabled=false
        }
        rollingRouteHint.clear()
        previousAvcInventory = null
        avcDeclined = emptyList()
        ordinaryAvcArchive = null
        finishSelectionTrace("PLAYBACK_STOPPED")
        lastCompositionFailure = null
        lastPlaybackActionError = null
        cancelPickerWarmup()
        finiteArchiveMetadataReuse.clear()
        if (cancelOffer) playbackWork.cancelOffer()
        invalidatePlayOffers()
        stopExternalDisplay()
        clearExternalDisplayRequest()
        playbackWork.cancelRetry()
        singleDecoderFailure = null
        // Save the receiver clock before the casting/local-host ownership is cleared.
        saveWatch()
        flushWatchPreferences()
        stopCasting(false)
        stopProtectedCompositionPresentation(restorePlayer = false)
        votePromptOpen = false
        nextLive = null
        liveAtStart = null
        // stopProtectedCompositionPresentation already revoked exact local
        // composition owners and queued their drain. Never wait on HEVC here.
        HevcFeedProfileCapture.clearTileTestSelection()
        // Invalidate the timing generation before potentially slow platform retirement.
        timingWork.close()
        timing = null
        radioDockArea = null
        combinedOverlayPlan = null
        retirePlaybackOwners(tiles.map { it.feed }, { it.release() }) { error ->
            android.util.Log.w("PitwallPlayback", "TERMINAL_FEED_RELEASE_FAILED type=${error.javaClass.simpleName}")
        }
        tiles.clear()
        decoderMode = settings.decoderMode
        browsing = false
        tileMenu = null
        targetTile = null
        helpOpen = false
        helpAnchors.clear()
        audioSheetOpen = false
        mapSheetOpen = false
        layoutSheetOpen = false
        arranging = false
        mutedAll = false
        playing = true
        retireRadioPlayer()
        radioPlaying = null
        mapStatus = null
    }

    // Chrome: the controls fade away while watching and come back on touch.

    fun showChrome() {
        chromeVisible = true
        chromeTouch++
    }

    fun toggleChrome() {
        if (castControllerOnly) { showChrome(); return }
        if (chromeVisible) chromeVisible = false else showChrome()
    }

    /** On a TV there's no touch: no dragging feeds around, and Back steps the controls away first. */
    // Match the same Leanback detection used by the focus-ring and remote controls. Some TV
    // launchers report NORMAL from UiModeManager even though the device exposes the TV feature.
    val isTv = isTvDevice(context)
    /** Whether something in the viewer has the remote's focus; arrows then move between controls. */
    var controlsFocused by mutableStateOf(false)
    /** Asks the viewer to put the remote's focus on play/pause. */
    var wantPlayFocus by mutableStateOf(false)
    var wantFeedFocus by mutableStateOf(false)

    /**
     * A remote's or keyboard's key while watching. With nothing focused, left and right skip and
     * the other arrows and select bring up the controls on play/pause. With a control focused the
     * keys do their usual moving and pressing, and only keep the controls up. Sheets are windows
     * of their own, so they never get here.
     */
    fun onRemoteKey(event: android.view.KeyEvent): Boolean {
        if (tiles.isEmpty() || browsing || inPip) return false
        val down = event.action == android.view.KeyEvent.ACTION_DOWN
        val first = down && event.repeatCount == 0
        if (replayClipRunning && event.keyCode in listOf(android.view.KeyEvent.KEYCODE_DPAD_CENTER,
                android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            if (first) replayClipStopRequested = true
            return true
        }
        when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_MENU -> {
                if (!isTv || arranging || helpOpen || castControllerOnly) return false
                if (first) {
                    showChrome()
                    openPickerForPlaying()
                }
            }
            android.view.KeyEvent.KEYCODE_HEADSETHOOK, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (first) togglePlay()
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> if (first && !playing) togglePlay()
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, android.view.KeyEvent.KEYCODE_MEDIA_STOP -> if (first && playing) togglePlay()
            android.view.KeyEvent.KEYCODE_CAPTIONS -> if (first) {
                setCaptionsEnabled(!settings.subtitles)
                captionsSheetOpen = true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (down) remoteSkip(event, 10_000)
            android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> if (down) remoteSkip(event, -10_000)
            android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER,
            android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (helpOpen) {
                    if (first) closeHelp()
                } else if (controlsFocused || arranging) {
                    // Renew idle timeout for focused D-pad navigation as well as clicks.
                    // Let the focused slider/map handle consume its own keys.
                    if (down) showChrome()
                    return false
                } else when (event.keyCode) {
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT -> if (down) remoteSkip(event, -10_000)
                    android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) remoteSkip(event, 10_000)
                    else -> if (first) {
                        showChrome()
                        wantFeedFocus = isTv && !castControllerOnly &&
                            event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                        wantPlayFocus = !wantFeedFocus
                    }
                }
            }
            else -> return false
        }
        return true
    }

    /** Holding the key repeats fast; every feed seeking on each repeat would only stall them. */
    private fun remoteSkip(event: android.view.KeyEvent, deltaMs: Long) {
        if (event.repeatCount % REMOTE_SKIP_EVERY == 0) skip(deltaMs)
    }

    // Shared playback. The first tile leads; the others follow it.

    private fun leaderTile() = if (nativeArchiveTiles.isNotEmpty()) protectedCompositionHost
        else if (directAvcRoute()) avcProgramme() else protectedCompositionAudioMaster ?: tiles.firstOrNull()

    fun togglePlay() {
        if (bakedRecoveryPending) releaseCastRelay()
        val bakedWasPlaying = bakedCastSession != null
        castTimingClockProbe.invalidate()
        googleTimingClockProbe.invalidate()
        playing = !playing
        if (!playing) scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            Media3MemoryOwners.trimUnused()
            app.grandvisor.tiled.NativeFragmentLease.trim()
        }
        if (castingActive) {
            remoteCastClock.update(castFramePositionMs, playing && reconnectingDirect == null, playbackSpeed, durationMs)
            if (reconnectingDirect != null && directCast == null) { showChrome(); return }
            if (localChosen) localConnection?.send(if (playing) app.grandvisor.cast.local.FcastProtocol.RESUME else app.grandvisor.cast.local.FcastProtocol.PAUSE)
            else if (!googleHasPlayed && googleLoadId.isNotEmpty()) {
                googlePendingControls.play(googleLoadId, playing)
                if (!googleLoading) ownedGoogleRemoteClient()?.let { applyGoogleOwnedPlaybackSettings(it) }
            } else ownedGoogleRemoteClient()?.let { remote -> if (playing) remote.play() else remote.pause() }
            if (castPlaybackHandedOff) { showChrome(); return }
        }
        if (directAvcRoute()) {
            avcProgramme().feed.player.playWhenReady = playing
            showChrome()
            return
        }
        if (archiveCompositionStarting) {
            val armed = armedPlayback
            if (armed != null && compositionHandoffOwner === armed.ticket &&
                playbackWork.capture === armed.ticket && cameraPublication != null &&
                singleDecoderScenePlayer === armed.feed && !armed.feed.terminalPlayerReleased &&
                !protectedRollingSceneActive && !castPlaybackHandedOff) {
                armed.feed.player.playWhenReady = playing
                showChrome()
                return
            }
            // A rolling programme may still be advancing during video release.
            // Pause it immediately, but never restart a frozen clock here.
            if (compositionHandoffOwner != null && !playing)
                tiles.firstOrNull { it.audible }?.feed?.playerOrNull?.playWhenReady = false
            if (compositionHandoffOwner == null) {
                val rollingHost = protectedRollingScenePlayer
                if (rollingHost != null) {
                    val clock = protectedCompositionAudioMaster?.feed
                    val sourcesMayPlay = ArchiveBufferPolicy.audioMayPlay(playing,
                        rollingHost.player.playbackState == Player.STATE_READY, composedArchiveFillingBuffer)
                    clock?.player?.playWhenReady = sourcesMayPlay
                    rollingHost.player.playWhenReady = playing &&
                        pressurePausedFeed !== rollingHost && !composedArchiveFillingBuffer &&
                        (clock == null || clock.player.playbackState == Player.STATE_READY)
                } else {
                    val active = singleDecoderScenePlayer ?:
                        tiles.firstOrNull { it.id == singleDecoderFallbackTileId }?.feed
                    active?.player?.playWhenReady = playing
                }
            }
            showChrome()
            return
        }
        // Rolling video uses a separate programme clock. A user resume
        // must not defeat a real buffer/producer hold until syncTick runs.
        val rollingHost=protectedRollingScenePlayer
        if (rollingHost!=null && composedArchiveOriginMs!=null) {
            val clock=protectedCompositionAudioMaster?.feed
            val sourcesMayPlay=ArchiveBufferPolicy.audioMayPlay(playing,
                rollingHost.player.playbackState==Player.STATE_READY,composedArchiveFillingBuffer)
            tiles.filter { it.feed!==rollingHost }.forEach {
                it.feed.playerOrNull?.playWhenReady=sourcesMayPlay
            }
            rollingHost.player.playWhenReady=playing&&pressurePausedFeed!==rollingHost&&
                !composedArchiveFillingBuffer&&clock?.player?.playbackState==Player.STATE_READY
            showChrome()
            return
        }
        // In the pop-out, only the shown feed and the audio keep playing (see setPip).
        val shown = if (inPip) pipTile() else null
        tiles.filter { !singleDecoderSceneActive || it === protectedCompositionHost }.forEach {
            it.feed.playerOrNull?.playWhenReady = playing && (singleDecoderSceneActive || !inPip || it === shown || it.audible)
        }
        if (bakedWasPlaying && playing && !bakedQualityRestartPending) {
            // Restart the live stream at the new viewer clock after pause, without a stale
            // source timeline continuing to drive the commentator ahead of the picture.
            releaseCastRelay()
            val owner = leaderTile()
            playbackWork.scheduleCastRestart(scope) {
                if (owner != null && leaderTile() === owner && playing && !castingActive) prepareFullSceneCast(false)
            }
        }
        showChrome()
    }

    /** From the player itself, not positionMs: in the pop-out the sync loop that updates it isn't running. */
    /**
     * How fast every feed plays, 1 being normal: they all change together, so they stay in
     * step. Kept for the next video too.
     */
    var playbackSpeed by mutableStateOf(prefs.getFloat(PREF_SPEED, 1f).takeIf { it in SPEEDS } ?: 1f)
        private set
    var speedSheetOpen by mutableStateOf(false)
    internal fun reportReplayClipStatus(text: String) { message = text }

    internal var replayClipRequested by mutableStateOf(false)
    internal var replayClipRunning by mutableStateOf(false)
    internal var replayClipStopRequested by mutableStateOf(false)
    internal val canMakeReplayClip: Boolean
        get() = singleDecoderScenePlayer?.archiveSceneSession != null && timing?.let {
            it.outline.size >= 4 && it.laps.isNotEmpty() && it.tracks.isNotEmpty()
        } == true && !castingActive && !castPlaybackHandedOff && !externalDisplayActive

    var qualitySheetOpen by mutableStateOf(false)
    /** Explicit actual protected CMAF source dimensions, also visible on Android TV. */
    private var protectedActualRenditions by mutableStateOf<Map<String, Pair<Int, Int>>>(emptyMap())
    private var protectedReportedGeometry: app.grandvisor.tiled.ProtectedHevcLiveComposition.SourceGeometry? = null
    private var protectedReportedLabels: List<String> = emptyList()
    internal fun actualSourceRendition(label: String): Pair<Int, Int>? {
        if (castPlaybackHandedOff) {
            directCast?.takeIf { it.label == label }?.let { return remoteDirectActual.takeIf { castSceneConfirmed } }
            castRelay?.session?.let { return it.actualSourceDimensions[label].takeIf {
                castSceneConfirmed || !localChosen && googleHasPlayed
            } }
            nativeComposedCast?.let { session ->
                val shape = session.geometry ?: return null
                if (!castSceneConfirmed || label !in session.sourceLabels) return null
                return ComposedSourceRenditions.fromSourceRects(session.sourceLabels,
                    shape.displayWidth to shape.displayHeight,
                    shape.mixedSourceRects.map { it.width to it.height })[label]
            }
        }
        singleDecoderScenePlayer?.archiveSceneSession?.let { return it.actualSourceDimensions[label] }
        if (protectedRollingScene != null) return protectedActualRenditions[label]
        avcHandoff.rendition(label)?.let { return it }
        // Native input format is source evidence only when no composed atlas is active.
        // A retired protected atlas must never describe a restored native feed.
        return tiles.firstOrNull { it.feed.sourceStream.profileLabel == label }?.feed?.nativeSourceRendition
    }

    private fun recordQualityOffers(selected: List<Tile>, offers: Map<String, List<Pair<Int, Int>>>) {
        selected.forEach { tile ->
            if (tile in tiles) offers[tile.feed.sourceStream.profileLabel]?.let(tile.feed::recordCapturedSourceOffers)
        }
    }

    internal fun sourceQualityOffers(tile: Tile): List<Pair<Int, Int>> {
        val label = tile.feed.sourceStream.profileLabel
        if (castingActive || castPlaybackHandedOff) {
            directCast?.takeIf { it.label == label }?.let { return remoteDirectQualityOffers }
            castRelay?.session?.offeredSourceDimensions?.get(label)?.let { return it }
            if (nativeComposedCast != null) return tile.feed.capturedSourceVideoSizes.orEmpty()
        }
        if (directAvcRoute()) avcHandoff.available(label)?.let { return it }
        singleDecoderScenePlayer?.archiveSceneSession?.offeredSourceDimensions?.get(label)?.let { return it }
        if (playbackDecoderPreference == DecoderMode.SINGLE && tiles.size > 1)
            tile.feed.capturedSourceVideoSizes?.let { return it }
        return tile.feed.offeredSourceVideoSizes
    }

    internal fun sourceQualityOptions(tile: Tile): List<VideoQuality> =
        QualityDisclosurePolicy.availableChoices(sourceQualityOffers(tile))

    internal fun commonSourceQualityOptions(): List<VideoQuality> =
        QualityDisclosurePolicy.commonChoices(tiles.map(::sourceQualityOffers))

    internal fun sourceQualityOfferNotice(label: String): String? =
        tiles.firstOrNull { it.feed.sourceStream.profileLabel == label }?.let {
            val requested=settings.videoQualityForFeed(label)
            val actual=actualSourceRendition(label)
            if(!sourceQualityPreparing && !composedSourceAwaitingFrame && actual!=null && requested.targetHeight>actual.second &&
                singleDecoderSceneActive && !castingActive && !castPlaybackHandedOff)
                "One-decoder composition uses ${actual.second}p for the current feeds (requested ${requested.label}; preference unchanged)."
            else QualityDisclosurePolicy.unavailableManualCap(requested, sourceQualityOffers(it))
        }

    internal val sourceQualityPreparing: Boolean get() = archiveCompositionStarting || qualityRestartPending ||
        castQualityRestartPending || (castBusy && castPreparationJob != null) ||
        (castingActive && !castSceneConfirmed && (localChosen || !googleHasPlayed)) ||
        (directCast != null && localDirectQualitySupported && tiles.singleOrNull()?.let {
            remoteDirectRequested != qualityFor(it).targetHeight
        } == true)

    internal val composedSourceAwaitingFrame: Boolean get() =
        (singleDecoderScenePlayer ?: protectedRollingScenePlayer)?.let { !it.hasRenderedFirstFrame } == true

    internal fun qualityDisplayName(tile: Tile): String {
        val info = if (timingContentId == tile.contentId)
            tile.channel.racingNumber?.let { timing?.drivers?.get(it.toString()) } else null
        return qualityFeedName(tile.channel, tile.id == bigTileIdForUi, info)
    }

    private fun recordProtectedRenditions(
        labels: List<String>, geometry: app.grandvisor.tiled.ProtectedHevcLiveComposition.SourceGeometry?
    ) {
        // Only installed/published windows reach here. Reuse identical geometry
        // across the rolling window; never retain manifests or media payloads.
        if (protectedReportedGeometry == geometry && protectedReportedLabels == labels) return
        protectedActualRenditions = if (geometry == null) emptyMap()
            else ComposedSourceRenditions.fromSourceRects(labels,
                geometry.displayWidth to geometry.displayHeight,
                geometry.mixedSourceRects.map { it.width to it.height })
        protectedReportedGeometry = geometry
        protectedReportedLabels = labels.toList()
    }

    /** Only codec input measurements actually produced by authorized composition.
     * Protected output reports its coded atlas, not unencrypted source pixels. */
    internal fun activeAtlasQualityEvidence(): VideoQualityAdvisory.Atlas? {
        val session = singleDecoderScenePlayer?.archiveSceneSession
        if (session != null && session.codedWidth > 0 && session.codedHeight > 0) {
            return VideoQualityAdvisory.Atlas(session.codedWidth, session.codedHeight,
                session.frameRate, playbackSpeed, singleDecoderScenePlayer?.activeVideoDecoderName)
        }
        val protected = protectedRollingScene?.layout
        if (protected != null && protected.atlasWidth > 0 && protected.atlasHeight > 0) {
            return VideoQualityAdvisory.Atlas(protected.atlasWidth, protected.atlasHeight,
                protected.frameRate, playbackSpeed, protectedCompositionHost?.feed?.activeVideoDecoderName)
        }
        return null
    }

    // Only installed while the automatic 1080 + 540 switch is executing.
    // Never alter the viewer's per-feed preferences or the ordinary Auto policy.
    internal var planA26MixedMain: Channel? = null
    private fun qualityFor(tile: Tile): VideoQuality {
        val main = planA26MixedMain
        if (PlanRBenchmarkRequest.running && main != null && tiles.size <= 2)
            return if (tile.channel == main) VideoQuality.P1080 else VideoQuality.P540
        return settings.videoQualityForFeed(tile.feed.sourceStream.profileLabel)
    }

    private data class AutoCompositionChoice(val contentId: Long, val labels: List<String>, val height: Int)
    private val autoCompositionChoices = mutableMapOf<String, AutoCompositionChoice>()

    private fun compositionLowMemory(): Boolean =
        runCatching { app.grandvisor.tiled.NativeStitchingDeviceBudget.sample(context)?.lowMemory == true }
            .getOrDefault(false)

    /** Only local composition preparation has a known local viewport. Cast
     * retains its existing receiver rendition preference; sender pixels are not TV pixels. */
    private fun autoCompositionHeight(
        route: String, selected: List<Tile>, baseline: Int, lowMemory: Boolean = compositionLowMemory(),
    ): Int? {
        val first = selected.firstOrNull() ?: return null
        val labels = selected.map { it.feed.sourceStream.profileLabel }.sorted()
        val previous = autoCompositionChoices[route]?.takeIf {
            it.contentId == first.contentId && it.labels == labels
        }?.height
        val constrained = playbackThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE || lowMemory
        val height = ComposedAutoQualityPolicy.preferredHeight(selected.map(::qualityFor),
            selected.map { tile -> minOf(tile.h, tile.w * 9f / 16f) }, baseline, previous, constrained)
        if (height == null) autoCompositionChoices.remove(route)
        else {
            autoCompositionChoices[route] = AutoCompositionChoice(first.contentId, labels, height)
            android.util.Log.i("GrandVisorSingleDecoder",
                "GC_AUTO_COMPOSITION route=$route feeds=${selected.size} preferredHeight=$height baseline=$baseline pressure=$constrained preparationOnly=true")
        }
        return height
    }

    private fun cancelQualityRestart() {
        playbackWork.cancelQualityRestart()
        qualityRestartPending = false
    }

    private fun scheduleQualityRestart(contentId: Long) {
        // The preflight validates selection before releasing any decoder.
        // During the actual decoder handoff, supersede immediately; otherwise
        // collapse a burst of quality choices to one expensive preparation.
        if (archiveCompositionStarting && compositionHandoffOwner != null &&
            compositionHandoffOwner === playbackWork.capture) {
            startArchiveSingleDecoderComposition(contentId)
            return
        }
        val selection = tiles.map { it.id to it.feed }
        val receipt=selectionTransitions.reservePlaybackEffect(SelectionTransitionCoordinator.DelayedEffect.QUALITY)
        qualityRestartPending = true
        playbackWork.coalesceQualityRestart(scope) {
            qualityRestartPending = false
            if (!castPlaybackHandedOff && settings.decoderMode == DecoderMode.SINGLE &&
                tiles.size > 1 && tiles.all { it.contentId == contentId } &&
                tiles.map { it.id to it.feed } == selection &&
                selectionTransitions.claimEffect(receipt))
                startArchiveSingleDecoderComposition(contentId)
        }
    }

    private fun cancelCastQualityRestart() {
        val old = castQualityRestartJob
        castQualityRestartJob = null
        castQualityRestartPending = false
        bakedQualityRestartPending = false
        old?.cancel()
    }

    /** Receiver-owned composition changes are not local decoder restarts.
     * Coalesce choices and wait for the existing preparation/retired owner to
     * drain, preserving the one-replacement budget and receiver connection. */
    private fun requestComposedCastQuality(): Boolean {
        val bakedReplacement = bakedCastSession != null || bakedQualityRestartPending
        val applicable = bakedReplacement || castRelay != null || nativeComposedCast != null ||
            (castPreparationJob?.isActive == true && directCast == null)
        if (!applicable) return false
        cancelCastQualityRestart()
        bakedQualityRestartPending = bakedReplacement
        val selection = tiles.map { it.id to it.feed }
        val connection = localConnection
        val client = googleCastRemoteClient
        val local = localChosen
        castQualityRestartPending = true
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                fun sameOwner(): Boolean = tiles.map { it.id to it.feed } == selection &&
                    localChosen == local && (if (local) localReady && connection != null &&
                        localConnection === connection else client != null && googleCastRemoteClient === client)
                kotlinx.coroutines.delay(150L)
                val ready = kotlinx.coroutines.withTimeoutOrNull(65_000L) {
                    while (sameOwner() && (castBusy || castResources.hasRetiredMedia))
                        kotlinx.coroutines.delay(100L)
                    sameOwner()
                }
                if (ready == null && sameOwner()) {
                    message = "The TV quality transition has not finished. Retry Cast to apply the selected quality."
                    return@launch
                }
                if (ready != true || !sameOwner()) return@launch
                when {
                    nativeComposedCast != null -> prepareNativeComposedCast(tiles.toList())
                    directCast != null -> tiles.singleOrNull()?.let { requestDirectCastQuality(it) }
                    bakedReplacement || bakedCastSession != null -> {
                        bakedQualityRestartPending = true
                        val host = singleDecoderScenePlayer ?: return@launch
                        val before = host.archiveSceneSession ?: return@launch
                        val contentId = tiles.firstOrNull()?.contentId ?: return@launch
                        startArchiveSingleDecoderComposition(contentId, bakedQualityReplacement = true)
                        val capture = playbackWork.capture ?: return@launch
                        val installed = kotlinx.coroutines.withTimeoutOrNull(65_000L) {
                            while (sameOwner() && playbackWork.capture === capture &&
                                singleDecoderFailure == null) {
                                val current = singleDecoderScenePlayer
                                if (app.grandvisor.cast.BakedQualityTransitionPolicy.canRestart(
                                        before, current?.archiveSceneSession, archiveCompositionStarting,
                                        current?.hasRenderedFirstFrame == true,
                                        current?.activeVideoDecoderCount ?: 0, playing))
                                    return@withTimeoutOrNull true
                                kotlinx.coroutines.delay(100L)
                            }
                            false
                        }
                        if (installed == true && sameOwner() && !castingActive)
                            prepareFullSceneCast(false)
                        else if (sameOwner()) {
                            message = singleDecoderFailure ?:
                                "The new baked Cast quality is not ready. Retry Cast after the phone picture resumes."
                        }
                    }
                    else -> prepareFullSceneCast(castingActive, qualityReplacement = true)
                }
            } finally {
                if (castQualityRestartJob === coroutineContext[Job]) {
                    castQualityRestartJob = null
                    castQualityRestartPending = false
                    bakedQualityRestartPending = false
                }
            }
        }
        castQualityRestartJob = job
        job.start()
        return true
    }

    private fun requestDirectCastQuality(tile: Tile): Boolean {
        if (directCast?.tileId != tile.id) return false
        if (!localDirectQualitySupported) {
            message = "Update GrandVisor TV on the receiver to change direct source quality."
        } else {
            localConnection?.send(app.grandvisor.cast.local.FcastProtocol.UI_CONTROL,
                app.grandvisor.cast.local.DirectQualityProtocol.command(localLoadId, qualityFor(tile)))
        }
        return true
    }

    /** A choice belongs to the F1 feed, not its current on-screen size or tile position. */
    fun chooseFeedVideoQuality(tileId: Int, choice: VideoQuality?) {
        val tile = tiles.firstOrNull { it.id == tileId } ?: return
        val label = tile.feed.sourceStream.profileLabel
        val previousQuality = settings.videoQualityForFeed(label)
        settings.updateFeedVideoQuality(label, choice)
        applyFeedQualityChange(tile,label,previousQuality)
    }

    internal fun planRScenarioQuality(tile:Tile,choice:VideoQuality?):Boolean {
        if(tile !in tiles||!planRScenarioRouteAllowed(tile.contentId))return false
        if(choice!=null&&choice !in sourceQualityOptions(tile))return false
        val label=tile.feed.sourceStream.profileLabel
        val before=settings.videoQualityForFeed(label)
        settings.setPlanRQuality(label,choice)
        applyFeedQualityChange(tile,label,before)
        return true
    }

    internal fun clearPlanRScenarioQuality(label:String){
        val before=settings.videoQualityForFeed(label)
        settings.setPlanRQuality(label,null)
        // Remove only the transient preference even if the user changed
        // session/route. Do not send a new Cast load or restart a new session.
        val tile=tiles.firstOrNull{it.feed.sourceStream.profileLabel==label}
        if(tile!=null&&planRScenarioRouteAllowed(tile.contentId))
            applyFeedQualityChange(tile,label,before)
    }

    private fun applyFeedQualityChange(tile:Tile,label:String,previousQuality:VideoQuality){
        // Changing inheritance without changing the effective request must not
        // tear down an otherwise healthy composition or its decoder surfaces.
        val target=settings.videoQualityForFeed(label).ordinal
        val failed=singleDecoderFailure!=null
        val decision = controls.dispatch(1,previousQuality.ordinal,target,if(failed)1 else 0,
            fallback={ PlaybackControlEffectPolicy.quality(previousQuality.ordinal,target,failed) }) {
            applyQualityChoice(tile,label)
        }
        if (decision == PlaybackControlEffectPolicy.Decision.NO_CHANGE) showChrome()
    }

    private fun applyQualityChoice(tile:Tile,label:String) {
        val selected = tiles.filter { it.contentId == tile.contentId }
        val composed = selected.size > 1 && playbackDecoderPreference == DecoderMode.SINGLE && !directAvcRoute()
        singleDecoderFailure = null
        tiles.filter { it.feed.sourceStream.profileLabel == label }.forEach {
            it.feed.setVideoQuality(qualityFor(it))
        }
        if (avcDeclined.isNotEmpty() && tiles.size in 2..MAX_AVC_FEEDS && matchesOrdinaryAvcArchive())
            prepareAvcProgramme()
        else if (!requestDirectCastQuality(tile) && !requestComposedCastQuality() && composed && !castPlaybackHandedOff)
            scheduleQualityRestart(tile.contentId)
        showChrome()
    }

    fun chooseVideoQuality(value: VideoQuality) {
        val before = tiles.associate { it.id to qualityFor(it) }
        settings.updateVideoQuality(value)
        val changed = tiles.filter { before[it.id] != qualityFor(it) }
        changed.forEach {
            it.feed.setVideoQuality(qualityFor(it))
            requestDirectCastQuality(it)
        }
        val contentId = changed.firstOrNull()?.contentId
        if (contentId != null && avcDeclined.isNotEmpty() && tiles.size in 2..MAX_AVC_FEEDS && matchesOrdinaryAvcArchive())
            prepareAvcProgramme()
        else if (contentId != null && !requestComposedCastQuality() && !directAvcRoute() && playbackDecoderPreference == DecoderMode.SINGLE &&
            tiles.size > 1 && tiles.all { it.contentId == contentId } && !castPlaybackHandedOff)
            scheduleQualityRestart(contentId)
        qualitySheetOpen = false
        showChrome()
    }

    fun chooseSpeed(value: Float) {
        val decision = controls.dispatch(3,playbackSpeed.toRawBits(),value.toRawBits(),
            (if(castingActive)1 else 0) or (if(speedHeld)2 else 0),
            fallback={ PlaybackControlEffectPolicy.speed(playbackSpeed,value,castingActive,speedHeld) }) {
            applySpeedChoice(value)
        }
        if (decision == PlaybackControlEffectPolicy.Decision.NO_CHANGE) showChrome()
    }

    private fun applySpeedChoice(value:Float) {
        if (value != playbackSpeed) castTimingClockProbe.invalidate()
        if (castingActive) {
            remoteCastClock.update(castFramePositionMs, playing && !castRemoteBuffering && reconnectingDirect == null, value, durationMs)
            if (localChosen && (reconnectingDirect == null || directCast != null)) localConnection?.send(app.grandvisor.cast.local.FcastProtocol.SET_SPEED, JSONObject().put("speed", value))
            else ownedGoogleRemoteClient()?.setPlaybackRate(value.toDouble())
        }
        val slower = value < playbackSpeed
        playbackSpeed = value
        prefs.edit().putFloat(PREF_SPEED, value).apply()
        tiles.forEach { it.feed.setBaseSpeed(value) }
        radioPlayer?.setPlaybackSpeed(value)
        // Slower might be fine with every picture: try it (unless this phone already couldn't).
        if (slower && speedHeld) {
            speedHeld = false
            if (value <= 1f) message = null
        }
        resetStrain()
        applyVideoBudget()
        showChrome()
    }

    /**
     * Sped up, only the main feed shows its picture: set when this phone couldn't keep every
     * feed smooth at this speed. The others keep their sound and their place, so their pictures
     * come back in step.
     */
    var speedHeld by mutableStateOf(false)
        private set

    private val strainMonitor = PlaybackStrainMonitor()

    private fun resetStrain() = strainMonitor.reset()

    /** Restrict accelerated multi-decoder fallback only after measured sustained decoder drops. */
    private fun watchStrain() {
        val pictures = tiles.filter { it.feed.showingVideo }
        if (playbackSpeed <= 1f || speedHeld || pictures.size < 2) {
            resetStrain()
            return
        }
        val samples = pictures.map { tile ->
            PlaybackStrainMonitor.Sample(
                key = tile.feed,
                readyAndPlaying = tile.feed.player.playbackState == Player.STATE_READY && tile.feed.player.isPlaying,
                droppedFrames = tile.feed.player.videoDecoderCounters?.droppedBufferCount ?: 0,
            )
        }
        if (!strainMonitor.onTick(System.currentTimeMillis(), playbackSpeed, tiles.size, samples))
            return
        speedHeld = true
        applyVideoBudget()
        message = "This device can't keep ${tiles.size} feeds smooth at ${speedLabel(playbackSpeed)}, so only the main " +
            "feed's picture plays while sped up. Back to 1× brings the rest back."
    }

    private fun cancelControlSeek() {
        playbackWork.cancelControlSeek()
    }

    fun skip(deltaMs: Long) {
        val leader = leaderTile() ?: return
        val base = playbackWork.pendingSeek.targetMs ?: (if (castPlaybackHandedOff) castFramePositionMs else leader.feed.player.currentPosition)
        seekTo(base + deltaMs)
    }

    fun seekTo(targetMs: Long) {
        invalidateReplayPreviewWork()
        cancelPickerWarmup()
        if (googleTimingLoadId != null) {
            googleTimingEpoch++
            googleTimingAckId = null
            googleTimingDrawGate.clear()
            googleTimingClockProbe.invalidate()
            googleTimingSendSerial++
            googleTimingSending = false
            googleTimingRefresh?.invoke()
        }
        // Coalesce only expensive composition/Cast rebuilds. Native direct
        // playback keeps the immediate exact Media3 seek path. The fixed
        // window is not extended by later requests, so scrubbing cannot starve.
        val expensive = nativeComposedCast != null || preparingNativeCast != null || bakedCastSession != null ||
            playbackWork.castRestartJob?.isActive == true || composedArchiveOriginMs != null ||
            singleDecoderScenePlayer?.isArchiveVodPlayback == true ||
            (archiveCompositionStarting && playbackWork.captureJob?.isActive == true)
        val spliceResetPending = singleDecoderScenePlayer?.archiveSpliceSeekSource(targetMs) != null
        val cachedLocalSeek=!spliceResetPending&&!castingActive&&!castBusy&&!castPlaybackHandedOff&&!archiveCompositionStarting&&
            nativeComposedCast==null&&bakedCastSession==null&&composedArchiveOriginMs==null&&
            playbackWork.castRestartJob?.isActive!=true&&
            singleDecoderScenePlayer?.canSeekPreparedArchive(targetMs)==true
        val owner = singleDecoderScenePlayer
        val quickRewind = owner != null && targetMs >= 0 && tiles.size == 1 && singleDecoderSceneActive &&
            !castingActive && !castBusy && !castPlaybackHandedOff && !archiveCompositionStarting &&
            !externalDisplayActive && !externalDisplayRequested && compositionHandoffOwner == null &&
            cameraPublication == null && !playbackWork.retryPending && planA22SelectionSettled &&
            !isLive && !inPip && !replayClipRunning && !replayClipRequested &&
            owner.installedArchiveAtlas?.let(::selectionMatchesInstalledAtlas) == true &&
            owner.canRewindInstalled(targetMs)
        if ((!expensive||cachedLocalSeek||quickRewind) && playbackWork.pendingSeek.targetMs == null) {
            seekToNow(targetMs)
            return
        }
        if (leaderTile() == null) return
        fun currentSeekOwner(): ControlSeekOwner {
            val leader = leaderTile()
            val host = protectedCompositionHost?.feed
            return ControlSeekOwner(leader, leader?.feed, host, host?.let(::installedAtlasFor),
                nativeComposedCast, preparingNativeCast, bakedCastSession)
        }
        val seekOwner = currentSeekOwner()
        val seekSelection = tiles.map { it.id to it.feed }
        val clearHostAtIntent = singleDecoderScenePlayer
        val captureAtIntent = playbackWork.capture.takeIf { archiveCompositionStarting }
        val rollingProducer = playbackWork.capture.takeIf { archiveCompositionStarting || composedArchiveOriginMs != null }
        var blockedHandoff:Any? = compositionHandoffOwner
        // Cancel unrelated speculative clear archive work at the user's latest
        // scrub target, not after the 80ms coalescing delay. Media3 still seeks
        // only once to the exact final position.
        if (singleDecoderSceneActive) singleDecoderScenePlayer?.hintArchiveSeek(targetMs)
        playbackWork.coalesceSeek(scope, targetMs, canCommit = {
            val handoff = compositionHandoffOwner
            if (handoff != null && blockedHandoff == null) blockedHandoff = handoff
            val sameClearSelection = clearHostAtIntent != null && singleDecoderScenePlayer === clearHostAtIntent &&
                tiles.map { it.id to it.feed } == seekSelection
            val pendingTarget = playbackWork.pendingSeek.targetMs
            val waitingForClearSplice = sameClearSelection && pendingTarget != null && archiveCompositionStarting &&
                (clearHostAtIntent?.archiveSpliceSeekSource(pendingTarget) != null ||
                    clearHostAtIntent?.installedArchiveAtlas?.let(::selectionMatchesInstalledAtlas) != true)
            handoff == null && !waitingForClearSplice
        }, onTimeout = {
            recordPlaybackActionError("SEEK_HANDOFF_TIMEOUT", "Replay transition did not settle")
            message = "The replay transition did not finish. Retry the seek."
        }) { latest ->
            val currentOwner = currentSeekOwner()
            val sameOwner = seekOwner.matches(currentOwner)
            val rollingHost = protectedRollingScenePlayer
            val sameRollingHandoff = !sameOwner && rollingHost != null && !isLive &&
                composedArchiveOriginMs != null && !archiveCompositionStarting &&
                !castingActive && !castBusy && !castPlaybackHandedOff &&
                !externalDisplayActive && !externalDisplayRequested &&
                playbackWork.captureJob?.isActive == true &&
                seekOwner.followsRollingPublication(currentOwner, rollingProducer, playbackWork.capture,
                    blockedHandoff, rollingHost, tiles.map { it.id to it.feed } == seekSelection &&
                        installedAtlasFor(rollingHost)?.let(::selectionMatchesInstalledAtlas) == true)
            // Finite clear replay has a separate installed archive binding.
            val expectedCapture = blockedHandoff ?: captureAtIntent
            val sameClearHandoff = expectedCapture != null &&
                (playbackWork.capture === expectedCapture || !archiveCompositionStarting && playbackWork.capture == null) &&
                clearHostAtIntent != null && singleDecoderScenePlayer === clearHostAtIntent &&
                tiles.map { it.id to it.feed } == seekSelection && !castingActive && !castBusy &&
                !castPlaybackHandedOff && !externalDisplayActive && !externalDisplayRequested &&
                clearHostAtIntent.installedArchiveAtlas?.let(::selectionMatchesInstalledAtlas) == true
            if ((sameOwner && (blockedHandoff == null || playbackWork.capture === blockedHandoff)) || sameClearHandoff || sameRollingHandoff)
                seekToNow(latest)
            else if (tiles.map { it.id to it.feed } == seekSelection) {
                recordPlaybackActionError("SEEK_OWNER_CHANGED", "The seek no longer owns the replay")
                message = "The replay transition changed before the seek. Retry the seek."
            }
        }
        showChrome()
    }

    // Main-thread evidence: advances only after the local player seek is
    // dispatched, not when the 80ms archive coalescer merely accepts it.
    internal var benchmarkSeekDispatch=0L
        private set
    internal var benchmarkSeekDispatchAtMs = -1L
        private set
    internal var benchmarkSeekTargetMs = -1L
        private set
    private fun recordBenchmarkSeekDispatch(target: Long) {
        benchmarkSeekTargetMs = target
        benchmarkSeekDispatchAtMs = android.os.SystemClock.elapsedRealtime()
        benchmarkSeekDispatch++
    }
    internal fun planRSeekClockMatches(target: Long): Boolean {
        if(benchmarkSeekTargetMs!=target)return false
        val elapsed=android.os.SystemClock.elapsedRealtime()-benchmarkSeekDispatchAtMs
        val permittedElapsed=if(PlanRBenchmarkRequest.overlayComparisonSpeed==1.5f)
            (elapsed*playbackSpeed.toDouble()).toLong() else elapsed
        return PlanSTransitionEvidence.positionMatches(target,castFramePositionMs,permittedElapsed)
    }
    internal val benchmarkSeekPending get()=playbackWork.pendingSeek.targetMs!=null
    internal val benchmarkPlaybackOwner get()=protectedCompositionHost?.takeIf{singleDecoderSceneActive||protectedRollingSceneActive}?.feed?:leaderTile()?.feed
    // Use the selected video format. A licence URL may cover audio only.
    internal val benchmarkVideoProtection: String
        get() = benchmarkPlaybackOwner?.playerOrNull?.videoFormat?.let {
            if (it.drmInitData != null) "DRM" else "CLEAR"
        } ?: "UNKNOWN"
    internal val planA26AdaptiveReady get() = benchmarkPlaybackOwner?.archiveVideoGraph?.adaptiveVideoEligible == true

    internal fun planA26PrepareAdaptiveReplay(targetMs: Long): Boolean {
        val tile = tiles.singleOrNull() ?: return false
        if (!PlanRBenchmarkRequest.running || !planRScenarioRouteAllowed(tile.contentId) ||
            !planRScenarioPlaybackReady(1) || tile.feed.sourceStream.licenseUrl != null ||
            !ArchiveCompositionSourcePolicy.select(listOf(tile.feed.sourceStream)).mayContainClearArchive ||
            (isTclG09() && tile.feed.sourceStream.playerType == "player_bm")) return false
        if (!planA26AdaptiveReady)
            startArchiveSingleDecoderComposition(tile.contentId, reservedStartupPositionMs = targetMs)
        return true
    }

    internal fun planA31OwnerFence(): PlanA31Retirement.OwnerFence {
        var players=0
        var audioDecoders=0
        var audioTracks=0
        for (owner in (playbackOwners + tiles.map { it.feed }).distinct()) {
            if (owner.terminalPlayerReleased) continue
            if (owner.playerOrNull != null) players++
            audioDecoders+=owner.observedAudioDecoderCount
            audioTracks+=owner.activeAudioTracks
        }
        return PlanA31Retirement.OwnerFence(planRHostGeneration,observedActiveVideoDecoders,
            audioDecoders,audioTracks,players,radioPlayer!=null,
            castingActive || castBusy || castPlaybackHandedOff || directCast!=null ||
                castRelay!=null || bakedCastSession!=null || nativeComposedCast!=null || preparingNativeCast!=null,
            externalDisplayActive || externalDisplayRequested,
            rustSelectionCandidateEnabled || rustSelectionShadowEnabled)
    }

    private fun planA31RouteOwners(): JSONObject {
        val selection = selectionTransitions.authority()
        return JSONObject()
        .put("viewerOutput",when {
            castPlaybackHandedOff -> "RECEIVER"
            inPip -> "PIP"
            externalDisplayActive -> "EXTERNAL_DISPLAY"
            else -> "VIEWER"
        })
        .put("externalDisplayRequested",externalDisplayRequested)
        .put("castSender",when {
            !castBusy && !castingActive && !castPlaybackHandedOff -> "NONE"
            localChosen -> "PITWALL_CAST"
            else -> "GOOGLE_CAST"
        })
        .put("senderSources",JSONArray().apply {
            if(directCast != null) put("DIRECT")
            if(castRelay != null) put("ARCHIVE_RELAY")
            if(bakedCastSession != null) put("BAKED_RELAY")
            if(nativeComposedCast != null) put("NATIVE_COMPOSED")
            if(preparingNativeCast != null) put("NATIVE_PREPARING")
        })
        .put("radioPlayer", radioPlayer != null)
        .put("radioPlaying", radioPlayer?.isPlaying == true)
        .put("selectionOwner",selection.mode)
        .put("selectionOwnerRequested",when {
            rustSelectionCandidateEnabled -> "RUST_CANDIDATE"
            rustSelectionShadowEnabled -> "KOTLIN_WITH_RUST_SHADOW"
            else -> "KOTLIN"
        })
        .put("selectionAuthority",JSONObject().put("epoch",selection.epoch)
            .put("nativeDecisions",selection.native).put("referenceDecisions",selection.reference))
    }

    private fun planA31SelectionEndpoints() = JSONObject()
        .put("monoNs",System.nanoTime())
        .put("activeVideoDecoders",observedActiveVideoDecoders)
        .put("video",benchmarkPlaybackOwner?.planA31Endpoint()?.json() ?: JSONObject.NULL)
        .put("programme",captionSourceFeed?.planA31Endpoint()?.json() ?: JSONObject.NULL)
        .put("audible",!mutedAll && tiles.any { it.audible } && radioPlayer?.isPlaying != true)

    private fun localPlaybackOwnerSamples(): JSONArray {
        val visible = tiles.mapTo(HashSet<FeedPlayer>()) { it.feed }
        val owners = (playbackOwners + visible).distinct()
        return JSONArray().also { out ->
            for (feed in owners) if (!feed.terminalPlayerReleased) {
                val roles = JSONArray()
                if (feed in visible) roles.put("SELECTED")
                if (feed === singleDecoderScenePlayer) roles.put("CLEAR_VIDEO")
                if (feed === protectedCompositionHost?.feed && protectedRollingSceneActive) roles.put("ROLLING_VIDEO")
                if (feed === protectedCompositionAudioMaster?.feed) roles.put("ROLLING_PROGRAMME")
                if (feed === captionSourceFeed) roles.put("SELECTED_CAPTION_SOURCE")
                out.put(feed.planA31OwnerSample().put("roles",roles))
            }
        }
    }

    internal fun planRDecoderLifecycle(owner: FeedPlayer? = benchmarkPlaybackOwner): JSONObject? =
        captionSourceFeed?.let {
            JSONObject().put("scope","CURRENT_OWNER_CALLBACK_TOTALS")
                .put("separateProgrammeOwner",it !== owner)
                .put("videoEvents",owner?.videoDecoderLifecycleEvents ?: JSONObject.NULL)
                .put("audioEvents",it.audioDecoderLifecycleEvents)
                .put("audioUnderruns",it.observedAudioUnderruns)
                .put("activeAudioDecoders",it.observedAudioDecoderCount)
                .put("audioTrackEvents",it.audioTrackLifecycleEvents)
                .put("activeAudioTracks",it.activeAudioTracks)
                .put("audioPositionStarts",it.audioPositionStarts)
                .put("sink",it.programmeTrace.snapshot())
                .put("audioSinkErrors",it.audioSinkErrors)
        }

    internal fun archiveResourceSnapshot() = finiteArchiveMetadataReuse.lookupSnapshot()
    internal fun archiveResourceDeltas(start:LongArray) = JSONObject(finiteArchiveMetadataReuse.lookupTotals(start))

    internal fun planRObservationFields(includeCacheEvidence: Boolean = true):JSONObject{
        val owner=benchmarkPlaybackOwner
        val counters=owner?.playerOrNull?.videoDecoderCounters
        val format=owner?.playerOrNull?.videoFormat
        val route=when{
            castPlaybackHandedOff||castingActive->if(localChosen)"PITWALL_CAST" else "GOOGLE_CAST"
            avcHandoff.phase != null -> "AVC_${avcHandoff.phase}"
            singleDecoderSceneActive->"CLEAR_FINITE"
            protectedRollingSceneActive->if(isLive)"PROTECTED_LIVE" else "PROTECTED_REPLAY"
            else->if(isLive)"DIRECT_LIVE" else "DIRECT_REPLAY"
        }
        val installedAtlas = owner?.let(::installedAtlasFor)
        val presentation = if (route == "CLEAR_FINITE") owner?.planSPresentation()?.takeIf {
            installedAtlas?.codecFormatId != null && it.identity.formatId == installedAtlas.codecFormatId
        } else null
        val fields = JSONObject().put("route",route).put("positionMs",castFramePositionMs)
        if (includeCacheEvidence) fields
            .put("mediaOwnerFence",planA31OwnerFence().json())
            .put("avcCodecOwnership",avcCodecs.report())
            .put("archiveCompatibility",avcHandoff.phase?.name ?: when {
                directAvcRoute() -> "AVC_AWAITING_ADMISSION"
                !matchesOrdinaryAvcArchive() -> JSONObject.NULL
                tiles.size == 1 -> "AVC_SINGLE_SOURCE"
                playbackDecoderPreference == DecoderMode.MULTIPLE -> "INDEPENDENT_AVC_TRACKS_MULTIPLE_DECODERS"
                else -> "AVC_PROGRAMME_ONLY"
            })
            .put("routeOwners",planA31RouteOwners())
            .put("localPlaybackOwners",localPlaybackOwnerSamples())
            .put("latestFeedSelection",selectionTrace?.report("IN_PROGRESS")?.also {
                // The action can end before the longer selection observer.
                // Preserve a same-tap endpoint without finalizing the trace.
                it.put("outputCallbacksAtSnapshot",planA31SelectionEndpoints())
            } ?: lastSelectionReport ?: JSONObject.NULL)
            .put("lastPlaybackActionError",lastPlaybackActionError ?: JSONObject.NULL)
            .put("lastCompositionFailure",lastCompositionFailure ?: JSONObject.NULL)
            .put("programmeEvidence", captionSourceFeed?.planSProgrammeEvidence(
                tiles.firstOrNull { it.audible }?.feed?.sourceStream?.profileLabel,mutedAll,settings.subtitles)
                ?: JSONObject().put("verdict","UNVERIFIED").put("reason","NO_PROGRAMME_OWNER"))
            .put("sourceRenditions", JSONObject().also { sizes ->
                for (tile in tiles) {
                    val label = tile.feed.sourceStream.profileLabel
                    val size = actualSourceRendition(label)
                    sizes.put(label, if (size == null) JSONObject.NULL else JSONArray().put(size.first).put(size.second))
                }
            })
            .put("finiteReplayCacheLifetimeTotals", JSONObject(finiteArchiveMetadataReuse.lookupTotals()))
            .put("finiteReplayMetadataPayloadOwnership", JSONObject(finiteArchiveMetadataReuse.payloadOwnership()))
            .put("archiveSessionCacheTotals", owner?.archiveSceneSession?.let { JSONObject(it.cacheEvidence()) } ?: JSONObject.NULL)
            .put("archiveStartupTimeline", owner?.archiveSceneSession?.let { JSONObject(it.startupTimelineEvidence()) } ?: JSONObject.NULL)
            .put("decoderLifecycle",planRDecoderLifecycle(owner) ?: JSONObject.NULL)
            .put("exactClearCertificateLifetimeTotals", JSONObject(app.grandvisor.tiled.ClearCompositionCertificates.process.lookupTotals()))
        return fields
            .put("presentationPath", if (castingActive || castPlaybackHandedOff) "REMOTE" else owner?.planSOutputPath() ?: "UNATTACHED")
            .put("outputDisplayId", owner?.planSOutputDisplayId() ?: JSONObject.NULL)
            .put("installedAtlasGeneration", installedAtlas?.generation ?: JSONObject.NULL)
            .put("videoProtection", benchmarkVideoProtection)
            .put("adaptiveArchive", planA26AdaptiveReady)
            .put("activeSourceHeights", JSONArray(tiles.map { tile ->
                actualSourceRendition(tile.feed.sourceStream.profileLabel)?.second ?: -1
            }))
            .put("codedWidth", installedAtlas?.codedWidth ?: -1)
            .put("codedHeight", installedAtlas?.codedHeight ?: -1)
            .put("displayWidth", installedAtlas?.displayWidth ?: -1)
            .put("displayHeight", installedAtlas?.displayHeight ?: -1)
            .put("outputWidth", owner?.playerOrNull?.videoSize?.width ?: -1)
            .put("outputHeight", owner?.playerOrNull?.videoSize?.height ?: -1)
            .put("decoderReuse", owner?.archiveReuseResult ?: -1)
            .put("decoderReuseFormat", owner?.archiveReuseFormat ?: JSONObject.NULL)
            .put("decodedAtlasSourceCount",installedAtlas?.encodedSlots ?: JSONObject.NULL)
            .put("reservedAtlasSlots",owner?.archiveVideoGraph?.reservedAtlasSlots ?: JSONObject.NULL)
            .put("layoutOnlyClearProjection",activeClearProjection(installedAtlas)?.layoutOnly==true)
            .put("persistentClearVideoSplice",activeClearProjection(installedAtlas)?.layoutOnly==false)
            .put("installedAtlasCodecFormatId", installedAtlas?.codecFormatId ?: JSONObject.NULL)
            .put("presentedCodecFormatId", presentation?.identity?.formatId ?: JSONObject.NULL)
            .put("submittedAtlasFrames", owner?.sceneCodecCorrelation?.atlasFence?.submittedFrameCount() ?: JSONObject.NULL)
            .put("submittedAtlasGeneration", owner?.sceneCodecCorrelation?.atlasFence?.submittedGeneration() ?: JSONObject.NULL)
            .put("playing",playing).put("live",isLive).put("feedCount",tiles.size)
            .put("map",mapMode.name).put("tower",towerOpen).put("decoderMode",decoderMode.name)
            .put("preparing",planRPreparationActive).put("hostGeneration",planRHostGeneration)
            .put("seekDispatch",benchmarkSeekDispatch).put("seekDispatchAtMs",benchmarkSeekDispatchAtMs)
            .put("seekDispatchTargetMs",benchmarkSeekTargetMs).put("localActiveVideoDecoders",observedActiveVideoDecoders)
            .put("receiverLoadId",if(castingActive||castPlaybackHandedOff)if(localChosen)localLoadId else googleLoadId else JSONObject.NULL)
            .put("receiverConfirmed",castSceneConfirmed).put("receiverHandedOff",castPlaybackHandedOff)
            .put("receiverClockEpoch",if (route == "PITWALL_CAST") castTimingEpoch else JSONObject.NULL)
            .put("pitwallReceiverDecoder",if (route == "PITWALL_CAST" && DiagnosticLogs.recording) {
                val now = android.os.SystemClock.elapsedRealtime()
                localReceiverDecoderReceipt?.let { (receipt, arrival) ->
                    if (receipt.loadId == localLoadId && receipt.clockEpoch == castTimingEpoch && now - arrival in 0..12_000L)
                        receipt.json().put("scope","SAMPLED_RECEIVER_DECODER_CALLBACKS")
                            .put("senderArrivalElapsedMs",arrival).put("ageMs",now-arrival)
                    else null
                } ?: JSONObject.NULL
            } else JSONObject.NULL)
            .put("googleReceiverMedia",if (route == "GOOGLE_CAST" && DiagnosticLogs.recording) {
                val sampledAt = android.os.SystemClock.elapsedRealtime()
                googleReceiverStats.latest(googleLoadId,sampledAt)?.let { receipt ->
                    val sample = receipt.sample
                    JSONObject().put("scope","SAMPLED_RECEIVER_MEDIA").put("loadId",googleLoadId)
                        .put("sequence",sample.sequence).put("receiverElapsedMs",sample.receiverElapsedMs)
                        .put("senderArrivalElapsedMs",receipt.senderElapsedMs)
                        .put("ageMs",sampledAt-receipt.senderElapsedMs)
                        .put("positionMs",sample.positionMs).put("bufferedAheadMs",sample.bufferedAheadMs)
                        .put("readyState",sample.readyState).put("paused",sample.paused).put("seeking",sample.seeking)
                        .put("totalFrames",sample.totalFrames).put("droppedFrames",sample.droppedFrames)
                } ?: JSONObject.NULL
            } else JSONObject.NULL)
            .put("buffering",if(castingActive||castPlaybackHandedOff)castRemoteBuffering else owner?.buffering==true)
            .put("initialDirectPrepareAtElapsedMs",owner?.firstDirectPrepareMs ?: JSONObject.NULL)
            .put("codecFirstFrameAtMs",owner?.planRFirstFrameAtMs?:-1L).put("codecFirstFrameSerial",owner?.planRFirstFrameSerial?:-1L)
            .put("codecFirstFrameMediaPositionMs",owner?.planRFirstFrameMediaPositionMs?:-1L)
            .put("physicalPresentation",if(presentation!=null)"EXACT_CODEC_TEXTURE_EGL_TIMESTAMP" else "UNQUALIFIED_FRAME_TIMELINE_CORRELATION_REQUIRED")
            .put("physicalVisualVerdict","UNVERIFIED")
            .put("presentationEvidenceScope","CLEAR_WINDOW_EGL_TIMESTAMP_NOT_PHYSICAL_SCANOUT_SENSOR")
            .put("presentationGeneration",presentation?.identity?.generation?:-1L)
            .put("presentationSequence",presentation?.sequence?:-1L)
            .put("presentedCodecPtsUs",presentation?.identity?.ptsUs?:-1L)
            .put("presentationNs",presentation?.presentNs?:-1L)
            .put("presentationCodecCallbackNs",presentation?.identity?.callbackNs?:-1L)
            .put("localRenderedBuffers",counters?.renderedOutputBufferCount?:-1).put("localDroppedBuffers",counters?.droppedBufferCount?:-1)
            .put("localWidth",format?.width?:-1).put("localHeight",format?.height?:-1)
            .put("localFrameRate",format?.frameRate?:-1f).put("softwareDrm",settings.softwareDrm)
    }
    /** Explicit production diagnostic only. Do not edit saved presets or
     * force a remote receiver, alternate session or unsupported rendition. */
    internal fun planRScenarioAdmission(allowSetup:Boolean=false):String?=when {
        (if(allowSetup) tiles.count{it.audible}!=1 else tiles.size!=1 || tiles.singleOrNull()?.audible!=true) -> "Start with one audible feed"
        activeNamedLayoutId!=null||handPlaced||arranging||laptopActive||focusTileId!=null||radioOpen ->
            "Use an ordinary unmodified layout without radio or full-screen focus"
        layoutMode !in listOf(LayoutMode.GRID,LayoutMode.FEATURED,LayoutMode.TV) ->
            "Choose Grid, Main + strip or TV layout first"
        timing==null -> "Wait for the session timing and track map"
        busy||planRPreparationActive||benchmarkSeekPending -> "Finish the current playback action"
        else -> null
    }
    private fun pickerAvcRoute(contentId: Long): Boolean =
        PlanRProductionBenchmark.runningPickerReplay && ordinaryAvcArchive?.contentId == contentId &&
            localAvcArchiveEligible(contentId)

    internal fun pickerAvcMoving(afterNs: Long): Boolean {
        if (!PlanRProductionBenchmark.runningPickerReplay || !avcCodecs.singleRunning() ||
            observedActiveVideoDecoders != 1 || !matchesOrdinaryAvcArchive()) return false
        val ids = avcArchiveSelection()?.map { it.channel } ?: return false
        return avcHandoff.moving(ids, afterNs, System.nanoTime())
    }

    internal fun planRScenarioRouteAllowed(contentId:Long):Boolean =
        auth==AuthState.SIGNED_IN&&tiles.isNotEmpty()&&tiles.all{it.contentId==contentId}&&
        settings.decoderMode==DecoderMode.SINGLE&&(decoderMode==DecoderMode.SINGLE || pickerAvcRoute(contentId))&&
        settings.nativeRustStitching&&(playbackSpeed==1f || playbackSpeed==1.5f && PlanRBenchmarkRequest.overlayComparisonSpeed==1.5f)&&!isLive&&!browsing&&!inPip&&
        !castingActive&&!castBusy&&!castPlaybackHandedOff&&!externalDisplayActive&&!externalDisplayRequested&&
        !arranging&&!laptopActive&&focusTileId==null&&activeNamedLayoutId==null&&!radioOpen&&
        !replayClipRunning&&!replayClipRequested

    internal fun planRScenarioRouteStopReason(contentId:Long):String=when {
        auth!=AuthState.SIGNED_IN->"Sign-in changed"
        tiles.isEmpty()->"Playback closed"
        tiles.any{it.contentId!=contentId}->"Replay changed"
        browsing->"Viewer left for catalogue"
        inPip->"Picture-in-picture entered"
        castingActive||castBusy||castPlaybackHandedOff->"Cast route changed"
        externalDisplayActive||externalDisplayRequested->"External display route changed"
        settings.decoderMode!=DecoderMode.SINGLE||decoderMode!=DecoderMode.SINGLE->"Decoder mode changed"
        !settings.nativeRustStitching->"Rust stitching disabled"
        isLive->"Live route entered"
        playbackSpeed!=1f&&playbackSpeed!=1.5f->"Playback speed changed"
        arranging||laptopActive||focusTileId!=null||activeNamedLayoutId!=null||radioOpen->"Layout interaction changed"
        replayClipRunning||replayClipRequested->"Replay clip started"
        else->"Playback route changed"
    }

    internal var planA23ReplayProbePreparing by mutableStateOf(false)
        private set

    /** Capture the adjacent group with one genuinely different, authorized
     * camera without changing the active player's selection or clock. */
    private suspend fun capturePlayerSwitchProbe(
        contentId: Long, incumbent: app.grandvisor.tiled.HevcArchiveVodSession,
        group: Int, programme: String?, destination: java.io.File, current: () -> Boolean,
    ): String {
        if (programme == null || tiles.size !in 2..4 || group+1>=incumbent.segmentCount)
            return "REPLAY_SWITCH_SCOPE_UNAVAILABLE"
        val selected=tiles.toList()
        val slot=selected.indexOfLast { !it.audible && it.feed.sourceStream.profileLabel!=programme }
        if(slot<0)return "NON_PROGRAMME_CAMERA_UNAVAILABLE"
        val labels = selected.map { it.feed.sourceStream.profileLabel }
        if (labels != incumbent.sourceLabels) return "REPLAY_SLOT_ORDER_CHANGED"
        val catalog=channelsOf(contentId)
        val replacement=catalog.firstOrNull{channel->selected.none{it.channel==channel}}
            ?:return "REPLACEMENT_CAMERA_UNAVAILABLE"
        if(!current())return "SELECTION_OR_ROUTE_CHANGED"
        val offer=streamFor(contentId,replacement,mutableListOf())
        if(!current())return "SELECTION_OR_ROUTE_CHANGED"
        if(offer.licenseUrl!=null || selected.any{it.feed.sourceStream.profileLabel==offer.profileLabel})
            return "CLEAR_REPLACEMENT_UNAVAILABLE"
        val heights = ReplayProbeRenditions.replacement(labels, incumbent.actualSourceDimensions,
            slot, offer.profileLabel) ?: return "REPLAY_SLOT_DIMENSIONS_UNAVAILABLE"
        val offers=selected.mapIndexed{index,tile->if(index==slot)offer else tile.feed.sourceStream}
        val plan=ArchiveCompositionSourcePolicy.select(offers, localReplay = true)
        if(!plan.mayContainClearArchive)return "CLEAR_REPLACEMENT_UNAVAILABLE"
        val positionUs=incumbent.probeGroupStartUs(group+1) ?: return "REPLAY_SWITCH_SCOPE_UNAVAILABLE"
        val positionMs=(positionUs+999L)/1_000L
        val capture=F1ArchiveFeedCapture(userAgent,api.ascendon.orEmpty(),api.entitlement.orEmpty(),
            finiteMetadataReuse=finiteArchiveMetadataReuse)
        try {
            capture.prepareVod(plan.feeds,positionMs,incumbent.clockLabel,heights.values.max(),settings.commentary,
                preferredHeights=heights,exactHeights=heights,primaryProgramme=programme,
                startupContext=context,reservedAtlasSlots=incumbent.reservedAtlasSlots).use{next->
                if(!current())return "SELECTION_OR_ROUTE_CHANGED"
                return kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO){
                    if(!incumbent.spliceCompatible(next,programme))"REPLACEMENT_FORMAT_OR_TIMELINE_MISMATCH"
                    else {
                        next.copyClearProbeVideo(group+1,destination,ReplayProbeWindow.GROUP_BYTES.toLong())
                        "AVAILABLE"
                    }
                }
            }
        } finally {
            capture.reset()
        }
    }

    /** A real alternate rendition from the same entitled feeds at the next
     * programme group. No bearer URLs or media offers leave the playback owner. */
    private suspend fun capturePlayerRenditionProbe(
        incumbent: app.grandvisor.tiled.HevcArchiveVodSession, group: Int, programme: String?,
        destination: java.io.File, adaptive: java.io.File, primary: java.io.File,
        extraGroup: Int?, extra: java.io.File, captureEvidence: JSONObject, current: () -> Boolean,
    ): Int? {
        if (programme == null || group + 1 >= incumbent.segmentCount || !current()) return null
        val labels = incumbent.sourceLabels
        val offers = tiles.map { it.feed.sourceStream }
        if (offers.map { it.profileLabel } != labels || offers.any { it.licenseUrl != null }) return null
        val active = labels.map { incumbent.actualSourceDimensions[it]?.second ?: return null }
        val shared = labels.map { label -> incumbent.offeredSourceDimensions[label].orEmpty().map { it.second }.toSet() }
            .reduce { left, right -> left.intersect(right) }
        val alternate = ReplayProbeRenditions.alternate(active, shared) ?: return null
        val height = active.first { it != alternate }
        val startUs = incumbent.probeGroupStartUs(group + 1) ?: return null
        val durationUs = incumbent.probeGroupDurationUs(group + 1) ?: return null
        val plan = ArchiveCompositionSourcePolicy.select(offers, localReplay = true)
        if (!plan.mayContainClearArchive) return null
        val capture = F1ArchiveFeedCapture(userAgent,api.ascendon.orEmpty(),api.entitlement.orEmpty(),
            finiteMetadataReuse=finiteArchiveMetadataReuse)
        try {
            return capture.prepareVod(plan.feeds,(startUs + 999L) / 1_000L,incumbent.clockLabel,alternate,
                settings.commentary,minimumHeight=alternate,preferredHeights=labels.associateWith { alternate },
                primaryProgramme=programme,startupContext=context,reservedAtlasSlots=incumbent.reservedAtlasSlots).use { next ->
                if (!current() || next.archiveStartTimeMs == null || next.archiveStartTimeMs != incumbent.archiveStartTimeMs ||
                    next.sourceLabels != labels || next.actualSourceDimensions.values.any { it.second != alternate } ||
                    next.probeGroupStartUs(group + 1) != startUs || next.probeGroupDurationUs(group + 1) != durationUs ||
                    (next.codedWidth == incumbent.codedWidth && next.codedHeight == incumbent.codedHeight)) return@use null
                kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                    next.copyClearProbeVideo(group + 1,destination,ReplayProbeWindow.GROUP_BYTES.toLong())
                }
                // The adaptive comparison gets the same programme groups at both exact
                // source rungs. It can make its own choice after measuring HTTP delivery.
                val captured = AdaptiveReplayInputs(incumbent,next,group,primary,destination,extraGroup,extra)
                val reused = java.util.concurrent.atomic.AtomicInteger()
                captureEvidence.put("result","TIMELINE_OR_DIRECTORY_UNAVAILABLE")
                val groups = (group..group+2).toList()
                if (groups.all { number ->
                        incumbent.probeGroupStartUs(number)?.let { it == next.probeGroupStartUs(number) } == true &&
                            incumbent.probeGroupDurationUs(number)?.let { it in 500_000L..6_000_000L &&
                                it == next.probeGroupDurationUs(number) } == true
                    } && adaptive.mkdir()) {
                    var complete = false
                    try {
                        complete = kotlinx.coroutines.withTimeoutOrNull(18_000L) {
                            val higher = if (height > alternate) incumbent else next
                            val lower = if (height > alternate) next else incumbent
                            suspend fun copyRendition(session: app.grandvisor.tiled.HevcArchiveVodSession, prefix: String): Boolean {
                                for ((step, number) in groups.withIndex()) {
                                    if (!current()) return false
                                    kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                                        val target = java.io.File(adaptive,"$prefix-$step.fmp4")
                                        val limit = PlanA23ReplayProbeActivity.ADAPTIVE_GROUP_LIMIT_BYTES.toLong()
                                        if (captured.reuse(session,number,target,limit)) reused.incrementAndGet()
                                        else session.copyClearProbeVideo(number,target,limit)
                                    }
                                }
                                return true
                            }
                            kotlinx.coroutines.coroutineScope {
                                val high = async { copyRendition(higher,"high") }
                                val low = copyRendition(lower,"low")
                                high.await() && low
                            }
                        } == true
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (e: Exception) { captureEvidence.put("failureClass",e.javaClass.simpleName) }
                    finally {
                        captureEvidence.put("reusedExactGroups",reused.get())
                            .put("result",if (complete) "CAPTURED" else "INCOMPLETE")
                        if (!complete) adaptive.deleteRecursively()
                    }
                }
                alternate
            }
        } finally { capture.reset() }
    }

    /** Isolated screen on the exact authorized clear replay and programme.
     * Capture uses the incumbent route's existing offers and no extra player. */
    internal fun startPlanA23ReplayProbe(){
        val content=tiles.firstOrNull()?.contentId
        fun available()=BuildConfig.DEBUG&&content!=null&&playing&&planRScenarioRouteAllowed(content)&&
            !PlanRBenchmarkRequest.running&&!PlanJBenchmarkRequest.running
        fun toast(text:String){android.widget.Toast.makeText(context,text,android.widget.Toast.LENGTH_LONG).show()}
        if(planA23ReplayProbePreparing||!available()||busy||planRPreparationActive||benchmarkSeekPending){
            toast("Start a local recorded replay and finish other playback actions first.");return
        }
        fun canPrepareSample() = benchmarkVideoProtection == "CLEAR" && ArchiveCompositionSourcePolicy.canPreparePlayerProbe(
            protectedRollingSceneActive, tiles.map { it.feed.sourceStream })
        if (!canPrepareSample()) {
            toast("This replay cannot supply a clear comparison sample. Playback will continue in Media3.")
            return
        }
        val contentId=checkNotNull(content)
        val token=java.util.UUID.randomUUID().toString()
        val sample=java.io.File(context.cacheDir,"a23-$token.fmp4")
        val extraSample=java.io.File(context.cacheDir,"a23-$token-extra.fmp4")
        val audioSample=java.io.File(context.cacheDir,"a23-$token-programme.fmp4")
        val switchSample=java.io.File(context.cacheDir,"a23-$token-switch.fmp4")
        val renditionSample=java.io.File(context.cacheDir,"a23-$token-rendition.fmp4")
        val adaptiveSamples=java.io.File(context.cacheDir,"a23-$token-adaptive")
        planA23ReplayProbePreparing=true
        layoutSheetOpen=false
        scope.launch {
            var launched=false
            var retiring:FeedPlayer?=null
            try{
                val first=tiles.singleOrNull()
                if(first!=null){
                    val feed=first.feed
                    val channel=first.channel
                    val neighbour=kotlinx.coroutines.withTimeout(15_000L){channelsOf(contentId)}
                        .firstOrNull { it!=channel } ?: throw IOException("No second replay feed available")
                    check(available()&&canPrepareSample()&&tiles.singleOrNull()===first&&first.feed===feed&&first.channel==channel) {
                        "Replay changed during comparison setup"
                    }
                    val requested=listOf(channel,neighbour)
                    val failureRevision=playbackActionErrorRevision
                    check(planRScenarioSelect(contentId,requested)){"Second replay feed unavailable"}
                    val requestedSet=requested.toSet()
                    kotlinx.coroutines.withTimeout(60_000L){
                        while(true){
                            check(available()&&first in tiles&&first.feed===feed&&tiles.all{it.channel in requestedSet}){
                                "Replay changed during comparison setup"
                            }
                            if(tiles.map{it.channel}.toSet()==requestedSet&&planRScenarioPlaybackReady(2))break
                            check(!planA22SelectionSettled||playbackActionErrorRevision==failureRevision){
                                "Could not prepare the comparison feeds"
                            }
                            kotlinx.coroutines.delay(50L)
                        }
                    }
                }
                val exactHost=checkNotNull(singleDecoderScenePlayer){"Clear replay decoder unavailable"}
                val exactSession=checkNotNull(exactHost.archiveSceneSession){"Clear replay sample unavailable"}
                val exactCodec=checkNotNull(exactHost.activeVideoDecoderName)
                val selected=tiles.map{it.id to it.feed}
                fun admitted()=available()&&canPrepareSample()&&singleDecoderScenePlayer===exactHost&&exactHost.archiveSceneSession===exactSession&&
                    exactHost.activeVideoDecoderHardware=="hardware YES"&&observedActiveVideoDecoders==1&&
                    selected.size>=2&&tiles.map{it.id to it.feed}==selected&&tiles.all{it.feed.sourceStream.licenseUrl==null}&&
                    !busy&&!planRPreparationActive&&!benchmarkSeekPending
                check(admitted()){"Comparison needs a clear replay using one hardware decoder"}
                val position=exactHost.player.currentPosition.coerceAtLeast(0L)
                val number=exactSession.segmentAt(position*1000L)
                var capturedExtraGroup:Int?=null
                kotlinx.coroutines.withTimeout(20_000L){
                    kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO){
                        // Keep the exact clear video group isolated from
                        // the optional commentary comparison.
                        exactSession.initializationLease().use{init->
                            exactSession.segmentLease(number).use{media->
                                require(init.size.toLong()+media.size in 1L..32_000_000L){"Replay sample exceeds probe budget"}
                                sample.outputStream().use{out->
                                    init.writeTo(out,0,init.size);media.writeTo(out,0,media.size)
                                }
                            }
                            for (extraGroup in listOf(number+1,number-1,number+2)) {
                                val cached=exactSession.cachedProbeSegment(extraGroup)?:continue
                                cached.use{media->
                                    if(init.size.toLong()+media.size in 1L..32_000_000L){
                                        try{
                                            extraSample.outputStream().use{out->
                                                init.writeTo(out,0,init.size);media.writeTo(out,0,media.size)
                                            }
                                        }catch(_:java.io.IOException){extraSample.delete()}
                                    }
                                }
                                if(extraSample.isFile){capturedExtraGroup=extraGroup;break}
                            }
                        }
                    }
                }
                val programme=exactHost.installedArchiveProgrammeLabel
                val audioCodec=exactHost.activeArchiveAudioDecoderName
                val network=DefaultNetworkEpoch.snapshot()
                var programmeOffsetUs:Long?=null
                val audioDisposition=when {
                    programme==null || audioCodec==null || exactHost.observedAudioDecoderCount!=1 -> "PROGRAMME_CODEC_UNAVAILABLE"
                    else -> try {
                        val disposition=kotlinx.coroutines.withTimeoutOrNull(8_000L){
                            programmeOffsetUs=kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO){
                                exactSession.copyProgrammeProbeAudio(programme,number,audioSample)
                            }
                            if(programmeOffsetUs==null) "NO_ELIGIBLE_CLEAR_AAC_EXCERPT" else "AVAILABLE"
                        }
                        when {
                            !admitted() || exactHost.installedArchiveProgrammeLabel!=programme ||
                                exactHost.activeArchiveAudioDecoderName!=audioCodec || DefaultNetworkEpoch.snapshot()!=network ->
                                    "PROGRAMME_OWNER_OR_ROUTE_CHANGED"
                            else -> disposition?:"PROGRAMME_READ_DEADLINE"
                        }
                    } catch(cancelled:kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch(_:Exception) { "PROGRAMME_SAMPLE_READ_FAILED" }
                }
                if(audioDisposition!="AVAILABLE")audioSample.delete()
                var rejectedBytes: Long? = null
                val switchSlot = tiles.indexOfLast { !it.audible && it.feed.sourceStream.profileLabel != programme }
                val switchDisposition=try{
                    kotlinx.coroutines.withTimeoutOrNull(15_000L){
                        capturePlayerSwitchProbe(contentId,exactSession,number,programme,switchSample,::admitted)
                    }?:"REPLACEMENT_CAPTURE_DEADLINE"
                }catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
                catch (e: app.grandvisor.tiled.HevcArchiveVodSession.ProbeSizeException) {
                    rejectedBytes = e.bytes
                    "REPLACEMENT_SIZE_LIMIT"
                }
                catch (_: java.net.SocketTimeoutException) { "REPLACEMENT_NETWORK_TIMEOUT" }
                catch (_: java.io.IOException) { "REPLACEMENT_IO_FAILED" }
                catch (_: IllegalArgumentException) { "REPLACEMENT_INPUT_REJECTED" }
                catch (_: IllegalStateException) { "REPLACEMENT_SESSION_UNAVAILABLE" }
                catch (_: Exception) { "REPLACEMENT_CAPTURE_FAILED" }
                val switchBytes = rejectedBytes ?: switchSample.length()
                if(switchDisposition!="AVAILABLE")switchSample.delete()
                val switchCutoverUs=exactSession.probeGroupDurationUs(number)?:-1L
                val captureEvidence=JSONObject().put("result","NO_COMPATIBLE_RENDITION")
                val renditionHeight=try {
                    kotlinx.coroutines.withTimeout(25_000L) {
                        capturePlayerRenditionProbe(exactSession,number,programme,renditionSample,
                            adaptiveSamples,sample,capturedExtraGroup,extraSample,captureEvidence,::admitted)
                    }
                } catch(timeout:kotlinx.coroutines.TimeoutCancellationException) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    captureEvidence.put("result","CAPTURE_TIMEOUT")
                    null
                } catch(cancelled:kotlinx.coroutines.CancellationException) { throw cancelled }
                catch(e:Exception) {
                    captureEvidence.put("failureClass",e.javaClass.simpleName).put("result","CAPTURE_ERROR")
                    null
                }
                if(renditionHeight==null)renditionSample.delete()
                check(admitted()){"Replay changed before probe"}
                val sourceHeights = exactSession.sourceLabels.map {
                    exactSession.actualSourceDimensions.getValue(it).second
                }.toIntArray()
                val firstRenditionHeight = sourceHeights.firstOrNull { it != renditionHeight }
                    ?: exactSession.sourceDisplayHeight
                val sourceIdentity = java.security.MessageDigest.getInstance("SHA-256").digest(
                        org.json.JSONArray(listOf(contentId,number,programme,org.json.JSONArray(exactSession.sourceLabels),
                            exactSession.codedWidth,exactSession.codedHeight)).toString().toByteArray()
                    ).joinToString("") { "%02x".format(java.util.Locale.ROOT,it) }
                retiring=exactHost
                exactHost.setProtectedCompositionVideoRole(false,1,1)
                check(exactHost.awaitVideoDecoderRelease(3_000L)&&observedActiveVideoDecoders==0){"Main decoder retirement unconfirmed"}
                check(tiles.map{it.id to it.feed}==selected){"Replay changed during retirement"}
                stopAll()
                PlanA23ReplayProbeReturn.remember(context,token)
                context.startActivity(android.content.Intent(context,PlanA23ReplayProbeActivity::class.java)
                    .putExtra("token",token).putExtra("codec",exactCodec)
                    .putExtra("thermalPlaybackAdaptation", settings.thermalPlaybackAdaptation)
                    .putExtra("thermalPolicyGenerationNs", VideoThermalBudget.policy.generationNs)
                    .putExtra("adaptiveCapture",captureEvidence.toString())
                    .putExtra("audioDisposition",audioDisposition)
                    .putExtra("audioCodec",audioCodec.takeIf{audioDisposition=="AVAILABLE"})
                    .putExtra("programmeOffsetUs",programmeOffsetUs?:Long.MIN_VALUE)
                    .putExtra("sourceIdentity",sourceIdentity)
                    .putExtra("switchDisposition",switchDisposition)
                    .putExtra("switchBytes", switchBytes).putExtra("switchGroup", number + 1)
                    .putExtra("switchSlot", switchSlot)
                    .putExtra("switchCutoverUs",switchCutoverUs)
                    .putExtra("renditionHeight",renditionHeight?:0)
                    .putExtra("firstRenditionHeight", firstRenditionHeight)
                    .putExtra("sourceHeights", sourceHeights)
                    .putExtra("feedCount",selected.size).putExtra("replayPositionMs",position).putExtra("group",number)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                launched=true
            }catch(error:Exception){
                if(retiring!=null&&singleDecoderScenePlayer===retiring)stopAll()
                toast("Replay player comparison could not start: "+(if(error is kotlinx.coroutines.TimeoutCancellationException)
                    "setup timed out" else error.message?.let(DiagnosticRedaction::redact)?.take(120)?:error.javaClass.simpleName))
            }finally{
                if(!launched){sample.delete();extraSample.delete();audioSample.delete();switchSample.delete();renditionSample.delete();adaptiveSamples.deleteRecursively();PlanA23ReplayProbeReturn.remember(context,null)}
                planA23ReplayProbePreparing=false
            }
        }
    }

    internal suspend fun planRScenarioChannels(contentId:Long):List<Channel> =
        channelsOf(contentId)

    /** A2 matched cold metadata intervention. No active archive consumer is
     * permitted; retire the exact optional picker producer before invalidating
     * the cache generation. Identical intervention in both arms. */
    internal suspend fun planA2ResetIdleMetadata(contentId:Long):Boolean {
        val owner=benchmarkPlaybackOwner ?: return false
        fun eligible()=PlanRBenchmarkRequest.running && planRScenarioRouteAllowed(contentId) &&
            benchmarkPlaybackOwner===owner && owner.archiveSceneSession==null && picker==null &&
            planRScenarioPlaybackReady(1)
        if(!eligible())return false
        val oldWarm=pickerWarmupJob
        cancelPickerWarmup()
        if(oldWarm!=null&&kotlinx.coroutines.withTimeoutOrNull(500L){oldWarm.join();true}!=true)return false
        if(!eligible()||pickerWarmupJob!=null)return false
        finiteArchiveMetadataReuse.clear()
        return true
    }

    internal fun planRScenarioSelect(contentId:Long,channels:List<Channel>,allowClearProjection:Boolean=false):Boolean {
        if(!planRScenarioRouteAllowed(contentId)||busy||planRPreparationActive||benchmarkSeekPending||
            channels.isEmpty()||channels.size>feedSelectionLimit||channels.distinct().size!=channels.size)return false
        val current=tiles.map{it.channel}
        if(channels.any{it !in current&&it !in channelsByContent[contentId].orEmpty()})return false
        val freed=tiles.filter{it.channel !in channels}.sortedBy{it.audible}
        if(freed.any{it.audible})return false
        val adds=channels.filter{it !in current}
        if(freed.isNotEmpty()||adds.isNotEmpty()) {
            val actionTrace = traceSelection(contentId,channels,"SCRIPTED_SELECTION")
            applyPickedFeedBatch(contentId,freed,adds,false,actionTrace,allowClearProjection)
        }
        return true
    }

    internal data class A22RapidDispatch(val admitted:Boolean,val preparationObserved:Boolean,val seekIssued:Boolean)
    /** Exercise the same latest-intent offer owner as ordinary picker clicks.
     * No decoder handoff is forcibly superseded by diagnostics. */
    internal suspend fun planA22ScenarioRapidSelect(contentId:Long,first:List<Channel>,final:List<Channel>,seekMs:Long,guard:()->Unit):A22RapidDispatch {
        fun eligible()=PlanRBenchmarkRequest.running&&planRScenarioRouteAllowed(contentId)
        if(!eligible()||!planRScenarioSelect(contentId,first,allowClearProjection=true))return A22RapidDispatch(false,false,false)
        val deadline=android.os.SystemClock.elapsedRealtime()+1_000L
        while(eligible()&&busy&&!archiveCompositionStarting&&android.os.SystemClock.elapsedRealtime()<deadline){
            guard();kotlinx.coroutines.delay(20L)
        }
        guard()
        val preparing=archiveCompositionStarting
        if(!eligible()||compositionHandoffOwner!=null||compositionReleaseGateOwner!=null||
            final.isEmpty()||final.size>feedSelectionLimit||final.distinct().size!=final.size)
            return A22RapidDispatch(false,preparing,false)
        val current=tiles.map{it.channel}
        if(final.any{it !in current&&it !in channelsByContent[contentId].orEmpty()})
            return A22RapidDispatch(false,preparing,false)
        val freed=tiles.filter{it.channel !in final}
        if(freed.any{it.audible})return A22RapidDispatch(false,preparing,false)
        // Seek via the normal coalescing path while preparation really exists.
        applyPickedFeedBatch(contentId,freed,final.filter{it !in current},false,
            traceSelection(contentId,final,"A22_RAPID_SUPERSESSION"), allowClearProjection = true)
        // Batch commit deliberately cancels stale seeks belonging to the old
        // selection. Dispatch the seek against the latest admitted owner.
        val seekDeadline=android.os.SystemClock.elapsedRealtime()+5_000L
        while(eligible()&&tiles.map{it.channel}.toSet()!=final.toSet()&&android.os.SystemClock.elapsedRealtime()<seekDeadline){
            guard();kotlinx.coroutines.delay(25L)
        }
        guard()
        val issued=eligible()&&tiles.map{it.channel}.toSet()==final.toSet()
        if(issued)seekTo(seekMs)
        return A22RapidDispatch(true,preparing,issued)
    }

    /** Explicit diagnostic through the real picker dispatcher, not the
     * batch-only scenario route. Cold vs bounded warm dwell retains the
     * same requested selection and owner. No additional authorization. */
    internal suspend fun planVScenarioPickerSelect(contentId:Long,channels:List<Channel>,
        dwellMs:Long,warm:Boolean,expirePrepared:Boolean=false):Boolean {
        fun reject(reason: String): Boolean {
            android.util.Log.i("PitwallPlanT", "PICKER_ADMISSION result=REJECTED reason=$reason")
            return false
        }
        // A background prune can start between observing the new layout and
        // opening the next picker. Let the ordinary selection path arbitrate
        // that exact owner. Seeks, other preparations and route changes still fail.
        fun blocked(): String? = when {
            !PlanRBenchmarkRequest.running || !planRScenarioRouteAllowed(contentId) -> "ROUTE"
            busy -> "BUSY"
            benchmarkSeekPending -> "SEEK"
            planRPreparationActive && currentCameraRetirement(contentId) == null -> "PREPARING"
            else -> null
        }
        blocked()?.let { return reject("OPEN_$it") }
        if (picker != null) return reject("PICKER_ACTIVE")
        if (dwellMs !in 0L..2_500L || channels.isEmpty() || channels.size > feedSelectionLimit ||
            channels.distinct().size != channels.size) return reject("INVALID_SELECTION")
        val current=tiles.map{it.channel}
        val catalogue=channelsByContent[contentId].orEmpty()
        if(channels.any{it !in current&&it !in catalogue})return reject("CATALOGUE")
        val removed=tiles.filter{it.channel !in channels}
        if(removed.any{it.audible})return reject("PROGRAMME_REMOVAL")
        val original=tiles.map{it.id to it.feed}
        cancelPickerWarmup()
        pickerWarmupAttempts=0
        val sheet=FeedPicker(contentId,titles[contentId].orEmpty(),false)
        sheet.channels=catalogue
        sheet.removing.addAll(removed.map{it.channel})
        sheet.selected.addAll(channels.filter{it !in current})
        picker=sheet
        sheet.undoReservation=reservePickerUndo(sheet)
        prioritizeCameraEdit(contentId)
        try {
            if(warm)warmPickedMetadata(sheet,allowDiagnosticWarm=true)
            if(dwellMs>0)kotlinx.coroutines.delay(dwellMs)
            if(expirePrepared){
                if(!warm)return reject("NO_WARMUP")
                val obsolete=pickerWarmupJob
                cancelPickerWarmup()
                if(obsolete!=null&&kotlinx.coroutines.withTimeoutOrNull(250L){obsolete.join();true}!=true)
                    return reject("WARMUP_DRAIN")
                finiteArchiveMetadataReuse.discardUnusedPickerWarmups()
                if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanT","PICKER_WARM result=EXPLICIT_WARM_INVALIDATION")
            }
            if(picker!==sheet || tiles.map{it.id to it.feed}!=original) return reject("STALE_PICKER")
            blocked()?.let { return reject("APPLY_$it") }
            watchPicked(scripted = true)
            return true
        } finally {
            if(picker===sheet)closePicker()
        }
    }

    internal val planRScenarioLayoutReady get()=layoutDone==layoutRequest&&tiles.all{it.hasLayoutSlot}
    /** Called at action boundaries, not every sample or rendered frame. */
    internal fun captureClearRemoval(): PlanSVisualEvidence.Removal? {
        val host = singleDecoderScenePlayer ?: return null
        val atlas = host.installedArchiveAtlas ?: return null
        if (!isInstalledClearSceneOwner(host,atlas) || !selectionMatchesInstalledAtlas(atlas)) return null
        return PlanSVisualEvidence.Removal(atlas, tiles.associate { it.id to it.feed.sourceStream.profileLabel })
    }

    internal fun planSVisualEvidence(removal: PlanSVisualEvidence.Removal? = null): PlanSVisualEvidence.Result {
        if (!planRScenarioLayoutReady || tiles.any { it.layoutMotion?.isActive == true })
            return PlanSVisualEvidence.Result(PlanSVisualEvidence.Verdict.UNVERIFIED, "LAYOUT_NOT_SETTLED")
        val composed = singleDecoderSceneActive || protectedRollingSceneActive
        val owner = benchmarkPlaybackOwner
        val atlas = owner?.let(::installedAtlasFor)
        val scene = try { atlas?.let { videoScene(canvasW, canvasH, it) } }
        catch (_: IllegalArgumentException) {
            return PlanSVisualEvidence.Result(PlanSVisualEvidence.Verdict.FAIL, "INVALID_SCENE_MAPPING")
        }
        val windows = tiles.map {
            PlanSVisualEvidence.ExpectedWindow(it.id, it.feed.sourceStream.profileLabel, it.x, it.y, it.w, it.h)
        }
        val retainedClose = removal != null && owner != null && atlas != null &&
            isInstalledClearSceneOwner(owner,atlas) && selectionMatchesInstalledAtlas(atlas) &&
            removal.matches(atlas,windows,scene,submittedClearScene)
        return PlanSVisualEvidence.check(canvasW, canvasH, windows, atlas, scene,
            owner?.sceneCodecCorrelation?.atlasFence?.submittedGeneration(), composed,
            activeClearProjection(atlas) != null || retainedClose)
    }

    internal fun planRScenarioPlaybackReady(expectedCount:Int,allowRetainedDiagnosticFailure:Boolean=false):Boolean {
        val owner=benchmarkPlaybackOwner?:return false
        if (expectedCount > 1 && pickerAvcMoving(Long.MIN_VALUE)) {
            return !busy && !planRPreparationActive && !benchmarkSeekPending && singleDecoderFailure == null &&
                planRScenarioLayoutReady && tiles.size == expectedCount && owner.player.isPlaying &&
                tiles.all { avcHandoff.rendition(it.feed.sourceStream.profileLabel) != null }
        }
        val atlas = installedAtlasFor(owner)
        if ((expectedCount > 1 && atlas == null) || (atlas != null &&
                owner.sceneCodecCorrelation.atlasFence.submittedGeneration() != atlas.generation)) return false
        return !busy&&!planRPreparationActive&&!benchmarkSeekPending&&(singleDecoderFailure==null||allowRetainedDiagnosticFailure)&&
            planRScenarioLayoutReady&&tiles.size==expectedCount&&observedActiveVideoDecoders==1&&
            owner.hasRenderedFirstFrame&&owner.player.isPlaying&&
            (expectedCount==1||singleDecoderSceneActive||protectedRollingSceneActive)&&
            tiles.all{actualSourceRendition(it.feed.sourceStream.profileLabel)!=null}
    }

    internal fun planRScenarioVisuals(mode:LayoutMode,map:MapMode,tower:Boolean):Boolean {
        if(mode !in listOf(LayoutMode.GRID,LayoutMode.FEATURED,LayoutMode.TV)||
            mode==LayoutMode.TV&&map!=MapMode.TRACK&&map!=MapMode.OFF)return false
        if(layoutMode==mode&&mapMode==map&&towerOpen==tower)return true
        val startTower=tower&&!towerOpen
        // The same live state and layout solver as ordinary controls, but
        // never write default/saved layout or overlay preference values.
        layoutMode=mode
        mapMode=map
        towerOpen=tower
        if(startTower)timing?.let(::loadSpeeds)
        handPlaced=false
        layoutRequest++
        return true
    }

    internal val planRPreparationActive get()=archiveCompositionStarting||compositionHandoffOwner!=null||qualityRestartPending
    /** A recoverable diagnostic fallback is settled only once the ordinary
     * selection/retry/release owners have no more pending effects. */
    // One visible tile can still be a projection of a larger decoder input.
    internal fun a401SingleReady(): Boolean {
        if (!planA22SelectionSettled || cameraUndoJob?.isActive == true ||
            cameraPublication != null || compositionHandoffOwner != null || !planRScenarioPlaybackReady(1)) return false
        val owner = benchmarkPlaybackOwner ?: return false
        if (owner.archiveVideoGraph == null) return !singleDecoderSceneActive && observedActiveVideoDecoders == 1
        val installed = installedAtlasFor(owner) ?: return false
        val survivor = tiles.singleOrNull() ?: return false
        return !owner.singleVideoRetirementFailed && observedActiveVideoDecoders == 1 && installed.encodedSlots == 1 &&
            installed.sourceLabels.singleOrNull() == survivor.feed.sourceStream.profileLabel &&
            owner.archiveSceneSession?.sourceLabels == installed.sourceLabels
    }

    internal val planA22SelectionSettled get()=!busy&&!planRPreparationActive&&!benchmarkSeekPending&&
        compositionReleaseGateOwner==null&&selectionTransitions.pending==null&&!playbackWork.retryPending
    internal fun planA22AcknowledgeSettledSingle(contentId:Long,revision:Long):Boolean {
        if(!PlanRBenchmarkRequest.running||!planRScenarioRouteAllowed(contentId)||!planA22SelectionSettled||
            playbackActionErrorRevision!=revision||protectedRollingSceneActive||
            singleDecoderSceneActive && (!planA26AdaptiveReady || benchmarkPlaybackOwner?.installedArchiveAtlas?.encodedSlots != 1) ||
            !planRScenarioPlaybackReady(1,true))return false
        // Error revision and lastPlaybackActionError remain observable. The
        // diagnostic may re-enter a normal single-feed baseline, not claim the
        // failed composition succeeded or hide the user-facing error.
        singleDecoderFailure=null
        return true
    }
    internal var planRHostGeneration=0L
        private set
    internal var planRHostInstalledAtMs=0L
        private set
    internal fun restartPlanRPlayback(targetMs:Long,fixedTransportAnchor:Boolean=false):Boolean {
        val leader=leaderTile()?:return false
        if(planRPreparationActive||castingActive||inPip||externalDisplayActive||isLive||decoderMode!=DecoderMode.SINGLE||tiles.any{it.contentId!=leader.contentId})return false
        if(tiles.size==1){
            if (singleDecoderSceneActive || protectedRollingSceneActive)
                stopProtectedCompositionPresentation(restorePositionOverride = targetMs)
            else leader.feed.restartForPlanR(targetMs)
            recordBenchmarkSeekDispatch(targetMs)
            positionMs=targetMs
        }else if(fixedTransportAnchor && singleDecoderSceneActive && benchmarkPlaybackOwner?.archiveSceneSession!=null){
            val session=benchmarkPlaybackOwner?.archiveSceneSession ?: return false
            val target=PlanVTransportAnchor.exact(targetMs,session.durationUs) ?: return false
            recordBenchmarkSeekDispatch(target)
            startArchiveSingleDecoderComposition(leader.contentId,diagnosticAnchorMs=target)
        }else{
            seekToNow(targetMs)
            if(!archiveCompositionStarting)startArchiveSingleDecoderComposition(leader.contentId)
        }
        return true
    }
    private fun seekToNow(targetMs: Long) {
        castTimingClockProbe.invalidate()
        googleTimingClockProbe.invalidate()
        if (bakedRecoveryPending) releaseCastRelay()
        val pendingBakedRestart = playbackWork.castRestartJob?.isActive == true || bakedQualityRestartPending
        cancelCastQualityRestart()
        playbackWork.cancelCastRestart()
        // An explicit seek supersedes even the first uninstalled native
        // Cast candidate. Never apply it only to the unrelated local clock.
        (nativeComposedCast ?: preparingNativeCast)?.let { session ->
            val target = if (session.durationMs > 0) targetMs.coerceIn(0, session.durationMs) else targetMs.coerceAtLeast(0)
            prepareNativeComposedCast(tiles.toList(), target)
            return
        }
        val restartBaked = bakedCastSession != null || pendingBakedRestart
        if (bakedCastSession != null) releaseCastRelay()
        if (castingActive) {
            val target = if (durationMs > 0) targetMs.coerceIn(0L, durationMs) else targetMs.coerceAtLeast(0L)
            remoteCastClock.update(target, playing && reconnectingDirect == null, playbackSpeed, durationMs)
            if (reconnectingDirect != null && directCast == null) { positionMs=target; showChrome(); return }
            if (localChosen) localConnection?.send(app.grandvisor.cast.local.FcastProtocol.SEEK, JSONObject().put("time", target / 1000.0))
            else if (!googleHasPlayed && googleLoadId.isNotEmpty()) {
                googlePendingControls.seek(googleLoadId, target)
                if (!googleLoading) ownedGoogleRemoteClient()?.let { applyGoogleOwnedPlaybackSettings(it) }
            } else ownedGoogleRemoteClient()?.seek(target)
            if (castPlaybackHandedOff) { positionMs = target; showChrome(); return }
        }
        val restartRollingComposition = composedArchiveOriginMs != null && decoderMode == DecoderMode.SINGLE
        // A buffered protected replay seek can reuse the existing video/DRM
        // owner and the exact composed window instead of rebuilding its media.
        if(restartRollingComposition&&!archiveCompositionStarting&&!castingActive&&!castPlaybackHandedOff){
            val host=protectedCompositionHost?.feed
            val clock=protectedCompositionAudioMaster?.feed
            val origin=composedArchiveOriginMs
            if(host!=null&&clock!=null&&origin!=null&&host.canSeekBufferedProtectedArchive(targetMs,origin)&&
                clock.canSeekBufferedPosition(targetMs)){
                clock.seekFromControls(targetMs)
                host.seekBufferedProtectedArchive(targetMs,origin)
                tiles.filter{it.feed!==host&&it.feed!==clock}.forEach{it.feed.seekFromControls(targetMs)}
                positionMs=targetMs;recordBenchmarkSeekDispatch(targetMs);showChrome();return
            }
        }
        // Build 694: a seek from 0 to 920734ms during preflight left the
        // HLS selector fetching old 5760ms fragments until its 30s timeout.
        // Restart that capture immediately at the selected archive clock,
        // before decoder handoff, for both clear and protected HEVC.
        val restartPreflightComposition = ArchiveBufferPolicy.restartPreflightOnSeek(
            starting = archiveCompositionStarting,
            captureActive = playbackWork.captureJob?.isActive == true,
            hasComposedHost = protectedCompositionHost != null || nativeArchiveTiles.isNotEmpty(),
            isSingleDecoder = decoderMode == DecoderMode.SINGLE)
        if (composedArchiveOriginMs != null || restartPreflightComposition) {
            // Unlike the finite clear archive, a rolling protected DASH window
            // must be rebuilt for a distant seek. Keep the actual selected TV,
            // featured or named arrangement while changing only media ownership.
            // Resetting to GRID here used to silently discard user layouts.
            stopProtectedCompositionPresentation()
        }
        val leader = leaderTile() ?: return
        // A live stream's length can be unknown; then only the start bounds the seek (the player
        // stops at the live edge itself). Clamping to an unknown length sent skips back to 0.
        val duration = leader.feed.player.duration.takeIf { it > 0 } ?: durationMs.takeIf { it > 0 }
        val target = if (duration != null) targetMs.coerceIn(0L, duration) else targetMs.coerceAtLeast(0L)
        val clearOwner=singleDecoderScenePlayer
        val spliceSeekSource=clearOwner?.archiveSpliceSeekSource(target)
        if (clearOwner != null && spliceSeekSource != null) {
            val previous = clearSceneBinding
            val projection = activeClearProjection(clearOwner.installedArchiveAtlas)
            val selected = tiles.toList()
            val labels = selected.map { it.feed.sourceStream.profileLabel }
            val programme = selected.singleOrNull { it.audible }?.feed?.sourceStream?.profileLabel
            val sameFeeds = archiveSeekMatchesSelection(labels, spliceSeekSource.sourceLabels)
            val sameProjection = projection != null &&
                previous != null && previous.atlas.sourceLabels == spliceSeekSource.sourceLabels &&
                previous.tiles.matches(selected.map { it.id to it.feed.sourceStream.profileLabel })
            if (programme == null || !clearOwner.ownsArchiveSeekProgramme(programme) ||
                !sameFeeds && !sameProjection) {
                recordPlaybackActionError("SPLICE_SEEK_SELECTION", "Programme or camera mapping changed")
                message = "The replay changed before the seek could be applied."
                return
            }
            try {
                clearOwner.seekArchiveSplice(spliceSeekSource, target, programme)
                if (sameFeeds) bindInstalledClearScene(clearOwner, selected)
                else {
                    val atlas = checkNotNull(clearOwner.installedArchiveAtlas)
                    clearSceneBinding = checkNotNull(previous).copy(atlas = atlas)
                    val restoredProjection = checkNotNull(projection).copy(generation = atlas.generation)
                    clearProjection = restoredProjection
                    selected.singleOrNull { it.feed === clearOwner }?.let {
                        scheduleCameraRetirement(it, restoredProjection)
                    }
                    submittedClearScene = null
                    stableClearScene = null
                    selectionTransitions.publishInstalled(clearSceneBinding)
                }
                layoutRequest++
                positionMs = target
                recordBenchmarkSeekDispatch(target)
                showChrome()
            } catch (error: Exception) {
                recordPlaybackActionError("SPLICE_SEEK_RESTORE", error.javaClass.simpleName)
                message = "Could not seek the composed replay. Retry."
            }
            return
        }
        // Use the actual composed host (including layout/Cast handoff), not
        // a stale selected tile. Only the committed seek advances its epoch.
        if (singleDecoderSceneActive) singleDecoderScenePlayer?.prioritizeArchiveSeek(target)
        val shift = target - leader.feed.player.currentPosition
        // A restored rolling host has a different timeline from the parked
        // sources. Do not preserve stale window-relative offsets on a replay
        // rebuild; every authorized source must seek to the exact programme
        // target before capture. Ordinary live offsets still use their
        // established timeline-relative synchronization.
        tiles.filter { if (directAvcRoute()) it === leader else nativeArchiveTiles.isEmpty() || it === protectedCompositionHost }.forEach {
            val position=if(!isLive&&(restartRollingComposition||restartPreflightComposition))target
                else (it.feed.player.currentPosition+shift).coerceAtLeast(0L)
            it.feed.seekFromControls(position)
        }
        if(restartRollingComposition||restartPreflightComposition)
            resumeLocalSingleFallback(tiles.toList(),tiles.firstOrNull{it.audible})
        positionMs = target
        recordBenchmarkSeekDispatch(target)
        if (restartPreflightComposition) android.util.Log.i("GrandVisorSingleDecoder",
            "F1_PREFLIGHT_SEEK_RESTART phase=BEFORE_HANDOFF targetMs=" +
                target + " content=" + leader.contentId)
        if (restartRollingComposition || restartPreflightComposition)
            startArchiveSingleDecoderComposition(leader.contentId)
        if (restartBaked) playbackWork.scheduleCastRestart(scope) {
            if (leaderTile() === leader && !castingActive) prepareFullSceneCast(false)
        }
        showChrome()
    }

    fun goLive() {
        invalidateReplayPreviewWork()
        cancelCastQualityRestart()
        cancelControlSeek()
        if (nativeComposedCast != null || preparingNativeCast != null) {
            prepareNativeComposedCast(tiles.toList(), liveEdge = true); return
        }
        if (castPlaybackHandedOff || castingActive) {
            if (durationMs > 0L) seekTo(durationMs)
            else message = "The receiver has not reported its live window yet."
            return
        }
        if (composedArchiveOriginMs!=null || archiveCompositionStarting) {
            val player=leaderTile()?.feed?.player ?: return
            val timeline=player.currentTimeline
            val index=player.currentMediaItemIndex
            val target=if (!timeline.isEmpty&&index in 0 until timeline.windowCount)
                timeline.getWindow(index,Timeline.Window()).defaultPositionMs else C.TIME_UNSET
            if (target!=C.TIME_UNSET&&target>=0L) seekTo(target)
            else message="The live programme window is not ready yet."
            return
        }
        tiles.forEach { it.feed.playerOrNull?.seekToDefaultPosition() }
        showChrome()
    }

    /**
     * Runs twice a second. Followers of the same content line up with the leader by stream clock
     * when both streams carry one, else by position. Far off: jump. Slightly off: play a little
     * faster or slower until caught up, the way eXViewer does.
     */
    private var lastCastSenderDiagnosticMs = 0L

    fun syncTick() {
        singleDecoderScenePlayer?.observeSteadyArchiveFreePool(settings.steadyArchiveFreeTrimTrial &&
            !castControllerOnly && !castingActive && !castBusy && !externalDisplayActive)
        if (castControllerOnly) {
            bakedCastSession?.let { baked ->
                val feed = singleDecoderScenePlayer
                if (feed != null) {
                    feed.playerOrNull?.volume = 0f
                    when (baked.producerPressure(android.os.SystemClock.elapsedRealtime(), playing)) {
                        app.grandvisor.cast.BakedProducerPressure.State.HOLD -> {
                            if (playing) {
                                if (pressurePausedFeed !== feed) {
                                    pressurePausedFeed = feed
                                    android.util.Log.i("PitwallCast", "BAKED_PRODUCER_PRESSURE state=HOLD ${baked.health()}")
                                }
                                // A play command or another synchronization tick
                                // must not accidentally defeat the producer hold.
                                feed.playerOrNull?.playWhenReady = false
                            }
                        }
                        app.grandvisor.cast.BakedProducerPressure.State.RUN -> {
                            if (pressurePausedFeed === feed) {
                                pressurePausedFeed = null
                                feed.playerOrNull?.playWhenReady = playing
                                android.util.Log.i("PitwallCast", "BAKED_PRODUCER_PRESSURE state=RESUME ${baked.health()}")
                            }
                        }
                        app.grandvisor.cast.BakedProducerPressure.State.EXPIRED -> {
                            recoverBakedPressure(baked)
                            return
                        }
                    }
                }
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (DiagnosticLogs.recording && now - lastCastSenderDiagnosticMs >= 5_000L) {
                lastCastSenderDiagnosticMs = now
                android.util.Log.i("PitwallCast", "CAST_SENDER_OWNERS uptimeMs=$now handedOff=$castPlaybackHandedOff baked=${bakedCastSession != null} feeds=${tiles.size} " +
                    tiles.joinToString(";") { "tile=${it.id},${it.feed.castSenderFields()}" })
            }
        }
        if (castPlaybackHandedOff) {
            positionMs = remoteCastClock.positionMs()
            tiles.forEach { it.feed.suspendForRemotePlayback(true) }
            if (++saveTicks % 10 == 0) saveWatch()
            return
        }
        val leaderTile = leaderTile() ?: return
        val leader = leaderTile.feed
        if(compositionHandoffOwner!=null&&compositionHandoffOwner===playbackWork.capture){
            // A splice advances the same playback clock while waiting for
            // the boundary. Keep HUD timing current without changing playback.
            val incumbent=singleDecoderScenePlayer
            val programme = protectedCompositionAudioMaster?.feed?.playerOrNull
            if (composedArchiveOriginMs != null && programme?.isPlaying == true &&
                leader.playerOrNull === programme) {
                positionMs = programme.currentPosition
                durationMs = programme.duration.takeIf { it > 0L } ?: 0L
            } else if(videoSplicePreview?.atlas===incumbent?.installedArchiveAtlas&&incumbent!=null){
                positionMs=incumbent.player.currentPosition
                durationMs=incumbent.player.duration.takeIf{it>0L}?:0L
            }
            return
        }
        composedArchiveOriginMs?.let {
            protectedCompositionHost?.let { host ->
                val sourcesMayPlay = ArchiveBufferPolicy.audioMayPlay(playing,
                    host.feed.player.playbackState == Player.STATE_READY, composedArchiveFillingBuffer)
                tiles.filter { it !== host && it.contentId == leaderTile.contentId }
                    .forEach { it.feed.playerOrNull?.playWhenReady = sourcesMayPlay }
                host.feed.playerOrNull?.playWhenReady = playing && pressurePausedFeed !== host.feed && leader.player.playbackState == Player.STATE_READY && !composedArchiveFillingBuffer
            }
        }
        leader.driftMs = null
        leader.setSpeed(1f)
        positionMs = leader.player.currentPosition
        durationMs = leader.player.duration.takeIf { it > 0 } ?: 0L
        isLive = leader.player.isCurrentMediaItemLive
        if (leader.player.playbackState != Player.STATE_READY) return
        // Faster than real time runs into the live edge, where there's nothing more to play.
        if (isLive && playbackSpeed > 1f && durationMs > 0 && durationMs - positionMs < LIVE_EDGE_MS) {
            chooseSpeed(1f)
            message = "Caught up to live, so back to normal speed."
        }
        // Twice a second, so every 10th tick is a save every 5 s.
        if (++saveTicks % 10 == 0) saveWatch()
        watchStrain()

        composedArchiveOriginMs?.let { origin ->
            protectedCompositionHost?.feed?.let { host ->
                host.syncComposedArchivePosition(leader.player.currentPosition - origin,
                    playing && pressurePausedFeed !== host && !composedArchiveFillingBuffer)
            }
        }
        if (directAvcRoute()) return
        val followers = tiles.filter { it !== leaderTile && it !== protectedCompositionHost && it !in nativeArchiveTiles }
        if (followers.isEmpty()) return
        val leaderClock = leader.wallClockMs()
        followers.forEach { tile ->
            val feed = tile.feed
            if (!feed.participatesInClockSync || tile.contentId != leaderTile.contentId ||
                feed.player.playbackState != Player.STATE_READY) {
                feed.driftMs = null
                feed.setSpeed(1f)
                return@forEach
            }
            val clock = feed.wallClockMs()
            val drift = if (leaderClock != null && clock != null) clock - leaderClock
            else feed.player.currentPosition - leader.player.currentPosition
            feed.driftMs = drift

            val correction = FeedSyncPolicy.decide(drift, feed.player.currentPosition, playing)
            feed.setSpeed(correction.speedMultiplier)
            correction.seekPositionMs?.let { feed.player.seekTo(it) }
        }
    }

    fun dismissMessage() {
        message = null
    }

    private var runningTasks = 0
    private var taskMessageOwner: Any? = null

    private fun task(what: String, playbackOffer: Boolean = false, block: suspend () -> Unit):Job =
        taskWithJob(what,playbackOffer,block)

    private fun taskWithJob(what: String, playbackOffer: Boolean = false, block: suspend () -> Unit): Job {
        val run: suspend CoroutineScope.() -> Unit = {
            runningTasks++
            busy = true
            val owner = Any()
            taskMessageOwner = owner
            val progress = "$what..."
            message = progress
            try {
                block()
                if (taskMessageOwner === owner && message == progress) message = null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (taskMessageOwner === owner && message == progress) message = null
                throw cancelled
            } catch (e: Exception) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (playbackOffer) {
                    // No URLs, entitlement, or raw exception messages: the type and
                    // code locations identify a synchronous startup failure safely.
                    val locations = e.stackTrace.take(12).joinToString("|") {
                        "${it.className}.${it.methodName}:${it.lineNumber}"
                    }
                    android.util.Log.e("PitwallPlayback",
                        "event=startup-exception type=${e.javaClass.name} stack=$locations")
                }
                if (taskMessageOwner === owner) {
                    if (playbackOffer) recordPlaybackActionError(what, e.javaClass.simpleName)
                    message = "$what failed: ${e.message}"
                }
            } finally {
                if (taskMessageOwner === owner) taskMessageOwner = null
                runningTasks--
                busy = runningTasks > 0
            }
        }
        return if (playbackOffer) playbackWork.launchOffer(scope, run) else scope.launch(block = run)
    }

    companion object {
        private const val SINGLE_DECODER_AUTO_RETRIES = 2
        const val MAX_AVC_FEEDS = 8
        const val MAX_FEEDS = 4
        const val MAX_SINGLE_DECODER_FEEDS = 24
        private const val MAX_RECENTS = 4
        /** F1 TV's race weekends start with 2018; before that, a season is a set of videos. */
        const val FIRST_WEEKEND_SEASON = 2018
        private const val FIRST_ARCHIVE_SEASON = 1981
        private const val PREF_LAPTOP = "laptopMode"
        private const val PREF_LAPTOP_ASKED = "laptopAsked"
        private const val COMPACT_DP = 600f
        private const val PREF_RADIO = "radioOpen"
        private const val PREF_HELP_SEEN = "helpSeen"
        private const val PREF_RADIO_SPOT = "radioSpot"
        private const val PREF_TOWER = "towerOpen"
        private const val PREF_TOWER_SPOT = "towerSpot"
        private const val PREF_TOWER_OPACITY = "towerOpacity"
        private const val PREF_TOWER_FONT_SCALE = "towerFontScale"
        private const val PREF_SPEED_READOUT_SCALE = "speedReadoutScale"
        private const val PREF_ONBOARD_BADGE_ANCHOR = "onboardBadgeAnchor"
        private const val PREF_ONBOARD_BADGE_X = "onboardBadgeOffsetX"
        private const val PREF_ONBOARD_BADGE_Y = "onboardBadgeOffsetY"
        private const val PREF_ONBOARD_BADGE_OPACITY = "onboardBadgeOpacity"
        private const val PREF_TOWER_LOCKED = "towerLocked"
        private const val PREF_TOWER_RESERVE = "towerReserve"
        private const val PREF_TV_TOWER_WIDTH = "tvTowerWidthShare"
        private const val PREF_RESERVED_TOWER_HEIGHT = "reservedTowerHeightShare"
        const val TOWER_DEFAULT_WIDTH_DP = 380f
        const val TOWER_DEFAULT_HEIGHT_DP = 720f
        const val TOWER_MIN_WIDTH_DP = 100f
        const val TOWER_MIN_HEIGHT_DP = 260f
        const val TOWER_MIN_RESERVED_HEIGHT_DP = 100f
        const val TOWER_MIN_FONT_SCALE = 0.7f
        const val TOWER_MAX_FONT_SCALE = 1.5f
        private const val PREF_SPEED = "playbackSpeed"
        /** The playback speeds on offer. */
        val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        /** This close to the live edge counts as live: speeding up would only run into it. */
        private const val LIVE_EDGE_MS = 30_000L
        /** Clips this far ahead of the picture get transcribed early, so they're ready on time. */
        private const val TRANSCRIBE_AHEAD_MS = 120_000L
        const val NO_WORDS = "(no words recognised)"
        const val PERMISSION_NOTE =
            "Android's speech recogniser needs microphone permission to accept radio audio files."
        private const val TRANSCRIBE_RETRY_MS = 120_000L
        /** A minute of waiting for a stream to say whether it's live. */
        private const val LIVE_CHECK_TRIES = 240

        /** How long the map waits before trying again, after its [attempt]th failure (from 0). */
        internal fun mapRetryDelayMs(attempt: Int): Long = TimingWorkCoordinator.retryDelayMs(attempt)
        /** The feeds' volume while a radio clip plays: silent, so the radio is clear. */
        private const val RADIO_DUCK = 0f
        private const val PREF_RECENTS = "recents"
        private const val PREF_HISTORY = "history"
        private val NO_VIDEO_TIERS = setOf("ANONYMOUS", "REG")
        private const val REMOTE_SKIP_EVERY = 5
        private const val SHRUNK_REACH = 0.8f
        private const val MAX_HISTORY = 300
        private const val MAX_PICKS = 7
        private const val DAY_MS = 86_400_000L
        private val DAY = java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault())
        private const val PREF_LAYOUT = "layout"
        private const val PREF_NAMED_LAYOUTS = "namedLayoutPresetsV1"
        private const val PREF_NAMED_DEFAULT = "namedLayoutDefaultId"
        private const val PREF_NAMED_MIGRATED = "namedLayoutLegacyMigratedV1"
        private const val PREF_DEFAULT_LAYOUT = "defaultLayout"
        private const val PREF_SNAP = "snap"
        private const val PREF_AUTO_RESIZE = "autoResize"
        private const val PREF_MAP_PANEL = "mapPanel"
        private const val PREF_LAPTOP_MAP = "laptopMapPanel"
        /** How much of the width below the hinge the timing tower takes in laptop mode. */
        const val LAPTOP_TOWER_SHARE = 0.52f
        private const val PREF_MAP_LOCKED = "mapLocked"
        private const val PREF_MAP_RESERVE = "mapReserve"
        private const val PREF_OVERLAY_LAYOUT = "overlayLayoutMode"
        private const val PREF_MAP_DOT_SIZE = "mapDotSizeDp"
        private const val PREF_MAP_LABEL_SIZE = "mapLabelSizeSp"
        const val MIN_MAP_DOT_SIZE = 1f
        const val MAX_MAP_DOT_SIZE = 8f
        const val MIN_MAP_LABEL_SIZE = 4f
        const val MAX_MAP_LABEL_SIZE = 12f
        private const val PREF_START_LINE = "startLine"
        private const val PREF_PIT_LOSS = "pitLoss"
        // Snap mode: edges pull together inside 12dp; a push past 56dp goes through.
        private const val SNAP_DP = 12f
        private const val BREAK_DP = 56f
        private const val PREF_MAP_OFFSET = "mapOffsetMs"
        private const val DEFAULT_MAP_OFFSET_MS = -7_000L
        private const val PREF_SAVED_WATCH = "savedWatch"
        private const val PREF_MAP_MODE = "mapMode"
        private const val PREF_LAST_VISIBLE_MAP_MODE = "lastVisibleMapMode"
        private const val ACCOUNT_URL = "https://account.formula1.com/"
        private const val VOTE_URL = "https://www.formula1.com/en/page/vote"
        private const val PREF_VOTE_ASKED = "voteAskedFor"
        private const val PREF_VOTE_SEEN = "voteSeen"
        /**
         * F1's own "vote now" posts in 2026 came with 8 to 15 laps to go, so by 6 the vote is
         * surely open.
         */
        private const val VOTE_LAPS_LEFT = 6
        /** The vote sheet's share of the screen: its height from the bottom, its width at the side. */
        private const val VOTE_SHEET_HEIGHT = 0.6f
        const val VOTE_SHEET_WIDTH = 0.45f
        private const val VOTE_REQUEST = 4057
        /** F1 names its Driver of the Day soon after the flag; past this the vote is long shut. */
        private const val VOTE_OPEN_AFTER_MS = 15 * 60_000L
    }
}
