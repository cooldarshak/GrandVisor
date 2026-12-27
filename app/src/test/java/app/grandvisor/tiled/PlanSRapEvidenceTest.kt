package app.grandvisor.tiled

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class PlanSRapEvidenceTest {
    @Test fun prefixEvidenceRequiresExactAbsoluteClockAndBoundedByteExtents() {
        val a = PlanSRapEvidence.Source(1000,10000,1,1,listOf(
            PlanSRapEvidence.Candidate(0,10000,10000,100,501)),1000)
        val b = PlanSRapEvidence.Source(90000,900000,1,1,listOf(
            PlanSRapEvidence.Candidate(0,900000,900000,100,400)),1000)
        assertEquals(listOf(51),PlanSRapEvidence.alignedPrefixEvidence(listOf(a,b)))
        assertTrue(PlanSRapEvidence.alignedPrefixEvidence(listOf(a,b.copy(
            idrs=b.idrs.map{it.copy(dts=900001)}))).isEmpty())
        assertTrue(PlanSRapEvidence.alignedPrefixEvidence(listOf(a,b.copy(
            idrs=b.idrs.map{it.copy(byteEnd=1001)}))).isEmpty())
        assertTrue(PlanSRapEvidence.alignedPrefixEvidence(listOf(a,b.copy(sourceBytes=-1))).isEmpty())
    }

    @Test fun advertisedPartAdmissionRequiresAbsoluteClock() {
        val a = PlanSRapEvidence.Source(1000,10000,1,1,listOf(
            PlanSRapEvidence.Candidate(0,10000,10020)))
        val b = PlanSRapEvidence.Source(90000,900000,1,1,listOf(
            PlanSRapEvidence.Candidate(0,900000,901800)))
        assertTrue(PlanSRapEvidence.hasAlignedInitialIdr(listOf(a,b)))
        val shifted = b.copy(baseDts=900001,idrs=b.idrs.map { it.copy(dts=it.dts+1,pts=it.pts+1) })
        assertTrue(!PlanSRapEvidence.hasAlignedInitialIdr(listOf(a,shifted)))
        assertTrue(!PlanSRapEvidence.hasAlignedInitialIdr(listOf(a,b.copy(
            idrs=b.idrs.map { it.copy(index=1) }))))
        assertTrue(!PlanSRapEvidence.hasAlignedInitialIdr(emptyList()))
    }

    @Test fun exactRationalAlignmentRequiresDtsPtsAndIndex() {
        val a = PlanSRapEvidence.Source(1000, 10000, 2, 2, listOf(
            PlanSRapEvidence.Candidate(0,10000,10000), PlanSRapEvidence.Candidate(50,11000,11000)))
        val b = PlanSRapEvidence.Source(90000, 900000, 2, 2, listOf(
            PlanSRapEvidence.Candidate(0,900000,900000), PlanSRapEvidence.Candidate(50,990000,990000)))
        assertTrue(PlanSRapEvidence.describe(listOf(a,b)).contains("alignedInternalIdrCandidates=1 "))
        val shifted = b.copy(idrs = b.idrs.map { if (it.index == 50) it.copy(pts = it.pts + 1) else it })
        assertTrue(PlanSRapEvidence.describe(listOf(a,shifted)).contains("alignedInternalIdrCandidates=0 "))
        assertTrue(PlanSRapEvidence.describe(listOf(a,b.copy(inspected=1))).contains("sampleCapped=true "))
    }

    @Test fun reportsOnlyAlignedIndependentIndexesWithVerifiedExtents() {
        val a = PlanSRapEvidence.Source(50_000, 0, 3, 3,
            listOf(0, 96, 192).map { PlanSRapEvidence.Candidate(it, it*1000L, it*1000L, it, it+1) }, 288)
        val b = a.copy(idrs=a.idrs.map { if (it.index == 96) it.copy(pts=it.pts+1) else it })
        assertTrue(PlanSRapEvidence.describe(listOf(a,a)).contains("absoluteAlignedIdrIndexes=0,96,192 "))
        assertTrue(PlanSRapEvidence.describe(listOf(a,b)).contains("absoluteAlignedIdrIndexes=0,192 "))
        assertTrue(PlanSRapEvidence.describe(listOf(a,b.copy(sourceBytes=-1))).contains("absoluteAlignedIdrIndexes=- "))
    }
}
