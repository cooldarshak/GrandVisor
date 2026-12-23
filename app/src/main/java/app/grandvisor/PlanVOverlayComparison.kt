package app.grandvisor

import java.util.Random
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal enum class A2RendererPair(val reference:Int,val candidate:Int) { ATLAS(0,1), INSTANCING(1,2), ROW_OFFSCREEN(0,3), FINE_TOWER(4,5), RUST_RETAINED_HUD(6,7), RUST_RETAINED_TOWER(8,9), SHARED_HUD_SURFACE(10,11);
    val needsTower get()=this==ROW_OFFSCREEN||this==FINE_TOWER||this==RUST_RETAINED_HUD||this==RUST_RETAINED_TOWER||this==SHARED_HUD_SURFACE
}
internal data class PlanVOverlayConfig(val enduranceFeeds:Int?=null,val detailed:Boolean=false,
                                       val observerFeeds:Int?=null,val rendererFeeds:Int?=null,val rendererPair:A2RendererPair?=null,
                                       val screenFeeds:Int?=null) {
    init {
        require(enduranceFeeds==null||enduranceFeeds in PlanRScenarioSchedule.counts)
        require(observerFeeds==null||observerFeeds in PlanRScenarioSchedule.counts)
        require(screenFeeds==null||screenFeeds in PlanRScenarioSchedule.counts)
        require(listOfNotNull(enduranceFeeds,observerFeeds,rendererFeeds,screenFeeds).size<=1)
        require((rendererFeeds==null)==(rendererPair==null))
        require(rendererFeeds==null||rendererFeeds in PlanRScenarioSchedule.counts)
    }
    val windowMs = when {
        screenFeeds!=null -> 12_000L
        enduranceFeeds!=null -> 600_000L
        else -> 120_000L
    }
    val warmupMs = 10_000L
    fun replayRequiredMs(speed:Float) = ((windowMs+warmupMs+10_000L)*speed).toLong()
}

internal object PlanVOverlayComparison {
    data class Entry(val block:Int,val cell:PlanRScenarioSchedule.Cell,val observer:Boolean?=null,val rendererArm:Int?=null){
        val id get()="B${block+1}_${cell.id}"+(rendererArm?.let{"_A2_RENDER_$it"}?:when(observer){true->"_AA_DETAIL";false->"_AA_LEAN";null->""})
    }
    fun schedule(config:PlanVOverlayConfig, current:PlanRScenarioSchedule.Overlay, seed:Long):List<Entry>{
        config.rendererFeeds?.let{count->
            val cell=PlanRScenarioSchedule.Cell(count,current)
            val comparison=checkNotNull(config.rendererPair)
            return PlanA2Qualification.schedule(seed,3).map{Entry(it.pair,cell,rendererArm=
                if(it.arm==PlanA2Qualification.Arm.COMPARISON)comparison.candidate else comparison.reference)}
        }
        config.observerFeeds?.let{count->
            val cell=PlanRScenarioSchedule.Cell(count,current)
            return PlanA2Qualification.schedule(seed,3).map{Entry(it.pair,cell,it.arm==PlanA2Qualification.Arm.COMPARISON)}
        }
        config.enduranceFeeds?.let{return listOf(Entry(0,PlanRScenarioSchedule.Cell(it,current)))}
        val rng=Random(seed)
        config.screenFeeds?.let { count ->
            return PlanRScenarioSchedule.overlays.shuffled(rng).map { Entry(0,PlanRScenarioSchedule.Cell(count,it)) }
        }
        val counts=PlanRScenarioSchedule.counts.toMutableList().also { java.util.Collections.shuffle(it,rng) }
        val overlays=PlanRScenarioSchedule.overlays.toMutableList().also { java.util.Collections.shuffle(it,rng) }
        // All four positions and all twelve within-block directed overlay carryovers per feed count.
        return counts.flatMap { count ->
            val start=rng.nextInt(4)
            (0..3).flatMap { block -> listOf(0,1,3,2).map { offset ->
                Entry(block,PlanRScenarioSchedule.Cell(count,overlays[(start+block+offset)%4]))
            } }
        }
    }

    suspend fun run(app:AppState,config:PlanVOverlayConfig,entries:List<Entry>,channels:List<Channel>,
                    original:Triple<LayoutMode,MapMode,Boolean>,anchor:Long,rows:JSONArray,reported:MutableSet<String>,
                    guard:()->Unit,select:suspend(List<Channel>,String)->Unit,
                    visuals:suspend(Triple<LayoutMode,MapMode,Boolean>,String)->Unit,seek:suspend(Long,String)->Unit,
                    observe:suspend(PlanRScenarioSchedule.Cell,JSONObject,Boolean)->String,
                    publish:suspend(Int,JSONObject)->Unit,
                    renderer:suspend(Entry)->Unit={}) {
        val speed=app.playbackSpeed
        val target=anchor+(speed*config.warmupMs).toLong()
        for ((index,entry) in entries.withIndex()) {
            val cell=entry.cell
            val detailed=entry.observer?:config.detailed
            val row=JSONObject().put("cell",entry.id).put("feeds",cell.count).put("block",entry.block)
                .put("map",cell.overlay.map).put("tower",cell.overlay.tower).put("warmupReplayAnchorMs",anchor)
                .put("targetMeasurementStartMs",target).put("playbackSpeed",speed).put("detailedObserver",detailed)
            entry.rendererArm?.let{row.put("rendererArm",it)}
            var result="INCOMPLETE"
            try {
                guard()
                if(channels.size<cell.count || app.feedSelectionLimit<cell.count){result="INAPPLICABLE_CHANNELS";continue}
                select(channels.take(cell.count),"SELECT_${entry.id}")
                val map=if(!cell.overlay.map)MapMode.OFF else if(config.enduranceFeeds==null&&config.observerFeeds==null)MapMode.TRACK else original.second
                visuals(Triple(original.first,map,cell.overlay.tower),"OVERLAYS_${entry.id}")
                renderer(entry)
                seek(anchor,"SEEK_${entry.id}")
                entry.rendererArm?.let{row.put("rendererStart",app.settings.planJRuntimeStatus)}
                val proofWindow=entry.rendererArm?.let{OverlayRendererProofWindows.begin()}
                // Detailed A/A includes the actual opt-in native counters
                // and thread endpoints; the lean arm does not activate them.
                val aaNative=if(entry.observer==true)PlanA2ActivationEvidence.begin()else null
                try {
                    result=observe(cell,row,detailed)
                } finally {
                    try {
                        if(proofWindow!=null)row.put("rendererWindowEvidence",OverlayRendererProofWindows.finish(proofWindow,
                            row.optLong("windowStartMonoNs",0L),row.optLong("windowEndMonoNs",0L)))
                    } finally {
                        aaNative?.let{session->
                            try{row.put("nativeActivation",PlanA2ActivationEvidence.snapshot(session))}
                            finally{PlanA2ActivationEvidence.end(session)}
                        }
                    }
                }
                entry.rendererArm?.let{arm->
                    val end=app.settings.planJRuntimeStatus
                    val needsTower=cell.overlay.tower||config.rendererPair?.needsTower==true
                    row.put("rendererEnd",end).put("rendererVerified",rendererQualified(row.optString("rendererStart"),arm,needsTower)&&
                        rendererQualified(end,arm,needsTower)&&rendererWindowQualified(row,arm))
                }
                if(config.enduranceFeeds==1) {
                    val tile=app.tiles.singleOrNull()
                    if(tile!=null) row.put("requestedQuality",app.settings.videoQualityForFeed(tile.feed.sourceStream.profileLabel).name)
                    row.put("mobileResilienceObservation",PlanVMobileObservation.fromWindow(row,tile?.contentId))
                }
            }finally{
                row.put("result",result)
                val summary=summary(row)
                rows.put(summary)
                reported.add(entry.id)
                if(config.observerFeeds!=null||config.rendererPair!=null)row.put("a2Summary",summary)
                publish(index,row)
            }
        }
        select(channels.take(1),"OVERLAY_RESTORE_ONE")
    }

    internal fun summary(row:JSONObject):JSONObject {
        val out=JSONObject()
        for(key in listOf("cell","feeds","block","map","tower","result","playbackSpeed","detailedObserver",
            "durationMs","cpuMs","windowStartElapsedMs","windowEndElapsedMs","windowStartMonoNs","windowEndMonoNs","advancedMs","renderedBuffers","uniqueComposedFrameSubmissions","geometryVerdict",
            "energyMwh","energyStatus","targetMeasurementStartMs","requestedWindowMs","mobileResilienceObservation","threadCpuEvidence","nativeActivationWindow","nativeBoundaryProbe","rendererArm","rendererStart","rendererEnd","rendererVerified","rendererWindowEvidence"))if(row.has(key))out.put(key,row.get(key))
        fun route(sample:JSONObject):String? {
            val sizes=sample.optJSONObject("sourceRenditions") ?: return null
            if(sizes.length()!=row.optInt("feeds") || sizes.keys().asSequence().any { sizes.isNull(it) })return null
            return listOf(sample.optString("route"),sample.optString("presentationPath"),sample.optInt("outputDisplayId",-1),
                sizes.keys().asSequence().sorted().joinToString(","){ "$it=${sizes.get(it)}" }).joinToString("|")
        }
        val start=row.optJSONObject("start")
        val end=row.optJSONObject("end")
        val frames=row.optJSONArray("samples")
        val routes=mutableSetOf<String?>()
        start?.let{routes+=route(it)}
        end?.let{routes+=route(it)}
        if(frames!=null)for(i in 0 until frames.length()){
            val frame=frames.getJSONObject(i)
            if(frame.has("sourceRenditions"))routes+=route(frame)
        }
        val system=row.optJSONArray("systemSamples")
        val unrestricted = system != null && system.length() > 0 && (0 until system.length()).all {
            system.optJSONObject(it)?.opt("thermalPlaybackAdaptation") == false
        }
        val thermal=mutableSetOf<Int>()
        val display=mutableSetOf<String?>()
        val pss=mutableListOf<Long>()
        if(system!=null)for(i in 0 until system.length()){
            val sample=system.getJSONObject(i)
            thermal+=sample.optInt("thermalStatus",-1)
            sample.optLong("pssKiB",-1L).takeIf { it>0 }?.let(pss::add)
            val d=sample.optJSONObject("deviceEvidence")
            display+=d?.takeIf { it.optString("displayEvidenceScope")=="ATTACHED_VIDEO_OUTPUT" && it.optDouble("displayRefreshHz")>0 }
                ?.let { "${it.optInt("displayId")}|${it.optInt("displayModeId")}|${it.optDouble("displayRefreshHz")}" }
        }
        val owners=row.optJSONObject("overlayWork")?.optJSONArray("owners")
        val active=mutableSetOf<String>()
        if(owners!=null)for(i in 0 until owners.length()){
            val value=owners.getJSONObject(i)
            if(value.optLong("samples")>0)active+=value.optString("owner")
        }
        val mapEvidence=active.any{it.contains("track") || it.contains("map") || it.contains("edge")}
        val towerEvidence=active.any{it.contains("tower")}
        val wall=row.optLong("durationMs",0L)
        val cpu=row.optLong("cpuMs",-1L)
        val startOffset=row.optLong("windowStartMediaMs",-1).takeIf { it>=0 }?.minus(row.optLong("targetMeasurementStartMs"))
        val advanced=row.optLong("advancedMs",-1)
        val speed=row.optDouble("playbackSpeed",1.0)
        val reason=when {
            row.optString("result")!="OBSERVED" -> row.optString("result")
            wall<row.optLong("requestedWindowMs",Long.MAX_VALUE)-250 || cpu<0 -> "INVALID_WINDOW"
            abs(advanced-wall*speed)>maxOf(500.0,wall*speed*.02) -> "CLOCK_OR_BUFFERING_MISMATCH"
            startOffset==null || abs(startOffset)>500 -> "UNMATCHED_REPLAY_START"
            routes.size!=1 || null in routes || display.size!=1 || null in display -> "UNVERIFIED_OUTPUT_OR_RENDITION"
            !unrestricted && (thermal.size!=1 || thermal.single() !in 0..3) -> "UNMATCHED_THERMAL"
            row.has("rendererArm")&&!row.optBoolean("rendererVerified") -> "RENDERER_FALLBACK_OR_UNVERIFIED"
            row.optString("geometryVerdict")!="PASS" -> "UNVERIFIED_GEOMETRY"
            row.optBoolean("map") && !mapEvidence || row.optBoolean("tower") && !towerEvidence -> "UNVERIFIED_OVERLAY_WORK"
            !row.optBoolean("map") && mapEvidence || !row.optBoolean("tower") && towerEvidence -> "UNEXPECTED_OVERLAY_WORK"
            else -> "QUALIFIED_INTERNAL"
        }
        return out.put("routeEvidence",routes.singleOrNull() ?: JSONObject.NULL)
            .put("displayEvidence",display.singleOrNull() ?: JSONObject.NULL).put("thermal",if (unrestricted) "OFF" else thermal.singleOrNull() ?: JSONObject.NULL)
            .put("observedThermalStatuses",JSONArray(thermal.toList()))
            .put("observedPssSamples",pss.size).put("peakSampledProcessPssKiB",pss.maxOrNull() ?: JSONObject.NULL)
            .put("mapWorkObserved",mapEvidence).put("towerWorkObserved",towerEvidence)
            .put("startOffsetMs",startOffset ?: JSONObject.NULL).put("qualification",reason)
            .put("cpuPercentOneCore",if(wall>0 && cpu>=0)cpu*100.0/wall else JSONObject.NULL)
            .put("coreSecondsPerMinute",if(wall>0 && cpu>=0)cpu*60.0/wall else JSONObject.NULL)
    }

    /** Retain all rows, including partial windows, and disclose how many contributed to comparisons. */
    fun windowCounts(rows:JSONArray):JSONObject {
        val all=(0 until rows.length()).map{rows.getJSONObject(it)}
        val observed=all.count{it.optString("result")=="OBSERVED"}
        val qualified=all.count{it.optString("qualification")=="QUALIFIED_INTERNAL"}
        return JSONObject().put("rows",all.size).put("observedWindows",observed)
            .put("qualifiedInternalWindows",qualified).put("unqualifiedOrNotRun",all.size-qualified)
            .put("physicalPresentation", "UNKNOWN")
    }

    /** Same-APK A/A observer screen. Internal telemetry never supplies the
     * independent picture/physical noise threshold; expose all three pairs. */
    fun observerEffects(rows:JSONArray,entries:List<Entry>,networkStable:Boolean,identityVerified:Boolean):JSONObject {
        require(entries.size==6&&entries.map{it.id}.distinct().size==6&&entries.all{it.observer!=null}&&
            entries.map{it.cell}.distinct().size==1)
        val all=(0 until rows.length()).map{rows.getJSONObject(it)}
        val results=JSONArray()
        val deltas=mutableListOf<Double>()
        val order=all.map{it.optString("cell")}==entries.map{it.id}
        for(pair in 0..2){
            val expected=entries.filter{it.block==pair}
            val a=all.singleOrNull{it.optString("cell")==expected.singleOrNull{e->e.observer==false}?.id}
            val b=all.singleOrNull{it.optString("cell")==expected.singleOrNull{e->e.observer==true}?.id}
            val scope=listOf("feeds","map","tower","routeEvidence","displayEvidence","thermal",
                "playbackSpeed","targetMeasurementStartMs","requestedWindowMs")
            val reason=when{
                a==null||b==null->"MISSING_OR_DUPLICATE"
                !order->"OUT_OF_ORDER_OR_INCOMPLETE"
                !identityVerified->"APK_OR_SOURCE_UNKNOWN"
                !networkStable->"NETWORK_CHANGED_OR_UNKNOWN"
                a.optString("qualification")!="QUALIFIED_INTERNAL"||b.optString("qualification")!="QUALIFIED_INTERNAL"->"UNQUALIFIED_WINDOW"
                !a.has("detailedObserver")||a.optBoolean("detailedObserver")||
                    !b.has("detailedObserver")||!b.optBoolean("detailedObserver")->"OBSERVER_MISMATCH"
                scope.any{!a.has(it)||a.isNull(it)||!b.has(it)||b.isNull(it)||a.optString(it)!=b.optString(it)} ||
                    a.optInt("feeds")!=entries.first().cell.count ||
                    a.optBoolean("map")!=entries.first().cell.overlay.map ||
                    a.optBoolean("tower")!=entries.first().cell.overlay.tower->"SCOPE_MISMATCH"
                !a.optDouble("cpuPercentOneCore",Double.NaN).isFinite()||!b.optDouble("cpuPercentOneCore",Double.NaN).isFinite()->"CPU_UNKNOWN"
                else->null
            }
            val item=JSONObject().put("pair",pair).put("status",reason?:"MATCHED_INTERNAL_ONLY")
            if(reason==null){
                val delta=b!!.getDouble("cpuPercentOneCore")-a!!.getDouble("cpuPercentOneCore")
                deltas+=delta;item.put("cpuPercentagePointDelta",delta)
            }
            results.put(item)
        }
        return JSONObject().put("pairs",results).put("internalObserverMaxAbsCpuPercentagePoints",
            if(deltas.size==3)deltas.maxOf{abs(it)}else JSONObject.NULL)
            .put("sampleScope","INTERNAL_OBSERVER_COST_NOT_PHYSICAL_NOISE_BAND")
            .put("nativeDetailedProbeCompleteWindows",all.count{
                it.optBoolean("detailedObserver")&&it.optJSONObject("nativeBoundaryProbe")
                    ?.optString("status")=="COMPLETE_INSTRUMENTED_SUBWINDOW"
            }).put("nativeProbeScope","DETAILED_ARM_ONLY_UNKNOWN_IF_UNAVAILABLE")
            .put("physicalPictureWitness","UNKNOWN")
    }

    fun rendererQualified(status:String,arm:Int,needsTower:Boolean=false):Boolean {
        val vector=PlanJProfileRegistry.rendererQualification.getOrNull(arm)?.second?:return false
        if(!status.startsWith("ACTIVATED · "))return false
        // PlanJScene emits role + backend + colon + detail. Match the
        // actual role segment, not unrelated flags found in the other role.
        val roles=status.removePrefix("ACTIVATED · ").split(", ")
        if(arm==10||arm==11){
            val detail=if(vector.combinedRaw)"combined_surface_swap flags=0" else "texture_acquired composition=panel_layer flags=0 full=true"
            return listOf("map","tower").all{role->roles.count{it=="$role RAW_GLES:$detail"}==1}
        }
        fun gl(role:String,fine:Boolean):Boolean {
            val receipt=roles.singleOrNull{it.startsWith("$role GLES:swap_observed ")}?:return false
            return receipt.contains(" atlas=${vector.atlas} instancing=${vector.instancing} ")&&
                receipt.contains(" fineSprites=$fine ")&&
                receipt.contains(" nativeHud=${if(role=="tower")vector.nativeRetainedTowerCandidate else vector.nativeRetainedHudCandidate} ")&&receipt.endsWith("texture_acquired=true")
        }
        if(!gl("map",false))return false
        return when(arm){
            0,1,2,3->{
                val tower=roles.singleOrNull{it.startsWith("tower HWUI:embedded_hwui_frame_commit ")}
                val composition=if(vector.panel==PlanJProfileRegistry.PanelStrategy.COMBINED)
                    "shared_window_layers" else "embedded_panel"
                val exact=tower?.contains(" composition=$composition ")==true&&
                    tower.contains(" rowOffscreen=${vector.rowOffscreen} fineTower=OFF")
                exact || arm!=3 && !needsTower && roles.none{it.startsWith("tower ")}
            }
            4,5->gl("tower",vector.fineTower)
            8,9->gl("tower",vector.fineTower)
            6,7->{
                val tower=roles.singleOrNull{it.startsWith("tower HWUI:embedded_hwui_frame_commit ")}?:return false
                val composition=if(vector.panel==PlanJProfileRegistry.PanelStrategy.COMBINED)
                    "shared_window_layers" else "embedded_panel"
                tower.contains(" composition=$composition ")&&
                    tower.contains(" rowOffscreen=${vector.rowOffscreen} fineTower=OFF")
            }
            else->true
        }
    }
    /** Status activation is necessary, but cannot prove an entire CPU
     * window: a transient atlas/instancing fallback may be hidden by
     * cumulative options. Qualify against every recorded, non-empty
     * successful swap in the actual monotonic measurement boundaries.
     * This is internal evidence, not a physical presentation witness.
     * HWUI row layers still use role-specific composition evidence. */
    fun rendererWindowQualified(row:JSONObject,arm:Int):Boolean {
        val vector=PlanJProfileRegistry.rendererQualification.getOrNull(arm)?.second?:return false
        val start=row.optLong("windowStartMonoNs",0L)
        val end=row.optLong("windowEndMonoNs",0L)
        if(start<=0L||end<=start)return false
        val evidence=row.optJSONObject("rendererWindowEvidence")?:return false
        if(evidence.optString("scope")!="NONEMPTY_GLES_SWAPS_NOT_PHYSICAL_PRESENTATION"||
            evidence.optLong("startMonoNs")!=start||evidence.optLong("endMonoNs")!=end)return false
        fun role(name:String,expected:Boolean,fine:Boolean):Boolean {
            val facts=evidence.optJSONObject(name)?:return false
            if(!facts.has("overflow")||facts.optBoolean("overflow")||
                !facts.has("ownerChanged")||facts.optBoolean("ownerChanged")||facts.optInt("staleFrames",-1)!=0)return false
            val frames=facts.optInt("frames",-1)
            if(!expected)return frames==0
            if(frames<=0)return false
            return facts.optInt("atlasFrames",-1)==(if(vector.atlas)frames else 0) &&
                facts.optInt("instancedFrames",-1)==(if(vector.instancing)frames else 0) &&
                facts.optInt("fineFrames",-1)==(if(fine)frames else 0)
        }
        fun hudRole(name:String,hasFrames:Boolean,rustEnabled:Boolean):Boolean {
            val facts=evidence.optJSONObject(name)?:return false
            if(!facts.has("overflow")||facts.optBoolean("overflow")||
                !facts.has("ownerChanged")||facts.optBoolean("ownerChanged")||facts.optInt("staleFrames",-1)!=0)return false
            val frames=facts.optInt("frames",-1)
            if(if(hasFrames)frames<=0 else frames!=0)return false
            return facts.optInt("nativeRustFrames",-1)==(if(rustEnabled)frames else 0)
        }
        if(arm==10||arm==11){
            val mapOwner=evidence.optJSONObject("map")?.optLong("ownerId",-1L)?:-1L
            val towerOwner=evidence.optJSONObject("tower")?.optLong("ownerId",-1L)?:-1L
            if(mapOwner<=0||towerOwner<=0||(mapOwner==towerOwner)!=vector.combinedRaw)return false
        }
        return role("map",true,false)&&role("tower",vector.tower==PlanJProfileRegistry.TowerBackend.GLES,vector.fineTower)&&
            hudRole("map",true,vector.nativeRetainedHudCandidate)&&hudRole("tower",
                vector.tower==PlanJProfileRegistry.TowerBackend.GLES,vector.nativeRetainedTowerCandidate)
    }
    fun rendererEffects(rows:JSONArray,entries:List<Entry>,config:PlanVOverlayConfig,networkStable:Boolean,identityVerified:Boolean):JSONObject {
        val pair=checkNotNull(config.rendererPair)
        require(entries.size==6&&entries.map{it.id}.distinct().size==6&&entries.all{it.rendererArm in listOf(pair.reference,pair.candidate)})
        val all=(0 until rows.length()).map{rows.getJSONObject(it)}
        val ordered=all.map{it.optString("cell")}==entries.map{it.id}
        val scope=listOf("feeds","map","tower","routeEvidence","displayEvidence","thermal","playbackSpeed","targetMeasurementStartMs","requestedWindowMs","detailedObserver")
        val results=JSONArray()
        for(block in 0..2){
            fun arm(n:Int)=all.singleOrNull{it.optString("cell")==entries.singleOrNull{e->e.block==block&&e.rendererArm==n}?.id}
            val a=arm(pair.reference);val b=arm(pair.candidate)
            val reason=when{
                a==null||b==null->"MISSING_OR_DUPLICATE"
                !ordered->"OUT_OF_ORDER_OR_INCOMPLETE"
                !networkStable||!identityVerified->"IDENTITY_OR_NETWORK_UNKNOWN"
                a.optString("qualification")!="QUALIFIED_INTERNAL"||b.optString("qualification")!="QUALIFIED_INTERNAL"->"UNQUALIFIED_WINDOW"
                a.optInt("rendererArm",-1)!=pair.reference||b.optInt("rendererArm",-1)!=pair.candidate||
                    !a.optBoolean("rendererVerified")||!b.optBoolean("rendererVerified")||
                    !rendererQualified(a.optString("rendererStart"),pair.reference,a.optBoolean("tower")||pair.needsTower)||
                    !rendererQualified(a.optString("rendererEnd"),pair.reference,a.optBoolean("tower")||pair.needsTower)||
                    !rendererQualified(b.optString("rendererStart"),pair.candidate,b.optBoolean("tower")||pair.needsTower)||
                    !rendererQualified(b.optString("rendererEnd"),pair.candidate,b.optBoolean("tower")||pair.needsTower)||
                    !rendererWindowQualified(a,pair.reference)||!rendererWindowQualified(b,pair.candidate)->"RENDERER_NOT_VERIFIED"
                a.optInt("feeds")!=config.rendererFeeds||!a.optBoolean("map")||pair.needsTower&&!a.optBoolean("tower")||
                    a.optBoolean("tower")!=entries.first().cell.overlay.tower||scope.any{!a.has(it)||a.isNull(it)||!b.has(it)||b.isNull(it)||a.optString(it)!=b.optString(it)}->"SCOPE_MISMATCH"
                !a.optDouble("cpuPercentOneCore",Double.NaN).isFinite()||!b.optDouble("cpuPercentOneCore",Double.NaN).isFinite()->"CPU_UNKNOWN"
                else->null
            }
            val row=JSONObject().put("pair",block).put("status",reason?:"MATCHED_INTERNAL_ONLY")
            if(reason==null)row.put("cpuPercentagePointDelta",b!!.getDouble("cpuPercentOneCore")-a!!.getDouble("cpuPercentOneCore"))
            results.put(row)
        }
        return JSONObject().put("comparison",pair.name).put("pairs",results).put("physicalPictureWitness","UNKNOWN")
            .put("scope",if(pair==A2RendererPair.SHARED_HUD_SURFACE)
                "SHARED_RAW_SURFACE_VS_SEPARATE_PANEL_TEXTURES_INTERNAL_SCREEN_NOT_PROMOTION"
                else "SINGLE_RENDERER_FEATURE_INTERNAL_SCREEN_NOT_PROMOTION")
    }

    fun effects(rows:JSONArray,screenFeeds:Int?=null): JSONArray {
        val samples=(0 until rows.length()).map{rows.getJSONObject(it)}
        val effects=JSONArray()
        val counts=screenFeeds?.let(::listOf) ?: PlanRScenarioSchedule.counts
        val blocks=if(screenFeeds==null)0..3 else 0..0
        for(count in counts) for(block in blocks) {
            val candidates=samples.filter{it.optInt("feeds")==count && it.optInt("block",-1)==block &&
                it.optString("qualification")=="QUALIFIED_INTERNAL"}
            fun condition(map:Boolean,tower:Boolean)=candidates.singleOrNull{it.optBoolean("map")==map && it.optBoolean("tower")==tower}
            val off=condition(false,false)
            for((name,pair) in listOf("MAP" to (true to false),"TOWER" to (false to true),"BOTH" to (true to true))){
                val other=condition(pair.first,pair.second)
                val required=listOf("routeEvidence","displayEvidence","thermal","playbackSpeed",
                    "detailedObserver","targetMeasurementStartMs","cpuPercentOneCore")
                val matched=off!=null && other!=null && required.all{off.has(it) && !off.isNull(it) && other.has(it) && !other.isNull(it)} &&
                    required.dropLast(1).all{off!!.optString(it)==other!!.optString(it)} &&
                    off!!.optDouble("cpuPercentOneCore",Double.NaN).isFinite() && other!!.optDouble("cpuPercentOneCore",Double.NaN).isFinite()
                effects.put(JSONObject().put("feeds",count).put("block",block).put("overlay",name).put("matched",matched)
                    .put("cpuPercentagePointDelta",if(matched)other!!.getDouble("cpuPercentOneCore")-off!!.getDouble("cpuPercentOneCore") else JSONObject.NULL))
            }
        }
        return effects
    }
}
