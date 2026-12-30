package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Join one active clear VOD transfer during a camera switch. This is not a
 * response cache. No subscriber can join after the publisher finishes. The
 * running player never waits for, or gets cancelled by, a camera candidate.
 * A subscription owns a private copy only until its fetch worker takes it.
 */
internal class ArchiveFragmentFlights {
    class Key(val media: FiniteArchiveMetadataReuse.FragmentKey, val network: Any,
              val label: String, val programmeStartUs: Long) {
        override fun equals(other: Any?) = other is Key && media == other.media &&
            network == other.network && label == other.label && programmeStartUs == other.programmeStartUs
        override fun hashCode() = media.hashCode()
    }

    private val active = mutableMapOf<Key, Publisher>()
    private val receivers = mutableSetOf<Receiver>()
    private var retired = false

    inner class Publisher internal constructor(private val key: Key) : AutoCloseable {
        internal fun matches(body: FiniteArchiveMetadataReuse.CameraBody) = key.media.body() == body
        internal val waiting = mutableSetOf<Receiver>()
        // Copy a committed prefix under the response's private guard. Its
        // producer may continue appending and unrelated flights keep running.
        private val prefixCopy = Any()
        private var body: ByteArray? = null
        private var end = 0
        private var at = 0L
        private var lastReadNs = 0L
        private var expected = 0
        private var advancedNs = 0L
        private var received = 0
        private var finishing = false
        internal fun declared(size: Int, nowNs: Long) {
            synchronized(this@ArchiveFragmentFlights) {
                if (active[key] !== this || size <= 0 || expected != 0) return
                expected = size
                advancedNs = nowNs
            }
        }

        // Ordinary graph reads expose counts only. Never lend their array,
        // credit indexed reconstruction or infer progress from elapsed time.
        internal fun progress(count: Int, arrivedAt: Long) {
            synchronized(this@ArchiveFragmentFlights) {
                if (active[key] !== this || count <= received || count > expected) return
                received = count
                advancedNs = arrivedAt
            }
        }

        // This only controls how long to subscribe. It never admits even
        // one byte to playback.
        internal fun extension(limit: Long): Long = synchronized(this@ArchiveFragmentFlights) {
            if ((!finishing && active[key] !== this) || expected <= 0 || expected > limit ||
                (key.media.length >= 0 && key.media.length != expected.toLong())) return 0L
            return extensionMs(expected, maxOf(end, received), (System.nanoTime() - advancedNs) / 1_000_000L)
        }

        // The optional previous GOP may finish on the preparation worker
        // only when the body (not just its headers) has actually advanced.
        // Do not copy, join, or lend the unvalidated response to this probe.
        internal fun advancingBody(limit: Long, nowNs: Long): Boolean =
            active[key] === this && expected > 0 && expected <= limit &&
                (key.media.length < 0 || key.media.length == expected.toLong()) &&
                maxOf(received, end).toLong() * 2 >= expected &&
                nowNs - advancedNs in 0L..50_000_000L

        internal fun prefix(bytes: ByteArray, committed: Int, arrivedAt: Long) {
            synchronized(this@ArchiveFragmentFlights) {
                if (active[key] !== this || committed <= end || committed > bytes.size ||
                    (body != null && body !== bytes) || (expected > 0 && expected != bytes.size)) return
                expected = bytes.size
                advancedNs = arrivedAt
                if (committed == bytes.size) {
                    // Hold the last extent until the producer validates it.
                    // The overlap clock ends at the network read, never at
                    // the later validation or subscriber wake-up.
                    lastReadNs = arrivedAt
                    body = null
                    end = committed
                    return
                }
                body = bytes
                end = committed
                at = arrivedAt
                waiting.forEach { it.signalPrefix() }
            }
        }
        private var mediaEnd=0
        internal fun boundary(bytes:ByteArray, extent:Int) {
            synchronized(this@ArchiveFragmentFlights) {
                if (active[key]!==this || body!==bytes || end !in 1 until extent ||
                    bytes.size-extent !in 32..4096 || mediaEnd!=0) return
                mediaEnd=extent
                waiting.forEach { it.signalPrefix() }
            }
        }
        internal fun boundaryFor(committed:Int):Int =
            if (body!=null && active[key]===this && committed in 1 until mediaEnd) mediaEnd else 0

        internal fun forgetPrefix() {
            body = null
            mediaEnd = 0
            expected = 0
            received = 0
            lastReadNs = 0L
        }

        internal fun withdraw() {
            synchronized(this@ArchiveFragmentFlights) { forgetPrefix() }
            // A failed producer may now wipe its original allocation. Wait
            // only for a bounded copy already holding this response's guard.
            synchronized(prefixCopy) { }
        }
        internal fun copyPrefix(limit: Long, offset: Int, target: ByteArray?, advanced: Semaphore? = null): Triple<ByteArray,Int,Long>? =
            synchronized(prefixCopy) {
                val (bytes, committed, arrivedAt) = synchronized(this@ArchiveFragmentFlights) {
                    advanced?.drainPermits()
                    if (active[key] !== this) return null
                    val current = body ?: return null
                    if (end <= offset || current.size > limit || (target != null && target.size != current.size)) return null
                    Triple(current, end, at)
                }
                val copy = target ?: ByteArray(bytes.size)
                bytes.copyInto(copy, offset, offset, committed)
                Triple(copy, committed, arrivedAt)
            }
        fun finish(bytes: ByteArray?, freshness: ArchiveResponseFreshness.Outcome, network: Any?,
                   early: FiniteArchiveMetadataReuse.EarlyInput? = null) {
            val completion = synchronized(this@ArchiveFragmentFlights) {
                if (active[key] !== this) null else {
                    body = null
                    active.remove(key)
                    val eligible = network == key.network && (freshness == ArchiveResponseFreshness.Outcome.FRESH ||
                        freshness == ArchiveResponseFreshness.Outcome.MISSING_LIFETIME)
                    val subscribers = waiting.toList()
                    waiting.clear()
                    finishing = eligible && bytes != null && subscribers.isNotEmpty()
                    Triple(subscribers, lastReadNs, bytes.takeIf { eligible })
                }
            }
            if (completion == null) {
                synchronized(prefixCopy) { }
                return
            }
            val (subscribers, arrivedAt, accepted) = completion
            try {
                // The producer still owns the complete bytes until finish
                // returns. Copies and even a racing retirement never run
                // beneath the registry monitor.
                subscribers.forEach {
                    it.deliver(accepted, early, arrivedAt)
                    it.signalComplete()
                }
            } finally {
                synchronized(this@ArchiveFragmentFlights) { finishing = false }
                subscribers.forEach { it.signalComplete() }
                synchronized(prefixCopy) { }
            }
        }
        override fun close() = finish(null, ArchiveResponseFreshness.Outcome.NOT_REQUESTED, null)
    }

    inner class Receiver internal constructor(private val source: Publisher, private val limit: Long) {
        internal fun matches(body: FiniteArchiveMetadataReuse.CameraBody) = source.matches(body)
        private val ready = CountDownLatch(1)
        // #178 had indexed overlaps as short as 3 ms. Wake the private
        // indexer on its first new extent instead of polling every 6 ms.
        // Writes coalesce under the registry lock and never await a reader.
        private val advanced = Semaphore(0)
        internal fun signalPrefix() {
            if (advanced.availablePermits() == 0) advanced.release()
        }
        private var pending: ByteArray? = null

        private var earlyInput: FiniteArchiveMetadataReuse.EarlyInput? = null

        private var lastReadNs = 0L

        internal fun signalComplete() { ready.countDown(); signalPrefix() }

        internal fun deliver(bytes: ByteArray?, early: FiniteArchiveMetadataReuse.EarlyInput?, arrivedAt: Long) {
            if (bytes == null || bytes.isEmpty() || bytes.size > limit) return
            if (!synchronized(this@ArchiveFragmentFlights) { this in receivers }) return
            val copy = bytes.copyOf()
            val accepted = synchronized(this@ArchiveFragmentFlights) {
                if (this !in receivers) false else {
                    pending = copy
                    lastReadNs = arrivedAt
                    earlyInput = early?.takeIf { it.size == bytes.size }
                    true
                }
            }
            if (!accepted) copy.fill(0)
        }

        internal fun retire(): ByteArray? {
            val released = pending.also { pending = null }
            earlyInput = null
            signalComplete()
            return released
        }

        fun take(timeoutMs: Long, onEarly: ((FiniteArchiveMetadataReuse.FragmentUsage) -> Unit)? = null): ByteArray? =
            takeUntil(timeoutMs, null, onEarly)

        fun takeUntil(timeoutMs: Long, runwayMs: (() -> Long)?,
                      onEarly: ((FiniteArchiveMetadataReuse.FragmentUsage) -> Unit)? = null): ByteArray? =
            takeIndexed(timeoutMs, runwayMs, null, onEarly = onEarly)

        // Only for private indexed reconstruction. The observer cannot publish
        // media before finish validates the exact entity, network and expiry.
        internal fun takeIndexed(timeoutMs: Long, runwayMs: (() -> Long)?, observer: ProgressiveReadObserver?,
                      completionMs: (() -> Long)? = null,
                      onEarly: ((FiniteArchiveMetadataReuse.FragmentUsage) -> Unit)? = null): ByteArray? {
            var scratch: ByteArray? = null
            var committed = 0
            var boundarySent=false
            try {
                if (runwayMs == null && observer == null) {
                    if (!ready.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
                } else {
                    val startedNs = System.nanoTime()
                    var extendedAt = -1L
                    while (true) {
                        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
                        var budget = minOf(timeoutMs - elapsed, runwayMs?.invoke() ?: timeoutMs)
                        if (budget <= 0L || extendedAt >= 0L) {
                            val remaining = completionMs?.invoke() ?: return null
                            if (remaining <= 0L) return null
                            // #175: a usable response finished just 25 ms after a
                            // timeout. Keep its private observer, owner and receipt
                            // while recent progress justifies staying with it.
                            val extension = synchronized(this@ArchiveFragmentFlights) {
                                if (pending != null) null else source.extension(limit)
                            } ?: break
                            if (extendedAt < 0L) extendedAt = minOf(elapsed, timeoutMs)
                            budget = minOf(remaining, extendedAt + extension - elapsed)
                            if (budget <= 0L) return null
                        }
                        if (observer != null) {
                            val prefix = source.copyPrefix(limit, committed, scratch, advanced)
                            if (prefix != null) {
                                val (target, end, at) = prefix
                                scratch = target
                                if (committed == 0) observer.declaredBuffer(target, true)
                                observer.read(target, committed, end - committed, at)
                                committed = end
                            }
                            if (!boundarySent) {
                                val extent=synchronized(this@ArchiveFragmentFlights) { source.boundaryFor(committed) }
                                if (extent!=0 && observer.acceptsTail()) {
                                    boundarySent=true
                                    observer.singleBody(extent)
                                }
                            }
                            if (prefix!=null) continue
                        }
                        val tick = minOf(budget, RECHECK_MS)
                        val complete = if (observer == null) ready.await(tick, TimeUnit.MILLISECONDS) else {
                            if (ready.count != 0L) advanced.tryAcquire(tick, TimeUnit.MILLISECONDS)
                            ready.count == 0L
                        }
                        if (complete) {
                            if ((runwayMs?.invoke() ?: timeoutMs) <= 0L && (completionMs?.invoke() ?: 0L) <= 0L)
                                return null
                            break
                        }
                    }
                }
                val (validated, early, arrivedAt) = synchronized(this@ArchiveFragmentFlights) {
                    Triple(pending ?: return null, earlyInput, lastReadNs).also { pending = null }
                }
                try {
                    early?.let { onEarly?.invoke(FiniteArchiveMetadataReuse.FragmentUsage(it.ticket, it.size,
                        prefetched = true, early = it, direct = true)) }
                } catch (failure: Throwable) {
                    validated.fill(0)
                    throw failure
                }
                if (synchronized(this@ArchiveFragmentFlights) { retired }) {
                    validated.fill(0)
                    return null
                }
                val target = scratch ?: return validated
                // A redirect, replaced allocation or mismatch cannot qualify a
                // reconstruction. Preserve the validated complete path.
                if (arrivedAt == 0L || target.size != validated.size || (0 until committed).any { target[it] != validated[it] })
                    return validated
                validated.copyInto(target, committed, committed)
                validated.fill(0)
                checkNotNull(observer).read(target, committed, target.size - committed, arrivedAt)
                scratch = null
                return target
            } finally {
                val unused = synchronized(this@ArchiveFragmentFlights) {
                    source.waiting.remove(this)
                    receivers.remove(this)
                    retire()
                }
                unused?.fill(0)
                scratch?.let { try { observer?.decline() } finally { it.fill(0) } }
            }
        }
    }

    // A completed publisher can still have a private copy waiting for a
    // subscriber. Neither that nor a different label makes the body cold.
    @Synchronized internal fun vacantForTrial(body: FiniteArchiveMetadataReuse.CameraBody) =
        !retired && active.keys.none { it.media.body() == body } && receivers.none { it.matches(body) }

    @Synchronized fun publish(key: Key): Publisher? {
        if (retired || active.size >= MAX_FLIGHTS || key in active) return null
        return Publisher(key).also { active[key] = it }
    }

    // A duplicate prefetch job can exit before the original publisher.
    // Observe that exact owner without taking a receiver slot or media copy.
    @Synchronized fun progressingPublisher(key: Key, limit: Long, nowNs: Long): Publisher? =
        active[key]?.takeIf { !retired && it.advancingBody(limit,nowNs) }

    @Synchronized fun advancingPrior(key: Key, limit: Long, nowNs: Long): Boolean =
        !retired && active[key]?.advancingBody(limit, nowNs) == true

    fun join(key: Key, limit: Long): Receiver? = subscribe(key,limit,1)

    // During consecutive edits the outgoing candidate can still be draining
    // the exact input needed by its successor. Both consumers have their own
    // fetch budget, scratch and cancellation. No third subscriber or cache.
    fun successor(key: Key, limit: Long): Receiver? = subscribe(key,limit,2)

    @Synchronized private fun subscribe(key:Key, limit:Long, max:Int):Receiver? {
        val source = active[key] ?: return null
        if (source.waiting.size >= max || receivers.size >= MAX_FLIGHTS || limit <= 0L) return null
        return Receiver(source, limit).also {
            source.waiting += it
            receivers += it
        }
    }

    fun clear() {
        // Also retire copies delivered before this epoch ended but still
        // waiting for their subscriber. They are no longer active publishers.
        val unused = synchronized(this) {
            retired = true
            // The registry retires its private copies only. Each producer
            // still waits for a borrowed prefix before it can wipe the body.
            active.values.forEach { it.forgetPrefix(); it.waiting.clear() }
            active.clear()
            val unused = receivers.mapNotNull { it.retire() }
            receivers.clear()
            unused
        }
        unused.forEach { it.fill(0) }
    }

    companion object {
        internal const val MAX_EXTENSION_MS = 650L
        internal fun extensionMs(size: Int, received: Int, idleMs: Long): Long = when {
            size <= 0 || received !in 0..size || idleMs !in 0L..250L -> 0L
            received == 0 -> 225L
            received >= size / 2 -> MAX_EXTENSION_MS
            else -> 450L
        }

        private const val MAX_FLIGHTS = 16
        private const val RECHECK_MS = 25L
    }
}
