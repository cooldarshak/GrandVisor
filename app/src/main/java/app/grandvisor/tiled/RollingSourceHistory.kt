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
        val a13: Any? = null,
        val camera: String? = null,
        val relativeUs: Long = 0,
        val height: Int = 0,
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
                subset.values.sumOf { it.lease.size.toLong() }, reservation.retain(), a13, camera, relativeUs, height)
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

    @Synchronized fun hasA13(token: Any, key: Key, initId: String): Boolean =
        windows.keys.any { it.a13 === token && it.network == network() &&
            it.entries[key]?.let { entry -> entry.initId == initId && entry.expiresAtMs > now() } == true }

    @Synchronized fun a13Bytes(token: Any): Long =
        windows.keys.filter { it.a13 === token && it.network == network() && it.expiresAtMs > now() }.sumOf { it.bytes }

    @Synchronized fun a13Coverage(token: Any, positionMs: Long): Map<String, Pair<Int, Boolean>> {
        val at = now()
        val epoch = network()
        val result = mutableMapOf<String, Pair<Int, Boolean>>()
        windows.keys.filter { it.a13 === token && it.network == epoch && it.expiresAtMs > at }
            .groupBy { it.camera to it.height }.forEach { (camera, values) ->
                val label = camera.first ?: return@forEach
                val times = values.associate { it.relativeUs to it.entries.keys.single().durationUs }
                val (here, next) = app.grandvisor.A13WarmPolicy.coverage(positionMs, times)
                if (here) result[label] = camera.second to next
            }
        return result
    }

    fun stopA13(token: Any) = retireA13(token) { true }

    // Use the three indexed starts, including short final segments and
    // variable-duration DASH/HLS parents. Never compare clocks across feeds.
    fun advanceA13(token: Any, manifest: String, starts: Set<Long>) =
        retireA13(token) { key -> key.manifest == manifest && key.startUs !in starts }

    private fun retireA13(token: Any, stale: (Key) -> Boolean) {
        val retired = synchronized(this) {
            windows.keys.filter { window ->
                window.a13 === token && (window.network != network() || window.entries.keys.any(stale))
            }.also { old -> old.forEach { windows.remove(it)?.cancel(false) } }
        }
        retired.forEach(Window::close)
    }

    // Exact encrypted responses only. A successor must still verify the init
    // identity, protection metadata and every sample through normal capture.
    fun publishA13(token: Any, key: Key, body: Body, epoch: DefaultNetworkEpochReducer.Snapshot, init: ByteArray,
                   label: String, relativeUs: Long, height: Int) {
        if (!epoch.known || epoch != network() || key.durationUs <= 0 || body.initId.isEmpty() ||
            body.bytes.isEmpty() || body.bytes.size > MAX_BYTES || body.expiresAtMs <= now()) return
        if (initializationId(init) != body.initId) return
        // This parser validates the actual CBCS sample layout and erases
        // temporary sample/IV copies. Nothing is decrypted or persisted.
        ProtectedHevcCmafSampleExtractor.forEachSample(init, body.bytes, setOf(0)) { _, _ -> }
        storeA13(token, key, body, epoch, label, relativeUs, height)
    }

    // Only confirmed clear HLS owners call this path. Verify both init and
    // the complete fragment before retaining any bytes in the route history.
    fun publishClearA13(token: Any, key: Key, body: Body, epoch: DefaultNetworkEpochReducer.Snapshot, init: ByteArray,
                        label: String, relativeUs: Long, height: Int) {
        if (!epoch.known || epoch != network() || key.durationUs <= 0 || body.bytes.isEmpty() ||
            body.bytes.size > MAX_BYTES || body.expiresAtMs <= now() || initializationId(init) != body.initId) return
        val header = CmafBoxInspector.inspect(init)
        val track = header.tracks.singleOrNull() ?: return
        if (header.errors.isNotEmpty() || track.encrypted || track.trackEncryption != null ||
            track.handler != "vide" || track.sampleEntry !in setOf("hev1", "hvc1")) return
        val proof = HevcClearCmafGridComposer.InspectedMedia.inspect(body.bytes, header).reportFor(body.bytes, header)
        val fragment = proof.fragments.singleOrNull() ?: return
        if (proof.errors.isNotEmpty() || !fragment.timingComplete || fragment.sampleEncryptionBoxPresent ||
            fragment.sampleAuxiliaryOffsetsPresent || fragment.sampleAuxiliarySizesPresent ||
            fragment.sampleGroupEncryptionPresent) return
        storeA13(token, key, body, epoch, label, relativeUs, height)
    }

    private fun storeA13(token: Any, key: Key, body: Body, epoch: DefaultNetworkEpochReducer.Snapshot,
                         label: String, relativeUs: Long, height: Int) {
        val size = body.bytes.size.toLong()
        val reservation = reserve(size) ?: return
        val expiry = minOf(body.expiresAtMs, now() + 15_000L)
        val lease = try { HeapFragmentLease.take(body.bytes.copyOf()) }
            catch (t: Throwable) { reservation.close(); throw t }
        val window = Window(epoch, expiry, mapOf(key to Entry(lease, body.initId, expiry)),
            size, Reservation(reservation), token, label, relativeUs, height)
        if (!install(window)) window.close()
    }

    private fun install(next: Window): Boolean {
        val retired = synchronized(this) {
            if (closed || next in windows || next.network != network() || next.expiresAtMs <= now()) return false
            val replacements = windows.keys.filter {
                it.network != next.network || it.expiresAtMs <= now() ||
                    it.entries.keys == next.entries.keys && (next.a13 == null || it.a13 != null)
            }.toMutableList()
            val survivors = windows.keys.filterNot(replacements::contains).toMutableList()
            if (next.a13 != null) {
                // Speculation never displaces a programme group.
                if (survivors.filter { it.a13 != null }.sumOf { it.bytes } + next.bytes > A13_BYTES ||
                    survivors.count { it.a13 != null } >= 72 ||
                    survivors.any { it.entries.keys.any(next.entries::containsKey) }) return false
            } else {
                while (survivors.count { it.a13 == null } >= 2 ||
                    survivors.filter { it.a13 == null }.sumOf { it.bytes } + next.bytes > MAX_BYTES) {
                    val victim = survivors.first { it.a13 == null }
                    replacements.add(victim)
                    survivors.remove(victim)
                }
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
        private const val A13_BYTES = 96L * 1024 * 1024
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
