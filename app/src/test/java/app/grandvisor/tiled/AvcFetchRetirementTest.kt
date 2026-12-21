package app.grandvisor.tiled

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class AvcFetchRetirementTest {
    private class Body {
        val releases = AtomicInteger()
        val bytes = byteArrayOf(1, 2)
        fun wipe() {
            bytes.fill(0)
            releases.incrementAndGet()
        }
    }

    @Test fun expiredSecondWaveRetiresPublishedBodiesWhileBlockedReaderKeepsItsCharge() {
        val pool = ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2))
        val batch = ArchiveFetchBatch<Unit>(pool, 2)
        val data = AvcHlsSegments.Publications(3, Body::wipe)
        val first = Body()
        val earlier = Body()
        val late = Body()
        val running = CountDownLatch(2)
        val release = CountDownLatch(1)
        try {
            data.publish(0, first)
            batch.submit(0) {
                data.publish(1, earlier)
                running.countDown()
            }
            batch.submit(1) {
                running.countDown()
                // A provider may return its body well after cancellation.
                while (release.count != 0L) {
                    try { release.await() } catch (_: InterruptedException) { }
                }
                data.publish(2, late)
            }
            assertTrue(running.await(2, TimeUnit.SECONDS))
            val start = -1_000_000L
            val now = start + TimeUnit.MILLISECONDS.toNanos(ArchiveFetchDeadline.GROUP_TIMEOUT_MS)
            assertThrows(TimeoutException::class.java) {
                batch.awaitAll { ArchiveFetchDeadline.remainingNs(start, now) }
            }
            val owned = data.abandon()
            batch.cancel()
            owned.forEach(Body::wipe)
            assertEquals(listOf(first, earlier), owned)
            assertFalse(data.accepting())
            assertTrue(data.abandon().isEmpty())
            assertFalse(batch.awaitWorkerExit(0L))
            assertEquals(0, late.releases.get())
            val retiring = AvcHlsSegments.RetiringReads(batch, 7L)
            assertEquals(0L, retiring.available(10L, cacheOnly = false))
            assertEquals(3L, retiring.available(10L, cacheOnly = true))
            assertEquals(0L, retiring.available(6L, cacheOnly = true))
            release.countDown()
            assertTrue(batch.awaitWorkerExit(TimeUnit.SECONDS.toNanos(2)))
            assertEquals(10L, retiring.available(10L, cacheOnly = false))
            for (body in listOf(first, earlier, late)) {
                assertArrayEquals(ByteArray(2), body.bytes)
                assertEquals(1, body.releases.get())
            }
        } finally {
            release.countDown()
            batch.cancel()
            pool.shutdownNow()
        }
    }

    @Test fun successTransfersInLaneOrderAndOnlyTheConsumerCanRelease() {
        val data = AvcHlsSegments.Publications(2, Body::wipe)
        val first = Body()
        val second = Body()
        data.publish(1, second)
        assertThrows(IllegalArgumentException::class.java) { data.claim() }
        data.publish(0, first)
        val owned = data.claim()
        assertEquals(listOf(first, second), owned)
        assertTrue(data.abandon().isEmpty())
        assertThrows(IllegalStateException::class.java) { data.claim() }
        owned.forEach {
            assertEquals(0, it.releases.get())
            it.wipe()
        }
    }
}
