package app.grandvisor

import kotlin.math.abs

internal enum class DirectorView(val title: String, val defaultOn: Boolean, val priority: Int) {
    OVERTAKES("Confirmed overtakes", true, 80),
    CLOSE_BATTLES("Close battles", true, 30),
    FASTEST_LAPS("Fastest laps", true, 50),
    PIT_STOPS("Pit-stop onboards", true, 65),
    BATTLE_PAIR("Battle Pair", false, 70),
    RESTART("Restart View", false, 90),
    PIT_EXIT("Pit Exit Matchup", false, 75),
    INCIDENT("Incident View", true, 100),
    QUALIFYING("Qualifying Closer", false, 60);

    val allowsDirectorViewingHold get() = this != RESTART && this != QUALIFYING

    companion object {
        fun from(reason: DirectorReason): DirectorView = when (reason) {
            DirectorReason.OVERTAKE -> OVERTAKES
            DirectorReason.BATTLE -> CLOSE_BATTLES
            DirectorReason.FASTEST_LAP -> FASTEST_LAPS
            DirectorReason.PIT_STOP -> PIT_STOPS
            DirectorReason.INCIDENT -> INCIDENT
        }
    }
}

internal data class DirectorControlEvent(val utc: Long, val driver: String?, val message: String)
internal data class DirectorShot(val view: DirectorView, val drivers: List<String>, val utc: Long, val detail: String = view.title) {
    fun sameEvent(other: DirectorShot) = view == other.view && utc == other.utc && drivers == other.drivers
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

    fun submitted(nowMs: Long): Boolean {
        installed(nowMs)
        if (hasSubmitted) return false
        submittedAtMs = nowMs
        return true
    }

    fun keepAfterEvent(nowMs: Long): Boolean =
        submittedAtMs?.let { nowMs - it in 0L until MIN_VIEW_MS }
            ?: installedAtMs?.let { nowMs - it in 0L until FIRST_SUBMISSION_GRACE_MS }
            ?: false

    companion object {
        private const val MIN_VIEW_MS = 4_000L
        private const val FIRST_SUBMISSION_GRACE_MS = 500L
    }
}

/** A rejected projection may be retried once the UI or output becomes eligible. */
internal class DirectorRetirementRetry {
    private var epoch = Long.MIN_VALUE
    private val attempts = mutableMapOf<Set<Int>, Long>()
    private val blocked = mutableMapOf<Set<Int>, String>()

    private fun advance(clockEpoch: Long) {
        if (epoch != clockEpoch) {
            epoch = clockEpoch
            attempts.clear()
            blocked.clear()
        }
    }

    fun blocked(clockEpoch: Long, tileIds: Set<Int>, reason: String): Boolean {
        advance(clockEpoch)
        if (tileIds !in blocked && blocked.size >= 24) blocked.remove(blocked.keys.first())
        return blocked.put(tileIds, reason) != reason
    }

    fun allow(clockEpoch: Long, tileIds: Set<Int>, nowMs: Long): Boolean {
        advance(clockEpoch)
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

private val directorCarNumber = Regex("""\bCAR\s+(\d{1,3})\b""", RegexOption.IGNORE_CASE)
private val directorIncidentWords = listOf("STOPPED", "INCIDENT", "COLLISION", "OFF TRACK")
private val directorRestartWithdrawalWords = listOf("REMAIN", "WITHDRAWN", "ABORTED")

internal fun directorControlEvent(message: org.json.JSONObject, utc: Long): DirectorControlEvent? {
    val text = message.optString("Message").trim().takeIf { it.isNotEmpty() } ?: return null
    if (text.contains("SAFETY CAR", true) && directorRestartWithdrawalWords.any { text.contains(it, true) })
        return DirectorControlEvent(utc, null, text.take(180))
    if (directorIncidentWords.none { text.contains(it, true) }) return null
    val car = message.optString("RacingNumber").trim().ifEmpty {
        directorCarNumber.find(text)?.groupValues?.get(1).orEmpty()
    }.toIntOrNull()?.takeIf { it in 1..999 } ?: return null
    return DirectorControlEvent(utc, car.toString(), text.take(180))
}

/** Evaluate only source observations at or before the viewer's playback clock. */
internal class DirectorCoverage {
    private data class Battle(val drivers: List<String>, val first: Long, val lastObserved: Long,
                              val gap: Int, val closed: Boolean) {
        fun shot(utc: Long) = if (closed && utc - first >= 1_000L)
            DirectorShot(DirectorView.BATTLE_PAIR, drivers, first) else null
    }
    private data class Restart(val utc: Long, val drivers: List<String>, val green: Long? = null)
    private data class PitExit(val entered: Long, val exited: Long, val previousRank: Int)
    private data class Ranked(val id: String, val rank: Int, val history: DriverLaps, val index: Int)
    private val moments = mutableMapOf<Pair<DirectorView, String>, DirectorShot>()
    private var battle: Battle? = null
    private var restart: Restart? = null
    private var pitExit: DirectorShot? = null
    private var qualifying: DirectorShot? = null
    private var part: Int? = null
    private var lastUtc: Long? = null

    fun reset() {
        moments.clear()
        battle = null; restart = null; pitExit = null; qualifying = null; part = null; lastUtc = null
    }

    fun sample(t: SessionTiming, utc: Long, frame: OvertakeFrame?, events: List<DirectorMoment>,
               enabled: Set<DirectorView>): List<DirectorShot> {
        if (t.archivePartial || t.startedUtc?.let { utc < it } == true || t.finishedUtc?.let { utc >= it } == true) {
            reset()
            return emptyList()
        }
        val before = lastUtc
        if (before != null && utc - before !in 0..2_500L) reset()
        lastUtc = utc
        val flags = t.flags.at(utc)
        val ranked = t.laps.mapNotNull { (id, history) ->
            val index = history.snapshotTimeline.floorIndex(utc)
            val row = history.states.getOrNull(index) ?: return@mapNotNull null
            val rank = row.position ?: return@mapNotNull null
            if (row.retired || utc - history.snapshotTimeline[index] > 5_000L) null else Ranked(id, rank, history, index)
        }
        moments.entries.removeAll { (_, shot) -> shot.view !in enabled || utc - shot.utc !in 0..SmartDirector.MAX_AGE_MS }
        for (event in events) {
            val view = DirectorView.from(event.reason)
            if (view !in enabled || view == DirectorView.PIT_STOPS || utc - event.utc !in 0..SmartDirector.MAX_AGE_MS) continue
            if (view == DirectorView.INCIDENT && !sectorCorroborates(t, event.driver, event.utc, t.flags.at(event.utc))) continue
            val key = view to event.driver
            val old = moments[key]
            if (old == null || old.utc < event.utc && view != DirectorView.CLOSE_BATTLES)
                moments[key] = DirectorShot(view, listOf(event.driver), event.utc, event.reason.title)
        }
        if (DirectorView.INCIDENT in enabled) {
            for (msg in t.directorControl.asReversed()) {
                if (utc - msg.utc > SmartDirector.MAX_AGE_MS) break
                val driver = msg.driver?.takeIf(t.drivers::containsKey) ?: continue
                if (msg.utc > utc) continue
                val key = DirectorView.INCIDENT to driver
                if ((moments[key]?.utc ?: 0L) <= msg.utc)
                    moments[key] = DirectorShot(DirectorView.INCIDENT, listOf(driver), msg.utc, msg.message)
            }
        }
        val race = t.isRace || t.type.equals("Sprint", true)
        val pair = if (race && flags.track == TrackCondition.CLEAR && DirectorView.BATTLE_PAIR in enabled)
            battlePair(frame, ranked, utc) else { battle = null; null }
        val launch = if (race && DirectorView.RESTART in enabled) restartView(t, flags, ranked, utc) else { restart = null; null }
        val exit = if (race && DirectorView.PIT_EXIT in enabled && flags.track == TrackCondition.CLEAR)
            pitExitView(t, ranked, utc) else { pitExit = null; null }
        val closer = if (DirectorView.QUALIFYING in enabled) qualifyingView(t, ranked, utc, flags) else { qualifying = null; null }
        return buildList {
            addAll(moments.values.filter { shot ->
                shot.view != DirectorView.CLOSE_BATTLES || pair?.drivers?.any(shot.drivers::contains) != true
            })
            listOfNotNull(pair, launch, exit, closer).forEach(::add)
        }.sortedWith(compareByDescending<DirectorShot> { it.view.priority }.thenByDescending { it.utc }
            .thenBy { it.drivers.first() })
    }

    private fun battlePair(frame: OvertakeFrame?, ranked: List<Ranked>, utc: Long): DirectorShot? {
        if (frame != null && frame.condition != OvertakeCondition.CLEAR) {
            battle = null
            return null
        }
        if (frame == null || utc - frame.utc !in 0..700L) {
            battle = battle?.takeIf { utc - it.lastObserved in 0L..700L }
            return battle?.let { it.shot(it.lastObserved) }
        }
        val rows = ranked.associateBy { it.id }
        val cars = frame.cars.filter { it.active }.sortedBy { it.rank }
        val candidate = cars.zipWithNext().filter { (lead, chase) ->
            val gap = chase.gap ?: return@filter false
            val separation = lead.distance - chase.distance
            val lap = rows[chase.id]?.let { it.history.states[it.index].lastLap }
            val leadLap = rows[lead.id]?.let { it.history.states[it.index].lastLap }
            val chasingMs = lap?.let { lapMillis(it.time) }
            val leadingMs = leadLap?.let { lapMillis(it.time) }
            chase.rank == lead.rank + 1 && separation in 0.0001..0.035 &&
                (chase.gapUtc?.let { utc - it in 0..2_500L } == true) &&
                gap in 1..1_500 && (chasingMs == null || leadingMs == null || chasingMs <= leadingMs + 1_500)
        }.minWithOrNull(compareBy<Pair<OvertakeCar, OvertakeCar>> {
            if (battle?.drivers == listOf(it.second.id, it.first.id)) 0 else 1
        }.thenBy { it.second.gap }.thenBy { it.first.rank })
        if (candidate == null) { battle = null; return null }
        val (lead, chase) = candidate
        val drivers = listOf(chase.id, lead.id)
        val gap = checkNotNull(chase.gap)
        val old = battle?.takeIf { it.drivers == drivers }
        val current = Battle(drivers, old?.first ?: utc, frame.utc, gap, old?.closed == true || old != null && gap + 15 < old.gap)
        battle = current
        return current.shot(utc)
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

    private fun pitExitView(t: SessionTiming, ranked: List<Ranked>, utc: Long): DirectorShot? {
        val old = pitExit?.takeIf { utc - it.utc in 0..10_000L }
        if (old != null) {
            val driver = ranked.firstOrNull { it.id == old.drivers[0] }
            val rival = ranked.firstOrNull { it.id == old.drivers[1] }
            if (driver != null && rival != null) {
                val a = recentExit(driver, utc, 12_000L)
                val b = recentExit(rival, utc, 120_000L)
                pitExit = if (a != null && b != null && a.entered < b.entered &&
                    a.previousRank > b.previousRank && driver.rank < rival.rank) old.copy(detail = "Undercut confirmed") else old
                return pitExit
            }
        }
        pitExit = null
        if (!t.hasStartFinish || t.geometry.length <= 0f) return null
        fun progress(id: String) = t.tracks[id]?.at(utc)?.let { t.geometry.progress(it.first, it.second) }
        for (driver in ranked.sortedBy { it.rank }) {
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
            return DirectorShot(DirectorView.PIT_EXIT, listOf(driver.id, rival.id), exit.exited,
                "Pit exit matchup · Undercut developing").also { pitExit = it }
        }
        return null
    }

    private fun qualifyingView(t: SessionTiming, ranked: List<Ranked>, utc: Long, flags: FlagPicture): DirectorShot? {
        val clock = t.clock.observedAt(utc)
        val sessionPart = clock?.part
        if (!(t.name.contains("Qualifying", true) || t.type.contains("Qualifying", true)) ||
            flags.track != TrackCondition.CLEAR || sessionPart !in 1..3) { qualifying = null; part = null; return null }
        if (sessionPart != part) { qualifying = null; part = sessionPart }
        fun onLap(id: String) = t.states[id]?.at(utc) == LapState.PUSH
        val prior = qualifying?.takeIf { shot ->
            ranked.any { it.id == shot.drivers.single() && !it.history.states[it.index].inPit } && onLap(shot.drivers.single())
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
            .firstOrNull()?.let { DirectorShot(DirectorView.QUALIFYING, listOf(it.id), utc).also { shot -> qualifying = shot } }
    }

    private fun sectorCorroborates(t: SessionTiming, driver: String, utc: Long, flags: FlagPicture): Boolean {
        if (flags.yellow.isEmpty() || t.geometry.length <= 0f) return false
        val car = t.tracks[driver]?.at(utc) ?: return false
        val position = t.geometry.progress(car.first, car.second)
        val sector = t.marshalSectors.minByOrNull { (position - t.geometry.progress(it.x, it.y)).mod(1f) }
        return sector != null && sector.number in flags.yellow
    }

    private fun lapMillis(value: String): Int? {
        val fields = value.split(':', limit = 2)
        return if (fields.size == 2) {
            val minutes = fields[0].toIntOrNull() ?: return null
            OvertakeGap.feed(fields[1])?.let { minutes * 60_000 + it }
        } else OvertakeGap.feed(value)
    }
}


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

/**
 * Prefer layout-only reveals. Otherwise combine only exact, resident
 * inputs for one event at the same unread parent. No waiting for siblings:
 * an expired event cannot veto another shot or delay an installed camera.
 */
internal fun <T : Any> directorCameraBatch(candidates: List<Pair<DirectorShot, List<T>>>, freeSlots: Int,
                                          canBatch: Boolean, prepared: (T) -> Boolean = { false },
                                          ready: (T) -> Boolean): List<Pair<DirectorShot, List<T>>> {
    return directorMovingBatch(candidates, freeSlots, canBatch, prepared, { false }, ready)
}

internal fun <T : Any> directorMovingBatch(candidates: List<Pair<DirectorShot,List<T>>>, freeSlots: Int,
                                         canBatch: Boolean, prepared: (T) -> Boolean,
                                         advancing: (T) -> Boolean, ready: (T) -> Boolean): List<Pair<DirectorShot,List<T>>> {
    if (freeSlots <= 0) return emptyList()
    val used = mutableSetOf<T>()
    val reveals = buildList {
        for ((shot, cameras) in candidates) {
            val available = cameras.filter(ready).distinct().filterNot(used::contains)
                .take(if (canBatch) freeSlots - used.size else 1)
            if (available.isEmpty()) continue
            add(shot to available)
            used.addAll(available)
            if (!canBatch || used.size == freeSlots) break
        }
    }
    if (reveals.isNotEmpty()) return reveals
    // A moving slot needs no I/O. A cache hit can still need another cut.
    if (canBatch) for ((shot,cameras) in candidates) {
        val advancingNow = cameras.distinct().filter(advancing).take(freeSlots)
        if (advancingNow.isNotEmpty()) return listOf(shot to advancingNow)
    }
    if (canBatch) for ((shot, cameras) in candidates) {
        val resident = cameras.distinct().filter(prepared).take(freeSlots)
        if (resident.isNotEmpty()) return listOf(shot to resident)
    }
    val (shot, cameras) = candidates.firstOrNull { it.second.isNotEmpty() } ?: return emptyList()
    return listOf(shot to cameras.take(1))
}
