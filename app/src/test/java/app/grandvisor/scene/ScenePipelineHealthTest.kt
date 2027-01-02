package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class ScenePipelineHealthTest {
    @Test fun build215FullyCorrelatedRetryWindowKeepsCameraRecoveryEligible() {
        val interval = 5_014_937_758L
        val now = 10_000_000_000L
        fun sample(gate: ScenePipelineHealth, complete: Boolean = true, submitted: Long = 251L,
                   retries: Long = 2L, unavailable: Long = 2L, displayGaps: Long = 0L) =
            gate.observe(now, interval, 50f, 251L, submitted, 0L, displayGaps, 0L, 0L, 0L,
                unavailable, 1, retries, complete)

        val observed = ScenePipelineHealth()
        sample(observed)
        assertFalse(observed.underPressure(now))
        assertFalse(observed.sustained(now, 1))
        assertFalse(observed.allows(now))

        for (degraded in listOf<(ScenePipelineHealth) -> Unit>(
            { sample(it,complete = false) },
            { sample(it,submitted = 250L) },
            { sample(it,retries = 1L) },
            { sample(it,retries = 3L,unavailable = 3L) },
            { sample(it,displayGaps = 1L) }
        )) {
            val gate = ScenePipelineHealth()
            degraded(gate)
            assertTrue(gate.underPressure(now))
        }
        val recovering = ScenePipelineHealth()
        recovering.observe(now - interval, interval, 50f, 180, 175, 0, 0, 0, 0, 0, 0)
        sample(recovering)
        assertTrue(recovering.underPressure(now))
    }

    @Test fun oneCleanLatchRetryIsNeitherSurfaceLossNorEvidenceForAcceleration() {
        val s = 1_000_000_000L
        val gate = ScenePipelineHealth()
        fun sample(at: Long, retries: Long = 1, misses: Long = 1, submitted: Long = 248,
                   gaps: Long = 0, slow: Long = 0) =
            gate.observe(at * s, 5_007_759_269L, 50f, 251, submitted, 0, gaps, slow, 0, 0,
                misses, 1, retries)
        sample(5)
        sample(10)
        assertFalse(gate.underPressure(10*s))
        assertFalse(gate.sustained(10*s, 1))
        sample(15, retries = 0)
        assertTrue(gate.underPressure(15*s))
        sample(20)
        assertTrue(gate.underPressure(20*s))
        assertFalse(gate.underPressure(23*s))
        sample(25, retries = 2, misses = 2)
        assertTrue(gate.underPressure(25*s))
        sample(35, submitted = 234)
        assertTrue(gate.underPressure(35*s))
        sample(45, gaps = 1)
        assertTrue(gate.underPressure(45*s))
        sample(55, slow = 1)
        assertTrue(gate.underPressure(55*s))
    }

    @Test fun build222CorrelatedLatchRetriesRequireCurrentOutputBeforeAnEarlyCut() {
        val now = 10_000_000_000L
        fun sample(gate: ScenePipelineHealth, correlated: Boolean = true,
                   submitted: Long = 247L, gaps: Long = 0L) {
            gate.observe(now, 5_000_539_738L, 50f, 249L, submitted, 0L, gaps, 0L, 0L, 0L,
                2L, 2, latchContentionDraws = 2L, correlatedLatches = correlated)
        }
        val gate = ScenePipelineHealth()
        sample(gate)
        assertTrue(gate.underPressure(now))
        assertFalse(gate.allows(now))
        assertTrue(gate.underCameraEditPressure(now, advancingOutput = false))
        assertFalse(gate.underCameraEditPressure(now, advancingOutput = true))

        for (degraded in listOf<(ScenePipelineHealth) -> Unit>(
            { sample(it, correlated = false) },
            { sample(it, submitted = 246L) },
            { sample(it, gaps = 1L) }
        )) {
            val unhealthy = ScenePipelineHealth()
            degraded(unhealthy)
            assertTrue(unhealthy.underCameraEditPressure(now, advancingOutput = true))
        }
        val recovering = ScenePipelineHealth()
        recovering.observe(now - 5_000_000_000L, 5_000_000_000L, 50f, 180L, 175L,
            0L, 3L, 0L, 0L, 0L, 0L, 2)
        sample(recovering)
        assertTrue(recovering.underCameraEditPressure(now, advancingOutput = true))
    }

    @Test fun requiresTwoHealthyWindowsAndRevokesOnOverloadOrReset() {
        val gate = ScenePipelineHealth()
        fun sample(now: Long, frames: Long = 250) =
            gate.observe(now, 5_000_000_000L, 50f, frames, frames, 0, 0, 0, 0, 0, 0)
        sample(5_000_000_000L)
        assertFalse(gate.allows(5_000_000_000L))
        sample(10_000_000_000L)
        assertTrue(gate.allows(10_000_000_000L))
        sample(15_000_000_000L, 200)
        assertFalse(gate.allows(15_000_000_000L))
        sample(20_000_000_000L)
        sample(25_000_000_000L)
        assertTrue(gate.allows(25_000_000_000L))
        assertFalse(gate.allows(33_000_000_000L))
        gate.reset()
        assertFalse(gate.allows(25_000_000_000L))
    }
    @Test fun acceleratedWindowMustActuallySustainItsExpectedRate() {
        val gate = ScenePipelineHealth()
        repeat(2) { gate.observe((it+1)*5_000_000_000L, 5_000_000_000L, 50f, 250, 245, 0, 0, 0, 0, 0, 0) }
        assertTrue(gate.allows(10_000_000_000L))
        gate.observe(15_000_000_000L, 5_000_000_000L, 75f, 250, 245, 0, 0, 0, 0, 0, 0)
        assertFalse(gate.allows(15_000_000_000L))
    }
    @Test fun nonconsecutiveWindowsNeverPromote() {
        val gate = ScenePipelineHealth()
        gate.observe(5_000_000_000L, 5_000_000_000L, 50f, 250, 250, 0, 0, 0, 0, 0, 0)
        gate.observe(30_000_000_000L, 5_000_000_000L, 50f, 250, 250, 0, 0, 0, 0, 0, 0)
        assertFalse(gate.allows(30_000_000_000L))
    }
    @Test fun singleFeedHealthDoesNotAuthorizeTwoFeedsAndStallsThrottleOverlays() {
        val gate = ScenePipelineHealth()
        val s = 1_000_000_000L
        fun sample(at: Long, visible: Int, submitted: Long = 250) =
            gate.observe(at*s, 5*s, 50f, 250, submitted, 0, 0, 0, 0, 0, 0, visible)
        sample(5, 1)
        sample(10, 1)
        assertTrue(gate.sustained(10*s, 1))
        assertFalse(gate.sustained(10*s, 2))
        sample(15, 2)
        assertFalse(gate.sustained(15*s, 2))
        sample(20, 2, 154)
        assertTrue(gate.underPressure(21*s))
        sample(25, 2)
        assertFalse(gate.sustained(25*s, 2))
        sample(30, 2)
        assertTrue(gate.sustained(30*s, 2))
        assertFalse(gate.underPressure(30*s))
        gate.reset()
        assertFalse(gate.sustained(31*s, 2))
    }
}
