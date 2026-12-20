package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class A401RecoveryWindowTest {
    @Test fun build30FailedHoldRequiresFreshContinuousProgressBeforeFurtherProbes() {
        val window = A401RecoveryWindow()
        assertFalse(window.advancing(0,false,0,0))
        assertFalse(window.advancing(2135,true,10,30))
        assertFalse(window.advancing(2600,true,20,31))
        assertFalse(window.advancing(2700,true,30,31))
        assertFalse(window.advancing(3000,false,40,32))
        for (i in 0..10) assertEquals(i == 10,window.advancing(4000L+i*50,true,50L+i*50,33L+i))
        assertFalse(window.advancing(8001,true,5000,600))
    }
}
