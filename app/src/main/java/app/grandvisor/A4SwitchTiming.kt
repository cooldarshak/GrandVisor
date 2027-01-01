package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import app.grandvisor.tiled.FiniteArchiveMetadataReuse.Supply

// Older traces only recorded the append position.
internal fun JSONObject.singleIncomingLane():Int {
    if (optBoolean("laneOrderMismatch") || optInt("incomingCount",-1)!=1) return -1
    if (!has("incomingLane")) return optInt("visibleCount",-1)
    val lane=optInt("incomingLane",-1)
    return if (lane in 0..9 && optInt("incomingMask",-1)==(1 shl lane)) lane else -1
}

/** Bounded diagnostics for one selection. No URLs, headers, identifiers for the
 * account, response bodies or references to a player escape the read worker. */
internal class A4SwitchTiming(private val startNs: Long, private val intent: Long? = null, private val now: () -> Long = System::nanoTime) {
    enum class Role { MASTER, VIDEO_PLAYLIST, PROGRAMME, INIT, VIDEO }
    private val reads = ArrayList<JSONObject>()
    // One trace owns these opaque receipts. No media or source URLs.
    private val earlyRequests = java.util.IdentityHashMap<app.grandvisor.tiled.FiniteArchiveMetadataReuse.EarlyInput,Long>()
    private val groups = ArrayList<JSONObject>()
    private val arms = ArrayList<JSONObject>()
    private val avcParents = ArrayList<JSONObject>()
    private var dropped = 0
    private val estimates = ArrayList<JSONObject>()
    private val missed = ArrayList<JSONObject>()
    private val moved = ArrayList<JSONObject>()
    private val boundaries = ArrayList<JSONObject>()
    private val videoRequests = VideoRequests()
    private val requestsByLane = LinkedHashMap<Int, VideoRequests>()

    // Update bounded counters when the read records are accepted. Finalizing
    // a camera edit on Main need not filter, group or scan all the JSON rows.
    private class VideoRequests {
        private var issued = 0
        private var completed = 0
        private var firstRead = Double.POSITIVE_INFINITY
        private var firstComplete = Double.POSITIVE_INFINITY
        private var firstByte = Double.POSITIVE_INFINITY
        private var firstDispatch = -1L
        private var firstResponse: Long? = null

        fun record(begin: Double, end: Double?, dispatch: Long, response: Long?) {
            issued++
            if (end != null) {
                completed++
                firstComplete = minOf(firstComplete, end)
            }
            if (begin < firstRead) {
                firstRead = begin
                firstDispatch = dispatch
                firstResponse = response
            }
            if (response != null) firstByte = minOf(firstByte, begin + dispatch + response)
        }

        fun snapshot() = JSONObject().put("issued", issued).put("completed", completed)
            .put("incomplete", issued - completed)
            .put("firstReadFromIntentMs", firstRead.takeIf { it.isFinite() } ?: JSONObject.NULL)
            .put("firstReadAdmissionToDispatchMs", firstDispatch.takeIf { it >= 0L } ?: JSONObject.NULL)
            .put("firstRequestToBodyMs", firstResponse ?: JSONObject.NULL)
            .put("firstCompleteFromIntentMs", firstComplete.takeIf { it.isFinite() } ?: JSONObject.NULL)
            .put("firstByteFromIntentMs", firstByte.takeIf { it.isFinite() } ?: JSONObject.NULL)
    }

    enum class AvcReject {
        NO_OVERLAP_BUDGET, WORKER_BUSY, PROGRAMME_CHANGED, METADATA_PENDING, STALE_SELECTION,
        INCUMBENT_CHANGED, NOT_SCHEDULED, LATE, PREPARATION_FAILED, VALIDATION_FAILED,
        CLAIM_REFUSED, ABANDONED
    }

    // AVC parents and cuts use the programme-relative clock.
    // Arming means the combined inputs passed validation, before the owner
    // fence claims them. Neither event implies a submission or presentation.
    inner class AvcParent(private val startUs: Long, private val endUs: Long) {
        private var cutUs = startUs
        fun moveCut(positionUs: Long) {
            require(positionUs in startUs until endUs)
            cutUs = positionUs
        }

        private fun record(stage: String, reason: AvcReject? = null) {
            add(avcParents, 24, JSONObject().put("stage", stage).put("reason", reason?.name)
                .put("parentStartUs", startUs).put("parentEndUs", endUs).put("cutUs", cutUs)
                .put("fromIntentNs", now() - startNs))
        }
        init { record("SAMPLED") }
        fun arm() = record("ARMED")
        fun claim() = record("CLAIMED")
        fun reject(reason: AvcReject) = record("REJECTED", reason)
    }

    fun boundary(stage:String,positionUs:Long,readUs:Long,
                 evidence:app.grandvisor.tiled.ArchiveCameraChange.BoundaryEvidence,
                 minimumWaitMs:Double?,selectedUs:Long?) {
        add(boundaries,6,JSONObject().put("stage",stage).put("atMs",elapsedMs())
            .put("positionUs",positionUs).put("rendererReadUs",readUs)
            .put("nextStartUs",evidence.nextStartUs ?: JSONObject.NULL)
            .put("firstUnreadUs",evidence.firstUnreadUs ?: JSONObject.NULL)
            .put("minimumWaitMs",minimumWaitMs ?: JSONObject.NULL)
            .put("selectedUs",selectedUs ?: JSONObject.NULL).put("reason",evidence.reason))
    }

    @Synchronized fun abandoned(group:Int, outcome:String) {
        // Completed groups can still be reused on a later edit. Count their
        // network cost separately from bytes discarded by a failed read.
        val bytes = reads.asSequence().filter { it.optInt("group",-1)==group && it.optString("role")=="VIDEO" &&
            it.optBoolean("completed") && !it.has("source") }.sumOf { it.optLong("bytes",0L) }
        add(moved,4,JSONObject().put("group",group).put("reason",outcome).put("completedNetworkBytes",bytes))
    }

    fun forecast(group:Int, hits:Int?, feeds:Int, workers:Int, estimate:Long, available:Long, skip:Boolean,
                 recentMs:Long=0L, measureEarlier:Boolean=false) {
        add(estimates,4,JSONObject().put("group",group).put("atMs",elapsedMs())
            .put("readyLanes",hits ?: JSONObject.NULL).put("feeds",feeds).put("workers",workers)
            .put("recentColdReadMs",recentMs.takeIf { it > 0 } ?: JSONObject.NULL)
            .put("tryEarlierDespiteEstimate",measureEarlier)
            .put("forecastMs",estimate).put("usableMs",available).put("preferNextParent",skip))
    }

    fun miss(cutUs:Long, readUs:Long, reason:String) {
        add(missed,4,JSONObject().put("cutUs",cutUs).put("atMs",elapsedMs())
            .put("rendererReadUs",readUs.takeIf { it >= 0 } ?: JSONObject.NULL).put("reason",reason))
    }
    private val projectionDeclines = ArrayList<JSONObject>()
    fun projectionDeclined(reason:String) = add(projectionDeclines,8,
        JSONObject().put("reason",reason).put("atMs",elapsedMs()))

    private var pickerActivation: JSONObject? = null
    /** Immutable at handler entry. Never promote a later arm to a pre-Apply hit. */
    @Synchronized fun pickerChoice(choiceNs: Long, handlerNs: Long, lane: PickerPredecode?, freshAtChoice: Boolean?) {
        if (choiceNs <= 0L || handlerNs < choiceNs || pickerActivation != null) return
        fun before(ns: Long?) = ns?.takeIf { it in choiceNs..handlerNs }?.let { (handlerNs - it) / 1e6 }
        pickerActivation = JSONObject()
            .put("choiceNs",choiceNs).put("applyNs",handlerNs)
            .put("choiceToApplyMs", (handlerNs - choiceNs) / 1e6)
            .put("applyToTraceMs", (startNs - handlerNs).takeIf { it >= 0 }?.div(1e6))
            .put("predecodeAtApply", lane?.phase?.name ?: "NONE")
            .put("freshOnboardAtChoice", freshAtChoice)
            .put("armedBeforeApplyMs", before(lane?.armedNs))
            .put("installedBeforeApplyMs", before(lane?.installedNs))
            .put("cutUs", lane?.cutUs)
    }

    private var allReadyBeforeApply = false
    private var preparedBeforeApply:Boolean?=null
    private var preparedFragments:Int?=null
    private var promotedWarm:Boolean?=null
    private var pickerParents:Pair<Int,Int>?=null
    private var avcPickerSnapshot: JSONObject? = null
    private var verifiedReadinessAtActivation: JSONObject? = null

    @Synchronized fun movingPickerAtActivation() {
        if (verifiedReadinessAtActivation != null) return
        verifiedReadinessAtActivation = JSONObject().put("state", "MOVING").put("candidateWaitMs", 0L)
            .put("retainedVerified", true).put("warmReady", false)
    }

    @Synchronized fun pickerSupplyAtActivation(lanes: List<Supply>?,
                                               warmReady: Boolean, retained: Boolean, waitMs: Double) {
        if (!waitMs.isFinite() || waitMs <= 0 || verifiedReadinessAtActivation != null) return
        val inputs = lanes.orEmpty()
        val state = when {
            warmReady || inputs.isNotEmpty() && inputs.all { it == Supply.RESIDENT } ->
                if (retained) "ALL_INPUTS_RESIDENT" else "INCOMING_INPUTS_RESIDENT"
            inputs.any { it != Supply.UNKNOWN && it != Supply.RESIDENT } -> "MISSING_INPUTS"
            else -> "UNVERIFIED"
        }
        verifiedReadinessAtActivation = JSONObject().put("state", state).put("candidateWaitMs", waitMs)
            .put("retainedVerified", retained).put("warmReady", warmReady)
            .put("incomingSupply", JSONArray(inputs.map { it.name }))
    }

    @Synchronized fun pickerCutAtActivation(cutUs: Long, cutWaitMs: Double) {
        if (cutUs < 0 || !cutWaitMs.isFinite() || cutWaitMs !in 0.0..500.0) return
        verifiedReadinessAtActivation = JSONObject()
            .put("state", "VERIFIED_CUT")
            .put("cutUs", cutUs)
            .put("cutWaitMs", cutWaitMs)
    }
    @Synchronized fun pickerPrepared(value:Boolean, count:Int?=null, promoted:Boolean=value, resident:Pair<Int,Int>?=null, allReady:Boolean=false) {
        allReadyBeforeApply=allReady && value && promoted
        pickerParents=resident
        promotedWarm=promoted
        preparedBeforeApply=value
        preparedFragments=count
    }
    private var avcPickerSnapshots: JSONArray? = null
    private var avcPickerGop: JSONObject? = null
    private var avcPickerBodies: JSONObject? = null
    @Synchronized fun avcPickerStored(candidates: List<Pair<Int, AvcPickerStored>>, handlerNs: Long,
                                      group: app.grandvisor.tiled.AvcHlsSegments.PickerGroup?) {
        val snapshots = candidates.map { (id, candidate) ->
            JSONObject().put("channelId", id).put("height", candidate.height).put("startUs", candidate.positionUs)
                .put("bytes", candidate.bytes ?: JSONObject.NULL).put("previouslyResident", candidate.previouslyResident)
                .put("observedAgoMs", (handlerNs - candidate.publishedAtNs) / 1_000_000L)
        }
        avcPickerSnapshot = snapshots.lastOrNull()
        avcPickerSnapshots = JSONArray(snapshots)
        avcPickerGop = group?.let {
            JSONObject().put("cadenceUs", it.cadenceUs).put("groups", it.groupCount)
                .put("maxFrames", it.maxFrames).put("peakBytes", it.peakBytes)
                .put("incomingCount", candidates.size).put("scope", "INCOMING_COMPRESSED_GOPS")
        }
    }

    @Synchronized fun avcPickerBodies(parentStartUs: Long, durationUs: Long, incumbentBytes: List<Pair<Int, Int>>,
                                      incomingBytes: List<Pair<Int, Int>>) {
        fun lanes(values: List<Pair<Int, Int>>) = JSONArray(values.map { (id, size) ->
            JSONObject().put("channelId", id).put("bytes", size)
        })
        avcPickerBodies = JSONObject().put("scope", "TARGET_COMPRESSED_BODIES")
            .put("parentStartUs", parentStartUs).put("durationUs", durationUs)
            .put("incumbent", lanes(incumbentBytes)).put("incoming", lanes(incomingBytes))
    }
    private var atIntent: JSONObject? = null
    private var orderedLabels = emptyList<String>()

    // Reads use producer order. Reject ambiguous evidence if any producer
    // uses a different order during this edit, including after a retry.
    @Synchronized fun verifyLaneOrder(labels:List<String>) {
        if (labels != orderedLabels) atIntent?.put("laneOrderMismatch",true)
    }
    private var retention: JSONObject? = null
    private var projection: JSONObject? = null

    @Synchronized fun projectionCommitted(generation:Long,restored:Int,visible:Int) {
        projection=JSONObject().put("generation",generation).put("restored",restored)
            .put("visible",visible).put("atMs",elapsedMs())
    }

    // Installed pictures and authorization to use them are separate facts.
    // Never infer a warm hit from how quickly a later handoff completed.
    @Synchronized fun installed(requested: Set<String>, visible: Set<String>, installed: List<String>) {
        if (atIntent != null) return
        val incoming = requested - visible
        orderedLabels=requested.toList()
        val mask=orderedLabels.foldIndexed(0) { i,bits,label ->
            if (i < 10 && label in incoming) bits or (1 shl i) else bits
        }
        atIntent = JSONObject().put("installedCount",installed.size).put("visibleCount",visible.size)
            .put("incomingMask",mask).put("incomingLane",incoming.singleOrNull()?.let { orderedLabels.indexOf(it) } ?: -1)
            .put("incomingCount",incoming.size).put("incomingAlreadyInstalled",incoming.count { it in installed })
            // A rapid close can still need sources left pending by the previous edit.
            .put("requestedMissingFromAtlas",requested.count { it !in installed })
            .put("pendingPreviouslySelected",requested.count { it in visible && it !in installed })
    }

    @Synchronized fun queueAtIntent(positionMs: Long, speed: Float, startsUs: List<Long>, advancing: Boolean, readUs:Long = -1L) {
        if (positionMs < 0 || !speed.isFinite() || speed <= 0f) return
        val intent = atIntent ?: return
        val lead = app.grandvisor.tiled.ArchiveCameraChange.queueLeadUs(speed)
        val first = startsUs.filter { (it - lead)/1000.0 > positionMs }.minOrNull()
        intent.put("playbackSpeed",speed.toDouble()).put("positionMs",positionMs).put("advancing",advancing)
            .put("rendererReadUs",readUs.takeIf { it >= 0 } ?: JSONObject.NULL)
            .put("firstQueuedInternalStartUs",first ?: JSONObject.NULL)
            .put("firstQueuedInternalWaitMs",if (first!=null && advancing) (first/1000.0-positionMs)/speed else JSONObject.NULL)
    }

    @Synchronized fun projected(hidden: Int, remainingMs: Long) {
        retention = JSONObject().put("hidden",hidden).put("atMs",elapsedMs())
            .put("remainingUndoBudgetMs",remainingMs.coerceAtLeast(0L))
    }

    private fun elapsedMs() = (now() - startNs).coerceAtLeast(0L) / 1_000_000.0

    inner class Read(private val role: Role, private val group: Int? = null, private val lane: Int? = null,
                     private val queueMs: Long? = null, private val avcParentStartUs: Long? = null,
                     private val avcExpansion: Boolean? = null) {
        private val beginNs = now()
        private val begin = (beginNs - startNs).coerceAtLeast(0L) / 1e6
        private var received = 0L
        var history: String? = null
        @Volatile private var openedRequest = 0L
        fun networkOpened(id: Long) { if (id > 0L && openedRequest == 0L) openedRequest = id }
        fun openedNetworkRequest(): Long? = openedRequest.takeIf { it > 0L }
        private var completedId = 0L
        // A foreground read can become an exact cached input when the
        // original boundary moves. Keep identity within the same trace.
        fun foregroundReceipt(ticket: Long, size: Int): app.grandvisor.tiled.FiniteArchiveMetadataReuse.EarlyInput? {
            if (role != Role.VIDEO || completedId <= 0 || size <= 0 || size != completedBytes) return null
            return app.grandvisor.tiled.FiniteArchiveMetadataReuse.EarlyInput(ticket,size,timingOnly=true)
                .also(::published)
        }
        fun completedNetworkRequest(size: Int): Long? =
            completedId.takeIf { it > 0 && size > 0 && size == completedBytes }
        private var completedBytes = 0
        fun published(early: app.grandvisor.tiled.FiniteArchiveMetadataReuse.EarlyInput) {
            if (completedId > 0) synchronized(earlyRequests) {
                if (earlyRequests.size < 64) earlyRequests[early] = completedId
            }
        }
        fun received(count:Int) { if (count > 0) received += count }
        fun finish(bytes: Int?, requestId: Long = 0, admitted: Long = -1, invoked: Long = -1,
                   opened: Long = -1, firstBody: Long = -1, closeStarted: Long = -1, headerWaitNs: Long? = null,
                   requestOpenNs: Long = 0L, upstreamInvocationNs: Long = 0L, firstBodyDeliveredNs: Long = 0L) {
            val endNs = now()
            val end = (endNs - startNs).coerceAtLeast(0L) / 1e6
            val item = JSONObject().put("role", role.name).put("group",group).put("lane",lane)
                .put("avcParentStartUs", avcParentStartUs).put("avcExpansion", avcExpansion)
                .put("beginNs",beginNs).put("endNs",endNs)
                .put("bodyHistory",history).put("workerQueueMs",queueMs).put("beginMs",begin).put("endMs",end)
                .put("completed",bytes != null).put("bytes",bytes ?: JSONObject.NULL)
                .put("discardedBodyBytes",if (bytes == null) received else 0L)
            if (requestId > 0) {
                if (bytes != null && bytes > 0) {
                    completedId = requestId
                    completedBytes = bytes
                }
                item.put("requestId",requestId)
                if (beginNs <= requestOpenNs && requestOpenNs > 0L && requestOpenNs <= endNs) {
                    item.put("requestOpenNs",requestOpenNs)
                    if (upstreamInvocationNs in requestOpenNs..endNs) {
                        item.put("upstreamInvocationNs",upstreamInvocationNs)
                        if (firstBodyDeliveredNs in upstreamInvocationNs..endNs)
                            item.put("firstBodyDeliveredNs",firstBodyDeliveredNs)
                    }
                }
                if (headerWaitNs != null && headerWaitNs >= 0)
                    item.put("requestToResponseHeadersMs",headerWaitNs / 1_000_000.0)
                if (admitted >= 0) item.put("admissionMs",admitted)
                if (invoked >= 0) {
                    item.put("beforeUpstreamMs",invoked)
                    if (opened >= invoked) item.put("openMs",opened - invoked)
                    if (firstBody >= invoked) {
                        item.put("upstreamToFirstByteMs",firstBody - invoked)
                        if (closeStarted >= firstBody) item.put("firstByteToCloseStartMs",closeStarted - firstBody)
                    }
                }
            }
            synchronized(this@A4SwitchTiming) {
                if (reads.size >= 64) {
                    dropped++
                    return
                }
                reads.add(item)
                if (role == Role.VIDEO && requestId > 0L && invoked >= 0L) {
                    val body = if (firstBody >= invoked) firstBody - invoked else null
                    val completedAt = if (bytes != null) end else null
                    videoRequests.record(begin, completedAt, invoked, body)
                    if (lane != null && lane >= 0) requestsByLane.getOrPut(lane) { VideoRequests() }
                        .record(begin, completedAt, invoked, body)
                }
            }
        }
    }

    fun metadataJoined(role: Role, waitMs: Long, lane: Int? = null) {
        val end = elapsedMs()
        add(reads,64,JSONObject().put("role",role.name).put("lane",lane).put("source","JOINED")
            .put("waitMs",waitMs).put("beginMs",(end - waitMs).coerceAtLeast(0.0))
            .put("endMs",end).put("completed",true))
    }

    fun metadataHit(role: Role, lane: Int? = null) = metadataHit(role, lane, null)

    fun metadataHit(role: Role, lane: Int?, storedAtNs: Long?) {
        val end = elapsedMs()
        add(reads,64,JSONObject().put("role",role.name).put("lane",lane).put("source","CACHE")
            .put("endMs",end).put("completed",true)
            .put("storedFromTraceMs",storedAtNs?.let { (it - startNs) / 1e6 }?.takeIf { it <= end }))
    }

    fun reused(group: Int?, lane: Int, queued: Long, waitMs: Long, bytes: Int, joined: Boolean,
               avcParentStartUs: Long? = null, avcExpansion: Boolean? = null,
               early: app.grandvisor.tiled.FiniteArchiveMetadataReuse.EarlyInput? = null) {
        val parent = early?.let { synchronized(earlyRequests) { earlyRequests[it] } }
        add(reads,64,JSONObject().put("earlyRequestId",parent).put("role","VIDEO").put("group",group).put("lane",lane)
            .put("avcParentStartUs", avcParentStartUs).put("avcExpansion", avcExpansion)
            .put("source",if (joined) "JOINED" else "CACHE").put("workerQueueMs",queued)
            .put("waitMs",waitMs).put("endMs",elapsedMs()).put("bytes",bytes).put("completed",true))
    }

    fun group(number: Int, fetchMs: Long, composeMs: Long, verifyMs: Long, starts: List<Long>) {
        add(groups,4,JSONObject().put("group",number).put("fetchWallMs",fetchMs)
            .put("composeMs",composeMs).put("verifyMs",verifyMs).put("readyMs",elapsedMs())
            .put("pieceCount",starts.size).put("pieceStartsUs",JSONArray(starts.take(16))))
    }

    fun armed(group: Int, cutUs: Long, internal: Boolean, positionMs: Long, speed: Float, queued: List<Long>, pinnedIdr:Boolean=false, readUs:Long = -1L, pinnedParent:Boolean=false) {
        val item = JSONObject().put("group",group).put("cutUs",cutUs).put("internal",internal)
            .put("atMs",elapsedMs()).put("positionMs",positionMs)
            .put("rendererReadUs",readUs.takeIf { it >= 0 } ?: JSONObject.NULL)
            .put("queuedCutCount",queued.size)
            .put("queuedCutsUs",JSONArray(queued.asSequence().filter { it/1000.0>positionMs }.take(24).toList()))
        if (speed.isFinite() && speed > 0 && positionMs >= 0) {
            val wait=(cutUs / 1000.0 - positionMs).coerceAtLeast(0.0) / speed
            item.put("expectedWaitMs",wait).put("armedBoundaryBeyond500ms",wait>500.0)
            // Earlier queued cuts are hints only. They might not be IDRs
            // in the incoming media or might already have reached the codec.
            val lead=app.grandvisor.tiled.ArchiveCameraChange.indexedLeadUs(speed,pinnedIdr && internal || pinnedParent && !internal)
            item.put("pinnedParent",pinnedParent).put("pinnedIdr",pinnedIdr).put("queueLeadUs",lead)
            val earlier=queued.filter { it < cutUs && (it-lead)/1000.0 > positionMs }
            item.put("earlierQueuedCandidates",earlier.size).put("firstEarlierQueuedUs",earlier.minOrNull())
        }
        add(arms,2,item)
    }

    @Synchronized private fun add(list: MutableList<JSONObject>, limit: Int, item: JSONObject) {
        if (list.size < limit) list.add(item) else dropped++
    }

    // Skipping one group then preparing the next is not a matched observation.
    private fun matchedForecasts() = JSONArray().also { rows ->
        for (prediction in estimates) {
            val group = prediction.getInt("group")
            val start = prediction.getDouble("atMs")
            val matches = groups.filter { it.getInt("group")==group && it.getDouble("readyMs") >= start }
            val ready = matches.singleOrNull()
            val row = JSONObject().put("group",group).put("forecastMs",prediction.getLong("forecastMs"))
            if (dropped > 0 || matches.size > 1 || estimates.count { it.getInt("group")==group } != 1)
                row.put("status","AMBIGUOUS")
            else if (ready == null) row.put("status","NO_MATCHING_COMPLETION")
            else {
                val elapsed = ready.getDouble("readyMs") - start
                row.put("status","OBSERVED").put("decisionToReadyMs",elapsed)
                    .put("fetchWallMs",ready.getLong("fetchWallMs"))
                    .put("composeMs",ready.getLong("composeMs")).put("verifyMs",ready.getLong("verifyMs"))
                    .put("elapsedMinusForecastMs",elapsed-prediction.getLong("forecastMs"))
                    .put("insideOriginalWindow",elapsed <= prediction.getLong("usableMs"))
            }
            rows.put(row)
        }
    }

    /** Cumulative milestones measured from intent. Use a separate transfer
     * count so a zero-I/O projection cannot become a zero-ms network sample. */
    private fun videoRequestEvidence(): JSONObject {
        val lanes = JSONObject()
        requestsByLane.forEach { (lane, summary) -> lanes.put(lane.toString(), summary.snapshot()) }
        return videoRequests.snapshot().put("scope", "ALL_VIDEO_LANES").put("byLane", lanes)
            .put("firstVerifiedGroupFromIntentMs", groups.minOfOrNull { it.getDouble("readyMs") } ?: JSONObject.NULL)
    }

    @Synchronized fun snapshot() = JSONObject().put("intent",intent)
        .put("scope","FROM_INTENT_MS_PARALLEL_READS_CLIENT_OBSERVED")
        .put("forecastObservations",matchedForecasts())
        .put("abandonedParents",JSONArray(moved)).put("forecasts",JSONArray(estimates)).put("missedCuts",JSONArray(missed))
        .put("boundaries",JSONArray(boundaries))
        .put("projectionDeclines",JSONArray(projectionDeclines)).put("projectionCommit",projection)
        .put("pickerPlaylistsBeforeApply",pickerParents?.first).put("pickerInitsBeforeApply",pickerParents?.second)
        .put("pickerActivation",pickerActivation)
        .put("pickerPromoted",promotedWarm).put("pickerFragmentsStoredBeforeApply",preparedFragments)
        .put("pickerAllReadyBeforeApply",allReadyBeforeApply)
        .put("verifiedReadinessAtActivation", verifiedReadinessAtActivation)
        .put("pickerFragmentBeforeApply",preparedBeforeApply).put("atIntent",atIntent).put("retention",retention)
        .put("avcPickerStoredBeforeApply",avcPickerSnapshot)
        .put("avcPickerCandidatesBeforeApply",avcPickerSnapshots)
        .put("avcPickerGopBeforeApply",avcPickerGop)
        .put("avcPickerBodiesBeforeApply",avcPickerBodies)
        .put("avcParents", JSONArray(avcParents))
        .put("videoRequestEvidence", videoRequestEvidence())
        .put("reads",JSONArray(reads)).put("groups",JSONArray(groups)).put("arms",JSONArray(arms))
        .put("dropped",dropped)
}
