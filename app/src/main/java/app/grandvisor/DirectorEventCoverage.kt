package app.grandvisor

internal data class CameraOutput(val route: Route, val protected: Boolean, val live: Boolean, val remote: Boolean) {
    enum class Route { PHONE, TV, GRANDVISOR, GOOGLE }
}

/** Observations in programme time. Only count an interval when both ends
 * have a complete set of submitted windows. A pause, seek or missing tick
 * cannot manufacture coverage. Events are scoped to an output and epoch. */
internal class DirectorEventCoverage {
    data class Key(val view: DirectorView, val utc: Long, val drivers: List<String>)
    data class Result(val key: Key, val detected: Long, val ended: Long, val first: Long?,
                      val togetherMs: Long, val unobservedMs: Long, val reason: String,
                      val owner: CameraOutput, val epoch: Long, val observedDrivers: Set<String>)
    private class Visit(val detected: Long, val receiptNs: Long, val owner: CameraOutput, val epoch: Long) {
        val observed = linkedSetOf<String>()
        fun result(key: Key, end: Long, reason: String) =
            Result(key, detected, end, first, together, missing, reason, owner, epoch, observed.toSet())
        var first: Long? = null
        var last = detected
        var complete = false
        var together = 0L
        var missing = 0L
    }
    private val active = linkedMapOf<Key, Visit>()
    private var epoch = Long.MIN_VALUE
    private var output: CameraOutput? = null

    // Wall time and replay time have different rates. Use only a matched
    // active event and include the wait for all requested participants.
    fun signalNs(clock: Long, route: CameraOutput, view: String, drivers: Set<String>): Long? {
        if (epoch != clock || route != output || drivers.isEmpty()) return null
        return drivers.minOf { driver ->
            // Do not allocate a filtered map on every driver admission.
            // Two matching events have ambiguous ownership.
            active.entries.singleOrNull { (key, _) -> key.view.name == view && driver in key.drivers }
                ?.value?.receiptNs ?: return null
        }
    }

    fun waitMillis(clock: Long, route: CameraOutput, view: String, drivers: Set<String>, nowNs: Long): Double? =
        signalNs(clock,route,view,drivers)?.let { nowNs-it }?.takeIf { it >= 0L }?.div(1e6)

    // Snapshot without resetting the live event or its first detection time.
    fun cutoff(report: (Result) -> Unit) {
        active.forEach { (key, v) ->
            report(v.result(key, v.last, "TRUNCATED"))
        }
    }

    fun sample(clock: Long, route: CameraOutput, utc: Long, keys: Set<Key>,
               submitted: Set<String>, report: (Result) -> Unit) {
        val reset = epoch != clock || output != route || active.values.any { utc < it.last }
        epoch = clock
        output = route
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
            val visit = active.getOrPut(key) { Visit(utc,System.nanoTime(),route,clock) }
            for (driver in key.drivers) if (driver in submitted) visit.observed.add(driver)
            val complete = submitted.containsAll(key.drivers)
            val delta = utc-visit.last
            if (complete && visit.first == null) visit.first = utc
            if (delta > 1_500L) visit.missing += delta
            else if (complete && visit.complete) visit.together += delta
            visit.complete = complete
            visit.last = utc
        }
    }
}
