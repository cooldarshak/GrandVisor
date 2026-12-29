package app.grandvisor

/** Isolated from visible alert and Director state. No decisions or event text
 * leave this sampler, only a request to warm a candidate. */
internal class CameraPrediction(private val options: OvertakeOptions) {
    private var engine = OvertakeEngine(options)
    private val sampler = OvertakeFrameSampler()
    private val coverage = DirectorCoverage()
    private var last: Long? = null
    private var epoch = Long.MIN_VALUE
    private var previousDisplay: Long? = null
    private var retained = emptyList<DirectorShot>()
    private var upcoming = emptyList<DirectorShot>()
    val others: List<DirectorShot> get() = upcoming.drop(1)

    fun sample(t: SessionTiming, displayed: Long, through: Long, clock: Long,
               views: Set<DirectorView>, native: Boolean): DirectorShot? {
        // The horizon can shrink when an earlier edit shortens the buffer.
        // Only the displayed clock can establish a discontinuity. Re-seeding
        // at the far endpoint used to skip every pass in the initial window.
        if (clock != epoch || previousDisplay?.let { displayed-it !in 0L..2_500L } == true ||
            views.isEmpty() || t.archivePartial) {
            coverage.reset()
            sampler.reset()
            engine = OvertakeEngine(options)
            last = null
            retained = emptyList()
            epoch = clock
        }
        previousDisplay = displayed
        if (through <= displayed || views.isEmpty() || t.archivePartial) {
            upcoming = emptyList()
            return null
        }
        val candidates = retained.filterTo(mutableListOf()) {
            it.preparationUtc > displayed && it.view in views
        }
        // Bounded catch-up on the private dispatcher. Scan received positions
        // in order, including contests that close well after they began. Live
        // data stops at the last actual position, never at an extrapolation.
        val endUtc = if (t.live && options.enabled) minOf(through, t.lastTrackUtc ?: displayed) else through
        var cursor = last ?: displayed
        if (last == null || endUtc - cursor >= 200L) {
            fun sampleAt(at: Long) {
                val batch = if (options.enabled) sampler.through(t,at,native,engine) else null
                val moments = buildList {
                    if (batch != null) addAll(directorOvertakeMoments(batch.events))
                    if (cursor < at) for ((id,laps) in t.laps)
                        addAll(directorTimingMoments(laps,id,cursor,at))
                }
                for (shot in coverage.sample(t,at,batch?.frame,moments,views)) {
                    if (shot.preparationUtc > displayed) candidates.add(shot)
                }
                last = at
                cursor = at
            }
            if (last == null) sampleAt(displayed)
            val limit = minOf(endUtc, cursor + 2_400L)
            while (cursor < limit) sampleAt(minOf(cursor + 200L, limit))
        }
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
        retained = candidates.asSequence()
            .filter { it.view != DirectorView.PIT_STOPS && it.preparationUtc > displayed }
            .distinctBy { Triple(it.view,it.drivers,it.utc) }
            .sortedBy { it.preparationUtc }
            .take(app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS - 1).toList()
        upcoming = candidates.filter { it.preparationUtc in (displayed+1)..through && it.view in views }
            .distinctBy { Triple(it.view,it.drivers,it.utc) }
            .sortedWith(compareBy<DirectorShot> { it.preparationUtc }
                .thenByDescending { it.view.priority }).take(app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS - 1)
        return upcoming.firstOrNull()
    }
}
