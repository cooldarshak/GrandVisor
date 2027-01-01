package app.grandvisor.cast.local

import org.json.JSONObject

internal data class ReceiverVideoRead(val requestId: Long, val completedMs: Long, val bytes: Long,
                                      val relayResourceId: String? = null) {
    fun json() = JSONObject().put("requestId",requestId).put("completedMs",completedMs).put("bytes",bytes)
        .put("relayResourceId",relayResourceId)

    companion object {
        private val resourceId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        fun relayResource(headers: Map<String, List<String>>, consumedBytes: Long): String? {
            fun value(name: String) = headers.entries.filter { it.key.equals(name, ignoreCase = true) }
                .singleOrNull()?.value?.singleOrNull()
            if (value("Content-Length")?.toLongOrNull() != consumedBytes || consumedBytes <= 0 ||
                headers.keys.any { it.equals("Content-Range", ignoreCase = true) }) return null
            return value(app.grandvisor.cast.RELAY_VIDEO_RECEIPT_HEADER)?.takeIf(resourceId::matches)
        }

        fun decode(packet: JSONObject?, sampleMs: Long): ReceiverVideoRead? {
            fun number(key: String): Long? = when (val value = packet?.opt(key)) {
                is Int -> value.toLong()
                is Long -> value
                else -> null
            }
            return ReceiverVideoRead(
                number("requestId")?.takeIf { it > 0L } ?: return null,
                number("completedMs")?.takeIf { it in 0L..sampleMs } ?: return null,
                number("bytes")?.takeIf { it > 0L } ?: return null,
                packet?.optString("relayResourceId")?.takeIf(resourceId::matches),
            )
        }
    }
}

/** Two successive, same-owner LAN observations. Buffer counts alone cannot
 * prove movement of the installed source. Muting does not erase a picture,
 * but it cannot support an audible-programme health decision. */
internal class ReceiverProgrammeWindow {
    private class Sample(val owner: Any, val receipt: ReceiverDecoderReceipt, val at: Long,
                         val ptsUs: Long, val serial: Long, val breaks: Long,
                         val audible: Boolean, val underruns: Long, val errors: Long, val tracks: Long,
                         val revision: Long?, val frameGeneration: Long?, val lanes: String?,
                         val videoRead: ReceiverVideoRead?)
    private var last: Sample? = null
    private var advancing = false
    private var healthy = false
    private var audioObserved = false
    private var provenLanes: String? = null
    private var firstDrawAt: Long? = null
    private var provenVideoRead: ReceiverVideoRead? = null

    fun reset() {
        last = null
        advancing = false
        healthy = false
        audioObserved = false
        provenLanes = null
        firstDrawAt = null
        provenVideoRead = null
    }

    /** Return the first sender arrival only for a new advancing pair. */
    fun observe(owner: Any, receipt: ReceiverDecoderReceipt, at: Long, packet: JSONObject?): Long? {
        val before = last
        reset()
        if (packet == null || receipt.activeVideoDecoders != 1 || at < 0) return null
        fun counter(key: String): Long? = when (val value = packet.opt(key)) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }?.takeIf { it >= 0L }
        val sample = Sample(owner, receipt, at, counter("ptsUs") ?: return null,
            counter("decoderSerial")?.takeIf { it > 0 } ?: return null, counter("breaks") ?: return null,
            packet.opt("audible") == true, counter("dropsAudio") ?: -1L,
            counter("sinkErrors") ?: -1L, counter("trackEvents") ?: -1L,
            counter("sourceRevision")?.takeIf { it > 0 }, counter("frameGeneration"),
            (packet.opt("lanes") as? String)?.takeIf(::validMotionLanes),
            ReceiverVideoRead.decode(packet.optJSONObject("videoRead"),receipt.receiverElapsedMs))
        last = sample
        if (before == null || before.owner !== owner || at-before.at !in 1..1_500L) return null
        val old = before.receipt
        if (old.loadId != receipt.loadId || old.clockEpoch != receipt.clockEpoch || old.generation != receipt.generation ||
            receipt.receiverElapsedMs-old.receiverElapsedMs !in 1..1_500L ||
            receipt.renderedVideoBuffers <= old.renderedVideoBuffers || old.droppedVideoBuffers != receipt.droppedVideoBuffers ||
            sample.ptsUs-before.ptsUs !in 1..1_500_000L || sample.serial != before.serial || sample.breaks != before.breaks)
            return null
        advancing = true
        if (sample.revision != null && sample.revision == before.revision &&
            sample.frameGeneration != null && sample.frameGeneration == before.frameGeneration &&
            sample.lanes != null && sample.lanes == before.lanes) {
            provenLanes = sample.lanes
            firstDrawAt = before.at
            provenVideoRead = sample.videoRead?.takeIf { it == before.videoRead }
        }
        audioObserved = before.audible && sample.audible &&
            minOf(before.underruns, sample.underruns, before.errors, sample.errors, before.tracks, sample.tracks) >= 0
        healthy = audioObserved && sample.underruns == before.underruns &&
            sample.errors == before.errors && sample.tracks == before.tracks
        return before.at
    }

    fun matchesScene(lanes: String) = provenLanes == lanes
    fun sceneStart(owner: Any, load: String, epoch: Long, now: Long, lanes: String): Long? =
        firstDrawAt.takeIf { current(owner,load,epoch,now,requireAudio = false) && matchesScene(lanes) }

    fun sceneAudioHealthy(owner: Any, load: String, epoch: Long, now: Long, lanes: String): Boolean? =
        healthy.takeIf { audioObserved && sceneStart(owner, load, epoch, now, lanes) != null }

    fun sceneVideoRead(owner: Any, load: String, epoch: Long, now: Long, lanes: String): ReceiverVideoRead? =
        provenVideoRead?.takeIf { sceneStart(owner,load,epoch,now,lanes) != null }

    fun containsLane(window: Int, source: Int): Boolean {
        val lanes = provenLanes ?: return false
        val key = "$window:$source"
        return lanes == key || lanes.startsWith("$key,") || lanes.endsWith(",$key") || lanes.contains(",$key,")
    }

    /** Every window in a receiver draw must have one unambiguous source.
     * Ignore malformed lane evidence without discarding the audio counters. */
    private fun validMotionLanes(serialized: String): Boolean {
        if (serialized.length !in 1..512) return false
        val entries = serialized.split(',',limit = 25)
        if (entries.size > 24) return false
        var previous: Int? = null
        for (entry in entries) {
            val separator = entry.indexOf(':')
            if (separator < 1) return false
            val window = entry.substring(0,separator).toIntOrNull() ?: return false
            val source = entry.substring(separator + 1).toIntOrNull() ?: return false
            val before = previous
            if (source !in 0..23 || before != null && window <= before || entry != "$window:$source") return false
            previous = window
        }
        return true
    }

    fun current(owner: Any?, load: String, epoch: Long, now: Long, requireAudio: Boolean): Boolean {
        val sample = last ?: return false
        return advancing && (!requireAudio || healthy) && sample.owner === owner && sample.receipt.loadId == load &&
            sample.receipt.clockEpoch == epoch && now-sample.at in 0..1_500L
    }
}

/** Optional FCast diagnostic metadata. It never authorizes a handoff or a playback effect. */
internal data class ReceiverDecoderReceipt(
    val loadId: String,
    val clockEpoch: Long,
    val generation: Int,
    val receiverElapsedMs: Long,
    val activeVideoDecoders: Int,
    val renderedVideoBuffers: Int,
    val droppedVideoBuffers: Int,
) {
    fun json() = JSONObject().put("loadId", loadId).put("clockEpoch", clockEpoch)
        .put("generation", generation).put("receiverElapsedMs", receiverElapsedMs)
        .put("activeVideoDecoders", activeVideoDecoders).put("renderedVideoBuffers", renderedVideoBuffers)
        .put("droppedVideoBuffers", droppedVideoBuffers)

    fun follows(previous: ReceiverDecoderReceipt): Boolean = loadId != previous.loadId ||
        clockEpoch != previous.clockEpoch || receiverElapsedMs > previous.receiverElapsedMs

    companion object {
        fun decode(row: JSONObject?, loadId: String, epoch: Long): ReceiverDecoderReceipt? {
            if (row == null || loadId.isBlank() || row.opt("loadId") != loadId) return null
            fun read(key: String): Long? = when (val value = row.opt(key)) {
                is Int -> value.toLong()
                is Long -> value
                else -> null
            }
            if (epoch < 0 || read("clockEpoch") != epoch) return null
            val generation = read("generation")?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return null
            val receiverAt = read("receiverElapsedMs")?.takeIf { it >= 0 } ?: return null
            val decoders = read("activeVideoDecoders")?.takeIf { it in 0..8 } ?: return null
            val rendered = read("renderedVideoBuffers")?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: return null
            val dropped = read("droppedVideoBuffers")?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: return null
            return ReceiverDecoderReceipt(loadId, epoch, generation.toInt(), receiverAt,
                decoders.toInt(), rendered.toInt(), dropped.toInt())
        }
    }
}
