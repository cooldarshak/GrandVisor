package app.grandvisor.cast.local

import app.grandvisor.cast.NativeCastFeedLimit

import org.json.JSONObject

/** Receipt for a layout drawn by the renderer within one already authorized load. */
internal data class RetainedLayoutSubmission(val playbackId: String, val revision: Long, val visibleWindows: Int) {
    init {
        require(playbackId.isNotBlank() && playbackId.length <= 80)
        require(revision > 0 && visibleWindows in 1..NativeCastFeedLimit.CURRENT)
    }

    fun packet(): JSONObject = JSONObject()
        .put("action", "retainedLayoutSubmitted")
        .put("playbackId", playbackId)
        .put("layoutRevision", revision)
        .put("visibleWindows", visibleWindows)

    companion object {
        fun revision(message: JSONObject): Long? = when (val value = message.opt("layoutRevision")) {
            is Int -> value.toLong().takeIf { it > 0 }
            is Long -> value.takeIf { it > 0 }
            else -> null
        }

        fun decode(message: JSONObject): RetainedLayoutSubmission? {
            val load = (message.opt("playbackId") as? String)?.takeIf { it.isNotBlank() && it.length <= 80 }
                ?: return null
            val revision = revision(message) ?: return null
            val windows = (message.opt("visibleWindows") as? Int)?.takeIf { it in 1..NativeCastFeedLimit.CURRENT } ?: return null
            return RetainedLayoutSubmission(load, revision, windows)
        }
    }
}
