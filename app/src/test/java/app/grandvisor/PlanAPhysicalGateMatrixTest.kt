package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanAPhysicalGateMatrixTest {
    private fun status(receipts:JSONArray):String = PlanAPhysicalGateMatrix.report(receipts).getJSONArray("cases").getJSONObject(0).getString("status")
    private fun receipt()=JSONObject().put("case","PHONE_MARKED_1_4_8_4_1").put("result","PASS")
        .put("witness","EXTERNAL_MARKED_CAPTURE").put("buildIdentity","build").put("deviceIdentity","phone")
        .put("actionIdentity","action").put("ownerIdentity","owner").put("sourceIdentity","source")
        .put("ptsEvidence","pts").put("geometryEvidence","geometry")
        .put("pictureIdentityEvidence","marked frame").put("captureEvidence","capture receipt")
    @Test fun inventoryIncludesDirectedAndDeviceNetworkResourceCells(){
        val report=PlanAPhysicalGateMatrix.report()
        assertEquals(56,report.getInt("directedTransitionCases"))
        assertEquals(48,report.getInt("resourceCells"))
        val cases=report.getJSONArray("cases")
        val ids=(0 until cases.length()).map{cases.getJSONObject(it).getString("case")}
        assertEquals(ids.size,ids.distinct().size)
        assertTrue(ids.contains("TRANSITION_5_TO_1"))
        assertTrue(ids.contains("RESOURCE_TV_WIFI_8_BOTH"))
    }
    @Test fun physicalReceiptNeedsIndependentWitnessAndCompleteIdentity(){
        val receipt=receipt()
        assertEquals("UNKNOWN",status(JSONArray()))
        assertEquals("EVIDENCE_RECORDED_REVIEW_REQUIRED",status(JSONArray().put(receipt)))
        receipt.put("witness","DECODER_CALLBACK")
        assertEquals("UNKNOWN",status(JSONArray().put(receipt)))
        receipt.put("witness","EXTERNAL_MARKED_CAPTURE").remove("ptsEvidence")
        assertEquals("UNKNOWN",status(JSONArray().put(receipt)))
    }
    @Test fun failedOrDuplicateReceiptsCannotBecomePass(){
        assertEquals("FAIL",status(JSONArray().put(receipt()).put(receipt().put("result","FAIL"))))
        assertEquals("CONFLICTING_OR_DUPLICATE_RECEIPTS",status(JSONArray().put(receipt()).put(receipt())))
    }
}
