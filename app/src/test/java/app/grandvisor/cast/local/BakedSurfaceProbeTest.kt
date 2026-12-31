package app.grandvisor.cast.local

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BakedSurfaceProbeTest {
    @Test fun requiresTwoDistinctSubmissionsInsideTheTransportWindow() = runBlocking {
        val probe = BakedSurfaceProbe()
        probe.parsed(3_000_000L, 1_000_000L)
        probe.parsed(3_040_000L, 1_040_000L)
        probe.parsed(3_080_000L, 1_080_000L)
        probe.parsed(3_080_000L, 1_090_000L)
        val receipt = probe.arm(1_000_000L, 1_100_000L, 1_000L)

        probe.submitted(3_000_000L, 999L, 1_001L)
        probe.submitted(3_000_000L, 1_001L, 1_002L)
        probe.submitted(3_000_000L, 1_003L, 1_004L)
        probe.submitted(3_080_000L, 1_003L, 1_004L)
        assertFalse(receipt.isCompleted)

        probe.submitted(3_040_000L, 1_005L, 1_006L)
        assertEquals(BakedSurfaceProbe.Result(1_000_000L, 1_040_000L, 2L, 6L), receipt.await())
    }

    @Test fun retiringAnOldRequestCannotCancelItsReplacement() {
        val probe = BakedSurfaceProbe()
        probe.parsed(3_100_000L, 1_100_000L)
        val old = probe.arm(1_000_000L, 1_100_000L, 1_000L)
        val current = probe.arm(1_000_000L, 1_100_000L, 2_000L)
        assertTrue(old.isCancelled)
        probe.cancel(old)
        assertFalse(current.isCompleted)

        probe.submitted(3_100_000L, 2_001L, 2_002L)
        assertTrue(current.isCancelled)
    }
}
