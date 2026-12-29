package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** One suite per playback owner. A checkpoint describes coverage, never a
 * latency pass. The individual CameraTrial reports retain the measured rows. */
internal class CameraSuite(val output: CameraOutput, val id: Long) {
    enum class Phase(val title: String, val needsClearReplay: Boolean = true) {
        COLD("D · Cold camera"),
        RANGE("F · Download and range"),
        METADATA("B · Metadata ready"),
        PREPARED("A · Prepared video"),
        INDEXED("Previous keyframe"),
        ORDINARY("Ordinary comparison"),
        GRID("E · Shared grid", false),
        MANUAL("C · Automatic picker", false),
        DIRECTOR("C · Smart Director", false)
    }

    private val rows = linkedMapOf<Phase, Pair<String, String>>()
    var stopReason: String? = null
        private set

    fun interrupted(reason: String, detail: String = "") {
        stopReason = reason
        rows.entries.firstOrNull { it.value.first == "RUNNING" }?.let { row ->
            record(row.key,"INTERRUPTED",detail.ifBlank { reason })
        }
    }
    fun excluded(step: Phase): String? = when {
        !step.needsClearReplay -> null
        output.remote -> "Receiver owns playback"
        output.protected -> "Protected output"
        output.live -> "Live window"
        else -> null
    }

    fun record(step: Phase, state: String, detail: String) {
        rows[step] = state to detail.take(512)
    }

    fun checkpoint(state:String, sampleWarnings:Long=0, interruptions:Long=0) = "A7_SUITE " + JSONObject()
        .put("id", id).put("route",output.route.name).put("live",output.live)
        .put("secure",output.protected).put("remote",output.remote).put("state",state)
        .put("sampleWarnings",sampleWarnings).put("interruptions",interruptions)
        .put("stopReason",stopReason ?: JSONObject.NULL)
        .put("steps",JSONArray().apply {
            for (step in Phase.entries) put(JSONObject().put("step",step.name)
                .put("status",rows[step]?.first ?: "NOT_RUN")
                .put("detail",rows[step]?.second.orEmpty()))
        })

    fun summary() = Phase.entries.joinToString("\n") { step ->
        step.title+" · "+(rows[step]?.second ?: "Not run")
    }
}
