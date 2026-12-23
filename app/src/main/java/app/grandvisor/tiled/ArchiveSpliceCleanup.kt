package app.grandvisor.tiled

import kotlinx.coroutines.asExecutor
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** Never queue retired atlases behind each other. One worker may own the
 * final release of one closed graph. Saturation falls back to caller cleanup. */
internal class ArchiveSpliceCleanup(private val executor:Executor) {
    private val busy=AtomicBoolean()
    fun retire(cleanup:(Boolean)->Unit) {
        if (busy.compareAndSet(false,true)) {
            try {
                executor.execute {
                    try { cleanup(true) } finally { busy.set(false) }
                }
                return
            } catch (_:RejectedExecutionException) {
                busy.set(false)
            }
        }
        cleanup(false)
    }

    companion object {
        val process=ArchiveSpliceCleanup(kotlinx.coroutines.Dispatchers.IO.asExecutor())
    }
}
