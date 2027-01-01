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

    enum class Wait { CURRENT, SUPERSEDED, EXPIRED }

    /** The grace period belongs to the exact scene and receiver load sent. */
    fun waitState(activeLoad: String, sameOwnerAndSelection: Boolean,
                  sentAtMs: Long, nowMs: Long, timeoutMs: Long): Wait = when {
        activeLoad != playbackId || !sameOwnerAndSelection -> Wait.SUPERSEDED
        sentAtMs < 0L || nowMs < sentAtMs || nowMs - sentAtMs >= timeoutMs -> Wait.EXPIRED
        else -> Wait.CURRENT
    }

    companion object {
        fun revision(message: JSONObject): Long? = when (val value = message.opt("layoutRevision")) {
            is Int -> value.toLong().takeIf { it > 0 }
            is Long -> value.takeIf { it > 0 }
            else -> null
        }

        // A legacy sender may omit the serial only until this load receives
        // a versioned edit. A delayed legacy packet must never supersede it.
        fun acceptsRevision(message: JSONObject, last: Long): Boolean =
            if (!message.has("layoutRevision")) last == 0L
            else revision(message)?.let { it > last } == true

        fun decode(message: JSONObject): RetainedLayoutSubmission? {
            val load = (message.opt("playbackId") as? String)?.takeIf { it.isNotBlank() && it.length <= 80 }
                ?: return null
            val revision = revision(message) ?: return null
            val windows = (message.opt("visibleWindows") as? Int)?.takeIf { it in 1..NativeCastFeedLimit.CURRENT } ?: return null
            return RetainedLayoutSubmission(load, revision, windows)
        }
    }
}

/** Receiver-local observation starts when SCENE is accepted, before the
 * first layout draw. A draw is a prerequisite for a moving receipt, never
 * a reason to discard faults that occurred while the edit was pending. */
internal class RetainedEditWindow(
    val receivedNs: Long, owner: Any, private val generation: Int, val epoch: Long,
    private val decoderSerial: Long, private val underruns: Long, private val counters: Any?,
    private val drops: Int?,
    private val sinkBaseline: JSONObject? = null,
) {
    private val peer = java.lang.ref.WeakReference(owner)
    fun ownedBy(owner: Any, generation: Int) = peer.get() === owner && this.generation == generation

    fun matchesSample(model: app.grandvisor.scene.VideoScene, activeFormat: String?, sampledFormat: String?,
                      width: Int, height: Int): Boolean {
        if (activeFormat.isNullOrBlank() || sampledFormat != activeFormat) return false
        // A native atlas is separately fenced by owner, generation and
        // source revision. Other retained sources need exact stream bounds.
        return if (model.atlasGeneration != 0L) model.codecFormatId == activeFormat
            else width == model.atlasWidth && height == model.atlasHeight
    }

    fun addContinuity(packet: JSONObject, serial: Long, currentUnderruns: Long,
                      currentCounters: Any?, currentDrops: Int?, sinkNow: JSONObject? = null): JSONObject {
        // A new counters instance (or a reset) has no comparable delta.
        val delta = if (serial == decoderSerial && counters != null && counters === currentCounters &&
            drops != null && drops >= 0 && currentDrops != null && currentDrops >= drops)
            currentDrops - drops else -1
        return packet.put("sameDecoder",serial == decoderSerial)
            .put("underruns",if (currentUnderruns >= underruns) currentUnderruns-underruns else -1L)
            .put("drops",delta).apply {
                if (sinkBaseline != null && sinkNow != null) {
                    put("audioEvidence","RECEIVER_SINK")
                    put("audioSinkProgress",app.grandvisor.ProgrammeSinkTrace.verdict(sinkBaseline,sinkNow))
                }
            }
    }
}
