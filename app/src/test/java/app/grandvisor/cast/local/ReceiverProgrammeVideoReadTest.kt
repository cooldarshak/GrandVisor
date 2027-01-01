package app.grandvisor.cast.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiverProgrammeVideoReadTest {
    @Test fun videoRequestMustBelongToBothDrawSamples() {
        val peer = Any()
        val lanes = "4:0,7:1"
        val video = ReceiverVideoRead(7,90,2048)
        fun observe(window: ReceiverProgrammeWindow, n: Int, load: String, read: ReceiverVideoRead) =
            window.observe(peer,ReceiverDecoderReceipt(load,9,1,100L+n,1,n,0),100L+n,
                JSONObject().put("ptsUs",n*40_000L).put("decoderSerial",1).put("breaks",0)
                    .put("sourceRevision",1).put("frameGeneration",1).put("lanes",lanes)
                    .put("videoRead",read.json()))
        fun evidence(window: ReceiverProgrammeWindow) = window.sceneVideoRead(peer,"candidate",9,102,lanes)

        val matching = ReceiverProgrammeWindow()
        observe(matching,1,"candidate",video)
        observe(matching,2,"candidate",video)
        assertEquals(video,evidence(matching))

        val nextRead = ReceiverProgrammeWindow()
        observe(nextRead,1,"candidate",video)
        observe(nextRead,2,"candidate",video.copy(requestId=8))
        assertNull(evidence(nextRead))

        val wrongLoad = ReceiverProgrammeWindow()
        observe(wrongLoad,1,"previous",video)
        observe(wrongLoad,2,"candidate",video)
        assertNull(evidence(wrongLoad))

        val futureRead = ReceiverProgrammeWindow()
        observe(futureRead,1,"candidate",video.copy(completedMs=102))
        observe(futureRead,2,"candidate",video.copy(completedMs=102))
        assertNull(evidence(futureRead))
    }
}
