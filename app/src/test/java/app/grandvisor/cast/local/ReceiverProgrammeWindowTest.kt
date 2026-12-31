package app.grandvisor.cast.local

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReceiverProgrammeWindowTest {
    private val owner = Any()
    private val start = ReceiverDecoderReceipt("load", 5L, 1, 500L, 1, 200, 0)
    private val next = start.copy(receiverElapsedMs = 540L, renderedVideoBuffers = 202)
    private fun sample(pts: Long) = JSONObject().put("ptsUs",pts).put("decoderSerial",7)
        .put("breaks",0).put("audible",true).put("dropsAudio",0).put("sinkErrors",0).put("trackEvents",0)

    private fun primed() = ReceiverProgrammeWindow().also {
        assertNull(it.observe(owner,start,1000L,sample(200_000L)))
        assertFalse(it.current(owner,"load",5L,1000L,false))
    }

    @Test fun shortIntervalsStillNeedIncreasingInstalledPtsAndOneDecoderOwner() {
        for (packet in listOf(null,sample(200_000L),sample(199_999L),sample(1_700_001L),
            sample(240_000L).put("decoderSerial",8), sample(240_000L).put("breaks",1),
            sample(240_000L).put("ptsUs","240000"))) {
            val window = primed()
            assertNull(window.observe(owner,next,1040L,packet))
            assertFalse(window.current(owner,"load",5L,1040L,false))
        }
        for (receipt in listOf(next.copy(generation=2),next.copy(loadId="other"),next.copy(clockEpoch=6),
            next.copy(renderedVideoBuffers=200),next.copy(droppedVideoBuffers=1),
            next.copy(activeVideoDecoders=2),next.copy(receiverElapsedMs=500L)))
            assertNull(primed().observe(owner,receipt,1040L,sample(240_000L)))
        assertNull(primed().observe(Any(),next,1040L,sample(240_000L)))
        assertNull(primed().observe(owner,next,2501L,sample(240_000L)))
    }

    @Test fun muteAndAudioFaultsNeverProveHealthOrSuppressRealMotion() {
        for (packet in listOf(sample(240_000L).put("audible",false), sample(240_000L).put("dropsAudio",1),
            sample(240_000L).put("sinkErrors",1), sample(240_000L).put("trackEvents",JSONObject.NULL))) {
            val window = primed()
            assertEquals(1000L,window.observe(owner,next,1040L,packet))
            assertTrue(window.current(owner,"load",5L,1040L,false))
            assertFalse(window.current(owner,"load",5L,1040L,true))
        }
    }

    @Test fun archiveDrawsProveTheLaneWithoutGrantingProgrammeAudioAuthority() {
        val window = ReceiverProgrammeWindow()
        fun draw(pts: Long) = sample(pts).put("audible",false).put("dropsAudio",-1)
            .put("sinkErrors",-1).put("trackEvents",-1).put("sourceRevision",6)
            .put("frameGeneration",4).put("lanes","1:0,2:1")
        assertNull(window.observe(owner,start,1000L,draw(200_000L)))
        assertNull(window.sceneStart(owner,"load",5L,1000L,"1:0,2:1"))
        assertEquals(1000L,window.observe(owner,next,1040L,draw(240_000L)))
        assertTrue(window.current(owner,"load",5L,1040L,requireAudio = false))
        assertTrue(window.containsLane(2,1))
        assertEquals(1000L,window.sceneStart(owner,"load",5L,1040L,"1:0,2:1"))
        assertNull(window.sceneStart(owner,"load",5L,1040L,"1:0,2:2"))
        assertNull(window.sceneStart(owner,"other",5L,1040L,"1:0,2:1"))
        assertNull(window.sceneStart(owner,"load",6L,1040L,"1:0,2:1"))
        assertNull(window.sceneStart(Any(),"load",5L,1040L,"1:0,2:1"))
        assertNull(window.sceneStart(owner,"load",5L,2541L,"1:0,2:1"))
        assertFalse(window.current(owner,"load",5L,1040L,requireAudio = true))
    }

    @Test fun coldDirectorProofNeedsTwoSamplesOfTheExactSubmittedMapping() {
        fun mapped(pts: Long) = sample(pts).put("sourceRevision",6).put("frameGeneration",4)
            .put("lanes","1:0,2:1")
        for (reply in listOf(sample(240_000L),mapped(240_000L).put("sourceRevision",7),
            mapped(240_000L).put("frameGeneration",5),mapped(240_000L).put("lanes","1:1,2:0"),
            mapped(240_000L).put("sourceRevision","6"))) {
            val window = ReceiverProgrammeWindow()
            window.observe(owner,start,1000L,mapped(200_000L))
            assertEquals(1000L,window.observe(owner,next,1040L,reply))
            assertFalse(window.matchesScene("1:0,2:1"))
            assertFalse(window.matchesScene("1:1,2:0"))
        }
        val window = ReceiverProgrammeWindow()
        window.observe(owner,start,1000L,mapped(200_000L))
        window.observe(owner,next,1040L,mapped(240_000L))
        assertTrue(window.matchesScene("1:0,2:1"))
        assertFalse(window.matchesScene("1:1,2:0"))
        assertTrue(window.containsLane(1,0))
        assertTrue(window.containsLane(2,1))
        assertFalse(window.containsLane(12,1))
        assertFalse(window.containsLane(2,10))
        window.reset()
        assertFalse(window.matchesScene("1:0,2:1"))
    }

    @Test fun ambiguousWindowReceiptsCannotAttributeCamerasOrEraseProgrammeHealth() {
        for (lanes in listOf("1:0,1:1", "2:1,1:0", "1:0,2:24", "1:0,2:01", "1:0,",
            (0..24).joinToString(",") { "$it:0" })) {
            val window = ReceiverProgrammeWindow()
            fun draw(pts: Long) = sample(pts).put("sourceRevision",6)
                .put("frameGeneration",4).put("lanes",lanes)
            window.observe(owner,start,1000L,draw(200_000L))
            assertEquals(1000L,window.observe(owner,next,1040L,draw(240_000L)))
            assertTrue(window.current(owner,"load",5L,1040L,requireAudio = true))
            assertFalse(window.containsLane(1,0))
            assertNull(window.sceneStart(owner,"load",5L,1040L,lanes))
        }
    }

    @Test fun evidenceExpiresOnMissingSamplesSeekOwnerChangeOrStaleness() {
        val window = primed()
        assertEquals(1000L,window.observe(owner,next,1040L,sample(240_000L)))
        assertTrue(window.current(owner,"load",5L,2540L,true))
        assertFalse(window.current(owner,"load",5L,2541L,false))
        assertFalse(window.current(owner,"load",6L,1040L,false))
        assertFalse(window.current(Any(),"load",5L,1040L,false))
        assertFalse(window.current(owner,"other",5L,1040L,false))
        window.reset()
        assertFalse(window.current(owner,"load",5L,1040L,false))
        assertNull(window.observe(owner,start,1100L,sample(200_000L)))
        assertNull(window.observe(owner,next,1140L,null))
        assertNull(window.observe(owner,next.copy(receiverElapsedMs=580L,renderedVideoBuffers=204),
            1180L,sample(280_000L)))
    }
}
