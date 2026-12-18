package app.grandvisor.cast

import org.junit.Assert.*
import org.junit.Test

class BakedCaptureDemandTest {
    @Test fun startupAndBufferingRemoveOnlyOptionalDelay() {
        assertTrue(BakedCaptureDemand.urgent(false, false, false))
        assertTrue(BakedCaptureDemand.urgent(true, true, false))
        assertFalse(BakedCaptureDemand.urgent(true, false, false))
        for (rendering in listOf(false, true)) for (buffering in listOf(false, true))
            assertFalse(BakedCaptureDemand.urgent(rendering, buffering, true))
    }
}
