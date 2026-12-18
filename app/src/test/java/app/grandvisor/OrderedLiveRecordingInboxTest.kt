package app.grandvisor

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class OrderedLiveRecordingInboxTest {
    @Test fun slowDiskDoesNotHoldAdmissionLockAndBudgetIncludesInFlight() = runBlocking {
        val inbox = OrderedLiveRecordingInbox(2, 8)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        assertTrue(inbox.offer(4) { started.countDown(); check(release.await(5, TimeUnit.SECONDS)) })
        val worker = launch(Dispatchers.IO) { inbox.consume() }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(inbox.offer(4) {})
            assertFalse(inbox.offer(1) {})
        } finally {
            release.countDown()
            inbox.finish()
            worker.join()
        }
        assertFalse(inbox.offer(0) {})
    }

    @Test fun prefixBarrierIsOrderedWithAppendAndFlush() = runBlocking {
        val inbox = OrderedLiveRecordingInbox()
        val file = java.io.File.createTempFile("pitwall-ordered", ".txt")
        try {
            val worker = launch(Dispatchers.IO) { inbox.consume() }
            try {
                assertTrue(inbox.offer(1) { file.appendText("a") })
                val cut = inbox.call(0) { file.inputStream().use { it.readBytes().decodeToString() } }
                assertEquals("a",cut)
                assertTrue(inbox.offer(1) { file.appendText("b") })
                assertEquals("ab",inbox.call(0) { file.readText() })
            } finally { inbox.finish(); worker.join() }
        } finally { file.delete() }
    }

    @Test fun cancelledQueuedRegistrationDoesNotRun() = runBlocking {
        val inbox = OrderedLiveRecordingInbox()
        var registered = false
        val caller = launch(start=CoroutineStart.UNDISPATCHED) { inbox.call(0) { registered=true } }
        caller.cancelAndJoin()
        inbox.finish()
        inbox.consume()
        assertFalse(registered)
    }

    @Test fun runningCommandCanAdmitAnotherCommandWithoutDeadlock() = runBlocking {
        val inbox = OrderedLiveRecordingInbox(3, 8)
        val seen = mutableListOf<Int>()
        assertTrue(inbox.offer(1) {
            seen.add(1)
            check(inbox.offer(1) { seen.add(3); inbox.finish() })
        })
        assertTrue(inbox.offer(1) { seen.add(2) })
        withTimeout(5_000) { inbox.consume() }
        assertEquals(listOf(1, 2, 3), seen)
    }

    @Test fun unconfinedConsumerCannotRunCallbackUnderAdmissionMonitor() = runBlocking {
        val inbox=OrderedLiveRecordingInbox()
        val worker=launch(Dispatchers.Unconfined) { inbox.consume() }
        var executed=false
        assertTrue(inbox.offer(1) {
            check(!Thread.holdsLock(inbox))
            executed=true
            inbox.finish()
        })
        worker.join()
        assertTrue(executed)
    }

    @Test fun timedOutRetirementDiscardsQueuedDiskWritesAndRegistration() = runBlocking {
        val inbox = OrderedLiveRecordingInbox(4, 32)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val file = java.io.File.createTempFile("pitwall-retire", ".txt")
        val worker = launch(Dispatchers.IO) { inbox.consume() }
        try {
            assertTrue(inbox.offer(1) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                file.appendText("a")
            })
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(inbox.offer(1) { file.appendText("b") })
            val registration = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { inbox.call(0) { file.readText() } }
            }
            inbox.abortPending()
            assertTrue(registration.await().exceptionOrNull() is LiveRecordingAdmissionException)
            assertFalse(inbox.offer(1) {})
            assertTrue(inbox.fields().contains("recordingItems=1 "))
            release.countDown()
            worker.join()
            assertEquals("a", file.readText())
            assertTrue(inbox.fields().contains("recordingItems=0 "))
        } finally {
            release.countDown()
            inbox.abortPending()
            worker.join()
            file.delete()
        }
    }

    @Test fun failedBarrierDoesNotPreventRetirementOrNextCommand() = runBlocking {
        val inbox=OrderedLiveRecordingInbox()
        val worker=launch(Dispatchers.IO) { inbox.consume() }
        try {
            val error=runCatching { inbox.call(0) { throw IOException("test disk failure") } }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(42,inbox.call(0) { 42 })
        } finally { inbox.finish(); worker.join() }
    }
}
