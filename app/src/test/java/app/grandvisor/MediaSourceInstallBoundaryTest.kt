package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class MediaSourceInstallBoundaryTest {
    @Test fun failureAfterActualSetMediaSourceMustRestoreThatSourceBeforeDisposingCandidate() {
        val boundary=MediaSourceInstallBoundary()
        val events=mutableListOf<String>()
        val old=Any()
        val candidate=Any()
        var actual=old
        val failure=IllegalStateException("prepare failed")
        try {
            boundary.install{actual=candidate;events+="candidate installed"}
            throw failure
        }catch(error:IllegalStateException){
            assertTrue(boundary.rollback(error,{actual=old;events+="actual previous restored"},{fail("unexpected stop")}))
            events+="dispose candidate"
        }
        assertSame(old,actual)
        assertEquals(listOf("candidate installed","actual previous restored","dispose candidate"),events)
    }

    @Test fun throwingPlatformInstallIsStillAnAttemptAndRollbackFailureIsUnqualified() {
        val boundary=MediaSourceInstallBoundary()
        val failure=IllegalStateException("set failed after mutation")
        val restore=IllegalStateException("restore failed")
        val stop=IllegalStateException("stop failed")
        runCatching{boundary.install{throw failure}}
        assertFalse(boundary.rollback(failure,{throw restore},{throw stop}))
        assertArrayEquals(arrayOf(restore,stop),failure.suppressed)
    }

    @Test fun noSourceMutationNeverReinstallsPreviousSource() {
        assertTrue(MediaSourceInstallBoundary().rollback(IllegalStateException(),{fail("not attempted")},{fail("not attempted")}))
    }
}
