package app.grandvisor.scene

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * GL-looper-owned buffers for all local and Cast scene renderers. Layout
 * transitions rewrite geometry; they never copy or read back decoded frames.
 */
internal class SceneQuadBufferCache {
    private val pairs = ArrayList<Pair<FloatBuffer, FloatBuffer>>()
    private val active = ArrayList<Pair<FloatBuffer, FloatBuffer>>()
    // The app supports at most 24 selected feeds; do not retain arbitrary
    // larger caller geometries. Re-expanding a normal layout reuses its buffers.
    private companion object { const val MAX_RETAINED_WINDOWS = 24 }
    var allocatedDirectBuffers = 0
        private set

    private fun allocate(): FloatBuffer {
        allocatedDirectBuffers++
        return ByteBuffer.allocateDirect(8 * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    fun clear() {
        active.clear()
        pairs.clear()
    }

    fun update(model: VideoScene): List<Pair<FloatBuffer, FloatBuffer>> {
        val quads = model.quads()
        val retainedCount = minOf(quads.size, MAX_RETAINED_WINDOWS)
        while (pairs.size < retainedCount) pairs.add(allocate() to allocate())
        active.clear()
        quads.forEachIndexed { index, quad ->
            val pair = pairs.getOrNull(index) ?: (allocate() to allocate())
            active.add(pair)
            val (positions, texcoords) = pair
            positions.clear()
            positions.put(quad.positions)
            positions.flip()
            texcoords.clear()
            texcoords.put(quad.texture)
            texcoords.flip()
        }
        return active
    }
}

/** One ordered triangle batch for the normal local composed scene. No decoded
 * pixels are copied; the original source crop and z order remain unchanged.
 * The existing per-quad renderer is retained for oversized caller layouts. */
internal class SceneTriangleBatch {
    private var positionsBuffer: FloatBuffer? = null
    private var uvBuffer: FloatBuffer? = null
    var vertexCount: Int = 0
        private set
    val positions: FloatBuffer get() = checkNotNull(positionsBuffer)
    val uv: FloatBuffer get() = checkNotNull(uvBuffer)
    private val order = intArrayOf(0, 1, 2, 2, 1, 3)
    private fun allocate() = ByteBuffer.allocateDirect(MAX_WINDOWS * 12 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    fun update(model: VideoScene): Boolean {
        vertexCount = 0
        if (model.windows.size > MAX_WINDOWS) return false
        val quads = model.quads()
        if (positionsBuffer == null) positionsBuffer = allocate()
        if (uvBuffer == null) uvBuffer = allocate()
        val p = positions
        val t = uv
        p.clear(); t.clear()
        for (quad in quads) for (i in order) {
            p.put(quad.positions[i * 2]); p.put(quad.positions[i * 2 + 1])
            t.put(quad.texture[i * 2]); t.put(quad.texture[i * 2 + 1])
        }
        p.flip(); t.flip()
        vertexCount = quads.size * 6
        return true
    }
    fun clear() { positionsBuffer = null; uvBuffer = null; vertexCount = 0 }
    private companion object { const val MAX_WINDOWS = 24 }
}
