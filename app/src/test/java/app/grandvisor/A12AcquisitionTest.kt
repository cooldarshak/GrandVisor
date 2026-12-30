package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class A12AcquisitionTest {
    @Test fun publishedWindowPolicyDoesNotSpendUnmeasuredOrBusyCapacity() {
        assertEquals(1,CameraDecision.publishedSlots(12000,true,true,0))
        assertEquals(2,CameraDecision.publishedSlots(null,false,true,0))
        assertEquals(2,CameraDecision.publishedSlots(8000,false,true,1))
        assertEquals(2,CameraDecision.publishedSlots(8000,false,false,0))
        assertEquals(3,CameraDecision.publishedSlots(8000,false,true,0))
        assertEquals(1,CameraDemand.measuredSlots(12000,0,false,3))
        assertEquals(1,CameraDemand.measuredSlots(8000,100,false,-1))
    }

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
