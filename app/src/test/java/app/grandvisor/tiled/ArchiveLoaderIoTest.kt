package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ArchiveLoaderIoTest {
    @Test fun interruptionIsIoOnlyAtLoaderBoundary() {
        val signal = InterruptedException()
        try {
            val failure = runCatching { archiveLoaderIo { throw signal } }.exceptionOrNull()
            assertTrue(failure is java.io.InterruptedIOException)
            assertSame(signal, failure?.cause)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
        val other = java.io.EOFException()
        assertSame(other, runCatching { archiveLoaderIo { throw other } }.exceptionOrNull())
        assertEquals(4, archiveLoaderIo { 4 })
    }

    @Test fun cancelledWorkerDoesNotInterruptNextEditOnSameThread() {
        try {
            for (signal in listOf(InterruptedException(), java.util.concurrent.CancellationException(),
                java.io.InterruptedIOException())) {
                assertTrue(archivePreparationCancelled(java.util.concurrent.ExecutionException(signal), signal))
                assertFalse(Thread.currentThread().isInterrupted)
            }
            val timeout = java.net.SocketTimeoutException()
            assertFalse(archivePreparationCancelled(timeout, timeout))
            val direct = InterruptedException()
            assertTrue(archivePreparationCancelled(direct, direct))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }
}
