package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Evidence is scoped to a single output. The requested test never determines
 * the observed category. A compressed hit must reach the incoming lane. */
internal class CameraTrial(val mode: Mode, val owner: CameraOutput, private val startedNs: Long) {
    enum class Mode { INDEXED, PRODUCTION, PREPARED, METADATA, OBSERVE, COLD }
    data class Row(val id: Long, val driver: String, val controller: String, val category: String,
                   val status: String, val elapsed: Double?, val prepMs: Long, val steady: Boolean,
                   val early: Boolean?, val qualified: Boolean, val cold: Boolean = false, val history:String="UNKNOWN",
                   val firstByte:Double?=null,val supply:String="UNKNOWN",val dispatch:Double?=null)
    private val rows = ArrayList<Row>()
    private val laneReceipts=mutableMapOf<Long,List<Double?>>()

    // In the same order as addedSources. A partial pair is useful evidence
    // but never substitutes for the simultaneous atlas motion measurement.
    internal fun laneMotion(report:JSONObject):List<Double?> {
        if (owner.remote || owner.route !in setOf(CameraOutput.Route.PHONE,CameraOutput.Route.TV) ||
            report.optJSONObject("a7")?.optBoolean("senderOnly")==true) return emptyList()
        val added=report.optJSONArray("addedSources") ?: return emptyList()
        if (added.length() !in 1..9) return emptyList()
        val ctl=report.optJSONObject("a6") ?: return emptyList()
        val picker=report.optJSONObject("switchTiming")?.optJSONObject("pickerActivation")
        val delay=when (ctl.optString("controller")) {
            "DIRECTOR" -> ctl.optDouble("detectionToTraceMs")
            "PICKER" -> {
                val choice=picker?.optDouble("choiceToApplyMs") ?: return emptyList()
                val apply=picker.optDouble("applyToTraceMs")
                if (choice<0 || apply<0) return emptyList()
                choice+apply
            }
            else -> return emptyList()
        }
        if (!delay.isFinite() || delay<0) return emptyList()
        val windows=report.optJSONObject("firstMovingFrameByFeed")
        return List(added.length()) { index ->
            val row=windows?.optJSONObject(added.optString(index))
            val first=row?.optDouble("tapToEglMs") ?: return@List null
            val confirmed=row.optDouble("confirmationMs")
            if (first>=0 && confirmed>=first && (delay+confirmed).isFinite()) delay+confirmed else null
        }
    }
    private var receiverCount=0
    private var lastReceiver:Long?=null
    // An acknowledgement of moving layout is useful but cannot prove which
    // bytes were downloaded or the number of decoders running at the receiver.
    fun receiverMotion(ms:Long) {
        if (ms !in 0L..15000L) return
        receiverCount++
        lastReceiver=ms
    }
    val count get() = rows.size
    val full get() = count >= 30
    fun coverage(controller:String? = null):String {
        val selected=rows.filter { controller == null || it.controller == controller }
        if (selected.isEmpty()) return if (controller == "DIRECTOR") "No Director add observed" else "No verified sample"
        if (owner.remote || owner.route !in setOf(CameraOutput.Route.PHONE, CameraOutput.Route.TV))
            return "${selected.size} attempts · $receiverCount receiver layouts · motion unverified"
        val timed=selected.filter { it.qualified }.mapNotNull { it.elapsed }.sorted()
        val fresh=selected.filter { it.qualified && it.category == "FRESH_NETWORK" && it.cold && it.history=="UNSEEN_IN_EPOCH" }
        val worst=timed.lastOrNull()?.let { " · worst ${kotlin.math.ceil(it).toLong()} ms" }.orEmpty()
        return "${timed.size}/${selected.size} verified · ${timed.count { it < 700 }} under 700 ms$worst" +
            if (controller != null) " · ${fresh.count { (it.elapsed ?: 700.0) < 700 }}/${fresh.size} cold under 700 ms" else ""
    }
    fun failed(driver: String, reason: String, prepMs: Long) {
        if (!full) rows.add(Row(-1,driver,"PICKER","UNVERIFIED",reason,null,prepMs,false,null,false))
    }
    fun record(report: JSONObject, driver: String, prepMs: Long, steady: Boolean, early: Boolean?) {
        if (full) return
        val timing = report.optJSONObject("switchTiming")
        val evidence = report.optJSONObject("a7") ?: return
        val controller = report.optJSONObject("a6")?.optString("controller") ?: "OTHER"
        val id=report.optLong("id",-1)
        if (id>=0) laneMotion(report).takeIf { it.isNotEmpty() }?.let { laneReceipts[id]=it }
        val elapsed = evidence.optDouble("confirmedMs").takeIf { it.isFinite() && it >= 0 }?.let { confirmed ->
            if (controller == "DIRECTOR") ReplayAdditions.elapsedFromChoice(
                confirmed,report.optJSONObject("a6")?.optDouble("detectionToTraceMs"))
            else ReplayAdditions.elapsedFromChoice(
                confirmed, timing?.optJSONObject("pickerActivation")?.optDouble("choiceToApplyMs"))
        }
        val category = evidence.optString("category","UNVERIFIED")
        val history=evidence.optString("bodyHistory","UNKNOWN")
        val firstUse = !evidence.has("bodyHistory") || history=="UNSEEN_IN_EPOCH"
        val verified = when (mode) {
            Mode.PREPARED -> category == "PREPARED" && exactCacheHit(timing)
            Mode.METADATA -> firstUse && category == "FRESH_NETWORK" && evidence.optString("missingAtApply")=="VIDEO"
            Mode.COLD -> firstUse && category == "FRESH_NETWORK" && evidence.optBoolean("coldCamera") && prepMs == 0L
            Mode.OBSERVE -> true
            else -> category == "FRESH_NETWORK"
        }
        val pass = verified && elapsed!=null && steady && evidence.optBoolean("continuityObserved") &&
            !evidence.optBoolean("senderOnly") && !owner.remote && owner.route in setOf(CameraOutput.Route.PHONE, CameraOutput.Route.TV)
        rows.add(Row(report.optLong("id",-1),driver,controller,category,report.optString("outcome"),
            elapsed,prepMs,steady,early,pass,evidence.optBoolean("coldCamera") && firstUse,history,
            evidence.optDouble("choiceToFirstByteMs").takeIf { it.isFinite() && it>=0 },
            evidence.optString("missingAtApply","UNKNOWN"),
            evidence.optDouble("choiceToReadMs").takeIf { it.isFinite() && it>=0 }))
    }

    private fun exactCacheHit(timing: JSONObject?): Boolean {
        val lane = timing?.optJSONObject("atIntent")?.optInt("visibleCount",-1) ?: return false
        val reads = timing.optJSONArray("reads") ?: return false
        val incoming = (0 until reads.length()).mapNotNull { reads.optJSONObject(it) }
            .filter { it.optString("role")=="VIDEO" && it.optInt("lane",-1)==lane }
        return lane>0 && incoming.isNotEmpty() && incoming.all {
            it.optString("source")=="CACHE" && it.optBoolean("completed") && it.optLong("bytes",0)>0
        }
    }
    fun freeze() = CameraTrial(mode,owner,startedNs).also { it.rows.addAll(rows); it.laneReceipts.putAll(laneReceipts); it.lastReceiver=lastReceiver; it.receiverCount=receiverCount }

    fun summary(): String {
        val times = rows.filter { it.qualified }.mapNotNull { it.elapsed }.sorted()
        val pct = if (times.isEmpty()) "" else {
            val p95 = times[(times.size*95+99)/100-1]
            val median = (times[(times.size-1)/2]+times[times.size/2])/2.0
            val total = rows.filter { it.qualified }.map { requireNotNull(it.elapsed)+it.prepMs }.sorted()
            val total95 = total[(total.size*95+99)/100-1]
            " · median ${kotlin.math.round(median).toLong()} ms · p95 ${kotlin.math.ceil(p95).toLong()} ms" +
                if (mode == Mode.PREPARED || mode == Mode.METADATA)
                    " · p95 with prep ${kotlin.math.ceil(total95).toLong()} ms" else ""
        }
        val scope = if (owner.remote || owner.route in setOf(CameraOutput.Route.GRANDVISOR,CameraOutput.Route.GOOGLE))
            (if (receiverCount>0) "Sender only · receiver camera identity unverified"
             else "Sender only · receiver timing unavailable") else "${times.size}/$count verified · ${times.count{it<700}} under 700 ms · ${times.count{it<1000}} under 1 s$pct"
        // Keep ordinary observation timing intact, but separate a truly
        // cold chain from a fresh segment whose manifest was already here.
        val cohorts = if (mode == Mode.OBSERVE && !owner.remote &&
            owner.route in setOf(CameraOutput.Route.PHONE,CameraOutput.Route.TV)) {
            listOf("PICKER" to "Manual", "DIRECTOR" to "Director").joinToString("") { (key, title) ->
                val cold = rows.filter { it.controller == key && it.cold && it.category == "FRESH_NETWORK" &&
                    it.prepMs == 0L }
                val verified = cold.filter { it.qualified }.mapNotNull { it.elapsed }
                "\n$title cold · ${verified.size}/${cold.size} verified · ${verified.count { it < 700 }} under 700 ms" +
                    " · ${verified.count { it < 1000 }} under 1 s"
            }
        } else ""
        val receiver=lastReceiver?.let { "\nReceiver · $receiverCount moving layouts · last ${it} ms from send" }.orEmpty()
        val stages=rows.lastOrNull()?.let { row ->
            val first=row.firstByte?.let { " · first byte ${kotlin.math.ceil(it).toInt()} ms" }.orEmpty()
            val read=row.dispatch?.let { " · read ${kotlin.math.ceil(it).toInt()} ms" }.orEmpty()
            "\nLast · ${row.controller} · ${row.category} · ${row.history}$read$first"
        }.orEmpty()
        return "${mode.name} · $scope$cohorts$receiver$stages"
    }

    /** Every checkpoint is self-contained so a rotated export still has all picks. */
    fun checkpoint(): String = "A7_EXPERIMENT " + JSONObject()
        .put("mode",mode.name).put("run",startedNs).put("route",owner.route.name).put("remote",owner.remote)
        .put("secure",owner.protected).put("live",owner.live).put("summary",summary())
        .put("receiverLayouts",receiverCount).put("lastReceiverMs",lastReceiver ?: JSONObject.NULL)
        .put("picks",JSONArray().apply {
            for (r in rows) put(JSONObject().put("id",r.id).put("driver",r.driver).put("controller",r.controller)
                .put("laneConfirmationMs",laneReceipts[r.id]?.let { lanes ->
                    JSONArray().apply { lanes.forEach { value -> put(value ?: JSONObject.NULL) } }
                } ?: JSONObject.NULL)
                .put("category",r.category).put("outcome",r.status).put("prepMs",r.prepMs)
                .put("withPreparationMs",r.elapsed?.plus(r.prepMs) ?: JSONObject.NULL)
                .put("motionMs",r.elapsed ?: JSONObject.NULL).put("steady",r.steady)
                .put("history",r.history).put("missing",r.supply).put("firstByteMs",r.firstByte ?: JSONObject.NULL)
                .put("readMs",r.dispatch ?: JSONObject.NULL)
                .put("coldCamera",r.cold).put("earlier",r.early ?: JSONObject.NULL).put("verified",r.qualified))
        })
}
