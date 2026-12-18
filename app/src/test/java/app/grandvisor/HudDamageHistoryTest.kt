package app.grandvisor
import org.junit.Assert.*
import org.junit.Test

class HudDamageHistoryTest {
    private fun car(x:Float,y:Float=30f,id:Long=1)=HudDamageSprite(id,x,y,10f,8f,0f)
    @Test fun oldAndNewPositionsAndAgeAreCovered() {
        val h=HudDamageHistory()
        val full=HudDamageRect(0,0,200,100)
        val first=h.plan(listOf(car(10f)),200,100,0)
        assertEquals(full,first.repaint); h.committed(first)
        val second=h.plan(listOf(car(20f)),200,100,1)
        assertEquals(HudDamageRect(9,29,31,39),second.repaint); h.committed(second)
        val third=h.plan(listOf(car(30f)),200,100,2)
        assertEquals(HudDamageRect(9,29,41,39),third.repaint)
        assertEquals(full,h.plan(listOf(car(30f)),200,100,7).repaint)
        assertEquals(HudDamageRect(0,0,201,100),h.plan(listOf(car(30f)),201,100,1).repaint)
        assertEquals(full,h.plan(emptyList(),200,100,1).repaint)
        // Failed swap: subsequent plans still use last committed state.
        assertEquals(HudDamageRect(19,29,51,39),h.plan(listOf(car(40f)),200,100,1).repaint)
        h.reset(); assertEquals(full,h.plan(listOf(car(20f)),200,100,1).repaint)
    }
    @Test fun stationarySwapDoesNotPolluteLaterBufferAgeDamage() {
        val h=HudDamageHistory()
        val full=HudDamageRect(0,0,200,100)
        h.committed(h.plan(listOf(car(10f)),200,100,0))
        val move=h.plan(listOf(car(20f)),200,100,1)
        h.committed(move)
        val still=h.plan(listOf(car(20f)),200,100,1)
        assertEquals(0L,still.logical.area)
        assertEquals(full,still.repaint)
        h.committed(still)
        val next=h.plan(listOf(car(30f)),200,100,2)
        assertEquals(HudDamageRect(19,29,41,39),next.repaint)
        val older=h.plan(listOf(car(30f)),200,100,3)
        assertEquals(HudDamageRect(9,29,41,39),older.repaint)
    }
    @Test fun committedSnapshotDoesNotAliasMutableInput() {
        val h=HudDamageHistory()
        val input=mutableListOf(car(10f))
        val first=h.plan(input,200,100,0)
        input[0]=car(20f)
        h.committed(first)
        assertEquals(HudDamageRect(9,29,31,39),h.plan(input,200,100,1).repaint)
    }
    @Test fun offscreenChangesDoNotCreateFullLogicalDamage() {
        val h=HudDamageHistory()
        h.committed(h.plan(listOf(car(-100f)),200,100,0))
        val outside=h.plan(listOf(car(-90f)),200,100,1)
        assertEquals(0L,outside.logical.area)
        h.committed(outside)
        assertEquals(HudDamageRect(9,29,21,39),h.plan(listOf(car(10f)),200,100,2).repaint)
    }
    @Test fun transformsAndIdentityChangesDamageOldAndNew() {
        val h=HudDamageHistory()
        h.committed(h.plan(listOf(car(40f)),200,100,0))
        val rect=h.plan(listOf(HudDamageSprite(2,40f,30f,10f,8f,90f)),200,100,1).repaint
        assertTrue(rect.left<=31 && rect.right>=51 && rect.top<=29 && rect.bottom>=41)
        assertArrayEquals(intArrayOf(rect.left,100-rect.bottom,rect.right-rect.left,rect.bottom-rect.top),rect.egl(100))
    }
}
