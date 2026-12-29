package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ProgressiveReuseGateTest {
    @Test fun fastCameraResponseCannotReplaceAnOfferedUnitOrAnIncompleteParent() {
        assertTrue(canIndexUnpublishedParent(0, false, 288, true, true))
        assertFalse(canIndexUnpublishedParent(1, false, 288, true, true))
        assertFalse(canIndexUnpublishedParent(0, true, 288, true, true))
        assertFalse(canIndexUnpublishedParent(0, false, 0, true, true))
        assertFalse(canIndexUnpublishedParent(0, false, 288, false, true))
        assertFalse(canIndexUnpublishedParent(0, false, 288, true, false))
    }

    @Test fun completeIndexedReuseDoesNotEarnNetworkOverlap() {
        assertEquals("INDEXED_PREFIX", indexedDeliveryLabel(true, true))
        assertEquals("INDEXED_COMPLETE", indexedDeliveryLabel(true, false))
        assertEquals("COMPLETE_DOWNLOAD", indexedDeliveryLabel(false, false))
        assertEquals("COMPLETE_DOWNLOAD", indexedDeliveryLabel(false, true))
    }

    @Test fun typedTimingReasonsRetainPermanentDeclinePolicy() {
        for (code in 9..14) assertTrue(permanentProgressiveDeliveryDecline(code))
        for (code in listOf(2,3,7,8)) assertTrue(permanentProgressiveDeliveryDecline(code))
        for (code in listOf(0,1,4,5,6,15)) assertFalse(permanentProgressiveDeliveryDecline(code))
    }

    @Test fun arenaPressureIsDistinctFromParentValidationAndNeverMarksTheStreamInvalid() {
        assertEquals("TIMING", progressiveAdoptionDecline(7))
        assertEquals("METADATA", progressiveAdoptionDecline(4))
        assertEquals("ARENA_SLOTS_PINNED", progressiveAdoptionDecline(18))
        assertEquals("ARENA_BYTE_LIMIT", progressiveAdoptionDecline(19))
        assertEquals("ARENA_HEADROOM", progressiveAdoptionDecline(17))
        assertEquals("ARENA_UNIT_SLOTS_PINNED", progressiveAdoptionDecline(21))
        assertEquals("ARENA_UNIT_BYTE_LIMIT", progressiveAdoptionDecline(22))
        assertEquals("ARENA_PARENT_HANDOFF_BYTE_LIMIT", progressiveAdoptionDecline(23))
        for (code in 16..23) assertFalse(permanentProgressiveDeliveryDecline(code))
    }

    @Test fun onlyUnqualifiedPermanentDeclineBeforeAnyLocalUnitRetiresOptionalWorker() {
        assertTrue(retireUnqualifiedProgressive(permanent = true, acceptedUnits = 0, previouslyQualified = false))
        for (permanent in listOf(false,true)) for (units in listOf(0,1,12)) for (prior in listOf(false,true)) {
            if (!permanent || units > 0 || prior)
                assertFalse(retireUnqualifiedProgressive(permanent,units,prior))
        }
    }

    @Test fun reservationDispositionTracksRetirementAndTransferExactly() {
        assertEquals("RELEASED_AFTER_RETIRE_CONFIRMATION",
            progressiveReservationDisposition(false,1024L,true))
        assertEquals("RETAINED_UNCONFIRMED",
            progressiveReservationDisposition(false,1024L,false))
        assertEquals("TRANSFERRED_TO_COMPLETED_RESULT",
            progressiveReservationDisposition(true,1024L,true))
        assertEquals("NO_CAPTURE_RESERVATION",
            progressiveReservationDisposition(false,0L,true))
    }

    @Test fun completedResultRetiresEveryOwnerAndDoesNotRepeatThrowingDisposer() {
        val init=byteArrayOf(1,2)
        val sourceInit=byteArrayOf(3,4)
        val sourceBuffer=byteArrayOf(5,6)
        val failure=AssertionError("fixture forecast close")
        var closeCalls=0
        val result=ProgressiveNetworkCapture.Result(1,2,3,30 to 1,
            NativeClearArchiveJob.Geometry(1920,1080,emptyList(),emptyList(),emptyList()),
            app.grandvisor.PlanRProduction.Trial(1,app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE),
            0,0,init,null,AutoCloseable{closeCalls++;throw failure},
            listOf(sourceInit),listOf(sourceBuffer))
        assertTrue(result.matchesSources(listOf(sourceInit.copyOf()),listOf(listOf(sourceBuffer))))
        assertSame(failure,assertThrows(AssertionError::class.java){result.close()})
        assertArrayEquals(byteArrayOf(0,0),init)
        assertArrayEquals(byteArrayOf(0,0),sourceInit)
        assertArrayEquals(byteArrayOf(5,6),sourceBuffer) // fetch owner alone wipes this
        assertFalse(result.matchesSources(listOf(sourceInit),listOf(listOf(sourceBuffer))))
        result.close()
        assertEquals(1,closeCalls)
    }

    @Test fun coldOwnerChangesFailuresAndPeriodicRechecks() {
        val gate = ProgressiveReuseGate(2)
        val owner = Any()
        assertFalse(gate.allows(owner,1,true))
        gate.compared(owner,1,true)
        assertFalse(gate.allows(owner,1,false))
        assertFalse(gate.allows(owner,2,true))
        assertFalse(gate.allows(Any(),1,true))
        repeat(2) { assertTrue(gate.allows(owner,1,true)); gate.direct() }
        assertFalse(gate.allows(owner,1,true))
        assertTrue(gate.previouslyQualified(owner,1)) // periodic independent comparison still needed
        gate.compared(owner,1,false)
        assertFalse(gate.allows(owner,1,true))
        gate.compared(owner,1,true)
        assertTrue(gate.allows(owner,1,true))
        gate.reset()
        assertFalse(gate.allows(owner,1,true))
    }
}
