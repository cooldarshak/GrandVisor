package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanVMobileObservationTest {
    @Test fun decoderCountsAndWallTimeCannotQualifyPhysicalMotionOrActiveTime() {
        val boundary=JSONObject().put("route","DIRECT_REPLAY").put("localWidth",1920).put("localHeight",1080)
        val row=JSONObject().put("feeds",1).put("map",false).put("tower",false).put("durationMs",600_000)
            .put("playbackSpeed",1.5).put("renderedBuffers",45000).put("start",boundary).put("end",boundary)
        val evidence=PlanVMobileObservation.fromWindow(row,42)
        assertTrue(evidence.getBoolean("directOffOffCandidate"))
        assertEquals("PHYSICAL_EVIDENCE_UNKNOWN",evidence.getString("qualification"))
        assertTrue(evidence.isNull("activeMs"));assertTrue(evidence.isNull("visibleDrops"))
        assertEquals("PHYSICAL_EVIDENCE_UNKNOWN",PlanVMobileResilience.compare(evidence,evidence).getString("verdict"))
        row.remove("tower")
        assertFalse(PlanVMobileObservation.fromWindow(row,42).getBoolean("directOffOffCandidate"))
    }
}
