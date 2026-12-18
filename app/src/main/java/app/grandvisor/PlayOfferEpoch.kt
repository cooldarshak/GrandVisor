package app.grandvisor

/** Main-looper ownership of an authorized offer request; never authorizes a
 * new PLAY. An established session is not invalidated by a network handoff,
 * but an in-flight result from a known superseded network is not installed. */
internal class PlayOfferEpoch {
    class Ticket internal constructor(val generation: Long)
    private var generation = 0L
    fun ticket() = Ticket(generation)
    fun invalidate() { generation = Math.incrementExact(generation) }
    fun owns(ticket: Ticket) = ticket.generation == generation

    companion object {
        fun networkSuperseded(start: DefaultNetworkEpochReducer.Snapshot,
                              end: DefaultNetworkEpochReducer.Snapshot): Boolean =
            start.known && start.generation != end.generation
    }
}

/** A stale network result is not a refusal of the plan or a reason to launch
 * a second PLAY that could invalidate the existing provider session. */
internal class PlayOfferNetworkChanged : java.io.IOException("Network changed during playback offer; retry")
