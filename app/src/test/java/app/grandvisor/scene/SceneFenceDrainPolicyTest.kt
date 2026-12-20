package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test
class SceneFenceDrainPolicyTest{
    @Test fun newerDecoderImagePreventsRepeatedOldFenceReplacement(){
        val policy=SceneFenceDrainPolicy()
        assertTrue(policy.localMaySample())
        assertEquals(1L,policy.onFencePending(100L))
        assertFalse(policy.localMaySample())
        assertEquals(1L,policy.onFencePending(200L))
        assertEquals(2L,policy.onFencePending(300L))
        assertEquals(2L,policy.onFencePending(400L))
        repeat(10){assertEquals(4L,policy.onFencePending(500L))}
        assertEquals(100L,policy.complete())
        assertTrue(policy.localMaySample())
        assertEquals(1L,policy.onFencePending(600L))
        policy.complete()
        assertTrue(policy.localMaySample())
    }

    @Test fun clearLatchYieldsOncePerFenceThenKeepsBoundedBackoff() {
        val policy = SceneFenceDrainPolicy()
        repeat(2) {
            listOf(0L,1L,1L,2L,2L,4L,4L).forEachIndexed { i, expected ->
                assertEquals(expected,policy.onFencePending(110L+i,clearWorker=true))
                assertFalse(policy.localMaySample())
            }
            assertEquals(110L,policy.complete())
            assertTrue(policy.localMaySample())
        }
    }

    @Test fun samplePressureSeparatesYieldReasonsWithoutChangingAnyValidLatch() {
        val pressure = SceneSamplePressure()
        assertNull(pressure.account(null))
        assertNull(pressure.account(SceneSamplePressure.FENCE))
        repeat(2) { assertNull(pressure.account(SceneSamplePressure.INGRESS)) }
        assertEquals(0L,pressure.account(0L))
        assertEquals(1L,pressure.account(1L))
        assertEquals(Long.MAX_VALUE,pressure.account(Long.MAX_VALUE))
        assertEquals("latchLockBusy=1 sampleFencePending=1 ingressPriority=2 textureIneligible=1",pressure.drain())
        assertEquals("latchLockBusy=0 sampleFencePending=0 ingressPriority=0 textureIneligible=0",pressure.drain())
    }
}
