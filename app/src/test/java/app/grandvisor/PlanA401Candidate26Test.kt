package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange
import app.grandvisor.tiled.FiniteArchiveMetadataReuse
import org.junit.Assert.*
import org.junit.Test

class PlanA401Candidate26Test {
    @Test fun sixteenMillisecondRemovalKeepsFirstAudioSampleAndChecksOneMorePcmWrite() {
        val trace=ProgrammeSinkTrace()
        val id=trace.attach()
        trace.configurePcm(id,48_000,4)
        trace.position(id,100,1)
        trace.write(id,3840,0)
        fun lifecycle()=org.json.JSONObject().put("activeAudioTracks",1).put("audioEvents",1L)
            .put("audioTrackEvents",1L).put("audioUnderruns",0L).put("audioSinkErrors",0L)
            .put("audioPositionStarts",1L).put("sink",trace.snapshot())
        val before=lifecycle()
        trace.position(id,110,2)
        val initial=planA25AudioContinuity(before,lifecycle(),true,false)
        fun action()=org.json.JSONObject().put("actionTotalMs",16).put("readinessObservedAtElapsedMs",100)
            .put("programmeAudioContinuity",initial).put("before",org.json.JSONObject().put("decoderLifecycle",before))
        val short=action()
        trace.write(id,3840,20_000)
        trace.position(id,120,3)
        PlanA401.completeShortAudioObservation(short,lifecycle(),false,false,130)
        PlanA401.completeShortAudioObservation(short,lifecycle(),true,false,351)
        assertFalse(short.has("audioAtReadiness"))
        PlanA401.completeShortAudioObservation(short,lifecycle(),true,false,134)
        assertEquals(16,short.getInt("actionTotalMs"))
        assertEquals("NO_PROGRESS",short.getJSONObject("audioAtReadiness").getString("sinkProgress"))
        val final=short.getJSONObject("programmeAudioContinuity")
        assertEquals("ADVANCING",final.getString("sinkProgress"))
        assertEquals(1,final.getInt("pcmEdgesObserved"))
        val disturbed=action()
        trace.pause(id)
        PlanA401.completeShortAudioObservation(disturbed,lifecycle(),true,false,150)
        assertEquals("AUDIO_DISRUPTION_EVENT_OBSERVED",
            disturbed.getJSONObject("programmeAudioContinuity").getString("result"))
    }

    @Test fun uiWindowCannotChargeLateFramesOrAnOldFinishToAnotherEdit() {
        val old=CameraWindowTiming(100)
        old.start()
        val edit=CameraWindowTiming(300)
        edit.start()
        old.stop()
        assertSame(edit,CameraWindowTiming.active())
        fun frame(at:Long,duration:Long) = edit.record(at,duration,16,0,2,3,4,5,6)
        frame(299,900)
        frame(300,24)
        frame(300,25)
        frame(340,14)
        edit.stop()
        frame(380,50)
        assertNull(CameraWindowTiming.active())
        val report=edit.snapshot()
        assertEquals(2,report.getInt("frames"))
        assertEquals(24L,report.getLong("worstNs"))
        assertEquals(1,report.getInt("overDeadline"))
        assertEquals(3L,report.getLong("drawNs"))
        assertEquals(5L,report.getLong("commandNs"))
    }

    @Test fun rendererFenceMovesIntoGroup449BeforePlaybackClock() {
        // Build 26, run 1 step 18. 120 ms past the group-449 start.
        val lead = ArchiveCameraChange.switchFenceUs(2_585_796_000,1f,2_586_360_000)
        assertEquals(449L,lead/5_760_000L)
        assertEquals(2_586_420_000L,lead)
        assertFalse(ArchiveCameraChange.unread(2_586_240_000,2_586_360_000))
        assertTrue(ArchiveCameraChange.unread(2_588_160_000,2_586_360_000))
        assertEquals(2_586_146_000L, ArchiveCameraChange.switchFenceUs(2_585_796_000,1f,-1))
        assertFalse(ArchiveCameraChange.unread(48_000_000,47_940_000))
        assertTrue(ArchiveCameraChange.unread(48_000_000,47_939_999))
    }

    @Test fun inputPacingNeverHoldsAStalledOrResetCodec() {
        val p=ArchiveCameraReadAhead()
        p.begin(1_000_000,1_000_000,3500,true,1_600_000)
        assertFalse(p.deferInput())
        p.output(1_000_000)
        p.begin(1_020_000,1_020_000,3500,true,1_600_000)
        assertTrue(p.deferInput())
        assertTrue(p.deferInput())
        assertEquals(1L,p.deferredRenders)
        p.begin(1_040_000,1_090_000,3500,true,1_600_000)
        assertFalse(p.deferInput())
        p.output(1_090_000)
        p.begin(1_060_000,1_110_000,3500,true,1_120_000)
        assertFalse(p.deferInput())
        p.queued(1_360_000)
        assertTrue(p.deferInput())
        p.begin(1_060_000,1_120_000,3500,true,1_600_000)
        assertFalse(p.deferInput())
        p.begin(1_080_000,1_140_000,3500,false,1_600_000)
        assertFalse(p.deferInput())
        p.begin(1_100_000,1_150_000,1150,true,1_600_000)
        assertFalse(p.deferInput())
        p.reset()
        p.begin(1_110_000,1_151_000,3500,true,1_600_000)
        assertFalse(p.deferInput())
    }

    @Test fun partialUndoWithShrinkingReserveRevealsWithoutRenewingOtherSlots() {
        fun reveal(buffer:Long, heat:Int=0, verified:Boolean=true) =
            RetainedArchiveProjection.adaptiveRetention(1_000,7_000,buffer,1f,heat,4,3,
                listOf(2,3),listOf(3),verified)?.retireAtMs
        assertEquals(7_000L,reveal(18_000))
        assertEquals(3_000L,reveal(6_001))
        assertEquals(1_000L,reveal(3_000))
        assertEquals(1_000L,reveal(18_000,3))
        assertNull(reveal(3_000,verified=false))
    }

    private fun key(n:Int) = FiniteArchiveMetadataReuse.FragmentKey(
        "v$n",0,1,"init",n*5_760_000L,5_760_000L,0)

    @Test fun rewindKeepsActualProgrammeGroupsThroughDistantPromotedDownloads() {
        for ((position,rewind) in listOf(2_607_360_000L to 450, 95_999_000L to 14)) {
            var now=1L
            val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){now}
            val scope=owner.scope("agent","test","test")
            val ticket=scope.fragmentTicket()!!
            val current=(position/5_760_000L).toInt()
            scope.playbackPosition(position)
            fun store(n:Int,optional:Boolean=false) = scope.rememberReplayFragment(key(n),
                byteArrayOf(n.toByte()),60_000,4L,ticket,"wifi",optional,position,programme=true)
            for (i in rewind..current) assertTrue(store(i,i==rewind))
            for (i in current+1..current+12) store(i)
            assertTrue(scope.retainedBytes()<=4)
            assertNull(scope.fragment(key(rewind),4,"other"))
            assertArrayEquals(byteArrayOf(rewind.toByte()),scope.fragment(key(rewind),4,"wifi"))
            assertNotNull(scope.fragment(key(current),4,"wifi"))
            assertTrue(scope.sourceStats().contains("rewindHits=1"))
            now=60_002L
            assertNull(scope.fragment(key(rewind),4,"wifi"))
        }
    }

    @Test fun groups450And14SurviveRecordedBodySizesAndTierReduction() {
        for ((group, length) in listOf(450 to 3_984_898,14 to 4_114_930)) {
            val reuse=FiniteArchiveMetadataReuse(replaySnapshots=true){1L}
            val scope=reuse.scope("ua","test","test")
            val ticket=scope.fragmentTicket()!!
            val cursor=key(group+2).startUs+3_840_000L
            scope.playbackPosition(cursor)
            val bytes=ByteArray(length){group.toByte()}
            val small=16L*1024*1024
            for (offset in 0..10) {
                val accepted=scope.rememberReplayFragment(key(group+offset),bytes,60_000L,small*2,
                    ticket,"wifi",false,cursor,programme=true)
                if (offset<4) assertTrue(accepted)
                assertTrue(scope.retainedBytes()<=small*2)
            }
            assertNotNull(scope.fragment(key(group+2),small,"wifi"))
            assertArrayEquals(bytes,scope.fragment(key(group),small,"wifi"))
            assertTrue(scope.retainedBytes()<=small)
            reuse.clear()
        }
    }

    @Test fun sevenToOneAtRecordedPositionKeepsOnlyTheProgrammeAndCountsLateFeedback() {
        val ids=listOf(1033,1016,1009,1011,1005,1020,1039)
        val hidden=ids.drop(1).toSet()
        assertEquals(1033,RetainedArchiveProjection.survivingHost(1033,1033,ids,hidden))
        val deadline=RetainedArchiveProjection.adaptiveRetention(500, null, 50_605,1f,0,7,1,
            emptyList(),emptyList())!!.retireAtMs
        assertEquals(500L,RetainedArchiveProjection.retirementDeadline(500,deadline,1))
        val trace=SelectionPresentationTrace(4,1000010464L,1_000_000L,setOf("channel-1033"),null,
            inputReceipt=PlanA31InputReceipt(null,1_000_000L,"ANDROID_POINTER_DISPATCH"),
            selectionPositionMs=2_742_950L)
        trace.inputFrameCommitted(536_000_000L)
        val row=trace.report("IN_PROGRESS")
        assertEquals(535.0,row.getJSONObject("input").getDouble("handlerToFrameCommitMs"),0.001)
        assertEquals(2_742_950L,row.getLong("selectionPositionMs"))
        assertFalse(row.getBoolean("hasMovingRequestedEglEdge"))
    }

    @Test fun rewindPriorityCannotExceedCapsOrOutliveAuthority() {
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){10L}
        val scope=owner.scope("agent","test","test")
        scope.playbackPosition(key(10).startUs)
        for (i in 8..10) assertTrue(scope.rememberReplayFragment(key(i),byteArrayOf(1),500,
            3,scope.fragmentTicket()!!,"wifi",false,programme=true))
        assertNotNull(scope.fragment(key(10),1,"wifi"))
        assertEquals(1L,scope.retainedBytes())
        owner.clear()
        assertNull(scope.fragment(key(10),3,"wifi"))
    }
}
