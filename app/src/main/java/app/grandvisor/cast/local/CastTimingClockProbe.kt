package app.grandvisor.cast.local

import org.json.JSONObject
import kotlin.math.abs

/**
 * Phone-owned, bounded request/reply timing sample. Both elapsed timestamps are
 * on the phone; the TV reports its player position, never a cross-device clock.
 * Existing PLAYBACK_UPDATE remains the playback control authority.
 * Old peers ignore the optional message and fall back to the existing clock.
 */
internal class CastTimingClockProbe(private val nowMs: () -> Long) {
    private data class Request(val load: String, val epoch: Long, val sequence: Long, val sent: Long, val captureSubmission: Boolean)
    private data class Sample(val load: String, val epoch: Long, val position: Long,
        val received: Long, val rtt: Long, val running: Boolean, val speed: Float,
        val submissionUs: Long?, val frameEpoch: Long?, val indexedResource: String?)
    private var pending: Request? = null
    private var sample: Sample? = null
    private var lastSent = Long.MIN_VALUE
    private var sequence = 0L
    private var lastLoad = ""
    private var lastEpoch = -1L

    /** Retire both the current sample and any in-flight reply after a
     * local seek/pause/speed command or a receiver state transition. */
    fun invalidate() {
        pending = null
        sample = null
        lastSent = Long.MIN_VALUE
    }

    fun request(load: String, epoch: Long, captureSubmission: Boolean = false): JSONObject? {
        if (load.isEmpty() || epoch < 0L) return null
        val now = nowMs()
        if (now < 0L) { invalidate(); return null }
        // A discontinuous local elapsed clock invalidates both samples and
        // pending transport timestamps before issuing a fresh sequence.
        if (lastSent != Long.MIN_VALUE && now < lastSent) invalidate()
        if (load != lastLoad || epoch != lastEpoch) {
            invalidate()
            lastLoad = load; lastEpoch = epoch
        }
        val old = pending
        if (old != null && now - old.sent in 0L..1_000L) return null
        if (lastSent != Long.MIN_VALUE && now - lastSent in 0L until 500L) return null
        val request = Request(load, epoch, ++sequence, now, captureSubmission)
        pending = request
        lastSent = now
        return JSONObject().put("kind", "clockProbe").put("playbackId", load)
            .put("clockEpoch", epoch).put("probeSequence", request.sequence)
            .apply { if (captureSubmission) put("captureSubmission", true) }
    }

    fun accept(body: JSONObject, load: String, epoch: Long): Boolean {
        val request = pending ?: return false
        if (request.load != load || request.epoch != epoch ||
            body.optString("kind") != "clockReply" || body.optString("playbackId") != load ||
            exactLong(body, "clockEpoch") != epoch ||
            exactLong(body, "probeSequence") != request.sequence) return false
        pending = null
        val now = nowMs()
        val rtt = now - request.sent
        val position = exactLong(body, "positionMs")
        val speed = (body.opt("speed") as? Number)?.toFloat() ?: Float.NaN
        if (rtt !in 0L..500L || position == null || position !in 0L..604_800_000L ||
            !speed.isFinite() || speed !in .25f..4f || body.opt("running") !is Boolean) {
            sample = null
            return false
        }
        sample = Sample(load, epoch, position, now, rtt, body.optBoolean("running"), speed,
            if (request.captureSubmission) exactLong(body, "submissionUs") else null,
            if (request.captureSubmission) exactLong(body, "frameEpoch") else null,
            if (request.captureSubmission) body.optString("indexedResourceId").takeIf(resourceId::matches) else null)
        return true
    }

    fun position(load: String, epoch: Long, running: Boolean, speed: Float, duration: Long): Long? {
        val value = sample ?: return null
        val age = nowMs() - value.received
        if (value.load != load || value.epoch != epoch || value.running != running ||
            !speed.isFinite() || speed !in .25f..4f || abs(value.speed - speed) > .001f) {
            sample = null
            return null
        }
        if (age !in 0L..1_000L) { sample = null; return null }
        // Half-RTT estimates transport age; it is bounded and may be asymmetric.
        // This predicts only media clock, never driver coordinates.
        val projected = value.position + if (running) ((age + value.rtt / 2L) * value.speed).toLong() else 0L
        // Some live receiver clocks use an absolute stream position while
        // the reported duration describes a rolling window. Never clamp a
        // valid authoritative sample back into an unrelated duration.
        return projected.coerceIn(0L, duration.takeIf { it >= value.position && it > 0L } ?: Long.MAX_VALUE)
    }

    /** The receiver sampled after the request left and before the reply arrived.
     * This brackets controller position at unit speed. The submitted codec PTS
     * is a separate observation and is never advanced using the sender clock. */
    fun submissionSample(load: String, epoch: Long): JSONObject? {
        val value = sample?.takeIf { it.load == load && it.epoch == epoch && it.running && it.speed == 1f }
            ?: return null
        val age = nowMs() - value.received
        if (age !in 0L..250L || value.rtt > 250L) return null
        val pts = value.submissionUs ?: return null
        val frameEpoch = value.frameEpoch ?: return null
        return JSONObject().put("scope", "PAIRED_SUBMISSION_PROBE")
            .put("samplePositionMs", value.position).put("sampleAgeMs", age).put("roundTripMs", value.rtt)
            .put("lowerPositionMs", (value.position+age-1L).coerceAtLeast(0))
            .put("upperPositionMs", value.position+age+value.rtt+1L)
            .put("submissionUs", pts).put("frameEpoch", frameEpoch).put("indexedResourceId", value.indexedResource)
    }

    companion object {
        private val resourceId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        /** JSON's optLong coerces fractional values and strings. A wire
         * identity must be an exact integer, not a rounded epoch/sequence. */
        private fun exactLong(body: JSONObject, key: String): Long? {
            val number = body.opt(key) as? Number ?: return null
            val value = number.toDouble()
            // Limit identities to exactly representable JSON integers.
            if (!value.isFinite() || value < 0.0 || value > 9_007_199_254_740_991.0 ||
                value != kotlin.math.floor(value)) return null
            return value.toLong()
        }

        fun reply(body: JSONObject, load: String, epoch: Long, position: Long,
            running: Boolean, speed: Float): JSONObject? {
            val seq = exactLong(body, "probeSequence") ?: return null
            if (load.isEmpty() || body.optString("kind") != "clockProbe" ||
                body.optString("playbackId") != load || exactLong(body, "clockEpoch") != epoch ||
                seq <= 0L || position !in 0L..604_800_000L || !speed.isFinite() || speed !in .25f..4f) return null
            return JSONObject().put("kind", "clockReply").put("playbackId", load)
                .put("clockEpoch", epoch).put("probeSequence", seq).put("positionMs", position)
                .put("running", running).put("speed", speed.toDouble())
        }
    }
}

/** Receiver-side replay fence. A probe has meaning only for its current
 * authenticated transport, load and clock epoch. Invalid samples never advance it. */
internal class ReceiverClockProbeGate {
    private var owner: Any? = null
    private var loadId = ""
    private var revision = -1L
    private var sequence = 0L
    fun clear() { owner = null; loadId = ""; revision = -1L; sequence = 0L }

    fun reply(transport: Any, body: JSONObject, load: String, epoch: Long,
              position: Long, running: Boolean, speed: Float): JSONObject? {
        val result = CastTimingClockProbe.reply(body, load, epoch, position, running, speed) ?: return null
        val next = result.getLong("probeSequence")
        if (owner === transport && loadId == load) {
            if (epoch < revision || (epoch == revision && next <= sequence)) return null
        }
        owner = transport; loadId = load; revision = epoch; sequence = next
        return result
    }
}
