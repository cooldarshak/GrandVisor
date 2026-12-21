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
            swapped(old, listOf("camera"), listOf(1920 to 1080))
            assertNull(rendition("camera"))
            assertTrue(move(old, Phase.RETIRING))
            assertFalse(begin(next))
            assertFalse(move(old, Phase.HANDOFF))
            finish(old)
            assertTrue(begin(next))
            assertFalse(move(old, Phase.OVERLAP))
            assertTrue(move(next, Phase.OVERLAP))
            assertTrue(move(next, Phase.HANDOFF))
            assertNull(rendition("camera"))
            swapped(next, listOf("camera"), listOf(1280 to 720))
            assertEquals(1280 to 720, rendition("camera"))
            assertTrue(move(next, Phase.SINGLE_ACTIVE))
            swapped(old, listOf("camera"), listOf(1920 to 1080))
            assertEquals(1280 to 720, rendition("camera"))
            finish(old)
            assertEquals(Phase.SINGLE_ACTIVE, phase)
            finish(next)
            assertNull(phase)
            assertNull(rendition("camera"))
        }
    }
}
