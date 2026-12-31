package app.grandvisor.cast

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class RelayVideoFenceTest {
    private fun ready() = RelayVideoFence().apply {
        admit(2, 3000)
        served(2, 3000, 3000)
    }

    @Test fun onlyAnExactVerifiedBoundaryFromThisLoadCanInstall() {
        val fence = ready()
        val proof = requireNotNull(fence.nextVerifiedCut(5))
        val forbidden = { error("invalid cut installed") }
        assertFalse(fence.reserve(ready().snapshot(), 3000, 3, 1, forbidden))
        assertFalse(fence.reserve(proof.copy(), 3000, 3, 1, forbidden))
        assertFalse(fence.reserve(proof, 2999, 3, 1, forbidden))
        assertFalse(fence.reserve(proof, 3000, 2, 1, forbidden))
        assertFalse(fence.reserve(proof, 3000, 4, 1, forbidden))
        assertFalse(fence.reserve(proof, 3000, 3, 0, forbidden))
        assertSame(proof, fence.snapshot())
        assertEquals(0L, fence.admit(3, 4000))
        assertNull(fence.nextVerifiedCut(5))
        assertFalse(fence.reserve(proof, 3000, 3, 1, forbidden))
        assertFalse(fence.reserve(fence.snapshot(), 4000, 4, 1, forbidden))
        fence.served(3, 4000, null)
        assertNull(fence.nextVerifiedCut(5))
        val unverified = fence.snapshot()
        assertFalse(fence.reserve(unverified, 4000, 4, 1, forbidden))
        fence.served(3, 4000, 4000)
        assertFalse(fence.reserve(unverified, 4000, 4, 1, forbidden))
        assertNull(fence.nextVerifiedCut(4))
        assertTrue(fence.reserve(requireNotNull(fence.nextVerifiedCut(5)), 4000, 4, 1))
        assertNull(fence.nextVerifiedCut(5))
        assertEquals(0L, fence.admit(3, 4000))
        assertEquals(1L, fence.admit(4, 5000))
    }

    @Test fun seeksRetriesAndLateCompletionsRetainTheSinglePublishedCut() {
        val fence = ready()
        var installs = 0
        assertTrue(fence.reserve(fence.snapshot(), 3000, 3, 19) { installs++ })
        assertEquals(19L, fence.snapshot().generation)
        assertEquals(19L, fence.admit(7, 8000))
        assertEquals(0L, fence.admit(0, 1000))
        assertEquals(19L, fence.admit(3, 4000))
        assertEquals(0L, fence.admit(2, 3000))
        fence.served(7, 8000, 8000)
        fence.served(0, 1000, 1000)
        assertFalse(fence.reserve(fence.snapshot(), 8000, 8, 20) { installs++ })
        assertEquals(1, installs)
        assertEquals(19L, fence.admit(8, 9000))
        assertEquals(19L, fence.admit(7, 8000))
        assertEquals(0L, fence.admit(1, 2000))
    }

    @Test fun concurrentAdmissionAndReservationCanOnlyAgreeOnOneOwner() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(100) {
                val fence = ready()
                val proof = fence.snapshot()
                val start = CountDownLatch(1)
                var installed = 0L
                val publish = pool.submit<Boolean> {
                    start.await()
                    fence.reserve(proof, 3000, 3, 23) { installed = 23L }
                }
                val request = pool.submit<Long> {
                    start.await()
                    val generation = fence.admit(3, 4000)
                    assertEquals(generation, installed)
                    generation
                }
                start.countDown()
                val owner = if (publish.get(3, TimeUnit.SECONDS)) 23L else 0L
                assertEquals(owner, request.get(3, TimeUnit.SECONDS).toLong())
                assertEquals(owner, fence.admit(3, 4000))
                assertEquals(0L, fence.admit(2, 3000))
            }
        } finally { pool.shutdownNow() }
    }
}
