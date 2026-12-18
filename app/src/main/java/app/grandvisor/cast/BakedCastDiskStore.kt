package app.grandvisor.cast

import app.grandvisor.tiled.FragmentReadLease
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

internal class BakedDiskQuotaException : IllegalArgumentException("Baked Cast retired media exceeds bounded disk budget")

/** Session-private clear TS only. The disk quota includes retired files with
 * in-flight readers. No full-segment copy or memory mapping on a GET. */
internal class BakedCastDiskStore(
    private val parent: File?,
    private val maxBytes: Long = 128L * 1024 * 1024,
    private val maxFiles: Int = 128,
) : AutoCloseable {
    init { require(maxBytes > 0 && maxFiles in 1..128) }
    private var directory: BakedCastDiskDirectory? = null
    private var closed = false
    private var bytes = 0L
    private var files = 0
    // Track real lease owners separately from a failed unlink. A closed
    // store with no remaining leases releases its OS lock even if deletion
    // failed, allowing the next producer to scavenge the orphan safely.
    private var liveFiles = 0
    @Synchronized fun bytesInUse() = bytes

    internal class Entry(val file: File, val size: Int, val store: BakedCastDiskStore) {
        var owners = 1
        @Volatile var expiryUs: Long = Long.MAX_VALUE
    }

    internal class Lease(private val entry: Entry) : FragmentReadLease {
        private var closed = false
        override val size get() = entry.size
        override val storageIdentity: Any get() = entry
        override val nativeBacked get() = false

        // Shared by all immutable tokens, including the relay's retained
        // entry. Once published, the removed URI lifetime cannot be extended.
        internal fun expireAt(deadlineUs: Long) {
            synchronized(entry) {
                check(entry.expiryUs == Long.MAX_VALUE && deadlineUs < Long.MAX_VALUE)
                entry.expiryUs = deadlineUs
            }
        }
        internal fun availableAt(nowUs: Long): Boolean = nowUs < entry.expiryUs

        @Synchronized fun retain(): Lease {
            check(!closed)
            synchronized(entry) { check(entry.owners > 0); entry.owners++ }
            return Lease(entry)
        }

        @Synchronized override fun readTo(target: ByteArray, offset: Int, start: Int, count: Int) {
            check(!closed)
            require(start >= 0 && count >= 0 && start <= size - count &&
                offset >= 0 && offset <= target.size - count)
            RandomAccessFile(entry.file, "r").use { input ->
                input.seek(start.toLong()); input.readFully(target, offset, count)
            }
        }

        @Synchronized override fun writeTo(output: OutputStream, start: Int, count: Int) {
            check(!closed)
            require(start >= 0 && count >= 0 && start <= size - count)
            if (count == 0) return
            val scratch = ByteArray(minOf(count, 32 * 1024))
            try {
                RandomAccessFile(entry.file, "r").use { input ->
                    input.seek(start.toLong())
                    var remaining = count
                    while (remaining > 0) {
                        val n = minOf(remaining, scratch.size)
                        input.readFully(scratch, 0, n)
                        output.write(scratch, 0, n)
                        remaining -= n
                    }
                }
            } finally { scratch.fill(0) }
        }

        @Synchronized override fun close() {
            if (closed) return
            closed = true
            val last = synchronized(entry) { check(entry.owners > 0); --entry.owners == 0 }
            if (last) entry.store.release(entry)
        }
    }

    // Called by the single publisher, never the UI or socket acquisition path.
    @Synchronized fun put(source: FragmentReadLease): Lease {
        check(!closed)
        require(source.size > 0)
        if (source.size.toLong() > maxBytes - bytes || files >= maxFiles) throw BakedDiskQuotaException()
        val dir = directory ?: BakedCastDiskDirectory.open(parent).also { directory = it }
        val file = File.createTempFile("segment-", ".ts", dir.directory)
        bytes += source.size; files++; liveFiles++
        try {
            file.outputStream().use { source.writeTo(it, 0, source.size) }
            check(file.length() == source.size.toLong()) { "Incomplete baked Cast disk write" }
            return Lease(Entry(file, source.size, this))
        } catch (failure: Throwable) {
            release(Entry(file, source.size, this))
            throw failure
        }
    }

    @Synchronized private fun release(entry: Entry) {
        // If deletion fails, do not advertise the quota as available.
        if (entry.file.delete() || !entry.file.exists()) {
            bytes -= entry.size; files--
        }
        check(liveFiles > 0)
        liveFiles--
        retireDirectoryIfIdle()
    }

    private fun retireDirectoryIfIdle() {
        if (!closed || liveFiles != 0) return
        val retired = directory ?: return
        directory = null
        // On failure the directory lock is still released. Do not claim
        // reclaimed bytes until actual cleanup; the next owner scavenges it.
        retired.close()
        files = 0; bytes = 0L
    }

    @Synchronized override fun close() {
        closed = true
        retireDirectoryIfIdle()
    }
}
