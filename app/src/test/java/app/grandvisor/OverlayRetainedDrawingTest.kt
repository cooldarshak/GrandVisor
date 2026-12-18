package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class OverlayRetainedDrawingTest {
    @Test fun geometryUpdatesOnlyChangedOrderedRangeAndInvalidatesOnAtlasOrResize(){
        val d=OverlayGeometryDelta<Int>()
        val a=listOf(1,2,3,4)
        assertEquals(0..3,d.changed(a,640,480,1))
        d.commit(a,640,480,1)
        assertNull(d.changed(a,640,480,1))
        assertEquals(1..1,d.changed(listOf(1,8,3,4),640,480,1))
        assertEquals(1..3,d.changed(listOf(1,8,3,9),640,480,1))
        assertNull(d.changed(listOf(1,2),640,480,1))
        assertEquals(0..3,d.changed(a,641,480,1))
        assertEquals(0..3,d.changed(a,640,480,2))
        d.invalidate()
        assertEquals(0..3,d.changed(a,640,480,1))
    }
    @Test fun driverLabelVisualIdentityDependsOnlyOnDimmedState(){
        for(state in LapState.entries){
            val dim=state==LapState.PIT||state==LapState.KNOCKED_OUT
            assertEquals(dim,mapLabelDimmed(state))
            assertEquals(if(dim)LapState.PIT else LapState.UNKNOWN,mapLabelVisualState(state))
        }
    }

    @Test fun retainedProducerSkipsOnlyRedundantHighRefreshWakeups(){
        val frame=1_000_000_000L
        assertEquals(9L,overlayProducerRearmDelayMs(frame,frame,frame,0,false))
        assertEquals(0L,overlayProducerRearmDelayMs(frame,frame,frame+10_000_000L,0,false))
        assertEquals(0L,overlayProducerRearmDelayMs(frame,frame-8_333_333L,frame,0,false))
        assertEquals(0L,overlayProducerRearmDelayMs(frame,frame,frame,0,true))
        assertEquals(48L,overlayProducerRearmDelayMs(frame,frame,frame,4,true))
    }
    @Test fun pausedCoordinateCorrectionAndInvalidPositionRecoverWithoutStaleMarker() {
        val motion = MapDotMotion()
        motion.beginFrame(1000L)
        motion.sample("1", 10f, 20f, 1.5f)
        motion.beginFrame(1020L)
        val moving = motion.sample("1", 20f, 30f, 1.5f)
        val x = moving.x
        val y = moving.y
        motion.beginFrame(1020L)
        val identical = motion.sample("1", 20f, 30f, 1.5f)
        assertEquals(x, identical.x, 0f)
        assertEquals(y, identical.y, 0f)
        motion.beginFrame(1020L)
        val corrected = motion.sample("1", 40f, 50f, 1.5f)
        assertEquals(40f, corrected.x, 0f)
        assertEquals(50f, corrected.y, 0f)
        motion.beginFrame(1040L)
        motion.sample("1", Float.NaN, 0f, 1.5f)
        motion.beginFrame(1060L)
        val recovered = motion.sample("1", 60f, 70f, 1.5f)
        assertEquals(60f, recovered.x, 0f)
        assertEquals(70f, recovered.y, 0f)
        motion.beginFrame(900L)
        assertEquals(7f, motion.sample("1", 7f, 8f, 1.5f).x, 0f)
    }

    @Test fun retainedDisplayListIsNotReRecordedForVideoOnlyFrames() {
        val validity = OverlayRecordingValidity()
        val key = Any()
        assertTrue(validity.needsRecord(key, 640, 480))
        validity.markRecorded(key, 640, 480)
        repeat(1_000) {
            assertFalse(validity.needsRecord(key, 640, 480))
            validity.markReplayed()
        }
        assertEquals(1L, validity.recordings)
        assertEquals(1_000L, validity.replays)
    }

    @Test fun equalImmutableKeysFromNewTimingSnapshotsReuseTheRecordedLayer() {
        data class VisualKey(val geometry: String, val opacity: Int, val flags: Int)
        val validity = OverlayRecordingValidity()
        validity.markRecorded(VisualKey("monaco", 85, 4), 720, 420)
        repeat(300) {
            assertFalse(validity.needsRecord(VisualKey("monaco", 85, 4), 720, 420))
            validity.markReplayed()
        }
        assertEquals(1L, validity.recordings)
        assertEquals(300L, validity.replays)
        assertTrue(validity.needsRecord(VisualKey("monaco", 84, 4), 720, 420))
        assertTrue(validity.needsRecord(VisualKey("monaco", 85, 5), 720, 420))
        assertTrue(validity.needsRecord(VisualKey("monaco", 85, 4), 721, 420))
    }

    @Test fun changedStaticGeometryStyleOrPanelSizeInvalidatesOnlyTheNeededLayer() {
        val circuit = OverlayRecordingValidity()
        val events = OverlayRecordingValidity()
        val geometry = Any()
        val flags = Any()
        circuit.markRecorded(geometry, 400, 300)
        events.markRecorded(flags, 400, 300)
        assertFalse(circuit.needsRecord(geometry, 400, 300))
        assertFalse(events.needsRecord(flags, 400, 300))
        val nextFlags = Any()
        assertFalse(circuit.needsRecord(geometry, 400, 300))
        assertTrue(events.needsRecord(nextFlags, 400, 300))
        events.markRecorded(nextFlags, 400, 300)
        assertTrue(circuit.needsRecord(geometry, 402, 300))
        assertTrue(events.needsRecord(nextFlags, 402, 300))
        assertTrue(circuit.needsRecord(Any(), 400, 300))
        assertTrue(circuit.needsRecord(geometry, 400, 310))
    }

    @Test fun nativeRegionBoundsCoverExistingColumnsWithoutThreeFullRowLists() {
        for (rowWidth in listOf(181, 361, 722, 1083)) {
            for (density in listOf(0.5f, 1f, 2f, 3f)) {
                val unit = minOf(density, rowWidth / 361f)
                val base = towerRegionBounds(0, rowWidth, unit)
                val sectors = towerRegionBounds(1, rowWidth, unit)
                val tyres = towerRegionBounds(2, rowWidth, unit)
                assertEquals(TowerRegionBounds(0, rowWidth), base)
                assertTrue(sectors.left <= 202f * unit)
                assertTrue(sectors.right >= 330f * unit)
                assertTrue(tyres.left <= 331f * unit)
                assertTrue(tyres.right >= 361f * unit || tyres.right == rowWidth)
                assertTrue(sectors.right >= tyres.left)
                assertTrue(sectors.width < rowWidth)
                assertTrue(tyres.width < rowWidth)
            }
        }
    }

    @Test fun sharedBadgeClockOnlyRunsWhenAVisibleOnboardConsumesIt() {
        assertFalse(shouldShareOnboardBadgeClock(true, true, 4))
        assertFalse(shouldShareOnboardBadgeClock(false, false, 4))
        assertFalse(shouldShareOnboardBadgeClock(false, true, 0))
        assertTrue(shouldShareOnboardBadgeClock(false, true, 1))
        assertTrue(shouldShareOnboardBadgeClock(false, true, 6))
        // Preserve the existing 10Hz sampling and backwards clock recovery;
        // the independent draw-only 50/60Hz clock is deliberately unchanged.
        assertTrue(isOverlaySampleDue(1000L, Long.MIN_VALUE))
        assertFalse(isOverlaySampleDue(1099L, 1000L))
        assertTrue(isOverlaySampleDue(1100L, 1000L))
        assertTrue(isOverlaySampleDue(900L, 1000L))
    }

    @Test fun drawRearmSkipsHighRefreshWakeupWithoutSleepingAfterLateWork() {
        val frame = 1_000_000_000L
        assertEquals(9L, overlayDrawRearmDelayMs(frame, frame))
        assertEquals(5L, overlayDrawRearmDelayMs(frame, frame + 4_000_000L))
        assertEquals(0L, overlayDrawRearmDelayMs(frame, frame + 9_000_000L))
        assertEquals(0L, overlayDrawRearmDelayMs(frame, frame - 1L))
        assertTrue(isOverlayDrawFrameDue(frame + 16_666_666L, frame))
    }

    @Test fun experimentalCadenceDoesNotChangeMediaTimeOrDefaultGate() {
        for ((interval, expected) in listOf(15_000_000L to 60, 30_000_000L to 30, 45_000_000L to 20)) {
            var last = Long.MIN_VALUE
            var frames = 0
            for (i in 0 until 60) {
                val t = i * 1_000_000_000L / 60
                if (isOverlayDrawFrameDue(t, last, interval)) {
                    last = t
                    frames++
                }
            }
            assertEquals(expected, frames)
            assertTrue(isOverlayDrawFrameDue(0L, last, interval))
        }
    }

    @Test fun drawClockSchedulesDrawOnlyRefreshForSixtyAndOneTwentyHertz() {
        for (hz in listOf(50, 60, 120)) {
            val interval = 1_000_000_000L / hz
            var last = Long.MIN_VALUE
            var triggered = 0
            var frame = 0L
            while (frame < 1_000_000_000L) {
                if (isOverlayDrawFrameDue(frame, last)) {
                    triggered++
                    last = frame
                }
                frame += interval
            }
            assertTrue("actual draw updates at $hz Hz were $triggered",
                triggered in 45..65)
        }
        assertTrue(isOverlayDrawFrameDue(500L, 600L))
    }
}
