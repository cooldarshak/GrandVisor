package app.grandvisor.tiled

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** One publication of a promoted input. No media, URL or player reference.
 * A partial read can retry. At most one full local reader can earn credit. */
internal class PickerReadProof(
    val action: Long, val tapNs: Long, val receipt: Long, val cacheEpoch: Long,
    val session: Long, val production: Long, val group: Int, val lane: Int,
    val inputBytes: Int, val outputBytes: Int, val native: Boolean,
) {
    private companion object { val serial = AtomicLong() }
    private val publication = serial.incrementAndGet()
    private val opened = AtomicLong()
    private var delivered = false

    fun output() = JSONObject().put("scope","VERIFIED_GROUP_CACHE_PUBLICATION")
        .put("action",action).put("tapMonotonicNs",tapNs).put("publication",publication)
        .put("receipt",receipt).put("cacheEpoch",cacheEpoch).put("atlasSession",session)
        .put("productionEpoch",production).put("group",group).put("sourceIndex",lane)
        .put("bytes",inputBytes).put("outputBytes",outputBytes).put("nativeOutput",native)

    inner class Reader internal constructor(val index: Long, val epoch: Long, val request: Long, val lease: Long) {
        fun complete(bytes: Long, currentEpoch: Long, now: Long): JSONObject? = synchronized(this@PickerReadProof) {
            if (delivered || currentEpoch != epoch || bytes != outputBytes.toLong() || now < lease) return null
            delivered = true
            output().put("scope","COMPLETE_LOCAL_MEDIA3_READ").put("reader",index)
                .put("deliveryEpoch",epoch).put("requestNs",request).put("leaseNs",lease)
                .put("completeNs",now).put("readBytes",bytes)
        }
        fun belongsTo(proof: PickerReadProof?) = proof === this@PickerReadProof
    }

    fun open(epoch: Long, request: Long, lease: Long): Reader? {
        if (epoch < 0 || request < tapNs || lease < request || inputBytes <= 0 || outputBytes <= 0) return null
        return Reader(opened.incrementAndGet(),epoch,request,lease)
    }
}
