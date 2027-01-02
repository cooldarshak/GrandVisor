package app.grandvisor

import kotlinx.coroutines.flow.first

import android.content.Context
import android.net.Uri
import android.media.MediaCodecInfo as PlatformMediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Trace
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Timeline
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import app.grandvisor.tiled.PreparedArchivePlaylistStore
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DummyExoMediaDrm
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.UnsupportedDrmException
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import app.grandvisor.scene.SceneCodecTimestampCorrelation
import app.grandvisor.tiled.HevcArchiveVodSession
import app.grandvisor.tiled.ArchiveAudioSelectionPlan
import app.grandvisor.tiled.CmafBoxInspector
import app.grandvisor.tiled.CmafMetadataInspectingDataSource
import app.grandvisor.tiled.ProtectedHevcLiveComposition
import app.grandvisor.tiled.ProtectedHevcLiveDashSource

/** Composed and protected video use HEVC. Clear AVC replays can have a separate TV decoder pool. */
internal const val F1_VIDEO_MIME_TYPE = "video/hevc"

internal enum class TvDecoderPool(val mime: String, val secure: Boolean) {
    HEVC(F1_VIDEO_MIME_TYPE, false),
    SECURE_HEVC(F1_VIDEO_MIME_TYPE, true),
    CLEAR_AVC("video/avc", false);

    fun accepts(supportsSecure: Boolean, requiresSecure: Boolean): Boolean =
        if (secure) supportsSecure || requiresSecure else !requiresSecure

    companion object {
        fun select(clearAvc: Boolean, softwareDrm: Boolean): TvDecoderPool = when {
            clearAvc -> CLEAR_AVC
            softwareDrm -> HEVC
            else -> SECURE_HEVC
        }
    }
}

internal data class TvVideoDecoderBudget(
    val slots: Int,
    val diagnostic: String,
    val hardwareSlotsByName: Map<String, Int> = emptyMap(),
) {
    fun slotsForCurrentHardwareCodec(name: String?): Int = name?.let(hardwareSlotsByName::get) ?: 1
}

internal fun supportsF1VideoMimeType(supportedTypes: Array<String>, mime: String = F1_VIDEO_MIME_TYPE): Boolean =
    supportedTypes.any { it.equals(mime, ignoreCase = true) }

/**
 * Returns a conservative budget for the active decoder pool.
 *
 * maxSupportedInstances is only an upper bound. Reserve one instance for platform/other playback
 * and clamp to this app's four-feed limit. Unknown capability data remains fail-closed at one.
 */
internal fun reportedVideoDecoderBudget(reportedMaxInstances: Int?, isTv: Boolean): Int {
    if (!isTv) return 4
    val reported = reportedMaxInstances?.takeIf { it > 0 } ?: return 1
    return (reported - 1).coerceIn(1, 4)
}

internal fun queryVideoDecoderBudget(target: TvDecoderPool): TvVideoDecoderBudget {
    return runCatching {
        val codecs = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { !it.isEncoder && supportsF1VideoMimeType(it.supportedTypes, target.mime) }
        val candidates = codecs.mapNotNull { codec ->
            val caps = runCatching { codec.getCapabilitiesForType(target.mime) }.getOrNull()
                ?: return@mapNotNull null
            val feature = PlatformMediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback
            if (!target.accepts(caps.isFeatureSupported(feature), caps.isFeatureRequired(feature))) return@mapNotNull null
            codec to caps.maxSupportedInstances
        }
        val hardware = candidates.filter { it.first.isHardwareAccelerated }
        val pool = hardware.ifEmpty { candidates }
        val reportedMax = pool.map { it.second }.filter { it > 0 }.maxOrNull()
        val budget = reportedVideoDecoderBudget(reportedMax, isTv = true)
        val diagnostic =
            "$target codecs=" + pool.joinToString { it.first.name + ":" + it.second } +
                "; reportedMax=$reportedMax; appBudget=$budget; secureRequired=${target.secure}"
        Log.i("GrandVisorVideoBudget", diagnostic)
        TvVideoDecoderBudget(budget, diagnostic, hardware.associate { (codec, instances) ->
            codec.name to reportedVideoDecoderBudget(instances, isTv = true)
        })
    }.getOrElse {
        val diagnostic = "$target capability query failed: ${it.javaClass.simpleName}"
        Log.w("GrandVisorVideoBudget", "Unable to query $target decoder capacity; allowing one TV video decoder", it)
        TvVideoDecoderBudget(reportedVideoDecoderBudget(null, isTv = true), diagnostic)
    }
}

/** Only the original programme contributes text to the AVC merge.
 * A pending override and the observed selection must agree before that
 * programme's cues or language choices are made visible. */
@OptIn(UnstableApi::class)
internal object AvcCommentaryText {
    // A dispatched override is not a commit. Keep the last confirmed
    // camera and child together, even if two cameras share one URI.
    class Committed(primary: TrackSelectionOverride) {
        private var camera: Int? = null
        private var track = primary

        fun commit(id: Int?, target: TrackSelectionOverride, requested: TrackSelectionOverride?,
                   tracks: androidx.media3.common.Tracks): Boolean {
            if (target != requested || !selected(target, tracks)) return false
            camera = id
            track = target
            return true
        }

        fun matches(id: Int?, target: TrackSelectionOverride) = camera == id && track == target
        fun rollback(id: Int?) = track.takeIf { id == camera }
    }

    fun selected(target: TrackSelectionOverride, tracks: androidx.media3.common.Tracks): Boolean {
        val group = tracks.groups.singleOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
            ?: return false
        return group.mediaTrackGroup == target.mediaTrackGroup &&
            (0 until group.length).all { group.isTrackSelected(it) == (it in target.trackIndices) }
    }

    fun ownsText(primary: TrackSelectionOverride, requested: TrackSelectionOverride?,
                 tracks: androidx.media3.common.Tracks) = requested == primary && selected(primary, tracks)

    fun canSelect(captions: Boolean, primary: TrackSelectionOverride, target: TrackSelectionOverride,
                  tracks: androidx.media3.common.Tracks, sameCamera: Boolean): Boolean =
        !captions || target == primary || (sameCamera && selected(target, tracks))
}

internal fun isTclG09(): Boolean =
    A3DeviceQualification.requiresG09Workaround(android.os.Build.MANUFACTURER,
        android.os.Build.DEVICE, android.os.Build.VERSION.SDK_INT)

/**
 * One feed: its own ExoPlayer and its own Widevine session, licensed by F1's license server
 * with the user's tokens. [status] is the diagnostics line shown on the tile.
 */
@OptIn(UnstableApi::class)
class FeedPlayer(
    context: Context,
    stream: PlayInfo,
    ascendon: String,
    entitlement: String,
    userAgent: String,
    forceL3: Boolean,
    /** Enable only caption tracks that the authorized F1 source actually offers. */
    subtitles: Boolean,
    /** ISO 639 code, such as "en", for the commentary track. */
    commentary: String,
    captionLanguage: String = CaptionPolicy.AUTO,
    /** Whether to allocate a video decoder before prepare; audio can still run without it. */
    startWithVideo: Boolean = true,
    /** Where a replay starts (ms), set before loading so nothing loads for the wrong spot. */
    startMs: Long = C.TIME_UNSET,
    /** Auto or a maximum requested video rendition shared by the viewer. */
    videoQuality: VideoQuality = VideoQuality.AUTO,
    preferFastStart: Boolean = false,
    initialDecoderLowLatencyTrial: Boolean = false,
    initialArchiveSoftBudgetMiB: Int = 55,
    initialArchiveInFlightGuardTrial: Boolean = false,
    private val offlineHudProof: Boolean = false,
    private val mediaSourceDecorator: ((DataSource.Factory)->DataSource.Factory)? = null,
    private val manifestObserver: ((Any?)->Unit)? = null,
    private val retireMediaObserver: (() -> Unit)? = null,
    private val directPreloadOnly: Boolean = false,
    private val onTerminalRelease: ((FeedPlayer) -> Unit)? = null,
    deferClearOrdinaryPrepare: Boolean = false,
    descriptorOnly: Boolean = false,
    private val deferAvcLoad: Boolean = false,
    private var avcStandbyPreparing: Boolean = false,
    private val deferredProtectedVideoHost: Boolean = false,
) {
    /** Authorized per-channel F1 offer used by the DASH segment-only capture path. */
    @Volatile internal var sourceStream: PlayInfo = stream
        private set

    private val sameAuthorization = { token: String, plan: String, agent: String ->
        token == ascendon && plan == entitlement && agent == userAgent
    }

    private fun ordinaryItem(stream: PlayInfo): MediaItem {
        val isHls = when (ManifestProtocol.fromUrl(stream.url)) {
            ManifestProtocol.HLS -> true
            ManifestProtocol.DASH -> false
            ManifestProtocol.UNKNOWN -> stream.streamType.contains("HLS", ignoreCase = true)
        }
        return MediaItem.Builder()
            .setUri(stream.url)
            .setMimeType(if (isHls) MimeTypes.APPLICATION_M3U8 else MimeTypes.APPLICATION_MPD)
            .build()
    }

    /** Stage the direct restore descriptor without touching the running
     * MediaSource. The caller commits synchronously on the playback UI thread. */
    internal fun stageArchiveHost(next: FeedPlayer, token: String, plan: String, agent: String): (() -> Unit)? {
        val target = next.sourceStream
        val labels = archiveSceneSession?.sourceLabels ?: return null
        if (this === next || !sameAuthorization(token,plan,agent) || !next.sameAuthorization(token,plan,agent) ||
            !RetainedArchiveProjection.compatibleRestore(sourceStream,target,labels) ||
            ManifestProtocol.fromUrl(target.url) == ManifestProtocol.UNKNOWN ||
            archiveVideoGraph?.adaptiveVideoEligible != true || next.archiveVideoGraph != null ||
            activeVideoDecoderCount != 1 || next.activeVideoDecoderCount != 0 ||
            directPreloadOnly || next.directPreloadOnly || remotePlaybackSuspended) return null
        val item = ordinaryItem(target)
        return {
            originalMediaItem = item
            sourceStream = target
            setVideoQuality(next.selectedVideoQuality)
        }
    }

    var status by mutableStateOf("Starting")
        private set

    private var ownedPlayer: ExoPlayer? = null
    internal val playerOrNull: ExoPlayer? get() = ownedPlayer
    internal val isDescriptorOnly: Boolean get() = ownedPlayer == null && deferredClearOrdinarySource
    val player: ExoPlayer get() = checkNotNull(ownedPlayer) { "Feed player has not been materialized" }
    private var initializePlayer: (() -> Unit)? = null
    private var descriptorDesiredAudible = false
    // An AVC standby can own an authorized item without starting another
    // playlist loader. Only an ordinary playback role may wake that item.
    private var avcLoadPending = false

    // A paused, failed Director cut must release the rejected graph immediately,
    // without starting a playlist loader for every parked camera. Only the
    // original playlist entry, when selected for local playback, can resume.
    private var pausedRollbackUid: Any? = null

    private fun wakePausedRollback() {
        val uid = pausedRollbackUid ?: return
        val local = playerOrNull ?: return
        if (memoryOwnerRetired || local.isReleased || remotePlaybackSuspended ||
            !local.playWhenReady || (!videoOn && !audioTrackEnabled)) return
        pausedRollbackUid = null
        val timeline = local.currentTimeline
        if (local.playbackState != Player.STATE_IDLE || parkedForArchive || avcLease != null ||
            archiveVodSession != null || protectedLiveDashSource != null ||
            timeline.periodCount != 1 || timeline.getUidOfPeriod(0) != uid) return
        prepareOrdinarySource()
    }

    private fun wakeAvcStandby() {
        if (!avcLoadPending || avcLease != null || memoryOwnerRetired || remotePlaybackSuspended) return
        val local = playerOrNull ?: return
        if (local.isReleased || local.mediaItemCount != 1) return
        avcLoadPending = false
        if (local.playbackState == Player.STATE_IDLE) prepareOrdinarySource()
    }
    private var directSourcePreload: DirectSourcePreload? = null
    internal val directPreloadReady get() = directSourcePreload?.ready == true

    /** Called once at the actual user switch, after exact scope validation. */
    internal fun activateDirectPreload(positionMs: Long): Boolean {
        val source = directSourcePreload?.take(originalMediaItem) ?: return false
        player.setMediaSource(source, positionMs.coerceAtLeast(0L))
        player.playWhenReady = false
        prepareOrdinarySource()
        return true
    }

    private val directPresentation = DirectPresentationOwner<androidx.media3.ui.PlayerView>(::transferDirectPresentation)
    private val directLifecycle = DirectSurfaceLifecycle()
    private var directView: androidx.media3.ui.PlayerView? = null
    private fun transferDirectPresentation(old: androidx.media3.ui.PlayerView?, next: androidx.media3.ui.PlayerView?) {
        androidx.media3.ui.PlayerView.switchTargetView(player, old, next)
    }
    internal fun attachDirectPresentation(view: androidx.media3.ui.PlayerView) {
        if (installedArchiveAtlas?.encodedSlots?.let { it > 1 } == true ||
            directPresentation.owns(view) || memoryOwnerRetired) return
        try {
            directPresentation.attach(view)
            if (!directPresentation.owns(view)) return
            directLifecycle.attach(view)
            directView = view
        } catch (error: Exception) {
            // Keep the previous target only when transfer rollback succeeded.
            // Otherwise terminal release retains both uncertain platform views.
            val surviving = directPresentation.current
            val previousView = directView
            directView = surviving
            // A successfully rolled-back target is still the same SurfaceHolder
            // generation. Recreating its lifecycle would erase a valid first-frame
            // acknowledgement and can trigger another avoidable codec rebind.
            if (surviving !== previousView) runCatching {
                if (surviving != null) directLifecycle.attach(surviving) else directLifecycle.close()
            }
            problem = "Video surface could not be attached safely"
            Log.w("PitwallVideo", "DIRECT_SURFACE_ATTACH_FAILED feed=$diagnosticId type=${error.javaClass.simpleName}")
        }
    }
    internal fun detachDirectPresentation(view: androidx.media3.ui.PlayerView) {
        if (!directPresentation.owns(view)) return
        directView = null
        try {
            try { directLifecycle.close() } finally { directPresentation.detach(view) }
        } catch (error: Exception) {
            problem = "Video surface could not be detached safely"
            Log.w("PitwallVideo", "DIRECT_SURFACE_DETACH_FAILED feed=$diagnosticId type=${error.javaClass.simpleName}")
        }
    }
    private fun checkDirectPresentation() {
        val view = directView ?: return
        if (memoryOwnerRetired || outputCadence.composedSingle || !directPresentation.owns(view)) return
        val eligible = directLifecycle.surface != null && view.isAttachedToWindow && view.isShown &&
            view.windowVisibility==android.view.View.VISIBLE && player.playWhenReady &&
            player.playbackState == Player.STATE_READY && selectedVideoTrackCount > 0
        val now=android.os.SystemClock.elapsedRealtime()
        val recovery=directLifecycle.recovery
        val first=recovery.observe(now,eligible)
        val counters=player.videoDecoderCounters
        counters?.ensureUpdated()
        val action=if(first!=DirectSurfaceRecovery.Action.NONE)first else recovery.observeProgress(
            now,eligible&&player.isPlaying&&player.totalBufferedDuration>=1_000L,
            counters?.renderedOutputBufferCount?:-1,player.currentPosition)
        when (action) {
            DirectSurfaceRecovery.Action.NONE -> Unit
            DirectSurfaceRecovery.Action.REBIND -> {
                directLifecycle.rebindStarted()
                try {
                    directPresentation.detach(view)
                    directPresentation.attach(view)
                    Log.w("PitwallVideo", "DIRECT_SURFACE_REBIND feed=$diagnosticId stage=${recovery.stage} physicalPresentation=NOT_MEASURED")
                } catch (_: Exception) {
                    problem = "Video surface could not be rebound safely"
                }
            }
            DirectSurfaceRecovery.Action.FAILED -> {
                problem = "Video surface did not render after rebind"
                Log.w("PitwallVideo","DIRECT_SURFACE_RECOVERY_EXHAUSTED feed=$diagnosticId stage=${recovery.stage} physicalPresentation=NOT_MEASURED")
            }
        }
    }
    /** Codec PTS correlation for the real clear/protected scene; no SF assertion. */
    private val mediaTrace = PlanA31OwnerTrace.Owner()
    internal val sceneCodecCorrelation = SceneCodecTimestampCorrelation()
    /** Updated to the security level Widevine actually opened, not just the requested setting. */
    var usesSoftwareDrm by mutableStateOf(forceL3)
        private set
    private var drmWarning: String? = null

    /** Distance from the leading tile in ms, set by the sync loop. Null for the leader. */
    var driftMs: Long? = null

    internal fun planSPresentation() = sceneCodecCorrelation.latestPresentation()

    private val createdAt = android.os.SystemClock.elapsedRealtime()
    // Per-player controller. Never promotes a MULTIPLE-decoder source feed to
    // accelerated full-rate output or creates another decoder/DRM session.
    private val outputCadence = AdaptivePlaybackCadenceObserver(context, sceneCodecCorrelation).apply {
        decoderLowLatencyTrial = initialDecoderLowLatencyTrial
    }
    private val playbackContext = context.applicationContext
    private val archivePower = playbackContext.getSystemService(android.os.PowerManager::class.java)
    // The active scene owns the display-rate decision. A previous renderer
    // disposed after a TextureView/SurfaceView handoff cannot revoke a newer
    // scene's selection.
    private var outputDisplayOwner: Any? = null
    private var composedOutputRevision = 0L

    /** Actual attached presentation owner, not the requested renderer flag.
     * A missing/detached owner is explicitly unqualified. No protected pixels. */
    internal fun planSOutputPath(): String {
        if (outputCadence.composedSingle) return when (outputDisplayOwner) {
            is app.grandvisor.scene.SingleDecoderSceneView -> "COMPOSED_TEXTURE_VIEW"
            is app.grandvisor.scene.ProtectedDecoderSceneView -> "COMPOSED_SURFACE_VIEW"
            else -> "UNATTACHED"
        }
        val view = directView?.takeIf { directPresentation.owns(it) && it.isAttachedToWindow } ?: return "UNATTACHED"
        return when (val output=view.videoSurfaceView) {
            is android.view.TextureView -> if(output.isAvailable)"DIRECT_TEXTURE_VIEW" else "UNATTACHED"
            is android.view.SurfaceView -> if(directLifecycle.surface!=null)"DIRECT_SURFACE_VIEW" else "UNATTACHED"
            else -> "UNATTACHED"
        }
    }

    /** Hold a clear frame during a serial decoder swap. Never capture protected output
     * or copy the Activity window, which also contains UI and other surfaces. */
    internal suspend fun copyAvcHandoffFrame(): android.graphics.Bitmap? {
        val view = directView?.takeIf { directPresentation.owns(it) && it.isAttachedToWindow } ?: return null
        val output = view.videoSurfaceView ?: return null
        if (!firstFrameRendered || hasLoadedDrmKeys || sourceStream.licenseUrl != null ||
            player.videoFormat?.cryptoType != C.CRYPTO_TYPE_NONE || output.width <= 0 || output.height <= 0) return null
        val factor = minOf(1.0, 960.0 / maxOf(output.width, output.height))
        return kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val holder = (output as? android.view.SurfaceView)?.holder?.surface
            val texture = (output as? android.view.TextureView)?.surfaceTexture?.let { android.view.Surface(it) }
            val surface = holder ?: texture
            if (surface?.isValid != true) {
                texture?.release()
                continuation.resumeWith(Result.success(null))
                return@suspendCancellableCoroutine
            }
            val bitmap = android.graphics.Bitmap.createBitmap(
                (output.width * factor).toInt().coerceAtLeast(1),
                (output.height * factor).toInt().coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888)
            try {
                android.view.PixelCopy.request(surface, bitmap, { status ->
                    texture?.release()
                    val valid = continuation.isActive && status == android.view.PixelCopy.SUCCESS &&
                        directPresentation.owns(view) && !hasLoadedDrmKeys && sourceStream.licenseUrl == null
                    if (valid) continuation.resumeWith(Result.success(bitmap))
                    else {
                        bitmap.recycle()
                        if (continuation.isActive) continuation.resumeWith(Result.success(null))
                    }
                }, android.os.Handler(android.os.Looper.getMainLooper()))
            } catch (_: IllegalArgumentException) {
                texture?.release()
                bitmap.recycle()
                continuation.resumeWith(Result.success(null))
            }
        }
    }

    internal fun planSOutputDisplayId(): Int? =
        if (outputCadence.composedSingle) outputCadence.activeDisplayId.takeIf { outputDisplayOwner != null && it >= 0 }
        else directView?.takeIf { directPresentation.owns(it) && it.isAttachedToWindow &&
            planSOutputPath()!="UNATTACHED" }?.display?.displayId

    /** A Media3 frame on the phone does not establish the new display's picture. */
    internal fun hasDirectFrameOnDisplay(displayId: Int, requireSurfaceView: Boolean = false): Boolean {
        val view = directView ?: return false
        if (outputCadence.composedSingle || !directPresentation.owns(view) ||
            !view.isAttachedToWindow || view.display?.displayId != displayId) return false
        return when (val video = view.videoSurfaceView) {
            is android.view.SurfaceView -> directLifecycle.surface != null && directLifecycle.recovery.hasAcknowledgedFrame
            // The dedicated window owns this TextureView. Its consumer supplies
            // a timestamp only after acquiring a buffer from its own producer.
            is android.view.TextureView -> !requireSurfaceView && video.isAvailable &&
                video.surfaceTexture?.timestamp?.let { it != 0L } == true
            else -> false
        }
    }

    internal fun setComposedOutputDisplay(owner: Any, displayId: Int?) {
        if (displayId == null) {
            if (outputDisplayOwner !== owner) return
            steadyFreeTrim.reset()
            outputDisplayOwner = null
            composedOutputRevision++
            outputCadence.activeDisplayId = -1
        } else {
            if (outputDisplayOwner !== owner || outputCadence.activeDisplayId != displayId) {
                steadyFreeTrim.reset()
                composedOutputRevision++
            }
            outputDisplayOwner = owner
            outputCadence.activeDisplayId = displayId
        }
    }
    private val initialVideoEnabled = startWithVideo
    private val initialStartPositionMs = startMs
    private lateinit var originalMediaItem: MediaItem
    private lateinit var drmManager: DefaultDrmSessionManager
    @Volatile private var protectedLiveDashSource: ProtectedHevcLiveDashSource? = null
    // Exact installed composed MediaSource, retained only by this player.
    // A failed setMediaSource/prepare must restore the actual platform source,
    // not merely change Kotlin's archive/atlas labels back.
    private var installedComposedSource: androidx.media3.exoplayer.source.MediaSource?=null
    private var restoredArchiveOwner:HevcArchiveVodSession?=null
    internal fun archiveRollbackDispatched(session:HevcArchiveVodSession,
        atlas:app.grandvisor.scene.InstalledAtlasDescriptor):Boolean =
        archiveSceneSession===session && restoredArchiveOwner===archiveVodSession &&
            installedComposedSource!=null && installedArchiveAtlas===atlas &&
            sceneCodecCorrelation.atlasFence.installedDescriptor()===atlas
    private fun priorMediaSource()=Media3SourceRollback.Prior(installedComposedSource,
        player.currentMediaItem,player.currentPosition.coerceAtLeast(0L),player.playWhenReady)

    private fun rollbackMediaSource(boundary:MediaSourceInstallBoundary,prior:Media3SourceRollback.Prior,
                                    failure:Throwable):Boolean {
        val restored=Media3SourceRollback.restore(player,prior,boundary,failure,remotePlaybackSuspended,::prepareOrdinarySource)
        installedComposedSource=prior.composed.takeIf{restored}
        if(!restored) {
            firstFrameRendered=false
            installedArchiveAtlas=null
            sceneCodecCorrelation.atlasFence.install(null)
            problem="Playback source restoration failed; retry the selection"
            android.util.Log.w("PitwallPlayback","MEDIA_SOURCE_ROLLBACK_UNCONFIRMED")
        }
        return restored
    }

    internal var installedArchiveAtlas by mutableStateOf<app.grandvisor.scene.InstalledAtlasDescriptor?>(null)
        private set
    private val archiveRenderer = ArchiveRendererState { archiveVodSession }
    @Volatile private var archiveVodSession: HevcArchiveVodSession? = null
        set(value) {
            field = value
            sceneCodecCorrelation.exactPresentationObserver = if (value?.observesProgressiveEgl == true) {
                { identity, observedAt ->
                    value.noteProgressiveEglObserved(identity.formatId, identity.ptsUs,
                        identity.callbackNs, identity.latchNs, observedAt)
                }
            } else null
            if (value == null) installedArchiveAtlas = null
        }

    private fun archiveAtlasDescriptor(session: HevcArchiveVodSession, reuse: app.grandvisor.scene.InstalledAtlasDescriptor? = null) =
        app.grandvisor.scene.InstalledAtlasDescriptor(
            this, session.sourceLabels, session.width, session.height, session.codedWidth,
            session.codedHeight, session.atlasColumns, session.sourceCodedWidth,
            session.sourceCodedHeight, session.sourceDisplayWidth, session.sourceDisplayHeight,
            session.mixedSourceRects.map { app.grandvisor.scene.VideoSourceRect(it.x, it.y, it.width, it.height) },
            session.frameRate, if (session.adaptiveVideoEligible) session.codecFormatId else reuse?.codecFormatId ?: session.codecFormatId, reuse?.generation,
            session.encodedSlotCount,
        )
    internal fun nextRollingSequence(id: String?): Long? = protectedLiveDashSource?.nextSequenceForCrop(id)

    internal fun rollingIndexedWindow(positionMs: Long): Triple<Long, Long, Int>? {
        val source = protectedLiveDashSource ?: return null
        val player = playerOrNull?.takeIf { it.isPlaying && it.currentPosition == positionMs } ?: return null
        val timeline = player.currentTimeline
        if (timeline.periodCount != 1 || timeline.windowCount != 1 || player.currentPeriodIndex != 0 ||
            player.currentMediaItemIndex != 0 || positionMs !in 0L..604_800_000L) return null
        val window = timeline.getWindow(0, Timeline.Window())
        val offset = window.positionInFirstPeriodUs
        if (window.isPlaceholder || offset !in 0L..604_800_000_000L) return null
        val atlas = sceneCodecCorrelation.atlasFence.installedDescriptor()?.takeIf {
            it.owner === this && it.codecFormatId == source.codecFormatId && it.codecFormatId == player.videoFormat?.id
        } ?: return null
        val submitted = sceneCodecCorrelation.atlasFence.installedSubmissionUs(atlas) ?: return null
        val entry = source.indexedWindow(atlas.codecFormatId, offset+positionMs*1_000L, submitted) ?: return null
        if (source !== protectedLiveDashSource || player !== playerOrNull || entry.startUs < offset) return null
        return Triple(entry.startUs-offset, entry.endUs-offset, entry.frames)
    }

    internal fun rollingAtlasRepresentationId(): String = checkNotNull(protectedLiveDashSource).codecFormatId
    internal fun ownsRollingAtlasSource(formatId: String?): Boolean =
        formatId != null && protectedLiveDashSource?.codecFormatId == formatId


    internal fun canKeepRollingVideoRole(atlas:app.grandvisor.scene.InstalledAtlasDescriptor,
                                         nextClear:Boolean):Boolean {
        val current = playerOrNull ?: return false
        return atlas.owner === this && sceneCodecCorrelation.atlasFence.installedDescriptor() === atlas &&
            protectedLiveDashSource?.canKeepVideoRole(atlas.codecFormatId,nextClear) == true &&
            videoOn && !videoSuppressedByProtectedComposition && !remotePlaybackSuspended &&
            activeVideoDecoderCount == 1 && activeVideoDecoderHardware != "hardware NO" &&
            current.playerError == null && current.playbackState == Player.STATE_READY &&
            current.currentMediaItem?.mediaId == atlas.codecFormatId && current.videoFormat?.id == atlas.codecFormatId
    }

    internal fun commitRollingAtlas(descriptor: app.grandvisor.scene.InstalledAtlasDescriptor) {
        check(descriptor.owner === this && descriptor.codecFormatId == rollingAtlasRepresentationId())
        sceneCodecCorrelation.atlasFence.install(descriptor)
    }

    private var archiveSelectedAudioUri: Uri? = null
    private var archiveAudioChildren: List<Uri> = emptyList()
    private var archiveCaptionChildren: Map<String, Int> = emptyMap()
    private var archiveProgrammeLabel: String? = null
    internal fun traceInstalledCodec(trace:SelectionPresentationTrace?, session:HevcArchiveVodSession,
                                     atlas:app.grandvisor.scene.InstalledAtlasDescriptor) {
        if (trace != null && sceneCodecCorrelation.selectionTrace === trace &&
            archiveSceneSession === session && installedArchiveAtlas === atlas)
            trace.expectCodec(atlas) { archiveSceneSession === session && installedArchiveAtlas === atlas }
    }
    internal fun traceRollingCodec(trace:SelectionPresentationTrace,
                                   atlas:app.grandvisor.scene.InstalledAtlasDescriptor) {
        val source = protectedLiveDashSource ?: return
        if (sceneCodecCorrelation.selectionTrace === trace && source.codecFormatId == atlas.codecFormatId)
            trace.expectCodec(atlas) { protectedLiveDashSource === source }
    }
    internal val installedArchiveProgrammeLabel: String? get() {
        val label = archiveProgrammeLabel ?: return null
        val source = archiveSelectedAudioUri ?: return null
        val child = archiveAudioChildren.indexOf(source) + 1
        if (child <= 0) return null
        val tracks = playerOrNull?.currentTracks ?: return null
        return label.takeIf { tracks.groups.any { group ->
            group.type == C.TRACK_TYPE_AUDIO && group.isSelected &&
                ArchiveAudioSelectionPlan.childIndex(group.mediaTrackGroup.id) == child
        } }
    }
    private var archiveCaptionSelected by mutableStateOf(false)
    private var avcProgrammeText by mutableStateOf(true)
    internal val captionOutputReady: Boolean get() =
        if (archiveVodSession == null) avcProgrammeText else archiveCaptionSelected
    private lateinit var directSources: () -> androidx.media3.exoplayer.source.MediaSource.Factory
    private var avcStandbyOrigin: MediaOriginRecovery.Factory? = null

    internal fun activateAvcStandbyOrigin() {
        check(avcStandbyPreparing)
        avcStandbyPreparing = false
        avcStandbyOrigin?.prioritizeProgramme()
        avcStandbyOrigin = null
    }
    private lateinit var archiveAudioSources: (HevcArchiveVodSession, Long) -> (Int, String) -> HlsMediaSource.Factory
    internal val isArchiveVodPlayback: Boolean get() = archiveVodSession != null
    internal val archiveSceneLabels: List<String> get() = archiveSceneSession?.sourceLabels.orEmpty()
    internal val archiveSceneWidth: Int get() = archiveSceneSession?.width ?: 0
    internal val archiveSceneHeight: Int get() = archiveSceneSession?.height ?: 0
    internal val archiveSceneSession: HevcArchiveVodSession? get() =
        archiveVodSession?.let { it.localVideoSplice.active() ?: it }
    internal fun archiveSessionForCast(): HevcArchiveVodSession? =
        archiveSceneSession?.takeIf { it.encodedSlotCount == it.sourceLabels.size }

    internal val archiveVideoGraph: HevcArchiveVodSession? get() = archiveVodSession

    private val programmeRecovery get() = programmeTrace.recovery
    internal val recoveringProgramme get() = programmeRecovery.active(android.os.SystemClock.elapsedRealtime())

    internal fun anticipateArchiveEdit(provedCutUs: Long? = null, pendingCamera: Boolean = false) {
        if (recoveringProgramme) return
        val graph = archiveVodSession ?: return
        val active = playerOrNull ?: return
        if (!graph.adaptiveVideoEligible || !active.isPlaying || active.playbackParameters.speed != 1f ||
            active.totalBufferedDuration < 4_000L || buffering || !hasRenderedFirstFrame) return
        val now = android.os.SystemClock.elapsedRealtime()
        archiveForwardBuffers.beginCameraEdit(now)
        graph.editReadAheadUntilMs = when {
            CameraPacing.enabled -> now + 2_500L
            CameraPacing.comparing || active.totalBufferedDuration < 6000L -> 0L
            else -> now + 1200L
        }
        if (pendingCamera && !CameraPacing.comparing && active.totalBufferedDuration >= PickerPredecode.MIN_BUFFER_MS &&
            activeVideoDecoderCount==1 && !sceneCodecCorrelation.recentGap(System.nanoTime()))
            graph.lateEditUntilMs=graph.editReadAheadUntilMs
        if (provedCutUs != null && !CameraPacing.comparing && graph.editReadAheadUntilMs > now)
            graph.protectedPickerCut = HevcArchiveVodSession.ProtectedPickerCut(provedCutUs, graph.editReadAheadUntilMs)
    }

    internal val lateCameraRenders get() = archiveRenderer.readAhead.lateRenders
    internal val cameraGuardedBursts get() = archiveRenderer.readAhead.guardedBursts
    internal val cameraReadAheadDeferrals get() = archiveRenderer.readAhead.deferredRenders

    internal fun spliceVisibleSlots(): Set<Int>? = archiveVodSession?.localVideoSplice?.visibleOldSlots()
    internal fun archiveSpliceSeekSource(targetMs: Long): HevcArchiveVodSession? =
        archiveVodSession?.localVideoSplice?.sourceForSeekReset(targetMs.coerceIn(0L, Long.MAX_VALUE / 1000L) * 1000L)

    internal fun hasCameraProgramme(userMuted: Boolean): Boolean {
        val local = playerOrNull ?: return false
        return !remotePlaybackSuspended && !parkedForArchive &&
            app.grandvisor.tiled.ArchiveCameraChange.programmeReady(
                activeAudioDecoders, userMuted, audioTrackEnabled, local.volume)
    }

    // Only the comparison forces a complete parent. Ordinary edits keep
    // progressive delivery when it offers an earlier safe handoff.
    // Keep only this selection's result through the diagnostics callback.
    // The production comparison must not change pacing, quality or admission.
    @Volatile internal var retainCatchUpEvidence=false
    @Volatile internal var previousKeyframeTrial=false
    internal fun beginArchiveVideoSplice(
        incumbent: HevcArchiveVodSession, spec: app.grandvisor.tiled.ArchiveVideoSplice.Spec<HevcArchiveVodSession>,
        width: Float, height: Float, windows: List<app.grandvisor.scene.VideoWindow>,
        hiddenTileIds: Set<Int> = emptySet(), ordinaryAddition: Boolean = false, director: Boolean = false,
        retiredCameras: Set<String> = emptySet(),
    ): Boolean {
        if (archiveVodSession !== incumbent || archivedSpliceOutputUnavailable() ||
            (hiddenTileIds.isNotEmpty() && !spec.adaptive)) return false
        val fence = sceneCodecCorrelation.atlasFence
        val previous = installedArchiveAtlas ?: return false
        if (spec.adaptive) {
            val next = archiveAtlasDescriptor(spec.source, previous)
            if (!fence.stageAdaptive(previous, next, next.scene(width, height, windows),
                    spec.startUs, hiddenTileIds, spec.source)) return false
        }
        spec.source.protectProgramme(programmeRecovery)
        fence.observeSplice({ incumbent.localVideoSplice.invalidateSubmission(spec.source) }) { pts, callback ->
            incumbent.localVideoSplice.submitted(pts, callback).also { accepted ->
                if(accepted) incumbent.catchUpRequest?.takeIf { it.source===spec.source }?.let { request ->
                    request.swapUs=pts
                    request.releasePictures()
                    request.record(if (pts < request.cutUs) "EARLY_SWAP" else "NORMAL_SWAP",
                        "prior=${request.outcome} ptsUs=$pts gainUs=${request.cutUs-pts}")
                }
            }
        }
        val comparison = previousKeyframeTrial && DiagnosticLogs.recording
        val scene = archiveSceneSession
        val previousCount = scene?.sourceLabels?.size ?: 0
        val nextCount = spec.source.sourceLabels.size
        val retired = if (comparison || !ordinaryAddition) emptySet() else retiredCameras
        val survivors = previousCount - retired.size
        val largePair = nextCount > 8 && nextCount == survivors + 2
        val blocked = when {
            !ordinaryAddition && !comparison -> "EDIT_SHAPE"
            scene == null || !spec.adaptive || !incumbent.adaptiveVideoEligible || remotePlaybackSuspended -> "OWNER"
            spec.progressiveEpoch != null &&
                !spec.source.canRecoverProgressive(spec.group, spec.startUs) -> "PROGRESSIVE_UNPROVEN"
            hiddenTileIds.isNotEmpty() -> "HIDDEN"
            scene.frameRate != 50.0 || spec.source.frameRate != 50.0 || scene.clockLabel != spec.source.clockLabel -> "CLOCK"
            !scene.recoveryThermalRoom || !spec.source.recoveryThermalRoom -> "THERMAL"
            previousCount != scene.actualSourceDimensions.size || nextCount != spec.source.actualSourceDimensions.size ||
                retired.any { it == scene.clockLabel || it !in scene.actualSourceDimensions ||
                    it in spec.source.actualSourceDimensions } ||
                !sameProgrammeAddition(scene.actualSourceDimensions - retired, spec.source.actualSourceDimensions, scene.clockLabel,
                    director = director && !comparison) -> "MEMBERSHIP_OR_SIZE"
            !adaptiveDecoderFits(spec.source) -> "DECODER_FORMAT"
            largePair && !largePairReady(survivors, nextCount, player.totalBufferedDuration,
                sceneCodecCorrelation.sustained(System.nanoTime(), previousCount)) -> "LARGE_PAIR_LOAD"
            else -> null
        }
        val nowNs = System.nanoTime()
        val presentationPressure = sceneCodecCorrelation.underCameraEditPressure(nowNs)
        val edit = if (blocked == null) {
            recoveryEdit(comparison, director, incumbent.adaptiveVideoEligible && !remotePlaybackSuspended,
                player.isPlaying && !buffering, activeVideoDecoderCount, player.totalBufferedDuration,
                recoveringProgramme || CameraPacing.comparing || presentationPressure,
                player.playbackParameters.speed)
        } else null
        val graphEpoch = incumbent.playbackDemandEpoch()
        val sourceEpoch = spec.source.playbackDemandEpoch()
        val request = edit?.let { kind ->
            CatchUpRequest(spec.source, spec.group, spec.startUs, kind) { reveal ->
                archiveVodSession === incumbent && scene != null && archiveSceneSession === scene &&
                    graphEpoch == incumbent.playbackDemandEpoch() && sourceEpoch == spec.source.playbackDemandEpoch() &&
                    (!largePair || sceneCodecCorrelation.sustained(System.nanoTime(), previousCount)) &&
                    !remotePlaybackSuspended && scene.recoveryThermalRoom && spec.source.recoveryThermalRoom &&
                    (kind != RecoveryEdit.COMPARISON || previousKeyframeTrial && DiagnosticLogs.recording) &&
                    !recoveringProgramme && !CameraPacing.comparing &&
                    !sceneCodecCorrelation.underCameraEditPressure(System.nanoTime()) &&
                    fence.authorizeCatchUp(spec.source,spec.startUs,reveal) {
                        incumbent.localVideoSplice.allowCatchUp(spec.source,spec.startUs,reveal)
                    }
            }
        }
        if (request == null && DiagnosticLogs.recording) {
            val reason = blocked ?: when {
                activeVideoDecoderCount != 1 -> "DECODER_COUNT"
                !player.isPlaying || buffering || player.playbackParameters.speed != 1f -> "PLAYBACK"
                recoveringProgramme -> "PROGRAMME_RECOVERY"
                CameraPacing.comparing -> "PACING_COMPARISON"
                presentationPressure -> "OUTPUT_PRESSURE"
                else -> "BUFFER"
            }
            android.util.Log.i("PitwallPlanT", "A7_CATCH_UP stage=INELIGIBLE group=${spec.group} cutUs=${spec.startUs} " +
                "reason=$reason director=$director " +
                "adaptive=${spec.adaptive} progressive=${spec.progressiveEpoch != null} hidden=${hiddenTileIds.size} " +
                "feeds=${scene?.sourceLabels?.size}/${spec.source.sourceLabels.size} rate=${scene?.frameRate}/${spec.source.frameRate} " +
                "heatRoom=${scene?.recoveryThermalRoom}/${spec.source.recoveryThermalRoom} " +
                "advancing=${player.isPlaying && !buffering} reserveMs=${player.totalBufferedDuration} " +
                "pressure=$presentationPressure windowPressure=${sceneCodecCorrelation.underPressure(nowNs)} " +
                "recovery=$recoveringProgramme")
        }
        incumbent.catchUpRequest = request
        spec.source.claimRecoveryParent(request)
        val armed = incumbent.localVideoSplice.arm(spec)
        if (armed && request != null) incumbent.startRecoveryProof(request)
        // Give the existing proof worker its head start before resuming
        // Media3. There is no join. The normal cut remains ready to claim.
        archiveForwardBuffers.endCameraEdit()
        if (armed) {
            if (request != null && DiagnosticLogs.recording)
                android.util.Log.i("PitwallPlanT", "A7_CATCH_UP stage=ARMED group=${spec.group} cutUs=${spec.startUs} edit=$edit")
            return true
        }
        spec.source.claimRecoveryParent(null)
        request?.record("ARM_DECLINED")
        incumbent.catchUpRequest=null
        fence.cancelAdaptive()
        return false
    }

    internal fun reduceArchiveVideoSplice(
        incumbent: HevcArchiveVodSession, candidate: HevcArchiveVodSession, hiddenTileIds: Set<Int>,
    ): Boolean {
        val previous = installedArchiveAtlas
        val splice = incumbent.localVideoSplice
        val result = when {
            archiveVodSession !== incumbent || previous == null || previous.owner !== this ->
                app.grandvisor.scene.SceneAtlasFrameFence.Reduction.WRONG_OWNER
            archivedSpliceOutputUnavailable() -> app.grandvisor.scene.SceneAtlasFrameFence.Reduction.OUTPUT_CHANGED
            else -> sceneCodecCorrelation.atlasFence.reduceAdaptive(previous,candidate,candidate.codecFormatId,
                hiddenTileIds) { splice.pendingAdaptive(candidate) }
        }
        val accepted = result == app.grandvisor.scene.SceneAtlasFrameFence.Reduction.REDUCED ||
            result == app.grandvisor.scene.SceneAtlasFrameFence.Reduction.UNCHANGED
        if (!accepted || DiagnosticLogs.recording) {
            val state = when {
                !splice.pendingAdaptive(candidate) -> "NO_PENDING"
                splice.firstSubmission(candidate) != null -> "SUBMITTED"
                splice.discardFrom() != null -> "ARMED"
                else -> "CLAIMED"
            }
            Log.println(if (accepted) Log.INFO else Log.WARN, "PitwallPlayback",
                "CAMERA_STAGED_REDUCTION result=$result state=$state hidden=${hiddenTileIds.size} " +
                    "generation=${previous?.generation} candidate=${candidate.codecFormatId}")
        }
        return accepted
    }

    internal fun cancelArchiveVideoSplice(incumbent: HevcArchiveVodSession, candidate: HevcArchiveVodSession): Boolean {
        if (archiveVodSession !== incumbent || !incumbent.localVideoSplice.cancelBeforeRead(candidate)) return false
        incumbent.catchUpRequest = null
        sceneCodecCorrelation.atlasFence.cancelAdaptive()
        return true
    }

    internal fun rejectClaimedArchiveSplice(graph: HevcArchiveVodSession, candidate: HevcArchiveVodSession): Boolean {
        if (archiveVodSession !== graph || !graph.localVideoSplice.rejectClaim(candidate)) return false
        graph.catchUpRequest = null
        // No further callback from the failed graph may publish a scene.
        sceneCodecCorrelation.atlasFence.install(null)
        restoredArchiveOwner = null
        return true
    }

    // Media3 can recreate a codec inside one stream without another first-frame
    // callback. A fresh, matching EGL swap is stronger evidence for this frame.
    internal fun restoreSpliceFrameReadiness(graph: HevcArchiveVodSession, candidate: HevcArchiveVodSession) {
        if (memoryOwnerRetired || remotePlaybackSuspended || firstFrameRendered || graph !== archiveVodSession || activeVideoDecoderCount != 1 ||
            player.playerError != null || player.videoFormat?.id != candidate.codecFormatId) return
        val atlas = installedArchiveAtlas ?: return
        val pts = graph.localVideoSplice.firstSubmission(candidate) ?: return
        if (sceneCodecCorrelation.activeEpochFor(atlas) != null &&
            sceneCodecCorrelation.atlasFence.submittedAdaptiveFrame(candidate.codecFormatId, pts)) {
            firstFrameRendered = true
            playbackEvent("archive-splice-frame-restored", "ptsUs=$pts")
        }
    }

    // A later splice resets current retirement. Preserve its previous receipt
    // on this owner for an intermediate removal followed immediately by Apply.
    internal var lastSingleVideoRetirementNs = 0L
        private set
    internal var singleVideoRetirementNs = 0L
        private set
    internal var singleVideoRetirementFailed = false
        private set

    internal fun publishArchiveVideoSplice(incumbent: HevcArchiveVodSession, candidate: HevcArchiveVodSession): Boolean {
        val previous = installedArchiveAtlas ?: return false
        if (archiveVodSession !== incumbent || archivedSpliceOutputUnavailable()) return false
        val firstPts = incumbent.localVideoSplice.firstSubmission(candidate) ?: return false
        val fence = sceneCodecCorrelation.atlasFence
        val next = if (incumbent.adaptiveVideoEligible) {
            fence.publishAdaptive(candidate.codecFormatId, firstPts) ?: return false
        } else {
            val labelChange = archiveAtlasDescriptor(candidate,previous)
            if (!fence.relabelCompatible(previous,labelChange,firstPts)) return false
            labelChange
        }
        val publication = checkNotNull(incumbent.localVideoSplice.publish(candidate))
        if (!retainCatchUpEvidence) incumbent.catchUpRequest = null
        singleVideoRetirementNs = 0L
        singleVideoRetirementFailed = false
        installedArchiveAtlas = next
        archiveForwardBuffers.retargetProduction(candidate.bufferProduction)
        if (publication.retiredSource == null) incumbent.retireVideoPrefetch()
        publication.retiredSource?.let { retired ->
            try { retired.retirePublishedVideo() }
            catch (error: Exception) {
                singleVideoRetirementFailed = true
                android.util.Log.w("GrandVisorSingleDecoder", "ARCHIVE_SPLICE_RETIRE_FAILED class=${error.javaClass.simpleName}")
            }
        }
        // Source retirement is distinct from the visible layout update, a
        // subsequent polling observation, and physical display confirmation.
        if (next.encodedSlots == 1 && next.sourceLabels.size == 1 && !singleVideoRetirementFailed)
            singleVideoRetirementNs = System.nanoTime().also { lastSingleVideoRetirementNs = it }
        return true
    }

    private fun archivedSpliceOutputUnavailable(): Boolean =
        player.playerError != null || activeVideoDecoderCount != 1 || !hasRenderedFirstFrame ||
            installedArchiveAtlas?.let{sceneCodecCorrelation.activeEpochFor(it)}==null

    internal fun preparedArchiveOutputEpoch(): Long? =
        playerOrNull?.takeIf { !archivedSpliceOutputUnavailable() }?.let {
            installedArchiveAtlas?.let(sceneCodecCorrelation::activeEpochFor)
        }

    internal var composedSurfaceWidth: Int = 0
        private set
    internal var composedSurfaceHeight: Int = 0
        private set
    @Volatile private var remotePlaybackSuspended = false
    private var remoteReplayStopped = false
    // Constructor language must survive subsequent in-player CC toggles.
    private val captionCommentaryLanguage = commentary
    private var captionsSelected = subtitles
    private var selectedCaptionLanguage = CaptionPolicy.normalizeLanguage(captionLanguage)
    private var remoteTextWasDisabled = !subtitles
    private var sourceCaptionTracks by mutableStateOf<List<CaptionTrackOption>>(emptyList())
    val availableCaptionTracks: List<CaptionTrackOption>
        get() = if (avcProgrammeText) sourceCaptionTracks else emptyList()

    /** Apply player CC changes immediately, without tearing down any codec or DRM session. */
    fun setCaptions(enabled: Boolean, language: String) {
        if (isDescriptorOnly) { captionsSelected = enabled; selectedCaptionLanguage = CaptionPolicy.normalizeLanguage(language); remoteTextWasDisabled = !enabled; return }
        val normalized = CaptionPolicy.normalizeLanguage(language)
        val disabled = !enabled || remotePlaybackSuspended || !avcProgrammeText
        if (captionsSelected == enabled && selectedCaptionLanguage == normalized &&
            (archiveVodSession != null || (C.TRACK_TYPE_TEXT in player.trackSelectionParameters.disabledTrackTypes) == disabled)) return
        captionsSelected = enabled
        archiveForwardBuffers.reset(false)
        selectedCaptionLanguage = normalized
        remoteTextWasDisabled = !enabled
        if (archiveVodSession != null) {
            applyArchiveCaptionTrack(player.currentTracks)
            return
        }
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, disabled)
            .setPreferredTextLanguage(CaptionPolicy.textLanguage(normalized, captionCommentaryLanguage))
            .setSelectUndeterminedTextLanguage(enabled)
            .build()
        playbackEvent("captions", "enabled=$enabled language=$normalized offered=${availableCaptionTracks.size}")
    }

    internal fun castSenderFields(): String = if (isDescriptorOnly) "playing=UNKNOWN,playWhenReady=UNKNOWN,volume=UNKNOWN,videoDecoders=0,audioDecoders=0,selectedVideo=0,allocatorBytes=0,remoteSuspended=$remotePlaybackSuspended" else "playing=${player.isPlaying},playWhenReady=${player.playWhenReady},volume=${player.volume},videoDecoders=$activeVideoDecoderCount,audioDecoders=$activeAudioDecoders,selectedVideo=$selectedVideoTrackCount,allocatorBytes=${playbackAllocator.totalBytesAllocated},remoteSuspended=$remotePlaybackSuspended"

    /** A remote renderer owns playback. Disable tracks as well as pausing to release codec slots. */
    internal fun suspendForRemotePlayback(suspended: Boolean) {
        if (isDescriptorOnly) { remotePlaybackSuspended = suspended; return }
        if (remotePlaybackSuspended == suspended) {
            if (suspended) {
                player.playWhenReady = false
                retireRemoteReplayQueues()
            }
            return
        }
        remotePlaybackSuspended = suspended
        archiveForwardBuffers.reset(false)
        if (suspended) {
            remoteTextWasDisabled = C.TRACK_TYPE_TEXT in player.trackSelectionParameters.disabledTrackTypes
            player.playWhenReady = false
            videoOn = false
            audioTrackEnabled = false
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            player.volume = 0f
            retireRemoteReplayQueues()
        } else {
            videoOn = false // The visibility budget must explicitly re-enable the actual video track.
            if (archiveVodSession != null) applyArchiveCaptionTrack(player.currentTracks)
            else player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, remoteTextWasDisabled || !avcProgrammeText).build()
        }
        // AppState restores visibility/audio under the existing single/multiple decoder budget.
    }
    /** Confirmed independent receiver owns playback. Release only seekable
     * replay periods; retain source/playlist and restore position before
     * preparation. Live windows must remain available for clock mapping. */
    private fun retireRemoteReplayQueues() {
        if (!app.grandvisor.cast.CastRecoveryPolicy.retireReplayQueues(remotePlaybackSuspended,
                parkedForArchive, player.mediaItemCount, player.playbackState == Player.STATE_IDLE,
                player.currentTimeline.isEmpty, player.isCurrentMediaItemLive, player.isCurrentMediaItemSeekable)) return
        remoteReplayStopped = true
        player.stop()
        memoryLoads.clearPending()
        Media3MemoryOwners.trimFreeBlocks(playbackAllocator, 0)
        updateMemoryOwner()
        playbackEvent("remote-replay-period-retired", "allocatorBytes=${playbackAllocator.totalBytesAllocated}")
    }

    internal fun prepareAfterRemoteHandback() {
        if (!remoteReplayStopped) return
        remoteReplayStopped = false
        if (!remotePlaybackSuspended && !parkedForArchive && player.mediaItemCount > 0 &&
            player.playbackState == Player.STATE_IDLE) prepareOrdinarySource()
    }
    private var videoSuppressedByProtectedComposition = false

    private var state = "Starting"
    private var size = ""
    internal var nativeSourceRendition by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    private val releaseGate = PlaybackReleaseGate()
    @Volatile private var playerReleaseConfirmed=false
    internal val terminalPlayerReleased get() = playerReleaseConfirmed
    private val bufferEpisodes = PlaybackBufferEpisodes()
    private var decoder = ""
    private var lastFeedProfileDiagnostic: String? = null
    var hevcProfileDiagnostic by mutableStateOf<String?>(null)
        private set
    private var licensed = false
    val hasLoadedDrmKeys: Boolean get() = licensed
    private var firstFrameRendered by mutableStateOf(false)
    private val diagnosticId = System.identityHashCode(this)
    private val planA31OwnerId = PlanA31PlaybackEndpoint.nextOwner.incrementAndGet()
    private lateinit var playbackAllocator: DefaultAllocator
    private val sourceAllocations = Media3SourceAllocationLedger()
    internal val programmeTrace = ProgrammeSinkTrace()
    private val archiveForwardBuffers = ArchiveForwardBufferPolicy(initialArchiveInFlightGuardTrial).also {
        it.bindProgrammeRecovery(programmeTrace.recovery)
    }
    private val archiveOptionalSoftBudgetBytes = initialArchiveSoftBudgetMiB.toLong() * 1024L * 1024L

    /** Same selected-lane qualification as the archive LoadControl. Only
     * optional upstream prefetch uses this separate conservative forecast. */
    internal fun archiveOptionalDemand(speed: Float): Triple<Long, Long, Long> {
        val highUs = archiveForwardBuffers.optionalTarget(android.os.SystemClock.elapsedRealtime(), speed)?.highUs ?: 0L
        val allocated = if (!::playbackAllocator.isInitialized) 0L else playbackAllocator.totalBytesAllocated.toLong() + playbackAllocator.unusedBytesAllocated.toLong()
        return Triple(allocated, archiveOptionalSoftBudgetBytes, (highUs + 999L) / 1000L)
    }
    private var archiveBufferSourceToken: Any? = null
    private var archiveBufferScheduler: ArchiveForwardBufferPolicy.SchedulerWindow? = null
        set(value) {
            if (field !== value) steadyFreeTrim.reset()
            field = value
        }

    private var parkedForArchive = false
    internal var deferredClearOrdinarySource = false
        private set
    private var activeAudioDecoders = 0
    internal var activeArchiveAudioDecoderName: String? = null
        private set
    internal val observedAudioDecoderCount get()=activeAudioDecoders
    internal var audioDecoderLifecycleEvents = 0L
        private set
    internal var archiveReuseResult: Int? = null
        private set
    internal var archiveReuseFormat: String? = null
        private set
    internal val videoDecoderLifecycleEvents get()=decoderReleaseRevision.value
    internal val a401AudioEvents = A401AudioEvents()
    internal var observedAudioUnderruns=0L
        private set
    internal var audioTrackLifecycleEvents=0L
        private set
    internal var activeAudioTracks=0
        private set
    internal var audioSinkErrors=0L
        private set
    internal var audioPositionStarts=0L
        private set
    private var advancingProgrammeAudio = false
    internal fun programmeAudioReady(muted: Boolean): Boolean =
        muted || advancingProgrammeAudio && activeAudioTracks > 0 && audioTrackEnabled

    private val memoryLoads = Media3LoadLedger()
    @Volatile private var memoryOwnerRetired = false
    private var registeredVideoMetadata:VideoFrameMetadataListener? = null
    private var trimAfterSeek = false
    private val steadyFreeTrim = SteadyArchiveFreeTrimPolicy()
    internal fun observeSteadyArchiveFreePool(enabled: Boolean) {
        if (memoryOwnerRetired) return
        val source = archiveBufferSourceToken
        val display = outputDisplayOwner
        val eligible = enabled && source != null && display != null && archiveVodSession != null &&
            !parkedForArchive && !remotePlaybackSuspended && !trimAfterSeek && firstFrameRendered &&
            player.playbackState == Player.STATE_READY && player.isPlaying && player.playWhenReady
        if (steadyFreeTrim.observe(android.os.SystemClock.elapsedRealtime(), eligible,
                if (eligible) playbackAllocator.unusedBytesAllocated else 0)) {
            val released = Media3MemoryOwners.trimFreeBlocks(playbackAllocator)
            playbackEvent("steady-free-trim", "releasedBytes=$released freeBytes=${playbackAllocator.unusedBytesAllocated}")
        }
    }
    private fun trimInactivePool() {
        if (parkedForArchive || (remotePlaybackSuspended && activeVideoDecoderCount == 0 && activeAudioDecoders == 0)) {
            Media3MemoryOwners.trimFreeBlocks(playbackAllocator, 0)
        }
    }
    private fun updateMemoryOwner() {
        if (memoryOwnerRetired) return
        val player=playerOrNull?:return
        val role = when {
            parkedForArchive && player.mediaItemCount == 0 -> "ARCHIVE_PARKED"
            remotePlaybackSuspended -> "REMOTE"
            archiveVodSession != null || protectedLiveDashSource != null -> "COMPOSED"
            else -> "SOURCE"
        }
        Media3MemoryOwners.update(playbackAllocator, role, activeVideoDecoderCount, activeAudioDecoders,
            player.mediaItemCount, if (player.currentTracks.groups.any { it.isSelected })
                player.totalBufferedDuration.coerceAtLeast(0) else -1L, -1, memoryLoads.snapshot())
    }
    private var loggedClock = false
    private var firstFrameLogged = false
    private var seekSequence = 0
    private var pendingSeekAtMs: Long? = null
    private var pendingSeekTargetMs = -1L
    private var pendingSeekReadyAtMs: Long? = null
    private var archiveStartupAtMs: Long? = null
    private var archiveStartupSequence = 0L
    private var bufferStartMs: Long? = null
    private var archiveReuseCandidateRevision: Long? = null
    private var lastSampleUptimeMs = 0L
    private var lastSamplePositionMs = 0L
    private var lastSampleRendered = -1
    private var lastSampleDropped = -1

    internal fun planA31Endpoint(): PlanA31PlaybackEndpoint {
        val path = planSOutputPath()
        val revision = when (path) {
            "DIRECT_SURFACE_VIEW" -> directLifecycle.generation
            "COMPOSED_TEXTURE_VIEW", "COMPOSED_SURFACE_VIEW" -> composedOutputRevision
            else -> null
        }
        return PlanA31PlaybackEndpoint(planA31OwnerId, path, revision, planSOutputDisplayId(),
            activeVideoDecoderCount, videoDecoderLifecycleEvents, observedAudioDecoderCount,
            audioDecoderLifecycleEvents, activeAudioTracks, audioTrackLifecycleEvents, audioPositionStarts,
            observedAudioUnderruns, audioSinkErrors, playerOrNull?.isPlaying == true, programmeTrace.snapshot())
    }

    internal fun planA31OwnerSample(): org.json.JSONObject = planA31Endpoint().json()
        .put("materialized", playerOrNull != null)
        .put("protectedOffer", sourceStream.licenseUrl != null)
        .put("sourceLive", playerOrNull?.takeUnless { it.currentTimeline.isEmpty }?.isCurrentMediaItemLive ?: org.json.JSONObject.NULL)
        .put("sourceBackend", when {
            archiveVodSession != null -> "CLEAR_ARCHIVE"
            protectedLiveDashSource != null -> "ROLLING_DASH"
            else -> "MEDIA3_SOURCE"
        })

    private fun playbackEvent(event: String, detail: String) {
        if (DiagnosticLogs.recording) {
            val window=PlanJCaptureScope.id?.let{" planJCaptureId=$it"}.orEmpty()
            Log.i("PitwallPlayback", "feed=$diagnosticId uptimeMs=${android.os.SystemClock.elapsedRealtime()} event=$event $detail$window")
        }
    }

    internal val avcSyncWindows get() = outputCadence.avcWindow.recent
    private enum class AvcRole { PROGRAMME, PLAYING_SECONDARY, PAUSED_SECONDARY, DEFERRED }
    private class AvcLease(val owner: Any, val role: AvcRole) {
        var commentary: AvcCommentary? = null
    }
    private class AvcCommentary(
        val children: Map<Int, Int>,
        val primary: TrackSelectionOverride,
        val priorOverrides: List<TrackSelectionOverride>,
    ) {
        val committed = AvcCommentaryText.Committed(primary)
    }
    private lateinit var avcAudioSources: (PreparedArchivePlaylistStore) -> HlsMediaSource.Factory
    private var avcLease: AvcLease? = null
    internal fun observeArchiveAvc(enabled: Boolean) { outputCadence.observeArchiveAvc = enabled }

    internal val canTransferAvc get() = !memoryOwnerRetired && !remotePlaybackSuspended &&
        !deferredClearOrdinarySource && !parkedForArchive && !videoSuppressedByProtectedComposition &&
        !hasLoadedDrmKeys && sourceStream.licenseUrl == null && playerOrNull?.isReleased == false &&
        videoOn && avcLease == null

    private fun dormantAvcSource(): Boolean {
        if (!deferredClearOrdinarySource || !parkedForArchive || videoOn ||
            activeVideoDecoderCount != 0 || activeAudioDecoders != 0) return false
        val local = playerOrNull ?: return isDescriptorOnly && initializePlayer != null
        return !local.isReleased && local.mediaItemCount == 0 &&
            local.playbackState == Player.STATE_IDLE && !local.playWhenReady
    }

    private fun directAvcRole(): AvcRole? {
        if (avcLease != null || memoryOwnerRetired || remotePlaybackSuspended ||
            sourceStream.licenseUrl != null || hasLoadedDrmKeys ||
            archiveVodSession != null || protectedLiveDashSource != null) return null
        if (dormantAvcSource()) return AvcRole.DEFERRED
        val local = playerOrNull ?: return null
        if (deferredClearOrdinarySource || parkedForArchive || local.isReleased ||
            local.playerError != null || local.mediaItemCount != 1 || local.isCurrentMediaItemLive) return null
        if (!videoOn && videoSuppressedByProtectedComposition && !local.playWhenReady &&
            activeVideoDecoderCount == 0 && activeAudioDecoders == 0 && !audioTrackEnabled)
            return AvcRole.PAUSED_SECONDARY
        val format = local.videoFormat ?: return null
        if (!videoOn || videoSuppressedByProtectedComposition || !local.isPlaying ||
            activeVideoDecoderCount != 1 || format.sampleMimeType != MimeTypes.VIDEO_H264 ||
            format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE) return null
        // An already running compatibility feed can stay visible during
        // preflight. Only the audible player may provide the clock.
        return when {
            !audioTrackEnabled && activeAudioDecoders == 0 -> AvcRole.PLAYING_SECONDARY
            audioTrackEnabled && local.audioFormat != null -> AvcRole.PROGRAMME
            else -> null
        }
    }

    internal val canTransferDirectAvc get() = directAvcRole() != null
    internal val playingAvcSecondary get() = directAvcRole() == AvcRole.PLAYING_SECONDARY
    internal fun canClaimDirectAvc(programme: Boolean): Boolean {
        val role = directAvcRole() ?: return false
        return programme == (role == AvcRole.PROGRAMME)
    }

    /** Only the programme contributes a running clock. Never construct or
     * prepare a deferred player to claim a secondary camera. */
    internal fun takeDirectAvcVideo(owner: Any, programme: Boolean) {
        val role = checkNotNull(directAvcRole())
        check(programme == (role == AvcRole.PROGRAMME))
        claimAvcVideo(owner, role)
    }

    /** Preserve the original timeline and user overrides. Stop the secondary
     * loaders after handoff, leaving just the programme player running. */
    internal fun takeAvcVideo(owner: Any, programme: Boolean) {
        check(canTransferAvc)
        claimAvcVideo(owner, if (programme) AvcRole.PROGRAMME else AvcRole.PLAYING_SECONDARY)
    }

    private fun claimAvcVideo(owner: Any, role: AvcRole) {
        avcLease = AvcLease(owner, role)
        if (role == AvcRole.DEFERRED) return
        setProtectedCompositionVideoRole(false, viewW, viewH)
        if (role != AvcRole.PROGRAMME) {
            parkedForArchive = true
            player.stop()
        }
    }

    internal val hasAttachedAvcCommentary get() = avcLease?.commentary != null

    private fun avcProgrammeLease(owner: Any): AvcLease? = avcLease?.takeIf {
        it.owner === owner && it.role == AvcRole.PROGRAMME && !memoryOwnerRetired &&
            !videoOn && !parkedForArchive && archiveVodSession == null &&
            protectedLiveDashSource == null && playerOrNull?.isReleased == false
    }

    /** The caller verifies each separate clear audio playlist against the
     * programme timeline. Install before binding the AVC clock: replacing
     * the source can send a position discontinuity even on the same player. */
    internal fun installAvcCommentary(owner: Any, choices: Map<Int, Uri>, prepared: PreparedArchivePlaylistStore,
                                      position: Long, play: Boolean): Boolean {
        val lease = avcProgrammeLease(owner) ?: return false
        if (lease.commentary != null || remotePlaybackSuspended || hasLoadedDrmKeys ||
            sourceStream.licenseUrl != null || player.playerError != null || player.isCurrentMediaItemLive ||
            choices.size !in 1..7 || choices.values.any {
                it.scheme != "https" || it.host.isNullOrBlank() || it.userInfo != null || it.fragment != null
            }) return false
        val current = player.currentTracks.groups.singleOrNull {
            it.type == C.TRACK_TYPE_AUDIO && it.isSelected
        } ?: return false
        val selected = (0 until current.length).filter { current.isTrackSelected(it) }
        if (selected.isEmpty() || selected.any { !current.isTrackSupported(it) ||
                current.getTrackFormat(it).drmInitData != null ||
                current.getTrackFormat(it).cryptoType != C.CRYPTO_TYPE_NONE }) return false
        // Preserve the exact commentary language and adaptive selection, even
        // when an alternate also advertises itself as the default track.
        val group = current.mediaTrackGroup
        val primary = TrackSelectionOverride(group.copyWithId("0:" + group.id), selected)
        val parameters = player.trackSelectionParameters
        val uris = choices.values.distinct()
        val attachment = AvcCommentary(choices.mapValues { uris.indexOf(it.value) + 1 }, primary,
            parameters.overrides.values.filter { it.mediaTrackGroup.type == C.TRACK_TYPE_AUDIO })
        val base = FilteringMediaSource(directSources().createMediaSource(originalMediaItem),
            setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT))
        val factory = avcAudioSources(prepared)
        val alternates = uris.map { uri ->
            val item = MediaItem.Builder().setUri(uri).setMimeType(MimeTypes.APPLICATION_M3U8).build()
            sourceAllocations.source(FilteringMediaSource(factory.createMediaSource(item), setOf(C.TRACK_TYPE_AUDIO)),
                Media3SourceAllocationLedger.Kind.PROGRAMME_AUDIO_SOURCE)
        }
        val merged = MergingMediaSource(true, false, base, *alternates.toTypedArray())
        lease.commentary = attachment
        try {
            player.trackSelectionParameters = parameters.buildUpon().setOverrideForType(primary).build()
            player.setMediaSource(merged, position.coerceAtLeast(0L))
            player.playWhenReady = play
            prepareOrdinarySource()
            return true
        } catch (failure: Exception) {
            try { restoreAvcCommentary(owner, position, play) }
            catch (rollback: Exception) { failure.addSuppressed(rollback) }
            throw failure
        }
    }

    private fun attachedAvcTrack(owner: Any, camera: Int?): TrackSelectionOverride? {
        val attached = avcProgrammeLease(owner)?.commentary ?: return null
        if (remotePlaybackSuspended || hasLoadedDrmKeys || sourceStream.licenseUrl != null ||
            player.playerError != null || player.isCurrentMediaItemLive) return null
        val groups = player.currentTracks.groups
        // childIndex deliberately excludes child zero. Require the original
        // programme group as well, so outgoing tracks cannot satisfy a request.
        val primary = groups.singleOrNull {
            it.type == C.TRACK_TYPE_AUDIO && it.mediaTrackGroup == attached.primary.mediaTrackGroup
        } ?: return null
        val child = if (camera == null) 0 else attached.children[camera] ?: return null
        val group = if (child == 0) primary else groups.singleOrNull {
            it.type == C.TRACK_TYPE_AUDIO && ArchiveAudioSelectionPlan.childIndex(it.mediaTrackGroup.id) == child
        } ?: return null
        fun supported(index: Int) = group.isTrackSupported(index) &&
            group.getTrackFormat(index).drmInitData == null && group.getTrackFormat(index).cryptoType == C.CRYPTO_TYPE_NONE
        if (child == 0) return attached.primary.takeIf { it.trackIndices.all(::supported) }
        val index = (0 until group.length).singleOrNull(::supported) ?: return null
        return TrackSelectionOverride(group.mediaTrackGroup, index)
    }

    // Discovery remains independent of CC toggles. An audio-only child
    // can stay attached while the original programme owns the text.
    internal fun supportedAvcCommentaryCameras(owner: Any): Set<Int> =
        avcProgrammeLease(owner)?.commentary?.children?.keys?.filterTo(mutableSetOf()) {
            attachedAvcTrack(owner, it) != null
        }.orEmpty()

    private fun selectableAvcTrack(owner: Any, camera: Int?): TrackSelectionOverride? {
        val target = attachedAvcTrack(owner, camera) ?: return null
        val attached = avcProgrammeLease(owner)?.commentary ?: return null
        // A different audio-only child needs the exact source handoff when
        // CC is on. A pending request cannot authorize a new selection.
        return target.takeIf {
            AvcCommentaryText.canSelect(captionsSelected, attached.primary, it, player.currentTracks,
                sameCamera = attached.committed.matches(camera, it))
        }
    }

    internal fun canSelectAttachedAvcCommentary(owner: Any, camera: Int?): Boolean =
        selectableAvcTrack(owner, camera) != null

    internal fun isAttachedAvcCommentarySelected(owner: Any, camera: Int?): Boolean {
        val target = attachedAvcTrack(owner, camera) ?: return false
        return AvcCommentaryText.selected(target, player.currentTracks)
    }

    private fun updateAvcTextOwner(tracks: androidx.media3.common.Tracks) {
        val primary = avcLease?.commentary?.primary
        val available = primary == null || AvcCommentaryText.ownsText(primary,
            player.trackSelectionParameters.overrides[primary.mediaTrackGroup], tracks)
        if (available == avcProgrammeText) return
        avcProgrammeText = available
        if (!remotePlaybackSuspended) setCaptions(captionsSelected, selectedCaptionLanguage)
    }

    internal fun selectAttachedAvcCommentary(owner: Any, camera: Int?): Boolean {
        val target = selectableAvcTrack(owner, camera) ?: return false
        return applyAttachedAvcTrack(target)
    }

    internal fun commitAttachedAvcCommentary(owner: Any, camera: Int?): Boolean {
        val target = attachedAvcTrack(owner, camera) ?: return false
        val committed = avcProgrammeLease(owner)?.commentary?.committed ?: return false
        return committed.commit(camera, target, player.trackSelectionParameters.overrides[target.mediaTrackGroup],
            player.currentTracks)
    }

    internal fun rollbackAttachedAvcCommentary(owner: Any, camera: Int?): Boolean {
        val committed = avcProgrammeLease(owner)?.commentary?.committed ?: return false
        if (remotePlaybackSuspended || hasLoadedDrmKeys || sourceStream.licenseUrl != null ||
            player.playerError != null || player.isCurrentMediaItemLive) return false
        // Restore only the exact previously verified override. A pending
        // change may temporarily leave currentTracks empty or on another child.
        return applyAttachedAvcTrack(committed.rollback(camera) ?: return false)
    }

    private fun applyAttachedAvcTrack(target: TrackSelectionOverride): Boolean {
        val parameters = player.trackSelectionParameters
        if (parameters.overrides[target.mediaTrackGroup] != target)
            player.trackSelectionParameters = parameters.buildUpon().setOverrideForType(target).build()
        // Invalidate immediately, including a CC toggle between dispatch
        // and the asynchronous Media3 track-selection callback.
        updateAvcTextOwner(player.currentTracks)
        return true
    }

    /** Restore the original item and audio overrides while retaining the
     * programme lease. Only returnAvcVideo may enable its video track. */
    internal fun restoreAvcCommentary(owner: Any, position: Long, play: Boolean): Boolean {
        val lease = avcProgrammeLease(owner) ?: return false
        val attached = lease.commentary ?: return false
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .apply { attached.priorOverrides.forEach { addOverride(it) } }
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()
        player.setMediaItem(originalMediaItem, position.coerceAtLeast(0L))
        player.playWhenReady = play && !remotePlaybackSuspended
        prepareOrdinarySource()
        lease.commentary = null
        updateAvcTextOwner(player.currentTracks)
        return true
    }

    internal fun returnAvcVideo(owner: Any, positionMs: Long, play: Boolean, enableProgrammeVideo: Boolean = true) {
        val lease = avcLease ?: return
        if (lease.owner !== owner) return
        try {
            if (lease.commentary != null && avcProgrammeLease(owner) != null)
                restoreAvcCommentary(owner, positionMs, play)
        } finally {
            if (avcLease === lease) avcLease = null
        }
        if (lease.role == AvcRole.DEFERRED || memoryOwnerRetired || playerOrNull?.isReleased != false) return
        val restart = parkedForArchive
        parkedForArchive = false
        val paused = lease.role == AvcRole.PAUSED_SECONDARY
        setProtectedCompositionVideoRole(!paused && (lease.role != AvcRole.PROGRAMME || enableProgrammeVideo), viewW, viewH)
        if (restart && player.mediaItemCount > 0 && player.playbackState == Player.STATE_IDLE) {
            player.seekTo(positionMs.coerceAtLeast(0))
            player.playWhenReady = !paused && play && !remotePlaybackSuspended
            if (paused) avcLoadPending = true else player.prepare()
            if (paused && audioTrackEnabled) wakeAvcStandby()
        }
    }
    internal val parkedAvcStandby get() = avcLease?.let { avcVideoRetired(it.owner, false) } == true

    internal fun avcVideoRetired(owner: Any, programme: Boolean): Boolean {
        val lease = avcLease ?: return false
        if (lease.owner !== owner || programme != (lease.role == AvcRole.PROGRAMME) ||
            memoryOwnerRetired || remotePlaybackSuspended || hasLoadedDrmKeys ||
            sourceStream.licenseUrl != null || showingVideo || activeVideoDecoderCount != 0) return false
        if (lease.role == AvcRole.DEFERRED) return dormantAvcSource()
        val local = playerOrNull ?: return false
        if (local.isReleased) return false
        local.videoDecoderCounters?.let {
            it.ensureUpdated()
            if (it.decoderReleaseCount < it.decoderInitCount) return false
        }
        return if (programme) local.audioFormat != null && local.isPlaying
            else parkedForArchive && activeAudioDecoders == 0 && local.playbackState == Player.STATE_IDLE
    }

    internal fun logPlaybackSample() {
        val player=playerOrNull
        if(memoryOwnerRetired||player==null){
            playbackEvent("sample","scope=NO_MATERIALIZED_PLAYER counters=UNKNOWN physicalPresentation=NOT_MEASURED")
            return
        }
        updateMemoryOwner()
        val counters = player.videoDecoderCounters
        counters?.ensureUpdated()
        val uptime = android.os.SystemClock.elapsedRealtime()
        val position = player.currentPosition
        val sampleIntervalMs = if (lastSampleUptimeMs > 0L) uptime - lastSampleUptimeMs else 0L
        val positionDeltaMs = if (lastSampleUptimeMs > 0L) position - lastSamplePositionMs else 0L
        val clockDifferenceMs = if (sampleIntervalMs > 0L && player.isPlaying) {
            positionDeltaMs - (sampleIntervalMs * player.playbackParameters.speed).toLong()
        } else 0L
        val rendered=counters?.renderedOutputBufferCount?:-1
        val dropped=counters?.droppedBufferCount?:-1
        val renderedDelta=if(lastSampleRendered>=0&&rendered>=lastSampleRendered)rendered-lastSampleRendered else -1
        val droppedDelta=if(lastSampleDropped>=0&&dropped>=lastSampleDropped)dropped-lastSampleDropped else -1
        lastSampleRendered=rendered;lastSampleDropped=dropped
        lastSampleUptimeMs = uptime
        lastSamplePositionMs = position
        playbackEvent("sample", "positionMs=${player.currentPosition} bufferedMs=${player.bufferedPosition} " +
            "state=${player.playbackState} playing=${player.isPlaying} decoder=${activeVideoDecoderName ?: "none"} " +
            "rendered=${counters?.renderedOutputBufferCount ?: 0} dropped=${counters?.droppedBufferCount ?: 0} " +
            "skipped=${counters?.skippedOutputBufferCount ?: 0} maxConsecutiveDrops=${counters?.maxConsecutiveDroppedBufferCount ?: 0} " +
            "sampleIntervalMs=$sampleIntervalMs mediaPositionDeltaMs=$positionDeltaMs " +
            "renderedDelta=$renderedDelta droppedDelta=$droppedDelta outputRoute=${if(outputCadence.composedSingle) "COMPOSED" else if(directLifecycle.tracksSurface) "DIRECT_SURFACE" else "OTHER"} directOutputStage=${if(!outputCadence.composedSingle&&directLifecycle.tracksSurface)directLifecycle.recovery.stage else "NOT_APPLICABLE"} physicalPresentation=NOT_MEASURED " +
            "mediaClockProgressionDifferenceMs=$clockDifferenceMs playbackSpeed=${player.playbackParameters.speed} " +
            "audioFormat=${player.audioFormat?.sampleMimeType ?: "none"} " +
            "media3InUseBytes=${playbackAllocator.totalBytesAllocated} parkedForArchive=$parkedForArchive mediaItems=${player.mediaItemCount} " +
            "videoDecoders=$activeVideoDecoderCount audioDecoders=$activeAudioDecoders audioHardwareClock=NOT_MEASURED")
    }
    private val videoOwners = VideoCodecOwners()
    private val rollingTimelineRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    private val decoderReleaseRevision=kotlinx.coroutines.flow.MutableStateFlow(0L)
    var activeVideoDecoderCount by mutableStateOf(0)
        private set
    val activeVideoDecoderName: String? get() = decoder.takeIf { activeVideoDecoderCount > 0 && it.isNotBlank() }
    val hasRenderedFirstFrame: Boolean get() = firstFrameRendered
    private var directPrepareDispatchNs:Long?=null
    private var directPrepareReturnNs:Long?=null
    private fun prepareOrdinarySource(){
        avcLoadPending = false
        directPrepareDispatchNs=if(DiagnosticLogs.recording)System.nanoTime()else null
        directPrepareReturnNs=null
        player.prepare()
        if(directPrepareDispatchNs!=null)directPrepareReturnNs=System.nanoTime()
    }
    private var directSelectionReceipt:DirectSelectionFrameReceipt?=null
    internal fun directSelectionFrame(tapElapsedMs:Long,tapNs:Long):DirectSelectionFrameReceipt? =
        directSelectionReceipt?.takeIf {
            planSOutputPath()=="DIRECT_SURFACE_VIEW" && firstFrameRendered &&
                it.matches(tapElapsedMs,tapNs,sourceStream.profileLabel,directLifecycle.generation,seekSequence)
        }

    internal var planRFirstFrameSerial=0L
        private set
    internal var firstDirectPrepareMs = -1L
        private set
    internal var planRFirstFrameAtMs=0L
        private set
    internal var planRFirstFrameMediaPositionMs=-1L
        private set
    internal fun restartForPlanR(positionMs:Long) {
        // Stop the old source, then construct a new immutable transport owner.
        // The same player, DRM manager, track selector, allocator and surface
        // remain in use. Old asynchronous opens cannot adopt the new profile.
        player.stop()
        firstFrameRendered=false;error=null;problem=null
        if(!player.isCurrentMediaItemLive&&archiveVodSession==null)fit.fastStart=true
        player.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT)
        player.setMediaSource(directSources().createMediaSource(originalMediaItem),positionMs.coerceAtLeast(0L))
        prepareOrdinarySource()
        player.playWhenReady=true
    }
    private var cachedHardwareDescription: Pair<String, String>? = null
    internal val selectedVideoTrackCount: Int get() = playerOrNull?.currentTracks?.groups?.sumOf { group ->
        if (group.type == C.TRACK_TYPE_VIDEO) (0 until group.mediaTrackGroup.length).count { group.isTrackSelected(it) } else 0
    } ?: 0
    /** Exact selected programme/CC owner at action or system-sample
     * boundaries. Never log raw group IDs, URIs or DRM metadata. */
    internal fun planSProgrammeEvidence(expectedLabel: String?, muted: Boolean, captionsRequested: Boolean): org.json.JSONObject {
        val player = playerOrNull?.takeUnless { memoryOwnerRetired }
        if (player == null) return org.json.JSONObject().put("expectedProgramme", expectedLabel ?: org.json.JSONObject.NULL)
            .put("audioVerdict", "UNVERIFIED").put("captionVerdict", "UNVERIFIED")
            .put("verdict", "UNVERIFIED").put("scope", if (memoryOwnerRetired) "RETIRED" else "DESCRIPTOR_ONLY")
        val tracks = player.currentTracks.groups
        val audio = tracks.filter { it.type == C.TRACK_TYPE_AUDIO }
        val captions = tracks.filter { it.type == C.TRACK_TYPE_TEXT }
        // An adaptive group can flag several formats; that is still
        // one programme, not multiple simultaneous audio decoders.
        fun selected(groups: List<androidx.media3.common.Tracks.Group>) = groups.count { it.isSelected }
        fun offered(groups: List<androidx.media3.common.Tracks.Group>) =
            groups.any { g -> (0 until g.length).any(g::isTrackSupported) }
        fun language(groups: List<androidx.media3.common.Tracks.Group>) = org.json.JSONArray().also { array ->
            for (g in groups) for(i in 0 until g.length) if(g.isTrackSelected(i)) {
                val lang=g.getTrackFormat(i).language?.takeIf { it.matches(Regex("[A-Za-z0-9-]{1,20}")) }
                array.put(lang ?: org.json.JSONObject.NULL)
            }
        }
        val archive = archiveVodSession != null
        val audioSelected = selected(audio)
        val captionSelected = selected(captions)
        val ownerLabel = if(archive)archiveProgrammeLabel else sourceStream.profileLabel
        fun childMatches(groups: List<androidx.media3.common.Tracks.Group>, expected: Int?): Boolean? {
            if(expected==null)return null
            val group=groups.singleOrNull { it.isSelected } ?: return null
            return ArchiveAudioSelectionPlan.childIndex(group.mediaTrackGroup.id)?.let { it==expected }
        }
        val labelMatches = if(expectedLabel==null || ownerLabel==null)null else expectedLabel==ownerLabel
        val audioMatches = if(audioSelected==0)null else if(labelMatches!=true)labelMatches else if(archive)
            childMatches(audio,archiveSelectedAudioUri?.let { archiveAudioChildren.indexOf(it)+1 } ?: 0)
            else true
        val captionMatches = if(captionSelected==0)null else if(labelMatches!=true)labelMatches else if(archive)
            childMatches(captions,archiveCaptionChildren[archiveProgrammeLabel]) else true
        val audioOffered = offered(audio)
        val captionsOffered = if(archive)availableCaptionTracks.isNotEmpty() else offered(captions)
        val verdict=PlanSProgrammeEvidence.check(PlanSProgrammeEvidence.Input(muted,captionsRequested,
            audioOffered,audioSelected,audioMatches,captionsOffered,captionSelected,captionMatches))
        return org.json.JSONObject().put("expectedProgramme",expectedLabel ?: org.json.JSONObject.NULL)
            .put("ownerProgramme",ownerLabel ?: org.json.JSONObject.NULL)
            .put("audioGroupsSelected",audioSelected).put("audioOffered",audioOffered)
            .put("captionGroupsSelected",captionSelected).put("captionOffered",captionsOffered)
            .put("audioLanguages",language(audio)).put("captionLanguages",language(captions))
            .put("audioVerdict",verdict.audio.name).put("captionVerdict",verdict.captions.name)
            .put("verdict",verdict.combined.name).put("scope","SELECTED_TRACKS_NOT_AUDIBLE_OR_VISIBLE")
    }

    internal fun compositionPlaybackEvidence(): String {
        val player = playerOrNull?.takeUnless { memoryOwnerRetired }
        if (player == null) return "decoder=UNKNOWN player=UNKNOWN scope=${if (memoryOwnerRetired) "RETIRED" else "DESCRIPTOR_ONLY"}"
        val counters = player.videoDecoderCounters
        counters?.ensureUpdated()
        val format = player.videoFormat
        return "decoder=${activeVideoDecoderName ?: "none"} hardware=$activeVideoDecoderHardware " +
            "drm=${drmLevel.ifBlank { "unknown" }} keysLoaded=$hasLoadedDrmKeys " +
            "firstFrame=$hasRenderedFirstFrame selectedVideoTracks=$selectedVideoTrackCount " +
            "codedFormat=${format?.width ?: 0}x${format?.height ?: 0} fps=${format?.frameRate ?: -1f} " +
            "surface=${composedSurfaceWidth}x$composedSurfaceHeight positionMs=${player.currentPosition} " +
            "bufferedMs=${player.totalBufferedDuration} rendered=${counters?.renderedOutputBufferCount ?: 0} " +
            "dropped=${counters?.droppedBufferCount ?: 0} playing=${player.isPlaying}"
    }

    internal val renderedVideoFrames: Int get() {
        val counters = playerOrNull?.takeUnless { memoryOwnerRetired }?.videoDecoderCounters ?: return 0
        counters.ensureUpdated()
        return counters.renderedOutputBufferCount
    }
    val activeVideoDecoderHardware: String get() = runCatching {
        val name = activeVideoDecoderName ?: return@runCatching "hardware UNVERIFIED"
        cachedHardwareDescription?.takeIf { it.first == name }?.let { return@runCatching it.second }
        val info = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos
            .firstOrNull { it.name == name || it.name == name.removeSuffix(".secure") }
        val description = when (info?.isHardwareAccelerated) {
            true -> "hardware YES"
            false -> "hardware NO"
            null -> "hardware UNVERIFIED"
        }
        cachedHardwareDescription = name to description
        description
    }.getOrDefault("hardware UNVERIFIED")
    private var speed = 1f
    private val videoDropRate = VideoDropRate()
    @Volatile private var error: String? = null
    /** Why this feed isn't playing, in plain words, for the tile to show. Null while it's fine. */
    var problem by mutableStateOf<String?>(null)
        private set
    /** Waiting on the stream: starting, or stalled until more arrives. */
    var buffering by mutableStateOf(true)
        private set

    // The G09's Amlogic OMX path still showed frame corruption when Auto climbed through
    // several resolutions, even after making each resolution change replace the codec.
    private val stableTvResolution = isTclG09()

    // The 720p F1 variant on G09 is a cropped 1920x1088 frame, so it offers no decoder
    // size saving. For Auto, favor the full-frame rendition and keep the user's explicit caps.
    private fun qualityWidth(quality: VideoQuality) =
        if (stableTvResolution && quality == VideoQuality.AUTO) VideoQuality.P1080.maxWidth else quality.maxWidth
    private fun qualityHeight(quality: VideoQuality) =
        if (stableTvResolution && quality == VideoQuality.AUTO) VideoQuality.P1080.maxHeight else quality.maxHeight

    private val fit = TileFit().apply {
        qualityHeight = videoQuality.targetHeight
        fastStart = preferFastStart || startMs != C.TIME_UNSET
    }
    private var selectedVideoQuality = videoQuality
    internal var offeredSourceVideoSizes by mutableStateOf<List<Pair<Int, Int>>>(emptyList())
        private set
    internal var capturedSourceVideoSizes by mutableStateOf<List<Pair<Int, Int>>?>(null)
        private set

    internal fun recordCapturedSourceOffers(sizes: List<Pair<Int, Int>>) {
        if (capturedSourceVideoSizes != sizes) capturedSourceVideoSizes = sizes
    }
    var sourceQualityNotice by mutableStateOf<String?>(null)
        private set

    private fun refreshMissingQualityNotice() {
        val next = if (archiveVodSession != null || protectedLiveDashSource != null) null
            else QualityDisclosurePolicy.unavailableManualCap(
                selectedVideoQuality, offeredSourceVideoSizes)
        if (sourceQualityNotice != next) sourceQualityNotice = next
    }

    private var externalQualityFloor = false
    private lateinit var sourceTrackSelector: androidx.media3.exoplayer.trackselection.DefaultTrackSelector
    internal val hasSourceResources: Boolean
        get() = ::playbackAllocator.isInitialized || ::sourceTrackSelector.isInitialized
    private var audioTrackEnabled = false

    // Written on the playback thread when the DRM session opens.
    @Volatile private var drmLevel = ""
    internal val planJDrmLevel get()=drmLevel.takeIf{it.isNotBlank()}

    init {
        check(!descriptorOnly || deferClearOrdinaryPrepare)
        if (descriptorOnly) {
            check(!offlineHudProof && !startWithVideo && stream.licenseUrl == null && !directPreloadOnly)
            deferredClearOrdinarySource = true
            parkedForArchive = true
            buffering = false
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.DESCRIPTOR_CREATED)
        }
        initializePlayer = { initializePlayer = null; initializePlayerImpl(context, stream, ascendon, entitlement, userAgent, forceL3, startWithVideo, startMs, initialArchiveSoftBudgetMiB, deferClearOrdinaryPrepare, if (descriptorOnly) captionsSelected else subtitles, commentary, if (descriptorOnly) selectedCaptionLanguage else captionLanguage, if (descriptorOnly) selectedVideoQuality else videoQuality) }
        if (!descriptorOnly) initializePlayer?.invoke()
    }

    private fun initializePlayerImpl(context: Context, stream: PlayInfo, ascendon: String, entitlement: String, userAgent: String, forceL3: Boolean, startWithVideo: Boolean, startMs: Long, initialArchiveSoftBudgetMiB: Int, deferClearOrdinaryPrepare: Boolean, subtitles: Boolean, commentary: String, captionLanguage: String, videoQuality: VideoQuality) {
        check(!offlineHudProof || (BuildConfig.DEBUG && stream.url == "https://offline.invalid/hud.mpd" &&
            stream.licenseUrl == null && ascendon.isEmpty() && entitlement.isEmpty() && !startWithVideo))
        if (stream.allowHevcProfileProbe) {
            HevcFeedProfileCapture.registerFeed(sourceStream.profileGroup, sourceStream.profileLabel)
        }
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setAllowCrossProtocolRedirects(false)

        MediaOriginRecovery.configure(context.applicationContext)
        val licenseCallback = HttpMediaDrmCallback(stream.licenseUrl, http).apply {
            setKeyRequestProperty("ascendontoken", ascendon)
            setKeyRequestProperty("entitlementtoken", entitlement)
        }

        // Software DRM (L3) is what desktop Chrome gets. It skips the phone's limited pool of
        // secure hardware decoders, which is what allows several feeds at once.
        val drmProvider = ExoMediaDrm.Provider { uuid ->
            try {
                FrameworkMediaDrm.newInstance(uuid).also { drm ->
                    if (forceL3) {
                        // L3 is a preference, not a fatal requirement. Some TV firmware refuses
                        // this property; continue at the device's actual security level instead.
                        runCatching { drm.setPropertyString("securityLevel", "L3") }
                            .onFailure { failure ->
                                drmWarning = "L3 unavailable; using device DRM"
                                Log.w("GrandVisorDRM", "Device refused L3; retaining its security level", failure)
                            }
                    }
                    drmLevel = runCatching { drm.getPropertyString("securityLevel") }.getOrNull()?.takeIf { it.isNotBlank() } ?: "?"
                    if (stream.allowHevcProfileProbe) {
                        HevcFeedProfileCapture.updateDrm(sourceStream.profileGroup, sourceStream.profileLabel, drmLevel, keysLoaded = false)
                    }
                    usesSoftwareDrm = drmLevel.equals("L3", ignoreCase = true)
                    if (forceL3 && !usesSoftwareDrm && drmWarning == null) {
                        drmWarning = "Requested L3; device reports $drmLevel"
                    }
                }
            } catch (e: UnsupportedDrmException) {
                error = "Widevine unavailable on this phone"
                DummyExoMediaDrm()
            }
        }

        drmManager = DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, drmProvider)
            .build(licenseCallback)

        // Observe bounded init metadata for registered F1 feeds so an already-playing feed can
        // be compared later. Capture media-fragment metadata only for the two user-selected feeds.
        // The byte stream passed to Media3, Widevine and the decoder is unchanged.
        directSources = {
        val recoveryMedia = MediaOriginRecovery.Factory(PlanRMediaTransport.factory(userAgent),
            if (avcStandbyPreparing) OriginRecoveryPriority.PREPARATION else OriginRecoveryPriority.PROGRAMME)
        if (avcStandbyPreparing) avcStandbyOrigin = recoveryMedia
        val directMedia=mediaSourceDecorator?.invoke(recoveryMedia)?:recoveryMedia
        val mediaDataSourceFactory: DataSource.Factory = if (stream.allowHevcProfileProbe) {
            DataSource.Factory {
                CmafMetadataInspectingDataSource(
                    upstream = directMedia.createDataSource(),
                    shouldCaptureInit = {
                        HevcFeedProfileCapture.shouldCaptureCmafInit(sourceStream.profileGroup, sourceStream.profileLabel)
                    },
                    shouldCaptureMedia = {
                        HevcFeedProfileCapture.shouldCaptureCmaf(sourceStream.profileGroup, sourceStream.profileLabel)
                    },
                    onCmafResponse = { bytes ->
                        val initReport = HevcFeedProfileCapture.cmafInitializationReport(
                            sourceStream.profileGroup, sourceStream.profileLabel
                        )
                        val report = runCatching { CmafBoxInspector.inspect(bytes, initReport) }.getOrNull()
                        if (report == null) {
                            HevcFeedProfileCapture.recordCmafParseFailure(sourceStream.profileGroup, sourceStream.profileLabel)
                        } else {
                            HevcFeedProfileCapture.recordCmafReport(sourceStream.profileGroup, sourceStream.profileLabel, report)
                            ProtectedHevcLiveComposition.recordCmafResponse(
                                sourceStream.profileGroup, sourceStream.profileLabel, bytes, report
                            )
                        }
                    },
                    onCaptureSkipped = {
                        HevcFeedProfileCapture.recordCmafCaptureSkipped(sourceStream.profileGroup, sourceStream.profileLabel)
                    }
                )
            }
        } else {
            directMedia
        }
        sourceAllocations.factory(DefaultMediaSourceFactory(mediaDataSourceFactory).setDrmSessionManagerProvider { drmManager }
            .setLoadErrorHandlingPolicy(BoundedMediaNetworkRetryPolicy(context.applicationContext)),
            Media3SourceAllocationLedger.Kind.SOURCE_MIXED)
        }
        val sources=directSources()
        avcAudioSources = { prepared ->
            val origin = MediaOriginRecovery.Factory(PlanRMediaTransport.factory(userAgent))
            val manifests = prepared.factory(origin, verifiedOnly = true)
            val dataSources = HlsDataSourceFactory { type ->
                if (type == C.DATA_TYPE_MANIFEST) manifests.createDataSource() else origin.createDataSource()
            }
            HlsMediaSource.Factory(dataSources)
                .setDrmSessionManagerProvider { androidx.media3.exoplayer.drm.DrmSessionManager.DRM_UNSUPPORTED }
                .setLoadErrorHandlingPolicy(BoundedMediaNetworkRetryPolicy(context.applicationContext))
        }
        // Each newly installed archive owns its audio/caption transport; old
        // children retain their original factory during decoder handoff.
        val programmeDrm = ArchiveProgrammeDrm(drmManager)
        archiveAudioSources = { session, installation ->
            val origin = MediaOriginRecovery.Factory(PlanRMediaTransport.factory(userAgent))
            fun source(child: Int, role: String): HlsMediaSource.Factory {
                val network = PreparedArchivePlaylistStore.ManifestNetwork(session.codecFormatId, installation, child, role, origin)
                val manifests = session.preparedProgrammeDataSourceFactory(network)
                val hls = HlsDataSourceFactory { type ->
                    if (type == C.DATA_TYPE_MANIFEST) manifests.createDataSource() else origin.createDataSource()
                }
                return HlsMediaSource.Factory(hls).setDrmSessionManagerProvider { programmeDrm }
                    .setLoadErrorHandlingPolicy(BoundedMediaNetworkRetryPolicy(context.applicationContext))
            }
            ::source
        }

        // Starts once a second of picture is in rather than the default 2.5 (2 rather than 5 after
        // a stall): F1's chunks are almost 6 s each, so a feed starting mid-chunk otherwise waits
        // for the next one too.
        val renderers = ThinningRenderersFactory(context, outputCadence, programmeTrace, archiveRenderer)
        val bandwidth = androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(context)
        // Descriptors may never become players. Allocate these Media3
        // resources only when their actual owner is being constructed.
        playbackAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
        sourceTrackSelector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context, TileFitSelectionFactory(fit))
        ownedPlayer = if (directPreloadOnly) {
            // Only one source-prepared candidate, no separate active player.
            // Preserve the normal factory, per-feed allocator and track policy.
            check(!offlineHudProof && !startWithVideo && stream.licenseUrl == null)
            val (staged, preload) = DirectSourcePreload.build(context, sources, renderers,
                sourceTrackSelector, bandwidth, PitwallPlayerMemoryPolicy.loadControl(
                    playbackAllocator, PitwallPlayerMemoryPolicy.Role.FEED, archiveForwardBuffers,
                    initialArchiveSoftBudgetMiB))
            directSourcePreload = preload
            staged
        } else PitwallPlayerMemoryPolicy.build(
            ExoPlayer.Builder(context, renderers)
                // Avoid one synchronous MediaMetrics service per feed during
                // multiview teardown. Keep the app's analytics and codec listeners.
                .setUsePlatformDiagnostics(false)
                .setMediaSourceFactory(sources)
                .setTrackSelector(sourceTrackSelector)
                .setBandwidthMeter(bandwidth),
            playbackAllocator, PitwallPlayerMemoryPolicy.Role.FEED, archiveForwardBuffers,
            initialArchiveSoftBudgetMiB)
        Media3MemoryOwners.register(playbackAllocator, "feed-$diagnosticId", sourceAllocations)
        val codecReleaseTiming = archiveRenderer.rawTiming
        archiveRenderer.onRendererReset = { sceneCodecCorrelation.reset() }
        var lastCodecReleaseLogNs = 0L
        val metadataListener = object : VideoFrameMetadataListener {
            override fun onVideoFrameAboutToBeRendered(
                presentationTimeUs: Long, releaseTimeNs: Long, format: Format, mediaFormat: MediaFormat?
            ) {
                // A queued playback-thread callback may race main-thread teardown.
                if (memoryOwnerRetired) return
                val now = System.nanoTime()
                // Only the explicitly submitted bridge interval belongs to the
                // replacement prior to Media3's scheduled format transition.
                val rendered = archiveRenderer.readAhead.visible
                val codecTimeUs = rendered?.receipts?.codecTimeUs(presentationTimeUs) ?: presentationTimeUs
                val early=rendered?.let { bridge ->
                    if (presentationTimeUs>=bridge.receipts.untilUs) archiveRenderer.readAhead.visible=null
                    bridge.source.takeIf { bridge.receipts.renderable(presentationTimeUs) }
                }
                val frameId=early?.codecFormatId ?: format.id
                val frameWidth=early?.width ?: format.width
                val frameHeight=early?.height ?: format.height
                sceneCodecCorrelation.selectionTrace?.codecFrame(this@FeedPlayer,sceneCodecCorrelation,
                    frameId,frameWidth,frameHeight,presentationTimeUs)
                // Media3 reports metadata immediately before renderOutputBufferV21.
                // Match the actual release sent to the Surface while retaining
                // the original schedule below, including every raw backstep.
                val clock = archiveRenderer.releaseClock
                val surfaceReleaseNs = clock.previewMetadata(presentationTimeUs, releaseTimeNs,
                    archiveVodSession != null && outputCadence.composedSingle)
                sceneCodecCorrelation.atlasFence.codecFrame(frameId, frameWidth, frameHeight,
                    presentationTimeUs, surfaceReleaseNs, now, codecTimeUs)
                sceneCodecCorrelation.onCodecFrame(presentationTimeUs, surfaceReleaseNs, now, frameId, codecTimeUs)
                if (!DiagnosticLogs.recording) return
                archiveVodSession?.takeIf { format.id==it.codecFormatId }?.startupMediaStageOnce(
                    HevcArchiveVodSession.StartupMediaStage.MEDIA3_FIRST_VIDEO_FRAME_RELEASE_REQUEST)
                codecReleaseTiming.record(presentationTimeUs, releaseTimeNs, now)
                if (Trace.isEnabled()) {
                    Trace.setCounter("PitwallCodecPtsMs", presentationTimeUs / 1000L)
                    Trace.setCounter("PitwallCodecPlannedReleaseMs", releaseTimeNs / 1_000_000L)
                }
                if (now - lastCodecReleaseLogNs >= 5_000_000_000L) {
                    val sample = codecReleaseTiming.snapshotAndReset()
                    val tag = if (outputCadence.composedSingle) "SCENE_CODEC_RELEASE" else "DIRECT_CODEC_RELEASE"
                    Log.i("GrandVisorSingleDecoder", "$tag frames=${sample.frames} " +
                        "ptsBins13_19_23_30_45_100=${sample.ptsIntervals.compact()} " +
                        "plannedReleaseBins13_19_23_30_45_100=${sample.plannedReleaseIntervals.compact()} " +
                        "plannedLeadP95UpperMs=${sample.plannedReleaseLead.percentileUpperMs(95)} " +
                        "callbacksAfterReleaseTime=${sample.callbacksAfterPlannedRelease} " +
                        "maxLateNs=${sample.maxLateNs} lateOverFrame=${sample.lateOverFrame} " +
                        "plannedBacksteps=${sample.releaseBacksteps} mediaBacksteps=${sample.ptsBacksteps} " +
                        "rendererEpoch=${clock.epoch} releaseCorrectionsTotal=${clock.corrected} " +
                        "releaseDiscontinuitiesTotal=${clock.discontinuities} " +
                        "physicalPresentation=NOT_MEASURED")
                    lastCodecReleaseLogNs = now
                }
            }
        }
        registeredVideoMetadata = metadataListener
        player.setVideoFrameMetadataListener(metadataListener)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            // Only the currently audible tile needs an audio decoder. Setting volume to zero
            // still makes Media3 open an AAC decoder for every muted tile, which wastes codec
            // threads and buffers on phones and Android TV during multiview playback.
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitles)
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !startWithVideo)
            .setPreferredAudioLanguage(commentary)
            .setPreferredTextLanguage(CaptionPolicy.textLanguage(captionLanguage, commentary))
            .setSelectUndeterminedTextLanguage(subtitles)
            .setMinVideoSize(1, CameraReadPolicy.externalFloor(externalQualityFloor,selectedVideoQuality))
            .setMaxVideoSize(qualityWidth(selectedVideoQuality), qualityHeight(selectedVideoQuality))
            .setForceHighestSupportedBitrate(stableTvResolution)
            .apply { if (stableTvResolution) setPreferredVideoMimeTypes(MimeTypes.VIDEO_H264) }
            .build()
        if (stableTvResolution) Log.i("PitwallVideo",
            "TCL_STABLE_RENDITION preferred=${videoQuality.name} cap=${qualityWidth(videoQuality)}x${qualityHeight(videoQuality)}")
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                if (avcLease?.commentary != null) updateAvcTextOwner(tracks)
                archiveSelectedAudioUri?.let { applyArchiveAudioTrack(it, tracks) }
                // Never replace the original feed ladder with composed atlas dimensions,
                // or erase it just because its source player is parked.
                val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                if (archiveVodSession == null && protectedLiveDashSource == null &&
                    !parkedForArchive && videoGroups.isNotEmpty()) {
                    val sizes = videoGroups.flatMap { group ->
                    (0 until group.length).mapNotNull { index ->
                        if (!group.isTrackSupported(index)) null else {
                            val format = group.getTrackFormat(index)
                            (format.width to format.height).takeIf { it.first > 0 && it.second > 0 }
                        }
                    }
                    }.distinct()
                    if (offeredSourceVideoSizes != sizes) offeredSourceVideoSizes = sizes
                }
                refreshMissingQualityNotice()
                archiveVodSession?.let { archive ->
                    applyArchiveCaptionTrack(tracks)
                    updateArchiveBufferSelection(tracks)
                    if(DiagnosticLogs.recording && archiveStartupAtMs!=null){
                        if(videoGroups.any{ group -> (0 until group.length).any { index ->
                            group.isTrackSelected(index) && group.getTrackFormat(index).id==archive.codecFormatId
                        } }) archive.startupMediaStageOnce(HevcArchiveVodSession.StartupMediaStage.MEDIA3_VIDEO_TRACK_SELECTED)
                        if(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
                            archive.startupMediaStageOnce(HevcArchiveVodSession.StartupMediaStage.MEDIA3_AUDIO_TRACK_SELECTED)
                        if(tracks.isTypeSelected(C.TRACK_TYPE_TEXT)&&archiveCaptionSelected)
                            archive.startupMediaStageOnce(HevcArchiveVodSession.StartupMediaStage.MEDIA3_TEXT_TRACK_SELECTED)
                    }
                    return
                }
                val offered = buildList {
                    tracks.groups.forEach { group ->
                        if (group.type == C.TRACK_TYPE_TEXT) for (index in 0 until group.length) {
                            if (group.isTrackSupported(index)) {
                                val format = group.getTrackFormat(index)
                                add(format.language to format.label)
                            }
                        }
                    }
                }
                sourceCaptionTracks = CaptionPolicy.tracks(offered)
                playbackEvent("caption-tracks", "count=${availableCaptionTracks.size} languages=${availableCaptionTracks.joinToString { it.language }}")
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) wakePausedRollback()
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                rollingTimelineRevision.value++
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) pausedRollbackUid = null
                manifestObserver?.invoke(player.currentManifest)
                if (DiagnosticLogs.recording && archiveStartupAtMs != null && !timeline.isEmpty) {
                    archiveVodSession?.startupStage("MEDIA3_MERGED_TIMELINE_CALLBACK")
                    // Media3 can publish a placeholder synchronously before
                    // prepare() returns. Only the actual merged timeline can
                    // attribute child manifest admission versus decoder work.
                    if (!timeline.getWindow(0, Timeline.Window()).isPlaceholder)
                        archiveVodSession?.startupStage("MEDIA3_REAL_MERGED_TIMELINE_CALLBACK")
                    val period = player.currentPeriodIndex
                    android.util.Log.i("PitwallPlayback", "ARCHIVE_MERGED_TIMELINE atlas=${archiveVodSession?.codecFormatId} installation=$archiveStartupSequence " +
                        "windows=${timeline.windowCount} periods=${timeline.periodCount} currentPeriod=$period " +
                        "placeholder=${timeline.getWindow(0, Timeline.Window()).isPlaceholder} reason=$reason")
                }
                if (DiagnosticLogs.recording && !loggedClock) windowStartMs()?.let { start ->
                    loggedClock = true
                    playbackEvent("clock", "windowStartUtcMs=$start reason=$reason positionMs=${player.currentPosition}")
                }
                if (!startAtBeginning || timeline.isEmpty) return
                if (timeline.getWindow(player.currentMediaItemIndex, Timeline.Window()).isPlaceholder) return
                startAtBeginning = false
                player.seekTo(0L)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                rollingTimelineRevision.value++
                if (playbackState != Player.STATE_READY) steadyFreeTrim.reset()
                val now = android.os.SystemClock.elapsedRealtime()
                if (DiagnosticLogs.recording && archiveStartupAtMs != null && playbackState == Player.STATE_READY)
                    archiveVodSession?.startupStage("MEDIA3_STATE_READY_CALLBACK")
                if (playbackState == Player.STATE_READY && pendingSeekAtMs != null && pendingSeekReadyAtMs == null) {
                    pendingSeekReadyAtMs = now
                    playbackEvent("seek-ready", "seek=$seekSequence elapsedMs=${now - requireNotNull(pendingSeekAtMs)} targetMs=$pendingSeekTargetMs")
                }
                if (playbackState == Player.STATE_BUFFERING && bufferStartMs == null) {
                    bufferStartMs = now
                    if (DiagnosticLogs.recording) playbackEvent("buffer-enter",
                        "startUptimeMs=$now positionMs=${player.currentPosition} " +
                            "bufferedDurationMs=${player.totalBufferedDuration} firstVideoFrame=$firstFrameRendered " +
                            "playRequested=${player.playWhenReady} seeking=${pendingSeekAtMs != null} " +
                            "ownerAgeMs=${now-createdAt} archiveInstallation=$archiveStartupSequence " +
                            "rendererReadUs=${archiveVodSession?.rendererReadUs ?: -1L} " +
                            "programmeReadsInFlight=${MediaOriginRecovery.programmeReads.get()} " +
                            "videoDecoders=$activeVideoDecoderCount audioUnderruns=$observedAudioUnderruns")
                }
                if (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED)
                    archiveForwardBuffers.reset()
                bufferEpisodes.onState(now, playbackState == Player.STATE_BUFFERING,
                    playbackState == Player.STATE_READY, player.playWhenReady,
                    startingArchive = player.playWhenReady && archiveStartupAtMs != null && !firstFrameRendered)?.let { episode ->
                    playbackEvent("buffer-episode", "phase=${episode.phase} durationMs=${episode.durationMs} " +
                        "startUptimeMs=$bufferStartMs exitState=$playbackState " +
                        "bufferedDurationMs=${player.totalBufferedDuration} cause=UNATTRIBUTED " +
                        "qualityAssociated=${bufferEpisodes.qualityAssociated()}")
                    bufferStartMs = null
                }
                state = when (playbackState) {
                    Player.STATE_BUFFERING -> "Buffering"
                    Player.STATE_READY -> "Playing"
                    Player.STATE_ENDED -> "Ended"
                    else -> "Stopped"
                }
                buffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_IDLE && parkedForArchive) {
                    memoryLoads.clearPending()
                    Media3MemoryOwners.trimFreeBlocks(playbackAllocator, 0)
                }
                if (playbackState == Player.STATE_READY && trimAfterSeek) {
                    trimAfterSeek = false
                    Media3MemoryOwners.trimFreeBlocks(playbackAllocator)
                }
                updateMemoryOwner()
                playbackEvent("state", "state=$playbackState positionMs=${player.currentPosition} bufferedMs=${player.bufferedPosition}")
                if (playbackState == Player.STATE_READY && !started) {
                    started = true
                    // A rolling average of how long feeds take to start, for the next one.
                    val took = android.os.SystemClock.elapsedRealtime() - createdAt
                    if (took in 200..8_000) typicalStartMs = (typicalStartMs * 2 + took) / 3
                }
                refresh()
            }

            override fun onPlayerError(e: PlaybackException) {
                rollingTimelineRevision.value++
                app.grandvisor.tiled.HevcArchiveDecoderCapability.invalidateAfterRuntimeRejection()
                error = "${e.errorCodeName}: ${describe(e)}"
                playbackEvent("error", "positionMs=${player.currentPosition} $error")
                val archiveFailure = generateSequence(e as Throwable) { it.cause }
                    .filterIsInstance<app.grandvisor.tiled.ArchiveVodMediaException>().firstOrNull()
                problem = archiveFailure?.reason ?: explain(e)
                refresh()
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                rollingTimelineRevision.value++
                steadyFreeTrim.reset()
                if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                    reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                    sceneCodecCorrelation.reset()
                    codecReleaseTiming.resetEpoch()
                    directLifecycle.recovery.resetProgress()
                    lastSampleRendered=-1;lastSampleDropped=-1
                    archiveForwardBuffers.reset()
                }
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    seekSequence++
                    directSelectionReceipt = null
                    bufferEpisodes.onSeek(android.os.SystemClock.elapsedRealtime())
                    trimAfterSeek = true
                }
                if (DiagnosticLogs.recording && reason == Player.DISCONTINUITY_REASON_SEEK) {
                    pendingSeekAtMs = android.os.SystemClock.elapsedRealtime()
                    pendingSeekTargetMs = newPosition.positionMs
                    pendingSeekReadyAtMs = null
                }
                playbackEvent("discontinuity", "fromMs=${oldPosition.positionMs} toMs=${newPosition.positionMs} " +
                    "reason=$reason seek=$seekSequence")
            }

            override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
                steadyFreeTrim.reset()
                sceneCodecCorrelation.reset()
                codecReleaseTiming.resetEpoch()
                directLifecycle.recovery.resetProgress()
                playbackEvent("playback-rate", "speed=${playbackParameters.speed}")
            }

            override fun onEvents(player: Player, events: Player.Events) {
                val active = archiveSceneSession ?: return
                if (player !== playerOrNull || playerOrNull?.isReleased != false || memoryOwnerRetired || remotePlaybackSuspended ||
                    !events.containsAny(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_PLAYBACK_PARAMETERS_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) return
                val speed = player.playbackParameters.speed
                val (allocated, soft, high) = archiveOptionalDemand(speed)
                active.observePlaybackClock(player.currentPosition, player.totalBufferedDuration, speed, player.isPlaying,
                    allocated, soft, high)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) { steadyFreeTrim.reset(); directLifecycle.recovery.resetProgress() }
                if (isPlaying) problem = null
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0) size = "${videoSize.width}x${videoSize.height}"
                refresh()
            }
        })
        // Downstream and decoder input callbacks often carry the same immutable
        // format. Parse parameter sets only once per source/format on this player.
        var inspectedFormat: Format? = null
        var inspectedTrack = C.TRACK_TYPE_UNKNOWN
        var inspectedProfile: HevcFeedProfileProbe.Snapshot? = null
        fun captureVideoProfile(format: Format, trackType: Int, source: String) {
            if (!stream.allowHevcProfileProbe) return
            val label = sourceStream.profileLabel
            val group = sourceStream.profileGroup
            val parsed = inspectedProfile?.takeIf { inspectedFormat === format &&
                inspectedTrack == trackType && it.label == label && it.group == group }
                ?: HevcFeedProfileProbe.inspect(trackType, format, label, group).also {
                    inspectedFormat = format
                    inspectedTrack = trackType
                    inspectedProfile = it
                }
            val snapshot = parsed.copy(
                deliveryType = sourceStream.streamType
                    .uppercase()
                    .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
                    .take(24)
                    .ifBlank { "UNKNOWN" },
                drmSecurityLevel = drmLevel.takeIf { it.isNotBlank() },
                widevineKeysLoaded = licensed,
                videoDecoderName = decoder.takeIf { it.isNotBlank() },
                firstFrameRendered = firstFrameRendered
            )
            val diagnostic = snapshot.summary
            if (diagnostic != lastFeedProfileDiagnostic) {
                lastFeedProfileDiagnostic = diagnostic
                hevcProfileDiagnostic = diagnostic.substringBefore(" vps=")
                HevcFeedProfileCapture.record(snapshot)
                Log.i(
                    "GrandVisorF1FeedProfile",
                    "source=$source label=${sourceStream.profileLabel} mime=${format.sampleMimeType} " +
                        "csdCount=${format.initializationData.size}; $diagnostic"
                )
            }
        }
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                if (memoryOwnerRetired) return
                // Format changes can be seamless. Only a seek, rate change
                // or decoder replacement starts another scheduling clock.
                archiveReuseResult = decoderReuseEvaluation?.result
                archiveReuseFormat = format.id
                archiveVodSession?.takeIf { format.id==it.codecFormatId && eventTime.mediaPeriodId!=null &&
                    eventTime.mediaPeriodId==eventTime.currentMediaPeriodId }?.startupMediaStageOnce(
                        HevcArchiveVodSession.StartupMediaStage.MEDIA3_VIDEO_INPUT_FORMAT)
                nativeSourceRendition = if (archiveVodSession == null && protectedLiveDashSource == null &&
                    format.width > 0 && format.height > 0) format.width to format.height else null
                if (archiveVodSession == null && protectedLiveDashSource == null)
                    bufferEpisodes.onQualityInput(android.os.SystemClock.elapsedRealtime(), format.height,
                        eventTime.mediaPeriodId != null && eventTime.mediaPeriodId == eventTime.currentMediaPeriodId)
                playbackEvent("video-input-rendition", "requestedCap=${selectedVideoQuality.label} " +
                    "inputPixels=${format.width}x${format.height} composed=${archiveVodSession != null || protectedLiveDashSource != null}")
                playbackEvent("codec-owner-format", "decoder=$decoder count=$activeVideoDecoderCount " +
                    "coded=${format.width}x${format.height} fps=${format.frameRate} " +
                    "reuse=${decoderReuseEvaluation?.result} discardReasons=${decoderReuseEvaluation?.discardReasons} " +
                    "declaredMaxInputBytes=${format.maxInputSize} actualCodecBytes=NOT_MEASURED")
                captureVideoProfile(format, C.TRACK_TYPE_VIDEO, "video-input")
            }

            override fun onDownstreamFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                mediaLoadData: MediaLoadData,
            ) {
                val format = mediaLoadData.trackFormat ?: return
                val isVideo = mediaLoadData.trackType == C.TRACK_TYPE_VIDEO ||
                    format.sampleMimeType?.startsWith("video/") == true
                if (!isVideo) return
                captureVideoProfile(format, mediaLoadData.trackType, "downstream")
            }
            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime, bufferSize: Int,
                bufferSizeMs: Long, elapsedSinceLastFeedMs: Long
            ) {
                if (memoryOwnerRetired) return
                observedAudioUnderruns++
                if (PlanRProductionBenchmark.runningPickerReplay)
                    a401AudioEvents.record(observedAudioUnderruns,System.nanoTime(),elapsedSinceLastFeedMs)
                if (eventTime.mediaPeriodId != null && eventTime.currentMediaPeriodId != null &&
                    eventTime.mediaPeriodId != eventTime.currentMediaPeriodId) {
                    // Keep the diagnostic count, but a previous period's sink
                    // callback cannot put the new programme into recovery.
                    if (DiagnosticLogs.recording) Log.i("PitwallPlayback",
                        "CAMERA_AUDIO_UNDERRUN_PREVIOUS_PERIOD owner=$diagnosticId eventMs=${eventTime.realtimeMs}")
                    return
                }
                val graph = archiveVideoGraph ?: return
                val now = android.os.SystemClock.elapsedRealtime()
                // The live sink already protected the programme on the playback looper.
                // A delayed analytics event must not restart a completed recovery.
                if (programmeRecovery.active(now)) {
                    archiveForwardBuffers.endCameraEdit()
                    graph.editReadAheadUntilMs = 0L
                    graph.lateEditUntilMs = 0L
                }
                if (DiagnosticLogs.recording) Log.i("PitwallPlayback",
                    "CAMERA_AUDIO_UNDERRUN owner=$diagnosticId eventMs=${eventTime.realtimeMs} " +
                        "callbackMs=$now bufferMs=$bufferSizeMs lastFeedMs=$elapsedSinceLastFeedMs " +
                        "reserveMs=${playerOrNull?.totalBufferedDuration ?: 0L} " +
                        "pacing=${CameraPacing.enabled} pacedRenders=$cameraReadAheadDeferrals")
            }

            override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime,
                                                config: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
                advancingProgrammeAudio = false
                activeAudioTracks++
                audioTrackLifecycleEvents++
            }

            override fun onAudioTrackReleased(eventTime: AnalyticsListener.EventTime,
                                             config: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
                activeAudioTracks=(activeAudioTracks-1).coerceAtLeast(0)
                if (activeAudioTracks == 0) advancingProgrammeAudio = false
                audioTrackLifecycleEvents++
            }

            override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                if (!memoryOwnerRetired && (eventTime.mediaPeriodId == null ||
                        eventTime.currentMediaPeriodId == null || eventTime.mediaPeriodId == eventTime.currentMediaPeriodId))
                    advancingProgrammeAudio = true
                audioPositionStarts++
            }

            override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
                audioSinkErrors++
            }

            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                                   initializedTimestampMs: Long, initializationDurationMs: Long) {
                activeAudioDecoders++
                activeArchiveAudioDecoderName = decoderName
                audioDecoderLifecycleEvents++
                updateMemoryOwner()
            }
            override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                activeAudioDecoders = (activeAudioDecoders - 1).coerceAtLeast(0)
                if (activeAudioDecoders == 0) activeArchiveAudioDecoderName = null
                audioDecoderLifecycleEvents++
                trimInactivePool()
                updateMemoryOwner()
            }
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                if (!memoryOwnerRetired) {
                    sceneCodecCorrelation.reset()
                    codecReleaseTiming.resetEpoch()
                    directLifecycle.recovery.resetProgress()
                    lastSampleRendered=-1;lastSampleDropped=-1
                    decoder = decoderName
                    // A replacement must submit a picture on its own codec.
                    if (archiveVodSession != null || protectedLiveDashSource != null) {
                        firstFrameRendered = false
                        archiveVodSession?.startupStage("DECODER_INITIALIZED")
                    }
                    directSelectionReceipt = null
                }
                val owner = videoOwners.start(decoderName, initializedTimestampMs)
                activeVideoDecoderCount = videoOwners.size
                decoderReleaseRevision.value++
                playbackEvent("codec-owner-init", "decoder=$decoderName count=$activeVideoDecoderCount actualCodecBytes=NOT_MEASURED " +
                    "codecGeneration=${owner.generation} startedMs=$initializedTimestampMs terminal=$memoryOwnerRetired")
                if (memoryOwnerRetired) return
                updateMemoryOwner()
                if (stream.allowHevcProfileProbe) {
                    HevcFeedProfileCapture.updateVideoDecoder(
                        sourceStream.profileGroup, sourceStream.profileLabel, decoderName
                    )
                }
                refresh()
            }

            override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                val latest = videoOwners.latest
                val overlap = videoOwners.overlapping(decoderName)
                val retired = videoOwners.retire(decoderName, eventTime.realtimeMs)
                if (retired == null) {
                    playbackEvent("codec-owner-unmatched", "decoder=$decoderName count=$activeVideoDecoderCount " +
                        "eventMs=${eventTime.realtimeMs} newestStartedMs=${latest?.startedMs} terminal=$memoryOwnerRetired")
                    return
                }
                // A delayed release of a previous decoder must not clear the
                // current frame fence or its monotonic timestamp history.
                if (retired === latest && !memoryOwnerRetired) {
                    sceneCodecCorrelation.reset()
                    codecReleaseTiming.resetEpoch()
                    directLifecycle.recovery.resetProgress()
                    lastSampleRendered=-1;lastSampleDropped=-1
                    directSelectionReceipt = null
                    firstFrameRendered = false
                    decoder = videoOwners.latest?.name.orEmpty()
                }
                activeVideoDecoderCount = videoOwners.size
                decoderReleaseRevision.value++
                playbackEvent("codec-owner-release", "decoder=$decoderName count=$activeVideoDecoderCount actualCodecBytes=NOT_MEASURED " +
                    "codecGeneration=${retired.generation} surfaceId=${retired.surfaceId} outputRevision=${retired.outputRevision} " +
                    "sameNameOverlap=$overlap eventMs=${eventTime.realtimeMs} terminal=$memoryOwnerRetired")
                if (memoryOwnerRetired) return
                if (activeVideoDecoderCount == 0) { decoder = ""; nativeSourceRendition = null }
                trimInactivePool()
                updateMemoryOwner()
                refresh()
            }

            override fun onRenderedFirstFrame(
                eventTime: AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long,
            ) {
                if (memoryOwnerRetired || remotePlaybackSuspended) return
                // A queued event carries its own timeline snapshot. Even if
                // both period IDs in that snapshot agree, the installed item
                // may have changed before the application looper caught up.
                val period = eventTime.mediaPeriodId ?: return
                if (period != eventTime.currentMediaPeriodId ||
                    player.currentTimeline.getIndexOfPeriod(period.periodUid) == C.INDEX_UNSET) return
                val frameOwner = videoOwners.outputCandidate(renderTimeMs)
                if (frameOwner == null) {
                    val latest = videoOwners.latest
                    val reason = if (latest == null) "NO_CURRENT_DECODER" else "PREVIOUS_OUTPUT"
                    playbackEvent("codec-output-rejected", "codecGeneration=${latest?.generation} reason=$reason")
                    return
                }
                // Qualify period/representation before giving the actual
                // output surface permission to show a replacement frame.
                val installedAtlas = sceneCodecCorrelation.atlasFence.installedDescriptor()
                val archive = archiveVodSession
                // Rolling clear and Widevine MPDs both have a per-source
                // representation ID, even before Compose installs an atlas.
                val expectedFormatId = sceneCodecCorrelation.atlasFence.expectedOutputFormat(player.videoFormat?.id)
                    ?: archive?.codecFormatId ?: protectedLiveDashSource?.codecFormatId
                val qualifiedArchiveCallback = expectedFormatId == null || PlanSTransitionEvidence.archiveFrameMatches(
                    expectedFormatId, player.videoFormat?.id,
                    eventTime.mediaPeriodId != null && eventTime.mediaPeriodId == eventTime.currentMediaPeriodId)
                if (!qualifiedArchiveCallback) {
                    playbackEvent("archive-startup-render-unqualified", "generation=$archiveStartupSequence reason=FORMAT_OR_PERIOD_MISMATCH")
                    return
                }
                // Actual output ownership remains an independent requirement.
                // A wrong-period callback on the new Surface must not open
                // the fence or wake a paused renderer.
                val atlasOutput = sceneCodecCorrelation.atlasFence.acknowledgeOutput(output)
                if ((installedAtlas != null || protectedLiveDashSource != null) && outputCadence.composedSingle && !atlasOutput && !remotePlaybackSuspended) {
                    playbackEvent("atlas-output-rejected", "generation=${installedAtlas?.generation ?: 0L} reason=STALE_SURFACE")
                    return
                }
                if (!outputCadence.composedSingle && eventTime.mediaPeriodId != null &&
                    eventTime.currentMediaPeriodId != null && eventTime.mediaPeriodId != eventTime.currentMediaPeriodId) {
                    playbackEvent("direct-output-rejected", "reason=STALE_PERIOD")
                    return
                }
                if (!outputCadence.composedSingle && directLifecycle.tracksSurface &&
                    !directLifecycle.acknowledge(output, renderTimeMs)) return
                if (!remotePlaybackSuspended && activeVideoDecoderCount > 0 &&
                    (!outputCadence.composedSingle || atlasOutput)) {
                    frameOwner.rendered(System.identityHashCode(output), renderTimeMs)
                    if (DiagnosticLogs.recording) playbackEvent("codec-owner-output",
                        "codecGeneration=${frameOwner.generation} surfaceId=${frameOwner.surfaceId} " +
                            "outputRevision=${frameOwner.outputRevision} renderTimeMs=$renderTimeMs")
                    mediaTrace.mediaFrame(installedAtlas?.generation ?: if (outputCadence.composedSingle)
                        archiveStartupSequence else directLifecycle.generation, renderTimeMs, outputCadence.composedSingle)
                }
                // A codec-output witness is diagnostic only; it does not bypass
                // platform admission or assert that pixels were physically displayed.
                if (archive != null && sourceStream.licenseUrl == null && protectedLiveDashSource == null &&
                    outputCadence.composedSingle && atlasOutput && !remotePlaybackSuspended &&
                    activeVideoDecoderCount == 1 && activeVideoDecoderHardware == "hardware YES") {
                    val format = player.videoFormat
                    val name = activeVideoDecoderName
                    val route = planSOutputPath()
                    val profileLevel = format?.let {
                        runCatching { androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getCodecProfileAndLevel(it) }.getOrNull()
                    }
                    val platform = android.os.Build.FINGERPRINT.orEmpty()
                    if (format != null && name != null && !name.endsWith(".secure", ignoreCase = true) &&
                        platform.isNotBlank() && route == "COMPOSED_TEXTURE_VIEW" &&
                        format.sampleMimeType == MimeTypes.VIDEO_H265 && format.id == archive.codecFormatId &&
                        format.width == archive.codedWidth && format.height == archive.codedHeight &&
                        archive.frameRate.isFinite() && archive.frameRate > 0 &&
                        format.frameRate > 0 && archive.frameRate.toFloat() == format.frameRate && profileLevel != null) {
                        app.grandvisor.tiled.HevcArchiveDecoderCapability.recordActualOutput(
                            app.grandvisor.tiled.ObservedCodecKey(platform, name, profileLevel.first, profileLevel.second,
                                format.width, format.height, archive.frameRate.toBits(), false, route))
                    }
                }
                archive?.startOptionalProgrammeDiscovery()
                bufferEpisodes.onSeekSettled()
                if (archive == null && protectedLiveDashSource == null &&
                    eventTime.mediaPeriodId != null && eventTime.mediaPeriodId == eventTime.currentMediaPeriodId) {
                    bufferEpisodes.onQualityFrame(renderTimeMs, nativeSourceRendition?.second)?.let { frame ->
                        playbackEvent("quality-rendered", "elapsedMs=${frame.elapsedMs} actualHeight=${frame.inputHeight} physicalPresentation=NOT_MEASURED")
                    }
                }
                firstFrameRendered = true
                planRFirstFrameSerial++
                planRFirstFrameAtMs = renderTimeMs
                planRFirstFrameMediaPositionMs = eventTime.eventPlaybackPositionMs
                if (DiagnosticLogs.recording && !outputCadence.composedSingle && archive==null &&
                    protectedLiveDashSource==null && directLifecycle.tracksSurface &&
                    !remotePlaybackSuspended && eventTime.mediaPeriodId!=null &&
                    eventTime.mediaPeriodId==eventTime.currentMediaPeriodId &&
                    planSOutputPath()=="DIRECT_SURFACE_VIEW") {
                    directSelectionReceipt=DirectSelectionFrameReceipt(sourceStream.profileLabel,
                        diagnosticId.toLong() and 0xffffffffL,planRFirstFrameSerial,directLifecycle.generation,
                        seekSequence,renderTimeMs,System.nanoTime(),directPrepareDispatchNs,directPrepareReturnNs)
                }
                if (DiagnosticLogs.recording) {
                    android.os.Trace.beginSection("PitwallPlanS:CodecFirstFrame")
                    android.os.Trace.endSection()
                }
                fit.fastStart = false
                val seekAt = pendingSeekAtMs
                if (seekAt != null && renderTimeMs >= seekAt) {
                    playbackEvent("seek-rendered", "seek=$seekSequence elapsedMs=${renderTimeMs - seekAt} " +
                        "targetMs=$pendingSeekTargetMs positionMs=${eventTime.currentPlaybackPositionMs} " +
                        "eventPositionMs=${eventTime.eventPlaybackPositionMs} readyElapsedMs=${pendingSeekReadyAtMs?.minus(seekAt) ?: -1} " +
                        "decoder=$decoder physicalPresentation=NOT_MEASURED")
                    pendingSeekAtMs = null
                    pendingSeekReadyAtMs = null
                }
                archiveStartupAtMs?.let { started ->
                    if (archive != null && renderTimeMs >= started) {
                        playbackEvent("archive-startup-rendered", "generation=$archiveStartupSequence elapsedMs=${renderTimeMs - started} " +
                            "positionMs=${eventTime.currentPlaybackPositionMs} decoder=$decoder physicalPresentation=NOT_MEASURED")
                        archive.startupStage("DECODER_FIRST_FRAME")
                        archive.noteProgressiveFirstRenderedFrame(renderTimeMs, eventTime.eventPlaybackPositionMs)
                        archiveReuseCandidateRevision?.let { before ->
                            val unchanged = before == decoderReleaseRevision.value && activeVideoDecoderCount == 1
                            playbackEvent("archive-decoder-handoff", "generation=$archiveStartupSequence lifecycleUnchanged=$unchanged " +
                                "scope=MEDIA3_CALLBACKS_NOT_PHYSICAL_PRESENTATION")
                        }
                        archiveReuseCandidateRevision = null
                        archiveVodSession?.finishPreparedHandoff()
                        archiveStartupAtMs = null
                    }
                }
                if (!firstFrameLogged) {
                    playbackEvent("startup-rendered", "elapsedMs=${(renderTimeMs - createdAt).coerceAtLeast(0)} " +
                        "prepareToCodecFrameMs=${if (firstDirectPrepareMs in 0..renderTimeMs) renderTimeMs-firstDirectPrepareMs else -1L} " +
                        "positionMs=${eventTime.currentPlaybackPositionMs} decoder=$decoder")
                    firstFrameLogged = true
                }
                playbackEvent("first-frame", "renderUptimeMs=$renderTimeMs positionMs=${eventTime.currentPlaybackPositionMs} decoder=$decoder")
                if (stream.allowHevcProfileProbe) {
                    HevcFeedProfileCapture.updateFirstFrameRendered(
                        sourceStream.profileGroup, sourceStream.profileLabel
                    )
                }
                refresh()
            }

            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                playbackEvent("drops", "frames=$droppedFrames intervalMs=$elapsedMs positionMs=${eventTime.currentPlaybackPositionMs}")
            }

            override fun onVideoFrameProcessingOffset(
                eventTime: AnalyticsListener.EventTime, totalProcessingOffsetUs: Long, frameCount: Int,
            ) {
                if (frameCount > 0) playbackEvent("codec-frame-processing", "frames=$frameCount " +
                    "meanOffsetUs=${totalProcessingOffsetUs / frameCount} totalOffsetUs=$totalProcessingOffsetUs " +
                    "positionMs=${eventTime.currentPlaybackPositionMs} physicalPresentation=NOT_MEASURED")
            }

            override fun onSurfaceSizeChanged(eventTime: AnalyticsListener.EventTime, width: Int, height: Int) {
                composedSurfaceWidth = width
                composedSurfaceHeight = height
                if (archiveVodSession != null) Log.i("GrandVisorSingleDecoder", "ARCHIVE_SURFACE width=$width height=$height")
            }

            private val observedLoads = LinkedHashMap<Long, Int>()

            override fun onLoadStarted(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
            ) {
                if (memoryOwnerRetired || (parkedForArchive && player.mediaItemCount == 0)) {
                    observedLoads.clear()
                    return
                }
                if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA) {
                    memoryLoads.start(loadEventInfo.loadTaskId, mediaLoadData.trackType)
                }
                if (!DiagnosticLogs.recording) { observedLoads.clear(); return }
                // Include steady playback, but keep the diagnostic map bounded.
                if (observedLoads.size >= 128) {
                    val oldest = observedLoads.keys.first()
                    observedLoads.remove(oldest)
                    playbackEvent("load-observation-evicted", "load=$oldest reason=bounded-diagnostics")
                }
                observedLoads[loadEventInfo.loadTaskId] = seekSequence
                logLoad("load-start", loadEventInfo, mediaLoadData, seekSequence)
            }

            private fun logLoad(
                event: String,
                info: LoadEventInfo,
                media: MediaLoadData,
                seek: Int,
                detail: String = "",
            ) {
                playbackEvent(event, "load=${info.loadTaskId} seek=$seek dataType=${media.dataType} " +
                    "trackType=${media.trackType} startMs=${media.mediaStartTimeMs} endMs=${media.mediaEndTimeMs} " +
                    "loadUptimeMs=${info.elapsedRealtimeMs} durationMs=${info.loadDurationMs} bytes=${info.bytesLoaded} " +
                    "bufferedDurationMs=${player.totalBufferedDuration} playbackState=${player.playbackState}$detail")
            }

            override fun onLoadCanceled(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
            ) {
                if (memoryOwnerRetired || parkedForArchive && player.mediaItemCount == 0) return
                memoryLoads.finish(loadEventInfo.loadTaskId, loadEventInfo.bytesLoaded)
                val seek = observedLoads.remove(loadEventInfo.loadTaskId) ?: return
                logLoad("load-cancel", loadEventInfo, mediaLoadData, seek)
            }

            override fun onLoadError(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
                error: java.io.IOException,
                wasCanceled: Boolean,
            ) {
                if (memoryOwnerRetired || parkedForArchive && player.mediaItemCount == 0) return
                if (wasCanceled) memoryLoads.finish(loadEventInfo.loadTaskId, loadEventInfo.bytesLoaded)
                val seek = observedLoads[loadEventInfo.loadTaskId] ?: return
                // Media3's wrapper alone hid the distinction between a timeout and an HTTP
                // rejection in device logs. Emit only exception types / status, never URLs.
                val causes = generateSequence(error as Throwable) { it.cause }.take(8).toList()
                val root = causes.last().javaClass.simpleName
                val status = causes.filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                    .firstOrNull()?.responseCode
                logLoad("load-error", loadEventInfo, mediaLoadData, seek,
                    " error=${error.javaClass.simpleName} root=$root" +
                        (status?.let { " httpStatus=$it" } ?: "") + " canceled=$wasCanceled")
                if (wasCanceled) observedLoads.remove(loadEventInfo.loadTaskId)
            }

            override fun onLoadCompleted(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
            ) {
                if (memoryOwnerRetired || parkedForArchive && player.mediaItemCount == 0) return
                memoryLoads.finish(loadEventInfo.loadTaskId, loadEventInfo.bytesLoaded)
                observedLoads.remove(loadEventInfo.loadTaskId)?.let {
                    logLoad("load-end", loadEventInfo, mediaLoadData, it)
                }
                // The length of the stream's video chunks, for where the next feed should start.
                // (F1's HLS reports its video chunks as the default track type, not video.)
                if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA &&
                    mediaLoadData.trackType != C.TRACK_TYPE_AUDIO && mediaLoadData.trackType != C.TRACK_TYPE_TEXT) {
                    val chunk = mediaLoadData.mediaEndTimeMs - mediaLoadData.mediaStartTimeMs
                    if (chunk in 1_000..12_000) {
                        chunkMs = chunk
                        if (stream.allowHevcProfileProbe) {
                            val deliveryType = sourceStream.streamType
                                .uppercase()
                                .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
                                .take(24)
                                .ifBlank { "UNKNOWN" }
                            HevcFeedProfileCapture.updateMediaChunkDuration(
                                sourceStream.profileGroup,
                                sourceStream.profileLabel,
                                deliveryType,
                                chunk
                            )
                        }
                    }
                }
            }

            override fun onDrmKeysLoaded(eventTime: AnalyticsListener.EventTime) {
                licensed = true
                if (stream.allowHevcProfileProbe) {
                    HevcFeedProfileCapture.updateDrm(sourceStream.profileGroup, sourceStream.profileLabel, drmLevel, keysLoaded = true)
                }
                refresh()
            }
        })

        val item = ordinaryItem(stream)
        originalMediaItem = item
        if (directPreloadOnly) {
            // The Media3 player remains idle with no item: no video/audio/text
            // decoder. Only the manager prepares this exact authorized source.
            try { requireNotNull(directSourcePreload).begin(item) }
            catch(error:Exception) {
                try { release() } catch(retire:Exception) { error.addSuppressed(retire) }
                throw error
            }
        } else if (deferredProtectedVideoHost) {
            require(!offlineHudProof && !startWithVideo && stream.licenseUrl != null && !deferClearOrdinaryPrepare)
            // This owner will only receive a validated composed DASH source.
            // The original programme player keeps the authorized audio.
            parkedForArchive = true
            player.playWhenReady = false
            buffering = false
            updateMemoryOwner()
        } else if (deferClearOrdinaryPrepare) {
            // Existing validated clear atlas remains the incumbent. Keep
            // only the source descriptor and idle player shell; opening a
            // duplicate Media3 manifest would compete with the new archive
            // capture. Restore the exact original source on fallback.
            check(!offlineHudProof && !startWithVideo && stream.licenseUrl == null)
            deferredClearOrdinarySource = true
            parkedForArchive = true
            player.playWhenReady = false
            buffering = false
            playbackEvent("ordinary-source-deferred", "items=0 videoDecoders=0")
            updateMemoryOwner()
        } else if (!offlineHudProof) {
            firstDirectPrepareMs = android.os.SystemClock.elapsedRealtime()
            playbackEvent("startup-created","createdMs=$createdAt prepareAtMs=$firstDirectPrepareMs")
            if (startMs == C.TIME_UNSET) player.setMediaItem(item) else player.setMediaItem(item, startMs)
            avcLoadPending = deferAvcLoad && !startWithVideo && stream.licenseUrl == null
            player.playWhenReady = !avcLoadPending
            if (avcLoadPending) buffering = false else prepareOrdinarySource()
        } else {
            // Clear UI fixture only: no item, decoder, license or network request.
            buffering = false
            status = "Offline HUD proof"
        }
    }

    internal fun materializeDeferredSource(positionMs: Long?, playWhenReady: Boolean, enableVideo: Boolean,
        programmeTimelineOnly: Boolean = false) {
        check(isDescriptorOnly) { "Source is not descriptor-only" }
        check(!programmeTimelineOnly || (!playWhenReady && !enableVideo))
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        try {
            checkNotNull(initializePlayer).invoke()
            if (programmeTimelineOnly) {
                // The incumbent atlas owns every selected track during warming.
                // Disable tracks before stopProtectedComposedPlayback calls prepare(),
                // since a paused player can still allocate audio/text resources.
                // Leave saved caption/audibility preferences intact; the validated
                // handoff applies the actual new programme owner's preferences.
                setAudible(false)
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT,true).build()
            }
            stopProtectedComposedPlayback(positionMs, playWhenReady, enableVideo)
            applySourceQuality(selectedVideoQuality)
            player.setPlaybackSpeed(baseSpeed * speed)
            if (!programmeTimelineOnly) {
                setCaptions(captionsSelected, selectedCaptionLanguage)
                setAudible(descriptorDesiredAudible)
            }
        } catch (failure: Exception) {
            try { release() } catch (retire: Exception) { failure.addSuppressed(retire) }
            throw failure
        }
    }

    // Track callbacks can briefly report no selected group during a format
    // switch. The installed programme intent remains the owner of the audio.
    internal fun ownsArchiveSeekProgramme(label: String): Boolean =
        archiveProgrammeLabel == label && archiveSelectedAudioUri != null

    internal fun seekArchiveSplice(session: HevcArchiveVodSession, positionMs: Long, programme: String) {
        check(ownsArchiveSeekProgramme(programme))
        val root = archiveVodSession
        if (root != null && root !== session && archiveSceneSession === session &&
            session.adaptiveVideoEligible && player.playbackState == Player.STATE_READY &&
            player.playerError == null && positionMs in 0L..(Long.MAX_VALUE / 1000L) &&
            sceneCodecCorrelation.atlasFence.rebasePublished(session.codecFormatId) {
                root.localVideoSplice.rebaseForSeek(session, positionMs * 1000L)
            }) {
            root.invalidateCameraQueue()
            session.prioritizeSeek(positionMs)
            seekFromControls(positionMs)
            android.util.Log.i("PitwallPlayback", "CAMERA_SEEK_REUSE targetMs=$positionMs")
            return
        }
        if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
            "CAMERA_SEEK_REBUILD targetMs=$positionMs ready=${player.playbackState == Player.STATE_READY} " +
                "sameReader=${archiveSceneSession === session} adaptive=${session.adaptiveVideoEligible}")
        // A backwards splice rebuild bypasses the ordinary seek dispatch.
        // Start the exact video group while Media3 rebuilds the timeline.
        if (archiveSceneSession === session) session.primeCommittedSeek(positionMs)
        startArchiveVodPlayback(session, positionMs, player.playWhenReady, programme,
            compatibleDecoderCandidate = canRetainArchiveDecoder(session, programme, adaptiveSplice = true))
    }

    internal fun seekFromControls(positionMs: Long) {
        if (isDescriptorOnly) return
        val splice = archiveSpliceSeekSource(positionMs)
        if (splice != null) {
            val programme = archiveProgrammeLabel ?: return
            startArchiveVodPlayback(splice,positionMs,player.playWhenReady,programme)
            return
        }
        if (!player.isCurrentMediaItemLive && archiveVodSession == null) fit.fastStart = true
        player.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT)
        player.seekTo(positionMs)
    }

    /**
     * Go to the earliest moment the stream keeps as soon as it's known. A start position given
     * with a live stream is dropped once the player learns it's live, and it opens at the live
     * edge instead; this seeks once the real timeline is in.
     */
    fun startFromBeginning() {
        startAtBeginning = true
    }

    private var startAtBeginning = false
    private var videoOn = startWithVideo
    private var started = false
    private var viewW = 0
    private var viewH = 0

    /**
     * Whether this feed's picture is wanted, and how big it's shown (px). A feed nobody can see
     * keeps only its sound and its place in the stream: no video downloaded or decoded. One that
     * shows gets the smallest rendition that fills its tile, rather than the screen's, which on
     * a big screen of small tiles saves most of the bandwidth.
     */
    fun setVideo(on: Boolean, width: Int, height: Int) {
        if (isDescriptorOnly) return
        // In steps, so a tile being dragged bigger doesn't re-ask for tracks every frame.
        val w = (width.coerceAtLeast(1) + 63) / 64 * 64
        val h = (height.coerceAtLeast(1) + 35) / 36 * 36
        viewW = w
        viewH = h
        fit.setSize(w, h)
        // A layout refresh may clear the ordinary composition suppression.
        // Only the exact AVC handoff owner may give this track back.
        val enabled = on && avcLease == null && !videoSuppressedByProtectedComposition && !remotePlaybackSuspended
        if (enabled) wakeAvcStandby()
        if (enabled == videoOn) return
        videoOn = enabled
        if (enabled) wakePausedRollback()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled)
            .build()
    }

    /** Whether this feed is downloading a picture at all. */
    val showingVideo get() = videoOn
    // READY alone is not proof of an active media clock. A source with no
    // selected output can repeatedly seek an empty sample queue.
    internal val participatesInClockSync: Boolean get() =
        !memoryOwnerRetired && !parkedForArchive && !remotePlaybackSuspended &&
            (playerOrNull?.mediaItemCount ?: 0) > 0 &&
            (videoOn || audioTrackEnabled || player.currentTracks.groups.any { group ->
                group.type == C.TRACK_TYPE_TEXT &&
                    (0 until group.mediaTrackGroup.length).any { group.isTrackSelected(it) }
            })

    /** This feed's part of the connection among those showing a picture. */
    fun setBandwidthShare(share: Float) {
        fit.share = share
    }

    /**
     * Replaces this tile's existing media source with the composed CBCS HEVC grid.
     *
     * Reuses this FeedPlayer's ExoPlayer, renderer, output Surface, DRM manager and F1-token-bearing
     * license callback. Other selected FeedPlayers remain audio-only.
     */
    /**
     * A fully validated, decoder-free DASH source. The only transfer of this
     * owner occurs on the main looper at the decoder ownership boundary.
     * Preparing it while the old picture is visible removes package building
     * and native resource publication from the frozen handoff interval.
     */
    internal class PreparedProtectedPlayback(
        private var source: ProtectedHevcLiveDashSource?,
        val mediaSource: MediaSource,
        private val preflight: Media3TimelinePreflight?,
    ) {
        private var installed = false
        val timeline get() = preflight?.preparedTimeline
        fun take():ProtectedHevcLiveDashSource=checkNotNull(source).also{source=null}
        fun markInstalled() { installed = true }

        suspend fun close(): Unit = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            try {
                if (preflight != null) {
                    val attached = installed && kotlinx.coroutines.withTimeoutOrNull(1_500L) {
                        preflight.playerAttached.await()
                    } == true
                    val retired = kotlinx.coroutines.withTimeoutOrNull(1_500L) { preflight.retire().await() } == true
                    Log.i("PitwallPlayback", "PROTECTED_TIMELINE_PREFLIGHT_RETIRED attached=$attached retired=$retired")
                }
            } finally {
                val owned = source
                source = null
                owned?.release()
            }
            Unit
        }
    }

    internal suspend fun prepareProtectedComposedPlayback(
        window:ProtectedHevcLiveComposition.OutputWindow,widevinePssh:ByteArray?,
        clearOutput:Boolean=false,
        clock:app.grandvisor.tiled.RollingAtlasClock?=null,
    ):PreparedProtectedPlayback{
        val source=ProtectedHevcLiveDashSource(clearOutput,clock)
        var publisherStarted=false
        var lease: Media3TimelinePreflight? = null
        try{
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){
                publisherStarted=true
                source.publish(window,widevinePssh)
            }
            val mediaItem = MediaItem.Builder()
                .setUri(Uri.parse(PROTECTED_COMPOSED_MANIFEST_URI))
                .setMediaId(source.codecFormatId)
                .setMimeType(MimeTypes.APPLICATION_MPD).build()
            val mediaSource = sourceAllocations.source(DashMediaSource.Factory(source.dataSourceFactory())
                .setDrmSessionManagerProvider { drmManager }.createMediaSource(mediaItem),
                Media3SourceAllocationLedger.Kind.PROTECTED_COMPOSED)
            if (protectedLiveDashSource != null && !remotePlaybackSuspended && hasRenderedFirstFrame &&
                activeVideoDecoderCount == 1 && player.playerError == null) {
                val candidate = Media3TimelinePreflight(mediaSource, player.playbackLooper,
                    androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(playbackContext))
                lease = candidate
                val ready = kotlinx.coroutines.withTimeoutOrNull(1_500L) { candidate.begin().await() } == true
                if (!ready) {
                    check(kotlinx.coroutines.withTimeoutOrNull(1_500L) { candidate.retire().await() } == true) {
                        "Protected timeline preparation could not retire safely"
                    }
                    lease = null
                }
                Log.i("PitwallPlayback", "PROTECTED_TIMELINE_PREFLIGHT ready=$ready")
            }
            return PreparedProtectedPlayback(source, lease?.source ?: mediaSource, lease)
        }catch(error:Throwable){
            if(!publisherStarted)window.zero()
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                try {
                    lease?.let { candidate ->
                        check(kotlinx.coroutines.withTimeoutOrNull(1_500L) { candidate.retire().await() } == true) {
                            "Protected timeline preparation could not retire safely"
                        }
                    }
                } catch (retirement: Throwable) {
                    if (retirement !== error) error.addSuppressed(retirement)
                } finally {
                    try { source.release() }
                    catch (retirement: Throwable) { if (retirement !== error) error.addSuppressed(retirement) }
                }
            }
            throw error
        }finally{widevinePssh?.fill(0)}
    }

    internal fun installPreparedProtectedPlayback(
        prepared:PreparedProtectedPlayback,startPositionMs:Long?=null,
        playWhenReady:Boolean=true,validatePrepared:()->Unit={},
        retainPreviousSource: Boolean = false,
    ): MediaSourceInstallBoundary {
        validatePrepared()
        val previous = protectedLiveDashSource
        val previousAtlasFence = sceneCodecCorrelation.atlasFence.installedDescriptor()
        val priorMedia=priorMediaSource()
        val previousSelection=player.trackSelectionParameters
        val previousParked=parkedForArchive
        val previousVideoSuppressed=videoSuppressedByProtectedComposition
        val previousVideoOn=videoOn
        val previousSpeed=speed
        val nextSource=prepared.take()
        val sourceBoundary=MediaSourceInstallBoundary()
        var handoffInstalled=false
        try{
            val mediaSource = prepared.mediaSource
            protectedLiveDashSource=nextSource
            outputCadence.composedSingle=true
            videoSuppressedByProtectedComposition=false
            videoOn=!remotePlaybackSuspended
            player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
                .setMinVideoSize(0,0).setMaxVideoSize(Int.MAX_VALUE,Int.MAX_VALUE)
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,remotePlaybackSuspended).build()
            // The prior rolling window may have been catching up to its clock.
            setSpeed(1f)
            sourceBoundary.install {
                firstFrameRendered=false;error=null;problem=null
                sceneCodecCorrelation.atlasFence.install(null)
                if(startPositionMs==null)player.setMediaSource(mediaSource)
                else player.setMediaSource(mediaSource,startPositionMs)
            }
            player.playWhenReady=playWhenReady&&!remotePlaybackSuspended
            player.prepare()
            installedComposedSource=mediaSource
            handoffInstalled=true
            prepared.markInstalled()
            parkedForArchive=false
            updateMemoryOwner()
            if (!retainPreviousSource) previous?.release()
        }catch(error:Throwable){
            if (!handoffInstalled){
                if (protectedLiveDashSource === nextSource) protectedLiveDashSource = previous
                sceneCodecCorrelation.atlasFence.install(previousAtlasFence)
                try{player.trackSelectionParameters=previousSelection}catch(restore:Throwable){if(restore!==error)error.addSuppressed(restore)}
                val restored=rollbackMediaSource(sourceBoundary,priorMedia,error)
                parkedForArchive=previousParked
                videoSuppressedByProtectedComposition=previousVideoSuppressed
                videoOn=restored&&previousVideoOn
                if (restored) {
                    try { setSpeed(previousSpeed) }
                    catch (restore: Throwable) { if (restore !== error) error.addSuppressed(restore) }
                }
                try{nextSource.release()}catch(retirement:Throwable){if(retirement!==error)error.addSuppressed(retirement)}
                outputCadence.composedSingle=restored&&(protectedLiveDashSource!=null||archiveVodSession!=null)
            }
            throw error
        }
        return sourceBoundary
    }

    internal suspend fun startProtectedComposedPlayback(
        window:ProtectedHevcLiveComposition.OutputWindow,widevinePssh:ByteArray?,
        clearOutput:Boolean=false,startPositionMs:Long?=null,playWhenReady:Boolean=true,
        validatePrepared:()->Unit={},
    ){
        val prepared=prepareProtectedComposedPlayback(window,widevinePssh,clearOutput)
        try{installPreparedProtectedPlayback(prepared,startPositionMs,playWhenReady,validatePrepared)}
        finally{prepared.close()}
    }

    /** Actual child identity survives HLS default track types and merged analytics.
     * Listeners live with their source; the token rejects late callbacks from
     * an old source installation, even when the same session is reused. */
    private fun logArchiveChildLoad(child: Int, event: String, info: LoadEventInfo,
                                    data: MediaLoadData, retryCount: Int = -1) {
        if (!DiagnosticLogs.recording || data.dataType != C.DATA_TYPE_MEDIA) return
        android.util.Log.i("PitwallPlayback", "ARCHIVE_LOAD_LANE event=$event " +
            archiveForwardBuffers.diagnosticFields() +
            " observedElapsedMs=${android.os.SystemClock.elapsedRealtime()} eventElapsedMs=${info.elapsedRealtimeMs}" +
            " task=${info.loadTaskId} child=$child retry=$retryCount" +
            " mediaStartMs=${data.mediaStartTimeMs} mediaEndMs=${data.mediaEndTimeMs}" +
            " durationMs=${info.loadDurationMs} bytesLoaded=${info.bytesLoaded} requestedBytes=${info.dataSpec.length}")
    }

    private fun observeArchiveChild(source: androidx.media3.exoplayer.source.MediaSource,
                                    token: Any, child: Int, role: String, installation: Long) {
        source.addEventListener(android.os.Handler(player.applicationLooper),
            object : androidx.media3.exoplayer.source.MediaSourceEventListener {
                private fun current() = archiveBufferSourceToken === token && archiveVodSession != null
                private fun manifest(event: String, window: Int, period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId?,
                                     info: LoadEventInfo, data: MediaLoadData, retry: Int = -1) {
                    if (!DiagnosticLogs.recording || data.dataType != C.DATA_TYPE_MANIFEST) return
                    // HLS master/media playlist loads may precede period creation. Keep null explicit.
                    android.util.Log.i("PitwallPlayback", "ARCHIVE_CHILD_MANIFEST event=$event atlas=${archiveVodSession?.codecFormatId} installation=$installation " +
                        "child=$child role=$role window=$window sequence=${period?.windowSequenceNumber} " +
                        "period=${period?.let { System.identityHashCode(it.periodUid) }} task=${info.loadTaskId} retry=$retry " +
                        "eventElapsedMs=${info.elapsedRealtimeMs} durationMs=${info.loadDurationMs} bytes=${info.bytesLoaded}")
                }

                override fun onDownstreamFormatChanged(windowIndex: Int,
                    mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId?,
                    mediaLoadData: MediaLoadData) {
                    if (!current() || !DiagnosticLogs.recording || archiveStartupAtMs == null) return
                    android.util.Log.i("PitwallPlayback", "ARCHIVE_CHILD_FORMAT atlas=${archiveVodSession?.codecFormatId} installation=$installation child=$child " +
                        "role=$role window=$windowIndex sequence=${mediaPeriodId?.windowSequenceNumber} " +
                        "period=${mediaPeriodId?.let { System.identityHashCode(it.periodUid) }} " +
                        "trackType=${mediaLoadData.trackType} mime=${mediaLoadData.trackFormat?.sampleMimeType}")
                }
                override fun onLoadStarted(windowIndex: Int,
                    mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId?,
                    loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, retryCount: Int) {
                    if (!current()) return
                    manifest("START", windowIndex, mediaPeriodId, loadEventInfo, mediaLoadData, retryCount)
                    if (DiagnosticLogs.recording && archiveStartupAtMs != null)
                        archiveVodSession?.startupStage("MEDIA3_CHILD_${child}_LOAD_TYPE_${mediaLoadData.dataType}_START_CALLBACK")
                    if (current() && mediaLoadData.dataType == C.DATA_TYPE_MEDIA) {
                        archiveForwardBuffers.startChild(loadEventInfo.loadTaskId, child, retryCount,
                            loadEventInfo.elapsedRealtimeMs, loadEventInfo.dataSpec.length)
                        logArchiveChildLoad(child, "START", loadEventInfo, mediaLoadData, retryCount)
                    }
                }
                override fun onLoadCompleted(windowIndex: Int,
                    mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId?,
                    loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
                    if (!current()) return
                    manifest("COMPLETE", windowIndex, mediaPeriodId, loadEventInfo, mediaLoadData)
                    if (DiagnosticLogs.recording && archiveStartupAtMs != null)
                        archiveVodSession?.startupStage("MEDIA3_CHILD_${child}_LOAD_TYPE_${mediaLoadData.dataType}_COMPLETE_CALLBACK")
                    if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA &&
                        mediaLoadData.mediaStartTimeMs != C.TIME_UNSET &&
                        mediaLoadData.mediaEndTimeMs != C.TIME_UNSET && loadEventInfo.bytesLoaded > 0)
                        archiveForwardBuffers.complete(loadEventInfo.loadTaskId, loadEventInfo.loadDurationMs,
                            mediaLoadData.mediaEndTimeMs - mediaLoadData.mediaStartTimeMs,
                            android.os.SystemClock.elapsedRealtime(), loadEventInfo.bytesLoaded)
                    else archiveForwardBuffers.cancel(loadEventInfo.loadTaskId)
                    logArchiveChildLoad(child, "COMPLETE", loadEventInfo, mediaLoadData)
                }
                override fun onLoadCanceled(windowIndex: Int,
                    mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId?,
                    loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
                    if (current()) {
                        manifest("CANCEL", windowIndex, mediaPeriodId, loadEventInfo, mediaLoadData)
                        archiveForwardBuffers.cancel(loadEventInfo.loadTaskId)
                        logArchiveChildLoad(child, "CANCEL", loadEventInfo, mediaLoadData)
                    }
                }
                override fun onLoadError(windowIndex: Int,
                    mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId?,
                    loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData,
                    error: java.io.IOException, wasCanceled: Boolean) {
                    if (current()) {
                        manifest(if (wasCanceled) "ERROR_CANCELED" else "ERROR", windowIndex, mediaPeriodId, loadEventInfo, mediaLoadData)
                        archiveForwardBuffers.failure(loadEventInfo.loadTaskId)
                        logArchiveChildLoad(child, if (wasCanceled) "ERROR_CANCELED" else "ERROR",
                            loadEventInfo, mediaLoadData)
                    }
                }
            })
    }

    private fun updateArchiveBufferSelection(tracks: androidx.media3.common.Tracks) {
        val selectedAudio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
        val selectedText = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSelected }
        val audio = selectedAudio.singleOrNull()?.let { ArchiveAudioSelectionPlan.childIndex(it.mediaTrackGroup.id) }
        val text = selectedText.singleOrNull()?.let { ArchiveAudioSelectionPlan.childIndex(it.mediaTrackGroup.id) }
        val expectedAudio = archiveSelectedAudioUri?.let { archiveAudioChildren.indexOf(it) + 1 } ?: 0
        val expectedText = archiveCaptionChildren[archiveProgrammeLabel]
        val enabled = archiveVodSession != null && !remotePlaybackSuspended &&
            tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.isSelected } &&
            audio != null && audio == expectedAudio &&
            (if (captionsSelected) text != null && text == expectedText else selectedText.isEmpty())
        archiveForwardBuffers.select(enabled, audio ?: -1, text ?: -1)
        if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
            "ARCHIVE_LOAD_SELECTION atlas=${archiveVodSession?.codecFormatId} installation=$archiveStartupSequence elapsedMs=${android.os.SystemClock.elapsedRealtime()} " +
                "expectedAudio=$expectedAudio selectedAudio=$audio expectedText=$expectedText selectedText=$text " +
                archiveForwardBuffers.diagnosticFields())
    }

    /** Exact clear initialization compatibility is necessary but not proof
     * that Media3 will actually reuse its codec. Let its single renderer
     * make that decision instead of forcing stop/clearMediaItems up front.
     * No protected session, external route or second player is admitted. */
    internal fun adaptiveDecoderFits(next: HevcArchiveVodSession): Boolean {
        val limits = outputCadence.archiveLimits ?: return false
        val active = archiveSceneSession ?: return false
        return archiveVideoGraph?.adaptiveVideoEligible == true && next.adaptiveVideoEligible &&
            limits.codec == activeVideoDecoderName && next.codedWidth in 1..limits.width &&
            next.codedHeight in 1..limits.height &&
            AdaptiveCodecEnvelope.permitsHevcCropTransition(active.width to active.height,
                active.codedWidth to active.codedHeight, next.width to next.height, next.codedWidth to next.codedHeight) &&
            next.supportsAdaptiveOutput(limits.codec, player.playbackParameters.speed)
    }

    internal fun canRetainArchiveDecoder(next: HevcArchiveVodSession, programme: String, adaptiveSplice: Boolean = false): Boolean {
        val current = archiveVodSession ?: return false
        if (current === next || archiveProgrammeLabel != programme || parkedForArchive ||
            remotePlaybackSuspended || videoSuppressedByProtectedComposition ||
            protectedLiveDashSource != null || player.playerError != null ||
            player.playbackState != Player.STATE_READY || !hasRenderedFirstFrame ||
            activeVideoDecoderCount != 1 || activeVideoDecoderHardware != "hardware YES" ||
            current.frameRate != next.frameRate) return false
        if (adaptiveSplice && current.adaptiveVideoEligible) {
            if (adaptiveDecoderFits(next)) return true
            // Fixed Amlogic outputs have no adaptive envelope. Compare the actual
            // installed generation, never an obsolete root after a previous cut.
            val active = archiveSceneSession ?: return false
            val codec = activeVideoDecoderName ?: return false
            if (!isTclG09() || outputCadence.archiveLimits != null ||
                !codec.startsWith("OMX.amlogic.hevc.", ignoreCase = true) ||
                !active.adaptiveVideoEligible || !next.adaptiveVideoEligible ||
                active.frameRate != next.frameRate || active.width != next.width || active.height != next.height ||
                active.codedWidth != next.codedWidth || active.codedHeight != next.codedHeight ||
                installedArchiveAtlas?.codecFormatId != active.codecFormatId) return false
            return try {
                active.matchesInitialization(next) && next.supportsAdaptiveOutput(codec, player.playbackParameters.speed)
            } catch (_: RuntimeException) { false }
        }
        if (current.codedWidth != next.codedWidth || current.codedHeight != next.codedHeight) return false
        return try { current.matchesInitialization(next) }
        catch (_: RuntimeException) { false }
    }

    internal class ArchiveVodSourceCandidate internal constructor(
        val session: HevcArchiveVodSession, val programme: String, val installation: Long,
        val atlas: app.grandvisor.scene.InstalledAtlasDescriptor, val audioUri: Uri,
        val video: androidx.media3.exoplayer.source.MediaSource,
        val audioChildren: List<Uri>, val audioSources: List<androidx.media3.exoplayer.source.MediaSource>,
        val captionIndexes: Map<String,Int>, val captionChildren: List<androidx.media3.exoplayer.source.MediaSource>,
        val scheduler: ArchiveForwardBufferPolicy.SchedulerWindow,
        val mediaSource: androidx.media3.exoplayer.source.MediaSource,
    ) {
        var preflight: Media3TimelinePreflight? = null
    }

    private fun buildArchiveVodSourceCandidate(session:HevcArchiveVodSession, programme:String):ArchiveVodSourceCandidate {
        val installed = installedArchiveAtlas
        val candidateAtlas = when {
            installed==null || installed.codecFormatId!=session.codecFormatId -> archiveAtlasDescriptor(session)
            archiveVodSession === session -> installed
            // A backward seek across a published cut still needs a new
            // timeline, but the active camera graph already owns this input.
            // A fresh descriptor resets old frame receipts on installation.
            session.adaptiveVideoEligible && archiveSceneSession===session &&
                archiveProgrammeLabel==programme && installed.ownsReplay(this,session.sourceLabels) &&
                sceneCodecCorrelation.atlasFence.canReinstallInput(installed) ->
                    archiveAtlasDescriptor(session,installed)
            else -> archiveAtlasDescriptor(session)
        }
        val audioUri = requireNotNull(session.audioUris[programme] ?: session.audioUri.takeIf { programme == session.clockLabel }) {
            "Archive native audio was not validated"
        }
        val videoFactory = (if (session.adaptiveVideoEligible)
            DashMediaSource.Factory(app.grandvisor.tiled.AdaptiveArchiveChunks(session), session.dataSourceFactory())
        else DashMediaSource.Factory(session.dataSourceFactory())).setDrmSessionManagerProvider { drmManager }
            .setLoadErrorHandlingPolicy(app.grandvisor.tiled.ArchiveVodLoadErrorPolicy())
        val videoItem = MediaItem.Builder().setUri(HevcArchiveVodSession.MANIFEST_URI)
            .setMediaId(session.codecFormatId).setMimeType(MimeTypes.APPLICATION_MPD).build()
        val validatedManifest = session.preparedStaticManifest()
        val video = sourceAllocations.source(
            if (validatedManifest != null) videoFactory.createMediaSource(validatedManifest, videoItem)
            else videoFactory.createMediaSource(videoItem),
            Media3SourceAllocationLedger.Kind.ARCHIVE_VIDEO)
        session.startupStage(if (validatedManifest != null) "MEDIA3_STATIC_MPD_SIDELOADED" else "MEDIA3_MPD_RELOAD_REQUIRED")
        // Keep native audio AND F1-provided text renditions while replacing only video
        // with the composed HEVC atlas. This does not add any video decoder.
        val offers = session.trackOffersSnapshot()
        val installation = archiveStartupSequence + 1L
        val programmeSources = archiveAudioSources(session, installation)
        val audioChildren = ArchiveAudioSelectionPlan.children(audioUri, offers.stableAudioUris)
        fun audioRole(uri: Uri) = if (uri == audioUri) "PRIMARY_AUDIO_AT_INSTALL" else "ALTERNATE_AUDIO_AT_INSTALL"
        fun textRole(label: String) = if (label == programme) "PRIMARY_TEXT_AT_INSTALL" else "ALTERNATE_TEXT_AT_INSTALL"
        val audioSources = audioChildren.mapIndexed { index, uri ->
            sourceAllocations.source(FilteringMediaSource(programmeSources(index + 1, audioRole(uri)).createMediaSource(MediaItem.Builder().setUri(uri)
                .setMimeType(MimeTypes.APPLICATION_M3U8).build()), setOf(C.TRACK_TYPE_AUDIO)),
                Media3SourceAllocationLedger.Kind.PROGRAMME_AUDIO_SOURCE)
        }
        val captionSources = offers.captions.filterKeys { label ->
            label == programme || session.audioUris[label] in audioChildren
        }
        val captionIndexes = captionSources.keys.withIndex().associate { (index, label) ->
            label to (audioSources.size + index + 1)
        }
        val captionChildren = captionSources.map { (label, caption) ->
            // Every text child belongs to its own verified programme. None exposes video or audio.
            sourceAllocations.source(FilteringMediaSource(programmeSources(captionIndexes.getValue(label), textRole(label)).createMediaSource(MediaItem.Builder()
                .setUri(caption.masterUri).setMimeType(MimeTypes.APPLICATION_M3U8)
                .setStreamKeys(caption.streamKeys).build()), setOf(C.TRACK_TYPE_TEXT)),
                Media3SourceAllocationLedger.Kind.CAPTION_SOURCE)
        }
        val scheduler = ArchiveForwardBufferPolicy.SchedulerWindow()
        val mediaSource = MergingMediaSource(true, false, ArchiveSchedulerFactory(scheduler),
            video, *(audioSources + captionChildren).toTypedArray())
        return ArchiveVodSourceCandidate(session,programme,installation,candidateAtlas,audioUri,video,
            audioChildren,audioSources,captionIndexes,captionChildren,scheduler,mediaSource)
    }

    /** Experimental source-only prepare on the exact incumbent playback looper.
     * No source period/decoder is created by the candidate. On timeout,
     * retirement is acknowledged before reverting to the ordinary path. */
    internal suspend fun prepareArchiveVodSourceCandidate(
        context:Context, session:HevcArchiveVodSession, programme:String,
        waitMs:Long = 1_500L,
    ):ArchiveVodSourceCandidate? {
        if (sourceStream.licenseUrl != null || protectedLiveDashSource != null ||
            remotePlaybackSuspended || !hasRenderedFirstFrame || activeVideoDecoderCount != 1) {
            session.startupStage("MEDIA3_SOURCE_ONLY_NOT_ELIGIBLE")
            return null
        }
        val candidate = buildArchiveVodSourceCandidate(session,programme)
        val lease = Media3TimelinePreflight(candidate.mediaSource,player.playbackLooper,
            androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(context),
            session::startupStage)
        candidate.preflight = lease
        var retained = false
        var primary: Throwable? = null
        try {
            session.startupStage("MEDIA3_SOURCE_ONLY_PREPARE_START")
            val ready = kotlinx.coroutines.withTimeoutOrNull(waitMs) { lease.begin().await() }
            if (ready != true) {
                session.startupStage(if (ready == null) "MEDIA3_SOURCE_ONLY_TIMEOUT" else "MEDIA3_SOURCE_ONLY_REJECTED")
                // Retire the speculative caller but keep this exact constructed
                // (unprepared) source for the ordinary install; don't build a second
                // set of Media3 children after a bounded unsuccessful preflight.
                return candidate.takeIf{it.installation==archiveStartupSequence+1L}
            }
            if (candidate.installation != archiveStartupSequence+1L) return null
            session.startupStage("MEDIA3_SOURCE_ONLY_TIMELINE_READY")
            retained = true
            return candidate
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if(!retained) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if(kotlinx.coroutines.withTimeoutOrNull(1500L) { lease.retire().await() } != true) {
                    val failure=java.io.IOException("Media3 source-only candidate retirement unconfirmed")
                    val original=primary
                    if(original!=null) original.addSuppressed(failure) else throw failure
                }else{
                    candidate.preflight=null
                    session.startupStage("MEDIA3_SOURCE_ONLY_CALLER_RETIRED")
                }
            }
        }
    }

    /** One static composed video track plus native audio, on this same ExoPlayer and surface. */
    internal fun startArchiveVodPlayback(
        session: HevcArchiveVodSession, positionMs: Long, playWhenReady: Boolean,
        programme: String = session.clockLabel,
        compatibleDecoderCandidate: Boolean = false,
        preparedCandidate: ArchiveVodSourceCandidate? = null,
    ) {
        // Identical installed source only. Different atlas/DRM/track owners
        // still use the existing validated release/handoff.
        if (archiveVodSession === session && archiveProgrammeLabel == programme &&
            !parkedForArchive && !remotePlaybackSuspended && !videoSuppressedByProtectedComposition &&
            player.playerError == null && player.playbackState == Player.STATE_READY &&
            activeVideoDecoderCount == 1 && hasRenderedFirstFrame &&
            (programme !in session.trackOffersSnapshot().captions || programme in archiveCaptionChildren)) {
            if (kotlin.math.abs(player.currentPosition - positionMs) > 100L)
                player.seekTo(positionMs.coerceAtLeast(0L))
            player.playWhenReady = playWhenReady
            session.finishPreparedHandoff()
            session.startupStage("HOST_EXACT_INSTALLED_SOURCE_REUSED")
            return
        }
        restoredArchiveOwner=null
        if (preparedCandidate != null) check(preparedCandidate.session === session &&
            preparedCandidate.programme == programme && preparedCandidate.installation == archiveStartupSequence+1L) {
            "Prepared source owner changed before installation"
        }
        val built = preparedCandidate ?: buildArchiveVodSourceCandidate(session,programme)
        val candidateAtlas=built.atlas
        val audioUri=built.audioUri
        val video=built.video
        val audioChildren=built.audioChildren
        val audioSources=built.audioSources
        val captionIndexes=built.captionIndexes
        val captionChildren=built.captionChildren
        val installation=built.installation
        fun audioRole(uri: Uri) = if (uri == audioUri) "PRIMARY_AUDIO_AT_INSTALL" else "ALTERNATE_AUDIO_AT_INSTALL"
        fun textRole(label: String) = if (label == programme) "PRIMARY_TEXT_AT_INSTALL" else "ALTERNATE_TEXT_AT_INSTALL"
        val priorMedia=priorMediaSource()
        val sourceBoundary=MediaSourceInstallBoundary()
        val previousArchive = archiveVodSession
        val previousAtlasFence = sceneCodecCorrelation.atlasFence.installedDescriptor()
        val previousProtected = protectedLiveDashSource
        val previousBufferSourceToken = archiveBufferSourceToken
        val previousBufferScheduler = archiveBufferScheduler
        val previousAudio = archiveSelectedAudioUri
        val previousAudioChildren = archiveAudioChildren
        val previousProgramme = archiveProgrammeLabel
        val previousCaptionChildren = archiveCaptionChildren
        val previousSelection = player.trackSelectionParameters
        val previousParked=parkedForArchive
        val previousVideoSuppressed=videoSuppressedByProtectedComposition
        val previousVideoOn=videoOn
        val previousDirectView=directView
        try {
            firstFrameRendered = false; error = null; problem = null
            archiveForwardBuffers.reset(false)
            // Compose retires AndroidView on a later pass. Revoke the direct
            // surface before Media3 can send it even one frame of the packed atlas.
            if (session.encodedSlotCount > 1) directView?.let { view ->
                detachDirectPresentation(view)
                check(view.player !== player) { "Direct video surface is still attached during archive handoff" }
            }
            archiveVodSession = session
            session.protectProgramme(programmeRecovery)
            protectedLiveDashSource = null
            archiveAudioChildren = emptyList() // Old-source track events cannot select a new child.
            archiveCaptionChildren = emptyMap()
            archiveProgrammeLabel = programme
            archiveCaptionSelected = false
            sourceCaptionTracks = emptyList()
            archiveSelectedAudioUri = audioUri
            session.updateThermalStatus(VideoThermalBudget.archiveStatus(archivePower?.currentThermalStatus ?: -1))
            outputCadence.composedSingle = true
            videoSuppressedByProtectedComposition = false
            videoOn = !remotePlaybackSuspended
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .setMinVideoSize(0,0).setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE).setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, remotePlaybackSuspended).build()
            // Keep the audio child indexes stable for native TrackSelectionOverride.
            val children = audioSources + captionChildren
            val token = Any()
            archiveBufferSourceToken = token
            val scheduler = built.scheduler
            archiveBufferScheduler = scheduler
            archiveForwardBuffers.bindProduction(session.bufferProduction,scheduler)
            observeArchiveChild(video, token, 0, "VIDEO", installation)
            audioSources.forEachIndexed { index, source ->
                observeArchiveChild(source, token, index + 1, audioRole(audioChildren[index]), installation)
            }
            captionIndexes.forEach { (label, index) ->
                observeArchiveChild(children[index - 1], token, index, textRole(label), installation)
            }
            // A sparse or shorter text rendition must leave the full video timeline seekable.
            pendingSeekAtMs = null
            pendingSeekReadyAtMs = null
            bufferEpisodes.clearPendingOperations()
            archiveStartupAtMs = android.os.SystemClock.elapsedRealtime()
            archiveReuseCandidateRevision = decoderReleaseRevision.value.takeIf { compatibleDecoderCandidate }
            archiveStartupSequence++
            session.startupStage("HOST_MEDIA_SOURCE_INSTALL")
            playbackEvent("archive-startup-begin", "generation=$archiveStartupSequence targetMs=$positionMs children=${children.size + 1}")
            sceneCodecCorrelation.atlasFence.install(candidateAtlas)
            val mediaSource=built.preflight?.source ?: built.mediaSource
            sourceBoundary.install { player.setMediaSource(mediaSource,positionMs.coerceAtLeast(0)) }
            parkedForArchive = false
            updateMemoryOwner()
            archiveAudioChildren = audioChildren
            archiveCaptionChildren = captionIndexes
            player.playWhenReady = playWhenReady && !remotePlaybackSuspended
            player.prepare()
            installedComposedSource=mediaSource
            session.startupStage("MEDIA3_PREPARE_DISPATCHED")
            Log.i("PitwallPlayback", "ARCHIVE_AUDIO_SOURCE_READY stableChildren=${audioChildren.size}")
        } catch (failure: Throwable) {
            try{session.finishPreparedHandoff()}catch(cleanup:Throwable){if(cleanup!==failure)failure.addSuppressed(cleanup)}
            try{session.startupStage("HOST_INSTALL_FAILED")}catch(diagnostic:Throwable){if(diagnostic!==failure)failure.addSuppressed(diagnostic)}
            archiveReuseCandidateRevision = null
            archiveStartupAtMs = null
            var metadataRestored=true
            try {
                if (archiveVodSession === session) {
                    archiveVodSession = previousArchive
                    protectedLiveDashSource = previousProtected
                    sceneCodecCorrelation.atlasFence.install(previousAtlasFence)
                    archiveBufferSourceToken = previousBufferSourceToken
                    archiveBufferScheduler = previousBufferScheduler
                    if (previousArchive != null) archiveForwardBuffers.bindProduction(
                        (previousArchive.localVideoSplice.active() ?: previousArchive).bufferProduction,previousBufferScheduler)
                    else archiveForwardBuffers.unbindProduction()
                    archiveSelectedAudioUri = previousAudio
                    archiveAudioChildren = previousAudioChildren
                    archiveCaptionChildren = previousCaptionChildren
                    archiveProgrammeLabel = previousProgramme
                    applyArchiveCaptionTrack(player.currentTracks)
                    player.trackSelectionParameters = previousSelection
                }
            }catch(restore:Throwable){
                metadataRestored=false
                if(restore!==failure)failure.addSuppressed(restore)
            }
            val restored=rollbackMediaSource(sourceBoundary,priorMedia,failure)
            if(restored&&metadataRestored&&previousArchive!=null&&priorMedia.composed!=null)
                restoredArchiveOwner=previousArchive
            parkedForArchive=previousParked
            videoSuppressedByProtectedComposition=previousVideoSuppressed
            videoOn=restored&&previousVideoOn
            outputCadence.composedSingle = restored &&
                (archiveVodSession != null || protectedLiveDashSource != null)
            if(restored&&previousDirectView?.isAttachedToWindow==true&&directView!==previousDirectView) {
                try{attachDirectPresentation(previousDirectView)}
                catch(restore:Throwable){if(restore!==failure)failure.addSuppressed(restore)}
            }
            throw failure
        }
        installedArchiveAtlas = candidateAtlas
        // Media3's loader/source replacement must precede retiring old CMAF bytes.
        try {
            if (previousArchive !== session) previousArchive?.closeAfterReplacingGraph(session)
        } finally { previousProtected?.release() }
    }

    /** Select a merged child using Media3's documented index-prefixed TrackGroup IDs. */
    private fun applyArchiveAudioTrack(uri: Uri, tracks: androidx.media3.common.Tracks): Boolean {
        if (archiveVodSession == null || archiveAudioChildren.size < 2) return false
        val child = archiveAudioChildren.indexOf(uri) + 1
        if (child <= 0) return false
        val candidates = tracks.groups.filter { group ->
            group.type == C.TRACK_TYPE_AUDIO &&
                ArchiveAudioSelectionPlan.childIndex(group.mediaTrackGroup.id) == child
        }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
        }
        val selected = candidates.firstOrNull { (group, index) -> group.isTrackSelected(index) }
            ?: candidates.firstOrNull { (group, index) ->
                (group.getTrackFormat(index).selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
            } ?: candidates.firstOrNull() ?: return false
        val override = TrackSelectionOverride(selected.first.mediaTrackGroup, selected.second)
        val previous = player.trackSelectionParameters
        if (previous.overrides[override.mediaTrackGroup] == override) return true
        player.trackSelectionParameters = previous.buildUpon().setOverrideForType(override).build()
        Log.i("PitwallPlayback", "ARCHIVE_AUDIO_TRACK_SELECTION child=$child videoSourceUnchanged=true")
        return true
    }

    private fun applyArchiveCaptionTrack(tracks: androidx.media3.common.Tracks) {
        val child = archiveCaptionChildren[archiveProgrammeLabel]
        val candidates = tracks.groups.filter {
            child != null && it.type == C.TRACK_TYPE_TEXT &&
                ArchiveAudioSelectionPlan.childIndex(it.mediaTrackGroup.id) == child
        }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
        }
        val formats = candidates.map { (group, index) -> group.getTrackFormat(index) }
        sourceCaptionTracks = CaptionPolicy.tracks(formats.map { it.language to it.label })
        val preferred = if (captionsSelected && !remotePlaybackSuspended) CaptionPolicy.preferredIndex(
            selectedCaptionLanguage, captionCommentaryLanguage, formats.map { it.language },
            formats.map { it.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0 },
        ) else null
        val selected = preferred?.let(candidates::get)
        archiveCaptionSelected = selected?.let { (group, index) -> group.isTrackSelected(index) } == true
        val previous = player.trackSelectionParameters
        val next = previous.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, selected == null).apply {
                selected?.let { (group, index) -> setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)) }
            }.build()
        if (previous != next) player.trackSelectionParameters = next
    }

    internal fun selectArchiveAudio(label: String, inPlaceOnly: Boolean = false): Boolean {
        val session = archiveSceneSession ?: return false
        val audio = session.audioUris[label] ?: return false
        if (session.programmePending(label)) return false
        if (inPlaceOnly && captionsSelected && label !in archiveCaptionChildren) return false
        val captionReady = label !in session.trackOffersSnapshot().captions || label in archiveCaptionChildren
        // Cast handback and repeated selection must not rebuild the same video
        // source, reset its decoder, lose the current CC choice or restart audio.
        if (archiveProgrammeLabel == label && player.playerError == null && captionReady) return true
        if (audio in archiveAudioChildren && player.playerError == null && captionReady) {
            val prior = archiveSelectedAudioUri
            archiveSelectedAudioUri = audio
            if (audio == prior || applyArchiveAudioTrack(audio, player.currentTracks)) {
                archiveProgrammeLabel = label
                archiveCaptionSelected = false
                applyArchiveCaptionTrack(player.currentTracks)
                return true
            }
            archiveSelectedAudioUri = prior
        }
        if (inPlaceOnly) return false
        // A muxed, unverified or unsupported audio rendition must remain
        // selectable through the original native-audio handoff. Never pretend
        // its timeline or track group is verified.
        Log.i("PitwallPlayback", "ARCHIVE_AUDIO_SOURCE_HANDOFF reason=UNVERIFIED_OR_UNAVAILABLE_GROUP")
        startArchiveVodPlayback(session, player.currentPosition, player.playWhenReady, label)
        return true
    }

    internal fun releaseArchiveOwnership() {
        archiveStartupAtMs = null
        pendingSeekAtMs = null
        pendingSeekReadyAtMs = null
        bufferEpisodes.clearPendingOperations()
        archiveForwardBuffers.unbindProduction()
        archiveBufferSourceToken = null
        archiveBufferScheduler = null
        if (protectedLiveDashSource == null) sceneCodecCorrelation.atlasFence.install(null)
        archiveVodSession?.close(); archiveVodSession = null
        if(protectedLiveDashSource==null)installedComposedSource=null
        restoredArchiveOwner=null
        archiveSelectedAudioUri = null
        archiveAudioChildren = emptyList()
        archiveCaptionChildren = emptyMap()
        archiveProgrammeLabel = null
        archiveCaptionSelected = false
        outputCadence.composedSingle = protectedLiveDashSource != null
    }

    // A committed short rewind on the same programme can start now. The
    // normal seek transaction still fences the epoch and proves the mapping.
    internal fun canRewindInstalled(targetMs:Long):Boolean {
        if (pendingSeekAtMs != null || player.playbackState != Player.STATE_READY || player.playerError != null ||
            player.currentPosition - targetMs !in 1L..11_000L || player.playbackParameters.speed != 1f) return false
        val graph = archiveSceneSession ?: return false
        val label = graph.sourceLabels.singleOrNull() ?: return false
        return graph.adaptiveVideoEligible && ownsArchiveSeekProgramme(label) &&
            (archiveSpliceSeekSource(targetMs)?.let { it === graph } ?: true)
    }

    internal fun canSeekPreparedArchive(positionMs:Long):Boolean=
        pendingSeekAtMs==null&&player.playbackState==Player.STATE_READY&&
            archiveSceneSession?.hasPreparedSeek(positionMs)==true

    internal fun hintArchiveSeek(positionMs: Long) { archiveSceneSession?.hintSeek(positionMs) }
    internal fun prioritizeArchiveSeek(positionMs: Long) { archiveSceneSession?.prioritizeSeek(positionMs) }
    internal fun updateArchiveThermalStatus(status: Int) { archiveSceneSession?.updateThermalStatus(status) }

    internal val isParkedArchiveProgramme get() = parkedForArchive && (playerOrNull?.mediaItemCount ?: 0) == 0

    internal fun resourceParkedArchiveOwner(): org.json.JSONObject? {
        val local = playerOrNull ?: return null
        val items = local.mediaItemCount
        val bytes = playbackAllocator.totalBytesAllocated
        val free = playbackAllocator.unusedBytesAllocated
        val output = planSOutputPath()
        if (!parkedForArchive || items != 0 || local.isPlaying || output != "UNATTACHED" ||
            activeVideoDecoderCount != 0 || observedAudioDecoderCount != 0 || activeAudioTracks != 0 ||
            bytes != 0) return null
        return org.json.JSONObject().put("id", planA31OwnerId).put("output", output)
            .put("playing", local.isPlaying).put("mediaItems", items).put("inUseBytes", bytes)
            .put("freeBytes", free).put("videoDecoders", activeVideoDecoderCount)
            .put("audioDecoders", observedAudioDecoderCount).put("audioTracks", activeAudioTracks)
    }

    /** Fetch the ordinary playlist/timeline while the finite atlas still owns
     * presentation. No ordinary video, audio or captions may become selected.
     * The caller owns this preparation until a validated handoff or re-parking. */
    internal fun warmParkedArchiveProgramme(positionMs:Long) {
        if (isDescriptorOnly) {
            materializeDeferredSource(positionMs, playWhenReady=false, enableVideo=false, programmeTimelineOnly=true)
            return
        }
        check(isParkedArchiveProgramme && archiveVodSession==null &&
            protectedLiveDashSource==null && !remotePlaybackSuspended &&
            activeVideoDecoderCount==0)
        player.playWhenReady=false
        setAudible(false)
        player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT,true).build()
        stopProtectedComposedPlayback(positionMs,playWhenReady=false,enableVideo=false)
        setProtectedCompositionVideoRole(false,1,1)
    }

    /** Drop the original loaders/audio as well as video once all source decoders are released. */
    internal fun suspendForArchiveComposition() {
        if (isDescriptorOnly) { parkedForArchive = true; return }
        archiveForwardBuffers.reset(false)
        deferredClearOrdinarySource = false
        parkedForArchive = true
        player.stop()
        player.clearMediaItems()
        memoryLoads.clearPending()
        Media3MemoryOwners.trimFreeBlocks(playbackAllocator, 0)
        updateMemoryOwner()
        playbackEvent("archive-parked", "items=${player.mediaItemCount} allocatorBytes=${playbackAllocator.totalBytesAllocated}")
    }

    /**
     * Beyond the six-source validated path, prove the real picture fits a
     * hardware HEVC decoder before replacing source video. Secure Widevine
     * needs secure-capable hardware; authorized L3/clear needs normal output.
     */
    internal fun requireExtendedProtectedAtlasSupport(
        requirements: app.grandvisor.tiled.ProtectedHevcSceneGeometry.DecoderRequirements
    ): String {
        val (width, height, frameRate, needsSecure) = requirements
        require(width in 1..4096 && height in 1..2176 &&
            frameRate.isFinite() && frameRate in 1.0..120.0) {
            "Extended HEVC picture dimensions or rate are outside bounded limits"
        }
        val codec = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { info ->
            !info.isEncoder && info.isHardwareAccelerated &&
                supportsF1VideoMimeType(info.supportedTypes) &&
                runCatching {
                    val caps = info.getCapabilitiesForType(F1_VIDEO_MIME_TYPE)
                    val drmCompatible = if (needsSecure)
                        caps.isFeatureSupported(PlatformMediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
                    else !caps.isFeatureRequired(PlatformMediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
                    drmCompatible && caps.videoCapabilities?.areSizeAndRateSupported(width, height, frameRate) == true
                }.getOrDefault(false)
        }
        return requireNotNull(codec) {
            "No suitable hardware HEVC decoder advertises a picture of $width x $height at $frameRate fps"
        }.name
    }

    private val supportedArchiveFormats = LinkedHashMap<Triple<Int,Int,Double>,String>()

    internal fun requireArchiveHardwareSupport(width: Int, height: Int, frameRate: Double): String {
        val format = Triple(width,height,frameRate)
        synchronized(supportedArchiveFormats) { supportedArchiveFormats[format]?.let { return it } }
        val codec = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { info ->
            !info.isEncoder && info.isHardwareAccelerated && supportsF1VideoMimeType(info.supportedTypes) &&
                runCatching {
                    val caps = info.getCapabilitiesForType(F1_VIDEO_MIME_TYPE)
                    !caps.isFeatureRequired(PlatformMediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback) &&
                        caps.videoCapabilities?.areSizeAndRateSupported(width, height, frameRate) == true
                }.getOrDefault(false)
        }
        return requireNotNull(codec) { "No hardware HEVC decoder reports support for composed ${width}x$height at ${frameRate}fps" }.name.also { name ->
            synchronized(supportedArchiveFormats) {
                if (supportedArchiveFormats.size >= 16) supportedArchiveFormats.clear()
                supportedArchiveFormats[format] = name
            }
        }
    }

    /** Buffered seeks are admitted only within the actual current forward
     * buffer, with a real Media3 timeline. No new source or decoder is opened. */
    internal fun canSeekBufferedPosition(positionMs:Long):Boolean{
        val current=player.currentPosition
        val end=player.bufferedPosition
        return player.playbackState==Player.STATE_READY&&!player.currentTimeline.isEmpty&&
            positionMs>=current&&positionMs<end&&positionMs>=0L&&
            (player.duration<=0L||positionMs<player.duration)
    }
    private fun protectedArchiveWindowPosition(positionMs:Long,originMs:Long):Long?{
        if(protectedLiveDashSource==null||player.currentTimeline.isEmpty||positionMs<originMs)return null
        val index=player.currentMediaItemIndex
        if(index !in 0 until player.currentTimeline.windowCount)return null
        val offset=player.currentTimeline.getWindow(index,Timeline.Window()).positionInFirstPeriodMs
        val target=runCatching{Math.subtractExact(Math.subtractExact(positionMs,originMs),offset)}.getOrNull()?:return null
        return target.takeIf{it>=0L}
    }
    internal fun rollingCorrectionLagMs(positionMs:Long,originMs:Long):Long? {
        val source = protectedLiveDashSource ?: return null
        if (player.currentMediaItem?.mediaId != source.codecFormatId ||
            player.playbackState != Player.STATE_BUFFERING || player.playerError != null) return null
        val target = protectedArchiveWindowPosition(positionMs,originMs) ?: return null
        val current = player.currentPosition
        if (current < 0L || target < current || target >= player.bufferedPosition) return null
        return target-current
    }

    internal fun alignRollingStartup(positionMs: Long, originMs: Long,
        alignment: app.grandvisor.tiled.RollingStartupAlignment) {
        val target = protectedArchiveWindowPosition(positionMs, originMs) ?: return
        val current = player.currentPosition
        if (current < 0L || target <= current) return
        alignment.align(target - current, canSeekBufferedPosition(target)) {
            setSpeed(1f)
            player.seekTo(target)
        }
    }

    /** A committed retained edit can fall behind while video is buffering.
     * Correct video once within the validated buffer and leave programme audio alone. */
    internal fun recoverRetainedRollingStartup(positionMs: Long, originMs: Long,
                                               alignment: app.grandvisor.tiled.RollingStartupAlignment): Boolean {
        val source = protectedLiveDashSource ?: return false
        if (player.currentMediaItem?.mediaId != source.codecFormatId || player.playerError != null) return false
        val target = protectedArchiveWindowPosition(positionMs, originMs) ?: return false
        val current = player.currentPosition
        if (current < 0L || target < current || !canSeekBufferedPosition(target)) return false
        alignment.align(target - current, buffered = true, retainedEdit = true) {
            setSpeed(1f)
            player.seekTo(target)
        }
        return player.playbackState == Player.STATE_READY && activeVideoDecoderCount == 1 &&
            player.currentPosition in 0L..target && target - player.currentPosition <= 60L &&
            canSeekBufferedPosition(target)
    }

    internal fun canSeekBufferedProtectedArchive(positionMs:Long,originMs:Long):Boolean=
        protectedArchiveWindowPosition(positionMs,originMs)?.let(::canSeekBufferedPosition)==true
    internal fun seekBufferedProtectedArchive(positionMs:Long,originMs:Long){
        val target=requireNotNull(protectedArchiveWindowPosition(positionMs,originMs))
        setSpeed(1f)
        player.seekTo(target)
    }

    /** The rolling composed window and the source archive do not share player positions. */
    internal fun syncComposedArchivePosition(relativeArchiveMs: Long, playing: Boolean) {
        if (protectedLiveDashSource == null) return
        val target = protectedArchiveWindowPosition(relativeArchiveMs, 0L)
        val position = player.currentPosition
        if (target != null && position >= 0L && player.playbackState == Player.STATE_READY &&
            (player.duration <= 0 || target < player.duration)) {
            val drift = position - target
            setSpeed(app.grandvisor.tiled.ArchiveBufferPolicy.rollingVideoRate(drift, speed, baseSpeed, playing))
            if (drift !in -1000L..1000L) player.seekTo(target)
        } else setSpeed(1f)
        player.playWhenReady = playing
    }

    internal fun composedArchivePlayheadMs(originMs: Long): Long? {
        val source = protectedLiveDashSource ?: return null
        val current = playerOrNull ?: return null
        val timeline = current.currentTimeline
        val index = current.currentMediaItemIndex
        if (current.playbackState != Player.STATE_READY || index !in 0 until timeline.windowCount ||
            current.currentMediaItem?.mediaId != source.codecFormatId) return null
        val window = timeline.getWindow(index, Timeline.Window())
        if (window.isPlaceholder || current.currentPosition < 0L) return null
        return Math.addExact(originMs, Math.addExact(window.positionInFirstPeriodMs, current.currentPosition))
    }

    internal fun hasCurrentComposedFrameOnDisplay(displayId: Int): Boolean {
        val representation = protectedLiveDashSource?.codecFormatId ?: return false
        return planSOutputDisplayId() == displayId &&
            sceneCodecCorrelation.latestSubmittedFrame()?.formatId == representation
    }

    /** Try one in-place, time-qualified crop change. A false result leaves
     * ownership with the caller for its normal validated replacement path.
     * The player, surface, media item, audio and codec input ID never change. */
    /** [requestIsCurrent] is read on the I/O dispatcher under the DASH source lock. */
    internal suspend fun tryRollingCrop(
        window: ProtectedHevcLiveComposition.OutputWindow,
        pssh: ByteArray?,
        clear: Boolean,
        current: app.grandvisor.scene.InstalledAtlasDescriptor,
        next: app.grandvisor.scene.InstalledAtlasDescriptor,
        submitted: app.grandvisor.scene.VideoScene,
        target: app.grandvisor.scene.VideoScene,
        requestIsCurrent: () -> Boolean = { true },
        onPublished: () -> Unit = {},
        publication: Pair<app.grandvisor.tiled.ProtectedSuccessorPublicationGate,
            app.grandvisor.tiled.ProtectedSuccessorPublicationGate.Key>? = null,
        validate: () -> Unit,
    ): Boolean {
        val caller = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        val source = protectedLiveDashSource ?: return false
        if (!canKeepRollingVideoRole(current, clear)) return false
        val boundary = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            source.nextUnservedBoundary(window, pssh, current.codecFormatId, source.clockAnchor())
        } ?: return false
        validate()
        if (source !== protectedLiveDashSource || !canKeepRollingVideoRole(current, clear)) return false
        val fence = sceneCodecCorrelation.atlasFence
        if (!fence.stageAtPresentationTime(current, next, target, boundary.presentationTimeUs, submitted)) return false
        var published = false
        try {
            // Complete the ownership decision even if the caller is retired
            // while the resource store atomically exchanges its MPD.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    fun publish(): Boolean = source.publishAtBoundary(window, pssh, boundary) {
                        caller?.isActive != false && requestIsCurrent() && protectedLiveDashSource === source &&
                            fence.ownsUnservedBoundary(next, boundary.presentationTimeUs)
                    }
                    published = if (publication == null) publish() else {
                        val (gate, key) = publication
                        val result = gate.attempt(key) {
                            if (publish()) app.grandvisor.tiled.ProtectedSuccessorPublicationGate.PublisherResult.PUBLISHED
                            else app.grandvisor.tiled.ProtectedSuccessorPublicationGate.PublisherResult.NOT_PUBLISHED
                        }
                        result == app.grandvisor.tiled.ProtectedSuccessorPublicationGate.Result.PUBLISHED
                    }
                }
                // The resource store already owns the suffix. Register that
                // ownership before cancellation returns control to the caller.
                if (published) onPublished()
            }
            if (published && DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                "A11_ROLLING_CROP firstUs=${boundary.presentationTimeUs} group=${boundary.sequenceNumber} state=PUBLISHED")
            return published
        } finally {
            if (!published) fence.discardUnpublishedBoundary(next)
        }
    }

    /** A changed native atlas cannot be published as an ordinary DASH refresh.
     * Prepare a new validated representation while the previous one is moving,
     * retain its DASH clock and install on the existing single video renderer.
     * Qualify the actual Media3 window before resuming the replacement. */
    private fun captureRollingProgrammeClock(): () -> Long {
        val audio = checkNotNull(playerOrNull)
        val initialSeek = seekSequence
        val periodIndex = audio.currentPeriodIndex
        val initialTimeline = audio.currentTimeline
        check(periodIndex in 0 until initialTimeline.periodCount)
        val periodUid = initialTimeline.getUidOfPeriod(periodIndex)
        return {
            check(playerOrNull === audio && audio.isPlaying && seekSequence == initialSeek)
            val timeline = audio.currentTimeline
            val index = audio.currentMediaItemIndex
            val currentPeriod = audio.currentPeriodIndex
            check(index in 0 until timeline.windowCount && currentPeriod in 0 until timeline.periodCount &&
                timeline.getUidOfPeriod(currentPeriod) == periodUid)
            val window = timeline.getWindow(index, Timeline.Window())
            val position = audio.currentPosition
            check(!window.isPlaceholder && position >= 0L)
            Math.subtractExact(position, timeline.getPeriod(currentPeriod, Timeline.Period()).positionInWindowMs)
        }
    }

    internal suspend fun replaceRollingAtlas(
        window: ProtectedHevcLiveComposition.OutputWindow,
        widevinePssh: ByteArray?, clearOutput: Boolean,
        onInstallStarting: () -> Unit = {},
        onInstalled: () -> Unit = {},
        planPosition: ((periodMs: Long, windowOffsetMs: Long, windowDurationMs: Long) -> Long?)? = null,
        retainedProgramme: FeedPlayer? = null,
        validatePrepared: () -> Unit,
    ) {
        var transferred = false
        try {
            validatePrepared()
            val previous = checkNotNull(protectedLiveDashSource)
            val clock = previous.clockAnchor()
            val first = window.fragments.first()
            val last = window.fragments.last()
            require(first.timescale == clock.timescale && last.timescale == clock.timescale)
            val start = clock.periodMs(first.baseDecodeTimeTicks)
            val end = clock.periodMs(Math.addExact(last.baseDecodeTimeTicks, last.durationTicks))
            transferred = true
            val prepared = prepareProtectedComposedPlayback(window,widevinePssh,clearOutput,clock)
            try {
                validatePrepared()
                check(protectedLiveDashSource === previous && !player.currentTimeline.isEmpty)
                val preflight = prepared.timeline?.getWindow(0, Timeline.Window())
                if (planPosition != null && preflight == null)
                    throw app.grandvisor.scene.RollingAtlasWindowNotReady()
                fun currentProgrammePosition(): Long {
                    check(protectedLiveDashSource === previous && !player.currentTimeline.isEmpty)
                    val current = player.currentTimeline.getWindow(player.currentMediaItemIndex, Timeline.Window())
                    check(!current.isPlaceholder)
                    return Math.addExact(current.positionInFirstPeriodMs, player.currentPosition)
                }
                val target = currentProgrammePosition()
                val offset = preflight?.positionInFirstPeriodMs ?: start
                val duration = preflight?.durationMs ?: end - start
                val proposed = (if (planPosition != null) planPosition(target, offset, duration)
                    else app.grandvisor.tiled.RollingAtlasClock.windowPosition(target, offset, duration))
                    ?: throw app.grandvisor.scene.RollingAtlasWindowNotReady()
                val programmeClock = retainedProgramme?.captureRollingProgrammeClock()
                val qualificationClock = programmeClock?.let { sample ->
                    val initial = sample()
                    val positionAtQualification: () -> Long = {
                        requireNotNull(app.grandvisor.tiled.RollingAtlasClock.advanceFromProgramme(target, initial, sample())) {
                            "Retained live programme clock changed during qualification"
                        }
                    }
                    positionAtQualification
                }
                onInstallStarting()
                installQualifiedRollingReplacement(prepared, proposed, target, resumeAfterQualification = true,
                    planPosition = planPosition, programmePositionAtQualification = qualificationClock,
                    onQualified = onInstalled, validatePrepared = validatePrepared)
            } finally { prepared.close() }
        } catch (failure: kotlinx.coroutines.CancellationException) {
            throw failure
        } catch (failure: app.grandvisor.scene.RollingAtlasWindowNotReady) {
            throw failure
        } catch (failure: app.grandvisor.scene.RollingAtlasPreviousSourceRestored) {
            throw failure
        } catch (failure: Exception) {
            throw app.grandvisor.scene.RollingAtlasReplacementRequired(failure)
        } finally {
            if (!transferred) { window.zero(); widevinePssh?.fill(0) }
        }
    }

    /** Keep the previous source until the installed Media3 window proves
     * the exact programme cut. The caller publishes the new layout afterward. */
    internal suspend fun installQualifiedRollingReplacement(
        prepared: PreparedProtectedPlayback, proposed: Long, target: Long,
        resumeAfterQualification: Boolean = false,
        planPosition: ((periodMs: Long, windowOffsetMs: Long, windowDurationMs: Long) -> Long?)? = null,
        programmePositionAtQualification: (() -> Long)? = null,
        onQualified: () -> Unit = {},
        validatePrepared: () -> Unit,
    ) {
        val previous = checkNotNull(protectedLiveDashSource)
        val owner = player
        val prior = priorMediaSource()
        val priorFence = sceneCodecCorrelation.atlasFence.installedDescriptor()
        val priorSpeed = speed
        val boundary = installPreparedProtectedPlayback(prepared, proposed, playWhenReady = false,
            validatePrepared = validatePrepared, retainPreviousSource = true)
        val installed = checkNotNull(protectedLiveDashSource)
        try {
            // The live window can be clipped by Media3. Its actual timeline,
            // not the source manifest estimate, authorizes the final seek.
            val timelineQualified = kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                var positioned = false
                var corrected = false
                while (true) {
                    val revision = rollingTimelineRevision.value
                    validatePrepared()
                    check(protectedLiveDashSource === installed)
                    player.playerError?.let { throw it }
                    val timeline = player.currentTimeline
                    val index = player.currentMediaItemIndex
                    if (index in 0 until timeline.windowCount) {
                        val actual = timeline.getWindow(index,Timeline.Window())
                        if (!actual.isPlaceholder && actual.mediaItem.mediaId == installed.codecFormatId) {
                            val qualifiedTarget = programmePositionAtQualification?.invoke() ?: target
                            val exact = requireNotNull(
                                if (planPosition != null) planPosition(qualifiedTarget, actual.positionInFirstPeriodMs, actual.durationMs)
                                else app.grandvisor.tiled.RollingAtlasClock.windowPosition(
                                    qualifiedTarget, actual.positionInFirstPeriodMs, actual.durationMs)
                            ) { "Replacement atlas timeline lost the reserved playback position" }
                            if (!positioned) {
                                positioned = true
                                if (player.currentPosition != exact) player.seekTo(exact)
                            } else if (!corrected && programmePositionAtQualification != null &&
                                owner === player && !owner.playWhenReady && owner.playbackState == Player.STATE_READY &&
                                activeVideoDecoderCount == 1 && exact - owner.currentPosition > 300L &&
                                exact < owner.bufferedPosition && owner.seekParameters == androidx.media3.exoplayer.SeekParameters.EXACT) {
                                // Only the paused candidate moves. Let Media3 decode
                                // from its own SAP and discard the prefix privately.
                                val entry = installed.recoveryEntry(actual.mediaItem.mediaId,
                                    actual.positionInFirstPeriodUs, exact)
                                if (entry != null) {
                                    corrected = true
                                    validatePrepared()
                                    owner.seekTo(exact)
                                    if (DiagnosticLogs.recording) Log.i("PitwallPlayback",
                                        "ROLLING_INDEXED_SEEK sapUs=${entry.startUs} windowTargetMs=$exact")
                                    kotlinx.coroutines.yield()
                                    continue
                                }
                            }
                            val ready = programmePositionAtQualification == null ||
                                app.grandvisor.tiled.RollingStartupAlignment.readyToCommit(
                                    player.playbackState == Player.STATE_READY, activeVideoDecoderCount,
                                    player.currentPosition, exact, player.bufferedPosition)
                            if (ready) {
                                player.playWhenReady = resumeAfterQualification &&
                                    prior.playWhenReady && !remotePlaybackSuspended
                                break
                            }
                        }
                    }
                    // Qualify as soon as Media3 publishes the actual window.
                    // Check the revision read before the snapshot to cover
                    // callbacks racing subscription. A lost owner may have
                    // no timeline callback, so retain a bounded watchdog.
                    val woke = kotlinx.coroutines.withTimeoutOrNull(200L) {
                        rollingTimelineRevision.first { it != revision }
                    }
                    // Main.immediate can resume inside the listener. Finish
                    // its bookkeeping before issuing any final seek.
                    if (woke != null) kotlinx.coroutines.yield()
                }
                true
            } ?: false
            check(timelineQualified) { "Replacement atlas timeline was not qualified" }
            validatePrepared()
            check(playerOrNull === owner && protectedLiveDashSource === installed &&
                installedComposedSource === prepared.mediaSource && !remotePlaybackSuspended) {
                "Replacement atlas owner changed before commit"
            }
            onQualified()
        } catch (failure: Throwable) {
            var incumbentRestored = false
            if (playerOrNull === owner && protectedLiveDashSource === installed &&
                installedComposedSource === prepared.mediaSource && !remotePlaybackSuspended) {
                protectedLiveDashSource = previous
                firstFrameRendered = false
                sceneCodecCorrelation.atlasFence.install(priorFence)
                incumbentRestored = rollbackMediaSource(boundary, prior, failure)
                if (incumbentRestored) {
                    try { setSpeed(priorSpeed) }
                    catch (restore: Throwable) { if (restore !== failure) failure.addSuppressed(restore) }
                } else {
                    protectedLiveDashSource = null
                    try { previous.release() }
                    catch (retire: Throwable) { if (retire !== failure) failure.addSuppressed(retire) }
                }
                try { installed.release() }
                catch (retire: Throwable) { if (retire !== failure) failure.addSuppressed(retire) }
            } else {
                // The installed candidate has a different owner now. Only
                // the detached incumbent still belongs to this attempt.
                try { previous.release() }
                catch (retire: Throwable) { if (retire !== failure) failure.addSuppressed(retire) }
            }
            if (incumbentRestored && failure is Exception &&
                failure !is kotlinx.coroutines.CancellationException)
                throw app.grandvisor.scene.RollingAtlasPreviousSourceRestored(failure)
            throw failure
        }
        previous.release()
    }

    /** Publishes a newer live CMAF window without rebuilding the player or DRM session. */
    internal suspend fun publishProtectedComposedOutput(
        window: ProtectedHevcLiveComposition.OutputWindow,
        widevinePssh: ByteArray?,
        expectedRepresentationId: String?,
    ): Boolean {
        val source = protectedLiveDashSource
        if (source == null || !source.matchesRepresentation(expectedRepresentationId)) {
            window.zero()
            widevinePssh?.fill(0)
            return false
        }
        var publisherStarted = false
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                publisherStarted = true
                source.publish(window, widevinePssh)
            }
            return protectedLiveDashSource === source && source.matchesRepresentation(expectedRepresentationId)
        } finally {
            if (!publisherStarted) window.zero()
            widevinePssh?.fill(0)
        }
    }

    /**
     * Waits until this source player's video decoder has actually been released. Audio continues.
     * The composed host is not prepared until every other selected source reports zero active
     * video decoders, avoiding even a short overlap on TVs with one secure HEVC slot.
     */
    suspend fun awaitVideoDecoderRelease(timeoutMs: Long): Boolean =
        if (isDescriptorOnly) true else kotlinx.coroutines.withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            while (true) {
                val revision=decoderReleaseRevision.value
                val counters = player.videoDecoderCounters
                counters?.ensureUpdated()
                if (activeVideoDecoderCount == 0 && (counters == null || counters.decoderReleaseCount >= counters.decoderInitCount)) {
                    return@withTimeoutOrNull true
                }
                // Actual codec release callback wakes the handoff immediately.
                // Bounded polling remains only for delayed counter publication.
                kotlinx.coroutines.withTimeoutOrNull(100L){decoderReleaseRevision.first{it!=revision}}
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } ?: false

    /** Prevents a source tile from allocating a video decoder while the host plays the grid. */
    fun setProtectedCompositionVideoRole(enabled: Boolean, width: Int, height: Int) {
        videoSuppressedByProtectedComposition = !enabled
        setVideo(enabled, width, height)
    }

    /** Restores this player's original feed and releases its bounded composed-media window. */
    fun stopProtectedComposedPlayback(positionMs: Long? = null, playWhenReady: Boolean = true,
                                      enableVideo: Boolean = initialVideoEnabled, deferPausedRollback: Boolean = false) {
        archiveForwardBuffers.unbindProduction()
        archiveBufferSourceToken = null
        archiveBufferScheduler = null
        outputCadence.composedSingle = false
        val priorProtected = protectedLiveDashSource
        val priorArchive = archiveVodSession
        installedComposedSource=null
        restoredArchiveOwner=null
        sceneCodecCorrelation.atlasFence.install(null)
        protectedLiveDashSource = null
        archiveVodSession = null
        archiveSelectedAudioUri = null
        archiveAudioChildren = emptyList()
        archiveCaptionChildren = emptyMap()
        archiveProgrammeLabel = null
        archiveCaptionSelected = false
        firstFrameRendered = false; error = null; problem = null
        videoSuppressedByProtectedComposition = false
        parkedForArchive = false
        deferredClearOrdinarySource = false
        val restorePositionMs = positionMs?.coerceAtLeast(0L)
            ?: initialStartPositionMs.takeIf { it != C.TIME_UNSET }
        var primaryFailure:Throwable?=null
        try {
            pausedRollbackUid = null
            val defer = deferPausedRollback && !playWhenReady && !remotePlaybackSuspended
            if (defer) {
                player.playWhenReady = false
                // setMediaItem on an already prepared player immediately loads.
                player.stop()
            }
            if (restorePositionMs == null) {
                player.setMediaItem(originalMediaItem)
            } else {
                player.setMediaItem(originalMediaItem, restorePositionMs)
            }
            videoOn = enableVideo && !remotePlaybackSuspended
            sourceTrackSelector.parameters = sourceTrackSelector.buildUponParameters()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .setMinVideoSize(1, CameraReadPolicy.externalFloor(externalQualityFloor,selectedVideoQuality))
                .setExceedVideoConstraintsIfNecessary(!externalQualityFloor)
                .setMaxVideoSize(qualityWidth(selectedVideoQuality), qualityHeight(selectedVideoQuality))
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enableVideo || remotePlaybackSuspended)
                .build()
            player.playWhenReady = playWhenReady && !remotePlaybackSuspended
            if (defer && player.currentTimeline.periodCount == 1) {
                pausedRollbackUid = player.currentTimeline.getUidOfPeriod(0)
                playbackEvent("rollback-parked", "reason=PAUSED_DIRECTOR")
            } else prepareOrdinarySource()
        } catch(failure:Throwable) {
            primaryFailure=failure
            // The previous composed owner cannot be claimed installed after
            // a failed ordinary-source replacement.
            try{player.playWhenReady=false;try{player.stop()}finally{player.clearMediaItems()}}
            catch(cleanup:Throwable){if(cleanup!==failure)failure.addSuppressed(cleanup)}
            throw failure
        } finally {
            // Releases the old generations even if Media3 throws while restoring.
            val retirement=app.grandvisor.tiled.ArchiveRetirementSteps(primaryFailure)
            retirement.run { priorProtected?.release() }
            retirement.run { priorArchive?.close() }
            retirement.finish()
        }
    }

    /** Clears only the source-tile video lock, keeping the TV's normal video budget in charge. */
    fun clearProtectedCompositionVideoRole() {
        // Let AppState's TV/thermal visibility budget decide whether this feed gets video again.
        // Enabling every source player here would briefly recreate the multi-decoder problem.
        videoSuppressedByProtectedComposition = false
    }

    /**
     * Changes the rendition preference without recreating the player or its Widevine session.
     * A manual choice caps resolution and pins the adaptive selection to the highest available
     * height at or below that cap; bitrate adaptation at that height remains enabled.
     */
    fun setVideoQuality(value: VideoQuality) {
        if (selectedVideoQuality == value) return
        selectedVideoQuality = value
        fit.qualityHeight = maxOf(CameraReadPolicy.externalFloor(externalQualityFloor,value), value.targetHeight)
        if (isDescriptorOnly) return
        refreshMissingQualityNotice()
        // The manual preference describes a source feed, not the composed atlas.
        // Remember it for source restoration without constraining the active atlas.
        if (archiveVodSession != null || protectedLiveDashSource != null) return
        bufferEpisodes.onQualityIntent(android.os.SystemClock.elapsedRealtime(), nativeSourceRendition?.second, value.targetHeight)
        playbackEvent("quality-intent", "requestedCap=${value.label} previousHeight=${nativeSourceRendition?.second ?: -1}")
        applySourceQuality(value)
        refresh()
    }

    private fun applySourceQuality(q:VideoQuality) {
        val minimum=CameraReadPolicy.externalFloor(externalQualityFloor,q)
        sourceTrackSelector.parameters = sourceTrackSelector.buildUponParameters()
            .setMinVideoSize(1,minimum)
            .setMaxVideoSize(qualityWidth(q),qualityHeight(q))
            .setExceedVideoConstraintsIfNecessary(!externalQualityFloor)
            .build()
    }

    /** Prefer HD externally only when it fits the viewer's requested ceiling. */
    internal fun setExternalQualityFloor(enabled: Boolean) {
        if (enabled == externalQualityFloor) return
        externalQualityFloor = enabled
        val q = selectedVideoQuality
        fit.qualityHeight = maxOf(CameraReadPolicy.externalFloor(enabled,q),q.targetHeight)
        if (isDescriptorOnly || archiveVodSession!=null || protectedLiveDashSource!=null) return
        applySourceQuality(q)
    }

    /** Keeps the picture going at the size it already has, whatever size its window is now. */
    fun keepVideo() {
        if (!videoOn) setVideo(true, viewW.takeIf { it > 1 } ?: 1920, viewH.takeIf { it > 1 } ?: 1080)
    }

    fun setAudible(audible: Boolean) = setAudioTrack(audible, muteOutput = false)

    internal fun prepareMutedOutputAudio() = setAudioTrack(true, muteOutput = true)

    private fun setAudioTrack(audible: Boolean, muteOutput: Boolean) {
        if (isDescriptorOnly) { descriptorDesiredAudible = audible; return }
        val audible = audible && !remotePlaybackSuspended
        if (audioTrackEnabled != audible) {
            audioTrackEnabled = audible
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !audible)
                .build()
        }
        if (audible) {
            wakeAvcStandby()
            wakePausedRollback()
        }
        player.volume = if (audible && !muteOutput) 1f else 0f
    }

    /** The speed chosen for watching (1 is normal); the sync's nudges go on top of it. */
    private var baseSpeed = 1f

    fun setBaseSpeed(value: Float) {
        if (value == baseSpeed) return
        baseSpeed = value
        if (isDescriptorOnly) return
        player.setPlaybackSpeed(baseSpeed * speed)
    }

    /**
     * Small speed changes let a follower catch up without a visible jump. A share of the chosen
     * speed, so feeds sped up together still line up the same way.
     */
    fun setSpeed(value: Float) {
        if (value == speed) return
        speed = value
        if (isDescriptorOnly) return
        player.setPlaybackSpeed(baseSpeed * value)
    }

    /**
     * The wall-clock time (epoch ms) of the frame on screen, when the stream carries one
     * (DASH availabilityStartTime or HLS program date time). Null otherwise.
     */
    fun wallClockMs(): Long? {
        val player = playerOrNull?.takeUnless { memoryOwnerRetired } ?: return null
        return windowStartMs()?.let { it + player.currentPosition }
    }

    /** The wall-clock time (epoch ms) of position zero, when the stream carries a clock. */
    // Media3 publishes a placeholder timeline synchronously from setMediaItem
    // during construction. Use a method-local Window: no later-initialized
    // instance fields may be accessed from that callback.
    fun windowStartMs(): Long? {
        val player = playerOrNull?.takeUnless { memoryOwnerRetired } ?: return null
        archiveVodSession?.let { return it.archiveStartTimeMs }
        val timeline = player.currentTimeline
        val index = player.currentMediaItemIndex
        if (timeline.isEmpty || index !in 0 until timeline.windowCount) return null
        val window = timeline.getWindow(index, Timeline.Window())
        if (window.isPlaceholder || window.windowStartTimeMs == C.TIME_UNSET) return null
        return window.windowStartTimeMs
    }

    /** Rebuilds the diagnostics line. Called on player events and once a second by the tile. */
    fun refresh() {
        if (offlineHudProof || memoryOwnerRetired) return
        val player = playerOrNull ?: return
        checkDirectPresentation()
        val playing = state == "Playing"
        val counters = if (playing) player.videoDecoderCounters else null
        val dropsPerSecond = videoDropRate.sample(counters, counters?.droppedBufferCount ?: 0,
            android.os.SystemClock.elapsedRealtime())

        status = error ?: listOfNotNull(
            state,
            size.ifEmpty { null },
            when {
                dropsPerSecond == null -> null
                dropsPerSecond == 0.0 -> "smooth"
                else -> "%.1f drops/s".format(dropsPerSecond)
            },
            decoder.ifEmpty { null }?.let { "codec $it" },
            drmLevel.ifEmpty { null }?.let { "DRM $it" },
            drmWarning,
            driftMs?.let { "sync %+.1fs".format(it / 1000f) },
            if (wallClockMs() == null && state == "Playing") "no stream clock" else null,
        ).joinToString(" · ")
    }

    /** Debug-only verified clear fixture. Reuse the normal Media3 owner,
     * allocator, archive DataSource, codec callbacks and presentation. No
     * synthetic audio/DRM success and no change to authorized source setup. */
    internal fun installOfflinePlanJArchive(session:HevcArchiveVodSession, allowLocalFixture:Boolean = false){
        check(BuildConfig.DEBUG && (offlineHudProof || allowLocalFixture &&
            android.net.Uri.parse(sourceStream.url).scheme == "file") &&
            sourceStream.licenseUrl==null&&player.mediaItemCount==0&&archiveVodSession==null)
        check(sourceStream.profileLabel in session.sourceLabels&&session.audioUri==null&&session.audioUris.isEmpty())
        val candidateAtlas = archiveAtlasDescriptor(session)
        archiveVodSession=session
        outputCadence.composedSingle=session.sourceLabels.size>1
        parkedForArchive=false
        videoSuppressedByProtectedComposition=false
        videoOn=true
        firstFrameRendered=false
        player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,false).setMinVideoSize(0,0).setMaxVideoSize(Int.MAX_VALUE,Int.MAX_VALUE)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).setTrackTypeDisabled(C.TRACK_TYPE_TEXT,true).build()
        archiveForwardBuffers.bindProduction(session.bufferProduction)
        val video=sourceAllocations.source(DashMediaSource.Factory(session.dataSourceFactory())
            .createMediaSource(MediaItem.Builder().setUri(HevcArchiveVodSession.MANIFEST_URI)
                .setMediaId(session.codecFormatId).build()),Media3SourceAllocationLedger.Kind.ARCHIVE_VIDEO)
        sceneCodecCorrelation.atlasFence.install(candidateAtlas)
        player.setMediaSource(video)
        player.playWhenReady=true
        player.prepare()
        installedComposedSource=video
        updateMemoryOwner()
        installedArchiveAtlas = candidateAtlas
    }

    internal fun publishOfflineHudProofVisual(statusText: String, errorText: String? = null, waiting: Boolean = false) {
        check(BuildConfig.DEBUG && offlineHudProof && player.mediaItemCount == 0)
        status = statusText; problem = errorText; buffering = waiting
    }

    internal fun beginTerminalStop() {
        val current = playerOrNull ?: return
        if (memoryOwnerRetired || terminalPlayerReleased || current.isReleased || archiveVodSession != null ||
            protectedLiveDashSource != null || avcLease != null || sourceStream.licenseUrl != null ||
            hasLoadedDrmKeys || current.playbackState == Player.STATE_IDLE) return
        current.stop()
    }

    fun release() {
        // The owner is terminal; repeated stop/remove/dispose must not release
        // Media3 (and its DRM session manager) a second time.
        if (!releaseGate.beginRelease()) {
            check(playerReleaseConfirmed){"Previous player release was not confirmed"}
            return
        }
        try {
            releaseOwnedResources()
        } finally {
            // A later source/observer failure must not strand a confirmed
            // decoder owner, nor disguise a failed player release as success.
            if (playerReleaseConfirmed) onTerminalRelease?.invoke(this)
        }
    }

    private fun releaseOwnedResources() {
        avcLease = null
        pausedRollbackUid = null
        if (isDescriptorOnly) {
            initializePlayer = null
            deferredClearOrdinarySource = false
            memoryOwnerRetired = true
            playerReleaseConfirmed = true
            try {
                sceneCodecCorrelation.shutdown()
            } finally {
                // Construction may have failed before ownership transferred.
                if (::sourceTrackSelector.isInitialized) sourceTrackSelector.release()
            }
            try { retireMediaObserver?.invoke() } catch (error: Exception) {
                Log.w("PitwallPlayback", "RELEASE_MEDIA_OBSERVER_FAILED type=${error.javaClass.simpleName}")
            }
            return
        }
        // A finite replay cache observer is auxiliary to the decoder.
        // An observer exception must not strand the actual player behind
        // the terminal release gate.
        try{retireMediaObserver?.invoke()}catch(error:Exception){
            Log.w("PitwallPlayback","RELEASE_MEDIA_OBSERVER_FAILED type=${error.javaClass.simpleName}")
        }
        archiveForwardBuffers.unbindProduction()
        archiveBufferSourceToken = null
        archiveBufferScheduler = null
        memoryOwnerRetired = true
        steadyFreeTrim.reset()
        memoryLoads.clearPending()
        outputCadence.composedSingle = false
        outputDisplayOwner = null
        outputCadence.activeDisplayId = -1
        val terminalSurface = sceneCodecCorrelation.takeTerminalOutput() as? android.view.Surface
        sceneCodecCorrelation.atlasFence.install(null)
        val archive = archiveVodSession
        installedComposedSource=null
        restoredArchiveOwner=null
        archiveVodSession = null
        archiveSelectedAudioUri = null
        archiveAudioChildren = emptyList()
        archiveCaptionChildren = emptyMap()
        archiveProgrammeLabel = null
        archiveCaptionSelected = false
        val protectedSource = protectedLiveDashSource
        protectedLiveDashSource = null
        // Clearing a codec surface immediately before release can move every
        // slot to a placeholder only to retire it a second time. On terminal
        // clear replay release, Media3 can disconnect directly. The GL consumer
        // remains attached until this application-looper call returns.
        val directTerminal = terminalSurface != null && archive?.adaptiveVideoEligible==true &&
            protectedSource==null && !player.isReleased
        // Media3 owns the codec producer and DRM session. Close it before
        // zeroing/releasing the DataSource's backing CMAF buffers. Closing the
        // source first raced in-flight Media3 reads and codec handoff during
        // rapid seeks / transitions. The finally chain still closes every
        // owned source even if a platform player release fails.
        var playerReleased = false
        try {
            try {
                directView = null
                // Disconnect Media3 while the GL consumer still owns the surface.
                // GL alone releases its Surface and SurfaceTexture. A late view
                // disposal skips the already released player.
                if (terminalSurface != null && !directTerminal && !player.isReleased) {
                    try {
                        player.clearVideoSurface(terminalSurface)
                        if (DiagnosticLogs.recording) Log.i("PitwallPlayback","SCENE_TERMINAL_DETACH surfaceId=${System.identityHashCode(terminalSurface)}")
                    } catch (error:Exception) {
                        Log.w("PitwallPlayback","SCENE_TERMINAL_DETACH_FAILED type=${error.javaClass.simpleName}")
                    }
                }
                try {
                    registeredVideoMetadata?.let { player.clearVideoFrameMetadataListener(it) }
                } finally {
                    registeredVideoMetadata = null
                    try { directLifecycle.close() } finally { directPresentation.close() }
                }
            } finally {
                val started = System.nanoTime()
                archiveRenderer.terminal = directTerminal
                if (directTerminal && DiagnosticLogs.recording) Log.i("PitwallPlayback",
                    "SCENE_TERMINAL_BEGIN surfaceId=${System.identityHashCode(terminalSurface)} " +
                        "playerId=${System.identityHashCode(player)} mode=DIRECT")
                player.releaseWithCodecConfirmation()
                playerReleased = true
                playerReleaseConfirmed=true
                if (!directTerminal && DiagnosticLogs.recording)
                    Log.i("PitwallPlayback", "TERMINAL_OWNER_RELEASE feed=$diagnosticId elapsedUs=${(System.nanoTime()-started)/1000L}")
                if (directTerminal && DiagnosticLogs.recording) Log.i("PitwallPlayback",
                    "SCENE_TERMINAL_RELEASE surfaceId=${System.identityHashCode(terminalSurface)} " +
                        "playerId=${System.identityHashCode(player)} mode=DIRECT elapsedUs=${(System.nanoTime()-started)/1000L}")
            }
        } finally {
            try {
                try { directSourcePreload?.close() } finally {
                    directSourcePreload = null
                    Media3MemoryOwners.retire(playbackAllocator, playerReleased)
                }
            } finally {
                try {
                    if (playerReleased && directTerminal) archive?.retireAfterPlayerRelease()
                    else archive?.close()
                } finally { protectedSource?.release() }
            }
        }
    }

    /**
     * What a playback error means for the viewer. F1 refusing the licence or the stream is almost
     * always the account's plan not covering it; anything else gets F1's own error name.
     */
    private fun explain(e: PlaybackException): String {
        val code = generateSequence(e as Throwable) { it.cause }
            .firstNotNullOfOrNull { it as? HttpDataSource.InvalidResponseCodeException }?.responseCode
        val refused = code == 401 || code == 403 ||
            e.errorCode in PlaybackException.ERROR_CODE_DRM_UNSPECIFIED..PlaybackException.ERROR_CODE_DRM_LICENSE_EXPIRED
        return if (refused) "F1 TV won't play this on your account. Its plan may not include this session."
        else "This feed stopped: ${e.errorCodeName.removePrefix("ERROR_CODE_").lowercase().replace('_', ' ')}."
    }

    private fun describe(e: PlaybackException): String {
        val chain = generateSequence(e as Throwable) { it.cause }.toList()
        chain.firstNotNullOfOrNull { it as? HttpDataSource.InvalidResponseCodeException }?.let {
            return "HTTP ${it.responseCode} from ${it.dataSpec.uri.host}"
        }
        val root = chain.last()
        // Network/DRM exceptions can include F1 token-bearing URLs and headers.
        // This text reaches Compose status, app logs and user-exported diagnostics.
        return DiagnosticRedaction.redact(
            "${root.javaClass.simpleName}: ${root.message}"
        ).take(220)
    }

    companion object {
        private const val PROTECTED_COMPOSED_MANIFEST_URI =
            "https://grandvisor.invalid/protected-grid/manifest.mpd"

        /** How long a new feed has been taking to start playing (ms), learned as feeds start. */
        @Volatile var typicalStartMs = 2_000L
        /** How long the streams' video chunks run (ms), learned from loading; 0 until known. */
        @Volatile var chunkMs = 0L
    }
}
