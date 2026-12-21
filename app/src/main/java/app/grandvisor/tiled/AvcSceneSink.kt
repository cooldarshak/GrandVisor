package app.grandvisor.tiled

import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.GLES20.*
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import app.grandvisor.scene.VideoScene
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** One worker, one EGL context and a single swap for all visible cameras.
 * For admitted SDR limited-range BT.709 only. The platform owns the Surface.
 * Camera ids stay in encoded source order even when the user moves windows. */
@UnstableApi
internal object AvcSceneSink {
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

    fun play(groups: Sequence<List<AvcArchiveSamples.Lane>>, cameras: List<Int>, surface: Surface,
             scene: () -> VideoScene, clock: AvcProgrammeClock, maxWidth: Int, maxHeight: Int,
             budget: Long, active: () -> Boolean, late: (Long) -> Unit, decoderName: String? = null,
             maximumSizes: List<Pair<Int, Int>>? = null,
             onSizeChange: ((Long, List<Pair<Int, Int>>) -> Unit)? = null,
             submitted: (Long) -> Unit) {
        require(cameras.size in 2..8 && cameras.distinct().size == cameras.size)
        require(maxWidth in 2..1920 && maxHeight in 2..1080)
        require(maximumSizes == null || maximumSizes.size == cameras.size)
        val ids = cameras.toList()
        val display = GlUtil.getDefaultEglDisplay()
        try {
            val context = GlUtil.createEglContext(display)
            try {
                val window = GlUtil.createEglSurface(display, surface, C.COLOR_TRANSFER_SDR, false)
                try {
                    GlUtil.focusEglSurface(display, context, window, 1, 1)
                    val program = GlProgram(VERTEX, FRAGMENT)
                    try {
                        val renderer = Renderer(program, ids.size)
                        val checked = groups.onEach { lanes ->
                            require(lanes.map { it.camera } == ids)
                            for ((index, lane) in lanes.withIndex()) {
                                val format = lane.source.getTrackFormat(lane.track)
                                maximumSizes?.get(index)?.let { (width, height) ->
                                    require(format.getInteger(MediaFormat.KEY_WIDTH) in 2..width &&
                                        format.getInteger(MediaFormat.KEY_HEIGHT) in 2..height)
                                }
                                require(format.getInteger(MediaFormat.KEY_COLOR_RANGE, -1) == MediaFormat.COLOR_RANGE_LIMITED &&
                                    format.getInteger(MediaFormat.KEY_COLOR_STANDARD, -1) == MediaFormat.COLOR_STANDARD_BT709 &&
                                    format.getInteger(MediaFormat.KEY_COLOR_TRANSFER, -1) == MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                            }
                        }
                        var submittedSizes = emptyList<Pair<Int, Int>>()
                        AvcSequenceDecoder.play(checked, maxWidth, maxHeight, budget, active, clock, decoderName, late) { time, row ->
                            check(row.size == ids.size && ids.indices.all { row[it].stamp.camera == ids[it] })
                            check(surface.isValid && active())
                            renderer.draw(scene(), row)
                            check(clock.valid && active() && surface.isValid && EGL14.eglSwapBuffers(display, window))
                            submitted(time)
                            if (onSizeChange != null && (submittedSizes.isEmpty() || row.indices.any {
                                    row[it].stamp.width != submittedSizes[it].first ||
                                        row[it].stamp.height != submittedSizes[it].second
                                })) {
                                submittedSizes = row.map { it.stamp.width to it.stamp.height }
                                onSizeChange(time, submittedSizes)
                            }
                        }
                    } finally { program.delete() }
                } finally { GlUtil.destroyEglSurface(display, window) }
            } finally { GlUtil.destroyEglContext(display, context) }
        } finally { GlUtil.terminate(display) }
    }

    private class Renderer(program: GlProgram, cameras: Int) {
        private val textures = IntArray(3 * cameras)
        private val position = program.getAttributeArrayLocationAndEnable("position")
        private var model: VideoScene? = null
        private var windows = emptyList<Pair<Int, FloatBuffer>>()
        private val sizes = LongArray(textures.size)
        private val uv = buffer(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))

        private fun buffer(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
                .asFloatBuffer().apply { put(values); rewind() }

        init {
            program.use()
            val coord = program.getAttributeArrayLocationAndEnable("uv")
            glVertexAttribPointer(coord, 2, GL_FLOAT, false, 0, uv)
            glGenTextures(textures.size, textures, 0)
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
            for ((i, name) in listOf("planeY", "planeU", "planeV").withIndex()) {
                glUniform1i(program.getUniformLocation(name), i)
            }
            glClearColor(0f, 0f, 0f, 1f)
            GlUtil.checkGlError()
        }

        fun draw(scene: VideoScene, row: List<AvcFrameQueue.Frame>) {
            require(scene.sources == row.size && scene.windows.isNotEmpty())
            if (model !== scene) {
                val source = scene.windows.associate { it.id to it.source }
                windows = scene.quads().map { source.getValue(it.id) to buffer(it.positions) }
                glViewport(0, 0, scene.width.toInt(), scene.height.toInt())
                model = scene
            }
            glClear(GL_COLOR_BUFFER_BIT)
            for ((index, vertices) in windows) {
                val frame = row[index]
                var offset = 0
                for (i in 0..2) {
                    val plane = index * 3 + i
                    val w = frame.stamp.width shr minOf(i, 1)
                    val h = frame.stamp.height shr minOf(i, 1)
                    val size = (w.toLong() shl 32) or h.toLong()
                    // The queue owns this direct buffer through the synchronous draw.
                    val pixels = frame.i420
                    pixels.limit(offset + w * h)
                    pixels.position(offset)
                    offset += w*h
                    glActiveTexture(GL_TEXTURE0 + i)
                    if (sizes[plane] != size) {
                        GlUtil.bindTexture(GL_TEXTURE_2D, textures[plane], GL_LINEAR)
                        glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, w, h, 0,
                            GL_LUMINANCE, GL_UNSIGNED_BYTE, pixels)
                        sizes[plane] = size
                    } else {
                        glBindTexture(GL_TEXTURE_2D, textures[plane])
                        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h,
                            GL_LUMINANCE, GL_UNSIGNED_BYTE, pixels)
                    }
                }
                frame.i420.clear()
                glVertexAttribPointer(position, 2, GL_FLOAT, false, 0, vertices)
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
            }
            GlUtil.checkGlError()
        }
    }
}
