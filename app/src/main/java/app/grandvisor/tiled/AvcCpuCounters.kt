package app.grandvisor.tiled

import android.os.Debug
import java.util.function.LongSupplier

/** One playback attempt. Only CPU on the calling thread is attributed.
 * Neither EGL time measures GPU work. Codec execution and waits are excluded.
 * Counters include failed attempts and are published when each operation exits. */
internal class AvcCpuCounters(private val clock: LongSupplier = LongSupplier { Debug.threadCpuTimeNanos() }) {
    companion object {
        const val EXTRACT = 0
        const val PACK = 1
        const val UNPACK = 2
        const val I420 = 3
        const val RENDER = 4
        const val SWAP = 5
    }

    private val ns = LongArray(6)
    private val calls = LongArray(6)
    private var available = true
    private var textureBytes = 0L
    private var textureUploads = 0L
    private var textureReuses = 0L

    data class Snapshot(
        val available: Boolean,
        val extractNs: Long, val packNs: Long, val unpackNs: Long,
        val i420Ns: Long, val renderNs: Long, val swapNs: Long,
        val extractCalls: Long, val packCalls: Long, val unpackCalls: Long,
        val i420Calls: Long, val renderCalls: Long, val swapCalls: Long,
        val textureBytes: Long = 0L, val textureUploads: Long = 0L, val textureReuses: Long = 0L,
    )

    internal fun now(): Long = clock.asLong

    // Decode and presentation run concurrently. Only lock the counter update,
    // never a measured operation or the clock reads on either worker.
    @Synchronized
    internal fun record(stage: Int, start: Long, end: Long) {
        calls[stage]++
        if (start < 0L || end < start) available = false
        else ns[stage] += end - start
    }

    @Synchronized
    fun recordTextures(bytes: Long, uploads: Int, reuses: Int) {
        textureBytes += bytes
        textureUploads += uploads
        textureReuses += reuses
    }

    @Synchronized
    fun snapshot() = Snapshot(available,
        ns[EXTRACT], ns[PACK], ns[UNPACK], ns[I420], ns[RENDER], ns[SWAP],
        calls[EXTRACT], calls[PACK], calls[UNPACK], calls[I420], calls[RENDER], calls[SWAP],
        textureBytes, textureUploads, textureReuses)
}

/** Disabled diagnostics cost one null check. No clock, counter or lambda allocation. */
internal inline fun <T> AvcCpuCounters?.measureCpu(stage: Int, operation: () -> T): T {
    if (this == null) return operation()
    val start = now()
    return try { operation() } finally { record(stage, start, now()) }
}
