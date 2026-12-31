package app.grandvisor.scene

import android.content.Context
import android.hardware.display.DisplayManager
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.Trace
import android.util.Log
import android.view.PixelCopy
import android.view.Choreographer
import android.view.Window
import android.view.Surface
import android.view.TextureView
import app.grandvisor.cast.BakedCastLiveSession
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.asExecutor

/**
 * One codec output texture, one visible output view. No per-window players or decoders.
 * Logical windows sample regions of the already composed frame, with the usual layout/z order.
 * This renderer is used only for verified CLEAR media. Protected video keeps its secure path.
 */
internal class SingleDecoderSceneView(context: Context, independentLatchEnabled: Boolean = true,
    private val castGroup: Long? = null,
    private val allowClearAtlasOwnerReuse: Boolean = false) : TextureView(context), TextureView.SurfaceTextureListener {
    // BufferQueue backpressure can grow while the decoder texture waits for this
    // handler to run. Display priority helps latch callbacks without making the
    // UI thread do any GL work or introducing a second decoder/context.
    private val thread = HandlerThread("GrandVisorSingleScene", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val gl = Handler(thread.looper)
    private var decoderIngress: SceneDecoderIngress? = null
    @Volatile private var asyncInput: SceneAsyncTextureLatch? = null
    // A proven runtime fault retires the optional shared-context path once.
    // Rebind through the existing renderer with the same DRM protection.
    private var asyncLatchDisabled = !independentLatchEnabled
    // Trial only for local clear synchronous TextureView. Neither encoded atlas
    // identity nor producer Surface may survive a generation transition.
    init { require(!allowClearAtlasOwnerReuse || (castGroup == null && !independentLatchEnabled)) }
    @Volatile private var inputAtlasGeneration = Long.MIN_VALUE
    private var lastSubmittedScene: VideoScene? = null
    private var lastAsyncSubmitted = 0L
    private var lastSyncLatchNs = 0L
    private var lastSyncSubmitted = 0L
    @Volatile private var latestAsyncLatchNs = 0L
    private var duplicateAsyncSignals = 0L
    private var ingressNotifications = 0L
    private var ingressCoalesced = 0L
    private var ingressMaxWaitNs = 0L
    @Volatile private var ingressAgeNs = 0L
    private var asyncFenceWaits = 0L
    private var asyncFenceMaxNs = 0L
    private var asyncFenceTotalNs = 0L
    private val main = Handler(Looper.getMainLooper())
    private val glProbePending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val glQueueProbe = object : Runnable {
        override fun run() {
            if (released || !isAttachedToWindow) return
            if (glProbePending.compareAndSet(false, true)) {
                val postedAtNs = System.nanoTime()
                if (!gl.post {
                    try {
                        if (!released) {
                            pacing.onGlQueueProbe(System.nanoTime() - postedAtNs)
                            applyOutputFrameRateHint()
                        }
                    } finally { glProbePending.set(false) }
                }) glProbePending.set(false)
            }
            main.postDelayed(this, 250L)
        }
    }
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
            if (rootView.display?.displayId == displayId) {
                val previousHz = selectedDisplayHz
                logDisplayMode("mode-changed")
                val changedHz = kotlin.math.abs(selectedDisplayHz - previousHz) >= 0.5f
                if (changedHz) {
                    codecCorrelation?.resetPipelineHealth(attachedCodecSurface)
                }
                gl.post { if (!released) { if (changedHz) cadenceGate.reset(); applyOutputFrameRateHint() } }
            }
        }
    }

    private fun logDisplayMode(reason: String) {
        val actualDisplay = rootView.display ?: return
        val mode = actualDisplay.mode
        selectedDisplayHz = actualDisplay.refreshRate
        if (decoderInputEnabled && attachedCodecSurface != null) onDisplaySelected(actualDisplay.displayId)
        val sourceFps = scene?.sourceFrameRate ?: 0.0
        val signature = "${actualDisplay.displayId}:${mode.modeId}:${mode.refreshRate}:$selectedDisplayHz:$sourceFps:$playbackSpeed"
        if (signature == previousModeSignature) return
        previousModeSignature = signature
        // An available mode is not a selected mode; setFrameRate() is only advice to SurfaceFlinger.
        val modes = actualDisplay.supportedModes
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
        Log.i("GrandVisorSingleDecoder", "SCENE_DISPLAY_MODE reason=$reason displayId=${actualDisplay.displayId} " +
            "activeMode=${mode.modeId} activeHz=${mode.refreshRate} displayRefreshHz=$selectedDisplayHz sourceFps=$sourceFps speed=$playbackSpeed " +
            "effectiveFps=${SceneFrameRatePolicy.hint(sourceFps, playbackSpeed)} " +
            "outputHintFps=${SceneFrameRatePolicy.composedOutputHint(sourceFps, playbackSpeed,
                selectedDisplayHz, app.grandvisor.VideoThermalBudget.effectiveStatus(runCatching { outputPower?.currentThermalStatus }.getOrNull() ?: Int.MAX_VALUE),
                 pipelineHealthy())} " +
            "integerRefreshMultiple=${SceneFrameRatePolicy.isIntegerRefreshMultiple(mode.refreshRate, actualOutputFps.toDouble(), 1f)} " +
            "supportedModes=$available sameResolutionIntegralModes=$seamlessMatches " +
            "modeSwitchIssuedByApp=false physicalPresentation=NOT_MEASURED")
    }
    @Volatile private var playbackSpeed = 1f
    private var player: ExoPlayer? = null
    @Volatile private var scene: VideoScene? = null
    private var renderScene: VideoScene? = null
    @Volatile private var released = false
    @Volatile private var input: Surface? = null

    /** MediaCodec produces into input; the GL SurfaceTexture consumes it.
     * Clear the producer on Media3's application thread BEFORE GL disposes
     * the consumer when the output is replaced, destroyed or released.
     * DequeueTimeout=0 is nonblocking, not proof of a network stall. */
    private var attachmentSerial=0L
    private var attachedAtNs=0L
    private val staleIngress=java.util.concurrent.atomic.AtomicLong()
    private var attachedCodecPlayer: ExoPlayer? = null
    private var attachedCodecSurface: Surface? = null
    private var decoderInputEnabled = true
    @Volatile private var inputGeneration = -1L

    /** The Media3 application looper owns attach/detach, never the GL looper. */
    private fun detachDecoderInput(reason: String) {
        val old = attachedCodecSurface ?: return
        val owner = attachedCodecPlayer ?: return
        attachedCodecSurface = null
        attachedCodecPlayer = null
        onDisplaySelected(null)
        codecCorrelation?.atlasFence?.detach(old)
        codecCorrelation?.detach(old)
        // The player can finish release before this view receives its
        // surface callback. Retire local fences in either case. Only the
        // live player can accept a command to detach its decoder output.
        val playerReleased = owner.isReleased
        val detachStart = System.nanoTime()
        if (!playerReleased) owner.clearVideoSurface(old)
        val detachUs = (System.nanoTime() - detachStart) / 1_000L
        Log.i("GrandVisorSingleDecoder", "SCENE_CODEC_INPUT_DETACH " +
            "renderer=TextureView reason=$reason surfaceId=${System.identityHashCode(old)} " +
            "inputEpoch=$inputGeneration outputEpoch=${surfaceLifetime.generation()} " +
            "owner=Media3 playerReleased=$playerReleased detachUs=$detachUs playerId=${System.identityHashCode(owner)} serial=$attachmentSerial heldMs=${(detachStart-attachedAtNs)/1000000} staleTotal=${staleIngress.get()} physicalQueueDepth=NOT_MEASURED")
    }

    private fun attachDecoderInput(surface: Surface, epoch: Long) {
        if (!decoderInputEnabled || released || hasCurrentFailure() || input !== surface || inputGeneration != epoch ||
            !surfaceLifetime.matches(epoch) || !surface.isValid ||
            !outputReadiness.canAttachInput()) return
        val owner = player ?: return
        if (owner.isReleased || codecCorrelation?.terminal == true) return
        if (attachedCodecPlayer === owner && attachedCodecSurface === surface) return
        val generation = scene?.atlasGeneration ?: return
        if (inputAtlasGeneration != generation) return
        if (generation != 0L && codecCorrelation?.atlasFence?.current(generation) != true) return
        detachDecoderInput("owner-or-surface-changed")
        if (codecCorrelation?.atlasFence?.attach(surface, generation) {
                gl.post { guarded(epoch) { if (input === surface && !released) scheduleDisplayFrame() } }
            } == false) return
        codecCorrelation?.attach(surface)
        val attachStart=System.nanoTime()
        try { owner.setVideoSurface(surface) } catch (failure: Throwable) {
            codecCorrelation?.atlasFence?.detach(surface)
            codecCorrelation?.detach(surface)
            throw failure
        }
        attachedAtNs=System.nanoTime()
        attachmentSerial++
        attachedCodecPlayer = owner
        attachedCodecSurface = surface
        rootView.display?.displayId?.let(onDisplaySelected)
        Log.i("GrandVisorSingleDecoder", "SCENE_CODEC_INPUT_ATTACH " +
            "renderer=TextureView surfaceId=${System.identityHashCode(surface)} " +
            "inputEpoch=$epoch atlasGeneration=$generation owner=Media3 playerId=${System.identityHashCode(owner)} serial=$attachmentSerial attachUs=${(attachedAtNs-attachStart)/1000} staleTotal=${staleIngress.get()}")
    }
    var onDisplaySelected: (Int?) -> Unit = {}
    var onFailure: (String) -> Unit = {}
    var onFirstFrame: () -> Unit = {}
    var onSceneSubmitted: (VideoScene) -> Unit = {}
    var onOutputLost: () -> Unit = {}
    private val outputReadiness = SceneOutputReadiness()

    /** Park the renderer while another output borrows its Media3 player. The
     * baked encoder and the private EGL graph can survive a rejected handback. */
    fun setDecoderInputEnabled(enabled: Boolean) {
        if (decoderInputEnabled == enabled || released) return
        decoderInputEnabled = enabled
        if (enabled) {
            input?.let { attachDecoderInput(it, inputGeneration) }
            logDisplayMode("decoder-input-resumed")
        } else {
            detachDecoderInput("presentation-handoff")
            onDisplaySelected(null)
        }
    }
    // Surface lifetime is not the same as encoded-atlas generation. A quality
    // change must not discard an otherwise valid pending codec attachment.
    private val surfaceLifetime = SceneSurfaceLifetime()
    private val graphicsOwnerId = SceneGraphicsOwners.process.newId()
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
    private var outputSurface: Surface? = null
    private var localOutputTexture: SurfaceTexture? = null
    private val localBufferState = LocalPreviewBufferState()
    private val resizeRevision = java.util.concurrent.atomic.AtomicLong()
    private var localBufferObserved: LocalPreviewBufferPolicy.Size? = null
    private var localBufferQueries = 0
    private var hintedFrameRate = -1f
    private var config: EGLConfig? = null
    @Volatile private var clip: ReplayClipEncoder? = null
    private var clipResult: ((String) -> Unit)? = null
    @Volatile private var castWorker: BakedCastCaptureWorker? = null
    @Volatile private var castSession: BakedCastLiveSession? = null
    private var castVideoTarget: BakedCastGpuCapture.VideoTarget? = null
    private var castVideoSurface = EGL14.EGL_NO_SURFACE
    private var loggedSubmissionOnly = false

    /**
     * The independent encoder receives one rendered clear scene on demand.
     * Only this looper may read the decoded HEVC SurfaceTexture.
     */
    fun startBakedCast(source: Window, bounds: Rect, session: BakedCastLiveSession,
                       overlay: BakedCastOverlay, playbackPositionMs: () -> Long?) {
        if (!gl.post {
            if (castSession === session || !session.acceptingCapture()) return@post
            if (released) { session.captureFailed("Clear Cast scene has retired"); return@post }
            stopBakedCastOnGl()
            try {
                check(clip == null) { "Stop replay recording before casting" }
                check(!released && hasFrame && EGL14.eglMakeCurrent(display, window, window, contextGl)) {
                    "Wait for the single-decoder replay picture before casting"
                }
                check(source.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE == 0) {
                    "Protected video cannot be copied into clear Cast"
                }
                val scale = minOf(1.0, 1920.0 / maxOf(bounds.width(), bounds.height()))
                val width = ((bounds.width() * scale).toInt() and -2).coerceAtLeast(2)
                val height = ((bounds.height() * scale).toInt() and -2).coerceAtLeast(2)
                val worker = BakedCastCaptureWorker(
                    context.applicationContext, source, Rect(bounds), width, height, session, overlay,
                    ::drawBakedCastVideo, ::detachBakedCastVideo, playbackPositionMs,
                )
                castWorker = worker
                castSession = session
                senderBlankSubmitted = false
                scheduleDisplayFrame()
                worker.start()
            } catch (error: Exception) {
                session.captureFailed(error.message ?: error.javaClass.simpleName)
            }
        }) session.captureFailed("Clear Cast render queue has closed")
    }

    fun stopBakedCast(session: BakedCastLiveSession? = null) {
        gl.post {
            if (session == null || castSession === session) {
                stopBakedCastOnGl()
                if (!released && window != EGL14.EGL_NO_SURFACE) scheduleDisplayFrame()
            }
        }
    }

    private fun stopBakedCastOnGl() {
        senderBlankSubmitted = false
        val worker = castWorker
        castWorker = null; castSession = null
        try { worker?.stop() } finally { releaseBakedCastVideoSurface() }
    }

    private fun drawBakedCastVideo(target: BakedCastGpuCapture.VideoTarget) {
        submitBakedCastVideo(target,System.nanoTime()+80_000_000L)
    }

    private fun submitBakedCastVideo(target:BakedCastGpuCapture.VideoTarget,deadlineNs:Long){
        if (!gl.post {
            if (target.closed) return@post
            try {
                val model = checkNotNull(renderScene)
                check(outputReadiness.matches(renderEpoch))
                check(atlasCurrent(model)) { "Cast atlas generation retired" }
                check(!released && hasFrame && window != EGL14.EGL_NO_SURFACE) { "Clear scene output is unavailable" }
                val changed = castVideoTarget !== target
                if (changed) {
                    releaseBakedCastVideoSurface()
                    val selected = checkNotNull(config)
                    if (!target.attachProducer()) return@post
                    castVideoTarget = target
                    try {
                        castVideoSurface = EGL14.eglCreateWindowSurface(display, selected, target.surface,
                            intArrayOf(EGL14.EGL_NONE), 0)
                        check(castVideoSurface != EGL14.EGL_NO_SURFACE)
                        SceneColorOnlyEgl.discardAfterSwap(display, castVideoSurface, "clear-cast")
                    } catch (error: Exception) {
                        releaseBakedCastVideoSurface()
                        throw error
                    }
                    recordGraphicsOwner()
                }
                val output = castVideoSurface
                check(output != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, output, output, contextGl)) {
                    "Unable to bind clear Cast video output"
                }
                if (changed) EGL14.eglSwapInterval(display, 0)
                bindVideoProgram()
                fun clearTarget() {
                    GLES20.glViewport(0, 0, target.width, target.height)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                }
                val independent=asyncInput
                var sampledScene = model
                val sampledAt=if(independent!=null){
                    val sampled=independent.trySample(transform, { timestamp, latch -> atlasSampleAllowed(model, timestamp, latch) }){clearTarget();sampledScene = drawVideoGl(model)}
                    if(sampled==null||sampled<=0L){
                        // A new decoder image owns priority. Do not post a
                        // cleared buffer or extend the old GPU sampling fence.
                        // This retry remains inside the existing frame request.
                        if(System.nanoTime()>=deadlineNs||!gl.postDelayed({
                            if(!target.closed&&castVideoTarget===target)submitBakedCastVideo(target,deadlineNs)
                        },2L))throw IllegalStateException("Clear Cast texture latch did not become ready")
                        return@post
                    }
                    sampled
                }else{
                    check(atlasSampleAllowed(model, decoderTexture?.timestamp ?: 0L, lastSyncLatchNs)) { "Cast atlas frame not qualified" }
                    clearTarget();sampledScene = drawVideoGl(model);0L
                }
                check(outputReadiness.matches(renderEpoch) && atlasCurrent(model) && (independent==null||sampledAt>0L))
                // Attach the layout to the intermediate buffer that actually
                // crosses into the encoder's GL context.
                val stamp = System.nanoTime()
                val sampledLatch = if (independent != null) sampledAt else lastSyncLatchNs
                val sourcePts = castSession?.attributionAtlas?.let {
                    codecCorrelation?.atlasFence?.bakedSourcePtsUs(input, it, sampledScene, sampledLatch)
                }
                if (castSession != null && EGLExt.eglPresentationTimeANDROID(display, output, stamp))
                    target.stampScene(stamp, sampledScene, sourcePts)
                check(EGL14.eglSwapBuffers(display, output)) { "Clear Cast video output swap failed" }
                if (model.atlasGeneration != 0L && codecCorrelation?.atlasFence?.recordSubmission(input,
                        model.atlasGeneration, sampledLatch) != true) return@post
                castVideoSubmissions++
                val now = System.nanoTime()
                if (now - lastCastReportNs >= 5_000_000_000L) {
                    drainAsyncStats()
                    Log.i("PitwallCast", "CAST_PRODUCER_OUTPUT owner=$graphicsOwnerId localVideoSubmissions=$localVideoSubmissions castVideoSubmissions=$castVideoSubmissions decoderFrames=$rendered localBlank=$senderBlankSubmitted physicalPresentation=NOT_MEASURED")
                    lastCastReportNs = now
                }
            } catch (error: Exception) {
                if (!target.closed) target.fail(error)
                if (error is SceneAsyncTextureLatch.Fault) guarded { throw error }
            } finally {
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglMakeCurrent(display, window, window, contextGl)
            }
        }) target.fail(IllegalStateException("Clear scene has already closed"))
    }

    private fun detachBakedCastVideo(target: BakedCastGpuCapture.VideoTarget) {
        if (!gl.post {
            if (castVideoTarget === target) {
                releaseBakedCastVideoSurface()
                if (!suppressLocalPreview()) scheduleDisplayFrame()
            }
        }) Log.w("GrandVisorSingleDecoder", "BAKED_VIDEO_DETACH_QUEUE_CLOSED owner=$graphicsOwnerId")
    }

    private fun releaseBakedCastVideoSurface() {
        val old = castVideoSurface
        val target = castVideoTarget
        castVideoTarget = null
        castVideoSurface = EGL14.EGL_NO_SURFACE
        try {
            if (old != EGL14.EGL_NO_SURFACE && !EGL14.eglDestroySurface(display, old)) {
                SceneGraphicsOwners.process.retirementFailure()
                Log.w("GrandVisorSingleDecoder", "SCENE_RELEASE_FAILED owner=$graphicsOwnerId epoch=$graphicsLifetime step=cast-window")
            }
        } finally {
            // No further draws can use this target on the producer looper.
            target?.producerDetached()
            recordGraphicsOwner()
        }
    }

    fun startReplayClip(source: Window, bounds: Rect, result: (String) -> Unit) {
        gl.post {
            if (clip != null) return@post
            try {
                check(!released && hasFrame && EGL14.eglMakeCurrent(display, window, window, contextGl)) {
                    "Video needs to be playing before making a replay clip"
                }
                val scale = minOf(1.0, 1920.0 / maxOf(bounds.width(), bounds.height()))
                val width = ((bounds.width() * scale).toInt() and -2).coerceAtLeast(2)
                val height = ((bounds.height() * scale).toInt() and -2).coerceAtLeast(2)
                val encoder = ReplayClipEncoder(context.applicationContext, display, contextGl, checkNotNull(config), width, height)
                clip = encoder
                clipResult = result
                copyReplayFrame(source, bounds, encoder)
            } catch (error: Exception) {
                main.post { result("Could not start replay clip: ${error.message ?: error.javaClass.simpleName}") }
            }
        }
    }

    private fun copyReplayFrame(source: Window, bounds: Rect, encoder: ReplayClipEncoder) {
        val requestedAt = System.nanoTime()
        post {
            if (released || clip !== encoder) return@post
            try {
                check(source.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE == 0) {
                    "The viewer window became protected"
                }
                PixelCopy.request(source, Rect(bounds), encoder.pixels, { status ->
                    if (clip === encoder && !released) {
                        try {
                            check(status == PixelCopy.SUCCESS) { "Viewer capture failed (PixelCopy $status)" }
                            videoShader.borrowedContext()
                            encoder.frame(requestedAt)
                            val delayMs = (40L - (System.nanoTime() - requestedAt) / 1_000_000L).coerceAtLeast(0L)
                            gl.postDelayed({ if (clip === encoder) copyReplayFrame(source, bounds, encoder) }, delayMs)
                        } catch (error: Exception) {
                            stopClip("Replay clip failed: ${error.message ?: error.javaClass.simpleName}")
                        } finally {
                            EGL14.eglMakeCurrent(display, window, window, contextGl)
                        }
                    }
                }, gl)
            } catch (error: Exception) {
                gl.post {
                    if (clip === encoder) stopClip("Replay clip failed: ${error.message ?: error.javaClass.simpleName}")
                }
            }
        }
    }

    fun finishReplayClip() {
        gl.post { saveClip() }
    }

    private fun saveClip() {
        val encoder = clip ?: return
        val result = clipResult
        clip = null
        clipResult = null
        try {
            encoder.detachForSave()
            // No EGL calls after dispatch. A drain may wait for EOS for up
            // to three seconds, even when the display is already retiring.
            kotlinx.coroutines.Dispatchers.IO.asExecutor().execute {
                val message = try {
                    encoder.finish()
                } catch (error: Exception) {
                    "Could not save replay recording: ${error.message ?: error.javaClass.simpleName}"
                } finally {
                    encoder.close()
                }
                main.post { result?.invoke(message) }
            }
        } catch (error: Exception) {
            try { encoder.close() } finally {
                main.post { result?.invoke("Could not save replay recording: ${error.message ?: error.javaClass.simpleName}") }
            }
        }
    }

    private fun stopClip(message: String) {
        val encoder = clip
        clip = null
        val result = clipResult
        clipResult = null
        try { encoder?.close() } finally { main.post { result?.invoke(message) } }
    }

    private var decoderTexture: SurfaceTexture? = null
    private var texture = 0
    private var program = 0
    private var imageUniform = -1
    private var transformUniform = -1
    private var positionAttribute = -1
    private var uvAttribute = -1
    private var hasFrame = false
    // GL-owned notification cutoff for the single-context fallback.
    // It suppresses presentation, never producer drainage.
    private var syncDiscardedAtNs=Long.MIN_VALUE
    private var outputWidth = 0
    private var outputHeight = 0
    private val transform = FloatArray(16)
    private val videoShader = SceneVideoShaderState()
    private var transformUploads = 0L
    private var cachedModel: VideoScene? = null
    // Shared by clear archive, authorized Widevine and the TV Cast receiver.
    // Reuses small native vertex buffers during dragging and layout transitions.
    private val quadBuffers = SceneQuadBufferCache()
    private val triangleBatch = SceneTriangleBatch()
    private var trianglesAvailable = false
    private var cachedQuads: List<Pair<java.nio.FloatBuffer, java.nio.FloatBuffer>> = emptyList()
    @Volatile private var failed = false
    @Volatile private var failedReadinessEpoch = -1L
    private fun hasCurrentFailure():Boolean = sceneFailureIsCurrent(failed,failedReadinessEpoch,outputReadiness.generation())
    private var rendered = 0L
    private var lastLogNs = 0L
    private var lastPlanJStageCaptureId:String?=null
    private var lastPipelineWindowRevision = -1L
    private fun pipelineHealthy(): Boolean =
        codecCorrelation?.allowsAcceleratedOutput(System.nanoTime()) == true
    private val pickerOutput = PickerPreviewOutput()
    @Volatile private var codecCorrelation: SceneCodecTimestampCorrelation? = null
    private val frameDemand = SceneFrameDemand()
    private var latchContended=false
    private var latchContentionDraws=0L
    private val pacing = SceneFramePacing()
    private val cadenceGate = SceneFrameCadenceGate()
    private var senderBlankSubmitted = false
    private var localVideoSubmissions = 0L
    private var castVideoSubmissions = 0L
    private var lastCastReportNs = 0L
    private var reducedPreviewInWindow = false
    private fun suppressLocalPreview(): Boolean = castSession != null
    private var displayClock: Choreographer? = null
    private val displayFrame: Choreographer.FrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNs: Long) = guarded {
            val callbackStarted = System.nanoTime()
            if (!suppressLocalPreview() && !frameDemand.hasExplicitDraw() &&
                frameDemand.hasPendingVideo() && cadenceGate.shouldDefer(
                    frameTimeNs, scene?.sourceFrameRate ?: 0.0, selectedDisplayHz,
                    playbackSpeed, thermalForOutput(), pipelineHealthy(),
                pendingAgeNs = frameDemand.pendingAgeNs(callbackStarted),
                ingressAgeNs = ingressAgeNs,
                coalescedPending = frameDemand.hasCoalescedPendingVideo())) {
                pacing.onPacingDeferred()
                Trace.beginSection("PitwallPacingDefer")
                try { displayClock?.postFrameCallback(this) } finally { Trace.endSection() }
                return@guarded
            }
            // A queued async signal can become obsolete if its latest image
            // was submitted by a previous coalesced draw. Never skip geometry.
            val explicitDraw = frameDemand.hasExplicitDraw()
            val newVideo = frameDemand.beginFrame()
            if (!explicitDraw && !suppressLocalPreview() &&
                (if (asyncInput != null) latestAsyncLatchNs <= lastAsyncSubmitted
                 else lastSyncLatchNs > 0L && lastSyncLatchNs <= lastSyncSubmitted)) {
                duplicateAsyncSignals++
                frameDemand.onDrawCompleted()
                return@guarded
            }
            latchContended=false
            val timing = draw()
            if (timing != null) {
                frameDemand.onDrawCompleted()
                val videoPresented = timing.newAsyncVideo ?: (newVideo && !suppressLocalPreview())
                if (videoPresented) cadenceGate.onVideoDraw(frameTimeNs)
                pacing.onDisplayFrame(frameTimeNs, timing.swapNs, videoPresented, timing.glDrawNs, callbackStarted)
            } else {
                // Keep the last codec picture pending until a later surface/bind event.
                // Never spin Choreographer while EGL output is unavailable.
                frameDemand.onDrawUnavailable(newVideo)
                pacing.onDrawUnavailable()
                if(latchContended)latchContentionDraws++
                if(latchContended&&frameDemand.retryLatchContention())displayClock?.postFrameCallback(this)
            }
        }
    }

    /** Swap on display vsync; decoding does not wait for a display callback to release buffers. */
    private fun scheduleDisplayFrame(videoArrived: Boolean = false) {
        val schedule = if (videoArrived) frameDemand.videoArrived(System.nanoTime()) else frameDemand.requestDraw()
        if (schedule) {
            val clock = displayClock ?: Choreographer.getInstance().also { displayClock = it }
            clock.postFrameCallback(displayFrame)
        }
    }

    /** Allow the display to use a seamless 50/100 Hz mode for 50 fps content when supported.
     * Never request a disruptive/non-seamless switch during playback or rotation. */
    private fun applyOutputFrameRateHint() {
        val surface = outputSurface ?: return
        val fps = SceneFrameRatePolicy.composedOutputHint(
            scene?.sourceFrameRate ?: 0.0, playbackSpeed, selectedDisplayHz, thermalForOutput(), pipelineHealthy())
        if (fps == hintedFrameRate) return
        try {
            surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
            hintedFrameRate = fps
            Log.i("GrandVisorSingleDecoder", "SCENE_FRAME_RATE_HINT fps=$fps strategy=SEAMLESS_ONLY " +
                "displayRefreshRateChange=NOT_VERIFIED")
        } catch (error: RuntimeException) {
            // Optional display policy advice must not interrupt the verified decoder path.
            Log.w("GrandVisorSingleDecoder", "SCENE_FRAME_RATE_HINT_UNAVAILABLE ${error.javaClass.simpleName}")
        }
    }

    init { surfaceTextureListener = this; isOpaque = true }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        main.removeCallbacks(glQueueProbe)
        main.post(glQueueProbe)
        displayManager.registerDisplayListener(modeListener, main)
        logDisplayMode("attach")
    }

    override fun onDetachedFromWindow() {
        main.removeCallbacks(glQueueProbe)
        displayManager.unregisterDisplayListener(modeListener)
        previousModeSignature = null
        onDisplaySelected(null)
        super.onDetachedFromWindow()
    }

    fun bind(nextPlayer: ExoPlayer, nextScene: VideoScene, speed: Float = 1f,
             correlation: SceneCodecTimestampCorrelation? = null) {
        val generationChanged = scene?.atlasGeneration?.let { it != nextScene.atlasGeneration } == true
        check(!generationChanged || allowClearAtlasOwnerReuse) {
            "Installed atlas generation requires a new scene input owner"
        }
        if (generationChanged && !ClearSceneOwnerReusePolicy.compatible(checkNotNull(scene),nextScene)) {
            // The controller disables the trial and recreates the regular
            // generation-keyed owner. Do not attach a nonidentifying input.
            onFailure("Clear scene output-owner reuse is incompatible with the new atlas")
            return
        }
        // Even with a retained output context, the old Media3 producer must
        // detach on its application looper before GL can retire its input.
        if (generationChanged) detachDecoderInput("atlas-generation-replaced")
        if (player != null && player !== nextPlayer) detachDecoderInput("player-replaced")
        if (codecCorrelation !== correlation) {
            attachedCodecSurface?.let { codecCorrelation?.atlasFence?.detach(it); codecCorrelation?.detach(it) }
            codecCorrelation = correlation
            attachedCodecSurface?.let {
                correlation?.atlasFence?.attach(it, nextScene.atlasGeneration)
                correlation?.attach(it)
            }
        }
        val normalizedSpeed = speed.takeIf { it.isFinite() && it > 0f } ?: 1f
        val speedChanged = playbackSpeed != normalizedSpeed
        if (speedChanged) {
            codecCorrelation?.resetPipelineHealth(attachedCodecSurface)
        }
        playbackSpeed = normalizedSpeed
        val changed = scene != nextScene
        val rateChanged = speedChanged || scene?.sourceFrameRate != nextScene.sourceFrameRate
        val firstBinding = scene == null
        val continuingInput = codecCorrelation?.atlasFence?.continuesInput(scene, nextScene) == true
        val retainedResize = continuingInput && scene?.let {
            it.atlasWidth != nextScene.atlasWidth || it.atlasHeight != nextScene.atlasHeight
        } == true
        val atlasChanged = !continuingInput && scene?.let { !it.sameEncodedAtlasAs(nextScene) } == true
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
        scene = nextScene
        if (player !== nextPlayer) {
            detachDecoderInput("player-replaced")
            player = nextPlayer
            // A replacement must not produce its first (possibly only paused)
            // image until GL has installed the new atlas epoch and cutoff.
            if (invalidatedEpoch == null) input?.let { attachDecoderInput(it, inputGeneration) }
        }
        if (changed || speedChanged || bindingChanged) {
            if (rateChanged || bindingChanged) main.post {
                if (!released) logDisplayMode(if (speedChanged) "speed-changed" else "source-changed")
            }
            val lifetime = surfaceLifetime.generation()
            val bindingEpoch = outputReadiness.generation()
            gl.post { guarded(lifetime) {
                if (!outputReadiness.matches(bindingEpoch)) return@guarded
                val reveal = !bindingChanged && !rateChanged && !suppressLocalPreview() && hasFrame &&
                    nextScene.visibilityChangeFrom(renderScene) && scene == nextScene &&
                    codecCorrelation?.atlasFence?.ownsScene(nextScene) == true
                if (renderScene != nextScene) lastSubmittedScene = null
                renderScene = nextScene
                if (invalidatedEpoch != null) {
                    renderEpoch = invalidatedEpoch
                    hasFrame = false
                    syncDiscardedAtNs=System.nanoTime()
                    asyncInput?.discard()
                    lastAsyncSubmitted = 0L
                    lastSyncLatchNs = 0L
                    lastSyncSubmitted = 0L
                    latestAsyncLatchNs = 0L
                    frameDemand.discardPendingVideo()
                    firstFrameReported = false
                    lastSubmittedScene = null
                    cadenceGate.reset()
                    if (input != null && inputAtlasGeneration != nextScene.atlasGeneration) {
                        if (inputAtlasGeneration == Long.MIN_VALUE) {
                            // Provisional input had no producer; first binding is safe.
                            inputAtlasGeneration = nextScene.atlasGeneration
                        } else {
                            check(allowClearAtlasOwnerReuse && asyncInput == null && castSession == null)
                            replaceClearDecoderInput(bindingEpoch, lifetime)
                        }
                    }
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
                if (bindingChanged) recordGraphicsOwner()
                if (rateChanged || bindingChanged) applyOutputFrameRateHint()
                // Layout only. Reuse a validated latch without waiting for
                // another display callback. A pending picture keeps its
                // original vsync and only a new PTS can prove motion.
                if (reveal && !frameDemand.hasPendingVideo() && !frameDemand.hasExplicitDraw() &&
                    lastAsyncSubmitted == latestAsyncLatchNs && lastSyncSubmitted == lastSyncLatchNs) {
                    val timing = draw()
                    if (timing != null) {
                        pacing.onLayoutDraw(timing.swapNs,timing.glDrawNs)
                        return@guarded
                    }
                }
                scheduleDisplayFrame()
            } }
        }
    }

    override fun onSurfaceTextureAvailable(output: SurfaceTexture, width: Int, height: Int) {
        detachDecoderInput("output-replaced")
        val lifetime = surfaceLifetime.advance()
        val readinessEpoch = outputReadiness.invalidate()
        onOutputLost()
        outputWidth = width; outputHeight = height
        onOutputSize(width, height)
        gl.post {
            if (!released && surfaceLifetime.matches(lifetime)) {
                failed = false // New valid EGL output may recover a transient loss.
                guarded(lifetime) { initialize(output, readinessEpoch, lifetime); scheduleDisplayFrame() }
            }
        }
    }
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        // Never let a retired TextureView callback reset the new GL queue.
        if (surfaceTexture !== surface) return
        val lifetime = surfaceLifetime.generation()
        val revision = resizeRevision.incrementAndGet()
        outputWidth = width; outputHeight = height
        onOutputSize(width, height)
        gl.post { guarded(lifetime) {
            if (localOutputTexture !== surface || resizeRevision.get() != revision) return@guarded
            // A real framework resize may overwrite the requested dimensions.
            // Coalesce superseded callbacks, but retain a needed restore.
            localBufferState.frameworkResized()
            localBufferObserved = null; localBufferQueries = 0
            senderBlankSubmitted = false
            recordGraphicsOwner(); scheduleDisplayFrame()
        } }
    }
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (released || castGroup!=null || !app.grandvisor.DiagnosticLogs.recording) return
        val timing=app.grandvisor.CameraWindowTiming.active() ?: return
        if (surfaceTexture!==surface || !isAttachedToWindow) return
        val lifetime=surfaceLifetime.generation()
        if (!timing.textureUpdated(graphicsOwnerId,lifetime,System.nanoTime())) return
        // No invalidation, readback, extra surface or blocking wait. A window
        // commit can arrive after the edit ends and must then be ignored.
        val tree=viewTreeObserver
        if (tree.isAlive && isHardwareAccelerated) {
            try {
                tree.registerFrameCommitCallback {
                    if (!released && surfaceLifetime.matches(lifetime))
                        timing.windowCommitted(graphicsOwnerId,lifetime,System.nanoTime())
                }
            } catch (_:IllegalStateException) { /* detached during observation */ }
        }
    }
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        surfaceLifetime.advance()
        outputReadiness.invalidate()
        onOutputLost()
        SceneGraphicsOwners.process.beginRetirement(graphicsOwnerId)
        detachDecoderInput("output-destroyed")
        // GL owns the Surface reference until queued destruction releases it. Clearing it
        // here lost that reference before destroy() and leaked a codec output surface.
        if (!gl.post { try { destroy() } finally { surface.release() } }) {
            // TextureView returns false: the app owns SurfaceTexture release
            // even when the GL loop has already quit on a late lifecycle event.
            surface.release()
            if (SceneGraphicsOwners.process.snapshot().containsKey(graphicsOwnerId))
                SceneGraphicsOwners.process.retirementFailure()
            Log.w("GrandVisorSingleDecoder", "SCENE_OUTPUT_RELEASE_AFTER_GL_THREAD_EXIT")
        }
        return false
    }

    fun release() {
        if (released) return
        released = true
        onDisplaySelected(null)
        surfaceLifetime.advance()
        outputReadiness.invalidate()
        main.removeCallbacks(glQueueProbe)
        SceneGraphicsOwners.process.beginRetirement(graphicsOwnerId)
        detachDecoderInput("scene-released")
        player = null
        surfaceTextureListener = null
        codecCorrelation = null
        scene = null
        onDisplaySelected = {}
        onFailure = {}
        onFirstFrame = {}
        onSceneSubmitted = {}
        onOutputLost = {}
        onOutputSize = { _, _ -> }
        // The framework still owns the attached SurfaceTexture when the
        // listener is removed. Only onSurfaceTextureDestroyed returning false
        // transfers that particular texture to our queued release.
        if (!gl.post { try { destroy() } finally { thread.quitSafely() } }) {
            thread.quitSafely()
            if (SceneGraphicsOwners.process.snapshot().containsKey(graphicsOwnerId))
                SceneGraphicsOwners.process.retirementFailure()
            Log.w("GrandVisorSingleDecoder", "SCENE_GL_RELEASE_QUEUE_CLOSED")
        }
    }

    private fun initialize(output: SurfaceTexture, readinessEpoch: Long, lifetime: Long) {
        destroy()
        check(SceneGraphicsOwners.process.snapshot().values.none { it.backend == "LATCH_RETIRING" }) {
            "Previous decoder texture is awaiting GPU retirement; retry playback after it drains"
        }
        graphicsLifetime = lifetime
        renderEpoch = readinessEpoch
        renderScene = scene
        val acquired = SceneEglDisplays.acquire()
        displayLease = acquired
        display = acquired.display
        val attributes = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8)
        val selected = checkNotNull(
            SceneColorOnlyEgl.choose(display, attributes + intArrayOf(0x3142, 1, EGL14.EGL_NONE), "clear-recordable")
                ?: SceneColorOnlyEgl.choose(display, attributes + EGL14.EGL_NONE, "clear")
        ) { "No GLES2 configuration" }
        config = selected
        contextGl = EGL14.eglCreateContext(display, selected, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        localOutputTexture = output
        val displaySurface = Surface(output)
        outputSurface = displaySurface
        window = EGL14.eglCreateWindowSurface(display, selected, displaySurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, window, window, contextGl)) { "Unable to bind scene output" }
        SceneColorOnlyEgl.discardAfterSwap(display, window, "clear-local")
        // Display callbacks already limit swaps to one per vsync. A second, blocking
        // EGL swap interval can hold this same GL thread while codec frames wait to be
        // latched. Let the platform reject interval zero if the driver requires one.
        val asynchronousSwap = EGL14.eglSwapInterval(display, 0)
        Log.i("GrandVisorSingleDecoder", "SCENE_SWAP_INTERVAL requested=0 accepted=$asynchronousSwap pacing=CHOREOGRAPHER")
        applyOutputFrameRateHint()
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
        transformUniform = GLES20.glGetUniformLocation(program, "st")
        positionAttribute = GLES20.glGetAttribLocation(program, "p")
        uvAttribute = GLES20.glGetAttribLocation(program, "uv")
        check(imageUniform >= 0 && transformUniform >= 0 && positionAttribute >= 0 && uvAttribute >= 0) {
            "Scene shader input locations are unavailable"
        }
        // This context uses one program for the local and Cast output windows.
        // The independent decoder latch has its own shared context and state.
        videoShader.reset()
        bindVideoProgram()
        createDecoderTexture()
        val independent = if (asyncLatchDisabled) null else try {
            SceneAsyncTextureLatch.tryCreate(display, selected, contextGl, texture, false, gl)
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
        initializeDecoderInput(independent, readinessEpoch, lifetime)
    }

    private fun createDecoderTexture() {
        val textures = IntArray(1); GLES20.glGenTextures(1, textures, 0); texture = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    /** Reuse only the clear synchronous EGL output. Old BufferQueue notifications
     * remain bound to the retired SurfaceTexture and cannot label the new input. */
    private fun replaceClearDecoderInput(readinessEpoch: Long, lifetime: Long) {
        check(window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, window, window, contextGl))
        val oldInput = input
        val oldTexture = decoderTexture
        input = null
        decoderTexture = null
        inputGeneration = -1L
        oldTexture?.setOnFrameAvailableListener(null)
        decoderIngress?.close(); decoderIngress = null
        oldInput?.release()
        oldTexture?.release()
        if (texture != 0) GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
        texture = 0
        createDecoderTexture()
        initializeDecoderInput(null, readinessEpoch, lifetime)
        Log.i("PitwallGraphics", "SCENE_CLEAR_OUTPUT_RETAINED owner=$graphicsOwnerId inputGeneration=$inputAtlasGeneration")
    }

    private fun initializeDecoderInput(independent: SceneAsyncTextureLatch?, readinessEpoch: Long, lifetime: Long) {
        inputAtlasGeneration = renderScene?.atlasGeneration ?: Long.MIN_VALUE
        ingressAgeNs = 0L
        asyncInput = independent
        val frames = independent?.frames ?: SurfaceTexture(texture)
        decoderTexture = frames
        graphicsAtlasWidth = 0
        graphicsAtlasHeight = 0
        renderScene?.let { applyDecoderBufferSize(frames, it.atlasWidth, it.atlasHeight) }
        if (independent != null) {
            independent.start(report = { event ->
                if (!released && asyncInput === independent && surfaceLifetime.matches(lifetime) &&
                    codecCorrelation?.terminal != true) {
                    ingressAgeNs = (event.latchedNs - event.lastNs).coerceAtLeast(0L)
                    pacing.onTextureLatched(event.latchedNs, event.latchedNs - event.startedNs,
                        event.timestampNs, callbackArrivalNs = event.lastNs,
                        timestampEpoch = codecCorrelation?.presentationGeneration ?: 0L)
                    codecCorrelation?.onTextureLatched(input, event.timestampNs, event.latchedNs)
                    latestAsyncLatchNs = event.latchedNs
                }
            }, signal = signal@{
                if (released || !surfaceLifetime.matches(lifetime) || decoderTexture !== frames ||
                    codecCorrelation?.terminal == true) {
                    staleIngress.incrementAndGet()
                    return@signal
                }
                guarded(lifetime) {
                if (asyncInput === independent && decoderTexture === frames) {
                    // Never reacquire the decoder's image lock merely to
                    // drain counters before scheduling a display callback.
                    hasFrame = true
                    if (suppressLocalPreview()) {
                        reducedPreviewInWindow = true
                        if (!senderBlankSubmitted) scheduleDisplayFrame()
                    } else {
                        senderBlankSubmitted = false
                        // A coalesced worker notification may refer to the
                        // image already submitted. Do not redraw/swap it.
                        // Geometry/surface requests still use requestDraw().
                        if (latestAsyncLatchNs > lastAsyncSubmitted)
                            scheduleDisplayFrame(videoArrived = true)
                        else duplicateAsyncSignals++
                    }
                }
            } }, failure = { error -> guarded(lifetime) { throw error } })
        } else {
        val ingress = SceneDecoderIngress(gl) { count, firstNs, lastNs ->
            if (released || !surfaceLifetime.matches(lifetime) || decoderTexture !== frames)
                staleIngress.addAndGet(count.toLong())
            guarded(lifetime) {
                if (decoderTexture === frames && !released) {
                    val callbackStarted = System.nanoTime()
                    ingressNotifications += count
                    ingressCoalesced += count - 1L
                    ingressMaxWaitNs = maxOf(ingressMaxWaitNs, (callbackStarted - firstNs).coerceAtLeast(0L))
                    Trace.beginSection("PitwallDecoderFrameCallback")
                    try {
                    // A decoder can exhaust its output BufferQueue while the EGL display
                    // swap is blocked. Latch promptly to release the prior codec buffer;
                    // coalesce only the *drawing* onto a Choreographer vsync.
                    val bindStarted = System.nanoTime()
                    check(window != EGL14.EGL_NO_SURFACE &&
                        EGL14.eglMakeCurrent(display, window, window, contextGl)) { "Scene GL context unavailable" }
                    val eglBindNs = System.nanoTime() - bindStarted
                    val latchStarted = System.nanoTime()
                    Trace.beginSection("PitwallTextureLatch")
                    try { frames.updateTexImage() } finally { Trace.endSection() }
                    // Release the queued producer image even when its
                    // notification belongs to an obsolete atlas. Do not
                    // report it as a frame from the current mapping.
                    // Keep draining during release so the producer never loses
                    // its consumer. Do not draw or attribute a terminal image.
                    if (codecCorrelation?.terminal == true) {
                        staleIngress.addAndGet(count)
                        return@guarded
                    }
                    if(lastNs<=syncDiscardedAtNs)return@guarded
                    frames.getTransformMatrix(transform)
                    hasFrame = true
                    rendered++
                    val latchedAt = System.nanoTime()
                    lastSyncLatchNs = latchedAt
                    ingressAgeNs = (latchedAt - lastNs).coerceAtLeast(0L)
                    val sourceTimestampNs = frames.timestamp
                    pacing.onTextureLatched(latchedAt, latchedAt - latchStarted, sourceTimestampNs,
                        eglBindNs, callbackArrivalNs = lastNs,
                        timestampEpoch = codecCorrelation?.presentationGeneration ?: 0L)
                    codecCorrelation?.onTextureLatched(input, sourceTimestampNs, latchedAt)
                    // Keep latching for the TV producer. Submit a black local
                    // frame once, not a periodic moving video preview.
                    if (suppressLocalPreview()) {
                        reducedPreviewInWindow = true
                        if (!senderBlankSubmitted) scheduleDisplayFrame()
                    } else {
                        senderBlankSubmitted = false
                        scheduleDisplayFrame(videoArrived = true)
                    }
                    } finally { Trace.endSection() }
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
            post { if (outputReadiness.matches(readinessEpoch)) attachDecoderInput(surface, lifetime) }
    }

    // The opaque controller surface is already black during baked Cast.
    // Change only its default allocation size, not the decoder or encoder.
    private fun requestLocalBuffer(producerOnly: Boolean) {
        // Avoid constructing a Size on every 50/60Hz frame.
        val width = outputWidth
        val height = outputHeight
        if (!localBufferState.needsRequest(width, height, producerOnly)) return
        val target = LocalPreviewBufferPolicy.size(width, height, producerOnly) ?: return
        val owner = localOutputTexture ?: return
        try {
            owner.setDefaultBufferSize(target.width, target.height)
            localBufferState.applied(target, producerOnly)
            localBufferObserved = null
            localBufferQueries = 4
        } catch (error: RuntimeException) {
            Log.w("GrandVisorSingleDecoder", "LOCAL_PREVIEW_BUFFER_REQUEST_FAILED producerOnly=$producerOnly", error)
            // Do not turn an optional graphics optimization into a playback failure.
            localBufferQueries = 0
            // Distinguish attempted from accepted size; retain the restoration
            // obligation even across framework resize or a partial failure.
            if (localBufferState.failed(target, producerOnly)) throw error
        }
    }

    private fun observeLocalBuffer() {
        if (localBufferQueries <= 0) return
        localBufferQueries--
        val value = IntArray(1)
        if (!EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, value, 0)) { EGL14.eglGetError(); return }
        val width = value[0]
        if (!EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, value, 0)) { EGL14.eglGetError(); return }
        val height = value[0]
        if (width <= 0 || height <= 0) return
        val observed = LocalPreviewBufferPolicy.Size(width, height)
        if (observed != localBufferObserved) {
            localBufferObserved = observed
            Log.i("GrandVisorSingleDecoder", "LOCAL_PREVIEW_BUFFER owner=$graphicsOwnerId requested=${localBufferState.requested} accepted=${localBufferState.accepted} observed=$observed producerOnly=${suppressLocalPreview()} vendorBytes=NOT_MEASURED")
            recordGraphicsOwner()
        }
        if (observed == localBufferState.accepted) localBufferQueries = 0
    }

    // Once per diagnostic interval. A busy worker retains its counters
    // for the next interval. Sampling or teardown must never wait here.
    private fun drainAsyncStats(): Boolean {
        val stats = asyncInput?.takeStats() ?: return false
        ingressNotifications += stats.notifications
        ingressCoalesced += stats.coalesced
        ingressMaxWaitNs = maxOf(ingressMaxWaitNs, stats.maxWaitNs)
        rendered += stats.latches
        asyncFenceWaits += stats.fenceWaits
        asyncFenceMaxNs = maxOf(asyncFenceMaxNs, stats.maxFenceWaitNs)
        asyncFenceTotalNs += stats.fenceWaitTotalNs
        return true
    }

    // Owned and consumed synchronously on this GL looper.
    private class DrawTiming(var glDrawNs:Long=0L, var swapNs:Long=0L, var newAsyncVideo:Boolean?=null)
    private val drawTiming=DrawTiming()

    private fun draw(): DrawTiming? {
        val surfaceEpoch = renderEpoch
        if (!outputReadiness.matches(surfaceEpoch)) return null
        val model = renderScene ?: return null
        if (!outputReadiness.matches(surfaceEpoch) || !atlasCurrent(model)) return null
        if (window == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, window, window, contextGl)) return null
        bindVideoProgram()
        val producerOnly = suppressLocalPreview()
        // Retain the previous front buffer until a real fenced sample arrives.
        if (allowClearAtlasOwnerReuse && !producerOnly && !hasFrame && model.atlasGeneration != 0L) return null
        requestLocalBuffer(producerOnly)
        val drawStarted = System.nanoTime()
        var sampledScene = model
        Trace.beginSection("PitwallGlDraw")
        fun clearOutput(){
            GLES20.glViewport(0, 0, outputWidth, outputHeight)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        }
        val sampledAt = try {
            if(!hasFrame||producerOnly){clearOutput();0L} else {
                val independent=asyncInput
                if(independent!=null){
                    // Keep the front buffer if the latch owns the texture.
                    // Do not submit an unused full-window GPU clear.
                    val sampled=independent.trySample(transform, { timestamp, latch -> atlasSampleAllowed(model, timestamp, latch) }) {
                        clearOutput()
                        sampledScene = drawVideoGl(model)
                    }
                        ?:run{latchContended=true;return null}
                    if(sampled==0L) {
                        if (model.atlasGeneration != 0L) { latchContended=true; return null }
                        clearOutput()
                    }
                    sampled
                }else{
                    if (!atlasSampleAllowed(model, decoderTexture?.timestamp ?: 0L, lastSyncLatchNs)) {
                        latchContended=true; return null
                    }
                    clearOutput()
                    sampledScene = drawVideoGl(model)
                    0L
                }
            }
        } finally { Trace.endSection() }
        // This EGL window feeds a TextureView. HWUI owns the display
        // submission, so asking its producer for scanout timestamps cannot
        // qualify presentation. The separate SurfaceView owns its probe.
        if (app.grandvisor.DiagnosticLogs.recording && hasFrame && !producerOnly && !loggedSubmissionOnly) {
            loggedSubmissionOnly = true
            Log.i("PitwallScenePresent","owner=$graphicsOwnerId outputLifetime=$graphicsLifetime " +
                "scope=TEXTURE_VIEW_SUBMISSION_ONLY physicalPresentation=UNVERIFIED")
        }
        if (!outputReadiness.matches(surfaceEpoch) || !atlasCurrent(model)) return null
        val swapStarted = System.nanoTime()
        Trace.beginSection("PitwallEglSwap")
        try { check(EGL14.eglSwapBuffers(display, window)) { "Scene output swap failed" } }
        finally { Trace.endSection() }
        val swapCompleted = System.nanoTime()
        val sampledLatchNs = if (asyncInput != null) sampledAt else lastSyncLatchNs
        observeLocalBuffer()
        val independent = asyncInput != null
        val submittedVideo = !producerOnly && hasFrame && (!independent || sampledAt > 0L) &&
            (model.atlasGeneration == 0L || codecCorrelation?.atlasFence?.recordSubmission(input,
                model.atlasGeneration, sampledLatchNs) == true)
        if (submittedVideo) codecCorrelation?.observeSelectionSubmission(
            sampledScene, surfaceEpoch, swapCompleted, input, sampledLatchNs, textureSwap = true,
            trackSwap = app.grandvisor.DiagnosticLogs.recording)
        val newAsyncVideo = if (independent) submittedVideo && sampledAt > lastAsyncSubmitted else null
        if (newAsyncVideo == true) lastAsyncSubmitted = sampledAt
        if (!independent && submittedVideo) lastSyncSubmitted = lastSyncLatchNs
        if (producerOnly) {
            if (!senderBlankSubmitted) Log.i("PitwallCast", "CAST_LOCAL_PREVIEW_BLANKED owner=$graphicsOwnerId localVideoSubmitted=false")
            senderBlankSubmitted = true
            reducedPreviewInWindow = true
        } else if (submittedVideo) {
            localVideoSubmissions++
            if (independent) codecCorrelation?.onSampledSwapSubmitted(input, swapCompleted, sampledAt)
            else codecCorrelation?.onSwapSubmitted(input, swapCompleted)
        }
        if (submittedVideo && !producerOnly) {
            pickerOutput.afterSwap(codecCorrelation, sampledScene, sampledLatchNs, swapCompleted,
                display, config, contextGl, window, positionAttribute, uvAttribute,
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
                        "SCENE_FIRST_GL_OUTPUT renderer=TextureView epoch=$surfaceEpoch atlasGeneration=${model.atlasGeneration} " +
                            "physicalPresentation=NOT_MEASURED")
                    onFirstFrame()
                }
            }
        }
        val now = System.nanoTime()
        if (now - lastLogNs >= 5_000_000_000L) {
            val statsAvailable = drainAsyncStats()
            asyncInput?.let { worker ->
                Log.i("PitwallGraphics",
                    "SCENE_ASYNC_FENCE_WAIT owner=$graphicsOwnerId waits=$asyncFenceWaits " +
                        "maxNs=$asyncFenceMaxNs totalNs=$asyncFenceTotalNs duplicateSignalsSkipped=$duplicateAsyncSignals " +
                        "statsDrained=$statsAvailable ${worker.takeSamplePressure()} vendorBytes=NOT_MEASURED")
            }
            duplicateAsyncSignals = 0L
            asyncFenceWaits = 0L; asyncFenceMaxNs = 0L; asyncFenceTotalNs = 0L
            val metrics = pacing.snapshotAndReset()
            Log.i("GrandVisorSingleDecoder", "SCENE_DECODER_INGRESS notifications=$ingressNotifications async=${asyncInput!=null} lastIngressUs=${ingressAgeNs/1000L} coalesced=$ingressCoalesced maxGlWaitMs=${ingressMaxWaitNs / 1_000_000L}")
            ingressNotifications = 0; ingressCoalesced = 0; ingressMaxWaitNs = 0
            val expectedFps = SceneFrameRatePolicy.composedOutputHint(
                scene?.sourceFrameRate ?: 0.0, playbackSpeed, selectedDisplayHz,
                thermalForOutput(), pipelineHealthy())
            val windowRevision = codecCorrelation?.pipelineWindowRevision(input) ?: -1L
            if (windowRevision >= 0L && windowRevision == lastPipelineWindowRevision && !reducedPreviewInWindow)
                codecCorrelation?.recordPipelineWindow(input, now, now - lastLogNs, expectedFps, metrics,
                    windowRevision, model.windows.size, latchContentionDraws)
            lastPipelineWindowRevision = windowRevision
            if (reducedPreviewInWindow) Log.i("GrandVisorSingleDecoder", "SCENE_LOCAL_PREVIEW_SUPPRESSED receiver=BAKED_CAST localVideoFps=0")
            reducedPreviewInWindow = false
            val correlation = codecCorrelation?.snapshotAndReset(input)
            // Five-second trace samples of GL stages, not video scanout.
            Trace.setCounter("PitwallTextureSceneLatched5s",
                metrics.latched.coerceAtLeast(0L))
            Trace.setCounter("PitwallTextureSceneGlSubmits5s",
                metrics.presented.coerceAtLeast(0L))
            Log.i("GrandVisorSingleDecoder", "SINGLE_DECODER_SCENE output=${outputWidth}x$outputHeight inputTextures=1 outputViews=1 sources=${model.sources} windows=${model.windows.size} frames=$rendered " +
                "pacingLatched=${metrics.latched} pacingPresented=${metrics.presented} " +
                "callbackGaps45ms=${metrics.callbackGaps} displayGaps45ms=${metrics.displayGaps} " +
                "slowSwaps18ms=${metrics.slowSwaps} maxCallbackGapMs=${metrics.maxCallbackGapMs} " +
                "maxDisplayGapMs=${metrics.maxDisplayGapMs} maxSwapMs=${metrics.maxSwapMs} " +
                "slowDraws18ms=${metrics.slowDraws} maxGlDrawMs=${metrics.maxDrawMs} " +
                "slowLatches18ms=${metrics.slowLatches} maxLatchMs=${metrics.maxLatchMs} " +
                "maxVsyncCallbackDelayMs=${metrics.maxVsyncCallbackDelayMs} " +
                "timestampEpochTransitions=${metrics.timestampEpochTransitions} crossEpochBacksteps=${metrics.crossEpochBacksteps} " +
                "surfaceTimestampRegressions=${metrics.surfaceTimestampRegressions} maxTimestampBackstepNs=${metrics.maxTimestampBackstepNs} atlasEpoch=$inputAtlasGeneration " +
                "drawsWithoutNewVideo=${metrics.noNewVideoDraws} " +
                "videoDrawPacingDeferrals=${metrics.pacingDeferrals} " +
                "coalescedTextureLatches=${frameDemand.takeCoalescedVideoArrivals()} " +
                "unavailableSurfaceDraws=${metrics.unavailableDraws} latchContentionDraws=$latchContentionDraws " +
                "callbackIntervalsBins13_19_23_30_45_100=${metrics.callbackIntervals.compact()} " +
                "sourceTimestampBins13_19_23_30_45_100=${metrics.textureTimestampIntervals.compact()} " +
                "videoVsyncBins13_19_23_30_45_100=${metrics.displayIntervals.compact()} " +
                "allVsyncBins13_19_23_30_45_100=${metrics.allVsyncIntervals.compact()} " +
                "eglBindMaxMs=${metrics.eglBindDurations.maxMs.toInt()} " +
                "latchP95UpperMs=${metrics.latchDurations.percentileUpperMs(95)} " +
                "glSubmitP95UpperMs=${metrics.glDrawDurations.percentileUpperMs(95)} " +
                "eglSwapP95UpperMs=${metrics.eglSwapDurations.percentileUpperMs(95)} " +
                "choreographerDelayP95UpperMs=${metrics.callbackDelays.percentileUpperMs(95)} " +
                "glQueueProbeSamples=${metrics.glQueueDelays.count} " +
                "glQueueP95UpperMs=${metrics.glQueueDelays.percentileUpperMs(95)} " +
                "glQueueMaxMs=${metrics.glQueueDelays.maxMs.toInt()} " +
                "glThreadPriority=DISPLAY " +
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
                "outputSurfaceId=${outputSurface?.let { System.identityHashCode(it) } ?: 0} outputSize=${outputWidth}x${outputHeight} " +
                "decoderAtlas=${scene?.atlasWidth ?: 0}x${scene?.atlasHeight ?: 0} " +
                SceneBufferQueueEvidence.cadenceFields(metrics.latched, metrics.presented,
                    if (lastLogNs > 0L) now - lastLogNs else 0L, selectedDisplayHz, expectedFps) + " " +
                "bufferQueueStage=${SceneBufferQueueEvidence.stage(metrics.latched, metrics.presented, metrics.callbackGaps, metrics.slowSwaps, metrics.unavailableDraws,latchContentionDraws)} " +
                "bufferQueuePlatformDepth=NOT_MEASURED " +
                "gpuSubmitNotGpuCompletion=true physicalPresentation=NOT_MEASURED")
            val captureId=app.grandvisor.PlanJCaptureScope.id
            if(captureId!=null&&captureId==lastPlanJStageCaptureId&&lastLogNs>0L){
                // Compact dedicated log; do not depend on the platform logcat
                // message size limit for the older verbose scene summary.
                Log.i("PitwallPlanJ","PLAN_J_VIDEO_STAGE captureId=$captureId uptimeMs=${android.os.SystemClock.elapsedRealtime()} intervalMs=${(now-lastLogNs)/1_000_000L} "+
                    "owner=$graphicsOwnerId epoch=$surfaceEpoch route=TEXTURE latched=${metrics.latched} uniqueSubmits=${metrics.presented} "+
                    "maxGapMs=${metrics.maxDisplayGapMs} maxLatchMs=${metrics.maxLatchMs} maxSwapMs=${metrics.maxSwapMs} "+
                    "callbackGaps=${metrics.callbackGaps} duplicateDraws=${metrics.noNewVideoDraws} deferrals=${metrics.pacingDeferrals} "+
                    "transformUploads=$transformUploads "+
                    "unavailableDraws=${metrics.unavailableDraws} timestampRegressions=${metrics.surfaceTimestampRegressions} "+
                    "codecCallbacks=${correlation?.codecFrames?:-1L} codecMatchedLatches=${correlation?.matchedLatches?:-1L} "+
                    "latchP95Ms=${metrics.latchDurations.percentileUpperMs(95)} submitP95Ms=${metrics.glDrawDurations.percentileUpperMs(95)} "+
                    "swapP95Ms=${metrics.eglSwapDurations.percentileUpperMs(95)} physicalPresentation=UNKNOWN")
            }
            lastPlanJStageCaptureId=captureId
            transformUploads = 0L
            latchContentionDraws=0L
            lastLogNs = now
        }
        drawTiming.glDrawNs=swapStarted-drawStarted
        drawTiming.swapNs=swapCompleted-swapStarted
        drawTiming.newAsyncVideo=newAsyncVideo
        return drawTiming
    }

    private fun atlasCurrent(model: VideoScene): Boolean = codecCorrelation?.atlasFence?.current(model.atlasGeneration) ?: (model.atlasGeneration == 0L)

    private fun atlasSampleAllowed(model: VideoScene, timestampNs: Long, latchNs: Long): Boolean =
        codecCorrelation?.atlasFence?.allows(input, model.atlasGeneration, timestampNs, latchNs)
            ?: (model.atlasGeneration == 0L)

    private fun bindVideoProgram() {
        if (!videoShader.bindingRequired) return
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform1i(imageUniform, 0)
        GLES20.glEnableVertexAttribArray(positionAttribute)
        GLES20.glEnableVertexAttribArray(uvAttribute)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        videoShader.markBound()
    }

    private fun drawVideoGl(requested: VideoScene): VideoScene {
        val model = codecCorrelation?.atlasFence?.sceneForSample(requested) ?: requested
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        if (videoShader.updateTransform(transform)) {
            GLES20.glUniformMatrix4fv(transformUniform, 1, false, transform, 0)
            transformUploads++
        }
        if (cachedModel != model) {
            trianglesAvailable = triangleBatch.update(model)
            cachedQuads = if (trianglesAvailable) emptyList() else quadBuffers.update(model)
            cachedModel = model
        }
        if (trianglesAvailable) {
            if (triangleBatch.vertexCount > 0) {
                if (videoShader.needsVertexBinding(triangleBatch.positions, triangleBatch.uv)) {
                    GLES20.glVertexAttribPointer(positionAttribute, 2, GLES20.GL_FLOAT, false, 0, triangleBatch.positions)
                    GLES20.glVertexAttribPointer(uvAttribute, 2, GLES20.GL_FLOAT, false, 0, triangleBatch.uv)
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, triangleBatch.vertexCount)
            }
            return model
        }
        videoShader.discardAttributes()
        for ((positions, coordinates) in cachedQuads) {
            GLES20.glVertexAttribPointer(positionAttribute, 2, GLES20.GL_FLOAT, false, 0, positions)
            GLES20.glVertexAttribPointer(uvAttribute, 2, GLES20.GL_FLOAT, false, 0, coordinates)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        return model
    }

    private fun recordGraphicsOwner() {
        SceneGraphicsOwners.process.record(graphicsOwnerId, SceneGraphicsOwners.Owner(
            "TextureView", graphicsLifetime, renderEpoch,
            (if (contextGl != EGL14.EGL_NO_CONTEXT) 1 else 0) + (if (asyncInput != null) 1 else 0),
            (if (window != EGL14.EGL_NO_SURFACE) 1 else 0) + (if (castVideoSurface != EGL14.EGL_NO_SURFACE) 1 else 0),
            if (decoderTexture != null) 1 else 0,
            graphicsAtlasWidth, graphicsAtlasHeight, outputWidth.coerceAtLeast(0), outputHeight.coerceAtLeast(0),
            localBufferWidth = localBufferObserved?.width ?: 0, localBufferHeight = localBufferObserved?.height ?: 0,
            castGroup = castGroup))
    }

    private fun guarded(lifetime: Long = surfaceLifetime.generation(), action: () -> Unit) {
        if (released || hasCurrentFailure() || !surfaceLifetime.matches(lifetime)) return
        val bindingEpoch = outputReadiness.generation()
        try { action() } catch (error: Exception) {
            // A late failure from a destroyed output is not a failure of the
            // replacement scene. Its queued teardown still owns its resources.
            if (released || !surfaceLifetime.matches(lifetime) || !outputReadiness.matches(bindingEpoch)) return
            recordGraphicsOwner()
            val retryLatch = error is SceneAsyncTextureLatch.Fault && asyncInput != null && !asyncLatchDisabled
            if (retryLatch) asyncLatchDisabled = true
            val previousOutput = localOutputTexture
            failedReadinessEpoch = bindingEpoch
            failed = true
            val reason = "Single-decoder scene output: ${error.message ?: error.javaClass.simpleName}".take(200)
            Log.w("GrandVisorSingleDecoder", reason)
            main.post {
                if (released || !surfaceLifetime.matches(lifetime) || !outputReadiness.matches(bindingEpoch) ||
                    failedReadinessEpoch != bindingEpoch) return@post
                if (retryLatch && previousOutput != null && isAvailable && surfaceTexture === previousOutput) {
                    Log.w("PitwallGraphics", "SCENE_ASYNC_LATCH_RECOVERY sameProtection=true decoderRebind=true")
                    // The existing availability path invalidates output readiness,
                    // detaches Media3 on its looper, then retires old GL resources.
                    onSurfaceTextureAvailable(previousOutput, width, height)
                    return@post
                }
                detachDecoderInput("output-failed")
                gl.post { if (!released && surfaceLifetime.matches(lifetime) && hasCurrentFailure() &&
                    failedReadinessEpoch == bindingEpoch) destroy() }
                onFailure(reason)
            }
        }
    }

    private fun destroy() {
        val steps = SceneReleaseSteps { step, error ->
            Log.w("GrandVisorSingleDecoder", "SCENE_RELEASE_FAILED owner=$graphicsOwnerId epoch=$graphicsLifetime step=$step", error)
        }
        steps.run("codec-correlation") { input?.let { codecCorrelation?.detach(it) } }
        steps.run("display-clock") { displayClock?.removeFrameCallback(displayFrame) }
        displayClock = null
        frameDemand.reset()
        cadenceGate.reset()
        lastLogNs = 0L;lastPlanJStageCaptureId=null
        lastPipelineWindowRevision = -1L
        val endedCapture = castSession
        steps.run("baked-cast") { stopBakedCastOnGl() }
        steps.run("capture-notification") { endedCapture?.captureFailed("The viewer video output was replaced") }
        steps.run("recording") { saveClip() }
        config = null
        // The independent latch clears its listener on its owning worker.
        steps.run("decoder-listener") { if (asyncInput == null) decoderTexture?.setOnFrameAvailableListener(null) }
        steps.run("decoder-ingress") { decoderIngress?.close(); decoderIngress = null }
        val independent = asyncInput.also { asyncInput = null }
        ingressNotifications = 0; ingressCoalesced = 0; ingressMaxWaitNs = 0
        asyncFenceWaits = 0L; asyncFenceMaxNs = 0L; asyncFenceTotalNs = 0L
        input?.let { Log.i("GrandVisorSingleDecoder", "SCENE_CODEC_INPUT_RELEASE " +
            "renderer=TextureView surfaceId=${System.identityHashCode(it)} " +
            "outputEpoch=${surfaceLifetime.generation()} thread=GL") }
        inputGeneration = -1L
        val oldInput = input
        val oldTexture = decoderTexture
        input = null; decoderTexture = null; hasFrame = false
        inputAtlasGeneration = Long.MIN_VALUE
        lastSubmittedScene = null
        syncDiscardedAtNs=Long.MIN_VALUE
        steps.run("decoder-surface") { oldInput?.release() }
        var latchRetired = independent == null
        steps.run("decoder-async-latch") { independent?.close(); latchRetired = true }
        lastAsyncSubmitted = 0L
        lastSyncLatchNs = 0L
        lastSyncSubmitted = 0L
        latestAsyncLatchNs = 0L
        duplicateAsyncSignals = 0L
        pacing.reset()
        latchContentionDraws=0L
        steps.run("decoder-texture") { if (independent == null) oldTexture?.release() }
        firstFrameReported = false
        renderEpoch = -1L
        if (display != EGL14.EGL_NO_DISPLAY) {
            // Android can have unbound this GL looper after a rotation, stop or
            // SurfaceFlinger output handoff. GL deletion requires this exact
            // context to be current on the owning GL thread.
            var canDeleteGlObjects = false
            steps.run("picker-output") { pickerOutput.close(display) }
            steps.run("egl-bind-for-retirement") {
                canDeleteGlObjects = contextGl != EGL14.EGL_NO_CONTEXT &&
                    window != EGL14.EGL_NO_SURFACE &&
                    EGL14.eglMakeCurrent(display, window, window, contextGl)
            }
            loggedSubmissionOnly = false
            if (canDeleteGlObjects) {
                steps.run("gl-program") { if (program != 0) GLES20.glDeleteProgram(program) }
                steps.run("gl-texture") { if (texture != 0 && latchRetired) GLES20.glDeleteTextures(1, intArrayOf(texture), 0) }
            } else if (program != 0 || texture != 0) {
                // EGL context destruction reclaims its owned GPU objects.
                // Do not issue GLES commands against a stale/foreign context.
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
        val oldOutput = outputSurface
        outputSurface = null
        localOutputTexture = null; localBufferState.reset(); localBufferObserved = null; localBufferQueries = 0
        steps.run("output-surface") { oldOutput?.release() }
        hintedFrameRate = -1f
        display = EGL14.EGL_NO_DISPLAY; contextGl = EGL14.EGL_NO_CONTEXT; window = EGL14.EGL_NO_SURFACE
        // Dedicated scene GL looper: retire EGL thread-local driver state
        // after unbinding/destroying this context, not while another owner
        // is current. The shared display registry still owns eglTerminate.
        steps.run("egl-thread") { check(EGL14.eglReleaseThread()) }
        cachedModel = null
        cachedQuads = emptyList()
        quadBuffers.clear()
        triangleBatch.clear()
        trianglesAvailable = false
        videoShader.reset()
        transformUploads = 0L
        texture = 0; program = 0
        imageUniform = -1; transformUniform = -1; positionAttribute = -1; uvAttribute = -1
        graphicsLifetime = -1L
        graphicsAtlasWidth = 0; graphicsAtlasHeight = 0
        SceneGraphicsOwners.process.remove(graphicsOwnerId, steps.failedCount)
    }
}
