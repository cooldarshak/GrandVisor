package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.random.Random

/** A case describes an operation, never an assertion that its media was cold. */
internal data class A12Case(val experiment: String, val arm: String, val operation: String,
                            val feedCount: Int, val phase: Int = -1, val round: Int = 0, val path: String = "BASELINE") {
    val director get() = operation.startsWith("DIRECTOR")
    fun json() = JSONObject().put("experiment", experiment).put("arm",arm).put("operation",operation)
        .put("feedCount",feedCount).put("phase",phase).put("round",round).put("candidate",path)
    companion object {
        fun from(j: JSONObject) = A12Case(j.getString("experiment"),j.getString("arm"),
            j.getString("operation"),j.getInt("feedCount"),j.getInt("phase"),j.getInt("round"),j.optString("candidate","BASELINE"))
    }
}

internal object A12Campaign {
    fun replayStartMs(live: Boolean, continuing: Boolean, durationMs: Long): Long? {
        val start = 29 * 60_000L
        return start.takeIf { !live && !continuing && (durationMs <= 0L || durationMs > start) }
    }

    internal fun <T : Any> resetTargets(scene: List<T>, programme: T, removable: (T) -> Boolean): List<T>? {
        if (scene.count { it === programme } != 1) return null
        return scene.filter { it !== programme }.takeIf { it.all(removable) }
    }


    // A scripted drag temporarily changes the live snap flag. A different
    // value during the drag still belongs to the viewer and must win.
    fun expectedSnap(saved:Boolean, operation:String?) = when (operation) {
        "FREE_OVERLAP" -> false
        "SNAP" -> true
        else -> saved
    }

    fun indexedOwnerGap(case: A12Case, route: CameraOutput.Route, receiverOwned: Boolean,
                        clearArchiveIndex: Boolean = false, nativeReplayIndex: Boolean = false,
                        nativeLiveIndex: Boolean = false): String? {
        if (case.experiment != "E6" && case.arm != "MATCHED") return null
        return when (route) {
            CameraOutput.Route.GRANDVISOR -> when {
                !receiverOwned -> "RECEIVER_OWNERSHIP_UNVERIFIED"
                (clearArchiveIndex || nativeReplayIndex || nativeLiveIndex) && case.experiment == "E6" -> null
                nativeReplayIndex && case.experiment == "E4" && case.arm == "MATCHED" -> null
                else -> "PAIRED_RECEIVER_PHASE_UNAVAILABLE"
            }
            CameraOutput.Route.GOOGLE -> if (receiverOwned) "GOOGLE_RECEIVER_PHASE_UNAVAILABLE"
                else "RECEIVER_OWNERSHIP_UNVERIFIED"
            else -> if (receiverOwned) "RECEIVER_OWNERSHIP_UNVERIFIED" else null
        }
    }

    fun receiverReplayAnchor(sample: JSONObject?): List<Long>? {
        val index = sample?.optJSONObject("index") ?: return null
        if (index.optString("scope") != "INDEXED_RECEIVER_SUBMISSION_INTERVAL") return null
        val origin = index.optLong("controllerOriginMs", -1)
        val start = index.optLong("entryUs", -1)
        val end = index.optLong("entryEndUs", -1)
        val frames = index.optLong("entryFrames", -1)
        val phase = index.optLong("phase", -1)
        if (origin !in 0L..604_800_000L || start !in 0L..604_800_000_000L || end <= start ||
            end-start > 512_000_000L || frames !in 2L..512L || phase !in 0L until frames) return null
        return listOf(origin*1000L+start, origin*1000L+end, frames, phase)
    }

    fun recordReceiverPhase(row: JSONObject, sample: JSONObject?, phase: Int, frames: Int): Boolean {
        val index = sample?.optJSONObject("index")
        val matched = index?.optString("scope") == "INDEXED_RECEIVER_SUBMISSION_INTERVAL" &&
            phase in 0 until frames && index.optInt("entryFrames") == frames && index.optInt("phase", -1) == phase
        row.put("phaseIndexed", index != null).put("phaseReady", matched)
            .put("receiverPhaseSample", sample)
        if (!matched) {
            row.remove("actualPhase")
            return false
        }
        row.put("actualPhase", phase)
        return true
    }

    fun phaseAt(positionUs:Long, entry:Triple<Long,Long,Int>?, frames:Int, settled:Boolean):Int? {
        if (!settled || entry==null || entry.third!=frames || frames !in 2..512) return null
        val (start,end)=entry
        if (start<0 || positionUs !in start until end || end-start>512_000_000L) return null
        return ((positionUs-start)*frames/(end-start)).toInt()
    }

    /** Recheck the indexed position immediately before a scripted Apply.
     * Finding an eligible phase earlier in setup is not dispatch evidence. */
    fun recordEntryAtIntent(row: JSONObject, positionMs: Long, entry: Triple<Long,Long,Int>?,
                            expectedPhase: Int? = null, expectedFrames: Int? = null): Boolean {
        val now = positionMs.takeIf { it in 0..Long.MAX_VALUE / 1_000L }?.times(1_000L)
        val actual = if (entry != null && now != null && (expectedFrames == null || entry.third == expectedFrames))
            phaseAt(now,entry,entry.third,settled = true) else null
        for (key in listOf("entryUs","entryEndUs","entryFrames","offsetUs","actualPhase")) row.remove(key)
        row.put("phaseIndexed",entry != null).put("phaseReady",actual != null &&
            (expectedPhase == null || actual == expectedPhase))
        if (entry != null && now != null && actual != null)
            row.put("entryUs",entry.first).put("entryEndUs",entry.second).put("entryFrames",entry.third)
                .put("offsetUs",now-entry.first).put("actualPhase",actual)
        return expectedPhase == null || actual == expectedPhase
    }

    fun liveClock(scope: String, baseMs: Long, positionMs: Long, ageMs: Long): JSONObject? {
        if (scope !in setOf("LOCAL_MEDIA_WINDOW", "PAIRED_PROGRAMME_SAMPLE") ||
            baseMs !in 946684800000L..4102444800000L || positionMs !in 0L..86_400_000L ||
            ageMs !in 0L..250L || (scope == "LOCAL_MEDIA_WINDOW" && ageMs != 0L)) return null
        val utc = baseMs + positionMs
        if (utc > 4102444800000L) return null
        return JSONObject().put("scope", scope).put("baseMs", baseMs).put("samplePositionMs", positionMs)
            .put("sampleAgeMs", ageMs).put("programmeUtcMs", utc)
    }

    fun comparisonContext(row: JSONObject): JSONArray? {
        val epoch = row.optLong("networkEpoch",-1)
        val programme = row.optInt("programmeHeight",-1)
        val thermal = row.optInt("thermal",-1)
        if (epoch < 0 || programme <= 0 || thermal < 0 || row.optInt("decoders") != 1 ||
            row.optString("process") != "WARM" || row.optInt("speedMilli") != 1_000 ||
            row.optString("map").isBlank() || row.opt("tower") !is Boolean) return null
        return JSONArray(listOf(epoch,programme,thermal,row.optString("map"),row.getBoolean("tower")))
    }

    fun verifiedDispatchPhase(row: JSONObject): Int? {
        val start = row.optLong("entryUs",-1)
        val end = row.optLong("entryEndUs",-1)
        val frames = row.optInt("entryFrames")
        val position = row.optLong("positionMs",-1)
        if (row.opt("phaseIndexed") != true || row.opt("phaseReady") != true ||
            position !in 0..Long.MAX_VALUE / 1_000L) return null
        val now = position*1_000L
        val actual = phaseAt(now,Triple(start,end,frames),frames,settled = true) ?: return null
        return actual.takeIf { row.optInt("actualPhase",-1)==it && row.optLong("offsetUs",-1)==now-start }
    }

    fun residentPairKey(row: JSONObject): String? {
        val environment = comparisonContext(row) ?: return null
        val entry = row.optLong("entryUs",-1)
        val end = row.optLong("entryEndUs",-1)
        val frames = row.optInt("entryFrames")
        val phase = verifiedDispatchPhase(row) ?: return null
        val driver = row.optString("driver")
        val actual = row.optInt("actualHeight")
        val requested = row.optInt("requestedHeight",-1)
        if (driver.isBlank() || driver != row.optString("actualDriver") ||
            actual <= 0 || requested < 0 || requested != 0 && requested != actual || row.optInt("feedCount") != 2)
            return null
        return JSONArray(listOf(entry,end,frames,phase,driver,actual,requested)).put(environment).toString()
    }
    // An unseen camera is only a candidate. Qualification still requires
    // the complete network chain and body provenance from the displayed lane.
    fun isolateCold(c:A12Case) = c.experiment=="E3" && c.arm=="COLD" && !c.director

    fun matchingDriver(run:JSONObject, offered:List<Int>):Int? {
        val selected=if (run.has("matchedDriver")) run.getInt("matchedDriver") else offered.firstOrNull() ?: return null
        if (selected !in offered) return null
        run.put("matchedDriver",selected)
        return selected
    }

    fun matchedGap(run:JSONObject,row:JSONObject,live:Boolean,remote:Boolean):String? {
        if (live || remote) return "UNPAIRED_POSITION"
        val at=row.optLong("positionMs",-1L)
        val anchor=run.optLong("matchedPosition",-1L)
        if (anchor<0 || at<0 || kotlin.math.abs(at-anchor)>50) return "UNPAIRED_POSITION"
        // An opaque A7 label or a different acquisition path cannot seed a
        // comparison. In particular, two fresh transfers can have different
        // cached prerequisites or one may be a refetch after the first arm.
        val report=row.optJSONObject("report") ?: return "UNPAIRED_READINESS"
        val a7=report.optJSONObject("a7") ?: return "UNPAIRED_READINESS"
        val readiness=a7.optString("category")
        val origin=row.optString("origin")
        val history=a7.optString("bodyHistory")
        val comparable=when (readiness) {
            "MOVING" -> origin=="MOVING"
            "PREPARED" -> origin=="BODY_RESIDENT"
            "FRESH_NETWORK" -> when (origin) {
                "REFETCH" -> history=="REFETCH"
                "COLD","METADATA_AT_APPLY","PLAYLIST_AT_APPLY","MASTER_AT_APPLY","PREWORK","FRESH_BODY_ONLY" ->
                    history=="UNSEEN_IN_EPOCH"
                else -> false
            }
            else -> false
        }
        val driver=row.optString("driver")
        val actual=row.optInt("actualHeight")
        val requested=row.optInt("requestedHeight",-1)
        val environment = comparisonContext(row) ?: return "UNPAIRED_READINESS"
        val phase = verifiedDispatchPhase(row) ?: return "UNPAIRED_READINESS"
        if (!comparable || a7.opt("senderOnly")!=false || report.optInt("dropped")!=0 ||
            row.optInt("feedCount")!=2 || !run.has("matchedDriver") || driver.toIntOrNull()!=run.optInt("matchedDriver",-1) ||
            driver!=row.optString("actualDriver") || actual<=0 || requested<0 || requested>0 && actual!=requested)
            return "UNPAIRED_READINESS"
        val signature=JSONArray(listOf(driver,actual,requested,readiness,origin,history,a7.optString("missingAtApply"),
            row.optLong("entryUs"),row.optLong("entryEndUs"),row.optInt("entryFrames"),phase))
            .put(environment).toString()
        if (!run.has("matchedInputs")) run.put("matchedInputs",signature)
        return if (run.optString("matchedInputs")==signature) null else "UNPAIRED_READINESS"
    }

    fun matchesNaturalSignal(signal: JSONObject, intent: Long, detected: Long): Boolean {
        fun integer(key: String) = when (val value = signal.opt(key)) {
            is Long -> value
            is Int -> value.toLong()
            else -> -1L
        }
        val drivers = signal.opt("drivers") as? String ?: return false
        return intent > 0 && detected > 0 && integer("intent") == intent && integer("detectedNs") == detected &&
            drivers.split(',').all { it.length in 1..3 && it.all { digit -> digit in '0'..'9' } }
    }

    fun hasNaturalSignal(row: JSONObject): Boolean {
        val signal = row.optJSONObject("naturalSignal") ?: return false
        val report = row.optJSONObject("report") ?: return false
        val captured = report.optJSONObject("naturalSignal") ?: return false
        val intent = row.optLong("intent", -1L)
        val detected = row.optLong("intentNs", -1L)
        val drivers = signal.optString("drivers")
        return row.opt("injected") == false && report.optLong("intent", -1L) == intent &&
            report.optJSONObject("a7")?.optLong("intent", -1L) == intent &&
            detected <= report.optLong("tapMonotonicNs", -1L) &&
            matchesNaturalSignal(signal, intent, detected) && matchesNaturalSignal(captured, intent, detected) &&
            captured.optString("drivers") == drivers && row.optString("driver") == drivers
    }

    fun naturalGap(expected:String,actual:String):String? {
        val targets=expected.split(',').filter { it.isNotBlank() }.toSet()
        val visible=actual.split(',').filter { it.isNotBlank() }.toSet()
        return when {
            targets.isEmpty() -> "ELIGIBILITY_UNOBSERVED"
            visible.none { it in targets } -> "CAMERA_MISMATCH"
            !visible.containsAll(targets) -> "PARTIAL_COVERAGE_PENDING"
            else -> null
        }
    }
    val experiments = listOf("E3","E2","E1","E4","E5","E6")
    fun phases(frames: Int, qualification: Boolean, seed: Long): List<Int> {
        if (frames !in 2..512) return emptyList()
        val bins = if (qualification) (0 until frames).toList() + listOf(frames-1,0,1)
            else if (frames <= 8) (0 until frames).toList() else List(8) { it*(frames-1)/7 }
        return bins.shuffled(Random(seed))
    }

    fun plan(single: String?, qualification: Boolean, frames: Int, seed: Long, round: Int = 0, selected:String="BASELINE"): List<A12Case> {
        require(single == null || single in experiments)
        val cases = mutableListOf<A12Case>()
        fun add(e: String, arm: String, op: String, feeds: Int, phase: Int = -1) {
            if (single==null || single==e) cases.add(A12Case(e,arm,op,feeds,phase,round))
        }
        add("E3","COLD","STARTUP",1)
        add("E3","COLD","ADD",2)
        add("E3","COLD","REPLACE",2)
        add("E3","COLD","BATCH",4)
        add("E3","COLD","DIRECTOR_NATURAL",2)
        add("E2","METADATA","ADD",2)
        for (op in listOf("ADD","REPLACE","BATCH","DIRECTOR_REPLAY"))
            add("E1","RESIDENT",op,if (op=="BATCH") 4 else 2)
        val controllers = listOf("ADD","DIRECTOR_REPLAY")
        for (op in if ((seed+round) and 1L == 0L) controllers else controllers.reversed())
            add("E4","MATCHED",op,2)
        add("E4","NATURAL","DIRECTOR_NATURAL",2)
        add("E4","REPLAY","DIRECTOR_PASS",3)
        add("E4","REPLAY","DIRECTOR_PAIRS",5)
        add("E4","REPLAY","DIRECTOR_PIT",3)
        add("E4","REPLAY","DIRECTOR_INCIDENT",2)
        add("E4","REPLAY","DIRECTOR_RESTART",3)
        add("E4","REPLAY","DIRECTOR_STALE",2)
        for (arm in listOf("NETWORK","RESIDENT")) {
            for (n in 2..10) add("E5",arm,"ADD",n)
            for (n in 9 downTo 1) add("E5",arm,"REMOVE",n)
            for (n in listOf(2,4,6,8,10,8,4,1,4,1,8)) add("E5",arm,"BATCH",n)
            for (op in listOf("REPLACE","QUALITY_720","QUALITY_1080","UNDO","REORDER","FREE_OVERLAP","SNAP")) add("E5",arm,op,8)
            add("E5",arm,"RESET",1)
        }
        add("E5","RAPID","RAPID_APPLY",2)
        add("E5","RAPID","RESET",1)
        // An unknown index is an explicit gap. Never guess a 1,920 ms window.
        for (phase in phases(frames,qualification,seed).ifEmpty { listOf(-1) })
            add("E6","PHASE","ADD",2,phase)
        if (selected!="BASELINE") return cases.map { it.copy(path=selected) }
        // Keep replacement next to its matching setup. Alternate the order
        // of complete arms so baseline does not always get the coldest caches.
        val ordered=mutableListOf<A12Case>()
        for ((experiment,group) in cases.groupBy { it.experiment }) {
            val reverse=(seed+round) and 1L != 0L
            when (experiment) {
                "E1","E2" -> {
                    val paths=if (experiment=="E1") listOf("BASELINE","QUEUE")
                        else listOf("BASELINE","PROGRESSIVE","ACQUISITION")
                    for (path in if (reverse) paths.reversed() else paths)
                        ordered.addAll(group.map { it.copy(path=path) })
                }
                "E4" -> {
                    // Keep the same chosen driver and replay anchor for both controllers.
                    val pair=group.filter { it.arm=="MATCHED" }
                    val paths=listOf("BASELINE","ACQUISITION")
                    for (path in if (reverse) paths.reversed() else paths)
                        ordered.addAll(pair.map { it.copy(path=path) })
                    ordered.addAll(group.filterNot { it.arm=="MATCHED" })
                }
                "E5" -> {
                    // Multiple incoming lanes exercise admission. The follow-on add and
                    // replacement keep lanes in place so reuse sees an incumbent graph.
                    val paths=listOf("BASELINE","ADMISSION","REUSE")
                    val offset=Math.floorMod(seed+round,paths.size.toLong()).toInt()
                    for (path in paths.drop(offset)+paths.take(offset)) {
                        for ((op,n) in listOf("BATCH" to 4,"ADD" to 5,"REPLACE" to 5,"RESET" to 1))
                            ordered.add(A12Case("E5","COMPARISON",op,n,round=round,path=path))
                    }
                    ordered.addAll(group)
                }
                "E6" -> for ((i,trial) in group.withIndex()) {
                    if (trial.phase<0) { ordered.add(trial); continue }
                    val paths=listOf("BASELINE","ENTRY","QUEUE","PROGRESSIVE","ACQUISITION")
                    for (path in if (reverse xor (i%2==1)) paths.reversed() else paths)
                        ordered.add(trial.copy(path=path))
                    ordered.add(trial.copy(path="ACQUISITION",arm="JITTER"))
                }
                else -> ordered.addAll(group)
            }
        }
        return ordered
    }

    fun interruptForNetwork(row: JSONObject) {
        // Never combine a receipt or failure from across two network epochs.
        for (key in listOf("report", "elapsedNs", "submissionNs", "partialSubmissionNs",
            "timing", "continuity", "evidence", "missed", "progressiveDelivery")) row.remove(key)
        row.put("state","INTERRUPTED").put("reason","NETWORK_CHANGED")
    }

    // A receipt can reach disk before the final state transition. Keep an
    // already recorded failure binding across recovery and journal rotation.
    fun failure(row: JSONObject): String? = when {
        row.optString("state")=="FAIL" -> row.optString("reason","FAILED")
        row.optBoolean("missed") || row.optString("timing")=="Fail" -> "DEADLINE"
        row.optString("continuity")=="Fail" -> "CONTINUITY_BREAK"
        else -> null
    }

    fun pending(run: JSONObject, retry: Boolean): List<Int> {
        val attempts = run.getJSONArray("attempts")
        val latest = mutableMapOf<Int,String>()
        val done=run.optJSONObject("done")
        if (done!=null) for (key in done.keys()) latest[key.toInt()]=done.getString(key)
        for (i in 0 until attempts.length()) {
            val row = attempts.getJSONObject(i)
            latest[row.getInt("index")] = if (failure(row)!=null) "FAIL" else row.getString("state")
        }
        return (0 until run.getJSONArray("plan").length()).filter {
            latest[it] == null || latest[it] in setOf("INTERRUPTED","RUNNING") ||
                retry && latest[it] != "OBSERVED"
        }
    }

    fun recover(run: JSONObject) {
        val rows = run.getJSONArray("attempts")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val failed = failure(row)
            if (failed!=null) row.put("state","FAIL").put("reason",failed)
            else if (row.optString("state")=="RUNNING") row.put("state","INTERRUPTED").put("reason","INTERRUPTED")
        }
        if (run.optString("state")=="RUNNING")
            run.put("state","INTERRUPTED").put("restored",false).put("stopReason","PROCESS_INTERRUPTED")
    }
}

/** A default-network flap must restart the entire quiet interval. */
internal class A12NetworkResume {
    private var last: DefaultNetworkEpochReducer.Snapshot? = null
    private var sinceMs = 0L

    fun ready(snapshot: DefaultNetworkEpochReducer.Snapshot, nowMs: Long, playbackReady: Boolean): Boolean {
        if (!snapshot.known || !playbackReady) {
            last=null
            return false
        }
        if (last!=snapshot) {
            last=snapshot
            sinceMs=nowMs
        }
        return nowMs-sinceMs>=500L
    }
}

private val a12SourcePattern = Regex("[0-9a-f]{40}")

internal fun JSONObject.a12SourceSha(): String? {
    if (!has("sourceSha")) return "UNKNOWN"
    return (opt("sourceSha") as? String)?.takeIf { it == "UNKNOWN" || it.matches(a12SourcePattern) }
}

internal fun JSONObject.sameA12Build(other: JSONObject): Boolean {
    val source = a12SourceSha() ?: return false
    return opt("build") == other.opt("build") && source == other.a12SourceSha()
}

/** App-private, atomic and bounded. Never silently evict an earlier failure. */
internal class A12Journal(private val folder: File) {
    private val head = File(folder,"latest.json")
    private fun digest(bytes:ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }

    @Synchronized fun load(): JSONObject? {
        if (!head.exists()) return null
        if (head.length() !in 1..LIMIT) throw IOException("Invalid A12 checkpoint")
        val text=head.readText()
        val run=JSONObject(text)
        if (run.has("pendingPartHash")) {
            val expected=run.remove("pendingPartHash") as? String ?: throw IOException("Invalid A12 seal")
            // The head still contains all rows. Recover either side of the
            // part rename without re-running the attempts or losing failures.
            val suffix=",\"pendingPartHash\":\"$expected\"}"
            if (!text.endsWith(suffix)) throw IOException("Invalid A12 rotation suffix")
            val bytes=(text.dropLast(suffix.length)+"}").toByteArray()
            if (digest(bytes)!=expected) throw IOException("A12 checkpoint changed during rotation")
            rotate(run,bytes,expected)
        }
        return run.also(A12Campaign::recover)
    }

    @Synchronized fun save(run: JSONObject) {
        A12Trace.checkpoint(run)
        A12ProgressiveDelivery.checkpoint(run)
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot create A12 folder")
        val bytes = run.toString().toByteArray()
        val rows=run.optJSONArray("attempts")
        if (bytes.size>3*1024*1024 && rows!=null && rows.length()>1 &&
            (0 until rows.length()).none { rows.getJSONObject(it).getString("state")=="RUNNING" }) {
            checkSpace()
            val hash=digest(bytes)
            val pending=bytes.toString(Charsets.UTF_8).dropLast(1)+",\"pendingPartHash\":\"$hash\"}"
            atomicWrite(head,pending.toByteArray())
            rotate(run,bytes,hash)
        } else atomicWrite(head,bytes)
    }

    private fun rotate(run:JSONObject,bytes:ByteArray,hash:String) {
        val part=run.optInt("part")
        val id=java.util.UUID.fromString(run.getString("id"))
        val target=File(folder,"$id-$part.json")
        if (target.exists()) {
            if (target.length()!=bytes.size.toLong() || digest(target.readBytes())!=hash)
                throw IOException("Conflicting A12 part $part")
        } else atomicWrite(target,bytes)
        val rows=run.getJSONArray("attempts")
        val done=JSONObject(run.optJSONObject("done")?.toString() ?: "{}")
        val used=run.optString("used").split(",").filter { it.isNotBlank() }.toMutableSet()
        for(i in 0 until rows.length()) {
            val row=rows.getJSONObject(i)
            done.put(row.getInt("index").toString(),if (A12Campaign.failure(row)!=null) "FAIL" else row.getString("state"))
            used.addAll(row.optString("driver").split(",").filter { it.isNotBlank() })
        }
        val hashes=JSONObject(run.optJSONObject("partHashes")?.toString() ?: "{}").put(part.toString(),hash)
        val index=JSONObject().put("done",done).put("part",part+1).put("used",used.joinToString(","))
            .put("partHashes",hashes).put("ordinal",run.optInt("ordinal")+rows.length()).put("attempts",JSONArray())
        val next=JSONObject()
        for (key in run.keys()) if (!index.has(key)) next.put(key,run.get(key))
        for (key in index.keys()) next.put(key,index.get(key))
        atomicWrite(head,next.toString().toByteArray())
        for (key in index.keys()) run.put(key,index.get(key))
    }
    private fun atomicWrite(target:File,bytes:ByteArray) {
        if (bytes.size > LIMIT) throw IOException("Export A12 before continuing")
        val tmp = File(folder,"pending.tmp")
        tmp.outputStream().use { it.write(bytes); it.fd.sync() }
        if (!tmp.renameTo(target)) throw IOException("Cannot publish A12 checkpoint")
    }
    private fun checkSpace() {
        val entries = folder.listFiles()?.filter { it.extension=="json" }.orEmpty()
        if (entries.sumOf { it.length() } > 192L*1024*1024) throw IOException("Archive full")
    }
    fun history(run:JSONObject):Sequence<JSONObject> = sequence {
        val id=java.util.UUID.fromString(run.getString("id"))
        // Only a committed head can name parts. Orphans and numbered
        // copies never become separate campaigns in the qualification matrix.
        val archived=folder.listFiles().orEmpty().filter { file ->
            file.extension=="json" && file.name!="$id.json" &&
                runCatching { java.util.UUID.fromString(file.nameWithoutExtension).toString()==file.nameWithoutExtension }.getOrDefault(false)
        }
        for (file in archived.sortedBy { it.lastModified() }) {
            if (file.length() !in 1..LIMIT) throw IOException("Invalid archived A12 checkpoint")
            val prior=JSONObject(file.readText())
            if (prior.optString("id")!=file.nameWithoutExtension) throw IOException("A12 campaign identity mismatch")
            if (!prior.sameA12Build(run)) continue
            yieldAll(parts(prior))
            yield(prior)
        }
        yieldAll(parts(run))
        yield(run)
    }
    private fun parts(run:JSONObject) = sequence {
        val id=java.util.UUID.fromString(run.getString("id"))
        val count=run.optInt("part")
        if (count !in 0..1024) throw IOException("Invalid A12 part count")
        for (part in 0 until count) {
            val file=File(folder,"$id-$part.json")
            if (file.length() !in 1..LIMIT) throw IOException("Missing A12 part $part")
            val bytes=file.readBytes()
            val wanted=run.optJSONObject("partHashes")?.optString(part.toString()).orEmpty()
            if (wanted.isNotEmpty() && digest(bytes)!=wanted) throw IOException("Damaged A12 part $part")
            val prior=JSONObject(bytes.toString(Charsets.UTF_8))
            if (prior.optString("id")!=id.toString() || prior.optInt("part")!=part ||
                !prior.sameA12Build(run) || PART_OWNER_FIELDS.any { prior.opt(it) != run.opt(it) })
                throw IOException("Wrong A12 part $part")
            yield(prior)
        }
    }
    @Synchronized fun archive() {
        val previous=load() ?: return
        checkSpace()
        val id = java.util.UUID.fromString(previous.getString("id"))
        val copy = File(folder,"$id.json")
        atomicWrite(copy,previous.toString().toByteArray())
    }
    companion object {
        private const val LIMIT = 4L*1024*1024
        private val PART_OWNER_FIELDS = listOf("surface", "route", "secure", "live", "remote", "ownerMode", "device", "session",
            "content", "main")
    }
}

/** Require three distinct post-transition samples spanning at least two
 * normal 500 ms ticks. Repeated polling of one receipt is not evidence.
 * Progress-only owners are separate from video+sink observations. */
internal class A12StableWindow(private val afterMs:Long) {
    private var first=-1L
    private var last=-1L
    private var previousVideo=-1L
    private var previousAudio:Long?=null
    private var epoch=Long.MIN_VALUE
    private var counter=Long.MIN_VALUE
    private var count=0

    fun sample(at:Long, clock:Long, video:Long, audio:Long?, faults:Long, ready:Boolean):Boolean {
        if (!ready || at<=afterMs || video<0 || audio!=null && audio<0) {
            count=0
            return false
        }
        if (at==last && faults==counter && clock==epoch) return false
        val oldAudio=previousAudio
        if (count==0 || at-last !in 1..1500 || faults!=counter || clock!=epoch ||
            video<=previousVideo || (audio==null)!=(oldAudio==null) ||
            audio!=null && oldAudio!=null && audio<=oldAudio) {
            first=at
            count=0
        }
        last=at
        previousVideo=video
        previousAudio=audio
        counter=faults
        epoch=clock
        count++
        return count>=3 && last-first>=900
    }

    companion object {
        fun fail(row:JSONObject) {
            row.put("continuity","Fail")
            if (row.optString("state")!="FAIL") row.put("reason","CONTINUITY_BREAK")
            row.put("state","FAIL")
        }
    }
}
