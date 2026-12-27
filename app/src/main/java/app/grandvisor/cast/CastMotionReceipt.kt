package app.grandvisor.cast

import org.json.JSONObject

/** Receipts are evidence only. No incoming packet can authorize playback.
 * Compare media timestamps on one receiver and elapsed time only on the sender. */
internal class CastMotionReceipt {
    private data class Request(val owner: Any, val load: String, val revision: Long, val windows: Int, val sentMs: Long)
    private var current: Request? = null
    fun request(owner: Any, load: String, revision: Long, windows: Int, nowMs: Long) {
        current = Request(owner,load,revision,windows,nowMs).takeIf {
            load.isNotBlank() && load.length <= 80 && revision > 0 && windows in 1..24
        }
    }

    fun cancel() { current = null }
    fun receive(owner: Any, load: String, packet: JSONObject, nowMs: Long): Long? {
        val wanted = current ?: return null
        fun number(key: String) = when (val value = packet.opt(key)) {
            is Long -> value
            is Int -> value.toLong()
            else -> -1L
        }
        val first = number("firstPtsUs")
        val last = number("nextPtsUs")
        if (owner !== wanted.owner || wanted.load != load || packet.opt("playbackId") != load ||
            number("layoutRevision") != wanted.revision || number("visibleWindows") != wanted.windows.toLong() ||
            first < 0 || last <= first || last-first > 1_000_000L || nowMs-wanted.sentMs !in 0..15_000L)
            return null
        current = null
        return nowMs-wanted.sentMs
    }
}
