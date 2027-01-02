package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch

/**
 * Rendezvous for one camera's selected map and first body. The map worker
 * never waits for media. Whichever arrives second registers the exact flight
 * before foreground preparation can race the still-running download.
 * Only the optional reader owns the bytes and the publication.
 */
internal class ArchiveCameraInit<T : Any> : AutoCloseable {
    private val ready = CountDownLatch(1)
    private var verified: T? = null
    private var open: ((T) -> ArchiveFragmentFlights.Publisher?)? = null
    private var publisher: ArchiveFragmentFlights.Publisher? = null
    private var closed = false
    private var declaredNs = 0L
    private var prefixNs = 0L
    private var exact: ByteArray? = null
    private var observer: CameraPrefixObserver? = null
    private fun withdrawDeclaration() {
        if (exact != null) publisher?.withdraw()
        exact = null
        committed = 0
        declaredNs = 0
        prefixNs = 0
        mediaEnd = 0
    }
    private var committed = 0
    private var mediaEnd = 0
    private var sibling: ArchiveCameraInit<T>? = null

    companion object {
        /** Estimate capacity for a selected body independently of the number
         * of metadata workers. The admission check still charges active reads. */
        fun selectedProbeDemand(feeds: Int, incoming: Int, reserveMs: Long, competing: Int): Int? = when {
            feeds in 2..app.grandvisor.AppState.MAX_SINGLE_DECODER_FEEDS && incoming == 1 &&
                reserveMs >= ArchiveCameraChange.METADATA_OVERLAP_MS -> (feeds + 2).coerceIn(5,8)
            feeds in 3..6 && incoming in 2 until feeds && reserveMs >= 12_000L && competing == 0 -> feeds + 2
            else -> null
        }

        // A completed selected body releases one slot even if no further map
        // finishes. Never wake another read on cancellation or after this
        // metadata phase has handed control to the foreground probe.
        fun onBodySlotReleased(job: kotlinx.coroutines.Job, remainingMaps: java.util.concurrent.atomic.AtomicInteger,
                               recheck: () -> Unit) {
            job.invokeOnCompletion { failure ->
                if (failure == null && remainingMaps.get() > 0) recheck()
            }
        }

        fun <T> firstEligible(waiting: Map<Int, T>, eligible: (T) -> Boolean): Int? =
            waiting.entries.firstOrNull { eligible(it.value) }?.key

        // A batch of N metadata requests is not a device ceiling. Charge
        // every map slot even when some callbacks have already finished.
        // Grant at most one extra selected body, reserving another slot
        // for playback. A fallback budget of four cannot qualify.
        fun extraSelectedRoom(capacity: Int, workers: Int, reserveMs: Long, incoming: Int, height: Int?,
                              thermal: Int, programme: Int, preparations: Int, owned: Int): Boolean =
            capacity in 5..8 && workers in 2..capacity-2 && incoming in 1..workers &&
                app.grandvisor.CameraDemand.smallCameraRung(height) &&
                reserveMs >= (if (incoming == 1) ArchiveCameraChange.METADATA_OVERLAP_MS else 12_000L) &&
                thermal in 0..2 && programme == 0 && owned in 0..workers && preparations in 0..owned

        // Two map requests, one selected camera body, one missing programme
        // parent, and one slot kept idle for real playback demand. Count
        // network work, not cameras. A four-slot fallback cannot qualify.
        fun pairOverlap(capacity: Int, workers: Int, exactHeight: Int?, height: Int?,
                        reserveMs: Long, thermal: Int, programme: Int,
                        preparations: Int, owned: Int): Boolean =
            capacity in 5..8 && workers == 2 && exactHeight != null && exactHeight in 1..1080 &&
                height == exactHeight && reserveMs >= 12_000L && thermal in 0..2 &&
                programme == 0 && owned in 0..3 && preparations in 0..owned

        // Metadata may finish while Main is sampling the producer clock.
        // Recompute the two independent video lanes at dispatch, charging
        // unfinished maps and actual programme traffic at that instant.
        fun priorBlock(workers: Int, unfinished: Int, reserveMs: Long,
                       programme: Int, heat: Int): String? = when {
            programme != 0 -> "PROGRAMME_READ"
            heat !in 0..2 -> "THERMAL"
            reserveMs < 12_000L -> "RESERVE"
            workers !in 2..8 || unfinished !in 0..workers - 2 -> "MAP_BUSY"
            else -> null
        }

        /** The selected body can overlap its own init when two worker
         * slots remain. Keep one free for programme refill. This narrower
         * case never authorizes prior reads, batches or a second body. */
        fun selectedOverlap(workers:Int, unfinished:Int, programme:Int, preparations:Int, owned:Int,
                            reserveMs:Long, thermal:Int, incoming:Int, height:Int?):Boolean {
            if (incoming!=1 || !app.grandvisor.CameraDemand.smallCameraRung(height) ||
                workers !in 3..8 || unfinished !in 0..workers-2 ||
                programme!=0 || preparations<0 || owned !in 0..workers-2 || preparations>owned ||
                reserveMs<ArchiveCameraChange.METADATA_OVERLAP_MS || thermal !in 0..2) return false
            return true
        }

        /** One selected camera may use a spare transport while its own map loads.
         * Count outstanding metadata, competing batches and actual programme
         * transfers. Keep a lane for audio/refill even with healthy reserve. */
        fun spareRead(capacity: Int, unfinished: Int, programme: Int, preparations: Int, owned: Int,
                      reserveMs: Long, thermal: Int): Boolean {
            if (capacity !in 3..8 || unfinished !in 0 until capacity || programme !in 0 until capacity ||
                preparations !in 0 until capacity || owned < 0 || reserveMs < 12_000L || thermal !in 0..2)
                return false
            val charged = maxOf(unfinished, owned) + programme + (preparations - owned).coerceAtLeast(0)
            return charged + 2 <= capacity
        }
    }

    // One prior and one normal body can start on the same selected map.
    // Their flights, response owners, cancellation and close are independent.
    @Synchronized fun priorBinding(): ArchiveCameraInit<T>? {
        if (closed || sibling != null) return null
        val prior = ArchiveCameraInit<T>()
        if (ready.count == 0L) prior.resolve(verified) else sibling = prior
        return prior
    }

    @Synchronized fun resolve(init: T?) {
        if (closed || ready.count == 0L) return
        try {
            verified = init
            if (init != null) publisher = open?.invoke(init)
            // A fast body can precede its own initialization. Replay its
            // latest extent only after the selected map has been verified.
            exact?.let {
                publisher?.declared(it.size, declaredNs)
                if (committed > 0) publisher?.prefix(it, committed, prefixNs)
                if (mediaEnd>committed) publisher?.boundary(it,mediaEnd)
            }
        } finally {
            ready.countDown()
            sibling?.resolve(init)
            sibling = null
        }
    }

    @Synchronized fun attach(start: (T) -> ArchiveFragmentFlights.Publisher?): Boolean {
        if (closed) return false
        if (ready.count == 0L) {
            publisher = verified?.let(start)
            return publisher != null
        }
        open = start
        return true
    }

    // Publish only known extents, after the exact initialization is bound.
    // Early bytes remain private until complete media inspection succeeds.
    @Synchronized fun prefixObserver(): ProgressiveReadObserver = object : CameraPrefixObserver {
        override fun acceptsTail() = synchronized(this@ArchiveCameraInit) { !closed && observer === this && exact!=null }
        override fun singleBody(end:Int):Boolean = synchronized(this@ArchiveCameraInit) {
            val bytes=exact ?: return@synchronized false
            if (closed || observer !== this || mediaEnd!=0 || committed<=0 || committed>=end || bytes.size-end !in 32..4096) return@synchronized false
            mediaEnd=end
            // This is a candidate boundary only. The receiving native reader
            // checks the sample table and lifetime independently on its copy.
            publisher?.boundary(bytes,end)
            true
        }
        override fun buffer(bytes: ByteArray) = Unit
        override fun declaredBuffer(bytes: ByteArray, exactExtent: Boolean) {
            synchronized(this@ArchiveCameraInit) {
                if (closed || observer !== this) return
                withdrawDeclaration()
                if (!exactExtent || bytes.isEmpty()) return
                exact = bytes
                declaredNs = System.nanoTime()
                publisher?.declared(bytes.size, declaredNs)
            }
        }
        override fun read(bytes: ByteArray, offset: Int, count: Int, arrivedAt: Long) {
            synchronized(this@ArchiveCameraInit) {
                if (closed || observer !== this || bytes !== exact) return
                if (offset != committed || count <= 0 || count > bytes.size - offset) {
                    withdrawDeclaration()
                    return
                }
                committed += count
                prefixNs = arrivedAt
                publisher?.prefix(bytes, committed, arrivedAt)
            }
        }
        override fun decline() {
            synchronized(this@ArchiveCameraInit) {
                if (!closed && observer === this) withdrawDeclaration()
            }
        }
    }.also {
        if (!closed) {
            withdrawDeclaration()
            observer = it
        }
    }

    // Called inside runInterruptible, after the response socket has closed.
    // A cancelled edit still runs the reader's wipe and reservation cleanup.
    fun await(): Pair<T, ArchiveFragmentFlights.Publisher>? {
        ready.await()
        return synchronized(this) { (verified ?: return null) to (publisher ?: return null) }
    }

    @Synchronized override fun close() {
        closed = true
        sibling?.resolve(null)
        sibling = null
        open = null
        verified = null
        observer = null
        withdrawDeclaration()
        ready.countDown()
        publisher?.close()
        publisher = null
    }
}
