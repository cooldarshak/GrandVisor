package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class AvcPresentationPipeTest {
    @Test(timeout = 5000) fun catchUpDrawsNewestDueRowAfterOneAudioSample() {
        val pipe = AvcPresentationPipe<Long> { true }
        val filled = CountDownLatch(1)
        val dropped = mutableListOf<Long>()
        val drawn = mutableListOf<Long>()
        val sampled = mutableListOf<Long>()
        val returned = mutableListOf<Long>()
        pipe.runLatest({
            (0L..260_000L step 20_000L).forEach(pipe::submit)
            filled.countDown()
            pipe.reclaim(1, { false }, returned::add)
        }, timeUs = { it }, positionUs = {
            assertTrue(filled.await(2, TimeUnit.SECONDS))
            sampled.add(it)
            if (it == 0L) 254_000L else it
        }, superseded = { dropped.add(it) }) { row, position ->
            assertTrue(AvcProgrammeClock.inFrame(position, row, 60_000L))
            drawn.add(row)
        }
        assertEquals(listOf(0L, 260_000L), sampled)
        assertEquals(listOf(240_000L, 260_000L), drawn)
        assertEquals((0L..220_000L step 20_000L).toList(), dropped)
        assertEquals((0L..260_000L step 20_000L).toList(), returned)
    }

    @Test(timeout = 5000) fun producerDecodesAheadWithoutReusingThePresentedRow() {
        val pipe = AvcPresentationPipe<Int> { true }
        val second = CountDownLatch(1)
        val recycled = mutableListOf<Int>()
        val observed = mutableListOf<Int>()
        val renderer = Thread.currentThread()
        pipe.run({
            assertNotSame(renderer, Thread.currentThread())
            pipe.submit(1)
            pipe.reclaim(2, { false }) { recycled.add(it) }
            pipe.submit(2)
            second.countDown()
            pipe.reclaim(2, { true }) { recycled.add(it) }
            assertEquals(listOf(1,2), recycled)
            pipe.submit(3)
        }) { value ->
            assertSame(renderer, Thread.currentThread())
            if (value == 1) {
                assertTrue(second.await(2,TimeUnit.SECONDS))
                assertTrue(recycled.isEmpty())
            }
            observed.add(value)
        }
        assertEquals(listOf(1,2,3), observed)
        assertFalse(pipe.running())
    }

    @Test(timeout = 5000) fun rendererFailureReleasesBlockedProducerBeforeTeardown() {
        val stopped = AtomicBoolean()
        val pipe = AvcPresentationPipe<Int> { true }
        val fault = IllegalStateException("surface")
        val seen = assertThrows(IllegalStateException::class.java) {
            pipe.run({
                try {
                    pipe.submit(1)
                    pipe.reclaim(1, { true }) { fail() }
                } finally { stopped.set(true) }
            }) { throw fault }
        }
        assertSame(fault, seen)
        assertTrue(stopped.get())
        assertFalse(pipe.running())
    }

    @Test(timeout = 5000) fun decoderFaultCannotBeReportedAsCleanEnd() {
        val pipe = AvcPresentationPipe<Int> { true }
        val fault = IllegalArgumentException("timeline")
        val seen = assertThrows(IllegalArgumentException::class.java) {
            pipe.run({ throw fault }) { fail() }
        }
        assertSame(fault, seen)
        assertFalse(pipe.running())
    }

    @Test(timeout = 5000) fun rendererAbortInterruptsReadWaitBeforeRetiringDecoder() {
        val pipe = AvcPresentationPipe<Int> { true }
        val waitingForRead = CountDownLatch(1)
        val interrupted = AtomicBoolean()
        val retired = AtomicBoolean()
        val failure = IllegalStateException("surface retired")
        val actual = assertThrows(IllegalStateException::class.java) {
            pipe.run({
                try {
                    pipe.submit(1)
                    waitingForRead.countDown()
                    CountDownLatch(1).await(2, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted.set(true)
                } finally {
                    retired.set(true)
                }
            }) {
                assertTrue(waitingForRead.await(2, TimeUnit.SECONDS))
                throw failure
            }
        }
        assertSame(failure, actual)
        assertTrue(interrupted.get())
        assertTrue(retired.get())
    }
}
