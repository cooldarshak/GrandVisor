package app.grandvisor

import org.json.JSONObject

/** How a sector or lap compares: the broadcast's yellow, green and purple. */
enum class Pace { NONE, YELLOW, GREEN, PURPLE }

/** A sector time plus the F1 micro-sector status strip and its previous value. */
data class SectorCell(
    val time: String,
    val pace: Pace,
    val segments: List<Int> = emptyList(),
    val previousTime: String = "",
)

/** What a driver's timing card shows at one moment. */
data class CardState(
    val position: Int?,
    /** S1..S3 of the lap in progress; null where not yet set. */
    val sectors: List<SectorCell?>,
    /** S1..S3 of the last full lap, shown with its lap time just after the line. */
    val lapSectors: List<SectorCell?>,
    /** Time into the current lap, ms; null in the pits or before the first crossing. */
    val runningMs: Long?,
    val lastLap: SectorCell?,
    /** Gap to the fastest in qualifying, else the interval to the car ahead. */
    val gap: String?,
    val inPit: Boolean,
    /** Gap to the leader (races) or to the fastest lap (qualifying), for the timing tower. */
    val toLeader: String? = null,
    /** Gap to the car ahead, for the timing tower. */
    val ahead: String? = null,
    val bestLap: SectorCell? = null,
    val retired: Boolean = false,
    /** Positive means gained places since the first position observed by this timing stream. */
    val positionChange: Int? = null,
    val stopped: Boolean = false,
)

/**
 * Non-race LAST is a timed-lap display, not elapsed pit/out-lap time.
 * Use the same 40–240 second plausibility window as DriverLaps.lapWindows.
 * This is a display sanity rule, not an FIA lap-deletion or validity verdict.
 * Never replace LAST with BEST or a future lap.
 */
internal object TowerTimedLapPolicy {
    private val format=Regex("(?:(\\d{1,2}):([0-5]\\d)|([0-9]{1,3}))\\.([0-9]{3})")
    fun plausible(cell:SectorCell?):Boolean {
        val text=cell?.time?:return false
        val m=format.matchEntire(text.trim())?:return false
        val seconds=if(m.groupValues[1].isNotEmpty())
            m.groupValues[1].toLong()*60+m.groupValues[2].toLong()
        else m.groupValues[3].toLong()
        return seconds*1000+m.groupValues[4].toLong() in 40_000L..240_000L
    }
    fun display(state:CardState,race:Boolean):String = when{
        state.retired -> "OUT"
        state.stopped -> "STOP"
        race&&state.inPit -> "PIT"
        race||plausible(state.lastLap) -> state.lastLap?.time?.ifBlank{"–"}?:"–"
        else -> "–"
    }
}

/** One worker-owned cursor per driver; a repeated invalid interval is
 * searched once. Bounded lookback cannot manufacture a last lap if a preview
 * or live subscription omits prior history. Backward seeks never use future data. */
internal class TowerTimedLapHistory {
    private data class Interval(val source:DriverLaps,val from:Int,val through:Int,val last:SectorCell?)
    private val intervals=HashMap<String,Interval>()
    fun state(number:String,source:DriverLaps,index:Int,raw:CardState,race:Boolean):CardState{
        if(race)return raw
        val lap=raw.lastLap
        val chosen=if(lap==null||TowerTimedLapPolicy.plausible(lap))lap else {
            val old=intervals[number]?.takeIf{it.source===source&&index>=it.from}
            if(old!=null&&index<=old.through)old.last else {
                var i=index-1
                val limit=maxOf(0,index-4096)
                var result:SectorCell?=null
                var from=index
                while(i>=limit){
                    if(old!=null&&i in old.from..old.through){
                        result=old.last;from=old.from;break
                    }
                    val candidate=source.states[i].lastLap
                    if(candidate==null)break
                    if(TowerTimedLapPolicy.plausible(candidate)){
                        result=candidate;break
                    }
                    from=i;i--
                }
                intervals[number]=Interval(source,from,index,result)
                result
            }
        }
        return if(raw.positionChange==null&&chosen===lap)raw else raw.copy(lastLap=chosen,positionChange=null)
    }
}

/** The tower shows a single lap. A previous sector supplies only the strip's width. */
internal fun CardState.towerSector(index: Int): SectorCell? {
    val current = sectors.getOrNull(index)
    val previousCount = lapSectors.getOrNull(index)?.segments?.size ?: 0
    val currentCount = current?.segments?.size ?: 0
    if (previousCount <= currentCount) return current
    val strip = List(previousCount) { current?.segments?.getOrNull(it) ?: 0 }
    return SectorCell(current?.time.orEmpty(), current?.pace ?: Pace.NONE, strip, current?.previousTime.orEmpty())
}

/** A tower-only owner keeps immutable mini-sector strips across unrelated
 * speed, tyre, position and header updates. The original CardState is never
 * changed. Rust handles bounded numeric padding; the reference path remains
 * available for longer histories or unavailable JNI. */
internal class TowerSectorNormalizer(private val nativeRequested: Boolean) {
    private data class Cached(val current: List<SectorCell?>, val previous: List<SectorCell?>,
        val normalized: List<SectorCell?>)
    private val rows = HashMap<String, Cached>()
    private val counts = IntArray(6)
    private val input = IntArray(192)
    private val output = IntArray(192)
    private var actual: Boolean? = null

    fun sample(number: String, state: CardState): List<SectorCell?> {
        val cached = rows[number]
        if (cached != null && cached.current == state.sectors && cached.previous == state.lapSectors)
            return cached.normalized
        var bounded = true
        var needsPadding = false
        for (i in 0..2) {
            val current = state.sectors.getOrNull(i)?.segments.orEmpty()
            val previous = state.lapSectors.getOrNull(i)?.segments?.size ?: 0
            counts[2*i] = current.size
            counts[2*i+1] = maxOf(current.size, previous)
            needsPadding = needsPadding || previous > current.size
            if (counts[2*i+1] > 64) bounded = false
            else current.forEachIndexed { j, value -> input[64*i+j] = value }
        }
        val native = nativeRequested && bounded && needsPadding &&
            app.grandvisor.tiled.NativeHotPath.normalizeSectors(input, counts, output)
        if (nativeRequested && needsPadding && actual != native) {
            actual = native
            android.util.Log.i("PitwallNativeHotPath", "TOWER_SECTOR_ENGINE requested=RUST actual=" +
                if (native) "RUST reason=STRIP_NORMALIZED" else "JVM reason=NATIVE_LIMIT_OR_UNAVAILABLE")
        }
        val result = List(3) { i ->
            val current = state.sectors.getOrNull(i)
            if (!native) state.towerSector(i)
            else if (counts[2*i] == counts[2*i+1]) current
            else SectorCell(current?.time.orEmpty(), current?.pace ?: Pace.NONE,
                List(counts[2*i+1]) { j -> output[i*64+j] }, current?.previousTime.orEmpty())
        }
        rows[number] = Cached(state.sectors, state.lapSectors, result)
        return result
    }
    fun retainOnly(numbers: Set<String>) { rows.keys.retainAll(numbers) }
}

/**
 * One driver's timing through the session, as recorded snapshots: each change to the sectors,
 * last lap, gap, position or pit status keeps a full copy of the state, so [at] is a lookup
 * rather than a replay.
 */
/** Last sample at or before the playback clock. Handles repeated timestamps. */
internal fun LongArray.floorIndex(utcMs: Long): Int {
    var low = 0
    var high = size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (this[mid] <= utcMs) low = mid + 1 else high = mid
    }
    return low - 1
}

/** Exact predecessor plus the covered interval. No speculative samples are
 * manufactured for drivers whose first recorded event is after the window. */
internal fun historyWindowRange(size: Int, from: Long, until: Long, at: (Int) -> Long): IntRange? {
    if (size == 0 || from > until || at(0) > until) return null
    fun floor(time: Long): Int {
        var low = 0
        var high = size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (at(middle) <= time) low = middle + 1 else high = middle
        }
        return low - 1
    }
    return floor(from).coerceAtLeast(0)..floor(until)
}

/** Copy-on-transition index. Historical snapshots retain their own final
 * interval when the next publication closes or corrects a pit entry. */
internal class PitSpells(val completed: List<Pair<Long, Long>> = emptyList(), val open: Long? = null) {
    fun update(utc: Long, inPit: Boolean): PitSpells = when {
        inPit && open == null -> PitSpells(completed, utc)
        !inPit && open != null -> PitSpells(completed + (open to utc))
        else -> this
    }
    companion object {
        fun from(times: TimingTimestamps, snapshots: List<DriverLaps.Snapshot>): PitSpells {
            var spans = PitSpells()
            snapshots.forEachIndexed { index, snapshot ->
                if ((spans.open != null) != snapshot.inPit) spans = spans.update(times[index], snapshot.inPit)
            }
            return spans
        }
    }
}

class DriverLaps internal constructor(
    internal val snapshotTimeline: TimingTimestamps,
    internal val states: List<Snapshot>,
    internal val crossingTimeline: TimingTimestamps,
    /** When the driver's completed-lap count changed, and to what. */
    internal val lapTimeline: TimingTimestamps,
    internal val lapCounts: IntArray = IntArray(0),
    internal val initialPosition: Int? = states.firstOrNull()?.position,
    private val pitSpells: PitSpells = PitSpells.from(snapshotTimeline, states),
) {
    constructor(times: LongArray, states: List<Snapshot>, crossings: LongArray,
                lapTimes: LongArray = LongArray(0), lapCounts: IntArray = IntArray(0),
                initialPosition: Int? = states.firstOrNull()?.position) :
        this(TimingTimestamps.jvm(times, times.size), states,
            TimingTimestamps.jvm(crossings, crossings.size), TimingTimestamps.jvm(lapTimes, lapTimes.size),
            lapCounts, initialPosition)

    internal val times: LongArray get() = snapshotTimeline.legacyArray()
    internal val crossings: LongArray get() = crossingTimeline.legacyArray()
    internal val lapTimes: LongArray get() = lapTimeline.legacyArray()
    internal fun compact(pool: SpeedTimestampPool): DriverLaps =
        DriverLaps(snapshotTimeline.compact(pool), pool.freezeDriverSnapshots(states), crossingTimeline.compact(pool),
            lapTimeline.compact(pool), lapCounts, initialPosition, pitSpells)

    internal fun shiftedBy(offsetMs: Long) = DriverLaps(
        snapshotTimeline.shiftedBy(offsetMs), states, crossingTimeline.shiftedBy(offsetMs), lapTimeline.shiftedBy(offsetMs), lapCounts, initialPosition,
    )

    /** A bounded immutable UI/cache window. Preserve original rank baseline,
     * lap counter, previous crossingTimeline and the actual beginning of an ongoing pit spell. */
    internal fun previewWindow(from: Long, until: Long): DriverLaps? {
        val range = historyWindowRange(snapshotTimeline.size, from, until) { snapshotTimeline[it] } ?: return null
        var first = range.first
        if (states[first].inPit) {
            while (first > 0 && states[first - 1].inPit) first--
            if (first > 0) first-- // carry the last non-pit rank into the preview
        }
        val end = range.last + 1
        val crossingRange = historyWindowRange(crossingTimeline.size, from, until) { crossingTimeline[it] }
        val lapRange = historyWindowRange(lapTimeline.size, from, until) { lapTimeline[it] }
        val selected = when (states) {
            is RollingDriverSnapshots.Frozen -> states.window(first, end)
            is RollingDriverSnapshots.Window -> states.window(first, end)
            else -> states.subList(first, end).toList()
        }
        return DriverLaps(snapshotTimeline.copyOfRange(first, end), selected,
            crossingRange?.let { crossingTimeline.copyOfRange((it.first - 8).coerceAtLeast(0), it.last + 1) } ?: LongArray(0),
            lapRange?.let { lapTimeline.copyOfRange(it.first, it.last + 1) } ?: LongArray(0),
            lapRange?.let { lapCounts.copyOfRange(it.first, it.last + 1) } ?: IntArray(0),
            initialPosition)
    }

    internal fun withInitialPosition(position: Int?): DriverLaps =
        DriverLaps(snapshotTimeline, states, crossingTimeline, lapTimeline, lapCounts, position, pitSpells)

    class Snapshot(
        val position: Int?,
        val sectors: List<SectorCell?>,
        val lapSectors: List<SectorCell?>,
        val lastLap: SectorCell?,
        val gap: String?,
        val inPit: Boolean,
        val toLeader: String?,
        val ahead: String?,
        /** Genuine retirement; temporary stop is independent. */
        val retired: Boolean = false,
        val bestLap: SectorCell? = null,
        val stopped: Boolean = false,
    )

    /**
     * The lap the driver was on at [utcMs]: one more than F1's count of laps completed then.
     * Null before the first count received (a live feed joined mid-session knows nothing
     * earlier). Counting crossingTimeline instead started every live session at lap 1.
     */
    fun lapAt(utcMs: Long): Int? {
        val i = lapTimeline.floorIndex(utcMs)
        return if (i < 0) null else lapCounts[i] + 1
    }

    /** Each trip down the pit lane that came back out, as (in, out) UTC ms, from F1's InPit/PitOut. */
    val pitStops: List<Pair<Long, Long>> get() = pitSpells.completed

    /**
     * The driver's pace just before [utcMs]: the median of their last few laps, leaving out any
     * too slow or too fast to be laps run on track (a red flag, a lap counted twice).
     */
    fun typicalLapMs(utcMs: Long): Long? {
        var index = crossingTimeline.floorIndex(utcMs)
        if (index < 1) return null
        val durations = LongArray(RECENT_LAPS)
        var count = 0
        var end = crossingTimeline[index]
        while (index > 0 && count < durations.size) {
            val start = crossingTimeline[--index]
            val duration = end - start
            if (duration in MIN_LAP_MS..MAX_LAP_MS) durations[count++] = duration
            end = start
        }
        if (count == 0) return null
        durations.sort(0, count)
        return durations[count / 2]
    }

    /** Every lap finished by [utcMs] that could have been run on track, as (start, end) UTC ms, oldest first. */
    fun lapWindows(utcMs: Long): List<Pair<Long, Long>> =
        (1 until crossingTimeline.size)
            .filter { crossingTimeline[it] <= utcMs }
            .map { crossingTimeline[it - 1] to crossingTimeline[it] }
            .filter { (start, end) -> end - start in MIN_LAP_MS..MAX_LAP_MS }

    internal fun recentLapWindows(completedIndex: Int, limit: Int,
                                  accept: (Long, Long) -> Boolean): List<Pair<Long, Long>> {
        val result = ArrayList<Pair<Long, Long>>(limit)
        var i = completedIndex
        while (i > 0 && result.size < limit) {
            val end = crossingTimeline[i]
            val start = crossingTimeline[--i]
            if (end - start in MIN_LAP_MS..MAX_LAP_MS && accept(start, end)) result.add(start to end)
        }
        result.reverse()
        return result
    }

    internal fun hasRankAt(utcMs: Long): Boolean =
        states.getOrNull(snapshotTimeline.floorIndex(utcMs))?.position != null

    /** Whether the driver was out of the race at [utcMs]. */
    fun retiredAt(utcMs: Long): Boolean = retiredAtSnapshot(snapshotTimeline.floorIndex(utcMs))
    internal fun retiredAtSnapshot(index: Int): Boolean =
        index in states.indices && ((states as? CompactDriverSnapshots)?.retiredAt(index)
            ?: (states as? RollingDriverSnapshots.Frozen)?.retiredAt(index)
            ?: (states as? RollingDriverSnapshots.Window)?.retiredAt(index) ?: states[index].retired)

    /** When the driver's current spell in the pit lane began, if they're in it at [utcMs]. */
    fun inPitSince(utcMs: Long): Long? {
        val i = snapshotTimeline.floorIndex(utcMs)
        if (i < 0 || !states[i].inPit) return null
        val spans = pitSpells
        spans.open?.let { if (it <= utcMs) return it }
        var lo = 0
        var hi = spans.completed.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (spans.completed[mid].first <= utcMs) lo = mid + 1 else hi = mid
        }
        return spans.completed.getOrNull(lo - 1)?.first
    }

    /** When the driver last crossed the line, by [utcMs]. */
    fun lastCrossing(utcMs: Long): Long? = crossingTimeline.getOrNull(crossingTimeline.floorIndex(utcMs))

    fun at(utcMs: Long, includeRunningTime: Boolean = true): CardState? {
        return atSnapshot(snapshotTimeline.floorIndex(utcMs), utcMs, includeRunningTime)
    }

    internal fun atSnapshot(i: Int, utcMs: Long, includeRunningTime: Boolean = false): CardState? {
        if (i !in states.indices || i !in snapshotTimeline.indices) return null
        val s = states[i]
        val lapStart = if (includeRunningTime && !s.inPit) lastCrossing(utcMs) else null
        return CardState(
            position = s.position,
            sectors = s.sectors,
            lapSectors = s.lapSectors,
            runningMs = lapStart?.let { utcMs - it },
            lastLap = s.lastLap,
            gap = s.gap,
            inPit = s.inPit,
            toLeader = s.toLeader,
            ahead = s.ahead,
            bestLap = s.bestLap,
            retired = s.retired,
            stopped = s.stopped,
            positionChange = initialPosition?.let { first -> s.position?.let { first - it } },
        )
    }

    private companion object {
        const val MIN_LAP_MS = 40_000L
        const val MAX_LAP_MS = 240_000L
        const val RECENT_LAPS = 5
    }
}

internal fun LongArray.shiftedBy(offsetMs: Long) = LongArray(size) { this[it] + offsetMs }

/**
 * Builds every driver's [DriverLaps] from F1's TimingData and TimingDataF1 streams. Lines are "HH:MM:SS.mmm" +
 * JSON; the first is a full snapshot, the rest are partial updates under Lines.<number>. Sectors
 * come as a list in the snapshot and as an index-keyed object in updates; a sector's Value goes
 * empty when a new lap starts.
 */
/** Single scalar decision, shared by the archive and rolling live parser.
 * Rust mode owns the decision; the JVM only extracts normalized JSON evidence
 * and preserves timestamped Android domain objects. No per-frame JNI calls. */
internal class RetirementStatusPolicy(private val nativeRequested: Boolean) {
    private var reported: Boolean? = null

    fun decide(flags: Int): Int {
        if (!nativeRequested) return reference(flags)
        val value = app.grandvisor.tiled.NativeHotPath.retirementState(flags)
        val native = value in 0..3
        if (reported != native) {
            reported = native
            android.util.Log.i("PitwallNativeHotPath", "DRIVER_STATUS_ENGINE requested=RUST actual=" +
                if (native) "RUST reason=RETIREMENT_RECONCILED" else "JVM reason=NATIVE_UNAVAILABLE")
        }
        return if (native) value else reference(flags)
    }

    companion object {
        const val RETIRED = 1
        const val PENDING = 2
        const val ASSERT = 4
        const val CORRECT = 8
        const val FRESH = 16
        const val LAP_OR_PIT = 32
        const val SECTOR = 64

        fun reference(flags: Int): Int {
            if (flags !in 0..127) return -1
            if ((flags and ASSERT) != 0) return RETIRED
            if ((flags and RETIRED) == 0) return 0
            val pending = (flags and PENDING) != 0
            if ((flags and FRESH) == 0) return if (pending) RETIRED or PENDING else RETIRED
            val corrected = pending || (flags and CORRECT) != 0
            // A late final lap or pit marker is not an explicit retirement correction.
            if (corrected && (flags and (LAP_OR_PIT or SECTOR)) != 0) return 0
            return if (corrected) RETIRED or PENDING else RETIRED
        }
    }
}

object DriverTimingParser {
    private const val LATE_SECTOR_MS = 3_000L
    private const val MAX_MINI_SECTORS = 64

    private class Live(val nativeRequested: Boolean) {
        var position: Int? = null
        val sector = arrayOfNulls<SectorCell>(3)
        val sectorFlags = Array(3) { BooleanArray(2) }   // personal, overall
        val sectorValue = Array(3) { "" }
        val lapSectors = arrayOfNulls<SectorCell>(3)
        var crossedAt: Long? = null
        var lastLap: SectorCell? = null
        var lastLapValue = ""
        val lastLapFlags = BooleanArray(2)
        var bestLap: SectorCell? = null
        var bestLapValue = ""
        val bestLapFlags = BooleanArray(2)
        val sectorSegments = Array(3) { emptyList<Int>() }
        val sectorPrevious = Array(3) { "" }
        var gap: String? = null
        var toLeader: String? = null
        var ahead: String? = null
        private var primaryGapAt = Long.MIN_VALUE
        private var primaryLeaderAt = Long.MIN_VALUE
        private var primaryAheadAt = Long.MIN_VALUE
        fun updateGap(value: String?, time: Long, source: Int) {
            if (source == 0 || primaryGapAt != time) gap = value
            if (source == 0) primaryGapAt = time
        }
        fun updateLeader(value: String?, time: Long, source: Int) {
            if (source == 0 || primaryLeaderAt != time) toLeader = value
            if (source == 0) primaryLeaderAt = time
        }
        fun updateAhead(value: String?, time: Long, source: Int) {
            if (source == 0 || primaryAheadAt != time) ahead = value
            if (source == 0) primaryAheadAt = time
        }
        var inPit = false
        var retired = false
        var retirementAssertedAt = Long.MIN_VALUE
        var retirementCorrectionPending = false
        var primaryRetiredAt = Long.MIN_VALUE
        var primaryStoppedAt = Long.MIN_VALUE
        var primaryPitAt = Long.MIN_VALUE
        var primaryLapAt = Long.MIN_VALUE
        var stopped = false
        var laps: Int? = null
        val times = RollingTimingIndex(nativeRequested)
        val snaps = RollingDriverSnapshots(nativeRequested)
        val crossings = RollingTimingIndex(nativeRequested)
        val lapTimes = RollingTimingIndex(nativeRequested)
        val lapCounts = ArrayList<Int>()

        private fun sameCell(a: SectorCell?, b: SectorCell?): Boolean =
            a === b || (a != null && b != null && a.time == b.time && a.pace == b.pace &&
                a.segments == b.segments && a.previousTime == b.previousTime)

        private fun matches(previous: DriverLaps.Snapshot): Boolean =
            previous.position == position && previous.gap == gap && previous.inPit == inPit &&
                previous.toLeader == toLeader && previous.ahead == ahead && previous.retired == retired && previous.stopped == stopped &&
                sameCell(previous.lastLap, lastLap) && sameCell(previous.bestLap, bestLap) &&
                sector.indices.all { sameCell(previous.sectors[it], sector[it]) && sameCell(previous.lapSectors[it], lapSectors[it]) }

        private var beforeLast = PitSpells()
        var pitIndex = beforeLast
            private set
        private var snapshotRevision = 0L
        private var publishedRevision = -1L
        private var publishedCrossings = -1
        private var publishedLapCount = -1
        private var published: DriverLaps? = null

        fun publish(pool: SpeedTimestampPool): DriverLaps {
            if (publishedRevision == snapshotRevision && publishedCrossings == crossings.size &&
                publishedLapCount == lapTimes.size) published?.let { return it }
            return DriverLaps(times.freeze(pool), snaps.snapshot(), crossings.freeze(pool),
                lapTimes.freeze(pool), lapCounts.toIntArray(), pitSpells = pitIndex).also {
                published = it
                publishedRevision = snapshotRevision
                publishedCrossings = crossings.size
                publishedLapCount = lapTimes.size
            }
        }

        fun snap(t: Long) {
            if (snaps.lastOrNull()?.let(::matches) == true) return
            // Share the immutable lists across gap/position-only snapshots rather
            // than retaining two new list/backing arrays for every such delta.
            val previous = snaps.lastOrNull()
            val currentSectors = previous?.sectors?.takeIf { old ->
                sector.indices.all { sameCell(old[it], sector[it]) }
            } ?: sector.toList()
            val completedSectors = previous?.lapSectors?.takeIf { old ->
                lapSectors.indices.all { sameCell(old[it], lapSectors[it]) }
            } ?: lapSectors.toList()
            val copy = DriverLaps.Snapshot(position, currentSectors, completedSectors, lastLap, gap, inPit, toLeader, ahead, retired, bestLap, stopped)
            snapshotRevision++
            if (times.lastOrNull() == t) snaps.replaceLast(copy)
            else { beforeLast = pitIndex; times += t; snaps.append(copy) }
            pitIndex = beforeLast.update(t, inPit)
        }

    }

    /** A native record is committed as a whole or passed untouched to the
     * JSONObject reference parser. ASCII spans preserve empty vs absent gap
     * fields and the original primary/supplement ordering. */
    private class SimpleTowerDecoder(val nativeRequested: Boolean) {
        private val scratch = if (nativeRequested)
            LongArray(app.grandvisor.tiled.NativeHotPath.REPLAY_TOWER_WORDS) else null
        private val keys = if (scratch != null) arrayOfNulls<String>(1000) else null
        private val complexRows = if (scratch != null) arrayOfNulls<ReplayTimingFields>(128) else null
        private val complexWords by lazy { LongArray(NativeReplayTimingFields.MAX_RECORD_WORDS) }
        var accepted = 0
            private set
        var nativeComplexRows = 0
            private set
        var referenceComplexRows = 0
            private set
        fun apply(json: String, time: Long, drivers: MutableMap<String, Live>,
                  stateHistory: StateHistoryAccumulator?, statusPolicy: RetirementStatusPolicy,
                  source: Int = 0, liveStates: LiveTimingArchive.RetainedLiveStates? = null): Boolean {
            val out = scratch ?: return false
            if (!app.grandvisor.tiled.NativeHotPath.replayTowerSimple(json, out)) return false
            val numbers = requireNotNull(keys)
            val rows = requireNotNull(complexRows)
            val count = out[0].toInt()
            if (count !in 0..rows.size) return false
            fun text(span: Long): String? =
                json.substring((span ushr 32).toInt(), span.toInt()).ifEmpty { null }
            try {
                // Validate every complex row before mutating any driver.
                // Canonical typed rows have exact coercion and nested spans;
                // all other forms must pass Android's reference parser.
                var wordsUsed = 0
                for (i in 0 until count) {
                    val span = out[1 + 6 * i + 5]
                    if (span == -1L) continue
                    val row = json.substring((span ushr 32).toInt(), span.toInt())
                    val tokens = app.grandvisor.tiled.NativeHotPath.replayComplexFields(row, complexWords, wordsUsed)
                    if (tokens > 0) {
                        rows[i] = NativeReplayTimingFields(row, complexWords, wordsUsed)
                        wordsUsed += tokens * NativeReplayTimingFields.WORDS
                        nativeComplexRows++
                    } else {
                        rows[i] = runCatching { replayFields(JSONObject(row)) }.getOrNull() ?: return false
                        referenceComplexRows++
                    }
                }
                for (i in 0 until count) {
                    val at = 1 + 6 * i
                    val number = out[at].toInt()
                    val key = numbers[number] ?: number.toString().also { numbers[number] = it }
                    val live = drivers.getOrPut(key) { Live(true) }
                    val row = rows[i]
                    liveStates?.acceptDriver(key, row, time)
                    if (row != null) {
                        if (source == 0) stateHistory?.acceptDriver(key, row, time)
                        DriverTimingParser.apply(live, row, time, statusPolicy, source)
                    } else {
                        if (out[at + 1] != Long.MIN_VALUE) live.position = out[at + 1].toInt()
                        if (out[at + 2] != -1L) live.updateGap(text(out[at + 2]), time, source)
                        if (out[at + 3] != -1L) live.updateLeader(text(out[at + 3]), time, source)
                        if (out[at + 4] != -1L) live.updateAhead(text(out[at + 4]), time, source)
                    }
                    live.snap(time)
                }
            } finally {
                // Release all complex JSON trees before the next record,
                // including the early return to the whole-record fallback.
                rows.fill(null, 0, count)
            }
            accepted++
            return true
        }
    }

    /**
     * Parses the normal TimingData stream and the optional TimingDataF1 supplement together.
     * F1 publishes micro-sector segment status on the latter. Events are ordered by UTC so a
     * delayed snapshot from one topic cannot roll back a newer update from the other.
     */
    private data class TimedLine(val time: Long, val source: Int, val line: String, val prefix: Int)

    private fun timedLines(lines: Sequence<String>, source: Int, streamStart: Long,
                           invalid:()->Unit={}): Sequence<TimedLine> =
        lines.mapNotNull { line ->
            val prefix = streamPrefixLength(line)
            if (line.length <= prefix) {
                if(line.trim().trim('\uFEFF').isNotEmpty())invalid()
                null
            } else runCatching { TimedLine(streamStart + streamOffsetMs(line, prefix), source, line, prefix) }
                .onFailure{invalid()}.getOrNull()
        }

    /**
     * A live connection owns its merged reducer across publications. New events
     * are admitted only after validating their complete time/source order; a
     * late primary at the same UTC as an already-consumed supplement requires
     * a rebuild, as does an archive backfill. Sealed native histories are reused.
     */
    internal class RetainedLiveHistory(private val streamStart: Long, private val nativeRequested: Boolean) {
        private val drivers = mutableMapOf<String, Live>()
        private val decoder = SimpleTowerDecoder(nativeRequested)
        val nativeRecords: Int get() = decoder.accepted
        val nativeComplexRows:Int get()=decoder.nativeComplexRows
        val referenceComplexRows:Int get()=decoder.referenceComplexRows
        private val policy = RetirementStatusPolicy(nativeRequested)
        private val liveStates = LiveTimingArchive.RetainedLiveStates(streamStart, nativeRequested)
        fun states(): StateParse = liveStates.publish()
        private var lastTime = Long.MIN_VALUE
        private var lastSource = -1
        private var poisoned = false
        var consumedRecords = 0L
            private set

        private val order = compareBy<TimedLine>({ it.time }, { it.source })

        fun append(primary: String, supplement: String): Map<String, DriverLaps>? {
            if (poisoned) return null
            val a = timedLines(primary.lineSequence(), 0, streamStart)
            val b = timedLines(supplement.lineSequence(), 1, streamStart)
            val primaryOrdered = timingStreamIsChronological(primary) {}
            val events = if (primaryOrdered && timingStreamIsChronological(supplement) {})
                mergeOrdered(a, b).iterator() else (a + b).sortedWith(order).iterator()
            var next = if (events.hasNext()) events.next() else null
            if (next?.let { it.time < lastTime || (it.time == lastTime && it.source < lastSource) } == true)
                return null
            try {
                // The live reference state reducer is arrival-ordered; a
                // nonchronological primary must retain that exact fallback.
                if (!primaryOrdered) liveStates.append(primary)
                while (next != null) {
                    val event = next
                    val stateSink = liveStates.takeIf { primaryOrdered && event.source == 0 &&
                        LiveTimingArchive.RetainedLiveStates.hasStateFields(event.line) }
                    consumeRecord(event, drivers, decoder, null, policy, stateSink)
                    lastTime = event.time
                    lastSource = event.source
                    consumedRecords++
                    next = if (events.hasNext()) events.next() else null
                }
                val pool = SpeedTimestampPool(nativeRequested)
                return drivers.mapValues { (_, driver) -> driver.publish(pool) }
            } catch (error: Exception) {
                poisoned = true
                throw error
            }
        }
    }

    /** Returns 0 for a valid Lines record, 1 for invalid JSON, 2 for missing Lines. */
    private fun consumeRecord(event: TimedLine, drivers: MutableMap<String, Live>,
                              decoder: SimpleTowerDecoder, stateHistory: StateHistoryAccumulator?,
                              policy: RetirementStatusPolicy,
                              liveStates: LiveTimingArchive.RetainedLiveStates? = null): Int {
        val payload = event.line.substring(event.prefix)
        if (decoder.apply(payload, event.time, drivers, stateHistory, policy, event.source, liveStates)) return 0
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return 1
        val lines = json.optJSONObject("Lines") ?: return 2
        if (event.source == 0) stateHistory?.accept(lines, event.time)
        lines.keys().forEach { number ->
            val d = lines.optJSONObject(number) ?: return@forEach
            val live = drivers.getOrPut(number) { Live(decoder.nativeRequested) }
            val fields = requireNotNull(replayFields(d))
            liveStates?.acceptDriver(number, fields, event.time)
            apply(live, fields, event.time, policy, event.source)
            live.snap(event.time)
        }
        return 0
    }

    private fun mergeOrdered(primary: Sequence<TimedLine>, supplement: Sequence<TimedLine>): Sequence<TimedLine> = sequence {
        val a = primary.iterator()
        val b = supplement.iterator()
        var first = if (a.hasNext()) a.next() else null
        var second = if (b.hasNext()) b.next() else null
        while (first != null || second != null) {
            if (second == null || (first != null && first.time <= second.time)) {
                yield(checkNotNull(first))
                first = if (a.hasNext()) a.next() else null
            } else {
                yield(second)
                second = if (b.hasNext()) b.next() else null
            }
        }
    }

    private fun materialize(drivers: Map<String, Live>, nativeRequested: Boolean,
                            checkActive: () -> Unit = {}): Map<String, DriverLaps> {
        val pool = SpeedTimestampPool(nativeRequested)
        return drivers.mapValues { (_, driver) ->
            checkActive()
            DriverLaps(driver.times.freeze(pool), driver.snaps.snapshot(),
                driver.crossings.freeze(pool), driver.lapTimes.freeze(pool), driver.lapCounts.toIntArray(), pitSpells = driver.pitIndex)
        }
    }

    /** Copy only the requested preview range, not the entire growing race prefix.
     * Mutable parser-owned storage never crosses the publication boundary. */
    private fun materializePreview(drivers: Map<String, Live>, from: Long, until: Long,
                                   nativeRequested: Boolean, checkActive: () -> Unit = {}): Map<String, DriverLaps> {
        val pool = SpeedTimestampPool(nativeRequested)
        val empty = TimingTimestamps.jvm(LongArray(0), 0)
        return drivers.mapNotNull { (number, driver) ->
            checkActive()
            val range = driver.times.window(from, until) ?: return@mapNotNull null
            var first = range.first
            if (driver.snaps[first].inPit) {
                while (first > 0 && driver.snaps[first - 1].inPit) {
                    if (first % 1024 == 0) checkActive()
                    first--
                }
                if (first > 0) first--
            }
            val end = range.last + 1
            val crossings = driver.crossings.window(from, until)
            val laps = driver.lapTimes.window(from, until)
            number to DriverLaps(driver.times.freeze(pool, first, end), driver.snaps.window(first, end),
                crossings?.let { driver.crossings.freeze(pool, (it.first - 8).coerceAtLeast(0), it.last + 1) } ?: empty,
                laps?.let { driver.lapTimes.freeze(pool, it.first, it.last + 1) } ?: empty,
                laps?.let { driver.lapCounts.subList(it.first, it.last + 1).toIntArray() } ?: IntArray(0),
                driver.snaps.firstOrNull()?.position)
        }.toMap()
    }

    /** Publish the playhead's prefix, then keep following it while the archive is loading. */
    internal fun previews(
        lines: Iterator<String>,
        streamStart: Long,
        targetUtc: () -> Long,
        checkActive: () -> Unit,
    ): Sequence<DriverTimingPreview> = previews(lines, streamStart, targetUtc, false, checkActive)

    internal fun previews(
        lines: Iterator<String>,
        streamStart: Long,
        targetUtc: () -> Long,
        nativeRequested: Boolean,
        checkActive: () -> Unit,
    ): Sequence<DriverTimingPreview> = previews(lines, streamStart, targetUtc, nativeRequested, checkActive, {})

    /** Completion is invoked only at ordered EOF. The parser no longer owns
     * or mutates the materialized history, so it can become the final index
     * without a second JSON pass when no supplemental topic is available. */
    internal fun previews(
        lines: Iterator<String>,
        streamStart: Long,
        targetUtc: () -> Long,
        nativeRequested: Boolean,
        checkActive: () -> Unit,
        onComplete: (build: () -> DriverTimingParse) -> Unit,
        windowBackMs: Long? = null,
    ): Sequence<DriverTimingPreview> = sequence {
        require(windowBackMs == null || windowBackMs in 1L..600_000L)
        val statusPolicy = RetirementStatusPolicy(nativeRequested)
        val drivers = mutableMapOf<String, Live>()
        val states = StateHistoryAccumulator(nativeRequested)
        val simpleDecoder = SimpleTowerDecoder(nativeRequested)
        var through = Long.MIN_VALUE
        var publishedThrough: Long? = null
        var publishedFrom = Long.MIN_VALUE
        while (lines.hasNext()) {
            checkActive()
            val line = lines.next()
            val prefix = streamPrefixLength(line)
            if (prefix >= line.length) continue
            val time = streamStart + streamOffsetMs(line, prefix)
            if (time < through) return@sequence  // Use the full ordered merge for a disordered archive.
            through = time
            val json = line.substring(prefix)
            if (!simpleDecoder.apply(json, time, drivers, states, statusPolicy)) {
                val rows = runCatching { JSONObject(json).optJSONObject("Lines") }.getOrNull() ?: continue
                states.accept(rows, time)
                rows.keys().forEach { number ->
                    val row = rows.optJSONObject(number) ?: return@forEach
                    val driver = drivers.getOrPut(number) { Live(nativeRequested) }
                    apply(driver, requireNotNull(replayFields(row)), time, statusPolicy)
                    driver.snap(time)
                }
            }
            val target = targetUtc()
            val last = publishedThrough
            // Never knowingly leave the current playback clock outside the published prefix.
            val needsPreview = last == null || target > last || target < publishedFrom ||
                last - target < TOWER_PREVIEW_LOOKAHEAD_MS && time - last >= TOWER_PREVIEW_LOOKAHEAD_MS
            if (time >= target && needsPreview && drivers.values.any { it.position != null }) {
                val from = windowBackMs?.let { target - it } ?: Long.MIN_VALUE
                val until = if (windowBackMs == null) time else minOf(time, target + 2 * TOWER_PREVIEW_LOOKAHEAD_MS)
                publishedThrough = until
                publishedFrom = from
                val history = if (windowBackMs == null) DriverTimingParse(materialize(drivers, nativeRequested, checkActive), states.finish())
                    else {
                        val rows = materializePreview(drivers, from, until, nativeRequested, checkActive)
                        val state = states.finishWindow(from, until)
                        // Pack completed, immutable preview windows on the
                        // parser thread as well as the eventual full archive.
                        // Live parser histories and exact unsupported values are unchanged.
                        if (nativeRequested) {
                            val pool = SpeedTimestampPool(true)
                            DriverTimingParse(rows.mapValues { it.value.compact(pool) },
                                StateParse(state.states.mapValues { it.value.compact(pool) }, state.crossings))
                        } else DriverTimingParse(rows, state)
                    }
                yield(DriverTimingPreview(until, history, from.takeIf { windowBackMs != null }))
            }
        }
        checkActive()
        onComplete { DriverTimingParse(materialize(drivers, nativeRequested, checkActive), states.finish()) }
    }

    fun parse(stream: String, streamStart: Long, timingF1: String = "",
              nativeRequested: Boolean = false): Map<String, DriverLaps> =
        parseWithEngine(stream, streamStart, timingF1, null, nativeRequested)

    internal fun parse(
        stream: String,
        streamStart: Long,
        timingF1: String,
        stateHistory: StateHistoryAccumulator?,
        checkpoint: ((String) -> Unit)? = null,
        checkActive: () -> Unit = {},
        onProgress: ((Long, () -> Map<String, DriverLaps>) -> Unit)? = null,
    ): Map<String, DriverLaps> = parseWithEngine(stream, streamStart, timingF1, stateHistory,
        false, checkpoint, checkActive, onProgress)

    internal fun parseWithEngine(
        stream: String,
        streamStart: Long,
        timingF1: String,
        stateHistory: StateHistoryAccumulator?,
        nativeRequested: Boolean,
        checkpoint: ((String) -> Unit)? = null,
        checkActive: () -> Unit = {},
        onProgress: ((Long, () -> Map<String, DriverLaps>) -> Unit)? = null,
    ): Map<String, DriverLaps> {
        checkpoint?.invoke("checking timestamp order primaryChars=${stream.length} supplementChars=${timingF1.length}")
        return parseArchiveLines(
            stream.lineSequence(), timingF1.lineSequence(), streamStart,
            timingStreamIsChronological(stream, checkActive) && timingStreamIsChronological(timingF1, checkActive),
            stateHistory, nativeRequested, checkpoint, checkActive, onProgress = onProgress,
        )
    }

    internal fun parseArchiveLines(
        primaryLines: Sequence<String>,
        supplementLines: Sequence<String>,
        streamStart: Long,
        chronological: Boolean,
        stateHistory: StateHistoryAccumulator?,
        nativeRequested: Boolean,
        checkpoint: ((String) -> Unit)? = null,
        checkActive: () -> Unit = {},
        progressWindow: ((Long) -> LongRange)? = null,
        onPrimaryCoverage: ((Boolean) -> Unit)? = null,
        onProgress: ((Long, () -> Map<String, DriverLaps>) -> Unit)? = null,
    ): Map<String, DriverLaps> {
        val statusPolicy = RetirementStatusPolicy(nativeRequested)
        val drivers = mutableMapOf<String, Live>()
        val simpleDecoder = SimpleTowerDecoder(nativeRequested)

        var records = 0
        var invalidJson = 0
        var missingLines = 0
        var primaryValid=0
        var primaryInvalid=0
        fun consume(event: TimedLine) {
            checkActive()
            records++
            if (records == 1 || records % 1024 == 0) {
                checkpoint?.invoke("merge records=$records invalidJson=$invalidJson missingLines=$missingLines drivers=${drivers.size}")
            }
            when (consumeRecord(event, drivers, simpleDecoder, stateHistory, statusPolicy)) {
                1 -> { invalidJson++; if(event.source==0)primaryInvalid++; return }
                2 -> { missingLines++; if(event.source==0)primaryInvalid++; return }
            }
            if(event.source==0)primaryValid++
            if (records == 1 || records % 128 == 0) onProgress?.invoke(event.time) {
                val window = progressWindow?.invoke(event.time)
                if (window == null) materialize(drivers, nativeRequested, checkActive)
                else materializePreview(drivers, window.first, window.last, nativeRequested, checkActive)
            }
        }

        if (chronological) {
            checkpoint?.invoke("merging chronological streams")
            // Merge the two sorted topics with one pending line per source. This avoids creating
            // and sorting a large in-memory Event list on Android TV for multi-megabyte archives.
            mergeOrdered(timedLines(primaryLines, 0, streamStart) { primaryInvalid++ },
                timedLines(supplementLines, 1, streamStart)).forEach(::consume)
        } else {
            checkpoint?.invoke("sorting out-of-order streams")
            // Preserve the previous defensive behaviour for malformed/out-of-order archives.
            val events = ArrayList<TimedLine>()
            fun checked(lines: Sequence<String>) = lines.mapIndexed { index, line ->
                if (index % 1024 == 0) checkActive()
                line
            }
            timedLines(checked(primaryLines), 0, streamStart){primaryInvalid++}
                .plus(timedLines(checked(supplementLines), 1, streamStart)).forEach { event ->
                    if (events.size % 1024 == 0) checkActive()
                    events.add(event)
                }
            checkActive()
            var comparisons = 0
            events.sortWith { a, b ->
                if (++comparisons % 4096 == 0) checkActive()
                val time = a.time.compareTo(b.time)
                if (time != 0) time else a.source.compareTo(b.source)
            }
            events.forEach(::consume)
        }

        checkActive()
        onPrimaryCoverage?.invoke(primaryValid>0&&primaryInvalid==0)
        checkpoint?.invoke("building history records=$records invalidJson=$invalidJson missingLines=$missingLines drivers=${drivers.size} nativeEnvelopeRecords=${simpleDecoder.accepted} nativeComplexRows=${simpleDecoder.nativeComplexRows} referenceComplexRows=${simpleDecoder.referenceComplexRows}")
        return materialize(drivers, nativeRequested, checkActive)
    }

    private data class GapDelta(val value: String?)

    private fun gapDelta(d: ReplayTimingFields, name: String): GapDelta? {
        if (!d.has(name)) return null
        if (d.isNull(name)) return GapDelta(null)
        val child = d.opt(name)
        if (child != null) {
            if (child.isArray || !child.has("Value")) return null
            if (child.isNull("Value")) return GapDelta(null)
            if (child.opt("Value") != null) return null
            return GapDelta(child.optString("Value").ifEmpty { null })
        }
        return GapDelta(d.optString(name).ifEmpty { null })
    }

    private fun apply(l: Live, d: ReplayTimingFields, t: Long, statusPolicy: RetirementStatusPolicy, source: Int = 0) {
        d.optString("Position").toIntOrNull()?.let { l.position = it }
        val rawCompleted = d.optInt("NumberOfLaps", -1).takeIf { it >= 0 }
        val previousLaps = l.laps
        val primary = source == 0
        val flags = (if (primary) 1 else 0) or (if (l.primaryLapAt == t) 2 else 0) or
            (if (l.primaryPitAt == t) 4 else 0) or (if (l.primaryStoppedAt == t) 8 else 0) or
            (if (l.primaryRetiredAt == t) 16 else 0)
        val nativeGate = if (l.nativeRequested)
            app.grandvisor.tiled.NativeHotPath.towerLifecycle(rawCompleted ?: -1, previousLaps ?: -1, flags) else -1
        val staleLap = if (nativeGate >= 0) nativeGate and 1 != 0
            else rawCompleted != null && previousLaps != null && rawCompleted < previousLaps
        val lapAllowed = if (nativeGate >= 0) nativeGate and 2 != 0 else primary || l.primaryLapAt != t
        if (primary && rawCompleted != null) l.primaryLapAt = t
        val completed = rawCompleted.takeIf { lapAllowed }
        val pitAllowed = if (nativeGate >= 0) nativeGate and 4 != 0 else !staleLap && (primary || l.primaryPitAt != t)
        val stoppedAllowed = if (nativeGate >= 0) nativeGate and 8 != 0 else !staleLap && (primary || l.primaryStoppedAt != t)
        val retiredAllowed = if (nativeGate >= 0) nativeGate and 16 != 0 else !staleLap && (primary || l.primaryRetiredAt != t)
        if (primary && (d.has("InPit") || d.has("PitOut"))) l.primaryPitAt = t
        if (primary && d.has("Stopped")) l.primaryStoppedAt = t
        if (primary && d.has("Retired")) l.primaryRetiredAt = t
        if (pitAllowed && d.has("InPit")) l.inPit = d.optBoolean("InPit")
        val pitExit = pitAllowed && d.optBoolean("PitOut")
        if (pitExit) l.inPit = false
        // Same-timestamp supplemental deltas may supply missing fields, never
        // contradict explicit primary lifecycle evidence for that timestamp.
        if (stoppedAllowed && d.has("Stopped")) l.stopped = d.optBoolean("Stopped")
        val asserted = retiredAllowed && d.optBoolean("Retired")
        if (asserted) l.retirementAssertedAt = t
        val fastest = gapDelta(d, "TimeDiffToFastest")
        val interval = gapDelta(d, "IntervalToPositionAhead")
        val directLeader = gapDelta(d, "GapToLeader") ?: fastest
        val directAhead = gapDelta(d, "TimeDiffToPositionAhead") ?: interval
        (interval ?: fastest)?.let { l.updateGap(it.value, t, source) }
        directLeader?.let { l.updateLeader(it.value, t, source) }
        directAhead?.let { l.updateAhead(it.value, t, source) }

        val crossing = if (nativeGate >= 0) nativeGate and 32 != 0
            else completed != null && previousLaps != null && completed > previousLaps
        if ((crossing || pitExit) && !d.optBoolean("Stopped") &&
            (primary || l.primaryStoppedAt != t)) l.stopped = false
        val sectors = d.opt("Sectors")
        if (asserted || l.retired) {
            val fresh = !staleLap && t > l.retirementAssertedAt
            val corrected = fresh && retiredAllowed && d.has("Retired") && !d.isNull("Retired") &&
                d.optString("Retired").equals("false", ignoreCase = true)
            var sectorProgress = false
            if (fresh && (corrected || l.retirementCorrectionPending) &&
                !crossing && previousLaps != null && !l.inPit && !l.stopped) {
                // A genuinely new S1/S2 split corroborates an explicit correction.
                // Repeated values, late S3 and unrelated gap changes are insufficient.
                forEachSector(sectors) { i, sector ->
                    val seconds = sector.optString("Value").toDoubleOrNull()
                    if (i < 2 && l.sectorValue[i].isEmpty() &&
                        ((seconds != null && seconds.isFinite() && seconds > 0) ||
                            hasFreshMiniProgress(l.sectorSegments[i], sector.opt("Segments"), l.nativeRequested)))
                        sectorProgress = true
                }
            }
            // Sparse non-events do not cross JNI, including every normal racing row.
            if (asserted || corrected || fresh && (crossing || pitExit || sectorProgress)) {
                var flags = 0
                if (l.retired) flags = flags or RetirementStatusPolicy.RETIRED
                if (l.retirementCorrectionPending) flags = flags or RetirementStatusPolicy.PENDING
                if (asserted) flags = flags or RetirementStatusPolicy.ASSERT
                if (corrected) flags = flags or RetirementStatusPolicy.CORRECT
                if (fresh) flags = flags or RetirementStatusPolicy.FRESH
                if (crossing || pitExit) flags = flags or RetirementStatusPolicy.LAP_OR_PIT
                if (sectorProgress) flags = flags or RetirementStatusPolicy.SECTOR
                val next = statusPolicy.decide(flags)
                l.retired = (next and RetirementStatusPolicy.RETIRED) != 0
                l.retirementCorrectionPending = (next and RetirementStatusPolicy.PENDING) != 0
            }
        }
        if (!staleLap) forEachSector(sectors) { i, sector ->
            // At the line, keep the finished lap intact while applying its final split.
            if (!crossing || sector.optString("Value").isNotEmpty() || i == 2 && !sector.has("Value")) {
                applySector(l, i, sector, t)
            }
        }
        latestObject(d.opt("Stats"))?.let { stats ->
            if (directLeader == null) gapDelta(stats, "TimeDiffToFastest")?.let { l.updateLeader(it.value, t, source) }
            // F1's field name has a lowercase "t" in "to".
            if (directAhead == null) gapDelta(stats, "TimeDifftoPositionAhead")?.let { l.updateAhead(it.value, t, source) }
        }
        latestObject(d.opt("BestLapTimes"))?.let { o ->
            if (o.has("Value")) l.bestLapValue = o.optString("Value")
            if (o.has("PersonalFastest")) l.bestLapFlags[0] = o.optBoolean("PersonalFastest")
            if (o.has("OverallFastest")) l.bestLapFlags[1] = o.optBoolean("OverallFastest")
            l.bestLap = l.bestLapValue.takeIf { it.isNotEmpty() }?.let { SectorCell(it, pace(l.bestLapFlags)) }
        }
        d.optJSONObject("LastLapTime")?.let { o ->
            if (o.has("Value")) l.lastLapValue = o.optString("Value")
            if (o.has("PersonalFastest")) l.lastLapFlags[0] = o.optBoolean("PersonalFastest")
            if (o.has("OverallFastest")) l.lastLapFlags[1] = o.optBoolean("OverallFastest")
            l.lastLap = l.lastLapValue.takeIf { it.isNotEmpty() }?.let { SectorCell(it, pace(l.lastLapFlags)) }
        }
        d.optJSONObject("BestLapTime")?.let { o ->
            if (o.has("Value")) l.bestLapValue = o.optString("Value")
            if (o.has("PersonalFastest")) l.bestLapFlags[0] = o.optBoolean("PersonalFastest")
            if (o.has("OverallFastest")) l.bestLapFlags[1] = o.optBoolean("OverallFastest")
            l.bestLap = l.bestLapValue.takeIf { it.isNotEmpty() }?.let { SectorCell(it, pace(l.bestLapFlags)) }
        }
        if (crossing) {
            l.crossings += t
            l.crossedAt = t
            l.sector.copyInto(l.lapSectors)
            l.sector.fill(null)
            l.sectorValue.fill("")
            l.sectorPrevious.fill("")
            l.sectorSegments.fill(emptyList())
            l.sectorFlags.forEach { it.fill(false) }
            // A batched update can also contain the beginning of the new lap.
            forEachSector(sectors) { i, sector ->
                if (i < 2 && sector.optString("Value").isEmpty()) applySector(l, i, sector, t)
            }
        }
        if (completed != null && !staleLap && l.lapCounts.lastOrNull() != completed) {
            l.laps = completed
            l.lapTimes += t
            l.lapCounts += completed
        }
    }

    private inline fun forEachSector(sectors: ReplayTimingFields?, apply: (Int, ReplayTimingFields) -> Unit) {
        if (sectors == null) return
        if (sectors.isArray) for (i in 0 until minOf(3, sectors.length())) {
            sectors.optJSONObject(i)?.let { apply(i, it) }
        } else for (i in 0..2) {
            sectors.optJSONObject(i.toString())?.let { apply(i, it) }
        }
    }

    private fun applySector(l: Live, i: Int, o: ReplayTimingFields, t: Long) {
        // The last split can arrive after the crossing, even after the new S1 has started.
        val crossed = l.crossedAt
        if (i == 2 && crossed != null && t - crossed in 0..LATE_SECTOR_MS) {
            val previous = l.lapSectors[i]
            val reported = o.optString("Value")
            val existing = previous?.segments.orEmpty()
            val segments = mergeSegments(existing, o.opt("Segments"), keepCleared = false, nativeRequested = l.nativeRequested)
            if (reported.isNotEmpty() || segments !== existing) {
                val pace = when {
                    o.optBoolean("OverallFastest") -> Pace.PURPLE
                    o.optBoolean("PersonalFastest") -> Pace.GREEN
                    reported.isEmpty() || !o.has("OverallFastest") && !o.has("PersonalFastest") ->
                        previous?.pace?.takeUnless { it == Pace.NONE } ?: if (reported.isEmpty()) Pace.NONE else Pace.YELLOW
                    else -> Pace.YELLOW
                }
                l.lapSectors[i] = SectorCell(reported.ifEmpty { previous?.time.orEmpty() }, pace, segments,
                    o.optString("PreviousValue").ifEmpty { previous?.previousTime.orEmpty() })
            }
            return
        }
        if (o.has("Value")) {
            val value = o.optString("Value")
            // An empty value also occurs in an in-progress split. Only a completed split
            // changing to empty clears fallback state when no explicit zero statuses arrive.
            if (value.isEmpty() && l.sectorValue[i].isNotEmpty()) {
                l.sectorFlags[i].fill(false)
                l.sectorSegments[i] = emptyList()
                l.sectorPrevious[i] = ""
            }
            l.sectorValue[i] = value
        }
        if (o.has("PreviousValue")) l.sectorPrevious[i] = o.optString("PreviousValue")
        if (o.has("PersonalFastest")) l.sectorFlags[i][0] = o.optBoolean("PersonalFastest")
        if (o.has("OverallFastest")) l.sectorFlags[i][1] = o.optBoolean("OverallFastest")
        val segments = mergeSegments(l.sectorSegments[i], o.opt("Segments"), nativeRequested = l.nativeRequested)
        l.sectorSegments[i] = segments
        l.sector[i] = if (l.sectorValue[i].isNotEmpty() || segments.isNotEmpty()) {
            SectorCell(l.sectorValue[i], if (l.sectorValue[i].isEmpty()) Pace.NONE else pace(l.sectorFlags[i]), segments, l.sectorPrevious[i])
        } else null
    }

    /** Only an explicit previously uncompleted slot becoming a measured
     * green/yellow/purple mini-sector beyond the last completed slot counts.
     * Unknown, pit, empty, recoloured or duplicate values are not proof. */
    private class MiniScratch {
        val old = IntArray(MAX_MINI_SECTORS)
        val updates = IntArray(MAX_MINI_SECTORS)
        val output = IntArray(MAX_MINI_SECTORS)
        fun apply(previous: List<Int>, raw: ReplayTimingFields?, keepCleared: Boolean): Int {
            if (previous.size > MAX_MINI_SECTORS) return -1
            updates.fill(-1)
            fun add(index: Int, segment: ReplayTimingFields?): Boolean {
                if (index !in updates.indices) return true
                val status = segment?.optInt("Status", -1) ?: return true
                if (status !in 0..4096) return true
                // Noncanonical numeric aliases preserve the exact ordered
                // JVM path rather than flattening two conflicting updates.
                if (updates[index] != -1) return false
                updates[index] = status
                return true
            }
            if (raw == null) return -1
            if (raw.isArray) for (i in 0 until minOf(raw.length(), MAX_MINI_SECTORS)) {
                if (!add(i, raw.optJSONObject(i))) return -1
            } else for (key in raw.keys()) {
                val i = key.toIntOrNull() ?: continue
                if (!add(i, raw.optJSONObject(key))) return -1
            }
            for (i in previous.indices) old[i] = previous[i]
            return app.grandvisor.tiled.NativeHotPath.miniSectorDelta(old, previous.size, updates, keepCleared, output)
        }
    }
    private val miniScratch = ThreadLocal.withInitial { MiniScratch() }
    /** Retain one exact primitive array, not up to 64 separately boxed status values. */
    private class MiniValues(private val values: IntArray) : AbstractList<Int>(), java.util.RandomAccess {
        override val size: Int get() = values.size
        override fun get(index: Int): Int = values[index]
    }

    private fun hasFreshMiniProgress(previous: List<Int>, raw: ReplayTimingFields?, nativeRequested: Boolean): Boolean {
        if (previous.isEmpty()) return false
        if (nativeRequested) {
            val result = miniScratch.get()!!.apply(previous, raw, true)
            if (result >= 0) return result and 512 != 0
        }
        fun completed(status: Int) = status == 2048 || status == 2049 || status == 2051
        val last = previous.indexOfLast(::completed)
        if (last < 0) return false
        fun fresh(index: Int, value: ReplayTimingFields?): Boolean =
            index in (last + 1) until previous.size && previous[index] == 0 &&
                completed(value?.optInt("Status", -1) ?: -1)
        if (raw == null) return false
        return if (raw.isArray) (0 until minOf(raw.length(), MAX_MINI_SECTORS)).any { fresh(it, raw.optJSONObject(it)) }
        else raw.keys().asSequence().any { key ->
            key.toIntOrNull()?.let { fresh(it, raw.optJSONObject(key)) } == true
        }
    }

    private fun mergeSegments(previous: List<Int>, raw: ReplayTimingFields?, keepCleared: Boolean = true,
                              nativeRequested: Boolean = false): List<Int> {
        if (raw == null) return previous
        if (nativeRequested) {
            val scratch = miniScratch.get()!!
            val result = scratch.apply(previous, raw, keepCleared)
            if (result >= 0) {
                if (result and 256 == 0) return previous
                return MiniValues(scratch.output.copyOf(result and 127))
            }
        }
        var changed: MutableList<Int>? = null
        fun set(index: Int, segment: ReplayTimingFields?) {
            if (index !in 0 until MAX_MINI_SECTORS) return
            val status = segment?.optInt("Status", -1) ?: return
            if (status !in 0..4096 || status == 0 && !keepCleared) return
            if ((changed ?: previous).getOrNull(index) == status) return
            val next = changed ?: previous.toMutableList().also { changed = it }
            repeat((index + 1 - next.size).coerceAtLeast(0)) { next.add(0) }
            next[index] = status
        }
        if (raw.isArray) for (i in 0 until minOf(raw.length(), MAX_MINI_SECTORS)) set(i, raw.optJSONObject(i))
        else raw.keys().forEach { key ->
            key.toIntOrNull()?.let { set(it, raw.optJSONObject(key)) }
        }
        return changed ?: previous
    }

    /** Latest qualifying-part entry in F1's keyed-object or array delta shapes. */
    private fun latestObject(value: ReplayTimingFields?): ReplayTimingFields? {
        if (value == null) return null
        return if (value.isArray) (value.length() - 1 downTo 0).firstNotNullOfOrNull { value.optJSONObject(it) }
        else value.keys().asSequence()
            .mapNotNull { key -> key.toIntOrNull()?.let { it to value.optJSONObject(key) } }
            .filter { it.second != null }
            .maxByOrNull { it.first }?.second
    }

    private fun pace(flags: BooleanArray) = when {
        flags[1] -> Pace.PURPLE
        flags[0] -> Pace.GREEN
        else -> Pace.YELLOW
    }

    private fun offsetMs(line: String): Long = streamOffsetMs(line)
}

/** A tyre: its compound (SOFT, MEDIUM, HARD, INTERMEDIATE, WET) and laps done on it. */
class Tyre(val compound: String, val laps: Int)

/** One driver's tyres through the session. */
class TyreLog internal constructor(internal val timeline: TimingTimestamps, private val tyres: List<Tyre>) {
    constructor(times: LongArray, tyres: List<Tyre>) : this(TimingTimestamps.jvm(times, times.size), tyres)
    internal val times: LongArray get() = timeline.legacyArray()
    internal fun compact(pool: SpeedTimestampPool) = TyreLog(timeline.compact(pool), tyres)
    fun at(utcMs: Long): Tyre? = atSnapshot(timeline.floorIndex(utcMs))
    internal fun atSnapshot(index: Int): Tyre? = tyres.getOrNull(index)
}

/**
 * Reads F1's TimingAppData stream: per driver, a list of stints (as a list in the first line,
 * then index-keyed updates). The current tyre is the last stint's compound and its lap count.
 */
object TyreParser {

    fun parse(stream: String, streamStart: Long, checkActive: () -> Unit = {}): Map<String, TyreLog> {
        val stints = mutableMapOf<String, MutableMap<Int, Pair<String, Int>>>()
        val times = mutableMapOf<String, MutableList<Long>>()
        val tyres = mutableMapOf<String, MutableList<Tyre>>()
        // Sort deltas before carrying partial stint fields forward. Sorting
        // the resulting samples instead can carry future laps into the past.
        val rows = stream.lineSequence().filter { it.length > streamPrefixLength(it) }
        val ordered = if (timingStreamIsChronological(stream, checkActive)) rows else
            rows.onEach { checkActive() }.sortedBy { offsetMs(it) }
        ordered.forEachIndexed { lineIndex, line ->
            if (lineIndex % 1024 == 0) checkActive()
            val lines = runCatching { org.json.JSONObject(line.substring(streamPrefixLength(line))).optJSONObject("Lines") }.getOrNull() ?: return@forEachIndexed
            val t = streamStart + offsetMs(line)
            lines.keys().forEach { number ->
                val d = lines.optJSONObject(number) ?: return@forEach
                val list = stints.getOrPut(number) { mutableMapOf() }
                val entries: List<Pair<Int, org.json.JSONObject>> = when (val s = d.opt("Stints")) {
                    is org.json.JSONArray -> (0 until s.length()).mapNotNull { i ->
                        if (i % 1024 == 0) checkActive()
                        s.optJSONObject(i)?.let { i to it }
                    }
                    is org.json.JSONObject -> s.keys().asSequence().mapIndexedNotNull { index, k ->
                        if (index % 1024 == 0) checkActive()
                        k.toIntOrNull()?.let { i -> s.optJSONObject(k)?.let { i to it } }
                    }.toList()
                    else -> return@forEach
                }
                entries.forEach { (i, o) ->
                    val (compound, laps) = list[i] ?: ("" to 0)
                    list[i] = o.optString("Compound").ifEmpty { compound } to (if (o.has("TotalLaps")) o.optInt("TotalLaps") else laps)
                }
                val current = list.maxByOrNull { it.key }?.value ?: return@forEach
                if (current.first.isEmpty()) return@forEach
                times.getOrPut(number) { mutableListOf() } += t
                tyres.getOrPut(number) { mutableListOf() } += Tyre(current.first, current.second)
            }
        }
        return times.mapValues { (n, ts) -> TyreLog(ts.toLongArray(), tyres.getValue(n)) }
    }

    private fun offsetMs(line: String): Long = streamOffsetMs(line)
}
