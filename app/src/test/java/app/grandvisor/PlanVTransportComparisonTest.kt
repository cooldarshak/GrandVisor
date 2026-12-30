package app.grandvisor

import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanVTransportComparisonTest {
    @Test fun nativePhasesArePerAttemptAndFailuresDoNotInventHeaders(){
        val a=PlanVTransportAttempt(0,PlanVTransportArm.RUST_H2,0,1,"run-secret",AtomicLong())
        a.phase=PlanVTransportAttempt.Phase.COLD_START
        fun record(spans:NativeRequestSpans,status:Int,outcome:String){
            val request=a.issue(1,"https://example.invalid/path?private","part.m4s","GET",0,10)
            request.nativeSpans=spans
            a.finish(request,"h2",0,status,outcome,10,20)
        }
        record(NativeRequestSpans().apply { words[0]=0;openError=-4 },-1,"BUSY")
        record(NativeRequestSpans().apply {
            longArrayOf(1,2,-1,7,-1,-1).copyInto(words)
            openError=-2
        },-1,"TIMEOUT")
        record(NativeRequestSpans().apply {
            longArrayOf(1,2,3,-1,4,206,50,11,3,19).copyInto(words)
            readError=-6
        },206,"CANCELLED")
        val rows=a.snapshot().getJSONArray("requests")
        val busy=rows.getJSONObject(0)
        assertEquals(0L,busy.getLong("nativeAdmissionNs"))
        assertTrue(busy.isNull("nativeRequestPreparationNs"))
        assertTrue(busy.isNull("nativeSendToFailureNs"))
        val timeout=rows.getJSONObject(1)
        assertEquals(7L,timeout.getLong("nativeSendToFailureNs"))
        assertEquals(-2L,timeout.getLong("nativeOpenError"))
        assertTrue(timeout.isNull("nativeHttpStatus"))
        assertTrue(timeout.isNull("nativeSendToHeadersNs"))
        assertTrue(timeout.isNull("nativeBodyWaitNs"))
        val body=rows.getJSONObject(2)
        assertEquals(206,body.getInt("nativeHttpStatus"))
        assertEquals(3L,body.getLong("nativeSendToHeadersNs"))
        assertEquals(4L,body.getLong("nativeHeaderValidationNs"))
        assertTrue(body.isNull("nativeSendToFailureNs"))
        assertEquals(50L,body.getLong("nativeBodyWaitNs"))
        assertEquals(11L,body.getLong("nativeFirstChunkWaitNs"))
        assertEquals(3L,body.getLong("nativeChunkRequests"))
        assertEquals(19L,body.getLong("nativeLastFailedChunkWaitNs"))
        assertEquals(-6,body.getInt("nativeReadError"))
        assertFalse(rows.toString().contains("example.invalid"))
    }

    @Test fun restorationNeverAdmitsNewWorkBeyondCampaignDeadline() {
        assertTrue(PlanVTransportRunPolicy.mayRestore(true,true,true,true,0,3,true))
        assertFalse(PlanVTransportRunPolicy.mayRestore(true,true,true,true,0,3,false))
    }

    @Test fun h3AvailabilityUsesOnlyObservedProtocolAndHeaders() {
        fun outcome(protocol:String?,advertised:Boolean,headers:Boolean,requested:Boolean=false,failure:String?=null) =
            TransportProtocolDiagnostics.classify(protocol,advertised,headers,requested,failure)
        assertEquals(TransportProtocolDiagnostics.Outcome.H3_NEGOTIATED,outcome("h3",false,true))
        assertEquals(TransportProtocolDiagnostics.Outcome.H3_NEGOTIATED,outcome("quic/1+h3-29",false,true))
        assertEquals(TransportProtocolDiagnostics.Outcome.H2_FALLBACK,outcome("h2",true,true,true))
        assertEquals(TransportProtocolDiagnostics.Outcome.H2_NEGOTIATED,outcome("h2",false,true,false))
        assertEquals(TransportProtocolDiagnostics.Outcome.H1_NEGOTIATED,outcome("http/1.1",false,true,false))
        assertEquals(TransportProtocolDiagnostics.Outcome.H1_FALLBACK,outcome("http/1.1",true,true,true))
        assertEquals(TransportProtocolDiagnostics.Outcome.NO_RESPONSE_HEADERS,outcome("unknown",false,false,true,"SOCKET_TIMEOUT"))
        assertEquals(TransportProtocolDiagnostics.Outcome.NO_ADVERTISEMENT,outcome("unknown",false,true,true))
        assertEquals(TransportProtocolDiagnostics.Outcome.UNSUPPORTED_OR_UNCONFIRMED,outcome("unknown",true,true,true))
        // Generic HTTP errors do not establish an H3-specific provider decline.
        assertEquals(TransportProtocolDiagnostics.Outcome.NO_ADVERTISEMENT,outcome("unknown",false,true,true,"HTTP_403"))
        assertEquals(TransportProtocolDiagnostics.Outcome.PROVIDER_DECLINED,outcome("unknown",false,true,true,"H3_PROVIDER_DECLINED"))
        // A request for H3 is never itself evidence that H3 was negotiated.
        assertEquals(TransportProtocolDiagnostics.Outcome.NO_ADVERTISEMENT,outcome(null,false,true,true))
    }
    @Test fun screeningBalancesPositionAndDirectionAndConfirmationBalancesOrder() {
        val arms=PlanVTransportArm.entries.toList()
        val blocks=(0 until arms.size).map { PlanVTransportSchedule.block(42,arms,it) }
        for(i in arms.indices)assertEquals(arms.toSet(),blocks.map { it[i] }.toSet())
        val edges=blocks.flatMap { it.zipWithNext() }
        assertEquals(arms.size*(arms.size-1),edges.distinct().size)
        assertEquals(blocks.first(),PlanVTransportSchedule.block(42,arms,0))
        val pair=listOf(PlanVTransportArm.RUST_H2,PlanVTransportArm.RUST_H3)
        assertEquals(5,(0 until 10).count { PlanVTransportSchedule.block(999,pair,it).first()==pair.first() })
    }
    @Test fun independentPipelineAndIssueTimeOwnerSurviveSelectionChanges() {
        fun arm(a:PlanVTransportArm)=PlanVTransportAttempt(0,a,0,17,"private",AtomicLong())
        try {
            val t=PlanRProduction.compare(PlanRProductionProfile.PROGRESSIVE_NATIVE,arm(PlanVTransportArm.RUST_H3))
            assertEquals(PlanRProductionProfile.PROGRESSIVE_NATIVE,PlanRProduction.mode)
            assertEquals(PlanRProductionProfile.RUST_HTTP3,t.transportProfile)
            assertSame(t,PlanRProduction.mediaTrial(t));assertNull(PlanRProduction.mediaTrial(null))
            PlanRProduction.compare(PlanRProductionProfile.STANDARD,arm(PlanVTransportArm.CRONET_H2))
            assertNull(PlanRProduction.mediaTrial(t))
        }finally{PlanRProduction.reset()}
    }
    @Test fun optInBodyIdentityRequiresPreciselyCompletedAuthorizedRead(){
        fun capture(body:ByteArray, reported:Long=body.size.toLong(), status:Int=200, outcome:String="COMPLETE", enabled:Boolean=true, position:Long=0):JSONObject {
            val a=PlanVTransportAttempt(0,PlanVTransportArm.OKHTTP_H2,0,1,"run-secret",AtomicLong(),enabled)
            a.phase=PlanVTransportAttempt.Phase.COLD_START
            val uri="https://example.invalid/media?secret=hidden"
            val request=a.issue(1,uri,"part.m4s","GET",position,body.size.toLong())
            a.response(request,uri,emptyList())
            a.bodyChunk(request,body,0,body.size)
            a.finish(request,"h2",body.size.toLong(),status,outcome,reported,2)
            return a.snapshot()
        }
        fun proof(report:JSONObject)=report.getJSONObject("phases").getJSONObject("COLD_START").getBoolean("strongEntityProof")
        fun entity(report:JSONObject)=report.getJSONArray("requests").getJSONObject(0).optString("responseEntity")
        val a=capture(byteArrayOf(1,2,3));val b=capture(byteArrayOf(1,2,3));val changed=capture(byteArrayOf(1,2,4))
        assertTrue(proof(a));assertEquals(entity(a),entity(b));assertNotEquals(entity(a),entity(changed))
        assertNotEquals(entity(a),entity(capture(byteArrayOf(1,2,3),position=3)))
        assertFalse(a.toString().contains("example.invalid"));assertFalse(a.toString().contains("hidden"))
        assertFalse(proof(capture(byteArrayOf(1,2,3),reported=-1)))
        assertFalse(proof(capture(byteArrayOf(1,2,3),reported=4)))
        assertFalse(proof(capture(byteArrayOf(1,2,3),outcome="CANCELLED")))
        assertFalse(proof(capture(byteArrayOf(1,2,3),status=403)))
        assertFalse(proof(capture(byteArrayOf(1,2,3),enabled=false)))
    }
    @Test fun rolesPartitionButSpeculativeCancellationRemainsUnqualified(){
        val a=PlanVTransportAttempt(0,PlanVTransportArm.OKHTTP_H2,0,1,"salt",AtomicLong())
        a.phase=PlanVTransportAttempt.Phase.COLD_START
        val mandatory=a.issue(1,"https://example.invalid/a","a.m4s","GET",0,3,PlanVRequestRole.MANDATORY)
        val optional=a.issue(2,"https://example.invalid/b","b.m4s","GET",0,3,PlanVRequestRole.SPECULATIVE)
        a.finish(mandatory,"h2",3,200,"COMPLETE",3,3)
        a.finish(optional,"h2",1,200,"CANCELLED",3,4)
        val phase=a.snapshot().getJSONObject("phases").getJSONObject("COLD_START")
        assertFalse(phase.getBoolean("qualified"))
        val roles=phase.getJSONObject("roles")
        assertEquals(1L,roles.getJSONObject("MANDATORY").getLong("issued"))
        assertEquals(1,roles.getJSONObject("SPECULATIVE").getInt("incomplete"))
        assertEquals("UNKNOWN",roles.getJSONObject("SPECULATIVE").getString("retirementProof"))
    }
    @Test fun onlySealedRetiredNeverPromotedOptionalCancellationGetsReceipt(){
        fun attempt(receipt:OptionalGroupReceipt?,role:PlanVRequestRole=PlanVRequestRole.SPECULATIVE,outcome:String="CANCELLED_TASK"):PlanVTransportAttempt {
            val a=PlanVTransportAttempt(0,PlanVTransportArm.OKHTTP_H2,0,1,"salt",AtomicLong())
            a.phase=PlanVTransportAttempt.Phase.COLD_START
            val req=a.issue(1,"https://example.invalid/a","a.m4s","GET",0,3,role,receipt)
            a.finish(req,"h2",1,200,outcome,3,2)
            return a
        }
        fun phase(a:PlanVTransportAttempt)=a.snapshot().getJSONObject("phases").getJSONObject("COLD_START")
        fun retired(a:PlanVTransportAttempt,role:PlanVRequestRole=PlanVRequestRole.SPECULATIVE)=
            phase(a).getJSONObject("roles").getJSONObject(role.name).getInt("exactRetiredOptionalCancellations")
        val token=OptionalGroupReceipt();val a=attempt(token)
        assertEquals(0,retired(a));token.retire();token.seal()
        assertEquals(0,retired(a));assertFalse(phase(a).getBoolean("qualified"))
        val retiredBeforeClose=OptionalGroupReceipt().apply{retire()}
        val lateSeal=attempt(retiredBeforeClose)
        assertEquals(0,retired(lateSeal));retiredBeforeClose.seal()
        assertEquals(1,retired(lateSeal));assertFalse(phase(lateSeal).getBoolean("qualified"))
        val promoted=OptionalGroupReceipt();promoted.promote();promoted.retire();promoted.seal()
        assertEquals(0,retired(attempt(promoted)))
        assertEquals(0,retired(attempt(token,outcome="SOCKET_TIMEOUT")))
        assertEquals(0,retired(attempt(null)))
        assertEquals(0,retired(attempt(token,PlanVRequestRole.MANDATORY),PlanVRequestRole.MANDATORY))
    }
    @Test fun exactRetiredOptionalCancellationIsPartitionedWithoutHidingMandatoryFailures(){
        fun phase(receipt:OptionalGroupReceipt?,mandatoryOutcome:String="COMPLETE"):JSONObject {
            val a=PlanVTransportAttempt(0,PlanVTransportArm.OKHTTP_H2,0,1,"salt",AtomicLong())
            a.phase=PlanVTransportAttempt.Phase.COLD_START
            val uri="https://example.invalid/a"
            val mandatory=a.issue(1,uri,"a.m4s","GET",0,3,PlanVRequestRole.MANDATORY)
            a.response(mandatory,uri,listOf("\"v1\""))
            a.finish(mandatory,"h2",3,200,mandatoryOutcome,3,2)
            val optional=a.issue(3,"https://example.invalid/b","b.m4s","GET",0,3,PlanVRequestRole.SPECULATIVE,receipt)
            a.finish(optional,"h2",1,200,"CANCELLED_TASK",3,4)
            return a.snapshot().getJSONObject("phases").getJSONObject("COLD_START")
        }
        val valid=OptionalGroupReceipt().apply{retire();seal()}
        val yes=phase(valid)
        assertTrue(yes.getBoolean("qualified"));assertTrue(yes.getBoolean("strongEntityProof"))
        assertEquals(1,yes.getInt("retiredOptionalCount"));assertFalse(yes.isNull("retiredOptionalCohort"))
        assertFalse(phase(null).getBoolean("qualified"))
        assertFalse(phase(OptionalGroupReceipt().apply{retire()}).getBoolean("qualified"))
        assertFalse(phase(OptionalGroupReceipt().apply{promote();retire();seal()}).getBoolean("qualified"))
        assertFalse(phase(valid,"CANCELLED_TASK").getBoolean("qualified"))
    }

    @Test fun matchedRetiredOptionalCohortIgnoresProtocolAndPartialByteDifferences(){
        val config=PlanVTransportConfig(PlanVTransportArm.OKHTTP_H1,PlanVTransportArm.OKHTTP_H2)
        fun row(arm:PlanVTransportArm,protocol:String,partial:Long,outcome:String):JSONObject {
            val a=PlanVTransportAttempt(0,arm,0,1,"salt",AtomicLong())
            a.phase=PlanVTransportAttempt.Phase.COLD_START
            val uri="https://example.invalid/required"
            val required=a.issue(1,uri,"a.m4s","GET",0,3,PlanVRequestRole.MANDATORY)
            a.response(required,uri,listOf("\"v1\""));a.finish(required,protocol,3,200,"COMPLETE",3,2)
            val receipt=OptionalGroupReceipt().apply{retire();seal()}
            val optional=a.issue(3,"https://example.invalid/optional","b.m4s","GET",0,10,PlanVRequestRole.SPECULATIVE,receipt)
            a.finish(optional,protocol,partial,200,outcome,10,4)
            val phase=a.snapshot().getJSONObject("phases").getJSONObject("COLD_START")
            return JSONObject().put("block",0).put("arm",arm.name).put("result","OBSERVED").put("route","same")
                .put("thermalStart",1).put("thermalChanged",false).put("coldQualified",phase.getBoolean("qualified"))
                .put("coldEntityProof",phase.getBoolean("strongEntityProof")).put("coldCohort",phase.get("resourceCohort"))
                .put("coldRetiredOptionalCount",phase.getInt("retiredOptionalCount"))
                .put("coldRetiredOptionalCohort",phase.getString("retiredOptionalCohort"))
                .put("coldGroups","").put("coldCodecMs",100)
        }
        val h1=row(config.reference,"http/1.1",1,"CANCELLED_CALL")
        val h2=row(config.candidate!!,"h2",5,"INTERRUPTED_IO")
        val result=PlanVTransportComparisonResults.compare(JSONArray().put(h1).put(h2),config).getJSONObject(0)
        assertEquals("MATCHED",result.getJSONArray("blocks").getJSONObject(0).getString("coldVerdict"))
        assertEquals(1,result.getJSONObject("coldCodecMs").getInt("pairs"))
    }

    @Test fun phaseIsBoundAtIssueAndReportsNeverContainUris() {
        val arm=PlanVTransportAttempt(2,PlanVTransportArm.CRONET_H3,9,17,"private",AtomicLong())
        arm.phase=PlanVTransportAttempt.Phase.COLD_START
        val url="https://media.invalid/file?test=hidden"
        val cold=arm.issue(20,url,"segment.m4s","GET",0,100)
        arm.phase=PlanVTransportAttempt.Phase.WARM_START
        val warm=arm.issue(22,url,"segment.m4s","GET",0,100)
        warm.fallback="CRONET_UNAVAILABLE"
        arm.finish(cold,"h3",100,206,"COMPLETE",100,70)
        arm.finish(warm,"h3",100,206,"COMPLETE",100,72)
        val report=arm.snapshot()
        assertFalse(report.toString().contains("media.invalid"));assertFalse(report.toString().contains("hidden"))
        val phases=report.getJSONObject("phases")
        assertTrue(phases.getJSONObject("COLD_START").getBoolean("qualified"))
        assertFalse(phases.getJSONObject("WARM_START").getBoolean("qualified"))
        assertTrue(report.getJSONArray("requests").getJSONObject(0).isNull("responseHeadersNs"))
        assertEquals(0L,arm.unfinished())
    }
    @Test fun realPartialFailedUnknownUnmatchedAndUnfinishedAreIneligible() {
        for (bad in listOf("SHORT","PENDING","FAIL","EMPTY","UNKNOWN","H2","UNKNOWN_LENGTH")) {
            val arm=PlanVTransportAttempt(0,PlanVTransportArm.CRONET_H3,0,42,"private",AtomicLong())
            val phase=PlanVTransportAttempt.Phase.COLD_START
            arm.phase=phase
            val req=arm.issue(1,"https://example.invalid","item","GET",0,100)
            if(bad!="PENDING")arm.finish(req,when(bad){"UNKNOWN"->"unknown";"H2"->"h2";else->"h3"},
                when(bad){"EMPTY"->0L;"SHORT"->20L;else->100L},200,if(bad=="FAIL")"SOCKET_TIMEOUT" else "COMPLETE",if(bad=="UNKNOWN_LENGTH") -1 else 100,2)
            assertFalse(bad,arm.snapshot().getJSONObject("phases").getJSONObject(phase.name).getBoolean("qualified"))
        }
    }
    @Test fun matchedPairsRequireIdenticalResourceAndGroupEvidence() {
        val cfg=PlanVTransportConfig(PlanVTransportArm.RUST_H2,PlanVTransportArm.RUST_H3)
        fun sample(arm:PlanVTransportArm,cohort:String)=JSONObject().put("block",0).put("arm",arm.name)
            .put("result","OBSERVED").put("route","direct-720").put("thermalStart",1).put("thermalChanged",false).put("coldQualified",true)
            .put("coldEntityProof",true).put("coldCohort",cohort).put("coldRetiredOptionalCount",0).put("coldRetiredOptionalCohort","empty").put("coldGroups","").put("coldCodecMs",if(arm==cfg.reference)300L else 220L)
        val a=sample(cfg.reference,"same")
        val b=sample(cfg.candidate!!,"other")
        fun result()=PlanVTransportComparisonResults.compare(JSONArray().put(a).put(b),cfg)
            .getJSONObject(0).getJSONObject("coldCodecMs")
        assertEquals(0,result().getInt("pairs"))
        b.put("coldCohort","same")
        assertEquals(1,result().getInt("pairs"));assertEquals(-80.0,result().getDouble("median"),0.0)
        assertTrue(result().isNull("median95Low"))
        b.remove("thermalStart")
        assertEquals(0,result().getInt("pairs"))
        b.put("thermalStart",1).remove("coldCohort")
        assertEquals(0,result().getInt("pairs"))
        b.put("coldCohort","same").put("coldRetiredOptionalCount",1)
        assertEquals(0,result().getInt("pairs"))
        b.put("coldRetiredOptionalCount",0).put("coldRetiredOptionalCohort","different")
        assertEquals(0,result().getInt("pairs"))
    }

    @Test fun focusedCampaignUsesThreeBalancedStandardBlocks(){
        val config=PlanVTransportConfig(campaign=PlanVTransportCampaign.FOCUSED_STANDARD)
        val cells=(0 until config.totalAttempts).map{config.cell(42,it)}
        assertEquals(9,cells.size)
        assertEquals(setOf(PlanVTransportArm.STANDARD,PlanVTransportArm.OKHTTP_H1,PlanVTransportArm.RUST_H2),cells.map{it.arm}.toSet())
        assertTrue(cells.all{it.pipeline==PlanRProductionProfile.STANDARD})
        for(position in 0..2) assertEquals(3,(0..2).map{cells[it*3+position].arm}.distinct().size)
        assertEquals(27L*60_000L,config.chunkMs)
        assertEquals("Compare 3 production transport candidates (30 min target)",config.label)
    }
    @Test fun combinedScheduleCoversBothPipelinesAndResumesDeterministically(){
        val config=PlanVTransportConfig(bothPipelines=true)
        val seed=42L
        val cells=(0 until config.totalAttempts).map{config.cell(seed,it)}
        assertEquals(128,cells.size)
        assertEquals(16,cells.map{it.pipeline to it.arm}.distinct().size)
        for(pipeline in config.pipelines){
            val own=cells.filter{it.pipeline==pipeline}
            assertEquals(64,own.size)
            for(block in 0 until config.blocks){
                assertEquals(PlanVTransportSchedule.block(seed,config.arms,block),
                    own.filter{it.block==block}.map{it.arm})
            }
        }
        assertEquals(PlanRProductionProfile.STANDARD,cells[0].pipeline)
        assertEquals(PlanRProductionProfile.PROGRESSIVE_NATIVE,cells[8].pipeline)
        assertEquals(PlanRProductionProfile.PROGRESSIVE_NATIVE,cells[16].pipeline)
        assertEquals(PlanRProductionProfile.STANDARD,cells[24].pipeline)
        for(cursor in listOf(0,7,8,15,16,63,64,127,128)){
            assertEquals(cells.drop(cursor),(cursor until config.totalAttempts).map{config.cell(seed,it)})
        }
        val single=PlanVTransportConfig()
        assertEquals(64,single.totalAttempts)
        assertEquals(single.arms.size,(0 until single.arms.size).map{single.cell(seed,it)}.distinct().size)
    }

    @Test fun combinedResultsNeverPairDifferentPipelines(){
        val config=PlanVTransportConfig(bothPipelines=true)
        fun row(pipeline:PlanRProductionProfile,arm:PlanVTransportArm,codec:Long)=
            JSONObject().put("pipeline",pipeline.name).put("block",0).put("arm",arm.name)
                .put("result","OBSERVED").put("route","same").put("thermalStart",1).put("thermalChanged",false).put("coldQualified",true)
                .put("coldEntityProof",true).put("coldCohort","same").put("coldRetiredOptionalCount",0).put("coldRetiredOptionalCohort","empty").put("coldGroups","same")
                .put("coldCodecMs",codec)
        val standard=PlanRProductionProfile.STANDARD
        val progressive=PlanRProductionProfile.PROGRESSIVE_NATIVE
        val a=PlanVTransportArm.STANDARD
        val b=PlanVTransportArm.OKHTTP_H1
        val rows=JSONArray().put(row(standard,a,300)).put(row(progressive,b,200))
        fun pairs(pipeline:PlanRProductionProfile):JSONObject{
            val all=PlanVTransportComparisonResults.compare(rows,config)
            assertEquals(56,all.length())
            return (0 until all.length()).map{all.getJSONObject(it)}.single{
                it.getString("pipeline")==pipeline.name && it.getString("reference")==a.name && it.getString("candidate")==b.name
            }.getJSONObject("coldCodecMs")
        }
        assertEquals(0,pairs(standard).getInt("pairs"))
        assertEquals(0,pairs(progressive).getInt("pairs"))
        rows.put(row(standard,b,250)).put(row(progressive,a,500))
        assertEquals(-50.0,pairs(standard).getDouble("median"),0.0)
        assertEquals(-300.0,pairs(progressive).getDouble("median"),0.0)
    }

    @Test fun quickScreenCoversAllCellsOnceWithAdjacentAlternatingPipelines(){
        val cfg=PlanVTransportConfig(bothPipelines=true,quick=true)
        val cells=(0 until cfg.totalAttempts).map{cfg.cell(42,it)}
        assertEquals(16,cells.size)
        assertEquals(16,cells.map{it.pipeline to it.arm}.distinct().size)
        assertEquals(1,cfg.blocks)
        cells.chunked(2).forEachIndexed{index,pair->
            assertEquals(pair[0].arm,pair[1].arm)
            assertEquals(cfg.pipelines.toSet(),pair.map{it.pipeline}.toSet())
            assertEquals(cfg.pipelines[index%2],pair[0].pipeline)
        }
        assertEquals(20_000L,cfg.steadyMs)
        assertEquals(35_000L,cfg.startupMs)
        assertEquals(1_680_000L,cfg.chunkMs)
        assertEquals("INCOMPLETE_WINDOW",PlanRBenchmarkQualification.playbackStatus(18_999,20_000,100,19_000))
        assertNull(PlanRBenchmarkQualification.playbackStatus(20_000,20_000,1000,19_000))
        assertEquals("INCOMPLETE_WINDOW",PlanRBenchmarkQualification.playbackStatus(30_000,30_000,1500))
        val paired=PlanVTransportComparisonResults.compare(JSONArray(),cfg)
        assertEquals(56,paired.length())
        assertEquals(1,paired.getJSONObject(0).getJSONArray("blocks").length())
    }
    @Test fun finiteReplayAnchorNeverClampsToZeroDuringTimelineReplacement(){
        val verifiedDurationUs=7_200_000_000L
        assertEquals(3_600_000L,PlanVTransportAnchor.exact(3_600_000L,verifiedDurationUs))
        assertNull(PlanVTransportAnchor.exact(3_600_000L,0))
        assertNull(PlanVTransportAnchor.exact(7_200_000L,verifiedDurationUs))
        assertNull(PlanVTransportAnchor.exact(-1,verifiedDurationUs))
    }
    @Test fun thermalStopIsAValueAndQuickScreenOnlyContinuesBelowSevere(){
        assertNull(PlanVTransportRunPolicy.thermalStop(0,1,true))
        assertNull(PlanVTransportRunPolicy.thermalStop(1,2,true))
        assertEquals("THERMAL_SEVERE",PlanVTransportRunPolicy.thermalStop(0,3,true))
        assertEquals("THERMAL_SEVERE",PlanVTransportRunPolicy.thermalStop(3,0,true))
        assertEquals("THERMAL_CHANGED",PlanVTransportRunPolicy.thermalStop(0,1,false))
        assertEquals("THERMAL_UNAVAILABLE",PlanVTransportRunPolicy.thermalStop(0,-1,true))
        assertFalse(PlanVTransportRunPolicy.advanceAfterIssue(true,"THERMAL_SEVERE",100,50))
        assertFalse(PlanVTransportRunPolicy.advanceAfterIssue(true,"QUICK_TIME_LIMIT",100,50))
        assertTrue(PlanVTransportRunPolicy.advanceAfterIssue(false,"PLAYBACK_PREPARATION_FAILED",0,50))
        assertFalse(PlanVTransportRunPolicy.advanceAfterIssue(true,"CHUNK_BUDGET_REACHED",40,50))
        assertTrue(PlanVTransportRunPolicy.advanceAfterIssue(true,"CHUNK_BUDGET_REACHED",50,50))
    }
    @Test fun focusedAdmissionReservesBothStartupsMotionAndSteady(){
        val cfg=PlanVTransportConfig(campaign=PlanVTransportCampaign.FOCUSED_STANDARD)
        val required=2*cfg.startupMs+2*cfg.motionMs+cfg.steadyMs
        fun allowed(elapsed:Long)=PlanVTransportRunPolicy.mayAdmitFocusedCell(elapsed,cfg.chunkMs,cfg.startupMs,cfg.motionMs,cfg.steadyMs)
        assertTrue(allowed(cfg.chunkMs-required))
        assertFalse(allowed(cfg.chunkMs-required+1))
        assertFalse(allowed(-1))
    }
    @Test fun ownershipAndRestoreRejectChangedUserActionsAndUnknownConditions(){
        fun owns(shown:Boolean=true,playing:Boolean=true,casting:Boolean=false,pip:Boolean=false,external:Boolean=false,
                 live:Boolean=false,single:Boolean=true,seek:Long=3)=PlanVTransportRunPolicy.ownsPlayback(shown,playing,casting,pip,external,live,single,seek,3)
        assertTrue(owns());assertFalse(owns(shown=false));assertFalse(owns(playing=false));assertFalse(owns(casting=true))
        assertFalse(owns(pip=true));assertFalse(owns(external=true));assertFalse(owns(live=true));assertFalse(owns(single=false));assertFalse(owns(seek=4))
        fun restore(dispatched:Boolean=true,owner:Boolean=true,config:Boolean=true,network:Boolean=true,thermal:Int=1)=
            PlanVTransportRunPolicy.mayRestore(dispatched,owner,config,network,thermal,3)
        assertTrue(restore());assertFalse(restore(dispatched=false));assertFalse(restore(owner=false))
        assertFalse(restore(config=false));assertFalse(restore(network=false));assertFalse(restore(thermal=-1));assertFalse(restore(thermal=3))
    }
    @Test fun steadyCpuComparisonNormalizesRealWindowAndRejectsMissingDuration(){
        val cfg=PlanVTransportConfig(PlanVTransportArm.RUST_H2,PlanVTransportArm.RUST_H3)
        fun row(arm:PlanVTransportArm,ms:Long,cpu:Long)=JSONObject()
            .put("block",0).put("arm",arm.name).put("result","OBSERVED").put("route","same")
            .put("thermalStart",1).put("thermalChanged",false).put("steadyQualified",true)
            .put("steadyEntityProof",true).put("steadyCohort","same")
            .put("steadyRetiredOptionalCount",0).put("steadyRetiredOptionalCohort","empty")
            .put("steadyGroups","same").put("cpuMs",cpu).put("steadyDurationMs",ms)
        val a=row(cfg.reference,60_000,90_000)
        val b=row(cfg.candidate!!,80_000,120_000)
        fun pair()=PlanVTransportComparisonResults.compare(JSONArray().put(a).put(b),cfg)
            .getJSONObject(0).getJSONArray("blocks").getJSONObject(0)
        assertEquals(0L,pair().getLong("cpuBasisPointsDelta"))
        b.remove("steadyDurationMs")
        assertEquals("MISSING_METRIC",pair().getString("steadyVerdict"))
    }

    @Test fun thermalDriftDoesNotQualifyMatchedTransportPairs(){
        val cfg=PlanVTransportConfig(PlanVTransportArm.RUST_H2,PlanVTransportArm.RUST_H3)
        fun row(arm:PlanVTransportArm,thermal:Int,changed:Boolean)=JSONObject()
            .put("block",0).put("arm",arm.name).put("result","OBSERVED").put("route","same")
            .put("thermalStart",thermal).put("thermalChanged",changed)
            .put("coldQualified",true).put("coldEntityProof",true).put("coldCohort","same")
            .put("coldRetiredOptionalCount",0).put("coldRetiredOptionalCohort","empty").put("coldGroups","same").put("coldCodecMs",100)
        fun verdict(a:JSONObject,b:JSONObject)=PlanVTransportComparisonResults.compare(JSONArray().put(a).put(b),cfg)
            .getJSONObject(0).getJSONArray("blocks").getJSONObject(0).getString("coldVerdict")
        assertEquals("UNMATCHED_THERMAL_STATE",verdict(row(cfg.reference,0,false),row(cfg.candidate!!,1,false)))
        assertEquals("UNMATCHED_THERMAL_STATE",verdict(row(cfg.reference,0,true),row(cfg.candidate!!,0,false)))
        assertEquals("MATCHED",verdict(row(cfg.reference,1,false),row(cfg.candidate!!,1,false)))
    }
    @Test fun warmEpochAndSealRejectStaleSourcesWithoutLosingExistingCloses(){
        val a=PlanVTransportAttempt(0,PlanVTransportArm.OKHTTP_H2,0,42,"salt",AtomicLong())
        a.phase=PlanVTransportAttempt.Phase.COLD_START
        val cold=checkNotNull(a.issueIfCurrent(0,1,"https://example.invalid/c","c.m4s","GET",0,10))
        a.startWarmSource()
        assertNull(a.issueIfCurrent(0,2,"https://example.invalid/old","old.m4s","GET",0,10))
        val warm=checkNotNull(a.issueIfCurrent(1,3,"https://example.invalid/w","w.m4s","GET",0,10))
        a.seal()
        assertNull(a.issueIfCurrent(1,4,"https://example.invalid/new","new.m4s","GET",0,10))
        assertEquals(2L,a.unfinished())
        a.finish(cold,"h2",10,200,"COMPLETE",10,5)
        a.finish(warm,"h2",10,200,"COMPLETE",10,6)
        assertEquals(0L,a.unfinished())
        val phases=a.snapshot().getJSONObject("phases")
        assertEquals(1L,phases.getJSONObject("COLD_START").getLong("issued"))
        assertEquals(1L,phases.getJSONObject("WARM_START").getLong("issued"))
        assertEquals(0L,phases.getJSONObject("DRAIN").getLong("issued"))
    }

    @Test fun recoveryReplacesReaderOwnerInsteadOfDeadlockingBeforeReplacement(){
        val keep=PlanVTransportRunPolicy.Recovery.KEEP
        val wait=PlanVTransportRunPolicy.Recovery.WAIT
        val rebuild=PlanVTransportRunPolicy.Recovery.REBUILD
        assertEquals(keep,PlanVTransportRunPolicy.recovery(true,false,0))
        assertEquals(rebuild,PlanVTransportRunPolicy.recovery(true,false,1))
        assertEquals(wait,PlanVTransportRunPolicy.recovery(false,true,1))
        assertEquals(rebuild,PlanVTransportRunPolicy.recovery(false,false,0))
        assertEquals(rebuild,PlanVTransportRunPolicy.recovery(true,false,0,true))
        assertTrue(PlanVTransportConfig(bothPipelines=true,quick=true).recoveryStartupMs>35_000)
    }
    @Test fun realSourceSessionOwnershipDoesNotFollowNewPhaseOrTrial(){
        val attempt=PlanVTransportAttempt(0,PlanVTransportArm.OKHTTP_H2,0,42,"salt",AtomicLong())
        try {
            val trial=PlanRProduction.compare(PlanRProductionProfile.STANDARD,attempt)
            val cold=PlanRMediaTransport.SourceSession()
            assertSame(trial,cold.trial())
            attempt.startWarmSource()
            val warm=PlanRMediaTransport.SourceSession()
            assertNull(cold.trial())
            assertSame(trial,warm.trial())
            attempt.seal()
            assertNull(warm.trial())
            PlanRProduction.reset()
            assertNull(cold.trial())
        }finally{PlanRProduction.reset()}
    }
    @Test fun retryOnlyContainsFiveFailedCells(){
        val c=PlanVTransportConfig(bothPipelines=true,quick=true,failedOnly=true)
        val cells=(0 until c.totalAttempts).map{c.cell(42,it)}
        assertEquals(5,cells.size)
        assertEquals(5,cells.map{it.pipeline to it.arm}.distinct().size)
        assertEquals(1,cells.count{it.arm==PlanVTransportArm.OKHTTP_H1 && it.pipeline==PlanRProductionProfile.PROGRESSIVE_NATIVE})
        assertEquals(2,cells.count{it.arm==PlanVTransportArm.CRONET_H3})
        assertEquals(2,cells.count{it.arm==PlanVTransportArm.RUST_H3})
    }
}
