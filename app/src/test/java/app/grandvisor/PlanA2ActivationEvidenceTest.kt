package app.grandvisor

import app.grandvisor.PlanA2ActivationEvidence.Event
import app.grandvisor.tiled.ArchiveLaneCandidate
import org.junit.Assert.*
import org.junit.Test

class PlanA2ActivationEvidenceTest {
    @Test fun transferAndTextMetricsExcludePreparationAndExpiredObservers() {
        val evidence=PlanA2ActivationEvidence
        val metric=PlanA2ActivationEvidence.Metric.TOWER_SECTOR_UPLOAD_BYTES
        val session=evidence.begin()
        try {
            evidence.record(metric,9999)
            val window=checkNotNull(evidence.beginWindow())
            evidence.record(metric,64)
            val result=checkNotNull(evidence.finishWindow(window))
            evidence.record(metric,8000)
            assertEquals(64L,result.json().getJSONObject("metrics").getLong(metric.name))
            evidence.end(session)
            assertNull(evidence.finishWindow(window))
        } finally { evidence.end(session) }
    }

    @Test fun staleSessionEndCannotRetireNextArmAndIdleEventsDiscarded() {
        val e=PlanA2ActivationEvidence
        e.mark(Event.DESCRIPTOR_CREATED)
        val first=e.begin()
        try {
            e.mark(Event.DESCRIPTOR_CREATED)
            assertEquals(1L,e.snapshot(first).getJSONObject("counts").getLong("DESCRIPTOR_CREATED"))
            assertThrows(IllegalStateException::class.java){e.begin()}
        } finally { e.end(first) }
        val next=e.begin()
        try {
            e.end(first)
            e.mark(Event.MAP_NATIVE_DRAW)
            val row=e.snapshot(next)
            assertEquals("PROCESS_EVENTS_NOT_OWNER_OR_SCANOUT_PROOF",row.getString("scope"))
            assertEquals(0L,row.getJSONObject("counts").getLong("DESCRIPTOR_CREATED"))
            assertEquals(1L,row.getJSONObject("counts").getLong("MAP_NATIVE_DRAW"))
            assertEquals(0L,e.snapshot(first).getJSONObject("counts").getLong("MAP_NATIVE_DRAW"))
        } finally { e.end(next) }
    }
    @Test fun boundaryMetricsAreSessionScopedAndIgnoreNegativeValues() {
        val evidence=PlanA2ActivationEvidence
        val metric=PlanA2ActivationEvidence.Metric.HUD_PLACEMENT_PACKET_BYTES
        evidence.record(metric,44)
        val first=evidence.begin()
        try {
            evidence.record(metric,104)
            evidence.record(metric,-1)
            assertEquals(104L,evidence.snapshot(first).getJSONObject("boundaryMetrics").getLong(metric.name))
            assertEquals("ATTEMPTED_HUD_WRAPPER_CALLS_AND_PAYLOAD_BYTES_NOT_ACTUAL_JNI_OR_TOTAL_MEMORY",
                evidence.snapshot(first).getString("boundaryMetricsScope"))
        } finally { evidence.end(first) }
        val second=evidence.begin()
        try {
            assertEquals(0L,evidence.snapshot(second).getJSONObject("boundaryMetrics").getLong(metric.name))
        } finally { evidence.end(second) }
    }

    @Test fun actualLaneDecisionAndMismatchAreSeparateCounters() {
        val e=PlanA2ActivationEvidence
        val arm=e.begin()
        try {
            val lane=ArchiveLaneCandidate(4,{true},{1L},{_,op,_->if(op==1)1 else 0},{1},{})
            assertEquals(1,lane.candidateDecision(1,lane.ticket()))
            assertNull(lane.candidateDecision(5,1L))
            val counts=e.snapshot(arm).getJSONObject("counts")
            assertEquals(1L,counts.getLong("LANE_APPLIED"))
            assertEquals(1L,counts.getLong("LANE_FALLBACK"))
        } finally { e.end(arm) }
    }
    @Test fun boundaryRateWindowExcludesPriorCompletedWorkAndKeepsDeclaredBytes(){
        val e=PlanA2ActivationEvidence
        val op=PlanA2ActivationEvidence.BoundaryOp.MAP_FUSED_JNI
        val session=e.begin()
        try{
            e.boundaryFinish(op,e.boundaryStart(),true,30,40)
            val window=checkNotNull(e.beginWindow())
            e.boundaryFinish(op,e.boundaryStart(),true,60,80)
            e.boundaryFinish(op,e.boundaryStart(),false,60,80)
            val result=checkNotNull(e.finishWindow(window))
            val row=result.boundaryRows.single()
            assertEquals(2L,row.calls);assertEquals(1L,row.accepted)
            assertEquals(120L,row.inputBytes);assertEquals(80L,row.outputBytes)
            assertEquals(0,result.busyBoundaryThreads);assertEquals(0L,result.droppedBoundaryCalls)
            val exported=result.json().getJSONArray("boundaryThreads").getJSONObject(0)
            assertEquals(2L,exported.getLong("calls"));assertTrue(exported.getDouble("callsPerSecond")>0)
            assertTrue(exported.has("threadName"));assertTrue(exported.has("linuxTid"))
        }finally{e.end(session)}
    }
    @Test fun boundaryClocksAndWindowCountsAreExactSessionScoped(){
        val e=PlanA2ActivationEvidence
        val op=PlanA2ActivationEvidence.BoundaryOp.MAP_FUSED_JNI
        assertEquals(0L,e.boundaryStart())
        val session=e.begin()
        try{
            e.mark(Event.MAP_FUSED_DRAW)
            val window=checkNotNull(e.beginWindow())
            val worker=Thread{
                val first=e.boundaryStart()
                e.boundaryFinish(op,first,true,96,120)
                e.mark(Event.MAP_FUSED_DRAW)
                val second=e.boundaryStart()
                e.boundaryFinish(op,second,false,96,120)
            }
            worker.start();worker.join()
            val result=checkNotNull(e.finishWindow(window))
            assertEquals(1L,result.counts[Event.MAP_FUSED_DRAW.ordinal])
            val rows=session.boundaryRows()
            assertEquals(1,rows.size)
            val r=rows.single()
            assertEquals(worker.id,r.threadId)
            assertEquals(op,r.op);assertEquals(2L,r.calls);assertEquals(1L,r.accepted)
            assertEquals(192L,r.inputBytes);assertEquals(120L,r.outputBytes)
            assertTrue(r.wallNs>=0)
            e.end(session)
            assertNull(e.finishWindow(window))
        }finally{e.end(session)}
    }
}
