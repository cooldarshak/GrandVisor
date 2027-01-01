package app.grandvisor.tiled

/** One publication decision for one exact protected successor. The publisher must
 * independently revalidate its decoder, source, authorization and output-store
 * ownership at the atomic store exchange. Never use this gate as media proof. */
internal class ProtectedSuccessorPublicationGate(private val key: Key) {
    internal class Key(
        val owner: Any,
        val group: String,
        val sequence: Long,
        val startUs: Long,
        val authority: Any,
    ) {
        init { require(group.isNotBlank() && sequence >= 0L && startUs >= 0L) }
        fun matches(other: Key): Boolean = owner === other.owner && authority === other.authority &&
            group == other.group && sequence == other.sequence && startUs == other.startUs
    }

    internal enum class PublisherResult { PUBLISHED, NOT_PUBLISHED, UNKNOWN }
    internal enum class Result { PUBLISHED, RETRYABLE, ALREADY_PUBLISHED, INVALIDATED, IDENTITY_MISMATCH, UNCERTAIN, BUSY }
    private enum class State { OPEN, PUBLISHING, PUBLISHED, INVALIDATED, UNCERTAIN }
    private var state = State.OPEN
    private var invalidatePending = false

    /** The callback and invalidation are serialized. NOT_PUBLISHED is allowed
     * only when the callback can prove no media became visible to a reader.
     * Exceptions are uncertain and permanently bar another publication. */
    @Synchronized fun attempt(candidate: Key, publisher: () -> PublisherResult): Result {
        if (!key.matches(candidate)) return Result.IDENTITY_MISMATCH
        when (state) {
            State.PUBLISHING -> return Result.BUSY
            State.PUBLISHED -> return Result.ALREADY_PUBLISHED
            State.INVALIDATED -> return Result.INVALIDATED
            State.UNCERTAIN -> return Result.UNCERTAIN
            State.OPEN -> Unit
        }
        state = State.PUBLISHING
        val outcome = try { publisher() } catch (error: Throwable) {
            state = State.UNCERTAIN
            throw error
        }
        return when (outcome) {
            PublisherResult.PUBLISHED -> { state = State.PUBLISHED; Result.PUBLISHED }
            PublisherResult.NOT_PUBLISHED -> {
                state = if (invalidatePending) State.INVALIDATED else State.OPEN
                if (invalidatePending) Result.INVALIDATED else Result.RETRYABLE
            }
            PublisherResult.UNKNOWN -> { state = State.UNCERTAIN; Result.UNCERTAIN }
        }
    }

    /** Does not retract bytes already published; the installed owner retains
     * them until its readers and decoder have safely moved on. */
    @Synchronized fun invalidate() {
        if (state == State.OPEN) state = State.INVALIDATED
        else if (state == State.PUBLISHING) invalidatePending = true
    }
}
