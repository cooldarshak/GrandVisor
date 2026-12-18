package app.grandvisor

/**
 * A composition attempt, not its coroutine, owns the visible playback diagnostic.
 * Invalidating the owner before cancellation prevents an obsolete finally/catch
 * from publishing CANCELLED or a historical feed count over the live session.
 * All access is on AppState's UI coroutine dispatcher.
 */
internal class CompositionDiagnosticOwner {
    private var nextGeneration = 0L
    private var activeGeneration: Long? = null

    fun begin(): Long {
        val generation = ++nextGeneration
        activeGeneration = generation
        return generation
    }

    fun isOwner(generation: Long): Boolean = activeGeneration == generation

    /** Rollback can invalidate its own publisher before the original failure
     * reaches the caller. Only a current attempt may reserve recovery, and
     * never overwrite a newly started attempt. Main-looper confined. */
    fun recoverAfterRollback(generation: Long, rollback: () -> Unit): Long? {
        if (!isOwner(generation)) return null
        rollback()
        if (activeGeneration != null && !isOwner(generation)) return null
        return begin()
    }

    fun invalidate() {
        nextGeneration++
        activeGeneration = null
    }
}
