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
        assertFalse(directorPitFrame(laps, 1_000).hasExited(first))
        assertFalse(DirectorPitFrame(listOf(first.copy(enteredUtc = 1_500)), emptyMap()).hasExited(first))
    }

    @Test fun chargesAvailableSlotsWithoutDisplacingOrReopeningManuallyClosedFeeds() {
        val admission = DirectorPitAdmission()
        val active = DirectorPitFrame(listOf(first, second), emptyMap())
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
        val before = DirectorPitFrame(listOf(first), emptyMap())
        val after = DirectorPitFrame(listOf(laterVisit), emptyMap())
        admission.observe(1, before, emptySet())
        admission.requested(admission.available(before, DRIVERS, 1))
        admission.observe(1, after, emptySet())
        assertEquals(listOf(laterVisit), admission.available(after, DRIVERS, 1))
        admission.observe(2, before, emptySet())
        assertEquals(listOf(first), admission.available(before, DRIVERS, 1))
    }

    @Test fun anExitDuringPreparationAllowsTheRemainingPitOnboardToOpen() {
        val admission = DirectorPitAdmission()
        val active = DirectorPitFrame(listOf(first, second), emptyMap())
        admission.observe(1, active, emptySet())
        admission.requested(admission.available(active, DRIVERS, 2))
        val afterExit = DirectorPitFrame(listOf(second), mapOf("4" to 4_000L))
        admission.observe(1, afterExit, emptySet())
        assertEquals(listOf(second), admission.available(afterExit, DRIVERS, 2))
        admission.requested(listOf(second))
        admission.observe(1, afterExit, emptySet())
        assertEquals(emptyList<DirectorPitVisit>(), admission.available(afterExit, DRIVERS, 2))
    }

    @Test fun anInterruptedBatchDoesNotReopenAPreviouslyCoveredOnboard() {
        val admission = DirectorPitAdmission()
        val active = DirectorPitFrame(listOf(first, second), emptyMap())
        admission.observe(1, active, emptySet())
        admission.requested(admission.available(active, DRIVERS, 2))
        admission.viewerTookOver(1, second)
        val afterExit = DirectorPitFrame(listOf(second), mapOf("4" to 4_000L))
        admission.observe(1, afterExit, emptySet())
        assertEquals(emptyList<DirectorPitVisit>(), admission.available(afterExit, DRIVERS, 2))
    }

    @Test fun interruptedSecondCameraRetriesWhileTheFirstOneRemainsCovered() {
        val admission = DirectorPitAdmission()
        val active = DirectorPitFrame(listOf(first, second), emptyMap())
        admission.observe(1, active, emptySet())
        admission.requested(listOf(first, second))
        assertTrue(admission.presented(1, first))
        assertEquals(emptyList<DirectorPitVisit>(), admission.settleUnpresented(1, setOf(second), 4_100, 1_500))
        assertEquals(listOf(second), admission.settleUnpresented(1, emptySet(), 4_200, 1_500))
        assertEquals(listOf(second), admission.available(active, DRIVERS, 2, 4_200))
        admission.requested(listOf(second))
        assertEquals(listOf(second), admission.settleUnpresented(1, emptySet(), 4_200, 1_500))
        assertEquals(emptyList<DirectorPitVisit>(), admission.available(active, DRIVERS, 2, 5_699))
        assertEquals(listOf(second), admission.available(active, DRIVERS, 2, 5_700))
        admission.viewerTookOver(1, second)
        assertEquals(emptyList<DirectorPitVisit>(), admission.available(active, DRIVERS, 2, 6_000))
        admission.observe(2, active, emptySet())
        assertFalse(admission.presented(1, first))
        assertEquals(listOf(first, second), admission.available(active, DRIVERS, 2, 6_001))
    }

    @Test fun controlsCanDeferTheCutWithoutCancelingAnActivePitPreparation() {
        var controlsVisible = false
        var inPit = true
        val admission = DirectorCameraAdmission(
            authorized = { true },
            wanted = { inPit && !controlsVisible },
            preArmReason = { if (inPit) "VIEWER_CONTROLS_ACTIVE" else "PIT_VISIT_ENDED" },
            preparingWanted = { inPit }
        )
        assertTrue(admission.canStart())
        controlsVisible = true
        admission.requirePreparationCurrent(armed = false)
        assertFalse(admission.canStart())
        assertEquals("VIEWER_CONTROLS_ACTIVE",
            runCatching { admission.requireCurrent(armed = false) }.exceptionOrNull()?.message)
        controlsVisible = false
        admission.requireCurrent(armed = false)
        inPit = false
        assertEquals("PIT_VISIT_ENDED",
            runCatching { admission.requirePreparationCurrent(armed = false) }.exceptionOrNull()?.message)
        admission.requireCurrent(armed = true)
    }

    private fun history(enter: Long, exit: Long): DriverLaps {
        fun atPit(inPit: Boolean) = DriverLaps.Snapshot(1, emptyList(), emptyList(), null, null, inPit, null, null)
        return DriverLaps(longArrayOf(1_000, enter, exit), listOf(atPit(false), atPit(true), atPit(false)), LongArray(0))
    }

    private companion object {
        val DRIVERS = setOf("4", "16")
    }
}
