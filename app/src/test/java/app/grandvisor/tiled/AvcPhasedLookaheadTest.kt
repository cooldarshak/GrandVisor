package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class AvcPhasedLookaheadTest {
    @Test fun readyReportsSuccessorWithoutBlockingAndTransfersItOnce() {
        val began = CountDownLatch(1)
        val release = CountDownLatch(1)
        AvcPhasedLookahead<String>(2_000, {}, {}).use { ahead ->
            assertTrue(ahead.ready())
            ahead.schedule(20_000L) {
                began.countDown()
                assertTrue(release.await(2, TimeUnit.SECONDS))
                "next"
            }
            assertTrue(began.await(2, TimeUnit.SECONDS))
            assertFalse(ahead.ready())
            release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (!ahead.ready() && System.nanoTime() < deadline) Thread.yield()
            assertTrue(ahead.ready())
            assertEquals("next", ahead.take(20_000L) { true })
            assertThrows(IllegalStateException::class.java) { ahead.take(20_000L) { true } }
        }
    }

    @Test fun closingInvalidatesImmediatelyButLeavesBorrowedSourceToWorker() {
        val began = CountDownLatch(1)
        val release = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val invalidations = AtomicInteger()
        val disposals = AtomicInteger()
        val ahead = AvcPhasedLookahead<String>(2_000, { invalidations.incrementAndGet() }, {
            disposals.incrementAndGet()
            disposed.countDown()
        })
        try {
            ahead.schedule(40_000L) {
                began.countDown()
                while (release.count != 0L) {
                    try { release.await() } catch (_: InterruptedException) { }
                }
                "late"
            }
            assertTrue(began.await(2, TimeUnit.SECONDS))
            ahead.close()
            assertEquals(1, invalidations.get())
            assertEquals(0, disposals.get())
            release.countDown()
            assertTrue(disposed.await(2, TimeUnit.SECONDS))
            ahead.close()
            assertEquals(1, disposals.get())
        } finally {
            release.countDown()
            ahead.close()
        }
    }
}
