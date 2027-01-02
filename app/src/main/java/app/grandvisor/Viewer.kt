package app.grandvisor

import app.grandvisor.scene.PickerPreviewView
import app.grandvisor.scene.BakedViewerRevisions
import app.grandvisor.scene.LocalBakedViewerRevisions
import app.grandvisor.scene.BakedUnknownLayer
import app.grandvisor.scene.BakedLiveLayer
import app.grandvisor.scene.BakedVisualText
import app.grandvisor.scene.bakedVisual
import app.grandvisor.scene.rememberBakedRole
import app.grandvisor.scene.rememberBakedInteractionSource
import app.grandvisor.scene.bakedFeedback
import androidx.compose.material3.LocalRippleConfiguration

import android.app.Activity
import android.graphics.Rect
import android.view.WindowManager
import app.grandvisor.scene.BakedCastOverlay
import app.grandvisor.scene.BakedCastVideoPlacement
import app.grandvisor.scene.SingleDecoderSceneView
import app.grandvisor.scene.ProtectedDecoderSceneView
import app.grandvisor.scene.recordBakedCastOverlay
import androidx.compose.ui.draw.drawWithContent
import android.content.ClipData
import android.content.ClipboardManager
import android.view.LayoutInflater
import android.view.RoundedCorner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.FormatListNumbered
import androidx.compose.material.icons.rounded.Headset
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.ClosedCaptionOff
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.focusGroup
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.State
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.grandvisor.cast.GoogleCastPlayerButton
import androidx.compose.ui.zIndex
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val CHROME_Z = 2e9f
// At this magnitude adjacent Float values are 128 apart. Keep chrome
// above user tiles and preserve distinct overlay, Cast and Stop levels.
internal fun viewerChromeZ(level: Int) = CHROME_Z + level * 256f

internal fun viewerClipOverlaps(x: Float, y: Float, w: Float, h: Float,
                                otherX: Float, otherY: Float, otherW: Float, otherH: Float) =
    x < otherX + otherW && otherX < x + w && y < otherY + otherH && otherY < y + h
private const val CHROME_HIDE_MS = 4_000L
private const val TV_CHROME_HIDE_MS = 5_000L
private const val POP_OUT_SETTLE_MS = 700L
private const val AUDIO_HINT_MS = 4_500L
/** How long a tapped feed stays the target for a car picked on the map. */
private const val TARGET_MS = 10_000L
private val GLOW = Color(0xFFFFE08A)
private const val GLOW_STOPS = 24
/** A camera within this fraction of the screen's width from a side counts as on that side. */
private const val SIDE_CUTOUT = 0.3f
/** The first time a stream plays, the explanation overlay waits this long for things to settle. */
private const val HELP_FIRST_DELAY_MS = 2_500L
/** On a live stream, this close to the newest picture still shows as Live. */
private const val LIVE_EDGE_MS = 30_000L
/** Onboards narrower than this skip the timing card; it would cover too much of the picture. */
private val CARD_MIN_TILE = 230.dp
private val CARD_MAX_WIDTH = 250.dp
private val CARD_MARGIN = 10.dp

/** Corner radius of the physical screen, so the edge ribbon can follow it. 0 if unknown. */
@Composable
private fun rememberScreenCornerRadius(): Float {
    val view = LocalView.current
    // The cover and inner screens have different corners, so read again after a fold or unfold.
    val screen = LocalConfiguration.current.let { it.screenWidthDp to it.screenHeightDp }
    var radius by remember { mutableStateOf(0f) }
    LaunchedEffect(view, screen) {
        // Insets aren't attached on the first frame.
        repeat(10) {
            view.rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.let {
                radius = it.radius.toFloat()
                return@LaunchedEffect
            }
            delay(100)
        }
    }
    return radius
}

/** The camera holes and notches, in screen pixels. Read again after a fold or unfold. */
@Composable
private fun rememberCutouts(): List<android.graphics.Rect> {
    val view = LocalView.current
    val config = LocalConfiguration.current
    val screen = Triple(config.screenWidthDp, config.screenHeightDp, config.orientation)
    var rects by remember { mutableStateOf(emptyList<android.graphics.Rect>()) }
    LaunchedEffect(view, screen) {
        // Insets aren't attached on the first frame.
        repeat(10) {
            view.rootWindowInsets?.let { insets ->
                rects = insets.displayCutout?.boundingRects.orEmpty().filter { !it.isEmpty }
                return@LaunchedEffect
            }
            delay(100)
        }
    }
    return rects
}

/**
 * A window under a quarter of the screen is the pop-out's. By area, since on the narrow cover
 * screen the pop-out is most of the width; split screen is a third of the screen at the least.
 */
private fun isPopOutSized(view: android.view.View, width: Float, height: Float): Boolean {
    val screen = android.graphics.Point()
    @Suppress("DEPRECATION")
    (view.display ?: return false).getRealSize(screen)
    return width * height < screen.x.toFloat() * screen.y * 0.25f
}

/** Room a row of controls between [top] and [bottom] leaves at its start and end for the camera. */
private data class Clearance(val start: Float, val end: Float)

// Keep independent control clusters out of each other's spatial sort.
// Do not merge or hide any actions, or intercept keyboard / remote focus.
private val ControlCluster = Modifier.semantics { isTraversalGroup = true }

private fun clearOf(cutouts: List<android.graphics.Rect>, width: Float, top: Float, bottom: Float): Clearance {
    var start = 0f
    var end = 0f
    cutouts.forEach { r ->
        if (r.bottom <= top || r.top >= bottom) return@forEach
        // Only a camera near a side pushes the buttons in. One near the middle (the cover
        // screen's) sits over the title; treating it as a right-side camera padded half the bar
        // away and pushed the map button off the screen.
        when {
            r.exactCenterX() < width * SIDE_CUTOUT -> start = maxOf(start, r.right.toFloat())
            r.exactCenterX() > width * (1 - SIDE_CUTOUT) -> end = maxOf(end, width - r.left)
        }
    }
    return Clearance(start, end)
}

@Composable
internal fun OrdinaryReplayOwners(app: AppState) {
    val ordinaryReplay = app.ordinaryNativeReplay
    androidx.compose.runtime.DisposableEffect(app, ordinaryReplay) {
        app.bindOrdinaryReplay(ordinaryReplay)
        onDispose { app.bindOrdinaryReplay(false) }
    }
    // A transfer can retire the selection reducer and install the next
    // clear scene between frames. Eligibility then still reads true. Retry
    // at that exact installation, without disposing a healthy cache owner.
    val installed = if (ordinaryReplay) app.singleDecoderScenePlayer?.installedArchiveAtlas else null
    LaunchedEffect(app, ordinaryReplay, installed) {
        if (ordinaryReplay) {
            app.awaitOrdinarySelection()
            app.bindOrdinaryReplay(true)
        }
    }
}

/** The frame callback belongs to the first draw after registration. A second edit
 * can retire the diagnostic trace while that draw is waiting for RenderThread.
 * Never let a later edit supply a missing draw for its predecessor. */
internal class ViewerFeedbackFence(private val owner: Any) {
    var drawNs: Long? = null
        private set
    private var open = true

    fun observeDraw(atNs: Long, current: Any?, sameTrace: Boolean, pickerClosed: Boolean) {
        if (!open || drawNs != null) return
        if (owner !== current || !sameTrace || !pickerClosed) open = false else drawNs = atNs
    }

    fun cancel() { open = false }

    fun consume(atNs: Long, current: Any?, attached: Boolean): Boolean {
        val draw = drawNs
        val accept = open && attached && current === owner && draw != null && atNs >= draw
        open = false
        return accept
    }
}

@Composable
private fun ViewerFeedbackObserver(app: AppState, view: android.view.View) {
    val pending = remember(view) { mutableSetOf<Runnable>() }
    DisposableEffect(view) {
        onDispose { pending.toList().forEach { it.run() } }
    }
    val trace = app.selectionFeedbackTrace ?: return
    DisposableEffect(view, trace) {
        val observer = view.viewTreeObserver
        val token = view.windowToken
        val applied = System.nanoTime()
        fun liveOwner(): FeedPlayer? {
            if (app.browsing || app.inPip || app.castPlaybackHandedOff || app.castingActive ||
                app.externalDisplayActive || app.tiles.none { it.contentId == trace.contentId }) return null
            return app.benchmarkPlaybackOwner?.takeUnless { it.terminalPlayerReleased }
        }
        val owner = liveOwner()
        if (owner == null || token == null || !view.isHardwareAccelerated || !observer.isAlive) {
            return@DisposableEffect onDispose { }
        }
        val fence = ViewerFeedbackFence(owner)
        val firstDraw = android.view.ViewTreeObserver.OnDrawListener {
            if (fence.drawNs == null) fence.observeDraw(System.nanoTime(), liveOwner(),
                app.selectionFeedbackTrace === trace, app.picker == null)
        }
        lateinit var retire: Runnable
        val callback = Runnable {
            val at = System.nanoTime()
            val attached = observer.isAlive && view.isAttachedToWindow && view.windowToken === token
            if (fence.consume(at, liveOwner(), attached)) {
                val drawn = checkNotNull(fence.drawNs)
                trace.inputFrameCommitted(at)
                view.post { app.refreshSelectionFeedback(trace) }
                android.util.Log.i("PitwallFrames", "CAMERA_FEEDBACK trace=${trace.id} " +
                    "applyToDrawUs=${(drawn-applied)/1000} drawToCommitUs=${(at-drawn)/1000} " +
                    "lateReceipt=${app.selectionFeedbackTrace !== trace}")
            }
            retire.run()
        }
        retire = Runnable {
            if (pending.remove(retire)) {
                fence.cancel()
                view.removeCallbacks(retire)
                if (observer.isAlive) {
                    observer.removeOnDrawListener(firstDraw)
                    observer.unregisterFrameCommitCallback(callback)
                }
            }
        }
        pending.add(retire)
        observer.addOnDrawListener(firstDraw)
        observer.registerFrameCommitCallback(callback)
        view.invalidate()
        onDispose {
            // Only retain an already observed draw, bounded even if the OS drops
            // the callback. Disposing the viewer itself cancels every pending one.
            if (retire in pending && (fence.drawNs == null || !view.postDelayed(retire, 1_000L))) retire.run()
        }
    }
}

@Composable
private fun ViewerSessionEffects(app: AppState, view: android.view.View) {
    if (DiagnosticLogs.recording) {
        val feeds = app.tiles.size
        val timingReady = app.timing != null
        val started = remember(feeds,timingReady) { System.nanoTime() }
        DisposableEffect(view,started) {
            val observer = view.viewTreeObserver
            val applied = System.nanoTime()
            var drawing=0L
            val draw=android.view.ViewTreeObserver.OnDrawListener {
                if(drawing==0L)drawing=System.nanoTime()
            }
            val callback = Runnable {
                if(observer.isAlive)observer.removeOnDrawListener(draw)
                val committed=System.nanoTime()
                android.util.Log.i("PitwallFrames","VIEWER_FIRST_COMMIT feeds=$feeds timing=$timingReady " +
                    "composeUs=${(applied-started)/1000} commitUs=${(committed-applied)/1000} heat=${app.thermal} " +
                    "applyToDrawUs=${if(drawing>=applied)(drawing-applied)/1000 else -1} " +
                    "drawToCommitUs=${if(drawing>=applied)(committed-drawing)/1000 else -1}")
            }
            if (view.isHardwareAccelerated && observer.isAlive) {
                observer.addOnDrawListener(draw)
                observer.registerFrameCommitCallback(callback)
            }
            onDispose {
                if (observer.isAlive) {
                    observer.removeOnDrawListener(draw)
                    observer.unregisterFrameCommitCallback(callback)
                }
            }
        }
    }
    OrdinaryReplayOwners(app)
    ViewerFeedbackObserver(app, view)
    LaunchedEffect(app,PlanRBenchmarkRequest.request){
        PlanRBenchmarkRequest.executeIfRequested(app,view)
    }
    LaunchedEffect(PlanRBenchmarkRequest.profile, PlanRBenchmarkRequest.running) {
        if (PlanRBenchmarkRequest.profile != PlanRProductionProfile.STANDARD && !PlanRBenchmarkRequest.running)
            PlanRBenchmarkRequest.prepare?.invoke(view.context)
    }
    LaunchedEffect(app,PlanJBenchmarkRequest.request){
        PlanJBenchmarkRequest.executeIfRequested(app,view)
    }
    DisposableEffect(Unit) {
        val window = (view.context as Activity).window
        val bars = WindowCompat.getInsetsController(window, view)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = false
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    // A TV control retains D-pad focus even when the remote is idle. Focus
    // alone must not suspend auto-hide; onRemoteKey renews the timer on input.
    val chromeFocusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val panelOpen = app.picker != null || app.mapSheetOpen || app.layoutSheetOpen || app.audioSheetOpen ||
        app.captionsSheetOpen || app.speedSheetOpen || app.qualitySheetOpen || app.tileMenu != null
    LaunchedEffect(app, app.chromeVisible, app.playing, app.helpOpen, app.arranging, app.castControllerOnly, panelOpen) {
        if (!app.castControllerOnly && app.chromeVisible && app.playing && !app.arranging && !app.helpOpen && !panelOpen) {
            val visibleSince = android.os.SystemClock.uptimeMillis()
            val timeout = if (app.isTv) TV_CHROME_HIDE_MS else CHROME_HIDE_MS
            while (true) {
                val remaining = app.chromeIdleDeadline.remainingMs(visibleSince, timeout,
                    android.os.SystemClock.uptimeMillis())
                if (remaining == 0L) break
                delay(remaining)
            }
            if (app.isTv) {
                app.wantPlayFocus = false
                app.wantFeedFocus = false
                chromeFocusManager.clearFocus(force = true)
                app.controlsFocused = false
            }
            app.chromeVisible = false
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            if (app.bakedCastSession == null) app.syncTick() else app.updateCameraRecovery()
            delay(500)
        }
    }
    // Device-only P0 observability: a standalone TV feed with both overlays
    // must never be diagnosed as successful from phone-side Cast metrics.
    LaunchedEffect(app.settings.diagnosticLogging,app.isTv){
        if(app.settings.diagnosticLogging){
            while(true){
                if(DiagnosticLogs.recording && DiagnosticLogs.activePlanJWindowId!=null)runCatching{PlanJPlaybackEvidence.record(app,view)}
                    .onFailure{android.util.Log.w("PitwallPlanJ","PLAN_J_PLAYBACK_UNAVAILABLE "+it.javaClass.simpleName)}
                delay(2_000L)
            }
        }
    }
    // Sample the actual Media3 player and surface choice every five seconds.
    LaunchedEffect(app.isTv, app.tiles.size, app.towerOpen, app.mapMode) {
        if (app.isTv) {
            var lastPlayer: androidx.media3.common.Player? = null
            var lastRendered = -1
            var lastDropped = -1
            var lastPositionMs = -1L
            while (true) {
                val tile = app.tiles.singleOrNull()
                // A retained AVC programme can keep playing while its only
                // visible descriptor has no Media3 player of its own.
                val p = tile?.feed?.playerOrNull?.takeUnless { it.isReleased }
                if (tile != null && p != null && app.towerOpen && app.mapMode != MapMode.OFF) {
                    val size = p.videoSize
                    val counters = p.videoDecoderCounters
                    val rendered = counters?.renderedOutputBufferCount ?: -1
                    val dropped = counters?.droppedBufferCount ?: -1
                    // Codec buffer-output evidence is not physical SurfaceFlinger
                    // present timestamps. The latter still needs a TCL trace.
                    val same = lastPlayer === p
                    val renderedDelta = if (same && lastRendered >= 0 && rendered >= lastRendered)
                        rendered - lastRendered else -1
                    val droppedDelta = if (same && lastDropped >= 0 && dropped >= lastDropped)
                        dropped - lastDropped else -1
                    val positionDelta = if (same && lastPositionMs >= 0 && p.currentPosition >= lastPositionMs)
                        p.currentPosition - lastPositionMs else -1
                    android.util.Log.i("PitwallTvHealth",
                        "TV_SINGLE_OVERLAY_VIDEO_HEALTH playerState=${p.playbackState} " +
                            "isPlaying=${p.isPlaying} loading=${p.isLoading} playWhenReady=${p.playWhenReady} " +
                            "visibleVideo=${tile.feed.showingVideo} softwareDrm=${tile.feed.usesSoftwareDrm} " +
                            "mode=${app.settings.decoderMode} map=${app.mapMode} tower=${app.towerOpen} " +
                            "video=${size.width}x${size.height} positionMs=${p.currentPosition} " +
                            "positionDeltaMs=$positionDelta decoderRenderedDelta=$renderedDelta " +
                            "decoderDroppedDelta=$droppedDelta physicalDisplayPresentation=NOT_MEASURED")
                    lastPlayer = p
                    lastRendered = rendered
                    lastDropped = dropped
                    lastPositionMs = p.currentPosition
                } else {
                    lastPlayer = null; lastRendered = -1; lastDropped = -1; lastPositionMs = -1L
                }
                delay(5_000L)
            }
        }
    }
    LaunchedEffect(app.audioHintCount) {
        delay(AUDIO_HINT_MS)
        app.dismissAudioHint()
    }

    // A remote has nothing to point with, so a TV starts on play/pause.
    LaunchedEffect(Unit) { if (app.isTv) { app.wantFeedFocus = false; app.wantPlayFocus = true } }

}

/** Only a vote sheet can displace playback. Touch and remote controls draw above it. */
internal fun voteSheetTransform(fixed: Boolean, sideProgress: Float, shiftPx: Float): Modifier {
    if (fixed || (sideProgress == 0f && shiftPx == 0f)) return Modifier
    return Modifier.graphicsLayer {
        val side = 1f - sideProgress * AppState.VOTE_SHEET_WIDTH
        scaleX = side
        scaleY = side
        transformOrigin = TransformOrigin(0f, 0f)
        translationY = (1f - side) * size.height * 0.5f - side * shiftPx
    }
}

// Isolate feedback receipt, panel focus, auto-hide and diagnostics. Updating
// those observers alone must not recompose the video and HUD layout.
@Composable
fun ViewerScreen(app: AppState) {
    val view = LocalView.current
    ViewerSessionEffects(app, view)
    val cornerRadius = rememberScreenCornerRadius()
    val cutouts = rememberCutouts()
    // Playback controls overlay the original canvas, including during their fade.
    val reducedMotion = LocalReduceMotion.current
    val screenMotionMs = if (reducedMotion) 0 else Motion.SCREEN_MS
    val chromeMotionMs = if (reducedMotion) 0 else Motion.CHROME_MS
    val motion = remember(screenMotionMs) { tween<Float>(screenMotionMs, easing = EaseOut) }
    // These layouts also keep the video fixed when the separate vote sheet opens.
    val fixedVideoGeometry = app.isTv || app.layoutMode == LayoutMode.TV || app.layoutMode.isF1Style ||
        app.radioDockArea != null
    val window = (view.context as Activity).window
    // Local camera edits do not copy the window. Only replay capture needs
    // this geometry. Baked Cast has its own independently measured presentation.
    val needsBounds = app.replayClipRequested || app.replayClipRunning
    var viewerBounds by remember(needsBounds) { mutableStateOf<Rect?>(null) }
    val measureCapture = if (!needsBounds) Modifier else Modifier.onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        viewerBounds = Rect(bounds.left.roundToInt(), bounds.top.roundToInt(),
            bounds.right.roundToInt(), bounds.bottom.roundToInt())
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .then(measureCapture)
            .then(if ((app.layoutSheetOpen || app.mapSheetOpen) && app.inlineTvLayout) Modifier.clearAndSetSemantics { } else Modifier)
            .background(Ink.background)
            .onFocusChanged { app.controlsFocused = it.hasFocus }
            .focusGroup()
            .pointerInput(Unit) { detectTapGestures(onTap = { app.toggleChrome() }) }
    ) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val density = LocalDensity.current
        val edgeInset = with(density) { 30.dp.toPx() }
        val narrow = with(density) { width.toDp() } < VOTE_SIDE_SHEET
        val compactWidth = with(density) { width.toDp() } < 600.dp
        // The vote sheet rises over the bottom of a narrow screen: the feeds glide up to the top
        // edge, clear of it, and back when it closes.
        val sheetShift by animateFloatAsState(
            if (app.voteSheetOpen && narrow) app.tiles.minOfOrNull { it.y } ?: 0f else 0f,
            motion,
            label = "voteSheet",
        )
        // On a wide one, the feeds shrink into the space left of it.
        val sheetSide by animateFloatAsState(if (app.voteSheetOpen && !narrow) 1f else 0f, motion, label = "voteSide")
        // The pop-out's tiny window says nothing about the layout; it picks up again on return.
        // Android doesn't change the window's size and report leaving the pop-out at the same moment,
        // so its size also counts by itself. Taken for the screen, it left the feeds laid out small.
        val configuration = androidx.compose.ui.platform.LocalConfiguration.current
        val popOutSized = remember(view, width, height, configuration) { isPopOutSized(view, width, height) }
        LaunchedEffect(app.radioDocked, app.radioOpen, app.timing != null, app.inPip,
            app.laptopActive, app.castControllerOnly, app.externalDisplayActive) {
            app.refreshRadioDock()
        }
        LaunchedEffect(width, height, app.layoutRequest, app.inPip, popOutSized) {
            if (Layouts.validCanvas(width, height) && !app.inPip && !popOutSized && app.bakedCastSession == null) {
                app.onCanvasResized(width, height)
                app.layoutIfRequested(width, height)
            }
        }
        // Once the window has settled after the pop-out, feeds left small are fitted again.
        LaunchedEffect(app.inPip) {
            if (!app.inPip) {
                delay(POP_OUT_SETTLE_MS)
                app.refitIfShrunk()
            }
        }

        val videoTransform = voteSheetTransform(fixedVideoGeometry, sheetSide, sheetShift)
        val controllerOnly = app.castControllerOnly
        val output = remember(app) { ViewerOutput() }
        Box(Modifier.fillMaxSize().then(videoTransform)) {
            if (app.castPlaybackHandedOff || app.externalDisplayActive || app.bakedCastSession != null || app.bakedRecoveryPending) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Playing on ${if (app.externalDisplayActive) app.externalDisplayName else app.castDeviceName}", style = Type.title2)
                        Text("Use this phone to control playback and arrange the TV video windows.", style = Type.subhead)
                    }
                }
            } else {
                PlaybackVideoCanvas(app, width, height, window, viewerBounds, viewerOutput = output)
                app.avcArchiveSelection(retainWhileLayout = true)?.let { cameras ->
                    ArchiveAvcLayer(app, cameras, width, height)
                }
            }

        }

        if (!controllerOnly) ViewerLayers(app, width, height, videoTransform, edgeInset,
            cornerRadius, screenMotionMs, chromeMotionMs, cutouts, compactWidth, false, null, false, viewerOutput = output)
        if (app.cameraSuiteRunning && !app.layoutSheetOpen) {
            Column(Modifier.align(Alignment.TopStart).padding(12.dp).zIndex(viewerChromeZ(11))
                .background(Ink.background.copy(alpha=0.90f),RoundedCornerShape(8.dp)).padding(8.dp)) {
                Text(app.cameraSuiteStatus,style=UiType.footnote)
                if (app.a12Running) PlayerSecondaryButton("Stop") { app.stopCameraSuite() }
                app.previewGridStrip?.let { strip ->
                    androidx.compose.runtime.key(strip) {
                        androidx.compose.ui.viewinterop.AndroidView(
                            factory = { context -> PickerPreviewView(context, strip.owner,
                                strip.atlas, strip.regions.indices.toList(), strip) },
                            onRelease = { it.detachOutput() },
                            modifier = Modifier.width(280.dp).height(64.dp))
                    }
                }
            }
        }
        PlaybackBenchmarkBanner(app, Modifier.align(Alignment.TopStart))
        // Sibling of the retained Cast overlay; never recorded into TV output.
        if (controllerOnly) {
            Box(Modifier.fillMaxSize().zIndex(viewerChromeZ(10)).background(Ink.background)
                .pointerInput(Unit) { detectTapGestures(onTap = { app.showChrome() }) }) {
                if (app.arranging) {
                    // Static geometry editor: no decoder output or moving timing data on the sender.
                    app.tiles.filterNot { it.protectedCompositionHidden }.forEach { tile ->
                        key(tile.id) {
                            Box(Modifier.offset { IntOffset(tile.x.roundToInt(), tile.y.roundToInt()) }
                                .requiredSize(with(density) { tile.w.toDp() }, with(density) { tile.h.toDp() })
                                .zIndex(tile.z).background(Ink.secondary.copy(alpha = 0.18f))
                                .arrangeGestures(app, tile), contentAlignment = Alignment.Center) {
                                Text(tile.channel.title, style = Type.footnote, maxLines = 1)
                            }
                        }
                    }
                    if (app.towerOpen && app.towerSpot.w > 0f && app.towerSpot.h > 0f) {
                        val spot = app.towerSpot
                        Box(Modifier.offset { IntOffset(spot.x.roundToInt(), spot.y.roundToInt()) }
                            .requiredSize(with(density) { spot.w.toDp() }, with(density) { spot.h.toDp() })
                            .zIndex(1e9f).background(Ink.secondary.copy(alpha = 0.25f))
                            .pointerInput(app.towerLocked, (app.towerColumnActive || app.tvLandscapeLayout)) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    if (!app.towerLocked) {
                                        if ((app.towerColumnActive || app.tvLandscapeLayout)) app.updateTowerWidth(spot.w * zoom - pan.x)
                                        else app.applyTowerEdit(Area(spot.x + pan.x, spot.y + pan.y, spot.w * zoom, spot.h * zoom))
                                    }
                                }
                            }, contentAlignment = Alignment.Center) { Text("Timing tower", style = Type.footnote) }
                    }
                    val map = app.activeMapPanel
                    if (app.mapMode != MapMode.OFF && map.placed && map.w > 0f && map.h > 0f) {
                        Box(Modifier.offset { IntOffset(map.x.roundToInt(), map.y.roundToInt()) }
                            .requiredSize(with(density) { map.w.toDp() }, with(density) { map.h.toDp() })
                            .zIndex(1e9f + 1).background(Ink.secondary.copy(alpha = 0.25f))
                            .pointerInput(app.mapLocked) {
                                detectTransformGestures { _, pan, zoom, rotation -> app.arrangeMap(pan, zoom, rotation) }
                            }, contentAlignment = Alignment.Center) { Text("Track map", style = Type.footnote) }
                    }
                }
                val feedsFocus = remember { FocusRequester() }
                val playFocus = remember { FocusRequester() }
                Box(Modifier.zIndex(2e9f)) {
                    TopChrome(app, clearOf(cutouts, width, 0f, with(density) { 64.dp.toPx() }),
                        feedsFocus = feedsFocus, transportFocus = playFocus.takeUnless { app.arranging })
                }
                if (!app.arranging) Column(Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (app.castPlaybackConfirmed) "Playing on ${app.castDeviceName}"
                        else "Connecting to ${app.castDeviceName}", style = Type.title2)
                    Text(if (app.castPlaybackConfirmed) "This device is your playback controller."
                        else "Waiting for TV playback confirmation…", style = Type.subhead)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        app.tiles.filterNot { it.protectedCompositionHidden }.forEach { tile ->
                            Text(tile.channel.title, Modifier.pressable { app.openTileMenu(tile) }.padding(8.dp), style = Type.footnote)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    FilledTonalButton(onClick = app::stopFullSceneCast) { Text("Disconnect TV") }
                }
                if (!app.isTv) PlayerRail(app, Modifier.align(Alignment.CenterEnd).zIndex(2e9f))
                if (!app.arranging && (app.castPlaybackHandedOff || app.bakedCastSession != null)) {
                    OvertakeOverlay(app, Modifier.align(Alignment.TopStart).padding(top = 84.dp, start = 8.dp, end = 8.dp),
                        castController = true)
                }
                if (!app.arranging) Box(Modifier.align(Alignment.BottomCenter)) {
                    BottomChrome(app, clearOf(cutouts, width, height - with(density) { 150.dp.toPx() }, height),
                        topFocus = feedsFocus.takeIf { app.isTv }, playButton = playFocus)
                }
                Messages(app, Modifier.align(Alignment.Center))
            }
        }
    }

    app.tileMenu?.let { TileMenuSheet(app, it) }
    if (app.mapSheetOpen) MapSheet(app)
    if (app.layoutSheetOpen) LayoutSheet(app)
    if (app.speedSheetOpen) SpeedSheet(app)
    if (app.qualitySheetOpen) VideoQualitySheet(app)
    if (app.captionsSheetOpen) ClosedCaptionsSheet(app)
    if (!app.inPip && app.audioSheetOpen) PlayerAudioPanel(app)
    LaptopPrompt(app)
}


// Shared layer tree: the private Cast presentation records the identical map,
// tower, badges and caption appearance, not a second approximate renderer.
@Composable
internal fun ViewerLayers(
    app: AppState, width: Float, height: Float, videoTransform: Modifier,
    edgeInset: Float, cornerRadius: Float,
    screenMotionMs: Int, chromeMotionMs: Int, cutouts: List<Rect>,
    compactWidth: Boolean, controllerOnly: Boolean, captureOverlay: BakedCastOverlay?,
    captureCaptions: Boolean,
    captureOwnership:BakedViewerRevisions?=null,
    viewerOutput: ViewerOutput? = null,
) {
    val density = LocalDensity.current
    // Only HUD ownership changes. The video composition and its player
    // remain outside the renderer generation and keep their stable keys.
    val localEligible=!controllerOnly && captureOverlay==null && captureOwnership==null && !app.castingActive && !app.externalDisplayActive && !app.castPlaybackHandedOff && app.bakedCastSession==null
    val openingProgramme = app.tiles.singleOrNull()?.takeIf { it.audible && it.channel.hasBroadcastGraphics }
    val gateHudStartup = localEligible && !app.isLive && !app.inPip && !app.laptopActive &&
        openingProgramme != null && !PlanJBenchmarkRequest.running && !PlanRBenchmarkRequest.running
    var hudStarted by remember(app, app.tiles.firstOrNull()?.contentId) { mutableStateOf(false) }
    val firstProgrammeFrame = openingProgramme?.feed?.hasRenderedFirstFrame == true
    LaunchedEffect(gateHudStartup, firstProgrammeFrame, hudStarted) {
        if (gateHudStartup && firstProgrammeFrame && !hudStarted) {
            // Let the first picture reach the window before allocating the
            // map and tower renderers. Keep the HUD mounted through later edits.
            androidx.compose.runtime.withFrameNanos { }
            hudStarted = true
        }
    }
    val mountHud = !gateHudStartup || hudStarted || !app.playing
    val hudTiming = if (mountHud) app.timing else null
    val mount=if(localEligible && mountHud)rememberPlanJMount(app.settings,true)else null
    val localScene=if(mount!=null && (mount.selection.vector!=null || app.settings.diagnosticLogging || mount.transitional)){
        var retry by remember(app,mount){mutableStateOf(0)}
        val scene=remember(app,mount,retry){PlanJScene(mount.selection,app.settings,mount.transitional,mount.attempt)}
        androidx.compose.runtime.DisposableEffect(scene){scene.attach();onDispose{scene.close()}}
        LaunchedEffect(scene,scene.rollback){
            val failure=scene.rollback
            if(failure!=null){
                val retired=awaitPlanJHudRetirement()
                scene.restoreAfterRetirement(retired)
                if(retired && !mount.transitional && (mount.selection.vector?.map==PlanJProfileRegistry.MapBackend.GLES || mount.selection.vector?.tower==PlanJProfileRegistry.TowerBackend.GLES) &&
                    retry<2 && (failure.endsWith("FIRST_DRAW_TIMEOUT")||failure.endsWith("GL_WORKER_FAILURE")||failure.endsWith("RAW_TEXTURE_FAILURE"))){
                    delay(250L)
                    if(app.settings.planJRequestEpoch==mount.attempt&&app.settings.planJSelection==mount.selection){
                        android.util.Log.w("PitwallPlanJ","PLAN_J_RETRY generation=${scene.generation} attempt=${retry+1} reason=$failure")
                        retry++
                    }
                }
            }
        }
        scene
    }else null
    // Legacy rendering has no Plan J scene when diagnostics are off. Acknowledge
    // the mounted selection without allocating a diagnostic or rendering owner.
    androidx.compose.runtime.SideEffect {
        if(mount!=null && !mount.transitional && mount.selection.vector==null && localScene==null)
            app.settings.recordPlanJRuntime(mount.selection,mount.attempt,"ORIGINAL: legacy viewer mounted",true)
    }
    val requestedRoles=if(localScene==null)emptySet<String>()else buildSet<String>{
        if(!app.inPip && (app.laptopActive||app.mapMode!=MapMode.OFF))add("map")
        if(!app.inPip && (app.towerOpen||app.laptopActive))add("tower")
    }
    val excludedRoles=if(localScene?.selection?.vector!=null && !app.laptopActive && app.mapMode==MapMode.PIT)setOf("map") else emptySet()
    val activeRoles=if(localScene==null)emptySet<String>() else buildSet<String>{
        if("map" in requestedRoles && "map" !in excludedRoles && app.timing?.let{if(app.mapMode==MapMode.TRACK||app.laptopActive)it.outline.size>=8 else true}==true)add("map")
        if("tower" in requestedRoles && app.timing?.laps?.isNotEmpty()==true)add("tower")
    }
    val profile=localScene?.vector
    val workload=if(localScene==null)null else PlanJWorkload(
        app.tiles.size,app.tiles.count{!it.protectedCompositionHidden},app.targetCount,
        app.decoderMode,app.settings.decoderMode,app.settings.videoQuality,app.settings.softwareDrm,
        app.layoutMode,app.mapMode,app.playbackSpeed,app.playing,app.chromeVisible,app.towerOpen,
        app.mapOpacity,app.towerOpacity,
        PlanJRect(app.activeMapPanel.x,app.activeMapPanel.y,app.activeMapPanel.w,app.activeMapPanel.h),
        PlanJRect(app.towerSpot.x,app.towerSpot.y,app.towerSpot.w,app.towerSpot.h),
        app.settings.nativeRustStitching,app.settings.overlayRendererMode,app.settings.commentary,
        app.settings.subtitles,app.hudClockEpoch)
    androidx.compose.runtime.SideEffect{
        localScene?.configure(activeRoles,requireNotNull(workload),requestedRoles,excludedRoles){role->
            val timing=app.timing
            if(role!="map")true else {
                val utc=app.mapTimeMs()
                val panel=app.activeMapPanel
                timing!=null && utc!=null && (app.laptopActive||app.mapMode==MapMode.EDGE||(panel.w>0f && panel.h>0f)) &&
                    timing.tracks.any{(id,track)->id in timing.drivers && track.hasPositionAt(utc)}
            }
        }
    }
    // A platform surface cannot follow an arbitrary Compose transform or
    // remain above fading controls. Only mount once the actual animation ends.
    val wantsIndependent=profile?.let{it.raw||it.panel!=PlanJProfileRegistry.PanelStrategy.INLINE}==true
    val surfaceReady=if(wantsIndependent){
        val settled=!app.chromeVisible&&!app.arranging&&!app.voteSheetOpen&&!app.layoutSheetOpen&&!app.inPip&&!app.replayClipRequested&&!app.bakedQualityTransitionActive
        var ready by remember(localScene,settled){mutableStateOf(false)}
        LaunchedEffect(localScene,settled){if(settled){delay(maxOf(screenMotionMs,chromeMotionMs).toLong()+48L);ready=true}}
        ready&&settled
    }else false
    val combinedRequested=profile?.let{it.combinedRaw||it.panel==PlanJProfileRegistry.PanelStrategy.COMBINED}==true
    // Arbitrarily interleaved map/tower/video/radio/chrome cannot be flattened
    // into one topmost rectangle. Use one window compositor with independent
    // panel layers and a common clock for the combined variants.
    val combinedGeometry:PlanJCombinedGeometry?=null
    // Cast must not certify a new root epoch with old independently sampled
    // map metadata. One clock publishes motion and metadata atomically on seek.
    val visibleOnboards = if (app.inPip || app.timing==null) 0 else
        app.tiles.count { !it.protectedCompositionHidden && it.channel.racingNumber != null }
    val hasLegacyHudClockConsumer = mountHud && !app.inPip && (app.laptopActive || app.mapMode != MapMode.OFF ||
        app.towerOpen || visibleOnboards>0 || app.radioOpen && !controllerOnly && app.timing != null)
    // Legacy controls normally keep independent draw clocks. While a local
    // replay is paused share the event-driven HUD clock, including seek wakeups.
    val pausedHud = profile == null && hasLegacyHudClockConsumer && !app.playing && !app.isLive &&
        !app.castingActive && !app.castPlaybackHandedOff && app.hudLocalClockPlayer != null
    val localTvHud = mountHud && app.isTv && localEligible && profile == null && !app.inPip &&
        app.hudLocalClockPlayer != null && shouldShareTvReplayHudClock(
            mapVisible = app.mapMode != MapMode.OFF || app.laptopActive,
            towerVisible = app.towerOpen || app.laptopActive,
            badgesVisible = visibleOnboards > 0,
        )
    val sharedHudClock = rememberHudMediaClock(app, captureOwnership != null || pausedHud || localTvHud ||
        (profile?.let { (it.coordinated || combinedRequested) && (activeRoles.isNotEmpty() || hasLegacyHudClockConsumer) }
            ?: (OverlayAtlasExperiment.coordinated && hasLegacyHudClockConsumer)),
        motionRequired = captureOwnership != null || (!app.inPip &&
            (app.laptopActive || app.mapMode != MapMode.OFF)))
    if(captureOwnership!=null&&sharedHudClock!=null){
        val token=remember(captureOwnership,sharedHudClock){Any()}
        val ready={sharedHudClock.epoch.longValue==app.hudClockEpoch}
        DisposableEffect(captureOwnership,token){
            val role=captureOwnership.allocateRole("hud-clock-epoch")
            val admitted=captureOwnership.addSupplementalFrameOwner(token,role,{sharedHudClock.epoch.longValue.takeIf{ready()}},ready)
            onDispose{captureOwnership.remove(token,admitted)}
        }
        LaunchedEffect(captureOwnership,sharedHudClock.epoch.longValue){captureOwnership.childChanged()}
    }
    val legacyOptions=LocalPlanIHudOptions.current
    if(captureOwnership!=null){
        val roles=buildSet {
            if(!app.inPip && app.timing!=null && (if(app.laptopActive)app.timing!!.outline.size>=8 else app.mapMode!=MapMode.OFF))add("map")
            if(!app.inPip && (app.towerOpen||app.laptopActive))add("tower")
        }
        val panel=app.activeMapPanel
        val spot=app.towerSpot
        val rootKey=listOf(width,height,density.density,density.fontScale,app.hudClockEpoch,app.timing,
            app.mapMode,panel.x,panel.y,panel.w,panel.h,panel.rotation,app.towerOpen,
            spot.x,spot.y,spot.w,spot.h,app.mapOpacity,app.towerOpacity,app.towerFontScale,
            app.mapLocked,app.towerLocked,app.inPip,app.laptopActive,app.layoutMode,
            app.trackLogoAnchored,app.chromeVisible,app.arranging,app.settings.overlayRendererMode,
            app.pitDriver,app.pitGapsToLeader,app.pitCircleFlipped,app.mapDotSizeDp,app.mapLabelSizeSp,
            app.hinge,app.settings.mapDriverSelection,app.targetCount,edgeInset,cornerRadius,
            app.countdownOverScreen,app.settings.captionAppearance,app.settings.subtitles,
            app.combinedOverlayPlan,app.castPlaybackHandedOff,app.externalDisplayActive,
            viewerOutput?.submitted,
            app.tiles.map{listOf(it.id,it.x,it.y,it.w,it.h,it.z,it.protectedCompositionHidden)})
        androidx.compose.runtime.SideEffect{captureOwnership.configure(rootKey,roles)}
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalHudMediaClock provides sharedHudClock,
        LocalReplayHud provides app.ordinaryNativeHud,
        LocalPlanJScene provides localScene, LocalPlanJSurfaceStable provides surfaceReady,
        LocalPlanIHudOptions provides (localScene?.options ?: legacyOptions),
        LocalBakedViewerRevisions provides captureOwnership) {
        if(!controllerOnly)BakedUnknownLayer() // normal sender can contain separate platform video/UI windows
        Box(Modifier.fillMaxSize().recordBakedCastOverlay(captureOverlay, showOnSender = !controllerOnly)) {
        if (captureCaptions && !app.castPlaybackHandedOff && !app.externalDisplayActive) {
            Box(Modifier.fillMaxSize().then(videoTransform)) { ViewerComposedCaptions(app) }
        }
        Box(Modifier.fillMaxSize()) uiLayer@ {
        ViewerTileLayer(app, width, height, videoTransform, edgeInset, cornerRadius, screenMotionMs,
            controllerOnly, captureOverlay, viewerOutput, visibleOnboards, mountHud, hudTiming, combinedGeometry)
        if (app.inPip) return@uiLayer

        // Team radio sits between the video and the playback controls.
        if (app.radioOpen && !controllerOnly) app.timing?.let { timing ->
            val docked = app.radioDockArea != null
            Box(Modifier.zIndex(viewerChromeZ(-1)).then(if (docked) Modifier.fillMaxSize().then(videoTransform) else Modifier)) {
                RadioPanel(app, timing, width, height)
            }
        }
        // Laptop mode has the tower below the hinge already.
        if (combinedGeometry==null && app.towerOpen && !app.laptopActive && !app.trackLogoAnchored) hudTiming?.takeIf { it.laps.isNotEmpty() }?.let { timing ->
            if (app.combinedOverlayPlan != null) {
                // The tower is outside mapGestures so dragging it cannot accidentally grab the
                // circuit underneath. Apply the same transforms as the feed/map canvas instead.
                Box(
                    Modifier.fillMaxSize().then(videoTransform)
                        .zIndex(viewerChromeZ(-1))
                ) {
                    TowerPanel(app, timing, width, height)
                }
            } else {
                Box(Modifier.zIndex(viewerChromeZ(-1))) {
                    TowerPanel(app, timing, width, height)
                }
            }
        }

        // No feed on screen with F1's graphics: the time left goes up top, clear of the edge map
        // and below the controls when they're up. Laptop mode has it in its lower panel.
        if(combinedGeometry!=null&&profile!=null&&localScene!=null)
            PlanJCombinedHud(app,localScene,profile,activeRoles,combinedGeometry,width,height,Modifier.zIndex(viewerChromeZ(-1)))
        ViewerCountdown(app, screenMotionMs)

        if (mountHud && !app.arranging && !app.externalDisplayActive && (!controllerOnly || captureOverlay != null)) {
            val topClear = cutouts.filter { it.top <= 0 && it.bottom > 0 }.maxOfOrNull { it.bottom } ?: 0
            val safeTop = with(density) { topClear.toDp() } + if (app.chromeVisible) 70.dp else 12.dp
            OvertakeOverlay(app, Modifier.align(Alignment.TopStart).zIndex(CHROME_Z)
                .padding(top = safeTop, start = 8.dp, end = 8.dp).fillMaxWidth(), baked = captureOverlay != null)
        }

        ViewerChrome(app, controllerOnly, chromeMotionMs, cutouts, width, height)

        if (!app.replayClipRunning && !controllerOnly) Messages(app, Modifier.zIndex(viewerChromeZ(1)).align(Alignment.Center))
        else if (app.replayClipRunning && !controllerOnly) Box(Modifier.fillMaxSize().zIndex(viewerChromeZ(3))
            .pointerInput(Unit) { detectTapGestures(onTap = { app.replayClipStopRequested = true }) })
        // In the corner, or centred where the screen is too narrow for a corner to mean much.
        if (!controllerOnly) {
            VotePrompt(app, Modifier.zIndex(viewerChromeZ(1)).align(if (compactWidth) Alignment.BottomCenter else Alignment.BottomEnd))
            NextLivePrompt(app, Modifier.zIndex(viewerChromeZ(1)).align(if (compactWidth) Alignment.BottomCenter else Alignment.BottomEnd))
        }

        // The explanation overlay, above everything. Shown once by itself, the first time.
        if (!controllerOnly) Box(Modifier.fillMaxSize().zIndex(viewerChromeZ(2))) {
            HelpOverlay(app, width, height, compact = with(density) { minOf(width, height).toDp() } < 600.dp)
        }
        LaunchedEffect(Unit) {
            if (!controllerOnly && !app.helpSeen && !app.isTv) {
                delay(HELP_FIRST_DELAY_MS)
                if (app.tiles.isNotEmpty()) app.showHelp()
            }
        }
        }
        }

    }
}

// Keep the animated countdown's frame reads local. Moving the timer as
// the controls fade should not repeat submitted-window and HUD projection.
@Composable
private fun androidx.compose.foundation.layout.BoxScope.ViewerCountdown(app: AppState, screenMotionMs: Int) {
    if (app.countdownOverScreen) app.timing?.let { timing ->
        val below by animateDpAsState(if (app.chromeVisible) 72.dp else 38.dp, tween(screenMotionMs, easing = EaseOut), label = "countdown")
        SessionCountdown(
            app, timing,
            Type.title2.copy(shadow = overlayShadow),
            Modifier.zIndex(viewerChromeZ(-1)).align(Alignment.TopStart).padding(top = below),
            bakedRole="session-countdown",
        )
    }
}

// Submitted window revisions can change without any change to the toolbar,
// messages or prompts. Scope those reads to the tile and map composition.
@Composable
private fun ViewerTileLayer(
    app: AppState, width: Float, height: Float, videoTransform: Modifier,
    edgeInset: Float, cornerRadius: Float, screenMotionMs: Int, controllerOnly: Boolean,
    captureOverlay: BakedCastOverlay?, viewerOutput: ViewerOutput?, visibleOnboards: Int,
    mountHud: Boolean, hudTiming: SessionTiming?, combinedGeometry: PlanJCombinedGeometry?,
) {
    val density = LocalDensity.current
    // Video, overlays and touch targets share the same canvas at every control opacity.
    Box(
        Modifier
            .fillMaxSize()
            .then(videoTransform)
            .mapGestures(app, density)
    ) {
        // The pop-out is this same screen with one feed filling it: the feed keeps its video
        // surface, so its decoder carries on rather than restarting from the next keyframe.
        val popped = if (app.inPip) app.pipTile() else null
        val badgeClock = if (shouldShareOnboardBadgeClock(app.inPip, app.timing != null,
                visibleOnboards)) {
            rememberMapTimeState(app)
        } else null
        val host = app.protectedRollingScenePlayer ?: app.singleDecoderScenePlayer
        val atlas = host?.let(app::installedAtlasFor)
        val submitted = viewerOutput?.submitted?.takeIf {
            atlas != null && it.atlasGeneration == atlas.generation && it.sourceRevision == atlas.sourceRevision
        }
        // Baked Capture owns an independent video plane; a local
        // multi-feed activation state cannot suppress its tile painters.
        // When that route has a tracked atlas, exact submitted windows
        // are still the required camera/geometry evidence.
        val independentCapture = captureOverlay != null || controllerOnly
        val preview = if(independentCapture) null else app.preparingPreviewTile
        val avcPresentation = app.avcHandoff.presentation.takeUnless { independentCapture || app.inPip }
        val displayedWindows = submitted?.windows ?: avcPresentation?.scene?.windows
        val displayedLabels = atlas?.sourceLabels ?: avcPresentation?.labels
        val painterProjection = remember(displayedWindows, displayedLabels) {
            ViewerPainterProjection(displayedWindows, displayedLabels)
        }
        fun presentedWindow(tile: Tile) = painterProjection.window(tile.id, tile.feed.sourceStream.profileLabel)
        fun visible(tile: Tile, window: app.grandvisor.scene.VideoWindow?) =
            viewerTileControlVisible(hidden=tile.protectedCompositionHidden,
                pipVisible=popped==null||tile===popped, tracksAtlasOutput=host!=null&&viewerOutput!=null || avcPresentation != null,
                hasSubmittedWindow=window!=null, independentCapture=independentCapture,
                awaitingLocalMultiview=app.awaitingLocalMultiview, localPreview=tile===preview)
        fun presentedSlot(tile: Tile, window: app.grandvisor.scene.VideoWindow?) = when {
            preview === tile -> app.retainedDirectPreviewSlot(tile, width, height) ?: previewSlot(width, height)
            window != null && (window.x != tile.x || window.y != tile.y || window.width != tile.w) ->
                Slot(window.x, window.y, window.width)
            else -> if(independentCapture)null else tvStartupSlot(app, width, height)
        }
        // Match the committed encoded window's painter order. On baked
        // capture explicitly move keyed children into that order as well:
        // a retained parent RenderNode must record the exact changed order,
        // not merely a new root revision with old child stacking.
        val paintTiles = if (captureOverlay != null || displayedWindows != null)
            painterProjection.painterOrder(app.tiles, { it.id }, { it.feed.sourceStream.profileLabel }, { it.z })
        else app.tiles
        // The requested Tile may already have been replaced or removed,
        // while the installed atlas still displays its previous picture.
        // Snapshot chrome comes only from that atlas's verified mapping.
        val retainedTiles = if (independentCapture || app.inPip || submitted == null || atlas == null)
            emptyList() else submitted.windows.mapNotNull { window ->
                val old = app.installedClearTilePresentation(atlas, window) ?: return@mapNotNull null
                if (app.tiles.any { it.id == old.id && it.feed.sourceStream.profileLabel == old.sourceLabel }) null
                else old to window
            }
        paintTiles.forEach { tile ->
            val window = presentedWindow(tile)
            if (visible(tile, window)) {
                key(tile.id) { TileView(app, tile, controlsOnly = true,
                    presetSlot = presentedSlot(tile, window), presentedHeight = window?.height,
                    presentedWindow = window, presentedWindows = displayedWindows, badgeClock = badgeClock) }
            }
        }
        retainedTiles.forEach { (tile, window) -> key("retained-content",tile.id) {
            RetainedTileContent(app,tile,window,submitted!!.windows,badgeClock)
        } }
        if (app.inPip) return@Box

        // Laptop mode: the half below the hinge is the timing tower and the map. It rises in
        // as the feeds glide into place and sinks away when the phone opens flat, while the
        // usual map fades the other way; one curve, one duration, as the feeds.
        val laptop = app.laptopActive && app.hinge != null
        // The last hinge seen, so the panel still knows its place while it leaves.
        var lastHinge by remember { mutableStateOf(app.hinge) }
        app.hinge?.let { lastHinge = it }
        val swap = remember(screenMotionMs) { tween<Float>(screenMotionMs, easing = EaseOut) }
        val slide = remember(screenMotionMs) { tween<IntOffset>(screenMotionMs, easing = EaseOut) }
        val showMap = remember(swap) { fadeIn(swap) }
        val hideMap = remember(swap) { fadeOut(swap) }
        val showLaptop = remember(swap) { showMap + slideInVertically(slide) { it / 2 } }
        val hideLaptop = remember(swap) { hideMap + slideOutVertically(slide) { it / 2 } }
        AnimatedVisibility(
            laptop,
            Modifier.zIndex(1e9f),
            enter = showLaptop,
            exit = hideLaptop,
        ) {
            if(transition.isRunning)BakedUnknownLayer()
            val top = lastHinge?.second ?: height
            Box(Modifier.fillMaxSize().bakedVisual("laptop-panel",listOf(top,width,height))) {
                LaptopPanel(
                    app, app.timing,
                    Modifier
                        .offset { IntOffset(0, top.roundToInt()) }
                        .requiredSize(with(density) { width.toDp() }, with(density) { (height - top).coerceAtLeast(0f).toDp() }),
                )
                // Laptop mode's own map window: moved, resized and turned like the regular one.
                app.timing?.takeIf { it.outline.size >= 8 }?.let { MapPanelView(app, it) }
            }
        }
        // The feeds' headers, above the map so its cars never cover a speaker or a menu.
        val painterProof = if (BuildConfig.DEBUG) LocalHudProofTilePainter.current else null
        Box(Modifier.fillMaxSize().zIndex(1.5e9f).then(
            if(painterProof==null)Modifier else Modifier.drawWithContent {
                painterProof.trace("HEADER_PARENT_DRAW order="+paintTiles.joinToString(",") { tile ->
                    "${tile.id}:${presentedWindow(tile)?.z ?: tile.z}"
                }+" size=$size")
                drawContent()
            })) {
            paintTiles.forEach { tile ->
                val window = presentedWindow(tile)
                if (visible(tile, window)) key(tile.id) {
                    TileHeader(app, tile, presentedSlot(tile, window), window?.z ?: tile.z)
                }
            }
            retainedTiles.forEach { (tile, window) -> key("retained-header",tile.id) {
                RetainedTileHeader(app,tile,window,submitted!!.windows.size,
                    host?.installedArchiveProgrammeLabel == tile.sourceLabel)
            } }
        }
        // Tile-test diagnostics belong to the whole test surface, not the first feed.
        // This keeps both selected feed reports readable in side-by-side layouts.
        if (app.layoutMode == LayoutMode.TILE_TEST) {
            val context = LocalContext.current
            val inspectorText = HevcFeedProfileCapture.diagnostic
            val inspectorScroll=rememberScrollState()
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .zIndex(1.6e9f)
                    .bakedVisual("inspector:panel",listOf(inspectorText),read={listOf(inspectorScroll.value)})
                    .background(Color.Black.copy(alpha = 0.78f))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Column(Modifier.fillMaxWidth().verticalScroll(inspectorScroll)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BakedVisualText(
                            role="inspector:title", text="F1 STREAM INSPECTOR",
                            style = Type.caption.copy(color = Ink.secondary, fontWeight = FontWeight.Bold)
                        )
                        Spacer(Modifier.weight(1f))
                        BakedVisualText(
                            role="inspector:copy", text="COPY REPORT",
                            style = Type.caption.copy(color = Ink.primary, fontWeight = FontWeight.Bold),
                            modifier = Modifier
                                .pressable {
                                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("GrandVisor HEVC stream diagnostics", inspectorText))
                                    android.widget.Toast.makeText(context, "Inspector report copied", android.widget.Toast.LENGTH_SHORT).show()
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        )
                    }
                    BakedVisualText(
                        role="inspector:report",text=inspectorText,
                        style = Type.caption.copy(color = Ink.primary, shadow = overlayShadow)
                    )
                }
            }
        }
        if (app.trackLogoAnchored && app.towerOpen) hudTiming?.takeIf { it.laps.isNotEmpty() }?.let { timing ->
            // Keep the tracker visible and movable over the sidebar as well as over video.
            Box(ControlCluster.zIndex(5e8f)) {
                TowerPanel(app, timing, width, height)
            }
        }
        // Above every tile (their z grows by one per touch), below the controls.
        hudTiming?.let { timing ->
            AnimatedVisibility(!laptop && combinedGeometry==null, ControlCluster.fillMaxSize().zIndex(1e9f), enter = showMap, exit = hideMap) {
                if(transition.isRunning)BakedUnknownLayer()
                if(combinedGeometry==null)when (app.mapMode) {
                    MapMode.TRACK -> Box(Modifier.fillMaxSize()) { MapPanelView(app, timing) }
                    MapMode.PIT -> Box(Modifier.fillMaxSize()) { PitCircleView(app, timing) }
                    MapMode.EDGE -> Box(Modifier.fillMaxSize()) {
                        EdgeMap(app, timing, width, height, edgeInset, cornerRadius)
                    }
                    MapMode.OFF -> Unit
                }
            }
        }
        // Keep the broadcast TV composition visible while the timing endpoint is connecting.
        // A blank reserved sidebar looked like a broken layout and hid the actual failure state.
        val tvPlan = app.combinedOverlayPlan
        if (mountHud && !laptop && (app.layoutMode == LayoutMode.TV || app.panelLayout.isF1Style) && tvPlan != null) {
            val status = app.mapStatus ?: "Waiting for timing data…"
            if (app.towerOpen && (app.timing == null || app.timing?.laps?.isEmpty() == true)) {
                val spot = app.towerSpot
                val area = if (spot.w > 0f && spot.h > 0f) Area(spot.x, spot.y, spot.w, spot.h) else tvPlan.tower
                TvOverlayPending(null, area, status, app.timingDiagnostics, app.tvDecoderDiagnostic)
            }
            if (!app.trackLogoAnchored && app.mapMode == MapMode.TRACK && tvPlan.map.w > 0f && tvPlan.map.h > 0f &&
                (app.timing == null || (app.timing?.outline?.size ?: 0) < 8)
            ) {
                TvOverlayPending("TRACK MAP", tvPlan.map, status, app.timingDiagnostics, app.tvDecoderDiagnostic)
            }
        }
    }
}

@Composable
internal fun androidx.compose.foundation.layout.BoxScope.ViewerChrome(
    app: AppState, controllerOnly: Boolean, chromeMotionMs: Int, cutouts: List<Rect>,
    width: Float, height: Float, openCameras: () -> Unit = app::openPickerForPlaying,
) {
    val density = LocalDensity.current
    val feedsFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val audioFocus = remember { FocusRequester() }
    val fade = remember(chromeMotionMs) { tween<Float>(chromeMotionMs, easing = EaseOut) }
    val showChrome = remember(fade) { fadeIn(fade) }
    val hideChrome = remember(fade) { fadeOut(fade) }
    val topBand = with(density) { 64.dp.toPx() }
    val bottomBand = with(density) { 150.dp.toPx() }
    val top = remember(cutouts, width, topBand) { clearOf(cutouts, width, 0f, topBand) }
    val bottom = remember(cutouts, width, height, bottomBand) {
        clearOf(cutouts, width, height - bottomBand, height)
    }
    AnimatedVisibility(
        app.chromeVisible && !controllerOnly,
        ControlCluster.zIndex(CHROME_Z).align(Alignment.TopCenter),
        enter = showChrome, exit = hideChrome,
    ) {
        TopChrome(app, top, feedsFocus, playFocus.takeUnless { app.arranging }, openCameras)
    }
    if (!app.isTv) AnimatedVisibility(
        app.chromeVisible && !controllerOnly,
        ControlCluster.zIndex(CHROME_Z).align(Alignment.CenterEnd),
        enter = showChrome, exit = hideChrome,
    ) { PlayerRail(app, entryFocus = feedsFocus, returnFocus = audioFocus.takeUnless { app.arranging },
        openCameras = openCameras) }
    // The playback controls step aside while arranging, so the bottom feeds can be seen.
    AnimatedVisibility(
        app.chromeVisible && !app.arranging && !controllerOnly,
        ControlCluster.zIndex(CHROME_Z).align(Alignment.BottomCenter),
        enter = showChrome, exit = hideChrome,
    ) {
        BottomChrome(app, bottom, railFocus = feedsFocus.takeUnless { app.isTv },
            audioFocus = audioFocus, playButton = playFocus, topFocus = feedsFocus.takeIf { app.isTv })
    }
}

@Composable
internal fun BakedPresentationCanvas(app: AppState, window: android.view.Window, sourceWidth: Int, sourceHeight: Int,
    session: app.grandvisor.cast.BakedCastLiveSession) {
    // A retiring presentation must never adopt its replacement's session.
    if (app.bakedCastSession !== session) return
    val width = sourceWidth.toFloat()
    val height = sourceHeight.toFloat()
    val density = LocalDensity.current
    LaunchedEffect(app.layoutRequest, session) {
        if (app.bakedCastSession === session && Layouts.validCanvas(width, height)) app.layoutIfRequested(width, height)
    }
    val captureOwnership=remember(session){if(OverlayAtlasExperiment.bakedRevisionReuse)BakedViewerRevisions()else null}
    val overlay = remember(session) { BakedCastOverlay({ BakedCastVideoPlacement.viewer(1f, 1f, 0f) },
        Ink.background.toArgb(),viewerRevisions=captureOwnership) }
    val output = remember(session) { ViewerOutput() }
    val reducedMotion = LocalReduceMotion.current
    val motion = if (reducedMotion) 0 else Motion.SCREEN_MS
    Box(Modifier.fillMaxSize().background(Ink.background)) {
        PlaybackVideoCanvas(app, width, height, window, Rect(0, 0, sourceWidth, sourceHeight), overlay, true, session, output)
        ViewerLayers(app, width, height, Modifier, with(density) { 30.dp.toPx() },
            rememberScreenCornerRadius(), motion, 0, emptyList(), with(density) { width.toDp() } < 600.dp,
            true, overlay, true,captureOwnership, output)
    }
}

/**
 * A finger on the circuit moves the map and a second finger resizes or rotates it.
 * Claim only an actual drag so taps can still reach a driver or feed underneath.
 */
private fun Modifier.mapGestures(app: AppState, density: androidx.compose.ui.unit.Density): Modifier {
    if (app.mapLocked) return this
    // The map's window: the regular one in Track or Pit style, or laptop mode's own.
    val circle = !app.laptopActive && app.mapMode == MapMode.PIT
    val window = app.laptopActive || app.mapMode.inWindow
    // The adaptive layouts dock the tower while the logo map moves independently.
    val freeLogoMap = app.trackLogoAnchored && app.panelLayout.adaptiveRail
    val lineGestures = freeLogoMap || (app.arranging || app.combinedOverlaysFloating) &&
        !(app.combinedOverlaysDocked && !app.trackLogoAnchored)
    val trackHandles = !circle && window &&
        shouldShowMapControls(app.isTv || app.layoutMode == LayoutMode.TV, app.arranging,
            app.combinedOverlaysFloating, app.combinedOverlaysDocked && !app.trackLogoAnchored) &&
        (!app.combinedOverlaysDocked || app.trackLogoAnchored || app.layoutMode == LayoutMode.TV)
    if (!window || (!lineGestures && !trackHandles)) return this
    val timing = app.timing ?: return this
    // Keyed on circuit, not the changing live timing snapshot or panel dimensions.
    return pointerInput(timing.circuitKey, timing.outline.size, lineGestures, trackHandles, app.mapLocked, app.laptopActive, circle) {
        val reach = with(density) { 22.dp.toPx() }
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val now = app.timing ?: return@awaitEachGesture
            // Resolve the visible controls BEFORE the track-line hit test. A handle and a
            // racing-line hit can coincide; the handle must own the whole resize gesture.
            val control = if (trackHandles) trackControlAt(app, now, density, down.position) else null
            if (control == TrackControlHit.LOCK || control == TrackControlHit.MOVE) return@awaitEachGesture
            val resizing = control == TrackControlHit.RESIZE
            val grabbed = resizing || (lineGestures && if (circle)
                pitCircleTouched(app, down.position.x, down.position.y, LABEL_ROOM.toPx())
            else mapLineTouched(app, now, down.position.x, down.position.y,
                exteriorMapMargin(density, app.activeMapPanel.w, app.activeMapPanel.h, app.mapLabelSizeSp), reach))
            if (!grabbed) return@awaitEachGesture
            val gesturePanel = app.activeMapPanel
            app.mapGrabbed = true
            var dragging = false
            try {
                var travel = Offset.Zero
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (app.mapLocked || app.activeMapPanel !== gesturePanel) break
                    val pan = if (resizing) event.changes.firstOrNull { it.id == down.id }
                        ?.let { it.position - it.previousPosition } ?: Offset.Zero else event.calculatePan()
                    val zoom = if (resizing) 1f else event.calculateZoom()
                    val turn = if (resizing || circle) 0f else event.calculateRotation()
                    var appliedPan = pan
                    if (!dragging) {
                        travel += pan
                        dragging = travel.getDistance() > viewConfiguration.touchSlop || zoom != 1f || turn != 0f
                        if (dragging && resizing) appliedPan = travel
                    }
                    if (dragging) {
                        if (resizing) {
                            val live = app.activeMapPanel
                            app.arrangeMap(Offset.Zero, mapHandleScale(appliedPan.x, appliedPan.y, live.w, live.h), 0f)
                        } else app.arrangeMap(pan, zoom, turn)
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { if (resizing) it.id == down.id && it.pressed else it.pressed })
            } finally {
                app.mapGrabbed = false
                if (dragging && app.activeMapPanel === gesturePanel) app.storeMapPanel()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Glyph(icon: ImageVector, description: String, size: Int = 24, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val role=rememberBakedRole("tile-glyph")
    val interaction=rememberBakedInteractionSource(role?.let{"$it:indication"})
    PlayerHint(description) { hint ->
        val button:@Composable ()->Unit={ IconButton(
            onClick = onClick,
            interactionSource=interaction,
            modifier = modifier.then(hint).tvFocusRing().size(48.dp).bakedVisual(role,listOf(icon,description,size))
                .bakedFeedback(role?.let{"$it:feedback"},interaction,circular=true,color=Ink.primary),
            colors = IconButtonDefaults.iconButtonColors(
                containerColor = Ink.surfaceHigh.copy(alpha = 0.72f),
                contentColor = Ink.primary,
            ),
        ) {
            Icon(icon, contentDescription = description, modifier = Modifier.size(size.dp))
        }}
        if(interaction==null)button()
        else androidx.compose.runtime.CompositionLocalProvider(LocalRippleConfiguration provides null,content=button)
    }
}

/** Padding that keeps a row's buttons out from under the camera, at least [base]. */
@Composable
private fun Modifier.clear(of: Clearance, base: androidx.compose.ui.unit.Dp): Modifier {
    val density = LocalDensity.current
    val gap = 6.dp
    return padding(
        start = maxOf(base, with(density) { of.start.toDp() } + if (of.start > 0f) gap else 0.dp),
        end = maxOf(base, with(density) { of.end.toDp() } + if (of.end > 0f) gap else 0.dp),
    )
}

private enum class TvPlayerPanel { FEEDS, LAYOUT, RACE_DATA }

@Composable
private fun TopChrome(
    app: AppState,
    cutout: Clearance,
    feedsFocus: FocusRequester,
    transportFocus: FocusRequester?,
    openCameras: () -> Unit = app::openPickerForPlaying,
) {
    val showOverlayToggles = !app.laptopActive
    val retryAvailable = app.singleDecoderFailure != null ||
        (app.protectedRollingScenePlayer ?: app.singleDecoderScenePlayer)?.problem != null
    val actionCount = 3 + (if (app.isTv) 3 else 0) +
        (if (showOverlayToggles) 2 else 0) + (if (retryAvailable) 1 else 0)
    val actionWidth = actionCount * 48
    val navigation = if (app.isTv) Modifier.remoteTools(transportFocus) else Modifier
    val title: @Composable RowScope.() -> Unit = {
        PlayerHint("Stop watching") { hint ->
            GlyphButton(Icons.Rounded.Close, "Stop watching", Modifier.helpAnchor(app, "close").then(hint)) {
                app.requestViewerExit(CampaignExit.Source.CLOSE)
            }
        }
        Text(app.playingTitle, style = Type.headline, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
    }
    val actions: @Composable () -> Unit = {
        GoogleCastPlayerButton(app)
        val lockDescription = if (app.arranging) "Lock layout" else "Unlock to move and resize"
        PlayerHint(lockDescription) { hint ->
            GlyphButton(if (app.arranging) Icons.Rounded.LockOpen else Icons.Rounded.Lock,
                lockDescription, Modifier.helpAnchor(app, "lock").then(hint), onClick = app::toggleArranging)
        }
        if (app.isTv) TvPlayerTools(app, feedsFocus, openCameras)
        if (showOverlayToggles) {
            PlayerOverlayToggle(Icons.Rounded.Map, "track map", app.mapMode != MapMode.OFF,
                Modifier.helpAnchor(app, "map-toggle")) {
                app.toggleMapVisibility()
                app.showChrome()
            }
            PlayerOverlayToggle(Icons.Rounded.FormatListNumbered, "timing tower", app.towerOpen,
                Modifier.helpAnchor(app, "tower-toggle")) {
                app.toggleTower()
                app.showChrome()
            }
        }
        if (retryAvailable) {
            PlayerHint("Retry single decoder") { hint ->
                GlyphButton(Icons.Rounded.Refresh, "Retry single decoder", hint, onClick = app::retrySingleDecoder)
            }
        }
        PlayerHint("What everything does") { hint ->
            GlyphButton(Icons.Rounded.HelpOutline, "What everything does", hint, onClick = app::showHelp)
        }
    }

    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.88f), Color.Transparent)))
            .clear(cutout, 8.dp).padding(top = 6.dp, bottom = 10.dp),
    ) {
        val compact = ChromeLayoutPolicy.compact(maxWidth.value, LocalDensity.current.fontScale)
        if (!compact && maxWidth >= (actionWidth + 152).dp) {
            Row(Modifier.fillMaxWidth().then(navigation),
                verticalAlignment = Alignment.CenterVertically) {
                title()
                actions()
            }
        } else {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, content = title)
                Row(Modifier.horizontalScroll(rememberScrollState()).then(navigation),
                    verticalAlignment = Alignment.CenterVertically) {
                    actions()
                }
            }
        }
    }
}

@Composable
private fun TvPlayerTools(app: AppState, feedsFocus: FocusRequester, openCameras: () -> Unit) {
    val layoutFocus = remember { FocusRequester() }
    val dataFocus = remember { FocusRequester() }
    var returnTo by remember { mutableStateOf<TvPlayerPanel?>(null) }
    val panelOpen = when (returnTo) {
        TvPlayerPanel.FEEDS -> app.picker != null
        TvPlayerPanel.LAYOUT -> app.layoutSheetOpen
        TvPlayerPanel.RACE_DATA -> app.mapSheetOpen
        null -> false
    }
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(returnTo, panelOpen, windowFocused, app.wantFeedFocus) {
        if (panelOpen || !windowFocused) return@LaunchedEffect
        val target = when (returnTo) {
            TvPlayerPanel.FEEDS -> feedsFocus
            TvPlayerPanel.LAYOUT -> layoutFocus
            TvPlayerPanel.RACE_DATA -> dataFocus
            null -> feedsFocus.takeIf { app.wantFeedFocus }
        } ?: return@LaunchedEffect
        // Wait for the closing panel's focus nodes to detach. If chrome was also
        // reattached on this frame, give its focus target the next frame to register.
        repeat(2) {
            androidx.compose.runtime.withFrameNanos { }
            if (runCatching { target.requestFocus() }.getOrDefault(false)) {
                returnTo = null
                app.wantFeedFocus = false
                return@LaunchedEffect
            }
        }
    }
    PlayerHint("Feeds") { hint ->
        GlyphButton(Icons.Rounded.Videocam, "Feeds",
            Modifier.focusRequester(feedsFocus).helpAnchor(app, "add").tvFocusReceipt(app, "Feeds").then(hint)) {
            returnTo = TvPlayerPanel.FEEDS
            openCameras()
        }
    }
    PlayerHint("Layout") { hint ->
        GlyphButton(Icons.Rounded.GridView, "Layout",
            Modifier.focusRequester(layoutFocus).helpAnchor(app, "layout").tvFocusReceipt(app, "Layout").then(hint)) {
            returnTo = TvPlayerPanel.LAYOUT
            app.layoutSheetOpen = true
            app.showChrome()
        }
    }
    PlayerHint("Race Data") { hint ->
        GlyphButton(Icons.Rounded.FormatListNumbered, "Race Data",
            Modifier.focusRequester(dataFocus).helpAnchor(app, "map").tvFocusReceipt(app, "Race data").then(hint)) {
            returnTo = TvPlayerPanel.RACE_DATA
            app.mapSheetOpen = true
            app.showChrome()
        }
    }
}

@Composable
internal fun PlayerOverlayToggle(
    icon: ImageVector,
    label: String,
    visible: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val description = if (visible) "Hide $label" else "Show $label"
    PlayerHint(description) { hint ->
        GlyphButton(icon, description, modifier.then(hint).semantics {
            role = Role.Switch
            toggleableState = ToggleableState(visible)
        }, selected = visible, onClick = onClick)
    }
}

private fun Modifier.remoteJump(key:Key, destination:FocusRequester?):Modifier =
    if (destination == null) focusGroup() else onPreviewKeyEvent { event ->
        event.type == KeyEventType.KeyDown && event.key == key &&
            runCatching { destination.requestFocus(FocusDirection.Enter) }.getOrDefault(false)
    }.focusGroup()

internal fun Modifier.remoteTransport(top:FocusRequester?) = remoteJump(Key.DirectionUp,top)

internal fun Modifier.remoteTools(transport:FocusRequester?) = remoteJump(Key.DirectionDown,transport)

@Composable
private fun PlayerRail(
    app: AppState,
    modifier: Modifier = Modifier,
    entryFocus: FocusRequester? = null,
    returnFocus: FocusRequester? = null,
    openCameras: () -> Unit = app::openPickerForPlaying,
) {
    Column(modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End))
        .padding(end = 10.dp).shadow(3.dp, controlShape(), clip = false).background(UiInk.surface, controlShape()).finish(24.dp)
        .padding(3.dp).remoteJump(Key.DirectionLeft,returnFocus),
        horizontalAlignment = Alignment.CenterHorizontally) {
        PlaybackControl("Cameras", icon = Icons.Rounded.Videocam,
            modifier = Modifier.helpAnchor(app, "add").tvFocusReceipt(app, "Feeds")
                .then(if (entryFocus != null) Modifier.focusRequester(entryFocus) else Modifier),
            onClick = openCameras)
        PlaybackControl("Layout", icon = Icons.Rounded.GridView,
            modifier = Modifier.helpAnchor(app, "layout").tvFocusReceipt(app, "Layout")) {
            app.layoutSheetOpen = true
            app.showChrome()
        }
        PlaybackControl("Race data", icon = Icons.Rounded.FormatListNumbered,
            modifier = Modifier.helpAnchor(app, "map").tvFocusReceipt(app, "Race data")) {
            app.mapSheetOpen = true
            app.showChrome()
        }
    }
}

@Composable
internal fun PlaybackControl(
    description: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    value: String? = null,
    emphasized: Boolean = false,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val foreground = when {
        emphasized -> UiInk.onAccent
        selected -> UiInk.selection
        else -> UiInk.primary
    }
    val background = when {
        emphasized -> UiInk.accent
        selected -> UiInk.selectedSurface
        else -> Color.Transparent
    }
    PlayerHint(description) { hint ->
        Box(
            modifier.then(hint).widthIn(min = 48.dp).heightIn(min = 48.dp)
                .semantics { contentDescription = description; role = Role.Button }
                .pressable(scaleTo = 1f, feedbackRadius = 24.dp, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.height(30.dp).widthIn(min = 36.dp).clip(controlShape())
                    .background(background).finish(15.dp)
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (icon != null && value != null) {
                    Row(Modifier.width(96.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(icon, null, tint = foreground, modifier = Modifier.size(20.dp).matrixGlyph())
                        Text(value, style = UiType.caption.copy(color = foreground), maxLines = 1)
                    }
                } else if (icon != null) Icon(icon, null, tint = foreground, modifier = Modifier.size(21.dp).matrixGlyph())
                else if (value != null) Text(value, style = UiType.footnote.copy(color = foreground,
                    fontWeight = FontWeight.SemiBold), maxLines = 1)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BottomChrome(
    app: AppState,
    cutout: Clearance,
    railFocus: FocusRequester? = null,
    audioFocus: FocusRequester? = null,
    playButton: FocusRequester = remember { FocusRequester() },
    topFocus: FocusRequester? = null,
) {
    LaunchedEffect(app.wantPlayFocus) {
        if (app.wantPlayFocus) {
            playButton.requestFocus()
            app.wantPlayFocus = false
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(0f to Color.Transparent, 0.28f to Color.Black.copy(alpha = 0.8f), 1f to Color.Black.copy(alpha = 0.94f)))
            .clear(cutout, 8.dp)
            .padding(top = 8.dp, bottom = if (app.isTv) 6.dp else 2.dp)
    ) {
        PlaybackTimeline(app) {
            // Keep the visual pill slim while each button gets a full remote and touch target.
            Box(Modifier.horizontalScroll(rememberScrollState())) {
                Box(Modifier.matchParentSize().padding(vertical = 5.dp)
                    .shadow(4.dp, controlShape()).background(UiInk.surface, controlShape()).finish(24.dp))
                Row(Modifier.remoteTransport(topFocus).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    PlaybackControl("Back 10 seconds", icon = Icons.Rounded.Replay10) { app.skip(-10_000) }
                    PlaybackControl(if (app.playing) "Pause" else "Play",
                        modifier = Modifier.tvFocusReceipt(app, "Transport").focusRequester(playButton), emphasized = true,
                        icon = if (app.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        onClick = app::togglePlay)
                    PlaybackControl("Forward 10 seconds", icon = Icons.Rounded.Forward10) { app.skip(10_000) }
                    Spacer(Modifier.padding(horizontal = 3.dp).width(1.dp).height(16.dp).background(UiInk.outline))
                    PlaybackControl("Video quality ${app.settings.videoQuality.label}", value = app.settings.videoQuality.label) {
                        app.qualitySheetOpen = true
                        app.showChrome()
                    }
                    PlaybackControl("Playback speed ${speedLabel(app.playbackSpeed)}", value = speedLabel(app.playbackSpeed)) {
                        app.speedSheetOpen = true
                        app.showChrome()
                    }
                    PlaybackControl(if (app.settings.subtitles) "Closed captions on" else "Closed captions off",
                        icon = if (app.settings.subtitles) Icons.Rounded.ClosedCaption else Icons.Rounded.ClosedCaptionOff,
                        selected = app.settings.subtitles) {
                        app.captionsSheetOpen = true
                        app.showChrome()
                    }
                    PlaybackControl(if (app.mutedAll) "Audio muted" else "Audio",
                        icon = if (app.mutedAll) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp,
                        modifier = Modifier.helpAnchor(app, "mute")
                            .then(if (audioFocus != null) Modifier.focusRequester(audioFocus) else Modifier)
                            .focusProperties { if (railFocus != null) right = railFocus }) {
                        app.audioSheetOpen = true
                        app.showChrome()
                    }
                }
            }
        }
    }
}

// Only the timeline observes the running playback clock. Keep the floating buttons
// and their focus state outside clock-driven composition.
@Composable
private fun PlaybackTimeline(app: AppState, controls: @Composable () -> Unit) {
    var scrubbing by remember { mutableStateOf<Float?>(null) }
    val duration = app.durationMs
    val remoteFocus = remember { MutableInteractionSource() }
    val remoteFocused by remoteFocus.collectIsFocusedAsState()
    var remotePending by remember { mutableStateOf(false) }
    var remoteMoves by remember { mutableStateOf(0) }
    fun finishRemoteScrub() {
        if (!remotePending) return
        remotePending = false
        scrubbing?.let { app.seekTo((it * duration).toLong()) }
        scrubbing = null
    }
    // Every feed seeks only once the presses stop, wherever they ended up.
    LaunchedEffect(remoteMoves) {
        if (remotePending) {
            delay(REMOTE_SCRUB_SETTLE_MS)
            finishRemoteScrub()
        }
    }
    // Live streams scrub too, across however much of the broadcast F1 keeps (its rewind
    // window); the right end is the live edge.
    if (duration > 0) {
        // The flags sit on the line itself, under the thumb.
        Box(
            Modifier
                .helpAnchor(app, "scrubber")
                .remoteScrub(
                    remoteFocus,
                    onMove = { deltaMs ->
                        val from = scrubbing ?: (app.positionMs.toFloat() / duration)
                        scrubbing = (from + deltaMs.toFloat() / duration).coerceIn(0f, 1f)
                        remotePending = true
                        remoteMoves++
                    },
                    onDone = { finishRemoteScrub() },
                ),
            contentAlignment = Alignment.CenterStart,
        ) {
            ScrubberFlags(app, duration)
            AppleSlider(
                // The remote works the box around it: focused, the slider would keep every arrow.
                modifier = Modifier.focusProperties { canFocus = false },
                emphasised = remoteFocused,
                value = scrubbing ?: (app.positionMs.toFloat() / duration).coerceIn(0f, 1f),
                onValueChange = { scrubbing = it; app.showChrome() },
                onValueChangeFinished = {
                    scrubbing?.let { app.seekTo((it * duration).toLong()) }
                    scrubbing = null
                },
            )
        }
    }
    val shown = scrubbing?.let { (it * duration).toLong() } ?: app.positionMs
    val behind = (duration - shown).coerceAtLeast(0)
    val progress: @Composable () -> Unit = {
        when {
            app.isLive && (duration <= 0 || behind < LIVE_EDGE_MS) -> LiveMark()
            app.isLive -> Text("−" + clock(behind), modifier = Modifier.semantics { contentDescription = clock(behind) + " behind live" },
                style = Type.footnote.copy(color = Ink.primary))
            else -> Text(clock(shown), style = Type.footnote.copy(color = Ink.primary))
        }
    }
    val remaining: @Composable () -> Unit = {
        if (app.isLive) {
            Text("Go live", style = Type.footnote.copy(color = Ink.primary),
                modifier = Modifier.pressable(onClick = app::goLive)
                    .heightIn(min = 48.dp).padding(8.dp))
        } else {
            Text("−" + clock((duration - shown).coerceAtLeast(0)),
                style = Type.footnote.copy(color = Ink.primary))
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        progress()
        Box(Modifier.weight(1f).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
            controls()
        }
        remaining()
    }
}

@Composable
private fun PlayerAudioPanel(app: AppState) {
    fun close() { app.audioSheetOpen = false; app.showChrome() }
    PlayerOptionsPanel(onDismiss = ::close) {
        val closeFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { if (app.isTv) closeFocus.requestFocus() }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Audio", style = UiType.title2, modifier = Modifier.weight(1f))
                GlyphButton(Icons.Rounded.Close, "Close audio", Modifier.focusRequester(closeFocus), onClick = ::close)
            }
            PrimaryButton(if (app.mutedAll) "Unmute all feeds" else "Mute all feeds", onClick = app::toggleMuteAll)
            app.tiles.filterNot { it.protectedCompositionHidden }.forEach { tile ->
                val active = tile.audible && !app.mutedAll
                Row(Modifier.fillMaxWidth().semantics { selected = active; role = Role.RadioButton }
                    .pressable(scaleTo = 1f, selection = true, feedbackRadius = 14.dp) { app.setAudio(tile, byUser = true) }
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (active) UiInk.selectedSurface else UiInk.surfaceLow)
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(tile.channel.title, style = UiType.headline, modifier = Modifier.weight(1f))
                    if (active) Icon(Icons.Rounded.VolumeUp, "Selected audio", tint = UiInk.selection)
                }
            }
        }
    }
}

/**
 * How far one press of left or right moves the seek bar. A tap is a useful jump; holding starts
 * finer than that, then speeds up so the length of a race is a few seconds' hold.
 */
internal fun remoteScrubStepMs(repeatCount: Int): Long = when {
    repeatCount == 0 -> 30_000L
    repeatCount < 20 -> 10_000L
    repeatCount < 60 -> 30_000L
    else -> 60_000L
}

/**
 * The seek bar under a remote: up from the playback buttons reaches it, left and right move it,
 * and select (or a moment's pause, or moving away) seeks there. Up and down carry on as usual.
 */
internal fun Modifier.remoteScrub(
    interaction: MutableInteractionSource,
    onMove: (Long) -> Unit,
    onDone: () -> Unit,
): Modifier = this
    .onFocusChanged { if (!it.isFocused) onDone() }
    .onKeyEvent { event ->
        when (event.key) {
            Key.DirectionLeft, Key.DirectionRight -> {
                if (event.type == KeyEventType.KeyDown) {
                    val step = remoteScrubStepMs(event.nativeKeyEvent.repeatCount)
                    onMove(if (event.key == Key.DirectionLeft) -step else step)
                }
                true
            }
            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                if (event.type == KeyEventType.KeyUp) onDone()
                true
            }
            else -> false
        }
    }
    .focusable(interactionSource = interaction)
    .tvFocusRing()

/**
 * Chequered marks on the scrubber's line at lights out (the session going green, outside races)
 * and at the chequered flag. Drawn under the slider, so dragging works over them as anywhere.
 */
@Composable
private fun ScrubberFlags(app: AppState, duration: Long) {
    val flags = app.flagPositions()
    if (flags.isEmpty()) return
    // The slider's track starts and ends half a thumb in from its edges.
    Canvas(Modifier.fillMaxWidth().height(12.dp).padding(horizontal = 11.dp)) {
        val cell = size.height / 3
        flags.forEach { at ->
            val x = size.width * (at.toFloat() / duration)
            val left = x - cell
            drawRect(Color.Black, Offset(left - 1f, -1f), androidx.compose.ui.geometry.Size(cell * 2 + 2f, size.height + 2f))
            for (col in 0 until 2) for (row in 0 until 3) {
                drawRect(
                    if ((col + row) % 2 == 0) Color.White else Color.Black,
                    Offset(left + col * cell, row * cell),
                    androidx.compose.ui.geometry.Size(cell, cell),
                )
            }
        }
    }
}

/** One status line in the middle, for things in progress or gone wrong. */
@Composable
private fun Messages(app: AppState, modifier: Modifier) {
    val sharedPicture = app.protectedRollingScenePlayer ?: app.singleDecoderScenePlayer
    val pictureFailed = sharedPicture?.problem != null
    val text = if (pictureFailed) "Playback interrupted. Use Retry to reconnect." else app.message ?: return
    val incumbent=app.benchmarkPlaybackOwner
    if(text in setOf("Updating selected feeds...", "Starting feeds...") && incumbent?.hasRenderedFirstFrame==true &&
        incumbent.playerOrNull?.isPlaying==true && app.observedActiveVideoDecoders==1){
        // The installed programme keeps playing: no duplicate status badge
        // over the map or moving picture. Actual readiness remains measured.
        return
    }
    if(text=="Updating selected feeds...")PlanA22PresentationVisibility("UPDATING_SELECTED_FEEDS_CENTER")
    val epoch = app.hudClockEpoch
    val revision = app.messageRevision
    val owner = app.timingOverlayOwner
    val progress = !pictureFailed && app.progressMessageRevision == revision
    val origin = remember(revision) { owner to epoch }
    if (!progress && !pictureFailed && (origin.first !== owner || origin.second != epoch)) {
        LaunchedEffect(revision) {
            if (app.messageRevision == revision) app.dismissMessage()
        }
        return
    }
    fun dismissCurrent() {
        if (!pictureFailed && app.hudClockEpoch == epoch && app.messageRevision == revision &&
            app.timingOverlayOwner === owner && sharedPicture?.problem == null) app.dismissMessage()
    }
    LaunchedEffect(revision, pictureFailed, epoch, owner, progress) {
        if (!pictureFailed && !progress) {
            delay(6_000)
            dismissCurrent()
        }
    }
    Text(
        text.removeSuffix("...").let { if (text.endsWith("...")) "$it…" else it },
        style = Type.subhead.copy(color = Ink.primary),
        modifier = modifier
            .widthIn(max = 420.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black.copy(alpha = 0.7f))
            .semantics { liveRegion = if (pictureFailed) LiveRegionMode.Assertive else LiveRegionMode.Polite }
            .then(if (pictureFailed) Modifier else Modifier.pressable(onClick = ::dismissCurrent))
            .padding(horizontal = 18.dp, vertical = 12.dp),
    )
}

/** Binds existing players on exactly one display. It never allocates another player. */
@Composable
internal fun PlaybackVideoCanvas(
    app: AppState, width: Float, height: Float,
    captureWindow: android.view.Window? = null, viewerBounds: Rect? = null,
    captureOverlay: BakedCastOverlay? = null, captionsInViewerOverlay: Boolean = false,
    privateSession: app.grandvisor.cast.BakedCastLiveSession? = null,
    viewerOutput: ViewerOutput? = null,
) {
    // Independently invalidated nested Compose scopes must not adopt a new owner.
    if (captureOverlay != null && (privateSession == null || app.bakedCastSession !== privateSession)) return
    val host = app.protectedRollingScenePlayer ?: app.singleDecoderScenePlayer
    val atlas = host?.let(app::installedAtlasFor)
    val requested = atlas?.let { app.videoScene(width, height, it) }
    var previous by remember(atlas, app.inPip) { mutableStateOf<app.grandvisor.scene.VideoScene?>(null) }
    val selectionMatches = atlas == null || app.selectionMatchesInstalledAtlas(atlas) ||
        app.presentingArchiveSplicePreview(atlas)
    val scene = requested?.duringSelection(previous, selectionMatches, app.inPip)
    androidx.compose.runtime.SideEffect { previous = scene }
    // A private clear presentation must never fall through to ordinary or
    // protected source-player rendering when the composed archive changes.
    if (captureOverlay != null && (atlas == null || app.protectedRollingSceneActive)) {
        LaunchedEffect(privateSession) {
            if (app.bakedCastSession === privateSession) privateSession?.captureFailed("Authorized clear scene changed")
        }
        return
    }
    val secureRolling = app.protectedRollingSceneActive && host != null && !host.usesSoftwareDrm
    // Keep the local TCL's video on a separate layer from the HUD. Window
    // capture still needs the capture-compatible output during Cast or clips.
    val windowCaptureRequired = app.bakedCastSession != null || app.bakedQualityTransitionActive || app.castingActive ||
        app.replayClipRequested || app.replayClipRunning || app.externalDisplayActive
    val preferTvSurface = app.constrainedTv && LocalPlanJScene.current?.vector == null
    var tvSurfaceFailed by remember { mutableStateOf(false) }
    val clearOutputMode = selectClearSceneOutput(
        app.settings.clearSceneSurfaceExperiment || preferTvSurface && !tvSurfaceFailed,
        protectedRollingScene = app.protectedRollingSceneActive,
        windowCaptureRequired = windowCaptureRequired,
    )
    val independentClearSurface = clearOutputMode == ClearSceneOutputMode.SURFACE_VIEW
    if (scene != null && host != null && (captureOverlay == null || scene.windows.isNotEmpty())) {
        // Fixed TV layouts need no full-screen black video buffer under the
        // separate tower/map. Preserve the original full-canvas capture path,
        // and keep free arrangement and PiP on the existing renderer. A
        // reserved archive keeps one output size while its visible slots change.
        // A pending resize uses the next scene's full-canvas coordinates on
        // the first new texture, before Compose can negotiate another region.
        val adaptiveOutput = host.archiveVideoGraph?.adaptiveVideoEligible == true
        val protectedReservedSlot = app.protectedRollingSceneActive &&
            atlas?.let { it.encodedSlots > it.sourceLabels.size } == true
        val canBound = !adaptiveOutput && !protectedReservedSlot && host.archiveVideoGraph?.reservedAtlasSlots == null &&
            (app.isTv || app.layoutMode == LayoutMode.TV) &&
            !windowCaptureRequired && !app.arranging && !app.inPip
        val bounds = remember(scene, canBound) { scene.boundedOutput(canBound) }
        val outputScene = remember(scene, bounds) { bounds?.let(scene::translatedTo) ?: scene }
        val outputModifier = if (bounds == null) Modifier.fillMaxSize() else Modifier.fillMaxSize()
            .layout { measurable, constraints ->
                val w = bounds.width.coerceAtMost(constraints.maxWidth)
                val h = bounds.height.coerceAtMost(constraints.maxHeight)
                val child = measurable.measure(Constraints.fixed(w, h))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    child.place(bounds.left, bounds.top)
                }
            }
        LaunchedEffect(bounds, scene.width, scene.height) {
            android.util.Log.i("PitwallGraphics", "SCENE_OUTPUT_REGION canvas=${scene.width.toInt()}x${scene.height.toInt()} " +
                "region=${bounds?.let { "${it.left},${it.top},${it.width}x${it.height}" } ?: "FULL"} " +
                "sourceAtlasUnchanged=true vendorBytes=NOT_MEASURED")
        }
        // The renderer's callbacks capture this composition's readiness state.
        // Recreate the whole owner on host/backend changes, not just the Boolean.
        val bakedSession = privateSession
        val retainClearOwner = !adaptiveOutput && app.settings.clearSceneOwnerReuseExperiment &&
            !app.protectedRollingSceneActive && !independentClearSurface &&
            !app.settings.independentTextureLatch && !windowCaptureRequired &&
            !app.inPip && captureOverlay == null && bakedSession == null &&
            scene.atlasGeneration>0L && !scene.codecFormatId.isNullOrBlank() &&
            scene.atlasWidth>0 && scene.atlasHeight>0 && scene.sourceFrameRate>0.0
        val retainedCompatibility=if(retainClearOwner)
            Triple(scene.atlasWidth,scene.atlasHeight,scene.sourceFrameRate) else null
        // Generation-specific by default. The explicit trial retains only
        // the viewport EGL output; the renderer replaces the producer input
        // surface and fences every new frame against the new generation.
        key(host, scene.atlasGeneration.takeUnless { retainClearOwner }, app.protectedRollingSceneActive,
            secureRolling, independentClearSurface, bakedSession, retainClearOwner,retainedCompatibility) {
        val presentationOwner=remember { Any() }
        DisposableEffect(viewerOutput,presentationOwner) {
            viewerOutput?.claim(presentationOwner)
            onDispose { viewerOutput?.clear(presentationOwner) }
        }
        var composedGlReady by remember {
            mutableStateOf(false)
        }
        val protectedScene = app.protectedRollingSceneActive
        val submitScene: (app.grandvisor.scene.VideoScene)->Unit = { actual ->
            // A bounded output is in translated coordinates. Publish the
            // exact original scene only when the renderer confirms that
            // particular model, not merely when a first-frame flag is set.
            if (protectedScene && actual != outputScene &&
                host.sceneCodecCorrelation.atlasFence.drewTimedCrop(outputScene, actual)) {
                // Restore viewport coordinates while retaining the exact source
                // rectangles and source revision that the renderer sampled.
                val original = actual.onCanvas(scene, bounds)
                app.onRollingSceneSubmitted(host, original, viewerOutput)
                viewerOutput?.publish(presentationOwner, original)
            } else if(actual==outputScene && app.installedAtlasFor(host)?.generation==scene.atlasGeneration &&
                (protectedScene || atlas != null && app.isInstalledClearSceneOwner(host, atlas))) {
                if (protectedScene) {
                    viewerOutput?.publish(presentationOwner, scene)
                    app.onRollingSceneSubmitted(host, scene, viewerOutput)
                } else {
                    app.onClearSceneSubmitted(host, scene)
                    viewerOutput?.publish(presentationOwner, scene)
                }
            }
        }
        // This must happen as soon as the composed scene activates, not after
        // a later user interaction. It also provides direct evidence that the
        // decoded atlas is routed into the full-canvas compositor.
        LaunchedEffect(host, scene.atlasGeneration, scene.sources, scene.atlasWidth, scene.atlasHeight,
            app.protectedRollingSceneActive, independentClearSurface, windowCaptureRequired) {
            val renderer = if (app.protectedRollingSceneActive || independentClearSurface)
                "SurfaceView" else "TextureView"
            android.util.Log.i("GrandVisorSingleDecoder",
                "F1_SCENE_UI_BOUND outputCanvas=${width.toInt()}x${height.toInt()} " +
                    "atlas=${scene.atlasWidth}x${scene.atlasHeight} " +
                    "generation=${scene.atlasGeneration} codedAtlas=${atlas?.codedWidth}x${atlas?.codedHeight} " +
                    "sources=${scene.sources} windows=${scene.windows.size} " +
                    "backend=${if (app.protectedRollingSceneActive) "ROLLING_PROTECTED" else "CLEAR_ARCHIVE"} " +
                    "renderer=$renderer clearSurfaceAB=$independentClearSurface " +
                    "captureRequiresTexture=$windowCaptureRequired " +
                    "physicalVideoPresentation=NOT_MEASURED")
        }
        var view by remember {
            mutableStateOf<SingleDecoderSceneView?>(null)
        }
        var recordingBounds by remember { mutableStateOf<Rect?>(null) }
        LaunchedEffect(view, bakedSession, captureOverlay) {
            val target = view ?: return@LaunchedEffect
            // Only the private presentation may start or fail a baked session.
            // The outgoing activity may still be composing during handoff.
            if (captureOverlay == null || bakedSession == null) return@LaunchedEffect
            // Let the Cast sheet close and the viewer finish positioning its video and overlays.
            delay(Motion.SCREEN_MS.toLong() + 100L)
            // Changing the optional clear SurfaceView to the capture-capable
            // TextureView creates an EGL output epoch. The old fixed animation
            // delay is not proof a new decoded picture reached that epoch.
            // The encoder needs a decoded picture AND a recorded overlay list.
            // A measured View or animation delay does not establish either.
            val clearOutputReady = kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                while (app.bakedCastSession === bakedSession &&
                    (!composedGlReady || !captureOverlay.hasRecordedFrame())) delay(40L)
                app.bakedCastSession === bakedSession && composedGlReady && captureOverlay.hasRecordedFrame()
            } ?: false
            if (app.bakedCastSession !== bakedSession) return@LaunchedEffect
            val window = captureWindow
            val bounds = viewerBounds
            // The encoder clock belongs to the Media3 graph. A verified in-place
            // camera splice can publish a new atlas on that same programme clock.
            val graph = host.archiveVideoGraph
            if (!clearOutputReady || window == null || bounds == null || bounds.isEmpty ||
                graph == null || captureOverlay == null ||
                window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
                bakedSession.captureFailed("Clear Cast startup not ready: video=$composedGlReady overlay=${captureOverlay.hasRecordedFrame()} window=${window != null} bounds=${bounds != null && !bounds.isEmpty}")
            } else target.startBakedCast(window, bounds, bakedSession, captureOverlay) {
                if (host.archiveVideoGraph === graph && app.bakedCastSession === bakedSession)
                    host.player.currentPosition else null
            }
        }
        DisposableEffect(view, bakedSession) {
            onDispose { if (bakedSession != null) view?.stopBakedCast(bakedSession) }
        }
        val latestClipBounds by androidx.compose.runtime.rememberUpdatedState(viewerBounds)
        LaunchedEffect(view, app.replayClipRequested) {
            val target = view ?: return@LaunchedEffect
            val window = captureWindow ?: return@LaunchedEffect
            if (!app.replayClipRequested) return@LaunchedEffect
            // The sheet closes and playback chrome finishes fading before the first copy.
            delay(Motion.SCREEN_MS.toLong() + 100L)
            val clearOutputReady = if (composedGlReady) true else
                kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                    while (!composedGlReady) delay(40L)
                    true
                } ?: false
            val bounds = latestClipBounds
            val source = host.archiveSceneSession
            app.replayClipRequested = false
            if (!clearOutputReady || bounds == null || bounds.isEmpty || source == null || !app.canMakeReplayClip ||
                !host.player.isPlaying || app.replayClipRunning ||
                window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
                app.reportReplayClipStatus("Play a clear replay with timing data loaded before making a clip.")
                return@LaunchedEffect
            }
            recordingBounds = bounds
            app.replayClipStopRequested = false
            app.replayClipRunning = true
            target.startReplayClip(window, bounds) { result ->
                app.replayClipRunning = false
                app.replayClipStopRequested = false
                app.reportReplayClipStatus(result)
            }
        }
        LaunchedEffect(view, host, app.replayClipRunning, viewerBounds) {
            val target = view ?: return@LaunchedEffect
            if (!app.replayClipRunning) return@LaunchedEffect
            val source = host.archiveSceneSession
            var lastPosition = host.player.currentPosition
            while (app.replayClipRunning) {
                val position = host.player.currentPosition
                if (source == null || host.archiveSceneSession !== source || position < lastPosition ||
                    position - lastPosition > 1_000 || app.castingActive || app.externalDisplayActive ||
                    app.chromeVisible || app.inPip || app.layoutSheetOpen || app.helpOpen || viewerBounds != recordingBounds ||
                    app.replayClipStopRequested || host.player.playbackState == androidx.media3.common.Player.STATE_ENDED) {
                    target.finishReplayClip()
                    break
                }
                lastPosition = position
                delay(80)
            }
        }
        Box(Modifier.fillMaxSize().then(if (bounds != null) Modifier.background(Color.Black) else Modifier)) {
        if (app.protectedRollingSceneActive || independentClearSurface) {
            // Reuse the tested protected scene's *nonsecure* GLES path for clear
            // A/B. Still one decoder input, one atlas, one independent output.
            // Rolling composition is one decoded atlas, but uses an independent
            // SurfaceFlinger video layer. TextureView composition depends on
            // main-window HWUI frames; a busy tower/map was visibly stalling
            // the 50fps video even while the decoder rendered every frame.
            // L1 always uses protected EGL; only authorized L3 may use normal
            // EGL and the nonsecure video output surface.
            androidx.compose.runtime.key(app.protectedRollingSceneActive, secureRolling, independentClearSurface) {
                AndroidView(factory = { context ->
                    ProtectedDecoderSceneView(context, protectedOutput = secureRolling,
                        independentLatchEnabled = app.settings.independentTextureLatch && !(preferTvSurface && independentClearSurface))
                }, update = {
                    val target = it
                    fun currentOwner(): Boolean = atlas != null && app.installedAtlasFor(host) === atlas &&
                        if (protectedScene) app.protectedRollingScenePlayer === host
                        else app.isInstalledClearSceneOwner(host, atlas)
                    target.onDisplaySelected = { displayId ->
                        if (displayId == null || currentOwner()) host.setComposedOutputDisplay(target, displayId)
                    }
                    target.onFailure = { error ->
                        if (currentOwner()) {
                            if (independentClearSurface && !app.protectedRollingSceneActive) {
                                // A clear SurfaceView can revert to the original clear path only.
                                android.util.Log.e("GrandVisorSingleDecoder",
                                    "CLEAR_SURFACE_AB_REVERT reason=$error")
                                tvSurfaceFailed = true
                                app.settings.updateClearSceneSurfaceExperiment(false)
                            } else app.failSingleDecoderScene(error)
                        }
                    }
                    target.onOutputSize = { w, h -> if (currentOwner()) app.reportSceneOutputSize(w, h) }
                    target.onOutputLost = {
                        if (currentOwner()) { composedGlReady = false; viewerOutput?.invalidate(presentationOwner) }
                    }
                    target.onFirstFrame = { if (currentOwner()) composedGlReady = true }
                    it.onSceneSubmitted=submitScene
                    it.bind(host.player, outputScene, app.playbackSpeed, host.sceneCodecCorrelation)
                }, onRelease = { viewerOutput?.invalidate(presentationOwner); it.release() }, modifier = outputModifier)
            }
        } else {
            // Capture-compatible TextureView, also the controlled A/B baseline.
            AndroidView(factory = { context -> SingleDecoderSceneView(context,
                independentLatchEnabled = app.settings.independentTextureLatch && !(preferTvSurface && !windowCaptureRequired),
                castGroup = if (captureOverlay != null) bakedSession?.graphicsGroup else null,
                allowClearAtlasOwnerReuse=retainClearOwner).apply {
                view = this
            } }, update = {
                val target = it
                fun currentOwner(): Boolean = view === target && atlas != null &&
                    app.isInstalledClearSceneOwner(host, atlas)
                it.onDisplaySelected = { displayId ->
                    // Clearing is owner-checked by FeedPlayer and must still
                    // retire an old view after the installed host changes.
                    if (displayId == null || currentOwner()) host.setComposedOutputDisplay(target, displayId)
                }
                it.onFailure = { reason ->
                    if (currentOwner()) {
                        if (captureOverlay != null) {
                            if (app.bakedCastSession === bakedSession) bakedSession?.captureFailed(reason)
                        } else if (retainClearOwner) {
                            app.settings.updateClearSceneOwnerReuseExperiment(false)
                        } else if (app.bakedCastSession == null) app.failSingleDecoderScene(reason)
                    }
                }
                it.onOutputSize = { w, h -> if (currentOwner()) app.reportSceneOutputSize(w, h) }
                it.onOutputLost = {
                    if (currentOwner()) { composedGlReady = false; viewerOutput?.invalidate(presentationOwner) }
                }
                it.onFirstFrame = { if (currentOwner()) composedGlReady = true }
                it.onSceneSubmitted=submitScene
                it.setDecoderInputEnabled(bakedSession == null || !app.bakedPresentationOwnsInput(bakedSession))
                it.bind(host.player, outputScene, app.playbackSpeed, host.sceneCodecCorrelation)
            }, onRelease = {
                viewerOutput?.invalidate(presentationOwner); it.release()
                if (view === it) view = null
            }, modifier = outputModifier)
        }
            // Custom clear HEVC and Widevine HEVC scenes do not host PlayerView.
            // Display only actual Media3 cues above the single decoded surface.
            if (!captionsInViewerOverlay) ViewerComposedCaptions(app)
            if (composedGlReady && captureOverlay == null && !app.inPip) {
                BufferingRing(host, Modifier.align(Alignment.Center), "scene:buffering",
                    if(!protectedScene&&captureOverlay==null&&app.pendingLocalScenePreparation)2_000L else BUFFERING_SHOW_MS)
            }
            if (!composedGlReady) {
                if(!protectedScene && captureOverlay==null && !windowCaptureRequired && !app.inPip){
                    // The compositor itself gates stale generations. Do not
                    // paint another opaque layer over an independently ready
                    // output; report a prolonged wait without hiding video.
                    DelayedVideoWait()
                } else {
                    PlanA22PresentationVisibility("PREPARING_COMPOSED_VIDEO")
                    Box(Modifier.fillMaxSize().background(Color(0xFF101017)),contentAlignment=Alignment.Center) {
                        Text("Preparing composed video",style=Type.subhead.copy(color=Ink.primary))
                    }
                }
            }
        }
        } // host/backend output owner
    } else if (captureOverlay != null || ((app.awaitingLocalMultiview || app.sceneActivationPreparing) && app.preparingPreviewTile == null)) {
        PlanA22PresentationVisibility("PREPARING_SINGLE_DECODER_SCENE")
        // This visible state follows actual capture/decoder readiness, not a delay.
        // Keep source playback budget unchanged; do not reveal an incomplete grid.
        Box(Modifier.fillMaxSize().background(Color(0xFF101017)),
            contentAlignment = Alignment.Center) {
            Text(app.singleDecoderFailure ?: "Preparing ${app.tiles.size}-feed single-decoder scene",
                style = Type.subhead.copy(color = Ink.primary))
        }
    } else {
        val popped = if (app.inPip) app.pipTile() else null
        val preview = app.preparingPreviewTile
        app.tiles.filter { !it.protectedCompositionHidden && (popped == null || it === popped) &&
            (preview == null || it === preview) }.forEach { tile ->
            val slot = if (preview === tile) app.retainedDirectPreviewSlot(tile,width,height) ?: previewSlot(width, height) else tvStartupSlot(app, width, height)
            key(tile.id) { TileView(app, tile, videoOnly = true, presetSlot = slot) }
        }
    }
}

/** No message during a moving incumbent's background preparation.
 * A truly unready local output still exposes prolonged waiting, not a
 * synthetic first-frame claim or an opaque mask. */
@Composable
private fun DelayedVideoWait() {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(2_000L);shown=true }
    if(!shown)return
    PlanA22PresentationVisibility("LOCAL_VIDEO_WAIT_BADGE")
    Box(Modifier.fillMaxSize().padding(bottom=12.dp),contentAlignment=Alignment.BottomCenter) {
        Text("Waiting for selected video…",
            modifier=Modifier.background(Color(0xB3101017)).padding(horizontal=10.dp,vertical=6.dp),
            style=Type.footnote.copy(color=Ink.primary))
    }
}

@Composable
private fun ViewerComposedCaptions(app: AppState) {
    if(BuildConfig.DEBUG)app.offlineHudProofCaptionPlayer?.let{player->
        ComposedCaptionOverlay(player,true,app.offlineHudProofCaptionAppearance,Modifier.fillMaxSize());return
    }
    val captionFeed = app.captionSourceFeed
    ComposedCaptionOverlay(captionFeed?.player, app.settings.subtitles && captionFeed?.captionOutputReady == true,
        app.settings.captionAppearance, Modifier.fillMaxSize())
}

/** A local activation preview is not video evidence for a separate capture
 * route. An exact tracked atlas still takes precedence over either route. */
internal fun viewerTileControlVisible(hidden:Boolean,pipVisible:Boolean,tracksAtlasOutput:Boolean,
    hasSubmittedWindow:Boolean,independentCapture:Boolean,awaitingLocalMultiview:Boolean,
    localPreview:Boolean):Boolean {
    if(hidden||!pipVisible)return false
    if(tracksAtlasOutput)return hasSubmittedWindow
    return independentCapture||!awaitingLocalMultiview||localPreview
}

internal class ViewerOutput(val presentationDisplayId: Int? = null) {
    private var owner:Any?=null
    var submitted by mutableStateOf<app.grandvisor.scene.VideoScene?>(null)
        private set
    fun claim(next:Any) {
        if(owner!==next){owner=next;submitted=null}
    }
    fun publish(expected:Any,scene:app.grandvisor.scene.VideoScene) {
        if(owner===expected)submitted=scene.takeIf{it.windows.isNotEmpty()}
    }
    fun hasSubmitted(generation: Long, sourceRevision: Long, windowId: Int): Boolean =
        submitted?.let { scene -> scene.atlasGeneration == generation && scene.sourceRevision == sourceRevision &&
            scene.windows.any { it.id == windowId } } == true
    fun invalidate(expected:Any) { if(owner===expected)submitted=null }
    fun clear(expected:Any) { if(owner===expected){owner=null;submitted=null} }
}

private fun previewSlot(width: Float, height: Float): Slot {
    val w = minOf(width, height * 16f / 9f)
    return Slot((width - w) / 2f, (height - w * 9f / 16f) / 2f, w)
}

private fun tvStartupSlot(app: AppState, width: Float, height: Float): Slot? =
    if (app.layoutMode == LayoutMode.TV && app.towerOpen && width > height && !app.laptopActive &&
        app.tiles.singleOrNull()?.hasLayoutSlot == false && app.singleDecoderScenePlayer == null
    ) Layouts.tvSingleLandscapeSlot(width, height, width - app.tvTowerWidthFor(width)) else null

private fun clock(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

private val overlayShadow = androidx.compose.ui.graphics.Shadow(Color.Black, blurRadius = 6f)

/**
 * A feed. Tap shows or hides the controls (and, with a map, marks it as the feed the next car
 * picked replaces), double-tap brings it into the big slot, long-press opens its menu. While
 * arranging, one finger drags and two resize. With the controls up, the header shows the feed's
 * name (tap for its menu), a speaker that moves the audio here, and on the small feeds a close.
 */
@OptIn(UnstableApi::class)
@Composable
private fun TileView(
    app: AppState, tile: Tile, videoOnly: Boolean = false, controlsOnly: Boolean = false,
    presetSlot: Slot? = null,
    presentedHeight: Float? = null,
    presentedWindow: app.grandvisor.scene.VideoWindow? = null,
    presentedWindows: List<app.grandvisor.scene.VideoWindow>? = null,
    badgeClock: State<Long>? = null,
) {
    if (videoOnly && (tile.feed.isDescriptorOnly || presetSlot == null && !tile.hasLayoutSlot && !app.inPip)) return
    val density = LocalDensity.current
    val presentedFeed = app.singleDecoderScenePlayer ?: app.protectedRollingScenePlayer ?: tile.feed
    if (!videoOnly) LaunchedEffect(tile.id) {
        while (true) {
            tile.feed.refresh()
            delay(1000)
        }
    }

    Box(
        Modifier
            .then(
                if (app.inPip) Modifier.fillMaxSize()
                else Modifier
                    .offset { IntOffset((presetSlot?.x ?: tile.x).roundToInt(), (presetSlot?.y ?: tile.y).roundToInt()) }
                    .requiredSize(
                        with(density) { (presetSlot?.w ?: tile.w).toDp() },
                        with(density) { (presentedHeight ?: presetSlot?.h ?: tile.h).toDp() },
                    )
            )
            .zIndex(presentedWindow?.z ?: tile.z)
            .helpAnchor(app, "tile:${tile.id}")
            .then(if (controlsOnly) Modifier else Modifier.background(Color.Black))
            .then(if (!controlsOnly || app.inPip || presetSlot != null && presentedWindow == null) Modifier else Modifier.drawWithContent {
                // Video is drawn in a separate layer. Match the actual submitted
                // painter's source geometry, not the requested tiles while a
                // handoff is pending. Direct/offline legacy still uses its own
                // window order. No opaque cover or additional decoder is used.
                drawContext.canvas.save()
                try {
                    if (presentedWindow != null && presentedWindows != null) {
                        val index = presentedWindows.indexOf(presentedWindow)
                        if (index >= 0) presentedWindows.forEachIndexed { otherIndex, other ->
                            if ((other.z > presentedWindow.z || other.z == presentedWindow.z && otherIndex > index) &&
                                viewerClipOverlaps(presentedWindow.x,presentedWindow.y,presentedWindow.width,presentedWindow.height,
                                    other.x,other.y,other.width,other.height)) {
                                drawContext.canvas.clipRect(other.x - presentedWindow.x, other.y - presentedWindow.y,
                                    other.x + other.width - presentedWindow.x, other.y + other.height - presentedWindow.y,
                                    androidx.compose.ui.graphics.ClipOp.Difference)
                            }
                        }
                    } else {
                        val index = app.tiles.indexOf(tile)
                        app.tiles.forEachIndexed { otherIndex, other ->
                            if (!other.protectedCompositionHidden &&
                                (other.z > tile.z || other.z == tile.z && otherIndex > index) &&
                                viewerClipOverlaps(tile.x,tile.y,tile.w,tile.h,other.x,other.y,other.w,other.h)) {
                                drawContext.canvas.clipRect(other.x - tile.x, other.y - tile.y,
                                    other.x + other.w - tile.x, other.y + other.h - tile.y,
                                    androidx.compose.ui.graphics.ClipOp.Difference)
                            }
                        }
                    }
                    drawContent()
                } finally { drawContext.canvas.restore() }
            })
    ) {
        // A single L3 feed uses SurfaceView so Android can compose video independently of
        // the timing/map overlays. Multiple L3 feeds retain TextureView for correct tile overlap
        // and z-order. L1 always uses SurfaceView for secure output.
        if (!controlsOnly) {
        val textureView = useTextureViewForFeed(tile.feed.usesSoftwareDrm,
            if (app.preparingPreviewTile === tile) 1 else app.tiles.count { !it.protectedCompositionHidden })
        val presentationFeed = tile.feed
        val reusableDirect = soleDirectPresentation(app.tiles.size,app.preparingPreviewTile===tile) && !textureView && !app.inPip &&
            !app.castingActive && !app.externalDisplayActive && !app.replayClipRunning &&
            !app.replayClipRequested && !app.castControllerOnly && app.settings.decoderMode == DecoderMode.SINGLE
        key(tile.id, textureView, presentationFeed.usesSoftwareDrm, presentationFeed.takeUnless { reusableDirect }) {
            val binding = remember { DirectTileBinding() }
            AndroidView(
                factory = { context ->
                    val layout = if (textureView) R.layout.player_texture else R.layout.player_surface
                    (LayoutInflater.from(context).inflate(layout, null) as PlayerView).apply {
                        // Media3 1.5 made this workaround opt-in. Without it, PlayerView inside
                        // Compose AndroidView can stretch, crop or leak its SurfaceView surface.
                        if (!textureView) setEnableComposeSurfaceSyncWorkaround(true)
                        addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                            val width = right - left
                            val height = bottom - top
                            if (DiagnosticLogs.recording && (width != oldRight - oldLeft || height != oldBottom - oldTop)) {
                                android.util.Log.i("PitwallLayout", "playerView tile=${tile.id} size=${width}x$height")
                            }
                        }
                    }
                },
                update = {
                    binding.attach(it, presentationFeed)
                    it.subtitleView?.applyCaptionAppearance(app.settings.captionAppearance)
                },
                onRelease = binding::release,
                modifier = Modifier.fillMaxSize(),
            )
        }
        }
        if (videoOnly) return@Box
        if (app.inPip) return@Box

        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(tile.id) {
                    detectTapGestures(
                        onPress = { app.raise(tile) },
                        onTap = { app.toggleChrome(); app.targetForMap(tile) },
                        onDoubleTap = { app.doubleTap(tile) },
                        onLongPress = { app.openTileMenu(tile); app.showChrome() },
                    )
                }
                .then(if (app.arranging && presetSlot == null) Modifier.arrangeGestures(app, tile) else Modifier)
        )

        // Tapped as the feed the next car picked on the map replaces: a soft light runs round it.
        val targeted = app.settings.mapDriverSelection && app.targetTile === tile
        if (targeted) LaunchedEffect(app.targetCount, tile) {
            delay(TARGET_MS)
            app.releaseTarget(tile)
        }
        TargetGlow(targeted,"tile:${tile.id}:target")

        // One retained information badge per onboard, irrespective of TV/Grid/Split layout.
        // The source data and sector colours are the same as the previous bottom DriverCard.
        val number = tile.channel.racingNumber?.toString()
        val timing = app.timing
        val tileWidth = with(density) { (presetSlot?.w ?: tile.w).toDp() }
        val tileHeight = with(density) { (presentedHeight ?: presetSlot?.h ?: tile.h).toDp() }
        if (number != null && timing != null) {
            val narrow = tileWidth < CARD_MIN_TILE
            val badgeWidth = (tileWidth - 8.dp).coerceAtLeast(1.dp)
                .coerceAtMost(if (narrow) 230.dp else 420.dp)
            val assumedHeight = (if (narrow) 30f else 45f) * app.speedReadoutScale
            val badgePosition = OnboardBadgeGeometry.position(
                tileWidth.value, tileHeight.value, badgeWidth.value, assumedHeight,
                app.onboardBadgeAnchor, app.onboardBadgeXOffsetDp,
                app.onboardBadgeYOffsetDp,
            )
            OnboardInfoBadge(
                app, timing, number, tile.channel.driverName,
                Modifier.align(Alignment.TopStart)
                    .offset(x = badgePosition.first.dp, y = badgePosition.second.dp)
                    .width(badgeWidth),
                compact = narrow, availableWidthDp = badgeWidth.value,
                badgeClock = badgeClock,
                bakedRole = "tile:${tile.id}:badge",
            )
        }

        val reducedMotion = LocalReduceMotion.current
        val fade = remember(reducedMotion) { tween<Float>(if (reducedMotion) 0 else Motion.SCREEN_MS, easing = EaseOut) }
        val hint = rememberOverlayTransition(app.audioHint === tile)
        if (hint != null) AnimatedVisibility(
            visibleState = hint,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 52.dp, bottom = if (number != null) 46.dp else 10.dp),
            enter = fadeIn(fade), exit = fadeOut(tween(if (reducedMotion) 0 else 600, easing = EaseOut)),
        ) {
            if(transition.isRunning)BakedUnknownLayer()
            val listen="Listen to ${tile.channel.driverName ?: tile.channel.title}"
            Row(
                Modifier
                    .bakedVisual("tile:${tile.id}:audio-hint",listOf(listen))
                    .pressable { app.setAudio(tile, byUser = true); app.dismissAudioHint() }
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.VolumeUp, null, tint = Ink.primary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                BakedVisualText("tile:${tile.id}:audio-text",listen, style = Type.footnote.copy(color = Ink.primary))
            }
        }

        if (tile.coolingOff) {
            BakedVisualText(
                role="tile:${tile.id}:thermal",text="Video paused to let the phone cool down",
                style = Type.subhead.copy(color = Ink.primary, shadow = overlayShadow, textAlign = androidx.compose.ui.text.style.TextAlign.Center),
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp).widthIn(max = 420.dp),
            )
        }

        if (tile.heldForDecoder) {
            BakedVisualText(
                role="tile:${tile.id}:decoder",
                text=if (app.isTv) "TV decoder limit reached. Audio and sync continue; select fewer visible feeds or use a device with more video decoders."
                    else "AVC feed limit reached. Select fewer visible feeds.",
                style = Type.subhead.copy(color = Ink.primary, shadow = overlayShadow, textAlign = androidx.compose.ui.text.style.TextAlign.Center),
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp).widthIn(max = 420.dp),
            )
        }

        if (tile.heldForSpeed) {
            BakedVisualText(
                role="tile:${tile.id}:speed",text="Picture paused while sped up. Back to 1× brings it back.",
                style = Type.subhead.copy(color = Ink.primary, shadow = overlayShadow, textAlign = androidx.compose.ui.text.style.TextAlign.Center),
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp).widthIn(max = 420.dp),
            )
        }

        if (presentedFeed === tile.feed && app.singleDecoderScenePlayer == null && app.protectedRollingScenePlayer == null &&
            presentedFeed.problem == null && !tile.coolingOff && !tile.heldForSpeed && !tile.heldForDecoder) {
            BufferingRing(presentedFeed, Modifier.align(Alignment.Center),"tile:${tile.id}:buffering",
                if(app.preparingPreviewTile===tile&&app.pendingLocalScenePreparation)2_000L else BUFFERING_SHOW_MS)
        }

        val sharedPicture = app.protectedRollingScenePlayer ?: app.singleDecoderScenePlayer
        presentedFeed.problem?.takeUnless { presentedFeed === sharedPicture }?.let { problem ->
            BakedVisualText(
                role="tile:${tile.id}:problem",text=problem,
                style = Type.subhead.copy(color = Ink.primary, shadow = overlayShadow, textAlign = androidx.compose.ui.text.style.TextAlign.Center),
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp).widthIn(max = 420.dp),
            )
        }

        // Tile testing is a diagnostic workflow, so keep its gate report visible even when
        // the user's general playback statistics overlay is disabled.
        if (app.settings.showStats || app.layoutMode == LayoutMode.TILE_TEST) {
            Column(
                Modifier.align(Alignment.BottomStart).padding(start = 10.dp, end = 48.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                BakedVisualText(
                    role="tile:${tile.id}:status",text=presentedFeed.status,
                    style = Type.caption.copy(color = Ink.primary, shadow = overlayShadow),
                    maxLines = 1
                )
                tile.feed.hevcProfileDiagnostic?.let { profile ->
                    BakedVisualText(
                        role="tile:${tile.id}:profile",text=profile,
                        style = Type.caption.copy(color = Ink.primary, shadow = overlayShadow),
                        maxLines = 2
                    )
                }
            }
        }

        val editing = app.arranging && app.chromeVisible
        if (app.isTv && editing) {
            Box(Modifier.align(Alignment.BottomStart).size(minOf(48.dp, tileWidth / 2f))
                .bakedVisual("tile:${tile.id}:move",listOf(tileWidth))
                .remoteFeedEdit(app, tile, resize = false), contentAlignment = Alignment.Center) {
                BakedVisualText("tile:${tile.id}:move-text","Move", style = Type.footnote.copy(color = Color.White),
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.8f)).padding(3.dp))
            }
        }
        val resize = rememberOverlayTransition(editing)
        if (resize != null) AnimatedVisibility(visibleState = resize,
            modifier = Modifier.align(Alignment.BottomEnd), enter = fadeIn(fade), exit = fadeOut(fade)) {
            if(transition.isRunning)BakedUnknownLayer()
            val remoteHandle = if (app.isTv) Modifier.remoteFeedEdit(app, tile, resize = true) else Modifier
            Box(
                Modifier
                    .size(minOf(48.dp, tileWidth / 2f))
                    .then(remoteHandle)
                    .bakedVisual("tile:${tile.id}:resize",listOf(tileWidth))
                    .pointerInput(tile.id) {
                        detectDragGestures(
                            onDragStart = { app.beginArrange(tile) },
                            onDragEnd = { app.endArrange(tile.id) },
                            onDragCancel = { app.endArrange(tile.id) },
                        ) { change, drag ->
                            change.consume()
                            // A diagonal drag counts both ways; the tile keeps 16:9.
                            app.arrangeBy(tile, 0f, 0f, (drag.x + drag.y * 16f / 9f) / 2f)
                        }
                    }
            ) {
                Canvas(Modifier.align(Alignment.Center).size(14.dp)) {
                    val stroke = 2.dp.toPx()
                    drawLine(Color.White, Offset(size.width, 0f), Offset(0f, size.height), stroke)
                    drawLine(Color.White, Offset(size.width, size.height / 2), Offset(size.width / 2, size.height), stroke)
                }
            }
        }
    }
}

/** A focused D-pad handle owns the gesture from OK to OK. Arrow repeat uses
 * the same accumulated raw geometry as touch, without restarting a decoder. */
@Composable
private fun Modifier.remoteFeedEdit(app: AppState, tile: Tile, resize: Boolean): Modifier {
    val density = LocalDensity.current
    var editing by remember(tile.id, resize) { mutableStateOf(false) }
    val description = if (resize) "Resize feed" else "Move feed"
    fun finish() { if (editing) { editing = false; app.endArrange(tile.id) } }
    DisposableEffect(tile.id, resize) { onDispose { finish() } }
    return this.onFocusChanged { if (!it.isFocused) finish() }
        .onKeyEvent { event ->
            if (!editing || event.key !in listOf(Key.DirectionLeft, Key.DirectionRight, Key.DirectionUp, Key.DirectionDown))
                return@onKeyEvent false
            if (event.type == KeyEventType.KeyDown) {
                val step = with(density) { 16.dp.toPx() }
                val dx = when (event.key) { Key.DirectionLeft -> -step; Key.DirectionRight -> step; else -> 0f }
                val dy = when (event.key) { Key.DirectionUp -> -step; Key.DirectionDown -> step; else -> 0f }
                if (resize) app.arrangeBy(tile, 0f, 0f, dx - dy * 16f / 9f)
                else app.arrangeBy(tile, dx, dy, 0f)
            }
            true
        }.pressable(scaleTo = 1f) {
            if (editing) finish() else { app.beginArrange(tile); editing = true }
        }.bakedVisual("tile:${tile.id}:remote-edit:$resize",listOf(editing,resize))
        .background(if (editing) Ink.accent.copy(alpha = 0.7f) else Color.Transparent)
        .semantics { contentDescription = if (editing) "$description with arrows, OK to finish" else "$description: ${tile.channel.title}" }
}

/** A stable physical surface can outlive its camera. Never detach a new binding
 * in a delayed release of its predecessor, including a rejected platform attach. */
@OptIn(UnstableApi::class)
private class DirectTileBinding {
    private var owner: FeedPlayer? = null

    fun attach(view: PlayerView, next: FeedPlayer) {
        val nextPlayer = next.playerOrNull?.takeUnless { it.isReleased } ?: return
        if (owner !== next) {
            owner?.detachDirectPresentation(view)
            if (view.player != null && view.player !== nextPlayer) return
            owner = next
        }
        next.attachDirectPresentation(view)
    }

    fun release(view: PlayerView) {
        val retiring = owner
        owner = null
        retiring?.detachDirectPresentation(view)
    }
}

/** A visible TV diagnostic panel while live/archive timing is being resolved. */
@Composable
private fun TvOverlayPending(
    title: String?,
    area: Area,
    status: String,
    diagnostics: List<String>,
    decoderDiagnostic: String,
) {
    val role=rememberBakedRole("pending-panel")
    val density = LocalDensity.current
    Box(
        Modifier
            .offset { IntOffset(area.x.roundToInt(), area.y.roundToInt()) }
            .bakedVisual(role,listOf(title,status,decoderDiagnostic,diagnostics.takeLast(4),area.x,area.y,area.w,area.h))
            .requiredSize(
                with(density) { area.w.toDp() },
                with(density) { area.h.toDp() },
            )
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xE6101010))
            .padding(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (title != null) BakedVisualText(role?.let{"$it:title"},title, style = Type.subhead.copy(color = Ink.primary, fontWeight = FontWeight.Bold))
            BakedVisualText(role?.let{"$it:status"},status, style = Type.footnote.copy(color = Ink.secondary), maxLines = 2)
            BakedVisualText(role?.let{"$it:decoder"},decoderDiagnostic, style = Type.caption.copy(color = Ink.secondary), maxLines = 2)
            diagnostics.takeLast(4).forEachIndexed { index,line ->
                BakedVisualText(
                    role?.let{"$it:diagnostic:$index"},line,
                    style = Type.caption.copy(color = Ink.secondary),
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * While arranging: one finger moves the tile, two resize it. Starts past the touch slop so taps
 * and double-taps still work, and stops if the map claimed the touch first.
 */
private fun Modifier.arrangeGestures(app: AppState, tile: Tile) = pointerInput(tile.id) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var moving = false
        var travel = Offset.Zero
        try {
            do {
                val event = awaitPointerEvent()
                if (event.changes.any { it.isConsumed }) break
                val pan = event.calculatePan()
                val zoom = event.calculateZoom()
                if (!moving) {
                    travel += pan
                    if (travel.getDistance() > viewConfiguration.touchSlop || zoom != 1f) {
                        moving = true
                        app.beginArrange(tile)
                    }
                }
                if (moving) {
                    app.arrangeBy(tile, pan.x, pan.y, if (zoom != 1f) tile.w * (zoom - 1f) else 0f)
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                }
            } while (event.changes.any { it.pressed })
        } finally {
            if (moving) app.endArrange(tile.id)
        }
    }
}

/** A light that runs round the tile's border, fading in, and out when [on] ends. */
@Composable
private fun TargetGlow(on: Boolean, role:String) {
    val reducedMotion = LocalReduceMotion.current
    if (!on && reducedMotion) return
    val alpha by animateFloatAsState(if (on) 1f else 0f,
        tween(if (reducedMotion) 0 else Motion.SCREEN_MS * 2, easing = EaseOut), label = "glow")
    if (alpha == 0f) return
    // A static bright focus border is still visible when Android removes
    // animations, but no infinite frame scheduling/CPU work remains.
    val rotation = if (reducedMotion) null else {
        val spin = rememberInfiniteTransition(label = "glow-spin")
        spin.animateFloat(
            0f, 360f,
            infiniteRepeatable(tween(2_400, easing = androidx.compose.animation.core.LinearEasing)),
            label = "glow-angle",
        )
    }
    val matrix=remember { android.graphics.Matrix() }
    val colors=remember {
        IntArray(GLOW_STOPS+1) { i ->
            val fraction=i/GLOW_STOPS.toFloat()
            GLOW.copy(alpha=(1f-minOf(fraction,1f-fraction)*3f).coerceIn(0f,1f)).toArgb()
        }
    }
    val shader=remember { android.graphics.SweepGradient(0f,0f,colors,null) }
    val sweep=remember(shader){ androidx.compose.ui.graphics.ShaderBrush(shader) }
    Canvas(Modifier.fillMaxSize().bakedVisual(role,listOf(alpha,reducedMotion)) { listOf(rotation?.value) }) {
        matrix.setRotate(rotation?.value ?: 0f)
        matrix.postTranslate(center.x,center.y)
        shader.setLocalMatrix(matrix)
        val inset = 2.dp.toPx()
        val at = Offset(inset, inset)
        val frame = androidx.compose.ui.geometry.Size(size.width - 2 * inset, size.height - 2 * inset)
        drawRect(GLOW.copy(alpha = 0.3f), at, frame, alpha = alpha, style = Stroke(1.5.dp.toPx()))
        drawRect(sweep, at, frame, alpha = 0.35f * alpha, style = Stroke(9.dp.toPx()))
        drawRect(sweep, at, frame, alpha = alpha, style = Stroke(2.5.dp.toPx()))
    }
}

/**
 * A feed's header (its name for the menu, the speaker, and on small feeds a close), drawn from a
 * layer above the track map: the edge ribbon runs across the top of the screen, and its cars'
 * tap targets used to sit over the main feed's speaker.
 */
/** Debug-only focus access to the real tile header, not a substitute painter. */
internal data class HudProofTileFocus(val id:Int,val requester:FocusRequester,val onFocus:(Boolean)->Unit)
internal val LocalHudProofTileFocus=androidx.compose.runtime.compositionLocalOf<HudProofTileFocus?>{null}
/** Offline clear fixture draws only: record actual placement/draw order, not
 * requested state alone. Never enabled during authenticated playback. */
internal data class HudProofTilePainter(val trace:(String)->Unit,val markHeaders:Boolean=false)
internal val LocalHudProofTilePainter = androidx.compose.runtime.compositionLocalOf<HudProofTilePainter?> { null }

/** Read-only chrome for a submitted picture whose requested Tile was removed
 * or retargeted. It must not dispatch actions to the new camera sharing its ID. */
@Composable
private fun RetainedTileContent(app:AppState, tile:InstalledClearTilePresentation,
    window:app.grandvisor.scene.VideoWindow, windows:List<app.grandvisor.scene.VideoWindow>, badgeClock:State<Long>?) {
    val density = LocalDensity.current
    val width = with(density) { window.width.toDp() }
    val height = with(density) { window.height.toDp() }
    Box(Modifier.offset { IntOffset(window.x.roundToInt(),window.y.roundToInt()) }
        .requiredSize(width,height).zIndex(window.z).drawWithContent {
            val index=windows.indexOf(window)
            drawContext.canvas.save()
            try {
                windows.forEachIndexed { otherIndex, other ->
                    if ((other.z>window.z || other.z==window.z && otherIndex>index) &&
                        viewerClipOverlaps(window.x,window.y,window.width,window.height,other.x,other.y,other.width,other.height))
                        drawContext.canvas.clipRect(other.x-window.x,other.y-window.y,
                            other.x+other.width-window.x,other.y+other.height-window.y,
                            androidx.compose.ui.graphics.ClipOp.Difference)
                }
                drawContent()
            } finally { drawContext.canvas.restore() }
        }) {
        Box(Modifier.fillMaxSize().pointerInput(tile.id) { detectTapGestures(onTap = { app.toggleChrome() }) })
        val number=tile.channel.racingNumber?.toString()
        val timing=app.timing
        if(number!=null && timing!=null) {
            val narrow=width<CARD_MIN_TILE
            val badgeWidth=(width-8.dp).coerceAtLeast(1.dp).coerceAtMost(if(narrow)230.dp else 420.dp)
            val assumedHeight=(if(narrow)30f else 45f)*app.speedReadoutScale
            val position=OnboardBadgeGeometry.position(width.value,height.value,badgeWidth.value,assumedHeight,
                app.onboardBadgeAnchor,app.onboardBadgeXOffsetDp,app.onboardBadgeYOffsetDp)
            OnboardInfoBadge(app,timing,number,tile.channel.driverName,
                Modifier.align(Alignment.TopStart).offset(x=position.first.dp,y=position.second.dp).width(badgeWidth),
                compact=narrow,availableWidthDp=badgeWidth.value,badgeClock=badgeClock,
                bakedRole="tile:${tile.id}:badge")
        }
    }
}

@Composable
private fun RetainedTileHeader(app:AppState, tile:InstalledClearTilePresentation,
    window:app.grandvisor.scene.VideoWindow, sourceCount:Int, audible:Boolean) {
    val density=LocalDensity.current
    val motionMs = if (LocalReduceMotion.current) 0 else Motion.SCREEN_MS
    val fade = remember(motionMs) { tween<Float>(motionMs, easing = EaseOut) }
    Box(Modifier.offset { IntOffset(window.x.roundToInt(),window.y.roundToInt()) }
        .width(with(density){window.width.toDp()}).zIndex(window.z)) {
        AnimatedVisibility(app.chromeVisible && !app.castControllerOnly,Modifier.fillMaxWidth(),
            enter=fadeIn(fade),exit=fadeOut(fade)) {
            Row(Modifier.fillMaxWidth()
                .background(Brush.verticalGradient(0f to Color.Black.copy(alpha=0.6f),1f to Color.Transparent))
                .padding(start=10.dp,end=2.dp,top=2.dp,bottom=10.dp),verticalAlignment=Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min=48.dp).padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
                    tile.channel.teamColor?.let { Box(Modifier.size(8.dp).clip(CircleShape).background(Color(it))); Spacer(Modifier.width(6.dp)) }
                    Text(tile.channel.title,modifier=Modifier.weight(1f,fill=false),
                        style=Type.footnote.copy(color=Ink.primary,shadow=overlayShadow),maxLines=1,overflow=TextOverflow.Ellipsis)
                    Icon(Icons.Rounded.KeyboardArrowDown,null,tint=Ink.primary,modifier=Modifier.size(18.dp))
                    if(tile.pinned)Icon(Icons.Rounded.PushPin,"Pinned",tint=Ink.primary,modifier=Modifier.padding(start=4.dp).size(14.dp))
                }
                if(sourceCount>1) Icon(if(audible && !app.mutedAll)Icons.Rounded.VolumeUp else Icons.Rounded.VolumeOff,
                    if(audible && !app.mutedAll)"Playing audio" else "Audio unavailable while changing feeds",
                    tint=Ink.primary,modifier=Modifier.size(20.dp).padding(1.dp))
                if(sourceCount>1 && !tile.main) Icon(Icons.Rounded.Close,null,tint=Ink.primary,modifier=Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun TileHeader(app: AppState, tile: Tile, slot: Slot?, presentedZ: Float) {
    val proofFocus=if(BuildConfig.DEBUG)LocalHudProofTileFocus.current?.takeIf{it.id==tile.id} else null
    val painterProof=if(BuildConfig.DEBUG) LocalHudProofTilePainter.current else null
    val density = LocalDensity.current
    val motionMs = if (LocalReduceMotion.current) 0 else Motion.SCREEN_MS
    val fade = remember(motionMs) { tween<Float>(motionMs, easing = EaseOut) }
    val headerFade = remember { Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.6f), 1f to Color.Transparent) }
    Box(
        Modifier
            .offset { IntOffset((slot?.x ?: tile.x).roundToInt(), (slot?.y ?: tile.y).roundToInt()) }
            .width(with(density) { (slot?.w ?: tile.w).toDp() })
            .zIndex(presentedZ)
    ) {
        AnimatedVisibility(app.chromeVisible && !app.castControllerOnly, Modifier.fillMaxWidth(), enter = fadeIn(fade), exit = fadeOut(fade)) {
            if(transition.isRunning)BakedUnknownLayer()
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(if(painterProof==null)Modifier else Modifier
                        .onGloballyPositioned { c -> painterProof.trace("HEADER_LAYOUT id=${tile.id} z=$presentedZ root=${c.boundsInRoot()} bounds=${c.boundsInWindow()} size=${c.size}") }
                        .drawWithContent {
                            painterProof.trace("HEADER_DRAW id=${tile.id} z=$presentedZ size=$size color=${tile.channel.teamColor}")
                            drawContent()
                            // An explicit offline marker belongs to this actual
                            // header painter. Its solid region survives the
                            // fixture's 64x64 hardware downscale and proves
                            // stacking of the entire retained Row, not text
                            // antialiasing at a subpixel overlap.
                            if(painterProof.markHeaders)tile.channel.teamColor?.let { color ->
                                val side=minOf(40f,size.width,size.height)
                                if(side>0f)drawRect(Color(color),size=androidx.compose.ui.geometry.Size(side,side))
                            }
                        })
                    .then(if (LocalBakedViewerRevisions.current == null) Modifier else
                        Modifier.bakedVisual("tile:${tile.id}:header", listOf(tile.channel.title, tile.channel.teamColor,
                            tile.pinned, app.tiles.size, app.isMainTile(tile), tile.audible, app.mutedAll,
                            presentedZ, slot)))
                    .background(headerFade)
                    .padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Takes the width left over, so what follows sits at the feed's right edge.
                Box(Modifier.weight(1f)) {
                    Row(
                        Modifier.then(if(proofFocus!=null)Modifier.focusRequester(proofFocus.requester).onFocusChanged{proofFocus.onFocus(it.isFocused)}else Modifier).tvFocusRing()
                            .semantics { contentDescription = "Change ${tile.channel.title} feed" }
                            .pressable { app.openTileMenu(tile); app.showChrome() }
                            .heightIn(min = 48.dp)
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        tile.channel.teamColor?.let {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(Color(it)))
                            Spacer(Modifier.width(6.dp))
                        }
                        BakedVisualText("tile:${tile.id}:header-title",tile.channel.title, modifier=Modifier.weight(1f, fill = false), style = Type.footnote.copy(color = Ink.primary, shadow = overlayShadow), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(Icons.Rounded.KeyboardArrowDown, null, tint = Ink.primary, modifier = Modifier.size(18.dp))
                        if (tile.pinned) Icon(Icons.Rounded.PushPin, "Pinned", tint = Ink.primary, modifier = Modifier.padding(start = 4.dp).size(14.dp))
                    }
                }
                // With one feed there's no audio to move; Mute all is in the controls.
                if (app.tiles.size > 1) {
                    val hearing = tile.audible && !app.mutedAll
                    Glyph(if (hearing) Icons.Rounded.VolumeUp else Icons.Rounded.VolumeOff, if (hearing) "Playing audio" else "Play audio from this feed", 20) {
                        app.setAudio(tile, byUser = true)
                        app.showChrome()
                    }
                }
                // The small feeds close from here; the rest close up to fill the space.
                if (app.tiles.size > 1 && !app.isMainTile(tile)) {
                    Glyph(Icons.Rounded.Close, "Close ${tile.channel.title}", 18) { app.remove(tile) }
                }
            }
        }
    }
}

/** One feed to switch to, by name; "Now" on the one playing. */
@Composable
private fun ChannelRow(app: AppState, tile: Tile, channel: Channel) {
    val current = channel == tile.channel
    Row(
        Modifier.fillMaxWidth()
            .tvFocusRing()
            .semantics { role = Role.RadioButton; selected = current }
            .pressable(scaleTo = 0.99f) { app.chooseFeed(tile, channel) }
            .heightIn(min = 56.dp).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(channel.teamColor?.let { Color(it) } ?: Color.Transparent))
        Spacer(Modifier.width(12.dp))
        Text(
            channel.title,
            style = Type.body.copy(color = if (current) Ink.secondary else Ink.primary),
            modifier = Modifier.weight(1f),
        )
        if (current) Text("Now", style = Type.footnote)
    }
}

/** A tile's actions and its session's other feeds. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TileMenuSheet(app: AppState, tile: Tile) {
    ModalBottomSheet(
        onDismissRequest = app::closeTileMenu,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Ink.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        KeepSystemBarsHidden()
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 20.dp)) {
            Text(tile.channel.title, style = Type.title2)
            Row(Modifier.padding(vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!tile.audible) SecondaryButton("Play its audio") { app.setAudio(tile); app.closeTileMenu() }
                // Double-tapping's job, for a remote.
                if (app.isTv && app.tiles.size > 1) SecondaryButton("Make it the main feed") { app.doubleTap(tile); app.closeTileMenu() }
                SecondaryButton(if (tile.pinned) "Unpin" else "Pin") { app.togglePin(tile); app.closeTileMenu() }
                SecondaryButton("Remove") { app.remove(tile) }
            }
            Text("Switch to", style = Type.headline, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp))
            // Broadcast feeds as they come; onboards in running order with the tower's stats,
            // when there's timing for the session. Any without timing follow in F1's order.
            val timing = app.timing
            val now = remember { app.mapTimeMs() ?: 0L }
            val channels = app.channelsFor(tile)
            val onboards = channels.filter { it.racingNumber != null }
            val ranked = if (timing == null) emptyList() else onboards.mapNotNull { c ->
                val number = c.racingNumber.toString()
                timing.laps[number]?.at(now)?.let { Triple(c, number, it) }
            }.sortedBy { it.third.position ?: 99 }
            val plain = channels.filter { c -> ranked.none { it.first == c } }
            plain.filter { it.racingNumber == null }.forEach { channel ->
                ChannelRow(app, tile, channel)
            }
            if (timing != null && ranked.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                TowerHeader()
                ranked.forEach { (channel, number, state) ->
                    TowerRow(timing, number, state, timing.tyres[number]?.at(now), highlight = channel == tile.channel) {
                        app.chooseFeed(tile, channel)
                    }
                }
            }
            plain.filter { it.racingNumber != null }.forEach { channel -> ChannelRow(app, tile, channel) }
            Spacer(Modifier.height(20.dp))
        }
    }
}

/**
 * A bottom sheet is its own window, which brings the status bar back over the viewer. Inside a
 * sheet opened over the viewer, this hides it again, the way the viewer itself does.
 */
@Composable
internal fun KeepSystemBarsHidden(enabled: Boolean = true) {
    val view = LocalView.current
    LaunchedEffect(view, enabled) {
        if (!enabled) return@LaunchedEffect
        var parent = view.parent
        while (parent != null && parent !is androidx.compose.ui.window.DialogWindowProvider) parent = parent.parent
        val window = (parent as? androidx.compose.ui.window.DialogWindowProvider)?.window ?: return@LaunchedEffect
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
    }
}

/** A row of choices, one picked, in the style of iOS's segmented control. */
@Composable
internal fun <T> Segments(
    options: List<T>,
    chosen: T,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    focus: FocusRequester? = null,
    tvNavigation: Boolean = false,
    trace: TvNavigationTrace? = null,
    focusPanel: String = "Layout",
    onPick: (T) -> Unit,
) {
    val remoteTabs = if (tvNavigation) remember(options) { List(options.size) { FocusRequester() } } else null
    val rightStep = if (tvNavigation && androidx.compose.ui.platform.LocalLayoutDirection.current ==
        androidx.compose.ui.unit.LayoutDirection.Rtl) -1 else 1
    Row(modifier.clip(RoundedCornerShape(12.dp)).background(UiInk.surfaceLow).padding(3.dp)) {
        val choiceShape = controlShape(9.dp)
        options.forEachIndexed { index, option ->
            val on = option == chosen
            val remote = if (remoteTabs == null) Modifier else Modifier.focusRequester(remoteTabs[index])
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val next = when (event.key) {
                        Key.DirectionLeft -> index - rightStep
                        Key.DirectionRight -> index + rightStep
                        else -> return@onPreviewKeyEvent false
                    }
                    remoteTabs.getOrNull(next)?.requestFocus() == true
                }
            Box(
                Modifier
                    .then(if (focus != null && (on || chosen !in options && option == options.firstOrNull())) Modifier.focusRequester(focus) else Modifier)
                    .then(remote)
                    .semantics { role = Role.RadioButton; selected = on }
                    .then(if (trace == null) Modifier else Modifier.tvFocusReceipt(trace, "$focusPanel tab ${label(option)}"))
                    .pressable(scaleTo = 1f, selection = true, feedbackRadius = 9.dp) { onPick(option) }
                    .heightIn(min = 48.dp)
                    .clip(choiceShape)
                    .background(if (on) UiInk.selectedSurface else Color.Transparent).finish(9.dp)
                    .border(1.dp, if (on) UiInk.selection else Color.Transparent, choiceShape)
                    .padding(horizontal = 18.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label(option), style = UiType.subhead.copy(color = if (on) UiInk.selection else UiInk.secondary))
            }
        }
    }
}

/** "1×", "1.25×", "0.5×". */
internal fun speedLabel(speed: Float): String =
    (if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString().trimEnd('0')) + "×"

/** Playback speed for every feed at once, from half to double. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpeedSheet(app: AppState) {
    ModalBottomSheet(
        onDismissRequest = { app.speedSheetOpen = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = UiInk.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        KeepSystemBarsHidden()
        val current = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { current.requestFocus() } }
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            Text("Playback speed", style = UiType.title2)
            Segments(
                options = AppState.SPEEDS, chosen = app.playbackSpeed, label = ::speedLabel,
                modifier = Modifier.padding(top = 20.dp).fillMaxWidth().horizontalScroll(rememberScrollState()),
                focus = current, onPick = app::chooseSpeed,
            )
            Text(
                if (app.tiles.size > 1) "Every feed plays at this speed together, so they stay in step. Your choice is kept for the next video."
                else "Your choice is kept for the next video.",
                style = UiType.footnote,
                modifier = Modifier.padding(top = 10.dp),
            )
            if (app.playbackSpeed != 1f) Row(Modifier.padding(top = 16.dp)) {
                SecondaryButton("Back to normal speed") { app.chooseSpeed(1f); app.speedSheetOpen = false }
            }
        }
    }
}


/** Track choices are discovered from the authorized F1 manifest, not assumed languages. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClosedCaptionsSheet(app: AppState) {
    ModalBottomSheet(
        onDismissRequest = {
            app.saveCaptionAppearance()
            app.captionsSheetOpen = false
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = UiInk.surface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        KeepSystemBarsHidden()
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp)
                .padding(bottom = 24.dp),
        ) {
            Text("Closed captions", style = UiType.title2)
            Text(
                "Captions are shown only when F1 offers a text track for the selected feed. " +
                    "They follow your playback position and are independent of the video decoder.",
                style = UiType.footnote,
                modifier = Modifier.padding(top = 8.dp, bottom = 18.dp),
            )
            // Reuse settings' single labeled Switch semantics. Previously the
            // label and inner Switch were separate TalkBack/remote focus nodes.
            SwitchRow(
                "Show captions",
                checked = app.settings.subtitles,
                onChange = app::setCaptionsEnabled,
                modifier = Modifier.focusRequester(focus),
            )
            CaptionAppearanceControls(app.settings.captionAppearance,
                app.settings::previewCaptionAppearance, app::saveCaptionAppearance)
            Text("F1 caption track", style = UiType.subhead,
                modifier = Modifier.padding(top = 18.dp, bottom = 8.dp))
            val choices = listOf(CaptionTrackOption(CaptionPolicy.AUTO, "Automatic")) +
                app.currentCaptionTracks.filter { it.language != CaptionPolicy.AUTO }
            if (app.currentCaptionTracks.isEmpty()) {
                Text(
                    "No caption track has been advertised by the current playback source or TV receiver yet. " +
                        "You can enable CC now and it will appear if F1 supplies one.",
                    style = UiType.footnote,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }
            choices.forEach { track ->
                val isSelected = app.settings.subtitles && app.settings.captionLanguage == track.language
                Row(
                    Modifier.fillMaxWidth()
                        .tvFocusRing()
                        .semantics { role = Role.RadioButton; selected = isSelected }
                        .pressable(scaleTo = 1f, selection = true, feedbackRadius = 16.dp) { app.setCaptionLanguage(track.language) }
                        .heightIn(min = 56.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (isSelected) UiInk.selectedSurface else Color.Transparent).finish(16.dp)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(track.label, style = UiType.body, modifier = Modifier.weight(1f))
                    if (isSelected) Text("Selected", style = UiType.footnote.copy(color = UiInk.selection))
                }
            }
            Text(
                "For Pitwall Cast, the TV uses captions available in its authorized stream. " +
                    "If the TV video contains no text track, captions cannot be invented.",
                style = UiType.footnote,
                modifier = Modifier.padding(top = 14.dp),
            )
        }
    }
}

/** Global default, plus independent persistent quality requests for individual F1 feeds. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VideoQualitySheet(app: AppState) {
    ModalBottomSheet(
        onDismissRequest = { app.qualitySheetOpen = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = UiInk.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        KeepSystemBarsHidden()
        val current = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { current.requestFocus() } }
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            Text("Video quality", style = UiType.title2)
            Text("Default quality", style = UiType.subhead, modifier = Modifier.padding(top = 14.dp))
            Segments(
                options = app.commonSourceQualityOptions(),
                chosen = app.settings.videoQuality,
                label = { it.label },
                modifier = Modifier.padding(top = 12.dp).fillMaxWidth().horizontalScroll(rememberScrollState()),
                focus = current,
                onPick = app::chooseVideoQuality,
            )
            Text(
                when (app.settings.videoQuality) {
                    VideoQuality.AUTO -> "Auto selects a rendition using the feed size and available bandwidth."
                    else -> "The main feed requests ${app.settings.videoQuality.label}. These options are available on all selected feeds."
                },
                style = UiType.footnote,
                modifier = Modifier.padding(top = 12.dp),
            )
            VideoQualityAdvisory.atlasNotice(app.activeAtlasQualityEvidence())?.let { notice ->
                Text(notice, style = UiType.footnote, modifier = Modifier.padding(top = 12.dp))
            }
            VideoQualityAdvisory.thermalNotice(app.playbackThermalStatus, app.playbackDecoderPreference,
                app.settings.videoQuality)?.let { notice ->
                Text(notice, style = UiType.footnote.copy(color = UiInk.live),
                    modifier = Modifier.padding(top = 8.dp))
            }
            val active = app.tiles.sortedBy { if (it.id == app.bigTileIdForUi) 0 else 1 }
                .distinctBy { it.feed.sourceStream.profileLabel }
            if (active.isNotEmpty()) {
                Text("Each feed", style = UiType.title2, modifier = Modifier.padding(top = 24.dp))
                Text("Driver onboards default to 540p or your lower setting. Choose a higher quality for an individual onboard below.",
                    style = UiType.footnote, modifier = Modifier.padding(top = 8.dp))
                active.forEach { tile ->
                    val label = tile.feed.sourceStream.profileLabel
                    Column(Modifier.padding(top = 18.dp)) {
                        Text(app.qualityDisplayName(tile),
                            style = UiType.subhead)
                        val choices = app.sourceQualityOptions(tile)
                        Segments(
                            options = listOf<VideoQuality?>(null) + choices,
                            chosen = app.settings.feedVideoQualityOverride(label),
                            label = { it?.label ?: "Default" },
                            modifier = Modifier.padding(top = 8.dp).fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            onPick = { app.chooseFeedVideoQuality(tile.id, it) },
                        )
                        if (choices.size == 1) {
                            Text("Manual resolutions are not available or not yet verified for this source.",
                                style = UiType.footnote, modifier = Modifier.padding(top = 4.dp))
                        }
                        val actual = app.actualSourceRendition(label)
                        Text(if (actual == null) {
                            "Requested: ${app.qualityFor(tile).label} · Actual rendition not yet observed"
                        } else {
                            "Requested: ${app.qualityFor(tile).label} · Observed source: " +
                                "${actual.first} × ${actual.second}px"
                        },
                            style = UiType.footnote, modifier = Modifier.padding(top = 6.dp))
                        if (app.sourceQualityPreparing || app.composedSourceAwaitingFrame) {
                            Text(if (app.sourceQualityPreparing)
                                "Preparing replacement source. Observed dimensions may describe the previous source."
                            else "Source installed; waiting for the decoder's first frame.",
                                style = UiType.footnote, modifier = Modifier.padding(top = 6.dp))
                        }
                        app.singleDecoderFailure?.let { failure ->
                            Text(failure, style = UiType.footnote.copy(color = UiInk.live),
                                modifier = Modifier.padding(top = 6.dp))
                        }
                        app.sourceQualityOfferNotice(label)?.let { warning ->
                            Text(warning, style = UiType.footnote.copy(color = UiInk.live),
                                modifier = Modifier.padding(top = 6.dp))
                        }
                        VideoQualityAdvisory.tileNotice(actual, tile.w, tile.h)?.let { evidence ->
                            Text(evidence, style = UiType.footnote,
                                modifier = Modifier.padding(top = 4.dp))
                        }
                        actual?.let { played ->
                            QualityDisclosurePolicy.notice(app.qualityFor(tile),
                                played.second)?.let { notice ->
                                Text(notice, style = UiType.footnote.copy(color = UiInk.live),
                                    modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    }
                }
                if (active.size > 1 && app.playbackDecoderPreference == DecoderMode.MULTIPLE &&
                    app.settings.decoderMode == DecoderMode.SINGLE) {
                    Text("This replay uses multiple decoders for AVC compatibility.",
                        style = UiType.footnote, modifier = Modifier.padding(top = 16.dp))
                }
                if (app.playbackDecoderPreference == DecoderMode.SINGLE && active.size > 1 &&
                    PerFeedQualityPolicy.commonDecoderQuality(active.map { app.qualityFor(it) }) == null) {
                    Text("Mixed quality uses the one-decoder HEVC atlas when source tiles are compatible. " +
                        "An incompatible stream will show its exact composition failure rather than opening extra decoders.",
                        style = UiType.footnote, modifier = Modifier.padding(top = 16.dp))
                }
            }
        }
    }
}

@Composable
private fun PlaybackBenchmarkBanner(app: AppState, modifier: Modifier) {
    if (!PlanRBenchmarkRequest.running || app.layoutSheetOpen) return
    Text(PlanRProductionBenchmark.status,
        modifier.zIndex(viewerChromeZ(1)).background(Color.Black.copy(alpha = .75f)).padding(6.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }, color = Color.White,
        style = Type.footnote, maxLines = 2)
}

@Composable
internal fun CampaignDiagnosticsControls(app: AppState) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var exportStatus by remember { mutableStateOf<String?>(null) }
    val running = PlanRProductionBenchmark.running
    val message = if (running) PlanRProductionBenchmark.status else PlanA22Launch.message
    message?.let {
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Type.footnote)
    }
    if (running) {
        PlayerSecondaryButton("Stop and save benchmark") { PlanRProductionBenchmark.stop() }
        return
    }
    Text("Installed GrandVisor ${BuildConfig.VERSION_NAME} · ${BuildConfig.SOURCE_SHA.take(7)}",style=Type.footnote)
    PlayerSecondaryButton("Run A4-01 feed switching test") {
        PlanRProductionBenchmark.startA401(app)
    }
    Text(PlanRProductionBenchmark.lastA401 ?: "Enable diagnostic logging. Start an F1 Live replay at 1× in single-decoder mode. Adds up to seven driver onboards. Results in Download/Pitwall/Benchmark/PlanR.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Type.footnote)
    var showResources by remember { mutableStateOf(false) }
    PlayerSecondaryButton(if(showResources)"Hide resource tests" else "A4 resource tests") {
        showResources = !showResources
    }
    if(showResources) {
        PlayerSecondaryButton("Quick check · add two onboards at a time") {
            PlanRProductionBenchmark.startA401(app, pairedPicks = true)
        }
        for (feeds in PlanRScenarioSchedule.counts) {
            val label = if (feeds == 1) "1 feed" else "$feeds feeds"
            PlayerSecondaryButton("Compare map and tower CPU · $label") {
                PlanRProductionBenchmark.startA4HudScreen(app, feeds)
            }
        }
        Text("Start with F1 Live alone. These tests stream real onboards and can use substantial data. Race length runs to the final five seconds.",style=Type.footnote)
        for(mode in A4ResourceRun.entries) PlayerSecondaryButton(mode.label) {
            PlanRProductionBenchmark.startResources(app,mode)
        }
        if (!app.isTv) PlayerSecondaryButton("Compare direct camera preload · A5") {
            PlanRProductionBenchmark.startDirectPreloadComparison(app)
        }
    }
    PlayerSecondaryButton("Run A3.1 qualification (up to 10 min)") {
        PlanRProductionBenchmark.startA22(app, context, PlanA22CampaignMode.QUALIFICATION)
    }
    PlayerSecondaryButton("Run remaining A3.1 tests") {
        scope.launch { PlanRProductionBenchmark.resumeA22(app, context, short = true) }
    }
    BenchmarkResultsButton()
    PlayerSecondaryButton("Export A3.1 qualification ZIP") {
        scope.launch {
            exportStatus = "Saving A3.1 ZIP…"
            val exported = withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { PlanA22Zip.exportLast(context, short = true) }.getOrDefault(false)
            }
            exportStatus = if (exported) "A3.1 ZIP saved in Download/Pitwall/Benchmark/PlanR"
                else "No recoverable A3.1 qualification report available"
        }
    }
    Text("Advanced diagnostics", style = Type.title2)
    PlayerSecondaryButton("Run complete Plan A2.6 benchmark (20 min)") {
        PlanRProductionBenchmark.startA22(app, context)
    }
    PlayerSecondaryButton("Run remaining benchmark tests") {
        scope.launch { PlanRProductionBenchmark.resumeA22(app, context) }
    }
    PlayerSecondaryButton("Export last Plan A2.2 benchmark ZIP") {
        scope.launch {
            exportStatus = "Saving benchmark ZIP…"
            val exported = withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { PlanA22Zip.exportLast(context) }.getOrDefault(false)
            }
            exportStatus = if (exported) "Plan A2.2 ZIP saved in Download/Pitwall/Benchmark/PlanR"
                else "No recoverable Plan A2.2 report available"
        }
    }
    exportStatus?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Type.footnote) }
    if (BuildConfig.DEBUG) {
        Text("The player comparison tests both players on a clear replay after stopping ordinary playback.", style = Type.footnote)
        PlayerSecondaryButton("Compare Media3 and Rust NDK playback") { app.startPlanA23ReplayProbe() }
    }
    PlayerSecondaryButton("Run quick Plan A2.2 benchmark") {
        PlanRProductionBenchmark.startA22(app, context, PlanA22CampaignMode.QUICK)
    }
    PlayerSecondaryButton("Run extended Plan A2.2 benchmark") {
        PlanRProductionBenchmark.startA22(app, context, PlanA22CampaignMode.EXTENDED)
    }
}

/** Built-in layouts, the saved one, saving the current arrangement, and Snap or Free arranging. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun LayoutSheet(app: AppState) {
    val backupContext = LocalContext.current
    val backupScope = rememberCoroutineScope()
    var backupRevision by remember { mutableStateOf(0L) }
    var backupJob by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(Unit) { app.migrateLegacyLayoutsIfNeeded() }
    val exportLayouts = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val revision = ++backupRevision
        backupJob?.cancel()
        if (uri != null) {
            backupJob = backupScope.launch {
                try {
                    val contents = app.exportNamedLayouts().toByteArray(Charsets.UTF_8)
                    withContext(Dispatchers.IO) {
                        requireNotNull(backupContext.contentResolver.openOutputStream(uri)).use { stream ->
                            stream.write(contents)
                        }
                    }
                    if (revision == backupRevision) app.reportLayoutMessage("Saved layout backup")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (revision == backupRevision) app.reportLayoutMessage("Could not export layouts: ${error.javaClass.simpleName}")
                }
            }
        }
    }
    val importLayouts = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val revision = ++backupRevision
        backupJob?.cancel()
        if (uri != null) {
            backupJob = backupScope.launch {
                try {
                    val contents = withContext(Dispatchers.IO) {
                        val context = currentCoroutineContext()
                        requireNotNull(backupContext.contentResolver.openInputStream(uri)).use { stream ->
                            readLayoutBackup(stream) { context.ensureActive() }
                        }
                    }
                    if (revision == backupRevision) app.importNamedLayouts(contents)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (revision == backupRevision) app.reportLayoutMessage("Could not open layout backup: ${error.javaClass.simpleName}")
                }
            }
        }
    }
    var layoutTab by rememberSaveable { mutableStateOf(if (app.layoutMode.isF1Style) "F1 style" else "Presets") }
    var nameDialog by remember { mutableStateOf(false) }
    var nameValue by remember { mutableStateOf("") }
    var editingId by remember { mutableStateOf<String?>(null) }
    var deleteId by remember { mutableStateOf<String?>(null) }
    if (nameDialog) {
        AlertDialog(
            onDismissRequest = { nameDialog = false },
            title = { Text(if (editingId == null) "Save named layout" else "Rename layout") },
            text = {
                OutlinedTextField(
                    value = nameValue,
                    onValueChange = { if (it.length <= 48) nameValue = it },
                    label = { Text("Layout name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (nameValue.trim().isNotEmpty()) {
                        val id = editingId
                        if (id == null) app.saveNamedLayout(nameValue)
                        else app.renameNamedLayout(id, nameValue)
                        nameDialog = false
                    }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { nameDialog = false }) { Text("Cancel") } }
        )
    }
    deleteId?.let { id ->
        AlertDialog(
            onDismissRequest = { deleteId = null },
            title = { Text("Delete saved layout?") },
            text = { Text("This removes the named preset, including its map and tower positions.") },
            confirmButton = {
                TextButton(onClick = { app.deleteNamedLayout(id); deleteId = null }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleteId = null }) { Text("Cancel") } }
        )
    }
    val inline = app.inlineTvLayout
    val dismiss = {
        app.layoutSheetOpen = false
        app.showChrome()
    }
    val trace = app.tvPanelTrace()
    PlayerOptionsPanel(onDismiss = dismiss, tvTrace = trace, tvRoute = "layout",
        inlinePanelTitle = if (inline) "Layout" else null) {
        val selectedLayout = remember { FocusRequester() }
        val canFocus = !app.isTv || androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
        var placedInitialFocus by remember { mutableStateOf(false) }
        LaunchedEffect(canFocus) {
            if (canFocus && !placedInitialFocus) {
                if (app.isTv) androidx.compose.runtime.withFrameNanos { }
                placedInitialFocus = runCatching { selectedLayout.requestFocus() }.getOrDefault(false)
            }
        }
        val panelScroll = rememberLazyListState()
        if (trace != null) DisposableEffect(trace, panelScroll) {
            trace.layoutListState = panelScroll
            onDispose {
                if (trace.layoutListState === panelScroll) {
                    trace.layoutListState = null
                    trace.layoutSelectedTab = null
                }
            }
        }
        val tabs = listOf("Presets", "F1 style", "Saved", "Arrange", "Backups") +
            (if (!app.castingActive && (app.isTv || app.settings.mobileRendererExperiments)) listOf("Rendering") else emptyList()) +
            (if (app.tiles.isNotEmpty()) listOf("Diagnostics") else emptyList())
        val tab = layoutTab.takeIf { it in tabs } ?: "Presets"
        val tabContent: @Composable ColumnScope.() -> Unit = {
            if(tab=="Rendering")PlanJRenderingSettings(app,closeViewerOnApply=true)
            if (tab == "Diagnostics") {
            var showAdvancedDiagnostics by rememberSaveable { mutableStateOf(false) }
            A12Controls(app)
            CampaignDiagnosticsControls(app)
            if (app.settings.diagnosticLogging && app.tiles.isNotEmpty()) {
                PlayerSecondaryButton(if (showAdvancedDiagnostics) "Hide advanced diagnostics" else "Show advanced diagnostics") {
                    showAdvancedDiagnostics = !showAdvancedDiagnostics
                }
            }
            if (showAdvancedDiagnostics && app.settings.diagnosticLogging && app.tiles.isNotEmpty()) {
                var transportBodyIdentity by remember { mutableStateOf(false) }
                Text("Current feeds: ${app.tiles.size}", style = UiType.footnote,
                    modifier = Modifier.padding(top = 12.dp))
                if (app.tiles.size == 1 && app.singleDecoderDiagnostic == null) {
                    Text("Presentation: native single-feed player", style = UiType.footnote)
                }
                app.lastPlaybackActionError?.let { Text("Last playback error · $it", style = UiType.footnote) }
                app.lastCompositionFailure?.takeIf { app.lastPlaybackActionError == null }?.let { Text("Last replay composition error · $it", style = UiType.footnote) }
                app.viewerDecoderDiagnostic()?.let { diagnostic ->
                    Text(diagnostic, style = UiType.footnote)
                }
                Text("Active video decoders (app callbacks): ${app.observedActiveVideoDecoders}", style = UiType.footnote)
                run {
                    Text("${if(app.isTv) "TV" else "Mobile"} rendering: ${app.settings.planJRuntimeStatus}",style=UiType.footnote)
                    if(app.isTv)PlayerSecondaryButton("Change renderer"){layoutTab="Rendering"}
                    Text("Physical test: ${DiagnosticLogs.planJWindowStatus}",style=UiType.footnote)
                    val diagnosticContext=androidx.compose.ui.platform.LocalContext.current
                    Text(ShizukuDiagnostics.status,style=UiType.footnote)
                    Text("Plan R real playback: ${PlanRProductionBenchmark.status}",style=UiType.footnote)
                    if (!PlanRProductionBenchmark.running) {
                        Text("Camera timing", style=UiType.subhead)
                        PlayerSecondaryButton(if (app.a12Running) "Stop camera experiment" else "Run all A12 experiments") {
                            if (app.a12Running) app.stopCameraSuite() else app.startA12()
                        }
                        PlayerSecondaryButton(if (app.cameraSuiteRunning) "Stop camera tests" else "Run all camera tests") {
                            if (app.cameraSuiteRunning) app.stopCameraSuite() else app.startCameraSuite()
                        }
                        Text("Start with the main feed and sound at 1×. The full test runs A12 first and starts A–F once playback is restored. This checks cold, prepared and ordinary additions, keyframes, the shared grid and byte ranges where supported. It runs Smart Director for 90 seconds and restores your settings. Leave the race playing.",style=UiType.footnote)
                        if (app.cameraSuiteStatus.isNotBlank()) Text(app.cameraSuiteStatus,style=UiType.subhead,
                            modifier=Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        Text(app.a7Status,style=UiType.footnote,modifier=Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    if(!PlanRProductionBenchmark.running){
                        PlayerSecondaryButton("Run automatic Plan A2 Rust benchmark"){PlanRProductionBenchmark.startA2(app)}
                        Text("Start with one audible recorded replay feed at 1×, Track map and tower enabled. Compares the ordinary path with eligible Rust candidates, using matched replay windows and actual activation logs. Keep the network and layout unchanged; physical picture verification remains separate.",style=UiType.footnote)
                        PlayerSecondaryButton("Run focused Plan A3 Rust candidate screen"){PlanRProductionBenchmark.startA3(app)}
                        Text("With the Track map and timing tower on, one bounded run compares current Rust selection, native metadata payload/index, archive-lane, fused-map pose, map-marker and tower-sprite candidates against matched controls. It temporarily selects four feeds and restores the original selection. The renderer candidates cover sprite layers; the tower trial may also exercise Rust rank/order. Circuit and tower data/row ownership remain on their existing paths. This is a screening run, not phone/TV qualification.",style=UiType.footnote)
                        var showA3PairChoices by remember { mutableStateOf(false) }
                        PlayerSecondaryButton(if(showA3PairChoices)"Hide A3 pair confirmations" else "Confirm a single A3 pair") {showA3PairChoices=!showA3PairChoices}
                        if(showA3PairChoices){
                            Text("Run both matched arms of one pair using the current replay anchor. No earlier arm is reused, and this does not qualify the full campaign.",style=UiType.footnote)
                            val choices=listOf("Selection authority","Metadata payload","Archive lane","Fused map pose","Retained map GLES","Retained tower GLES")
                            PlanA2AutomaticSchedule.focusedA3Factors.forEachIndexed{index,factor->
                                PlayerSecondaryButton("Confirm A3 · ${choices[index]}"){PlanRProductionBenchmark.startA3(app,factor)}
                            }
                            Text("A2.1 remaining A2 confirmation pairs (only the selected two arms)",style=UiType.footnote)
                            PlanA2AutomaticSchedule.residualA2Pairs.forEach { (factor,count) ->
                                PlayerSecondaryButton("Confirm A2 · ${factor.name.replace('_',' ')} · $count feeds") {
                                    PlanRProductionBenchmark.startA3(app,factor,count)
                                }
                            }
                        }
                        // The focused Plan S run must be available from the active
                        // player, not just the main Settings screen.
                        PlayerSecondaryButton("Run automatic progressive Rust playback test"){PlanRProductionBenchmark.startProgressiveScenarios(app)}
                        Text("Start with one audible replay feed at 1× in an ordinary Grid or Main + strip layout. Tests 1/4/8 feeds, seeks and a controlled interruption. Run separately on Wi-Fi and mobile data.",style=UiType.footnote)
                        PlayerSecondaryButton("Run all Plan R playback profiles"){PlanRProductionBenchmark.start(app)}
                        SwitchRow("Compare completed response bodies (diagnostic)", transportBodyIdentity) { transportBodyIdentity = it }
                        Text("Hashes completed authorized response bodies; adds CPU cost. Run matched on/off controls.", style=UiType.footnote)
                        val transportScreen = PlanVTransportConfig(campaign=PlanVTransportCampaign.FOCUSED_STANDARD,
                            bodyIdentity=transportBodyIdentity)
                        PlayerSecondaryButton(transportScreen.label) {
                            PlanRProductionBenchmark.startTransport(app,transportScreen)
                        }
                        Text("Retry screen: five previously failed or unqualified transport/pipeline combinations once, 20-second steady windows, up to 30 minutes including recovery. Uses mobile data without the ordinary data cap. Keep the replay, network and layout unchanged. Select 4 or 8 feeds at 1× to exercise multiview. Stops for unsafe thermal or playback conditions.",style=UiType.footnote)
                        PlayerSecondaryButton("Run real 1/4/8-feed transition matrix"){PlanRProductionBenchmark.startScenarios(app)}
                        PlayerSecondaryButton("Observe actual live / replay / Cast playback"){PlanRProductionBenchmark.startObservation(app)}
                        if(ShizukuDiagnostics.ready)PlayerSecondaryButton("Observe with system FrameTimeline trace"){PlanRProductionBenchmark.startObservation(app,true)}
                        PlayerSecondaryButton("Restore standard playback"){PlanRProductionBenchmark.selectManual(app,PlanRProductionProfile.STANDARD)}
                        Text("Manual profiles: Settings > Diagnostics. Results: Download/Pitwall/Benchmark/PlanR.",style=UiType.footnote)
                    }
                    Text("Automatic benchmark: ${PlanJAutoBenchmark.status}",style=UiType.footnote)
                    if(PlanJAutoBenchmark.running){
                        PlayerSecondaryButton("Stop automated benchmark"){PlanJAutoBenchmark.stop();app.layoutSheetOpen=false;app.chromeVisible=false}
                        Text("Keep the replay and layout unchanged. All fixed profiles use the same 1:00:00 replay position.",style=UiType.footnote)
                    }else{
                    if(app.isTv||app.settings.mobileRendererExperiments){
                        LaunchedEffect(diagnosticContext){PlanJAutoBenchmark.refreshResume(diagnosticContext)}
                        PlayerSecondaryButton("Run / resume all ${PlanJAutoSchedule.profilesFor(app.isTv).size} ${if(app.isTv) "TV" else "mobile"} renderers"){PlanJAutoBenchmark.start(app,diagnosticContext)}
                        PlayerSecondaryButton("Start fresh benchmark (discard progress)"){PlanJAutoBenchmark.start(app,diagnosticContext,resume=false)}
                        if(PlanJAutoBenchmark.canResume){
                            PlanJAutoBenchmark.rendererProgress.forEach{(id,count)->
                                Text("$id: $count/7 saved · ${if(count==7)"COMPLETE" else if(count>0)"PARTIAL" else "NOT STARTED"} (revalidated on resume)",style=UiType.footnote)
                            }
                            PlayerSecondaryButton("Resume incomplete benchmark"){PlanJAutoBenchmark.start(app,diagnosticContext,resume=true)}
                            Text("Completed stages survive restart and compatible app updates. Changed workloads or measurement methods require retesting. Logs and traces are grouped by renderer; see latest PARTIAL or COMPLETE manifest.",style=UiType.footnote)
                        }
                        Text("Replay only. ${PlanJAutoSchedule.profilesFor(app.isTv).size*PlanJAutoSchedule.steps.size} diagnostic stages, five-minute endurance per renderer, plus setup. Independent diagnostics continue after safe retirement. No aShell commands.",style=UiType.footnote)
                    }
                    PlayerSecondaryButton("Verify all 3 advanced diagnostics only"){PlanJAutoBenchmark.start(app,diagnosticContext,probeOnly=true)}
                    PlayerSecondaryButton("Enable enhanced Shizuku diagnostics"){ShizukuDiagnostics.enable(diagnosticContext)}
                    PlayerSecondaryButton("Disable enhanced diagnostics"){ShizukuDiagnostics.disable()}
                    if(ShizukuDiagnostics.traceActive)PlayerSecondaryButton("Cancel active trace"){ShizukuDiagnostics.cancelTrace()}
                    PlayerSecondaryButton("Record separate 60-second system trace"){
                        ShizukuDiagnostics.startTrace(diagnosticContext);app.layoutSheetOpen=false;app.chromeVisible=false
                    }
                    Text("Advanced memory profiling (separate from battery tests; may affect playback)",style=UiType.footnote)
                    PlayerSecondaryButton("Record 90-second native allocation trace"){
                        ShizukuDiagnostics.startTrace(diagnosticContext,ShizukuDiagnostics.TraceMode.NATIVE);app.layoutSheetOpen=false;app.chromeVisible=false
                    }
                    PlayerSecondaryButton("Record 25-second Java object graph"){
                        ShizukuDiagnostics.startTrace(diagnosticContext,ShizukuDiagnostics.TraceMode.JAVA);app.layoutSheetOpen=false;app.chromeVisible=false
                    }
                    PlayerSecondaryButton("Start 30-second functional check") {
                        DiagnosticLogs.requestPlanJWindow(30);app.layoutSheetOpen=false;app.chromeVisible=false
                    }
                    PlayerSecondaryButton("Start 2-minute performance screen") {
                        DiagnosticLogs.requestPlanJWindow(120);app.layoutSheetOpen=false;app.chromeVisible=false
                    }
                    PlayerSecondaryButton(if(app.isTv) "Start 5-minute endurance test" else "Start 5-minute battery / endurance test") {
                        DiagnosticLogs.requestPlanJWindow(300);app.layoutSheetOpen=false;app.chromeVisible=false
                    }
                    PlayerSecondaryButton("Start 2-minute startup / seek check"){
                        DiagnosticLogs.requestPlanJLifecycleWindow(app.settings.planJSelection);app.layoutSheetOpen=false;app.chromeVisible=false
                    }
                    PlayerSecondaryButton("Cancel physical test"){DiagnosticLogs.requestPlanJWindow(0)}
                    }
                    Text(if(app.isTv) "Keep TV power, display mode, replay position and quality unchanged. Battery readings may be unavailable on mains-powered TVs." else "Unplug the phone, match brightness and refresh, use the same replay position and quality. Leave playback and layout unchanged until the timed window finishes.",style=UiType.footnote)
                }
            }
            }
            if (tab == "Presets") {
            if (app.canMakeReplayClip && !app.replayClipRunning) {
                Row(Modifier.padding(top = 12.dp)) {
                    PlayerSecondaryButton("Start replay recording") {
                        app.layoutSheetOpen = false
                        app.chromeVisible = false
                        app.replayClipRequested = true
                    }
                }
                Text("Video only. Tap the replay or press OK on the remote to stop and save.", style = UiType.footnote)
            }
            val n = app.tiles.size
            val hasSaved = app.savedLayout(n) != null
            val modes = LayoutMode.entries.filter { !it.isF1Style && it != LayoutMode.SINGLE_DECODER_TEST && it != LayoutMode.TILE_TEST && (it != LayoutMode.CUSTOM || hasSaved) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 12.dp)) {
                modes.forEach { mode ->
                    PlayerHint(layoutHint(mode)) { hint ->
                        Column(Modifier.then(hint).width(112.dp)
                            .semantics { role = Role.RadioButton; selected = app.layoutMode == mode }
                            .pressable(scaleTo = 1f, selection = true) { app.chooseLayout(mode) }
                            .clip(controlShape(12.dp))
                            .background(if (app.layoutMode == mode) UiInk.selectedSurface else UiInk.surfaceLow).finish(12.dp)
                            .border(1.dp, if (app.layoutMode == mode) UiInk.selection else UiInk.outline, controlShape(12.dp))
                            .padding(8.dp)) {
                            LayoutPreview(mode, n, app.canvasSize.second >= app.canvasSize.first,
                                app.towerOpen, app.mapMode == MapMode.TRACK, app.layoutMode == mode,
                                Modifier.fillMaxWidth().height(52.dp))
                            Text(mode.label, style = UiType.caption)
                        }
                    }
                }
            }
            Text(
                when {
                    app.layoutMode == LayoutMode.TV ->
                        "Unlock to move or resize any feed. On a TV remote, choose a Move or Resize handle, press OK, then use the arrows."
                    app.layoutMode == LayoutMode.TILE_TEST ->
                        "Choose exactly two feeds from the same F1 session. The feed picker opens so you can select them manually. The app compares their HEVC tile parameters and reports whether the current 2×1 test assembler accepts them. Normal playback remains unchanged."
                    app.layoutMode == LayoutMode.SINGLE_DECODER_TEST ->
                        "Run Single-decoder test while 2–4 feeds from the same archive are playing. GrandVisor validates the actual manifests, HEVC, DRM and aligned CMAF output before releasing source video decoders. Reopen Layout to see the result. A failed preflight keeps normal playback running."
                    hasSaved ->
                        "My layout is the one you saved for $n feed${if (n == 1) "" else "s"} with the phone ${app.wayUp}."
                    else ->
                        "Arrange the feeds the way you like, then save it. Upright and sideways each keep their own."
                },
                style = UiType.footnote,
                modifier = Modifier.padding(top = 10.dp),
            )
            }
            if (tab == "F1 style") F1PresetGallery(app)
            if (tab == "Backups") {
            Text("Layout backups", style = UiType.headline,
                modifier = Modifier.padding(top = 20.dp))
            Row(Modifier.padding(top = 10.dp).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PlayerSecondaryButton("Export layouts") {
                    backupRevision++; backupJob?.cancel()
                    runCatching { exportLayouts.launch("pitwall-layouts.json") }
                        .onFailure { app.reportLayoutMessage("File export is unavailable on this device") }
                }
                PlayerSecondaryButton("Import layouts") {
                    backupRevision++; backupJob?.cancel()
                    runCatching { importLayouts.launch(arrayOf("application/json", "text/*")) }
                        .onFailure { app.reportLayoutMessage("File import is unavailable on this device") }
                }
            }
            Text("Android Auto Backup restores named layouts when the device's backup and restore service is enabled. Exporting a copy is additional protection if cloud backup is disabled. No F1 credentials or Widevine keys are included.",
                style = UiType.footnote, modifier = Modifier.padding(top = 12.dp))

            }
            if (tab == "Arrange") {
            Column(Modifier.padding(top = 20.dp).clip(RoundedCornerShape(12.dp)).background(UiInk.background).padding(vertical = 4.dp)) {
                PlayerSwitchRow("Laptop mode when half-folded", app.laptopEnabled, app::chooseLaptop)
            }
            Text(
                "Open the phone partway, like a laptop, and the stream takes the top half while the timing tower and track map fill the bottom.",
                style = UiType.footnote,
                modifier = Modifier.padding(top = 8.dp),
            )

            Text("Arranging", style = UiType.headline, modifier = Modifier.padding(top = 24.dp))
            Segments(listOf(true, false), app.snapMode, { if (it) "Snap" else "Free" }, Modifier.padding(top = 10.dp)) { app.chooseSnap(it) }
            Text(
                if (app.snapMode) "Edges pull together. Resize independently or enable Auto resize to redistribute other feeds."
                else "Feeds go exactly where you put them, over each other if you like.",
                style = UiType.footnote,
                modifier = Modifier.padding(top = 10.dp),
            )

            Column(Modifier.padding(top = 12.dp).clip(RoundedCornerShape(12.dp))
                .background(UiInk.background).padding(vertical = 4.dp)) {
                PlayerSwitchRow("Auto resize", app.autoResize, app::chooseAutoResize)
            }
            Text("When unlocked, resizing any video redistributes the other videos. Map and tower sizes stay fixed. Turn off for independent resizing.",
                style = UiType.footnote, modifier = Modifier.padding(top = 8.dp))

            if (!app.laptopActive && app.layoutMode != LayoutMode.TV && !app.layoutMode.isF1Style &&
                app.mapMode.inWindow && app.mapReserve && app.towerOpen && app.towerReserve) {
                val config = LocalConfiguration.current
                val portrait = config.screenHeightDp >= config.screenWidthDp
                Text("Map + timing tower", style = UiType.headline, modifier = Modifier.padding(top = 24.dp))
                Row(
                    Modifier.padding(top = 10.dp).clip(RoundedCornerShape(12.dp))
                        .background(UiInk.background).padding(3.dp)
                ) {
                    OverlayLayoutMode.entries.forEach { mode ->
                        val selected = app.overlayLayoutMode == mode
                        Box(
                            Modifier
                                .weight(1f)
                                .pressable { app.chooseOverlayLayoutMode(mode) }
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (selected) UiInk.surfaceHigh else Color.Transparent)
                                .padding(horizontal = 8.dp, vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                mode.label,
                                style = UiType.subhead.copy(color = if (selected) UiInk.primary else UiInk.secondary),
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
                Text(
                    when {
                        portrait && app.overlayLayoutMode == OverlayLayoutMode.DOCKED ->
                            "Video on top, timing tower in the middle and track map at the bottom."
                        portrait ->
                            "Video stays in the top section. Move and overlap the tower and map freely anywhere on screen."
                        app.overlayLayoutMode == OverlayLayoutMode.DOCKED ->
                            "Video feeds use the left two-thirds. The right side holds the timing tower above the map."
                        else ->
                            "Video feeds use the left two-thirds. Move and overlap the tower and map freely anywhere on screen. When the map leaves the sidebar, the tower expands to fill it."
                    },
                    style = UiType.footnote,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
            state = panelScroll,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp),
        ) {
            item(key = "layout-header") {
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Layout", style = UiType.title2, modifier = Modifier.weight(1f))
                        GlyphButton(Icons.Rounded.Close, "Close layout", onClick = dismiss)
                    }
                    Text("Choose an arrangement or customize your race view.", style = UiType.footnote)
                    PlayerSheetTabs(tabs, tab, {
                        layoutTab = it
                        trace?.layoutSelectedTab = it
                    }, focus = selectedLayout, tvNavigation = app.isTv, trace = trace)
                }
            }
            if (tab == "Saved") {
                val presets = app.namedLayouts
                val feedCount = app.tiles.size
                val landscape = app.canvasSize.first > app.canvasSize.second
                item(key = "saved-layout-actions") {
                    Column {
                        Row(Modifier.padding(top = 16.dp)) {
                            PlayerSecondaryButton("Save as named layout") {
                                editingId = null
                                nameValue = "My layout ${presets.size + 1}"
                                nameDialog = true
                            }
                        }
                        Text(
                            "Save as many named arrangements as needed, including video positions, the track map and timing tower. A saved layout can be loaded or set as the default for its feed count and orientation.",
                            style = UiType.footnote,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        if (presets.isNotEmpty()) Text("Saved layouts", style = UiType.headline,
                            modifier = Modifier.padding(top = 20.dp))
                    }
                }
                items(presets, key = { "preset:${it.id}" }, contentType = { "saved-layout" }) { preset ->
                    SavedLayoutCard(app, preset, preset.feedCount == feedCount && preset.landscape == landscape,
                        onRename = {
                            editingId = preset.id
                            nameValue = preset.name
                            nameDialog = true
                        },
                        onDelete = { deleteId = preset.id })
                }
            } else {
                item(key = tab) { Column(content = tabContent) }
            }
        }
    }
}

@Composable
private fun SavedLayoutCard(app: AppState, preset: NamedLayoutPreset, compatible: Boolean,
                            onRename: () -> Unit, onDelete: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(top = 10.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(UiInk.background).padding(12.dp)
    ) {
        Text(preset.name + if (preset.id == app.defaultNamedLayoutId) " · Default" else "",
            style = UiType.subhead)
        Text("${preset.feedCount} feeds · ${if (preset.landscape) "Landscape" else "Portrait"}" +
            if (compatible) "" else " · Open a matching layout to load",
            style = UiType.footnote)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (compatible) PlayerSecondaryButton("Load") { app.loadNamedLayout(preset.id) }
            PlayerSecondaryButton("Default") { app.makeNamedLayoutDefault(preset.id) }
            PlayerSecondaryButton("Rename", onClick = onRename)
            PlayerSecondaryButton("Delete", onClick = onDelete)
        }
    }
}

/** Map style, opacity and timing. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MapSheet(app: AppState) {
    var overlayTab by rememberSaveable { mutableStateOf("Track map") }
    val inline = app.inlineTvLayout
    val dismiss = {
        app.mapSheetOpen = false
        app.showChrome()
    }
    val trace = app.tvPanelTrace()
    PlayerOptionsPanel(onDismiss = dismiss, tvTrace = trace, tvRoute = "race-data",
        inlinePanelTitle = if (inline) "Race data" else null) {
        val density = LocalDensity.current
        val config = LocalConfiguration.current
        val selectedMapMode = remember { FocusRequester() }
        val canFocus = !app.isTv || androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
        var placedInitialFocus by remember { mutableStateOf(false) }
        LaunchedEffect(canFocus) {
            if (canFocus && !placedInitialFocus) {
                if (app.isTv) androidx.compose.runtime.withFrameNanos { }
                placedInitialFocus = runCatching { selectedMapMode.requestFocus() }.getOrDefault(false)
            }
        }
        val widthRange = with(density) {
            val widthPx = app.canvasSize.first.takeIf { it > 0f } ?: config.screenWidthDp.dp.toPx()
            app.towerWidthRange(widthPx).let { it.start.toDp().value..it.endInclusive.toDp().value }
        }
        val maxTowerWidthDp = widthRange.endInclusive
        val heightRange = with(density) {
            app.towerHeightRange(config.screenHeightDp.dp.toPx()).let { it.start.toDp().value..it.endInclusive.toDp().value }
        }
        val maxTowerHeightDp = heightRange.endInclusive
        val minTowerHeightDp = heightRange.start
        val defaultTowerWidthDp = minOf(AppState.TOWER_DEFAULT_WIDTH_DP, maxTowerWidthDp)
        val defaultTowerHeightDp = minOf(AppState.TOWER_DEFAULT_HEIGHT_DP, maxTowerHeightDp)
        val towerWidthDp = with(density) {
            val widthPx = if ((app.towerColumnActive || app.tvLandscapeLayout)) app.tvTowerWidthPx else app.towerSpot.w
            (widthPx.takeIf { it > 0f } ?: defaultTowerWidthDp.dp.toPx()).toDp().value
        }.coerceIn(widthRange)
        val towerHeightDp = with(density) {
            (app.towerSpot.h.takeIf { it > 0f } ?: defaultTowerHeightDp.dp.toPx()).toDp().value
        }.coerceIn(minTowerHeightDp, maxTowerHeightDp)
        Column(
            Modifier.navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(bottom = 24.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Race data", style = UiType.title2, modifier = Modifier.weight(1f))
                GlyphButton(Icons.Rounded.Close, "Close race data", onClick = dismiss)
            }
            PlayerSheetTabs(listOf("Track map", "Timing tower", "Onboard badge", "Team radio", "Overtakes"),
                overlayTab, { overlayTab = it }, selectedMapMode, tvNavigation = app.isTv,
                trace = trace, focusPanel = "Race data")
            if (overlayTab == "Track map") {
            Text("Track map", style = UiType.headline, modifier = Modifier.padding(top = 18.dp))
            app.mapStatus?.let { Text(it, style = UiType.footnote, modifier = Modifier.padding(top = 4.dp)) }

            Segments(
                options = if (app.layoutMode == LayoutMode.TV) listOf(MapMode.TRACK, MapMode.OFF) else MapMode.entries,
                chosen = app.mapMode, label = { it.label },
                modifier = Modifier.padding(top = 12.dp).horizontalScroll(rememberScrollState()),
                onPick = app::chooseMapMode,
            )
            Text(
                when (app.mapMode) {
                    MapMode.TRACK -> (if (app.trackLogoAnchored && app.panelLayout.adaptiveRail)
                        "The map starts over the F1 TV logo. Drag the circuit to move it, pinch to resize or twist to rotate. On TV, use the Move and Resize controls."
                    else "The circuit over the feeds. Unlock the layout to drag it by the track line or its move grip, pinch or twist it.") +
                        " Tap a feed, then a car, to swap in that car's onboard. Hold a car to see where a stop now would put it."
                    MapMode.EDGE -> "The lap laid around the edge of the screen, the finish at the top. Tap a feed, then a car, to swap in that car's onboard. Hold a car to see where a stop now would put it."
                    MapMode.PIT -> "The circle of doom: the lap as a circle in time at the leader's pace, the finish at the top and the pit lane inside. Tap a car for every gap to it and the stretch a stop now would drop it back."
                    MapMode.OFF -> "No map."
                },
                style = UiType.footnote,
                modifier = Modifier.padding(top = 10.dp),
            )

            if (app.mapMode != MapMode.OFF) {
                Text("Opacity", style = UiType.headline, modifier = Modifier.padding(top = 24.dp))
                AppleSlider(
                    value = app.mapOpacity,
                    onValueChange = app::updateMapOpacity,
                    valueRange = 0.2f..1f,
                    onValueChangeFinished = app::storeMapPanel,
                    trackColor = UiInk.surfaceHigh,
                )
                if (app.mapMode == MapMode.TRACK) {
                    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Turn", style = UiType.headline)
                            Text("%.0f°".format(app.activeMapPanel.rotation), style = UiType.footnote)
                        }
                        listOf("↺" to -15f, "↻" to 15f).forEach { (label, step) ->
                            Text(
                                label,
                                style = UiType.title2,
                                modifier = Modifier.pressable { app.rotateMap(step) }.padding(horizontal = 14.dp, vertical = 6.dp),
                            )
                        }
                        Text(
                            "Reset",
                            style = UiType.headline,
                            modifier = Modifier.pressable(onClick = app::resetMapRotation).padding(horizontal = 14.dp, vertical = 10.dp),
                        )
                    }
                }
                PlayerSwitchRow("Select driver dots", app.settings.mapDriverSelection, app.settings::updateMapDriverSelection)
                Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Timing", style = UiType.headline)
                        Text(
                            "%+.0f s".format(app.mapOffsetMs / 1000f) +
                                if (app.mapClockEstimated) " · estimated, nudge until the dots match" else " · remembered",
                            style = UiType.footnote,
                        )
                    }
                    listOf(-1_000L, 1_000L).forEach { step ->
                        Text(
                            "%+d s".format(step / 1000),
                            style = UiType.headline,
                            modifier = Modifier.pressable { app.nudgeMapOffset(step) }.padding(horizontal = 14.dp, vertical = 10.dp),
                        )
                    }
                }
                if (app.mapMode.inWindow) {
                    Column(Modifier.padding(top = 16.dp).clip(RoundedCornerShape(12.dp)).background(UiInk.background).padding(vertical = 4.dp)) {
                        if (!app.combinedOverlaysDocked || app.trackLogoAnchored) {
                            PlayerSwitchRow("Lock the map in place", app.mapLocked) { app.toggleMapLock() }
                        }
                        val presetMapSlot = app.mapMode == MapMode.TRACK && (app.layoutMode.usesMapSlot || app.layoutMode == LayoutMode.TV)
                        if (!app.trackLogoAnchored && !presetMapSlot)
                            PlayerSwitchRow("Keep feeds clear of the map", app.mapReserve, app::chooseMapReserve)
                        if (presetMapSlot && !app.trackLogoAnchored)
                            Text("This preset gives the map its own space. Switch the map off to reclaim that space.",
                                style = UiType.footnote, modifier = Modifier.padding(12.dp))
                    }
                    Text(
                        if (app.trackLogoAnchored && app.panelLayout.adaptiveRail) {
                            if (app.isTv) "Unlock the map and use the move or resize handle with the remote."
                            else "Unlock the map to drag the circuit, pinch to resize or twist to rotate. You can leave the feed layout locked."
                        } else if (app.trackLogoAnchored)
                            "Lock the map to keep it in place while you arrange the feeds."
                        else if (app.mapMode == MapMode.TRACK) "Locked, the map stays put while you arrange the feeds under it. Kept clear, the feeds make room for it instead of lying under it."
                        else "Unlock the layout to drag the circle or pinch to resize it. Locked, it stays put while you arrange the feeds under it. Kept clear, the feeds make room for it instead of lying under it.",
                        style = UiType.footnote,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Column(
                    Modifier.padding(top = 16.dp).clip(RoundedCornerShape(12.dp))
                        .background(UiInk.background).padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Driver dot size", style = UiType.body, modifier = Modifier.weight(1f))
                            Text("%.1f dp".format(app.mapDotSizeDp), style = UiType.footnote)
                        }
                        AppleSlider(
                            value = app.mapDotSizeDp,
                            onValueChange = app::updateMapDotSize,
                            valueRange = AppState.MIN_MAP_DOT_SIZE..AppState.MAX_MAP_DOT_SIZE,
                            trackColor = UiInk.surfaceHigh,
                        )
                    }
                    Column(Modifier.padding(top = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Driver abbreviation size", style = UiType.body, modifier = Modifier.weight(1f))
                            Text("%.1f sp".format(app.mapLabelSizeSp), style = UiType.footnote)
                        }
                        AppleSlider(
                            value = app.mapLabelSizeSp,
                            onValueChange = app::updateMapLabelSize,
                            valueRange = AppState.MIN_MAP_LABEL_SIZE..AppState.MAX_MAP_LABEL_SIZE,
                            trackColor = UiInk.surfaceHigh,
                        )
                    }
                }
            }

            }
            if (overlayTab == "Timing tower") {
            Text("Timing tower", style = UiType.headline, modifier = Modifier.padding(top = 8.dp))
            Column(
                Modifier.padding(top = 10.dp).clip(RoundedCornerShape(12.dp))
                    .background(UiInk.background).padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                PlayerSwitchRow("Show timing tower", app.towerOpen) { checked ->
                    if (checked != app.towerOpen) app.toggleTower()
                }
                Text(
                    "Show the live driver order, lap times, gaps, sectors and tyre information over the video feeds.",
                    style = UiType.footnote,
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 2.dp, bottom = 4.dp),
                )
            }
            }
            if (overlayTab == "Onboard badge") {
            Column(
                Modifier.padding(top = 12.dp).clip(RoundedCornerShape(12.dp))
                    .background(UiInk.background).padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                Text("Unified onboard information badge", style = UiType.subhead)
                Text("One row: position, number, driver, lap, gap and speed. Actual sector colours remain directly below.",
                    style = UiType.footnote, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Badge size", style = UiType.body, modifier = Modifier.weight(1f))
                    Text("%d%%".format((app.speedReadoutScale * 100f).toInt()), style = UiType.footnote)
                }
                AppleSlider(
                    value = app.speedReadoutScale,
                    onValueChange = app::updateSpeedReadoutScale,
                    valueRange = SpeedReadoutScale.MIN..SpeedReadoutScale.MAX,
                    trackColor = UiInk.surfaceHigh,
                )
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Corner anchor", style = UiType.body, modifier = Modifier.weight(1f))
                    TextButton(onClick = { app.updateOnboardBadgeAnchor(OnboardBadgeAnchor.TOP_LEFT) },
                        modifier = Modifier.tvFocusRing()) {
                        Text("Top-left", color = if (app.onboardBadgeAnchor == OnboardBadgeAnchor.TOP_LEFT)
                            UiInk.primary else UiInk.secondary)
                    }
                    TextButton(onClick = { app.updateOnboardBadgeAnchor(OnboardBadgeAnchor.TOP_RIGHT) },
                        modifier = Modifier.tvFocusRing()) {
                        Text("Top-right", color = if (app.onboardBadgeAnchor == OnboardBadgeAnchor.TOP_RIGHT)
                            UiInk.primary else UiInk.secondary)
                    }
                }
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Horizontal offset", style = UiType.body, modifier = Modifier.weight(1f))
                    Text("%.0f dp".format(app.onboardBadgeXOffsetDp), style = UiType.footnote)
                }
                AppleSlider(
                    value = app.onboardBadgeXOffsetDp,
                    onValueChange = app::updateOnboardBadgeXOffset,
                    valueRange = -OnboardBadgeGeometry.OFFSET_LIMIT_DP..
                        OnboardBadgeGeometry.OFFSET_LIMIT_DP,
                    trackColor = UiInk.surfaceHigh,
                )
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Vertical offset", style = UiType.body, modifier = Modifier.weight(1f))
                    Text("%.0f dp".format(app.onboardBadgeYOffsetDp), style = UiType.footnote)
                }
                AppleSlider(
                    value = app.onboardBadgeYOffsetDp,
                    onValueChange = app::updateOnboardBadgeYOffset,
                    valueRange = -OnboardBadgeGeometry.OFFSET_LIMIT_DP..
                        OnboardBadgeGeometry.OFFSET_LIMIT_DP,
                    trackColor = UiInk.surfaceHigh,
                )
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Badge opacity", style = UiType.body, modifier = Modifier.weight(1f))
                    Text("%d%%".format((app.onboardBadgeOpacity * 100f).toInt()),
                        style = UiType.footnote)
                }
                AppleSlider(
                    value = app.onboardBadgeOpacity,
                    onValueChange = app::updateOnboardBadgeOpacity,
                    valueRange = 0.2f..1f,
                    trackColor = UiInk.surfaceHigh,
                )
                TextButton(onClick = app::resetOnboardBadge, modifier = Modifier.tvFocusRing()) {
                    Text("Reset onboard badge position and appearance")
                }
            }
            }
            if (overlayTab == "Timing tower" && app.towerOpen) {
                Column(
                    Modifier.padding(top = 12.dp).clip(RoundedCornerShape(12.dp))
                        .background(UiInk.background).padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Text size", style = UiType.body, modifier = Modifier.weight(1f))
                        Text("%d%%".format((app.towerFontScale * 100f).toInt()), style = UiType.footnote)
                    }
                    AppleSlider(
                        value = app.towerFontScale,
                        onValueChange = app::updateTowerFontScale,
                        valueRange = AppState.TOWER_MIN_FONT_SCALE..AppState.TOWER_MAX_FONT_SCALE,
                        trackColor = UiInk.surfaceHigh,
                    )
                    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Opacity", style = UiType.body, modifier = Modifier.weight(1f))
                        Text("%d%%".format((app.towerOpacity * 100f).toInt()), style = UiType.footnote)
                    }
                    AppleSlider(
                        value = app.towerOpacity,
                        onValueChange = app::updateTowerOpacity,
                        valueRange = 0.2f..1f,
                        trackColor = UiInk.surfaceHigh,
                    )
                }
                Column(
                    Modifier.padding(top = 12.dp).clip(RoundedCornerShape(12.dp))
                        .background(UiInk.background).padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Width", style = UiType.body, modifier = Modifier.weight(1f))
                        Text("%.0f dp".format(towerWidthDp), style = UiType.footnote)
                    }
                    AppleSlider(
                        value = towerWidthDp,
                        onValueChange = { value -> app.updateTowerWidth(with(density) { value.dp.toPx() }) },
                        valueRange = widthRange,
                        onValueChangeFinished = app::finishTowerResize,
                        trackColor = UiInk.surfaceHigh,
                    )
                    Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Height", style = UiType.body, modifier = Modifier.weight(1f))
                        Text("%.0f dp".format(towerHeightDp), style = UiType.footnote)
                    }
                    AppleSlider(
                        value = towerHeightDp,
                        onValueChange = { value -> app.updateTowerHeight(with(density) { value.dp.toPx() }) },
                        valueRange = heightRange,
                        onValueChangeFinished = app::finishTowerResize,
                        trackColor = UiInk.surfaceHigh,
                    )
                    Text(
                        "Unlock the layout to use the tower handles. Drag on touch, or press OK on a handle, use the arrows, then press OK to finish.",
                        style = UiType.footnote,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                if (!(app.towerColumnActive || app.tvLandscapeLayout)) Column(
                    Modifier.padding(top = 12.dp).clip(RoundedCornerShape(12.dp))
                        .background(UiInk.background).padding(vertical = 4.dp)
                ) {
                    PlayerSwitchRow("Lock the timing tower in place", app.towerLocked) { app.toggleTowerLock() }
                    if (!app.layoutMode.isF1Style && app.layoutMode != LayoutMode.TV)
                        PlayerSwitchRow("Keep feeds clear of the timing tower", app.towerReserve, app::chooseTowerReserve)
                }
                Text(
                    if (app.layoutMode.isF1Style || app.layoutMode == LayoutMode.TV)
                        "This preset reserves the timing tower area. Hide the tower to reclaim its space."
                    else "Turn on Keep feeds clear of the map as well to reserve space for both overlays. The video feeds then stay in their own main area.",
                    style = UiType.footnote,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                )
            }
            if (overlayTab == "Overtakes") OvertakeSettingsPanel(app)
            if (overlayTab == "Team radio") {
                Text("Team radio", style = UiType.headline)
                PlayerSwitchRow("Show team radio", app.radioOpen) { if (it != app.radioOpen) app.toggleRadio() }
                PlayerSwitchRow("Dock beside timing tower", app.radioDocked, app::chooseRadioDock)
                Text("On wide screens the radio has its own right-hand column. On portrait screens it sits below the feeds. Hide it to return the reserved space.", style = UiType.footnote)
                if (app.radioDocked) {
                    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Dock size", style = UiType.subhead, modifier = Modifier.weight(1f))
                        Text("%d%%".format((app.radioDockShare * 100).toInt()), style = UiType.footnote)
                    }
                    AppleSlider(value = app.radioDockShare, onValueChange = app::updateRadioDockShare,
                        valueRange = 0.16f..0.42f, trackColor = UiInk.surfaceHigh,
                        onValueChangeFinished = app::finishRadioDockResize)
                } else Text("Drag the header to move or the corner handle to resize. On TV, focus the resize handle and press OK, then use the arrows.", style = UiType.footnote)
                PlayerSwitchRow("Auto-scroll to new radio", app.radioAutoScroll, app::chooseRadioAutoScroll)
                Text("File transcription needs Android 13 or later and a compatible speech service. If the service ignores the file input, Android may open the microphone instead. The service may also process audio online. Enable only if you accept these limits. Radio playback works without transcription.", style = UiType.caption)
                if (app.radioTranscriptionAvailable) {
                    PlayerSwitchRow("Automatic transcription", app.radioTranscriptionEnabled, app::chooseRadioTranscription)
                    if (app.radioTranscriptionEnabled) {
                        Text("Automatically transcribes while the radio panel is open.", style = UiType.caption)
                        TextButton(onClick = app::retryTranscripts) { Text("Retry missing transcripts") }
                    }
                }
            }
        }
    }
}

/** Composition visibility receipt, never a physical display witness. */
@Composable
private fun PlanA22PresentationVisibility(role:String) {
    if(!DiagnosticLogs.recording)return
    DisposableEffect(role){
        val start=android.os.SystemClock.elapsedRealtime()
        PlanA22UiVisibility.enter(role,start)
        android.util.Log.i("PitwallPlanA22","UI_STATE_VISIBLE role=$role elapsedMs=$start")
        onDispose {
            val end=android.os.SystemClock.elapsedRealtime()
            PlanA22UiVisibility.leave(role,end)
            android.util.Log.i("PitwallPlanA22","UI_STATE_HIDDEN role=$role elapsedMs=$end durationMs=${end-start} scope=COMPOSITION_NOT_SCANOUT")
        }
    }
}

/** How long a feed waits on the stream before the ring shows: the quick skips that line feeds up stay unmarked. */
private const val BUFFERING_SHOW_MS = 600L

/** A thin spinning ring while [feed] waits on the stream for longer than a moment. */
@Composable
private fun BufferingRing(feed: FeedPlayer, modifier: Modifier, role:String,showAfterMs:Long=BUFFERING_SHOW_MS) {
    if (!feed.buffering) return
    var shown by remember(feed) { mutableStateOf(false) }
    val bufferingStarted = remember(feed) { android.os.SystemClock.elapsedRealtime() }
    LaunchedEffect(feed, showAfterMs) {
        delay((showAfterMs - (android.os.SystemClock.elapsedRealtime() - bufferingStarted)).coerceAtLeast(0L))
        shown = true
    }
    val alpha by animateFloatAsState(if (shown) 1f else 0f,
        tween(if (LocalReduceMotion.current) 0 else Motion.SCREEN_MS, easing = EaseOut),
        label = "buffering")
    if (alpha > 0f && shown) {
        PlanA22PresentationVisibility("BUFFERING_RING:$role")
        BakedLiveLayer(role)
        androidx.compose.material3.CircularProgressIndicator(
            modifier = modifier.size(36.dp).graphicsLayer { this.alpha = alpha },
            color = Ink.primary,
            // A faint dark track, so the ring still reads over a bright sky.
            trackColor = Color.Black.copy(alpha = 0.3f),
            strokeWidth = 2.5.dp,
        )
    }
}

private const val REMOTE_SCRUB_SETTLE_MS = 800L
private const val VOTE_PROMPT_MS = 60_000L
/** Below this width Chrome's vote sheet comes up from the bottom; at or above, in from the side. */
private val VOTE_SIDE_SHEET = 840.dp

/** Keep the exit animation mounted, then release the transition and its content
 * while the prompt, badge or editor is absent. */
@Composable
internal fun rememberOverlayTransition(visible: Boolean): MutableTransitionState<Boolean>? {
    val state = remember { MutableTransitionState(false) }
    state.targetState = visible
    return state.takeIf { visible || it.currentState || !it.isIdle }
}

/**
 * Something else has gone live while watching (the race after the pre-race show, the post-race
 * show after the race): a note offering to switch. It stays until it's answered or that goes off air.
 */
@Composable
private fun NextLivePrompt(app: AppState, modifier: Modifier) {
    val visibility = rememberOverlayTransition(app.nextLive != null && !app.inPip && !app.votePromptOpen) ?: return
    val durationMs = if (LocalReduceMotion.current) 0 else Motion.SCREEN_MS
    val fade = tween<Float>(durationMs, easing = EaseOut)
    val slide = tween<IntOffset>(durationMs, easing = EaseOut)
    // Clear of the playback controls while they're up.
    val lift by animateDpAsState(
        if (app.chromeVisible && !app.arranging) 110.dp else 0.dp,
        tween(durationMs, easing = EaseOut),
        label = "nextLift",
    )
    // Kept while it fades out.
    var shown by remember { mutableStateOf<CatalogItem?>(null) }
    app.nextLive?.let { shown = it }
    AnimatedVisibility(
        visibleState = visibility,
        modifier = modifier.padding(bottom = lift),
        enter = fadeIn(fade) + slideInVertically(slide) { it / 3 },
        exit = fadeOut(fade) + slideOutVertically(slide) { it / 3 },
    ) {
        val item = shown ?: return@AnimatedVisibility
        Column(
            Modifier
                .navigationBarsPadding()
                .padding(20.dp)
                .widthIn(max = 360.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surface)
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(20.dp)
        ) {
            Row {
                Column(Modifier.weight(1f)) {
                    Text("${item.title} is live", style = Type.headline)
                    Text(
                        "Switch to it now? It starts on the main broadcast.",
                        style = Type.subhead,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Glyph(Icons.Rounded.Close, "Not now", size = 20, modifier = Modifier.offset(12.dp, (-12).dp), onClick = app::declineNextLive)
            }
            Row(Modifier.padding(top = 16.dp)) {
                PrimaryButton("Switch", onClick = app::switchToNextLive)
            }
        }
    }
}

/**
 * Near the end of a live Grand Prix: a note in the corner offering F1's Driver of the Day vote.
 * Nothing stops for it, and it goes by itself after a minute if left alone.
 */
@Composable
private fun VotePrompt(app: AppState, modifier: Modifier) {
    // Keep the dismissal timer running while PiP temporarily hides this prompt.
    if (app.votePromptOpen) LaunchedEffect(Unit) {
        delay(VOTE_PROMPT_MS)
        app.dismissVotePrompt()
    }
    val visibility = rememberOverlayTransition(app.votePromptOpen && !app.inPip) ?: return
    val activity = androidx.activity.compose.LocalActivity.current ?: return
    val durationMs = if (LocalReduceMotion.current) 0 else Motion.SCREEN_MS
    val fade = tween<Float>(durationMs, easing = EaseOut)
    val slide = tween<IntOffset>(durationMs, easing = EaseOut)
    // Clear of the playback controls while they're up.
    val lift by animateDpAsState(
        if (app.chromeVisible && !app.arranging) 110.dp else 0.dp,
        tween(durationMs, easing = EaseOut),
        label = "voteLift",
    )
    AnimatedVisibility(
        visibleState = visibility,
        modifier = modifier.padding(bottom = lift),
        enter = fadeIn(fade) + slideInVertically(slide) { it / 3 },
        exit = fadeOut(fade) + slideOutVertically(slide) { it / 3 },
    ) {
        Column(
            Modifier
                .navigationBarsPadding()
                .padding(20.dp)
                .widthIn(max = 360.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surface)
                // A tap on the note itself shouldn't bring up the controls behind it.
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(20.dp)
        ) {
            Row {
                Column(Modifier.weight(1f)) {
                    Text("Driver of the Day", style = Type.headline)
                    Text(
                        "Cast your vote on F1's site. The race keeps playing beside it while you do.",
                        style = Type.subhead,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                // Into the card's corner: the glyph's touch area is wider than its mark.
                Glyph(Icons.Rounded.Close, "Not now", size = 20, modifier = Modifier.offset(12.dp, (-12).dp)) {
                    app.dismissVotePrompt()
                }
            }
            Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PrimaryButton("Vote") { app.vote(activity) }
                // Only the first time; after that it's in Settings.
                if (app.votePromptFirst) SecondaryButton("Disable this popup") { app.dismissVotePrompt(forGood = true) }
            }
        }
    }
}
