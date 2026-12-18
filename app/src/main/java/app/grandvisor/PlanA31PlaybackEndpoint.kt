package app.grandvisor

import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/** Main-thread callback counters for one actual player and its currently attached output. */
internal data class PlanA31PlaybackEndpoint(
    val id: Long, val output: String, val surfaceGeneration: Long?, val displayId: Int?,
    val videoDecoders: Int, val videoEvents: Long, val audioDecoders: Int, val audioEvents: Long,
    val audioTracks: Int, val audioTrackEvents: Long, val audioPositionStarts: Long,
    val audioUnderruns: Long, val audioSinkErrors: Long, val playing: Boolean, val sink: JSONObject? = null,
) {
    fun json() = JSONObject().put("id",id).put("output",output)
        .put("surfaceGeneration",surfaceGeneration ?: JSONObject.NULL).put("displayId",displayId ?: JSONObject.NULL)
        .put("videoDecoders",videoDecoders).put("videoEvents",videoEvents)
        .put("audioDecoders",audioDecoders).put("audioEvents",audioEvents)
        .put("audioTracks",audioTracks).put("audioTrackEvents",audioTrackEvents)
        .put("audioPositionStarts",audioPositionStarts).put("audioUnderruns",audioUnderruns)
        .put("audioSinkErrors",audioSinkErrors).put("playing",playing).put("sink",sink ?: JSONObject.NULL)

    companion object { val nextOwner = AtomicLong() }
}
