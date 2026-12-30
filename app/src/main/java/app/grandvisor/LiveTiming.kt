package app.grandvisor

import android.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.Base64
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Which archived session a replay belongs to, from F1 TV's video metadata. */
data class SessionRef(
    val year: Int,
    val meetingKey: Int?,
    val sessionKey: Int?,
    val circuitKey: Int?,
    val meetingName: String,
    val title: String,
    /** F1 catalog's scheduled session start, used when a TV stream exposes no program clock. */
    val sessionStartUtcMs: Long? = null,
)

internal class TimingArchiveHttpException(val status: Int, val topic: String) :
    IOException("HTTP $status for $topic")

internal class TimingSessionMappingException(val ambiguous: Boolean, val awaitingClock: Boolean = false) :
    IOException(if (ambiguous) "Ambiguous timing session" else "Timing session not found")

internal class TimingArchiveFormatException(message: String, val topic: TimingArchiveTopic? = null) : IOException(message)
internal class TimingArchiveEmptyException(val topic: TimingArchiveTopic) : IOException("Empty timing topic: $topic")

internal enum class TimingArchiveTopic {
    POSITIONS, TOWER;

    // Called only after both parsers and independently usable indexes have
    // had a chance to supply the panel. An empty response is not a bad row.
    fun unindexed(hasRecords: Boolean): IOException =
        if (hasRecords) TimingArchiveFormatException("No indexable timing records: $this", this)
        else TimingArchiveEmptyException(this)
}

/** Prefer the video's exact clock, but never lose the catalog's session-start fallback. */
internal fun archiveLookupTime(watchedUtc: Long?, sessionStartUtcMs: Long?): Long? =
    watchedUtc ?: sessionStartUtcMs

internal data class ReplayPlayhead(
    val positionMs: Long,
    val videoUtcMs: Long?,
    val offsetMs: Long,
    val cachedVideoClock: Boolean = false,
    val previewGeneration: Long = 0L,
) {
    fun utcAt(archiveStart: Long): Long = (videoUtcMs ?: archiveStart + positionMs) + offsetMs
}

/** Keeps a streaming preview centered when the manifest clock corrects a replay estimate. */
internal class ReplayPositionWindow(initialTargetMs: Long) {
    var targetMs = initialTargetMs.coerceAtLeast(0L)
        private set
    val firstMs get() = (targetMs - 90_000L).coerceAtLeast(0L)
    val lastMs get() = targetMs + 120_000L

    fun retarget(currentMs: Long): Boolean {
        val next = currentMs.coerceAtLeast(0L)
        if (abs(next - targetMs) < 30_000L) return false
        targetMs = next
        return true
    }
}

enum class LapState { UNKNOWN, PIT, OUT_LAP, PUSH, COOL_DOWN, KNOCKED_OUT }

class DriverInfo(
    val number: String,
    val tla: String,
    val color: Int,
    val firstName: String = "",
    val lastName: String = "",
    val team: String = "",
)

/** A team radio recording: when it was published, whose it is, and its file under the session. */
class RadioClip(val utc: Long, val number: String, val path: String)

/** A numbered corner, in archive coordinates. */
class Corner(val number: Int, val x: Float, val y: Float)

/** A circuit from MultiViewer: its outline, numbered corners, and where each marshal sector starts. */
class Circuit(val outline: FloatArray, val corners: List<Corner>, val sectors: List<Corner>)

/** A yellow (level 1), double yellow (2) or clear (0) in one marshal sector. Sector 0 is "track clear". */
class SectorFlag(val utc: Long, val sector: Int, val level: Int)

/** What the whole track is under, with the words the map shows for it. */
enum class TrackCondition(val label: String?) {
    CLEAR(null), SAFETY_CAR("Safety car"), SAFETY_CAR_ENDING("Safety car in this lap"),
    VSC("Virtual safety car"), VSC_ENDING("VSC ending"), RED("Red flag");

    /** About to go green: the yellow pulses until it does. */
    val ending get() = this == SAFETY_CAR_ENDING || this == VSC_ENDING
    val safetyCar get() = this == SAFETY_CAR || this == SAFETY_CAR_ENDING
}

/** A time race control has announced ("Q3 WILL RESUME AT 17:04"): what, and when (UTC ms). */
class Resumption(val announcedUtc: Long, val atUtc: Long, val what: String)

/**
 * The flags at one moment: the whole track's condition, the yellow sectors (number to level),
 * and the next announced restart, if one is coming.
 */
class FlagPicture(val track: TrackCondition, val yellow: Map<Int, Int>, val resumption: Resumption? = null) {
    /** The line at the foot of the map: "Red flag · Q3 resumes in 4:12", "Safety car", or null. */
    fun caption(t: Long): String? = listOfNotNull(
        track.label,
        resumption?.let { "${it.what} in ${countdown(it.atUtc - t)}" },
    ).joinToString(" · ").ifEmpty { null }

    private fun countdown(ms: Long): String {
        val s = (ms + 999) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
}

/**
 * Race control's flags through a session: sector yellows from its messages, the whole track's
 * condition from F1's track status (4 safety car, 5 red, 6 VSC, 7 VSC ending), when the safety
 * car was called in, and announced restart times. All oldest first.
 */
class TrackFlags(
    val sectors: List<SectorFlag>,
    val status: List<Pair<Long, Int>>,
    val safetyCarIn: List<Long> = emptyList(),
    val resumptions: List<Resumption> = emptyList(),
    /** Red flags from race control, start to green (UTC ms): track status doesn't always mark them. */
    val redFlags: List<Pair<Long, Long>> = emptyList(),
) {
    // Compact immutable flag history, shared by map/tower owners. Created
    // only when Rust is requested; no copying of per-car race histories.
    private val nativeHistory: java.nio.ByteBuffer? by lazy {
        val lengths = longArrayOf(status.size * 2L, sectors.size * 3L, safetyCarIn.size.toLong(),
            redFlags.size * 2L, resumptions.size * 2L)
        if (lengths.any { it > 8192L }) null else try {
            val buffer = java.nio.ByteBuffer.allocateDirect(((5 + lengths.sum()) * 8).toInt())
                .order(java.nio.ByteOrder.nativeOrder())
            lengths.forEach { buffer.putLong(it) }
            status.forEach { (utc, code) -> buffer.putLong(utc).putLong(code.toLong()) }
            sectors.forEach { buffer.putLong(it.utc).putLong(it.sector.toLong()).putLong(it.level.toLong()) }
            safetyCarIn.forEach { buffer.putLong(it) }
            redFlags.forEach { (from, to) -> buffer.putLong(from).putLong(to) }
            resumptions.forEach { buffer.putLong(it.announcedUtc).putLong(it.atUtc) }
            buffer.asReadOnlyBuffer()
        } catch (_: OutOfMemoryError) { null }
    }
    // One bounded output buffer, guarded because local tower and map may
    // sample on different threads. No mutable result leaves the lock.
    private val nativeResult by lazy { LongArray(67) }
    private var nativeFailed = false
    private var nativeReported = false
    private var lastNativePicture: FlagPicture? = null
    @Synchronized private fun nativeAt(t: Long): FlagPicture? {
        if (nativeFailed) return null
        val history = nativeHistory
        if (history == null || !app.grandvisor.tiled.NativeHotPath.flags(history, t, nativeResult)) {
            nativeFailed = true
            android.util.Log.i("PitwallNativeHotPath", "FLAG_ENGINE requested=RUST actual=JVM reason=NATIVE_FLAG_LIMIT_OR_UNAVAILABLE")
            return null
        }
        if (!nativeReported) {
            nativeReported = true
            android.util.Log.i("PitwallNativeHotPath", "FLAG_ENGINE requested=RUST actual=RUST reason=FLAGS_SAMPLED")
        }
        val track = when (nativeResult[0].toInt()) {
            4 -> TrackCondition.SAFETY_CAR
            5 -> TrackCondition.RED
            6 -> TrackCondition.VSC
            7 -> TrackCondition.VSC_ENDING
            8 -> TrackCondition.SAFETY_CAR_ENDING
            else -> TrackCondition.CLEAR
        }
        val resume = resumptions.getOrNull(nativeResult[1].toInt())
        val previous = lastNativePicture
        var count = 0
        var same = previous != null && previous.track == track && previous.resumption === resume
        for (id in 1..64) {
            val level = nativeResult[id + 2].toInt()
            if (level != 0) {
                count++
                if (previous?.yellow?.get(id) != level) same = false
            }
        }
        if (same && previous!!.yellow.size == count) return previous
        val yellow = HashMap<Int, Int>(count)
        for (id in 1..64) {
            val level = nativeResult[id + 2].toInt()
            if (level != 0) yellow[id] = level
        }
        return FlagPicture(track, yellow, resume).also { lastNativePicture = it }
    }

    // Cache only exact event intervals. Keep the JVM reference and requested
    // native path distinct even when consumers share this session concurrently.
    private val boundaries: LongArray? by lazy {
        val size = sectors.size.toLong() + status.size + safetyCarIn.size +
            2L * redFlags.size + 3L * resumptions.size
        if (size > 65_536L) null else LongArray(size.toInt()).also { result ->
            var i = 0
            for (e in sectors) result[i++] = e.utc
            for (e in status) result[i++] = e.first
            for (utc in safetyCarIn) result[i++] = utc
            for ((start, end) in redFlags) { result[i++] = start; result[i++] = end }
            for (e in resumptions) {
                result[i++] = e.announcedUtc
                result[i++] = e.atUtc
                result[i++] = if (e.announcedUtc > Long.MAX_VALUE - 3_600_000L) Long.MAX_VALUE
                    else e.announcedUtc + 3_600_000L
            }
            result.sort()
        }
    }
    private class Window(var index: Int = -2, var picture: FlagPicture? = null)
    private val nativeWindow = Window()
    private val jvmWindow = Window()

    fun at(t: Long, nativeRequested: Boolean = false): FlagPicture {
        val times = boundaries ?: return pictureAt(t, nativeRequested)
        val window = if (nativeRequested) nativeWindow else jvmWindow
        synchronized(window) {
            val i = window.index
            if (i >= -1 && (i == -1 || times[i] <= t) && (i + 1 >= times.size || t < times[i + 1]))
                return checkNotNull(window.picture)
            window.index = times.floorIndex(t)
            return pictureAt(t, nativeRequested).also { window.picture = it }
        }
    }

    private fun pictureAt(t: Long, nativeRequested: Boolean): FlagPicture {
        if (nativeRequested) nativeAt(t)?.let { return it }
        var code = 1
        var since = 0L
        for ((utc, c) in status) {
            if (utc > t) break
            if (c != code) since = utc
            code = c
        }
        val track = if (redFlags.any { (from, to) -> t in from until to }) TrackCondition.RED else when (code) {
            // "Safety car in this lap" during this safety car period: it's coming in.
            4 -> if (safetyCarIn.any { it in since..t }) TrackCondition.SAFETY_CAR_ENDING else TrackCondition.SAFETY_CAR
            5 -> TrackCondition.RED
            6 -> TrackCondition.VSC
            7 -> TrackCondition.VSC_ENDING
            else -> TrackCondition.CLEAR
        }
        val yellow = HashMap<Int, Int>()
        for (f in sectors) {
            if (f.utc > t) break
            when {
                f.sector == 0 -> yellow.clear()
                f.level == 0 -> yellow.remove(f.sector)
                else -> yellow[f.sector] = f.level
            }
        }
        // The latest announcement still ahead; announced within the hour, so a stale one never lingers.
        val resumption = resumptions.lastOrNull { it.announcedUtc <= t && t < it.atUtc && t - it.announcedUtc < 3_600_000 }
        return FlagPicture(track, yellow, resumption)
    }

    companion object {
        val NONE = TrackFlags(emptyList(), emptyList())
    }
}

/**
 * The circuit as a closed loop, with distance along it. [progress] turns a car's position into
 * how far round the lap it is (0..1), measured from the loop's first point.
 */
class TrackGeometry(val outline: FloatArray) {
    private val n = outline.size / 2
    private val along by lazy { FloatArray(n).also{values->for(i in 1 until n)values[i]=values[i-1]+dist(i-1,i)} }
    // Exact nearest-point queries now use a retained balanced spatial index.
    // The result is identical to the prior linear scan, including vertex ties.
    // Do not allocate the JVM fallback index merely because a Rust-owned
    // session published new geometry. Other consumers still get the exact
    // retained reference index lazily when they actually request it.
    private val vertexIndex by lazy { OverlayVertexIndex(outline) }
    // Replay producers prepare the native structural owner on their existing
    // worker before publication; a Compose render thread then only borrows it.
    @Volatile private var preparedNativeCircuit:app.grandvisor.tiled.NativeHotPath.CircuitGeometry?=null
    @Volatile private var nativePreparationAttempted=false
    internal fun retainedNativeCircuit()=preparedNativeCircuit
    internal fun prepareNativeCircuit(){
        if(!nativePreparationAttempted&&outline.size>=8){
            nativePreparationAttempted=true
            preparedNativeCircuit=NativeCircuitOwners.acquire(this)
        }
    }
    val length: Float by lazy { if(n>1)along[n-1]+dist(n-1,0) else 0f }

    /**
     * True when the lap runs counter-clockwise as the track map draws it. The map keeps the
     * archive's y-up orientation (rotation only), so the sign of the outline's area decides.
     */
    val counterClockwise: Boolean

    init {
        var area = 0.0
        for (i in 0 until n) {
            val j = (i + 1) % n
            area += outline[i * 2].toDouble() * outline[j * 2 + 1] - outline[j * 2].toDouble() * outline[i * 2 + 1]
        }
        counterClockwise = area > 0
    }

    private fun dist(a: Int, b: Int) =
        hypot(outline[a * 2] - outline[b * 2], outline[a * 2 + 1] - outline[b * 2 + 1])

    fun nearestIndex(x: Float, y: Float): Int = vertexIndex.nearest(x, y)

    /**
     * The point [f] of the way round the lap (0..1 from the loop's first point) and the unit
     * direction of travel there, as x, y, dx, dy.
     */
    fun pointAt(f: Float): FloatArray {
        if (n < 2 || length == 0f) return floatArrayOf(0f, 0f, 1f, 0f)
        val target = f.mod(1f) * length
        // First segment whose ending distance >= target, including exact vertex
        // boundaries. Preserve the old normal/direction at corners.
        var low = 1
        var high = n
        while (low < high) {
            val mid = (low + high) ushr 1
            val end = if (mid == n) length else along[mid]
            if (end < target) low = mid + 1 else high = mid
        }
        val i = (low - 1).coerceIn(0, n - 1)
        val j = (i + 1) % n
        val end = if (j == 0) length else along[j]
        val span = end - along[i]
        val k = if (span == 0f) 0f else ((target - along[i]) / span).coerceIn(0f, 1f)
        val ax = outline[i * 2]; val ay = outline[i * 2 + 1]
        val bx = outline[j * 2]; val by = outline[j * 2 + 1]
        val len = hypot(bx - ax, by - ay).coerceAtLeast(0.001f)
        return floatArrayOf(ax + (bx - ax) * k, ay + (by - ay) * k, (bx - ax) / len, (by - ay) / len)
    }

    /** Projected onto the nearest segment, so the value moves smoothly between outline points. */
    fun progress(x: Float, y: Float): Float {
        if (n < 2 || length == 0f) return 0f
        if (!x.isFinite() || !y.isFinite()) return 0f
        var best = 0f
        var bestD = Float.MAX_VALUE
        // The nearest vertex can belong to a different bend. Test every
        // eligible edge in lap order, resolving exact ties to the first.
        for (j in 0 until n) {
            val k = if (j+1 == n) 0 else j+1
            val ax = outline[j * 2]; val ay = outline[j * 2 + 1]
            val bx = outline[k * 2]; val by = outline[k * 2 + 1]
            val dx = x - x.coerceIn(minOf(ax,bx),maxOf(ax,bx))
            val dy = y - y.coerceIn(minOf(ay,by),maxOf(ay,by))
            if (dx*dx + dy*dy >= bestD) continue
            val vx = bx - ax; val vy = by - ay
            val len2 = vx * vx + vy * vy
            val t = if (len2 == 0f) 0f else (((x - ax) * vx + (y - ay) * vy) / len2).coerceIn(0f, 1f)
            val px = ax + vx * t; val py = ay + vy * t
            val d = (px - x) * (px - x) + (py - y) * (py - y)
            if (d < bestD) {
                bestD = d
                val start = along[j]
                if (d == 0f && j == 0 && t == 0f) return 0f
                best = if (k == 0) start + hypot(vx,vy) * t else start + (along[k] - start) * t
            }
        }
        return (best / length).mod(1f)
    }
}

/** One car's positions over the session, in archive coordinates (1/10 m). */
class DriverTrack internal constructor(
    internal val timeline: TimingTimestamps,
    internal val coordinates: TimingCoordinates,
    internal val n: Int,
) {
    internal constructor(timeline: TimingTimestamps, x: FloatArray, y: FloatArray, n: Int) :
        this(timeline, TimingCoordinates.jvm(x, y, n), n)
    constructor(t: LongArray, x: FloatArray, y: FloatArray, n: Int) :
        this(TimingTimestamps.jvm(t, n), TimingCoordinates.jvm(x, y, n), n)
    internal val t: LongArray get() = timeline.legacyArray()
    internal val x: FloatArray get() = coordinates.legacyX()
    internal val y: FloatArray get() = coordinates.legacyY()
    internal fun xAt(index: Int) = coordinates.xAt(index)
    internal fun yAt(index: Int) = coordinates.yAt(index)
    val startMs get() = if (n > 0) timeline[0] else 0L
    val endMs get() = if (n > 0) timeline[n - 1] else 0L

    /** Shared exact interval lookup; readiness checks never allocate marker coordinates. */
    private fun validBracketStart(utcMs: Long): Int {
        if (n == 0 || utcMs < timeline[0] || utcMs > timeline[n - 1]) return -1
        var lo = 0
        var hi = n - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (timeline[mid] <= utcMs) lo = mid else hi = mid
        }
        return if (timeline[hi] - timeline[lo] > MAX_GAP_MS) -1 else lo
    }

    /** True exactly when at(time) can render a marker, without allocating a Pair. */
    fun hasPositionAt(utcMs: Long): Boolean = validBracketStart(utcMs) >= 0

    /** Position at [utcMs], interpolated between samples. Null outside the data or across gaps. */
    fun at(utcMs: Long): Pair<Float, Float>? {
        val lo = validBracketStart(utcMs)
        if (lo < 0) return null
        val hi = if (lo + 1 < n) lo + 1 else lo
        val span = timeline[hi] - timeline[lo]
        val f = if (span == 0L) 0f else (utcMs - timeline[lo]).toFloat() / span
        return Pair(xAt(lo) + (xAt(hi) - xAt(lo)) * f, yAt(lo) + (yAt(hi) - yAt(lo)) * f)
    }

    /** As [at], but a car not heard from yet waits where it was first seen. For showing on the map. */
    fun atOrFirst(utcMs: Long): Pair<Float, Float>? =
        if (n > 0 && utcMs < timeline[0]) Pair(xAt(0), yAt(0)) else at(utcMs)

    companion object {
        private const val MAX_GAP_MS = 5_000L
    }
}

/** A driver's lap states as they changed through the session. */
class StateLog internal constructor(internal val timeline: TimingTimestamps, internal val s: Array<LapState>) {
    constructor(t: LongArray, s: Array<LapState>) : this(TimingTimestamps.jvm(t, t.size), s)
    internal val t: LongArray get() = timeline.legacyArray()
    fun at(utcMs: Long): LapState = s.getOrNull(timeline.floorIndex(utcMs)) ?: LapState.UNKNOWN
    internal fun shiftedBy(offsetMs: Long) = StateLog(timeline.shiftedBy(offsetMs), s)
    internal fun compact(pool: SpeedTimestampPool) = StateLog(timeline.compact(pool), s)
}

/** A car's speed and gear through a session, from F1 CarData (speed in km/h). */
class SpeedLog internal constructor(
    internal val speedTimeline: TimingTimestamps,
    internal val speedValues: TimingTelemetry,
    private val n: Int,
    internal val gearValues: TimingTelemetry,
    private val separateGearTimeline: TimingTimestamps? = null,
    private val gearCount: Int = gearValues.count,
) {
    constructor(t: LongArray, v: ShortArray, n: Int, gears: ShortArray = ShortArray(0),
                gearTimes: LongArray? = null, gearCount: Int = gears.size) :
        this(TimingTimestamps.jvm(t, n), TimingTelemetry.jvm(v, n), n,
            TimingTelemetry.jvm(gears, gears.size),
            gearTimes?.let { TimingTimestamps.jvm(it, gearCount) }, gearCount)

    internal val gearTimeline: TimingTimestamps get() = separateGearTimeline ?: speedTimeline
    private fun indexAt(utcMs: Long, times: TimingTimestamps, count: Int): Int {
        if (count == 0 || utcMs < times[0]) return -1
        var lo = 0
        var hi = count
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (times[mid] <= utcMs) lo = mid else hi = mid
        }
        return if (utcMs - times[lo] > STALE_MS) -1 else lo
    }

    internal val speedTimes: LongArray get() = speedTimeline.legacyArray()
    internal val speedCount: Int get() = n
    internal val gearTimeSeries: LongArray get() = gearTimeline.legacyArray()
    internal val validGearCount: Int get() = if (separateGearTimeline == null) minOf(n, gearValues.count) else gearCount
    internal fun kmhAtSnapshot(index: Int, now: Long): Int? =
        if (index !in 0 until n || now - speedTimeline[index] > STALE_MS) null else speedValues[index]
    internal fun gearAtSnapshot(index: Int, now: Long): Int? =
        if (index !in 0 until validGearCount || now - gearTimeline[index] > STALE_MS ||
            gearValues[index] < 0) null else gearValues[index]

    /** The latest speed at [utcMs], null before the first reading or when it goes stale. */
    fun kmhAt(utcMs: Long): Int? = kmhAtSnapshot(indexAt(utcMs, speedTimeline, n), utcMs)

    /** F1 car-data channel 3: 0 is neutral, 1–8 are gears. */
    fun gearAt(utcMs: Long): Int? {
        val index = indexAt(utcMs, gearTimeline, validGearCount)
        return if (index < 0 || gearValues[index] < 0) null else gearValues[index]
    }

    internal fun nativeSpeedAndGearValidThrough(speedIndex:Int, gearIndex:Int, now:Long):Long {
        fun expiry(index:Int,timeline:TimingTimestamps,count:Int):Long {
            if(index !in 0 until count) return Long.MAX_VALUE
            val timestamp=timeline[index]
            val end=if(timestamp>Long.MAX_VALUE-STALE_MS)Long.MAX_VALUE else timestamp+STALE_MS
            return if(end>=now)end else Long.MAX_VALUE
        }
        return minOf(expiry(speedIndex,speedTimeline,n),expiry(gearIndex,gearTimeline,validGearCount))
    }

    private companion object {
        const val STALE_MS = 5_000L
    }
}

class SpeedBuilder(nativeRolling:Boolean=false) {
    private var rolling=if(nativeRolling)RollingLiveTelemetry()else null
    internal fun forceJvm(){
        val owner=rolling?:return
        size=owner.speedCount;gearSize=owner.gearCount
        t=LongArray(maxOf(4096,size));v=ShortArray(t.size)
        gearTimes=LongArray(maxOf(4096,gearSize));gears=ShortArray(gearTimes.size)
        owner.copyTo(t,v,gearTimes,gears)
        rolling=null
    }
    private var t = LongArray(if(nativeRolling)0 else 4096)
    private var v = ShortArray(if(nativeRolling)0 else 4096)
    private var gearTimes = LongArray(if(nativeRolling)0 else 4096)
    private var gears = ShortArray(if(nativeRolling)0 else 4096)
    private var size = 0
    private var gearSize = 0

    fun add(time: Long, kmh: Int?, gear: Int? = null) {
        rolling?.let{
            if(it.append(time,kmh,gear)){size=it.speedCount;gearSize=it.gearCount;return}
            // An already appended channel is skipped by the exact increasing
            // timestamp rule when replaying this one record on JVM fallback.
            forceJvm()
        }
        if (kmh != null && (size == 0 || time > t[size - 1])) {
            if (size == t.size) {
                t = t.copyOf(size * 2)
                v = v.copyOf(size * 2)
            }
            t[size] = time
            v[size++] = kmh.toShort()
        }
        if (gear != null && (gearSize == 0 || time > gearTimes[gearSize - 1])) {
            if (gearSize == gearTimes.size) {
                gearTimes = gearTimes.copyOf(gearSize * 2)
                gears = gears.copyOf(gearSize * 2)
            }
            gearTimes[gearSize] = time
            gears[gearSize++] = gear.toShort()
        }
    }

    // Live publishes every two seconds while appending samples. Retain the
    // original bounded prefix view instead of hashing/copying the growing
    // histories at every refresh. Append never changes a published prefix.
    fun build(nativeAllowed:Boolean=true):SpeedLog{
        if(!nativeAllowed)forceJvm()
        rolling?.let{
            it.snapshot()?.let{return it}
            forceJvm()
        }
        return SpeedLog(t,v,size,gears,gearTimes,gearSize)
    }

    // Completed archive publication alone compacts and interns histories.
    internal fun build(pool: SpeedTimestampPool): SpeedLog {
        forceJvm()
        val speedTime = pool.freezeTimeline(t, size)
        val gearTime = pool.freezeTimeline(gearTimes, gearSize)
        return SpeedLog(speedTime, pool.freezeTelemetry(v, size, 9), size,
            pool.freezeTelemetry(gears, gearSize, 4),
            if (gearTime === speedTime) null else gearTime, gearSize)
    }

    internal fun retireArchiveBacking() {
        rolling=null
        t = LongArray(0); v = ShortArray(0)
        gearTimes = LongArray(0); gears = ShortArray(0)
        size = 0; gearSize = 0
    }
}

/** Scoped to one archive publication, not a process-wide cache. The hash is only
 * a lookup hint: exact prefix equality is mandatory, including on collisions.
 * A full builder backing is safe to transfer because the next append grows it;
 * non-full backings must be frozen by copying only their valid prefix.
 * The completed archive may transfer each distinct timestamp series into
 * compact Rust ownership. The JVM/reference mode keeps exact shared arrays. */
internal class SpeedTimestampPool(private val nativeStorage: Boolean = false) {
    fun freezeDriverSnapshots(states: List<DriverLaps.Snapshot>): List<DriverLaps.Snapshot> =
        if (nativeStorage && states !is RollingDriverSnapshots.Frozen && states !is RollingDriverSnapshots.Window)
            CompactDriverSnapshots.freeze(states) ?: states else states

    private val timelines = HashMap<Int, MutableList<LongArray>>()
    private val published = HashMap<Int, MutableList<TimingTimestamps>>()

    fun freezeTelemetry(source: ShortArray, count: Int, bits: Int): TimingTelemetry =
        (if (nativeStorage) TimingTelemetry.packed(source, count, bits) else null)
            ?: TimingTelemetry.jvm(if (source.size == count) source else source.copyOf(count), count)

    fun freezeCoordinates(x: FloatArray, y: FloatArray, count: Int): TimingCoordinates =
        (if (nativeStorage) TimingCoordinates.packed(x, y, count) else null) ?: TimingCoordinates.jvm(x, y, count)

    fun freezeTimeline(source: LongArray, count: Int): TimingTimestamps {
        require(count in 0..source.size)
        var hash = 1
        for (i in 0 until count) {
            val value = source[i]
            hash = 31 * hash + (value xor (value ushr 32)).toInt()
        }
        val candidates = published.getOrPut(hash) { ArrayList() }
        for (candidate in candidates) {
            if (candidate.matches(source, count)) return candidate
        }
        val frozen = (if (nativeStorage) TimingTimestamps.packed(source, count) else null)
            ?: TimingTimestamps.jvm(if (source.size == count) source else source.copyOf(count), count)
        candidates.add(frozen)
        return frozen
    }

    fun freeze(source: LongArray, count: Int): LongArray {
        require(count in 0..source.size)
        var hash = 1
        for (i in 0 until count) {
            val value = source[i]
            hash = 31 * hash + (value xor (value ushr 32)).toInt()
        }
        val candidates = timelines.getOrPut(hash) { ArrayList() }
        for (candidate in candidates) {
            if (candidate.size != count) continue
            var equal = true
            for (i in 0 until count) {
                if (candidate[i] != source[i]) {
                    equal = false
                    break
                }
            }
            if (equal) return candidate
        }
        val frozen = if (source.size == count) source else source.copyOf(count)
        candidates.add(frozen)
        return frozen
    }
}

/** A speed in the unit chosen in Settings. */
internal fun speedIn(kmh: Int, unit: String) = if (unit == Settings.KMH) kmh else (kmh * 0.621371).roundToInt()

class SessionTiming(
    val type: String,
    val drivers: Map<String, DriverInfo>,
    val tracks: Map<String, DriverTrack>,
    val states: Map<String, StateLog>,
    /** The circuit as x0,y0,x1,y1,... traced from one clean lap, starting at the line when known. */
    val outline: FloatArray,
    /** True when [outline] starts at the start/finish line. */
    val hasStartFinish: Boolean,
    val corners: List<Corner>,
    val startUtcMs: Long,
    val circuitKey: Int? = null,
    /**
     * When the session got going (UTC ms): lights out for a race, the first green otherwise.
     * Null when the archive doesn't say.
     */
    val startedUtc: Long? = null,
    /** The (last) chequered flag, UTC ms. */
    val finishedUtc: Long? = null,
    /** Each driver's sectors and lap times through the session, for the onboard timing card. */
    val laps: Map<String, DriverLaps> = emptyMap(),
    /** Team radio clips, oldest first. */
    val radio: List<RadioClip> = emptyList(),
    /** Each driver's tyres, for the timing tower. */
    val tyres: Map<String, TyreLog> = emptyMap(),
    /** Where the session's files live; a clip's address is this plus its path. Public, no login. */
    val radioBase: String = "",
    /** Where each marshal sector starts, for yellow flags in one sector. */
    val marshalSectors: List<Corner> = emptyList(),
    val flags: TrackFlags = TrackFlags.NONE,
    /** "Race", "Sprint", "Qualifying"...: [type] says "Race" for a sprint too. */
    val name: String = type,
    /** Live only: the leader's lap and the race distance, from F1's lap counter. */
    val currentLap: Int? = null,
    val totalLaps: Int? = null,
    /** The session's countdown, for sessions that run on time. */
    val clock: SessionClock = SessionClock.NONE,
    /** Live: the feed brings the cars' speeds. A replay's come from the archive when first wanted. */
    val live: Boolean = false,
    /** Session weather sampled from F1's WeatherData topic/archive. */
    val weather: WeatherLog = WeatherLog.NONE,
    val geometry: TrackGeometry = TrackGeometry(outline),
) {
    internal val sharedSamples = SharedTimingSamples()
    internal var overtakeHints: List<OvertakeHint> = emptyList()
    internal var overtakeLiveRows: Map<String,List<OvertakeLiveRow>> = emptyMap()
    internal var overtakeRestrictions: List<OvertakeRestriction> = emptyList()
    internal var directorControl: List<DirectorControlEvent> = emptyList()
    internal var publicationStage = ReplayTimingStage.CORE
    internal var towerThroughUtc = Long.MAX_VALUE
    internal var previewTowerFromUtc: Long? = null
    internal var towerIndexed = false
    internal var positionsIndexed = false
    // Position timestamps are absolute; tower rows may still use a provisional heartbeat anchor.
    internal var previewMapClockUtc: Long? = null
    internal var previewTowerClockUtc: Long? = null
    val firstTrackUtc: Long? = tracks.values.minOfOrNull { it.startMs }
    val lastTrackUtc: Long? = tracks.values.maxOfOrNull { it.endMs }
    var archivePartial = false


    /** Each car's speed, by racing number. */
    var speeds by mutableStateOf<Map<String, SpeedLog>>(emptyMap())

    /**
     * Where the race starts, as the fraction of a lap after the finish line (the outline's first
     * point). Found from a race's grid; for other sessions it comes from a race seen earlier at
     * the same circuit, or stays null.
     */
    var startLine: Float? = null

    /**
     * Live: the earliest moment there are car positions for, which is when GrandVisor joined live
     * timing, unless it kept a recording from earlier or F1 has since published the archive.
     */
    var positionsFromUtc: Long? = null

    /** Live, and the picture is from before there are positions: nothing to show the cars from. */
    fun beforePositions(now: Long): Boolean = live && positionsFromUtc?.let { now < it - POSITIONS_SLACK_MS } == true

    val isRace = type.contains("Race", ignoreCase = true)

    /** The Grand Prix itself: Driver of the Day is voted on this one, not the sprint. */
    val isGrandPrix = isRace && !name.contains("Sprint", ignoreCase = true)

    /** Flying-lap highlights only mean something in qualifying. */
    val showsPushLaps = type.contains("Qualifying", ignoreCase = true)
}

/** Weather published by F1's WeatherData topic, sampled against the session clock. */
class WeatherReading(
    val windSpeedMps: Double?,
    val windDirectionDegrees: Double?,
    val trackTempC: Double?,
    val airTempC: Double?,
    val humidityPct: Double?,
    val pressureHpa: Double?,
    val raining: Boolean?,
)

class WeatherLog internal constructor(internal val timeline: TimingTimestamps, private val readings: List<WeatherReading>) {
    constructor(times: LongArray, readings: List<WeatherReading>) : this(TimingTimestamps.jvm(times, times.size), readings)
    internal val times: LongArray get() = timeline.legacyArray()
    internal fun compact(pool: SpeedTimestampPool) = WeatherLog(timeline.compact(pool), readings)
    internal fun atSnapshot(index: Int): WeatherReading? = readings.getOrNull(index)
    fun at(utcMs: Long): WeatherReading? {
        if (readings.isEmpty() || utcMs < timeline.first()) return null
        val index = timeline.floorIndex(utcMs)
        return index.takeIf { it >= 0 }?.let(readings::get)
    }

    companion object {
        val NONE = WeatherLog(LongArray(0), emptyList())
    }
}

/** Parses F1's timestamped WeatherData snapshots, including the archived jsonStream format. */
object WeatherParser {
    fun parse(stream: String, streamStart: Long): WeatherLog {
        val times = mutableListOf<Long>()
        val readings = mutableListOf<WeatherReading>()
        stream.lineSequence().forEach { line ->
            val prefix = streamPrefixLength(line)
            if (line.length <= prefix) return@forEach
            val json = runCatching { JSONObject(line.substring(prefix)) }.getOrNull() ?: return@forEach
            val rain = json.optString("Rainfall").let {
                when (it.trim().lowercase()) {
                    "1", "true", "yes" -> true
                    "0", "false", "no" -> false
                    else -> null
                }
            }
            val reading = WeatherReading(
                windSpeedMps = json.optString("WindSpeed").toDoubleOrNull(),
                windDirectionDegrees = json.optString("WindDirection").toDoubleOrNull(),
                trackTempC = json.optString("TrackTemp").toDoubleOrNull(),
                airTempC = json.optString("AirTemp").toDoubleOrNull(),
                humidityPct = json.optString("Humidity").toDoubleOrNull(),
                pressureHpa = json.optString("Pressure").toDoubleOrNull(),
                raining = rain,
            )
            val utc = runCatching { streamStart + streamOffsetMs(line) }.getOrNull() ?: return@forEach
            if (times.isNotEmpty() && utc < times.last()) return@forEach
            if (times.isNotEmpty() && utc == times.last()) {
                readings[readings.lastIndex] = reading
            } else {
                times += utc
                readings += reading
            }
        }
        return WeatherLog(times.toLongArray(), readings)
    }
}

/** The countdown at one moment: what's left, whether it's running, and the part of qualifying. */
class ClockReading(val remainingMs: Long, val running: Boolean, val part: Int?)

/**
 * F1's session clock. It only says what the clock read at a moment and whether it was running from
 * there; red flags stop it, and each part of qualifying sets it again. Read at the picture's time,
 * it matches what's on screen rather than the timing that runs ahead of it.
 */
class SessionClock(private val marks: List<Mark>, private val parts: List<Pair<Long, Int>> = emptyList()) {
    class Mark(val utc: Long, val remainingMs: Long, val running: Boolean)

    internal fun observedAt(utc: Long): ClockReading? {
        if (marks.firstOrNull()?.let { utc < it.utc } != false) return null
        val reading = at(utc) ?: return null
        return ClockReading(reading.remainingMs, reading.running, parts.lastOrNull { it.first <= utc }?.second)
    }

    fun at(utc: Long): ClockReading? {
        if (marks.isEmpty()) return null
        // Before the first mark (a live picture behind it), it's run back from that mark.
        val mark = marks.lastOrNull { it.utc <= utc } ?: marks.first()
        val left = if (mark.running) mark.remainingMs - (utc - mark.utc) else mark.remainingMs
        return ClockReading(left.coerceAtLeast(0), mark.running, (parts.lastOrNull { it.first <= utc } ?: parts.firstOrNull())?.second)
    }

    companion object {
        val NONE = SessionClock(emptyList())
    }
}

/** Lap states per driver, plus every moment a car crossed the line (to locate it). */
class StateParse(val states: Map<String, StateLog>, val crossings: List<Pair<String, Long>>)

/** Keeps the tower and lap-state histories from one JSON parse of the large TimingData stream. */
internal class StateHistoryAccumulator(private val nativeRequested: Boolean = false) {
    private val crossings = mutableListOf<Pair<String, Long>>()
    private val times = mutableMapOf<String, RollingTimingIndex>()
    private val values = mutableMapOf<String, MutableList<LapState>>()
    private val current = mutableMapOf<String, LapState>()
    private val laps = mutableMapOf<String, Int>()

    fun accept(lines: JSONObject, time: Long) {
        lines.keys().forEach { number ->
            val driver = lines.optJSONObject(number) ?: return@forEach
            acceptDriver(number, requireNotNull(replayFields(driver)), time)
        }
    }

    internal fun acceptDriver(number: String, driver: ReplayTimingFields, time: Long) {
        if (!driver.has("InPit") && !driver.has("PitOut") && !driver.has("NumberOfLaps") && !driver.has("KnockedOut")) return
        var state = current[number] ?: LapState.UNKNOWN
        val rawCount = driver.optInt("NumberOfLaps", -1)
        val previous = laps[number]
        val inPit = driver.optBoolean("InPit")
        val pitOut = driver.optBoolean("PitOut")
        val knocked = driver.optBoolean("KnockedOut")
        val hasPit = driver.has("InPit")
        val flags = (if (hasPit) 1 else 0) or (if (inPit) 2 else 0) or
            (if (pitOut) 4 else 0) or (if (knocked) 8 else 0)
        val nativeState = if (nativeRequested)
            app.grandvisor.tiled.NativeHotPath.lapStateTransition(state.ordinal, rawCount, previous ?: -1, flags) else -1
        if (nativeState in LapState.entries.indices) {
            state = LapState.entries[nativeState]
        } else {
            if (inPit) state = LapState.PIT
            if (pitOut || (hasPit && !inPit && state == LapState.PIT)) state = LapState.OUT_LAP
            if (previous != null && rawCount > previous) {
                state = when (state) {
                    LapState.OUT_LAP, LapState.COOL_DOWN -> LapState.PUSH
                    LapState.PUSH -> LapState.COOL_DOWN
                    else -> state
                }
            }
            if (knocked) state = LapState.KNOCKED_OUT
        }
        if (driver.has("NumberOfLaps")) {
            if (rawCount >= (previous ?: 0)) laps[number] = rawCount
            if (previous != null && rawCount > previous) crossings += number to time
        }
        if (state != current[number]) {
            current[number] = state
            val timeline = times.getOrPut(number) { RollingTimingIndex(nativeRequested) }
            timeline += time
            values.getOrPut(number) { mutableListOf() }.add(state)
        }
    }

    fun finish(): StateParse {
        val pool = SpeedTimestampPool(nativeRequested)
        return StateParse(
            states = times.mapValues { (number, t) -> StateLog(t.freeze(pool), values.getValue(number).toTypedArray()) },
            crossings = crossings.toList(),
        )
    }

    fun finishWindow(from: Long, until: Long): StateParse {
        val pool = SpeedTimestampPool(nativeRequested)
        return StateParse(
            states = times.mapNotNull { (number, t) ->
                val range = t.window(from, until) ?: return@mapNotNull null
                number to StateLog(t.freeze(pool, range.first, range.last + 1),
                    values.getValue(number).subList(range.first, range.last + 1).toTypedArray())
            }.toMap(),
            // The full accumulator retains every crossing for circuit/pace
            // derivation; transient overlay windows need only the covered events.
            crossings = crossings.filter { it.second in from..until },
        )
    }
}

internal data class DriverTimingParse(val laps: Map<String, DriverLaps>, val states: StateParse)
internal data class DriverTimingPreview(val throughUtcMs: Long, val history: DriverTimingParse, val fromUtcMs: Long? = null)
internal const val TOWER_PREVIEW_LOOKAHEAD_MS = 60_000L

/**
 * Reads a past session from F1's live timing archive (livetiming.formula1.com/static). The archive
 * now needs the F1 TV subscription token as a Bearer header, the way FastF1 sends it.
 * File formats follow FastF1's parser: jsonStream lines are "HH:MM:SS.mmm" + JSON, and the ".z"
 * streams hold base64 raw-deflate JSON.
 */
/**
 * A jsonStream line's prefix: its offset from the stream's start, "HH:MM:SS.mmm", with "d." in
 * front once F1's recorder has been running more than a day (it can run across a weekend; the
 * 2026 Mexico race's radio was all "1.02:32:50.914"). Read as a fixed 12 characters, every line
 * from that point on was dropped, and the radio stopped there.
 */

/** How many characters the prefix takes, so the payload starts there; the whole line if it has none. */
/** A picture this close before the first positions still shows the cars where they first appear. */
internal const val POSITIONS_SLACK_MS = 5_000L

/** A jsonStream line: the offset from the stream's start as "HH:MM:SS.mmm", then the JSON. */
internal fun streamLine(offsetMs: Long, json: String): String =
    "%02d:%02d:%02d.%03d".format(java.util.Locale.ROOT, offsetMs / 3_600_000, offsetMs / 60_000 % 60, offsetMs / 1000 % 60, offsetMs % 1000) + json + '\n'

/**
 * An archive stream's lines from before [untilUtc], re-counted from [newStart] instead of the
 * archive's own start [archiveStart], to go in front of a live session's.
 */
internal fun rebaseStream(stream: String, archiveStart: Long, newStart: Long, untilUtc: Long): String {
    val out = StringBuilder()
    for (line in stream.lineSequence()) {
        val prefix = streamPrefixLength(line)
        if (line.length <= prefix) continue
        val utc = archiveStart + streamOffsetMs(line)
        if (utc >= untilUtc) break
        if (utc < newStart) continue
        out.append(streamLine(utc - newStart, line.substring(prefix)))
    }
    return out.toString()
}

// The archive prefixes are fixed ASCII fields. Avoid creating native regex matchers per record.
private fun archivePrefixEnd(line: String, from: Int = 0, until: Int = line.length): Int {
    val start = if (from < until && line[from] == '\uFEFF') from + 1 else from
    var hour = start
    while (hour < until && line[hour] in '0'..'9') hour++
    if (hour < until && line[hour] == '.') hour++ else hour = start
    val end = hour + 12
    if (end > until) return -1
    for (i in 0 until 12) {
        val ch = line[hour + i]
        if (when (i) { 2, 5 -> ch != ':'; 8 -> ch != '.'; else -> ch !in '0'..'9' }) return -1
    }
    return end
}

internal fun streamPrefixLength(line: String): Int = archivePrefixEnd(line).takeIf { it >= 0 } ?: line.length

/** The line's offset from the stream's start, in ms. */
internal fun streamOffsetMs(line: String): Long {
    val end = archivePrefixEnd(line)
    require(end >= 0) { "no stream offset" }
    return streamOffsetMs(line, end)
}

internal fun streamOffsetMs(line: String, end: Int): Long = streamOffsetMs(line, 0, end)

private fun streamOffsetMs(line: String, from: Int, end: Int): Long {
    val hour = end - 12
    val start = if (line[from] == '\uFEFF') from + 1 else from
    var days = 0L
    for (i in start until hour - 1) days = days * 10 + (line[i] - '0')
    fun pair(i: Int) = (line[i] - '0') * 10 + (line[i + 1] - '0')
    return (((days * 24 + pair(hour)) * 60 + pair(hour + 3)) * 60 + pair(hour + 6)) * 1000 +
        pair(end - 3) * 10 + (line[end - 1] - '0')
}

/** Check ordering without allocating a substring for every line of the archive. */
internal fun timingStreamIsChronological(text: String, checkActive: () -> Unit): Boolean {
    var start = 0
    var previous = Long.MIN_VALUE
    var records = 0
    while (start < text.length) {
        if (records++ % 256 == 0) checkActive()
        var end = start
        while (end < text.length && text[end] != '\n' && text[end] != '\r') end++
        val prefix = archivePrefixEnd(text, start, end)
        if (prefix in 0 until end) {
            val offset = streamOffsetMs(text, start, prefix)
            if (offset < previous) return false
            previous = offset
        }
        start = end + 1
    }
    return true
}

/** Main-looper publication order for independently parsed track and timing previews. */
internal class TimingPreviewEpochs {
    private var latest = 0L
    @Synchronized fun next(): Long = ++latest
    @Synchronized fun isCurrent(epoch: Long): Boolean = epoch == latest
}

/** Per replay-load cache. Preview snapshots borrow immutable outlines.
 * Build/reuse on the background worker, not on the UI looper. Retains only
 * the latest geometry; a session replacement drops the entire cache. */
internal class ReplayPreviewGeometryCache {
    private var latest: TrackGeometry? = null

    @Synchronized fun get(outline: FloatArray,nativeRequested:Boolean=false): TrackGeometry {
        val current=latest?.takeIf { it.outline === outline } ?: TrackGeometry(outline).also { latest = it }
        if(nativeRequested)current.prepareNativeCircuit()
        return current
    }
}

private data class TimingPreviewSnapshot(
    val epoch: Long,
    val tracks: Map<String, DriverTrack>,
    val outline: FloatArray,
    val states: Map<String, StateLog>,
    val laps: Map<String, DriverLaps>,
    val startUtcMs: Long,
    val mapClockUtc: Long?,
    val towerClockUtc: Long?,
    val towerThroughUtc: Long,
    val towerFromUtc: Long?,
    val towerIndexed: Boolean,
    val positionsIndexed: Boolean,
)

private class ReplayPrimaryTimingTopic(
    val characters: Long,
    val chronological: Boolean,
    private val spool: java.io.File?,
    private val text: String?,
    private var primaryHistory: DriverTimingParse? = null,
) {
    /** Single caller after both downloads finish; never retain a second full
     * index alongside the ordered primary/supplement merge. */
    fun takePrimaryHistory(): DriverTimingParse? = primaryHistory.also { primaryHistory = null }

    fun reader(): java.io.BufferedReader =
        spool?.bufferedReader() ?: requireNotNull(text).reader().buffered()
}

/** The loader can start useful work even while the UI is busy. Pending UI status belongs
 * to this load only. Required data/coverage publication remains explicitly awaited. */
private suspend fun <T> withReplayProgress(
    onProgress: suspend (String) -> Unit,
    load: suspend kotlinx.coroutines.CoroutineScope.((String) -> Unit) -> T,
): T = coroutineScope {
    val updates = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.CONFLATED)
    launch(Dispatchers.Main) { for (status in updates) onProgress(status) }
    try {
        withContext(Dispatchers.IO) {
            load { status ->
                // Preserve individual milestones in opt-in logs when the UI coalesces labels.
                if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorTiming", DiagnosticRedaction.redact(status))
                updates.trySend(status)
            }
        }
    } finally {
        updates.close()
    }
}

class LiveTimingArchive(private val token: String, private val userAgent: String,
                        private val nativeRequested: () -> Boolean = { false }) {

    /** [watchedUtc]: when the video on screen was broadcast, if known; finds the session by time. */
    internal suspend fun load(
        ref: SessionRef,
        watchedUtc: Long? = null,
        replayPositionMs: Long = 0,
        positionScratchDir: java.io.File? = null,
        replayCache: ReplayCoreCache? = null,
        timingOffsetMs: Long = 0,
        playhead: () -> ReplayPlayhead? = { null },
        previewGeneration: () -> Long = { 0L },
        traceId: Long = 0,
        overtakesRequested: Boolean = false,
        onProgress: suspend (String) -> Unit = {},
        onPartial: suspend (SessionTiming) -> Boolean = { false },
    ): SessionTiming = withReplayProgress(onProgress) { progress ->
        suspend fun publish(session: SessionTiming) {
            withContext(Dispatchers.Main) { onPartial(session) }
        }
        suspend fun fetchStage(path: String, label: String = path.substringAfterLast('/')): String {
            progress("GET $label…")
            val started = android.os.SystemClock.elapsedRealtime()
            return try {
                val body = fetch(path)
                progress("OK $label · ${body.length} chars · ${android.os.SystemClock.elapsedRealtime() - started}ms")
                body
            } catch (e: Exception) {
                progress("FAIL $label · ${e.javaClass.simpleName}")
                throw e
            }
        }
        suspend fun fetchOptionalStage(path: String, label: String = path.substringAfterLast('/')): String? =
            try {
                fetchStage(path, label)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

        val availableCircuit = java.util.concurrent.atomic.AtomicReference<Circuit?>()
        val circuitTask = async {
            ref.circuitKey?.let {
                try { fetchCircuit(it, ref.year) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { null }
            }
                .also(availableCircuit::set)
        }
        fun targetUtc(startUtc: Long) =
            (playhead() ?: ReplayPlayhead(replayPositionMs, watchedUtc, timingOffsetMs)).utcAt(startUtc)
        suspend fun archiveSession(): Pair<String, String> {
            val cachedIndex = positionScratchDir?.let { java.io.File(it, "timing-season-${ref.year}.json") }
            if (cachedIndex != null && cachedIndex.length() in 1..MAX_SEASON_INDEX_BYTES &&
                System.currentTimeMillis() - cachedIndex.lastModified() in 0..SEASON_INDEX_MAX_AGE_MS
            ) {
                val cached = runCatching {
                    val index = JSONObject(cachedIndex.readText())
                    ref.sessionKey?.let { exactArchiveSession(it, index) }
                        ?: findSession(ref, watchedUtc, index, probeUnlisted = false)
                }.getOrNull()
                if (cached != null) {
                    progress("Timing season index hit · ${ref.year}")
                    return cached
                }
            }
            val indexPath = "${ref.year}/Index.json"
            val raw = try {
                fetchStage(indexPath)
            } catch (error: TimingArchiveHttpException) {
                // The static index is an idempotent read. Retry one explicit
                // transient gateway response. Authorization and absent data
                // keep their original disposition.
                if (error.status !in setOf(502,503,504)) throw error
                kotlinx.coroutines.delay(300L)
                fetchStage(indexPath)
            }
            val index = JSONObject(raw)
            val session = try {
                findSession(ref, watchedUtc, index)
            } catch (error: IOException) {
                progress("Timing session resolution failed · year=${ref.year} meeting=${ref.meetingKey} " +
                    "session=${ref.sessionKey} circuit=${ref.circuitKey}")
                throw error
            }
            if (cachedIndex != null && raw.length <= MAX_SEASON_INDEX_BYTES) runCatching {
                val temporary = java.io.File.createTempFile("timing-season-", ".tmp", positionScratchDir)
                try {
                    temporary.writeText(raw)
                    temporary.renameTo(cachedIndex)
                } finally {
                    temporary.delete()
                }
            }
            return session
        }
        suspend fun loadCore(): ReplayCore = coroutineScope {
            val (path, type) = archiveSession()
            progress("Archive session resolved: $path · type=$type")
            val cacheJob = coroutineContext
            val driverTask = async { parseDrivers(JSONObject(fetchStage(path + "DriverList.json"))) }
            // A slow map cache restore must not prevent the independent tower stream from starting.
            val mapCacheTask = async(Dispatchers.IO) {
                val readJob = coroutineContext
                replayCache?.readMap(nativeRequested()) { readJob.ensureActive() }
                    ?.takeIf { it.path == path && it.type == type }
                    ?.takeIf { core ->
                        val drivers=driverTask.await()
                        compatibleReplayDriverIdentity(core.drivers,drivers)&&drivers.keys.containsAll(core.tracks.keys)
                    }
                    ?.also { progress("Completed map index restored · cars=${it.tracks.size}") }
            }
            val heartbeatTask = async { parseStreamStart(fetchStage(path + "Heartbeat.jsonStream")) }
            val positionClock = CompletableDeferred<Long?>()
            var partialClock: Long? = null
            var partialMapClock: Long? = null
            var towerThroughUtc = Long.MIN_VALUE
            var towerFromUtc: Long? = null
            var towerIndexed = false
            // Read only after awaiting the corresponding producer. Let the
            // independent panel finish and publish before surfacing a refusal.
            var mapFailure: Exception? = null
            var towerFailure: Exception? = null
            var primaryTowerRecords = false
            var positionsIndexed = false
            var partialTracks: Map<String, DriverTrack> = emptyMap()
            var partialOutline = FloatArray(0)
            var partialHistory = DriverTimingParse(emptyMap(), StateParse(emptyMap(), emptyList()))
            fun checkpoint(stage: String, detail: String) {
                val heap = Runtime.getRuntime()
                android.util.Log.i("GrandVisorTiming", "trace=$traceId archive=$path stage=$stage $detail " +
                    "heapUsedMiB=${(heap.totalMemory() - heap.freeMemory()) / 1048576} " +
                    "heapMaxMiB=${heap.maxMemory() / 1048576}")
            }
            suspend fun <T> traceStage(stage: String, block: suspend ((String) -> Unit) -> T): T = coroutineScope {
                val started = android.os.SystemClock.elapsedRealtime()
                val last = java.util.concurrent.atomic.AtomicReference("starting")
                val report: (String) -> Unit = { detail ->
                    last.set(detail)
                    checkpoint(stage, detail)
                }
                val heartbeatJob = launch(Dispatchers.IO) {
                    while (true) {
                        delay(10_000)
                        val seconds = (android.os.SystemClock.elapsedRealtime() - started) / 1000
                        checkpoint(stage, "still running after ${seconds}s · last=${last.get()}")
                    }
                }
                report("begin")
                try {
                    block(report).also { report("complete elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}") }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    report("cancelled")
                    throw e
                } catch (e: Exception) {
                    report("failed type=${e.javaClass.simpleName} at ${e.stackTrace.firstOrNull()}")
                    throw e
                } finally {
                    heartbeatJob.cancel()
                }
            }
            // Map/track geometry index initialization must never block TV's UI
            // looper. Drop old previews when positions and tower arrive out of order.
            val previewEpochs = TimingPreviewEpochs()
            val previewGeometry = ReplayPreviewGeometryCache()
            // Position parser can enqueue several partial updates while the
            // previous Compose/RenderNode publication is suspended. Latest
            // complete preview wins; an older map cannot replace a newer one.
            val positionPreviewEpochs = TimingPreviewEpochs()
            suspend fun publishTopics(): Boolean {
                val drivers = driverTask.await()
                val initialStart = heartbeatTask.await()
                val snapshot = withContext(Dispatchers.Main.immediate) {
                    TimingPreviewSnapshot(
                        epoch = previewEpochs.next(),
                        tracks = partialTracks,
                        outline = partialOutline,
                        states = partialHistory.states.states,
                        laps = partialHistory.laps,
                        startUtcMs = partialMapClock ?: partialClock ?: initialStart,
                        mapClockUtc = partialMapClock,
                        towerClockUtc = partialClock,
                        towerThroughUtc = towerThroughUtc,
                        towerFromUtc = towerFromUtc,
                        towerIndexed = towerIndexed,
                        positionsIndexed = positionsIndexed,
                    )
                }
                checkpoint("publish-overlays",
                    "towerDrivers=${snapshot.laps.size} cars=${snapshot.tracks.size} outlinePoints=${snapshot.outline.size / 2}")
                val preview = withContext(Dispatchers.Default) {
                    SessionTiming(
                        type = type, drivers = drivers, tracks = snapshot.tracks,
                        states = snapshot.states, outline = snapshot.outline,
                        hasStartFinish = false, corners = emptyList(), startUtcMs = snapshot.startUtcMs,
                        circuitKey = ref.circuitKey, laps = snapshot.laps, radioBase = BASE + path,
                        geometry = previewGeometry.get(snapshot.outline,nativeRequested()),
                    ).apply {
                        archivePartial = true
                        publicationStage = ReplayTimingStage.TOPICS
                        this.towerThroughUtc = snapshot.towerThroughUtc
                        this.previewTowerFromUtc = snapshot.towerFromUtc
                        this.towerIndexed = snapshot.towerIndexed
                        this.positionsIndexed = snapshot.positionsIndexed
                        previewMapClockUtc = snapshot.mapClockUtc
                        previewTowerClockUtc = snapshot.towerClockUtc
                    }
                }
                return withContext(Dispatchers.Main.immediate) {
                    if (previewEpochs.isCurrent(snapshot.epoch)) {
                        onPartial(preview)
                    } else {
                        checkpoint("publish-overlays", "dropped outdated preview epoch=${snapshot.epoch}")
                        false
                    }
                }
            }
            val positionsTask = async(Dispatchers.IO) {
                val cachedMap = mapCacheTask.await()
                if (cachedMap != null) {
                    positionClock.complete(cachedMap.startUtc)
                    // Publish the independently restored map before waiting for
                    // DriverList/heartbeat/network tower history.
                    val cachedGeometry = withContext(Dispatchers.Default) { previewGeometry.get(cachedMap.outline,nativeRequested()) }
                    withContext(Dispatchers.Main.immediate) {
                        val preview = SessionTiming(type, cachedMap.drivers, cachedMap.tracks,
                            cachedMap.states, cachedMap.outline, cachedMap.hasStartFinish,
                            emptyList(), cachedMap.startUtc, circuitKey = ref.circuitKey,
                            radioBase = BASE + path, geometry = cachedGeometry).apply {
                            archivePartial = true
                            publicationStage = ReplayTimingStage.TOPICS
                            positionsIndexed = true
                            towerThroughUtc = Long.MIN_VALUE
                            previewMapClockUtc = cachedMap.startUtc
                        }
                        partialMapClock = cachedMap.startUtc
                        partialTracks = cachedMap.tracks
                        partialOutline = cachedMap.outline
                        positionsIndexed = true
                        // Invalidate snapshots constructed before the map cache was installed.
                        previewEpochs.next()
                        onPartial(preview)
                    }
                    // Republish any tower history that was staged before the independent map.
                    // The early map has already reached the UI, so this cannot delay it.
                    if (withContext(Dispatchers.Main.immediate) { partialHistory.laps.isNotEmpty() }) publishTopics()
                    return@async null
                }
                progress("Streaming and parsing Position.z.jsonStream…")
                val job = coroutineContext
                try {
                    traceStage("map-position-stream") { report ->
                        report("opening HTTP stream")
                        val topic = path + "Position.z.jsonStream"
                        // Do not retain a backlog of obsolete preview roots when
                        // the UI looper or decoder is under load. The parser
                        // can publish again after the current handoff completes.
                        val positionPreviewPending = java.util.concurrent.atomic.AtomicBoolean(false)
                        suspend fun publishTracks(snapshot: Map<String, DriverTrack>, outline: FloatArray,
                                                  start: Long, previewEpoch: Long,seekEpoch:Long): Boolean {
                            return withContext(Dispatchers.Main.immediate) {
                                if (positionsIndexed || !positionPreviewEpochs.isCurrent(previewEpoch) || previewGeneration()!=seekEpoch) {
                                    checkpoint("map-position-preview", "discarded stale preview epoch=$previewEpoch")
                                    return@withContext false
                                }
                                val target = targetUtc(start)
                                // A seek may occur while a worker builds the preview.
                                // Never replace any panel with a snapshot that misses the new playhead.
                                if (snapshot.values.any { it.hasPositionAt(target) }) {
                                    partialMapClock = start
                                    partialTracks = snapshot
                                    partialOutline = outline
                                    publishTopics()
                                } else false
                            }
                        }
                        open(topic).bufferedReader().use { reader ->
                            val firstLines = reader.lineSequence().take(100).onEach { job.ensureActive() }.toList()
                            val positionStart = positionsStreamStart(firstLines.asSequence())
                            // Make the measured clock available to the tower before waiting for heartbeat.
                            positionClock.complete(positionStart)
                            val heartbeatStart = heartbeatTask.await()
                            val initialStart = positionStart
                                ?.takeIf { abs(it - heartbeatStart) > STREAM_START_SLACK_MS } ?: heartbeatStart
                            fun parseFull(lines: Sequence<String>, allowBackgroundPriority: Boolean = true,
                                existingPreview: Map<String, DriverTrack> = emptyMap(), existingOutline: FloatArray = FloatArray(0)): PositionParseReport {
                                var lastPreviewAt = -1_000L
                                var previewOutline = existingOutline
                                var lastTraceAt = -1_000L
                                val acceptedPreview = AcceptedTimingPreview(
                                    existingPreview.values.filter { it.hasPositionAt(targetUtc(initialStart)) }.minOfOrNull { it.endMs }
                                        ?.let { it to existingPreview })
                                val thread = android.os.Process.myTid()
                                val previousPriority = android.os.Process.getThreadPriority(thread)
                                var background = false
                                try {
                                    return parsePositionLines(lines, { job.ensureActive() }, report) { builders ->
                                        val now = android.os.SystemClock.elapsedRealtime()
                                        val seekEpoch=previewGeneration()
                                        val target = targetUtc(initialStart)
                                        val coveredAhead = acceptedPreview.current()?.let { (through, tracks) ->
                                            target >= through - 120_000 && target <= through - 10_000 &&
                                                tracks.values.any { track -> track.hasPositionAt(target) }
                                        } == true
                                        // An exhausted preview is foreground work again. Do not
                                        // leave the only producer able to refill it at background priority.
                                        if (allowBackgroundPriority && background != coveredAhead) {
                                            android.os.Process.setThreadPriority(thread,
                                                if (coveredAhead) android.os.Process.THREAD_PRIORITY_BACKGROUND else previousPriority)
                                            background = coveredAhead
                                        }
                                        if (positionPreviewPending.get() || now - lastPreviewAt < 400 || coveredAhead) {
                                            return@parsePositionLines
                                        }
                                        // Probe append-only builders without materializing every driver.
                                        if (builders.values.none { it.hasPositionAt(target) }) return@parsePositionLines
                                        val pool = SpeedTimestampPool(nativeRequested())
                                        val snapshot = builders.mapNotNull { (number, builder) ->
                                            builder.previewWindow(target - 90_000L, target + 120_000L, pool)?.let { number to it }
                                        }.toMap()
                                        val covering = snapshot.values.filter { it.hasPositionAt(target) }
                                        if (covering.isEmpty()) return@parsePositionLines
                                        if (previewOutline.isEmpty()) {
                                            previewOutline = availableCircuit.get()?.outline ?: FloatArray(0)
                                            if (previewOutline.isEmpty() && now - lastTraceAt >= 750) {
                                                previewOutline = traceOutline(builders.values.toList())
                                                lastTraceAt = now
                                            }
                                        }
                                        if (previewOutline.size < 8) return@parsePositionLines
                                        val outline = previewOutline
                                        if (positionPreviewPending.compareAndSet(false, true)) {
                                            lastPreviewAt = now
                                            val proposedThrough = covering.minOf { it.endMs }
                                            report("position preview targetUtcMs=$target cars=${covering.size} throughUtcMs=$proposedThrough")
                                            val previewEpoch = positionPreviewEpochs.next()
                                            launch {
                                                try {
                                                    acceptedPreview.acknowledge(proposedThrough to snapshot,
                                                        publishTracks(snapshot, outline, initialStart, previewEpoch,seekEpoch))
                                                } finally { positionPreviewPending.set(false) }
                                            }
                                        }
                                    }
                                } finally {
                                    android.os.Process.setThreadPriority(thread, previousPriority)
                                }
                            }
                            val offset = targetUtc(initialStart) - initialStart
                            if (positionScratchDir == null || offset < 180_000L) {
                                report("single-pass position decode offsetMs=$offset")
                                return@traceStage parseFull(firstLines.asSequence() + reader.lineSequence())
                            }
                            val spool = java.io.File.createTempFile("replay-positions-", ".stream", positionScratchDir)
                            try {
                                var indexedPreview: Map<String, DriverTrack> = emptyMap()
                                var indexedOutline = FloatArray(0)
                                ReplayPositionSpool(spool, nativeRequested()).use { index ->
                                    var lastAttemptAt = -1_000L
                                    var lastAttemptOffset = Long.MIN_VALUE
                                    var lastAttemptThrough = Long.MIN_VALUE
                                    var previewOutline = FloatArray(0)
                                    var preview: Map<String, DriverTrack> = emptyMap()
                                    var coveredThrough = Long.MIN_VALUE
                                    val incoming = firstLines.asSequence() + reader.lineSequence()
                                    for (line in incoming) {
                                        job.ensureActive()
                                        index.append(line)
                                        val now = android.os.SystemClock.elapsedRealtime()
                                        // Do not query the playback clock or scan all driver windows
                                        // for records which cannot trigger a new preview attempt.
                                        if (!index.chronological || now - lastAttemptAt < 400L) continue
                                        val seekEpoch=previewGeneration()
                                        val target = targetUtc(initialStart)
                                        val offset = (target - initialStart).coerceAtLeast(0L)
                                        if (index.throughMs < offset) continue
                                        val covered = preview.values.any { it.hasPositionAt(target) }
                                        // Revisit bytes already spooled, not only future records.
                                        // This handles backward seeks during a slow HTTP download.
                                        // A forward download must not repeatedly decode the
                                        // same 210-second prefix every few hundred ms.
                                        // A seek outside the published window is still immediate;
                                        // covered playback refreshes only on new lookahead.
                                        val moved = lastAttemptOffset == Long.MIN_VALUE ||
                                            kotlin.math.abs(offset - lastAttemptOffset) >= 10_000L
                                        val grew = lastAttemptThrough == Long.MIN_VALUE ||
                                            index.throughMs - lastAttemptThrough >= 5_000L
                                        if ((covered && target <= coveredThrough - 10_000L) ||
                                            (!moved && !grew && covered) ||
                                            (lastAttemptThrough == index.throughMs &&
                                                lastAttemptOffset == offset)) continue
                                        lastAttemptAt = now
                                        lastAttemptOffset = offset
                                        lastAttemptThrough = index.throughMs
                                        val from = (offset - 90_000L).coerceAtLeast(0L)
                                        val until = offset + 120_000L
                                        val parsed = index.readWindow(from, until) { lines ->
                                            parsePositionLines(lines, { job.ensureActive() })
                                        }
                                        try {
                                            if (parsed.tracks.values.none { it.hasPositionAt(target) }) continue
                                            if (previewOutline.size < 8) {
                                                previewOutline = availableCircuit.get()?.outline
                                                    ?.takeIf { it.size >= 8 }
                                                    ?: traceOutline(parsed.tracks.values.toList())
                                            }
                                            if (previewOutline.size < 8) continue
                                            val pool = SpeedTimestampPool(nativeRequested())
                                            val snapshot = parsed.tracks.mapNotNull { (number, builder) ->
                                                builder.previewWindow(target - 90_000L, target + 120_000L, pool)
                                                    ?.let { number to it }
                                            }.toMap()
                                            val current = targetUtc(initialStart)
                                            val covering = snapshot.values.filter { it.hasPositionAt(current) }
                                            if (covering.isEmpty() || previewGeneration()!=seekEpoch) continue
                                            val proposedThrough = covering.minOf { it.endMs }
                                            report("indexed position preview targetUtcMs=$current cars=${covering.size} throughUtcMs=$proposedThrough spoolThroughMs=${index.throughMs}")
                                            if (publishTracks(snapshot, previewOutline, initialStart, positionPreviewEpochs.next(),seekEpoch)) {
                                                preview = snapshot
                                                coveredThrough = proposedThrough
                                                indexedPreview = snapshot
                                                indexedOutline = previewOutline
                                            }
                                        } finally {
                                            parsed.tracks.values.forEach { it.retireArchiveBacking() }
                                        }
                                    }
                                    report("position spool complete bytes=${index.bytesWritten} indexed=${index.chronological}")
                                }
                                spool.bufferedReader().useLines { parseFull(it, existingPreview = indexedPreview, existingOutline = indexedOutline) }
                            } finally {
                                spool.delete()
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    mapFailure = e
                    progress("FAIL positions · ${e.javaClass.simpleName}")
                    null
                } finally {
                    positionClock.complete(null)
                }
            }
            suspend fun kotlinx.coroutines.CoroutineScope.loadHistory(
                spool: java.io.File?, supplementSpool: java.io.File?,
            ): Triple<List<Pair<Long, Int>>, DriverTimingParse, Long> {
                val primaryPreview = CompletableDeferred<Unit>()
                val supplementUnavailable = java.util.concurrent.atomic.AtomicBoolean(false)
                // Establish the primary HTTP stream while the authoritative archive
                // clock resolves. Parsing and publication still wait for that clock.
                val clockTask = async {
                    val heartbeatStart = heartbeatTask.await()
                    val start = withTimeoutOrNull(4_000L) { positionClock.await() }
                        ?.takeIf { abs(it - heartbeatStart) > STREAM_START_SLACK_MS } ?: heartbeatStart
                    if (start != heartbeatStart) {
                        checkpoint("tower-clock", "position clock correctionMs=${start - heartbeatStart}")
                    }
                    start
                }
                val timingTask = async {
                    val topic = path + "TimingData.jsonStream"
                    val started = android.os.SystemClock.elapsedRealtime()
                    val job = coroutineContext
                    checkpoint("tower-download", "opening HTTP stream")
                    try {
                        spool?.bufferedWriter().use { writer ->
                            open(topic).bufferedReader().use { reader ->
                                val start = clockTask.await()
                                val text = if (writer == null) StringBuilder() else null
                                var characters = 0L
                                var chronological = true
                                var last = Long.MIN_VALUE
                                val lines = reader.lineSequence().map { line ->
                                    job.ensureActive()
                                    characters += line.length + 1L
                                    if (characters > MAX_REPLAY_TIMING_CHARS)
                                        throw TimingArchiveFormatException("Timing archive exceeds 64 MiB", TimingArchiveTopic.TOWER)
                                    if (!primaryTowerRecords && line.removePrefix("\uFEFF").isNotBlank())
                                        primaryTowerRecords = true
                                    val prefix = streamPrefixLength(line)
                                    if (prefix < line.length) {
                                        val time = streamOffsetMs(line, prefix)
                                        if (time < last) chronological = false
                                        last = time
                                    }
                                    if (writer != null) writer.appendLine(line) else text?.appendLine(line)
                                    line
                                }.iterator()
                                fun previewTarget(): Long {
                                    val clock = playhead()
                                    // A resumed race can start far from the heartbeat estimate.
                                    if (clock != null && clock.positionMs >= 180_000L && clock.videoUtcMs == null &&
                                        android.os.SystemClock.elapsedRealtime() - started < 3_000L
                                    ) return Long.MAX_VALUE
                                    return targetUtc(start)
                                }
                                var completedPrimary: DriverTimingParse? = null
                                for (preview in DriverTimingParser.previews(lines, start, ::previewTarget, nativeRequested(), { job.ensureActive() },
                                    onComplete = { build ->
                                        if (chronological && supplementUnavailable.get()) completedPrimary = build()
                                    }, windowBackMs = 90_000L)) {
                                    val elapsed = android.os.SystemClock.elapsedRealtime() - started
                                    checkpoint("tower-preview", "drivers=${preview.history.laps.size} throughUtcMs=${preview.throughUtcMs} elapsedMs=$elapsed")
                                    withContext(Dispatchers.Main) {
                                        val current = targetUtc(start)
                                        // The worker may have built this window before a seek.
                                        if (current < (preview.fromUtcMs ?: Long.MIN_VALUE) || current > preview.throughUtcMs ||
                                            preview.history.laps.values.none { it.hasRankAt(current) }) return@withContext
                                        partialClock = start
                                        towerThroughUtc = preview.throughUtcMs
                                        towerFromUtc = preview.fromUtcMs
                                        partialHistory = preview.history
                                        publishTopics()
                                    }
                                    primaryPreview.complete(Unit)
                                    // Keep the same chronological parser alive until EOF.
                                    // Stopping at the first lookahead left slow devices with
                                    // no rank coverage while the remaining raw topic downloaded.
                                    // The parser itself gates further immutable publications.
                                }
                                primaryPreview.complete(Unit)
                                while (lines.hasNext()) lines.next()
                                progress("OK TimingData.jsonStream · $characters chars · ${android.os.SystemClock.elapsedRealtime() - started}ms")
                                ReplayPrimaryTimingTopic(characters, chronological, spool, text?.toString(), completedPrimary)
                            }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        primaryPreview.complete(Unit)
                        towerFailure = error
                        progress("FAIL TimingData.jsonStream · ${error.javaClass.simpleName}")
                        null
                    }
                }
                val timingF1Task = async {
                    // Keep optional mini-sectors behind the primary clock and standings.
                    clockTask.await()
                    withTimeoutOrNull(1_500L) { primaryPreview.await() }
                    val topic = path + "TimingDataF1.jsonStream"
                    val job = coroutineContext
                    try {
                        supplementSpool?.bufferedWriter().use { writer ->
                            open(topic).bufferedReader().use { reader ->
                                val text = if (writer == null) StringBuilder() else null
                                var characters = 0L
                                var chronological = true
                                var last = Long.MIN_VALUE
                                reader.lineSequence().forEach { line ->
                                    job.ensureActive()
                                    characters += line.length + 1L
                                    if (characters > MAX_REPLAY_TIMING_CHARS) throw IOException("Timing supplement exceeds 64 MiB")
                                    val prefix = streamPrefixLength(line)
                                    if (prefix < line.length) {
                                        val time = streamOffsetMs(line, prefix)
                                        if (time < last) chronological = false
                                        last = time
                                    }
                                    if (writer != null) writer.appendLine(line) else text?.appendLine(line)
                                }
                                checkpoint("tower-supplement", "characters=$characters chronological=$chronological storage=${if (writer == null) "HEAP" else "DISK"}")
                                if (last == Long.MIN_VALUE) {
                                    supplementUnavailable.set(true)
                                    null
                                } else ReplayPrimaryTimingTopic(characters, chronological, supplementSpool, text?.toString())
                            }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        checkpoint("tower-supplement", "unavailable type=${error.javaClass.simpleName}")
                        supplementUnavailable.set(true)
                        null
                    }
                }
                val initialStart = clockTask.await()
                val timingStream = timingTask.await()
                val timingF1Stream = timingF1Task.await()
                val completedPrimary = timingStream?.takePrimaryHistory()
                var primaryVerifiedEmpty=false
                val history = if (timingStream == null) {
                    progress("TimingData unavailable; timing tower history could not be loaded")
                    DriverTimingParse(emptyMap(), StateParse(emptyMap(), emptyList()))
                } else if (timingF1Stream == null && completedPrimary != null && completedPrimary.laps.isNotEmpty()) {
                    checkpoint("tower-history", "reused ordered primary index; supplement unavailable")
                    completedPrimary
                } else withContext(Dispatchers.Default) {
                    progress("PARSING timing tower and lap history · ${timingStream.characters} chars")
                    val started = android.os.SystemClock.elapsedRealtime()
                    try {
                        val accumulator = StateHistoryAccumulator(nativeRequested())
                        val laps = traceStage("tower-history") { report ->
                            val job = kotlin.coroutines.coroutineContext
                            val acceptedTowerRange = AcceptedTimingPreview<LongRange>()
                            var previewRange = 0L..0L
                            val towerPreviewPending = java.util.concurrent.atomic.AtomicBoolean(false)
                            val threadId = android.os.Process.myTid()
                            val priority = android.os.Process.getThreadPriority(threadId)
                            var background = false
                            try {
                                // The only producer of missing tower coverage must not
                                // remain background-priority while the active clock
                                // is waiting for rows. Yield to playback again as
                                // soon as a healthy lookahead is published.
                                val ordered = timingStream.chronological && (timingF1Stream?.chronological ?: true)
                                timingStream.reader().useLines { lines ->
                                    (timingF1Stream?.reader() ?: "".reader().buffered()).useLines { supplement ->
                                    DriverTimingParser.parseArchiveLines(lines, supplement, initialStart,
                                        ordered, accumulator, nativeRequested(), report, checkActive = { job.ensureActive() },
                                        progressWindow = { previewRange },
                                        onPrimaryCoverage={primaryVerifiedEmpty=it}) { through, buildLaps ->
                                        val target = targetUtc(initialStart)
                                        val from = (target - 90_000L).coerceAtLeast(0L)
                                        val until = minOf(through, target + 120_000L)
                                        val published = acceptedTowerRange.current()
                                        val publishedThrough = published?.last
                                        val coversTarget = published?.contains(target) == true
                                        val coveredAhead = coversTarget &&
                                            publishedThrough?.let { target <= it - 10_000L } == true
                                        if (background != coveredAhead) {
                                            android.os.Process.setThreadPriority(threadId,
                                                if (coveredAhead) android.os.Process.THREAD_PRIORITY_BACKGROUND else priority)
                                            background = coveredAhead
                                        }
                                        if (!towerPreviewPending.get() && through >= target &&
                                            (!coversTarget || publishedThrough?.let { until - it >= 30_000L && target > it - 10_000L } == true)) {
                                            previewRange = from..until
                                            val seekEpoch=previewGeneration()
                                            val laps = buildLaps()
                                            if (laps.values.any { it.hasRankAt(target) }) {
                                                if (towerPreviewPending.compareAndSet(false, true)) {
                                                    val state = accumulator.finishWindow(from, until)
                                                    val snapshot = if (nativeRequested()) {
                                                        val pool = SpeedTimestampPool(true)
                                                        DriverTimingParse(laps.mapValues { it.value.compact(pool) },
                                                            StateParse(state.states.mapValues { it.value.compact(pool) }, state.crossings))
                                                    } else DriverTimingParse(laps, state)
                                                    launch(Dispatchers.Main) {
                                                        try {
                                                            val current = targetUtc(initialStart)
                                                            val currentCovered = current >= (towerFromUtc ?: Long.MIN_VALUE) &&
                                                                current <= towerThroughUtc && partialHistory.laps.values.any { it.hasRankAt(current) }
                                                            if (towerIndexed || previewGeneration()!=seekEpoch || current !in from..until ||
                                                                (currentCovered && until < towerThroughUtc)) return@launch
                                                            partialClock = initialStart
                                                            towerThroughUtc = until
                                                            towerFromUtc = from
                                                            partialHistory = snapshot
                                                            acceptedTowerRange.acknowledge(from..until, publishTopics())
                                                        } finally { towerPreviewPending.set(false) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    }
                                }
                            } finally {
                                android.os.Process.setThreadPriority(threadId, priority)
                            }
                        }
                        DriverTimingParse(laps, accumulator.finish()).also {
                            progress("PARSED timing history · towerDrivers=${it.laps.size} stateDrivers=${it.states.states.size} · ${android.os.SystemClock.elapsedRealtime() - started}ms")
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        primaryVerifiedEmpty=false
                        towerFailure = e
                        progress("PARSE FAIL timing history · ${e.javaClass.simpleName}")
                        DriverTimingParse(emptyMap(), StateParse(emptyMap(), emptyList()))
                    }
                }
                withContext(Dispatchers.Main) {
                    partialClock = initialStart
                    towerIndexed = history.laps.isNotEmpty() || primaryVerifiedEmpty
                    // Failed full parse is not authoritative empty data. Keep only
                    // the existing clock-covered preview while the owner retries.
                    if (towerIndexed) {
                        towerThroughUtc = Long.MAX_VALUE
                        towerFromUtc = null
                        partialHistory = history
                        publishTopics()
                    }
                }
                val parts = if (timingStream != null && type.contains("Qualifying", ignoreCase = true)) {
                    traceStage("session-parts") { _ ->
                        timingStream.reader().useLines { lines -> parseParts(lines, initialStart) }
                    }
                } else emptyList()
                return Triple(parts, history, initialStart)
            }
            val historyTask = async(Dispatchers.IO) {
                // Persist the primary raw topic temporarily while its preview is
                // streamed. The full ordered merge reads one line at a time.
                val spool = positionScratchDir?.let { directory ->
                    runCatching { java.io.File.createTempFile("replay-tower-", ".stream", directory) }.getOrNull()
                }
                val supplementSpool = positionScratchDir?.let { directory ->
                    runCatching { java.io.File.createTempFile("replay-tower-f1-", ".stream", directory) }.getOrNull()
                }
                try {
                    coroutineScope { loadHistory(spool, supplementSpool) }
                } finally {
                    spool?.delete()
                    supplementSpool?.delete()
                }
            }
            val drivers = driverTask.await()
            val initialStart = heartbeatTask.await()
            withContext(Dispatchers.Main) { publishTopics() }
            // Download and parse the map while the single bounded timing-history parser runs. The
            // tower and lap-state histories share each decoded JSON object, avoiding two concurrent
            // full passes over this multi-megabyte stream on lower-memory Android TV devices.
            progress("Loading track positions while timing history parses…")
            val positionParseStarted = android.os.SystemClock.elapsedRealtime()
            val positionReport = positionsTask.await()
            val cachedMap = mapCacheTask.await()
            val tracks = positionReport?.tracks.orEmpty()
            if (positionReport != null) progress(
                "PARSED positions · records=${positionReport.decodedRecords}/${positionReport.inputRecords}, " +
                    "samples=${positionReport.positionSamples}, cars=${tracks.size}, malformed=${positionReport.malformedRecords} · " +
                    "${android.os.SystemClock.elapsedRealtime() - positionParseStarted}ms"
            )
            if (cachedMap == null && tracks.isEmpty()) {
                progress("Track positions unavailable; continuing to load timing tower")
            }

            val geometryStarted = android.os.SystemClock.elapsedRealtime()
            progress("Building the track map while timing tower finishes · cars=${tracks.size}")
            val traced = cachedMap?.outline ?: withContext(Dispatchers.Default) {
                traceStage("map-outline") { _ ->
                    val geometryContext = kotlin.coroutines.coroutineContext
                    traceOutline(tracks.values.toList()) { geometryContext.ensureActive() }
                }
            }
            val built = cachedMap?.tracks ?: withContext(Dispatchers.Default) {
                traceStage("map-track-arrays") { _ ->
                    val pool = SpeedTimestampPool(nativeRequested())
                    tracks.mapValues { (_, builder) ->
                        builder.finishArchive(pool).also { builder.retireArchiveBacking() }
                    }
                }
            }
            val totalPositionSamples = built.values.sumOf { it.n }
            // Absolute position timestamps win over an inaccurate heartbeat.
            val streamStart = cachedMap?.startUtc ?: positionReport?.streamStart
                ?.takeIf { abs(it - initialStart) > STREAM_START_SLACK_MS } ?: initialStart
            withContext(Dispatchers.Main) {
                positionsIndexed = cachedMap != null || built.isNotEmpty() || positionReport?.verifiedEmpty == true
                if (positionsIndexed) {
                    partialMapClock = streamStart
                    partialTracks = built
                    if (traced.isNotEmpty()) partialOutline = traced
                    publishTopics()
                }
            }
            // Save the complete map before awaiting the expensive tower merge.
            // This uses the existing atomic, size-limited core format and disk LRU;
            // no additional in-memory copy or native handle is retained by the cache.
            if (cachedMap == null && positionReport != null && positionReport.malformedRecords == 0 &&
                built.isNotEmpty() && traced.size >= 8 && replayCache != null) {
                val mapCore = ReplayCore(path, type, drivers, built, emptyMap(), traced, false,
                    streamStart, emptyMap(), emptyList())
                val saved = replayCache.writeMap(mapCore) { cacheJob.ensureActive() }
                checkpoint("map-index", "completed map checkpoint saved=$saved cars=${built.size}")
            }
            progress(if (built.isEmpty()) "Track positions unavailable; loading timing history…" else "Track map available · loading timing history…")

            val (sessionParts, initialHistory, historyStart) = historyTask.await()
            // Never publish/cache an incomplete core as authoritative. Preserve
            // the cause for retry policy without clearing either covered panel.
            val complete=withContext(Dispatchers.Main.immediate){positionsIndexed&&towerIndexed}
            if (!complete) {
                val failures = buildList<Exception> {
                    if (!positionsIndexed) add(mapFailure ?: TimingArchiveTopic.POSITIONS.unindexed(
                        (positionReport?.inputRecords ?: 0) > 0))
                    if (!towerIndexed) add(towerFailure ?: TimingArchiveTopic.TOWER.unindexed(primaryTowerRecords))
                }
                failures.firstOrNull { it is TimingArchiveHttpException && it.status in setOf(401, 403) }
                    ?.let { throw it }
                // A publishing topic has its own bounded retry allowance.
                // Never spend that allowance on the other panel's transport.
                val transient = failures.filter {
                    TimingWorkCoordinator.archiveIssue(it, ref) == TimingWorkCoordinator.ArchiveIssue.TRANSIENT
                }
                transient.firstOrNull { it !is TimingArchiveEmptyException &&
                    (it as? TimingArchiveHttpException)?.status != 404 }?.let { throw it }
                transient.firstOrNull()?.let { throw it }
                throw failures.firstOrNull { it is TimingArchiveFormatException } ?: failures.first()
            }
            // Heartbeat anchors the stream clock. Some sessions have bad offsets; the cars' own
            // timestamps win when they disagree with it by more than a minute.
            val clockShift = streamStart - historyStart
            val history = if (clockShift == 0L) {
                initialHistory
            } else {
                progress("Timing clock corrected by ${clockShift}ms · shifting indexed timestamps")
                DriverTimingParse(
                    initialHistory.laps.mapValues { it.value.shiftedBy(clockShift) },
                    StateParse(
                        initialHistory.states.states.mapValues { it.value.shiftedBy(clockShift) },
                        initialHistory.states.crossings.map { (driver, time) -> driver to (time + clockShift) },
                    ),
                )
            }

            progress(
                "TRACK GEOMETRY · samples=$totalPositionSamples, outlinePoints=${traced.size / 2} · " +
                    "${android.os.SystemClock.elapsedRealtime() - geometryStarted}ms"
            )
            val line = traceStage("start-finish") { _ -> findStartFinish(traced, history.states.crossings, built) }
            val outline = when {
                line != null -> startAt(traced, line)
                traced.isNotEmpty() -> traced
                circuitTask.isCompleted -> circuitTask.await()?.outline ?: traced
                else -> traced
            }
            val sparsePool = SpeedTimestampPool(nativeRequested())
            ReplayCore(
                path, type, drivers, built, history.states.states.mapValues { it.value.compact(sparsePool) },
                outline, line != null, streamStart, history.laps.mapValues { it.value.compact(sparsePool) },
                if (clockShift == 0L) sessionParts else sessionParts.map { (time, part) -> time + clockShift to part },
            )
        }

        val loadJob = kotlin.coroutines.coroutineContext
        fun ReplayCore.partial(geometry: TrackGeometry) = SessionTiming(
            type = type, drivers = drivers, tracks = tracks, states = states, outline = outline,
            hasStartFinish = hasStartFinish, corners = emptyList(), startUtcMs = startUtc,
            circuitKey = ref.circuitKey, laps = laps, radioBase = BASE + path, geometry = geometry,
        ).apply { archivePartial = true; positionsIndexed=true;towerIndexed=true }
        val previewStarted = android.os.SystemClock.elapsedRealtime()
        val previewTarget = playhead() ?: ReplayPlayhead(replayPositionMs, watchedUtc, timingOffsetMs)
        val previewLease = previewTarget.previewGeneration
        // A user seek/offset change invalidates only this bounded saved
        // window read. Continue the independent full-history load.
        class RetiredPreview : RuntimeException()
        val restored = try {
            if (previewGeneration() != previewLease) null else
                replayCache?.readPreview(previewTarget.positionMs, nativeRequested(), previewTarget, latestPlayhead = playhead) {
                    loadJob.ensureActive()
                    if (previewGeneration() != previewLease) throw RetiredPreview()
                }
        } catch (_: RetiredPreview) { null }
        restored?.let { preview ->
            // The worker owns the expensive geometry index. Recheck both the lease and clock
            // on the UI thread, since a seek or clock correction can retire either panel.
            val geometry = withContext(Dispatchers.Default){TrackGeometry(preview.outline).also{if(nativeRequested())it.prepareNativeCircuit()}}
            val queuedAt = android.os.SystemClock.elapsedRealtime()
            var enteredMainAt = 0L
            var coveredMap = false
            var coveredTower = false
            val result = withContext(Dispatchers.Main) {
                enteredMainAt = android.os.SystemClock.elapsedRealtime()
                loadJob.ensureActive()
                val latest = playhead() ?: previewTarget
                if (previewGeneration() != previewLease || latest.previewGeneration != previewLease)
                    return@withContext "retired"
                val covered = preview.previewAt(latest.utcAt(preview.startUtc)) ?: return@withContext "outside-window"
                val coveredGeometry = if (covered.outline === preview.outline) geometry else TrackGeometry(covered.outline)
                val accepted = onPartial(covered.partial(coveredGeometry).apply {
                    publicationStage = ReplayTimingStage.SAVED_WINDOW
                    positionsIndexed=false;towerIndexed=false
                    previewTowerFromUtc = covered.previewTowerFromUtc ?: firstTrackUtc
                    towerThroughUtc = covered.previewTowerThroughUtc ?: lastTrackUtc ?: Long.MIN_VALUE
                })
                if (accepted) {
                    coveredMap = covered.tracks.isNotEmpty()
                    coveredTower = covered.laps.isNotEmpty()
                    "offered"
                } else "declined"
            }
            if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorTiming",
                "trace=$traceId replayPreview=$result lease=$previewLease map=$coveredMap tower=$coveredTower " +
                    "queuedAtMs=$queuedAt enteredMainAtMs=$enteredMainAt returnedAtMs=${android.os.SystemClock.elapsedRealtime()}")
            if (result == "offered") progress("Replay startup snapshot hit · ${android.os.SystemClock.elapsedRealtime() - previewStarted}ms")
        }
        val cacheStarted = android.os.SystemClock.elapsedRealtime()
        val cached = replayCache?.read(nativeRequested()) { loadJob.ensureActive() }
            ?.takeIf { it.tracks.isNotEmpty() && it.laps.isNotEmpty() }
        progress(
            "Replay index ${if (cached == null) "miss" else "hit"} · " +
                "${android.os.SystemClock.elapsedRealtime() - cacheStarted}ms"
        )
        val core = cached ?: loadCore()
        val path = core.path
        val type = core.type
        val drivers = core.drivers
        val built = core.tracks
        val streamStart = core.startUtc
        val laps = core.laps
        val states = core.states
        var outline = core.outline
        // Publish the traced map immediately. Optional external circuit lookup may provide a
        // better outline/corner labels, but it must not hold up a usable map or timing tower.
        val coreGeometry = withContext(Dispatchers.Default){TrackGeometry(core.outline).also{if(nativeRequested())it.prepareNativeCircuit()}}
        val partialCore = core.partial(coreGeometry)
        val readyAt = android.os.SystemClock.elapsedRealtime()
        var enteredMainAt = 0L
        withContext(Dispatchers.Main) {
            enteredMainAt = android.os.SystemClock.elapsedRealtime()
            onPartial(partialCore)
        }
        if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorTiming",
            "trace=$traceId replayCore=offered cacheHit=${cached != null} readyAtMs=$readyAt enteredMainAtMs=$enteredMainAt returnedAtMs=${android.os.SystemClock.elapsedRealtime()}")

        if (cached == null && replayCache != null && core.outline.size >= 8 &&
            core.tracks.isNotEmpty() && core.laps.isNotEmpty()
        ) launch {
            val writeJob = kotlin.coroutines.coroutineContext
            val started = android.os.SystemClock.elapsedRealtime()
            val saved = replayCache.write(core) { writeJob.ensureActive() }
            progress("Replay index ${if (saved) "saved" else "write failed"} · ${android.os.SystemClock.elapsedRealtime() - started}ms")
        }

        val isRace = type.contains("Race", ignoreCase = true)
        val metadataIo = Dispatchers.IO.limitedParallelism(4)
        fun topic(name: String) = async(metadataIo) { fetchOptionalStage(path + name) }
        val weatherTask = topic("WeatherData.jsonStream")
        val statusTask = topic("SessionStatus.jsonStream")
        val controlTask = topic("RaceControlMessages.jsonStream")
        val sessionInfoTask = topic("SessionInfo.json")
        val flagsTask = topic("TrackStatus.jsonStream")
        val tyresTask = topic("TimingAppData.jsonStream")
        val radioTask = topic("TeamRadio.jsonStream")
        val lapCountTask = if (isRace) topic("LapCount.jsonStream") else null
        val clockTask = topic("ExtrapolatedClock.jsonStream")
        val overtakeTask = if (overtakesRequested && (isRace || type.equals("Sprint", true))) async(metadataIo) {
            val index = fetchOptionalStage(path + "Index.json")
            val stream = index?.let { runCatching { OvertakeProvider.archivePath(JSONObject(it)) }.getOrNull() }
            stream?.let { fetchOptionalStage(path + it) }?.let(OvertakeProvider::archive).orEmpty()
        } else null

        progress("Loading circuit outline and corner metadata…")
        val circuitStarted = android.os.SystemClock.elapsedRealtime()
        val circuit = circuitTask.await()
        progress("Circuit metadata ${if (circuit == null) "unavailable" else "loaded"} · ${android.os.SystemClock.elapsedRealtime() - circuitStarted}ms")
        val corners = circuit?.corners.orEmpty()
        if (outline.size < 8 && (circuit?.outline?.size ?: 0) >= 8) outline = circuit!!.outline
        val finalGeometry = if (outline === core.outline) coreGeometry else withContext(Dispatchers.Default){
            TrackGeometry(outline).also{if(nativeRequested())it.prepareNativeCircuit()}
        }
        if (circuit != null && (corners.isNotEmpty() || outline !== core.outline)) {
            publish(
                SessionTiming(
                    type = type,
                    drivers = drivers,
                    tracks = built,
                    states = states,
                    outline = outline,
                    hasStartFinish = core.hasStartFinish,
                    corners = corners,
                    geometry = finalGeometry,
                    startUtcMs = streamStart,
                    circuitKey = ref.circuitKey,
                    laps = laps,
                    radioBase = BASE + path,
                ).apply {
                    archivePartial = true
                    positionsIndexed = partialCore.positionsIndexed
                    towerIndexed = partialCore.towerIndexed
                }
            )
        }

        progress(
            if (outline.size >= 8) "Loading optional race details…"
            else "Timing tower data is loaded, but F1 has not provided a usable circuit outline for the map…"
        )
        val supplementalTimingPool = SpeedTimestampPool(nativeRequested())
        val weather = weatherTask.await()?.let {
            runCatching { WeatherParser.parse(it, streamStart) }.getOrNull()
        }?.compact(supplementalTimingPool) ?: WeatherLog.NONE
        val started = statusTask.await()?.let {
            runCatching { parseSessionStarted(it, streamStart) }.getOrNull()
        }
        val control = controlTask.await()
        // Restart times come in the track's local time; the session's offset from GMT turns them to UTC.
        val gmtOffset = sessionInfoTask.await()?.let {
            runCatching { JSONObject(it).optString("GmtOffset") }.getOrNull()
        }
        val rulings = summarizeControl(control.orEmpty(), streamStart, gmtOffset, restrictions = true) {
            loadJob.ensureActive()
        }
        val chequered = rulings.chequered
        val flags = TrackFlags(
            rulings.sectors,
            flagsTask.await()?.let {
                runCatching { parseTrackStatus(it, streamStart) }.getOrDefault(emptyList())
            }.orEmpty(),
            rulings.safetyCar,
            rulings.resumptions,
            rulings.red,
        )
        val tyres = tyresTask.await()?.let {
            try { TyreParser.parse(it, streamStart) { loadJob.ensureActive() } }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        }.orEmpty().mapValues { it.value.compact(supplementalTimingPool) }
        val radio = radioTask.await()?.let {
            runCatching { parseRadio(it) }.getOrDefault(emptyList())
        }.orEmpty()
        android.util.Log.i("GrandVisorRadio", "archive radio for $path: ${radio.size} clips")
        val totalLaps = lapCountTask?.await()?.let { runCatching { parseTotalLaps(it) }.getOrNull() }
        val clock = clockTask.await()?.let { runCatching { parseClock(it, streamStart) }.getOrNull() }.orEmpty()
        val grid = if (isRace && core.hasStartFinish) findGrid(finalGeometry, built, chequered) else null

        SessionTiming(
            type = type,
            drivers = drivers,
            tracks = built,
            states = states,
            outline = outline,
            hasStartFinish = core.hasStartFinish,
            corners = corners,
            startUtcMs = streamStart,
            circuitKey = ref.circuitKey,
            startedUtc = grid?.lightsOutUtc ?: started,
            finishedUtc = chequered,
            laps = laps,
            radio = radio,
            radioBase = BASE + path,
            tyres = tyres,
            marshalSectors = circuit?.sectors.orEmpty(),
            flags = flags,
            totalLaps = totalLaps,
            geometry = finalGeometry,
            clock = SessionClock(clock, core.parts),
            weather = weather,
        ).also {
            it.startLine = grid?.startLine; it.overtakeHints = overtakeTask?.await().orEmpty()
            it.overtakeRestrictions = rulings.restrictions
            it.directorControl = rulings.director
        }
    }

    /** LapCount.jsonStream: the race distance, as last given (it can change when a race is shortened). */
    internal fun parseTotalLaps(stream: String): Int? =
        stream.lineSequence().mapNotNull { line ->
            if (line.length <= streamPrefixLength(line)) null
            else runCatching { JSONObject(line.substring(streamPrefixLength(line))) }.getOrNull()?.takeIf { it.has("TotalLaps") }?.optInt("TotalLaps")
        }.lastOrNull()?.takeIf { it > 0 }

    /** TeamRadio.jsonStream: each line adds Captures, as a list or as numbered entries. */
    internal fun parseRadio(stream: String): List<RadioClip> {
        val clips = mutableListOf<RadioClip>()
        stream.lineSequence().forEach { line ->
            if (line.length <= streamPrefixLength(line)) return@forEach
            runCatching { JSONObject(line.substring(streamPrefixLength(line))) }.getOrNull()?.let { addRadio(it, clips) }
        }
        return clips.sortedBy { it.utc }
    }

    internal fun addRadio(json: JSONObject, into: MutableList<RadioClip>) {
        val captures = json.opt("Captures")
        val list = when (captures) {
            is org.json.JSONArray -> (0 until captures.length()).mapNotNull { captures.optJSONObject(it) }
            is JSONObject -> captures.keys().asSequence().mapNotNull { captures.optJSONObject(it) }.toList()
            else -> emptyList()
        }
        list.forEach { c ->
            val utc = c.optString("Utc").let { if (it.isNotEmpty() && !it.endsWith("Z")) it + "Z" else it }
            val time = runCatching { Instant.parse(utc).toEpochMilli() }.getOrNull() ?: return@forEach
            val path = c.optString("Path").ifEmpty { return@forEach }
            if (into.none { it.path == path }) into += RadioClip(time, c.optString("RacingNumber"), path)
        }
    }

    /** The first time the session status went to Started (for a race, the formation lap). */
    internal fun parseSessionStarted(stream: String, streamStart: Long): Long? {
        stream.lineSequence().forEach { line ->
            if (line.length <= streamPrefixLength(line)) return@forEach
            val status = runCatching { JSONObject(line.substring(streamPrefixLength(line))).optString("Status") }.getOrNull()
            if (status == "Started") return streamStart + offsetMs(line)
        }
        return null
    }

    internal data class ControlSummary(
        val chequered: Long?, val sectors: List<SectorFlag>, val safetyCar: List<Long>,
        val resumptions: List<Resumption>, val red: List<Pair<Long, Long>>,
        val restrictions: List<OvertakeRestriction>,
        val director: List<DirectorControlEvent>,
    )

    internal fun summarizeControl(stream: String, start: Long, offset: String?, restrictions: Boolean,
                                  checkActive: () -> Unit = {}): ControlSummary {
        val messages = try { controlMessages(stream, start, checkActive) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { emptyList() }
        checkActive()
        return ControlSummary(
            runCatching { parseChequered(messages) }.getOrNull(),
            runCatching { parseSectorFlags(messages) }.getOrDefault(emptyList()),
            runCatching { parseSafetyCarIn(messages) }.getOrDefault(emptyList()),
            offset?.let { runCatching { parseResumptions(messages, it) }.getOrNull() }.orEmpty(),
            runCatching { parseRedFlags(messages) }.getOrDefault(emptyList()),
            if (restrictions) runCatching { parseOvertakeRestrictions(messages) }.getOrDefault(emptyList()) else emptyList(),
            messages.mapNotNull { (message, utc) -> directorControlEvent(message, utc) }.distinct().sortedBy { it.utc },
        )
    }

    /** Race control's messages, each with its time (UTC ms), oldest first. */
    private fun controlMessages(stream: String, streamStart: Long, checkActive: () -> Unit = {}): List<Pair<JSONObject, Long>> {
        val out = mutableListOf<Pair<JSONObject, Long>>()
        stream.lineSequence().forEachIndexed { lineIndex, line ->
            if (lineIndex % 1024 == 0) checkActive()
            if (line.length <= streamPrefixLength(line)) return@forEachIndexed
            val messages = runCatching { JSONObject(line.substring(streamPrefixLength(line))).opt("Messages") }.getOrNull() ?: return@forEachIndexed
            val list = when (messages) {
                is org.json.JSONArray -> (0 until messages.length()).mapNotNull {
                    if (it % 1024 == 0) checkActive()
                    messages.optJSONObject(it)
                }
                is JSONObject -> messages.keys().asSequence().mapIndexedNotNull { i, key ->
                    if (i % 1024 == 0) checkActive()
                    messages.optJSONObject(key)
                }.toList()
                else -> emptyList()
            }
            list.forEachIndexed { i, m ->
                if (i % 1024 == 0) checkActive()
                // Utc comes with or without a zone; without one it's UTC anyway.
                val utc = timingInstantMs(m.optString("Utc"))
                    ?: runCatching { Math.addExact(streamStart, offsetMs(line)) }.getOrNull()
                if (utc != null) out += m to utc
            }
        }
        // Timing feeds can be batched out of order. Sort before reducing
        // red/green intervals, preserving archive order for equal timestamps.
        out.sortBy { it.second }
        return out
    }

    /** Explicit position-related rulings are a conservative veto, not proof
     * of a pass. Ordinary time penalties are not automatically passes either. */
    internal fun parseOvertakeRestrictions(stream:String,streamStart:Long):List<OvertakeRestriction> =
        parseOvertakeRestrictions(controlMessages(stream, streamStart))

    private fun parseOvertakeRestrictions(messages: List<Pair<JSONObject, Long>>): List<OvertakeRestriction> =
        messages.mapNotNull{(m,utc)->
            val message=m.optString("Message").uppercase(java.util.Locale.ROOT)
            if(listOf("GIVE BACK","GIVE THE POSITION","RETURN THE POSITION","POSITION PENALTY",
                "DROP OF","DISQUALIFIED","TIMING CORRECTION","CLASSIFICATION CORRECTION").none{message.contains(it)})return@mapNotNull null
            val explicit=m.optString("RacingNumber").takeIf{it.matches(Regex("[0-9]{1,3}"))}
            val car=explicit?:Regex("""\bCAR\s+([0-9]{1,3})\b""").find(message)?.groupValues?.get(1)
            OvertakeRestriction(utc,car)
        }.distinct().sortedBy{it.utc}

    /** The last chequered flag in race control's messages. */
    internal fun parseChequered(stream: String, streamStart: Long): Long? =
        parseChequered(controlMessages(stream, streamStart))

    private fun parseChequered(messages: List<Pair<JSONObject, Long>>): Long? =
        messages.lastOrNull { it.first.optString("Flag") == "CHEQUERED" }?.second

    /**
     * Yellows and clears in single marshal sectors ("DOUBLE YELLOW IN TRACK SECTOR 10"), and
     * "TRACK CLEAR", which clears them all.
     */
    internal fun parseSectorFlags(stream: String, streamStart: Long): List<SectorFlag> =
        parseSectorFlags(controlMessages(stream, streamStart))

    private fun parseSectorFlags(messages: List<Pair<JSONObject, Long>>): List<SectorFlag> =
        messages.mapNotNull { (m, utc) ->
            val scope = m.optString("Scope")
            when (m.optString("Flag")) {
                "YELLOW" -> m.optInt("Sector", 0).takeIf { scope == "Sector" && it > 0 }?.let { SectorFlag(utc, it, 1) }
                "DOUBLE YELLOW" -> m.optInt("Sector", 0).takeIf { scope == "Sector" && it > 0 }?.let { SectorFlag(utc, it, 2) }
                "CLEAR", "GREEN" -> when (scope) {
                    "Sector" -> m.optInt("Sector", 0).takeIf { it > 0 }?.let { SectorFlag(utc, it, 0) }
                    "Track" -> SectorFlag(utc, 0, 0)
                    else -> null
                }
                else -> null
            }
        }.sortedBy { it.utc }

    /**
     * Each red flag from race control, until the next green light, chequered flag or session
     * (re)start; open-ended while it's still out.
     */
    internal fun parseRedFlags(stream: String, streamStart: Long): List<Pair<Long, Long>> =
        parseRedFlags(controlMessages(stream, streamStart))

    private fun parseRedFlags(messages: List<Pair<JSONObject, Long>>): List<Pair<Long, Long>> {
        val out = mutableListOf<Pair<Long, Long>>()
        var since: Long? = null
        messages.forEach { (m, utc) ->
            val flag = m.optString("Flag")
            // Not "TRACK CLEAR": race control sends that while the session is still stopped (Spa 2026, Q3).
            val green = flag == "GREEN" || flag == "CHEQUERED" ||
                (m.optString("Category") == "SessionStatus" && m.optString("Message").contains("STARTED"))
            when {
                flag == "RED" -> if (since == null) since = utc
                green -> since?.let { out += it to utc; since = null }
            }
        }
        since?.let { out += it to Long.MAX_VALUE }
        return out
    }

    /** When race control said "SAFETY CAR IN THIS LAP". */
    internal fun parseSafetyCarIn(stream: String, streamStart: Long): List<Long> =
        parseSafetyCarIn(controlMessages(stream, streamStart))

    private fun parseSafetyCarIn(messages: List<Pair<JSONObject, Long>>): List<Long> =
        messages
            .filter { (m, _) -> m.optString("Category") == "SafetyCar" && m.optString("Message").contains("IN THIS LAP") }
            .map { it.second }

    /**
     * Announced restarts: "Q3 WILL RESUME AT 17:04", "RACE WILL RESUME AT 15:42", "SQ2 WILL START
     * AT 17:08", "ESTIMATED TIME OF SQ1 RESUMPTION - 16:59". Times are the track's local time;
     * [gmtOffset] ("02:00:00") is the session's offset from GMT.
     */
    internal fun parseResumptions(stream: String, streamStart: Long, gmtOffset: String): List<Resumption> =
        parseResumptions(controlMessages(stream, streamStart), gmtOffset)

    private fun parseResumptions(messages: List<Pair<JSONObject, Long>>, gmtOffset: String): List<Resumption> {
        val zone = parseOffset(gmtOffset)
        return messages.mapNotNull { (m, utc) ->
            val text = m.optString("Message").uppercase()
            WILL_AT.find(text)?.groupValues?.let { g -> return@mapNotNull resumption(utc, zone, g[1], g[2], g[3], g[4]) }
            ESTIMATED.find(text)?.groupValues?.let { g ->
                return@mapNotNull resumption(utc, zone, g[1], if (g[2] == "RESUMPTION") "RESUME" else "START", g[3], g[4])
            }
            null
        }
    }

    /** One announcement as a [Resumption]: the next time it's [h]:[min] at the track after it was made. */
    private fun resumption(utc: Long, zone: java.time.ZoneOffset, who: String, verb: String, h: String, min: String): Resumption? {
        val said = java.time.Instant.ofEpochMilli(utc).atOffset(zone)
        var at = said.withHour(h.toIntOrNull() ?: return null).withMinute(min.toIntOrNull() ?: return null).withSecond(0).withNano(0)
        if (at.isBefore(said.minusHours(1))) at = at.plusDays(1)
        val name = who.removePrefix("THE ").trim().let { w ->
            if (w.matches(Regex("""S?Q\d"""))) w else w.lowercase().replaceFirstChar { it.uppercase() }
        }
        val action = when (verb) {
            "RESUME" -> "resumes"
            "RESTART" -> "restarts"
            else -> "starts"
        }
        return Resumption(utc, at.toInstant().toEpochMilli(), "$name $action")
    }

    /** TrackStatus.jsonStream: the whole track's status code as it changes. */
    internal fun parseTrackStatus(stream: String, streamStart: Long): List<Pair<Long, Int>> =
        stream.lineSequence().mapNotNull { line ->
            if (line.length <= streamPrefixLength(line)) return@mapNotNull null
            val code = runCatching { JSONObject(line.substring(streamPrefixLength(line))).optString("Status").toInt() }.getOrNull()
                ?: return@mapNotNull null
            streamStart + offsetMs(line) to code
        }.toList()

    /**
     * ExtrapolatedClock.jsonStream: lines of Utc, Remaining ("00:17:59") and Extrapolating, any of
     * which a line can leave out. Without Remaining, the clock reads what it had counted down to.
     */
    internal fun parseClock(stream: String, streamStart: Long): List<SessionClock.Mark> {
        val marks = mutableListOf<SessionClock.Mark>()
        stream.lineSequence().forEach { line ->
            if (line.length <= streamPrefixLength(line)) return@forEach
            val json = runCatching { JSONObject(line.substring(streamPrefixLength(line))) }.getOrNull() ?: return@forEach
            val utc = json.optString("Utc").takeIf { it.isNotEmpty() }
                ?.let { text -> runCatching { java.time.Instant.parse(if (text.endsWith("Z")) text else text + "Z").toEpochMilli() }.getOrNull() }
                ?: (streamStart + offsetMs(line))
            val last = marks.lastOrNull()
            val remaining = json.optString("Remaining").takeIf { it.isNotEmpty() }?.let(::clockMs)
                ?: last?.let { if (it.running) (it.remainingMs - (utc - it.utc)).coerceAtLeast(0) else it.remainingMs }
                ?: return@forEach
            val running = if (json.has("Extrapolating")) json.optBoolean("Extrapolating") else last?.running ?: false
            marks += SessionClock.Mark(utc, remaining, running)
        }
        return marks.sortedBy { it.utc }
    }

    /** "00:17:59" in ms. */
    private fun clockMs(text: String): Long? {
        val parts = text.split(":").map { it.toDoubleOrNull() ?: return null }
        if (parts.size != 3) return null
        return ((parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000).toLong()
    }

    /** Which part of qualifying is running, as TimingData says when it changes. */
    internal fun parseParts(stream: String, streamStart: Long): List<Pair<Long, Int>> =
        parseParts(stream.lineSequence(), streamStart)

    private fun parseParts(lines: Sequence<String>, streamStart: Long): List<Pair<Long, Int>> =
        lines.mapNotNull { line ->
            if (!line.contains("\"SessionPart\"") || line.length <= streamPrefixLength(line)) return@mapNotNull null
            val part = SESSION_PART.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            streamStart + offsetMs(line) to part
        }.toList()

    internal class Grid(val startLine: Float, val lightsOutUtc: Long)

    /**
     * Finds a race's grid from the cars themselves. Before the start the field sits still near the
     * line twice: on the grid before the formation lap, then again after it, just before lights
     * out. The second stop gives both the start (its front car is on pole, the line a few metres
     * ahead) and the moment of lights out (when it ends). Stops after the chequered flag
     * ([before]) don't count: that's parc fermé.
     */
    internal fun findGrid(geometry: TrackGeometry, tracks: Map<String, DriverTrack>, before: Long?): Grid? {
        if (!geometry.length.isFinite() || geometry.length <= 0f || tracks.size < GRID_CARS) return null
        val valid = tracks.values.filter { it.n > 1 && it.endMs >= it.startMs &&
            it.endMs - it.startMs in STILL_MS..SESSION_SPAN_MS }
        if (valid.size < GRID_CARS) return null
        // No stop can qualify until twelve histories have begun. Empty
        // tracks must not turn a one-hour grid scan into decades of probes.
        val first = valid.map { it.startMs }.sorted()[GRID_CARS - 1]
        val from = first + STILL_MS
        val to = minOf(before ?: Long.MAX_VALUE, valid.maxOf { it.endMs },
            first.coerceAtMost(Long.MAX_VALUE - SESSION_SPAN_MS) + SESSION_SPAN_MS)
        // Each stop: first moment, last moment, and its front car's lap fraction at the last moment.
        val stops = mutableListOf<Triple<Long, Long, Float>>()
        var t = from
        while (t <= to) {
            var count = 0
            var front = -Float.MAX_VALUE
            for (track in valid) {
                val now = track.at(t) ?: continue
                val earlier = track.at(t - STILL_MS) ?: continue
                if (!now.first.isFinite() || !now.second.isFinite() ||
                    !earlier.first.isFinite() || !earlier.second.isFinite()) continue
                if (hypot(now.first - earlier.first, now.second - earlier.second) > STILL_UNITS) continue
                var s = geometry.progress(now.first, now.second)
                if (!s.isFinite()) continue
                if (s > 0.5f) s -= 1f
                if (s < -GRID_ZONE || s > GRID_ZONE / 2) continue
                count++
                if (s > front) front = s
            }
            if (count >= GRID_CARS) {
                val last = stops.lastOrNull()
                if (last == null || t - last.second > MOVING_MS) stops += Triple(t, t, front)
                else stops[stops.lastIndex] = Triple(last.first, t, front)
            }
            // Two stops and the field long gone: the race is under way.
            if (stops.size >= 2 && t - stops[1].second > MOVING_MS * 2) break
            if (to - t < STEP_MS) break
            t += STEP_MS
        }
        val stop = stops.getOrNull(1) ?: stops.firstOrNull() ?: return null
        if (stop.second > Long.MAX_VALUE - STEP_MS / 2) return null
        return Grid(
            startLine = (stop.third + POLE_TO_LINE_UNITS / geometry.length).mod(1f),
            lightsOutUtc = stop.second + STEP_MS / 2,
        )
    }

    /**
     * Where cars were when their lap count ticked over, pinned to the outline. The busiest spot
     * wins, so pit-lane crossings and timing lag don't drag it off the line.
     */
    internal fun findStartFinish(
        outline: FloatArray,
        crossings: List<Pair<String, Long>>,
        tracks: Map<String, DriverTrack>,
    ): Int? {
        if (outline.size < 8) return null
        val geometry = TrackGeometry(outline)
        val n = outline.size / 2
        val counts = IntArray(n)
        var found = 0
        crossings.forEach { (number, time) ->
            val (x, y) = tracks[number]?.at(time) ?: return@forEach
            counts[geometry.nearestIndex(x, y)]++
            found++
        }
        if (found < 5) return null
        // Busiest stretch of 7 points, then its busiest point (else ties pick the stretch's start).
        var best = 0
        var bestScore = -1L
        for (i in 0 until n) {
            var c = 0
            for (k in -3..3) c += counts[(i + k + n) % n]
            val score = c * 100_000L + counts[i]
            if (score > bestScore) { bestScore = score; best = i }
        }
        return best
    }

    /** The same loop, starting at point [index]. */
    internal fun startAt(outline: FloatArray, index: Int): FloatArray {
        val n = outline.size / 2
        return FloatArray(outline.size) { i -> outline[((i / 2 + index) % n) * 2 + i % 2] }
    }

    /**
     * The circuit's outline (x0,y0,x1,y1,...), numbered corners and marshal sectors, from
     * MultiViewer's public circuit data, which uses the same coordinates as F1's position feed.
     * Sent without the F1 token: it's a third party. The outline doesn't start at the line; a
     * live session needs it before any car has done a lap to trace one from.
     */
    internal fun fetchCircuit(circuitKey: Int, year: Int): Circuit? {
        val conn = URL("https://api.multiviewer.app/api/v1/circuits/$circuitKey/$year").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", userAgent)
            if (conn.responseCode >= 400) return null
            val json = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use {
                readTimingTextBounded(it, MAX_TIMING_METADATA_CHARS)
            })
            val xs = json.optJSONArray("x")
            val ys = json.optJSONArray("y")
            val outline = if (xs != null && ys != null && xs.length() == ys.length()) {
                FloatArray(xs.length() * 2) { i -> (if (i % 2 == 0) xs else ys).optDouble(i / 2).toFloat() }
            } else FloatArray(0)
            fun points(key: String): List<Corner> {
                val list = json.optJSONArray(key) ?: return emptyList()
                return (0 until list.length()).mapNotNull { i ->
                    val c = list.getJSONObject(i)
                    val p = c.optJSONObject("trackPosition") ?: return@mapNotNull null
                    Corner(c.optInt("number"), p.optDouble("x").toFloat(), p.optDouble("y").toFloat())
                }
            }
            return Circuit(outline, points("corners"), points("marshalSectors"))
        } finally {
            conn.disconnect()
        }
    }

    internal fun exactArchiveSession(sessionKey: Int, index: JSONObject): Pair<String, String>? {
        if (sessionKey <= 0) return null
        val meetings = index.getJSONArray("Meetings")
        val matches = mutableSetOf<Pair<String, String>>()
        for (i in 0 until meetings.length()) {
            val sessions = meetings.getJSONObject(i).getJSONArray("Sessions")
            for (j in 0 until sessions.length()) {
                val session = sessions.getJSONObject(j)
                val path = session.optString("Path")
                if (session.optInt("Key") == sessionKey && path.isNotBlank())
                    matches += path to session.optString("Type")
            }
        }
        return matches.singleOrNull()
    }

    /** Finds the session's archive path by F1's session key, else by meeting and session name. */
    internal fun findSession(ref: SessionRef, watchedUtc: Long?, index: JSONObject,
                             probeUnlisted: Boolean = true): Pair<String, String> {
        val lookupUtc = archiveLookupTime(watchedUtc, ref.sessionStartUtcMs)
        val meetings = index.getJSONArray("Meetings")
        val exactMatches = mutableSetOf<Pair<String, String>>()
        val byName = mutableSetOf<Pair<String, String>>()
        var byNameLength = 0
        // The meeting's sessions with their start times, for when the name doesn't say which;
        // and its folder and time zone, to look for a session the index doesn't list yet.
        val meetingSessions = mutableListOf<Pair<Long, Pair<String, String>>>()
        var meetingFolder: String? = null
        var meetingOffset: String? = null
        val circuitTimeMatches = mutableListOf<Pair<String, String>>()
        val normalizedMeeting = timingArchiveName(ref.meetingName)
        for (i in 0 until meetings.length()) {
            val meeting = meetings.getJSONObject(i)
            val sameMeeting = meeting.optInt("Key") == ref.meetingKey ||
                normalizedMeeting.isNotEmpty() && timingArchiveName(meeting.optString("Name")) == normalizedMeeting
            val sameCircuit = ref.circuitKey != null && meeting.optJSONObject("Circuit")?.optInt("Key") == ref.circuitKey
            val sessions = meeting.getJSONArray("Sessions")
            for (j in 0 until sessions.length()) {
                val session = sessions.getJSONObject(j)
                val path = session.optString("Path")
                if (path.isEmpty()) continue
                val found = path to session.optString("Type")
                if (ref.sessionKey != null && ref.sessionKey > 0 && session.optInt("Key") == ref.sessionKey)
                    exactMatches += found
                val start = sessionStartUtc(session)
                // Some catalogue editions use a different meeting/session key.
                // Require a circuit match and the scheduled start of this exact session.
                if (sameCircuit && start != null && ref.sessionStartUtcMs?.let { abs(it - start) <= 60_000L } == true)
                    circuitTimeMatches += found
                if (sameMeeting) {
                    start?.let { meetingSessions += it to found }
                    meetingFolder = path.split('/').take(2).joinToString("/", postfix = "/")
                    meetingOffset = session.optString("GmtOffset").ifEmpty { null }
                }
                val name = session.optString("Name")
                // "Sprint Qualifying" also contains "Qualifying"; keep the longest matching name.
                if (sameMeeting && name.isNotBlank() && name.length >= byNameLength &&
                    ref.title.contains(name,ignoreCase = true)) {
                    if (name.length > byNameLength) byName.clear()
                    byName += found
                    byNameLength = name.length
                }
            }
        }
        exactMatches.singleOrNull()?.let { return it }
        val matchingIdentity = if (exactMatches.isEmpty()) circuitTimeMatches.distinct()
            else circuitTimeMatches.distinct().filter(exactMatches::contains)
        matchingIdentity.singleOrNull()?.let { return it }
        if (exactMatches.size > 1 || matchingIdentity.size > 1 || byName.size > 1)
            throw TimingSessionMappingException(ambiguous = true)
        byName.singleOrNull()?.let { return it }
        // F1 TV's live broadcasts (and their replays straight after) are titled with just the
        // event, with no session key: take the weekend's session that had started by the time
        // the video was broadcast, the latest such.
        if (lookupUtc != null) {
            fun recent(start: Long) = start <= lookupUtc + SESSION_SLACK_MS && lookupUtc - start < SESSION_SPAN_MS
            meetingSessions.filter { recent(it.first) }.maxByOrNull { it.first }?.let { return it.second }
            // Just finished: the index can lag well behind. Sessions live in predictable
            // folders, so look for that day's under the weekend's folder.
            val folder = meetingFolder
            if (probeUnlisted && folder != null) {
                val zone = parseOffset(meetingOffset ?: "00:00:00")
                val day = java.time.Instant.ofEpochMilli(lookupUtc).atOffset(zone).toLocalDate()
                var probeFailure: Exception? = null
                SESSION_FOLDERS.mapNotNull { name ->
                    val path = "$folder${day}_$name/"
                    val info = try {
                        JSONObject(fetch(path + "SessionInfo.json"))
                    } catch (e: TimingArchiveHttpException) {
                        if (e.status in setOf(401, 403, 429)) throw e
                        if (e.status != 404 && e.status != 410) probeFailure = e
                        return@mapNotNull null
                    } catch (e: IOException) {
                        probeFailure = e
                        return@mapNotNull null
                    } catch (e: org.json.JSONException) {
                        if (probeFailure == null) probeFailure = e
                        return@mapNotNull null
                    }
                    sessionStartUtc(info)?.let { it to (path to info.optString("Type")) }
                }.filter { recent(it.first) }.maxByOrNull { it.first }?.let { return it.second }
                probeFailure?.let { throw it }
            }
        }
        throw TimingSessionMappingException(ambiguous = false, awaitingClock = lookupUtc == null)
    }

    private fun timingArchiveName(name: String): String = java.text.Normalizer
        .normalize(name, java.text.Normalizer.Form.NFD)
        .lowercase(java.util.Locale.ROOT)
        .filter(Char::isLetterOrDigit)

    /** A session's start in UTC: the archive gives local time plus its offset from GMT. */
    private fun sessionStartUtc(session: JSONObject): Long? = runCatching {
        val local = java.time.LocalDateTime.parse(session.getString("StartDate"))
        local.toInstant(parseOffset(session.optString("GmtOffset", "00:00:00"))).toEpochMilli()
    }.getOrNull()

    /** "-05:00:00" to a zone offset. */
    internal fun parseOffset(text: String): java.time.ZoneOffset {
        val negative = text.startsWith("-")
        val (h, m) = text.trimStart('-', '+').split(":").let { it[0].toInt() to it.getOrElse(1) { "0" }.toInt() }
        return java.time.ZoneOffset.ofHoursMinutes(if (negative) -h else h, if (negative) -m else m)
    }

    internal fun parseDrivers(json: JSONObject): Map<String, DriverInfo> {
        val result = mutableMapOf<String, DriverInfo>()
        json.keys().forEach { number ->
            val d = json.optJSONObject(number) ?: return@forEach
            val color = runCatching { Color.parseColor("#" + d.optString("TeamColour")) }.getOrDefault(Color.WHITE)
            result[number] = DriverInfo(
                number, d.optString("Tla", number), color,
                firstName = d.optString("FirstName"),
                lastName = d.optString("LastName"),
                team = d.optString("TeamName"),
            )
        }
        return result
    }

    internal data class PositionParseReport(
        val tracks: Map<String, TrackBuilder>,
        val inputRecords: Int,
        val decodedRecords: Int,
        val malformedRecords: Int,
        val positionSamples: Int,
        val streamStart: Long? = null,
    ) {
        val verifiedEmpty get() = tracks.isEmpty() && inputRecords > 0 &&
            decodedRecords == inputRecords && malformedRecords == 0
    }

    /** Same bounded production JNI decoder for archive and live records.
     * A declined record is passed untouched to the platform JSON parser. */
    internal class NativePositionRecordDecoder {
        private val words=LongArray(app.grandvisor.tiled.NativeHotPath.REPLAY_POSITION_WORDS)
        private val keys=arrayOfNulls<String>(1000)
        var acceptedRecords=0L
            private set
        var declinedRecords=0L
            private set
        data class Receipt(val samples:Int,val latest:Long)
        fun apply(decoded:String,tracks:MutableMap<String,TrackBuilder>,liveRolling:Boolean):Receipt? {
            if(!app.grandvisor.tiled.NativeHotPath.replayPositions(decoded,words)){declinedRecords++;return null}
            val samples=words[0].toInt();val rows=words[1].toInt()
            if(samples<0||rows !in 0..((words.size-3)/4)){declinedRecords++;return null}
            for(row in 0 until rows){
                val at=3+row*4
                val n=words[at+1].toInt()
                val key=keys[n]?:n.toString().also{keys[n]=it}
                tracks.getOrPut(key){TrackBuilder(liveRolling)}.add(words[at],
                    Float.fromBits(words[at+2].toInt()),Float.fromBits(words[at+3].toInt()))
            }
            acceptedRecords++
            return Receipt(samples,words[2])
        }
    }

    internal fun parsePositions(stream: String,liveRolling:Boolean=false): Map<String, TrackBuilder> =
        if(liveRolling)parsePositionLines(stream.lineSequence(),liveRolling=true).tracks
        else parsePositionsDetailed(stream).tracks

    internal fun parsePositionsDetailed(stream: String): PositionParseReport =
        parsePositionLines(stream.lineSequence())

    private fun parsePositionLines(
        lines: Sequence<String>,
        checkActive: () -> Unit = {},
        checkpoint: ((String) -> Unit)? = null,
        liveRolling:Boolean=false,
        onProgress: ((Map<String, TrackBuilder>) -> Unit)? = null,
    ): PositionParseReport {
        val starts = ArrayList<Long>(START_SAMPLES)
        val tracks = mutableMapOf<String, TrackBuilder>()
        var inputRecords = 0
        var decodedRecords = 0
        var malformedRecords = 0
        var positionSamples = 0
        var nativeRecords = 0
        val nativeDecoder=if(nativeRequested())NativePositionRecordDecoder()else null
        ArchiveInflater().use { inflater ->
            lines.forEach { raw ->
                checkActive()
                val line = raw.removePrefix("\uFEFF")
                val prefix = streamPrefixLength(line)
                if (line.length <= prefix) {
                    if (line.isNotBlank()) {
                        inputRecords++
                        malformedRecords++
                    }
                    return@forEach
                }
                inputRecords++
                if (inputRecords == 1 || inputRecords % 1024 == 0) {
                    checkpoint?.invoke("records=$inputRecords decoded=$decodedRecords malformed=$malformedRecords samples=$positionSamples cars=${tracks.size}")
                }
                val decoded = try {
                    inflater.decode(line.substring(prefix))
                } catch (_: Exception) {
                    malformedRecords++
                    return@forEach
                }
                val receipt=nativeDecoder?.apply(decoded,tracks,liveRolling)
                if(receipt!=null){
                    if(starts.size<START_SAMPLES&&receipt.latest!=Long.MIN_VALUE)
                        runCatching{receipt.latest-offsetMs(line)}.getOrNull()?.let(starts::add)
                    nativeRecords++
                    decodedRecords++
                    positionSamples+=receipt.samples
                    if(decodedRecords==1||decodedRecords%32==0)onProgress?.invoke(tracks)
                    return@forEach
                }
                val json = try {
                    JSONObject(decoded)
                } catch (_: Exception) {
                    malformedRecords++
                    return@forEach
                }
                val samples = json.optJSONArray("Position")
                if (samples == null) {
                    malformedRecords++
                    return@forEach
                }
                if (starts.size < START_SAMPLES) positionStart(line, samples)?.let(starts::add)
                decodedRecords++
                positionSamples += samples.length()
                addPositions(json, tracks, liveRolling)
                if (decodedRecords == 1 || decodedRecords % 32 == 0) onProgress?.invoke(tracks)
            }
        }
        if (nativeDecoder != null) checkpoint?.invoke("position decoder nativeRecords=$nativeRecords referenceRecords=${decodedRecords-nativeRecords}")
        return PositionParseReport(tracks, inputRecords, decodedRecords, malformedRecords, positionSamples,
            starts.sorted().let { it.getOrNull(it.size / 2) })
    }

    /**
     * A replay's car speeds. A large file, and only onboards show them, so it's read line by line
     * once one is on screen rather than holding up the map.
     */
    suspend fun loadSpeeds(base: String): Map<String, SpeedLog> = withContext(Dispatchers.IO) {
        open(base.removePrefix(BASE) + "CarData.z.jsonStream").bufferedReader().useLines { lines ->
            parseCarDataRecords(lines) { ensureActive() }
        }
    }

    /** Same native platform DEFLATE and CarData parser, one scratch owner for
     * the whole stream. The former per-record inflater repeatedly created
     * native zlib state, an 8 KiB scratch buffer and a growing output stream.
     * reset() isolates both valid and malformed consecutive records. */
    internal fun parseCarDataRecords(lines: Sequence<String>, checkActive: () -> Unit): Map<String, SpeedLog> {
        val cars = mutableMapOf<String, SpeedBuilder>()
        ArchiveInflater().use { inflater ->
            lines.forEach { line ->
                checkActive()
                val text = line.removePrefix("\uFEFF")
                val prefix = streamPrefixLength(text)
                if (text.length <= prefix) return@forEach
                runCatching { JSONObject(inflater.decode(text.substring(prefix))) }.getOrNull()
                    ?.let { addCarData(it, cars) }
            }
        }
        val timestampPool = SpeedTimestampPool(nativeRequested())
        return cars.mapValues {
            checkActive()
            it.value.build(timestampPool).also { _ -> it.value.retireArchiveBacking() }
        }
    }

    /** One decoded CarData message: channel 2 is speed (km/h), channel 3 is gear. */
    internal fun addCarData(json: JSONObject, cars: MutableMap<String, SpeedBuilder>,liveRolling:Boolean=false) {
        val entries = json.optJSONArray("Entries") ?: return
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val time = runCatching { Instant.parse(entry.optString("Utc")).toEpochMilli() }.getOrNull() ?: continue
            val list = entry.optJSONObject("Cars") ?: continue
            list.keys().forEach { number ->
                val channels = list.optJSONObject(number)?.optJSONObject("Channels")
                if (channels != null) {
                    val kmh = channels.optInt("2", -1).takeIf { it in 0..500 }
                    val gear = channels.optInt("3", -1).takeIf { it in 0..8 }
                    if (kmh != null || gear != null) cars.getOrPut(number) { SpeedBuilder(liveRolling) }.add(time, kmh, gear)
                }
            }
        }
    }

    /** One decoded Position message (archive line or live update) onto the cars' tracks. */
    internal fun addPositions(json: JSONObject, tracks: MutableMap<String, TrackBuilder>,liveRolling:Boolean=false) {
        val samples = json.optJSONArray("Position") ?: return
        for (i in 0 until samples.length()) {
            val sample = samples.optJSONObject(i) ?: continue
            val time = runCatching { Instant.parse(sample.getString("Timestamp")).toEpochMilli() }.getOrNull() ?: continue
            val entries = sample.optJSONObject("Entries") ?: continue
            entries.keys().forEach { number ->
                val e = entries.optJSONObject(number) ?: return@forEach
                if (e.optString("Status") == "OffTrack") return@forEach
                val x = e.optDouble("X").toFloat()
                val y = e.optDouble("Y").toFloat()
                if (x.isFinite() && y.isFinite()) tracks.getOrPut(number) { TrackBuilder(liveRolling) }.add(time, x, y)
            }
        }
    }

    /**
     * jsonStream lines carry an offset from the stream start; the heartbeat ties it to UTC. The
     * median of its first beats, so one odd beat can't move every time in the session.
     */
    internal fun parseStreamStart(stream: String): Long {
        val starts = stream.lineSequence().mapNotNull { line ->
            if (line.length <= streamPrefixLength(line)) return@mapNotNull null
            val utc = runCatching { JSONObject(line.substring(streamPrefixLength(line))).getString("Utc") }.getOrNull() ?: return@mapNotNull null
            runCatching { Instant.parse(utc).toEpochMilli() - offsetMs(line) }.getOrNull()
        }.take(START_SAMPLES).toList().sorted()
        if (starts.isEmpty()) throw TimingArchiveFormatException("The archive's heartbeat has no clock")
        return starts[starts.size / 2]
    }

    /**
     * The stream start the car positions imply: each line's latest sample time less the line's
     * offset (the line goes out a moment after its samples, so this runs a touch early).
     */
    internal fun positionsStreamStart(stream: String): Long? = positionsStreamStart(stream.lineSequence())

    internal fun positionsStreamStart(lines: Sequence<String>): Long? {
        val starts = lines.mapNotNull { line ->
            if (line.length <= streamPrefixLength(line)) return@mapNotNull null
            val json = runCatching { JSONObject(inflate(line.substring(streamPrefixLength(line)))) }.getOrNull() ?: return@mapNotNull null
            val samples = json.optJSONArray("Position") ?: return@mapNotNull null
            positionStart(line, samples)
        }.take(START_SAMPLES).toList().sorted()
        return if (starts.isEmpty()) null else starts[starts.size / 2]
    }

    private fun positionStart(line: String, samples: org.json.JSONArray): Long? {
        val latest = (0 until samples.length()).mapNotNull { i ->
            runCatching { Instant.parse(samples.getJSONObject(i).getString("Timestamp")).toEpochMilli() }.getOrNull()
        }.maxOrNull() ?: return null
        return runCatching { latest - offsetMs(line) }.getOrNull()
    }

    internal fun parseStates(stream: String, streamStart: Long): StateParse =
        RetainedLiveStates(streamStart, false).apply { append(stream) }.publish()

    /** Live arrival order and lap-count corrections intentionally retain the
     * legacy semantics, which differ from sorted replay's state reducer. */
    internal class RetainedLiveStates(private val streamStart: Long, private val nativeRequested: Boolean) {
        private val crossings = mutableListOf<Pair<String, Long>>()
        private val times = mutableMapOf<String, RollingTimingIndex>()
        private val values = mutableMapOf<String, MutableList<LapState>>()
        private val current = mutableMapOf<String, LapState>()
        private val laps = mutableMapOf<String, Int>()

        private val published = mutableMapOf<String, StateLog>()
        private var publishedCrossings = emptyList<Pair<String, Long>>()
        fun append(stream: String) {
            stream.lineSequence().forEach { line ->
                if (!hasStateFields(line) || line.length <= streamPrefixLength(line)) return@forEach
                val lines = runCatching { JSONObject(line.substring(streamPrefixLength(line))).optJSONObject("Lines") }.getOrNull()
                    ?: return@forEach
                val time = streamStart + streamOffsetMs(line)
                lines.keys().forEach { number ->
                    val d = lines.optJSONObject(number) ?: return@forEach
                    acceptDriver(number, replayFields(d), time)
                }
            }
        }
        /** A simple native envelope row has no state fields. When another
         * row in the same primary record carries them, live initializes its
         * unknown state exactly as the reference arrival-order reducer. */
        fun acceptDriver(number: String, d: ReplayTimingFields?, time: Long) {
            var state = current[number] ?: LapState.UNKNOWN
            val hasPit = d?.has("InPit") == true
            val inPit = d?.optBoolean("InPit") == true
            val pitOut = d?.optBoolean("PitOut") == true
            val knocked = d?.optBoolean("KnockedOut") == true
            val count = if (d?.has("NumberOfLaps") == true) d.optInt("NumberOfLaps", 0) else null
            val before = laps[number]
            val nativeState = if (nativeRequested && (before == null || before >= 0) &&
                (count == null || count >= 0)) {
                val flags = (if (hasPit) 1 else 0) or (if (inPit) 2 else 0) or
                    (if (pitOut) 4 else 0) or (if (knocked) 8 else 0)
                app.grandvisor.tiled.NativeHotPath.lapStateTransition(state.ordinal,
                    count ?: -1, before ?: -1, flags)
            } else -1
            if (nativeState in LapState.entries.indices) state = LapState.entries[nativeState]
            else {
                if (inPit) state = LapState.PIT
                if (pitOut || (hasPit && !inPit && state == LapState.PIT)) state = LapState.OUT_LAP
                if (before != null && count != null && count > before) {
                    state = when (state) {
                        LapState.OUT_LAP, LapState.COOL_DOWN -> LapState.PUSH
                        LapState.PUSH -> LapState.COOL_DOWN
                        else -> state
                    }
                }
                if (knocked) state = LapState.KNOCKED_OUT
            }
            if (count != null) {
                // Preserve live corrections, even when the count decreases.
                laps[number] = count
                if (before != null && count > before) crossings += number to time
            }
            if (state != current[number]) {
                current[number] = state
                times.getOrPut(number) { RollingTimingIndex(nativeRequested) } += time
                published.remove(number)
                values.getOrPut(number) { mutableListOf() }.add(state)
            }
        }
        companion object {
            fun hasStateFields(line: String): Boolean = line.contains("\"InPit\"") ||
                line.contains("\"PitOut\"") || line.contains("\"NumberOfLaps\"") ||
                line.contains("\"KnockedOut\"")
        }
        fun publish(): StateParse {
            val pool = SpeedTimestampPool(nativeRequested)
            if (publishedCrossings.size != crossings.size) publishedCrossings = crossings.toList()
            return StateParse(times.mapValues { (number, t) ->
                published.getOrPut(number) { StateLog(t.freeze(pool), values.getValue(number).toTypedArray()) }
            }, publishedCrossings)
        }
    }

    /**
     * Traces the circuit from one lap: from a point on track, follow a car until it comes back
     * to the same spot. The shortest such loop across a few cars is a clean racing line, not a
     * trip through the pit lane.
     */
    internal fun traceOutline(tracks: List<TrackBuilder>, checkActive: () -> Unit = {}): FloatArray =
        traceBest(tracks, checkActive, { it.size }) { track, start -> track.loopFrom(start, checkActive) }

    internal fun tracePublished(tracks: Collection<DriverTrack>): FloatArray =
        traceBest(tracks, {}, { it.n }) { track, start ->
            traceLoop(track.n, start, {}, { track.timeline[it] }, track::xAt, track::yAt)
        }

    private fun <T> traceBest(tracks: Collection<T>, checkActive: () -> Unit, size: (T) -> Int,
                              loopFrom: (T, Int) -> Pair<FloatArray, Long>?): FloatArray {
        var best: FloatArray? = null
        var bestTime = Long.MAX_VALUE
        for (track in tracks.sortedByDescending(size).take(4)) {
            for (k in 1..9) {
                checkActive()
                val start = size(track) * k / 10
                val loop = loopFrom(track, start) ?: continue
                if (loop.second < bestTime) {
                    bestTime = loop.second
                    best = loop.first
                }
            }
        }
        return best ?: FloatArray(0)
    }

    /** When a session's streams count from: the heartbeat's clock, unless the cars' own times disagree. */
    internal fun streamStart(heartbeatStream: String, positions: String): Long {
        val heartbeat = parseStreamStart(heartbeatStream)
        return positionsStreamStart(positions)?.takeIf { abs(it - heartbeat) > STREAM_START_SLACK_MS } ?: heartbeat
    }

    internal fun fetchStream(path: String): String = fetch(path)

    private fun fetch(path: String): String =
        open(path).bufferedReader(Charsets.UTF_8).use {
            // Whole history stream reads (live join) have a separate, generous
            // bound from small index/driver/circuit metadata responses.
            readTimingTextBounded(it, if (path.endsWith(".jsonStream")) MAX_TIMING_STREAM_CHARS
                else MAX_TIMING_METADATA_CHARS)
        }.removePrefix("\uFEFF")

    private fun open(path: String): java.io.InputStream {
        val conn = URL(BASE + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("User-Agent", userAgent)
        conn.setRequestProperty("Authorization", "Bearer $token")
        try {
            val code = conn.responseCode
            if (code in 300..399) throw IOException("Unexpected authenticated timing redirect")
            if (code >= 400) throw TimingArchiveHttpException(code, path.substringAfterLast('/'))
            val body = conn.inputStream
            return object : java.io.FilterInputStream(body) {
                override fun close() {
                    try { super.close() } finally { conn.disconnect() }
                }
            }
        } catch (failure: Throwable) {
            conn.disconnect()
            throw failure
        }
    }

    internal fun inflate(quoted: String): String = ArchiveInflater().use { it.decode(quoted) }

    internal class ArchiveInflater : AutoCloseable {
        private val inflater = Inflater(true)
        private val buffer = ByteArray(8192)
        private var output = ByteArrayOutputStream()
        fun decode(quoted: String): String {
            inflater.reset()
            output.reset()
            try {
                if (quoted.length > MAX_TIMING_RECORD_CHARS)
                    throw IOException("Compressed timing record exceeds its input bound")
                inflater.setInput(Base64.getDecoder().decode(quoted.trim().trim('"')))
                while (!inflater.finished()) {
                    if (Thread.currentThread().isInterrupted)
                        throw java.io.InterruptedIOException("Timing record cancelled")
                    val count = inflater.inflate(buffer)
                    if (count == 0 && !inflater.finished()) throw IOException("Incomplete or stalled compressed timing record")
                    if (count > MAX_TIMING_RECORD_BYTES - output.size())
                        throw IOException("Inflated timing record exceeds its output bound")
                    output.write(buffer, 0, count)
                }
                return output.toString("UTF-8").removePrefix("\uFEFF")
            } finally {
                // Accept large records without retaining a one-off buffer for the full live session.
                if (output.size() > 128 * 1024) output = ByteArrayOutputStream()
            }
        }

        override fun close() = inflater.end()
    }

    private fun offsetMs(line: String): Long = streamOffsetMs(line)

    private val WILL_AT = Regex("""^(?:THE )?([A-Z0-9 ]+?) WILL (RESUME|RESTART|START) AT (\d{1,2}):(\d{2})""")
    private val ESTIMATED = Regex("""ESTIMATED TIME OF (?:THE )?([A-Z0-9 ]+?) (RESUMPTION|RESTART|START) ?-? ?(\d{1,2}):(\d{2})""")

    companion object {
        internal const val BASE = "https://livetiming.formula1.com/static/"
        /** Lines read to find a stream's start. */
        private const val START_SAMPLES = 50
        private const val MAX_SEASON_INDEX_BYTES = 2L * 1024L * 1024L
        private const val MAX_REPLAY_TIMING_CHARS = 64L * 1024L * 1024L
        private const val SEASON_INDEX_MAX_AGE_MS = 24L * 60L * 60_000L
        /** The heartbeat and the car positions may disagree by this much before the cars win. */
        private const val STREAM_START_SLACK_MS = 60_000L
        private val SESSION_PART = Regex("\"SessionPart\":(\\d+)")
        /** A video may start a little before its session officially does (build-up). */
        private const val SESSION_SLACK_MS = 30 * 60_000L
        /** A session plus its build-up and aftermath: a video this long after a start still belongs to it. */
        internal const val SESSION_SPAN_MS = 4 * 3_600_000L
        /** How F1 names session folders, for finding one the index doesn't list yet. */
        private val SESSION_FOLDERS = listOf(
            "Race", "Sprint", "Qualifying", "Sprint_Qualifying", "Sprint_Shootout",
            "Practice_1", "Practice_2", "Practice_3",
        )
        // Grid search: sample every second; a car is still if it moved under 3 m in 4 s; the
        // grid sits within 12% of a lap before the line; at least 12 cars make a grid; stops
        // closer than a minute apart are one stop; pole sits about 5 m behind the line.
        private const val STEP_MS = 1_000L
        private const val STILL_MS = 4_000L
        private const val STILL_UNITS = 30f
        private const val GRID_ZONE = 0.12f
        private const val GRID_CARS = 12
        private const val MOVING_MS = 60_000L
        private const val POLE_TO_LINE_UNITS = 50f
    }
}

/** Grows one car's samples, then freezes them into a [DriverTrack]. */
class TrackBuilder(nativeRolling:Boolean=false) {
    private var rolling=if(nativeRolling)RollingLivePositions()else null
    private fun timeAt(i:Int)=rolling?.timeAt(i)?:t[i]
    private fun xAt(i:Int)=rolling?.xAt(i)?:x[i]
    private fun yAt(i:Int)=rolling?.yAt(i)?:y[i]
    internal fun forceJvm(){
        val owner=rolling?:return
        val capacity=maxOf(4096,size)
        t=LongArray(capacity);x=FloatArray(capacity);y=FloatArray(capacity)
        owner.copyTo(t,x,y)
        rolling=null
    }
    // One append-only combined live/backfill backing, not a complete new
    // history every two-second publication. Previously published prefixes
    // are immutable; replacing the backfill creates a new backing.
    private var merged: TrackBuilder? = null
    private var mergedEarlier: TrackBuilder? = null
    private var mergedEarlierSize = -1
    private var mergedPrefix = 0
    private var mergedLiveSize = 0
    private var t = LongArray(if(nativeRolling)0 else 4096)
    private var x = FloatArray(if(nativeRolling)0 else 4096)
    private var y = FloatArray(if(nativeRolling)0 else 4096)
    var size = 0
        private set

    fun add(time: Long, px: Float, py: Float) {
        // A malformed numeric coordinate must never poison either backing
        // or cause a native rejection to publish NaN through JVM fallback.
        if (!px.isFinite() || !py.isFinite()) return
        // Samples can repeat or arrive slightly out of order; keep time increasing.
        if(size>0&&time<=timeAt(size-1))return
        rolling?.let{
            if(it.append(time,px,py)){size++;return}
            // Native block admission rejected. Reconstruct exactly once.
            forceJvm()
        }
        if (size == t.size || size == x.size || size == y.size) {
            t = t.copyOf(size * 2)
            x = x.copyOf(size * 2)
            y = y.copyOf(size * 2)
        }
        t[size] = time
        x[size] = px
        y[size] = py
        size++
    }

    fun build():DriverTrack {
        rolling?.let{
            it.snapshot()?.let{return it}
            forceJvm()
        }
        return DriverTrack(t,x,y,size)
    }

    internal fun hasPositionAt(utcMs: Long): Boolean {
        if (size == 0 || utcMs < timeAt(0) || utcMs > timeAt(size - 1)) return false
        var lo = 0
        var hi = size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (timeAt(mid) <= utcMs) lo = mid else hi = mid
        }
        return timeAt(hi) - timeAt(lo) <= 5_000L
    }

    /** Exact bounded immutable window: one predecessor and successor for
     * interpolation. Only the selected extent is copied/packed, never the
     * full growing parser backing. Rust compact storage falls back losslessly. */
    internal fun previewWindow(from: Long, until: Long, pool: SpeedTimestampPool): DriverTrack? {
        forceJvm() // completed replay preview never uses the live rolling owner
        if (size == 0 || t[size - 1] < from) return null
        val range = historyWindowRange(size, from, until) { t[it] } ?: return null
        val end = (range.last + 2).coerceAtMost(size)
        val count = end - range.first
        return DriverTrack(pool.freezeTimeline(t.copyOfRange(range.first, end), count),
            pool.freezeCoordinates(x.copyOfRange(range.first, end), y.copyOfRange(range.first, end), count), count)
    }

    /** Called only after the archive producer has joined. Previously published
     * prefixes retain their own backing until their last reader releases it. */
    internal fun finishArchive(pool: SpeedTimestampPool = SpeedTimestampPool()): DriverTrack {
        forceJvm()
        // Same exact timestamp series can occur for several drivers in one
        // archive record. Never share on hash/length alone or with mutable
        // live prefixes. Native coordinates are packed only when exact; all
        // unsupported inputs retain their original immutable float backing.
        if (t.size - size >= maxOf(256, size / 8)) {
            x = x.copyOf(size)
            y = y.copyOf(size)
        }
        val timeline = pool.freezeTimeline(t, size)
        // A JVM shared exact backing is full, so any later append grows it.
        // Native storage is independent of this temporary parser builder.
        timeline.array?.let { t = it }
        return DriverTrack(timeline, pool.freezeCoordinates(x, y, size), size)
    }

    /** Completed archive parser only, after outline extraction. Old previews
     * retain their immutable arrays; resetting references does not mutate them. */
    internal fun retireArchiveBacking() {
        rolling=null
        t = LongArray(0); x = FloatArray(0); y = FloatArray(0); size = 0
        merged = null; mergedEarlier = null; mergedEarlierSize = -1; mergedPrefix = 0; mergedLiveSize = 0
    }

    /** As [build], with [earlier]'s samples from before these in front: the archive's part of a live session. */
    fun build(earlier: TrackBuilder?, nativeAllowed:Boolean=true): DriverTrack {
        if(!nativeAllowed){forceJvm();earlier?.forceJvm()}
        if (earlier == null) {
            merged = null; mergedEarlier = null; mergedEarlierSize = -1
            return build()
        }
        val first = if (size > 0) timeAt(0) else Long.MAX_VALUE
        // Binary search the exact nonoverlapping archive prefix.
        var low = 0
        var high = earlier.size
        while (low < high) {
            val mid = low + (high - low) / 2
            if (earlier.timeAt(mid) < first) low = mid + 1 else high = mid
        }
        val k = low
        if (k == 0) {
            merged = null; mergedEarlier = null; mergedEarlierSize = -1
            return build()
        }
        val nativeLive=rolling
        val nativeEarlier=earlier.rolling
        if(nativeLive!=null&&nativeEarlier!=null)
            nativeLive.snapshotWithPrefix(nativeEarlier,k)?.let{return it}
        // A mixed/unsupported roster retains the exact old JVM merge owner.
        forceJvm();earlier.forceJvm()
        val n = Math.addExact(k, size)
        var backing = merged
        if (backing == null || mergedEarlier !== earlier || mergedEarlierSize != earlier.size ||
            mergedPrefix != k || mergedLiveSize > size) {
            backing = TrackBuilder()
            backing.t = LongArray(n)
            backing.x = FloatArray(n)
            backing.y = FloatArray(n)
            System.arraycopy(earlier.t, 0, backing.t, 0, k)
            System.arraycopy(earlier.x, 0, backing.x, 0, k)
            System.arraycopy(earlier.y, 0, backing.y, 0, k)
            merged = backing
            mergedEarlier = earlier
            mergedEarlierSize = earlier.size
            mergedPrefix = k
            mergedLiveSize = 0
        }
        if (n > backing.t.size) {
            // Small amortized slack, rather than doubling a race-long history.
            val capacity = (n.toLong() + maxOf(256, n / 8)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            backing.t = backing.t.copyOf(capacity)
            backing.x = backing.x.copyOf(capacity)
            backing.y = backing.y.copyOf(capacity)
        }
        val added = size - mergedLiveSize
        if (added > 0) {
            val offset = k + mergedLiveSize
            System.arraycopy(t, mergedLiveSize, backing.t, offset, added)
            System.arraycopy(x, mergedLiveSize, backing.x, offset, added)
            System.arraycopy(y, mergedLiveSize, backing.y, offset, added)
        }
        mergedLiveSize = size
        backing.size = n
        return backing.build()
    }

    /** The points of one lap starting at [start] and its duration, or null if it doesn't close. */
    fun loopFrom(start: Int, checkActive: () -> Unit = {}): Pair<FloatArray, Long>? =
        traceLoop(size, start, checkActive, ::timeAt, ::xAt, ::yAt)
}

private inline fun traceLoop(size: Int, start: Int, checkActive: () -> Unit,
                             timeAt: (Int) -> Long, xAt: (Int) -> Float, yAt: (Int) -> Float): Pair<FloatArray, Long>? {
    var travelled = 0f
    for (i in start + 1 until size) {
        if ((i - start) % 1024 == 0) checkActive()
        if (timeAt(i) - timeAt(i-1) > 2_000) return null
        travelled += hypot(xAt(i) - xAt(i-1), yAt(i) - yAt(i-1))
        if (travelled > 120_000) return null
        if (travelled > 20_000 && hypot(xAt(i) - xAt(start), yAt(i) - yAt(start)) < 300f) {
            val points = FloatArray((i - start + 1) * 2)
            for (k in start..i) {
                if ((k - start) % 1024 == 0) checkActive()
                points[(k - start) * 2] = xAt(k)
                points[(k - start) * 2 + 1] = yAt(k)
            }
            return points to (timeAt(i)-timeAt(start))
        }
    }
    return null
}


/** Timing strings without a zone are UTC. Preserve explicit offsets. */
internal fun timingInstantMs(value: String): Long? {
    val utc = value.trim()
    if (utc.isEmpty()) return null
    val zoned = utc.endsWith('Z', ignoreCase = true) ||
        utc.lastIndexOfAny(charArrayOf('+', '-')) > 10
    return runCatching { java.time.Instant.parse(if (zoned) utc else utc + "Z").toEpochMilli() }.getOrNull()
}
