package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Aggregate one bounded checkpoint at a time. Independent sessions are counted
 * by physical session token, never by round, checkpoint or number of exports. */
internal class A12Coverage(private val current: JSONObject) {
    private data class Key(
        val cell: String, val owner: String, val receiverOwned: Boolean?, val device: String, val candidate: String,
        val qualification: Boolean, val experiment: String, val arm: String, val operation: String,
        val controller: String, val readiness: String, val signal: String, val origin: String, val feeds: Int, val phaseCount: Int
    )
    private class Counts {
        val resources = A12Resources()
        var initiated = 0
        var confirmed = 0
        var submissions = 0
        var receiverBounds = 0
        var incompleteFeeds = 0
        var programmeObserved = 0
        var continuityFailures = 0
        var setupContinuityFailures = 0
        var failures = 0
        var gaps = 0
        var running = false
        val runIds = hashSetOf<RunKey>()
        val sessions = hashSetOf<String>()
        val phases = hashSetOf<Int>()
        var worstNs = 0L

        // Programme sink and decoder observations survive a TextureView swap.
        // They say nothing about when those pixels reached the display. A Cast
        // sender's own decoder and sink cannot stand in for the receiving owner.
        fun capture(row: JSONObject, local: Boolean): Boolean {
            val broken = row.optString("continuity") == "Fail"
            if (broken) continuityFailures++
            val report = row.optJSONObject("report") ?: return false
            val id = row.optLong("intent",-1)
            if (id <= 0 || report.optLong("intent",-1) != id || row.optString("evidence")=="INTENT_MISMATCH")
                return false
            val start = row.optLong("intentNs",-1)
            val a7 = report.optJSONObject("a7") ?: return false
            if (a7.optLong("intent",-1) != id) return false
            if (!local || report.has("receiver")) {
                val bound = A12Report.receiverBound(report.optJSONObject("receiver"),id,start)
                if (!local && bound != null && row.optLong("upperBoundNs",-1) == bound)
                    receiverBounds++
                return false
            }
            if (a7.opt("senderOnly") != false) return false
            if (!broken && a7.opt("continuityObserved") == true) programmeObserved++
            val end = report.optLong("confirmedMovingNs",-1)
            if (start <= 0 || end <= start) return false
            val display = report.optString("frameEvidenceScope")=="EGL_COMPOSITOR_TIMESTAMP" &&
                (row.optLong("elapsedNs",-1)==end-start || row.optString("evidence")=="INCOMPLETE_FEEDS")
            val submission = report.optString("frameEvidenceScope")=="TEXTURE_VIEW_SWAP_SUBMISSION" &&
                row.optLong("submissionNs",-1)==end-start
            if (!display && !submission) return false
            if (submission) submissions++
            if (!completeA12Feeds(report,row.optInt("feedCount"),row.optLong("intentNs",-1))) {
                incompleteFeeds++
                return false
            }
            return display && row.optLong("elapsedNs",-1)==end-start && row.optString("evidence")!="INCOMPLETE_FEEDS"
        }
    }
    private val strata = linkedMapOf<Key, Counts>()
    private data class Owner(val cell: String, val mode: String, val receiverOwned: Boolean?, val device: String)
    private data class RunKey(val owner: Owner, val session: String, val id: String)
    private val runs = hashSetOf<Pair<RunKey,Int>>()
    private val latestPart = hashMapOf<RunKey,Int>()
    private enum class Receipt { OBSERVED, GAP, FAILED }
    private data class Seen(val counts: Counts, var receipt: Receipt, var broken: Boolean, val observed: Boolean)
    private val intents = hashMapOf<Triple<Owner,String,Long>,Seen>()
    private var firstFailure: String? = null
    private var worst: String? = null
    private var worstNs = -1L
    private val unrestored = hashSetOf<RunKey>()
    var duplicateCallbacks = 0
        private set

    private fun cell(run: JSONObject) = listOf(run.optString("surface"),run.optString("route"),
        if (run.optBoolean("secure")) "protected" else "clear", if (run.optBoolean("live")) "live" else "replay")
        .joinToString(" ")

    fun include(run: JSONObject): Boolean {
        if (!current.sameA12Build(run)) return false
        val route = cell(run)
        val routeName = run.optString("route")
        val surface = run.optString("surface")
        val mode = run.optString("ownerMode")
        val declaredRemote = run.opt("remote")
        val local = routeName in setOf("PHONE","TV")
        val cast = routeName in setOf("GRANDVISOR","GOOGLE")
        // Historical checkpoints can omit fields. An explicit contradiction
        // cannot assign an observation to any physical route cell.
        if (routeName.isNotEmpty() && !local && !cast ||
            surface.isNotEmpty() && surface !in setOf("MOBILE","TV") ||
            routeName=="PHONE" && surface=="TV" || routeName=="TV" && surface=="MOBILE" ||
            cast && mode=="LOCAL" || local && mode in setOf("BAKED","RECEIVER","COMPOSED","RELAY") ||
            run.has("secure") && run.opt("secure") !is Boolean ||
            run.has("live") && run.opt("live") !is Boolean ||
            declaredRemote!=null && declaredRemote !is Boolean ||
            declaredRemote==true && (local || mode in setOf("LOCAL","COMPOSED","RELAY")) ||
            declaredRemote==false && mode=="RECEIVER") return false
        val runId = run.optString("id")
        val outputOwner = Owner(route,mode,declaredRemote as? Boolean,run.optString("device"))
        val owner = RunKey(outputOwner,run.optString("session"),runId)
        val part = run.optInt("part")
        if (part < 0) return false
        val priorPart = latestPart[owner] ?: -1
        if (part >= priorPart) {
            latestPart[owner] = part
            if (run.opt("restored") != true) unrestored.add(owner)
            else if (part > priorPart) unrestored.remove(owner)
        }
        if (!runs.add(owner to part)) return false
        fun key(row: JSONObject): Key {
            val op = row.optString("operation")
            val exp = row.optString("experiment")
            val readiness = row.optJSONObject("report")?.optJSONObject("a7")?.optString("category","UNKNOWN") ?: "UNKNOWN"
            return Key(route,mode,outputOwner.receiverOwned,outputOwner.device,
                row.optString("candidate",run.optString("candidate")),run.optBoolean("qualification"),exp,
                row.optString("arm"),op,row.optString("controller",if (op.startsWith("DIRECTOR")) "DIRECTOR" else "PICKER"),
                readiness,when {
                    row.optBoolean("injected") -> "INJECTED"
                    op=="DIRECTOR_NATURAL" && row.opt("injected")==false -> "NATURAL"
                    op.startsWith("DIRECTOR") -> "UNVERIFIED"
                    else -> "PICKER"
                },row.optString("origin","UNKNOWN"),row.optInt("feedCount"),if (exp=="E6") run.optInt("frames") else 0)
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
            val session = row.optString("session",run.optString("session"))
            val intent = row.optLong("intent",-1)
            val identity = if (row.optBoolean("initiated") && session.isNotBlank() && intent > 0)
                Triple(outputOwner,session,intent) else null
            val failed = A12Campaign.failure(row)
            val prior = identity?.let { intents[it] }
            // A repeated callback can carry a late audio or decoder failure.
            // Revoke the original programme credit exactly once, even if the
            // callback changed its readiness classification or arrived after a miss.
            val original = prior?.counts ?: count
            if (failed!=null && prior?.receipt!=Receipt.FAILED) {
                original.failures++
                if (firstFailure == null) firstFailure = "$label · $failed"
                if (prior?.receipt==Receipt.OBSERVED) original.gaps++
                prior?.receipt = Receipt.FAILED
            }
            if (prior!=null) {
                if (!prior.broken && row.optString("continuity")=="Fail") {
                    prior.broken = true
                    if (prior.observed) original.programmeObserved--
                    original.continuityFailures++
                }
                duplicateCallbacks++
                continue
            }
            if (state=="RUNNING") count.running = true
            count.runIds.add(owner)
            if (!row.optBoolean("initiated")) {
                count.gaps++
                if (row.optString("continuity")=="Fail") count.setupContinuityFailures++
                continue
            }
            count.initiated++
            if (session.isNotBlank()) count.sessions.add(session)
            val before = count.programmeObserved
            val confirmed = count.capture(row,local)
            count.resources.add(row,confirmed)
            if (confirmed) {
                count.confirmed++
                count.worstNs = maxOf(count.worstNs,row.optLong("elapsedNs"))
                if (count.worstNs > worstNs) {
                    worstNs = count.worstNs
                    worst = "$label · $worstNs ns"
                }
            }
            val phase = row.optInt("actualPhase",-1)
            val indexed = k.experiment=="E6" && k.phaseCount in 2..512 && phase in 0 until k.phaseCount &&
                row.optBoolean("phaseIndexed") && row.optBoolean("phaseReady") &&
                row.optLong("entryUs",-1) >= 0 && row.optLong("offsetUs",-1) >= 0
            if (indexed) count.phases.add(phase)
            // A stored OBSERVED label alone cannot prove a complete display,
            // a matched control, natural detection or a realised phase.
            val gap = failed!=null || state!="OBSERVED" || !confirmed || k.arm=="MATCHED" ||
                k.signal=="INJECTED" || k.signal=="UNVERIFIED" || k.experiment=="E6" && !indexed ||
                row.optJSONObject("report")?.optJSONObject("a7")?.opt("continuityObserved")!=true ||
                row.optJSONObject("report")?.optInt("dropped")!=0
            if (gap) count.gaps++
            if (identity!=null) intents[identity]=Seen(count,
                when { failed!=null -> Receipt.FAILED; gap -> Receipt.GAP; else -> Receipt.OBSERVED },
                row.optString("continuity")=="Fail",count.programmeObserved>before)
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
        val baseline = strata[k.copy(candidate="BASELINE")]
        val comparison = if (k.candidate=="BASELINE" || baseline==null) null
            else if (listOf(v,baseline).any { sample ->
                sample.failures>0 || sample.gaps>0 || sample.running || sample.runIds.any { it in unrestored }
            }) JSONObject().put("status","INCOMPLETE")
            else v.resources.compare(baseline.resources)
        JSONObject().put("resources",v.resources.report()).put("versusBaseline",comparison).put("cell",k.cell).put("ownerMode",k.owner)
            .put("receiverOwned",k.receiverOwned).put("device",k.device)
            .put("candidate",k.candidate).put("qualification",k.qualification).put("experiment",k.experiment)
            .put("arm",k.arm).put("operation",k.operation).put("feedCount",k.feeds)
            .put("controller",k.controller).put("signal",k.signal).put("readiness",k.readiness).put("origin",k.origin)
            .put("initiated",v.initiated).put("confirmed",v.confirmed).put("failed",v.failures)
            .put("textureSubmissions",v.submissions).put("receiverBounds",v.receiverBounds)
            .put("incompleteFeedReceipts",v.incompleteFeeds).put("programmeObserved",v.programmeObserved)
            .put("continuityFailed",v.continuityFailures).put("setupContinuityFailed",v.setupContinuityFailures)
            .put("continuityUnknown",v.initiated-v.programmeObserved-v.continuityFailures)
            .put("gaps",v.gaps).put("sessions",v.sessions.size).put("unrestored",v.runIds.any { it in unrestored })
            .put("remainingAttempts",(100-v.initiated).coerceAtLeast(0))
            .put("remainingSessions",(3-v.sessions.size).coerceAtLeast(0)).put("phaseCount",k.phaseCount)
            .put("realisedPhases",JSONArray(v.phases.sorted())).put("worstNs",v.worstNs.takeIf { it>0 })
    })

    fun progress(): String = buildString {
        appendLine("Same build · source ${current.a12SourceSha()?.take(12) ?: "unverified"} · ${runs.size} checkpoints · $duplicateCallbacks duplicate callbacks")
        firstFailure?.let { appendLine("First recorded failure · $it") }
        worst?.let { appendLine("Worst observed · $it") }
        appendLine("Restoration unverified · ${unrestored.size} runs")
        val groups = strata.filterKeys { it.cell == cell(current) && it.owner == current.optString("ownerMode") &&
            it.receiverOwned == (current.opt("remote") as? Boolean) &&
            (current.optString("candidate")=="BASELINE" || it.candidate == current.optString("candidate")) &&
            it.device == current.optString("device") &&
            it.qualification == current.optBoolean("qualification") }
        val active = groups.values
        val observed = active.sumOf { it.programmeObserved }
        val broken = active.sumOf { it.continuityFailures }
        val unknown = active.sumOf { it.initiated }-observed-broken
        appendLine("Current owner · programme continuity · $observed local observations · $broken failed · $unknown unknown")
        appendLine("Continuity failures before intent · ${active.sumOf { it.setupContinuityFailures }}")
        appendLine("Presentation · ${active.sumOf { it.confirmed }} complete display pairs · " +
            "${active.sumOf { it.submissions }} TextureView submissions · ${active.sumOf { it.receiverBounds }} receiver bounds")
        appendLine("Incomplete feed receipts · ${active.sumOf { it.incompleteFeeds }}")
        for ((experiment, entries) in groups.entries.groupBy { it.key.experiment+" · "+it.key.candidate+" · "+it.key.signal+" · "+it.key.origin }.toSortedMap()) {
            val counts = entries.map { it.value }
            val started = counts.sumOf { it.initiated }
            val failed = counts.sumOf { it.failures }
            val gaps = counts.sumOf { it.gaps }
            val remaining = counts.sumOf { (100-it.initiated).coerceAtLeast(0) }
            val floor = counts.minOf { it.sessions.size }
            val workload = if (current.optBoolean("qualification"))
                " · $remaining attempts left · minimum $floor/3 sessions per stratum" else " · quick check"
            val confirmed = counts.sumOf { it.confirmed }
            val worstMs = counts.maxOf { it.worstNs } / 1_000_000.0
            val pending = entries.filter { it.key.phaseCount > 0 }.sumOf { it.key.phaseCount-it.value.phases.size }
            val phase = if (pending>0) " · $pending missing phase samples" else ""
            val timing = if (confirmed>0) " · worst $worstMs ms" else ""
            appendLine("$experiment · ${entries.size} strata · $started initiated · $confirmed timed · $failed failed · $gaps gaps$timing$phase$workload")
        }
    }
}

// A Director decision may initially publish only a subset of the
// requested pairs. Keep the actual receipt but don't credit the batch.
internal fun completeA12Feeds(report: JSONObject, expected: Int, start: Long): Boolean {
    val feeds = report.optJSONArray("feeds") ?: return false
    val end = report.optLong("confirmedMovingNs",-1)
    val epoch = report.optLong("firstMovingCodecEpoch",-1)
    val atlas = report.optLong("firstMovingAtlasGeneration",-1)
    if (start <= 0 || end <= start || expected !in 1..10 || feeds.length()!=expected ||
        epoch < 0 || atlas < 0) return false
    val sources = hashSetOf<String>()
    for (i in 0 until expected) {
        val feed = feeds.optJSONObject(i) ?: return false
        val source = feed.opt("source") as? String ?: return false
        val first = feed.optLong("firstNs",-1)
        val second = feed.optLong("secondNs",-1)
        if (source.isBlank() || source=="REDACTED" || !sources.add(source) ||
            feed.optLong("codecEpoch",-1)!=epoch || feed.optLong("atlasGeneration",-1)!=atlas ||
            first < start || second <= first || second > end) return false
    }
    return true
}
