package app.grandvisor

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** Indexed data needed to draw both replay overlays and seek without parsing the source again. */
internal class ReplayCore(
    val path: String,
    val type: String,
    val drivers: Map<String, DriverInfo>,
    val tracks: Map<String, DriverTrack>,
    val states: Map<String, StateLog>,
    val outline: FloatArray,
    val hasStartFinish: Boolean,
    val startUtc: Long,
    val laps: Map<String, DriverLaps>,
    val parts: List<Pair<Long, Int>>,
    val previewTowerFromUtc: Long? = null,
    val previewTowerThroughUtc: Long? = null,
)

internal data class ReplayPreviewSource(val path: String, val type: String, val startUtc: Long)

/** Drop an uncovered panel before publication, including after a seek during disk I/O. */
internal fun ReplayCore.previewAt(utc: Long): ReplayCore? {
    val map = outline.size >= 8 && outline.size % 2 == 0 && tracks.values.any { it.hasPositionAt(utc) }
    val tower = utc >= (previewTowerFromUtc ?: Long.MAX_VALUE) &&
        utc <= (previewTowerThroughUtc ?: Long.MIN_VALUE) && laps.values.any { it.hasRankAt(utc) }
    if (!map && !tower) return null
    if (map && tower) return this
    return ReplayCore(path, type, drivers, if (map) tracks else emptyMap(),
        if (tower) states else emptyMap(), if (map) outline else FloatArray(0),
        map && hasStartFinish, startUtc, if (tower) laps else emptyMap(), parts,
        if (tower) previewTowerFromUtc else Long.MIN_VALUE,
        if (tower) previewTowerThroughUtc else Long.MIN_VALUE)
}

private fun ReplayCore.source() = ReplayPreviewSource(path, type, startUtc)

/** Do not combine panels from a changed archive/clock or conflicting driver identity. */
internal fun compatibleReplayDriverIdentity(left: Map<String, DriverInfo>, right: Map<String, DriverInfo>): Boolean {
    val shared = left.keys.intersect(right.keys)
    return shared.isNotEmpty() && shared.all { number ->
        val a = left.getValue(number)
        val b = right.getValue(number)
        a.number == b.number && a.tla == b.tla && a.color == b.color &&
            a.firstName == b.firstName && a.lastName == b.lastName && a.team == b.team
    }
}

private fun ReplayCore.compatiblePreview(other: ReplayCore): Boolean =
    source() == other.source() && compatibleReplayDriverIdentity(drivers, other.drivers)

/** Map and tower readiness are independent, including when one topic is absent. */
internal object ReplayPreviewCoverage {
    const val MAP = 1
    const val TOWER = 2

    fun at(session: SessionTiming, utc: Long): Int {
        val map = session.outline.size >= 8 && session.outline.size % 2 == 0 &&
            session.tracks.values.any { it.hasPositionAt(utc) }
        val tower = utc >= (session.previewTowerFromUtc ?: Long.MIN_VALUE) &&
            (!session.archivePartial || session.towerIndexed || utc <= session.towerThroughUtc) &&
            session.laps.values.any { it.hasRankAt(utc) }
        return (if (map) MAP else 0) or (if (tower) TOWER else 0)
    }
}

/** Small, disposable cache of completed archives. The original topics remain the source of truth. */
internal class ReplayCoreCache(directory: File, private val contentId: Long,
                              private val diagnostic: (String) -> Unit = {}) {
    private val folder = File(directory, "replay-timing")
    private val file = File(folder, "$contentId.bin")
    // A completed map is useful even when the slow tower merge never finishes.
    private val mapFile = File(folder, "$contentId.map.bin")
    private val preview = File(File(directory, "replay-previews"), "$contentId.bin")

    fun read(nativeStorage: Boolean = false, checkActive: () -> Unit): ReplayCore? = readFile(file, null, nativeStorage, checkActive)

    fun readMap(nativeStorage: Boolean = false, checkActive: () -> Unit): ReplayCore? {
        // An open file descriptor can still decode the old inode after a rename.
        // Register only for the duration of the read, without holding the commit
        // lock through deserialization or accumulating per-race generation keys.
        val ticket = Any()
        synchronized(commitLock) { mapReads[ticket] = mapFile }
        try {
            val restored = readFile(mapFile, null, nativeStorage, checkActive, mapOnly = true)
            checkActive()
            return synchronized(commitLock) { if (mapReads.remove(ticket) != null) restored else null }
        } catch (failure: Throwable) {
            synchronized(commitLock) { mapReads.remove(ticket) }
            throw failure
        }
    }

    fun writeMap(core: ReplayCore, checkActive: () -> Unit): Boolean =
        writeFile(mapFile, core, null, checkActive, mapOnly = true)

    private fun isOwnPreview(candidate: File): Boolean =
        candidate.name == preview.name || candidate.name.startsWith("$contentId-") && candidate.extension == "bin"

    private fun previewCenter(candidate: File): Long? = try {
        if (!candidate.isFile || candidate.length() !in 24..MAX_PREVIEW_BYTES ||
            System.currentTimeMillis() - candidate.lastModified() > MAX_AGE_MS) null
        else DataInputStream(candidate.inputStream().buffered(64)).use {
            if (it.readInt() !in LEGACY_PREVIEW_VERSION..PREVIEW_VERSION || it.readLong() != contentId) null
            else it.readLong().takeIf { center -> center >= 0L }
        }
    } catch (_: IOException) { null }

    fun deletePreview() = synchronized(commitLock) {
        preview.parentFile?.listFiles()?.filter(::isOwnPreview)?.forEach { it.delete() }
        Unit
    }

    fun readPreview(positionMs: Long, nativeStorage: Boolean = false,
                    playhead: ReplayPlayhead? = null, expectedSource: ReplayPreviewSource? = null,
                    expectedDrivers: Map<String, DriverInfo>? = null,
                    latestPlayhead: (() -> ReplayPlayhead?)? = null,
                    checkActive: () -> Unit): ReplayCore? {
        if (positionMs < 0L) return null
        // Small header scan; the existing global 16MiB/12-file budget still applies.
        val candidates = preview.parentFile?.listFiles()?.filter(::isOwnPreview).orEmpty()
            .sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name })
            .take(12)
            .mapNotNull { file ->
                checkActive()
                val center = previewCenter(file) ?: return@mapNotNull null
                val distance = kotlin.math.abs(center - positionMs)
                if (distance <= PREVIEW_REUSE_MS) Triple(file, distance, file.lastModified()) else null
            }.sortedWith(compareBy<Triple<File, Long, Long>> { it.second }.thenByDescending { it.third })
        var first: ReplayCore? = null
        var map: ReplayCore? = null
        var tower: ReplayCore? = null
        for ((file, _, _) in candidates) {
            checkActive()
            val restored = readFile(file, positionMs, nativeStorage, checkActive,
                expectedSource = expectedSource, expectedDrivers = expectedDrivers, playhead = playhead) ?: continue
            checkActive()
            if (playhead == null) return restored
            val utc = playhead.utcAt(restored.startUtc)
            val covered = restored.previewAt(utc)
            if (covered == null) {
                diagnostic("Replay preview coverage content=$contentId result=outside-clock targetUtcMs=$utc")
                continue
            }
            val anchor = first
            if (anchor != null && !anchor.compatiblePreview(covered)) continue
            if (anchor == null) first = covered
            if (map == null && covered.tracks.isNotEmpty()) map = covered
            if (tower == null && covered.laps.isNotEmpty()) tower = covered
            if (map != null && tower != null) break
        }
        checkActive()
        val anchor = first ?: return null
        // A manifest correction can change the clock without changing the
        // preview generation. Revalidate both panels after all disk I/O.
        val original = playhead ?: return null
        val latest = latestPlayhead?.invoke() ?: original
        if (latest.previewGeneration != original.previewGeneration) return null
        val utc = latest.utcAt(anchor.startUtc)
        fun covered(core: ReplayCore): ReplayCore? =
            if (utc == original.utcAt(anchor.startUtc)) core else core.previewAt(utc)
        val mapCore = map
        val towerCore = tower
        if (mapCore == null || towerCore == null) return covered(mapCore ?: towerCore ?: anchor)
        if (mapCore === towerCore) return covered(mapCore)
        if (!mapCore.compatiblePreview(towerCore)) return covered(anchor)
        // Candidate order is nearest first, independently for each panel. The
        // selected result retains at most one decoded owner for each panel.
        val drivers = LinkedHashMap(anchor.drivers)
        for ((number, driver) in mapCore.drivers + towerCore.drivers) drivers.putIfAbsent(number, driver)
        checkActive()
        return covered(ReplayCore(anchor.path, anchor.type, drivers, mapCore.tracks, towerCore.states,
            mapCore.outline, mapCore.hasStartFinish, anchor.startUtc, towerCore.laps, emptyList(),
            towerCore.previewTowerFromUtc, towerCore.previewTowerThroughUtc))
    }

    private fun readFile(file: File, previewPositionMs: Long?, nativeStorage: Boolean, checkActive: () -> Unit,
                         mapOnly: Boolean = false, expectedSource: ReplayPreviewSource? = null,
                         expectedDrivers: Map<String, DriverInfo>? = null, playhead: ReplayPlayhead? = null): ReplayCore? {
        val kind = if (mapOnly) "map-core" else if (previewPositionMs == null) "core" else "preview"
        fun miss(reason: String): ReplayCore? {
            diagnostic("Replay $kind cache content=$contentId result=$reason")
            return null
        }
        if (!file.isFile) return miss("absent")
        val limit = if (previewPositionMs == null) MAX_BYTES else MAX_PREVIEW_BYTES
        if (file.length() !in 1..limit) return miss("invalid-length")
        if (System.currentTimeMillis() - file.lastModified() > MAX_AGE_MS) return miss("expired")
        return try {
            DataInputStream(file.inputStream().buffered(BUFFER_SIZE)).use { input ->
                val version = input.readInt()
                // V6/V7 retain the binary layout of V3/V5 but use corrected
                // retirement semantics. Old derived histories lack the raw
                // evidence needed to repair a false resurrection; reindex them.
                val supported = if (previewPositionMs == null) version == VERSION
                    else version in LEGACY_PREVIEW_VERSION..PREVIEW_VERSION
                if (!supported) return miss("rebuild-version-$version")
                if (input.readLong() != contentId) return miss("wrong-content")
                if (previewPositionMs != null) {
                    val center = input.readLong()
                    if (center < 0L || previewPositionMs < 0L ||
                        kotlin.math.abs(center - previewPositionMs) > PREVIEW_REUSE_MS) return miss("outside-window")
                }
                val path = input.readUTF()
                val type = input.readUTF()
                val startUtc = input.readLong()
                if (expectedSource != null && ReplayPreviewSource(path, type, startUtc) != expectedSource)
                    return miss("source-mismatch")
                if (version == PREVIEW_VERSION) {
                    val map = input.readLong()..input.readLong()
                    val tower = input.readLong()..input.readLong()
                    val utc = playhead?.utcAt(startUtc)
                    if (utc != null && utc !in map && utc !in tower) {
                        diagnostic("Replay preview coverage content=$contentId result=outside-clock-header targetUtcMs=$utc")
                        return null
                    }
                }
                val hasStartFinish = input.readBoolean()
                val outline = FloatArray(input.count(MAX_OUTLINE)) { input.readFloat() }
                if (outline.any { !it.isFinite() }) return miss("invalid-outline")
                val drivers = input.readByDriver {
                    DriverInfo(readUTF(), readUTF(), readInt(), readUTF(), readUTF(), readUTF())
                }
                if (expectedDrivers != null && !compatibleReplayDriverIdentity(drivers, expectedDrivers))
                    return miss("driver-mismatch")
                val samples = ByteBuffer.allocate(TRACK_BLOCK_SAMPLES * TRACK_SAMPLE_BYTES)
                // Per-read immutable owner only; do not change cache format or
                // keep a process-wide reference to a retired session.
                val timestamps = SpeedTimestampPool(nativeStorage)
                val tracks = input.readByDriver {
                    val n = count(MAX_SAMPLES, TRACK_SAMPLE_BYTES)
                    val t = LongArray(n)
                    val x = FloatArray(n)
                    val y = FloatArray(n)
                    for (first in 0 until n step TRACK_BLOCK_SAMPLES) {
                        checkActive()
                        val end = minOf(first + TRACK_BLOCK_SAMPLES, n)
                        readFully(samples.array(), 0, (end - first) * TRACK_SAMPLE_BYTES)
                        samples.clear()
                        for (i in first until end) {
                            t[i] = samples.long
                            x[i] = samples.float
                            y[i] = samples.float
                            if (!x[i].isFinite() || !y[i].isFinite() || (i > 0 && t[i] < t[i - 1]))
                                throw IOException("Invalid replay position sample")
                        }
                    }
                    DriverTrack(timestamps.freezeTimeline(t, n), timestamps.freezeCoordinates(x, y, n), n)
                }
                val states = input.readByDriver {
                    val times = readTimes(checkActive)
                    StateLog(timestamps.freezeTimeline(times, times.size), Array(times.size) { i ->
                        if (i % 1024 == 0) checkActive()
                        LapState.entries[readUnsignedByte()]
                    })
                }
                val laps = input.readByDriver {
                    val times = readTimes(checkActive)
                    val sectors = List(count(MAX_SAMPLES, 9)) { index ->
                        if (index % 1024 == 0) checkActive()
                        readSector()
                    }
                    fun cell(): SectorCell? {
                        val index = readInt()
                        return if (index == -1) null else sectors[index]
                    }
                    fun strip(previous: List<SectorCell?>?): List<SectorCell?> {
                        val a = cell()
                        val b = cell()
                        val c = cell()
                        return if (previous != null && previous[0] === a && previous[1] === b && previous[2] === c)
                            previous else listOf(a, b, c)
                    }
                    var previous: DriverLaps.Snapshot? = null
                    val snapshots = List(times.size) { index ->
                        if (index % 1024 == 0) checkActive()
                        DriverLaps.Snapshot(
                            position = readInt().takeIf { it >= 0 },
                            sectors = strip(previous?.sectors),
                            lapSectors = strip(previous?.lapSectors),
                            lastLap = cell(),
                            gap = readNullableString(),
                            inPit = readBoolean(),
                            toLeader = readNullableString(),
                            ahead = readNullableString(),
                            retired = readBoolean(),
                            bestLap = cell(),
                            stopped = readBoolean(),
                        ).also { previous = it }
                    }
                    val crossings = readTimes(checkActive)
                    val lapTimes = readTimes(checkActive)
                    val lapCounts = IntArray(lapTimes.size) { i ->
                        if (i % 1024 == 0) checkActive()
                        readInt()
                    }
                    DriverLaps(timestamps.freezeTimeline(times, times.size), snapshots,
                        timestamps.freezeTimeline(crossings, crossings.size), timestamps.freezeTimeline(lapTimes, lapTimes.size), lapCounts)
                }
                val parts = List(input.count(MAX_SAMPLES, 12)) { index ->
                    if (index % 1024 == 0) checkActive()
                    input.readLong() to input.readInt()
                }
                val towerFrom = if (previewPositionMs != null) input.readLong() else null
                val towerThrough = if (previewPositionMs != null) input.readLong() else null
                // Cross-reference driver identity before publishing any
                // derived topic. Corrupt or foreign driver rows are a miss.
                if (drivers.any { (number, driver) -> number != driver.number } ||
                    !drivers.keys.containsAll(states.keys) ||
                    !drivers.keys.containsAll(laps.keys)) return miss("invalid-driver-reference states=${states.keys-drivers.keys} laps=${laps.keys-drivers.keys}")
                // Do not promote an unregistered coordinate-only stream to a participant.
                val participantTracks=tracks.filterKeys{it in drivers}
                if(participantTracks.size!=tracks.size)diagnostic("Replay $kind cache content=$contentId ignored-position-only=${tracks.keys-drivers.keys}")
                checkActive()
                val withRankBaseline = if (previewPositionMs != null) {
                    val originalRanks = input.readByDriver {
                        val rank = readInt()
                        if (rank < -1) throw IOException("Invalid preview rank baseline")
                        rank.takeIf { it >= 0 }
                    }
                    if (originalRanks.keys != laps.keys) return miss("invalid-rank-baseline")
                    laps.mapValues { (number, history) -> history.withInitialPosition(originalRanks.getValue(number)) }
                } else laps
                if (towerFrom != null && (towerThrough == null || towerFrom > towerThrough)) return miss("invalid-coverage")
                val validMap = outline.size >= 8 && outline.size % 2 == 0 && participantTracks.isNotEmpty()
                val independent = previewPositionMs != null
                val validTopics = if (mapOnly) validMap && laps.isEmpty() && states.isEmpty() && parts.isEmpty()
                else if (independent) (validMap || laps.isNotEmpty()) &&
                    (participantTracks.isEmpty() || validMap) else validMap && laps.isNotEmpty()
                if (outline.size % 2 != 0 || drivers.isEmpty() || !validTopics ||
                    input.read() != -1) return miss("invalid-payload")
                diagnostic("Replay $kind cache content=$contentId result=hit bytes=${file.length()}")
                ReplayCore(path, type, drivers, participantTracks, states, outline, hasStartFinish, startUtc, withRankBaseline, parts, towerFrom, towerThrough)
            }
        } catch (_: IOException) {
            miss("truncated-or-invalid")
        } catch (_: IndexOutOfBoundsException) {
            miss("invalid-reference")
        }
    }

    fun write(core: ReplayCore, checkActive: () -> Unit): Boolean =
        writeFile(file, core, null, checkActive)

    fun writePreview(session: SessionTiming, positionMs: Long, utcMs: Long, checkActive: () -> Unit): Boolean {
        // Acquire the family permit before constructing any sliced histories,
        // and hold it through atomic publication of the staged preview.
        checkActive()
        if (previewWriter.isHeldByCurrentThread || !previewWriter.tryLock()) return false
        try { return writePreviewReserved(session, positionMs, utcMs, checkActive) }
        finally { previewWriter.unlock() }
    }

    private fun writePreviewReserved(session: SessionTiming, positionMs: Long, utcMs: Long, checkActive: () -> Unit): Boolean {
        val path = session.radioBase.removePrefix(LiveTimingArchive.BASE)
        if (path == session.radioBase || path.isBlank() || session.live || positionMs < 0L) return false
        val coverage = ReplayPreviewCoverage.at(session, utcMs)
        if (coverage == 0) return false
        val hasMap = coverage and ReplayPreviewCoverage.MAP != 0
        val hasTower = coverage and ReplayPreviewCoverage.TOWER != 0
        val from = utcMs - 90_000L
        val until = utcMs + 120_000L
        // V5 already carries explicit tower coverage and rank baseline.
        // No tower is represented by an empty lap map and an empty interval.
        val towerFrom = if (hasTower) maxOf(from, session.previewTowerFromUtc ?: Long.MIN_VALUE) else Long.MIN_VALUE
        val towerThrough = if (hasTower) minOf(until,
            if (!session.archivePartial || session.towerIndexed) Long.MAX_VALUE else session.towerThroughUtc)
            else Long.MIN_VALUE
        // The session owns immutable history prefixes. Keep only their serialization bounds,
        // including the interpolation sample immediately beyond the map window.
        val trackRanges = HashMap<DriverTrack, IntRange>()
        val tracks = if (!hasMap) emptyMap() else session.tracks.filterValues { track ->
            checkActive()
            val range = if (track.n == 0 || track.endMs < from) null
                else historyWindowRange(track.n, from, until) { track.timeline[it] }
            if (range != null) trackRanges[track] = range.first until minOf(range.last + 2, track.n)
            range != null
        }
        val stateRanges = HashMap<StateLog, IntRange>()
        val states = if (!hasTower) emptyMap() else session.states.filterValues { state ->
            val range = historyWindowRange(state.timeline.size, towerFrom, towerThrough) { state.timeline[it] }
            if (range != null) stateRanges[state] = range
            range != null
        }
        val laps = if (!hasTower) emptyMap() else session.laps.mapNotNull { (number, history) ->
            checkActive()
            history.previewWindow(towerFrom, towerThrough)?.let { number to it }
        }.toMap()
        // One slow/temporarily unavailable topic must not overwrite a genuinely
        // clock-covered saved panel. The old snapshot is already window-bounded.
        // Never borrow from a different archive, corrected clock or authoritative
        // empty index. Do not decode an old snapshot when both panels are ready.
        val prior = if ((!hasMap && !session.positionsIndexed) || (!hasTower && !session.towerIndexed))
            readPreview(positionMs, false, ReplayPlayhead(positionMs, utcMs, 0L),
                ReplayPreviewSource(path, session.type, session.startUtcMs), session.drivers, checkActive = checkActive) else null
        val priorMap = prior?.takeIf { !hasMap && !session.positionsIndexed &&
            it.outline.size >= 8 && it.tracks.values.any { track -> track.hasPositionAt(utcMs) } }
        val priorTower = prior?.takeIf { !hasTower && !session.towerIndexed &&
            utcMs >= (it.previewTowerFromUtc ?: Long.MAX_VALUE) &&
            utcMs <= (it.previewTowerThroughUtc ?: Long.MIN_VALUE) &&
            it.laps.values.any { history -> history.hasRankAt(utcMs) } }
        val core = ReplayCore(path, session.type, session.drivers, priorMap?.tracks ?: tracks,
            priorTower?.states ?: states,
            if (hasMap) session.outline else priorMap?.outline ?: FloatArray(0),
            if (hasMap) session.hasStartFinish else priorMap?.hasStartFinish == true,
            session.startUtcMs, priorTower?.laps ?: laps, emptyList(),
            priorTower?.previewTowerFromUtc ?: towerFrom, priorTower?.previewTowerThroughUtc ?: towerThrough)
        return writeReserved(preview, core, positionMs, checkActive, false, trackRanges, stateRanges)
    }

    private fun writeFile(file: File, core: ReplayCore, previewPositionMs: Long?, checkActive: () -> Unit,
                          mapOnly: Boolean = false): Boolean {
        checkActive()
        val gate = if (previewPositionMs == null) coreWriter else previewWriter
        if (gate.isHeldByCurrentThread || !gate.tryLock()) {
            diagnostic("Replay cache content=$contentId write=staging-busy")
            return false
        }
        try {
            checkActive()
            return writeReserved(file, core, previewPositionMs, checkActive, mapOnly)
        } finally { gate.unlock() }
    }

    private fun writeReserved(file: File, core: ReplayCore, previewPositionMs: Long?, checkActive: () -> Unit,
                              mapOnly: Boolean, trackRanges: Map<DriverTrack, IntRange> = emptyMap(),
                              stateRanges: Map<StateLog, IntRange> = emptyMap()): Boolean {
        if(core.drivers.any{(id,driver)->id!=driver.number}||!core.drivers.keys.containsAll(core.states.keys)||!core.drivers.keys.containsAll(core.laps.keys)){
            diagnostic("Replay cache content=$contentId write=invalid-driver-reference states=${core.states.keys-core.drivers.keys} laps=${core.laps.keys-core.drivers.keys}");return false
        }
        val participantTracks=core.tracks.filterKeys{it in core.drivers}
        if(participantTracks.size!=core.tracks.size)diagnostic("Replay cache content=$contentId write=ignored-position-only ${core.tracks.keys-core.drivers.keys}")
        val validMap = core.outline.size >= 8 && core.outline.size % 2 == 0 && participantTracks.isNotEmpty()
        val validTopics = if (mapOnly) validMap && core.laps.isEmpty() && core.states.isEmpty() && core.parts.isEmpty()
            else if (previewPositionMs == null) validMap && core.laps.isNotEmpty()
            else (validMap || core.laps.isNotEmpty()) && (participantTracks.isEmpty() || validMap)
        if (core.drivers.isEmpty() || !validTopics || core.outline.size > MAX_OUTLINE ||
            core.outline.size % 2 != 0 || core.outline.any { !it.isFinite() }) return false
        val destination = file.parentFile ?: return false
        destination.mkdirs()
        val temporary = try {
            // Only this family writer can create a staging file. Reclaim
            // abandoned v2 staging files before allocating another extent.
            val inventory = destination.listFiles() ?: return false
            for (entry in inventory) {
                checkActive()
                if (entry.name.matches(Regex("timing-stage-[0-9]+\\.tmp")) &&
                    (!entry.isFile || (!entry.delete() && entry.exists()))) return false
            }
            File.createTempFile("timing-stage-", ".tmp", destination)
        } catch (_: IOException) {
            return false
        }
        try {
            val limit = if (previewPositionMs == null) MAX_BYTES else MAX_PREVIEW_BYTES
            val bounded = object : java.io.FilterOutputStream(temporary.outputStream()) {
                var remaining = limit
                override fun write(bytes: ByteArray, offset: Int, count: Int) {
                    if (count > remaining) throw IOException("Replay index exceeds disk budget")
                    out.write(bytes, offset, count)
                    remaining -= count
                }
                override fun write(value: Int) {
                    if (remaining == 0L) throw IOException("Replay index exceeds disk budget")
                    out.write(value)
                    remaining--
                }
            }
            DataOutputStream(bounded.buffered(BUFFER_SIZE)).use { output ->
                output.writeInt(if (previewPositionMs == null) VERSION else PREVIEW_VERSION)
                output.writeLong(contentId)
                if (previewPositionMs != null) output.writeLong(previewPositionMs)
                output.writeUTF(core.path)
                output.writeUTF(core.type)
                output.writeLong(core.startUtc)
                if (previewPositionMs != null) {
                    // Bounds reject only impossible coverage. The reader still
                    // checks interpolation gaps, driver identity and rank history.
                    var mapStart = Long.MAX_VALUE
                    var mapEnd = Long.MIN_VALUE
                    for (track in core.tracks.values) {
                        val range = trackRanges[track] ?: (0 until track.n)
                        if (range.isEmpty()) continue
                        mapStart = minOf(mapStart,track.timeline[range.first])
                        mapEnd = maxOf(mapEnd,track.timeline[range.last])
                    }
                    output.writeLong(mapStart)
                    output.writeLong(mapEnd)
                    output.writeLong(if (core.laps.isEmpty()) Long.MAX_VALUE else requireNotNull(core.previewTowerFromUtc))
                    output.writeLong(if (core.laps.isEmpty()) Long.MIN_VALUE else requireNotNull(core.previewTowerThroughUtc))
                }
                output.writeBoolean(core.hasStartFinish)
                output.writeCount(core.outline.size, MAX_OUTLINE)
                core.outline.forEach { output.writeFloat(it) }
                output.writeByDriver(core.drivers) { driver ->
                    writeUTF(driver.number)
                    writeUTF(driver.tla)
                    writeInt(driver.color)
                    writeUTF(driver.firstName)
                    writeUTF(driver.lastName)
                    writeUTF(driver.team)
                }
                val samples = ByteBuffer.allocate(TRACK_BLOCK_SAMPLES * TRACK_SAMPLE_BYTES)
                output.writeByDriver(participantTracks) { track ->
                    val range = trackRanges[track] ?: (0 until track.n)
                    writeCount(range.last - range.first + 1)
                    var previousTime = Long.MIN_VALUE
                    for (first in range step TRACK_BLOCK_SAMPLES) {
                        checkActive()
                        samples.clear()
                        for (i in first until minOf(first + TRACK_BLOCK_SAMPLES, range.last + 1)) {
                            val time = track.timeline[i]
                            val x = track.xAt(i)
                            val y = track.yAt(i)
                            if (time < previousTime || !x.isFinite() || !y.isFinite())
                                throw IOException("Invalid replay position")
                            previousTime = time
                            samples.putLong(time)
                            samples.putFloat(x)
                            samples.putFloat(y)
                        }
                        write(samples.array(), 0, samples.position())
                    }
                }
                output.writeByDriver(core.states) { state ->
                    val range = stateRanges[state] ?: state.timeline.indices
                    writeCount(range.last - range.first + 1)
                    var previousTime = Long.MIN_VALUE
                    for ((offset, index) in range.withIndex()) {
                        if (offset % 1024 == 0) checkActive()
                        val time = state.timeline[index]
                        if (time < previousTime) throw IOException("Unordered replay timestamps")
                        previousTime = time
                        writeLong(time)
                    }
                    for ((offset, index) in range.withIndex()) {
                        if (offset % 1024 == 0) checkActive()
                        writeByte(state.s[index].ordinal)
                    }
                }
                output.writeByDriver(core.laps) { history ->
                    writeTimes(history.snapshotTimeline, checkActive)
                    // Snapshots share sector cells; store each object once and refer to its index.
                    val cells = LinkedHashMap<SectorCell, Int>()
                    fun remember(cell: SectorCell?) {
                        if (cell != null) cells.getOrPut(cell) {
                            if (cells.size >= MAX_SAMPLES) throw IOException("Too many replay sector cells")
                            cells.size
                        }
                    }
                    history.states.forEachIndexed { index, snapshot ->
                        if (index % 1024 == 0) checkActive()
                        snapshot.sectors.forEach(::remember)
                        snapshot.lapSectors.forEach(::remember)
                        remember(snapshot.lastLap)
                        remember(snapshot.bestLap)
                    }
                    writeCount(cells.size)
                    cells.keys.forEachIndexed { index, cell ->
                        if (index % 1024 == 0) checkActive()
                        writeSector(cell)
                    }
                    fun cell(value: SectorCell?) = writeInt(cells[value] ?: -1)
                    history.states.forEachIndexed { index, snapshot ->
                        if (index % 1024 == 0) checkActive()
                        writeInt(snapshot.position ?: -1)
                        snapshot.sectors.forEach(::cell)
                        snapshot.lapSectors.forEach(::cell)
                        cell(snapshot.lastLap)
                        writeNullableString(snapshot.gap)
                        writeBoolean(snapshot.inPit)
                        writeNullableString(snapshot.toLeader)
                        writeNullableString(snapshot.ahead)
                        writeBoolean(snapshot.retired)
                        cell(snapshot.bestLap)
                        writeBoolean(snapshot.stopped)
                    }
                    writeTimes(history.crossingTimeline, checkActive)
                    writeTimes(history.lapTimeline, checkActive)
                    history.lapCounts.forEachIndexed { i, count ->
                        if (i % 1024 == 0) checkActive()
                        writeInt(count)
                    }
                }
                output.writeCount(core.parts.size)
                core.parts.forEachIndexed { i, (time, part) ->
                    if (i % 1024 == 0) checkActive()
                    output.writeLong(time)
                    output.writeInt(part)
                }
                if (previewPositionMs != null) {
                    output.writeLong(requireNotNull(core.previewTowerFromUtc))
                    output.writeLong(requireNotNull(core.previewTowerThroughUtc))
                    output.writeByDriver(core.laps) { writeInt(it.initialPosition ?: -1) }
                }
            }
            synchronized(commitLock) {
                checkActive()
                if (temporary.length() > limit) {
                    diagnostic("Replay cache content=$contentId write=oversize")
                    return false
                }
                val maxFiles = if (previewPositionMs == null) 6 else 12
                val budget = if (previewPositionMs == null) 192L * 1024 * 1024 else 16L * 1024 * 1024
                // Calculate the final inventory BEFORE changing the primary.
                // The temporary file has its own single-writer reservation.
                // A deletion refusal prevents publication beyond the cap.
                val oldCenter = if (previewPositionMs != null) previewCenter(file) else null
                val older = if (oldCenter != null &&
                    kotlin.math.abs(oldCenter - requireNotNull(previewPositionMs)) > PREVIEW_REUSE_MS)
                    File(destination, "$contentId-$oldCenter.bin") else null
                val inventory = destination.listFiles { entry -> entry.extension == "bin" } ?: return false
                val fullCore = previewPositionMs == null && !mapOnly
                val candidates = inventory.filter { it != file && it != older && !(fullCore && it == mapFile) }.toMutableList()
                if (older != null && file.exists()) candidates += file
                candidates.sortWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name })
                var bytes = temporary.length()
                var kept = 1
                var retainPrevious = false
                for (entry in candidates) {
                    checkActive()
                    val length = entry.length()
                    if (entry.isFile && length in 1..(budget - bytes) && kept < maxFiles) {
                        bytes += length
                        kept++
                        if (entry == file) retainPrevious = true
                    } else if (entry != file) {
                        if (!entry.delete() && entry.exists()) {
                            diagnostic("Replay cache eviction failed content=$contentId")
                            return false
                        }
                        if (previewPositionMs == null) mapReads.values.removeAll { it == entry }
                    }
                }
                checkActive()
                // Atomic replacement on the same filesystem. If preserving
                // a distant checkpoint, move it first; on failure the old
                // checkpoint remains discoverable by its center filename.
                if (retainPrevious) {
                    java.nio.file.Files.move(file.toPath(), requireNotNull(older).toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                } else if (older != null && older.exists() && !older.delete()) return false
                // Keep both the family writer and the commit lock until the
                // dependent checkpoint is retired. Stage it next to the primary
                // so a failed primary rename can restore the old checkpoint.
                val retired = if (fullCore && mapFile.isFile)
                    File.createTempFile("timing-stage-", ".tmp", destination) else null
                fun replace(from: File, to: File) {
                    java.nio.file.Files.move(from.toPath(), to.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                if (retired != null) replace(mapFile, retired)
                try {
                    replace(temporary, file)
                } catch (failure: IOException) {
                    if (retired != null) replace(retired, mapFile)
                    throw failure
                }
                if (previewPositionMs == null) mapReads.values.removeAll { it == mapFile }
                retired?.delete()
            }
            return true
        } catch (failure: IOException) {
            diagnostic("Replay cache content=$contentId write=io-failed type=${failure.javaClass.simpleName}")
            return false
        } finally {
            temporary.delete()
        }
    }

    // This reader is always backed by a finite regular file. Bound allocations
    // by remaining serialized bytes before trusting a length in a damaged index.
    private fun DataInputStream.count(max: Int, minBytes: Int = 1): Int = readInt().also {
        if (it !in 0..max || it > available() / minBytes) throw IOException("Invalid replay cache count")
    }

    // Reject unreadable lengths while staging, before eviction or replacement.
    private fun DataOutputStream.writeCount(size: Int, maximum: Int = MAX_SAMPLES) {
        if (size !in 0..maximum) throw IOException("Invalid replay cache count")
        writeInt(size)
    }

    private fun DataInputStream.readTimes(checkActive: () -> Unit): LongArray {
        val result = LongArray(count(MAX_SAMPLES, Long.SIZE_BYTES))
        for (i in result.indices) {
            if (i % 1024 == 0) checkActive()
            result[i] = readLong()
            if (i > 0 && result[i] < result[i - 1]) throw IOException("Unordered replay timestamps")
        }
        return result
    }

    private fun DataOutputStream.writeTimes(times: TimingTimestamps, checkActive: () -> Unit) {
        writeCount(times.size)
        var previousTime = Long.MIN_VALUE
        for (i in times.indices) {
            if (i % 1024 == 0) checkActive()
            val time = times[i]
            if (time < previousTime) throw IOException("Unordered replay timestamps")
            previousTime = time
            writeLong(time)
        }
    }

    private fun DataInputStream.readSector() = SectorCell(
        time = readUTF(),
        pace = Pace.entries[readUnsignedByte()],
        previousTime = readUTF(),
        segments = List(count(MAX_SEGMENTS, Int.SIZE_BYTES)) { readInt() },
    )

    private fun DataOutputStream.writeSector(cell: SectorCell) {
        writeUTF(cell.time)
        writeByte(cell.pace.ordinal)
        writeUTF(cell.previousTime)
        writeCount(cell.segments.size, MAX_SEGMENTS)
        cell.segments.forEach { writeInt(it) }
    }

    private fun DataInputStream.readNullableString(): String? = if (readBoolean()) readUTF() else null

    private fun DataOutputStream.writeNullableString(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeUTF(value)
    }

    private fun <T> DataInputStream.readByDriver(readValue: DataInputStream.() -> T): Map<String, T> {
        val size = count(MAX_DRIVERS)
        val result = LinkedHashMap<String, T>(size)
        repeat(size) {
            val number = readUTF()
            if (result.containsKey(number)) throw IOException("Duplicate driver in replay index")
            result[number] = readValue()
        }
        return result
    }

    private fun <T> DataOutputStream.writeByDriver(
        values: Map<String, T>,
        writeValue: DataOutputStream.(T) -> Unit,
    ) {
        writeCount(values.size, MAX_DRIVERS)
        values.forEach { (number, value) ->
            writeUTF(number)
            writeValue(value)
        }
    }

    private companion object {
        val commitLock = Any()
        val mapReads = HashMap<Any, File>()
        val coreWriter = java.util.concurrent.locks.ReentrantLock()
        val previewWriter = java.util.concurrent.locks.ReentrantLock()
        const val MAX_PREVIEW_BYTES = 16L * 1024 * 1024
        // Gap-parser semantics changed; old snapshots may retain missing LDR.
        const val VERSION = 8
        const val LEGACY_PREVIEW_VERSION = 9
        const val PREVIEW_VERSION = 10
        const val PREVIEW_REUSE_MS = 45_000L
        const val TRACK_BLOCK_SAMPLES = 4096
        const val TRACK_SAMPLE_BYTES = Long.SIZE_BYTES + 2 * Int.SIZE_BYTES
        const val BUFFER_SIZE = 128 * 1024
        const val MAX_BYTES = 64L * 1024 * 1024
        const val MAX_OUTLINE = 8192
        const val MAX_DRIVERS = 64
        const val MAX_SEGMENTS = 128
        const val MAX_SAMPLES = 200_000
        const val MAX_AGE_MS = 7 * 24 * 60 * 60_000L
    }
}
