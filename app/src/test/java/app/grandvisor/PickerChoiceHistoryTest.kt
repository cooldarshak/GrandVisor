package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PickerChoiceHistoryTest {
    @Test fun applyIsMeasuredFromTheFirstSurvivingEdit() {
        val history=PickerChoiceHistory<String>()
        fun update(added:String,removed:String,now:Long):Long? {
            val a=added.map { it.toString() }
            val r=removed.map { it.toString() }
            history.record(a,r,now)
            return history.first(a,r)
        }
        assertEquals(10L,update("","A",10))
        assertEquals(10L,update("B","A",20))
        assertEquals(10L,update("BC","A",30))
        assertEquals(20L,update("BC","",40))
        assertEquals(30L,update("C","",50))
        assertNull(update("","",60))
        assertEquals(70L,update("B","",70))
    }
}
