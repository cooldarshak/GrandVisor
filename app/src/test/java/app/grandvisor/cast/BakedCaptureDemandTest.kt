package app.grandvisor.cast

import org.junit.Assert.*
import org.junit.Test

class BakedCaptureDemandTest {
    @Test fun speculativeReplayReadsYieldToProgrammeAndReceiver() {
        assertTrue(BakedCaptureDemand.canWarmReplay(false, true, 2_000_000_000L))
        assertFalse(BakedCaptureDemand.canWarmReplay(true, true, 0L))
        assertFalse(BakedCaptureDemand.canWarmReplay(false, false, 0L))
        assertFalse(BakedCaptureDemand.canWarmReplay(false, true, 2_000_000_001L))
        assertFalse(BakedCaptureDemand.canWarmReplay(false, true, -1L))
    }

    @Test fun startupAndBufferingRemoveOnlyOptionalDelay() {
        assertTrue(BakedCaptureDemand.urgent(false, false, false))
        assertTrue(BakedCaptureDemand.urgent(true, true, false))
        assertFalse(BakedCaptureDemand.urgent(true, false, false))
        for (rendering in listOf(false, true)) for (buffering in listOf(false, true))
            assertFalse(BakedCaptureDemand.urgent(rendering, buffering, true))
    }
}
