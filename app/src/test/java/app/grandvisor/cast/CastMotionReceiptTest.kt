package app.grandvisor.cast

import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoSourceRect
import app.grandvisor.scene.VideoWindow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CastMotionReceiptTest {
    @Test fun bakedCoverageRefreshPreservesRecentProofAndRejectsLateOrSupersededDraws() {
        val gate = CastMotionReceipt()
        val owner = Any()
        val origin = 1_700_000_000_000L
        val labels = mapOf(2 to "camera-a")
        fun window(offset: Long, revision: Long = 3L): CastMotionReceipt.BakedWindow {
            val start = origin + offset
            val frames = BakedSourceFrames(revision,listOf(
                BakedSourceFrames.Sample(start * 1_000L,10_000L,labels),
                BakedSourceFrames.Sample((start + 40L) * 1_000L,50_000L,labels)))
            return CastMotionReceipt.BakedWindow("baked",start,start + 2_000L,frames)
        }
        fun packet(revision: Long, at: Long) = JSONObject().put("playbackId","load")
            .put("layoutRevision",revision).put("visibleWindows",1L).put("bakedClockId","baked")
            .put("firstPtsUs",0L).put("nextPtsUs",40_000L)
            .put("firstUtcUs",at * 1_000L).put("nextUtcUs",(at + 40L) * 1_000L)

        gate.request(owner,"load",1L,1,100L,coverageEpoch = 2L,baked = window(0L))
        assertFalse(gate.requestBakedRefresh(owner,"load",2L,2L,300L,origin,window(0L),false))
        assertEquals(200L,gate.receive(owner,"load",packet(1L,origin),300L))
        assertTrue(gate.requestBakedRefresh(owner,"load",3L,2L,1_000L,origin + 2_000L,window(2_000L),false))
        assertEquals(labels,gate.recentBakedSources(owner,"load",2L,3L,1_500L))
        assertFalse(gate.requestBakedRefresh(owner,"load",4L,2L,1_500L,origin + 2_100L,window(2_000L),false))
        assertEquals(3L, gate.retryRevision(owner, "load", 2_250L))
        assertNull(gate.retryRevision(owner, "load", 2_251L))
        assertNull(gate.receive(Any(), "load", packet(3L, origin + 2_000L), 2_251L))
        assertNull(gate.receive(owner, "load", packet(1L, origin), 2_251L))
        assertTrue(gate.cancelPending(3L))
        assertTrue(gate.requestBakedRefresh(owner, "load", 4L, 2L, 2_251L, origin + 2_000L, window(2_000L), false))
        assertNull(gate.receive(owner, "load", packet(4L, origin + 2_000L), 3_502L))
        assertNull(gate.recentBakedSources(owner,"load",2L,3L,2_251L))
        assertTrue(gate.requestBakedRefresh(owner,"load",5L,2L,3_502L,origin + 4_000L,window(4_000L),false))
        assertNull(gate.receive(owner,"load",packet(3L,origin + 2_000L),3_551L))
        assertEquals(99L,gate.receive(owner,"load",packet(5L,origin + 4_000L),3_601L))
        assertEquals(labels,gate.recentBakedSources(owner,"load",2L,3L,3_601L))
        assertTrue(gate.requestBakedRefresh(owner,"load",6L,2L,4_252L,origin + 6_000L,window(6_000L,4L),false))
        assertNull(gate.recentBakedSources(owner,"load",2L,3L,4_261L))
    }

    @Test fun publishedBakedMotionUsesTheReceiverPositionAndTheInstalledSourceRevision() {
        val history = BakedPublishedMotion()
        val origin = 1_700_000_000_000L
        for (group in 0L..32L) {
            val start = origin + group * 2_000L
            history.record(CastMotionReceipt.BakedWindow("baked",start,start + 2_000L,
                BakedSourceFrames(3L,emptyList())))
        }
        val playhead = origin + 7_000L
        assertEquals(playhead - 200L,history.near(playhead,3L)?.targetUtcMs)
        assertEquals(origin + 8_000L,history.near(origin + 7_900L,3L)?.targetUtcMs)
        assertNull(history.near(playhead,4L))
        assertNull(history.near(origin,3L))
        assertNull(history.near(origin + 66_000L,3L))
        history.clear()
        assertNull(history.near(playhead,3L))
    }

    @Test fun pairedBakedSurfaceUsesTheSenderTransportClockAndRequiresOneDecoder() {
        val owner = Any()
        val gate = CastMotionReceipt()
        val start = 1_700_000_000_000L
        val utc = start * 1_000L
        val sources = mapOf(1 to "programme", 2 to "driver-a")
        val frames = BakedSourceFrames(17L, listOf(
            BakedSourceFrames.Sample(utc, 1_000_000L, sources),
            BakedSourceFrames.Sample(utc + 40_000L, 1_040_000L, sources)))
        val window = CastMotionReceipt.BakedWindow("producer", start, start + 100L, frames, utc - 1_000_000L)
        gate.request(owner, "load", 1L, 1, 100L, coverageEpoch = 2L,
            baked = window, surfaceSubmission = true)
        val reply = JSONObject().put("action", "draw").put("playbackId", "load")
            .put("layoutRevision", 1L).put("visibleWindows", 1).put("videoDecoders", 1)
            .put("bakedClockId", "producer").put("firstPtsUs", 1_000_000L).put("nextPtsUs", 1_040_000L)
            .put("firstUtcUs", utc - 100_000L).put("nextUtcUs", utc + 300_000L)
        assertNull(gate.receive(owner, "load", reply, 120L))
        reply.put("action", "bakedSurfaceMoving").put("videoDecoders", 2)
        assertNull(gate.receive(owner, "load", reply, 121L))
        reply.put("videoDecoders", 1).put("firstPtsUs", 999_999L)
        assertNull(gate.receive(owner, "load", reply, 122L))
        assertEquals(23L, gate.receive(owner, "load", reply.put("firstPtsUs", 1_000_000L), 123L))
        assertEquals(sources, gate.recentBakedSources(owner, "load", 2L, 17L, 123L))
    }

    @Test fun bakedAttributionNeedsExactPublishedDrawsAndAdvancingSourceUnderTheSameOwner() {
        val owner = Any()
        val gate = CastMotionReceipt()
        val start = 1_700_000_000_000L
        val utc = start * 1000L
        val sample = BakedSourceFrames.Sample(utc + 2_000L,12_000L,mapOf(1 to "programme",2 to "driver-a"))
        val later = BakedSourceFrames.Sample(utc + 42_000L,52_000L,mapOf(1 to "programme",2 to "driver-a"))
        val reply = JSONObject().put("playbackId","load").put("layoutRevision",1)
            .put("visibleWindows",1).put("firstPtsUs",0L).put("nextPtsUs",40_000L)
            .put("bakedClockId","producer").put("firstUtcUs",sample.utcUs + 900L).put("nextUtcUs",later.utcUs)
        fun windows(vararg frames: BakedSourceFrames.Sample) = CastMotionReceipt.BakedWindow(
            "producer",start,start + 100L,BakedSourceFrames(17L,frames.toList()))

        gate.request(owner,"load",1L,1,100L,coverageEpoch = 2L,baked = windows(sample,later))
        assertEquals(20L,gate.receive(owner,"load",reply,120L))
        assertEquals(later.windows,gate.recentBakedSources(owner,"load",2L,17L,120L))
        assertNull(gate.recentBakedSources(Any(),"load",2L,17L,120L))
        assertNull(gate.recentBakedSources(owner,"another",2L,17L,120L))
        assertNull(gate.recentBakedSources(owner,"load",3L,17L,120L))
        assertNull(gate.recentBakedSources(owner,"load",2L,18L,120L))
        assertNull(gate.recentBakedSources(owner,"load",2L,17L,1_601L))
        assertNull(gate.recentSources(owner,"load",2L,120L))
        assertNull(gate.consumeEvidence(1L))
        gate.request(owner,"load",2L,1,200L,coverageEpoch = 2L,baked = windows(sample,later))
        reply.put("layoutRevision",2L).put("receiverFirstNs",2_800_000_000L).put("receiverMotionNs",2_840_000_000L)
        assertEquals(3_000L,gate.receive(owner,"load",reply,3_200L))
        assertEquals(later.windows,gate.recentBakedSources(owner,"load",2L,17L,3_200L))
        assertNull(gate.recentBakedSources(owner,"load",2L,18L,3_200L))
        assertNull(gate.recentBakedSources(owner,"load",2L,17L,4_541L))

        val changed = later.copy(windows = mapOf(1 to "programme",2 to "driver-b"))
        val replacement = BakedSourceFrames(18L,listOf(sample.copy(windows = changed.windows),changed))
        gate.request(owner,"load",3L,1,4_600L,coverageEpoch = 2L,baked = windows(sample,later).copy(frames = replacement))
        assertNull(gate.receive(owner,"load",reply,4_610L))
        reply.put("layoutRevision",3L).put("receiverFirstNs",3_000_000L).put("receiverMotionNs",8_000_000L)
        assertEquals(12L,gate.receive(owner,"load",reply,4_612L))
        assertNull(gate.recentBakedSources(owner,"load",2L,17L,4_612L))
        assertEquals(changed.windows,gate.recentBakedSources(owner,"load",2L,18L,4_612L))

        assertEquals(mapOf(1 to "programme"),windows(sample,changed).frames!!.provenWindows(sample.utcUs,later.utcUs))
        assertNull(windows(sample,later.copy(sourcePtsUs = sample.sourcePtsUs)).frames!!.provenWindows(sample.utcUs,later.utcUs))
        assertNull(windows(sample,later.copy(sourcePtsUs = null)).frames!!.provenWindows(sample.utcUs,later.utcUs))
        assertNull(windows(sample,sample.copy(utcUs = sample.utcUs + 500L),later)
            .frames!!.provenWindows(sample.utcUs,later.utcUs))
        assertNull(windows(sample,later).frames!!.provenWindows(sample.utcUs + 1_001L,later.utcUs))
    }

    @Test fun bakedReceiptRequiresTwoDrawsInsideTheSamePublishedWindow() {
        val owner = Any()
        val gate = CastMotionReceipt()
        val window = CastMotionReceipt.BakedWindow("producer",1_700_000_000_000L,1_700_000_000_100L)
        val first = window.targetUtcMs * 1_000L
        val end = window.endUtcMs * 1_000L
        val reply = JSONObject().put("playbackId","load").put("layoutRevision",1)
            .put("visibleWindows",1).put("firstPtsUs",0L).put("nextPtsUs",40_000L)
        gate.request(owner,"load",1,1,100L,baked = window)
        assertNull(gate.receive(owner,"load",reply,120L))
        reply.put("firstUtcUs",first).put("nextUtcUs",end).put("bakedClockId",window.clockId)
        assertNull(gate.receive(owner,"load",reply,121L))
        reply.put("firstUtcUs",first-1).put("nextUtcUs",end-1)
        assertNull(gate.receive(owner,"load",reply,122L))
        reply.put("firstUtcUs",first).put("nextUtcUs",first+40_000L).put("bakedClockId","stale")
        assertNull(gate.receive(owner,"load",reply,123L))
        assertEquals(24L,gate.receive(owner,"load",reply.put("bakedClockId",window.clockId),124L))
        assertNull(gate.recentSources(owner,"load",0L,124L))
        assertNull(gate.consumeEvidence(1L))
    }

    @Test fun refreshingIdenticalSceneKeepsOnlyTheUnexpiredEvidence() {
        val scene = VideoScene(1280f,720f,2560,720,2,
            listOf(VideoWindow(10,1,0f,0f,1280f,720f,0f)))
        val gate = CastMotionReceipt()
        val owner = Any()
        val lanes = motionLanes(scene)
        val reply = MotionAtlas(scene).addTo(JSONObject().put("playbackId","load").put("layoutRevision",1)
            .put("visibleWindows",1).put("lanes",lanes).put("firstPtsUs",0).put("nextPtsUs",20000))
        gate.request(owner,"load",1,1,100L,lanes,scene,8L)
        assertEquals(20L,gate.receive(owner,"load",reply,120L))
        gate.request(owner,"load",2,1,1100L,lanes,scene,8L)
        assertEquals(mapOf(10 to 1),gate.recentSources(owner,"load",8L,1600L))
        assertNull(gate.receive(owner,"load",reply,1601L))
        assertNull(gate.recentSources(owner,"load",8L,1601L))
        assertEquals(502L,gate.receive(owner,"load",reply.put("layoutRevision",2),1602L))
        assertEquals(mapOf(10 to 1),gate.recentSources(owner,"load",8L,1603L))
        val moved = scene.copy(windows = scene.windows.map { it.copy(x = 32f, width = 1248f) })
        gate.request(owner,"load",3,1,1604L,lanes,moved,8L)
        assertNull(gate.recentSources(owner,"load",8L,1604L))
        assertEquals(16L,gate.receive(owner,"load",reply.put("layoutRevision",3),1620L))
        gate.request(owner,"load",4,1,1621L,lanes,moved,9L)
        assertNull(gate.recentSources(owner,"load",8L,1621L))
        assertNull(gate.recentSources(owner,"load",9L,1621L))
    }

    @Test fun motionRequiresExactSampledAtlasEvenWhenSourceSizesAndLaneNumbersMatch() {
        val scene = VideoScene(1280f,720f,2560,720,2,
            listOf(VideoWindow(10,1,0f,0f,1280f,720f,0f)))
        val gate = CastMotionReceipt()
        val owner = Any()
        gate.request(owner,"load",6,1,100L,motionLanes(scene),sourceScene = scene,coverageEpoch = 8L)
        assertNull(gate.recentSources(owner,"load",8L,101L))
        val reply = JSONObject().put("playbackId","load").put("layoutRevision",6)
            .put("visibleWindows",1).put("lanes","10:1").put("firstPtsUs",0).put("nextPtsUs",20000)
        assertNull(gate.receive(owner,"load",reply,101L))
        val swapped = scene.copy(sourceRects = listOf(VideoSourceRect(1280,0,1280,720),
            VideoSourceRect(0,0,1280,720)))
        assertNull(gate.receive(owner,"load",MotionAtlas(swapped).addTo(reply),102L))
        MotionAtlas(scene).addTo(reply)
        assertNull(gate.receive(owner,"load",reply.put("atlasHeight",736),103L))
        reply.put("atlasHeight",720).getJSONArray("sampledRects").getJSONArray(1).put(0,"1280")
        assertNull(gate.receive(owner,"load",reply,104L))
        MotionAtlas(scene).addTo(reply).getJSONArray("sampledRects").put(JSONObject.NULL)
        assertNull(gate.receive(owner,"load",reply,105L))
        assertEquals(6L,gate.receive(owner,"load",MotionAtlas(scene).addTo(reply),106L))
        assertNull(gate.receive(owner,"load",reply,107L))
        assertNull(gate.consumeEvidence(5))
        reply.put("lanes","bad")
        assertEquals("10:1",gate.consumeEvidence(6)?.getString("lanes"))
        assertNull(gate.consumeEvidence(6))
        assertEquals(mapOf(10 to 1),gate.recentSources(owner,"load",8L,1600L))
        assertNull(gate.recentSources(owner,"load",8L,1601L))
        assertNull(gate.recentSources(Any(),"load",8L,110L))
        assertNull(gate.recentSources(owner,"load",9L,110L))
        assertNull(gate.recentSources(owner,"another",8L,110L))
        gate.request(owner,"load",7,1,111L)
        assertNull(gate.recentSources(owner,"load",8L,111L))
        assertEquals(1L,gate.receive(owner,"load",reply.put("layoutRevision",7),112L))
        assertNull(gate.recentSources(owner,"load",8L,112L))
    }

    @Test fun sameCountWithWrongLaneMappingCannotProveMotion() {
        val gate=CastMotionReceipt()
        val owner=Any()
        val reply=JSONObject().put("playbackId","load").put("layoutRevision",5)
            .put("visibleWindows",2).put("firstPtsUs",100L).put("nextPtsUs",20100L)
        gate.request(owner,"load",5,2,100,"1:0,2:1")
        assertNull(gate.receive(owner,"load",reply,125))
        assertNull(gate.receive(owner,"load",reply.put("lanes","1:1,2:0"),126))
        assertEquals(27L,gate.receive(owner,"load",reply.put("lanes","1:0,2:1"),127))
    }
    @Test fun revisionLoadConnectionAndAdvancingVideoAreAllRequired() {
        val gate = CastMotionReceipt()
        val owner = Any()
        val reply = JSONObject().put("playbackId","load").put("layoutRevision",4)
            .put("visibleWindows",3).put("firstPtsUs",100L).put("nextPtsUs",100L)
        gate.request(owner,"load",4L,3,100L)
        assertNull(gate.receive(owner,"load",reply,125))
        reply.put("nextPtsUs",20_100L)
        assertNull(gate.receive(Any(),"load",reply,125))
        assertNull(gate.receive(owner,"other",reply,125))
        gate.request(owner,"load",5L,3,125L)
        assertNull(gate.receive(owner,"load",reply,145))
        assertNull(gate.receive(owner,"load",reply.put("layoutRevision","5"),146))
        assertEquals(25L,gate.receive(owner,"load",reply.put("layoutRevision",5),150))
        assertNull(gate.receive(owner,"load",reply,151))
        gate.request(owner,"load",5L,3,125L)
        assertNull(gate.receive(owner,"load",reply,16_000))
        gate.cancel()
        assertNull(gate.receive(owner,"load",reply,155))
    }

    @Test fun retransmitCannotRefreshTheStartReplaceANewerEditOrReopenConsumption() {
        val gate=CastMotionReceipt()
        val owner=Any()
        val reply=JSONObject().put("playbackId","load").put("layoutRevision",5)
            .put("visibleWindows",2).put("firstPtsUs",100L).put("nextPtsUs",20100L)
        gate.request(owner,"load",5,2,100)
        gate.request(owner,"load",5,2,700)
        gate.request(Any(),"retired",4,1,750)
        assertEquals(701L,gate.receive(owner,"load",reply,801))
        gate.request(owner,"load",5,2,805)
        assertNull(gate.receive(owner,"load",reply,806))
        gate.request(owner,"load",6,2,900)
        gate.cancel()
        gate.request(owner,"load",6,2,901)
        assertNull(gate.receive(owner,"load",reply.put("layoutRevision",6),902))
        gate.request(owner,"load",7,2,1000)
        assertNull(gate.receive(owner,"load",reply.put("layoutRevision",7),16001))
        gate.request(owner,"load",7,2,16002)
        assertNull(gate.receive(owner,"load",reply,16003))
    }

    @Test fun receiverDurationsDoNotAssumeSharedClocks() {
        val body=JSONObject().put("receiverFirstNs",90_000_000L).put("receiverMotionNs",120_000_000L)
        assertEquals(30_000_000L,ReceiverSpan.parse(body,150)?.residualNs)
        assertNull(ReceiverSpan.parse(body,100))
        assertNull(ReceiverSpan.parse(body.put("receiverFirstNs",125_000_000),150))
        assertNull(ReceiverSpan.parse(body.put("receiverFirstNs","5"),150))
        assertNull(ReceiverSpan.parse(JSONObject(),150))
    }
}
