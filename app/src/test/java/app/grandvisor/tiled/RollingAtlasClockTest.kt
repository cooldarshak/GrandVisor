package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class RollingAtlasClockTest {
    @Test fun changingWindowPreservesExactPeriodPosition() {
        val clock = RollingAtlasClock(90_000L, 1_000L, 90_000L)
        assertEquals(5000L, clock.periodMs(540_000L))
        assertEquals(2100L, RollingAtlasClock.windowPosition(7100L, 5000L, 6000L))
        assertEquals(1100L, RollingAtlasClock.windowPosition(7100L, 6000L, 5000L))
    }

    @Test fun refusesRetiredAndFuturePositionsRatherThanClamping() {
        assertNull(RollingAtlasClock.windowPosition(4999L, 5000L, 6000L))
        assertNull(RollingAtlasClock.windowPosition(11000L, 5000L, 6000L))
        assertNull(RollingAtlasClock.windowPosition(5100L, 5000L, -1L))
        assertNull(RollingAtlasClock.windowPosition(-1L, 0L, 100L))
    }

    @Test fun advancesTheVideoClockWithoutAssumingCommonProgrammeOrigin() {
        val advanced = RollingAtlasClock.advanceFromProgramme(5200L, 700_000L, 700_450L)
        assertEquals(5650L, advanced)
        assertEquals(150L, RollingAtlasClock.windowPosition(requireNotNull(advanced), 5500L, 600L))
        assertNull(RollingAtlasClock.windowPosition(advanced, 5000L, 600L))
        assertNull(RollingAtlasClock.advanceFromProgramme(5200L, 700_000L, 699_999L))
        assertNull(RollingAtlasClock.advanceFromProgramme(Long.MAX_VALUE, 1L, 2L))
    }

    @Test fun retainsIntegerPrecisionAndBounds() {
        val clock = RollingAtlasClock(90_000L, 1_000L, 90_000L)
        assertEquals(0L, clock.periodMs(90_089L))
        assertEquals(1L, clock.periodMs(90_090L))
        assertEquals(0L, RollingAtlasClock.windowPosition(5000L,5000L,1L))
    }
}
