package app.grandvisor.tiled

import java.util.concurrent.Executor
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class AvcNextSegmentTest {
    @Test fun transferredAndStaleWindowsHaveExactlyOneOwner() {
        val queued = ArrayDeque<Runnable>()
        val discarded = mutableListOf<Int>()
        val lane = AvcNextSegment<String,Int>(Executor { queued.add(it) }) { discarded.add(it) }
        lane.schedule("a") { 1 }
        queued.removeFirst().run()
        assertEquals(1, lane.take("a") { true })
        assertNull(lane.take("a") { true })
        lane.schedule("a") { 2 }
        queued.removeFirst().run()
        assertNull(lane.take("new-rendition") { true })
        lane.schedule("a") { error("Cancelled work must not start") }
        assertThrows(CancellationException::class.java) { lane.take("a") { false } }
        queued.removeFirst().run()
        lane.schedule("a") { 4 }
        queued.removeFirst().run()
        lane.close()
        lane.close()
        assertEquals(listOf(2,4),discarded)
    }

    @Test fun retirementInterruptsActiveLookaheadAndDiscardsEvenWhenTheReadReturns() {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val entered = java.util.concurrent.CountDownLatch(1)
        val discarded = java.util.concurrent.ArrayBlockingQueue<Int>(1)
        val lane = AvcNextSegment<String, Int>(executor) { check(discarded.offer(it)) }
        try {
            lane.schedule("resident") {
                entered.countDown()
                try {
                    java.util.concurrent.CountDownLatch(1).await()
                    error("A retired read must be interrupted")
                } catch (_: InterruptedException) { 5 }
            }
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            lane.close()
            assertEquals(5, discarded.poll(2, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(executor.submit<Boolean> { Thread.currentThread().isInterrupted }.get())
        } finally {
            lane.close()
            executor.shutdownNow()
        }
    }
}
