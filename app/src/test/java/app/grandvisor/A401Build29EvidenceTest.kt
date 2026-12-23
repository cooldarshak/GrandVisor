package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class A401Build29EvidenceTest {
    private fun sample(starts:Int,stage:Int):JSONObject {
        val afterSeek=if(stage>0)1 else 0
        val sink=JSONObject().put("owner",1L).put("pauses",1L+afterSeek)
            .put("regressions",afterSeek).put("flushes",3L+afterSeek).put("discontinuities",0L)
            .put("positionUs",listOf(1001478375098L,1001468373333L,1001468533333L,1001470100000L)[stage])
            .put("acceptedBytes",16968960L+96000L*stage).put("sampledNs",563396469361745L+stage*160000000L)
            .put("pcmEdges",4142L+23L*stage).put("pcmGapsOver20ms",0L)
        return JSONObject().put("audioTrackEvents",3+2*afterSeek).put("activeAudioTracks",1)
            .put("audioEvents",1).put("audioUnderruns",0).put("audioPositionStarts",starts)
            .put("audioSinkErrors",0).put("sink",sink)
    }
    private fun seek(previous:Int=1,landed:Int=previous):JSONObject =
        JSONObject().put("action","A4_BACKWARD_SEEK").put("seekDispatchAtElapsedMs",972498350)
            .put("actionReadinessVerdict","PASS").put("actionTotalMs",392).put("seekTargetMs",1468372)
            .put("seekCodecPositionEvidence","CODEC_EVENT_POSITION_CONSISTENT_NOT_PRESENTATION")
            .put("before",JSONObject().put("decoderLifecycle",sample(previous,0)))
            .put("after",JSONObject().put("decoderLifecycle",sample(landed,1)))

    private fun receipt(action:JSONObject,now:JSONObject=sample(2,2),sameOwner:Boolean=true,
                        dispatch:Boolean=true,events:Int=0,ms:Long=160):JSONObject =
        A401SeekRecovery.report(action,now,sameOwner,dispatch,
            JSONObject().put("complete",true).put("events",events),false,ms)

    @Test fun delayedSeekRestartCannotContaminateNextEditOrPostRestoreWatch() {
        for(starts in listOf(1,6)) {
            val current=sample(starts+1,2)
            val action=seek(starts)
            val landed=action.getJSONObject("after").getJSONObject("decoderLifecycle")
            val before=action.getJSONObject("before").getJSONObject("decoderLifecycle")
            assertFalse(A401SeekRecovery.ready(before,landed,sample(starts,2)))
            assertTrue(A401SeekRecovery.ready(before,landed,current))
            val report=receipt(action,current)
            assertEquals("RECOVERED",report.getString("status"))
            assertEquals("START_AFTER_SEEK_READINESS",report.getString("reason"))
            assertEquals("AUDIO_DISRUPTION_EVENT_OBSERVED",report.getJSONObject("rawContinuity").getString("result"))
            assertEquals("NO_AUDIO_DISRUPTION_EVENT_OBSERVED",
                planA25AudioContinuity(current,sample(starts+1,3),true,false).getString("result"))
            // Subsequent unexpected starts still fail the original gate.
            assertEquals("AUDIO_DISRUPTION_EVENT_OBSERVED",
                planA25AudioContinuity(current,sample(starts+2,3),true,false).getString("result"))
        }
        assertEquals("START_BY_SEEK_READINESS",receipt(seek(landed=2)).getString("reason"))
    }

    @Test fun noExtraRestartRebufferTrackChangePcmHoleOrCounterErrorCanPass() {
        val action=seek()
        fun assertFailure(now:JSONObject) = assertEquals("DISRUPTION",receipt(action,now).getString("status"))
        assertFailure(sample(3,2))
        for(key in listOf("audioTrackEvents","audioSinkErrors","audioUnderruns","audioEvents"))
            assertFailure(sample(2,2).put(key,7))
        for(key in listOf("owner","flushes","regressions","pauses","discontinuities","pcmGapsOver20ms"))
            assertFailure(sample(2,2).also { it.getJSONObject("sink").put(key,10L) })
        assertEquals("DISRUPTION",receipt(action,events=1).getString("status"))
        assertEquals("DISRUPTION",receipt(action,sameOwner=false).getString("status"))
        assertEquals("UNVERIFIED",receipt(action,dispatch=false).getString("status"))
        assertEquals("UNVERIFIED",receipt(action,ms=2001).getString("status"))
        assertEquals("UNVERIFIED",receipt(action,sample(1,2)).getString("status"))
        assertEquals("UNVERIFIED",receipt(action,sample(2,1)).getString("status"))
        assertEquals("UNVERIFIED",receipt(action,sample(2,2).also { it.remove("audioEvents") }).getString("status"))
        action.getJSONObject("before").getJSONObject("decoderLifecycle").getJSONObject("sink").put("flushes",4L)
        assertFailure(sample(2,2))
    }

    @Test fun recoveryWindowDoesNotReplaceTheOriginalSeekTimingLimit() {
        val action=seek()
        fun gates(key:String)=PlanA401.audit(JSONArray(),0,JSONArray().put(action),true,"SETTLED",null,JSONObject())
            .getJSONArray(key).toString()
        assertTrue(gates("unknown").contains("A4_BACKWARD_SEEK.postSeekAudio"))
        action.put("postSeekAudio",receipt(action,events=1).put("observed",true))
        assertTrue(gates("missed").contains("A4_BACKWARD_SEEK.postSeekAudio"))
        action.put("postSeekAudio",receipt(action).put("observed",true)).put("actionTotalMs",800)
        assertFalse(gates("missed").contains("A4_BACKWARD_SEEK.postSeekAudio"))
        assertTrue(gates("missed").contains("A4_BACKWARD_SEEK.seekObservation"))
    }

    @Test fun installedAtIntentDoesNotProvePruneWasCancelled() {
        val removal=JSONObject().put("handlerNs",1_000_000L).put("retirementCheck","INTERMEDIATE")
        val intent=JSONObject().put("installedCount",2).put("visibleCount",1).put("incomingCount",1)
        val edit=JSONObject().put("handlerNs",1_178_000_000L)
            .put("handlerToMovingLayoutSubmissionMs",2630.0)
            .put("switchTiming",JSONObject().put("atIntent",intent))
        A401EditEvidence.followRetirement(removal,edit,true,1_823_000_000L)
        assertEquals("RETIRED_DURING_NEXT_APPLY",removal.getString("retirementOutcome"))
        assertEquals(645.0,removal.getDouble("nextApplyToSingleVideoRetirementMs"),0.001)
        assertFalse(removal.has("singleSourceObserved"))
        assertFalse(removal.has("singleObservedWithin650ms"))
    }

    @Test fun recordSupersededHideWithoutCountingRevealFeedbackAsItsOwn() {
        val report=JSONObject()
        val hide=JSONObject().put("handlerNs",1_000_000L).put("handlerToMovingLayoutSubmissionMs",44.7)
        val reveal=JSONObject().put("handlerNs",98_768_177L).put("handlerToFeedbackSubmissionMs",174.6)
        A401InstalledProbe.receipts(report,hide,reveal)
        assertEquals("NO_RECEIPT_OBSERVED",report.getString("hideFeedbackObservation"))
        assertEquals(53.068177,report.getDouble("hideMotionToRevealHandlerMs"),0.0001)
        assertFalse(hide.has("handlerToFeedbackSubmissionMs"))
        A401InstalledProbe.receipts(report,hide.put("handlerToFeedbackSubmissionMs",104),reveal)
        assertEquals("COMMITTED_AFTER_REVEAL_HANDLER",report.getString("hideFeedbackObservation"))
    }

    @Test fun lateCommitOnlyCreditsOriginalTraceAndHandler() {
        val edit=JSONObject().put("traceId",34L).put("handlerNs",1_000_000L)
            .put("handlerToFeedbackSubmissionMs",JSONObject.NULL)
        fun trace(id:Long,handler:Long)=SelectionPresentationTrace(id,1000010431L,handler,setOf("main"),null,
            inputReceipt=PlanA31InputReceipt(null,handler,"APP_SCRIPTED_HANDLER"))
        val hide=trace(34,1_000_000L)
        val reveal=trace(35,98_768_177L)
        reveal.inputFrameCommitted(135_000_000L)
        A401InstalledProbe.captureLateFeedback(edit,reveal)
        A401InstalledProbe.captureLateFeedback(edit,hide)
        assertTrue(edit.isNull("handlerToFeedbackSubmissionMs"))
        val wrongHandler=trace(34,5_000_000L)
        wrongHandler.inputFrameCommitted(85_000_000L)
        A401InstalledProbe.captureLateFeedback(edit,wrongHandler)
        assertTrue(edit.isNull("handlerToFeedbackSubmissionMs"))
        hide.inputFrameCommitted(118_000_000L)
        A401InstalledProbe.captureLateFeedback(edit,hide)
        assertEquals(117.0,edit.getDouble("handlerToFeedbackSubmissionMs"),0.001)
        assertFalse(edit.getBoolean("feedbackWithin100ms"))
        assertTrue(edit.getBoolean("feedbackReceiptAfterTraceClose"))
    }
}
