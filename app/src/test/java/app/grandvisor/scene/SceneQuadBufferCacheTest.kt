package app.grandvisor.scene

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneQuadBufferCacheTest {
    private fun scene(x: Float = 0f, feeds: Int = 2): VideoScene =
        VideoScene(
            width = 640f, height = 360f,
            atlasWidth = 640, atlasHeight = 180,
            sources = feeds,
            windows = (0 until feeds).map { index ->
                VideoWindow(index, index, x + index * 160f, 0f, 160f, 180f, index.toFloat())
            },
            atlasColumns = feeds,
            sourceCodedWidth = 640 / feeds,
            sourceCodedHeight = 180,
            sourceDisplayWidth = 640 / feeds,
            sourceDisplayHeight = 180,
        )

    @Test fun repeatedDragKeepsSameNativeBuffersButUpdatesVertexCoordinates() {
        val cache = SceneQuadBufferCache()
        val buffers = cache.update(scene())
        val firstCoordinate = buffers[0].first.get(0)
        val originalPosition = buffers[0].first
        val originalTexture = buffers[0].second
        for (i in 1..300) {
            val changed = cache.update(scene(x = i.toFloat() / 2))
            assertSame(originalPosition, changed[0].first)
            assertSame(originalTexture, changed[0].second)
        }
        assertEquals(4, cache.allocatedDirectBuffers)
        assertTrue(firstCoordinate != buffers[0].first.get(0))
        assertEquals(0, buffers[0].first.position())
        assertEquals(8, buffers[0].first.limit())
    }

    @Test fun triangleBatchPreservesExactCropAndOverlapOrder() {
        val original = scene()
        val model = original.copy(windows = original.windows.mapIndexed { i, w ->
            w.copy(x=0f,z=(1-i).toFloat())
        })
        val batch = SceneTriangleBatch()
        assertTrue(batch.update(model))
        assertEquals(12,batch.vertexCount)
        val order = intArrayOf(0,1,2,2,1,3)
        model.quads().forEachIndexed { i, q ->
            order.forEachIndexed { j, vertex ->
                for (k in 0..1) {
                    assertEquals(q.positions[vertex*2+k],batch.positions.get(i*12+j*2+k),0f)
                    assertEquals(q.texture[vertex*2+k],batch.uv.get(i*12+j*2+k),0f)
                }
            }
        }
        val positions = batch.positions
        repeat(100) { assertTrue(batch.update(scene(x=it.toFloat()))) }
        assertSame(positions,batch.positions)
        assertTrue(batch.update(scene(feeds=1)))
        assertEquals(6,batch.vertexCount)
        batch.clear()
        assertEquals(0,batch.vertexCount)
    }

    @Test fun feedCountChangesAllocateOnlyForNewWindows() {
        val cache = SceneQuadBufferCache()
        cache.update(scene(feeds = 1))
        assertEquals(2, cache.allocatedDirectBuffers)
        cache.update(scene(feeds = 2))
        assertEquals(4, cache.allocatedDirectBuffers)
        cache.update(scene(feeds = 1))
        assertEquals(4, cache.allocatedDirectBuffers)
        cache.update(scene(feeds = 2))
        assertEquals(4, cache.allocatedDirectBuffers)
        repeat(100) {
            assertEquals(1, cache.update(scene(feeds = 1)).size)
            assertEquals(2, cache.update(scene(feeds = 2)).size)
        }
        assertEquals(4, cache.allocatedDirectBuffers)
    }
}
