package app.grandvisor.cast

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CastMotionReceiptTest {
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
