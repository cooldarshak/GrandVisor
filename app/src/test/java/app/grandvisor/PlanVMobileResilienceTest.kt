package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanVMobileResilienceTest {
    private fun window()=JSONObject().put("qualification","QUALIFIED_PHYSICAL").put("activeMs",600_000)
        .put("width",1920).put("height",1080).put("speed",1.5).put("sourceIdentity","marked")
        .put("networkFixture","bounded-stall-1").put("route","DIRECT").put("rendition","1080p")
        .put("stallInjection","BOUNDED_INJECTED").put("retryObservation","OBSERVED")
        .put("audio","a").put("captions","off").put("thermal","1").put("display","60")
        .put("rebufferCount",0).put("rebufferMs",0).put("longestFreezeMs",20).put("tailLoadMs",100).put("visibleDrops",0)
    @Test fun requiresMatchedQualifiedActiveEvidenceAndRejectsRegression(){
        val a=window();val b=window()
        assertEquals("NONREGRESSION_OBSERVED",PlanVMobileResilience.compare(a,b).getString("verdict"))
        b.put("tailLoadMs",101)
        assertEquals("REGRESSION_OBSERVED",PlanVMobileResilience.compare(a,b).getString("verdict"))
        b.put("tailLoadMs",100).remove("networkFixture")
        assertEquals("UNMATCHED_OR_UNKNOWN_CONDITIONS",PlanVMobileResilience.compare(a,b).getString("verdict"))
        b.put("networkFixture","bounded-stall-1").put("activeMs",599_999)
        assertEquals("ACTIVE_WINDOW_TOO_SHORT",PlanVMobileResilience.compare(a,b).getString("verdict"))
        b.put("activeMs",600_000).put("qualification","INTERNAL_ONLY")
        assertEquals("PHYSICAL_EVIDENCE_UNKNOWN",PlanVMobileResilience.compare(a,b).getString("verdict"))
    }
}
