package app.grandvisor.tiled
import org.junit.Assert.*
import org.junit.Test
class PlanSPartCapabilityAccumulatorTest {
    @Test fun onlyDeclaredIndependentNonGapNonPreloadMappedPartsAreCandidates() {
        val a=PlanSPartCapabilityAccumulator()
        assertTrue(a.diagnosticFields().contains("NO_PARTS_OBSERVED_IN_SAMPLE"))
        a.observe(true,true,false,100,true,false,false)
        a.observe(true,false,true,100,true,false,false)
        a.observe(true,false,false,100,false,false,false)
        a.observe(false,false,false,100,true,false,false)
        a.observe(true,false,false,0,true,false,false)
        assertTrue(a.diagnosticFields().contains("declaredCandidates=0"))
        a.observe(true,false,false,200,true,true,true)
        assertTrue(a.diagnosticFields().contains("declaredCandidates=1"))
        assertTrue(a.diagnosticFields().contains("minCandidateUs=200"))
        assertTrue(a.diagnosticFields().contains("DECLARED_CANDIDATES_NOT_VERIFIED"))
    }
}
