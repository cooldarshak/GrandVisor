package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class NativeClearRecoveryPolicyTest {
    @Test fun oneBadSequenceDoesNotDisableLaterValidMedia(){
        val p=NativeClearRecoveryPolicy()
        assertTrue(p.reject(1,647))
        assertTrue(p.skip(1,647))
        assertFalse(p.skip(1,648))
        p.accepted(1,648)
        assertTrue(p.reject(1,650))
        assertFalse(p.skip(2,647))
    }
    @Test fun repeatedDistinctFailuresStopRecovery(){
        val p=NativeClearRecoveryPolicy()
        assertTrue(p.reject(1,647))
        assertFalse(p.reject(1,648))
        assertTrue(p.skip(1,647))
    }
}
