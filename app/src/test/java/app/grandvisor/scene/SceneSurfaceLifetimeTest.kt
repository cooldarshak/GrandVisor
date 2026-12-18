package app.grandvisor.scene

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneSurfaceLifetimeTest {
    @Test fun queuedDecoderAttachCannotOutliveReplacedSurface() {
        val lifetime = SceneSurfaceLifetime()
        val first = lifetime.advance()
        assertTrue(lifetime.matches(first))
        lifetime.advance() // Android surfaceDestroyed
        assertFalse(lifetime.matches(first))
        val next = lifetime.advance() // newly created SurfaceView or TextureView
        assertTrue(lifetime.matches(next))
        assertFalse(lifetime.matches(first))
        lifetime.advance() // release
        assertFalse(lifetime.matches(next))
    }

    @Test fun delayedInitializationMustUseTheEpochCapturedBeforeEglWork() {
        val lifetime = SceneSurfaceLifetime()
        val readiness = SceneOutputReadiness()
        val original = lifetime.advance()
        val originalReady = readiness.invalidate()
        // UI replaces the surface while EGL setup is still executing.
        val replacement = lifetime.advance()
        val replacementReady = readiness.invalidate()
        assertFalse(lifetime.matches(original))
        assertFalse(readiness.matches(originalReady))
        assertFalse(readiness.acknowledgeSubmittedFrame(originalReady))
        assertTrue(lifetime.matches(replacement))
        assertTrue(readiness.acknowledgeSubmittedFrame(replacementReady))
    }

    @Test fun codedAtlasChangeDoesNotChangeSurfaceLifetime() {
        val lifetime = SceneSurfaceLifetime()
        val output = lifetime.advance()
        // Only decoded metadata, crop rectangles and output geometry changed.
        assertTrue(lifetime.matches(output))
        assertTrue(lifetime.matches(lifetime.generation()))
    }
    @Test fun holderDestructionDrainsInFlightNativeAccessAndRejectsStaleWork() {
        val lifetime = SceneSurfaceLifetime()
        val epoch = lifetime.advance()
        val entered = java.util.concurrent.CountDownLatch(1)
        val allowReturn = java.util.concurrent.CountDownLatch(1)
        val invalidated = java.util.concurrent.CountDownLatch(1)
        val drained = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        val seconds = java.util.concurrent.TimeUnit.SECONDS
        try {
            val gl = executor.submit {
                lifetime.withOutput(epoch) {
                    entered.countDown()
                    check(allowReturn.await(5, seconds))
                }
            }
            assertTrue(entered.await(5, seconds))
            val ui = executor.submit {
                lifetime.advance()
                invalidated.countDown()
                lifetime.drainOutputAccess()
                drained.countDown()
            }
            assertTrue(invalidated.await(5, seconds))
            assertFalse(lifetime.matches(epoch))
            assertFalse(drained.await(100, java.util.concurrent.TimeUnit.MILLISECONDS))
            allowReturn.countDown()
            gl.get(5, seconds)
            ui.get(5, seconds)
            assertTrue(drained.await(5, seconds))
            org.junit.Assert.assertNull(lifetime.withOutput(epoch) { error("stale EGL operation") })
            val replacement = lifetime.advance()
            org.junit.Assert.assertEquals("new output", lifetime.withOutput(replacement) { "new output" })
        } finally {
            allowReturn.countDown()
            executor.shutdownNow()
        }
    }
}
