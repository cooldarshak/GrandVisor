package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class SceneFrameDemandTest {
    @Test fun videoOnlyDemandIsDistinctFromExplicitRedraw() {
        val demand = SceneFrameDemand()
        assertTrue(demand.videoArrived(100))
        assertFalse(demand.hasExplicitDraw())
        assertFalse(demand.requestDraw())
        assertTrue(demand.hasExplicitDraw())
        assertTrue(demand.beginFrame())
        assertFalse(demand.hasExplicitDraw())
        demand.onDrawUnavailable(true)
        assertTrue(demand.hasExplicitDraw())
        assertTrue(demand.retryLatchContention())
        assertTrue(demand.beginFrame())
        demand.onDrawCompleted()
        assertTrue(demand.videoArrived(200))
        assertFalse(demand.hasExplicitDraw())
        demand.reset()
        assertFalse(demand.hasExplicitDraw())
    }

    @Test fun pendingAgeSurvivesCoalescingAndClearsOnConsumption() {
        val demand = SceneFrameDemand()
        assertTrue(demand.videoArrived(1_000L))
        assertFalse(demand.videoArrived(2_000L))
        assertEquals(2_000L, demand.pendingAgeNs(3_000L))
        assertTrue(demand.beginFrame())
        assertEquals(0L, demand.pendingAgeNs(4_000L))
        demand.videoArrived(5_000L)
        demand.discardPendingVideo()
        assertEquals(0L, demand.pendingAgeNs(6_000L))
    }
    @Test fun severalCodecCallbacksNeedOnlyOneDisplayFrame() {
        val frames = SceneFrameDemand()
        assertTrue(frames.videoArrived())
        assertTrue(frames.hasPendingVideo())
        repeat(12) { assertFalse(frames.videoArrived()) }
        assertTrue(frames.beginFrame())
        assertFalse(frames.hasPendingVideo())
        assertTrue(frames.videoArrived())
        assertTrue(frames.beginFrame())
    }

    @Test fun aPausedVideoCanRedrawWithoutConsumingAnotherCodecImage() {
        val frames = SceneFrameDemand()
        assertTrue(frames.requestDraw())
        assertFalse(frames.requestDraw())
        assertFalse(frames.beginFrame())
        assertTrue(frames.videoArrived())
        assertFalse(frames.requestDraw())
        assertTrue(frames.beginFrame())
    }

    @Test fun unavailableOutputPreservesLastVideoWithoutBusyLoop() {
        val frames = SceneFrameDemand()
        assertTrue(frames.videoArrived())
        assertTrue(frames.beginFrame())
        frames.onDrawUnavailable(hadNewVideo = true)
        assertFalse(frames.hasPendingVideo()) // No callback remains scheduled.
        assertTrue(frames.requestDraw()) // A later valid output explicitly resumes.
        assertTrue(frames.hasPendingVideo())
        assertTrue(frames.beginFrame())
        assertFalse(frames.hasPendingVideo())
    }

    @Test fun unavailableLayoutRedrawDoesNotInventDecoderPictures() {
        val frames = SceneFrameDemand()
        assertTrue(frames.requestDraw())
        assertFalse(frames.beginFrame())
        frames.onDrawUnavailable(hadNewVideo = false)
        assertTrue(frames.requestDraw())
        assertFalse(frames.beginFrame())
        frames.onDrawUnavailable(hadNewVideo = false)
        frames.reset()
        assertTrue(frames.videoArrived())
        assertTrue(frames.beginFrame())
    }

    @Test fun resetDiscardsStaleCallbacksAcrossSurfaceRecreation() {
        val frames = SceneFrameDemand()
        assertTrue(frames.videoArrived())
        frames.reset()
        assertTrue(frames.requestDraw())
        assertFalse(frames.beginFrame())
    }

    @Test fun coalescedLatchesAreCountedSeparatelyFromSubmissions() {
        val demand = SceneFrameDemand()
        org.junit.Assert.assertTrue(demand.videoArrived())
        org.junit.Assert.assertFalse(demand.videoArrived())
        org.junit.Assert.assertFalse(demand.videoArrived())
        org.junit.Assert.assertEquals(2L, demand.takeCoalescedVideoArrivals())
        org.junit.Assert.assertTrue(demand.beginFrame())
        org.junit.Assert.assertEquals(0L, demand.takeCoalescedVideoArrivals())
        org.junit.Assert.assertTrue(demand.videoArrived())
        demand.reset()
        org.junit.Assert.assertEquals(0L, demand.takeCoalescedVideoArrivals())
    }
    @Test fun atlasChangeDiscardsOldPictureWithoutLosingScheduledCallback() {
        val demand = SceneFrameDemand()
        assertTrue(demand.videoArrived())
        demand.discardPendingVideo()
        assertFalse(demand.hasPendingVideo())
        assertFalse(demand.beginFrame())
        assertTrue(demand.videoArrived())
        assertTrue(demand.beginFrame())
    }
    @Test fun unavailableDrawPreservesOldestAgeAndCoalescedBacklog() {
        val demand = SceneFrameDemand()
        assertTrue(demand.videoArrived(100L))
        assertFalse(demand.videoArrived(200L))
        assertTrue(demand.hasCoalescedPendingVideo())
        assertTrue(demand.beginFrame())
        demand.onDrawUnavailable(true)
        assertTrue(demand.requestDraw())
        assertEquals(300L, demand.pendingAgeNs(400L))
        assertTrue(demand.hasCoalescedPendingVideo())
        assertTrue(demand.beginFrame())
        assertFalse(demand.hasCoalescedPendingVideo())
    }
    @org.junit.Test fun boundedLatchContentionKeepsPausedLayoutAndPendingPicture(){
        val demand=SceneFrameDemand()
        org.junit.Assert.assertTrue(demand.videoArrived(100))
        repeat(2){
            org.junit.Assert.assertTrue(demand.beginFrame())
            demand.onDrawUnavailable(true)
            org.junit.Assert.assertTrue(demand.retryLatchContention())
        }
        org.junit.Assert.assertTrue(demand.beginFrame())
        demand.onDrawUnavailable(true)
        org.junit.Assert.assertFalse(demand.retryLatchContention())
        org.junit.Assert.assertTrue(demand.videoArrived(200))
        org.junit.Assert.assertTrue(demand.beginFrame())
        demand.onDrawCompleted()
        org.junit.Assert.assertTrue(demand.requestDraw())
        org.junit.Assert.assertFalse(demand.beginFrame())
        demand.onDrawUnavailable(false)
        org.junit.Assert.assertTrue(demand.retryLatchContention())
        org.junit.Assert.assertFalse(demand.beginFrame())
    }
}
