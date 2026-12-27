package app.grandvisor

import org.json.JSONObject

/** Reuse the actual player callbacks captured at both endpoints. Endpoint
 * counts alone never prove that the same decoder or audio track survived. */
internal object A7PhoneEvidence {
    fun summarize(report: JSONObject): JSONObject {
        val start = report.optJSONObject("outputCallbacksBefore")
        val end = report.optJSONObject("outputCallbacksAfter")
        val video = start?.optJSONObject("video")
        val audio = start?.optJSONObject("programme")
        val lastVideo = end?.optJSONObject("video")
        val lastAudio = end?.optJSONObject("programme")
        fun same(a: JSONObject?, b: JSONObject?) = a != null && b != null &&
            a.optLong("id", -1) > 0 && a.optLong("id") == b.optLong("id", -1)
        fun delta(a: JSONObject?, b: JSONObject?, name: String): Any {
            if (!same(a,b)) return JSONObject.NULL
            val before = a?.optLong(name, -1) ?: -1
            val after = b?.optLong(name, -1) ?: -1
            return if (before >= 0 && after >= before) after-before else JSONObject.NULL
        }
        val pick = report.optJSONObject("switchTiming")?.optJSONObject("pickerActivation")
        val confirmed = report.optDouble("confirmedMovingRequestedAtlasEglMs")
        val handler = pick?.optDouble("applyToTraceMs")
        val elapsed = if (confirmed.isFinite() && confirmed >= 0 &&
            report.optString("outcome") == "MOVING_REQUESTED_ATLAS" &&
            report.optBoolean("hasMovingRequestedEglEdge") && report.optString("eglMotionEvidence") == "MATCHED_ATLAS_MOTION" &&
            (handler == null || handler.isFinite() && handler >= 0)) confirmed + (handler ?: 0.0) else null
        return JSONObject().put("confirmedMs", elapsed ?: JSONObject.NULL)
            .put("clock", if (pick == null) "TRACE_TO_SECOND_EGL" else "APPLY_TO_SECOND_EGL")
            .put("under700", elapsed?.let { it < 700.0 } ?: JSONObject.NULL)
            .put("samePlayer", same(video,lastVideo))
            .put("sameProgramme", same(audio,lastAudio))
            .put("decoderCountAtStart", start?.opt("activeVideoDecoders") ?: JSONObject.NULL)
            .put("decoderCountAtEnd", end?.opt("activeVideoDecoders") ?: JSONObject.NULL)
            .put("videoDecoderEvents", delta(video,lastVideo,"videoEvents"))
            .put("audioTrackEvents", delta(audio,lastAudio,"audioTrackEvents"))
            .put("audioUnderruns", delta(audio,lastAudio,"audioUnderruns"))
            .put("audioErrors", delta(audio,lastAudio,"audioSinkErrors"))
            .put("audibleAtStart", start?.opt("audible") ?: JSONObject.NULL)
            .put("audibleAtEnd", end?.opt("audible") ?: JSONObject.NULL)
    }
}
