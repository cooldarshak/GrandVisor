package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Do not infer scanout or audible output from EGL and Media3 callbacks. */
internal object PlanA31Continuity {
    private val change = Regex("""A22_CONTINUITY_(\d+)_TO_(\d+)""")

    /** Keep provider-blocked comparisons open without recommending the same
     * replay again. Never change a comparison, a seal or a campaign gate. */
    fun recordRetryAdvice(report: JSONObject, comparisons: JSONArray): Boolean {
        val retry = JSONArray()
        val blocked = JSONArray()
        for (i in 0 until comparisons.length()) {
            val row = comparisons.optJSONObject(i) ?: continue
            if (row.optString("status") in setOf("MATCHED_SCREENING_ONLY","MATCHED_TRANSITION_SCREEN_ONLY")) continue
            val pair = row.optString("pair")
            if (pair == "A3_METADATA_PAYLOAD_4" &&
                row.optString("qualificationReason") == "PROVIDER_DID_NOT_OFFER_FRESH_CACHEABLE_METADATA" &&
                row.optBoolean("networkRouteStable") && row.optBoolean("artifactIdentityVerified")) {
                blocked.put(pair)
            } else retry.put(pair)
        }
        report.put("rerunRecommendedPairs",retry).put("requiresCacheableResponsePairs",blocked)
        return blocked.length() == 1 && retry.length() == 0
    }

    private fun retainedProof(w:JSONObject):Boolean {
        val gap=w.optLong("retainedSwitchGapUs",-1)
        val last=w.optLong("previousSwapUs",Long.MIN_VALUE)
        val anchor=w.optLong("preCommandSwapUs",Long.MAX_VALUE)
        val previous=w.optLong("previousPtsUs",-1)
        return w.optInt("previousSource",-1)>=0 && w.opt("previousTile") is Number &&
            anchor<=0 && anchor<=last && previous>=0 && previous<w.optLong("firstPtsUs",-1) &&
            w.opt("retainedPtsAdvanced")==true && gap in 1L..100_000L &&
            gap<=w.optLong("maxAdvancingGapUs",-1) &&
            w.optLong("firstSwapUs",-1)-last in (gap-1)..(gap+1)
    }

    fun review(arm: JSONObject, actions: JSONArray, planned: List<Int>, replacement: Boolean): JSONObject {
        val index = arm.getInt("index")
        val issues = JSONArray()
        val observed = mutableListOf<Int>()
        var replaced = false
        var restored = false
        var checked = 0
        var priorCount = 1
        fun issue(action: String, reason: String) {
            issues.put(JSONObject().put("action",action).put("reason",reason))
        }
        for (i in arm.getInt("actionStart") until actions.length()) {
            val row = actions.optJSONObject(i) ?: continue
            val name = row.optString("action")
            val match = change.matchEntire(name)
            val count = when {
                match != null && match.groupValues[1].toInt() == index ->
                    match.groupValues[2].toInt().also { observed.add(it) }
                name == "A22_REPLACE_$index" -> { replaced = true; 4 }
                name == "A22_RESTORE_AFTER_REPLACE_$index" -> { restored = true; 4 }
                else -> continue
            }
            if (arm.has("videoProtection")) {
                val expected = arm.optString("videoProtection")
                if (expected !in listOf("CLEAR","DRM") || row.optString("videoBefore") != expected ||
                    row.optString("videoAfter") != expected) issue(name,"VIDEO_PROTECTION_CHANGED_OR_UNKNOWN")
            }
            val kept = if (match == null) 3 else minOf(priorCount,count)
            priorCount = count
            checked++
            if (row.optString("result") != "READY") {
                issue(name,"SELECTION_NOT_READY")
                continue
            }
            val probe = row.optJSONObject("motionEvidence")
            if (probe?.optInt("peakActiveVideoDecoders") != 1 || probe.optInt("ownerChanges",-1) != 0)
                issue(name,"DECODER_OR_OWNER_UNVERIFIED")
            if (probe?.has("postSeekContinuityBaseline") == true) {
                val baseline = probe.optJSONObject("postSeekContinuityBaseline")
                if (baseline?.opt("programmeReady") != true || baseline.opt("preCommandFrame") != true)
                    issue(name,"POST_SEEK_CONTINUITY_BASELINE_UNVERIFIED")
            }
            val egl = probe?.optJSONObject("eglWindowEvidence")
            val tiles = egl?.optJSONArray("windows")
            val windows = (0 until (tiles?.length() ?: 0)).mapNotNull { tiles?.optJSONObject(it) }
            val retained = windows.filter { it.opt("retained")==true }
            if (retained.size!=kept || retained.any { !retainedProof(it) } ||
                retained.map { it.optInt("previousTile") }.toSet().size!=kept ||
                retained.map { it.optInt("previousSource") }.toSet().size!=kept ||
                windows.any { it.opt("retained") !is Boolean ||
                    (it.opt("retained")==false && it.has("retainedSwitchGapUs")) })
                issue(name,"RETAINED_WINDOW_CONTINUITY_UNVERIFIED")
            if (egl?.optString("result") != "ADVANCING_SUBMISSIONS" || windows.size != count ||
                egl.optLong("sourceRevision",-1) <= 0 ||
                egl.optLong("sourceRevision") != egl.optLong("expectedRevision",-1) ||
                windows.map { it.optInt("tile",-1) }.toSet().size != count ||
                windows.map { it.optInt("source",-1) }.toSet().size != count ||
                windows.any { !it.has("tile") || it.optInt("submittedFrames") < 2 ||
                    it.optInt("source",-1)<0 || it.optInt("source")!=it.optInt("expectedSource",-1) ||
                    it.optLong("firstPtsUs",-1)<0 || it.optLong("secondPtsUs",-1)<=it.optLong("firstPtsUs") ||
                    it.optLong("firstSwapUs",-1) < 0 || it.optLong("secondSwapUs",-1) <= it.optLong("firstSwapUs") ||
                    it.optLong("maxAdvancingGapUs",-1)+1 < it.optLong("secondSwapUs")-it.optLong("firstSwapUs") })
                issue(name,"WINDOW_MOTION_UNVERIFIED")
            if (windows.any { it.optLong("maxAdvancingGapUs") > 100_000L }) issue(name,"VIDEO_GAP_OVER_100_MS")
            if (row.optJSONObject("programmeAudioContinuity")?.optString("result") !=
                "NO_AUDIO_DISRUPTION_EVENT_OBSERVED") issue(name,"AUDIO_CHANGED_OR_UNVERIFIED")
            val ui = row.optJSONObject("uiVisibilityDurationMs")
            if (ui == null || !PlanA22UiVisibility.waitRoles.all { ui.has(it) } ||
                ui.keys().asSequence().any { (ui.opt(it) as? Number)?.toDouble() != 0.0 })
                issue(name,"WAIT_INDICATOR_OR_UNKNOWN")
        }
        if (observed != planned || observed.isEmpty()) issue("A22_CONTINUITY_$index","INCOMPLETE_SEQUENCE")
        if (replacement && (!replaced || !restored)) issue("A22_REPLACE_$index","INCOMPLETE_REPLACEMENT")
        return JSONObject().put("scope","EGL_SUBMISSIONS_AND_PLATFORM_EVENTS_ONLY")
            .put("result",if (issues.length() == 0) "OBSERVED_INTERNAL_ONLY" else "PARTIAL_CONTINUITY_EVIDENCE")
            .put("checked",checked).put("issues",issues)
    }
}
