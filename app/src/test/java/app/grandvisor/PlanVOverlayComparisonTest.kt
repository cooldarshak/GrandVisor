package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanVOverlayComparisonTest {
    private val original=PlanRScenarioSchedule.Overlay("CURRENT",true,true)
    @Test fun oneFeedHudScreenKeepsF1LiveAcrossAllFourOverlayStates() {
        val config = PlanVOverlayConfig(screenFeeds = 1)
        val entries = PlanVOverlayComparison.schedule(config, original, 21)
        assertEquals(12_000L, config.windowMs)
        assertEquals(4, entries.size)
        assertTrue(entries.all { it.block == 0 && it.cell.count == 1 })
        assertEquals(PlanRScenarioSchedule.overlays.toSet(), entries.map { it.cell.overlay }.toSet())
    }
    @Test fun shortHudScreenUsesOneFourFeedBlockAndMatchesOnlyEquivalentWindows() {
        val config=PlanVOverlayConfig(screenFeeds=4)
        val entries=PlanVOverlayComparison.schedule(config,original,21)
        assertEquals(12_000L,config.windowMs)
        assertEquals(32_000L,config.replayRequiredMs(1f))
        assertEquals(4,entries.size)
        assertTrue(entries.all { it.block==0 && it.cell.count==4 })
        assertEquals(PlanRScenarioSchedule.overlays.toSet(),entries.map { it.cell.overlay }.toSet())
        val rows=JSONArray()
        for(entry in entries)rows.put(JSONObject().put("feeds",4).put("block",0)
            .put("map",entry.cell.overlay.map).put("tower",entry.cell.overlay.tower)
            .put("qualification","QUALIFIED_INTERNAL").put("routeEvidence","single")
            .put("displayEvidence","60Hz").put("thermal",1).put("playbackSpeed",1.0)
            .put("detailedObserver",false).put("targetMeasurementStartMs",20_000)
            .put("cpuPercentOneCore",if(entry.cell.overlay.map)125.0 else 100.0))
        val effects=PlanVOverlayComparison.effects(rows,4)
        assertEquals(3,effects.length())
        assertTrue(effects.getJSONObject(0).getBoolean("matched"))
        assertEquals(25.0,effects.getJSONObject(0).getDouble("cpuPercentagePointDelta"),0.0)
        val mapOnly=(0 until rows.length()).map(rows::getJSONObject)
            .single { it.getBoolean("map") && !it.getBoolean("tower") }
        mapOnly.put("routeEvidence","different rendition")
        assertFalse(PlanVOverlayComparison.effects(rows,4).getJSONObject(0).getBoolean("matched"))
    }
    @Test fun hiddenHudWorkInvalidatesOffWindowAndPssStaysSeparate() {
        val playback=JSONObject().put("sourceRenditions",JSONObject().put("feed",720))
        val output=JSONObject().put("displayEvidenceScope","ATTACHED_VIDEO_OUTPUT").put("displayRefreshHz",60)
        val sample=JSONObject().put("deviceEvidence",output).put("thermalStatus",1).put("pssKiB",250_000)
        val overlays=JSONArray().put(JSONObject().put("owner","track_map").put("samples",2))
        val row=JSONObject().put("feeds",1).put("map",false).put("tower",false)
            .put("result","OBSERVED").put("geometryVerdict","PASS").put("durationMs",12_000)
            .put("advancedMs",12_000).put("cpuMs",10_000).put("requestedWindowMs",12_000)
            .put("windowStartMediaMs",20_000).put("targetMeasurementStartMs",20_000)
            .put("start",playback).put("end",playback).put("systemSamples",JSONArray().put(sample))
            .put("overlayWork",JSONObject().put("owners",overlays))
        val summary=PlanVOverlayComparison.summary(row)
        assertEquals("UNEXPECTED_OVERLAY_WORK",summary.getString("qualification"))
        assertEquals(250_000,summary.getInt("peakSampledProcessPssKiB"))
        row.put("map",true)
        assertEquals("QUALIFIED_INTERNAL",PlanVOverlayComparison.summary(row).getString("qualification"))
    }
    @Test fun everyFeedCountHasFourBalancedBlocksAndAllDirectedOverlayPairs() {
        val schedule=PlanVOverlayComparison.schedule(PlanVOverlayConfig(),original,912)
        assertEquals(48,schedule.size)
        for(count in listOf(1,4,8)){
            val blocks=schedule.filter { it.cell.count==count }.groupBy { it.block }.values
            assertEquals(4,blocks.size)
            for(position in 0..3)
                assertEquals(4,blocks.map { it[position].cell.overlay }.distinct().size)
            assertEquals(12,blocks.flatMap{it.map { row->row.cell.overlay }.zipWithNext()}.distinct().size)
        }
        assertEquals(schedule,PlanVOverlayComparison.schedule(PlanVOverlayConfig(),original,912))
        assertEquals(48,schedule.map{it.id}.distinct().size)
    }
    @Test fun observerAaUsesExactSameWorkloadAndRejectsUnmatchedPairs(){
        val config=PlanVOverlayConfig(observerFeeds=4)
        val entries=PlanVOverlayComparison.schedule(config,original,21)
        assertEquals(6,entries.size)
        assertEquals(6,entries.map{it.id}.distinct().size)
        assertTrue(entries.all{it.cell.count==4&&it.cell.overlay==original})
        val rows=JSONArray()
        for(entry in entries)rows.put(JSONObject().put("cell",entry.id).put("qualification","QUALIFIED_INTERNAL")
            .put("feeds",4).put("map",true).put("tower",true).put("routeEvidence","same")
            .put("displayEvidence","same60").put("thermal",1).put("playbackSpeed",1.0)
            .put("targetMeasurementStartMs",20_000).put("requestedWindowMs",120_000)
            .put("detailedObserver",entry.observer).put("cpuPercentOneCore",if(entry.observer==true)122.0 else 120.0))
        fun result(stable:Boolean=true,identity:Boolean=true)=PlanVOverlayComparison.observerEffects(rows,entries,stable,identity)
        assertEquals(2.0,result().getDouble("internalObserverMaxAbsCpuPercentagePoints"),0.0)
        assertEquals("UNKNOWN",result().getString("physicalPictureWitness"))
        assertTrue(result(false).isNull("internalObserverMaxAbsCpuPercentagePoints"))
        assertTrue(result(identity=false).isNull("internalObserverMaxAbsCpuPercentagePoints"))
        rows.getJSONObject(0).put("thermal",2)
        assertTrue(result().isNull("internalObserverMaxAbsCpuPercentagePoints"))
    }
    @Test fun rendererPairsChangeExactlyOneFeatureAndRejectMissingActivation() {
        for(pair in A2RendererPair.entries){
            val config=PlanVOverlayConfig(rendererFeeds=4,rendererPair=pair)
            val entries=PlanVOverlayComparison.schedule(config,original,21)
            assertEquals(6,entries.size);assertEquals(6,entries.map{it.id}.distinct().size)
            for(block in 0..2)assertEquals(setOf(pair.reference,pair.candidate),entries.filter{it.block==block}.map{it.rendererArm}.toSet())
            val rows=JSONArray()
            for(entry in entries){
                val arm=requireNotNull(entry.rendererArm)
                val vector=PlanJProfileRegistry.rendererQualification[arm].second
                fun gl(role:String,fine:Boolean)="$role GLES:swap_observed atlas=${vector.atlas} instancing=${vector.instancing} damage=false fineSprites=$fine nativeHud=${if(role=="tower")vector.nativeRetainedTowerCandidate else vector.nativeRetainedHudCandidate} texture_acquired=true"
                val composition=if(vector.panel==PlanJProfileRegistry.PanelStrategy.COMBINED)"shared_window_layers" else "embedded_panel"
                val tower=if(vector.tower==PlanJProfileRegistry.TowerBackend.HWUI)
                    "tower HWUI:embedded_hwui_frame_commit composition=$composition rowOffscreen=${vector.rowOffscreen} fineTower=OFF" else gl("tower",vector.fineTower)
                val rawDetail=if(vector.combinedRaw)"combined_surface_swap flags=0" else "texture_acquired composition=panel_layer flags=0 full=true"
                val status=if(vector.fullRawMap)"ACTIVATED · map RAW_GLES:$rawDetail, tower RAW_GLES:$rawDetail"
                    else "ACTIVATED · ${gl("map",false)}, $tower"
                assertTrue(PlanVOverlayComparison.rendererQualified(status,arm))
                if(vector.tower==PlanJProfileRegistry.TowerBackend.HWUI){
                    assertFalse(PlanVOverlayComparison.rendererQualified(status.replace("embedded_hwui_frame_commit ",""),arm))
                    assertFalse(PlanVOverlayComparison.rendererQualified(status.replace("composition=$composition","composition=unknown"),arm))
                }
                if(vector.nativeRetainedHudCandidate || vector.nativeRetainedTowerCandidate)
                    assertFalse(PlanVOverlayComparison.rendererQualified(status.replace("nativeHud=true","nativeHud=false"),arm))
                if(vector.fullRawMap)
                    assertFalse(PlanVOverlayComparison.rendererQualified(status.replace("RAW_GLES:","GLES:"),arm))
                else assertFalse(PlanVOverlayComparison.rendererQualified(status.replace("GLES:swap_observed","GLES swap_observed"),arm))
                if(arm==5)assertTrue(!PlanVOverlayComparison.rendererQualified(status.replace("fineSprites=true","fineSprites=false"),arm))
                if(pair.needsTower)assertTrue(!PlanVOverlayComparison.rendererQualified("ACTIVATED · ${gl("map",false)}",arm,true))
                if(arm==3)assertTrue(!PlanVOverlayComparison.rendererQualified(status.replace("rowOffscreen=false","rowOffscreen=true"),arm))
                val window=OverlayRendererProofWindows.Window(capacity=4)
                val flags=(if(vector.atlas)1 else 0) or (if(vector.instancing)2 else 0) or
                    (if(vector.nativeRetainedHudCandidate)OverlayRendererProofWindows.RUST_HUD else 0)
                window.record(OverlayRendererProofWindows.Role.MAP,1,0,0,flags,timeNs=100)
                if(vector.tower==PlanJProfileRegistry.TowerBackend.GLES)
                    window.record(OverlayRendererProofWindows.Role.TOWER,if(vector.combinedRaw)1 else 2,0,0,
                        (flags and OverlayRendererProofWindows.RUST_HUD.inv()) or
                            (if(vector.nativeRetainedTowerCandidate)OverlayRendererProofWindows.RUST_HUD else 0) or
                            (if(vector.fineTower)32 else 0),timeNs=101)
                rows.put(JSONObject().put("cell",entry.id).put("qualification","QUALIFIED_INTERNAL")
                    .put("feeds",4).put("map",true).put("tower",true).put("routeEvidence","same")
                    .put("displayEvidence","same60").put("thermal",1).put("playbackSpeed",1.0)
                    .put("targetMeasurementStartMs",20_000).put("requestedWindowMs",120_000).put("detailedObserver",false)
                    .put("rendererArm",entry.rendererArm).put("rendererVerified",true).put("rendererStart",status).put("rendererEnd",status)
                    .put("windowStartMonoNs",90L).put("windowEndMonoNs",110L).put("rendererWindowEvidence",window.evidence(90L,110L))
                    .put("cpuPercentOneCore",110.0+arm))
            }
            fun result()=PlanVOverlayComparison.rendererEffects(rows,entries,config,true,true).getJSONArray("pairs")
            assertTrue((0..2).all{result().getJSONObject(it).optString("status")=="MATCHED_INTERNAL_ONLY"})
            val first=rows.getJSONObject(0)
            val evidence=first.remove("rendererWindowEvidence")
            assertEquals("RENDERER_NOT_VERIFIED",result().getJSONObject(0).optString("status"))
            first.put("rendererWindowEvidence",evidence)
            first.put("rendererEnd","FALLBACK_OR_INCONCLUSIVE")
            assertEquals("RENDERER_NOT_VERIFIED",result().getJSONObject(0).optString("status"))
        }
    }
    @Test fun sharedSurfaceRequiresBothRolesAndSameStableActualOwner() {
        val vector=PlanJProfileRegistry.rendererQualification
        assertEquals(vector[10].second.copy(combinedRaw=true),vector[11].second)
        fun row(map:Long,tower:Long?,replacement:Long?=null):JSONObject {
            val window=OverlayRendererProofWindows.Window(capacity=4)
            window.record(OverlayRendererProofWindows.Role.MAP,map,0,0,0,timeNs=100)
            tower?.let{window.record(OverlayRendererProofWindows.Role.TOWER,it,0,0,0,timeNs=101)}
            replacement?.let{window.record(OverlayRendererProofWindows.Role.MAP,it,0,0,0,timeNs=102)}
            return JSONObject().put("windowStartMonoNs",90L).put("windowEndMonoNs",110L)
                .put("rendererWindowEvidence",window.evidence(90L,110L))
        }
        assertTrue(PlanVOverlayComparison.rendererWindowQualified(row(1,1),11))
        assertTrue(PlanVOverlayComparison.rendererWindowQualified(row(1,2),10))
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row(1,1),10))
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row(1,2),11))
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row(1,null),11))
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row(1,1,2),11))
        assertEquals(OverlayRendererProofWindows.Role.MAP,OverlayRendererProofWindows.role("track-full-raw"))
        assertEquals(OverlayRendererProofWindows.Role.TOWER,OverlayRendererProofWindows.role("tower-full-raw"))
    }

    @Test fun rustHudActivationRequiresActualNativeDrawAndGlesBackend() {
        val rust = OverlayRendererProofWindows.RUST_HUD
        assertTrue(rustHudActivationMatches(false, 0))
        assertTrue(rustHudActivationMatches(true, rust))
        assertFalse(rustHudActivationMatches(true, 0))
        val map = "map GLES:swap_observed atlas=false instancing=false damage=false fineSprites=false nativeHud=true texture_acquired=true"
        val tower = "tower HWUI:embedded_hwui_frame_commit composition=embedded_panel rowOffscreen=true fineTower=OFF"
        val status = "ACTIVATED · $map, $tower"
        assertTrue(PlanVOverlayComparison.rendererQualified(status, 7))
        assertFalse(PlanVOverlayComparison.rendererQualified(status.replace("nativeHud=true", "nativeHud=false"), 7))
        assertFalse(PlanVOverlayComparison.rendererQualified(status.replace("map GLES:", "map RUST_GLES2_MARKER_LAYER:"), 7))
    }
    @Test fun rustTowerProofRequiresTowerNativeSwapWithoutChangingMap() {
        val map="map GLES:swap_observed atlas=false instancing=false damage=false fineSprites=false nativeHud=false texture_acquired=true"
        val tower="tower GLES:swap_observed atlas=false instancing=false damage=false fineSprites=false nativeHud=true texture_acquired=true"
        val status="ACTIVATED · $map, $tower"
        assertTrue(PlanVOverlayComparison.rendererQualified(status,9,true))
        assertFalse(PlanVOverlayComparison.rendererQualified(status.replace("nativeHud=true","nativeHud=false"),9,true))
        assertFalse(PlanVOverlayComparison.rendererQualified(status.replace("nativeHud=false","nativeHud=true"),9,true))
        val window=OverlayRendererProofWindows.Window(capacity=4)
        window.record(OverlayRendererProofWindows.Role.MAP,1,1,1,0,timeNs=100)
        window.record(OverlayRendererProofWindows.Role.TOWER,2,1,1,OverlayRendererProofWindows.RUST_HUD,timeNs=101)
        val row=JSONObject().put("windowStartMonoNs",90L).put("windowEndMonoNs",110L)
            .put("rendererWindowEvidence",window.evidence(90L,110L))
        assertTrue(PlanVOverlayComparison.rendererWindowQualified(row,9))
        row.getJSONObject("rendererWindowEvidence").getJSONObject("tower").put("nativeRustFrames",0)
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row,9))
    }
    @Test fun retainedHudRendererProofRequiresRustOnEveryMapSwap(){
        val window=OverlayRendererProofWindows.Window(capacity=4)
        window.record(OverlayRendererProofWindows.Role.MAP,7,1,1,OverlayRendererProofWindows.RUST_HUD,timeNs=100)
        val row=JSONObject().put("windowStartMonoNs",90L).put("windowEndMonoNs",110L)
            .put("rendererWindowEvidence",window.evidence(90L,110L))
        assertTrue(PlanVOverlayComparison.rendererWindowQualified(row,7))
        val missingRust=JSONObject(row.getJSONObject("rendererWindowEvidence").toString())
        missingRust.getJSONObject("map").put("nativeRustFrames",0)
        row.put("rendererWindowEvidence",missingRust)
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row,7))
    }
    @Test fun activationProofNeverCarriesBetweenSurfaceOrMotionGenerations(){
        val proof=OverlayEffectiveProofAccumulator()
        assertEquals(1,proof.observe(2,5,1))
        assertEquals(3,proof.observe(2,5,2))
        assertNull(proof.observe(2,5,1))
        assertEquals(0,proof.observe(3,5,0))
        assertEquals(1,proof.observe(3,5,1))
        assertEquals(0,proof.observe(3,6,0))
    }
    @Test fun rendererWindowUsesExactBoundariesAndRejectsTransientFallbackAndOwnerChanges(){
        val map=OverlayRendererProofWindows.Role.MAP
        fun row(window:OverlayRendererProofWindows.Window)=JSONObject()
            .put("windowStartMonoNs",10L).put("windowEndMonoNs",20L)
            .put("rendererWindowEvidence",window.evidence(10L,20L))
        val good=OverlayRendererProofWindows.Window(capacity=4)
        good.record(map,9,0,0,0,timeNs=9)
        good.record(map,9,1,0,1,timeNs=10)
        good.record(map,9,1,0,1,timeNs=20)
        good.record(map,10,2,0,0,timeNs=21)
        assertTrue(PlanVOverlayComparison.rendererWindowQualified(row(good),1))
        val fallback=OverlayRendererProofWindows.Window(capacity=4)
        fallback.record(map,9,1,0,1,timeNs=10)
        fallback.record(map,9,1,0,0,timeNs=15)
        fallback.record(map,9,1,0,1,timeNs=20)
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row(fallback),1))
        val resized=OverlayRendererProofWindows.Window(capacity=4)
        resized.record(map,9,1,0,1,timeNs=10)
        resized.record(map,9,2,0,1,timeNs=20)
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row(resized),1))
        val replaced=OverlayRendererProofWindows.Window(capacity=4)
        replaced.record(map,9,1,0,1,timeNs=10)
        replaced.record(map,10,1,0,1,timeNs=20)
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row(replaced),1))
        val stale=OverlayRendererProofWindows.Window(capacity=4)
        stale.record(map,9,1,0,1,stale=true,timeNs=10)
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row(stale),1))
        val overflow=OverlayRendererProofWindows.Window(capacity=1)
        overflow.record(map,9,1,0,1,timeNs=10)
        overflow.record(map,9,1,0,1,timeNs=20)
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row(overflow),1))
        val missing=OverlayRendererProofWindows.Window(capacity=1)
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row(missing),1))
    }
    @Test fun fineTowerRequiresItsOwnSwapsAndRejectsWholeRowFallback(){
        val window=OverlayRendererProofWindows.Window(capacity=4)
        window.record(OverlayRendererProofWindows.Role.MAP,1,0,0,1,timeNs=10)
        window.record(OverlayRendererProofWindows.Role.TOWER,2,0,0,33,timeNs=10)
        window.record(OverlayRendererProofWindows.Role.TOWER,2,0,0,1,timeNs=15)
        val row=JSONObject().put("windowStartMonoNs",10L).put("windowEndMonoNs",20L)
            .put("rendererWindowEvidence",window.evidence(10L,20L))
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row,5))
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row,4))
        assertFalse(PlanVOverlayComparison.rendererWindowQualified(row,1))
    }
    @Test fun enduranceUsesOnlyRequestedConfiguration(){
        val config=PlanVOverlayConfig(8)
        val cell=PlanVOverlayComparison.schedule(config,original,12).single().cell
        assertEquals(8,cell.count);assertSame(original,cell.overlay)
        assertEquals(600_000L,config.windowMs)
        assertTrue(config.replayRequiredMs(1.5f)>915_000)
    }
    @Test fun countsKeepObservedDistinctFromQualifiedAndPhysicalUnknown(){
        val rows=JSONArray().put(JSONObject().put("result","OBSERVED").put("qualification","QUALIFIED_INTERNAL"))
            .put(JSONObject().put("result","OBSERVED").put("qualification","UNVERIFIED_GEOMETRY"))
            .put(JSONObject().put("result","NOT_RUN"))
        val counts=PlanVOverlayComparison.windowCounts(rows)
        assertEquals(2,counts.getInt("observedWindows"))
        assertEquals(1,counts.getInt("qualifiedInternalWindows"))
        assertEquals(2,counts.getInt("unqualifiedOrNotRun"))
        assertEquals("UNKNOWN",counts.getString("physicalPresentation"))
    }
    @Test fun matchedCpuEffectsRejectChangedRenditionThermalAndObserver(){
        fun row(map:Boolean,cpu:Double)=JSONObject().put("feeds",4).put("block",2).put("map",map).put("tower",false)
            .put("qualification","QUALIFIED_INTERNAL").put("routeEvidence","clear720").put("thermal",1)
            .put("displayEvidence","internal60").put("playbackSpeed",1.5).put("detailedObserver",false)
            .put("targetMeasurementStartMs",30000L).put("cpuPercentOneCore",cpu)
        val off=row(false,115.0);val map=row(true,126.0)
        fun comparison():JSONObject{
            val values=PlanVOverlayComparison.effects(JSONArray().put(off).put(map))
            return (0 until values.length()).map { values.getJSONObject(it) }.single {
                it.getInt("feeds")==4 && it.getInt("block")==2 && it.getString("overlay")=="MAP"
            }
        }
        assertEquals(11.0,comparison().getDouble("cpuPercentagePointDelta"),0.0)
        map.remove("displayEvidence")
        assertFalse(comparison().getBoolean("matched"))
        map.put("displayEvidence","internal60")
        map.put("thermal",2)
        assertFalse(comparison().getBoolean("matched"));assertTrue(comparison().isNull("cpuPercentagePointDelta"))
    }
}
