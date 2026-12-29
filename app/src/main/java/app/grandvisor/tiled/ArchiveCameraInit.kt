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

    @Synchronized fun resolve(init: T?) {
        if (closed || ready.count == 0L) return
        try {
            verified = init
            if (init != null) publisher = open?.invoke(init)
        } finally {
            ready.countDown()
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

    // Called inside runInterruptible, after the response socket has closed.
    // A cancelled edit still runs the reader's wipe and reservation cleanup.
    fun await(): Pair<T, ArchiveFragmentFlights.Publisher>? {
        ready.await()
        return synchronized(this) { (verified ?: return null) to (publisher ?: return null) }
    }

    @Synchronized override fun close() {
        closed = true
        open = null
        verified = null
        ready.countDown()
        publisher?.close()
        publisher = null
    }
}
