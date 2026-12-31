package app.grandvisor.scene

import android.graphics.Color
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.EGL14
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Two bounded GPU inputs. The encoder never owns or latches the Media3 decoder SurfaceTexture. */
internal class BakedCastGpuCapture(
    private val gl: Handler,
    private val width: Int,
    private val height: Int,
    private val overlay: BakedCastOverlay,
    private val drawVideo: (VideoTarget) -> Unit,
    private val detachVideo: (VideoTarget) -> Unit,
    private val castGroup: Long? = null,
    // Offline software-emulator diagnostic only, not a production or CI
    // deadline change. Actual Cast always uses the bounded normal deadline.
    private val offlineProofDeadlineMs: Long? = null,
) : AutoCloseable {
    init {
        require(offlineProofDeadlineMs == null ||
            app.grandvisor.BuildConfig.DEBUG && castGroup == null && offlineProofDeadlineMs in 2_000L..5_000L)
    }
    data class DrawnAtlas(val scene: VideoScene, val sourcePtsUs: Long?)

    internal class VideoTarget(val surface: Surface, val width: Int, val height: Int, val fail: (Exception) -> Unit) {
        private data class StampedScene(val timestampNs: Long, val atlas: DrawnAtlas)
        private val retirement = ProducerRetirement()
        private val submitted = java.util.concurrent.atomic.AtomicReference<StampedScene?>()
        val closed get() = retirement.closed
        fun attachProducer() = retirement.attach()
        fun producerDetached() = retirement.detach()
        fun retire(release: () -> Unit) = retirement.retire(release)
        fun stampScene(timestampNs: Long, scene: VideoScene, sourcePtsUs: Long?) {
            submitted.set(StampedScene(timestampNs, DrawnAtlas(scene, sourcePtsUs)))
        }
        fun takeScene(timestampNs: Long): DrawnAtlas? =
            submitted.getAndSet(null)?.takeIf { it.timestampNs == timestampNs }?.atlas
    }

    private val main = Handler(Looper.getMainLooper())
    private val shader = BakedCastLayerCompositor(overlay.backgroundArgb, width, height)
    private var video: Input? = null
    private var ui: Input? = null
    private var videoTarget: VideoTarget? = null
    @Volatile private var closed = false
    private var captureFailed = false
    private var awaitingDraw = false

    private class Request(val complete: (BakedCastVideoPlacement) -> Unit, val fail: (Exception) -> Unit) {
        val startedNs = System.nanoTime()
        var videoReadyNs = 0L
        var overlayReadyNs = 0L
        var videoReady = false
        var uiReady = false
        var overlayRevision: BakedOverlayRevision? = null
        var reuseOverlay = false
        var placement: BakedCastVideoPlacement? = null
        @Volatile var producerState: String = "not-dispatched"
        lateinit var timeout: Runnable
    }
    @Volatile private var pending: Request? = null
    // The main-thread Canvas producer owns the queue only while it is submitting.
    // Retirement does not rely on a second main-thread message being accepted.
    private val overlayProducer = ProducerRetirement()
    private var deliveredFrame = false
    @Volatile private var latchedOverlayRevision: BakedOverlayRevision? = null
    private var nextOverlayRevision: BakedOverlayRevision? = null
    private var nextReuseOverlay = false
    internal var overlayReuseCount = 0L
        private set
    private val overlaySubmits=java.util.concurrent.atomic.AtomicLong()
    internal val overlaySubmitCount get()=overlaySubmits.get()
    internal var overlayLatchCount=0L
        private set
    internal var videoLatchCount=0L
        private set
    internal var captureFailureCount=0L
        private set
    private var completedRequests = 0
    private var maxVideoMs = 0L
    private var maxOverlayMs = 0L

    init {
        try {
            val videoInput = Input("BakedVideoQueue", width, height, gl, castGroup) { pending?.let { it.videoReady = true; it.videoReadyNs = System.nanoTime(); complete(it) } }
            video = videoInput
            videoTarget = VideoTarget(videoInput.surface, width, height) { error ->
                gl.post { pending?.let { fail(it, error) } }
            }
            ui = Input("BakedOverlayQueue", width, height, gl, castGroup) { pending?.let { it.uiReady = true; it.overlayReadyNs = System.nanoTime(); complete(it) } }
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    fun requestFrame(complete: (BakedCastVideoPlacement) -> Unit, failed: (Exception) -> Unit) {
        // A failed request can leave a late BufferQueue callback in flight.
        // Never re-arm this input pair after timeout/failure, or before the
        // prior ready pair has actually been latched and drawn.
        check(!closed && !captureFailed && !awaitingDraw && pending == null)
        val request = Request(complete, failed)
        request.timeout = Runnable {
            val elapsedMs = (System.nanoTime() - request.startedNs) / 1_000_000L
            android.util.Log.w("PitwallCast", "BAKED_GPU_TIMEOUT elapsedMs=$elapsedMs videoReady=${request.videoReady} overlayReady=${request.uiReady} placementReady=${request.placement != null}")
            fail(request, IllegalStateException("Timed out drawing clear Cast layers: videoReady=${request.videoReady} overlayReady=${request.uiReady} placementReady=${request.placement != null} elapsedMs=$elapsedMs producer=${request.producerState}"))
        }
        pending = request
        val deadlineMs = offlineProofDeadlineMs ?: if (deliveredFrame) 750L else 2_000L
        if (!gl.postDelayed(request.timeout, deadlineMs)) {
            fail(request, IllegalStateException("Cast capture owner queue closed"))
            return
        }
        try { drawVideo(checkNotNull(videoTarget)) }
        catch (failure: Exception) { fail(request, failure); return }
        val targetSurface = checkNotNull(ui).surface
        // A transient layout invalidation can retire the display list between
        // startup admission and this request. Retry only the overlay within
        // the existing per-frame deadline; never submit an invented blank.
        fun submitOverlay() {
            if (closed || pending !== request || !overlayProducer.attach()) return
            try {
                // A timeout/close can occur between admission and main dispatch.
                if (closed || pending !== request) return
                val elapsed = System.nanoTime() - request.startedNs
                if (elapsed >= deadlineMs * 1_000_000L) return
                request.producerState = "main-dispatched"
                val placement = overlay.placement()
                val revision = overlay.reusableRevision()
                if (revision != null && revision == latchedOverlayRevision) {
                    gl.post {
                        if (pending !== request) return@post
                        request.placement = placement
                        request.overlayRevision = revision
                        request.reuseOverlay = true
                        request.uiReady = true
                        request.overlayReadyNs = System.nanoTime()
                        complete(request)
                    }
                    return
                }
                if (!overlay.submit(targetSurface, width, height)) {
                    request.producerState = overlay.captureReadiness()
                    overlay.requestRecording()
                    if (!main.postDelayed({ submitOverlay() }, 16L))
                        gl.post { fail(request, IllegalStateException("Cast overlay producer queue closed")) }
                } else {
                    request.producerState = "posted-clear-buffer"
                    overlaySubmits.incrementAndGet()
                    val submittedRevision=revision?.takeIf{it==overlay.reusableRevision()}
                    gl.post {
                        if (pending !== request) return@post
                        request.placement = placement
                        request.overlayRevision = submittedRevision
                        complete(request)
                    }
                }
            } catch (error: Exception) {
                gl.post { fail(request, error) }
            } finally { overlayProducer.detach() }
        }
        if (!main.post { submitOverlay() })
            fail(request, IllegalStateException("Cast overlay producer queue closed"))
    }

    private fun complete(request: Request) {
        val placement = request.placement ?: return
        if (pending !== request || !request.videoReady || !request.uiReady) return
        pending = null
        gl.removeCallbacks(request.timeout)
        awaitingDraw = true
        deliveredFrame = true
        nextOverlayRevision = request.overlayRevision
        nextReuseOverlay = request.reuseOverlay
        maxVideoMs = maxOf(maxVideoMs, (request.videoReadyNs - request.startedNs) / 1_000_000L)
        maxOverlayMs = maxOf(maxOverlayMs, (request.overlayReadyNs - request.startedNs) / 1_000_000L)
        if (++completedRequests % 100 == 0) {
            android.util.Log.i("PitwallCast", "BAKED_GPU_LAYERS maxVideoMs=$maxVideoMs maxOverlayMs=$maxOverlayMs samples=100 overlaySubmits=$overlaySubmitCount overlayLatches=$overlayLatchCount videoLatches=$videoLatchCount overlayReuses=$overlayReuseCount captureFailures=$captureFailureCount")
            maxVideoMs = 0L; maxOverlayMs = 0L
        }
        request.complete(placement)
    }

    private fun fail(request: Request, error: Exception) {
        if (pending !== request) return
        pending = null
        gl.removeCallbacks(request.timeout)
        captureFailed = true
        captureFailureCount++
        latchedOverlayRevision = null
        nextOverlayRevision = null
        nextReuseOverlay = false
        request.fail(error)
    }

    /** Called with the encoder's EGL surface current on the encoder thread. */
    fun draw(placement: BakedCastVideoPlacement): DrawnAtlas? = consume(placement)

    /** Drain the completed request if its capture generation retired before encoding. */
    fun discard() { consume(null) }

    private fun consume(placement: BakedCastVideoPlacement?): DrawnAtlas? {
        check(!closed && !captureFailed && awaitingDraw)
        try {
            val video = checkNotNull(video)
            val ui = checkNotNull(ui)
            val scene = videoTarget?.takeScene(video.latch())
            videoLatchCount++
            if (!nextReuseOverlay) {ui.latch();overlayLatchCount++}
            if (placement != null) shader.draw(video.id, video.matrix, ui.id, ui.matrix, placement)
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR) { "Cast layer draw failed" }
            if (nextReuseOverlay) overlayReuseCount++
            latchedOverlayRevision = nextOverlayRevision
            return scene.takeIf { placement != null }
        } catch (failure: Exception) {
            // Latch or shader failure makes the input pair indeterminate.
            captureFailed = true
            captureFailureCount++
            latchedOverlayRevision = null
            throw failure
        } finally {
            awaitingDraw = false
            nextOverlayRevision = null
            nextReuseOverlay = false
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        awaitingDraw = false
        nextOverlayRevision = null
        nextReuseOverlay = false
        latchedOverlayRevision = null
        pending?.let { gl.removeCallbacks(it.timeout) }
        pending = null
        val target = videoTarget.also { videoTarget = null }
        val overlayInput = ui.also { ui = null }
        val videoInput = video.also { video = null }
        // Retire every independently owned resource even if another owner fails.
        fun release(label: String, block: () -> Unit) {
            try { block() }
            catch (error: RuntimeException) {
                android.util.Log.w("PitwallCast", "BAKED_GPU_RELEASE_FAILED owner=$label", error)
            }
        }
        // Stop listener delivery on this GL context. Actual queue abandonment
        // follows producer retirement, without waiting on either producer.
        videoInput?.let { input ->
            release("video-gl") { input.retireGl() }
            release("video-target") {
                if (target == null) input.releaseQueue()
                else {
                    target.retire { release("video-queue") { input.releaseQueue() } }
                    detachVideo(target)
                }
            }
        }
        overlayInput?.let { input ->
            release("overlay-gl") { input.retireGl() }
            release("overlay-queue") {
                overlayProducer.retire { release("overlay-queue") { input.releaseQueue() } }
            }
        }
        release("shader") { shader.close() }
    }

    private class Input(private val role: String, private val width: Int, private val height: Int,
                        handler: Handler, private val castGroup: Long?, frameAvailable: () -> Unit) : AutoCloseable {
        private val graphicsOwnerId = SceneGraphicsOwners.process.newId()
        private val ownerContext = EGL14.eglGetCurrentContext().also { check(it != EGL14.EGL_NO_CONTEXT) }
        val id = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }.single()
        val matrix = FloatArray(16)
        private val frames: SurfaceTexture
        val surface: Surface
        private var glRetired = false
        private var queueReleased = false
        private val retirementSteps = SceneReleaseSteps { name, error ->
            android.util.Log.w("PitwallCast", "BAKED_GPU_RELEASE_FAILED owner=$role step=$name", error)
        }

        @Synchronized private fun recordGraphicsOwner() {
            if (glRetired && queueReleased) {
                SceneGraphicsOwners.process.remove(graphicsOwnerId, retirementSteps.failedCount)
                return
            }
            SceneGraphicsOwners.process.record(graphicsOwnerId, SceneGraphicsOwners.Owner(
                role, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                captureTextures = if (glRetired) 0 else 1,
                captureQueues = if (queueReleased) 0 else 1,
                captureWidth = width, captureHeight = height, castGroup = castGroup))
        }

        init {
            var created: SurfaceTexture? = null
            var createdSurface: Surface? = null
            try {
            check(id != 0)
            GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, id)
            GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val actual = SurfaceTexture(id)
            created = actual
            actual.setDefaultBufferSize(width, height)
            actual.setOnFrameAvailableListener({ frameAvailable() }, handler)
            frames = actual
            surface = Surface(actual).also { createdSurface = it }
            recordGraphicsOwner()
            } catch (error: Exception) {
                retirementSteps.run("partial-surface") { createdSurface?.release() }
                retirementSteps.run("partial-texture") { created?.release() }
                retirementSteps.run("partial-gl") {
                    check(EGL14.eglGetCurrentContext() == ownerContext)
                    deleteTextureOnOwner()
                }
                SceneGraphicsOwners.process.remove(graphicsOwnerId, retirementSteps.failedCount)
                throw error
            }
        }

        fun latch(): Long {
            frames.updateTexImage()
            frames.getTransformMatrix(matrix)
            return frames.timestamp
        }

        private fun deleteTextureOnOwner() {
            if (EGL14.eglGetCurrentContext() == ownerContext) GLES20.glDeleteTextures(1, intArrayOf(id), 0)
        }

        @Synchronized fun retireGl() {
            if (glRetired) return
            glRetired = true
            retirementSteps.run("listener") { frames.setOnFrameAvailableListener(null) }
            retirementSteps.run("texture") {
                check(EGL14.eglGetCurrentContext() == ownerContext) { "Capture texture owner not current" }
                deleteTextureOnOwner()
            }
            recordGraphicsOwner()
        }

        // SurfaceTexture.release is allowed off the GL thread. No GLES
        // commands here, and the producer window or Canvas lock is retired.
        @Synchronized fun releaseQueue() {
            if (queueReleased) return
            queueReleased = true
            retirementSteps.run("surface") { surface.release() }
            retirementSteps.run("surface-texture") { frames.release() }
            recordGraphicsOwner()
        }

        override fun close() {
            try { retireGl() } finally { releaseQueue() }
        }
    }
}

/** Uses producer matrices for orientation/crop and HWUI's premultiplied alpha for the overlays. */
internal class BakedCastLayerCompositor(background: Int, private val width: Int, private val height: Int) : AutoCloseable {
    private val ownerContext = EGL14.eglGetCurrentContext().also { check(it != EGL14.EGL_NO_CONTEXT) }
    private var closed = false
    private val red = Color.red(background) / 255f
    private val green = Color.green(background) / 255f
    private val blue = Color.blue(background) / 255f
    private val quad = ByteBuffer.allocateDirect(16 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f,-1f,0f,0f, 1f,-1f,1f,0f, -1f,1f,0f,1f, 1f,1f,1f,1f))
        rewind()
    }
    private val program = GLES20.glCreateProgram().also { name ->
        try {
            attach(name, GLES20.GL_VERTEX_SHADER, """
                attribute vec2 p; attribute vec2 uv;
                uniform mat4 transform; uniform vec3 fit; varying vec2 coords;
                void main() { gl_Position=vec4(p * fit.z + fit.xy,0.,1.);
                    coords=(transform*vec4(uv,0.,1.)).xy; }
            """.trimIndent())
            attach(name, GLES20.GL_FRAGMENT_SHADER, """
                #extension GL_OES_EGL_image_external : require
                precision mediump float; uniform samplerExternalOES image; varying vec2 coords;
                void main() { gl_FragColor=texture2D(image,coords); }
            """.trimIndent())
            GLES20.glLinkProgram(name)
            val status = IntArray(1)
            GLES20.glGetProgramiv(name, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) { "Cast compositor: ${GLES20.glGetProgramInfoLog(name)}" }
        } catch (error: Exception) {
            GLES20.glDeleteProgram(name)
            throw error
        }
    }
    private val position = GLES20.glGetAttribLocation(program, "p")
    private val uv = GLES20.glGetAttribLocation(program, "uv")
    private val image = GLES20.glGetUniformLocation(program, "image")
    private val fit = GLES20.glGetUniformLocation(program, "fit")
    private val transform = GLES20.glGetUniformLocation(program, "transform")

    fun draw(video: Int, videoMatrix: FloatArray, overlay: Int, overlayMatrix: FloatArray, placement: BakedCastVideoPlacement) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(red, green, blue, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform1i(image, 0)
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glEnableVertexAttribArray(uv)
        quad.position(0)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad.position(2)
        GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glDisable(GLES20.GL_BLEND)
        paint(video, videoMatrix, 2f * placement.left + placement.scale - 1f,
            1f - 2f * placement.top - placement.scale, placement.scale)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        paint(overlay, overlayMatrix, 0f, 0f, 1f)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun paint(texture: Int, matrix: FloatArray, x: Float, y: Float, scale: Float) {
        GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniformMatrix4fv(transform, 1, false, matrix, 0)
        GLES20.glUniform3f(fit, x, y, scale)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun attach(program: Int, type: Int, source: String) {
        val shader = GLES20.glCreateShader(type)
        try {
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "Cast compositor: ${GLES20.glGetShaderInfoLog(shader)}" }
            GLES20.glAttachShader(program, shader)
        } finally { GLES20.glDeleteShader(shader) }
    }

    override fun close() {
        if (closed) return
        closed = true
        // A failed EGL rebind must never delete a name from another context.
        // Destruction of the owning context retires its remaining GL objects.
        if (EGL14.eglGetCurrentContext() == ownerContext) GLES20.glDeleteProgram(program)
    }
}
