package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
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
        internal var receiver: Receiver? = null
        fun finish(bytes: ByteArray?, freshness: ArchiveResponseFreshness.Outcome, network: Any?,
                   early: FiniteArchiveMetadataReuse.EarlyInput? = null) {
            synchronized(this@ArchiveFragmentFlights) {
                if (active[key] !== this) return
                active.remove(key)
                val eligible = network == key.network && (freshness == ArchiveResponseFreshness.Outcome.FRESH ||
                    freshness == ArchiveResponseFreshness.Outcome.MISSING_LIFETIME)
                val waiting = receiver
                receiver = null
                waiting?.deliver(if (eligible) bytes else null, early)
            }
        }
        override fun close() = finish(null, ArchiveResponseFreshness.Outcome.NOT_REQUESTED, null)
    }

    inner class Receiver internal constructor(private val source: Publisher, private val limit: Long) {
        private val ready = CountDownLatch(1)
        private var pending: ByteArray? = null

        private var earlyInput: FiniteArchiveMetadataReuse.EarlyInput? = null

        internal fun deliver(bytes: ByteArray?, early: FiniteArchiveMetadataReuse.EarlyInput?) {
            try {
                if (bytes != null && bytes.isNotEmpty() && bytes.size <= limit) {
                    pending = bytes.copyOf()
                    earlyInput = early?.takeIf { it.size == bytes.size }
                }
            } finally { ready.countDown() }
        }

        internal fun retire() {
            pending?.fill(0)
            pending = null
            earlyInput = null
            ready.countDown()
        }

        fun take(timeoutMs: Long, onEarly: ((FiniteArchiveMetadataReuse.FragmentUsage) -> Unit)? = null): ByteArray? =
            takeUntil(timeoutMs, null, onEarly)

        fun takeUntil(timeoutMs: Long, runwayMs: (() -> Long)?,
                      onEarly: ((FiniteArchiveMetadataReuse.FragmentUsage) -> Unit)? = null): ByteArray? {
            try {
                if (runwayMs == null) {
                    if (!ready.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
                } else {
                    val startedNs = System.nanoTime()
                    while (true) {
                        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
                        val budget = minOf(timeoutMs - elapsed, runwayMs())
                        if (budget <= 0L) return null
                        if (ready.await(minOf(budget, RECHECK_MS), TimeUnit.MILLISECONDS)) {
                            if (runwayMs() <= 0L) return null
                            break
                        }
                    }
                }
                synchronized(this@ArchiveFragmentFlights) {
                    earlyInput?.let {
                        onEarly?.invoke(FiniteArchiveMetadataReuse.FragmentUsage(it.ticket, it.size,
                            prefetched = true, early = it, direct = true))
                    }
                    return pending.also { pending = null }
                }
            } finally {
                synchronized(this@ArchiveFragmentFlights) {
                    if (source.receiver === this) source.receiver = null
                    receivers.remove(this)
                    retire()
                }
            }
        }
    }

    @Synchronized fun publish(key: Key): Publisher? {
        if (retired || active.size >= MAX_FLIGHTS || key in active) return null
        return Publisher(key).also { active[key] = it }
    }

    @Synchronized fun join(key: Key, limit: Long): Receiver? {
        val source = active[key] ?: return null
        if (source.receiver != null || receivers.size >= MAX_FLIGHTS || limit <= 0L) return null
        return Receiver(source, limit).also {
            source.receiver = it
            receivers += it
        }
    }

    @Synchronized fun clear() {
        // Also retire copies delivered before this epoch ended but still
        // waiting for their subscriber. They are no longer active publishers.
        retired = true
        active.values.forEach { it.receiver = null }
        active.clear()
        receivers.forEach { it.retire() }
        receivers.clear()
    }

    private companion object {
        const val MAX_FLIGHTS = 16
        const val RECHECK_MS = 25L
    }
}
