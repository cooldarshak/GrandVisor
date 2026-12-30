package app.grandvisor.cast

import org.json.JSONObject

/** Receipts are evidence only. No incoming packet can authorize playback.
 * Compare media timestamps on one receiver and elapsed time only on the sender. */
internal class CastMotionReceipt {
    private data class Request(val owner: Any, val load: String, val revision: Long, val windows: Int, val sentMs: Long, val lanes:String?)
    private var current: Request? = null
    // AppState allocates one monotonically increasing retainedLayoutSerial
    // for the lifetime of both gates, even across load and owner changes.
    // A replay must never re-arm a consumed receipt or reset its start.
    private var highWater=0L
    @Synchronized fun request(owner: Any, load: String, revision: Long, windows: Int, nowMs: Long, lanes:String?=null) {
        if (revision<=highWater || load.isBlank() || load.length>80 || windows !in 1..24 || nowMs<0) return
        highWater=revision
        current=Request(owner,load,revision,windows,nowMs,lanes)
    }

    @Synchronized fun cancel() { current = null }
    @Synchronized fun receive(owner: Any, load: String, packet: JSONObject, nowMs: Long): Long? {
        val wanted = current ?: return null
        fun number(key: String) = when (val value = packet.opt(key)) {
            is Long -> value
            is Int -> value.toLong()
            else -> -1L
        }
        val first = number("firstPtsUs")
        val last = number("nextPtsUs")
        if (nowMs<wanted.sentMs) return null
        if (nowMs-wanted.sentMs>15_000L) { current=null; return null }
        if (wanted.lanes!=null && packet.opt("lanes")!=wanted.lanes) return null
        if (owner !== wanted.owner || wanted.load != load || packet.opt("playbackId") != load ||
            number("layoutRevision") != wanted.revision || number("visibleWindows") != wanted.windows.toLong() ||
            first < 0 || last <= first || last-first > 1_000_000L)
            return null
        current = null
        return nowMs-wanted.sentMs
    }
}


// Sender and receiver derive this independently from the accepted scene.
// These are local numeric window/source IDs, never media or account tokens.
internal fun motionLanes(scene: app.grandvisor.scene.VideoScene):String =
    scene.windows.sortedBy { it.id }.joinToString(",") { "${it.id}:${it.source}" }

/** Receiver durations are measured locally. The sender uses a millisecond
 * clock, so allow one tick of quantisation, never a negative transit time. */
internal data class ReceiverSpan(val firstNs:Long,val motionNs:Long,val residualNs:Long) {
    companion object {
        fun parse(packet:JSONObject,elapsedMs:Long):ReceiverSpan? {
            if (elapsedMs !in 0..15_000L) return null
            fun duration(key:String) = when(val value=packet.opt(key)) {
                is Long -> value
                is Int -> value.toLong()
                else -> -1L
            }
            val first=duration("receiverFirstNs")
            val motion=duration("receiverMotionNs")
            val total=elapsedMs*1_000_000L
            if (first !in 0..motion || motion>=total+1_000_000L) return null
            return ReceiverSpan(first,motion,(total-motion).coerceAtLeast(0L))
        }
    }
}
