package app.grandvisor.tiled

import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The constructor belongs to the authenticated archive cache, across compatible
 * graph changes. It is a private clear candidate, with no publication rights. */
internal class PrebuiltCameraCut(
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val dispose: (Long) -> Boolean = NativeProgressiveDownload::close,
) {
    data class Window(val scope: Long, val network: Any, val startUs: Long, val durationUs: Long)
    data class Input(val bytes: ByteArray, val token: Any, val expiresAtMs: Long)

    private data class Staged(
        val window: Window, val owners: List<Any>, val handle: Long, val expires: Long,
        val reservation: AutoCloseable,
    )

    val owner = owners.incrementAndGet()
    private var building: Window? = null
    private var generation = 0L
    private var staged: Staged? = null
    private var expiry: ScheduledFuture<*>? = null

    /** A repeated roster observation never repeats the same preparation. */
    fun prepare(window: Window, build: () -> Triple<Long, List<Input>, AutoCloseable>?): Boolean {
        val generation = synchronized(this) {
            if (building != null || staged?.let { it.window == window && it.expires > now() } == true)
                return false
            discard()
            building = window
            this.generation
        }
        try {
            val (handle, inputs, reservation) = build() ?: return false
            val candidate = Staged(window, inputs.map { it.token }, handle,
                minOf(now() + HOLD_MS, inputs.minOf { it.expiresAtMs }), reservation)
            return synchronized(this) {
                if (this.generation != generation || candidate.expires <= now()) {
                    retire(candidate)
                    false
                } else {
                    discard()
                    staged = candidate
                    expiry = expiryExecutor.schedule({
                        synchronized(this) { if (staged === candidate) discard() }
                    }, (candidate.expires - now()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                    true
                }
            }
        } finally {
            synchronized(this) { if (building == window) building = null }
        }
    }

    /** All bits used to build the candidate came from these precise cache entries.
     * The native binder still verifies geometry, stream initialization and time. */
    @Synchronized fun adopt(window: Window, inputs: List<Any?>, bind: (Long) -> Boolean): Long {
        val candidate = staged ?: return 0L
        if (candidate.expires <= now()) {
            discard()
            return 0L
        }
        if (window != candidate.window || inputs.size != candidate.owners.size ||
            inputs.indices.any { inputs[it] !== candidate.owners[it] }) return 0L
        staged = null
        expiry?.cancel(false)
        expiry = null
        var transferred = false
        try {
            transferred = bind(candidate.handle)
            return if (transferred) candidate.handle else 0L
        } finally {
            // Foreground has already reserved the new arena budget.
            if (transferred) candidate.reservation.close() else retire(candidate)
        }
    }

    @Synchronized fun clear() {
        generation++
        discard()
    }

    private fun discard() {
        expiry?.cancel(false)
        expiry = null
        val candidate = staged
        staged = null
        if (candidate != null) retire(candidate)
    }

    private fun retire(candidate: Staged) {
        val confirmed = try { dispose(candidate.handle) }
        catch (_: RuntimeException) { false }
        catch (_: LinkageError) { false }
        if (confirmed) candidate.reservation.close()
        else Log.e("GrandVisorSingleDecoder", "A7_PREBUILD retirement=UNCONFIRMED")
    }

    companion object {
        const val HOLD_MS = 3_200L
        const val SOURCE_LIMIT = 24 * 1024 * 1024
        private val owners = AtomicLong()
        private val worker by lazy {
            java.util.concurrent.ThreadPoolExecutor(0, 1, 8, TimeUnit.SECONDS,
                java.util.concurrent.SynchronousQueue()) { task ->
                Thread(task, "GrandVisorCutPrebuild").apply { isDaemon = true }
            }
        }
        fun submit(build: () -> Unit) {
            try { worker.execute(build) } catch (_: java.util.concurrent.RejectedExecutionException) {
                // The currently admitted cut keeps its runway. Never queue a second cut.
            }
        }

        private val expiryExecutor by lazy {
            ScheduledThreadPoolExecutor(1) { task ->
                Thread(task, "GrandVisorCutExpiry").apply { isDaemon = true }
            }.apply { removeOnCancelPolicy = true }
        }
    }
}
