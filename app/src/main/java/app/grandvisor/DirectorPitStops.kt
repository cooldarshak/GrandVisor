package app.grandvisor

internal data class DirectorPitVisit(val driver: String, val enteredUtc: Long)

internal data class DirectorPitFrame(
    val visits: List<DirectorPitVisit>,
    val observedOutsidePit: Set<String>,
) {
    fun hasExited(visit: DirectorPitVisit): Boolean = visit.driver in observedOutsidePit ||
        visits.any { it.driver == visit.driver && it != visit }
}

/** Today's race clock can be behind live, paused or seeking. Missing data is not a pit exit. */
internal fun directorPitFrame(laps: Map<String, DriverLaps>, utc: Long): DirectorPitFrame {
    val visits = mutableListOf<DirectorPitVisit>()
    val outside = mutableSetOf<String>()
    for ((driver, history) in laps) {
        val index = history.snapshotTimeline.floorIndex(utc)
        val snapshot = history.states.getOrNull(index) ?: continue
        if (!snapshot.inPit || snapshot.retired) {
            outside += driver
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

    fun observe(clockEpoch: Long, frame: DirectorPitFrame, installedDrivers: Set<String>) {
        if (clockEpoch != epoch) {
            epoch = clockEpoch
            covered.clear()
        }
        frame.observedOutsidePit.forEach { covered.remove(it) }
        for (visit in frame.visits) {
            if (visit.driver in installedDrivers) covered[visit.driver] = visit
        }
    }

    fun available(frame: DirectorPitFrame, eligibleDrivers: Set<String>, freeSlots: Int): List<DirectorPitVisit> {
        return frame.visits.asSequence()
            .filter { it.driver in eligibleDrivers && covered[it.driver] != it }
            .take(freeSlots.coerceAtLeast(0))
            .toList()
    }

    fun requested(visits: List<DirectorPitVisit>) {
        visits.forEach { covered[it.driver] = it }
    }
}
