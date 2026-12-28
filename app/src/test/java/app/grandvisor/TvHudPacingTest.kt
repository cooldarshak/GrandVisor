package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class TvHudPacingTest {
    @Test fun remoteNavigationBoundsOnlyOptionalWork() {
        val p = TvHudPacing()
        assertEquals(15L, p.markerNs(15, 0))
        p.input(1, 20)
        assertEquals(48_000_000L, p.markerNs(32_000_000, 2))
        assertEquals(500L, p.towerMs(250, 2))
        assertEquals(250L, p.towerMs(250, 260_000_001))
        p.input(300_000_000, 101)
        assertTrue(p.late(1_000_000_000))
        assertFalse(p.late(2_400_000_000))
    }

    @Test fun twoProducersDoNotDoubleCountMissesAndRecoveryIsAutomatic() {
        val p = TvHudPacing()
        repeat(2) { p.observe(1, 35_000_000) }
        assertFalse(p.late(40_000_000))
        p.observe(40_000_000, 75_000_000)
        assertTrue(p.late(80_000_000))
        assertEquals(32_000_000, p.markerNs(32_000_000, 3_000_000_000))
        assertEquals(0L, p.rearmMs(0, 45_000_000, 32_000_000))
        assertEquals(15L, p.rearmMs(0, 0, 32_000_000))
    }

    @Test fun sharedConstrainedHudSamplesLessAndDefersBackgroundCameraWhileBusy() {
        val p = TvHudPacing()
        assertEquals(16_000_000L, p.localMarkerNs(16_000_000, constrained = true, sharing = false))
        assertEquals(48_000_000L, p.localMarkerNs(16_000_000, constrained = true, sharing = true))
        assertEquals(16_000_000L, p.localMarkerNs(16_000_000, constrained = false, sharing = true))
        assertEquals(350L, p.towerMs(250, 0, constrainedOverlayLoad = true))
        assertTrue(p.canStartCamera(0))
        p.input(1, 0)
        assertFalse(p.canStartCamera(2))
        p.videoLate(260_000_001)
        assertFalse(p.canStartCamera(1_000_000_000))
        assertTrue(p.canStartCamera(2_300_000_000))
    }
}
