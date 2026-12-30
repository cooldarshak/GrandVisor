package app.grandvisor

import app.grandvisor.AvcHandoffEvidence.Phase
import org.junit.Assert.*
import org.junit.Test

class AvcHandoffEvidenceTest {
    @Test fun activeWindowCountsOnlyDropsSinceItsOwnBaseline() {
        val owner=Any()
        val late=java.util.concurrent.atomic.AtomicLong(100)
        with(AvcHandoffEvidence()) {
            assertTrue(begin(owner,listOf(1,2),1L))
            observeDrops(owner,late)
            assertTrue(move(owner,Phase.OVERLAP))
            assertTrue(move(owner,Phase.HANDOFF))
            assertTrue(move(owner,Phase.SINGLE_ACTIVE))
            updated(owner,10,100,50,20000)
            late.incrementAndGet()
            observeDrops(owner,late)
            updated(owner,20,200,60,20000)
            assertEquals(1L,resourceWindow()?.dropped)
            late.set(0)
            assertNull(resourceWindow())
        }
    }

    @Test fun supersessionAndIdrClaimCannotBothWin() {
        val unclaimed = AvcExpansionFence()
        assertTrue(unclaimed.discardUnclaimed())
        assertFalse(unclaimed.claim({ true }) { fail("Superseded edit entered the decoder") })
        assertFalse(unclaimed.accepted)

        val committed = AvcExpansionFence()
        assertFalse(committed.claim({ false }) { fail("Expired selection entered the decoder") })
        var commits = 0
        assertTrue(committed.claim({ true }) { commits++ })
        assertFalse(committed.discardUnclaimed())
        assertFalse(committed.claim({ true }) { commits++ })
        assertTrue(committed.accepted)
        assertEquals(1, commits)
    }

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

    @Test fun motionNeedsTheSameChannelsAfterTheRequestedEditAndFreshTextureUpdates() {
        val evidence = AvcHandoffEvidence()
        val owner = Any()
        val ids = listOf(1, 2)
        assertTrue(evidence.begin(owner, ids, 100))
        for (phase in listOf(Phase.OVERLAP, Phase.HANDOFF, Phase.SINGLE_ACTIVE))
            assertTrue(evidence.move(owner, phase))
        evidence.updated(owner, 1, 0, 110, 20)
        evidence.updated(owner, 1, 20, 120, 20)
        evidence.updated(Any(), 2, 20, 130, 20)
        assertFalse(evidence.moving(ids, 99, 140))
        evidence.updated(owner, 2, 20, 150, 20)
        assertTrue(evidence.moving(ids, 99, 160))
        assertFalse(evidence.moving(ids.reversed(), 99, 160))
        assertFalse(evidence.moving(ids, 101, 160))
        assertFalse(evidence.moving(ids, 99, 300000160))
        evidence.finish(owner)
        assertFalse(evidence.moving(ids, 99, 160))
    }

    @Test fun swappedAvcRowsMustIncludeTheExpectedTilesAndAdvance() {
        val pair = AvcSwapPair(listOf(42, 7))
        val left = app.grandvisor.scene.VideoWindow(42,0,0f,0f,80f,90f,0f)
        val right = app.grandvisor.scene.VideoWindow(7,1,80f,0f,80f,90f,1f)
        val scene = app.grandvisor.scene.VideoScene(160f,90f,2,1,2,listOf(left,right))
        pair.submitted(scene,0,100)
        pair.submitted(scene.copy(windows=listOf(left,right.copy(source=0))),20,130)
        pair.submitted(scene,40,160)
        assertNull(pair.proof)
        pair.submitted(scene,40,170)
        assertNull(pair.proof)
        pair.submitted(scene,60,180)
        assertEquals(AvcSwapPair.PairProof(170,180,40,60),pair.proof)
    }

    @Test fun timestampCountersExcludeDuplicatesAndNewSurfaceGenerations() {
        val evidence = AvcHandoffEvidence()
        fun start(owner: Any) {
            assertTrue(evidence.begin(owner, listOf(1, 2), 100))
            for (phase in listOf(Phase.OVERLAP, Phase.HANDOFF, Phase.SINGLE_ACTIVE)) {
                assertTrue(evidence.move(owner, phase))
            }
        }
        val first = Any()
        start(first)
        evidence.updated(first, 10, 20, 110, 20)
        evidence.updated(first, 10, 20, 120, 20)
        evidence.updated(first, 9, 0, 130, 20)
        assertTrue(evidence.motionReport().contains("timestampObservations=3 textureRegressions=1 submittedRegressions=1"))
        evidence.finish(first)
        val second = Any()
        start(second)
        evidence.updated(first, 1, 0, 140, 20)
        evidence.updated(second, 1, 0, 150, 20)
        assertTrue(evidence.motionReport().contains("timestampObservations=1 textureRegressions=0 submittedRegressions=0"))
    }
}
