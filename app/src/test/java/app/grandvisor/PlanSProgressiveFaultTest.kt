package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanSProgressiveFaultTest {
    private val a=PlanSProgressiveFault.Scope(1,2,3)
    private val b=PlanSProgressiveFault.Scope(1,2,4)
    @Test fun ordinarySegmentRecoveryRequiresAReadFromTheSameRangeAndEpoch() {
        var now = 100L
        val fault = PlanTSegmentOpenFault { now }
        val request = PlanTSegmentOpenFault.Request(a,0,-1)
        assertFalse(fault.failOpen(request))
        fault.arm()
        assertTrue(fault.failOpen(request))
        assertFalse(fault.failOpen(request))
        fault.readAfterOpen(request.copy(offset=200))
        fault.readAfterOpen(request.copy(scope=b))
        assertEquals("INJECTED_NO_MATCHING_READ",fault.verdict())
        fault.readAfterOpen(request)
        assertEquals("SAME_SEGMENT_RANGE_READ_AFTER_REOPEN",fault.verdict())
        fault.disarm()
        fault.arm()
        now += 60_001
        assertFalse(fault.failOpen(request))
        assertEquals("NO_MEDIA_OPEN_DURING_WINDOW",fault.verdict())
    }
    @Test fun exactArmPrefixAndRetryRequired(){
        var now=100L
        val gate=PlanSProgressiveFault{now}
        assertFalse(gate.claim(a,true))
        gate.arm()
        assertFalse(gate.claim(a,false))
        gate.noteEarlyRead(a)
        assertTrue(gate.claim(a,true))
        assertFalse(gate.claim(b,true))
        assertFalse(gate.markThrown(b))
        now+=3000
        assertTrue(gate.markThrown(a))
        assertFalse(gate.markThrown(a))
        gate.noteRetryVerified(b)
        assertFalse(gate.snapshot().retryVerified)
        gate.noteRetryVerified(a)
        assertTrue(gate.snapshot().retryVerified)
        assertTrue(gate.snapshot().earlyRead)
    }
    @Test fun stopAndExpiryCannotInject(){
        var now=100L
        val gate=PlanSProgressiveFault{now}
        gate.arm()
        now+=60_001
        assertFalse(gate.claim(a,true))
        gate.disarm()
        assertFalse(gate.markThrown(a))
        val claimed=PlanSProgressiveFault{now}
        claimed.arm()
        assertTrue(claimed.claim(a,true))
        claimed.disarm()
        assertFalse(claimed.markThrown(a))
    }
    @Test fun recoveryWithoutInjectedFaultIsNotProof(){
        val gate=PlanSProgressiveFault{100L}
        gate.arm()
        assertTrue(gate.claim(a,true))
        gate.noteRetryVerified(a)
        assertFalse(gate.snapshot().retryVerified)
    }
}
