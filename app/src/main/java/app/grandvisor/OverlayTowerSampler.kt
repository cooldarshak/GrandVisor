package app.grandvisor

import app.grandvisor.tiled.NativeHotPath

/**
 * Maintains the exact existing TowerSample contract, but keeps each immutable
 * CardState for the full timestamp interval of its underlying lap snapshot.
 * Speed, tyre, weather/flags and every mini-sector remain independently sampled.
 * This is one-owner state, never shared between phone and Cast threads.
 */
internal class OverlayTowerSampler(
    private var timing: SessionTiming,
    private val probe: OverlayPerformanceProbe? = null,
    nativeRequested: Boolean = false,
    private val nativeTowerOrderCandidate: Boolean = false,
) : AutoCloseable {
    private val ownership = PlanA31OwnerTrace.Owner()
    private data class LapSnapshot(val source: DriverLaps, val index: Int, val row: Pair<String, CardState>)
    private val rowCache = HashMap<String, LapSnapshot>()
    private val timedLaps=TowerTimedLapHistory()
    private val headerText=TowerHeaderTextCache()
    private val sectorNormalizer = TowerSectorNormalizer(nativeRequested)
    private val scratchSectors = HashMap<String, List<SectorCell?>>()
    private val lapEntries = timing.laps.entries.toList()
    private val tyreEntries = timing.tyres.entries.toList()
    private val nativeLookup = if (nativeRequested) NativeTowerLookup(lapEntries.map { it.value },
        tyreEntries.map { it.value }, timing.weather, nativeTowerOrderCandidate) else null
    private val scratchRows = ArrayList<Pair<String, CardState>>(lapEntries.size)
    private val scratchSlots = IntArray(lapEntries.size)
    private val scratchTyres = HashMap<String, Tyre?>(tyreEntries.size)
    private val scratchSpeeds = HashMap<String, Pair<Int?, Int?>>()
    private val orderedRows = ArrayList<Pair<String, CardState>>(lapEntries.size)
    private val priorNumbers = arrayOfNulls<String>(lapEntries.size)
    private val priorPositions = IntArray(lapEntries.size)
    private val permutation = IntArray(lapEntries.size)
    private var priorCount = -1
    private var priorNativeOrder = false
    private var retainedRankAccepted=false
    internal var retainedRowIntervalHits=0L
        private set
    internal var retainedSpeedIntervalHits=0L
        private set
    // Reusable position/row index: the previous O(n²) instrumentation scan
    // allocated closures and repeatedly searched the entire tower on each
    // changed polling epoch. This map never escapes the single owner worker.
    private val previousRowsByNumber = HashMap<String, CardState>()
    private var last: TowerSample? = null
    private var publicationChanged = false
    private var lastMs = Long.MIN_VALUE
    private var lastSpeedSource: Map<String, SpeedLog>? = null
    private var lastNativeSpeeds = false
    private var speedsValidThrough=Long.MIN_VALUE
    private var jvmSpeedsUntil = Long.MIN_VALUE
    private var jvmRowsUntil = Long.MIN_VALUE

    private fun TimingTimestamps.nextAfterFloor(index: Int): Long =
        if (index + 1 < size) this[index + 1] else Long.MAX_VALUE

    override fun close() { nativeLookup?.close() }

    /** Position-only and circuit-only publications can keep the native indices and row cache. */
    fun updateSource(next: SessionTiming): Boolean {
        if (timing.isRace!=next.isRace || timing.laps !== next.laps || timing.tyres !== next.tyres || timing.weather !== next.weather)
            return false
        if (timing !== next) {
            timing = next
            // Recompute session header even on a paused clock, retaining
            // valid row intervals from the identical lap and tyre owners.
            publicationChanged = true
        }
        return true
    }

    fun sample(now: Long, speedSource: Map<String, SpeedLog> = timing.speeds): TowerSample =
        PlanA2ActivationEvidence.renderStage("GV.A31.TowerSample") { sampleFrame(now,speedSource) }

    private fun sampleFrame(now: Long, speedSource: Map<String, SpeedLog>): TowerSample {
        // Speeds can finish loading while video is paused at the SAME time.
        // A clock-only cache would freeze newly available gear/speed values.
        if (!publicationChanged && last != null && now == lastMs && lastSpeedSource === speedSource)
            return requireNotNull(last)
        val sampled=probe?.wantsSample()==true
        if(!sampled&&previousRowsByNumber.isNotEmpty())previousRowsByNumber.clear()
        val started = if(sampled)System.nanoTime()else 0L
        val nativeIndices = nativeLookup?.sample(now, speedSource) == true
        // The accepted native lap and tyre cursors are enough to retain row
        // state. Gear, speed and header floor changes have separate lifetimes.
        // A stable batch permutation is equally reusable when the retained
        // native order owner is disabled. Never reuse an unaccepted rank.
        // On the JVM every driver's lap and tyre history is immutable for
        // this sampler. The earliest next entry ends the shared row interval.
        // A backward seek or a failed native lookup must resolve fresh floors.
        val reuseRows = last != null && if (nativeLookup == null) {
            now >= lastMs && now < jvmRowsUntil
        } else {
            nativeIndices && nativeLookup.reusedRowIndices &&
                (if (nativeTowerOrderCandidate) retainedRankAccepted else priorNativeOrder)
        }
        var nextRowChange = Long.MAX_VALUE
        if(reuseRows){
            retainedRowIntervalHits++
            if (nativeIndices) PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_ROW_INTERVAL_REUSE)
        }else {
            scratchRows.clear()
            lapEntries.forEachIndexed { slot, (number, source) ->
                val index = if (nativeIndices) nativeLookup!!.lapIndex(slot) else source.snapshotTimeline.floorIndex(now)
                // Include drivers not yet on the board (floor -1).
                if (nativeLookup == null) nextRowChange = minOf(nextRowChange, source.snapshotTimeline.nextAfterFloor(index))
                if (index < 0) {
                    rowCache.remove(number)
                    return@forEachIndexed
                }
                val cached = rowCache[number]
                val row = if (cached?.source === source && cached.index == index) cached.row else {
                    val raw = requireNotNull(source.atSnapshot(index, now))
                    val value = timedLaps.state(number,source,index,raw,timing.isRace)
                    (number to value).also { rowCache[number] = LapSnapshot(source, index, it) }
                }
                scratchSlots[scratchRows.size] = slot
                scratchRows += row
            }
            // The permutation depends on source order (stable ties) and rank only.
            // Changes to sectors, laps and speeds can reuse it.
            // Candidate route delegates the entire rank/identity dirty decision and
            // stable permutation to Rust in one batch. Kotlin's retained rank
            // arrays and comparison execute only on fallback/reference paths.
            val nativeOrder = nativeTowerOrderCandidate && nativeIndices &&
                nativeLookup!!.retainedOrder(scratchRows, scratchSlots)
            retainedRankAccepted=nativeOrder
            if (nativeTowerOrderCandidate) {
                if (nativeOrder) {
                    PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.TOWER_ORDER_APPLIED)
                    PlanA2ActivationEvidence.renderStage("GV.A31.TowerOrderAccepted") { }
                    // Any later fallback must rebuild its own reference cache.
                    priorNativeOrder = true
                    priorCount = -1
                } else {
                    PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.TOWER_ORDER_FALLBACK)
                }
            }
            if (!nativeOrder) {
                val orderChanged = priorCount != scratchRows.size || scratchRows.indices.any { i ->
                    priorNumbers[i] != scratchRows[i].first || priorPositions[i] != (scratchRows[i].second.position ?: 99)
                }
                if (orderChanged) {
                    priorCount = scratchRows.size
                    priorNativeOrder = nativeIndices && nativeLookup!!.order(scratchRows)
                    val fallback = if (priorNativeOrder) null else {
                        nativeLookup?.beforeReference()
                        PlanA2ActivationEvidence.renderStage("GV.A31.TowerReferenceSort") {
                            scratchRows.indices.sortedBy { scratchRows[it].second.position ?: 99 }
                        }
                    }
                    for (i in scratchRows.indices) {
                        priorNumbers[i] = scratchRows[i].first
                        priorPositions[i] = scratchRows[i].second.position ?: 99
                        permutation[i] = fallback?.get(i) ?: nativeLookup!!.orderedIndex(i)
                    }
                }
            }
            orderedRows.clear()
            for (i in scratchRows.indices) {
                val index = if (nativeOrder) nativeLookup!!.orderedIndex(i) else permutation[i]
                orderedRows.add(scratchRows[index])
            }
            if (nativeOrder) ownership.render("tower.rank",0L,now.coerceAtLeast(0L))
        }
        val rows = if(reuseRows)requireNotNull(last).rows else orderedRows
        nativeLookup?.report(nativeIndices && priorNativeOrder)
        val tyres = scratchTyres
        // Fixed session keys: update existing nodes rather than recreate every poll.
        if(!reuseRows)tyreEntries.forEachIndexed { slot, (number, log) ->
            val index = if (nativeIndices) nativeLookup!!.tyreIndex(slot) else log.timeline.floorIndex(now)
            if (nativeLookup == null) nextRowChange = minOf(nextRowChange, log.timeline.nextAfterFloor(index))
            val tyre = log.atSnapshot(index)
            val old = last?.tyres?.get(number)
            tyres[number] = if (old != null && tyre != null &&
                old.compound == tyre.compound && old.laps == tyre.laps) old else tyre
        }
        val speeds = scratchSpeeds
        val reuseSpeeds = last != null && lastSpeedSource === speedSource && now >= lastMs &&
            now <= speedsValidThrough && if (nativeLookup == null) now < jvmSpeedsUntil
            else nativeIndices && nativeLookup.reusedInterval && lastNativeSpeeds
        // Immutable source replacements can remove drivers. Keep matching scratch nodes.
        if (lastSpeedSource !== speedSource) speeds.keys.retainAll(speedSource.keys)
        if (reuseSpeeds) {
            retainedSpeedIntervalHits++
            if (nativeIndices) PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_SPEED_INTERVAL_REUSE)
        } else if (nativeIndices) {
            speedsValidThrough=Long.MAX_VALUE
            nativeLookup!!.speedEntries.forEachIndexed { slot, (number, log) ->
                val speedIndex=nativeLookup.speedIndex(slot)
                val gearIndex=nativeLookup.gearIndex(slot)
                val speed = log.kmhAtSnapshot(speedIndex, now)
                val gear = log.gearAtSnapshot(gearIndex, now)
                speedsValidThrough=minOf(speedsValidThrough,
                    log.nativeSpeedAndGearValidThrough(speedIndex,gearIndex,now))
                val old = last?.speeds?.get(number)
                speeds[number] = if (old != null && old.first == speed && old.second == gear) old else (speed to gear)
            }
        } else {
            // Stop at the first new value OR the inclusive stale deadline,
            // whichever comes first. A partial native batch must never reuse
            // these JVM cursors as if it had verified an unchanged interval.
            speedsValidThrough = Long.MAX_VALUE
            jvmSpeedsUntil = Long.MAX_VALUE
            speedSource.forEach { (number, log) ->
                val velocity = log.speedTimeline
                val gears = log.gearTimeline
                val speedIndex = velocity.floorIndex(now).coerceAtMost(log.speedCount - 1)
                val gearIndex = (if (velocity === gears) speedIndex else gears.floorIndex(now))
                    .coerceAtMost(log.validGearCount - 1)
                if (speedIndex + 1 < log.speedCount) jvmSpeedsUntil = minOf(jvmSpeedsUntil, velocity[speedIndex + 1])
                if (gearIndex + 1 < log.validGearCount) jvmSpeedsUntil = minOf(jvmSpeedsUntil, gears[gearIndex + 1])
                speedsValidThrough = minOf(speedsValidThrough,
                    log.nativeSpeedAndGearValidThrough(speedIndex, gearIndex, now))
                val speed = log.kmhAtSnapshot(speedIndex, now)
                val gear = log.gearAtSnapshot(gearIndex, now)
                val old = last?.speeds?.get(number)
                speeds[number] = if (old != null && old.first == speed && old.second == gear) old else (speed to gear)
            }
        }
        lastNativeSpeeds = nativeIndices
        val header = towerSessionHeader(timing, now, nativeLookup != null,
            if (nativeIndices) nativeLookup!!.currentLap() else null,
            if (nativeIndices) nativeLookup!!.weather() else null, nativeIndices,headerText)
        // Scratch storage never escapes. Publish only the components that
        // actually changed; reuse previous immutable maps and rows otherwise.
        val previousSample = last
        // Seeking before a driver's first snapshot must remove its old sector strips.
        if(!reuseRows){
            scratchSectors.keys.retainAll(rowCache.keys)
            for ((number, row) in rows) scratchSectors[number] = sectorNormalizer.sample(number, row)
            sectorNormalizer.retainOnly(scratchSectors.keys)
        }
        val publishedRows = if(reuseRows)requireNotNull(previousSample).rows else previousSample?.rows?.takeIf { it == rows } ?: rows.toList()
        val publishedHeader = previousSample?.header?.takeIf { it == header } ?: header
        val publishedTyres = if(reuseRows)requireNotNull(previousSample).tyres else previousSample?.tyres?.takeIf { old ->
            old.size == tyres.size && tyres.all { (number, tyre) ->
                val prior = old[number]
                old.containsKey(number) && prior?.compound == tyre?.compound && prior?.laps == tyre?.laps
            }
        } ?: HashMap(tyres)
        val publishedSpeeds = if(reuseSpeeds)requireNotNull(previousSample).speeds else previousSample?.speeds?.takeIf { it == speeds } ?: HashMap(speeds)
        val publishedSectors = if(reuseRows)requireNotNull(previousSample).normalizedSectors else previousSample?.normalizedSectors?.takeIf { it == scratchSectors } ?: HashMap(scratchSectors)
        if (nativeLookup == null && !reuseRows) jvmRowsUntil = nextRowChange
        // All components are the previous immutable values: no candidate
        // allocation or second deep comparison on an unchanged poll.
        if (previousSample != null && publishedRows === previousSample.rows &&
            publishedHeader === previousSample.header && publishedTyres === previousSample.tyres &&
            publishedSpeeds === previousSample.speeds && publishedSectors === previousSample.normalizedSectors) {
            publicationChanged = false
            lastMs = now
            lastSpeedSource = speedSource
            if(sampled)probe?.record(System.nanoTime() - started, rows.size, 0, mediaTimeMs=now)
            return previousSample
        }
        val candidate = TowerSample(publishedRows, publishedHeader, publishedTyres, publishedSpeeds, publishedSectors)
        val previous = last
        // Each component already retained its previous instance on exact visual equality.
        val changedRows = if (!sampled) 0 else {
            previousRowsByNumber.clear()
            previous?.rows?.forEach { (number, state) -> previousRowsByNumber[number] = state }
            rows.count { (number, state) ->
                previousRowsByNumber[number] != state ||
                    previous?.tyres?.get(number)?.compound != tyres[number]?.compound ||
                    previous?.tyres?.get(number)?.laps != tyres[number]?.laps ||
                    previous?.speeds?.get(number) != speeds[number]
            }
        }
        last = candidate
        publicationChanged = false
        lastMs = now
        lastSpeedSource = speedSource
        if(sampled)probe?.record(System.nanoTime() - started, rows.size, changedRows, mediaTimeMs=now)
        return candidate
    }
}

/** Native numeric lookup/sort, with immutable domain objects kept in the
 * existing Android session model. Rebuild speed references only when that
 * published source changes; no complete timing-history copy or per-row JNI.
 */
private class NativeTowerLookup(private val laps: List<DriverLaps>, tyres: List<TyreLog>, private val weatherLog: WeatherLog, retainNativeOrder:Boolean) {
    private val lapCount = laps.size
    private val headerOffset = lapCount + tyres.size
    private val baseOwners = (laps.map { it.snapshotTimeline } + tyres.map { it.timeline } +
        laps.map { it.lapTimeline } + listOf(weatherLog.timeline)).toTypedArray()
    private val baseCounts = IntArray(baseOwners.size) { baseOwners[it].size }
    private val speedOffset = baseOwners.size
    private var times: Array<LongArray?> = Array(baseOwners.size) { baseOwners[it].array }
    private var timeOwners: Array<TimingTimestamps?> = Array(baseOwners.size) { baseOwners[it] }
    private var compactHandles = LongArray(baseOwners.size) { baseOwners[it].handle }
    private var counts = baseCounts
    private var indices = IntArray(baseOwners.size) { -1 }
    private val retainedRowIndices = IntArray(headerOffset) { Int.MIN_VALUE }
    private var floorLookup = RetainedFloorLookup(times,counts,compactHandles,timeOwners)
    private val ranks = TowerRankPacket(lapCount)
    private var batchOrderFailed=false
    private val order = IntArray(lapCount)
    private var orderOwner = if(retainNativeOrder)NativeHotPath.openTowerOrderOwner() else null
    private var retainedOrderFailed = retainNativeOrder && orderOwner==null
    private var nativeOrderFrames = 0L
    private var nativeOrderRecomputes = 0L
    private var speedSource: Map<String, SpeedLog>? = null
    var speedEntries: List<Map.Entry<String, SpeedLog>> = emptyList()
        private set
    private var failed = false
    private var reported: Boolean? = null
    private val validity = LongArray(3)
    private var indicesValid = false
    var reusedInterval=false
        private set
    var reusedRowIndices=false
        private set
    internal var floorBatches = 0L
        private set
    internal var intervalHits = 0L
        private set

    private var headerLap: Int? = null
    fun currentLap(): Int? = headerLap
    fun weather(): WeatherReading? = weatherLog.atSnapshot(indices[speedOffset - 1])

    fun sample(now: Long, source: Map<String, SpeedLog>): Boolean {
        reusedInterval=false
        reusedRowIndices=false
        ranks.begin()
        if (failed) return false
        if (source !== speedSource) {
            speedSource = source
            speedEntries = source.entries.toList()
            // A telemetry publication can replace values at the same
            // timestamps. Only the floor owner is reusable in that case.
            val sameFloors = timeOwners.size == speedOffset + speedEntries.size * 2 &&
                speedEntries.indices.all { i ->
                    val slot = speedOffset + 2*i
                    val log = speedEntries[i].value
                    timeOwners[slot] === log.speedTimeline && timeOwners[slot+1] === log.gearTimeline &&
                        counts[slot] == log.speedCount && counts[slot+1] == log.validGearCount
                }
            if (!sameFloors) replaceFloors()
        }
        return sampleFloors(now)
    }

    private fun replaceFloors() {
        indicesValid = false
        val priorOwners = timeOwners
        val priorCounts = counts
        val total = speedOffset + speedEntries.size * 2
        val prior = indices
        timeOwners = Array(total) { index ->
            if (index < speedOffset) baseOwners[index] else {
                val slot = index - speedOffset
                val log = speedEntries[slot / 2].value
                if (slot % 2 == 0) log.speedTimeline else log.gearTimeline
            }
        }
        times = Array(total) { index ->
            timeOwners[index]?.array
        }
        compactHandles = LongArray(total) { timeOwners[it]?.handle ?: 0L }
        counts = IntArray(total) { index ->
            if (index < speedOffset) baseCounts[index] else {
                val slot = index - speedOffset
                val log = speedEntries[slot / 2].value
                if (slot % 2 == 0) log.speedCount else log.validGearCount
            }
        }
        floorLookup.close()
        floorLookup=RetainedFloorLookup(times,counts,compactHandles,timeOwners)
        // Only unchanged histories keep their prior search hints on the mixed fallback.
        indices = IntArray(total) { slot ->
            if (slot < prior.size && priorOwners[slot] === timeOwners[slot] &&
                priorCounts[slot] == counts[slot]) prior[slot] else -1
        }
    }

    private fun sampleFloors(now: Long): Boolean {
        val inInterval = indicesValid && now >= validity[0] && (validity[2] != 0L || now < validity[1])
        val found = if (inInterval) {
            reusedInterval=true
            intervalHits++
            true
        } else try {
            floorBatches++
            floorLookup.sample(now,indices,validity)
                .also { indicesValid = it }
        } finally { java.lang.ref.Reference.reachabilityFence(timeOwners) }
        if (!found) {
            failed = true
            return false
        }
        retainedRowIndices.let { previous ->
            reusedRowIndices = inInterval || previous.indices.all { previous[it] == indices[it] }
            if (!reusedRowIndices) indices.copyInto(previous, endIndex = previous.size)
        }
        if(!inInterval) {
            var lap:Int?=null
            for(i in laps.indices){
                val value=laps[i].lapCounts.getOrNull(indices[headerOffset+i])?.plus(1) ?: continue
                lap=maxOf(lap ?: value,value)
            }
            headerLap=lap
        }
        return true
    }
    fun lapIndex(i: Int) = indices[i]
    fun tyreIndex(i: Int) = indices[lapCount + i]
    fun speedIndex(i: Int) = indices[speedOffset + 2 * i]
    fun gearIndex(i: Int) = indices[speedOffset + 2 * i + 1]
    fun beforeReference() = ranks.beforeReference()

    fun order(rows: List<Pair<String, CardState>>): Boolean {
        if (failed || batchOrderFailed) return false
        val positions=ranks.prepare(rows.size) { rows[it].second.position ?: 99 }
        val start=PlanA2ActivationEvidence.boundaryStart()
        val accepted=NativeHotPath.rowOrder(positions, rows.size, order)
        PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.TOWER_BATCH_ORDER_JNI,
            start,accepted,rows.size*4L,rows.size*4L)
        if (!accepted) {
            batchOrderFailed=true
            return false
        }
        ranks.accept()
        return true
    }
    fun retainedOrder(rows: List<Pair<String, CardState>>, slots: IntArray): Boolean {
        if (failed || retainedOrderFailed || rows.size > 64) return false
        val owner=orderOwner?:return false
        val positions=ranks.prepare(rows.size) { rows[it].second.position ?: 99 }
        val callStart=PlanA2ActivationEvidence.boundaryStart()
        val result = owner.order(slots,positions,rows.size,order)
        PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.TOWER_ORDER_JNI,
            callStart,result!=0,rows.size*8L,rows.size*4L)
        if(result==0){
            retainedOrderFailed=true
            orderOwner=null
            owner.close()
            return false
        }
        ranks.accept()
        nativeOrderFrames++
        if(result==2)nativeOrderRecomputes++
        if(nativeOrderFrames==1L||nativeOrderFrames%600L==0L)
            android.util.Log.i("GrandVisorA3HUD","TOWER_ORDER owner=RUST_RETAINED frames=$nativeOrderFrames recomputes=$nativeOrderRecomputes kotlin_rank_state_words=0")
        return true
    }
    fun close(){
        floorLookup.close()
        orderOwner?.close()
        orderOwner=null
    }
    fun orderedIndex(i: Int) = order[i]
    fun report(actualNative: Boolean) {
        if (reported != actualNative) {
            reported = actualNative
            android.util.Log.i("PitwallNativeHotPath", "TOWER_LOOKUP_ENGINE requested=RUST actual=" +
                if (actualNative) "RUST reason=BATCH_SAMPLED" else "JVM reason=NATIVE_BATCH_UNAVAILABLE")
        }
    }
}
