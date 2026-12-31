package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test
class ArchiveStartupTimelineTest {
    @Test fun stageDeltasUseOnlyFirstExactOwnerAndNeverClaimPhysicalPicture(){
        val t=ArchiveStartupTimeline(100)
        t.record(0,"DECODER_FIRST_FRAME",110) // no startup owner
        t.begin(4,120)
        t.record(4,"PROGRESSIVE_PREFIX_READY",220)
        t.record(3,"DECODER_FIRST_FRAME",240)
        t.record(4,"MEDIA3_PREPARE_DISPATCHED",250)
        t.record(4,"MEDIA3_FIRST_FRAGMENT_READ",270)
        t.record(4,"MEDIA3_FIRST_FRAGMENT_READ",400)
        t.record(4,"MEDIA3_FIRST_VIDEO_FRAME_RELEASE_REQUEST",300)
        t.record(4,"DECODER_FIRST_FRAME",330)
        val s=t.snapshot(4)
        assertEquals(100L,s["prepareToRequiredMediaReadyMs"])
        assertEquals(30L,s["availabilityToPrepareDispatchMs"])
        assertEquals(20L,s["prepareDispatchToFirstReadMs"])
        assertEquals(30L,s["firstReadToCodecReleaseRequestMs"])
        assertEquals(80L,s["prepareDispatchToRenderedCallbackMs"])
        assertEquals("UNVERIFIED",s["physicalPresentation"])
        assertEquals(true,s["epochCurrent"])
        t.begin(5,400)
        t.record(5,"DECODER_FIRST_FRAME",500)
        assertEquals(false,t.snapshot(5)["epochCurrent"])
        assertNull(t.snapshot(5)["prepareDispatchToRenderedCallbackMs"])
    }
    @Test fun placeholderTimelineCannotMasqueradeAsPreparedChildTimeline() {
        val t=ArchiveStartupTimeline(100)
        t.begin(0,110)
        t.record(0,"MEDIA3_MERGED_TIMELINE_CALLBACK",119)
        t.record(0,"MEDIA3_PREPARE_DISPATCHED",120)
        assertNull(t.snapshot(0)["prepareDispatchToRealTimelineMs"])
        t.record(0,"MEDIA3_REAL_MERGED_TIMELINE_CALLBACK",500)
        t.record(0,"MEDIA3_INIT_OPEN",590)
        t.record(0,"MEDIA3_FIRST_FRAGMENT_READ",600)
        assertEquals(380L,t.snapshot(0)["prepareDispatchToRealTimelineMs"])
        assertEquals(470L,t.snapshot(0)["prepareDispatchToInitOpenMs"])
        assertEquals(90L,t.snapshot(0)["realTimelineCallbackToInitOpenMs"])
        assertEquals(10L,t.snapshot(0)["initOpenToFirstReadMs"])
        assertEquals(100L,t.snapshot(0)["realTimelineToFirstReadMs"])
    }
    @Test fun missingAndReorderedCallbacksRemainUnknown(){
        val t=ArchiveStartupTimeline(100)
        t.begin(0,120)
        t.record(0,"COMPLETE_PARENT_READY",200)
        t.record(0,"MEDIA3_FIRST_FRAGMENT_READ",210)
        t.record(0,"MEDIA3_PREPARE_DISPATCHED",230)
        t.record(0,"DECODER_FIRST_FRAME",119)
        val s=t.snapshot(0)
        assertEquals(80L,s["prepareToRequiredMediaReadyMs"])
        assertNull(s["prepareDispatchToFirstReadMs"])
        assertNull(s["prepareDispatchToRenderedCallbackMs"])
        assertEquals("UNVERIFIED",s["physicalPresentation"])
    }
}
