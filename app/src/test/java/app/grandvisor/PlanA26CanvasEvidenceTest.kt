package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanA26CanvasEvidenceTest {
    private fun row(n: Int, width: Int, frames: Long) = JSONObject()
        .put("codedWidth",width).put("codedHeight",1088).put("displayWidth",width).put("displayHeight",1080)
        .put("outputWidth",width).put("outputHeight",1080).put("localWidth",width).put("localHeight",1080)
        .put("adaptiveArchive",true).put("decodedAtlasSourceCount",n)
        .put("playing",true).put("buffering",false).put("submittedAtlasFrames",frames)
        .put("installedAtlasCodecFormatId","grid-$frames").put("decoderReuseFormat","grid-$frames").put("decoderReuse",2)

    @Test fun verifiesPerFeedRenditionsAndNotJustCanvasSize() {
        fun input(vararg heights:Int)=JSONObject().put("activeSourceHeights",org.json.JSONArray(heights.toList()))
        assertTrue(PlanA26CanvasEvidence.exactMainAndCamera(input(1080,540),2))
        assertTrue(PlanA26CanvasEvidence.exactMainAndCamera(input(1080),1))
        assertFalse(PlanA26CanvasEvidence.exactMainAndCamera(input(540,1080),2))
        assertFalse(PlanA26CanvasEvidence.exactMainAndCamera(input(1080,540),1))
    }

    @Test fun requiresRealResizeAndRetainedDecoder() {
        val pair = row(2,2880,10)
        val single = row(1,1920,11)
        assertTrue(PlanA26CanvasEvidence.matches(pair,single,1))
        assertTrue(PlanA26CanvasEvidence.matches(single,row(2,2880,12),2))
        assertFalse(PlanA26CanvasEvidence.matches(pair,row(1,2880,11),1))
        for ((key, value) in listOf("outputWidth" to 2880,"decoderReuse" to 0,"submittedAtlasFrames" to 10,
                "reservedAtlasSlots" to 2,"decodedAtlasSourceCount" to 2,"buffering" to true,"decoderReuseFormat" to "old")) {
            assertFalse(key, PlanA26CanvasEvidence.matches(pair,row(1,1920,11).put(key,value),1))
        }
    }
}
