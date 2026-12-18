package app.grandvisor

import org.json.JSONObject

/** An honest projection of an existing endurance window. Boundary snapshots and
 * sampled decoder counters are not an active-time or visible-motion witness. */
internal object PlanVMobileObservation {
    fun fromWindow(row:JSONObject, contentId:Long?):JSONObject {
        val start=row.optJSONObject("start")
        val end=row.optJSONObject("end")
        val result=JSONObject().put("scope","EXISTING_ENDURANCE_WINDOW_INTERNAL_OBSERVATIONS")
            .put("qualification","PHYSICAL_EVIDENCE_UNKNOWN")
            .put("contentId",contentId ?: JSONObject.NULL)
            .put("requestedQuality",if(row.has("requestedQuality") && !row.isNull("requestedQuality")) row.get("requestedQuality") else JSONObject.NULL)
            .put("observedWallMs",row.optLong("durationMs",-1).takeIf{it>=0} ?: JSONObject.NULL)
            .put("activeMs",JSONObject.NULL)
            .put("speed",row.optDouble("playbackSpeed",Double.NaN).takeIf{it.isFinite()} ?: JSONObject.NULL)
            .put("boundaryRouteStart",start?.optString("route") ?: JSONObject.NULL)
            .put("boundaryRouteEnd",end?.optString("route") ?: JSONObject.NULL)
            .put("boundaryWidthStart",start?.optInt("localWidth",-1)?.takeIf{it>0} ?: JSONObject.NULL)
            .put("boundaryHeightStart",start?.optInt("localHeight",-1)?.takeIf{it>0} ?: JSONObject.NULL)
            .put("boundaryWidthEnd",end?.optInt("localWidth",-1)?.takeIf{it>0} ?: JSONObject.NULL)
            .put("boundaryHeightEnd",end?.optInt("localHeight",-1)?.takeIf{it>0} ?: JSONObject.NULL)
            .put("boundaryRenditionsStart",start?.optJSONObject("sourceRenditions") ?: JSONObject.NULL)
            .put("boundaryRenditionsEnd",end?.optJSONObject("sourceRenditions") ?: JSONObject.NULL)
            .put("renderedDecoderBuffers",row.optLong("renderedBuffers",-1).takeIf{it>=0} ?: JSONObject.NULL)
            .put("physicalPresentation","UNKNOWN")
            .put("visibleDrops",JSONObject.NULL).put("longestFreezeMs",JSONObject.NULL)
            .put("stallInjection","UNKNOWN").put("retryObservation","UNKNOWN")
            .put("tailLoadMs",JSONObject.NULL).put("rebufferCount",JSONObject.NULL).put("rebufferMs",JSONObject.NULL)
            .put("selectedAudioIdentity","UNKNOWN").put("selectedCaptionIdentity","UNKNOWN")
            .put("networkFixture","UNKNOWN").put("exactSourceIdentity","UNKNOWN")
        return result.put("directOffOffCandidate",row.optInt("feeds",-1)==1 && !row.optBoolean("map",true) &&
            !row.optBoolean("tower",true) && start?.optString("route")=="DIRECT_REPLAY" && end?.optString("route")=="DIRECT_REPLAY")
    }
}
