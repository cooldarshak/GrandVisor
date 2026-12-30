package app.grandvisor

import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import java.util.UUID
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** A verified publication is final even if its optional metadata cannot be read. */
internal fun <T> publishVerifiedTrace(
    requestedName: String,
    publish: () -> Boolean,
    discardPending: () -> Unit,
    queryName: () -> String?,
    writeAndVerify: () -> T,
): Pair<String, T> {
    val proof = try {
        val verified = writeAndVerify()
        check(publish()) { "Trace publication failed" }
        verified
    } catch (failure: Exception) {
        try { discardPending() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
        throw failure
    }
    // MediaStore may permit writes but deny metadata queries. An empty
    // cursor or cursor close failure also leaves the published bytes valid.
    val name = try { queryName()?.takeIf { it.isNotBlank() } } catch (_: Exception) { null }
    return (name ?: requestedName) to proof
}

/** Explicit local opt-in; permission is never requested by a background capture.
 * Shell snapshots run only outside timed measurement windows. */
internal object ShizukuDiagnostics{
    private val main=Handler(Looper.getMainLooper())
    private const val REQUEST=7131
    @Volatile private var remote:IBinder?=null
    @Volatile private var enabled=false
    private val busy=AtomicBoolean(false)
    val operationActive get()=busy.get()
    @Volatile var traceRetirementConfirmed=true
        private set
    private val traceCancelled=AtomicBoolean(false)
    @Volatile var traceActive=false
        private set
    private var ctx:Context?=null
    private var connection:ServiceConnection?=null
    private var args:Shizuku.UserServiceArgs?=null
    private var disablePending=false
    var status by mutableStateOf("Off · optional Shizuku diagnostics")
        private set
    val ready get()=enabled&&remote?.isBinderAlive==true
    private val permissionListener=Shizuku.OnRequestPermissionResultListener{code,result->
        main.post{if(code==REQUEST&&enabled){if(result==PackageManager.PERMISSION_GRANTED)connect()else{enabled=false;status="Shizuku permission denied"}}}
    }
    private val deadListener=Shizuku.OnBinderDeadListener{main.post{remote=null;enabled=false;status="Shizuku stopped; app logs still available"}}
    init{Shizuku.addRequestPermissionResultListener(permissionListener);Shizuku.addBinderDeadListener(deadListener)}
    fun enable(context:Context){
        ctx=context.applicationContext
        if(ready)return
        if(operationActive){status="Wait for diagnostic retirement before reconnecting";return}
        if(connection!=null)disable()
        enabled=true
        try{
            if(!Shizuku.pingBinder()||Shizuku.isPreV11()||Shizuku.getVersion()<13){enabled=false;status="Start Shizuku v13+ and retry";return}
            if(Shizuku.getUid()!=2000){enabled=false;status="Use Shizuku wireless-debugging (shell) mode";return}
            if(Shizuku.checkSelfPermission()==PackageManager.PERMISSION_GRANTED)connect()
            else if(Shizuku.shouldShowRequestPermissionRationale()){enabled=false;status="Allow Pitwall in Shizuku, then retry"}
            else {status="Waiting for Shizuku permission";Shizuku.requestPermission(REQUEST)}
        }catch(e:Exception){enabled=false;status="Shizuku unavailable: ${e.javaClass.simpleName}"}
    }
    private fun connect(){
        val c=ctx?:return
        if(!enabled||connection!=null)return
        try{
            val service=Shizuku.UserServiceArgs(ComponentName(c,PitwallShellDiagnosticsService::class.java))
                .daemon(false).processNameSuffix("pitwall_diag").tag("pitwall-readonly-diag-v2").version(BuildConfig.VERSION_CODE)
            val link=object:ServiceConnection{
                override fun onServiceConnected(name:ComponentName,binder:IBinder){main.post{
                    if(connection===this&&enabled){
                        remote=binder;status="Ready · enhanced system snapshots"
                        runCatching{binder.linkToDeath({
                            main.post{if(remote===binder){remote=null;status="Diagnostics service died; reconnect before retrying"}}
                        },0)}
                    }
                }}
                override fun onServiceDisconnected(name:ComponentName){main.post{
                    if(connection===this){remote=null;status="Shizuku service disconnected; app logs still available"}
                }}
            }
            args=service;connection=link;status="Connecting to Shizuku"
            Shizuku.bindUserService(service,link)
        }catch(e:Exception){disable();val detail=DiagnosticRedaction.redact(e.javaClass.simpleName+": "+e.message.orEmpty()).take(1000);status="Shizuku connection failed: $detail";DiagnosticLogs.append(c,"PLAN_J_SHIZUKU_CONNECTION_FAILURE $detail")}
    }
    fun disable(){
        if(traceActive){
            disablePending=true;cancelTrace();status="Cancelling active trace before disabling";return
        }
        disablePending=false
        enabled=false;remote=null
        val a=args;val c=connection;args=null;connection=null
        if(a!=null&&c!=null)runCatching{Shizuku.unbindUserService(a,c,true)}
        status="Off · app logs remain available"
    }
    private fun <T> call(binder:IBinder,code:Int,write:(Parcel)->Unit={},read:(Parcel)->T):T{
        val data=Parcel.obtain();val reply=Parcel.obtain()
        try{
            data.writeInterfaceToken(PitwallShellDiagnosticsService.DESCRIPTOR)
            write(data)
            check(binder.transact(code,data,reply,0)){"Diagnostics transaction not handled: code=$code"}
            reply.readException();return read(reply)
        }finally{reply.recycle();data.recycle()}
    }
    fun snapshot(done:(Result<JSONObject>)->Unit):Boolean{
        val binder=remote?.takeIf{ready}?:return false
        if(!busy.compareAndSet(false,true))return false
        Thread({
            val result=runCatching{call(binder,PitwallShellDiagnosticsService.SNAPSHOT){JSONObject(checkNotNull(it.readString()))}}
            if(result.isFailure)recordFailure(c=ctx,binder=binder,phase="SNAPSHOT",error=checkNotNull(result.exceptionOrNull()))
            busy.set(false);done(result)
        },"PitwallShellSnapshot").apply{isDaemon=true;start()}
        return true
    }
    enum class TraceMode(val code:Int,val label:String,val seconds:Int){
        SYSTEM(PitwallShellDiagnosticsService.TRACE,"system",60),
        NATIVE(PitwallShellDiagnosticsService.NATIVE_TRACE,"native-allocations",90),
        JAVA(PitwallShellDiagnosticsService.JAVA_TRACE,"java-object-graph",25),
        PREFLIGHT(PitwallShellDiagnosticsService.PREFLIGHT,"diagnostic-preflight",5),
        NATIVE_PROBE(PitwallShellDiagnosticsService.NATIVE_PROBE,"native-probe",35)
    }
    data class TraceOutcome(val mode:TraceMode,val saved:Boolean,val detail:String,val file:String?=null,val sha256:String?=null,val bytes:Long=0,val durationMs:Long=0,val compressedBytes:Long=0,val compressedSha256:String?=null)
    var lastTraceOutcome by mutableStateOf<TraceOutcome?>(null)
        private set
    private fun recordFailure(c:Context?,binder:IBinder,phase:String,error:Throwable){
        val detail=DiagnosticRedaction.redact(error.javaClass.simpleName+": "+error.message.orEmpty()).replace('\n',' ').take(3000)
        val alive=runCatching{binder.pingBinder()}.getOrDefault(false)
        if(c!=null)DiagnosticLogs.append(c,"PLAN_J_SHIZUKU_OPERATION_FAILURE phase=$phase binderAlive=$alive detail=$detail")
        if(!alive)main.post{if(remote===binder){remote=null;status="Diagnostics service unavailable; enable to reconnect"}}
    }
    /** Explicit cancellation; the worker sends the short cancel RPC and waits for retirement. */
    fun cancelTrace(){if(traceActive)traceCancelled.set(true)}
    fun recover(context:Context){
        if(!operationActive&&!ready)enable(context)
    }
    private fun rpc(binder:IBinder,code:Int,token:String){
        call(binder,code,{it.writeString(token)}){Unit}
    }
    private fun poll(binder:IBinder,token:String):JSONObject=
        call(binder,PitwallShellDiagnosticsService.STATUS,{it.writeString(token)}){JSONObject(checkNotNull(it.readString()))}
    private fun readChunk(binder:IBinder,token:String,offset:Long):ByteArray=
        call(binder,PitwallShellDiagnosticsService.READ,{it.writeString(token);it.writeLong(offset)}){checkNotNull(it.createByteArray())}
    fun startTrace(context:Context,mode:TraceMode=TraceMode.SYSTEM,profile:String?=null):Boolean{
        val c=context.applicationContext
        require(profile==null||profile.matches(Regex("J-MOB-0[0-6]")))
        if(!DiagnosticLogs.recording){status="Enable diagnostic logging before tracing";return false}
        if(runCatching{android.os.StatFs(c.filesDir.absolutePath).availableBytes<PitwallShellDiagnosticsService.TRACE_STORAGE_RESERVE}.getOrDefault(true)){
            status="Insufficient free storage for bounded trace";return false
        }
        val binder=remote?.takeIf{ready}
        if(binder==null){status="Enable Shizuku diagnostics first";return false}
        if(DiagnosticLogs.planJWindowBusy||!busy.compareAndSet(false,true)){status="Finish the active recording before tracing";return false}
        lastTraceOutcome=null
        traceCancelled.set(false)
        traceActive=true;status="Recording ${mode.seconds}-second ${mode.label} trace"
        Thread({
            val token=UUID.randomUUID().toString()
            var phase="HEALTH"
            var started=false
            var servicePid=-1
            var released=false
            var lastDetail=""
            var savedFile:String?=null
            var savedHash:String?=null
            var savedBytes=0L
            var savedDuration=0L
            var savedCompressedBytes=0L
            var savedCompressedHash:String?=null
            val result=runCatching{
                servicePid=call(binder,PitwallShellDiagnosticsService.HEALTH){reply->
                    check(reply.readInt()==PitwallShellDiagnosticsService.PROTOCOL){"Trace protocol mismatch"}
                    val id=reply.readInt()
                    val idle=reply.readInt()==1
                    traceRetirementConfirmed=idle
                    check(idle){"Previous shell trace has not retired"}
                    id
                }
                DiagnosticLogs.append(c,"PLAN_J_TRACE_BEGIN mode=${mode.name} token=$token servicePid=$servicePid durationSeconds=${mode.seconds} sourceSha=${BuildConfig.SOURCE_SHA}")
                check(!traceCancelled.get()){"Trace cancelled before start"}
                phase="START"
                started=true;traceRetirementConfirmed=false;rpc(binder,mode.code,token)
                phase="POLL"
                val deadline=SystemClock.elapsedRealtime()+(mode.seconds+180)*1000L
                var terminal:JSONObject?=null
                while(terminal==null){
                    check(!traceCancelled.get()){"Trace cancelled"}
                    val value=poll(binder,token)
                    check(value.getInt("servicePid")==servicePid&&value.getInt("pid")==android.os.Process.myPid()){"Trace service/target identity changed"}
                    lastDetail=value.optString("detail")
                    savedBytes=value.optLong("bytes")
                    savedDuration=(value.optLong("end")-value.optLong("start")).coerceAtLeast(0L)
                    when(value.getString("state")){
                        "RUNNING"->{check(SystemClock.elapsedRealtime()<deadline){"Trace completion timed out: $lastDetail"};Thread.sleep(500)}
                        "READY","INCOMPLETE"->terminal=value
                        else->error("Trace worker ${value.optString("state")}: $lastDetail")
                    }
                }
                val trace=checkNotNull(terminal)
                val start=trace.getLong("start");val end=trace.getLong("end")
                val expectedBytes=trace.getLong("bytes");val expectedHash=trace.getString("sha256")
                val producer=trace.getString("producer");val coverage=trace.getString("coverage")
                val expectedProducer=when(mode){TraceMode.NATIVE,TraceMode.NATIVE_PROBE->"android.heapprofd";TraceMode.JAVA->"android.java_hprof";else->"linux.ftrace"}
                val qualified=trace.getString("state")=="READY"
                check((!qualified||end-start>=mode.seconds*1000L-1000L)&&expectedBytes in 1L..PitwallShellDiagnosticsService.traceLimit(mode.code)&&expectedHash.matches(Regex("[0-9a-f]{64}"))&&producer==expectedProducer&&coverage.isNotBlank()){"Trace metadata incomplete"}
                val baseName="pitwall-${profile?.let{it+"-"}?:""}${if(qualified)"" else "incomplete-"}${mode.label}-${System.currentTimeMillis()}-$token.pftrace"
                val resolver=c.contentResolver
                val rawProof=PlanJDiagnosticCompression.Digest(expectedBytes,expectedHash)
                phase="EXPORT"
                main.post{status="Compressing and verifying ${mode.label} trace"}
                fun activeUntil(deadline:Long){
                    check(!traceCancelled.get()){"Trace cancelled during export"}
                    check(SystemClock.elapsedRealtime()<deadline){"Trace export timed out"}
                }
                fun copyRaw(output:java.io.OutputStream?){
                    val digest=MessageDigest.getInstance("SHA-256");var bytes=0L
                    val transferDeadline=SystemClock.elapsedRealtime()+maxOf(60_000L,expectedBytes/1024L)
                    while(bytes<expectedBytes){
                        activeUntil(transferDeadline)
                        val chunk=readChunk(binder,token,bytes)
                        check(chunk.size==minOf(PitwallShellDiagnosticsService.CHUNK_BYTES.toLong(),expectedBytes-bytes).toInt()){"Short or invalid trace chunk"}
                        output?.write(chunk);digest.update(chunk);bytes+=chunk.size
                    }
                    val hash=digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
                    check(bytes==expectedBytes&&hash==expectedHash){"Trace bytes or SHA-256 mismatch"}
                }
                fun export(gzip:Boolean){
                    val name=baseName+if(gzip)".gz" else ""
                    val uri=checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
                        put(MediaStore.MediaColumns.DISPLAY_NAME,name)
                        put(MediaStore.MediaColumns.MIME_TYPE,if(gzip)"application/gzip" else "application/octet-stream")
                        put(MediaStore.MediaColumns.RELATIVE_PATH,profile?.let{"Download/Pitwall/Benchmark/$it/"}?:"Download/Pitwall/")
                        put(MediaStore.MediaColumns.IS_PENDING,1)
                    })){"Could not create trace file"}
                    val (publishedName,proof)=publishVerifiedTrace(name,
                        publish={
                            check(!traceCancelled.get()){"Trace cancelled before publication"}
                            resolver.update(uri,ContentValues().apply{put(MediaStore.MediaColumns.IS_PENDING,0)},null,null)>0
                        },
                        discardPending={resolver.delete(uri,null,null)},
                        queryName={
                            resolver.query(uri,arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),null,null,null)?.use{
                                if(it.moveToFirst())it.getString(0) else null
                            }
                        },
                    ){
                        checkNotNull(resolver.openOutputStream(uri,"w")).use{output->
                            if(gzip)PlanJDiagnosticCompression.gzip(output).use{copyRaw(it)}
                            else copyRaw(output)
                        }
                        phase=if(gzip)"VERIFY_GZIP" else "VERIFY_RAW"
                        val verifyDeadline=SystemClock.elapsedRealtime()+maxOf(60_000L,expectedBytes/1024L)
                        var nextHeartbeat=0L
                        val verifyActive:()->Unit={
                            activeUntil(verifyDeadline)
                            val now=SystemClock.elapsedRealtime()
                            if(now>=nextHeartbeat){
                                val state=poll(binder,token)
                                check(state.getString("state") in setOf("READY","INCOMPLETE")&&state.getInt("servicePid")==servicePid&&state.getInt("pid")==android.os.Process.myPid()){"Trace identity changed during verification"}
                                nextHeartbeat=now+5000L
                            }
                        }
                        val compressed=if(gzip)PlanJDiagnosticCompression.verify(
                            {checkNotNull(resolver.openInputStream(uri))},rawProof,
                            PlanJDiagnosticCompression.COMPRESSED_TRACE_MAX,verifyActive).compressed
                        else{
                            val actual=checkNotNull(resolver.openInputStream(uri)).use{
                                PlanJDiagnosticCompression.digest(it,expectedBytes,checkActive=verifyActive)
                            }
                            check(actual==rawProof){"Raw fallback hash mismatch"};null
                        }
                        compressed
                    }
                    savedFile=publishedName
                    savedHash=expectedHash;savedBytes=expectedBytes;savedDuration=end-start
                    savedCompressedBytes=proof?.bytes?:0L;savedCompressedHash=proof?.sha256
                }
                val preflightOnly=mode==TraceMode.PREFLIGHT&&qualified
                run{
                    try{export(true)}catch(e:Exception){
                        if(savedFile!=null)throw e
                        check(!traceCancelled.get()){"Trace cancelled during compression"}
                        // One bounded raw fallback if gzip export fails. Keep
                        // the shell original until a verified publication exists.
                        DiagnosticLogs.append(c,"PLAN_J_TRACE_COMPRESSION_FAILED token=$token reason="+DiagnosticRedaction.redact(e.javaClass.simpleName+": "+e.message.orEmpty()).take(300))
                        phase="RAW_FALLBACK"
                        export(false)
                    }
                }
                phase="RELEASE"
                rpc(binder,PitwallShellDiagnosticsService.RELEASE,token);released=true
                val hash=expectedHash
                val common="mode=${mode.name} token=$token bytes=$expectedBytes sha256=$hash pid=${android.os.Process.myPid()} servicePid=$servicePid startUptimeMs=$start endUptimeMs=$end producer=$producer sourceSha=${BuildConfig.SOURCE_SHA} coverage=$coverage compression=${if(savedCompressedHash==null)"none" else "gzip"} compressedBytes=$savedCompressedBytes compressedSha256=${savedCompressedHash?:"NONE"} qualification=${if(qualified)"TARGET_PACKET_COVERAGE_HOST_REVIEW_REQUIRED" else "INCOMPLETE_NOT_RANKED"}"
                if(preflightOnly){
                    DiagnosticLogs.append(c,"PLAN_J_TRACE_PREFLIGHT file=$savedFile $common")
                    "Preflight passed: trace export, hash and target packet coverage · $savedFile"
                }else{
                    DiagnosticLogs.append(c,(if(!qualified)"PLAN_J_INCOMPLETE_TRACE" else if(mode==TraceMode.NATIVE_PROBE)"PLAN_J_PROBE_TRACE" else "PLAN_J_SYSTEM_TRACE")+" file=$savedFile $common")
                    if(!qualified)error("Incomplete trace preserved: $savedFile; $lastDetail")
                    checkNotNull(savedFile)
                }
            }
            // If a transaction fails, cancel and retire the shell job before allowing another stage.
            if(started&&!released){
                runCatching{
                    rpc(binder,PitwallShellDiagnosticsService.CANCEL,token)
                    val until=SystemClock.elapsedRealtime()+15_000L
                    while(poll(binder,token).getString("state")=="RUNNING"){
                        check(SystemClock.elapsedRealtime()<until){"Cancellation retirement timed out"}
                        Thread.sleep(250)
                    }
                    rpc(binder,PitwallShellDiagnosticsService.RELEASE,token);released=true
                }.onFailure{recordFailure(c,binder,"RETIRE",it)}
            }
            if(released)traceRetirementConfirmed=true
            val detail=result.exceptionOrNull()?.let{
                recordFailure(c,binder,phase,it)
                DiagnosticRedaction.redact("phase=$phase servicePid=$servicePid retired=$released "+it.javaClass.simpleName+": "+it.message.orEmpty()+" shellDetail="+lastDetail).replace('\n',' ').take(3500)
            }?:result.getOrThrow()
            if(result.isFailure)DiagnosticLogs.append(c,"PLAN_J_TRACE_FAILURE mode=${mode.name} token=$token actualDurationMs=$savedDuration bytes=$savedBytes file=${savedFile?:"NONE"} detail=$detail")
            main.post{
                traceActive=false;busy.set(false)
                lastTraceOutcome=TraceOutcome(mode,result.isSuccess,detail,savedFile,savedHash,savedBytes,savedDuration,savedCompressedBytes,savedCompressedHash)
                status=if(result.isSuccess) {
                    if(mode==TraceMode.PREFLIGHT)detail else "${mode.label} saved; target packet coverage passed; host review required"
                } else if(savedFile!=null) {
                    "${mode.label} trace saved but not qualified · $savedFile"
                } else "${mode.label} trace failed: ${detail.take(180)}"
                if(mode!=TraceMode.PREFLIGHT)Toast.makeText(c,status,Toast.LENGTH_LONG).show()
                if(disablePending||(started&&!released))disable()
            }
        },"PitwallShellTrace").apply{isDaemon=true;start()}
        return true
    }
}
