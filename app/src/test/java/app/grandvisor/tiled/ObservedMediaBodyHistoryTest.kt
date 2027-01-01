package app.grandvisor.tiled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ObservedMediaBodyHistoryTest {
    @Test fun attemptsRemainSeenAndCapacityDoesNotInventMissingHistory() {
        val history = ObservedMediaBodyHistory(2)
        val first = ObservedMediaBodyHistory.Result.FIRST_OBSERVED_REQUEST
        val prior = ObservedMediaBodyHistory.Result.PRIOR_OBSERVED_REQUEST
        assertEquals(first, history.opened(3, 10, 1, 0, 24))
        assertEquals(prior, history.opened(3, 10, 1, 0, 24))
        assertEquals(first, history.opened(3, 10, 1, 24, 24))
        assertNull(history.opened(3, 10, 2, 0, 24))
        assertEquals(prior, history.opened(3, 10, 1, 0, 24))
        assertEquals(first, history.opened(3, 11, 1, 0, 24))
        assertNull(history.opened(3, 10, 2, 0, 24))
        assertEquals(first, history.opened(4, 11, 1, 0, 24))
        assertNull(history.opened(3, 11, 2, 0, 24))
    }
}
