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
                   val firstByte: Double? = null, val supply: String = "UNKNOWN", val dispatch: Double? = null,
                   val prerequisiteEvidence: Prerequisites = Prerequisites.UNVERIFIED,
                   val qualification: String = "UNCONFIRMED")
    enum class Prerequisites {
        CACHE_BEFORE_CHOICE, CACHE_AFTER_CHOICE, CACHE_TIME_UNKNOWN, JOINED, READ_REQUIRED, UNVERIFIED
    }

    // Route probes use the real picker but are comparison arms, never C.
    var ownerProbe: CameraSuite.Phase? = null
        private set
    fun markOwnerProbe(phase: CameraSuite.Phase) {
        require(phase in setOf(CameraSuite.Phase.COLD, CameraSuite.Phase.METADATA, CameraSuite.Phase.ORDINARY))
        check(rows.isEmpty() && mode == Mode.OBSERVE && ownerProbe == null)
        ownerProbe = phase
    }
    private val localOutput get() = !owner.remote && owner.route in setOf(CameraOutput.Route.PHONE, CameraOutput.Route.TV)
    val qualifiedCount get() = rows.count { it.qualified }
    fun coldCounts(controller:String):Pair<Int,Int> {
        val verified = rows.filter { it.controller==controller && it.qualified && it.cold && it.category=="FRESH_NETWORK" && it.steady && it.elapsed!=null }
        return verified.size to verified.count { requireNotNull(it.elapsed)<700 }
    }
    fun complete(controller:String) = rows.any { it.controller==controller } &&
        rows.none { it.controller==controller && !it.qualified }
    fun hasAttempts(controller: String) = rows.any { it.controller == controller }
    val intents get() = rows.map { it.id }.filter { it > 0 }
    private val rows = ArrayList<Row>()
    private val counts = mutableMapOf<Long,Int>()
    private val laneReceipts=mutableMapOf<Long,List<Double?>>()

    // In the same order as addedSources. A partial pair is useful evidence
    // but never substitutes for the simultaneous atlas motion measurement.
    internal fun laneMotion(report:JSONObject):List<Double?> {
        if (!localOutput || report.optJSONObject("a7")?.optBoolean("senderOnly")==true) return emptyList()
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
        if (!localOutput) return "${selected.size} attempts · $receiverCount receiver layouts · motion unverified"
        val timed=selected.filter { it.qualified }.mapNotNull { it.elapsed }.sorted()
        val observed = selected.count { it.elapsed != null }
        val partial = if (observed > timed.size) " · $observed moving" else ""
        val fresh=selected.filter { it.qualified && it.category == "FRESH_NETWORK" && it.cold && it.history=="UNSEEN_IN_EPOCH" }
        val worst=timed.lastOrNull()?.let { " · worst ${kotlin.math.ceil(it).toLong()} ms" }.orEmpty()
        return "${timed.size}/${selected.size} verified · ${timed.count { it < 700 }} under 700 ms$worst$partial" +
            if (controller != null) " · ${fresh.count { (it.elapsed ?: 700.0) < 700 }}/${fresh.size} cold under 700 ms" else ""
    }
    fun failed(driver: String, reason: String, prepMs: Long, id: Long = -1, controller: String = "PICKER") {
        if (!full && (id < 0 || rows.none { it.id == id }))
            rows.add(Row(id,driver,controller,"UNVERIFIED",reason,null,prepMs,false,null,false))
    }

    fun record(report: JSONObject, driver: String, prepMs: Long, steady: Boolean, early: Boolean?) {
        val timing = report.optJSONObject("switchTiming")
        val controller = report.optJSONObject("a6")?.optString("controller") ?: "OTHER"
        val id = report.optLong("id",-1)
        val evidence = report.optJSONObject("a7") ?: return failed(driver, "UNCONFIRMED", prepMs, id, controller)
        val pending = rows.indexOfFirst {
            id >= 0 && it.id == id && (it.status == "INTERRUPTED" || it.status == "UNCONFIRMED")
        }
        if (full && pending < 0) return
        if (id >= 0) report.optJSONArray("requestedSources")?.length()?.takeIf { it in 1..10 }?.let { counts[id]=it }
        if (id >= 0) laneMotion(report).takeIf { it.isNotEmpty() }?.let { laneReceipts[id] = it }
        val clockLead = when (controller) {
            "DIRECTOR" -> report.optJSONObject("a6")?.optDouble("detectionToTraceMs")
            "PICKER" -> timing?.optJSONObject("pickerActivation")?.optDouble("choiceToApplyMs")
            else -> null
        }
        val elapsed = evidence.optDouble("choiceToMotionMs").takeIf { it.isFinite() && it >= 0 }
            ?: ReplayAdditions.elapsedFromChoice(evidence.optDouble("confirmedMs"), clockLead)
        val category = evidence.optString("category","UNVERIFIED")
        val history = evidence.optString("bodyHistory","UNKNOWN")
        val firstUse = history == "UNSEEN_IN_EPOCH"
        val incoming = incomingReads(timing)
        // A fresh network transfer subsequently consumed via a joined or
        // cached body is useful, but belongs outside the strict cold cohort.
        val cold = category == "FRESH_NETWORK" && firstUse && prepMs == 0L &&
            evidence.optBoolean("coldCamera") && evidence.optString("missingAtApply") == "MASTER" &&
            incoming.isNotEmpty() && incoming.none { it.has("source") } &&
            A7PhoneEvidence.coldCamera(report)
        val prerequisites = prerequisiteEvidence(timing, incoming, clockLead, controller)
        val reason = when {
            !localOutput || evidence.optBoolean("senderOnly") -> "RECEIVER_UNVERIFIED"
            (timing?.optInt("dropped", 0) ?: 0) != 0 -> "TRACE_INCOMPLETE"
            elapsed == null -> "NO_MOTION_CLOCK"
            !steady || !evidence.optBoolean("continuityObserved") -> "CONTINUITY_UNVERIFIED"
            mode == Mode.PREPARED && (category != "PREPARED" || !exactCacheHit(incoming)) -> "PREPARED_BODY_UNVERIFIED"
            mode == Mode.METADATA && (!firstUse || category != "FRESH_NETWORK" ||
                prerequisites != Prerequisites.CACHE_BEFORE_CHOICE || incoming.none {
                    it.optString("role") == "VIDEO" && it.optBoolean("completed") &&
                        it.optLong("requestId",-1) > 0 && it.optLong("bytes",0) > 0
                }) -> "METADATA_ONLY_UNVERIFIED"
            mode == Mode.COLD && (category != "FRESH_NETWORK" || !cold) -> "COLD_UNVERIFIED"
            mode in setOf(Mode.INDEXED, Mode.PRODUCTION) && category != "FRESH_NETWORK" -> "NETWORK_BODY_UNVERIFIED"
            else -> "VERIFIED"
        }
        val row = Row(id,driver,controller,category,report.optString("outcome"),
            elapsed,prepMs,steady,early,reason == "VERIFIED",cold,history,
            evidence.optDouble("choiceToFirstByteMs").takeIf { it.isFinite() && it >= 0 },
            evidence.optString("missingAtApply","UNKNOWN"),
            evidence.optDouble("choiceToReadMs").takeIf { it.isFinite() && it >= 0 },prerequisites,reason)
        if (pending < 0) rows.add(row) else rows[pending] = row
    }

    private fun incomingReads(timing: JSONObject?): List<JSONObject> {
        val intent = timing?.optJSONObject("atIntent") ?: return emptyList()
        val lane = intent.singleIncomingLane()
        val reads = timing.optJSONArray("reads") ?: return emptyList()
        if (lane <= 0 || intent.optInt("incomingCount",-1) != 1 || timing.optInt("dropped",0) != 0)
            return emptyList()
        return (0 until reads.length()).mapNotNull { reads.optJSONObject(it) }
            .filter { it.optInt("lane",-1) == lane }
    }

    // Actual resolved master, variant and map reads identify the inputs used
    // by this edit. An activation prediction may name a different rendition
    // or parent. A completed read of a newly cached or joined object does not
    // prove that its bytes were ready when the user made the choice.
    private fun prerequisiteEvidence(timing: JSONObject?, incoming: List<JSONObject>, choiceDelay: Double?,
                                     controller: String): Prerequisites {
        val roles = setOf("MASTER","VIDEO_PLAYLIST","INIT")
        val metadata = incoming.filter { it.optString("role") in roles }
        if (metadata.any { it.optString("source") == "JOINED" })
            return Prerequisites.JOINED
        if (metadata.any { it.optString("source") != "CACHE" || !it.optBoolean("completed") })
            return Prerequisites.READ_REQUIRED
        if (metadata.map { it.optString("role") }.toSet() != roles) return Prerequisites.UNVERIFIED
        val delay = choiceDelay ?: return Prerequisites.CACHE_TIME_UNKNOWN
        val applyToTrace = when (controller) {
            "PICKER" -> timing?.optJSONObject("pickerActivation")?.optDouble("applyToTraceMs") ?: Double.NaN
            "DIRECTOR" -> 0.0
            else -> Double.NaN
        }
        val lead = ReplayAdditions.elapsedFromChoice(delay,applyToTrace) ?: return Prerequisites.CACHE_TIME_UNKNOWN
        val times = metadata.map { it.optDouble("storedFromTraceMs") }
        if (times.any { !it.isFinite() }) return Prerequisites.CACHE_TIME_UNKNOWN
        return if (times.all { it <= -lead }) Prerequisites.CACHE_BEFORE_CHOICE else Prerequisites.CACHE_AFTER_CHOICE
    }

    private fun exactCacheHit(incoming: List<JSONObject>): Boolean {
        val video = incoming.filter { it.optString("role") == "VIDEO" }
        return video.isNotEmpty() && video.all {
            it.optString("source") == "CACHE" && it.optBoolean("completed") && it.optLong("bytes",0) > 0
        }
    }

    fun freeze() = CameraTrial(mode,owner,startedNs).also { it.ownerProbe=ownerProbe; it.rows.addAll(rows); it.counts.putAll(counts); it.laneReceipts.putAll(laneReceipts); it.lastReceiver=lastReceiver; it.receiverCount=receiverCount }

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
            val qualification = if (row.qualified) "" else " · ${row.qualification.lowercase().replace('_',' ')}"
            val first=row.firstByte?.let { " · first byte ${kotlin.math.ceil(it).toInt()} ms" }.orEmpty()
            val read=row.dispatch?.let { " · read ${kotlin.math.ceil(it).toInt()} ms" }.orEmpty()
            "\nLast · ${row.controller} · ${row.category} · ${row.history}$read$first$qualification"
        }.orEmpty()
        return "${mode.name} · $scope$cohorts$receiver$stages"
    }

    /** Every checkpoint is self-contained so a rotated export still has all picks. */
    fun checkpoint(): String = "A7_EXPERIMENT " + JSONObject()
        .put("ownerProbe",ownerProbe?.name).put("mode",mode.name).put("run",startedNs).put("route",owner.route.name).put("remote",owner.remote)
        .put("secure",owner.protected).put("live",owner.live).put("summary",summary())
        .put("receiverLayouts",receiverCount).put("lastReceiverMs",lastReceiver ?: JSONObject.NULL)
        .put("picks",JSONArray().apply {
            for (r in rows) put(JSONObject().put("id",r.id).put("intent",r.id.takeIf { it > 0 }).put("driver",r.driver).put("controller",r.controller)
                .put("feedCount",counts[r.id] ?: JSONObject.NULL)
                .put("laneConfirmationMs",laneReceipts[r.id]?.let { lanes ->
                    JSONArray().apply { lanes.forEach { value -> put(value ?: JSONObject.NULL) } }
                } ?: JSONObject.NULL)
                .put("category",r.category).put("outcome",r.status).put("prepMs",r.prepMs)
                .put("withPreparationMs",r.elapsed?.takeIf { mode != Mode.OBSERVE || r.cold }?.plus(r.prepMs) ?: JSONObject.NULL)
                .put("motionMs",r.elapsed ?: JSONObject.NULL)
                .put("motionClock",when (r.controller) {
                    "PICKER" -> "CHOICE_TO_CONFIRMED_MOTION"
                    "DIRECTOR" -> "DETECTION_TO_CONFIRMED_MOTION"
                    else -> "UNAVAILABLE"
                })
                .put("qualification",r.qualification).put("prerequisites",r.prerequisiteEvidence.name)
                .put("steady",r.steady)
                .put("history",r.history).put("missing",r.supply).put("firstByteMs",r.firstByte ?: JSONObject.NULL)
                .put("readMs",r.dispatch ?: JSONObject.NULL)
                .put("coldCamera",r.cold).put("earlier",r.early ?: JSONObject.NULL).put("verified",r.qualified))
        })
}
