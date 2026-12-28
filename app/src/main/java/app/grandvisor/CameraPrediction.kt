package app.grandvisor

/** Isolated from visible alert and Director state. No decisions or event text
 * leave this sampler, only a request to warm a candidate. */
internal class CameraPrediction(private val options: OvertakeOptions) {
    private var engine = OvertakeEngine(options)
    private val sampler = OvertakeFrameSampler()
    private val coverage = DirectorCoverage()
    private var last: Long? = null
    private var epoch = Long.MIN_VALUE
    private var upcoming = emptyList<DirectorShot>()
    val others: List<DirectorShot> get() = upcoming.drop(1)

    fun sample(t: SessionTiming, displayed: Long, through: Long, clock: Long,
               views: Set<DirectorView>, native: Boolean): DirectorShot? {
        if (clock != epoch || last?.let { through - it !in 0L..2_500L } == true) {
            coverage.reset()
            sampler.reset()
            engine = OvertakeEngine(options)
            last = null
            upcoming = emptyList()
            epoch = clock
        }
        if (through <= displayed || views.isEmpty() || t.archivePartial) {
            upcoming = emptyList()
            return null
        }
        val prior = last
        upcoming = upcoming.filter { it.view in views && it.utc in (displayed+1)..through }
        if (prior != null && through-prior < 350L) return upcoming.firstOrNull()
        val batch = if (options.enabled) sampler.through(t,through,native,engine) else null
        val moments = buildList {
            if (batch != null) addAll(directorOvertakeMoments(batch.events))
            val since = maxOf(displayed, prior ?: displayed)
            if (since < through) for ((id,laps) in t.laps) addAll(directorTimingMoments(laps,id,since,through))
        }
        val candidates = coverage.sample(t,through,batch?.frame,moments,views).toMutableList()
        if (DirectorView.PIT_STOPS in views) {
            // Endpoint-only sampling misses a visit that starts and ends
            // inside a long replay forecast. Inspect only the indexed slice
            // already delivered by timing. Never move the visible clock.
            val entrants = t.laps.mapNotNull { (driver, history) ->
                val index = history.snapshotTimeline
                val first = index.floorIndex(displayed) + 1
                val end = index.floorIndex(through)
                val entry = (first..end).firstOrNull { i ->
                    val state = history.states[i]
                    state.inPit && !state.retired && history.states.getOrNull(i-1)?.inPit != true
                } ?: return@mapNotNull null
                DirectorPitVisit(driver, index[entry])
            }.sortedWith(compareBy(DirectorPitVisit::enteredUtc, DirectorPitVisit::driver))
            // A simultaneous wave shares a hint. Separate later entries so a
            // different segment can be fetched for them as the clock advances.
            var i = 0
            while (i < entrants.size) {
                val start = i
                val at = entrants[i].enteredUtc
                while (i < entrants.size && entrants[i].enteredUtc - at <= 250L) i++
                candidates.add(DirectorShot(DirectorView.PIT_STOPS,
                    entrants.subList(start,i).map { it.driver }, at))
            }
        }
        // Event deltas (passes and stops) are emitted only once. Keep
        // an unexpired hint between batches, never across a seek or switch.
        candidates.addAll(upcoming.filter { it.view != DirectorView.PIT_STOPS })
        last = through
        upcoming = candidates.filter { it.utc in (displayed+1)..through && it.view in views }
            .distinctBy { Triple(it.view,it.drivers,it.utc) }
            // Reserve the first preparation lane for an imminent pit visit.
            // Visible Director decisions continue to use the event priorities.
            .sortedWith(compareByDescending<DirectorShot> { it.view == DirectorView.PIT_STOPS }
                .thenByDescending { it.view.priority }).take(app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS - 1)
        return upcoming.firstOrNull()
    }
}
