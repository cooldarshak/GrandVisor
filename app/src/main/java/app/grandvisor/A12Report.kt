package app.grandvisor

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The runner owns the immutable intent time. A delayed Apply, a retry or a new
 * callback may add evidence, never move the start or clear a recorded miss. */
internal object A12Report {
    private const val CEILING = 700_000_000L
    private val token = Regex("[a-zA-Z0-9_. +,-]{1,80}")
    private val observationInputs = arrayOf("intent", "intentNs", "prepNs", "feedCount", "arm", "missed",
        "continuity", "state", "reason", "requestedHeight", "actualHeight")
    private fun String.safe() = takeIf { matches(token) } ?: "REDACTED"
    private fun JSONObject.rows(key: String): List<JSONObject> {
        val array = optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull(array::optJSONObject)
    }
    private fun JSONObject.stopReason() = stopCode("stopReason")

    private fun JSONObject.stopCode(key: String): String? =
        (opt(key) as? String)?.takeIf {
            it.length in 1..64 && it.all { c -> c in 'A'..'Z' || c in '0'..'9' || c=='_' }
        }

    private fun JSONObject.select(keys: String) = JSONObject().also { result ->
        for (key in keys.split(' ')) when (val value = opt(key)) {
            is Number, is Boolean -> result.put(key,value)
            is String -> result.put(key,value.safe())
        }
    }

    internal fun rollingSamples(row: JSONObject, key: String): JSONArray? {
        val input = row.optJSONArray(key) ?: return null
        val (limit, fields) = when (key) {
            "promotions" -> 10 to "driver initial target confirmed elapsedMs status"
            "soak" -> 60 to "position ready decoders heap rx elapsedMs current next"
            else -> return null
        }
        return JSONArray().apply {
            for (i in 0 until minOf(input.length(),limit))
                input.optJSONObject(i)?.let { put(it.select(fields)) }
        }
    }

    private fun JSONObject.windowIds(key: String): JSONArray? {
        val values = optJSONArray(key) ?: return null
        if (values.length() !in 1..10) return null
        val ids = mutableSetOf<Int>()
        for (index in 0 until values.length()) {
            val id = values.opt(index) as? Int ?: return null
            if (id < 0 || !ids.add(id)) return null
        }
        return JSONArray(ids.toList())
    }

    internal fun matchedAtlas(raw: JSONObject?): JSONObject? {
        val rects = raw?.optJSONArray("sampledRects") ?: return null
        if (rects.length() !in 1..24) return null
        val width = raw.opt("atlasWidth") as? Int ?: return null
        val height = raw.opt("atlasHeight") as? Int ?: return null
        if (width !in 1..65536 || height !in 1..65536) return null
        val lanes = raw.opt("lanes") as? String ?: return null
        if (lanes.length !in 3..384) return null
        val ids = mutableSetOf<Int>()
        for (pair in lanes.split(',')) {
            val id = pair.substringBefore(':').toIntOrNull() ?: return null
            val source = pair.substringAfter(':').toIntOrNull() ?: return null
            if (source !in 0 until rects.length() || pair != "$id:$source" || !ids.add(id) || ids.size > 24) return null
        }
        val clean = JSONArray()
        for (i in 0 until rects.length()) {
            val r = rects.optJSONArray(i) ?: return null
            if (r.length() != 4) return null
            val values = (0..3).map { r.opt(it) as? Int ?: return null }
            val (x,y,w,h) = values
            if (w !in 1..width || h !in 1..height || x !in 0..width-w || y !in 0..height-h) return null
            clean.put(JSONArray(values))
        }
        return JSONObject().put("atlasWidth",width).put("atlasHeight",height)
            .put("lanes",lanes).put("sampledRects",clean)
    }

    // A–F receipts keep their own controller counts and step identifiers.
    // Never copy free-form detail, or include this phase in the A12 denominator.
    internal fun cameraManifest(raw:JSONObject):JSONObject {
        val result=raw.select("id state route secure live remote surface coverage sampleWarnings interruptions stopReason restored")
        result.put("steps",JSONArray(raw.rows("steps").map { it.select("step status") }))
        val counts=JSONObject()
        for (controller in listOf("PICKER","DIRECTOR"))
            raw.optJSONObject("coldByController")?.optJSONObject(controller)?.let {
                counts.put(controller,it.select("verified under700 verdict"))
            }
        return result.put("coldByController",counts)
    }

    // The requested arm is a plan, not evidence of where the bytes came from.
    // A7 verifies the network chain but may also see its own early video read
    // used via a cache or join. Preserve those paths separately from cold.
    private fun origin(evidence: JSONObject, prep: Long, same: Boolean): String {
        val a7 = evidence.getJSONObject("a7")
        if (!same || evidence.optInt("dropped") > 0) return "UNKNOWN"
        if (evidence.has("receiver") || a7.opt("senderOnly") != false) return "OWNER_UNVERIFIED"
        val category = a7.optString("category")
        if (category == "MOVING" || category == "INSTALLED") return category
        val intent = evidence.optJSONObject("atIntent") ?: return "UNKNOWN"
        if (intent.optInt("incomingCount",-1) != 1) return "MULTIPLE_OR_REMOVAL"
        val lane = intent.singleIncomingLane()
        if (lane <= 0) return "UNKNOWN"
        val incoming = evidence.rows("reads").filter { it.optInt("lane",-1) == lane }
        val video = incoming.filter { it.optString("role") == "VIDEO" }
        val history = a7.optString("bodyHistory")
        val fetched = incoming.filter { it.optLong("requestId") > 0 &&
            it.optBoolean("completed") && it.optLong("bytes") > 0 }.map { it.optString("role") }.toSet()
        return when {
            incoming.any { it.optString("source") == "JOINED" } -> "JOINED"
            category == "PREPARED" && video.isNotEmpty() && video.all {
                it.optString("source") == "CACHE" && it.optBoolean("completed") && it.optLong("bytes") > 0
            } -> "BODY_RESIDENT"
            video.any { it.optString("source") == "CACHE" } -> "BODY_REUSED"
            category != "FRESH_NETWORK" -> "UNKNOWN"
            history == "REFETCH" -> "REFETCH"
            history != "UNSEEN_IN_EPOCH" || "VIDEO" !in fetched -> "UNKNOWN"
            a7.optBoolean("coldCamera") && a7.optString("missingAtApply") == "MASTER" &&
                prep == 0L && incoming.none { it.has("source") } &&
                fetched.containsAll(listOf("MASTER","VIDEO_PLAYLIST","INIT")) -> "COLD"
            a7.optString("missingAtApply") == "VIDEO" -> "METADATA_AT_APPLY"
            a7.optString("missingAtApply") == "INIT" -> "PLAYLIST_AT_APPLY"
            a7.optString("missingAtApply") == "PLAYLIST" -> "MASTER_AT_APPLY"
            prep > 0L -> "PREWORK"
            else -> "FRESH_BODY_ONLY"
        }
    }

    // Sender times alone form the upper bound. A receipt for a different
    // revision or edit cannot fail (or qualify) the current camera.
    fun receiverBound(receiver:JSONObject?,id:Long,start:Long):Long? {
        if (receiver==null || id<=0 || start<=0) return null
        fun integer(key:String):Long = when(val value=receiver.opt(key)) {
            is Long -> value
            is Int -> value.toLong()
            else -> -1L
        }
        if (integer("intent")!=id || integer("layoutRevision")<=0) return null
        val dispatched=integer("senderDispatchNs")
        val received=integer("senderReceiptNs")
        return if (dispatched>=start && received>=dispatched) received-start else null
    }

    private fun validReceiverMotion(receiver: JSONObject): Boolean {
        fun integer(key: String): Long = when (val value = receiver.opt(key)) {
            is Long -> value
            is Int -> value.toLong()
            else -> -1L
        }
        val firstPts = integer("firstPtsUs")
        val nextPts = integer("nextPtsUs")
        val first = integer("receiverFirstNs")
        val motion = integer("receiverMotionNs")
        val span = integer("senderReceiptNs") - integer("senderDispatchNs")
        return firstPts >= 0 && nextPts > firstPts && nextPts - firstPts <= 1_000_000L &&
            first >= 0 && motion >= first && (motion <= span || motion - span < 1_000_000L)
    }

    fun observe(row: JSONObject, report: JSONObject) {
        if (!row.has("report")) installObservation(row, assess(row, report))
    }

    /** Completed selection snapshots are immutable. Keep the live campaign
     * row on its owner and inspect only detached scalar inputs on the worker. */
    suspend fun observeWhilePlaying(row: JSONObject, report: JSONObject) {
        if (row.has("report")) return
        val inputs = JSONObject()
        for (key in observationInputs) row.opt(key)?.let { inputs.put(key, it) }
        val observation = withContext(Dispatchers.Default) { assess(inputs, report) }
        installObservation(row, observation)
    }

    private fun installObservation(row: JSONObject, observation: JSONObject) {
        if (row.has("report")) return // Duplicate terminal callbacks cannot rewrite evidence.
        val interrupted = row.optString("continuity") == "Fail"
        for (key in observation.keys()) row.put(key, observation.get(key))
        if (interrupted) A12StableWindow.fail(row)
    }

    private fun assess(row: JSONObject, report: JSONObject): JSONObject {
        val observation = JSONObject()
        val start = row.optLong("intentNs",-1)
        val first = report.optLong("firstMovingNs",-1)
        val end = report.optLong("confirmedMovingNs",-1)
        val pts = report.optLong("firstMovingCodecPtsUs",-1)
        val id = row.optLong("intent",-1)
        val a7 = report.optJSONObject("a7") ?: JSONObject()
        val timing = report.optJSONObject("switchTiming") ?: JSONObject()
        val trace = report.optJSONObject("trace")
        val same = id > 0 && report.optLong("intent",-1) == id && report.optLong("id",-1) == id &&
            timing.optLong("intent",-1) == id && a7.optLong("intent",-1) == id
        val evidence = report.select("intent clock outcome tapMonotonicNs firstMovingNs confirmedMovingNs firstMovingCodecEpoch firstMovingAtlasGeneration firstMovingCodecPtsUs confirmedMovingCodecPtsUs frameEvidenceScope")
            .put("pairedReplacement",report.optJSONObject("pairedReplacement")?.let { paired ->
                paired.select("intent revision senderReceiptNs audioHealthy")
                    .put("videoRead",paired.optJSONObject("videoRead")?.select("requestId completedMs bytes"))
                    .put("originRead",paired.optJSONObject("originRead")
                        ?.select("outputVersion lane requestId bytes beginNs endNs protocol"))
            })
            .put("protectedRolling",report.optJSONObject("protectedRolling")?.let { rolling ->
                rolling.select("intent revision epoch firstNs secondNs firstPtsUs secondPtsUs decoderCount audio scope outputVersion")
                    .put("sourceRead",rolling.optJSONObject("sourceRead")?.let { source ->
                        val safe = source.select("outputVersion lane requestId bytes beginNs endNs bodyHistory protocol directMedia")
                        for (key in listOf("manifest","playlist","initialization"))
                            safe.put(key,source.optJSONObject(key)?.select("requestId bytes beginNs endNs"))
                        safe
                    })
            })
            .put("naturalSignal",report.optJSONObject("a6")?.optJSONObject("naturalSignal")
                ?.select("intent detectedNs drivers"))
            .put("removal",report.optJSONObject("removal")?.let { receipt ->
                receipt.select("intent firstNs secondNs atlasGeneration")
                    .put("before", receipt.windowIds("before"))
                    .put("removed", receipt.windowIds("removed"))
                    .put("visible", receipt.windowIds("visible"))
            })
            .put("a7",a7.select("intent category coldCamera bodyHistory missingAtApply freshMetadataAtApply continuityObserved senderOnly decoderCountAtStart decoderCountAtEnd videoDecoderEvents audioTrackEvents audioUnderruns audioErrors choiceToReadMs choiceToNetworkMs choiceToFirstByteMs firstByteToMotionMs transportReadId transportTimingScope"))
            .put("dropped",timing.optInt("dropped") + (trace?.optInt("dropped") ?: 0))
            .put("evicted",trace?.optBoolean("evicted") == true)
            .put("events",trace?.optJSONArray("events"))
            .put("progressiveReaders",JSONArray(trace?.rows("progressiveReaders").orEmpty().take(8).map {
                it.select("reader intent atlas group epoch unitsOffered parentVerified status firstUnitStart firstUnitEndExclusive firstUnitReadyMs firstUnitConsumedMs lastSourceByteMs")
            }))
            .put("progressiveTruncated",trace?.optBoolean("progressiveTruncated") == true)
            .put("submittedProgressiveEpoch",report.opt("submittedProgressiveEpoch") as? Number)
            .put("submittedProgressiveReader",report.opt("submittedProgressiveReader") as? String)
            .put("submittedStage",report.optLong("submittedStageId",-1L) > 0L)
            .put("stagesCreatedProcessWide",trace?.optLong("stagesCreatedProcessWide",-1L))
            .put("cameraQueue",report.optJSONObject("cameraQueue")?.let { queue ->
                queue.select("group armedFromTapNs openedFromTapNs submittedFromTapNs verifiedFromTapNs publishedFromTapNs submittedPtsUs")
                    .put("submittedRead",queue.optJSONObject("submittedRead")?.select("intent group lane requestId bytes prefix"))
            })
            .put("uiWindow",report.optJSONObject("uiWindow")?.select("frames overDeadline lostReports p50Ms p95Ms p99Ms stalls100Ms over500Ms worstNs layoutNs drawNs syncNs commandNs swapNs textureUpdates firstUpdateFromTraceNs maxUpdateGapNs windowCommitCallbackFromTraceNs physicalPresentation"))
            .put("atIntent",timing.optJSONObject("atIntent")?.select("visibleCount incomingCount incomingLane incomingMask laneOrderMismatch incomingAlreadyInstalled pendingPreviouslySelected"))
            .put("picker",timing.optJSONObject("pickerActivation")?.select("choiceNs applyNs choiceToApplyMs applyToTraceMs predecodeAtApply"))
            .put("reads",JSONArray(timing.rows("reads").map {
                it.select("role group lane requestId earlyRequestId workerQueueMs beginNs endNs beginMs endMs storedFromTraceMs waitMs completed source bodyHistory bytes discardedBodyBytes requestOpenNs upstreamInvocationNs firstBodyDeliveredNs beforeUpstreamMs upstreamToFirstByteMs requestToResponseHeadersMs")
            }))
        for (key in listOf("groups","arms","missedCuts","boundaries","forecasts","abandonedParents")) {
            evidence.put(key,JSONArray(timing.rows(key).map {
                it.select("group stage reason fetchWallMs composeMs verifyMs readyMs atMs cutUs rendererReadUs positionUs selectedUs forecastMs usableMs workers expectedWaitMs internal queuedCutCount earlierQueuedCandidates queueLeadUs")
            }))
        }
        val windows = report.optJSONObject("firstMovingFrameByFeed")
        val feeds = JSONArray()
        val requested = report.optJSONArray("requestedSources")
        val intent = evidence.optJSONObject("atIntent")
        val mask = intent?.optInt("incomingMask",-1) ?: -1
        val count = requested?.length() ?: 0
        val mapped = same && count in 1..10 && mask in 1 until (1 shl count) &&
            intent != null && !intent.optBoolean("laneOrderMismatch") &&
            mask.countOneBits()==intent.optInt("incomingCount",-1) &&
            evidence.optInt("dropped")==0 && a7.opt("senderOnly")==false && !report.has("receiver")
        val byLane = if (mapped) evidence.rows("reads").groupBy { it.optInt("lane",-1) } else emptyMap()
        val movingTimes = mutableListOf<Long>()
        for (i in 0 until (requested?.length() ?: 0)) {
            val label = requested?.optString(i).orEmpty()
            val frame = windows?.optJSONObject(label)
            val feed=(frame?.select("firstNs secondNs programmePtsUs atlasGeneration codecEpoch") ?: JSONObject())
                .put("source",label.safe()).put("lane",i)
            feeds.put(feed)
            if (!mapped || (mask and (1 shl i))==0) continue
            val video=byLane[i].orEmpty().filter { it.optString("role")=="VIDEO" }
            // A transfer describes observed work, never a claim about which
            // body reached the display. Keep mixed origins and failed reads.
            val origins=video.map { read ->
                when {
                    read.optBoolean("completed") && read.optLong("bytes")>0 -> when {
                        read.optString("source")=="CACHE" -> "CACHE"
                        read.optString("source")=="JOINED" -> "JOINED"
                        !read.has("source") && read.optLong("requestId")>0 -> "NETWORK"
                        else -> "UNKNOWN"
                    }
                    else -> "INCOMPLETE"
                }
            }.distinct()
            feed.put("incoming",true).put("videoOrigins",JSONArray(origins))
            val moved=feed.optLong("secondNs",-1)
            if (start>0 && feed.optLong("firstNs",-1) in start until moved && moved<=end &&
                feed.optLong("codecEpoch",-1)>=0 && feed.optLong("codecEpoch")==report.optLong("firstMovingCodecEpoch",-1) &&
                feed.optLong("atlasGeneration",-1)>=0 && feed.optLong("atlasGeneration")==report.optLong("firstMovingAtlasGeneration",-1)) {
                movingTimes.add(moved-start)
            }
        }
        if (mapped && movingTimes.isNotEmpty()) {
            evidence.put("firstIncomingMotionNs",movingTimes.minOrNull())
            if (movingTimes.size==mask.countOneBits()) evidence.put("lastIncomingMotionNs",movingTimes.maxOrNull())
        }
        observation.put("report",evidence.put("feeds",feeds))
        val hasReceiver = report.has("receiver")
        val receiver = report.optJSONObject("receiver")?.select(
            "intent layoutRevision senderDispatchNs senderReceiptNs senderElapsedMs decisionReceiptNs receiverFirstNs receiverMotionNs firstPtsUs nextPtsUs videoDecoders underruns drops sameDecoder audioEnabled")
        report.optJSONObject("receiver")?.let { raw ->
            when (raw.optString("audioEvidence")) {
                "CONFIGURATION_ONLY" -> receiver?.put("audioEvidence","CONFIGURATION_ONLY")
                "RECEIVER_SINK" -> raw.optString("audioSinkProgress").takeIf {
                    it in setOf("ADVANCING","UNVERIFIED","OWNER_CHANGED","DISRUPTION","NO_PROGRESS")
                }?.let { receiver?.put("audioEvidence","RECEIVER_SINK")?.put("audioSinkProgress",it) }
            }
        }
        receiver?.put("matchedAtlas",matchedAtlas(report.optJSONObject("receiver")?.optJSONObject("matchedAtlas")))
        if (hasReceiver) evidence.put("receiver", receiver ?: JSONObject())
        val upper = if (same) receiverBound(receiver,id,start) else null
        observation.put("upperBoundNs",upper)
        val receiverMotionValid = upper != null && receiver != null && validReceiverMotion(receiver)
        val pair = !hasReceiver && same && start > 0 && report.optString("clock") == "MONOTONIC" &&
            report.optString("outcome") == "MOVING_REQUESTED_ATLAS" && a7.opt("senderOnly") == false &&
            report.optLong("tapMonotonicNs") in start..first && end > first && pts >= 0 &&
            report.optLong("confirmedMovingCodecPtsUs",-1) > pts
        val displayed = pair && report.optString("frameEvidenceScope")=="EGL_COMPOSITOR_TIMESTAMP"
        val moving = displayed && completeA12Feeds(evidence,row.optInt("feedCount"),start)
        val submitted = pair && report.optString("frameEvidenceScope")=="TEXTURE_VIEW_SWAP_SUBMISSION"
        // TextureView gives a lower bound only. A late submission proves a miss.
        // A fast submission cannot prove presentation.
        if (row.optString("arm") == "ROLLING") observation.put("motionReceipt", submitted || moving || receiverMotionValid)
        if (submitted) observation.put("submissionNs",end-start)
        val category = a7.optString("category")
        // Sender-side residency does not establish receiver-side residency.
        val limit = if (hasReceiver || row.optString("arm") == "ROLLING") CEILING else when (category) {
            "MOVING" -> 100_000_000L
            "PREPARED" -> 300_000_000L
            else -> CEILING
        }
        val prep = row.optLong("prepNs",-1)
        val origin = origin(evidence,prep,same)
        observation.put("origin",origin)
        val elapsed = end - start
        val late = (displayed || submitted) && (elapsed >= limit || category != "MOVING" && prep >= CEILING - elapsed) ||
            receiverMotionValid && receiver?.optLong("receiverMotionNs",-1)?.let { it >= limit } == true
        val interrupted = row.optString("continuity") == "Fail" ||
            receiver != null && upper != null && (receiver.optInt("videoDecoders") > 1 ||
            receiver.optInt("underruns") > 0 || receiver.optInt("drops") > 0 || receiver.opt("sameDecoder")==false) ||
            !hasReceiver && same && (listOf("audioUnderruns","audioErrors","videoDecoderEvents","audioTrackEvents")
            .any { a7.optLong(it) > 0 } || listOf("decoderCountAtStart","decoderCountAtEnd").any { a7.optInt(it) > 1 })
        val failed = when {
            row.optBoolean("missed") || late -> "DEADLINE"
            row.optString("state") == "FAIL" -> row.optString("reason","FAILED")
            interrupted -> "CONTINUITY"
            same && report.optString("outcome") in setOf("TIMEOUT","FAILED","PLAYBACK_ERROR") -> report.optString("outcome")
            moving && row.optInt("requestedHeight") > 0 && row.optInt("actualHeight") > 0 &&
                row.optInt("requestedHeight") != row.optInt("actualHeight") -> "QUALITY_MISMATCH"
            else -> null
        }
        val gap = when {
            !same -> "INTENT_MISMATCH"
            hasReceiver && upper == null -> "RECEIVER_IDENTITY_OR_CLOCK"
            receiver != null && !receiverMotionValid -> "RECEIVER_MOTION_PAIR"
            receiver != null -> "RECEIVER_UPPER_BOUND_ONLY"
            submitted -> "SUBMISSION_ONLY"
            displayed && !moving -> "INCOMPLETE_FEEDS"
            !moving -> "MISSING_DISPLAY_PAIR"
            evidence.optBoolean("evicted") -> "TRACE_EVICTED"
            evidence.optInt("dropped") > 0 -> "TRUNCATED"
            evidence.optBoolean("progressiveTruncated") -> "PROGRESSIVE_TRUNCATED"
            a7.opt("continuityObserved") != true -> "CONTINUITY_UNVERIFIED"
            prep < 0 -> "PREPARATION_UNKNOWN"
            row.optString("arm") == "COLD" && origin != "COLD" -> "COLD_UNVERIFIED"
            row.optString("arm") == "RESIDENT" && origin != "BODY_RESIDENT" -> "RESIDENCY_UNVERIFIED"
            else -> null
        }
        if (moving) {
            observation.put("elapsedNs",elapsed)
            evidence.put("timeline",timeline(start,end,evidence.rows("reads")))
        }
        observation.put("timing",when {
            row.optBoolean("missed") || late -> "Fail"
            !moving || prep < 0 -> "Open"
            else -> "Pass"
        }).put("evidence",gap ?: "DISPLAY_OBSERVED")
        return observation.put("limitNs",limit).put("continuity",when {
            interrupted -> "Fail"
            moving && a7.optBoolean("continuityObserved") -> "Observed"
            else -> "Open"
        }).put("state",when {
            failed != null -> "FAIL"
            gap != null -> "OPEN"
            else -> "OBSERVED"
        }).put("reason",failed ?: gap ?: "DISPLAY_OBSERVED")
    }

    // Partition the original interval, counting overlapping reads only once.
    // A read in flight is activity, not necessarily a dependency of publication.
    private fun timeline(start: Long, end: Long, reads: List<JSONObject>): JSONArray {
        val edges = sortedMapOf<Long,Int>(start to 0, end to 0)
        for (read in reads) {
            val begin = read.optLong("beginNs",-1)
            val finish = read.optLong("endNs",-1)
            val a = maxOf(start,begin)
            val b = minOf(end,finish)
            if (begin < 0 || b <= a) continue
            edges[a] = (edges[a] ?: 0) + 1
            edges[b] = (edges[b] ?: 0) - 1
        }
        val spans = JSONArray()
        var last = start
        var active = 0
        for ((at,delta) in edges) {
            if (at > last) spans.put(JSONObject().put("fromNs",last-start).put("toNs",at-start).put("reads",active))
            last = at
            active += delta
        }
        return spans
    }

    private fun JSONObject.cell() = listOf(optString("surface"),optString("route"),
        if (optBoolean("secure")) "protected" else "clear",if (optBoolean("live")) "live" else "replay").joinToString(" ")

    fun matrix(run: JSONObject) = A12Coverage(run).apply { include(run) }.matrix()

    private fun distribution(times: List<Long>): String {
        if (times.isEmpty()) return "No confirmed motion"
        val t = times.sorted()
        fun p(percent: Int) = t[(t.size*percent+99)/100-1]
        val median = (t[(t.size-1)/2]/2.0 + t[t.size/2]/2.0)
        return "ns best ${t.first()} · median $median · p95 ${p(95)} · p99 ${p(99)} · max ${t.last()}"
    }

    fun summary(run: JSONObject, history: Sequence<JSONObject> = sequenceOf(run)): String {
        val coverage = A12Coverage(run)
        for (part in history) coverage.include(part)
        return summary(run,coverage)
    }

    private fun summary(run: JSONObject, coverage: A12Coverage): String = buildString {
        val recorded = run.rows("attempts")
        val all = coverage.checkpointReceipts(run,recorded)
        val rows = all.filter { it.optBoolean("initiated") }
        val times = rows.mapNotNull { (it.opt("elapsedNs") as? Number)?.toLong() }
        appendLine("A12 ${run.optString("id")} · ${run.cell()}")
        run.stopReason()?.let { appendLine("A12 stop · $it") }
        run.stopCode("stopControl")?.let { appendLine("Playback control · $it") }
        if (run.optInt("networkResumes")>0) appendLine("Network resumes · ${run.optInt("networkResumes")}")
        run.optJSONObject("a11")?.let { follow ->
            val separate = cameraManifest(follow)
            appendLine("A–F · ${separate.optString("state")} · ${separate.optString("coverage","No coverage")} · restored ${separate.optString("restored","unknown")}")
            separate.optString("stopReason").takeIf { it.isNotBlank() }?.let { appendLine("A–F stop · $it") }
            separate.rows("steps").forEach { appendLine("${it.optString("step")} · ${it.optString("status")}") }
        }
        appendLine("Current checkpoint · part ${run.optInt("part")}")
        for (control in run.rows("hudControls")) {
            val hud = when (control.optInt("hud",-1)) {
                0 -> "Main only"
                1 -> "Map"
                2 -> "Tower"
                3 -> "Map and tower"
                else -> "Unknown HUD"
            }
            appendLine("$hud · ${control.optString("scope")} · ${control.optString("frames","?")} frames · " +
                "${control.optString("lostReports","?")} lost window reports")
            if (run.optBoolean("remote")) {
                val owner = control.optJSONObject("receiverControl")
                appendLine("Receiver · ${owner?.optString("status") ?: "UNAVAILABLE"} · " +
                    "${owner?.optString("frames","?") ?: "?"} frames · ${owner?.optString("drops","?") ?: "?"} dropped · " +
                    "audio ${owner?.optString("audio") ?: "UNAVAILABLE"} · HUD drawing unverified")
            }
        }
        for (loss in run.rows("traceLoss")) {
            appendLine("Process counters · ${loss.optLong("terminal")} terminal callbacks · " +
                "${loss.optLong("evictedIntents")} histories evicted · ${loss.optLong("evictedEvents")} events evicted · " +
                "${loss.optLong("droppedEvents")} events lost · ${loss.optLong("droppedReaders")} reader records lost")
        }
        val progressive = rows.filter { it.optString("experiment") in setOf("E2","E6") }
        if (progressive.isNotEmpty()) {
            appendLine("Progressive delivery · Media3 complete first unit against last source byte · elapsedRealtime ms")
            for ((status, attempts) in progressive.groupBy { it.optString("progressiveDelivery","UNAVAILABLE") }) {
                val moving = attempts.count { it.has("elapsedNs") && it.optJSONObject("report")
                    ?.optJSONObject("cameraQueue")?.optLong("publishedFromTapNs",-1L)?.let { ns -> ns >= 0L } == true }
                appendLine("$status · ${attempts.size} attempts · $moving with queue publication and confirmed motion")
            }
            val reports = progressive.mapNotNull { it.optJSONObject("report") }
            val readers = reports.flatMap { it.rows("progressiveReaders") }
            val events = reports.flatMap { it.rows("events") }
            appendLine("Stages created during attempts (process-wide) ${reports.sumOf { it.optLong("stagesCreatedProcessWide").coerceAtLeast(0L) }} · " +
                "bound ${events.count { it.optString("step") == "prefixStageBound" }} · " +
                "no matching stage ${events.count { it.optString("step") == "prefixStageWindowMiss" }} · " +
                "adoption declined ${events.count { it.optString("step") == "prefixStageAdoptionDeclined" }} · " +
                "unclassified legacy fallbacks ${events.count { it.optString("step") == "prefixStageFallback" }} · " +
                "submitted ${reports.count { it.optBoolean("submittedStage") }} · " +
                "first units published ${events.count { it.optString("step") == "prefixUnitPublished" }} · " +
                "whole-parent readers ${readers.count { it.optString("status") == "WHOLE_PARENT" }}")
        }
        appendLine("Initiated ${rows.size} · confirmed ${times.size} · missing ${rows.size-times.size}")
        appendLine("Failed ${all.count { it.optString("state")=="FAIL" || it.optBoolean("missed") }} · interrupted ${all.count { it.optString("state")=="INTERRUPTED" }}")
        appendLine(listOf("REJECTED","SUPERSEDED","TIMEOUT").joinToString(" · ") { key ->
            "$key ${all.count { it.optString("reason").endsWith(key) || it.optString("state")==key || it.optJSONObject("report")?.optString("outcome")==key }}"
        })
        appendLine("Below 100 / 300 / 700 ms · " + listOf(100,300,700).joinToString(" / ") { m -> times.count { it < m*1_000_000L }.toString() })
        appendLine("700 to <1000 ms ${times.count { it in CEILING until 1_000_000_000L }} · ≥1000 ms ${times.count { it >= 1_000_000_000L }}")
        appendLine("Timing · " + listOf("Pass","Fail","Open").joinToString(" · ") { verdict ->
            "$verdict " + rows.count { (if (it.optBoolean("missed")) "Fail" else it.optString("timing","Open")) == verdict }
        })
        appendLine("Intent " + distribution(times))
        for ((origin,group) in rows.groupBy { it.optString("origin","UNKNOWN") }.toSortedMap()) {
            val observed = group.mapNotNull { (it.opt("elapsedNs") as? Number)?.toLong() }
            appendLine("Origin $origin · ${group.size} initiated · ${observed.size} confirmed · " + distribution(observed))
        }
        val submissions=rows.mapNotNull { (it.opt("submissionNs") as? Number)?.toLong() }
        if (submissions.isNotEmpty()) {
            appendLine("TextureView submissions only · display unverified · "+distribution(submissions))
            appendLine("Already late at submission · "+rows.count {
                val ns = it.optLong("submissionNs",-1)
                ns >= 0 && (ns >= it.optLong("limitNs",CEILING) ||
                    it.optString("origin") != "MOVING" && it.optLong("prepNs",-1) >= CEILING-ns)
            })
        }
        appendLine("With preparation " + distribution(rows.mapNotNull {
            if (it.has("elapsedNs") && it.optLong("prepNs",-1) >= 0 && it.optString("origin") != "MOVING")
                it.optLong("elapsedNs")+it.optLong("prepNs") else null
        }))
        val remote = rows.filter { it.optJSONObject("report")?.has("receiver")==true }.mapNotNull { (it.opt("upperBoundNs") as? Number)?.toLong() }
        if (remote.isNotEmpty()) {
            appendLine("Sender receipt upper bound · " + distribution(remote))
            appendLine("Includes return transport · receiver presentation unverified · ${remote.count { it >= CEILING }} late receipts")
            val local = rows.filter { it.has("upperBoundNs") }.mapNotNull {
                it.optJSONObject("report")?.optJSONObject("receiver")?.takeIf(::validReceiverMotion)
                    ?.optLong("receiverMotionNs")
            }
            appendLine("Receiver-local interval · " + distribution(local))
        }
        val first = all.firstOrNull { it.optString("state")=="FAIL" || it.optBoolean("missed") }
        val worst = rows.filter { it.has("elapsedNs") }.maxByOrNull { it.optLong("elapsedNs") }
        for ((title,row) in listOf("First failure" to first,"Worst" to worst,"First gap" to all.firstOrNull { it.optString("state")=="OPEN" })) {
            if (row == null) continue
            val receipt = row.optJSONObject("report")
            val local = receipt?.takeIf { row.has("upperBoundNs") }?.optJSONObject("receiver")
                ?.takeIf(::validReceiverMotion)?.optLong("receiverMotionNs") ?: -1L
            val elapsed = row.optLong("elapsedNs",row.optLong("submissionNs",local))
            val prep = if (row.optString("origin")=="MOVING" || local >= 0) 0L else row.optLong("prepNs")
            val over = when {
                elapsed < 0 || local in 0L until CEILING -> "unknown"
                local >= CEILING -> "at least ${local-CEILING} ns"
                else -> "${maxOf(0L,elapsed-row.optLong("limitNs",CEILING),elapsed+prep-CEILING)} ns"
            }
            appendLine("$title · ${row.optString("experiment")} #${row.optInt("index")} ${row.optString("reason")} · over $over")
            appendLine("${row.optString("driver","?")} → ${row.optString("actualDriver","?")} · ${row.optInt("feedCount")} feeds · ${row.optString("requestedHeight","?")} → ${row.optString("actualHeight","?")}p")
            appendLine("Intent → first → second ns · ${row.optString("intentNs","?")} → ${receipt?.optString("firstMovingNs","?")} → ${receipt?.optString("confirmedMovingNs","?")}")
            val picker = receipt?.optJSONObject("picker")
            if (picker != null && picker.has("choiceNs") && picker.has("applyNs"))
                appendLine("Choice to Apply ${picker.optLong("applyNs")-picker.optLong("choiceNs")} ns")
            val reads = receipt?.rows("reads").orEmpty()
            appendLine("${reads.size} reads · ${reads.count { it.opt("completed")==false }} failed · continuity ${row.optString("continuity","Open")}")
            val spans = receipt?.rows("timeline").orEmpty()
            val idle = spans.filter { it.optInt("reads")==0 }.sumOf { it.optLong("toNs")-it.optLong("fromNs") }
            if (spans.isNotEmpty()) appendLine("Reads active ${elapsed-idle} ns · unattributed $idle ns")
            val investigate = when (row.optString("experiment")) {
                "E1" -> "residency, assembly and queue"
                "E2" -> "first usable range and adoption"
                "E3" -> "offer and metadata dependencies"
                "E4" -> "detection and publication waits"
                "E5" -> "retained lane work and geometry"
                else -> "entry phase and renderer lead"
            }
            appendLine("Check $investigate")
            for (lane in receipt?.rows("feeds").orEmpty()) {
                appendLine("${lane.optString("source")} · second frame ns ${lane.optString("secondNs","?")}")
            }
        }
        val plan = run.rows("plan")
        val observed = rows.filter { it.optString("state")=="OBSERVED" }.map { it.optInt("index") }
            .filter { it in plan.indices }.toSet()
        appendLine("Observed cases ${observed.size}/${plan.size} · remaining ${plan.size-observed.size}")
        appendLine("Restored ${run.optBoolean("restored")} · coverage open · independent sessions and owner proof required")
        appendLine("Structured A12 logs only · dropped events ${recorded.sumOf { it.optJSONObject("report")?.optInt("dropped") ?: 0 }}")
        appendLine("Route · E1 / E2 / E3 / E4 / E5 / E6")
        append(coverage.progress())
        val grid = coverage.matrix()
        for (key in grid.keys().asSequence().sorted()) appendLine(key + " · " +
            (1..6).joinToString(" / ") { grid.getJSONObject(key).getString("E$it") })
    }

    /** One outer launch can checkpoint many qualification rounds. Export
     * once on exit, even if cancellation landed between two rounds. Never
     * publish the preceding sweep after a rejected start or failed resume. */
    class AutoPublication {
        private var latest:String?=null

        fun committed(run:JSONObject) { latest=run.getString("id") }

        fun finish(journal:A12Journal, publish:(JSONObject,Sequence<JSONObject>)->Unit):Boolean {
            val id=latest ?: return false
            latest=null
            val saved=checkNotNull(journal.load())
            check(saved.getString("id")==id)
            publish(saved,journal.history(saved))
            return true
        }
    }

    // Export only structured A12 receipts. Raw system logs may contain secrets
    // from outside the run. Rotate at row boundaries and verify every byte.
    fun export(context: Context, run: JSONObject, history: Sequence<JSONObject> = sequenceOf(run)): Uri {
        val id = java.util.UUID.fromString(run.getString("id")).toString()
        return BenchmarkPublication.writeA12(context,"GrandVisor-A12-$id.zip") { stream ->
            writeArchive(stream,run,history)
        }
    }

    internal fun writeArchive(stream:java.io.OutputStream,run:JSONObject,history:Sequence<JSONObject>) {
        val id=java.util.UUID.fromString(run.getString("id")).toString()
        val coverage=A12Coverage(run)
        // ZIP encodes local wall time. A fixed local DOS date keeps identical
        // reports byte-identical even after a timezone change or process death.
        val archiveTime=java.util.GregorianCalendar(2000,0,1,12,0,0).timeInMillis
        ZipOutputStream(stream.buffered()).use { zip ->
            fun write(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name).apply { time=archiveTime })
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            val manifests = JSONArray()
            for (checkpoint in history) {
                if (!coverage.include(checkpoint)) continue
                val serial = java.util.UUID.fromString(checkpoint.getString("id")).toString()
                val prefix = "runs/$serial-${checkpoint.optInt("part")}/"
                val manifest = checkpoint.select("id part series session surface route secure live remote owner ownerMode qualification device build sourceSha content main seed state restored frames single round candidate")
                    .put("schema",1).put("logScope","A12_STRUCTURED_ONLY")
                    .put("progressiveScope","MEDIA3_COMPLETE_FIRST_UNIT")
                    .put("progressiveClock","ELAPSED_REALTIME_MS")
                    .put("progressiveEnd","LAST_SOURCE_BYTE_ALL_LANES")
                    .put("plan",JSONArray(checkpoint.rows("plan").map { it.select("experiment arm operation feedCount round phase candidate") }))
                checkpoint.stopReason()?.let { manifest.put("stopReason",it) }
                checkpoint.stopCode("stopControl")?.let { manifest.put("stopControl",it) }
                (checkpoint.opt("networkResumes") as? Int)?.let { manifest.put("networkResumes",it) }
                (checkpoint.opt("includeCameraSuite") as? Boolean)?.let { manifest.put("includeCameraSuite",it) }
                manifest.put("traceLoss",JSONArray(checkpoint.rows("traceLoss").map {
                    it.select("scope process terminal evictedIntents evictedTerminal evictedEvents evictedThrough lateAfterEviction lateFinalizations droppedEvents droppedReaders")
                }))
                manifest.put("hudControlGap",checkpoint.optString("hudControlGap").safe())
                    .put("hudControls",JSONArray(checkpoint.rows("hudControls").map {
                        it.select("hud scope elapsedNs positionMs cpuMs thermal faults stable frames overDeadline lostReports p50Ms p95Ms p99Ms stalls100Ms over500Ms worstNs")
                            .put("receiverControl",it.optJSONObject("receiverControl")?.select(
                                "scope status samples audio hudDraw presentation observationMs firstReceiverMs lastReceiverMs firstArrivalMs lastArrivalMs firstFrames lastFrames firstDrops lastDrops decoders firstSequence lastSequence missingSequences frames drops underruns sinkErrors trackEvents"))
                    }))
                checkpoint.optJSONObject("a11")?.let { manifest.put("a11",cameraManifest(it)) }
                val rows = checkpoint.rows("attempts")
                val logs = JSONArray()
                for ((index,part) in rows.chunked(50).withIndex()) {
                    val name = "events-$index.jsonl"
                    logs.put(name)
                    write(prefix+name,part.joinToString("\n",postfix="\n") { row ->
                        row.select("cacheTarget readyBefore exactReady exactNext coverageKnown currentMask nextMask labelsResolved coverageWaitMs motionReceipt soakMs experiment arm operation feedCount round phase jitterMs index ordinal driver controller intentNs intent elapsedNs submissionNs partialIntent partialSubmissionNs prepNs limitNs origin initiated state reason cameraFailure missed requestedHeight actualHeight timing evidence continuity phaseIndexed phaseReady actualPhase offsetUs entryUs entryEndUs entryFrames readyNs startupReadyMs startupOwnerNs startupPictureNs startupAudioReadyNs startupVideoUs startupAudioUs injected process actualDriver positionMs session candidate setupNs attemptCpuMs attemptWallNs pssKb thermal decoders map tower bufferMs upperBoundNs progressiveDelivery networkEpoch programmeHeight speedMilli")
                            .put("promotions", rollingSamples(row,"promotions"))
                            .put("soak", rollingSamples(row,"soak"))
                            .put("liveClock", row.optJSONObject("liveClock")
                                ?.select("scope baseMs samplePositionMs sampleAgeMs programmeUtcMs"))
                            .put("receiverPhaseSample", row.optJSONObject("receiverPhaseSample")?.let { sample ->
                                sample.select("scope samplePositionMs sampleAgeMs roundTripMs lowerPositionMs upperPositionMs submissionUs frameEpoch")
                                    .put("index", sample.optJSONObject("index")
                                        ?.select("scope entryUs entryEndUs entryFrames phase controllerOriginMs programmeBaseMs"))
                            })
                            .put("naturalSignal", row.optJSONObject("naturalSignal")?.select("intent detectedNs drivers"))
                            .put("expectedRemovedIds", row.windowIds("expectedRemovedIds"))
                            .put("report",row.optJSONObject("report")).put("run",serial).toString()
                    })
                }
                manifest.put("logs",logs).put("attemptCount",rows.size)
                    .put("truncated",rows.any { row ->
                        val receipt = row.optJSONObject("report")
                        (receipt?.optInt("dropped") ?: 0) > 0 || receipt?.optBoolean("progressiveTruncated") == true
                    })
                manifests.put(prefix)
                write(prefix+"manifest.json",manifest.toString())
            }
            write("summary.txt",summary(run,coverage))
            write("matrix.json",coverage.matrix().toString())
            write("strata.json",coverage.detail().toString())
            write("manifest.json",JSONObject().put("schema",2).put("id",id).put("runs",manifests).toString())
        }
    }

    fun share(context: Context, uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM,uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send,"Share A12 evidence").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
