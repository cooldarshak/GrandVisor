package app.grandvisor

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal class PlanA25CampaignDeadline : CancellationException("Plan A2.6 measurement deadline reached")

internal object PlanA25CampaignDisposition {
    const val BUDGET = "MEASUREMENT_DEADLINE"
    const val NOT_RUN_BUDGET = "NOT_RUN_BUDGET"
    const val INTERRUPTED_BUDGET = "INTERRUPTED_BUDGET"

    fun finalizePhases(
        report: JSONObject,
        timelineOrder: List<Boolean>,
        hudNames: List<String>,
        actionCount: Int,
        reason: String,
    ) {
        fun finishRows(key: String, identities: List<JSONObject>, id: String) {
            val rows = report.optJSONArray(key) ?: JSONArray().also { report.put(key, it) }
            for (identity in identities) {
                val existing = (0 until rows.length()).mapNotNull(rows::optJSONObject)
                    .firstOrNull { it.opt(id) == identity.get(id) }
                if (existing == null) {
                    val prior = report.optJSONArray("previouslyObservedContinuity") ?: JSONArray()
                    val observedEarlier = if (key == "continuity") (0 until prior.length()).any { prior.opt(it) == identity.get(id) }
                        else report.optBoolean("hudPreviouslyObserved")
                    rows.put(identity.put("result", when {
                        observedEarlier -> "OBSERVED_IN_PREVIOUS_RUN"
                        reason == BUDGET -> NOT_RUN_BUDGET
                        else -> "NOT_RUN"
                    }).put("reason", if (observedEarlier) "SEE_PREVIOUS_RUN_REPORT" else reason))
                } else if (!existing.has("result")) {
                    existing.put("result", if (reason == BUDGET) INTERRUPTED_BUDGET else "INCOMPLETE")
                        .put("reason", reason)
                    if (key == "continuity") existing.put("actionEnd", actionCount)
                }
            }
        }
        report.optJSONObject("mapGeometry")?.takeIf{it.optString("result")=="IN_PROGRESS"}
            ?.put("result",if(reason==BUDGET)INTERRUPTED_BUDGET else "INCOMPLETE")?.put("reason",reason)
        val rendition = report.optJSONObject("exactRenditionTransition") ?: JSONObject()
            .put("sourceHeight",1080).put("requestedHeight",540).put("feedCount",4)
            .put("result",if(reason==BUDGET)NOT_RUN_BUDGET else "NOT_RUN").put("reason",reason)
            .also { report.put("exactRenditionTransition",it) }
        if (rendition.optString("result") == "IN_PROGRESS") rendition
            .put("result",if(reason==BUDGET)INTERRUPTED_BUDGET else "INCOMPLETE").put("reason",reason)
        finishRows("continuity", timelineOrder.mapIndexed { index, candidate ->
            JSONObject().put("index", index).put("candidate", candidate)
        }, "index")
        if (hudNames.isNotEmpty()) finishRows(
            "baselineWindows", hudNames.map { JSONObject().put("name", it) }, "name"
        )
    }
}

/** Correlates a rapid request's one exact dispatch with advancing output on its committed atlas. */
internal class PlanA22RapidSeekEvidence(private val targetMs: Long, private val protection: String) {
    data class Frame(
        val owner: Any,
        val generation: Long,
        val source: app.grandvisor.scene.SelectionSwapEvidence.Target,
        val protection: String,
        val serial: Long,
        val firstCodecPositionMs: Long,
        val firstCodecElapsedMs: Long,
        val count: Int,
        val positionMs: Long,
        val elapsedMs: Long,
    )

    val report = JSONObject().put("seekTargetMs",targetMs)
        .put("seekDispatchObserved",false).put("admitted",false)
        .put("compositionPreparationObserved",false).put("seekIssued",false)
    private var first: Frame? = null

    fun recordAdmission(admitted: Boolean, prepared: Boolean, seekIssued: Boolean) {
        report.put("admitted",admitted).put("compositionPreparationObserved",prepared).put("seekIssued",seekIssued)
    }

    fun recordDispatch(delta: Long, target: Long) {
        report.put("seekDispatchObserved",delta == 1L && target == targetMs)
    }

    fun observeFrame(frame: Frame?): Boolean {
        if (frame == null || !report.getBoolean("seekDispatchObserved") || frame.protection != protection ||
            frame.serial < 0L || frame.count < 0 || frame.firstCodecElapsedMs > frame.elapsedMs ||
            !PlanSTransitionEvidence.positionMatches(targetMs,frame.firstCodecPositionMs,frame.firstCodecElapsedMs) ||
            !PlanSTransitionEvidence.positionMatches(targetMs,frame.positionMs,frame.elapsedMs)) {
            first = null
            clearMotion()
            return false
        }
        val baseline = first
        if (baseline == null || baseline.owner !== frame.owner || baseline.generation != frame.generation ||
            baseline.source != frame.source || baseline.serial != frame.serial || frame.count < baseline.count) {
            first = frame
            clearMotion()
            report.put("videoProtection",protection).put("firstPositionMs",frame.positionMs)
                .put("firstElapsedMs",frame.elapsedMs)
            return false
        }
        if (frame.count <= baseline.count || frame.positionMs <= baseline.positionMs || frame.elapsedMs <= baseline.elapsedMs)
            return false
        report.put("lastPositionMs",frame.positionMs).put("lastElapsedMs",frame.elapsedMs)
            .put("renderedDelta",frame.count-baseline.count)
        return PlanA22Resume.rapidVerified(report,protection)
    }

    private fun clearMotion() {
        for (key in listOf("firstPositionMs","firstElapsedMs","lastPositionMs","lastElapsedMs","renderedDelta"))
            report.remove(key)
    }
}

/** One-click campaign inventory; never counts an unsupported test as a pass. */
internal enum class PlanA22CampaignMode(val label:String,val budgetMs:Long,val continuityRepetitions:Int) {
    QUICK("Quick",10*60_000L,1),
    QUALIFICATION("A3.1 qualification",10*60_000L,1),
    COMPLETE("Complete",20*60_000L,3),
    EXTENDED("Extended",120*60_000L,3);

    fun pairs(seed:Long):List<PlanA2AutomaticSchedule.Pairing> {
        val rng=java.util.Random(seed)
        val all=(PlanA2AutomaticSchedule.focusedA3Factors.map{it to 4}+
            PlanA2AutomaticSchedule.residualA2Pairs).distinct()
        val selected = when (this) {
            QUICK -> all.filter { it.first in setOf(
                PlanA2AutomaticSchedule.Factor.SELECTION_CANDIDATE,
                PlanA2AutomaticSchedule.Factor.SCHEDULER_SHADOW,
                PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE) }
            QUALIFICATION -> all.filter { (factor, _) ->
                factor in PlanA2AutomaticSchedule.focusedA3Factors ||
                    factor == PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE
            }
            else -> all
        }
        val ordered=if(this==COMPLETE)selected.sortedBy { (factor,count) ->
            when (factor) {
                PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE -> 0
                PlanA2AutomaticSchedule.Factor.ATLAS, PlanA2AutomaticSchedule.Factor.INSTANCING -> 1
                PlanA2AutomaticSchedule.Factor.DESCRIPTOR_ONLY -> if(count==8)1 else 3
                PlanA2AutomaticSchedule.Factor.ROW_OFFSCREEN, PlanA2AutomaticSchedule.Factor.SELECTION_SHADOW,
                PlanA2AutomaticSchedule.Factor.MAP_POSE, PlanA2AutomaticSchedule.Factor.SCHEDULER_SHADOW -> 2
                else -> 3
            }
        } else selected
        val first=ordered.map{(factor,count)->PlanA2AutomaticSchedule.Pairing(factor,count,rng.nextBoolean())}
        return if(this!=EXTENDED)first else first+
            first.map{it.copy(comparisonFirst=!it.comparisonFirst,repetition=1)}+
            first.map{it.copy(repetition=2)}
    }

    val measurementLeadMs get()=if(this==COMPLETE || this==QUALIFICATION)2_000L else 5_000L

    fun timelineOrder():List<Boolean> = (0 until continuityRepetitions).flatMap{
        if(it%2==0)listOf(false,true) else listOf(true,false)
    }
    fun coverage(report: JSONObject, rows: JSONArray, comparisons: JSONArray = JSONArray()): JSONObject {
        val attempts = (0 until rows.length()).mapNotNull(rows::optJSONObject)
        val continuity = report.optJSONArray("continuity") ?: org.json.JSONArray()
        val baseline = report.optJSONArray("baselineWindows") ?: org.json.JSONArray()
        val focused = report.optBoolean("focusedFollowUp")
        val historicalIds = listOf(report.optJSONArray("historicalPairIds"),
            report.optJSONObject("focusedBaseline")?.optJSONArray("pairIds")).flatMap { ids ->
            (0 until (ids?.length() ?: 0)).mapNotNull { index ->
                (ids?.opt(index) as? String)?.takeIf(String::isNotBlank)
            }
        }.toSet()
        return org.json.JSONObject()
            .put("qualifiedCurrentPairs",(0 until comparisons.length()).count {
                comparisons.optJSONObject(it)?.optString("status") in setOf("MATCHED_SCREENING_ONLY","MATCHED_TRANSITION_SCREEN_ONLY")
            })
            .put("qualifiedResumedPairs",report.optInt("resumedPairCount"))
            .put("historicalPairs",historicalIds.size)
            .put("mapPositionsPreviouslyObserved",if(report.optBoolean("geometryPreviouslyObserved"))108 else 0)
            .put("continuityPreviouslyObserved",report.optJSONArray("previouslyObservedContinuity")?.length() ?: 0)
            .put("hudWindowsPreviouslyObserved",if(report.optBoolean("hudPreviouslyObserved") && this != QUICK)6 else 0)
            .put("mapPositionsPlanned",if(focused) 0 else 108)
            .put("mapPositionsObserved",report.optJSONObject("mapGeometry")?.optJSONArray("positions")?.length()?:0)
            .put("startedArms", attempts.count { it.optBoolean("started") })
            .put("measuredArms", attempts.count { it.optLong("cpuObservationMs") > 0 })
            .put("budgetSkippedArms", attempts.count { it.optString("result") == PlanA25CampaignDisposition.NOT_RUN_BUDGET })
            .put("budgetInterruptedArms", attempts.count { it.optString("result") == PlanA25CampaignDisposition.INTERRUPTED_BUDGET })
            .put("continuityPlanned", if (focused && report.optBoolean("metadataOnlyFollowUp")) 0 else timelineOrder().size)
            .put("continuityObserved", (0 until continuity.length()).count {
                continuity.optJSONObject(it)?.optString("result") == "OBSERVED_INTERNAL_ONLY"
            })
            .put("hudWindowsPlanned", if (focused || this == QUICK) 0 else 6)
            .put("hudWindowsObserved", (0 until baseline.length()).count {
                baseline.optJSONObject(it)?.optString("result") == "OBSERVED"
            })
            .put("exactRenditionTransition",report.optJSONObject("exactRenditionTransition")?.optString("result") ?: "NOT_RUN")
    }

    companion object {
        val hudWindows = listOf("AA_FIRST" to (true to true), "AA_SECOND" to (true to true),
            "HUD_OFF" to (false to false), "MAP_ONLY" to (true to false),
            "TOWER_ONLY" to (false to true), "HUD_BOTH" to (true to true))
        // Keep continuity, its recovery, rapid restore and HUD setup on the
        // ordinary player. Cold and metadata controls must still force a rebuild.
        fun productionSelection(action:String):Boolean = action.startsWith("A22_") ||
            action.startsWith("A31_RECOVERY_") || action.startsWith("A31_REPLACE_RECOVERY_")

        val selectionCounts = listOf(4,2,4,8,4,1,2,4,5,1)

        fun continuityCounts(canvas:List<Int>):List<Int> = if(canvas.isEmpty()) selectionCounts
            else canvas + when (canvas.last()) {
                8 -> listOf(4,2,4,5,1)
                4 -> listOf(2,4,8,4,5,1)
                else -> listOf(4,8,4,5,4,1)
            }

        const val FINALIZATION_MS = 60_000L

        fun adaptiveProofCounts(capacity: Int): List<Int> {
            val growth = listOf(2,1,2,3,4,3,4,8).takeWhile { it <= capacity }
            val largest = growth.lastOrNull() ?: return emptyList()
            return if (largest > 2) growth + listOf(1,largest) else growth
        }
    }
}

/** Split out from the very large legacy scenario coroutine: avoids JVM's
 * 64 KiB method limit and keeps expected transition failures as values. */
internal object PlanA22ContinuityRunner {
    suspend fun run(mode:PlanA22CampaignMode,app:AppState,channels:List<Channel>,anchor:Long,
        originalVisual:Triple<LayoutMode,MapMode,Boolean>,report:org.json.JSONObject,actions:org.json.JSONArray,
        guard:()->Unit,configure:suspend(PlanA2AutomaticSchedule.Factor?,Boolean)->Unit,
        select:suspend(List<Channel>,String)->String?,
        visuals:suspend(Triple<LayoutMode,MapMode,Boolean>,String)->Unit,
        seek:suspend(Long,String)->Unit,rapid:suspend(List<Channel>,List<Channel>,Long,String)->String?,
        testExactRendition:suspend(Int)->Unit,
        indices:List<Int> = mode.timelineOrder().indices.toList(),checkpoint:suspend(Int)->Unit):String? {
        configure(null,false)
        visuals(Triple(originalVisual.first,MapMode.TRACK,true),"A22_REQUIRED_HUD")
        if(!report.optBoolean("focusedFollowUp") && !report.has("mapGeometry") && !report.optBoolean("geometryPreviouslyObserved")){
            val geometry=JSONObject()
            report.put("mapGeometry",geometry)
            app.planA22MapGeometry(geometry,guard)
        }
        val continuity=report.getJSONArray("continuity")
        val incompatibleCounts=mutableSetOf<Int>()
        for(index in indices){
            val candidate=mode.timelineOrder()[index]
            val arm=JSONObject().put("candidate",candidate).put("index",index).put("actionStart",actions.length())
            continuity.put(arm)
            configure(null,false)
            val resetFailure=select(channels.take(1),"A22_RESET_$index")
            if (resetFailure!=null) {
                arm.put("result",resetFailure).put("actionEnd",actions.length())
                checkpoint(index)
                return resetFailure
            }
            val protection = report.getJSONObject("resumeScope").getString("videoProtection")
            val drmStart = protection == "DRM" && app.benchmarkVideoProtection == protection &&
                app.planRScenarioPlaybackReady(1)
            arm.put("videoProtection",protection).put("drmStartReady",drmStart)
            val adaptiveRequested = protection == "CLEAR" && app.benchmarkVideoProtection == protection &&
                minOf(channels.size,app.feedSelectionLimit) >= 2 && app.planA26PrepareAdaptiveReplay(anchor)
            val adaptivePlaybackReady = adaptiveRequested && kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                // Installing the source clears the preparation flag before MediaCodec
                // is ready. Wait for the submitted frame from the adaptive graph.
                while (!app.planA26AdaptiveReady || !app.planRScenarioPlaybackReady(1)) {
                    guard()
                    kotlinx.coroutines.delay(50L)
                }
                true
            } == true
            val capacity = if (index == 0 && adaptivePlaybackReady) app.feedSelectionLimit else 0
            val canvasCounts = PlanA22CampaignMode.adaptiveProofCounts(minOf(capacity,channels.size))
            val canvasReady = canvasCounts.isNotEmpty()
            if (index == 0) report.put("adaptiveCanvasSelection", JSONObject()
                .put("eligibleFeedLimit", capacity).put("plannedCounts", JSONArray(listOf(1) + canvasCounts))
                .put("result", if (canvasReady) "READY" else "UNAVAILABLE")
                .put("reason", when {
                    canvasReady -> JSONObject.NULL
                    drmStart -> "DRM_VIDEO_REQUIRES_SECURE_PATH"
                    protection == "UNKNOWN" -> "VIDEO_FORMAT_UNVERIFIED"
                    adaptivePlaybackReady -> "FEED_LIMIT_CHANGED_BEFORE_CANVAS_TEST"
                    adaptiveRequested -> "ADAPTIVE_FRAME_NOT_READY_BEFORE_DEADLINE"
                    else -> "ADAPTIVE_STARTUP_NOT_ADMITTED"
                }).put("actions", JSONArray()))
            arm.put("adaptiveStartReady", adaptivePlaybackReady)
            if (!adaptivePlaybackReady || kotlin.math.abs(app.castFramePositionMs - anchor) > 2_000L) seek(anchor,"A22_ANCHOR_$index")
            configure(PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE,candidate)
            // Retain the initial ordinary-playback baseline for each setting.
            // Later repetitions reuse that baseline and still run every action.
            val until=android.os.SystemClock.elapsedRealtime()+if(mode==PlanA22CampaignMode.COMPLETE&&index>=2) 0L else 15_000L
            while(android.os.SystemClock.elapsedRealtime()<until){guard();kotlinx.coroutines.delay(250)}
            var failed:String?=null
            val unsupported=org.json.JSONArray()
            var replacementDone=false
            var renditionChecked=false
            // Exercise the same add/remove sequence on DRM video, without
            // requesting a clear-only source or treating it as adaptive proof.
            val growth = if (index == 0 && drmStart) PlanA22CampaignMode.adaptiveProofCounts(8) else canvasCounts
            val counts = PlanA22CampaignMode.continuityCounts(growth)
            for((selectionIndex,n) in counts.withIndex()){
                if(n>channels.size||n>app.feedSelectionLimit||n in incompatibleCounts){unsupported.put(n);continue}
                val mixed = index == 0 && selectionIndex < 3 && canvasReady
                val failure = try {
                    if (mixed) app.planA26MixedMain = channels.first()
                    select(channels.take(n),"A22_CONTINUITY_${index}_TO_$n")
                } finally {
                    app.planA26MixedMain = null
                }
                if (selectionIndex < canvasCounts.size) {
                    val proof = report.getJSONObject("adaptiveCanvasSelection")
                    val last = actions.optJSONObject(actions.length() - 1)
                    val before = last?.optJSONObject("before")
                    val after = last?.optJSONObject("after")
                    val lifecycleBefore = before?.optJSONObject("decoderLifecycle")
                    val lifecycleAfter = after?.optJSONObject("decoderLifecycle")
                    val generation = before?.optLong("installedAtlasGeneration", -1L) ?: -1L
                    val presentedGeneration = after?.optLong("installedAtlasGeneration", -1L) ?: -1L
                    val preserved = failure == null && generation > 0 && presentedGeneration == generation &&
                        before != null && after != null &&
                        after.optLong("submittedAtlasGeneration", -1L) == presentedGeneration &&
                        PlanA26CanvasEvidence.matches(before, after, n) &&
                        (!mixed || PlanA26CanvasEvidence.exactMainAndCamera(after,n)) &&
                        before.optString("hostGeneration") == after.optString("hostGeneration") &&
                        lifecycleBefore != null && lifecycleAfter != null &&
                        ProgrammeSinkTrace.verdict(lifecycleBefore.optJSONObject("sink"), lifecycleAfter.optJSONObject("sink")) == "ADVANCING" &&
                        lifecycleBefore.optLong("videoEvents") == lifecycleAfter.optLong("videoEvents") &&
                        lifecycleBefore.optLong("audioEvents") == lifecycleAfter.optLong("audioEvents") &&
                        lifecycleBefore.optLong("audioTrackEvents") == lifecycleAfter.optLong("audioTrackEvents") &&
                        lifecycleBefore.optLong("audioPositionStarts",-1L) == lifecycleAfter.optLong("audioPositionStarts",-2L) &&
                        lifecycleBefore.optLong("audioUnderruns",-1L) == lifecycleAfter.optLong("audioUnderruns",-2L) &&
                        lifecycleBefore.optLong("audioSinkErrors",-1L) == lifecycleAfter.optLong("audioSinkErrors",-2L) &&
                        lifecycleAfter.optInt("activeAudioTracks") == 1 && after.optInt("localActiveVideoDecoders") == 1
                    proof.getJSONArray("actions").put(JSONObject().put("feeds",n).put("graphAndOutputsRetained",preserved)
                        .put("exact1080And540Requested",mixed)
                        .put("activeSourceHeights",after?.optJSONArray("activeSourceHeights"))
                        .put("codedWidth",after?.optInt("codedWidth")).put("codedHeight",after?.optInt("codedHeight"))
                        .put("decodedSources",after?.optInt("decodedAtlasSourceCount"))
                        .put("decoderReuse",after?.optInt("decoderReuse"))
                        .put("actionId",last?.optString("actionId") ?: JSONObject.NULL)
                        .put("failure",failure ?: JSONObject.NULL))
                    val entries = proof.getJSONArray("actions")
                    proof.put("result", when {
                        (0 until entries.length()).any { !entries.getJSONObject(it).getBoolean("graphAndOutputsRetained") } -> "UNVERIFIED"
                        entries.length() == canvasCounts.size -> "OBSERVED_INTERNAL_ONLY"
                        else -> "IN_PROGRESS"
                    })
                }
                if(failure!=null){
                    if (mixed && failure == "TERMINAL_COMPOSITION_FAILURE_RECOVERABLE") {
                        // Preserve the failed exact-quality receipt, then exercise
                        // the remaining independent changes at the viewer's quality.
                        unsupported.put(n)
                        val reset=select(channels.take(1),"A22_MIXED_RESET_$selectionIndex")
                        if (reset != null) { failed=reset; break }
                        continue
                    }
                    if(failure=="TERMINAL_COMPOSITION_FAILURE_RECOVERABLE" &&
                        PlanA22SelectionOutcome.incompatibleRendition(app.lastPlaybackActionError)){
                        incompatibleCounts.add(n);unsupported.put(n)
                        // Exact settled fallback, reset via ordinary selection.
                        // The failed action remains recorded; do not label it ready.
                        val reset=select(channels.take(1),"A22_INCOMPATIBLE_RESET_${index}_$n")
                        if(reset!=null){failed=reset;break}
                        continue
                    }
                    if (failure=="TERMINAL_COMPOSITION_FAILURE_RECOVERABLE") {
                        // A rejected camera request leaves the incumbent moving.
                        // Keep this round partial but continue independent cases
                        // only from a confirmed, settled single-feed selection.
                        unsupported.put(n)
                        val reset=select(channels.take(1),"A31_RECOVERY_${index}_$selectionIndex")
                        if(reset!=null){ failed=reset;break }
                        continue
                    }
                    failed=failure;break
                }
                // Keep the deliberate format change out of the capacity-retention sequence.
                if (index == 1 && n == 4 && !renditionChecked) {
                    renditionChecked = true
                    testExactRendition(n)
                }
                if(n==4&&channels.size>=5&&!replacementDone&&selectionIndex>=growth.lastIndex){
                    replacementDone=true
                    val replaced=channels.take(3)+channels[4]
                    val replacedFailure=select(replaced,"A22_REPLACE_$index")
                    if(replacedFailure=="TERMINAL_COMPOSITION_FAILURE_RECOVERABLE"){
                        unsupported.put(n)
                        val reset=select(channels.take(1),"A31_REPLACE_RECOVERY_$index")
                        if(reset!=null){failed=reset;break}
                        continue
                    }
                    if(replacedFailure!=null){failed=replacedFailure;break}
                    val restore=select(channels.take(4),"A22_RESTORE_AFTER_REPLACE_$index")
                    if(restore!=null){failed=restore;break}
                    // Exercise two switches on the advancing graph before seeking
                    // across the boundary back to the original replay time.
                    seek(anchor,"A22_SEEK_AFTER_REPLACE_$index")
                }
            }
            var safelyRestoredRapidFailure = false
            if(failed==null&&channels.size>=4&&app.feedSelectionLimit>=4){
                failed=rapid(channels.take(4),channels.take(2),anchor+2_000,"A22_RAPID_$index")
                arm.put("rapidSupersession",report.optJSONObject("lastRapidDispatch")?:org.json.JSONObject.NULL)
                if (failed==null || app.planA22SelectionSettled && app.planRScenarioPlaybackReady(app.tiles.size)) {
                    val restore = select(channels.take(1),"A22_RAPID_RESTORE_ONE_$index")
                    safelyRestoredRapidFailure = failed != null && restore == null &&
                        app.planA22SelectionSettled && app.planRScenarioPlaybackReady(1)
                    if (safelyRestoredRapidFailure) arm.put("rapidFailureRestored",true)
                    if (restore != null) {
                        arm.put("rapidRestoreFailure",restore)
                        failed = restore
                    }
                }
            }
            val continuityEvidence = PlanA31Continuity.review(arm,actions,counts,channels.size>=5)
            arm.put("continuityEvidence",continuityEvidence)
            arm.put("result",failed?:if(!adaptivePlaybackReady && !drmStart)"PARTIAL_START_UNAVAILABLE"
                else if(unsupported.length()>0)"PARTIAL_UNSUPPORTED_COUNT"
                else if(!PlanA22Resume.rapidVerified(arm.optJSONObject("rapidSupersession"),protection))"PARTIAL_RAPID_SEEK_UNVERIFIED"
                else continuityEvidence.getString("result"))
                .put("unsupportedCounts",unsupported).put("actionEnd",actions.length())

            checkpoint(index)
            if(failed!=null&&!safelyRestoredRapidFailure&&failed!="TERMINAL_COMPOSITION_FAILURE_RECOVERABLE")return failed
        }
        configure(null,false)
        return null
    }
}

/** Same real player, fixed replay anchor and bounded observer windows. The
 * A/A rows deliberately use identical flags; no qualification is inferred
 * without matching thermal/display/route evidence. */
internal object PlanA22BaselineRunner {
    fun cpuEffects(rows:JSONArray,networkStable:Boolean,identityVerified:Boolean):JSONObject {
        val windows=(0 until rows.length()).mapNotNull(rows::optJSONObject)
            .associate { it.getString("name") to PlanVOverlayComparison.summary(it) }
        fun delta(from:String,to:String):JSONObject {
            val reference=windows[from]
            val other=windows[to]
            val scope=listOf("feeds","routeEvidence","displayEvidence","thermal","playbackSpeed","targetMeasurementStartMs")
            if(!networkStable||!identityVerified||reference==null||other==null||
                reference.optString("qualification")!="QUALIFIED_INTERNAL"||
                other.optString("qualification")!="QUALIFIED_INTERNAL"||
                scope.any{reference.isNull(it)||reference.optString(it)!=other.optString(it)})
                return JSONObject().put("matched",false).put("cpuPercentagePointDelta",JSONObject.NULL)
            return JSONObject().put("matched",true).put("cpuPercentagePointDelta",
                other.getDouble("cpuPercentOneCore")-reference.getDouble("cpuPercentOneCore"))
        }
        return JSONObject().put("scope","MATCHED_PROCESS_CPU_SCREEN")
            .put("AA_DRIFT",delta("AA_FIRST","AA_SECOND"))
            .put("MAP_ONLY",delta("HUD_OFF","MAP_ONLY"))
            .put("TOWER_ONLY",delta("HUD_OFF","TOWER_ONLY"))
            .put("HUD_BOTH",delta("HUD_OFF","HUD_BOTH"))
    }

    suspend fun run(mode:PlanA22CampaignMode,app:AppState,channels:List<Channel>,anchor:Long,
        visual:Triple<LayoutMode,MapMode,Boolean>,report:org.json.JSONObject,
        guard:()->Unit,select:suspend(List<Channel>,String)->String?,
        visuals:suspend(Triple<LayoutMode,MapMode,Boolean>,String)->Unit,
        seek:suspend(Long,String)->Unit,
        observe:suspend(PlanRScenarioSchedule.Cell,org.json.JSONObject,Boolean)->String):String? {
        if(mode==PlanA22CampaignMode.QUICK)return null
        val rows=org.json.JSONArray()
        report.put("baselineWindows",rows)
        val count=if(channels.size>=4&&app.feedSelectionLimit>=4)4 else 1
        val failure=select(channels.take(count),"A22_BASELINE_SELECT")
        if(failure!=null){
            report.put("baselineSetupFailure",failure)
            return if(failure=="TERMINAL_COMPOSITION_FAILURE_RECOVERABLE")null else failure
        }
        for((name,flags) in PlanA22CampaignMode.hudWindows){
            guard()
            val row=JSONObject().put("name",name).put("feeds",count)
                .put("targetMeasurementStartMs",anchor+(app.playbackSpeed*mode.measurementLeadMs).toLong())
                .put("map",flags.first).put("tower",flags.second).put("block",0)
                .put("detailedObserver",false).put("playbackSpeed",app.playbackSpeed)
            rows.put(row)
            visuals(Triple(visual.first,if(flags.first)MapMode.TRACK else MapMode.OFF,flags.second),"A22_$name")
            seek(anchor,"A22_BASELINE_ANCHOR_$name")
            row.put("result",observe(PlanRScenarioSchedule.Cell(count,PlanRScenarioSchedule.Overlay(name,flags.first,flags.second)),row,false))
        }
        if(mode==PlanA22CampaignMode.EXTENDED){
            val sampleRows=org.json.JSONArray()
            val speed=app.playbackSpeed
            val endurance=JSONObject().put("scope","INTERNAL_SAMPLED_PLAYBACK_ONLY")
                .put("playbackSpeed",speed).put("samples",sampleRows).put("result","IN_PROGRESS")
            report.put("endurance",endurance)
            if(!PlanA22Endurance.fits(app.durationMs-anchor,speed)){
                endurance.put("result","NOT_EXERCISED_REPLAY_TOO_SHORT")
            }else{
                seek(anchor,"A22_ENDURANCE_ANCHOR")
                val start=android.os.SystemClock.elapsedRealtime()
                val owner=app.benchmarkPlaybackOwner
                try {
                    while(true){
                        guard()
                        val elapsed=android.os.SystemClock.elapsedRealtime()-start
                        val ready=app.benchmarkPlaybackOwner===owner && app.planRScenarioPlaybackReady(count) &&
                            app.playbackSpeed==speed
                        val sample=app.planRObservationFields(includeCacheEvidence=false)
                            .put("elapsedMs",elapsed).put("playbackReady",ready)
                        sampleRows.put(sample)
                        if(!ready || elapsed-sampleRows.getJSONObject(0).getLong("elapsedMs")>=PlanA22Endurance.DURATION_MS)break
                        kotlinx.coroutines.delay(10_000L)
                    }
                    endurance.put("result",if(PlanA22Endurance.observed(sampleRows,speed))
                        "OBSERVED_INTERNAL_ONLY" else "PARTIAL_PROGRESS_UNVERIFIED")
                } finally {
                    if(endurance.optString("result")=="IN_PROGRESS")endurance.put("result","INTERRUPTED")
                }
            }
        }
        visuals(visual,"A22_BASELINE_RESTORE_HUD")
        return select(channels.take(1),"A22_BASELINE_RESTORE_ONE")
    }
}

/** An elapsed timer cannot by itself prove even sampled playback progress. */
internal object PlanA22Endurance {
    const val DURATION_MS = 20*60_000L
    fun fits(remainingMs:Long,speed:Float) = speed.isFinite() && speed>0f &&
        remainingMs >= (DURATION_MS + 15_000L) * speed.toDouble()

    fun observed(rows:JSONArray,speed:Float):Boolean {
        if (rows.length()<2 || !speed.isFinite() || speed<=0f) return false
        var elapsed = -1L
        var position = -1L
        var frames = -1L
        var start = 0L
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: return false
            val now = row.optLong("elapsedMs",-1)
            val media = row.optLong("positionMs",-1)
            val rendered = row.optLong("localRenderedBuffers",-1)
            if (row.opt("playbackReady")!=true || now<=elapsed || media<=position || rendered<=frames) return false
            if (i==0) start=now else {
                val interval = now-elapsed
                val expected = interval * speed.toDouble()
                if (interval>11_000L || kotlin.math.abs(media-position-expected)>maxOf(500.0,expected/20)) return false
            }
            elapsed=now
            position=media
            frames=rendered
        }
        return elapsed-start>=DURATION_MS
    }
}
