package app.grandvisor

/** Main-owner only. Retain the original detection through rank changes and
 * retry each missing participant independently, on the monotonic clock. */
internal class DirectorLaneLedger(private val retryMs: Long, private val recording: () -> Boolean, private val report: (String) -> Unit) {
    private data class Lane(val event: DirectorEventCoverage.Key, val driver: String)
    private class State(val first: Long, var attempt: Int = 0, var sent: Long? = null,
                        var submitted: Boolean = false, var trace: Long? = null,
                        var transfer: Any? = null, var phase: String = "DETECTED",
                        var transferStart: Long = -1L)
    private val active = linkedMapOf<Lane, State>()
    private var owner: CameraOutput? = null
    private var epoch = Long.MIN_VALUE
    private var last = 0L

    private fun emit(key: Lane, state: State, now: Long, action: String) {
        if (recording()) report("A11_LANE epoch=$epoch route=${owner?.route} protected=${owner?.protected} " +
            "live=${owner?.live} view=${key.event.view} eventUtc=${key.event.utc} driver=${key.driver} " +
            "attempt=${state.attempt} elapsedMs=${now-state.first} action=$action")
    }

    fun clear() {
        active.forEach { (key,state) -> emit(key,state,last,"CUTOFF") }
        active.clear()
    }

    fun observe(current: Long, route: CameraOutput, now: Long, events: Set<DirectorEventCoverage.Key>,
                submitted: Set<String>) {
        if (current != epoch || route != owner || now < last) clear()
        epoch = current
        owner = route
        last = now
        active.entries.removeAll { (key,state) ->
            (key.event !in events).also { if (it) emit(key,state,now,"RELEASED") }
        }
        for (event in events) for (driver in event.drivers) {
            val key = Lane(event,driver)
            val state = active.getOrPut(key) { State(now).also { emit(key,it,now,"DETECTED") } }
            val visible = driver in submitted
            if (visible != state.submitted) {
                state.submitted = visible
                if (visible) state.transfer = null
                state.sent = null
                emit(key,state,now,if (visible) "SUBMITTED" else "LOST")
            }
            if (state.sent?.let { now-it >= retryMs } == true) {
                state.sent = null
                emit(key,state,now,"RETRY_ELIGIBLE")
            }
        }
    }

    // Resource identity tracks only a preparation. It grants no right to
    // publish. An old worker must never advance a newer parent's evidence.
    fun transfer(current: Long, driver: String, key: Any, phase: String, now: Long) {
        if (current != epoch) return
        for ((lane,state) in active) {
            if (lane.driver != driver || state.submitted) continue
            val changed = key != state.transfer
            if (phase == "WAITING" || phase == "JOINED" || phase == "RESIDENT") {
                if (key == state.transfer && phase == "JOINED") continue
                if (changed) state.transferStart = now
                state.transfer = key
            }
            if (key != state.transfer) continue
            if (phase == "FAILED" || phase == "CANCELLED" || phase == "TIMEOUT" ||
                phase == "RETURNED" || phase == "RESIDENT") state.transfer = null
            // A terminal read failure frees one early retry on this lane.
            // The programme and publication gates still own actual admission.
            if (state.attempt == 1 && state.sent != null && (phase == "FAILED" || phase == "TIMEOUT")) {
                state.sent = null
                emit(lane, state, now, "RETRY_ELIGIBLE")
            }
            if (!changed && phase == state.phase) continue
            state.phase = phase
            emit(lane,state,now,phase)
        }
    }

    // Assigning a draft tile removes it from the next acquisition shortlist.
    // Keep its exact in-flight resource until submission or departure. Repeated
    // Apply joins never refresh the original worker budget. The broker still
    // enforces its independent timeout and all owner/authorization checks.
    fun publishing(driver: String, resource: Any, now: Long = last): Boolean = active.any { (lane,state) ->
        lane.driver == driver && !state.submitted && state.transfer == resource &&
            state.transferStart >= 0 && now - state.transferStart in 0L until PickerWarmSelectionPolicy.PICKER_BUDGET_MS
    }

    fun bind(current: Long, drivers: Set<String>, trace: Long, now: Long) {
        if (current != epoch) return
        for ((lane,state) in active) if (lane.driver in drivers && !state.submitted) {
            state.trace = trace
            emit(lane,state,now,"SCHEDULED")
        }
    }

    fun motion(current: Long, output: CameraOutput, trace: Long, driver: String, now: Long) {
        if (current != epoch || owner != output) return
        for ((lane,state) in active) if (lane.driver == driver && state.trace == trace) {
            state.trace = null
            emit(lane,state,now,"MOVING")
        }
    }

    // Once publication and selection have both settled, a requested lane
    // with no draft, installed tile or active read has been abandoned.
    // Reopen only its first attempt. Repeated failures retain normal backoff.
    fun retryAbandoned(current: Long, output: CameraOutput, assigned: Set<String>, now: Long) {
        if (current != epoch || output != owner || now < last) return
        for ((key, state) in active) {
            if (state.attempt != 1 || state.sent == null || state.submitted || key.driver in assigned ||
                state.transfer != null && now - state.transferStart in 0L until PickerWarmSelectionPolicy.PICKER_BUDGET_MS)
                continue
            state.sent = null
            emit(key, state, now, "RETRY_IDLE")
        }
    }

    private fun lane(shot: DirectorShot, driver: String) =
        Lane(DirectorEventCoverage.Key(shot.view,shot.utc,shot.drivers),driver)
    fun pending(shot: DirectorShot, driver: String) = active[lane(shot,driver)]?.sent != null
    val size get() = active.values.count { it.sent != null }
    fun request(shot: DirectorShot, driver: String, now: Long) {
        val key = lane(shot,driver)
        val state = active[key] ?: return
        if (state.submitted || state.sent != null) return
        state.sent = now
        state.attempt++
        emit(key,state,now,"REQUESTED")
    }
}
