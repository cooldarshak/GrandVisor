package app.grandvisor

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel

internal class LiveRecordingAdmissionException : IOException("Live recording command queue full or retired; reconnect required")

/** A single consumer executes commands in FIFO order, including registration
 * barriers. Item and serialized-character budgets include the running command.
 * No lock is held while executing commands or completing their callbacks. */
internal class OrderedLiveRecordingInbox(
    private val maxItems: Int = 128,
    private val maxChars: Long = 8L * 1024 * 1024,
    private val nowNs:()->Long=System::nanoTime,
) {
    init { require(maxItems > 0 && maxChars > 0L) }
    private data class Command(val weight: Long,val enqueuedNs:Long,val action: () -> Unit, val discard: () -> Unit)
    private val commands = ArrayDeque<Command>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var items = 0
    private var chars = 0L
    private var closed = false
    private var peakItems=0
    private var peakChars=0L
    private var admitted=0L
    private var rejected=0L
    private var maxQueueNs=0L
    private var maxServiceNs=0L
    private var completed=0L

    fun offer(weight: Long, action: () -> Unit): Boolean = admit(weight, {}, action)

    private fun admit(weight: Long, discard: () -> Unit, action: () -> Unit): Boolean {
        require(weight >= 0L)
        synchronized(this) {
            if (closed || items >= maxItems || weight > maxChars - chars) {rejected++;return false}
            items++;chars+=weight
            commands.addLast(Command(weight,nowNs(),action,discard))
            peakItems=maxOf(peakItems,items);peakChars=maxOf(peakChars,chars)
            admitted++
        }
        // Even an undispatched/unconfined receiver must not execute user
        // work under the admission monitor. FIFO order is established above.
        wake.trySend(Unit)
        return true
    }

    suspend fun <T> call(weight: Long, action: () -> T): T {
        val result = CompletableDeferred<T>()
        if (!admit(weight, { result.completeExceptionally(LiveRecordingAdmissionException()) }) {
            if (result.isActive) {
                try { result.complete(action()) }
                catch (failure: Exception) { result.completeExceptionally(failure) }
            }
        }) throw LiveRecordingAdmissionException()
        try { return result.await() }
        finally { result.cancel() }
    }

    @Synchronized private fun consumed(command: Command,started:Long?=null) {
        check(items>0&&chars>=command.weight)
        items--;chars-=command.weight
        if(started!=null){
            maxQueueNs=maxOf(maxQueueNs,(started-command.enqueuedNs).coerceAtLeast(0L))
            maxServiceNs=maxOf(maxServiceNs,(nowNs()-started).coerceAtLeast(0L));completed++
        }
    }

    suspend fun consume() {
        try {
            while (true) {
                val command = synchronized(this) {
                    commands.removeFirstOrNull() ?: if (closed) return else null
                }
                if (command == null) {
                    wake.receiveCatching()
                    continue
                }
                val started=nowNs()
                try { command.action() }
                finally { consumed(command,started) }
            }
        } finally {
            finish()
            while (true) {
                val pending = synchronized(this) { commands.removeFirstOrNull() } ?: break
                try { pending.discard() }
                finally { consumed(pending) }
            }
        }
    }

    @Synchronized fun fields()=" recordingItems=$items recordingChars=$chars recordingPeakItems=$peakItems recordingPeakChars=$peakChars recordingAdmitted=$admitted recordingRejected=$rejected recordingCompleted=$completed recordingMaxQueueNs=$maxQueueNs recordingMaxServiceNs=$maxServiceNs"

    /** Stop accepting and discard queued work, without releasing the running owner's budget. */
    fun abortPending() {
        val abandoned = synchronized(this) {
            closed = true
            commands.toList().also { commands.clear() }
        }
        wake.close()
        abandoned.forEach { pending ->
            try { pending.discard() }
            finally { consumed(pending) }
        }
    }

    // Graceful retirement rejects new admission but drains accepted commands.
    fun finish() {
        synchronized(this){closed=true}
        // Wake suspended receivers outside the admission monitor.
        wake.close()
    }
}
