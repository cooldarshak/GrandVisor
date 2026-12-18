package app.grandvisor.tiled

import java.io.OutputStream

/** Common read-only publication boundary; storage type is explicit. */
internal interface FragmentReadLease : AutoCloseable {
    val size: Int
    val storageIdentity: Any
    val nativeBacked: Boolean
    fun readTo(target: ByteArray, offset: Int, start: Int, count: Int)
    fun writeTo(output: OutputStream, start: Int, count: Int)
}

/** Transfers an already validated, exclusively owned heap array without
 * cloning it. History, publisher and slow readers retire independently. */
internal class HeapFragmentLease private constructor(private val shared: Shared) : FragmentReadLease {
    private class Shared(val bytes: ByteArray) {
        var owners = 1
        init { app.grandvisor.MediaMemoryAccounting.process.record(this,
            app.grandvisor.MediaMemoryAccounting.Kind.SHARED_FRAGMENT, bytes.size.toLong()) }
    }
    private var closed = false
    override val size get() = shared.bytes.size
    override val storageIdentity: Any get() = shared
    override val nativeBacked get() = false
    @Synchronized fun retain(): HeapFragmentLease {
        check(!closed)
        synchronized(shared) { shared.owners = Math.addExact(shared.owners, 1) }
        return HeapFragmentLease(shared)
    }
    @Synchronized override fun readTo(target: ByteArray, offset: Int, start: Int, count: Int) {
        check(!closed)
        require(start >= 0 && count >= 0 && start <= size-count && offset >= 0 && offset <= target.size-count)
        shared.bytes.copyInto(target, offset, start, start+count)
    }
    @Synchronized override fun writeTo(output: OutputStream, start: Int, count: Int) {
        check(!closed)
        require(start >= 0 && count >= 0 && start <= size-count)
        output.write(shared.bytes, start, count)
    }
    @Synchronized fun inspect(init: CmafBoxInspector.Report): CmafBoxInspector.Report {
        check(!closed)
        return CmafBoxInspector.inspect(shared.bytes, init)
    }
    @Synchronized fun matches(bytes: ByteArray): Boolean { check(!closed); return shared.bytes.contentEquals(bytes) }
    /** Both independent references pin immutable bytes. No simultaneous
     * monitor acquisition or copying is needed, including on opposite-order calls. */
    fun matches(other:HeapFragmentLease):Boolean =
        retain().use { left -> other.retain().use { right ->
            left.shared.bytes.contentEquals(right.shared.bytes)
        } }
    @Synchronized fun copyBytes(): ByteArray { check(!closed); return shared.bytes.copyOf() }

    /** Trusted synchronous clear-composition reader only. The callback must not
     * mutate or retain the backing. The independent lease pins it through the
     * entire call, including cancellation and concurrent publisher retirement. */
    @Synchronized fun <T> withReadOnlyBytes(action: (ByteArray) -> T): T {
        check(!closed)
        return action(shared.bytes)
    }

    /** Synchronous reader, protected by this independent lease. Never return
     * the stream or expose its byte array. The stream is invalidated in finally. */
    @Synchronized fun <T> readStream(action: (java.io.InputStream) -> T): T {
        check(!closed)
        val stream = object : java.io.InputStream() {
            private var cursor = 0
            private var retired = false
            override fun read(): Int {
                check(!closed && !retired)
                return if (cursor == size) -1 else shared.bytes[cursor++].toInt() and 255
            }
            override fun read(target: ByteArray, offset: Int, length: Int): Int {
                check(!closed && !retired)
                require(offset >= 0 && length >= 0 && offset <= target.size - length)
                if (length == 0) return 0
                val amount = minOf(length, size - cursor)
                if (amount == 0) return -1
                shared.bytes.copyInto(target, offset, cursor, cursor + amount)
                cursor += amount
                return amount
            }
            override fun available(): Int { check(!closed && !retired); return size - cursor }
            override fun close() { retired = true }
        }
        return try { action(stream) } finally { stream.close() }
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        synchronized(shared) {
            if (--shared.owners == 0) {
                shared.bytes.fill(0)
                app.grandvisor.MediaMemoryAccounting.process.record(shared,
                    app.grandvisor.MediaMemoryAccounting.Kind.SHARED_FRAGMENT, 0)
            }
        }
    }
    companion object {
        fun take(bytes: ByteArray): HeapFragmentLease {
            require(bytes.isNotEmpty())
            return HeapFragmentLease(Shared(bytes))
        }
    }
}
