package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanRWindowFrameAccumulatorTest {
    @Test fun rejectsStaleAndDuplicateFramesAndPreservesUnknownGpu() {
        val a=PlanRWindowFrameAccumulator(100L)
        assertFalse(a.record(99L,10L,1L,1L,20L,false,0))
        assertTrue(a.record(101L,30_000_000L,-1L,2_000_000L,16_000_000L,false,2))
        assertFalse(a.record(101L,10L,1L,1L,20L,false,0))
        assertTrue(a.record(102L,8_000_000L,4_000_000L,2_000_000L,16_000_000L,true,0))
        val r=a.finish()
        assertEquals(2L,r.total.count)
        assertEquals(1L,r.gpu.count)
        assertEquals(1L,r.invalidGpu)
        assertEquals(2L,r.rejected)
        assertEquals(2L,r.missed)
        assertEquals(1L,r.slow)
        assertEquals(1L,r.firstDraws)
        assertEquals(4.0,r.gpu.totalMs,0.001)
    }
    @Test fun firstDrawAndUnknownDeadlineHaveSeparateDistributions() {
        val a=PlanRWindowFrameAccumulator(0L)
        a.record(1L,800_000_000L,-1L,1L,16_000_000L,true,0)
        a.record(2L,30_000_000L,1L,1L,0L,false,0)
        a.record(3L,40_000_000L,1L,1L,16_000_000L,false,0)
        val r=a.finish()
        assertEquals(3L,r.total.count)
        assertEquals(2L,r.nonFirstTotal.count)
        assertEquals(1L,r.deadlineEligible.count)
        assertEquals(1L,r.unknownDeadline)
        assertEquals(1L,r.slow)
        assertEquals(40.0,r.deadlineEligible.maxMs,0.001)
    }
    @Test fun startupFirstDrawIsNotClassifiedAsSteadyDeadlineMiss() {
        val a=PlanRWindowFrameAccumulator(0L)
        assertTrue(a.record(1L,800_000_000L,1L,1L,16_000_000L,true,0))
        assertTrue(a.record(2L,800_000_000L,1L,1L,16_000_000L,false,0))
        val r=a.finish()
        assertEquals(1L,r.frozen)
        assertEquals(1L,r.slow)
    }
}
