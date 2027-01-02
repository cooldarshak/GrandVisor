package app.grandvisor

internal data class DirectorPitVisit(val driver: String, val enteredUtc: Long)

internal data class DirectorPitFrame(
    val visits: List<DirectorPitVisit>,
    val observedOutsidePit: Map<String, Long>,
    // Both boundaries were crossed by one detector step. Report them
    // separately so a completed stop can never request a late camera.
    val crossed: Map<DirectorPitVisit, Long> = emptyMap(),
) {
    fun hasExited(visit: DirectorPitVisit): Boolean =
        observedOutsidePit[visit.driver]?.let { it > visit.enteredUtc } == true ||
            visits.any { it.driver == visit.driver && it.enteredUtc > visit.enteredUtc }
}

/** Today's race clock can be behind live, paused or seeking. Missing data is not a pit exit. */
internal fun directorPitFrame(laps: Map<String, DriverLaps>, utc: Long,
                              afterUtc: Long? = null, prior: DirectorPitFrame? = null): DirectorPitFrame {
    val consecutive = afterUtc != null && utc - afterUtc in 0..2_500L
    val crossed = mutableMapOf<DirectorPitVisit, Long>()
    val visits = mutableListOf<DirectorPitVisit>()
    val outside = mutableMapOf<String, Long>()
    for ((driver, history) in laps) {
        if (consecutive && afterUtc != null) for ((entry, exit) in history.pitStops) {
            if (entry > utc) break
            if (entry > afterUtc && exit <= utc && exit > entry)
                crossed[DirectorPitVisit(driver,entry)] = exit
        }
        val index = history.snapshotTimeline.floorIndex(utc)
        val snapshot = history.states.getOrNull(index) ?: continue
        if (!snapshot.inPit || snapshot.retired) {
            outside[driver] = history.snapshotTimeline[index]
        } else {
            history.inPitSince(utc)?.let { visits += DirectorPitVisit(driver, it) }
        }
    }
    // Absence in a partial publication is not evidence of an exit.
    if (consecutive) for (visit in prior?.visits.orEmpty()) {
        if (visit.driver !in outside && visits.none { it.driver == visit.driver }) visits += visit
    }
    visits.sortWith(compareBy(DirectorPitVisit::enteredUtc, DirectorPitVisit::driver))
    return DirectorPitFrame(visits, outside, crossed)
}

/** Serialize camera changes and distinguish pending visits from shown or taken over visits. */
internal class DirectorPitAdmission {
    private var epoch: Long? = null
    private val covered = mutableMapOf<String, DirectorPitVisit>()
    private val attempted = mutableMapOf<String, DirectorPitVisit>()
    private val retryAfter = mutableMapOf<DirectorPitVisit, Long>()
    private var lastBatch = emptyList<DirectorPitVisit>()

    fun observe(clockEpoch: Long, frame: DirectorPitFrame, installedDrivers: Set<String>) {
        if (clockEpoch != epoch) {
            epoch = clockEpoch
            covered.clear()
            attempted.clear()
            retryAfter.clear()
            lastBatch = emptyList()
        }
        covered.values.removeAll(frame::hasExited)
        attempted.values.removeAll(frame::hasExited)
        retryAfter.keys.removeAll(frame::hasExited)
        for (visit in frame.visits) {
            if (visit.driver in installedDrivers) presented(clockEpoch, visit)
        }
        // An exit can invalidate a batch while its other onboards are still preparing.
        // Give those visits another chance with the new selection and keep manual closures covered.
        if (lastBatch.any(frame::hasExited)) {
            for (visit in lastBatch) attempted.remove(visit.driver, visit)
            lastBatch = emptyList()
        }
    }

    fun available(frame: DirectorPitFrame, eligibleDrivers: Set<String>, freeSlots: Int,
                  nowMs: Long = Long.MAX_VALUE): List<DirectorPitVisit> {
        return frame.visits.asSequence()
            .filter { it.driver in eligibleDrivers && covered[it.driver] != it && attempted[it.driver] != it }
            .filter { nowMs >= (retryAfter[it] ?: Long.MIN_VALUE) }
            .take(freeSlots.coerceAtLeast(0))
            .toList()
    }

    fun requested(visits: List<DirectorPitVisit>) {
        visits.forEach { attempted[it.driver] = it }
        lastBatch = visits
    }

    /** Called only while the selection and publication pipeline is idle. A
     * draft awaiting its first picture continues to own its request. */
    fun settleUnpresented(clockEpoch: Long, pendingFrames: Set<DirectorPitVisit>,
                          nowMs: Long, retryDelayMs: Long): List<DirectorPitVisit> {
        if (clockEpoch != epoch) return emptyList()
        val abandoned = attempted.values.filterNot(pendingFrames::contains)
        for (visit in abandoned) {
            attempted.remove(visit.driver, visit)
            // The abandoned draft already consumed part of a short pit window.
            // Once idle, give it one immediate retry. Back off repeated failures
            // until this visit is presented, dismissed or ends.
            retryAfter[visit] = if (visit in retryAfter) nowMs + retryDelayMs else nowMs
        }
        if (attempted.isEmpty()) lastBatch = emptyList()
        return abandoned
    }

    fun presented(clockEpoch: Long, visit: DirectorPitVisit): Boolean {
        if (clockEpoch != epoch) return false
        attempted.remove(visit.driver, visit)
        retryAfter.remove(visit)
        return covered.put(visit.driver, visit) != visit
    }

    fun isCovered(clockEpoch: Long, visit: DirectorPitVisit): Boolean =
        clockEpoch == epoch && covered[visit.driver] == visit

    fun viewerTookOver(clockEpoch: Long, visit: DirectorPitVisit) {
        presented(clockEpoch, visit)
    }
}
