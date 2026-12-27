package app.grandvisor

import app.grandvisor.scene.SceneGraphicsOwners

import app.grandvisor.scene.SelectionSwapEvidence

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import android.view.View
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Real local replay, using the same app, offers, DRM, sources and decoder.
 * One factor at a time. No external URLs, synthetic video, or second player. */
internal object PlanRProductionBenchmark {
    private const val WINDOW_MS=60_000L
    var profile: PlanRProductionProfile
        get() = PlanRBenchmarkRequest.profile
        private set(value) { PlanRBenchmarkRequest.profile = value }
    val request get() = PlanRBenchmarkRequest.request
    var running: Boolean
        get() = PlanRBenchmarkRequest.running
        private set(value) { PlanRBenchmarkRequest.running = value }
    var status by mutableStateOf("Idle")
        private set
    private var stopRequested=false
    private var observeOnly=false
    private var observeWithTrace=false
    private var scenariosOnly=false
    private var progressiveScenarios=false
    private var deviceWindowsOnly=false
    private var overlaySuite:PlanVOverlayConfig?=null
    private var resourceSuite:A4ResourceRun?=null
    internal val collectAvcCpu get() = running && resourceSuite != null
    private var a401Suite=false
    private var pairedPickerSuite=false
    internal val runningPickerReplay get() = a401Suite && running
    var lastA401 by mutableStateOf<String?>(null)
        private set
    private var pickerSuite=false
    private var directPreloadSuite=false
    internal val runningDirectPreloadReplay get() = running && directPreloadSuite
    private var a2Suite=false
    private var a3Suite=false
    private var a3Target:PlanA2AutomaticSchedule.Factor?=null
    private var a3TargetCount=4
    private var a22Suite:PlanA22CampaignMode?=null
    private var a22Resume:JSONObject?=null
    private var campaignExit: CampaignExit? = null

    fun interceptViewerExit(context: android.content.Context, source: CampaignExit.Source): Boolean {
        val exit = campaignExit
        if (!running || !scenariosOnly || a22Suite == null || exit == null) return false
        if (stopRequested) return true
        val confirmed = exit.request(source, SystemClock.elapsedRealtime())
        android.util.Log.i("PitwallPlanR", "CAMPAIGN_EXIT request=$request source=$source confirmed=$confirmed")
        if (confirmed) {
            stop()
        } else {
            val action = if (source == CampaignExit.Source.BACK) "Press Back" else "Tap Close"
            android.widget.Toast.makeText(context, "$action again to stop and save the benchmark",
                android.widget.Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private var campaignLaunch: PlanA22Launch.Attempt? = null
    private var readingCampaignCheckpoint = false
    internal val automaticProfileComparison get()=running&&!observeOnly&&!scenariosOnly

    fun selectManual(app:AppState,value:PlanRProductionProfile){
        if(running||PlanJBenchmarkRequest.running||!app.settings.diagnosticLogging)return
        if(DiagnosticLogs.planJWindowBusy||ShizukuDiagnostics.operationActive){
            status="Finish the existing diagnostic capture first";return
        }
        PlanRProduction.current?.let{android.util.Log.i("PitwallPlanR","PLAN_R_MANUAL_END ${it.snapshot()}")}
        profile=value
        PlanRBenchmarkRequest.prepare = if (value == PlanRProductionProfile.STANDARD) null else ::prepareManualHttp3
        if(value==PlanRProductionProfile.STANDARD){
            PlanRProduction.reset()
            PlanRMediaTransport.retireHttp3()
            PlanRMediaTransport.retireNative()
        }else{
            PlanRProduction.select(value)
            if(!value.cronet)PlanRMediaTransport.retireHttp3()
            if(value.rustProtocol==0)PlanRMediaTransport.retireNative()
        }
        status="Selected: ${value.title}. Applies to new eligible media work; restart replay for a matched startup."
    }
    suspend fun prepareManualHttp3(context:Context){
        val selected=profile
        if(running)return
        PlanRMediaTransport.configure(context)
        if(selected.rustProtocol>0){
            val ready=withContext(Dispatchers.IO){PlanRMediaTransport.prepareNative(selected)}
            if(!running&&profile==selected)status=if(ready)"Native Rust transport ready; actual protocol is recorded" else "Native Rust provider unavailable; fallback is not evidence"
            return
        }
        if(!selected.cronet)return
        val ready=withContext(Dispatchers.IO){PlanRMediaTransport.prepareHttp3(context)}
        if(!running&&profile==selected)
            status=if(ready)"Cronet candidate ready; actual negotiated protocol is recorded" else
                "Cronet provider unavailable; standard transport fallback is not candidate evidence"
    }
    fun disable(){
        PlanRBenchmarkRequest.replayComparison=false
        if(running)stopRequested=true
        PlanSProgressiveDiagnostics.disarm()
        PlanRBenchmarkRequest.prepare=null
        PlanRProduction.reset();profile=PlanRProductionProfile.STANDARD
        PlanRMediaTransport.retireHttp3()
        PlanRMediaTransport.retireNative()
    }
    fun stop(){if(running){stopRequested=true;PlanSProgressiveDiagnostics.disarm();status="Stopping after current safe playback action"}}
    private var transportConfig: PlanVTransportConfig?=null
    fun start(app:AppState)=startReplay(app,null)
    fun startTransport(app:AppState,config:PlanVTransportConfig)=startReplay(app,config)
    fun startAllTransports(app:AppState)=startTransport(app,PlanVTransportConfig(bothPipelines=true,quick=true,failedOnly=true))
    private fun startReplay(app:AppState,config:PlanVTransportConfig?){
        if(running)return
        val reason=when{
            !app.settings.diagnosticLogging||!DiagnosticLogs.recording->"Enable diagnostic logging first"
            PlanJBenchmarkRequest.running||DiagnosticLogs.planJWindowBusy||ShizukuDiagnostics.operationActive->"Finish existing benchmark or trace first"
            app.tiles.isEmpty()||!app.playing->"Start the replay and select feeds first"
            app.isLive||app.tiles.any{it.feed.playerOrNull?.isCurrentMediaItemLive == true}->"Automatic matched startup requires a recorded replay"
            app.tiles.map{it.contentId}.distinct().size!=1->"Choose feeds from the same replay"
            app.durationMs<120_000L->"Choose a replay at least two minutes long"
            app.decoderMode.name!="SINGLE"||app.playbackSpeed!=1f||!app.settings.nativeRustStitching->"Select one decoder, Rust and 1x"
            app.castingActive||app.inPip||app.externalDisplayActive->"Use local full-screen phone or TV playback"
            config!=null && app.tiles.size !in listOf(1,4,8)->"Select one, four or eight feeds for the transport comparison"
            config!=null && app.tiles.size>1 && app.benchmarkPlaybackOwner?.archiveSceneSession==null->"Select an eligible clear finite replay"
            app.planRPreparationActive->"Finish the current playback preparation first"
            else->null
        }
        if(reason!=null){status=reason;return}
        disable();stopRequested=false;running=true
        observeOnly=false;observeWithTrace=false;scenariosOnly=false;progressiveScenarios=false;deviceWindowsOnly=false
        PlanRBenchmarkRequest.replayComparison=true
        transportConfig=config
        status=if(config==null)"Preparing matched production replay" else "Preparing media transport comparison"
        PlanRBenchmarkRequest.launch(::execute);app.layoutSheetOpen=false;app.chromeVisible=false
    }

    /** Explicit real-session matrix. No generated feeds, receiver commands
     * or silently persisted layout/quality changes. Start from one feed so
     * ordinary completion can restore the original selection. */
    fun startScenarios(app:AppState)=startScenarios(app,false)
    fun startProgressiveScenarios(app:AppState)=startScenarios(app,true)
    fun startDeviceWindows(app:AppState)=startScenarios(app,false,true)
    fun startOverlayComparison(app:AppState,config:PlanVOverlayConfig)=startScenarios(app,false,overlay=config)
    fun startA4HudScreen(app:AppState, feeds:Int) {
        val busy=campaignBusyReason()
        if(busy!=null){lastA401=busy;return}
        startOverlayComparison(app,PlanVOverlayConfig(screenFeeds=feeds))
        lastA401=if(running)null else status
    }
    internal fun startResources(app:AppState, mode:A4ResourceRun) {
        val busy=campaignBusyReason()
        if(busy!=null){lastA401=busy;return}
        startScenarios(app,false,picker=true,a401=true,resource=mode)
        lastA401=if(running)null else status
    }

    fun startA401(app:AppState, pairedPicks:Boolean=false) {
        val busy=campaignBusyReason()
        if(busy!=null){lastA401=busy;return}
        startScenarios(app,false,picker=true,a401=true,pairedPicks=pairedPicks)
        lastA401=if(running) null else status
    }
    fun startPickerComparison(app:AppState)=startScenarios(app,false,picker=true)
    fun startDirectPreloadComparison(app: AppState) = startScenarios(app, false, directPreload = true)
    fun startA2(app:AppState)=startScenarios(app,false,a2=true)
    fun startA3(app:AppState,target:PlanA2AutomaticSchedule.Factor?=null,count:Int=4)=
        startScenarios(app,false,a3=true,a3Pair=target,a3Count=count)
    fun startA22(app:AppState,context:Context,mode:PlanA22CampaignMode=PlanA22CampaignMode.COMPLETE) {
        val attempt = PlanA22Launch.Attempt(context,PlanA22Launch.Action.valueOf(mode.name))
        startScenarios(app,false,a3=true,a22=mode,launch=attempt)
    }

    suspend fun resumeA22(app:AppState,context:Context,short:Boolean = false) {
        val action = if (short) PlanA22Launch.Action.QUALIFICATION_REMAINING else PlanA22Launch.Action.REMAINING
        val attempt = PlanA22Launch.Attempt(context,action)
        val busy = campaignBusyReason()
        if (busy != null) {
            PlanA22Launch.record(attempt,PlanA22Launch.Phase.BLOCKED,busy,!readingCampaignCheckpoint)
            return
        }
        val selection = app.tiles.toList()
        val seek = app.benchmarkSeekDispatch
        readingCampaignCheckpoint = true
        val checkpoint = try {
            PlanA22Launch.record(attempt,PlanA22Launch.Phase.CHECKING,"Checking the saved benchmark…")
            PlanA22Zip.awaitTerminalIo(5_000L) { PlanA22Zip.readForResume(attempt.context,short) }
        } catch (cancelled: CancellationException) {
            PlanA22Launch.record(attempt,PlanA22Launch.Phase.BLOCKED,"Benchmark resume cancelled before playback changed.")
            throw cancelled
        } catch (_: Exception) {
            PlanA22Zip.ResumeCheckpoint.Unreadable
        } finally {
            readingCampaignCheckpoint = false
        }
        when (checkpoint) {
            is PlanA22Zip.ResumeCheckpoint.Saved -> {
                val mode = PlanA22CampaignMode.entries.firstOrNull { it.name == checkpoint.report.optString("campaignMode") }
                when {
                    mode == null -> PlanA22Launch.record(attempt, PlanA22Launch.Phase.BLOCKED,
                        "Saved benchmark mode missing or unsupported. Start a complete benchmark.")
                    (mode == PlanA22CampaignMode.QUALIFICATION) != short ->
                        PlanA22Launch.record(attempt, PlanA22Launch.Phase.BLOCKED,
                            "Saved results belong to a different campaign. Start a fresh run.")
                    !PlanA22Resume.recognizedEnvelope(checkpoint.report) ->
                        PlanA22Launch.record(attempt, PlanA22Launch.Phase.BLOCKED,
                            "Saved benchmark has an unsupported schema or missing replay identity. Start a complete benchmark.")
                    app.tiles.toList() != selection || app.benchmarkSeekDispatch != seek ->
                        PlanA22Launch.record(attempt,PlanA22Launch.Phase.BLOCKED,"Playback changed while checking the saved benchmark. Try again.")
                    else -> startScenarios(app,false,a3=true,a22=mode,a22Prior=checkpoint.report,launch=attempt)
                }
            }
            PlanA22Zip.ResumeCheckpoint.Missing -> {
                if (short && app.tiles.toList() == selection && app.benchmarkSeekDispatch == seek)
                    startScenarios(app,false,a3=true,a22=PlanA22CampaignMode.QUALIFICATION,launch=attempt)
                else PlanA22Launch.record(attempt, PlanA22Launch.Phase.BLOCKED,
                    if (short) "Playback changed while checking the saved benchmark. Try again."
                    else "No saved benchmark on this installation. Start a complete benchmark.")
            }
            PlanA22Zip.ResumeCheckpoint.Unreadable -> PlanA22Launch.record(attempt,PlanA22Launch.Phase.BLOCKED,
                "The saved benchmark could not be read. You can start a complete benchmark.")
            null -> PlanA22Launch.record(attempt,PlanA22Launch.Phase.BLOCKED,"Checking the saved benchmark took too long. Try again after storage is idle.")
        }
    }

    private fun campaignBusyReason(): String? = when {
        running -> "A playback benchmark is already running."
        readingCampaignCheckpoint -> "The saved benchmark is already being checked."
        PlanA22Zip.terminalWorkerBusy -> "Wait for the benchmark storage operation to finish."
        else -> null
    }
    private fun startScenarios(app:AppState,progressive:Boolean,deviceWindows:Boolean=false,
                               overlay:PlanVOverlayConfig?=null,picker:Boolean=false,a401:Boolean=false,a2:Boolean=false,a3:Boolean=false,
                               a3Pair:PlanA2AutomaticSchedule.Factor?=null,a3Count:Int=4,a22:PlanA22CampaignMode?=null,
                               a22Prior:JSONObject?=null,launch:PlanA22Launch.Attempt?=null,resource:A4ResourceRun?=null,pairedPicks:Boolean=false,
                               directPreload:Boolean=false){
        val busy = if (launch != null) campaignBusyReason() else if (running) return else null
        if (busy != null && launch != null) {
            PlanA22Launch.record(launch,PlanA22Launch.Phase.BLOCKED,busy,!readingCampaignCheckpoint)
            return
        }
        val overlaySpeed=app.playbackSpeed.takeIf { (overlay!=null || resource!=null) && it in listOf(1f,1.5f) }
        PlanRBenchmarkRequest.overlayComparisonSpeed=overlaySpeed
        val reason=when{
            launch != null && app.playbackThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE ->
                "Device hot. Let it cool before starting the benchmark. Existing progress is preserved."
            app.planA23ReplayProbePreparing->"Wait for the replay player comparison"
            a22==null&&(!app.settings.diagnosticLogging||!DiagnosticLogs.recording)->"Enable diagnostic logging first"
            PlanJBenchmarkRequest.running||DiagnosticLogs.planJWindowBusy||ShizukuDiagnostics.operationActive->"Finish existing benchmark or trace first"
            a22==null && (overlay?.observerFeeds!=null||overlay?.rendererPair!=null||a3) && (app.rustMapPoseEnabled||app.rustSelectionShadowEnabled||app.manualSelectionCandidate||app.rustArchiveSchedulerShadowEnabled||app.rustArchiveCacheCandidateEnabled||app.rustArchiveLaneCandidateEnabled||app.settings.descriptorOnlyClearTrial||app.settings.archiveTimelinePreflightExperiment)->
                "Turn off other experimental playback/map/selection options before the controlled comparison"
            a3&&a22==null&&(app.tiles.size!=1||app.tiles.singleOrNull()?.audible!=true)->"Start with exactly one audible replay feed"
            a3&&a22==null&&(app.mapMode!=MapMode.TRACK||!app.towerOpen)->"Enable the Track map and timing tower for the matched A3 screen"
            overlay?.rendererPair?.needsTower==true&&!app.towerOpen->"Enable the timing tower before comparing tower features"
            overlay?.rendererPair!=null&&app.mapMode!=MapMode.TRACK->"Enable the Track map before comparing renderer features"
            overlay!=null && overlaySpeed==null->"Select 1x or 1.5x for the overlay comparison"
            overlay!=null && app.durationMs<overlay.replayRequiredMs(app.playbackSpeed)->"Choose a longer replay for the selected measurement window"
            a3&&app.playbackSpeed!=1f->"Set playback speed to 1x for the focused A3 comparison"
            !app.playing||app.durationMs<120_000L||app.isLive->"Start a recorded replay"
            app.tiles.firstOrNull()?.let{!app.planRScenarioRouteAllowed(it.contentId)}!=false->"Use local Rust single-decoder playback"
            directPreload && (!app.a5DirectPreloadReplay() || !PlanA401.isMain(app.tiles.singleOrNull()?.channel)) ->
                "Start a clear HEVC replay with F1 Live alone on a phone, before opening MultiView"
            (a401||overlay?.screenFeeds!=null) && !PlanA401.isMain(app.tiles.singleOrNull()?.channel) ->
                "Start with F1 Live as your only feed. This test adds driver onboards only."
            else->app.planRScenarioAdmission(a22!=null)
        }
        if(reason!=null){
            PlanRBenchmarkRequest.overlayComparisonSpeed=null
            status=reason
            if (launch != null) PlanA22Launch.record(launch,PlanA22Launch.Phase.BLOCKED,reason)
            return
        }
        if (a22 == null) disable()
        stopRequested=false;running=true
        observeOnly=false;observeWithTrace=false;scenariosOnly=true;progressiveScenarios=progressive;deviceWindowsOnly=deviceWindows
        resourceSuite=resource
        pairedPickerSuite=pairedPicks
        directPreloadSuite=directPreload
        overlaySuite=overlay;pickerSuite=picker;a401Suite=a401;a2Suite=a2;a3Suite=a3;a3Target=a3Pair;a3TargetCount=a3Count;a22Suite=a22;a22Resume=a22Prior
        campaignExit = a22?.let { CampaignExit() }
        campaignLaunch = launch
        if(progressive)profile=PlanRProductionProfile.PROGRESSIVE_NATIVE
        status=when{directPreload->"Preparing direct camera preload comparison"
            resource!=null->"Preparing "+resource.label
            a401->"Preparing A4-01 feed changes"
            overlay?.screenFeeds!=null->"Preparing map and tower CPU screen"
            a22==PlanA22CampaignMode.QUALIFICATION->"Preparing A3.1 qualification"
            a22!=null->"Preparing Plan A2.2 "+a22.label;a3->"Preparing focused Plan A3 Rust candidate screen";a2->"Preparing automatic Plan A2 Rust screening";progressive->"Preparing automatic progressive Rust playback test"
            deviceWindows->"Preparing matched device windows"
            else->"Preparing real 1/4/8-feed scenario matrix"}
        if (launch != null) PlanA22Launch.record(launch,PlanA22Launch.Phase.STARTING,
            if (a22Prior == null) "Starting the benchmark…" else "Checking replay compatibility…")
        if (launch == null) PlanRBenchmarkRequest.launch(::execute)
        else {
            val selected = app.tiles.toList()
            val seek = app.benchmarkSeekDispatch
            PlanRBenchmarkRequest.launch { owner, view ->
                try {
                    val saved = kotlinx.coroutines.withTimeoutOrNull(5_000L) { launch.startingSaved.await() }
                    when {
                        saved != true -> refuseLaunch(launch, "Could not save the benchmark request. Check available storage.")
                        owner !== app || owner.tiles.toList() != selected || owner.benchmarkSeekDispatch != seek ->
                            refuseLaunch(launch, "Playback changed before the benchmark could start. Try again.")
                        else -> {
                            launch.startLogging(owner.settings)
                            status = "Checking playback and saved progress…"
                            execute(owner,view)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    refuseLaunch(launch, "Viewer closed during benchmark startup. Reopen the replay to retry.")
                    throw cancelled
                } catch (error: Exception) {
                    android.util.Log.e("PitwallPlanR", "Campaign failed request=${launch.id}", error)
                    refuseLaunch(launch, "Benchmark interrupted (${error.javaClass.simpleName}). Check saved results.")
                }
            }
            val id = request
            kotlinx.coroutines.CoroutineScope(Dispatchers.Main).launch {
                delay(5_000L)
                if (PlanRBenchmarkRequest.expire(id)) {
                    refuseLaunch(launch, "Viewer did not acknowledge the benchmark. Reopen the replay to retry.")
                }
            }
        }
        if (launch == null) { app.layoutSheetOpen=false;app.chromeVisible=false }
    }

    private fun refuseLaunch(attempt: PlanA22Launch.Attempt, reason: String) {
        if (attempt.terminal) return
        clearScenarioRequests()
        running = false
        stopRequested = false
        status = reason
        PlanA22Launch.record(attempt, PlanA22Launch.Phase.BLOCKED, reason)
    }

    private fun clearScenarioRequests() {
        resourceSuite=null
        pairedPickerSuite=false
        directPreloadSuite=false
        overlaySuite=null;pickerSuite=false;a401Suite=false;a2Suite=false;a3Suite=false;a3Target=null;a3TargetCount=4
        a22Suite=null;a22Resume=null;campaignLaunch=null;PlanRBenchmarkRequest.overlayComparisonSpeed=null
        scenariosOnly=false;progressiveScenarios=false;deviceWindowsOnly=false
    }

    private suspend fun prepareCampaignResume(context: Context,report: JSONObject,scope: JSONObject,
        prior: JSONObject?,mode: PlanA22CampaignMode,pairs: List<PlanA2AutomaticSchedule.Pairing>,
        focused: Boolean): PlanA22Resume.Admission =
        withContext(Dispatchers.IO) {
            val boot = runCatching { android.provider.Settings.Global.getInt(context.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT) }.getOrNull()?.takeIf { it >= 0 }
            report.put("resumeScope",scope.put("bootCount",boot?:JSONObject.NULL)).put("resumeSchema",31)
            if (scope.optString("videoProtection") !in setOf("CLEAR","DRM"))
                PlanA22Resume.Admission.Blocked("Wait for the replay video format before starting the benchmark. Existing results kept.")
            else if (focused) PlanA22Resume.admitFocused(prior,report,pairs)
            else if (prior != null) PlanA22Resume.admit(prior,report,mode,pairs)
            else if (!PlanA22Resume.matches(report,report)) {
                val missing = PlanA22Resume.mismatchKeys(report,report).joinToString().ifBlank { "APK or source identity" }
                PlanA22Resume.Admission.Blocked("Cannot save a resumable benchmark. Missing $missing. Existing progress kept.")
            } else PlanA22Resume.Admission.Continue(JSONArray())
        }

    private fun campaignRunning(launch: PlanA22Launch.Attempt,mode: PlanA22CampaignMode,resumed:Boolean) {
        PlanA22Launch.record(launch,PlanA22Launch.Phase.RUNNING,
            when {
                launch.action == PlanA22Launch.Action.QUALIFICATION_REMAINING -> "Running remaining A3.1 tests"
                mode == PlanA22CampaignMode.QUALIFICATION -> "A3.1 qualification running"
                resumed -> "Running remaining benchmark tests"
                else -> "Benchmark running"
            })
        DiagnosticLogs.append(launch.context,
            "PLAN_R_SCENARIO_BEGIN run=${launch.tapMs} request=${launch.id} mode=${mode.name} resume=$resumed")
    }

    /** Live/Cast observation is explicitly not a matched repeated replay trial.
     * It changes no playback state and accepts real user actions during capture. */
    fun startObservation(app:AppState,systemTrace:Boolean=false){
        if(running)return
        val reason=when{
            !app.settings.diagnosticLogging||!DiagnosticLogs.recording->"Enable diagnostic logging first"
            app.tiles.isEmpty()->"Start actual playback first"
            PlanJBenchmarkRequest.running||DiagnosticLogs.planJWindowBusy||ShizukuDiagnostics.operationActive->"Finish the existing diagnostic recording first"
            systemTrace&&!ShizukuDiagnostics.ready->"Enable Shizuku diagnostics first"
            else->null
        }
        if(reason!=null){status=reason;return}
        PlanRBenchmarkRequest.replayComparison=false
        stopRequested=false;observeOnly=true;observeWithTrace=systemTrace;scenariosOnly=false;progressiveScenarios=false;deviceWindowsOnly=false;running=true
        status="Observing real playback and transitions"
        PlanRBenchmarkRequest.launch(::execute);app.layoutSheetOpen=false;app.chromeVisible=false
    }

    private class Stopped(message:String):CancellationException(message)
    private class StageTimeout(message:String):Exception(message)
    internal data class DeviceSample(val elapsed:Long,val cpu:Long,val pss:Long,val energyNwh:Long,
                                    val currentUa:Int,val voltageMv:Int,val temperatureTenths:Int,val thermal:Int,
                                    val evidence:JSONObject, val temperaturePolicy: VideoThermalBudget.Policy = VideoThermalBudget.policy){
        fun json()=JSONObject().put("elapsedMs",elapsed).put("processCpuMs",cpu).put("pssKiB",pss)
            .put("energyNwh",energyNwh.takeUnless{it==Long.MIN_VALUE}?:JSONObject.NULL)
            .put("currentUa",currentUa.takeUnless{it==Int.MIN_VALUE}?:JSONObject.NULL)
            .put("voltageMv",voltageMv.takeIf{it>0}?:JSONObject.NULL)
            .put("batteryTemperatureTenthsC",temperatureTenths.takeUnless{it==Int.MIN_VALUE}?:JSONObject.NULL)
            .put("thermalStatus",thermal).put("thermalPlaybackAdaptation",temperaturePolicy.enabled)
            .put("thermalPolicyGenerationNs",temperaturePolicy.generationNs)
            .put("signedBatteryPowerMw",if(currentUa!=Int.MIN_VALUE&&voltageMv>0)
                currentUa.toDouble()*voltageMv/1_000_000.0 else JSONObject.NULL)
            .put("deviceEvidence",evidence)
    }
    private suspend fun sample(context:Context,fullOwnership:Boolean=false,outputDisplayId:Int?=null):DeviceSample=withContext(Dispatchers.IO){
        val observerStart=SystemClock.elapsedRealtime()
        val battery=context.getSystemService(BatteryManager::class.java)
        val sticky=runCatching{context.registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED))}.getOrNull()
        val memory=runCatching{Debug.MemoryInfo().also{Debug.getMemoryInfo(it)}}.getOrNull()
        val runtime=Runtime.getRuntime()
        val observedNetwork = DefaultNetworkEpoch.snapshot()
        var networkMatches = false
        val net=runCatching{
            val cm=context.getSystemService(android.net.ConnectivityManager::class.java)
            val source = cm?.activeNetwork
            cm?.getNetworkCapabilities(source).also {
                networkMatches = observedNetwork.known && source?.networkHandle == observedNetwork.handle &&
                    DefaultNetworkEpoch.snapshot() == observedNetwork
            }
        }.getOrNull()
        val transports=JSONArray()
        if(net!=null)for((type,name) in listOf(
            android.net.NetworkCapabilities.TRANSPORT_WIFI to "WIFI",
            android.net.NetworkCapabilities.TRANSPORT_CELLULAR to "CELLULAR",
            android.net.NetworkCapabilities.TRANSPORT_ETHERNET to "ETHERNET",
            android.net.NetworkCapabilities.TRANSPORT_VPN to "VPN")){
            if(net.hasTransport(type))transports.put(name)
        }
        val display=runCatching {
            context.getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplay(outputDisplayId ?: android.view.Display.DEFAULT_DISPLAY)
        }.getOrNull()
        val power=context.getSystemService(PowerManager::class.java)
        val evidence=JSONObject()
            .put("javaUsedBytes",runtime.totalMemory()-runtime.freeMemory())
            .put("javaCommittedBytes",runtime.totalMemory())
            .put("nativeHeapBytes",runCatching{Debug.getNativeHeapAllocatedSize()}.getOrNull()?:JSONObject.NULL)
            .put("graphicsPssKiB",memory?.getMemoryStat("summary.graphics")?.toLongOrNull()?:JSONObject.NULL)
            .put("javaHeapPssKiB",memory?.getMemoryStat("summary.java-heap")?.toLongOrNull()?:JSONObject.NULL)
            .put("nativeHeapPssKiB",memory?.getMemoryStat("summary.native-heap")?.toLongOrNull()?:JSONObject.NULL)
            .put("networkTransports",if(net==null)JSONObject.NULL else transports)
            .put("networkValidated",net?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)?:JSONObject.NULL)
            .put("defaultNetworkEpoch", if (net != null && networkMatches) observedNetwork.generation else JSONObject.NULL)
            .put("batteryPlugged",sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED,-1)?:-1)
            .put("batteryStatus",sticky?.getIntExtra(BatteryManager.EXTRA_STATUS,-1)?:-1)
            .put("brightnessSetting",runCatching{android.provider.Settings.System.getInt(
                context.contentResolver,android.provider.Settings.System.SCREEN_BRIGHTNESS,-1)}.getOrDefault(-1))
            .put("brightnessMode",runCatching{android.provider.Settings.System.getInt(
                context.contentResolver,android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,-1)}.getOrDefault(-1))
            .put("displayRefreshHz",display?.refreshRate?.takeIf{it.isFinite()&&it>0f}?:JSONObject.NULL)
            .put("displayId",display?.displayId ?: JSONObject.NULL)
            .put("displayModeId",display?.mode?.modeId ?: JSONObject.NULL)
            .put("displayEvidenceScope",if(outputDisplayId!=null&&display?.displayId==outputDisplayId)"ATTACHED_VIDEO_OUTPUT" else "DEFAULT_DISPLAY_NOT_OUTPUT_QUALIFIED")
            .put("powerSaveMode",power?.isPowerSaveMode ?: JSONObject.NULL)
            .put("networkDownstreamKbps",net?.linkDownstreamBandwidthKbps ?: JSONObject.NULL)
            .put("networkUpstreamKbps",net?.linkUpstreamBandwidthKbps ?: JSONObject.NULL)
            .put("gpuExecution","NOT_MEASURED")
            .put("batteryScope","DEVICE_COUNTER_NOT_APP_ATTRIBUTION")
        // Already on the IO dispatcher; sample cumulative ART counters only
        // at system-sample boundaries, never from the per-frame UI callback.
        val runtimeStats = runCatching { Debug.getRuntimeStats() }.getOrDefault(emptyMap())
        val gc = JSONObject()
        for (key in listOf("gc-count", "gc-time", "bytes-allocated", "bytes-freed",
            "blocking-gc-count", "blocking-gc-time")) {
            gc.put(key, runtimeStats["art.gc.$key"]?.toLongOrNull() ?: JSONObject.NULL)
        }
        evidence.put("artCumulative",gc).put("gcTimeScope","ART_CUMULATIVE_NOT_PAUSE_DISTRIBUTION")
        if(fullOwnership){
            // Endpoint inventory, not a high-frequency fd scan. PSS and
            // backing capacities overlap and must never be summed.
            evidence.put("ownership",runCatching{ProcessMemoryDiagnostic.sample(context)}.getOrNull()?:JSONObject.NULL)
        }
        evidence.put("processInventory",PlanA31DeviceEvidence.inventory(context,memory?.totalPss) ?: JSONObject.NULL)
            .put("inventoryCollectionMs",SystemClock.elapsedRealtime()-observerStart)
        DeviceSample(SystemClock.elapsedRealtime(),Process.getElapsedCpuTime(),
            memory?.totalPss?.toLong()?:-1L,
            runCatching{battery?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)?:Long.MIN_VALUE}.getOrDefault(Long.MIN_VALUE),
            runCatching{battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)?:Int.MIN_VALUE}.getOrDefault(Int.MIN_VALUE),
            sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE,-1)?:-1,
            sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,Int.MIN_VALUE)?:Int.MIN_VALUE,
            runCatching{context.getSystemService(PowerManager::class.java)?.currentThermalStatus?:-1}.getOrDefault(-1),evidence)
    }
    private fun powerStatus(samples:JSONArray)=PlanA31DeviceEvidence.powerStatus(samples)
    private fun signature(app:AppState)=listOf(
        app.tiles.joinToString("|"){"${it.id}:${it.contentId}:${it.feed.sourceStream.profileLabel}:${app.settings.videoQualityForFeed(it.feed.sourceStream.profileLabel)}:${it.audible}"},
        app.settings.planJSelection.canonicalized().id,app.layoutMode,app.towerOpen,app.mapMode,app.settings.softwareDrm,
        app.settings.nativeRustStitching,app.settings.subtitles,app.settings.captionLanguage,app.settings.commentary,
        app.settings.platform,app.isTv).joinToString(";")

    suspend fun execute(app:AppState,view:View){
        if(!running)return
        transportConfig?.let { config ->
            try {
                PlanVTransportComparison.run(app,view,config,{stopRequested},{status=it},::save)
            } catch (cancelled:CancellationException){throw cancelled}
            catch (error:Exception){
                val reason=error.message?.takeIf{it.matches(Regex("[A-Z_]{3,80}"))}?:error.javaClass.simpleName
                android.util.Log.w("PitwallPlanR","TRANSPORT_RUN_FAILED reason=$reason")
                status="Media comparison interrupted: $reason"
            }
            finally {transportConfig=null;running=false;stopRequested=false}
            return
        }
        if(scenariosOnly){
            val ownedRequest=request
            try { executeScenarios(app,view) }
            finally {
                if (running && request==ownedRequest) {
                    a22Suite=null; a22Resume=null; scenariosOnly=false
                    running=false; stopRequested=false
                    status="Campaign interrupted before final acknowledgement"
                }
            }
            return
        }
        if(observeOnly){executeObservation(app,view);return}
        val context=view.context.applicationContext
        val identity=signature(app)
        val actualNetworkAtStart=PlanSProgressiveNetwork.observe(context)
        var nextActualNetworkCheck=0L
        val original=app.castFramePositionMs
        val anchor=minOf(3_600_000L,(app.durationMs-90_000L).coerceAtLeast(0L))
        val initialFeeds=app.tiles.size
        val runId=SystemClock.elapsedRealtime()
        val rows=JSONArray()
        var finish="COMPLETE"
        var pausedByRunner=false
        var standardRestored=false
        val modes=if(initialFeeds==1)PlanRProductionProfile.entries.filter{it==PlanRProductionProfile.STANDARD||it.transportTrial}
            else PlanRProductionProfile.entries.filter { it != PlanRProductionProfile.DIRECT_SOURCE_PRELOAD }
        val attempted=mutableSetOf<String>()
        val report=JSONObject().put("schema",1).put("run",runId).put("sourceSha",BuildConfig.SOURCE_SHA)
            .put("device",Build.FINGERPRINT).put("tv",app.isTv).put("feeds",initialFeeds)
            .put("anchorMs",anchor).put("windowMs",WINDOW_MS).put("workload",identity)
            .put("physicalPresentation","NOT_MEASURED_BY_CODEC_CALLBACK")
            .put("startupPercentileQualified",false).put("stages",rows)
            .put("actualNetworkAtStart",actualNetworkAtStart.json())
        fun guard(allowPaused:Boolean=false){
            if(stopRequested||!app.settings.diagnosticLogging||!DiagnosticLogs.recording||!view.isShown||
                app.inPip||app.castingActive||app.externalDisplayActive||app.isLive||app.playbackSpeed!=1f||
                app.decoderMode.name!="SINGLE"||signature(app)!=identity||(!allowPaused&&!app.playing))
                throw Stopped("Playback, workload or diagnostics changed")
            val now=SystemClock.elapsedRealtime()
            if(now>=nextActualNetworkCheck){
                nextActualNetworkCheck=now+1_000L
                if(!actualNetworkAtStart.validated || PlanSProgressiveNetwork.observe(context)!=actualNetworkAtStart)
                    throw Stopped("Actual default network changed or is not validated; repeat profiles separately")
            }
        }
        suspend fun awaitReady(limit:Long,description:String,failOnPlayerError:Boolean=false,predicate:()->Boolean){
            val end=SystemClock.elapsedRealtime()+limit
            while(true){
                guard()
                if(predicate())return
                if(!app.planRPreparationActive){
                    PlanRProduction.current?.terminalStartupFailure?.let{throw StageTimeout(it)}
                }
                if(failOnPlayerError&&!app.planRPreparationActive&&app.benchmarkPlaybackOwner?.player?.playerError!=null)
                    throw StageTimeout("Playback error during $description")
                if(SystemClock.elapsedRealtime()>=end)throw StageTimeout(description)
                app.chromeVisible=false
                delay(40)
            }
        }
        suspend fun publish(row:JSONObject){
            rows.put(row)
            attempted.add(row.optString("profile"))
            DiagnosticLogs.append(context,"PLAN_R_PROD_STAGE run=$runId $row")
            // Export each completed/incomplete row independently. Even a hard
            // process exit cannot erase earlier profiles. Keep final aggregate.
            val checkpoint=JSONObject().put("schema",1).put("kind","REAL_PROFILE_CHECKPOINT")
                .put("run",runId).put("sourceSha",BuildConfig.SOURCE_SHA)
                .put("device",Build.FINGERPRINT).put("tv",app.isTv).put("feeds",initialFeeds)
                .put("workload",identity).put("anchorMs",anchor).put("windowMs",WINDOW_MS)
                .put("stageIndex",rows.length()).put("stage",row)
            withContext(NonCancellable+Dispatchers.IO){
                runCatching{save(context,runId,checkpoint,"-stage-${rows.length()}")}
                    .onFailure{android.util.Log.w("PitwallPlanR","PLAN_R_CHECKPOINT_FAILED stage=${rows.length()} type=${it.javaClass.simpleName}")}
            }
        }
        fun counters(owner:FeedPlayer):Pair<Int,Int>{
            val c=owner.player.videoDecoderCounters
            return (c?.renderedOutputBufferCount?:-1) to (c?.droppedBufferCount?:-1)
        }
        fun counterDelta(start:Int,end:Int):Int =
            if(start>=0&&end>=start)end-start else -1
        fun routeIdentity(owner:FeedPlayer):String? {
            val format=owner.player.videoFormat?:return null
            if(format.width<=0||format.height<=0||format.sampleMimeType==null)return null
            val route=if(owner.archiveSceneSession!=null)"CLEAR_FINITE" else if(initialFeeds==1)"DIRECT" else "ROLLING"
            val actual=app.tiles.map{tile->
                val label=tile.feed.sourceStream.profileLabel
                val size=app.actualSourceRendition(label)?:return null
                if(size.first<=0||size.second<=0)return null
                "$label:${size.first}x${size.second}"
            }
            return "$route|${format.sampleMimeType}|${format.width}x${format.height}|${format.frameRate}|${actual.joinToString(",")}"
        }
        suspend fun restartAndProve(target:Long, description:String){
            val beforeOwner=checkNotNull(app.benchmarkPlaybackOwner)
            val previousFrame=beforeOwner.planRFirstFrameSerial
            val previousHost=app.planRHostGeneration
            val started=SystemClock.elapsedRealtime()
            check(app.restartPlanRPlayback(target)){"Playback restart not admitted: $description"}
            awaitReady(60_000L,description,failOnPlayerError=true){
                val owner=app.benchmarkPlaybackOwner
                owner!=null&&!app.planRPreparationActive&&owner.hasRenderedFirstFrame&&owner.player.isPlaying&&
                    owner.planRFirstFrameAtMs>=started&&app.observedActiveVideoDecoders==1&&
                    app.castFramePositionMs in (target-1000L)..(target+60_000L)&&
                    if(initialFeeds==1)owner===beforeOwner&&owner.planRFirstFrameSerial>previousFrame
                    else app.planRHostGeneration>previousHost&&owner.planRFirstFrameAtMs>=app.planRHostInstalledAtMs
            }
        }
        var baselineRoute:String?=null
        var baselineNetwork:String?=null
        var baselineQualified=false
        var completedProfiles=0
        var qualifiedProfiles=0
        try{
            PlanRMediaTransport.configure(context)
            DiagnosticLogs.append(context,"PLAN_R_PROD_BEGIN run=$runId source=${BuildConfig.SOURCE_SHA} feeds=$initialFeeds anchorMs=$anchor")
            // Isolate the suspension points of one profile from the outer
            // loop. Recovery and cleanup finish before the next profile.
            suspend fun runProfile(index:Int,mode:PlanRProductionProfile){
                guard()
                status="${index+1}/${modes.size}: ${mode.title}"
                if(initialFeeds>1&&mode.requiresFiniteClear&&
                    app.benchmarkPlaybackOwner?.archiveSceneSession==null){
                    publish(JSONObject().put("profile",mode.name).put("result","INAPPLICABLE")
                        .put("reason","Requires the verified finite clear archive compositor"))
                    return
                }
                val trial=PlanRProduction.select(mode);profile=mode
                var row=JSONObject().put("profile",mode.name).put("result","INCOMPLETE")
                var overlayWindow:PlanROverlayEvidence.Window?=null
                try{
                    if(!mode.cronet)PlanRMediaTransport.retireHttp3()
                    if(mode.rustProtocol==0)PlanRMediaTransport.retireNative()
                    if(mode.rustProtocol>0){
                        val providerStart=SystemClock.elapsedRealtime()
                        val ready=withContext(Dispatchers.IO){PlanRMediaTransport.prepareNative(mode)}
                        guard()
                        if(!ready){
                            publish(trial.snapshot().put("result","UNAVAILABLE").put("reason","Native Rust transport unavailable")
                                .put("providerSetupMs",SystemClock.elapsedRealtime()-providerStart))
                            return
                        }
                    }
                    if(mode.cronet){
                        val providerStart=SystemClock.elapsedRealtime()
                        val ready=withContext(Dispatchers.IO){PlanRMediaTransport.prepareHttp3(context)}
                        guard()
                        if(!ready){
                            publish(trial.snapshot().put("result","UNAVAILABLE").put("reason","No eligible native Cronet provider")
                                .put("providerSetupMs",SystemClock.elapsedRealtime()-providerStart))
                            return
                        }
                    }
                    val beforeOwner=checkNotNull(app.benchmarkPlaybackOwner)
                    val previousFrame=beforeOwner.planRFirstFrameSerial
                    val previousHost=app.planRHostGeneration
                    val started=SystemClock.elapsedRealtime()
                    check(app.restartPlanRPlayback(anchor)){"Playback restart not admitted"}
                    app.chromeVisible=false
                    awaitReady(60_000L,"Real playback restart did not produce a new frame",failOnPlayerError=true){
                        val owner=app.benchmarkPlaybackOwner
                        owner!=null&&!app.planRPreparationActive&&owner.hasRenderedFirstFrame&&owner.player.isPlaying&&
                            owner.planRFirstFrameAtMs>=started&&app.observedActiveVideoDecoders==1&&
                            app.castFramePositionMs in (anchor-1000L)..(anchor+60_000L)&&
                            if(initialFeeds==1)owner===beforeOwner&&owner.planRFirstFrameSerial>previousFrame
                            else app.planRHostGeneration>previousHost&&owner.planRFirstFrameAtMs>=app.planRHostInstalledAtMs
                    }
                    val owner=checkNotNull(app.benchmarkPlaybackOwner)
                    val startupMs=(owner.planRFirstFrameAtMs-started).coerceAtLeast(0L)
                    val startupNetwork = trial.snapshot()
                    val format=owner.player.videoFormat
                    val route=if(owner.archiveSceneSession!=null)"CLEAR_FINITE" else if(initialFeeds==1)"DIRECT" else "ROLLING"
                    val routeAtStart=routeIdentity(owner)
                    if(mode==PlanRProductionProfile.STANDARD){
                        baselineRoute=routeAtStart
                        baselineQualified=false
                    }
                    val first=sample(context,true)
                    guard()
                    if(app.benchmarkPlaybackOwner!==owner||app.planRPreparationActive)
                        throw Stopped("Playback owner changed while collecting baseline")
                    overlayWindow=PlanROverlayEvidence.begin()
                    val startCounters=counters(owner)
                    val startPosition=app.castFramePositionMs
                    val dispatch=app.benchmarkSeekDispatch
                    val samples=JSONArray().put(first.json())
                    var bufferingMs=0L
                    var bufferEpisodes=0
                    var previousBuffering=owner.buffering
                    if(previousBuffering)bufferEpisodes++
                    var last=SystemClock.elapsedRealtime()
                    var stableRoute=true
                    var nextSample=last+5_000L
                    val steadyStarted=SystemClock.elapsedRealtime()
                    val steadyCpuStart=Process.getElapsedCpuTime()
                    last=steadyStarted
                    val end=steadyStarted+WINDOW_MS
                    while(SystemClock.elapsedRealtime()<end){
                        guard()
                        if(!app.planRPreparationActive&&owner.player.playerError!=null)
                            throw StageTimeout("Playback error during steady measurement")
                        if(app.benchmarkPlaybackOwner!==owner||app.benchmarkSeekDispatch!=dispatch||app.planRPreparationActive)
                            throw Stopped("Playback owner or seek changed during measurement")
                        val now=SystemClock.elapsedRealtime()
                        if(routeIdentity(owner)!=routeAtStart)stableRoute=false
                        val buffering=owner.buffering
                        if(previousBuffering)bufferingMs+=now-last
                        if(buffering&&!previousBuffering)bufferEpisodes++
                        previousBuffering=buffering;last=now
                        if(now>=nextSample){samples.put(sample(context).json());nextSample=now+5_000L}
                        app.chromeVisible=false
                        delay(200)
                    }
                    // Seal actual playback counters at the same boundary as
                    // overlay work, before a potentially slow endpoint fd scan.
                    val steadyEnded=SystemClock.elapsedRealtime()
                    val steadyCpuEnd=Process.getElapsedCpuTime()
                    guard()
                    if(app.benchmarkPlaybackOwner!==owner||app.benchmarkSeekDispatch!=dispatch||app.planRPreparationActive)
                        throw Stopped("Playback changed at measurement boundary")
                    val overlays=PlanROverlayEvidence.end(checkNotNull(overlayWindow))
                    overlayWindow=null
                    if(previousBuffering)bufferingMs+=(steadyEnded-last).coerceAtLeast(0L)
                    if(routeIdentity(owner)!=routeAtStart)stableRoute=false
                    val finalCounters=counters(owner)
                    val finalPosition=app.castFramePositionMs
                    val steady=trial.snapshot()
                    val lastSample=sample(context,true);samples.put(lastSample.json())
                    guard()
                    if(app.benchmarkPlaybackOwner!==owner||app.benchmarkSeekDispatch!=dispatch||app.planRPreparationActive)
                        throw Stopped("Playback changed during endpoint inventory")
                    // Trial snapshots are cumulative, not disjoint windows.
                    // Record the boundary so startup and steady completions
                    // cannot be mistakenly pooled as independent evidence.
                    val steadyDelta = JSONObject()
                    for (key in listOf("opened", "closed", "complete", "partial", "failed", "bytes",
                        "protocolMatchedRequests", "protocolMatchedBytes", "protocolFallbackOrUnknown",
                        "nativeExactProofs", "progressiveExactProofs", "networkProgressiveProofs",
                        "nativeIndependentProofs", "nativeIndependentProgressiveProofs", "nativePrefixComparedProofs",
                        "networkEarlyPictures", "networkOverlapMs", "protectedProgressiveFragments",
                        "protectedProgressiveSlices", "protectedProgressivePictures",
                        "protectedColdProgressiveFragments", "protectedColdProgressiveSlices",
                        "protectedColdProgressivePictures", "nativeFallbacks", "rangeAssemblies",
                        "rangeDeclined", "fetchGroups", "sourceCacheHits", "rollingGroups", "rollingEarlyInspectedFeeds")) {
                        steadyDelta.put(key, steady.optLong(key) - startupNetwork.optLong(key))
                    }
                    steadyDelta.put("inFlightAtStart", startupNetwork.optLong("inFlight"))
                        .put("inFlightAtEnd", steady.optLong("inFlight"))
                    // Keep the top-level profile counters at the sealed
                    // end of steady playback. Subsequent actions are a
                    // separate evidence phase and cannot qualify this window.
                    row=JSONObject(steady.toString()).put("startupNetwork",startupNetwork)
                        .put("steadyNetwork",steady).put("steadyNetworkIsCumulative",true)
                        .put("startupToSteadyCompletionDelta",steadyDelta)
                        .put("startupCodecFrameMs",startupMs)
                        .put("route",route)
                        .put("width",format?.width?:-1).put("height",format?.height?:-1)
                        .put("frameRate",format?.frameRate?:-1f)
                        .put("renderedBuffers",counterDelta(startCounters.first,finalCounters.first))
                        .put("droppedBuffers",counterDelta(startCounters.second,finalCounters.second))
                        .put("matchedRoute",baselineRoute!=null&&baselineRoute==routeAtStart&&stableRoute)
                        .put("routeIdentity",routeAtStart?:JSONObject.NULL).put("routeStable",stableRoute)
                        .put("overlayWork",overlays)
                        .put("steadyObservationMs",(steadyEnded-steadyStarted).coerceAtLeast(0L))
                        .put("deviceSampleIntervalMs",(lastSample.elapsed-first.elapsed).coerceAtLeast(0L))
                        .put("advancedMs",finalPosition-startPosition).put("bufferEpisodes",bufferEpisodes)
                        .put("bufferingMs",bufferingMs).put("systemSamples",samples)
                        .put("cpuMs",steadyCpuEnd-steadyCpuStart)
                        .put("cpuObservationMs",steadyEnded-steadyStarted)
                        .put("cpuMeasurementScope","STEADY_PLAYBACK_BOUNDARY")
                        .put("inventoryIntervalCpuMs",lastSample.cpu-first.cpu)
                        .put("energyStatus",powerStatus(samples))
                        .put("energyMwh",if(powerStatus(samples)=="DEVICE_DISCHARGE_NOT_APP_ATTRIBUTION"&&first.energyNwh!=Long.MIN_VALUE&&lastSample.energyNwh!=Long.MIN_VALUE)
                            (first.energyNwh-lastSample.energyNwh)/1_000_000.0 else JSONObject.NULL)
                        .put("physicalPresentation","NOT_MEASURED")
                    val playbackStatus=PlanRBenchmarkQualification.playbackStatus(
                        steadyEnded-steadyStarted,finalPosition-startPosition,
                        counterDelta(startCounters.first,finalCounters.first))
                    row.put("playbackWindowStatus",playbackStatus?:"OBSERVED_ADVANCING")
                    val networkSamples=(0 until samples.length()).map{sampleIndex->
                        val evidence=samples.getJSONObject(sampleIndex).optJSONObject("deviceEvidence")
                        val transports=evidence?.optJSONArray("networkTransports")
                        if(evidence?.optBoolean("networkValidated")!=true||transports==null||transports.length()==0)null
                        else (0 until transports.length()).map{transports.getString(it)}.sorted().joinToString("|")
                    }
                    if(mode==PlanRProductionProfile.STANDARD)baselineNetwork=networkSamples.distinct().singleOrNull()
                    val networkMatch=PlanRBenchmarkQualification.networkStatus(baselineNetwork,networkSamples)
                    row.put("networkComparison",networkMatch)
                        .put("matchedNetwork",networkMatch=="MATCHED_TRANSPORT")
                    val result=if(!row.optBoolean("matchedRoute"))"INCONCLUSIVE_ROUTE"
                        else if(playbackStatus!=null)playbackStatus
                        else if(mode!=PlanRProductionProfile.STANDARD&&!baselineQualified)"INCONCLUSIVE_BASELINE"
                        else when(mode){
                        PlanRProductionProfile.HTTP1,PlanRProductionProfile.HTTP2,PlanRProductionProfile.CRONET_HTTP2,PlanRProductionProfile.HTTP3,
                        PlanRProductionProfile.RUST_HTTP1,PlanRProductionProfile.RUST_HTTP2,PlanRProductionProfile.RUST_HTTP3->
                            PlanRBenchmarkQualification.protocolStatus(
                                steadyDelta.optLong("protocolMatchedRequests"),startupNetwork.optLong("protocolMatchedRequests"),
                                steady.optLong("protocolFallbackOrUnknown"),steady.optLong("failed"),
                                startupNetwork.optLong("protocolFallbackOrUnknown"),startupNetwork.optLong("failed"))
                        PlanRProductionProfile.FULL_RUST_PROOF->
                            PlanRBenchmarkQualification.nativeStatus(
                                steadyDelta.optLong("nativeExactProofs")+steadyDelta.optLong("nativeIndependentProofs"),
                                startupNetwork.optLong("nativeExactProofs")+startupNetwork.optLong("nativeIndependentProofs"),
                                steady.optLong("nativeFallbacks"),startupNetwork.optLong("nativeFallbacks"))
                        PlanRProductionProfile.PROGRESSIVE_NATIVE->PlanRBenchmarkQualification.progressiveStatus(
                            {key->steadyDelta.optLong(key)}, {key->startupNetwork.optLong(key)},
                            steady.optLong("nativeFallbacks"),startupNetwork.optLong("nativeFallbacks"))
                        PlanRProductionProfile.RANGE_2,PlanRProductionProfile.RANGE_4->
                            if(steadyDelta.optLong("rangeAssemblies")>0)"MEASURED_WITH_REPORTED_DECLINES"
                            else if(startupNetwork.optLong("rangeAssemblies")>0)"MEASURED_STARTUP_ONLY"
                            else "INCONCLUSIVE_RANGE"
                        PlanRProductionProfile.STANDARD->PlanRBenchmarkQualification.evidenceStatus(
                            steadyDelta.optLong("bytes"),startupNetwork.optLong("bytes"),"INCONCLUSIVE_CACHE")
                        PlanRProductionProfile.NO_EARLY_INSPECTION->PlanRBenchmarkQualification.evidenceStatus(
                            steadyDelta.optLong("fetchGroups")+steadyDelta.optLong("rollingGroups"),
                            startupNetwork.optLong("fetchGroups")+startupNetwork.optLong("rollingGroups"),"INCONCLUSIVE_CACHE")
                        else->PlanRBenchmarkQualification.evidenceStatus(
                            steadyDelta.optLong("fetchGroups"),startupNetwork.optLong("fetchGroups"),"INCONCLUSIVE_CACHE")
                    }
                    row.put("profileExecutionResult",result)
                    val comparison=if(result.startsWith("MEASURED")&&networkMatch!="MATCHED_TRANSPORT"&&mode!=PlanRProductionProfile.STANDARD)
                        "INCONCLUSIVE_NETWORK_COMPARISON" else result
                    row.put("playbackComparisonResult",comparison)
                    // Seal the playback result before running independent
                    // readiness actions. Retain it even if those actions fail.
                    // A separate same-replay seek and buffered pause/resume
                    // are reported as readiness, not physical screen scanout.
                    row.put("transitionStatus","SEEK_PENDING")
                    val seekStart=SystemClock.elapsedRealtime()
                    val seekDispatch=app.benchmarkSeekDispatch
                    val seekOwner=app.benchmarkPlaybackOwner
                    val seekSerial=seekOwner?.planRFirstFrameSerial ?: -1L
                    val seekTarget=(anchor+15_000L).coerceAtMost(app.durationMs-1_000L)
                    app.seekTo(seekTarget);app.chromeVisible=false
                    awaitReady(45_000L,"Replay seek did not become ready",failOnPlayerError=true){
                        val active=app.benchmarkPlaybackOwner
                        app.benchmarkSeekDispatch>seekDispatch&&!app.benchmarkSeekPending&&!app.planRPreparationActive&&
                            active?.player?.isPlaying==true&&app.planRSeekClockMatches(seekTarget)
                    }
                    val seekReady=SystemClock.elapsedRealtime()-seekStart
                    val afterSeekOwner=app.benchmarkPlaybackOwner
                    val seekEvidence=PlanSTransitionEvidence.codecLatency(
                        app.benchmarkSeekDispatchAtMs, SystemClock.elapsedRealtime(), afterSeekOwner?.planRFirstFrameAtMs ?: -1L,
                        seekOwner !== afterSeekOwner || (afterSeekOwner?.planRFirstFrameSerial ?: -1L) != seekSerial)
                    val seekFramePosition=afterSeekOwner?.planRFirstFrameMediaPositionMs ?: -1L
                    row.put("seekReadyMs",seekReady)
                        .put("seekDispatchAtMs",app.benchmarkSeekDispatchAtMs)
                        .put("seekDispatchToReadyMs",SystemClock.elapsedRealtime()-app.benchmarkSeekDispatchAtMs)
                        .put("seekReadinessPollingMs",40)
                        .put("seekTargetMs",seekTarget)
                        .put("seekCodecCallbackMs",seekEvidence ?: JSONObject.NULL)
                        .put("seekCodecEventPositionMs",if(seekEvidence != null) seekFramePosition else JSONObject.NULL)
                        .put("seekCodecPositionEvidence",PlanSTransitionEvidence.seekPositionStatus(seekTarget,seekFramePosition,seekEvidence))
                        .put("seekPhysicalPresentation","UNQUALIFIED_FRAME_TIMELINE_CORRELATION_REQUIRED")
                    row.put("transitionStatus","RESUME_PENDING")
                    app.togglePlay();pausedByRunner=true
                    delay(300);guard(allowPaused=true)
                    val resumeStart=SystemClock.elapsedRealtime()
                    app.togglePlay();pausedByRunner=false
                    awaitReady(15_000L,"Buffered resume did not become ready",failOnPlayerError=true){
                        app.benchmarkPlaybackOwner?.player?.isPlaying==true
                    }
                    val resumeReady=SystemClock.elapsedRealtime()-resumeStart
                    row.put("resumeReadyMs",resumeReady)
                        .put("resumeMeasurement","IS_PLAYING_READINESS_NOT_NEW_FRAME")
                        .put("resumeReadinessPollingMs",40)
                    row.put("transitionStatus","COMPLETED")
                        .put("afterSeekResumeNetwork",trial.snapshot())
                    if(mode==PlanRProductionProfile.STANDARD)
                        baselineQualified=result=="MEASURED"&&networkMatch=="MATCHED_TRANSPORT"
                    publish(row.put("result",comparison))
                    completedProfiles++
                    if(comparison.startsWith("MEASURED"))qualifiedProfiles++
                }catch(error:Exception){
                    val incompleteOverlays=overlayWindow?.let{PlanROverlayEvidence.end(it)}
                    overlayWindow=null
                    val reason=if(error is Stopped||error is StageTimeout)error.message.orEmpty() else error.javaClass.simpleName
                    if(row.has("playbackComparisonResult")){
                        val phase=row.optString("transitionStatus","NOT_STARTED")
                        // Keep the completed playback comparison visible, but
                        // never report the full trial as successful when a
                        // later action failed or was superseded.
                        publish(row.put("result","INCOMPLETE")
                            .put("transitionStatus",if(error is CancellationException||error is Stopped)"CANCELLED" else "FAILED")
                            .put("incompleteTransitionPhase",phase)
                            .put("afterSeekResumeNetwork",trial.snapshot())
                            .put("reason",reason))
                    }else publish(trial.snapshot().put("result","INCOMPLETE")
                        .put("partialOverlayWork",incompleteOverlays?:JSONObject.NULL)
                        .put("reason",reason))
                    if(error is CancellationException||error is Stopped)throw error
                    // A failed protocol/route is a result, not a reason to
                    // discard all later profiles. Restore normal playback,
                    // without continuing if the user changed the workload.
                    guard(allowPaused=pausedByRunner)
                    PlanRProduction.reset();profile=PlanRProductionProfile.STANDARD
                    PlanRMediaTransport.retireHttp3();PlanRMediaTransport.retireNative()
                    if(pausedByRunner&&!app.playing){app.togglePlay();pausedByRunner=false}
                    awaitReady(60_000L,"Previous stage did not retire safely"){!app.planRPreparationActive}
                    restartAndProve(anchor,"Standard playback recovery failed")
                }finally{
                    overlayWindow?.let{PlanROverlayEvidence.end(it)}
                }
            }
            for((index,mode) in modes.withIndex()) runProfile(index,mode)
            // Resetting profile selection affects future opens, but is not
            // evidence that the previous source/decoder generation retired.
            guard()
            PlanRProduction.reset();profile=PlanRProductionProfile.STANDARD
            PlanRMediaTransport.retireHttp3();PlanRMediaTransport.retireNative()
            awaitReady(60_000L,"Last stage did not retire safely"){!app.planRPreparationActive}
            restartAndProve(original,"Final standard playback restoration failed")
            standardRestored=true
            if(completedProfiles<modes.size)finish="COMPLETE_WITH_UNAVAILABLE_OR_INCOMPLETE_PROFILES"
            else if(qualifiedProfiles<modes.size)finish="COMPLETE_WITH_UNQUALIFIED_PROFILES"
        }catch(stopped:Stopped){finish="PARTIAL: "+stopped.message.orEmpty()}
        catch(cancelled:CancellationException){finish="CANCELLED";throw cancelled}
        catch(error:Exception){finish="PARTIAL: "+(if(error is Stopped)error.message else error.javaClass.simpleName).orEmpty()}
        finally{
            try{
                PlanRProduction.reset();profile=PlanRProductionProfile.STANDARD;PlanRMediaTransport.retireHttp3();PlanRMediaTransport.retireNative()
                if(pausedByRunner&&signature(app)==identity&&!app.playing)runCatching{app.togglePlay()}
                modes.filter{it.name !in attempted}.forEach{mode->
                    rows.put(JSONObject().put("profile",mode.name).put("result","NOT_RUN").put("reason",finish))
                }
                report.put("result",finish).put("requestedProfiles",modes.size).put("reportedProfiles",rows.length())
                    .put("completedPlaybackAndTransitions",completedProfiles)
                    .put("qualifiedEvidenceProfiles",qualifiedProfiles)
                    .put("standardPlaybackRestored",standardRestored)
                status=finish
                DiagnosticLogs.append(context,"PLAN_R_PROD_END run=$runId result=$finish stages=${rows.length()}")
                withContext(NonCancellable+Dispatchers.IO){
                    val saved=runCatching{save(context,runId,report)}.isSuccess
                    android.util.Log.i("PitwallPlanR","PLAN_R_PROD_REPORT run=$runId saved=$saved")
                    runCatching{DiagnosticLogs.flushBenchmark(context)}
                }
            }finally{running=false;stopRequested=false}
        }
    }
    /** Keep the 60s sampler in a separate coroutine state machine. ART
     * previously rejected the giant scenario method's compiled instruction count. */
    /** Optional, endpoint-only thread CPU evidence. Lifecycle changes and
     * suspend invalidate foreground qualification; IO never runs on main. */
    private suspend fun observeOverlayWithCpu(app:AppState,view:View,context:Context,trial:PlanRProduction.Trial,
            cell:PlanRScenarioSchedule.Cell,row:JSONObject,guard:()->Unit,windowMs:Long,lean:Boolean,
            threadEndpoints:Boolean=!lean, compactNetwork:Boolean=false):String {
        if(!threadEndpoints) {
            row.put("threadCpuEvidence",JSONObject().put("status","NOT_REQUESTED").put("surfaceFlinger","UNKNOWN").put("gpu","UNKNOWN"))
            return observeScenarioWindow(app,context,trial,cell,row,guard,windowMs,lean,compactNetwork)
        }
        val lifecycle=view.findViewTreeLifecycleOwner()?.lifecycle
        var revision=0L
        val observer=LifecycleEventObserver { _,_ -> revision++ }
        val tree=view.viewTreeObserver
        val focusObserver=android.view.ViewTreeObserver.OnWindowFocusChangeListener { revision++ }
        lifecycle?.addObserver(observer)
        if(tree.isAlive)tree.addOnWindowFocusChangeListener(focusObserver)
        fun edge()=PlanAForegroundFence.Edge(lifecycle?.currentState?.let {
            it==Lifecycle.State.RESUMED && view.isShown && view.hasWindowFocus() &&
                view.findViewTreeLifecycleOwner()?.lifecycle === lifecycle && tree.isAlive
        },revision,
            SystemClock.elapsedRealtime(),SystemClock.uptimeMillis())
        try {
            val firstEdge=edge()
            val threadStartElapsed=SystemClock.elapsedRealtime()
            val threadStartMonoNs=System.nanoTime()
            val first=withContext(Dispatchers.IO){PlanAThreadCpuSampler.sample()}
            val result=observeScenarioWindow(app,context,trial,cell,row,guard,windowMs,lean,compactNetwork)
            val last=withContext(Dispatchers.IO){PlanAThreadCpuSampler.sample()}
            val threadEndElapsed=SystemClock.elapsedRealtime()
            val threadEndMonoNs=System.nanoTime()
            val lastEdge=edge()
            val verdict=PlanAForegroundFence.verdict(firstEdge,lastEdge)
            row.put("threadCpuEvidence",PlanAThreadCpuSampler.compare(first,last,verdict)
                .put("boundaryScope","ENDPOINT_SAMPLING_INCLUDES_SAMPLER_AND_BOUNDARY_OVERHEAD")
                .put("beforeElapsedMs",threadStartElapsed).put("afterElapsedMs",threadEndElapsed)
                .put("beforeMonoNs",threadStartMonoNs).put("afterMonoNs",threadEndMonoNs)
                .put("matchedPlaybackWindowStartMonoNs",row.optLong("windowStartMonoNs",0L))
                .put("matchedPlaybackWindowEndMonoNs",row.optLong("windowEndMonoNs",0L)))
            return result
        } finally {
            lifecycle?.removeObserver(observer)
            if(tree.isAlive)tree.removeOnWindowFocusChangeListener(focusObserver)
        }
    }

    private suspend fun observeScenarioWindow(app: AppState, context: Context, trial: PlanRProduction.Trial,
                                              cell: PlanRScenarioSchedule.Cell, row: JSONObject,
                                              guard: () -> Unit, windowMs:Long=WINDOW_MS, lean:Boolean=false, compactNetwork:Boolean=false): String {
        guard()
        val owner=checkNotNull(app.benchmarkPlaybackOwner)
        if(row.has("targetMeasurementStartMs")){
            val target=row.getLong("targetMeasurementStartMs")
            val deadline=SystemClock.elapsedRealtime()+30_000L
            while(app.castFramePositionMs<target && SystemClock.elapsedRealtime()<deadline){guard();delay(50)}
            if(app.castFramePositionMs<target)return "WARMUP_STALLED"
        }
        // Keep time spent waiting for the target out of power, PSS and CPU inventory.
        val first=sample(context,true,owner.planSOutputDisplayId())
        guard()
        if(app.benchmarkPlaybackOwner!==owner||app.planRPreparationActive||app.observedActiveVideoDecoders!=1)
            throw Stopped("Playback owner changed during scenario baseline")
        val initial=app.planRObservationFields()
        val networkStart=trial.snapshot(includeRawSamples=!compactNetwork)
        val decoderStart=owner.player.videoDecoderCounters?.renderedOutputBufferCount?:-1
        val positionStart=app.castFramePositionMs
        val begin=SystemClock.elapsedRealtime()
        val beginMonoNs=System.nanoTime()
        val cpuBegin=Process.getElapsedCpuTime()
        // The scorer requires both counter snapshots inside playback.
        val nativeActivationWindow=PlanA2ActivationEvidence.beginWindow()
        val frames=JSONArray()
        val system=JSONArray().put(first.json())
        val overlayWindow=PlanROverlayEvidence.begin(detailed=!lean)
        var overlayClosed=false
        var nativeBoundaryProbe=if(nativeActivationWindow!=null)NativeA3BoundaryReceipt.begin()else null
        if(nativeActivationWindow!=null&&nativeBoundaryProbe==null)
            row.put("nativeBoundaryProbe",JSONObject().put("status","UNAVAILABLE"))
        try {
        var nextSystem=begin+5_000L
        while(SystemClock.elapsedRealtime()-begin<windowMs){
            guard()
            if(app.benchmarkPlaybackOwner!==owner||app.planRPreparationActive||
                app.observedActiveVideoDecoders!=1)throw Stopped("Playback owner changed in scenario")
            val now=SystemClock.elapsedRealtime()
            if (!lean || now>=nextSystem) frames.put(app.planRObservationFields(includeCacheEvidence = now >= nextSystem).put("elapsedMs",now).put("monoNs",System.nanoTime()))
            if(now>=nextSystem){system.put(sample(context,outputDisplayId=owner.planSOutputDisplayId()).json());nextSystem=now+5_000L}
            status="${cell.id}: ${(now-begin)/1000}/${windowMs/1000} seconds"
            delay(if(lean)500L else 250L)
        }
        guard()
        val boundaryReceipt = nativeBoundaryProbe?.let { NativeA3BoundaryReceipt.finish(it) }
        nativeBoundaryProbe = null
        val activationReceipt = nativeActivationWindow?.let { PlanA2ActivationEvidence.finishWindow(it) }
        val endMonoNs=System.nanoTime()
        val cpuEnd=Process.getElapsedCpuTime()
        val ended=SystemClock.elapsedRealtime()
        boundaryReceipt?.let { row.put("nativeBoundaryProbe", it) }
        activationReceipt?.let { row.put("nativeActivationWindow", it.json()) }
        val final=app.planRObservationFields()
        val decoderEnd=owner.player.videoDecoderCounters?.renderedOutputBufferCount?:-1
        val rendered=if(decoderStart>=0&&decoderEnd>=decoderStart)decoderEnd-decoderStart else -1
        val advanced=app.castFramePositionMs-positionStart
        val overlay=PlanROverlayEvidence.end(overlayWindow);overlayClosed=true
        val networkEnd=trial.snapshot(includeRawSamples=!compactNetwork)
        val last=sample(context,true,owner.planSOutputDisplayId());system.put(last.json())
        guard()
        val submitted = final.optLong("submittedAtlasFrames") - initial.optLong("submittedAtlasFrames")
        val composed = initial.optLong("installedAtlasGeneration", -1L) > 0L &&
            initial.optLong("installedAtlasGeneration") == final.optLong("installedAtlasGeneration", -1L)
        val cadence = if (composed) PlanRBenchmarkQualification.sceneSubmissionStatus(
            rendered, submitted, ended - begin, first.evidence.optDouble("displayRefreshHz")) else null
        row.put("uniqueComposedFrameSubmissions", if (composed) submitted else JSONObject.NULL)
        val outcome = PlanRBenchmarkQualification.playbackStatus(ended-begin,advanced,rendered,
            minWindowMs=(windowMs-1_000L).coerceAtLeast(1L)) ?: cadence ?: "OBSERVED"
        val geometry = app.planSVisualEvidence()
        row.put("geometryVerdict",geometry.verdict.name).put("geometryReason",geometry.reason)
            .put("physicalVisualVerdict","UNVERIFIED")
        row.put("requestedWindowMs",windowMs).put("windowStartMediaMs",positionStart).put("start",initial).put("end",final).put("durationMs",ended-begin)
            .put("renderedBuffers",rendered).put("advancedMs",advanced)
            .put("systemSamples",system).put("samples",frames).put("overlayWork",overlay)
            .put("networkStart",networkStart).put("networkEndCumulative",networkEnd)
            .put("windowStartElapsedMs",begin).put("windowEndElapsedMs",ended)
            .put("windowStartMonoNs",beginMonoNs).put("windowEndMonoNs",endMonoNs)
            .put("cpuMs",cpuEnd-cpuBegin)
            .put("cpuObservationMs",ended-begin)
            .put("processCpuPercent",100.0*(cpuEnd-cpuBegin)/(ended-begin).coerceAtLeast(1L))
            .put("cpuMeasurementScope","STEADY_PLAYBACK_BOUNDARY")
            .put("inventoryIntervalCpuMs",last.cpu-first.cpu)
            .put("inventoryIntervalMs",last.elapsed-first.elapsed)
            .put("inventoryStartBeforeWindowMs",begin-first.elapsed)
            .put("inventoryEndAfterWindowMs",last.elapsed-ended)
            .put("energyStatus",powerStatus(system))
            .put("energyMwh",if(powerStatus(system)=="DEVICE_DISCHARGE_NOT_APP_ATTRIBUTION"&&first.energyNwh!=Long.MIN_VALUE&&last.energyNwh!=Long.MIN_VALUE)
                (first.energyNwh-last.energyNwh)/1_000_000.0 else JSONObject.NULL)

        return when {
            geometry.verdict == PlanSVisualEvidence.Verdict.FAIL -> "GEOMETRY_FAILED"
            listOf(initial, final).any { it.optBoolean("layoutOnlyClearProjection") &&
                it.optInt("decodedAtlasSourceCount") != cell.count } -> "DECODED_SOURCE_COUNT_MISMATCH"
            else -> outcome
        }
        } finally {
            nativeBoundaryProbe?.let{window->
                row.put("partialNativeBoundaryProbe",NativeA3BoundaryReceipt.finish(window))
                nativeBoundaryProbe=null
            }
            if (!overlayClosed) row.put("partialOverlayWork", PlanROverlayEvidence.end(overlayWindow))
        }
    }

    /** Separate the matrix iteration coroutine from the action/restore state
     * machine. Keep all cells, transitions and cancellation semantics unchanged. */
    private suspend fun runScenarioMatrix(app: AppState, context: Context, trial: PlanRProduction.Trial,
        channels: List<Channel>, originalVisual: Triple<LayoutMode,MapMode,Boolean>, anchor: Long,
        rows: JSONArray, reported: MutableSet<String>, guard: () -> Unit,
        select: suspend (List<Channel>,String) -> Unit,
        visuals: suspend (Triple<LayoutMode,MapMode,Boolean>,String) -> Unit,
        seek: suspend (Long,String) -> Unit, resume: suspend () -> Unit,
        qualityTransition: suspend (Int) -> Unit, currentVisual: () -> Triple<LayoutMode,MapMode,Boolean>) {
        for(group in PlanRScenarioSchedule.overlays){
            guard()
            select(channels.take(1),"RETURN_TO_ONE_${group.id}")
            visuals(Triple(originalVisual.first,if(group.map)MapMode.TRACK else MapMode.OFF,group.tower),"OVERLAYS_${group.id}")
            for(count in PlanRScenarioSchedule.counts){
                val cell=PlanRScenarioSchedule.Cell(count,group)
                if(channels.size<count){
                    rows.put(JSONObject().put("cell",cell.id).put("feeds",count)
                        .put("result","INAPPLICABLE_CHANNELS").put("availableChannels",channels.size))
                    reported.add(cell.id)
                    continue
                }
                var outcome="INCOMPLETE"
                val row=JSONObject().put("cell",cell.id).put("feeds",count)
                    .put("map",group.map).put("tower",group.tower)
                try{
                    select(channels.take(count),"SELECT_${cell.id}")
                    seek(anchor,"SEEK_${cell.id}")
                    resume()
                    outcome=observeScenarioWindow(app,context,trial,cell,row,guard)
                    if(group==PlanRScenarioSchedule.overlays.first())
                        qualityTransition(count)
                    if(group==PlanRScenarioSchedule.overlays.first()&&count==4&&channels.size>=5){
                        select(channels.take(3)+channels[4],"REPLACE_SILENT_FEED")
                        select(channels.take(4),"RESTORE_REPLACED_FEED")
                    }
                    if(group==PlanRScenarioSchedule.overlays.first()&&count==4){
                        val alt=if(originalVisual.first==LayoutMode.GRID)LayoutMode.FEATURED else LayoutMode.GRID
                        visuals(Triple(alt,currentVisual().second,currentVisual().third),"CHANGE_LAYOUT")
                        visuals(Triple(originalVisual.first,currentVisual().second,currentVisual().third),"RESTORE_LAYOUT")
                    }
                }finally{
                    rows.put(row.put("result",outcome));reported.add(cell.id)
                }
            }
            // Test composed-to-single on every overlay configuration,
            // retaining the original audible source, not a new session.
            select(channels.take(1),"COMPOSED_TO_SINGLE_${group.id}")
        }
    }

    /** SF-18/25/26: shorter matched device comparison, deliberately no cold
     * fault, quality change or directed sweep. The user controls refresh and
     * renderer outside the run; no app-driven OS/quality changes. */
    private suspend fun runDeviceWindows(app:AppState,context:Context,trial:PlanRProduction.Trial,
        channels:List<Channel>,anchor:Long,overlay:PlanRScenarioSchedule.Overlay,
        rows:JSONArray,reported:MutableSet<String>,guard:()->Unit,
        select:suspend(List<Channel>,String)->Unit,seek:suspend(Long,String)->Unit){
        for(count in PlanRScenarioSchedule.counts){
            val cell=PlanRScenarioSchedule.Cell(count,overlay)
            val row=JSONObject().put("cell",cell.id).put("feeds",count)
                .put("map",overlay.map).put("tower",overlay.tower)
            var outcome="INCOMPLETE"
            try{
                guard()
                if(channels.size<count){outcome="INAPPLICABLE_CHANNELS";continue}
                select(channels.take(count),"DEVICE_SELECT_$count")
                seek(anchor,"DEVICE_SEEK_$count")
                outcome=observeScenarioWindow(app,context,trial,cell,row,guard)
            }finally{rows.put(row.put("result",outcome));reported.add(cell.id)}
        }
        select(channels.take(1),"DEVICE_RESTORE_ONE")
    }

    /** Focused suite: real source/decoder actions, no extra player or global
     * network changes. Keep the matrix loop out of the ART-heavy coordinator. */
    private suspend fun runProgressiveMatrix(app:AppState,context:Context,trial:PlanRProduction.Trial,
        channels:List<Channel>,anchor:Long,overlay:PlanRScenarioSchedule.Overlay,
        rows:JSONArray,reported:MutableSet<String>,actions:JSONArray,guard:()->Unit,
        select:suspend(List<Channel>,String)->Unit,coldSelect:suspend(List<Channel>,String)->Unit,
        coldSingle:suspend(Long)->Unit,seek:suspend(Long,String)->Unit,networkFault:suspend(Long)->Unit,
        qualityTransition:suspend(Int)->Unit){
        for(count in PlanRScenarioSchedule.counts){
            val cell=PlanRScenarioSchedule.Cell(count,overlay)
            val row=JSONObject().put("cell",cell.id).put("feeds",count)
                .put("map",overlay.map).put("tower",overlay.tower)
            var outcome="INCOMPLETE"
            try{
                guard()
                if(channels.size<count){outcome="INAPPLICABLE_CHANNELS";continue}
                if(count>1){
                    select(channels.take(1),"REMOVE_TO_ONE_BEFORE_COLD_$count")
                    seek(anchor,"COLD_ANCHOR_$count")
                    coldSelect(channels.take(count),"COLD_COMPOSITION_$count")
                }else coldSingle(anchor)
                seek((anchor+30_000L).coerceAtMost(app.durationMs-1L),"SEEK_FORWARD_$count")
                seek(anchor,"SEEK_BACKWARD_$count")
                outcome=observeScenarioWindow(app,context,trial,cell,row,guard)
            }finally{rows.put(row.put("result",outcome));reported.add(cell.id)}
        }
        if(channels.size>=4){
            select(channels.take(4),"REMOVE_TO_FOUR")
            networkFault((anchor+75_000L).coerceAtMost(app.durationMs-1L))
        }else actions.put(JSONObject().put("action","CONTROLLED_MEDIA_INTERRUPTION").put("result","INAPPLICABLE_CHANNELS"))
        select(channels.take(1),"REMOVE_TO_ONE")
        runProgressiveTransitionCoverage(app, channels, actions, guard, select, qualityTransition)
    }

    /** Correctness sweep, independent of the three 60-second measurement windows.
     * No full steady window per edge and no duplicate media owner. */
    private suspend fun runProgressiveTransitionCoverage(
        app: AppState, channels: List<Channel>, actions: JSONArray, guard: () -> Unit,
        select: suspend (List<Channel>, String) -> Unit, qualityTransition: suspend (Int) -> Unit,
    ) {
        val max = minOf(8, channels.size, app.feedSelectionLimit)
        val sweep = PlanRScenarioSchedule.transitionCounts(max)
        // Also exercise equal-count source identity changes (never replace the
        // audible source), using a genuinely available alternate channel.
        for (count in (2..max).sortedBy { it != 4 }) {
            if (channels.size <= count) {
                actions.put(JSONObject().put("action","EQUAL_COUNT_REPLACE_$count")
                    .put("result","INAPPLICABLE_CHANNELS").put("geometryVerdict","NOT_EXERCISED"))
                continue
            }
            guard()
            select(channels.take(count),"EQUAL_COUNT_BASE_$count")
            select(channels.take(count-1)+channels[count],"EQUAL_COUNT_REPLACE_$count")
            select(channels.take(count),"EQUAL_COUNT_RESTORE_$count")
        }
        select(channels.take(sweep.first()),"DIRECTED_SWEEP_BASE")
        for ((from, to) in sweep.zipWithNext()) {
            guard()
            select(channels.take(to), "TRANSITION_${from}_TO_${to}")
        }
        // A quality-only replacement is another equal-count atlas epoch.
        // Exercise it at every available count, not only the 1/4/8 timing windows.
        for (count in 1..max) {
            guard()
            select(channels.take(count),"QUALITY_BASE_$count")
            qualityTransition(count)
        }
        select(channels.take(1),"TRANSITION_SWEEP_RESTORE_ONE")
        actions.put(JSONObject().put("action","COUNT_SWEEP_COVERAGE")
            .put("result","ACTIONS_COMPLETED_NOT_PHYSICAL_ACCEPTANCE")
            .put("scheduledOrderedPairs",sweep.size-1)
            .put("qualityCountsScheduled",max)
            .put("unavailableOrderedPairs",56-(sweep.size-1))
            .put("maximumAvailableCount",max))
    }

    private fun recordA3Scope(report:JSONObject){
        report.put("a3CandidateScope",JSONArray().put("Rust selection reducer authority")
            .put("Rust metadata index and eligible native payload lease").put("Rust archive lane authority")
            .put("Fused native map pose and separate Rust map/tower sprite-layer pairs. Map GLES arm requires compact retained-pose activation and tower arm requires retained rank authority; timing inputs, structural path submission, tower row/raster ownership remain Android")
            .put("one audible foreground feed, matched requested feed count; 12-second screening windows")
            .put("no native player, Slint, wgpu/Vulkan, HTTP transport, protected/live or Cast qualification"))
        report.put("a3CrossCuttingGates",JSONArray()
            .put(JSONObject().put("gate","A3-38").put("status","PARTIAL").put("reason","Matched candidate owner receipt is recorded per arm; final responsibility manifest remains a source-review gate"))
            .put(JSONObject().put("gate","A3-39").put("status","PARTIAL").put("reason","Stable leased map topology sends 8-byte native pose records instead of 52-byte full records. Per-thread JNI wrapper wall times and declared payload lengths are measured; complete allocation/copy and lock contention attribution remain unprofiled."))
            .put(JSONObject().put("gate","A3-40").put("status","NOT_MET").put("reason","Kotlin map placement/raster preparation remains; this screen verifies Rust marker-layer swaps, not zero duplicate reference work"))
            .put(JSONObject().put("gate","A3-41").put("status","PARTIAL").put("reason","Rust HUD texture counters exist; complete cross-owner native/Java/decoder/GPU allocation and retirement ledger is not included"))
            .put(JSONObject().put("gate","A3-42").put("status","PARTIAL").put("reason","No new graphics framework dependency is introduced here; packaged size and full transitive footprint are not measured by this screen"))
            .put(JSONObject().put("gate","A3-43").put("status","MEASURED_PER_ARM").put("reason","Requested renderer, actual runtime activation, window frame receipts, fallback and unavailable outcomes are exported"))
            .put(JSONObject().put("gate","A3-44").put("status","PARTIAL").put("reason","Endpoint process-thread CPU samples are timed; thread stacks/run-queue and UI blocking attribution need a separate matched trace"))
            .put(JSONObject().put("gate","A3-45").put("status","PARTIAL").put("reason","Ordinary safe stop/restore and HUD retirement receipts are observed; injected failure at every acquisition stage is outside this short screen"))
            .put(JSONObject().put("gate","A3-46").put("status","OPEN").put("reason","Independent active-route source review is not replaced by a playback benchmark"))
            .put(JSONObject().put("gate","A3-47").put("status","OPEN").put("reason","This is screening evidence only; matched confirmation and physical phone/TV acceptance are not yet available")))
    }

    private suspend fun executeScenarios(app:AppState,view:View){
        // Verify the large runner away from the UI thread, then read playback state on Main.
        withContext(Dispatchers.Default) { Class.forName(ScenarioRun::class.java.name) }
        // A viewer effect may still be pending after the tap. Snapshot only
        // manual choices, never a transient ordinary owner as an experiment.
        // A4 follows the viewer through seeks and atlas changes. Keep its automatic owner.
        if (!a401Suite) app.bindOrdinaryReplay(false)
        ScenarioRun(app, view).executeCampaign()
    }

    private class ScenarioRun(val app: AppState, val view: View) {
        val context=view.context.applicationContext
        val dispatchMs = SystemClock.elapsedRealtime()
        val launch = campaignLaunch
        init { campaignLaunch = null }
        val run = launch?.tapMs ?: dispatchMs
        val origin=if(a22Suite!=null)app.tiles.singleOrNull{it.audible}else app.tiles.singleOrNull()
        val originalChannels=app.tiles.map{it.channel}
        val contentId=origin?.contentId
        val originalChannel=origin?.channel
        val originalPosition=app.castFramePositionMs
        val originalVisual=Triple(app.layoutMode,app.mapMode,app.towerOpen)
        val a2=a2Suite
        val a3=a3Suite
        val a3Pair=a3Target
        val a3Count=a3TargetCount
        val a22=a22Suite
        val qualification = a22 == PlanA22CampaignMode.QUALIFICATION
        private var controlCapture:PlanA31OwnerTrace.ControlCapture? = null
        private var operationCapture: PlanA31OwnerTrace.OperationCapture? = null
        val focused = qualification && launch?.action == PlanA22Launch.Action.QUALIFICATION_REMAINING
        val prior=a22Resume
        var resumeAdmitted=a22==null
        val budgetMs=a22?.budgetMs?:PlanA2AutomaticSchedule.TOTAL_MS
        val automatic=a2||a3
        val rendererExperiment=overlaySuite?.rendererPair!=null||automatic
        val rendererOwner=Any()
        val originalRenderer=app.settings.planJSelection
        var expectedRenderer=originalRenderer
        var expectedRendererEpoch=app.settings.planJRequestEpoch
        val resource=resourceSuite
        val a401=a401Suite
        private val pairedPicks=pairedPickerSuite
        private val initialThermalPolicy = VideoThermalBudget.policy
        fun configurationNow()=listOf(if(rendererExperiment){if(a3)"A3_RENDERER_SCREEN" else "A2_RENDERER_PAIR"} else app.settings.planJSelection.canonicalized().id,app.settings.softwareDrm,
            app.settings.videoQuality,app.settings.subtitles,app.settings.captionLanguage,app.settings.commentary,
            app.settings.platform,app.settings.independentTextureLatch,app.mutedAll,
            app.settings.overlayRendererMode,app.settings.overlayPerformanceHints,app.settings.clearSceneOwnerReuseExperiment,
            if(rendererExperiment)"TRANSIENT_VECTOR" else app.settings.planJSelection.canonicalized().vector,app.rustMapPoseEnabled,app.rustSelectionShadowEnabled,
            if (a401) app.manualSelectionCandidate else app.rustSelectionCandidateEnabled,
            app.rustArchiveSchedulerShadowEnabled,app.rustArchiveCacheCandidateEnabled,app.rustArchiveLaneCandidateEnabled,
            app.settings.descriptorOnlyClearTrial,app.settings.archiveTimelinePreflightExperiment).joinToString("|")
        var configuration=configurationNow()
        val originalA2Flags=PlanA2AutomaticRunner.Flags.read(app)
        val resumeQualitySignature=if(a22!=null)app.settings.planA22QualitySignature()else null
        var expectedA2Flags=originalA2Flags
        val requestedClearSurface=app.settings.clearSceneSurfaceExperiment
        val overlay=overlaySuite
        val picker=pickerSuite
        val directPreload=directPreloadSuite
        val switches=JSONArray()
        var plannedSwitches=0
        val initialSpeed=app.playbackSpeed
        val progressive=progressiveScenarios
        val deviceWindows=deviceWindowsOnly
        val selectedOverlay=PlanRScenarioSchedule.Overlay(if(deviceWindows)"DEVICE" else "PROGRESSIVE",originalVisual.second!=MapMode.OFF,originalVisual.third)
        // Repeat screens for the same replay need the same overlay order across APKs.
        val overlayOrderSeed = if (overlay?.screenFeeds != null && contentId != null) contentId else run
        val overlayEntries=overlay?.let{PlanVOverlayComparison.schedule(it,selectedOverlay,overlayOrderSeed)}.orEmpty()
        val plannedCells=if(overlay!=null || picker || directPreload || automatic)emptyList() else if(progressive||deviceWindows)PlanRScenarioSchedule.counts.map{PlanRScenarioSchedule.Cell(it,selectedOverlay)}
            else PlanRScenarioSchedule.cells
        val rows=JSONArray()
        val actions=JSONArray()
        val reported=mutableSetOf<String>()
        val report=JSONObject().put("schema",5).put("kind",when{
            qualification->"A3_1_QUALIFICATION"
            a22!=null->"A2_2_UNIFIED_CAMPAIGN"
            a3&&a3Pair!=null->"A3_TARGETED_RUST_PAIR_SCREEN"
            a3->"A3_FOCUSED_RUST_CANDIDATE_SCREEN"
            a2->"A2_AUTOMATIC_RUST_SCREENING"
            overlay?.rendererPair!=null->"A2_RENDERER_FEATURE_PAIR"
            overlay?.observerFeeds!=null->"A2_OBSERVER_AA"
            overlay?.screenFeeds!=null->"A4_HUD_SCREEN"
            overlay!=null->"MATCHED_OVERLAY_CPU"
            resource!=null->"A4_RESOURCES"
            pairedPicks->"A4_01_PAIRED_PICKS"
            a401->"A4_01_SWITCHING"
            directPreload->"A5_DIRECT_PRELOAD"
            picker->"ORDINARY_PICKER_TIMING"
            progressive->"REAL_PROGRESSIVE_PLAYBACK_SUITE"
            deviceWindows->"REAL_MATCHED_DEVICE_WINDOWS"
            else->"REAL_LOCAL_SCENARIO_MATRIX"})
            .put("run",run).put("sourceSha",BuildConfig.SOURCE_SHA).put("device",Build.FINGERPRINT)
            .put("tv",app.isTv).put("playbackSpeed",initialSpeed).put("windowMs",if(automatic)PlanA2AutomaticSchedule.WINDOW_MS else overlay?.windowMs ?: WINDOW_MS).put("cells",rows).put("actions",actions)
            .put("matchedConfiguration",configuration).put("clearSurfaceRequested",requestedClearSurface)
            .put("contentId",contentId ?: JSONObject.NULL)
            .put("layout",originalVisual.first.name).put("mapMode",originalVisual.second.name).put("tower",originalVisual.third)
            .put("physicalVisualVerdict","UNVERIFIED")
            .put("physicalGateManifest",PlanAPhysicalGateMatrix.report())
            .put("physicalPresentation","NOT_MEASURED").put("startupPercentileQualified",false)
        var a2Pairs=when{a22!=null->a22.pairs(run);a2->PlanA2AutomaticSchedule.pairs(4,run);a3->PlanA2AutomaticSchedule.focusedA3Pairs(a3Count,run,a3Pair);else->emptyList()}
        init {
            if(overlay?.screenFeeds!=null)report.put("appVersion",BuildConfig.VERSION_NAME)
                .put("appVersionCode",BuildConfig.VERSION_CODE)
                .put("screenFeeds", overlay.screenFeeds)
            if(automatic)report.put("budgetMs",budgetMs)
                .put("measurementScope","SHORT_MATCHED_SCREEN_NOT_QUALIFICATION_OR_PROMOTION")
                .put("originalTransientFlags",originalA2Flags.json())
                .put("excluded",JSONArray().also{out->PlanA2AutomaticSchedule.excluded.forEach{(name,reason)->
                    out.put(JSONObject().put("factor",name).put("result","NOT_RUN").put("reason",reason))}})
            if(a3)report.put("targetPairFactor",a3Pair?.name?:JSONObject.NULL)
                .put("targetPairCount",if(a3Pair==null)JSONObject.NULL else a3Count)
                .put("campaignScope",if(a22!=null)"UNIFIED_"+a22.name else if(a3Pair==null)"FULL_FOCUSED_SCREEN" else "TWO_ARM_TARGETED_SCREEN_NOT_FULL_CAMPAIGN")
                .put("scheduledPairs",JSONArray(a2Pairs.map{it.id}))
            if (focused) report.put("focusedFollowUp", true).put("campaignScope", "A3_1_OUTSTANDING_CASES")
            if(a3)recordA3Scope(report)
        }
        val stageSession = a22?.let { java.util.UUID.randomUUID().toString() }
        init {
            if (stageSession != null) report.put("stageSession",stageSession)
                .put("dispatchDelayMs",dispatchMs-run)
            if (launch != null) report.put("admissionRequest",launch.id)
        }
        var stageJournalMs = 0L
        var stageJournalFailures = 0
        var observerApkSha:String?=null
        private var initialCaptureId: String? = null
        val trialProfile=if(progressive)PlanRProductionProfile.PROGRESSIVE_NATIVE else PlanRProductionProfile.STANDARD
        val initialTrial = if (a22 == null) PlanRProduction.select(trialProfile,
            productionPicker = a401 && resource == null) else null
        val trial by lazy { initialTrial ?: PlanRProduction.select(trialProfile) }
        val diagnosticRun=if(progressive)PlanSProgressiveDiagnostics.begin(trial.id)else null
        val startingNetwork=if(progressive||deviceWindows||overlay!=null||picker||directPreload||automatic)PlanSProgressiveNetwork.observe(context)else null
        val startingNetworkEpoch=DefaultNetworkEpoch.snapshot().generation
        init {
            report.put("profile",trialProfile.name)
            if(startingNetwork!=null)report.put("networkAtStart",startingNetwork.json())
        }
        var result="COMPLETE"
        var measurementDeadlineReached=false
        var restored=false
        var nextNetworkCheck=0L
        var expected=app.tiles.map{it.channel}.toSet()
        var alternateSelection:Set<Channel>?=null
        var rapidIntermediateSelection:Set<Channel>?=null
        var visual=originalVisual
        var expectedPlaying=true
        var seekDispatch=app.benchmarkSeekDispatch
        var ownSeek=false
        var pausedByRunner=false
        var transientQualityLabel:String?=null
        val persistentQuality=mutableMapOf<String,VideoQuality?>()
        fun guard(){
            if((a401||overlay?.screenFeeds!=null) && SystemClock.elapsedRealtime()-run >= (resource?.budgetMs ?: 300_000L))
                throw Stopped("A4 time limit")
            if(automatic && SystemClock.elapsedRealtime()-run>=budgetMs-(if(a22!=null)PlanA22CampaignMode.FINALIZATION_MS else 0L)){
                if(a22!=null)throw PlanA25CampaignDeadline()
                throw Stopped("${if(a3)"Plan A3" else "Plan A2"} time budget exhausted")
            }
            // Activity stop pauses playback and retires the viewer. Diagnose
            // that first, rather than misreporting an automatic lifecycle
            // pause as a feed/renderer failure. Never benchmark hidden video.
            val foregroundReason=PlanA2ForegroundStop.reason(stopRequested,view.isShown,
                view.windowVisibility==View.VISIBLE,
                view.findViewTreeLifecycleOwner()?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED),
                app.playing==expectedPlaying)
            if (foregroundReason != null) {
                if (a22 != null && stopRequested) campaignExit?.confirmed?.let { source ->
                    report.put("stopInitiator", source.name)
                    throw Stopped("Stopped by user via ${source.name}")
                }
                throw Stopped(foregroundReason)
            }
            val stopReason=when {
                !app.settings.diagnosticLogging||!DiagnosticLogs.recording->"Diagnostic logging stopped"
                contentId==null||originalChannel==null->"Playback route changed"
                !app.planRScenarioRouteAllowed(contentId)->app.planRScenarioRouteStopReason(contentId)
                app.playbackSpeed!=initialSpeed->"Playback speed changed"
                (a401||overlay?.screenFeeds!=null) && VideoThermalBudget.policy !== initialThermalPolicy -> "Temperature adjustment setting changed"
                configurationNow()!=configuration||app.settings.clearSceneSurfaceExperiment!=requestedClearSurface->"Playback configuration changed"
                rendererExperiment&&(app.settings.planJSelection!=expectedRenderer||app.settings.planJRequestEpoch!=expectedRendererEpoch)->"Renderer request changed"
                Triple(app.layoutMode,app.mapMode,app.towerOpen)!=visual->"Layout or overlays changed"
                !ownSeek&&app.benchmarkSeekDispatch!=seekDispatch->"Unexpected seek"
                directPreload && app.tiles.singleOrNull()?.audible != true -> "Single audible feed changed"
                !directPreload && app.tiles.none{it.channel==originalChannel&&it.audible}->"Audible feed changed"
                else->null
            }
            if(stopReason!=null)throw Stopped(stopReason)
            val current=app.tiles.map{it.channel}.toSet()
            if(current!=expected&&current!=alternateSelection&&current!=rapidIntermediateSelection)throw Stopped("Feed selection changed")
            for(tile in app.tiles){
                val label=tile.feed.sourceStream.profileLabel
                val choice=app.settings.feedVideoQualityOverride(label)
                if(label in persistentQuality&&persistentQuality[label]!=choice)
                    throw Stopped("User changed a saved feed quality")
                persistentQuality[label]=choice
            }
            val now=SystemClock.elapsedRealtime()
            // Disabling adaptation permits severe heat, but must never mask
            // a critical OS signal, including runs without a network observer.
            if ((a401||overlay?.screenFeeds!=null||directPreload) && app.thermal >= PowerManager.THERMAL_STATUS_CRITICAL)
                throw Stopped("Critical thermal pressure")
            if (overlay?.screenFeeds!=null && app.playbackThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE)
                throw Stopped("Device hot. Let it cool or turn off temperature adjustments before retrying")
            if(startingNetwork!=null && now>=nextNetworkCheck){
                nextNetworkCheck=now+1_000L
                val routeChanged=overlay?.screenFeeds==null && PlanSProgressiveNetwork.observe(context)!=startingNetwork
                if(!startingNetwork.validated || routeChanged ||
                    (overlay!=null||automatic||resource!=null||directPreload)&&DefaultNetworkEpoch.snapshot().generation!=startingNetworkEpoch)
                    throw Stopped("Active network changed; run the suite separately on the new network")
                val effective = app.playbackThermalStatus
                if (resource!=null && effective >= PowerManager.THERMAL_STATUS_CRITICAL)
                    throw Stopped("Critical thermal pressure")
                if (a22 != null && effective >= PowerManager.THERMAL_STATUS_SEVERE) {
                    report.put("thermalPause",true).put("thermalPauseStatus",effective)
                    throw Stopped("Device hot. Let it cool or disable temperature adjustments, then run remaining tests")
                }
                if((deviceWindows || overlay!=null || automatic) && effective >=
                    PowerManager.THERMAL_STATUS_CRITICAL) throw Stopped("Device thermal status critical")
            }
            if (resumeAdmitted) app.chromeVisible=false
        }
        suspend fun await(description:String,limit:Long=60_000L,predicate:()->Boolean){
            val deadline=SystemClock.elapsedRealtime()+limit
            while(true){
                guard()
                if(predicate())return
                if(SystemClock.elapsedRealtime()>=deadline)throw StageTimeout(description)
                delay(50L)
            }
        }
        var scenarioResumeDispatchMs: Long? = null
        var scenarioResumeDispatchNs: Long? = null
        var scenarioSeekTargetMs: Long? = null
        var actionTraceCookie = 0
        var explicitActionFailure: String? = null
        var motionEvidence:JSONObject?=null
        suspend fun action(name:String,body:suspend ()->Unit){
            guard()
            explicitActionFailure = null
            motionEvidence=null
            scenarioResumeDispatchMs = null
            scenarioResumeDispatchNs = null
            scenarioSeekTargetMs = null
            status=if (a22 != null) {
                val sealed = report.optJSONArray("sealedPairReceipts")?.length() ?: 0
                val total = report.optInt("totalRequestedPairs",a2Pairs.size)
                val seconds = (SystemClock.elapsedRealtime()-run).coerceAtLeast(0L)/1_000L
                "${seconds/60}m ${seconds%60}s · $sealed/$total pairs verified · Step ${actions.length()+1} · $name"
            } else if(a401 && name.startsWith("A4_BURST_")) "A4-01 · Rapid edits · ${name.removePrefix("A4_BURST_")}"
            else if(a401 && name.startsWith("A4_") && name!="A4_REPLAY_RUNWAY" && switches.length()<plannedSwitches)
                "A4-01 · ${switches.length()+1}/$plannedSwitches · $name" else name
            val session = stageSession
            if (session != null) {
                report.put("lastStage",name)
                val index = actions.length()
                val startedWriting = SystemClock.elapsedRealtime()
                val saved = runCatching {
                    withContext(Dispatchers.IO) { PlanA22Zip.recordStage(context, run, session, name, index, qualification) }
                }.getOrElse {
                    if (it is CancellationException) throw it
                    false
                }
                stageJournalMs += SystemClock.elapsedRealtime() - startedWriting
                if (!saved) stageJournalFailures++
                guard()
            }
            fun resourceSample():JSONObject {
                val runtime=Runtime.getRuntime()
                val allocators=Media3MemoryOwners.snapshot()
                return JSONObject().put("thermal",app.thermal)
                    .put("mediaAllocatorCount",allocators.first).put("mediaAllocatedBytes",allocators.second)
                    .put("javaHeapLimitBytes",runtime.maxMemory())
                    .put("javaHeapBytes",runtime.totalMemory()-runtime.freeMemory())
                    .put("nativeHeapBytes",android.os.Debug.getNativeHeapAllocatedSize())
                    .put("uidRxBytes",android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid()))
                    .put("sampleMs",SystemClock.elapsedRealtime())
            }
            val resourcesBefore=if(a401) resourceSample() else null
            val start=SystemClock.elapsedRealtime()
            val intentNs=System.nanoTime()
            val uiBefore=PlanA22UiVisibility.snapshot(start)
            val queueBefore=DiagnosticLogs.bufferQueueTotals();val logEpoch=DiagnosticLogs.benchmarkLogEpoch
            val staleMessages=DiagnosticLogs.deadCodecMessageCount()
            val before=app.planRObservationFields()
            val beforeProgressive=diagnosticRun?.snapshot()
            val beforeOwner=app.benchmarkPlaybackOwner
            val beforeProgramme=app.captionSourceFeed
            val observedPlayer=if(a401)beforeOwner?.playerOrNull else null
            val removal = if (a401 && name.startsWith("A4_TILE_")) app.captureClearRemoval() else null
            val traceCookie=++actionTraceCookie
            val traceName="PitwallPlanS:$name"
            android.os.Trace.beginAsyncSection(traceName,traceCookie)
            var outcome="READY"
            var readinessVerdict="PASS"
            val continuity=observedPlayer?.let { player ->
                A401Continuity().also {
                    it.onPlaybackStateChanged(player.playbackState)
                    player.addListener(it)
                }
            }
            try{body(); explicitActionFailure?.let { outcome=it; readinessVerdict="FAIL" }}catch(error:Exception){
                outcome=when(error){
                    is PlanA25CampaignDeadline->PlanA25CampaignDisposition.INTERRUPTED_BUDGET
                    is Stopped,is StageTimeout->error.message.orEmpty()
                    else->error.javaClass.simpleName
                }
                readinessVerdict=if(error is CancellationException)"NOT_EXERCISED" else "FAIL"
                throw error
            }finally{
                android.os.Trace.endAsyncSection(traceName,traceCookie)
                val end = SystemClock.elapsedRealtime()
                if(continuity!=null)observedPlayer?.removeListener(continuity)
                val after = app.planRObservationFields()
                val resumeDispatch = scenarioResumeDispatchMs
                val seekTarget = scenarioSeekTargetMs
                val codecAt = after.optLong("codecFirstFrameAtMs", -1L)
                val actualSeekDispatch = app.benchmarkSeekDispatchAtMs.takeIf {
                    seekTarget != null && it >= start && app.benchmarkSeekTargetMs == seekTarget
                }
                val codecLatency=PlanSTransitionEvidence.codecLatency(resumeDispatch ?: actualSeekDispatch ?: start,end,codecAt,
                    beforeOwner !== app.benchmarkPlaybackOwner || after.optLong("codecFirstFrameSerial",-1L) !=
                    before.optLong("codecFirstFrameSerial",-1L) || after.optLong("hostGeneration",-1L) !=
                    before.optLong("hostGeneration",-1L))
                val framePosition=after.optLong("codecFirstFrameMediaPositionMs",-1L)
                val presentedNs=after.optLong("presentationNs",-1L)
                val callbackNs=after.optLong("presentationCodecCallbackNs",-1L)
                val presentationIntentNs = scenarioResumeDispatchNs ?: intentNs
                val exactNewPresentation=after.optString("physicalPresentation")=="EXACT_CODEC_TEXTURE_EGL_TIMESTAMP" &&
                    presentedNs in presentationIntentNs..System.nanoTime() && callbackNs in presentationIntentNs..presentedNs &&
                    (beforeOwner !== app.benchmarkPlaybackOwner ||
                        after.optLong("presentationGeneration",-1L)!=before.optLong("presentationGeneration",-1L) ||
                        after.optLong("presentationSequence",-1L)>before.optLong("presentationSequence",-1L))
                val visualEvidence = if (outcome == "READY") app.planSVisualEvidence(removal) else null
                val programmeVerdict=if(outcome=="READY") PlanSProgrammeEvidence.transition(
                    before.optJSONObject("programmeEvidence"),after.optJSONObject("programmeEvidence")) else null
                val audioBefore=before.optJSONObject("decoderLifecycle")?.optLong("audioUnderruns",-1)?:-1
                val audioAfter=after.optJSONObject("decoderLifecycle")?.optLong("audioUnderruns",-1)?:-1
                val resourceWindow=resourcesBefore?.let { first ->
                    val last=resourceSample()
                    val rx=first.getLong("uidRxBytes")
                    val endRx=last.getLong("uidRxBytes")
                    JSONObject().put("before",first).put("after",last)
                        .put("uidRxDelta",if(rx>=0 && endRx>=rx) endRx-rx else JSONObject.NULL)
                        .put("phase",when {
                            name.startsWith("PACING_") -> "PACING"
                            name.startsWith("A4_INSTALLED_") || name=="A4_RESTORED_EIGHT_HOLD" -> "INSTALLED"
                            name=="A4_POST_RESTORE" -> "RESTORE"
                            name.startsWith("RESTORE_") || name.startsWith("A4_RECOVER_") -> "RESTORE"
                            scenarioSeekTargetMs!=null -> "SEEK"
                            name.startsWith("A4_BURST") -> "RAPID"
                            else -> "ACTION"
                        })
                }
                actions.put(JSONObject().put("action",name).put("result",outcome)
                    .put("resources",resourceWindow)
                    .put("playerBuffering",continuity?.result(observedPlayer===app.benchmarkPlaybackOwner?.playerOrNull,
                        end,seekTarget!=null))
                    .put("actionId","$run:$traceCookie")
                    .put("videoBefore",before.optString("videoProtection","UNKNOWN"))
                    .put("videoAfter",after.optString("videoProtection","UNKNOWN"))
                    .put("programmeAudioContinuity",if(a401||name.startsWith("A4_")||name.startsWith("PACING_")||name.startsWith("A22_CONTINUITY_")||
                        name.startsWith("A22_REPLACE_")||name.startsWith("A22_RESTORE_AFTER_REPLACE_"))planA25AudioContinuity(
                        before.optJSONObject("decoderLifecycle"),after.optJSONObject("decoderLifecycle"),
                        beforeProgramme!=null&&beforeProgramme===app.captionSourceFeed,app.mutedAll) else JSONObject.NULL)
                    .put("audioUnderrunDelta",if(beforeProgramme!=null&&beforeProgramme===app.captionSourceFeed&&
                        audioBefore>=0&&audioAfter>=audioBefore)audioAfter-audioBefore else JSONObject.NULL)
                    .put("actionReadinessVerdict",readinessVerdict)
                    .put("geometryVerdict",visualEvidence?.verdict?.name ?: "NOT_EXERCISED")
                    .put("geometryReason",visualEvidence?.reason ?: "ACTION_NOT_READY")
                    .put("programmeVerdict",programmeVerdict?.name ?: "NOT_EXERCISED")
                    .put("physicalVisualVerdict",if(readinessVerdict=="PASS")"UNVERIFIED" else "NOT_EXERCISED")
                    .put("elapsedMs",if (resumeDispatch != null && outcome == "READY") end-resumeDispatch else end-start)
                    .put("actionTotalMs",end-start)
                    .put("uiVisibilityDurationMs",PlanA22UiVisibility.delta(uiBefore,PlanA22UiVisibility.snapshot(end)))
                    .put("motionEvidence",motionEvidence?:JSONObject.NULL)
                    .put("deadCodecMessagesInLogInterval",if(logEpoch==DiagnosticLogs.benchmarkLogEpoch)
                        DiagnosticLogs.deadCodecMessageCount()-staleMessages else JSONObject.NULL)
                    .put("bufferQueueEvidence",planA22QueueDelta(queueBefore,DiagnosticLogs.bufferQueueTotals(),logEpoch==DiagnosticLogs.benchmarkLogEpoch))
                    .put("resumePreDispatchMs",resumeDispatch?.let { it-start } ?: JSONObject.NULL)
                    .put("resumeDispatchToObservationMs",resumeDispatch?.let { end-it } ?: JSONObject.NULL)
                    .put("intentAtElapsedMs",start).put("readinessObservedAtElapsedMs",end)
                    .put("resumeDispatchAtElapsedMs",resumeDispatch ?: JSONObject.NULL)
                    .put("readinessPollingIntervalMs",50)
                    .put("newCodecCallbackLatencyMs",codecLatency ?: JSONObject.NULL)
                    .put("seekTargetMs",seekTarget ?: JSONObject.NULL)
                    .put("seekDispatchAtElapsedMs",actualSeekDispatch ?: JSONObject.NULL)
                    .put("seekDispatchToObservationMs",actualSeekDispatch?.let { end-it } ?: JSONObject.NULL)
                    .put("seekCodecPositionEvidence",if(seekTarget != null)
                        PlanSTransitionEvidence.seekPositionStatus(seekTarget,framePosition,codecLatency) else "NOT_A_SEEK")
                    .put("resumeMeasurement",if(resumeDispatch != null) "PLAYBACK_READINESS_NOT_NEW_FRAME" else JSONObject.NULL)
                    .put("physicalPresentation",if(exactNewPresentation) "EXACT_NEW_CODEC_EGL_TIMESTAMP_NOT_SCANOUT_SENSOR" else "UNQUALIFIED_FRAME_TIMELINE_CORRELATION_REQUIRED")
                    .put("intentToObservedEglPresentationMs",if(exactNewPresentation)(presentedNs-presentationIntentNs)/1_000_000.0 else JSONObject.NULL)
                    .put("before",before).put("after",after)
                    .put("progressiveBefore",beforeProgressive?:JSONObject.NULL)
                    .put("progressiveAfter",diagnosticRun?.snapshot()?:JSONObject.NULL))
                if (a401 && visualEvidence?.verdict == PlanSVisualEvidence.Verdict.FAIL)
                    throw StageTimeout("$name geometry failed (${visualEvidence.reason})")
                check(visualEvidence?.verdict != PlanSVisualEvidence.Verdict.FAIL) {
                    "Action failed geometry qualification: ${visualEvidence?.reason}"
                }
                check(programmeVerdict != PlanSProgrammeEvidence.Verdict.FAIL) {
                    "Action failed selected programme/CC ownership qualification"
                }
            }
        }
        var pickerAction: PlanVPickerComparison.Input?=null
        var rapidRequest:Pair<List<Channel>,Long>?=null
        data class ContinuitySeek(val dispatch:Long, val programme:FeedPlayer?, val starts:Long, val sink:JSONObject?)
        var continuitySeek:ContinuitySeek?=null
        suspend fun selectOutcome(channels:List<Channel>,name:String,settle:(suspend ()->Unit)?=null):String? {
            if(rapidRequest==null && pickerAction==null && channels.toSet()==expected && app.tiles.map{it.channel}.toSet()==expected &&
                app.planRScenarioPlaybackReady(channels.size))return null
            val measuresContinuity = a22 != null && (name.startsWith("A22_CONTINUITY_") ||
                name.startsWith("A22_REPLACE_") || name.startsWith("A22_RESTORE_AFTER_REPLACE_"))
            val rewind = if (measuresContinuity) continuitySeek.also { continuitySeek = null } else null
            val settleStarted = SystemClock.elapsedRealtime()
            val programmeReady = rewind?.let { completed ->
                val owner = completed.programme
                val sink = completed.sink
                if (owner == null || sink == null) false else kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                    while (app.captionSourceFeed === owner && app.benchmarkSeekDispatch == completed.dispatch) {
                        guard()
                        if (planA22PostSeekProgrammeReady(completed.starts, owner.audioPositionStarts,
                                owner.activeAudioTracks, sink, owner.programmeTrace.snapshot())) return@withTimeoutOrNull true
                        delay(16L)
                    }
                    false
                } == true
            }
            val programmeSettleMs = SystemClock.elapsedRealtime()-settleStarted
            // Only continuity trials need a pre-command frame. Collect it outside
            // the latency/CPU interval and always detach on cancellation.
            val baselineOwner = app.benchmarkPlaybackOwner
            val baselineCorrelation = baselineOwner?.sceneCodecCorrelation
            val baseline = if (measuresContinuity)
                app.benchmarkSourceTarget(baselineOwner,app.tiles.map { it.channel }) else null
            // Journal I/O and snapshots can take multiple frames. Keep the same
            // observer attached until dispatch freezes the latest matched swap.
            val probe = if (baseline != null && baselineCorrelation != null)
                SelectionSwapEvidence(System.nanoTime()) else null
            suspend fun observeThroughDispatch(block: suspend () -> Unit) {
                try {
                    if (probe != null && baselineCorrelation != null && baseline != null) {
                        baselineCorrelation.selectionEvidence = probe
                        val end = SystemClock.elapsedRealtime() + 500L
                        while (!probe.advanced(baseline) && SystemClock.elapsedRealtime()<end) {
                            guard()
                            delay(8L)
                        }
                    }
                    block()
                } finally {
                    // Also covers cancellation before action() enters its body.
                    if (probe != null && baselineCorrelation?.selectionEvidence === probe)
                        baselineCorrelation.selectionEvidence = null
                }
            }
            observeThroughDispatch { action(name) {
                val priorOwner=app.benchmarkPlaybackOwner
                val priorSerial=priorOwner?.planRFirstFrameSerial?:-1L
                val priorFrames=priorOwner?.renderedVideoFrames?:-1
                val returningAvc = if (a401 && channels.size == 1 && app.avcHandoff.phase != null)
                    DirectMotion() else null
                val priorGeneration=app.planRHostGeneration
                val failureRevision=app.playbackActionErrorRevision
                val started=SystemClock.elapsedRealtime()
                val startedNs=System.nanoTime()
                val correlation = priorOwner?.sceneCodecCorrelation?.takeIf { a22 != null }
                val hasBaseline = baseline != null && probe?.hasBaseline(baseline) == true &&
                    priorOwner === baselineOwner && correlation === baselineCorrelation
                val postSeekProgrammeReady = rewind != null && programmeReady == true &&
                    app.captionSourceFeed === rewind.programme && app.benchmarkSeekDispatch == rewind.dispatch
                val swaps = correlation?.let {
                    if (probe != null && it === baselineCorrelation && priorOwner === baselineOwner)
                        probe.apply { beginCommand(startedNs,baseline) }
                    else SelectionSwapEvidence(startedNs)
                }
                val previous = if (a22 == null) emptyMap() else app.tiles.associate { it.channel to it.id }
                val viewportBefore = if (a22 != null) app.benchmarkViewport(previous) else null
                correlation?.selectionEvidence = swaps
                // A rolling replacement can install another host. Measure its
                // first motion separately. Never stitch two owners' timestamps
                // into the original decoder's continuity proof.
                var replacementOwner:FeedPlayer? = null
                var replacementSwaps:SelectionSwapEvidence? = null
                fun observeReplacement(owner:FeedPlayer?) {
                    if (swaps == null || owner === replacementOwner) return
                    replacementOwner?.sceneCodecCorrelation?.let {
                        if (it.selectionEvidence === replacementSwaps) it.selectionEvidence = null
                    }
                    replacementOwner = owner?.takeUnless { it === priorOwner }
                    replacementSwaps = replacementOwner?.let {
                        SelectionSwapEvidence(startedNs).also { probe -> it.sceneCodecCorrelation.selectionEvidence = probe }
                    }
                }
                val motion=PlanA22MotionProbe(started)
                motion.sample(started,priorOwner,priorFrames,app.captionSourceFeed?.observedAudioDecoderCount?:-1,app.observedActiveVideoDecoders)
                try {
                    alternateSelection=channels.toSet()
                    val pickerRequest=pickerAction
                    val rapid=rapidRequest
                    val priorSeek = app.benchmarkSeekDispatch
                    val rapidEvidence = rapid?.let {
                        scenarioSeekTargetMs = it.second
                        PlanA22RapidSeekEvidence(it.second,
                            report.getJSONObject("resumeScope").getString("videoProtection")).also { evidence ->
                            report.put("lastRapidDispatch", evidence.report)
                        }
                    }
                    val admitted=if(rapid!=null && rapidEvidence!=null){
                        try {
                            val dispatch=app.planA22ScenarioRapidSelect(checkNotNull(contentId),rapid.first,channels,rapid.second,::guard)
                            rapidEvidence.recordAdmission(dispatch.admitted, dispatch.preparationObserved, dispatch.seekIssued)
                            dispatch.admitted
                        } finally {
                            rapidEvidence.recordDispatch(app.benchmarkSeekDispatch-priorSeek, app.benchmarkSeekTargetMs)
                        }
                    } else if(pickerRequest==null)app.planRScenarioSelect(checkNotNull(contentId),channels,
                        allowClearProjection=a22!=null && PlanA22CampaignMode.productionSelection(name))
                        else app.planVScenarioPickerSelect(checkNotNull(contentId),channels,pickerRequest.dwellMs,
                            pickerRequest.warm,pickerRequest.invalidate, sequentialPicks=pairedPicks && pickerRequest.warm,
                            awaitPreparedCut = pickerRequest.awaitPreparedCut, restoreDirectProgramme = pickerRequest.restoreDirectProgramme)
                    if(!admitted) {
                        explicitActionFailure="SELECTION_NOT_ADMITTED"
                    } else {
                        val deadline=started+60_000L
                        while(true) {
                            guard()
                            val owner=app.benchmarkPlaybackOwner
                            observeReplacement(owner)
                            motion.sample(SystemClock.elapsedRealtime(),owner,owner?.renderedVideoFrames?:-1,
                                app.captionSourceFeed?.observedAudioDecoderCount?:-1,app.observedActiveVideoDecoders)
                            val selectionReady = owner != null && app.tiles.map{it.channel}.toSet()==alternateSelection &&
                                app.planRScenarioPlaybackReady(channels.size)
                            val ready = if (rapidEvidence != null) {
                                val dispatchAt = app.benchmarkSeekDispatchAtMs
                                rapidEvidence.recordDispatch(app.benchmarkSeekDispatch-priorSeek, app.benchmarkSeekTargetMs)
                                val target = app.benchmarkSourceTarget(owner,channels)
                                val sample = if (selectionReady && owner != null && target != null &&
                                    app.planA22SelectionSettled && !app.benchmarkSeekPending)
                                    PlanA22RapidSeekEvidence.Frame(owner, app.planRHostGeneration, target,
                                        app.benchmarkVideoProtection, owner.planRFirstFrameSerial,
                                        owner.planRFirstFrameMediaPositionMs, owner.planRFirstFrameAtMs-dispatchAt,
                                        owner.renderedVideoFrames, app.castFramePositionMs,
                                        SystemClock.elapsedRealtime()-dispatchAt)
                                    else null
                                rapidEvidence.observeFrame(sample)
                            } else selectionReady && owner != null &&
                                (if(returningAvc != null) returningAvc.advancing()
                                 else if(channels.size==1) (owner.planRFirstFrameAtMs>=started&&
                                    (owner!==priorOwner||owner.planRFirstFrameSerial>priorSerial)) ||
                                    (owner===priorOwner&&owner.renderedVideoFrames>priorFrames)
                                 else (owner.planRFirstFrameAtMs>=started&&app.planRHostGeneration>priorGeneration) ||
                                 app.projectedSelectionReady(startedNs) || (a401 && app.pickerAvcMoving(startedNs)))
                            val verdict=PlanA22SelectionOutcome.observe(ready,app.playbackActionErrorRevision!=failureRevision,
                                app.planA22SelectionSettled,SystemClock.elapsedRealtime()>=deadline)
                            if(verdict!=PlanA22SelectionOutcome.WAITING) {
                                if(verdict!=PlanA22SelectionOutcome.READY)
                                    explicitActionFailure=verdict.name
                                break
                            }
                            delay(50L)
                        }
                    }
                    if (swaps != null && explicitActionFailure == null) {
                        val until = SystemClock.elapsedRealtime() + 250L
                        while (SystemClock.elapsedRealtime() < until) {
                            guard()
                            val owner = app.benchmarkPlaybackOwner
                            observeReplacement(owner)
                            val observer = if (owner === priorOwner) swaps else replacementSwaps
                            val target = app.benchmarkSourceTarget(owner, channels)
                            if (observer?.advanced(target) == true || observer?.postCodecEpochAdvanced(target) == true) break
                            delay(16L)
                        }
                    }
                } finally {
                    if (correlation?.selectionEvidence === swaps) correlation?.selectionEvidence = null
                    val newHost = replacementOwner
                    val newFrames = replacementSwaps
                    observeReplacement(null)
                    motionEvidence=motion.json(SystemClock.elapsedRealtime()).also { evidence ->
                        if (rewind != null) evidence.put("postSeekContinuityBaseline",JSONObject()
                            .put("seekDispatch",rewind.dispatch).put("programmeReady",postSeekProgrammeReady)
                            .put("programmeSettleMs",programmeSettleMs).put("preCommandFrame",hasBaseline))
                        if (a22 != null) evidence.put("viewportBefore",viewportBefore ?: JSONObject.NULL)
                            .put("viewportAfter",app.benchmarkViewport(previous) ?: JSONObject.NULL)
                        if (newHost != null && newFrames != null && app.benchmarkPlaybackOwner === newHost)
                            evidence.put("replacementHostMotion",newFrames.report(
                                app.benchmarkSourceTarget(newHost,channels),emptyMap()))
                        if (swaps != null) {
                            val target = app.benchmarkSourceTarget(priorOwner, channels)
                            evidence.put("eglWindowEvidence", swaps.report(target,
                                app.tiles.associate { it.id to previous[it.channel] }))
                            if (app.benchmarkPlaybackOwner === priorOwner)
                                swaps.postCodecEpochReport(target)?.let { evidence.put("postCodecEpochMotion", it) }
                        }
                    }
                }
                if(explicitActionFailure==null) {
                    expected=channels.toSet();alternateSelection=null
                    settle?.invoke()
                } else if(explicitActionFailure=="TERMINAL_COMPOSITION_FAILURE" &&
                    app.planA22SelectionSettled&&app.observedActiveVideoDecoders==1&&
                    app.benchmarkPlaybackOwner?.playerOrNull?.isPlaying==true) {
                    // Exact fallback is settled; adopt the observed selection only
                    // for guarded restoration, never as a successful requested scene.
                    expected=app.tiles.map{it.channel}.toSet()
                    alternateSelection=null
                    if(expected.size!=1||app.planA22AcknowledgeSettledSingle(checkNotNull(contentId),app.playbackActionErrorRevision))
                        explicitActionFailure="TERMINAL_COMPOSITION_FAILURE_RECOVERABLE"
                }
            } }
            return explicitActionFailure
        }
        suspend fun rapidSelect(first:List<Channel>,final:List<Channel>,target:Long,name:String):String? {
            report.remove("lastRapidDispatch")
            rapidRequest=first to target;rapidIntermediateSelection=first.toSet();ownSeek=true
            return try {
                val outcome = selectOutcome(final,name)
                if (outcome != null && app.planA22SelectionSettled &&
                    app.planRScenarioPlaybackReady(app.tiles.size)) {
                    // The final or intermediate selection may be the safe incumbent.
                    // Adopt it only so the normal restore is guarded against outside input.
                    expected = app.tiles.map { it.channel }.toSet()
                    alternateSelection = null
                }
                outcome
            } finally {
                rapidRequest=null;rapidIntermediateSelection=null;seekDispatch=app.benchmarkSeekDispatch;ownSeek=false
            }
        }
        suspend fun select(channels:List<Channel>,name:String){
            val failure=selectOutcome(channels,name)
            if(failure!=null)throw StageTimeout(failure)
        }
        suspend fun coldSingle(target:Long,name:String="COLD_SINGLE_RESTART"){
            action(name){
                val owner=checkNotNull(app.benchmarkPlaybackOwner)
                val serial=owner.planRFirstFrameSerial
                val started=SystemClock.elapsedRealtime()
                ownSeek=true
                try{
                    check(app.restartPlanRPlayback(target)){"Single-feed restart not admitted"}
                    await("New single-feed frame not observed"){
                        app.benchmarkPlaybackOwner===owner &&
                            owner.planRFirstFrameSerial>serial && owner.planRFirstFrameAtMs>=started &&
                            app.planRScenarioPlaybackReady(1) &&
                            app.planRSeekClockMatches(target)
                    }
                }finally{seekDispatch=app.benchmarkSeekDispatch;ownSeek=false}
            }
        }
        suspend fun coldSelect(channels:List<Channel>,name:String){
            action(name){
                val generation=app.planRHostGeneration
                val started=SystemClock.elapsedRealtime()
                app.togglePlay();expectedPlaying=false;pausedByRunner=true
                await("Source clock not paused",10_000L){app.benchmarkPlaybackOwner?.player?.isPlaying==false}
                alternateSelection=channels.toSet()
                check(app.planRScenarioSelect(checkNotNull(contentId),channels)){"Cold selection not admitted"}
                await("Stationary composition was not installed"){
                    app.tiles.map{it.channel}.toSet()==alternateSelection &&
                        !app.planRPreparationActive && app.planRHostGeneration>generation
                }
                expected=channels.toSet();alternateSelection=null
                app.togglePlay();expectedPlaying=true;pausedByRunner=false
                await("Cold composition did not render"){
                    app.planRScenarioPlaybackReady(channels.size) &&
                        (app.benchmarkPlaybackOwner?.planRFirstFrameAtMs?:-1L)>=started
                }
            }
        }
        suspend fun visuals(next:Triple<LayoutMode,MapMode,Boolean>,name:String){
            if(visual==next)return
            action(name){
                val owner=app.benchmarkPlaybackOwner
                val generation=app.planRHostGeneration
                visual=next
                check(app.planRScenarioVisuals(next.first,next.second,next.third))
                await("Layout/overlay geometry did not settle",10_000L){
                    app.planRScenarioPlaybackReady(expected.size)
                }
                check(app.benchmarkPlaybackOwner===owner&&app.planRHostGeneration==generation){
                    "A cosmetic layout transition unexpectedly replaced its media owner"
                }
            }
        }
        suspend fun seek(target:Long,name:String){
            val measureRewind = a22 != null && !app.mutedAll && name.startsWith("A22_SEEK_AFTER_REPLACE_")
            val programme = if (measureRewind || a401) app.captionSourceFeed else null
            val owner=if(a401)app.benchmarkPlaybackOwner else null
            val priorDispatch=app.benchmarkSeekDispatch
            val starts = programme?.audioPositionStarts ?: -1L
            action(name){
                scenarioSeekTargetMs=target
                val prior=app.benchmarkSeekDispatch
                ownSeek=true
                try{
                    app.seekTo(target)
                    await("Exact replay seek did not become ready",60_000L){
                        app.benchmarkSeekDispatch>prior&&app.planRScenarioPlaybackReady(expected.size)&&
                            app.planRSeekClockMatches(target)
                    }
                }finally{seekDispatch=app.benchmarkSeekDispatch;ownSeek=false}
            }
            if (measureRewind) continuitySeek=ContinuitySeek(app.benchmarkSeekDispatch,programme,starts,
                programme?.programmeTrace?.snapshot())
            if(a401)observeA401SeekRecovery(actions.getJSONObject(actions.length()-1),programme,owner,priorDispatch)
        }

        // Keep the original seek-to-picture timing and thresholds. Do not
        // charge a delayed seek restart to the next camera or restore window.
        private suspend fun observeA401SeekRecovery(action:JSONObject,programme:FeedPlayer?,
                                                     owner:FeedPlayer?,priorDispatch:Long) {
            val player=owner?.playerOrNull
            val readyAt=action.getLong("readinessObservedAtElapsedMs")
            val before=action.optJSONObject("before")?.optJSONObject("decoderLifecycle")
            val landed=action.optJSONObject("after")?.optJSONObject("decoderLifecycle")
            fun sameOwner()=programme!=null && programme===app.captionSourceFeed &&
                owner!=null && owner===app.benchmarkPlaybackOwner && player!=null && player===owner.playerOrNull
            fun sameDispatch()=app.benchmarkSeekDispatch==priorDispatch+1 &&
                app.benchmarkSeekTargetMs==action.optLong("seekTargetMs",-1)
            val watch=player?.takeIf { sameOwner() }?.let {
                A401Continuity().also { monitor ->
                    monitor.onPlaybackStateChanged(it.playbackState)
                    it.addListener(monitor)
                }
            }
            var observed=false
            try {
                while(sameOwner() && sameDispatch() && before!=null && landed!=null && !app.mutedAll) {
                    guard()
                    val current=app.planRDecoderLifecycle() ?: break
                    if(A401SeekRecovery.ready(before,landed,current)) {
                        observed=true
                        break
                    }
                    if(SystemClock.elapsedRealtime()-readyAt>=A401SeekRecovery.LIMIT_MS)break
                    delay(25)
                }
            } finally {
                if(watch!=null)player?.removeListener(watch)
                val end=SystemClock.elapsedRealtime()
                val receipt=A401SeekRecovery.report(action,app.planRDecoderLifecycle(),sameOwner(),
                    sameDispatch(),watch?.result(sameOwner(),end,false),app.mutedAll,end-readyAt)
                    .put("observed",observed).put("seekToObservationMs",end-action.getLong("intentAtElapsedMs"))
                action.put("postSeekAudio",receipt)
            }
        }
        suspend fun networkFault(target:Long){
            val fault=checkNotNull(diagnosticRun).fault
            fault.arm()
            try{
                seek(target,"CONTROLLED_MEDIA_INTERRUPTION_SEEK")
                val deadline=SystemClock.elapsedRealtime()+15_000L
                while(SystemClock.elapsedRealtime()<deadline && !fault.snapshot().retryVerified){
                    guard();delay(100L)
                }
                if(fault.snapshot().retryVerified)
                    await("Playback not ready after verified parent retry",20_000L){
                        app.planRScenarioPlaybackReady(expected.size)
                    }
            }finally{
                fault.disarm()
                val proof=fault.snapshot()
                actions.put(JSONObject().put("action","CONTROLLED_MEDIA_INTERRUPTION")
                    .put("result",when{
                        !proof.thrown->"NOT_EXERCISED_NO_ELIGIBLE_PREFIX"
                        proof.retryVerified && proof.earlyRead && app.planRScenarioPlaybackReady(expected.size)->"VERIFIED_RETRY_AND_PLAYBACK_READY"
                        proof.retryVerified && !proof.earlyRead->"RETRY_VERIFIED_PREFIX_NOT_READ"
                        else->"UNVERIFIED_RECOVERY"
                    }).put("fault",proof.json()).put("scope","APP_MEDIA_READ_TIMEOUT_NOT_RADIO_OUTAGE"))
            }
            if (!fault.snapshot().thrown) {
                val segment = checkNotNull(diagnosticRun).segmentOpen
                val alternate = if (target > 25_000L) target - 25_000L else (target + 25_000L).coerceAtMost(app.durationMs - 1L)
                segment.arm()
                try {
                    seek(alternate,"CONTROLLED_SEGMENT_OPEN_SEEK")
                    val deadline = SystemClock.elapsedRealtime() + 10_000L
                    while (SystemClock.elapsedRealtime() < deadline && segment.verdict() != "SAME_SEGMENT_RANGE_READ_AFTER_REOPEN") {
                        guard(); delay(100L)
                    }
                } finally {
                    segment.disarm()
                    actions.put(JSONObject().put("action","CONTROLLED_SEGMENT_OPEN")
                        .put("result",segment.verdict()).put("playbackReady",app.planRScenarioPlaybackReady(expected.size))
                        .put("clockMatchesTarget",app.planRSeekClockMatches(alternate))
                        .put("scope","LOCAL_MEDIA3_SEGMENT_OPEN_NOT_NETWORK_HANDOFF"))
                }
            }
        }
        suspend fun resume(){
            action("PAUSE_RESUME_${expected.size}"){
                app.togglePlay();expectedPlaying=false;pausedByRunner=true
                await("Pause not acknowledged",10_000L){app.benchmarkPlaybackOwner?.player?.isPlaying==false}
                delay(300L);guard()
                scenarioResumeDispatchMs = SystemClock.elapsedRealtime()
                scenarioResumeDispatchNs = System.nanoTime()
                app.togglePlay();expectedPlaying=true;pausedByRunner=false
                await("Buffered resume not ready",15_000L){app.planRScenarioPlaybackReady(expected.size)}
            }
        }
        suspend fun qualityTransition(count:Int, exact1080To540:Boolean=false){
            val tile=if(exact1080To540) app.tiles.sortedBy { it.audible }.firstOrNull { candidate ->
                app.actualSourceRendition(candidate.feed.sourceStream.profileLabel)?.second == 1080 &&
                    app.sourceQualityOptions(candidate).any { it.targetHeight == 540 }
            } else app.tiles.firstOrNull{!it.audible}?:app.tiles.firstOrNull()
            val label=tile?.feed?.sourceStream?.profileLabel
            val size=label?.let(app::actualSourceRendition)
            val options=tile?.let(app::sourceQualityOptions).orEmpty()
            val choice=if(exact1080To540) options.firstOrNull{it.targetHeight==540}
                else size?.let{PlanRQualityScenario.alternate(it.second,options)}
            val changeName=if(exact1080To540)"QUALITY_CHANGE_1080_TO_540_$count" else "QUALITY_CHANGE_$count"
            val exactReceipt = if (exact1080To540) JSONObject().put("sourceHeight",1080).put("requestedHeight",540)
                .put("feedCount",count).put("result","IN_PROGRESS").also { report.put("exactRenditionTransition",it) }
            else null
            if(tile==null||label==null||size==null||choice==null){
                exactReceipt?.put("result","INAPPLICABLE_NO_EXACT_1080_TO_540")
                actions.put(JSONObject().put("action",changeName)
                    .put("result",if(exact1080To540)"INAPPLICABLE_NO_EXACT_1080_TO_540" else "INAPPLICABLE_NO_ALTERNATE_RENDITION")
                    .put("actionReadinessVerdict","INAPPLICABLE").put("geometryVerdict","NOT_EXERCISED"))
                return
            }
            val originalOverride=app.settings.feedVideoQualityOverride(label)
            val requested=app.settings.videoQualityForFeed(label)
            var admitted = false
            // A format change can flush the programme twice (change, restore).
            // Drain each restart separately so the first cannot satisfy the second.
            suspend fun settleQuality(key:String, owner:FeedPlayer?, starts:Long, flushes:Long) {
                val receipt = exactReceipt ?: return
                val landed = owner?.programmeTrace?.snapshot()
                val start = SystemClock.elapsedRealtime()
                val ready = owner != null && landed != null && kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                    while (app.captionSourceFeed === owner) {
                        guard()
                        if (planA22QualityProgrammeReady(starts,owner.audioPositionStarts,owner.activeAudioTracks,
                                flushes,landed,owner.programmeTrace.snapshot())) return@withTimeoutOrNull true
                        delay(16L)
                    }
                    false
                } == true
                receipt.put(key,JSONObject().put("programmeReady",ready)
                    .put("elapsedMs",SystemClock.elapsedRealtime()-start).put("startsBefore",starts)
                    .put("startsAfter",owner?.audioPositionStarts).put("flushesBefore",flushes)
                    .put("flushesLanded",landed?.optLong("flushes")))
                if (!ready && receipt.optString("result") == "IN_PROGRESS")
                    receipt.put("result","QUALITY_PROGRAMME_BASELINE_UNVERIFIED")
            }
            action(changeName){
                val programme = app.captionSourceFeed
                val starts = programme?.audioPositionStarts ?: -1L
                val flushes = programme?.programmeTrace?.snapshot()?.optLong("flushes") ?: -1L
                val generation=app.planRHostGeneration
                val before=app.benchmarkPlaybackOwner
                val started=SystemClock.elapsedRealtime()
                val errorRevision = app.playbackActionErrorRevision
                transientQualityLabel=label
                admitted = app.planRScenarioQuality(tile,choice)
                if (!admitted) {
                    transientQualityLabel = null
                    check(exact1080To540) { "Quality transition not admitted" }
                    explicitActionFailure = "EXACT_RENDITION_NOT_ADMITTED"
                    return@action
                }
                var rendered = false
                try {
                    await("Advertised exact alternate rendition not rendered", if(exact1080To540) 20_000L else 60_000L) {
                        rendered = app.planRScenarioPlaybackReady(count)&&app.actualSourceRendition(label)?.second==choice.targetHeight&&
                            (if(count>1)app.planRHostGeneration>generation&&
                                (app.benchmarkPlaybackOwner?.planRFirstFrameAtMs?:-1L)>=started
                             else app.benchmarkPlaybackOwner===before)
                        rendered || exact1080To540 && app.playbackActionErrorRevision != errorRevision && app.planA22SelectionSettled
                    }
                } catch (timeout: StageTimeout) {
                    if (!exact1080To540) throw timeout
                }
                if (!rendered) explicitActionFailure = "EXACT_RENDITION_NOT_RENDERED"
                else settleQuality("changeBaseline",programme,starts,flushes)
            }
            // Keep the transition in progress until the viewer's actual
            // quality is back. A failure must survive the restoration action.
            explicitActionFailure?.let { exactReceipt?.put("result",it) }
            if (!admitted) return
            action("QUALITY_RESTORE_$count"){
                val programme = app.captionSourceFeed
                val starts = programme?.audioPositionStarts ?: -1L
                val flushes = programme?.programmeTrace?.snapshot()?.optLong("flushes") ?: -1L
                val generation=app.planRHostGeneration
                check(app.settings.feedVideoQualityOverride(label)==originalOverride)
                check(app.planRScenarioQuality(tile,null)){"Quality restoration not admitted"}
                transientQualityLabel=null
                await("Original rendition preference not restored"){
                    app.planRScenarioPlaybackReady(count)&&app.settings.videoQualityForFeed(label)==requested&&
                        (if(requested==VideoQuality.AUTO)app.actualSourceRendition(label)!=null
                         else app.actualSourceRendition(label)?.second==size.second)&&
                        (count==1||app.planRHostGeneration>generation)
                }
                settleQuality("restoreBaseline",programme,starts,flushes)
            }
            exactReceipt?.let {
                it.put("restored",true)
                if (it.optString("result") == "IN_PROGRESS") it.put("result","READY")
            }
        }
        suspend fun configureA2(factor:PlanA2AutomaticSchedule.Factor?,candidate:Boolean){
            guard()
            val flags=if(factor==null)PlanA2AutomaticRunner.Flags() else PlanA2AutomaticRunner.Flags.forArm(factor,candidate)
            flags.apply(app)
            expectedA2Flags=PlanA2AutomaticRunner.Flags.read(app)
            configuration=configurationNow()
            check(app.awaitMetadataPayloadRetirement()){"A3 metadata owner retirement pending"}
            guard()
            val arm=factor?.rendererPair?.let{if(candidate)it.candidate else it.reference}
            val vector=when{
                arm!=null->PlanJProfileRegistry.rendererQualification[arm].second
                factor?.mapPoseCandidate==true->PlanJProfileRegistry.rendererQualification[0].second.copy(
                    map=PlanJProfileRegistry.MapBackend.RETAINED_COMPOSE)
                a3->PlanJProfileRegistry.find(if(app.isTv)"J-TV-02" else "J-MOB-03")?.vector
                else->null
            }
            if(vector!=null){
                val selected=PlanJSelection(if(app.isTv)"J-TV-07" else "J-MOB-07",vector).canonicalized()
                if(app.settings.planJSelection!=selected || !app.settings.ownsDiagnosticPlanJSelection(rendererOwner)){
                    check(app.settings.applyDiagnosticPlanJSelection(rendererOwner,selected)){"A2 renderer admission failed"}
                }
            }else app.settings.endDiagnosticPlanJSelection(rendererOwner)
            expectedRenderer=app.settings.planJSelection
            expectedRendererEpoch=app.settings.planJRequestEpoch
            configuration=configurationNow()
        }
        // Keeping cleanup out of the enormous scenario state machine avoids
        // duplicated finally bytecode at every suspension/early return.
        suspend fun finishScenario(){
            operationCapture?.let {
                report.put("operationEvidence", it.finish())
                operationCapture = null
            }
            controlCapture?.let {
                report.put("sessionControlEvidence",it.finish())
                controlCapture=null
            }
            if (!resumeAdmitted) {
                clearScenarioRequests()
                running=false;stopRequested=false
                status=result
                if (launch != null) PlanA22Launch.record(launch,PlanA22Launch.Phase.BLOCKED,result)
                return
            }
            var terminalReceipt:JSONObject?=null
            if (a22!=null) report.put("terminalProtocol",1).put("cleanupStartedMs",SystemClock.elapsedRealtime()-run)
                .put("stageJournalMs",stageJournalMs).put("stageJournalFailures",stageJournalFailures)
            transientQualityLabel?.let{app.clearPlanRScenarioQuality(it)}
            // A stopped/user-changed scenario must not initiate more media
            // actions. Resume only the exact still-owned pause.
            if(pausedByRunner&&!app.playing&&app.tiles.map{it.channel}.toSet()==expected&&
                Triple(app.layoutMode,app.mapMode,app.towerOpen)==visual&&configurationNow()==configuration)
                runCatching{app.togglePlay()}
            if(automatic){
                val stillOwned=PlanA2AutomaticRunner.Flags.read(app)==expectedA2Flags &&
                    configurationNow()==configuration && app.settings.planJSelection==expectedRenderer &&
                    app.settings.planJRequestEpoch==expectedRendererEpoch
                if(stillOwned && DiagnosticLogs.recording && app.settings.diagnosticLogging &&
                    !app.planRPreparationActive && !app.benchmarkSeekPending)
                    runCatching{originalA2Flags.apply(app)}
                // If an action was interrupted, don't re-enable native
                // authority against pending effects. Disable only exact
                // still-owned experimental requests; don't override user edits.
                else if(stillOwned)runCatching{PlanA2AutomaticRunner.Flags().apply(app)}
                report.put("transientFlagsRestored",PlanA2AutomaticRunner.Flags.read(app)==originalA2Flags)
                    .put("finalTransientFlags",PlanA2AutomaticRunner.Flags.read(app).json())
                for(pair in a2Pairs)for(candidate in pair.arms()){
                    val id=pair.armId(candidate)
                    if(id !in reported)rows.put(JSONObject().put("cell",id).put("pair",pair.id)
                        .put("factor",pair.factor.name).put("candidate",candidate).put("feeds",pair.count)
                        .put("result",if(measurementDeadlineReached)PlanA25CampaignDisposition.NOT_RUN_BUDGET else "NOT_RUN")
                        .put("reason",if(measurementDeadlineReached)PlanA25CampaignDisposition.BUDGET else result))
                }
                if (a22!=null) {
                    val hud=if(a22==PlanA22CampaignMode.QUICK)emptyList() else PlanA22CampaignMode.hudWindows.map{it.first}
                    PlanA25CampaignDisposition.finalizePhases(report,
                        if (report.optBoolean("metadataOnlyFollowUp")) emptyList() else a22.timelineOrder(),
                        if (focused) emptyList() else hud,actions.length(),
                        if(measurementDeadlineReached)PlanA25CampaignDisposition.BUDGET else result)
                }
                val endingNetwork=PlanSProgressiveNetwork.observe(context)
                val networkStable=startingNetwork?.validated==true && startingNetwork==endingNetwork &&
                    DefaultNetworkEpoch.snapshot().generation==startingNetworkEpoch
                val identityVerified=observerApkSha?.matches(Regex("[0-9a-f]{64}"))==true &&
                    BuildConfig.SOURCE_SHA.matches(Regex("[0-9a-f]{40}"))
                val comparisonRows=PlanA2AutomaticRunner.comparisons(rows,a2Pairs,networkStable,identityVerified)
                if(a22!=null){
                    report.put("coverage",a22.coverage(report,rows,comparisonRows))
                        .put("measurementElapsedMs",SystemClock.elapsedRealtime()-run)
                    report.optJSONArray("baselineWindows")?.let {
                        report.put("hudCpuEffects",PlanA22BaselineRunner.cpuEffects(it,networkStable,identityVerified))
                    }
                }
                if (a3) {
                    val blocked = PlanA31Continuity.recordRetryAdvice(report,comparisonRows)
                    if (focused && blocked && report.optBoolean("metadataOnlyFollowUp") &&
                        result.startsWith("PARTIAL: metadata comparison unverified."))
                        result = "PARTIAL: no reusable provider metadata. Earlier continuity results kept separately."
                    else if (focused && blocked && result == "PARTIAL: focused metadata pair unqualified; both continuity rounds observed")
                        result = "PARTIAL: both continuity rounds observed. Replay metadata was not cacheable. No repeat needed on unchanged responses."
                }
                report.put("physicalAcceptance","UNVERIFIED").put("promotion","NONE")
                    .put("networkAtEnd",endingNetwork.json()).put("networkRouteStable",networkStable)
                    .put("artifactIdentityVerified",identityVerified)
                    .put("scheduledArms",a2Pairs.size*2).put("attemptedArms",(0 until rows.length()).count{rows.optJSONObject(it)?.optBoolean("started")==true})
                    .put("comparisons",comparisonRows)
                    .put("observedArms",(0 until rows.length()).count{rows.optJSONObject(it)?.optString("result")=="OBSERVED"})
            }
            if(rendererExperiment){
                val owned=app.settings.ownsDiagnosticPlanJSelection(rendererOwner)
                app.settings.endDiagnosticPlanJSelection(rendererOwner)
                // These attest only to request state, never to a rendered frame.
                report.put("rendererRequestRestored",app.settings.planJSelection==originalRenderer)
                    .put("rendererLeaseRetired",!app.settings.ownsDiagnosticPlanJSelection(rendererOwner))
                report.put("rendererRestoreRequest",if(owned&&app.settings.planJSelection==originalRenderer)"RESTORED_SAVED_REQUEST_NOT_ACTIVATION_PROOF" else "NOT_OWNED_OR_NOT_STARTED")
            }
            diagnosticRun?.let{PlanSProgressiveDiagnostics.end(it)}
            PlanRProduction.reset();PlanRMediaTransport.retireHttp3();PlanRMediaTransport.retireNative()
            plannedCells.filter{it.id !in reported}.forEach{
                rows.put(JSONObject().put("cell",it.id).put("feeds",it.count).put("result","NOT_RUN").put("reason",result))
            }
            if(overlay!=null){
                overlayEntries.filter { it.id !in reported }.forEach { missing ->
                    rows.put(JSONObject().put("cell",missing.id).put("block",missing.block).put("feeds",missing.cell.count).put("result","NOT_RUN"))
                }
                val networkStable=overlay.screenFeeds==null || (startingNetwork?.validated==true &&
                    startingNetwork==withContext(Dispatchers.IO){PlanSProgressiveNetwork.observe(context)} &&
                    DefaultNetworkEpoch.snapshot().generation==startingNetworkEpoch)
                val comparableScreen=overlay.screenFeeds==null || (networkStable && observerApkSha!=null)
                val windowCounts=PlanVOverlayComparison.windowCounts(rows)
                val effects=if(comparableScreen&&overlay.enduranceFeeds==null&&overlay.observerFeeds==null&&overlay.rendererPair==null)
                    PlanVOverlayComparison.effects(rows,overlay.screenFeeds) else null
                if(overlay.screenFeeds!=null){
                    report.put("measurementScope","SCREENING_ONLY").put("networkRouteStable",networkStable)
                    val effectsMatched=effects!=null && (0 until effects.length()).all { effects.getJSONObject(it).getBoolean("matched") }
                    if(result=="COMPLETE" && (!restored || !effectsMatched ||
                        windowCounts.getInt("qualifiedInternalWindows")!=overlayEntries.size))
                        result="PARTIAL: HUD screen evidence incomplete"
                }
                report.put("orderSeed",overlayOrderSeed).put("detailedObserver",if(overlay.observerFeeds==null)overlay.detailed else JSONObject.NULL)
                    .put("windowCounts",windowCounts)
                    .put("cpuEffects",effects ?: JSONObject.NULL)
                    .put("physicalAcceptance","UNVERIFIED")
                if(overlay.observerFeeds!=null||rendererExperiment){
                    val endingNetwork=PlanSProgressiveNetwork.observe(context)
                    val stable=startingNetwork?.validated==true&&startingNetwork==endingNetwork&&
                        DefaultNetworkEpoch.snapshot().generation==startingNetworkEpoch
                    val identity=observerApkSha!=null&&BuildConfig.SOURCE_SHA.matches(Regex("[0-9a-f]{40}"))
                    report.put("networkAtEnd",endingNetwork.json()).put("networkRouteStable",stable)
                    if(rendererExperiment)report.put("rendererEffects",PlanVOverlayComparison.rendererEffects(rows,overlayEntries,overlay,stable,identity))
                    else report.put("observerEffects",PlanVOverlayComparison.observerEffects(rows,overlayEntries,stable,identity))
                }
            }
            if (resource!=null) {
                report.put("physicalAcceptance","UNVERIFIED")
                if(result=="COMPLETE") result=if(restored) "Resource sampling completed" else "PARTIAL: restoration incomplete"
            } else if(a401){
                val rapidStatus=report.optString("rapidCameraStatus")
                val rapidEdits=report.optJSONArray("rapidCameraEdits")
                val releaseTiming=PlanA401.releaseTimingSummary(switches,plannedSwitches)
                val gates=PlanA401.audit(switches,plannedSwitches,actions,restored,rapidStatus,rapidEdits,report,
                    revisedTiming=true)
                report.put("releaseTiming",releaseTiming)
                report.put("legacySwitchAudit",PlanA401.audit(switches,plannedSwitches,actions,restored,rapidStatus,rapidEdits,report))
                if (pairedPicks) {
                    gates.put("status", "FOCUSED_ONLY")
                    report.getJSONObject("legacySwitchAudit").put("status", "FOCUSED_ONLY")
                    report.put("qualificationEligible", false)
                }
                report.put("switchAudit",gates)
                val breakdown=A401EditEvidence.operationSummary(switches)
                report.put("operationSummary",breakdown)
                val summary=PlanA401.releaseTimingText(releaseTiming)+" · checks "+gates.getString("status")
                report.put("switches",switches).put("plannedSwitches",plannedSwitches)
                    .put("attemptedSwitches",switches.length()).put("unattemptedSwitches",plannedSwitches-switches.length())
                    .put("timingSummary",summary).put("physicalAcceptance","UNVERIFIED")
                    .put("legacyTimingSummary",breakdown+" · "+PlanA401.summary(switches,plannedSwitches))
                if(result=="COMPLETE"){
                    val skipped=report.optJSONArray("skippedFeedCounts")
                    val scope=if(skipped!=null && skipped.length()>0) " · skipped feed counts $skipped" else ""
                    val rapid=if (pairedPicks) " · paired picks only" else when(report.optString("rapidCameraStatus")){
                        "SETTLED" -> " · rapid edits settled"
                        "INSUFFICIENT_ONBOARDS" -> " · rapid edits unavailable"
                        else -> " · rapid edits incomplete"
                    }
                    result=if(restored) "EGL only · $summary$scope$rapid" else "PARTIAL: restoration incomplete"
                }
            }
            report.put("result",result).put("restoredOriginalSelectionAndVisualMode",restored)
                .put("networkCumulative",trial.snapshot())
            if(deviceWindows){
                val endingNetwork=PlanSProgressiveNetwork.observe(context)
                report.put("networkAtEnd",endingNetwork.json())
                    .put("networkRouteStable",startingNetwork!=null&&startingNetwork==endingNetwork)
                    .put("physicalAcceptance","UNVERIFIED")
            }
            if(progressive){
                val evidence=checkNotNull(diagnosticRun).snapshot()
                // COMPLETE describes termination only. Positive codec,
                // geometry, early/retry and physical evidence are separate.
                val actionRows=(0 until actions.length()).mapNotNull { actions.optJSONObject(it) }
                val internalFailed=actionRows.any {
                    it.optString("actionReadinessVerdict")=="FAIL" || it.optString("geometryVerdict")=="FAIL" || it.optString("programmeVerdict")=="FAIL"
                } || (0 until rows.length()).any {
                    rows.optJSONObject(it)?.optString("result") in setOf("GEOMETRY_FAILED", "SEVERE_COMPOSITOR_FRAME_LOSS", "STALL_OBSERVED")
                }
                val directedName=Regex("TRANSITION_[1-8]_TO_[1-8]")
                val directedGeometryPassed=actionRows.filter {
                    directedName.matches(it.optString("action"))&&
                        it.optString("actionReadinessVerdict")=="PASS"&&it.optString("geometryVerdict")=="PASS"
                }.map{it.optString("action")}.distinct().size
                val directedPassed=actionRows.filter {
                    directedName.matches(it.optString("action"))&&
                        it.optString("actionReadinessVerdict")=="PASS"&&it.optString("geometryVerdict")=="PASS"&&it.optString("programmeVerdict")=="PASS"
                }.map{it.optString("action")}.distinct().size
                val requiredEqualCountActions=(2..8).flatMap { count ->
                    listOf("EQUAL_COUNT_REPLACE_$count","EQUAL_COUNT_RESTORE_$count")
                } + (1..8).flatMap { count ->
                    listOf("QUALITY_CHANGE_$count","QUALITY_RESTORE_$count")
                }
                val provenEqualCountActions=requiredEqualCountActions.count { name ->
                    val matches=actionRows.filter { it.optString("action")==name }
                    matches.size==1 && matches.single().let {
                        it.optString("actionReadinessVerdict")=="PASS"&&it.optString("geometryVerdict")=="PASS"&&it.optString("programmeVerdict")=="PASS"
                    }
                }
                val endingNetwork=PlanSProgressiveNetwork.observe(context)
                val routeStable=startingNetwork!=null && startingNetwork==endingNetwork
                report.put("equalCountActionEvidencePasses",provenEqualCountActions)
                    .put("equalCountActionGeometryRequired",requiredEqualCountActions.size)
                    .put("networkRouteStable",routeStable)
                report.put("internalEvidenceVerdict",when{
                    internalFailed->"FAIL"
                    trial.snapshot().optLong("nativeFallbacks",-1L)>0L->"FAIL"
                    !routeStable->"FAIL"
                    result!="COMPLETE" || directedPassed!=56 || provenEqualCountActions!=requiredEqualCountActions.size ||
                        evidence.optLong("renderBeforeParent")<=0 ||
                        !diagnosticRun.fault.snapshot().retryVerified || !diagnosticRun.fault.snapshot().earlyRead ||
                        rows.length()!=3 || (0 until rows.length()).any{
                            rows.optJSONObject(it)?.let { row ->
                                row.optString("result")!="OBSERVED" || row.optString("geometryVerdict")!="PASS"
                            }!=false
                        } ->"UNVERIFIED"
                    else->"PASS_INTERNAL_ONLY"
                }).put("directedTransitionGeometryPasses",directedGeometryPassed)
                    .put("directedTransitionEvidencePasses",directedPassed)
                    .put("physicalAcceptance","UNVERIFIED")
                report.put("networkAtEnd",endingNetwork.json())
                    .put("actualRadioSwitch","USER_REQUIRED_FOR_SECOND_NETWORK")
                    .put("progressiveEvidence",evidence)
                    .put("earlyPresentationQualification",when{
                        evidence.optLong("renderBeforeParent")>0->"OBSERVED_MEDIA3_CALLBACK_BEFORE_PARENT"
                        evidence.optLong("renderAfterParent")>0->"OBSERVED_CALLBACK_AFTER_PARENT"
                        else->"NOT_OBSERVED"
                    }).put("eglEarlyObservationQualification",when{
                        evidence.optLong("eglObservedBeforeParent")>0->"EXACT_EGL_TIMESTAMP_OBSERVED_BEFORE_PARENT_NOT_SCANOUT"
                        evidence.optLong("eglObservedAfterParent")>0->"EXACT_EGL_TIMESTAMP_OBSERVED_AFTER_PARENT"
                        else->"NOT_OBSERVED"
                    }).put("recoveryQualification",when{
                        diagnosticRun.fault.snapshot().retryVerified && diagnosticRun.fault.snapshot().earlyRead->"EXACT_PARENT_RETRY_PROVED"
                        diagnosticRun.fault.snapshot().thrown->"UNVERIFIED"
                        else->"NOT_EXERCISED"
                    })
            }
            clearScenarioRequests()
            if(a22==null && !a401 && overlay?.screenFeeds==null){running=false;stopRequested=false}
            if(progressive)profile=PlanRProductionProfile.STANDARD
            status=(when{resource!=null->"A4 resources ";a401->"A4-01 ";a22!=null->"Plan A2.2 unified campaign ";a3->"Plan A3 focused Rust candidate screen ";a2->"Plan A2 Rust screening ";overlay!=null->"Overlay CPU ";directPreload->"Direct preload ";picker->"Ordinary picker ";progressive->"Progressive actions ";deviceWindows->"Matched device windows ";else->"Scenario matrix "})+result+
                (if(progressive)" · evidence "+report.optString("internalEvidenceVerdict","UNVERIFIED")+"; physical unverified" else "")+
                if(a22!=null)"" else if(restored)"" else " · current selection retained"
            if(a22!=null)withContext(NonCancellable+Dispatchers.Main.immediate){
                val owned=contentId!=null&&app.tiles.isNotEmpty()&&app.tiles.all{it.contentId==contentId}&&
                    app.tiles.any{it===origin&&it.audible}&&!app.castingActive&&!app.castPlaybackHandedOff
                val ticket=PlanA31Terminal.begin(run,app)
                try {
                    val graphics=SceneGraphicsOwners.process.retirementCheckpoint()
                    val stopped=owned&&runCatching{app.stopAll();app.tiles.isEmpty()}.getOrDefault(false)
                    val cleared=app.tiles.isEmpty()
                    val finalFlags = PlanA2AutomaticRunner.Flags.read(app)
                    val expectedFlags = if (stopped) originalA2Flags.copy(selectionShadow=false,selectionCandidate=false)
                        else originalA2Flags
                    report.put("finalTransientFlags",finalFlags.json())
                        .put("transientFlagsRestored",finalFlags==expectedFlags)
                        .put("selectionAuthorityDetached",stopped && !finalFlags.selectionShadow && !finalFlags.selectionCandidate)
                    report.put("terminalDisposition",if(stopped)"OWNED_REPLAY_STOPPED" else "REPLAY_ALREADY_STOPPED_OR_OWNERSHIP_CHANGED")
                        .put("terminalViewerSelectionCleared",cleared)
                        .put("cleanupFinishedMs",SystemClock.elapsedRealtime()-run)
                    val frame=if (cleared) ticket.awaitMs() else null
                    report.put("catalogueFrameMs",frame ?: JSONObject.NULL)
                    if (stopped && cleared && frame!=null)
                        report.put("afterStop",PlanA31Retirement.afterStop(app,run,budgetMs,graphics))
                } finally { PlanA31Terminal.end(ticket) }
            }
            DiagnosticLogs.append(context,"PLAN_R_SCENARIO_END run=$run result=$result rows=${rows.length()} restored=$restored")
            val summarySuffix = when {
                resource!=null -> "-a4-resources"
                a401 -> "-a401-summary"
                directPreload -> "-a5-direct-preload"
                overlay?.screenFeeds!=null -> "-a4-hud-screen"
                qualification -> "-a31-summary"
                a22!=null -> "-a22-summary"
                a3 -> "-a3-summary"
                a2 -> "-a2-summary"
                else -> ""
            }
            var a4Saved=false
            fun saveSummary() {
                if (a401 && initialCaptureId != null && initialCaptureId == DiagnosticLogs.benchmarkCaptureId()) {
                    // Standalone A4 exports may contain several rotated log files.
                    // Only bind a continuous capture to the matching installed binary.
                    val inventory = runCatching {
                        context.assets.open("plan-a31-ownership.json").bufferedReader().use { JSONObject(it.readText()) }
                    }.getOrNull()
                    if (inventory != null) report.put("authorityManifest", inventory).put("captureId", initialCaptureId)
                }
                if(a401 && resource==null)report.put("readinessCohorts",A401EditEvidence.cohorts(switches))
                val saved = runCatching { save(context,run,report,summarySuffix) }.isSuccess
                if(a401||overlay?.screenFeeds!=null)a4Saved=saved
                android.util.Log.i("PitwallPlanR","PLAN_R_SCENARIO_REPORT run=$run saved=$saved")
                runCatching { DiagnosticLogs.flushBenchmark(context) }
            }
            fun timeRemainingMs() = budgetMs - (SystemClock.elapsedRealtime()-run)
            if (a22!=null) {
                val terminal = runCatching {
                    // Preserve time for posting the toast and acknowledging it.
                    PlanA22Zip.awaitTerminalIo(timeRemainingMs()-1_000L) {
                        if (qualification) {
                            PlanA31Qualification.finalizeReport(report, PlanA22CampaignMode.QUALIFICATION.pairs(run))
                            val authority = runCatching {
                                context.assets.open("plan-a31-ownership.json").bufferedReader().use { JSONObject(it.readText()) }
                            }.getOrNull()
                            report.put("authorityManifest", authority ?: JSONObject.NULL)
                        }
                        runCatching { PlanA22Zip.checkpoint(context,report) }
                        saveSummary()
                        PlanA22Zip.finish(context,run,budgetMs,report)
                    }
                }
                val saved = terminal.getOrNull()
                when {
                    saved == null -> result = if (terminal.isFailure)
                        "PARTIAL: benchmark results could not be saved"
                    else "PARTIAL: benchmark publication did not finish within budget"
                    else -> {
                        terminalReceipt = saved
                        DiagnosticLogs.append(context,"PLAN_A25_ZIP run=$run "+saved)
                        result = saved.getString("result")
                    }
                }
            } else withContext(NonCancellable+Dispatchers.IO) { saveSummary() }
            if(a401||overlay?.screenFeeds!=null){
                lastA401="A4 $result · "+if(a4Saved)"Saved pitwall-plan-r-$run$summarySuffix.json" else "Save failed"
                running=false
                stopRequested=false
            }
            if(a22!=null)withContext(NonCancellable+Dispatchers.Main.immediate){
                val sent=runCatching {
                    android.widget.Toast.makeText(context,"GrandVisor benchmark: "+result,android.widget.Toast.LENGTH_LONG).show()
                }.isSuccess
                val elapsed=SystemClock.elapsedRealtime()-run
                DiagnosticLogs.append(context,"PLAN_A25_TOAST run=$run dispatched=$sent elapsedMs=$elapsed")
                terminalReceipt?.let { receipt ->
                    val saved = runCatching {
                        PlanA22Zip.awaitTerminalIo(timeRemainingMs()) { PlanA22Zip.complete(context,receipt,sent,elapsed) }
                    }.getOrNull()
                    result=if(saved==true) receipt.getString("result") else "PARTIAL: final acknowledgement unavailable"
                }
                status=(if (qualification) "A3.1 qualification " else "Plan A2.6 campaign ")+result
                if (launch != null) PlanA22Launch.record(launch,PlanA22Launch.Phase.FINISHED,status)
                running=false;stopRequested=false
            }
        }
        // Separate this coroutine from replay orchestration to keep the generated
        // JVM state machines under the method size limit.
        suspend fun executeAutomatic(channels: List<Channel>,anchor: Long): Boolean {
            val metadataOnly = focused && report.optBoolean("metadataOnlyFollowUp")
            if(a22!=null){
                withContext(Dispatchers.IO){PlanA22Zip.checkpoint(context,report.put("result","IN_PROGRESS"))}
                visuals(Triple(originalVisual.first,MapMode.TRACK,true),"A22_REQUIRED_HUD")
                if(!focused && !report.optBoolean("geometryPreviouslyObserved")) {
                    val geometry=JSONObject()
                    report.put("mapGeometry",geometry)
                    app.planA22MapGeometry(geometry,::guard)
                }
                report.put("plannedContinuityArms",if(metadataOnly) 0 else a22.timelineOrder().size)
                    .put("measurementLeadMs",a22.measurementLeadMs)
                report.put("plannedBaselineWindows",if(focused || a22==PlanA22CampaignMode.QUICK)0 else 6)

            }
            if(a2)a2Pairs=PlanA2AutomaticSchedule.pairs(PlanA2AutomaticSchedule.preferred(minOf(channels.size,app.feedSelectionLimit)),run)
            var continuityCompletedSlots=0
            val priorContinuity=report.optJSONArray("previouslyObservedContinuity") ?: JSONArray()
            val pendingContinuity=if(metadataOnly) emptyList() else a22?.timelineOrder()?.indices?.filterNot { index ->
                (0 until priorContinuity.length()).any { priorContinuity.optInt(it,-1)==index }
            }.orEmpty()
            suspend fun saveScenarioProgress() {
                // A phase can finish after the last factor arm, or before
                // the first one. Never reuse stale approval from that arm.
                val qualityMatches=resumeQualitySignature==app.settings.planA22QualitySignature()
                withContext(NonCancellable+Dispatchers.IO) {
                    val networkStable=startingNetwork?.validated==true &&
                        startingNetwork==PlanSProgressiveNetwork.observe(context) &&
                        DefaultNetworkEpoch.snapshot().generation==startingNetworkEpoch
                    val identity=observerApkSha?.matches(Regex("[0-9a-f]{64}"))==true &&
                        BuildConfig.SOURCE_SHA.matches(Regex("[0-9a-f]{40}")) && qualityMatches
                    report.put("networkRouteStable",networkStable).put("artifactIdentityVerified",identity)
                    PlanA22Zip.checkpoint(context,report)
                }
            }
            var baselineStarted=focused || report.optBoolean("hudPreviouslyObserved")
            var phaseFailure:String?=null
            suspend fun continuitySlice(indices:List<Int>):Boolean {
                val mode=a22?:return true
                val pending=indices.filter { it in pendingContinuity }
                if(pending.isEmpty())return true
                phaseFailure=PlanA22ContinuityRunner.run(mode,app,channels,anchor,originalVisual,report,actions,
                    ::guard,::configureA2,::selectOutcome,::visuals,::seek,::rapidSelect,
                    {count->qualityTransition(count,exact1080To540=true)},pending) {
                    saveScenarioProgress()
                }
                if (phaseFailure=="TERMINAL_COMPOSITION_FAILURE_RECOVERABLE" &&
                    app.planA22SelectionSettled && app.planRScenarioPlaybackReady(1)) {
                    configureA2(null,false)
                    saveScenarioProgress()
                    // A settled single-feed control can still run independent pairs.
                    // The failed continuity row remains partial in final coverage.
                    phaseFailure=null
                }
                return phaseFailure==null
            }
            suspend fun baselineSlice():Boolean {
                val mode=a22?:return true
                baselineStarted=true
                configureA2(null,false)
                phaseFailure=PlanA22BaselineRunner.run(mode,app,channels,anchor,
                    Triple(originalVisual.first,MapMode.TRACK,true),report,::guard,::selectOutcome,::visuals,::seek,
                    observe={cell,row,detailed->PlanA22Resume.windowResult(report,row,observeOverlayWithCpu(app,view,context,trial,cell,row,::guard,
                        PlanA2AutomaticSchedule.WINDOW_MS,!detailed,threadEndpoints=true,compactNetwork=true))})
                saveScenarioProgress()
                return phaseFailure==null
            }
            if (focused && a2Pairs.isNotEmpty() && !report.has("metadataFixture")) {
                val fixture = withContext(Dispatchers.IO) {
                    try { PlanA31Qualification.metadataFixture(context) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { JSONObject().put("scope", "CONTROLLED_CACHEABLE_RESPONSE")
                        .put("status", "UNVERIFIED").put("reason", error.javaClass.simpleName) }
                }
                report.put("metadataFixture", fixture)
                saveScenarioProgress()
            }
            val finished=PlanA2AutomaticRunner.run(app,a2Pairs,channels,if(a22!=null)Triple(originalVisual.first,MapMode.TRACK,true)else originalVisual,anchor,run,rows,actions,reported,
                ::guard,::configureA2,::selectOutcome,::visuals,::seek,::coldSingle,
                observe={cell,row,detailed->PlanA22Resume.windowResult(report,row,observeOverlayWithCpu(app,view,context,trial,cell,row,::guard,
                    PlanA2AutomaticSchedule.WINDOW_MS,!detailed,threadEndpoints=a3||detailed,compactNetwork=a22!=null))},
                publish={index,row->withContext(NonCancellable+Dispatchers.IO){
                    if (a22 == null) save(context,run,JSONObject().put("kind",if(a3)"A3_AUTOMATIC_ARM" else "A2_AUTOMATIC_ARM").put("run",run)
                        .put("sourceSha",BuildConfig.SOURCE_SHA).put("device",Build.FINGERPRINT)
                        .put("apkSha256",observerApkSha?:JSONObject.NULL).put("orderSeed",run)
                        .put("physicalAcceptance","UNVERIFIED").put("arm",row),if(a3)"-a3-$index" else "-a2-$index")
                    if(a22!=null){
                        val pair=a2Pairs.firstOrNull{row.optString("cell") in setOf(it.armId(false),it.armId(true))}
                        val stable=startingNetwork?.validated==true&&startingNetwork==PlanSProgressiveNetwork.observe(context)&&
                            DefaultNetworkEpoch.snapshot().generation==startingNetworkEpoch
                        val verified=observerApkSha?.matches(Regex("[0-9a-f]{64}"))==true&&BuildConfig.SOURCE_SHA.matches(Regex("[0-9a-f]{40}"))&&
                            resumeQualitySignature==app.settings.planA22QualitySignature()
                        val receipts=report.getJSONArray("sealedPairReceipts")
                        if(pair!=null)PlanA22Resume.seal(receipts,rows,pair,run,stable,verified)
                        // Private journal first. The verified campaign ZIP contains
                        // every arm, including the first half of an interrupted pair.
                        report.put("networkRouteStable",stable).put("artifactIdentityVerified",verified)
                        PlanA22Zip.checkpoint(context,report)
                    }
                }},budgetMs=budgetMs,reserveMs=if(a22!=null)PlanA22CampaignMode.FINALIZATION_MS else PlanA2AutomaticSchedule.RESTORE_RESERVE_MS,
                measurementLeadMs=a22?.measurementLeadMs?:5_000L,reuseOverlayScene=a22==PlanA22CampaignMode.COMPLETE || qualification,
                beforePair={index->
                    when {
                        a22==PlanA22CampaignMode.COMPLETE&&index in listOf(3,7,11)->{
                            val first=continuityCompletedSlots
                            continuityCompletedSlots+=2
                            continuitySlice(listOf(first,first+1))
                        }
                        // Collect the six independent HUD windows before the
                        // first destructive replacement stress sequence.
                        (a22==PlanA22CampaignMode.COMPLETE || qualification)&&index==2&&!baselineStarted->baselineSlice()
                        else->true
                    }
                })
            if(!finished){
                measurementDeadlineReached=a22!=null&&(0 until rows.length()).any{
                    rows.optJSONObject(it)?.optString("result")==PlanA25CampaignDisposition.NOT_RUN_BUDGET
                }
                result=if(measurementDeadlineReached)"PARTIAL: Plan A2.6 budget insufficient for next paired window"
                else "PARTIAL: "+(phaseFailure?:PlanA2AutomaticRunner.screeningCompletion(rows,a2Pairs))
                if (!focused || measurementDeadlineReached || !app.planA22SelectionSettled ||
                    !app.planRScenarioPlaybackReady(app.tiles.size)) return false
                guard()
                report.put("focusedPairExecutionFailure", result)
            } else result=PlanA2AutomaticRunner.screeningCompletion(rows,a2Pairs)
            if(a22!=null){
                // Measurement pairs precede repeated continuity actions:
                // earlier campaigns starved all 30 arms on one failure.
                val pairResult=result
                result="PARTIAL: continuity or HUD screening not finished"
                if(!baselineStarted&&!baselineSlice()){result="PARTIAL: "+phaseFailure;return false}
                if(continuityCompletedSlots<a22.timelineOrder().size&&!continuitySlice(a22.timelineOrder().indices.drop(continuityCompletedSlots))){
                    result="PARTIAL: "+phaseFailure;return false
                }
                val continuity=report.optJSONArray("continuity")?:JSONArray()
                val continuityComplete=pendingContinuity.all { index ->
                    (0 until continuity.length()).any {
                        val row=continuity.optJSONObject(it)
                        row?.optInt("index",-1)==index && row.optString("result")=="OBSERVED_INTERNAL_ONLY"
                    }
                }
                val expectedWindows=if(a22==PlanA22CampaignMode.QUICK) emptyList()
                    else PlanA22CampaignMode.hudWindows.map { it.first }
                val baselineComplete=focused || report.optBoolean("hudPreviouslyObserved") ||
                    (PlanA22Resume.completedHud(report,expectedWindows) &&
                        (a22!=PlanA22CampaignMode.COMPLETE && !qualification ||
                            report.optJSONArray("baselineWindows")?.optJSONObject(0)?.optInt("feeds")==4))
                val canvasDisposition=PlanA22Resume.canvasDisposition(report)
                report.put("adaptiveCanvasDisposition",canvasDisposition)
                result=when {
                    metadataOnly && report.optJSONArray("sealedPairReceipts")?.length() == 1 ->
                        "Metadata comparison verified. Earlier continuity results kept separately."
                    metadataOnly -> "PARTIAL: metadata comparison unverified. Earlier continuity results kept separately."
                    !continuityComplete->"PARTIAL: continuity unavailable; "+pairResult
                    canvasDisposition=="UNVERIFIED" ->
                        "PARTIAL: adaptive canvas continuity unavailable; "+pairResult
                    !baselineComplete->"PARTIAL: HUD baseline unavailable; "+pairResult
                    a22==PlanA22CampaignMode.EXTENDED && report.optJSONObject("endurance")?.optString("result")!="OBSERVED_INTERNAL_ONLY"->
                        "PARTIAL: endurance interval unverified; "+pairResult
                    !focused && !report.optBoolean("geometryPreviouslyObserved") && !PlanA22Resume.completedGeometry(report)->
                        "PARTIAL: map geometry unavailable or failed; "+pairResult
                    !report.optBoolean("renditionPreviouslyObserved") && !PlanA22Resume.completedRendition(report) ->
                        "PARTIAL: exact rendition transition failed or unavailable; "+pairResult
                    focused && report.optJSONArray("sealedPairReceipts")?.length() != 1 ->
                        "PARTIAL: focused metadata pair unqualified; both continuity rounds observed"
                    focused -> "Focused follow-up complete"
                    report.optJSONArray("historicalPairIds") != null->"Follow-up: $pairResult (earlier APK results separate)"
                    PlanA22Resume.protectedVideo(report)->"$pairResult (protected replay only, clear canvas untested)"
                    else->pairResult
                }
            }
            return true
        }
        // Only the programme has an active Media3 player. A verified standby
        // may be an idle player or a descriptor with no player at all.
        private data class AvcStandbys(val parked: Int, val descriptors: Int, val ownerId: Long?,
                                       val programmeVisible: Boolean, val programmeDetached: Boolean) {
            fun annotate(sample: JSONObject) = sample.put("parkedAvcPlayers", parked).put("avcDescriptors", descriptors)
                .put("avcProgrammeOwnerId", ownerId ?: JSONObject.NULL)
                .put("avcProgrammeVisible", programmeVisible)
                .put("detachedAvcProgramme", programmeDetached)
        }

        private fun avcStandbys(): AvcStandbys {
            var parked = 0
            var descriptors = 0
            val programme = app.benchmarkPlaybackOwner
            for (tile in app.tiles) {
                val feed = tile.feed
                if (feed === programme || !feed.parkedAvcStandby) continue
                if (feed.isDescriptorOnly) descriptors++
                else if (feed.playerOrNull != null) parked++
            }
            return AvcStandbys(parked, descriptors, programme?.planA31Endpoint()?.id,
                programme != null && app.tiles.any { it.feed === programme },
                programme != null && app.ownsDetachedAvcClock(programme))
        }

        // After AVC retirement the programme has new decoder counters.
        // Compare two outputs on that same counter, never across restarts.
        private inner class DirectMotion {
            private var counters: Any? = null
            private var first = 0

            fun advancing(): Boolean {
                val feed = app.tiles.singleOrNull()?.feed
                val current = feed?.playerOrNull?.videoDecoderCounters
                if (feed == null || current == null || app.avcCodecs.count != 0 ||
                    feed.activeVideoDecoderCount != 1 || !app.a401SingleReady()) {
                    counters = null
                    return false
                }
                if (counters !== current) {
                    counters = current
                    first = feed.renderedVideoFrames
                }
                return feed.renderedVideoFrames - first >= 2
            }
        }

        private suspend fun runResources(mode:A4ResourceRun, allChannels:List<Channel>) {
            val eligible=PlanA401.eligible(allChannels).take(app.feedSelectionLimit)
            val orderSeed=if(mode==A4ResourceRun.STEADY) contentId.toString().hashCode().toLong() else run
            val windows=mode.windows(orderSeed)
            val network = DefaultNetworkEpoch.snapshot().takeIf { it.known }
                ?: throw Stopped("Default network is not observable")
            report.put("resourceSchema",1).put("resourceBudgetMs",mode.budgetMs)
                .put("resourceNetworkEpoch", network.generation)
                .put("bothOverlays",app.mapMode!=MapMode.OFF && app.towerOpen)
                .put("inputChannels",JSONArray(eligible.map { it.channelId?.toString() ?: it.title }))
                .put("initialPositionMs",app.castFramePositionMs).put("replayDurationMs",app.durationMs)
            val needed=windows.maxOrNull()?:2
            if(mode==A4ResourceRun.RACE && app.castFramePositionMs>60_000L)
                throw Stopped("Start the race-length run in the first minute of the replay")
            if(eligible.size<needed || eligible.first()!=originalChannel)
                throw Stopped("Need F1 Live and ${needed-1} onboards")
            val evidence=JSONArray()
            report.put("workload",mode.name).put("resourceWindows",evidence)
                .put("orderSeed",orderSeed).put("order",JSONArray(windows))
                .put("appVersion",BuildConfig.VERSION_NAME).put("thermalAdaptation",initialThermalPolicy.enabled)
                .put("thermalPolicyGenerationNs",initialThermalPolicy.generationNs)
            // The retirement fence records Rust authority, which normally
            // stays enabled during playback. Sample actual transitions separately.
            fun PlanA31Retirement.OwnerFence.resourceJson() = json()
                .put("rustSelectionEnabled",selection)
                .put("selection",!app.planA22SelectionSettled)
            suspend fun point():DeviceSample {
                guard()
                val device=sample(context,outputDisplayId=app.benchmarkPlaybackOwner?.planSOutputDisplayId())
                guard()
                if (DefaultNetworkEpoch.snapshot() != network ||
                    device.evidence.optLong("defaultNetworkEpoch", -1L) != network.generation ||
                    !device.evidence.optBoolean("networkValidated")) throw Stopped("Network changed during resource sampling")
                return device
            }
            suspend fun settle(count:Int) {
                await("Playback did not settle after selection",20_000L) {
                    if(count==1)app.a401SingleReady() else app.planRScenarioPlaybackReady(count) &&
                        app.planA22SelectionSettled && app.benchmarkPlaybackOwner?.let {
                            app.installedAtlasFor(it)?.encodedSlots==count ||
                                app.pickerAvcMoving(Long.MIN_VALUE) && app.avcHandoff.resourceWindow()?.feeds == count
                        }==true
                }
            }
            // Checkpoint only complete observations. An interrupted window must
            // start over, so cooling time never lowers measured CPU or frame rate.
            val pauses=JSONArray()
            report.put("thermalCheckpoints",pauses)
            suspend fun coolIfNeeded():Boolean {
                guard()
                if(app.playbackThermalStatus<PowerManager.THERMAL_STATUS_SEVERE)return false
                val owner=app.benchmarkPlaybackOwner ?: throw Stopped("Missing owner at thermal pause")
                if(!app.playing || alternateSelection!=null || !app.planA22SelectionSettled)
                    throw Stopped("Thermal pause during a transition")
                val generation=app.planRHostGeneration
                val start=SystemClock.elapsedRealtime()
                val checkpoint=JSONObject().put("atMs",start-run).put("positionMs",app.castFramePositionMs)
                    .put("cycles",report.optInt("completedCycles",0))
                    .put("completeWindows",(0 until evidence.length()).count { evidence.getJSONObject(it).has("metrics") })
                pauses.put(checkpoint)
                app.togglePlay()
                expectedPlaying=false
                pausedByRunner=true
                status="A4 · Cooling down · Playback paused"
                withContext(Dispatchers.IO) {
                    save(context,run,report,"-a4-pause-"+pauses.length())
                }
                while(true) {
                    guard()
                    if(owner!==app.benchmarkPlaybackOwner || generation!=app.planRHostGeneration)
                        throw Stopped("Playback changed while cooling")
                    if(app.playbackThermalStatus<PowerManager.THERMAL_STATUS_SEVERE)break
                    if(SystemClock.elapsedRealtime()-start>=180_000L)throw Stopped("Cooling time limit")
                    delay(500L)
                }
                app.togglePlay()
                expectedPlaying=true
                pausedByRunner=false
                settle(expected.size)
                checkpoint.put("resumedAtMs",SystemClock.elapsedRealtime()-run)
                return true
            }
            suspend fun choose(count:Int, label:String) {
                coolIfNeeded()
                status=label
                val target=eligible.take(count)
                if(app.tiles.map { it.channel }.toSet() != target.toSet()) {
                    val revision=app.playbackActionErrorRevision
                    val previous=app.latestSelectionId
                    alternateSelection=target.toSet()
                    if(!app.planVScenarioPickerSelect(checkNotNull(contentId),target,0,false) ||
                        app.latestSelectionId<=previous)throw StageTimeout("Resource picker refused")
                    val id=app.latestSelectionId
                    val direct = DirectMotion()
                    await("Resource motion unverified",20_000L) {
                        if(app.playbackActionErrorRevision!=revision || app.latestSelectionId!=id)
                            throw StageTimeout("Resource change interrupted")
                        if (app.tiles.map { it.channel }.toSet()!=alternateSelection) return@await false
                        if (app.observedSelectionMotion(id)) return@await true
                        // Direct video has no atlas. Require two further outputs on
                        // the same active counter, only for resource stabilization.
                        count == 1 && direct.advancing()
                    }
                    expected=checkNotNull(alternateSelection)
                    alternateSelection=null
                }
                settle(count)
            }
            settle(1)
            if(mode==A4ResourceRun.CYCLES){
                report.put("cycleEvidenceVersion",1)
                var previous=app.latestSelectionId
                for (i in 0..100) {
                    val row=JSONObject().put("cycle",i)
                    if(i>0) {
                        choose(2,"Cycle $i/100 · Add")
                        val added=app.latestSelectionId
                        choose(1,"Cycle $i/100 · Remove")
                        val removed=app.latestSelectionId
                        if(!A4ResourceRun.completedPair(previous,added,removed))
                            throw Stopped("Missing add or removal at cycle $i")
                        row.put("addTrace",added)
                        previous=removed
                    }
                    val owners=app.planA31OwnerFence()
                    row.put("selectionTrace",previous).put("owners",owners.resourceJson())
                    if(i%5==0) {
                        row.put("device",point().json())
                        row.put("memoryOwners",withContext(Dispatchers.IO) { A4ResourceRun.cycleMemory() })
                        guard()
                        if(app.latestSelectionId!=previous || owners!=app.planA31OwnerFence() || !app.a401SingleReady())
                            throw Stopped("Playback changed during memory measurement at cycle $i")
                    }
                    evidence.put(row)
                    report.put("completedCycles",i)
                }
                return
            }
            report.put("sampleClockVersion",1)
            var index=0
            while(index<windows.size) {
                val count=windows[index]
                choose(count,"A4 · $count feeds")
                coolIfNeeded()
                val anchor=if(mode==A4ResourceRun.STEADY) {
                    val target=A4ResourceRun.steadyAnchorMs(index,app.durationMs,initialSpeed)
                        ?: throw Stopped("Replay too short for a matched window")
                    seek(target-5_000L,"RESOURCE_ALIGN_$index")
                    await("Replay alignment timed out",15_000L) { app.castFramePositionMs>=target }
                    target
                } else null
                val windowPosition=app.castFramePositionMs
                if(anchor!=null && windowPosition-anchor !in 0L..500L)
                    throw Stopped("Replay moved outside the matched window")
                if(mode==A4ResourceRun.RACE && windowPosition>90_000L)
                    throw Stopped("Race start missed while preparing the feeds")
                val duration=when(mode){
                    A4ResourceRun.SCREEN->12_000L
                    A4ResourceRun.STEADY->60_000L
                    A4ResourceRun.ENDURANCE->1_800_000L
                    A4ResourceRun.RACE->((app.durationMs-app.castFramePositionMs-5000L)/initialSpeed.toDouble()).toLong()
                    else->error("cycle mode")
                }
                if(duration<12_000L || duration*initialSpeed>app.durationMs-app.castFramePositionMs)
                    throw Stopped("Insufficient replay remaining")
                val owner=app.benchmarkPlaybackOwner ?: throw StageTimeout("Player is missing")
                val samples=JSONArray()
                val row=JSONObject().put("feeds",count).put("samples",samples).put("requestedMs",duration).put("positionMs",windowPosition)
                if(anchor!=null)row.put("matchedAnchorMs",anchor)
                evidence.put(row)
                val start=point()
                val programmePlayer=owner.player
                val programmeId=owner.planA31Endpoint().id
                val startPosition=programmePlayer.currentPosition
                row.put("measuredPositionMs",startPosition)
                if (anchor != null && startPosition - anchor !in 0L..500L)
                    throw Stopped("Resource inventory missed the matched replay window")
                val cacheStart=app.archiveResourceSnapshot()
                val avc = app.avcHandoff.resourceWindow()?.takeIf { count > 1 && app.pickerAvcMoving(Long.MIN_VALUE) }
                val generation = if (avc == null) null else app.avcCodecs.activeGeneration()
                val standbys = if (avc == null) null else avcStandbys()
                row.put("frameSource", if (avc == null) "MEDIA3_OUTPUT" else "AVC_MOVING_TEXTURE")
                    .put("avcGeneration",generation)
                val frames=avc?.updates ?: owner.renderedVideoFrames.toLong()
                val counters=owner.player.videoDecoderCounters
                val dropped=counters?.droppedBufferCount
                val startedThermal=start.thermal
                var severeAt:Long?=null
                var priorFrames=frames
                var priorTime=start.elapsed
                var priorPosition=startPosition
                var sampleClockValid=true
                val installed=app.installedAtlasFor(owner)
                val videoRoute=when {
                    avc != null -> "AVC_MOVING_TEXTURE"
                    installed != null -> "MEDIA3_ATLAS"
                    else -> "MEDIA3_DIRECT"
                }
                row.put("videoRoute",videoRoute)
                if (avc == null && installed != null) row.put("installedAtlas",JSONObject()
                    .put("slots",installed.encodedSlots)
                    .put("displayWidth",installed.displayWidth).put("displayHeight",installed.displayHeight)
                    .put("codedWidth",installed.codedWidth).put("codedHeight",installed.codedHeight))
                val sourceHeights=app.tiles.map { app.actualSourceRendition(it.feed.sourceStream.profileLabel)?.second }
                row.put("sourceHeights",JSONArray(sourceHeights)).put("startingThermal",startedThermal)
                val underruns=owner.observedAudioUnderruns
                var last=start
                var peak=start.pss
                var stable=frames>=0 && (if (avc != null) generation != null else counters!=null) && sourceHeights.all { it!=null && it>0 }
                val initialParkedArchive = if (avc == null) app.resourceParkedArchiveOwners(owner) else null
                fun record() {
                    // Read the actual programme position for both routes. A stall
                    // followed by catch-up can pass a start/end-only clock check.
                    val currentOwner=app.benchmarkPlaybackOwner
                    val currentPlayer=currentOwner?.playerOrNull
                    val ownerId=currentOwner?.planA31Endpoint()?.id
                    val playing=currentPlayer?.isPlaying == true
                    val position=if (last === start) startPosition else currentPlayer?.currentPosition ?: -1L
                    val elapsed=last.elapsed-priorTime
                    val advance=position-priorPosition
                    val expectedStep=(elapsed*initialSpeed.toDouble()).toLong()
                    val expectedTotal=((last.elapsed-start.elapsed)*initialSpeed.toDouble()).toLong()
                    if (currentOwner !== owner || currentPlayer !== programmePlayer || ownerId != programmeId ||
                        !playing || position !in 0L..app.durationMs || advance < 0 ||
                        kotlin.math.abs(advance-expectedStep)>500 ||
                        kotlin.math.abs(position-startPosition-expectedTotal)>500) sampleClockValid=false
                    val owners=app.planA31OwnerFence()
                    val current = if (avc == null) null else app.avcHandoff.resourceWindow()
                    val currentGeneration=if (avc == null) null else app.avcCodecs.activeGeneration()
                    val observed = if (avc == null) null else avcStandbys()
                    val parked = observed?.parked ?: 0
                    val parkedArchive = if (avc == null) app.resourceParkedArchiveOwners(owner) else null
                    val descriptors = observed?.descriptors ?: 0
                    val programmeDetached = observed?.programmeDetached == true
                    val routeValid = if (avc != null) {
                        generation == currentGeneration && current?.feeds == count &&
                            current.gaps == avc.gaps && current.dropped == avc.dropped &&
                            count in 2..8 && observed != null && observed == standbys &&
                            observed.programmeVisible != observed.programmeDetached &&
                            parked + descriptors == count - (if (programmeDetached) 0 else 1) &&
                            app.benchmarkPlaybackOwner === owner && owner.playerOrNull?.isPlaying == true &&
                            app.pickerAvcMoving(Long.MIN_VALUE)
                    } else app.installedAtlasFor(owner)===installed && (count==1 || installed?.encodedSlots==count) &&
                        parkedArchive != null && parkedArchive.size < count &&
                        parkedArchive.map { it.getLong("id") } == initialParkedArchive?.map { it.getLong("id") }
                    if(app.benchmarkPlaybackOwner!==owner || owners.videoDecoders!=1 ||
                        owners.localPlayers!=1+parked+(parkedArchive?.size ?: 0) ||
                        !routeValid ||
                        !app.planRScenarioPlaybackReady(count) || last.pss<=0 ||
                        owner.observedAudioUnderruns!=underruns) stable=false
                    val currentFrames=if (avc == null) owner.renderedVideoFrames.toLong() else current?.updates ?: -1L
                    if(last.elapsed-priorTime>6_500L || last.elapsed-priorTime>=1000L && currentFrames<=priorFrames) stable=false
                    if(avc == null && owner.playerOrNull?.videoDecoderCounters!==counters || app.tiles.map {
                        app.actualSourceRendition(it.feed.sourceStream.profileLabel)?.second }!=sourceHeights) stable=false
                    if(last.thermal>=PowerManager.THERMAL_STATUS_SEVERE && severeAt==null)
                        severeAt=last.elapsed-start.elapsed
                    val sample = last.json().put("owners",owners.resourceJson()).put("frames",currentFrames)
                        .put("mediaOwnerId",ownerId ?: JSONObject.NULL).put("mediaPositionMs",position)
                        .put("mediaPlaying",playing).put("avcGeneration",currentGeneration)
                        .put("audioUnderruns",owner.observedAudioUnderruns-underruns)
                        .put("parkedAvcPlayers",parked).put("avcDescriptors",descriptors)
                        .put("avcGaps",current?.gaps)
                        .put("dropped",when {
                            avc != null -> current?.let { it.dropped-avc.dropped } ?: JSONObject.NULL
                            counters==null || dropped==null -> JSONObject.NULL
                            else -> counters.droppedBufferCount-dropped
                        })
                    if (avc == null)
                        sample.put("parkedArchivePlayers", parkedArchive?.let { JSONArray(it) } ?: JSONObject.NULL)
                    if (avc != null) app.avcHandoff.resourceCpuSample()?.let { measured ->
                        fun stage(ns: Long, calls: Long) = JSONObject().put("cpuNs", ns).put("calls", calls)
                        sample.put("avcAppCpu", JSONObject().put("scope", "APP_THREAD_CPU")
                            .put("available", measured.available)
                            .put("extract", stage(measured.extractNs, measured.extractCalls))
                            .put("pack", stage(measured.packNs, measured.packCalls))
                            .put("unpack", stage(measured.unpackNs, measured.unpackCalls))
                            .put("i420", stage(measured.i420Ns, measured.i420Calls))
                            .put("render", stage(measured.renderNs, measured.renderCalls))
                            .put("swap", stage(measured.swapNs, measured.swapCalls))
                            .put("textureTransfer", JSONObject()
                                .put("bytes", measured.textureBytes)
                                .put("uploads", measured.textureUploads)
                                .put("reuses", measured.textureReuses)))
                    }
                    samples.put(observed?.annotate(sample) ?: sample)
                    priorTime=last.elapsed
                    priorPosition=position
                    priorFrames=currentFrames
                    peak=maxOf(peak,last.pss)
                }
                record()
                val threadStart = if (mode == A4ResourceRun.SCREEN) null else withContext(Dispatchers.IO) {
                    SystemClock.elapsedRealtime() to PlanAThreadCpuSampler.sample()
                }
                var interrupted=false
                while(last.elapsed-start.elapsed<duration) {
                    val left=duration-(last.elapsed-start.elapsed)
                    status="A4 · ${index+1}/${windows.size} · $count feeds · ${(left+999)/1000}s remaining"
                    val next=SystemClock.elapsedRealtime()+minOf(left,5000L)
                    while(SystemClock.elapsedRealtime()<next){
                        guard()
                        if(app.playbackThermalStatus>=PowerManager.THERMAL_STATUS_SEVERE) break
                        delay(250L)
                    }
                    last=point()
                    record()
                    if(coolIfNeeded()){
                        interrupted=true
                        break
                    }
                }
                if(interrupted) {
                    evidence.remove(evidence.length()-1)
                    if(anchor==null)seek(windowPosition,"RESOURCE_RESTART_WINDOW")
                    continue
                }
                if (threadStart != null) {
                    val threadEnd = withContext(Dispatchers.IO) {
                        SystemClock.elapsedRealtime() to PlanAThreadCpuSampler.sample()
                    }
                    row.put("threadCpuEvidence", PlanAThreadCpuSampler.compare(threadStart.second, threadEnd.second,
                        "RESOURCE_CLOCK_SAMPLED_ONLY")
                        .put("startElapsedMs", threadStart.first).put("endElapsedMs", threadEnd.first)
                        .put("windowStartElapsedMs", start.elapsed).put("windowEndElapsedMs", last.elapsed))
                }
                index++
                val power=powerStatus(samples)
                row.put("powerStatus",power)
                    .put("cacheLookupDeltas",app.archiveResourceDeltas(cacheStart))
                val energy=if(power=="DEVICE_DISCHARGE_NOT_APP_ATTRIBUTION")
                    start.energyNwh-last.energyNwh else null
                val endPosition=priorPosition
                val wallMs=last.elapsed-start.elapsed
                val expectedAdvance=(wallMs * initialSpeed.toDouble()).toLong()
                val remaining=app.durationMs-endPosition
                val advanced=endPosition-startPosition
                val onClock=sampleClockValid && kotlin.math.abs(advanced-expectedAdvance)<=500 &&
                    (mode!=A4ResourceRun.RACE || remaining in 0L..5500L)
                row.put("endPositionMs",endPosition).put("remainingMs",remaining)
                    .put("expectedAdvanceMs",expectedAdvance).put("mediaAdvanceMs",advanced)
                    .put("clockVerified",onClock)
                stable=stable && onClock
                row.put("firstSevereMs",severeAt?:JSONObject.NULL)
                row.put("metrics",A4ResourceRun.assessment(count,last.elapsed-start.elapsed,last.cpu-start.cpu,
                    peak,priorFrames-frames,energy,stable))
            }
            choose(1,"A4 · Restore F1 Live")
        }

        private suspend fun runA401(allChannels:List<Channel>, anchor:Long) {
            val catalog=PlanA401.eligible(allChannels)
            val capacity=minOf(catalog.size,app.feedSelectionLimit)
            val boot = runCatching { android.provider.Settings.Global.getInt(context.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT) }.getOrNull()?.takeIf { it >= 0 }
            val qualityOverrides = app.settings.planA22QualitySignature()
            val thermalAdaptation = initialThermalPolicy.enabled
            report.put("appVersion",BuildConfig.VERSION_NAME).put("appVersionCode",BuildConfig.VERSION_CODE)
                .put("testSchemaVersion", 1).put("bootCount", boot ?: JSONObject.NULL)
                .put("qualityOverrides", qualityOverrides).put("thermalAdaptation", thermalAdaptation)
                .put("feedPolicy","F1_LIVE_AND_DRIVER_ONBOARDS_ONLY")
                .put("driverCount",(catalog.size-1).coerceAtLeast(0))
                .put("selectionLimit",app.feedSelectionLimit)
                .put("skippedFeedCounts",JSONArray(listOf(2,3,4,5,8).filter { it>capacity }))
            if (capacity<2) throw Stopped("F1 Live and at least one driver onboard are required")
            val capture = (if (pairedPicks) app.manualCameraOrder.pairedOrder(contentId, catalog, capacity)
                else app.manualCameraOrder.capturedOrder(contentId, catalog))?.takeIf {
                it.channels.size <= capacity && app.durationMs - it.positions.last() > 120_000
            }
            val channels=if(capture==null) catalog else capture.channels+catalog.filterNot { it in capture.channels }
            val capturedStart=capture?.positions?.first()?.minus(2_000L)?.coerceAtLeast(0L)
            fun memorySample():JSONObject {
                val vm=Runtime.getRuntime()
                return JSONObject().put("elapsedMs",SystemClock.elapsedRealtime()-run)
                    .put("javaUsedBytes",vm.totalMemory()-vm.freeMemory())
                    .put("nativeAllocatedBytes",android.os.Debug.getNativeHeapAllocatedSize())
            }
            val ladder=if (pairedPicks) emptyList() else PlanA401.ladder(capacity)
            val steps=if (pairedPicks) PlanA401.pairedPicks(capacity) else ladder+PlanA401.steps(capacity)
            if (pairedPicks && steps.isEmpty()) throw Stopped("Two driver onboards and F1 Live are required")
            plannedSwitches=steps.size
            if(steps.isEmpty())throw Stopped("A4-01 needs at least two available feeds")
            report.put("capturedChannelOrder",capture!=null)
                .put("qualityPolicy","CURRENT_USER_SETTINGS").put("physicalInput","NOT_INJECTED")
            val baselineRevision=app.playbackActionErrorRevision
            await("Initial single feed did not settle"){
                if(app.playbackActionErrorRevision!=baselineRevision)throw StageTimeout("Initial camera retirement failed")
                app.a401SingleReady()
            }
            val initialOwner = app.benchmarkPlaybackOwner
            val initialMime = initialOwner?.playerOrNull?.videoFormat?.sampleMimeType
            val initialRoute = when {
                initialOwner?.archiveSceneSession != null -> "FINITE_ARCHIVE"
                initialMime != null -> "DIRECT:$initialMime"
                else -> "UNKNOWN"
            }
            report.put("route", initialRoute).put("videoProtection", app.benchmarkVideoProtection)
            if(capturedStart!=null)seek(capturedStart,"CAPTURED_REPLAY_POSITION")
            else if(anchor<originalPosition)seek(anchor,"A4_REPLAY_RUNWAY")
            var firstFailure:StageTimeout?=null
            var resumeAt=0
            val skipped=JSONArray()
            report.put("dependentStepsSkipped",skipped)
            var previousOwner:FeedPlayer?=null
            for((index,step) in steps.withIndex()){
                guard()
                if (app.settings.planA22QualitySignature() != qualityOverrides ||
                    VideoThermalBudget.adaptationEnabled != thermalAdaptation)
                    throw Stopped("Settings changed during the camera switch benchmark")
                if(index<resumeAt){
                    skipped.put(index)
                    continue
                }
                val target=capture?.positions?.getOrNull(index)
                // Align Apply to the original media clock, including the picker dwell.
                // Never rewind a slow action to make its successor look faster.
                if(target!=null && index<=4){
                    val lead=if(step.operation=="REMOVE") 0L else step.dwellMs
                    await("Replay clock stopped before recorded input",PlanA401.MAX_INPUT_GAP_MS){
                        app.castFramePositionMs+lead>=target
                    }
                }
                val chosen=step.slots.map { channels[it] }
                val previous=app.latestSelectionId
                val revision=app.playbackActionErrorRevision
                val tileRemoval=index<ladder.size && step.operation=="REMOVE"
                val name="A4_${if(tileRemoval) "TILE" else step.operation}_$index"
                val retireBeforeEight=chosen.size==1 && steps.getOrNull(index+1)?.slots?.size==8
                val programmeAtInput=app.captionSourceFeed
                val avcGenerationAtInput=app.avcCodecs.activeGeneration()
                val avcProgrammeAtInput=if (avcGenerationAtInput != null) programmeAtInput?.planA31Endpoint()?.id else null
                val paced=CameraPacing.pacedRenders
                val position=app.castFramePositionMs
                val before=app.tiles.map { it.channel }
                val directBaseline = if (chosen.size == 8 && before.size == 1 && app.a401SingleReady() &&
                    app.avcCodecs.count == 0 && app.planA31OwnerFence().localPlayers == 1)
                    app.benchmarkPlaybackOwner?.takeIf { it.archiveVideoGraph == null && it.activeVideoDecoderCount == 1 }
                    else null
                val bufferBefore=app.benchmarkPlaybackOwner?.playerOrNull?.totalBufferedDuration
                val heatBefore=app.thermal
                val started=SystemClock.elapsedRealtime()
                var failed:StageTimeout?=null
                var ready=false
                var firstSingleNs:Long?=null
                val returningAvc = chosen.size == 1 && app.avcHandoff.phase != null
                val direct = if (tileRemoval && returningAvc) DirectMotion() else null
                fun observeSingle():Boolean {
                    if (!app.a401SingleReady() || direct?.advancing() == false) return false
                    if (firstSingleNs==null) firstSingleNs=System.nanoTime()
                    return true
                }
                try {
                    if(tileRemoval){
                        action(name){
                            val tile=app.tiles.single { it.channel !in chosen }
                            val failure=app.playbackActionErrorRevision
                            alternateSelection=chosen.toSet()
                            app.benchmarkRemoveTile(tile)
                            await("Tile removal did not commit",10_000L){
                                if(app.playbackActionErrorRevision!=failure)throw StageTimeout("Tile removal failed")
                                app.tiles.map { it.channel }.toSet()==alternateSelection
                            }
                            expected=chosen.toSet()
                            alternateSelection=null
                            // Replay inter-click delays without waiting for the old graph
                            // to retire. Fence the final change before starting a new picker.
                            if(step.dwellMs>0) delay((step.dwellMs-(SystemClock.elapsedRealtime()-started)).coerceAtLeast(0L))
                            else await("Return to single did not settle"){
                                if(app.playbackActionErrorRevision!=failure)throw StageTimeout("Camera retirement failed")
                                observeSingle()
                            }
                            guard()
                            if(app.playbackActionErrorRevision!=failure)throw StageTimeout("Tile removal interrupted")
                        }
                    }else{
                        pickerAction=PlanVPickerComparison.Input(step.dwellMs,step.dwellMs>0)
                        // Include final retirement in the audio and resource window.
                        // Layout/motion clocks still come from the original handler.
                        if ((index==steps.lastIndex || retireBeforeEight) && chosen.size==1) {
                            val problem=selectOutcome(chosen,name) {
                                await("Final single feed did not settle") {
                                    if(app.playbackActionErrorRevision!=revision)throw StageTimeout("Final camera retirement failed")
                                    observeSingle()
                                }
                            }
                            if (problem!=null) throw StageTimeout(problem)
                        } else select(chosen,name)
                    }
                    ready=true
                    val until=SystemClock.elapsedRealtime()+4000
                    // A confirmed return to the programme cannot later add an
                    // atlas swap to this trace. Preserve the missing EGL receipt.
                    while(!returningAvc && (!tileRemoval || step.dwellMs==0L) && SystemClock.elapsedRealtime()<until){
                        guard()
                        if(app.selectionMeasurementDone(previous))break
                        delay(50)
                    }
                } catch (failure: StageTimeout) {
                    failed=failure
                    if(firstFailure==null)firstFailure=failure
                } finally {
                    pickerAction=null
                    val labels=app.tiles.map { it.feed.sourceStream.profileLabel }.toSet()
                    val lastAction=actions.optJSONObject(actions.length()-1)
                    if (ready && lastAction?.optString("action")==name &&
                        lastAction.optJSONObject("programmeAudioContinuity")?.optString("sinkProgress")=="NO_PROGRESS") {
                        PlanA401.completeShortAudioObservation(lastAction,app.planRDecoderLifecycle(),
                            programmeAtInput!=null && programmeAtInput===app.captionSourceFeed,
                            app.mutedAll,SystemClock.elapsedRealtime())
                    }
                    val measuredTrace=app.planVLatestSelectionTrace()
                    val row=PlanA401.measure(step,previous,measuredTrace,labels,
                        ready && app.tiles.map{it.channel}.toSet()==chosen.toSet(),tileRemoval,before.size)
                        .put("action",name).put("positionBeforeActionMs",position)
                        .put("memoryAfter",memorySample()).put("stepIndex",index).put("priorChannelIds",JSONArray(before.map { it.channelId }))
                        .put("failureReason",failed?.message ?: JSONObject.NULL)
                        .put("bufferBeforeMs",bufferBefore ?: JSONObject.NULL)
                        .put("bufferAfterMs",app.benchmarkPlaybackOwner?.playerOrNull?.totalBufferedDuration ?: JSONObject.NULL)
                        .put("thermalBefore",heatBefore).put("thermalAfter",app.thermal)
                        .put("recordedActivationPositionMs",target ?: JSONObject.NULL)
                        .put("requestedChannelIds",JSONArray(chosen.map { it.channelId }))
                        .put("driverNumbers",JSONArray(chosen.mapNotNull { it.racingNumber }))
                        .put("renditionHeights",JSONObject().also { sizes ->
                            labels.forEach { sizes.put(it,app.actualSourceRendition(it)?.second ?: JSONObject.NULL) }
                        })
                    row.put("avcPhase", app.avcHandoff.phase?.name ?: JSONObject.NULL)
                        .put("avcCodecOwnership", app.avcCodecs.report())
                        .put("observedVideoDecoders", app.observedActiveVideoDecoders)
                    if (app.avcHandoff.phase != null) {
                        val standbys = avcStandbys()
                        standbys.annotate(row).put("avcMotionCounters", app.avcHandoff.motionReport())
                            .put("localPlayers", app.planA31OwnerFence().localPlayers)
                    }
                    if (row.optJSONObject("avcMotion") != null) measuredTrace?.optJSONObject("avcAtMotion")?.let { atMotion ->
                        val generationAtMotion = atMotion.optLong("avcGeneration", -1)
                        val programmeAtMotion = atMotion.optLong("avcProgrammeOwnerId", -1)
                        row.put("avcOwnershipSample","MATCHED_TEXTURE_UPDATE")
                            .put("avcPhaseAfterAction",row.opt("avcPhase"))
                            .put("avcOwnershipAfterAction",row.opt("avcCodecOwnership"))
                            .put("avcGenerationAtInput", avcGenerationAtInput ?: JSONObject.NULL)
                            .put("avcDecoderRetainedAtMotion", if (avcGenerationAtInput != null && generationAtMotion > 0)
                                avcGenerationAtInput == generationAtMotion else JSONObject.NULL)
                            .put("avcProgrammeRetainedAtMotion", if (avcProgrammeAtInput != null && programmeAtMotion > 0)
                                avcProgrammeAtInput == programmeAtMotion else JSONObject.NULL)
                        for (key in atMotion.keys()) row.put(key, atMotion.get(key))
                    }
                    row.put("pacingMode","AUTOMATIC_NEAR_CUT")
                        .put("pacingEnabled",CameraPacing.pacedRenders>paced).put("pacedRenders",CameraPacing.pacedRenders-paced)
                    if(programmeAtInput!=null && programmeAtInput===app.captionSourceFeed &&
                        lastAction?.optString("action")==name)programmeAtInput.a401AudioEvents.attach(row,lastAction)
                    val owner=app.benchmarkPlaybackOwner
                    A401EditEvidence.followRetirement(switches.optJSONObject(switches.length()-1),row,
                        previousOwner!=null && previousOwner===owner,previousOwner?.lastSingleVideoRetirementNs ?: 0L)
                    previousOwner=owner
                    if(chosen.size==8 && before.size==1) {
                        val prior=switches.optJSONObject(switches.length()-1)
                        val installed=row.optJSONObject("switchTiming")?.optJSONObject("atIntent")
                        val directReturn = directBaseline != null && directBaseline === owner &&
                            app.pickerAvcMoving(Long.MIN_VALUE)
                        row.put("directProgrammeBaseline",directReturn)
                        row.put("afterSingleRetirement",prior?.optBoolean("singleSourceObserved")==true &&
                            (directReturn || installed?.optInt("installedCount")==1 && installed.optInt("incomingAlreadyInstalled")==0))
                    }
                    if(chosen.size==1 && row.has("handlerNs")){
                        val single=ready && observeSingle()
                        if (returningAvc && single) row.put("singleMotionSource","DIRECT_PROGRAMME_COUNTERS")
                        // Trace collection can wait four seconds after retirement.
                        // Retain the first confirmed observation, never the end of logging.
                        val elapsed=((firstSingleNs ?: System.nanoTime())-row.getLong("handlerNs"))/1e6
                        val finalOwner = app.benchmarkPlaybackOwner
                        val intentNs = row.getLong("handlerNs")
                        val retirementNs = finalOwner?.singleVideoRetirementNs?.takeIf {
                            single && it > 0 && it in intentNs..System.nanoTime()
                        }
                        row.put("handlerToSingleVideoRetirementMs", retirementNs?.let { (it-intentNs)/1e6 } ?: JSONObject.NULL)
                            .put("videoRetirementFailed",finalOwner?.singleVideoRetirementFailed ?: JSONObject.NULL)
                            .put("singleDecoderCount",finalOwner?.activeVideoDecoderCount ?: JSONObject.NULL)
                        row.put("retirementCheck",if(index==steps.lastIndex || retireBeforeEight || tileRemoval && step.dwellMs==0L)
                            "SETTLE" else "INTERMEDIATE")
                            .put("retirementOutcome",when {
                                single -> "SINGLE_OBSERVED"
                                finalOwner?.singleVideoRetirementFailed==true -> "FAILED"
                                else -> "UNVERIFIED"
                            })
                            .put("singleSourceObserved",single)
                            .put("handlerToSingleObservationUpperBoundMs",if(single)elapsed else JSONObject.NULL)
                            .put("singleObservedWithin650ms",if(single)elapsed<650 else JSONObject.NULL)
                    }
                    if(tileRemoval)row.put("inputKind","SCRIPTED_TILE_CLOSE")
                        .put("intervalTargetMs",step.dwellMs).put("dwellMs",0)
                    if(target!=null){
                        val actual=row.optLong("selectionPositionMs",-1)
                        if(actual>=0)row.put("recordedPositionDeltaMs",actual-target)
                        val heights=row.getJSONObject("renditionHeights")
                        row.put("recordedQualityMatched", capture?.qualityMatch(index, heights) ?: JSONObject.NULL)
                    }
                    switches.put(row)
                }
                if(failed!=null){
                    // Keep cancellation, user input, thermal and global deadlines authoritative.
                    guard()
                    if (!app.planA22SelectionSettled || app.observedActiveVideoDecoders!=1 ||
                        app.benchmarkPlaybackOwner?.playerOrNull?.isPlaying!=true) throw failed
                    val current=app.tiles.map { it.channel }
                    if(current!=before && current!=chosen)throw failed
                    if(current.size==1 && !app.a401SingleReady())throw failed
                    val active=current.map { channels.indexOf(it) }.toSet()
                    resumeAt=PlanA401.independentResume(steps,index,active) ?: throw failed
                    expected=current.toSet()
                    alternateSelection=null
                    report.put("lastResumeIndex",resumeAt)
                }
            }
            firstFailure?.let { throw it }
            if (pairedPicks) return
            if(capacity>=6) {
                val captured=app.manualCameraOrder.rapidOrder(contentId,catalog)
                report.put("rapidCapturedOrder",captured!=null)
                try {
                    runRapidCameraEdits(captured ?: channels.take(6))
                } finally {
                    if(report.optString("rapidCameraStatus")=="STARTED") report.put("rapidCameraStatus","INCOMPLETE")
                }
            }
            else report.put("rapidCameraStatus","INSUFFICIENT_ONBOARDS")
            // Exercise the published mapping after the timed edits. Runway
            // setup and restoration are different operations and stay separate.
            val currentMs=app.benchmarkPlaybackOwner?.playerOrNull?.currentPosition
            if (currentMs != null && currentMs >= 10_000L && app.a401SingleReady())
                seek(currentMs-10_000L,"A4_BACKWARD_SEEK")
            if(capacity>=8)runInstalledProbe(channels.take(minOf(capacity, 10)))
            compareCameraPacing(channels.take(2),capturedStart ?: anchor)
            runPreparedPickerProbe(channels.take(3))
        }

        /** Supplemental readiness-triggered activation. The fixed-input and
         * pacing samples keep their original dwell and denominators. */
        private suspend fun runPreparedPickerProbe(channels: List<Channel>) {
            val row = JSONObject().put("status", "INSUFFICIENT_RUNWAY_OR_BASELINE")
            report.put("preparedPickerProbe", row)
            if (SystemClock.elapsedRealtime() - run >= 260_000L ||
                app.durationMs - app.castFramePositionMs < 30_000L ||
                !app.a401SingleReady() || originalChannels != channels.take(1)) return
            val targetCount = if (app.benchmarkPlaybackOwner?.archiveSceneSession == null) 3 else 2
            if (channels.size < targetCount || app.feedSelectionLimit < targetCount) return
            if (targetCount == 3) {
                pickerAction = PlanVPickerComparison.Input(0L, false)
                val setup = try { selectOutcome(channels.take(2), "A4_PREPARED_CUT_SETUP") }
                finally { pickerAction = null }
                if (setup != null || app.benchmarkPlaybackOwner?.archiveSceneSession == null) {
                    row.put("status", "NO_CLEAR_ARCHIVE_BASELINE").put("setupFailure", setup ?: JSONObject.NULL)
                    if (app.tiles.map { it.channel } != originalChannels)
                        retireSingle(originalChannels, "A4_PREPARED_CUT_RETURN")
                    return
                }
            }
            val target = channels.take(targetCount)
            val action = "A4_PREPARED_CUT_PROBE"
            val previous = app.latestSelectionId
            val dwell = PickerWarmSelectionPolicy.PICKER_BUDGET_MS
            val step = PlanA401.Step("ADD", target.indices.toList(), dwell)
            row.put("status", "INCOMPLETE").put("maxPickerDwellMs", dwell)
            pickerAction = PlanVPickerComparison.Input(dwell, true, awaitPreparedCut = true)
            val problem = try {
                selectOutcome(target, action)
            } finally {
                pickerAction = null
            }
            if (problem == null) {
                val deadline = SystemClock.elapsedRealtime() + 4_000L
                while (!app.selectionMeasurementDone(previous) && SystemClock.elapsedRealtime() < deadline) {
                    guard()
                    delay(50L)
                }
            }
            val labels = app.tiles.map { it.feed.sourceStream.profileLabel }.toSet()
            val measured = PlanA401.measure(step, previous, app.planVLatestSelectionTrace(), labels,
                problem == null && app.tiles.map { it.channel }.toSet() == target.toSet(), priorFeeds = targetCount - 1)
                .put("observedVideoDecoders", app.observedActiveVideoDecoders)
                .put("failureReason", problem ?: JSONObject.NULL)
            val score = PlanA401.releaseTiming(measured)
            val prepared = score.optString("readiness") == "PREPARED"
            val advancing = score.optString("readiness") == "INSTALLED" &&
                measured.optString("predecodeAtApply") == "ADVANCING" &&
                measured.optJSONObject("switchTiming")?.optJSONObject("pickerActivation")
                    ?.optBoolean("freshOnboardAtChoice") == true
            row.put("measurement", measured).put("releaseTiming", score).put("predecodedBeforeApply", advancing)
                .put("status", when {
                    problem != null -> "SELECTION_FAILED"
                    prepared || advancing -> score.optString("outcome", "UNVERIFIED")
                    else -> "NO_PROVED_CUT_AT_APPLY"
                })
            if (app.tiles.map { it.channel } != originalChannels) retireSingle(originalChannels, "A4_PREPARED_CUT_RETURN")
        }

        private suspend fun runDirectPreloadComparison(channels: List<Channel>, anchor: Long) {
            val original = checkNotNull(originalChannel)
            val alternate = PlanA401.eligible(channels).firstOrNull { it.racingNumber != null && it != original }
                ?: throw Stopped("No driver onboard is available for the direct comparison")
            val arms = JSONArray()
            val pairs = JSONArray()
            report.put("measurementScope", "DIRECT_CODEC_CALLBACK_AND_SOURCE_REUSE_ONLY")
                .put("preloadArms", arms).put("preloadPairs", pairs)
            val dwell = DirectSourcePreload.TTL_MS / 2
            suspend fun pick(channel: Channel, name: String, input: PlanVPickerComparison.Input): String? {
                pickerAction = input
                return try { selectOutcome(listOf(channel), name) } finally { pickerAction = null }
            }
            suspend fun arm(name: String, warm: Boolean, invalidate: Boolean = false): JSONObject {
                seek(anchor, "${name}_ANCHOR")
                if (!app.a5DirectPreloadReplay() || app.tiles.singleOrNull()?.channel != original)
                    throw Stopped("The direct HEVC programme did not return to the matched baseline")
                await("The direct programme did not reach the preload buffer floor", 5_000L) {
                    val buffer = app.benchmarkPlaybackOwner?.playerOrNull?.totalBufferedDuration ?: 0L
                    buffer >= DirectSourcePreload.MIN_PROGRAMME_BUFFER_MS
                }
                val beforeId = app.latestSelectionId
                val beforePss = withContext(Dispatchers.IO) { android.os.Debug.getPss() }
                val beforeSize = app.tiles.single().feed.sourceStream.profileLabel.let(app::actualSourceRendition)
                guard()
                val mode = if (warm) PlanRProductionProfile.DIRECT_SOURCE_PRELOAD else PlanRProductionProfile.STANDARD
                val armTrial = PlanRProduction.select(mode)
                val row = JSONObject().put("name", name).put("profile", mode.name).put("dwellMs", dwell)
                    .put("invalidateBeforeApply", invalidate).put("result", "IN_PROGRESS")
                arms.put(row)
                val problem = pick(alternate, name, PlanVPickerComparison.Input(dwell, warm, invalidate))
                val trace = app.planVLatestSelectionTrace()?.takeIf { it.optLong("id", -1L) > beforeId }
                val after = app.tiles.singleOrNull()
                val targetSize = after?.feed?.sourceStream?.profileLabel?.let(app::actualSourceRendition)
                val directOutput = problem == null && after?.channel == alternate && app.a5DirectPreloadReplay()
                val pss = withContext(Dispatchers.IO) { android.os.Debug.getPss() }
                val network = withContext(Dispatchers.IO) { armTrial.snapshot(includeRawSamples = false) }
                row.put("result", problem ?: if (directOutput) "DIRECT_OUTPUT_OBSERVED" else "ROUTE_CHANGED")
                    .put("positionAtApplyMs", trace?.opt("selectionPositionMs") ?: JSONObject.NULL)
                    .put("firstDirectCodecCallbackMs", trace?.opt("firstRequestedDirectCodecCallbackMs") ?: JSONObject.NULL)
                    .put("sourcePreload", trace?.optJSONObject("directSourcePreload") ?: JSONObject.NULL)
                    .put("incumbentSize", beforeSize?.let { "${it.first}x${it.second}" } ?: JSONObject.NULL)
                    .put("targetSize", targetSize?.let { "${it.first}x${it.second}" } ?: JSONObject.NULL)
                    .put("pssBeforeKiB", beforePss.takeIf { it > 0 } ?: JSONObject.NULL)
                    .put("pssAfterKiB", pss.takeIf { it > 0 } ?: JSONObject.NULL)
                    .put("trialTraffic", network)
                PlanRProduction.select(PlanRProductionProfile.STANDARD)
                if (problem != null) throw StageTimeout(problem)
                if (after?.channel != original) {
                    val restore = pick(original, "${name}_RESTORE", PlanVPickerComparison.Input(0, false, restoreDirectProgramme = true))
                    if (restore != null) throw StageTimeout(restore)
                }
                if (!directOutput) throw Stopped("Alternate camera did not stay on the clear HEVC direct route")
                return row
            }

            val schedule = PlanA2Qualification.schedule(checkNotNull(contentId), 4)
            for (pair in schedule.chunked(2)) {
                val measured = pair.associate { cell ->
                    val warm = cell.arm == PlanA2Qualification.Arm.COMPARISON
                    cell.arm to arm("A5_DIRECT_${cell.pair}_${cell.arm}", warm)
                }
                val control = measured.getValue(PlanA2Qualification.Arm.REFERENCE)
                val warm = measured.getValue(PlanA2Qualification.Arm.COMPARISON)
                pairs.put(PlanVPickerComparison.directPair(control, warm).put("pair", pair.first().pair))
            }
            val discarded = arm("A5_DIRECT_INVALIDATED", warm = true, invalidate = true)
            val invalidConsumption = discarded.optJSONObject("sourcePreload")?.optBoolean("consumed") == true
            val matchedPairs = (0 until pairs.length()).count {
                pairs.getJSONObject(it).optString("result") == "MATCHED_CODEC_CALLBACK_ONLY"
            }
            report.put("invalidatedCandidateConsumed", invalidConsumption).put("matchedPreloadPairs", matchedPairs)
            if (invalidConsumption) result = "FAILED: An invalidated preload was consumed"
            else if (matchedPairs != pairs.length()) result = "PARTIAL: Some preload pairs lacked matched evidence"
        }

        private suspend fun observeRestoredPlayback(name:String) {
            val revision=app.playbackActionErrorRevision
            val owner=app.benchmarkPlaybackOwner
            val avcGeneration = if (expected.size > 1) app.avcCodecs.activeGeneration() else null
            fun outputFrames(): Long {
                if (avcGeneration == null) return owner?.renderedVideoFrames?.toLong() ?: -1L
                if (avcGeneration != app.avcCodecs.activeGeneration())
                    throw StageTimeout("Restored AVC decoder changed")
                return app.avcHandoff.resourceWindow()?.takeIf { it.feeds == expected.size }?.updates ?: -1L
            }
            val frames=outputFrames()
            val position=app.castFramePositionMs
            action(name) {
                val until=SystemClock.elapsedRealtime()+2_000L
                do {
                    guard()
                    if(owner==null || app.benchmarkPlaybackOwner!==owner || app.observedActiveVideoDecoders!=1 ||
                        revision!=app.playbackActionErrorRevision)throw StageTimeout("Restored playback owner changed")
                    delay(50L)
                } while(SystemClock.elapsedRealtime()<until)
                if(!app.planRScenarioPlaybackReady(expected.size) || app.castFramePositionMs<=position ||
                    frames<0 || outputFrames()<=frames)
                {
                    if (name != "A4_RESTORED_EIGHT_HOLD")
                        throw StageTimeout("Restored playback did not keep advancing")
                    // Keep the two-second sample failed. Further independent
                    // probes can still run if this exact graph recovers.
                    explicitActionFailure = "RESTORED_EIGHT_STALLED"
                }
            }
            if (explicitActionFailure == "RESTORED_EIGHT_STALLED") {
                val recovery = JSONObject().put("status","UNVERIFIED")
                report.put("installedHoldRecovery",recovery)
                val started = SystemClock.elapsedRealtime()
                val evidence = A401RecoveryWindow()
                await("Restored playback remained stalled",8_000L) {
                    if (owner == null || app.benchmarkPlaybackOwner !== owner ||
                        app.observedActiveVideoDecoders != 1 || revision != app.playbackActionErrorRevision)
                        throw StageTimeout("Restored playback owner changed")
                    evidence.advancing(SystemClock.elapsedRealtime()-started,
                        app.planRScenarioPlaybackReady(expected.size),owner.player.currentPosition,
                        outputFrames())
                }
                recovery.put("status","ADVANCING_AFTER_FAILED_HOLD")
                    .put("elapsedMs",SystemClock.elapsedRealtime()-started)
            }
        }

        /** Supplemental, separate from every scored activation. Do not call
         * selectOutcome for the hide: it waits for preparation to stop and can
         * race the retirement it is meant to observe. Use the same picker API
         * as the ladder and require actual advancing motion on each side. */
        private suspend fun runInstalledProbe(available:List<Channel>) {
            val eight = available.take(8)
            val reportRow=JSONObject().put("status","INCOMPLETE")
                .put("statusScope","INSTALLED_EGL_MOTION_AND_LAYOUT_FEEDBACK_AUDITED_SEPARATELY")
            report.put("installedProbe",reportRow)
            if(SystemClock.elapsedRealtime()-run>=210_000L ||
                app.durationMs-app.castFramePositionMs<45_000L || !app.a401SingleReady()) {
                reportRow.put("status","INSUFFICIENT_RUNWAY_OR_BASELINE")
                return
            }
            pickerAction=PlanVPickerComparison.Input(0,false)
            try { select(eight,"A4_INSTALLED_SETUP") } finally { pickerAction=null }
            val one=eight.take(1)
            val originalOwner=app.benchmarkPlaybackOwner
            val avcBeforeHide=app.avcCodecs.activeGeneration()
            val baseline=app.latestSelectionId
            val revision=app.playbackActionErrorRevision
            val initialLabels=app.tiles.associate { it.channel to it.feed.sourceStream.profileLabel }
            reportRow.put("requestedChannelIds",JSONArray(eight.map { it.channelId }))
                .put("reserveBeforeHideMs",originalOwner?.playerOrNull?.totalBufferedDuration)
                .put("renditionHeights",JSONObject().also { sizes ->
                    initialLabels.values.forEach { sizes.put(it,app.actualSourceRendition(it)?.second ?: JSONObject.NULL) }
                })
            suspend fun request(target:List<Channel>):Long {
                guard()
                val previous=app.latestSelectionId
                alternateSelection=target.toSet()
                if(!app.planVScenarioPickerSelect(checkNotNull(contentId),target,0,false) ||
                    app.latestSelectionId<=previous)throw StageTimeout("Installed probe picker refused")
                return app.latestSelectionId
            }
            suspend fun advancing(id:Long, direct:DirectMotion?=null) {
                val deadline=SystemClock.elapsedRealtime()+15_000L
                while(true) {
                    guard()
                    if(revision!=app.playbackActionErrorRevision || app.latestSelectionId!=id)
                        throw StageTimeout("Installed probe selection interrupted")
                    if(app.tiles.map { it.channel }.toSet()==alternateSelection &&
                        (app.observedSelectionMotion(id) || direct?.advancing() == true)) {
                        expected=checkNotNull(alternateSelection)
                        alternateSelection=null
                        return
                    }
                    if(SystemClock.elapsedRealtime()>=deadline)throw StageTimeout("Installed probe motion unverified")
                    delay(8L)
                }
            }
            action("A4_INSTALLED_HIDE_REVEAL") {
                val hideId=request(one)
                val hideReceipt=app.selectionFeedbackTrace?.takeIf { it.id==hideId }
                // A retained single-camera projection can report its own swap pair.
                // A rebuilt direct player can continue the probe, without reuse credit.
                advancing(hideId, if (avcBeforeHide != null) DirectMotion() else null)
                val revealId=request(eight)
                val revealReceipt=app.selectionFeedbackTrace?.takeIf { it.id==revealId }
                // Retrieve the finalized hide trace after issuing the next
                // Apply. No JSON snapshot, timer or preparation fence between.
                val hideTrace=app.completedSelection(hideId)
                try { advancing(revealId) } finally {
                    // Do not process either trace on the reveal's critical path.
                    reportRow.put("hide",PlanA401.measure(PlanA401.Step("REMOVE",listOf(0)),baseline,
                        hideTrace,setOfNotNull(initialLabels[one.first()]),true,priorFeeds=8))
                }
                val hidden=reportRow.getJSONObject("hide")
                // Let delayed frame-commit and PCM receipts arrive after the
                // measured motion. No input or motion timestamp is shifted.
                delay(150)
                guard()
                val revealed=PlanA401.measure(PlanA401.Step("ADD",(0..7).toList()),hideId,
                    app.planVLatestSelectionTrace(),initialLabels.values.toSet(),true,priorFeeds=1)
                reportRow.put("reveal",revealed)
                A401InstalledProbe.captureLateFeedback(hidden,hideReceipt)
                A401InstalledProbe.captureLateFeedback(revealed,revealReceipt)
                A401InstalledProbe.receipts(reportRow,hidden,revealed)
                val same=originalOwner!=null && originalOwner===app.benchmarkPlaybackOwner
                if (avcBeforeHide != null) reportRow
                    .put("hideMotionSource",if(hidden.optJSONObject("avcMotion") != null)
                        "AVC_MATCHED_EGL_SWAPS" else "DIRECT_PROGRAMME_COUNTERS")
                    .put("avcGenerationBeforeHide",avcBeforeHide)
                    .put("avcGenerationAfterReveal",app.avcCodecs.activeGeneration() ?: JSONObject.NULL)
                reportRow.put("samePlayer",same).put("status",when {
                    !same -> "PLAYER_CHANGED"
                    avcBeforeHide != null && avcBeforeHide != app.avcCodecs.activeGeneration() -> "GENERATION_CHANGED"
                    else -> A401InstalledProbe.classify(hidden,revealed)
                })
            }
            observeRestoredPlayback("A4_RESTORED_EIGHT_HOLD")
            runWideClearCapacityProbe(available)
            retireSingle(one,"A4_INSTALLED_RETURN")
        }

        /** Supplemental format and capacity check. The scripted picker does
         * not qualify automatic event detection or physical presentation. */
        private suspend fun runWideClearCapacityProbe(available: List<Channel>) {
            val row = JSONObject().put("scope", "CLEAR_HEVC_PICKER_CAPACITY_ONLY")
            report.put("wideClearCapacity", row)
            val owner = app.benchmarkPlaybackOwner
            val graph = owner?.archiveVideoGraph
            val block = when {
                available.size < 10 -> "INSUFFICIENT_ONBOARDS"
                app.benchmarkVideoProtection != "CLEAR" || graph?.adaptiveVideoEligible != true -> "ROUTE_NOT_ELIGIBLE"
                graph.reservedAtlasSlots?.let { it < available.size } == true -> "RESERVED_CAPACITY"
                SystemClock.elapsedRealtime() - run >= 180_000L ||
                    app.durationMs - app.castFramePositionMs < 45_000L -> "INSUFFICIENT_RUNWAY"
                else -> null
            }
            if (block != null) { row.put("status", block); return }
            val traceId = app.latestSelectionId
            val programme = app.captionSourceFeed
            val underruns = programme?.observedAudioUnderruns
            val before = withContext(Dispatchers.IO) { android.os.Debug.getPss() }
            pickerAction = PlanVPickerComparison.Input(0, false)
            row.put("status", "STARTED").put("beforePssKiB", before)
            val problem = try { selectOutcome(available, "A4_WIDE_CLEAR_CAPACITY") } finally { pickerAction = null }
            if (problem == null) observeRestoredPlayback("A4_WIDE_CLEAR_HOLD")
            val sameOwner = app.benchmarkPlaybackOwner === owner && app.captionSourceFeed === programme
            val after = withContext(Dispatchers.IO) { android.os.Debug.getPss() }
            row.put("status", problem ?: if (sameOwner) "MOTION_OBSERVED" else "OWNER_CHANGED")
                .put("activeVideoDecoders", app.observedActiveVideoDecoders)
                .put("sameOwner", sameOwner).put("afterPssKiB", after)
                .put("audioUnderrunDelta", if (sameOwner && programme != null && underruns != null)
                    programme.observedAudioUnderruns - underruns else JSONObject.NULL)
                .put("motionTrace", app.planVLatestSelectionTrace()?.takeIf { it.optLong("id") > traceId } ?: JSONObject.NULL)
        }

        private suspend fun retireSingle(one:List<Channel>,name:String) {
            val revision=app.playbackActionErrorRevision
            val previous=app.latestSelectionId
            var singleNs=0L
            val count=expected.size
            val owner=app.benchmarkPlaybackOwner
            pickerAction=PlanVPickerComparison.Input(0,false)
            try {
                val problem=selectOutcome(one,name) {
                    await("Return to single did not retire") {
                        if(revision!=app.playbackActionErrorRevision)throw StageTimeout("Camera retirement failed")
                        app.a401SingleReady()
                    }
                    singleNs=System.nanoTime()
                }
                if(problem!=null)throw StageTimeout(problem)
                val trace=app.planVLatestSelectionTrace()?.takeIf { it.optLong("id")>previous }
                val handler=trace?.optJSONObject("input")?.optLong("handlerNs") ?: 0L
                val action=actions.optJSONObject(actions.length()-1)?.takeIf { it.optString("action")==name }
                if(handler in 1..singleNs && action!=null) {
                    action.put("handlerToSingleObservationUpperBoundMs",(singleNs-handler)/1e6)
                    if(owner!=null && owner===app.benchmarkPlaybackOwner) {
                        val retirement=owner.singleVideoRetirementNs
                        if(retirement in handler..singleNs)
                            action.put("handlerToSingleVideoRetirementMs",(retirement-handler)/1e6)
                                .put("retirementToObservationMs",(singleNs-retirement)/1e6)
                    }
                    // This uninterrupted hide is an independent control.
                    // Never substitute it for a superseded feedback receipt.
                    if(name=="A4_INSTALLED_RETURN")action.put("uninterruptedHide",
                        PlanA401.measure(PlanA401.Step("REMOVE",listOf(0)),previous,trace,
                            app.tiles.map { it.feed.sourceStream.profileLabel }.toSet(),true,priorFeeds=count))
                }
            } finally { pickerAction=null }
        }

        /** Within-run, supplemental pair. Repeat an ordinary picker edit on
         * the same replay clock, keeping one decoder. Do not mix the probe
         * into the original timing score, or change the user's settings. */
        private suspend fun compareCameraPacing(pair:List<Channel>,target:Long) {
            val probes=JSONArray()
            val warmUp=JSONArray()
            report.put("pacingEdits",probes).put("pacingWarmUpEdits",warmUp)
            if (SystemClock.elapsedRealtime()-run>=240_000L || app.durationMs-target<30_000L ||
                !app.a401SingleReady() || originalChannels!=pair.take(1)) {
                report.put("pacingComparison",JSONObject().put("status","INSUFFICIENT_RUNWAY_OR_BASELINE"))
                return
            }
            val original=CameraPacing.enabled
            val previousComparison=CameraPacing.comparing
            val step=PlanA401.Step("ADD",listOf(0,1),600)
            val first=run%2L==0L
            try {
                CameraPacing.comparing=true
                // The first seek primes the second on this route. Prime once
                // outside the pair. At most two alternating repeats
                // may match the second arm. Keep every attempt in the export.
                for((index,enabled) in listOf(false,first,!first,first,!first).withIndex()) {
                    guard()
                    if(SystemClock.elapsedRealtime()-run>=260_000L)break
                    if (index >= 3) {
                        val status = A401EditEvidence.pacingAttempts(probes).optString("status")
                        if (status == "MATCHED" || !VideoThermalBudget.adaptationEnabled &&
                            status in setOf("UNMATCHED_thermalBefore", "UNMATCHED_thermalAfter")) break
                    }
                    val name=if(index==0)"PACING_WARMUP" else
                        (if(enabled)"PACING_ON" else "PACING_OFF")+(if(index>=3)"_REPEAT" else "")
                    seek(target,name+"_POSITION")
                    await("Pacing replay did not reach the paired input",15_000L) {
                        app.a401SingleReady() && app.castFramePositionMs>=target+2_000L
                    }
                    val network=DefaultNetworkEpoch.snapshot()
                    val before=app.latestSelectionId
                    val owner=app.captionSourceFeed
                    val heat=app.thermal
                    val paced=CameraPacing.pacedRenders
                    val row=JSONObject().put("action",name).put("pacingEnabled",enabled)
                        .put("thermalBefore",heat).put("pairPositionMs",target)
                        .put("priorChannelIds",JSONArray(originalChannels.map { it.channelId }))
                        .put("requestedChannelIds",JSONArray(pair.map { it.channelId }))
                        .put("networkEpoch",network.generation.takeIf { network.known })
                        .put("bufferBeforeMs",app.benchmarkPlaybackOwner?.playerOrNull?.totalBufferedDuration)
                    if(index==0)warmUp.put(row) else probes.put(row)
                    var ready=false
                    try {
                        pickerAction=PlanVPickerComparison.Input(step.dwellMs,true)
                        CameraPacing.enabled=enabled
                        select(pair,name)
                        val until=SystemClock.elapsedRealtime()+4000
                        while(!app.selectionMeasurementDone(before) && SystemClock.elapsedRealtime()<until) {
                            guard()
                            delay(50)
                        }
                        ready=app.tiles.map { it.channel }.toSet()==pair.toSet()
                    } finally {
                        CameraPacing.enabled=original
                        pickerAction=null
                        val labels=app.tiles.map { it.feed.sourceStream.profileLabel }.toSet()
                        val measured=PlanA401.measure(step,before,app.planVLatestSelectionTrace(),labels,ready,priorFeeds=1)
                        for(key in measured.keys())row.put(key,measured.opt(key))
                        val after=DefaultNetworkEpoch.snapshot()
                        row.put("networkEpochAfter",after.generation.takeIf { after.known })
                            .put("thermalAfter",app.thermal).put("pacedRenders",CameraPacing.pacedRenders-paced)
                            .put("renditionHeights",JSONObject().also { heights ->
                                labels.forEach { heights.put(it,app.actualSourceRendition(it)?.second ?: JSONObject.NULL) }
                            })
                        val action=actions.optJSONObject(actions.length()-1)?.takeIf { it.optString("action")==name }
                        row.put("playerBuffering",action?.optJSONObject("playerBuffering"))
                        if(owner!=null && owner===app.captionSourceFeed)owner.a401AudioEvents.attach(row,action)
                    }
                    retireSingle(originalChannels,name+"_RESET")
                }
            } finally {
                CameraPacing.enabled=original
                CameraPacing.comparing=previousComparison
                report.put("pacingComparison",A401EditEvidence.pacingAttempts(probes))
            }
        }


        private suspend fun runRapidCameraEdits(six:List<Channel>) {
            val edits=JSONArray()
            report.put("rapidCameraEdits",edits).put("rapidCameraStatus","STARTED")
            suspend fun picker(target:List<Channel>,name:String){
                pickerAction=PlanVPickerComparison.Input(0,false)
                try { select(target,name) } finally { pickerAction=null }
            }
            report.put("rapidChannelIds",JSONArray(six.map { it.channelId }))
            picker(six.take(4),"A4_BURST_BASE")
            action("A4_BURST_4_6_5_4_3"){
                val revision=app.playbackActionErrorRevision
                fun healthy(){
                    if(app.playbackActionErrorRevision!=revision)throw StageTimeout("Rapid camera change failed")
                }
                report.put("rapidPositionMs",app.castFramePositionMs)
                var tap=SystemClock.elapsedRealtime()
                alternateSelection=six.toSet()
                if(!app.planVScenarioPickerSelect(checkNotNull(contentId),six,0,false))
                    throw StageTimeout("Rapid addition refused")
                var event=JSONObject().put("feeds",6).put("traceId",app.latestSelectionId)
                edits.put(event)
                for ((slot,interval) in PlanA401.rapidRemovals){
                    await("Rapid selection did not publish",15_000L){
                        healthy()
                        app.tiles.map{it.channel}.toSet()==alternateSelection
                    }
                    expected=checkNotNull(alternateSelection)
                    alternateSelection=null
                    event.put("tilesObservedMs",SystemClock.elapsedRealtime()-tap)
                    delay((interval-(SystemClock.elapsedRealtime()-tap)).coerceAtLeast(0L))
                    guard()
                    healthy()
                    val tile=app.tiles.single{it.channel==six[slot] && !it.audible}
                    alternateSelection=expected-tile.channel
                    val now=SystemClock.elapsedRealtime()
                    event.put("nextTapTargetMs",interval).put("nextTapActualMs",now-tap)
                        .put("settledBeforeNextTap",app.planA22SelectionSettled)
                    tap=now
                    app.benchmarkRemoveTile(tile)
                    // Read the terminated trace after dispatch, so serializing
                    // diagnostics cannot delay the next scheduled input.
                    PlanA401.rapidEvidence(event,app.completedSelection(event.getLong("traceId")),true)
                    event=JSONObject().put("feeds",expected.size-1).put("traceId",app.latestSelectionId)
                    edits.put(event)
                }
                await("Rapid removals did not settle"){
                    healthy()
                    app.tiles.map{it.channel}.toSet()==alternateSelection && app.planA22SelectionSettled &&
                        app.planRScenarioPlaybackReady(3) && app.observedActiveVideoDecoders==1
                }
                expected=checkNotNull(alternateSelection)
                alternateSelection=null
                event.put("readyMs",SystemClock.elapsedRealtime()-tap)
                // The player can be READY before the compositor has submitted
                // the exact three-camera view. Keep measuring from the last tap.
                val id=event.getLong("traceId")
                try {
                    await("Final rapid layout did not show matching movement", 1_000L) {
                        healthy()
                        app.observedSelectionMotion(id)
                    }
                } finally {
                    PlanA401.rapidEvidence(event,app.planVLatestSelectionTrace(),false)
                }
                if (event.optString("motionEvidence")!="MATCHED_MOTION")
                    throw StageTimeout("Rapid camera selection changed before matched motion")
                event.put("settledMs",SystemClock.elapsedRealtime()-tap)
            }
            // Include the entire hidden-source retirement in the audio, PCM,
            // rebuffer and resource window. Build 28 stopped the clock at 15ms
            // even though the hidden sources kept running for another 13.3s.
            retireSingle(six.take(1),"A4_BURST_RETURN")
            report.put("rapidCameraStatus","SETTLED")
        }

        suspend fun executeCampaign() {
            var cancellation:CancellationException?=null
            try{
                checkNotNull(contentId);checkNotNull(originalChannel)
                if(a22!=null){
                    val loggingDeadline=SystemClock.elapsedRealtime()+10_000L
                    while(!DiagnosticLogs.recording&&!stopRequested&&SystemClock.elapsedRealtime()<loggingDeadline)delay(100)
                    report.put("campaignMode",a22.name).put("continuity",JSONArray())
                }
                guard()
                if(a3){
                    val tv=app.isTv
                    report.put("deviceQualification",withContext(Dispatchers.IO){A3DeviceQualification.snapshot(context,tv)})
                    guard()
                }
                if (a401) initialCaptureId = DiagnosticLogs.benchmarkCaptureId()
                observerApkSha=if(a401||overlay!=null||rendererExperiment||directPreload)withContext(Dispatchers.IO){
                    if(!context.applicationInfo.splitSourceDirs.isNullOrEmpty())null else try{
                        val digest=java.security.MessageDigest.getInstance("SHA-256")
                        java.io.File(context.applicationInfo.sourceDir).inputStream().use{input->
                            val buffer=ByteArray(64*1024)
                            while(true){
                                coroutineContext.ensureActive()
                                val count=input.read(buffer)
                                if(count<0)break
                                digest.update(buffer,0,count)
                            }
                        }
                        digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
                    }catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
                    catch(_:Exception){null}
                }else null
                if(a401||overlay!=null||rendererExperiment||directPreload)report.put("apkSha256",observerApkSha?:JSONObject.NULL)
                if(overlay?.screenFeeds!=null){
                    val boot=withContext(Dispatchers.IO){runCatching {
                        android.provider.Settings.Global.getInt(context.contentResolver,android.provider.Settings.Global.BOOT_COUNT)
                    }.getOrNull()?.takeIf { it>=0 }}
                    report.put("bootCount",boot ?: JSONObject.NULL)
                }
                guard()
                val catalog=if(automatic)kotlinx.coroutines.withTimeout(60_000L){app.planRScenarioChannels(contentId)}
                    else app.planRScenarioChannels(contentId)
                guard()
                val availableChannels=(listOf(originalChannel)+catalog).distinct()
                val channels=if(overlay?.screenFeeds!=null)PlanA401.eligible(availableChannels) else availableChannels
                report.put("availableChannels",channels.size)
                val tail=overlay?.replayRequiredMs(initialSpeed) ?: 90_000L
                val anchor=prior?.takeIf{it.optJSONObject("resumeScope")?.optLong("content")==contentId}
                    ?.optLong("anchorMs",-1)?.takeIf{it in 0..(app.durationMs-tail).coerceAtLeast(0L)}
                    ?:minOf(originalPosition,(app.durationMs-tail).coerceAtLeast(0L))
                report.put("anchorMs",anchor)
                if(a22!=null){
                    val resumeScope = JSONObject().put("sourceSha",BuildConfig.SOURCE_SHA)
                        .put("videoProtection",app.benchmarkVideoProtection)
                        .put("apkSha256",observerApkSha?:JSONObject.NULL).put("device",Build.FINGERPRINT)
                        .put("content",contentId).put("configuration",configuration).put("mode",a22.name)
                        .put("anchor",anchor).put("networkKey",startingNetwork?.resumeKey()?:JSONObject.NULL)
                        .put("channels",JSONArray(channels.map{it.channelId?.toString()?:it.title}))
                        .put("layout",originalVisual.first.name).put("speed",initialSpeed).put("qualityOverrides",resumeQualitySignature)
                    val receipts=when(val admission=prepareCampaignResume(context,report,resumeScope,prior,a22,a2Pairs,focused)) {
                        is PlanA22Resume.Admission.Blocked -> { result=admission.reason;return }
                        is PlanA22Resume.Admission.Continue -> admission.receipts
                    }
                    guard()
                    if (focused) {
                        a2Pairs = a2Pairs.filter { it.factor == PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD }
                        report.put("scheduledPairs", JSONArray(a2Pairs.map { it.id }))
                    }
                    report.put("sealedPairReceipts",receipts)
                        .put("resumedPairIds",JSONArray(PlanA22Resume.ids(receipts).sorted()))
                        .put("originalRun",prior?.optLong("run")?:JSONObject.NULL)
                        .put("totalRequestedPairs",a2Pairs.size).put("resumedPairCount",receipts.length())
                    // Previous APK evidence stays visible, but can never satisfy
                    // a pair on the current APK, even on a second resume.
                    val sealedIds = PlanA22Resume.ids(receipts)
                    a2Pairs=a2Pairs.filterNot{it.id in sealedIds}
                    report.put("currentRequestedPairs",JSONArray(a2Pairs.map { it.id }))
                    // A refusal before this point must preserve the previous valid checkpoint.
                    withContext(Dispatchers.IO) { PlanA22Zip.checkpoint(context,report.put("result","IN_PROGRESS")) }
                    resumeAdmitted=true
                    guard()
                    if (qualification) {
                        controlCapture = PlanA31OwnerTrace.beginControls()
                        operationCapture = PlanA31OwnerTrace.beginOperations()
                    }
                    disable();stopRequested=false
                    report.put("profile",trial.profile.name)
                    app.layoutSheetOpen=false
                    app.chromeVisible=false
                    if (launch != null) campaignRunning(launch,a22,prior!=null)
                    if(expected!=setOf(originalChannel)){
                        selectOutcome(listOf(originalChannel),"A22_INITIAL_SINGLE")?.let{result="PARTIAL: "+it;return}
                    }
                }
                await("Initial real playback not ready"){app.planRScenarioPlaybackReady(1)}
                if(automatic){
                    if(!executeAutomatic(channels,anchor))return
                }
                else if(overlay!=null)PlanVOverlayComparison.run(app,overlay,overlayEntries,channels,originalVisual,anchor,rows,reported,
                    ::guard,::select,::visuals,::seek,
                    observe={ cell,row,detailed->
                        val arm=row.optInt("rendererArm",-1)
                        if(arm>=0)await("Exact renderer activation was not observed",10_000L){PlanVOverlayComparison.rendererQualified(app.settings.planJRuntimeStatus,arm,overlay.rendererPair?.needsTower==true)}
                        if(arm>=0)row.put("rendererStart",app.settings.planJRuntimeStatus)
                        observeOverlayWithCpu(app,view,context,trial,cell,row,{
                            guard()
                            if(arm>=0&&!PlanVOverlayComparison.rendererQualified(app.settings.planJRuntimeStatus,arm,overlay.rendererPair?.needsTower==true))throw Stopped("Renderer activation changed during window")
                        },overlay.windowMs,!detailed,threadEndpoints=detailed || overlay.screenFeeds==1,
                            compactNetwork=overlay.screenFeeds!=null)
                    },
                    publish={ index,row->withContext(NonCancellable+Dispatchers.IO){
                        save(context,run,JSONObject().put("kind","OVERLAY_CPU_WINDOW").put("sourceSha",BuildConfig.SOURCE_SHA)
                            .put("run",run).put("device",Build.FINGERPRINT).put("orderSeed",overlayOrderSeed)
                            .put("apkSha256",observerApkSha?:JSONObject.NULL).put("window",row),"-overlay-${index+1}")
                    }},renderer={entry->entry.rendererArm?.let{arm->
                        guard()
                        val vector=PlanJProfileRegistry.rendererQualification[arm].second
                        val selection=PlanJSelection(if(app.isTv)"J-TV-07" else "J-MOB-07",vector).canonicalized()
                        check(app.settings.applyDiagnosticPlanJSelection(rendererOwner,selection)){"Renderer trial admission failed"}
                        expectedRenderer=selection;expectedRendererEpoch=app.settings.planJRequestEpoch
                        await("Renderer feature did not activate",15_000L){PlanVOverlayComparison.rendererQualified(app.settings.planJRuntimeStatus,arm,overlay.rendererPair?.needsTower==true)}
                    }})
                else if(a401){
                    try {
                        val operations=PlanA31OwnerTrace.beginOperations()
                        val controls=PlanA31OwnerTrace.beginControls()
                        try {
                            if(resource!=null)runResources(resource,channels) else runA401(channels,anchor)
                        } finally {
                            report.put("operationOwnership",operations?.finish() ?: JSONObject.NULL)
                            report.put("controlOwnership",controls?.finish() ?: JSONObject.NULL)
                        }
                    } catch (failure: StageTimeout) {
                        // The failing row has already been recorded. Only attempt
                        // repair while the original viewer still owns this run.
                        report.put("recovery","PENDING")
                        try {
                            kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                                await("Recovery owner did not settle", 10_000L) {
                                    app.planA22SelectionSettled && app.observedActiveVideoDecoders == 1 &&
                                        app.benchmarkPlaybackOwner?.playerOrNull?.isPlaying == true
                                }
                                guard()
                                expected = app.tiles.map { it.channel }.toSet()
                                alternateSelection = null
                                if (expected != originalChannels.toSet())
                                    select(originalChannels,"A4_RECOVER_ORIGINAL_SELECTION")
                                await("Recovery composition did not settle",10_000L) {
                                    if (originalChannels.size == 1) app.a401SingleReady()
                                    else app.planRScenarioPlaybackReady(originalChannels.size)
                                }
                                guard()
                                visuals(originalVisual,"A4_RECOVER_VISUALS")
                                seek(originalPosition.coerceIn(0L,app.durationMs-1L),"A4_RECOVER_POSITION")
                                guard()
                                restored = app.tiles.map { it.channel } == originalChannels && visual == originalVisual
                                report.put("recovery", if (restored) "RESTORED" else "MISMATCH")
                            } ?: report.put("recovery","TIMEOUT")
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (repair: Exception) {
                            report.put("recovery",repair.javaClass.simpleName)
                        }
                        throw failure
                    }
                }
                else if(directPreload)runDirectPreloadComparison(channels,anchor)
                else if(picker)PlanVPickerComparison.run(app,::guard,channels,anchor,actions,::seek){ selected,name,input->
                    pickerAction=input
                    try{select(selected,name)}finally{pickerAction=null}
                }
                else if(deviceWindows)runDeviceWindows(app,context,trial,channels,anchor,selectedOverlay,
                    rows,reported,::guard,::select,::seek)
                else if(progressive)runProgressiveMatrix(app,context,trial,channels,anchor,selectedOverlay,
                    rows,reported,actions,::guard,::select,::coldSelect,{target->coldSingle(target)},::seek,::networkFault,{count->qualityTransition(count)})
                else runScenarioMatrix(app,context,trial,channels,originalVisual,anchor,rows,reported,
                    ::guard,::select,::visuals,::seek,::resume,{count->qualityTransition(count)},{visual})
                if(a22!=null){
                    // The requested terminal behavior is to return to the catalogue.
                    // Report restoration truthfully rather than seek/rebuild an
                    // original scene that is about to be retired.
                    return
                }
                visuals(originalVisual,"RESTORE_ORIGINAL_VISUALS")
                seek(originalPosition.coerceIn(0L,app.durationMs-1L),"RESTORE_ORIGINAL_POSITION")
                restored=expected==originalChannels.toSet()&&visual==originalVisual
                if(a401 && restored)observeRestoredPlayback("A4_POST_RESTORE")
                if(automatic){
                    guard()
                    originalA2Flags.apply(app)
                    expectedA2Flags=PlanA2AutomaticRunner.Flags.read(app)
                    configuration=configurationNow()
                }
                if(deviceWindows&&restored){
                    val retirementOwner=checkNotNull(app.benchmarkPlaybackOwner)
                    val atReturn=sample(context,true,retirementOwner.planSOutputDisplayId())
                    val until=SystemClock.elapsedRealtime()+10_000L
                    while(SystemClock.elapsedRealtime()<until){
                        guard()
                        if(app.benchmarkPlaybackOwner!==retirementOwner || app.observedActiveVideoDecoders!=1)
                            throw Stopped("Single-feed retirement owner changed")
                        delay(250L)
                    }
                    val settled=sample(context,true,retirementOwner.planSOutputDisplayId())
                    guard()
                    report.put("singleFeedRetirement",JSONObject().put("afterRestore",atReturn.json())
                        .put("afterTenSecondObservation",settled.json()).put("scope","PROCESS_SAMPLES_NOT_GRAPHICS_RESIDENCY_PROOF"))
                }
            }catch(deadline:PlanA25CampaignDeadline){
                measurementDeadlineReached=true
                result="PARTIAL: Plan A2.6 measurement deadline reached"
            }catch(stopped:Stopped){result="PARTIAL: "+stopped.message.orEmpty()}
            catch(error:CancellationException){result="CANCELLED";cancellation=error}
            catch(error:Exception){result="PARTIAL: "+(if(error is StageTimeout)error.message else error.javaClass.simpleName).orEmpty()}
            finally{withContext(NonCancellable){finishScenario()}}
            cancellation?.let { throw it }
        }
    }

    private suspend fun executeObservation(app:AppState,view:View){
        val context=view.context.applicationContext
        val runId=SystemClock.elapsedRealtime()
        val chosen=profile
        val trial=PlanRProduction.current?.takeIf{it.profile==chosen}?:PlanRProduction.select(chosen)
        val frames=JSONArray();val device=JSONArray()
        val networkRecovery=PlanSNetworkRecoveryTracker()
        val report=JSONObject().put("schema",3).put("kind","REAL_ROUTE_OBSERVATION")
            .put("run",runId).put("sourceSha",BuildConfig.SOURCE_SHA).put("device",Build.FINGERPRINT)
            .put("tv",app.isTv).put("profile",chosen.name).put("matchedReplay",false)
            .put("physicalPresentation","UNQUALIFIED_FRAME_TIMELINE_CORRELATION_REQUIRED")
            .put("startupPercentileQualified",false).put("samples",frames).put("systemSamples",device)
            .put("networkAtStart",trial.snapshot()).put("networkIsCumulative",true)
        var result="COMPLETE";var traceStarted=false
        var overlayWindow:PlanROverlayEvidence.Window?=null
        try{
            val ready=withContext(Dispatchers.IO){when{
                chosen.rustProtocol>0->PlanRMediaTransport.prepareNative(chosen)
                chosen.cronet->PlanRMediaTransport.prepareHttp3(context)
                else->true
            }}
            report.put("providerReady",ready)
            if(stopRequested||!app.settings.diagnosticLogging)throw Stopped("Diagnostics changed")
            if(observeWithTrace)traceStarted=ShizukuDiagnostics.startTrace(context,ShizukuDiagnostics.TraceMode.SYSTEM)
            report.put("systemTraceRequested",observeWithTrace).put("systemTraceStarted",traceStarted)
            val begin=SystemClock.elapsedRealtime();val beginNs=System.nanoTime()
            DiagnosticLogs.append(context,"PLAN_R_OBSERVE_BEGIN run=$runId elapsedMs=$begin monoNs=$beginNs profile=${chosen.name} traceStarted=$traceStarted")
            overlayWindow=PlanROverlayEvidence.begin()
            val end=begin+WINDOW_MS;var nextSystem=begin;var nextNetwork=begin
            while(SystemClock.elapsedRealtime()<end){
                if(stopRequested||!view.isShown||!app.settings.diagnosticLogging||!DiagnosticLogs.recording||profile!=chosen)
                    throw Stopped("Observation ended by user or lifecycle")
                val now=SystemClock.elapsedRealtime()
                val workload=signature(app)
                val frame=app.planRObservationFields(includeCacheEvidence = now >= nextSystem).put("elapsedMs",now).put("monoNs",System.nanoTime()).put("workload",workload)
                if(now>=nextNetwork){
                    val observed=PlanSProgressiveNetwork.observe(context)
                    networkRecovery.observe(now,observed,PlanSNetworkRecoveryTracker.Playback(workload,
                        app.benchmarkPlaybackOwner,app.benchmarkSeekDispatch,app.playing,
                        frame.optBoolean("buffering"),frame.optLong("positionMs",-1L)))
                    frame.put("actualDefaultNetwork",observed.json())
                    nextNetwork=now+500L
                }
                frames.put(frame)
                if(now>=nextSystem){device.put(sample(context,outputDisplayId=app.benchmarkPlaybackOwner?.planSOutputDisplayId()).json());nextSystem=now+5_000L}
                status="Observing actual playback: ${(now-begin)/1000}/60 seconds"
                delay(250L)
            }
        }catch(stopped:Stopped){result="PARTIAL"}
        catch(error:CancellationException){result="CANCELLED";throw error}
        catch(error:Exception){result="FAILED_"+error.javaClass.simpleName}
        finally{
            overlayWindow?.let{report.put("overlayWork",PlanROverlayEvidence.end(it))}
            if(traceStarted&&result!="COMPLETE"&&ShizukuDiagnostics.traceActive)ShizukuDiagnostics.cancelTrace()
            val finalNow=SystemClock.elapsedRealtime()
            report.put("result",result).put("endElapsedMs",finalNow).put("network",trial.snapshot())
                .put("networkRecoveryObservation",networkRecovery.snapshot(finalNow))
                .put("energyStatus",powerStatus(device))
                .put("traceState",if(traceStarted)"SEPARATE_SHIZUKU_EXPORT" else "NOT_STARTED")
            if(PlanRProduction.current===trial){
                if(chosen==PlanRProductionProfile.STANDARD)PlanRProduction.reset()
                // Keep the exact manual trial owner; changing it here would
                // detach the source that was intentionally bound to it.
            }
            DiagnosticLogs.append(context,"PLAN_R_OBSERVE_END run=$runId elapsedMs=$finalNow result=$result samples=${frames.length()}")
            running=false;stopRequested=false;observeOnly=false;observeWithTrace=false
            status="Observation $result"
            withContext(NonCancellable+Dispatchers.IO){
                val saved=runCatching{save(context,runId,report)}.isSuccess
                android.util.Log.i("PitwallPlanR","PLAN_R_OBSERVE_REPORT run=$runId saved=$saved")
                runCatching{DiagnosticLogs.flushBenchmark(context)}
            }
        }
    }
    private fun save(context:Context,run:Long,report:JSONObject,suffix:String=""){
        val resolver=context.contentResolver
        val uri=checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
            put(MediaStore.MediaColumns.DISPLAY_NAME,"pitwall-plan-r-$run$suffix.json")
            put(MediaStore.MediaColumns.MIME_TYPE,"application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/Pitwall/Benchmark/PlanR/")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }))
        try{
            val bytes=report.toString(2).toByteArray(Charsets.UTF_8)
            checkNotNull(resolver.openOutputStream(uri,"w")).use { it.write(bytes) }
            checkNotNull(resolver.openInputStream(uri)).use { stream ->
                val buffer=ByteArray(8192)
                var offset=0
                while(offset<bytes.size) {
                    val n=stream.read(buffer)
                    check(n>0 && n<=bytes.size-offset && (0 until n).all { bytes[offset+it]==buffer[it] })
                    offset+=n
                }
                check(stream.read()==-1)
            }
            check(resolver.update(uri,ContentValues().apply{put(MediaStore.MediaColumns.IS_PENDING,0)},null,null)==1)
        }catch(error:Exception){resolver.delete(uri,null,null);throw error}
    }
}
