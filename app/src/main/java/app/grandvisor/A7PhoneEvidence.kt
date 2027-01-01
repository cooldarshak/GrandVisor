package app.grandvisor

import org.json.JSONObject

/** Reuse the actual player callbacks captured at both endpoints. Endpoint
 * counts alone never prove that the same decoder or audio track survived. */
internal object A7PhoneEvidence {
    // A lane mask describes the selection at intent. Check it against
    // the source actually added whenever the trace carries both lists.
    private fun incomingLane(report: JSONObject, intent: JSONObject): Int {
        val lane = intent.singleIncomingLane()
        if (lane <= 0 || !report.has("requestedSources")) return lane
        val requested = report.optJSONArray("requestedSources") ?: return -1
        val added = report.optJSONArray("addedSources") ?: return -1
        if (added.length() != 1) return -1
        val label = added.opt(0) as? String ?: return -1
        if (label.isBlank() || requested.opt(lane) != label) return -1
        if ((0 until requested.length()).count { requested.opt(it) == label } != 1) return -1
        return lane
    }

    /** A cold request needs a missing input and an actual post-Apply
     * transfer on the new lane. An unrelated programme read cannot qualify. */
    fun category(report: JSONObject): String {
        val timing = report.optJSONObject("switchTiming") ?: return "UNVERIFIED"
        if (timing.optInt("dropped", 0) != 0) return "UNVERIFIED"
        val intent = timing.optJSONObject("atIntent") ?: return "UNVERIFIED"
        val director = report.optJSONObject("input")?.optString("source")?.startsWith("DIRECTOR_") == true
        val picker = timing.optJSONObject("pickerActivation")
        if (!director && picker == null) return "UNVERIFIED"
        if (intent.optInt("incomingCount",-1) != 1) return "MULTIPLE_OR_REMOVAL"
        if (intent.optInt("incomingAlreadyInstalled",-1) == 1)
            return if (picker?.optString("predecodeAtApply") == "ADVANCING") "MOVING" else "INSTALLED"
        if (intent.optInt("incomingAlreadyInstalled",-1) != 0 ||
            !director && (picker?.optBoolean("freshOnboardAtChoice") != true ||
                picker.optString("predecodeAtApply") != "NONE") ||
            intent.optInt("pendingPreviouslySelected",-1) != 0) return "UNVERIFIED"
        val lane = incomingLane(report, intent)
        if (lane <= 0) return "UNVERIFIED"
        val readiness = timing.optJSONObject("verifiedReadinessAtActivation") ?: return "UNVERIFIED"
        val supply = readiness.optJSONArray("incomingSupply")?.optString(0)
        if (readiness.optBoolean("warmReady") || supply=="RESIDENT") return "PREPARED"
        if (supply !in setOf("MASTER","PLAYLIST","INIT","VIDEO") ||
            timing.optBoolean("pickerPromoted")) return "UNVERIFIED"
        val reads = timing.optJSONArray("reads") ?: return "UNVERIFIED"
        if (report.optJSONArray("addedSources")?.length()!=1) return "UNVERIFIED"
        val incoming = (0 until reads.length()).mapNotNull { reads.optJSONObject(it) }
            .filter { it.optString("role")=="VIDEO" && it.optInt("lane",-1)==lane }
        val network = incoming.filter { it.optLong("requestId",-1) > 0 && it.optDouble("beginMs") >= 0 &&
            it.optBoolean("completed") && it.optLong("bytes")>0 }
        // A post-Apply early read can travel through our own cache. A matching
        // size, time or segment index alone cannot establish ownership.
        val supplied = incoming.filter { it.optString("source") in setOf("CACHE","JOINED") }
        return if (network.isNotEmpty() && supplied.all { body ->
            network.any { read -> read.optLong("requestId") == body.optLong("earlyRequestId",-1) &&
                read.optLong("bytes") == body.optLong("bytes",-1) &&
                read.optDouble("endMs") <= body.optDouble("endMs") }
        }) "FRESH_NETWORK" else "UNVERIFIED"
    }

    // A fresh video may still reuse its master, variant and initialization.
    // A cold-camera claim requires this edit's own complete chain. Never
    // infer a connection handshake from an application-level cache miss.
    fun coldCamera(report: JSONObject): Boolean {
        val timing = report.optJSONObject("switchTiming") ?: return false
        if (timing.optJSONObject("verifiedReadinessAtActivation")?.optJSONArray("incomingSupply")
                ?.optString(0) != "MASTER" || category(report) != "FRESH_NETWORK") return false
        val lane = timing.optJSONObject("atIntent")?.singleIncomingLane() ?: return false
        val reads = timing.optJSONArray("reads") ?: return false
        val roles = setOf("MASTER","VIDEO_PLAYLIST","INIT")
        val seen = mutableSetOf<String>()
        val attempts = mutableSetOf<Long>()
        var failedMasterEnd = -1.0
        for (i in 0 until reads.length()) {
            val read = reads.optJSONObject(i) ?: return false
            if (read.optInt("lane",-1) != lane) continue
            // A self-prefetch can be a fresh transfer, but its replayed
            // bytes must stay in the same reuse cohort as the A12 export.
            if (read.has("source")) return false
            val role=read.optString("role")
            if (role !in roles) continue
            val id = read.optLong("requestId",-1)
            val begin = read.optDouble("beginMs")
            val end = read.optDouble("endMs")
            if (id <= 0 || !attempts.add(id) || !begin.isFinite() ||
                !end.isFinite() || begin < 0 || end < begin) return false
            // An unsuccessful, empty master request did not supply any
            // metadata. Require the subsequent network success on this lane
            // and keep the failed attempt in the original choice duration.
            if (role == "MASTER") {
                if (begin < failedMasterEnd) return false
                if (read.opt("completed") == false && role !in seen &&
                    read.has("bytes") && (read.isNull("bytes") || read.optLong("bytes",-1) == 0L) &&
                    read.optLong("discardedBodyBytes",-1) == 0L && !read.has("firstByteMs")) {
                    failedMasterEnd = end
                    continue
                }
            }
            if (!read.optBoolean("completed") || read.optLong("bytes",-1) <= 0) return false
            seen.add(role)
        }
        return seen == roles
    }

    fun steadyProgramme(report: JSONObject, evidence: JSONObject): Boolean {
        val a = report.optJSONObject("outputCallbacksBefore")?.optJSONObject("programme")
        val b = report.optJSONObject("outputCallbacksAfter")?.optJSONObject("programme")
        val before = a?.optJSONObject("sink") ?: return false
        val after = b?.optJSONObject("sink") ?: return false
        return evidence.optBoolean("samePlayer") && evidence.optBoolean("sameProgramme") &&
            evidence.optBoolean("audibleAtStart") && evidence.optBoolean("audibleAtEnd") &&
            evidence.optInt("decoderCountAtStart",-1)==1 && evidence.optInt("decoderCountAtEnd",-1)==1 &&
            listOf("videoDecoderEvents","audioTrackEvents","audioUnderruns","audioErrors").all {
                evidence.optLong(it,-1)==0L
            } && a.optBoolean("playing") && b.optBoolean("playing") &&
            before.optLong("acceptedBytes",-1)>=0 && after.optLong("acceptedBytes",-1)>before.optLong("acceptedBytes") &&
            listOf("pauses","flushes","discontinuities","regressions","pcmGapsOver20ms").all {
                before.optLong(it,-1)>=0 && before.optLong(it)==after.optLong(it,-1)
            }
    }

    // Keep the historical Apply metric but also expose the user-visible
    // choice/detection clock. Never infer a zero delay from missing input.
    private fun stages(report:JSONObject,result:JSONObject,director:Boolean,confirmed:Double?) {
        val timing=report.optJSONObject("switchTiming") ?: return
        val pick=timing.optJSONObject("pickerActivation")
        val lead=if (director) report.optJSONObject("a6")?.optDouble("detectionToTraceMs")
            else pick?.optDouble("choiceToApplyMs")
        val start=lead?.takeIf { it.isFinite() && it>=0 } ?: return
        val motion=confirmed?.plus(start)
        result.put("choiceToMotionMs",motion ?: JSONObject.NULL)
        val visible=incomingLane(report, timing.optJSONObject("atIntent") ?: return)
        if (visible<=0 || timing.optJSONObject("atIntent")?.optInt("incomingCount")!=1) return
        val traceDelay=if (director) start else start+(pick?.optDouble("applyToTraceMs") ?: Double.NaN)
        if (!traceDelay.isFinite() || traceDelay<start) return
        val reads=timing.optJSONArray("reads") ?: return
        val media=(0 until reads.length()).mapNotNull { reads.optJSONObject(it) }.filter {
            it.optInt("lane",-1)==visible && it.optString("role")=="VIDEO" && it.optLong("requestId",-1)>0
        }
        if (media.isEmpty()) return
        val history=when {
            media.any { it.optString("bodyHistory")=="REFETCH" } -> "REFETCH"
            media.all { it.optString("bodyHistory")=="UNSEEN_IN_EPOCH" } -> "UNSEEN_IN_EPOCH"
            else -> "UNKNOWN"
        }
        result.put("bodyHistory",history)
        if (history=="REFETCH") result.put("coldCamera",false)
        val traceNs=report.optLong("tapMonotonicNs",-1)
        if (traceNs <= 0) return
        fun validBody(read: JSONObject): Long? {
            if (read.has("source") || read.optBoolean("completed") != true || read.optLong("bytes",0) <= 0) return null
            val begin=read.optLong("beginNs",-1)
            val open=read.optLong("requestOpenNs",-1)
            val invoked=read.optLong("upstreamInvocationNs",-1)
            val body=read.optLong("firstBodyDeliveredNs",-1)
            val end=read.optLong("endNs",-1)
            if (begin < traceNs || open < begin || invoked < open || body < invoked || body > end) return null
            return body.takeIf { motion == null || traceDelay+(body-traceNs)/1e6 <= motion }
        }
        val sampled=media.mapNotNull { read -> validBody(read)?.let { body -> read to body } }
            .minByOrNull { it.second } ?: return
        val (read,bodyNs)=sampled
        val body=traceDelay+(bodyNs-traceNs)/1e6
        val sent=traceDelay+(read.getLong("upstreamInvocationNs")-traceNs)/1e6
        result.put("choiceToReadMs",traceDelay+(read.getLong("beginNs")-traceNs)/1e6)
            .put("transportReadId",read.getLong("requestId"))
            .put("transportTimingScope","EARLIEST_COMPLETED_INCOMING_READ")
        result.put("choiceToNetworkMs",sent).put("choiceToFirstByteMs",body)
        if (motion!=null && motion>=body) result.put("firstByteToMotionMs",motion-body)
    }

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
        val director = report.optJSONObject("input")?.optString("source")?.startsWith("DIRECTOR_") == true
        val handler = if (director) null else pick?.optDouble("applyToTraceMs")
        val elapsed = if (confirmed.isFinite() && confirmed >= 0 &&
            report.optString("outcome") == "MOVING_REQUESTED_ATLAS" &&
            report.optBoolean("hasMovingRequestedEglEdge") && report.optString("eglMotionEvidence") == "MATCHED_ATLAS_MOTION" &&
            (handler == null || handler.isFinite() && handler >= 0)) confirmed + (handler ?: 0.0) else null
        return JSONObject().put("intent",report.opt("id")).put("confirmedMs", elapsed ?: JSONObject.NULL)
            .put("clock", if (director || pick == null) "TRACE_TO_SECOND_EGL" else "APPLY_TO_SECOND_EGL")
            .put("under700", elapsed?.let { it < 700.0 } ?: JSONObject.NULL)
            .put("under1000", elapsed?.let { it < 1_000.0 } ?: JSONObject.NULL)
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
            .put("category",category(report))
            .also { result ->
                val freshNetwork = result.optString("category") == "FRESH_NETWORK"
                val missing = report.optJSONObject("switchTiming")?.optJSONObject("verifiedReadinessAtActivation")
                    ?.optJSONArray("incomingSupply")?.optString(0)
                // Metadata can be proven independently of a later video
                // receipt. Keep the qualified metric strict for old readers.
                val state = when (missing) {
                    "MASTER" -> "COLD_MASTER"
                    "PLAYLIST" -> "MASTER_CACHED"
                    "INIT" -> "PLAYLIST_CACHED"
                    "VIDEO" -> "METADATA_ONLY"
                    else -> "UNQUALIFIED"
                }
                result.put("coldCamera",freshNetwork && coldCamera(report))
                    .put("missingAtApply", missing?.takeIf { state != "UNQUALIFIED" })
                    .put("freshMetadataAtApply", if (freshNetwork) state else "UNQUALIFIED")
                val continuous = steadyProgramme(report,result) &&
                    report.optDouble("longestObservedEglGapWithinInteractionMs") in 0.0..100.0
                val local = report.optJSONObject("a6")?.optString("route") != "SENDER_ONLY"
                result.put("senderOnly",!local)
                stages(report,result,director,elapsed)
                val fresh = local && continuous && result.optString("category") == "FRESH_NETWORK"
                val endToEnd=result.optDouble("choiceToMotionMs")
                result.put("choiceFreshUnder700",fresh && endToEnd>=0 && endToEnd<700.0 &&
                    result.optString("bodyHistory")=="UNSEEN_IN_EPOCH")
                result.put("continuityObserved",continuous)
                    .put("freshUnder700WithContinuity", fresh && elapsed != null && elapsed < 700.0)
                    .put("freshUnder1000WithContinuity", fresh && elapsed != null && elapsed < 1_000.0)
            }
    }
}
