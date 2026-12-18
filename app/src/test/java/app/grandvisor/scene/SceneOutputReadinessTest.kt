package app.grandvisor.scene

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneOutputReadinessTest {
    @Test fun staleFailureDoesNotBlockReplacementBinding() {
        val readiness = SceneOutputReadiness()
        val old = readiness.invalidate()
        assertTrue(sceneFailureIsCurrent(true,old,readiness.generation()))
        val next = readiness.invalidate()
        assertFalse(sceneFailureIsCurrent(true,old,next))
        assertTrue(sceneFailureIsCurrent(true,next,next))
        assertFalse(sceneFailureIsCurrent(false,next,next))
        assertFalse(sceneFailureIsCurrent(true,-1L,-1L))
    }
    @Test fun firstComposedFrameMustBeSubmittedBeforeViewerIsReady() {
        val gate = SceneOutputReadiness()
        assertFalse(gate.isReady())
        val surface = gate.invalidate()
        assertFalse(gate.isReady())
        assertTrue(gate.acknowledgeSubmittedFrame(surface))
        assertTrue(gate.isReady())
        assertFalse(gate.acknowledgeSubmittedFrame(surface))
    }

    @Test fun oldGlFrameCannotUnlockNewSurfaceAfterStopResume() {
        val gate = SceneOutputReadiness()
        val oldSurface = gate.invalidate()
        val resumedSurface = gate.invalidate()
        assertFalse(gate.acknowledgeSubmittedFrame(oldSurface))
        assertFalse(gate.isReady())
        assertTrue(gate.acknowledgeSubmittedFrame(resumedSurface))
        assertTrue(gate.isReady())
    }

    @Test fun renditionOrLayoutChangeInvalidatesPreviouslySubmittedPicture() {
        val gate = SceneOutputReadiness()
        val firstLayout = gate.invalidate()
        assertTrue(gate.acknowledgeSubmittedFrame(firstLayout))
        val newLayout = gate.invalidate()
        assertFalse(gate.isReady())
        assertFalse(gate.acknowledgeSubmittedFrame(firstLayout))
        assertTrue(gate.acknowledgeSubmittedFrame(newLayout))
    }

    @Test fun replacementCannotAttachBeforeConsumerInvalidationCompletes() {
        val gate=SceneOutputReadiness()
        assertFalse(gate.canAttachInput())
        val first=gate.invalidate()
        assertTrue(gate.prepareInput(first))
        assertTrue(gate.canAttachInput())
        val replacement=gate.invalidate()
        assertFalse(gate.canAttachInput())
        assertFalse(gate.prepareInput(first))
        assertFalse(gate.canAttachInput())
        val newest=gate.invalidate()
        assertFalse(gate.prepareInput(replacement))
        assertFalse(gate.canAttachInput())
        assertTrue(gate.prepareInput(newest))
        assertTrue(gate.canAttachInput())
        // Consumer preparation isn't a submitted video frame.
        assertFalse(gate.isReady())
        assertTrue(gate.acknowledgeSubmittedFrame(newest))
    }

    @Test fun provisionalSurfaceCannotAuthorizeTheFirstEncodedAtlas() {
        val gate=SceneOutputReadiness()
        val surface=gate.invalidate()
        // EGL surface exists but no actual coded-picture geometry is known.
        assertFalse(gate.canAttachInput())
        val firstBinding=gate.invalidate()
        assertFalse(gate.prepareInput(surface))
        assertFalse(gate.canAttachInput())
        assertTrue(gate.prepareInput(firstBinding))
        assertTrue(gate.canAttachInput())
        assertFalse(gate.isReady())
        assertTrue(gate.acknowledgeSubmittedFrame(firstBinding))
    }

    @Test fun noArbitraryTimeoutCanMarkSceneReady() {
        val gate = SceneOutputReadiness()
        gate.invalidate()
        assertFalse(gate.isReady())
        gate.invalidate()
        assertFalse(gate.isReady())
    }

    @Test fun inFlightSwapRetainsItsOriginalEpochAcrossAtlasChange() {
        val gate = SceneOutputReadiness()
        val glEpoch = gate.invalidate()
        assertTrue(gate.matches(glEpoch))
        // Main thread invalidates while the original GL swap is blocked.
        val replacement = gate.invalidate()
        assertFalse(gate.matches(glEpoch))
        assertFalse(gate.acknowledgeSubmittedFrame(glEpoch))
        assertFalse(gate.isReady())
        assertTrue(gate.acknowledgeSubmittedFrame(replacement))
    }
}
