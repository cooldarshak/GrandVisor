package app.grandvisor.cast

import android.content.Context
import app.grandvisor.*
import app.grandvisor.cast.local.TimingMessageChunks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Samples phone-owned histories; the TV only receives the state near its own video position. */
internal class CastTimingPublisher(private val context: Context, private val app: AppState,
                                   private var stagedClock: (() -> StagedClock?)? = null) : AutoCloseable {
    data class StagedClock(val epoch: Long, val positionMs: Long, val raceUtcMs: Long)

    /** The same publisher follows the new active clock without restarting its wire sequence. */
    fun adoptActiveClock() {
        stagedClock = null
        requestFullRefresh()
    }

    private fun currentEpoch(): Long? {
        val staged = stagedClock ?: return app.castTimingEpoch
        return staged()?.epoch
    }
    // Owner coroutine closes after its current worker has drained.
    override fun close() {
        mapSampler?.close(); mapSampler=null; mapSamplerOwner=null
        prediction?.close(); prediction=null
        towerSampler?.close(); towerSampler=null; lastTowerSample=null
    }
    private var geometryId = ""
    private var rowsText = ""
    private val tableFingerprint = CastTableFingerprint()
    private var rowsId = 0L
    private var rows = JSONArray()
    private var stoppedDrivers = JSONArray()
    private var lastTableUtc = Long.MIN_VALUE
    private var lastTableElapsed = Long.MIN_VALUE
    private var lastHealthAt = Long.MIN_VALUE
    private var sentFrames = 0L
    private var sentTables = 0L
    private var lane: PitWindow.GrandVisor? = null
    private var exits: PitWindow.ExitIndex? = null
    private var profileDriver: String? = null
    private var laneAt = Long.MIN_VALUE
    private var laneTiming: SessionTiming? = null
    private var pitGeometry: TrackGeometry? = null
    private var pitProjectionNative = false
    private var pitProjection: NativeCircuitProjection? = null
    private var profileKey: Pair<Long, Long>? = null
    private var profile = LapProfile.EVEN
    private var sequence = 0L
    internal val lastIssuedSequence get()=sequence
    internal val lastIssuedGeometry get()=geometryId
    internal val lastIssuedTable get()=rowsId
    private var lastPlaybackId = ""
    private val publicationEpoch = CastTimingPublicationEpoch()
    private var lastFullSnapshotAt = Long.MIN_VALUE
    private var sourceTiming: SessionTiming? = null
    private var geometry: JSONObject? = null
    private var lastFrameAt = Long.MIN_VALUE
    private var mapSamplerOwner: SessionTiming? = null
    private var mapSampler: OverlayPositionSampler? = null
    private var mapSamplerNative = false
    private var prediction: NativeCastPrediction? = null
    private var lastTowerSample: TowerSample? = null
    private var towerSampler: OverlayTowerSampler? = null
    private var towerSamplerNative = false
    private val overtakePublication = CastOvertakePublication()

    // Dropped batches never leave the receiver permanently referencing an
    // unsent geometry or table. The next permitted sample sends all three.
    private val publicationMutex=Mutex()
    private var refreshSerial=0L
    fun requestFullRefresh() { refreshSerial++;lastFullSnapshotAt = Long.MIN_VALUE }

    suspend fun messages(playbackId: String,
        receiverPredictionSteps: Int = CastTimingProtocol.V1_SEND_PREDICTION_STEPS,
        receiverOvertakes: Boolean = false
    ): List<JSONObject> = publicationMutex.withLock {
        messagesOwned(playbackId,receiverPredictionSteps,receiverOvertakes,false)
    }

    /** In-process only: owned envelopes already validated against the same
     * wire bound. Never construct these from untrusted receiver packets. */
    class LocalBatch internal constructor(internal val messages:List<JSONObject>)
    suspend fun localMessages(playbackId:String):LocalBatch = publicationMutex.withLock {
        LocalBatch(messagesOwned(playbackId,CastTimingProtocol.V1_SEND_PREDICTION_STEPS,true,true))
    }

    private suspend fun messagesOwned(playbackId:String,receiverPredictionSteps:Int,receiverOvertakes:Boolean,local:Boolean):List<JSONObject> {
        val refresh=refreshSerial
        val options=CastTimingProtocol.captureOptions(app)
        val pitOptions = PitCircleOptions.capture(app)
        val density=context.resources.displayMetrics.density
        val fontScale=context.resources.configuration.fontScale
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val staged = if (stagedClock != null) stagedClock?.invoke() ?: return emptyList() else null
        val epoch = staged?.epoch ?: app.castTimingEpoch
        val epochChanged = publicationEpoch.requiresSample(epoch)
        // A seek is a new timing generation, not ordinary 200ms motion.
        // Publish the newly sampled table with the next matching frame.
        if (!epochChanged && lastPlaybackId == playbackId && lastFrameAt != Long.MIN_VALUE &&
            elapsed - lastFrameAt < CastTimingProtocol.POSITION_STEP_MS) return emptyList()
        // Stage wire counters separately from sampler caches. A cancelled
        // worker or failed split must not issue a sequence or hide geometry
        // and table prerequisites from the next publication.
        val changingLoad = lastPlaybackId != playbackId
        var nextGeometryId = if (changingLoad) "" else geometryId
        val nextSequence = sequence + 1
        val resend = epochChanged || changingLoad ||
            lastFullSnapshotAt == Long.MIN_VALUE || elapsed - lastFullSnapshotAt >= 5_000
        if (changingLoad) {
            // Never mutate an already published geometry envelope for another load.
            sourceTiming = null
            exits = null
            laneTiming = null
            laneAt = Long.MIN_VALUE
            lane = null
            profileKey = null
            profile = LapProfile.EVEN
            geometry = null
            rows = JSONArray()
            stoppedDrivers = JSONArray()
            lastTableUtc = Long.MIN_VALUE
            lastTableElapsed = Long.MIN_VALUE
            mapSamplerOwner = null
            mapSampler?.close(); mapSampler = null
            prediction?.close(); prediction = null
            lastTowerSample = null
            towerSampler?.close(); towerSampler = null
        }
        val timing = app.timing
        val timingSnapshotKey=currentTimingOverlayKey(app.timingOverlayOwner,timing)
        val oldTiming = sourceTiming
        val timingReplaced = timing !== oldTiming
        val position = staged?.positionMs ?: app.castTimingFramePositionMs()
        val now = staged?.raceUtcMs ?: app.mapTimeAt(position) ?: 0L
        val output = mutableListOf<JSONObject>()
        val nativeRequested = options.nativeRequested
        val hudEpoch = app.hudClockEpoch
        val activeTowerTiming = timing.takeIf { options.towerOpen }
        val towerOwnerChanged = if (activeTowerTiming == null) towerSampler != null else
            nativeRequested != towerSamplerNative || towerSampler?.updateSource(activeTowerTiming) != true
        if (towerOwnerChanged) {
            towerSampler?.close()
            lastTowerSample = null
            towerSamplerNative = nativeRequested
            towerSampler = activeTowerTiming?.let {
                OverlayTowerSampler(it, OverlayPerformanceProbe("pitwall-cast-tower-sample"), nativeRequested)
            }
        }
        if (timing != null) {
            // Replay geometry is immutable within a published session snapshot.
            if (oldTiming == null || geometry?.optString("playbackId") != playbackId || timing.live && (timingReplaced || resend) ||
                oldTiming.outline !== timing.outline || oldTiming.drivers !== timing.drivers ||
                oldTiming.corners !== timing.corners || oldTiming.marshalSectors !== timing.marshalSectors ||
                oldTiming.hasStartFinish != timing.hasStartFinish || oldTiming.startLine != timing.startLine ||
                oldTiming.type != timing.type || oldTiming.name != timing.name) {
                geometry = withContext(Dispatchers.Default) {
                    CastTimingProtocol.geometry(timing).put("playbackId",playbackId)
                }
            }
            sourceTiming = timing
            val currentGeometry = requireNotNull(geometry)
            val id = currentGeometry.getString("id")
            if (id != nextGeometryId) {
                nextGeometryId = id
                lastTableUtc = Long.MIN_VALUE
                output += currentGeometry
            } else if (resend) output += currentGeometry
            if (options.towerOpen) {
                val driverLabelsChanged = oldTiming?.drivers !== timing.drivers
                // Tower telemetry need not re-serialize up to 24 full rows for every 200ms
                // car-motion packet. 500ms keeps sector/speed/gear updates responsive while
                // leaving the receiver's GPU and main thread time to draw smooth 60Hz dots.
                if (epochChanged || lastTableUtc == Long.MIN_VALUE ||
                    lastTableElapsed == Long.MIN_VALUE ||
                    elapsed < lastTableElapsed ||
                    elapsed - lastTableElapsed >= 500L ||
                    driverLabelsChanged || towerOwnerChanged) {
                    val sampler=requireNotNull(towerSampler)
                    withContext(Dispatchers.Default) {
                        val speeds = timing.speeds
                        val sample = timing.sharedSamples.tower.read(hudEpoch, now, if (nativeRequested) 1 else 0,
                            timing.towerThroughUtc, speeds) { sampler.sample(now, speeds) }
                        if (sample !== lastTowerSample || driverLabelsChanged || towerOwnerChanged) {
                            rows=CastTimingProtocol.table(timing,now,sample)
                            stoppedDrivers=CastTimingProtocol.stoppedDrivers(timing,now,sample)
                            lastTowerSample=sample
                        }
                    }
                    lastTableUtc = now
                    lastTableElapsed = elapsed
                }
            } else if (rows.length() > 0 || stoppedDrivers.length() > 0) {
                rows = JSONArray()
                stoppedDrivers = JSONArray()
                lastTableUtc = Long.MIN_VALUE
                lastTableElapsed = Long.MIN_VALUE
            }
        } else {
            if (rows.length() > 0 || stoppedDrivers.length() > 0) {
                rows = JSONArray(); stoppedDrivers = JSONArray()
            }
            nextGeometryId = ""; geometry = null; sourceTiming = null
        }
        val text = withContext(Dispatchers.Default) { tableFingerprint.text(rows,stoppedDrivers) }
        val changedTable = changingLoad || nextGeometryId != geometryId || text != rowsText || rowsId == 0L
        val nextTableId = if (changedTable) rowsId + 1 else rowsId
        if (changedTable || resend) {
            output += JSONObject().put("version", 1).put("kind", "table").put("playbackId", playbackId)
                .put("id", nextTableId).put("clockEpoch", epoch).put("rows", rows).put("stoppedDrivers", stoppedDrivers)
        }
        val pitTiming = timing.takeIf { options.mapMode == MapMode.PIT ||
            (options.mapMode != MapMode.OFF && pitOptions.driver != null) }
        // Preferences and layout still belong to the UI owner. Only immutable
        // race inputs are captured by the worker that builds the motion frame.
        val savedPitLoss = pitTiming?.let { app.savedPitLoss(it.circuitKey) }
        val activeMapTiming = timing.takeIf { options.mapMode != MapMode.OFF }
        val (message, carCount) = withContext(Dispatchers.Default) {
            // Same per-driver cursor and gap rules as the native track map.
            // One publisher owns these samplers. No cursor state crosses the wire.
            if (activeMapTiming !== mapSamplerOwner || nativeRequested != mapSamplerNative) {
                mapSampler?.close()
                prediction?.close()
                mapSamplerOwner = activeMapTiming
                mapSamplerNative = nativeRequested
                prediction = if (nativeRequested) activeMapTiming?.let(::NativeCastPrediction) else null
                mapSampler = activeMapTiming?.let {
                    OverlayPositionSampler(it, OverlayPerformanceProbe("pitwall-cast-sender-position"), nativeRequested)
                }
            }
            val cars = activeMapTiming?.let { source ->
                source.sharedSamples.cars.read(hudEpoch, now, if (nativeRequested) 1 else 0,
                    if (source.beforePositions(now)) 1L else 0L, null) { requireNotNull(mapSampler).sample(now) }
            }.orEmpty()
            val leader = timing?.let { leaderAt(it, now) }
            val basis = samplePitBasis(pitTiming, now, leader, nativeRequested, savedPitLoss)
            val projection = pitProjection
            // A chosen driver's ghost and the pit circle consume the same measured
            // positions. Reuse one batch (or one JVM calculation per car) for both.
            val fractions = if (pitTiming != null && basis?.referenceMs != null &&
                cars.any { it.number == pitOptions.driver }) {
                if (projection?.project(cars) == true) projection.fractions else FloatArray(cars.size) { index ->
                    val car = cars[index]
                    pitTiming.geometry.progress(car.x, car.y)
                }
            } else null
            val stop = if (basis != null && fractions != null) pitStopNow(basis, pitOptions.driver,
                cars.mapIndexed { index, car -> car.number to fractions[index] }) else null
            val circle = if (options.mapMode == MapMode.PIT && pitTiming != null && basis != null)
                pitCircleData(pitTiming, now, basis, pitOptions, cars, projection, carFractions = fractions) else null
            CastTimingProtocol.encodeFrame(nextGeometryId,position,now,density,fontScale,
                options,timing,leader,rows,circle,stop,cars,receiverPredictionSteps,stoppedDrivers,
                prediction?.sample(now,receiverPredictionSteps)) to cars.size
        }
        if (currentEpoch()!=epoch || refreshSerial!=refresh || options!=CastTimingProtocol.captureOptions(app) ||
            timingSnapshotKey!=currentTimingOverlayKey(app.timingOverlayOwner,app.timing) ||
            pitOptions!=PitCircleOptions.capture(app)) {
            requestFullRefresh()
            return emptyList()
        }
        if (resend) android.util.Log.i("PitwallCast", "TIMING_SAMPLE positionMs=$position utc=$now " +
            "rows=${rows.length()} cars=$carCount trackStart=${timing?.firstTrackUtc} trackEnd=${timing?.lastTrackUtc}")
        if(receiverOvertakes&&timing!=null&&app.bakedCastSession==null){
            val options=app.settings.activeOvertakeOptions
            val owner=Triple(playbackId,epoch,timingOverlayKey(app.timingOverlayOwner,timing,timing.radioBase,timing.live,timing.startUtcMs))
            val payload=overtakePublication.sample(owner,options,timing,now,position,nativeRequested,app.overtakePlaybackReady())
            if(currentEpoch()!=epoch||app.settings.activeOvertakeOptions!=options||
                owner.third!=currentTimingOverlayKey(app.timingOverlayOwner,app.timing)){
                overtakePublication.clear();requestFullRefresh();return emptyList()
            }
            if(payload!=null)message.put("overtakes",CastOvertakeWire.encode(payload))
        }else overtakePublication.clear()
        message.remove("rows")
        message.remove("stoppedDrivers")
        output += message.put("playbackId", playbackId).put("tableId", nextTableId).put("sequence", nextSequence).put("clockEpoch", epoch)
        val packets = withContext(Dispatchers.Default) {
            if(local) output.onEach(TimingMessageChunks::validateLocal).toList()
            else output.flatMap(TimingMessageChunks::split)
        }
        // Worker completion may race a seek, a new layout, or a transport
        // request to resend prerequisites. Never retire that newer request.
        if (currentEpoch()!=epoch || refreshSerial!=refresh || options!=CastTimingProtocol.captureOptions(app) ||
            timingSnapshotKey!=currentTimingOverlayKey(app.timingOverlayOwner,app.timing) ||
            pitOptions!=PitCircleOptions.capture(app)) {
            requestFullRefresh()
            return emptyList()
        }
        // Only a complete encoded batch can retire the forced seek sample.
        // A failed sample/chunk split must still resample on the next attempt.
        lastPlaybackId = playbackId
        lastFrameAt = elapsed
        geometryId = nextGeometryId
        rowsText = text
        rowsId = nextTableId
        sequence = nextSequence
        sentFrames = if (changingLoad) 1L else sentFrames + 1
        if (changedTable || resend) sentTables = if (changingLoad) 1L else sentTables + 1
        publicationEpoch.commit(epoch)
        if (resend) lastFullSnapshotAt = elapsed
        if (lastHealthAt == Long.MIN_VALUE || elapsed < lastHealthAt ||
            elapsed - lastHealthAt >= 5_000L) {
            android.util.Log.i("PitwallCast", "TIMING_TX_HEALTH frames=$sentFrames tables=$sentTables " +
                "rows=${rows.length()} cars=$carCount packets=${packets.size} " +
                "tableId=$rowsId epoch=$epoch positionMs=$position")
            lastHealthAt = elapsed
        }
        return packets
    }
    private fun samplePitBasis(timing: SessionTiming?, now: Long, leader: String?, native: Boolean, saved: Long?): PitBasis? {
        val geometry = timing?.geometry
        if (pitGeometry !== geometry || pitProjectionNative != native) {
            pitGeometry = geometry
            pitProjectionNative = native
            pitProjection = geometry?.takeIf { native }?.let(::NativeCircuitProjection)
            // Recompute cached measurements if the projection backend changes.
            exits = null
            laneTiming = null
            laneAt = Long.MIN_VALUE
            profileKey = null
            profile = LapProfile.EVEN
        }
        if (timing == null) {
            exits = null
            laneTiming = null
            lane = null
            laneAt = Long.MIN_VALUE
            profileKey = null
            profile = LapProfile.EVEN
            return null
        }
        fun progress(x: Float, y: Float) = pitProjection?.progress(x, y) ?: timing.geometry.progress(x, y)
        val laps = leader?.let { timing.laps[it] }
        val green = laps?.recentLapWindows(laps.crossingTimeline.floorIndex(now), PitWindow.REFERENCE_LAPS) { start, end ->
            laps.pitStops.none { (entry, exit) -> entry < end && exit > start } &&
                timing.flags.at((start + end) / 2, native).track == TrackCondition.CLEAR
        }.orEmpty()
        val reference = if (green.isNotEmpty()) green.sumOf { (start, end) -> end - start } / green.size
            else laps?.typicalLapMs(now) ?: laps?.at(now)?.lastLap?.time?.let(PitWindow::lapTimeMs)
        val key = green.lastOrNull()
        if (key != profileKey || leader != profileDriver || timing !== laneTiming) {
            profileKey = key
            profileDriver = leader
            profile = if (leader != null && key != null) timing.tracks[leader]?.let { track ->
                LapProfile.from((key.first..key.second step 200L).mapNotNull { t ->
                    track.at(t)?.let { (x, y) -> (t - key.first) to progress(x, y) }
                }, key.second - key.first)
            } ?: LapProfile.EVEN else LapProfile.EVEN
        }
        if (timing !== laneTiming) exits = PitWindow.ExitIndex(timing)
        val through = checkNotNull(exits).through(now)
        if (timing !== laneTiming || through != laneAt) {
            lane = if (through == Long.MIN_VALUE) null else PitWindow.GrandVisor(timing, ::progress, through)
            laneAt = through
            laneTiming = timing
        }
        return PitBasis(leader, green, reference, profile, lane, saved, lane?.lossMs ?: saved ?: PitWindow.TYPICAL_LOSS_MS)
    }
}

/** The table arrays are immutable after publication by CastTimingPublisher.
 * Fingerprint their content once per replacement, not on every unchanged
 * tower sample or resend. Retain only the current pair and its string. */
internal class CastTableFingerprint {
    private var rows: JSONArray? = null
    private var stops: JSONArray? = null
    private var value = ""
    fun text(nextRows: JSONArray, nextStops: JSONArray): String {
        if (rows !== nextRows || stops !== nextStops) {
            value = nextRows.toString() + nextStops.toString()
            rows = nextRows
            stops = nextStops
        }
        return value
    }
}
