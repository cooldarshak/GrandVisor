package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class ProducerRetirementTest {
    @Test fun retirementWaitsForAttachedProducerAndRejectsReplacement() {
        val owner = ProducerRetirement()
        val released = AtomicInteger()
        assertTrue(owner.attach())
        owner.retire { released.incrementAndGet() }
        assertTrue(owner.closed)
        assertEquals(0, released.get())
        assertFalse(owner.attach())
        owner.detach()
        owner.detach()
        owner.retire { released.incrementAndGet() }
        assertEquals(1, released.get())
    }

    @Test fun racingRetirementAndDetachRetireExactlyOnce() {
        repeat(200) {
            val owner = ProducerRetirement()
            val released = AtomicInteger()
            val go = CountDownLatch(1)
            assertTrue(owner.attach())
            val detach = Thread { go.await(); owner.detach() }
            val retire = Thread { go.await(); owner.retire { released.incrementAndGet() } }
            detach.start(); retire.start(); go.countDown()
            detach.join(); retire.join()
            assertEquals(1, released.get())
            assertFalse(owner.attach())
        }
    }

    @Test fun queuedOverlayRetryCannotAcquireRetiredQueueAndActiveCanvasRetiresExactlyOnce() {
        val owner = ProducerRetirement()
        var releases = 0
        // The producer has not acquired a Canvas yet; a queued retry owns nothing.
        owner.retire { releases++ }
        assertEquals(1, releases)
        assertFalse(owner.attach())
        owner.detach()
        assertEquals(1, releases)
        val active = ProducerRetirement()
        assertTrue(active.attach())
        active.retire { releases++ }
        assertEquals(1, releases)
        // Main finally runs even when lock/draw/unlock throws.
        active.detach()
        assertEquals(2, releases)
        assertFalse(active.attach())
    }

    @Test fun neverAttachedRetiresImmediately() {
        val owner = ProducerRetirement()
        var released = false
        owner.retire { released = true }
        assertTrue(released)
        assertFalse(owner.attach())
    }
}
