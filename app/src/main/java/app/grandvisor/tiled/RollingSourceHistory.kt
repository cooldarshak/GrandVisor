package app.grandvisor.tiled

import android.net.Uri
import android.os.SystemClock
import app.grandvisor.DefaultNetworkEpoch
import app.grandvisor.DefaultNetworkEpochReducer
import java.security.MessageDigest
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Verified current and preceding source groups for an authorized rolling producer. The next
 * producer can reuse exact, still-published compressed bytes. Its normal
 * track, alignment and protection proofs still govern the output. */
internal class RollingSourceHistory(
    private val authority: RollingFeedAuthority,
    private val reserve: (Long) -> AutoCloseable?,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val network: () -> DefaultNetworkEpochReducer.Snapshot = DefaultNetworkEpoch::snapshot,
) : AutoCloseable {
    data class Key(
        val manifest: String, val rendition: String,
        val media: Uri, val mediaOffset: Long, val mediaLength: Long,
        val init: Uri, val initOffset: Long, val initLength: Long,
        val startUs: Long, val durationUs: Long, val period: Long,
    ) {
        override fun toString() = "RollingSourceKey(startUs=$startUs,durationUs=$durationUs)"
    }

    class Body(val bytes: ByteArray, val initId: String, val expiresAtMs: Long)
    private class Entry(val lease: HeapFragmentLease, val initId: String, val expiresAtMs: Long)
    // A subset can drop removed media independently, but the original
    // admission stays charged until every retained input is released.
    private class Reservation(private val budget: AutoCloseable) : AutoCloseable {
        private var owners = 1
        @Synchronized fun retain(): Reservation {
            check(owners > 0)
            owners++
            return this
        }
        override fun close() {
            if (synchronized(this) { --owners == 0 }) budget.close()
        }
    }
    private class Window(
        val network: DefaultNetworkEpochReducer.Snapshot,
        val expiresAtMs: Long,
        val entries: Map<Key, Entry>,
        val bytes: Long,
        private val reservation: Reservation,
    ) : AutoCloseable {
        private var owners = 1
        @Synchronized fun retain(): Window {
            check(owners > 0)
            owners++
            return this
        }

        fun select(manifests: Set<String>?, at: Long): Window? {
            if (manifests == null) return retain()
            val keep = entries.filter { (key, entry) -> key.manifest in manifests && at < entry.expiresAtMs }
            if (keep.isEmpty()) return null
            if (keep.size == entries.size) return retain()
            val subset = keep.mapValues { (_, entry) ->
                Entry(entry.lease.retain(), entry.initId, entry.expiresAtMs)
            }
            return Window(network, subset.values.maxOf { it.expiresAtMs }, subset,
                subset.values.sumOf { it.lease.size.toLong() }, reservation.retain())
        }

        override fun close() {
            val last = synchronized(this) { --owners == 0 }
            if (!last) return
            try { entries.values.forEach { it.lease.close() } }
            finally { reservation.close() }
        }
    }

    private val windows = linkedMapOf<Window, ScheduledFuture<*>>()
    private var closed = false

    fun inherit(previous: RollingSourceHistory, manifests: Set<String>? = null) {
        if (previous === this || !authority.matches(previous.authority)) return
        val candidates = previous.pinWindows(manifests)
        candidates.forEach { candidate -> if (!install(candidate)) candidate.close() }
    }

    private fun pinWindows(manifests: Set<String>?): List<Window> = synchronized(this) {
        if (closed) return emptyList()
        val epoch = network()
        val at = now()
        windows.keys.filter { it.network == epoch && at < it.expiresAtMs }.mapNotNull { it.select(manifests, at) }
    }

    fun read(key: Key, initId: String? = null): Body? {
        val current = synchronized(this) {
            if (closed) return null
            val epoch = network()
            val at = now()
            windows.keys.lastOrNull { window ->
                window.network == epoch && window.entries[key]?.let { entry ->
                    at < entry.expiresAtMs && (initId == null || initId == entry.initId)
                } == true
            }?.retain()
        } ?: return null
        try {
            val entry = current.entries.getValue(key)
            val bytes = entry.lease.copyBytes()
            val owned = synchronized(this) { !closed && current in windows }
            if (!owned || now() >= entry.expiresAtMs || current.network != network()) {
                bytes.fill(0)
                return null
            }
            return Body(bytes, entry.initId, entry.expiresAtMs)
        } finally { current.close() }
    }

    /** Only completed, independently verified groups reach this method.
     * Entries are exact HTTP responses with explicit freshness. Keep a
     * bounded subset rather than adding an origin request or moving a cut. */
    fun publishVerified(sources: List<Pair<Key, Body>>, sourceNetwork: DefaultNetworkEpochReducer.Snapshot) {
        if (!sourceNetwork.known || sourceNetwork != network()) return
        val at = now()
        val expiry = at + MAX_AGE_MS
        val selected = linkedMapOf<Key, Body>()
        var bytes = 0L
        for ((key, body) in sources) {
            if (key.durationUs <= 0 || body.expiresAtMs <= at || body.bytes.isEmpty() || key in selected ||
                body.bytes.size > MAX_BYTES - bytes) continue
            selected[key] = body
            bytes += body.bytes.size
        }
        if (selected.isEmpty()) return
        val reservation = reserve(bytes) ?: return
        val entries = linkedMapOf<Key, Entry>()
        var adopted = false
        try {
            for ((key, body) in selected) {
                entries[key] = Entry(HeapFragmentLease.take(body.bytes.copyOf()), body.initId,
                    minOf(body.expiresAtMs, expiry))
            }
            adopted = install(Window(sourceNetwork, entries.values.maxOf { it.expiresAtMs }, entries, bytes, Reservation(reservation)))
        } finally {
            if (!adopted) {
                try { entries.values.forEach { it.lease.close() } }
                finally { reservation.close() }
            }
        }
    }

    private fun install(next: Window): Boolean {
        val retired = synchronized(this) {
            if (closed || next in windows || next.network != network() || next.expiresAtMs <= now()) return false
            val replacements = windows.keys.filter {
                it.network != next.network || it.entries.keys == next.entries.keys
            }.toMutableList()
            val survivors = windows.keys.filterNot(replacements::contains).toMutableList()
            while (survivors.size >= 2 || survivors.sumOf { it.bytes } + next.bytes > MAX_BYTES) {
                replacements.add(survivors.removeAt(0))
            }
            replacements.forEach { windows.remove(it)?.cancel(false) }
            windows[next] = retirement.schedule({
                val expired = synchronized(this) { windows.remove(next) != null }
                if (expired) next.close()
            }, (next.expiresAtMs - now()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            replacements
        }
        retired.forEach(Window::close)
        return true
    }

    override fun close() {
        val retired = synchronized(this) {
            closed = true
            windows.values.forEach { it.cancel(false) }
            windows.keys.toList().also { windows.clear() }
        }
        retired.forEach(Window::close)
    }

    companion object {
        fun forPlayback(authority: RollingFeedAuthority, context: android.content.Context) =
            RollingSourceHistory(authority, reserve = { bytes ->
                val memory = NativeStitchingDeviceBudget.sample(context)
                if (memory == null || memory.lowMemory || NativeStitchingDeviceBudget.observePressure(memory) ||
                    app.grandvisor.MediaOriginRecovery.programmeReads.get() > 0) null
                else SpeculativeMemoryAdmission.process.tryReserve(bytes, SpeculativeMemoryAdmission.limit(memory))
            })

        private const val MAX_AGE_MS = 3_200L
        private const val MAX_BYTES = 8L * 1024 * 1024
        private val retirement by lazy {
            ScheduledThreadPoolExecutor(1) { task ->
                Thread(task, "GrandVisor rolling source retirement").apply { isDaemon = true }
            }.apply { removeOnCancelPolicy = true }
        }

        fun initializationId(bytes: ByteArray): String =
            java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
