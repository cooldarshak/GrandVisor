package app.grandvisor

import android.os.SystemClock
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** No player, network, or media ownership here. All effects are delegated
 * to the production scenario callbacks with their existing admission fences. */
internal object PlanA2AutomaticRunner {
    /** Wait for the actual selected source set/renditions to stop changing.
     * This is a bounded diagnostic pre-window; it never sets quality or owns playback. */
    private suspend fun awaitStableRendition(app:AppState,feedCount:Int,guard:()->Unit):Pair<String,Long>? {
        val deadline=SystemClock.elapsedRealtime()+3_000L
        var previous:String?=null
        var consecutive=0
        var stableStart=0L
        while(SystemClock.elapsedRealtime()<=deadline){
            guard()
            val state=app.planRObservationFields()
            val sizes=state.optJSONObject("sourceRenditions")
            val dimensions=sizes?.keys()?.asSequence()?.sorted()?.mapNotNull{key->
                if(sizes.isNull(key))null else {
                    val size=sizes.optJSONArray(key)?:return@mapNotNull null
                    if(size.length()!=2||size.optInt(0)<=0||size.optInt(1)<=0)return@mapNotNull null
                    "$key=${size.optInt(0)}x${size.optInt(1)}"
                }
            }?.toList()
            val signature=if(state.optString("route").isNotBlank()&&state.optString("presentationPath").isNotBlank()&&
                state.optInt("outputDisplayId",-1)>=0&&dimensions!=null&&dimensions.size==feedCount)
                listOf(state.optString("route"),state.optString("presentationPath"),state.optInt("outputDisplayId"),
                    dimensions.joinToString(",")).joinToString("|") else null
            val now=SystemClock.elapsedRealtime()
            if(signature!=null&&signature==previous){
                consecutive++
                if(consecutive>=2)return signature to (now-stableStart)
            }else{
                previous=signature
                consecutive=0
                stableStart=now
            }
            delay(250L)
        }
        return null
    }

    data class Flags(val selectionShadow:Boolean=false,val selectionCandidate:Boolean=false,
        val scheduler:Boolean=false,val metadata:Boolean=false,val lane:Boolean=false,
        val descriptor:Boolean=false,val mapPose:Boolean=false,val sourceTimeline:Boolean=false) {
        fun apply(app:AppState) {
            // Selection candidate/shadow share an owner. Avoid disabling an
            // already enabled candidate through the shadow false setter.
            if(app.rustSelectionCandidateEnabled!=selectionCandidate || app.rustSelectionShadowEnabled!=selectionShadow){
                app.updateRustSelectionShadow(false)
                if(selectionShadow)app.updateRustSelectionShadow(true)
                else if(selectionCandidate)app.updateRustSelectionCandidate(true)
            }
            if(app.rustArchiveSchedulerShadowEnabled!=scheduler)app.updateRustArchiveSchedulerShadow(scheduler)
            if(app.rustArchiveCacheCandidateEnabled!=metadata)app.updateRustArchiveCacheCandidate(metadata)
            if(app.rustArchiveLaneCandidateEnabled!=lane)app.updateRustArchiveLaneCandidate(lane)
            if(app.settings.descriptorOnlyClearTrial!=descriptor)app.settings.updateDescriptorOnlyClearTrial(descriptor)
            if(app.rustMapPoseEnabled!=mapPose)app.updateRustMapPose(mapPose)
            if(app.settings.archiveTimelinePreflightExperiment!=sourceTimeline)
                app.settings.updateArchiveTimelinePreflightExperiment(sourceTimeline)
        }
        companion object {
            fun read(app:AppState)=Flags(app.rustSelectionShadowEnabled,app.rustSelectionCandidateEnabled,
                app.rustArchiveSchedulerShadowEnabled,app.rustArchiveCacheCandidateEnabled,
                app.rustArchiveLaneCandidateEnabled,app.settings.descriptorOnlyClearTrial,app.rustMapPoseEnabled,app.settings.archiveTimelinePreflightExperiment)
            fun forArm(factor:PlanA2AutomaticSchedule.Factor,candidate:Boolean)=if(!candidate)Flags()else when(factor){
                PlanA2AutomaticSchedule.Factor.SELECTION_SHADOW->Flags(selectionShadow=true)
                PlanA2AutomaticSchedule.Factor.SELECTION_CANDIDATE->Flags(selectionCandidate=true)
                PlanA2AutomaticSchedule.Factor.SCHEDULER_SHADOW->Flags(scheduler=true)
                PlanA2AutomaticSchedule.Factor.METADATA_INDEX,PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD->Flags(metadata=true)
                PlanA2AutomaticSchedule.Factor.NATIVE_LANE->Flags(lane=true)
                PlanA2AutomaticSchedule.Factor.DESCRIPTOR_ONLY->Flags(descriptor=true)
                PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE->Flags(sourceTimeline=true)
                PlanA2AutomaticSchedule.Factor.MAP_POSE,PlanA2AutomaticSchedule.Factor.A3_FUSED_MAP_POSE->Flags(mapPose=true)
                else->Flags()
            }
        }
        fun json()=JSONObject().put("selectionShadow",selectionShadow).put("selectionCandidate",selectionCandidate)
            .put("schedulerShadow",scheduler).put("metadataIndex",metadata).put("nativeLane",lane)
            .put("descriptorOnly",descriptor).put("mapPose",mapPose).put("sourceTimeline",sourceTimeline)
    }

    suspend fun run(app:AppState,pairs:List<PlanA2AutomaticSchedule.Pairing>,channels:List<Channel>,
        original:Triple<LayoutMode,MapMode,Boolean>,anchor:Long,run:Long,rows:JSONArray,actions:JSONArray,reported:MutableSet<String>,
        guard:()->Unit,configure:suspend(PlanA2AutomaticSchedule.Factor?,Boolean)->Unit,
        select:suspend(List<Channel>,String)->String?,visuals:suspend(Triple<LayoutMode,MapMode,Boolean>,String)->Unit,
        seek:suspend(Long,String)->Unit,coldSingle:suspend(Long,String)->Unit,
        observe:suspend(PlanRScenarioSchedule.Cell,JSONObject,Boolean)->String,
        publish:suspend(Int,JSONObject)->Unit,budgetMs:Long=PlanA2AutomaticSchedule.TOTAL_MS,
        reserveMs:Long=PlanA2AutomaticSchedule.RESTORE_RESERVE_MS,measurementLeadMs:Long=5_000L,
        reuseOverlayScene:Boolean=false,beforePair:suspend(Int)->Boolean={true}):Boolean {
        var budgetExhausted=false
        for((index,pair) in pairs.withIndex()){
            if(!beforePair(index))return false
            val enoughTime=SystemClock.elapsedRealtime()-run+PlanA2AutomaticSchedule.MIN_PAIR_TIME_MS<
                budgetMs-reserveMs
            if(!enoughTime)budgetExhausted=true
            for(candidate in pair.arms()){
                val id=pair.armId(candidate)
                val row=JSONObject().put("cell",id).put("pair",pair.id).put("factor",pair.factor.name)
                    .put("candidate",candidate).put("feeds",pair.count).put("replayAnchorMs",anchor)
                    .put("physicalVisualVerdict","UNVERIFIED").put("promotion","NONE")
                val actionStart=actions.length()
                row.put("actionIndexStartInclusive",actionStart)
                val flags=Flags.forArm(pair.factor,candidate)
                row.put("requestedFlags",flags.json())
                var result="INCOMPLETE"
                var evidence:PlanA2ActivationEvidence.Session?=null
                var terminalError:Exception?=null
                try{
                    guard()
                    if(budgetExhausted){result="NOT_RUN_BUDGET";continue}
                    if(channels.size<pair.count||app.feedSelectionLimit<pair.count){result="NOT_RUN_CHANNELS";continue}
                    row.put("started",true)
                    configure(null,false)
                    val sharedOverlayScene=reuseOverlayScene&&pair.factor.overlayOnly
                    val baselineCount=if(sharedOverlayScene)pair.count else selectionCandidateBaseline(pair.factor,pair.count)
                    val resetFailure = select(channels.take(baselineCount),"A2_RESET_$id")
                    if (resetFailure != null) {
                        result = resetFailure
                        if (resetFailure == "TERMINAL_COMPOSITION_FAILURE_RECOVERABLE") continue
                        return false
                    }
                    val map=if(pair.factor.mapPoseCandidate||pair.factor.overlayOnly)MapMode.TRACK else original.second
                    val tower=if(pair.factor.overlayOnly)true else original.third
                    row.put("map",map.name).put("tower",tower).put("layout",original.first.name)
                    visuals(Triple(original.first,map,tower),"A2_VISUALS_$id")
                    if (pair.factor.metadataCandidate && app.benchmarkPlaybackOwner?.archiveSceneSession != null) {
                        // Returning to one feed can preserve the adaptive graph.
                        // Only this test needs a deliberately cold direct baseline.
                        coldSingle(anchor,"A3_METADATA_DIRECT_RESET_$id")
                    } else if(measurementLeadMs==5_000L||!pair.factor.overlayOnly)seek(anchor,"A2_ANCHOR_$id")
                    if(pair.factor.metadataCandidate){
                        guard()
                        if(!app.planA2ResetIdleMetadata(app.tiles.single().contentId)){
                            guard()
                            result="NOT_RUN_METADATA_RESET_NOT_ADMITTED"
                            continue
                        }
                        guard()
                    }
                    val before=app.planRObservationFields()
                    row.put("beforeExperiment",before)
                    if (!pair.factor.overlayOnly) evidence=PlanA2ActivationEvidence.begin()
                    if(pair.factor==PlanA2AutomaticSchedule.Factor.SELECTION_CANDIDATE&&pair.count==1&&candidate){
                        result="NOT_EXERCISED_SINGLE_FEED_ROUTE"
                        row.put("ineligibilityReason","NATIVE_SESSION_CANDIDATE_REQUIRES_INSTALLED_CLEAR_MULTI_FEED_COMPOSITION")
                        continue
                    }
                    configure(pair.factor,candidate)
                    row.put("retainedFlagsAtStart",Flags.read(app).json()).put("rendererRequestAtStart",app.settings.planJSelection.canonicalized().vector.toString())
                    if(Flags.read(app)!=flags){result="NOT_RUN_OPTION_UNAVAILABLE";continue}
                    val rendererArm=pair.factor.rendererPair?.let{if(candidate)it.candidate else it.reference}
                    if (rendererArm!=null) {
                        // Let the newly requested renderer commit a frame before starting
                        // arm counters. Do not discard contamination after admission.
                        val rendererDeadline=SystemClock.elapsedRealtime()+2_000L
                        while(!PlanVOverlayComparison.rendererQualified(app.settings.planJRuntimeStatus,rendererArm,tower)){
                            guard()
                            if(SystemClock.elapsedRealtime()>=rendererDeadline){
                                result="RENDERER_NOT_STABLE_BEFORE_ARM"
                                break
                            }
                            delay(50L)
                        }
                        if(result=="RENDERER_NOT_STABLE_BEFORE_ARM")continue
                    }
                    if (pair.factor.overlayOnly) evidence=PlanA2ActivationEvidence.begin()
                    val transitionStart=SystemClock.elapsedRealtime()
                    val transitionCpuStart=android.os.Process.getElapsedCpuTime()
                    val transitionWindow=PlanA2ActivationEvidence.beginWindow()
                    var selectionCompleted = false
                    try {
                        if(sharedOverlayScene) {
                            row.put("selectionSetup","RETAINED_RENDERER_ONLY_WORKLOAD")
                        } else if(pair.count==1)coldSingle(anchor,"A2_COLD_SINGLE_$id")
                        else {
                            val failure=select(channels.take(pair.count),"A2_SELECT_$id")
                            if(failure!=null){
                                result=failure
                                if(failure=="TERMINAL_COMPOSITION_FAILURE_RECOVERABLE")continue
                                return false
                            }
                        }
                        selectionCompleted = true
                    } finally {
                        // Keep failed and cancelled preparation visible without
                        // treating partial CPU time as time to readiness.
                        val elapsed = SystemClock.elapsedRealtime() - transitionStart
                        val cpu = android.os.Process.getElapsedCpuTime() - transitionCpuStart
                        transitionWindow?.let { window ->
                            PlanA2ActivationEvidence.finishWindow(window)?.let { row.put("selectionNativeWindow",it.json()) }
                        }
                        if (!sharedOverlayScene) row.put("selectionTransitionObservation",JSONObject()
                            .put("scope",if (selectionCompleted) "PROCESS_CPU_DURING_SELECTION_TO_INTERNAL_READINESS_NOT_SCANOUT"
                                else "PROCESS_CPU_DURING_INCOMPLETE_SELECTION")
                            .put("elapsedMs",elapsed).put("processCpuMs",cpu))
                    }
                    if(pair.factor!=PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD)seek(anchor,"A2_SEEK_$id")
                    if(pair.factor==PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD){
                        // Same exact authorized source and anchor in both arms.
                        // The cold selection populates only real finite metadata;
                        // release the composed scene and reuse the same selection.
                        val warmFailure = select(channels.take(1),"A3_METADATA_WARM_RELEASE_$id")
                            ?: select(channels.take(pair.count),"A3_METADATA_WARM_REUSE_$id")
                        if (warmFailure != null) {
                            result = warmFailure
                            if (warmFailure == "TERMINAL_COMPOSITION_FAILURE_RECOVERABLE") continue
                            return false
                        }
                        seek(anchor,"A3_METADATA_WARM_SEEK_$id")
                        row.put("warmReplayCycle","EXACT_SOURCE_RESELECTION")
                    }
                    val stableRendition=awaitStableRendition(app,pair.count,guard)
                    if(stableRendition==null){result="RENDITION_NOT_STABLE_PRE_WINDOW";continue}
                    row.put("stableRenditionPreWindow",stableRendition.first)
                        .put("renditionStablePreWindowMs",stableRendition.second)
                    row.put("targetMeasurementStartMs",anchor+(app.playbackSpeed*measurementLeadMs).toLong())
                    rendererArm?.let{row.put("rendererArm",it).put("rendererStart",app.settings.planJRuntimeStatus)}
                    val proof=rendererArm?.let{OverlayRendererProofWindows.begin()}
                    try{
                        result=observe(PlanRScenarioSchedule.Cell(pair.count,PlanRScenarioSchedule.Overlay(id,map!=MapMode.OFF,tower)),
                            row,pair.factor==PlanA2AutomaticSchedule.Factor.OBSERVER_DETAIL&&candidate)
                    }finally{
                        if(proof!=null)row.put("rendererWindowEvidence",OverlayRendererProofWindows.finish(proof,
                            row.optLong("windowStartMonoNs",0L),row.optLong("windowEndMonoNs",0L)))
                    }
                    rendererArm?.let{arm->
                        val end=app.settings.planJRuntimeStatus
                        row.put("rendererEnd",end)
                        row.put("rendererVerified",PlanVOverlayComparison.rendererQualified(row.optString("rendererStart"),arm,tower)&&
                            PlanVOverlayComparison.rendererQualified(end,arm,tower)&&PlanVOverlayComparison.rendererWindowQualified(row,arm))
                    }
                    row.put("retainedFlagsAtEnd",Flags.read(app).json()).put("rendererRequestAtEnd",app.settings.planJSelection.canonicalized().vector.toString())
                    val after=app.planRObservationFields()
                    row.put("afterExperiment",after)
                    val from=before.optJSONObject("finiteReplayCacheLifetimeTotals")
                    val to=after.optJSONObject("finiteReplayCacheLifetimeTotals")
                    if(from!=null&&to!=null){
                        val delta=JSONObject()
                        for(key in listOf("INDEX_CANDIDATE_HIT","INDEX_CANDIDATE_MISS","INDEX_CANDIDATE_FALLBACK"))
                            delta.put(key,to.optLong(key)-from.optLong(key))
                        row.put("nativeMetadataDecisionDeltas",delta)
                        val admissions = JSONObject()
                        for (key in to.keys()) {
                            if (key.startsWith("PLAYLIST_STORE_NO_FRESHNESS") || key.startsWith("PARSE_BODY_")) {
                                admissions.put(key, to.optLong(key) - from.optLong(key))
                            }
                        }
                        row.put("metadataAdmissionDeltas", admissions)
                    }
                    row.put("descriptorOwners",app.tiles.count{it.feed.isDescriptorOnly})

                }catch(error:CancellationException){
                    result=if(error is PlanA25CampaignDeadline){
                        if(row.optBoolean("started"))PlanA25CampaignDisposition.INTERRUPTED_BUDGET
                        else PlanA25CampaignDisposition.NOT_RUN_BUDGET
                    }else "CANCELLED"
                    row.put("failure",error.javaClass.simpleName)
                    terminalError=error
                }catch(error:Exception){
                    result="FAILED_DIAGNOSTIC_ACTION"
                    row.put("failure",error.javaClass.simpleName)
                        .put("failureReason",DiagnosticRedaction.redact(error.message.orEmpty()).take(220))
                    terminalError=error
                }finally{
                    evidence?.let{session->
                        try{row.put("nativeActivation",PlanA2ActivationEvidence.snapshot(session))}
                        finally{PlanA2ActivationEvidence.end(session)}
                    }
                    // Classify only after recording the actual terminal disposition.
                    // Otherwise a NOT_EXERCISED arm can be labeled as a native
                    // activation merely because setup emitted a process event.
                    row.put("result",result).put("actionIndexEndExclusive",actions.length())
                    row.put("activationEvidence",activation(row,pair.factor,candidate))
                    row.put("actions",JSONArray().also{out->for(index in actionStart until actions.length())out.put(actions.getJSONObject(index))})
                    rows.put(row)
                    reported.add(id)
                    // Never suspend while an expected exception is unwinding.
                    if(terminalError==null&&!result.startsWith("NOT_RUN_BUDGET"))publish(rows.length(),row)
                }
                if(terminalError!=null){
                    if(terminalError is PlanA25CampaignDeadline)throw terminalError
                    publish(rows.length(),row)
                    if(terminalError is CancellationException)throw terminalError
                    return false
                }
            }
        }
        if(budgetExhausted)return false
        configure(null,false)
        if(!reuseOverlayScene&&select(channels.take(1),"A2_RESTORE_ONE")!=null)return false
        return true
    }

    internal fun activation(row:JSONObject,factor:PlanA2AutomaticSchedule.Factor,candidate:Boolean):String {
        if(row.optString("result").startsWith("NOT_EXERCISED_"))return row.optString("result")
        val evidence=row.optJSONObject("nativeActivation")?:return "NOT_OBSERVED"
        val counts=evidence.optJSONObject("counts")?:return "NOT_OBSERVED"
        fun any(vararg keys:String)=keys.any{counts.optLong(it)>0}
        val activationWindow=row.optJSONObject("nativeActivationWindow")
        val windowCounts=activationWindow?.optJSONObject("counts")
        val windowStart=row.optLong("windowStartMonoNs",0)
        val windowEnd=row.optLong("windowEndMonoNs",0)
        val validWindow=windowStart>0&&windowEnd>windowStart&&activationWindow!=null&&
            activationWindow.optLong("startMonoNs",0)>=windowStart&&
            activationWindow.optLong("endMonoNs",0)<=windowEnd&&
            activationWindow.optLong("endMonoNs",0)>activationWindow.optLong("startMonoNs",0)
        fun inWindow(key:String)=validWindow&&(windowCounts?.optLong(key)?:0)>0
        // A late experimental event in an ostensibly disabled arm is
        // contamination, not a clean control. Zero counters alone do not
        // prove all native work retired; these are process event receipts.
        val expectNoNative = !candidate || factor.overlayOnly
        // Tower order is a distinct native part of the tower candidate. It
        // is allowed only in that candidate arm, and fallback invalidates the
        // screen; unrelated events still mean cross-arm contamination.
        val towerCandidate=candidate&&factor==PlanA2AutomaticSchedule.Factor.A3_RUST_RETAINED_TOWER
        val hudCandidate=candidate&&factor==PlanA2AutomaticSchedule.Factor.A3_RUST_RETAINED_HUD
        if(towerCandidate&&counts.optLong("TOWER_ORDER_FALLBACK")>0)return "NATIVE_FALLBACK_OBSERVED"
        if(hudCandidate&&any("HUD_RETAINED_POSE_REJECTED"))return "NATIVE_FALLBACK_OBSERVED"
        if(expectNoNative && counts.keys().asSequence().any{key->
                counts.optLong(key)>0 && !(towerCandidate&&key=="TOWER_ORDER_APPLIED") && !(hudCandidate&&key=="HUD_RETAINED_POSE_APPLIED")
            })return "UNEXPECTED_NATIVE_EVENT_IN_INACTIVE_ARM"
        if(towerCandidate&&!inWindow("TOWER_ORDER_APPLIED"))return "REQUEST_RETAINED_NOT_ACTIVATION_PROOF"
        if(hudCandidate&&!inWindow("HUD_RETAINED_POSE_APPLIED"))return "REQUEST_RETAINED_NOT_ACTIVATION_PROOF"
        if(factor.rendererPair!=null)return if(row.optBoolean("rendererVerified"))"RENDERER_WINDOW_VERIFIED" else "UNVERIFIED_RENDERER"
        if(factor==PlanA2AutomaticSchedule.Factor.OBSERVER_DETAIL)return if(row.has("overlayWork"))"OBSERVER_WINDOW_RECORDED" else "UNVERIFIED_OBSERVER"
        if(!candidate)return "CONTROL_REQUEST_ONLY"
        if(factor==PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE)
            return when {
                any("SOURCE_TIMELINE_FALLBACK")->"SOURCE_TIMELINE_FALLBACK_OBSERVED"
                any("SOURCE_TIMELINE_TRANSFERRED")->"SOURCE_TIMELINE_TRANSFER_ACKNOWLEDGED"
                else->"REQUEST_RETAINED_NOT_ACTIVATION_PROOF"
            }
        val (match,fallback)=when(factor){
            PlanA2AutomaticSchedule.Factor.SELECTION_SHADOW ->
                any("SELECTION_SHADOW_MATCH","SEEK_SHADOW_MATCH","CONTROL_SHADOW_MATCH") to any("SELECTION_FALLBACK")
            PlanA2AutomaticSchedule.Factor.SELECTION_CANDIDATE ->
                // The independent seek reducer is now native-authoritative on
                // the eligible clear route, but only selection proves this factor.
                any("SELECTION_CANDIDATE_MATCH") to any("SELECTION_FALLBACK")
            PlanA2AutomaticSchedule.Factor.SCHEDULER_SHADOW ->
                any("ARCHIVE_GROUP_MATCH","ARCHIVE_METADATA_MATCH") to any("ARCHIVE_MODEL_FALLBACK")
            PlanA2AutomaticSchedule.Factor.METADATA_INDEX ->
                any("INDEX_CANDIDATE_HIT","INDEX_CANDIDATE_MISS") to any("INDEX_CANDIDATE_FALLBACK")
            PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD ->
                (any("INDEX_CANDIDATE_HIT")&&any("METADATA_NATIVE_PAYLOAD_READ")&&any("METADATA_NATIVE_MUTATION_APPLIED")) to
                    any("INDEX_CANDIDATE_FALLBACK","METADATA_PAYLOAD_FALLBACK")
            PlanA2AutomaticSchedule.Factor.NATIVE_LANE -> inWindow("LANE_APPLIED") to any("LANE_FALLBACK")
            PlanA2AutomaticSchedule.Factor.DESCRIPTOR_ONLY -> any("DESCRIPTOR_CREATED") to false
            PlanA2AutomaticSchedule.Factor.MAP_POSE -> any("MAP_NATIVE_DRAW") to any("MAP_FALLBACK")
            PlanA2AutomaticSchedule.Factor.A3_FUSED_MAP_POSE ->
                inWindow("MAP_FUSED_DRAW") to any("MAP_FALLBACK","MAP_LEGACY_PACKET_DRAW")
            else -> false to false
        }
        if(factor==PlanA2AutomaticSchedule.Factor.NATIVE_LANE && !fallback &&
            any("LANE_APPLIED") && !match)
            return "LANE_ACTIVE_OUTSIDE_MEASUREMENT_WINDOW"
        if(factor==PlanA2AutomaticSchedule.Factor.DESCRIPTOR_ONLY&&!any("DESCRIPTOR_CREATED"))
            return if(any("DESCRIPTOR_ELIGIBLE"))"ELIGIBLE_ROUTE_NOT_ACTIVATED" else "NOT_EXERCISED_NO_ELIGIBLE_ROUTE"
        // A native miss proves a lookup occurred, but does not exercise the
        // validated warm reuse that this candidate is meant to accelerate.
        if(factor.metadataCandidate && !fallback &&
            any("INDEX_CANDIDATE_MISS") && !any("INDEX_CANDIDATE_HIT"))
            return "NATIVE_INDEX_MISS_ONLY_WARM_REUSE_NOT_EXERCISED"
        return when{
            fallback->"NATIVE_FALLBACK_OBSERVED"
            match->"ACTUAL_PROCESS_EVENT_OBSERVED"
            else->"REQUEST_RETAINED_NOT_ACTIVATION_PROOF"
        }
    }

    /** Completion describes whether each scheduled arm actually produced an
     * observation and the intended candidate was exercised. Matched scope,
     * physical presentation and production promotion remain separate gates. */
    internal fun screeningCompletion(rows:JSONArray,pairs:List<PlanA2AutomaticSchedule.Pairing>):String {
        val all=(0 until rows.length()).mapNotNull{rows.optJSONObject(it)}
        val complete=pairs.all{pair->
            val control=all.singleOrNull{it.optString("cell")==pair.armId(false)}
            val candidate=all.singleOrNull{it.optString("cell")==pair.armId(true)}
            val controlProof=when {
                pair.factor.rendererPair!=null -> "RENDERER_WINDOW_VERIFIED"
                pair.factor==PlanA2AutomaticSchedule.Factor.OBSERVER_DETAIL -> "OBSERVER_WINDOW_RECORDED"
                else -> "CONTROL_REQUEST_ONLY"
            }
            val candidateProof=when {
                pair.factor.rendererPair!=null -> "RENDERER_WINDOW_VERIFIED"
                pair.factor==PlanA2AutomaticSchedule.Factor.OBSERVER_DETAIL -> "OBSERVER_WINDOW_RECORDED"
                pair.factor==PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE -> "SOURCE_TIMELINE_TRANSFER_ACKNOWLEDGED"
                else -> "ACTUAL_PROCESS_EVENT_OBSERVED"
            }
            control?.optString("result")=="OBSERVED" && candidate?.optString("result")=="OBSERVED" &&
                control.optString("activationEvidence")==controlProof && candidate.optString("activationEvidence")==candidateProof
        }
        return if(complete) "COMPLETE" else "COMPLETE_WITH_UNAVAILABLE_OR_UNQUALIFIED_ARMS"
    }

    internal fun selectionCandidateBaseline(factor:PlanA2AutomaticSchedule.Factor,count:Int):Int =
        if(factor.overlayOnly)count else if(factor in setOf(PlanA2AutomaticSchedule.Factor.SELECTION_CANDIDATE,PlanA2AutomaticSchedule.Factor.DESCRIPTOR_ONLY)&&count>1)2 else 1

    /** Conservative pair report: an observed event is not owner-level
     * activation, and unmatched routes/renditions never receive a score. */
    // Action-bound proof prevents a lookup elsewhere in the arm from
    // qualifying a failed warm reselection. Old exports lack parse counters.
    internal fun verifiedParseCycle(row:JSONObject, candidate:Boolean):Boolean {
        val actions=row.optJSONArray("actions") ?: return false
        fun change(prefix:String, metric:String):Long {
            val action=(0 until actions.length()).mapNotNull(actions::optJSONObject)
                .singleOrNull { it.optString("action")==prefix+row.optString("cell") } ?: return -1
            if (action.optString("result")!="READY") return -1
            fun counter(stage:String):Long = action.optJSONObject(stage)
                ?.optJSONObject("finiteReplayCacheLifetimeTotals")?.optLong(metric,-1) ?: -1
            val start=counter("before")
            return if(start<0) -1 else counter("after")-start
        }
        val cold="A2_SELECT_"
        val warm="A3_METADATA_WARM_REUSE_"
        return change(cold,"PARSE_BODY_STORED")>0 && change(warm,"PARSE_BODY_REUSED")>0 &&
            listOf(change(cold,"NATIVE_METADATA_PAYLOAD_STORED"),change(warm,"INDEX_CANDIDATE_HIT"),
                change(warm,"NATIVE_METADATA_PAYLOAD_READ"),change(warm,"PARSE_BODY_NATIVE_REUSED"))
                .all { if (candidate) it>0 else it==0L }
    }

    fun comparisons(rows:JSONArray,pairs:List<PlanA2AutomaticSchedule.Pairing>,
                    networkStable:Boolean,identityVerified:Boolean):JSONArray {
        val all=(0 until rows.length()).mapNotNull{rows.optJSONObject(it)}
        fun scope(row:JSONObject):String?{
            if(row.optString("result")!="OBSERVED"||row.optString("geometryVerdict")!="PASS")return null
            val elapsed=row.optLong("durationMs",-1)
            val advanced=row.optLong("advancedMs",-1)
            if(elapsed<PlanA2AutomaticSchedule.WINDOW_MS-250 || abs(advanced-elapsed)>maxOf(500L,elapsed/20))return null
            if(abs(row.optLong("windowStartMediaMs",-100_000)-row.optLong("targetMeasurementStartMs",-1))>500)return null
            val start=row.optJSONObject("start")?:return null
            val end=row.optJSONObject("end")?:return null
            fun route(obj:JSONObject):String? {
                val sizes=obj.optJSONObject("sourceRenditions")?:return null
                if(sizes.length()!=row.optInt("feeds")||sizes.keys().asSequence().any{sizes.isNull(it)})return null
                val path=obj.optString("presentationPath")
                val display=obj.optInt("outputDisplayId",-1)
                if(path.isEmpty()||path=="UNATTACHED"||display<0)return null
                return listOf(obj.optString("route"),path,display,obj.optString("map"),obj.optBoolean("tower"),
                    sizes.keys().asSequence().sorted().joinToString("|"){k->"$k="+sizes.get(k)}).joinToString("|")
            }
            val first=route(start)?:return null
            if(route(end)!=first)return null
            val frames=row.optJSONArray("samples")?:return null
            for(i in 0 until frames.length()){
                val f=frames.optJSONObject(i)?:return null
                if(f.has("sourceRenditions")&&route(f)!=first)return null
            }
            val samples=row.optJSONArray("systemSamples")?:return null
            val thermal=(0 until samples.length()).map{samples.optJSONObject(it)?.optInt("thermalStatus",-1)}
            val unrestricted = samples.length() > 0 && (0 until samples.length()).all {
                samples.optJSONObject(it)?.opt("thermalPlaybackAdaptation") == false
            }
            if (!unrestricted && (thermal.distinct().size!=1||(thermal.firstOrNull()?:-1) !in 0..2)) return null
            val display=(0 until samples.length()).map{idx->
                val d=samples.optJSONObject(idx)?.optJSONObject("deviceEvidence")
                d?.takeIf{it.optString("displayEvidenceScope")=="ATTACHED_VIDEO_OUTPUT"&&it.optDouble("displayRefreshHz")>0}
                    ?.let{listOf(it.optInt("displayId"),it.optInt("displayModeId"),it.optDouble("displayRefreshHz")).joinToString("|")}
            }
            if(display.distinct().size!=1||display.firstOrNull()==null)return null
            return listOf(first,if (unrestricted) "OFF" else thermal.first(),display.first(),row.optLong("targetMeasurementStartMs")).joinToString("|")
        }
        fun displayMismatch(row:JSONObject?):String? {
            val samples=row?.optJSONArray("systemSamples")?:return "MISSING_SYSTEM_SAMPLES"
            val modes=(0 until samples.length()).mapNotNull{idx->
                samples.optJSONObject(idx)?.optJSONObject("deviceEvidence")?.let{d->
                    if(d.optString("displayEvidenceScope")!="ATTACHED_VIDEO_OUTPUT")null
                    else "${d.optInt("displayId")}:${d.optInt("displayModeId")}:${d.optDouble("displayRefreshHz")}"
                }
            }
            return when{
                modes.size!=samples.length()||modes.isEmpty()->"DISPLAY_EVIDENCE_MISSING"
                modes.distinct().size>1->"DISPLAY_MODE_CHANGED_DURING_WINDOW"
                else->null
            }
        }
        val output=JSONArray()
        for(pair in pairs){
            val a=all.singleOrNull{it.optString("cell")==pair.armId(false)}
            val b=all.singleOrNull{it.optString("cell")==pair.armId(true)}
            val aScope=a?.let(::scope);val bScope=b?.let(::scope)
            val proof=b?.optString("activationEvidence")
            val controlProof=when{
                pair.factor.rendererPair!=null->"RENDERER_WINDOW_VERIFIED"
                pair.factor==PlanA2AutomaticSchedule.Factor.OBSERVER_DETAIL->"OBSERVER_WINDOW_RECORDED"
                else->"CONTROL_REQUEST_ONLY"
            }
            val timelinePair=pair.factor==PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE
            val transitionA=a?.optJSONObject("selectionTransitionObservation")
            val transitionB=b?.optJSONObject("selectionTransitionObservation")
            val transitionScope="PROCESS_CPU_DURING_SELECTION_TO_INTERNAL_READINESS_NOT_SCANOUT"
            val transitionValid=transitionA!=null && transitionB!=null &&
                transitionA.optString("scope")==transitionScope && transitionB.optString("scope")==transitionScope &&
                transitionA.optLong("elapsedMs",-1)>0 && transitionB.optLong("elapsedMs",-1)>0 &&
                transitionA.optLong("processCpuMs",-1)>=0 && transitionB.optLong("processCpuMs",-1)>=0
            val parseReuse=pair.factor==PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD &&
                listOf(a,b).any { (it?.optJSONObject("metadataAdmissionDeltas")?.optLong("PARSE_BODY_REUSED") ?: 0L)>0 }
            val parseVerified=!parseReuse || (a!=null && b!=null &&
                verifiedParseCycle(a,false) && verifiedParseCycle(b,true))
            val qualified=networkStable && identityVerified && parseVerified &&
                (if(timelinePair)proof=="SOURCE_TIMELINE_TRANSFER_ACKNOWLEDGED" && transitionValid
                else proof in listOf("ACTUAL_PROCESS_EVENT_OBSERVED","RENDERER_WINDOW_VERIFIED","OBSERVER_WINDOW_RECORDED")) &&
                a?.optString("activationEvidence")==controlProof &&
                aScope!=null && aScope==bScope && a!!.optLong("cpuMs",-1)>=0 && b!!.optLong("cpuMs",-1)>=0
            val transitionFactor=pair.factor in setOf(PlanA2AutomaticSchedule.Factor.NATIVE_LANE,PlanA2AutomaticSchedule.Factor.SCHEDULER_SHADOW)
            val countsA=a?.optJSONObject("selectionNativeWindow")?.optJSONObject("counts")
            val countsB=b?.optJSONObject("selectionNativeWindow")?.optJSONObject("counts")
            val relevant=if(pair.factor==PlanA2AutomaticSchedule.Factor.NATIVE_LANE)listOf("LANE_APPLIED") else listOf("ARCHIVE_GROUP_MATCH","ARCHIVE_METADATA_MATCH")
            val fallback=if(pair.factor==PlanA2AutomaticSchedule.Factor.NATIVE_LANE)"LANE_FALLBACK" else "ARCHIVE_MODEL_FALLBACK"
            val transitionQualified=transitionFactor&&networkStable&&identityVerified&&transitionValid&&
                aScope!=null&&aScope==bScope&&countsA!=null&&countsB!=null&&
                relevant.all{countsA.optLong(it,-1L)==0L && countsB.optLong(it,-1L)>=0L}&&relevant.any{countsB.optLong(it)>0L}&&
                countsA.optLong(fallback,-1L)==0L&&countsB.optLong(fallback,-1L)==0L
            fun thermalStates(row:JSONObject):Set<Int> {
                val samples=row.optJSONArray("systemSamples")?:return emptySet()
                return (0 until samples.length()).mapNotNull{
                    samples.optJSONObject(it)?.takeUnless { sample -> sample.opt("thermalPlaybackAdaptation") == false }?.optInt("thermalStatus",-1)
                }.toSet()
            }
            val qualificationReason=when {
                qualified->null
                a==null||b==null->"MISSING_ARM"
                a.optString("result")!="OBSERVED"||b.optString("result")!="OBSERVED"->"ARM_NOT_MEASURED"
                !networkStable->"NETWORK_CHANGED_OR_UNVERIFIED"
                !identityVerified->"ARTIFACT_IDENTITY_UNVERIFIED"
                displayMismatch(a)!=null||displayMismatch(b)!=null->"DISPLAY_SCOPE_UNVERIFIED"
                (thermalStates(a)+thermalStates(b)).any { it >= 3 }->"THERMAL_STRESS_ONLY"
                thermalStates(a).size>1||thermalStates(a)!=thermalStates(b)->"THERMAL_SCOPE_UNMATCHED"
                aScope==null||bScope==null||aScope!=bScope->"PLAYBACK_WINDOW_SCOPE_UNMATCHED"
                !parseVerified->"REFETCHED_PARSE_REUSE_UNVERIFIED"
                timelinePair && proof=="SOURCE_TIMELINE_FALLBACK_OBSERVED"->"SOURCE_TIMELINE_PREFLIGHT_FELL_BACK"
                pair.factor==PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD &&
                    proof=="NATIVE_INDEX_MISS_ONLY_WARM_REUSE_NOT_EXERCISED" &&
                    b.optJSONObject("metadataAdmissionDeltas")?.let { admission ->
                        val refused = admission.optLong("PLAYLIST_STORE_NO_FRESHNESS")
                        refused > 0 && refused == admission.optLong("PLAYLIST_STORE_NO_FRESHNESS_URI_MISMATCH")
                    } == true -> "PROVIDER_METADATA_FINAL_URI_UNVERIFIED"
                pair.factor==PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD &&
                    proof=="NATIVE_INDEX_MISS_ONLY_WARM_REUSE_NOT_EXERCISED" &&
                    (b.optJSONObject("metadataAdmissionDeltas")?.optLong("PLAYLIST_STORE_NO_FRESHNESS") ?: 0) > 0 ->
                    "PROVIDER_DID_NOT_OFFER_FRESH_CACHEABLE_METADATA"
                else->"ACTIVATION_OR_TRANSITION_EVIDENCE_UNVERIFIED"
            }
            output.put(JSONObject().put("pair",pair.id).put("status",if(qualified && timelinePair)"MATCHED_TRANSITION_SCREEN_ONLY" else if(qualified)"MATCHED_SCREENING_ONLY" else "UNVERIFIED_OR_INCOMPLETE")
                .put("qualificationReason",qualificationReason?:JSONObject.NULL)
                .put("metadataReuseMode",if(parseReuse)"REFETCHED_IDENTICAL_BODY" else JSONObject.NULL)
                .put("candidateActivation",proof?:JSONObject.NULL).put("controlActivation",a?.optString("activationEvidence")?:JSONObject.NULL)
                .put("controlDisplayMismatch",displayMismatch(a)?:JSONObject.NULL).put("candidateDisplayMismatch",displayMismatch(b)?:JSONObject.NULL)
                .put("nativeTransitionStatus",if(!transitionFactor)"NOT_APPLICABLE" else if(transitionQualified)"MATCHED_TRANSITION_SCREEN_ONLY" else "UNVERIFIED")
                .put("nativeTransitionElapsedDeltaMs",if(transitionQualified)transitionB!!.optLong("elapsedMs")-transitionA!!.optLong("elapsedMs") else JSONObject.NULL)
                .put("nativeTransitionCpuDeltaMs",if(transitionQualified)transitionB!!.optLong("processCpuMs")-transitionA!!.optLong("processCpuMs") else JSONObject.NULL)
                .put("networkRouteStable",networkStable).put("artifactIdentityVerified",identityVerified)
                .put("cpuPercentagePointDelta",if(qualified && !timelinePair)b!!.optLong("cpuMs")*100.0/b.optLong("durationMs")-
                    a!!.optLong("cpuMs")*100.0/a.optLong("durationMs") else JSONObject.NULL)
                .put("selectionTransitionElapsedDeltaMs",if(qualified && timelinePair)
                    transitionB!!.optLong("elapsedMs")-transitionA!!.optLong("elapsedMs") else JSONObject.NULL)
                .put("selectionTransitionCpuDeltaMs",if(qualified && timelinePair)
                    transitionB!!.optLong("processCpuMs")-transitionA!!.optLong("processCpuMs") else JSONObject.NULL)
                .put("physicalAcceptance","UNVERIFIED"))
        }
        return output
    }
}
