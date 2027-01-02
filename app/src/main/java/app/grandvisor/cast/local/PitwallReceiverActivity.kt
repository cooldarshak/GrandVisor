package app.grandvisor.cast.local

import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Format
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.Timeline
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import app.grandvisor.releaseWithCodecConfirmation
import app.grandvisor.PitwallPlayerMemoryPolicy
import app.grandvisor.GrandVisorWordmark
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.ui.PlayerView
import app.grandvisor.*
import app.grandvisor.R
import app.grandvisor.cast.CastSceneProtocol
import app.grandvisor.cast.NativeCastFeedLimit
import app.grandvisor.cast.CastTimingProtocol
import app.grandvisor.cast.CastTimingReceiver
import app.grandvisor.cast.CastTimingLayer
import app.grandvisor.scene.SceneCodecTimestampCorrelation
import app.grandvisor.scene.InstalledAtlasDescriptor
import app.grandvisor.scene.SingleDecoderSceneView
import app.grandvisor.scene.ProtectedDecoderSceneView
import app.grandvisor.scene.VideoScene
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject

private const val MAX_RELAY_MANIFEST_BYTES = 2 * 1024 * 1024
private const val REPLACEMENT_PICTURE_DEADLINE_MS = 8_000L
private const val REPLACEMENT_NEAR_CUT_MS = 350L
private const val EARLY_REPLAY_MANIFEST_BYTES = 256 * 1024
private val NATIVE_REPLAY_REPRESENTATION = Regex("cast-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}-video")

/** An opt-in foreground TV receiver. Exactly one ExoPlayer/video renderer, irrespective of windows. */
class PitwallReceiverActivity : ComponentActivity() {
    private var status by mutableStateOf("Starting local receiver…")
    private var receiverName by mutableStateOf("GrandVisor TV ${Build.MODEL}")
    private var senderName by mutableStateOf("Phone")
    private var pending by mutableStateOf<JSONObject?>(null)
    private var scene by mutableStateOf<VideoScene?>(null)
    // Captured only on a renderer submission, never on PLAY or SCENE.
    private var pairedDraw: Pair<VideoScene, String>? = null
    private var installedScene: VideoScene? = null
    private data class PendingLayout(val model:VideoScene, val receipt:RetainedLayoutSubmission,
                                     val observation:RetainedEditWindow)
    private var retainedLayoutRevision = 0L
    private var pendingRetainedLayout: PendingLayout? = null
    private var active by mutableStateOf(false)
    private var generation by mutableIntStateOf(0)
    private var player: ExoPlayer? by mutableStateOf(null)
    private var overtakePlaying by mutableStateOf(false)
    private var receiverTrackSelector: androidx.media3.exoplayer.trackselection.DefaultTrackSelector? = null
    // Context is not attached during Activity field initialization.
    // Restore per-TV caption preferences only after super.onCreate().
    private var captionsOn by mutableStateOf(false)
    private var captionLanguage = CaptionPolicy.AUTO
    private lateinit var captionSettings: Settings
    private val captionAppearance get() = captionSettings.captionAppearance
    private var receiverCaptionTrackCount by mutableIntStateOf(0)
    private var receiverCaptionTracks by mutableStateOf<List<CaptionTrackOption>>(emptyList())
    private var captionOwnerControl = false
    private var receiverControlsFocused by mutableStateOf(false)
    private var captionSettingsMenu by mutableStateOf(false)
    private var pendingNativeAudio: Int? = null
    private var submittedNativeAudio: Int? = null
    private var confirmedNativeAudio: Int? = null
    private var nativeProgrammeAudio = false
    private var receiverCaptionReady by mutableStateOf(false)
    private val directFit = TileFit()
    private var deferredDirectQualityLoad: String? = null
    private var directQuality = VideoQuality.AUTO
    private var directQualityOffers = org.json.JSONArray()
    private var directActualInput: Pair<Int, Int>? = null

    private fun isBakedPlayback() = playData?.optJSONObject("metadata")?.optJSONObject("custom")?.optBoolean("pitwallBaked") == true

    private fun requestReceiverCaptions(enabled: Boolean, language: String) {
        if (isBakedPlayback()) {
            if (!captionOwnerControl || playbackId().isEmpty()) {
                status = "Change baked captions on the phone."
                return
            }
            connection?.send(FcastProtocol.UI_CONTROL, CaptionControlProtocol.forLoad(enabled, language, playbackId(), captionAppearance))
            return // Wait for the actual phone renderer's acknowledged preference.
        }
        setReceiverCaptions(enabled, language)
        if (captionOwnerControl && playbackId().isNotEmpty())
            connection?.send(FcastProtocol.UI_CONTROL, CaptionControlProtocol.forLoad(enabled, language, playbackId(), captionAppearance))
    }
    private fun saveReceiverCaptionAppearance() {
        captionSettings.saveCaptionAppearance()
        if (captionOwnerControl && playbackId().isNotEmpty()) {
            connection?.send(FcastProtocol.UI_CONTROL,
                CaptionControlProtocol.forLoad(captionsOn, captionLanguage, playbackId(), captionAppearance))
        }
    }

    private fun setReceiverCaptions(enabled: Boolean, language: String) {
        captionsOn = enabled
        captionLanguage = CaptionPolicy.normalizeLanguage(language)
        captionSettings.apply {
            updateSubtitles(enabled)
            updateCaptionLanguage(captionLanguage)
        }
        player?.let { updateReceiverCaptions(it, it.currentTracks) }
        Log.i("PitwallReceiver", "CC_STATE enabled=$enabled language=$captionLanguage offered=$receiverCaptionTrackCount")
    }
    private fun updateReceiverCaptions(current: ExoPlayer, tracks: androidx.media3.common.Tracks) {
        val programme = confirmedNativeAudio.takeIf { pendingNativeAudio == null }
        val candidates = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
            (0 until group.length).filter { index ->
                group.isTrackSupported(index) && (!nativeProgrammeAudio ||
                    programme != null && CaptionPolicy.castProgramme(group.getTrackFormat(index).id) == programme)
            }.map { group to it }
        }
        val formats = candidates.map { (group, index) -> group.getTrackFormat(index) }
        receiverCaptionTracks = if (isBakedPlayback()) emptyList()
            else CaptionPolicy.tracks(formats.map { it.language to it.label })
        receiverCaptionTrackCount = receiverCaptionTracks.size
        val preference = if (captionsOn && !isBakedPlayback()) CaptionPolicy.preferredIndex(
            captionLanguage, "en", formats.map { it.language },
            formats.map { it.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0 },
        ) else null
        val selected = preference?.let(candidates::get)
        receiverCaptionReady = selected?.let { (group, index) -> group.isTrackSelected(index) } == true
        val previous = current.trackSelectionParameters
        val updated = previous.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, selected == null)
            .apply {
                selected?.let { (group, index) ->
                    setOverrideForType(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, index))
                }
            }.build()
        if (updated != previous) current.trackSelectionParameters = updated
    }

    private var sceneView: SingleDecoderSceneView? = null
    private var protectedSceneView: ProtectedDecoderSceneView? = null
    private var sceneCodecCorrelation: SceneCodecTimestampCorrelation? = null
    private var receiverCadence: AdaptivePlaybackCadenceObserver? = null
    private var receiverDisplayOwner: Any? = null

    private fun setReceiverOutputDisplay(owner: Any, displayId: Int?) {
        if (displayId == null) {
            if (receiverDisplayOwner !== owner) return
            receiverDisplayOwner = null
            receiverCadence?.activeDisplayId = -1
        } else {
            receiverDisplayOwner = owner
            receiverCadence?.activeDisplayId = displayId
        }
    }
    private var widevine: ReceiverWidevine? = null
    private var activeReceiverAllocator: DefaultAllocator? = null
    private var receiverMemorySnapshot: (() -> Unit)? = null
    private var secureOutput by mutableStateOf(false)
    private var loadingJob: kotlinx.coroutines.Job? = null
    private var loadEpoch = 0L
    private var loadingRequested = false
    // LOAD may be pending TV-owned subscription authorization. Keep its
    // metadata separate from the old player and never acknowledge old frames
    // under the incoming playback ID.
    private var pendingAuthorization: PendingReceiverLoad? = null
    private var pendingReplayPositionMs by mutableStateOf<Long?>(null)
    private var samePlayerReplayLoad: String? = null
    private var continuationExpectedVideo: Format? = null
    private var samePlayerPreviousAuthorization: ReceiverWidevine? = null
    private data class QualityResizeBaseline(
        val decoderSerial: Long, val underruns: Long, val trackEvents: Long, val sinkErrors: Long,
        val pcm: JSONObject,
    )
    private class ReceiverContinuationRollback(
        val rejectedLoad: String, val previousBody: JSONObject, val priorScene: VideoScene, val positionMs: Long,
        val clockEpoch: Long, val layoutRevision: Long, val previousFormat: Format, val programmeIndex: Int?,
        val owner: ExoPlayer, val connection: FcastConnection, val grant: ReceiverWidevine?,
        val network: DefaultNetworkEpochReducer.Snapshot,
        val resizeBaseline: QualityResizeBaseline?,
    ) {
        val previousLoad: String get() = previousBody.getJSONObject("metadata").getJSONObject("custom").getString("playbackId")
        var returning = false
    }
    private var continuationRollback: ReceiverContinuationRollback? = null
    private var continuationRecoveryJob: Job? = null
    private var continuationPictureWatch: Job? = null
    private data class MovingPreparedReplay(val targetMs: Long, val startMs: Long, val windowStartUs: Long)
    private var movingPreparedReplay: MovingPreparedReplay? = null
    private data class QueuedReplayCut(
        val request: PendingReceiverLoad, val body: JSONObject, val continuation: ReplayContinuation,
        val originalItem: MediaItem, val rollback: ReceiverContinuationRollback,
        val candidateSource: ReceiverProgrammeWindows.Source, val incumbentCut: ReceiverProgrammeWindows.Cut,
        val cut: ReceiverReplayWindow.AlignedCut, val candidatePeriodStartUs: Long,
        val candidateOriginUs: Long, val expectedAudio: Format,
        val decoderSerial: Long, val startedMs: Long,
    )
    private var queuedReplayCut: QueuedReplayCut? = null
    private var queuedReplayWatch: Job? = null
    private var receiverProgrammeSource: ReceiverProgrammeWindows.Source? = null
    private var samePlayerDecoderSerial = 0L
    private var samePlayerReplayStartedMs = 0L
    private var receiverProgrammeTrace: ProgrammeSinkTrace? = null
    private val receiverVideoReads = linkedMapOf<String, ReceiverVideoRead>()
    private data class IndexedVideoRead(val load: String, val period: Any, val startMs: Long,
                                        val endMs: Long, val resource: String)
    private val indexedVideoReads = ArrayDeque<IndexedVideoRead>()

    private var continuationAudioBaseline: JSONObject? = null
    private var videoDecoderSerial = 0L
    private var programmeUnderruns = 0L
    private var programmeTrackEvents = 0L
    private var programmeSinkErrors = 0L
    private var receiverDecoderName: String? = null
    private var receiverSourceAllocations: Media3SourceAllocationLedger? = null
    private var unretiredTimelineOwner: ExoPlayer? = null
    private var replayStartup: ReceiverReplayStartup? = null
    private var replayStartupExpiry: Job? = null
    private var optionalReplayWarmup: Job? = null
    private class EarlyReplayPreparation(
        val key: PairedPreparationKey,
        val owner: FcastConnection,
        val incumbent: ExoPlayer,
        val grant: ReceiverWidevine?,
        val epoch: Long,
        val clockEpoch: Long,
        val network: DefaultNetworkEpochReducer.Snapshot,
        val startedMs: Long,
        progressiveScope: kotlinx.coroutines.CoroutineScope?,
    ) : AutoCloseable {
        val cache = ReceiverReplayStartup(progressiveScope, loadId = key.playbackId)
        val manifest = ReceiverManifestSignal()
        var cutResources: ReceiverReplayStartup.CutResources? = null
        var worker: Job? = null
        var expiry: Job? = null

        override fun close() {
            expiry?.cancel()
            worker?.cancel()
            cache.close()
            manifest.finish()
        }
    }
    private var earlyReplayPreparation: EarlyReplayPreparation? = null
    private var outputHandoffMuteTicket: String? = null
    private var outputHandoffVolumeTicket: String? = null
    private data class HandoffAlignment(val loadId: String, val ticket: String, val beforeSeekGeneration: Long,
                                        val beforeClockEpoch: Long, val requestedAtMs: Long, val direct: Boolean)
    private var pendingHandoffAlignment: HandoffAlignment? = null
    private data class DirectHandoffFrame(val revision: Long, val surfaceGeneration: Long, val renderedAtMs: Long, val clockEpoch: Long)
    private var directHandoffFrame: DirectHandoffFrame? = null
    private data class RetainedLoadRollback(val owner:ExoPlayer,val playing:Boolean,
                                            var entitlementUntouched:Boolean=true,
                                            var checkingReplacement:Boolean=false)
    private var retainedLoadRollback:RetainedLoadRollback?=null
    private var receiverRetirementUnverified = false
    private var desiredPlaying = true
    private var desiredSpeed by mutableFloatStateOf(1f)
    private var desiredVolume = 1f
    private var standardView: PlayerView? = null
    private var standardOwner: DirectPresentationOwner<PlayerView>? = null
    private val standardLifecycle = DirectSurfaceLifecycle()
    private var bakedSurfaceProbe: BakedSurfaceProbe? = null
    private var bakedSurfaceRevision = 0L

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun attachStandard(current: ExoPlayer, view: PlayerView) {
        if (player !== current) return
        val owner = standardOwner ?: return
        if (owner.owns(view)) return
        try {
            owner.attach(view)
            if (!owner.owns(view)) return
            standardLifecycle.attach(view)
            standardView = view
            setReceiverOutputDisplay(view, view.display?.displayId)
        } catch (error: Exception) {
            // Fail on the current playback only; a delayed UI callback must
            // never stop a replacement receiver session.
            if (player === current) fail("TV direct video surface could not be attached safely")
        }
    }

    private fun detachStandard(current: ExoPlayer, view: PlayerView) {
        if (player !== current || standardOwner?.owns(view) != true) return
        bakedSurfaceProbe?.cancel()
        standardView = null
        try {
            try { standardLifecycle.close() } finally {
                try { setReceiverOutputDisplay(view, null) } finally { standardOwner?.detach(view) }
            }
        } catch (error: Exception) {
            if (player === current) fail("TV direct video surface could not be detached safely")
        }
    }

    private fun checkStandardTarget() {
        val current = player ?: return
        val view = standardView ?: return
        val owner = standardOwner ?: return
        if (!owner.owns(view)) return
        val eligible = standardLifecycle.surface != null && current.playWhenReady &&
            current.playbackState == Player.STATE_READY &&
            current.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
        when (standardLifecycle.recovery.observe(android.os.SystemClock.elapsedRealtime(), eligible)) {
            DirectSurfaceRecovery.Action.NONE -> Unit
            DirectSurfaceRecovery.Action.REBIND -> {
                // Rebind the same secure/clear target on the same player. No
                // seek, second codec, new DRM session, or quality change.
                try {
                    bakedSurfaceProbe?.cancel()
                    standardLifecycle.rebindStarted()
                    owner.detach(view)
                    owner.attach(view)
                    Log.w("PitwallReceiver", "DIRECT_SURFACE_REBIND generation=$generation")
                } catch (error: Exception) {
                    fail("TV direct video surface could not be rebound safely")
                }
            }
            DirectSurfaceRecovery.Action.FAILED -> fail("TV direct video surface did not render after rebind")
        }
    }
    private val httpDelegate = lazy { OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build() }
    private val receiverHttp by httpDelegate
    private var server: ServerSocket? = null
    private var advertisement: PitwallAdvertisement? = null
    private var connection: FcastConnection? = null
    private var pairingCode by mutableStateOf<String?>(null)
    private var televisionSelectionCode by mutableStateOf<String?>(null)
    private var pairingTimeout: kotlinx.coroutines.Job? = null
    private var pendingManualInitial: JSONObject? = null
    private val timingState = CastTimingReceiver()
    private var timingPeer = false
    private var timingReported = false
    private var handoffTimingDrawnEpoch = -1L
    private var lastTimingHealthAtMs = -1L
    private var approved = false
    private var versionReceived = false
    private var pitwallPeer = false
    private var playData: JSONObject? = null
    private var renderingReported = false
    private var picturePresented = false
    private var destroyed = false
    private var listeningJob: kotlinx.coroutines.Job? = null
    private var decoderCount = 0
    private var controlsVisible by mutableStateOf(true)
    private var controlsJob: kotlinx.coroutines.Job? = null

    private var frameDiagnostics: app.grandvisor.WindowFrameDiagnostics? = null
    private val timingSaturation = app.grandvisor.cast.CastTimingSaturationTracker()
    private val receiverClockProbeGate = ReceiverClockProbeGate()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app.grandvisor.VideoThermalBudget.loadPreference(this)
        captionSettings = Settings(this)
        captionsOn = captionSettings.subtitles
        captionLanguage = captionSettings.captionLanguage
        DiagnosticLogs.startIfEnabled(applicationContext)
        if (DiagnosticLogs.isEnabled(applicationContext)) {
            frameDiagnostics = app.grandvisor.WindowFrameDiagnostics(window, role = "receiver")
        }
        CrashReports.install(applicationContext)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { AppTheme(captionSettings.appearance, captionSettings.style) { ReceiverScreen() } }
        lifecycleScope.launch {
            while (true) {
                delay(1_000)
                frameDiagnostics?.playbackSample(if (active) scene?.windows?.size ?: 1 else 0,
                    player?.playWhenReady == true, renderingReported, timingState.frame?.map != null, null)
                if (versionReceived) connection?.send(FcastProtocol.PING)
                if (approved) sendPlayback()
                if (active) checkStandardTarget()
                if (approved && timingPeer && active) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val motionFrame = timingState.frame
                    val videoPositionMs = displayedControllerPosition()
                    val coverage = motionFrame?.let { frame ->
                        app.grandvisor.cast.CastMapCoverage.coverage(frame.positionMs, videoPositionMs,
                            frame.cars.minOfOrNull { it.later.size + 1 } ?: 0)
                    }
                    timingSaturation.observe(playbackId(), timingState.clockEpoch, now,
                        player?.isPlaying == true, motionFrame?.let { it.map != null },
                        coverage?.let { if (it.headroomMs == 0L) null else it.expired || it.startsAhead })
                    if (lastTimingHealthAtMs < 0L || now - lastTimingHealthAtMs >= 5_000L) {
                        val h = timingState.health(now)
                        val mapClockDeltaMs = motionFrame?.let { videoPositionMs - it.positionMs } ?: Long.MIN_VALUE
                        val saturation = timingSaturation.snapshot()
                        val mapFutureHeadroomMs = coverage?.headroomMs ?: 0L
                        val mapPredictionSaturated = coverage?.expired == true
                        val mapStartsAhead = coverage?.startsAhead == true
                        Log.i("PitwallReceiver", "TIMING_RX_HEALTH " +
                            "frames=${h.framesAccepted} tables=${h.tablesAccepted} " +
                            "rejected=${h.framesRejected} tableMismatch=${h.tableVersionRejects} " +
                            "epochMismatch=${h.clockEpochRejects} geometryMismatch=${h.geometryRejects} " +
                            "staleSequence=${h.sequenceRejects} recoveredTableAhead=${h.aheadTableFramesRecovered} " +
                            "frameAgeMs=${h.lastFrameAgeMs} tableAgeMs=${h.lastTableAgeMs} " +
                            "epoch=${h.clockEpoch} mapClockDeltaMs=${if (motionFrame == null) -1L else mapClockDeltaMs} " +
                            "mapFutureHeadroomMs=$mapFutureHeadroomMs mapPredictionSaturated=$mapPredictionSaturated mapStartsAhead=$mapStartsAhead " +
                            "coverageMeasured=${saturation.measured} coverageMissing=${saturation.missing} " +
                            "coverageSaturated=${saturation.saturated} coverageLongestMs=${saturation.longestMs} coverageEpisodes=${saturation.sustainedEpisodes}")
                        // Optional diagnostic subtype within the already negotiated timing
                        // channel. Older senders ignore it, and no media/DRM wire format changes.
                        connection?.send(FcastProtocol.TIMING, JSONObject()
                            .put("kind", "health").put("playbackId", playbackId())
                            .put("frames", h.framesAccepted).put("tables", h.tablesAccepted)
                            .put("rejected", h.framesRejected)
                            .put("tableMismatch", h.tableVersionRejects)
                            .put("recoveredTableAhead", h.aheadTableFramesRecovered)
                            .put("epochMismatch", h.clockEpochRejects)
                            .put("frameAgeMs", h.lastFrameAgeMs)
                            .put("tableAgeMs", h.lastTableAgeMs).put("epoch", h.clockEpoch)
                            .put("mapClockDeltaMs", if (motionFrame == null) -1L else mapClockDeltaMs)
                            .put("mapFutureHeadroomMs", mapFutureHeadroomMs)
                            .put("mapPredictionSaturated", mapPredictionSaturated)
                            .put("mapStartsAhead", mapStartsAhead)
                            .put("coverageMeasured", saturation.measured).put("coverageMissing", saturation.missing)
                            .put("coverageSaturated", saturation.saturated).put("coverageLongestMs", saturation.longestMs)
                            .put("coverageEpisodes", saturation.sustainedEpisodes))
                        lastTimingHealthAtMs = now
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (listeningJob?.isActive != true) startListening()
    }
    private fun startListening() {
        listeningJob = lifecycleScope.launch(Dispatchers.IO) {
            var ownedSocket: ServerSocket? = null
            try {
                val identity = PitwallTls.identity()
                val listening = try { PitwallTls.controlServer(identity, FcastProtocol.PORT) }
                    catch (_: java.io.IOException) { PitwallTls.controlServer(identity, 0) }
                ownedSocket = listening
                withContext(Dispatchers.Main) {
                    if (destroyed) { listening.close(); return@withContext }
                    server = listening
                    televisionSelectionCode = PitwallPairingCode.televisionIdentity(identity.certificate.encoded)
                    advertisement = PitwallAdvertisement(this@PitwallReceiverActivity, listening.localPort, receiverName) { name, ok ->
                        if (ok) { receiverName = name; if (!active) status = "Ready. Choose this TV from Cast on your phone." }
                        else status = name
                    }
                }
                while (!listening.isClosed) {
                    val socket = listening.accept()
                    var delivered = false
                    try {
                        if (socket.inetAddress.isSiteLocalAddress || socket.inetAddress.isLinkLocalAddress) {
                            val secured = PitwallTls.accept(identity, socket)
                            withContext(Dispatchers.Main) { accept(secured); delivered = true }
                        }
                    } catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        Log.w("PitwallReceiver", "TLS_HANDSHAKE_REJECTED type=${failure.javaClass.simpleName}")
                    } finally { if (!delivered) runCatching { socket.close() } }
                }
            } catch (error: Exception) {
                withContext(Dispatchers.Main) { if (!destroyed && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) status = "Receiver stopped: ${error.javaClass.simpleName}. Reopen to retry." }
            } finally { runCatching { ownedSocket?.close() } }
        }
    }

    private fun accept(secured: PitwallTls.Provisional) {
        val socket = secured.socket
        if (destroyed || connection != null || !(socket.inetAddress.isSiteLocalAddress || socket.inetAddress.isLinkLocalAddress)) {
            socket.close(); return
        }
        approved = false; versionReceived = false; pitwallPeer = false; captionOwnerControl = false; timingPeer = false; senderName = "Phone"
        pendingManualInitial = null
        lateinit var next: FcastConnection
        next = FcastConnection(lifecycleScope, socket, { packet ->
            if (connection === next) handle(packet)
        }, { reason ->
            if (connection === next) {
                connection = null; pending = null; approved = false; versionReceived = false
                pairingCode = null; pairingTimeout?.cancel(); pairingTimeout = null
                pendingManualInitial = null
                stopPlayback()
                status = "Phone disconnected. Ready for another connection."
                Log.i("PitwallReceiver", "CONNECTION_CLOSED reason=$reason")
            }
        }, secureSession = secured.session)
        connection = next
        if (PitwallRememberedPeers.contains(this, secured.session.trustKey)) {
            startApprovedConnection(next)
            // Display the code without prompting, in case the phone forgot us.
            status = "Remembered phone. Code: ${secured.session.code}"
            return
        }
        requestPairingConfirmation(next, secured.session.code)
    }

    private fun requestPairingConfirmation(next: FcastConnection, code: String) {
        pairingCode = code
        status = "Compare the pairing code on your phone."
        pairingTimeout?.cancel()
        pairingTimeout = lifecycleScope.launch {
            delay(90_000)
            if (connection === next && pairingCode != null) {
                pairingCode = null
                next.close()
            }
        }
    }

    // Persist deliberate disconnect across receiver activity recreation.
    private fun disconnectPhone() {
        val owner = connection ?: return
        owner.secureSession?.trustKey?.let { PitwallRememberedPeers.requireManualReconnect(this, it) }
        if (!approved) { owner.close(); return }
        approved = false
        stopPlayback()
        // Tell an updated phone not to retry a deliberate local disconnect.
        owner.send(FcastProtocol.ERROR, JSONObject().put("code", "USER_DISCONNECT")
            .put("message", "The TV ended the connection."))
        lifecycleScope.launch {
            delay(250)
            if (connection === owner) owner.close()
        }
    }

    private fun confirmPairing(matches: Boolean) {
        val next = connection ?: return
        if (pairingCode == null) return
        pairingCode = null
        pairingTimeout?.cancel(); pairingTimeout = null
        val initial = pendingManualInitial
        pendingManualInitial = null
        if (!matches) { next.close(); return }
        if (initial != null) {
            // A legacy remembered sender has no authenticated retry marker.
            // Physical confirmation is required after a deliberate disconnect,
            // before advertising receiver readiness or accepting any playback.
            PitwallRememberedPeers.allowManualReconnect(this, requireNotNull(next.secureSession).trustKey)
            approved = true
            acceptInitial(next, initial)
            sendReceiverInitial(next)
        } else startApprovedConnection(next)
    }

    private fun startApprovedConnection(next: FcastConnection) {
        check(connection === next && next.secureSession != null)
        approved = true
        next.start(handshakeTimeoutMs = 100_000)
        next.send(FcastProtocol.VERSION, JSONObject().put("version", 3))
        status = "Paired securely. Waiting for playback request…"
    }

    private fun sendReceiverInitial(owner: FcastConnection) {
        owner.send(FcastProtocol.INITIAL, JSONObject().put("displayName", receiverName)
            .put("appName", "GrandVisor TV").put("appVersion", BuildConfig.VERSION_NAME).put("pitwallScene", 1).put("pitwallOverlays", 1)
            .put("pitwallRetainedLayout", 1).put("pitwallRetainedLoadCancel", 1)
            .put("pitwallRetainedLayoutReceipt", 1)
            .put("pitwallBakedSurfaceReceipt", 1)
            .put("pitwallNativeLiveContinuation", 1)
            .put("pitwallReservedProgrammeStartup", 2)
            .put("pitwallQualityRecovery", 1)
            .put("pitwallQualityResize", 1)
            .put("pitwallNativeDirectorPreparation", 1)
            .put(FcastProtocol.REPLAY_PREPARATION_CAPABILITY, 1)
            .put("pitwallNativeAtlasLimit", NativeCastFeedLimit.CURRENT)
            .put("pitwallOutputHandoffMute", 1)
            .put("pitwallOutputHandoffAlign", 1)
            .put("pitwallHandoffTiming", 1)
            .put("pitwallHandoffNative", 1)
            .put("pitwallHandoffBaked", 1)
            .put("pitwallWidevine", 1).put("pitwallDirect", 1).put("pitwallCaptions", 1).put("pitwallCaptionOwnerControl", 1)
            .put("pitwallMapPredictionSteps", CastTimingProtocol.MAX_PREDICTION_STEPS).put("pitwallOvertakes",1)
            .put("pitwallCaptionTrackMetadata", 1).put("pitwallDirectQuality", 1).put("pitwallRememberedPeers", 1))
    }

    private fun acceptInitial(owner: FcastConnection, body: JSONObject) {
        check(connection === owner && approved && versionReceived && !pitwallPeer)
        owner.handshakeComplete()
        senderName = body.optString("displayName").take(80).ifBlank { "Phone" }
        pitwallPeer = body.optInt("pitwallScene") == 1
        timingPeer = body.optInt("pitwallOverlays") == 1
        captionOwnerControl = body.optInt("pitwallCaptionOwnerControl") == 1
        if (body.optInt("pitwallRememberedPeers") == 1) {
            owner.secureSession?.let { PitwallRememberedPeers.remember(this, it.trustKey) }
        }
        status = "Paired securely. Waiting for playback request…"
    }

    private suspend fun handle(packet: FcastProtocol.Packet) {
        val body = packet.body
        try {
            when (packet.opcode) {
                FcastProtocol.VERSION -> {
                    require(!versionReceived) { "Duplicate FCast handshake" }
                    require(body != null && body.getInt("version") >= 2) { "FCast version 2 or 3 is required" }
                    versionReceived = true
                    val owner = requireNotNull(connection)
                    if (!PitwallRememberedPeers.requiresManualReconnect(this, requireNotNull(owner.secureSession).trustKey))
                        sendReceiverInitial(owner)
                }
                FcastProtocol.PING -> connection?.send(FcastProtocol.PONG)
                FcastProtocol.PONG -> Unit
                FcastProtocol.INITIAL -> {
                    require(approved && versionReceived && !pitwallPeer && body?.optInt("pitwallScene") == 1)
                    val owner = requireNotNull(connection)
                    val peer = requireNotNull(owner.secureSession).trustKey
                    val initial = requireNotNull(body)
                    val blocked = PitwallRememberedPeers.requiresManualReconnect(this, peer)
                    if (blocked) {
                        when (initial.opt("pitwallAutomaticRetry")) {
                            true -> {
                                approved = false
                                owner.close()
                                return
                            }
                            false -> PitwallRememberedPeers.allowManualReconnect(this, peer)
                            else -> {
                                approved = false
                                pendingManualInitial = initial
                                requestPairingConfirmation(owner, requireNotNull(owner.secureSession).code)
                                return
                            }
                        }
                    }
                    acceptInitial(owner, initial)
                    if (blocked) sendReceiverInitial(owner)
                }
                FcastProtocol.PLAY -> {
                    require(approved && versionReceived && pitwallPeer)
                    if (body != null) play(body)
                    else if (!rejectUnvalidatedPlay(null)) fail("Playback request is missing", "")
                }
                FcastProtocol.REPLAY_PREPARE -> {
                    if (approved && versionReceived && pitwallPeer && body != null) {
                        // Optional work cannot fail the incumbent or the subsequent PLAY.
                        try {
                            stageEarlyReplay(body)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (DiagnosticLogs.recording) Log.i("PitwallReceiver",
                                "CAST_REPLAY_EARLY step=REJECTED type=${failure.javaClass.simpleName}")
                        }
                    }
                }
                else -> {
                    if (!approved) return
                    when (packet.opcode) {
                        FcastProtocol.PAUSE -> setReceiverPlaying(false)
                        FcastProtocol.RESUME -> setReceiverPlaying(true)
                        FcastProtocol.STOP -> stopPlayback()
                        FcastProtocol.SEEK -> {
                            val target = (number(body, "time", 0.0, 604800.0) * 1000).toLong()
                            retireEarlyReplay()
                            queuedReplayCut?.let { abortQueuedReplay(it, "Camera change cancelled by a seek") }
                            val pendingLoad=pendingAuthorization
                            if(pendingLoad!=null)pendingLoad.seek(target)
                            else if (pendingReplayPositionMs != null) pendingReplayPositionMs = target
                            else player?.let { current ->
                                val origin = streamMetadata()?.getLong("originMs")
                                current.seekTo(ReceiverTimeline.windowSeek(target, origin, windowOffsetMs(current), current.duration))
                            }
                        }
                        FcastProtocol.SET_SPEED -> {
                            val speed = number(body, "speed", 0.25, 4.0).toFloat()
                            if (speed != 1f) retireEarlyReplay()
                            if (speed != 1f) queuedReplayCut?.let { abortQueuedReplay(it, "Camera change cancelled by a speed change") }
                            desiredSpeed = speed
                            val pendingLoad=pendingAuthorization
                            if(pendingLoad!=null)pendingLoad.speed=desiredSpeed else player?.setPlaybackSpeed(desiredSpeed)
                        }
                        FcastProtocol.SET_VOLUME -> {
                            desiredVolume = number(body, "volume", 0.0, 1.0).toFloat()
                            val pendingLoad=pendingAuthorization
                            if(pendingLoad!=null)pendingLoad.volume=desiredVolume
                            if (pendingLoad == null || queuedReplayCut != null) player?.let(::applyReceiverVolume)
                        }
                        FcastProtocol.UI_CONTROL -> when (body?.optString("action")) {
                            "outputHandoffMute" -> {
                                val request = body ?: return
                                val id = request.optString("playbackId")
                                val ticket = request.optString("ticket")
                                val owner = connection?.takeIf { it.secureSession != null } ?: return
                                val current = player ?: return
                                if (!active || !renderingReported || pendingAuthorization != null ||
                                    id.isBlank() || id != playbackId() || ticket.isBlank() || ticket.length > 80) return
                                outputHandoffMuteTicket = ticket
                                desiredVolume = 0f
                                applyReceiverVolume(current)
                                // Queue behind Media3's volume change on the playback
                                // looper before acknowledging the mute to the phone.
                                current.createMessage { _, _ ->
                                    lifecycleScope.launch {
                                        if (player === current && connection === owner && id == playbackId() &&
                                            pendingAuthorization == null && outputHandoffMuteTicket == ticket &&
                                            desiredVolume == 0f && current.volume == 0f)
                                            owner.send(FcastProtocol.UI_CONTROL, JSONObject().put("action", "outputHandoffMuted")
                                                .put("playbackId", id).put("ticket", ticket))
                                    }
                                }.setLooper(current.playbackLooper).send()
                            }
                            "outputHandoffRestore" -> {
                                val request = body ?: return
                                val ticket = outputHandoffMuteTicket ?: return
                                val id = request.optString("playbackId")
                                if (connection?.secureSession == null || pendingAuthorization != null || id.isBlank() ||
                                    id != playbackId() || request.optString("ticket") != ticket) return
                                outputHandoffMuteTicket = null
                                desiredVolume = number(request, "volume", 0.0, 1.0).toFloat()
                                player?.let(::applyReceiverVolume)
                            }
                            "outputHandoffAlign" -> alignOutputHandoff(body ?: return)
                            "bakedSurfaceProbe" -> observeBakedSurface(body ?: return)
                            "outputHandoffVolume" -> applyOutputHandoffVolume(body ?: return)
                            "cancelReplacement" -> {
                                val request = body ?: return
                                val owner = connection?.takeIf { pitwallPeer && it.secureSession != null } ?: return
                                earlyReplayPreparation?.let { early ->
                                    if (early.owner === owner && FcastProtocol.matchesReplacementCancellation(
                                            request, early.key.previousId, early.key.playbackId)) retireEarlyReplay()
                                }
                                val candidate = pendingAuthorization
                                if (candidate != null) {
                                    if (FcastProtocol.matchesReplacementCancellation(request, playbackId(), candidate.id)) {
                                        val queued = queuedReplayCut
                                        if (queued != null && queued.request === candidate)
                                            abortQueuedReplay(queued, "Replacement cancelled; previous playback retained")
                                        else retainReceiverProgramme(candidate, owner, "Replacement cancelled; previous playback retained",
                                            cancelPendingJob = true)
                                    }
                                } else {
                                    // A Director event can expire while Media3 attaches its
                                    // period, before the receiver confirms the first picture.
                                    val changing = continuationRollback ?: return
                                    if (changing.connection === owner && !renderingReported &&
                                        FcastProtocol.matchesReplacementCancellation(request, changing.previousLoad, changing.rejectedLoad))
                                        recoverReceiverContinuation("REPLACEMENT_CANCELLED")
                                }
                            }
                            "captions" -> {
                                if (!CaptionControlProtocol.matchesLoad(requireNotNull(body), playbackId(), captionOwnerControl)) return
                                val requested = CaptionControlProtocol.decode(body)
                                requested.appearance?.let {
                                    captionSettings.previewCaptionAppearance(it)
                                    captionSettings.saveCaptionAppearance()
                                }
                                setReceiverCaptions(requested.enabled, requested.language)
                            }
                            "directQuality" -> {
                                if (!isDirectPlayback()) return
                                val requested = DirectQualityProtocol.decode(requireNotNull(body), playbackId()) ?: return
                                // The same preference can now match a newly advertised track.
                                // applyDirectQuality compares actual selector parameters before writing.
                                directQuality = requested
                                deferredDirectQualityLoad = playbackId().takeIf { pendingAuthorization != null }
                                if (deferredDirectQualityLoad == null)
                                    player?.let { applyDirectQuality(it, it.currentTracks, explicit = true) }
                            }
                            "nativeAudio" -> {
                                val index = NativeAudioControl.decode(requireNotNull(body), playbackId()) ?: return
                                retireEarlyReplay()
                                queuedReplayCut?.let { abortQueuedReplay(it, "Camera change cancelled by a programme audio change") }
                                if (playData?.optJSONObject("metadata")?.optJSONObject("custom")?.has("pitwallAudio") != true) return
                                pendingNativeAudio = index
                                submittedNativeAudio = null
                                player?.let {
                                    selectNativeAudio(it, it.currentTracks)
                                    if (player === it) updateReceiverCaptions(it, it.currentTracks)
                                }
                            }
                        }
                        FcastProtocol.TIMING -> if (timingPeer && body != null) {
                            if (body.optString("kind") == "clockProbe") {
                                val current = player
                                val transport = connection
                                if (approved && active && transport != null && current != null &&
                                    !loadingRequested && pendingReplayPositionMs == null && current.playbackState == Player.STATE_READY) {
                                    receiverClockProbeGate.reply(transport, body, playbackId(), timingState.clockEpoch,
                                        controllerPosition(), current.isPlaying, current.playbackParameters.speed)?.let {
                                        if (body.opt("captureSubmission") == true && transport.secureSession != null &&
                                            current.isPlaying && current.currentMediaItem?.mediaId == playbackId()) {
                                            val correlation = sceneCodecCorrelation
                                            val atlas = correlation?.atlasFence?.installedDescriptor()
                                            if (correlation != null && atlas != null && atlas.owner === current && current.videoFormat?.id == atlas.codecFormatId) {
                                                val epoch = correlation.activeEpochFor(atlas)
                                                val pts = correlation.atlasFence.installedSubmissionUs(atlas)
                                                if (epoch != null && pts != null) {
                                                    it.put("frameEpoch", epoch).put("submissionUs", pts)
                                                    val position = it.getLong("positionMs")
                                                    val metadata = playData?.optJSONObject("metadata")?.optJSONObject("custom")
                                                    val stream = metadata?.optJSONObject("pitwallStream")
                                                    val origin = when {
                                                        metadata?.has("pitwallClearArchive") == true -> 0L
                                                        stream?.opt("live") is Boolean -> stream.optLong("originMs", -1L)
                                                        else -> -1L
                                                    }
                                                    val periodPosition = position-origin
                                                    if (origin >= 0 && periodPosition >= 0) {
                                                        val timeline = current.currentTimeline
                                                        if (timeline.periodCount == 1 && timeline.windowCount == 1 &&
                                                            current.currentPeriodIndex == 0 && current.currentMediaItemIndex == 0) {
                                                            val window = timeline.getWindow(0, androidx.media3.common.Timeline.Window())
                                                            val windowStartUs = window.positionInFirstPeriodUs
                                                            val rolling = stream?.opt("live") == true
                                                            val samePosition = windowStartUs in 0L..604_800_000_000L &&
                                                                (rolling || windowStartUs == 0L) && windowStartUs % 1000L == 0L &&
                                                                kotlin.math.abs(current.currentPosition + windowStartUs/1000L-periodPosition) <= 1L
                                                            val period = timeline.getUidOfPeriod(0)
                                                            indexedVideoReads.filter { read ->
                                                                samePosition && read.load == playbackId() && read.period == period &&
                                                                    periodPosition in read.startMs until read.endMs &&
                                                                    pts / 1000L in read.startMs until read.endMs
                                                            }.map { read -> read.resource }.distinct().singleOrNull()?.let { resource ->
                                                                it.put("indexedResourceId", resource)
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        transport.sendOptionalClock(it)
                                    }
                                }
                                return
                            }
                            timingState.enqueueTiming(lifecycleScope, body, playbackId()) { error ->
                                Log.w("PitwallReceiver", "Timing display message rejected: ${error.javaClass.simpleName}")
                            }
                            return // The periodic playback update carries the clock independently of overlay updates.
                        }
                        FcastProtocol.SCENE -> {
                            require(pitwallPeer && body != null)
                            val loadId = body.optString("playbackId")
                            if (loadId.isNotEmpty() && loadId != playbackId()) return
                            val old = scene ?: return // The incoming PLAY already carries its first layout.
                            val direct = isDirectPlayback()
                            val receiptNs = System.nanoTime()
                            val retained = body.optBoolean("retainedLayout")
                            if (retained && !RetainedLayoutSubmission.acceptsRevision(body, retainedLayoutRevision)) return
                            val revision = if (retained) RetainedLayoutSubmission.revision(body) else null
                            val (next, changed) = try {
                                val decoded = CastSceneProtocol.decode(body)
                                val candidate = if (direct) decoded.copy(atlasWidth = old.atlasWidth, atlasHeight = old.atlasHeight,
                                    atlasColumns = 1, sourceCodedWidth = old.sourceCodedWidth, sourceCodedHeight = old.sourceCodedHeight,
                                    sourceDisplayWidth = old.sourceDisplayWidth, sourceDisplayHeight = old.sourceDisplayHeight)
                                else decoded.copy(atlasGeneration = old.atlasGeneration, codecFormatId = old.codecFormatId,
                                    sourceRevision = old.sourceRevision, submissionRevision = revision ?: 0L)
                                val changedAtlas = if (retained) {
                                    require(!direct && active && renderingReported && pendingAuthorization == null &&
                                        loadId.isNotEmpty() && connection?.secureSession != null)
                                    val installed = requireNotNull(installedScene)
                                    val programme = requireNotNull(confirmedNativeAudio)
                                    app.grandvisor.cast.CastSceneTransitionPolicy.requireRetained(old, candidate, installed, programme)
                                    false
                                } else app.grandvisor.cast.CastSceneTransitionPolicy.valid(old, candidate, direct,
                                    playData?.optString("container"))
                                candidate to changedAtlas
                            } catch (error: IllegalArgumentException) {
                                Log.w("PitwallReceiver", "SCENE_UPDATE_REJECTED type=${error.javaClass.simpleName}")
                                return
                            } catch (error: org.json.JSONException) {
                                Log.w("PitwallReceiver", "SCENE_UPDATE_REJECTED type=${error.javaClass.simpleName}")
                                return
                            }
                            if (changed && !next.sameEncodedAtlasAs(old)) {
                                Log.i("PitwallReceiver", "SCENE_ADAPTIVE_ATLAS_CHANGED " +
                                    "old=${old.atlasWidth}x${old.atlasHeight} " +
                                    "new=${next.atlasWidth}x${next.atlasHeight} " +
                                    "sources=${next.sources} view=ONE_DECODER")
                                if (old.atlasGeneration != 0L) {
                                    if (samePlayerReplayLoad != null) return
                                    val current = player ?: return
                                    val fence = sceneCodecCorrelation?.atlasFence ?: return
                                    val id = old.codecFormatId ?: return
                                    val atlas = replayDescriptor(current, next, id, old.atlasGeneration)
                                    val updated = atlas.scene(next.width, next.height, next.windows)
                                    fence.install(atlas, updated)
                                    installedScene = installedScene?.let { installed -> updated.copy(windows = installed.windows) }
                                    scene = updated
                                    sendPlayback()
                                    return
                                }
                            }
                            pendingRetainedLayout = revision?.let {
                                val issuer=connection ?: return
                                val counters=player?.videoDecoderCounters?.also { it.ensureUpdated() }
                                val sink = receiverProgrammeTrace?.takeIf {
                                    DiagnosticLogs.recording && player?.let { it.volume > 0f && it.audioFormat != null } == true
                                }?.snapshot()
                                val observation=RetainedEditWindow(receiptNs,issuer,generation,timingState.clockEpoch,
                                    videoDecoderSerial,programmeUnderruns,counters,counters?.droppedBufferCount,sink)
                                retainedLayoutRevision = it
                                PendingLayout(next,RetainedLayoutSubmission(loadId,it,next.windows.size),observation)
                            }
                            scene = next
                        }
                        else -> Unit // Unknown optional messages are not executed.
                    }
                    sendPlayback()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val loadId = if (packet.opcode == FcastProtocol.PLAY) {
                body?.optJSONObject("metadata")?.optJSONObject("custom")?.optString("playbackId").orEmpty()
            } else playbackId()
            fail(error.message ?: "Invalid receiver message", loadId)
        }
    }

    private fun number(body: JSONObject?, key: String, min: Double, max: Double): Double =
        requireNotNull(body).getDouble(key).also { require(it.isFinite() && it in min..max) { "Invalid $key" } }

    private fun validatePlay(body: JSONObject, prepareOnly: Boolean = false): ReceiverLicenseRequest? {
        val peer = requireNotNull(connection).socket.inetAddress
        val direct = ReceiverLicenseRequest.direct(body, pitwallPeer)
        if (direct == null) {
            val origin = ReceiverMediaPolicy.validate(body.getString("url"), peer)
            require(origin.scheme == "https" && connection?.secureSession != null) { "GrandVisor media requires paired TLS" }
            ReceiverMediaPolicy.validateResource(body.getString("url"), peer, origin, pitwallPeer)
        }
        require((body.optJSONObject("headers")?.length() ?: 0) == 0) { "Authorization headers must stay on the phone" }
        require(body.optString("content").isBlank()) { "Inline manifests are not supported" }
        require(body.getString("container").lowercase() in setOf("application/x-mpegurl", "application/vnd.apple.mpegurl", "application/dash+xml", "video/mp4")) { "Unsupported media type" }
        val custom = body.optJSONObject("metadata")?.optJSONObject("custom")
        val requestedScene = custom?.optJSONObject("pitwallScene")
        if (pitwallPeer && !prepareOnly) require(requestedScene != null) { "Phone layout is required; raw-atlas fallback is disabled" }
        requestedScene?.let {
            require(pitwallPeer) { "GrandVisor layout support was not negotiated" }
            val model = CastSceneProtocol.decode(it)
            if (custom?.optBoolean("pitwallAutomaticCamera") == true)
                app.grandvisor.cast.CastSceneTransitionPolicy.requireDirectorLoad(model)
        }
        if (custom?.has("pitwallStream") == true && (requestedScene?.optInt("sources") ?: 0) > NativeCastFeedLimit.LEGACY) {
            require(pitwallPeer && direct == null && requireNotNull(requestedScene).getInt("sources") <= NativeCastFeedLimit.CURRENT &&
                nativeComposedRepresentation(custom) != null && NativeAudioControl.initialIndex(custom) != null &&
                body.getString("container").equals(MimeTypes.APPLICATION_MPD, ignoreCase = true)) {
                "An extended atlas requires an authorized paired HEVC composition"
            }
        }
        val reservedProgramme = custom?.optBoolean("pitwallReservedProgramme") == true
        require(ReceiverReservedProgrammePolicy.markerAllowed(
            reservedProgramme, custom?.optBoolean("pitwallA12ProgrammeStartup") == true
        )) { "A12 startup marker requires a reserved programme" }
        if (reservedProgramme) {
            val reserved = requireNotNull(custom)
            val model = CastSceneProtocol.decode(requireNotNull(requestedScene))
            val license = ReceiverLicenseRequest.decode(reserved.getJSONObject("pitwallLicense"))
            val stream = reserved.getJSONObject("pitwallStream")
            require(!prepareOnly && !active && player == null && pendingAuthorization == null &&
                pitwallPeer && direct == null && connection?.secureSession != null &&
                body.getString("container").equals(MimeTypes.APPLICATION_MPD, ignoreCase = true) &&
                nativeComposedRepresentation(reserved) != null && NativeAudioControl.initialIndex(reserved) == 0 &&
                !stream.optBoolean("live") && stream.optLong("contentId") == license.contentId &&
                license.channels.size == 1 && license.audioChannel == license.channels.single() &&
                reserved.optInt("pitwallProgrammeChannel", -1) == license.audioChannel &&
                model.sources == 2 && model.windows.size == 1 && model.windows.single().source == 0) {
                "Protected reserved startup requires a fresh paired TV and one authorized programme"
            }
        }
        if (custom?.has("pitwallBakedClockId") == true) {
            require(pitwallPeer && direct == null && custom.optBoolean("pitwallBaked") &&
                custom.getString("pitwallBakedClockId").length in 1..80)
        }
        if (custom?.has("pitwallLiveContinuation") == true) {
            val previousLoad = custom.opt("pitwallLiveContinuation") as? String
            val stream = custom.optJSONObject("pitwallStream")
            require(pitwallPeer && direct == null && (prepareOnly || requestedScene != null) && !custom.has("pitwallReplayContinuation") &&
                body.getString("container").equals(MimeTypes.APPLICATION_MPD, ignoreCase = true) &&
                previousLoad != null && previousLoad.length in 1..80 && stream != null && stream.optBoolean("live") &&
                stream.optLong("wallClockBaseMs", -1L) in 946684800000L..4102444800000L &&
                nativeComposedRepresentation(custom) != null && NativeAudioControl.initialIndex(custom) != null) {
                "Live continuation requires the current paired load and a composed DASH programme clock"
            }
        }
        if (custom?.optBoolean("pitwallAutomaticCamera") == true) {
            require(pitwallPeer && direct == null && (prepareOnly || requestedScene != null) && custom.optInt("pitwallProgrammeChannel", -1) > 0 &&
                (custom.has("pitwallReplayContinuation") || custom.has("pitwallLiveContinuation"))) {
                "Automatic cameras require a compatible paired programme continuation"
            }
        }
        // Marked native camera changes must continue the current paired programme.
        // Clear archive camera receipts have a separate playback path.
        if (custom?.optBoolean("pitwallCameraMotion") == true && custom.has("pitwallStream")) {
            require(pitwallPeer && direct == null && (prepareOnly || requestedScene != null) &&
                custom.optInt("pitwallProgrammeChannel", -1) > 0 &&
                (custom.has("pitwallReplayContinuation") || custom.has("pitwallLiveContinuation"))) {
                "A camera edit requires a compatible paired programme continuation"
            }
        }
        val qualityResize = custom?.optBoolean("pitwallQualityResize") == true
        require(!qualityResize || custom?.optBoolean("pitwallQualityRecovery") == true)
        if (custom?.optBoolean("pitwallQualityRecovery") == true) {
            // A quality cut can only extend the active paired load. Never
            // accept this as a standalone PLAY or a new entitlement request.
            val old = requireNotNull(scene)
            val next = CastSceneProtocol.decode(requireNotNull(requestedScene))
            val incumbent = requireNotNull(player)
            val key = requireNotNull(PairedReplayPreparationKey.parse(body))
            val prior = requireNotNull(playData?.optJSONObject("metadata")?.optJSONObject("custom"))
            val previousGrant = prior.optJSONObject("pitwallLicense")?.let { ReceiverLicenseRequest.decode(it) }
            require(!prepareOnly && !custom.has("pitwallAutomaticCamera") && pitwallPeer &&
                connection?.secureSession != null && active && renderingReported && decoderCount == 1 &&
                pendingAuthorization == null && queuedReplayCut == null && samePlayerReplayLoad == null &&
                playbackId() == key.previousId && key.authorization == previousGrant &&
                sameQueuedProgramme(custom, incumbent, key.programme) &&
                old.atlasGeneration != 0L && old.codecFormatId == incumbent.videoFormat?.id &&
                old.codecFormatId != key.representation && old.sources == next.sources &&
                (qualityResize || old.atlasWidth == next.atlasWidth && old.atlasHeight == next.atlasHeight) &&
                old.windows.size == old.sources && next.windows.size == next.sources &&
                old.windows.associate { it.id to it.source } == next.windows.associate { it.id to it.source }) {
                "The current TV programme cannot accept this quality update"
            }
        }
        if (custom?.optBoolean("pitwallHandoffNative") == true) {
            require(pitwallPeer && direct == null && body.getString("container").equals("application/dash+xml", true) &&
                custom.optJSONObject("pitwallStream") != null && requestedScene != null &&
                NativeAudioControl.initialIndex(custom) != null) { "Native handoff requires a paired composed DASH stream" }
        }
        if (custom?.has("pitwallQualityHeight") == true) {
            require(custom.optBoolean("pitwallDirect")) { "Quality metadata is for direct playback only" }
            DirectQualityProtocol.parseHeight(custom.get("pitwallQualityHeight"))
        }
        if (NativeAudioControl.initialIndex(custom) != null)
            require(direct == null && body.getString("container").equals("application/dash+xml", ignoreCase = true))
        if (body.has("time")) number(body, "time", 0.0, 604800.0)
        if (body.has("speed")) number(body, "speed", 0.25, 4.0)
        if (body.has("volume")) number(body, "volume", 0.0, 1.0)
        return direct ?: custom?.takeIf { it.has("pitwallLicense") }?.getJSONObject("pitwallLicense")
            ?.let(ReceiverLicenseRequest::decode)
    }

    private data class PreparedPlay(
        val metadata: JSONObject,
        val authorization: ReceiverLicenseRequest?,
        val preflightFactory: DataSource.Factory?,
    )

    private fun rejectUnvalidatedPlay(body: JSONObject?): Boolean {
        val peer = connection ?: return false
        if (!approved || peer.secureSession == null || receiverRetirementUnverified) return false
        val inFlight = pendingAuthorization
        val busy = inFlight != null || loadingRequested
        val current = player ?: return busy
        if (!active || !renderingReported || current.playerError != null ||
            (current.playbackState != Player.STATE_READY && current.playbackState != Player.STATE_BUFFERING)) return busy
        val retainedId = playbackId()
        // Only a separately identified request can be rejected while another
        // replacement owns the queue. Leave its status and playback intact.
        if (busy && (inFlight == null || current.currentMediaItem?.mediaId != retainedId)) return true
        val candidateId = body?.optJSONObject("metadata")?.optJSONObject("custom")?.opt("playbackId") as? String
        val message = "Invalid replacement request; previous playback retained"
        val receipt = FcastProtocol.retainedLoadError(retainedId, candidateId, message, inFlight?.id)
        if (receipt != null) {
            if (!busy) status = message
            peer.send(FcastProtocol.ERROR, receipt)
        }
        Log.w("PitwallReceiver", "REPLACEMENT_LOAD_VALIDATION_REJECTED retained=true matchedCandidate=${receipt != null}")
        if (!busy) sendPlayback()
        return true
    }

    private fun beginRequestedLoad(body: JSONObject, playing:Boolean=true,
                                   speed:Float=body.optDouble("speed",1.0).toFloat(),
                                   volume:Float=body.optDouble("volume",1.0).toFloat()) {
        check(!receiverRetirementUnverified) { "Previous video decoder release was not confirmed; restart the TV receiver." }
        playData = body; loadingRequested = true
        deferredDirectQualityLoad = null
        directQuality = body.optJSONObject("metadata")?.optJSONObject("custom")?.let {
            if (it.has("pitwallQualityHeight")) DirectQualityProtocol.parseHeight(it.get("pitwallQualityHeight")) else null
        } ?: VideoQuality.AUTO
        desiredPlaying=playing;desiredSpeed=speed;desiredVolume=volume
    }

    private fun retireEarlyReplay() {
        earlyReplayPreparation?.close()
        earlyReplayPreparation = null
    }

    private fun ownsEarlyReplay(early: EarlyReplayPreparation): Boolean =
        early.owner === connection && early.incumbent === player && early.grant === widevine &&
            approved && !destroyed && early.key.previousId == playbackId() &&
            early.network == DefaultNetworkEpoch.snapshot() && early.clockEpoch == timingState.clockEpoch &&
            receiverProgrammeTrace?.recovery?.active(SystemClock.elapsedRealtime()) != true &&
            SystemClock.elapsedRealtime() - early.startedMs < ReceiverReplayStartup.MAX_AGE_MS

    private fun receiverSchedulingLeadMs(incumbent: ExoPlayer) = incumbent.videoFormat?.frameRate
        ?.takeIf { it.isFinite() && it > 0f }?.let { kotlin.math.ceil(1_000.0 / it).toLong() } ?: 40L

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun receiverAlignedCut(incumbent: ExoPlayer, previousId: String, candidate: DashManifest,
                                   candidateOriginUs: Long, candidateWindowStartUs: Long, positionMs: Long,
                                   automatic: Boolean, wholeProgramme: Int?): ReceiverReplayWindow.AlignedCut? {
        if (player !== incumbent || playbackId() != previousId || incumbent.currentTimeline.isEmpty) return null
        val activeWindow = incumbent.currentTimeline.getWindow(incumbent.currentMediaItemIndex, Timeline.Window())
        if (activeWindow.isPlaceholder || activeWindow.mediaItem.mediaId != previousId) return null
        val oldManifest = activeWindow.manifest as? DashManifest ?: return null
        val oldOriginUs = ReceiverReplayWindow.programmeOriginUs(streamMetadata()) ?: return null
        val bufferedMs = incumbent.totalBufferedDuration
        val windowMs = when {
            wholeProgramme == null -> REPLACEMENT_NEAR_CUT_MS
            automatic -> ReceiverReplayWindow.automaticCutWindowMs(bufferedMs)
            // Manual preparation can search one more near window for an
            // unread edge. The optional LAN wait retains its original cap.
            bufferedMs >= 2L * PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS ->
                minOf(2L * REPLACEMENT_NEAR_CUT_MS, ReceiverReplayWindow.automaticCutWindowMs(bufferedMs))
            else -> REPLACEMENT_NEAR_CUT_MS
        }
        if (windowMs <= 0L) return null
        val consumedUs = if (wholeProgramme == null) 0L else {
            val leadUs = receiverSchedulingLeadMs(incumbent) * 1_000L
            leadUs + (receiverProgrammeTrace?.cutPcmLeadUs(System.nanoTime(), windowMs * 1_000_000L) ?: 0L)
        }
        return ReceiverReplayWindow.nextAlignedNativeCut(oldManifest, oldOriginUs, candidate, candidateOriginUs,
            positionMs, activeWindow.positionInFirstPeriodUs, candidateWindowStartUs, windowMs, wholeProgramme, consumedUs)
    }

    private suspend fun receiverReplayMotionBudget() = withContext(Dispatchers.IO) {
        ReceiverReplayStartup.motionBudget(app.grandvisor.tiled.NativeStitchingDeviceBudget.sample(applicationContext))
    }

    private fun stageEarlyReplay(body: JSONObject) {
        val owner = connection?.takeIf { it.secureSession != null } ?: return
        val current = player?.takeIf { it.isPlaying && it.playerError == null && it.playbackParameters.speed == 1f } ?: return
        if (!active || !renderingReported || decoderCount != 1 || receiverRetirementUnverified ||
            receiverProgrammeTrace?.recovery?.active(SystemClock.elapsedRealtime()) == true ||
            pendingAuthorization != null || loadingRequested || queuedReplayCut != null ||
            current.totalBufferedDuration < 2L * PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS) return
        val key = PairedPreparationKey.parse(body) ?: return
        if (key.previousId != playbackId()) return
        val authorization = validatePlay(body, prepareOnly = true)
        val grant = widevine
        val account = when (key) {
            is PairedReplayPreparationKey -> {
                val previous = streamMetadata() ?: return
                val metadata = body.getJSONObject("metadata").getJSONObject("custom")
                if (previous.optLong("contentId", -1L) != key.contentId || previous.optBoolean("live") != key.live ||
                    key.live && (previous.optLong("wallClockBaseMs", -1L) != key.wallClockBaseMs ||
                        !current.isCurrentMediaItemLive || !current.isCurrentMediaItemSeekable) ||
                    !sameQueuedProgramme(metadata, current, key.programme)) return
                if (authorization != key.authorization || if (authorization == null) grant != null
                    else grant?.coversContinuation(authorization) != true) return
                grant?.continuationAccount(key.contentId)
            }
            is PairedArchivePreparationKey -> {
                val old = playData?.optJSONObject("metadata")?.optJSONObject("custom")
                if (authorization != null || grant != null || current.isCurrentMediaItemLive ||
                    !PairedArchivePreparationKey.matchesIncumbent(old, key)) return
                null
            }
        }
        val network = DefaultNetworkEpoch.snapshot()
        earlyReplayPreparation?.takeIf { ownsEarlyReplay(it) }?.let { prior ->
            if (prior.key==key || !ReceiverReplayWindow.mayReplace(
                    (key as? PairedReplayPreparationKey)?.automatic==true,
                    (prior.key as? PairedReplayPreparationKey)?.automatic==true)) return
        }
        retireEarlyReplay()
        val factory = relayDataFactory(body, preflight = true)
        val progressiveScope = lifecycleScope.takeIf {
            key is PairedArchivePreparationKey || key is PairedReplayPreparationKey && !key.automatic
        }
        val early = EarlyReplayPreparation(key, owner, current, grant, loadEpoch, timingState.clockEpoch,
            network, SystemClock.elapsedRealtime(), progressiveScope)
        earlyReplayPreparation = early
        early.expiry = lifecycleScope.launch {
            delay(ReceiverReplayStartup.MAX_AGE_MS)
            if (earlyReplayPreparation === early) retireEarlyReplay()
        }
        early.worker = lifecycleScope.launch {
            try {
                if (account != null && !account.matchesCurrent(this@PitwallReceiverActivity)) return@launch
                if (!ownsEarlyReplay(early)) return@launch
                if (key is PairedArchivePreparationKey) {
                    val startup = early.cache.prepareArchiveHls(Uri.parse(key.url), factory, ::displayedControllerPosition)
                        ?: return@launch
                    if (!ownsEarlyReplay(early)) return@launch
                    early.manifest.publish()
                    if (DiagnosticLogs.recording) Log.i("PitwallReceiver", "CAST_REPLAY_EARLY step=STAGED " +
                        "load=${key.playbackId} route=ARCHIVE_HLS elapsedMs=${SystemClock.elapsedRealtime() - early.startedMs}")
                    val mediaFactory = startup.video?.let { relayDataFactory(body, preflight = true, startupMedia = true) }
                    early.cache.prepareArchiveResources(startup, factory, mediaFactory) {
                        val budget = receiverReplayMotionBudget()
                        if (ownsEarlyReplay(early) && current.playbackState == Player.STATE_READY &&
                            current.totalBufferedDuration >= 2L * PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS) budget else 0
                    }
                    if (DiagnosticLogs.recording && startup.video?.let(early.cache::resident) == true)
                        Log.i("PitwallReceiver", "CAST_REPLAY_EARLY step=VIDEO_STAGED load=${key.playbackId} " +
                            "route=ARCHIVE_HLS elapsedMs=${SystemClock.elapsedRealtime() - early.startedMs}")
                    return@launch
                }
                check(key is PairedReplayPreparationKey)
                val manifest = runInterruptible(Dispatchers.IO) {
                    early.cache.prepareManifest(Uri.parse(key.url), factory, EARLY_REPLAY_MANIFEST_BYTES) { candidate ->
                        candidate.dynamic == key.live && candidate.periodCount == 1 &&
                            NativeAudioControl.containsProgramme(candidate, key.programme) &&
                            nativeRelayVideoFormat(candidate).id == key.representation &&
                            (authorization != null || isClearReplayManifest(candidate))
                    }
                } ?: return@launch
                if (!ownsEarlyReplay(early)) return@launch
                early.manifest.publish()
                if (DiagnosticLogs.recording) Log.i("PitwallReceiver", "CAST_REPLAY_EARLY step=STAGED " +
                    "load=${key.playbackId} live=${key.live} protected=${authorization != null} " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - early.startedMs}")
                fun canPrepareExactCut() = ownsEarlyReplay(early) && current.isPlaying &&
                    current.playbackState == Player.STATE_READY && current.playbackParameters.speed == 1f &&
                    current.totalBufferedDuration >= 2L * PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS &&
                    confirmedNativeAudio == key.programme && (authorization == null || account != null)
                val budget = if (canPrepareExactCut()) receiverReplayMotionBudget() else 0
                if (!ownsEarlyReplay(early)) return@launch
                // Media3 can trim the estimated candidate window. PLAY
                // recomputes the cut with its actual window before adoption.
                val cut = if (budget > 0 && canPrepareExactCut()) receiverAlignedCut(current, key.previousId,
                    manifest, key.originUs, 0L, displayedControllerPosition(), key.automatic, key.programme) else null
                val plan = cut?.let { early.cache.planCut(manifest, key.originUs, it, key.programme) }
                if (plan == null) {
                    early.cache.prepareInitializers(manifest, key.programme, factory)
                } else {
                    val media = relayDataFactory(body, preflight = true, startupMedia = true)
                    early.cutResources = plan
                    early.cache.prepareCut(plan, media, budget, manifest = Uri.parse(key.url), progressiveVideo = !key.automatic)
                    if (DiagnosticLogs.recording && early.cache.coversCut(plan))
                        Log.i("PitwallReceiver", "CAST_REPLAY_EARLY step=CUT_STAGED load=${key.playbackId} " +
                            "live=${key.live} protected=${authorization != null} " +
                            "elapsedMs=${SystemClock.elapsedRealtime() - early.startedMs}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (DiagnosticLogs.recording) Log.i("PitwallReceiver",
                    "CAST_REPLAY_EARLY step=SKIPPED type=${failure.javaClass.simpleName}")
            } finally {
                // A denied grant, malformed response or cancelled worker must
                // wake an attached PLAY without waiting for its deadline.
                early.manifest.finish()
            }
        }
    }

    private fun adoptEarlyReplay(body: JSONObject): EarlyReplayPreparation? {
        val early = earlyReplayPreparation ?: return null
        if (early.epoch != loadEpoch || !ownsEarlyReplay(early) ||
            early.key != PairedPreparationKey.parse(body)) {
            retireEarlyReplay()
            return null
        }
        earlyReplayPreparation = null
        early.expiry?.cancel()
        return early
    }

    private suspend fun readyEarlyReplay(early: EarlyReplayPreparation?, grant: ReceiverWidevine?,
                                         loadStartedMs: Long, ownsCandidate: () -> Boolean): EarlyReplayPreparation? {
        early ?: return null
        val started = SystemClock.elapsedRealtime()
        val pending = early.manifest.pending
        // Reuse an authorized manifest already on the wire rather than
        // cancelling it at PLAY. Spend at most 60 ms of the original local
        // PLAY budget, bounded also by the incumbent buffer and offer age.
        val remainingAge = ReceiverReplayStartup.MAX_AGE_MS - (started - early.startedMs)
        val reserve = if (ownsCandidate() && early.incumbent === player && !early.incumbent.isReleased)
            early.incumbent.totalBufferedDuration - PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS else 0L
        val wait = ReceiverReplayWindow.remainingOptionalMs(loadStartedMs, started,
            minOf(60L, remainingAge, reserve))
        val ready = early.manifest.joinWithin(wait) {
            ownsCandidate() && loadEpoch == early.epoch + 1L && early.grant === grant && ownsEarlyReplay(early)
        } && early.cache.resident(Uri.parse(early.key.url))
        if (!ready) early.close()
        val native = early.key as? PairedReplayPreparationKey
        if (DiagnosticLogs.recording) Log.i("PitwallReceiver", "CAST_REPLAY_EARLY " +
            "step=${if (ready) "ATTACHED" else "MISSED"} load=${early.key.playbackId} live=${native?.live == true} " +
            "protected=${native?.authorization != null} overlapMs=${loadStartedMs - early.startedMs} " +
            "manifestPending=$pending joinBudgetMs=$wait joinElapsedMs=${SystemClock.elapsedRealtime()-started}")
        return early.takeIf { ready }
    }

    private fun replayPreflightTransport(factory: DataSource.Factory, early: EarlyReplayPreparation?): DataSource.Factory {
        early ?: return factory
        val manifestUri = Uri.parse(early.key.url)
        return early.cache.factory(factory) { read ->
            if (read == manifestUri && DiagnosticLogs.recording)
                Log.i("PitwallReceiver", "CAST_REPLAY_EARLY step=MANIFEST_USED load=${early.key.playbackId}")
        }
    }

    /** A manual replacement may wait for one already validated video edge.
     * Media3 delivers the position message on the incumbent application's
     * looper. The callback only wakes the original load. Never replace a
     * source from inside a transport command or player listener. */
    private suspend fun awaitReplayEdge(current: ExoPlayer, candidate: PendingReceiverLoad,
                                        incumbentId: String, cut: ReceiverReplayWindow.AlignedCut,
                                        ownsCandidate: () -> Boolean): Boolean {
        val timeline = current.currentTimeline
        val item = current.currentMediaItemIndex
        fun valid() = ownsCandidate() && player === current && !current.isReleased &&
            playbackId() == incumbentId && current.currentMediaItem?.mediaId == incumbentId &&
            current.currentTimeline === timeline && current.currentMediaItemIndex == item &&
            !candidate.explicitlySought && candidate.playing && candidate.speed == 1f &&
            current.isPlaying && current.playbackParameters.speed == 1f &&
            current.totalBufferedDuration >= PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS
        if (!valid() || timeline.isEmpty || candidate.onCutInvalidated != null) return false
        val origin = streamMetadata()?.optLong("originMs", -1L)?.takeIf { it >= 0L } ?: return false
        // Programme and Media3 window clocks round independently. Neither
        // clock may cross the cut early, including a fractional window start.
        val target = maxOf((cut.oldWindowEndUs + 999L) / 1_000L,
            cut.programmePositionMs - ReceiverTimeline.position(origin, windowOffsetMs(current), 0L))
        if (current.currentPosition >= target) return true
        val reached = kotlinx.coroutines.CompletableDeferred<Boolean>()
        var invalidated = false
        val invalidate: () -> Unit = {
            invalidated = true
            reached.complete(false)
        }
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.contains(Player.EVENT_POSITION_DISCONTINUITY) ||
                    events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) || !valid()) invalidate()
            }
        }
        current.addListener(listener)
        candidate.onCutInvalidated = invalidate
        try {
            val message = current.createMessage { _, _ -> reached.complete(true) }
                .setLooper(current.applicationLooper).setPosition(item, target).send()
            try {
                // The clock may have passed the target during registration.
                if (current.currentPosition >= target) reached.complete(true)
                val signalled = reached.await()
                kotlinx.coroutines.yield()
                return signalled && !invalidated && valid() && current.currentPosition >= target
            } finally { message.cancel() }
        } finally {
            candidate.onCutInvalidated = null
            current.removeListener(listener)
        }
    }

    private fun requiresProgrammeContinuity(metadata: JSONObject): Boolean =
        metadata.optBoolean("pitwallAutomaticCamera") || metadata.optBoolean("pitwallQualityRecovery") ||
            (metadata.has("pitwallStream") && metadata.optBoolean("pitwallCameraMotion"))

    private fun play(body: JSONObject) {
        val receivedMs=SystemClock.elapsedRealtime()
        check(!receiverRetirementUnverified) { "Previous video decoder release was not confirmed; restart the TV receiver." }
        val retainPrevious=active&&player!=null&&renderingReported
        val prepared = try {
            val authorization = validatePlay(body)
            val metadata = body.getJSONObject("metadata").getJSONObject("custom")
            val id = metadata.get("playbackId") as? String
            require(!id.isNullOrBlank() && id.length <= 80 && id != playbackId() && id != pendingAuthorization?.id) {
                "Invalid or duplicated playback ID"
            }
            val extendedNative = metadata.has("pitwallStream") &&
                (metadata.optJSONObject("pitwallScene")?.optInt("sources") ?: 0) > NativeCastFeedLimit.LEGACY
            val relayPreflight = (retainPrevious || extendedNative || metadata.optBoolean("pitwallReservedProgramme")) &&
                pitwallPeer && !metadata.optBoolean("pitwallDirect") &&
                body.getString("container").lowercase() in setOf("application/x-mpegurl", "application/vnd.apple.mpegurl", "application/dash+xml")
            require(!requiresProgrammeContinuity(metadata) || retainPrevious && relayPreflight) {
                "A camera edit requires an active rendered programme"
            }
            PreparedPlay(metadata, authorization, if (relayPreflight) relayDataFactory(body, preflight = true) else null)
        } catch (error: Exception) {
            if (!rejectUnvalidatedPlay(body)) throw error
            return
        }
        val oldMetadata = playData?.optJSONObject("metadata")?.optJSONObject("custom")
        val addingReservedCamera = oldMetadata?.optBoolean("pitwallReservedProgramme") == true &&
            prepared.metadata.optJSONObject("pitwallStream")?.optLong("contentId") ==
                oldMetadata.optJSONObject("pitwallStream")?.optLong("contentId") &&
            (prepared.metadata.optJSONObject("pitwallScene")?.optJSONArray("windows")?.length() ?: 0) > 1
        if (addingReservedCamera && (!retainPrevious || !pitwallPeer ||
                prepared.metadata.optString("pitwallReplayContinuation") != playbackId())) {
            rejectUnvalidatedPlay(body)
            return
        }
        val qualityRecovery = prepared.metadata.optBoolean("pitwallQualityRecovery")
        val recoveryAtlas = if (qualityRecovery) sceneCodecCorrelation?.atlasFence?.submittedDescriptor() else null
        val recoveryNetwork = if (qualityRecovery) DefaultNetworkEpoch.snapshot() else null
        val recoveryDecoder = videoDecoderSerial
        val recoveryClock = timingState.clockEpoch
        val automatic = prepared.metadata.optBoolean("pitwallAutomaticCamera") || qualityRecovery
        if (!ReceiverReplayWindow.mayReplace(automatic,(queuedReplayCut?.request ?: pendingAuthorization)?.automatic)) {
            FcastProtocol.retainedLoadError(playbackId(),prepared.metadata.optString("playbackId"),
                "Manual camera change in progress")?.let { connection?.send(FcastProtocol.ERROR,it) }
            return
        }
        queuedReplayCut?.let { abortQueuedReplay(it, "Previous camera change superseded") }
        val request = prepared.authorization
        val preflightFactory = prepared.preflightFactory
        if (!retainPrevious || preflightFactory == null) retireEarlyReplay()
        val early = adoptEarlyReplay(body)
        if (request == null && preflightFactory == null) {
            stopPlayback()
            beginRequestedLoad(body)
            startPlayer(body)
            return
        }
        require(pitwallPeer) { "Protected playback needs GrandVisor negotiation" }
        val priorPlayer=player
        val rollback=if(retainPrevious&&priorPlayer!=null)
            retainedLoadRollback?.takeIf{it.owner===priorPlayer}
                ?:RetainedLoadRollback(priorPlayer,priorPlayer.playWhenReady)
            else null
        val priorConnection=connection
        if(retainPrevious){
            ++loadEpoch
            loadingJob?.cancel();loadingJob=null
        }else stopPlayback()
        val epoch=loadEpoch
        val nextBody=JSONObject(body.toString())
        val candidateMetadata = prepared.metadata
        val candidate=PendingReceiverLoad(candidateMetadata.optString("playbackId"),
            (body.optDouble("time",0.0)*1000).toLong(),
            true,body.optDouble("speed",1.0).toFloat(),body.optDouble("volume",1.0).toFloat(),automatic)
        pendingAuthorization=candidate
        early?.worker?.let { optionalReplayWarmup = it }
        val continuingNative = retainPrevious && receiverProgrammeSource != null &&
            (candidateMetadata.has("pitwallReplayContinuation") || candidateMetadata.has("pitwallLiveContinuation"))
        receiverProgrammeTrace?.observeCutReadAhead(continuingNative, System.nanoTime())
        retainedLoadRollback=rollback
        rollback?.let { it.checkingReplacement = it.entitlementUntouched }
        loadingRequested=true
        status=if(preflightFactory!=null)"Preparing the replacement relay…"
            else "Authorizing protected feeds with this TV's F1 subscription…"
        sendPlayback()
        loadingJob=lifecycleScope.launch {
            var owned:ReceiverWidevine?=null
            var retainedGrant: ReceiverWidevine? = null
            var startup: ReceiverReplayStartup? = early?.cache
            var startupJob: Job? = null
            var accountJob: Job? = null
            var workingTimeline: PreparedReplayTimeline? = null
            var transferredTimeline: PreparedReplayTimeline? = null
            var ownedEpoch=epoch
            var authorizationStarted=false
            try {
                val preparationStartedMs = receivedMs
                val automaticCamera = candidate.automatic
                val continuityRequired = requiresProgrammeContinuity(candidateMetadata) || addingReservedCamera
                val liveContinuationId = candidateMetadata.optString("pitwallLiveContinuation")
                val liveContinuation = liveContinuationId.isNotBlank()
                val continuationId = liveContinuationId.ifEmpty { candidateMetadata.optString("pitwallReplayContinuation") }
                val replayOrigin = if (continuationId.isNotEmpty()) {
                    val old = streamMetadata()
                    val replacement = requireNotNull(candidateMetadata.optJSONObject("pitwallStream"))
                    val contentId = replacement.optLong("contentId", -1L)
                    require(rollback?.entitlementUntouched == true && priorPlayer != null && player === priorPlayer &&
                        priorPlayer.playerError == null && candidate.id.isNotBlank() && candidate.id != continuationId &&
                        playbackId() == continuationId &&
                        old != null && old.optLong("contentId", -1L) == contentId && contentId > 0 &&
                        (request == null || request.contentId == contentId) &&
                        old.optBoolean("live", !liveContinuation) == liveContinuation &&
                        replacement.optBoolean("live", !liveContinuation) == liveContinuation &&
                        (!liveContinuation || old.optLong("wallClockBaseMs", -1L) > 0L &&
                            old.optLong("wallClockBaseMs") == replacement.optLong("wallClockBaseMs", -1L) &&
                            priorPlayer.isCurrentMediaItemLive && priorPlayer.isCurrentMediaItemSeekable)) {
                        "The previous programme no longer owns the TV clock"
                    }
                    replacement.optLong("originMs", -1L)
                } else null
                val candidateOriginUs = ReceiverReplayWindow.programmeOriginUs(candidateMetadata.optJSONObject("pitwallStream"))
                fun alignedCut(timeline: PreparedReplayTimeline, positionMs: Long, wholeProgramme: Int? = null): ReceiverReplayWindow.AlignedCut? {
                    val incumbent = priorPlayer ?: return null
                    return receiverAlignedCut(incumbent, continuationId, timeline.manifest, candidateOriginUs ?: return null,
                        timeline.startUs, positionMs, automaticCamera, wholeProgramme)
                }
                fun continuingProgrammeReady(): Boolean {
                    if (!continuityRequired) return true
                    val incumbent = priorPlayer ?: return false
                    if (receiverProgrammeTrace?.recovery?.active(SystemClock.elapsedRealtime()) == true) return false
                    val old = playData?.optJSONObject("metadata")?.optJSONObject("custom") ?: return false
                    val currentProgramme = old.optInt("pitwallProgrammeChannel", -1)
                    if (qualityRecovery && (recoveryNetwork?.known != true || recoveryNetwork != DefaultNetworkEpoch.snapshot() ||
                            recoveryAtlas == null || sceneCodecCorrelation?.atlasFence?.submittedDescriptor() !== recoveryAtlas ||
                            recoveryAtlas.owner !== incumbent || recoveryDecoder != videoDecoderSerial ||
                            recoveryClock != timingState.clockEpoch ||
                            playbackId() != continuationId || decoderCount != 1 || !incumbent.isPlaying ||
                            incumbent.playbackParameters.speed != 1f || candidate.explicitlySought ||
                            !sameQueuedProgramme(candidateMetadata, incumbent,
                                NativeAudioControl.initialIndex(candidateMetadata) ?: return false))) return false
                    return replayOrigin != null && incumbent === player && playbackId() == continuationId &&
                        decoderCount == 1 && incumbent.playWhenReady &&
                        incumbent.playbackState == Player.STATE_READY && incumbent.playerError == null &&
                        incumbent.totalBufferedDuration >= PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS &&
                        confirmedNativeAudio != null && confirmedNativeAudio == NativeAudioControl.initialIndex(old) &&
                        currentProgramme > 0 && currentProgramme == candidateMetadata.optInt("pitwallProgrammeChannel", -1)
                }
                require(continuingProgrammeReady()) { "The current TV programme cannot stage a camera without interruption" }
                val activeGrant = widevine
                val reusableAccount = request?.takeIf { replayOrigin != null }?.let { activeGrant?.continuationAccount(it.contentId) }
                    ?.takeIf { it.matchesCurrent(this@PitwallReceiverActivity) }
                fun ownsCandidate() = epoch == loadEpoch && pendingAuthorization === candidate &&
                    connection === priorConnection && approved && !destroyed
                if (!ownsCandidate()) return@launch
                // Login and relay validation can proceed together. Only the
                // ordered commit below can request a replacement PLAY grant.
                val pendingAccount = request?.takeIf { reusableAccount == null }?.let {
                    async {
                        try {
                            Result.success(ReceiverWidevine.prepareAccount(this@PitwallReceiverActivity))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            Result.failure(failure)
                        }
                    }.also { accountJob = it }
                }
                val preflightGrant = activeGrant?.takeIf {
                    reusableAccount != null && request != null && it.coversContinuation(request)
                }
                val earlyReady = readyEarlyReplay(early, preflightGrant, preparationStartedMs, ::ownsCandidate)
                if (!ownsCandidate()) return@launch
                startup = earlyReady?.cache
                val initialTimeline = if (replayOrigin != null)
                    prepareRelayReplayTimeline(nextBody, replayPreflightTransport(requireNotNull(preflightFactory), earlyReady),
                        requireNotNull(priorPlayer), preflightGrant)
                else null
                workingTimeline = initialTimeline
                val verifiedDash = initialTimeline?.manifest ?: if (preflightFactory != null &&
                    earlyReady?.key !is PairedArchivePreparationKey) {
                    kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                        verifyRelayManifest(nextBody,preflightFactory)
                    }
                } else null
                require(!liveContinuation || verifiedDash?.dynamic == true) { "The live replacement relay has no live DASH timeline" }
                if(epoch!=loadEpoch||pendingAuthorization!==candidate||connection!==priorConnection||!approved||destroyed)return@launch
                val programme = NativeAudioControl.initialIndex(candidateMetadata)
                if (preflightFactory != null && programme != null) {
                    require(NativeAudioControl.containsProgramme(verifiedDash, programme)) {
                        "The replacement relay does not contain the requested programme audio"
                    }
                }
                val offeredFormat = verifiedDash?.takeIf { candidateMetadata.has("pitwallStream") }
                    ?.let(::nativeRelayVideoFormat)
                if (offeredFormat != null) nativeComposedRepresentation(candidateMetadata)?.let { expected ->
                    require(expected == offeredFormat.id) { "The replacement relay video identity changed" }
                }
                var stagedMotion: ReceiverReplayStartup.CutResources? = null
                var manualMotionTimeline: PreparedReplayTimeline? = null
                if (replayOrigin != null && initialTimeline != null && priorPlayer != null) {
                    val requestedMs = candidate.snapshot(displayedControllerPosition()).positionMs
                    if (initialTimeline.position(replayOrigin, requestedMs) != null &&
                        programme != null && preflightFactory != null && priorPlayer.playerError == null &&
                        priorPlayer.playbackState == Player.STATE_READY && (!priorPlayer.playWhenReady ||
                            // Automatic staging is limited to the duration already buffered
                            // above the rebuffer floor. Only exact complete cuts are fetched.
                            automaticCamera && ReceiverReplayWindow.automaticCutWindowMs(priorPlayer.totalBufferedDuration) > 0L ||
                            priorPlayer.totalBufferedDuration >= 2L * PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS)) {
                        val cache = startup ?: ReceiverReplayStartup(lifecycleScope.takeIf { !automaticCamera }, loadId = candidate.id)
                        val moving = !candidate.explicitlySought && priorPlayer.isPlaying && priorPlayer.playbackParameters.speed == 1f
                        val joint = if (moving) alignedCut(initialTimeline, requestedMs, programme) else null
                        val manualMotion = !automaticCamera && joint != null &&
                            ReceiverReplayWindow.manualMotionReady(
                                sameQueuedProgramme(candidateMetadata,priorPlayer,programme),
                                if (request == null) activeGrant == null && isClearReplayManifest(initialTimeline.manifest)
                                else preflightGrant != null && preflightGrant === widevine,
                                priorPlayer.totalBufferedDuration,joint.programmePositionMs-requestedMs,
                                receiverSchedulingLeadMs(priorPlayer))
                        if (manualMotion) manualMotionTimeline = initialTimeline
                        val warmCut = when {
                            automaticCamera || manualMotion -> joint
                            moving -> alignedCut(initialTimeline, requestedMs)
                            else -> null
                        }
                        val warmMs = warmCut?.programmePositionMs ?: requestedMs
                        val cutPlan = if (joint != null && candidateOriginUs != null && (automaticCamera || manualMotion))
                            cache.planCut(initialTimeline.manifest, candidateOriginUs, joint, programme) else null
                        startup = cache
                        stagedMotion = cutPlan
                        // Speculate only during work already required for the
                        // candidate. The normal load never waits for this job.
                        val inherited = earlyReady?.worker?.takeIf {
                            cutPlan != null && earlyReady.cutResources == cutPlan && (it.isActive || cache.coversCut(cutPlan))
                        }
                        startupJob = inherited ?: launch {
                            try {
                                early?.worker?.cancel()
                                early?.worker?.join()
                                if (cutPlan != null) {
                                    val motionTransport = relayDataFactory(nextBody, preflight = true, startupMedia = true)
                                    val budget = receiverReplayMotionBudget()
                                    cache.prepareCut(cutPlan, motionTransport, budget, progressiveVideo = !automaticCamera)
                                    if (DiagnosticLogs.recording) {
                                        val resident = cache.coversCut(cutPlan)
                                        Log.i("PitwallReceiver", "CAST_CAMERA_PREPARE owner=PAIRED_RECEIVER live=$liveContinuation " +
                                            "protected=${request != null} automatic=$automaticCamera leadMs=${warmMs-requestedMs} budgetBytes=$budget " +
                                            "elapsedMs=${android.os.SystemClock.elapsedRealtime()-preparationStartedMs} " +
                                            "wholeCutResident=$resident previousIdr=UNAVAILABLE_PERIOD_HANDOFF")
                                    }
                                } else if (!automaticCamera) {
                                    cache.prepare(initialTimeline.manifest, replayOrigin, warmMs, programme, preflightFactory)
                                    if (DiagnosticLogs.recording) {
                                        val resident = cache.coversCut(initialTimeline.manifest, replayOrigin, warmMs, programme)
                                        Log.i("PitwallReceiver", "CAST_CAMERA_PREPARE owner=PAIRED_RECEIVER live=$liveContinuation " +
                                            "protected=${request != null} automatic=false ordinary=true leadMs=${warmMs-requestedMs} " +
                                            "elapsedMs=${SystemClock.elapsedRealtime()-preparationStartedMs} wholeCutResident=$resident")
                                    }
                                }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (error: Exception) {
                                Log.i("PitwallReceiver", "CAST_REPLAY_STARTUP_SKIPPED type=${error.javaClass.simpleName}")
                            }
                        }
                        if (inherited != null && DiagnosticLogs.recording)
                            Log.i("PitwallReceiver", "CAST_REPLAY_EARLY step=CUT_ATTACHED load=${candidate.id} " +
                                "live=$liveContinuation protected=${request != null}")
                        optionalReplayWarmup = startupJob
                    }
                }
                // Relay bytes are scoped to the validated offer. Warm them while
                // the decoder probe runs, even when no entitlement call is needed.
                val nativeFormat = offeredFormat?.let { requireNativeRelayVideoFormat(it, request != null) }
                val relayReadyMs = android.os.SystemClock.elapsedRealtime()
                if (!ownsCandidate()) return@launch
                fun requestedPosition() = candidate.snapshot(replayOrigin?.let { displayedControllerPosition() })
                fun sameGrantProgramme(target: DashManifest?): Boolean {
                    val incumbentPlayer = priorPlayer ?: return false
                    val candidateVideoDrm = nativeFormat?.drmInitData ?: return false
                    val incumbentIndex = confirmedNativeAudio ?: return false
                    val incumbentChannel = playData?.optJSONObject("metadata")?.optJSONObject("custom")
                        ?.optJSONObject("pitwallLicense")?.optJSONArray("channels")?.optInt(incumbentIndex, -1)
                    if (incumbentChannel == null || incumbentChannel != request?.audioChannel ||
                        incumbentPlayer.playbackState != Player.STATE_READY ||
                        incumbentPlayer.videoFormat?.drmInitData != candidateVideoDrm) return false
                    val currentAudio = incumbentPlayer.audioFormat ?: return false
                    val candidateAudio = programme?.let { NativeAudioControl.programmeFormat(target, it) } ?: return false
                    return currentAudio.sampleMimeType == candidateAudio.sampleMimeType && currentAudio.codecs == candidateAudio.codecs &&
                        currentAudio.sampleRate == candidateAudio.sampleRate && currentAudio.channelCount == candidateAudio.channelCount &&
                        currentAudio.drmInitData == candidateAudio.drmInitData
                }

                suspend fun checkReplayWindow() {
                    val origin = replayOrigin ?: return
                    val measured = candidate.snapshot(displayedControllerPosition()).positionMs
                    if (workingTimeline?.position(origin, measured) != null) return
                    startupJob?.cancel()
                    startup?.close()
                    startup = null
                    workingTimeline?.let { check(retireReceiverTimeline(it, attachedToPlayer = false)) }
                    workingTimeline = null
                    val latest = prepareRelayReplayTimeline(nextBody, requireNotNull(preflightFactory), requireNotNull(priorPlayer), preflightGrant)
                    workingTimeline = latest
                    if (!ownsCandidate()) return
                    require(!liveContinuation || latest.manifest.dynamic) { "The replacement lost its live timeline" }
                    if (nativeFormat != null) {
                        val latestFormat = nativeRelayVideoFormat(latest.manifest)
                        require(matchesRelayVideo(nativeFormat, latestFormat)) {
                            "The replacement relay changed its video format during preparation"
                        }
                    }
                    if (programme != null) require(NativeAudioControl.containsProgramme(latest.manifest, programme)) {
                        "The replacement relay changed its programme audio"
                    }
                    require(latest.position(origin, requestedPosition().positionMs) != null) {
                        "The replacement relay no longer covers the current TV replay position"
                    }
                }

                if(request!=null){
                    val account = reusableAccount ?: pendingAccount?.await()?.getOrThrow()
                    account?.requireCurrent(this@PitwallReceiverActivity)
                    val accountReadyMs = android.os.SystemClock.elapsedRealtime()
                    if (!ownsCandidate()) return@launch
                    // Entitlement can supersede the incumbent. Reject an
                    // uncovered playhead while the old grant still owns it.
                    checkReplayWindow()
                    if (!ownsCandidate()) return@launch
                    if (reusableAccount != null && activeGrant?.continuationAccount(request.contentId) !== reusableAccount)
                        throw java.io.IOException("The TV network changed during replacement preparation")
                    if (reusableAccount != null && DiagnosticLogs.recording)
                        Log.i("PitwallReceiver", "TV_REPLAY_ACCOUNT_REUSED load=${candidate.id}")
                    val currentTimeline = workingTimeline
                    val canReuseGrant = reusableAccount != null && currentTimeline != null && priorPlayer != null && nativeFormat != null &&
                        activeGrant != null && activeGrant === widevine && activeGrant.coversContinuation(request) &&
                        sameGrantProgramme(currentTimeline.manifest) &&
                        replayContinuation(priorPlayer, candidateMetadata, nativeFormat, currentTimeline.manifest, activeGrant) != null
                    if (!ownsCandidate()) return@launch
                    if (canReuseGrant) {
                        retainedGrant = requireNotNull(activeGrant)
                        Log.i("PitwallReceiver", "TV_COMPOSED_GRANT_REUSED load=${candidate.id} channels=${request.channels.size}")
                    } else {
                        require(!continuityRequired) { "The new camera needs authorization; the programme was retained" }
                        val grantRequestedMs = android.os.SystemClock.elapsedRealtime()
                        // A fresh PLAY may supersede the incumbent. Stop
                        // extending that relay before the provider request.
                        if (rollback?.checkingReplacement == true) {
                            rollback.checkingReplacement = false
                            sendPlayback()
                        }
                        authorizationStarted = true
                        rollback?.entitlementUntouched = false
                        owned = try {
                            val reserved = candidateMetadata.optBoolean("pitwallReservedProgramme")
                            check(!reserved || priorPlayer == null && player == null)
                            requireNotNull(account).authorize(request, prepareSharedProgramme = reserved)
                        } catch (failure: F1TvHttpException) {
                            if (reusableAccount == null || failure.status != 401 || failure.endpoint != "CONTENT/PLAY") throw failure
                            if (DiagnosticLogs.recording) Log.i("PitwallReceiver", "TV_REPLAY_ACCOUNT_REFRESH load=${candidate.id} status=401")
                            val refreshed = ReceiverWidevine.prepareAccount(this@PitwallReceiverActivity)
                            refreshed.requireCurrent(this@PitwallReceiverActivity)
                            if (!ownsCandidate()) return@launch
                            require(refreshed.matchesAccount(reusableAccount)) { "The TV playback account changed during replacement" }
                            checkReplayWindow()
                            if (!ownsCandidate()) return@launch
                            refreshed.authorize(request)
                        }
                        if (replayOrigin != null && DiagnosticLogs.recording)
                            Log.i("PitwallReceiver", "TV_REPLAY_AUTH_TIMING load=${candidate.id} " +
                                "relayMs=${relayReadyMs - preparationStartedMs} accountAfterRelayMs=${accountReadyMs - relayReadyMs} " +
                                "grantMs=${android.os.SystemClock.elapsedRealtime() - grantRequestedMs}")
                    }
                }
                if (!ownsCandidate()) return@launch
                val nativeSources = candidateMetadata.optJSONObject("pitwallScene")?.optInt("sources") ?: 0
                if (candidateMetadata.optBoolean("pitwallReservedProgramme")) {
                    require(request != null && (retainedGrant ?: owned)?.sessions != null && nativeFormat?.drmInitData != null) {
                        "The TV could not establish protected programme authorization"
                    }
                }
                if ((nativeSources > NativeCastFeedLimit.LEGACY || candidateMetadata.optBoolean("pitwallReservedProgramme")) &&
                    candidateMetadata.has("pitwallStream")) {
                    val format = requireNotNull(nativeFormat)
                    val actualSecureOutput = (retainedGrant ?: owned)?.secureOutput == true
                    val supported = withContext(Dispatchers.Default) {
                        ReceiverCodecSelector().offersVideoFormat(applicationContext, format, request != null, actualSecureOutput)
                    }
                    if (!ownsCandidate()) return@launch
                    require(supported) { "The TV's authorized output mode cannot decode the HEVC atlas" }
                }
                // The clock can move again while the TV obtains the grant.
                checkReplayWindow()
                if (!ownsCandidate()) return@launch
                val inspectedTimeline = workingTimeline
                var requested = requestedPosition()
                val continuationManifest = inspectedTimeline?.manifest
                var preparedStartMs = replayOrigin?.let { origin -> inspectedTimeline?.position(origin, requested.positionMs) }
                require(replayOrigin == null || preparedStartMs != null) {
                    "The replacement relay no longer covers the current TV replay position"
                }
                val continuation = if (preparedStartMs != null && nativeFormat != null && priorPlayer != null && continuationManifest != null)
                    replayContinuation(priorPlayer, candidateMetadata, nativeFormat, continuationManifest, retainedGrant ?: owned) else null
                require(!qualityRecovery ||
                    continuation?.resized == candidateMetadata.optBoolean("pitwallQualityResize")) {
                    "The quality update needs a different decoder configuration"
                }
                require(!continuityRequired || continuation != null && continuingProgrammeReady()) {
                    "The camera cannot continue on the current TV player"
                }
                val finalGrant = retainedGrant ?: owned
                val reusableTimeline = workingTimeline?.takeIf { continuation != null && it.grant === finalGrant }
                if (reusableTimeline == null) {
                    workingTimeline?.let { check(retireReceiverTimeline(it, attachedToPlayer = false)) }
                    workingTimeline = null
                }
                if (!ownsCandidate()) return@launch
                requested = requestedPosition()
                // A manual atlas resize may enter the queued handoff only on
                // the timeline staged for a joint cut. Rechecking the decoder
                // and the exact PCM boundary below remains mandatory.
                if (reusableTimeline != null && (automaticCamera || continuation?.resized != true ||
                        reusableTimeline === manualMotionTimeline) && priorPlayer != null &&
                    replayOrigin != null && programme != null && requested.playing &&
                    !candidate.explicitlySought && requested.speed == 1f && priorPlayer.isPlaying &&
                    priorPlayer.totalBufferedDuration >= PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS) {
                    val firstCut = alignedCut(reusableTimeline, requested.positionMs, programme)
                    val cache = startup
                    val firstPlan = if (firstCut != null && candidateOriginUs != null)
                        cache?.planCut(reusableTimeline.manifest, candidateOriginUs, firstCut, programme) else null
                    if (firstCut != null && firstPlan != null && cache != null && continuation != null && !authorizationStarted &&
                        finalGrant === widevine && (request == null || retainedGrant?.coversContinuation(request) == true) &&
                        continuingProgrammeReady() && sameQueuedProgramme(candidateMetadata, priorPlayer, programme)) {
                        val leadMs = receiverSchedulingLeadMs(priorPlayer)
                        var queuedCut = firstCut
                        var queuedPlan = firstPlan
                        val waitStartedMs = android.os.SystemClock.elapsedRealtime()
                        fun waitForEdge(staged: Long?, edgeMs: Long, capMs: Long): Long {
                            val ageMs = (edgeMs - requested.positionMs).coerceIn(0L, 1_920L)
                            val pcmUs = receiverProgrammeTrace?.cutPcmLeadUs(System.nanoTime(), ageMs * 1_000_000L)
                            return ReceiverReplayWindow.stageWaitMs(staged, edgeMs, requested.positionMs, leadMs, pcmUs, capMs)
                        }
                        val stagedEdgeMs = firstCut.programmePositionMs.takeIf { stagedMotion == firstPlan }
                        val waitMs = waitForEdge(stagedEdgeMs, firstCut.programmePositionMs,
                            if (automaticCamera) ReceiverReplayWindow.automaticCutWindowMs(priorPlayer.totalBufferedDuration)
                            else REPLACEMENT_NEAR_CUT_MS)
                        if (waitMs > 0L && !cache.coversCut(queuedPlan)) {
                            // Keep playing while the existing LAN warmup finishes. Never wait through the cut.
                            withTimeoutOrNull(waitMs) { startupJob?.join() }
                        }
                        if (!ownsCandidate()) return@launch
                        requested = requestedPosition()
                        // PCM can consume the original edge while the LAN is
                        // active. Retarget once on the same verified timeline,
                        // without clipping the incumbent or touching its codec.
                        val refreshed = alignedCut(reusableTimeline, requested.positionMs, programme)
                        val refreshedPlan = if (refreshed != null && candidateOriginUs != null)
                            cache.planCut(reusableTimeline.manifest, candidateOriginUs, refreshed, programme) else null
                        val priorStage = stagedMotion
                        if (refreshed != null && refreshedPlan != null && priorStage != null &&
                            refreshedPlan != priorStage &&
                            reusableTimeline === initialTimeline && !candidate.explicitlySought &&
                            requested.playing && requested.speed == 1f && priorPlayer.isPlaying &&
                            finalGrant === widevine && (request == null || retainedGrant?.coversContinuation(request) == true) &&
                            continuingProgrammeReady() && sameQueuedProgramme(candidateMetadata, priorPlayer, programme) &&
                            (automaticCamera || ReceiverReplayWindow.manualMotionReady(true, true, priorPlayer.totalBufferedDuration,
                                refreshed.programmePositionMs - requested.positionMs, leadMs))) {
                            val spentMs = android.os.SystemClock.elapsedRealtime() - waitStartedMs
                            // Retarget is optional, unlike the first authorized acquisition.
                            val availableMs = ReceiverReplayWindow.remainingOptionalMs(receivedMs,SystemClock.elapsedRealtime(),
                                waitForEdge(refreshed.programmePositionMs,refreshed.programmePositionMs,
                                    REPLACEMENT_NEAR_CUT_MS - spentMs))
                            if (cache.coversCut(refreshedPlan)) {
                                // No optional work needed. Keep a verified resident
                                // successor eligible even if the fast budget expired.
                                queuedCut=refreshed
                                queuedPlan = refreshedPlan
                            } else if (availableMs > 0L) {
                                try {
                                    val factory = relayDataFactory(nextBody, preflight = true, startupMedia = true)
                                    withTimeoutOrNull(availableMs) {
                                        // The old edge is no longer the first writable cut. Cancel
                                        // only this candidate's LAN work. Join before reclaiming its
                                        // byte budget. Never cancel the incumbent player or grant.
                                        startupJob?.cancel()
                                        startupJob?.join()
                                        if (!ownsCandidate()) return@withTimeoutOrNull
                                        val budget = receiverReplayMotionBudget()
                                        if (ownsCandidate()) cache.prepareCut(refreshedPlan, factory, budget)
                                    }
                                    queuedCut = refreshed
                                    queuedPlan = refreshedPlan
                                    if (DiagnosticLogs.recording) {
                                        val resident = cache.coversCut(queuedPlan)
                                        Log.i("PitwallReceiver", "CAST_REPLAY_RETARGET automatic=$automaticCamera " +
                                                "protected=${request != null} " +
                                                "advanceUs=${refreshedPlan.programmeTimeUs - priorStage.programmeTimeUs} " +
                                            "wholeCutResident=$resident")
                                    }
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (error: Exception) {
                                    Log.i("PitwallReceiver", "CAST_REPLAY_RETARGET_SKIPPED type=${error.javaClass.simpleName}")
                                }
                                if (!ownsCandidate()) return@launch
                            }
                        }
                        val canQueue = if (continuation.resized || qualityRecovery || addingReservedCamera) {
                            // Only use the same authorized, adaptive hardware codec.
                            // Recheck after the LAN reads, before clipping the incumbent.
                            val fresh = replayContinuation(priorPlayer, candidateMetadata, continuation.expectedVideo,
                                reusableTimeline.manifest, finalGrant, 1f, continuous = true)
                            if (!ownsCandidate()) return@launch
                            fresh != null && fresh.resized == continuation.resized &&
                                fresh.atlas.generation == continuation.atlas.generation
                        } else true
                        require(!continuityRequired || canQueue) { "The receiver codec changed during camera preparation" }
                        requested = requestedPosition()
                        if (canQueue && !candidate.explicitlySought && requested.playing && requested.speed == 1f && priorPlayer.isPlaying &&
                            finalGrant === widevine && (request == null || retainedGrant?.coversContinuation(request) == true) &&
                            priorPlayer.totalBufferedDuration >= PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS &&
                            queuedCut.programmePositionMs - requested.positionMs >= leadMs &&
                            alignedCut(reusableTimeline, requested.positionMs, programme) == queuedCut &&
                            cache.coversCut(queuedPlan) &&
                            continuingProgrammeReady() &&
                            queueReplayCut(candidate, nextBody, continuation, reusableTimeline, queuedCut, programme,
                                cache, queuedPlan, leadMs * 1_000L)) {
                            startup = null
                            transferredTimeline = reusableTimeline
                            return@launch
                        }
                    }
                    val edge = if (continuityRequired || continuation?.resized == true) null
                    else alignedCut(reusableTimeline, requested.positionMs)?.takeIf {
                        startup?.coversCut(reusableTimeline.manifest, replayOrigin, it.programmePositionMs, programme) == true
                    }
                    if (edge != null) {
                        val cut = edge.programmePositionMs
                        val frameMs = priorPlayer.videoFormat?.frameRate?.takeIf { it.isFinite() && it > 0f }
                            ?.let { kotlin.math.ceil(1_000.0 / it).toLong().coerceIn(1L, REPLACEMENT_NEAR_CUT_MS) } ?: 40L
                        val aligned = kotlinx.coroutines.withTimeoutOrNull(REPLACEMENT_NEAR_CUT_MS) {
                            if (!awaitReplayEdge(priorPlayer, candidate, continuationId, edge, ::ownsCandidate))
                                return@withTimeoutOrNull null
                            requestedPosition().takeIf { next ->
                                next.playing && next.speed == 1f && next.positionMs in cut..(cut + frameMs) &&
                                    startup?.coversCut(reusableTimeline.manifest, replayOrigin, cut, programme) == true
                            }?.copy(positionMs = cut)
                        }
                        if (!ownsCandidate()) return@launch
                        requested = aligned ?: requestedPosition()
                        if (aligned != null) Log.i("PitwallReceiver", "CAST_REPLAY_NATIVE_CUT load=${candidate.id} positionMs=$cut")
                    }
                }
                // Never fall through to setMediaSource for a marked camera edit:
                // it can interrupt the incumbent while selecting a new track.
                if (continuityRequired) {
                    if (qualityRecovery) throw java.io.IOException("No uninterrupted receiver quality cut")
                    if (DiagnosticLogs.recording) Log.i("PitwallReceiver",
                        "CAST_CAMERA_RETAIN owner=PAIRED_RECEIVER live=$liveContinuation protected=${request != null} " +
                            "automatic=$automaticCamera resized=${continuation?.resized} previousIdr=UNAVAILABLE_PERIOD_HANDOFF")
                    throw java.io.IOException("No uninterrupted receiver camera cut")
                }
                preparedStartMs = replayOrigin?.let { origin -> inspectedTimeline?.position(origin, requested.positionMs) }
                require(replayOrigin == null || preparedStartMs != null) {
                    "The replacement relay no longer covers the current TV programme position"
                }
                if (continuation?.resized == true) {
                    val checkedSpeed = requested.speed
                    val rechecked = replayContinuation(continuation.owner, candidateMetadata, requireNotNull(nativeFormat),
                        requireNotNull(continuationManifest), finalGrant, checkedSpeed)
                    if (!ownsCandidate()) return@launch
                    requested = requestedPosition()
                    preparedStartMs = requireNotNull(inspectedTimeline).position(requireNotNull(replayOrigin), requested.positionMs)
                    require(rechecked?.resized == true && requested.speed == checkedSpeed && preparedStartMs != null) {
                        "The TV decoder or playback clock changed during atlas resizing"
                    }
                }
                if (!ownsCandidate()) return@launch
                require(!automaticCamera || continuingProgrammeReady()) { "The TV programme lost its replacement buffer reserve" }
                retainedGrant?.let {
                    require(it === widevine && it.coversContinuation(requireNotNull(request)) && continuation != null &&
                        sameGrantProgramme(continuationManifest)) {
                        "The TV's existing playback grant no longer matches the replacement"
                    }
                }
                val allowIncompleteMedia = replayOrigin == null ||
                    !automaticCamera && !candidate.explicitlySought && continuation != null &&
                    programme != null && sameQueuedProgramme(candidateMetadata, continuation.owner, programme) &&
                    !authorizationStarted && finalGrant === widevine &&
                    (request == null || retainedGrant?.coversContinuation(request) == true)
                val bytesStaged = startup?.seal(allowIncompleteMedia = allowIncompleteMedia) ?: 0
                early?.worker?.cancel()
                startupJob?.cancel()
                nextBody.put("time",requested.positionMs/1000.0).put("speed",requested.speed).put("volume",requested.volume)
                // Keep the incumbent demand and its sampled clock until commit.
                loadingJob=null // Do not cancel this coroutine inside stopPlayback.
                if (continuation != null) {
                    if (bytesStaged > 0) {
                        ownReplayStartup(requireNotNull(startup), bytesStaged)
                        startup = null
                    }
                    if (authorizationStarted) {
                        samePlayerPreviousAuthorization = widevine
                        widevine = owned
                        owned = null
                    } else continuationRollback = captureContinuationRollback(candidate.id, continuation.owner)
                    transferredTimeline = reusableTimeline
                    installReplayContinuation(continuation, nextBody, requested, requireNotNull(preparedStartMs), reusableTimeline)
                    return@launch
                }
                stopPlayback()
                ownedEpoch=loadEpoch
                beginRequestedLoad(nextBody,requested.playing,requested.speed,requested.volume)
                widevine=owned;secureOutput=owned?.secureOutput==true;owned=null
                if(secureOutput)window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (bytesStaged > 0) {
                    ownReplayStartup(requireNotNull(startup), bytesStaged)
                    startup = null
                }
                if (preparedStartMs != null)
                    Log.i("PitwallReceiver", "CAST_REPLAY_CONTINUATION_PREFLIGHT targetMs=${requested.positionMs} windowPositionMs=$preparedStartMs")
                startPlayer(nextBody, preparedStartMs)
            }catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
            catch(error:Exception){
                if(ownedEpoch==loadEpoch){
                    val retained = !authorizationStarted && retainedLoadRollback === rollback && priorConnection != null &&
                        retainReceiverProgramme(candidate, priorConnection, "Replacement not ready; previous playback retained")
                    if (!retained) fail(error.message?:"TV replacement preparation failed",candidate.id)
                }
            }finally{
                early?.worker?.cancel()
                accountJob?.cancel()
                startupJob?.cancel()
                if (optionalReplayWarmup === startupJob || optionalReplayWarmup === early?.worker) optionalReplayWarmup = null
                startup?.close()
                owned?.close()
                workingTimeline?.let { retireReceiverTimeline(it, attachedToPlayer = it === transferredTimeline) }
                if(ownedEpoch==loadEpoch)loadingJob=null
            }
        }
    }

    private fun ownReplayStartup(cache: ReceiverReplayStartup, bytes: Int) {
        replayStartupExpiry?.cancel()
        replayStartup?.close()
        replayStartup = cache
        replayStartupExpiry = lifecycleScope.launch {
            delay(ReceiverReplayStartup.MAX_AGE_MS)
            cache.close()
            if (replayStartup === cache) replayStartup = null
        }
        if (DiagnosticLogs.recording) Log.i("PitwallReceiver", "CAST_REPLAY_STARTUP_STAGED bytes=$bytes")
    }

    private fun nativeComposedRepresentation(metadata: JSONObject?): String? {
        val stream = metadata?.optJSONObject("pitwallStream") ?: return null
        return stream.optString("videoRepresentationId").takeIf { it.matches(NATIVE_REPLAY_REPRESENTATION) }
    }

    private fun replayDescriptor(owner: ExoPlayer, model: VideoScene, formatId: String,
                                 retainedInput: Long? = null, metadata: JSONObject? = null): InstalledAtlasDescriptor {
        val stream = metadata?.optJSONObject("pitwallStream")
        val codedWidth = stream?.optInt("codedWidth")?.takeIf { it >= model.atlasWidth } ?: model.atlasWidth
        val codedHeight = stream?.optInt("codedHeight")?.takeIf { it >= model.atlasHeight } ?: model.atlasHeight
        val sourceLabels = if (metadata?.optBoolean("pitwallReservedProgramme") == true) {
            val grant = ReceiverLicenseRequest.decode(metadata.getJSONObject("pitwallLicense"))
            listOf("channel-${grant.audioChannel}")
        } else (0 until model.sources).map { it.toString() }
        return InstalledAtlasDescriptor(owner, sourceLabels,
            model.atlasWidth, model.atlasHeight, codedWidth, codedHeight, model.atlasColumns,
            model.sourceCodedWidth, model.sourceCodedHeight, model.sourceDisplayWidth, model.sourceDisplayHeight,
            model.sourceRects, model.sourceFrameRate, formatId, retainedInput, encodedSlots = model.sources)
    }

    private data class ReplayContinuation(val owner: ExoPlayer, val atlas: InstalledAtlasDescriptor,
                                          val model: VideoScene, val expectedVideo: Format, val resized: Boolean = false)

    private fun matchesRelayVideo(expected: Format, actual: Format): Boolean =
        actual.id == expected.id && actual.sampleMimeType == expected.sampleMimeType && actual.codecs == expected.codecs &&
            actual.width == expected.width && actual.height == expected.height && actual.frameRate == expected.frameRate &&
            actual.drmInitData == expected.drmInitData

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun isClearReplayManifest(manifest: DashManifest): Boolean = manifest.periodCount == 1 &&
        manifest.getPeriod(0).adaptationSets.filter { it.type == C.TRACK_TYPE_AUDIO || it.type == C.TRACK_TYPE_VIDEO }
            .all { group -> group.representations.all { it.format.drmInitData == null } }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun replayContinuation(owner: ExoPlayer, metadata: JSONObject, format: Format, manifest: DashManifest,
                                           authorization: ReceiverWidevine?, speed: Float = owner.playbackParameters.speed,
                                           continuous: Boolean = metadata.optBoolean("pitwallAutomaticCamera") ||
                                               metadata.optBoolean("pitwallQualityRecovery")): ReplayContinuation? {
        if (player !== owner || isDirectPlayback() || decoderCount != 1 || samePlayerPreviousAuthorization != null ||
            owner.playerError != null || !renderingReported || receiverSourceAllocations == null) return null
        val fence = sceneCodecCorrelation?.atlasFence ?: return null
        val currentAtlas = fence.installedDescriptor() ?: return null
        val currentFormat = owner.videoFormat ?: return null
        val sameClearRoute = !secureOutput && widevine == null && authorization == null &&
            currentFormat.drmInitData == null && isClearReplayManifest(manifest)
        // Secure continuation requires a current TV-owned authorization and
        // the already-attached secure output.
        val sameSecureRoute = secureOutput && window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 &&
            widevine?.sessions != null && authorization?.secureOutput == true &&
            authorization.sessions != null && currentFormat.drmInitData != null && format.drmInitData != null
        val candidateId = nativeComposedRepresentation(metadata) ?: return null
        if ((!sameClearRoute && !sameSecureRoute) || !fence.canReinstallInput(currentAtlas) || currentAtlas.owner !== owner ||
            candidateId == currentAtlas.codecFormatId || candidateId != format.id || currentFormat.id != currentAtlas.codecFormatId ||
            currentFormat.sampleMimeType != format.sampleMimeType || currentFormat.codecs != format.codecs) return null
        val old = scene ?: return null
        val next = metadata.optJSONObject("pitwallScene")?.let(CastSceneProtocol::decode) ?: return null
        if (surfacePlayback(old, false) || surfacePlayback(next, false) ||
            next.atlasWidth != format.width || next.atlasHeight != format.height) return null
        if (!(currentFormat.width == currentAtlas.displayWidth && currentFormat.height == currentAtlas.displayHeight ||
                currentFormat.width == currentAtlas.codedWidth && currentFormat.height == currentAtlas.codedHeight)) return null
        // Crop positions and the number of visible cameras are compositor
        // state. The frame fence supplies the new validated crop map only
        // after Media3 outputs a frame from the new representation.
        val rate = format.frameRate.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: 0.0
        val atlas = replayDescriptor(owner, next.copy(sourceFrameRate = rate), candidateId, currentAtlas.generation, metadata)
        val resized = atlas.displayWidth != currentAtlas.displayWidth || atlas.displayHeight != currentAtlas.displayHeight ||
            atlas.codedWidth != currentAtlas.codedWidth || atlas.codedHeight != currentAtlas.codedHeight
        if (resized) {
            if (authorization !== widevine || currentFormat.drmInitData != format.drmInitData) return null
            val envelope = receiverCadence?.receiverEnvelope ?: return null
            val decoder = receiverDecoderName ?: return null
            val decoderSerial = videoDecoderSerial
            val secure = secureOutput
            val supported = withContext(Dispatchers.Default) {
                envelope.supports(applicationContext, decoder, secure, currentFormat, format, atlas.codedWidth, atlas.codedHeight,
                    speed, continuous = continuous)
            }
            if (!supported || owner !== player || owner.videoFormat != currentFormat ||
                decoderSerial != videoDecoderSerial || decoderCount != 1 ||
                secureOutput != secure || authorization !== widevine || receiverCadence?.receiverEnvelope !== envelope ||
                !fence.canReinstallInput(currentAtlas)) return null
        }
        val drawn = atlas.scene(next.width, next.height, next.windows)
        return ReplayContinuation(owner, atlas, drawn, format, resized)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun installReplayContinuation(continuation: ReplayContinuation, body: JSONObject,
                                          requested: PendingReceiverLoad.Snapshot, startMs: Long,
                                          prepared: PreparedReplayTimeline?) {
        val current = continuation.owner
        val data = relayDataFactory(body).let { replayStartup?.factory(it) ?: it }
        val custom = body.getJSONObject("metadata").getJSONObject("custom")
        val id = custom.getString("playbackId")
        val moving = prepared?.takeIf {
            requested.playing && requested.speed == 1f && current.isPlaying && !continuation.resized &&
                continuationRollback?.returning != true
        }?.let { MovingPreparedReplay(requested.positionMs, startMs, it.startUs) }
        val mediaItem = MediaItem.Builder().setMediaId(id).setUri(body.getString("url")).setMimeType(MimeTypes.APPLICATION_MPD).build()
        val candidate = if (prepared != null) {
            prepared.dataFactory.transport = data
            prepared.preflight.source
        } else nativeReceiverDashSource(data, mediaItem)
        val programmeSource = ReceiverProgrammeWindows.Source(candidate)
        val source = requireNotNull(receiverSourceAllocations).source(programmeSource,
            Media3SourceAllocationLedger.Kind.RECEIVER_MIXED)
        check(player === current && (decoderCount == 1 || continuationRollback?.returning == true && decoderCount == 0))
        continuationAudioBaseline = receiverProgrammeTrace?.takeIf { DiagnosticLogs.recording }?.snapshot()
        beginReplayContinuation(continuation, body, requested, requested.positionMs)
        movingPreparedReplay = moving
        receiverProgrammeSource = programmeSource
        if (moving == null) current.playWhenReady = false
        // The prepared period may start on the playback looper before the UI
        // receives its timeline. Silence it until the requested audio track is observed.
        applyReceiverVolume(current)
        current.setMediaSource(source, startMs)
        current.setPlaybackSpeed(requested.speed)
        current.prepare()
        if (continuation.resized) Log.i("PitwallReceiver", "CAST_REPLAY_RETAINED_ATLAS_RESIZE load=$id " +
            "coded=${continuation.atlas.codedWidth}x${continuation.atlas.codedHeight} fps=${continuation.atlas.frameRate}")
        awaitContinuationPicture(current, body)
        Log.i("PitwallReceiver", "CAST_REPLAY_REUSED_PLAYER load=$id targetMs=${requested.positionMs}")
    }

    private fun beginReplayContinuation(continuation: ReplayContinuation, body: JSONObject,
                                        requested: PendingReceiverLoad.Snapshot, verifyPositionMs: Long?,
                                        keepProgramme: Int? = null) {
        val current = continuation.owner
        val custom = body.getJSONObject("metadata").getJSONObject("custom")
        beginRequestedLoad(body, requested.playing, requested.speed, requested.volume)
        samePlayerReplayLoad = custom.getString("playbackId")
        continuationExpectedVideo = continuation.expectedVideo
        samePlayerDecoderSerial = videoDecoderSerial
        samePlayerReplayStartedMs = android.os.SystemClock.elapsedRealtime()
        movingPreparedReplay = null
        pendingReplayPositionMs = verifyPositionMs
        pendingAuthorization = null
        receiverProgrammeTrace?.observeCutReadAhead(false)
        retainedLoadRollback = null
        retainedLayoutRevision = 0L
        pendingRetainedLayout = null
        renderingReported = false
        picturePresented = false
        receiverCaptionReady = false
        receiverCaptionTracks = emptyList()
        receiverCaptionTrackCount = 0
        timingState.clear()
        receiverClockProbeGate.clear()
        timingReported = false
        handoffTimingDrawnEpoch = -1L
        val programme = NativeAudioControl.initialIndex(custom)
        pendingNativeAudio = programme.takeUnless { it == keepProgramme }
        nativeProgrammeAudio = programme != null
        confirmedNativeAudio = keepProgramme
        submittedNativeAudio = null
        if (keepProgramme == null) {
            current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .apply { pendingNativeAudio?.let { setPreferredAudioLabels(NativeAudioControl.representationId(it)) } }
                .build()
        }
        val correlation = requireNotNull(sceneCodecCorrelation)
        correlation.atlasFence.install(continuation.atlas, continuation.model, awaitTimeline = verifyPositionMs != null)
        installedScene = continuation.model
        scene = continuation.model
    }

    private fun awaitContinuationPicture(current: ExoPlayer, body: JSONObject) {
        val id = playbackId()
        loadingRequested = false
        continuationPictureWatch?.cancel()
        continuationPictureWatch = lifecycleScope.launch {
            delay(REPLACEMENT_PICTURE_DEADLINE_MS)
            if (samePlayerReplayLoad == id && playbackId() == id && !renderingReported &&
                player === current && !retiringFailedContinuation()) {
                if (!recoverReceiverContinuation("FIRST_PICTURE_TIMEOUT"))
                    fail("The TV did not submit a replacement picture", id)
            }
        }
        status = "Preparing the replacement cameras…"
        connection?.send(FcastProtocol.PLAY_UPDATE, JSONObject().put("generationTime", System.currentTimeMillis()).put("playData", body))
        sendPlayback()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun nativeReceiverDashSource(data: DataSource.Factory, item: MediaItem): DashMediaSource =
        DashMediaSource.Factory(data).apply {
            widevine?.sessions?.let { sessions -> setDrmSessionManagerProvider { sessions } }
        }.createMediaSource(item)

    private fun captureContinuationRollback(candidateId: String, current: ExoPlayer,
                                            resizeBaseline: QualityResizeBaseline? = null): ReceiverContinuationRollback? {
        val previous = playData ?: return null
        val priorScene = scene ?: return null
        val previousFormat = current.videoFormat ?: return null
        val owner = connection ?: return null
        val network = DefaultNetworkEpoch.snapshot().takeIf { it.known } ?: return null
        return ReceiverContinuationRollback(candidateId, JSONObject(previous.toString()), priorScene,
            displayedControllerPosition(), timingState.clockEpoch, retainedLayoutRevision, previousFormat, confirmedNativeAudio,
            current, owner, widevine, network, resizeBaseline)
    }

    private fun sameQueuedProgramme(next: JSONObject, current: ExoPlayer, programme: Int): Boolean {
        val past = playData?.optJSONObject("metadata")?.optJSONObject("custom") ?: return false
        val channel = past.optInt("pitwallProgrammeChannel", -1)
        val init = past.opt("pitwallProgrammeInitId") as? String ?: return false
        return channel > 0 && next.optInt("pitwallProgrammeChannel", -1) == channel && init.length == 43 &&
            next.opt("pitwallProgrammeInitId") == init && confirmedNativeAudio == programme &&
            pendingNativeAudio == null && isProgrammeSelected(current, programme)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun queueReplayCut(request: PendingReceiverLoad, body: JSONObject, continuation: ReplayContinuation,
                               ready: PreparedReplayTimeline, cut: ReceiverReplayWindow.AlignedCut,
                               programme: Int, cache: ReceiverReplayStartup, plan: ReceiverReplayStartup.CutResources,
                               schedulingMarginUs: Long): Boolean {
        val current = continuation.owner
        val next = body.getJSONObject("metadata").getJSONObject("custom")
        val originUs = ReceiverReplayWindow.programmeOriginUs(next.optJSONObject("pitwallStream")) ?: return false
        val expectedAudio = NativeAudioControl.programmeFormat(ready.manifest, programme) ?: return false
        val requested = request.snapshot()
        val runwayUs = cut.oldWindowEndUs - current.currentPosition * 1_000L - schedulingMarginUs
        if (queuedReplayCut != null || current.mediaItemCount != 1 || current.currentMediaItem?.mediaId != playbackId() ||
            current.repeatMode != Player.REPEAT_MODE_OFF || current.shuffleModeEnabled || !sameQueuedProgramme(next, current, programme) ||
            requested.volume != current.volume || runwayUs <= 0L) return false
        val trace = receiverProgrammeTrace ?: return false
        val checkedAtNs = System.nanoTime()
        val pcmLead = trace.cutPcmLeadUs(checkedAtNs, runwayUs * 1_000L) ?: return false
        if (pcmLead >= runwayUs) return false
        val qualityResize = next.optBoolean("pitwallQualityResize")
        val resizeBaseline = if (qualityResize)
            QualityResizeBaseline(videoDecoderSerial, programmeUnderruns, programmeTrackEvents, programmeSinkErrors, trace.snapshot())
        else null
        val rollback = captureContinuationRollback(request.id, current, resizeBaseline) ?: return false
        val incumbentSource = receiverProgrammeSource ?: return false
        // A matching timestamp alone does not bind the staged resources to
        // this candidate manifest, programme track and exact clock origin.
        if (!cache.matchesCut(plan, ready.manifest, originUs, cut, programme)) return false
        val original = incumbentSource.itemClip(current.getMediaItemAt(0))
        val candidateSource = ReceiverProgrammeWindows.Source(ready.preflight.source, cut.newWindowStartUs, queued = true)
        val source = requireNotNull(receiverSourceAllocations).source(candidateSource,
            Media3SourceAllocationLedger.Kind.RECEIVER_MIXED)
        val data = cache.factory(relayDataFactory(body))
        val incumbentCut = incumbentSource.prepareEndCut(original, cut.oldPeriodEndUs) {
            val nowNs = System.nanoTime()
            val elapsedUs = (nowNs - checkedAtNs) / 1_000L
            val remainingUs = runwayUs - elapsedUs
            remainingUs > 0L && DefaultNetworkEpoch.snapshot() == rollback.network &&
                trace.cutPcmLeadUs(nowNs, remainingUs * 1_000L)?.let { it < remainingUs } == true
        } ?: return false
        val bytes = cache.sealCut(plan) ?: run {
            incumbentSource.discardUnpostedEndCut(incumbentCut)
            return false
        }
        val queue = QueuedReplayCut(request, body, continuation, original, rollback, candidateSource, incumbentCut, cut,
            Math.addExact(ready.startUs, cut.newWindowStartUs), originUs, expectedAudio,
            videoDecoderSerial, android.os.SystemClock.elapsedRealtime())
        ownReplayStartup(cache, bytes)
        ready.dataFactory.transport = data
        continuationAudioBaseline = receiverProgrammeTrace?.takeIf { DiagnosticLogs.recording }?.snapshot()
        queuedReplayCut = queue
        try {
            current.addMediaSource(source)
            if (queuedReplayCut === queue) current.replaceMediaItem(0, incumbentCut.item)
        } catch (failure: Exception) {
            Log.w("PitwallReceiver", "CAST_REPLAY_QUEUE_FAILED type=${failure.javaClass.simpleName}")
            abortQueuedReplay(queue, "The TV could not queue the next camera")
        }
        if (queuedReplayCut !== queue) return true
        queuedReplayWatch = lifecycleScope.launch {
            val applied = kotlinx.coroutines.withTimeoutOrNull(REPLACEMENT_PICTURE_DEADLINE_MS) { incumbentCut.receipt.await() }
            if (queuedReplayCut === queue) trace.observeCutReadAhead(false)
            if (applied != true) {
                if (queuedReplayCut === queue) abortQueuedReplay(queue, "The current programme moved before the cut could be installed")
                return@launch
            }
            delay((queue.startedMs + REPLACEMENT_PICTURE_DEADLINE_MS - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            if (queuedReplayCut === queue) abortQueuedReplay(queue, "The next camera did not become ready")
        }
        Log.i("PitwallReceiver", "CAST_REPLAY_QUEUED_CUT load=${request.id} positionMs=${cut.programmePositionMs}")
        return true
    }

    private fun isProgrammeSelected(current: ExoPlayer, programme: Int): Boolean {
        val id = NativeAudioControl.representationId(programme)
        return current.currentTracks.groups.any { group -> group.type == C.TRACK_TYPE_AUDIO &&
            (0 until group.length).any { group.isTrackSelected(it) && group.getTrackFormat(it).id == id } }
    }

    private fun matchesQualityResizeBaseline(baseline: QualityResizeBaseline): Boolean =
        decoderCount == 1 && videoDecoderSerial == baseline.decoderSerial &&
            programmeUnderruns == baseline.underruns && programmeTrackEvents == baseline.trackEvents &&
            programmeSinkErrors == baseline.sinkErrors

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun queuedWindowMatches(queue: QueuedReplayCut, window: Timeline.Window): Boolean {
        val incumbent = queue.rollback
        if (player !== incumbent.owner || pendingAuthorization !== queue.request ||
            connection !== incumbent.connection || !approved || destroyed ||
            widevine !== incumbent.grant || DefaultNetworkEpoch.snapshot() != incumbent.network ||
            decoderCount != 1 || videoDecoderSerial != queue.decoderSerial ||
            incumbent.resizeBaseline?.let(::matchesQualityResizeBaseline) == false) return false
        val manifest = window.manifest as? DashManifest ?: return false
        val format = runCatching { nativeRelayVideoFormat(manifest) }.getOrNull() ?: return false
        val programme = queue.rollback.programmeIndex ?: return false
        return window.mediaItem.mediaId == queue.request.id && window.isSeekable &&
            window.positionInFirstPeriodUs == queue.candidatePeriodStartUs && window.defaultPositionUs == 0L &&
            matchesRelayVideo(queue.continuation.expectedVideo, format) &&
            NativeAudioControl.programmeFormat(manifest, programme) == queue.expectedAudio &&
            ReceiverReplayWindow.programmeStartsAt(manifest, queue.candidateOriginUs, queue.cut, programme) &&
            (if (secureOutput) widevine?.sessions != null && format.drmInitData != null else isClearReplayManifest(manifest))
    }

    private fun adoptQueuedReplay(queue: QueuedReplayCut, valid: Boolean) {
        val current = queue.continuation.owner
        if (queuedReplayCut !== queue || player !== current || pendingAuthorization !== queue.request) return
        queuedReplayCut = null
        queuedReplayWatch?.cancel(); queuedReplayWatch = null
        if (!valid) queue.incumbentCut.cancel()
        val requested = queue.request.snapshot(queue.cut.programmePositionMs)
        queue.body.put("time", requested.positionMs / 1_000.0).put("speed", requested.speed).put("volume", requested.volume)
        val programme = queue.rollback.programmeIndex?.takeIf { isProgrammeSelected(current, it) && valid }
        continuationRollback = queue.rollback
        // Leave the frame gate closed if the transition arrived on a different
        // timeline. Recovery can then restore the verified incumbent layout.
        beginReplayContinuation(queue.continuation, queue.body, requested,
            requested.positionMs.takeUnless { valid }, programme)
        samePlayerDecoderSerial = queue.decoderSerial
        samePlayerReplayStartedMs = queue.startedMs
        receiverProgrammeSource = queue.candidateSource
        if (!valid) {
            current.playWhenReady = false
            applyReceiverVolume(current)
            if (!recoverReceiverContinuation("QUEUED_WINDOW_CHANGED")) fail("The queued camera no longer matches the programme clock")
            return
        }
        if (current.currentMediaItemIndex > 0) current.removeMediaItems(0, current.currentMediaItemIndex)
        applyReceiverVolume(current)
        selectNativeAudio(current, current.currentTracks)
        if (player !== current || retiringFailedContinuation()) return
        updateReceiverCaptions(current, current.currentTracks)
        awaitContinuationPicture(current, queue.body)
    }

    private fun abortQueuedReplay(queue: QueuedReplayCut, reason: String) {
        val current = queue.continuation.owner
        if (queuedReplayCut !== queue || player !== current) return
        val timeline = current.currentTimeline
        val reachedCut = if (current.currentMediaItemIndex !in 0 until timeline.windowCount) true else {
            val window = timeline.getWindow(current.currentMediaItemIndex, Timeline.Window())
            current.currentPosition * 1_000L >= queue.cut.oldPeriodEndUs - window.positionInFirstPeriodUs
        }
        if (current.currentMediaItem?.mediaId != queue.rollback.previousLoad || current.playerError != null ||
            current.playbackState == Player.STATE_ENDED || reachedCut) {
            // The outgoing renderer can already have consumed its end marker.
            // Prepare the known incumbent again instead of reporting simple retention.
            adoptQueuedReplay(queue, valid = false)
            return
        }
        queuedReplayCut = null
        queuedReplayWatch?.cancel(); queuedReplayWatch = null
        queue.incumbentCut.cancel()
        val restored = runCatching {
            current.replaceMediaItem(0, queue.originalItem)
            if (current.mediaItemCount > 1) current.removeMediaItems(1, current.mediaItemCount)
        }.isSuccess
        reportContinuationAudio(queue.request.id, "QUEUE_CANCELLED")
        if (!restored || !retainReceiverProgramme(queue.request, queue.rollback.connection, reason))
            fail(reason, queue.request.id)
    }

    /** The sender retains the old relay until rendering is acknowledged.
     * Restore that exact load when a compatible candidate fails after install. */
    private fun recoverReceiverContinuation(reason: String): Boolean {
        val rollback = continuationRollback ?: return false
        val epoch = loadEpoch
        fun ownsRecovery() = continuationRollback === rollback && epoch == loadEpoch &&
            player === rollback.owner && connection === rollback.connection && approved && !destroyed &&
            widevine === rollback.grant
        fun current() = ownsRecovery() && DefaultNetworkEpoch.snapshot() == rollback.network
        if (rollback.returning || samePlayerReplayLoad != rollback.rejectedLoad || !current()) return false
        rollback.returning = true
        reportContinuationAudio(rollback.rejectedLoad, "RECOVERY")
        Log.w("PitwallReceiver", "CAST_REPLAY_OUTPUT_RECOVERY load=${rollback.rejectedLoad} reason=$reason")
        continuationRecoveryJob = lifecycleScope.launch {
            var prepared: PreparedReplayTimeline? = null
            var transferred = false
            try {
                val body = rollback.previousBody
                val metadata = body.getJSONObject("metadata").getJSONObject("custom")
                rollback.programmeIndex?.let { metadata.put("pitwallAudio", it) }
                val origin = metadata.getJSONObject("pitwallStream").getLong("originMs")
                val formatId = requireNotNull(nativeComposedRepresentation(metadata))
                val restored = prepareRelayReplayTimeline(body, relayDataFactory(body, preflight = true), rollback.owner, rollback.grant)
                prepared = restored
                if (!ownsRecovery() || playbackId() != rollback.rejectedLoad) return@launch
                require(current()) { "The TV network changed during programme recovery" }
                val format = nativeRelayVideoFormat(restored.manifest)
                val previousFormat = rollback.previousFormat
                require(format.id == formatId && format.id == previousFormat.id && format.sampleMimeType == previousFormat.sampleMimeType &&
                    format.codecs == previousFormat.codecs && format.width == previousFormat.width && format.height == previousFormat.height &&
                    format.drmInitData == previousFormat.drmInitData && (secureOutput || isClearReplayManifest(restored.manifest)))
                rollback.programmeIndex?.let { require(NativeAudioControl.containsProgramme(restored.manifest, it)) }
                val start = requireNotNull(restored.position(origin, rollback.positionMs))
                val previous = rollback.priorScene
                val atlas = replayDescriptor(rollback.owner, previous, formatId, previous.atlasGeneration, metadata)
                val requested = PendingReceiverLoad.Snapshot(rollback.positionMs, desiredPlaying, desiredSpeed, desiredVolume)
                body.put("time", requested.positionMs / 1_000.0).put("speed", requested.speed).put("volume", requested.volume)
                transferred = true
                installReplayContinuation(ReplayContinuation(rollback.owner, atlas,
                    atlas.scene(previous.width, previous.height, previous.windows), format), body, requested, start, restored)
                // The old load still owns its consumed serials after recovery.
                // Delayed SCENE retries must not re-arm a completed edit.
                retainedLayoutRevision = rollback.layoutRevision
                timingState.restorePlaybackEpoch(rollback.clockEpoch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (ownsRecovery()) fail("Could not restore the previous TV programme", rollback.rejectedLoad)
            } finally {
                prepared?.let { retireReceiverTimeline(it, attachedToPlayer = transferred) }
                if (continuationRollback === rollback) continuationRecoveryJob = null
            }
        }
        return true
    }

    private fun retiringFailedContinuation(): Boolean = continuationRollback?.let {
        it.returning && samePlayerReplayLoad == it.rejectedLoad
    } == true

    private fun retainReceiverProgramme(candidate: PendingReceiverLoad, owner: FcastConnection, message: String,
                                        cancelPendingJob: Boolean = false): Boolean {
        val rollback = retainedLoadRollback ?: return false
        val incumbent = rollback.owner
        if (!approved || destroyed || connection !== owner || owner.secureSession == null ||
            pendingAuthorization !== candidate || !rollback.entitlementUntouched || player !== incumbent ||
            incumbent.playerError != null ||
            (incumbent.playbackState != Player.STATE_READY && incumbent.playbackState != Player.STATE_BUFFERING)) return false
        val receipt = FcastProtocol.retainedLoadError(playbackId(), candidate.id, message) ?: return false

        ++loadEpoch
        val previousJob = loadingJob
        loadingJob = null
        pendingAuthorization = null
        receiverProgrammeTrace?.observeCutReadAhead(false)
        loadingRequested = false
        retainedLoadRollback = null
        if (cancelPendingJob) previousJob?.cancel()

        status = message
        val transport = candidate.retainedTransport(PendingReceiverLoad.Transport(
            rollback.playing, incumbent.playbackParameters.speed, incumbent.volume,
        ))
        desiredPlaying = transport.playing
        desiredSpeed = transport.speed
        desiredVolume = transport.volume
        incumbent.setPlaybackSpeed(transport.speed)
        incumbent.volume = transport.volume
        incumbent.playWhenReady = transport.playing
        // A track update may have arrived while the candidate held the load
        // fence. Reconcile only the restored direct owner, never its successor.
        val deferred = deferredDirectQualityLoad
        deferredDirectQualityLoad = null
        if (isDirectPlayback() && incumbent.currentMediaItem?.mediaId == playbackId())
            applyDirectQuality(incumbent, incumbent.currentTracks, explicit = deferred == playbackId())
        owner.send(FcastProtocol.ERROR, receipt)
        sendPlayback()
        return true
    }
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun selectNativeAudio(current: ExoPlayer, tracks: androidx.media3.common.Tracks) {
        val requested = pendingNativeAudio ?: return
        if (tracks.groups.isEmpty()) return
        val id = NativeAudioControl.representationId(requested)
        val choice = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) && group.getTrackFormat(it).id == id }
                .map { group to it }
        }.singleOrNull()
        if (choice != null) {
            val (group, index) = choice
            if (!group.isTrackSelected(index) && submittedNativeAudio != requested) {
                submittedNativeAudio = requested
                current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                    .setOverrideForType(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, listOf(index)))
                    .build()
                return // Acknowledge only an observed Media3 selection.
            }
        }
        val selected = choice?.let { (group, index) -> group.isTrackSelected(index) } == true
        if (!selected && confirmedNativeAudio == null) {
            // Track discovery and the explicit override can each update asynchronously.
            if (choice != null || current.playbackState != Player.STATE_READY) return
            if (!recoverReceiverContinuation("PROGRAMME_AUDIO_SELECTION"))
                fail("The TV could not select the requested programme audio")
            return
        }
        if (selected) confirmedNativeAudio = requested
        pendingNativeAudio = null; submittedNativeAudio = null
        if (selected) applyReceiverVolume(current)
        connection?.send(FcastProtocol.UI_CONTROL, NativeAudioControl.acknowledgment(playbackId(), requested, selected))
        Log.i("PitwallReceiver", "NATIVE_AUDIO_TRACK_SELECTION index=$requested selected=$selected")
        if (selected) reportRendering()
    }

    private fun applyReceiverVolume(current: ExoPlayer) {
        val waitingForWindow = samePlayerReplayLoad != null && pendingReplayPositionMs != null
        current.volume = if (waitingForWindow || nativeProgrammeAudio && confirmedNativeAudio == null) 0f else desiredVolume
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun applyDirectQuality(current: ExoPlayer, tracks: androidx.media3.common.Tracks, explicit: Boolean = false) {
        if (!isDirectPlayback() || player !== current || pendingAuthorization != null ||
            current.currentMediaItem?.mediaId != playbackId()) return
        val selector = receiverTrackSelector ?: return
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        val offers = groups.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.mapNotNull { index ->
                group.getTrackFormat(index).let { format ->
                    (format.width to format.height).takeIf { format.width > 0 && format.height > 0 }
                }
            }
        }.distinct()
        directQualityOffers = DirectQualityProtocol.encodeOffers(offers)
        val wanted = DirectQualityProtocol.manualHeight(directQuality, offers)
        val input = current.videoFormat
        val passiveUpgrade = !explicit && renderingReported && input?.sampleMimeType == MimeTypes.VIDEO_H265 &&
            wanted != null && wanted > (directActualInput?.second ?: 0)
        val choice = wanted?.let {
            DirectQualityProtocol.chooseTracks(groups, it, directQuality.maxWidth, passiveUpgrade)
        }
        val mapped = selector.currentMappedTrackInfo
        val grant = widevine
        val stableGrant = grant != null && if (secureOutput) {
            grant.secureOutput && grant.sessions != null &&
                window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        } else !grant.secureOutput && grant.sessions == null
        val indices = choice?.let { (group, exact) ->
            if (!stableGrant || isTclG09() || !group.isAdaptiveSupported || mapped == null) exact
            else DirectQualityProtocol.recoveryTracks(directQuality, exact,
                (0 until group.length).filter { group.isTrackSupported(it) }, secureOutput,
                group::getTrackFormat) { tracksInGroup ->
                (0 until mapped.rendererCount).any { renderer ->
                    if (mapped.getRendererType(renderer) != C.TRACK_TYPE_VIDEO) return@any false
                    val index = mapped.getTrackGroups(renderer).indexOf(group.mediaTrackGroup)
                    index >= 0 && mapped.getAdaptiveSupport(renderer, index, tracksInGroup) ==
                        androidx.media3.exoplayer.RendererCapabilities.ADAPTIVE_SEAMLESS
                }
            }
        }
        val seamless = choice != null && indices != null && indices != choice.second
        // A refresh may advertise a new, unrelated group. Never force a
        // passive upward HEVC change across decoder or authorization owners.
        if (passiveUpgrade && (!seamless || decoderCount != 1 || choice == null || indices == null ||
            !DirectQualityProtocol.retainsInput(choice.first, indices, input))) return
        directFit.qualityHeight = if (seamless) directQuality.targetHeight else 0
        // The generic Player builder does not expose DefaultTrackSelector's
        // strict constraint policy. Use the selector owned by this exact load.
        val params = selector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setMaxVideoSize(if (directQuality == VideoQuality.AUTO) 1920 else directQuality.maxWidth,
                if (directQuality == VideoQuality.AUTO) 1080 else directQuality.maxHeight)
            .setExceedVideoConstraintsIfNecessary(false)
            .apply {
                if (choice != null && indices != null)
                    setOverrideForType(androidx.media3.common.TrackSelectionOverride(choice.first.mediaTrackGroup, indices))
            }.build()
        if (params != selector.parameters) selector.parameters = params
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun relayDataFactory(body:JSONObject,preflight:Boolean=false, startupMedia:Boolean=false):DataSource.Factory{
        require(!startupMedia || preflight)
        val limit = if (startupMedia) ReceiverReplayStartup.MAX_MOTION_BYTES else MAX_RELAY_MANIFEST_BYTES
        val peer = requireNotNull(connection).socket.inetAddress
        val origin = ReceiverMediaPolicy.validate(body.getString("url"), peer)
        val tls = requireNotNull(connection?.secureSession)
        val pinnedHttp = receiverHttp.newBuilder()
            .sslSocketFactory(tls.socketFactory, tls.trustManager)
            .hostnameVerifier { host, _ -> host.equals(peer.hostAddress?.substringBefore('%'), true) }
            .apply { if(preflight)callTimeout(2L,java.util.concurrent.TimeUnit.SECONDS) }
            .build()
        val upstream = OkHttpDataSource.Factory(pinnedHttp)
        val scopedPitwallPeer = pitwallPeer
        val data = DataSource.Factory {
            val source = upstream.createDataSource()
            object : DataSource by source {
                private var remaining = limit

                override fun open(spec: DataSpec): Long {
                    ReceiverMediaPolicy.validateResource(spec.uri.toString(), peer, origin, scopedPitwallPeer)
                    remaining = limit
                    val length = source.open(spec)
                    if (preflight && length > remaining) {
                        throw java.io.IOException("Replacement relay resource exceeds its byte limit")
                    }
                    return length
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (!preflight) return source.read(buffer, offset, length)
                    val count = source.read(buffer, offset, minOf(length, remaining + 1))
                    if (count > remaining) throw java.io.IOException("Replacement relay resource exceeds its byte limit")
                    if (count > 0) remaining -= count
                    return count
                }
            }
        }
        return data
    }

    private class PreparedReplayTimeline(val manifest: DashManifest, val startUs: Long, val durationMs: Long,
                                        val owner: ExoPlayer, val grant: ReceiverWidevine?, val preflight: Media3TimelinePreflight,
                                        val dataFactory: ReceiverRelayTimelineDataSource) {
        fun position(originMs: Long, requestedMs: Long): Long? =
            ReceiverReplayWindow.startPositionMs(manifest, originMs, requestedMs, startUs)?.takeIf {
                durationMs == C.TIME_UNSET || it < durationMs
            }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun nativeRelayVideoFormat(manifest: DashManifest): Format {
        require(manifest.periodCount == 1) { "Expected one native relay period" }
        return requireNotNull(manifest.getPeriod(0).adaptationSets.singleOrNull { it.type == C.TRACK_TYPE_VIDEO }
            ?.representations?.singleOrNull()?.format) { "Expected one native relay video rendition" }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun requireNativeRelayVideoFormat(format: Format, protectedOffer: Boolean): Format {
        val supported = withContext(Dispatchers.Default) {
            ReceiverCodecSelector().offersVideoFormat(applicationContext, format, protectedOffer)
        }
        require(supported) { "The TV has no hardware decoder advertising the replacement video format" }
        return format
    }

    /** Read the replacement's Media3 timeline on the incumbent playback
     * looper, leaving the existing player attached. No new period or DRM
     * session is created by this metadata-only preparation. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun prepareRelayReplayTimeline(
        body: JSONObject, factory: DataSource.Factory, incumbent: ExoPlayer, grant: ReceiverWidevine?,
    ): PreparedReplayTimeline {
        require(body.getString("container").equals(MimeTypes.APPLICATION_MPD, ignoreCase = true) &&
            player === incumbent && unretiredTimelineOwner !== incumbent) {
            "The current TV player cannot preflight this replay timeline"
        }
        val id = body.getJSONObject("metadata").getJSONObject("custom").getString("playbackId")
        val item = MediaItem.Builder().setMediaId(id).setUri(body.getString("url")).setMimeType(MimeTypes.APPLICATION_MPD).build()
        val dataFactory = ReceiverRelayTimelineDataSource(factory)
        val source = DashMediaSource.Factory(dataFactory)
            .setDrmSessionManagerProvider { grant?.sessions ?: DrmSessionManager.DRM_UNSUPPORTED }.createMediaSource(item)
        val preflight = Media3TimelinePreflight(source, incumbent.playbackLooper,
            DefaultBandwidthMeter.getSingletonInstance(this))
        try {
            val ready = kotlinx.coroutines.withTimeoutOrNull(2_500L) { preflight.begin().await() } == true
            check(ready) { "Replacement relay timeline did not become ready" }
            val timeline = checkNotNull(preflight.preparedTimeline)
            val window = timeline.getWindow(0, Timeline.Window())
            val manifest = window.manifest as? DashManifest ?: error("Replacement relay has no parsed DASH manifest")
            return PreparedReplayTimeline(manifest, window.positionInFirstPeriodUs, window.durationMs,
                incumbent, grant, preflight, dataFactory)
        } catch (error: Throwable) {
            val retired = withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(1_500L) { preflight.retire().await() } == true
            }
            if (!retired) {
                if (player === incumbent) unretiredTimelineOwner = incumbent
                error.addSuppressed(java.io.IOException("Replacement relay timeline did not retire safely"))
            }
            throw error
        }
    }

    private suspend fun retireReceiverTimeline(prepared: PreparedReplayTimeline, attachedToPlayer: Boolean): Boolean =
        withContext(kotlinx.coroutines.NonCancellable) {
            val attached = attachedToPlayer && kotlinx.coroutines.withTimeoutOrNull(1_500L) {
                prepared.preflight.playerAttached.await() && player === prepared.owner &&
                    !prepared.owner.isReleased && prepared.owner.playerError == null &&
                    !prepared.owner.currentTimeline.isEmpty
            } == true
            val retired = kotlinx.coroutines.withTimeoutOrNull(1_500L) { prepared.preflight.retire().await() } == true
            if (!retired && player === prepared.owner) unretiredTimelineOwner = prepared.owner
            Log.i("PitwallReceiver", "TV_RELAY_TIMELINE_RETIRED attached=$attached retired=$retired")
            retired
        }

    /** Read and parse only the exact paired relay manifest. This does not
     * select tracks, allocate a decoder or open a license session. Use a
     * separately time-bounded client for this optional retained-load check. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun verifyRelayManifest(body:JSONObject,factory:DataSource.Factory):
        androidx.media3.exoplayer.dash.manifest.DashManifest? {
        val uri=android.net.Uri.parse(body.getString("url"))
        val response=app.grandvisor.tiled.CmafHttpReader(factory).read(DataSpec.Builder().setUri(uri).build(),
            MAX_RELAY_MANIFEST_BYTES, verifyEnd=true)
        try{
            return java.io.ByteArrayInputStream(response.bytes).use{stream->
                when(body.getString("container").lowercase()){
                    "application/dash+xml"->androidx.media3.exoplayer.dash.manifest.DashManifestParser().parse(uri,stream)
                    "application/x-mpegurl","application/vnd.apple.mpegurl"->{
                        androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser().parse(uri,stream)
                        null
                    }
                    else->error("Unsupported relay manifest type")
                }
            }
        }finally{response.bytes.fill(0)}
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun startPlayer(body: JSONObject, preparedStartMs: Long? = null) {
        check(player==null&&!receiverRetirementUnverified) { "Previous receiver decoder is not safely retired" }
        val custom = body.optJSONObject("metadata")?.optJSONObject("custom")
        val direct = custom?.optBoolean("pitwallDirect") == true
        submittedNativeAudio = null
        pendingNativeAudio = NativeAudioControl.initialIndex(custom)
        nativeProgrammeAudio = pendingNativeAudio != null
        confirmedNativeAudio = null
        receiverCaptionReady = false
        val data: DataSource.Factory = if (direct) requireNotNull(widevine).mediaHttp else relayDataFactory(body).let {
            val clearArchiveLoad = custom?.takeIf { it.has("pitwallClearArchive") }?.optString("playbackId")
            replayStartup?.factory(it) { read ->
                if (clearArchiveLoad != null && read.lastPathSegment?.endsWith(".m4s") == true && DiagnosticLogs.recording)
                    Log.i("PitwallReceiver", "CAST_REPLAY_EARLY step=VIDEO_USED load=$clearArchiveLoad route=ARCHIVE_HLS")
            } ?: it
        }
        val requestedScene = custom?.optJSONObject("pitwallScene")?.let(CastSceneProtocol::decode)
        val correlation = SceneCodecTimestampCorrelation()
        val nativeAtlas = nativeComposedRepresentation(custom) != null
        val baked = !direct && custom?.optBoolean("pitwallBaked") == true
        val surfaceProbe = if (baked && !secureOutput && widevine == null && pitwallPeer &&
            connection?.secureSession != null) BakedSurfaceProbe() else null
        bakedSurfaceProbe = surfaceProbe
        bakedSurfaceRevision = 0L
        val cadence = AdaptivePlaybackCadenceObserver(this, correlation).apply {
            composedSingle = requestedScene != null
            observeReceiverCodec = nativeAtlas
            bakedSurfaceProbe = surfaceProbe
        }
        val programmeTrace = if (nativeAtlas) ProgrammeSinkTrace() else null
        receiverProgrammeTrace = programmeTrace
        receiverVideoReads.clear()
        indexedVideoReads.clear()
        val renderers = ThinningRenderersFactory(this, cadence, programmeTrace).setEnableDecoderFallback(false)
            .setMediaCodecSelector(ReceiverCodecSelector())
        directFit.qualityHeight = 0
        val selector = if (direct) androidx.media3.exoplayer.trackselection.DefaultTrackSelector(
            this, TileFitSelectionFactory(directFit, directReceiver = true))
        else androidx.media3.exoplayer.trackselection.DefaultTrackSelector(this)
        if (direct) selector.parameters = selector.buildUponParameters()
            .setMaxVideoSize(if (directQuality == VideoQuality.AUTO) 1920 else directQuality.maxWidth,
                if (directQuality == VideoQuality.AUTO) 1080 else directQuality.maxHeight)
            .setExceedVideoConstraintsIfNecessary(false)
            .apply {
                if (isTclG09()) {
                    setPreferredVideoMimeTypes(MimeTypes.VIDEO_H264)
                    setForceHighestSupportedBitrate(true)
                }
            }.build()
        val receiverAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
        val sourceAllocations = app.grandvisor.Media3SourceAllocationLedger()
        receiverSourceAllocations = sourceAllocations
        val mediaFactory: androidx.media3.exoplayer.source.MediaSource.Factory = if (baked) {
            // MediaCodec AVC is not guaranteed to carry AUD NALs. The Media3
            // default HLS extractor does not detect access-unit boundaries.
            // Scope the change to authenticated clear baked AVC/AAC only.
            Log.i("PitwallReceiver", "BAKED_HLS_EXTRACTOR detectAccessUnits=true")
            androidx.media3.exoplayer.hls.HlsMediaSource.Factory(data).setExtractorFactory(BakedHlsExtractorFactory(surfaceProbe))
        } else DefaultMediaSourceFactory(data).apply { widevine?.sessions?.let { key -> setDrmSessionManagerProvider { key } } }
        val next = PitwallPlayerMemoryPolicy.build(
            ExoPlayer.Builder(this, renderers).setTrackSelector(selector)
                .setMediaSourceFactory(sourceAllocations.factory(mediaFactory,
                    app.grandvisor.Media3SourceAllocationLedger.Kind.RECEIVER_MIXED)),
            receiverAllocator, PitwallPlayerMemoryPolicy.Role.RECEIVER)
        val nextScene = requestedScene?.let { model ->
            val formatId = nativeComposedRepresentation(custom)
            val supportsRetainedInput = if (secureOutput) widevine?.sessions != null else widevine == null
            if (formatId != null && supportsRetainedInput && !surfacePlayback(model, direct)) {
                val atlas = replayDescriptor(next, model, formatId, metadata = custom)
                atlas.scene(model.width, model.height, model.windows).also { correlation.atlasFence.install(atlas, it) }
            } else model
        }
        activeReceiverAllocator = receiverAllocator
        app.grandvisor.Media3MemoryOwners.register(receiverAllocator, "receiver", sourceAllocations)
        receiverCadence = cadence
        receiverDisplayOwner = null
        sceneCodecCorrelation = correlation
        val codecReleaseTiming = CodecReleaseTiming()
        var lastCodecReleaseLogNs = 0L
        next.setVideoFrameMetadataListener(object : VideoFrameMetadataListener {
            override fun onVideoFrameAboutToBeRendered(
                presentationTimeUs: Long, releaseTimeNs: Long, format: Format,
                mediaFormat: MediaFormat?,
            ) {
                val now = System.nanoTime()
                correlation.atlasFence.codecFrame(format.id, format.width, format.height,
                    presentationTimeUs, releaseTimeNs, now)
                correlation.onCodecFrame(presentationTimeUs, releaseTimeNs, now, format.id)
                if (!DiagnosticLogs.recording) return
                codecReleaseTiming.record(presentationTimeUs, releaseTimeNs, now)
                if (now - lastCodecReleaseLogNs >= 5_000_000_000L) {
                    val sample = codecReleaseTiming.snapshotAndReset()
                    Log.i("PitwallReceiver", "RECEIVER_CODEC_RELEASE frames=${sample.frames} " +
                        "ptsBins13_19_23_30_45_100=${sample.ptsIntervals.compact()} " +
                        "plannedReleaseBins13_19_23_30_45_100=${sample.plannedReleaseIntervals.compact()} " +
                        "plannedLeadP95UpperMs=${sample.plannedReleaseLead.percentileUpperMs(95)} " +
                        "callbacksAfterReleaseTime=${sample.callbacksAfterPlannedRelease} physicalPresentation=NOT_MEASURED")
                    lastCodecReleaseLogNs = now
                }
            }
        })
        receiverTrackSelector = selector
        standardOwner = DirectPresentationOwner { old, replacement -> PlayerView.switchTargetView(next, old, replacement) }
        installedScene = nextScene
        scene = nextScene; player = next; active = true; generation++; renderingReported = false; decoderCount = 0
        var receiverAudioDecoders = 0
        val receiverLoads = app.grandvisor.Media3LoadLedger()
        fun updateReceiverMemoryOwner() {
            if (player !== next) return
            app.grandvisor.Media3MemoryOwners.update(receiverAllocator, "RECEIVER", decoderCount,
                receiverAudioDecoders, next.mediaItemCount,
                if (next.currentTracks.groups.any { it.isSelected })
                    next.totalBufferedDuration.coerceAtLeast(0) else -1L,
                -1L, receiverLoads.snapshot())
        }
        receiverMemorySnapshot = ::updateReceiverMemoryOwner
        next.addAnalyticsListener(object : AnalyticsListener {
            private fun playbackOf(event: AnalyticsListener.EventTime): String? =
                event.windowIndex.takeIf { it in 0 until event.timeline.windowCount }?.let { index ->
                    event.timeline.getWindow(index, Timeline.Window()).mediaItem.mediaId
                }

            override fun onLoadStarted(eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData) {
                if (player === next && mediaLoadData.dataType == C.DATA_TYPE_MEDIA)
                    receiverLoads.start(loadEventInfo.loadTaskId, mediaLoadData.trackType)
            }
            override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData) {
                if (player !== next) return
                receiverLoads.finish(loadEventInfo.loadTaskId, loadEventInfo.bytesLoaded)
                if (connection?.secureSession != null && mediaLoadData.dataType == C.DATA_TYPE_MEDIA &&
                    mediaLoadData.trackType == C.TRACK_TYPE_VIDEO && eventTime.mediaPeriodId != null &&
                    loadEventInfo.loadTaskId > 0L && loadEventInfo.bytesLoaded > 0L) {
                    val load = playbackOf(eventTime)?.takeIf { it.isNotBlank() } ?: return
                    val resource = ReceiverVideoRead.relayResource(loadEventInfo.responseHeaders, loadEventInfo.bytesLoaded)
                    val start = mediaLoadData.mediaStartTimeMs
                    val end = mediaLoadData.mediaEndTimeMs
                    if (resource != null && start >= 0 && end > start) {
                        if (indexedVideoReads.size >= 64) indexedVideoReads.removeFirst()
                        val period = eventTime.mediaPeriodId?.periodUid
                        if (period != null) indexedVideoReads.addLast(IndexedVideoRead(load, period, start, end, resource))
                    }
                    if (load !in receiverVideoReads) {
                        if (receiverVideoReads.size >= 4) receiverVideoReads.remove(receiverVideoReads.keys.first())
                        receiverVideoReads[load] = ReceiverVideoRead(loadEventInfo.loadTaskId,
                            loadEventInfo.elapsedRealtimeMs, loadEventInfo.bytesLoaded,
                            resource)
                    }
                }
            }
            override fun onLoadCanceled(eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData) {
                if (player === next) receiverLoads.finish(loadEventInfo.loadTaskId, loadEventInfo.bytesLoaded)
            }
            override fun onLoadError(eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
                error: java.io.IOException, wasCanceled: Boolean) {
                if (player === next && wasCanceled)
                    receiverLoads.finish(loadEventInfo.loadTaskId, loadEventInfo.bytesLoaded)
            }
            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializedTimestampMs: Long, initializationDurationMs: Long) {
                if (player !== next) return
                receiverAudioDecoders++
                updateReceiverMemoryOwner()
            }
            override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                if (player !== next) return
                receiverAudioDecoders = (receiverAudioDecoders - 1).coerceAtLeast(0)
                updateReceiverMemoryOwner()
            }
            override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime,
                config: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
                if (player === next) programmeTrackEvents++
            }
            override fun onAudioTrackReleased(eventTime: AnalyticsListener.EventTime,
                config: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
                if (player === next) programmeTrackEvents++
            }
            override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
                if (player === next) programmeSinkErrors++
            }
            override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int,
                                         bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                if (player !== next) return
                programmeUnderruns++
                val owner = playbackOf(eventTime)
                // The native atlas sink publishes recovery before this callback is posted.
                if (programmeTrace?.recovery?.active(SystemClock.elapsedRealtime()) != false) {
                    if (owner != null && owner == playbackId()) cancelOptionalReplayWarmup("AUDIO_UNDERRUN")
                    queuedReplayCut?.takeIf { queued -> owner == queued.rollback.previousLoad &&
                        next.currentMediaItem?.mediaId == owner }?.let {
                        abortQueuedReplay(it, "The current programme needed its buffer for playback")
                    }
                }
                if (DiagnosticLogs.recording) Log.w("PitwallReceiver", "RECEIVER_REPLAY_AUDIO_UNDERRUN " +
                    "load=${owner.orEmpty()} activeLoad=${playbackId()} candidate=${pendingAuthorization?.id.orEmpty()} " +
                    "elapsedMs=${eventTime.realtimeMs} bufferMs=$bufferSizeMs lastFeedMs=$elapsedSinceLastFeedMs")
            }
            override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                if (player !== next || !DiagnosticLogs.recording) return
                val owner = playbackOf(eventTime) ?: return
                if (owner == playbackId()) Log.i("PitwallReceiver", "RECEIVER_REPLAY_AUDIO_ADVANCING load=$owner " +
                    "elapsedMs=${eventTime.realtimeMs} positionMs=${eventTime.eventPlaybackPositionMs} " +
                    "volume=${next.volume} continuing=${samePlayerReplayLoad == owner}")
            }
            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime, format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                if (player !== next) return
                codecReleaseTiming.resetEpoch()
                if (direct) directActualInput = (format.width to format.height).takeIf {
                    format.width > 0 && format.height > 0
                }
                @Suppress("DEPRECATION")
                val displayHz = windowManager.defaultDisplay.refreshRate
                Log.i("PitwallReceiver", "VIDEO_FORMAT size=${format.width}x${format.height} " +
                    "fps=${format.frameRate} displayHz=$displayHz mime=${format.sampleMimeType}")
            }
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                if (player !== next) return
                correlation.reset()
                codecReleaseTiming.resetEpoch()
                decoderCount++
                videoDecoderSerial++
                receiverDecoderName = decoderName
                updateReceiverMemoryOwner()
                Log.i("PitwallReceiver", "VIDEO_DECODER_INIT name=$decoderName active=$decoderCount sources=${scene?.sources ?: 1}")
                if (decoderCount > 1) fail("Receiver allocated more than one video decoder")
            }
            override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                if (player !== next) return
                correlation.reset()
                codecReleaseTiming.resetEpoch()
                decoderCount = (decoderCount - 1).coerceAtLeast(0)
                if (decoderCount == 0) receiverDecoderName = null
                updateReceiverMemoryOwner()
                Log.i("PitwallReceiver", "VIDEO_DECODER_RELEASE name=$decoderName active=$decoderCount")
            }
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                if (player === next) Log.w("PitwallReceiver", "VIDEO_DROPPED frames=$droppedFrames elapsedMs=$elapsedMs positionMs=${controllerPosition()}")
            }
            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                if (player === next) correlation.atlasFence.installedDescriptor()?.let { atlas ->
                    if (PlanSTransitionEvidence.archiveFrameMatches(atlas.codecFormatId.orEmpty(), next.videoFormat?.id,
                            eventTime.mediaPeriodId != null && eventTime.mediaPeriodId == eventTime.currentMediaPeriodId))
                        correlation.atlasFence.acknowledgeOutput(output)
                }
                // For a scene, wait for the GLES output swap, not merely codec output to its texture.
                val view = standardView
                if (player === next && pendingAuthorization==null && view != null && standardOwner?.owns(view) == true &&
                    (scene == null || surfacePlayback(scene, direct)) &&
                    standardLifecycle.acknowledge(output, renderTimeMs)) {
                    if (eventTime.mediaPeriodId != null && eventTime.mediaPeriodId == eventTime.currentMediaPeriodId)
                        directHandoffFrame = DirectHandoffFrame((directHandoffFrame?.revision ?: 0L) + 1L,
                            standardLifecycle.generation, renderTimeMs, timingState.clockEpoch)
                    reportPicture()
                }
            }
        })
        val liveWindowRecovery = BakedLiveWindowRecoveryBudget()
        val originMs = custom?.optJSONObject("pitwallStream")?.optLong("originMs") ?: 0L
        val nativeHandoff = custom?.optBoolean("pitwallHandoffNative") == true
        pendingReplayPositionMs = if (preparedStartMs != null || nativeHandoff)
            (body.optDouble("time", 0.0) * 1_000L).toLong() else null
        next.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val queued = queuedReplayCut?.takeIf { it.continuation.owner === next && player === next } ?: return
                if (mediaItem?.mediaId != queued.request.id) return
                val timeline = next.currentTimeline
                if (timeline.windowCount != 2 || next.currentMediaItemIndex != 1) {
                    adoptQueuedReplay(queued, valid = false)
                    return
                }
                val window = timeline.getWindow(1, Timeline.Window())
                val outgoing = timeline.getWindow(0, Timeline.Window())
                val valid = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && !window.isPlaceholder &&
                    queued.incumbentCut.installed &&
                    outgoing.mediaItem.mediaId == queued.rollback.previousLoad && !outgoing.isPlaceholder &&
                    outgoing.durationUs > 0L &&
                    Math.addExact(outgoing.positionInFirstPeriodUs, outgoing.durationUs) == queued.cut.oldPeriodEndUs &&
                    queued.candidateSource.activePeriodStartUs == queued.candidatePeriodStartUs &&
                    queuedWindowMatches(queued, window)
                adoptQueuedReplay(queued, valid)
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (player !== next || timeline.isEmpty || retiringFailedContinuation()) return
                queuedReplayCut?.takeIf { it.continuation.owner === next }?.let { queued ->
                    if (timeline.windowCount == 2) {
                        val candidate = timeline.getWindow(1, Timeline.Window())
                        if (!candidate.isPlaceholder && !queuedWindowMatches(queued, candidate))
                            abortQueuedReplay(queued, "The queued camera window changed before playback")
                    }
                    return
                }
                val targetMs = pendingReplayPositionMs ?: return
                val window = timeline.getWindow(next.currentMediaItemIndex, Timeline.Window())
                if (window.isPlaceholder || window.mediaItem.mediaId != playbackId()) return
                // The relay may roll during decoder turnover or TV-owned authorization.
                // Validate the same race position against the manifest Media3 actually loaded.
                val manifest = window.manifest as? androidx.media3.exoplayer.dash.manifest.DashManifest
                if (samePlayerReplayLoad == playbackId()) {
                    val actual = manifest?.let { runCatching { nativeRelayVideoFormat(it) }.getOrNull() }
                    val expected = continuationExpectedVideo
                    val authorized = if (secureOutput) widevine?.sessions != null && actual?.drmInitData != null
                        else manifest?.let(::isClearReplayManifest) == true
                    if (!authorized || actual == null || expected == null || !matchesRelayVideo(expected, actual) ||
                        actual.id != scene?.codecFormatId ||
                        streamMetadata()?.optBoolean("live") == true && (!window.isLive() || !window.isSeekable)) {
                        if (!recoverReceiverContinuation("VIDEO_IDENTITY")) fail("The replacement replay changed its video identity or protection")
                        return
                    }
                }
                val retainedOrigin = streamMetadata()?.optLong("originMs") ?: originMs
                val startMs = manifest?.let {
                    ReceiverReplayWindow.startPositionMs(it, retainedOrigin, targetMs, window.positionInFirstPeriodUs)
                }
                if (startMs == null || window.durationMs != C.TIME_UNSET && startMs >= window.durationMs) {
                    if (!recoverReceiverContinuation("WINDOW_COVERAGE"))
                        fail("The replacement relay no longer covers the requested TV replay position")
                    return
                }
                val moving = movingPreparedReplay.also { movingPreparedReplay = null }
                if (moving != null && targetMs == moving.targetMs && desiredSpeed == 1f) {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - samePlayerReplayStartedMs
                    if (window.positionInFirstPeriodUs != moving.windowStartUs ||
                        !ReceiverTimeline.continuedPreparedPosition(moving.startMs, startMs, next.currentPosition, elapsed)) {
                        next.playWhenReady = false
                        if (!recoverReceiverContinuation("MOVING_WINDOW_CHANGED"))
                            fail("The replacement relay moved during the TV camera change")
                        return
                    }
                } else if (next.currentPosition != startMs) {
                    if (nativeHandoff || samePlayerReplayLoad == playbackId()) {
                        picturePresented = false
                        correlation.reset()
                        codecReleaseTiming.resetEpoch()
                    }
                    next.seekTo(startMs)
                }
                if (samePlayerReplayLoad == playbackId()) {
                    val atlas = correlation.atlasFence.installedDescriptor() ?: return
                    if (atlas.owner !== next || !correlation.atlasFence.confirmTimeline(atlas)) return
                }
                pendingReplayPositionMs = null
                applyReceiverVolume(next)
                next.playWhenReady = desiredPlaying
                Log.i("PitwallReceiver", "CAST_REPLAY_CONTINUATION targetMs=$targetMs windowPositionMs=$startMs")
                reportRendering()
                sendPlayback()
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                if (player !== next || retiringFailedContinuation()) return
                if(pendingAuthorization!=null){updateReceiverMemoryOwner();return}
                if (next.currentMediaItem?.mediaId != playbackId()) return
                if (direct) applyDirectQuality(next, tracks)
                selectNativeAudio(next, tracks)
                if (player !== next) return
                updateReceiverCaptions(next, tracks)
                updateReceiverMemoryOwner()
                Log.i("PitwallReceiver", "CC_TRACKS count=$receiverCaptionTrackCount")
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (player !== next || pendingAuthorization!=null || pendingReplayPositionMs != null ||
                    reason != Player.DISCONTINUITY_REASON_SEEK && reason != Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) return
                val target = controllerPosition()
                pendingRetainedLayout = null
                timingState.onSeek(target + oldPosition.positionMs - newPosition.positionMs, target)
                correlation.reset()
                codecReleaseTiming.resetEpoch()
                sendPlayback()
            }

            override fun onPlaybackParametersChanged(parameters: androidx.media3.common.PlaybackParameters) {
                if (player === next && pendingAuthorization==null && desiredSpeed != parameters.speed) {
                    correlation.reset()
                    codecReleaseTiming.resetEpoch()
                    desiredSpeed = parameters.speed
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== next || retiringFailedContinuation()) return
                queuedReplayCut?.takeIf { it.continuation.owner === next }?.let {
                    abortQueuedReplay(it, "The queued camera could not be played")
                    return
                }
                // The retained picture is a previous load, not the incoming
                // authorization owner. Never recover, fail or cancel the new
                // request in response to an obsolete player's network error.
                // Its decoder remains subject to normal confirmed retirement.
                if(pendingAuthorization!=null){
                    Log.w("PitwallReceiver","RETAINED_LOAD_ERROR code=${error.errorCodeName}")
                    return
                }
                if (recoverReceiverContinuation(error.errorCodeName)) return
                if (liveWindowRecovery.tryRecover(error.errorCode, isBakedPlayback(), android.os.SystemClock.elapsedRealtime())) {
                    Log.w("PitwallReceiver", "BAKED_LIVE_WINDOW_RECOVERY generation=$generation")
                    next.seekToDefaultPosition()
                    next.prepare()
                    sendPlayback()
                } else fail("TV playback failed: ${error.errorCodeName}")
            }
            override fun onVideoSizeChanged(size: VideoSize) {
                if (player !== next || pendingAuthorization!=null || retiringFailedContinuation() ||
                    size.width <= 0 || size.height <= 0) return
                val model = scene ?: return
                if (samePlayerReplayLoad != null && next.videoFormat?.id != model.codecFormatId) return
                if (direct) {
                    scene = model.copy(atlasWidth = size.width, atlasHeight = size.height, atlasColumns = 1,
                        sourceCodedWidth = size.width, sourceCodedHeight = size.height,
                        sourceDisplayWidth = size.width, sourceDisplayHeight = size.height)
                } else if (size.width != model.atlasWidth || size.height != model.atlasHeight) {
                    if (!recoverReceiverContinuation("VIDEO_DIMENSIONS")) fail("Video dimensions do not match the phone layout")
                }
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (player !== next || retiringFailedContinuation()) return
                updateReceiverMemoryOwner()
                Log.i("PitwallReceiver", "GC_RECEIVER_ALLOCATOR generation=$generation state=$state " +
                    "media3InUseBytes=${receiverAllocator.totalBytesAllocated} media3FreePoolBytes=${receiverAllocator.unusedBytesAllocated}")
                sendPlayback()
                if(pendingAuthorization!=null)return
                if (state == Player.STATE_READY) {
                    liveWindowRecovery.ready()
                    if (confirmedNativeAudio == null) selectNativeAudio(next, next.currentTracks)
                    reportRendering()
                } else liveWindowRecovery.notReady()
                if (state == Player.STATE_ENDED) stopPlayback()
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player === next && pendingAuthorization==null) { overtakePlaying=isPlaying; sendPlayback() }
            }
        })
        next.trackSelectionParameters = next.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .setPreferredTextLanguage(CaptionPolicy.textLanguage(captionLanguage, "en"))
            .setSelectUndeterminedTextLanguage(captionsOn)
            .apply { pendingNativeAudio?.let { setPreferredAudioLabels(NativeAudioControl.representationId(it)) } }
            .build()
        val ownSource = if (direct) requireNotNull(widevine).source else null
        val mediaUri = ownSource?.url ?: body.getString("url")
        val mime = if (ownSource == null) body.getString("container") else if (ManifestProtocol.fromUrl(mediaUri) == ManifestProtocol.HLS || ownSource.streamType.contains("HLS", true)) "application/x-mpegURL" else "application/dash+xml"
        val item = MediaItem.Builder().setMediaId(playbackId()).setUri(mediaUri).setMimeType(mime).build()
        val start = if (nativeHandoff || direct && custom?.optBoolean("pitwallHandoffLiveEdge") == true) null
            else preparedStartMs ?: app.grandvisor.cast.CastRecoveryPolicy.receiverStartPosition(
            body.optJSONObject("metadata")?.optJSONObject("custom")?.optBoolean("pitwallBaked") == true,
            (body.optDouble("time", 0.0) * 1000).toLong(), originMs)
        if (nativeAtlas && !direct && MimeTypes.APPLICATION_MPD.equals(mime, ignoreCase = true)) {
            val programmeSource = ReceiverProgrammeWindows.Source(nativeReceiverDashSource(data, item))
            receiverProgrammeSource = programmeSource
            val source = sourceAllocations.source(programmeSource,
                Media3SourceAllocationLedger.Kind.RECEIVER_MIXED)
            if (start == null) next.setMediaSource(source) else next.setMediaSource(source, start)
        } else if (start == null) next.setMediaItem(item) else next.setMediaItem(item, start)
        next.setPlaybackSpeed(desiredSpeed)
        applyReceiverVolume(next)
        next.playWhenReady = pendingReplayPositionMs == null && desiredPlaying
        loadingRequested = false
        next.prepare()
        playData = body
        status = "Loading ${nextScene?.sources ?: 1} feed${if (nextScene?.sources == 1) "" else "s"}…"
        connection?.send(FcastProtocol.PLAY_UPDATE, JSONObject().put("generationTime", System.currentTimeMillis()).put("playData", body))
        sendPlayback()
    }

    private fun reportPicture() {
        if (samePlayerReplayLoad != null) return
        picturePresented = true
        reportRendering()
    }

    private fun reportReceiverScene(current: ExoPlayer, viewGeneration: Int, submitted: VideoScene) {
        if (current === player && generation == viewGeneration && scene === submitted &&
            submitted.atlasGeneration != 0L && sceneCodecCorrelation?.atlasFence?.ownsScene(submitted) == true) {
            pairedDraw = submitted to app.grandvisor.cast.motionLanes(submitted)
        }
        val load = samePlayerReplayLoad
        if (load != null && load == playbackId() && current === player && generation == viewGeneration &&
            current.currentMediaItem?.mediaId == load && scene === submitted &&
            sceneCodecCorrelation?.atlasFence?.installedDescriptor()?.let { atlas ->
                atlas.owner === current && atlas.sourceRevision == submitted.sourceRevision &&
                    atlas.codecFormatId == current.videoFormat?.id
            } == true) {
            picturePresented = true
            reportRendering()
        }
        reportRetainedLayout(current, viewGeneration, submitted)
    }

    private fun reportRetainedLayout(current: ExoPlayer, viewGeneration: Int, submitted: VideoScene) {
        val (model, receipt, observation) = pendingRetainedLayout ?: return
        if (model !== submitted || model.submissionRevision != receipt.revision || scene !== model || player !== current || generation != viewGeneration ||
            !active || !renderingReported || pendingAuthorization != null || decoderCount != 1 ||
            receipt.playbackId != playbackId() || current.currentMediaItem?.mediaId != receipt.playbackId) return
        val owner = connection?.takeIf { it.secureSession != null } ?: return
        val acceptedNs = observation.receivedNs
        pendingRetainedLayout = null
        val epoch = observation.epoch
        if (!observation.ownedBy(owner,viewGeneration) || timingState.clockEpoch != epoch ||
            receipt.revision != retainedLayoutRevision) return
        owner.send(FcastProtocol.UI_CONTROL, receipt.packet()
            .put("bufferedMs", current.totalBufferedDuration.coerceIn(0L, 60_000L)))
        val correlation = sceneCodecCorrelation
        val generationAtDraw = correlation?.presentationGeneration
        val baseline = correlation?.latestSubmittedFrame()?.latchNs ?: 0L
        if (correlation != null && current.isPlaying) lifecycleScope.launch {
            var first: Long? = null
            var firstNs = 0L
            var lastLatch = maxOf(baseline, acceptedNs)
            val deadline = System.nanoTime() + 1_440_000_000L
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) return@launch
                val frame = kotlinx.coroutines.withTimeoutOrNull((remaining + 999_999L) / 1_000_000L) {
                    correlation.awaitSubmissionAfter(lastLatch, generationAtDraw ?: return@withTimeoutOrNull null)
                } ?: return@launch
                if (System.nanoTime() >= deadline || System.nanoTime()-acceptedNs !in 0L..15_000_000_000L ||
                    generation != viewGeneration || model !== scene || player !== current ||
                    receipt.revision != retainedLayoutRevision || receipt.playbackId != playbackId() ||
                    connection !== owner || !active || !current.isPlaying || decoderCount != 1 ||
                    pendingAuthorization != null || sceneCodecCorrelation !== correlation ||
                    timingState.clockEpoch != epoch || correlation.presentationGeneration != generationAtDraw) return@launch
                if (frame.generation != generationAtDraw || frame.latchNs <= lastLatch) return@launch
                lastLatch = frame.latchNs
                // A period change can reuse both a decoder and PTS values.
                // Bind both draws to the current load and installed source map.
                if (current.currentMediaItem?.mediaId != receipt.playbackId) return@launch
                val format = current.videoFormat ?: return@launch
                if (model.atlasGeneration != 0L) {
                    val descriptor = correlation.atlasFence.installedDescriptor() ?: return@launch
                    if (descriptor.owner !== current || !correlation.atlasFence.ownsScene(model) ||
                        correlation.activeEpochFor(descriptor) != generationAtDraw) return@launch
                }
                if (!observation.matchesSample(model, format.id, frame.formatId, format.width, format.height)) {
                    first = null
                    continue
                }
                if (frame.ptsUs < 0) continue
                val before = first
                if (before == null || frame.ptsUs < before || frame.ptsUs-before > 1_000_000L) {
                    first = frame.ptsUs
                    firstNs = System.nanoTime()
                } else if (frame.ptsUs > before) {
                    val counters=current.videoDecoderCounters?.also { it.ensureUpdated() }
                    val audioEnabled = current.volume > 0f && current.audioFormat != null
                    val sink = receiverProgrammeTrace?.takeIf { DiagnosticLogs.recording && audioEnabled }?.snapshot()
                    val moving=observation.addContinuity(receipt.packet(),videoDecoderSerial,programmeUnderruns,
                        counters,counters?.droppedBufferCount,sink)
                    app.grandvisor.cast.MotionAtlas(model).addTo(moving)
                    owner.send(FcastProtocol.UI_CONTROL, moving.put("action","retainedLayoutMoving")
                        .put("receiverFirstNs",firstNs-acceptedNs)
                        .put("receiverMotionNs",System.nanoTime()-acceptedNs)
                        .put("lanes",app.grandvisor.cast.motionLanes(model))
                        .put("videoDecoders",decoderCount)
                        .put("audioEnabled",audioEnabled)
                        .put("firstPtsUs",before).put("nextPtsUs",frame.ptsUs))
                    return@launch
                }
            }
        }
        Log.i("PitwallReceiver", "RETAINED_LAYOUT_SUBMITTED load=${receipt.playbackId} " +
            "revision=${receipt.revision} windows=${receipt.visibleWindows} decoderCount=$decoderCount physicalPresentation=NOT_MEASURED")
    }

    private fun reportRendering() {
        if (!active || renderingReported || pendingAuthorization!=null || pendingReplayPositionMs != null ||
            retiringFailedContinuation()) return
        // Media3 can present its first picture while the replacement is still
        // buffering. Keep the sender programme until playback is ready as well.
        if (player?.playbackState != Player.STATE_READY) return
        if (!NativeAudioControl.canConfirmPicture(picturePresented, nativeProgrammeAudio,
                confirmedNativeAudio, pendingNativeAudio)) return
        val qualityRollback = continuationRollback?.takeIf { !it.returning && it.rejectedLoad == samePlayerReplayLoad }
        qualityRollback?.resizeBaseline?.let { baseline ->
            val after = receiverProgrammeTrace?.snapshot()
            if (!matchesQualityResizeBaseline(baseline) ||
                ProgrammeSinkTrace.verdict(baseline.pcm, after) != "ADVANCING" ||
                after?.optLong("pcmGapsOver20ms") != baseline.pcm.optLong("pcmGapsOver20ms")) {
                if (!recoverReceiverContinuation("QUALITY_RESIZE_CONTINUITY"))
                    fail("The TV could not retain the programme through the quality update", playbackId())
                return
            }
        }
        renderingReported = true
        val retainedPlayerLoad = samePlayerReplayLoad
        retainedPlayerLoad?.let { load ->
            samePlayerReplayLoad = null
            continuationExpectedVideo = null
            reportContinuationAudio(load, "FIRST_PICTURE")
            continuationPictureWatch?.cancel(); continuationPictureWatch = null
            val rollback = continuationRollback
            continuationRollback = null
            if (rollback?.returning == true && load == rollback.previousLoad) {
                val restored = FcastProtocol.retainedLoadError(rollback.previousLoad, rollback.rejectedLoad,
                    "Previous TV programme restored after a camera change failed")
                if (restored == null || connection !== rollback.connection || !rollback.connection.send(FcastProtocol.ERROR, restored)) {
                    fail("Could not confirm restoration of the TV programme", rollback.rejectedLoad)
                    return
                }
                Log.i("PitwallReceiver", "CAST_REPLAY_OUTPUT_RECOVERED load=$load")
            }
            val elapsed = android.os.SystemClock.elapsedRealtime() - samePlayerReplayStartedMs
            Log.i("PitwallReceiver", "CAST_REPLAY_REUSED_PLAYER_READY load=$load elapsedMs=$elapsed live=${streamMetadata()?.optBoolean("live") == true} " +
                "retainedCodec=${samePlayerDecoderSerial == videoDecoderSerial} active=$decoderCount")
            samePlayerPreviousAuthorization?.let { previous ->
                samePlayerPreviousAuthorization = null
                runCatching { previous.close() }.onFailure {
                    receiverRetirementUnverified = true
                    Log.e("PitwallReceiver", "RECEIVER_RELEASE_FAILED owner=previous-DRM type=${it.javaClass.simpleName}")
                }
            }
        }
        if (retainedPlayerLoad == null) showReceiverControls()
        status = if (scene == null) "Playing on this TV" else "Playing ${scene!!.sources} feeds in the phone layout"
        val model = scene
        Log.i("PitwallReceiver", "SCENE_RENDERING_CONFIRMED sources=${model?.sources ?: 1} " +
            "windows=${model?.windows?.size ?: 1} atlas=${model?.atlasWidth ?: 0}x${model?.atlasHeight ?: 0} " +
            "renderer=${if (surfacePlayback(model, isDirectPlayback())) "DIRECT_SURFACE" else if (secureOutput) "PROTECTED_GLES" else "CLEAR_GLES"} " +
            "videoDecoders=$decoderCount")
        if (pitwallPeer) connection?.send(FcastProtocol.RENDERING, JSONObject().put("sources", scene?.sources ?: 1)
            .put("playbackId", playbackId()).apply {
                if (model != null && !isDirectPlayback() && !isBakedPlayback()) {
                    put("sourceCrops", CastSceneProtocol.sourceCrops(model))
                }
            })
        val custom = playData?.optJSONObject("metadata")?.optJSONObject("custom")
        val requestedCameraMotion = custom?.optBoolean("pitwallCameraMotion") == true
        val archiveCameraMotion = requestedCameraMotion && custom?.has("pitwallClearArchive") == true &&
            !secureOutput && !isDirectPlayback() && !isBakedPlayback()
        if (model != null && (archiveCameraMotion ||
                nativeProgrammeAudio && (custom?.optBoolean("pitwallAutomaticCamera") == true || requestedCameraMotion)))
            sampleCameraStart(model)
    }

    /** Two actual post-render submissions can precede the one-second
     * heartbeat. Observe only this camera load. No video or audio work
     * waits for the samples, and dropped telemetry uses the normal heartbeat. */
    private fun sampleCameraStart(model: VideoScene) {
        val owner = connection?.takeIf { it.secureSession != null } ?: return
        val current = player ?: return
        val correlation = sceneCodecCorrelation ?: return
        val atlas = correlation.atlasFence.installedDescriptor() ?: return
        val frameEpoch = correlation.activeEpochFor(atlas) ?: return
        val load = playbackId()
        val clock = timingState.clockEpoch
        val baseline = System.nanoTime()
        lifecycleScope.launch {
            withTimeoutOrNull(700L) {
                var lastLatch = baseline
                var firstPts = -1L
                while (true) {
                    val frame = correlation.awaitSubmissionAfter(lastLatch,frameEpoch) ?: return@withTimeoutOrNull
                    if (frame.latchNs <= lastLatch || frame.generation != frameEpoch ||
                        scene !== model || current !== player || connection !== owner || load != playbackId() ||
                        clock != timingState.clockEpoch || pendingAuthorization != null || !renderingReported ||
                        correlation !== sceneCodecCorrelation || correlation.activeEpochFor(atlas) != frameEpoch ||
                        current.currentMediaItem?.mediaId != load || decoderCount != 1) return@withTimeoutOrNull
                    lastLatch = frame.latchNs
                    if (pairedDraw?.first !== model || !current.isPlaying || frame.formatId != atlas.codecFormatId ||
                        frame.ptsUs < 0L ||
                        (firstPts >= 0L && frame.ptsUs - firstPts < 40_000L)) continue
                    if (!publishPlayback(sampleOnly = true)) continue
                    if (firstPts >= 0L) return@withTimeoutOrNull
                    firstPts = frame.ptsUs
                }
            }
        }
    }

    private fun reportContinuationAudio(load: String, stage: String) {
        val before = continuationAudioBaseline.also { continuationAudioBaseline = null } ?: return
        if (!DiagnosticLogs.recording) return
        val after = receiverProgrammeTrace?.snapshot() ?: return
        val verdict = ProgrammeSinkTrace.verdict(before, after)
        Log.i("PitwallReceiver", "CAST_REPLAY_PROGRAMME_SINK load=$load stage=$stage verdict=$verdict " +
            "before=$before after=$after")
    }

    private fun observeBakedSurface(body: JSONObject) {
        val owner = connection?.takeIf { it.secureSession != null } ?: return
        val current = player ?: return
        val probe = bakedSurfaceProbe ?: return
        val metadata = playData?.optJSONObject("metadata")?.optJSONObject("custom") ?: return
        val load = playbackId()
        val clockId = metadata.optString("pitwallBakedClockId")
        val revision = body.optLong("layoutRevision", -1L)
        val start = body.optLong("startPtsUs", -1L)
        val end = body.optLong("endPtsUs", -1L)
        val epoch = timingState.clockEpoch
        val decoder = videoDecoderSerial
        val surface = standardLifecycle.generation
        fun currentSurface() = player === current && connection === owner && playbackId() == load &&
            current.currentMediaItem?.mediaId == load && timingState.clockEpoch == epoch &&
            videoDecoderSerial == decoder && decoderCount == 1 && standardLifecycle.surface != null &&
            standardLifecycle.generation == surface && bakedSurfaceProbe === probe &&
            active && renderingReported && pendingAuthorization == null && current.isPlaying && !secureOutput
        if (!currentSurface() || !isBakedPlayback() || load.isBlank() || clockId.isBlank() ||
            body.optString("playbackId") != load || body.optString("clockId") != clockId ||
            body.optLong("clockEpoch", -1L) != epoch || revision <= bakedSurfaceRevision ||
            start !in 0L..604_800_000_000L || end !in (start + 1L)..(start + 4_000_000L)) return
        bakedSurfaceRevision = revision
        val receipt = probe.arm(start,end,System.nanoTime())
        lifecycleScope.launch {
            val result = try {
                withTimeoutOrNull(15_000L) { receipt.await() } ?: return@launch
            } finally {
                probe.cancel(receipt)
            }
            if (revision != bakedSurfaceRevision || !currentSurface()) return@launch
            owner.send(FcastProtocol.UI_CONTROL, JSONObject().put("action","bakedSurfaceMoving")
                .put("playbackId",load).put("bakedClockId",clockId).put("layoutRevision",revision)
                .put("clockEpoch",epoch).put("visibleWindows",1).put("videoDecoders",decoderCount)
                .put("firstPtsUs",result.firstPtsUs).put("nextPtsUs",result.nextPtsUs)
                .put("receiverFirstNs",result.firstNs).put("receiverMotionNs",result.motionNs))
        }
    }

    private fun alignOutputHandoff(body: JSONObject) {
        val current = player ?: return
        val load = body.optString("playbackId")
        val ticket = body.optString("ticket")
        val direct = surfacePlayback(scene, isDirectPlayback())
        if (connection?.secureSession == null || !active || !renderingReported || pendingAuthorization != null ||
            load.isBlank() || load != playbackId() || ticket.isBlank() || ticket.length > 80 ||
            current.currentMediaItem?.mediaId != load || scene == null ||
            current.duration <= 0 || !current.isCurrentMediaItemSeekable) return
        val target = (number(body, "time", 0.0, 604_800.0) * 1000L).toLong()
        val seek = ReceiverTimeline.handoffSeek(target, streamMetadata()?.getLong("originMs"),
            windowOffsetMs(current), current.duration) ?: return
        val previousGeneration = if (direct) directHandoffFrame?.revision ?: return
            else sceneCodecCorrelation?.presentationGeneration ?: return
        pendingHandoffAlignment = HandoffAlignment(load, ticket, previousGeneration, timingState.clockEpoch,
            android.os.SystemClock.elapsedRealtime(), direct)
        current.seekTo(seek)
    }

    private fun reportOutputHandoffAlignment(current: ExoPlayer) {
        val alignment = pendingHandoffAlignment ?: return
        val owner = connection?.takeIf { it.secureSession != null } ?: return
        if (alignment.loadId != playbackId() || current.currentMediaItem?.mediaId != alignment.loadId ||
            !active || pendingAuthorization != null || current.playbackState != Player.STATE_READY || decoderCount != 1 ||
            timingState.clockEpoch <= alignment.beforeClockEpoch) return
        val frameGeneration = if (alignment.direct) directHandoffFrame?.takeIf {
            it.revision > alignment.beforeSeekGeneration && it.surfaceGeneration == standardLifecycle.generation &&
                standardLifecycle.surface != null && it.renderedAtMs >= alignment.requestedAtMs &&
                it.clockEpoch == timingState.clockEpoch
        }?.revision else {
            val correlation = sceneCodecCorrelation ?: return
            correlation.latestSubmittedFrame()?.takeIf {
                it.generation > alignment.beforeSeekGeneration && it.generation == correlation.presentationGeneration
            }?.generation
        }
        if (frameGeneration == null) return
        if (!owner.send(FcastProtocol.UI_CONTROL, JSONObject().put("action", "outputHandoffAligned")
                .put("playbackId", alignment.loadId).put("ticket", alignment.ticket)
                .put("clockEpoch", timingState.clockEpoch).put("positionMs", controllerPosition())
                .put("frameGeneration", frameGeneration))) return
        pendingHandoffAlignment = null
    }

    private fun reportHandoffTimingDraw(current: ExoPlayer, rows: Int, cars: Int) {
        val options = playData?.optJSONObject("metadata")?.optJSONObject("custom")?.optJSONObject("pitwallHandoffTiming") ?: return
        val owner = connection ?: return
        val epoch = timingState.clockEpoch
        val sequence = timingState.drawnFrameSequence ?: return
        val load = playbackId()
        if (!active || !timingPeer || player !== current || handoffTimingDrawnEpoch == epoch ||
            (options.optBoolean("tower") && rows <= 0) || (options.optBoolean("map") && cars <= 0)) return
        val viewGeneration = generation
        window.decorView.post {
            if (!active || !timingPeer || generation != viewGeneration || player !== current || connection !== owner ||
                playbackId() != load || timingState.clockEpoch != epoch || handoffTimingDrawnEpoch == epoch ||
                timingState.drawnFrameSequence != sequence || pendingAuthorization != null) return@post
            if (owner.send(FcastProtocol.TIMING, JSONObject().put("kind", "handoffDrawn").put("playbackId", load)
                    .put("clockEpoch", epoch).put("sequence", sequence).put("rows", rows).put("cars", cars))) {
                handoffTimingDrawnEpoch = epoch
            }
        }
    }

    private fun applyOutputHandoffVolume(body: JSONObject) {
        val owner = connection?.takeIf { it.secureSession != null } ?: return
        val current = player ?: return
        val load = body.optString("playbackId")
        val ticket = body.optString("ticket")
        if (!active || !renderingReported || pendingAuthorization != null || pendingHandoffAlignment != null ||
            load.isBlank() || load != playbackId() || ticket.isBlank() || ticket.length > 80 ||
            current.currentMediaItem?.mediaId != load || current.playbackState != Player.STATE_READY) return
        val requested = number(body, "volume", 0.0, 1.0).toFloat()
        outputHandoffVolumeTicket = ticket
        desiredVolume = requested
        applyReceiverVolume(current)
        current.createMessage { _, _ ->
            lifecycleScope.launch {
                if (player === current && connection === owner && load == playbackId() &&
                    pendingAuthorization == null && outputHandoffVolumeTicket == ticket && current.volume == requested)
                    owner.send(FcastProtocol.UI_CONTROL, JSONObject().put("action", "outputHandoffVolumeApplied")
                        .put("playbackId", load).put("ticket", ticket).put("volume", requested))
            }
        }.setLooper(current.playbackLooper).send()
    }
    private fun showReceiverControls() {
        controlsVisible = true
        controlsJob?.cancel()
        controlsJob = lifecycleScope.launch { delay(4_000); if (!receiverControlsFocused && !captionSettingsMenu) controlsVisible = false }
    }
    // A whole-picture single feed needs no GPU atlas extraction. The native video surface
    // handles buffer presentation while Compose draws the overlays above it.
    private fun surfacePlayback(model: app.grandvisor.scene.VideoScene?, direct: Boolean): Boolean =
        direct || (model != null && model.sources == 1 && model.windows.size == 1 &&
            model.atlasWidth == model.sourceDisplayWidth && model.atlasHeight == model.sourceDisplayHeight)

    private fun playbackId() = playData?.optJSONObject("metadata")?.optJSONObject("custom")?.optString("playbackId").orEmpty()
    private fun isDirectPlayback() = playData?.optJSONObject("metadata")?.optJSONObject("custom")?.optBoolean("pitwallDirect") == true
    private fun streamMetadata() = playData?.optJSONObject("metadata")?.optJSONObject("custom")?.optJSONObject("pitwallStream")
    private val timelineWindow = Timeline.Window()
    private var indexedTimeline: Timeline? = null
    private var indexedWindow = -1
    private var indexedWindowOffset = 0L
    private fun windowOffsetMs(current: ExoPlayer): Long {
        val timeline = current.currentTimeline
        if (timeline.isEmpty) {
            indexedTimeline = null
            indexedWindow = -1
            return 0L
        }
        val index = current.currentMediaItemIndex
        if (indexedTimeline !== timeline || indexedWindow != index) {
            indexedWindowOffset = timeline.getWindow(index, timelineWindow).positionInFirstPeriodMs
            indexedTimeline = timeline
            indexedWindow = index
        }
        return indexedWindowOffset
    }

    /** Pending protocol LOAD position and current visible video clock differ.
     * Only the control channel describes the pending candidate. */
    private fun displayedControllerPosition(): Long {
        val current = player ?: return 0
        val origin = streamMetadata()?.getLong("originMs") ?: return current.currentPosition
        return ReceiverTimeline.position(origin, windowOffsetMs(current), current.currentPosition)
    }
    private fun controllerPosition(): Long =
        pendingAuthorization?.snapshot()?.positionMs ?: pendingReplayPositionMs ?: displayedControllerPosition()
    private fun controllerSeek(targetMs: Long) {
        queuedReplayCut?.let { abortQueuedReplay(it, "Camera change cancelled by a seek") }
        pendingAuthorization?.let{it.seek(targetMs);sendPlayback();return}
        if (pendingReplayPositionMs != null) {
            pendingReplayPositionMs = targetMs.coerceIn(0L, 604_800_000L)
            sendPlayback()
            return
        }
        if (streamMetadata() != null) connection?.send(FcastProtocol.UI_CONTROL,
            JSONObject().put("action", "seek").put("time", targetMs / 1000.0).put("playbackId", playbackId()))
        else player?.let { it.seekTo(ReceiverTimeline.seek(targetMs, it.duration)) }
    }

    private fun setReceiverPlaying(playing: Boolean) {
        if (!playing) queuedReplayCut?.let { abortQueuedReplay(it, "Camera change cancelled by pause") }
        desiredPlaying = playing
        val candidate = pendingAuthorization
        candidate?.playing = playing
        if (playing && (pendingReplayPositionMs != null ||
                candidate != null && retainedLoadRollback?.checkingReplacement != true)) return
        player?.playWhenReady = playing
    }

    private fun sendPlayback() { publishPlayback(sampleOnly = false) }

    private fun publishPlayback(sampleOnly: Boolean): Boolean {
        if (!approved) return false
        if (!sampleOnly) {
            receiverMemorySnapshot?.invoke()
            earlyReplayPreparation?.let { early ->
                if (!ownsEarlyReplay(early) || early.incumbent.playbackState != Player.STATE_READY ||
                    early.incumbent.totalBufferedDuration < PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS) retireEarlyReplay()
            }
        }
        pendingAuthorization?.let{pendingLoad->
            if (sampleOnly) return false
            val incumbent = retainedLoadRollback?.owner?.takeIf { player === it }
            if (incumbent?.playWhenReady == true && optionalReplayWarmup?.isActive == true) {
                val bufferedMs = incumbent.totalBufferedDuration
                if (incumbent.playbackState != Player.STATE_READY || bufferedMs < PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS)
                    cancelOptionalReplayWarmup("PROGRAMME_RESERVE", bufferedMs)
            }
            val requested=pendingLoad.snapshot()
            // No old-player duration, wall clock, captions, codec metadata,
            // or rendering acknowledgement may be reported for this load.
            return connection?.send(FcastProtocol.PLAYBACK_UPDATE,JSONObject()
                .put("generationTime",System.currentTimeMillis())
                .put("playbackId",pendingLoad.id)
                .put("state",if(requested.playing)1 else 2)
                .put("time",requested.positionMs/1000.0)
                .put("duration",0.0).put("speed",requested.speed)
                .put("buffering",true).put("finished",false).apply {
                    retainedLoadRollback?.takeIf { it.checkingReplacement && it.entitlementUntouched && player === it.owner }?.let {
                        val incumbent = it.owner
                        val buffering = incumbent.playbackState == Player.STATE_BUFFERING
                        if (incumbent.playerError == null &&
                            (incumbent.playbackState == Player.STATE_READY || buffering)) {
                            val duration = streamMetadata()?.optLong("durationMs") ?: incumbent.duration
                            put("retainedProgramme", JSONObject().put("playbackId", playbackId())
                                .put("clockEpoch", timingState.clockEpoch)
                                .put("state", if (incumbent.playWhenReady) 1 else 2)
                                .put("time", displayedControllerPosition().coerceAtLeast(0L) / 1_000.0)
                                .put("duration", duration.coerceAtLeast(0L) / 1_000.0)
                                .put("speed", incumbent.playbackParameters.speed)
                                .put("buffering", buffering))
                        }
                    }
                }) == true
        }
        val current = player
        if (!sampleOnly && current != null) reportOutputHandoffAlignment(current)
        val preparing = loadingRequested || pendingReplayPositionMs != null
        val positionMs = controllerPosition().coerceAtLeast(0L)
        fun statusPacket() = JSONObject().put("generationTime", System.currentTimeMillis())
            .put("playbackId", playData?.optJSONObject("metadata")?.optJSONObject("custom")?.optString("playbackId").orEmpty())
            .put("clockEpoch", timingState.clockEpoch)
            .put("state", if (preparing) if (desiredPlaying) 1 else 2 else if (!active || current?.playbackState == Player.STATE_ENDED) 0 else if (current?.playWhenReady == true) 1 else 2)
            .put("time", if (loadingRequested) (playData?.optDouble("time", 0.0) ?: 0.0).coerceAtLeast(0.0)
                else positionMs / 1000.0)
            .put("duration", (streamMetadata()?.optLong("durationMs") ?: current?.duration ?: 0L).coerceAtLeast(0L) / 1000.0)
            .put("speed", current?.playbackParameters?.speed ?: 1f)
            .put("buffering", preparing || current?.playbackState == Player.STATE_BUFFERING)
            .put("finished", current?.playbackState == Player.STATE_ENDED)
            .put("captionTracks", CaptionTrackProtocol.encode(receiverCaptionTracks)).apply {
                val id = playbackId()
                if (active && !preparing && id.isNotEmpty()) {
                    current?.takeIf { it.playbackState == Player.STATE_READY }?.let {
                        put("bufferedMediaMs", it.totalBufferedDuration.coerceIn(0L, 60_000L))
                    }
                    current?.videoDecoderCounters?.let { counters ->
                        counters.ensureUpdated()
                        put("decoderReceipt", ReceiverDecoderReceipt(id,timingState.clockEpoch,generation,
                            android.os.SystemClock.elapsedRealtime(),decoderCount,
                            counters.renderedOutputBufferCount,counters.droppedBufferCount).json())
                    }
                    val correlation = sceneCodecCorrelation
                    val descriptor = correlation?.atlasFence?.installedDescriptor()
                    val archiveDraw = !nativeProgrammeAudio && !secureOutput &&
                        !isDirectPlayback() && !isBakedPlayback()
                    if (correlation != null && descriptor != null && current != null &&
                        connection?.secureSession != null && (nativeProgrammeAudio || archiveDraw) && renderingReported) {
                        val archiveAudioObserved = archiveDraw && descriptor.owner === current &&
                            current.currentMediaItem?.mediaId == id && current.audioFormat != null
                        val audioObserved = nativeProgrammeAudio || archiveAudioObserved
                        put(if (archiveDraw) "archiveDrawSample" else "programmeSample",JSONObject()
                            .put("ptsUs",correlation.atlasFence.installedSubmissionUs(descriptor) ?: -1L)
                            .put("audible",current.isPlaying && current.volume > 0f &&
                                (archiveAudioObserved || nativeProgrammeAudio && confirmedNativeAudio != null))
                            .put("dropsAudio",if (audioObserved) programmeUnderruns else -1L)
                            .put("sinkErrors",if (audioObserved) programmeSinkErrors else -1L)
                            .put("trackEvents",if (audioObserved) programmeTrackEvents else -1L)
                            .put("breaks",correlation.outputBreaks)
                            .put("decoderSerial",videoDecoderSerial).apply {
                                val draw = pairedDraw
                                if (draw != null && draw.first === scene && descriptor.owner === current &&
                                    descriptor.sourceRevision == draw.first.sourceRevision &&
                                    current.currentMediaItem?.mediaId == id && current.videoFormat?.id == descriptor.codecFormatId) {
                                    correlation.activeEpochFor(descriptor)?.let { epoch ->
                                        put("frameGeneration",epoch)
                                        put("sourceRevision",descriptor.sourceRevision)
                                        put("lanes",draw.second)
                                        put("videoRead",receiverVideoReads[id]?.json())
                                    }
                                }
                            })
                    }
                    val nativeHandoff = playData?.optJSONObject("metadata")?.optJSONObject("custom")
                        ?.optBoolean("pitwallHandoffNative") == true
                    if (nativeHandoff && current != null && current.isCurrentMediaItemSeekable && current.duration > 0) {
                        val start = ReceiverTimeline.position(streamMetadata()?.getLong("originMs"), windowOffsetMs(current), 0)
                        val end = Math.addExact(start, current.duration)
                        if (start >= 0L && end in (start + 1L)..604_800_000L)
                            put("handoffNativeWindow", JSONObject().put("startMs", start).put("endMs", end))
                    }
                }
                streamMetadata()?.takeIf { it.has("wallClockBaseMs") }?.let {
                    put("wallClockMs", Math.addExact(it.getLong("wallClockBaseMs"), positionMs))
                }
                if (isDirectPlayback()) {
                    put("directQualityOffers", directQualityOffers)
                    put("directQualityRequested", directQuality.targetHeight)
                    directActualInput?.let { (w, h) -> put("directQualityActual", org.json.JSONArray().put(w).put(h)) }
                }
                if (isDirectPlayback() && current != null && !current.currentTimeline.isEmpty &&
                    current.currentMediaItemIndex in 0 until current.currentTimeline.windowCount) {
                    val window=current.currentTimeline.getWindow(current.currentMediaItemIndex, Timeline.Window())
                    val start=window.windowStartTimeMs
                    if (!window.isPlaceholder && start != C.TIME_UNSET) {
                        put("wallClockMs", start + positionMs)
                        if (current.isCurrentMediaItemLive && current.isCurrentMediaItemSeekable)
                            put("seekableLiveWindow", true)
                    }
                }
                if (active && !preparing && isBakedPlayback() && current != null &&
                    current.isCurrentMediaItemSeekable && current.duration > 0 && !current.currentTimeline.isEmpty &&
                    current.currentMediaItemIndex in 0 until current.currentTimeline.windowCount) {
                    val window = current.currentTimeline.getWindow(current.currentMediaItemIndex, Timeline.Window())
                    val clockId = playData?.optJSONObject("metadata")?.optJSONObject("custom")
                        ?.optString("pitwallBakedClockId").orEmpty()
                    val playlist = (window.manifest as? androidx.media3.exoplayer.hls.HlsManifest)?.mediaPlaylist
                    val head = playlist?.segments?.firstOrNull()
                    if (!window.isPlaceholder && window.mediaItem.mediaId == id && clockId.isNotBlank() &&
                        playlist != null && head != null && head.url == "view-${playlist.mediaSequence}.ts" &&
                        head.relativeStartTimeUs == 0L) {
                        put("bakedClock", JSONObject().put("id", clockId).put("mediaSequence", playlist.mediaSequence))
                    }
                }
            }
        if (sampleOnly) return connection?.tryPlaybackSample(::statusPacket) == true
        val sent = connection?.send(FcastProtocol.PLAYBACK_UPDATE, statusPacket()) == true
        connection?.send(FcastProtocol.VOLUME_UPDATE, JSONObject().put("generationTime", System.currentTimeMillis()).put("volume", current?.volume ?: 1f))
        return sent
    }

    private fun cancelOptionalReplayWarmup(reason: String, bufferedMs: Long? = null) {
        retireEarlyReplay()
        val work = optionalReplayWarmup?.takeIf { it.isActive } ?: return
        optionalReplayWarmup = null
        work.cancel()
        if (DiagnosticLogs.recording) Log.i("PitwallReceiver", "CAST_REPLAY_STARTUP_YIELDED " +
            "load=${playbackId()} candidate=${pendingAuthorization?.id.orEmpty()} reason=$reason bufferedMs=$bufferedMs")
    }
    private fun stopPlayback() {
        bakedSurfaceProbe?.cancel()
        bakedSurfaceProbe = null
        retireEarlyReplay()
        ++loadEpoch
        loadingRequested = false
        queuedReplayCut?.incumbentCut?.cancel()
        queuedReplayCut = null
        queuedReplayWatch?.cancel(); queuedReplayWatch = null
        receiverProgrammeSource = null
        pendingAuthorization=null
        receiverProgrammeTrace?.observeCutReadAhead(false)
        pendingReplayPositionMs = null
        samePlayerReplayLoad = null
        continuationExpectedVideo = null
        movingPreparedReplay = null
        receiverDecoderName = null
        continuationAudioBaseline = null
        receiverProgrammeTrace = null
        receiverVideoReads.clear()
        indexedVideoReads.clear()
        continuationRollback = null
        continuationRecoveryJob?.cancel(); continuationRecoveryJob = null
        continuationPictureWatch?.cancel(); continuationPictureWatch = null
        receiverSourceAllocations = null
        unretiredTimelineOwner = null
        replayStartupExpiry?.cancel(); replayStartupExpiry = null
        replayStartup?.close(); replayStartup = null
        optionalReplayWarmup?.cancel(); optionalReplayWarmup = null
        outputHandoffMuteTicket = null
        outputHandoffVolumeTicket = null
        pendingHandoffAlignment = null
        directHandoffFrame = null
        retainedLoadRollback=null
        loadingJob?.cancel(); loadingJob = null
        controlsJob?.cancel(); controlsJob = null
        receiverControlsFocused = false; captionSettingsMenu = false
        active = false
        timingState.clear(); receiverClockProbeGate.clear(); timingReported = false; lastTimingHealthAtMs = -1L
        handoffTimingDrawnEpoch = -1L
        receiverCaptionTracks = emptyList(); receiverCaptionTrackCount = 0
        deferredDirectQualityLoad = null
        directQuality = VideoQuality.AUTO; directQualityOffers = org.json.JSONArray(); directActualInput = null
        pendingNativeAudio = null; submittedNativeAudio = null
        val clearScene = sceneView.also { sceneView = null }
        val protectedScene = protectedSceneView.also { protectedSceneView = null }
        val correlation = sceneCodecCorrelation.also { sceneCodecCorrelation = null }
        standardView = null
        val standard = standardOwner.also { standardOwner = null }
        val previous = player.also { player = null }
        receiverMemorySnapshot = null
        receiverTrackSelector = null
        val previousAuthorization = widevine.also { widevine = null }
        val previousReplayAuthorization = samePlayerPreviousAuthorization.also { samePlayerPreviousAuthorization = null }
        val previousAllocator = activeReceiverAllocator.also { activeReceiverAllocator = null }
        fun retire(owner: String, release: () -> Unit) {
            try { release() }
            catch (error: Exception) {
                Log.e("PitwallReceiver", "RECEIVER_RELEASE_FAILED owner=$owner type=${error.javaClass.simpleName}")
            }
        }
        // Scene release detaches the codec producer on this application looper.
        // A failed scene retirement must not retain the player or its DRM owner.
        retire("clear-scene") { clearScene?.release() }
        retire("protected-scene") { protectedScene?.release() }
        retire("correlation") { correlation?.shutdown() }
        receiverCadence?.activeDisplayId = -1
        receiverCadence = null
        receiverDisplayOwner = null
        retire("standard-lifecycle") { standardLifecycle.close() }
        retire("standard-view") { standard?.close() }
        var playerReleased = false
        retire("player") { previous?.releaseWithCodecConfirmation(); playerReleased = true }
        // A throwing release is not evidence of zero active decoders.
        // Fail closed instead of opening another codec in this activity.
        if(previous!=null&&!playerReleased)receiverRetirementUnverified=true
        retire("allocator") { previousAllocator?.let { app.grandvisor.Media3MemoryOwners.retire(it, playerReleased) } }
        retire("DRM") { previousAuthorization?.close() }
        retire("previous-DRM") { previousReplayAuthorization?.close() }
        if (!receiverRetirementUnverified) {
            secureOutput = false
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        installedScene = null
        retainedLayoutRevision = 0L
        pendingRetainedLayout = null
        pairedDraw = null
        scene = null; playData = null; renderingReported = false; picturePresented = false
        indexedTimeline = null; indexedWindow = -1
        status = "Ready. Choose this TV from Cast on your phone."
    }
    private fun fail(reason: String, loadId: String = pendingAuthorization?.id?:playbackId()) {
        val safe = DiagnosticRedaction.redact(reason).take(200)
        connection?.send(FcastProtocol.ERROR, JSONObject().put("message", safe).apply {
            if (loadId.isNotEmpty()) put("playbackId", loadId)
        })
        stopPlayback(); pending = null; status = safe
        Log.w("PitwallReceiver", safe)
    }

    @Composable private fun ReceiverScreen() {
        val model = scene
        val current = player
        Box(Modifier.fillMaxSize().background(Ink.background), contentAlignment = Alignment.Center) {
            if (active && current != null && (pendingReplayPositionMs == null || samePlayerReplayLoad != null)) {
                val viewGeneration = generation
                key(viewGeneration) {
                    if (model != null) {
                        // Fit the entire phone canvas on the TV, preserving its window proportions.
                        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            val ratio = model.width / model.height
                            val modifier = if (maxWidth / maxHeight > ratio) Modifier.fillMaxHeight().aspectRatio(ratio)
                                else Modifier.fillMaxWidth().aspectRatio(ratio)
                            Box(modifier) {
                            if (surfacePlayback(model, isDirectPlayback())) BoxWithConstraints(Modifier.fillMaxSize()) {
                                val scale = constraints.maxWidth / model.width
                                val density = androidx.compose.ui.platform.LocalDensity.current
                                model.windows.singleOrNull()?.let { cell ->
                                    AndroidView(factory = { context ->
                                        (android.view.LayoutInflater.from(context).inflate(R.layout.player_surface, null) as PlayerView).apply {
                                            useController = false
                                            setEnableComposeSurfaceSyncWorkaround(true)
                                            (videoSurfaceView as? android.view.SurfaceView)?.setSecure(secureOutput)
                                            attachStandard(current, this)
                                        }
                                    }, update = {
                                        attachStandard(current, it)
                                        it.subtitleView?.apply {
                                            applyCaptionAppearance(captionAppearance)
                                            visibility = if (receiverCaptionReady) android.view.View.VISIBLE else android.view.View.INVISIBLE
                                        }
                                    }, onRelease = {
                                        detachStandard(current, it)
                                    }, modifier = Modifier.offset { androidx.compose.ui.unit.IntOffset((cell.x * scale).toInt(), (cell.y * scale).toInt()) }
                                        .requiredSize(with(density) { (cell.width * scale).toDp() }, with(density) { (cell.height * scale).toDp() }))
                                }
                            }
                            else if (secureOutput) AndroidView(factory = { ProtectedDecoderSceneView(it).apply {
                                protectedSceneView = this
                                retainAuthorizedReplayInput = model.atlasGeneration != 0L
                                val displayOwner = this
                                onDisplaySelected = { displayId ->
                                    if (this@PitwallReceiverActivity.player === current && generation == viewGeneration)
                                        setReceiverOutputDisplay(displayOwner, displayId)
                                }
                                onFailure = { reason -> if (this@PitwallReceiverActivity.player === current && generation == viewGeneration) fail(reason) }
                                onFirstFrame = { if (this@PitwallReceiverActivity.player === current && generation == viewGeneration) reportPicture() }
                                onSceneSubmitted = { reportReceiverScene(current, viewGeneration, it) }
                                bind(current, model, desiredSpeed, sceneCodecCorrelation)
                            } }, update = { it.bind(current, model, desiredSpeed, sceneCodecCorrelation) }, onRelease = {
                                if (protectedSceneView === it) protectedSceneView = null
                                it.release()
                            }, modifier = Modifier.fillMaxSize())
                            else AndroidView(factory = { SingleDecoderSceneView(it).apply {
                                sceneView = this
                                val displayOwner = this
                                onDisplaySelected = { displayId ->
                                    if (this@PitwallReceiverActivity.player === current && generation == viewGeneration)
                                        setReceiverOutputDisplay(displayOwner, displayId)
                                }
                                onFailure = { reason -> if (this@PitwallReceiverActivity.player === current && generation == viewGeneration) fail(reason) }
                                onFirstFrame = { if (this@PitwallReceiverActivity.player === current && generation == viewGeneration) reportPicture() }
                                onSceneSubmitted = { reportReceiverScene(current, viewGeneration, it) }
                                bind(current, model, desiredSpeed, sceneCodecCorrelation)
                            } }, update = { it.bind(current, model, desiredSpeed, sceneCodecCorrelation) }, onRelease = {
                                if (sceneView === it) sceneView = null
                                it.release()
                            }, modifier = Modifier.fillMaxSize())
                            if (!surfacePlayback(model, isDirectPlayback())) {
                                ComposedCaptionOverlay(current, captionsOn && receiverCaptionReady, captionAppearance, Modifier.fillMaxSize())
                            }
                            if (playData?.optJSONObject("metadata")?.optJSONObject("custom")?.optBoolean("pitwallBaked") != true)
                            CastTimingLayer(timingState, model.width, model.height, remember { { displayedControllerPosition() } }, { number, action ->
                                connection?.send(FcastProtocol.UI_CONTROL, JSONObject().put("action",action).put("number", number).put("playbackId",playbackId()))
                            }, { rows, cars ->
                                reportHandoffTimingDraw(current, rows, cars)
                                if (player === current && generation == viewGeneration && !timingReported && (rows > 0 || cars > 0)) {
                                    val owner = connection
                                    val load = playbackId()
                                    val epoch = timingState.clockEpoch
                                    val sequence = timingState.drawnFrameSequence
                                    window.decorView.post {
                                        if (timingReported || !active || !timingPeer || player !== current || generation != viewGeneration ||
                                            owner == null || connection !== owner || load != playbackId() || epoch != timingState.clockEpoch ||
                                            sequence == null || sequence != timingState.drawnFrameSequence || pendingAuthorization != null) return@post
                                        timingReported = owner.send(FcastProtocol.TIMING, JSONObject().put("kind", "drawn")
                                            .put("playbackId", load).put("clockEpoch", epoch).put("sequence", sequence)
                                            .put("rows", rows).put("cars", cars))
                                        Log.i("PitwallReceiver", "TIMING_UI_DRAWN rows=$rows cars=$cars")
                                    }
                                }
                            }, nativeRequested = captionSettings.nativeRustStitching, playbackReady = { active && player === current && overtakePlaying && current.isPlaying }, receiverSettings=captionSettings)
                            }
                        }
                    } else AndroidView(factory = { PlayerView(it).apply {
                        useController = true
                        (videoSurfaceView as? android.view.SurfaceView)?.setSecure(secureOutput)
                        attachStandard(current, this)
                    } },
                        update = {
                            it.subtitleView?.apply {
                                applyCaptionAppearance(captionAppearance)
                                visibility = if (receiverCaptionReady) android.view.View.VISIBLE else android.view.View.INVISIBLE
                            }
                        },
                        onRelease = { detachStandard(current, it) }, modifier = Modifier.fillMaxSize())
                }
            } else if (!active || current == null) Column(
                Modifier.fillMaxWidth().widthIn(max = 680.dp)
                    .padding(horizontal = 24.dp)
                    .clip(RoundedCornerShape(32.dp))
                    .background(Ink.surface)
                    .padding(36.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                GrandVisorWordmark(alignment = Alignment.Center, fullLogo = true, height = 64.dp)
                Text(receiverName, style = Type.title2)
                Text(status, style = Type.body, color = Ink.secondary)
                Text("On your phone, choose Cast and select this TV. Keep the receiver open. Protected and live F1 feeds use the authorized F1 TV account signed in here.",
                    style = Type.subhead)
                if (connection == null) televisionSelectionCode?.let { code ->
                    Text("First connection: enter this TV identity code in the phone's Cast picker.", style = Type.caption)
                    Text(code, style = Type.headline)
                }
                if (connection != null) SecondaryButton("Disconnect phone") { disconnectPhone() }
                SecondaryButton("Forget paired phones") {
                    PitwallRememberedPeers.forgetAll(this@PitwallReceiverActivity)
                    disconnectPhone()
                    status = "Paired phones forgotten. Confirm the code on the next connection."
                }
                SecondaryButton("Exit receiver") { finish() }
            }
            if (active && (!renderingReported || loadingRequested)) Text(status, style = Type.subhead, modifier = Modifier.align(Alignment.BottomCenter).background(Ink.surface).padding(12.dp))
            if (active && renderingReported && controlsVisible) Row(
                Modifier.align(Alignment.BottomCenter).padding(8.dp)
                    .background(Ink.surface.copy(alpha = .94f), RoundedCornerShape(18.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .onFocusChanged { receiverControlsFocused = it.hasFocus
                        if (controlsVisible) showReceiverControls() }
                    .focusGroup(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("OK: play/pause   ←/→: seek   Back: disconnect", style = Type.caption)
                if (captionsOn && receiverCaptionTrackCount == 0 && !isBakedPlayback()) {
                    Text("No F1 caption track currently offered", style = Type.caption)
                }
                SecondaryButton(if (captionsOn) "CC on" else "CC off") {
                    requestReceiverCaptions(!captionsOn, captionLanguage)
                }
                if (!isBakedPlayback() || captionOwnerControl) {
                    SecondaryButton("Caption settings") { captionSettingsMenu = true }
                }
            }
        }
        if (captionSettingsMenu) AlertDialog(
            onDismissRequest = { closeCaptionSettings() },
            title = { Text("Caption settings") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    CaptionAppearanceControls(captionAppearance, captionSettings::previewCaptionAppearance,
                        ::saveReceiverCaptionAppearance)
                    if (!isBakedPlayback() && receiverCaptionTracks.isNotEmpty()) {
                        Text("Caption language", style = Type.subhead)
                        TextButton(onClick = { requestReceiverCaptions(true, CaptionPolicy.AUTO); closeCaptionSettings(save = false) }) { Text("Automatic") }
                        receiverCaptionTracks.forEach { track ->
                            TextButton(onClick = { requestReceiverCaptions(true, track.language); closeCaptionSettings(save = false) }) { Text(track.label) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { closeCaptionSettings() }) { Text("Close") } }
        )
        pairingCode?.let { code -> app.grandvisor.cast.PitwallPairingDialog(code, ::confirmPairing, receiver = true) }
        // A successful physical pairing authorizes playback on this connection.
        // Protected media still obtains the TV's own F1 entitlement.
    }
    private fun closeCaptionSettings(save: Boolean = true) {
        if (save) saveReceiverCaptionAppearance()
        captionSettingsMenu = false
        showReceiverControls()
    }

    private fun deny() { pending = null; connection?.close() }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val current = player
        if (active && pending == null && !captionSettingsMenu && current != null) {
            showReceiverControls()
            if (receiverControlsFocused && keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_ENTER))
                return super.onKeyDown(keyCode, event)
            when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if(event.repeatCount==0){
                    val requested = pendingAuthorization?.playing ?: if (pendingReplayPositionMs != null)
                        desiredPlaying else current.playWhenReady
                    setReceiverPlaying(!requested)
                    sendPlayback()
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                setReceiverPlaying(true)
                sendPlayback()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                setReceiverPlaying(false)
                sendPlayback()
                return true
            }
            KeyEvent.KEYCODE_CAPTIONS -> {
                if (event.repeatCount == 0) requestReceiverCaptions(!captionsOn, captionLanguage)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { controllerSeek((controllerPosition() - 10_000).coerceAtLeast(0)); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { controllerSeek(controllerPosition() + 10_000); return true }
        }
        }
        return super.onKeyDown(keyCode, event)
    }
    override fun onStop() {
        advertisement?.close(); advertisement = null
        televisionSelectionCode = null
        runCatching { server?.close() }; server = null
        listeningJob?.cancel(); listeningJob = null
        val previous = connection; connection = null; previous?.close()
        pending = null; approved = false; versionReceived = false
        pendingManualInitial = null
        pairingCode = null; pairingTimeout?.cancel(); pairingTimeout = null
        stopPlayback()
        super.onStop()
    }
    override fun onDestroy() {
        frameDiagnostics?.close()
        frameDiagnostics = null
        destroyed = true; advertisement?.close(); runCatching { server?.close() }
        connection?.close(); connection = null; stopPlayback()
        if (httpDelegate.isInitialized()) {
            receiverHttp.dispatcher.cancelAll()
            receiverHttp.connectionPool.evictAll()
            receiverHttp.dispatcher.executorService.shutdown()
        }
        super.onDestroy()
    }
}
