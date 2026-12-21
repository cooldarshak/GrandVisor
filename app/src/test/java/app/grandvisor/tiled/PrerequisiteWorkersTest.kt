package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class PrerequisiteWorkersTest {
    @Test fun metadataUsesSpareWorkersWithoutChangingVideoOrLowReserveLimits() {
        with(ArchiveCameraChange) {
            assertEquals(4, prerequisiteWorkers(8, 15262, 2, 8, true))
            assertEquals(4, prerequisiteWorkers(8, 15236, 3, 8, true))
            assertEquals(1, prerequisiteWorkers(8, 20473, 6, 8, true))
            assertEquals(2, prerequisiteWorkers(8, 15262, 2, 8, false))
            assertEquals(2, editingWorkers(8, 15262, 2, 8))
            for (capacity in 1..8) for (busy in 0..10) {
                for (reserve in listOf(-1L,0L,3000L,4000L,7000L,8000L,12000L,Long.MAX_VALUE)) {
                    val baseline = editingWorkers(capacity, reserve, busy, 8)
                    val actual = prerequisiteWorkers(capacity, reserve, busy, 8, true)
                    if (reserve <= 8000 || capacity <= 4) assertEquals(baseline, actual)
                    if (actual > baseline) {
                        assertTrue(actual <= 4)
                        assertTrue(actual + busy < capacity)
                    }
                }
            }
        }
    }
}
