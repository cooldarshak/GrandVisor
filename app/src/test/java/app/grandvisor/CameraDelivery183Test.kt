package app.grandvisor

import app.grandvisor.tiled.CameraRangeIndex
import app.grandvisor.tiled.FiniteArchiveMetadataReuse
import app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow
import java.nio.ByteBuffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CameraDelivery183Test {
    private fun prefix():ByteArray = ByteBuffer.allocate(92).apply {
        putInt(84).putInt(0x6d6f6f66)
        putInt(76).putInt(0x74726166)
        putInt(16).putInt(0x74666864).putInt(0x020000).putInt(1)
        putInt(52).putInt(0x7472756e).putInt(0x601).putInt(4).putInt(92)
        repeat(4) { putInt(100).putInt((it%2)*65536) }
        putInt(408).putInt(0x6d646174)
    }.array()

    @Test fun rangeProbeSelectsAnIndexedWindowAndRejectsTruncatedAndAmbiguousHeaders() {
        val p=prefix()
        fun read(data:ByteArray)=CameraRangeIndex.window(data,492,2000,4000)
        assertEquals(CameraRangeIndex.Window(292,200,2,4,4), read(p))
        for (i in 0 until p.size) assertNull(read(p.copyOf(i)))
        for ((offset,value) in listOf(0 to -1,8 to 8,24 to 0,40 to 0x605,44 to Int.MAX_VALUE,
            48 to 93,52 to Int.MAX_VALUE,56 to 65536,84 to 409)) {
            assertNull(read(ByteBuffer.wrap(prefix()).putInt(offset,value).array()))
        }
        assertNull(CameraRangeIndex.window(p,491,2000,4000))
        assertNull(CameraRangeIndex.window(p,492,3000,4000))
    }

    @Test fun routePriorityAndEntryChoiceKeepProgrammeFirst() {
        val now=PickerMediaWindow(1000,1000000,1920000)
        val next=PickerMediaWindow(2920,2920000,1920000)
        assertSame(now,CameraDemand.deliveryParent(2220,now,next))
        assertSame(next,CameraDemand.deliveryParent(2221,now,next))
        assertSame(now,CameraDemand.deliveryParent(2300,now,null))
        assertNull(CameraDemand.deliveryParent(2920,now,null))
        assertEquals(0,CameraDemand.deliverySlots(5999,false,0))
        assertEquals(0,CameraDemand.deliverySlots(10000,true,1))
        assertEquals(2,CameraDemand.deliverySlots(10000,false,0))
        assertEquals(setOf(0,9),CameraDemand.rollingPriority(10))
        assertTrue(CameraDemand.rollingPriority(4).isEmpty())
        assertEquals(listOf("tap","a","b","c"),CameraDemand.byDeadline(
            listOf("c","a","tap","b","a"),mapOf("a" to 1L,"b" to 1L,"c" to 3L)))
        assertTrue(RecoveryPictures.acceptSize(8 shl 20,96L shl 20))
        assertFalse(RecoveryPictures.acceptSize(8 shl 20,95L shl 20))
        assertFalse(RecoveryPictures.acceptSize((8 shl 20)+1,128L shl 20))
    }

    @Test fun fullTvRosterStillOnlyHasOneWorker() {
        val roster=(1..22).map { it.toString() }
        val sweep=CameraHeaderSweep()
        assertEquals(roster,roster.indices.map { i ->
            val at=i*2000L
            val ticket=sweep.next(at,roster,true,4,fullRoster=true).single()
            assertTrue(sweep.next(at+800,roster,true,4,fullRoster=true).isEmpty())
            sweep.finish(ticket,false,at)
            ticket.driver
        })
    }

    @Test fun queuedDispatchCannotResetCurrentCredentials() {
        val store=FiniteArchiveMetadataReuse(replaySnapshots=true){0L}
        store.scope("agent","old","role")
        val current=store.scope("agent","new","role")
        val ticket=requireNotNull(current.fragmentTicket())
        assertNull(store.activeScope("agent","old","role"))
        assertEquals(ticket,store.activeScope("agent","new","role")?.fragmentTicket())
        assertEquals(ticket,current.fragmentTicket())
    }

    @Test fun rotatingCoverageKeepsProgrammeAndMarksEvictedBodyAsRefetch() {
        val scope=FiniteArchiveMetadataReuse(replaySnapshots=true){0L}.scope("a","b","c")
        val ticket=requireNotNull(scope.fragmentTicket())
        val us=1_920_000L
        scope.playbackPosition(10*us)
        scope.noteCameraEdit()
        fun key(i:Int)=FiniteArchiveMetadataReuse.FragmentKey("f1/$i",0,-1,"init",i*us,us,0)
        fun put(i:Int,programme:Boolean)=scope.rememberReplayFragment(key(i),byteArrayOf(i.toByte()),
            60_000,2L,ticket,"net",false,programme=programme)
        assertTrue(put(10,true))
        assertTrue(put(12,false))
        assertEquals("UNSEEN_IN_EPOCH",scope.bodyHistory(key(14).body()))
        assertTrue(put(14,false))
        assertArrayEquals(byteArrayOf(10),scope.fragment(key(10),2,"net"))
        assertNull(scope.fragment(key(12),2,"net"))
        assertEquals("REFETCH",scope.bodyHistory(key(12).body()))
        assertArrayEquals(byteArrayOf(14),scope.fragment(key(14),2,"net"))
        assertNull(scope.fragment(key(14),2,"other"))
    }

    @Test fun selectedLaneAccountsForQueueAndControllerClocks() {
        val traceNs=900_000_000L
        val read=JSONObject().put("lane",1).put("role","VIDEO").put("requestId",1)
            .put("bodyHistory","UNSEEN_IN_EPOCH").put("completed",true).put("bytes",512)
            .put("beginNs",traceNs+20_000_000).put("requestOpenNs",traceNs+35_000_000)
            .put("upstreamInvocationNs",traceNs+50_000_000).put("firstBodyDeliveredNs",traceNs+460_000_000)
            .put("endNs",traceNs+700_000_000)
            .put("beforeUpstreamMs",30).put("upstreamToFirstByteMs",410)
        val timing=JSONObject().put("atIntent",JSONObject().put("visibleCount",1).put("incomingCount",1))
            .put("pickerActivation",JSONObject().put("choiceToApplyMs",110).put("applyToTraceMs",5))
            .put("reads",org.json.JSONArray().put(read))
        val event=JSONObject().put("switchTiming",timing).put("tapMonotonicNs",traceNs)
            .put("confirmedMovingRequestedAtlasEglMs",600)
            .put("outcome","MOVING_REQUESTED_ATLAS").put("hasMovingRequestedEglEdge",true)
            .put("eglMotionEvidence","MATCHED_ATLAS_MOTION")
        val manual=A7PhoneEvidence.summarize(event)
        assertEquals(135,manual.getInt("choiceToReadMs"))
        assertEquals(165,manual.getInt("choiceToNetworkMs"))
        assertEquals(575,manual.getInt("choiceToFirstByteMs"))
        assertEquals(715,manual.getInt("choiceToMotionMs"))
        assertEquals(140,manual.getInt("firstByteToMotionMs"))
        assertEquals(1,manual.getInt("transportReadId"))
        event.put("input",JSONObject().put("source","DIRECTOR_PIT_OPEN"))
            .put("a6",JSONObject().put("detectionToTraceMs",55))
        val director=A7PhoneEvidence.summarize(event)
        assertEquals(515,director.getInt("choiceToFirstByteMs"))
        assertEquals(655,director.getInt("choiceToMotionMs"))
        read.remove("requestOpenNs")
        assertFalse(A7PhoneEvidence.summarize(event).has("choiceToFirstByteMs"))
    }

    @Test fun remoteReceiptIsSeparateAndRefetchCannotPassColdTest() {
        val trial=CameraTrial(CameraTrial.Mode.OBSERVE,CameraOutput(CameraOutput.Route.GOOGLE,true,false,false),1)
        trial.receiverMotion(500)
        val frozen=trial.freeze()
        trial.receiverMotion(600)
        val remote=JSONObject(frozen.checkpoint().substringAfter("A7_EXPERIMENT "))
        assertEquals(500,remote.getInt("lastReceiverMs"))
        assertEquals(1,remote.getInt("receiverLayouts"))
        assertEquals(0,remote.getJSONArray("picks").length())
        val local=CameraTrial(CameraTrial.Mode.COLD,CameraOutput(CameraOutput.Route.PHONE,false,false,false),2)
        val evidence=JSONObject().put("category","FRESH_NETWORK").put("confirmedMs",680)
            .put("coldCamera",true).put("continuityObserved",true)
        val event=JSONObject().put("outcome","MOVING_REQUESTED_ATLAS").put("a7",evidence)
            .put("a6",JSONObject().put("controller","DIRECTOR").put("detectionToTraceMs",20))
        attachColdNetworkChain(event)
        for (history in listOf("REFETCH","UNSEEN_IN_EPOCH")) {
            evidence.put("bodyHistory",history)
            local.record(event,"44",0,true,true)
        }
        assertTrue(local.summary(),local.summary().contains("1/2 verified · 0 under 700 ms"))
    }
}
