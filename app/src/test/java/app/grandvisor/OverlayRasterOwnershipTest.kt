package app.grandvisor

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import app.grandvisor.PlanA2ActivationEvidence.Metric
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlayRasterOwnershipTest {
    @Test fun failedPaintReturnsReservationAndOldGenerationCannotOverwriteNewCache() {
        OverlayRasterOwnership.trimIdle()
        val broken = OverlaySpriteAsset(8,8,Density(1f),LayoutDirection.Ltr) {
            assertFalse(Thread.holdsLock(OverlayRasterOwnership))
            error("paint")
        }
        repeat(513) {
            val failure = runCatching { broken.rasterLease().use {} }.exceptionOrNull()
            assertEquals("paint", failure?.message)
        }
        OverlayRasterFrame.Cache().use { cache ->
            val stale = OverlaySpriteAsset(8,8,Density(1f),LayoutDirection.Ltr) {
                assertFalse(Thread.holdsLock(cache))
                cache.trim()
            }
            fun frame(asset: OverlaySpriteAsset) = OverlaySpriteFrame(8, 8, listOf(OverlaySpritePlacement(asset,0f,0f)))
            assertNull(cache.acquire(frame(stale)))
            assertEquals(0L, cache.rebuilds)
            val valid = OverlaySpriteAsset(8,8,Density(1f),LayoutDirection.Ltr) {}
            requireNotNull(cache.acquire(frame(valid))).use {
                assertFalse(it.bitmap(valid).isRecycled)
                assertEquals(1L, cache.rebuilds)
            }
        }
        OverlayRasterOwnership.trimIdle()
    }

    @Test fun sharedTowerPixelsCountOnceFromFirstPinToLastReleaseAndTrim() {
        OverlayRasterOwnership.trimIdle()
        val session = PlanA2ActivationEvidence.begin()
        fun bytes(metric: Metric) = session.metrics.get(metric.ordinal)
        var paints = 0
        try {
            val cell = OverlaySpriteAsset(8, 8, Density(1f), LayoutDirection.Ltr) { paints++ }
            cell.markTowerRegion(1)
            val map = OverlaySpriteAsset(8, 8, Density(1f), LayoutDirection.Ltr) {}
            map.rasterLease().use { assertEquals(0L, bytes(Metric.TOWER_RASTER_CREATED_BYTES)) }
            var size = 0L
            cell.rasterLease().use { first ->
                size = first.bitmap.allocationByteCount.toLong()
                assertTrue(size > 0)
                cell.rasterLease().use { second ->
                    assertSame(first.bitmap,second.bitmap)
                    assertEquals(size,bytes(Metric.TOWER_RASTER_CREATED_BYTES))
                    assertEquals(size,bytes(Metric.TOWER_RASTER_PIN_BYTES))
                }
                OverlayRasterOwnership.trimIdle()
                assertFalse(first.bitmap.isRecycled)
                assertEquals(0L,bytes(Metric.TOWER_RASTER_UNPIN_BYTES))
                assertEquals(0L,bytes(Metric.TOWER_RASTER_RECYCLED_BYTES))
            }
            assertEquals(size,bytes(Metric.TOWER_RASTER_UNPIN_BYTES))
            cell.rasterLease().use { assertEquals(1,paints) }
            assertEquals(2 * size,bytes(Metric.TOWER_RASTER_PIN_BYTES))
            assertEquals(2 * size,bytes(Metric.TOWER_RASTER_UNPIN_BYTES))
            repeat(2) { OverlayRasterOwnership.trimIdle() }
            assertEquals(size,bytes(Metric.TOWER_RASTER_RECYCLED_BYTES))
        } finally {
            PlanA2ActivationEvidence.end(session)
            OverlayRasterOwnership.trimIdle()
        }
    }
}
