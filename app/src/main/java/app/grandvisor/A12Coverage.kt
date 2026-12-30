package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Aggregate one bounded checkpoint at a time. Independent sessions are counted
 * by physical session token, never by round, checkpoint or number of exports. */
internal class A12Coverage(private val current: JSONObject) {
    private data class Key(
        val cell: String, val owner: String, val device: String, val candidate: String,
        val qualification: Boolean, val experiment: String, val arm: String, val operation: String,
        val controller: String, val readiness: String, val origin: String, val feeds: Int, val phaseCount: Int
    )
    private class Counts {
        var initiated = 0
        var confirmed = 0
        var failures = 0
        var gaps = 0
        var running = false
        val runIds = hashSetOf<String>()
        val sessions = hashSetOf<String>()
        val phases = hashSetOf<Int>()
        var worstNs = 0L
    }
    private val strata = linkedMapOf<Key, Counts>()
    private val runs = hashSetOf<String>()
    private val intents = hashSetOf<Pair<String,Long>>()
    private var firstFailure: String? = null
    private var worst: String? = null
    private var worstNs = -1L
    private val unrestored = hashSetOf<String>()
    var duplicateCallbacks = 0
        private set

    private fun cell(run: JSONObject) = listOf(run.optString("surface"),run.optString("route"),
        if (run.optBoolean("secure")) "protected" else "clear", if (run.optBoolean("live")) "live" else "replay")
        .joinToString(" ")

    fun include(run: JSONObject): Boolean {
        if (current.opt("build") != run.opt("build") || !runs.add(run.optString("id")+"-"+run.optInt("part"))) return false
        val route = cell(run)
        val runId = run.optString("id")
        if (run.optBoolean("restored")) unrestored.remove(runId) else unrestored.add(runId)
        fun key(row: JSONObject): Key {
            val op = row.optString("operation")
            val exp = row.optString("experiment")
            val readiness = row.optJSONObject("report")?.optJSONObject("a7")?.optString("category","UNKNOWN") ?: "UNKNOWN"
            return Key(route,run.optString("ownerMode"),run.optString("device"),
                row.optString("candidate",run.optString("candidate")),run.optBoolean("qualification"),exp,
                row.optString("arm"),op,row.optString("controller",if (op.startsWith("DIRECTOR")) "DIRECTOR" else "PICKER"),
                readiness,row.optString("origin","UNKNOWN"),row.optInt("feedCount"),if (exp=="E6") run.optInt("frames") else 0)
        }
        val attempted = hashSetOf<Int>()
        val previous = run.optJSONObject("done")
        previous?.keys()?.forEach { it.toIntOrNull()?.let(attempted::add) }
        val rows = run.optJSONArray("attempts") ?: JSONArray()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            attempted.add(row.optInt("index",-1))
            val k = key(row)
            val count = strata.getOrPut(k) { Counts() }
            val state = row.optString("state")
            val label = "${k.cell} · ${k.experiment} ${k.operation} · ${k.candidate} · ${runId.take(8)} #${row.optInt("ordinal",i)}"
            if (state=="FAIL" || row.optBoolean("missed")) {
                count.failures++
                if (firstFailure == null) firstFailure = label+" · "+row.optString("reason","DEADLINE")
            }
            if (state=="RUNNING") count.running = true
            if (state!="OBSERVED") count.gaps++
            count.runIds.add(runId)
            if (!row.optBoolean("initiated")) continue
            val session = row.optString("session",run.optString("session"))
            val intent = row.optLong("intent",-1)
            if (session.isNotEmpty() && intent > 0 && !intents.add(session to intent)) {
                duplicateCallbacks++
                continue
            }
            count.initiated++
            if (session.isNotEmpty()) count.sessions.add(session)
            if (row.has("elapsedNs")) {
                count.confirmed++
                count.worstNs = maxOf(count.worstNs,row.optLong("elapsedNs"))
                if (count.worstNs > worstNs) {
                    worstNs = count.worstNs
                    worst = "$label · $worstNs ns"
                }
            }
            val phase = row.optInt("actualPhase",-1)
            if (phase in 0 until k.phaseCount) count.phases.add(phase)
        }
        if (run.optString("state")=="RUNNING") return true
        val plan = run.optJSONArray("plan") ?: JSONArray()
        for (i in 0 until plan.length()) if (i !in attempted)
            strata.getOrPut(key(plan.getJSONObject(i))) { Counts() }
        return true
    }

    fun matrix(): JSONObject {
        val grid = JSONObject()
        val groups = strata.entries.groupBy { it.key.cell to it.key.experiment }
        for (surface in listOf("MOBILE","TV")) for (route in listOf(if (surface=="TV") "TV" else "PHONE","GRANDVISOR","GOOGLE"))
            for (protection in listOf("protected","clear")) for (mode in listOf("live","replay")) {
                val name = "$surface $route $protection $mode"
                val columns = JSONObject()
                for (i in 1..6) {
                    val samples = groups[name to "E$i"].orEmpty()
                    // Even a full sample count cannot replace physical owner,
                    // security and restoration evidence.
                    columns.put("E$i",when {
                        samples.any { it.value.failures > 0 } -> "Fail"
                        samples.any { it.value.running } -> "Running"
                        else -> "Open"
                    })
                }
                grid.put(name,columns)
            }
        return grid
    }

    fun detail() = JSONArray(strata.map { (k,v) ->
        JSONObject().put("cell",k.cell).put("ownerMode",k.owner).put("device",k.device)
            .put("candidate",k.candidate).put("qualification",k.qualification).put("experiment",k.experiment)
            .put("arm",k.arm).put("operation",k.operation).put("feedCount",k.feeds)
            .put("controller",k.controller).put("readiness",k.readiness).put("origin",k.origin)
            .put("initiated",v.initiated).put("confirmed",v.confirmed).put("failed",v.failures)
            .put("gaps",v.gaps).put("sessions",v.sessions.size).put("unrestored",v.runIds.any { it in unrestored })
            .put("remainingAttempts",(100-v.initiated).coerceAtLeast(0))
            .put("remainingSessions",(3-v.sessions.size).coerceAtLeast(0)).put("phaseCount",k.phaseCount)
            .put("realisedPhases",JSONArray(v.phases.sorted())).put("worstNs",v.worstNs.takeIf { it>0 })
    })

    fun progress(): String = buildString {
        appendLine("Same build · ${runs.size} checkpoints · $duplicateCallbacks duplicate callbacks")
        firstFailure?.let { appendLine("First recorded failure · $it") }
        worst?.let { appendLine("Worst observed · $it") }
        appendLine("Restoration unverified · ${unrestored.size} runs")
        val groups = strata.filterKeys { it.cell == cell(current) && it.owner == current.optString("ownerMode") &&
            (current.optString("candidate")=="BASELINE" || it.candidate == current.optString("candidate")) &&
            it.device == current.optString("device") &&
            it.qualification == current.optBoolean("qualification") }
        for ((experiment, entries) in groups.entries.groupBy { it.key.experiment+" · "+it.key.candidate+" · "+it.key.origin }.toSortedMap()) {
            val counts = entries.map { it.value }
            val started = counts.sumOf { it.initiated }
            val failed = counts.sumOf { it.failures }
            val remaining = counts.sumOf { (100-it.initiated).coerceAtLeast(0) }
            val floor = counts.minOf { it.sessions.size }
            val workload = if (current.optBoolean("qualification"))
                " · $remaining attempts left · minimum $floor/3 sessions per stratum" else " · quick check"
            val confirmed = counts.sumOf { it.confirmed }
            val worstMs = counts.maxOf { it.worstNs } / 1_000_000.0
            val pending = entries.filter { it.key.phaseCount > 0 }.sumOf { it.key.phaseCount-it.value.phases.size }
            val phase = if (pending>0) " · $pending missing phase samples" else ""
            val timing = if (confirmed>0) " · worst $worstMs ms" else ""
            appendLine("$experiment · ${entries.size} strata · $started initiated · $confirmed timed · $failed failed$timing$phase$workload")
        }
    }
}
