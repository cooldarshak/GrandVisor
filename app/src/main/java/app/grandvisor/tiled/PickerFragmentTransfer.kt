package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One in-flight, validated picker body can move to one exact replacement
 * reader. The programme player never subscribes. A finished picker without
 * a subscriber still uses the ordinary bounded picker cache.
 *
 * No payload is copied. After offer succeeds the picker relinquishes the
 * array. Cancellation before take wipes it here, afterwards the normal
 * archive inspection/retirement path owns it.
 */
internal class PickerFragmentTransfer(
    private val owner: FiniteArchiveMetadataReuse.WarmReceipt,
    private val source: Source,
    private val ticket: Long,
    private val untilMs: Long,
    private val nowMs: () -> Long,
) {
    class Source(
        val key: FiniteArchiveMetadataReuse.FragmentKey, val network: Any,
        val label: String, val height: Int, val variant: String, val programmeStartUs: Long,
    ) {
        fun matches(other: Source): Boolean = key == other.key && network == other.network &&
            label == other.label && height > 0 && height == other.height &&
            variant == other.variant && programmeStartUs == other.programmeStartUs
    }

    class Delivery(val bytes: ByteArray, val pickerId: Long, val epoch: Long)
    private val done = CountDownLatch(1)
    private var maxBytes = 0L
    private var expires = 0L
    private var pending: ByteArray? = null
    @Volatile var waiting = false
        private set

    // A queued delivery must stay reachable until taken or retired.
    internal fun drained(): Boolean = done.count == 0L && !waiting

    fun matches(request: Source, mediaEpoch: Long): Boolean =
        ticket == mediaEpoch && owner.mediaCurrent(ticket) && source.matches(request)

    @Synchronized fun offer(bytes: ByteArray, freshUntilMs: Long): Boolean {
        val now = nowMs()
        if (!waiting || done.count == 0L || !owner.mediaCurrent(ticket) || now >= untilMs ||
            now >= freshUntilMs || bytes.isEmpty() || bytes.size > maxBytes ||
            (source.key.length >= 0 && source.key.length != bytes.size.toLong())) return false
        pending = bytes
        expires = freshUntilMs
        done.countDown()
        return true
    }

    fun finish() = done.countDown()

    @Synchronized fun retire() {
        pending?.fill(0)
        pending = null
        finish()
    }

    fun take(limit: Long, remainingMs: () -> Long): Delivery? {
        val start = System.nanoTime()
        val budget = minOf(untilMs - nowMs(), remainingMs(), MAX_WAIT_MS)
        if (budget <= 0L || limit <= 0 || source.key.length > limit) return null
        synchronized(this) {
            // A superseded edit can withdraw before offer. Its replacement
            // may subscribe to the same live receipt. An offer, retirement
            // or source completion permanently closes admission via done.
            if (waiting || done.count == 0L || !owner.mediaCurrent(ticket)) return null
            maxBytes = limit
            waiting = true
        }
        try {
            // The clock watcher can shorten the budget as the renderer consumes
            // a cut or the programme loses reserve. Never extend the initial cap.
            while (done.count != 0L) {
                if (!owner.mediaCurrent(ticket) || Thread.currentThread().isInterrupted) return null
                val elapsed = (System.nanoTime() - start) / 1_000_000L
                val left = minOf(budget - elapsed, untilMs - nowMs(), remainingMs())
                if (left <= 0L) break
                done.await(minOf(left, 50L), TimeUnit.MILLISECONDS)
            }
            // A clock deadline ends waiting. An already offered, still fresh
            // body can serve a later cut after the caller checks its frontier.
            synchronized(this) {
                if (Thread.currentThread().isInterrupted) return null
                val data = pending ?: return null
                if (!owner.mediaCurrent(ticket) || nowMs() >= minOf(expires, untilMs)) return null
                val delivery = Delivery(data,owner.id,owner.epoch)
                pending = null
                owner.preparedFragment()
                owner.consumedFragment()
                return delivery
            }
        } finally {
            synchronized(this) {
                waiting = false
                pending?.fill(0)
                pending = null
            }
        }
    }

    companion object {
        private const val MAX_WAIT_MS = 1_200L

        /** The target may be an unread internal cut in the current parent.
         * A past parent start is not itself a missed splice. Reserve queue
         * lead and a foreground retry, with six seconds of programme left. */
        fun waitMs(clock: ArchiveStartupClock, ageMs: Long, startUs: Long, durationUs: Long,
                   completing: Boolean = false): Long {
            val bufferMs = clock.programmeBufferMs ?: return 0L
            if (bufferMs <= 0 || !clock.advancing || !clock.upcomingCameraChange || clock.positionMs < 0 ||
                !ArchiveCameraChange.indexedCutsAllowed(clock.speed) || ageMs < 0 ||
                startUs < 0 || durationUs <= 0 || startUs > Long.MAX_VALUE - durationUs) return 0L
            val reserve = (bufferMs / maxOf(1.0,clock.speed.toDouble())).toLong() - 6_000L
            if (reserve <= ageMs) return 0L
            var last = startUs
            for (cut in clock.queuedCutsUs)
                if (cut > last && cut < startUs + durationUs && ArchiveCameraChange.unread(cut,clock.rendererReadUs))
                    last = cut
            if (last / 1_000L <= clock.positionMs || !ArchiveCameraChange.unread(last,clock.rendererReadUs)) return 0L
            val available = ((last / 1000.0 - clock.positionMs) / clock.speed).toLong()
            // Only a matching response with recent progress can spend part of the
            // retry allowance. Never borrow from playback reserve or the queue guard.
            val fallback = if (completing) 180L else clock.recentReadMs.coerceIn(500L,1_000L)
            val cap = if (completing) MAX_WAIT_MS + ArchiveFragmentFlights.MAX_EXTENSION_MS else MAX_WAIT_MS
            return (minOf(reserve, available - ArchiveCameraChange.QUEUE_LEAD_MS - fallback) - ageMs)
                .coerceIn(0L, cap)
        }
    }
}
