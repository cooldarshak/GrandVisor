package app.grandvisor

import kotlin.math.abs

private const val DIRECTOR_PASS_MS = 12_000L

internal enum class DirectorView(val title: String, val defaultOn: Boolean, val priority: Int) {
    OVERTAKES("Confirmed overtakes", true, 80),
    PREDICTOR("Auto-open chasing onboard", true, 70),
    PIT_STOPS("Pit-stop onboards", true, 65),
    RESTART("Restart View", false, 90),
    PIT_EXIT("Pit Exit Matchup", false, 75),
    INCIDENT("Incident View", true, 100),
    QUALIFYING("Qualifying Closer", false, 60);

    val allowsDirectorViewingHold get() = this != RESTART && this != QUALIFYING

    companion object {
        fun from(reason: DirectorReason): DirectorView = when (reason) {
            DirectorReason.OVERTAKE -> OVERTAKES
            DirectorReason.BATTLE -> PREDICTOR
            DirectorReason.PIT_STOP -> PIT_STOPS
            DirectorReason.INCIDENT -> INCIDENT
        }
    }
}

internal data class DirectorControlEvent(val utc: Long, val driver: String?, val message: String,
                                         val others: List<String> = emptyList())
internal data class DirectorShot(val view: DirectorView, val drivers: List<String>, val utc: Long, val detail: String = view.title,
                                 // Identity remains the original event time, including when a
                                 // contest only becomes actionable many seconds later.
                                 val preparationUtc: Long = utc,
                                 val opponent: String? = null,
                                 val confirmedUtc: Long? = null,
                                 val contestUtc: Long = utc) {
    val priority get() = if (confirmedUtc != null) DirectorView.OVERTAKES.priority else view.priority
    val hasParticipants get() = when (view) {
        DirectorView.OVERTAKES,
        DirectorView.PIT_EXIT, DirectorView.RESTART -> drivers.size >= 2 && drivers[0] != drivers[1]
        else -> drivers.isNotEmpty()
    }
    fun sameEvent(other: DirectorShot) = view == other.view && utc == other.utc && drivers == other.drivers
}

/** A dismissed camera belongs to one race event. Its driver can be in a
 * different fight immediately, including with the very same opponent. */
internal class DirectorEventCooldown {
    private data class Release(val shot: DirectorShot, val driver: String, val releasedUtc: Long)
    private val releases = mutableListOf<Release>()
    private var epoch = Long.MIN_VALUE

    fun advance(clockEpoch: Long, utc: Long) {
        if (epoch != clockEpoch) clear()
        epoch = clockEpoch
        releases.removeAll { utc - it.releasedUtc !in 0L until SmartDirector.COOLDOWN_MS }
    }

    fun release(shot: DirectorShot, driver: String, utc: Long) {
        releases.removeAll { it.driver == driver && it.shot.sameEvent(shot) }
        releases.add(Release(shot, driver, utc))
    }

    fun blocks(shot: DirectorShot, driver: String): Boolean =
        releases.any { it.driver == driver && it.shot.sameEvent(shot) }

    fun clear() = releases.clear()
}

/** An exact race instant must be available in the onboard's own live window. */
internal fun directorLiveJoinPosition(programmeUtcMs: Long?, windowStartUtcMs: Long?, durationMs: Long): Long? {
    if (programmeUtcMs == null || windowStartUtcMs == null || windowStartUtcMs <= 0L ||
        programmeUtcMs < windowStartUtcMs || durationMs <= 0L) return null
    return (programmeUtcMs - windowStartUtcMs).takeIf { it < durationMs }
}

/**
 * Start the viewing interval after all cameras for a shot are submitted.
 * A seek, the master switch and the individual view switch still own retirement.
 * Installed sources awaiting their first submission get only a short grace.
 */
internal class DirectorShotPresentation {
    private var installedAtMs: Long? = null
    private var submittedAtMs: Long? = null

    fun installed(nowMs: Long) {
        if (installedAtMs == null) installedAtMs = nowMs
    }

    val hasSubmitted get() = submittedAtMs != null
    fun submittedDurationMs(nowMs: Long): Long? = submittedAtMs?.let { (nowMs - it).coerceAtLeast(0) }

    fun submitted(nowMs: Long): Boolean {
        installed(nowMs)
        if (hasSubmitted) return false
        submittedAtMs = nowMs
        return true
    }

    fun keepAfterEvent(nowMs: Long, view: DirectorView? = null): Boolean =
        submittedAtMs?.let { nowMs - it in 0L until (if (view == DirectorView.PREDICTOR) 60_000L else MIN_VIEW_MS) }
            ?: installedAtMs?.let { nowMs - it in 0L until FIRST_SUBMISSION_GRACE_MS }
            ?: false

    companion object {
        private const val MIN_VIEW_MS = 10_000L
        private const val FIRST_SUBMISSION_GRACE_MS = 2_000L
    }
}

/** A rejected projection may be retried once the UI or output becomes eligible. */
internal class DirectorRetirementRetry {
    private var epoch = Long.MIN_VALUE
    data class Scene(val revision: Long, val projection: Long, val output: Long,
                     val qualities: List<Triple<Int,Int,Boolean>>)
    private var refusedScene: Scene? = null
    private val incompatible = linkedSetOf<Set<Int>>()
    private val attempts = mutableMapOf<Set<Int>, Long>()
    private val blocked = mutableMapOf<Set<Int>, String>()

    private fun advance(clockEpoch: Long) {
        if (epoch != clockEpoch) {
            epoch = clockEpoch
            attempts.clear()
            blocked.clear()
            refusedScene = null
            incompatible.clear()
        }
    }

    fun blocked(clockEpoch: Long, tileIds: Set<Int>, reason: String): Boolean {
        advance(clockEpoch)
        if (tileIds !in blocked && blocked.size >= 24) blocked.remove(blocked.keys.first())
        return blocked.put(tileIds, reason) != reason
    }

    fun incompatible(clockEpoch: Long, tileIds: Set<Int>, scene: Scene) {
        advance(clockEpoch)
        if (scene != refusedScene) incompatible.clear()
        refusedScene = scene
        if (incompatible.size == 32) incompatible.remove(incompatible.first())
        incompatible.add(tileIds.toSet())
    }

    fun allow(clockEpoch: Long, tileIds: Set<Int>, nowMs: Long, scene: Scene? = null): Boolean {
        advance(clockEpoch)
        if (refusedScene != null && scene != refusedScene) {
            incompatible.clear()
            attempts.clear()
            refusedScene = null
        }
        if (tileIds in incompatible) return false
        attempts.entries.removeAll { (_, prior) -> nowMs - prior !in 0L until RETRY_MS }
        val resumed = blocked.remove(tileIds) != null
        if (!resumed && tileIds in attempts) return false
        attempts[tileIds] = nowMs
        return true
    }

    companion object {
        private const val RETRY_MS = 750L
    }
}

internal fun directorClearSceneCeiling(reserved: Int?, selectionLimit: Int, hasWideEditReserve: Boolean): Int =
    minOf(reserved ?: selectionLimit, selectionLimit,
        if (hasWideEditReserve) app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS else 8)

private val directorCarNumber = Regex("""\bCARS?\s+(\d{1,3})\b""", RegexOption.IGNORE_CASE)
private val additionalCar = Regex("""^\s*(?:\([A-Z]{3}\)\s*)?(?:,|&|AND|WITH|/)\s*(?:CAR\s+)?(\d{1,3})\b""", RegexOption.IGNORE_CASE)
private val directorIncidentWords = listOf("STOPPED", "INCIDENT", "COLLISION", "OFF TRACK", "SPUN", "CRASH", "IN THE BARRIER", "STRANDED")
private val directorRestartWithdrawalWords = listOf("REMAIN", "WITHDRAWN", "ABORTED")

internal fun directorControlEvent(message: org.json.JSONObject, utc: Long): DirectorControlEvent? {
    val text = message.optString("Message").trim().takeIf { it.isNotEmpty() } ?: return null
    if (text.contains("SAFETY CAR", true) && directorRestartWithdrawalWords.any { text.contains(it, true) })
        return DirectorControlEvent(utc, null, text.take(180))
    if (directorIncidentWords.none { text.contains(it, true) }) return null
    val cars = linkedSetOf<String>()
    fun addNumber(value: String) {
        value.trim().toIntOrNull()?.takeIf { it in 1..999 }?.let { cars.add(it.toString()) }
    }
    addNumber(message.optString("RacingNumber"))
    for (match in directorCarNumber.findAll(text)) {
        addNumber(match.groupValues[1])
        var tail = text.substring(match.range.last + 1)
        while (true) {
            val next = additionalCar.find(tail) ?: break
            addNumber(next.groupValues[1])
            tail = tail.substring(next.value.length)
        }
    }
    return DirectorControlEvent(utc, cars.firstOrNull() ?: return null, text.take(180), cars.drop(1))
}

/** Evaluate only source observations at or before the viewer's playback clock. */
internal class DirectorCoverage {
    private data class Restart(val utc: Long, val drivers: List<String>, val green: Long? = null)
    private data class PitExit(val entered: Long, val exited: Long, val previousRank: Int)
    private data class Ranked(val id: String, val rank: Int, val history: DriverLaps, val index: Int)
    private val moments = mutableMapOf<Pair<DirectorView, List<String>>, DirectorShot>()
    private val predictions = mutableMapOf<Pair<String,String>,Long>()
    private val lastContest = mutableMapOf<Set<String>, Long>()
    private val stopped = mutableMapOf<String, Long>()
    private val incidentSince = mutableMapOf<String, Long>()
    private var restart: Restart? = null
    private val pitExits = mutableMapOf<String,DirectorShot>()
    private var qualifying: DirectorShot? = null
    private var part: Int? = null
    private var lastUtc: Long? = null

    fun reset() {
        moments.clear()
        predictions.clear()
        lastContest.clear()
        stopped.clear()
        incidentSince.clear()
        pitExits.clear()
        restart = null; qualifying = null; part = null; lastUtc = null
    }

    @JvmOverloads
    fun sample(t: SessionTiming, utc: Long, frame: OvertakeFrame?, events: List<DirectorMoment>,
               enabled: Set<DirectorView>, held: Set<String> = emptySet()): List<DirectorShot> {
        if (t.archivePartial || t.startedUtc?.let { utc < it } == true || t.finishedUtc?.let { utc >= it } == true) {
            reset()
            return emptyList()
        }
        val before = lastUtc?.takeIf { utc - it in 0..2_500L }
        if (lastUtc != null && before == null) reset()
        lastUtc = utc
        val flags = t.flags.at(utc)
        val ranked = t.laps.mapNotNull { (id, history) ->
            val index = history.snapshotTimeline.floorIndex(utc)
            val row = history.states.getOrNull(index) ?: return@mapNotNull null
            val rank = row.position ?: return@mapNotNull null
            if (row.retired || utc - history.snapshotTimeline[index] > 5_000L) null else Ranked(id, rank, history, index)
        }
        val race = t.isRace || t.type.equals("Sprint", true)
        val clear = race && flags.track == TrackCondition.CLEAR
        val validFrame = frame?.takeIf { clear && it.condition == OvertakeCondition.CLEAR && utc - it.utc in 0..700L }
        val cars = validFrame?.cars.orEmpty().filter { it.active }.sortedBy { it.rank }
        val nearby = cars.zipWithNext().filter { (a,b) ->
            b.rank == a.rank + 1 && abs(a.distance - b.distance) <= .045 &&
                b.gap?.let { it in 0..1_800 } == true && b.gapUtc?.let { utc - it in 0..2_500L } == true
        }
        lastContest.entries.removeAll { utc - it.value !in 0..3_000L || !clear }
        for ((a,b) in nearby) lastContest[setOf(a.id,b.id)] = utc
        if (DirectorView.INCIDENT !in enabled) {
            stopped.clear()
            incidentSince.clear()
        } else {
            for ((id, history) in t.laps) {
                val idx = history.snapshotTimeline.floorIndex(utc)
                val state = history.states.getOrNull(idx)
                if (state == null || (!state.stopped && !state.retired) || state.inPit ||
                    utc - history.snapshotTimeline[idx] > INCIDENT_MS) {
                    stopped.remove(id)
                    incidentSince.remove(id)
                } else if (before != null && idx > 0 && history.snapshotTimeline[idx] in (before + 1)..utc &&
                    !history.states[idx - 1].stopped && !history.states[idx - 1].retired &&
                    !history.states[idx - 1].inPit) {
                    stopped.putIfAbsent(id, history.snapshotTimeline[idx])
                }
            }
        }
        predictions.entries.removeAll { (pair,start) ->
            DirectorView.PREDICTOR !in enabled || utc < start || utc - start >= 60_000L && pair.first !in held
        }
        moments.entries.removeAll { (_, shot) ->
            val age = utc - shot.utc
            val contested = shot.drivers.size == 2 && shot.drivers.toSet() in lastContest
            shot.view !in enabled || age < 0 || when (shot.view) {
                DirectorView.INCIDENT -> age > INCIDENT_MS &&
                    (age > MAX_STOP_MS || shot.drivers.none { it in incidentSince })
                DirectorView.PREDICTOR -> age >= 60_000L
                DirectorView.OVERTAKES ->
                    if (shot.drivers.size == 1) age > SmartDirector.MAX_AGE_MS else age > DIRECTOR_PASS_MS && !contested
                else -> age > SmartDirector.MAX_AGE_MS
            }
        }
        for (event in events) {
            val opponent = event.opponent
            val predicting = event.reason == DirectorReason.BATTLE
            val predictedAt = if (event.reason == DirectorReason.OVERTAKE && opponent != null)
                predictions[event.driver to opponent]?.takeIf {
                    event.utc >= it && (event.utc - it < 60_000L || event.driver in held)
                } else null
            val followPass = predictedAt != null
            val view = if (followPass) DirectorView.PREDICTOR else DirectorView.from(event.reason)
            if (view !in enabled || view == DirectorView.PIT_STOPS || utc - event.utc !in 0..SmartDirector.MAX_AGE_MS) continue
            if (view == DirectorView.INCIDENT) {
                stopped[event.driver] = event.utc
                continue
            }
            if (predicting && !opponent.isNullOrBlank()) {
                predictions.putIfAbsent(event.driver to opponent,event.utc)
            }
            if (predictedAt != null) {
                val key = view to listOf(event.driver)
                val chaser = moments[key]
                // Promote the waiting camera in place. A later contest for
                // the same driver owns its own admission and cooldown.
                if (chaser?.utc == predictedAt && chaser.opponent == opponent && chaser.confirmedUtc == null)
                    moments[key] = chaser.copy(confirmedUtc = event.utc, detail = event.reason.title)
            }
            // A prediction owns only the pursuer. A confirmed change of order
            // adds the new pursuer without replacing the original camera.
            val drivers = when {
                predicting -> listOf(event.driver)
                followPass -> listOf(requireNotNull(opponent))
                else -> listOfNotNull(event.driver,opponent?.takeUnless { it.isBlank() }).distinct()
            }
            val key = view to drivers
            val old = moments[key]
            val rival = when {
                followPass -> event.driver
                predicting -> opponent
                else -> null
            }
            if (old == null || old.utc < event.utc && (view != DirectorView.PREDICTOR || old.opponent != rival)) {
                moments[key] = DirectorShot(view, drivers, event.utc, event.reason.title,
                    opponent = rival, confirmedUtc = event.utc.takeIf { followPass },
                    contestUtc = predictedAt ?: event.utc)
            } else if (followPass && old.opponent == rival && old.confirmedUtc == null) {
                moments[key] = old.copy(confirmedUtc = event.utc, detail = event.reason.title,
                    contestUtc = requireNotNull(predictedAt))
            }
        }
        if (DirectorView.INCIDENT in enabled) {
            // Timing can report the stop before the sector flag, including a
            // stop and retirement on the same tick. Never cut on a flag alone.
            for ((driver,at) in stopped) {
                if (utc - at !in 0..INCIDENT_MS || driver in incidentSince) continue
                if (!sectorCorroborates(t, driver, at, t.flags.at(at)) &&
                    !sectorCorroborates(t, driver, at, flags) && flags.track == TrackCondition.CLEAR) continue
                incidentSince[driver] = at
                val detail = t.laps[driver]?.let { history ->
                    if (history.states.getOrNull(history.snapshotTimeline.floorIndex(at))?.retired == true)
                        "Retirement reported" else null
                } ?: DirectorReason.INCIDENT.title
                val shot = DirectorShot(DirectorView.INCIDENT,listOf(driver),at,detail)
                moments[shot.view to shot.drivers] = shot
            }
            for (msg in t.directorControl.asReversed()) {
                if (utc - msg.utc > INCIDENT_MS) break
                if (msg.utc > utc || msg.driver == null) continue
                val drivers = (listOf(msg.driver) + msg.others).distinct().filter(t.drivers::containsKey)
                if (drivers.isEmpty()) continue
                val key = DirectorView.INCIDENT to drivers
                if ((moments[key]?.utc ?: 0L) <= msg.utc)
                    moments[key] = DirectorShot(DirectorView.INCIDENT, drivers, msg.utc, msg.message)
            }
        }
        val launch = if (race && DirectorView.RESTART in enabled) restartView(t, flags, ranked, utc) else { restart = null; null }
        val exits = if (clear && DirectorView.PIT_EXIT in enabled)
            pitExitViews(t, ranked, utc) else { pitExits.clear(); emptyList() }
        val closer = if (DirectorView.QUALIFYING in enabled) qualifyingView(t, ranked, utc, flags) else { qualifying = null; null }
        return buildList {
            addAll(moments.values)
            addAll(exits)
            listOfNotNull(launch, closer).forEach(::add)
        }.sortedWith(compareByDescending<DirectorShot> { it.priority }.thenByDescending { it.utc }
            .thenBy { it.drivers.first() })
    }

    private companion object {
        const val INCIDENT_MS = 20_000L
        const val MAX_STOP_MS = 60_000L
    }

    private fun restartView(t: SessionTiming, flags: FlagPicture, ranked: List<Ranked>, utc: Long): DirectorShot? {
        if (flags.track == TrackCondition.SAFETY_CAR_ENDING) {
            val notice = t.flags.safetyCarIn.lastOrNull { it <= utc } ?: return null
            val cancelled = t.directorControl.any { it.driver == null && it.utc in notice..utc }
            if (cancelled) { restart = null; return null }
            val pair = (1..2).mapNotNull { rank ->
                ranked.singleOrNull { it.rank == rank && !it.history.states[it.index].inPit }?.id
            }
            restart = if (pair.size == 2) Restart(notice, pair) else null
        } else {
            val old = restart ?: return null
            val green = old.green ?: utc
            restart = if (flags.track == TrackCondition.CLEAR && utc - green <= 12_000L &&
                t.flags.status.lastOrNull { it.first <= utc }?.let { it.second == 1 && it.first >= old.utc } == true)
                old.copy(green = green) else null
        }
        return restart?.let { DirectorShot(DirectorView.RESTART, it.drivers, it.utc) }
    }

    private fun recentExit(row: Ranked, utc: Long, lookback: Long): PitExit? {
        val h = row.history
        if (h.states[row.index].inPit || h.states[row.index].stopped) return null
        var i = row.index
        while (i > 0 && !h.states[i - 1].inPit && utc - h.snapshotTimeline[i] <= lookback) i--
        val exited = h.snapshotTimeline[i]
        if (i == 0 || !h.states[i - 1].inPit || utc - exited !in 0..lookback) return null
        var entered = i - 1
        while (entered > 0 && h.states[entered - 1].inPit) entered--
        if (entered == 0) return null
        return PitExit(h.snapshotTimeline[entered], exited, h.states[entered - 1].position ?: return null)
    }

    private fun pitExitViews(t: SessionTiming, ranked: List<Ranked>, utc: Long): List<DirectorShot> {
        pitExits.entries.removeAll { utc - it.value.utc !in 0..12_000L }
        for ((id,old) in pitExits.toMap()) {
            val driver = ranked.firstOrNull { it.id == old.drivers[0] }
            val rival = ranked.firstOrNull { it.id == old.drivers[1] }
            if (driver != null && rival != null) {
                val a = recentExit(driver, utc, 12_000L)
                val b = recentExit(rival, utc, 120_000L)
                pitExits[id] = if (a != null && b != null && a.entered < b.entered &&
                    a.previousRank > b.previousRank && driver.rank < rival.rank) old.copy(detail = "Undercut confirmed") else old
            }
        }
        if (!t.hasStartFinish || t.geometry.length <= 0f) return pitExits.values.toList()
        fun progress(id: String) = t.tracks[id]?.at(utc)?.let { t.geometry.progress(it.first, it.second) }
        for (driver in ranked.sortedBy { it.rank }) {
            if (driver.id in pitExits) continue
            val exit = recentExit(driver, utc, 3_000L) ?: continue
            val target = progress(driver.id) ?: continue
            val lap = driver.history.lapAt(utc) ?: continue
            val rival = ranked.asSequence().filter {
                it.id != driver.id && abs(it.rank - driver.rank) <= 2 &&
                    it.history.lapAt(utc) == lap && !it.history.states[it.index].inPit && !it.history.states[it.index].stopped
            }.mapNotNull { row ->
                val gap = (target - (progress(row.id) ?: return@mapNotNull null)).mod(1f)
                if (gap <= .025f) row to gap else null
            }.minByOrNull { it.second }?.first ?: continue
            pitExits[driver.id] = DirectorShot(DirectorView.PIT_EXIT, listOf(driver.id, rival.id), exit.exited,
                "Pit exit matchup · Undercut developing")
        }
        return pitExits.values.toList()
    }

    private fun qualifyingView(t: SessionTiming, ranked: List<Ranked>, utc: Long, flags: FlagPicture): DirectorShot? {
        val clock = t.clock.observedAt(utc)
        val sessionPart = clock?.part
        if (!(t.name.contains("Qualifying", true) || t.type.contains("Qualifying", true)) ||
            flags.track != TrackCondition.CLEAR || sessionPart !in 1..3) { qualifying = null; part = null; return null }
        if (sessionPart != part) { qualifying = null; part = sessionPart }
        fun onLap(id: String) = t.states[id]?.at(utc) == LapState.PUSH
        val prior = qualifying?.takeIf { shot ->
            ranked.any { it.id == shot.drivers.first() && !it.history.states[it.index].inPit } && onLap(shot.drivers.first())
        }
        if (prior != null) return prior
        qualifying = null
        if (clock == null || !clock.running || clock.remainingMs !in 1..90_000L) return null
        val cutoff = when (sessionPart) {
            1 -> if (t.drivers.size > 10) 10 + (t.drivers.size - 10) / 2 else return null
            2 -> 10
            else -> 1
        }
        return ranked.filter { onLap(it.id) && !it.history.states[it.index].inPit && abs(it.rank - cutoff) <= 2 }
            .sortedWith(compareBy<Ranked> { abs(it.rank - cutoff) }
                .thenByDescending { row -> row.history.states[row.index].sectors.count { it?.pace == Pace.PURPLE || it?.pace == Pace.GREEN } }
                .thenBy { it.rank })
            .firstOrNull()?.let { driver ->
                val rival = ranked.filter { it.id != driver.id && !it.history.states[it.index].inPit &&
                    !it.history.states[it.index].stopped && it.rank == (if (driver.rank <= cutoff) cutoff + 1 else cutoff) }
                    .singleOrNull()
                DirectorShot(DirectorView.QUALIFYING, listOfNotNull(driver.id, rival?.id), utc).also { qualifying = it }
            }
    }

    private fun sectorCorroborates(t: SessionTiming, driver: String, utc: Long, flags: FlagPicture): Boolean {
        if (flags.yellow.isEmpty() || t.geometry.length <= 0f) return false
        val car = t.tracks[driver]?.at(utc) ?: return false
        val position = t.geometry.progress(car.first, car.second)
        val sector = t.marshalSectors.minByOrNull { (position - t.geometry.progress(it.x, it.y)).mod(1f) }
        return sector != null && sector.number in flags.yellow
    }


}


/** Detection lists are newest-first for the notice. Using that order for
 * admission too lets a series of passes keep overtaking an older waiting pair.
 * Preserve event priority, complete a visible pair first, then serve the oldest
 * still-active contest. No expired event is reintroduced here. */
internal fun Iterable<DirectorShot>.directorAdmissionOrder(installed: Set<String>): List<DirectorShot> =
    sortedWith(compareByDescending<DirectorShot> { it.priority }
        .thenByDescending { shot -> shot.drivers.any(installed::contains) && shot.drivers.any { it !in installed } }
        .thenBy { shot ->
            when (shot.view) {
                DirectorView.OVERTAKES, DirectorView.PREDICTOR -> shot.utc
                else -> 0L
            }
        })

/** Use only installed cameras. A missing participant never holds a moving
 * peer, or a camera from another event, out of the remaining visible slots. */
internal fun retainedDirectorCameras(shots: List<DirectorShot>, visible: Set<String>, available: Map<String,Int>,
                                     room: Int): Map<String,Int> {
    if (room <= 0 || available.isEmpty()) return emptyMap()
    val selected = linkedMapOf<String,Int>()
    for (shot in shots.directorAdmissionOrder(visible)) for (driver in shot.drivers) {
        val lane = available[driver] ?: continue
        if (driver !in visible && driver !in selected && lane !in selected.values) {
            selected[driver] = lane
            if (selected.size == room) return selected
        }
    }
    return selected
}

/** Two confirmed passes with a common car can use one composition change.
 * Require at least half the confirmed-pass window left for both. A late,
 * unrelated or tentative shot must never hold the first pair hostage. */
private fun togetherOnOneCut(first: DirectorShot, next: DirectorShot, utc: Long): Boolean =
    first.view == DirectorView.OVERTAKES && next.view == DirectorView.OVERTAKES &&
        first.drivers.size == 2 && next.drivers.size == 2 &&
        utc - first.utc in 0L..DIRECTOR_PASS_MS / 2 &&
        utc - next.utc in 0L..DIRECTOR_PASS_MS / 2 &&
        first.drivers.any(next.drivers::contains)

/** Rank only shots that would make an actual, fully authorized layout change. */
internal fun <T : Any> directorCameraCandidates(shots: List<DirectorShot>, installed: Set<String>, freeSlots: Int,
                                               allowPartial: Boolean = false, offer: (String) -> T?): List<Pair<DirectorShot, List<T>>> {
    return shots.mapNotNull { shot ->
        val missing = shot.drivers.filterNot(installed::contains)
        if (shot.view == DirectorView.PIT_STOPS || missing.isEmpty() || freeSlots <= 0) return@mapNotNull null
        if (!allowPartial && missing.size > freeSlots) return@mapNotNull null
        val feeds = missing.mapNotNull(offer)
        if (feeds.isNotEmpty() && (allowPartial || feeds.size == missing.size)) shot to feeds else null
    }
}

internal class PairedDirectorCut(val shot: DirectorShot, val ready: Map<String, Int>, val replacement: List<String>)

/** Prefer a receiver layout change that needs no new stream. If only part
 * of a shot is encoded, keep the same event pending. A later replacement
 * carries the entire requested shot, including the drivers already visible. */
internal fun pairedDirectorCut(
    ordered: List<DirectorShot>, manual: Set<String>, retained: Map<String, Int>,
    visibleShot: DirectorShot?, visible: Set<String>, pits: Set<String>, room: Int,
): PairedDirectorCut? {
    var deferred: PairedDirectorCut? = null
    val continuing = visibleShot?.takeIf { shown ->
        shown.drivers.any(visible::contains) && ordered.any(shown::sameEvent)
    }
    for (shot in ordered) {
        val original = visibleShot?.drivers?.singleOrNull()
        val incoming = shot.drivers.singleOrNull()
        val carryChaser = visibleShot != null && original != null && incoming != null && original != incoming &&
            original in visible && visibleShot.view == DirectorView.PREDICTOR &&
            shot.view == DirectorView.PREDICTOR && shot.confirmedUtc != null &&
            visibleShot.contestUtc == shot.contestUtc && visibleShot.contestUtc == visibleShot.utc &&
            shot.opponent == original && visibleShot.opponent == incoming
        // Alternating partial scenes would hide the camera waiting for its
        // partner. A confirmed follow-up may join its original chaser.
        if (continuing != null && !continuing.sameEvent(shot) && !carryChaser &&
            shot.priority <= continuing.priority) continue
        val drivers = (if (carryChaser) listOf(requireNotNull(original)) + shot.drivers else shot.drivers)
            .distinct().filterNot(manual::contains)
        val slots = room - pits.count { it !in drivers }
        if (drivers.isEmpty() || slots <= 0 || carryChaser && drivers.size > slots) continue
        val shown = if (carryChaser || visibleShot?.sameEvent(shot) == true) drivers.filter(visible::contains) else emptyList()
        val readyDrivers = drivers.filter(retained::containsKey)
        val selected = (shown + readyDrivers).distinct().take(slots)
        if (selected.all(retained::containsKey) && selected.any { it !in shown }) {
            return PairedDirectorCut(shot, selected.associateWith(retained::getValue), emptyList())
        }
        if (deferred == null && drivers.size <= slots && drivers.any { it !in retained && it !in shown })
            deferred = PairedDirectorCut(shot, emptyMap(), drivers)
    }
    return deferred
}

/** Choose every compatible camera from the most advanced readiness class.
 * A ready camera never waits for a cold sibling. Cold pairs and simultaneous
 * shots share one cut, within the active route's measured capacity. */
internal fun <T : Any> directorCameraBatch(candidates: List<Pair<DirectorShot, List<T>>>, freeSlots: Int,
                                          canBatch: Boolean, prepared: (T) -> Boolean = { false },
                                          ready: (T) -> Boolean): List<Pair<DirectorShot, List<T>>> {
    if (freeSlots <= 0) return emptyList()
    fun collect(matches: (T) -> Boolean): List<Pair<DirectorShot,List<T>>> {
        val used = linkedSetOf<T>()
        val limit = if (canBatch) freeSlots else 1
        return buildList {
            for ((shot, cameras) in candidates) {
                val available = mutableListOf<T>()
                for (camera in cameras) {
                    if (camera !in used && matches(camera)) {
                        used.add(camera)
                        available.add(camera)
                        if (used.size == limit) break
                    }
                }
                if (available.isNotEmpty()) add(shot to available)
                if (used.size >= limit) break
            }
        }
    }
    val revealed = collect(ready)
    if (revealed.isNotEmpty()) return revealed
    if (canBatch) {
        val resident = collect(prepared)
        if (resident.isNotEmpty()) return resident
    }
    return collect { true }
}

/** Never delay a confirmed event a second time after waiting for a
 * publication. Only a tentative, unprepared prediction needs a dwell. */
internal fun DirectorShot.needsObservation(utc: Long, detected: Long, dwellMs: Long, prepared: Boolean) =
    view == DirectorView.PREDICTOR && confirmedUtc == null && !prepared && utc - detected < dwellMs

/** Reserve room for each eligible shot before cutting. Show its ready
 * cameras independently, keeping the whole event as the ownership key.
 * A cold incident or aged event can still take a turn. */
internal fun <T : Any> directorWholeShots(candidates: List<Pair<DirectorShot,List<T>>>, freeSlots: Int,
                                         canBatch: Boolean, programmeUtc: Long? = null, prepared: (T) -> Boolean,
                                         ready: (T) -> Boolean, recoveryEligible: Boolean = false,
                                         detectedAt: (DirectorShot) -> Long? = { null }): List<Pair<DirectorShot,List<T>>> {
    if (freeSlots <= 0) return emptyList()
    val eligible = candidates.filter { it.second.isNotEmpty() && it.second.size <= freeSlots }
    val installed = eligible.mapNotNull { (shot, cameras) ->
        cameras.filter(ready).takeIf { it.isNotEmpty() }?.let { shot to it }
    }
    val primary = if (installed.isNotEmpty()) installed else {
        val urgent = eligible.filter { it.first.view == DirectorView.INCIDENT || it.first.view == DirectorView.RESTART }
        val waiting = if (programmeUtc == null) emptyList() else eligible.filter { (shot, _) ->
            detectedAt(shot)?.let { programmeUtc - it >= 1_500L } == true
        }
        val pool = when {
            urgent.isNotEmpty() -> urgent
            waiting.isNotEmpty() -> waiting.sortedBy { detectedAt(it.first) }
            else -> eligible
        }
        // Two related passes can share a media cut only at the same
        // readiness. Never make a ready shot wait for an unrelated read.
        val resident = pool.mapNotNull { (shot, cameras) ->
            cameras.filter(prepared).takeIf { it.isNotEmpty() }?.let { shot to it }
        }
        val firstReady = resident.firstOrNull()
        if (firstReady == null || pool.first().first != firstReady.first &&
            (urgent.isNotEmpty() || waiting.isNotEmpty())) pool
        else {
            // A later whole event may cover all the first event's ready
            // cameras with the same cut. Otherwise leave the first ready
            // picture at the head of the queue.
            val shared = pool.firstOrNull { (shot, cameras) ->
                (shot == firstReady.first || urgent.isEmpty() && waiting.isEmpty()) &&
                    cameras.all(prepared) && cameras.containsAll(firstReady.second)
            }
            if (shared == null) resident else listOf(shared) + resident.filterNot { it.first == shared.first }
        }
    }
    val used = linkedSetOf<T>()
    val result = mutableListOf<Pair<DirectorShot,List<T>>>()
    for ((shot,cameras) in primary) {
        if (installed.isEmpty() && result.isNotEmpty() &&
            (programmeUtc == null || !togetherOnOneCut(result.first().first, shot, programmeUtc))) continue
        val missing = cameras.filterNot(used::contains)
        if (missing.isEmpty() || used.size + missing.size > freeSlots) continue
        // The clear reconstruction proof admits at most two new lanes.
        // A third download must not make the first battle miss its cut.
        // Other complete events remain queued, and prepared or already
        // playing groups may still be revealed together.
        if (recoveryEligible && installed.isEmpty() && result.isNotEmpty() && used.size + missing.size > 2 &&
            (used.any { !ready(it) && !prepared(it) } || missing.any { !ready(it) && !prepared(it) })) continue
        used.addAll(missing)
        result.add(shot to missing)
        if (!canBatch || used.size == freeSlots || installed.isEmpty() && result.size == 2) break
    }
    return result
}

/** A lower user limit retires complete camera groups. Connected battles
 * share their middle driver, so never evict one half of either battle. */
internal fun directorOverflow(limit: Int, visible: Int, groups: List<List<String>>): Set<String> {
    if (visible <= limit) return emptySet()
    val clusters = mutableListOf<MutableSet<String>>()
    for (group in groups) {
        val matches = clusters.filter { it.any(group::contains) }
        val cluster = matches.firstOrNull() ?: linkedSetOf<String>().also(clusters::add)
        cluster.addAll(group)
        for (other in matches.drop(1)) {
            cluster.addAll(other)
            clusters.remove(other)
        }
    }
    val retire = linkedSetOf<String>()
    for (group in clusters.asReversed()) {
        if (visible - retire.size <= limit) break
        retire.addAll(group)
    }
    return retire
}

internal fun directorOnboardLimit(preference: Int) = preference.takeIf { it in 1..9 } ?: 9

internal data class DirectorCapacity(val visibleLimit: Int, val visible: Int, val installed: Int,
                                     val physicalLimit: Int, val hidden: Int, val pending: Int = 0) {
    // A draft reserves one place until it commits. It has no presentation credit.
    val visibleRoom get() = (visibleLimit - visible - pending).coerceAtLeast(0)
    val free get() = minOf(visibleRoom, (physicalLimit - installed).coerceAtLeast(0))
    val previewRoom get() = (physicalLimit - installed - hidden).coerceAtLeast(0)
}

/** Automatic onboards may use spare decoder tiles. Manual tiles, an audio
 * owner, main picture and individual quality settings always have priority. */
internal fun directorRenditions(requested: Map<String,Int>, temporary: Set<String>, pinned: Set<String>,
                               programme: String, audio: String?): Map<String,Int> =
    requested.filterKeys { it in temporary && it !in pinned && it != programme && it != audio }
        .mapValues { (_, cap) -> if (cap > 0) minOf(cap,540) else 540 }

/** Publish installed visits immediately. At most two verified cameras
 * resident for the same upcoming parent share a media cut. A cold entrant
 * or a retry after a rejected batch still gets an independent attempt. */
internal fun directorPitBatch(visits: List<DirectorPitVisit>, installed: Set<String>,
                             resident: Set<String>, limit: Int): List<DirectorPitVisit> {
    if (limit < 1) return emptyList()
    val instant = visits.filter { it.driver in installed }
    if (instant.isNotEmpty()) return instant.take(limit)
    val prepared = visits.filter { it.driver in resident }
    return if (prepared.isNotEmpty()) prepared.take(minOf(2, limit)) else visits.take(1)
}

/** Pit visits run in their own publication queue. Budget both queues against
 * the same scene. Never reserve a second slot for a shared camera. */
internal fun directorEventSlots(available: Int, installed: Set<String>, shots: List<DirectorShot>,
                               waitingPits: Set<String>): Int {
    if (waitingPits.isEmpty()) return available
    val shared = shots.flatMapTo(hashSetOf()) { it.drivers }
    val reserved = waitingPits.count { it !in shared && it !in installed }
    val urgent = shots.filter { it.view == DirectorView.INCIDENT || it.view == DirectorView.RESTART }
        .flatMapTo(hashSetOf()) { it.drivers }.count { it !in installed }
    return maxOf(available - reserved, urgent).coerceIn(0,available)
}

/** Pit slots have already been reserved. Keep unrelated cold work behind
 * active pits, while allowing a verified resident camera to use spare room. */
internal fun directorCandidateWhilePitsPending(shot: DirectorShot, pendingPits: Set<String>,
                                               prepared: Boolean): Boolean =
    pendingPits.isEmpty() || prepared || shot.view == DirectorView.INCIDENT ||
        shot.view == DirectorView.RESTART || shot.view == DirectorView.PIT_EXIT ||
        shot.drivers.any(pendingPits::contains)


/** One paired scene. The transfer deadline expires before submission only.
 * A retained scene requires the exact revision's motion receipt. A new load
 * requires a fresh pair of advancing decoder samples after installation. */
internal class DirectorReceiverClock(private val setupDeadline:Long) {
    private var revision:Long?=null
    private var submitted:Long?=null
    private var moving:Long?=null
    private var senderMotionNs:Long?=null
    val visible get()=submitted!=null && moving!=null
    fun motionReceiptNs(layout: Long?): Long? = senderMotionNs.takeIf { layout == revision && visible }
    fun current(now:Long):Boolean {
        val at=submitted ?: return now<setupDeadline
        return now>=at && (visible || now-at<5_000L)
    }
    fun expect(value:Long) {
        if (submitted==null && value>0) { revision=value; moving=null; senderMotionNs=null }
    }
    fun accept(now:Long,layout:Long?):Boolean {
        if (layout!=revision || submitted!=null || !current(now)) return false
        submitted=now
        return visible
    }
    fun motion(now:Long,layout:Long?,priorSampleMs:Long=-1L,receivedNs:Long?=null):Boolean {
        if (!current(now) || layout!=revision || moving!=null) return false
        if (layout==null && (submitted==null || priorSampleMs<requireNotNull(submitted) || priorSampleMs>=now))
            return false
        moving=now
        senderMotionNs=receivedNs
        return visible
    }
}
