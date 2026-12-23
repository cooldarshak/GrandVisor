package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class A401EditEvidenceTest {

    @Test fun avcParentTimesAreRelativeToIntentAndNeverUseAtlasGroupNumbers() {
        var now = 9_000_000_000L
        val timing = A4SwitchTiming(now) { now }
        now += 101L
        timing.AvcParent(2_000_000L, 4_000_000L).reject(A4SwitchTiming.AvcReject.METADATA_PENDING)
        now += 200L
        val second = timing.AvcParent(4_000_000L, 6_000_000L)
        timing.Read(A4SwitchTiming.Role.VIDEO, lane = 21, avcParentStartUs = 4_000_000L, avcExpansion = true).finish(300)
        timing.reused(null, 22, 1, 2, 400, false, avcParentStartUs = 4_000_000L, avcExpansion = true)
        now += 500L
        second.moveCut(4_500_000L)
        second.arm()
        val before = timing.snapshot()
        now += 1L
        second.claim()
        val after = timing.snapshot()
        assertEquals(4, before.getJSONArray("avcParents").length())
        val stages = after.getJSONArray("avcParents")
        assertEquals(listOf("SAMPLED", "REJECTED", "SAMPLED", "ARMED", "CLAIMED"),
            (0 until stages.length()).map { stages.getJSONObject(it).getString("stage") })
        assertEquals("METADATA_PENDING", stages.getJSONObject(1).getString("reason"))
        assertEquals(4_000_000L, stages.getJSONObject(2).getLong("cutUs"))
        assertEquals(4_500_000L, stages.getJSONObject(3).getLong("cutUs"))
        assertEquals(4_500_000L, stages.getJSONObject(4).getLong("cutUs"))
        assertEquals(801L, stages.getJSONObject(3).getLong("fromIntentNs"))
        assertEquals(802L, stages.getJSONObject(4).getLong("fromIntentNs"))
        assertEquals(6_000_000L, stages.getJSONObject(4).getLong("parentEndUs"))
        for (i in 0..1) {
            val read = after.getJSONArray("reads").getJSONObject(i)
            assertEquals(4_000_000L, read.getLong("avcParentStartUs"))
            assertTrue(read.getBoolean("avcExpansion"))
            assertFalse(read.has("group"))
        }
        assertEquals(0, after.getJSONArray("arms").length())
        repeat(10) { timing.AvcParent(0, 1).reject(A4SwitchTiming.AvcReject.LATE) }
        assertEquals(24, timing.snapshot().getJSONArray("avcParents").length())
        assertEquals(1, timing.snapshot().getInt("dropped"))
    }

    @Test fun build39CanCompareTheOuterArmsWithoutRelaxingReserveOrEpochChecks() {
        val rows=JSONArray()
        listOf(49723,24766,30544,51663).forEachIndexed { index,reserve ->
            rows.put(probe(index%2==0).put("bufferBeforeMs",reserve))
        }
        val pair=A401EditEvidence.pacingAttempts(rows)
        assertEquals("MATCHED",pair.getString("status"))
        assertEquals(0,pair.getInt("startIndex"))
        assertEquals(3,pair.getInt("endIndex"))
        rows.getJSONObject(3).put("networkEpochAfter",999)
        assertNotEquals("MATCHED",A401EditEvidence.pacingAttempts(rows).getString("status"))
    }

    @Test fun preserveFirstComparableAdjacentPairAcrossAlternatingRetries() {
        val rows=JSONArray().put(probe(true).put("pacedRenders",0))
            .put(probe(false).put("networkEpochAfter",4)).put(probe(true)).put(probe(false))
        val result=A401EditEvidence.pacingAttempts(rows)
        assertEquals(2,result.getInt("startIndex"))
        assertEquals("MATCHED",result.getString("status"))
    }

    @Test fun cachedVideoCanWaitForAnUpstreamMaster() {
        val trace=A4SwitchTiming(0L) { 10_000_000L }
        trace.pickerPrepared(false,0,true,2 to 1)
        trace.Read(A4SwitchTiming.Role.MASTER).finish(10,101)
        trace.reused(4,0,0,0,100,false)
        val atApply=trace.snapshot()
        assertEquals(2,atApply.getInt("pickerPlaylistsBeforeApply"))
        assertEquals(1,atApply.getInt("pickerInitsBeforeApply"))
        assertFalse(atApply.getBoolean("pickerFragmentBeforeApply"))
        assertEquals("UPSTREAM",A401EditEvidence.prerequisitePath(atApply))
        assertEquals("CACHE",PlanA401.sourcePath(atApply,false))
        trace.metadataJoined(A4SwitchTiming.Role.INIT,30)
        assertEquals("MIXED",A401EditEvidence.prerequisitePath(trace.snapshot()))
        assertEquals("UNKNOWN",A401EditEvidence.prerequisitePath(atApply.put("dropped",1)))
    }

    @Test fun onlyCurrentOwnersUnderrunsAreCorrelatedToTheirOwnAction() {
        val ring=A401AudioEvents()
        for(i in 1..7)ring.record(i.toLong(),i*1_000_000L,33L)
        val row=JSONObject().put("handlerNs",3_000_000L).put("handlerToArmMs",1)
            .put("armToCodecCallbackMs",1).put("handlerToMovingLayoutSubmissionMs",3)
        val action=JSONObject().put("before",JSONObject().put("decoderLifecycle",JSONObject().put("audioUnderruns",1)))
            .put("audioUnderrunDelta",5)
        ring.attach(row,action)
        val events=row.getJSONArray("audioUnderrunCallbacks")
        assertEquals(listOf("BEFORE_APPLY","PREPARATION","WAIT_FOR_CALLBACK","AFTER_CALLBACK","AFTER_MOTION"),
            (0 until events.length()).map { events.getJSONObject(it).getString("callbackPhase") })
        assertEquals(0,row.getInt("missingUnderrunCallbacks"))
        ring.attach(row,action.put("audioUnderrunDelta",7))
        assertEquals(1,row.getInt("missingUnderrunCallbacks"))
    }

    @Test fun missingIntermediateRetirementCanBeSupersededOrObservedLate() {
        val intent=JSONObject().put("installedCount",8).put("visibleCount",1).put("incomingCount",7)
        val next=JSONObject().put("handlerNs",76_670_000L).put("switchTiming",JSONObject().put("atIntent",intent))
        fun follow(owner:Boolean,at:Long):JSONObject {
            val row=JSONObject().put("handlerNs",1000L).put("retirementCheck","INTERMEDIATE")
                .put("singleSourceObserved",false)
            A401EditEvidence.followRetirement(row,next,owner,at)
            assertFalse(row.getBoolean("singleSourceObserved"))
            assertFalse(row.has("singleObservedWithin650ms"))
            return row
        }
        assertEquals("SUPERSEDED_STILL_INSTALLED",follow(true,0).getString("retirementOutcome"))
        assertEquals("OWNER_CHANGED",follow(false,50_001_000L).getString("retirementOutcome"))
        assertEquals(50.0,follow(true,50_001_000L).getDouble("handlerToSingleVideoRetirementMs"),0.001)
        intent.put("installedCount",1)
        assertEquals("UNVERIFIED",follow(true,76_671_000L).getString("retirementOutcome"))
    }

    private fun probe(on:Boolean)=JSONObject().put("pacingEnabled",on).put("pacedRenders",if(on) 3 else 0)
        .put("priorChannelIds",JSONArray(listOf(1033))).put("requestedChannelIds",JSONArray(listOf(1033,1016)))
        .put("bufferBeforeMs",20000).put("dwellMs",600).put("networkEpoch",3).put("networkEpochAfter",3)
        .put("renditionHeights",JSONObject().put("channel-1033",1080).put("channel-1016",540))
        .put("thermalBefore",3).put("thermalAfter",3).put("activationEvidence","CACHED_VIDEO")
        .put("videoReadPath","CACHE").put("prerequisiteReadPath","CACHE")
        .put("switchTiming",JSONObject().put("dropped",0).put("reads",JSONArray()
            .put(JSONObject().put("role","VIDEO").put("completed",true).put("source","CACHE"))
            .put(JSONObject().put("role","MASTER").put("completed",true).put("source","CACHE"))))
        .put("selectionPositionMs",50000).put("handlerToMovingLayoutSubmissionMs",if(on) 950 else 1000)
        .put("handlerToArmMs",310).put("armToCodecCallbackMs",500)
        .put("longestObservedEglGapWithinInteractionMs",66).put("audioUnderrunDelta",if(on) 2 else 0)
        .put("allRequestedFramesVerified",true).put("verdict","WITHIN_INTERNAL_LIMIT")

    @Test fun readinessSeparatesVerifiedRestorationFromPartialPreparationAndUnknownAudio() {
        val restored=probe(false).put("installedProjectionVerified",true)
            .put("verdict","WITHIN_INTERNAL_LIMIT").put("handlerToMovingLayoutSubmissionMs",68)
        val partial=probe(false).put("preparedAtActivation","PARTIAL_INSTALL")
            .put("audioUnderrunDelta",JSONObject.NULL).put("verdict","UNVERIFIED")
        val mixed=probe(true).put("videoReadPath","MIXED").put("verdict","SLOW")
        val result=A401EditEvidence.cohorts(JSONArray(listOf(restored,partial,mixed)))
        assertEquals(68,result.getJSONObject("INSTALLED").getInt("medianMs"))
        val group=result.getJSONObject("PARTIAL")
        assertEquals(2,group.getInt("attempted"))
        assertEquals(1,group.getInt("timed"))
        assertEquals(1,group.getInt("audioWindows"))
        assertEquals(2,group.getInt("audioUnderruns"))
        assertEquals(2,group.getJSONObject("prerequisitePaths").getInt("CACHE"))
    }

    @Test fun unmatchedPrimingCannotCountAsControlOrReplaceAnAlreadyValidPair() {
        val on=probe(true).put("bufferBeforeMs",14581)
        val off=probe(false).put("bufferBeforeMs",43380)
        val repeat=probe(true).put("bufferBeforeMs",43378)
        val arms=JSONArray(listOf(on,off,repeat))
        val result=A401EditEvidence.pacingAttempts(arms)
        assertEquals("MATCHED",result.getString("status"))
        assertEquals(1,result.getInt("startIndex"))
        assertEquals("UNMATCHED_BUFFER",result.getJSONObject("firstAttempt").getString("status"))
        on.put("bufferBeforeMs",43379)
        assertEquals(0,A401EditEvidence.pacingAttempts(arms).getInt("startIndex"))
        off.getJSONObject("switchTiming").getJSONArray("reads").getJSONObject(0).put("source","JOINED")
        assertEquals("UNMATCHED_READ_MIX",A401EditEvidence.pacingAttempts(arms).getString("status"))
    }

    @Test fun treatmentOrderDoesNotChangeComparisonAndUnmatchedInputsHaveNoEffectEstimate() {
        val on=probe(true)
        val off=probe(false)
        for(order in listOf(listOf(on,off),listOf(off,on))) {
            val result=A401EditEvidence.comparePacing(JSONArray(order))
            val deltas=result.getJSONObject("enabledMinusDisabled")
            assertEquals(-50.0,deltas.getDouble("handlerToMovingLayoutSubmissionMs"),0.0)
            assertEquals(2,deltas.getInt("audioUnderrunDelta"))
        }
        for(other in listOf(probe(true),probe(false).put("selectionPositionMs",50251),
            probe(false).put("bufferBeforeMs",43380),probe(false).put("prerequisiteReadPath","UPSTREAM"),probe(false).put("pacedRenders",1),
            probe(false).put("allRequestedFramesVerified",false),probe(false).put("networkEpochAfter",4),
            probe(false).put("verdict","UNVERIFIED"),probe(false).put("renditionHeights",JSONObject()))) {
            assertFalse(A401EditEvidence.comparePacing(JSONArray().put(on).put(other)).has("enabledMinusDisabled"))
        }
    }

    @Test fun slowerPacingCutIsReportedRatherThanDiscarded() {
        fun edit(on:Boolean,cutUs:Long):JSONObject {
            val row=probe(on).put("cameraQueue",JSONObject().put("group",248))
            row.getJSONObject("switchTiming").put("arms",
                JSONArray().put(JSONObject().put("group",248).put("cutUs",cutUs)))
            return row
        }
        val off=edit(false,1432320000L)
        fun compare(cutUs:Long)=A401EditEvidence.comparePacing(JSONArray(listOf(off,edit(true,cutUs))))
        assertTrue(compare(1432320000L).getBoolean("sameArmedCut"))
        val delayed=compare(1434240000L)
        assertEquals("MATCHED",delayed.getString("status"))
        assertFalse(delayed.getBoolean("sameArmedCut"))
        assertEquals(1920000L,delayed.getLong("enabledMinusDisabledCutUs"))
    }
}
