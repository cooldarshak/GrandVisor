package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoDropRateTest {
    @Test fun frequentRefreshesPreserveTheMeasurementWindow() {
        val rate = VideoDropRate()
        val decoder = Any()
        assertNull(rate.sample(decoder, 10, 100))
        assertNull(rate.sample(decoder, 11, 200))
        assertNull(rate.sample(decoder, 12, 800))
        assertEquals(2.0, rate.sample(decoder, 13, 1_600)!!, 0.0)
        assertEquals(2.0, rate.sample(decoder, 13, 1_700)!!, 0.0)
        assertEquals(0.0, rate.sample(decoder, 13, 2_600)!!, 0.0)
    }

    @Test fun missingCountersAndNewOwnersCannotInheritPreviousRate() {
        val rate = VideoDropRate()
        val first = Any()
        val second = Any()
        assertNull(rate.sample(first, 3, 0))
        assertEquals(2.0, rate.sample(first, 5, 1_000)!!, 0.0)
        assertNull(rate.sample(second, 100, 1_100))
        assertNull(rate.sample(second, 0, 1_200))
        assertEquals(1.0, rate.sample(second, 1, 2_200)!!, 0.0)
        assertNull(rate.sample(null, 0, 2_250))
        assertNull(rate.sample(second, 70, 2_500))
        assertNull(rate.sample(second, 70, 2_000))
    }
}
