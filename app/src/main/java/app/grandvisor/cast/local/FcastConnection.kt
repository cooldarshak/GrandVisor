package app.grandvisor.cast.local

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.json.JSONObject

/** One reader and one bounded writer. No socket work or waits on the UI thread. */
internal class FcastConnection(
    private val scope: CoroutineScope,
    val socket: Socket,
    private val onPacket: suspend (FcastProtocol.Packet) -> Unit,
    private val onClosed: (String) -> Unit,
    val secureSession: PitwallTls.Session? = null,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val connectionId = java.util.UUID.randomUUID().toString()
    @Volatile private var peerConnectionId = ""
    private fun diagnosticUuid(value: String): String = if (value.length == 36 && runCatching { java.util.UUID.fromString(value).toString() == value }.getOrDefault(false)) value else ""
    private fun logMilestone(direction: String, packet: FcastProtocol.Packet) {
        val body = packet.body ?: return
        if (packet.opcode == FcastProtocol.VERSION && direction == "RX") peerConnectionId = diagnosticUuid(body.optString("pitwallTraceId"))
        when (packet.opcode) {
            FcastProtocol.VERSION, FcastProtocol.INITIAL, FcastProtocol.PLAY, FcastProtocol.REPLAY_PREPARE,
            FcastProtocol.RENDERING -> Unit
            else -> return
        }
        val load = diagnosticUuid(when (packet.opcode) {
            FcastProtocol.PLAY, FcastProtocol.REPLAY_PREPARE ->
                body.optJSONObject("metadata")?.optJSONObject("custom")?.optString("playbackId").orEmpty()
            else -> body.optString("playbackId")
        })
        runCatching { android.util.Log.i("PitwallCast", "CAST_CONTROL_MILESTONE id=$connectionId peer=$peerConnectionId direction=$direction opcode=${packet.opcode} load=$load elapsedMs=${(System.nanoTime()-startedNs)/1_000_000}") }
    }
    private val startedNs = System.nanoTime()
    private val received = java.util.concurrent.atomic.AtomicLong()
    private val sent = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var lastRead = -1
    @Volatile private var lastWrite = -1
    @Volatile private var handshakeDone = false
    private var replayPreparationSupported = false
    // Timing is optional. At most one complete timing batch can be queued
    // or in flight; a burst of chunks cannot consume every control slot.
    private data class Outbound(val packets: List<FcastProtocol.Packet>, val timing: Boolean = false,
        val optionalClock: Boolean = false, val snapshot: Boolean = false, val enqueueNs: Long = System.nanoTime())
    private val admittedControls = java.util.concurrent.atomic.AtomicLong()
    private val rejectedControls = java.util.concurrent.atomic.AtomicLong()
    private val wireStarts = java.util.concurrent.atomic.AtomicLong()
    private val peakControlWaitNs = java.util.concurrent.atomic.AtomicLong()
    private val timingFlushed = java.util.concurrent.atomic.AtomicLong()

    private fun enqueueControl(batch: Outbound): Boolean {
        val accepted = outgoing.trySend(batch).isSuccess
        if (accepted) admittedControls.incrementAndGet() else rejectedControls.incrementAndGet()
        return accepted
    }
    private val outgoing = Channel<Outbound>(32)
    // A timing publication and a probe can each occupy one pending slot.
    // Health and initial draw are independent snapshots. Neither can crowd
    // out a control, replay or handoff receipt, even before the writer starts.
    private val telemetry = Channel<Outbound>(2)
    private val health = Channel<Outbound>(Channel.CONFLATED)
    private val drawn = Channel<Outbound>(Channel.CONFLATED)
    private val timingPending = AtomicBoolean(false)
    private val optionalClockPending = AtomicBoolean(false)
    private val timingDropped = java.util.concurrent.atomic.AtomicLong()
    // A framed FCast packet is at most 32KB. Buffering an entire packet
    // prevents five tiny TCP writes for its little-endian header/opcode when
    // tcpNoDelay is enabled, without delaying a single message's flush.
    private val ioBufferBytes = 32 * 1024
    private var reader: Job? = null
    private var writer: Job? = null

    fun start(handshakeTimeoutMs: Int = 20_000) {
        check(reader == null)
        socket.tcpNoDelay = true
        require(handshakeTimeoutMs in 20_000..100_000)
        socket.soTimeout = handshakeTimeoutMs
        writer = scope.launch(Dispatchers.IO) {
            try {
                BufferedOutputStream(socket.getOutputStream(), ioBufferBytes).use { output ->
                    fun transmit(packet: FcastProtocol.Packet) {
                        FcastProtocol.write(output, packet)
                        lastWrite = packet.opcode
                        sent.incrementAndGet()
                        logMilestone("TX", packet)
                    }
                    // One queue depth of priority at each complete packet
                    // boundary. A continuous producer cannot starve a timing
                    // refresh forever. PLAY and its PAUSE stay indivisible.
                    var consecutive = 0
                    fun control(batch: Outbound) {
                        wireStarts.incrementAndGet()
                        val wait = (System.nanoTime() - batch.enqueueNs).coerceAtLeast(0L)
                        if (wait > peakControlWaitNs.get()) peakControlWaitNs.set(wait)
                        for (command in batch.packets) transmit(command)
                        consecutive++
                    }
                    while (!closed.get()) {
                        val pending = if (consecutive >= 32) telemetry.tryReceive().getOrNull() else null
                        val batch = pending ?: select<Outbound> {
                            outgoing.onReceive { it }
                            telemetry.onReceive { it }
                            drawn.onReceive { it }
                            health.onReceive { it }
                        }
                        try {
                            if (!batch.timing && !batch.optionalClock) {
                                if (batch.snapshot) batch.packets.forEach(::transmit) else control(batch)
                                continue
                            }
                            for (packet in batch.packets) {
                                if (batch.timing) {
                                    while (consecutive < 32 && !closed.get()) {
                                        val command = outgoing.tryReceive().getOrNull() ?: break
                                        control(command)
                                    }
                                }
                                if (closed.get()) break
                                transmit(packet)
                                consecutive = 0
                            }
                            if (batch.timing && !closed.get()) timingFlushed.incrementAndGet()
                        } finally {
                            if (batch.timing) timingPending.set(false)
                            if (batch.optionalClock) optionalClockPending.set(false)
                        }
                    }
                }
            } catch (error: Exception) { finish("WRITE_${error.javaClass.simpleName}") }
        }
        reader = scope.launch(Dispatchers.IO) {
            try {
                BufferedInputStream(socket.getInputStream(), ioBufferBytes).use { input ->
                    while (!closed.get()) {
                        val packet = FcastProtocol.read(input) ?: break
                        lastRead = packet.opcode
                        received.incrementAndGet()
                        logMilestone("RX", packet)
                        // The owner still receives ordered packets; async timing
                        // parsing on Default never reorders geometry/table/frame.
                        kotlinx.coroutines.withContext(scope.coroutineContext.minusKey(Job)) {
                            if (!closed.get()) onPacket(packet)
                        }
                    }
                }
                finish("PEER_EOF")
            } catch (error: Exception) { finish("READ_${error.javaClass.simpleName}") }
        }
    }

    fun handshakeComplete() {
        if (!closed.get()) {
            socket.soTimeout = 20_000
            handshakeDone = true
        }
    }

    fun send(opcode: Int, body: JSONObject? = null): Boolean {
        if (closed.get()) return false
        if (opcode == FcastProtocol.TIMING) {
            // handoffDrawn is an essential acknowledgement, never conflate it.
            val snapshots = when (body?.optString("kind")) {
                "health" -> health
                "drawn" -> drawn
                else -> null
            }
            if (snapshots != null) return snapshots.trySend(Outbound(listOf(FcastProtocol.Packet(opcode, body)),snapshot = true)).isSuccess
        }
        val outgoingBody = if (opcode == FcastProtocol.VERSION && body != null) JSONObject(body.toString()).put("pitwallTraceId", connectionId) else body
        if (enqueueControl(Outbound(listOf(FcastProtocol.Packet(opcode, outgoingBody))))) return true
        finish("CONTROL_QUEUE_FULL")
        return false
    }

    /** A scene publisher can retry the newest layout when the ordered queue is full. */
    fun sendScene(body: JSONObject): Boolean = !closed.get() &&
        enqueueControl(Outbound(listOf(FcastProtocol.Packet(FcastProtocol.SCENE, body))))

    /** A first-motion sample must not overtake a queued PLAY or status.
     * Skip it on backlog. Even if another writer wins the race, a failed
     * optional sample never disconnects the programme. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun tryPlaybackSample(body: () -> JSONObject): Boolean = !closed.get() && outgoing.isEmpty &&
        enqueueControl(Outbound(listOf(FcastProtocol.Packet(FcastProtocol.PLAYBACK_UPDATE, body()))))

    fun observeReplayPreparationCapability(initialBody: JSONObject) {
        replayPreparationSupported = secureSession != null &&
            initialBody.optInt(FcastProtocol.REPLAY_PREPARATION_CAPABILITY) == 1
    }

    val canPrepareReplay get() = replayPreparationSupported && handshakeDone && !closed.get()

    /** Optional preparation never occupies a playback-control slot on failure. */
    fun sendReplayPreparation(playBody: JSONObject): Boolean = canPrepareReplay &&
        PairedPreparationKey.parse(playBody) != null &&
        enqueueControl(Outbound(listOf(FcastProtocol.Packet(FcastProtocol.REPLAY_PREPARE, playBody))))

    fun cancelReplayPreparation(previousId: String, playbackId: String): Boolean {
        if (!canPrepareReplay) return false
        val body = JSONObject().put("action", "cancelReplacement")
            .put("retainedPlaybackId", previousId).put("playbackId", playbackId)
        return enqueueControl(Outbound(listOf(FcastProtocol.Packet(FcastProtocol.UI_CONTROL, body))))
    }

    /** Admit LOAD and its initial paused intent together. This confirms only
     * local queue acceptance, never receiver preparation or first frame. */
    fun sendPlaybackLoad(body: JSONObject, playing: Boolean, preserveOnBackpressure: Boolean = false): Boolean {
        if (closed.get()) return false
        val packets = buildList {
            add(FcastProtocol.Packet(FcastProtocol.PLAY, body))
            if (!playing) add(FcastProtocol.Packet(FcastProtocol.PAUSE, null))
        }
        if (enqueueControl(Outbound(packets))) return true
        if (!preserveOnBackpressure) finish("CONTROL_QUEUE_FULL")
        return false
    }

    /** Clock probes are optional telemetry, not essential control. A slow
     * connection may drop one probe without disconnecting video or occupying
     * all control slots. Timing batches are admitted atomically and stay ordered. */
    fun sendOptionalClock(body: JSONObject): Boolean {
        if (closed.get() || !optionalClockPending.compareAndSet(false, true)) return false
        if (telemetry.trySend(Outbound(listOf(FcastProtocol.Packet(FcastProtocol.TIMING, body)),
                optionalClock = true)).isSuccess) return true
        optionalClockPending.set(false)
        return false
    }

    /** All chunks of a frame/table/geometry batch are accepted together.
     * The caller must schedule a complete refresh after rejection. */
    fun sendTimingBatch(messages: List<JSONObject>): Boolean {
        if (messages.isEmpty()) return true
        require(messages.size <= 24)
        if (closed.get() || !timingPending.compareAndSet(false, true)) {
            timingDropped.incrementAndGet()
            return false
        }
        if (telemetry.trySend(Outbound(messages.map { FcastProtocol.Packet(FcastProtocol.TIMING, it) }, true)).isSuccess)
            return true
        timingPending.set(false)
        timingDropped.incrementAndGet()
        return false
    }
    private fun finish(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        runCatching { android.util.Log.i("PitwallCast", "CAST_CONTROL_CLOSE id=$connectionId peer=$peerConnectionId reason=$reason " +
            "handshake=$handshakeDone elapsedMs=${(System.nanoTime()-startedNs)/1_000_000} " +
            "sent=${sent.get()} received=${received.get()} lastRead=$lastRead lastWrite=$lastWrite timingDropped=${timingDropped.get()} " +
            "controlEnqueued=${admittedControls.get()} controlRejected=${rejectedControls.get()} " +
            "wireStarts=${wireStarts.get()} maxControlWaitUs=${peakControlWaitNs.get()/1000} timingFlushed=${timingFlushed.get()}") }
        // Terminal connections must not retain queued JSON/control/timing payloads.
        // close() drains queued items; cancel() discards them when both I/O jobs retire.
        outgoing.cancel()
        telemetry.cancel()
        health.cancel()
        drawn.cancel()
        timingPending.set(false)
        optionalClockPending.set(false)
        runCatching { socket.close() }
        reader?.cancel(); writer?.cancel()
        scope.launch { onClosed(reason) }
    }
    fun rejectControl() = finish("CONTROL_REJECTED")
    override fun close() = finish("LOCAL_CLOSE")
}
