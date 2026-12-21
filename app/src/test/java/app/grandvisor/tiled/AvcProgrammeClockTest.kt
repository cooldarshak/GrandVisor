package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class AvcProgrammeClockTest {
    @Test fun programmeSpeedChangesOnlyTheWakeupAndLateRowsExpireTogether() {
        with(AvcProgrammeClock) {
            assertEquals(40L, delayMs(20_000, 0.5f))
            assertEquals(10L, delayMs(20_000, 2f))
            assertEquals(1L, delayMs(1, 2f))
            assertThrows(IllegalArgumentException::class.java) { delayMs(1, Float.NaN) }
            for (step in listOf(20_000L, 40_000L)) {
                assertFalse(inFrame(999, 1000, step))
                assertTrue(inFrame(1000, 1000, step))
                assertTrue(inFrame(999 + step, 1000, step))
                assertFalse(inFrame(1000 + step, 1000, step))
                assertTrue(inFrame(Long.MAX_VALUE, Long.MAX_VALUE - 1, step))
            }
        }
    }
}
