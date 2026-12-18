package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanA2AutomaticScheduleTest {
    @Test fun build1197WindowCannotCountOutsideEventsAndCanCountNestedActivity() {
        val evidence = PlanA2ActivationEvidence
        for ((factor,event) in listOf(
            PlanA2AutomaticSchedule.Factor.NATIVE_LANE to PlanA2ActivationEvidence.Event.LANE_APPLIED,
            PlanA2AutomaticSchedule.Factor.A3_FUSED_MAP_POSE to PlanA2ActivationEvidence.Event.MAP_FUSED_DRAW
        )) {
            val session = evidence.begin()
            try {
                val start = System.nanoTime()
                val window = checkNotNull(evidence.beginWindow())
                evidence.mark(event)
                val observed = checkNotNull(evidence.finishWindow(window)).json()
                val end = System.nanoTime()
                val row = JSONObject().put("nativeActivation", observed)
                    .put("nativeActivationWindow", observed)
                    .put("windowStartMonoNs", start).put("windowEndMonoNs", end)
                assertEquals("ACTUAL_PROCESS_EVENT_OBSERVED", PlanA2AutomaticRunner.activation(row, factor, true))
                row.put("windowStartMonoNs", observed.getLong("startMonoNs") + 1)
                assertNotEquals("ACTUAL_PROCESS_EVENT_OBSERVED", PlanA2AutomaticRunner.activation(row, factor, true))
                row.put("windowStartMonoNs", start).put("windowEndMonoNs", observed.getLong("endMonoNs") - 1)
                assertNotEquals("ACTUAL_PROCESS_EVENT_OBSERVED", PlanA2AutomaticRunner.activation(row, factor, true))
            } finally {
                evidence.end(session)
            }
        }
    }

    @Test fun targetedA3AlwaysRunsBothArmsOfExactlyOnePair(){
        val full=PlanA2AutomaticSchedule.focusedA3Pairs(4,123L)
        for(pair in full){
            assertEquals(listOf(pair),PlanA2AutomaticSchedule.focusedA3Pairs(4,123L,pair.factor))
            assertEquals(setOf(false,true),pair.arms().toSet())
        }
        assertThrows(IllegalArgumentException::class.java){PlanA2AutomaticSchedule.focusedA3Pairs(8,123L,PlanA2AutomaticSchedule.Factor.ATLAS)}
    }

    @Test fun firstPassContainsEveryFactorBeforeExtraCountsAndUniquePairs() {
        val pairs=PlanA2AutomaticSchedule.pairs(4,123L)
        val a2Factors=PlanA2AutomaticSchedule.Factor.entries.filterNot{it.a3Only}
        assertEquals(a2Factors.toSet(),pairs.take(a2Factors.size).map{it.factor}.toSet())
        assertTrue(pairs.take(a2Factors.size).all{it.count==4})
        assertEquals(pairs.size,pairs.map{it.id}.distinct().size)
        assertEquals(pairs,PlanA2AutomaticSchedule.pairs(4,123L))
        for(pair in pairs){
            assertEquals(setOf(false,true),pair.arms().toSet())
            assertNotEquals(pair.armId(false),pair.armId(true))
            if(pair.factor.multiOnly)assertTrue(pair.count>1)
        }
        for(factor in PlanA2AutomaticSchedule.Factor.entries.filter{!it.overlayOnly&&!it.a3Only}){
            assertEquals(if(factor.multiOnly)setOf(4,8) else setOf(1,4,8),
                pairs.filter{it.factor==factor}.map{it.count}.toSet())
        }
        val one=PlanA2AutomaticSchedule.pairs(1,123L)
        assertEquals(a2Factors.toSet(),one.map{it.factor}.toSet())
        assertEquals(one.size,one.map{it.id}.distinct().size)
        assertTrue(one.take(a2Factors.size).filter{it.factor.multiOnly}.all{it.count==4})
        assertEquals(1,PlanA2AutomaticSchedule.preferred(3))
        assertEquals(4,PlanA2AutomaticSchedule.preferred(8))
        assertTrue(PlanA2AutomaticSchedule.excluded.containsKey("SLINT"))
        assertEquals(1_800_000L,PlanA2AutomaticSchedule.TOTAL_MS)
        assertTrue(PlanA2AutomaticSchedule.RESTORE_RESERVE_MS>=60_000L)
    }

    @Test fun focusedA3ScreenIncludesOnlyCurrentlyRunnableCandidates(){
        val pairs=PlanA2AutomaticSchedule.focusedA3Pairs(4,12L)
        assertEquals(listOf(PlanA2AutomaticSchedule.Factor.SELECTION_CANDIDATE,
            PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD,PlanA2AutomaticSchedule.Factor.NATIVE_LANE,
            PlanA2AutomaticSchedule.Factor.A3_FUSED_MAP_POSE,PlanA2AutomaticSchedule.Factor.A3_RUST_RETAINED_HUD,PlanA2AutomaticSchedule.Factor.A3_RUST_RETAINED_TOWER),pairs.map{it.factor})
        assertTrue(pairs.all{it.count==4&&it.arms().toSet()==setOf(false,true)})
        assertEquals(A2RendererPair.RUST_RETAINED_HUD,PlanA2AutomaticSchedule.Factor.A3_RUST_RETAINED_HUD.rendererPair)
        assertEquals(A2RendererPair.RUST_RETAINED_TOWER,PlanA2AutomaticSchedule.Factor.A3_RUST_RETAINED_TOWER.rendererPair)
        assertTrue(A2RendererPair.RUST_RETAINED_TOWER.needsTower)
        assertFalse(PlanA2AutomaticSchedule.pairs(4,123L).any{it.factor.a3Only})
        assertEquals(pairs,PlanA2AutomaticSchedule.focusedA3Pairs(4,12L))
    }

    @Test fun residualA2CanBeScreenedWithoutRepeatingFullA3() {
        for ((factor,count) in PlanA2AutomaticSchedule.residualA2Pairs) {
            val pair=PlanA2AutomaticSchedule.focusedA3Pairs(count,42L,factor).single()
            assertEquals(factor,pair.factor)
            assertEquals(count,pair.count)
            assertEquals(setOf(false,true),pair.arms().toSet())
        }
        assertEquals(6,PlanA2AutomaticSchedule.focusedA3Pairs(4,42L).size)
    }

    @Test fun shortWindowObservationStillRequiresRendering() {
        val minimum=PlanA2AutomaticSchedule.WINDOW_MS-1_000L
        assertNull(PlanRBenchmarkQualification.playbackStatus(12_000,12_000,250,minimum))
        assertEquals("STALL_OBSERVED",PlanRBenchmarkQualification.playbackStatus(12_000,12_000,0,minimum))
        assertEquals("INCOMPLETE_WINDOW",PlanRBenchmarkQualification.playbackStatus(10_000,10_000,250,minimum))
    }

    @Test fun flagsAreOneFactorAndNoControlFlag() {
        for(factor in PlanA2AutomaticSchedule.Factor.entries){
            val a=PlanA2AutomaticRunner.Flags.forArm(factor,false).json()
            val b=PlanA2AutomaticRunner.Flags.forArm(factor,true).json()
            assertTrue(a.keys().asSequence().none{a.getBoolean(it)})
            assertEquals(if(factor.overlayOnly)0 else 1,b.keys().asSequence().count{b.getBoolean(it)})
        }
    }

    @Test fun selectionCandidateArmsShareInstalledMultiFeedBaseline(){
        val factor=PlanA2AutomaticSchedule.Factor.SELECTION_CANDIDATE
        assertEquals(1,PlanA2AutomaticRunner.selectionCandidateBaseline(factor,1))
        assertEquals(2,PlanA2AutomaticRunner.selectionCandidateBaseline(factor,4))
        assertEquals(2,PlanA2AutomaticRunner.selectionCandidateBaseline(factor,8))
        assertEquals(2,PlanA2AutomaticRunner.selectionCandidateBaseline(PlanA2AutomaticSchedule.Factor.DESCRIPTOR_ONLY,4))
        assertEquals(2,PlanA2AutomaticRunner.selectionCandidateBaseline(PlanA2AutomaticSchedule.Factor.DESCRIPTOR_ONLY,8))
        assertEquals(1,PlanA2AutomaticRunner.selectionCandidateBaseline(PlanA2AutomaticSchedule.Factor.MAP_POSE,8))
        val row=JSONObject().put("result","NOT_EXERCISED_SINGLE_FEED_ROUTE")
        assertEquals("NOT_EXERCISED_SINGLE_FEED_ROUTE",PlanA2AutomaticRunner.activation(
            row, factor, true))
    }

    @Test fun actualLateNativeEventContaminatesDisabledControl() {
        val factor=PlanA2AutomaticSchedule.Factor.MAP_POSE
        fun receipt(draws:Int,failures:Int)=JSONObject().put("nativeActivation",JSONObject().put("counts",
            JSONObject().put("MAP_NATIVE_DRAW",draws).put("MAP_FALLBACK",failures)))
        assertEquals("CONTROL_REQUEST_ONLY",PlanA2AutomaticRunner.activation(receipt(0,0),factor,false))
        assertEquals("UNEXPECTED_NATIVE_EVENT_IN_INACTIVE_ARM",PlanA2AutomaticRunner.activation(receipt(1,0),factor,false))
        assertEquals("ACTUAL_PROCESS_EVENT_OBSERVED",PlanA2AutomaticRunner.activation(receipt(1,0),factor,true))
        assertEquals("NATIVE_FALLBACK_OBSERVED",PlanA2AutomaticRunner.activation(receipt(1,1),factor,true))
        assertEquals("REQUEST_RETAINED_NOT_ACTIVATION_PROOF",PlanA2AutomaticRunner.activation(receipt(0,0),factor,true))
    }

    @Test fun selectionAuthorityRequiresActualReducerEventAndHonoursNotExercised(){
        val factor=PlanA2AutomaticSchedule.Factor.SELECTION_CANDIDATE
        fun row(result:String,vararg counts:Pair<String,Long>)=JSONObject().put("result",result)
            .put("nativeActivation",JSONObject().put("counts",JSONObject().also{json->
                counts.forEach{(key,value)->json.put(key,value)}
            }))
        assertEquals("REQUEST_RETAINED_NOT_ACTIVATION_PROOF",PlanA2AutomaticRunner.activation(
            row("OBSERVED","SEEK_CANDIDATE_MATCH" to 1,"CONTROL_CANDIDATE_MATCH" to 1),factor,true))
        assertEquals("ACTUAL_PROCESS_EVENT_OBSERVED",PlanA2AutomaticRunner.activation(
            row("OBSERVED","SELECTION_CANDIDATE_MATCH" to 1),factor,true))
        assertEquals("NOT_EXERCISED_SINGLE_FEED_ROUTE",PlanA2AutomaticRunner.activation(
            row("NOT_EXERCISED_SINGLE_FEED_ROUTE","SELECTION_CANDIDATE_MATCH" to 1),factor,true))
        assertEquals("NATIVE_FALLBACK_OBSERVED",PlanA2AutomaticRunner.activation(
            row("OBSERVED","SELECTION_CANDIDATE_MATCH" to 1,"SELECTION_FALLBACK" to 1),factor,true))
    }

    @Test fun towerRendererOnlyPermitsTowerOrderEventInItsCandidateArm() {
        val factor=PlanA2AutomaticSchedule.Factor.A3_RUST_RETAINED_TOWER
        fun row(vararg events:Pair<String,Long>)=JSONObject().put("rendererVerified",true)
            .put("nativeActivation",JSONObject().put("counts",JSONObject().also{json->
                events.forEach{(name,value)->json.put(name,value)}
            })).put("windowStartMonoNs",1L).put("windowEndMonoNs",100L)
            .put("nativeActivationWindow",JSONObject().put("startMonoNs",2L).put("endMonoNs",99L).put("counts",JSONObject().also{json->events.forEach{(name,value)->json.put(name,value)}}))
        assertEquals("REQUEST_RETAINED_NOT_ACTIVATION_PROOF",PlanA2AutomaticRunner.activation(row(),factor,true))
        assertEquals("RENDERER_WINDOW_VERIFIED",PlanA2AutomaticRunner.activation(
            row("TOWER_ORDER_APPLIED" to 1),factor,true))
        assertEquals("UNEXPECTED_NATIVE_EVENT_IN_INACTIVE_ARM",PlanA2AutomaticRunner.activation(
            row("TOWER_ORDER_APPLIED" to 1),factor,false))
        assertEquals("NATIVE_FALLBACK_OBSERVED",PlanA2AutomaticRunner.activation(
            row("TOWER_ORDER_APPLIED" to 1,"TOWER_ORDER_FALLBACK" to 1),factor,true))
        assertEquals("UNEXPECTED_NATIVE_EVENT_IN_INACTIVE_ARM",PlanA2AutomaticRunner.activation(
            row("TOWER_ORDER_APPLIED" to 1,"MAP_NATIVE_DRAW" to 1),factor,true))
    }

    @Test fun mapRendererRequiresActualRetainedPoseInsideWindow() {
        val factor=PlanA2AutomaticSchedule.Factor.A3_RUST_RETAINED_HUD
        fun row(vararg events:Pair<String,Long>)=JSONObject().put("rendererVerified",true)
            .put("nativeActivation",JSONObject().put("counts",JSONObject().also{json->
                events.forEach{(name,value)->json.put(name,value)}
            })).put("windowStartMonoNs",1L).put("windowEndMonoNs",100L)
            .put("nativeActivationWindow",JSONObject().put("startMonoNs",2L).put("endMonoNs",99L).put("counts",JSONObject().also{json->events.forEach{(name,value)->json.put(name,value)}}))
        assertEquals("REQUEST_RETAINED_NOT_ACTIVATION_PROOF",PlanA2AutomaticRunner.activation(row(),factor,true))
        assertEquals("RENDERER_WINDOW_VERIFIED",PlanA2AutomaticRunner.activation(row("HUD_RETAINED_POSE_APPLIED" to 1),factor,true))
        assertEquals("REQUEST_RETAINED_NOT_ACTIVATION_PROOF",PlanA2AutomaticRunner.activation(row("HUD_RETAINED_POSE_APPLIED" to 1).apply{remove("nativeActivationWindow")},factor,true))
        assertEquals("UNEXPECTED_NATIVE_EVENT_IN_INACTIVE_ARM",PlanA2AutomaticRunner.activation(row("HUD_RETAINED_POSE_APPLIED" to 1),factor,false))
        assertEquals("NATIVE_FALLBACK_OBSERVED",PlanA2AutomaticRunner.activation(row("HUD_RETAINED_POSE_REJECTED" to 1),factor,true))
    }

    @Test fun nativeIndexMissAloneDoesNotQualifyWarmCacheReuse() {
        val factor=PlanA2AutomaticSchedule.Factor.METADATA_INDEX
        fun row(vararg counts:Pair<String,Long>)=JSONObject().put("nativeActivation",JSONObject().put("counts",
            JSONObject().also{json->counts.forEach{(key,value)->json.put(key,value)}}))
        assertEquals("NATIVE_INDEX_MISS_ONLY_WARM_REUSE_NOT_EXERCISED",PlanA2AutomaticRunner.activation(
            row("INDEX_CANDIDATE_MISS" to 2),factor,true))
        assertEquals("ACTUAL_PROCESS_EVENT_OBSERVED",PlanA2AutomaticRunner.activation(
            row("INDEX_CANDIDATE_MISS" to 2,"INDEX_CANDIDATE_HIT" to 1),factor,true))
        assertEquals("NATIVE_FALLBACK_OBSERVED",PlanA2AutomaticRunner.activation(
            row("INDEX_CANDIDATE_MISS" to 2,"INDEX_CANDIDATE_FALLBACK" to 1),factor,true))
    }

    @Test fun a3RequiresActualFusedOrNativePayloadPathNotOnlyLegacyCandidate(){
        fun row(vararg counts:Pair<String,Long>)=JSONObject().put("nativeActivation",JSONObject().put("counts",
            JSONObject().also{json->counts.forEach{(key,value)->json.put(key,value)}}))
            .put("windowStartMonoNs",1L).put("windowEndMonoNs",100L)
            .put("nativeActivationWindow",JSONObject().put("startMonoNs",2L).put("endMonoNs",99L).put("counts",JSONObject().also{json->counts.forEach{(key,value)->json.put(key,value)}}))
        val fused=PlanA2AutomaticSchedule.Factor.A3_FUSED_MAP_POSE
        assertEquals("NATIVE_FALLBACK_OBSERVED",PlanA2AutomaticRunner.activation(row("MAP_NATIVE_DRAW" to 1,"MAP_LEGACY_PACKET_DRAW" to 1),fused,true))
        assertEquals("ACTUAL_PROCESS_EVENT_OBSERVED",PlanA2AutomaticRunner.activation(row("MAP_FUSED_DRAW" to 1),fused,true))
        assertEquals("REQUEST_RETAINED_NOT_ACTIVATION_PROOF",PlanA2AutomaticRunner.activation(row("MAP_FUSED_DRAW" to 1).apply{remove("nativeActivationWindow")},fused,true))
        assertEquals("NATIVE_FALLBACK_OBSERVED",PlanA2AutomaticRunner.activation(row("MAP_FUSED_DRAW" to 1,"MAP_LEGACY_PACKET_DRAW" to 1),fused,true))
        val metadata=PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD
        assertEquals("REQUEST_RETAINED_NOT_ACTIVATION_PROOF",PlanA2AutomaticRunner.activation(row("INDEX_CANDIDATE_HIT" to 1),metadata,true))
        assertEquals("REQUEST_RETAINED_NOT_ACTIVATION_PROOF",PlanA2AutomaticRunner.activation(row("INDEX_CANDIDATE_HIT" to 1,"METADATA_NATIVE_PAYLOAD_READ" to 1),metadata,true))
        assertEquals("ACTUAL_PROCESS_EVENT_OBSERVED",PlanA2AutomaticRunner.activation(row("INDEX_CANDIDATE_HIT" to 1,"METADATA_NATIVE_PAYLOAD_READ" to 1,"METADATA_NATIVE_MUTATION_APPLIED" to 1),metadata,true))
        assertEquals("NATIVE_FALLBACK_OBSERVED",PlanA2AutomaticRunner.activation(row("INDEX_CANDIDATE_HIT" to 1,"METADATA_NATIVE_PAYLOAD_READ" to 1,"METADATA_PAYLOAD_FALLBACK" to 1),metadata,true))
    }

    @Test fun descriptorTrialSeparatesIneligibleRouteFromFailedActivation(){
        val factor=PlanA2AutomaticSchedule.Factor.DESCRIPTOR_ONLY
        fun receipt(vararg counts:Pair<String,Long>)=JSONObject().put("nativeActivation",JSONObject().put("counts",
            JSONObject().also{json->counts.forEach{(key,value)->json.put(key,value)}}))
        assertEquals("NOT_EXERCISED_NO_ELIGIBLE_ROUTE",PlanA2AutomaticRunner.activation(receipt(),factor,true))
        assertEquals("NOT_EXERCISED_NO_ELIGIBLE_ROUTE",PlanA2AutomaticRunner.activation(
            receipt("DESCRIPTOR_NOT_ELIGIBLE" to 1),factor,true))
        assertEquals("ELIGIBLE_ROUTE_NOT_ACTIVATED",PlanA2AutomaticRunner.activation(
            receipt("DESCRIPTOR_ELIGIBLE" to 1),factor,true))
        assertEquals("ACTUAL_PROCESS_EVENT_OBSERVED",PlanA2AutomaticRunner.activation(
            receipt("DESCRIPTOR_CREATED" to 1),factor,true))
    }

    @Test fun sourceTimelinePairsRequireActualTransferAndUseOnlyTransitionCpu() {
        val factor=PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE
        val pair=PlanA2AutomaticSchedule.Pairing(factor,4,false)
        fun activation(vararg keys:String)=JSONObject().put("nativeActivation",JSONObject().put("counts",
            JSONObject().also{json->keys.forEach{json.put(it,1)}}))
        assertEquals("SOURCE_TIMELINE_TRANSFER_ACKNOWLEDGED",
            PlanA2AutomaticRunner.activation(activation("SOURCE_TIMELINE_TRANSFERRED"),factor,true))
        assertEquals("SOURCE_TIMELINE_FALLBACK_OBSERVED",
            PlanA2AutomaticRunner.activation(activation("SOURCE_TIMELINE_TRANSFERRED","SOURCE_TIMELINE_FALLBACK"),factor,true))
        assertEquals("UNEXPECTED_NATIVE_EVENT_IN_INACTIVE_ARM",
            PlanA2AutomaticRunner.activation(activation("SOURCE_TIMELINE_TRANSFERRED"),factor,false))
        fun row(candidate:Boolean):JSONObject {
            val sizes=JSONObject().also { obj -> repeat(4){obj.put("feed$it",JSONArray().put(1280).put(720))} }
            val state=JSONObject().put("sourceRenditions",sizes).put("presentationPath","LOCAL")
                .put("outputDisplayId",0).put("route","CLEAR_FINITE").put("map","TRACK").put("tower",true)
            val sample=JSONObject().put("thermalStatus",0).put("deviceEvidence",JSONObject()
                .put("displayEvidenceScope","ATTACHED_VIDEO_OUTPUT").put("displayId",0)
                .put("displayModeId",1).put("displayRefreshHz",60.0))
            return JSONObject().put("cell",pair.armId(candidate)).put("feeds",4).put("result","OBSERVED")
                .put("geometryVerdict","PASS").put("durationMs",12_000L).put("advancedMs",12_000L)
                .put("windowStartMediaMs",2000L).put("targetMeasurementStartMs",2000L)
                .put("cpuMs",12_000L).put("activationEvidence",if(candidate)"SOURCE_TIMELINE_TRANSFER_ACKNOWLEDGED" else "CONTROL_REQUEST_ONLY")
                .put("start",state).put("end",state).put("samples",JSONArray().put(state))
                .put("systemSamples",JSONArray().put(sample))
                .put("selectionTransitionObservation",JSONObject()
                    .put("scope","PROCESS_CPU_DURING_SELECTION_TO_INTERNAL_READINESS_NOT_SCANOUT")
                    .put("elapsedMs",if(candidate)800L else 1200L)
                    .put("processCpuMs",if(candidate)500L else 600L))
        }
        fun compare(a:JSONObject,b:JSONObject)=PlanA2AutomaticRunner.comparisons(
            JSONArray().put(a).put(b),listOf(pair),true,true).getJSONObject(0)
        val score=compare(row(false),row(true))
        assertEquals("MATCHED_TRANSITION_SCREEN_ONLY",score.getString("status"))
        assertEquals(-400L,score.getLong("selectionTransitionElapsedDeltaMs"))
        assertEquals(-100L,score.getLong("selectionTransitionCpuDeltaMs"))
        assertTrue(score.isNull("cpuPercentagePointDelta"))
        val receipts=JSONArray()
        PlanA22Resume.seal(receipts,JSONArray().put(row(false)),pair,123L,true,true)
        assertEquals(0,receipts.length())
        PlanA22Resume.seal(receipts,JSONArray().put(row(false)).put(row(true)),pair,123L,false,true)
        assertEquals(0,receipts.length())
        PlanA22Resume.seal(receipts,JSONArray().put(row(false)).put(row(true)),pair,123L,true,true)
        assertEquals(1,receipts.length())
        val prior=JSONObject().put("sealedPairReceipts",receipts)
        assertEquals(setOf(pair.id),PlanA22Resume.ids(PlanA22Resume.validReceipts(prior,listOf(pair))))
        receipts.getJSONObject(0).getJSONArray("arms").getJSONObject(1).remove("selectionTransitionObservation")
        assertEquals(0,PlanA22Resume.validReceipts(prior,listOf(pair)).length())
        val changed=row(true).apply {
            getJSONArray("systemSamples").put(JSONObject().put("thermalStatus",0).put("deviceEvidence",JSONObject()
                .put("displayEvidenceScope","ATTACHED_VIDEO_OUTPUT").put("displayId",0)
                .put("displayModeId",2).put("displayRefreshHz",120.0)))
        }
        assertEquals("DISPLAY_MODE_CHANGED_DURING_WINDOW",compare(row(false),changed).getString("candidateDisplayMismatch"))
        assertEquals("UNVERIFIED_OR_INCOMPLETE",compare(row(false),changed).getString("status"))

        assertEquals("UNVERIFIED_OR_INCOMPLETE",compare(row(false),row(true).apply{remove("selectionTransitionObservation")}).getString("status"))
    }

    @Test fun nativeLaneRequiresEventsInsideCpuWindow() {
        val factor=PlanA2AutomaticSchedule.Factor.NATIVE_LANE
        fun row(inWindow:Boolean,fallback:Boolean=false)=JSONObject()
            .put("nativeActivation",JSONObject().put("counts",JSONObject()
                .put("LANE_APPLIED",4).put("LANE_FALLBACK",if(fallback)1 else 0)))
            .put("windowStartMonoNs",1L).put("windowEndMonoNs",100L)
            .put("nativeActivationWindow",JSONObject().put("startMonoNs",2L).put("endMonoNs",99L)
                .put("counts",JSONObject().put("LANE_APPLIED",if(inWindow)1 else 0)))
        assertEquals("LANE_ACTIVE_OUTSIDE_MEASUREMENT_WINDOW",PlanA2AutomaticRunner.activation(row(false),factor,true))
        assertEquals("ACTUAL_PROCESS_EVENT_OBSERVED",PlanA2AutomaticRunner.activation(row(true),factor,true))
        assertEquals("NATIVE_FALLBACK_OBSERVED",PlanA2AutomaticRunner.activation(row(true,true),factor,true))
    }

    @Test fun screenCompletionRejectsObservedButUnactivatedCandidatesAndDuplicateArms() {
        val pair=PlanA2AutomaticSchedule.Pairing(PlanA2AutomaticSchedule.Factor.NATIVE_LANE,4,false)
        fun row(candidate:Boolean,proof:String)=JSONObject().put("cell",pair.armId(candidate))
            .put("result","OBSERVED").put("activationEvidence",proof)
        val control=row(false,"CONTROL_REQUEST_ONLY")
        val unavailable=row(true,"REQUEST_RETAINED_NOT_ACTIVATION_PROOF")
        val active=row(true,"ACTUAL_PROCESS_EVENT_OBSERVED")
        assertEquals("COMPLETE_WITH_UNAVAILABLE_OR_UNQUALIFIED_ARMS",
            PlanA2AutomaticRunner.screeningCompletion(JSONArray().put(control).put(unavailable),listOf(pair)))
        assertEquals("COMPLETE_WITH_UNAVAILABLE_OR_UNQUALIFIED_ARMS",
            PlanA2AutomaticRunner.screeningCompletion(JSONArray().put(control).put(active).put(active),listOf(pair)))
        assertEquals("COMPLETE",PlanA2AutomaticRunner.screeningCompletion(JSONArray().put(control).put(active),listOf(pair)))
    }

    @Test fun missingOrUnmatchedRowsNeverYieldAnEffect() {
        val pair=PlanA2AutomaticSchedule.Pairing(PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD,4,false)
        fun row(candidate:Boolean,display:Int=0,proof:String=if(candidate)"ACTUAL_PROCESS_EVENT_OBSERVED" else "CONTROL_REQUEST_ONLY"):JSONObject{
            val renditions = JSONObject()
            repeat(pair.count) { renditions.put("feed-$it", JSONArray().put(1920).put(1080)) }
            val state=JSONObject().put("sourceRenditions",renditions)
                .put("presentationPath","LOCAL").put("outputDisplayId",display).put("route","DIRECT_REPLAY").put("map","TRACK").put("tower",false)
            val sample=JSONObject().put("thermalStatus",0).put("deviceEvidence",JSONObject()
                .put("displayEvidenceScope","ATTACHED_VIDEO_OUTPUT").put("displayId",display).put("displayModeId",1).put("displayRefreshHz",60.0))
            return JSONObject().put("cell",pair.armId(candidate)).put("feeds",pair.count).put("result","OBSERVED")
                .put("geometryVerdict","PASS").put("durationMs",12_000L).put("advancedMs",12_000L)
                .put("windowStartMediaMs",2_000L).put("targetMeasurementStartMs",2_000L)
                .put("cpuMs",if(candidate)6_000L else 12_000L).put("activationEvidence",proof)
                .put("start",state).put("end",state).put("samples",JSONArray().put(state))
                .put("systemSamples",JSONArray().put(sample))
        }
        fun compare(vararg rows:JSONObject,networkStable:Boolean=true,identityVerified:Boolean=true)=
            PlanA2AutomaticRunner.comparisons(JSONArray(rows.toList()),listOf(pair),networkStable,identityVerified).getJSONObject(0)
        assertTrue(compare(row(false)).isNull("cpuPercentagePointDelta"))
        assertTrue(compare(row(false),row(true,display=1)).isNull("cpuPercentagePointDelta"))
        assertTrue(compare(row(false),row(true,proof="REQUEST_RETAINED_NOT_ACTIVATION_PROOF")).isNull("cpuPercentagePointDelta"))
        assertTrue(compare(row(false,proof="UNEXPECTED_NATIVE_EVENT_IN_INACTIVE_ARM"),row(true)).isNull("cpuPercentagePointDelta"))
        assertTrue(compare(row(false),row(true),networkStable=false).isNull("cpuPercentagePointDelta"))
        assertTrue(compare(row(false),row(true),identityVerified=false).isNull("cpuPercentagePointDelta"))
        assertEquals(-50.0,compare(row(false),row(true)).getDouble("cpuPercentagePointDelta"),0.001)
        assertEquals("UNVERIFIED",compare(row(false),row(true)).getString("physicalAcceptance"))
        val misses = row(true, proof = "NATIVE_INDEX_MISS_ONLY_WARM_REUSE_NOT_EXERCISED")
        val refusals = JSONObject().put("PLAYLIST_STORE_NO_FRESHNESS", 4)
            .put("PLAYLIST_STORE_NO_FRESHNESS_URI_MISMATCH", 4)
        misses.put("metadataAdmissionDeltas", refusals)
        assertEquals("PROVIDER_METADATA_FINAL_URI_UNVERIFIED", compare(row(false), misses).getString("qualificationReason"))
        assertTrue(compare(row(false), misses).isNull("cpuPercentagePointDelta"))
        refusals.put("PLAYLIST_STORE_NO_FRESHNESS_URI_MISMATCH", 0)
        assertEquals("PROVIDER_DID_NOT_OFFER_FRESH_CACHEABLE_METADATA",
            compare(row(false), misses).getString("qualificationReason"))
        val stableControl=row(false)
        val adaptedCandidate=row(true)
        adaptedCandidate.getJSONObject("end").put("sourceRenditions",JSONObject().put("main",JSONArray().put(1280).put(720)))
        adaptedCandidate.getJSONArray("samples").put(JSONObject().put("sourceRenditions",
            JSONObject().put("main",JSONArray().put(1280).put(720))))
        assertTrue("adaptive rendition changes must invalidate the pair",
            compare(stableControl,adaptedCandidate).isNull("cpuPercentagePointDelta"))
    }
    @Test fun rendererOnlyDoesNotRebuildSelectionBetweenArms() {
        for(factor in PlanA2AutomaticSchedule.Factor.entries.filter{it.overlayOnly})
            assertEquals(4,PlanA2AutomaticRunner.selectionCandidateBaseline(factor,4))
    }
}
