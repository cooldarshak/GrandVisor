package app.grandvisor

import android.content.Context
import android.content.ContentValues
import android.provider.MediaStore
import android.os.BatteryManager
import android.os.PowerManager
import android.os.StatFs
import android.os.Build
import android.media.AudioManager
import java.io.File
import java.security.MessageDigest
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray

/** Foreground-only, explicit opt-in. Reuses production playback and diagnostic
 * entry points, never a synthetic renderer or an arbitrary shell command. */
internal object PlanJAutoBenchmark {
    val running get() = PlanJBenchmarkRequest.running
    var status by mutableStateOf("Idle")
        private set
    private var stopRequested=false
    private var resumeRequested=false
    private var probesOnly=false
    internal data class ResumeIdentity(val source:String,val apk:String,val fingerprint:String,val pid:Int,val logEpoch:Int,val layout:String,val environment:String,val workloadKey:String)
    internal data class LogProof(val uri:String,val bytes:Long,val sha256:String)
    internal data class SavedStage(val runId:String,val route:String,val record:JSONObject,val logs:List<LogProof>,val origin:JSONObject)
    private data class Checkpoint(val identity:ResumeIdentity,val stages:MutableMap<String,SavedStage>,val original:String)
    // Durable checkpoint keeps original build/PID/log epoch. Compatible APK
    // updates can recover evidence without rewriting the stage provenance.
    private var checkpoint:Checkpoint?=null
    var rendererProgress by mutableStateOf<Map<String,Int>>(emptyMap())
        private set
    var canResume by mutableStateOf(false)
        private set
    private const val CHECKPOINT="plan_j_checkpoint_v3"
    private fun difference(a:ResumeIdentity,b:ResumeIdentity):String?=when{
        a.fingerprint!=b.fingerprint->"device/OS fingerprint"
        a.workloadKey!=b.workloadKey->"playback/renderer source contract"
        else->PlanJWorkloadMatch.layoutDifference(a.layout,b.layout)?:PlanJWorkloadMatch.collectionEnvironmentDifference(a.environment,b.environment)
    }
    private fun compatible(a:ResumeIdentity,b:ResumeIdentity)=difference(a,b)==null
    private fun originIdentity(o:JSONObject)=ResumeIdentity(o.getString("sourceSha"),o.getString("apkSha256"),
        o.getString("deviceFingerprint"),o.getInt("pid"),o.getInt("logEpoch"),o.getString("layout"),
        o.getString("environment"),o.getString("workloadKey"))
    private fun prefs(context:Context)=context.getSharedPreferences(CHECKPOINT+(if(isTvDevice(context)) "_tv" else ""),Context.MODE_PRIVATE)
    private fun encodeIdentity(i:ResumeIdentity)=JSONObject().put("source",i.source).put("apk",i.apk)
        .put("fingerprint",i.fingerprint).put("pid",i.pid).put("logEpoch",i.logEpoch)
        .put("layout",i.layout).put("environment",i.environment).put("workloadKey",i.workloadKey)
    private fun decodeIdentity(o:JSONObject)=ResumeIdentity(o.getString("source"),o.getString("apk"),
        o.getString("fingerprint"),o.getInt("pid"),o.getInt("logEpoch"),o.getString("layout"),o.getString("environment"),o.getString("workloadKey"))
    private fun readCheckpoint(context:Context,keyName:String="journal"):Checkpoint?=runCatching{
        val data=JSONObject(prefs(context).getString(keyName,null)?:return null)
        check(data.getInt("schema")==3)
        val id=decodeIdentity(data.getJSONObject("identity"))
        check(id.fingerprint==Build.FINGERPRINT)
        val rows=data.getJSONArray("stages");check(rows.length()<=PlanJAutoSchedule.profilesFor(isTvDevice(context)).size*PlanJAutoSchedule.steps.size)
        val stages=linkedMapOf<String,SavedStage>()
        for(n in 0 until rows.length()){
            val row=rows.getJSONObject(n);val record=row.getJSONObject("record");val origin=row.getJSONObject("origin")
            val key=row.getString("key")
            check(key==record.getString("profile")+"|"+record.getString("step")&&record.getBoolean("saved"))
            check(record.getString("sourceSha")==origin.getString("sourceSha")&&origin.getString("apkSha256").matches(Regex("[0-9a-f]{64}"))&&compatible(originIdentity(origin),id))
            val logs=row.getJSONArray("logs")
            check(logs.length() in 1..256)
            check(stages.put(key,SavedStage(record.getString("runId"),record.getString("route"),record,
                (0 until logs.length()).map{val l=logs.getJSONObject(it);LogProof(l.getString("uri"),l.getLong("bytes"),l.getString("sha256"))},origin))==null)
        }
        Checkpoint(id,stages,data.getString("original"))
    }.getOrNull()
    private fun persist(context:Context,journal:Checkpoint,backup:Boolean=false):Boolean{
        val rows=JSONArray()
        journal.stages.forEach{(key,s)->rows.put(JSONObject().put("key",key).put("record",s.record)
            .put("origin",s.origin).put("logs",JSONArray(s.logs.map{JSONObject().put("uri",it.uri).put("bytes",it.bytes).put("sha256",it.sha256)})))}
        val data=JSONObject().put("schema",3).put("identity",encodeIdentity(journal.identity))
            .put("original",journal.original).put("stages",rows)
        val pref=prefs(context);val edit=pref.edit()
        if(backup)pref.getString("journal",null)?.let{edit.putString("previous_journal",it)}
        return edit.putString("journal",data.toString()).commit()
    }
    internal fun recoverManifests(context:Context,target:ResumeIdentity,known:Set<String> = emptySet()):Map<String,SavedStage>{
        val resolver=context.contentResolver
        val collection=MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val candidates=mutableListOf<Pair<String,android.net.Uri>>()
        val name=MediaStore.MediaColumns.DISPLAY_NAME
        val path=MediaStore.MediaColumns.RELATIVE_PATH
        for(profile in PlanJAutoSchedule.profilesFor(isTvDevice(context))){
            resolver.query(collection,arrayOf(android.provider.BaseColumns._ID),
                "($name LIKE ? OR $name LIKE ?) AND $path=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
                arrayOf("pitwall-auto-${profile.id}-%.json","pitwall-auto-receipt-${profile.id}-%.json","Download/Pitwall/Benchmark/${profile.id}/"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC, ${android.provider.BaseColumns._ID} DESC")?.use{cursor->
                var count=0
                while(count<128&&cursor.moveToNext()){
                    candidates.add(profile.id to android.content.ContentUris.withAppendedId(collection,cursor.getLong(0)));count++
                }
            }
        }
        val recovered=linkedMapOf<String,SavedStage>()
        for((expectedProfile,uri) in candidates){
            if(PlanJAutoSchedule.steps.all{"$expectedProfile|${it.name}" in recovered||"$expectedProfile|${it.name}" in known})continue
            runCatching{
                val raw=checkNotNull(resolver.openInputStream(uri)).use{input->
                    val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(16*1024)
                    while(true){val n=input.read(buffer);if(n<0)break;check(n>0&&out.size()+n<=2*1024*1024);out.write(buffer,0,n)}
                    out.toString("UTF-8")
                }
                val manifest=JSONObject(raw)
                val profile=manifest.getString("profile")
                check(profile==expectedProfile&&manifest.getString("workloadKey")==target.workloadKey&&manifest.getInt("expected")==7)
                val rows=manifest.getJSONArray("stages");check(rows.length()<=7)
                for(i in 0 until rows.length())runCatching stage@{
                    val item=rows.getJSONObject(i);val record=item.getJSONObject("record");val origin=item.getJSONObject("origin")
                    val step=PlanJAutoSchedule.Step.valueOf(record.getString("step"))
                    val key="$profile|${step.name}"
                    if(key in recovered||key in known)return@stage
                    check(record.getString("profile")==profile&&record.getString("kind")=="STEP_END"&&record.getBoolean("saved")&&
                        record.getString("qualification")=="SAVED_NOT_RANKED"&&record.getString("runId")==origin.getString("runId")&&
                        origin.getString("kind")=="BEGIN"&&record.getString("sourceSha")==origin.getString("sourceSha")&&
                        origin.getString("apkSha256").matches(Regex("[a-f0-9]{64}"))&&compatible(originIdentity(origin),target))
                    check(record.getString("measurementKey")==measurementKey(step)&&record.getInt("durationSeconds")==step.seconds&&
                        record.getLong("actualDurationMs")>=step.seconds*1000L-(if(step.ordinal<3)1000L else 0L)&&
                        record.getLong("startPositionMs") in PlanJAutoSchedule.ANCHOR_MS..(PlanJAutoSchedule.ANCHOR_MS+35_000L))
                    val proofs=item.getJSONArray("logProofs");check(proofs.length() in 1..256)
                    val logs=(0 until proofs.length()).map{n->
                        val l=proofs.getJSONObject(n);val proof=LogProof(l.getString("uri"),l.getLong("bytes"),l.getString("sha256"))
                        check(proof.uri.startsWith("content://media/")&&proof.bytes in 1L..(6L*1024*1024)&&proof.sha256.matches(Regex("[a-f0-9]{64}")));proof
                    }
                    val stage=SavedStage(record.getString("runId"),record.getString("route"),record,logs,origin)
                    check(stage.route.startsWith("$profile ")&&stageLogPresent(context,stage))
                    if(step.ordinal<3)check(tracePresent(context,record)) else {
                        val capture=record.getString("captureId")
                        check(capture.isNotBlank()&&capture!="null"&&logs.any{proof->
                            PlanJBenchmarkSafety.prefixStream(PlanJCompressedLogs.open(context,android.net.Uri.parse(proof.uri)),proof.bytes).bufferedReader().useLines{lines->
                                lines.any{it.contains("PLAN_J_WINDOW_END captureId=$capture ")&&it.contains("sealed=true")&&it.contains("continuous=true")&&it.contains("dropped=0")}
                            }
                        })
                    }
                    recovered[key]=stage
                }
            }
        }
        return recovered
    }
    suspend fun refreshResume(context:Context){
        if(running)return
        val request = PlanJBenchmarkRequest.request
        val restored = withContext(Dispatchers.IO) { readCheckpoint(context) }
        if (running || request != PlanJBenchmarkRequest.request) return
        checkpoint = restored
        canResume=checkpoint?.stages?.isNotEmpty()==true
        refreshCounts(context)
    }
    private fun refreshCounts(context:Context){
        rendererProgress=PlanJAutoSchedule.profilesFor(isTvDevice(context)).associate{profile->profile.id to PlanJAutoSchedule.steps.count{step->checkpoint?.stages?.get("${profile.id}|${step.name}")?.record?.optString("measurementKey")==measurementKey(step)}}
    }
    private fun logProof(context:Context,uri:android.net.Uri):LogProof{
        val digest=MessageDigest.getInstance("SHA-256")
        var count=0L
        checkNotNull(context.contentResolver.openInputStream(uri)).use{input->
            val buffer=ByteArray(64*1024)
            while(true){
                val n=input.read(buffer);if(n<0)break
                count+=n;check(count<=6L*1024*1024){"Log segment too large"}
                digest.update(buffer,0,n)
            }
        }
        check(count>0)
        return LogProof(uri.toString(),count,digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)})
    }
    private fun stageLogPresent(context:Context,stage:SavedStage):Boolean{
        // Verify every original segment prefix. Appended bytes are allowed.
        return stage.logs.isNotEmpty()&&stage.logs.all{proof->runCatching{
            PlanJCompressedLogs.open(context,android.net.Uri.parse(proof.uri)).use{
                PlanJBenchmarkSafety.prefixHash(it,proof.bytes)==proof.sha256
            }
        }.getOrDefault(false)}&&stage.logs.asReversed().any{proof->runCatching{
            PlanJBenchmarkSafety.prefixStream(PlanJCompressedLogs.open(context,android.net.Uri.parse(proof.uri)),proof.bytes).bufferedReader().useLines{lines->
                lines.any{line->line.substringAfter("PLAN_J_AUTO_STEP_END ","").takeIf{it.startsWith("{")}?.let{
                    runCatching{JSONObject(it).toString()==stage.record.toString()}.getOrDefault(false)
                }==true}
            }==true
        }.getOrDefault(false)}
    }
    private fun sha256(input:java.io.InputStream):String{
        val digest=MessageDigest.getInstance("SHA-256")
        input.use{stream->
            val buffer=ByteArray(64*1024)
            while(true){val n=stream.read(buffer);if(n<0)break;digest.update(buffer,0,n)}
        }
        return digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    private fun environment(context:Context,view:View):String{
        fun setting(name:String)=runCatching{android.provider.Settings.System.getString(context.contentResolver,name)}.getOrNull()?:"UNKNOWN"
        val display=view.display
        val power=context.getSystemService(PowerManager::class.java)
        val audio=context.getSystemService(AudioManager::class.java)
        val plugged=runCatching{context.registerReceiver(null,android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_PLUGGED,-1)}.getOrNull()
        return "display=${display?.displayId}:${view.width}x${view.height} brightness=${setting("screen_brightness")} autoBrightness=${setting("screen_brightness_mode")} minHz=${setting("min_refresh_rate")} peakHz=${setting("peak_refresh_rate")} saver=${power?.isPowerSaveMode} volume=${audio?.getStreamVolume(AudioManager.STREAM_MUSIC)} plugged=$plugged"
    }
    private fun tracePresent(context:Context,row:JSONObject):Boolean{
        val file=row.optString("traceFile");val hash=row.optString("traceSha256");val bytes=row.optLong("traceBytes")
        if(file.isBlank()||!hash.matches(Regex("[0-9a-f]{64}"))||bytes !in 1L..PitwallShellDiagnosticsService.traceLimit(when(row.optString("step")){"NATIVE"->PitwallShellDiagnosticsService.NATIVE_TRACE;"JAVA"->PitwallShellDiagnosticsService.JAVA_TRACE;else->PitwallShellDiagnosticsService.TRACE}))return false
        return runCatching{
            val resolver=context.contentResolver
            val collection=MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val uri=resolver.query(collection,arrayOf(android.provider.BaseColumns._ID,MediaStore.MediaColumns.SIZE),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
                arrayOf(file),null)?.use{c->
                if(!c.moveToFirst()||c.getLong(1)!=(if(file.endsWith(".gz"))row.optLong("traceCompressedBytes") else bytes))null else{
                    val found=android.content.ContentUris.withAppendedId(collection,c.getLong(0))
                    if(c.moveToNext())null else found
                }
            }?:return false
            if(file.endsWith(".gz")){
                val proof=PlanJDiagnosticCompression.verify({checkNotNull(resolver.openInputStream(uri))},
                    PlanJDiagnosticCompression.Digest(bytes,hash),PlanJDiagnosticCompression.COMPRESSED_TRACE_MAX)
                proof.compressed.bytes==row.optLong("traceCompressedBytes")&&proof.compressed.sha256==row.optString("traceCompressedSha256")
            }else sha256(checkNotNull(resolver.openInputStream(uri)))==hash
        }.getOrDefault(false)
    }
    private fun measurementKey(step:PlanJAutoSchedule.Step)=when(step){
        PlanJAutoSchedule.Step.NATIVE->BuildConfig.PLAN_J_NATIVE_KEY
        PlanJAutoSchedule.Step.JAVA->BuildConfig.PLAN_J_JAVA_KEY
        PlanJAutoSchedule.Step.SYSTEM->BuildConfig.PLAN_J_SYSTEM_KEY
        else->BuildConfig.PLAN_J_WINDOW_KEY+"-prepared-anchor-v3"
    }
    private const val MIN_FREE=PitwallShellDiagnosticsService.TRACE_STORAGE_RESERVE
    private const val STAGE_FREE=256L*1024*1024
    private class Stop(message:String):Exception(message)
    private class StageFailure(message:String):Exception(message)
    // Descriptor-only sources are valid selected feeds, not live Media3 owners.
    // Inspect only an actually materialized player; never create one for diagnostics.
    internal fun hasLiveMaterializedPlayer(tiles:Iterable<Tile>):Boolean =
        tiles.any{it.feed.playerOrNull?.isCurrentMediaItemLive==true}
    fun start(app:AppState,context:Context,resume:Boolean=true,probeOnly:Boolean=false){
        if(running)return
        val reason=when{
            PlanRBenchmarkRequest.running||PlanRProduction.mode!=PlanRProductionProfile.STANDARD->"Stop Plan R diagnostics or restore Standard first"
            !probeOnly&&!app.isTv&&!app.settings.mobileRendererExperiments->"Enable Developer rendering experiments to compare renderers"
            app.isLive||hasLiveMaterializedPlayer(app.tiles)->"Use a recorded race replay, not live playback"
            app.tiles.isEmpty()||!app.playing->"Start the selected feeds first"
            app.tiles.map{it.contentId}.distinct().size!=1->"Select feeds from one replay"
            app.durationMs<PlanJAutoSchedule.minimumReplayMs->"Replay must extend beyond 1:06:30"
            app.decoderMode.name!="SINGLE"||!app.settings.nativeRustStitching||app.playbackSpeed!=1f->"Select single decoder, Rust, and 1x playback"
            !app.towerOpen||app.mapMode!=MapMode.TRACK||app.timing==null->"Enable the track map and timing tower first"
            app.castingActive||app.inPip||app.externalDisplayActive->"Use local full-screen playback"
            DiagnosticLogs.planJWindowBusy||ShizukuDiagnostics.operationActive->"Finish the existing recording first"
            runCatching{StatFs(context.filesDir.absolutePath).availableBytes<MIN_FREE}.getOrDefault(true)->"Free at least 2.125 GiB of storage"
            else->null
        }
        if(reason!=null){status=reason;Toast.makeText(context,reason,Toast.LENGTH_LONG).show();return}
        resumeRequested=resume&&!probeOnly
        probesOnly=probeOnly
        // Starting fresh does not destroy the last checkpoint before any new stage is saved.
        stopRequested=false;status=if(probeOnly)"Preparing three-producer verification" else if(resume)"Checking continuation identity" else "Preparing automated benchmark"
        PlanJBenchmarkRequest.start(::execute)
        app.layoutSheetOpen=false;app.chromeVisible=false
        if(!DiagnosticLogs.recording)DiagnosticLogs.setEnabled(context,true)
        if(!ShizukuDiagnostics.ready)ShizukuDiagnostics.enable(context)
    }
    fun stop(){if(running){
        stopRequested=true;ShizukuDiagnostics.cancelTrace()
        if(DiagnosticLogs.planJWindowBusy)DiagnosticLogs.requestPlanJWindow(0)
        status="Stopping; retiring active diagnostic"
    }}
    private fun restoreSavedQuality(app:AppState,saved:String):Boolean{
        val desired=PlanJWorkloadMatch.savedQualitiesForSameLayout(saved,signature(app))?:return false
        val changes=app.tiles.mapNotNull{tile->
            val quality=desired["${tile.contentId}:${tile.channel.channelId}"]?:return false
            if(quality!=app.settings.videoQualityForFeed(tile.feed.sourceStream.profileLabel))tile to quality else null
        }
        // Never request a rendition the source does not actually offer.
        if(changes.any{(tile,quality)->quality!=VideoQuality.AUTO&&quality !in app.sourceQualityOptions(tile)})return false
        changes.forEach{(tile,quality)->app.chooseFeedVideoQuality(tile.id,quality)}
        return changes.isNotEmpty()
    }
    private fun signature(app:AppState):String=buildString{
        append(app.layoutMode);append('|');append(app.mapMode);append('|');append(app.towerOpen)
        append('|');append(app.mapOpacity);append('|');append(app.towerOpacity);append('|');append(app.radioOpen)
        append("|audio=${app.settings.commentary}|captions=${app.settings.subtitles}|softwareDrm=${app.settings.softwareDrm}|quality=${app.settings.videoQuality}")
        val m=app.activeMapPanel;val t=app.towerSpot
        append("|map=${m.x},${m.y},${m.w},${m.h}|tower=${t.x},${t.y},${t.w},${t.h}")
        for(tile in app.tiles){
            append("|${tile.contentId}:${tile.channel.channelId}:${app.settings.videoQualityForFeed(tile.feed.sourceStream.profileLabel)}:${tile.x},${tile.y},${tile.w},${tile.h}:${tile.z}:${tile.audible}")
        }
    }
    private suspend fun execute(app:AppState,view:View){
        val fallback=app.settings.planJSelection
        PlanJBenchmarkSafety.run(body={Execution(app, view).run()},onFailure={e->
            status="Benchmark safely stopped: "+DiagnosticRedaction.redact(e.message.orEmpty()).take(250)
            DiagnosticLogs.append(view.context.applicationContext,"PLAN_J_AUTO_BOUNDARY_FAILURE "+status)
            runCatching{app.settings.applyPlanJSelection(fallback)}
            withContext(Dispatchers.IO){
                val context=view.context.applicationContext
                runCatching{DiagnosticLogs.flushBenchmark(context)}
                runCatching{DiagnosticLogs.setBenchmarkProfile(context,null)}
                runCatching{saveSummary(context,"boundary-${android.os.Process.myPid()}-${SystemClock.elapsedRealtime()}",
                    JSONObject().put("schema",3).put("status","BOUNDARY_FAILURE").put("sourceSha",BuildConfig.SOURCE_SHA)
                        .put("detail",status).put("qualification","NOT_RANKED"))}
            }
        })
    }
    private class Execution(val app: AppState, val view: View) {
        val context=view.context.applicationContext
        val original=app.settings.planJSelection
        val runId="${android.os.Process.myPid()}-${SystemClock.elapsedRealtime()}"
        val power=context.getSystemService(PowerManager::class.java)
        val battery=context.getSystemService(BatteryManager::class.java)
        var attempted=0;var saved=0;var failures=0;var reused=0;var collectedUnqualified=0
        var finish="COMPLETED"
        var currentProfile="none";var currentStep="none"
        var expectedSignature=""
        var began=false
        var currentCapture:String?=null
        var actualDuration=0L
        var currentTrace:ShizukuDiagnostics.TraceOutcome?=null
        var resumableWindow=false
        var stageOpen=false
        var stageStarted=0L
        var requestedSeconds=0
        var actualStartPosition=0L
        var stageStartSegments=0
        var identity:ResumeIdentity?=null
        var journal:Checkpoint?=null
        var preflightPassed=false
        var preflightAttempted=false
        var collecting=false
        val deviations=linkedSetOf<String>()
        var stageStartLayout=""
        var stageStartEnvironment=""
        var stageCaptureRoute=""
        var qualityRestored=false
        var origin:JSONObject?=null
        val verifiedKeys=linkedSetOf<String>()
        var expectedEnvironment=""
        var nextHealthCheck=0L
        val results=JSONArray()
        fun event(kind:String,vararg fields:Pair<String,Any?>):JSONObject{
            val o=JSONObject().put("kind",kind).put("runId",runId).put("uptimeMs",SystemClock.elapsedRealtime())
                .put("profile",currentProfile).put("step",currentStep).put("sourceSha",BuildConfig.SOURCE_SHA)
            fields.forEach{(k,v)->o.put(k,v?:JSONObject.NULL)}
            if(kind in setOf("BEGIN","STEP_END","STEP_REUSED","PROFILE_SKIPPED","PREFLIGHT","PROBE","WORKLOAD_MISMATCH","RECOVERY","END"))results.put(JSONObject(o.toString()))
            if(kind!="STEP_END")DiagnosticLogs.append(context,"PLAN_J_AUTO_$kind $o")
            return o
        }
        fun guard(checkLayout:Boolean=true){
            if(stopRequested)throw Stop("User stopped")
            if(app.tiles.isEmpty())throw Stop("Playback viewer exited; feeds released")
            if(!view.isAttachedToWindow||view.windowVisibility!=View.VISIBLE||app.inPip)throw Stop("Viewer left foreground")
            if(app.castingActive||app.externalDisplayActive)throw Stop("Playback transferred to another display")
            if(!DiagnosticLogs.recording)throw Stop("Diagnostic logging stopped")
            if(app.isLive)throw Stop("Playback changed to live")
            if(collecting){
                if(!app.playing)deviations.add("playback paused")
                if(app.playbackSpeed!=1f)deviations.add("playback speed")
                if(app.decoderMode.name!="SINGLE")deviations.add("decoder mode")
                if(!app.settings.nativeRustStitching)deviations.add("Rust pipeline")
            }
            if(checkLayout&&expectedSignature.isNotEmpty()){
                val actual=signature(app)
                PlanJWorkloadMatch.layoutDifference(expectedSignature,actual)?.let{reason->
                    if(collecting&&deviations.add(reason))event("WORKLOAD_MISMATCH","reason" to reason,"expectedLayout" to expectedSignature,"actualLayout" to actual)
                }
            }
            if(collecting&&currentProfile!="none"&&app.settings.planJSelection.canonicalized().id!=currentProfile)deviations.add("renderer changed")
            val now=SystemClock.elapsedRealtime()
            if(now>=nextHealthCheck){
                nextHealthCheck=now+5000L
                if(identity!=null&&DiagnosticLogs.benchmarkLogEpoch!=identity?.logEpoch)throw Stop("Diagnostic log session changed")
                if(expectedEnvironment.isNotEmpty()){
                    val actual=environment(context,view)
                    if(!app.isTv&&!actual.endsWith("plugged=0"))throw Stop("Device connected to power")
                    PlanJWorkloadMatch.collectionEnvironmentDifference(expectedEnvironment,actual)?.let{reason->
                        if(collecting&&deviations.add(reason))event("WORKLOAD_MISMATCH","reason" to reason,"expectedEnvironment" to expectedEnvironment,"actualEnvironment" to actual)
                    }
                }
                val level=battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if(!app.isTv&&level!=null&&level in 0..15)throw Stop("Battery at or below 15%")
                if(app.settings.thermalPlaybackAdaptation && (power?.currentThermalStatus?:0)>=PowerManager.THERMAL_STATUS_CRITICAL)throw Stop("Device thermal status critical")
            }
        }
        suspend fun await(limitMs:Long,description:String,checkLayout:Boolean=true,predicate:()->Boolean){
            val until=SystemClock.elapsedRealtime()+limitMs
            while(true){
                guard(checkLayout)
                if(predicate())return
                if(SystemClock.elapsedRealtime()>=until)throw StageFailure(description)
                delay(250)
            }
        }
        fun active():Boolean{
            val line=PlanJRuntimeSnapshot.line
            return line.contains(" requested=$currentProfile ")&&
                (line.contains(" status=ACTIVATED ")||line.contains(" status=ORIGINAL "))&&
                line.contains(" scope=map+tower ")&&app.observedActiveVideoDecoders==1&&app.playing&&app.playbackSpeed==1f&&app.settings.nativeRustStitching&&app.decoderMode.name=="SINGLE"&&
                app.tiles.any{it.feed.activeVideoDecoderCount==1&&it.feed.playerOrNull?.isPlaying==true}
        }
        fun actualRoute():String {
            val raw=PlanJRuntimeSnapshot.line.substringAfter(" requested=").substringBefore(" epoch=")
            val roles=raw.substringAfter(" actual=","").substringBefore(" reason=").split(Regex(",(?=map=|tower=)")).sorted().joinToString(",")
            val line=raw.substringBefore(" actual=")+" actual="+roles+" reason="+raw.substringAfter(" reason=")
            val format=app.benchmarkPlaybackOwner?.playerOrNull?.videoFormat
            return "$line|format=${format?.sampleMimeType}:${format?.width}x${format?.height}:${format?.frameRate}|decoders=${app.observedActiveVideoDecoders}"
        }
        fun frames(owner:FeedPlayer)=owner.playerOrNull?.videoDecoderCounters?.renderedOutputBufferCount?:0
        suspend fun committedSeek(target:Long){
            val before=app.benchmarkSeekDispatch
            event("SEEK_REQUEST","targetMs" to target,"fromMs" to app.castFramePositionMs,"dispatchBefore" to before)
            app.seekTo(target)
            await(45_000L,"Committed replay seek or renderer activation timed out"){
                app.chromeVisible=false
                PlanJAutoSchedule.seekCommitted(before,app.benchmarkSeekDispatch,app.benchmarkSeekPending,app.castFramePositionMs,target,active())
            }
            event("SEEK_COMMITTED","targetMs" to target,"positionMs" to app.castFramePositionMs,"dispatch" to app.benchmarkSeekDispatch)
        }
        suspend fun settle(target:Long){
            committedSeek(target)
            val owner=checkNotNull(app.benchmarkPlaybackOwner)
            val initial=app.castFramePositionMs
            val initialFrames=frames(owner)
            val dispatch=app.benchmarkSeekDispatch
            await(20_000L,"Post-seek playback did not advance"){
                active()&&!app.benchmarkSeekPending&&app.benchmarkSeekDispatch==dispatch&&
                    app.benchmarkPlaybackOwner===owner&&PlanJAutoSchedule.progressed(initial,app.castFramePositionMs,initialFrames,frames(owner))
            }
            // Exclude decoder seek/renderer switch warmup from steady windows.
            val until=SystemClock.elapsedRealtime()+10_000L
            await(25_000L,"Renderer did not settle"){active()&&!app.benchmarkSeekPending&&app.benchmarkSeekDispatch==dispatch&&app.benchmarkPlaybackOwner===owner&&SystemClock.elapsedRealtime()>=until}
            event("READY","positionMs" to app.castFramePositionMs,"renderedFrames" to frames(owner),"dispatch" to dispatch)
        }
        suspend fun capture(step:PlanJAutoSchedule.Step):Pair<Boolean,String>{
            val mode=when(step){
                PlanJAutoSchedule.Step.NATIVE->ShizukuDiagnostics.TraceMode.NATIVE
                PlanJAutoSchedule.Step.JAVA->ShizukuDiagnostics.TraceMode.JAVA
                PlanJAutoSchedule.Step.SYSTEM->ShizukuDiagnostics.TraceMode.SYSTEM
                else->null
            }
            if(mode!=null){
                if(!ShizukuDiagnostics.ready){
                    ShizukuDiagnostics.recover(context)
                    await(20_000L,"Shizuku reconnection failed"){ShizukuDiagnostics.ready}
                }
                if(!ShizukuDiagnostics.startTrace(context,mode,currentProfile)){
                    if(!ShizukuDiagnostics.ready&&!ShizukuDiagnostics.operationActive){
                        ShizukuDiagnostics.recover(context)
                        await(20_000L,"Shizuku recovery failed"){ShizukuDiagnostics.ready}
                        settle(PlanJAutoSchedule.ANCHOR_MS)
                        if(!ShizukuDiagnostics.startTrace(context,mode,currentProfile))return false to ShizukuDiagnostics.status
                    }else return false to ShizukuDiagnostics.status
                }
                val dispatch=app.benchmarkSeekDispatch
                val owner=app.benchmarkPlaybackOwner
                var altered=false
                await((step.seconds+180)*1000L+4*maxOf(60_000L,PitwallShellDiagnosticsService.traceLimit(mode.code)/1024L)+30_000L,"Trace completion timed out"){
                    if(app.benchmarkSeekDispatch!=dispatch||app.benchmarkPlaybackOwner!==owner||app.layoutSheetOpen||app.chromeVisible)altered=true
                    ShizukuDiagnostics.lastTraceOutcome?.mode==mode&&!ShizukuDiagnostics.operationActive
                }
                val result=checkNotNull(ShizukuDiagnostics.lastTraceOutcome)
                currentTrace=result;actualDuration=result.durationMs
                if(altered)deviations.add("controls or playback owner changed during trace")
                return (result.saved&&result.file!=null&&result.sha256!=null&&result.durationMs>=step.seconds*1000L-1000L) to result.detail
            }
            val seek=step==PlanJAutoSchedule.Step.SEEK
            val accepted=DiagnosticLogs.requestAutomatedWindow(step.seconds,if(seek)app.settings.planJSelection else null)
            if(!accepted)return false to "Capture request rejected"
            await(120_000L,"System snapshot preparation timed out"){DiagnosticLogs.automatedWindowReady||DiagnosticLogs.planJWindowOutcome!=null}
            if(!DiagnosticLogs.automatedWindowReady)return false to (DiagnosticLogs.planJWindowOutcome?.detail?:"Capture preparation failed")
            collecting=false
            await(120_000L,"Snapshot operation did not retire"){!ShizukuDiagnostics.operationActive}
            settle(PlanJAutoSchedule.ANCHOR_MS)
            deviations.clear()
            stageStartLayout=signature(app);stageStartEnvironment=environment(context,view);stageCaptureRoute=actualRoute()
            collecting=true
            if(!DiagnosticLogs.releaseAutomatedWindow())return false to "Prepared capture no longer available"
            await(50_000L,"Capture did not start"){DiagnosticLogs.activePlanJWindowId!=null||DiagnosticLogs.planJWindowOutcome!=null}
            currentCapture=DiagnosticLogs.activePlanJWindowId
            actualStartPosition=app.castFramePositionMs
            event("CAPTURE", "captureId" to currentCapture)
            if(seek&&currentCapture!=null){
                // Exercise an actual production seek only after the lifecycle
                // window starts. This is not a cold process startup measurement.
                val target=PlanJAutoSchedule.ANCHOR_MS+60_000L
                event("SEEK","targetMs" to target,"fromMs" to app.castFramePositionMs)
                committedSeek(target)
                event("SEEK_RECOVERED","positionMs" to app.castFramePositionMs)
            }
            var interrupted=false
            val captureDispatch=app.benchmarkSeekDispatch
            val captureOwner=app.benchmarkPlaybackOwner
            await((step.seconds+120)*1000L,"Capture completion timed out"){
                if(seek&&!app.layoutSheetOpen)app.chromeVisible=false
                if(app.layoutSheetOpen||(!seek&&app.chromeVisible)||app.benchmarkSeekDispatch!=captureDispatch||app.benchmarkPlaybackOwner!==captureOwner)interrupted=true
                DiagnosticLogs.planJWindowOutcome!=null&&!DiagnosticLogs.planJWindowBusy
            }
            val result=checkNotNull(DiagnosticLogs.planJWindowOutcome)
            val seal=result.seal
            actualDuration=seal?.durationMs?:0L
            val complete=seal!=null&&seal.captureId==currentCapture&&seal.durationMs>=step.seconds*1000L&&seal.samples>=2&&seal.continuous&&seal.dropped==0
            resumableWindow=complete&&seal?.continuous==true&&seal?.dropped==0&&seal?.shellComplete==true
            if(interrupted)deviations.add("controls or playback owner changed during window")
            if(!resumableWindow)deviations.add("window or shell snapshot incomplete")
            return (result.saved&&complete) to (result.detail+if(!complete)" · missing or short capture seal" else "")
        }

        suspend fun run() {
            try {
                val actualIdentity = prepare()
                runProfiles(actualIdentity)
                if(failures>0&&finish=="COMPLETED")finish="COMPLETED_WITH_FAILURES"
            }catch(e:Stop){finish="STOPPED: "+e.message}
            catch(e:StageFailure){finish="FAILED: "+e.message}
            catch(e:CancellationException){finish="INTERRUPTED: viewer closed";throw e}
            catch(e:Exception){finish="FAILED: "+DiagnosticRedaction.redact(e.message.orEmpty()).take(250)}
            finally{
                retire()
            }
        }

        private suspend fun prepare(): ResumeIdentity {
            checkpoint = withContext(Dispatchers.IO) { readCheckpoint(context) }
            canResume = checkpoint?.stages?.isNotEmpty() == true
            refreshCounts(context)
            // Permission dialog is allowed before any timed window.
            val deadline=SystemClock.elapsedRealtime()+60_000L
            while((!ShizukuDiagnostics.ready||!DiagnosticLogs.recording)&&SystemClock.elapsedRealtime()<deadline&&!stopRequested)delay(500)
            if(!DiagnosticLogs.recording)throw Stop("Diagnostic logging could not start")
            if(resumeRequested){
                val saved=checkpoint?.takeIf{it.stages.isNotEmpty()&&it.identity.workloadKey==BuildConfig.PLAN_J_WORKLOAD_KEY&&it.identity.fingerprint==Build.FINGERPRINT}
                if(saved!=null&&restoreSavedQuality(app,saved.identity.layout)){
                    qualityRestored=true
                    DiagnosticLogs.append(context,"PLAN_J_AUTO_QUALITY_RESTORED previous saved workload")
                    delay(2000)
                }
            }
            // The sheet closes asynchronously and orientation/layout can still
            // be changing. Seal identity only after 3 seconds of stable geometry.
            status="Waiting for playback layout to stabilise"
            var stableSince=SystemClock.elapsedRealtime()
            var candidateLayout=signature(app)
            var candidateEnvironment=environment(context,view)
            await(30_000L,"Playback layout did not stabilise",checkLayout=false){
                app.chromeVisible=false
                val layout=signature(app);val env=environment(context,view)
                if(PlanJWorkloadMatch.layoutDifference(candidateLayout,layout)!=null||PlanJWorkloadMatch.collectionEnvironmentDifference(candidateEnvironment,env)!=null||
                    app.benchmarkSeekPending||app.layoutSheetOpen||view.width<=0||view.height<=0||
                    (view.width>view.height)!=(view.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE)){
                    candidateLayout=layout;candidateEnvironment=env;stableSince=SystemClock.elapsedRealtime()
                }
                SystemClock.elapsedRealtime()-stableSince>=3000L
            }
            expectedSignature=signature(app)
            expectedEnvironment=environment(context,view)
            val apk=withContext(Dispatchers.IO){sha256(File(context.applicationInfo.sourceDir).inputStream())}
            val actualIdentity=ResumeIdentity(BuildConfig.SOURCE_SHA,apk,Build.FINGERPRINT,android.os.Process.myPid(),DiagnosticLogs.benchmarkLogEpoch,expectedSignature,expectedEnvironment,BuildConfig.PLAN_J_WORKLOAD_KEY)
            identity=actualIdentity
            origin=event("BEGIN","apkSha256" to apk,"deviceFingerprint" to Build.FINGERPRINT,"pid" to actualIdentity.pid,
                "logEpoch" to actualIdentity.logEpoch,"workloadKey" to actualIdentity.workloadKey,"environment" to expectedEnvironment,"resumeRequested" to resumeRequested,"probeOnly" to probesOnly,"anchorMs" to PlanJAutoSchedule.ANCHOR_MS,
                "deviceRole" to if(app.isTv)"tv" else "phone","profileRegistryVersion" to PlanJProfileRegistry.VERSION,"profileInventoryVersion" to 1,
                "profiles" to PlanJAutoSchedule.profilesFor(app.isTv).joinToString(","){it.id},
                "layout" to expectedSignature,"savedQualityRestored" to qualityRestored,"shizukuReady" to ShizukuDiagnostics.ready,
                "batteryPercent" to battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            began=true
            guard()
            if(!probesOnly){
                if(resumeRequested){
                    status="Checking saved renderer evidence"
                    val compatibleSaved=checkpoint?.takeIf{compatible(it.identity,actualIdentity)}
                    val backup=withContext(Dispatchers.IO){readCheckpoint(context,"previous_journal")?.takeIf{compatible(it.identity,actualIdentity)}}
                    val recovered=withContext(Dispatchers.IO){
                        runCatching{recoverManifests(context,actualIdentity)}.onFailure{
                            DiagnosticLogs.append(context,"PLAN_J_MANIFEST_RECOVERY_FAILED "+it.javaClass.simpleName)
                        }.getOrDefault(emptyMap())
                    }
                    val merged=linkedMapOf<String,SavedStage>()
                    merged.putAll(recovered)
                    backup?.stages?.forEach{(key,stage)->if(key !in merged&&compatible(originIdentity(stage.origin),actualIdentity))merged[key]=stage}
                    compatibleSaved?.stages?.forEach{(key,stage)->if(key !in merged&&compatible(originIdentity(stage.origin),actualIdentity))merged[key]=stage}
                    if(merged.isEmpty()&&checkpoint?.stages?.isNotEmpty()==true&&compatibleSaved==null){
                        val reason=difference(checkNotNull(checkpoint).identity,actualIdentity)
                        event("WORKLOAD_MISMATCH","reason" to reason,"expectedLayout" to checkpoint?.identity?.layout,
                            "actualLayout" to actualIdentity.layout,"expectedEnvironment" to checkpoint?.identity?.environment,
                            "actualEnvironment" to actualIdentity.environment)
                        event("RECOVERY","action" to "NEW_WORKLOAD_PRIOR_EVIDENCE_PRESERVED","reason" to reason)

                    }
                    journal=Checkpoint(actualIdentity,merged,PlanJSelectionCodec.encode(original))
                    event("RECOVERY","manifestStages" to recovered.size,"checkpointCandidates" to merged.size)
                    // Persist recovered candidates without rewriting their origin.
                    if(merged.isNotEmpty()){
                        withContext(Dispatchers.IO){check(persist(context,checkNotNull(journal),backup=true))}
                        checkpoint=journal;refreshCounts(context)
                    }
                }else journal=Checkpoint(actualIdentity,linkedMapOf(),PlanJSelectionCodec.encode(original))
                // An empty fresh run must not replace a previous checkpoint.
            }
            if(!ShizukuDiagnostics.ready&&probesOnly)throw Stop("Diagnostic preflight: Shizuku is not connected")
            if(!app.isTv&&!expectedEnvironment.endsWith("plugged=0"))throw Stop("Unplug the phone before automatic physical benchmarking")
            return actualIdentity
        }

        private suspend fun runProfiles(actualIdentity: ResumeIdentity) {
            val profiles=if(probesOnly&&app.isTv) listOf(app.settings.planJSelection.canonicalized().entry)
            else if(probesOnly&&!app.settings.mobileRendererExperiments) PlanJAutoSchedule.profiles.filter{it.id==PlanJDevicePolicy.MOBILE_DEFAULT}
            else PlanJAutoSchedule.profilesFor(app.isTv)
            profilesLoop@ for((index,profile) in profiles.withIndex()){
                guard()
                currentProfile=profile.id;currentStep="activation"
                status="${index+1}/${profiles.size} · ${profile.label}: checking completed stages"
                check(app.settings.applyPlanJSelection(PlanJSelection(profile.id)))
                withContext(Dispatchers.IO){check(DiagnosticLogs.setBenchmarkProfile(context,profile.id)){"Could not open renderer log"}}
                event("PROFILE_BEGIN","name" to profile.label)
                try{settle(PlanJAutoSchedule.ANCHOR_MS)}catch(e:StageFailure){
                    if(probesOnly){finish="VERIFICATION_FAILED: renderer activation";break@profilesLoop}
                    event("PROFILE_SKIPPED","reason" to e.message,"actual" to PlanJRuntimeSnapshot.line)
                    failures+=PlanJAutoSchedule.steps.size;continue
                }
                if(!preflightAttempted){
                    preflightAttempted=true
                    currentStep="preflight"
                    status="Checking diagnostic transport and target trace coverage"
                    val mode=ShizukuDiagnostics.TraceMode.PREFLIGHT
                    var preflightError=""
                    val started=ShizukuDiagnostics.startTrace(context,mode,currentProfile)
                    if(started){
                        try{
                            await((mode.seconds+180)*1000L+4*maxOf(60_000L,PitwallShellDiagnosticsService.traceLimit(mode.code)/1024L)+30_000L,"Diagnostic preflight timed out"){ShizukuDiagnostics.lastTraceOutcome?.mode==mode&&!ShizukuDiagnostics.operationActive}
                        }catch(e:StageFailure){
                            preflightError=e.message.orEmpty();ShizukuDiagnostics.cancelTrace()
                            await(120_000L,"Preflight did not retire"){!ShizukuDiagnostics.operationActive}
                        }
                    }
                    val probe=if(started)ShizukuDiagnostics.lastTraceOutcome?.takeIf{it.mode==mode}else null
                    preflightPassed=probe?.saved==true&&preflightError.isEmpty()
                    event("PREFLIGHT","passed" to preflightPassed,"detail" to (probe?.detail?:preflightError.ifBlank{ShizukuDiagnostics.status}),"traceFile" to probe?.file,"traceBytes" to probe?.bytes,"traceSha256" to probe?.sha256,"traceCompressedBytes" to probe?.compressedBytes,"traceCompressedSha256" to probe?.compressedSha256)
                    if(ShizukuDiagnostics.operationActive)await(120_000L,"Preflight did not retire",checkLayout=false){!ShizukuDiagnostics.operationActive}
                    if(!ShizukuDiagnostics.traceRetirementConfirmed)throw Stop("Preflight trace retirement unconfirmed")
                    if(probesOnly&&!preflightPassed){finish="VERIFICATION_FAILED: preflight";break@profilesLoop}
                    if(probesOnly)settle(PlanJAutoSchedule.ANCHOR_MS)
                }
                if(probesOnly){
                    for(mode in listOf(ShizukuDiagnostics.TraceMode.NATIVE_PROBE,ShizukuDiagnostics.TraceMode.JAVA)){
                        status="Verify "+mode.label
                        settle(PlanJAutoSchedule.ANCHOR_MS)
                        if(!ShizukuDiagnostics.startTrace(context,mode,currentProfile)){
                            failures++;finish="VERIFICATION_FAILED: "+ShizukuDiagnostics.status;break
                        }
                        await((mode.seconds+180)*1000L+4*maxOf(60_000L,PitwallShellDiagnosticsService.traceLimit(mode.code)/1024L)+30_000L,"Verification timed out"){
                            ShizukuDiagnostics.lastTraceOutcome?.mode==mode&&!ShizukuDiagnostics.operationActive
                        }
                        val result=checkNotNull(ShizukuDiagnostics.lastTraceOutcome)
                        event("PROBE","mode" to mode.name,"passed" to result.saved,"detail" to result.detail,
                            "traceFile" to result.file,"traceBytes" to result.bytes,"traceSha256" to result.sha256,"traceCompressedBytes" to result.compressedBytes,"traceCompressedSha256" to result.compressedSha256,"actualDurationMs" to result.durationMs)
                        if(!result.saved){failures++;finish="VERIFICATION_FAILED: "+mode.label;break}
                    }
                    if(failures==0)finish="VERIFICATION_PASSED"
                    break@profilesLoop
                }
                for((stepIndex,step) in PlanJAutoSchedule.steps.withIndex()){
                    runStep(profile, index, profiles.size, step, stepIndex, actualIdentity)
                }
                event("PROFILE_END")
                withContext(Dispatchers.IO){runCatching{if(verifiedKeys.any{it.startsWith("${profile.id}|")})publishRendererProgress(context,checkNotNull(journal),profile.id,verifiedKeys)}}
            }
        }

        private suspend fun runStep(profile: PlanJProfileRegistry.Entry, index: Int, profileCount: Int,
                            step: PlanJAutoSchedule.Step, stepIndex: Int, actualIdentity: ResumeIdentity) {
            guard()
            val key="${profile.id}|${step.name}"
            currentStep=step.name;currentCapture=null;actualDuration=0L;currentTrace=null;resumableWindow=false;actualStartPosition=0L;collecting=false;deviations.clear();stageStartLayout="";stageStartEnvironment=""
            if (reuseStage(key, step, actualIdentity)) return
            verifiedKeys.remove(key)
            attempted++;stageOpen=true;stageStarted=SystemClock.elapsedRealtime();requestedSeconds=step.seconds
            stageStartSegments=withContext(Dispatchers.IO){DiagnosticLogs.benchmarkSegments().size}
            status="${index+1}/${profileCount} · ${profile.label} · ${stepIndex+1}/${PlanJAutoSchedule.steps.size}: ${step.label}"
            event("STEP_BEGIN","durationSeconds" to step.seconds)
            var result:Pair<Boolean,String>
            try{
                if(StatFs(context.filesDir.absolutePath).availableBytes<STAGE_FREE)throw Stop("Storage running low")
                if(app.settings.planJSelection.canonicalized().id!=profile.id)
                    check(app.settings.applyPlanJSelection(PlanJSelection(profile.id)))
                if(step.ordinal<3)settle(PlanJAutoSchedule.ANCHOR_MS)
                if(step==PlanJAutoSchedule.Step.ENDURANCE){
                    // Prior profiling is deliberately separated by an
                    // additional quiet, trace-free minute.
                    val until=SystemClock.elapsedRealtime()+60_000L
                    await(75_000L,"Endurance warmup interrupted"){active()&&SystemClock.elapsedRealtime()>=until}
                    settle(PlanJAutoSchedule.ANCHOR_MS)
                }
                stageCaptureRoute=actualRoute()
                stageStartLayout=signature(app);stageStartEnvironment=environment(context,view)
                actualStartPosition=app.castFramePositionMs
                collecting=true
                result=capture(step)
                collecting=false
                PlanJWorkloadMatch.layoutDifference(expectedSignature,stageStartLayout)?.let{deviations.add(it)}
                PlanJWorkloadMatch.collectionEnvironmentDifference(expectedEnvironment,stageStartEnvironment)?.let{deviations.add(it)}
                PlanJWorkloadMatch.layoutDifference(stageStartLayout,signature(app))?.let{deviations.add(it)}
                PlanJWorkloadMatch.collectionEnvironmentDifference(stageStartEnvironment,environment(context,view))?.let{deviations.add(it)}
                if(actualStartPosition !in PlanJAutoSchedule.ANCHOR_MS..(PlanJAutoSchedule.ANCHOR_MS+35_000L)||!active()||!PlanJWorkloadMatch.routeMatches(stageCaptureRoute,actualRoute()))deviations.add("renderer/playback route or anchor changed")
            }catch(e:StageFailure){
                collecting=false
                result=false to (e.message?:"Stage failed")
                if(DiagnosticLogs.planJWindowBusy)DiagnosticLogs.requestPlanJWindow(0)
                // Never overlap a timed capture with a still-running trace.
                ShizukuDiagnostics.cancelTrace()
                await(120_000L,"Previous diagnostics did not retire"){!ShizukuDiagnostics.operationActive&&!DiagnosticLogs.planJWindowBusy}
            }
            sealStage(key, profile, step, actualIdentity, result)
            // A failed producer is not a failure of unrelated diagnostics.
            // Never begin another capture until the prior operation retires.
            if(ShizukuDiagnostics.operationActive||DiagnosticLogs.planJWindowBusy){
                await(120_000L,"Previous diagnostics did not retire",checkLayout=false){!ShizukuDiagnostics.operationActive&&!DiagnosticLogs.planJWindowBusy}
            }
            if(!ShizukuDiagnostics.traceRetirementConfirmed)throw Stop("Previous trace retirement unconfirmed")
        }

        private suspend fun reuseStage(key: String, step: PlanJAutoSchedule.Step, actualIdentity: ResumeIdentity): Boolean {
            val prior=journal?.stages?.get(key)
            if(prior!=null&&compatible(originIdentity(prior.origin),actualIdentity)&&compatible(originIdentity(prior.origin),actualIdentity.copy(layout=signature(app),environment=environment(context,view)))&&prior.record.optString("measurementKey")==measurementKey(step)&&PlanJWorkloadMatch.routeMatches(prior.route,actualRoute())&&prior.record.optLong("startPositionMs") in PlanJAutoSchedule.ANCHOR_MS..(PlanJAutoSchedule.ANCHOR_MS+35_000L)){
                val priorTrace=step in setOf(PlanJAutoSchedule.Step.NATIVE,PlanJAutoSchedule.Step.JAVA,PlanJAutoSchedule.Step.SYSTEM)
                val available=withContext(Dispatchers.IO){
                    val valid=stageLogPresent(context,prior)&&(!priorTrace||tracePresent(context,prior.record))
                    if(valid&&!ShizukuDiagnostics.operationActive&&!DiagnosticLogs.planJWindowBusy){
                        val activeUris=DiagnosticLogs.benchmarkSegments().toSet()
                        prior.logs.map{android.net.Uri.parse(it.uri)}.distinct().filter{it !in activeUris}.forEach{
                            runCatching{PlanJCompressedLogs.compress(context,it)}
                        }
                    }
                    valid
                }
                guard()
                if(available){
                    verifiedKeys.add(key)
                    reused++
                    event("STEP_REUSED","priorRunId" to prior.runId,"priorUptimeMs" to prior.record.optLong("uptimeMs"),
                        "durationSeconds" to step.seconds,"actualDurationMs" to prior.record.optLong("actualDurationMs"),
                        "captureId" to prior.record.optString("captureId").takeUnless{it=="null"||it.isBlank()},
                        "traceFile" to prior.record.optString("traceFile").takeUnless{it=="null"||it.isBlank()},
                        "traceSha256" to prior.record.optString("traceSha256").takeUnless{it=="null"||it.isBlank()},
                        "traceBytes" to prior.record.optLong("traceBytes").takeIf{it>0},
                        "traceCompressedBytes" to prior.record.optLong("traceCompressedBytes").takeIf{it>0},
                        "traceCompressedSha256" to prior.record.optString("traceCompressedSha256").takeUnless{it=="null"||it.isBlank()},"route" to prior.route,
                        "startPositionMs" to prior.record.optLong("startPositionMs"),"measurementKey" to prior.record.optString("measurementKey"),"origin" to prior.origin,"originRecord" to prior.record,
                        "originLogProofs" to JSONArray(prior.logs.map{JSONObject().put("bytes",it.bytes).put("sha256",it.sha256)}),
                        "captureVerified" to true,"currentEnvironment" to environment(context,view),"qualification" to "REUSED_NOT_RANKED")
                    return true
                }
            }
            // Keep prior evidence until a replacement has been sealed.
            if(prior!=null)event("RECOVERY","stage" to key,"action" to "RERUN_UNVERIFIED","reason" to
                (if(prior.record.optString("measurementKey")!=measurementKey(step))"measurement contract"
                else if(!PlanJWorkloadMatch.routeMatches(prior.route,actualRoute()))"actual renderer/format route"
                else "missing or changed evidence"))
            return false
        }

        private suspend fun sealStage(key: String, profile: PlanJProfileRegistry.Entry, step: PlanJAutoSchedule.Step,
                                      actualIdentity: ResumeIdentity, result: Pair<Boolean, String>) {
            collecting=false
            val collected=result.first||currentTrace?.file!=null||currentCapture!=null
            val qualified=result.first&&deviations.isEmpty()
            if(qualified)saved++ else{failures++;if(collected)collectedUnqualified++}
            val route=actualRoute()
            val row=event("STEP_END","durationSeconds" to step.seconds,"actualDurationMs" to actualDuration,"stageElapsedMs" to (SystemClock.elapsedRealtime()-stageStarted),
                "measurementKey" to measurementKey(step),"startPositionMs" to actualStartPosition,"saved" to qualified,"collected" to collected,"captureVerified" to result.first,"detail" to result.second,"captureId" to currentCapture,"positionMs" to app.castFramePositionMs,
                "traceFile" to currentTrace?.file,"traceSha256" to currentTrace?.sha256,"traceBytes" to currentTrace?.bytes,"traceCompressedBytes" to currentTrace?.compressedBytes?.takeIf{it>0},
                "traceCompressedSha256" to currentTrace?.compressedSha256,"route" to route,
                "thermal" to power?.currentThermalStatus,"batteryPercent" to battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
                "captureLayout" to stageStartLayout,"captureEnvironment" to stageStartEnvironment,"endEnvironment" to environment(context,view),
                "deviations" to JSONArray(deviations.toList()),
                "qualification" to if(qualified)"SAVED_NOT_RANKED" else if(collected)"COLLECTED_UNQUALIFIED" else "FAILED_NOT_RANKED")
            stageOpen=false
            val proofResult=withContext(Dispatchers.IO){
                val logSealed=DiagnosticLogs.sealBenchmarkRecord(context,"PLAN_J_AUTO_STEP_END $row")
                val proofs=if(logSealed&&qualified)runCatching{
                    DiagnosticLogs.benchmarkSegments().drop((stageStartSegments-1).coerceAtLeast(0)).map{logProof(context,it)}
                        .also{check(it.isNotEmpty()&&it.size<=256)}
                }.getOrDefault(emptyList())else emptyList()
                val receipt=JSONObject().put("schema",1).put("profile",profile.id).put("origin",origin).put("record",row)
                    .put("workloadKey",actualIdentity.workloadKey).put("expected",7)
                if(proofs.isNotEmpty())receipt.put("stages",JSONArray().put(JSONObject().put("record",row).put("origin",origin)
                    .put("logProofs",JSONArray(proofs.map{JSONObject().put("uri",it.uri).put("bytes",it.bytes).put("sha256",it.sha256)}))))
                val receiptSaved=runCatching{saveSummary(context,"receipt-${profile.id}-${step.name}-$runId",receipt,profile.id)}.isSuccess
                if(!receiptSaved||!logSealed)DiagnosticLogs.append(context,"PLAN_J_STAGE_RECEIPT_WARNING stage=$key receiptSaved=$receiptSaved logSealed=$logSealed")
                proofs
            }
            if(qualified&&proofResult.isNotEmpty()&&(currentTrace?.saved==true||resumableWindow)){
                val entry=SavedStage(runId,route,JSONObject(row.toString()),proofResult,checkNotNull(origin))
                journal?.stages?.put(key,entry)
                verifiedKeys.add(key)
                val replacing=checkpoint!==journal
                val durable=withContext(Dispatchers.IO){
                    val persisted=runCatching{persist(context,checkNotNull(journal),backup=replacing)}.getOrDefault(false)
                    val exported=runCatching{publishRendererProgress(context,checkNotNull(journal),profile.id,verifiedKeys)}.isSuccess
                    persisted||exported
                }
                if(durable){checkpoint=journal;refreshCounts(context)}
                else event("RECOVERY","stage" to key,"action" to "CHECKPOINT_WRITE_FAILED_RECEIPT_RETAINED")
            }else if(qualified)event("RECOVERY","stage" to key,"action" to "CAPTURE_SAVED_LOG_PROOF_UNAVAILABLE")
        }

        private suspend fun retire() {
            ShizukuDiagnostics.cancelTrace()
            if(DiagnosticLogs.planJWindowBusy)DiagnosticLogs.requestPlanJWindow(0)
            withContext(kotlinx.coroutines.NonCancellable){
                val until=SystemClock.elapsedRealtime()+20_000L
                while((ShizukuDiagnostics.operationActive||DiagnosticLogs.planJWindowBusy)&&SystemClock.elapsedRealtime()<until)delay(250)
                val retired=!ShizukuDiagnostics.operationActive&&!DiagnosticLogs.planJWindowBusy&&ShizukuDiagnostics.traceRetirementConfirmed
                if(!began)event("BEGIN","identityUnavailable" to true,"layout" to expectedSignature,"resumeRequested" to resumeRequested)
                if(stageOpen){
                    failures++
                    val interruptedRow=event("STEP_END","durationSeconds" to requestedSeconds,"actualDurationMs" to actualDuration,
                        "stageElapsedMs" to (SystemClock.elapsedRealtime()-stageStarted),"saved" to false,
                        "detail" to finish,"captureId" to currentCapture,"traceFile" to currentTrace?.file,
                        "traceBytes" to currentTrace?.bytes,"traceSha256" to currentTrace?.sha256,
                        "traceCompressedBytes" to currentTrace?.compressedBytes,"traceCompressedSha256" to currentTrace?.compressedSha256,
                        "qualification" to "INTERRUPTED_NOT_RANKED")
                    withContext(Dispatchers.IO){runCatching{DiagnosticLogs.sealBenchmarkRecord(context,"PLAN_J_AUTO_STEP_END $interruptedRow")
                        if(currentProfile!="none")saveSummary(context,"receipt-$currentProfile-$currentStep-$runId",
                            JSONObject().put("schema",1).put("profile",currentProfile).put("origin",origin).put("record",interruptedRow),currentProfile)
                    }}
                }
                event("END","status" to finish,"attempted" to attempted,"saved" to saved,"reused" to reused,
                    "failedOrSkipped" to failures,"collectedUnqualified" to collectedUnqualified,"diagnosticsRetired" to retired)
                val restored=runCatching{app.settings.applyPlanJSelection(original)}.getOrDefault(false)
                val selectedProfiles=PlanJAutoSchedule.profilesFor(app.isTv).map{it.id}
                val role=if(app.isTv)"tv" else "phone"
                val summary=JSONObject().put("schema",4).put("probeOnly",probesOnly).put("rendererRestored",restored).put("runId",runId).put("status",finish)
                    .put("deviceRole",role).put("profileRegistryVersion",PlanJProfileRegistry.VERSION).put("profileInventoryVersion",1)
                    .put("profiles",JSONArray(selectedProfiles)).put("sourceSha",BuildConfig.SOURCE_SHA)
                    .put("expectedSteps",selectedProfiles.size*PlanJAutoSchedule.steps.size)
                    .put("attempted",attempted).put("saved",saved).put("reused",reused).put("failedOrSkipped",failures).put("collectedUnqualified",collectedUnqualified).put("records",results)
                val exports=withContext(Dispatchers.IO){
                    val flushed=runCatching{DiagnosticLogs.flushBenchmark(context)}.getOrDefault(false)
                    runCatching{journal?.let{if(!probesOnly&&currentProfile!="none"&&verifiedKeys.any{key->key.startsWith("$currentProfile|")})publishRendererProgress(context,it,currentProfile,verifiedKeys)}}
                    runCatching{DiagnosticLogs.setBenchmarkProfile(context,null)}
                    val exported=runCatching{saveSummary(context,runId,summary)}.getOrNull()
                    flushed to exported
                }
                // Durable stage checkpoints survive an incomplete final export.
                canResume=checkpoint?.stages?.isNotEmpty()==true
                status="$finish · $saved saved, $reused reused, $collectedUnqualified collected/unqualified, $failures failed/skipped"
                status+=if(exports.first&&exports.second!=null)" · summary saved in Download/Pitwall" else " · final export incomplete"
                if(!retired)status+=" · diagnostic retirement unconfirmed"
                if(!restored)status+=" · renderer restore failed"
                Toast.makeText(context,status,Toast.LENGTH_LONG).show()
            }
        }
    }
    private fun publishRendererProgress(context:Context,journal:Checkpoint,profile:String,verifiedKeys:Set<String>){
        val rows=journal.stages.filterKeys{it.startsWith("$profile|")&&it in verifiedKeys}
        val completed=PlanJAutoSchedule.steps.count{step->rows["$profile|${step.name}"]?.record?.optString("measurementKey")==measurementKey(step)}
        val state=if(completed==7)"COMPLETE" else "PARTIAL"
        val manifest=JSONObject().put("profile",profile).put("state",state).put("completed",completed).put("expected",7).put("workloadKey",journal.identity.workloadKey)
            .put("qualification","INVENTORY_ONLY").put("stages",JSONArray(rows.values.map{stage->JSONObject().put("record",stage.record).put("origin",stage.origin).put("logProofs",JSONArray(stage.logs.map{JSONObject().put("uri",it.uri).put("bytes",it.bytes).put("sha256",it.sha256)}))}))
        // Versioned manifests are never deleted automatically; latest timestamp wins.
        saveSummary(context,"${profile}-$state-${completed}of7-${System.currentTimeMillis()}",manifest,profile)
    }
    private fun saveSummary(context:Context,id:String,summary:JSONObject,profile:String?=null):String{
        val name="pitwall-auto-$id.json"
        val resolver=context.contentResolver
        val uri=checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
            put(MediaStore.MediaColumns.DISPLAY_NAME,name)
            put(MediaStore.MediaColumns.MIME_TYPE,"application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH,if(profile==null)"Download/Pitwall/" else "Download/Pitwall/Benchmark/$profile/")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }))
        try{
            checkNotNull(resolver.openOutputStream(uri,"w")).use{it.write(summary.toString(2).toByteArray(Charsets.UTF_8))}
            check(resolver.update(uri,ContentValues().apply{put(MediaStore.MediaColumns.IS_PENDING,0)},null,null)>0)
            return name
        }catch(e:Exception){resolver.delete(uri,null,null);throw e}
    }
}
