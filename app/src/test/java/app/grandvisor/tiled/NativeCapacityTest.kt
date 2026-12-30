package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class NativeCapacityTest {
    @Test fun interruptedBackoffReleasesBothLocksAndRestoresOriginalOrder() {
        val arena = java.util.concurrent.locks.ReentrantLock()
        val owner = java.util.concurrent.locks.ReentrantLock()
        arena.lock()
        owner.lock()
        try {
            assertThrows(InterruptedException::class.java) {
                NativeClearArchiveBridge.yieldEmptyArena(arena, owner) {
                    assertFalse(arena.isLocked)
                    assertFalse(owner.isLocked)
                    throw InterruptedException()
                }
            }
            assertEquals(1, arena.holdCount)
            assertEquals(1, owner.holdCount)
        } finally {
            owner.unlock()
            arena.unlock()
        }
    }

    @Test fun transferAndWorkerRetriesShareOneDeadline() {
        fun left(spent: Long) = NativeClearArchiveBridge.workerRemainingMs(100, 100 + spent, 5000)
        assertEquals(5000L, left(0))
        assertEquals(4620L, left(380_000_000))
        assertEquals(1L, left(4_999_999_999))
        assertEquals(0L, left(5_000_000_000))
        assertEquals(0L, left(-1))
    }

    @Test fun returnBeforeRegistrationStillPermitsRecheck() {
        val signal = NativeStitchingEngine.Capacity()
        val seen = signal.version()
        signal.returned()
        assertTrue(signal.awaitChange(seen, 0L, true) { true })
        assertFalse(signal.awaitChange(seen, 0L, false) { true })
        assertFalse(signal.awaitChange(signal.version(), 0L, true) { true })
    }

    @Test fun seekAndCapacityWakeParkedOwnerIndependently() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            for (cancel in listOf(true, false)) {
                val signal = NativeStitchingEngine.Capacity()
                val parked = CountDownLatch(1)
                val current = AtomicBoolean(true)
                val result = executor.submit<Boolean> {
                    signal.awaitChange(0L, TimeUnit.SECONDS.toNanos(30), true) {
                        parked.countDown()
                        current.get()
                    }
                }
                assertTrue(parked.await(3, TimeUnit.SECONDS))
                if (cancel) {
                    current.set(false)
                    signal.recheckOwners()
                } else signal.returned()
                assertEquals(!cancel, result.get(3, TimeUnit.SECONDS))
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
