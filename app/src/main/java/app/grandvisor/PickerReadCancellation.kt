package app.grandvisor

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.Call

/**
 * Own only OkHttp calls made by one blocking picker read. Thread interruption
 * alone cannot wake an OkHttp response body blocked waiting for socket data.
 * The reader still owns DataSource.close(), byte disposal and permit retirement.
 */
internal object PickerReadCancellation {
    private class Owner(private val job: Job) {
        private val calls = mutableListOf<Call>()
        @Volatile private var retired = false
        val cancelled get() = retired || job.isCancelled

        fun attach(call: Call) {
            synchronized(this) {
                if (!cancelled) {
                    calls.add(call)
                    return
                }
            }
            // Cancellation won the race with Call.Factory.newCall.
            call.cancel()
        }

        fun retire() {
            val active = synchronized(this) {
                retired = true
                calls.toList().also { calls.clear() }
            }
            // Never invoke client callbacks while holding the owner's lock.
            for (call in active) call.cancel()
        }

        fun finished() {
            // runInterruptible may wake and unwind before the sibling on IO.
            // Keep ownership until cancellation has reached every attached call.
            if (job.isCancelled) retire() else synchronized(this) { calls.clear() }
        }
    }

    private val current = ThreadLocal<Owner>()

    fun attach(call: Call): Call {
        if (MediaRequestRole.current() == PlanVRequestRole.SPECULATIVE) current.get()?.attach(call)
        return call
    }

    fun cancelled() = current.get()?.cancelled == true

    suspend fun <T> read(retirementDispatcher: CoroutineDispatcher = Dispatchers.IO,
                         block: () -> T): T = coroutineScope {
        val owner = Owner(coroutineContext.job)
        val retirement = launch(retirementDispatcher, start=CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { owner.retire() }
        }
        try {
            runInterruptible {
                val previous = current.get()
                current.set(owner)
                try { block() } finally {
                    owner.finished()
                    if (previous == null) current.remove() else current.set(previous)
                }
            }
        } finally {
            retirement.cancel()
        }
    }
}
