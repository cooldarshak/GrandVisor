package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Reuse only atomically sealed whole pairs, never a single arm, inferred
 * activation, or incomplete window. Different runs remain separate evidence. */
internal object PlanA22Resume {
    private val qualified=setOf("MATCHED_SCREENING_ONLY","MATCHED_TRANSITION_SCREEN_ONLY")

    sealed interface Admission {
        data class Blocked(val reason: String) : Admission
        data class Continue(val receipts: JSONArray) : Admission
    }

    // Legacy reports can only be upgraded after matching all current scope
    // fields. Never guess replay, boot, package or network from the new run.
    fun recognizedEnvelope(saved: JSONObject): Boolean {
        val version = saved.opt("resumeSchema")
        return version == 31 || ((version == 30 || !saved.has("resumeSchema")) &&
            saved.optJSONObject("resumeScope") != null && saved.optLong("run", -1) > 0)
    }

    /** The caller owns [current] and performs this inspection before any media action. */
    fun admit(saved: JSONObject, current: JSONObject, mode: PlanA22CampaignMode,
        pairs: List<PlanA2AutomaticSchedule.Pairing>): Admission {
        if (!recognizedEnvelope(saved) || saved.optString("campaignMode") != mode.name || !matches(saved,current)) {
            val differences = mismatchKeys(saved,current)
            current.put("resumeMismatchKeys",JSONArray(differences))
            return Admission.Blocked(when {
                followsPreviousBuild(saved,current) ->
                    "The saved results are from an earlier APK. Start a complete benchmark to test this build."
                differences.isEmpty() -> "The saved benchmark identity could not be verified. Start a complete benchmark."
                else -> "The saved benchmark does not match this playback setup (${differences.joinToString()}). Its results were kept."
            })
        }
        if (saved.optInt("resumeSchema") != 31) {
            current.put("migratedResumeSchema",saved.optInt("resumeSchema",0))
        }
        val receipts = validReceipts(saved,pairs)
        inheritPhases(saved,current,mode,false)
        val hudNames = PlanA22CampaignMode.hudWindows.map { it.first }
        val hudComplete = when (mode) {
            PlanA22CampaignMode.QUICK -> true
            PlanA22CampaignMode.COMPLETE, PlanA22CampaignMode.QUALIFICATION ->
                current.optBoolean("hudPreviouslyObserved")
            PlanA22CampaignMode.EXTENDED -> saved.optBoolean("networkRouteStable") &&
                saved.optBoolean("artifactIdentityVerified") && completedHud(saved,hudNames) &&
                saved.optJSONObject("endurance")?.optString("result") == "OBSERVED_INTERNAL_ONLY"
        }
        if (receipts.length() == pairs.size && hudComplete &&
            current.optJSONArray("previouslyObservedContinuity")?.length() == mode.timelineOrder().size &&
            (protectedVideo(current) || current.optBoolean("adaptiveCanvasPreviouslyObserved")) &&
            current.optBoolean("geometryPreviouslyObserved") && current.optBoolean("renditionPreviouslyObserved"))
            return Admission.Blocked(if (protectedVideo(current))
                "All applicable protected checks are recorded. Use a clear replay for the adaptive canvas check."
            else "All planned checks in the saved benchmark are already recorded. Open benchmark results.")
        return Admission.Continue(receipts)
    }
    /** Schedule the outstanding cases without transferring measurements across APKs. */
    fun admitFocused(saved: JSONObject?, current: JSONObject, pairs: List<PlanA2AutomaticSchedule.Pairing>): Admission {
        val mode = PlanA22CampaignMode.QUALIFICATION
        if (!matches(current, current)) return Admission.Blocked("Replay identity is unavailable. Existing results kept.")
        if (saved == null) return Admission.Continue(JSONArray())
        if (!recognizedEnvelope(saved) || saved.optString("campaignMode") != mode.name)
            return Admission.Blocked("The saved checkpoint is not an A3.1 qualification. Existing results kept.")

        val same = matches(saved, current)
        val differences = mismatchKeys(saved, current)
        val previousScope = differences.all { it in setOf("sourceSha", "apkSha256", "bootCount", "networkKey") } &&
            matches(saved, saved)
        val routeChanged = protectedVideo(saved) != protectedVideo(current) && matches(saved, saved)
        if (!same && !previousScope && !routeChanged)
            return Admission.Blocked("The saved A3.1 checkpoint belongs to a different replay setup. Existing results kept.")

        val target = pairs.filter { it.factor == PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD }
        val previous = saved.optJSONObject("focusedBaseline")
        val completed = validReceipts(saved, pairs.filterNot { it in target })
        val baseline = if (completed.length() == 0) previous else JSONObject()
            .put("sourceSha", saved.getJSONObject("resumeScope").getString("sourceSha"))
            .put("apkSha256", saved.getJSONObject("resumeScope").getString("apkSha256"))
            .put("run", saved.getLong("run"))
            .put("route", saved.getJSONObject("resumeScope").optString("videoProtection"))
            .put("pairIds", JSONArray(ids(completed).sorted()))
        if (baseline != null) current.put("focusedBaseline", baseline)

        // A focused upgrade can schedule only the missing pair. Never use
        // historical rounds as current-build evidence or a promotion gate.
        if (!same) {
            if (previousScope && !routeChanged && saved.optBoolean("focusedFollowUp") &&
                saved.opt("artifactIdentityVerified") == true && saved.opt("networkRouteStable") == true &&
                saved.optLong("run") > 0 && saved.optJSONArray("requiresCacheableResponsePairs")?.let {
                    it.length() == 1 && it.optString(0) == target.singleOrNull()?.id
                } == true && completedRendition(saved) &&
                completedContinuity(saved,mode) == mode.timelineOrder().indices.toSet()) {
                current.put("metadataOnlyFollowUp",true).put("historicalContinuity", JSONObject()
                    .put("sourceSha",saved.getJSONObject("resumeScope").getString("sourceSha"))
                    .put("apkSha256",saved.getJSONObject("resumeScope").getString("apkSha256"))
                    .put("run",saved.getLong("run")).put("scope","SCHEDULING_ONLY"))
            }
            return Admission.Continue(JSONArray())
        }
        saved.optJSONObject("metadataFixture")
            ?.takeIf { saved.optBoolean("artifactIdentityVerified") &&
                it.optString("scope") == "CONTROLLED_CACHEABLE_RESPONSE" &&
                it.optString("status") == "NATIVE_STORE_AND_READ_VERIFIED" &&
                it.optLong("retiredPayloadBytes", -1L) == 0L }
            ?.let { current.put("metadataFixture", it) }
        inheritPhases(saved, current, mode, false)
        val receipts = validReceipts(saved, target)
        if (saved.optBoolean("metadataOnlyFollowUp") && saved.has("historicalContinuity")) {
            if (receipts.length() == target.size)
                return Admission.Blocked("Metadata comparison already recorded. Full qualification is available separately.")
            current.put("metadataOnlyFollowUp",true).put("historicalContinuity",saved.getJSONObject("historicalContinuity"))
        }
        if (receipts.length() == target.size &&
            current.optJSONArray("previouslyObservedContinuity")?.length() == mode.timelineOrder().size)
            return Admission.Blocked("The metadata pair and both continuity rounds are already recorded on this APK.")
        return Admission.Continue(receipts)
    }

    // Android JSON serializes integral Float/Double values as integers.
    // A live 1.0f speed and its persisted 1 must be the same scope,
    // while strings, nulls and genuinely different numbers stay distinct.
    private fun sameValue(a:Any?,b:Any?):Boolean=when{
        a is Number&&b is Number->runCatching{a.toString().toBigDecimal().compareTo(b.toString().toBigDecimal())==0}.getOrDefault(false)
        a is JSONArray&&b is JSONArray->a.length()==b.length()&&(0 until a.length()).all{sameValue(a.opt(it),b.opt(it))}
        a is JSONObject&&b is JSONObject->a.keys().asSequence().toSet()==b.keys().asSequence().toSet()&&
            a.keys().asSequence().all{sameValue(a.opt(it),b.opt(it))}
        else->a==b
    }
    fun mismatchKeys(saved:JSONObject,current:JSONObject):List<String> {
        val a=saved.optJSONObject("resumeScope")?:return listOf("savedScope")
        val b=current.optJSONObject("resumeScope")?:return listOf("currentScope")
        return (a.keys().asSequence().toSet()+b.keys().asSequence().toSet()).filter{key->
            a.isNull(key)||b.isNull(key)||!sameValue(a.opt(key),b.opt(key))
        }.sorted()
    }
    fun matches(saved:JSONObject,current:JSONObject):Boolean {
        if(saved.optJSONObject("resumeScope")==null)return false
        val b=current.optJSONObject("resumeScope")?:return false
        if (b.has("videoProtection") && b.optString("videoProtection") !in setOf("CLEAR","DRM")) return false
        return mismatchKeys(saved,current).isEmpty()&&b.optString("apkSha256").matches(Regex("[a-f0-9]{64}"))&&
            b.optString("sourceSha").matches(Regex("[a-f0-9]{40}"))&&b.optString("networkKey").isNotEmpty()
    }
    /** APK upgrades may carry completed cases forward for scheduling only. */
    fun followsPreviousBuild(saved: JSONObject, current: JSONObject): Boolean {
        val savedScope = saved.optJSONObject("resumeScope") ?: return false
        val currentScope = current.optJSONObject("resumeScope") ?: return false
        val differences = mismatchKeys(saved, current)
        val buildKeys = setOf("apkSha256", "sourceSha")
        return saved.optString("campaignMode") == PlanA22CampaignMode.COMPLETE.name &&
            differences.any { it in buildKeys } && differences.all { it in buildKeys || it == "networkKey" } &&
            listOf(savedScope, currentScope).all { scope ->
                scope.optString("apkSha256").matches(Regex("[a-f0-9]{64}")) &&
                    scope.optString("sourceSha").matches(Regex("[a-f0-9]{40}")) &&
                    scope.optString("networkKey").isNotBlank()
            }
    }

    // Seek dispatch can precede timeline replacement. Only reuse a round
    // after two observations of the same playing output on the target clock.
    fun rapidVerified(proof: JSONObject?, protection: String): Boolean {
        if (proof == null || proof.opt("seekDispatchObserved") != true) return false
        if (protection.isEmpty()) return true // historical reports without a route
        if (protection !in setOf("CLEAR","DRM") || proof.optString("videoProtection") != protection ||
            proof.opt("admitted") != true || proof.opt("seekIssued") != true ||
            proof.opt("compositionPreparationObserved") != true) return false
        fun value(key:String):Long = when(val v=proof.opt(key)) {
            is Long -> v
            is Int -> v.toLong()
            else -> -1L
        }
        val target = value("seekTargetMs")
        val first = value("firstPositionMs")
        val last = value("lastPositionMs")
        val start = value("firstElapsedMs")
        val end = value("lastElapsedMs")
        return start >= 0 && end > start && last > first && value("renderedDelta") > 0 &&
            PlanSTransitionEvidence.positionMatches(target,first,start) &&
            PlanSTransitionEvidence.positionMatches(target,last,end)
    }

    // Re-read the measured data when deciding which work can be skipped.
    // A summary label alone cannot stand in for a completed scenario.
    fun completedContinuity(saved: JSONObject, mode: PlanA22CampaignMode): Set<Int> {
        val rows = saved.optJSONArray("continuity") ?: return emptySet()
        val actions = saved.optJSONArray("actions") ?: return emptySet()
        val order = mode.timelineOrder()
        val protection = saved.optJSONObject("resumeScope")?.optString("videoProtection").orEmpty()
        val drm = protection == "DRM"
        val canvas = saved.optJSONObject("adaptiveCanvasSelection")?.optJSONArray("plannedCounts")
        val canvasCounts = (1 until (canvas?.length() ?: 0)).map { canvas?.optInt(it,-1) ?: -1 }
        return order.indices.filter { index ->
            val row = (0 until rows.length()).mapNotNull(rows::optJSONObject)
                .singleOrNull { it.optInt("index",-1)==index } ?: return@filter false
            val start = row.optInt("actionStart",-1)
            val end = row.optInt("actionEnd",-1)
            if (row.optString("result")!="OBSERVED_INTERNAL_ONLY" || row.opt("candidate")!=order[index] ||
                (protection.isNotEmpty() && row.optString("videoProtection") != protection) ||
                (if (drm) row.opt("drmStartReady")!=true else row.opt("adaptiveStartReady")!=true) || row.optJSONArray("unsupportedCounts")?.length()!=0 ||
                !rapidVerified(row.optJSONObject("rapidSupersession"),protection) ||
                start<0 || end<=start || end>actions.length()) return@filter false
            if (index==0 && (if (drm) canvasCounts.isNotEmpty() else !completedCanvas(saved))) return@filter false
            val growth=when {
                index!=0 -> emptyList()
                drm -> PlanA22CampaignMode.adaptiveProofCounts(8)
                else -> canvasCounts
            }
            val counts=PlanA22CampaignMode.continuityCounts(growth)
            val slice=JSONArray()
            for (i in start until end) slice.put(actions.opt(i))
            // Include replacement and return to the original four on every full round.
            val snapshot=JSONObject().put("index",index).put("actionStart",0)
            if (protection.isNotEmpty()) snapshot.put("videoProtection",protection)
            val expected=mutableListOf<String>()
            val restoreAt=growth.size
            for ((ordinal,n) in counts.withIndex()) {
                expected.add("A22_CONTINUITY_${index}_TO_$n")
                if (ordinal==restoreAt) {
                    expected.add("A22_REPLACE_$index")
                    expected.add("A22_RESTORE_AFTER_REPLACE_$index")
                }
            }
            val actual=(0 until slice.length()).mapNotNull { slice.optJSONObject(it)?.optString("action") }
                .filter { it.startsWith("A22_CONTINUITY_") || it.startsWith("A22_REPLACE_") ||
                    it.startsWith("A22_RESTORE_AFTER_REPLACE_") }
            if (expected!=actual) return@filter false
            val evidence=PlanA31Continuity.review(snapshot,slice,counts,true)
            evidence.optString("result")=="OBSERVED_INTERNAL_ONLY" && evidence.optInt("checked")==counts.size+2
        }.toSet()
    }

    // The presentation path can be identical for clear and encrypted video.
    // Validate the decoder format at both endpoints and every sampled point.
    fun windowMatchesProtection(row: JSONObject, expected: String): Boolean {
        if (expected !in setOf("CLEAR", "DRM")) return false
        val samples = row.optJSONArray("samples") ?: return false
        return samples.length() > 0 &&
            row.optJSONObject("start")?.opt("videoProtection") == expected &&
            row.optJSONObject("end")?.opt("videoProtection") == expected &&
            (0 until samples.length()).all { samples.optJSONObject(it)?.opt("videoProtection") == expected }
    }

    fun windowResult(report: JSONObject, row: JSONObject, result: String): String {
        val scope = report.optJSONObject("resumeScope")
        if (result != "OBSERVED" || scope == null || !scope.has("videoProtection")) return result
        return if (windowMatchesProtection(row, scope.optString("videoProtection"))) result
            else "VIDEO_PROTECTION_UNVERIFIED"
    }

    fun completedHud(saved: JSONObject, names: List<String>): Boolean {
        val rows = saved.optJSONArray("baselineWindows") ?: return names.isEmpty()
        if (rows.length()!=names.size || names.distinct().size!=names.size) return false
        val flags=PlanA22CampaignMode.hudWindows.toMap()
        var previousEnd=-1L
        var feeds=0
        for ((index,name) in names.withIndex()) {
            val row=rows.optJSONObject(index) ?: return false
            if (windowResult(saved,row,"OBSERVED") != "OBSERVED") return false
            val expected=flags[name] ?: return false
            val start=row.optLong("windowStartElapsedMs",-1)
            val end=row.optLong("windowEndElapsedMs",-1)
            if (index==0) feeds=row.optInt("feeds")
            if (row.optString("name")!=name || row.optString("result")!="OBSERVED" ||
                feeds !in setOf(1,4) || row.optInt("feeds")!=feeds ||
                row.opt("map")!=expected.first || row.opt("tower")!=expected.second ||
                row.optLong("requestedWindowMs")!=PlanA2AutomaticSchedule.WINDOW_MS ||
                start<0 || start<previousEnd || end-start<PlanA2AutomaticSchedule.WINDOW_MS ||
                row.optLong("durationMs")!=end-start || row.optLong("cpuObservationMs")!=end-start ||
                row.optLong("cpuMs",-1)<0 || row.optLong("advancedMs")<=0 ||
                row.optInt("renderedBuffers")<=0) return false
            previousEnd=end
        }
        return true
    }

    fun completedGeometry(saved: JSONObject): Boolean {
        val geometry = saved.optJSONObject("mapGeometry") ?: return false
        val rows = geometry.optJSONArray("positions") ?: return false
        if (!PlanA31MapGeometry.complete(geometry.optJSONObject("referenceCanvases")) ||
            geometry.optString("result")!="PASS_INTERNAL_GEOMETRY" || rows.length()!=108 ||
            geometry.opt("lockPreserved")!=true || geometry.opt("snapshotRoundTrip")!=true) return false
        val seen = mutableSetOf<List<Double>>()
        for (i in 0 until rows.length()) {
            val row=rows.optJSONObject(i) ?: return false
            fun value(key:String)=(row.opt(key) as? Number)?.toDouble() ?: Double.NaN
            val pose=listOf(value("x"),value("y"),value("scale"),value("turn"))
            if (row.optString("result")!="GEOMETRY_PASS" || row.opt("inside")!=true || row.opt("edgeReached")!=true ||
                pose[0] !in anchors || pose[1] !in anchors || pose[2] !in scales || pose[3] !in turns ||
                !seen.add(pose)) return false
        }
        return true
    }

    private val anchors=setOf(0.0,0.5,1.0)
    private val scales=setOf(0.5,1.0,1.5)
    private val turns=setOf(0.0,45.0,90.0,180.0)

    fun protectedVideo(report:JSONObject):Boolean =
        report.optJSONObject("resumeScope")?.optString("videoProtection") == "DRM"

    /** The clear canvas exercise is separate from the protected growth sequence.
     * Only the latter can be credited by the protected continuity review. */
    fun canvasDisposition(report:JSONObject):String = when {
        protectedVideo(report) -> "REQUIRES_SEPARATE_CLEAR_REPLAY"
        report.optJSONObject("resumeScope")?.let { it.has("videoProtection") &&
            it.optString("videoProtection") != "CLEAR" } == true -> "UNVERIFIED"
        report.optBoolean("adaptiveCanvasPreviouslyObserved") || completedCanvas(report) -> "OBSERVED_INTERNAL_ONLY"
        else -> "UNVERIFIED"
    }

    fun completedCanvas(saved:JSONObject):Boolean {
        val scope = saved.optJSONObject("resumeScope")
        if (scope != null && scope.has("videoProtection") && scope.optString("videoProtection") != "CLEAR") return false
        val proof=saved.optJSONObject("adaptiveCanvasSelection") ?: return false
        val actions=proof.optJSONArray("actions") ?: return false
        val planned=proof.optJSONArray("plannedCounts") ?: return false
        val counts=PlanA22CampaignMode.adaptiveProofCounts(8)
        if (proof.optString("result")!="OBSERVED_INTERNAL_ONLY" || planned.length()!=counts.size+1 ||
            planned.optInt(0)!=1 || actions.length()!=counts.size) return false
        return counts.withIndex().all { (index,count) ->
            val row=actions.optJSONObject(index) ?: return@all false
            val heights=row.optJSONArray("activeSourceHeights") ?: return@all false
            val mixed=index<3
            row.opt("graphAndOutputsRetained")==true && row.opt("exact1080And540Requested")==mixed &&
                planned.optInt(index+1)==count && row.optInt("feeds")==count && row.optInt("decodedSources")==count &&
                row.optInt("codedWidth")>0 && row.optInt("codedHeight")>0 && row.isNull("failure") &&
                heights.length()==count && (0 until count).all { heights.optInt(it)>0 } &&
                (!mixed || PlanA26CanvasEvidence.exactMainAndCamera(row,count))
        }
    }

    fun historicalPairs(saved: JSONObject, pairs: List<PlanA2AutomaticSchedule.Pairing>): Set<String> {
        // The new bitmap upload path changes the work measured in these arms.
        val changed = setOf(PlanA2AutomaticSchedule.Factor.ATLAS,
            PlanA2AutomaticSchedule.Factor.INSTANCING,
            PlanA2AutomaticSchedule.Factor.A3_RUST_RETAINED_HUD,
            PlanA2AutomaticSchedule.Factor.A3_RUST_RETAINED_TOWER,
            PlanA2AutomaticSchedule.Factor.A2_1_SOURCE_TIMELINE,
            PlanA2AutomaticSchedule.Factor.DESCRIPTOR_ONLY,
            PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD)
        return ids(validReceipts(saved, pairs.filterNot { it.factor in changed }))
    }

    fun completedRendition(saved: JSONObject): Boolean {
        val receipt = saved.optJSONObject("exactRenditionTransition") ?: return false
        return receipt.optInt("sourceHeight") == 1080 && receipt.optInt("requestedHeight") == 540 &&
            receipt.optInt("feedCount") == 4 && receipt.optString("result") == "READY" &&
            receipt.opt("restored") == true
    }

    private fun project(source: JSONObject, vararg fields: String): JSONObject =
        JSONObject().also { to -> for (name in fields) if (source.has(name)) to.put(name,source.opt(name)) }

    // Keep the evidence consumed by completedContinuity. Do not embed entire
    // reports, frame samples or previous checkpoints into the next journal.
    private fun copyRound(source: JSONObject, index: Int, rounds: JSONArray, actions: JSONArray) {
        val rows = source.getJSONArray("continuity")
        val row = (0 until rows.length()).mapNotNull(rows::optJSONObject).single { it.optInt("index",-1) == index }
        val copy = project(row,"index","result","candidate","adaptiveStartReady","drmStartReady","videoProtection","unsupportedCounts")
            .put("rapidSupersession",project(row.getJSONObject("rapidSupersession"),"seekDispatchObserved",
                "admitted","seekIssued","compositionPreparationObserved","videoProtection","seekTargetMs",
                "firstPositionMs","lastPositionMs","firstElapsedMs","lastElapsedMs","renderedDelta"))
            .put("actionStart",actions.length())
        val originals = source.getJSONArray("actions")
        for (slot in row.getInt("actionStart") until row.getInt("actionEnd")) {
            val action = originals.optJSONObject(slot) ?: continue
            if (!action.optString("action").startsWith("A22_CONTINUITY_") &&
                !action.optString("action").startsWith("A22_REPLACE_") &&
                !action.optString("action").startsWith("A22_RESTORE_AFTER_REPLACE_")) continue
            val motion = action.getJSONObject("motionEvidence")
            val egl = motion.getJSONObject("eglWindowEvidence")
            actions.put(project(action,"action","result","uiVisibilityDurationMs","videoBefore","videoAfter")
                .put("programmeAudioContinuity",project(action.getJSONObject("programmeAudioContinuity"),"result"))
                .put("motionEvidence",project(motion,"peakActiveVideoDecoders","ownerChanges","postSeekContinuityBaseline")
                    .put("eglWindowEvidence",project(egl,"result","sourceRevision","expectedRevision","windows"))))
        }
        rounds.put(copy.put("actionEnd",actions.length()))
    }

    fun inheritPhases(saved: JSONObject, current: JSONObject, mode: PlanA22CampaignMode, previousBuild: Boolean) {
        val names = PlanA22CampaignMode.hudWindows.map { it.first }
        val evidence = JSONObject()
        val rounds = JSONArray()
        val actions = JSONArray()
        val indices = JSONArray()
        val same = !previousBuild && matches(saved,current)
        val fresh = saved.takeIf { same && it.opt("networkRouteStable") == true && it.opt("artifactIdentityVerified") == true }
        val earlier = saved.optJSONObject("previousScenarioEvidence")?.takeIf {
            same && it.optInt("schema") == 1 && matches(it,current) && it.optString("mode") == mode.name
        }
        val recorded = saved.optJSONArray("previouslyObservedContinuity") ?: JSONArray()
        val prior = (0 until recorded.length()).map { recorded.optInt(it,-1) }.toSet()
        val newRounds = fresh?.let { completedContinuity(it,mode) }.orEmpty()
        val oldRounds = earlier?.let { completedContinuity(it,mode) }.orEmpty().intersect(prior)
        fun owner(flag:String, check:(JSONObject)->Boolean):JSONObject? =
            fresh?.takeIf(check) ?: earlier?.takeIf { saved.opt(flag)==true && check(it) }
        val canvas = owner("adaptiveCanvasPreviouslyObserved",::completedCanvas)
        val quality = owner("renditionPreviouslyObserved",::completedRendition)
        val geometry = owner("geometryPreviouslyObserved",::completedGeometry)
        // The extended runner includes a continuous endurance interval. It
        // must not disappear on resume just because all HUD rows finished.
        val hud = if (mode == PlanA22CampaignMode.COMPLETE || mode == PlanA22CampaignMode.QUALIFICATION)
            owner("hudPreviouslyObserved") { completedHud(it,names) && it.getJSONArray("baselineWindows").getJSONObject(0).optInt("feeds") == 4 }
        else null
        canvas?.let { evidence.put("adaptiveCanvasSelection",it.getJSONObject("adaptiveCanvasSelection")) }
        quality?.let { evidence.put("exactRenditionTransition",it.getJSONObject("exactRenditionTransition")) }
        geometry?.let { evidence.put("mapGeometry",it.getJSONObject("mapGeometry")) }
        hud?.let {
            val original = it.getJSONArray("baselineWindows")
            val windows = JSONArray()
            for (i in 0 until original.length()) {
                val source = original.getJSONObject(i)
                val compact = project(source,"name","result","feeds","map","tower","requestedWindowMs",
                    "windowStartElapsedMs","windowEndElapsedMs","durationMs","cpuObservationMs","cpuMs","advancedMs","renderedBuffers")
                if (it.optJSONObject("resumeScope")?.has("videoProtection") == true) {
                    for (key in listOf("start","end"))
                        compact.put(key, project(source.getJSONObject(key),"videoProtection"))
                    val samples = source.getJSONArray("samples")
                    val routes = JSONArray()
                    for (j in 0 until samples.length())
                        routes.put(project(samples.getJSONObject(j),"videoProtection"))
                    compact.put("samples", routes)
                }
                windows.put(compact)
            }
            evidence.put("baselineWindows",windows)
        }
        for (index in mode.timelineOrder().indices) {
            val source = when(index) {
                in newRounds -> fresh
                in oldRounds -> earlier
                else -> null
            } ?: continue
            // The first two rounds exercise dependent actions. A prior
            // success from another round cannot cover a failed retry.
            if ((index == 0 && source !== canvas && source.optJSONObject("resumeScope")?.optString("videoProtection") != "DRM") || (index == 1 && source !== quality)) continue
            copyRound(source,index,rounds,actions)
            indices.put(index)
        }
        if (same) current.put("previousScenarioEvidence",evidence.put("schema",1).put("mode",mode.name)
            .put("resumeScope",current.getJSONObject("resumeScope")).put("actions",actions).put("continuity",rounds))
        current.put("previouslyObservedContinuity",indices)
            .put("adaptiveCanvasPreviouslyObserved",canvas != null)
            .put("hudPreviouslyObserved",hud != null)
            .put("geometryPreviouslyObserved",geometry != null)
            .put("renditionPreviouslyObserved",quality != null)
    }

    fun validReceipts(saved:JSONObject,pairs:List<PlanA2AutomaticSchedule.Pairing>):JSONArray {
        val out=JSONArray()
        val receipts=saved.optJSONArray("sealedPairReceipts")?:return out
        for(pair in pairs){
            val candidates=(0 until receipts.length()).mapNotNull{receipts.optJSONObject(it)}
                .filter{it.optString("pair")==pair.id}
            val receipt=candidates.singleOrNull()?:continue
            val rows=receipt.optJSONArray("arms")?:continue
            if(rows.length()!=2||receipt.optLong("run",-1)<0||!receipt.optBoolean("networkStable")||
                !receipt.optBoolean("artifactVerified"))continue
            if ((0..1).any { windowResult(saved,rows.optJSONObject(it) ?: return@any true,"OBSERVED") != "OBSERVED" }) continue
            val comparison=PlanA2AutomaticRunner.comparisons(rows,listOf(pair),true,true).optJSONObject(0)?:continue
            if(comparison.optString("status") in qualified)out.put(receipt)
        }
        return out
    }
    fun ids(receipts:JSONArray)=(0 until receipts.length()).mapNotNull{receipts.optJSONObject(it)?.optString("pair")}.toSet()
    fun seal(receipts:JSONArray,rows:JSONArray,pair:PlanA2AutomaticSchedule.Pairing,run:Long,stable:Boolean,verified:Boolean){
        if(!stable||!verified||pair.id in ids(receipts))return
        val arms=JSONArray()
        for(i in 0 until rows.length()){
            val row=rows.optJSONObject(i)?:continue
            if(row.optString("cell") in setOf(pair.armId(false),pair.armId(true)))arms.put(row)
        }
        if(arms.length()!=2)return
        val comparison=PlanA2AutomaticRunner.comparisons(arms,listOf(pair),stable,verified).optJSONObject(0)?:return
        if(comparison.optString("status") !in qualified)return
        receipts.put(JSONObject().put("pair",pair.id).put("run",run).put("networkStable",stable)
            .put("artifactVerified",verified).put("arms",arms).put("comparison",comparison))
    }
}
