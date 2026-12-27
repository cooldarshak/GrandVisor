package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class ScenePipelineHealthTest {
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
