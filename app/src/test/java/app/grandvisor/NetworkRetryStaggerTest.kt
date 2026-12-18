package app.grandvisor

import androidx.media3.common.C
import java.io.FileNotFoundException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test

class NetworkRetryStaggerTest {
    @Test fun concurrentFeedTasksDoNotAllRetryTogether() {
        val timeout = SocketTimeoutException("fixture")
        for (count in 1..8) {
            val delays = (100L..111L).map {
                requireNotNull(NetworkRetryBudget.staggeredDelayFor(timeout, count, it))
            }
            assertEquals(12, delays.toSet().size)
            assertTrue(delays.all { it in 1_000L..16_000L })
            assertEquals(delays, (100L..111L).map {
                NetworkRetryBudget.staggeredDelayFor(timeout, count, it)
            })
        }
        assertEquals(C.TIME_UNSET, NetworkRetryBudget.staggeredDelayFor(timeout, 9, 100L))
    }

    @Test fun replacementTaskStartsFreshWithoutKeepingPreviousRetryState() {
        val dns = UnknownHostException("fixture")
        assertEquals(C.TIME_UNSET, NetworkRetryBudget.staggeredDelayFor(dns, 12, 1L))
        assertTrue(requireNotNull(NetworkRetryBudget.staggeredDelayFor(dns, 1, 2L)) in 1_000L..1_750L)
        assertTrue(requireNotNull(NetworkRetryBudget.staggeredDelayFor(dns, 8, Long.MIN_VALUE)) in 15_250L..16_000L)
    }

    @Test fun permanentAndInterruptedOperationsAreNeverStaggered() {
        val missing = FileNotFoundException("fixture").apply { initCause(UnknownHostException()) }
        val interrupted = InterruptedIOException("fixture").apply { initCause(SocketTimeoutException()) }
        assertNull(NetworkRetryBudget.staggeredDelayFor(missing, 1, 10L))
        assertNull(NetworkRetryBudget.staggeredDelayFor(interrupted, 1, 10L))
    }
}
