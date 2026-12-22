package app.grandvisor.tiled

import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoWindow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class AvcSceneSinkTest {
    @Test fun fullGridKeepsAllSlotsWhenCameraOrderIsReversed() {
        val count = app.grandvisor.AppState.MAX_SINGLE_DECODER_FEEDS
        val geometry = AvcWindowGeometry(count)
        val windows = List(count) { VideoWindow(it, it, it * 2f, 0f, 2f, 2f, it.toFloat()) }
        geometry.update(VideoScene(count * 2f, 2f, count * 2, 2, count, windows))
        assertEquals(count, geometry.size)
        assertEquals(windows.indices.toSet(), windows.indices.map { geometry.source(it) }.toSet())
        val projection = AvcVisibleRow(count)
        val frames = List(count) {
            AvcFrameQueue.Frame(AvcSequenceDecoder.Output(0L, it, 2, 2), ByteBuffer.allocateDirect(6))
        }
        val visible = windows.indices.reversed().toList()
        projection.present(frames, visible) { row ->
            assertEquals(visible, row.map { it.stamp.camera })
            assertEquals(visible, row.indices.map { projection.textureSlot(it) })
        }
    }

    @Test fun retiredFrameCannotPublishEvenWhenThePlatformSwapSucceeded() {
        var current = true
        var swaps = 0
        var publications = 0
        fun present(retireDuringSwap: Boolean, success: Boolean = true) {
            swapCurrentAvcRow({ current }) {
                swaps++
                if (retireDuringSwap) current = false
                success
            }
            publications++
        }
        present(false)
        assertThrows(IllegalStateException::class.java) { present(false, success = false) }
        assertThrows(IllegalStateException::class.java) { present(true) }
        assertThrows(IllegalStateException::class.java) { present(false) }
        assertEquals(3, swaps)
        assertEquals(1, publications)
    }

    @Test fun layoutChangesReuseDirectSlotsInPainterOrderWithOriginalClipping() {
        val geometry = AvcWindowGeometry(2)
        val slots = List(2) { geometry.vertices(it) }
        val a = VideoWindow(91, 0, -10f, 4f, 80f, 40f, 1f)
        val b = VideoWindow(17, 1, 50f, -8f, 64f, 60f, 0f)
        val scene = VideoScene(100f, 50f, 4, 2, 2, listOf(a, b))
        val moved = scene.copy(windows = listOf(a.copy(z = -1f, x = 12f), b))
        val subset = VideoScene(100f, 50f, 2, 2, 1, listOf(b.copy(source = 0)))
        for (layout in listOf(scene, moved, subset, scene)) {
            geometry.update(layout)
            val expected = layout.quads()
            assertEquals(expected.size, geometry.size)
            expected.forEachIndexed { index, quad ->
                val buffer = geometry.vertices(index)
                assertSame(slots[index], buffer)
                assertTrue(buffer.isDirect)
                assertEquals(ByteOrder.nativeOrder(), buffer.order())
                assertEquals(0, buffer.position())
                assertEquals(8, buffer.remaining())
                assertEquals(layout.windows.single { it.id == quad.id }.source, geometry.source(index))
                val actual = FloatArray(8)
                buffer.get(actual)
                assertArrayEquals(quad.positions, actual, 0f)
            }
        }
    }

    @Test fun mixedResolutionProjectionKeepsEncodedTextureSlotsUntilRowRetires() {
        fun frame(id: Int, height: Int) = AvcFrameQueue.Frame(
            AvcSequenceDecoder.Output(0L, id, height * 16 / 9, height), ByteBuffer.allocateDirect(6))
        val original = listOf(frame(27, 540), frame(6, 540), frame(44, 1080))
        val projection = AvcVisibleRow(3)
        val geometry = AvcWindowGeometry(3)
        val hidden = VideoWindow(7, 0, 0f, 0f, 50f, 50f, 2f)
        val large = VideoWindow(8, 1, 50f, 0f, 50f, 50f, 1f)
        geometry.update(VideoScene(100f, 50f, 4, 2, 2, listOf(hidden, large)))
        projection.present(original, listOf(27, 44)) { visible ->
            // The top-resolution camera draws first, as visible source 1,
            // into encoded slot 2. Slot 1 still holds the hidden 540p lane.
            val source = geometry.source(0)
            assertEquals(1, source)
            assertEquals(2, projection.textureSlot(source))
            assertSame(original[2], visible[source])
            assertEquals(0, projection.textureSlot(geometry.source(1)))
        }
        projection.present(original, listOf(44)) {
            assertEquals(2, projection.textureSlot(0))
        }
        projection.present(original, listOf(27, 6, 44)) {
            assertEquals(listOf(0, 1, 2), it.indices.map(projection::textureSlot))
        }
        val retired = listOf(original[0], original[2])
        projection.present(retired, listOf(27, 44)) {
            assertEquals(listOf(0, 1), it.indices.map(projection::textureSlot))
        }
        projection.present(listOf(original[0], frame(44, 540)), listOf(44)) {
            assertEquals(1, projection.textureSlot(0))
            assertEquals(540, it.single().stamp.height)
        }
    }

    @Test fun projectionBorrowsMatchingRowAndClearsSubsetReferencesEvenOnFailure() {
        val projection = AvcVisibleRow(3)
        val cameras = listOf(27, 6, 44)
        val row = cameras.map { camera ->
            AvcFrameQueue.Frame(AvcSequenceDecoder.Output(0L, camera, 2, 2), ByteBuffer.allocateDirect(6))
        }
        projection.present(row, cameras) { assertSame(row, it) }
        lateinit var scratch: List<AvcFrameQueue.Frame>
        projection.present(row, listOf(44, 27)) {
            scratch = it
            assertEquals(2, it.size)
            assertSame(row[2], it[0])
            assertSame(row[0], it[1])
        }
        assertTrue(scratch.isEmpty())
        assertThrows(IllegalStateException::class.java) {
            projection.present(row, listOf(6)) {
                assertSame(scratch, it)
                assertSame(row[1], it.single())
                error("swap failed")
            }
        }
        assertTrue(scratch.isEmpty())
        for (invalid in listOf(listOf(27, 99), listOf(27, 27))) {
            assertThrows(IllegalArgumentException::class.java) {
                projection.present(row, invalid) { fail("Invalid projection reached draw") }
            }
            assertTrue(scratch.isEmpty())
        }
        projection.present(row, listOf(6, 44, 27)) {
            assertSame(scratch, it)
            assertEquals(listOf(6, 44, 27), it.map { frame -> frame.stamp.camera })
        }
        assertTrue(scratch.isEmpty())
    }
}
