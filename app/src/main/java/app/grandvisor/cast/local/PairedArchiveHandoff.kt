package app.grandvisor.cast.local

import app.grandvisor.cast.CastRecoveryPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.json.JSONObject
import java.util.UUID

/** The staged receiver's clock and acknowledgements stay separate from the active controller. */
internal class PairedArchiveHandoff(val loadId: String, private val nowMs: () -> Long) {
    data class BakedClock(val id: String, val mediaSequence: Long) {
        companion object {
            fun decode(body: JSONObject): BakedClock? {
                val clock = body.optJSONObject("bakedClock") ?: return null
                val id = clock.optString("id")
                val sequence = clock.optLong("mediaSequence", -1L)
                if (id.isBlank() || id.length > 80 || sequence < 0L) return null
                return BakedClock(id, sequence)
            }
        }
    }

    data class Status(val epoch: Long, val playing: Boolean, val buffering: Boolean,
                      val positionMs: Long, val durationMs: Long, val speed: Float, val receivedAtMs: Long,
                      val liveWindowUtcMs: Long?, val nativeWindow: LongRange?, val bakedClock: BakedClock?)

    val capabilities = CompletableDeferred<JSONObject>()
    var rendered = false
        private set
    var status: Status? = null
        private set
    private var latestEpoch = -1L
    private var alignRequest: Pair<String, Long>? = null
    var alignedEpoch: Long? = null
        private set
    private var volumeRequest: Pair<String, Int>? = null
    val volumeApplied = CompletableDeferred<Unit>()
    private data class Draw(val epoch: Long, val sequence: Long, val rows: Int, val cars: Int)
    private val issuedTiming = LinkedHashSet<Long>()
    private var timingEpoch = -1L
    private var timingDraw: Draw? = null

    // Packet handling and the handoff both run on the controller dispatcher.
    // StateFlow rechecks on subscription, including a packet that beat the waiter.
    // A wake is never evidence of a clock, picture, or successful draw.
    private val revisions = MutableStateFlow(0L)

    suspend fun awaitEvidence(watchdogMs: Long, ready: () -> Boolean) {
        if (ready()) return
        if (withTimeoutOrNull(watchdogMs) { revisions.first { ready() } } != null) {
            // Never commit a transfer inside the receiver's packet handler.
            yield()
        }
    }

    fun timingSent(epoch: Long, sequence: Long) {
        if (timingEpoch != epoch) {
            timingEpoch = epoch
            issuedTiming.clear()
            timingDraw = null
        }
        issuedTiming.add(sequence)
        if (issuedTiming.size > 16) issuedTiming.remove(issuedTiming.first())
    }

    fun timingReady(map: Boolean, tower: Boolean): Boolean = timingDraw?.let { draw ->
        draw.epoch == status?.epoch && draw.sequence in issuedTiming &&
            (!map || draw.cars > 0) && (!tower || draw.rows > 0)
    } == true

    fun requestAlignment(connection: FcastConnection, targetMs: Long): Boolean {
        val previous = status ?: return false
        if (targetMs !in (previous.nativeWindow ?: 0L until previous.durationMs)) return false
        val ticket = UUID.randomUUID().toString()
        alignRequest = ticket to previous.epoch
        alignedEpoch = null
        return connection.send(FcastProtocol.UI_CONTROL, JSONObject().put("action", "outputHandoffAlign")
            .put("playbackId", loadId).put("ticket", ticket).put("time", targetMs / 1_000.0))
    }

    fun requestVolume(connection: FcastConnection, volume: Int): Boolean {
        val ticket = UUID.randomUUID().toString()
        volumeRequest = ticket to volume
        return connection.send(FcastProtocol.UI_CONTROL, JSONObject().put("action", "outputHandoffVolume")
            .put("playbackId", loadId).put("ticket", ticket).put("volume", volume))
    }

    fun playingPosition(advancing: Boolean, speed: Float, maxAgeMs: Long): Long? {
        val sample = status ?: return null
        val age = nowMs() - sample.receivedAtMs
        if (!rendered || sample.buffering || sample.playing != advancing || sample.speed != speed ||
            age !in 0L..maxAgeMs) return null
        if (alignRequest != null && alignedEpoch != sample.epoch) return null
        return (sample.positionMs + if (advancing) (age * sample.speed.toDouble()).toLong() else 0L)
            .coerceAtMost(sample.durationMs)
    }

    fun accept(packet: FcastProtocol.Packet) {
        val body = packet.body ?: return
        if (body.optString("playbackId") != loadId) return
        when (packet.opcode) {
            FcastProtocol.RENDERING -> {
                if (rendered) return
                rendered = true
                revisions.value++
            }
            FcastProtocol.PLAYBACK_UPDATE -> {
                val previous = status
                acceptStatus(body)
                if (previous !== status) revisions.value++
            }
            FcastProtocol.TIMING -> if (body.optString("kind") == "handoffDrawn") {
                val epoch = body.optLong("clockEpoch", -1L)
                val sequence = body.optLong("sequence", -1L)
                val rows = body.optInt("rows", -1)
                val cars = body.optInt("cars", -1)
                if (epoch == timingEpoch && sequence in issuedTiming &&
                    sequence > 0L && rows in 0..24 && cars in 0..24) {
                    timingDraw = Draw(epoch, sequence, rows, cars)
                    revisions.value++
                }
            }
            FcastProtocol.UI_CONTROL -> when (body.optString("action")) {
                "outputHandoffAligned" -> {
                    val (ticket, beforeEpoch) = alignRequest ?: return
                    val epoch = body.optLong("clockEpoch", -1L)
                    if (body.optString("ticket") == ticket && epoch > beforeEpoch &&
                        body.optLong("frameGeneration", -1L) > 0L) {
                        alignedEpoch = epoch
                        revisions.value++
                    }
                }
                "outputHandoffVolumeApplied" -> {
                    val (ticket, volume) = volumeRequest ?: return
                    if (body.optString("ticket") == ticket && body.optDouble("volume", -1.0) == volume.toDouble())
                        volumeApplied.complete(Unit)
                }
            }
        }
    }

    private fun acceptStatus(body: JSONObject) {
        val epoch = body.optLong("clockEpoch", -1L)
        val state = body.optInt("state", -1)
        val time = body.optDouble("time", Double.NaN)
        val duration = body.optDouble("duration", Double.NaN)
        val speed = body.optDouble("speed", Double.NaN)
        if (epoch < 0L || epoch < latestEpoch || !CastRecoveryPolicy.validPlaybackStatus(state, time, duration, speed)) return
        latestEpoch = epoch
        val position = (time * 1_000L).toLong()
        val nativeWindow = body.optJSONObject("handoffNativeWindow")?.let { window ->
            val start = window.optLong("startMs", -1L)
            val end = window.optLong("endMs", -1L)
            if (start !in 0L until 604_800_000L || end !in (start + 1L)..604_800_000L || position !in start until end) null
            else start until end
        }
        if (state == 0 || duration <= 0.0 && nativeWindow == null) {
            status = null
            return
        }
        val wallClock = body.optLong("wallClockMs", -1L).takeIf {
            body.optBoolean("seekableLiveWindow") && it in 946684800000L..4102444800000L
        }?.minus(position)
        status = Status(epoch, state == 1, body.optBoolean("buffering", true), position,
            nativeWindow?.let { it.last + 1L } ?: (duration * 1_000L).toLong(), speed.toFloat(), nowMs(),
            wallClock, nativeWindow, BakedClock.decode(body))
    }
}
