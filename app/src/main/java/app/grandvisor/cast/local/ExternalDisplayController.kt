package app.grandvisor.cast.local

import android.app.Presentation
import android.content.Context
import android.media.MediaRouter
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import app.grandvisor.*
import app.grandvisor.cast.CastTimingLayer
import app.grandvisor.cast.CastDriverSelectionPolicy
import app.grandvisor.cast.CastTimingPublisher
import app.grandvisor.cast.CastTimingReceiver
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.min
import kotlin.math.roundToInt

internal class ExternalPresentationOutput(
    val displayId: Int,
    val secure: Boolean,
    val protectedQualificationProfile: String? = null,
    private val protectedSupportCurrent: () -> Boolean = { false },
) {
    val video = ViewerOutput(presentationDisplayId = displayId)
    fun supportsProtectedEdits(): Boolean = secure && protectedSupportCurrent()
}

/** Public Android presentation route only. OEM Miracast negotiation remains with the OS. */
internal class ExternalDisplayController(private val activity: FragmentActivity, private val app: AppState) : AutoCloseable {
    private val router = activity.getSystemService(Context.MEDIA_ROUTER_SERVICE) as MediaRouter
    private var presentation: ExternalPlaybackPresentation? = null
    private var requestedDisplay = -1
    private var closed = false
    private var retirementUnverified = false
    private var checkJob: Job
    private val callback = object : MediaRouter.SimpleCallback() {
        override fun onRouteSelected(router: MediaRouter, type: Int, route: MediaRouter.RouteInfo) = update()
        override fun onRouteUnselected(router: MediaRouter, type: Int, route: MediaRouter.RouteInfo) = update()
        override fun onRoutePresentationDisplayChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = update()
    }
    init {
        app.stopExternalDisplay = ::stop
        router.addCallback(MediaRouter.ROUTE_TYPE_LIVE_VIDEO, callback)
        checkJob = activity.lifecycleScope.launch {
            snapshotFlow {
                val requested = app.externalDisplayRequested && app.tiles.isNotEmpty()
                requested to (requested && requiresProtectedExternalVideo(app))
            }.collectLatest { (requested, _) ->
                update()
                // Route callbacks handle idle devices; retain watchdog only
                // for an active/requested Presentation.
                while(requested) { delay(500);update() }
            }
        }
    }
    fun update() {
        if (closed) return
        val display = if (app.externalDisplayRequested && app.tiles.isNotEmpty())
            router.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO)?.presentationDisplay else null
        if (display == null || !display.isValid || display.displayId == activity.display?.displayId || display.displayId == Display.DEFAULT_DISPLAY) {
            if (presentation != null) stop()
            return
        }
        if (retirementUnverified) {
            app.reportExternalDisplayStatus("Previous wireless display could not be safely released. Restart GrandVisor before connecting again.")
            return
        }
        val protectedVideo = requiresProtectedExternalVideo(app)
        val existing = presentation
        if (existing != null && canRetainPresentation(existing.display.displayId, existing.protectedVideo,
                display.displayId, protectedVideo, display.flags) &&
            (!protectedVideo || existing.displayModeId == display.mode.modeId)) return
        // Same-display protection changes are actual presentation changes:
        // withdraw the old window before validating/installing the new one.
        if (existing != null && !dismiss()) return
        if (requestedDisplay != display.displayId) {
            requestedDisplay = display.displayId
            Log.i("PitwallMiracast", "EXTERNAL_DISPLAY id=${display.displayId} name=${display.name} size=${display.mode.physicalWidth}x${display.mode.physicalHeight} flags=${display.flags}")
        }
        if (protectedVideo && !supportsProtectedDisplay(display.flags)) {
            app.reportExternalDisplayStatus("This wireless display does not advertise protected video support. Use the signed-in GrandVisor TV receiver.")
            return
        }
        // The window can be opened without taking ownership of the programme.
        val modeId = display.mode.modeId
        val output = ExternalPresentationOutput(display.displayId, protectedVideo,
            if (protectedVideo) protectedProfile(display) else null) {
            display.isValid && display.mode.modeId == modeId && supportsProtectedDisplay(display.flags)
        }
        try {
            val next = ExternalPlaybackPresentation(activity, display, app, output)
            presentation = next
            next.setOnDismissListener { if (presentation === next) { presentation = null; app.setExternalDisplay(null) } }
            next.show()
            if (presentation !== next) return
            if (!next.isShowing || !display.isValid || protectedVideo != requiresProtectedExternalVideo(app) ||
                (protectedVideo && !supportsProtectedDisplay(display.flags)) ||
                !app.activateExternalDisplay(output, display.name)) {
                dismiss()
                return
            }
            if (!app.ownsExternalDisplay(output)) return
            app.reportExternalDisplayStatus(if (app.externalDisplayPreparing)
                "Preparing ${display.name}. The current cast keeps playing until the wireless picture is ready."
            else "Video moved to ${display.name}. This phone controls playback. Miracast encoding quality is negotiated by the devices.")
        } catch (error: RuntimeException) {
            if (!dismiss()) return
            app.reportExternalDisplayStatus("Android could not open a separate wireless display. Use normal screen mirroring or the GrandVisor TV receiver.")
            Log.w("PitwallMiracast", "PRESENTATION_REJECTED ${error.javaClass.simpleName}")
        }
    }
    private fun dismiss(): Boolean {
        val previous = presentation
        presentation = null
        app.setExternalDisplay(null)
        return try { previous?.dismiss(); true }
        catch (failure: RuntimeException) {
            retirementUnverified = true
            app.clearExternalDisplayRequest()
            app.reportExternalDisplayStatus("Previous wireless display could not be safely released. Restart GrandVisor before connecting again.")
            Log.w("PitwallMiracast", "PRESENTATION_RELEASE_FAILED ${failure.javaClass.simpleName}")
            false
        }
    }
    fun stop() { dismiss(); requestedDisplay = -1; app.clearExternalDisplayRequest() }
    override fun close() {
        closed = true; checkJob.cancel(); router.removeCallback(callback); stop(); app.stopExternalDisplay = {}
    }
    companion object {
        internal fun supportsProtectedDisplay(flags: Int) = flags and Display.FLAG_SECURE != 0 && flags and Display.FLAG_SUPPORTS_PROTECTED_BUFFERS != 0
        internal fun canRetainPresentation(ownedDisplay: Int, ownedProtected: Boolean,
                                           requestedDisplay: Int, requestedProtected: Boolean, flags: Int) =
            ownedDisplay == requestedDisplay && ownedProtected == requestedProtected &&
                (!requestedProtected || supportsProtectedDisplay(flags))
    }

    private fun protectedProfile(display: Display): String? {
        if (Build.VERSION.SDK_INT < 31) return null
        val product = display.deviceProductInfo ?: return null
        val manufacturer = product.manufacturerPnpId?.takeIf { it.isNotBlank() } ?: return null
        val id = product.productId?.takeIf { it.isNotBlank() } ?: return null
        val mode = display.mode
        if (!mode.refreshRate.isFinite() || mode.refreshRate <= 0f) return null
        return "$manufacturer/$id/${mode.physicalWidth}x${mode.physicalHeight}@${(mode.refreshRate * 1_000).roundToInt()}"
    }
}

private fun requiresProtectedExternalVideo(app: AppState) =
    app.tiles.any { it.feed.sourceStream.licenseUrl != null && !it.feed.usesSoftwareDrm }

internal class ExternalPlaybackPresentation(private val hostContext: Context, display: Display, private val app: AppState,
                                            private val output: ExternalPresentationOutput) : Presentation(hostContext, display) {
    val protectedVideo get() = output.secure
    val displayModeId = display.mode.modeId
    private val owner = PresentationOwner()
    private var retired by mutableStateOf(false)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (protectedVideo) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                AppTheme(app.settings.appearance, app.settings.style) {
                    // A source change can recompose before the route watchdog.
                    // Do not attach video to a window with an obsolete mode.
                    if (!retired && app.externalDisplayRequested && app.ownsExternalDisplay(output) &&
                        requiresProtectedExternalVideo(app) == protectedVideo &&
                        (!protectedVideo || ExternalDisplayController.supportsProtectedDisplay(this@ExternalPlaybackPresentation.display.flags)))
                        ExternalCanvas(hostContext, app, output.video)
                }
            }
        })
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = app.onRemoteKey(event) || super.onKeyDown(keyCode, event)
    override fun dismiss() {
        retired = true
        try { super.dismiss() }
        finally { owner.registry.currentState = Lifecycle.State.DESTROYED }
    }
}

/** The external window stays active when the phone opens system controls or turns its display off. */
private class PresentationOwner : LifecycleOwner, SavedStateRegistryOwner {
    val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
    init { saved.performAttach(); saved.performRestore(null); registry.currentState = Lifecycle.State.RESUMED }
}

@Composable
private fun ExternalCanvas(sourceContext: Context, app: AppState, video: ViewerOutput) {
    val metrics = sourceContext.resources.displayMetrics
    val sourceDensity = remember { Density(metrics.density, sourceContext.resources.configuration.fontScale) }
    val (width, height) = app.canvasSize
    BoxWithConstraints(Modifier.fillMaxSize().background(Ink.background), contentAlignment = Alignment.Center) {
        if (width > 0 && height > 0) {
            val ratio = width / height
            val fit = if (maxWidth / maxHeight > ratio) Modifier.fillMaxHeight().aspectRatio(ratio)
                else Modifier.fillMaxWidth().aspectRatio(ratio)
            Box(fit) {
                CompositionLocalProvider(LocalDensity provides sourceDensity) {
                    Layout(content = {
                        if (app.externalPresentationCanBindVideo()) PlaybackVideoCanvas(app, width, height, viewerOutput = video)
                        else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            androidx.compose.material3.Text("Preparing wireless playback", color = Ink.primary)
                        }
                    },
                        modifier = Modifier.fillMaxSize()) { children, constraints ->
                        val child = children.single().measure(Constraints.fixed(width.roundToInt().coerceAtLeast(1), height.roundToInt().coerceAtLeast(1)))
                        val scale = min(constraints.maxWidth / width, constraints.maxHeight / height)
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            child.placeWithLayer(0, 0) {
                                scaleX = scale; scaleY = scale
                                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
                            }
                        }
                    }
                }
                if (app.mapMode != MapMode.OFF || app.towerOpen || app.settings.activeOvertakeOptions.enabled) {
                    ExternalTimingOverlays(sourceContext, app, width, height)
                }
                if (!app.arranging) {
                    val belowOvertakes = if (app.settings.activeOvertakeOptions.enabled) 48.dp else 12.dp
                    OvertakeOverlay(app, Modifier.align(Alignment.TopCenter).padding(
                        top = belowOvertakes, start = 8.dp, end = 8.dp), presentationDirector = true)
                }
            }
        }
    }
}

@Composable
private fun ExternalTimingOverlays(sourceContext: Context, app: AppState, width: Float, height: Float) {
    val state = remember(sourceContext, app) { CastTimingReceiver() }
    val publisher = remember(sourceContext, app) { CastTimingPublisher(sourceContext, app) }
    LaunchedEffect(publisher) {
        try {
            while (true) {
                state.acceptLocal(publisher.localMessages("presentation"), "presentation")
                delay(100)
            }
        } finally { publisher.close() }
    }
    CastTimingLayer(state, width, height, { app.castFramePositionMs }, { number, action ->
        if (CastDriverSelectionPolicy.allowed(action, app.settings.mapDriverSelection, app.mapMode)) {
            if (action == CastDriverSelectionPolicy.PIT) app.pitDriver = if (app.pitDriver == number) null else number
            else app.showOnboard(number)
        }
    }, { _, _ -> }, nativeRequested = app.settings.nativeRustStitching,
        playbackReady = { app.externalDisplayActive && app.overtakePlaybackReady() })
}
