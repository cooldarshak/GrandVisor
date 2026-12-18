package app.grandvisor

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.View
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal enum class PlanVTransportCampaign { LEGACY, FOCUSED_STANDARD }

internal data class PlanVTransportConfig(
    val reference: PlanVTransportArm = PlanVTransportArm.OKHTTP_H2,
    val candidate: PlanVTransportArm? = null,
    val pipeline: PlanRProductionProfile = PlanRProductionProfile.STANDARD,
    val bothPipelines: Boolean = false,
    val quick: Boolean = false,
    val failedOnly: Boolean = false,
    val campaign: PlanVTransportCampaign = PlanVTransportCampaign.LEGACY,
    val bodyIdentity: Boolean = false
) {
    val focused = campaign == PlanVTransportCampaign.FOCUSED_STANDARD
    val label = if(focused) "Compare 3 production transport candidates (30 min target)" else "Compare media transports (advanced)"
    val arms = if(focused) listOf(PlanVTransportArm.STANDARD,PlanVTransportArm.OKHTTP_H1,PlanVTransportArm.RUST_H2)
        else if (candidate == null) PlanVTransportArm.entries.toList() else listOf(reference,candidate).distinct()
    val blocks = if(focused) 3 else if(quick) 1 else if (candidate == null) arms.size else 10
    val steadyMs = if(quick || focused) 20_000L else 60_000L
    val startupMs = if(quick || focused) 35_000L else 60_000L
    val motionMs = if(quick || focused) 3_000L else 5_000L
    val recoveryWaitMs = if(quick || focused) 20_000L else 30_000L
    val recoveryStartupMs = 65_000L
    val chunkMs = if(focused) 27L*60_000L else if(quick) 28L*60_000L else 20L*60_000L
    val pipelines = if (bothPipelines) listOf(PlanRProductionProfile.STANDARD,PlanRProductionProfile.PROGRESSIVE_NATIVE) else listOf(pipeline)
    val retryCells = listOf(
        Cell(0,PlanRProductionProfile.PROGRESSIVE_NATIVE,PlanVTransportArm.OKHTTP_H1),
        Cell(0,PlanRProductionProfile.STANDARD,PlanVTransportArm.CRONET_H3),
        Cell(0,PlanRProductionProfile.PROGRESSIVE_NATIVE,PlanVTransportArm.CRONET_H3),
        Cell(0,PlanRProductionProfile.STANDARD,PlanVTransportArm.RUST_H3),
        Cell(0,PlanRProductionProfile.PROGRESSIVE_NATIVE,PlanVTransportArm.RUST_H3))
    val totalAttempts = if(failedOnly) retryCells.size else blocks * arms.size * pipelines.size
    data class Cell(val block:Int,val pipeline:PlanRProductionProfile,val arm:PlanVTransportArm)
    /** Alternate pipeline order each block while preserving the balanced arm order
     * independently within each pipeline. A single cursor resumes the exact cell. */
    fun cell(seed:Long,index:Int):Cell {
        require(index in 0 until totalAttempts)
        if(failedOnly)return retryCells[index]
        if(quick){
            val armIndex=index/pipelines.size
            val order=if(armIndex%2==0) pipelines else pipelines.asReversed()
            return Cell(0,order[index%pipelines.size],PlanVTransportSchedule.block(seed,arms,0)[armIndex])
        }
        val block=index/(arms.size*pipelines.size)
        val within=index%(arms.size*pipelines.size)
        val order=if(block%2==0) pipelines else pipelines.asReversed()
        return Cell(block,order[within/arms.size],PlanVTransportSchedule.block(seed,arms,block)[within%arms.size])
    }
    init {
        require(pipeline == PlanRProductionProfile.STANDARD || pipeline == PlanRProductionProfile.PROGRESSIVE_NATIVE)
        require(candidate != reference)
        require(!bothPipelines || candidate == null)
        require(!quick || bothPipelines)
        require(!failedOnly || (quick && bothPipelines))
        require(!focused || (candidate == null && pipeline == PlanRProductionProfile.STANDARD && !bothPipelines && !quick && !failedOnly))
    }
}

/** A finite session's validated duration is authoritative; transient UI duration
 * can be zero during Media3 timeline replacement. Never silently seek to a different anchor. */
internal object PlanVTransportAnchor {
    fun exact(targetMs:Long,sessionDurationUs:Long):Long? =
        targetMs.takeIf { it>=0L && sessionDurationUs>0L && it<sessionDurationUs/1000L }
}

internal object PlanVTransportRunPolicy {
    /** A completed failure is a measured attempt; interrupted work retains
     * its cursor. Only an individually over-budget arm advances on a pause. */
    fun advanceAfterIssue(stop:Boolean,reason:String,bytes:Long,limit:Long):Boolean =
        !stop || (reason=="CHUNK_BUDGET_REACHED" && bytes>=limit)

    /** Do not begin another focused cell unless its bounded measured phases fit
     * before admission closes. Provider setup, cleanup and export remain separately
     * disclosed and are not claimed to be hard bounded by this policy. */
    fun mayAdmitFocusedCell(elapsedMs:Long, admissionMs:Long, startupMs:Long, motionMs:Long, steadyMs:Long):Boolean {
        if(elapsedMs < 0 || admissionMs < 0 || startupMs < 0 || motionMs < 0 || steadyMs < 0) return false
        val required=2 * startupMs + 2 * motionMs + steadyMs
        return elapsedMs <= admissionMs && required <= admissionMs - elapsedMs
    }

    fun ownsPlayback(shown:Boolean,playing:Boolean,casting:Boolean,pip:Boolean,external:Boolean,live:Boolean,
                     singleDecoder:Boolean,observedSeek:Long,expectedSeek:Long):Boolean =
        shown && playing && !casting && !pip && !external && !live && singleDecoder && observedSeek==expectedSeek
    fun mayRestore(dispatched:Boolean,owns:Boolean,configurationMatches:Boolean,networkMatches:Boolean,thermal:Int,severe:Int,withinDeadline:Boolean=true):Boolean =
        withinDeadline && dispatched && owns && configurationMatches && networkMatches && thermal in 0 until severe

    enum class Recovery { KEEP, WAIT, REBUILD }
    fun recovery(ready:Boolean,preparing:Boolean,pendingReaders:Long,forceStandard:Boolean=false):Recovery = when {
        preparing -> Recovery.WAIT
        ready && pendingReaders==0L && !forceStandard -> Recovery.KEEP
        else -> Recovery.REBUILD
    }
    fun thermalStop(initial:Int,current:Int,quick:Boolean,severe:Int=PowerManager.THERMAL_STATUS_SEVERE):String? = when {
        current>=severe || initial>=severe -> "THERMAL_SEVERE"
        current<0 || initial<0 -> "THERMAL_UNAVAILABLE"
        !quick && current!=initial -> "THERMAL_CHANGED"
        else -> null
    }
}
internal object PlanVTransportComparison {
    private const val BUDGET = 512L * 1024L * 1024L
    private const val METERED_BUDGET = 96L * 1024L * 1024L
    private data class Issue(val reason:String,val stop:Boolean=false)
    private data class Stage(val value:JSONObject?=null,val issue:Issue?=null)
    private fun failed(reason:String)=Stage(issue=Issue(reason))
    private fun time() = SystemClock.elapsedRealtime()

    private fun configuration(app: AppState): String = listOf(
        app.tiles.map { listOf(it.contentId,it.channel.channelId,it.feed.sourceStream.profileLabel,
            it.feed.sourceStream.requestedPlatform,it.audible,app.settings.videoQualityForFeed(it.feed.sourceStream.profileLabel)) },
        app.layoutMode,app.mapMode,app.towerOpen,app.settings.subtitles,app.settings.captionLanguage,
        app.settings.commentary,app.mutedAll,app.settings.platform,app.settings.softwareDrm,app.settings.nativeRustStitching,
        app.settings.clearSceneSurfaceExperiment,app.settings.independentTextureLatch,
        app.settings.overlayRendererMode,app.settings.overlayPerformanceHints,app.settings.clearSceneOwnerReuseExperiment,
        app.settings.planJSelection.canonicalized().id,
        app.settings.planJSelection.canonicalized().vector,app.rustMapPoseEnabled,app.rustSelectionShadowEnabled,app.rustSelectionCandidateEnabled,app.rustArchiveSchedulerShadowEnabled,app.rustArchiveCacheCandidateEnabled,app.rustArchiveLaneCandidateEnabled,
        app.settings.descriptorOnlyClearTrial,app.playbackSpeed
    ).joinToString("|")
    private fun route(app: AppState): String? {
        val owner = app.benchmarkPlaybackOwner ?: return null
        val format = owner.player.videoFormat ?: return null
        if (app.tiles.size != 1 && owner.archiveSceneSession == null || format.width <= 0 || format.height <= 0) return null
        val feeds = app.tiles.map {
            val label = it.feed.sourceStream.profileLabel
            val size = app.actualSourceRendition(label) ?: return null
            if (size.first <= 0 || size.second <= 0) return null
            "$label=${size.first}x${size.second}"
        }
        return listOf(if(app.tiles.size==1)"DIRECT" else "CLEAR_FINITE", format.sampleMimeType, format.codecs,
            format.width,format.height,format.frameRate,format.bitrate,format.drmInitData!=null,owner.planSOutputPath(),feeds).joinToString("|")
    }

    suspend fun run(app: AppState, view: View, config: PlanVTransportConfig, stopped: ()->Boolean,
                    status:(String)->Unit, save:(Context,Long,JSONObject,String)->Unit) {
        val context=view.context.applicationContext
        val original=app.castFramePositionMs
        val replayDuration=app.benchmarkPlaybackOwner?.archiveSceneSession?.durationUs?.div(1000L)
            ?: app.durationMs
        val inputs=configuration(app)
        val network=PlanSProgressiveNetwork.observe(context)
        val cm=context.getSystemService(android.net.ConnectivityManager::class.java)
        PlanRMediaTransport.configure(context)
        val networkEpoch=DefaultNetworkEpoch.snapshot().generation
        val proxy=TransportProxyScope.observe(cm)
        val power=context.getSystemService(PowerManager::class.java)
        val metered=cm?.isActiveNetworkMetered ?: true
        val byteLimit=if(config.quick)Long.MAX_VALUE else if(metered)METERED_BUDGET else BUDGET
        val bytes=AtomicLong()
        val singleFeed=app.tiles.size==1
        val started=time()
        val hardDeadline=started+if(config.focused)30L*60_000L else config.chunkMs+90_000L
        fun exportDeadline(forSummary:Boolean):Long = minOf(if(forSummary)hardDeadline else started+config.chunkMs,time()+10_000L)
        val uid=Process.myUid()
        val uidBytesAtStart=android.net.TrafficStats.getUidRxBytes(uid)
        fun receivedBytes():Long {
            val current=android.net.TrafficStats.getUidRxBytes(uid)
            return if(uidBytesAtStart>=0 && current>=uidBytesAtStart)maxOf(bytes.get(),current-uidBytesAtStart) else bytes.get()
        }
        val thermalAtStart=power?.currentThermalStatus ?: -1
        val fingerprint=PlanVTransportSchedule.digest(listOf(BuildConfig.SOURCE_SHA,Build.FINGERPRINT,inputs,network.transport,
            cm?.activeNetwork?.networkHandle,proxy.checkpointIdentity(),if(config.quick || !app.settings.thermalPlaybackAdaptation)"THERMAL_TRACKED_PER_CELL" else thermalAtStart,if(config.bothPipelines)config.pipelines else config.pipeline,config.arms,config.blocks,config.campaign,config.bodyIdentity,if(config.failedOnly)"FIVE_RETRY_V1" else "FULL").joinToString("|").toByteArray())
        val prefs=context.getSharedPreferences("plan-v-media-transport",Context.MODE_PRIVATE)
        val savedKey="checkpoint-$fingerprint"
        withContext(Dispatchers.IO) {
            // Adopt a fully sealed transaction even if the process died before
            // its cursor and pending-export receipt reached preferences.
            for(path in context.filesDir.listFiles().orEmpty().filter { it.name.matches(Regex("plan-v-transport-[0-9]+-[0-9]+\\.json")) }) {
                val atomic=android.util.AtomicFile(path)
                val envelope=JSONObject(atomic.readFully().toString(Charsets.UTF_8))
                if(envelope.optString("kind")!="MEDIA_TRANSPORT_SEALED_ATTEMPT") continue // legacy pending export
                val key="checkpoint-"+envelope.getString("fingerprint")
                val before=JSONObject(checkNotNull(prefs.getString(key,null)))
                if(PlanVTransportSealedAttempt.alreadyDelivered(before,envelope,path.name)) { atomic.delete();continue }
                val after=PlanVTransportSealedAttempt.recover(before,envelope,path.name)
                check(prefs.edit().putString(key,after.toString()).commit())
            }
        }
        val checkpoint=withContext(Dispatchers.IO){
            prefs.getString(savedKey,null)?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?.takeIf { it.optString("fingerprint")==fingerprint && (!it.optBoolean("allAttempted") || it.has("pendingExport")) }
                ?: JSONObject().put("fingerprint",fingerprint).put("run",System.currentTimeMillis())
                    .put("seed",java.security.SecureRandom().nextLong()).put("salt",UUID.randomUUID().toString())
                    .put("anchor",minOf(3_600_000L,(replayDuration-90_000L).coerceAtLeast(0L)))
                    .put("cursor",0).put("summaries",JSONArray()).also {
                        check(prefs.edit().putString(savedKey,it.toString()).commit())
                    }
        }
        val id=checkpoint.getLong("run")
        val seed=checkpoint.getLong("seed")
        val anchor=checkpoint.getLong("anchor")
        val summaries=checkpoint.getJSONArray("summaries")
        val total=config.totalAttempts
        var outcome="ALL_ATTEMPTS_RECORDED"
        var restored=false
        var ownsPlayback=false
        var lastSeekDispatch=app.benchmarkSeekDispatch
        var nextNetworkCheck=0L
        fun stillOwnsPlayback()=PlanVTransportRunPolicy.ownsPlayback(view.isShown,app.playing,app.castingActive,
            app.inPip,app.externalDisplayActive,app.isLive,app.decoderMode.name=="SINGLE",app.benchmarkSeekDispatch,lastSeekDispatch)
        // Expected conditions are values, not exceptions crossing the
        // Android main dispatcher. Samsung ART aborted on a pending Stop.
        var cellThermalStart=thermalAtStart
        var cellThermalMax=thermalAtStart
        var cellThermalChanged=false
        fun observeThermal():Int {
            val current=power?.currentThermalStatus ?: -1
            cellThermalMax=maxOf(cellThermalMax,current)
            if(current!=cellThermalStart)cellThermalChanged=true
            return current
        }
        fun guard():Issue? {
            if (stopped() || !app.settings.diagnosticLogging || !DiagnosticLogs.recording) return Issue("STOPPED",true)
            if (!stillOwnsPlayback()) return Issue("WORKLOAD_CHANGED",true)
            val now=time()
            if(now-started >= config.chunkMs) return Issue(if(config.quick)"QUICK_TIME_LIMIT" else "CHUNK_BUDGET_REACHED",true)
            if(bytes.get()>=byteLimit) return Issue("CHUNK_BUDGET_REACHED",true)
            if(now>=nextNetworkCheck){
                nextNetworkCheck=now+500
                if(receivedBytes()>=byteLimit)return Issue("CHUNK_BUDGET_REACHED",true)
                if(configuration(app)!=inputs)return Issue("WORKLOAD_CHANGED",true)
                if(!network.validated || PlanSProgressiveNetwork.observe(context)!=network ||
                    DefaultNetworkEpoch.snapshot().generation!=networkEpoch)return Issue("NETWORK_CHANGED",true)
                if(TransportProxyScope.observe(cm)!=proxy)return Issue("PROXY_CHANGED",true)
                val thermalNow = observeThermal()
                if (app.settings.thermalPlaybackAdaptation) {
                    PlanVTransportRunPolicy.thermalStop(thermalAtStart,thermalNow,config.quick)?.let{return Issue(it,true)}
                }
            }
            return null
        }
        var timeoutEvidence:JSONObject?=null
        suspend fun await(maximum:Long, stage:String, failure:()->String?={null}, predicate:()->Boolean):Issue? {
            val deadline=time()+maximum
            while(true){
                guard()?.let{return it}
                failure()?.let{return Issue(it)}
                if(predicate())return null
                if(time()>=deadline){
                    timeoutEvidence=app.planRObservationFields(false).put("stage",stage).put("deadlineMs",maximum)
                    return Issue(stage+"_TIMEOUT")
                }
                delay(40)
            }
        }
        suspend fun restart(target:Long,startupMs:Long=config.startupMs,stage:String="CANDIDATE_STARTUP"): Stage {
            guard()?.let{return Stage(issue=it)}
            val owner=app.benchmarkPlaybackOwner ?: return failed("NO_INITIAL_OWNER")
            val serial=owner.planRFirstFrameSerial
            val generation=app.planRHostGeneration
            val cacheBefore=app.planRObservationFields().optJSONObject("finiteReplayCacheLifetimeTotals")
            val dispatch=time()
            if(!app.restartPlanRPlayback(target,fixedTransportAnchor=true))return failed("RESTART_NOT_ADMITTED")
            ownsPlayback=true
            lastSeekDispatch=app.benchmarkSeekDispatch
            if(app.benchmarkSeekTargetMs!=target)return failed("ANCHOR_DISPATCH_MISMATCH")
            val startupIssue=await(startupMs,stage,failure={
                val active=app.benchmarkPlaybackOwner
                val trial=PlanRProduction.current
                if (!app.planRPreparationActive && (trial?.terminalStartupFailure!=null || active?.player?.playerError!=null))
                    "PLAYBACK_PREPARATION_FAILED" else null
            }){
                val active=app.benchmarkPlaybackOwner
                active!=null && app.planRScenarioPlaybackReady(app.tiles.size) && active.planRFirstFrameAtMs>=dispatch &&
                    PlanSTransitionEvidence.positionMatches(target,app.castFramePositionMs,time()-dispatch) &&
                    if(app.tiles.size==1)active===owner && active.planRFirstFrameSerial>serial
                    else app.planRHostGeneration>generation && active.planRFirstFrameAtMs>=app.planRHostInstalledAtMs
            }
            if(startupIssue!=null)return Stage(issue=startupIssue)
            val active=app.benchmarkPlaybackOwner ?: return failed("NO_READY_OWNER")
            val codecMs=active.planRFirstFrameAtMs-dispatch
            val firstPosition=app.castFramePositionMs
            val rendered=active.player.videoDecoderCounters?.renderedOutputBufferCount
            val motionIssue=await(config.motionMs,"ADVANCING_CODEC"){app.benchmarkPlaybackOwner===active && app.castFramePositionMs>firstPosition &&
                rendered!=null && (active.player.videoDecoderCounters?.renderedOutputBufferCount ?: -1)>rendered}
            if(motionIssue!=null)return Stage(issue=motionIssue)
            val output=app.planRObservationFields()
            val cacheAfter=output.optJSONObject("finiteReplayCacheLifetimeTotals")
            val deltas=JSONObject()
            for(key in listOf("INIT_HIT","PLAYLIST_HIT","FRAGMENT_HIT","WARMED_INIT_USED","WARMED_PLAYLIST_USED")) {
                if(cacheBefore!=null && cacheAfter!=null) deltas.put(key,cacheAfter.optLong(key)-cacheBefore.optLong(key))
            }
            return Stage(value=JSONObject().put("cacheUseDelta",deltas).put("dispatchAtMs",dispatch).put("codecFirstFrameMs",codecMs)
                .put("advancingCodecObservedMs",time()-dispatch).put("geometry",app.planSVisualEvidence().verdict.name)
                .put("output",output).put("physicalCorrectMovingPictureMs",JSONObject.NULL))
        }

        fun incumbentReady()=app.planRScenarioPlaybackReady(app.tiles.size,allowRetainedDiagnosticFailure=true)
        suspend fun recoverAfterAttempt(attempt:PlanVTransportAttempt):Issue? {
            // A reader may be held by Media3 until the host is replaced; waiting for
            // it before replacing the owner can deadlock the campaign. No new trial
            // is admitted until ordinary recovery and reader retirement complete.
            val grace=time()+config.recoveryWaitMs
            while(time()<grace && (!incumbentReady() || app.planRPreparationActive)){
                guard()?.let{return it}
                delay(100)
            }
            val action=PlanVTransportRunPolicy.recovery(incumbentReady(),app.planRPreparationActive,attempt.unfinished(),!config.quick)
            when(action){
                PlanVTransportRunPolicy.Recovery.KEEP -> return null
                PlanVTransportRunPolicy.Recovery.WAIT -> return Issue("RECOVERY_PREPARATION_STILL_ACTIVE",true)
                PlanVTransportRunPolicy.Recovery.REBUILD -> {
                    status("Media transports · recovering standard replay")
                    restart(anchor,config.recoveryStartupMs,"RECOVERY_STARTUP").issue?.let{return Issue("RECOVERY_"+it.reason,true)}
                    val end=time()+10_000L
                    while(attempt.unfinished()>0 && time()<end){
                        guard()?.let{return it}
                        delay(50)
                    }
                    if(attempt.unfinished()>0)return Issue("RECOVERY_READER_RETIREMENT_UNVERIFIED",true)
                    return null
                }
            }
        }

        fun exportPending(originKey:String, origin:JSONObject) {
            val name=origin.optString("pendingExport", "")
            if(name.isEmpty()) return
            val originRun=origin.getLong("run")
            val index=origin.getInt("pendingExportIndex")
            check(name=="plan-v-transport-$originRun-$index.json")
            val file=android.util.AtomicFile(java.io.File(context.filesDir,name))
            val sealed=JSONObject(file.readFully().toString(Charsets.UTF_8))
            val record=if(sealed.optString("kind")=="MEDIA_TRANSPORT_SEALED_ATTEMPT") sealed.getJSONObject("record") else sealed
            check(record.getLong("run")==originRun)
            val exported=PlanVExportWorker.process.execute(exportDeadline(false)) {
                if(!PlanVTransportAttemptExport.alreadySaved(context,originRun,index,record))
                    save(context,originRun,record,"-transport-${index+1}")
            }
            check(exported==PlanVExportWorker.Result.COMPLETE) { "Transport export $exported; sealed receipt retained" }
            origin.remove("pendingExport");origin.remove("pendingExportIndex")
            check(prefs.edit().putString(originKey,origin.toString()).commit())
            file.delete()
        }

        fun recoverPendingExports() {
            // Fingerprints can change with network, configuration or thermal state.
            // Discover every sealed record, not just the current campaign key.
            for((key,origin) in PlanVTransportPendingExports.find(prefs.all,savedKey,checkpoint))
                exportPending(key,origin)
        }

        suspend fun checkpointAttempt(index:Int, pipeline:PlanRProductionProfile, row:JSONObject, summary:JSONObject, advance:Boolean) {
            withContext(NonCancellable+Dispatchers.IO) {
                val record=JSONObject().put("schema",1).put("kind","MEDIA_TRANSPORT_ATTEMPT").put("run",id)
                    .put("seed",seed).put("sourceSha",BuildConfig.SOURCE_SHA).put("device",Build.FINGERPRINT)
                    .put("network",network.json()).put("osProxyScope",proxy.mode.name).put("pipeline",pipeline.name).put("anchorMs",anchor)
                    .put("inputsDigest",fingerprint).put("quickScreening",config.quick).put("failedOnly",config.failedOnly).put("steadyTargetMs",config.steadyMs).put("attempt",row)
                // Seal the complete record privately before advancing the cursor. A
                // failed Downloads export must not replay a completed media cell.
                val name="plan-v-transport-$id-$index.json"
                val after=JSONObject(checkpoint.toString())
                if(advance){after.getJSONArray("summaries").put(summary);after.put("cursor",index+1).put("allAttempted",index+1==total)}
                after.put("pendingExport",name).put("pendingExportIndex",index)
                val envelope=JSONObject().put("kind","MEDIA_TRANSPORT_SEALED_ATTEMPT").put("run",id)
                    .put("index",index).put("fingerprint",fingerprint).put("advance",advance)
                    .put("checkpointAfter",after).put("record",record)
                val file=android.util.AtomicFile(java.io.File(context.filesDir,name))
                val stream=file.startWrite()
                try { stream.write(envelope.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
                catch(error:Exception){file.failWrite(stream);throw error}
                if(advance){summaries.put(summary);checkpoint.put("cursor",index+1).put("allAttempted",index+1==total)}
                checkpoint.put("pendingExport",name).put("pendingExportIndex",index)
                check(prefs.edit().putString(savedKey,checkpoint.toString()).commit())
                exportPending(savedKey,checkpoint)
            }
        }

        try {
            // Retry a sealed export before admitting any further playback work.
            withContext(Dispatchers.IO) { recoverPendingExports() }
            if(!proxy.comparable){outcome="UNMATCHED_ANDROID_PROXY_SCOPE";return}
            if(!network.validated || (app.tiles.size!=1 && app.benchmarkPlaybackOwner?.archiveSceneSession==null))
                {outcome="UNSUPPORTED_ROUTE";return}
            // Every arm starts with the same ordinary incumbent at the same anchor. The
            // preceding arm's active source is retired before measuring the next cold pool.
            // The incumbent is already playing. Skip an unmeasured full
            // rebuild before the first candidate; require its actual readiness.
            await(config.startupMs,"INCUMBENT_READINESS"){app.planRScenarioPlaybackReady(app.tiles.size)}?.let{outcome=it.reason;return}
            campaign@ for(index in checkpoint.getInt("cursor") until total){
                guard()?.let{outcome=it.reason;return}
                if(config.focused && !PlanVTransportRunPolicy.mayAdmitFocusedCell(
                        time()-started,config.chunkMs,config.startupMs,config.motionMs,config.steadyMs)) {
                    outcome="INSUFFICIENT_CELL_BUDGET";return
                }
                cellThermalStart=power?.currentThermalStatus ?: -1
                cellThermalMax=cellThermalStart
                cellThermalChanged=false
                val (block,pipeline,arm)=config.cell(seed,index)
                status("Compare media transports · ${pipeline.title} · block ${block+1}/${config.blocks} · ${arm.name} · ${index+1}/$total")
                val attempt=PlanVTransportAttempt(block,arm,index,seed,checkpoint.getString("salt"),bytes,config.bodyIdentity)
                val trial=PlanRProduction.compare(pipeline,attempt)
                timeoutEvidence=null
                val row=JSONObject()
                val summary=JSONObject().put("block",block).put("arm",arm.name).put("pipeline",pipeline.name)
                var advance=true
                var stopAfterAttempt:Issue?=null
                val bytesAtAdmission=receivedBytes()
                fun recordIssue(issue:Issue){
                    if(issue.stop){
                        advance=PlanVTransportRunPolicy.advanceAfterIssue(true,issue.reason,receivedBytes()-bytesAtAdmission,byteLimit)
                        stopAfterAttempt=issue
                    }
                    summary.put("result",if(issue.stop&&advance)"ONE_ATTEMPT_EXCEEDS_DATA_BUDGET" else issue.reason)
                    row.put("timeoutEvidence",timeoutEvidence?:JSONObject.NULL)
                }
                try {
                    run attemptWork@ {
                    PlanRMediaTransport.configure(context)
                    val setup=time()
                    val ready=withContext(Dispatchers.IO){
                        PlanRMediaTransport.beginComparison(trial)
                        when {
                            arm.profile.rustProtocol>0 -> {
                                attempt.providerVersion="reqwest 0.13.2"
                                PlanRMediaTransport.prepareNative(arm.profile)
                            }
                            arm.profile.cronet -> PlanRMediaTransport.prepareHttp3(context)
                            else -> {attempt.providerVersion=okhttp3.OkHttp.VERSION;true}
                        }
                    }
                    row.put("providerSetupMs",time()-setup)
                    if(!ready){recordIssue(Issue("PROVIDER_UNAVAILABLE"));return@attemptWork}
                    attempt.phase=PlanVTransportAttempt.Phase.COLD_START
                    val cold=restart(anchor)
                    cold.issue?.let{recordIssue(it);return@attemptWork}
                    row.put("cold",cold.value)
                    if(configuration(app)!=inputs){recordIssue(Issue("WORKLOAD_CHANGED",true));return@attemptWork}
                    val coldRoute=route(app)
                    if(coldRoute==null){recordIssue(Issue("UNVERIFIED_SOURCE_ROUTE"));return@attemptWork}
                    attempt.startWarmSource()
                    row.put("unfinishedAtWarmStart",attempt.unfinished())
                    val warm=restart(anchor)
                    warm.issue?.let{recordIssue(it);return@attemptWork}
                    row.put("warm",warm.value)
                    if(route(app)!=coldRoute){recordIssue(Issue("RENDITION_CHANGED"));return@attemptWork}
                    attempt.phase=PlanVTransportAttempt.Phase.STEADY
                    val measured=steady(app,coldRoute,config.steadyMs,::guard)
                    measured.issue?.let{recordIssue(it);return@attemptWork}
                    val steady=checkNotNull(measured.value)
                    row.put("steady",steady)
                    summary.put("route",coldRoute).put("result","OBSERVED")
                    summary.put("coldMotionMs",row.getJSONObject("cold").getLong("advancingCodecObservedMs"))
                        .put("warmMotionMs",row.getJSONObject("warm").getLong("advancingCodecObservedMs"))
                        .put("steadyPssKiB",steady.getInt("pssEndKiB"))
                        .put("coldCodecMs",row.getJSONObject("cold").getLong("codecFirstFrameMs"))
                        .put("warmCodecMs",row.getJSONObject("warm").getLong("codecFirstFrameMs"))
                        .put("cpuMs",steady.getLong("cpuMs")).put("steadyDurationMs",steady.getLong("durationMs")).put("bufferingMs",steady.getLong("bufferingMs"))
                        .put("dropped",steady.getInt("dropped"))
                    }
                }
                catch(c:CancellationException){advance=false;summary.put("result","CANCELLED");throw c}
                catch(e:Exception){summary.put("result","FAILED_${e.javaClass.simpleName}")}
                finally {
                    attempt.seal()
                    val cellThermalEnd=observeThermal()
                    summary.put("thermalPlaybackAdaptation",app.settings.thermalPlaybackAdaptation).put("thermalStart",cellThermalStart).put("thermalEnd",cellThermalEnd)
                        .put("thermalMax",cellThermalMax).put("thermalChanged",cellThermalChanged)
                    PlanRProduction.reset()
                    withContext(NonCancellable+Dispatchers.IO){
                        val end=time()+2_000
                        while(attempt.unfinished()>0 && time()<end)delay(25)
                        row.put("unfinishedAtSeal",attempt.unfinished())
                        summary.put("unfinishedAtSeal",attempt.unfinished())
                        row.put("transportCounters",trial.snapshot())
                        PlanRMediaTransport.retireComparison()
                        val evidence=attempt.snapshot()
                        val groups=evidence.getJSONArray("fetchGroups")
                        val poolSeeded=evidence.getJSONObject("phases").getJSONObject("COLD_START").getBoolean("qualified")
                        row.put("warmPoolSeededByQualifiedColdRequest",poolSeeded)
                        for ((phase,key) in listOf("COLD_START" to "cold","WARM_START" to "warm","STEADY" to "steady")) {
                            val matchingGroups=(0 until groups.length()).map { groups.getJSONObject(it) }
                                .filter { it.getBoolean("foreground") && it.getString("phase")==phase }
                                .map { listOf(it.getInt("segment"),it.getInt("workers"),it.getJSONArray("submissionOrder"),
                                    it.getInt("sourceHits")).joinToString(":") }.sorted()
                            val sample=evidence.getJSONObject("phases").getJSONObject(phase)
                            val cache=row.optJSONObject(key)?.optJSONObject("cacheUseDelta")
                            val cacheIdentity=if(cache==null)"" else listOf("INIT_HIT","PLAYLIST_HIT","FRAGMENT_HIT",
                                "WARMED_INIT_USED","WARMED_PLAYLIST_USED").joinToString(","){cache.optLong(it,-1).toString()}
                            summary.put("${key}Qualified",sample.getBoolean("qualified") && (key!="warm" || poolSeeded) && (singleFeed || matchingGroups.isNotEmpty()))
                                .put("${key}EntityProof",sample.getBoolean("strongEntityProof"))
                                .put("${key}Protocols",sample.getJSONArray("actualProtocols"))
                                .put("${key}RetiredOptionalCount",sample.getInt("retiredOptionalCount"))
                                .put("${key}RetiredOptionalCohort",sample.getString("retiredOptionalCohort"))
                                .put("${key}Cohort",sample.get("resourceCohort")).put("${key}Groups",matchingGroups.joinToString("|")+"|"+cacheIdentity)
                        }
                        row.put("summary",summary).put("requestEvidence",evidence)
                    }
                    checkpointAttempt(index,pipeline,row,summary,advance)
                }
                stopAfterAttempt?.let{outcome=it.reason;return}
                if(index+1<total){
                    recoverAfterAttempt(attempt)?.let{outcome=it.reason;return}
                }
            }
        }catch(c:CancellationException){outcome="CANCELLED";throw c}
        catch(error:Exception){outcome="FAILED_"+error.javaClass.simpleName;android.util.Log.w("PitwallPlanR","TRANSPORT_CAMPAIGN_FAILED type=${error.javaClass.simpleName}")}
        finally{
            PlanRProduction.reset()
            var restorationFailure:String?=null
            var summarySaved=false
            withContext(NonCancellable){
                try {
                withContext(Dispatchers.IO){PlanRMediaTransport.retireComparison()}
                fun mayRestore():Boolean {
                    if(!ownsPlayback || !stillOwnsPlayback() || configuration(app)!=inputs)return false
                    return PlanVTransportRunPolicy.mayRestore(true,true,true,
                        PlanSProgressiveNetwork.observe(context)==network && DefaultNetworkEpoch.snapshot().generation==networkEpoch &&
                            TransportProxyScope.observe(cm)==proxy,app.playbackThermalStatus,PowerManager.THERMAL_STATUS_SEVERE,
                        withinDeadline=time()<hardDeadline)
                }
                val waitUntil=minOf(time()+20_000,hardDeadline)
                while((app.planRPreparationActive || !incumbentReady()) && time()<waitUntil && mayRestore())delay(100)
                val previousHost=app.planRHostGeneration
                val previousFrame=app.benchmarkPlaybackOwner?.planRFirstFrameSerial ?: -1
                val dispatched=time()
                if(mayRestore() && !app.planRPreparationActive && app.restartPlanRPlayback(original,fixedTransportAnchor=true)){
                    val deadline=minOf(dispatched+60_000L,started+config.chunkMs+90_000L,hardDeadline)
                    lastSeekDispatch=app.benchmarkSeekDispatch
                    while(mayRestore() && time()<deadline){
                        val active=app.benchmarkPlaybackOwner
                        val newOwner=if(singleFeed)(active?.planRFirstFrameSerial ?: -1)>previousFrame else app.planRHostGeneration>previousHost
                        if(newOwner && active!=null && active.planRFirstFrameAtMs>=dispatched &&
                            app.planRScenarioPlaybackReady(app.tiles.size) && app.planRSeekClockMatches(original)){
                            restored=true;break
                        }
                        delay(50)
                    }
                }
                if(!restored && restorationFailure==null)restorationFailure=when {
                    !ownsPlayback -> "NO_RESTART_DISPATCHED"
                    !mayRestore() -> "OWNERSHIP_NETWORK_OR_THERMAL_CHANGED"
                    app.planRPreparationActive -> "PREPARATION_STILL_ACTIVE"
                    else -> "RESTORE_READINESS_UNVERIFIED"
                }
                }catch(error:Exception){
                    restorationFailure=error.javaClass.simpleName
                    android.util.Log.w("PitwallPlanR","TRANSPORT_RESTORATION_FAILED reason=$restorationFailure")
                }
                try {
                withContext(Dispatchers.IO){
                    val report=JSONObject().put("schema",1).put("kind","MEDIA_TRANSPORT_CROSSOVER")
                        .put("run",id).put("sourceSha",BuildConfig.SOURCE_SHA).put("seed",seed).put("device",Build.FINGERPRINT)
                        .put("pipeline",if(config.bothPipelines)"BOTH" else config.pipeline.name)
                        .put("pipelines",JSONArray(config.pipelines.map{it.name})).put("network",network.json()).put("osProxyScope",proxy.mode.name).put("anchorMs",anchor)
                        .put("scheduled",total).put("completedAttempts",summaries.length()).put("summaries",summaries)
                        .put("paired",PlanVTransportComparisonResults.compare(summaries,config))
                        .put("chunkObservedReceiveBytes",receivedBytes()).put("uidReceiveCounterSupported",uidBytesAtStart>=0)
                        .put("chunkBytes",bytes.get()).put("chunkByteStopThreshold",if(config.quick)JSONObject.NULL else byteLimit).put("chunkMs",time()-started)
                        .put("campaign",config.campaign.name).put("campaignLabel",config.label).put("bodyIdentityOptIn",config.bodyIdentity)
                        .put("quickScreening",config.quick).put("failedOnly",config.failedOnly).put("steadyTargetMs",config.steadyMs).put("timeLimitMs",config.chunkMs)
                        .put("repetitionScope",if(config.focused)"THREE_SCREENING_BLOCKS_NOT_STATISTICAL_CONFIRMATION" else if(config.quick)"SINGLE_SCREENING_SAMPLE_PER_CELL_NOT_STATISTICAL_CONFIRMATION" else "REPEATED_BLOCKS")
                        .put("status",outcome).put("timeoutEvidence",timeoutEvidence?:JSONObject.NULL).put("originalPlaybackRestored",restored).put("restorationFailure",restorationFailure?:JSONObject.NULL)
                        .put("coldScope","NEW_APP_POOL_ONLY").put("physicalAcceptance","UNVERIFIED")
                    val exported=PlanVExportWorker.process.execute(exportDeadline(true)) {
                        save(context,id,report,"-transport-summary-${System.currentTimeMillis()}")
                    }
                    summarySaved=exported==PlanVExportWorker.Result.COMPLETE
                }
                }catch(error:Exception){
                    android.util.Log.w("PitwallPlanR","TRANSPORT_SUMMARY_EXPORT_FAILED type=${error.javaClass.simpleName}")
                }
            }
            status("Media transports · $outcome · ${summaries.length()}/$total attempts · ${if(restored)"replay restored" else "restoration unverified"}${if(summarySaved)"" else " · summary export failed"}")
        }
    }

    private suspend fun steady(app: AppState, expectedRoute:String, windowMs:Long, guard:()->Issue?): Stage {
        val owner=app.benchmarkPlaybackOwner ?: return failed("NO_STEADY_OWNER")
        val before=app.planRObservationFields()
        val counters=owner.player.videoDecoderCounters
        val rendered=counters?.renderedOutputBufferCount ?: -1
        val dropped=counters?.droppedBufferCount ?: -1
        val pssBefore=withContext(Dispatchers.IO){Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss}
        guard()?.let{return Stage(issue=it)}
        val heapBefore=Debug.getNativeHeapAllocatedSize()
        val cpu=Process.getElapsedCpuTime()
        val begin=time()
        var last=begin
        var buffering=owner.buffering
        var bufferingMs=0L
        var nextRouteCheck=begin
        while(time()-begin<windowMs){
            guard()?.let{return Stage(issue=it)}
            val now=time()
            if(buffering)bufferingMs+=now-last
            if(app.planRPreparationActive || app.benchmarkPlaybackOwner!==owner || owner.player.playerError!=null)
                return failed("STEADY_OWNER_OR_PLAYBACK_ERROR")
            if(now>=nextRouteCheck){
                if(route(app)!=expectedRoute)return failed("STEADY_RENDITION_CHANGED")
                nextRouteCheck=now+500
            }
            buffering=owner.buffering;last=now
            delay(100)
        }
        val end=time()
        val cpuMs=Process.getElapsedCpuTime()-cpu
        if(buffering)bufferingMs+=end-last
        val after=app.planRObservationFields()
        val n=owner.player.videoDecoderCounters
        val buffers=if(rendered>=0 && n!=null)n.renderedOutputBufferCount-rendered else -1
        val status=PlanRBenchmarkQualification.playbackStatus(end-begin,after.optLong("positionMs")-before.optLong("positionMs"),buffers,windowMs-1_000L)
        if(status!=null)return failed(status)
        return Stage(value=JSONObject().put("durationMs",end-begin).put("cpuMs",cpuMs).put("bufferingMs",bufferingMs)
            .put("rendered",buffers).put("dropped",if(dropped>=0 && n!=null)n.droppedBufferCount-dropped else -1)
            .put("pssStartKiB",pssBefore).put("pssEndKiB",withContext(Dispatchers.IO){Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss})
            .put("nativeHeapStart",heapBefore).put("nativeHeapEnd",Debug.getNativeHeapAllocatedSize())
            .put("start",before).put("end",after).put("physicalLongestFreezeMs",JSONObject.NULL))
    }
}
