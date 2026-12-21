package app.grandvisor

import app.grandvisor.AvcHandoffEvidence.Phase
import org.junit.Assert.*
import org.junit.Test

class AvcHandoffEvidenceTest {
    @Test fun oldSurfaceReleaseCannotCertifyOrInvalidateTheNewOwner() {
        val old = Any()
        val next = Any()
        with(AvcHandoffEvidence()) {
            assertTrue(begin(old))
            assertFalse(move(old, Phase.SINGLE_ACTIVE))
            assertTrue(move(old, Phase.OVERLAP))
            assertTrue(move(old, Phase.RETIRING))
            assertFalse(begin(next))
            assertFalse(move(old, Phase.HANDOFF))
            finish(old)
            assertTrue(begin(next))
            assertFalse(move(old, Phase.OVERLAP))
            assertTrue(move(next, Phase.OVERLAP))
            assertTrue(move(next, Phase.HANDOFF))
            assertTrue(move(next, Phase.SINGLE_ACTIVE))
            finish(old)
            assertEquals(Phase.SINGLE_ACTIVE, phase)
            finish(next)
            assertNull(phase)
        }
    }
}
