package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class OvertakeReceiverPresentationTest {
    private fun event(t:Long,driver:String="1",kind:OvertakeKind=OvertakeKind.PREDICTION)=
        OvertakeEvent(kind,driver,"44",t,gap=200,fromRank=4,toRank=3)
    @Test fun futureEventWithoutNewPacket(){
        val p=OvertakeReceiverPresentation(3)
        val e=event(1200)
        assertTrue(p.update(listOf(e),1000,0,1,true).isEmpty())
        assertTrue(p.needsTick)
        assertTrue(p.update(listOf(e),1199,199,1,true).isEmpty())
        val first=p.update(listOf(e),1200,200,1,true).single()
        assertEquals(first,p.update(listOf(e),1500,500,1,true).single())
        assertTrue(p.update(listOf(e),2200,1200,1,true).isEmpty())
        assertFalse(p.needsTick)
    }
    @Test fun initialPauseSeekAndWithdrawal(){
        val p=OvertakeReceiverPresentation(3)
        val e=event(1200)
        assertEquals(e, p.update(listOf(event(1199,"2"),e),1200,0,1,true).single().event)
        p.update(null,1200,50,1,false)
        val future=event(1400)
        assertTrue(p.update(listOf(future),1300,100,1,true).isEmpty())
        assertTrue(p.update(emptyList(),1400,200,1,true).isEmpty())
        assertTrue(p.update(listOf(future),1400,300,1,false).isEmpty())
        assertEquals(future, p.update(listOf(future),1400,400,1,true).single().event)
        p.update(null,1400,450,1,false)
        assertTrue(p.update(listOf(future),1400,460,1,true).isEmpty())
        assertTrue(p.update(listOf(future),1401,500,2,true).isEmpty())
    }
    @Test fun simultaneousPriorityAndIndependentExpiry(){
        val p=OvertakeReceiverPresentation(2)
        p.update(emptyList(),1000,0,1,true)
        val a=event(1100)
        val first=p.update(listOf(a),1100,100,1,true).single()
        val b=event(1300,"16")
        val c=event(1300,"63",OvertakeKind.CONFIRMED)
        val pair=p.update(listOf(a,b,c),1300,300,1,true)
        assertEquals(first,pair.first());assertEquals(c,pair.last().event)
        val later=p.update(listOf(b,c),2100,1100,1,true)
        assertEquals(listOf(c,b),later.map{it.event})
        assertEquals(listOf(b),p.update(listOf(b,c),2300,1300,1,true).map{it.event})
    }
    @Test fun responsiveWidth(){
        assertEquals(1,overtakeStripFit(160f,150).capacity)
        assertEquals(2,overtakeStripFit(400f,100).capacity)
        assertEquals(3,overtakeStripFit(800f,100).capacity)
        assertTrue(overtakeStripFit(240f,150,2f).size<150)
    }
    @Test fun withdrawnQueuedPredictionDoesNotDisplay(){
        val p=OvertakeReceiverPresentation(1)
        p.update(emptyList(),1000,0,1,true)
        val a=event(1100)
        val b=event(1200,"16")
        assertEquals(a,p.update(listOf(a),1100,100,1,true).single().event)
        assertEquals(a,p.update(listOf(a,b),1200,200,1,true).single().event)
        assertTrue(p.update(emptyList(),2100,1100,1,true).isEmpty())
    }
    @Test fun receiverUsesSelectedDurationWithoutRestartingActiveEvent(){
        for(ms in OvertakeDuration.choices){
            val p=OvertakeReceiverPresentation(2)
            p.update(emptyList(),1000,0,1,true,ms)
            val e=event(1100)
            val first=p.update(listOf(e),1100,100,1,true,ms).single()
            assertEquals(ms,first.durationMs)
            assertEquals(first,p.update(emptyList(),1200,99L+ms,1,true,1000).single())
            assertTrue(p.update(emptyList(),1300,100L+ms,1,true,1000).isEmpty())
        }
    }
}
