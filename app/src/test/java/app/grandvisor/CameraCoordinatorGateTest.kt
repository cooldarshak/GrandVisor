package app.grandvisor

import app.grandvisor.CameraCoordinator.Candidate
import org.junit.Assert.*
import org.junit.Test

class CameraCoordinatorGateTest {
    @Test fun reconnectDoesNotReviveAHandedOffCandidate() {
        val gate=CameraCoordinator.Gate()
        var sameOutput=true
        val generation=gate.select(Candidate.QUEUE,7) { sameOutput }
        assertEquals(generation to Candidate.QUEUE,gate.resolve(7,true))
        sameOutput=false
        assertNull(gate.resolve(7,true))
        sameOutput=true
        assertNull(gate.resolve(7,true))
        assertFalse(gate.owns(generation))
    }

    @Test fun missingReceiverEvidenceOrSessionChangeDisarmsOwner() {
        val gate=CameraCoordinator.Gate()
        val first=gate.select(Candidate.ADMISSION,8) { true }
        assertNull(gate.resolve(8,false))
        assertFalse(gate.owns(first))
        val next=gate.select(Candidate.REUSE,8) { true }
        assertNull(gate.resolve(9,true))
        assertFalse(gate.owns(next))
    }

    @Test fun acquisitionUsesActualOwnerPredicateBeforeLocalAtlasExists() {
        val gate=CameraCoordinator.Gate()
        var stillOwner=true
        val token=gate.select(Candidate.ACQUISITION,8) { stillOwner }
        assertEquals(token to Candidate.ACQUISITION,gate.resolve(8,false))
        stillOwner=false
        assertNull(gate.resolve(8,false))
        assertFalse(gate.owns(token))
    }

    @Test fun staleRollbackCannotCancelSuccessorEvenDuringOwnerCheck() {
        val gate=CameraCoordinator.Gate()
        var second=0L
        val first=gate.select(Candidate.PROGRESSIVE,10) {
            second=gate.select(Candidate.ENTRY,10) { true }
            true
        }
        assertNull(gate.resolve(10,true))
        gate.rollback(first)
        assertEquals(second to Candidate.ENTRY,gate.resolve(10,true))
        gate.rollback(second)
        assertNull(gate.resolve(10,true))
    }
}
