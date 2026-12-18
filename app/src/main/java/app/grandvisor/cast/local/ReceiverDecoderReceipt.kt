package app.grandvisor.cast.local

import org.json.JSONObject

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
