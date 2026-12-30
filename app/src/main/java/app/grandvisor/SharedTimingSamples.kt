package app.grandvisor

/** One publication per timing owner and sample type. A simultaneous miss may
 * sample twice, but never blocks the draw thread on a Cast worker or shares
 * a mutable cursor, scratch buffer or native handle. */
internal class SharedTimingSamples {
    internal class Latest<T> {
        private class Entry<T>(val epoch: Long, val utc: Long, val mode: Int, val revision: Long,
                               val source: Any?, val value: T)
        @Volatile private var latest: Entry<T>? = null

        fun read(epoch: Long, utc: Long, mode: Int, revision: Long, source: Any?, compute: () -> T): T {
            val hit = latest
            if (hit != null && hit.epoch == epoch && hit.utc == utc && hit.mode == mode &&
                hit.revision == revision && hit.source === source) return hit.value
            return compute().also { latest = Entry(epoch, utc, mode, revision, source, it) }
        }
    }

    val tower = Latest<TowerSample>()
    val cars = Latest<List<Car>>()
}
