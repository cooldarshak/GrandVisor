package app.grandvisor

import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class A401Build28EvidenceTest {
    @Test fun joinedReadOverlapCountsOnce() {
        val arm=JSONObject().put("group",436)
        val queue=JSONObject().put("group",436).put("armedFromTapNs",1655000000L)
            .put("claimFromTapNs",1656000000L).put("openedFromTapNs",1657000000L)
            .put("submittedFromTapNs",2398000000L)
        fun read(begin:Double,end:Double)=JSONObject().put("completed",true).put("beginMs",begin).put("endMs",end)
        val reads=JSONArray().put(read(116.0,1018.0).put("source","JOINED"))
            .put(read(1226.0,1536.0)).put(JSONObject().put("source","CACHE"))
        val timing=JSONObject().put("dropped",0).put("arms",JSONArray().put(arm)).put("reads",reads)
        fun phases()=checkNotNull(A4SwitchPhases.report(timing,queue,0.0))
        val result=phases()
        assertEquals(902.0,result.getDouble("joinedUnionMs"),0.001)
        assertEquals(310.0,result.getDouble("networkUnionMs"),0.001)
        assertEquals(443.0,result.getDouble("otherPreArmMs"),0.001)
        // Joined media reports a wait rather than a start. Overlap both
        // earlier windows and count only the 208 ms between them.
        reads.put(JSONObject().put("source","JOINED").put("waitMs",500)
            .put("endMs",1300).put("completed",true))
        assertEquals(1420.0,phases().getDouble("readUnionMs"),0.001)
        assertEquals(235.0,phases().getDouble("otherPreArmMs"),0.001)
    }

    @Test fun stalledRetirementAndChangedOwnerCannotLookClean() {
        var now=0L
        val watch=A401Continuity { now }
        watch.onPlaybackStateChanged(Player.STATE_READY)
        now=103
        watch.onPlaybackStateChanged(Player.STATE_BUFFERING)
        now=159
        watch.onPlaybackStateChanged(Player.STATE_BUFFERING)
        now=305
        watch.onPlaybackStateChanged(Player.STATE_READY)
        now=10128
        watch.onPlaybackStateChanged(Player.STATE_BUFFERING)
        val report=watch.result(false,13334,false)
        assertEquals(3408L,report.getLong("ms"))
        assertEquals(2,report.getInt("events"))
        assertFalse(report.getBoolean("complete"))
        assertTrue(report.getBoolean("open"))
        val action=JSONObject().put("action","A4_BURST_RETURN").put("playerBuffering",report)
            .put("handlerToSingleObservationUpperBoundMs",13334)
        val missed=PlanA401.audit(JSONArray(),0,JSONArray().put(action),true,"SETTLED",null)
            .getJSONArray("missed").toString()
        assertTrue(missed.contains("A4_BURST_RETURN.rebuffer"))
        assertTrue(missed.contains("A4_BURST_RETURN.singleObservation"))
    }

    @Test fun installedRevealRequiresSameAdvancingGraph() {
        fun edit(hide:Boolean):JSONObject {
            val intent=JSONObject().put("installedCount",8).put("visibleCount",if(hide)8 else 1)
                .put("incomingCount",7).put("incomingAlreadyInstalled",7)
            return JSONObject().put("switchTiming",JSONObject().put("atIntent",intent))
                .put("installedProjectionVerified",!hide).put("allRequestedFramesVerified",true)
                .put("firstMovingAtlasGeneration",3).put("firstMovingCodecEpoch",3)
                .put("firstMovingCodecPtsUs",if(hide)2575400000L else 2575500000L)
                .put("handlerToMatchingLayoutMs",32).put("handlerToMovingLayoutSubmissionMs",68)
                .put("handlerToFeedbackSubmissionMs",69).put("longestObservedEglGapWithinInteractionMs",43)
                .put("verdict","WITHIN_INTERNAL_LIMIT")
        }
        val before=edit(true)
        val after=edit(false)
        fun verdict()=A401InstalledProbe.classify(before,after)
        assertEquals("WITHIN_OBSERVED_LIMITS",verdict())
        fun audit():JSONObject {
            val probe=JSONObject().put("status",verdict()).put("hide",before).put("reveal",after)
            return PlanA401.audit(JSONArray(),0,JSONArray(),true,"SETTLED",null,JSONObject().put("installedProbe",probe))
        }
        // The next Apply may close the hide trace before HWUI commits.
        // Preserve measured EGL motion and leave missing feedback open.
        before.remove("handlerToFeedbackSubmissionMs")
        assertEquals("WITHIN_OBSERVED_LIMITS",verdict())
        assertTrue(audit().getJSONArray("unknown").toString().contains("installed.hide.feedback"))
        before.put("handlerToFeedbackSubmissionMs",100.0)
        after.put("handlerToFeedbackSubmissionMs",100.01)
        val missed=audit().getJSONArray("missed").toString()
        assertFalse(missed.contains("installed.hide.feedback"))
        assertTrue(missed.contains("installed.reveal.feedback"))
        after.put("handlerToFeedbackSubmissionMs",69)
        after.put("handlerToMovingLayoutSubmissionMs",100.01)
        assertEquals("MISSED",verdict())
        after.put("firstMovingCodecPtsUs",2575400000L)
        assertEquals("NO_ADVANCE",verdict())
        after.put("firstMovingCodecEpoch",4)
        assertEquals("GENERATION_CHANGED",verdict())
        after.getJSONObject("switchTiming").getJSONObject("atIntent").put("installedCount",1)
        assertEquals("SLOTS_NO_LONGER_INSTALLED",verdict())
    }

    @Test fun rapidCloseMayStillNeedBothUnfinishedOnboards() {
        val trace=A4SwitchTiming(1L)
        trace.installed(setOf("1033","1005","1020"),setOf("1033","1009","1005","1020"),
            listOf("1033","1009","1016","1011"))
        val folded=JSONObject().put("traceId",31)
        PlanA401.rapidEvidence(folded,JSONObject().put("id",31).put("switchTiming",trace.snapshot()),false)
        assertEquals(0,folded.getInt("incomingRelativeToUi"))
        assertEquals(2,folded.getInt("requestedMissingFromAtlas"))
    }

    @Test fun cachedVideoWaitingForParentsCannotEnterFullyCachedCohort() {
        val row=JSONObject().put("videoReadPath","CACHE").put("prerequisiteReadPath","MIXED")
        assertEquals("PARTIAL",A401EditEvidence.cohort(row))
        row.put("prerequisiteReadPath","UPSTREAM")
        assertEquals("PARTIAL",A401EditEvidence.cohort(row))
        row.put("prerequisiteReadPath","CACHE")
        assertEquals("CACHED_VIDEO",A401EditEvidence.cohort(row))
        row.put("videoReadPath","UPSTREAM").put("activationEvidence","COLD_VIDEO_READ")
        assertEquals("PARTIAL",A401EditEvidence.cohort(row))
        row.put("prerequisiteReadPath","UPSTREAM")
        assertEquals("COLD_VIDEO",A401EditEvidence.cohort(row))
    }
}
