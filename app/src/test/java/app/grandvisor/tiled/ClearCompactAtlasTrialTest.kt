package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ClearCompactAtlasTrialTest {
    private val keys = listOf(
        ClearCompactAtlasTrial.SourceKey("main","a".repeat(64),"1",960,540,1000),
        ClearCompactAtlasTrial.SourceKey("driver","b".repeat(64),"2",960,540,1000))
    @Test fun exactOrderedBaselineCannotBeReusedForAnotherRenditionClockOrGeometry() {
        val baseline = ClearCompactAtlasTrial.Baseline(keys,1920,1088,50.0,1.5f,"codec")
        assertTrue(baseline.matches(keys,1920,1088,50.0))
        assertFalse(baseline.matches(keys.reversed(),1920,1088,50.0))
        assertFalse(baseline.matches(keys.map { it.copy(bitrate=2000) },1920,1088,50.0))
        assertFalse(baseline.matches(keys,960,1088,50.0))
        assertFalse(baseline.matches(keys,1920,1088,49.0))
        assertFalse(baseline.matches(null,1920,1088,50.0))
        assertFalse(baseline.copy(speed=Float.NaN).matches(keys,1920,1088,50.0))
    }

    @Test fun actualCodecMustMatchExactClearParameterSetsAndRetireWithSession() {
        val id = 991_001L
        val proof = ClearCompactAtlasTrial.CodecProof("codec","a".repeat(64))
        try {
            ClearCompactAtlasTrial.register(id,proof)
            assertEquals(proof,ClearCompactAtlasTrial.expected(id))
            assertNull(ClearCompactAtlasTrial.expected(id+1))
            assertTrue(ClearCompactAtlasTrial.accepts(proof,"codec",true,false,true,proof.parameterSets))
            assertFalse(ClearCompactAtlasTrial.accepts(proof,"other",true,false,true,proof.parameterSets))
            assertFalse(ClearCompactAtlasTrial.accepts(proof,"codec",false,false,true,proof.parameterSets))
            assertFalse(ClearCompactAtlasTrial.accepts(proof,"codec",true,true,true,proof.parameterSets))
            assertFalse(ClearCompactAtlasTrial.accepts(proof,"codec",true,false,false,proof.parameterSets))
            assertFalse(ClearCompactAtlasTrial.accepts(proof,"codec",true,false,true,null))
            assertFalse(ClearCompactAtlasTrial.isConfigured(id))
            ClearCompactAtlasTrial.configured(id,proof.copy(codec="other"))
            assertFalse(ClearCompactAtlasTrial.isConfigured(id))
            ClearCompactAtlasTrial.configured(id,proof)
            assertTrue(ClearCompactAtlasTrial.isConfigured(id))
        } finally { ClearCompactAtlasTrial.retire(id) }
        assertNull(ClearCompactAtlasTrial.expected(id))
        ClearCompactAtlasTrial.configured(id,proof)
        assertFalse(ClearCompactAtlasTrial.isConfigured(id))
    }
}
