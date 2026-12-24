package app.grandvisor.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BakedGoogleMediaClockTest {
    private val producerEpochMs = 1_700_000_000_000L

    @Test fun receiverTimelineRebasePreservesTheProducerPosition() {
        assertEquals(14_750L, bakedGoogleMediaPositionMs(producerEpochMs, producerEpochMs, 14_750L, 10_000L, 26_000L))
        assertEquals(14_750L, bakedGoogleMediaPositionMs(producerEpochMs, producerEpochMs + 12_000L, 2_750L, 0L, 14_000L))
    }

    @Test fun unknownAbsoluteTimeOrAnUnavailablePositionCannotAuthorizeHandoff() {
        assertNull(bakedGoogleMediaPositionMs(producerEpochMs, -1L, 2_000L, 1_000L, 6_000L))
        assertNull(bakedGoogleMediaPositionMs(producerEpochMs, producerEpochMs, 999L, 1_000L, 6_000L))
        assertNull(bakedGoogleMediaPositionMs(producerEpochMs, producerEpochMs, 6_000L, 1_000L, 6_000L))
        assertNull(bakedGoogleMediaPositionMs(producerEpochMs, producerEpochMs - 4_000L, 2_000L, 1_000L, 6_000L))
    }
}
