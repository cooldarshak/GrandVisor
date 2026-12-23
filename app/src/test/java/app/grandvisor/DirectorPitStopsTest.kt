package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorPitStopsTest {
    private val first = DirectorPitVisit("4", 2_000)
    private val second = DirectorPitVisit("16", 3_000)

    @Test fun reportsOverlappingVisitsAndClosesOnlyAnObservedExit() {
        val firstCar = history(2_000, 4_000)
        val secondCar = history(3_000, 5_000)
        val laps = mapOf("16" to secondCar, "4" to firstCar)
        val overlap = directorPitFrame(laps, 3_500)
        assertEquals(listOf(first, second), overlap.visits)
        assertFalse(overlap.hasExited(first))
        assertFalse(overlap.hasExited(second))

        val afterFirstExit = directorPitFrame(laps, 4_000)
        assertEquals(listOf(second), afterFirstExit.visits)
        assertTrue(afterFirstExit.hasExited(first))
        assertFalse(afterFirstExit.hasExited(second))
        assertFalse(directorPitFrame(mapOf("4" to firstCar), 5_000).hasExited(second))
    }

    @Test fun chargesAvailableSlotsWithoutDisplacingOrReopeningManuallyClosedFeeds() {
        val admission = DirectorPitAdmission()
        val active = DirectorPitFrame(listOf(first, second), emptySet())
        admission.observe(1, active, emptySet())
        assertEquals(emptyList<DirectorPitVisit>(), admission.available(active, DRIVERS, 0))
        assertEquals(listOf(first), admission.available(active, DRIVERS, 1))
        admission.requested(listOf(first))
        assertEquals(listOf(second), admission.available(active, DRIVERS, 2))
        // The manually selected onboard was observed with no vacant slots.
        admission.observe(1, active, setOf("16"))
        assertEquals(emptyList<DirectorPitVisit>(), admission.available(active, DRIVERS, 0))
        admission.observe(1, active, emptySet())
        assertEquals(emptyList<DirectorPitVisit>(), admission.available(active, DRIVERS, 2))
    }

    @Test fun admitsASecondVisitAndResetsOnAReplaySeek() {
        val admission = DirectorPitAdmission()
        val laterVisit = first.copy(enteredUtc = 6_000)
        val before = DirectorPitFrame(listOf(first), emptySet())
        val after = DirectorPitFrame(listOf(laterVisit), emptySet())
        admission.observe(1, before, emptySet())
        admission.requested(admission.available(before, DRIVERS, 1))
        admission.observe(1, after, emptySet())
        assertEquals(listOf(laterVisit), admission.available(after, DRIVERS, 1))
        admission.observe(2, before, emptySet())
        assertEquals(listOf(first), admission.available(before, DRIVERS, 1))
    }

    private fun history(enter: Long, exit: Long): DriverLaps {
        fun atPit(inPit: Boolean) = DriverLaps.Snapshot(1, emptyList(), emptyList(), null, null, inPit, null, null)
        return DriverLaps(longArrayOf(1_000, enter, exit), listOf(atPit(false), atPit(true), atPit(false)), LongArray(0))
    }

    private companion object {
        val DRIVERS = setOf("4", "16")
    }
}
