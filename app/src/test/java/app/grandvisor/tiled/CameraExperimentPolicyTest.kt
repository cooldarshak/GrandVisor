package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class CameraExperimentPolicyTest {
    private val sample=ArchiveStartupClock(10_000,1f,true,upcomingCameraChange=true,
        recentReadMs=200,programmeBufferMs=5_000,rendererReadUs=10_200_000)

    @Test fun earlierProbeCannotBorrowProgrammeCapacity() {
        fun evaluate(clock:ArchiveStartupClock=sample,queued:Boolean=true,available:Long=350,
                     reserve:Long=4_700,missing:Int=1,reads:Int=0,room:Boolean=true) =
            CameraExperimentPolicy.tryCurrent(clock,queued,available,reserve,missing,reads,room)
        assertTrue(evaluate())
        assertFalse(evaluate(available=349))
        assertFalse(evaluate(reserve=4_699))
        assertFalse(evaluate(missing=2))
        assertFalse(evaluate(reads=1))
        assertFalse(evaluate(queued=false))
        assertFalse(evaluate(room=false))
        assertFalse(evaluate(sample.copy(rendererReadUs=-1)))
        assertFalse(evaluate(sample.copy(speed=2f)))
        assertFalse(evaluate(sample.copy(advancing=false)))
    }

    @Test fun workerBudgetOnlyNarrowsExistingAdmission() {
        val guard=CameraExperimentPolicy
        assertEquals(1,guard.boundedWorkers(1,sample,0,0))
        assertEquals(1,guard.boundedWorkers(4,sample,0,1))
        assertEquals(4,guard.boundedWorkers(4,sample,2_400,0))
        assertEquals(1,guard.boundedWorkers(4,sample,2_401,0))
        assertEquals(1,guard.boundedWorkers(4,sample.copy(speed=2f),0,0))
        assertEquals(2,guard.boundedWorkers(2,sample.copy(recentReadMs=0),0,0))
        assertEquals(2,guard.boundedWorkers(2,sample.copy(programmeBufferMs=null),0,0))
    }
}
