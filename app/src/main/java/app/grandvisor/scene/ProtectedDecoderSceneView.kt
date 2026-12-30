package app.grandvisor.scene

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Looper
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.SurfaceView
import android.view.SurfaceHolder
import android.view.Choreographer
import android.os.Trace
import androidx.media3.exoplayer.ExoPlayer

/**
 * One codec output texture, one visible output view. No per-window players/decoders and no encoder.
 * Logical windows sample regions of the already composed frame, with the usual layout/z order.
 * Protected buffers remain inside a protected EGL context and secure output SurfaceView.
 * No framebuffer readback, screenshot, decrypted samples or insecure output fallback exists.
 */
internal class ProtectedDecoderSceneView(context: Context, private val protectedOutput: Boolean = true,
                                         independentLatchEnabled: Boolean = true) : SurfaceView(context), SurfaceHolder.Callback {
    // Prioritize video surface latching above archive composition and Compose
    // overlay work; this is one GL output thread, never another video decoder.
    private val thread = HandlerThread(
        if (protectedOutput) "PitwallSecureScene" else "PitwallClearSurfaceScene",
        android.os.Process.THREAD_PRIORITY_DISPLAY
    ).apply { start() }
    private val gl = Handler(thread.looper)
    private var decoderIngress: SceneDecoderIngress? = null
    private var asyncInput: SceneAsyncTextureLatch? = null
    // A proven runtime fault retires the optional shared-context path once.
    // Rebind through the existing renderer with the same DRM protection.
    private var asyncLatchDisabled = !independentLatchEnabled
    private var lastAsyncSubmitted = 0L
    private var lastSyncSubmitted = 0L
    @Volatile private var latestAsyncLatchNs = 0L
    private var duplicateSignalsSkipped = 0L
    private var lastSubmittedScene: VideoScene? = null
    private var ingressNotifications = 0L
    private var ingressCoalesced = 0L
    private var ingressMaxWaitNs = 0L
    private var asyncFenceWaits = 0L
    private var asyncFenceMaxNs = 0L
    private var asyncFenceTotalNs = 0L
    private val displayHandler = Handler(Looper.getMainLooper())
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private var previousModeSignature: String? = null
    @Volatile private var selectedDisplayHz = 0f
    private val outputPower = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
    private var lastThermalReadMs = Long.MIN_VALUE
    private var cachedThermal = Int.MAX_VALUE

    /** GL-looper only; refresh at most once per second, never query Binder per frame. */
    private fun thermalForOutput(): Int {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastThermalReadMs == Long.MIN_VALUE || now < lastThermalReadMs ||
            now - lastThermalReadMs >= 1000L) {
            cachedThermal = runCatching { outputPower?.currentThermalStatus }
                .getOrNull() ?: Int.MAX_VALUE
            lastThermalReadMs = now
        }
        return app.grandvisor.VideoThermalBudget.effectiveStatus(cachedThermal)
    }
    private val modeListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (released) return
            if (rootView.display?.displayId == displayId) {
                val previousHz = selectedDisplayHz
                logDisplayMode("mode-changed")
                if (released) return
                val changedHz = kotlin.math.abs(selectedDisplayHz - previousHz) >= 0.5f
                if (changedHz) {
                    codecCorrelation?.resetPipelineHealth(attachedCodecSurface)
                }
                gl.post { if (!released) { if (changedHz) cadenceGate.reset(); frameRateOutput?.let(::updateFrameRateHint) } }
            }
        }
    }

    private fun logDisplayMode(reason: String) {
        val current = rootView.display ?: return
        val mode = current.mode
        selectedDisplayHz = current.refreshRate
        onDisplaySelected(current.displayId)
        val sourceFps = scene?.sourceFrameRate ?: 0.0
        val signature = "${current.displayId}:${mode.modeId}:${mode.refreshRate}:$selectedDisplayHz:$sourceFps:$playbackSpeed"
        if (signature == previousModeSignature) return
        previousModeSignature = signature
        val modes = current.supportedModes
        val available = modes.joinToString(",") {
            "${it.modeId}:${it.physicalWidth}x${it.physicalHeight}@${it.refreshRate}"
        }
        val active = SceneFrameRatePolicy.Mode(mode.modeId, mode.physicalWidth, mode.physicalHeight, mode.refreshRate)
        val actualOutputFps = SceneFrameRatePolicy.composedOutputHint(sourceFps, playbackSpeed,
            selectedDisplayHz, app.grandvisor.VideoThermalBudget.effectiveStatus(runCatching { outputPower?.currentThermalStatus }.getOrNull() ?: Int.MAX_VALUE),
            pipelineHealthy())
        val seamlessMatches = SceneFrameRatePolicy.matchingSeamlessModes(
            active, modes.map { SceneFrameRatePolicy.Mode(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) },
            actualOutputFps.toDouble(), 1f
        ).joinToString(",") { "${it.id}@${it.refreshHz}" }.ifBlank { "none" }
        Log.i("GrandVisorSingleDecoder", "SURFACE_SCENE_DISPLAY_MODE reason=$reason protected=$protectedOutput " +
            "displayId=${current.displayId} activeMode=${mode.modeId} activeHz=${mode.refreshRate} displayRefreshHz=$selectedDisplayHz " +
            "sourceFps=$sourceFps speed=$playbackSpeed " +
            "effectiveFps=${SceneFrameRatePolicy.hint(sourceFps, playbackSpeed)} " +
            "outputHintFps=${SceneFrameRatePolicy.composedOutputHint(sourceFps, playbackSpeed,
                selectedDisplayHz, app.grandvisor.VideoThermalBudget.effectiveStatus(runCatching { outputPower?.currentThermalStatus }.getOrNull() ?: Int.MAX_VALUE),
                 pipelineHealthy())} " +
            "integerRefreshMultiple=${SceneFrameRatePolicy.isIntegerRefreshMultiple(mode.refreshRate, actualOutputFps.toDouble(), 1f)} " +
            "supportedModes=$available sameResolutionIntegralModes=$seamlessMatches " +
            "modeSwitchIssuedByApp=false physicalPresentation=NOT_MEASURED")
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (released) return
        displayManager.registerDisplayListener(modeListener, displayHandler)
        logDisplayMode("attach")
    }

    override fun onDetachedFromWindow() {
        if (!released) displayManager.unregisterDisplayListener(modeListener)
        previousModeSignature = null
        onDisplaySelected(null)
        super.onDetachedFromWindow()
    }

    private var player: ExoPlayer? = null
    @Volatile private var playbackSpeed = 1f
    @Volatile private var scene: VideoScene? = null
    private var renderScene: VideoScene? = null
    @Volatile private var released = false
    @Volatile private var input: Surface? = null

    /** Detach codec producer before releasing its SurfaceTexture consumer. */
    private var attachedCodecPlayer: ExoPlayer? = null
    private var attachedCodecSurface: Surface? = null
    @Volatile private var inputGeneration = -1L

    /** The Media3 application looper owns attach/detach, never the GL looper. */
    private fun detachDecoderInput(reason: String) {
        val old = attachedCodecSurface ?: return
        val owner = attachedCodecPlayer ?: return
        attachedCodecSurface = null
        attachedCodecPlayer = null
        codecCorrelation?.atlasFence?.detach(old)
        codecCorrelation?.detach(old)
        // The player can finish release before this view receives its
        // surface callback. Retire local fences in either case. Only the
        // live player can accept a command to detach its decoder output.
        val playerReleased = owner.isReleased
        if (!playerReleased) owner.clearVideoSurface(old)
        Log.i("GrandVisorSingleDecoder", "SCENE_CODEC_INPUT_DETACH " +
            "renderer=SurfaceView protected=$protectedOutput reason=$reason surfaceId=${System.identityHashCode(old)} " +
            "inputEpoch=$inputGeneration outputEpoch=${surfaceLifetime.generation()} " +
            "owner=Media3 playerReleased=$playerReleased physicalQueueDepth=NOT_MEASURED")
    }

    private fun attachDecoderInput(surface: Surface, epoch: Long) {
        if (released || failed || input !== surface || inputGeneration != epoch ||
            !surfaceLifetime.matches(epoch) || !surface.isValid ||
            !outputReadiness.canAttachInput()) return
        val owner = player ?: return
        if (owner.isReleased || codecCorrelation?.terminal == true) return
        if (attachedCodecPlayer === owner && attachedCodecSurface === surface) return
        val generation = scene?.atlasGeneration ?: return
        if (generation != 0L && codecCorrelation?.atlasFence?.current(generation) != true) return
        detachDecoderInput("owner-or-surface-changed")
        if (codecCorrelation?.atlasFence?.attach(surface, generation) {
                if (!released) gl.post { guarded(epoch) { if (input === surface && !released) scheduleVideoFrame() } }
            } == false) return
        codecCorrelation?.attach(surface)
        try { owner.setVideoSurface(surface) } catch (failure: Throwable) {
            codecCorrelation?.atlasFence?.detach(surface)
            codecCorrelation?.detach(surface)
            throw failure
        }
        attachedCodecPlayer = owner
        attachedCodecSurface = surface
        Log.i("GrandVisorSingleDecoder", "SCENE_CODEC_INPUT_ATTACH " +
            "renderer=SurfaceView protected=$protectedOutput surfaceId=${System.identityHashCode(surface)} " +
            "inputEpoch=$epoch owner=Media3")
    }
    var onDisplaySelected: (Int?) -> Unit = {}
    var onFailure: (String) -> Unit = {}
    var onFirstFrame: () -> Unit = {}
    var onSceneSubmitted: (VideoScene) -> Unit = {}
    // Optional instrumentation observer, only invoked for a newly submitted clear video image.
    @Volatile internal var onClearVideoSubmittedForTest: (() -> Unit)? = null
    // Diagnostic-only latch timestamp; never observes protected media or pixels.
    @Volatile internal var onClearVideoLatchedForTest: ((Long) -> Unit)? = null
    // Optional clear proof observer. These are GL outcomes, not screen scanout.
    @Volatile internal var onClearVideoPresentedForTest: ((Long,Long)->Unit)?=null
    @Volatile internal var onClearVideoFlowForTest: ((HudVideoOutcome,Long,Float)->Unit)?=null
    var onOutputLost: () -> Unit = {}
    private val outputReadiness = SceneOutputReadiness()
    // Surface lifetime is not the same as encoded-atlas generation. A quality
    // change must not discard an otherwise valid pending codec attachment.
    private val surfaceLifetime = SceneSurfaceLifetime()
    private val graphicsOwnerId = SceneGraphicsOwners.process.newId()
    @Volatile private var retirementProof: ((String) -> Unit)? = null
    internal fun installClearRetirementProof(observer: (String) -> Unit) {
        check(app.grandvisor.BuildConfig.DEBUG && !protectedOutput && !released)
        retirementProof = observer
    }
    private var graphicsLifetime = -1L
    private var graphicsAtlasWidth = 0
    private var graphicsAtlasHeight = 0

    // GL-thread only. A different picture mapping can invalidate frame
    // readiness without changing the decoder texture's requested dimensions.
    // A newly created texture starts at zero; failed requests never commit.
    private fun applyDecoderBufferSize(owner: SurfaceTexture, width: Int, height: Int) {
        if (decoderTexture !== owner || !DecoderBufferSizePolicy.needsRequest(
                graphicsAtlasWidth, graphicsAtlasHeight, width, height)) return
        // A failed platform call may leave acceptance unknown. Never skip a
        // subsequent request based on the formerly accepted size in that case.
        graphicsAtlasWidth = 0
        graphicsAtlasHeight = 0
        owner.setDefaultBufferSize(width, height)
        graphicsAtlasWidth = width
        graphicsAtlasHeight = height
    }
    private var firstFrameReported = false
    // GL-owned epoch; never read the latest UI generation after an in-flight swap.
    private var renderEpoch = -1L
    var onOutputSize: (Int, Int) -> Unit = { _, _ -> }
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var displayLease: DisplayLeaseRegistry.Lease<EGLDisplay>? = null
    private var contextGl: EGLContext = EGL14.EGL_NO_CONTEXT
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var clearPresentation: app.grandvisor.HudPresentationProbe? = null
    private var presentationAttempted = false
    private var presentationSequence = 0L
    private var lastQualifiedPresentationGeneration = Long.MIN_VALUE
    private var presentationPollScheduled = false
    private val presentationPoll = object : Runnable {
        override fun run() {
            presentationPollScheduled = false
            val probe = clearPresentation ?: return
            if (released || failed || !probe.hasPending()) return
            surfaceLifetime.withOutput(graphicsLifetime) {
                if (frameRateOutput?.isValid == true && window != EGL14.EGL_NO_SURFACE &&
                    EGL14.eglMakeCurrent(display, window, window, contextGl)) {
                    probe.poll()
                    schedulePresentationPoll()
                }
            }
        }
    }
    private fun schedulePresentationPoll() {
        if (presentationPollScheduled || clearPresentation?.hasPending() != true) return
        presentationPollScheduled = gl.postDelayed(presentationPoll, 32L)
    }
    private var lastSyncLatchNs = 0L
    private var decoderTexture: SurfaceTexture? = null
    private var texture = 0
    private var program = 0
    private var imageUniform = -1
    private var textureMatrixUniform = -1
    private var positionAttribute = -1
    private var texcoordAttribute = -1
    private var hasFrame = false
    // GL-owned notification cutoff for the single-context fallback.
    // It suppresses presentation, never producer drainage.
    private var syncDiscardedAtNs=Long.MIN_VALUE
    private var outputWidth = 0
    private var outputHeight = 0
    private val transform = FloatArray(16)
    private val videoShader = SceneVideoShaderState()
    private var cachedModel: VideoScene? = null
    // Shared by clear archive, authorized Widevine and the TV Cast receiver.
    // Reuses small native vertex buffers during dragging and layout transitions.
    private val quadBuffers = SceneQuadBufferCache()
    private val triangleBatch = SceneTriangleBatch()
    private var trianglesAvailable = false
    private var cachedQuads: List<Pair<java.nio.FloatBuffer, java.nio.FloatBuffer>> = emptyList()
    @Volatile private var failed = false
    private var rendered = 0L
    private var lastLogNs = 0L
    private var lastPlanJStageCaptureId:String?=null
    private var lastPipelineWindowRevision = -1L
    private fun pipelineHealthy(): Boolean =
        codecCorrelation?.allowsAcceleratedOutput(System.nanoTime()) == true
    // A one-second GL-looper scheduling probe distinguishes a delayed callback
    // from a fast GPU swap. It samples once per second, never once per frame.
    private var nextGlProbeExpectedNs = 0L
    private val glQueueProbe = object : Runnable {
        override fun run() {
            if (released) return
            val now = System.nanoTime()
            if (nextGlProbeExpectedNs != 0L)
                pacing.onGlQueueProbe((now - nextGlProbeExpectedNs).coerceAtLeast(0L))
            frameRateOutput?.let(::updateFrameRateHint)
            nextGlProbeExpectedNs = now + 1_000_000_000L
            gl.postDelayed(this, 1_000L)
        }
    }

    private var appliedFrameRateHint = Float.NaN
    // Holder owns this Surface. Only the GL looper owns its vote/cache.
    private var frameRateOutput: Surface? = null
    private var lastPresentedAtNs = 0L
    private var lastSourceTimestampNs = 0L
    // Share the same camera-driven, 50fps-aware scheduling and frame metrics
    // as the clear HEVC archive; the independent SurfaceView remains distinct.
    private val pickerOutput = PickerPreviewOutput()
    private var pickerConfig: EGLConfig? = null
    @Volatile private var codecCorrelation: SceneCodecTimestampCorrelation? = null
    internal var retainAuthorizedReplayInput = false
    private val frameDemand = SceneFrameDemand()
    private var latchContended=false
    private val cadenceGate = SceneFrameCadenceGate()
    private val pacing = SceneFramePacing()
    private var displayClock: Choreographer? = null
    private val displayFrame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) = guarded {
            val callbackStartNs = System.nanoTime()
            val refreshHz = selectedDisplayHz
            if (!frameDemand.hasExplicitDraw() && frameDemand.hasPendingVideo() && cadenceGate.shouldDefer(
                frameTimeNanos, scene?.sourceFrameRate ?: 0.0, refreshHz,
                playbackSpeed, thermalForOutput(), pipelineHealthy(),
                pendingAgeNs = frameDemand.pendingAgeNs(callbackStartNs),
                coalescedPending = frameDemand.hasCoalescedPendingVideo())) {
                pacing.onPacingDeferred()
                if(!protectedOutput)onClearVideoFlowForTest?.invoke(HudVideoOutcome.INTENTIONAL_DEFER,callbackStartNs,refreshHz)
                displayClock?.postFrameCallback(this)
                return@guarded
            }
            val explicitDraw = frameDemand.hasExplicitDraw()
            val hasNewVideo = frameDemand.beginFrame()
            if (!explicitDraw && (if (asyncInput != null) latestAsyncLatchNs <= lastAsyncSubmitted
                    else lastSyncLatchNs > 0L && lastSyncLatchNs <= lastSyncSubmitted)) {
                duplicateSignalsSkipped++
                frameDemand.onDrawCompleted()
                return@guarded
            }
            latchContended=false
            val measurement = draw()
            if (measurement != null) {
                frameDemand.onDrawCompleted()
                val submittedNewVideo = measurement.newAsyncVideo ?: hasNewVideo
                if (submittedNewVideo) {
                    cadenceGate.onVideoDraw(frameTimeNanos)
                    if (!protectedOutput && measurement.submittedVideo) onClearVideoSubmittedForTest?.invoke()
                }
                if(!protectedOutput)onClearVideoFlowForTest?.invoke(
                    when{
                        !measurement.submittedVideo->HudVideoOutcome.NO_IMAGE_SWAP
                        submittedNewVideo->HudVideoOutcome.FRESH
                        hasNewVideo->HudVideoOutcome.REPEAT_PENDING
                        else->HudVideoOutcome.REPEAT_LAYOUT
                    },System.nanoTime(),refreshHz)
                pacing.onDisplayFrame(frameTimeNanos, measurement.swapNs,
                    submittedNewVideo, measurement.drawNs, callbackStartNs)
            } else {
                frameDemand.onDrawUnavailable(hasNewVideo)
                pacing.onDrawUnavailable()
                if(latchContended&&frameDemand.retryLatchContention())displayClock?.postFrameCallback(this)
                if(!protectedOutput)onClearVideoFlowForTest?.invoke(HudVideoOutcome.DRAW_UNAVAILABLE,System.nanoTime(),refreshHz)
            }
        }
    }
    private fun scheduleVideoFrame(newVideo: Boolean = false) {
        val schedule = if (newVideo) frameDemand.videoArrived(System.nanoTime()) else frameDemand.requestDraw()
        if (schedule) {
            val clock = displayClock ?: Choreographer.getInstance().also { displayClock = it }
            clock.postFrameCallback(displayFrame)
        }
    }
    private var intervalPresented = 0L
    private var intervalLongGaps = 0L
    private var intervalSwapsOver18ms = 0L
    private var intervalLongestGapMs = 0L
    private var intervalLongestSwapMs = 0L
    private var intervalSourceTimestampRegressions = 0L

    init {
        if (protectedOutput) setSecure(true)
        holder.addCallback(this)
        gl.post(glQueueProbe)
    }

    fun bind(nextPlayer: ExoPlayer, nextScene: VideoScene,
             speed: Float = 1f, correlation: SceneCodecTimestampCorrelation? = null) {
        if (released) return
        // Retire the previous player before changing its correlation owner.
        if (player != null && player !== nextPlayer) detachDecoderInput("player-replaced")
        if (codecCorrelation !== correlation) {
            attachedCodecSurface?.let { codecCorrelation?.atlasFence?.detach(it); codecCorrelation?.detach(it) }
            codecCorrelation = correlation
            attachedCodecSurface?.let {
                correlation?.atlasFence?.attach(it, nextScene.atlasGeneration)
                correlation?.attach(it)
            }
        }
        check(scene?.let { it.atlasGeneration == nextScene.atlasGeneration } != false) {
            "Installed atlas generation requires a new scene input owner"
        }
        val changed = scene != nextScene
        val firstBinding = scene == null
        val continuingInput = (!protectedOutput || retainAuthorizedReplayInput) &&
            codecCorrelation?.atlasFence?.continuesInput(scene, nextScene) == true
        val retainedResize = continuingInput && scene?.let {
            it.atlasWidth != nextScene.atlasWidth || it.atlasHeight != nextScene.atlasHeight
        } == true
        val atlasChanged = !continuingInput && scene?.let { !it.sameEncodedAtlasAs(nextScene) || it.atlasGeneration != nextScene.atlasGeneration } == true
        val playerChanged = player != null && player !== nextPlayer
        // The Android surface may already exist before the first player
        // and encoded atlas are known. Its provisional buffer geometry is
        // not a prepared consumer for that first producer either.
        val bindingChanged = firstBinding || atlasChanged || playerChanged
        val invalidatedEpoch = if (bindingChanged) {
            codecCorrelation?.reset(attachedCodecSurface)
            // Layout-only window changes can reuse the already latched atlas;
            // only a different coded picture must await a fresh decoder frame.
            val epoch = outputReadiness.invalidate()
            onOutputLost()
            epoch
        } else null
        val normalizedSpeed = speed.takeIf { it.isFinite() && it > 0f } ?: 1f
        val speedChanged = playbackSpeed != normalizedSpeed
        if (speedChanged) {
            codecCorrelation?.resetPipelineHealth(attachedCodecSurface)
        }
        playbackSpeed = normalizedSpeed
        scene = nextScene
        logDisplayMode("bind")
        if (released) return
        if (player !== nextPlayer) {
            detachDecoderInput("player-replaced")
            player = nextPlayer
            // A replacement must not produce its first (possibly only paused)
            // image until GL has installed the new atlas epoch and cutoff.
            if (invalidatedEpoch == null) input?.let { attachDecoderInput(it, inputGeneration) }
        }
        if (changed || speedChanged || bindingChanged) {
            val lifetime = surfaceLifetime.generation()
            val bindingEpoch = outputReadiness.generation()
            gl.post { guarded(lifetime) {
                if (!outputReadiness.matches(bindingEpoch)) return@guarded
                if (renderScene != nextScene) lastSubmittedScene = null
                renderScene = nextScene
                if (invalidatedEpoch != null) {
                    renderEpoch = invalidatedEpoch
                    cadenceGate.reset()
                    // New encoded atlas or crop mapping cannot reuse old input pixels.
                    hasFrame = false
                    syncDiscardedAtNs=System.nanoTime()
                    asyncInput?.discard()
                    lastAsyncSubmitted = 0L
                    lastSyncLatchNs = 0L
                    lastSyncSubmitted = 0L
                    latestAsyncLatchNs = 0L
                    lastQualifiedPresentationGeneration = Long.MIN_VALUE
                    frameDemand.discardPendingVideo()
                    firstFrameReported = false
                }
                if (speedChanged) cadenceGate.reset()
                if (bindingChanged || retainedResize) {
                    decoderTexture?.let {
                        applyDecoderBufferSize(it, nextScene.atlasWidth, nextScene.atlasHeight)
                    }
                }
                if (invalidatedEpoch != null && outputReadiness.prepareInput(bindingEpoch)) {
                    // Attach on Media3's application looper, after the consumer
                    // invalidation. A newer bind/surface cancels this admission.
                    post {
                        if (outputReadiness.matches(bindingEpoch))
                            input?.let { attachDecoderInput(it, inputGeneration) }
                    }
                }
                recordGraphicsOwner()
                frameRateOutput?.let(::updateFrameRateHint)
                scheduleVideoFrame()
            } }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (released) return
        detachDecoderInput("output-replaced")
        val lifetime = surfaceLifetime.advance()
        val readinessEpoch = outputReadiness.invalidate()
        onOutputLost()
        if (released) return
        val surface = holder.surface
        gl.post {
            // Android can destroy and recreate a surface before this callback
            // reaches the GL looper. Never initialize an old or invalid output.
            if (!released && surfaceLifetime.matches(lifetime) && surface.isValid) {
                failed = false // Only a genuinely new valid EGL surface can recover output.
                guarded(lifetime) {
                    destroy()
                    surfaceLifetime.withOutput(lifetime) {
                        if (surface.isValid && !released) {
                            initialize(surface, readinessEpoch, lifetime)
                            scheduleVideoFrame()
                        }
                    }
                }
            }
        }
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (released || this.holder !== holder || !holder.surface.isValid || width <= 0 || height <= 0) return
        val lifetime = surfaceLifetime.generation()
        outputWidth = width; outputHeight = height; onOutputSize(width, height)
        if (!released) gl.post { guarded(lifetime) { recordGraphicsOwner(); scheduleVideoFrame() } }
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (released) return
        surfaceLifetime.advance()
        outputReadiness.invalidate()
        // SurfaceHolder's Surface is only valid until this callback returns.
        // Drain the in-flight native EGL call before Android destroys it;
        // decoder/arena/GL-context retirement stays queued off the UI thread.
        surfaceLifetime.drainOutputAccess()
        onOutputLost()
        if (!released) detachOutput(terminal = false)
    }
    private fun detachOutput(terminal: Boolean) {
        // The caller has invalidated the output and drained native access.
        // Clear Media3 on its looper; never wait here for full GL teardown.
        SceneGraphicsOwners.process.beginRetirement(graphicsOwnerId)
        try {
            detachDecoderInput("output-detached")
        } finally {
            // Ingress can still post while destroy waits behind an EGL call.
            // Quit only after GL has removed listeners and closed both latch paths.
            if (!postSceneRetirement(terminal, gl::post, ::destroy) { thread.quitSafely() }) {
                if (SceneGraphicsOwners.process.snapshot().containsKey(graphicsOwnerId))
                    SceneGraphicsOwners.process.retirementFailure()
                Log.w("GrandVisorSingleDecoder", "SECURE_EGL_RELEASE_QUEUE_CLOSED")
            }
        }
    }
    fun release() {
        if (released) return
        released = true
        onDisplaySelected(null)
        surfaceLifetime.advance()
        outputReadiness.invalidate()
        surfaceLifetime.drainOutputAccess()
        holder.removeCallback(this)
        displayManager.unregisterDisplayListener(modeListener)
        gl.removeCallbacks(glQueueProbe)
        try {
            detachOutput(terminal = true)
        } finally {
            codecCorrelation = null
            scene = null
            onDisplaySelected = {}
            onFailure = {}
            onFirstFrame = {}
            onSceneSubmitted = {}
            onClearVideoSubmittedForTest = null
            onClearVideoLatchedForTest = null
            onClearVideoFlowForTest = null
            onClearVideoPresentedForTest = null
            onOutputLost = {}
            onOutputSize = { _, _ -> }
            player = null
        }
    }

    private fun initialize(output: Surface, readinessEpoch: Long, lifetime: Long) {
        check(SceneGraphicsOwners.process.snapshot().values.none { it.backend == "LATCH_RETIRING" }) {
            "Previous decoder texture is awaiting GPU retirement; retry playback after it drains"
        }
        graphicsLifetime = lifetime
        renderEpoch = readinessEpoch
        renderScene = scene
        frameRateOutput = output
        val acquired = SceneEglDisplays.acquire()
        displayLease = acquired
        display = acquired.display
        if (protectedOutput) check(EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS)
            ?.split(' ')?.contains("EGL_EXT_protected_content") == true) {
            "This device does not support protected GPU layout rendering at its active Widevine level"
        }
        val selected = checkNotNull(SceneColorOnlyEgl.choose(display,
            intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE), "surface-protected=$protectedOutput")) {
            "No GLES2 configuration"
        }
        pickerConfig = selected.takeUnless { protectedOutput }
        val eglContextAttributes = if (protectedOutput) intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, 0x32C0, EGL14.EGL_TRUE,
            EGL14.EGL_NONE
        ) else intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val eglSurfaceAttributes = if (protectedOutput) intArrayOf(
            0x32C0, EGL14.EGL_TRUE, EGL14.EGL_NONE
        ) else intArrayOf(EGL14.EGL_NONE)
        contextGl = EGL14.eglCreateContext(display, selected, EGL14.EGL_NO_CONTEXT,
            eglContextAttributes, 0)
        window = EGL14.eglCreateWindowSurface(display, selected, output,
            eglSurfaceAttributes, 0)
        check(EGL14.eglMakeCurrent(display, window, window, contextGl)) {
            "Unable to bind scene output"
        }
        SceneColorOnlyEgl.discardAfterSwap(display, window, "surface-protected=$protectedOutput")
        if (protectedOutput) check(GLES20.glGetString(GLES20.GL_EXTENSIONS)
            ?.split(' ')?.contains("GL_EXT_protected_textures") == true) {
            "Protected texture sampling is unavailable; no insecure output fallback is permitted"
        }
        // Both protected and clear scenes already present on Choreographer's
        // display callback. Ask EGL not to block this same decoder-latch thread
        // on a second swap interval. Unsupported OEM implementations retain
        // their default pacing without bypassing secure output.
        val nonBlockingSwapAccepted = EGL14.eglSwapInterval(display, 0)
        Log.i("GrandVisorSingleDecoder", "SURFACE_SCENE_SWAP_INTERVAL requested=0 " +
            "accepted=$nonBlockingSwapAccepted protected=$protectedOutput pacing=CHOREOGRAPHER")
        // SurfaceView has a SurfaceFlinger layer independent of the app's HWUI
        // RenderThread. Compose tower/map jank must never stall video presentation.
        // EGL swaps are paced by the native surface instead of a second
        // Choreographer+TextureView pass through the app window.
        // A 50fps source played at 1.5x delivers 75fps. Do not retain a stale
        // 50Hz Surface hint while the playback rate has changed.
        updateFrameRateHint(output)
        Log.i("GrandVisorSingleDecoder", "SURFACE_SCENE_EGL_READY protected=$protectedOutput " +
            "outputLayer=SurfaceView compositor=SurfaceFlinger layoutFramesIndependentOfHWUI=true")
        fun shader(type: Int, code: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, code); GLES20.glCompileShader(id)
            val compiled = IntArray(1); GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, compiled, 0)
            check(compiled[0] != 0) { "Scene shader compilation failed" }; return id
        }
        // Matching varying precision is required by some GLES2 linkers. Prefer highp so a
        // wide atlas retains its half-texel camera boundary at 4K; GLES2 may lack fragment highp.
        val precisionBits = IntArray(1)
        GLES20.glGetShaderPrecisionFormat(GLES20.GL_FRAGMENT_SHADER, GLES20.GL_HIGH_FLOAT, IntArray(2), 0, precisionBits, 0)
        val precision = if (precisionBits[0] > 0) "highp" else "mediump"
        val vertex = shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 p; attribute vec2 uv; uniform mat4 st; varying $precision vec2 t; void main(){gl_Position=vec4(p,0.,1.);t=(st*vec4(uv,0.,1.)).xy;}")
        val fragment = shader(GLES20.GL_FRAGMENT_SHADER, "#extension GL_OES_EGL_image_external : require\nprecision $precision float; uniform samplerExternalOES image; varying $precision vec2 t; void main(){gl_FragColor=texture2D(image,t);}")
        program = GLES20.glCreateProgram(); GLES20.glAttachShader(program, vertex); GLES20.glAttachShader(program, fragment); GLES20.glLinkProgram(program)
        val linked = IntArray(1); GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { "Scene shader link failed" }
        GLES20.glDeleteShader(vertex); GLES20.glDeleteShader(fragment)
        imageUniform = GLES20.glGetUniformLocation(program, "image")
        textureMatrixUniform = GLES20.glGetUniformLocation(program, "st")
        positionAttribute = GLES20.glGetAttribLocation(program, "p")
        texcoordAttribute = GLES20.glGetAttribLocation(program, "uv")
        videoShader.reset()
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        val textures = IntArray(1); GLES20.glGenTextures(1, textures, 0); texture = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val independent = if (asyncLatchDisabled) null else try {
            SceneAsyncTextureLatch.tryCreate(display, selected, contextGl, texture, protectedOutput, gl)
        } catch (error: SceneAsyncTextureLatch.BootstrapFault) {
            // The quarantined worker retains the shared image and display.
            // Context destruction, not explicit texture deletion, reclaims it.
            texture = 0
            throw error
        } catch (error: Exception) {
            Log.w("PitwallGraphics", "Independent latch admission failed; retaining original renderer", error)
            null
        } catch (error: LinkageError) {
            Log.w("PitwallGraphics", "Independent latch API unavailable; retaining original renderer", error)
            null
        }
        Log.i("PitwallGraphics", "SCENE_LATCH_POLICY independent=${independent != null} disabled=$asyncLatchDisabled vendorBytes=NOT_MEASURED")
        asyncInput = independent
        val frames = independent?.frames ?: SurfaceTexture(texture)
        decoderTexture = frames
        graphicsAtlasWidth = 0
        graphicsAtlasHeight = 0
        scene?.let { applyDecoderBufferSize(frames, it.atlasWidth, it.atlasHeight) }
        if (independent != null) {
            independent.start(report = { event ->
                if (!released && surfaceLifetime.matches(lifetime)) {
                    pacing.onTextureLatched(event.latchedNs, event.latchedNs - event.startedNs,
                        event.timestampNs, callbackArrivalNs = event.lastNs)
                    codecCorrelation?.onTextureLatched(input, event.timestampNs, event.latchedNs)
                    latestAsyncLatchNs = event.latchedNs
                    if (!protectedOutput) onClearVideoLatchedForTest?.invoke(event.timestampNs)
                }
            }, signal = { guarded(lifetime) {
                if (asyncInput === independent && decoderTexture === frames) {
                    drainAsyncStats()
                    hasFrame = true
                    if (latestAsyncLatchNs > lastAsyncSubmitted) scheduleVideoFrame(newVideo = true)
                    else duplicateSignalsSkipped++
                }
            } }, failure = { error -> guarded(lifetime) { throw error } })
        } else {
        val ingress = SceneDecoderIngress(gl) { count, firstNs, lastNs ->
            guarded(lifetime) {
                surfaceLifetime.withOutput(lifetime) {
                if (decoderTexture === frames && !released && frameRateOutput?.isValid == true) {
                    val callbackStartedNs = System.nanoTime()
                    ingressNotifications += count
                    ingressCoalesced += count - 1L
                    ingressMaxWaitNs = maxOf(ingressMaxWaitNs, (callbackStartedNs - firstNs).coerceAtLeast(0L))
                    // Texture latching and drawing use the SAME protected EGL context.
                    // EGL may be unbound after surface/encoder handoffs; never assume
                    // that the previous draw left it current on this GL looper.
                    val bindStartedNs = System.nanoTime()
                    check(window != EGL14.EGL_NO_SURFACE &&
                        EGL14.eglMakeCurrent(display, window, window, contextGl)) {
                        "Protected scene GL context unavailable for decoder latch"
                    }
                    val bindNs = System.nanoTime() - bindStartedNs
                    val latchStartNs = System.nanoTime()
                    Trace.beginSection("PitwallProtectedSceneLatch")
                    try { frames.updateTexImage() } finally { Trace.endSection() }
                    // Release the queued producer image even when its
                    // notification belongs to an obsolete atlas. Do not
                    // report it as a frame from the current mapping.
                    if(lastNs<=syncDiscardedAtNs)return@withOutput
                    val latchedAtNs = System.nanoTime()
                    val timestamp = frames.timestamp
                    pacing.onTextureLatched(latchedAtNs, latchedAtNs - latchStartNs,
                        timestamp, eglBindNs = bindNs, callbackArrivalNs = lastNs)
                    lastSyncLatchNs = latchedAtNs
                    codecCorrelation?.onTextureLatched(input, timestamp, latchedAtNs)
                    if (!protectedOutput) onClearVideoLatchedForTest?.invoke(timestamp)
                    if (lastSourceTimestampNs > 0L && timestamp > 0L &&
                        timestamp < lastSourceTimestampNs) {
                        intervalSourceTimestampRegressions++
                    }
                    if (timestamp > 0L) lastSourceTimestampNs = timestamp
                    frames.getTransformMatrix(transform)
                    hasFrame = true
                    rendered++
                    scheduleVideoFrame(newVideo = true)
                }
                }
            }
        }
        decoderIngress = ingress
        frames.setOnFrameAvailableListener({ ingress.offer() }, ingress.handler)
        }
        val surface = Surface(frames); input = surface
        // Never relabel an input created for an obsolete Android surface
        // with the newer UI epoch, even if EGL initialization was slow.
        inputGeneration = lifetime
        recordGraphicsOwner()
        if (scene != null && outputReadiness.prepareInput(readinessEpoch))
            post { attachDecoderInput(surface, lifetime) }
    }

    private fun updateFrameRateHint(output: Surface) {
        // A frame-rate hint changes only SurfaceFlinger scheduling. It does not
        // change Widevine, the secure EGL context or protected buffer handling.
        // L1 surfaces deserve the same seamless-only 50 fps pacing hint as
        // authorized L3 scenes; unsupported OEM surfaces fail harmlessly.
        surfaceLifetime.withOutput(graphicsLifetime) {
            if (!released && output.isValid) updateCurrentFrameRateHint(output)
        }
    }

    private fun updateCurrentFrameRateHint(output: Surface) {
        val rate = SceneFrameRatePolicy.composedOutputHint(
            scene?.sourceFrameRate ?: 0.0, playbackSpeed, selectedDisplayHz, thermalForOutput(), pipelineHealthy())
        if (rate == appliedFrameRateHint) return
        runCatching {
            output.setFrameRate(rate, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
            appliedFrameRateHint = rate
            Log.i("GrandVisorSingleDecoder",
                "SURFACE_SCENE_FPS_HINT_APPLIED secure=$protectedOutput fps=$rate")
        }.onFailure {
            Log.w("GrandVisorSingleDecoder",
                "SURFACE_SCENE_FPS_HINT_UNAVAILABLE " + it.javaClass.simpleName)
        }
    }

    private fun drainAsyncStats() {
        val stats = asyncInput?.takeStats() ?: return
        ingressNotifications += stats.notifications
        ingressCoalesced += stats.coalesced
        ingressMaxWaitNs = maxOf(ingressMaxWaitNs, stats.maxWaitNs)
        rendered += stats.latches
        asyncFenceWaits += stats.fenceWaits
        asyncFenceMaxNs = maxOf(asyncFenceMaxNs, stats.maxFenceWaitNs)
        asyncFenceTotalNs += stats.fenceWaitTotalNs
        intervalSourceTimestampRegressions += stats.regressions
    }

    private data class SurfaceFrameTiming(val drawNs: Long, val swapNs: Long, val newAsyncVideo: Boolean?,
        val submittedVideo: Boolean)

    private fun draw(): SurfaceFrameTiming? =
        surfaceLifetime.withOutput(graphicsLifetime) {
            if (released || frameRateOutput?.isValid != true) null else drawCurrentOutput()
        }

    private fun drawCurrentOutput(): SurfaceFrameTiming? {
        val surfaceEpoch = renderEpoch
        if (!outputReadiness.matches(surfaceEpoch)) return null
        val model = renderScene ?: return null
        if (!outputReadiness.matches(surfaceEpoch) || !atlasCurrent(model)) return null
        if (window == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, window, window, contextGl)) return null
        val drawStartNs = System.nanoTime()
        var sampledScene = model
        fun acceptsSample(timestampNs: Long, latchNs: Long): Boolean {
            if (!protectedOutput) return atlasSampleAllowed(model, timestampNs, latchNs)
            val fence = codecCorrelation?.atlasFence ?: return model.atlasGeneration == 0L
            sampledScene = fence.boundSceneForSample(input, model, timestampNs, latchNs, retainAuthorizedReplayInput)
                ?: return false
            return true
        }
        fun clearOutput() {
            GLES20.glViewport(0, 0, outputWidth, outputHeight)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        }
        val independent = asyncInput
        val sampledAt = if (!hasFrame) {
            clearOutput(); 0L
        } else if (independent != null) {
            val sampled = independent.trySample(transform, { timestamp, latch -> acceptsSample(timestamp, latch) }) {
                clearOutput()
                sampledScene = drawVideoGl(sampledScene)
            } ?:run{latchContended=true;return null}
            if (sampled == 0L) {
                if (model.atlasGeneration != 0L) { latchContended=true;return null }
                clearOutput()
            }
            sampled
        } else {
            if (!acceptsSample(decoderTexture?.timestamp ?: 0L, lastSyncLatchNs)) {
                latchContended=true;return null
            }
            clearOutput()
            sampledScene = drawVideoGl(sampledScene)
            0L
        }
        val sampledVideo = hasFrame && (independent == null || sampledAt > 0L)
        // Only an authorized clear output window, with diagnostics explicitly
        // active, may request compositor timestamps. No protected sampling.
        if (!protectedOutput && (app.grandvisor.DiagnosticLogs.recording || onClearVideoPresentedForTest!=null) && !presentationAttempted) {
            presentationAttempted = true
            val extensions = EGL14.eglQueryString(display,EGL14.EGL_EXTENSIONS)?.split(' ').orEmpty()
            val hasExtension="EGL_ANDROID_get_frame_timestamps" in extensions
            if (hasExtension &&
                EGL14.eglSurfaceAttrib(display,window,0x3430,EGL14.EGL_TRUE)) {
                val capability=app.grandvisor.tiled.NativeHotPath.overlayPresentation(0,0)
                if (capability==1L) {
                    clearPresentation=app.grandvisor.HudPresentationProbe(graphicsOwnerId, deferSceneQueries=true,
                        nextId={app.grandvisor.tiled.NativeHotPath.overlayPresentation(1,0)},
                        query={id->app.grandvisor.tiled.NativeHotPath.overlayPresentation(2,id)},
                        trace={fields->Log.i("PitwallScenePresent","scope=CLEAR_COMPOSITOR_TIMESTAMP outputLifetime=$graphicsLifetime "+fields.replace("sceneClock=","sampleLatchNs="))},
                        observed={submit,present->onClearVideoPresentedForTest?.invoke(submit,present)}).also { probe ->
                        probe.observedStamped = observed@{ stamp, submitNs, presentNs ->
                            if (stamp.revision != renderEpoch || !outputReadiness.matches(stamp.revision)) return@observed
                            val correlation = codecCorrelation ?: return@observed
                            val identity = stamp.codecIdentity ?: correlation.frameIdentity(input,stamp.sceneClock) ?: return@observed
                            if (correlation.recordPresentation(input,identity,stamp.revision,presentNs)) {
                                correlation.selectionTrace?.presented(correlation.atlasFence.installedDescriptor(),stamp.selectionScene,identity,presentNs)
                                correlation.notifyExactPresentation(identity,android.os.SystemClock.elapsedRealtime())
                                if(lastQualifiedPresentationGeneration == identity.generation)return@observed
                                lastQualifiedPresentationGeneration=identity.generation
                                Log.i("PitwallScenePresent","scope=EXACT_CODEC_SURFACE_EGL_PRESENTATION owner=$graphicsOwnerId " +
                                    "generation=${identity.generation} revision=${stamp.revision} ptsUs=${identity.ptsUs} " +
                                    "codecCallbackNs=${identity.callbackNs} latchNs=${identity.latchNs} submitNs=$submitNs presentNs=$presentNs")
                            }
                        }
                    }
                } else {
                    EGL14.eglSurfaceAttrib(display,window,0x3430,EGL14.EGL_FALSE)
                    Log.i("PitwallScenePresent","owner=$graphicsOwnerId epoch=$surfaceEpoch status=QUERY_UNAVAILABLE nativeStatus=$capability")
                }
            } else Log.i("PitwallScenePresent","owner=$graphicsOwnerId epoch=$surfaceEpoch status=${if(hasExtension) "SURFACE_ATTRIBUTE_REJECTED" else "EXTENSION_UNAVAILABLE"} eglError=0x${EGL14.eglGetError().toString(16)}")
            EGL14.eglGetError()
        }
        if (!outputReadiness.matches(surfaceEpoch) || !atlasCurrent(model)) return null
        val presentProbe=clearPresentation.takeIf { (app.grandvisor.DiagnosticLogs.recording || onClearVideoPresentedForTest!=null) && sampledVideo }
        val presentId=presentProbe?.beforeSwap()
        val swapStartedNs = System.nanoTime()
        Trace.beginSection("PitwallSurfaceSceneSwap")
        try { check(EGL14.eglSwapBuffers(display, window)) { "Scene output swap failed" } }
        catch (failure: Exception) { presentProbe?.failedSwap(); throw failure }
        finally { Trace.endSection() }
        val swapEndedNs = System.nanoTime()
        val submittedVideo = sampledVideo && (model.atlasGeneration == 0L ||
            codecCorrelation?.atlasFence?.recordSubmission(input, model.atlasGeneration,
                if (independent != null) sampledAt else lastSyncLatchNs,
                model.sourceRevision.takeIf { protectedOutput && retainAuthorizedReplayInput }) == true)
        val sampledLatchNs = if (independent != null) sampledAt else lastSyncLatchNs
        if (presentProbe != null && presentId != null) {
            val identity=codecCorrelation?.frameIdentity(input,sampledLatchNs)
            presentProbe.afterSwap(presentId,app.grandvisor.HudFrameStamp(++presentationSequence,
                sampledLatchNs,surfaceEpoch,null,identity,sampledScene))
            schedulePresentationPoll()
        }
        if (submittedVideo) codecCorrelation?.observeSelectionSubmission(
            sampledScene, surfaceEpoch, swapEndedNs, input, sampledLatchNs)
        val newAsyncVideo = if (independent != null) submittedVideo && sampledAt > lastAsyncSubmitted else null
        if (newAsyncVideo == true) lastAsyncSubmitted = sampledAt
        if (independent == null && submittedVideo) lastSyncSubmitted = lastSyncLatchNs
        if (submittedVideo) {
            if (independent != null) codecCorrelation?.onSampledSwapSubmitted(input, swapEndedNs, sampledAt)
            else codecCorrelation?.onSwapSubmitted(input, swapEndedNs)
        }
        if (submittedVideo) {
            val swapMs = (swapEndedNs - swapStartedNs) / 1_000_000L
            intervalLongestSwapMs = maxOf(intervalLongestSwapMs, swapMs)
            if (swapMs > 18L) intervalSwapsOver18ms++
            if (lastPresentedAtNs > 0L) {
                val gapMs = (swapEndedNs - lastPresentedAtNs) / 1_000_000L
                intervalLongestGapMs = maxOf(intervalLongestGapMs, gapMs)
                if (gapMs > 45L) intervalLongGaps++
            }
            lastPresentedAtNs = swapEndedNs
            intervalPresented++
        }
        if (submittedVideo && !protectedOutput) {
            pickerOutput.afterSwap(codecCorrelation, sampledScene, sampledLatchNs, swapEndedNs,
                display, pickerConfig, contextGl, window, positionAttribute, texcoordAttribute,
                asyncInput, transform) { videoShader.discardAttributes() }
        }
        // Keep the actual sample revision in the receipt. Only a timed
        // crop can change coordinates under the same installed UI owner.
        if (submittedVideo && lastSubmittedScene != sampledScene &&
            (sampledScene == model || codecCorrelation?.atlasFence?.drewTimedCrop(model, sampledScene) == true)) {
            val drawn = sampledScene
            lastSubmittedScene = drawn
            post {
                if (!released && outputReadiness.matches(surfaceEpoch) && atlasCurrent(model) && scene == model &&
                    (drawn == model || codecCorrelation?.atlasFence?.drewTimedCrop(model, drawn) == true))
                    onSceneSubmitted(drawn)
            }
        }
        if (submittedVideo && !firstFrameReported) {
            firstFrameReported = true
            post {
                if (!released && atlasCurrent(model) && outputReadiness.acknowledgeSubmittedFrame(surfaceEpoch)) {
                    Log.i("GrandVisorSingleDecoder",
                        "SCENE_FIRST_GL_OUTPUT renderer=SurfaceView epoch=$surfaceEpoch atlasGeneration=${model.atlasGeneration} " +
                            "physicalPresentation=NOT_MEASURED")
                    onFirstFrame()
                }
            }
        }
        val now = System.nanoTime()
        if (now - lastLogNs >= 5_000_000_000L) {
            drainAsyncStats()
            clearPresentation?.let { probe ->
                probe.poll()
                val present=probe.take()
                Log.i("PitwallScenePresent","owner=$graphicsOwnerId epoch=$surfaceEpoch requested=${present.presentRequested} completed=${present.presentCompleted} invalid=${present.presentInvalid} queryFailed=${present.presentQueryFailed} expired=${present.presentExpired} maxDelayNs=${present.maxPresentDelayNs} scope=CLEAR_COMPOSITOR_TIMESTAMP outputLifetime=$graphicsLifetime ${probe.counters()}")
            }
            if (asyncInput != null) Log.i("PitwallGraphics",
                "SCENE_ASYNC_FENCE_WAIT owner=$graphicsOwnerId waits=$asyncFenceWaits " +
                    "maxNs=$asyncFenceMaxNs totalNs=$asyncFenceTotalNs duplicateSignalsSkipped=$duplicateSignalsSkipped vendorBytes=NOT_MEASURED")
            duplicateSignalsSkipped = 0L
            asyncFenceWaits = 0L; asyncFenceMaxNs = 0L; asyncFenceTotalNs = 0L
            val metrics = pacing.snapshotAndReset()
            Log.i("GrandVisorSingleDecoder", "SCENE_DECODER_INGRESS notifications=$ingressNotifications coalesced=$ingressCoalesced maxGlWaitMs=${ingressMaxWaitNs / 1_000_000L}")
            ingressNotifications = 0; ingressCoalesced = 0; ingressMaxWaitNs = 0
            val expectedFps = SceneFrameRatePolicy.composedOutputHint(
                scene?.sourceFrameRate ?: 0.0, playbackSpeed, selectedDisplayHz,
                thermalForOutput(), pipelineHealthy())
            val windowRevision = codecCorrelation?.pipelineWindowRevision(input) ?: -1L
            if (windowRevision >= 0L && windowRevision == lastPipelineWindowRevision)
                codecCorrelation?.recordPipelineWindow(input, now, now - lastLogNs, expectedFps, metrics, windowRevision, model.windows.size)
            lastPipelineWindowRevision = windowRevision
            val correlation = codecCorrelation?.snapshotAndReset(input)
            // Five-second trace samples of GL stages, not video scanout.
            Trace.setCounter("PitwallSurfaceSceneLatched5s",
                metrics.latched.coerceAtLeast(0L))
            Trace.setCounter("PitwallSurfaceSceneGlSubmits5s",
                metrics.presented.coerceAtLeast(0L))
            Log.i("GrandVisorSingleDecoder", "SURFACE_DECODER_SCENE " +
                "protected=$protectedOutput output=${outputWidth}x$outputHeight " +
                "inputTextures=1 outputViews=1 sources=${model.sources} " +
                "windows=${model.windows.size} decoderFrames=$rendered " +
                "sourceFps=${model.sourceFrameRate} speed=$playbackSpeed " +
                "effectiveFps=${model.sourceFrameRate * playbackSpeed} " +
                "outputHintFps=${SceneFrameRatePolicy.composedOutputHint(model.sourceFrameRate, playbackSpeed,
                    selectedDisplayHz, thermalForOutput(), pipelineHealthy())} " +
                "intervalPresented=$intervalPresented intervalGaps45ms=$intervalLongGaps " +
                "intervalSwapsOver18ms=$intervalSwapsOver18ms " +
                "maxGapMs=$intervalLongestGapMs maxSwapMs=$intervalLongestSwapMs " +
                "sourceTimestampRegressions=$intervalSourceTimestampRegressions " +
                "pacingLatched=${metrics.latched} pacingPresented=${metrics.presented} " +
                "callbackGaps45ms=${metrics.callbackGaps} displayGaps45ms=${metrics.displayGaps} " +
                "slowSwaps18ms=${metrics.slowSwaps} slowDraws18ms=${metrics.slowDraws} " +
                "slowLatches18ms=${metrics.slowLatches} maxLatchMs=${metrics.maxLatchMs} " +
                "maxDrawMs=${metrics.maxDrawMs} maxVsyncDelayMs=${metrics.maxVsyncCallbackDelayMs} " +
                "glQueueDelayBins=${metrics.glQueueDelays.compact()} " +
                "maxCallbackGapMs=${metrics.maxCallbackGapMs} " +
                "maxDisplayGapMs=${metrics.maxDisplayGapMs} maxSwapMs=${metrics.maxSwapMs} " +
                "videoDrawPacingDeferrals=${metrics.pacingDeferrals} " +
                "coalescedTextureLatches=${frameDemand.takeCoalescedVideoArrivals()} " +
                "unavailableSurfaceDraws=${metrics.unavailableDraws} " +
                "sourceTimestampBins13_19_23_30_45_100=${metrics.textureTimestampIntervals.compact()} " +
                "callbackIntervalsBins13_19_23_30_45_100=${metrics.callbackIntervals.compact()} " +
                "videoVsyncBins13_19_23_30_45_100=${metrics.displayIntervals.compact()} " +
                "eglBindP95UpperMs=${metrics.eglBindDurations.percentileUpperMs(95)} " +
                "latchP95UpperMs=${metrics.latchDurations.percentileUpperMs(95)} " +
                "glSubmitP95UpperMs=${metrics.glDrawDurations.percentileUpperMs(95)} " +
                "eglSwapP95UpperMs=${metrics.eglSwapDurations.percentileUpperMs(95)} " +
                "choreographerDelayP95UpperMs=${metrics.callbackDelays.percentileUpperMs(95)} " +
                "glQueueP95UpperMs=${metrics.glQueueDelays.percentileUpperMs(95)} " +
                "acceleratedPipelineHealthy=${pipelineHealthy()} expectedWindowFps=$expectedFps " +
                "codecCorrelationOwned=${correlation != null} codecMatchSemantics=EXACT_PTS_OR_RELEASE " +
                "codecFrameCallbacks=${correlation?.codecFrames ?: 0} " +
                "codecPtsMatched=${correlation?.matchedLatches ?: 0} " +
                "codecPtsMissingAtLatch=${correlation?.unmatchedLatches ?: 0} " +
                "codecPtsLateMatched=${correlation?.lateMatchedLatches ?: 0} " +
                "codecPtsOutstanding=${correlation?.outstandingLatches ?: 0} " +
                "codecExactPtsOnly=${correlation?.ptsOnlyMatches ?: 0} " +
                "codecExactReleaseOnly=${correlation?.releaseOnlyMatches ?: 0} " +
                "codecExactBothDomains=${correlation?.bothDomainMatches ?: 0} " +
                "codecAmbiguous=${correlation?.ambiguousMatches ?: 0} " +
                "codecEpoch=${correlation?.generation ?: -1} codecBackwardPts=${correlation?.backwardsPts ?: 0} " +
                "codecReorderedMatches=${correlation?.reorderedMatches ?: 0} " +
                "codecDuplicateLatch=${correlation?.duplicateLatches ?: 0} " +
                "plannedCodecReleaseToLatchP95UpperMs=${correlation?.releaseToLatch?.percentileUpperMs(95) ?: 0} " +
                "codecCallbackToLatchP95UpperMs=${correlation?.callbackToLatch?.percentileUpperMs(95) ?: 0} " +
                "latchToSwapP95UpperMs=${correlation?.latchToSwap?.percentileUpperMs(95) ?: 0} " +
                "decoderInputSurfaceId=${input?.let { System.identityHashCode(it) } ?: 0} " +
                "outputSurfaceId=${frameRateOutput?.let { System.identityHashCode(it) } ?: 0} outputSize=${outputWidth}x${outputHeight} " +
                "decoderAtlas=${scene?.atlasWidth ?: 0}x${scene?.atlasHeight ?: 0} " +
                SceneBufferQueueEvidence.cadenceFields(metrics.latched, metrics.presented,
                    if (lastLogNs > 0L) now - lastLogNs else 0L, selectedDisplayHz, expectedFps) + " " +
                "bufferQueueStage=${SceneBufferQueueEvidence.stage(metrics.latched, metrics.presented, metrics.callbackGaps, metrics.slowSwaps, metrics.unavailableDraws)} " +
                "bufferQueuePlatformDepth=NOT_MEASURED " +
                "swapSubmissionsNotPhysicalPresentation=true physicalPresentation=NOT_MEASURED")
            val captureId=app.grandvisor.PlanJCaptureScope.id
            if(captureId!=null&&captureId==lastPlanJStageCaptureId&&lastLogNs>0L){
                // Compact dedicated log; do not depend on the platform logcat
                // message size limit for the older verbose scene summary.
                Log.i("PitwallPlanJ","PLAN_J_VIDEO_STAGE captureId=$captureId uptimeMs=${android.os.SystemClock.elapsedRealtime()} intervalMs=${(now-lastLogNs)/1_000_000L} "+
                    "owner=$graphicsOwnerId epoch=$surfaceEpoch route=SURFACE latched=${metrics.latched} uniqueSubmits=${metrics.presented} "+
                    "maxGapMs=${metrics.maxDisplayGapMs} maxLatchMs=${metrics.maxLatchMs} maxSwapMs=${metrics.maxSwapMs} "+
                    "callbackGaps=${metrics.callbackGaps} duplicateDraws=${metrics.noNewVideoDraws} deferrals=${metrics.pacingDeferrals} "+
                    "unavailableDraws=${metrics.unavailableDraws} timestampRegressions=${metrics.surfaceTimestampRegressions} "+
                    "codecCallbacks=${correlation?.codecFrames?:-1L} codecMatchedLatches=${correlation?.matchedLatches?:-1L} "+
                    "latchP95Ms=${metrics.latchDurations.percentileUpperMs(95)} submitP95Ms=${metrics.glDrawDurations.percentileUpperMs(95)} "+
                    "swapP95Ms=${metrics.eglSwapDurations.percentileUpperMs(95)} physicalPresentation=UNKNOWN")
            }
            lastPlanJStageCaptureId=captureId
            lastLogNs = now
            intervalPresented = 0
            intervalLongGaps = 0
            intervalSwapsOver18ms = 0
            intervalLongestGapMs = 0
            intervalLongestSwapMs = 0
            intervalSourceTimestampRegressions = 0
        }
        return SurfaceFrameTiming(swapStartedNs - drawStartNs,
            swapEndedNs - swapStartedNs, newAsyncVideo, submittedVideo)
    }

    private fun atlasCurrent(model: VideoScene): Boolean {
        val fence = codecCorrelation?.atlasFence ?: return model.atlasGeneration == 0L
        return if (protectedOutput && retainAuthorizedReplayInput) fence.ownsScene(model)
        else fence.current(model.atlasGeneration)
    }

    private fun atlasSampleAllowed(model: VideoScene, timestampNs: Long, latchNs: Long): Boolean =
        codecCorrelation?.atlasFence?.allows(input, model.atlasGeneration, timestampNs, latchNs,
            model.sourceRevision.takeIf { protectedOutput && retainAuthorizedReplayInput })
            ?: (model.atlasGeneration == 0L)

    private fun drawVideoGl(requested: VideoScene): VideoScene {
        val model = if (protectedOutput) requested else codecCorrelation?.atlasFence?.sceneForSample(requested) ?: requested
        val p = positionAttribute
        val uv = texcoordAttribute
        if (videoShader.bindingRequired) {
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glUniform1i(imageUniform, 0)
            GLES20.glEnableVertexAttribArray(p)
            GLES20.glEnableVertexAttribArray(uv)
            videoShader.markBound()
        }
        // SurfaceTexture may rebind an external texture while acquiring the image.
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        if (videoShader.updateTransform(transform))
            GLES20.glUniformMatrix4fv(textureMatrixUniform, 1, false, transform, 0)
        if (cachedModel != model) {
            trianglesAvailable = triangleBatch.update(model)
            cachedQuads = if (trianglesAvailable) emptyList() else quadBuffers.update(model)
            cachedModel = model
        }
        if (trianglesAvailable) {
            if (triangleBatch.vertexCount > 0) {
                if (videoShader.needsVertexBinding(triangleBatch.positions, triangleBatch.uv)) {
                    GLES20.glVertexAttribPointer(p, 2, GLES20.GL_FLOAT, false, 0, triangleBatch.positions)
                    GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 0, triangleBatch.uv)
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, triangleBatch.vertexCount)
            }
            return model
        }
        videoShader.discardAttributes()
        for ((positions, coordinates) in cachedQuads) {
            GLES20.glVertexAttribPointer(p, 2, GLES20.GL_FLOAT, false, 0, positions)
            GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 0, coordinates)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        return model
    }

    private fun recordGraphicsOwner() {
        SceneGraphicsOwners.process.record(graphicsOwnerId, SceneGraphicsOwners.Owner(
            if (protectedOutput) "SecureSurfaceView" else "SurfaceView", graphicsLifetime, renderEpoch,
            (if (contextGl != EGL14.EGL_NO_CONTEXT) 1 else 0) + (if (asyncInput != null) 1 else 0),
            if (window != EGL14.EGL_NO_SURFACE) 1 else 0,
            if (decoderTexture != null) 1 else 0,
            graphicsAtlasWidth, graphicsAtlasHeight, outputWidth.coerceAtLeast(0), outputHeight.coerceAtLeast(0)))
    }

    private fun guarded(lifetime: Long = surfaceLifetime.generation(), action: () -> Unit) {
        if (released || failed || !surfaceLifetime.matches(lifetime)) return
        try { action() } catch (error: Exception) {
            // A late failure from a destroyed output is not a failure of the
            // replacement scene. Its queued teardown still owns its resources.
            if (released || !surfaceLifetime.matches(lifetime)) return
            recordGraphicsOwner()
            val retryLatch = error is SceneAsyncTextureLatch.Fault && asyncInput != null && !asyncLatchDisabled
            if (retryLatch) asyncLatchDisabled = true
            val previousOutput = frameRateOutput
            failed = true
            val reason = "${if (protectedOutput) "Protected" else "Clear SurfaceView"} scene output: " +
                (error.message ?: error.javaClass.simpleName).take(200)
            Log.w("GrandVisorSingleDecoder", reason)
            displayHandler.post {
                if (released || !surfaceLifetime.matches(lifetime)) return@post
                if (retryLatch && previousOutput != null && previousOutput.isValid && holder.surface === previousOutput) {
                    Log.w("PitwallGraphics", "SCENE_ASYNC_LATCH_RECOVERY sameProtection=true decoderRebind=true")
                    // The existing availability path invalidates output readiness,
                    // detaches Media3 on its looper, then retires old GL resources.
                    surfaceCreated(holder)
                    return@post
                }
                detachDecoderInput("output-failed")
                gl.post { if (!released && surfaceLifetime.matches(lifetime) && failed) destroy() }
                onFailure(reason)
            }
        }
    }

    private fun destroy() {
        val steps = SceneReleaseSteps { step, error ->
            Log.w("GrandVisorSingleDecoder", "SCENE_RELEASE_FAILED owner=$graphicsOwnerId epoch=$graphicsLifetime step=$step", error)
        }
        // Only terminal release may consume this one-shot observer. Never
        // inject during initialization, reconfiguration or protected output.
        if (released && !protectedOutput && app.grandvisor.BuildConfig.DEBUG) {
            steps.afterReleaseForProof = retirementProof
            retirementProof = null
        }
        gl.removeCallbacks(presentationPoll)
        presentationPollScheduled = false
        steps.run("clear-presentation") {
            val probe=clearPresentation
            if(probe != null) {
                // Holder's lifetime lock is mandatory for every EGL query.
                val closed=surfaceLifetime.withOutput(graphicsLifetime) {
                    if (frameRateOutput?.isValid == true && window != EGL14.EGL_NO_SURFACE &&
                        EGL14.eglMakeCurrent(display,window,window,contextGl)) {
                        probe.close();true
                    } else false
                }
                if(closed!=true)probe.abandon()
            }
            clearPresentation=null
        }
        presentationAttempted=false;presentationSequence=0L;lastSyncLatchNs=0L
        lastQualifiedPresentationGeneration=Long.MIN_VALUE
        steps.run("codec-correlation") { input?.let { codecCorrelation?.detach(it) } }
        steps.run("display-clock") { displayClock?.removeFrameCallback(displayFrame) }
        displayClock = null
        frameDemand.reset()
        cadenceGate.reset()
        lastLogNs = 0L;lastPlanJStageCaptureId=null
        lastPipelineWindowRevision = -1L
        nextGlProbeExpectedNs = 0L
        // The independent latch clears its listener on its owning worker.
        steps.run("decoder-listener") { if (asyncInput == null) decoderTexture?.setOnFrameAvailableListener(null) }
        steps.run("decoder-ingress") { decoderIngress?.close(); decoderIngress = null }
        val independent = asyncInput.also { asyncInput = null }
        ingressNotifications = 0; ingressCoalesced = 0; ingressMaxWaitNs = 0
        asyncFenceWaits = 0L; asyncFenceMaxNs = 0L; asyncFenceTotalNs = 0L
        input?.let { Log.i("GrandVisorSingleDecoder", "SCENE_CODEC_INPUT_RELEASE " +
            "renderer=SurfaceView protected=$protectedOutput " +
            "surfaceId=${System.identityHashCode(it)} " +
            "outputEpoch=${surfaceLifetime.generation()} thread=GL") }
        inputGeneration = -1L
        val oldInput = input
        val oldTexture = decoderTexture
        input = null; decoderTexture = null; hasFrame = false
        syncDiscardedAtNs=Long.MIN_VALUE
        steps.run("decoder-surface") { oldInput?.release() }
        var latchRetired = independent == null
        steps.run("decoder-async-latch") { independent?.close(); latchRetired = true }
        lastAsyncSubmitted = 0L
        lastSyncSubmitted = 0L
        latestAsyncLatchNs = 0L
        duplicateSignalsSkipped = 0L
        lastSubmittedScene = null
        pacing.reset()
        steps.run("decoder-texture") { if (independent == null) oldTexture?.release() }
        firstFrameReported = false
        renderEpoch = -1L
        lastPresentedAtNs = 0L
        lastSourceTimestampNs = 0L
        if (display != EGL14.EGL_NO_DISPLAY) {
            // Android can have unbound this GL looper after a rotation, stop or
            // SurfaceFlinger output handoff. GL deletion requires this exact
            // context to be current on the owning GL thread.
            var canDeleteGlObjects = false
            steps.run("picker-output") { pickerOutput.close(display) }
            steps.run("egl-bind-for-retirement") {
                surfaceLifetime.withOutput(graphicsLifetime) {
                    canDeleteGlObjects = frameRateOutput?.isValid == true &&
                        contextGl != EGL14.EGL_NO_CONTEXT &&
                        window != EGL14.EGL_NO_SURFACE &&
                        EGL14.eglMakeCurrent(display, window, window, contextGl)
                    if (canDeleteGlObjects) {
                        steps.run("gl-program") { if (program != 0) GLES20.glDeleteProgram(program) }
                        steps.run("gl-texture") { if (texture != 0 && latchRetired) GLES20.glDeleteTextures(1, intArrayOf(texture), 0) }
                    }
                }
            }
            if (!canDeleteGlObjects && (program != 0 || texture != 0)) {
                Log.w("GrandVisorSingleDecoder",
                    "SCENE_GL_CLEANUP_CONTEXT_UNAVAILABLE release=EGL_CONTEXT_TEARDOWN")
            }
            steps.run("egl-unbind") {
                check(EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT))
            }
            steps.run("egl-window") {
                if (window != EGL14.EGL_NO_SURFACE) check(EGL14.eglDestroySurface(display, window))
            }
            steps.run("egl-context") {
                if (contextGl != EGL14.EGL_NO_CONTEXT) check(EGL14.eglDestroyContext(display, contextGl))
            }
            steps.run("egl-display") {
                    val lease = displayLease.also { displayLease = null }
                    lease?.close()
                }
        }
        display = EGL14.EGL_NO_DISPLAY; contextGl = EGL14.EGL_NO_CONTEXT; window = EGL14.EGL_NO_SURFACE
        // Dedicated scene GL looper: retire EGL thread-local driver state
        // after unbinding/destroying this context, not while another owner
        // is current. The shared display registry still owns eglTerminate.
        steps.run("egl-thread") { check(EGL14.eglReleaseThread()) }
        videoShader.reset()
        cachedModel = null
        cachedQuads = emptyList()
        quadBuffers.clear()
        triangleBatch.clear()
        trianglesAvailable = false
        texture = 0; program = 0
        appliedFrameRateHint = Float.NaN
        frameRateOutput = null
        imageUniform = -1; textureMatrixUniform = -1
        positionAttribute = -1; texcoordAttribute = -1
        graphicsLifetime = -1L
        graphicsAtlasWidth = 0; graphicsAtlasHeight = 0
        SceneGraphicsOwners.process.remove(graphicsOwnerId, steps.failedCount)
    }
}
