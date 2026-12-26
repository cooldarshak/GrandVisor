package app.grandvisor

import org.json.JSONObject

internal enum class DirectorMode { OFF, SHADOW, SUGGEST, AUTO }

internal data class DirectorRouteKey(val fingerprint: String, val decoder: String, val output: String,
                                     val workload: String, val protectedPresentationProfile: String? = null) {
    val hasComposedOutput get() = output == "COMPOSED_SURFACE_VIEW" || output == "COMPOSED_TEXTURE_VIEW"
}
internal data class DirectorCutPolicy(val dwellMs: Long, val minimumScoreGap: Int,
                                      val pitOnboards: Boolean = false, val preparedCuts: Boolean = false,
                                      val protectedReplayEdits: Boolean = false,
                                      val protectedLiveEdits: Boolean = false)

/** An automatic cut requires a promoted result from the exact device and playback workload. */
internal fun directorRouteQualification(routes: JSONObject?, key: DirectorRouteKey): DirectorCutPolicy? {
    if (routes?.optInt("schema") != 1 || !DIRECTOR_HASH.matches(key.workload) ||
        key.fingerprint.isBlank() || key.decoder.isBlank() ||
        !key.hasComposedOutput) return null
    val entries = routes.optJSONArray("qualifiedRoutes") ?: return null
    val match = (0 until entries.length()).mapNotNull(entries::optJSONObject).singleOrNull { row ->
        row.optString("fingerprint") == key.fingerprint && row.optString("decoder") == key.decoder &&
            row.optString("output") == key.output && row.optString("workload") == key.workload &&
            row.optString("protectedPresentationProfile").ifBlank { null } == key.protectedPresentationProfile
    } ?: return null
    if (!DIRECTOR_HASH.matches(match.optString("evidenceSha256"))) return null
    val dwell = when (val value = match.opt("dwellMs")) {
        is Int -> value.toLong()
        is Long -> value
        else -> return null
    }
    val gap = match.opt("minimumScoreGap") as? Int ?: return null
    return if (dwell in 1L until SmartDirector.MAX_AGE_MS && gap in 1..DirectorReason.INCIDENT.score)
        DirectorCutPolicy(dwell, gap, pitOnboards = DIRECTOR_HASH.matches(match.optString("pitEvidenceSha256")),
            preparedCuts = DIRECTOR_HASH.matches(match.optString("preparedCutEvidenceSha256")),
            protectedReplayEdits = key.output == "COMPOSED_SURFACE_VIEW" &&
                DIRECTOR_HASH.matches(match.optString(if (key.protectedPresentationProfile == null)
                    "protectedReplayEditEvidenceSha256" else "protectedPresentationEditEvidenceSha256")),
            protectedLiveEdits = key.output == "COMPOSED_SURFACE_VIEW" &&
                DIRECTOR_HASH.matches(match.optString(if (key.protectedPresentationProfile == null)
                    "protectedLiveEditEvidenceSha256" else "protectedPresentationLiveEditEvidenceSha256"))) else null
}

private val DIRECTOR_HASH = Regex("[0-9a-f]{64}")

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
    private var winner: DirectorMoment? = null
    private var winnerSince = Long.MIN_VALUE

    fun reset() {
        currentUtc = Long.MIN_VALUE
        cooldownUntilUtc = Long.MIN_VALUE
        candidates.clear()
        winner = null
        winnerSince = Long.MIN_VALUE
    }

    fun suggest(clockEpoch: Long, utc: Long, moments: Iterable<DirectorMoment>, eligibleDrivers: Set<String>,
                installed: Set<String> = emptySet()): DirectorMoment? {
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
        val next = if (utc < cooldownUntilUtc) null else candidates.values.minWithOrNull(
            compareByDescending<DirectorMoment> { it.reason.score }.thenByDescending { it.driver in installed }
                .thenByDescending { it.utc }.thenBy { it.driver },
        )
        if (next?.driver != winner?.driver || next?.reason != winner?.reason) winnerSince = utc
        winner = next
        return next
    }

    fun automaticCutReady(choice: DirectorMoment, utc: Long, policy: DirectorCutPolicy): Boolean {
        if (winner != choice || utc != currentUtc || utc < cooldownUntilUtc || winnerSince == Long.MIN_VALUE ||
            utc - winnerSince < policy.dwellMs || utc - choice.utc !in 0..MAX_AGE_MS) return false
        val competingScore = candidates.values.asSequence().filter { it.driver != choice.driver }
            .maxOfOrNull { it.reason.score }
        return competingScore == null || choice.reason.score - competingScore >= policy.minimumScoreGap
    }

    fun deferAutomaticCut(utc: Long) {
        if (winner != null) winnerSince = utc
    }

    fun pauseAutomaticCut() {
        winner = null
        winnerSince = Long.MIN_VALUE
    }

    fun react(utc: Long) {
        cooldownUntilUtc = utc + COOLDOWN_MS
        candidates.clear()
        pauseAutomaticCut()
    }

    companion object {
        const val MAX_AGE_MS = 8_000L
        const val COOLDOWN_MS = 12_000L
    }
}

/** Reads only transitions crossed by the playback clock, including multiple provider updates per tick. */
internal fun directorTimingMoments(history: DriverLaps, driver: String, afterUtc: Long, utc: Long): List<DirectorMoment> {
    if (utc <= afterUtc) return emptyList()
    val first = (history.snapshotTimeline.floorIndex(afterUtc) + 1).coerceAtLeast(1)
    val last = history.snapshotTimeline.floorIndex(utc)
    return buildList {
        for (index in first..last) {
            val at = history.snapshotTimeline[index]
            val before = history.states[index - 1]
            val current = history.states[index]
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
}

internal fun directorOvertakeMoments(events: List<OvertakeEvent>): List<DirectorMoment> = events.map {
    DirectorMoment(it.driver, it.utc, if (it.kind == OvertakeKind.CONFIRMED) DirectorReason.OVERTAKE else DirectorReason.BATTLE)
}

internal enum class DirectorAndroidOutput(val supportsClearComposition: Boolean) {
    LOCAL(true), CLEAR_PRESENTATION(true), SECURE_PRESENTATION(false), RETIRING_PRESENTATION(false);

    fun supportsIndependentProgramme(protectedProgramme: Boolean): Boolean = when (this) {
        LOCAL -> protectedProgramme
        CLEAR_PRESENTATION -> !protectedProgramme
        SECURE_PRESENTATION -> true
        RETIRING_PRESENTATION -> false
    }

    companion object {
        fun current(presentationRequested: Boolean, presentationActive: Boolean, presentationSecure: Boolean) = when {
            !presentationActive -> LOCAL
            !presentationRequested -> RETIRING_PRESENTATION
            presentationSecure -> SECURE_PRESENTATION
            else -> CLEAR_PRESENTATION
        }
    }
}

/** An armed splice can already be in Media3's queue. A changing race event or
 * control overlay may stop a new edit, but cannot invalidate that queue.
 * Authority and playback identity are still checked through publication. */
internal class DirectorCameraAdmission(
    private val authorized: () -> Boolean,
    private val wanted: () -> Boolean,
    val onArmChanged: (Boolean) -> Unit = {},
    private val preArmReason: (() -> String)? = null,
    private val preparingWanted: (() -> Boolean)? = null,
) {
    fun canStart(): Boolean = authorized() && wanted()
    fun canPrepare(): Boolean = authorized() && (preparingWanted ?: wanted)()

    fun requirePreparationCurrent(armed: Boolean) =
        requirePhase(armed, preparingWanted ?: wanted)

    fun requireCurrent(armed: Boolean) {
        requirePhase(armed, wanted)
    }

    private fun requirePhase(armed: Boolean, current: () -> Boolean) {
        if (!authorized()) throw kotlinx.coroutines.CancellationException("Director playback authority changed")
        if (!armed && !current()) throw kotlinx.coroutines.CancellationException(
            preArmReason?.invoke() ?: "Director selection expired before queue arm")
    }
}
