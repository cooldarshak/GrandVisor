package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test
class ArchiveFetchOrderTest{
    @Test fun mixedSwitchStartsMissingVideoBeforeCachedHeavyLanes() {
        val order=ArchiveFetchOrder(4)
        assertEquals(listOf(2,1,0,3),order.order(longArrayOf(400,40,60,90),IntArray(4),
            5_760_000L,setOf(0,3)))
    }

    @Test fun largestDeclaredSourcesStartFirst(){
        val order=ArchiveFetchOrder(5)
        assertEquals(listOf(4,2,0,1,3),order.order(longArrayOf(100,50,200,0,400),
            intArrayOf(0,0,0,0,0),1_000_000))
    }
    @Test fun actualSlowSourceOutranksLargerFastSource(){
        val order=ArchiveFetchOrder(2)
        order.observe(0,100,1000)
        order.observe(1,400,100)
        assertEquals(listOf(0,1),order.order(longArrayOf(100,400),intArrayOf(0,0),1000000))
    }
}
