package app.grandvisor

internal data class CameraOutput(val route: Route, val protected: Boolean, val live: Boolean, val remote: Boolean) {
    enum class Route { PHONE, TV, GRANDVISOR, GOOGLE }
}

/** Observations in programme time. Only count an interval when both ends
 * have a complete set of submitted windows. A pause, seek or missing tick
 * cannot manufacture coverage. Events are scoped to an output and epoch. */
internal class DirectorEventCoverage {
    enum class Evidence { LOCAL_SUBMISSION, RECEIVER_DRAW, RECEIVER_SURFACE_SUBMISSION, OBSERVE_ONLY }
    data class ReceiverOwner(val connection: Any, val playbackId: String) {
        fun matches(other: ReceiverOwner?): Boolean =
            other != null && connection === other.connection && playbackId == other.playbackId
    }
    data class Key(val view: DirectorView, val utc: Long, val drivers: List<String>)
    data class Result(val key: Key, val detected: Long, val ended: Long, val first: Long?,
                      val togetherMs: Long, val unobservedMs: Long, val reason: String,
                      val owner: CameraOutput, val epoch: Long, val observedDrivers: Set<String>,
                      val evidence: Evidence, val firstByDriver: Map<String,Long>, val injected: Boolean)
    private class Visit(val detected: Long, val receiptNs: Long, val owner: CameraOutput, val epoch: Long,
                        val evidence: Evidence, val injected: Boolean) {
        val observed = linkedMapOf<String,Long>()
        fun result(key: Key, end: Long, reason: String) =
            Result(key, detected, end, first, together, missing, reason, owner, epoch, observed.keys.toSet(),
                evidence, observed.toMap(), injected)
        var first: Long? = null
        var last = detected
        var complete = false
        var together = 0L
        var missing = 0L
    }
    private val active = linkedMapOf<Key, Visit>()
    private var epoch = Long.MIN_VALUE
    private var output: CameraOutput? = null
    private var receiver: ReceiverOwner? = null
    private var scope: Evidence? = null
    private var injected = false

    // Wall time and replay time have different rates. Use only a matched
    // active event and include the wait for all requested participants.
    private fun ownsSignal(clock: Long, route: CameraOutput, currentReceiver: ReceiverOwner?,
                           naturalOnly: Boolean): Boolean =
        epoch == clock && route == output && !(naturalOnly && injected) &&
            (receiver?.matches(currentReceiver) ?: (currentReceiver == null && !route.remote))

    fun signalNs(clock: Long, route: CameraOutput, key: Key, naturalOnly: Boolean = false,
                 currentReceiver: ReceiverOwner? = null): Long? =
        if (ownsSignal(clock, route, currentReceiver, naturalOnly)) active[key]?.receiptNs else null

    fun signalNs(clock: Long, route: CameraOutput, view: String, drivers: Set<String>,
                 naturalOnly: Boolean = false, currentReceiver: ReceiverOwner? = null): Long? {
        if (drivers.isEmpty() || !ownsSignal(clock, route, currentReceiver, naturalOnly)) return null
        return drivers.minOf { driver ->
            // Do not allocate a filtered map on every driver admission.
            // Two matching events have ambiguous ownership.
            active.entries.singleOrNull { (key, _) -> key.view.name == view && driver in key.drivers }
                ?.value?.receiptNs ?: return null
        }
    }

    fun waitMillis(clock: Long, route: CameraOutput, view: String, drivers: Set<String>, nowNs: Long,
                   currentReceiver: ReceiverOwner? = null): Double? =
        signalNs(clock,route,view,drivers,currentReceiver = currentReceiver)?.let { nowNs-it }?.takeIf { it >= 0L }?.div(1e6)

    // Snapshot without resetting the live event or its first detection time.
    fun cutoff(report: (Result) -> Unit) {
        active.forEach { (key, v) ->
            report(v.result(key, v.last, "TRUNCATED"))
        }
    }

    fun sample(clock: Long, route: CameraOutput, utc: Long, keys: Set<Key>,
               submitted: Set<String>, report: (Result) -> Unit) =
        sampleOwned(clock, route, utc, keys, submitted, Evidence.LOCAL_SUBMISSION, null, report = report)

    fun sampleOwned(clock: Long, route: CameraOutput, utc: Long, keys: Set<Key>, submitted: Set<String>,
                    evidence: Evidence, receiver: ReceiverOwner?, injected: Boolean = false, report: (Result) -> Unit) {
        val reset = epoch != clock || output != route || (this.receiver?.matches(receiver) ?: (receiver == null)).not() ||
            scope != evidence || this.injected != injected || active.values.any { utc < it.last }
        epoch = clock
        output = route
        this.receiver = receiver
        scope = evidence
        this.injected = injected
        val entries = active.iterator()
        while (entries.hasNext()) {
            val (key,visit) = entries.next()
            if (reset || key !in keys) {
                report(visit.result(key, if (reset) visit.last else utc,
                    if (reset) "DISCONTINUITY" else "ENDED"))
                entries.remove()
            }
        }
        for (key in keys) {
            if (key.drivers.isEmpty()) continue
            val visit = active.getOrPut(key) { Visit(utc,System.nanoTime(),route,clock,evidence,injected) }
            val qualified = evidence != Evidence.OBSERVE_ONLY &&
                (evidence == Evidence.LOCAL_SUBMISSION || receiver != null)
            if (qualified) for (driver in key.drivers) if (driver in submitted) visit.observed.putIfAbsent(driver,utc)
            val complete = qualified && submitted.containsAll(key.drivers)
            val delta = utc-visit.last
            if (complete && visit.first == null) visit.first = utc
            if (delta > 1_500L) visit.missing += delta
            else if (complete && visit.complete) visit.together += delta
            visit.complete = complete
            visit.last = utc
        }
    }
}
