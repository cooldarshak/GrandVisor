package app.grandvisor.tiled

/** Per playback host. A codec counts from creation through successful release,
 * including configure, overlap and teardown. Failed release remains unverified. */
internal class AvcCodecOwners {
    /** Updated only by the decoding worker and published at terminal release. */
    class Slots {
        var inputAcquired = 0L
        var inputQueued = 0L
        var outputAcquired = 0L
        var outputReturned = 0L
        var unmatchedOutput = 0L
    }

    private data class Terminal(val id: Long, val inputAcquired: Long, val inputQueued: Long,
                                val outputAcquired: Long, val outputReturned: Long,
                                val unmatchedOutput: Long, val cancelledOrFailed: Boolean, val released: Boolean)

    data class Snapshot(val generation: Long, val owned: Int, val live: List<Long>, val running: List<Long>,
                        val releaseFailures: Long)

    private var generation = 0L
    private val live = mutableSetOf<Long>()
    private val running = mutableSetOf<Long>()
    private var failures = 0L
    private var releaseFailures = 0L
    private val terminals = ArrayDeque<Terminal>()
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

    @Synchronized fun finish(id: Long, completed: Boolean, released: Boolean, slots: Slots? = null) {
        check(live.remove(id))
        running.remove(id)
        if (!completed) failures++
        if (!released) releaseFailures++
        count = live.size + releaseFailures.toInt()
        if (slots != null) {
            if (terminals.size == RECENT_TERMINALS) terminals.removeFirst()
            terminals.addLast(Terminal(id, slots.inputAcquired, slots.inputQueued, slots.outputAcquired,
                slots.outputReturned, slots.unmatchedOutput, !completed, released))
        }
    }

    @Synchronized fun singleRunning() = running.size == 1 && count == 1
    @Synchronized fun activeGeneration(): Long? = running.singleOrNull()?.takeIf { count == 1 }
    @Synchronized fun snapshot() = Snapshot(generation, count, live.sorted(), running.sorted(), releaseFailures)
    @Synchronized fun report(attemptGeneration: Long? = null) = buildString {
        append("generation=$generation owned=$count running=${running.size} ")
        append("interruptedOrFailed=$failures releaseFailures=$releaseFailures")
        if (attemptGeneration != null && attemptGeneration > 0) append(" attemptGeneration=$attemptGeneration")
        val terminal = if (attemptGeneration == null) terminals.maxByOrNull { it.id }
            else terminals.firstOrNull { it.id == attemptGeneration }
        terminal?.let {
            append(" terminalGeneration=${it.id} inputAcquired=${it.inputAcquired} inputQueued=${it.inputQueued}")
            append(" outputAcquired=${it.outputAcquired} outputReturned=${it.outputReturned}")
            append(" unmatchedOutput=${it.unmatchedOutput} terminalInterruptedOrFailed=${it.cancelledOrFailed} terminalReleased=${it.released}")
        }
    }

    private companion object {
        const val RECENT_TERMINALS = 8
    }
}
