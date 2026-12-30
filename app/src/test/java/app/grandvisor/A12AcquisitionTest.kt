package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class A12AcquisitionTest {
    @Test fun forecastNeverBorrowsProgrammeOrExtraTvCapacity() {
        assertEquals(0,CameraDemand.measuredSlots(1000,80,false,0))
        assertEquals(1,CameraDemand.measuredSlots(8000,80,true,1))
        assertEquals(1,CameraDemand.measuredSlots(8000,80,false,3))
        assertEquals(1,CameraDemand.measuredSlots(8000,4200,false,1))
        assertEquals(3,CameraDemand.measuredSlots(8000,410,false,0))
        for (reserve in 0L..15000L step 500) {
            assertEquals(CameraDemand.requestedSlots(reserve,false,0),CameraDemand.measuredSlots(reserve,0,false,0))
            assertTrue(CameraDemand.measuredSlots(reserve,1,true,0) in 0..1)
            assertTrue(CameraDemand.measuredSlots(reserve,1,false,0) in 0..3)
        }
    }
}
