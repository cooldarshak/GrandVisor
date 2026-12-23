package app.grandvisor

internal data class DirectorPitVisit(val driver: String, val enteredUtc: Long)

internal data class DirectorPitFrame(
    val visits: List<DirectorPitVisit>,
    val observedOutsidePit: Map<String, Long>,
) {
    fun hasExited(visit: DirectorPitVisit): Boolean =
        observedOutsidePit[visit.driver]?.let { it > visit.enteredUtc } == true ||
            visits.any { it.driver == visit.driver && it.enteredUtc > visit.enteredUtc }
}

/** Today's race clock can be behind live, paused or seeking. Missing data is not a pit exit. */
internal fun directorPitFrame(laps: Map<String, DriverLaps>, utc: Long): DirectorPitFrame {
    val visits = mutableListOf<DirectorPitVisit>()
    val outside = mutableMapOf<String, Long>()
    for ((driver, history) in laps) {
        val index = history.snapshotTimeline.floorIndex(utc)
        val snapshot = history.states.getOrNull(index) ?: continue
        if (!snapshot.inPit || snapshot.retired) {
            outside[driver] = history.snapshotTimeline[index]
        } else {
            history.inPitSince(utc)?.let { visits += DirectorPitVisit(driver, it) }
        }
    }
    visits.sortWith(compareBy(DirectorPitVisit::enteredUtc, DirectorPitVisit::driver))
    return DirectorPitFrame(visits, outside)
}

/** Serialize camera changes and remember visits already covered or attempted. */
internal class DirectorPitAdmission {
    private var epoch: Long? = null
    private val covered = mutableMapOf<String, DirectorPitVisit>()
    private val attempted = mutableMapOf<String, DirectorPitVisit>()
    private var lastBatch = emptyList<DirectorPitVisit>()

    fun observe(clockEpoch: Long, frame: DirectorPitFrame, installedDrivers: Set<String>) {
        if (clockEpoch != epoch) {
            epoch = clockEpoch
            covered.clear()
            attempted.clear()
            lastBatch = emptyList()
        }
        covered.values.removeAll(frame::hasExited)
        attempted.values.removeAll(frame::hasExited)
        for (visit in frame.visits) {
            if (visit.driver in installedDrivers) covered[visit.driver] = visit
        }
        // An exit can invalidate a batch while its other onboards are still preparing.
        // Give those visits another chance with the new selection and keep manual closures covered.
        if (lastBatch.any(frame::hasExited)) {
            for (visit in lastBatch) attempted.remove(visit.driver, visit)
            lastBatch = emptyList()
        }
    }

    fun available(frame: DirectorPitFrame, eligibleDrivers: Set<String>, freeSlots: Int): List<DirectorPitVisit> {
        return frame.visits.asSequence()
            .filter { it.driver in eligibleDrivers && covered[it.driver] != it && attempted[it.driver] != it }
            .take(freeSlots.coerceAtLeast(0))
            .toList()
    }

    fun requested(visits: List<DirectorPitVisit>) {
        visits.forEach { attempted[it.driver] = it }
        lastBatch = visits
    }

    fun viewerTookOver(clockEpoch: Long, visit: DirectorPitVisit) {
        if (clockEpoch == epoch) covered[visit.driver] = visit
    }
}
