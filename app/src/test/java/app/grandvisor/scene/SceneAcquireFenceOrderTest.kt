package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test
class SceneAcquireFenceOrderTest{
    @Test fun oneSuccessfulWaitPerImageAndRetryAfterFailure(){
        val order=SceneAcquireFenceOrder()
        var count=0
        order.ensureOrdered{count++}
        repeat(5){order.ensureOrdered{count++}}
        assertEquals(1,count)
        order.newImage()
        assertThrows(IllegalStateException::class.java){order.ensureOrdered{throw IllegalStateException("fixture")}}
        order.ensureOrdered{count++}
        assertEquals(2,count)
    }
}
