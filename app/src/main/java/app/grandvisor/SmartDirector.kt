package app.grandvisor

internal enum class DirectorMode { OFF, SHADOW, SUGGEST }

internal enum class DirectorReason(val title: String, val score: Int) {
    INCIDENT("Car stopped on track", 100),
    OVERTAKE("Confirmed overtake", 80),
    PIT_STOP("Entered the pits", 65),
    FASTEST_LAP("Fastest lap", 50),
    BATTLE("Close battle", 30),
}

internal data class DirectorMoment(val driver: String, val utc: Long, val reason: DirectorReason)

/** One bounded decision window on the verified programme clock. */
internal class SmartDirector {
    private var epoch = Long.MIN_VALUE
    private var currentUtc = Long.MIN_VALUE
    private var cooldownUntilUtc = Long.MIN_VALUE
    private val candidates = mutableMapOf<Pair<String, DirectorReason>, DirectorMoment>()

    fun reset() {
        currentUtc = Long.MIN_VALUE
        cooldownUntilUtc = Long.MIN_VALUE
        candidates.clear()
    }

    fun suggest(clockEpoch: Long, utc: Long, moments: Iterable<DirectorMoment>, eligibleDrivers: Set<String>): DirectorMoment? {
        if (clockEpoch != epoch || utc < currentUtc || currentUtc != Long.MIN_VALUE && utc - currentUtc > MAX_AGE_MS) {
            reset()
            epoch = clockEpoch
        }
        currentUtc = utc
        candidates.entries.removeAll { utc - it.value.utc !in 0..MAX_AGE_MS || it.value.driver !in eligibleDrivers }
        for (moment in moments) {
            if (moment.driver !in eligibleDrivers || moment.utc !in 1..utc || utc - moment.utc > MAX_AGE_MS) continue
            val key = moment.driver to moment.reason
            val previous = candidates[key]
            if (previous == null || moment.reason != DirectorReason.BATTLE && previous.utc < moment.utc) {
                candidates[key] = moment
            }
        }
        if (utc < cooldownUntilUtc) return null
        return candidates.values.minWithOrNull(compareByDescending<DirectorMoment> { it.reason.score }
            .thenByDescending { it.utc }.thenBy { it.driver })
    }

    fun react(utc: Long) {
        cooldownUntilUtc = utc + COOLDOWN_MS
        candidates.clear()
    }

    companion object {
        const val MAX_AGE_MS = 8_000L
        const val COOLDOWN_MS = 12_000L
    }
}

/** Reads only the current and previous snapshots that the playback clock crossed. */
internal fun directorTimingMoments(history: DriverLaps, driver: String, afterUtc: Long, utc: Long): List<DirectorMoment> {
    val index = history.snapshotTimeline.floorIndex(utc)
    if (index < 1) return emptyList()
    val at = history.snapshotTimeline[index]
    if (at <= afterUtc || at > utc) return emptyList()
    val before = history.states[index - 1]
    val current = history.states[index]
    return buildList {
        if (!before.stopped && current.stopped && !current.retired && !current.inPit)
            add(DirectorMoment(driver, at, DirectorReason.INCIDENT))
        if (!before.inPit && current.inPit && !current.retired)
            add(DirectorMoment(driver, at, DirectorReason.PIT_STOP))
        val lap = current.lastLap
        if (!current.inPit && !current.stopped && !current.retired && lap?.pace == Pace.PURPLE &&
            TowerTimedLapPolicy.plausible(lap) && before.lastLap?.time != lap.time) {
            add(DirectorMoment(driver, at, DirectorReason.FASTEST_LAP))
        }
    }
}

internal fun directorOvertakeMoments(batch: OvertakeFrameSampler.Batch): List<DirectorMoment> = batch.events.map {
    DirectorMoment(it.driver, it.utc, if (it.kind == OvertakeKind.CONFIRMED) DirectorReason.OVERTAKE else DirectorReason.BATTLE)
}
