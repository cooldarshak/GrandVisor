package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Inventory and receipt validation only. A valid receipt is reviewable evidence,
 * not an automatic release decision or a substitute for a device run. */
internal object PlanAPhysicalGateMatrix {
    private val required = listOf(
        "PHONE_MARKED_1_4_8_4_1", "TV_MARKED_1_4_8_4_1",
        "PHONE_MARKED_5_1_HUD_ON", "TV_MARKED_5_1_HUD_ON",
        "PHONE_ORDINARY_PICKER_COLD", "PHONE_ORDINARY_PICKER_WARM", "TV_ORDINARY_PICKER_COLD", "TV_ORDINARY_PICKER_WARM",
        "PHONE_SEEK_CANCEL", "TV_SEEK_CANCEL", "PHONE_AUDIO_CAPTION_OWNERSHIP", "TV_AUDIO_CAPTION_OWNERSHIP",
        "TRANSPORT_FOUR_FEED_MOBILE", "RESOURCE_1_FEED", "RESOURCE_4_FEED", "RESOURCE_8_FEED",
        "DIRECT_1080P_1X_ENDURANCE", "DIRECT_1080P_1_5X_ENDURANCE",
        "TV_ENDURANCE", "LIVE", "CAST_RECEIVER", "LOCAL_RECEIVER", "BROWSER_RECEIVER", "PROTECTED_PARITY"
    )
    private val directed = (1..8).flatMap { from -> (1..8).filter { it!=from }.map { to -> "TRANSITION_${from}_TO_$to" } }
    private val resourceCells = listOf("PHONE","TV").flatMap { device ->
        listOf("WIFI","MOBILE").flatMap { network -> listOf(1,4,8).flatMap { feeds ->
            listOf("OFF","MAP","TOWER","BOTH").map { state -> "RESOURCE_${device}_${network}_${feeds}_$state" }
        } }
    }
    private val inventory=required+directed+resourceCells
    private val exactFields=listOf("buildIdentity","deviceIdentity","actionIdentity","ownerIdentity","sourceIdentity","ptsEvidence","geometryEvidence","pictureIdentityEvidence","captureEvidence")
    private val witnesses=setOf("EXTERNAL_MARKED_CAPTURE","EXACT_LAYER_FRAME_TIMELINE")

    fun report(receipts:JSONArray=JSONArray()):JSONObject {
        val rows=JSONArray()
        for(id in inventory) {
            val matches=(0 until receipts.length()).mapNotNull{receipts.optJSONObject(it)}.filter{it.optString("case")==id}
            val status=when {
                matches.isEmpty()->"UNKNOWN"
                matches.any{it.optString("result")=="FAIL"}->"FAIL"
                matches.size!=1 -> "CONFLICTING_OR_DUPLICATE_RECEIPTS"
                else -> {
                    val r=matches.single()
                    if(r.optString("result")!="PASS" || r.optString("witness") !in witnesses ||
                        exactFields.any{!r.has(it) || r.isNull(it) || r.optString(it).isBlank() || r.optString(it)=="UNKNOWN"}) "UNKNOWN"
                    else "EVIDENCE_RECORDED_REVIEW_REQUIRED"
                }
            }
            rows.put(JSONObject().put("case",id).put("status",status).put("receiptCount",matches.size))
        }
        return JSONObject().put("scope","PHYSICAL_EVIDENCE_INVENTORY_NOT_RELEASE_APPROVAL")
            .put("cases",rows).put("directedTransitionCases",directed.size).put("resourceCells",resourceCells.size)
            .put("physicalAcceptance","REQUIRES_REVIEW")
    }
}
