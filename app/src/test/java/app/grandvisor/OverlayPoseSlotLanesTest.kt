package app.grandvisor

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.*
import org.junit.Test

class OverlayPoseSlotLanesTest {
    private val asset = OverlaySpriteAsset(4, 4, Density(1f), LayoutDirection.Ltr) {}

    @Test fun reverseLabelsKeepPainterOrderAcrossReuseAndRetirement() {
        val slot = OverlayPoseSlots.Slot(true)
        val data = requireNotNull(slot.lanes)
        assertTrue(data.isDirect)
        assertTrue(slot.tryAcquire())
        slot.fill(0) { _, markers, labels ->
            labels.place(asset, 3f, 4f)
            markers.place(asset, 1f, 2f)
            labels.place(asset, 5f, 6f)
        }
        assertEquals(1, slot.markerCount)
        assertEquals(listOf(1f, 3f, 5f), slot.map { it.x })
        assertEquals(2f, data.getFloat(4), 0f)
        assertEquals(4f, data.getFloat(data.capacity() - 4), 0f)
        assertEquals(6f, data.getFloat(data.capacity() - 12), 0f)
        slot.retain()
        slot.clearIdle()
        slot.release()
        assertFalse(slot.tryAcquire())
        assertEquals(3, slot.size)
        slot.release()
        assertEquals(0, slot.size)
        assertTrue(slot.tryAcquire())
        slot.fill(1) { _, _, labels -> labels.place(asset, 9f, 8f) }
        assertEquals(0, slot.markerCount)
        assertEquals(9f, slot.single().x, 0f)
        slot.release()
    }

    @Test fun noOverlapAtCapacityAndNoNativeAllocationOnReference() {
        assertNull(OverlayPoseSlots.Slot().lanes)
        val slot = OverlayPoseSlots.Slot(true)
        assertTrue(slot.tryAcquire())
        slot.fill(0) { _, markers, labels ->
            labels.place(asset, 3f, 4f)
            repeat(OVERLAY_MAX_PLACEMENTS - 1) { markers.place(asset, 1f, 2f) }
            assertTrue(runCatching { markers.place(asset, 7f, 8f) }.isFailure)
        }
        assertEquals(3f, slot.last().x, 0f)
        slot.release()
    }

    @Test fun invalidTranslationsCannotProduceLeasedFramesAndReturnTheSlot() {
        for (useNativeLane in listOf(false, true)) {
            val slots = OverlayPoseSlots(useNativeLane)
            val topology = OverlaySpriteTopology.Frames()
            repeat(4) {
                assertThrows(IllegalStateException::class.java) {
                    slots.capture(topology, 0L, 10, 10) { _, markers, labels ->
                        markers.place(asset, 1f, 2f)
                        labels.place(asset, Float.NaN, 4f)
                    }
                }
            }
            val frame = requireNotNull(slots.capture(topology, 0L, 10, 10) { _, markers, _ ->
                markers.place(asset, 3f, 4f)
            })
            try {
                assertNotNull(OverlaySpriteTopology.translationOnly(frame.sprites))
                assertEquals(3f, frame.sprites.single().x, 0f)
            } finally {
                OverlaySpriteTopology.release(frame.sprites)
            }
        }
    }

    @Test fun reusedRasterRetainsEachQueuedFramesOwnSurfaceRevision() {
        val frame = OverlaySpriteFrame(10, 10, emptyList())
        OverlayRasterFrame.Cache().use { cache ->
            requireNotNull(cache.acquire(frame, 5L)).use { old ->
                requireNotNull(cache.acquire(frame, 6L)).use { current ->
                    assertEquals(5L, old.surfaceRevision)
                    assertEquals(6L, current.surfaceRevision)
                    assertEquals(1L, cache.rebuilds)
                }
            }
        }
    }
}
