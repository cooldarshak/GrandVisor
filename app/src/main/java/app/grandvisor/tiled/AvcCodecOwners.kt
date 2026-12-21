package app.grandvisor.tiled

/** Per playback host. A codec counts from creation through successful release,
 * including configure, overlap and teardown. Failed release remains unverified. */
internal class AvcCodecOwners {
    private var generation = 0L
    private val live = mutableSetOf<Long>()
    private val running = mutableSetOf<Long>()
    private var failures = 0L
    private var releaseFailures = 0L
    @Volatile var count = 0
        private set

    @Synchronized fun created(): Long {
        val id = ++generation
        live.add(id)
        count = live.size + releaseFailures.toInt()
        return id
    }

    @Synchronized fun started(id: Long) {
        check(id in live && running.add(id))
    }

    @Synchronized fun finish(id: Long, completed: Boolean, released: Boolean) {
        check(live.remove(id))
        running.remove(id)
        if (!completed) failures++
        if (!released) releaseFailures++
        count = live.size + releaseFailures.toInt()
    }

    @Synchronized fun singleRunning() = running.size == 1 && count == 1
    @Synchronized fun activeGeneration(): Long? = running.singleOrNull()?.takeIf { count == 1 }
    @Synchronized fun report() = "generation=$generation owned=$count running=${running.size} " +
        "interruptedOrFailed=$failures releaseFailures=$releaseFailures"
}
