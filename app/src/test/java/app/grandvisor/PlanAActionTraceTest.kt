package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanAActionTraceTest {
    @Test fun orderedOverlappingStagesAndCancellationRemainExplicit(){
        var clock=100L
        val trace=PlanAActionTrace(1,2,3,4,clock){clock}
        assertTrue(trace.begin(PlanAActionTrace.Stage.BODY));clock++
        assertTrue(trace.begin(PlanAActionTrace.Stage.PROGRAMME));clock++
        assertTrue(trace.end(PlanAActionTrace.Stage.BODY,PlanAActionTrace.End.COMPLETE));clock++
        trace.finish(PlanAActionTrace.End.CANCELLED)
        val report=trace.receipt();assertEquals("CANCELLED",report.getString("terminal"))
        assertEquals("CANCELLED",report.getJSONArray("spans").getJSONObject(1).getString("result"))
        assertEquals(0,report.getJSONArray("openStages").length())
        assertFalse(trace.begin(PlanAActionTrace.Stage.CODEC))
    }
    @Test fun parallelLanesAreDistinctAndBounded(){
        var clock=100L
        val trace=PlanAActionTrace(1,2,3,4,clock){clock++}
        assertTrue(trace.begin(PlanAActionTrace.Stage.BODY,0))
        assertTrue(trace.begin(PlanAActionTrace.Stage.BODY,1))
        assertFalse(trace.begin(PlanAActionTrace.Stage.BODY,8))
        assertTrue(trace.end(PlanAActionTrace.Stage.BODY,PlanAActionTrace.End.COMPLETE,1))
        trace.finish(PlanAActionTrace.End.CANCELLED)
        val spans=trace.receipt().getJSONArray("spans")
        assertEquals(1,spans.getJSONObject(0).getInt("lane"))
        assertEquals(0,spans.getJSONObject(1).getInt("lane"))
        assertEquals("CANCELLED",spans.getJSONObject(1).getString("result"))
    }
    @Test fun missingAndClockRegressionNeverAppearAsCompletion(){
        var clock=50L
        val trace=PlanAActionTrace(1,2,3,4,clock){clock}
        assertTrue(trace.begin(PlanAActionTrace.Stage.LEASE));clock=49
        assertFalse(trace.end(PlanAActionTrace.Stage.LEASE,PlanAActionTrace.End.COMPLETE))
        clock=55;trace.finish(PlanAActionTrace.End.COMPLETE)
        val report=trace.receipt();assertEquals(1,report.getInt("omitted"))
        assertEquals("MISSED",report.getJSONArray("spans").getJSONObject(0).getString("result"))
    }
}
