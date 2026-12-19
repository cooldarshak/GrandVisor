package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Scripted picker input. EGL submission is an internal bound, never a scanout verdict. */
internal object PlanA401 {
    data class Step(val operation:String, val slots:List<Int>, val dwellMs:Long=0)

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

    // The S22 capture added 1009, 1016, 1011 and 1005, then closed
    // 1011 first. Only replay those IDs on the same event and programme.
    const val REPLAY_MS = 2_508_275L
    private val recordedPositions = listOf(REPLAY_MS,2_522_301L,2_534_440L,2_546_971L,
        2_554_349L,2_555_211L,2_556_153L,2_556_871L)
    fun targetPosition(index:Int) = recordedPositions.getOrNull(index)
    fun capturedOrder(content:Long?, channels:List<Channel>):List<Channel>? {
        if (content != 1000010464L || channels.firstOrNull()?.channelId != 1033 ||
            eligible(channels)!=channels) return null
        return listOf(1033,1009,1016,1011,1005).map { id ->
            channels.singleOrNull { it.channelId == id } ?: return null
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

    // Build 16 manual traces 51..54. Preserve the tap intervals, never
    // close a tile that has not appeared or an unrelated replacement.
    fun rapidOrder(content:Long?,catalog:List<Channel>):List<Channel>? {
        if(content!=1000010453L || catalog.firstOrNull()?.channelId!=1033 ||
            eligible(catalog)!=catalog)return null
        return listOf(1033,1007,1016,1020,1005,1011).map { id ->
            catalog.singleOrNull { it.channelId==id } ?: return null
        }
    }
    val rapidRemovals=listOf(2 to 2282L,3 to 1413L,1 to 2564L)

    fun rapidEvidence(event:JSONObject, trace:JSONObject?, nextTap:Boolean) {
        val id=event.optLong("traceId",-1)
        val exact=trace?.takeIf { id>0 && it.optLong("id",-1)==id }
        val outcome=exact?.optString("outcome")
        val ms=exact?.optDouble("firstMovingRequestedAtlasEglMs") ?: Double.NaN
        val proven=exact?.optBoolean("hasMovingRequestedEglEdge")==true && ms.isFinite() && ms>=0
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
                tileRemoval:Boolean=false):JSONObject {
        val goal=when {
            step.operation=="REMOVE" -> 100
            step.slots.size==8 -> 2500
            step.slots.size==4 -> 2000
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
        val retained=incoming>0 && installed==incoming
        val timing=trace.optJSONObject("switchTiming")
        val path=sourcePath(timing,retained)
        val warm=trace.optJSONObject("warmedMetadataConsumption")
        val consumed=warm?.optString("scope")=="EXACT_PROMOTED_PICKER_RECEIPT" && warm.optInt("fragments")>0
        row.put("videoReadPath",path).put("activationEvidence",when {
            retained -> "INSTALLED"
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
            if (retained) row.put("internalLimitMs",500)
        }
        val commit=input.optLong("feedbackFrameCommitNs")
        row.put("traceId",trace.getLong("id")).put("handlerNs",handler)
            .put("handlerToFeedbackSubmissionMs",if(commit>=handler)(commit-handler)/1e6 else JSONObject.NULL)
            .put("feedbackWithin100ms",if(commit>=handler) commit-handler<=100_000_000L else JSONObject.NULL)
            .put("cameraQueue",trace.opt("cameraQueue") ?: JSONObject.NULL)
            .put("firstMovingFrameByFeed",trace.opt("firstMovingFrameByFeed") ?: JSONObject.NULL)
        trace.optJSONObject("cameraQueue")?.let { queue ->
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
        for(key in listOf("selectionPositionMs","switchTiming","cameraStartupPreparation","cameraPreparation","warmedMetadataConsumption",
            "retainedEglByFeed","longestObservedEglGapWithinInteractionMs","firstMovingAtlasGeneration",
            "firstMovingCodecEpoch","firstMovingCodecPtsUs","eglMotionEvidence"))
            if(trace.has(key)) row.put(key,trace.opt(key))
        val layout=trace.optDouble("firstMatchingLayoutMs",Double.NaN)
        if(layout.isFinite() && layout>=0) row.put("handlerToMatchingLayoutMs",(start-handler)/1e6+layout)
        row.put("frameEvidenceScope",trace.optString("frameEvidenceScope","UNVERIFIED"))
        val moving=trace.optDouble("firstMovingRequestedAtlasEglMs",Double.NaN)
        if (!trace.optBoolean("hasMovingRequestedEglEdge") || !moving.isFinite() || moving<0 ||
            trace.optString("eglMotionEvidence")!="MATCHED_ATLAS_MOTION")
            return unknown("NO_MATCHED_ADVANCING_ATLAS")
        val elapsed=(start-handler)/1e6+moving
        // Keep matched diagnostics even if a guard interrupted the action. Never score it.
        if (!ready) return unknown("ACTION_FAILED").put("handlerToMovingLayoutSubmissionMs",elapsed)
        val within=if(step.operation=="REMOVE") elapsed<=goal else if(retained) elapsed<=500 else elapsed<goal
        return row.put("handlerToMovingLayoutSubmissionMs",elapsed)
            .put("within500ms",if(step.operation=="REMOVE") JSONObject.NULL else elapsed<=500)
            .put("verdict",if(within) "WITHIN_INTERNAL_LIMIT" else "SLOW")
    }

    fun summary(rows:JSONArray, planned:Int):String {
        val within=(0 until rows.length()).count { rows.optJSONObject(it)?.optString("verdict")=="WITHIN_INTERNAL_LIMIT" }
        val slow=(0 until rows.length()).count { rows.optJSONObject(it)?.optString("verdict")=="SLOW" }
        return "$within/$planned within timing limits · $slow slow · ${rows.length()-within-slow} unverified · ${planned-rows.length()} not run"
    }
}
