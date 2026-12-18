package app.grandvisor.tiled

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class F1ArchiveCaptureRetirementTest {
    @Test fun successTransfersOnlyAfterWorkerRetires(){
        runBlocking {
            val events=mutableListOf<String>()
            val result=AutoCloseable { events+="RESULT_CLOSE" }
            val returned=prepareWithCaptureRetirement(
                prepare={events+="PREPARE";result},
                retire={events+="WORKER_RETIRE"})
            assertSame(result,returned)
            assertEquals(listOf("PREPARE","WORKER_RETIRE"),events)
            returned.close()
            assertEquals(listOf("PREPARE","WORKER_RETIRE","RESULT_CLOSE"),events)
        }
    }

    @Test fun workerRetirementFailureClosesUntransferredResultAndPreservesFailure(){
        val primary=AssertionError("worker reset")
        val cleanup=LinkageError("result close")
        var closes=0
        val actual=assertThrows(AssertionError::class.java){
            runBlocking { prepareWithCaptureRetirement(
                prepare={AutoCloseable { closes++;throw cleanup }},
                retire={throw primary}) }
        }
        assertSame(primary,actual)
        assertSame(cleanup,actual.suppressed.single())
        assertEquals(1,closes)
    }

    @Test fun preparationFailureRemainsPrimaryEvenIfWorkerRetirementFails(){
        val primary=java.io.IOException("prepare")
        val cleanup=AssertionError("worker reset")
        var retires=0
        val actual=assertThrows(java.io.IOException::class.java){
            runBlocking { prepareWithCaptureRetirement<AutoCloseable>(
                prepare={throw primary},
                retire={retires++;throw cleanup}) }
        }
        assertSame(primary,actual)
        assertSame(cleanup,actual.suppressed.single())
        assertEquals(1,retires)
    }
}
