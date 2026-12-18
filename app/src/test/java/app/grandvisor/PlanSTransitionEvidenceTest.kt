package app.grandvisor
import org.junit.Assert.*
import org.junit.Test
class PlanSTransitionEvidenceTest {
    @Test fun staleAndFutureCallbacksAreNeverNewEvidence() {
        assertNull(PlanSTransitionEvidence.codecLatency(100,200,99,true))
        assertNull(PlanSTransitionEvidence.codecLatency(100,200,201,true))
        assertNull(PlanSTransitionEvidence.codecLatency(100,200,150,false))
        assertEquals(50L,PlanSTransitionEvidence.codecLatency(100,200,150,true))
    }
    @Test fun staleArchivePeriodAndFormatCannotQualifyFirstFrame() {
        assertTrue(PlanSTransitionEvidence.archiveFrameMatches("archive-grid-2", "archive-grid-2", true))
        assertFalse(PlanSTransitionEvidence.archiveFrameMatches("archive-grid-2", "archive-grid-1", true))
        assertFalse(PlanSTransitionEvidence.archiveFrameMatches("archive-grid-2", null, true))
        assertFalse(PlanSTransitionEvidence.archiveFrameMatches("archive-grid-2", "archive-grid-2", false))
    }
    @Test fun seekPositionRequiresNewCallbackAndConsistentTimeline() {
        assertEquals("NO_NEW_CODEC_CALLBACK",PlanSTransitionEvidence.seekPositionStatus(1000,1000,null))
        assertEquals("POSITION_UNAVAILABLE",PlanSTransitionEvidence.seekPositionStatus(1000,-1,100))
        assertEquals("CODEC_EVENT_POSITION_OUTSIDE_WINDOW",PlanSTransitionEvidence.seekPositionStatus(1000,9000,100))
        assertEquals("CODEC_EVENT_POSITION_CONSISTENT_NOT_PRESENTATION",PlanSTransitionEvidence.seekPositionStatus(1000,1100,100))
    }

    @Test fun positionWindowUsesActualDispatchElapsedNotFixedTenSecondTolerance(){
        assertTrue(PlanSTransitionEvidence.positionMatches(1000,1200,0))
        assertFalse(PlanSTransitionEvidence.positionMatches(1000,1300,0))
        assertFalse(PlanSTransitionEvidence.positionMatches(1000,749,500))
        assertTrue(PlanSTransitionEvidence.positionMatches(1000,1550,300))
        assertFalse(PlanSTransitionEvidence.positionMatches(1000,10_000,300))
        assertFalse(PlanSTransitionEvidence.positionMatches(1000,1000,-1))
    }
}
