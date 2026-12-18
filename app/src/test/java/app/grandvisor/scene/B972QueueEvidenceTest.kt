package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class B972QueueEvidenceTest {
    @Test fun latchAndSubmitDifferenceIsNotClaimedToBeQueueDepth() {
        val fields = SceneBufferQueueEvidence.cadenceFields(100, 80, 2_000_000_000L, 60f, 50f)
        assertTrue(fields.contains("observedLatchMilliFps=50000"))
        assertTrue(fields.contains("observedSubmitMilliFps=40000"))
        assertTrue(fields.contains("observedLatchMinusSubmit=20"))
        assertTrue(fields.contains("latchMinusSubmitIsQueueDepth=false"))
        assertTrue(fields.contains("physicalPresentation=NOT_MEASURED"))
    }
}
