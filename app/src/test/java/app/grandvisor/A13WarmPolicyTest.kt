package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class A13WarmPolicyTest {
    @Test fun liveSourceClockRejectsUnpublishedTailExpiredTimeAndMissingOrigin() {
        assertEquals(2_500L, A13WarmPolicy.livePosition(12_500L, 10_000L, 12_000L, 14_000L))
        assertEquals(2_000L, A13WarmPolicy.livePosition(12_000L, 10_000L, 12_000L, 14_000L))
        assertNull(A13WarmPolicy.livePosition(14_000L, 10_000L, 12_000L, 14_000L))
        assertNull(A13WarmPolicy.livePosition(11_999L, 10_000L, 12_000L, 14_000L))
        assertNull(A13WarmPolicy.livePosition(12_500L, 0L, 12_000L, 14_000L))
    }

    @Test fun fullRosterFitsAnIndependentProbeWithoutChangingLayoutOrDirectorAdmission() {
        assertEquals(25, A13WarmPolicy.probeLimit(1, rolling = true, event = false))
        assertEquals(32, A13WarmPolicy.probeLimit(8, rolling = true, event = false))
        assertEquals(10, A13WarmPolicy.probeLimit(8, rolling = false, event = false))
        assertEquals(19, A13WarmPolicy.probeLimit(8, rolling = false, event = true))
    }

    @Test fun retryBacksOffButNeverAbandonsTheCurrentCamera() {
        val policy = A13WarmPolicy()
        policy.attempted("driver1", 100, 0)
        assertFalse(policy.eligible("driver1", 100, 249))
        assertTrue(policy.eligible("driver1", 100, 250))
        assertTrue(policy.eligible("driver1", 200, 1))
        assertTrue(policy.eligible("driver2", 100, 1))
        repeat(10) { policy.attempted("driver1", 100, 250) }
        assertFalse(policy.eligible("driver1", 100, 2249))
        assertTrue(policy.eligible("driver1", 100, 2250))
        policy.succeeded("driver1", 100)
        assertTrue(policy.eligible("driver1", 100, 251))
        policy.attempted("driver1", 100, 252)
        policy.retain(setOf(200L))
        assertTrue(policy.eligible("driver1", 100, 251))
    }

    @Test fun workersYieldToProgrammeAndShareSpareCapacity() {
        fun workers(buffer: Long, preparing: Int = 0, tv: Boolean = false, pressure: Boolean = false) =
            A13WarmPolicy.workers(buffer, 6000, preparing, tv, pressure)
        assertEquals(0, workers(5999))
        assertEquals(1, workers(6000))
        assertEquals(2, workers(12000))
        assertEquals(4, workers(24000))
        assertEquals(2, workers(24000, tv = true))
        assertEquals(1, workers(24000, preparing = 3))
        assertEquals(0, workers(24000, pressure = true))
    }

    @Test fun coverageRequiresAdjacentFreshParentsAtTheActualClock() {
        val starts = mapOf(0L to 1_900_000L, 1_900_000L to 1_700_000L, 4_000_000L to 1_000_000L)
        assertEquals(true to true, A13WarmPolicy.coverage(1899, starts))
        assertEquals(true to false, A13WarmPolicy.coverage(1900, starts))
        assertEquals(false to false, A13WarmPolicy.coverage(3600, starts))
        assertEquals(false to false, A13WarmPolicy.coverage(5000, starts))
    }
}
