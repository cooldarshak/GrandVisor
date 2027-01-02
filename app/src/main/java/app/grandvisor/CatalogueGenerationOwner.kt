package app.grandvisor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import java.util.concurrent.CancellationException

/** Pure keyed single-flight state for one catalogue session owner. */
internal class CatalogueGenerationOwner<K, V>(private val maxFlights: Int = 4) {
    init { require(maxFlights > 0) }

    internal class Ticket<K, V> internal constructor(
        val key: K,
        val generation: Long,
        val result: Deferred<V>,
        internal val promise: CompletableDeferred<V>,
    )

    sealed interface Admission<K, V> {
        data class Leader<K, V>(val ticket: Ticket<K, V>) : Admission<K, V>
        data class Joined<K, V>(val ticket: Ticket<K, V>) : Admission<K, V>
        class Full<K, V> : Admission<K, V>
    }

    private val lock = Any()
    private val flights = LinkedHashMap<K, Ticket<K, V>>()
    private var generation = 0L

    fun begin(key: K): Admission<K, V> = synchronized(lock) {
        flights[key]?.let { return@synchronized Admission.Joined(it) }
        if (flights.size >= maxFlights) return@synchronized Admission.Full()
        val promise = CompletableDeferred<V>()
        val ticket = Ticket(key, generation, promise, promise)
        flights[key] = ticket
        Admission.Leader(ticket)
    }

    fun isCurrent(ticket: Ticket<K, V>): Boolean = synchronized(lock) {
        ticket.generation == generation && flights[ticket.key] === ticket
    }

    /** Only the leader may publish; a completion from an invalidated owner is discarded. */
    fun complete(leader: Admission.Leader<K, V>, value: V): Boolean = synchronized(lock) {
        val ticket = leader.ticket
        if (ticket.generation != generation || flights[ticket.key] !== ticket) return@synchronized false
        flights.remove(ticket.key)
        ticket.promise.complete(value)
    }

    fun fail(leader: Admission.Leader<K, V>, failure: Throwable): Boolean = synchronized(lock) {
        val ticket = leader.ticket
        if (ticket.generation != generation || flights[ticket.key] !== ticket) return@synchronized false
        flights.remove(ticket.key)
        ticket.promise.completeExceptionally(failure)
    }

    /** Cancellation is tied to this exact leader token; stale tokens cannot affect replacement work. */
    fun cancel(leader: Admission.Leader<K, V>, cause: CancellationException): Boolean = synchronized(lock) {
        val ticket = leader.ticket
        if (ticket.generation != generation || flights[ticket.key] !== ticket) return@synchronized false
        flights.remove(ticket.key)
        ticket.promise.cancel(cause)
        true
    }

    /** Session/account replacement retires all work from the old generation. */
    fun invalidate(cause: CancellationException = CancellationException("Catalogue owner changed")): Long {
        // Deferred completion handlers can execute synchronously and reenter
        // begin(). Detach the exact old generation before invoking any of them;
        // a handler must neither join an obsolete ticket nor lose a new flight.
        val (retired, next) = synchronized(lock) {
            generation = Math.incrementExact(generation)
            val old = flights.values.toList()
            flights.clear()
            old to generation
        }
        retired.forEach { it.promise.cancel(cause) }
        return next
    }

    internal fun pendingCount(): Int = synchronized(lock) { flights.size }
}

/** F1 calendar keys use the Gregorian year even on devices with another civil calendar. */
internal fun catalogueYear(nowMs: Long = System.currentTimeMillis(),
                           zone: java.util.TimeZone = java.util.TimeZone.getDefault()): Int =
    java.util.GregorianCalendar(zone, java.util.Locale.ROOT).apply { timeInMillis = nowMs }
        .get(java.util.Calendar.YEAR)

internal fun rolledCalendarSelection(previous:Int, current:Int, selected:Int) =
    if (selected == previous || selected > current) current else selected


/** Keep a failing section from cancelling its sibling requests. */
internal suspend fun <T> catalogueSection(load: suspend () -> T): Result<T> = try {
    Result.success(load())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

internal fun canKeepHomeAfterCalendarFailure(failure: Throwable, hasCatalogue: Boolean): Boolean =
    hasCatalogue && failure is F1TvHttpException && failure.endpoint == "catalogue" && failure.status == 404
