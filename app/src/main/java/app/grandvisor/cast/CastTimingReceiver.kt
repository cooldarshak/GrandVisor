package app.grandvisor.cast

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.grandvisor.cast.local.TimingMessageChunks
import org.json.JSONObject

internal class CastTimingReceiver(private val nowMs: () -> Long = SystemClock::elapsedRealtime) {
    var geometry by mutableStateOf<CastTimingProtocol.Geometry?>(null)
        private set
    var frame by mutableStateOf<CastTimingProtocol.Frame?>(null)
        private set
    // A circuit-outline replacement is not a tower reset. Keep only one
    // last validated tower layout and driver-metadata snapshot per playback.
    var towerFrame by mutableStateOf<CastTimingProtocol.Frame?>(null)
        private set
    var towerGeometry by mutableStateOf<CastTimingProtocol.Geometry?>(null)
        private set
    private var assembler = TimingMessageChunks.Assembler(nowMs)
    private var tableId = -1L
    private var epochAwareTables = false
    private var tableEpoch: Long? = null
    private val emptyTable = CastTimingProtocol.Table(emptyList(), emptyMap(), emptyMap())
    /** Independent Compose state: a new tower table must display even when its associated
     * car-motion frame is late, stale or temporarily rejected across a video seek. */
    var currentTable by mutableStateOf<CastTimingProtocol.Table?>(null)
        private set
    private var tablePackets = 0L
    private var framePackets = 0L
    private var rejectedFrames = 0L
    private var rejectedTableVersion = 0L
    private var rejectedClockEpoch = 0L
    private var rejectedGeometry = 0L
    private var rejectedSequence = 0L
    private var aheadTableFramesRecovered = 0L
    private var lastTableReceivedMs = -1L
    private var lastFrameReceivedMs = -1L
    var clockEpoch = 0L
        private set
    private var restoredPlaybackEpoch = false
    private var pendingLegacySeek: Pair<Long, Long>? = null
    private var lastSequence = -1L
    internal val drawnFrameSequence: Long? get() = lastSequence.takeIf { frame != null && it > 0L }
    // All state mutation stays on the owner UI scope; this lease prevents a
    // completed background parse from publishing after stop or a seek.
    private var mutationGeneration = 0L
    fun clear() {
        mutationGeneration++
        waiting.clear()
        geometry = null
        frame = null
        towerFrame = null; towerGeometry = null
        tableId = -1
        epochAwareTables = false
        tableEpoch = null
        currentTable = null
        tablePackets = 0L
        framePackets = 0L
        rejectedFrames = 0L
        rejectedTableVersion = 0L
        rejectedClockEpoch = 0L
        rejectedGeometry = 0L
        rejectedSequence = 0L
        aheadTableFramesRecovered = 0L
        lastTableReceivedMs = -1L
        lastFrameReceivedMs = -1L
        lastSequence = -1
        clockEpoch = 0
        restoredPlaybackEpoch = false
        pendingLegacySeek = null
        assembler = TimingMessageChunks.Assembler(nowMs)
    }

    internal fun restorePlaybackEpoch(epoch: Long) {
        require(epoch >= 0L)
        clear()
        clockEpoch = epoch
        restoredPlaybackEpoch = true
    }

    data class Health(
        val framesAccepted: Long,
        val tablesAccepted: Long,
        val framesRejected: Long,
        val tableVersionRejects: Long,
        val clockEpochRejects: Long,
        val geometryRejects: Long,
        val sequenceRejects: Long,
        val aheadTableFramesRecovered: Long,
        val lastFrameAgeMs: Long,
        val lastTableAgeMs: Long,
        val clockEpoch: Long,
    )

    fun health(nowMs: Long = this.nowMs()) = Health(
        framePackets, tablePackets, rejectedFrames, rejectedTableVersion,
        rejectedClockEpoch, rejectedGeometry, rejectedSequence,
        aheadTableFramesRecovered,
        if (lastFrameReceivedMs < 0L) -1L else (nowMs - lastFrameReceivedMs).coerceAtLeast(0L),
        if (lastTableReceivedMs < 0L) -1L else (nowMs - lastTableReceivedMs).coerceAtLeast(0L),
        clockEpoch,
    )

    fun onSeek(fromMs: Long, toMs: Long) {
        if (fromMs == toMs) return
        mutationGeneration++
        waiting.clear()
        clockEpoch++
        pendingLegacySeek = fromMs to toMs
        frame = null
        towerFrame = null; towerGeometry = null
        lastFrameReceivedMs = -1L
        assembler = TimingMessageChunks.Assembler(nowMs)
        // Older peers never sent a table epoch. Keep their established
        // compatibility behavior; updated peers cannot display old ranks.
        if (epochAwareTables) {
            currentTable = null
            tableEpoch = null
            lastTableReceivedMs = -1L
        }
    }

    private fun incomingEpoch(j: JSONObject): Long? =
        if (j.has("clockEpoch")) j.getLong("clockEpoch") else null

    private fun acceptsEpoch(epoch: Long?): Boolean =
        epoch == null || epoch >= 0L && (epoch == clockEpoch ||
            !restoredPlaybackEpoch && CastTimingEpochPolicy.adoptInitialEpoch(framePackets, lastSequence,
                pendingLegacySeek != null, epoch))

    private fun acceptsTableEpoch(epoch: Long?): Boolean =
        if (epoch == null) !epochAwareTables else acceptsEpoch(epoch)

    private fun tableForFrame(epoch: Long?): CastTimingProtocol.Table? =
        if (!epochAwareTables) currentTable
        else if (epoch != null && epoch == tableEpoch) currentTable ?: emptyTable
        else emptyTable

    private fun canRecoverAheadTable(incoming: Long): Boolean =
        tableId >= 0L && tableId < Long.MAX_VALUE && incoming == tableId + 1L &&
            (currentTable != null || epochAwareTables)
    /** Synchronous contract retained for regression tests and lightweight callers. */
    fun accept(packet: JSONObject, playbackId: String) {
        val j = assembler.accept(packet) ?: return
        acceptDecoded(j, playbackId)
    }

    // UI-owner FIFO keeps geometry -> table -> frame ordering without holding
    // up the socket reader (and therefore PLAY, SCENE, SEEK or clock replies).
    // Three maximal messages = 24 bounded FCast packets. Backlog overflow
    // rejects only optional telemetry. No extra player or thread per packet.
    private val waiting = ArrayDeque<Pair<JSONObject, String>>()
    private var draining = false

    fun enqueueTiming(scope: CoroutineScope, packet: JSONObject, playbackId: String,
                      rejected: (Exception) -> Unit): Boolean {
        if (waiting.size >= 24) return false
        waiting.addLast(packet to playbackId)
        if (draining) return true
        draining = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (waiting.isNotEmpty()) {
                    val (next, load) = waiting.removeFirst()
                    try {
                        acceptAsync(next, load)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        rejected(error)
                    }
                }
            } finally {
                waiting.clear()
                draining = false
            }
        }
        return true
    }

    /** Only the serial drain starts a new parse. A seek or stop swaps the
     * assembler and retires all waiting work before the next publication. */
    suspend fun acceptAsync(packet: JSONObject, playbackId: String) {
        val owner = assembler
        val message = try {
            withContext(Dispatchers.Default) { owner.accept(packet) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (assembler !== owner) return
            throw error
        }
        if (assembler !== owner || message == null) return
        acceptOwnedAsync(message,playbackId)
    }

    /** Locally validated ordered envelopes bypass only chunk transport, not
     * model decoding, version/sequence/epoch and source ownership checks. */
    suspend fun acceptLocal(batch:CastTimingPublisher.LocalBatch,playbackId:String) {
        // One publication has one owner. A seek during off-thread decoding
        // retires the remaining packets too, even if their epochs happen to match.
        val generation = mutationGeneration
        for (message in batch.messages) {
            if (generation != mutationGeneration) return
            acceptOwnedAsync(message, playbackId)
        }
    }

    private suspend fun acceptOwnedAsync(j:JSONObject,playbackId:String) {
        if (j.optString("playbackId") != playbackId) return
        val lease = mutationGeneration
        var decodedGeometry: CastTimingProtocol.Geometry? = null
        var decodedTable: CastTimingProtocol.Table? = null
        var decodedFrame: CastTimingProtocol.Frame? = null
        when (j.getString("kind")) {
            "geometry" -> {
                if (geometry?.id != j.getString("id")) {
                    decodedGeometry = withContext(Dispatchers.Default) {
                        CastTimingProtocol.decodeGeometry(j)
                    }
                }
            }
            "table" -> {
                require(j.getInt("version") == 1)
                val version = j.getLong("id")
                val epoch = incomingEpoch(j)
                if (acceptsTableEpoch(epoch) && version >= tableId &&
                    (version > tableId || currentTable == null || epoch != tableEpoch)) {
                    decodedTable = withContext(Dispatchers.Default) {
                        CastTimingProtocol.readTable(j.getJSONArray("rows"), j.optJSONArray("stoppedDrivers"))
                    }
                }
            }
            "frame" -> {
                val incomingTableId = j.getLong("tableId")
                val canUseTable = incomingTableId >= 0L &&
                    (incomingTableId == tableId || canRecoverAheadTable(incomingTableId))
                val geometryName = j.getString("geometry")
                val validGeometry = geometryName.isEmpty() || geometryName == geometry?.id
                val epoch = incomingEpoch(j)
                val validEpoch = (!epochAwareTables || epoch != null) && acceptsEpoch(epoch)
                val table = tableForFrame(epoch)
                if (j.getLong("sequence") > lastSequence && canUseTable &&
                    validGeometry && validEpoch && table != null) {
                    decodedFrame = withContext(Dispatchers.Default) {
                        CastTimingProtocol.decodeFrame(j, table)
                    }
                }
            }
        }
        // A native player seek or new PLAY can occur while parsing a large
        // tower/geometry packet. Never resurrect the previous playhead on return.
        if (lease != mutationGeneration) return
        acceptDecoded(j, playbackId, decodedGeometry, decodedTable, decodedFrame)
    }

    private fun acceptDecoded(j: JSONObject, playbackId: String,
        decodedGeometry: CastTimingProtocol.Geometry? = null,
        decodedTable: CastTimingProtocol.Table? = null,
        decodedFrame: CastTimingProtocol.Frame? = null,
    ) {
        if (j.optString("playbackId") != playbackId) return
        when (j.getString("kind")) {
            "geometry" -> {
                if (geometry?.id != j.getString("id")) {
                    // Do not draw the previous circuit while the new timing
                    // geometry/frame pair is arriving over the LAN.
                    val next = decodedGeometry ?: CastTimingProtocol.decodeGeometry(j)
                    geometry = next
                    frame = null
                    lastFrameReceivedMs = -1L
                    // The last-good tower belongs to the same playback/seek.
                    // It needs driver metadata, not the new map's coordinates.
                }
            }
            "table" -> {
                require(j.getInt("version") == 1)
                val id = j.getLong("id")
                val epoch = incomingEpoch(j)
                if (id < 0L || id < tableId || !acceptsTableEpoch(epoch)) return
                if (id == tableId && currentTable != null && epoch == tableEpoch) {
                    // Periodic same-version snapshots are valid proof that the
                    // tower transport is alive. Do not reparse or recompose rows.
                    lastTableReceivedMs = nowMs()
                    return
                }
                val updated = decodedTable ?: CastTimingProtocol.readTable(j.getJSONArray("rows"), j.optJSONArray("stoppedDrivers"))
                tableId = id
                if (epoch != null) epochAwareTables = true
                tableEpoch = epoch
                currentTable = updated
                tablePackets++
                lastTableReceivedMs = nowMs()
            }
            "frame" -> {
                val sequence = j.getLong("sequence")
                if (sequence <= lastSequence) {
                    rejectedFrames++; rejectedSequence++; return
                }
                val incomingTableId = j.getLong("tableId")
                // New marker positions can survive a pending tower table
                // one generation ahead. After an epoch-aware seek, motion
                // can use an empty table until fresh ranks arrive.
                val oneAhead = canRecoverAheadTable(incomingTableId)
                if (incomingTableId < 0L || (incomingTableId != tableId && !oneAhead)) {
                    rejectedFrames++; rejectedTableVersion++; return
                }
                if (j.getString("geometry").isNotEmpty() && j.getString("geometry") != geometry?.id) {
                    rejectedFrames++; rejectedGeometry++; return
                }
                val epoch = incomingEpoch(j)
                if (epochAwareTables && epoch == null) {
                    rejectedFrames++; rejectedClockEpoch++; return
                }
                val acceptedTable = tableForFrame(epoch) ?: return
                if (epoch != null) {
                    val incomingEpoch = epoch
                    if (incomingEpoch < 0L) {
                        rejectedFrames++; rejectedClockEpoch++; return
                    }
                    // A newly connected TV may join a sender that has already
                    // sought. Establish the sender's epoch on the FIRST valid
                    // frame of a new playback only; later frames must match the
                    // receiver's seek-driven epoch and cannot silently rebase.
                    if (!acceptsEpoch(incomingEpoch)) {
                        rejectedFrames++; rejectedClockEpoch++; return
                    }
                } else {
                    // Older senders have no seek acknowledgement. Discard updates still at the old playhead.
                    pendingLegacySeek?.let { (from, to) ->
                        val position = j.getLong("position")
                        if (kotlin.math.abs(position - from) < kotlin.math.abs(position - to)) return
                    }
                }
                val next = decodedFrame ?: CastTimingProtocol.decodeFrame(j, acceptedTable)
                // Commit initial epoch only after the entire frame is validated.
                if (epoch != null) clockEpoch = epoch
                // First-frame epoch adoption may differ from a preceding
                // table candidate. Never publish that table with this frame.
                if (epochAwareTables && tableEpoch != epoch) {
                    currentTable = null
                    tableEpoch = null
                    lastTableReceivedMs = -1L
                }
                frame = next
                towerFrame = next
                towerGeometry = geometry?.takeIf { it.id == next.geometryId }
                if (oneAhead) aheadTableFramesRecovered++
                pendingLegacySeek = null
                lastSequence = sequence
                framePackets++
                lastFrameReceivedMs = nowMs()
            }
        }
    }
}
