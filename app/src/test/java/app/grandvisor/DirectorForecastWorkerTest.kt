package app.grandvisor

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DirectorForecastWorkerTest {
    private data class Request(val id: Int)

    @Test fun stalledNativeScanDoesNotQueueIntermediateTicksOrPublishSupersededHints() = runBlocking {
        val scanned = mutableListOf<Int>()
        val delivered = mutableListOf<Int>()
        val blocked = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val complete = CompletableDeferred<Unit>()
        val worker = DirectorForecastWorker(this, sample = { request: Request ->
            scanned += request.id
            if (request.id == 1) {
                blocked.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
            }
            request.id
        }) { _, value ->
            delivered += value
            if (value == 7) complete.complete(Unit)
        }
        try {
            worker.submit(Request(1))
            withTimeout(2_000) { blocked.await() }
            // The event collector remains free to process a wave of pit
            // visits while the previous optional scan is inside native code.
            for (driver in 2..6) worker.submit(Request(driver))
            worker.invalidate()
            worker.submit(Request(7))
            assertTrue(delivered.isEmpty())
            release.countDown()
            withTimeout(2_000) { complete.await() }
            assertEquals(listOf(1,7), scanned)
            assertEquals(listOf(7), delivered)
        } finally {
            release.countDown()
            worker.close()
        }
    }

    @Test fun invalidationBeforeDispatchDropsStaleWorkAndCloseCancelsQueuedHints() = runBlocking {
        val scanned = mutableListOf<Int>()
        val complete = CompletableDeferred<Unit>()
        val worker = DirectorForecastWorker(this, sample = { request: Request ->
            scanned += request.id
            request.id
        }) { _, value ->
            assertEquals(2, value)
            complete.complete(Unit)
        }
        try {
            worker.submit(Request(1))
            worker.invalidate()
            kotlinx.coroutines.yield()
            worker.submit(Request(2))
            withTimeout(2_000) { complete.await() }
            worker.submit(Request(3))
        } finally {
            worker.close()
        }
        assertEquals(listOf(2), scanned)
    }
}
