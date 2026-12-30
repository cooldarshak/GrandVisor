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
    data class Lane(val label: String, val initDigest: String, val discontinuity: Int, val height: Int)
    data class Window(val scope: Long, val network: Any, val startUs: Long, val durationUs: Long,
                      val incumbents: Int = 0, val lanes: List<Lane> = emptyList())
    data class Input(val bytes: ByteArray, val token: Any, val expiresAtMs: Long)

    private data class Staged(
        val window: Window, val owners: List<Any>, val handle: Long, val expires: Long,
        val reservation: AutoCloseable,
    )

    val owner = owners.incrementAndGet()
    private var building: Window? = null
    private var generation = 0L
    private val staged = linkedMapOf<Window, Staged>()
    private val expiry = mutableMapOf<Window, ScheduledFuture<*>>()
    enum class Miss { EMPTY, WINDOW, SHAPE, OWNER, BIND, RETIRED }

    @Synchronized fun contains(window: Window) = (staged[window]?.expires ?: Long.MIN_VALUE) > now()

    // Do not evict a verified window on a memory, geometry or cache
    // miss. Release the native slot only at the last possible moment.
    @Synchronized fun makeRoom(window: Window): Boolean {
        if (building != window || generation != buildingGeneration) return false
        val slots = if (app.grandvisor.CameraDeliveryPolicy.TWO_WINDOWS) 2 else 1
        if (staged.size >= slots) {
            val victim = staged.keys.firstOrNull { it.incumbents != window.incumbents || it.lanes != window.lanes }
                ?: staged.keys.minBy { it.startUs }
            discard(victim)
        }
        return true
    }
    private var buildingGeneration = -1L

    fun prepare(window: Window, build: () -> Triple<Long, List<Input>, AutoCloseable>?): Boolean {
        val ticket = synchronized(this) {
            if (building != null || contains(window)) return false
            staged.values.filter { it.expires <= now() }.forEach { discard(it.window) }
            buildingGeneration = generation
            building = window
            generation
        }
        try {
            val (handle, inputs, reservation) = build() ?: return false
            val candidate = Staged(window, inputs.map { it.token }, handle,
                minOf(now() + HOLD_MS, inputs.minOf { it.expiresAtMs }), reservation)
            return synchronized(this) {
                if (generation != ticket || candidate.expires <= now() || !makeRoom(window)) {
                    retire(candidate)
                    false
                } else {
                    staged[window] = candidate
                    expiry[window] = expiryExecutor.schedule({
                        synchronized(this) { if (staged[window] === candidate) discard(window) }
                    }, (candidate.expires - now()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                    true
                }
            }
        } finally {
            synchronized(this) { building = null }
        }
    }

    fun adopt(window: Window, inputs: List<Any?>, miss: (Miss) -> Unit = {}, bind: (Long) -> Boolean): Long {
        fun reject(reason: Miss): Long { miss(reason); return 0L }
        val (candidate, ticket) = synchronized(this) {
            val item = staged[window] ?: return reject(when {
                staged.isEmpty() -> Miss.EMPTY
                staged.keys.any { it.copy(incumbents=window.incumbents, lanes=window.lanes) == window } -> Miss.SHAPE
                else -> Miss.WINDOW
            })
            if (item.expires <= now()) {
                discard(window)
                return reject(Miss.RETIRED)
            }
            if (inputs.size != item.owners.size) return reject(Miss.SHAPE)
            if (inputs.indices.any { inputs[it] !== item.owners[it] }) return reject(Miss.OWNER)
            staged.remove(window)
            expiry.remove(window)?.cancel(false)
            item to generation
        }
        var transferred = false
        try {
            if (!bind(candidate.handle)) return reject(Miss.BIND)
            transferred = synchronized(this) { generation == ticket && candidate.expires > now() }
            return if (transferred) candidate.handle else reject(Miss.RETIRED)
        } finally {
            if (transferred) candidate.reservation.close() else retire(candidate)
        }
    }

    @Synchronized fun clear() {
        generation++
        staged.keys.toList().forEach(::discard)
    }

    private fun discard(window: Window) {
        expiry.remove(window)?.cancel(false)
        staged.remove(window)?.let(::retire)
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
