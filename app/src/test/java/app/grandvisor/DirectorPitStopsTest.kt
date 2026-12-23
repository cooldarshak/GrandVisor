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
        assertEquals(emptyList<DirectorPitVisit>(), admission.available(1, active, emptySet(), DRIVERS, 0))
        assertEquals(listOf(first), admission.available(1, active, emptySet(), DRIVERS, 1))
        admission.requested(listOf(first))
        assertEquals(listOf(second), admission.available(1, active, emptySet(), DRIVERS, 2))
        assertEquals(emptyList<DirectorPitVisit>(), admission.available(1, active, setOf("16"), DRIVERS, 2))
        assertEquals(emptyList<DirectorPitVisit>(), admission.available(1, active, emptySet(), DRIVERS, 2))
    }

    @Test fun admitsASecondVisitAndResetsOnAReplaySeek() {
        val admission = DirectorPitAdmission()
        val laterVisit = first.copy(enteredUtc = 6_000)
        admission.requested(admission.available(1, DirectorPitFrame(listOf(first), emptySet()), emptySet(), DRIVERS, 1))
        assertEquals(listOf(laterVisit), admission.available(1, DirectorPitFrame(listOf(laterVisit), emptySet()),
            emptySet(), DRIVERS, 1))
        assertEquals(listOf(first), admission.available(2, DirectorPitFrame(listOf(first), emptySet()), emptySet(), DRIVERS, 1))
    }

    private fun history(enter: Long, exit: Long): DriverLaps {
        fun atPit(inPit: Boolean) = DriverLaps.Snapshot(1, emptyList(), emptyList(), null, null, inPit, null, null)
        return DriverLaps(longArrayOf(1_000, enter, exit), listOf(atPit(false), atPit(true), atPit(false)), LongArray(0))
    }

    private companion object {
        val DRIVERS = setOf("4", "16")
    }
}
