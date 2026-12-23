package app.grandvisor

import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/** Explicit unique heap ownership, distinct from OS PSS and future reservations.
 * Shared fragment and sidecar backing is charged at its original owner, never
 * again at the relay or DASH reader. Weak keys avoid diagnostic ownership.
 * Exact delta accounting avoids scans of all live owners on hot mutations. */
internal class MediaMemoryAccounting {
    enum class Kind { ARCHIVE_CACHE, SHARED_FRAGMENT, RELAY_EXCLUSIVE, DASH_EXCLUSIVE,
        SIDECAR, CLEAR_SOURCE, PROTECTED_SOURCE, BAKED_QUEUE, AVC_DIRECT, AVC_TEXTURE_PAYLOAD }
    data class Usage(val owned: Long, val pinned: Long)
    fun interface Recorder {
        fun update(owned: Long, pinned: Long)
    }
    private class Entry(val id: Long, val kind: Kind, var owned: Long, var pinned: Long)
    // Preserve WeakHashMap equality semantics, including removing the exact
    // enqueued key after its referent is gone.
    private class Key(owner: Any, queue: ReferenceQueue<Any>? = null) : WeakReference<Any>(owner, queue) {
        private val hash = owner.hashCode()
        override fun hashCode() = hash
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Key || hash != other.hash) return false
            val a = get() ?: return false
            val b = other.get() ?: return false
            return a == b
        }
    }
    private var nextId = 0L
    private val peaks = LongArray(Kind.entries.size)
    private val ownedTotals = LongArray(Kind.entries.size)
    private val pinnedTotals = LongArray(Kind.entries.size)
    private val queue = ReferenceQueue<Any>()
    private val entries = HashMap<Key, Entry>()
    private fun remove(key: Key) {
        val entry = entries.remove(key) ?: return
        val i = entry.kind.ordinal
        ownedTotals[i] = Math.subtractExact(ownedTotals[i], entry.owned)
        pinnedTotals[i] = Math.subtractExact(pinnedTotals[i], entry.pinned)
    }
    private fun drain() {
        while (true) {
            val key = queue.poll() as? Key ?: return
            remove(key)
        }
    }
    /** Reuse one weak lookup key for frequently changing frame-pool counters.
     * The lookup key never enters entries. The stored key remains queue-backed. */
    fun recorder(owner: Any, kind: Kind): Recorder {
        val lookup = Key(owner)
        return Recorder { owned, pinned -> update(owner, lookup, kind, owned, pinned) }
    }

    fun record(owner: Any, kind: Kind, owned: Long, pinned: Long = 0L) =
        update(owner, Key(owner), kind, owned, pinned)

    @Synchronized private fun update(owner: Any, key: Key, kind: Kind, owned: Long, pinned: Long) {
        require(owned >= 0 && pinned in 0..owned)
        drain()
        if (owned == 0L) { remove(key); return }
        val old = entries[key]
        if (old != null) {
            check(old.kind == kind)
            if (old.owned == owned && old.pinned == pinned) return
        }
        val i = kind.ordinal
        // Compute before publication so arithmetic failure cannot leave
        // partially updated accounting.
        val nextOwned = Math.addExact(ownedTotals[i] - (old?.owned ?: 0), owned)
        val nextPinned = Math.addExact(pinnedTotals[i] - (old?.pinned ?: 0), pinned)
        if (old == null) {
            val id = Math.incrementExact(nextId)
            entries[Key(owner, queue)] = Entry(id, kind, owned, pinned)
            nextId = id
        } else {
            old.owned = owned
            old.pinned = pinned
        }
        ownedTotals[i] = nextOwned
        pinnedTotals[i] = nextPinned
        peaks[i] = maxOf(peaks[i], nextOwned)
    }
    /** Move an allocation between owners without a transient double charge or gap. */
    @Synchronized fun transfer(from: Any, to: Any, kind: Kind, owned: Long) {
        require(owned >= 0 && from != to) // weak keys preserve equality, not only reference identity
        drain()
        val source = entries[Key(from)]
        check((source?.owned ?: 0L) == owned && (source == null || source.kind == kind && source.pinned == 0L))
        val destination = entries[Key(to)]
        check(destination == null || destination.kind == kind)
        if (owned == 0L) return
        val total = Math.addExact(destination?.owned ?: 0L,owned)
        val pinned = destination?.pinned ?: 0L
        remove(Key(from))
        record(to,kind,total,pinned)
    }

    private fun currentTotals(): Map<Kind, Usage> {
        val result = linkedMapOf<Kind, Usage>()
        for (kind in Kind.entries) {
            val i = kind.ordinal
            if (ownedTotals[i] != 0L) result[kind] = Usage(ownedTotals[i], pinnedTotals[i])
        }
        return result
    }
    @Synchronized fun snapshot(): Map<Kind, Usage> {
        drain()
        return currentTotals()
    }
    private data class DiagnosticSnapshot(val totals: Map<Kind, Usage>, val peaks: LongArray, val rows: List<Entry>)
    /** Copy exact scalars under one lock, format outside it. No retained owners. */
    fun diagnosticFields(): String {
        val snapshot = synchronized(this) {
            drain()
            DiagnosticSnapshot(currentTotals(), peaks.copyOf(), entries.values.map {
                Entry(it.id, it.kind, it.owned, it.pinned)
            })
        }
        return Kind.entries.joinToString("") { kind ->
            val usage = snapshot.totals[kind] ?: Usage(0, 0)
            " ${kind.name}OwnedBytes=${usage.owned} ${kind.name}PinnedBytes=${usage.pinned}" +
                " ${kind.name}PeakOwnedBytes=${snapshot.peaks[kind.ordinal]}"
        } + " heapOwnerDetail=" + snapshot.rows.sortedBy { it.id }.joinToString(",") {
            "${it.id}:${it.kind.name}:${it.owned}:${it.pinned}"
        }.ifEmpty { "NONE" } + " heapOwnerPeakScope=PROCESS_LIFETIME"
    }
    companion object { val process = MediaMemoryAccounting() }
}
