package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** One suite per playback owner. A checkpoint describes coverage, never a
 * latency pass. The individual CameraTrial reports retain the measured rows. */
internal class CameraSuite(val output: CameraOutput, val id: Long, private val tv: Boolean = output.route == CameraOutput.Route.TV) {
    enum class Phase(val title: String, val needsClearReplay: Boolean = true) {
        COLD("D · Cold camera", false),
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
    val ownerProbe get() = output.live || output.protected || output.remote

    fun excluded(step: Phase): String? = when {
        !step.needsClearReplay || step == Phase.ORDINARY -> null
        step == Phase.METADATA && output.live -> null
        ownerProbe && step == Phase.RANGE -> "No matched range and validator receipts from this playback owner"
        ownerProbe && step == Phase.INDEXED -> "Owner cannot force an independently verified archive entry"
        ownerProbe && step == Phase.PREPARED -> "Owner does not expose validated prepared body identity"
        output.remote -> "Receiver owns playback"
        output.protected -> "Protected output"
        output.live -> "Live window"
        else -> null
    }

    fun record(step: Phase, state: String, detail: String) {
        rows[step] = state to detail.take(512)
    }

    val missing get() = Phase.entries.filter { rows[it]?.first !in setOf("OBSERVED", "OFFER_ONLY") }
    val coverage get() = when {
        missing.isNotEmpty() -> "INCOMPLETE"
        rows.values.any { it.first == "OFFER_ONLY" } -> "DISCOVERY_ONLY_GRID"
        else -> "COMPLETE"
    }
    private val intents = linkedSetOf<Long>()
    private val cold = mutableMapOf<String,Pair<Int,Int>>()
    fun evidence(controller:String, trial:CameraTrial?) {
        if (trial != null) {
            cold[controller] = trial.coldCounts(controller)
            intents.addAll(trial.intents)
        }
    }
    fun checkpoint(state:String, sampleWarnings:Long=0, interruptions:Long=0) =
        "A7_SUITE " + manifest(state,sampleWarnings,interruptions)

    fun manifest(state:String, sampleWarnings:Long, interruptions:Long) = JSONObject()
        .put("intents",JSONArray(intents.toList()))
        .put("surface", if (tv) "TV" else "MOBILE").put("coverage",coverage)
        .put("coldByController",JSONObject().apply {
            for (controller in listOf("PICKER","DIRECTOR")) {
                val (total,fast)=cold[controller] ?: (0 to 0)
                put(controller,JSONObject().put("verified",total).put("under700",fast)
                    .put("verdict",when {
                        total==0 -> "NO_EVIDENCE"
                        fast<total || interruptions>0 || sampleWarnings>0 -> "MISSED"
                        state!="FINISHED" || missing.isNotEmpty() -> "INCOMPLETE"
                        else -> "OBSERVED_UNDER_700"
                    }))
            }
        })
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
