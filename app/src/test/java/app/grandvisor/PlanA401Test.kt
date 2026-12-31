package app.grandvisor

import org.json.JSONArray
import app.grandvisor.tiled.FiniteArchiveMetadataReuse.Supply
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanA401Test {
    @Test fun pairedPickerIsIndependentOfTheFullLadderAndAlwaysRestoresTheProgramme() {
        assertTrue(PlanA401.pairedPicks(2).isEmpty())
        for (limit in 3..8) {
            val steps = PlanA401.pairedPicks(limit)
            assertEquals(if (limit >= 5) listOf(3, 5, 1) else listOf(3, 1), steps.map { it.slots.size })
            var prior = listOf(0)
            for (step in steps.dropLast(1)) {
                assertEquals(prior, step.slots.dropLast(2))
                assertTrue(step.slots.all { it < limit })
                assertTrue(step.dwellMs in 1L..2500L)
                prior = step.slots
            }
            assertEquals(listOf(0), steps.last().slots)
        }
    }

    @Test fun negativeEvidenceIsDistinguishedFromMissingInstrumentationAndLateHits() {
        fun capture(lanes: List<Supply>, retained: Boolean = true): JSONObject {
            val timing = A4SwitchTiming(100)
            timing.pickerSupplyAtActivation(lanes, false, retained, 900.0)
            timing.pickerSupplyAtActivation(listOf(Supply.RESIDENT), false, true, 300.0)
            return timing.snapshot().getJSONObject("verifiedReadinessAtActivation")
        }
        for (stage in listOf(Supply.MASTER, Supply.PLAYLIST, Supply.INIT, Supply.VIDEO)) {
            val evidence = capture(listOf(Supply.RESIDENT, stage))
            assertEquals("MISSING_INPUTS", evidence.getString("state"))
            assertEquals(stage.name, evidence.getJSONArray("incomingSupply").getString(1))
        }
        assertEquals("UNVERIFIED", capture(listOf(Supply.UNKNOWN)).getString("state"))
        assertEquals("INCOMING_INPUTS_RESIDENT", capture(listOf(Supply.RESIDENT), false).getString("state"))
        assertEquals("ALL_INPUTS_RESIDENT", capture(listOf(Supply.RESIDENT)).getString("state"))
    }

    @Test fun releaseScreenKeepsLateCacheUseOutOfActivationReadiness() {
        val timing = JSONObject()
            .put("atIntent", JSONObject().put("incomingCount", 1).put("incomingAlreadyInstalled", 0)
                .put("requestedMissingFromAtlas", 1))
            .put("pickerPromoted", true).put("pickerAllReadyBeforeApply", true)
            .put("pickerFragmentBeforeApply", true)
        val row = JSONObject().put("operation", "ADD").put("targetFeeds", 2)
            .put("switchTiming", timing).put("videoReadPath", "CACHE")
            .put("allRequestedFramesVerified", true).put("verdict", "SLOW").put("observedVideoDecoders", 1)
        fun screen(ms: Double) = PlanA401.releaseTiming(row.put("handlerToMovingLayoutSubmissionMs", ms))
        val unverified = screen(2000.0)
        assertEquals("READINESS_UNVERIFIED", unverified.getString("outcome"))
        assertEquals("UPPER_BOUND", unverified.getString("limitScope"))
        assertEquals("OVER_LIMIT", screen(3500.01).getString("outcome"))
        timing.put("verifiedReadinessAtActivation", JSONObject().put("state", "ALL_INPUTS_RESIDENT"))
        assertEquals("WITHIN_SUBMISSION_LIMIT", screen(2500.0).getString("outcome"))
        assertEquals("OVER_LIMIT", screen(2500.01).getString("outcome"))
        timing.put("verifiedReadinessAtActivation", JSONObject().put("state", "VERIFIED_CUT").put("cutWaitMs", 400.0))
        assertEquals("OVER_LIMIT", screen(502.0).getString("outcome"))
        assertEquals("WITHIN_SUBMISSION_LIMIT", screen(500.0).getString("outcome"))
        row.put("allRequestedFramesVerified", false)
        assertEquals("UNVERIFIED", screen(12.0).getString("outcome"))
        row.put("failureReason", "TIMED_OUT")
        assertEquals("FAILED", screen(12.0).getString("outcome"))
    }

    @Test fun releaseScreenMeasuresIncomingUninstalledCamerasAndKeepsMissingAttempts() {
        val oneIncoming = JSONObject().put("incomingCount", 2).put("incomingAlreadyInstalled", 1)
            .put("requestedMissingFromAtlas", 1)
        val timing = JSONObject().put("atIntent", oneIncoming)
            .put("verifiedReadinessAtActivation", JSONObject().put("state", "MISSING_INPUTS"))
        val row = JSONObject().put("operation", "ADD").put("targetFeeds", 8).put("switchTiming", timing)
            .put("allRequestedFramesVerified", true).put("verdict", "SLOW").put("observedVideoDecoders", 1)
            .put("handlerToMovingLayoutSubmissionMs", 4000.0)
        assertEquals(3500, PlanA401.releaseTiming(row).getInt("limitMs"))
        assertEquals("OVER_LIMIT", PlanA401.releaseTiming(row).getString("outcome"))
        row.put("operation", "REMOVE")
        assertEquals("COLD_OR_PARTIAL", PlanA401.releaseTiming(row).getString("readiness"))
        oneIncoming.put("requestedMissingFromAtlas", 2)
        val report = PlanA401.releaseTimingSummary(JSONArray().put(row).put(JSONObject()), 3)
        assertEquals(4500, row.getJSONObject("releaseTiming").getInt("limitMs"))
        assertEquals("UNVERIFIED", report.getString("physicalAcceptance"))
        assertEquals(1, report.getInt("notRun"))
        assertEquals(1, report.getJSONObject("outcomes").getInt("WITHIN_SUBMISSION_LIMIT"))
        assertEquals(1, report.getJSONObject("outcomes").getInt("UNVERIFIED"))
    }
    @Test fun controlledReadPreparationAndCallbackDelaysAreIndependentlyVisible() {
        fun result(network:Int=300,prepare:Int=100,claim:Int=20,sync:Int=700,decoder:Int=10,
                   missing:Boolean=false):JSONObject? {
            val arm=network+prepare
            val queue=JSONObject().put("group",274).put("armedFromTapNs",arm*1_000_000L)
                .put("claimFromTapNs",(arm+claim)*1_000_000L)
                .put("openedFromTapNs",(arm+claim+5)*1_000_000L)
                .put("submittedFromTapNs",(arm+sync+decoder)*1_000_000L)
            fun read(start:Int,end:Int)=JSONObject().put("completed",true).put("beginMs",start).put("endMs",end)
            val timing=JSONObject().put("dropped",if(missing)1 else 0)
                .put("arms",JSONArray().put(JSONObject().put("group",274).put("expectedWaitMs",sync)))
                .put("reads",JSONArray().put(read(25,network)).put(read(0,network/2))
                    .put(JSONObject().put("source","CACHE")).put(read(arm+100,arm+120)))
            return A4SwitchPhases.report(timing,queue,12.0)
        }
        val control=checkNotNull(result())
        assertEquals(300.0,control.getDouble("readUnionMs"),0.001)
        assertEquals(100.0,control.getDouble("otherPreArmMs"),0.001)
        assertEquals(685.0,control.getDouble("openToCallbackMs"),0.001)
        assertEquals(10.0,control.getDouble("callbackMinusScheduleMs"),0.001)
        assertEquals(600.0,result(network=600)!!.getDouble("readUnionMs"),0.001)
        assertEquals(400.0,result(prepare=400)!!.getDouble("otherPreArmMs"),0.001)
        assertEquals(80.0,result(claim=80)!!.getDouble("armToClaimMs"),0.001)
        assertEquals(10.0,result(sync=900)!!.getDouble("callbackMinusScheduleMs"),0.001)
        assertEquals(90.0,result(decoder=90)!!.getDouble("callbackMinusScheduleMs"),0.001)
        assertNull(result(missing=true))
        assertNull(result(claim=800))
    }

    @Test fun pcmEvidenceCountsOnlyGapsAboveTwentyMillisecondsAndFencesFlushes() {
        val trace=ProgrammeSinkTrace()
        val id=trace.attach()
        trace.configurePcm(id,48000,4)
        trace.write(id,960,0)
        trace.write(id,960,0)
        val before=JSONObject().put("sink",trace.snapshot())
        trace.write(id,1920,30000)
        assertEquals(0,trace.snapshot().getInt("pcmGapsOver20ms"))
        trace.write(id,1920,60001)
        trace.flush(id)
        trace.write(id,1920,1000000)
        val after=JSONObject().put("sink",trace.snapshot())
        val delta=planA25AudioContinuity(before,after,true,false)
        assertEquals(1,delta.getInt("pcmGapsOver20ms"))
        assertEquals(20001,delta.getLong("lastPcmGapUs"))
        assertFalse(planA25AudioContinuity(after,after,true,false).has("pcmGapsOver20ms"))
        trace.attach()
        trace.write(id,1920,2000000)
        assertEquals(0,trace.snapshot().getInt("pcmEdges"))
    }

    @Test fun queuedCutUsesTheWholePendingPcmBufferAndRejectsStaleOrFlushedSamples() {
        val trace = ProgrammeSinkTrace()
        val sink = trace.attach()
        trace.configurePcm(sink, 48_000, 4)
        trace.position(sink, 990_000L, 990L)
        trace.write(sink, 960, 1_000_000L, 995L, 1_920)
        trace.observeCutReadAhead(true, 1_000L)
        assertNull(trace.cutPcmLeadUs(1_001L, 100L))
        trace.position(sink, 1_000_000L, 1_010L)
        trace.write(sink, 16, 1_040_000L, 1_012L, 1_920)
        assertEquals(50_000L, trace.cutPcmLeadUs(1_013L, 100L))
        assertNull(trace.cutPcmLeadUs(1_200L, 100L))
        trace.flush(sink)
        trace.position(sink, 1_000_000L, 1_202L)
        assertNull(trace.cutPcmLeadUs(1_203L, 100L))
        trace.configurePcm(sink, 48_000, 0)
        trace.write(sink, 1_920, 1_040_000L, 1_204L, 1_920)
        assertNull(trace.cutPcmLeadUs(1_205L, 100L))
    }

    @Test fun fastMotionAloneCannotPassContinuityOrRetirement() {
        val row=JSONObject().put("verdict","WITHIN_INTERNAL_LIMIT").put("operation","REMOVE").put("allRequestedFramesVerified",true)
            .put("handlerToMatchingLayoutMs",101).put("handlerToFeedbackSubmissionMs",100)
            .put("longestObservedEglGapWithinInteractionMs",105).put("retirementCheck","SETTLE")
            .put("handlerToSingleObservationUpperBoundMs",650)
        val seek=JSONObject().put("action","A4_BACKWARD_SEEK")
            .put("seekCodecPositionEvidence","CODEC_EVENT_POSITION_CONSISTENT_NOT_PRESENTATION").put("seekTargetMs",0)
            .put("actionReadinessVerdict","PASS").put("actionTotalMs",800)
        val actions=JSONArray().put(seek)
        val rapid=JSONArray()
        repeat(4) { rapid.put(JSONObject().put("motionEvidence","MATCHED_MOTION").put("motionMs",90)) }
        fun audit()=PlanA401.audit(JSONArray().put(row),1,actions,true,"SETTLED",rapid)
        assertEquals(4,audit().getJSONArray("missed").length())
        row.put("handlerToMatchingLayoutMs",100).put("longestObservedEglGapWithinInteractionMs",100)
            .put("handlerToSingleObservationUpperBoundMs",649)
        seek.put("actionTotalMs",799)
        assertEquals("INCOMPLETE",audit().getString("status"))
        val edit=JSONObject().put("action","A4_REMOVE").put("audioUnderrunDelta",0)
            .put("programmeAudioContinuity",JSONObject().put("result","NO_AUDIO_DISRUPTION_EVENT_OBSERVED").put("pcmGapsOver20ms",0))
        actions.put(edit)
        assertEquals("WITHIN_OBSERVED_LIMITS",audit().getString("status"))
        assertEquals("UNVERIFIED",audit().getString("physicalAcceptance"))
        rapid.getJSONObject(1).put("motionEvidence","PENDING_AT_NEXT_TAP")
        assertEquals("INCOMPLETE",audit().getString("status"))
        edit.put("audioUnderrunDelta",1)
        assertEquals("MISSED",audit().getString("status"))
    }

    @Test fun rapidMotionNeedsTheExactEditAndTwoFrameProof() {
        val event=JSONObject().put("traceId",2)
        val trace=JSONObject().put("id",1).put("firstMovingRequestedAtlasEglMs",42.5)
            .put("hasMovingRequestedEglEdge",true).put("outcome","IN_PROGRESS")
        PlanA401.rapidEvidence(event,trace,true)
        assertEquals("UNVERIFIED",event.getString("motionEvidence"))
        PlanA401.rapidEvidence(event,trace.put("id",2),true)
        assertEquals("MATCHED_MOTION",event.getString("motionEvidence"))
        PlanA401.rapidEvidence(event,trace.put("hasMovingRequestedEglEdge",false),true)
        assertEquals("PENDING_AT_NEXT_TAP",event.getString("motionEvidence"))
        assertTrue(event.isNull("motionMs"))
        PlanA401.rapidEvidence(event,trace.put("outcome","SUPERSEDED"),false)
        assertEquals("SUPERSEDED",event.getString("motionEvidence"))
    }

    @Test fun manualBurstPreservesTheProgrammeAndReportsMixedReads() {
        val channels=listOf(1033,1007,1016,1020,1005,1011).mapIndexed { i,id ->
            if(i==0) Channel("F1 LIVE",id) else Channel("Driver",id,racingNumber=i)
        }
        val manual = PlanA401.ManualOrder()
        manual.record(1000010453L,channels,10_000L)
        assertNull(manual.rapidOrder(42L,channels))
        assertNull(manual.rapidOrder(1000010453L,channels.dropLast(1)))
        assertEquals(channels,manual.rapidOrder(1000010453L,channels.take(1)+channels.drop(1).reversed()))
        val slots=(0..5).toMutableSet()
        for ((remove,interval) in PlanA401.rapidRemovals) {
            assertTrue(slots.remove(remove))
            assertTrue(interval>0 && 0 in slots)
        }
        assertEquals(setOf(0,4,5),slots)
        val reads=JSONArray()
        val timing=JSONObject().put("reads",reads)
        assertEquals("UNKNOWN",PlanA401.sourcePath(timing,false))
        reads.put(JSONObject().put("role","VIDEO").put("completed",true).put("requestId",1))
        assertEquals("UPSTREAM",PlanA401.sourcePath(timing,false))
        reads.put(JSONObject().put("role","VIDEO").put("completed",true).put("source","CACHE"))
        assertEquals("MIXED",PlanA401.sourcePath(timing,false))
        assertEquals("INSTALLED",PlanA401.sourcePath(timing,true))
        assertEquals("UNKNOWN",PlanA401.sourcePath(timing.put("dropped",1),false))
    }

    @Test fun failureKeepsOnlyRowsWithTheirOriginalStartingSelection() {
        val steps = PlanA401.ladder(8)+PlanA401.steps(8)
        val four = setOf(0,1,2,3)
        assertEquals((0..7).toList(),steps[14].slots)
        assertEquals(16, PlanA401.independentResume(steps,14,four))
        assertEquals(18, PlanA401.independentResume(steps,14,setOf(0)))
        assertNull(PlanA401.independentResume(steps,18,setOf(0)))
        assertNull(PlanA401.independentResume(steps,14,setOf(0,2,3,4)))
    }

    @Test fun intentClassificationCannotUsePostActivationCacheHits() {
        val labels=listOf("main","second")
        fun measured(n:Int) = PlanA401.measure(PlanA401.Step("ADD",listOf(0,1)),6,
            trace(550.0).put("requestedSources", JSONArray(labels)).put("switchTiming",
                JSONObject().put("atIntent",JSONObject().put("incomingCount",1)
                    .put("incomingAlreadyInstalled",n))),labels.toSet(),true)
        assertEquals("NOT_INSTALLED",measured(0).getString("preparedAtActivation"))
        assertEquals("ALREADY_INSTALLED",measured(1).getString("preparedAtActivation"))
        assertEquals("SLOW",measured(1).getString("verdict"))
        assertEquals(100,measured(1).getInt("internalLimitMs"))
    }

    @Test fun inputTimeEvidenceDoesNotCountAlreadyConsumedOrPausedPictures() {
        fun intent(playing:Boolean):JSONObject {
            val timing=A4SwitchTiming(1L)
            timing.installed(setOf("main","two"),setOf("main"),listOf("main"))
            timing.queueAtIntent(1570L,1f,listOf(1920000L,3840000L),playing)
            return timing.snapshot().getJSONObject("atIntent")
        }
        assertEquals(2270.0,intent(true).getDouble("firstQueuedInternalWaitMs"),0.001)
        assertTrue(intent(false).isNull("firstQueuedInternalWaitMs"))
    }

    @Test fun everyCameraMustAdvanceInTheSamePublishedLayoutAndCodecEpoch() {
        val image=JSONObject().put("atlasGeneration",9).put("codecEpoch",12).put("programmePtsUs",100)
        val sample=trace(60.0).put("firstMovingFrameByFeed",JSONObject().put("main",image))
            .put("firstMovingAtlasGeneration",9).put("firstMovingCodecEpoch",12).put("firstMovingCodecPtsUs",100)
        fun confirmed()=PlanA401.measure(remove,6,sample,setOf("main"),true).getBoolean("allRequestedFramesVerified")
        assertTrue(confirmed())
        image.put("atlasGeneration",8)
        assertFalse(confirmed())
        image.put("atlasGeneration",9).put("codecEpoch",13)
        assertFalse(confirmed())
        image.put("codecEpoch",12).put("programmePtsUs",101)
        assertFalse(confirmed())
    }

    private val remove = PlanA401.Step("REMOVE", listOf(0))
    private fun trace(ms: Double) = JSONObject()
        .put("id", 7).put("tapMonotonicNs", 11_000_000L)
        .put("input", JSONObject().put("handlerNs", 1_000_000L)
            .put("source", "APP_SCRIPTED_HANDLER").put("result", "ACCEPTED")
            .put("feedbackFrameCommitNs", 15_000_000L))
        .put("cameraQueue", JSONObject().put("armedFromTapNs", 20_000_000L)
            .put("submittedFromTapNs", 55_000_000L))
        .put("requestedSources", JSONArray(listOf("main")))
        .put("firstMovingRequestedAtlasEglMs", ms)
        .put("hasMovingRequestedEglEdge", true)
        .put("eglMotionEvidence", "MATCHED_ATLAS_MOTION")

    @Test fun fasterProgrammeReadCannotStandInForTheIncomingCamera() {
        var time = 0L
        val timing = A4SwitchTiming(time) { time }
        val main = timing.Read(A4SwitchTiming.Role.VIDEO, 252, 0)
        time = 100_000_000L
        val added = timing.Read(A4SwitchTiming.Role.VIDEO, 252, 6)
        time = 1_907_000_000L
        main.finish(100, 252, 0, 0, 523, 525, 1906)
        time = 1_918_000_000L
        added.finish(100, 253, 0, 2, 700, 702, 1816)
        val summary = timing.snapshot().getJSONObject("videoRequestEvidence")
        assertEquals(1907.0, summary.getDouble("firstCompleteFromIntentMs"), 0.0)
        val incoming = summary.getJSONObject("byLane").getJSONObject("6")
        assertEquals(1918.0, incoming.getDouble("firstCompleteFromIntentMs"), 0.0)
        assertEquals(802.0, incoming.getDouble("firstByteFromIntentMs"), 0.0)
        assertEquals(1, incoming.getInt("issued"))
    }

    @Test fun videoRequestSummaryUsesIntentTimeAndExcludesUnissuedAndDroppedReads() {
        var time = 0L
        val timing = A4SwitchTiming(time) { time }
        val earlier = timing.Read(A4SwitchTiming.Role.VIDEO, lane = 3)
        time = 10_000_000L
        val later = timing.Read(A4SwitchTiming.Role.VIDEO, lane = 3)
        time = 50_000_000L
        later.finish(bytes = 100, requestId = 2, invoked = 2, firstBody = 7)
        time = 60_000_000L
        earlier.finish(bytes = null, requestId = 1, invoked = 4)
        timing.metadataHit(A4SwitchTiming.Role.VIDEO, lane = 1)
        timing.metadataJoined(A4SwitchTiming.Role.VIDEO, waitMs = 5, lane = 2)
        repeat(60) { timing.Read(A4SwitchTiming.Role.VIDEO, lane = 4).finish(bytes = null) }
        timing.Read(A4SwitchTiming.Role.VIDEO, lane = 5)
            .finish(bytes = 10, requestId = 3, invoked = 0, firstBody = 1)

        val snapshot = timing.snapshot()
        assertEquals(1, snapshot.getInt("dropped"))
        val summary = snapshot.getJSONObject("videoRequestEvidence")
        val lanes = summary.getJSONObject("byLane")
        assertEquals(1, lanes.length())
        for (result in listOf(summary, lanes.getJSONObject("3"))) {
            assertEquals(2, result.getInt("issued"))
            assertEquals(1, result.getInt("completed"))
            assertEquals(1, result.getInt("incomplete"))
            assertEquals(0.0, result.getDouble("firstReadFromIntentMs"), 0.0)
            assertEquals(4L, result.getLong("firstReadAdmissionToDispatchMs"))
            assertTrue(result.isNull("firstRequestToBodyMs"))
            assertEquals(50.0, result.getDouble("firstCompleteFromIntentMs"), 0.0)
            assertEquals(17.0, result.getDouble("firstByteFromIntentMs"), 0.0)
        }
    }

    @Test fun switchTimingPreservesParallelReadsAndBothArmAttemptsWithoutScoringAnUnobservedFrame() {
        var time = 11_000_000L
        val trace = A4SwitchTiming(time) { time }
        trace.installed(setOf("main","one","two"),setOf("main"),listOf("main","one"))
        trace.installed(setOf("main"),setOf("main"),listOf("main"))
        trace.projected(1,3_000L)
        val first = trace.Read(A4SwitchTiming.Role.MASTER)
        time += 10_000_000L
        val second = trace.Read(A4SwitchTiming.Role.VIDEO,449,1,3L)
        time += 80_000_000L
        first.finish(101,1,3,4,48,54,89,34_500_000L)
        time += 10_000_000L
        second.finish(2000,2,1,1,72,73,89)
        trace.reused(449,2,0,1,256,false)
        trace.group(449,90,6,1,listOf(0L,1_920_000L,3_840_000L))
        trace.armed(449,5_760_000L,false,5_200,1f,emptyList())
        trace.armed(449,7_680_000L,true,5_780,1f,listOf(7_680_000L))
        val row = PlanA401.measure(remove,6,this.trace(120.0).put("switchTiming",trace.snapshot())
            .put("cacheLookupDeltas",JSONObject().put("TRANSFERRED",1)),setOf("main"),false)
        assertEquals(1,row.getJSONObject("cacheLookupDeltas").getInt("TRANSFERRED"))
        assertEquals("UNVERIFIED",row.getString("verdict"))
        val timing = row.getJSONObject("switchTiming")
        assertEquals(2,timing.getJSONObject("atIntent").getInt("incomingCount"))
        assertEquals(1,timing.getJSONObject("atIntent").getInt("incomingAlreadyInstalled"))
        assertEquals(3_000L,timing.getJSONObject("retention").getLong("remainingUndoBudgetMs"))
        val reads = timing.getJSONArray("reads")
        assertEquals(3,reads.length())
        val a = reads.getJSONObject(0)
        val b = reads.getJSONObject(1)
        assertEquals(0.0,a.getDouble("beginMs"),0.0)
        assertEquals(90.0,a.getDouble("endMs"),0.0)
        assertEquals(34.5,a.getDouble("requestToResponseHeadersMs"),0.0)
        assertEquals(50L,a.getLong("upstreamToFirstByteMs"))
        assertEquals(35L,a.getLong("firstByteToCloseStartMs"))
        assertEquals(10.0,b.getDouble("beginMs"),0.0)
        assertEquals(100.0,b.getDouble("endMs"),0.0)
        assertFalse(b.has("requestToResponseHeadersMs"))
        assertEquals("CACHE",reads.getJSONObject(2).getString("source"))
        assertFalse(reads.getJSONObject(2).has("requestId"))
        assertEquals(90,timing.getJSONArray("groups").getJSONObject(0).getInt("fetchWallMs"))
        assertEquals(1900.0,timing.getJSONArray("arms").getJSONObject(1).getDouble("expectedWaitMs"),0.0)
    }

    @Test fun boundedTimingDoesNotInventWireEvidenceOrCountFailedReadsAsDelivered() {
        val trace = A4SwitchTiming(0L) { 1L }
        repeat(65) { trace.Read(A4SwitchTiming.Role.INIT).finish(null) }
        val snapshot = trace.snapshot()
        assertEquals(1,snapshot.getInt("dropped"))
        assertEquals(64,snapshot.getJSONArray("reads").length())
        val item = snapshot.getJSONArray("reads").getJSONObject(0)
        assertFalse(item.getBoolean("completed"))
        assertTrue(item.isNull("bytes"))
        assertFalse(item.has("upstreamToFirstByteMs"))
        assertFalse(item.has("requestId"))
    }

    @Test fun interruptedActionRetainsMatchedTimingWithoutScoringIt() {
        val row = PlanA401.measure(remove,6,trace(8770.0),setOf("main"),false)
        assertEquals("UNVERIFIED",row.getString("verdict"))
        assertEquals(8780.0,row.getDouble("handlerToMovingLayoutSubmissionMs"),0.001)
        assertFalse(PlanA401.measure(remove,7,trace(8770.0),setOf("main"),false)
            .has("handlerToMovingLayoutSubmissionMs"))
        assertEquals("0/20 within timing limits · 0 slow · 0 unverified · 20 not run",
            PlanA401.summary(JSONArray(),20))
    }

    @Test fun preservesProgrammeAndRestoresItForEveryCapacity() {
        assertTrue(PlanA401.steps(1).isEmpty())
        for (capacity in 2..8) {
            val steps = PlanA401.steps(capacity)
            assertTrue(steps.all { it.slots.first()==0 && it.slots.all { slot -> slot < capacity } })
            assertEquals(listOf(0), steps.last().slots)
            assertEquals(capacity>=3, steps.any { it.operation=="REPLACE" })
            assertEquals(capacity>=4, steps.any { it.slots.size==4 })
            assertEquals(if(capacity>=8) 2 else 0, steps.count { it.slots.size==8 })
            assertEquals(1000L, steps.single { it.operation=="READD" }.dwellMs)
        }
    }

    @Test fun countsTimeBeforeTraceAndSeparatesCodecFromEgl() {
        fun measure(ms:Double) = PlanA401.measure(remove,6,trace(ms),setOf("main"),true)
        val row = measure(90.0)
        assertEquals(14.0,row.getDouble("handlerToFeedbackSubmissionMs"),0.0)
        assertEquals(30.0,row.getDouble("handlerToArmMs"),0.0)
        assertEquals(35.0,row.getDouble("armToCodecCallbackMs"),0.0)
        assertEquals(100.0,row.getDouble("handlerToMovingLayoutSubmissionMs"),0.0)
        assertEquals("WITHIN_INTERNAL_LIMIT",row.getString("verdict"))
        assertEquals("UNVERIFIED",row.getString("physicalPresentation"))
        assertTrue(row.isNull("visibleAcknowledgementNs"))
        assertEquals("SLOW",measure(90.1).getString("verdict"))
        assertEquals("1/4 within timing limits · 1 slow · 1 unverified · 1 not run",
            PlanA401.summary(JSONArray().put(row).put(measure(91.0)).put(JSONObject()),4))
    }

    @Test fun directCodecCallbackIsReportedButDoesNotProveMotion() {
        val sample = trace(10.0).put("hasMovingRequestedEglEdge",false)
            .put("firstRequestedDirectCodecCallbackMs",52)
        val row = PlanA401.measure(remove,6,sample,setOf("main"),true)
        assertEquals(62.0,row.getDouble("handlerToDirectCodecCallbackMs"),0.0)
        assertEquals("UNVERIFIED",row.getString("verdict"))
    }

    @Test fun fullyPreparedPickerAdditionHasAnInclusiveHalfSecondDeadline() {
        val labels = listOf("programme", "driver")
        val timing = JSONObject().put("pickerPromoted", true).put("pickerFragmentBeforeApply", true)
            .put("pickerAllReadyBeforeApply", true)
            .put("atIntent", JSONObject().put("incomingCount", 1).put("incomingAlreadyInstalled", 0))
        fun result(elapsed: Double) = PlanA401.measure(PlanA401.Step("ADD", listOf(0, 1)), 6,
            trace(elapsed - 10).put("requestedSources", JSONArray(labels)).put("switchTiming", timing),
            labels.toSet(), true)
        assertEquals(500, result(500.0).getInt("internalLimitMs"))
        assertEquals("WITHIN_INTERNAL_LIMIT", result(500.0).getString("verdict"))
        assertEquals("SLOW", result(500.1).getString("verdict"))
        timing.put("pickerAllReadyBeforeApply", false)
        assertEquals("WITHIN_INTERNAL_LIMIT", result(500.1).getString("verdict"))
        timing.put("pickerAllReadyBeforeApply", true).getJSONObject("atIntent").put("incomingAlreadyInstalled", 1)
        assertEquals(100, result(100.1).getInt("internalLimitMs"))
        assertEquals("SLOW", result(100.1).getString("verdict"))
    }

    @Test fun coldLimitsAreStrictAndReaddDoesNotAssumePreparedMedia() {
        for ((count,limit) in listOf(2 to 1500,4 to 2000,8 to 2500)) {
            val slots = (0 until count).toList()
            val labels = slots.map { "camera-$it" }
            val step = PlanA401.Step(if(count==2) "READD" else "ADD", slots)
            fun result(ms:Double) = PlanA401.measure(step,6,
                trace(ms).put("requestedSources",JSONArray(labels)),labels.toSet(),true)
            assertEquals("SLOW",result(limit-10.0).getString("verdict"))
            assertEquals("WITHIN_INTERNAL_LIMIT",result(limit-11.0).getString("verdict"))
            assertEquals("UNKNOWN",result(480.0).getString("preparedAtActivation"))
            assertTrue(result(490.0).getBoolean("within500ms"))
        }
    }

    @Test fun build26FourthCameraAndInstalledRevealUseTheirOwnDeadlines() {
        val labels=listOf("programme","A","B","C")
        fun measure(prior:Int, latency:Double, installed:Int=0) = PlanA401.measure(
            PlanA401.Step("ADD",listOf(0,1,2,3)),6,
            trace(latency-10).put("requestedSources",JSONArray(labels)).put("switchTiming",
                JSONObject().put("atIntent",JSONObject().put("incomingCount",4-prior)
                    .put("incomingAlreadyInstalled",installed))),labels.toSet(),true,priorFeeds=prior)
        assertEquals("SLOW",measure(3,1832.3).getString("verdict"))
        assertEquals("WITHIN_INTERNAL_LIMIT",measure(1,1832.3).getString("verdict"))
        assertEquals("WITHIN_INTERNAL_LIMIT",measure(3,100.0,1).getString("verdict"))
        assertEquals("SLOW",measure(3,101.0,1).getString("verdict"))
    }

    @Test fun missingOrUnrelatedEvidenceCannotPass() {
        for (sample in listOf(null, trace(10.0).put("id",6), trace(10.0).put("input",JSONObject()),
            trace(10.0).put("requestedSources",JSONArray(listOf("old"))),
            trace(10.0).put("hasMovingRequestedEglEdge",false),
            trace(10.0).put("eglMotionEvidence","SECOND_ADVANCING_FRAME_MISSING"))) {
            assertEquals("UNVERIFIED",PlanA401.measure(remove,6,sample,setOf("main"),true).getString("verdict"))
        }
        assertEquals("UNVERIFIED",PlanA401.measure(remove,6,trace(10.0),setOf("main"),false).getString("verdict"))
    }

    @Test fun pairedProbeUsesTheObservedDriverOrderClockAndActualQualityOnlyForThatReplay() {
        val channels = listOf(Channel("F1 LIVE", 33)) +
            (1..4).map { Channel("Driver", it, racingNumber = it) }
        val catalog = channels.take(1) + channels.drop(1).reversed()
        val order = PlanA401.ManualOrder()
        val heights = mapOf("channel-33" to 720, "channel-1" to 360, "channel-2" to 360)
        val first = channels.take(3)
        order.record(42, first, 1_000)
        assertNull(order.pairedOrder(42, catalog, 5))
        order.observePair(42, channels.take(1), first, 1_000, heights)
        order.record(42, channels, 9_000)
        order.observePair(42, first, channels, 9_000, emptyMap())
        order.record(42, channels.take(1), 15_000)
        val captured = checkNotNull(order.pairedOrder(42, catalog, 5))
        assertEquals(channels, captured.channels)
        assertEquals(listOf(1_000L, 9_000L), captured.positions)
        assertEquals(true, captured.qualityMatch(0, JSONObject(heights)))
        assertEquals(false, captured.qualityMatch(0, JSONObject(heights).put("channel-1", 720)))
        assertNull(captured.qualityMatch(0, JSONObject()))
        assertNull(captured.qualityMatch(1, JSONObject(heights)))
        assertEquals(first, order.pairedOrder(42, catalog, 3)?.channels)
        assertEquals(first, order.pairedOrder(42, channels.take(4), 5)?.channels)
        assertNull(order.pairedOrder(41, catalog, 5))
        assertNull(order.pairedOrder(42, catalog.dropLast(1), 5))
        order.clear()
        assertNull(order.pairedOrder(42, catalog, 5))
    }

    @Test fun pairedProbeDoesNotJoinDistantPicksOrReplacements() {
        val channels = listOf(Channel("F1 LIVE", 33)) +
            (1..4).map { Channel("Driver", it, racingNumber = it) }
        val order = PlanA401.ManualOrder()
        val first = channels.take(3)
        order.record(42, first, 1_000)
        order.observePair(42, channels.take(2), first, 1_000, emptyMap())
        assertNull(order.pairedOrder(42, channels, 5))
        order.record(42, first, 2_000)
        order.observePair(42, channels.take(1), first, 2_000, emptyMap())
        val later = 2_000 + PlanA401.MAX_INPUT_GAP_MS
        order.record(42, channels, later)
        order.observePair(42, first, channels, later, emptyMap())
        assertEquals(first, order.pairedOrder(42, channels, 5)?.channels)
    }

    @Test fun s22OrderAndClosingCadenceAreScopedToTheRightReplay() {
        val ids=listOf(1033,1009,1016,1011,1005)
        val channels=ids.mapIndexed { index,id ->
            if (index==0) Channel("F1 LIVE",id) else Channel("Driver",id,racingNumber=index)
        }
        val manual = PlanA401.ManualOrder()
        val positions = listOf(2_508_275L,2_522_301L,2_534_440L,2_546_971L)
        positions.forEachIndexed { i,at -> manual.record(1000010464,channels.take(i+2),at) }
        assertNull(manual.capturedOrder(42,channels))
        assertNull(manual.capturedOrder(1000010464,channels.dropLast(1)))
        assertNull(manual.capturedOrder(1000010464,channels.reversed()))
        val ordered=manual.capturedOrder(1000010464,channels.take(1)+channels.drop(1).reversed())
        assertEquals(channels,ordered?.channels)
        assertEquals(positions,ordered?.positions)
        manual.clear()
        assertNull(manual.capturedOrder(1000010464,channels))
        val steps=PlanA401.ladder(8)
        assertEquals(listOf(2,3,4,5,4,3,2,1),steps.map { it.slots.size })
        assertEquals(listOf(861L,949L,722L,0L),steps.takeLast(4).map { it.dwellMs })
        assertEquals(listOf(1011,1016,1005,1009),steps.drop(3).zipWithNext { a,b ->
            ids[(a.slots-b.slots.toSet()).single()]
        })
        for (limit in 2..4) assertTrue(PlanA401.ladder(limit).all { it.slots.max()<limit })
    }

    @Test fun tileCloseDoesNotTakeCreditForPickerFeedback() {
        val sample=trace(52.0)
        assertEquals("UNVERIFIED",PlanA401.measure(remove,6,sample,setOf("main"),true,true).getString("verdict"))
        sample.getJSONObject("input").put("source","APP_SCRIPTED_TILE_HANDLER")
        assertEquals("WITHIN_INTERNAL_LIMIT",PlanA401.measure(remove,6,sample,setOf("main"),true,true).getString("verdict"))
        assertEquals("UNVERIFIED",PlanA401.measure(remove,6,sample,setOf("main"),true).getString("verdict"))
    }

    @Test fun everyPickerAndRapidStepIsF1LivePlusUniqueOnboardsOnly() {
        val main=Channel("F1 Live",1033)
        val excluded=listOf(Channel("International",1025,true),Channel("Data",1003),
            Channel("Tracker",1004),Channel("Map",55,racingNumber=12),Channel("Other",56))
        val drivers=(1..7).map { Channel("Driver $it",2000+it,racingNumber=it) }
        val catalog=listOf(main)+excluded+drivers+drivers.first().copy(channelId=999)
        val selected=PlanA401.eligible(catalog)
        assertEquals(listOf(main)+drivers,selected)
        for(step in PlanA401.ladder(selected.size)+PlanA401.steps(selected.size)){
            val chosen=step.slots.map { selected[it] }
            assertEquals(main,chosen.first())
            assertTrue(chosen.drop(1).all { it in drivers })
        }
        assertTrue(PlanA401.eligible(excluded+drivers).isEmpty())
        assertTrue(PlanA401.steps(PlanA401.eligible(listOf(main)+excluded).size).isEmpty())
        assertNull(PlanA401.ManualOrder().capturedOrder(1000010464,listOf(main)+excluded))
    }

    @Test fun sevenPromotionsWithoutPreparedOrConsumedVideoFailEvenWithJoinedMetadata() {
        fun missed(ready:Boolean):String {
            val rows=JSONArray()
            repeat(7) {
                rows.put(JSONObject().put("switchTiming",JSONObject().put("pickerPromoted",true)
                    .put("pickerFragmentBeforeApply",ready))
                    .put("warmedMetadataConsumption",JSONObject().put("scope","EXACT_PROMOTED_PICKER_RECEIPT")
                    .put("fragments",if(ready) 1 else 0).put("joinedReads",1)))
            }
            return PlanA401.audit(rows,7,JSONArray(),true,"SETTLED",null).getJSONArray("missed").toString()
        }
        assertTrue(missed(false).contains("picker.preparedBeforeApply"))
        assertTrue(missed(false).contains("picker.consumedVideo"))
        assertFalse(missed(true).contains("picker."))
    }


    @Test fun matchedAvcSwapsUseTheSameDeadlineAndNeverClaimPhysicalPresentation() {
        val labels = listOf("programme", "driver")
        fun result(ms: Double, confirmed: Double = ms + 40, texture: Double = confirmed + 2): JSONObject {
            val observation = JSONObject().put("scope","AVC_MATCHED_EGL_SWAPS")
                .put("generation",5).put("sources",JSONArray(labels)).put("latestProgrammeUs",50000)
                .put("firstMs",ms).put("confirmedMs",confirmed).put("textureMs",texture)
            val sample = trace(0.0).put("avcMotion",observation).put("requestedSources",JSONArray(labels))
                .put("hasMovingRequestedEglEdge",false).put("eglMotionEvidence","NO_CORRELATED_EGL_TIMESTAMPS")
            return PlanA401.measure(PlanA401.Step("ADD",listOf(0,1)),6,sample,labels.toSet(),true)
        }
        assertEquals("WITHIN_INTERNAL_LIMIT",result(1489.0).getString("verdict"))
        assertEquals("SLOW",result(1490.0).getString("verdict"))
        assertEquals("UNVERIFIED",result(500.0,500.0).getString("verdict"))
        assertEquals("UNVERIFIED",result(500.0,520.0,519.0).getString("verdict"))
        assertEquals("UNVERIFIED",result(500.0).getString("physicalPresentation"))
    }
}
