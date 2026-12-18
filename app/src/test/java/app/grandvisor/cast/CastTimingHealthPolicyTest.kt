package app.grandvisor.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastTimingHealthPolicyTest {
    @Test fun sustainedSaturationCountsOnlyContinuousObservedCoverageAfterSettling() {
        val tracker = CastTimingSaturationTracker()
        for (now in 0L..5_000L step 1_000L)
            tracker.observe("load", 1, now, true, true, true)
        val first = tracker.snapshot()
        org.junit.Assert.assertEquals(4L, first.measured)
        org.junit.Assert.assertEquals(4L, first.saturated)
        org.junit.Assert.assertEquals(3_000L, first.longestMs)
        org.junit.Assert.assertEquals(1L, first.sustainedEpisodes)
        tracker.observe("load", 1, 6_000, true, true, false)
        tracker.observe("load", 1, 7_000, true, true, null)
        tracker.observe("load", 1, 10_000, true, true, null)
        org.junit.Assert.assertTrue(tracker.snapshot().missing >= 2L)
        org.junit.Assert.assertEquals(1L, tracker.snapshot().sustainedEpisodes)
        tracker.observe("load", 2, 11_000, true, true, true)
        org.junit.Assert.assertEquals(0L, tracker.snapshot().measured)
    }

    @Test fun repeatedAndMissingSamplesCannotManufactureMeasuredSaturation() {
        val tracker = CastTimingSaturationTracker()
        for (now in 0L..2_000L step 1_000L) tracker.observe("load", 1, now, true, true, true)
        repeat(600) { tracker.observe("load", 1, 2_000, true, true, true) }
        assertEquals(1L, tracker.snapshot().measured)
        tracker.observe("load", 1, 3_000, true, true, null)
        tracker.observe("load", 1, 4_000, true, true, true)
        tracker.observe("load", 1, 5_000, true, true, true)
        assertEquals(3L, tracker.snapshot().measured)
        assertEquals(1L, tracker.snapshot().missing)
        assertEquals(1_000L, tracker.snapshot().longestMs)
        assertEquals(0L, tracker.snapshot().sustainedEpisodes)
    }

    @Test fun detectsMapStallWithoutBlamingHealthyTower() {
        assertTrue(CastTimingHealthPolicy.healthy(250, 3_000, true, true, true))
        assertFalse(CastTimingHealthPolicy.healthy(2_000, 3_000, true, true, true))
    }

    @Test fun detectsTowerStallIndependentlyOfCarMotion() {
        assertTrue(CastTimingHealthPolicy.healthy(400, 8_000, true, true, true))
        assertFalse(CastTimingHealthPolicy.healthy(400, 12_000, true, true, true))
        assertTrue(CastTimingHealthPolicy.healthy(400, 12_000, true, false, true))
        assertFalse(CastTimingHealthPolicy.healthy(-1, -1, true, true, true))
        assertFalse(CastTimingHealthPolicy.healthy(-1, 50, false, true, true))
    }

    @Test fun freshPacketWithExpiredPredictionCannotClaimHealthyDriverMotion() {
        assertFalse(CastTimingHealthPolicy.healthy(
            100, 300, mapEnabled = true, towerEnabled = true,
            videoAdvancing = true, predictionSaturated = true))
        assertTrue(CastTimingHealthPolicy.healthy(
            100, 300, mapEnabled = false, towerEnabled = true,
            videoAdvancing = true, predictionSaturated = true))
        assertTrue(CastTimingHealthPolicy.healthy(
            100, 300, mapEnabled = true, towerEnabled = true,
            videoAdvancing = false, predictionSaturated = true))
    }

    @Test fun bufferingOrPausedVideoDoesNotCreateFalseAlarm() {
        assertTrue(CastTimingHealthPolicy.healthy(-1, -1, true, true, false))
        assertTrue(CastTimingHealthPolicy.healthy(-1, -1, false, false, true))
    }
}
