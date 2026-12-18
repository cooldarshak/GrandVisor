package app.grandvisor.cast
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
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
}
