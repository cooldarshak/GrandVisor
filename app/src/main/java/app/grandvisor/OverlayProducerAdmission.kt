package app.grandvisor

/**
 * Policy for one producer reservation and one latest pending frame. The caller owns
 * frame resources: every value returned as discarded must be closed exactly once.
 * All methods are synchronized so a worker may take frames while the UI requests
 * newer work. This class does not schedule callbacks or touch renderer resources.
 */
internal class OverlayProducerAdmission<T : Any> {
    internal data class Ticket(val generation: Long, val revision: Long)
    internal data class Frame<T>(val ticket: Ticket, val value: T)
    internal data class Request<T>(val discarded: T?, val wakeProducer: Boolean)
    internal data class Completion<T>(val accepted: Boolean, val discarded: T?, val wakeProducer: Boolean)
    internal data class Take<T>(val frame: Frame<T>?, val discarded: T?, val wakeProducer: Boolean)

    private var generation = 0L
    private var revision = 0L
    private var demand = false
    private var building: Ticket? = null
    private var pending: Frame<T>? = null
    private var closed = false

    /** Keep the occupied slot until the worker drains it; mark its pose obsolete. */
    @Synchronized fun request(): Request<T> {
        if (closed) return Request(null, false)
        revision = Math.addExact(revision, 1L)
        demand = true
        return Request(null, building == null && pending == null)
    }

    /** Resize, seek, source change and detach must invalidate before further work. */
    @Synchronized fun invalidate(): Request<T> {
        if (closed) return Request(null, false)
        generation = Math.addExact(generation, 1L)
        revision = 0L
        demand = false
        val discarded = pending?.value
        pending = null
        return Request(discarded, false)
    }

    @Synchronized fun reserve(): Ticket? {
        if (closed || !demand || building != null || pending != null) return null
        demand = false
        return Ticket(generation, revision).also { building = it }
    }

    /** Completion always consumes the reservation, including after invalidation. */
    @Synchronized fun complete(ticket: Ticket, value: T): Completion<T> {
        check(building == ticket) { "Unknown or already completed reservation" }
        building = null
        val current = !closed && ticket.generation == generation && ticket.revision == revision && !demand
        if (current) pending = Frame(ticket, value)
        return Completion(current, if (current) null else value, !closed && demand)
    }

    /** Call if building fails or is cancelled, so a newer request can proceed. */
    @Synchronized fun abandon(ticket: Ticket): Boolean {
        check(building == ticket) { "Unknown or already completed reservation" }
        building = null
        return !closed && demand
    }

    @Synchronized fun take(): Take<T> {
        val frame = pending
        pending = null
        if (frame == null) return Take(null, null, !closed && demand && building == null)
        val current = !closed && frame.ticket.generation == generation && frame.ticket.revision == revision && !demand
        return Take(if (current) frame else null, if (current) null else frame.value,
            !closed && demand && building == null)
    }

    /** Recheck at the owner's publication boundary, not merely when dequeued. */
    @Synchronized fun isCurrent(ticket: Ticket): Boolean =
        !closed && ticket.generation == generation && ticket.revision == revision && !demand

    @Synchronized fun close(): T? {
        if (closed) return null
        closed = true
        demand = false
        return pending?.value.also { pending = null }
    }
}
