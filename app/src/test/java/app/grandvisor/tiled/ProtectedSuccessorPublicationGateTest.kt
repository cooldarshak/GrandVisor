package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ProtectedSuccessorPublicationGateTest {
    private fun key(owner: Any, authority: Any, group: String = "group", sequence: Long = 8L, start: Long = 9L) =
        ProtectedSuccessorPublicationGate.Key(owner, group, sequence, start, authority)
    private val yes = ProtectedSuccessorPublicationGate.PublisherResult.PUBLISHED
    private val no = ProtectedSuccessorPublicationGate.PublisherResult.NOT_PUBLISHED
    private val unknown = ProtectedSuccessorPublicationGate.PublisherResult.UNKNOWN
    private val published = ProtectedSuccessorPublicationGate.Result.PUBLISHED

    @Test fun exactIdentityAndDuplicateEof() {
        val owner = Any(); val authority = Any(); val initial = key(owner, authority)
        val gate = ProtectedSuccessorPublicationGate(initial); val count = AtomicInteger()
        for (other in listOf(key(Any(), authority), key(owner, Any()), key(owner, authority, "other"),
            key(owner, authority, sequence = 9), key(owner, authority, start = 10))) {
            assertEquals(ProtectedSuccessorPublicationGate.Result.IDENTITY_MISMATCH, gate.attempt(other) { count.incrementAndGet(); yes })
        }
        assertEquals(published, gate.attempt(key(owner, authority)) { count.incrementAndGet(); yes })
        assertEquals(ProtectedSuccessorPublicationGate.Result.ALREADY_PUBLISHED, gate.attempt(initial) { count.incrementAndGet(); yes })
        assertEquals(1, count.get())
    }

    @Test fun failedBeforePublicationAllowsFallbackButUnknownNeverDoes() {
        val id = key(Any(), Any()); val gate = ProtectedSuccessorPublicationGate(id)
        assertEquals(ProtectedSuccessorPublicationGate.Result.RETRYABLE, gate.attempt(id) { no })
        assertEquals(published, gate.attempt(id) { yes })
        val uncertain = ProtectedSuccessorPublicationGate(id)
        assertEquals(ProtectedSuccessorPublicationGate.Result.UNCERTAIN, uncertain.attempt(id) { unknown })
        assertEquals(ProtectedSuccessorPublicationGate.Result.UNCERTAIN, uncertain.attempt(id) { fail("must not publish"); yes })
        val failed = ProtectedSuccessorPublicationGate(id)
        assertThrows(IllegalStateException::class.java) { failed.attempt(id) { error("outcome unknown") } }
        assertEquals(ProtectedSuccessorPublicationGate.Result.UNCERTAIN, failed.attempt(id) { yes })
    }

    @Test fun invalidationBlocksFutureButNeverRetractsPublished() {
        val id = key(Any(), Any()); val invalid = ProtectedSuccessorPublicationGate(id)
        invalid.invalidate()
        assertEquals(ProtectedSuccessorPublicationGate.Result.INVALIDATED, invalid.attempt(id) { yes })
        val done = ProtectedSuccessorPublicationGate(id)
        assertEquals(published, done.attempt(id) { yes }); done.invalidate()
        assertEquals(ProtectedSuccessorPublicationGate.Result.ALREADY_PUBLISHED, done.attempt(id) { yes })
    }

    @Test fun reentrantAttemptIsBusyAndReentrantRevocationIsHonoured() {
        val id = key(Any(), Any()); val gate = ProtectedSuccessorPublicationGate(id)
        assertEquals(ProtectedSuccessorPublicationGate.Result.INVALIDATED, gate.attempt(id) {
            assertEquals(ProtectedSuccessorPublicationGate.Result.BUSY, gate.attempt(id) { fail("reentrant publication"); yes })
            gate.invalidate(); no
        })
        assertEquals(ProtectedSuccessorPublicationGate.Result.INVALIDATED, gate.attempt(id) { yes })
    }

    @Test fun simultaneousEarlyAndEofHaveOneWinner() {
        val id = key(Any(), Any()); val gate = ProtectedSuccessorPublicationGate(id)
        val threads = Executors.newFixedThreadPool(2); val start = CountDownLatch(1); val calls = AtomicInteger()
        try {
            val jobs = (1..2).map { threads.submit<ProtectedSuccessorPublicationGate.Result> {
                start.await(); gate.attempt(id) { calls.incrementAndGet(); yes }
            } }
            start.countDown()
            val outcomes = jobs.map { it.get(3, TimeUnit.SECONDS) }.toSet()
            assertEquals(setOf(published, ProtectedSuccessorPublicationGate.Result.ALREADY_PUBLISHED), outcomes)
            assertEquals(1, calls.get())
        } finally { threads.shutdownNow() }
    }
}
