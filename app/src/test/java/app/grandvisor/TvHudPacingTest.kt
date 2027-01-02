package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class TvHudPacingTest {
    @Test fun controlsYieldToEditsAndCountTailBuckets() {
        val control = CameraWindowTiming(0)
        val edit = CameraWindowTiming(1)
        assertTrue(control.startControl())
        try {
            assertFalse(edit.startControl())
            for (i in 1L..100L) control.record(i,when {
                i<=95 -> 10_000_001L
                i<=99 -> 100_000_000L
                else -> Long.MAX_VALUE
            },16_000_000L,0,0,0,0,0,0)
            val result=control.snapshot()
            assertEquals(11,result.getInt("p95Ms"))
            assertEquals(100,result.getInt("p99Ms"))
            assertEquals(5,result.getInt("stalls100Ms"))
            assertEquals(1,result.getInt("over500Ms"))
            edit.start()
            control.stop()
            assertSame(edit,CameraWindowTiming.active())
        } finally { edit.stop(); control.stop() }
    }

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
        assertTrue(p.canStartCamera(2, foregroundMetadata = true))
        p.videoLate(260_000_001)
        assertFalse(p.canStartCamera(1_000_000_000))
        assertFalse(p.canStartCamera(1_000_000_000, foregroundMetadata = true))
        assertTrue(p.canStartCamera(2_300_000_000))
    }

    @Test fun hotOverlayAvoidsRedundantVsyncWithoutChangingCameraOrVideoTiming() {
        val normal=15_000_000L
        assertEquals(normal,thermalMarkerInterval(2,normal,false))
        assertEquals(32_000_000L,thermalMarkerInterval(2,normal,true))
        assertEquals(48_000_000L,thermalMarkerInterval(3,normal,true))
        assertEquals(64_000_000L,thermalMarkerInterval(4,normal,true))
        assertEquals(47L,markerRearmMs(0,0,64_000_000L))
        assertEquals(15L,markerRearmMs(0,16_000_000L,48_000_000L))
        assertEquals(0L,markerRearmMs(0,49_000_000L,48_000_000L))
        assertEquals(0L,markerRearmMs(Long.MIN_VALUE,5L,48_000_000L))
        assertEquals(9L,markerRearmMs(0,0,normal))
    }

    @Test fun textureUpdatesAndHwuiCommitsCannotQualifyPhysicalDisplay() {
        val timing=CameraWindowTiming(100L)
        timing.start()
        try {
            assertFalse(timing.textureUpdated(1,2,90))
            assertTrue(timing.textureUpdated(1,2,110))
            assertFalse(timing.textureUpdated(1,2,112))
            assertFalse(timing.textureUpdated(1,3,113))
            timing.windowCommitted(1,3,114)
            timing.windowCommitted(2,2,115)
            assertFalse(timing.snapshot().has("windowCommitCallbackFromTraceNs"))
            timing.windowCommitted(1,2,116)
            timing.windowCommitted(1,2,120)
            val report=timing.snapshot()
            assertEquals(2,report.getInt("textureUpdates"))
            assertEquals(2L,report.getLong("maxUpdateGapNs"))
            assertEquals(16L,report.getLong("windowCommitCallbackFromTraceNs"))
            assertEquals("UNVERIFIED",report.getString("physicalPresentation"))
        } finally { timing.stop() }
        assertFalse(timing.textureUpdated(1,2,121))
    }
}
