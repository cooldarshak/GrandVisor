package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test

class PlanSProgrammeEvidenceTest {
    private val correct = PlanSProgrammeEvidence.Input(false,true,true,1,true,true,1,true)
    @Test fun verifiesExactProgrammeAndCaptionOwnership() {
        assertEquals(PlanSProgrammeEvidence.Verdict.PASS,PlanSProgrammeEvidence.check(correct).combined)
        assertEquals(PlanSProgrammeEvidence.Verdict.FAIL,
            PlanSProgrammeEvidence.check(correct.copy(audioOwnerMatches=false)).combined)
        assertEquals(PlanSProgrammeEvidence.Verdict.FAIL,
            PlanSProgrammeEvidence.check(correct.copy(captionOwnerMatches=false)).combined)
    }
    @Test fun distinguishesNotSelectedNotOfferedAndDisabled() {
        assertEquals(PlanSProgrammeEvidence.Verdict.UNVERIFIED,
            PlanSProgrammeEvidence.check(correct.copy(captionSelected=0,captionOwnerMatches=null)).combined)
        assertEquals(PlanSProgrammeEvidence.Verdict.INAPPLICABLE,
            PlanSProgrammeEvidence.check(correct.copy(captionOffered=false,captionSelected=0,captionOwnerMatches=null)).captions)
        assertEquals(PlanSProgrammeEvidence.Verdict.FAIL,
            PlanSProgrammeEvidence.check(correct.copy(captionsRequested=false)).combined)
        assertEquals(PlanSProgrammeEvidence.Verdict.FAIL,
            PlanSProgrammeEvidence.check(correct.copy(audioSelected=2)).combined)
    }
}
