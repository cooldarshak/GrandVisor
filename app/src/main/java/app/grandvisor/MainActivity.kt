package app.grandvisor

import app.grandvisor.tiled.NativeFragmentLease
import app.grandvisor.tiled.ArchiveRetirementSteps
import app.grandvisor.cast.PitwallCastSheet
import app.grandvisor.cast.PitwallPairingDialog
import app.grandvisor.cast.PitwallAwaitingTvApprovalDialog
import app.grandvisor.cast.local.ExternalDisplayController
import app.grandvisor.cast.local.CastConnectionService
import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.graphics.drawable.Icon
import androidx.core.content.ContextCompat
import android.content.Intent
import android.graphics.Rect
import android.util.Rational
import android.view.LayoutInflater
import android.os.Bundle
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.fragment.app.FragmentActivity
import androidx.core.view.WindowCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {
    private lateinit var app: AppState
    private lateinit var playbackOwner: PlaybackLifetime.Owner
    private var externalDisplay: ExternalDisplayController? = null
    private var frameDiagnostics: WindowFrameDiagnostics? = null
    private var controllerStarted = false
    private var controllerCompositionRetired = true
    private var pipReceiverRegistered = false
    private val controllerJobs = mutableListOf<Job>()
    @Volatile private var optionalTrimGeneration = 0L
    private var mediaControls: ForegroundMediaControls? = null
    private var screenInteractive = true
    private fun displayInteractive(): Boolean = screenInteractive &&
        (getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive == true

    private fun ownsController(): Boolean = ::playbackOwner.isInitialized &&
        playbackOwner.ownsController(this)

    private fun canHandleLocalMedia(): Boolean = ownsController() && ForegroundMediaPolicy.eligible(
        controllerStarted, displayInteractive(), app.tiles.isNotEmpty(), app.retainForCast() ||
            app.externalDisplayActive || app.externalDisplayRequested)

    /** Activity-local collectors must not outlive their controller token. */
    private fun launchControllerJob(block: suspend CoroutineScope.() -> Unit) {
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY, block = block)
        if (!ownsController()) job.cancel()
        else { controllerJobs += job; job.start() }
    }

    private val login = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (ownsController() && it.resultCode == android.app.Activity.RESULT_OK) app.onLoginFinished()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DiagnosticLogs.startIfEnabled(applicationContext)
        CrashReports.install(applicationContext)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Opening the cache object alone leaves Coil's journal lazy. Open a
        // snapshot off Main so concurrent catalogue requests share the ready cache.
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                coil.Coil.imageLoader(applicationContext).diskCache
                    ?.openSnapshot("grandvisor-catalogue-cache-initialization")?.close()
            }
        }
        playbackOwner = PlaybackLifetime.attach(applicationContext, this, browserIdentity = {
            val userAgent = WebSettings.getDefaultUserAgent(this).replace("; wv", "")
            val chromeMajor = WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.') ?: "140"
            userAgent to chromeMajor
        },
            login = { login.launch(Intent(this, LoginActivity::class.java)) },
            secure = { window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0 },
            retireController = { retireLocalController(removeComposition = true) })
        app = playbackOwner.app
        if (!ownsController()) return
        screenInteractive = (getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive == true
        mediaControls = ForegroundMediaControls(this, ::canHandleLocalMedia, { app.playing }) { desired ->
            if (ownsController() && app.playing != desired) app.togglePlay()
        }
        launchControllerJob {
            androidx.compose.runtime.snapshotFlow {
                Triple(app.playing, app.tiles.isNotEmpty(), app.retainForCast() ||
                    app.externalDisplayActive || app.externalDisplayRequested)
            }.collect { mediaControls?.refresh() }
        }
        externalDisplay = ExternalDisplayController(this, app)
        mountController()
        // The process owner, not the hidden Activity window, owns active Cast.
        // Also observe a Cast route which finishes preparing after onStop.
        launchControllerJob {
            androidx.compose.runtime.snapshotFlow { app.castControllerOnly }.collect { controllerOnly ->
                if (ownsController() && controllerOnly && !controllerStarted) retireControllerComposition()
            }
        }
        // The fold's posture: half-open with the hinge running across the screen is laptop mode.
        launchControllerJob {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                androidx.window.layout.WindowInfoTracker.getOrCreate(this@MainActivity)
                    .windowLayoutInfo(this@MainActivity)
                    .collect { info ->
                        val fold = info.displayFeatures.filterIsInstance<androidx.window.layout.FoldingFeature>().firstOrNull {
                            it.state == androidx.window.layout.FoldingFeature.State.HALF_OPENED &&
                                it.orientation == androidx.window.layout.FoldingFeature.Orientation.HORIZONTAL
                        }
                        if (ownsController()) app.updatePosture(fold?.bounds?.let { it.top.toFloat() to it.bottom.toFloat() })
                    }
            }
        }
        // Coming back to the app checks at once, then about once a minute while it's on screen.
        launchControllerJob {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                while (ownsController()) {
                    app.refreshLive()
                    kotlinx.coroutines.delay(LIVE_CHECK_MS)
                }
            }
        }
        launchControllerJob {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                DiagnosticLogs.recordingState.collectLatest { active ->
                    if (!active || !ownsController()) return@collectLatest
                    val diagnostics = WindowFrameDiagnostics(window)
                    frameDiagnostics = diagnostics
                    try {
                        while (ownsController()) {
                            app.logPlaybackSample()
                            kotlinx.coroutines.delay(2_000)
                        }
                    } finally {
                        if (frameDiagnostics === diagnostics) {
                            diagnostics.close()
                            frameDiagnostics = null
                        }
                    }
                }
            }
        }
        if (!ownsController()) return
        addOnPictureInPictureModeChangedListener { if (ownsController()) app.setPip(it.isInPictureInPictureMode) }
        ContextCompat.registerReceiver(
            this, pipControls,
            IntentFilter().apply { listOf(PIP_BACK, PIP_PLAY, PIP_FORWARD, CastConnectionService.STOP_CONNECTION,
                Intent.ACTION_SCREEN_OFF, Intent.ACTION_SCREEN_ON).forEach(::addAction) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        pipReceiverRegistered = true
    }

    /** Here rather than on a composable: with nothing focused, Compose would never see the key. */
    // Override the public Activity key dispatcher to preserve unfocused TV DPAD
    // and media keys; AndroidX's superclass override is lint-marked library-only.
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (!ownsController()) return super.dispatchKeyEvent(event)
        if (app.isTv && DiagnosticLogs.recording) {
            val route = when {
                app.picker != null -> "picker"
                app.layoutSheetOpen && app.inlineTvLayout -> "layout"
                app.mapSheetOpen && app.inlineTvLayout -> "race-data"
                app.browsing -> "browse"
                else -> "player"
            }
            return app.tvNavigationTrace.dispatch(event, route) { deliverControllerKey(event) }
        }
        return deliverControllerKey(event)
    }

    @android.annotation.SuppressLint("RestrictedApi")
    private fun deliverControllerKey(event: android.view.KeyEvent): Boolean {
        if (mediaControls?.handleKey(event) == true) return true
        if (!displayInteractive() && ForegroundMediaPolicy.command(event.keyCode) != null &&
            app.tiles.isNotEmpty() && !app.retainForCast()) return true
        // A keyboard attached during a touch edit must reach Compose input-mode
        // handling without seeking or toggling the underlying player.
        if (app.picker != null || (app.layoutSheetOpen || app.mapSheetOpen) && app.inlineTvLayout)
            return super.dispatchKeyEvent(event)
        return app.onRemoteKey(event) || super.dispatchKeyEvent(event)
    }

    /** The pop-out window's buttons, which arrive as broadcasts from the system's window. */
    private val pipControls = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!ownsController()) return
            when (intent.action) {
                PIP_BACK -> app.skip(-10_000)
                PIP_PLAY -> if (displayInteractive() && controllerStarted) app.togglePlay()
                PIP_FORWARD -> app.skip(10_000)
                CastConnectionService.STOP_CONNECTION -> app.stopFullSceneCast()
                Intent.ACTION_SCREEN_OFF -> {
                    screenInteractive = false
                    mediaControls?.refresh()
                    app.pauseForBackground()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenInteractive = true
                    mediaControls?.refresh() // never resumes playback by itself
                }
            }
        }
    }

    /**
     * Stopped means nothing of the app is on screen: the pop-out keeps it started while it shows.
     * Dismissing the pop-out stops the app while it still reports picture-in-picture, which 0.13
     * to 0.26 read as "still showing" and kept playing. Now any stop pauses (and saves the spot).
     */
    private fun mountController() {
        if (!ownsController()) return
        controllerCompositionRetired = false
        setContent {
            val appearance = app.settings.style.resolve(app.settings.appearance)
            androidx.compose.runtime.DisposableEffect(window, appearance) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = appearance == AppAppearance.LIGHT
                    isAppearanceLightNavigationBars = appearance == AppAppearance.LIGHT
                }
                onDispose { }
            }
            AppTheme(appearance, app.settings.style) {
                PipSetup(app)
                Root(app)
            }
        }
    }

    private fun retireControllerComposition(force: Boolean = false) {
        if (controllerCompositionRetired || (!force && (!ownsController() || !app.castControllerOnly || app.inPip))) return
        controllerCompositionRetired = true
        val content = findViewById<android.view.ViewGroup>(android.R.id.content)
        (content?.getChildAt(0) as? androidx.compose.ui.platform.ComposeView)?.disposeComposition()
        // Detach the controller's window tree and remembered artwork/overlays.
        // Never touch the private baked presentation, player or Cast service.
        setContentView(android.widget.FrameLayout(this))
        android.util.Log.i("PitwallGraphics", if (force) "CONTROLLER_UI_SUPERSEDED" else "CAST_CONTROLLER_UI_RETIRED")
    }

    override fun onStart() {
        super.onStart()
        optionalTrimGeneration++ // Invalidate any deferred stop trim before a new owner can attach.
        if (!ownsController()) return
        controllerStarted = true
        screenInteractive = (getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive == true
        mediaControls?.refresh()
        playbackOwner.setControllerVisible(this, true)
        if (controllerCompositionRetired) mountController()
    }

    override fun onStop() {
        super.onStop()
        controllerStarted = false
        frameDiagnostics?.close(); frameDiagnostics = null
        if (!ownsController()) return
        mediaControls?.refresh()
        playbackOwner.setControllerVisible(this, false)
        if (!ownsController()) return
        app.pauseForBackground()
        retireControllerComposition()
        trimOptionalPlaybackMemory()
    }

    private fun trimOptionalPlaybackMemory(media3Only: Boolean = false) {
        // A hidden Activity is not a stopped Cast session. Keep its measured
        // producer horizon and warm native backing available to the process owner.
        if (!ownsController()) return
        if (!::app.isInitialized || app.retainForCast()) return
        val generation = ++optionalTrimGeneration
        val idle = app.tiles.isEmpty()
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (generation != optionalTrimGeneration) return@launch
            if (media3Only) Media3MemoryOwners.trimMedia3Pools() else Media3MemoryOwners.trimUnused()
            if (idle && generation == optionalTrimGeneration) NativeFragmentLease.trim()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val foregroundPressure = level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (::app.isInitialized && ownsController() && !app.retainForCast() &&
            (foregroundPressure || level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
            app.onPlaybackMemoryPressure()
        when {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> trimOptionalPlaybackMemory()
            foregroundPressure -> trimOptionalPlaybackMemory(media3Only = true)
        }
    }

    /** Back in front: anything that lay over the app (the vote sheet) has gone. */
    override fun onResume() {
        super.onResume()
        if (!ownsController()) return
        lifecycleScope.launch { PlanA23ReplayProbeReturn.notifyIfPending(this@MainActivity) }
        app.onResumed()
        if (!ownsController()) return
        if (!displayInteractive()) app.pauseForBackground()
        mediaControls?.refresh()
        externalDisplay?.update()
        if (ownsController()) playbackOwner.refreshCastSession()
    }

    /** Close each Activity-local resource exactly once. A replacement calls
     * this before creating a new ExternalDisplayController, whose close()
     * clears the AppState presentation callback. Stale onDestroy therefore
     * cannot clear the successor's route or media session. */
    private fun retireLocalController(removeComposition: Boolean) {
        controllerStarted = false
        optionalTrimGeneration++
        val jobs = controllerJobs.toList(); controllerJobs.clear()
        val diagnostics = frameDiagnostics; frameDiagnostics = null
        val display = externalDisplay; externalDisplay = null
        val controls = mediaControls; mediaControls = null
        val receiverRegistered = pipReceiverRegistered; pipReceiverRegistered = false
        val cleanup = ArchiveRetirementSteps()
        cleanup.run { jobs.forEach { it.cancel() } }
        cleanup.run { diagnostics?.close() }
        cleanup.run { display?.close() }
        cleanup.run { if (receiverRegistered) unregisterReceiver(pipControls) }
        cleanup.run { controls?.close() }
        cleanup.run { if (removeComposition) retireControllerComposition(force = true) }
        cleanup.finish()
    }

    override fun onDestroy() {
        val cleanup = ArchiveRetirementSteps()
        cleanup.run { retireLocalController(removeComposition = false) }
        cleanup.run { if (::playbackOwner.isInitialized) PlaybackLifetime.detach(playbackOwner, this) }
        cleanup.run { super.onDestroy() }
        cleanup.finish()
    }
}

/**
 * 16:9, growing out of the tile's place on screen (the source rect), with auto-enter on swipe
 * home while watching.
 */
internal data class PipHint(val autoEnter: Boolean, val playing: Boolean, val bounds: IntRect?) {
    enum class Update { IMMEDIATE, GEOMETRY, UNCHANGED }

    fun updateFrom(prior: PipHint?): Update = when {
        prior == null || prior.autoEnter != autoEnter || prior.playing != playing -> Update.IMMEDIATE
        prior.bounds != bounds -> Update.GEOMETRY
        else -> Update.UNCHANGED
    }
}

private fun pipParams(hint: PipHint, actions: List<RemoteAction>): PictureInPictureParams =
    PictureInPictureParams.Builder()
        .setAspectRatio(Rational(16, 9))
        .setActions(actions)
        .apply {
            hint.bounds?.let { setSourceRectHint(Rect(it.left, it.top, it.right, it.bottom)) }
            setAutoEnterEnabled(hint.autoEnter)
            setSeamlessResizeEnabled(false)
        }
        .build()

private const val LIVE_CHECK_MS = 60_000L
private const val PIP_BACK = "app.grandvisor.PIP_BACK"
private const val PIP_PLAY = "app.grandvisor.PIP_PLAY"
private const val PIP_FORWARD = "app.grandvisor.PIP_FORWARD"

/** A pop-out button: sends one of the actions above, to this app only. */
private fun pipAction(context: Context, icon: Int, title: String, action: String, code: Int) = RemoteAction(
    Icon.createWithResource(context, icon), title, title,
    PendingIntent.getBroadcast(context, code, Intent(action).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE),
)

/** Do not register three new PendingIntents on each camera edit or drag. The
 * actions belong to this Activity configuration and never outlive its scope. */
@Composable
private fun PipSetup(app: AppState) {
    val activity = androidx.activity.compose.LocalActivity.current ?: return
    LaunchedEffect(activity, app) {
        val back = pipAction(activity, R.drawable.ic_pip_back, "Back 10 seconds", PIP_BACK, 1)
        val forward = pipAction(activity, R.drawable.ic_pip_forward, "Forward 10 seconds", PIP_FORWARD, 3)
        val playingActions by lazy(LazyThreadSafetyMode.NONE) {
            listOf(back, pipAction(activity, R.drawable.ic_pip_pause, "Pause", PIP_PLAY, 2), forward)
        }
        val pausedActions by lazy(LazyThreadSafetyMode.NONE) {
            listOf(back, pipAction(activity, R.drawable.ic_pip_play, "Play", PIP_PLAY, 2), forward)
        }
        var applied: PipHint? = null
        snapshotFlow {
            val enabled = app.canPip
            val tile = if (enabled || app.inPip) app.pipTile() else null
            PipHint(enabled, app.playing, tile?.let {
                IntRect(it.x.toInt(), it.y.toInt(), (it.x + it.w).toInt(), (it.y + it.h).toInt())
            })
        }.collectLatest { hint ->
            // Set auto-enter and play/pause immediately. Collapse geometry-only
            // bursts to their final bounds, including height-only resizes.
            when (hint.updateFrom(applied)) {
                PipHint.Update.UNCHANGED -> return@collectLatest
                PipHint.Update.GEOMETRY -> kotlinx.coroutines.delay(80L)
                PipHint.Update.IMMEDIATE -> Unit
            }
            val actions = if (hint.playing) playingActions else pausedActions
            activity.setPictureInPictureParams(pipParams(hint, actions))
            applied = hint
        }
    }
}

/** Intercept Back only while the app owns a navigation action. At the signed-in
 * home root without playback, the platform dispatcher must handle Back on both
 * phone and TV. Dialogs/sheets retain their own higher-priority handlers. */
internal fun handlesRootBack(stackDepth: Int, hasTiles: Boolean, hasPicker: Boolean,
    hasTileMenu: Boolean, mapSheetOpen: Boolean): Boolean =
    stackDepth > 1 || hasTiles || hasPicker || hasTileMenu || mapSheetOpen

@Composable
internal fun Root(app: AppState) {
    val reducedMotion = LocalReduceMotion.current
    val watching = app.tiles.isNotEmpty() && !app.browsing
    val picker = if (app.inPip) null else app.picker
    val inlinePicker = picker != null && rememberInlinePicker(app, picker, watching)
    val handlesBack = handlesRootBack(app.backStack.size, app.tiles.isNotEmpty(),
        app.picker != null, app.tileMenu != null, app.mapSheetOpen)
    BackHandler(enabled = app.auth == AuthState.CHECKING) { app.cancelLogin() }
    BackHandler(enabled = app.auth == AuthState.SIGNED_IN && handlesBack) {
        when {
            app.tileMenu != null -> app.closeTileMenu()
            app.mapSheetOpen -> app.mapSheetOpen = false
            watching && app.picker == null && app.arranging -> app.toggleArranging()
            watching && app.picker == null && app.isTv && app.chromeVisible -> app.chromeVisible = false
            watching && app.picker == null -> app.requestViewerExit(CampaignExit.Source.BACK)
            else -> app.back()
        }
    }

    Box(Modifier.fillMaxSize().background(UiInk.background)) {
        when (app.auth) {
            AuthState.CHECKING -> LoginProgress(app)
            AuthState.SIGNED_OUT -> SignInScreen(app)
            AuthState.SIGNED_IN -> {
                AnimatedContent(
                    targetState = watching,
                    modifier = if (inlinePicker) Modifier.clearAndSetSemantics { } else Modifier,
                    transitionSpec = {
                        fadeIn(tween(if (reducedMotion) 0 else Motion.SCREEN_MS, easing = EaseOut)) togetherWith
                            fadeOut(tween(if (reducedMotion) 0 else Motion.FADE_MS))
                    },
                    label = "viewer",
                ) { showViewer ->
                    when {
                        showViewer -> ViewerScreen(app)
                        else -> Browse(app)
                    }
                }
            }
        }
        if (!app.inPip && app.tvCastingMenuOpen) TvCastingMenu(app)
        if (!app.inPip && app.castPickerOpen) PitwallCastSheet(app)
        if (!app.inPip) app.castPairingCode?.let { PitwallPairingDialog(it, app::confirmCastPairing) }
        if (!app.inPip) app.castAwaitingTvApprovalCode?.let { PitwallAwaitingTvApprovalDialog(it, app::stopFullSceneCast) }
        if (picker != null) FeedPickerSheet(app, picker, inlinePicker)
        // Offered while browsing, never over a stream being watched.
        if (!app.inPip && !watching) UpdatePrompt(app.updater)
        if (!app.inPip) PlanPrompt(app)
        if (!app.inPip && !watching) CrashPrompt(app)
    }
}

/**
 * Pages fade through rather than slide: the new one settles up from 98% as it fades in, over the
 * old one fading out, and going back reverses it. Artwork marked with sharedArt travels between
 * the two (a weekend card grows into the weekend page's artwork). One curve, EaseOut, throughout.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.browseContentFocus(content:FocusRequester, dock:FocusRequester, tv:Boolean) =
    focusRequester(content).focusProperties {
        exit = { direction ->
            if (direction == (if (tv) FocusDirection.Left else FocusDirection.Down)) dock else FocusRequester.Default
        }
    }.focusGroup()

@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun Browse(app: AppState) {
    PlanA31Terminal.Observe(app)
    val reducedMotion = LocalReduceMotion.current || app.isTv
    val contentFocus = remember { FocusRequester() }
    val dockFocus = remember { FocusRequester() }
    var dockFocused by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Row(
        Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (app.isTv) BrowseNavigation(app, contentFocus, dockFocus, { dockFocused = it },
            Modifier.padding(horizontal = 8.dp))
        Column(Modifier.weight(1f).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            SharedTransitionLayout(
                Modifier.weight(1f).fillMaxSize().clipToBounds()
                    .browseContentFocus(contentFocus,dockFocus,app.isTv),
            ) {
                AnimatedContent(
                    targetState = app.backStack.toList(),
                    transitionSpec = {
                        val forward = targetState.size >= initialState.size
                        val enter = tween<Float>(
                            if (reducedMotion) 0 else Motion.SCREEN_MS,
                            delayMillis = if (reducedMotion) 0 else 60, easing = EaseOut)
                        val exit = tween<Float>(if (reducedMotion) 0 else Motion.FADE_MS, easing = EaseOut)
                        if (forward) {
                            (fadeIn(enter) + scaleIn(enter, initialScale = 0.98f)) togetherWith fadeOut(exit)
                        } else {
                            fadeIn(enter) togetherWith (fadeOut(exit) + scaleOut(exit, targetScale = 0.98f))
                        }
                    },
                    contentKey = { it.size to it.last() },
                    label = "browse",
                ) { stack ->
                    CompositionLocalProvider(LocalSharedScope provides this@SharedTransitionLayout, LocalPageScope provides this) {
                        when (val screen = stack.last()) {
                            Screen.Home -> HomeScreen(app) { !dockFocused }
                            Screen.Search -> CatalogueSearchScreen(app)
                            is Screen.Weekend -> WeekendScreen(app, screen.weekend, screen.artKey)
                            Screen.Settings -> SettingsScreen(app)
                            Screen.Calendar -> CalendarScreen(app)
                            is Screen.Collection -> CollectionScreen(app, screen.pageId, screen.title)
                            Screen.Archive -> ArchiveScreen(app)
                        }
                    }
                }
            }
            if (!app.isTv) BrowseNavigation(app, contentFocus, dockFocus, { dockFocused = it },
                Modifier.padding(start = 12.dp, top = 6.dp, end = 12.dp, bottom = 12.dp))
        }
    }
}
