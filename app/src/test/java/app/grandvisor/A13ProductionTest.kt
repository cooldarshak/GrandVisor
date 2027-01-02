package app.grandvisor

import app.grandvisor.CameraCoordinator.Candidate
import org.junit.Assert.*
import org.junit.Test

class A13ProductionTest {
    @Test fun normalPlaybackDoesNotNeedLoggingAndBaselineStaysIsolated() {
        val prod = setOf(Candidate.REUSE,Candidate.ENTRY,Candidate.QUEUE,Candidate.ACQUISITION)
        assertEquals(prod,Candidate.values().filter { CameraCoordinator.permitted(null,it) }.toSet())
        assertTrue(CameraCoordinator.acquisition(10L))
        val control=CameraCoordinator.select(Candidate.BASELINE,10L) { true }
        try {
            assertFalse(CameraCoordinator.permitted(null,Candidate.REUSE))
            assertFalse(CameraCoordinator.permitted(null,Candidate.ENTRY))
        } finally { CameraCoordinator.rollback(control) }
        assertTrue(CameraCoordinator.permitted(null,Candidate.REUSE))
    }
}
