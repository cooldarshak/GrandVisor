package app.grandvisor.scene

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.GLES20
import android.view.Surface
import android.view.TextureView
import java.util.concurrent.atomic.AtomicBoolean

/** One optional destination for the picker, independent of the presentation and
 * capture callbacks. Surface lifetime is owned by the picker on the UI looper. */
internal class PickerPreviewTarget(
    val atlas: InstalledAtlasDescriptor, sources: List<Int>, texture: SurfaceTexture,
    val width: Int, val height: Int,
    val grid: PreviewGridStrip? = null,
) {
    val scene = grid?.scene(width, height) ?: atlas.scene(width.toFloat(), height.toFloat(), previewWindows(sources, width, height))
    val surface = Surface(texture)
    val outstanding = AtomicBoolean()
    @Volatile var retired = false
    fun retire() { retired = true; surface.release() }
}

internal fun previewWindows(sources: List<Int>, width: Int, height: Int): List<VideoWindow> {
    require(width > 0 && height > 0 && sources.isNotEmpty() && sources.distinct().size == sources.size)
    val slot = width.toFloat() / sources.size
    val w = minOf(slot, height * 16f / 9f)
    val h = w * 9f / 16f
    return sources.mapIndexed { index, source ->
        VideoWindow(index, source, index * slot + (slot - w) / 2, (height - h) / 2, w, h, 0f)
    }
}

internal class PickerPreviewView(context: android.content.Context,
                                 private val owner: SceneCodecTimestampCorrelation,
                                 private val atlas: InstalledAtlasDescriptor,
                                 private val sources: List<Int>,
                                 private val grid: PreviewGridStrip? = null) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private var target: PickerPreviewTarget? = null
    init {
        isOpaque = true
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        surfaceTextureListener = this
    }

    fun detachOutput() {
        target?.let {
            if (owner.pickerPreview === it) owner.pickerPreview = null
            it.retire()
        }
        target = null
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        detachOutput()
        if (width <= 0 || height <= 0 || owner.atlasFence.installedDescriptor() !== atlas) return
        if (grid != null && (!grid.active || grid.owner !== owner || grid.atlas !== atlas ||
                owner.pickerPreview != null)) return
        target = PickerPreviewTarget(atlas, sources, texture, width, height, grid).also { owner.pickerPreview = it }
    }
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) =
        onSurfaceTextureAvailable(texture, width, height)
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { detachOutput(); return true }
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) { target?.outstanding?.set(false) }
}

/** Surface allocation and shader setup are paid only once. Allow the next
 * advancing frame after a successful bind. For subsequent draws keep the
 * optional work near 5% of elapsed time, bounded between 1 and 10 fps. */
internal fun pickerIntervalNs(opened: Boolean, workNs: Long): Long =
    if (opened) 100_000_000L else workNs.coerceIn(5_000_000L, 50_000_000L) * 20L

/** Called only AFTER a successful programme swap, on its EGL thread. Reuse
 * the exact sampled texture, shader and transform. Never latch a second image,
 * read back pixels, block for a busy latch, or count this as programme motion. */
internal class PickerPreviewOutput {
    private var bound: PickerPreviewTarget? = null
    private var surface = EGL14.EGL_NO_SURFACE
    private val batch = SceneTriangleBatch()
    private var nextNs = 0L
    private var first = false

    fun close(display: EGLDisplay) {
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
        surface = EGL14.EGL_NO_SURFACE
        bound = null
        nextNs = 0L
        batch.clear()
    }

    fun afterSwap(owner: SceneCodecTimestampCorrelation?, model: VideoScene, latchNs: Long,
                  nowNs: Long, display: EGLDisplay, config: EGLConfig?, context: EGLContext,
                  main: android.opengl.EGLSurface, position: Int, uv: Int,
                  independent: SceneAsyncTextureLatch?, transform: FloatArray,
                  invalidate: () -> Unit) {
        val next = owner?.pickerPreview
        if (bound !== next && bound != null) close(display)
        if (next == null || config == null || next.retired || next.grid?.active == false || nowNs < nextNs ||
            next.atlas.sourceRevision != model.sourceRevision || next.atlas.generation != model.atlasGeneration ||
            owner.atlasFence.installedDescriptor() !== next.atlas || !next.surface.isValid ||
            !next.outstanding.compareAndSet(false, true)) return
        val started = System.nanoTime()
        val opening = bound == null || first
        var switched = false
        var sent = false
        try {
            if (bound == null) {
                if (!batch.update(next.scene)) return
                surface = EGL14.eglCreateWindowSurface(display, config, next.surface, intArrayOf(EGL14.EGL_NONE), 0)
                if (surface == EGL14.EGL_NO_SURFACE) return
                bound = next
                first = true
            }
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return
            switched = true
            if (first) EGL14.eglSwapInterval(display, 0)
            fun render() {
                GLES20.glViewport(0, 0, next.width, next.height)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                invalidate()
                GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, batch.positions)
                GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 0, batch.uv)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, batch.vertexCount)
            }
            if (independent != null) {
                val sample = independent.trySample(transform, { _, ns -> ns == latchNs }) { render() }
                if (sample == null || sample <= 0L) return
            } else render()
            if (next.retired || next.grid?.active == false || owner.pickerPreview !== next || owner.atlasFence.installedDescriptor() !== next.atlas) return
            sent = EGL14.eglSwapBuffers(display, surface)
            if (sent) next.grid?.submitted(latchNs)
            if (sent && first && next.grid == null && app.grandvisor.DiagnosticLogs.recording)
                android.util.Log.i("PitwallPlanT", "A7_PICKER_FRAME revision=${model.sourceRevision} count=${next.scene.windows.size}")
            first = false
        } catch (_: IllegalArgumentException) {
            // The picker can disappear between the lifetime check and native bind.
            close(display)
        } finally {
            if (switched) EGL14.eglMakeCurrent(display, main, main, context)
            if (!sent) next.outstanding.set(false)
            val ended = System.nanoTime()
            val work = ended - started
            nextNs = ended + pickerIntervalNs(opening && sent, work)
        }
    }
}
