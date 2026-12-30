package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class A12ResourcesTest {
    private fun row(n:Long, lost:Int=0) = JSONObject().put("continuity","Observed").put("state","OBSERVED")
        .put("elapsedNs",n*1000000).put("attemptCpuMs",n).put("attemptWallNs",n*2000000).put("pssKb",12400)
        .put("report",JSONObject().put("uiWindow",JSONObject().put("frames",10).put("overDeadline",1)
            .put("p95Ms",15).put("stalls100Ms",0).put("lostReports",lost)))

    @Test fun percentilesCompareOnlyCompleteDisplayEvidence() {
        val base = A12Resources()
        val variant = A12Resources()
        for (n in 1L..100L) {
            base.add(row(n+10),true)
            variant.add(row(n),true)
        }
        val result = variant.report()
        assertEquals(95,result.getJSONObject("attemptCpuMs").getInt("p95"))
        assertEquals(1000,result.getInt("frames"))
        assertEquals(-10,variant.compare(base).getInt("attemptCpuMsP95Delta"))
        variant.add(row(30,1),true)
        assertEquals("INCOMPLETE",variant.compare(base).getString("status"))
        variant.add(row(1),false)
        assertEquals(2,variant.report().getInt("unmeasured"))
    }

    @Test fun overflowNeverReportsBiasedPrefix() {
        val resources=A12Resources()
        repeat(513) { resources.add(row(10),true) }
        assertTrue(resources.report().getBoolean("overflow"))
        assertFalse(resources.report().has("motionNs"))
    }
}
