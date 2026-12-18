package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanVTransportSealedAttemptTest {
    private val name="plan-v-transport-7-0.json"
    private fun before()=JSONObject().put("fingerprint","f").put("run",7).put("seed",19).put("salt","s").put("anchor",10)
        .put("cursor",0).put("summaries",JSONArray())
    private fun envelope(before:JSONObject):JSONObject {
        val summary=JSONObject().put("result","OBSERVED")
        val after=JSONObject(before.toString()).put("cursor",1).put("allAttempted",true)
            .put("pendingExport",name).put("pendingExportIndex",0)
        after.getJSONArray("summaries").put(summary)
        val record=JSONObject().put("run",7).put("seed",19).put("inputsDigest","f")
            .put("attempt",JSONObject().put("summary",summary))
        return JSONObject().put("kind","MEDIA_TRANSPORT_SEALED_ATTEMPT").put("run",7).put("index",0)
            .put("fingerprint","f").put("advance",true).put("checkpointAfter",after).put("record",record)
    }
    @Test fun sealedBeforeCursorCommitRecoversWithoutReplay(){
        val original=before();val sealed=envelope(original)
        val recovered=PlanVTransportSealedAttempt.recover(original,sealed,name)
        assertEquals(1,recovered.getInt("cursor"))
        assertEquals(1,recovered.getJSONArray("summaries").length())
        assertEquals(name,recovered.getString("pendingExport"))
        assertEquals(recovered.toString(),PlanVTransportSealedAttempt.recover(recovered,sealed,name).toString())
        recovered.remove("pendingExport");recovered.remove("pendingExportIndex")
        assertTrue(PlanVTransportSealedAttempt.alreadyDelivered(recovered,sealed,name))
    }
    @Test fun mismatchedRunFingerprintOrSummaryFailsClosed(){
        val original=before();val sealed=envelope(original)
        assertThrows(IllegalStateException::class.java) { PlanVTransportSealedAttempt.recover(before().put("run",8),sealed,name) }
        assertThrows(IllegalStateException::class.java) { PlanVTransportSealedAttempt.recover(before().put("fingerprint","other"),sealed,name) }
        sealed.getJSONObject("record").getJSONObject("attempt").put("summary",JSONObject().put("result","CHANGED"))
        assertThrows(IllegalStateException::class.java) { PlanVTransportSealedAttempt.recover(original,sealed,name) }
    }
}
