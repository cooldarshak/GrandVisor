package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class ReplayTransitionClockTest {
    @Test fun preservesVerifiedClockDuringSameFeedRebuild() {
        val clock = ReplayTransitionClock()
        val base = 1795319700480L
        assertNull(clock.resolve("race/main/hls", null))
        assertEquals(base, clock.resolve("race/main/hls", base))
        assertEquals(base, clock.resolve("race/main/hls", null))
        assertEquals(base + 2000, clock.resolve("race/main/hls", base + 2000))
        assertEquals(base + 2000, clock.resolve("race/main/hls", null))
    }

    @Test fun neverCarriesClockAcrossIdentityOrLiveRemoteBoundary() {
        val clock = ReplayTransitionClock()
        clock.resolve("race/main/hls", 1000)
        assertNull(clock.resolve("race/onboard/hls", null))
        clock.resolve("race/onboard/hls", 2000)
        assertNull(clock.resolve(null, null))
        assertNull(clock.resolve("race/onboard/hls", null))
        clock.resolve("race/onboard/hls", 3000)
        clock.reset()
        assertNull(clock.resolve("race/onboard/hls", null))
    }
}
