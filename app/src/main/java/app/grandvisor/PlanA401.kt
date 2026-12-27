package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Scripted picker input. EGL submission is an internal bound, never a scanout verdict. */
internal object PlanA401 {
    data class Step(val operation:String, val slots:List<Int>, val dwellMs:Long=0)
    internal const val RELEASE_TIMING_POLICY = "A4_01_READINESS_V1"
    private const val projectionLimitMs = 100
    private const val preparedLimitMs = 500
    private const val cachedLimitMs = 2500
    private const val singleOrSmallBulkLimitMs = 3500
    private const val largeBulkLimitMs = 4500
    private const val singleSourceLimitMs = 2500

    /** Use the original selection receipt, not a later cache lookup or the
     * speed of the result. An upper limit can demonstrate a miss even when
     * the exact readiness class, and therefore its tighter target, is unknown. */
    fun releaseTiming(row: JSONObject): JSONObject {
        val timing = row.optJSONObject("switchTiming")
        val intent = timing?.optJSONObject("atIntent")
        val incoming = intent?.optInt("incomingCount", -1) ?: -1
        val installed = intent?.optInt("incomingAlreadyInstalled", -1) ?: -1
        val missing = intent?.optInt("requestedMissingFromAtlas", -1) ?: -1
        val removal = row.optString("operation") == "REMOVE" && missing <= 0
        val projected = incoming > 0 && incoming == installed && missing == 0 &&
            row.optBoolean("installedProjectionVerified")
        val activeEvidence = timing?.optJSONObject("verifiedReadinessAtActivation")
        val readiness = when {
            removal -> "REMOVAL"
            projected -> "INSTALLED"
            activeEvidence?.optString("state") == "VERIFIED_CUT" &&
                activeEvidence.optDouble("cutWaitMs").let { it.isFinite() && it in 0.0..500.0 } -> "PREPARED"
            activeEvidence?.optString("state") == "ALL_INPUTS_RESIDENT" -> "CACHED"
            activeEvidence?.optString("state") == "MISSING_INPUTS" -> "COLD_OR_PARTIAL"
            else -> "UNVERIFIED"
        }
        val knownCounts = incoming >= 0 && installed in 0..incoming && missing >= incoming - installed
        // Previously selected, still-pending cameras also need the cut.
        val largeBulk = row.optInt("targetFeeds") > 4 && (!knownCounts || missing >= 2)
        val replacementLimit = if (largeBulk) largeBulkLimitMs else singleOrSmallBulkLimitMs
        val limit = when (readiness) {
            "REMOVAL", "INSTALLED" -> projectionLimitMs
            "PREPARED" -> preparedLimitMs
            "CACHED" -> if (knownCounts && missing == 1) cachedLimitMs else replacementLimit
            else -> replacementLimit
        }
        val elapsed = row.optDouble("handlerToMovingLayoutSubmissionMs", Double.NaN)
        val hasMatchedMotion = row.optInt("observedVideoDecoders", -1) == 1 &&
            row.optBoolean("allRequestedFramesVerified") &&
            row.optString("verdict") in setOf("WITHIN_INTERNAL_LIMIT", "SLOW") && elapsed.isFinite() && elapsed >= 0
        val outcome = when {
            !row.isNull("failureReason") || row.optString("reason") == "ACTION_FAILED" -> "FAILED"
            !hasMatchedMotion -> "UNVERIFIED"
            elapsed > limit -> "OVER_LIMIT"
            readiness == "UNVERIFIED" -> "READINESS_UNVERIFIED"
            else -> "WITHIN_SUBMISSION_LIMIT"
        }
        return JSONObject().put("policy", RELEASE_TIMING_POLICY)
            .put("scope", "EGL_SUBMISSION_NOT_PRESENTATION")
            .put("readiness", readiness)
            .put("limitMs", limit)
            .put("limitScope", if (readiness == "UNVERIFIED") "UPPER_BOUND" else "READINESS")
            .put("submissionMs", if (hasMatchedMotion && outcome != "FAILED") elapsed else JSONObject.NULL)
            .put("outcome", outcome)
    }

    fun releaseTimingSummary(rows: JSONArray, planned: Int): JSONObject {
        val report = JSONObject().put("policy", RELEASE_TIMING_POLICY)
            .put("scope", "EGL_SUBMISSION_NOT_PRESENTATION")
            .put("physicalAcceptance", "UNVERIFIED")
            .put("planned", planned).put("attempted", rows.length())
            .put("notRun", (planned - rows.length()).coerceAtLeast(0))
        val fresh = FreshAddTimes()
        val outcomes = linkedMapOf<String, Int>()
        val groups = linkedMapOf<List<String>, MutableList<JSONObject>>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index)
            val result = row?.let(::releaseTiming)
            if (row != null && result != null) {
                row.put("releaseTiming", result)
                fresh.record(row, result)
                val direction = (row.optJSONArray("priorChannelIds")?.length() ?: -1).toString() +
                    "->" + row.optInt("targetFeeds", -1)
                val route = when {
                    row.optJSONObject("avcMotion") != null -> "AVC"
                    row.optString("eglMotionEvidence") == "MATCHED_ATLAS_MOTION" -> "ATLAS"
                    else -> "UNVERIFIED"
                }
                val key = listOf(row.optString("operation", "UNKNOWN"), direction,
                    row.optString("inputKind", "UNKNOWN"), result.getString("readiness"), route)
                groups.getOrPut(key) { mutableListOf() }.add(result)
            }
            val outcome = result?.getString("outcome") ?: "UNVERIFIED"
            outcomes[outcome] = (outcomes[outcome] ?: 0) + 1
        }
        val cohorts = JSONArray()
        for ((key, group) in groups) {
            val times = group.map { it.optDouble("submissionMs", Double.NaN) }.filter { it.isFinite() }.sorted()
            val cohort = JSONObject().put("operation", key[0]).put("direction", key[1])
                .put("inputKind", key[2]).put("readiness", key[3]).put("route", key[4])
                .put("attempts", group.size).put("timed", times.size)
                .put("outcomes", JSONObject(group.groupingBy { it.getString("outcome") }.eachCount()))
            if (times.isNotEmpty()) {
                val middle = (times[(times.size - 1) / 2] + times[times.size / 2]) / 2
                val p95 = times[kotlin.math.ceil(times.size * 0.95).toInt() - 1]
                cohort.put("submissionP50Ms", middle).put("submissionP95Ms", p95)
                    .put("submissionWorstMs", times.last())
                    .put("p95Scope", if (times.size < 20) "EXPLORATORY" else "INTERNAL_OBSERVATIONS")
            }
            cohorts.put(cohort)
        }
        return report.put("outcomes", JSONObject(outcomes)).put("cohorts", cohorts)
            .put("freshSingleOnboards", fresh.summary())
    }

    // This is intentionally independent of the release budget. Never count a
    // re-add or a tap with missing decoder/motion evidence as an instant hit.
    private class FreshAddTimes {
        private var attempts = 0
        private var unknown = 0
        private var advancing = 0
        private val fromApply = mutableListOf<Double>()
        private val fromChoice = mutableListOf<Double>()

        fun record(row: JSONObject, score: JSONObject) {
            if (row.optString("operation") != "ADD") return
            val timing = row.optJSONObject("switchTiming")
            val initial = timing?.optJSONObject("pickerActivation")
            if (initial == null || initial.isNull("freshOnboardAtChoice")) {
                if (timing?.optJSONObject("atIntent")?.optInt("incomingCount") == 1) unknown++
                return
            }
            if (!initial.optBoolean("freshOnboardAtChoice")) return
            attempts++
            if (initial.optString("predecodeAtApply") == "ADVANCING") advancing++
            val apply = score.optDouble("submissionMs", Double.NaN)
            val choice = row.optDouble("choiceToMovingLayoutSubmissionMs", Double.NaN)
            if (apply.isFinite() && choice.isFinite() && choice >= apply && apply >= 0 &&
                row.optString("eglMotionEvidence") == "MATCHED_ATLAS_MOTION") {
                fromApply += apply
                fromChoice += choice
            }
        }

        fun summary(): JSONObject {
            fun times(samples: List<Double>): JSONObject {
                val sorted = samples.sorted()
                val n = sorted.size
                val result = JSONObject().put("within100Ms", sorted.count { it <= projectionLimitMs })
                if (n > 0) result.put("medianMs", (sorted[(n - 1) / 2] + sorted[n / 2]) / 2)
                    .put("p95Ms", sorted[kotlin.math.ceil(n * 0.95).toInt() - 1])
                    .put("worstMs", sorted.last())
                return result
            }
            return JSONObject().put("attempted", attempts).put("verified", fromApply.size)
                .put("unclassifiedSingleAdds", unknown).put("advancingAtApply", advancing)
                .put("applyToMovingSubmission", times(fromApply))
                .put("choiceToMovingSubmission", times(fromChoice))
                .put("scope", "MATCHED_EGL_NOT_SCANOUT_OR_AUDIO")
        }
    }

    fun releaseTimingText(summary: JSONObject): String {
        val outcomes = summary.getJSONObject("outcomes")
        val planned = summary.getInt("planned")
        val within = outcomes.optInt("WITHIN_SUBMISSION_LIMIT")
        val slow = outcomes.optInt("OVER_LIMIT")
        val failed = outcomes.optInt("FAILED")
        val unknown = outcomes.optInt("UNVERIFIED") + outcomes.optInt("READINESS_UNVERIFIED")
        val fresh = summary.optJSONObject("freshSingleOnboards")
        val n = fresh?.optInt("attempted") ?: 0
        val instant = fresh?.optJSONObject("applyToMovingSubmission")?.optInt("within100Ms") ?: 0
        val detail = if (n > 0) " · Fresh onboard ≤100 ms after Apply $instant/$n" else ""
        return "$within/$planned met revised submission limits · $slow slow · $failed failed · " +
            "$unknown unverified · ${summary.getInt("notRun")} not run" + detail
    }

    fun isMain(channel:Channel?) = channel != null && channel.racingNumber == null &&
        channel.title.trim().equals("F1 LIVE",ignoreCase=true)

    fun eligible(catalog:List<Channel>):List<Channel> {
        val programme = catalog.firstOrNull()?.takeIf(::isMain) ?: return emptyList()
        // The API supplies racingNumber only for type=obc. A default flag can
        // also identify International on older replays, so never infer F1 Live.
        val drivers=catalog.drop(1).filter {
            it.channelId!=null && it.channelId!=programme.channelId && (it.racingNumber ?: 0)>0 &&
                it.title.trim().uppercase() !in setOf("INTERNATIONAL","INT","TRACKER","MAP","DATA","F1 LIVE")
        }.distinctBy { it.channelId }.distinctBy { it.racingNumber }
        return listOf(programme)+drivers
    }

    /** Main-thread, session-local manual observations. Never persist stream
     * addresses or borrow channel IDs from a different replay. */
    class ManualOrder {
        data class Capture(val channels: List<Channel>, val positions: List<Long>,
                           val heights: List<Map<String, Int>> = emptyList()) {
            fun qualityMatch(index: Int, actual: JSONObject): Boolean? {
                val expected = heights.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: return null
                if (actual.length() != expected.size || expected.keys.any { actual.optInt(it, 0) <= 0 }) return null
                return expected.all { (name, size) -> actual.optInt(name) == size }
            }
        }
        private data class Pick(val ids: List<Int>, val position: Long, val heights: Map<String, Int>)
        private var firstPair: Pick? = null
        private var pendingPredecessor: Pick? = null
        private var paired = emptyList<Pick>()
        private var replay: Long? = null
        private val sequence = mutableListOf<Pair<List<Int>, Long>>()
        private var completed: List<Pair<List<Int>, Long>>? = null
        private var burst: List<Int>? = null

        fun clear() {
            replay = null
            sequence.clear()
            completed = null
            burst = null
            firstPair = null
            pendingPredecessor = null
            paired = emptyList()
        }

        fun record(content: Long, channels: List<Channel>, atMs: Long) {
            if (content != replay) {
                clear()
                replay = content
            }
            // Only an uninterrupted 1→3→5 sequence can supply both targets.
            pendingPredecessor = firstPair.takeIf { channels.size == 5 }
            firstPair = null
            if (channels.size !in 2..6 || atMs < 0 || eligible(channels) != channels) {
                sequence.clear()
                return
            }
            val ids = channels.map { it.channelId ?: run { sequence.clear(); return } }
            if (channels.size == 6) burst = ids
            val last = sequence.lastOrNull()
            if (last == null || ids.dropLast(1) != last.first ||
                atMs <= last.second || atMs - last.second >= MAX_INPUT_GAP_MS) sequence.clear()
            if (channels.size == sequence.size + 2 && channels.size <= 5) {
                sequence.add(ids to atMs)
                if (channels.size == 5) completed = sequence.toList()
            }
        }

        private fun resolve(content: Long?, catalog: List<Channel>, ids: List<Int>): List<Channel>? {
            if (content != replay || eligible(catalog) != catalog ||
                catalog.firstOrNull()?.channelId != ids.first()) return null
            return ids.map { id -> catalog.singleOrNull { it.channelId == id } ?: return null }
        }

        fun capturedOrder(content: Long?, catalog: List<Channel>): Capture? {
            val sample = completed ?: return null
            val channels = resolve(content, catalog, sample.last().first) ?: return null
            return Capture(channels, sample.map { it.second })
        }

        // Observe only completed ordinary picker edits. Keep the last good
        // example through the user's return to F1 Live. No stream URLs or
        // credentials are needed to resolve the next run's current catalogue.
        fun observePair(content: Long, prior: List<Channel>, requested: List<Channel>,
                        atMs: Long, sizes: Map<String, Int>) {
            if (content != replay) return
            val previous = pendingPredecessor
            pendingPredecessor = null
            if (atMs < 0 || (requested.size != 3 && requested.size != 5) || prior != requested.dropLast(2) ||
                eligible(requested) != requested) return
            val ids = requested.map { it.channelId ?: return }
            val heights = sizes.takeIf { map ->
                map.size == ids.size && ids.all { (map["channel-$it"] ?: 0) > 0 }
            }?.toMap().orEmpty()
            val pick = Pick(ids, atMs, heights)
            if (ids.size == 3) {
                firstPair = pick
                paired = listOf(pick)
            } else if (previous != null && ids.dropLast(2) == previous.ids &&
                atMs - previous.position in 1 until MAX_INPUT_GAP_MS) {
                paired = listOf(previous, pick)
            }
        }

        fun pairedOrder(content: Long?, catalog: List<Channel>, capacity: Int): Capture? {
            for (count in paired.size downTo 1) {
                val ids = paired[count - 1].ids
                if (ids.size > capacity) continue
                val channels = resolve(content, catalog, ids) ?: continue
                val steps = paired.take(count)
                return Capture(channels, steps.map { it.position }, steps.map { it.heights })
            }
            return null
        }

        fun rapidOrder(content: Long?, catalog: List<Channel>): List<Channel>? =
            burst?.let { resolve(content, catalog, it) }
    }

    const val MAX_INPUT_GAP_MS = 25_000L

    /** Short probe for a picker that stays open across two explicit choices.
     * Dwell is test input only. No delay is applied to a user's selection. */
    fun pairedPicks(available: Int): List<Step> {
        if (available < 3) return emptyList()
        return buildList {
            add(Step("ADD", listOf(0, 1, 2), 1_000L))
            if (available >= 5) add(Step("ADD", listOf(0, 1, 2, 3, 4), 1_000L))
            add(Step("REMOVE", listOf(0)))
        }
    }

    fun ladder(available:Int):List<Step> = buildList {
        val count = minOf(5,available)
        if (count < 2) return@buildList
        val slots = (0 until count).toMutableList()
        for (size in 2..count) add(Step("ADD",slots.take(size),600))
        val delays = listOf(861L,949L,722L,0L)
        val order = if (count == 5) listOf(3,2,4,1) else slots.drop(1).reversed()
        order.forEachIndexed { i,slot ->
            slots.remove(slot)
            add(Step("REMOVE",slots.toList(),if(slots.size==1) 0 else delays[i]))
        }
    }

    // Never relabel a smaller switch as the failed one. A resumed
    // action must begin from its exact scripted predecessor.
    fun independentResume(steps:List<Step>, failed:Int, active:Set<Int>):Int? =
        (failed+1 until steps.size).firstOrNull { steps[it-1].slots.toSet() == active }

    fun steps(available:Int):List<Step> = buildList {
        if (available < 2) return@buildList
        add(Step("ADD",listOf(0,1)))
        if (available >= 3) add(Step("REPLACE",listOf(0,2)))
        add(Step("REMOVE",listOf(0)))
        add(Step("READD",listOf(0,if(available>=3) 2 else 1),1000))
        add(Step("REMOVE",listOf(0)))
        if (available>=4) {
            add(Step("ADD",listOf(0,1,2,3)))
            if (available>=8) {
                add(Step("ADD",(0..7).toList()))
                add(Step("REMOVE",listOf(0,1,2,3)))
            }
            add(Step("REMOVE",listOf(0,1)))
            add(Step("REMOVE",listOf(0)))
        }
        if (available>=8) {
            add(Step("ADD",(0..7).toList()))
            add(Step("REMOVE",listOf(0)))
        }
    }

    // Stable stress-test intervals apply to the current catalogue order.
    val rapidRemovals=listOf(2 to 2282L,3 to 1413L,1 to 2564L)

    /** Some removals complete between two PCM writes. Take one more
     * observation at the existing motion check, without delaying any input.
     * Preserve the original evidence, and never rescue a disruption/reset. */
    fun completeShortAudioObservation(action: JSONObject, lifecycle: JSONObject?, sameOwner: Boolean,
                                      muted: Boolean, nowMs: Long) {
        val initial=action.optJSONObject("programmeAudioContinuity") ?: return
        val end=action.optLong("readinessObservedAtElapsedMs",-1)
        if (initial.optString("result")!="UNVERIFIED" || initial.optString("sinkProgress")!="NO_PROGRESS" ||
            action.optLong("actionTotalMs",-1) !in 0L..100L || end<0L || nowMs-end !in 0L..250L ||
            !sameOwner || muted || lifecycle==null || action.has("audioAtReadiness")) return
        val original=action.optJSONObject("before")?.optJSONObject("decoderLifecycle") ?: return
        val follow=planA25AudioContinuity(original,lifecycle,true,false)
        action.put("audioAtReadiness",initial)
            .put("audioFollowUpMs",nowMs-end)
            .put("audioFollowUpLifecycle",lifecycle)
            .put("programmeAudioContinuity",follow)
    }

    private fun verifiedAvcMs(avc: JSONObject, labels: Set<String>): Double? {
        val first = avc.optDouble("firstMs",Double.NaN)
        val confirmed = avc.optDouble("confirmedMs",Double.NaN)
        val ids = avc.optJSONArray("sources") ?: return null
        if (avc.optString("scope") != "AVC_MATCHED_EGL_SWAPS" ||
            !first.isFinite() || !confirmed.isFinite() || first < 0 || confirmed <= first ||
            !avc.optDouble("textureMs",Double.NaN).let { it.isFinite() && it >= confirmed } ||
            avc.optLong("generation",-1) <= 0 || avc.optLong("latestProgrammeUs",-1) < 0 ||
            ids.length() != labels.size || labels.size !in 1..8 ||
            (labels.size == 1 && !avc.optBoolean("retainedProjection")) ||
            (0 until ids.length()).map { ids.optString(it) }.toSet() != labels)
            return null
        return first
    }

    fun rapidEvidence(event:JSONObject, trace:JSONObject?, nextTap:Boolean) {
        val id=event.optLong("traceId",-1)
        val exact=trace?.takeIf { id>0 && it.optLong("id",-1)==id }
        val timing=exact?.optJSONObject("switchTiming")
        val intent=timing?.optJSONObject("atIntent")
        event.put("requestedMissingFromAtlas",intent?.opt("requestedMissingFromAtlas"))
            .put("incomingRelativeToUi",intent?.opt("incomingCount"))
            .put("installedCount",intent?.opt("installedCount"))
            .put("atlasEdit", when (intent?.optInt("requestedMissingFromAtlas", -1)) {
                null, -1 -> "UNKNOWN"
                0 -> "INSTALLED_PROJECTION"
                else -> "REQUIRES_MEDIA_CUT"
            })
            .put("projectionDeclines",timing?.optJSONArray("projectionDeclines"))
            .put("projectionCommit",timing?.optJSONObject("projectionCommit"))
            .put("uiWindow",exact?.optJSONObject("uiWindow"))
            .put("prerequisiteReadPath",A401EditEvidence.prerequisitePath(timing))
        val outcome=exact?.optString("outcome")
        val avc = exact?.optJSONObject("avcMotion")
        val requested = exact?.optJSONArray("requestedSources")
        val avcMs = if (avc != null && requested != null && requested.length() == event.optInt("feeds",-1)) {
            val labels = (0 until requested.length()).map { requested.optString(it) }.toSet()
            if (labels.size == requested.length() && labels.none { it.isBlank() }) verifiedAvcMs(avc, labels) else null
        } else null
        val ms=avcMs ?: exact?.optDouble("firstMovingRequestedAtlasEglMs") ?: Double.NaN
        val proven=if (avc != null) avcMs != null else
            exact?.optBoolean("hasMovingRequestedEglEdge")==true && ms.isFinite() && ms>=0
        if (avcMs != null) event.put("avcMotion", avc)
        event.put("motionEvidence",when {
            exact==null -> "UNVERIFIED"
            proven -> "MATCHED_MOTION"
            outcome=="SUPERSEDED" -> "SUPERSEDED"
            outcome=="LOGGING_STOPPED" || outcome=="OUTPUT_CHANGED" -> "CANCELLED"
            nextTap && outcome=="IN_PROGRESS" -> "PENDING_AT_NEXT_TAP"
            else -> "UNVERIFIED"
        }).put("motionMs",if(proven) ms else JSONObject.NULL)
            .put("traceOutcome",outcome ?: "UNKNOWN")
    }

    fun sourcePath(timing:JSONObject?,retained:Boolean):String {
        if (retained) return "INSTALLED"
        val reads=timing?.optJSONArray("reads") ?: return "UNKNOWN"
        if(timing.optInt("dropped")!=0)return "UNKNOWN"
        val paths=mutableSetOf<String>()
        for(i in 0 until reads.length()){
            val read=reads.getJSONObject(i)
            if(read.optString("role")!="VIDEO")continue
            paths+=when {
                !read.optBoolean("completed") -> "UNKNOWN"
                read.optString("source")=="CACHE" -> "CACHE"
                read.optString("source")=="JOINED" -> "JOINED"
                read.optLong("requestId")>0 -> "UPSTREAM"
                else -> "UNKNOWN"
            }
        }
        return if(paths.size>1)"MIXED" else paths.singleOrNull()?:"UNKNOWN"
    }

    fun measure(step:Step, previous:Long, trace:JSONObject?, labels:Set<String>, ready:Boolean,
                tileRemoval:Boolean=false, priorFeeds:Int?=null):JSONObject {
        val incomingAtTap=trace?.optJSONObject("switchTiming")?.optJSONObject("atIntent")
            ?.optInt("incomingCount",-1)
        val goal=when {
            step.operation=="REMOVE" -> 100
            step.operation!="ADD" || incomingAtTap==1 || priorFeeds==step.slots.size-1 -> 1500
            step.slots.size==8 && (priorFeeds==null || priorFeeds==1 || priorFeeds==4) -> 2500
            step.slots.size==4 && (priorFeeds==null || priorFeeds==1) -> 2000
            else -> 1500
        }
        val row=JSONObject().put("operation",step.operation).put("targetFeeds",step.slots.size)
            .put("dwellMs",step.dwellMs).put("internalLimitMs",goal)
            .put("physicalPresentation","UNVERIFIED").put("preparedAtActivation","UNKNOWN")
            .put("inputKind","SCRIPTED_PICKER").put("touchDownNs",JSONObject.NULL)
            .put("visibleAcknowledgementNs",JSONObject.NULL)
        fun unknown(reason:String)=row.put("verdict","UNVERIFIED").put("reason",reason)
        if (trace==null || trace.optLong("id")<=previous) return unknown("STALE_OR_MISSING_TRACE")
        val input=trace.optJSONObject("input") ?: return unknown("NO_INPUT_RECEIPT")
        val handler=input.optLong("handlerNs")
        val start=trace.optLong("tapMonotonicNs")
        val expectedSource = if (tileRemoval) "APP_SCRIPTED_TILE_HANDLER" else "APP_SCRIPTED_HANDLER"
        if (input.optString("source")!=expectedSource || input.optString("result")!="ACCEPTED" ||
            handler<=0 || start<handler) return unknown("WRONG_INPUT")
        val sources=trace.optJSONArray("requestedSources") ?: return unknown("NO_REQUEST")
        if (labels.size!=step.slots.size || sources.length()!=labels.size ||
            (0 until sources.length()).map { sources.optString(it) }.toSet()!=labels)
            return unknown("WRONG_SOURCES")
        // Classify from the installed graph at intent, never from eventual cache
        // hits or elapsed time. Installation alone does not prove authorization.
        val intent=trace.optJSONObject("switchTiming")?.optJSONObject("atIntent")
        val incoming=intent?.optInt("incomingCount",-1) ?: -1
        val installed=intent?.optInt("incomingAlreadyInstalled",-1) ?: -1
        val retained=incoming>0 && installed==incoming && intent?.optInt("requestedMissingFromAtlas",0)==0
        val timing=trace.optJSONObject("switchTiming")
        // A slot can be installed at input yet fail its authorization,
        // quality or geometry checks. Keep the strict deadline and record
        // whether a projection actually committed for this generation.
        val applied=timing?.optJSONObject("projectionCommit")
        val reused=retained && applied!=null && applied.optInt("restored",-1)==incoming &&
            applied.optInt("visible",-1)==labels.size && applied.optLong("generation",-1)>=0 &&
            applied.optLong("generation")== (trace.optJSONObject("avcMotion")?.takeIf {
                it.optBoolean("retainedProjection")
            }?.optLong("generation",-1) ?: trace.optLong("firstMovingAtlasGeneration",-1))
        if(retained) {
            row.put("installedProjectionVerified",reused)
            val declines=timing?.optJSONArray("projectionDeclines")
            val rejection=declines?.optJSONObject(declines.length()-1)
            row.put("installedProjectionOutcome",when {
                reused -> "PROJECTED"
                rejection!=null -> rejection.optString("reason","DECLINED")
                else -> "UNVERIFIED"
            })
            if(!reused && rejection!=null) {
                val at=rejection.optDouble("atMs",Double.NaN)
                if(at.isFinite() && at>=0)row.put("handlerToInstalledDeclineMs",(start-handler)/1e6+at)
            }
        }
        val prepared = !retained && step.operation == "ADD" &&
            timing?.optBoolean("pickerAllReadyBeforeApply") == true &&
            timing.optBoolean("pickerPromoted") && timing.optBoolean("pickerFragmentBeforeApply")
        fun withinLimit(elapsed: Double) = when {
            step.operation == "REMOVE" || retained -> elapsed <= 100
            prepared -> elapsed <= 500
            else -> elapsed < goal
        }
        val path=sourcePath(timing,reused)
        val warm=trace.optJSONObject("warmedMetadataConsumption")
        val consumed=warm?.optString("scope")=="EXACT_PROMOTED_PICKER_RECEIPT" && warm.optInt("fragments")>0
        row.put("prerequisiteReadPath",A401EditEvidence.prerequisitePath(timing))
        row.put("videoReadPath",path).put("activationEvidence",when {
            reused -> "INSTALLED"
            retained -> "INSTALL_NOT_VERIFIED"
            step.operation=="REMOVE" -> "REMOVAL"
            timing?.optBoolean("pickerFragmentBeforeApply")==true && consumed -> "PREPARED_FRAGMENT_USED"
            timing?.optBoolean("pickerFragmentBeforeApply")==true -> "PREPARED_USE_UNPROVEN"
            consumed -> "PICKER_USED_AFTER_APPLY"
            path=="JOINED" -> "SHARED_READ"
            path=="CACHE" -> "CACHED_VIDEO"
            path=="UPSTREAM" && timing?.opt("pickerFragmentBeforeApply")==false && installed==0 -> "COLD_VIDEO_READ"
            path=="MIXED" || installed>0 -> "MIXED"
            else -> "UNKNOWN"
        })
        if (incoming>0 && installed in 0..incoming) {
            row.put("preparedAtActivation",when {
                retained -> "ALREADY_INSTALLED"
                installed>0 -> "PARTIAL_INSTALL"
                else -> "NOT_INSTALLED"
            })
            if (retained) row.put("internalLimitMs",100)
        }
        if (prepared) row.put("internalLimitMs",500).put("preparedAtActivation","ALL_READY")
        val commit=input.optLong("feedbackFrameCommitNs")
        row.put("traceId",trace.getLong("id")).put("handlerNs",handler)
            .put("handlerToFeedbackSubmissionMs",if(commit>=handler)(commit-handler)/1e6 else JSONObject.NULL)
            .put("feedbackWithin100ms",if(commit>=handler) commit-handler<=100_000_000L else JSONObject.NULL)
            .put("cameraQueue",trace.opt("cameraQueue") ?: JSONObject.NULL)
            .put("firstMovingFrameByFeed",trace.opt("firstMovingFrameByFeed") ?: JSONObject.NULL)
        trace.optJSONObject("cameraQueue")?.let { queue ->
            A4SwitchPhases.report(timing,queue,(start-handler)/1e6)?.let { row.put("switchPhases",it) }
            val pts=queue.optLong("submittedPtsUs",-1)
            val position=trace.optLong("selectionPositionMs",-1)
            if (pts>=0 && position>=0) row.put("submittedLeadAtTapMs",pts/1000.0-position)
            val arm=queue.optLong("armedFromTapNs",-1)
            val callback=queue.optLong("submittedFromTapNs",-1)
            if(arm>=0) row.put("handlerToArmMs",(start-handler)/1e6+arm/1e6)
            if(arm>=0 && callback>=arm) row.put("armToCodecCallbackMs",(callback-arm)/1e6)
            val opened=queue.optLong("openedFromTapNs",-1)
            if(arm>=0 && opened in arm..callback) row.put("openToCodecCallbackMs",(callback-opened)/1e6)
        }
        // A return to direct video can retire EGL. A codec callback is
        // useful for diagnosis but cannot substitute for a moving layout.
        val direct=trace.optDouble("firstRequestedDirectCodecCallbackMs",Double.NaN)
        if(step.slots.size==1 && direct.isFinite() && direct>=0)
            row.put("handlerToDirectCodecCallbackMs",(start-handler)/1e6+direct)
        for(key in listOf("selectionPositionMs","uiWindow","switchTiming","cacheLookupDeltas","cameraStartupPreparation","cameraPreparation","warmedMetadataConsumption",
            "retainedEglByFeed","hasTapEglEdge","tapTextureSwapAgeMs","longestObservedEglGapWithinInteractionMs","firstMovingAtlasGeneration",
            "firstMovingCodecEpoch","firstMovingCodecPtsUs","eglMotionEvidence"))
            if(trace.has(key)) row.put(key,trace.opt(key))
        val frames=trace.optJSONObject("firstMovingFrameByFeed")
        val generation=trace.optLong("firstMovingAtlasGeneration",-1)
        val codec=trace.optLong("firstMovingCodecEpoch",-1)
        val pts=trace.optLong("firstMovingCodecPtsUs",-1)
        row.put("allRequestedFramesVerified",if (frames==null || generation<0 || codec<0 || pts<0)
            JSONObject.NULL else labels.all { label ->
                val sample=frames.optJSONObject(label)
                sample!=null && sample.optLong("atlasGeneration",-1)==generation &&
                    sample.optLong("codecEpoch",-1)==codec && sample.optLong("programmePtsUs",-1) in 0..pts
            })
        val layout=trace.optDouble("firstMatchingLayoutMs",Double.NaN)
        if(layout.isFinite() && layout>=0) row.put("handlerToMatchingLayoutMs",(start-handler)/1e6+layout)
        row.put("frameEvidenceScope",trace.optString("frameEvidenceScope","UNVERIFIED"))
        val avc = trace.optJSONObject("avcMotion")
        if (avc != null) {
            if (labels.size == 1 && (step.operation != "REMOVE" || trace.optString("operation") != "REMOVE" ||
                applied?.optLong("generation") != avc.optLong("generation",-1))) return unknown("INVALID_AVC_REMOVAL")
            val first = verifiedAvcMs(avc, labels) ?: return unknown("INVALID_AVC_MOTION")
            val elapsed = (start-handler)/1e6+first
            row.put("avcMotion",avc).put("frameEvidenceScope",avc.getString("scope"))
                .put("handlerToAvcTextureUpdateMs",(start-handler)/1e6+avc.getDouble("textureMs"))
                .put("handlerToMovingLayoutSubmissionMs",elapsed)
            if (!ready) return unknown("ACTION_FAILED")
            val within = withinLimit(elapsed)
            return row.put("allRequestedFramesVerified",true)
                .put("within500ms",if(step.operation=="REMOVE") JSONObject.NULL else elapsed<=500)
                .put("verdict",if(within) "WITHIN_INTERNAL_LIMIT" else "SLOW")
        }
        val moving=trace.optDouble("firstMovingRequestedAtlasEglMs",Double.NaN)
        if (!trace.optBoolean("hasMovingRequestedEglEdge") || !moving.isFinite() || moving<0 ||
            trace.optString("eglMotionEvidence")!="MATCHED_ATLAS_MOTION")
            return unknown("NO_MATCHED_ADVANCING_ATLAS")
        val elapsed=(start-handler)/1e6+moving
        timing?.optJSONObject("pickerActivation")?.let { activation ->
            val dwell = activation.optDouble("choiceToApplyMs", Double.NaN)
            if (dwell.isFinite() && dwell >= 0 && ready && row.optBoolean("allRequestedFramesVerified")) {
                row.put("choiceToMovingLayoutSubmissionMs", dwell + elapsed)
                    .put("predecodeAtApply", activation.optString("predecodeAtApply", "UNKNOWN"))
            }
        }
        // Keep matched diagnostics even if a guard interrupted the action. Never score it.
        if (!ready) return unknown("ACTION_FAILED").put("handlerToMovingLayoutSubmissionMs",elapsed)
        val within=withinLimit(elapsed)
        return row.put("handlerToMovingLayoutSubmissionMs",elapsed)
            .put("within500ms",if(step.operation=="REMOVE") JSONObject.NULL else elapsed<=500)
            .put("verdict",if(within) "WITHIN_INTERNAL_LIMIT" else "SLOW")
    }

    // Internal observations are upper bounds or proxies. Keep absent evidence
    // separate from violations and never turn a codec callback into scanout.
    fun audit(rows:JSONArray, planned:Int, actions:JSONArray, restored:Boolean, rapid:String, edits:JSONArray?,
              supplemental:JSONObject?=null, revisedTiming:Boolean=false):JSONObject {
        val missed=JSONArray()
        val unknown=JSONArray()
        fun gate(name:String, value:Boolean?) {
            if (value==null) unknown.put(name) else if (!value) missed.put(name)
        }
        fun limit(row:JSONObject,key:String,max:Int,name:String,strict:Boolean=false) {
            val value=row.optDouble(key,Double.NaN)
            gate(name,if (!value.isFinite() || value<0) null else if(strict)value<max else value<=max)
        }
        gate("coverage",planned>0 && rows.length()==planned)
        gate("restoration",restored)
        if(supplemental!=null) {
            val probe=supplemental.optJSONObject("installedProbe")
            if(probe!=null || (0 until rows.length()).any { rows.optJSONObject(it)?.optInt("targetFeeds")==8 }) {
                gate("installed.reveal",when(probe?.optString("status")) {
                    "WITHIN_OBSERVED_LIMITS" -> true
                    "MISSED","PLAYER_CHANGED","GENERATION_CHANGED","NO_ADVANCE","SLOTS_NO_LONGER_INSTALLED" -> false
                    else -> null
                })
                for (edit in listOf("hide","reveal")) {
                    limit(probe?.optJSONObject(edit) ?: JSONObject(),"handlerToFeedbackSubmissionMs",100,
                        "installed.$edit.feedback")
                }
                val after=(0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                    .firstOrNull { it.optInt("targetFeeds")==8 && it.optJSONArray("priorChannelIds")?.length()==1 }
                gate("retired.baseline",after?.opt("afterSingleRetirement") as? Boolean)
            }
            gate("pacing.pair",if(supplemental.optJSONObject("pacingComparison")?.optString("status")=="MATCHED")true else null)
            gate("restore.watch",(0 until actions.length()).any { actions.optJSONObject(it)?.optString("action")=="A4_POST_RESTORE" })
        }
        gate("rapid",when(rapid) { "SETTLED" -> true; "INCOMPLETE" -> false; else -> null })
        if (rapid=="SETTLED") {
            if (edits==null || edits.length()!=rapidRemovals.size+1) unknown.put("rapid.coverage")
            else for (index in 0 until edits.length()) {
                val event=edits.optJSONObject(index)
                when (event?.optString("motionEvidence")) {
                    "MATCHED_MOTION" -> limit(event,"motionMs",
                        if (index == 0) {
                            if (revisedTiming) largeBulkLimitMs else 2500
                        } else projectionLimitMs, "rapid.$index", !revisedTiming && index == 0)
                    "SUPERSEDED","CANCELLED" -> missed.put("rapid.$index")
                    else -> unknown.put("rapid.$index")
                }
            }
        }
        var promotions=0
        var prepared=0
        var used=0
        var joined=0
        var settlements=0
        for (index in 0 until rows.length()) {
            val row=rows.optJSONObject(index) ?: run { unknown.put("switch.$index"); null } ?: continue
            val timing=row.optJSONObject("switchTiming")
            val releaseTiming = row.optJSONObject("releaseTiming")
            if (timing?.optBoolean("pickerPromoted")==true) {
                promotions++
                val preparedAtApply = if (revisedTiming) releaseTiming?.optString("readiness") == "PREPARED"
                    else timing.optBoolean("pickerFragmentBeforeApply")
                if (preparedAtApply) prepared++
                val warm=row.optJSONObject("warmedMetadataConsumption")
                if (warm!=null && warm.optString("scope")=="EXACT_PROMOTED_PICKER_RECEIPT") {
                    if (warm.optInt("fragments")>0) used++
                    if (warm.optInt("joinedReads")>0) joined++
                }
            }
            gate("$index.motion", if (revisedTiming) {
                when (releaseTiming?.optString("outcome")) {
                    "WITHIN_SUBMISSION_LIMIT" -> true
                    "OVER_LIMIT", "FAILED" -> false
                    else -> null
                }
            } else when(row.optString("verdict")) {
                "WITHIN_INTERNAL_LIMIT" -> true; "SLOW" -> false; else -> null
            })
            gate("$index.allFeeds",row.opt("allRequestedFramesVerified") as? Boolean)
            if (revisedTiming) {
                val decoderCount = row.optInt("observedVideoDecoders", -1)
                gate("$index.singleDecoder", decoderCount.takeIf { it >= 0 }?.let { it == 1 })
            }
            limit(row,"handlerToFeedbackSubmissionMs",100,"$index.feedback")
            limit(row,"longestObservedEglGapWithinInteractionMs",100,"$index.eglGap")
            if (row.optString("operation")=="REMOVE" || row.optString("activationEvidence")=="INSTALLED" ||
                row.optString("preparedAtActivation")=="ALREADY_INSTALLED")
                limit(row,"handlerToMatchingLayoutMs",100,"$index.layout")
            if (row.optString("retirementCheck")=="SETTLE") {
                settlements++
                limit(row, "handlerToSingleObservationUpperBoundMs",
                    if (revisedTiming) singleSourceLimitMs else 650, "$index.singleObservation", !revisedTiming)
            }
        }
        if(settlements==0) unknown.put("singleObservation")
        var seeks=0
        var audio=0
        for (i in 0 until actions.length()) {
            val action=actions.optJSONObject(i) ?: continue
            val name=action.optString("action")
            if (!action.isNull("seekTargetMs") && (supplemental!=null || action.has("postSeekAudio"))) {
                val recovery=action.optJSONObject("postSeekAudio")
                gate("$name.postSeekAudio",when(recovery?.optString("status")) {
                    "RECOVERED" -> if(recovery.optBoolean("observed"))true else null
                    "DISRUPTION" -> false
                    else -> null
                })
            }
            if (!name.startsWith("A4_") || name.startsWith("A4_RECOVER_")) continue
            if (!action.isNull("seekTargetMs")) {
                if (name!="A4_BACKWARD_SEEK") continue
                seeks++
                limit(action,"actionTotalMs",800,"$name.seekObservation",true)
                gate("$name.seekReady",when(action.optString("actionReadinessVerdict")) {
                    "PASS" -> true
                    "FAIL" -> false
                    else -> null
                })
                gate("$name.seekPosition",when(action.optString("seekCodecPositionEvidence")) {
                    "CODEC_EVENT_POSITION_CONSISTENT_NOT_PRESENTATION" -> true
                    "CODEC_EVENT_POSITION_OUTSIDE_WINDOW" -> false
                    else -> null
                })
                continue
            }
            audio++
            val buffer=action.optJSONObject("playerBuffering")
            if(supplemental!=null || buffer!=null) {
                gate("$name.rebuffer",when {
                    buffer==null -> null
                    buffer.optInt("events")>0 || buffer.optBoolean("terminal") -> false
                    !buffer.optBoolean("complete") || !buffer.has("events") -> null
                    else -> true
                })
                if(name=="A4_BURST_RETURN" || name=="A4_INSTALLED_RETURN")
                    limit(action, "handlerToSingleObservationUpperBoundMs",
                        if (revisedTiming) singleSourceLimitMs else 650, "$name.singleObservation", !revisedTiming)
            }
            gate("$name.audio",when(action.optJSONObject("programmeAudioContinuity")?.optString("result")) {
                "NO_AUDIO_DISRUPTION_EVENT_OBSERVED" -> true
                "AUDIO_DISRUPTION_EVENT_OBSERVED" -> false
                else -> null
            })
            limit(action,"audioUnderrunDelta",0,"$name.underruns")
            limit(action.optJSONObject("programmeAudioContinuity") ?: JSONObject(),
                "pcmGapsOver20ms",0,"$name.pcmTimeline")
            for (field in listOf("actionReadinessVerdict","geometryVerdict","programmeVerdict")) {
                if (action.optString(field)=="FAIL") missed.put("$name.$field")
            }
        }
        if(seeks==0) unknown.put("seekObservation")
        if(audio==0) unknown.put("audio")
        if (promotions>0) {
            gate("picker.preparedBeforeApply",
                if (revisedTiming && prepared == 0) null else prepared > 0)
            gate("picker.consumedVideo",used>0)
        }
        return JSONObject().put("pickerPromotions",promotions).put("pickerPrepared",prepared)
            .put("pickerVideoUsed",used).put("pickerMetadataJoined",joined)
            .put("missed",missed).put("unknown",unknown)
            .put("physicalAcceptance","UNVERIFIED").put("status",when {
                missed.length()>0 -> "MISSED"
                unknown.length()>0 -> "INCOMPLETE"
                else -> "WITHIN_OBSERVED_LIMITS"
            })
    }

    fun summary(rows:JSONArray, planned:Int):String {
        val within=(0 until rows.length()).count { rows.optJSONObject(it)?.optString("verdict")=="WITHIN_INTERNAL_LIMIT" }
        val slow=(0 until rows.length()).count { rows.optJSONObject(it)?.optString("verdict")=="SLOW" }
        return "$within/$planned within timing limits · $slow slow · ${rows.length()-within-slow} unverified · ${planned-rows.length()} not run"
    }
}
