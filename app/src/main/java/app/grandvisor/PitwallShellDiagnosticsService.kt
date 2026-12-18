package app.grandvisor

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import java.io.RandomAccessFile
import java.security.MessageDigest
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Shizuku v13 UserService. No general shell or remote-control API. The only
 * callers are the installed Pitwall UID and Shizuku's shell destroy call. */
@Keep
class PitwallShellDiagnosticsService @Keep constructor(private val context:Context):Binder(){
    private val appUid=context.applicationInfo.uid
    private val pkg=BuildConfig.APPLICATION_ID
    init{check(context.packageName==pkg);check(android.os.Process.myUid()==2000);check(appUid!=2000&&appUid!=0)}
    private class TraceJob(val token:String,val pid:Int,val code:Int,val file:File){
        @Volatile var state="RUNNING"
        @Volatile var cancelled=false
        @Volatile var released=false
        @Volatile var touched=SystemClock.elapsedRealtime()
        @Volatile var detail="queued"
        @Volatile var start=0L
        @Volatile var end=0L
        @Volatile var bytes=0L
        @Volatile var sha256=""
        @Volatile var producer=""
        @Volatile var coverage=""
    }
    private var job:TraceJob?=null
    private fun verifyPid(pid:Int){
        val identity=runCommand(listOf("pidof",pkg),3)
        check(identity.exit==0&&identity.text.trim()==pid.toString()){"Pitwall process identity changed: pid=$pid exit=${identity.exit}"}
    }
    @Synchronized override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean{
        if(code==IBinder.INTERFACE_TRANSACTION){reply?.writeString(DESCRIPTOR);return true}
        if(code==DESTROY){
            check(Binder.getCallingUid()==2000||Binder.getCallingUid()==appUid)
            job?.let{it.cancelled=true;it.released=true;it.file.delete()}
            android.os.Process.killProcess(android.os.Process.myPid());return true
        }
        if(code !in setOf(SNAPSHOT,TRACE,NATIVE_TRACE,JAVA_TRACE,PREFLIGHT,NATIVE_PROBE,STATUS,READ,CANCEL,RELEASE,HEALTH))return super.onTransact(code,data,reply,flags)
        check(Binder.getCallingUid()==appUid){"Unexpected diagnostics caller"}
        data.enforceInterface(DESCRIPTOR)
        val out=checkNotNull(reply)
        val pid=Binder.getCallingPid();check(pid>0)
        if(code==HEALTH){
            check(data.dataAvail()==0);verifyPid(pid)
            out.writeNoException();out.writeInt(PROTOCOL);out.writeInt(android.os.Process.myPid());out.writeInt(if(job==null)1 else 0);return true
        }
        if(code==SNAPSHOT){
            check(data.dataAvail()==0);verifyPid(pid)
            check(job?.state!="RUNNING"){"Trace is running"}
            val result=JSONArray()
            fun collect(name:String,cmd:List<String>,filterCompleteBefore:String?=null,filter:((String)->String)?=null){
                val r=runCatching{runCommand(cmd,4,filter=filter,filterCompleteBefore=filterCompleteBefore)}.getOrElse{Result(-1,false,false,"UNAVAILABLE "+it.javaClass.simpleName+": "+it.message.orEmpty().take(500))}
                result.put(JSONObject().put("name",name).put("exit",r.exit).put("timeout",r.timeout)
                    .put("truncated",r.truncated).put("text",r.text))
            }
            collect("meminfo",listOf("dumpsys","meminfo",pkg))
            collect("gfxinfo",listOf("dumpsys","gfxinfo",pkg),filterCompleteBefore="View hierarchy:"){text->
                text.lineSequence().takeWhile{!it.contains("View hierarchy:")}.filter{line->
                    val t=line.trim()
                    t.startsWith("**")||t.startsWith("Stats since")||t.startsWith("Total frames")||
                        t.startsWith("Janky frames")||t.contains("percentile",true)||t.startsWith("Number ")||
                        t.startsWith("HISTOGRAM")||t.startsWith("GPU HISTOGRAM")||t.startsWith("Pipeline")||
                        t.startsWith("Graphics info")||t.startsWith("Profile data")
                }.joinToString("\n")
            }
            collect("smaps_rollup",listOf("cat","/proc/$pid/smaps_rollup"))
            collect("system_memory",listOf("cat","/proc/meminfo"))
            collect("layers",listOf("dumpsys","SurfaceFlinger","--list")){it.lineSequence().filter{line->line.contains(pkg)}.joinToString("\n")}
            collect("thermal",listOf("dumpsys","thermalservice")){it.lineSequence().filter{line->line.contains("Temperature")||line.contains("Thermal Status",true)||line.contains("CoolingDevice")}.joinToString("\n")}
            collect("battery",listOf("dumpsys","battery"))
            collect("batteryproperties",listOf("dumpsys","batteryproperties"))
            collect("cpuinfo",listOf("dumpsys","cpuinfo")){it.lineSequence().filter{line->line.contains(pkg)||line.contains("TOTAL:")}.joinToString("\n")}
            for((name,prop) in listOf("model" to "ro.product.model","fingerprint" to "ro.build.fingerprint",
                "sdk" to "ro.build.version.sdk","abi" to "ro.product.cpu.abi","qemu" to "ro.kernel.qemu")){
                collect(name,listOf("getprop",prop))
            }
            val paths=runCommand(listOf("pm","path",pkg),3)
            val apk=paths.text.lineSequence().map{it.removePrefix("package:")}.singleOrNull{it.startsWith("/data/app/")&&it.endsWith("/base.apk")}
            if(apk!=null)collect("apk_sha256",listOf("sha256sum",apk))
            val payload=JSONObject().put("pid",pid).put("shellUid",android.os.Process.myUid()).put("servicePid",android.os.Process.myPid())
                .put("elapsedMs",android.os.SystemClock.elapsedRealtime()).put("commands",result).toString()
            check(payload.length<=240_000){"Snapshot exceeds bounded Binder reply"}
            out.writeNoException();out.writeString(payload);return true
        }
        val token=checkNotNull(data.readString())
        check(token.matches(Regex("[0-9a-f-]{36}"))){"Invalid trace token"}
        if(code in setOf(TRACE,NATIVE_TRACE,JAVA_TRACE,PREFLIGHT,NATIVE_PROBE)){
            check(data.dataAvail()==0);verifyPid(pid)
            val previous=job
            check(previous==null){"Previous trace must retire"}
            val file=File("/data/misc/perfetto-traces","pitwall-diag-$token.pftrace")
            check(!file.exists()){"Trace output collision"}
            val next=TraceJob(token,pid,code,file)
            job=next
            Thread({runTrace(next)},"PitwallTraceWorker").apply{isDaemon=true;start()}
            out.writeNoException();return true
        }
        val active=checkNotNull(job){"No trace job"}
        check(active.token==token&&active.pid==pid){"Trace owner mismatch"}
        active.touched=SystemClock.elapsedRealtime()
        when(code){
            STATUS->{
                check(data.dataAvail()==0)
                val state=JSONObject().put("state",active.state).put("detail",active.detail)
                    .put("pid",pid).put("servicePid",android.os.Process.myPid()).put("start",active.start)
                    .put("end",active.end).put("bytes",active.bytes).put("sha256",active.sha256)
                    .put("producer",active.producer).put("coverage",active.coverage)
                out.writeNoException();out.writeString(state.toString())
            }
            READ->{
                val offset=data.readLong();check(data.dataAvail()==0)
                check(active.state in setOf("READY","INCOMPLETE")&&!active.cancelled&&!active.released&&offset in 0 until active.bytes){"Trace unavailable"}
                val count=minOf(CHUNK_BYTES.toLong(),active.bytes-offset).toInt()
                val bytes=ByteArray(count)
                RandomAccessFile(active.file,"r").use{it.seek(offset);it.readFully(bytes)}
                out.writeNoException();out.writeByteArray(bytes)
            }
            CANCEL,RELEASE->{
                check(data.dataAvail()==0)
                if(code==CANCEL||active.state=="RUNNING")active.cancelled=true
                if(code==RELEASE){
                    check(active.state!="RUNNING"){"Cannot release running trace"}
                    check(!active.file.exists()||active.file.delete()){"Trace cleanup failed"}
                    active.released=true
                    if(job===active)job=null
                }
                out.writeNoException()
            }
        }
        return true
    }
    private fun abandoned(j:TraceJob):Boolean{
        if(SystemClock.elapsedRealtime()-j.touched>30_000L)j.cancelled=true
        return j.cancelled
    }
    private fun runTrace(j:TraceJob){
        val code=j.code
        val producer=when(code){NATIVE_TRACE,NATIVE_PROBE->"android.heapprofd";JAVA_TRACE->"android.java_hprof";else->"linux.ftrace"}
        j.producer=producer
        try{
            val query=runCommand(listOf("perfetto","--query"),8,filter={text->text.lineSequence().filter{it.contains(producer)}.joinToString("\n")},cancelled={abandoned(j)})
            val queryEvidence="queryExit=${query.exit} producerListed=${query.text.contains(producer)}"
            j.detail=queryEvidence
            val config=when(code){
                NATIVE_TRACE,NATIVE_PROBE->"""
                    buffers { size_kb: 32768 fill_policy: RING_BUFFER }
                    data_sources { config { name: "android.heapprofd" heapprofd_config {
                        process_cmdline: "$pkg" sampling_interval_bytes: 131072
                        shmem_size_bytes: 8388608 block_client: false
                        continuous_dump_config { dump_interval_ms: 10000 }
                    } } }
                    duration_ms: ${if(code==NATIVE_PROBE)35000 else 90000} write_into_file: true file_write_period_ms: 5000
                    max_file_size_bytes: $TRACE_MAX
                """.trimIndent()
                JAVA_TRACE->"""
                    buffers { size_kb: 65536 fill_policy: DISCARD }
                    data_sources { config { name: "android.java_hprof" java_hprof_config {
                        process_cmdline: "$pkg" dump_smaps: true
                    } } }
                    duration_ms: 25000 write_into_file: true file_write_period_ms: 1000
                    max_file_size_bytes: $TRACE_MAX
                """.trimIndent()
                else->"""
                buffers { size_kb: 32768 fill_policy: DISCARD }
                data_sources { config { name: "linux.ftrace" ftrace_config {
                    atrace_categories: "gfx" atrace_categories: "view" atrace_categories: "video"
                    atrace_categories: "dalvik" atrace_apps: "$pkg"
                    ftrace_events: "gpu_mem/gpu_mem_total" ftrace_events: "sched/sched_switch"
                    ftrace_events: "sched/sched_wakeup" ftrace_events: "kmem/rss_stat"
                } } }
                data_sources { config { name: "android.surfaceflinger.frametimeline" } }
                data_sources { config { name: "linux.process_stats" process_stats_config { proc_stats_poll_ms: 1000 } } }
                duration_ms: ${if(code==PREFLIGHT)5000 else 60000}
                write_into_file: true
                file_write_period_ms: 1000
                max_file_size_bytes: $TRACE_MAX
            """.trimIndent()
            }
            val minimum=when(code){NATIVE_TRACE->90000L;NATIVE_PROBE->35000L;JAVA_TRACE->25000L;PREFLIGHT->5000L;else->60000L}
            j.start=SystemClock.elapsedRealtime()
            val result=runCommand(listOf("perfetto","--txt","-c","-","-o",j.file.absolutePath),minimum/1000+15,config,cancelled={abandoned(j)})
            j.end=SystemClock.elapsedRealtime()
            j.detail="Perfetto $queryEvidence exit=${result.exit} timeout=${result.timeout} bytes=${j.file.length()} elapsedMs=${j.end-j.start} output=${result.text.take(1800)}"
            check(!j.cancelled){"Trace cancelled"}
            val limit=traceLimit(code)
            j.bytes=j.file.length()
            check(j.bytes in 1L..limit){j.detail}
            val durationValid=result.exit==0&&!result.timeout&&j.bytes<limit&&j.end-j.start>=minimum-1000
            verifyPid(j.pid)
            val mode=when(code){NATIVE_TRACE,NATIVE_PROBE->"NATIVE";JAVA_TRACE->"JAVA";else->"SYSTEM"}
            val coverage=runCatching{PlanJTraceCoverage.inspect(j.file,mode,j.pid){abandoned(j)}}.getOrElse{
                PlanJTraceCoverage.Result(false,"scanError="+it.javaClass.simpleName+": "+it.message.orEmpty().take(200))
            }
            j.coverage=coverage.detail
            val valid=durationValid&&coverage.valid
            j.detail=(j.detail+" producerCoverage="+coverage.detail+" durationValid="+durationValid).take(4000)
            val digest=MessageDigest.getInstance("SHA-256")
            j.file.inputStream().buffered().use{input->
                val buffer=ByteArray(64*1024)
                while(true){check(!abandoned(j)){"Trace cancelled"};val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n)}
            }
            j.sha256=digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
            j.bytes=j.file.length()
            j.touched=SystemClock.elapsedRealtime()
            j.state=if(valid)"READY" else "INCOMPLETE"
        }catch(e:Exception){
            if(j.start>0L&&j.end==0L)j.end=SystemClock.elapsedRealtime()
            j.detail=(j.detail+" error="+e.javaClass.simpleName+": "+e.message.orEmpty()).take(4000)
            j.bytes=j.file.length()
            j.file.delete()
            j.touched=SystemClock.elapsedRealtime()
            j.state=if(j.cancelled)"CANCELLED" else "FAILED"
            Log.w("PitwallShellTrace",DiagnosticRedaction.redact(j.detail))
        }finally{
            while(!j.released&&SystemClock.elapsedRealtime()-j.touched<180_000L){
                try{Thread.sleep(250)}catch(_:InterruptedException){break}
            }
            j.file.delete()
            synchronized(this){if(job===j)job=null}
        }
    }
    private data class Result(val exit:Int,val timeout:Boolean,val truncated:Boolean,val text:String)
    private fun runCommand(args:List<String>,seconds:Long,input:String?=null,filter:((String)->String)?=null,cancelled:()->Boolean={false},filterCompleteBefore:String?=null):Result{
        val process=ProcessBuilder(args).redirectErrorStream(true).start()
        val captured=AtomicReference<Pair<String,Boolean>?>(null)
        val reader=Thread({
            try{
                val bytes=ByteArrayOutputStream();val buffer=ByteArray(4096);var truncated=false
                process.inputStream.use{stream->while(true){
                    val n=stream.read(buffer);if(n<0)break
                    val count=minOf(n,((if(filter!=null)FILTER_INPUT_LIMIT else OUTPUT_LIMIT)-bytes.size()).coerceAtLeast(0))
                    if(count>0)bytes.write(buffer,0,count)
                    if(count<n)truncated=true
                }}
                val raw=bytes.toString("UTF-8")
                val selected=filter?.invoke(raw)?:raw
                val sourceIncomplete=truncated&&(filterCompleteBefore==null||!raw.contains(filterCompleteBefore))
                captured.set(selected.take(OUTPUT_LIMIT) to (sourceIncomplete||selected.length>OUTPUT_LIMIT))
            }catch(_:Exception){captured.set("OUTPUT_READ_FAILED" to true)}
        },"PitwallShellRead").apply{isDaemon=true;start()}
        try{
            process.outputStream.use{stream->if(input!=null)stream.write(input.toByteArray(Charsets.UTF_8))}
            val deadline=SystemClock.elapsedRealtime()+seconds*1000
            var done=false
            while(SystemClock.elapsedRealtime()<deadline&&!cancelled()){
                if(process.waitFor(250,TimeUnit.MILLISECONDS)){done=true;break}
            }
            if(!done){
                process.destroy()
                if(!process.waitFor(1500,TimeUnit.MILLISECONDS)){process.destroyForcibly();check(process.waitFor(1500,TimeUnit.MILLISECONDS)){"Command termination unconfirmed"}}
            }
            check(!cancelled()){"Command cancelled"}
            reader.join(1000)
            val result=captured.get()?: ("OUTPUT_NOT_COMPLETE" to true)
            return Result(if(done)process.exitValue()else -1,!done,result.second,result.first)
        }finally{process.destroyForcibly();runCatching{process.inputStream.close()}}
    }
    companion object{
        internal const val DESCRIPTOR="app.grandvisor.PitwallShellDiagnostics.v2"
        internal const val PROTOCOL=2
        internal const val CHUNK_BYTES=48*1024
        internal const val SNAPSHOT=IBinder.FIRST_CALL_TRANSACTION
        internal const val TRACE=IBinder.FIRST_CALL_TRANSACTION+1
        internal const val NATIVE_TRACE=IBinder.FIRST_CALL_TRANSACTION+2
        internal const val JAVA_TRACE=IBinder.FIRST_CALL_TRANSACTION+3
        internal const val PREFLIGHT=IBinder.FIRST_CALL_TRANSACTION+4
        internal const val STATUS=IBinder.FIRST_CALL_TRANSACTION+5
        internal const val READ=IBinder.FIRST_CALL_TRANSACTION+6
        internal const val CANCEL=IBinder.FIRST_CALL_TRANSACTION+7
        internal const val RELEASE=IBinder.FIRST_CALL_TRANSACTION+8
        internal const val HEALTH=IBinder.FIRST_CALL_TRANSACTION+9
        internal const val NATIVE_PROBE=IBinder.FIRST_CALL_TRANSACTION+10
        private const val DESTROY=16777115
        private const val OUTPUT_LIMIT=12*1024
        private const val FILTER_INPUT_LIMIT=512*1024
        internal const val TRACE_MAX=1024L*1024*1024
        internal const val TRACE_STORAGE_RESERVE=2*TRACE_MAX+128L*1024*1024
        internal fun traceLimit(code:Int):Long{
            require(code in setOf(TRACE,NATIVE_TRACE,JAVA_TRACE,PREFLIGHT,NATIVE_PROBE))
            return TRACE_MAX
        }
    }
}
