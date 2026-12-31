package app.grandvisor
import org.junit.Assert.*
import org.junit.Test

class PlanA22ContinuityEvidenceTest {
    @Test fun audioRecoveryNeedsCurrentPcmWritesAndOneSinkBufferOfAdvancingClock() {
        val trace = ProgrammeSinkTrace()
        val retired = trace.attach()
        val owner = trace.attach()
        trace.configurePcm(owner, 48_000, 4)
        val recovery = trace.recovery
        recovery.underrun(1000L, 500L)
        trace.write(retired, 1024, 90_000L, recoveryMs = 1010L)
        trace.position(owner, 100_000L, 1, recoveryMs = 1010L)
        trace.write(owner, 512, 110_000L, recoveryMs = 1020L)
        trace.position(owner, 110_000L, 2, recoveryMs = 1020L)
        trace.write(owner, 512, 110_000L, recoveryMs = 1400L)
        trace.position(owner, 590_000L, 3, recoveryMs = 1500L)
        assertTrue(recovery.active(1500L))
        trace.write(owner, 1024, 610_000L, recoveryMs = 1515L)
        trace.position(owner, 609_999L, 4, recoveryMs = 1519L)
        assertTrue(recovery.active(1519L))
        trace.position(owner, 610_000L, 5, recoveryMs = 1520L)
        assertFalse(recovery.active(1520L))
        assertFalse(recovery.observingPcm)
    }

    @Test fun aSecondUnderrunOrSinkResetCannotReusePreviouslyAcceptedPcm() {
        val trace = ProgrammeSinkTrace()
        val owner = trace.attach()
        trace.configurePcm(owner, 48_000, 4)
        val recovery = trace.recovery
        recovery.underrun(1000L, 500L)
        trace.write(owner, 1024, 100_000L, recoveryMs = 1010L)
        trace.position(owner, 100_000L, 1, recoveryMs = 1010L)
        trace.write(owner, 1024, 120_000L, recoveryMs = 1020L)
        recovery.underrun(1260L, 500L)
        trace.position(owner, 600_000L, 2, recoveryMs = 1510L)
        trace.write(owner, 1024, 620_000L, recoveryMs = 1520L)
        trace.position(owner, 620_000L, 3, recoveryMs = 1520L)
        trace.write(owner, 1024, 640_000L, recoveryMs = 1530L)
        trace.position(owner, 2_500_000L, 4, recoveryMs = 1530L)
        assertTrue(recovery.active(1530L))
        trace.flush(owner)
        trace.position(owner, 2_600_000L, 5, recoveryMs = 1750L)
        assertTrue(recovery.active(1750L))
        assertTrue(recovery.active(3759L))
        assertFalse(recovery.active(3760L))
    }

    @Test fun sinkSeparatesAnExplicitClockResetFromARegressionWithinTheEpoch() {
        val trace = ProgrammeSinkTrace()
        val owner = trace.attach()
        trace.position(owner, 300, 1000)
        trace.flush(owner)
        trace.position(owner, 100, 2000)
        assertEquals(0L, trace.snapshot().getLong("regressions"))
        trace.position(owner, 90, 3000)
        assertEquals(1L, trace.snapshot().getLong("regressions"))
        trace.discontinuity(owner)
        trace.position(owner, 25, 4000)
        assertEquals(1L, trace.snapshot().getLong("regressions"))
        trace.flush(owner)
        trace.position(owner, 20, 3999)
        assertEquals(2L, trace.snapshot().getLong("regressions"))
    }

    @Test fun qualityRestartsCannotBorrowThePreviousCallback() {
        val trace = ProgrammeSinkTrace()
        val owner = trace.attach()
        trace.position(owner,100,1)
        for (starts in 7L..8L) {
            val flushes = trace.snapshot().getLong("flushes")
            trace.flush(owner)
            val landed = trace.snapshot()
            trace.write(owner,4,100+starts)
            trace.position(owner,100+starts,starts)
            val now = trace.snapshot()
            assertFalse(planA22QualityProgrammeReady(starts,starts,1,flushes,landed,now))
            assertFalse(planA22QualityProgrammeReady(starts,starts+1,1,flushes,landed,landed))
            assertTrue(planA22QualityProgrammeReady(starts,starts+1,1,flushes,landed,now))
            assertTrue(planA22QualityProgrammeReady(starts,starts,1,flushes+1,landed,now))
            trace.pause(owner)
            assertFalse(planA22QualityProgrammeReady(starts,starts+1,1,flushes,landed,trace.snapshot()))
        }
    }

    @Test fun rewindBaselineRequiresAStartedTrackAndProgressOnTheLandedSink() {
        val trace = ProgrammeSinkTrace()
        val owner = trace.attach()
        trace.position(owner, 300, 10)
        trace.flush(owner)
        trace.position(owner, 100, 20)
        val landed = trace.snapshot()
        trace.write(owner, 4, 110)
        trace.position(owner, 110, 30)
        val advancing = trace.snapshot()
        assertFalse(planA22PostSeekProgrammeReady(4, 4, 1, landed, advancing))
        assertFalse(planA22PostSeekProgrammeReady(4, 5, 1, landed, landed))
        assertFalse(planA22PostSeekProgrammeReady(4, 5, 0, landed, advancing))
        assertTrue(planA22PostSeekProgrammeReady(4, 5, 1, landed, advancing))
        trace.attach()
        assertFalse(planA22PostSeekProgrammeReady(4, 5, 1, landed, trace.snapshot()))
    }

    @Test fun sinkRequiresCurrentOwnerBytesClockAndNoInterruption() {
        val trace = ProgrammeSinkTrace()
        val owner = trace.attach()
        trace.position(owner,100,10)
        val before = trace.snapshot()
        check(ProgrammeSinkTrace.verdict(before,trace.snapshot()) == "NO_PROGRESS")
        trace.write(owner,4,110)
        trace.position(owner,120,20)
        check(ProgrammeSinkTrace.verdict(before,trace.snapshot()) == "ADVANCING")
        trace.pause(owner)
        check(ProgrammeSinkTrace.verdict(before,trace.snapshot()) == "DISRUPTION")
        trace.attach()
        trace.position(owner,150,30)
        check(trace.snapshot().getLong("positionUs") == -1L)
        check(ProgrammeSinkTrace.verdict(before,trace.snapshot()) == "OWNER_CHANGED")
        check(ProgrammeSinkTrace.verdict(null,trace.snapshot()) == "UNVERIFIED")
    }

    @Test fun counterResetAcrossOwnersDoesNotFakeMovement() {
        val a=Any();val b=Any()
        val probe=PlanA22MotionProbe(0)
        probe.sample(0,a,10,1,1)
        probe.sample(50,a,12,1,1)
        probe.sample(100,null,-1,0,0)
        probe.sample(150,b,0,0,1)
        probe.sample(200,b,1,1,1)
        val report=probe.json(200)
        assertEquals(150L,report.getLong("maxObservedProgressIntervalMs"))
        assertEquals(2,report.getInt("ownerChanges"))
        assertEquals(1,report.getInt("peakActiveVideoDecoders"))
    }
    @Test fun overlappingRingsCountUnionOnly() {
        val before=PlanA22UiVisibility.snapshot(1000)
        PlanA22UiVisibility.enter("BUFFERING_RING:test1",1000)
        PlanA22UiVisibility.enter("BUFFERING_RING:test2",1100)
        PlanA22UiVisibility.leave("BUFFERING_RING:test1",1200)
        PlanA22UiVisibility.leave("BUFFERING_RING:test2",1300)
        val result=PlanA22UiVisibility.delta(before,PlanA22UiVisibility.snapshot(1300))
        assertEquals(300L,result.getLong("BUFFERING_RING"))
    }
    @Test fun audioTrackRecreationIsVisibleEvenWithTheSameDecoderAndNoUnderrun() {
        val before=org.json.JSONObject().put("activeAudioTracks",1).put("audioEvents",1L)
            .put("audioTrackEvents",1L).put("audioUnderruns",0L).put("audioSinkErrors",0L)
            .put("audioPositionStarts",1L)
        val restarted = org.json.JSONObject(before.toString()).put("audioPositionStarts", 2L)
        assertEquals("AUDIO_DISRUPTION_EVENT_OBSERVED", planA25AudioContinuity(before,restarted,true,false).getString("result"))
        val recreated=org.json.JSONObject(before.toString()).put("audioTrackEvents",3L)
        assertEquals("NO_AUDIO_DISRUPTION_EVENT_OBSERVED",planA25AudioContinuity(before,before,true,false).getString("result"))
        assertEquals("AUDIO_DISRUPTION_EVENT_OBSERVED",planA25AudioContinuity(before,recreated,true,false).getString("result"))
        assertEquals("OWNER_CHANGED",planA25AudioContinuity(before,recreated,false,false).getString("result"))
        assertEquals("UNVERIFIED",planA25AudioContinuity(before,org.json.JSONObject(),true,false).getString("result"))
    }
}
