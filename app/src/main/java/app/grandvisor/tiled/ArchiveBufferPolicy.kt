package app.grandvisor.tiled

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.io.IOException

/**
 * Only one producer owns a numbered segment at a time. Unrelated segments never share a
 * production lock. The future signals publication into the caller's separately owned cache;
 * it deliberately does not retain media bytes or outlive its last interested caller.
 */
internal class ArchiveSegmentSingleFlight(private val maxFlights:Int=32,
                                          private val onRegistered: ((Int) -> Unit)? = null) {
    init{require(maxFlights in 1..32)}
    private data class Key(val generation:Long,val number:Int)
    private class Flight(val owner: app.grandvisor.OptionalGroupReceipt?,
                         val finished: CompletableFuture<Unit> = CompletableFuture(), var users: Int = 0)
    private val lock = Any()
    private val flights = mutableMapOf<Key, Flight>()
    fun subscribers(number: Int, generation: Long): Int = synchronized(lock) {
        flights[Key(generation, number)]?.users ?: 0
    }
    private var closed = false

    /**
     * Closing the stream must wake every foreground joiner immediately,
     * even when a speculative producer is blocked in network I/O.
     * Producers are still responsible for cooperative cancellation; the
     * owning session's closed flag prevents any later cache publication.
     */
    fun close() {
        val pending = synchronized(lock) {
            if (closed) return
            closed = true
            val abandoned = flights.values.toList()
            flights.clear()
            abandoned
        }
        pending.forEach { it.finished.completeExceptionally(IOException("Archive session closed")) }
    }

    fun run(number: Int, owner: app.grandvisor.OptionalGroupReceipt? = null,generation:Long=0L, produce: () -> Unit) {
        val start = System.nanoTime()
        runCurrent(number, owner, generation, { true },
            { ArchiveFetchDeadline.remainingNs(start, System.nanoTime()) }, produce)
    }

    fun runCurrent(number: Int, owner: app.grandvisor.OptionalGroupReceipt?, generation: Long,
                   current: () -> Boolean, remainingNs: () -> Long, produce: () -> Unit) {
        require(generation>=0)
        if (!current()) throw ArchiveWarmupCancelledException()
        val key=Key(generation,number)
        val (flight, producer) = synchronized(lock) {
            if (closed) throw IOException("Archive session closed")
            val existing = flights[key]
            if(existing==null&&flights.size>=maxFlights)
                throw ArchiveVodMediaException("Archive producer inventory full",true)
            val current = existing ?: Flight(owner).also { flights[key] = it }
            if (existing != null && existing.owner !== owner && (owner==null||owner.isPromoted()))
                existing.owner?.promote()
            current.users++
            current to (existing == null)
        }
        try {
            // A registration callback is observational, but it may still throw.
            // If the first caller fails here, every concurrent joiner must be
            // released rather than waiting forever on an uncompleted future.
            try {
                onRegistered?.invoke(number)
            } catch (failure: Throwable) {
                if (producer) {
                    synchronized(lock) { flights.remove(key, flight) }
                    flight.finished.completeExceptionally(failure)
                }
                throw failure
            }
            if (producer) {
                try {
                    produce()
                    flight.finished.complete(Unit)
                } catch (failure: Throwable) {
                    // Do not leave a failed/cancelled producer registered while other waiters
                    // unwind. A new foreground request can take ownership immediately.
                    synchronized(lock) { flights.remove(key, flight) }
                    flight.finished.completeExceptionally(failure)
                }
            }
            try {
                // The future wakes on publication or close. The short timed
                // slice only bounds observation of a withdrawn generation.
                // Never call caller policy while holding the registry lock.
                while (!producer && !flight.finished.isDone) {
                    if (!current()) throw ArchiveWarmupCancelledException()
                    val remaining = remainingNs()
                    if (remaining <= 0L) {
                        synchronized(lock) {
                            if (closed) throw IOException("Archive session closed")
                            if (!flight.finished.isDone)
                                throw ArchiveVodMediaException("Archive segment join deadline expired", true)
                        }
                        break
                    }
                    try {
                        flight.finished.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS)
                    } catch (_: TimeoutException) {
                        continue
                    }
                }
                flight.finished.get()
                if (!producer && !current()) throw ArchiveWarmupCancelledException()
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (failed: ExecutionException) {
                throw requireNotNull(failed.cause)
            }
        } finally {
            synchronized(lock) {
                flight.users--
                if (flight.users == 0) {
                    flights.remove(key, flight)
                    flight.owner?.seal()
                }
            }
        }
    }
}

/** Immutable metadata only; no sample copies are needed to inspect a composed buffer. */
internal data class CmafWindowTiming(val startUs: Long, val endUs: Long) {
    fun shifted(offsetUs: Long) = CmafWindowTiming(Math.addExact(startUs, offsetUs), Math.addExact(endUs, offsetUs))

    companion object {
        fun ticksToUs(ticks: Long, timescale: Long): Long = java.math.BigInteger.valueOf(ticks)
            .multiply(java.math.BigInteger.valueOf(1_000_000)).divide(java.math.BigInteger.valueOf(timescale)).longValueExactCompat()

        fun from(fragments: List<ProtectedHevcLiveComposition.OutputFragment>): CmafWindowTiming? {
            val first = fragments.firstOrNull() ?: return null
            val last = fragments.last()
            return CmafWindowTiming(ticksToUs(first.baseDecodeTimeTicks, first.timescale),
                ticksToUs(Math.addExact(last.baseDecodeTimeTicks, last.durationTicks), last.timescale))
        }
    }
}

/**
 * Source init snapshots have explicit ownership independent from session-owned originals.
 * Construction zeros partial copies if a later copy fails; close zeros all snapshots even
 * when a seek or validation error occurs before composition starts.
 */
internal class OwnedArchiveInitializations private constructor(val copies: List<ByteArray>) : AutoCloseable {
    companion object {
        fun snapshot(sources: List<ByteArray>): OwnedArchiveInitializations {
            val copied = ArrayList<ByteArray>(sources.size)
            try {
                sources.forEach { copied += it.copyOf() }
                return OwnedArchiveInitializations(copied)
            } catch (failure: Throwable) {
                copied.forEach { it.fill(0) }
                throw failure
            }
        }
    }
    override fun close() { copies.forEach { it.fill(0) } }
}

/** Transient only: an interrupted prefetch must not fail an unrelated foreground seek. */
internal class ArchiveWarmupCancelledException : IOException("Archive prefetch cancelled")

/**
 * A read-only, single-owner handle. The backing array is never exposed to callers.
 * A cache eviction cannot erase a fragment until the last reader has closed.
 */
internal class ArchiveFragmentLease(
    private val bytes: ByteArray?,
    private val native: FragmentReadLease?,
    private val release: () -> Unit,
) : AutoCloseable {
    constructor(bytes: ByteArray, release: () -> Unit) : this(bytes, null, release)
    init { require((bytes == null) != (native == null)) }
    private var closed = false
    val size: Int = bytes?.size ?: requireNotNull(native).size
    internal val storageIdentity: Any get() = bytes ?: requireNotNull(native).storageIdentity

    @Synchronized fun readInto(target: ByteArray, targetOffset: Int, sourceOffset: Int, length: Int) {
        check(!closed) { "Archive fragment lease is closed" }
        require(length >= 0 && targetOffset >= 0 && sourceOffset >= 0 &&
            targetOffset <= target.size - length && sourceOffset <= size - length)
        if (bytes != null) bytes.copyInto(target, targetOffset, sourceOffset, sourceOffset + length)
        else requireNotNull(native).readTo(target, targetOffset, sourceOffset, length)
    }

    @Synchronized fun writeTo(output: java.io.OutputStream, sourceOffset: Int, length: Int) {
        check(!closed) { "Archive fragment lease is closed" }
        require(length >= 0 && sourceOffset >= 0 && sourceOffset <= size - length)
        if (bytes != null) output.write(bytes, sourceOffset, length)
        else requireNotNull(native).writeTo(output, sourceOffset, length)
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        release()
    }

    companion object {
        /** Retain the exact published initialization; caller owns the new read handle. */
        fun shared(backing: HeapFragmentLease): ArchiveFragmentLease {
            val retained = backing.retain()
            return ArchiveFragmentLease(null, retained) { retained.close() }
        }
        /** Small standalone resources retain their existing zero-on-close contract. */
        fun owned(bytes: ByteArray) = ArchiveFragmentLease(bytes) { bytes.fill(0) }
    }
}

/**
 * Byte-bounded LRU with read leases for the clear Media3 archive loader.
 * Cache and pinned-reader budgets are independently bounded by maxBytes; at
 * most 2*maxBytes of unique backing data can be retained, including evictions.
 * The legacy copy API remains for callers that transfer mutable byte ownership.
 */
internal class BoundedArchiveFragmentCache(
    private val maxEntries: Int = ArchiveBufferPolicy.RETAINED_SEGMENTS,
    private val maxBytes: Long = ArchiveBufferPolicy.MAX_RETAINED_MEDIA_BYTES,
    private val maxReaders: Int = 8,
) {
    init { require(maxEntries > 0 && maxBytes > 0 && maxReaders > 0) }
    private class Entry(val bytes: ByteArray?, val native: NativeFragmentLease?) {
        init { require((bytes == null) != (native == null)) }
        val size get() = bytes?.size ?: requireNotNull(native).size
        val identity: Any get() = bytes ?: requireNotNull(native).storageIdentity
        fun dispose() { bytes?.fill(0); native?.close() }
        fun copyBytes() = bytes?.copyOf() ?: requireNotNull(native).copyBytes()
        var cached = true
        var readers = 0
        var picker: PickerReadProof? = null
        var localDeliveryEpoch: Long? = null
        var retireAfterLastReader = false
    }
    private val entries = LinkedHashMap<Int, Entry>(maxEntries + 1, 0.75f, true)
    private val pinned = mutableSetOf<Entry>()
    private var readers = 0
    @get:Synchronized var bytesRetained: Long = 0L
        private set
    @get:Synchronized var leasedBytes: Long = 0L
        private set
    val size: Int @Synchronized get() = entries.size
    private var deferredRetiredBytes = 0L
    private var deferredRetiredEntries = 0L
    // Unique cached/retired JVM backing and pinned subset; native output
    // stays charged in the native arena and is never double counted here.
    private var retiredPinnedBytes = 0L
    private var heapOwned = 0L
    private var heapPinned = 0L
    private var publishedHeapOwned = 0L
    private var publishedHeapPinned = 0L
    data class MemorySnapshot(val cached: Long, val pinned: Long, val retiredPinned: Long,
        val deferredRetiredBytes: Long = 0L, val deferredRetiredEntries: Long = 0L) {
        val unique: Long get() = Math.addExact(cached, retiredPinned)
    }
    @Synchronized fun memorySnapshot() = MemorySnapshot(bytesRetained, leasedBytes,
        retiredPinnedBytes, deferredRetiredBytes, deferredRetiredEntries)
    private fun recordMemory() {
        if (publishedHeapOwned == heapOwned && publishedHeapPinned == heapPinned) return
        app.grandvisor.MediaMemoryAccounting.process.record(this,
            app.grandvisor.MediaMemoryAccounting.Kind.ARCHIVE_CACHE, heapOwned, heapPinned)
        publishedHeapOwned = heapOwned
        publishedHeapPinned = heapPinned
    }
    /** Foreground keeps its original admission and retry contract. Do not
     * start speculative production while retired readers consume the cache
     * allowance; current-window data may still be evicted normally. */
    @Synchronized fun canSpeculate(number: Int, outputEstimate: Long): Boolean {
        if (entries.containsKey(number)) return true
        val snapshot = memorySnapshot()
        return snapshot.retiredPinned == 0L || (outputEstimate > 0 &&
            outputEstimate <= maxBytes - snapshot.unique)
    }
    @Synchronized fun trimBehind(number: Int): Long {
        var freed = 0L
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key >= number || entry.value.readers != 0) continue
            freed += entry.value.size
            iterator.remove()
            retire(entry.value)
        }
        recordMemory()
        return freed
    }
    /** A seek or shared relay owner invalidates previous local delivery proof.
     * Clear deferred decisions without changing the cache or touching active readers. */
    private var rewindAnchor: Int? = null

    /** Reserve the exact two programme groups, not every unrelated output
     * in the LRU. Four 4 MiB parents briefly exceed 16 MiB *before* eviction.
     * The old total-bytes gate dropped the requested pair in that case. */
    @Synchronized fun reserveRewindPair(first:Int) {
        if (rewindAnchor==first) return
        rewindAnchor=first.takeIf { it>=0 && maxEntries>=3 }
        val anchor=rewindAnchor ?: return
        for ((group,entry) in entries) if (group-anchor in 0..1) entry.retireAfterLastReader=false
    }

    private fun protectedRewindGroups(): IntRange? {
        val anchor=rewindAnchor ?: return null
        val budget = minOf(maxBytes, 16L * 1024 * 1024)
        var total = 0L
        var targetBytes = 0
        for ((group, entry) in entries) {
            if (group - anchor in 0..1) total += entry.size
            if (group == anchor) targetBytes = entry.size
        }
        return when {
            total <= budget -> anchor..(anchor + 1)
            targetBytes > 0 && targetBytes.toLong() <= budget -> anchor..anchor
            else -> null
        }
    }
    @Synchronized fun invalidateLocalDelivery() {
        rewindAnchor = null
        for (entry in entries.values) {
            entry.localDeliveryEpoch = null
            entry.retireAfterLastReader = false
        }
    }

    /** Downstream delivery is not playback completion. Preserve the newest fully
     * delivered resource for retry, including out-of-order close callbacks.
     * Older fully delivered readers retire only after their last lease closes.
     * Never evict unread warm-ahead or an active reader here. */
    @Synchronized fun completeLocalDelivery(number: Int, lease: ArchiveFragmentLease, epoch: Long, rewind: Boolean = false, rewindGroup: Int? = null): Long {
        val current = entries[number] ?: return 0L
        if (current.identity !== lease.storageIdentity) return 0L
        current.localDeliveryEpoch = epoch
        if (rewind && rewindGroup!=null) reserveRewindPair(rewindGroup)
        // A committed seek invalidates the old anchor and installs a new one.
        // Until playback submits a new clock, keep that pair during delivery.
        val protected = protectedRewindGroups()
        // An older reader may complete after a newer one. Retain the newest
        // proven delivery, not whichever callback happened to arrive last.
        val newest = entries.entries.asSequence()
            .filter { it.value.localDeliveryEpoch == epoch }
            .maxOf { it.key }
        var freed = 0L
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key >= newest || entry.value.localDeliveryEpoch != epoch) continue
            if (protected != null && entry.key in protected) continue
            if (rewind && rewindGroup==null && newest-entry.key<=2 &&
                bytesRetained<=minOf(maxBytes,16L*1024*1024)) continue
            if (entry.value.readers != 0) {
                entry.value.retireAfterLastReader = true
                continue
            }
            freed += entry.value.size
            iterator.remove()
            retire(entry.value)
        }
        recordMemory()
        return freed
    }
    /** Current local playback clock proves an older fully delivered fragment is no longer needed for retry. */
    @Synchronized fun retirePlayed(before: Int, epoch: Long): Long {
        var freed = 0L
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key >= before || entry.value.localDeliveryEpoch != epoch) continue
            if (entry.value.readers != 0) {
                entry.value.retireAfterLastReader = true
                continue
            }
            freed += entry.value.size
            iterator.remove()
            retire(entry.value)
        }
        if (freed > 0L) recordMemory()
        return freed
    }
    @Synchronized fun contains(number: Int): Boolean = entries.containsKey(number)
    // Match the first post-seek read to the exact pre-existing composition
    // without leasing or keeping the underlying fragment alive.
    @Synchronized fun identityAt(number:Int):java.lang.ref.WeakReference<Any>? =
        entries.entries.firstOrNull { it.key==number }?.let { java.lang.ref.WeakReference(it.value.identity) }

    @Synchronized fun readCopy(number: Int): ByteArray? = entries[number]?.copyBytes()

    @Synchronized fun readLease(number: Int): ArchiveFragmentLease? {
        return acquireLease(entries[number] ?: return null)
    }

    /** An existing reader pins this exact backing even after cache eviction. */
    @Synchronized fun borrowPinned(identity: Any): ArchiveFragmentLease? =
        pinned.firstOrNull { it.identity === identity }?.let(::acquireLease)

    private fun acquireLease(entry: Entry): ArchiveFragmentLease {
        if (readers >= maxReaders || (entry.readers == 0 &&
                entry.size.toLong() > maxBytes - leasedBytes)) {
            throw ArchiveVodMediaException("Archive read lease budget exhausted", retryable = true)
        }
        if (entry.readers == 0) {
            pinned.add(entry)
            leasedBytes += entry.size
            if (entry.bytes != null) heapPinned += entry.size
        }
        entry.readers++
        readers++
        recordMemory()
        return ArchiveFragmentLease(entry.bytes, entry.native) { release(entry) }
    }

    @Synchronized private fun release(entry: Entry) {
        check(entry.readers > 0)
        entry.readers--
        readers--
        if (entry.readers == 0) {
            pinned.remove(entry)
            leasedBytes -= entry.size
            if (entry.bytes != null) heapPinned -= entry.size
            if (!entry.cached) {
                retiredPinnedBytes -= entry.size
                if (entry.bytes != null) heapOwned -= entry.size
                entry.dispose()
            } else if (entry.retireAfterLastReader) {
                // No further delivery callback is needed to release a late
                // reader. Identity prevents retiring a replacement segment.
                val iterator = entries.entries.iterator()
                while (iterator.hasNext()) {
                    if (iterator.next().value === entry) {
                        iterator.remove()
                        val retiredBytes = entry.size.toLong()
                        retire(entry)
                        deferredRetiredBytes += retiredBytes
                        deferredRetiredEntries++
                        break
                    }
                }
            }
        }
        recordMemory()
    }

    private fun retire(entry: Entry) {
        entry.cached = false
        bytesRetained -= entry.size
        if (entry.readers == 0) {
            if (entry.bytes != null) heapOwned -= entry.size
            entry.dispose()
        } else retiredPinnedBytes += entry.size
    }

    /** Transfers ownership only on success. Readers see stable bytes even after eviction. */
    // These diagnostic lookups must not change access order or pin a backing.
    @Synchronized fun markPickerPublication(proof: PickerReadProof) {
        entries.entries.firstOrNull { it.key == proof.group }?.value?.let { entry ->
            if (entry.size == proof.outputBytes && entry.picker == null) entry.picker = proof
        }
    }

    @Synchronized fun pickerPublication(number: Int, lease: ArchiveFragmentLease): PickerReadProof? =
        entries.entries.firstOrNull { it.key == number && it.value.identity === lease.storageIdentity }?.value?.picker

    @Synchronized fun put(number: Int, owned: ByteArray) = putEntry(number, Entry(owned, null))
    @Synchronized fun putNative(number: Int, owned: NativeFragmentLease) = putEntry(number, Entry(null, owned))

    private fun putEntry(number: Int, entry: Entry) {
        require(entry.size > 0 && entry.size.toLong() <= maxBytes) {
            "Archive CMAF fragment exceeds the bounded cache budget"
        }
        require(entries.values.none { it.identity === entry.identity } && pinned.none { it.identity === entry.identity }) {
            "Archive fragment ownership already transferred"
        }
        entries.put(number, entry)?.let(::retire)
        bytesRetained += entry.size
        if (entry.bytes != null) heapOwned += entry.size
        while (entries.size > maxEntries || bytesRetained > maxBytes) {
            // The download head can run several groups ahead. Prefer
            // replacing the previous head over the viewer's rewind window.
            val protected = protectedRewindGroups()
            // A stale, unread forecast can be the only other victim after
            // a seek. Prefer a completed unused group, then an unrelated
            // cache entry. A leased reader retains ownership in retire().
            val replace = if (protected == null) null else {
                entries.entries.firstOrNull { (group, old) ->
                    group != number && group !in protected && old.localDeliveryEpoch != null && old.readers == 0
                } ?: entries.entries.firstOrNull { (group, _) -> group != number && group !in protected }
            }
            val victim = replace ?: entries.entries.first()
            retire(checkNotNull(entries.remove(victim.key)))
        }
        recordMemory()
    }

    @Synchronized fun clear() {
        rewindAnchor=null
        entries.values.forEach(::retire)
        entries.clear()
        check(bytesRetained == 0L)
        recordMemory()
    }
}

/**
 * Close-aware, bounded admission for an entire fetch + compose + publication group.
 * Separate instances own foreground and speculative work. A retired session wakes
 * queued producers immediately; active producers retain their normal cancellation
 * and ownership checks. No network or composition work executes under this lock.
 */
internal class ArchiveWorkAdmission(
    private val maxWaiters: Int,
    nativeLane: ArchiveLaneCandidate? = null,
    private val prefetch: Boolean = false,
    private val enabled: () -> Boolean = { ArchiveLaneCandidate.enabled },
    private val openLane: (Int) -> ArchiveLaneCandidate = { ArchiveLaneCandidate(it) },
) : AutoCloseable {
    init { require(maxWaiters >= 0) }
    private val lock = java.util.concurrent.locks.ReentrantLock(true)
    private val changed = lock.newCondition()
    private var nativeLane:ArchiveLaneCandidate?=nativeLane
    private val owner = app.grandvisor.PlanA31OwnerTrace.Owner()
    private var admissionSerial = 0L
    private var busy = false
    // A fair mutex alone does not order condition waiters against arrivals
    // after signalAll. Explicit tickets prevent a new foreground group from
    // repeatedly overtaking an older one during the release/resume gap.
    private val waiting = java.util.ArrayDeque<Any>()
    private var closed = false

    fun queued(): Int {
        lock.lock()
        try { return waiting.size } finally { lock.unlock() }
    }

    /** Used only after Rust is unavailable or its receipt violates the local
     * platform lock invariant. The normal candidate path does not compute this
     * parallel admission answer. */
    private fun kotlinAdmission():Int = if(busy||waiting.isNotEmpty()){
        if(waiting.size>=maxWaiters)ArchiveLaneCandidate.FULL else ArchiveLaneCandidate.QUEUED
    }else ArchiveLaneCandidate.ACTIVE

    private fun enterAdmission(ticket:Long):Int {
        val decision = nativeLane?.candidateDecision(ArchiveLaneCandidate.ENTER,ticket) { native ->
            when(native){
                ArchiveLaneCandidate.ACTIVE -> !busy&&waiting.isEmpty()
                ArchiveLaneCandidate.QUEUED -> (busy||waiting.isNotEmpty())&&waiting.size<maxWaiters
                ArchiveLaneCandidate.FULL -> (busy||waiting.isNotEmpty())&&waiting.size>=maxWaiters
                else -> false
            }
        }
        app.grandvisor.PlanA2ActivationEvidence.record(
            if (decision == null) app.grandvisor.PlanA2ActivationEvidence.Metric.LANE_REFERENCE_ADMISSION
            else app.grandvisor.PlanA2ActivationEvidence.Metric.LANE_NATIVE_ADMISSION)
        return decision ?: kotlinAdmission()
    }

    private fun tryClaim(ticket:Long, localTicket:Any):Int {
        // Android owns the condition and a recovery ticket per actual sleeper.
        // Rust atomically dequeues and claims. Validate the lock safety fence
        // without a separate JNI poll or committing a second claim.
        return nativeLane?.candidateDecision(ArchiveLaneCandidate.TRY_CLAIM,ticket) { native ->
            when(native){
                ArchiveLaneCandidate.ACTIVE -> !closed && !busy && waiting.peekFirst() === localTicket
                ArchiveLaneCandidate.WAIT -> !closed && (busy || waiting.peekFirst() !== localTicket)
                ArchiveLaneCandidate.CLOSED -> closed
                else -> false
            }
        } ?: when {
            closed -> ArchiveLaneCandidate.CLOSED
            !busy && waiting.peekFirst() === localTicket -> ArchiveLaneCandidate.ACTIVE
            else -> ArchiveLaneCandidate.WAIT
        }
    }

    // A native model numbers its tickets from one on each open. Keep a
    // separate identity across retries, including calls made on fallback.
    private fun recordDecision(generation: Long, id: Long, enter: Boolean, result: Int) {
        val status = nativeLane?.lastDecision
        val accepted = status == ArchiveLaneCandidate.Decision.ACCEPTED
        val invoked = accepted || status == ArchiveLaneCandidate.Decision.REFUSED
        val reason = when {
            accepted -> "NONE"
            invoked -> "NATIVE_REFUSED"
            status == ArchiveLaneCandidate.Decision.DISABLED || !enabled() -> "PLATFORM_ROUTE"
            else -> "NATIVE_UNAVAILABLE"
        }
        val route = if (prefetch) {
            if (enter) "PREFETCH_ENTER" else "PREFETCH_TRY_CLAIM"
        } else {
            if (enter) "FOREGROUND_ENTER" else "FOREGROUND_TRY_CLAIM"
        }
        val effect = when (result) {
            ArchiveLaneCandidate.ACTIVE -> app.grandvisor.PlanA31OwnerTrace.Effect.ACTIVE
            ArchiveLaneCandidate.QUEUED -> app.grandvisor.PlanA31OwnerTrace.Effect.QUEUED
            ArchiveLaneCandidate.FULL -> app.grandvisor.PlanA31OwnerTrace.Effect.FULL
            ArchiveLaneCandidate.CLOSED -> app.grandvisor.PlanA31OwnerTrace.Effect.CLOSED
            ArchiveLaneCandidate.WAIT -> app.grandvisor.PlanA31OwnerTrace.Effect.WAIT
            else -> return
        }
        // A logging failure must never strand a native grant or waiter.
        runCatching {
            owner.decision("archive.admit", generation, id, invoked, accepted, accepted,
                !accepted, route, reason, effect)
        }
    }

    // Standalone lane probes have no production generation to attribute.
    fun <T> run(timeoutNs: Long, generation: Long = -1L, work: () -> T): T {
        require(timeoutNs >= 0)
        var nativeTicket=0L
        lock.lockInterruptibly()
        try {
            if (closed) throw IOException("Archive work admission closed")
            if(timeoutNs==0L)throw ArchiveVodMediaException("Archive work admission timed out",retryable=true)
            // A retired model has no handle. Retry once per idle admission,
            // never while a local producer or any queued waiter owns state.
            if (!busy && waiting.isEmpty() && nativeLane?.attached != true && enabled())
                nativeLane = openLane(maxWaiters)
            val id = ++admissionSerial
            nativeTicket=nativeLane?.ticket()?:0L
            val admission=enterAdmission(nativeTicket)
            if (generation >= 0) recordDecision(generation, id, true, admission)
            if(admission==ArchiveLaneCandidate.FULL)throw ArchiveVodMediaException(
                "Archive work admission queue full",retryable=true)
            if(admission==ArchiveLaneCandidate.CLOSED)throw IOException("Archive work admission closed")
            if(admission==ArchiveLaneCandidate.QUEUED){
                val ticket = Any()
                waiting.addLast(ticket)
                var claimed=false
                try {
                    var remaining = timeoutNs
                    while(true){
                        // A zero deadline cannot consume a native grant.
                        if (remaining <= 0L) {
                            if (closed) throw IOException("Archive work admission closed")
                            throw ArchiveVodMediaException("Archive work admission timed out",retryable=true)
                        }
                        val claim = tryClaim(nativeTicket,ticket)
                        if (generation >= 0) recordDecision(generation, id, false, claim)
                        when (claim) {
                            ArchiveLaneCandidate.CLOSED -> throw IOException("Archive work admission closed")
                            ArchiveLaneCandidate.ACTIVE -> break
                        }
                        remaining=changed.awaitNanos(remaining)
                    }
                    claimed=true
                } finally {
                    if(!claimed)nativeLane?.candidateDecision(ArchiveLaneCandidate.CANCEL,nativeTicket)
                    check(waiting.remove(ticket))
                    changed.signalAll()
                    if(closed&&!busy&&waiting.isEmpty())nativeLane?.retire()
                }
            }
            busy = true
        } finally { lock.unlock() }
        try { return work() } finally {
            lock.lock()
            try {
                nativeLane?.candidateDecision(ArchiveLaneCandidate.RELEASE,nativeTicket)
                busy = false
                changed.signalAll()
                if(closed&&waiting.isEmpty())nativeLane?.retire()
            } finally { lock.unlock() }
        }
    }

    override fun close() {
        lock.lock()
        try {
            if(!closed)nativeLane?.candidateDecision(ArchiveLaneCandidate.CLOSE,0)
            closed = true
            changed.signalAll()
            if(!busy&&waiting.isEmpty())nativeLane?.retire()
        } finally { lock.unlock() }
    }
}

/** One deadline for the *entire* feed group, never 25 seconds per queued source. */
internal object ArchiveFetchDeadline {
    const val GROUP_TIMEOUT_MS = 25_000L

    /** Monotonic elapsed-budget arithmetic survives the usual nanoTime signed origin. */
    fun remainingNs(startedNs: Long, nowNs: Long, timeoutMs: Long = GROUP_TIMEOUT_MS): Long {
        require(timeoutMs > 0L && timeoutMs <= 60_000L)
        val budgetNs = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        return (budgetNs - (nowNs - startedNs)).coerceAtLeast(0L)
    }
}

internal object ArchiveBufferPolicy {
    // Bounded across feeds and composed atlas sizes, independent of fragment count.
    const val MAX_RETAINED_MEDIA_BYTES = 96L * 1024L * 1024L
    const val RETAINED_SEGMENTS = 3
    // Keep a rewind's existing producer only for a small fraction of the seek budget.
    const val REWIND_JOIN_MS = 100L
    const val REWIND_WINDOW_MS = 10_000L
    const val STARTUP_LEAD_US = 3_000_000L

    /**
     * A seek during a still-running archive capture invalidates its old cursor.
     * The source video clocks are held during preflight; avoid waiting 30s for
     * old fragments to advance to a completely different replay position.
     */
    fun preflightClockMoved(beforeMs: Long, afterMs: Long): Boolean =
        afterMs - beforeMs > 2_000L || beforeMs - afterMs > 2_000L

    fun preflightClockInvalidated(beforeMs: Long, afterMs: Long, elapsedMs: Long,
                                  speed: Float, wasPlaying: Boolean): Boolean {
        if (!wasPlaying || !speed.isFinite() || speed <= 0f) return preflightClockMoved(beforeMs, afterMs)
        val forward = afterMs - beforeMs
        // An ordinary playing clock may advance throughout a slow capture.
        // Coverage is independently checked against the observed clock.
        val allowance = (elapsedMs.coerceIn(0, 60_000) * speed.toDouble()).toLong() + 2_000
        return forward < -2_000 || forward > allowance
    }

    fun restartPreflightOnSeek(
        starting: Boolean, captureActive: Boolean, hasComposedHost: Boolean,
        isSingleDecoder: Boolean,
    ): Boolean = starting && captureActive && !hasComposedHost && isSingleDecoder

    /**
     * Rolling CBCS archive composition is expensive, especially a four-source
     * 3840x2176 picture. Starting the composed player as soon as a single
     * almost-expired segment exists caused ~130ms player buffer and repeated
     * rebuffering on the S22 Ultra. Preserve two 3-second equivalents at 1x,
     * scaled to media time at faster playback. Never reduce the user's
     * chosen source quality or switch to multiple video decoders.
     */
    fun protectedLeadUs(playbackSpeed: Float): Long {
        val speed = playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: 1f
        return (STARTUP_LEAD_US * 2.0 * maxOf(1.0, speed.toDouble())).toLong()
    }

    /** One exact successor for local, single-programme committed seeks.
     * A rewind needs a pair even when the first parent is already resident.
     * At the end of a parent, measure the remaining runway at playback speed.
     * Other seeks use the ordinary one-at-a-time loader. */
    fun seekSuccessor(target:Int,last:Int,targetUs:Long,parentStartUs:Long,parentDurationUs:Long,
                      speed:Float,rewind:Boolean):Int? {
        if (target<0 || target>=last || parentStartUs<0 || targetUs<parentStartUs ||
            parentDurationUs<=0L || !speed.isFinite() || speed<=0f) return null
        val offset=targetUs-parentStartUs
        if (offset>=parentDurationUs) return null
        val remainingUs=parentDurationUs-offset
        return if (rewind || remainingUs<=STARTUP_LEAD_US*maxOf(1.0,speed.toDouble())) target+1 else null
    }

    /** A finite, cache-sized warm window. Never prefetch beyond the advertised archive. */
    fun warmFollowing(number: Int, lastIndex: Int, limit: Int = RETAINED_SEGMENTS - 1): IntRange {
        require(number >= 0 && lastIndex >= number && limit in 0 until RETAINED_SEGMENTS)
        return (number + 1)..minOf(lastIndex, number + limit)
    }

    /** Android PowerManager status: none/light -> two, moderate/unknown -> one,
     * severe or worse -> no new speculative group. Foreground is never gated. */
    fun speculativeWarmLimit(thermalStatus: Int): Int = when {
        thermalStatus in 0..1 -> RETAINED_SEGMENTS - 1
        thermalStatus >= 3 -> 0
        else -> 1
    }

    /**
     * Uncached playback outranks an unrelated warmup, while normal cache hits leave it
     * running. An explicit seek also cancels stale work even if the target is cached.
     * Work already composing the requested segment is shared instead of cancelled.
     */
    fun preemptWarmup(requested: Int, cached: Boolean, active: Int?, seek: Boolean = false): Boolean =
        (seek || !cached) && active != requested

    data class NativeDemand(val positionMs: Long, val bufferedMs: Long, val speed: Float,
                            val advancing: Boolean, val observedMs: Long,
                            val allocatorBytes: Long = 0L, val softBudgetBytes: Long = 0L,
                            val qualifiedHighMs: Long = 0L)

    /** A fresh clock determines how much media time remains before demand.
     * A current/uncached seek or startup retains one segment of processing
     * allowance; do not turn imminent demand into a guaranteed timeout. */
    fun nativeJobTimeoutMs(startMs: Long, durationMs: Long, demand: NativeDemand?, nowMs: Long): Long {
        val fallback = durationMs.coerceIn(1L, 5_000L)
        if (demand == null || !demand.speed.isFinite() || demand.speed <= 0f ||
            nowMs < demand.observedMs || nowMs - demand.observedMs > 2_000L) return fallback
        val elapsed = if (demand.advancing) (nowMs - demand.observedMs) * demand.speed.toDouble() else 0.0
        val untilStart = (startMs.toDouble() - demand.positionMs - elapsed).coerceAtLeast(0.0)
        val remainingBuffered = (demand.bufferedMs - elapsed).coerceAtLeast(0.0)
        val mediaAllowance = maxOf(durationMs.toDouble(), minOf(untilStart, remainingBuffered))
        return (mediaAllowance / demand.speed).toLong().coerceIn(1L, 5_000L)
    }

    /** Candidate receives the exact existing platform observations; a valid
     * native result is authoritative and never runs the reference policy. */
    fun demandWarmLimit(op:Int,limit:Int,demand:NativeDemand?,nowMs:Long,localOnly:Boolean,
                        cacheBytes:Long=0L,forecastBytes:Long?=null,
                        trace:app.grandvisor.PlanA31OwnerTrace.Owner?=null,
                        generation:Long=0L,group:Int=0):Int {
        // These states cannot change the upstream budget. Avoid calling
        // either scheduler when there is no decision to make.
        val skip = when {
            limit == 0 -> "NO_OPTIONAL_CAPACITY"
            op == 1 && limit == 1 -> "ONE_GROUP_LIMIT"
            !localOnly -> "NONLOCAL_ROUTE"
            demand == null -> "CLOCK_UNAVAILABLE"
            else -> null
        }
        if (skip != null) {
            trace?.schedule(generation,group.toLong(),op,false,false,skip)
            return limit
        }
        if(ArchiveLaneCandidate.enabled&&demand!=null){
            val start=app.grandvisor.PlanA2ActivationEvidence.boundaryStart()
            val actual=try{app.grandvisor.NativeSessionShadow.nativeArchiveWarmLimit(app.grandvisor.NativeSessionShadow.VERSION,
                op,limit,localOnly,demand.advancing,nowMs,demand.observedMs,demand.bufferedMs,demand.speed,
                demand.qualifiedHighMs,demand.allocatorBytes,demand.softBudgetBytes,cacheBytes,forecastBytes?:-1L)}
                catch(_:Exception){-1}catch(_:LinkageError){-1}
            val accepted=actual in 0..limit
            app.grandvisor.PlanA2ActivationEvidence.boundaryFinish(app.grandvisor.PlanA2ActivationEvidence.BoundaryOp.ARCHIVE_DEMAND_JNI,
                start,accepted,82L,4L)
            trace?.schedule(generation,group.toLong(),op,true,accepted)
            if(accepted)return actual
            app.grandvisor.PlanA2ActivationEvidence.mark(app.grandvisor.PlanA2ActivationEvidence.Event.LANE_FALLBACK)
        } else trace?.schedule(generation,group.toLong(),op,false,false)
        return if(op==1)localWarmLimit(limit,demand,nowMs,localOnly)
            else optionalWarmLimit(limit,demand,nowMs,localOnly,cacheBytes,forecastBytes)
    }

    /** Optional only: a fresh, qualified high watermark already protects required
     * playback. Charge actual sample allocations, retained cache bytes and one
     * conservative upstream group forecast without imposing a hard player cap.
     * Missing qualification, paused/remote routes and stale observations fail open. */
    fun optionalWarmLimit(limit: Int, demand: NativeDemand?, nowMs: Long, localOnly: Boolean,
                          cacheBytes: Long, forecastBytes: Long?): Int {
        if (!localOnly || demand == null || !demand.advancing ||
            nowMs < demand.observedMs || nowMs - demand.observedMs > 2_000L ||
            demand.qualifiedHighMs <= 0L || !demand.speed.isFinite() || demand.speed !in 0.5f..1.5f ||
            demand.bufferedMs - kotlin.math.ceil((nowMs - demand.observedMs) * demand.speed.toDouble()).toLong() < demand.qualifiedHighMs ||
            demand.softBudgetBytes <= 0L || demand.allocatorBytes < 0L || cacheBytes < 0L ||
            forecastBytes == null || forecastBytes < 0L) return limit
        val remaining = demand.softBudgetBytes - demand.allocatorBytes.coerceAtMost(demand.softBudgetBytes)
        return if (cacheBytes >= remaining || forecastBytes > remaining - cacheBytes) 0 else limit
    }

    /** Build 910 held 50–56s of Media3 data and up to two extra compressed
     * groups. With fresh advancing local clock and >=25s, avoid second speculative group. */
    fun localWarmLimit(limit: Int, demand: NativeDemand?, nowMs: Long, localOnly: Boolean): Int =
        if (localOnly && demand != null && demand.advancing && nowMs >= demand.observedMs &&
            nowMs - demand.observedMs <= 2_000L && demand.speed.isFinite() && demand.speed in 0.5f..1.5f &&
            demand.bufferedMs - kotlin.math.ceil((nowMs - demand.observedMs) * demand.speed.toDouble()).toLong() >= 25_000L)
            minOf(limit, 1) else limit

    /** Restrict speculative groups only, based on observed transfer sizes.
     * JVM/native foreground and manual quality choices are never gated here. */
    fun memoryWarmLimit(thermalLimit: Int, headroom: NativeStitchingDeviceBudget.Headroom?,
                        input: Long, output: Long): Int {
        if (headroom == null) return thermalLimit
        if (headroom.lowMemory || headroom.available <= headroom.threshold) return 0
        if (input <= 0 || output <= 0 || input > Int.MAX_VALUE || output > Int.MAX_VALUE)
            return minOf(thermalLimit, 1)
        val charge = requireNotNull(SpeculativeMemoryAdmission.charge(input, output))
        val spare = SpeculativeMemoryAdmission.limit(headroom)
        return minOf(thermalLimit, (spare / charge).coerceIn(0L, 2L).toInt())
    }

    /** Keep the segment containing the audio clock plus two following segments. */
    fun maximumLeadUs(candidates: List<ArchiveDashSegmentSelector.Candidate>, positionUs: Long): Long {
        if (candidates.isEmpty()) return 0
        val current = candidates.indexOfLast { it.absoluteStartUs <= positionUs }.coerceAtLeast(0)
        val limit = candidates[minOf(candidates.lastIndex, current + RETAINED_SEGMENTS - 1)].absoluteStartUs
        return (limit - positionUs).coerceAtLeast(0)
    }

    /** A validated but already expired first fragment must never take over the decoder. */
    fun ready(timing: CmafWindowTiming?, clockUs: Long, durationUs: Long?, minimumLeadUs: Long = STARTUP_LEAD_US): Boolean {
        if (timing == null || timing.startUs > clockUs || timing.endUs <= clockUs) return false
        val remaining = durationUs?.let { (it - clockUs).coerceAtLeast(0) }
        val required = minOf(minimumLeadUs, remaining ?: minimumLeadUs)
        return timing.endUs - clockUs >= required
    }

    /** Wall time available to keep the incumbent programme moving during
     * video-only release. Reserve the entire startup lead plus 250 ms for
     * scheduling and installation. Never rely on a shortened EOF lead. */
    fun movingProgrammeBudgetMs(timing: CmafWindowTiming?, positionMs: Long, durationMs: Long,
                                minimumLeadUs: Long, speed: Float): Long {
        if (timing == null || positionMs !in 0..Long.MAX_VALUE/1000L || minimumLeadUs <= 0 ||
            !speed.isFinite() || speed <= 0f) return 0L
        val positionUs = positionMs * 1000L
        if (timing.startUs > positionUs || timing.endUs <= positionUs) return 0L
        val endUs = if (durationMs in 1..Long.MAX_VALUE/1000L) minOf(timing.endUs,durationMs*1000L)
            else timing.endUs
        if (endUs <= positionUs || endUs-positionUs <= minimumLeadUs) return 0L
        val spareMs = (endUs-positionUs-minimumLeadUs)/1000.0/maxOf(1.0,speed.toDouble())
        return (spareMs.toLong()-250L).coerceIn(0L,3_000L)
    }

    // A retained edit must buy enough lead to install without freezing the
    // incumbent. Cold startup may still use the clipped end-of-archive lead.
    fun rollingPreflightReady(timing: CmafWindowTiming?, positionMs: Long, durationMs: Long,
                              minimumLeadUs: Long, speed: Float, retainProgramme: Boolean): Boolean {
        if (retainProgramme) return movingProgrammeBudgetMs(timing, positionMs, durationMs, minimumLeadUs, speed) > 0
        if (positionMs !in 0..Long.MAX_VALUE / 1_000L) return false
        val durationUs = durationMs.takeIf { it in 1..Long.MAX_VALUE / 1_000L }?.times(1_000L)
        return ready(timing, positionMs * 1_000L, durationUs, minimumLeadUs)
    }

    /** Live-edge audio and video have different player clocks. Use their
     * shortest verified buffer at normal speed and keep two rebuffer floors. */
    fun liveQualityBudgetMs(audioBufferedMs: Long, videoBufferedMs: Long): Long {
        val floor = 2L * app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS
        return (minOf(audioBufferedMs, videoBufferedMs).coerceAtLeast(0L) - floor).coerceIn(0L, 3_000L)
    }

    // Check the moving clock before interrupting programme audio, then
    // check the exact frozen point again before authorizing decoder release.
    fun freezeCoveredPosition(timing: CmafWindowTiming?, durationMs: Long, minimumLeadUs: Long,
                              positionMs: () -> Long, freeze: () -> Unit): Long? {
        val durationUs = durationMs.takeIf { it > 0 }?.let { Math.multiplyExact(it,1000L) }
        fun covered(ms: Long) = ms >= 0 && ready(timing,Math.multiplyExact(ms,1000L),durationUs,minimumLeadUs)
        if (!covered(positionMs())) return null
        freeze()
        return positionMs().takeIf { covered(it) }
    }

    // Player positions are sampled every 500 ms. Limit each correction
    // to roughly 15 ms per tick even at accelerated replay rates. Stop
    // before crossing the target, and never carry a nudge into a seek.
    fun rollingVideoRate(driftMs: Long, previous: Float, base: Float, playing: Boolean): Float {
        if (!playing || !base.isFinite() || base <= 0f || driftMs !in -1000L..1000L) return 1f
        val step = 0.03f / maxOf(1f, base)
        return when {
            driftMs > 50L || (previous < 1f && driftMs > 25L) -> 1f - step
            driftMs < -50L || (previous > 1f && driftMs < -25L) -> 1f + step
            else -> 1f
        }
    }

    fun audioMayPlay(userPlaying: Boolean, videoReady: Boolean, fillingStartupBuffer: Boolean = false) =
        userPlaying && videoReady && !fillingStartupBuffer
}

/** Media3 expects IOException at its DataSource boundary. Keep cancellation
 * inside the single-flight producer unchanged, including its owner cleanup. */
internal inline fun <T> archiveLoaderIo(block: () -> T): T = try {
    block()
} catch (interrupted: InterruptedException) {
    Thread.currentThread().interrupt()
    throw java.io.InterruptedIOException("Archive loader interrupted").apply { initCause(interrupted) }
}
