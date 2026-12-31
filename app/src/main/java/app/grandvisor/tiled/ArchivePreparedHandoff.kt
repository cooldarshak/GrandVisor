package app.grandvisor.tiled

/** Transfers one existing cache-reader lease, never copies a CMAF fragment.
 * All calls are serialized by the session's cacheLock. */
internal class ArchivePreparedHandoff(private val nowMs: () -> Long, private val ttlMs: Long = 10_000L) {
    private data class Entry(val number: Int, val epoch: Long, val expires: Long, val lease: ArchiveFragmentLease)
    private var entry: Entry? = null
    private enum class Lookup { INSTALLED, TRANSFERRED, EMPTY, WRONG_EPOCH, WRONG_SEGMENT, EXPIRED, CLEARED }
    private val lookups = java.util.concurrent.atomic.AtomicLongArray(Lookup.entries.size)
    private fun count(metric: Lookup) { lookups.incrementAndGet(metric.ordinal) }

    fun lookupTotals(): Map<String, Long> =
        Lookup.entries.associate { it.name to lookups.get(it.ordinal) }

    fun install(number: Int, epoch: Long, lease: ArchiveFragmentLease) {
        clear()
        entry = Entry(number, epoch, nowMs() + ttlMs, lease)
        count(Lookup.INSTALLED)
    }

    /** An optional earlier cut must never displace a live prepared cut. */
    fun retainIfVacant(number: Int, epoch: Long, storage: Any, read: () -> ArchiveFragmentLease?): Boolean {
        expire()
        if (entry != null) return holds(number, epoch, storage)
        val lease = read() ?: return false
        if (lease.storageIdentity !== storage) {
            lease.close()
            return false
        }
        install(number, epoch, lease)
        return true
    }

    fun expire() {
        if (entry?.let { nowMs() >= it.expires } == true) {
            val expired = requireNotNull(entry)
            entry = null
            count(Lookup.EXPIRED)
            expired.lease.close()
        }
    }

    /** Non-consuming check: only an unexpired exact retained lease can authorize a handoff. */
    fun matches(number: Int, epoch: Long): Boolean = entry?.let {
        it.number == number && it.epoch == epoch && nowMs() < it.expires
    } == true

    // A group number can be reused after eviction. Proof belongs to the
    // byte storage that was indexed, including for native fragment leases.
    fun holds(number:Int, epoch:Long, storage:Any?):Boolean =
        storage!=null && matches(number,epoch) && entry?.lease?.storageIdentity===storage

    fun take(number: Int, epoch: Long): ArchiveFragmentLease? {
        expire()
        val current = entry ?: run { count(Lookup.EMPTY); return null }
        if (current.epoch != epoch) {
            count(Lookup.WRONG_EPOCH)
            clear()
            return null
        }
        // Media3 may ask for an adjacent segment before the pinned target.
        // Keep the exact target lease until its own read, expiry or new epoch.
        if (current.number != number) {
            count(Lookup.WRONG_SEGMENT)
            return null
        }
        entry = null
        count(Lookup.TRANSFERRED)
        return current.lease
    }

    fun clear() {
        val current = entry
        entry = null
        if (current != null) { count(Lookup.CLEARED); current.lease.close() }
    }
}
