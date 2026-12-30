package app.grandvisor

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class A12QualityRestoreTest {
    @Test fun releaseWaitsForSeekAndReceiverAndChecksIdentityAgain() = runBlocking {
        val feed = Any()
        val receiver = Any()
        val lease = A12QualityRestore(feed, receiver, 7)
        val seeking = MutableStateFlow(true)
        val busy = MutableStateFlow(true)
        var version = 7L
        fun current() = lease.belongsTo(feed,receiver,version)
        val waiting = async(start=CoroutineStart.UNDISPATCHED) { lease.ready(seeking,busy,::current) }
        seeking.value = false
        yield()
        assertFalse(waiting.isCompleted)
        busy.value = false
        assertTrue(waiting.await())
        assertFalse(lease.belongsTo(Any(),receiver,version))
        assertFalse(lease.belongsTo(feed,Any(),version))
        busy.value = true
        val stale = async(start=CoroutineStart.UNDISPATCHED) { lease.ready(seeking,busy,::current) }
        version++
        busy.value = false
        assertFalse(stale.await())
    }

    @Test fun timeoutDoesNotTransferAnOverrideToAnotherOwner() = runBlocking {
        val feed = Any()
        val lease = A12QualityRestore(feed,null,1)
        assertFalse(lease.ready(MutableStateFlow(false),MutableStateFlow(true),{true},5))
        assertFalse(lease.belongsTo(feed,Any(),1))
        assertTrue(lease.belongsTo(feed,null,1))
    }
}
