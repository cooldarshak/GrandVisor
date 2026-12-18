package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class PlanSIndependentPartsTest {
    private val a = PlanSIndependentParts.Part(0, 500_000, true, false, false, true, true)
    private val b = a.copy(startUs = 500_000)
    @Test fun exactCoverageAcrossAllFeeds() {
        assertEquals(listOf(PlanSIndependentParts.Unit(0,500_000),
            PlanSIndependentParts.Unit(500_000,500_000)),
            PlanSIndependentParts.plan(0,1_000_000,listOf(listOf(a,b),listOf(a,b))))
    }
    @Test fun incompleteOrUntrustedMetadataNeverSelectsParts() {
        for (bad in listOf(b.copy(startUs=500_001), b.copy(durationUs=499_999),
            b.copy(independent=false), b.copy(preload=true), b.copy(gap=true),
            b.copy(clearWithMap=false), b.copy(distinctExtent=false))) {
            assertNull(PlanSIndependentParts.plan(0,1_000_000,listOf(listOf(a,b),listOf(a,bad))))
        }
        assertNull(PlanSIndependentParts.plan(0,1_000_000,listOf(listOf(a,b),listOf(a))))
        assertNull(PlanSIndependentParts.plan(0,1_000_000,listOf(emptyList(),emptyList())))
        assertNull(PlanSIndependentParts.plan(Long.MAX_VALUE,1,listOf(listOf(a,b),listOf(a,b))))
    }
}
