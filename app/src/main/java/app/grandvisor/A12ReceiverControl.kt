package app.grandvisor

import android.os.SystemClock
import app.grandvisor.cast.GoogleReceiverStatsGate
import app.grandvisor.cast.local.ReceiverDecoderReceipt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Main-looper observer of already accepted receiver telemetry during a HUD
 * control. The receiver and sender clocks have separate origins. Never send
 * a command, export a load identifier or infer audio health from video. */
internal class A12ReceiverControl(private val owner: Any?, private val load: String,
                                 private val epoch: Long?) {
    private data class Point(val arrival: Long, val elapsed: Long, val generation: Int,
        val frames: Long, val drops: Long, val ready: Boolean, val sequence: Long? = null,
        val position: Long? = null, val decoders: Int? = null, val serial: Long? = null,
        val underruns: Long? = null, val errors: Long? = null, val tracks: Long? = null,
        val breaks: Long? = null, val audible: Boolean? = null)

    private val done = CompletableDeferred<Unit>()
    private val evidence = JSONObject().put("scope",if (epoch == null) "CAF_MEDIA" else "PAIRED_DECODER")
        .put("status","NO_SAMPLE").put("samples",0).put("audio","UNAVAILABLE")
        .put("hudDraw","UNAVAILABLE").put("presentation","UNAVAILABLE")
    private var first: Point? = null
    private var started = -1L
    private var count = 0

    fun matches(current: Any?, id: String, clock: Long?) = owner === current && load == id && epoch == clock

    suspend fun collect(current: () -> Boolean): Boolean {
        if (!current()) return false
        if (owner == null || load.isBlank() || active != null) {
            evidence.put("status","OWNER_UNAVAILABLE")
            return true
        }
        started = SystemClock.elapsedRealtime()
        active = this
        try {
            // Two normal reports plus bounded scheduling and transport jitter.
            withTimeoutOrNull(if (epoch == null) 11_500L else 3_500L) { done.await() }
        } finally {
            if (active === this) active = null
            evidence.put("observationMs",SystemClock.elapsedRealtime()-started)
        }
        // Do not unwind the controller from inside the receiver callback.
        kotlinx.coroutines.yield()
        val valid = current()
        if (!valid) evidence.put("status","OWNER_CHANGED")
        return valid
    }

    fun result(): JSONObject = evidence

    private fun finish(status: String) {
        evidence.put("status",status)
        done.complete(Unit)
    }

    private fun accept(point: Point) {
        if (done.isCompleted || point.arrival < started) return
        evidence.put("samples",++count)
        val old = first
        if (!point.ready) return finish("NOT_PLAYING")
        if (point.frames < 0 || point.drops < 0) return finish("COUNTERS_UNAVAILABLE")
        if (old == null) {
            first = point
            evidence.put("status","MISSING_SECOND_SAMPLE").put("firstReceiverMs",point.elapsed)
                .put("firstArrivalMs",point.arrival).put("firstFrames",point.frames).put("firstDrops",point.drops)
                .put("decoders",point.decoders).put("firstSequence",point.sequence)
            return
        }
        if (old.generation != point.generation || old.serial != point.serial ||
            old.decoders != point.decoders || point.frames < old.frames || point.drops < old.drops ||
            point.elapsed <= old.elapsed || point.arrival < old.arrival) return finish("COUNTER_RESET")
        // Ignore adjacent callbacks describing the same render interval.
        if (point.elapsed-old.elapsed < 500L) return
        val dropped = point.drops-old.drops
        val frames = point.frames-old.frames
        evidence.put("lastReceiverMs",point.elapsed).put("lastArrivalMs",point.arrival)
            .put("lastFrames",point.frames).put("lastDrops",point.drops)
            .put("frames",frames).put("drops",dropped).put("lastSequence",point.sequence)
        if (old.sequence != null && point.sequence != null) {
            val missing = point.sequence-old.sequence-1
            evidence.put("missingSequences",missing)
            if (missing != 0L) return finish("SEQUENCE_GAP")
        } else if (point.elapsed-old.elapsed > 1_500L || point.arrival-old.arrival > 1_500L) {
            return finish("SAMPLE_GAP")
        }
        if (old.audible == true && point.audible == true && point.serial != null &&
            old.underruns != null && old.errors != null && old.tracks != null &&
            point.underruns != null && point.errors != null && point.tracks != null) {
            if (point.underruns < old.underruns || point.errors < old.errors || point.tracks < old.tracks)
                return finish("COUNTER_RESET")
            val unchanged = point.underruns == old.underruns && point.errors == old.errors && point.tracks == old.tracks
            evidence.put("audio",if (unchanged) "AUDIBLE_COUNTERS_STABLE" else "COUNTERS_CHANGED")
                .put("underruns",point.underruns-old.underruns).put("sinkErrors",point.errors-old.errors)
                .put("trackEvents",point.tracks-old.tracks)
        }
        finish(when {
            point.decoders != null && point.decoders != 1 -> "DECODER_COUNT_CHANGED"
            point.breaks != old.breaks || dropped > 0 -> "FRAME_LOSS"
            frames == 0L || old.position != null && point.position != null && point.position <= old.position -> "NO_ADVANCE"
            else -> "FRAME_COUNTERS_ADVANCED"
        })
    }

    companion object {
        private var active: A12ReceiverControl? = null
        fun paired(owner: Any?, receipt: ReceiverDecoderReceipt, arrival: Long, body: JSONObject) {
            val sample = active ?: return
            if (sample.owner !== owner || sample.load != receipt.loadId || sample.epoch != receipt.clockEpoch) return
            val programme = body.optJSONObject("programmeSample")
            fun value(name: String) = when (val raw = programme?.opt(name)) {
                is Long -> raw
                is Int -> raw.toLong()
                else -> null
            }?.takeIf { it >= 0L }
            sample.accept(Point(arrival,receipt.receiverElapsedMs,receipt.generation,
                receipt.renderedVideoBuffers.toLong(),receipt.droppedVideoBuffers.toLong(),
                body.optInt("state") == 1 && body.opt("buffering") == false,
                position = value("ptsUs"),decoders = receipt.activeVideoDecoders,serial = value("decoderSerial"),
                underruns = value("dropsAudio"),errors = value("sinkErrors"),tracks = value("trackEvents"),
                breaks = value("breaks"),audible = programme?.opt("audible") as? Boolean))
        }

        fun google(owner: Any?, load: String, arrival: Long, receipt: GoogleReceiverStatsGate.Sample) {
            val sample = active ?: return
            if (sample.owner !== owner || sample.load != load || sample.epoch != null) return
            sample.accept(Point(arrival,receipt.receiverElapsedMs,0,receipt.totalFrames,receipt.droppedFrames,
                receipt.paused == 0 && receipt.seeking == 0 && receipt.readyState >= 3 && receipt.positionMs >= 0,
                sequence = receipt.sequence,position = receipt.positionMs))
        }
    }
}
