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
}
