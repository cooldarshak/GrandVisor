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
    private var sibling: ArchiveCameraInit<T>? = null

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
    fun prefixObserver() = object : ProgressiveReadObserver {
        private var exact: ByteArray? = null
        override fun buffer(bytes: ByteArray) = Unit
        override fun declaredBuffer(bytes: ByteArray, exactExtent: Boolean) {
            exact = bytes.takeIf { exactExtent }
        }
        override fun read(bytes: ByteArray, offset: Int, count: Int, arrivedAt: Long) {
            if (bytes === exact) synchronized(this@ArchiveCameraInit) {
                publisher?.prefix(bytes, offset + count, arrivedAt)
            }
        }
        override fun decline() {
            exact = null
            synchronized(this@ArchiveCameraInit) { publisher?.withdraw() }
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
        ready.countDown()
        publisher?.close()
        publisher = null
    }
}
