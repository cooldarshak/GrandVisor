package app.grandvisor

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

/** A circuit traced in an earlier session, kept so a live session has its map from the start. */
class SavedOutline(val outline: FloatArray, val hasStartFinish: Boolean) {
    fun toJson(): String = JSONObject()
        .put("outline", JSONArray(outline.map { it.toDouble() }))
        .put("hasStartFinish", hasStartFinish)
        .toString()

    companion object {
        fun fromJson(text: String?): SavedOutline? = runCatching {
            val j = JSONObject(text ?: return null)
            val a = j.getJSONArray("outline")
            SavedOutline(FloatArray(a.length()) { a.getDouble(it).toFloat() }, j.getBoolean("hasStartFinish"))
        }.getOrNull()
    }
}

/**
 * F1's live timing, as it happens, over its SignalR Core hub (the feed MultiViewer and FastF1
 * use). Needs the F1 TV subscription token, like the archive. Keeps everything received and
 * hands out a [SessionTiming] built from it every couple of seconds, so the map, the cards and
 * the lap states work on a live session exactly as on a replay. The broadcast runs well behind
 * the timing, so there's always data ahead of the picture.
 *
 * Messages are JSON separated by 0x1E. After the handshake, Subscribe returns each topic's state
 * so far (a completion, type 3); then every change arrives as a "feed" invocation (type 1) with
 * the topic, the change and its UTC time.
 */
class LiveTimingFeed(
    private val context: android.content.Context,
    private val token: String,
    private val userAgent: String,
    private val ref: SessionRef,
    private val saved: SavedOutline?,
    private val nativeRequested: () -> Boolean = { false },
) {
    private val archive = LiveTimingArchive(token, userAgent, nativeRequested)

    // Everything received, guarded by `this`.
    private val tracks = mutableMapOf<String, TrackBuilder>()
    private val nativePositionDecoderHolder=lazy{LiveTimingArchive.NativePositionRecordDecoder()}
    private val nativePositionDecoder by nativePositionDecoderHolder
    private var referencePositionRecords=0L
    private val speeds = mutableMapOf<String, SpeedBuilder>()
    private val driverList = JSONObject()
    private val overtakeHints = OvertakeHintLog()
    private val overtakeHistory = OvertakeLiveHistory()
    private val urgentOvertake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val overtakePrefs = context.getSharedPreferences("f1mv",android.content.Context.MODE_PRIVATE)
    private fun overtakesEnabled() = needsOvertakeTiming(overtakePrefs)
    private val timingLines = StreamText()
    private val timingF1Lines = StreamText()
    private val tyreLines = StreamText()
    private val weatherLines = StreamText()
    private val statusLines = StreamText()
    private val controlLines = StreamText()
    private data class ControlKey(val revision: Long, val start: Long, val offset: String?, val restrictions: Boolean)
    private var lastControl: Pair<ControlKey, LiveTimingArchive.ControlSummary>? = null
    /** The cars before connecting, from the archive: live timing only sends what happens from then on. */
    private var pastTracks: Map<String, TrackBuilder> = emptyMap()
    private var streamStart: Long? = null
    private var sessionType = ""
    private var sessionName = ""
    /** The race's lap count (CurrentLap, TotalLaps); F1 sends it for races only. */
    private var currentLap: Int? = null
    private var totalLaps: Int? = null
    private var sessionPath = ""
    private val radio = mutableListOf<RadioClip>()

    // Worked out from the above now and then: it gets slower to redo as the session goes on.
    private var parsedAt = 0L
    private var states = StateParse(emptyMap(), emptyList())
    private var laps: Map<String, DriverLaps> = emptyMap()
    private var tyres: Map<String, TyreLog> = emptyMap()
    private var weather: WeatherLog = WeatherLog.NONE
    private var traced: SavedOutline? = saved
    private var tracedAt = 0L
    private var corners: List<Corner>? = null
    private var sectors: List<Corner> = emptyList()
    private val trackStatusLines = StreamText()
    private val clockLines = StreamText()
    private var parts: List<Pair<Long, Int>> = emptyList()
    /** The track's offset from GMT ("02:00:00"), for restart times given in local time. */
    private var gmtOffset: String? = null
    /** The published circuit shape, used until a lap with its finish line is traced. */
    private var circuitOutline: FloatArray? = null
    private var publishedGeometry: TrackGeometry? = null
    private val topicCounts = mutableMapOf<String, Int>()

    /** A track this session traced for itself, worth keeping for next time. */
    var newOutline: SavedOutline? = null
        private set

    /**
     * Follows the shared live connection until cancelled: first what it has kept of the session,
     * then each change. [onTiming] gets each new picture of the session; [onStatus] a line for
     * the map sheet (null when all is well). Ends with an error if live timing moves on to
     * another session.
     */
    suspend fun run(onTiming: (SessionTiming) -> Unit, onStatus: (String?) -> Unit): Nothing = coroutineScope {
        val handle = LiveConnection.open(context, token, userAgent)
        val moved = kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            launch {
                var first = true
                var lastSnapshotFinished = 0L
                while (true) {
                    if (first) delay(250L) else {
                        val urgent = kotlinx.coroutines.withTimeoutOrNull(REFRESH_MS) {
                            urgentOvertake.receive(); true
                        } == true
                        if (urgent) delay((OVERTAKE_MIN_REFRESH_MS -
                            (android.os.SystemClock.elapsedRealtime() - lastSnapshotFinished)).coerceAtLeast(0L))
                    }
                    // All pending rank/hint changes are included in the next
                    // immutable snapshot; no separate parser or worker.
                    urgentOvertake.tryReceive()
                    val timing = withContext(Dispatchers.Default) { snapshot() }
                    if (moved.isCompleted) return@launch
                    lastSnapshotFinished = android.os.SystemClock.elapsedRealtime()
                    first = timing == null
                    if (timing != null) {
                        onTiming(timing)
                        onStatus(if (timing.outline.size >= 8) null else "Live map: waiting for the circuit…")
                    }
                    if (timing != null && timing.tracks.isEmpty()) onStatus("Live timing is connected, but F1 isn't sending car positions")
                }
            }
            launch(Dispatchers.IO) { backfill() }
            // The circuit's own outline and corners, so the track is up before any car has done a
            // lap since connecting. A traced lap from an earlier session (with its finish line) wins.
            if (corners == null) launch(Dispatchers.IO) {
                val circuit = ref.circuitKey?.let { runCatching { archive.fetchCircuit(it, ref.year) }.getOrNull() }
                synchronized(this@LiveTimingFeed) {
                    corners = circuit?.corners.orEmpty()
                    sectors = circuit?.sectors.orEmpty()
                    circuit?.outline?.takeIf { it.size >= 8 }?.let { circuitOutline = it }
                }
                Log.i(TAG, "circuit ${ref.circuitKey}: ${circuit?.outline?.size?.div(2)} outline points, ${corners?.size} corners")
            }
            launch {
                LiveTimingArchive.ArchiveInflater().use { inflater ->
                    val reportStatus = onStatus
                    val listener = object : LiveConnection.Listener {
                        override fun onMessage(message: LiveConnection.Message) =
                            receive(message.topic, message.data, message.utc, message.opening,
                                message.subscriptionSnapshot, inflater)
                        override fun onStatus(status: String?) = reportStatus(status)
                        override fun onSessionChanged() { moved.complete(Unit) }
                    }
                    LiveConnection.listen(listener) {
                        synchronized(this@LiveTimingFeed) { parsedAt = 0L }
                    }
                }
            }
            moved.await()
            throw IOException("live timing moved on to another session")
        } finally {
            // Connection cleanup may involve file I/O; never wait on the UI thread.
            withContext(NonCancellable + Dispatchers.IO) { handle.close() }
        }
    }

    /** One topic's change (or its state on subscribing). */
    private fun receive(topic: String, data: Any?, utc: Long, opening: Boolean, subscriptionSnapshot: Boolean,
                        inflater: LiveTimingArchive.ArchiveInflater) {
        if (data == null) return
        // One listener consumes the ordered inbox. Inflate outside the
        // shared monitor so snapshots can capture the previous revision.
        val decoded = if (topic == "Position.z" || topic == "CarData.z")
            runCatching { inflater.decode(data.toString()) }.getOrNull() ?: return else null
        val carData = if (topic == "CarData.z") runCatching { JSONObject(requireNotNull(decoded)) }.getOrNull() else null
        synchronized(this) {
            val seen = (topicCounts[topic] ?: 0) + 1
            topicCounts[topic] = seen
            val incidentBefore = overtakeHistory.incidentRevision
            if (topic == "TimingData" || topic == "TimingDataF1") {
                overtakeHistory.thresholdMs = overtakePrefs.getInt("overtakeThresholdMs", 200)
                    .takeIf { it in 1..5000 } ?: 200
            }
            if (seen == 1 || seen % 500 == 0) Log.i(TAG, "$topic x$seen, ${tracks.size} cars tracked")
            val start = streamStart ?: (utc - HEAD_START_MS).also { streamStart = it }
            when (topic) {
                "Position.z" -> decoded?.let { payload ->
                    val requested=nativeRequested()
                    if(!requested||nativePositionDecoder.apply(payload,tracks,true)==null)
                        runCatching{JSONObject(payload)}.getOrNull()?.let{
                            archive.addPositions(it,tracks,requested)
                            referencePositionRecords++
                        }
                }
                "CarData.z" -> carData?.let { archive.addCarData(it, speeds, nativeRequested()) }
                "DriverList" -> (data as? JSONObject)?.let { merge(driverList, it) }
                "SessionInfo" -> (data as? JSONObject)?.let { info ->
                    info.optString("Type").takeIf { it.isNotEmpty() }?.let { sessionType = it }
                    info.optString("Name").takeIf { it.isNotEmpty() }?.let { sessionName = it }
                    info.optString("Path").takeIf { it.isNotEmpty() }?.let { sessionPath = it }
                    info.optString("GmtOffset").takeIf { it.isNotEmpty() }?.let { gmtOffset = it }
                }
                "TeamRadio" -> (data as? JSONObject)?.let { archive.addRadio(it, radio) }
                "LapCount" -> (data as? JSONObject)?.let { count ->
                    if (count.has("CurrentLap")) currentLap = count.optInt("CurrentLap")
                    if (count.has("TotalLaps")) totalLaps = count.optInt("TotalLaps")
                }
                "OvertakeSeries" -> if (overtakesEnabled()&&data is JSONObject) {
                    if(overtakeHints.add(data)&&!subscriptionSnapshot)urgentOvertake.trySend(Unit)
                }
                "TimingData" -> {
                    append(timingLines, start, utc, data, opening)
                    if(overtakesEnabled()&&data is JSONObject&&
                        overtakeHistory.accept(data,utc,subscriptionSnapshot,true))urgentOvertake.trySend(Unit)
                }
                "TimingDataF1" -> {
                    append(timingF1Lines, start, utc, data, opening)
                    if(overtakesEnabled()&&data is JSONObject&&
                        overtakeHistory.accept(data,utc,subscriptionSnapshot,false))urgentOvertake.trySend(Unit)
                }
                "TimingAppData" -> append(tyreLines, start, utc, data, opening)
                "WeatherData" -> append(weatherLines, start, utc, data, opening)
                "SessionStatus" -> append(statusLines, start, utc, data, opening)
                "RaceControlMessages" -> append(controlLines, start, utc, data, opening)
                "TrackStatus" -> append(trackStatusLines, start, utc, data, opening)
                "ExtrapolatedClock" -> append(clockLines, start, utc, data, opening)
            }
            if (incidentBefore != overtakeHistory.incidentRevision) {
                parsedAt = 0L
                urgentOvertake.trySend(Unit)
            }
            if (!subscriptionSnapshot && (topic == "RaceControlMessages" || topic == "TrackStatus")) urgentOvertake.trySend(Unit)
        }
    }

    /** Adds a change as a jsonStream line ("HH:MM:SS.mmm" + JSON), the form the archive parsers read. */
    private fun append(to: StreamText, start: Long, utc: Long, data: Any, opening: Boolean = false) {
        val offset = if (opening) 0L else (utc - start).coerceAtLeast(0)
        val line = streamLine(offset, data.toString())
        // Any changes that beat the state here came after it.
        to.append(line, opening)
    }

    /**
     * One topic as jsonStream text: the state on first subscribing (or, once the archive has
     * been read, the session up to then) and the changes since.
     */
    private class StreamText {
        private val opening = StringBuilder()
        private val lines = StringBuilder()
        var revision = 0L
            private set
        private var prefixGeneration = 0L
        data class Cursor(val prefixGeneration: Long, val length: Int)
        fun cursor() = Cursor(prefixGeneration, lines.length)
        fun canAppend(previous: Cursor?) = previous != null && previous.prefixGeneration == prefixGeneration &&
            previous.length <= lines.length
        fun slice(previous: Cursor?, through: Cursor = cursor()): String? {
            if (through.prefixGeneration != prefixGeneration || through.length > lines.length) return null
            return if (canAppend(previous) && previous!!.length <= through.length)
                lines.substring(previous.length, through.length)
            else (past ?: opening.toString()) + lines.substring(0, through.length)
        }
        var past: String? = null
            set(value) {
                field = value
                prefixGeneration++
                revision++
            }
        fun append(line: String, initial: Boolean) {
            if (initial) {
                opening.insert(0, line)
                prefixGeneration++
            } else lines.append(line)
            revision++
        }
        override fun toString(): String = (past ?: opening.toString()) + lines
    }

    /**
     * The session before connecting, from F1's archive, which it writes as the session goes.
     * Without it, a picture from before then (started from the beginning, or wound back) had
     * every car standing where it was first seen. Tried again while the archive lags behind.
     */
    private suspend fun backfill() {
        repeat(BACKFILL_TRIES) {
            val path = synchronized(this) { sessionPath }
            val joined = synchronized(this) { streamStart }?.plus(HEAD_START_MS)
            if (path.isEmpty() || joined == null) {
                delay(1_000)
                return@repeat
            }
            try {
                val positions = archive.fetchStream(path + "Position.z.jsonStream")
                val archiveStart = archive.streamStart(archive.fetchStream(path + "Heartbeat.jsonStream"), positions)
                val cars = archive.parsePositions(positions,nativeRequested())
                val topics = listOf("TimingData" to timingLines, "TimingDataF1" to timingF1Lines,
                    "RaceControlMessages" to controlLines, "TrackStatus" to trackStatusLines,
                    "TimingAppData" to tyreLines, "SessionStatus" to statusLines,
                    "WeatherData" to weatherLines, "ExtrapolatedClock" to clockLines)
                val throttled = java.util.concurrent.atomic.AtomicBoolean()
                val limit = Semaphore(3)
                val updates = coroutineScope {
                    topics.map { (topic, target) -> async {
                        limit.withPermit {
                            if (throttled.get()) return@withPermit null
                            try {
                                val raw = archive.fetchStream("$path$topic.jsonStream")
                                coroutineContext.ensureActive()
                                target to rebaseStream(raw, archiveStart, joined - HEAD_START_MS, joined)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                if (failure is TimingArchiveHttpException && failure.status == 429) throttled.set(true)
                                Log.w(TAG, "archive topic=$topic failed type=${failure.javaClass.simpleName}")
                                null
                            }
                        }
                    } }.awaitAll().filterNotNull()
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val reaches = cars.values.maxOfOrNull { it.build().endMs } ?: 0L
                synchronized(this) {
                    if (path != sessionPath || streamStart != joined - HEAD_START_MS) return
                    if (cars.isNotEmpty()) pastTracks = cars
                    // A partial retry cannot erase a previously valid topic.
                    for ((target, history) in updates) {
                        if (history.isNotBlank() && target.past != history) target.past = history
                    }
                    parsedAt = 0L
                }
                Log.i(TAG, "archive backfill: ${cars.size} cars, reaching ${(joined - reaches) / 1000}s before connecting")
                if (joined - reaches < BACKFILL_GAP_MS && !throttled.get()) return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Refused (403) until F1 publishes it, after the session.
                Log.w(TAG, "archive backfill: ${e.message}")
            }
            delay(BACKFILL_RETRY_MS)
        }
    }

    /** Partial updates fill in or change fields; nested objects merge the same way. */
    private fun merge(into: JSONObject, from: JSONObject) {
        from.keys().forEach { key ->
            val value = from.get(key)
            val existing = into.optJSONObject(key)
            if (value is JSONObject && existing != null) merge(existing, value) else into.put(key, value)
        }
    }

    private data class HistoryRevision(val start: Long, val primary: Long, val supplement: Long,
                                       val tyres: Long, val weather: Long)
    private data class HistoryInput(val revision: HistoryRevision, val primary: String?, val supplement: String?,
                                    val tyres: String?, val weather: String?, val native: Boolean,
                                    val reset: Boolean, val primaryCursor: StreamText.Cursor,
                                    val supplementCursor: StreamText.Cursor)
    private var parsedRevision: HistoryRevision? = null
    private var retainedLaps: DriverTimingParser.RetainedLiveHistory? = null
    private var primaryCursor: StreamText.Cursor? = null
    private var supplementCursor: StreamText.Cursor? = null
    private var parsedNative: Boolean? = null

    private data class SnapshotMeta(
        val type: String, val name: String, val path: String, val corners: List<Corner>,
        val sectors: List<Corner>, val radio: List<RadioClip>, val currentLap: Int?,
        val totalLaps: Int?, val gmtOffset: String?, val status: String,
        val controlKey: ControlKey, val controlUpdate: String?, val trackStatus: String, val clock: String,
    )

    /** Only capture mutable inputs under the receive monitor. The expensive
     * history parsers run on the single snapshot coroutine, outside that monitor. */
    private fun snapshot(): SessionTiming? {
        val start = synchronized(this) { streamStart } ?: return null
        val now = System.currentTimeMillis()
        val prior = parsedRevision?.takeIf { it.start == start }
        val native = nativeRequested()
        val parseInput = synchronized(this) {
            if (now - parsedAt <= PARSE_MS) null else {
                parsedAt = now
                val revision = HistoryRevision(start, timingLines.revision, timingF1Lines.revision,
                    tyreLines.revision, weatherLines.revision)
                if (revision == prior && parsedNative == native) null else {
                    val reset = parsedNative != native || prior == null || (native && retainedLaps == null) ||
                        !timingLines.canAppend(primaryCursor) || !timingF1Lines.canAppend(supplementCursor)
                    val historyChanged = reset || revision.primary != prior?.primary || revision.supplement != prior?.supplement
                    HistoryInput(revision,
                        if (!historyChanged) null else if (native) timingLines.slice(primaryCursor.takeUnless { reset }) else timingLines.toString(),
                        if (!historyChanged) null else if (native) timingF1Lines.slice(supplementCursor.takeUnless { reset }) else timingF1Lines.toString(),
                        if (revision.tyres != prior?.tyres) tyreLines.toString() else null,
                        if (revision.weather != prior?.weather) weatherLines.toString() else null,
                        native, reset, timingLines.cursor(), timingF1Lines.cursor())
                }
            }
        }
        parseInput?.let { input ->
            val parseStarted = android.os.SystemClock.elapsedRealtime()
            var retry = false
            input.primary?.let { text ->
                if (input.native) {
                    runCatching {
                        var reset = input.reset
                        var primary = text
                        var supplement = input.supplement.orEmpty()
                        var owner = if (reset) DriverTimingParser.RetainedLiveHistory(start, true)
                            else checkNotNull(retainedLaps)
                        var next = owner.append(primary, supplement)
                        if (next == null) {
                            // Late cross-topic records cannot be consumed out of order.
                            // Rebuild exactly through the captured cursors, without
                            // accidentally including a newer receive revision.
                            val full = synchronized(this) {
                                timingLines.slice(null, input.primaryCursor) to
                                    timingF1Lines.slice(null, input.supplementCursor)
                            }
                            primary = checkNotNull(full.first)
                            supplement = checkNotNull(full.second)
                            reset = true
                            owner = DriverTimingParser.RetainedLiveHistory(start, true)
                            next = checkNotNull(owner.append(primary, supplement))
                        }
                        val nextStates = owner.states()
                        val newParts = archive.parseParts(primary, start)
                        val nextParts = if (reset) newParts else if (newParts.isEmpty()) parts else parts + newParts
                        laps = next
                        states = nextStates
                        parts = nextParts
                        retainedLaps = owner
                    }.onFailure {
                        retainedLaps = null
                        retry = true
                    }
                } else {
                    if (input.revision.primary != prior?.primary || parsedNative != input.native) {
                        runCatching { archive.parseStates(text, start) }.onSuccess { states = it }.onFailure { retry = true }
                        runCatching { archive.parseParts(text, start) }.onSuccess { parts = it }.onFailure { retry = true }
                    }
                    runCatching { DriverTimingParser.parse(text, start, input.supplement.orEmpty(), false) }
                        .onSuccess { laps = it }.onFailure { retry = true }
                    retainedLaps = null
                }
            }
            input.tyres?.let { text ->
                runCatching { TyreParser.parse(text, start) }.onSuccess { tyres = it }.onFailure { retry = true }
            }
            input.weather?.let { text ->
                runCatching { WeatherParser.parse(text, start) }.onSuccess { weather = it }.onFailure { retry = true }
            }
            // Retry failed projections at the ordinary cadence. A later append/backfill always
            // invalidates the captured revision, including corrections with an identical timestamp.
            if (!retry) {
                parsedRevision = input.revision
                parsedNative = input.native
                primaryCursor = input.primaryCursor
                supplementCursor = input.supplementCursor
            } else {
                // A partially accepted revision must never be appended twice.
                retainedLaps = null
            }
            Log.i(TAG, "LIVE_HISTORY_PARSE elapsedMs=${android.os.SystemClock.elapsedRealtime() - parseStarted}")
        }
        val captureStarted = android.os.SystemClock.elapsedRealtime()
        val (built, builtSpeeds) = synchronized(this) {
            (tracks.keys + pastTracks.keys).associateWith { number ->
                tracks[number]?.build(pastTracks[number],native) ?: pastTracks.getValue(number).build(null,native)
            } to speeds.mapValues { it.value.build(native) }
        }
        val drivers = archive.parseDrivers(JSONObject(synchronized(this) { driverList.toString() }))
        val includeRestrictions = overtakesEnabled()
        val meta = synchronized(this) {
            val key = ControlKey(controlLines.revision, start, gmtOffset, includeRestrictions)
            SnapshotMeta(sessionType, sessionName, sessionPath, corners.orEmpty(), sectors,
                radio.toList(), currentLap, totalLaps, gmtOffset, statusLines.toString(),
                key, if (lastControl?.first == key) null else controlLines.toString(),
                trackStatusLines.toString(), clockLines.toString())
        }
        val rulings = meta.controlUpdate?.let { updated ->
            archive.summarizeControl(updated, start, meta.gmtOffset, includeRestrictions).also {
                lastControl = meta.controlKey to it
            }
        } ?: checkNotNull(lastControl).second
        // The published coordinate prefix is immutable until its last reader leaves.
        if (traced == null && now - tracedAt > TRACE_MS) {
            tracedAt = now
            val loop = archive.tracePublished(built.values)
            if (loop.isNotEmpty()) {
                val line = archive.findStartFinish(loop, states.crossings, built)
                traced = SavedOutline(if (line != null) archive.startAt(loop, line) else loop, line != null)
                if (line != null) newOutline = traced
            }
        }
        val shape = synchronized(this) { circuitOutline }
        val outline = traced ?: shape?.let {
            val line = archive.findStartFinish(it, states.crossings, built)
            SavedOutline(if (line != null) archive.startAt(it, line) else it, line != null)
        }
        val points = outline?.outline
        val previous = publishedGeometry
        val geometry = if (previous != null &&
            (points === previous.outline || points?.contentEquals(previous.outline) == true ||
                points == null && previous.outline.isEmpty())) previous
            else TrackGeometry(points ?: FloatArray(0)).also { publishedGeometry = it }
        val timing = SessionTiming(
            type = meta.type.ifEmpty { ref.title },
            name = meta.name.ifEmpty { ref.title },
            drivers = drivers,
            tracks = built,
            states = states.states,
            outline = geometry.outline,
            hasStartFinish = outline?.hasStartFinish == true,
            corners = meta.corners,
            startUtcMs = start + HEAD_START_MS,
            circuitKey = ref.circuitKey,
            startedUtc = runCatching { archive.parseSessionStarted(meta.status, start) }.getOrNull(),
            finishedUtc = rulings.chequered,
            marshalSectors = meta.sectors,
            flags = TrackFlags(
                rulings.sectors,
                runCatching { archive.parseTrackStatus(meta.trackStatus, start) }.getOrDefault(emptyList()),
                rulings.safetyCar,
                rulings.resumptions,
                rulings.red,
            ),
            laps = laps,
            radio = meta.radio.sortedBy { it.utc },
            radioBase = LiveTimingArchive.BASE + meta.path,
            tyres = tyres,
            currentLap = meta.currentLap,
            totalLaps = meta.totalLaps,
            clock = runCatching { SessionClock(archive.parseClock(meta.clock, start), parts) }.getOrDefault(SessionClock.NONE),
            live = true,
            weather = weather,
            geometry = geometry,
        ).also {
            synchronized(this) {
                if(overtakesEnabled()){
                    it.overtakeHints=overtakeHints.snapshot()
                    it.overtakeLiveRows=overtakeHistory.snapshot()
                }else {overtakeHistory.clear();overtakeHints.clear()}
            }
            if (overtakesEnabled()) it.overtakeRestrictions = rulings.restrictions
            it.directorControl = rulings.director
            it.speeds = builtSpeeds
            it.positionsFromUtc = built.values.filter { track -> track.endMs > 0 }.minOfOrNull { track -> track.startMs }
        }
        if(DiagnosticLogs.recording){
            val positionCounts=synchronized(this){
                val decoder=if(nativePositionDecoderHolder.isInitialized())nativePositionDecoder else null
                Triple(decoder?.acceptedRecords?:0L,decoder?.declinedRecords?:0L,referencePositionRecords)
            }
            val history=retainedLaps.takeIf{native}
            Log.i(TAG,"A3_LIVE_TIMING_ACTIVE requested=${if(native)"RUST" else "JVM"} " +
                "positionNativeLifetime=${positionCounts.first} positionDeclinedLifetime=${positionCounts.second} positionReferenceLifetime=${positionCounts.third} " +
                "towerNativeCurrentRevision=${history?.nativeRecords?:0} towerReferenceOrInvalidCurrentRevision=${history?.let{it.consumedRecords-it.nativeRecords}?:0} " +
                "towerNativeComplexRows=${history?.nativeComplexRows?:0} towerReferenceComplexRows=${history?.referenceComplexRows?:0} " +
                "nativeCoordinateTracks=${built.values.count{it.timeline.handle>0&&it.coordinates.handle>0}} coordinateTracks=${built.size} " +
                "nativeSpeedOwners=${builtSpeeds.values.count{it.speedValues.nativeBacked}} nativeGearOwners=${builtSpeeds.values.count{it.gearValues.nativeBacked}} telemetryDrivers=${builtSpeeds.size} " +
                "scope=ACCEPTED_RECORD_AND_PUBLISHED_OWNER_RECEIPTS_NOT_PHYSICAL_DISPLAY")
        }
        Log.i(TAG, "LIVE_SNAPSHOT elapsedMs=${android.os.SystemClock.elapsedRealtime() - captureStarted} cars=${built.size} outline=${geometry.outline.size / 2}")
        return timing
    }

    companion object {
        private const val TAG = "GrandVisorLive"
        private const val REFRESH_MS = 2_000L
        // Conflate simultaneous pit, incident, rank and gap changes. Limit
        // urgent snapshots to four per second even during a multi-car wave.
        private const val OVERTAKE_MIN_REFRESH_MS = 250L
        /**
         * How far before connecting the stream counts from: more than the picture can be behind,
         * and room for the session so far from the archive.
         */
        internal const val HEAD_START_MS = 12 * 3_600_000L
        // F1 publishes the archive once the session is over: keep asking for a few hours.
        private const val BACKFILL_TRIES = 180
        private const val BACKFILL_RETRY_MS = 120_000L
        /** The archive is close enough to the live timing once it reaches this near. */
        private const val BACKFILL_GAP_MS = 30_000L
        // Routine card updates only. Pit and incident transitions reset parsedAt immediately.
        private const val PARSE_MS = 10_000L
        private const val TRACE_MS = 20_000L
    }
}
