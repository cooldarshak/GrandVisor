package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PlanVPickerComparisonTest {
    @Test fun directPairRequiresAnExactConsumedTimelineAndMatchedVideo() {
        fun direct(callback: Int) = JSONObject().put("result", "DIRECT_OUTPUT_OBSERVED")
            .put("positionAtApplyMs", 100_000).put("incumbentSize", "1920x1080").put("targetSize", "1280x720")
            .put("firstDirectCodecCallbackMs", callback)
        val control = direct(400)
        val warmed = direct(330)
        assertEquals("SOURCE_PRELOAD_NOT_CONSUMED", PlanVPickerComparison.directPair(control, warmed).getString("result"))
        warmed.put("sourcePreload", JSONObject().put("preparedAtApply", true).put("consumed", true))
        val matched = PlanVPickerComparison.directPair(control, warmed)
        assertEquals("MATCHED_CODEC_CALLBACK_ONLY", matched.getString("result"))
        assertEquals(-70.0, matched.getDouble("candidateMinusControlCallbackMs"), 0.0)
        warmed.put("targetSize", "1920x1080")
        assertEquals("TIMELINE_OR_RENDITION_MISMATCH", PlanVPickerComparison.directPair(control, warmed).getString("result"))
        warmed.put("targetSize", "1280x720").put("positionAtApplyMs", 101_000)
        assertEquals("TIMELINE_OR_RENDITION_MISMATCH", PlanVPickerComparison.directPair(control, warmed).getString("result"))
    }

    @Test fun onlyExactPromotedGroupPublicationGetsNativeCredit() {
        val trace=SelectionPresentationTrace(1,42,System.nanoTime(),setOf("selected"),null)
        val input=PlanVPickerComparison.Input(250,true)
        trace.recordWarmedMetadataConsumption(9,1,1,1,10,true)
        fun proof():String {
            val row=trace.report("screen")
            return PlanVPickerComparison.fragmentProof(input,true,row.optJSONObject("warmedMetadataConsumption"),
                row.optJSONObject("verifiedPickerOutput"))
        }
        val proof = app.grandvisor.tiled.PickerReadProof(1,trace.startNs,10,9,11,0,3,1,128,512,true)
        trace.recordPickerPublication(proof,"other")
        assertEquals("TRANSFER_WITHOUT_PUBLICATION",proof())
        val reader = requireNotNull(proof.open(1,trace.startNs,trace.startNs+1))
        trace.recordPickerDelivery(requireNotNull(reader.complete(512,1,trace.startNs+2)))
        trace.recordPickerPublication(proof,"selected")
        val report = trace.report("MOVING_REQUESTED_ATLAS")
        val read = report.getJSONObject("pickerDelivery")
        assertEquals(report.getJSONObject("verifiedPickerOutput").getLong("publication"),read.getLong("publication"))
        assertEquals(512,read.getInt("readBytes"))
        assertEquals(128,read.getInt("bytes"))
        assertEquals("VERIFIED_NATIVE_GROUP",proof())
        trace.recordWarmedMetadataConsumption(9,1,1,1,11,true)
        assertEquals("MISMATCHED_PICKER_OUTPUT",proof())
        trace.recordWarmedMetadataConsumption(12,1,1,1,10,true)
        assertEquals("MISMATCHED_PICKER_OUTPUT",proof())
    }

    @Test fun onlyExactPromotedReceiptProvesWarmSelectionConsumption(){
        val warm=PlanVPickerComparison.Input(0,true)
        val exact=JSONObject().put("scope","EXACT_PROMOTED_PICKER_RECEIPT")
            .put("cacheEpoch",2).put("playlists",1).put("initializations",0)
        assertEquals("EXACT_PROMOTED_PICKER_RECEIPT_USED",
            PlanVPickerComparison.warmUseProof(warm,true,exact,1,0))
        assertEquals("UNSCOPED_CACHE_COUNTERS_ONLY_NOT_CONSUMPTION_PROOF",
            PlanVPickerComparison.warmUseProof(warm,true,null,1,0))
        assertEquals("NO_VERIFIED_WARM_HIT",
            PlanVPickerComparison.warmUseProof(warm,false,exact,0,0))
    }

    @Test fun coldAndExplicitInvalidationHaveSeparateReceipts(){
        assertEquals("CONTROL_NO_SPECULATIVE_PICKER_WARMUP",
            PlanVPickerComparison.warmUseProof(PlanVPickerComparison.Input(0,false),false,null,0,0))
        assertEquals("GLOBAL_DISCARD_COUNTER_ONLY_NOT_SOURCE_PROOF",
            PlanVPickerComparison.warmUseProof(PlanVPickerComparison.Input(2500,true,true),false,null,0,1))
        assertEquals("EXPLICIT_INVALIDATION_NO_MATCHED_DISCARD_EVIDENCE",
            PlanVPickerComparison.warmUseProof(PlanVPickerComparison.Input(2500,true,true),false,null,0,0))
    }
}
