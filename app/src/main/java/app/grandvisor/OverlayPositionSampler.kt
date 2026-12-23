package app.grandvisor

import kotlin.math.max
import app.grandvisor.tiled.NativeHotPath

/**
 * Session-scoped, single-owner timing cursors. Shared by map, edge map and
 * Pitwall Cast sender. An immutable List<Car> is published for every new
 * clock sample; no mutable coordinate arrays escape to the UI/receiver.
 */
internal class OverlayPositionCursor(private val track: DriverTrack) {
    private val times = track.timeline
    private val points = track.coordinates
    private val count = track.n
    private var lower = -1
    private val firstTime = if (count > 0) times[0] else 0L
    private val lastTime = if (count > 0) times[count - 1] else 0L
    private var bracket = -1
    private var start = 0L
    private var end = 0L
    private var startX = 0f
    private var startY = 0f
    private var deltaX = 0f
    private var deltaY = 0f
    private var previousTime = Long.MIN_VALUE
    var x = 0f
        private set
    var y = 0f
        private set
    var seekCount = 0L
        private set

    /** Same start/end/gap semantics as DriverTrack.atOrFirst(). */
    fun sample(atMs: Long): Boolean {
        if (count == 0) return false
        if (atMs < firstTime) {
            x = points.xAt(0); y = points.yAt(0); previousTime = atMs; lower = 0
            return true
        }
        if (atMs > lastTime) {
            previousTime = atMs
            lower = (count - 2).coerceAtLeast(0)
            return false
        }
        if (count == 1) {
            x = points.xAt(0); y = points.yAt(0); previousTime = atMs; lower = 0
            return true
        }
        if (lower < 0) {
            lower = findInterval(atMs)
        } else if (atMs < previousTime) {
            seekCount++
            lower = findInterval(atMs)
        } else if (bracket != lower || atMs >= end) {
            var advanced = 0
            while (lower < count - 2 && times[lower + 1] <= atMs && advanced < 8) {
                lower++; advanced++
            }
            if (lower < count - 2 && times[lower + 1] <= atMs) {
                seekCount++
                lower = findInterval(atMs)
            }
        }
        previousTime = atMs
        if (bracket != lower) {
            bracket = lower
            val hi = lower + 1
            start = times[lower]
            end = times[hi]
            startX = points.xAt(lower)
            startY = points.yAt(lower)
            deltaX = points.xAt(hi) - startX
            deltaY = points.yAt(hi) - startY
        }
        val span = end - start
        if (span > 5_000L) return false
        val f = if (span == 0L) 0f else (atMs - start).toFloat() / span
        x = startX + deltaX * f
        y = startY + deltaY * f
        return true
    }

    private fun findInterval(atMs: Long): Int {
        var lo = 0
        var hi = count - 1
        while (hi - lo > 1) {
            val mid = (hi + lo) ushr 1
            if (times[mid] <= atMs) lo = mid else hi = mid
        }
        return lo
    }
}

/**
 * Draw-phase-only mutable projection. Never publish from Compose composition, snapshots,
 * the LAN sender or another thread. The Canvas consumes this object synchronously.
 * Reuses a driver object and one list across every 60Hz motion frame, unlike the
 * immutable 10Hz hit-target / Cast snapshots retained by sample().
 */
internal class OverlayDrawCar(override val number: String) : OverlayMotionCar {
    internal var sourceIndex: Int = -1
    override var x = 0f
        internal set
    override var y = 0f
        internal set
    override var state = LapState.UNKNOWN
        internal set
}

/** One owner and bounded batched JNI calls per position sample. A completed
 * native archive retains compact Rust timestamp and exact coordinate owners;
 * unsupported values and live prefixes remain JVM arrays. Scratch is private.
 */
internal class NativePositionBatch(timing: SessionTiming) : AutoCloseable {
    private val tracks = timing.tracks.values
    private val states = timing.tracks.keys.map { timing.states[it] }
    private val laps = timing.tracks.keys.map { timing.laps[it] }
    private val emptyTimes = TimingTimestamps.jvm(LongArray(0), 0)
    private val metadataOwners = (states.map { it?.timeline ?: emptyTimes } +
        laps.map { it?.snapshotTimeline ?: emptyTimes }).toTypedArray()
    private val metadataTimes = metadataOwners.map { it.array }.toTypedArray()
    private val metadataHandles = LongArray(metadataOwners.size) { metadataOwners[it].handle }
    private val metadataCounts = IntArray(metadataOwners.size) { metadataOwners[it].size }
    private val metadataIndices = IntArray(metadataTimes.size)
    private val metadataLookup = RetainedFloorLookup(metadataTimes,metadataCounts,metadataHandles,metadataOwners)
    private val retiredCache = OverlayRetiredSnapshotCache(laps.size)
    private val validity = LongArray(3)
    private val poseEligibility = IntArray(tracks.size) { 1 }
    private var metadataValid = false
    internal var metadataFloorBatches = 0L
        private set
    internal var metadataIntervalHits = 0L
        private set
    internal var boundSamples = 0L
        private set
    fun state(index: Int): LapState =
        states[index]?.s?.getOrNull(metadataIndices[index]) ?: LapState.UNKNOWN
    fun retired(index: Int): Boolean =
        retiredCache.read(index, metadataIndices[states.size + index]) { snapshot ->
            laps[index]?.retiredAtSnapshot(snapshot) == true
        }
    fun poseEligible(index:Int):Boolean=poseEligibility[index]!=0
    private var poseEligibilityValid = false
    private val timeOwners = tracks.map { it.timeline }.toTypedArray()
    private val times = timeOwners.map { it.array }.toTypedArray()
    private val compactHandles = LongArray(timeOwners.size) { timeOwners[it].handle }
    private val pointOwners = tracks.map { it.coordinates }.toTypedArray()
    private val xs = pointOwners.map { it.xArray }.toTypedArray()
    private val ys = pointOwners.map { it.yArray }.toTypedArray()
    private val positionHandles = LongArray(pointOwners.size) { pointOwners[it].handle }
    private val counts = tracks.map { it.n }.toIntArray()
    private val cursors = LongArray(counts.size * 3) { when (it % 3) {
        0 -> -1L
        1 -> Long.MIN_VALUE
        else -> 0L
    } }
    private var boundPositions: NativeHotPath.PositionSampler? = null
    private var attemptedBinding = false
    val xy = FloatArray(counts.size * 2)
    val active = IntArray(counts.size)
    val projected = FloatArray(counts.size * 2)
    private var failed = false
    private var reported = false
    private var fusedPoseSamples = 0L
    private var fusedPoseReported = false
    fun sample(now: Long, includeMetadata: Boolean = true): Boolean {
        if (failed) return false
        if (!attemptedBinding) {
            attemptedBinding = true
            if (counts.isNotEmpty() && compactHandles.all { it != 0L } && positionHandles.all { it != 0L }) {
                boundPositions = NativeHotPath.bindPositionSampler(compactHandles, positionHandles, counts,
                    arrayOf(timeOwners, pointOwners))
            }
        }
        val positionOk = try {
            val bound = boundPositions
            if (bound != null && bound.sample(now, cursors, xy, active)) {
                boundSamples++
                true
            } else {
                if (bound != null) {
                    bound.close()
                    boundPositions = null
                    for (i in counts.indices) {
                        cursors[i * 3] = -1L
                        cursors[i * 3 + 1] = Long.MIN_VALUE
                    }
                }
                NativeHotPath.samplePositionsPacked(times, xs, ys, counts, compactHandles, positionHandles, now, cursors, xy, active)
            }
        } finally {
            java.lang.ref.Reference.reachabilityFence(timeOwners)
            java.lang.ref.Reference.reachabilityFence(pointOwners)
        }
        val metadataOk = !includeMetadata || prepareMetadata(now)
        if (!positionOk || !metadataOk) {
            failed = true
            android.util.Log.i("PitwallNativeHotPath", "MAP_ENGINE requested=RUST actual=JVM reason=NATIVE_BATCH_UNAVAILABLE")
            return false
        }
        if (!reported) {
            reported = true
            android.util.Log.i("PitwallNativeHotPath", "MAP_ENGINE requested=RUST actual=RUST reason=BATCH_SAMPLED")
        }
        return true
    }
    /** Fused map candidate route: no Kotlin draw-car packet is sent back to
     * Rust. The native owner samples compact histories and applies projection
     * in one call; Kotlin still resolves small metadata indexes for labels. */
    fun sampleMapPose(now:Long,poseOwner:Long,epoch:Long,lag:Float,slots:IntArray):Boolean {
        if(failed||slots.size!=counts.size)return false
        if(!prepareMetadata(now))return false
        if(!attemptedBinding){
            attemptedBinding=true
            if(counts.isNotEmpty()&&compactHandles.all{it!=0L}&&positionHandles.all{it!=0L})
                boundPositions=NativeHotPath.bindPositionSampler(compactHandles,positionHandles,counts,
                    arrayOf(timeOwners,pointOwners))
        }
        val bound=boundPositions?:return false
        if (!poseEligibilityValid) {
            for (index in counts.indices) poseEligibility[index] = if (retired(index)) 0 else 1
            poseEligibilityValid = true
        }
        val positionOk=try{
            val callStart=PlanA2ActivationEvidence.boundaryStart()
            bound.sampleMapPose(poseOwner,now,epoch,lag,cursors,slots,poseEligibility,xy,active,projected).also{
                PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.MAP_FUSED_JNI,
                    callStart,it,cursors.size*8L+slots.size*4L+poseEligibility.size*4L,
                    cursors.size*8L+xy.size*4L+active.size*4L+projected.size*4L)
                if(it)boundSamples++
            }
        }finally{
            java.lang.ref.Reference.reachabilityFence(timeOwners)
            java.lang.ref.Reference.reachabilityFence(pointOwners)
        }
        if(!positionOk)return false
        fusedPoseSamples++
        if(!fusedPoseReported){
            fusedPoseReported=true
            android.util.Log.i("PitwallNativeHotPath","MAP_ENGINE requested=RUST actual=RUST reason=FUSED_POSITION_POSE")
        }
        return true
    }
    // The floor batch supplies one exact interval for both map sampling paths.
    private fun prepareMetadata(now:Long):Boolean {
        if(failed)return false
        val inInterval=metadataValid&&now>=validity[0]&&(validity[2]!=0L||now<validity[1])
        return if(inInterval){metadataIntervalHits++;true}else try{
            metadataFloorBatches++
            poseEligibilityValid=false
            metadataLookup.sample(now,metadataIndices,validity).also{metadataValid=it}
        }finally{java.lang.ref.Reference.reachabilityFence(metadataOwners)}
    }
    private var closed = false
    override fun close() {
        if (closed) return
        closed = true
        if (DiagnosticLogs.recording) android.util.Log.i("PitwallOverlayPerf",
            "MAP_SAMPLER_RETIRED boundSamples=$boundSamples fusedPoseSamples=$fusedPoseSamples metadataFloorBatches=$metadataFloorBatches metadataIntervalHits=$metadataIntervalHits")
        failed = true
        boundPositions?.close()
        boundPositions = null
        metadataLookup.close()
    }
    fun seekCount(): Long {
        var result = 0L
        for (i in counts.indices) result += cursors[3 * i + 2]
        return result
    }
}

/** Do not share between threads. Give local map, edge map and Cast separate owners. */
internal class OverlayPositionSampler(
    private val timing: SessionTiming,
    private val probe: OverlayPerformanceProbe? = null,
    nativeRequested: Boolean = false,
) : AutoCloseable {
    override fun close() {
        nativeBatch?.takeIf { it.isInitialized() }?.value?.close()
        nativeBatch = null
        fusedCandidate=null
    }

    private class Entry(val id: String, track: DriverTrack,
        private val states: StateLog?, private val laps: DriverLaps?) {
        var previousCar: Car? = null
        val drawCar = OverlayDrawCar(id)
        private val reference = lazy(LazyThreadSafetyMode.NONE) { OverlayPositionCursor(track) }
        val cursor get() = reference.value
        val seekCount get() = if (reference.isInitialized()) reference.value.seekCount else 0L
        private val stateCursor by lazy(LazyThreadSafetyMode.NONE) { OverlayMetadataCursor(states?.timeline) }
        private val lapCursor by lazy(LazyThreadSafetyMode.NONE) { OverlayMetadataCursor(laps?.snapshotTimeline) }
        fun retired(now: Long): Boolean = laps?.retiredAtSnapshot(lapCursor.sample(now)) == true
        fun state(now: Long): LapState = states?.s?.getOrNull(stateCursor.sample(now)) ?: LapState.UNKNOWN
    }
    private val entries = timing.tracks.map { (id, track) ->
        Entry(id, track, timing.states[id], timing.laps[id])
    }
    // Hit testing frequently borrows an exact draw snapshot or never runs at all.
    // Bind a separate native owner only when this sampler actually needs one.
    private var nativeBatch = if (nativeRequested) lazy(LazyThreadSafetyMode.NONE) { NativePositionBatch(timing) } else null
    private var lastMs = Long.MIN_VALUE
    private var lastBeforePositions = false
    private var previous: List<Car> = emptyList()
    private var seeks = 0L
    private val drawCars = ArrayList<OverlayDrawCar>(entries.size)
    private var lastDrawMs = Long.MIN_VALUE
    private var lastDrawBeforePositions = false
    private var fusedCandidate:NativeMapPoseCandidate?=null
    private var fusedSlots:IntArray?=null
    private val ownership = PlanA31OwnerTrace.Owner()

    /**
     * Called ONLY from the map's Canvas draw lambda. Entries remain mutable for this
     * synchronous draw; consumers must never retain the returned list or its cars.
     * Independent samplers own the 10Hz immutable hit-target and Cast publication.
     */
    fun sampleForDraw(atMs: Long): List<OverlayDrawCar> {
        // Even while paused, new timing metadata can make positions available
        // without moving the playhead. Follow the immutable sampler's policy.
        val before = timing.beforePositions(atMs)
        if (lastDrawMs == atMs && lastDrawBeforePositions == before) return drawCars
        lastDrawMs = atMs
        lastDrawBeforePositions = before
        drawCars.clear()
        if (before) return drawCars
        val native = nativeBatch?.value?.takeIf { it.sample(atMs) }
        for (index in entries.indices) {
            val entry = entries[index]
            if (native != null) {
                if (native.active[index] == 0 || native.retired(index)) continue
            } else if (entry.retired(atMs) || !entry.cursor.sample(atMs)) continue
            val car = entry.drawCar
            car.sourceIndex = index
            car.x = if (native != null) native.xy[2 * index] else entry.cursor.x
            car.y = if (native != null) native.xy[2 * index + 1] else entry.cursor.y
            car.state = native?.state(index) ?: entry.state(atMs)
            drawCars.add(car)
        }
        return drawCars
    }

    /** Same-thread peer only. Never borrow mutable draws from the background
     * TV hit-target owner or a different timing publication. */
    fun cachedSnapshot(atMs:Long):List<Car>? =
        previous.takeIf{lastMs==atMs&&lastBeforePositions==timing.beforePositions(atMs)}
    private fun cachedDraw(atMs:Long,source:SessionTiming):List<OverlayDrawCar>? =
        drawCars.takeIf{timing===source&&lastDrawMs==atMs&&lastDrawBeforePositions==timing.beforePositions(atMs)}

    /** Draw the map from one native compact-sample + retained-pose frame.
     * If any owner is unavailable, caller uses the established sampler and
     * packet path for the same timestamp. */
    internal fun drawForNativePose(atMs:Long,candidate:NativeMapPoseCandidate,epoch:Long,lag:Float,
            present:(OverlayMotionCar,Float,Float)->Unit):List<OverlayMotionCar>? {
        if(timing.beforePositions(atMs))return null
        val native = nativeBatch ?: return null
        if(fusedCandidate!==candidate){
            fusedCandidate=candidate
            fusedSlots=IntArray(entries.size){candidate.slotFor(entries[it].id)}.takeUnless { slots -> slots.any { it < 0 } }
        }
        val slots=fusedSlots?:return null
        val owner=candidate.nativeOwner
        if(owner<=0L)return null
        val batch=native.value
        if(!batch.sampleMapPose(atMs,owner,epoch,lag,slots))return null
        lastDrawMs=atMs
        lastDrawBeforePositions=false
        drawCars.clear()
        for(index in entries.indices){
            val entry=entries[index]
            if(!batch.poseEligible(index)||batch.active[index]==0)continue
            val car=entry.drawCar
            car.sourceIndex=index
            car.x=batch.xy[2*index];car.y=batch.xy[2*index+1]
            car.state=batch.state(index)
            drawCars.add(car)
        }
        if(candidate.drawFused(drawCars,batch.projected,present)) {
            ownership.render("map.pose", epoch.coerceAtLeast(0L), atMs.coerceAtLeast(0L))
            return drawCars
        }
        return null
    }

    fun sample(atMs: Long): List<Car> = sample(atMs,null)

    fun sample(atMs: Long,drawPeer:OverlayPositionSampler?): List<Car> {
        // Live archive metadata can make previously unavailable positions
        // visible at an unchanged paused playhead. Do not cache them away.
        val before = timing.beforePositions(atMs)
        if (lastMs == atMs && lastBeforePositions == before) return previous
        val started = System.nanoTime()
        lastBeforePositions = before
        if (before) {
            previous = emptyList(); lastMs = atMs
            probe?.record(System.nanoTime() - started, 0, 0, mediaTimeMs=atMs)
            return previous
        }
        var next: ArrayList<Car>? = null
        var count = 0
        // Channel order remains identical to SessionTiming.tracks iteration order.
        // Reuse unchanged Car objects so a stationary dot is not invalidated.
        var changed = 0
        val shared=drawPeer?.cachedDraw(atMs,timing)
        val native = if (shared == null) nativeBatch?.value?.takeIf { it.sample(atMs) } else null
        for (index in entries.indices) {
            val entry = entries[index]
            val sharedCar=if(shared!=null){
                // Both owners iterate the exact same timing track order.
                // count is the compacted output slot, not the source index.
                val value=shared.getOrNull(count)
                if(value?.number!=entry.id)continue
                value
            }else null
            if(shared==null){
                if (native != null) {
                    if (native.active[index] == 0 || native.retired(index)) continue
                } else if (entry.retired(atMs) || !entry.cursor.sample(atMs)) continue
            }
            val x = sharedCar?.x ?: if (native != null) native.xy[2 * index] else entry.cursor.x
            val y = sharedCar?.y ?: if (native != null) native.xy[2 * index + 1] else entry.cursor.y
            val state = sharedCar?.state ?: native?.state(index) ?: entry.state(atMs)
            // The published list is compacted when earlier drivers retire or
            // leave position history, so its indices cannot key source drivers.
            val old = entry.previousCar
            val car = if (old != null && old.x == x && old.y == y && old.state == state)
                old else {
                    changed++
                    Car(entry.id, x, y, state)
                }
            entry.previousCar = car
            // Allocate a replacement immutable snapshot only at the first
            // changed index; source order and compacted retirement still win.
            if (next == null && previous.getOrNull(count) !== car) {
                next = ArrayList<Car>(entries.size).apply {
                    for (i in 0 until count) add(previous[i])
                }
            }
            next?.add(car)
            count++
        }
        val currentSeeks = if (shared != null) seeks else native?.seekCount() ?: entries.sumOf { it.seekCount }
        probe?.record(System.nanoTime() - started, count, changed,
            max(0L, currentSeeks - seeks), mediaTimeMs=atMs)
        seeks = currentSeeks
        previous = next ?: if (count == previous.size) previous else previous.take(count)
        lastMs = atMs
        return previous
    }
}
