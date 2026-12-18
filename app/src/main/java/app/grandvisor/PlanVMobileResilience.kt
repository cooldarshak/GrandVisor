package app.grandvisor

import org.json.JSONObject

/** Compare explicitly captured active playback windows. Internal counters alone
 * cannot qualify physical motion, or establish equivalent network conditions. */
internal object PlanVMobileResilience {
    private val identities = listOf("sourceIdentity", "networkFixture", "route", "rendition", "audio", "captions", "speed", "thermal", "display", "stallInjection", "retryObservation")
    private val counters = listOf("rebufferCount", "rebufferMs", "longestFreezeMs", "tailLoadMs", "visibleDrops")

    fun compare(control:JSONObject, candidate:JSONObject):JSONObject {
        val unrestricted = listOf(control,candidate).all { it.opt("thermalPlaybackAdaptation") == false }
        val matchedKeys = if (unrestricted) identities - "thermal" else identities
        val reason = when {
            listOf(control,candidate).any { it.optString("qualification") != "QUALIFIED_PHYSICAL" } -> "PHYSICAL_EVIDENCE_UNKNOWN"
            listOf(control,candidate).any { it.optLong("activeMs",-1) < 600_000L } -> "ACTIVE_WINDOW_TOO_SHORT"
            listOf(control,candidate).any { it.optInt("width",-1) != 1920 || it.optInt("height",-1) != 1080 || it.optDouble("speed",-1.0) !in listOf(1.0,1.5) } -> "UNMATCHED_CONTROL_PROFILE"
            listOf(control,candidate).any { it.optString("route") != "DIRECT" || it.optString("stallInjection") != "BOUNDED_INJECTED" || it.optString("retryObservation") != "OBSERVED" } -> "MISSING_RESILIENCE_EXERCISE"
            matchedKeys.any { key -> listOf(control,candidate).any { !it.has(key) || it.isNull(key) || it.optString(key).isBlank() } || control.optString(key) != candidate.optString(key) } -> "UNMATCHED_OR_UNKNOWN_CONDITIONS"
            counters.any { key -> listOf(control,candidate).any { !it.has(key) || it.isNull(key) || it.optLong(key,-1) < 0 } } -> "MISSING_OUTCOME"
            counters.any { candidate.getLong(it) > control.getLong(it) } -> "REGRESSION_OBSERVED"
            else -> "NONREGRESSION_OBSERVED"
        }
        return JSONObject().put("verdict",reason).put("matched",reason == "NONREGRESSION_OBSERVED" || reason == "REGRESSION_OBSERVED")
            .put("scope","MATCHED_ACTIVE_DIRECT_1080P_WINDOW_NOT_RELEASE_APPROVAL")
    }
}
