package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class SelectionTransitionCoordinatorTest {
    @Test fun terminalCleanupDoesNotIssueASecondReducerDecision() {
        val owner=SelectionTransitionCoordinator<Any,String>()
        val installed=Any()
        val accepted=owner.begin(installed,"add")
        assertTrue(owner.accept(accepted))
        val after=owner.authority()
        owner.cancel(accepted)
        assertEquals(after,owner.authority())
        val next=owner.begin(installed,"remove")
        owner.cancel(accepted)
        assertTrue(owner.isPending(next))
        owner.cancel(next)
        assertNull(owner.pending)
        val cancelled=owner.authority()
        owner.cancel(next)
        assertEquals(cancelled,owner.authority())
        assertSame(installed,owner.installed)
    }

    @Test fun decisionMetricsCountActualReducersAndIgnoreStateReads() {
        val owner = SelectionTransitionCoordinator<Any,String>()
        val installed = Any()
        val evidence = PlanA2ActivationEvidence.begin()
        try {
            owner.publishInstalled(installed)
            assertTrue(owner.accept(owner.begin(installed,"replacement")))
            assertTrue(ControlSeekBatch().offer(123L))
            fun metric(key: PlanA2ActivationEvidence.Metric) = evidence.metrics.get(key.ordinal)
            assertEquals(3L,metric(PlanA2ActivationEvidence.Metric.SELECTION_REFERENCE_DECISION))
            assertEquals(0L,metric(PlanA2ActivationEvidence.Metric.SELECTION_NATIVE_DECISION))
            assertEquals(1L,metric(PlanA2ActivationEvidence.Metric.SEEK_REFERENCE_DECISION))
        } finally { PlanA2ActivationEvidence.end(evidence) }
    }

    @Test fun platformCallbacksAreSingleUseAndCannotCrossAnIdenticalRestart() {
        val c = SelectionTransitionCoordinator<Any,String>()
        val same = Any()
        c.publishInstalled(same)
        val quality = SelectionTransitionCoordinator.DelayedEffect.QUALITY
        val audio = SelectionTransitionCoordinator.DelayedEffect.COMMENTARY
        val stale = c.reservePlaybackEffect(quality)
        val other = c.reservePlaybackEffect(audio)
        val latest = c.reservePlaybackEffect(quality)
        assertFalse(c.claimEffect(stale))
        assertTrue(c.claimEffect(other))
        assertTrue(c.claimEffect(latest))
        assertFalse(c.claimEffect(latest))
        for (kind in listOf(quality,audio)) {
            val retired = c.reservePlaybackEffect(kind)
            c.retireSession()
            c.publishInstalled(same)
            assertFalse(c.claimEffect(retired))
            val switched = c.reservePlaybackEffect(kind)
            c.publishInstalled(Any())
            c.publishInstalled(same)
            assertFalse(c.claimEffect(switched))
            val old = c.begin(same,"first")
            val obsolete = c.reservePlaybackEffect(kind)
            val current = c.begin(same,"newer")
            val live = c.reservePlaybackEffect(kind)
            c.cancel(old)
            assertFalse(c.claimEffect(obsolete))
            assertTrue(c.accept(current))
            assertTrue(c.claimEffect(live))
            val last = c.begin(same,"cancel")
            val cancelled = c.reservePlaybackEffect(kind)
            c.cancel(last)
            assertFalse(c.claimEffect(cancelled))
        }
    }

    @Test fun playbackRetirementFencesLateJobsEvenWhenTheIdenticalReplayReopens() {
        val coordinator=SelectionTransitionCoordinator<Any,String>()
        val same=Any()
        val old=coordinator.begin(same,"first")
        coordinator.retireSession()
        coordinator.retireSession()
        assertNull(coordinator.pending)
        assertSame(same,coordinator.installed)
        assertFalse(coordinator.claimRestore(old,same))
        coordinator.publishInstalled(null)
        val current=coordinator.begin(same,"again")
        assertTrue(current>old)
        assertFalse(coordinator.accept(old))
        coordinator.cancel(old)
        assertTrue(coordinator.accept(current))
    }

    @Test fun deferredRestoreConsumesOnlyTheCurrentInstallationOnce() {
        val coordinator=SelectionTransitionCoordinator<Any,String>()
        val original=Any()
        val token=coordinator.begin(original,"recover")
        assertFalse(coordinator.claimRestore(token,Any()))
        coordinator.publishInstalled(Any())
        coordinator.publishInstalled(original)
        assertFalse(coordinator.claimRestore(token,original))
        val newer=coordinator.begin(original,"supersede")
        assertFalse(coordinator.claimRestore(token,original))
        assertTrue(coordinator.claimRestore(newer,original))
        assertFalse(coordinator.claimRestore(newer,original))
        assertTrue(coordinator.accept(newer))
        assertFalse(coordinator.accept(newer))
        val stopped=coordinator.begin(null,"no scene")
        coordinator.cancel(stopped)
        assertFalse(coordinator.claimRestore(stopped,null))
    }

    @Test fun acceptedIntentDoesNotPretendTheNewPictureIsInstalled() {
        val coordinator = SelectionTransitionCoordinator<String, String>()
        val token = coordinator.begin("old picture", "new camera")
        assertTrue(coordinator.accept(token))
        assertEquals("old picture", coordinator.installed)
        assertNull(coordinator.pending)
        coordinator.publishInstalled("new picture")
        assertEquals("new picture", coordinator.installed)
    }

    @Test fun explicitStopCancelsPendingIntentButNotInstalledUntilPublication() {
        val coordinator=SelectionTransitionCoordinator<String,String>()
        val first=coordinator.begin("incumbent","add")
        coordinator.cancelPending()
        assertFalse(coordinator.accept(first))
        assertEquals("incumbent",coordinator.installed)
        val next=coordinator.begin("incumbent","replace")
        coordinator.cancel(first)
        assertTrue(coordinator.isPending(next))
        coordinator.publishInstalled(null)
        assertTrue(coordinator.isPending(next))
        assertNull(coordinator.installed)
    }

    @Test fun staleCompletionCannotAcceptOrCancelNewerIntent() {
        val coordinator = SelectionTransitionCoordinator<String, String>()
        val old = coordinator.begin("old", "first")
        val latest = coordinator.begin("old", "second")
        assertFalse(coordinator.accept(old))
        coordinator.cancel(old)
        assertTrue(coordinator.isPending(latest))
        assertEquals("second", coordinator.pending?.request)
        coordinator.cancel(latest)
        assertEquals("old", coordinator.installed)
    }
}
