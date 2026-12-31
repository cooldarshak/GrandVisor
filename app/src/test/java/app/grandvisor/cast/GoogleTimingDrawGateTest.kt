package app.grandvisor.cast
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.async
class GoogleTimingDrawGateTest{
    private fun ack(seq:Any=1L,epoch:Any=0L)=JSONObject().put("playbackId","load").put("version",1)
        .put("epoch",epoch).put("sequence",seq).put("geometry","g1").put("tableId",2).put("rows",22).put("cars",22).put("mapDrawn",true).put("towerDrawn",true)
    @Test fun onlyActuallyOfferedFrameCanConfirm(){
        val g=GoogleTimingDrawGate()
        assertFalse(g.accept(ack(),"load",0,true,true))
        g.issue("load",0,1,7,true,true,"g1",2)
        assertFalse(g.accept(ack(2),"load",0,true,true))
        assertFalse(g.accept(ack("1"),"load",0,true,true))
        assertFalse(g.accept(ack(1.5),"load",0,true,true))
        assertFalse(g.accept(ack(),"load",0,false,true))
        assertFalse(g.accept(ack().put("tableId",3),"load",0,true,true))
        assertFalse(g.accept(ack().put("geometry","g2"),"load",0,true,true))
        assertTrue(g.accept(ack(),"load",0,true,true))
        assertFalse(g.accept(ack(),"load",0,true,true))
    }
    @Test fun retirementAndSeekRejectOldAcknowledgements(){
        val g=GoogleTimingDrawGate()
        g.issue("load",0,1,7,true,true,"g1",2);g.retire(7)
        assertFalse(g.accept(ack(),"load",0,true,true))
        g.issue("load",0,2,8,true,true,"g1",2);g.clear()
        g.issue("load",1,3,9,true,true,"g1",2)
        assertFalse(g.accept(ack(2),"load",1,true,true))
        assertTrue(g.accept(ack(3,1),"load",1,true,true))
    }

    @Test fun failedFinalCallbackCannotCreditEarlyDraw() {
        val g = GoogleTimingDrawGate()
        g.issue("load",0,1,7,true,true,"g1",2)
        assertTrue(g.accept(ack(),"load",0,true,true))
        assertFalse(g.confirmed)
        g.retire(7)
        g.sent(7)
        assertFalse(g.confirmed)
        g.issue("load",0,2,8,true,true,"g1",2)
        g.sent(8)
        assertFalse(g.confirmed)
        assertTrue(g.accept(ack(2),"load",0,true,true))
        assertTrue(g.confirmed)
        g.clear()
        assertFalse(g.confirmed)
        g.issue("load",1,3,9,true,true,"g1",2)
        assertTrue(g.accept(ack(3,1),"load",1,true,true))
        g.sent(9)
        assertTrue(g.confirmed)
    }

    @Test fun capabilitiesAreScopedToOneProbe() = kotlinx.coroutines.runBlocking {
        val n = GoogleTimingNegotiation()
        fun reply() = n.probe().put("type","timingCapabilities").put("tower",true)
            .put("drawIdentity",true).put("clockProbe",true).put("modes",org.json.JSONArray().put("OFF"))
        val first = reply()
        val waiter = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { n.awaitCapabilities() }
        val next = reply()
        assertFalse(waiter.await())
        assertFalse(n.accept(first))
        assertTrue(n.accept(next))
        assertTrue(n.awaitCapabilities())
        assertNull(n.archiveOnboardsDescriptor(setOf(1)))
        assertNull(n.retainedArchiveDescriptor(setOf(0)))
        assertFalse(n.accept(next))
        val mixed = reply().put("archiveOnboards540",true).put("retainedArchiveLayout",true)
        assertTrue(n.accept(mixed))
        val descriptor = requireNotNull(n.archiveOnboardsDescriptor(setOf(3,1)))
        assertEquals(mixed.getString("nonce"),descriptor.getString("nonce"))
        assertEquals("[1,3]",descriptor.getJSONArray("sources").toString())
        assertEquals(mixed.getString("nonce"),n.retainedArchiveDescriptor(setOf(0,2))?.getString("nonce"))
        assertNull(n.retainedArchiveDescriptor(emptySet()))
        n.reset()
        assertNull(n.archiveOnboardsDescriptor(setOf(1,3)))
        assertNull(n.retainedArchiveDescriptor(setOf(0)))
    }
}
