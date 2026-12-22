package app.grandvisor.tiled

import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES20.*
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.view.Surface
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import app.grandvisor.scene.SceneEglDisplays
import app.grandvisor.scene.VideoScene
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** Worker-owned GL client arrays. Slots follow painter order, while the row
 * index is resolved anew by window ID on every layout revision. */
internal class AvcWindowGeometry(capacity: Int) {
    init { require(capacity in 1..MAX_AVC_FEEDS) }
    private val positions = Array(capacity) {
        ByteBuffer.allocateDirect(8 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }
    private val sources = IntArray(capacity)
    var size = 0
        private set

    fun update(scene: VideoScene) {
        require(scene.windows.size in 1..positions.size)
        val quads = scene.quads()
        for (i in quads.indices) {
            val quad = quads[i]
            sources[i] = scene.windows.first { it.id == quad.id }.source
            val buffer = positions[i]
            buffer.clear()
            buffer.put(quad.positions)
            buffer.flip()
        }
        size = quads.size
    }

    fun source(slot: Int): Int = sources[slot]
    fun vertices(slot: Int): FloatBuffer = positions[slot]
}

/** Synchronous projection only. The decoder can recycle the entire row when
 * the callback returns, including on failed swaps and partial projections. */
internal class AvcVisibleRow(private val capacity: Int) {
    init { require(capacity in 1..MAX_AVC_FEEDS) }
    private val scratch = ArrayList<AvcFrameQueue.Frame>(capacity)
    private val encodedSlots = IntArray(capacity)

    // Valid during draw only. A projected layout compacts its visible
    // source indices, but hidden textures still occupy their encoded slots.
    fun textureSlot(source: Int): Int = encodedSlots[source]

    internal inline fun present(row: List<AvcFrameQueue.Frame>, visible: List<Int>,
        draw: (List<AvcFrameQueue.Frame>) -> Unit) {
        require(visible.size in 1..row.size && row.size <= capacity)
        require(visible.indices.all { visible.indexOf(visible[it]) == it })
        if (visible.size == row.size && visible.indices.all { row[it].stamp.camera == visible[it] }) {
            for (i in row.indices) encodedSlots[i] = i
            draw(row)
            return
        }
        try {
            for (i in visible.indices) {
                val camera = visible[i]
                var match: AvcFrameQueue.Frame? = null
                for (j in row.indices) {
                    val frame = row[j]
                    if (frame.stamp.camera != camera) continue
                    require(match == null) { "Duplicate AVC camera in row" }
                    encodedSlots[i] = j
                    match = frame
                }
                scratch.add(requireNotNull(match) { "Missing AVC camera in row" })
            }
            draw(scratch)
        } finally {
            scratch.clear()
        }
    }
}

// The swap may block while the surface, seek epoch or programme clock retires.
// In that case the caller must not publish the returned frame as current.
internal inline fun swapCurrentAvcRow(current: () -> Boolean, swap: () -> Boolean): Long {
    check(current())
    check(swap())
    val returnedNs = System.nanoTime()
    check(current())
    return returnedNs
}

/** Associate a TextureView latch with its own successfully swapped row. */
internal class AvcSurfaceFrames {
    data class Receipt(val programmeUs: Long, val pixels: AvcPictureGrid.Sample?)
    private val submitted = LinkedHashMap<Long, Receipt>()

    @Synchronized fun commit(stampNs: Long, programmeUs: Long, pixels: AvcPictureGrid.Sample? = null) {
        submitted[stampNs] = Receipt(programmeUs, pixels)
        if (submitted.size > 16) submitted.remove(submitted.keys.first())
    }

    @Synchronized fun lookup(stampNs: Long): Receipt? = submitted[stampNs]

    fun positionAt(stampNs: Long): Long? = lookup(stampNs)?.programmeUs
}

/** One worker, one EGL context and a single swap for all visible cameras.
 * For admitted SDR limited-range BT.709 only. The platform owns the Surface.
 * Camera ids stay in encoded source order even when the user moves windows. */
@UnstableApi
internal object AvcSceneSink {
    internal data class PhasedInput(val windows: Sequence<AvcSequenceDecoder.PhasedWindow>, val cadenceUs: Long,
                                    val lookaheadReady: () -> Boolean)
    private const val PIXEL_SAMPLE_NS = 400_000_000L
    private const val VERTEX = """
        attribute vec2 position;
        attribute vec2 uv;
        varying mediump vec2 tex;
        void main() { gl_Position = vec4(position,0.,1.); tex = uv; }
    """
    private const val FRAGMENT = """
        precision mediump float;
        varying mediump vec2 tex;
        uniform sampler2D planeY;
        uniform sampler2D planeU;
        uniform sampler2D planeV;
        void main() {
          float y = (texture2D(planeY, tex).r - 16./255.) * 255./219.;
          float u = (texture2D(planeU, tex).r - 128./255.) * 255./224.;
          float v = (texture2D(planeV, tex).r - 128./255.) * 255./224.;
          gl_FragColor = vec4(y+1.5748*v, y-0.187324*u-0.468124*v, y+1.8556*u, 1.);
        }
    """

    /** [maxCameras] is the admitted capacity for this decoder epoch. When supplied,
     * [rowProjection] selects visible IDs and a scene for the exact replay timestamp
     * and encoded camera order, or returns null to drop the row without a swap.
     * Scene source indices refer to the returned list, including during a subset reveal.
     * The caller enforces rendition limits for cameras added after admission.
     * [allowProgrammeDrop] confirms that an ordered subset can keep the
     * original audio clock after its first video lane has been removed. */
    fun play(groups: Sequence<List<AvcArchiveSamples.Lane>>, cameras: List<Int>, surface: Surface,
             scene: () -> VideoScene, clock: AvcProgrammeClock, maxWidth: Int, maxHeight: Int,
             budget: Long, active: () -> Boolean, late: (Long) -> Unit, decoderName: String? = null,
             maximumSizes: List<Pair<Int, Int>>? = null,
             onSizeChange: ((Long, List<Pair<Int, Int>>) -> Unit)? = null,
             owners: AvcCodecOwners = AvcCodecOwners(),
             swapped: ((VideoScene, Long, Long) -> Unit)? = null,
             projection: (() -> Pair<List<Int>, VideoScene>)? = null,
             onProjectedSize: ((Long, List<Int>, List<Pair<Int, Int>>) -> Unit)? = null,
             codecRate: Int? = null,
             maxCameras: Int = cameras.size,
             rowProjection: ((Long, List<Int>) -> Pair<List<Int>, VideoScene>?)? = null,
             primed: AvcSequenceDecoder.PrimedInput? = null,
             allowProgrammeDrop: ((List<Int>, List<Int>) -> Boolean)? = null,
             onCodecGeneration: (Long) -> Unit = {},
             cpu: AvcCpuCounters? = null,
             phased: PhasedInput? = null,
             presentedStamp: ((stampNs: Long, programmeUs: Long, pixels: AvcPictureGrid.Sample?) -> Unit)? = null,
             checkPixels: Boolean = false,
             viewportRevision: () -> Long = { 0L },
             submitted: (Long) -> Unit) {
        require(cameras.size in 2..MAX_AVC_FEEDS && cameras.distinct().size == cameras.size)
        require(maxCameras in cameras.size..MAX_AVC_FEEDS)
        require(maxWidth in 2..1920 && maxHeight in 2..1080)
        require(maximumSizes == null || maximumSizes.size == cameras.size)
        val ids = cameras.toList()
        withOutput(surface, active) { display, window, program ->
            Renderer(program, maxCameras, cpu, display, window, viewportRevision).use { renderer ->
                // Decoder order can advance ahead of visible rows. Gate a
                // change against the last encoded group, never the UI projection.
                var previous = ids
                fun checkFormat(lane: AvcArchiveSamples.Lane) {
                    val index = ids.indexOf(lane.camera)
                    val format = lane.source.getTrackFormat(lane.track)
                    val width = format.getInteger(MediaFormat.KEY_WIDTH)
                    val height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    require(width in 2..maxWidth && height in 2..maxHeight)
                    maximumSizes?.getOrNull(index)?.let { limit ->
                        require(width <= limit.first && height <= limit.second)
                    }
                    require(lane.hasLimitedBt709(format))
                }
                val checked = groups.onEach { lanes ->
                    val order = lanes.map { it.camera }
                    require(order.size in 2..maxCameras && order.distinct().size == order.size)
                    if (rowProjection == null) {
                        require(order == ids || projection != null && order.size < ids.size &&
                            ids.filter { it in order } == order)
                    }
                    if (order.first() != previous.first()) {
                        require(order.size < previous.size && previous.filter { it in order } == order &&
                            allowProgrammeDrop?.invoke(previous, order) == true)
                    }
                    previous = order
                    lanes.forEach(::checkFormat)
                }
                var submittedIds = emptyList<Int>()
                var submittedSizes = emptyList<Pair<Int, Int>>()
                var rowIds = ids
                var lastStampNs = 0L
                var sampledScene: VideoScene? = null
                var pixels: AvcPictureGrid.Sample? = null
                val projected = AvcVisibleRow(maxCameras)
                val present: (Long, List<AvcFrameQueue.Frame>) -> Unit = present@{ time, row ->
                    check(surface.isValid && active())
                    val view = if (rowProjection != null) {
                        // Queued rows can straddle a lane change. Never substitute the
                        // latest display or the previous scene for an unmatched row.
                        if (rowIds.size != row.size || row.indices.any { rowIds[it] != row[it].stamp.camera })
                            rowIds = row.map { it.stamp.camera }
                        rowProjection(time, rowIds) ?: return@present late(time)
                    } else projection?.invoke()
                    val visible = view?.first ?: ids
                    val model = view?.second ?: scene()
                    require(model.sources == visible.size)
                    // Already queued rows may still contain retired cameras.
                    // Map by authorized channel identity, never compacted row index.
                    projected.present(row, visible) { drawn ->
                        cpu.measureCpu(AvcCpuCounters.RENDER) { renderer.draw(model, drawn, row.size, projected) }
                        if (checkPixels) {
                            val now = System.nanoTime()
                            val prior = pixels
                            if (prior == null || now - prior.id >= PIXEL_SAMPLE_NS) {
                                val grid = prior?.grid?.takeIf { sampledScene === model } ?: AvcPictureGrid(model)
                                sampledScene = model
                                pixels = AvcPictureGrid.Sample(now, model, grid, grid.decodedSignal(drawn),
                                    drawn.map { it.stamp.width to it.stamp.height })
                            }
                        }
                        val returnedNs = swapCurrentAvcRow({ clock.valid && active() && surface.isValid }) {
                            if (presentedStamp != null) {
                                lastStampNs = maxOf(System.nanoTime(), lastStampNs + 1)
                                check(EGLExt.eglPresentationTimeANDROID(display, window, lastStampNs))
                            }
                            cpu.measureCpu(AvcCpuCounters.SWAP) { EGL14.eglSwapBuffers(display, window) }
                        }
                        presentedStamp?.invoke(lastStampNs, time, pixels.takeIf { sampledScene === model })
                        swapped?.invoke(model, time, returnedNs)
                        submitted(time)
                        if ((onSizeChange != null || onProjectedSize != null) &&
                            (visible != submittedIds || drawn.indices.any {
                                drawn[it].stamp.width != submittedSizes[it].first ||
                                    drawn[it].stamp.height != submittedSizes[it].second
                            })) {
                            submittedIds = visible
                            submittedSizes = drawn.map { it.stamp.width to it.stamp.height }
                            onSizeChange?.invoke(time, submittedSizes)
                            onProjectedSize?.invoke(time, visible, submittedSizes)
                        }
                    }
                }
                if (phased == null) {
                    AvcSequenceDecoder.play(checked, maxWidth, maxHeight, budget, active, clock,
                        decoderName, late, owners, codecRate, maxCameras, primed, onCodecGeneration, cpu, present)
                } else {
                    AvcSequenceDecoder.playPhased(phased.windows, maxWidth, maxHeight, budget, clock, phased.cadenceUs,
                        active, late, requireNotNull(decoderName), owners, requireNotNull(codecRate),
                        onCodecGeneration, cpu, phased.lookaheadReady, present)
                }
            }
        }
    }

    private fun withOutput(surface: Surface, active: () -> Boolean,
                           draw: (EGLDisplay, EGLSurface, GlProgram) -> Unit) {
        check(active() && surface.isValid && EGL14.eglGetCurrentContext() == EGL14.EGL_NO_CONTEXT)
        val lease = SceneEglDisplays.acquire()
        val display = lease.display
        var context: EGLContext? = null
        var window: EGLSurface? = null
        var program: GlProgram? = null
        var failure: Throwable? = null
        try {
            // GlUtil.createEglContext terminates the display on failure. Only
            // the shared lease may terminate it, including during replacement.
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_8888,
                0, configs, 0, 1, count, 0) && count[0] > 0)
            val config = checkNotNull(configs[0])
            context = checkNotNull(EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0))
            check(context != EGL14.EGL_NO_CONTEXT)
            check(active() && surface.isValid)
            window = checkNotNull(EGL14.eglCreateWindowSurface(display, config, surface,
                intArrayOf(EGL14.EGL_NONE), 0))
            check(window != EGL14.EGL_NO_SURFACE)
            GlUtil.focusEglSurface(display, context, window, 1, 1)
            program = GlProgram(VERTEX, FRAGMENT)
            draw(display, window, program)
        } catch (error: Throwable) {
            failure = error
        } finally {
            val cleanup = ArchiveRetirementSteps(failure)
            cleanup.run { program?.delete() }
            if (context != null && context != EGL14.EGL_NO_CONTEXT) {
                cleanup.run { check(EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)) }
                if (window != null && window != EGL14.EGL_NO_SURFACE)
                    cleanup.run { check(EGL14.eglDestroySurface(display, window)) }
                cleanup.run { check(EGL14.eglDestroyContext(display, context)) }
            }
            cleanup.run { check(EGL14.eglReleaseThread()) }
            cleanup.run { lease.close() }
            cleanup.finish()
        }
    }

    private class Renderer(program: GlProgram, cameras: Int, private val counters: AvcCpuCounters?,
                           private val display: EGLDisplay, private val surface: EGLSurface,
                           private val viewportRevision: () -> Long) : AutoCloseable {
        private var payload = 0L
        private fun record(bytes: Long) = app.grandvisor.MediaMemoryAccounting.process.record(
            this, app.grandvisor.MediaMemoryAccounting.Kind.AVC_TEXTURE_PAYLOAD, bytes)
        override fun close() {
            try { glDeleteTextures(textures.size, textures, 0) }
            finally { record(0L) }
        }
        private val textures = IntArray(3 * cameras)
        private var allocated = 0
        private val position = program.getAttributeArrayLocationAndEnable("position")
        private var model: VideoScene? = null
        private var viewport = Long.MIN_VALUE
        private val windows = AvcWindowGeometry(cameras)
        private val sizes = LongArray(textures.size)
        private val extent = IntArray(2)
        private val uploaded = arrayOfNulls<AvcSequenceDecoder.Output>(cameras)
        private val uv = buffer(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))

        private fun buffer(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
                .asFloatBuffer().apply { put(values); rewind() }

        init {
            program.use()
            val coord = program.getAttributeArrayLocationAndEnable("uv")
            glVertexAttribPointer(coord, 2, GL_FLOAT, false, 0, uv)
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
            for ((i, name) in listOf("planeY", "planeU", "planeV").withIndex()) {
                glUniform1i(program.getUniformLocation(name), i)
            }
            // Leave video outside the current windows to the underlying viewer.
            // A stale or smaller projection must not blank an incumbent surface.
            glClearColor(0f, 0f, 0f, 0f)
            GlUtil.checkGlError()
        }

        private fun textureSlots(encodedCameras: Int) {
            val required = encodedCameras * 3
            require(required in 1..textures.size)
            if (required > allocated) {
                glGenTextures(required - allocated, textures, allocated)
            } else if (required < allocated) {
                glDeleteTextures(allocated - required, textures, required)
                for (plane in required until allocated) {
                    payload -= planeBytes(sizes[plane])
                    textures[plane] = 0
                    sizes[plane] = 0L
                }
                uploaded.fill(null, required / 3, allocated / 3)
                record(payload)
            }
            allocated = required
        }

        private fun planeBytes(size: Long) = (size ushr 32) * size.toInt()

        fun draw(scene: VideoScene, row: List<AvcFrameQueue.Frame>, encodedCameras: Int,
                 projection: AvcVisibleRow) {
            require(scene.sources == row.size && scene.windows.isNotEmpty())
            require(row.size <= encodedCameras)
            // Keep slots for an installed hidden camera until a new encoded
            // row actually retires it. The next visible layout may reuse it.
            textureSlots(encodedCameras)
            if (model !== scene) {
                windows.update(scene)
                model = scene
            }
            val revision = viewportRevision()
            if (viewport != revision) {
                check(EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, extent, 0) &&
                    EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, extent, 1))
                check(extent.all { it > 0 })
                // The scene quads are normalized. Use the EGL backing
                // dimensions even when the logical canvas differs.
                glViewport(0, 0, extent[0], extent[1])
                uploaded.fill(null)
                viewport = revision
            }
            glClear(GL_COLOR_BUFFER_BIT)
            var uploadedBytes = 0L
            var uploadCount = 0
            for (slot in 0 until windows.size) {
                val index = windows.source(slot)
                val vertices = windows.vertices(slot)
                val frame = row[index]
                val texture = projection.textureSlot(index)
                val fresh = uploaded[texture] !== frame.stamp
                var offset = 0
                for (i in 0..2) {
                    val plane = texture * 3 + i
                    glActiveTexture(GL_TEXTURE0 + i)
                    if (!fresh) {
                        glBindTexture(GL_TEXTURE_2D, textures[plane])
                        continue
                    }
                    val w = frame.stamp.width shr minOf(i, 1)
                    val h = frame.stamp.height shr minOf(i, 1)
                    val size = (w.toLong() shl 32) or h.toLong()
                    // The queue owns this direct buffer through the synchronous draw.
                    val pixels = frame.i420
                    pixels.limit(offset + w * h)
                    pixels.position(offset)
                    offset += w*h
                    if (sizes[plane] != size) {
                        GlUtil.bindTexture(GL_TEXTURE_2D, textures[plane], GL_LINEAR)
                        glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, w, h, 0,
                            GL_LUMINANCE, GL_UNSIGNED_BYTE, pixels)
                        val prior = sizes[plane]
                        payload += w.toLong() * h - planeBytes(prior)
                        sizes[plane] = size
                        record(payload)
                    } else {
                        glBindTexture(GL_TEXTURE_2D, textures[plane])
                        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h,
                            GL_LUMINANCE, GL_UNSIGNED_BYTE, pixels)
                    }
                }
                if (fresh) {
                    frame.i420.clear()
                    // Retain only the immutable stamp. The pixels still
                    // belong to the frame lease and are returned after draw.
                    uploaded[texture] = frame.stamp
                    if (counters != null) {
                        uploadCount++
                        uploadedBytes += offset
                    }
                }
                glVertexAttribPointer(position, 2, GL_FLOAT, false, 0, vertices)
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
            }
            GlUtil.checkGlError()
            counters?.recordTextures(uploadedBytes, uploadCount, windows.size - uploadCount)
        }
    }
}
