package app.grandvisor.tiled

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One private direct view of a bounded Rust allocation. The writer fills the
 * buffer synchronously, then only bounded read/inspection is exposed. Each
 * history, detached window or resource-store owner receives its own idempotent
 * lease. The final release drops the private view before returning memory to
 * Rust; neither callers nor Media3 receive a raw native pointer or view.
 */
internal class NativeFragmentLease private constructor(private val shared: Shared) : FragmentReadLease {
    private class Shared(val id: Long, var buffer: ByteBuffer?, val size: Int) {
        var owners = 1
    }
    private var closed = false
    override val size: Int get() = shared.size
    override val storageIdentity: Any get() = shared
    override val nativeBacked get() = true

    @Synchronized fun retain(): NativeFragmentLease {
        check(!closed)
        synchronized(shared) {
            check(shared.buffer != null && shared.owners > 0)
            shared.owners = Math.addExact(shared.owners, 1)
        }
        return NativeFragmentLease(shared)
    }

    @Synchronized override fun readTo(target: ByteArray, offset: Int, start: Int, count: Int) {
        check(!closed)
        require(start >= 0 && count >= 0 && start <= size-count &&
            offset >= 0 && offset <= target.size-count)
        synchronized(shared) {
            // Private immutable backing, cursor protected by the shared
            // monitor. Avoid a new ByteBuffer wrapper for every Media3 read.
            val b = requireNotNull(shared.buffer)
            b.position(start); b.get(target, offset, count)
        }
    }

    @Synchronized fun inspect(priorInitialization: CmafBoxInspector.Report): CmafBoxInspector.Report {
        check(!closed)
        return synchronized(shared) {
            CmafBoxInspector.inspect(requireNotNull(shared.buffer).asReadOnlyBuffer().apply { position(0) }, priorInitialization)
        }
    }

    /** Only a bounded transfer scratch buffer is needed for HTTP/TLS.
     * Each socket reader holds its independent lease until the write ends. */
    @Synchronized override fun writeTo(output: java.io.OutputStream, start: Int, count: Int) {
        check(!closed)
        require(start >= 0 && count >= 0 && start <= size - count)
        if (count == 0) return
        val scratch = ByteArray(minOf(count, 32 * 1024))
        try {
            var sent = 0
            while (sent < count) {
                val n = minOf(scratch.size, count - sent)
                readTo(scratch, 0, start + sent, n)
                output.write(scratch, 0, n)
                sent += n
            }
        } finally { scratch.fill(0) }
    }

    @Synchronized fun matches(bytes: ByteArray): Boolean {
        check(!closed)
        if (bytes.size != size) return false
        return synchronized(shared) {
            NativeStitchingEngine.fragmentMatches(requireNotNull(shared.buffer), bytes)
        }
    }

    /** Exact native/native parity without a full media heap allocation.
     * Retain both readers first. Shared locks are always ordered by id, so
     * comparison cannot deadlock with a reversed concurrent comparison. */
    fun matches(other: NativeFragmentLease): Boolean {
        if (size != other.size) return false
        return retain().use { a -> other.retain().use { b ->
            if (a.shared === b.shared) true
            else {
                val first = if (a.shared.id < b.shared.id) a.shared else b.shared
                val second = if (first === a.shared) b.shared else a.shared
                synchronized(first) { synchronized(second) {
                    val left = requireNotNull(a.shared.buffer).asReadOnlyBuffer().apply { position(0) }
                    val right = requireNotNull(b.shared.buffer).asReadOnlyBuffer().apply { position(0) }
                    left == right
                } }
            }
        } }
    }

    /** Hash the private immutable native view without copying the fragment. */
    @Synchronized fun sha256(): String {
        check(!closed)
        return synchronized(shared) {
            ClearCompositionCertificates.digest(requireNotNull(shared.buffer))
        }
    }

    /** Binary SHA-256 proof, not the Base64 certificate representation. */
    @Synchronized fun sha256Bytes(): ByteArray {
        check(!closed)
        return synchronized(shared) {
            java.security.MessageDigest.getInstance("SHA-256").apply {
                update(requireNotNull(shared.buffer).asReadOnlyBuffer().apply { position(0) })
            }.digest()
        }
    }

    fun copyBytes(): ByteArray = ByteArray(size).also { readTo(it, 0, 0, it.size) }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        synchronized(shared) {
            check(shared.owners > 0)
            if (--shared.owners == 0) {
                shared.buffer = null
                check(NativeStitchingEngine.releaseFragment(shared.id) == 1L)
            }
        }
    }

    companion object {
        /** Only admission failures return null. A writer/validation failure
         * releases the unpublishable allocation and propagates unchanged. */
        fun build(size: Int, writer: (ByteBuffer) -> Unit): NativeFragmentLease? =
            build(size, null, writer)

        fun build(size: Int, context: android.content.Context?, writer: (ByteBuffer) -> Unit): NativeFragmentLease? =
            buildOwned(size, context) { _, buffer -> writer(buffer) }

        /** Takes ownership of an already admitted immutable Rust allocation.
         * Failure releases the transferred handle exactly once. */
        fun fromProgressive(id: Long, size: Int): NativeFragmentLease {
            require(id > 0)
            var transferred = false
            try {
                require(size in 1..NativeStitchingEngine.MAX_ATLAS_PACKET)
                val buffer = requireNotNull(NativeStitchingEngine.fragmentView(id))
                require(buffer.isDirect && buffer.capacity() == size)
                buffer.clear()
                return NativeFragmentLease(Shared(id, buffer.asReadOnlyBuffer(), size)).also { transferred = true }
            } finally {
                if (!transferred) NativeStitchingEngine.releaseFragment(id)
            }
        }

        fun fromEngine(size: Int, context: android.content.Context?, engine: NativeStitchingEngine,
                       token: Long, offset: Int): NativeFragmentLease? {
            // Exact-size owned jobs can move the final Rust Vec into the
            // fragment arena. Legacy jobs and admission refusal keep the
            // existing bounded copy path; no change to decoder or quality.
            val adopted = NativeStitchingDeviceBudget.admit {
                val h = context?.let { NativeStitchingDeviceBudget.sample(it) }
                val incremental = if (context == null) 192L * 1024 * 1024
                    else NativeStitchingDeviceBudget.fragmentHeadroom(h, engine.budget)
                engine.adoptFragment(token, offset, size, incremental,
                    h != null && !h.lowRam && !h.lowMemory && incremental > 0)
            }
            if (adopted > 0) {
                var transferred = false
                try {
                    // Adoption consumed the output. A view failure must
                    // propagate, never attempt a copy from the old slot.
                    val b = requireNotNull(NativeStitchingEngine.fragmentView(adopted))
                    require(b.isDirect && b.capacity() == size)
                    b.clear()
                    val lease = NativeFragmentLease(Shared(adopted, b.asReadOnlyBuffer(), size))
                    transferred = true
                    return lease
                } finally { if (!transferred) NativeStitchingEngine.releaseFragment(adopted) }
            }
            return buildOwned(size, context, budget = engine.budget, beforeView = { id ->
                check(engine.readToFragment(token, offset, id, size) == size.toLong())
            }) { _, buffer -> buffer.position(size) }
        }

        private fun buildOwned(size: Int, context: android.content.Context?,
                               budget: NativeStitchingEngine.Budget? = null,
                               beforeView: ((Long) -> Unit)? = null,
                               writer: (Long, ByteBuffer) -> Unit): NativeFragmentLease? {
            if (size <= 0) return null
            if (size > 64 * 1024 * 1024) return null
            val id = try {
                NativeStitchingDeviceBudget.admit {
                    if (context == null) NativeStitchingEngine.allocateFragment(size)
                    else {
                        val h = NativeStitchingDeviceBudget.sample(context)
                        val incremental = NativeStitchingDeviceBudget.fragmentHeadroom(h, budget)
                        if (incremental <= 0L) NativeStitchingEngine.BACKPRESSURE
                        else NativeStitchingEngine.allocateFragmentHeadroom(size, incremental)
                    }
                }
            }
                catch (_: RuntimeException) { return null }
                catch (_: LinkageError) { return null }
            if (id <= 0) return null
            var transferred = false
            try {
                beforeView?.invoke(id)
                val buffer = NativeStitchingEngine.fragmentView(id) ?: return null
                require(buffer.isDirect && !buffer.isReadOnly && buffer.capacity() == size)
                buffer.clear()
                buffer.order(ByteOrder.BIG_ENDIAN)
                writer(id, buffer)
                check(buffer.position() == size)
                buffer.flip()
                val lease = NativeFragmentLease(Shared(id, buffer.asReadOnlyBuffer(), size))
                transferred = true
                return lease
            } finally {
                if (!transferred) NativeStitchingEngine.releaseFragment(id)
            }
        }

        fun trim() {
            if (!NativeStitchingEngine.isLibraryReady()) return
            try {
                val before = NativeStitchingEngine.engineMemorySnapshot()?.getOrNull(2) ?: -1L
                val fragments = NativeStitchingEngine.fragmentMemorySnapshot()?.getOrNull(0) ?: -1L
                NativeStitchingEngine.trimFragments()
                val after = NativeStitchingEngine.engineMemorySnapshot()?.getOrNull(2) ?: -1L
                val retained = NativeStitchingEngine.fragmentMemorySnapshot()?.getOrNull(0) ?: -1L
                android.util.Log.d("GrandVisorSingleDecoder", "GC_NATIVE_TRIM payloadBefore=$before payloadAfter=$after fragmentCapacityBefore=$fragments fragmentCapacityAfter=$retained")
            } catch (_: LinkageError) { }
        }
    }
}
